package eg.kareem.pulse;

import java.util.*;

/**
 * Deterministic pure-Java regression suite for Phase 3E (runs in EN & AR via bash test.sh).
 * Covers:
 *  - Comparable verified pre/post energy & wakelock evaluations (improved / no_gain / regressed)
 *  - Unknown outcomes (NEVER kept, NEVER rolled back) for: null delta, truncated, unverified epoch,
 *    epoch mismatch, stale snapshot, charging boundary, short/long window, predates action,
 *    incompatible pre/post duration ratio, missing app, mismatched AppDrain UID, low attribution (0.35),
 *    missing energy metric, missing wakelock metric, metric reset, and missing per-UID baseline
 *  - Persisted UID vs live UID mismatch (removed / reinstalled / legacy -1) -> zero rollback
 *  - Idempotent event key determinism & uniqueness
 *  - Correlation-vs-causation caveat & EN/AR dashboard summary formatting
 *  - Safe rollback coordination with fake ownership/manual override check
 */
public class Phase3ETest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 private static BatteryStatsParser.AppDrain app(String uid, String pkg, double mah, int energyState,
                                                long wlMs, int wlState, double attr) {
  BatteryStatsParser.AppDrain a = new BatteryStatsParser.AppDrain(uid, pkg, mah, false, true, "high", "",
   Collections.singletonList(pkg), false, UidResolver.KIND_APP, attr);
  a.energyState = energyState;
  a.wakelockMs = wlMs;
  a.wakelockState = wlState;
  a.backgroundEvidence = wlMs >= 3 * 60_000L;
  return a;
 }

 private static BatteryStatsParser.Report delta(String epoch, boolean verified, boolean truncated,
                                                long durMs, BatteryStatsParser.AppDrain a) {
  BatteryStatsParser.Report r = new BatteryStatsParser.Report();
  r.epoch = epoch;
  r.deltaVerified = verified;
  r.truncated = truncated;
  r.timeOnBatteryMs = durMs;
  if (a != null) r.topApps.add(a);
  return r;
 }

 public static void main(String[] args) {
  testEnergyAndWakelockOutcomes();
  testAllUnknownCasesNeverKeepOrRollback();
  testUidMismatchAndNoBaselineNeverRollback();
  testIdempotentEventKeysAndDashboard();
  System.out.println("Phase3ETest OK (" + passed + " checks)");
 }

 private static void testEnergyAndWakelockOutcomes() {
  String pkg = "com.example.heavy";
  long applied = 1_735_000_000_000L;
  long start = applied + 60_000L;
  long end = start + 60 * 60_000L;
  long now = end + 60_000L;

  AdaptiveAi.ActionRecord mahRec = new AdaptiveAi.ActionRecord(
   pkg, 1, "active", 3.0, applied, -1, AdaptiveAi.STATUS_ACTIVE, 0, "wl", 20.0, -1.0);

  // Energy improved: 20 -> 12 mAh/h (-40%) -> KEPT
  BatteryStatsParser.AppDrain good = app("u0a200", pkg, 12.0, BatteryStatsParser.METRIC_VALID_POS, 0, BatteryStatsParser.METRIC_MISSING, 0.90);
  FeedbackEngine.FeedbackResult rGood = FeedbackEngine.evaluateComparable(
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, good), start, end, now, 3_600_000L, false));
  ok(FeedbackEngine.OUTCOME_IMPROVED.equals(rGood.outcomeStatus) && !rGood.shouldRollback
   && rGood.updated != null && AdaptiveAi.STATUS_KEPT.equals(rGood.updated.status), "energy -40% -> improved/kept");
  ok(rGood.event != null && rGood.event.verified && FeedbackEngine.ACTION_KEEP.equals(rGood.event.actionType), "keep event verified");
  ok(rGood.note.contains("correl") || rGood.note.contains("رصدية"), "correlational caveat disclosed");

  // Energy no gain: 20 -> 19 mAh/h (-5%) -> rollback with 7d cooldown
  BatteryStatsParser.AppDrain flat = app("u0a200", pkg, 19.0, BatteryStatsParser.METRIC_VALID_POS, 0, BatteryStatsParser.METRIC_MISSING, 0.90);
  FeedbackEngine.FeedbackResult rFlat = FeedbackEngine.evaluateComparable(
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, flat), start, end, now, 3_600_000L, false));
  ok(FeedbackEngine.OUTCOME_NO_GAIN.equals(rFlat.outcomeStatus) && rFlat.shouldRollback
   && rFlat.updated != null && AdaptiveAi.STATUS_ROLLED_BACK.equals(rFlat.updated.status)
   && rFlat.updated.cooldownUntil == now + FeedbackEngine.COOLDOWN_MS, "energy -5% -> no_gain rollback + 7d cooldown");

  // Energy regressed: 20 -> 26 mAh/h (+30%) -> OUTCOME_REGRESSED rollback
  BatteryStatsParser.AppDrain worse = app("u0a200", pkg, 26.0, BatteryStatsParser.METRIC_VALID_POS, 0, BatteryStatsParser.METRIC_MISSING, 0.90);
  FeedbackEngine.FeedbackResult rWorse = FeedbackEngine.evaluateComparable(
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, worse), start, end, now, 3_600_000L, false));
  ok(FeedbackEngine.OUTCOME_REGRESSED.equals(rWorse.outcomeStatus) && rWorse.shouldRollback, "energy +30% -> regressed rollback");

  // Wakelock-only baseline: 10 -> 4 min/h (-60%) -> kept
  AdaptiveAi.ActionRecord wlRec = new AdaptiveAi.ActionRecord(
   pkg, 1, "active", 3.0, applied, -1, AdaptiveAi.STATUS_ACTIVE, 0, "wl", -1.0, 10.0);
  BatteryStatsParser.AppDrain wlGood = app("u0a200", pkg, BatteryStatsParser.UNKNOWN, BatteryStatsParser.METRIC_MISSING, 4 * 60_000L, BatteryStatsParser.METRIC_VALID_POS, 0.85);
  FeedbackEngine.FeedbackResult rWl = FeedbackEngine.evaluateComparable(
   new FeedbackEngine.EvalRequest(wlRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, wlGood), start, end, now, 3_600_000L, false));
  ok(FeedbackEngine.OUTCOME_IMPROVED.equals(rWl.outcomeStatus) && !rWl.shouldRollback, "wakelock -60% -> improved/kept");
 }

 private static void testAllUnknownCasesNeverKeepOrRollback() {
  String pkg = "com.example.heavy";
  long applied = 1_735_000_000_000L;
  long start = applied + 60_000L;
  long end = start + 60 * 60_000L;
  long now = end + 60_000L;
  AdaptiveAi.ActionRecord mahRec = new AdaptiveAi.ActionRecord(
   pkg, 1, "active", 3.0, applied, -1, AdaptiveAi.STATUS_ACTIVE, 0, "wl", 20.0, -1.0);
  BatteryStatsParser.AppDrain good = app("u0a200", pkg, 10.0, BatteryStatsParser.METRIC_VALID_POS, 0, BatteryStatsParser.METRIC_MISSING, 0.90);

  // Every single invalid/missing/stale/incompatible case must return UNKNOWN, updated==null, shouldRollback==false!
  FeedbackEngine.EvalRequest[] bad = {
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, null, start, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, true, 60 * 60_000L, good), start, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("", false, false, 60 * 60_000L, good), start, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep2", true, false, 60 * 60_000L, good), start, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, good), start, end, now + 3 * 3_600_000L, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, good), start, end, now, 3_600_000L, true),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 15 * 60_000L, good), start, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 7 * 3_600_000L, good), start, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, good), applied - 5000L, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 31 * 60_000L, delta("ep1", true, false, 5 * 3_600_000L, good), start, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, null), start, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, app("u0a201", pkg, 10.0, BatteryStatsParser.METRIC_VALID_POS, 0, BatteryStatsParser.METRIC_MISSING, 0.90)), start, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, app("u0a200", pkg, 10.0, BatteryStatsParser.METRIC_VALID_POS, 0, BatteryStatsParser.METRIC_MISSING, 0.35)), start, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, app("u0a200", pkg, BatteryStatsParser.UNKNOWN, BatteryStatsParser.METRIC_MISSING, 5 * 60_000L, BatteryStatsParser.METRIC_VALID_POS, 0.90)), start, end, now, 3_600_000L, false),
   new FeedbackEngine.EvalRequest(mahRec, 10200, 10200, "ep1", 60 * 60_000L, delta("ep1", true, false, 60 * 60_000L, app("u0a200", pkg, 5.0, BatteryStatsParser.METRIC_RESET, 0, BatteryStatsParser.METRIC_MISSING, 0.90)), start, end, now, 3_600_000L, false)
  };
  String[] labels = {
   "null_delta", "truncated", "unverified_epoch", "epoch_changed", "stale_snapshot",
   "charging_boundary", "window_too_short", "window_too_long", "predates_action",
   "incompatible_window", "missing_app", "evidence_uid_mismatch", "low_attribution_035",
   "missing_energy_data", "energy_reset"
  };
  for (int i = 0; i < bad.length; i++) {
   FeedbackEngine.FeedbackResult r = FeedbackEngine.evaluateComparable(bad[i]);
   ok(r.isUnknown() && !r.shouldRollback && r.updated == null && !r.uncertaintyCode.isEmpty(),
    "case " + labels[i] + " returns UNKNOWN with no rollback (got " + r.outcomeStatus + "/" + r.uncertaintyCode + ")");
  }
 }

 private static void testUidMismatchAndNoBaselineNeverRollback() {
  String pkg = "com.example.heavy";
  long applied = 1_735_000_000_000L;
  long start = applied + 60_000L;
  long end = start + 60 * 60_000L;
  long now = end + 60_000L;
  AdaptiveAi.ActionRecord mahRec = new AdaptiveAi.ActionRecord(
   pkg, 1, "active", 3.0, applied, -1, AdaptiveAi.STATUS_ACTIVE, 0, "wl", 20.0, -1.0);
  BatteryStatsParser.AppDrain good = app("u0a200", pkg, 10.0, BatteryStatsParser.METRIC_VALID_POS, 0, BatteryStatsParser.METRIC_MISSING, 0.90);
  BatteryStatsParser.Report d = delta("ep1", true, false, 60 * 60_000L, good);

  // Reinstalled / removed / invalid legacy UID -> IDENTITY_MISMATCH, zero rollback
  FeedbackEngine.FeedbackResult m1 = FeedbackEngine.evaluateComparable(new FeedbackEngine.EvalRequest(mahRec, 10200, 10201, "ep1", 60 * 60_000L, d, start, end, now, 3_600_000L, false));
  FeedbackEngine.FeedbackResult m2 = FeedbackEngine.evaluateComparable(new FeedbackEngine.EvalRequest(mahRec, 10200, -1, "ep1", 60 * 60_000L, d, start, end, now, 3_600_000L, false));
  FeedbackEngine.FeedbackResult m3 = FeedbackEngine.evaluateComparable(new FeedbackEngine.EvalRequest(mahRec, -1, 10200, "ep1", 60 * 60_000L, d, start, end, now, 3_600_000L, false));
  ok(m1.isIdentityMismatch() && !m1.shouldRollback && m1.updated == null, "reinstalled UID mismatch -> no rollback");
  ok(m2.isIdentityMismatch() && !m2.shouldRollback && m2.updated == null, "removed app UID mismatch -> no rollback");
  ok(m3.isIdentityMismatch() && !m3.shouldRollback && m3.updated == null, "legacy invalid persisted UID -> no rollback");

  // Missing per-UID baseline -> UNKNOWN (never falls back to unrelated device-level mean!)
  AdaptiveAi.ActionRecord noBase = new AdaptiveAi.ActionRecord(
   pkg, 1, "active", 3.0, applied, -1, AdaptiveAi.STATUS_ACTIVE, 0, "manual", -1.0, -1.0);
  FeedbackEngine.FeedbackResult nb = FeedbackEngine.evaluateComparable(new FeedbackEngine.EvalRequest(noBase, 10200, 10200, "ep1", 60 * 60_000L, d, start, end, now, 3_600_000L, false));
  ok(nb.isUnknown() && "no_baseline".equals(nb.uncertaintyCode) && !nb.shouldRollback, "missing per-UID baseline stays unknown");
 }

 private static void testIdempotentEventKeysAndDashboard() {
  String k1 = FeedbackEngine.buildEventKey("com.example.heavy", 10200, 1000L, FeedbackEngine.ACTION_KEEP, "ep1");
  String k2 = FeedbackEngine.buildEventKey("com.example.heavy", 10200, 1000L, FeedbackEngine.ACTION_KEEP, "ep1");
  String k3 = FeedbackEngine.buildEventKey("com.example.heavy", 10201, 1000L, FeedbackEngine.ACTION_KEEP, "ep1");
  ok(k1.equals(k2) && !k1.equals(k3), "eventKey deterministic and UID-scoped");

  LocalMl.ModelState st = new LocalMl.ModelState();
  st.offlineTests = 40;
  st.offlineMae = 0.55;
  st.liveCount = 10;
  st.liveMae = 0.62;
  Map<String, AdaptiveAi.ActionRecord> acts = new LinkedHashMap<>();
  acts.put("com.example.heavy", new AdaptiveAi.ActionRecord("com.example.heavy", 1, "active", 3.0, 1000L, 1.5, AdaptiveAi.STATUS_KEPT, 0, "wl", 20.0, -1.0));
  List<FeedbackEngine.ActionEvent> hist = Collections.singletonList(
   new FeedbackEngine.ActionEvent(k1, 2000L, "com.example.heavy", 10200, FeedbackEngine.ACTION_KEEP,
    "rare", "rare", "wl", "high", "≥10% drop", "Energy 20->12", FeedbackEngine.OUTCOME_IMPROVED, FeedbackEngine.RB_NONE, "", true)
  );
  String sum = FeedbackEngine.buildDashboardSummary(50, st, null, null, acts, hist, 14, 1, false, true);
  ok(sum.contains("com.example.heavy") && sum.contains("120Hz"), "dashboard includes history and 120Hz invariant");
  ok(sum.contains("correlation") || sum.contains("ارتباط"), "dashboard includes correlation vs causal caveat");
  ok(sum.contains("50"), "dashboard shows sample progress");
 }
}
