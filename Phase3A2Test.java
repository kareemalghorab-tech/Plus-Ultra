package eg.kareem.pulse;

import java.util.*;

/**
 * End-to-end pure-Java regression suite for Phase 3A.2 (runs in EN & AR via bash test.sh).
 * Exercises the full pipeline:
 *   BatteryStatsParser.parse() -> BatteryStatsParser.diff() / EvidenceValidator.Tracker
 *   -> EvidenceValidator.validateMetricForEvaluation()
 *   -> AdaptiveAi.evaluateVerified() / evaluateWithPerApp() / planWithHibernation()
 */
public class Phase3A2Test {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 private static String makeDump(String epoch, String totalTime, String uptime,
                                String targetMah, String otherMah,
                                String wlLines, String targetExtra, String sharedPkgs) {
  StringBuilder sb = new StringBuilder();
  if (epoch != null && !epoch.isEmpty()) sb.append("Start clock time: ").append(epoch).append("\n");
  sb.append("Time on battery: ").append(totalTime).append(" realtime, ").append(uptime).append(" uptime\n");
  sb.append("Estimated power use (mAh):\n");
  sb.append("  Computed drain: 500\n");
  if (targetMah != null) sb.append("  UID u0a200: ").append(targetMah).append("\n");
  if (otherMah != null) sb.append("  UID u0a201: ").append(otherMah).append("\n");
  if (sharedPkgs != null) sb.append("  UID u0a205: 40.0\n");
  if (wlLines != null) {
   sb.append("All partial wake locks:\n");
   sb.append(wlLines);
  }
  sb.append("u0a200:\n  Apk com.example.target:\n");
  if (targetExtra != null) sb.append(targetExtra);
  sb.append("u0a201:\n  Apk com.example.other:\n");
  if (sharedPkgs != null) {
   sb.append("u0a205:\n").append(sharedPkgs);
  }
  return sb.toString();
 }

 public static void main(String[] args) {
  testReproA_WakelocksBelongExclusivelyToOtherUid();
  testReproB_MissingTargetBaselineWakelock();
  testMissingTargetEndingWakelock();
  testExplicitZeroAtBothEndpoints();
  testValidPositiveToZeroAndWorseWakelock();
  testPartialTruncatedAndCheckinUnsupported();
  testSharedUidOwnershipBlocked();
  testIndependentEnergyAndWakelockValidity();
  testRecoveryAfterCompleteMeasurementsReturn();
  testBilingualAndMetricStateGuards();
  System.out.println("Phase3A2Test OK (" + passed + " checks)");
 }

 private static void testReproA_WakelocksBelongExclusivelyToOtherUid() {
  String ep = "2026-12-29-08-00-00";
  long e0 = 100_000L, w0 = 1_700_000_000_000L;
  long e1 = e0 + 3_600_000L, w1 = w0 + 3_600_000L;

  // Wakelock records exist in report, but ONLY for u0a201 (other app).
  String otherWl1 = "  Wake lock u0a201 OtherLock: 5m 0s (3 times)\n";
  String otherWl2 = "  Wake lock u0a201 OtherLock: 9m 0s (6 times)\n";
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(
   makeDump(ep, "2h 0m 0s", "30m 0s", "100.0", "50.0", otherWl1, null, null), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(
   makeDump(ep, "3h 0m 0s", "45m 0s", "115.0", "62.0", otherWl2, null, null), "eg.kareem.pulse.save");

  ok(r1.hasWakelockSection && r2.hasWakelockSection, "report-wide hasWakelockSection is true from other UID");
  BatteryStatsParser.AppDrain r1Target = findUid(r1.topApps, "u0a200");
  ok(r1Target != null && r1Target.energyState == BatteryStatsParser.METRIC_VALID_POS, "target has valid energy");
  ok(r1Target.wakelockState == BatteryStatsParser.METRIC_MISSING, "target wakelockState stays METRIC_MISSING");

  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  tracker.recordSnapshot(r1, e0, w0);
  ok(tracker.recordSnapshot(r2, e1, w1).eligible, "verified same-epoch diff accepted");
  BatteryStatsParser.Report delta = tracker.buildVerifiedActionDelta(w0 - 1000L, e1, w1, 3_600_000L);
  ok(delta != null, "delta built because target has valid energy");
  BatteryStatsParser.AppDrain dTarget = findUid(delta.topApps, "u0a200");
  ok(dTarget != null && dTarget.wakelockState == BatteryStatsParser.METRIC_MISSING && dTarget.wakelockMs == -1L,
   "delta target wakelockState is METRIC_MISSING with -1 value");
  ok(dTarget.energyState == BatteryStatsParser.METRIC_VALID_POS && Math.abs(dTarget.mah - 15.0) < 0.01,
   "delta target energy remains independently valid");

  // Wakelock-only ActionRecord MUST NOT report STATUS_KEPT (-100%)
  AdaptiveAi.ActionRecord wlOnly = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, w0 - 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "wl", -1.0, 10.0);
  ok(AdaptiveAi.evaluateVerified(wlOnly, Collections.emptyList(), delta, w1) == null,
   "Repro A: evaluateVerified rejects missing per-UID wakelock");
  ok("missing_wakelock_data".equals(AdaptiveAi.lastEvalRejection()),
   "Repro A: explicit missing_wakelock_data rejection recorded");
  ok(AdaptiveAi.evaluateWithPerApp(wlOnly, Collections.emptyList(), delta, w1) == null,
   "Repro A: evaluateWithPerApp also rejects missing per-UID wakelock");
  ok("missing_wakelock_data".equals(AdaptiveAi.lastEvalRejection()),
   "Repro A: evaluateWithPerApp records missing_wakelock_data");
 }

