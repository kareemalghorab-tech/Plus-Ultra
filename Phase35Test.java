package eg.kareem.pulse;

import java.util.*;

/**
 * Deterministic pure-Java synthetic end-to-end regression suite for Plus Ultra 3.5A + 3.5E.
 * Runs in both EN and AR via bash test.sh.
 */
public class Phase35Test {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 private static Model.Point pt(long ts, int hour, int net, int wifiRssi, int cellLvl,
                               double tempC, int thermal, double screenOnFrac, int mixed,
                               int durMin, double rate) {
  int scr = screenOnFrac <= 0.05 ? 0 : (screenOnFrac >= 0.80 ? 1 : -1);
  return new Model.Point(ts, hour, 0, 0, scr, tempC, rate, rate, durMin, 80, Math.max(0, 80 - (int) Math.round(rate * durMin / 60.0)),
   -1, net, thermal, screenOnFrac, 4000, 3000000, wifiRssi, cellLvl, mixed, -1);
 }

 public static void main(String[] args) {
  passed = 0;
  testRepeatedDrainAndFutureLeakage35A();
  testActiveContextExclusions35A();
  testPostUpdateRegressionBoundary35A();
  testVerifiedCorrelationAndSafetyGuards35A();
  testMissingVsExplicitZero35A();
  testMatchedImpactConfoundingDupOverlapBoundary35E();
  testMatchedImpactMixedAndSelfDrain35E();
  System.out.println("Phase35Test passed " + passed + " checks (" + (Lang.ar ? "ar" : "en") + ")");
 }

