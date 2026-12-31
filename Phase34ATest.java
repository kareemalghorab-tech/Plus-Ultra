package eg.kareem.pulse;

import java.util.*;

/**
 * Deterministic pure-Java regression suite for Plus Ultra 3.4 (3.4A + 3.4B + 3.4C).
 * Runs in both EN and AR via bash test.sh.
 */
public class Phase34ATest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  passed = 0;
  testOverallVsScreenOffDeepSleep();
  testInconsistentAndNonfiniteIdleSubsets();
  testUid1000AndSharedWakelockAttribution();
  testOverlappingLocksBoundedAndFlagged();
  testCallMediaNavigationGuards();
  testManualNavGuardExpiry();
  testFreshnessCurrentVsHistorical();
  testPromptWindowSeparationAndCoverage();
  testRadioGenAndIdleBaselineSeparation34B();
  testStrictlyPriorCalibrationAndLeakage34C();
  testOutcomeCountsAndErrorLogRoundTrip34C();
  System.out.println("Phase34ATest passed " + passed + " checks (" + (Lang.ar ? "ar" : "en") + ")");
 }

 private static void testOverallVsScreenOffDeepSleep() {
  BatteryStatsParser.Report r = new BatteryStatsParser.Report();
  r.timeOnBatteryMs = 10 * 3600_000L;
  r.realtimeMs = 10 * 3600_000L;
  r.uptimeMs = 4 * 3600_000L;          // 60.0% overall deep sleep
  r.screenOffMs = 5 * 3600_000L;       // 300 min screen-off
  r.screenOffAwakeMs = 36 * 60_000L;   // 88.0% screen-off sleep

  IdleAnalyzer.IdleReport ir = IdleAnalyzer.analyze(r, 20);
  ok(Math.abs(ir.deepSleepPct - 60.0) < 0.01, "overall deep sleep is 60%");
  ok(Math.abs(ir.screenOffSleepPct - 88.0) < 0.01, "screen-off sleep is 88%");
  ok(ir.screenOffAdequate, "300 min screen-off is adequate");
  ok(!ir.idleWarning, "60% overall vs 88% screen-off MUST NOT emit idle warning");
  ok("strong".equals(ir.verdict), "healthy 88% screen-off diagnosed strong");
  ok(ir.overallNote.contains("60.0%") && ir.overallNote.contains("88.0%"), "overallNote distinguishes both percentages");
  ok(!ir.summaryAr.toLowerCase(Locale.ROOT).contains("idle warning (supported)"), "no warning text for 88% screen-off");

  BatteryStatsParser.Report shortOff = new BatteryStatsParser.Report();
  shortOff.timeOnBatteryMs = 4 * 3600_000L;
  shortOff.realtimeMs = 4 * 3600_000L;
  shortOff.uptimeMs = 2 * 3600_000L;
  shortOff.screenOffMs = 10 * 60_000L;
  shortOff.screenOffAwakeMs = 5 * 60_000L;
  IdleAnalyzer.IdleReport irShort = IdleAnalyzer.analyze(shortOff, 10);
  ok(!irShort.screenOffAdequate && !irShort.idleWarning, "short screen-off window MUST NOT emit idle warning");
  ok("unknown".equals(irShort.verdict), "short screen-off returns unknown");

  BatteryStatsParser.Report noOff = new BatteryStatsParser.Report();
  noOff.timeOnBatteryMs = 4 * 3600_000L;
  noOff.realtimeMs = 4 * 3600_000L;
  noOff.uptimeMs = (long) (2.2 * 3600_000L);
  noOff.screenOffMs = 0;
  noOff.screenOffAwakeMs = -1;
  IdleAnalyzer.IdleReport irNoOff = IdleAnalyzer.analyze(noOff, 5);
  ok(!irNoOff.screenOffAdequate && !irNoOff.idleWarning, "missing screen-off data never emits idle warning");
  ok("unknown".equals(irNoOff.verdict), "missing screen-off returns unknown");

  BatteryStatsParser.Report badOff = new BatteryStatsParser.Report();
  badOff.timeOnBatteryMs = 8 * 3600_000L;
  badOff.realtimeMs = 8 * 3600_000L;
  badOff.uptimeMs = 2 * 3600_000L;
  badOff.screenOffMs = 120 * 60_000L;
  badOff.screenOffAwakeMs = 48 * 60_000L;
  IdleAnalyzer.IdleReport irBad = IdleAnalyzer.analyze(badOff, 40);
  ok(irBad.screenOffAdequate && irBad.idleWarning, "adequate 120 min screen-off at 60% emits idle warning");
  ok("strong".equals(irBad.verdict), "supported low screen-off verdict is strong");

  BatteryStatsParser.Report modOff = new BatteryStatsParser.Report();
  modOff.timeOnBatteryMs = 6 * 3600_000L;
  modOff.realtimeMs = 6 * 3600_000L;
  modOff.uptimeMs = 2 * 3600_000L;
  modOff.screenOffMs = 60 * 60_000L;
  modOff.screenOffAwakeMs = 15 * 60_000L;
  IdleAnalyzer.IdleReport irMod = IdleAnalyzer.analyze(modOff, 10);
  ok(irMod.screenOffAdequate && !irMod.idleWarning, "75% screen-off does not emit critical idle warning");
 }

 private static void testInconsistentAndNonfiniteIdleSubsets() {
  // Exact independent repro: realtime=3600000 uptime=1200000 screenOff=7200000 screenOffAwake=6000000
  BatteryStatsParser.Report repro = new BatteryStatsParser.Report();
  repro.realtimeMs = 3600000;
  repro.uptimeMs = 1200000;
  repro.screenOffMs = 7200000;
  repro.screenOffAwakeMs = 6000000;
  IdleAnalyzer.IdleReport ir = IdleAnalyzer.analyze(repro, 5);
  ok(!ir.idleWarning, "repro screenOff>realtime MUST NOT emit idle warning");
  ok(!ir.screenOffAdequate, "repro screenOff>realtime MUST NOT be adequate");
  ok(ir.screenOffSleepPct == -1, "repro screenOff>realtime returns -1 screenOffSleepPct");
  ok("unknown".equals(ir.verdict), "repro returns unknown verdict");
  ok(ir.overallNote.contains("inconsistent") || ir.overallNote.contains("غير متسق"),
   "repro note flags inconsistent subset");

  // screenOffAwake > uptime
  BatteryStatsParser.Report badAwake = new BatteryStatsParser.Report();
  badAwake.realtimeMs = 7200000;
  badAwake.uptimeMs = 1200000;
  badAwake.screenOffMs = 3600000;
  badAwake.screenOffAwakeMs = 2400000;
  IdleAnalyzer.IdleReport irAw = IdleAnalyzer.analyze(badAwake, 5);
  ok(!irAw.idleWarning && irAw.screenOffSleepPct == -1 && "unknown".equals(irAw.verdict),
   "screenOffAwake > uptime rejected");

  // screenOnAwake (uptime - offAwake) > screenOn (realtime - off)
  BatteryStatsParser.Report badOn = new BatteryStatsParser.Report();
  badOn.realtimeMs = 7200000;
  badOn.uptimeMs = 4000000;
  badOn.screenOffMs = 6000000;       // screenOn = 1200000
  badOn.screenOffAwakeMs = 1000000;  // screenOnAwake = 3000000 > 1200000
  IdleAnalyzer.IdleReport irOn = IdleAnalyzer.analyze(badOn, 5);
  ok(!irOn.idleWarning && irOn.screenOffSleepPct == -1 && "unknown".equals(irOn.verdict),
   "screenOnAwake > screenOn rejected");

  // Nonfinite values (NaN / Infinity / -Infinity)
  double[] badVals = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
  for (double bv : badVals) {
   BatteryStatsParser.Report nf1 = new BatteryStatsParser.Report();
   nf1.realtimeMs = bv; nf1.uptimeMs = 1000;
   ok(!IdleAnalyzer.analyze(nf1, 0).idleWarning && IdleAnalyzer.analyze(nf1, 0).deepSleepPct == -1,
    "nonfinite realtime rejected");
   BatteryStatsParser.Report nf2 = new BatteryStatsParser.Report();
   nf2.realtimeMs = 3600000; nf2.uptimeMs = bv;
   ok(!IdleAnalyzer.analyze(nf2, 0).idleWarning && IdleAnalyzer.analyze(nf2, 0).deepSleepPct == -1,
    "nonfinite uptime rejected");
   BatteryStatsParser.Report nf3 = new BatteryStatsParser.Report();
   nf3.realtimeMs = 7200000; nf3.uptimeMs = 1200000; nf3.screenOffMs = bv; nf3.screenOffAwakeMs = 600000;
   ok(!IdleAnalyzer.analyze(nf3, 0).idleWarning && IdleAnalyzer.analyze(nf3, 0).screenOffSleepPct == -1,
    "nonfinite screenOffMs rejected");
   BatteryStatsParser.Report nf4 = new BatteryStatsParser.Report();
   nf4.realtimeMs = 7200000; nf4.uptimeMs = 1200000; nf4.screenOffMs = 3600000; nf4.screenOffAwakeMs = bv;
   ok(!IdleAnalyzer.analyze(nf4, 0).idleWarning && IdleAnalyzer.analyze(nf4, 0).screenOffSleepPct == -1,
    "nonfinite screenOffAwakeMs rejected");
  }
 }

 private static void testUid1000AndSharedWakelockAttribution() {
  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 2 * 3600_000L;
  bs.realtimeMs = bs.timeOnBatteryMs;
  bs.uidToPkg.put("1000", "com.android.settings");
  bs.uidToPkgs.put("1000", Arrays.asList("com.android.settings", "android", "com.samsung.android.svc"));
  bs.uidToPkg.put("u0a123", "com.shared.alpha");
  bs.uidToPkgs.put("u0a123", Arrays.asList("com.shared.alpha", "com.shared.beta"));
  bs.uidToPkg.put("u0a555", "com.solo.app");
  bs.uidToPkgs.put("u0a555", Collections.singletonList("com.solo.app"));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("1000", "PowerManagerService.WakeLocks", 20 * 60_000L, 12, false));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a123", "SharedSync", 10 * 60_000L, 5, false));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a555", "SoloSync", 5 * 60_000L, 3, false));
  bs.uidAlarms.put("1000", 30);

  ok(!BatteryStatsParser.resolveWakelockOwner(bs, "1000").equals("com.android.settings"), "UID 1000 not blamed on settings");
  ok(BatteryStatsParser.isSharedOrSystemOwner(bs, "1000"), "UID 1000 flagged shared/system");
  ok(!BatteryStatsParser.resolveWakelockOwner(bs, "u0a123").equals("com.shared.alpha"), "shared UID not blamed on first pkg");
  ok("com.solo.app".equals(BatteryStatsParser.resolveWakelockOwner(bs, "u0a555")), "solo app resolves cleanly");

  WakelockEngine.Report wl = WakelockEngine.analyze(bs);
  ok(wl.topPartial.get(0).ownerSystem && wl.topPartial.get(1).ownerShared, "WakelockEngine preserves system/shared flags");
  ok(wl.topAlarms.get(0).ownerSystem, "UID 1000 alarm marked system");
 }

 private static void testOverlappingLocksBoundedAndFlagged() {
  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 50 * 60_000L;
  bs.realtimeMs = 50 * 60_000L;
  bs.uidToPkgs.put("u0a700", Collections.singletonList("com.example.overlap"));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a700", "LockA", 40 * 60_000L, 4, false));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a700", "LockB", 40 * 60_000L, 4, false));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a700", "LockC", 75 * 60_000L, 2, false));

  WakelockEngine.Report wl = WakelockEngine.analyze(bs);
  ok(wl.partialOverlapPossible && wl.partialCappedSumMs == 50 * 60_000L, "concurrent locks bounded to 50m window");
  ok(wl.topPartial.get(2).cappedToWindow && wl.topPartial.get(2).minPerHr <= 60.0 + 1e-9, "minPerHr capped at 60/hr");
  BatteryStatsParser.AppDrain ad = new BatteryStatsParser.AppDrain("u0a700", "com.example.overlap", 10.0);
  ad.wakelockMs = 80 * 60_000L;
  ok(ad.effectiveWakelockMs(50 * 60_000L) == 50 * 60_000L, "AppDrain.effectiveWakelockMs caps to window");
 }

 private static void testCallMediaNavigationGuards() {
  long offLong = 60 * 60_000L;
  ScreenOffOptimizer.Decision callDec = ScreenOffOptimizer.step(false, false, true, false, false, offLong, 3.0, 2, true);
  ok(ScreenOffOptimizer.STAGE_OBSERVE.equals(callDec.stage) && !callDec.allowApply, "active call blocks idle restriction");
  ScreenOffOptimizer.Decision mediaDec = ScreenOffOptimizer.step(false, false, false, true, false, offLong, 3.0, 2, true);
  ok(ScreenOffOptimizer.STAGE_OBSERVE.equals(mediaDec.stage) && !mediaDec.allowApply, "active media blocks idle restriction");
  ScreenOffOptimizer.Decision navDec = ScreenOffOptimizer.step(false, false, false, false, true, offLong, 3.0, 2, true);
  ok(ScreenOffOptimizer.STAGE_OBSERVE.equals(navDec.stage) && !navDec.allowApply, "active nav blocks idle restriction");
  ok(!navDec.reasonAr.equals(mediaDec.reasonAr), "nav guard distinct from media");
  ok(ScreenOffOptimizer.step(false, false, false, false, false, offLong, 3.0, 2, true).allowApply, "idle applies when clear");
 }

 private static void testManualNavGuardExpiry() {
  long now = 1_800_000_000_000L;
  ok(ScreenOffOptimizer.computeNavGuardExpiry(now, 0L) == 0L, "0 duration disables guard");
  long exp = ScreenOffOptimizer.computeNavGuardExpiry(now, 60 * 60_000L);
  ok(ScreenOffOptimizer.isNavGuardActive(exp, now + 10_000L), "guard active before expiry");
  ok(ScreenOffOptimizer.navGuardRemainingMin(exp, now + 30 * 60_000L) == 30L, "remaining min accurate");
  ok(!ScreenOffOptimizer.isNavGuardActive(exp, exp), "guard expires exactly at deadline");
  ok(!ScreenOffOptimizer.isNavGuardActive(exp, exp + 1000L), "guard inactive after expiry");
  long clamped = ScreenOffOptimizer.computeNavGuardExpiry(now, 24 * 3600_000L);
  ok(clamped == now + ScreenOffOptimizer.MAX_NAV_GUARD_MS, "duration clamped to max 8h");
  ok(!ScreenOffOptimizer.isNavGuardActive(exp, now - 10 * 3600_000L), "wild backward clock jump fails safe");
 }

 private static void testFreshnessCurrentVsHistorical() {
  long now = 1_800_000_000_000L;
  ok("current".equals(BatteryStatsParser.freshnessCode(now - 5 * 60_000L, now, 60 * 60_000L, false)), "5m old is current");
  ok("historical".equals(BatteryStatsParser.freshnessCode(now - 90 * 60_000L, now, 60 * 60_000L, false)), "90m old is historical");
  ok("historical".equals(BatteryStatsParser.freshnessCode(now - 1000L, now, 60 * 60_000L, true)), "imported always historical");
  ok("unavailable".equals(BatteryStatsParser.freshnessCode(0L, now, 60 * 60_000L, false)), "missing ts unavailable");
 }

 private static void testPromptWindowSeparationAndCoverage() {
  IntervalEngine.Summary s = new IntervalEngine.Summary(
   12, 720, 2.5, 8.0, 120, 1.1, 480, 4.0, 120, 2.0, 600, 3.5, 120, 1.1, 8, -1, 0.05, "medium"
  );
  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 10 * 3600_000L;
  bs.realtimeMs = 10 * 3600_000L;
  bs.uptimeMs = 4 * 3600_000L;
  bs.screenOffMs = 5 * 3600_000L;
  bs.screenOffAwakeMs = 36 * 60_000L;
  bs.topApps.add(new BatteryStatsParser.AppDrain("1000", "Android System (UID 1000)", 120.0, true, false, "none", "", Collections.emptyList(), true, UidResolver.KIND_SYSTEM, 0.0));
  String prompt = ChatGptBridge.buildPromptReport("Plus Ultra 3.4-beta", "Last 24h", s, PowerMode.SMART_AI, bs, true, "historical");
  ok(prompt.contains("720") && prompt.contains("--charged"), "prompt separates window & coverage");
  ok(prompt.contains("60.0%") && prompt.contains("88.0%"), "prompt distinguishes overall vs screen-off");
 }

 private static void testRadioGenAndIdleBaselineSeparation34B() {
  // Observed-only cellular generation
  ok("5G".equals(DrainAnomalyEngine.mapDataNetworkGen(20)), "NR maps to 5G");
  ok("4G".equals(DrainAnomalyEngine.mapDataNetworkGen(13)), "LTE maps to 4G");
  ok("unknown".equals(DrainAnomalyEngine.mapDataNetworkGen(0)), "unknown stays unknown");
  ok("unknown".equals(DrainAnomalyEngine.mapDataNetworkGen(-1)), "negative stays unknown");
  ok("wifi".equals(IntervalEngine.classifyRadioLabel(IntervalEngine.NET_WIFI, "5G", false)), "wifi ignores stale cellGen");
  ok("cell_5g".equals(IntervalEngine.classifyRadioLabel(IntervalEngine.NET_CELLULAR, "5G", false)), "observed 5G labeled cell_5g");
  ok("cell_4g".equals(IntervalEngine.classifyRadioLabel(IntervalEngine.NET_CELLULAR, "4G", false)), "observed 4G labeled cell_4g");
  ok("cell".equals(IntervalEngine.classifyRadioLabel(IntervalEngine.NET_CELLULAR, "unknown", false)), "unobserved gen stays generic cell");
  ok("mixed".equals(IntervalEngine.classifyRadioLabel(IntervalEngine.NET_CELLULAR, "5G", true)), "mixed transport labeled mixed");
  ok("unknown".equals(IntervalEngine.classifyRadioLabel(IntervalEngine.NET_UNKNOWN, "unknown", false)), "unknown net labeled unknown");

  // Screen-on fraction > 5% MUST be mixed, NOT screen_off / overnight idle!
  long t0 = 1_700_000_000_000L;
  Model.Point p15 = new Model.Point(t0, 3, 0, 0, 0, 28.0, 1.0, 4.0, 60, 80, 76, -1, 1, 0, 0.15, 4000, 3000000, -60, -1, 0, -1);
  ok(DrainAnomalyEngine.REGIME_MIXED.equals(DrainAnomalyEngine.classifyRegime(p15)), "15% screen-on is MIXED, never idle");
  Model.Point pPureOff = new Model.Point(t0, 3, 0, 0, 0, 28.0, 1.0, 0.8, 60, 80, 79, -1, 1, 0, 0.03, 4000, 3000000, -60, -1, 0, -1);
  ok(DrainAnomalyEngine.REGIME_OVERNIGHT.equals(DrainAnomalyEngine.classifyRegime(pPureOff)), "3% screen-on overnight is idle");

  ArrayList<Model.Point> idleHist = new ArrayList<>();
  for (int i = 0; i < 8; i++) {
   idleHist.add(new Model.Point(t0 - (i + 2) * 3600_000L, 3, 0, 0, 0, 28.0, 0.7, 0.7, 45, 80, 79, -1, 1, 0, 0.0, 4000, 3000000, -60, -1, 0, -1));
  }
  DrainAnomalyEngine.Result res = DrainAnomalyEngine.evaluate(p15, idleHist);
  ok(DrainAnomalyEngine.STATUS_INSUFFICIENT.equals(res.status), "15% screen-on interval NOT compared against overnight idle baseline");
 }

 private static void testStrictlyPriorCalibrationAndLeakage34C() {
  long tTarget = 1_800_000_000_000L;
  // Cold start: 0 records -> insufficient
  ForecastEngine.CalibratedUncertainty cold0 = ForecastEngine.calibrateFromStrictlyPrior(
   tTarget, "screen_off", "wifi", 1.2, Collections.emptyList());
  ok(!cold0.sufficient && "insufficient".equals(cold0.status) && cold0.p80AbsError == -1, "cold start 0 returns insufficient");

  // Build 4 strictly prior screen_off/wifi records -> still insufficient (< 5)
  ArrayList<ForecastEngine.ContextErrorRecord> recs = new ArrayList<>();
  for (int i = 1; i <= 4; i++) {
   long outTs = tTarget - i * 3600_000L;
   recs.add(new ForecastEngine.ContextErrorRecord(outTs - 1800_000L, outTs, "screen_off", "wifi", 1.5, 1.0));
  }
  ForecastEngine.CalibratedUncertainty cold4 = ForecastEngine.calibrateFromStrictlyPrior(
   tTarget, "screen_off", "wifi", 1.2, recs);
  ok(!cold4.sufficient && cold4.priorMatchedCount == 4, "4 prior matched records still insufficient");

  // Add 1 more strictly prior screen_off/wifi record (5 total) -> calibrated!
  long out5 = tTarget - 5 * 3600_000L;
  recs.add(new ForecastEngine.ContextErrorRecord(out5 - 1800_000L, out5, "screen_off", "wifi", 2.0, 1.0)); // err=+1.0
  // Add screen_on records with huge error -> must NOT contaminate screen_off!
  for (int i = 1; i <= 6; i++) {
   long onTs = tTarget - i * 3600_000L;
   recs.add(new ForecastEngine.ContextErrorRecord(onTs - 1800_000L, onTs, "screen_on", "wifi", 20.0, 1.0));
  }
  ForecastEngine.CalibratedUncertainty baseCal = ForecastEngine.calibrateFromStrictlyPrior(
   tTarget, "screen_off", "wifi", 1.2, recs);
  ok(baseCal.sufficient && "screen_off/wifi".equals(baseCal.stratumUsed) && baseCal.priorMatchedCount == 5,
   "5 strictly prior screen_off/wifi records calibrate cleanly");
  ok(Math.abs(baseCal.mae - 0.6) < 0.001, "exact MAE = (4*0.5 + 1.0)/5 = 0.6");
  ok(Math.abs(baseCal.bias - 0.6) < 0.001, "exact bias = +0.6");
  ok(Math.abs(baseCal.p80AbsError - 0.5) < 0.001, "empirical p80 = 0.5");

  // FUTURE LEAKAGE TEST: add records with outcomeTs == tTarget and outcomeTs > tTarget with HUGE errors!
  ArrayList<ForecastEngine.ContextErrorRecord> poisoned = new ArrayList<>(recs);
  poisoned.add(new ForecastEngine.ContextErrorRecord(tTarget - 3600_000L, tTarget, "screen_off", "wifi", 30.0, 0.0));
  poisoned.add(new ForecastEngine.ContextErrorRecord(tTarget + 1000L, tTarget + 3600_000L, "screen_off", "wifi", 30.0, 0.0));
  ForecastEngine.CalibratedUncertainty afterPoison = ForecastEngine.calibrateFromStrictlyPrior(
   tTarget, "screen_off", "wifi", 1.2, poisoned);
  ok(afterPoison.priorMatchedCount == baseCal.priorMatchedCount
   && Math.abs(afterPoison.mae - baseCal.mae) < 1e-12
   && Math.abs(afterPoison.bias - baseCal.bias) < 1e-12
   && Math.abs(afterPoison.p80AbsError - baseCal.p80AbsError) < 1e-12,
   "future/equal-timestamp errors MUST NOT leak into calibration");
 }

 private static void testOutcomeCountsAndErrorLogRoundTrip34C() {
  ForecastEngine.ErrorLog log = new ForecastEngine.ErrorLog();
  long t0 = 1_700_000_000_000L;
  for (int i = 0; i < 6; i++) {
   long s = t0 + i * 3600_000L;
   long e = s + 1800_000L;
   IntervalEngine.IntervalResult ir = new IntervalEngine.IntervalResult(
    true, "", s, e, 1800_000L, 0L, 1800_000L, 0.0,
    IntervalEngine.CLASS_SCREEN_OFF, IntervalEngine.NET_WIFI, 1.0, -1, "medium");
   ok(log.recordIfCompatible(new ForecastEngine.PendingForecast(s, 80, 1.5, 0.5, "knn"), s, e, ir, 1.0, "screen_off", "wifi"),
    "context-tagged outcome recorded #" + i);
  }
  String ser = log.serialize();
  ForecastEngine.ErrorLog restored = ForecastEngine.ErrorLog.deserialize(ser);
  ok(!restored.recoveredFromCorrupt && restored.size() == 6, "8-field ErrorLog round-trip intact");
  ForecastEngine.CalibratedUncertainty cal = restored.calibrateFor(t0 + 10 * 3600_000L, "screen_off", "wifi", 1.2);
  ok(cal.sufficient && cal.priorMatchedCount == 6 && Math.abs(cal.mae - 0.5) < 0.001,
   "restored ErrorLog calibrates from strictly prior context-matched errors");

  // Backward-compatible 5-field legacy row still parses without error
  ForecastEngine.ErrorLog legacy = ForecastEngine.ErrorLog.deserialize("v=1;ls=1700001800000;e=1700001800000,1.5000,1.0000,0.5000,1");
  ok(!legacy.recoveredFromCorrupt && legacy.size() == 1, "legacy 5-field ErrorLog remains compatible");

  // OutcomeCounts aggregation
  List<FeedbackEngine.ActionEvent> evs = Arrays.asList(
   new FeedbackEngine.ActionEvent("k1", 1L, "com.a", 10100, FeedbackEngine.ACTION_APPLY, "active", "rare", "r", "high", "e", "o", FeedbackEngine.OUTCOME_UNKNOWN, FeedbackEngine.RB_NONE, "", false),
   new FeedbackEngine.ActionEvent("k2", 2L, "com.a", 10100, FeedbackEngine.ACTION_KEEP, "rare", "rare", "r", "high", "e", "o", FeedbackEngine.OUTCOME_IMPROVED, FeedbackEngine.RB_NONE, "", false),
   new FeedbackEngine.ActionEvent("k3", 3L, "com.b", 10101, FeedbackEngine.ACTION_ROLLBACK, "rare", "active", "r", "med", "e", "o", FeedbackEngine.OUTCOME_ROLLED_BACK, FeedbackEngine.RB_DONE, "", true),
   new FeedbackEngine.ActionEvent("k4", 4L, "com.c", 10102, FeedbackEngine.ACTION_UNDO, "rare", "active", "r", "high", "e", "o", FeedbackEngine.OUTCOME_ROLLED_BACK, FeedbackEngine.RB_DONE, "", true)
  );
  ForecastEngine.OutcomeCounts oc = ForecastEngine.summarizeOutcomes(evs);
  ok(oc.total == 4 && oc.applied == 1 && oc.kept == 1 && oc.rolledBack == 2 && oc.unknown == 1 && oc.undo == 1,
   "OutcomeCounts aggregates accurately");
 }
}