 private static void testReproB_MissingTargetBaselineWakelock() {
  String ep = "2026-12-29-09-00-00";
  long e0 = 200_000L, w0 = 1_700_000_000_000L;
  long e1 = e0 + 3_600_000L, w1 = w0 + 3_600_000L;

  // Target has NO wakelock line at baseline, then appears with 1m 0s only at end.
  String wl1 = "  Wake lock u0a201 OtherLock: 4m 0s (2 times)\n";
  String wl2 = "  Wake lock u0a201 OtherLock: 6m 0s (4 times)\n"
             + "  Wake lock u0a200 TargetLock: 1m 0s (1 times)\n";
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(
   makeDump(ep, "2h 0m 0s", "30m 0s", "100.0", "50.0", wl1, null, null), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(
   makeDump(ep, "3h 0m 0s", "45m 0s", "110.0", "58.0", wl2, null, null), "eg.kareem.pulse.save");

  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  tracker.recordSnapshot(r1, e0, w0);
  tracker.recordSnapshot(r2, e1, w1);
  BatteryStatsParser.Report delta = tracker.buildVerifiedActionDelta(w0 - 1000L, e1, w1, 3_600_000L);
  ok(delta != null, "delta built with valid energy");

  BatteryStatsParser.AppDrain dTarget = findUid(delta.topApps, "u0a200");
  ok(dTarget != null && dTarget.wakelockState == BatteryStatsParser.METRIC_MISSING && dTarget.wakelockMs == -1L,
   "Repro B: missing baseline wakelock yields METRIC_MISSING delta, never subtracting default 0");

  AdaptiveAi.ActionRecord wlOnly = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, w0 - 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "wl", -1.0, 10.0);
  ok(AdaptiveAi.evaluateVerified(wlOnly, Collections.emptyList(), delta, w1) == null,
   "Repro B: missing baseline wakelock never reports -90% false success");
  ok("missing_wakelock_data".equals(AdaptiveAi.lastEvalRejection()),
   "Repro B: missing_wakelock_data reason recorded");
 }