 private static void testRepeatedDrainAndFutureLeakage35A() {
  long t0 = 1_750_000_000_000L;
  ArrayList<Model.Point> rows = new ArrayList<>();
  // 10 clean overnight baseline intervals (~0.70 pp/h)
  for (int i = 0; i < 10; i++) {
   double r = (i % 2 == 0) ? 0.65 : 0.75;
   rows.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, r));
  }
  // 1 duplicate of an existing baseline row (must NOT double count)
  rows.add(pt(t0 + 10 * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 0.75));
  // 2 repeated anomalous overnight spikes (3.5 pp/h)
  long tsSp1 = t0 + 12 * 3_600_000L;
  long tsSp2 = t0 + 14 * 3_600_000L;
  rows.add(pt(tsSp1, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 3.5));
  rows.add(pt(tsSp2, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 3.6));

  DrainAnomalyEngine.RepeatedDrainFinding base = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, tsSp2, null);
  ok(DrainAnomalyEngine.REPEAT_REPEATED.equals(base.status), "2 spikes flagged repeated_anomalous");
  ok(DrainAnomalyEngine.CTX_OVERNIGHT.equals(base.contextType), "classified overnight_idle");
  ok(base.anomalousCount == 2, "exactly 2 anomalies counted");

  // FUTURE LEAKAGE: add extreme future rows strictly AFTER tsSp2 -> result at tsSp2 MUST be identical!
  ArrayList<Model.Point> poisoned = new ArrayList<>(rows);
  for (int i = 1; i <= 6; i++) {
   poisoned.add(pt(tsSp2 + i * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 15.0));
  }
  DrainAnomalyEngine.RepeatedDrainFinding afterPoison = DrainAnomalyEngine.detectRepeatedScreenOffDrain(poisoned, tsSp2, null);
  ok(afterPoison.status.equals(base.status)
   && afterPoison.anomalousCount == base.anomalousCount
   && afterPoison.evaluatedCount == base.evaluatedCount
   && Math.abs(afterPoison.baselineMedianPctHr - base.baselineMedianPctHr) < 1e-9,
   "future rows strictly after cutoff MUST NOT leak into 3.5A");

  // Single spike -> single_spike (not repeated!)
  ArrayList<Model.Point> single = new ArrayList<>(rows.subList(0, 12));
  DrainAnomalyEngine.RepeatedDrainFinding singleRes = DrainAnomalyEngine.detectRepeatedScreenOffDrain(single, tsSp1, null);
  ok(DrainAnomalyEngine.REPEAT_SINGLE.equals(singleRes.status), "1 spike classified single_spike");
 }

 private static void testActiveContextExclusions35A() {
  long t0 = 1_750_000_000_000L;
  List<Model.Point> rows = Collections.singletonList(pt(t0, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 4.0));
  DrainAnomalyEngine.RepeatedDrainFinding call = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, t0,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(null, 0, t0, 3600_000L, true, false, false, false, "", 0, null));
  ok(DrainAnomalyEngine.REPEAT_EXCLUDED.equals(call.status) && DrainAnomalyEngine.CTX_CALL.equals(call.contextType),
   "active call excluded with distinct contextType");
  DrainAnomalyEngine.RepeatedDrainFinding nav = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, t0,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(null, 0, t0, 3600_000L, false, true, false, false, "", 0, null));
  ok(DrainAnomalyEngine.REPEAT_EXCLUDED.equals(nav.status) && DrainAnomalyEngine.CTX_NAV.equals(nav.contextType),
   "active/manual navigation excluded with distinct contextType");
  DrainAnomalyEngine.RepeatedDrainFinding media = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, t0,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(null, 0, t0, 3600_000L, false, false, true, false, "", 0, null));
  ok(DrainAnomalyEngine.REPEAT_EXCLUDED.equals(media.status) && DrainAnomalyEngine.CTX_PLAYBACK.equals(media.contextType),
   "active playback excluded with distinct contextType");
 }

 private static void testPostUpdateRegressionBoundary35A() {
  long t0 = 1_750_000_000_000L;
  long verTs = t0 + 10 * 3_600_000L;
  ArrayList<Model.Point> rows = new ArrayList<>();
  // 5 pre-update idle rows (0.8 pp/h)
  for (int i = 0; i < 5; i++) {
   rows.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 0.8));
  }
  // 1 boundary-straddling row (MUST be skipped!)
  rows.add(pt(verTs + 10 * 60_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 9.0));
  // 4 post-update idle rows (2.6 pp/h)
  long lastTs = 0;
  for (int i = 0; i < 4; i++) {
   lastTs = verTs + (i + 2) * 3_600_000L;
   rows.add(pt(lastTs, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 2.6));
  }

  // Without actual version boundary -> MUST NOT flag post-update regression
  DrainAnomalyEngine.RepeatedDrainFinding noVer = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, lastTs,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(null, 0, lastTs, 3600_000L, false, false, false, false, "", 0, null));
  ok(!noVer.postUpdateRegressionSuspected && noVer.versionBoundaryNote.isEmpty(),
   "no post-update flag without actual version boundary");

  // With actual version boundary & enough pre/post history -> flagged observational regression
  DrainAnomalyEngine.RepeatedDrainFinding withVer = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, lastTs,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(null, 0, lastTs, 3600_000L, false, false, false, false, "3.5-test", verTs, null));
  ok(withVer.postUpdateRegressionSuspected && withVer.versionBoundaryNote.contains("3.5-test"),
   "post-update regression flagged with real boundary & sufficient history");

  // Insufficient post-update history (only 2 post rows < 3) -> MUST NOT flag
  ArrayList<Model.Point> fewPost = new ArrayList<>(rows.subList(0, 8));
  DrainAnomalyEngine.RepeatedDrainFinding fewRes = DrainAnomalyEngine.detectRepeatedScreenOffDrain(fewPost, verTs + 4 * 3_600_000L,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(null, 0, verTs + 4 * 3_600_000L, 3600_000L, false, false, false, false, "3.5-test", verTs, null));
  ok(!fewRes.postUpdateRegressionSuspected, "insufficient post-update rows must not flag regression");
 }

 private static BatteryStatsParser.Report makeVerifiedDelta() {
  BatteryStatsParser.Report d = new BatteryStatsParser.Report();
  d.epoch = "epoch-1";
  d.deltaVerified = true;
  d.truncated = false;
  d.timeOnBatteryMs = 2 * 3_600_000L;
  return d;
 }

 private static BatteryStatsParser.AppDrain makeSingleApp(String uid, String pkg, double mah, long wlMs, int alarms, int jobs) {
  BatteryStatsParser.AppDrain a = new BatteryStatsParser.AppDrain(
   uid, pkg, mah, false, true, "high", "", Collections.singletonList(pkg), false, UidResolver.KIND_APP, 0.90);
  a.energyState = mah > 0 ? BatteryStatsParser.METRIC_VALID_POS : BatteryStatsParser.METRIC_EXPLICIT_ZERO;
  a.wakelockState = wlMs > 0 ? BatteryStatsParser.METRIC_VALID_POS : BatteryStatsParser.METRIC_EXPLICIT_ZERO;
  a.wakelockMs = wlMs;
  a.alarmState = alarms > 0 ? BatteryStatsParser.METRIC_VALID_POS : BatteryStatsParser.METRIC_EXPLICIT_ZERO;
  a.alarmWakeups = alarms;
  a.jobState = jobs > 0 ? BatteryStatsParser.METRIC_VALID_POS : BatteryStatsParser.METRIC_EXPLICIT_ZERO;
  a.jobCount = jobs;
  return a;
 }

 private static void testVerifiedCorrelationAndSafetyGuards35A() {
  long now = 1_750_050_000_000L;
  List<Model.Point> rows = Collections.singletonList(pt(now, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 3.0));

  BatteryStatsParser.Report d = makeVerifiedDelta();
  // Safe single-app candidate
  d.topApps.add(makeSingleApp("u0a301", "com.example.drainy", 18.0, 12 * 60_000L, 15, 12));
  // Unsafe: shared UID
  d.topApps.add(new BatteryStatsParser.AppDrain("u0a100", "SharedGroup", 50.0, true, false, "low", "", Collections.emptyList(), false, UidResolver.KIND_APP, 0.25));
  // Unsafe: system UID 1000
  d.topApps.add(new BatteryStatsParser.AppDrain("1000", "Android System (UID 1000)", 80.0, true, false, "none", "", Collections.emptyList(), true, UidResolver.KIND_SYSTEM, 0.0));
  // Unsafe: user-protected app
  d.topApps.add(makeSingleApp("u0a302", "com.user.protected", 30.0, 20 * 60_000L, 20, 20));
  // Unsafe: core system package
  d.topApps.add(makeSingleApp("u0a303", "com.android.systemui", 25.0, 15 * 60_000L, 15, 15));

  HashSet<String> prot = new HashSet<>(Collections.singletonList("com.user.protected"));
  DrainAnomalyEngine.RepeatedDrainFinding f = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, now,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(d, now - 60_000L, now, 3600_000L, false, false, false, false, "", 0, prot));
  ok(f.correlationAvailable, "verified fresh delta accepted");
  ok(f.correlatedSingleAppCandidates.size() == 1 && "com.example.drainy".equals(f.correlatedSingleAppCandidates.get(0)),
   "only safe single-app UID correlated");
  ok(f.excludedUnsafeCount == 4, "all 4 shared/system/protected UIDs excluded");
  ok(f.correlatedSignals.containsAll(Arrays.asList("wakelock", "alarm", "job", "energy")),
   "all verified signal types captured");

  // Truncated / stale / unverified / charging boundary MUST reject correlation
  BatteryStatsParser.Report trunc = makeVerifiedDelta(); trunc.truncated = true; trunc.topApps.add(makeSingleApp("u0a301", "com.example.drainy", 18.0, 12 * 60_000L, 15, 12));
  ok(!DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, now,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(trunc, now - 60_000L, now, 3600_000L, false, false, false, false, "", 0, null)).correlationAvailable,
   "truncated delta rejected");

  ok(!DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, now,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(d, now - 3 * 3600_000L, now, 3600_000L, false, false, false, false, "", 0, null)).correlationAvailable,
   "stale delta rejected");

  BatteryStatsParser.Report unv = makeVerifiedDelta(); unv.deltaVerified = false;
  ok(!DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, now,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(unv, now - 60_000L, now, 3600_000L, false, false, false, false, "", 0, null)).correlationAvailable,
   "unverified/reset delta rejected");

  ok(!DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, now,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(d, now - 60_000L, now, 3600_000L, false, false, false, true, "", 0, null)).correlationAvailable,
   "charging boundary rejects correlation");
 }

 private static void testMissingVsExplicitZero35A() {
  long now = 1_750_050_000_000L;
  List<Model.Point> rows = Collections.singletonList(pt(now, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 3.0));
  BatteryStatsParser.Report d = makeVerifiedDelta();

  // App with explicit zeros across all metrics -> MUST NOT appear in correlated candidates!
  BatteryStatsParser.AppDrain zeroApp = makeSingleApp("u0a401", "com.example.zero", 0.0, 0L, 0, 0);
  // App with missing metric states (even with stale positive field values) -> MUST NOT correlate!
  BatteryStatsParser.AppDrain missApp = new BatteryStatsParser.AppDrain(
   "u0a402", "com.example.missing", 50.0, false, true, "high", "", Collections.singletonList("com.example.missing"), false, UidResolver.KIND_APP, 0.90);
  missApp.energyState = BatteryStatsParser.METRIC_MISSING;
  missApp.wakelockState = BatteryStatsParser.METRIC_MISSING; missApp.wakelockMs = 20 * 60_000L;
  missApp.alarmState = BatteryStatsParser.METRIC_UNSUPPORTED; missApp.alarmWakeups = 50;
  missApp.jobState = BatteryStatsParser.METRIC_RESET; missApp.jobCount = 50;

  d.topApps.add(zeroApp);
  d.topApps.add(missApp);
  DrainAnomalyEngine.RepeatedDrainFinding f = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, now,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(d, now - 60_000L, now, 3600_000L, false, false, false, false, "", 0, null));
  ok(f.correlatedSingleAppCandidates.isEmpty() && f.correlatedSignals.isEmpty(),
   "explicit zero and missing/unsupported/reset metrics never correlate");
 }

 private static void testMatchedImpactConfoundingDupOverlapBoundary35E() {
  long t0 = 1_750_000_000_000L;
  long cut = t0 + 10 * 3_600_000L;
  ArrayList<Model.Point> rows = new ArrayList<>();

  // 4 clean non-overlapping before rows (screen_off, wifi, cool, hour 3): 1.5 pp/h
  for (int i = 0; i < 4; i++) {
   rows.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 1.5));
  }
  // 1 duplicate row
  rows.add(pt(t0 + 4 * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 1.5));
  // 1 overlapping before row (starts inside interval 4)
  rows.add(pt(t0 + 4 * 3_600_000L + 20 * 60_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 9.0));
  // 1 boundary-straddling row
  rows.add(pt(cut + 15 * 60_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 8.0));
  // 1 confounded mixed-screen row
  rows.add(pt(cut + 3 * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.40, 0, 50, 6.0));
  // 4 clean non-overlapping after rows (matched stratum): 0.8 pp/h
  for (int i = 0; i < 4; i++) {
   rows.add(pt(cut + (i + 5) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 0.8));
  }

  SavingsCalculator.ActionImpactReport imp = SavingsCalculator.evaluateMatchedImpact(rows, cut, 12.5);
  ok(SavingsCalculator.IMPACT_IMPROVED.equals(imp.outcome), "matched clean comparison improved");
  ok(imp.rejectedDuplicateCount == 1, "duplicate rejected (no double count)");
  ok(imp.rejectedOverlapCount == 1, "overlap rejected");
  ok(imp.rejectedBoundaryCount == 1, "boundary-straddling interval rejected");
  ok(imp.rejectedConfoundedCount == 1, "mixed-screen confounded interval rejected");
  ok(Math.abs(imp.deltaPctHr - 0.7) < 0.01, "exact duration-weighted delta = 0.70 pp/h");
  ok("pp/h".equals(imp.unit), "explicit unit pp/h");
  ok(Math.abs(imp.selfDrainMah - 12.5) < 0.01, "measured self-drain preserved");
  ok(imp.disclaimer.toLowerCase(Locale.ROOT).contains("causation") || imp.disclaimer.contains("السببية"),
   "non-causal disclaimer present");

  // Confounding check: if AFTER intervals are all hot cellular instead of cool wifi -> insufficient!
  ArrayList<Model.Point> confOnly = new ArrayList<>();
  for (int i = 0; i < 4; i++) confOnly.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 1.5));
  for (int i = 0; i < 4; i++) confOnly.add(pt(cut + (i + 2) * 3_600_000L, 3, 2, 0, 1, 38.0, 2, 0.0, 0, 50, 0.8));
  ok(SavingsCalculator.IMPACT_INSUFFICIENT.equals(SavingsCalculator.evaluateMatchedImpact(confOnly, cut, -1).outcome),
   "mismatched temp/network confounded data returns insufficient");
 }

 private static void testMatchedImpactMixedAndSelfDrain35E() {
  long t0 = 1_750_000_000_000L;
  long cut = t0 + 12 * 3_600_000L;
  ArrayList<Model.Point> rows = new ArrayList<>();
  // Stratum 1 (screen_off, wifi): improved 1.8 -> 0.8
  for (int i = 0; i < 2; i++) rows.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 1.8));
  for (int i = 0; i < 2; i++) rows.add(pt(cut + (i + 2) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 0.8));
  // Stratum 2 (screen_on heavy, cell): regressed 5.0 -> 6.2
  for (int i = 0; i < 2; i++) rows.add(pt(t0 + (i + 5) * 3_600_000L, 14, 2, 0, 3, 30.0, 0, 0.95, 0, 50, 5.0));
  for (int i = 0; i < 2; i++) rows.add(pt(cut + (i + 6) * 3_600_000L, 14, 2, 0, 3, 30.0, 0, 0.95, 0, 50, 6.2));

  SavingsCalculator.ActionImpactReport mixed = SavingsCalculator.evaluateMatchedImpact(rows, cut, -1.0);
  ok(SavingsCalculator.IMPACT_MIXED.equals(mixed.outcome), "1 improved + 1 regressed stratum surfaced as mixed");
  ok(mixed.matchedStrata == 2, "2 matched strata counted");
  ok(mixed.selfDrainMah == -1.0, "unmeasured self-drain stays -1 (never fabricated as 0)");
 }
}
