package eg.kareem.pulse;

import java.util.*;

/**
 * Pure-Java regression suite for Phase 3A — Measurement Correctness & Attribution
 * (runs in EN and AR via bash test.sh).
 *
 * Covers:
 *  - BatteryStats resets & incompatible diffs (epoch, format, truncation, rollback)
 *  - Shared UIDs & system/isolated/negative/uXsY UID classification
 *  - Charging boundaries (charging flags, level rise, counter rise burst)
 *  - Missing measurements (UNKNOWN = -1 never reported as 0, no fabricated hrs=1.0)
 *  - Duplicate samples in IntervalEngine.summarize()
 *  - Insufficient history handling
 *  - Counter discontinuities (realtime, uptime, screenOff, per-app monotonic checks, fuel gauge reset)
 *  - Clock changes & stale snapshot checks
 *  - BUG-10 (--checkin epoch/cpu/fg/jb/wua/sr), BUG-11 (Doze whitelist pkg count),
 *    BUG-20 (deferred Computed drain cap), ML-06 (tightened wakelock legit heuristic)
 */
public class Phase3ATest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  testBatteryStatsResetsAndDiscontinuities();
  testCheckinEpochAndCounters();
  testPostScanDrainCapAndFgBg();
  testSharedSystemNegativeUids();
  testWakelockEngineAttributionAndWindow();
  testIdleAnalyzerWhitelistAndCorruption();
  testIntervalEngineChargingDupClockStale();
  testLegacyMigrationCodec();
  System.out.println("Phase3ATest OK (" + passed + " checks)");
 }

 private static void testBatteryStatsResetsAndDiscontinuities() {
  String base = "Start clock time: 2026-12-28-10-00-00\n"
   + "Time on battery: 2h 0m 0s realtime, 30m 0s uptime\n"
   + "Time on battery screen off: 1h 30m 0s realtime, 10m 0s uptime\n"
   + "Estimated power use (mAh):\n"
   + "  Computed drain: 400\n"
   + "  UID u0a200: 120.0 fg: 80.0 bg: 40.0\n"
   + "  UID u0a201: 60.0\n"
   + "u0a200:\n"
   + "  Apk com.example.alpha:\n"
   + "  Foreground activities: 20m 0s\n"
   + "  Total cpu time: u=5m 0s s=2m 0s\n"
   + "  Job com.example.alpha/sync: 5m 0s (10 times)\n"
   + "  Mobile radio active: 3m 0s\n"
   + "u0a201:\n"
   + "  Apk com.shared.one:\n"
   + "  Apk com.shared.two:\n";

  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(base, "eg.kareem.pulse.save");

  // Missing snapshot
  ok(BatteryStatsParser.diff(null, r1).resetDetected, "null prev triggers reset");
  ok("missing_snapshot".equals(BatteryStatsParser.diff(null, r1).resetReason), "missing_snapshot reason");

  // Normal same-epoch delta copies all fields and sets epochVerified=true
  String next = base
   .replace("2h 0m 0s", "4h 0m 0s")
   .replace("30m 0s", "50m 0s")
   .replace("1h 30m 0s", "3h 0m 0s")
   .replace("120.0 fg: 80.0 bg: 40.0", "150.0 fg: 90.0 bg: 60.0")
   .replace("UID u0a201: 60.0", "UID u0a201: 75.0")
   .replace("20m 0s", "25m 0s")
   .replace("(10 times)", "(18 times)")
   .replace("3m 0s", "5m 0s");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(next, "eg.kareem.pulse.save");
  BatteryStatsParser.DiffResult df = BatteryStatsParser.diff(r1, r2);
  ok(!df.resetDetected && df.epochVerified, "same-epoch diff verified");
  ok(Math.abs(df.deltaTimeHrs - 2.0) < 0.01, "deltaTimeHrs == 2.0");
  ok(df.deltaApps.size() == 2, "both delta apps present");
  BatteryStatsParser.AppDrain alphaDelta = null, sharedDelta = null;
  for (BatteryStatsParser.AppDrain a : df.deltaApps) {
   if ("u0a200".equals(a.uid)) alphaDelta = a;
   if ("u0a201".equals(a.uid)) sharedDelta = a;
  }
  ok(alphaDelta != null && Math.abs(alphaDelta.mah - 30.0) < 0.01, "alpha delta mAh 30");
  ok(alphaDelta != null && Math.abs(alphaDelta.fgMah - 10.0) < 0.01 && Math.abs(alphaDelta.bgMah - 20.0) < 0.01,
   "delta preserves fgMah/bgMah separation");
  ok(alphaDelta != null && alphaDelta.jobCount == 8 && alphaDelta.fgMs == 5 * 60000L && alphaDelta.mobileRadioMs == 2 * 60000L,
   "delta preserves fgMs, jobCount, and mobileRadioMs");
  ok(sharedDelta != null && sharedDelta.sharedUid && !sharedDelta.restrictable && sharedDelta.attributionScore <= 0.25,
   "shared UID delta stays non-restrictable and low-attribution");

  // Epoch change (new charge cycle)
  String newEpoch = next.replace("2026-12-28-10-00-00", "2026-12-28-18-00-00");
  BatteryStatsParser.DiffResult epDiff = BatteryStatsParser.diff(r1, BatteryStatsParser.parse(newEpoch, "eg.kareem.pulse.save"));
  ok(epDiff.resetDetected && "epoch_changed".equals(epDiff.resetReason), "epoch change detected");

  // Format mismatch (text vs checkin)
  BatteryStatsParser.Report chk = new BatteryStatsParser.Report();
  chk.sourceFormat = "checkin";
  chk.epoch = r1.epoch;
  chk.timeOnBatteryMs = r2.timeOnBatteryMs;
  chk.realtimeMs = r2.realtimeMs;
  chk.uptimeMs = r2.uptimeMs;
  chk.topApps.addAll(r2.topApps);
  BatteryStatsParser.DiffResult fmtDiff = BatteryStatsParser.diff(r1, chk);
  ok(fmtDiff.resetDetected && "format_mismatch".equals(fmtDiff.resetReason), "format mismatch rejected");

  // Truncated snapshot
  BatteryStatsParser.Report trunc = BatteryStatsParser.parse(next, "eg.kareem.pulse.save");
  trunc.truncated = true;
  BatteryStatsParser.DiffResult trDiff = BatteryStatsParser.diff(r1, trunc);
  ok(trDiff.resetDetected && "truncated".equals(trDiff.resetReason), "truncated snapshot rejected");

  // Counter discontinuity: uptime rollback even though timeOnBatteryMs increased
  String uptimeDrop = next.replace("50m 0s uptime", "10m 0s uptime");
  BatteryStatsParser.DiffResult upDiff = BatteryStatsParser.diff(r1, BatteryStatsParser.parse(uptimeDrop, "eg.kareem.pulse.save"));
  ok(upDiff.resetDetected && "counter_discontinuity".equals(upDiff.resetReason), "uptime rollback detected");

  // Per-app counter discontinuity: jobCount decreases -> app skipped from pairedApps
  String jobDrop = next.replace("(18 times)", "(2 times)");
  BatteryStatsParser.DiffResult jobDiff = BatteryStatsParser.diff(r1, BatteryStatsParser.parse(jobDrop, "eg.kareem.pulse.save"));
  boolean foundAlpha = false;
  for (BatteryStatsParser.AppDrain a : jobDiff.pairedApps) if ("u0a200".equals(a.uid)) foundAlpha = true;
  ok(!foundAlpha, "per-app jobCount rollback excludes inconsistent app from diff");
 }

 private static void testCheckinEpochAndCounters() {
  String checkin1 = "9,0,i,uid,u0a300,com.example.chk\n"
   + "9,0,l,bt,1,7200000,1800000,7200000,1800000,1735000000000,3600000,600000\n"
   + "9,u0a300,l,cpu,120000,60000\n"
   + "9,u0a300,l,fg,300000,4\n"
   + "9,u0a300,l,jb,sync,10000,7\n"
   + "9,u0a300,l,wua,alarm,9\n"
   + "9,u0a300,l,sr,1,45000,2\n"
   + "9,u0a300,l,wl,BgLock,0,f,0,0,0,0,180000,p,5,0\n"
   + "9,u0a300,l,pwi,uid,95.5\n";
  BatteryStatsParser.Report c1 = BatteryStatsParser.parse(checkin1, "eg.kareem.pulse.save");
  ok("checkin:1735000000000".equals(c1.epoch), "BUG-10: checkin extracts startClockTime epoch");
  ok(c1.topApps.size() == 1, "checkin parsed single app");
  BatteryStatsParser.AppDrain app = c1.topApps.get(0);
  ok(Math.abs(app.mah - 95.5) < 0.01, "checkin pwi mAh parsed");
  ok(app.cpuMs == 180000L && app.fgMs == 300000L && app.jobCount == 7 && app.alarmWakeups == 9 && app.sensorMs == 45000L && app.wakelockMs == 180000L,
   "BUG-10: checkin preserves cpu/fg/jb/wua/sr/wl even after pwi");

  // Different startClockTime epoch -> reset detected
  String checkin2 = checkin1
   .replace("1735000000000", "1735040000000")
   .replace("7200000,1800000,7200000", "9000000,2000000,9000000");
  BatteryStatsParser.Report c2 = BatteryStatsParser.parse(checkin2, "eg.kareem.pulse.save");
  BatteryStatsParser.DiffResult cd = BatteryStatsParser.diff(c1, c2);
  ok(cd.resetDetected && "epoch_changed".equals(cd.resetReason), "BUG-10: checkin detects reset across cycles");
 }

 private static void testPostScanDrainCapAndFgBg() {
  // BUG-20: bogus 99999 mAh line appears BEFORE Computed drain: 500
  String raw = "Time on battery: 3h 0m 0s realtime, 1h 0m 0s uptime\n"
   + "Estimated power use (mAh):\n"
   + "  UID u0a500: 99999.0\n"
   + "  UID u0a501: 110.0 fg: 70.0 bg: 40.0\n"
   + "  Computed drain: 500\n"
   + "u0a500:\n  Apk com.example.bogus:\n"
   + "u0a501:\n  Apk com.example.real:\n";
  BatteryStatsParser.Report r = BatteryStatsParser.parse(raw, "eg.kareem.pulse.save");
  ok(r.topApps.size() == 1 && "u0a501".equals(r.topApps.get(0).uid),
   "BUG-20: oversize UID before Computed drain is excluded");
  BatteryStatsParser.AppDrain real = r.topApps.get(0);
  ok(Math.abs(real.fgMah - 70.0) < 0.01 && Math.abs(real.bgMah - 40.0) < 0.01 && real.backgroundEvidence,
   "inline fg:/bg: mAh parsed and sets backgroundEvidence");
  ok(real.attributionScore >= 0.85, "single non-shared app with mAh+bg evidence scores high");
 }

 private static void testSharedSystemNegativeUids() {
  ok(UidResolver.classifyKind("-1") == UidResolver.KIND_UNKNOWN, "negative UID classified UNKNOWN, not SYSTEM");
  ok(UidResolver.classifyKind("-100") == UidResolver.KIND_UNKNOWN, "negative -100 classified UNKNOWN");
  ok(UidResolver.classifyKind("u10s1000") == UidResolver.KIND_SYSTEM, "u10s1000 classified SYSTEM");
  ok(UidResolver.parseUserId("u10s1000") == 10, "u10s1000 userId == 10");

  UidResolver.UidInfo shared = UidResolver.resolve("u0a444", Arrays.asList("com.a.one", "com.a.two"));
  ok(shared.sharedGroup && !shared.restrictable && "low".equals(shared.attributionConfidence),
   "shared UID group is non-restrictable and low-confidence");
  ok(!shared.displayLabel.equals("com.a.one"), "shared UID label never blames one package");

  UidResolver.UidInfo sys = UidResolver.resolve("1000", Collections.singletonList("android"));
  ok(sys.kind == UidResolver.KIND_SYSTEM && !sys.restrictable, "system UID 1000 non-restrictable");
 }

 private static void testWakelockEngineAttributionAndWindow() {
  // ML-06: third-party alarm wakelock must NOT be marked legitimate
  ok(!WakelockEngine.isLikelyLegitimate("com.ads.AlarmWakeLock"), "ad alarm wakelock not marked legit");
  ok(WakelockEngine.isLikelyLegitimate("AlarmClockAlert"), "AlarmClock marked legit");
  ok(WakelockEngine.isLikelyLegitimate("AudioMix"), "AudioMix marked legit");

  // Missing/short window must NOT fabricate hrs=1.0 rates
  BatteryStatsParser.Report shortRep = new BatteryStatsParser.Report();
  shortRep.timeOnBatteryMs = 30000L; // 30s < 60s threshold
  shortRep.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a90", "SyncLock", 120000L, 10, false));
  shortRep.uidToPkgs.put("u0a90", Arrays.asList("com.pkg.one", "com.pkg.two"));
  shortRep.uidAlarms.put("u0a90", 20);
  WakelockEngine.Report wr = WakelockEngine.analyze(shortRep);
  ok(wr.topPartial.get(0).minPerHr == -1.0 && wr.topPartial.get(0).countPerHr == -1.0,
   "ML-06: short window reports -1 rates instead of fabricating /hr");
  ok(wr.topPartial.get(0).tag.equals(Lang.pick("Insufficient window", "نافذة غير كافية")),
   "ML-06: short window tagged Insufficient window");
  ok(!wr.topPartial.get(0).owner.equals("com.pkg.one"),
   "ML-06: wakelock owner uses UidResolver group label for shared UID");
  ok(!wr.topAlarms.get(0).owner.equals("com.pkg.one") && wr.topAlarms.get(0).countPerHr == -1.0,
   "ML-06: alarm owner uses UidResolver group label and -1 rate on short window");
 }

 private static void testIdleAnalyzerWhitelistAndCorruption() {
  // BUG-11: count actual indented packages deduplicated across sections
  String idle = "mDeepEnabled=true\n"
   + "mState=IDLE\n"
   + "Whitelist user apps:\n"
   + "  com.app.one\n"
   + "  com.app.two,10123\n"
   + "Whitelist (except idle) system apps:\n"
   + "  com.app.two\n"
   + "  com.sys.three\n"
   + "mLightState=ACTIVE\n";
  IdleAnalyzer.DozeState dz = IdleAnalyzer.parseDeviceIdle(idle);
  ok(dz.whitelistCount == 3, "BUG-11: counted 3 unique whitelisted packages (got " + dz.whitelistCount + ")");

  // Corrupted uptimeMs > realtimeMs -> unknown instead of silently clamped 0% sleep
  BatteryStatsParser.Report bad = new BatteryStatsParser.Report();
  bad.realtimeMs = 3600000L;
  bad.uptimeMs = 7200000L;
  IdleAnalyzer.IdleReport ir = IdleAnalyzer.analyze(bad, 10);
  ok("unknown".equals(ir.verdict) && ir.deepSleepPct == -1.0, "corrupted uptime > realtime returns unknown");
 }

 private static void testIntervalEngineChargingDupClockStale() {
  long t0 = 1_700_000_000_000L;
  long t1 = t0 + 3600_000L;
  long e0 = 100_000L;
  long e1 = e0 + 3600_000L;

  // Charging boundaries
  ok(!IntervalEngine.evaluateInterval(t0, t1, e0, e1, 80, 76, 3000000L, 2800000L, true, false, false, false, null, false, 1, 1).valid,
   "wasCharging rejected");
  ok(!IntervalEngine.evaluateInterval(t0, t1, e0, e1, 80, 76, 3000000L, 2800000L, false, true, false, false, null, false, 1, 1).valid,
   "isCharging rejected");
  ok("level_rose".equals(IntervalEngine.evaluateInterval(t0, t1, e0, e1, 70, 72, 3000000L, 2900000L, false, false, false, false, null, false, 1, 1).invalidReason),
   "level rise rejected");
  ok("counter_rose_charge".equals(IntervalEngine.evaluateInterval(t0, t1, e0, e1, 80, 78, 3000000L, 3050000L, false, false, false, false, null, false, 1, 1).invalidReason),
   "hidden charge burst via counter rise rejected");

  // Level out of range & missing
  ok("level_missing".equals(IntervalEngine.evaluateInterval(t0, t1, e0, e1, -1, 78, -1, -1, false, false, false, false, null, false, 1, 1).invalidReason),
   "missing start level rejected");
  ok("level_out_of_range".equals(IntervalEngine.evaluateInterval(t0, t1, e0, e1, 105, 90, -1, -1, false, false, false, false, null, false, 1, 1).invalidReason),
   "level > 100 rejected");

  // Counter reset & reboot & clock jump
  ok("counter_reset".equals(IntervalEngine.evaluateInterval(t0, t1, e0, e1, 80, 78, 3000000L, 200000L, false, false, false, false, null, false, 1, 1).invalidReason),
   "fuel gauge reset rejected");
  ok("reboot_detected".equals(IntervalEngine.evaluateInterval(t0, t1, 500000L, 100000L, 80, 78, -1, -1, false, false, false, false, null, false, 1, 1).invalidReason),
   "reboot elapsed rollback rejected");
  ok("clock_jump".equals(IntervalEngine.evaluateInterval(t0, t1, e0, e0 + 1800_000L, 80, 78, -1, -1, false, false, false, false, null, false, 1, 1).invalidReason),
   "wall clock vs elapsedRealtime jump rejected");

  // Stale snapshot helper
  ok(IntervalEngine.isSnapshotStale(0L, t1, 3600_000L), "zero timestamp is stale");
  ok(IntervalEngine.isSnapshotStale(t1 + 60_000L, t1, 3600_000L), "future timestamp is stale");
  ok(IntervalEngine.isSnapshotStale(t0, t0 + 7200_000L, 3600_000L), "expired timestamp is stale");
  ok(!IntervalEngine.isSnapshotStale(t0, t0 + 1800_000L, 3600_000L), "fresh timestamp accepted");

  // Duplicate sample deduplication & insufficient history in summarize()
  Model.Point p1 = new Model.Point(t1, 2, 0, 1, 0, 32.0, 1.0, 1.2, 60, 80, 79, -1, 1, 0, 0.0, 4000, 3000000L, -60, 4, 0, 60.0);
  Model.Point p1Dup = new Model.Point(t1, 2, 0, 1, 0, 32.0, 1.0, 1.2, 60, 80, 79, -1, 1, 0, 0.0, 4000, 3000000L, -60, 4, 0, 60.0);
  Model.Point pMixedOvernight = new Model.Point(t1 + 3600_000L, 3, 0, 1, 0, 32.0, 1.2, 6.0, 60, 79, 73, -1, 1, 0, 0.50, 3980, 2900000L, -60, 4, 1, 300.0);
  IntervalEngine.Summary sum = IntervalEngine.summarize(Arrays.asList(p1, p1Dup, pMixedOvernight), t0);
  ok(sum.totalSamples == 2, "duplicate sample filtered out of summarize()");
  ok(sum.totalMin == 120, "duplicate sample did not inflate totalMin");
  ok(sum.overnightSamples == 1 && Math.abs(sum.overnightRate - 1.2) < 0.01,
   "mixed 50% screen-on row excluded from overnightRate despite legacy screenOn=0");
  ok("insufficient".equals(sum.confidence), "2 samples honestly rated insufficient");
 }

 private static void testLegacyMigrationCodec() {
  // Legacy v0.1 sample format migration preserves valid points and skips malformed entries
  String raw = "10,0,4.5,5.0;corrupt;22,1,2.0,1.5";
  List<Model.Point> parsed = DataCodec.parseLegacyV1(raw);
  ok(parsed.size() == 2, "legacy v1 migration parses 2 valid points and skips corrupt entry");
  ok(parsed.get(0).hour == 10 && parsed.get(0).saver == 0 && Math.abs(parsed.get(0).rate - 5.0) < 0.01,
   "first legacy point preserved accurately");
  ok(parsed.get(1).hour == 22 && parsed.get(1).saver == 1 && Math.abs(parsed.get(1).rate - 1.5) < 0.01,
   "second legacy point preserved accurately");
 }
}