 private static void testMissingTargetEndingWakelock() {
  String ep = "2026-12-29-10-00-00";
  long e0 = 300_000L, w0 = 1_700_000_000_000L;
  long e1 = e0 + 3_600_000L, w1 = w0 + 3_600_000L;

  String wl1 = "  Wake lock u0a200 TargetLock: 10m 0s (5 times)\n"
             + "  Wake lock u0a201 OtherLock: 2m 0s (1 times)\n";
  String wl2 = "  Wake lock u0a201 OtherLock: 4m 0s (2 times)\n";
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(
   makeDump(ep, "2h 0m 0s", "30m 0s", "100.0", "40.0", wl1, null, null), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(
   makeDump(ep, "3h 0m 0s", "45m 0s", "110.0", "50.0", wl2, null, null), "eg.kareem.pulse.save");

  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  tracker.recordSnapshot(r1, e0, w0);
  tracker.recordSnapshot(r2, e1, w1);
  BatteryStatsParser.Report delta = tracker.buildVerifiedActionDelta(w0 - 1000L, e1, w1, 3_600_000L);
  ok(delta != null, "delta built when ending energy valid");
  BatteryStatsParser.AppDrain dTarget = findUid(delta.topApps, "u0a200");
  ok(dTarget != null && dTarget.wakelockState == BatteryStatsParser.METRIC_MISSING,
   "missing ending wakelock produces METRIC_MISSING");

  AdaptiveAi.ActionRecord wlOnly = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, w0 - 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "wl", -1.0, 10.0);
  ok(AdaptiveAi.evaluateVerified(wlOnly, Collections.emptyList(), delta, w1) == null,
   "missing ending wakelock never reports false success or rollback");
  ok("missing_wakelock_data".equals(AdaptiveAi.lastEvalRejection()),
   "missing ending wakelock reports missing_wakelock_data");
 }

 private static void testExplicitZeroAtBothEndpoints() {
  String ep = "2026-12-29-11-00-00";
  long e0 = 400_000L, w0 = 1_700_000_000_000L;
  long e1 = e0 + 3_600_000L, w1 = w0 + 3_600_000L;

  String wlZero = "  Wake lock u0a200 TargetLock: 0ms (0 times)\n";
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(
   makeDump(ep, "2h 0m 0s", "30m 0s", "0.0", "30.0", wlZero, null, null), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(
   makeDump(ep, "3h 0m 0s", "45m 0s", "0.0", "40.0", wlZero, null, null), "eg.kareem.pulse.save");

  BatteryStatsParser.AppDrain a1 = r1.allApps.get("u0a200");
  ok(findUid(r1.topApps, "u0a200") == null, "explicit-zero row stays out of display topApps list");
  ok(a1 != null && a1.energyState == BatteryStatsParser.METRIC_EXPLICIT_ZERO && a1.mah == 0.0,
   "explicit zero mAh preserved in allApps");
  ok(a1.wakelockState == BatteryStatsParser.METRIC_EXPLICIT_ZERO && a1.wakelockMs == 0L,
   "explicit zero wakelock preserved in allApps");

  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  tracker.recordSnapshot(r1, e0, w0);
  tracker.recordSnapshot(r2, e1, w1);
  BatteryStatsParser.Report delta = tracker.buildVerifiedActionDelta(w0 - 1000L, e1, w1, 3_600_000L);
  ok(delta != null, "explicit-zero delta eligible for verified evaluation");
  BatteryStatsParser.AppDrain dt = findUid(delta.topApps, "u0a200");
  ok(dt != null && dt.energyState == BatteryStatsParser.METRIC_EXPLICIT_ZERO && dt.mah == 0.0,
   "delta energyState is METRIC_EXPLICIT_ZERO");
  ok(dt.wakelockState == BatteryStatsParser.METRIC_EXPLICIT_ZERO && dt.wakelockMs == 0L,
   "delta wakelockState is METRIC_EXPLICIT_ZERO");

  AdaptiveAi.ActionRecord wlRec = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, w0 - 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "wl", -1.0, 5.0);
  AdaptiveAi.Evaluation ev = AdaptiveAi.evaluateVerified(wlRec, Collections.emptyList(), delta, w1);
  ok(ev != null && AdaptiveAi.STATUS_KEPT.equals(ev.updated.status) && Math.abs(ev.updated.afterRate) < 0.001,
   "explicit zero at both endpoints evaluates as valid 0.0 min/hr KEPT");
 }

