package eg.kareem.pulse;

import java.util.*;

/**
 * Deterministic pure-Java regression suite for Phase 3A.1 (runs in EN & AR via bash test.sh).
 * Directly exercises EvidenceValidator, EvidenceValidator.Tracker (the exact production
 * engine behind Saver.setCachedStats / actionDelta / resetEvidence / idle candidates),
 * and AdaptiveAi.evaluateVerified / evaluateWithPerApp / planWithHibernation.
 */
public class Phase3A1Test {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 private static String dump(String epochLine, String totalTime, String uptime, String appMah,
                            String sharedMah, String wlTime, int wlCnt) {
  return (epochLine.isEmpty() ? "" : (epochLine + "\n"))
   + "Time on battery: " + totalTime + " realtime, " + uptime + " uptime\n"
   + "Estimated power use (mAh):\n"
   + "  Computed drain: 500\n"
   + "  UID u0a200: " + appMah + "\n"
   + "  UID u0a201: " + sharedMah + "\n"
   + "  UID 1000: 80.0\n"
   + (wlTime == null ? "" : ("All partial wake locks:\n  Wake lock u0a200 BgSync: " + wlTime + " (" + wlCnt + " times)\n"))
   + "u0a200:\n  Apk com.example.target:\n"
   + "u0a201:\n  Apk com.shared.one:\n  Apk com.shared.two:\n"
   + "1000:\n  Apk android:\n";
 }

 public static void main(String[] args) {
  testTwoEpochLessSnapshotsRejectedForDecisions();
  testChargingTransitionsAndBriefBurst();
  testStaleSnapshotAndMonotonicDiscontinuity();
  testSharedSystemIsolatedUnknownAndLowAttribution();
  testMissingFgBgAndWakelockPreventsFalseSuccess();
  testCounterResetsAndTruncatedSnapshots();
  testUnverifiedEvidenceBlockedAtAiBoundary();
  testValidSameEpochEvaluationAndRecovery();
  testBilingualUncertaintyMessages();
  System.out.println("Phase3A1Test OK (" + passed + " checks)");
 }

