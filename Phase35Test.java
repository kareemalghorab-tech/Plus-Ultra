package eg.kareem.pulse;

import java.util.*;

/**
 * Deterministic pure-Java synthetic end-to-end regression suite for Plus Ultra 3.5A + 3.5E.
 * Includes provider-level EvidenceValidator.Tracker tests (positive, missing, stale, active,
 * unknown live context, temporally unrelated, and historical-not-relabeled) plus 3.5E
 * evaluation cutoff, other-intervention overlap exclusion, and AI/tips separation.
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
  testLiveAudioNeverRelabelsHistory35A();
  testPostUpdateRegressionBoundary35A();
  testVerifiedCorrelationAndSafetyGuards35A();
  testProviderLevelTrackerCorrelation35A();
  testMissingVsExplicitZero35A();
  testMatchedImpactConfoundingDupOverlapBoundary35E();
  testMatchedImpactCutoffAndOtherIntervention35E();
  testMatchedImpactMixedAndSelfDrain35E();
  System.out.println("Phase35Test passed " + passed + " checks (" + (Lang.ar ? "ar" : "en") + ")");
 }

 private static void testRepeatedDrainAndFutureLeakage35A() {
  long t0 = 1_750_000_000_000L;
  ArrayList<Model.Point> rows = new ArrayList<>();
  for (int i = 0; i < 10; i++) {
   double r = (i % 2 == 0) ? 0.65 : 0.75;
   rows.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, r));
  }
  rows.add(pt(t0 + 10 * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 0.75));
  long tsSp1 = t0 + 12 * 3_600_000L;
  long tsSp2 = t0 + 14 * 3_600_000L;
  rows.add(pt(tsSp1, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 3.5));
  rows.add(pt(tsSp2, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 3.6));

  DrainAnomalyEngine.RepeatedDrainFinding base = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, tsSp2, null);
  ok(DrainAnomalyEngine.REPEAT_REPEATED.equals(base.status), "2 spikes flagged repeated_anomalous");
  ok(DrainAnomalyEngine.CTX_OVERNIGHT.equals(base.contextType), "classified overnight_idle");
  ok(base.anomalousCount == 2, "exactly 2 anomalies counted");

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

  ArrayList<Model.Point> single = new ArrayList<>(rows.subList(0, 12));
  DrainAnomalyEngine.RepeatedDrainFinding singleRes = DrainAnomalyEngine.detectRepeatedScreenOffDrain(single, tsSp1, null);
  ok(DrainAnomalyEngine.REPEAT_SINGLE.equals(singleRes.status), "1 spike classified single_spike");
 }

 private static void testLiveAudioNeverRelabelsHistory35A() {
  long t0 = 1_750_000_000_000L;
  ArrayList<Model.Point> rows = new ArrayList<>();
  for (int i = 0; i < 12; i++) {
   rows.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 0.7));
  }
  long sp1 = t0 + 14 * 3_600_000L;
  long sp2 = t0 + 16 * 3_600_000L;
  rows.add(pt(sp1, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 3.8));
  rows.add(pt(sp2, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 3.9));

  // Evaluate 6 HOURS later while user is on a live phone call -> historical overnight spikes MUST remain overnight_idle!
  long nowLater = sp2 + 6 * 3_600_000L;
  DrainAnomalyEngine.RepeatedDrainFinding oldHist = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, nowLater,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(null, 0, 0, 0, nowLater, 3600_000L,
    true, false, false, false, false, "no_diff", "", 0, null));
  ok(DrainAnomalyEngine.REPEAT_REPEATED.equals(oldHist.status) && DrainAnomalyEngine.CTX_OVERNIGHT.equals(oldHist.contextType),
   "current live call MUST NOT relabel historical overnight intervals");

  // Active call/nav/playback with empty idle history -> live contextType excluded cleanly
  DrainAnomalyEngine.RepeatedDrainFinding navEmpty = DrainAnomalyEngine.detectRepeatedScreenOffDrain(
   Collections.emptyList(), nowLater,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(null, 0, 0, 0, nowLater, 3600_000L,
    false, true, false, false, false, "no_diff", "", 0, null));
  ok(DrainAnomalyEngine.REPEAT_EXCLUDED.equals(navEmpty.status) && DrainAnomalyEngine.CTX_NAV.equals(navEmpty.contextType),
   "active/manual navigation with no idle history excluded as active_navigation");
 }

 private static void testPostUpdateRegressionBoundary35A() {
  long t0 = 1_750_000_000_000L;
  long verTs = t0 + 10 * 3_600_000L;
  ArrayList<Model.Point> rows = new ArrayList<>();
  for (int i = 0; i < 5; i++) rows.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 0.8));
  rows.add(pt(verTs + 10 * 60_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 9.0));
  long lastTs = 0;
  for (int i = 0; i < 4; i++) {
   lastTs = verTs + (i + 2) * 3_600_000L;
   rows.add(pt(lastTs, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 2.6));
  }

  DrainAnomalyEngine.RepeatedDrainFinding noVer = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, lastTs,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(null, 0, 0, 0, lastTs, 3600_000L, false, false, false, false, false, "", "", 0, null));
  ok(!noVer.postUpdateRegressionSuspected && noVer.versionBoundaryNote.isEmpty(),
   "no post-update flag without actual version boundary");

  DrainAnomalyEngine.RepeatedDrainFinding withVer = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, lastTs,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(null, 0, 0, 0, lastTs, 3600_000L, false, false, false, false, false, "", "Plus Ultra 3.4-beta (self-update only)", verTs, null));
  ok(withVer.postUpdateRegressionSuspected
   && withVer.versionBoundaryNote.contains("Plus Ultra")
   && (withVer.versionBoundaryNote.contains("self-update only") || withVer.versionBoundaryNote.contains("فقط")),
   "post-update note explicitly identifies Plus Ultra self-update only");
 }

 private static BatteryStatsParser.Report makeVerifiedReport(String epoch, long timeOnBattMs, BatteryStatsParser.AppDrain... apps) {
  BatteryStatsParser.Report r = new BatteryStatsParser.Report();
  r.epoch = epoch;
  r.sourceFormat = "text";
  r.truncated = false;
  r.deltaVerified = true;
  r.timeOnBatteryMs = timeOnBattMs;
  r.realtimeMs = timeOnBattMs;
  for (BatteryStatsParser.AppDrain a : apps) {
   r.allApps.put(a.uid, a);
   r.topApps.add(a);
  }
  return r;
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
  long start = now - 50 * 60_000L;
  List<Model.Point> rows = Collections.singletonList(pt(now, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 3.0));

  BatteryStatsParser.Report d = makeVerifiedReport("epoch-1", 2 * 3_600_000L,
   makeSingleApp("u0a301", "com.example.drainy", 18.0, 12 * 60_000L, 15, 12),
   new BatteryStatsParser.AppDrain("u0a100", "SharedGroup", 50.0, true, false, "low", "", Collections.emptyList(), false, UidResolver.KIND_APP, 0.25),
   new BatteryStatsParser.AppDrain("1000", "Android System (UID 1000)", 80.0, true, false, "none", "", Collections.emptyList(), true, UidResolver.KIND_SYSTEM, 0.0),
   makeSingleApp("u0a302", "com.user.protected", 30.0, 20 * 60_000L, 20, 20),
   makeSingleApp("u0a303", "com.android.systemui", 25.0, 15 * 60_000L, 15, 15));

  HashSet<String> prot = new HashSet<>(Collections.singletonList("com.user.protected"));
  DrainAnomalyEngine.RepeatedDrainFinding f = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, now,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(d, start, now, now, now, 3600_000L,
    false, false, false, false, false, "ok", "", 0, prot));
  ok(f.correlationAvailable && "ok".equals(f.correlationReason), "overlapping verified fresh delta accepted");
  ok(f.correlatedSingleAppCandidates.size() == 1 && "com.example.drainy".equals(f.correlatedSingleAppCandidates.get(0)),
   "only safe single-app UID correlated");
  ok(f.excludedUnsafeCount == 4, "all 4 shared/system/protected UIDs excluded");

  // Missing deltaStartWallMs MUST reject
  DrainAnomalyEngine.RepeatedDrainFinding noSpan = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, now,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(d, 0L, now, now, now, 3600_000L,
    false, false, false, false, false, "ok", "", 0, prot));
  ok(!noSpan.correlationAvailable && "missing_delta_window".equals(noSpan.correlationReason),
   "missing delta timestamps rejected");
 }

 private static void testProviderLevelTrackerCorrelation35A() {
  long baseWall = 1_750_000_000_000L;
  long baseEl = 10_000_000L;
  long t2Wall = baseWall + 45 * 60_000L;
  long t2El = baseEl + 45 * 60_000L;

  // Build idle history ending at t2Wall with an overnight spike overlapping [baseWall, t2Wall]
  ArrayList<Model.Point> rows = new ArrayList<>();
  for (int i = 0; i < 12; i++) {
   rows.add(pt(baseWall - (i + 2) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 0.7));
  }
  rows.add(pt(t2Wall, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 45, 3.8));

  // 1) MISSING case: fresh empty Tracker
  EvidenceValidator.Tracker emptyTracker = new EvidenceValidator.Tracker();
  EvidenceValidator.CorrelationSnapshot missSnap = emptyTracker.getVerifiedCorrelationSnapshot(t2El, t2Wall, 3600_000L);
  DrainAnomalyEngine.RepeatedDrainFinding missRes = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, t2Wall,
   DrainAnomalyEngine.buildInputFromSnapshot(missSnap, t2Wall, 3600_000L, false, false, false, false, "", 0, null));
  ok(!missRes.correlationAvailable && "no_diff".equals(missRes.correlationReason), "provider missing case rejected cleanly");

  // 2) POSITIVE case: real Tracker seeded with 2 same-epoch verified snapshots overlapping spike
  EvidenceValidator.Tracker tr = new EvidenceValidator.Tracker();
  BatteryStatsParser.Report s1 = makeVerifiedReport("ep-100", 3_600_000L,
   makeSingleApp("u0a501", "com.example.noisy", 10.0, 2 * 60_000L, 5, 2),
   makeSingleApp("u0a502", "com.example.guarded", 10.0, 2 * 60_000L, 5, 2));
  BatteryStatsParser.Report s2 = makeVerifiedReport("ep-100", 3_600_000L + 45 * 60_000L,
   makeSingleApp("u0a501", "com.example.noisy", 28.0, 14 * 60_000L, 25, 18),
   makeSingleApp("u0a502", "com.example.guarded", 28.0, 14 * 60_000L, 25, 18));
  tr.recordSnapshot(s1, baseEl, baseWall);
  tr.recordSnapshot(s2, t2El, t2Wall);
  EvidenceValidator.CorrelationSnapshot okSnap = tr.getVerifiedCorrelationSnapshot(t2El + 60_000L, t2Wall + 60_000L, 3600_000L);
  ok(okSnap.verifiedDelta != null && okSnap.deltaStartWallMs == baseWall && okSnap.deltaEndWallMs == t2Wall,
   "Tracker exposes real delta timestamps");
  Set<String> protSet = new HashSet<>(Collections.singletonList("com.example.guarded"));
  DrainAnomalyEngine.RepeatedDrainFinding posRes = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, t2Wall + 60_000L,
   DrainAnomalyEngine.buildInputFromSnapshot(okSnap, t2Wall + 60_000L, 3600_000L, false, false, false, false, "", 0, protSet));
  ok(posRes.correlationAvailable && "ok".equals(posRes.correlationReason), "provider positive case correlates");
  ok(posRes.correlatedSingleAppCandidates.size() == 1 && "com.example.noisy".equals(posRes.correlatedSingleAppCandidates.get(0)),
   "provider correlates only unprotected app");
  ok(posRes.excludedUnsafeCount == 1, "provider excludes protected app");

  // 3) STALE case: evaluate 2h later
  long staleWall = t2Wall + 2 * 3_600_000L;
  long staleEl = t2El + 2 * 3_600_000L;
  EvidenceValidator.CorrelationSnapshot staleSnap = tr.getVerifiedCorrelationSnapshot(staleEl, staleWall, 3600_000L);
  DrainAnomalyEngine.RepeatedDrainFinding staleRes = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, staleWall,
   DrainAnomalyEngine.buildInputFromSnapshot(staleSnap, staleWall, 3600_000L, false, false, false, false, "", 0, protSet));
  ok(!staleRes.correlationAvailable && "stale_snapshot".equals(staleRes.correlationReason), "provider stale case rejected");

  // 4) ACTIVE live context touching delta
  DrainAnomalyEngine.RepeatedDrainFinding actRes = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, t2Wall + 60_000L,
   DrainAnomalyEngine.buildInputFromSnapshot(okSnap, t2Wall + 60_000L, 3600_000L, true, false, false, false, "", 0, protSet));
  ok(!actRes.correlationAvailable && "active_context".equals(actRes.correlationReason), "provider active call blocks correlation");

  // 5) UNKNOWN live context conservatively blocks live correlation
  DrainAnomalyEngine.RepeatedDrainFinding unkRes = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, t2Wall + 60_000L,
   DrainAnomalyEngine.buildInputFromSnapshot(okSnap, t2Wall + 60_000L, 3600_000L, false, false, false, true, "", 0, protSet));
  ok(!unkRes.correlationAvailable && "unknown_live_context".equals(unkRes.correlationReason), "provider unknown live audio blocks correlation");

  // 6) TEMPORALLY UNRELATED case: verified delta is 3h AFTER the anomalous spike (zero overlap)
  ArrayList<Model.Point> oldSpikeRows = new ArrayList<>();
  for (int i = 0; i < 12; i++) oldSpikeRows.add(pt(baseWall - (i + 6) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 0.7));
  oldSpikeRows.add(pt(baseWall - 3 * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 4.0));
  DrainAnomalyEngine.RepeatedDrainFinding unrelRes = DrainAnomalyEngine.detectRepeatedScreenOffDrain(oldSpikeRows, t2Wall + 60_000L,
   DrainAnomalyEngine.buildInputFromSnapshot(okSnap, t2Wall + 60_000L, 3600_000L, false, false, false, false, "", 0, protSet));
  ok(!unrelRes.correlationAvailable && "temporally_unrelated".equals(unrelRes.correlationReason),
   "temporally unrelated delta MUST NOT correlate with earlier spike");
 }

 private static void testMissingVsExplicitZero35A() {
  long now = 1_750_050_000_000L;
  long start = now - 50 * 60_000L;
  List<Model.Point> rows = Collections.singletonList(pt(now, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 3.0));
  BatteryStatsParser.AppDrain zeroApp = makeSingleApp("u0a401", "com.example.zero", 0.0, 0L, 0, 0);
  BatteryStatsParser.AppDrain missApp = new BatteryStatsParser.AppDrain(
   "u0a402", "com.example.missing", 50.0, false, true, "high", "", Collections.singletonList("com.example.missing"), false, UidResolver.KIND_APP, 0.90);
  missApp.energyState = BatteryStatsParser.METRIC_MISSING;
  missApp.wakelockState = BatteryStatsParser.METRIC_MISSING; missApp.wakelockMs = 20 * 60_000L;
  missApp.alarmState = BatteryStatsParser.METRIC_UNSUPPORTED; missApp.alarmWakeups = 50;
  missApp.jobState = BatteryStatsParser.METRIC_RESET; missApp.jobCount = 50;
  BatteryStatsParser.Report d = makeVerifiedReport("epoch-1", 2 * 3_600_000L, zeroApp, missApp);

  DrainAnomalyEngine.RepeatedDrainFinding f = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, now,
   new DrainAnomalyEngine.CorrelatedEvidenceInput(d, start, now, now, now, 3600_000L,
    false, false, false, false, false, "ok", "", 0, null));
  ok(f.correlationAvailable && f.correlatedSingleAppCandidates.isEmpty() && f.correlatedSignals.isEmpty(),
   "explicit zero and missing/unsupported/reset metrics never correlate");
 }

 private static void testMatchedImpactConfoundingDupOverlapBoundary35E() {
  long t0 = 1_750_000_000_000L;
  long cut = t0 + 10 * 3_600_000L;
  ArrayList<Model.Point> rows = new ArrayList<>();
  for (int i = 0; i < 4; i++) rows.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 1.5));
  rows.add(pt(t0 + 4 * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 1.5));
  rows.add(pt(t0 + 4 * 3_600_000L + 20 * 60_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 9.0));
  rows.add(pt(cut + 15 * 60_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 8.0));
  rows.add(pt(cut + 3 * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.40, 0, 50, 6.0));
  for (int i = 0; i < 4; i++) rows.add(pt(cut + (i + 5) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 0.8));

  SavingsCalculator.ActionImpactReport imp = SavingsCalculator.evaluateMatchedImpact(rows, cut, 12.5);
  ok(SavingsCalculator.IMPACT_IMPROVED.equals(imp.outcome), "matched clean comparison improved");
  ok(imp.rejectedDuplicateCount == 1 && imp.rejectedOverlapCount == 1 && imp.rejectedBoundaryCount == 1 && imp.rejectedConfoundedCount == 1,
   "dup/overlap/boundary/confounded counts exact");
  ok(Math.abs(imp.deltaPctHr - 0.7) < 0.01 && "pp/h".equals(imp.unit) && Math.abs(imp.selfDrainMah - 12.5) < 0.01,
   "weighted delta, unit, and self-drain exact");

  ArrayList<Model.Point> confOnly = new ArrayList<>();
  for (int i = 0; i < 4; i++) confOnly.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 1.5));
  for (int i = 0; i < 4; i++) confOnly.add(pt(cut + (i + 2) * 3_600_000L, 3, 2, 0, 1, 38.0, 2, 0.0, 0, 50, 0.8));
  ok(SavingsCalculator.IMPACT_INSUFFICIENT.equals(SavingsCalculator.evaluateMatchedImpact(confOnly, cut, -1).outcome),
   "confounded data returns insufficient");
 }

 private static void testMatchedImpactCutoffAndOtherIntervention35E() {
  long t0 = 1_750_000_000_000L;
  long aiAt = t0 + 10 * 3_600_000L;
  long otherTipAt = aiAt + 6 * 3_600_000L;
  long evalCutoff = aiAt + 12 * 3_600_000L;
  ArrayList<Model.Point> rows = new ArrayList<>();
  for (int i = 0; i < 4; i++) rows.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 2.0));
  for (int i = 0; i < 4; i++) rows.add(pt(aiAt + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 1.0));
  // 1 interval after another intervention (tip) -> excluded by otherInterventionTs!
  rows.add(pt(otherTipAt + 2 * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 5.0));
  // 1 interval strictly after evalCutoff -> excluded by explicit cutoff!
  rows.add(pt(evalCutoff + 2 * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 9.0));

  SavingsCalculator.ActionImpactReport aiImp = SavingsCalculator.evaluateMatchedImpact(
   rows, aiAt, evalCutoff, Collections.singletonList(otherTipAt), "ai_action", -1.0);
  ok("ai_action".equals(aiImp.sourceLabel), "source labeled ai_action");
  ok(SavingsCalculator.IMPACT_IMPROVED.equals(aiImp.outcome), "clean isolated ai_action improved");
  ok(aiImp.rejectedOtherInterventionCount == 1, "post-tip interval excluded as other intervention");
  ok(aiImp.rejectedFutureCount == 1, "interval after evalCutoff excluded as future");
  ok(Math.abs(aiImp.deltaPctHr - 1.0) < 0.01, "isolated delta unaffected by tip or future row");
 }

 private static void testMatchedImpactMixedAndSelfDrain35E() {
  long t0 = 1_750_000_000_000L;
  long cut = t0 + 12 * 3_600_000L;
  ArrayList<Model.Point> rows = new ArrayList<>();
  for (int i = 0; i < 2; i++) rows.add(pt(t0 + (i + 1) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 1.8));
  for (int i = 0; i < 2; i++) rows.add(pt(cut + (i + 2) * 3_600_000L, 3, 1, -60, -1, 27.0, 0, 0.0, 0, 50, 0.8));
  for (int i = 0; i < 2; i++) rows.add(pt(t0 + (i + 5) * 3_600_000L, 14, 2, 0, 3, 30.0, 0, 0.95, 0, 50, 5.0));
  for (int i = 0; i < 2; i++) rows.add(pt(cut + (i + 6) * 3_600_000L, 14, 2, 0, 3, 30.0, 0, 0.95, 0, 50, 6.2));

  SavingsCalculator.ActionImpactReport mixed = SavingsCalculator.evaluateMatchedImpact(rows, cut, -1.0);
  ok(SavingsCalculator.IMPACT_MIXED.equals(mixed.outcome) && mixed.matchedStrata == 2 && mixed.selfDrainMah == -1.0,
   "mixed outcome & unmeasured self-drain preserved");
 }
}