 private static void testValidPositiveToZeroAndWorseWakelock() {
  String ep = "2026-12-29-12-00-00";
  long e0 = 500_000L, w0 = 1_700_000_000_000L;
  long e1 = e0 + 3_600_000L, w1 = w0 + 3_600_000L;
  long e2 = e1 + 3_600_000L, w2 = w1 + 3_600_000L;

  // 10m -> 10m over 1 hr = 0 min/hr delta (valid positive-to-zero improvement)
  String wlSame = "  Wake lock u0a200 TargetLock: 10m 0s (5 times)\n";
  // 10m -> 22m over 1 hr = 12 min/hr delta (worse than 10 min/hr -> rollback)
  String wlWorse = "  Wake lock u0a200 TargetLock: 22m 0s (12 times)\n";
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(
   makeDump(ep, "2h 0m 0s", "30m 0s", "80.0", "20.0", wlSame, null, null), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(
   makeDump(ep, "3h 0m 0s", "45m 0s", "82.0", "30.0", wlSame, null, null), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r3 = BatteryStatsParser.parse(
   makeDump(ep, "4h 0m 0s", "1h 0m 0s", "95.0", "40.0", wlWorse, null, null), "eg.kareem.pulse.save");

  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  tracker.recordSnapshot(r1, e0, w0);
  tracker.recordSnapshot(r2, e1, w1);
  BatteryStatsParser.Report dGood = tracker.buildVerifiedActionDelta(w0 - 1000L, e1, w1, 3_600_000L);
  AdaptiveAi.ActionRecord wlRec = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, w0 - 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "wl", -1.0, 10.0);
  AdaptiveAi.Evaluation evKeep = AdaptiveAi.evaluateVerified(wlRec, Collections.emptyList(), dGood, w1);
  ok(evKeep != null && AdaptiveAi.STATUS_KEPT.equals(evKeep.updated.status) && Math.abs(evKeep.updated.afterRate) < 0.001,
   "valid positive-to-same-positive (0 delta) evaluates as KEPT (-100%)");

  tracker.recordSnapshot(r3, e2, w2);
  BatteryStatsParser.Report dBad = tracker.buildVerifiedActionDelta(w1 - 1000L, e2, w2, 3_600_000L);
  AdaptiveAi.Evaluation evRb = AdaptiveAi.evaluateVerified(wlRec, Collections.emptyList(), dBad, w2);
  ok(evRb != null && evRb.shouldRollback && AdaptiveAi.STATUS_ROLLED_BACK.equals(evRb.updated.status),
   "valid positive-to-worse wakelock delta triggers rollback");
  ok(Math.abs(evRb.updated.afterRate - 12.0) < 0.1, "recorded afterRate stores measured min/hr (12.0), not mAh/hr");

  // Wakelock COUNT rollback despite duration increase invalidates app delta
  String wlCountRollback = "  Wake lock u0a200 TargetLock: 25m 0s (3 times)\n";
  BatteryStatsParser.Report rBadCnt = BatteryStatsParser.parse(
   makeDump(ep, "5h 0m 0s", "1h 15m 0s", "110.0", "50.0", wlCountRollback, null, null), "eg.kareem.pulse.save");
  BatteryStatsParser.DiffResult cntDiff = BatteryStatsParser.diff(r3, rBadCnt);
  ok(findUid(cntDiff.pairedApps, "u0a200") == null, "wakelockCount rollback excludes app from pairedApps");
 }

 private static void testPartialTruncatedAndCheckinUnsupported() {
  String ep = "2026-12-29-13-00-00";
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(
   makeDump(ep, "2h 0m 0s", "30m 0s", "80.0", "20.0", "  Wake lock u0a200 L: 5m 0s (2 times)\n", null, null), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(
   makeDump(ep, "3h 0m 0s", "45m 0s", "90.0", "25.0", "  Wake lock u0a200 L: 7m 0s (3 times)\n", null, null), "eg.kareem.pulse.save");
  r2.truncated = true;
  BatteryStatsParser.DiffResult truncDiff = BatteryStatsParser.diff(r1, r2);
  ok(truncDiff.resetDetected && "truncated".equals(truncDiff.resetReason), "truncated report rejected by diff");

  // Missing ending energy (only wakelock present in r2)
  BatteryStatsParser.Report rNoEnergy = BatteryStatsParser.parse(
   makeDump(ep, "3h 0m 0s", "45m 0s", null, "25.0", "  Wake lock u0a200 L: 7m 0s (3 times)\n", null, null), "eg.kareem.pulse.save");
  BatteryStatsParser.DiffResult neDiff = BatteryStatsParser.diff(r1, rNoEnergy);
  BatteryStatsParser.AppDrain neTarget = findUid(neDiff.pairedApps, "u0a200");
  ok(neTarget != null && neTarget.energyState == BatteryStatsParser.METRIC_MISSING && neTarget.mah == BatteryStatsParser.UNKNOWN,
   "missing ending energy marks energyState=METRIC_MISSING");
  ok(neTarget.wakelockState == BatteryStatsParser.METRIC_VALID_POS && neTarget.wakelockMs == 120_000L,
   "valid wakelock delta preserved even when ending energy is missing");
  BatteryStatsParser.Report neDelta = new BatteryStatsParser.Report();
  neDelta.epoch = ep;
  neDelta.deltaVerified = true;
  neDelta.timeOnBatteryMs = 3_600_000L;
  neDelta.topApps.add(neTarget);
  AdaptiveAi.ActionRecord mahRec = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "mah", 15.0, -1.0);
  ok(AdaptiveAi.evaluateVerified(mahRec, Collections.emptyList(), neDelta, 5000L) == null,
   "missing ending energy never produces -100% false success");

  // Checkin marks fgEnergyState / bgEnergyState / radioState as METRIC_UNSUPPORTED
  String checkin = "9,0,i,uid,u0a300,com.example.chk\n"
   + "9,0,l,bt,1,7200000,1800000,7200000,1800000,1735000000000,3600000,600000\n"
   + "9,u0a300,l,pwi,uid,45.0\n"
   + "9,u0a300,l,wl,ChkLock,0,f,0,0,0,0,0,p,0,0\n";
  BatteryStatsParser.Report c = BatteryStatsParser.parse(checkin, "eg.kareem.pulse.save");
  BatteryStatsParser.AppDrain ca = findUid(c.topApps, "u0a300");
  ok(ca != null && ca.energyState == BatteryStatsParser.METRIC_VALID_POS, "checkin energy valid");
  ok(ca.wakelockState == BatteryStatsParser.METRIC_EXPLICIT_ZERO, "checkin explicit 0ms/0cnt wakelock tracked");
  ok(ca.fgEnergyState == BatteryStatsParser.METRIC_UNSUPPORTED
      && ca.bgEnergyState == BatteryStatsParser.METRIC_UNSUPPORTED
      && ca.radioState == BatteryStatsParser.METRIC_UNSUPPORTED,
   "checkin marks unsupported metrics as METRIC_UNSUPPORTED");
 }

 private static void testSharedUidOwnershipBlocked() {
  String ep = "2026-12-29-14-00-00";
  long e0 = 600_000L, w0 = 1_700_000_000_000L;
  long e1 = e0 + 3_600_000L, w1 = w0 + 3_600_000L;
  String sharedPkgs = "  Apk com.shared.one:\n  Apk com.shared.two:\n";
  String wl1 = "  Wake lock u0a205 SharedLock: 10m 0s (5 times)\n";
  String wl2 = "  Wake lock u0a205 SharedLock: 11m 0s (6 times)\n";
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(
   makeDump(ep, "2h 0m 0s", "30m 0s", "50.0", "20.0", wl1, null, sharedPkgs), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(
   makeDump(ep, "3h 0m 0s", "45m 0s", "60.0", "25.0", wl2, null, sharedPkgs), "eg.kareem.pulse.save");

  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  tracker.recordSnapshot(r1, e0, w0);
  tracker.recordSnapshot(r2, e1, w1);
  BatteryStatsParser.Report delta = tracker.buildVerifiedActionDelta(w0 - 1000L, e1, w1, 3_600_000L);
  ok(delta != null && findUid(delta.topApps, "u0a205") == null, "shared UID excluded from verified action delta");

  BatteryStatsParser.DiffResult rawDiff = BatteryStatsParser.diff(r1, r2);
  BatteryStatsParser.AppDrain sh = findUid(rawDiff.pairedApps, "u0a205");
  ok(sh != null && sh.sharedUid && !EvidenceValidator.validateAppForAuto(sh).eligible,
   "shared UID fails validateAppForAuto even with valid energy & wakelock");
  ok("shared_or_protected_uid".equals(EvidenceValidator.validateAppForAuto(sh).reasonCode),
   "shared_or_protected_uid reason recorded");
 }

 private static void testIndependentEnergyAndWakelockValidity() {
  String ep = "2026-12-29-15-00-00";
  long e0 = 700_000L, w0 = 1_700_000_000_000L;
  long e1 = e0 + 3_600_000L, w1 = w0 + 3_600_000L;

  // Target has NO wakelock lines (only other UID does), but valid energy 100 -> 110 (10 mAh/hr).
  String wl1 = "  Wake lock u0a201 OtherLock: 5m 0s (3 times)\n";
  String wl2 = "  Wake lock u0a201 OtherLock: 8m 0s (5 times)\n";
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(
   makeDump(ep, "2h 0m 0s", "30m 0s", "100.0", "50.0", wl1, null, null), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(
   makeDump(ep, "3h 0m 0s", "45m 0s", "110.0", "60.0", wl2, null, null), "eg.kareem.pulse.save");

  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  tracker.recordSnapshot(r1, e0, w0);
  tracker.recordSnapshot(r2, e1, w1);
  BatteryStatsParser.Report delta = tracker.buildVerifiedActionDelta(w0 - 1000L, e1, w1, 3_600_000L);
  ok(delta != null, "delta built");

  // Missing wakelock MUST NOT block evaluation using independently valid energy data.
  AdaptiveAi.ActionRecord bothRec = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, w0 - 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "both", 20.0, 10.0);
  AdaptiveAi.Evaluation ev = AdaptiveAi.evaluateVerified(bothRec, Collections.emptyList(), delta, w1);
  ok(ev != null && AdaptiveAi.STATUS_KEPT.equals(ev.updated.status) && Math.abs(ev.updated.afterRate - 10.0) < 0.01,
   "missing wakelock does not prevent evaluation using independently valid energy (20 -> 10 mAh/hr)");

  // Idle candidate counter requires usable wakelock AND alarm states.
  ok(tracker.countAutoEligibleIdleCandidates(e1, w1, 3_600_000L) == 0,
   "countAutoEligibleIdleCandidates ignores apps with missing wakelock/alarm state");
 }

 private static void testRecoveryAfterCompleteMeasurementsReturn() {
  String ep = "2026-12-29-16-00-00";
  long e0 = 800_000L, w0 = 1_700_000_000_000L;
  long e1 = e0 + 3_600_000L, w1 = w0 + 3_600_000L;
  long e2 = e1 + 3_600_000L, w2 = w1 + 3_600_000L;
  long e3 = e2 + 3_600_000L, w3 = w2 + 3_600_000L;

  // Step 1-2: Incomplete wakelock evidence -> blocked cleanly
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(
   makeDump(ep, "1h 0m 0s", "15m 0s", "50.0", "20.0", "  Wake lock u0a201 Other: 2m 0s (1 times)\n", null, null), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(
   makeDump(ep, "2h 0m 0s", "30m 0s", "60.0", "25.0", "  Wake lock u0a200 Target: 10m 0s (5 times)\n", null, null), "eg.kareem.pulse.save");
  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  tracker.recordSnapshot(r1, e0, w0);
  tracker.recordSnapshot(r2, e1, w1);
  AdaptiveAi.ActionRecord wlOnly = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, w0 - 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "wl", -1.0, 10.0);
  ok(AdaptiveAi.evaluateVerified(wlOnly, Collections.emptyList(), tracker.buildVerifiedActionDelta(w0 - 1000L, e1, w1, 3_600_000L), w1) == null,
   "incomplete baseline-to-end pair blocked before recovery");

  // Step 3: Complete measurement returns at r3 (paired against r2 which has complete target wakelock!)
  BatteryStatsParser.Report r3 = BatteryStatsParser.parse(
   makeDump(ep, "3h 0m 0s", "45m 0s", "65.0", "30.0", "  Wake lock u0a200 Target: 11m 0s (6 times)\n", null, null), "eg.kareem.pulse.save");
  tracker.recordSnapshot(r3, e2, w2);
  BatteryStatsParser.Report dRecovered = tracker.buildVerifiedActionDelta(w1 - 1000L, e2, w2, 3_600_000L);
  ok(dRecovered != null, "recovered delta built");
  BatteryStatsParser.AppDrain dt = findUid(dRecovered.topApps, "u0a200");
  ok(dt != null && dt.wakelockState == BatteryStatsParser.METRIC_VALID_POS && dt.wakelockMs == 60_000L,
   "recovery restores METRIC_VALID_POS wakelock delta (1m / hr)");
  AdaptiveAi.Evaluation ev = AdaptiveAi.evaluateVerified(wlOnly, Collections.emptyList(), dRecovered, w2);
  ok(ev != null && AdaptiveAi.STATUS_KEPT.equals(ev.updated.status) && Math.abs(ev.updated.afterRate - 1.0) < 0.01,
   "recovery enables accurate wakelock evaluation (10 -> 1 min/hr KEPT)");

  // Ensure stale tracker time still rejected after recovery
  ok(tracker.buildVerifiedActionDelta(w1 - 1000L, e3 + 3_600_000L, w3 + 3_600_000L, 3_600_000L) == null,
   "stale recovered delta still rejected");
 }

 private static void testBilingualAndMetricStateGuards() {
  ok(!EvidenceValidator.validateMetricForEvaluation("wakelock", BatteryStatsParser.METRIC_MISSING, -1).eligible, "missing metric ineligible");
  ok("unsupported_energy_data".equals(EvidenceValidator.validateMetricForEvaluation("energy", BatteryStatsParser.METRIC_UNSUPPORTED, 10).reasonCode),
   "unsupported_energy_data code");
  ok("invalid_wakelock_data".equals(EvidenceValidator.validateMetricForEvaluation("wakelock", BatteryStatsParser.METRIC_INVALID, 10).reasonCode),
   "invalid_wakelock_data code");
  ok("energy_reset".equals(EvidenceValidator.validateMetricForEvaluation("energy", BatteryStatsParser.METRIC_RESET, 10).reasonCode),
   "energy_reset code");
  ok(EvidenceValidator.validateMetricForEvaluation("wakelock", BatteryStatsParser.METRIC_EXPLICIT_ZERO, 0).eligible,
   "explicit zero eligible");

  String[] codes = {
   "missing_wakelock_data", "unsupported_wakelock_data", "invalid_wakelock_data",
   "missing_energy_data", "unsupported_energy_data", "invalid_energy_data"
  };
  for (String c : codes) {
   String txt = EvidenceValidator.reasonText(c);
   ok(txt != null && !txt.isEmpty() && !txt.contains("Evidence unavailable or unverified") && !txt.contains("الأدلة غير متاحة أو غير موثّقة"),
    "specific localized reasonText exists for " + c);
  }

  // planWithHibernation must ignore METRIC_INVALID / METRIC_UNSUPPORTED / METRIC_RESET wakelocks & alarms
  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 4 * 3_600_000L;
  BatteryStatsParser.AppDrain corrupt = new BatteryStatsParser.AppDrain("u0a200", "com.example.corrupt", 150.0);
  corrupt.wakelockState = BatteryStatsParser.METRIC_INVALID;
  corrupt.wakelockMs = 30 * 60_000L;
  corrupt.alarmState = BatteryStatsParser.METRIC_UNSUPPORTED;
  corrupt.alarmWakeups = 80;
  bs.topApps.add(corrupt);
  List<AdaptiveAi.Decision> decs = AdaptiveAi.planWithHibernation(
   null, bs, null, new HashMap<>(), new HashSet<>(), new HashSet<>(), PowerMode.of(PowerMode.DYNAMIC), 1000L);
  ok(decs.isEmpty(), "planWithHibernation ignores invalid/unsupported wakelock and alarm metrics");
 }

 private static BatteryStatsParser.AppDrain findUid(List<BatteryStatsParser.AppDrain> apps, String uid) {
  for (BatteryStatsParser.AppDrain a : apps) if (uid.equals(a.uid)) return a;
  return null;
 }
}