 private static void testTwoEpochLessSnapshotsRejectedForDecisions() {
  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  long e0 = 100_000L, w0 = 1_700_000_000_000L;
  long e1 = e0 + 3_600_000L, w1 = w0 + 3_600_000L;

  // Exact reproduction of reviewer scenario: two valid epoch-less text dumps
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(dump("", "2h 0m 0s", "30m 0s", "100.0", "50.0", "5m 0s", 4), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(dump("", "3h 0m 0s", "45m 0s", "115.0", "65.0", "8m 0s", 6), "eg.kareem.pulse.save");

  EvidenceValidator.Result res1 = tracker.recordSnapshot(r1, e0, w0);
  EvidenceValidator.Result res2 = tracker.recordSnapshot(r2, e1, w1);

  ok(!res1.eligible && "missing_epoch".equals(res1.reasonCode), "first epoch-less snapshot rejected for auto");
  ok(!res2.eligible && "missing_epoch".equals(res2.reasonCode), "second epoch-less snapshot rejected for auto");
  ok(tracker.displayStats() == r2, "display cache still preserves epoch-less report for UI");
  ok(!tracker.hasDecisionDiff(), "epoch-less reports never produce decision diff");
  ok(tracker.buildVerifiedActionDelta(0L, e1, w1, 3_600_000L) == null, "actionDelta returns null for epoch-less snapshots");
  ok("missing_epoch".equals(tracker.lastRejectionCode()), "explicit missing_epoch rejection recorded");
 }

 private static void testChargingTransitionsAndBriefBurst() {
  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  long e0 = 100_000L, w0 = 1_700_000_000_000L;
  String ep = "Start clock time: 2026-12-29-08-00-00";

  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(dump(ep, "2h 0m 0s", "30m 0s", "100.0", "50.0", "10m 0s", 5), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(dump(ep, "3h 0m 0s", "45m 0s", "120.0", "60.0", "15m 0s", 8), "eg.kareem.pulse.save");
  tracker.recordSnapshot(r1, e0, w0);
  ok(tracker.recordSnapshot(r2, e0 + 3_600_000L, w0 + 3_600_000L).eligible, "valid same-epoch diff accepted before charge");
  ok(tracker.buildVerifiedActionDelta(w0 - 1000L, e0 + 3_600_000L, w0 + 3_600_000L, 3_600_000L) != null, "verified delta active before charge");

  // Charging starts -> decision evidence invalidated, display cache retained
  tracker.invalidateDecisionEvidence("charging_started");
  ok(!tracker.hasDecisionDiff() && tracker.displayStats() == r2, "charging_started clears decision state while preserving display cache");
  ok(tracker.buildVerifiedActionDelta(w0 - 1000L, e0 + 3_600_000L, w0 + 3_600_000L, 3_600_000L) == null, "no delta after charging_started");
  ok("charging_started".equals(tracker.lastRejectionCode()), "charging_started rejection preserved");

  // Charging stops -> still requires a fresh baseline + follow-up snapshot
  tracker.invalidateDecisionEvidence("charging_stopped");
  BatteryStatsParser.Report r3 = BatteryStatsParser.parse(dump(ep, "4h 0m 0s", "55m 0s", "130.0", "65.0", "18m 0s", 10), "eg.kareem.pulse.save");
  EvidenceValidator.Result seed = tracker.recordSnapshot(r3, e0 + 7_200_000L, w0 + 7_200_000L);
  ok(!seed.eligible && "baseline_seeded".equals(seed.reasonCode), "first post-charge snapshot only seeds baseline");
  ok(tracker.buildVerifiedActionDelta(w0 - 1000L, e0 + 7_200_000L, w0 + 7_200_000L, 3_600_000L) == null, "cannot evaluate on baseline alone");

  // Brief charging burst -> invalidates again
  BatteryStatsParser.Report r4 = BatteryStatsParser.parse(dump(ep, "5h 0m 0s", "1h 5m 0s", "140.0", "70.0", "20m 0s", 12), "eg.kareem.pulse.save");
  ok(tracker.recordSnapshot(r4, e0 + 10_800_000L, w0 + 10_800_000L).eligible, "post-unplug follow-up re-establishes diff");
  tracker.invalidateDecisionEvidence("charge_burst");
  ok(!tracker.hasDecisionDiff(), "brief charge burst invalidates decision diff");
  ok("charge_burst".equals(tracker.lastRejectionCode()), "charge_burst rejection recorded");
 }

 private static void testStaleSnapshotAndMonotonicDiscontinuity() {
  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  long e0 = 500_000L, w0 = 1_700_000_000_000L;
  String ep = "Start clock time: 2026-12-29-09-00-00";
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(dump(ep, "1h 0m 0s", "15m 0s", "50.0", "20.0", "4m 0s", 2), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(dump(ep, "2h 0m 0s", "30m 0s", "65.0", "25.0", "8m 0s", 4), "eg.kareem.pulse.save");
  tracker.recordSnapshot(r1, e0, w0);
  tracker.recordSnapshot(r2, e0 + 3_600_000L, w0 + 3_600_000L);

  // Stale by age (> 1h)
  ok(tracker.buildVerifiedActionDelta(w0 - 1000L, e0 + 7_500_000L, w0 + 7_500_000L, 3_600_000L) == null,
   "stale delta rejected");
  ok("stale_snapshot".equals(tracker.lastRejectionCode()), "stale_snapshot reason recorded");

  // Validate snapshot staleness helper path
  EvidenceValidator.Result sv = EvidenceValidator.validateSnapshot(r2, w0, w0 + 7_200_000L, 3_600_000L);
  ok(!sv.eligible && sv.grade == EvidenceValidator.GRADE_INFO && "stale_snapshot".equals(sv.reasonCode),
   "validateSnapshot classifies stale snapshot as GRADE_INFO only");

  // Monotonic clock rollback (nowElapsed < baseline)
  EvidenceValidator.Result rb = tracker.recordSnapshot(r2, e0 + 100L, w0 + 4_000_000L);
  ok(!rb.eligible && "invalid_timing".equals(rb.reasonCode), "elapsed rollback rejected with invalid_timing");
  ok(!tracker.hasDecisionDiff(), "elapsed rollback clears decision evidence");
 }

 private static void testSharedSystemIsolatedUnknownAndLowAttribution() {
  BatteryStatsParser.AppDrain shared = new BatteryStatsParser.AppDrain("u0a201", "Shared group", 50.0, true, false, "low", "shared", Arrays.asList("a", "b"), false, UidResolver.KIND_APP, 0.25);
  BatteryStatsParser.AppDrain sys = new BatteryStatsParser.AppDrain("1000", "System", 80.0, false, false, "low", "system", Collections.singletonList("android"), true, UidResolver.KIND_SYSTEM, 0.25);
  BatteryStatsParser.AppDrain iso = new BatteryStatsParser.AppDrain("u0i1", "Isolated", 20.0, false, false, "none", "iso", Collections.emptyList(), false, UidResolver.KIND_ISOLATED, 0.0);
  BatteryStatsParser.AppDrain unk = new BatteryStatsParser.AppDrain("-1", "Unknown", 20.0, false, false, "none", "unk", Collections.emptyList(), false, UidResolver.KIND_UNKNOWN, 0.0);
  BatteryStatsParser.AppDrain lowAttr = new BatteryStatsParser.AppDrain("u0a250", "com.low.attr", 25.0, false, true, "low", "", Collections.singletonList("com.low.attr"), false, UidResolver.KIND_APP, 0.40);
  BatteryStatsParser.AppDrain noMah = new BatteryStatsParser.AppDrain("u0a251", "com.no.mah", BatteryStatsParser.UNKNOWN, false, true, "high", "", Collections.singletonList("com.no.mah"), false, UidResolver.KIND_APP, 0.35);
  BatteryStatsParser.AppDrain good = new BatteryStatsParser.AppDrain("u0a252", "com.good.app", 30.0, false, true, "high", "", Collections.singletonList("com.good.app"), false, UidResolver.KIND_APP, 0.90);
  good.backgroundEvidence = true;

  ok(!EvidenceValidator.isEligibleForAutoAction(shared), "shared UID blocked");
  ok(!EvidenceValidator.isEligibleForAutoAction(sys), "system UID blocked");
  ok(!EvidenceValidator.isEligibleForAutoAction(iso), "isolated UID blocked");
  ok(!EvidenceValidator.isEligibleForAutoAction(unk), "unknown UID blocked");
  ok(!EvidenceValidator.isEligibleForAutoAction(lowAttr), "low attributionScore blocked from auto");
  ok(EvidenceValidator.isEligibleForRecommendation(lowAttr), "lowAttr (0.40) allowed as recommendation only");
  ok(!EvidenceValidator.isEligibleForAutoAction(noMah), "missing mAh (-1) blocked from auto");
  ok(EvidenceValidator.isEligibleForAutoAction(good), "verified single-app with mAh & score >= 0.60 eligible");

  // Tracker filters shared/system out of verified delta
  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  long e0 = 100_000L, w0 = 1_700_000_000_000L;
  String ep = "Start clock time: 2026-12-29-10-00-00";
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(dump(ep, "1h 0m 0s", "10m 0s", "40.0", "50.0", "2m 0s", 2), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(dump(ep, "2h 0m 0s", "20m 0s", "55.0", "95.0", "5m 0s", 4), "eg.kareem.pulse.save");
  tracker.recordSnapshot(r1, e0, w0);
  tracker.recordSnapshot(r2, e0 + 3_600_000L, w0 + 3_600_000L);
  BatteryStatsParser.Report delta = tracker.buildVerifiedActionDelta(w0 - 1000L, e0 + 3_600_000L, w0 + 3_600_000L, 3_600_000L);
  ok(delta != null && delta.topApps.size() == 1 && "com.example.target".equals(delta.topApps.get(0).label),
   "verified actionDelta excludes shared and system UIDs");

  // Shared UID in planWithHibernation must never be proposed
  BatteryStatsParser.Report planRep = new BatteryStatsParser.Report();
  planRep.timeOnBatteryMs = 3 * 3_600_000L;
  shared.wakelockMs = 20 * 60_000L;
  shared.alarmWakeups = 60;
  lowAttr.wakelockMs = 20 * 60_000L;
  lowAttr.alarmWakeups = 60;
  planRep.topApps.add(shared);
  planRep.topApps.add(lowAttr);
  List<AdaptiveAi.Decision> decs = AdaptiveAi.planWithHibernation(
   null, planRep, null, new HashMap<>(), new HashSet<>(), new HashSet<>(), PowerMode.of(PowerMode.DYNAMIC), 1000L);
  ok(decs.isEmpty(), "planWithHibernation excludes shared and low-attribution UIDs");
 }

 private static void testMissingFgBgAndWakelockPreventsFalseSuccess() {
  // Action tracked by wakelock baseline (beforeMahHr = -1, beforeWlMinHr = 10.0)
  AdaptiveAi.ActionRecord wlRec = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "wl", -1.0, 10.0);

  // Delta WITHOUT wakelock section and with wakelockMs = 0 must NOT report -100% false success
  BatteryStatsParser.Report noWl = new BatteryStatsParser.Report();
  noWl.epoch = "2026-12-29-10-00-00";
  noWl.deltaVerified = true;
  noWl.hasWakelockSection = false;
  noWl.timeOnBatteryMs = 2 * 3_600_000L;
  noWl.topApps.add(new BatteryStatsParser.AppDrain("u0a200", "com.example.target", 20.0, false, true, "high", "", Collections.singletonList("com.example.target"), false, UidResolver.KIND_APP, 0.75));
  ok(AdaptiveAi.evaluateVerified(wlRec, Collections.emptyList(), noWl, 5000L) == null,
   "missing wakelock section does not declare false success");
  ok("missing_wakelock_data".equals(AdaptiveAi.lastEvalRejection()), "missing_wakelock_data reason recorded");

  // Missing mAh (-1) must NOT be treated as 0 mAh (-100% false success)
  AdaptiveAi.ActionRecord mahRec = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "mah", 15.0, -1.0);
  BatteryStatsParser.Report missingMah = new BatteryStatsParser.Report();
  missingMah.epoch = "2026-12-29-10-00-00";
  missingMah.deltaVerified = true;
  missingMah.timeOnBatteryMs = 2 * 3_600_000L;
  missingMah.topApps.add(new BatteryStatsParser.AppDrain("u0a200", "com.example.target", BatteryStatsParser.UNKNOWN, false, true, "high", "", Collections.singletonList("com.example.target"), false, UidResolver.KIND_APP, 0.35));
  ok(AdaptiveAi.evaluateVerified(mahRec, Collections.emptyList(), missingMah, 5000L) == null,
   "missing mAh never reports -100% false success");
 }

 private static void testCounterResetsAndTruncatedSnapshots() {
  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  long e0 = 100_000L, w0 = 1_700_000_000_000L;
  String ep1 = "Start clock time: 2026-12-29-07-00-00";
  String ep2 = "Start clock time: 2026-12-29-11-00-00";

  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(dump(ep1, "2h 0m 0s", "30m 0s", "80.0", "20.0", "5m 0s", 3), "eg.kareem.pulse.save");
  tracker.recordSnapshot(r1, e0, w0);

  // Truncated snapshot rejected without clearing display cache
  BatteryStatsParser.Report trunc = BatteryStatsParser.parse(dump(ep1, "3h 0m 0s", "45m 0s", "90.0", "25.0", "8m 0s", 5), "eg.kareem.pulse.save");
  trunc.truncated = true;
  EvidenceValidator.Result tr = tracker.recordSnapshot(trunc, e0 + 3_600_000L, w0 + 3_600_000L);
  ok(!tr.eligible && "truncated".equals(tr.reasonCode), "truncated snapshot rejected");
  ok(tracker.displayStats() == r1, "truncated snapshot does not overwrite display cache");

  // Epoch reset clears prior diff and re-seeds cleanly
  BatteryStatsParser.Report rReset = BatteryStatsParser.parse(dump(ep2, "1h 0m 0s", "15m 0s", "20.0", "10.0", "2m 0s", 1), "eg.kareem.pulse.save");
  EvidenceValidator.Result rr = tracker.recordSnapshot(rReset, e0 + 7_200_000L, w0 + 7_200_000L);
  ok(!rr.eligible && "epoch_changed".equals(rr.reasonCode), "epoch reset detected and rejected");
  ok(!tracker.hasDecisionDiff(), "epoch reset clears decision diff");
 }

 private static void testUnverifiedEvidenceBlockedAtAiBoundary() {
  AdaptiveAi.ActionRecord rec = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "hibernation", 20.0, 5.0);

  // Device-level samples showing a huge drop must NOT trigger false success when per-app baseline exists
  List<Model.Point> dropSamples = Arrays.asList(
   new Model.Point(2000L, 10, 0, 1, 0, 32.0, 3.0, 1.0, 30, 80, 79, -1, 1, 0),
   new Model.Point(3000L, 11, 0, 1, 0, 32.0, 1.0, 1.0, 30, 79, 78, -1, 1, 0),
   new Model.Point(4000L, 12, 0, 1, 0, 32.0, 1.0, 1.0, 30, 78, 77, -1, 1, 0)
  );
  ok(AdaptiveAi.evaluateVerified(rec, dropSamples, null, 5000L) == null,
   "null verifiedDelta never falls back to device-level samples when per-app baseline exists");
  ok("no_diff".equals(AdaptiveAi.lastEvalRejection()), "no_diff rejection recorded");

  // Unverified Report (deltaVerified = false, even with epoch & valid app) rejected
  BatteryStatsParser.Report unverified = new BatteryStatsParser.Report();
  unverified.epoch = "2026-12-29-08-00-00";
  unverified.deltaVerified = false;
  unverified.timeOnBatteryMs = 2 * 3_600_000L;
  unverified.topApps.add(new BatteryStatsParser.AppDrain("u0a200", "com.example.target", 10.0, false, true, "high", "", Collections.singletonList("com.example.target"), false, UidResolver.KIND_APP, 0.90));
  ok(AdaptiveAi.evaluateVerified(rec, dropSamples, unverified, 5000L) == null,
   "deltaVerified=false rejected at AdaptiveAi.evaluateVerified boundary");
  ok("unverified_epoch".equals(AdaptiveAi.lastEvalRejection()), "unverified_epoch rejection recorded");
 }

 private static void testValidSameEpochEvaluationAndRecovery() {
  EvidenceValidator.Tracker tracker = new EvidenceValidator.Tracker();
  long e0 = 100_000L, w0 = 1_700_000_000_000L;
  String ep = "Start clock time: 2026-12-29-12-00-00";

  // Start with invalid epoch-less noise -> then recover with verified same-epoch pair
  BatteryStatsParser.Report bad = BatteryStatsParser.parse(dump("", "1h 0m 0s", "10m 0s", "30.0", "10.0", "1m 0s", 1), "eg.kareem.pulse.save");
  ok(!tracker.recordSnapshot(bad, e0, w0).eligible, "invalid epoch-less snapshot rejected");

  long e1 = e0 + 3_600_000L, w1 = w0 + 3_600_000L;
  long e2 = e1 + 3_600_000L, w2 = w1 + 3_600_000L;
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(dump(ep, "2h 0m 0s", "30m 0s", "100.0", "40.0", "10m 0s", 5), "eg.kareem.pulse.save");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(dump(ep, "3h 0m 0s", "45m 0s", "105.0", "60.0", "11m 0s", 6), "eg.kareem.pulse.save");

  ok("baseline_seeded".equals(tracker.recordSnapshot(r1, e1, w1).reasonCode), "recovers by seeding fresh baseline");
  ok(tracker.recordSnapshot(r2, e2, w2).eligible, "verified same-epoch pair succeeds after recovery");

  // Action applied before w1 -> verified delta of 5.0 mAh/hr vs beforeMahHr 15.0 (-67%) -> KEPT!
  BatteryStatsParser.Report delta = tracker.buildVerifiedActionDelta(w1 - 1000L, e2, w2, 3_600_000L);
  ok(delta != null && delta.deltaVerified && EvidenceValidator.hasVerifiedEpoch(delta), "verified delta carries epoch and deltaVerified=true");
  AdaptiveAi.ActionRecord rec = new AdaptiveAi.ActionRecord(
   "com.example.target", 1, "active", 3.0, w1 - 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "test", 15.0, 2.0);
  AdaptiveAi.Evaluation ev = AdaptiveAi.evaluateVerified(rec, Collections.emptyList(), delta, w2);
  ok(ev != null && !ev.shouldRollback && AdaptiveAi.STATUS_KEPT.equals(ev.updated.status),
   "valid same-epoch verified delta evaluates and keeps successful restriction");

  // Action applied AFTER delta started -> predates_action rejected
  ok(tracker.buildVerifiedActionDelta(w1 + 60_000L, e2, w2, 3_600_000L) == null,
   "delta starting before action is rejected");
  ok("predates_action".equals(tracker.lastRejectionCode()), "predates_action reason recorded");
 }

 private static void testBilingualUncertaintyMessages() {
  String missingEpoch = EvidenceValidator.reasonText("missing_epoch");
  String chg = EvidenceValidator.reasonText("charging_started");
  String okTxt = EvidenceValidator.reasonText("ok");
  ok(missingEpoch != null && !missingEpoch.isEmpty(), "missing_epoch localized text non-empty");
  ok(chg != null && !chg.isEmpty(), "charging_started localized text non-empty");
  ok(okTxt != null && !okTxt.isEmpty(), "ok localized text non-empty");
  if (Lang.ar) {
   ok(missingEpoch.contains("epoch") || missingEpoch.contains("غير موث"), "Arabic missing_epoch text");
  } else {
   ok(missingEpoch.contains("Display-only"), "English missing_epoch text");
  }
 }
}
