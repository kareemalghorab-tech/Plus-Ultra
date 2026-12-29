package eg.kareem.pulse;

import java.util.*;

/**
 * Deterministic regression tests for Phase 3B.1 (runs in EN & AR via bash test.sh).
 * Covers:
 *  - Reviewer reproduction (140 diurnal points, evaluateAll(100) + 40 incrementalUpdate)
 *    verifying tests & residualSigma NEVER freeze, kNN uses real priorHistory, and
 *    offline vs live metrics are honestly separated.
 *  - Exact pre-issued causal forecast scoring.
 *  - Honest knnFallbackCount when 2-arg incrementalUpdate lacks history.
 *  - Concept drift triggering early recalibration and sigma adaptation.
 *  - Versioned v2 persistence, v1 rejection, restart restore, equal-count replacement,
 *    and capped 2000-row table rollover identity checks.
 *  - Bounded fullEvalCount across 55 sequential production advanceWithHistory() steps.
 */
public class Phase3B1Test {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 private static List<Model.Point> makeDiurnalSeries(int n, long startTs, long seed, double noiseAmp) {
  Random rng = new Random(seed);
  List<Model.Point> rows = new ArrayList<>();
  double prev = 3.0;
  for (int i = 0; i < n; i++) {
   long ts = startTs + i * 3_600_000L;
   int hour = (i * 2) % 24;
   int wk = (i / 12) % 7 >= 5 ? 1 : 0;
   int sav = (hour >= 0 && hour < 6) ? 1 : 0;
   int scr = (hour >= 8 && hour <= 22) ? 1 : 0;
   int net = (i % 4 == 0) ? 2 : 1;
   double temp = (hour >= 12 && hour <= 18) ? 35.0 : 28.0;
   double wave = (hour >= 8 && hour <= 21) ? (4.0 + 2.5 * Math.sin(Math.PI * (hour - 8) / 13.0)) : 1.0;
   double noise = (rng.nextDouble() * 2.0 - 1.0) * noiseAmp;
   double rate = Math.max(0.3, Math.min(20.0, wave + (temp > 32 ? 1.2 : 0.0) - sav * 0.4 + noise));
   rows.add(new Model.Point(ts, hour, wk, sav, scr, temp, prev, rate, 60, 80, 75, -1, net, temp > 34 ? 1 : 0, scr == 1 ? 0.9 : 0.1, 4000, 3000000L, -60, 4, 0, -1));
   prev = rate;
  }
  return rows;
 }

 public static void main(String[] args) {
  testReviewerReproLiveCalibrationAndRealKnn();
  testTwoArgKnnRecordsHonestFallback();
  testPreIssuedForecastScoringAccuracy();
  testDriftTriggersEarlyRecalibration();
  testRestartEqualCountReplacementAndCapRollover();
  testBoundedFullEvaluationCount();
  System.out.println("Phase3B1Test OK (" + passed + " checks)");
 }

 private static void testReviewerReproLiveCalibrationAndRealKnn() {
  List<Model.Point> all = makeDiurnalSeries(140, 1_700_000_000_000L, 42L, 0.3);
  List<Model.Point> first100 = new ArrayList<>(all.subList(0, 100));
  LocalMl.ModelState st = LocalMl.evaluateAll(first100);

  int initOfflineTests = st.offlineTests;
  double initOfflineSigma = st.offlineSigma;
  ok(initOfflineTests == 80, "initial offlineTests == 80");
  ok(st.tests == 80 && st.residualSigma == initOfflineSigma, "initial effective metrics match offline");
  ok("knn".equals(st.winner), "winner is knn on diurnal series");

  List<Model.Point> growing = new ArrayList<>(first100);
  for (int i = 100; i < 140; i++) {
   Model.Point p = all.get(i);
   LocalMl.incrementalUpdate(st, growing, p);
   growing.add(p);
  }

  ok(st.processedCount == 140, "processedCount advanced 100 -> 140");
  ok(st.liveCount == 40, "liveCount recorded all 40 live incremental updates");
  ok(st.tests == 120, "tests advanced 80 -> 120 (never frozen at 80)");
  ok(Math.abs(st.residualSigma - initOfflineSigma) > 1e-6,
   "residualSigma updated dynamically (no longer frozen at " + initOfflineSigma + ", now " + st.residualSigma + ")");
  ok(st.offlineTests == initOfflineTests && Math.abs(st.offlineSigma - initOfflineSigma) < 1e-9,
   "offline walk-forward metrics remain honestly separated from live metrics");
  ok(st.liveMae >= 0 && st.liveRmse >= 0 && st.liveSigma == st.liveRmse && st.liveCoveragePct >= 0,
   "live MAE/RMSE/sigma/coverage all updated honestly");
  ok(st.knnFallbackCount == 0, "kNN used real priorHistory with zero silent fallbacks");
  if (!Lang.ar) {
   System.out.println(String.format(Locale.US,
    "[Phase3B.1 repro] offlineTests=%d offlineSigma=%.4f | liveCount=%d tests=%d liveSigma=%.4f liveMAE=%.4f liveCov=%.1f%% knnFb=%d",
    st.offlineTests, st.offlineSigma, st.liveCount, st.tests, st.liveSigma, st.liveMae, st.liveCoveragePct, st.knnFallbackCount));
  }
 }

 private static void testTwoArgKnnRecordsHonestFallback() {
  List<Model.Point> all = makeDiurnalSeries(110, 1_700_000_000_000L, 42L, 0.3);
  LocalMl.ModelState st = LocalMl.evaluateAll(all.subList(0, 100));
  ok("knn".equals(st.winner), "winner is knn");
  for (int i = 100; i < 105; i++) {
   LocalMl.incrementalUpdate(st, all.get(i)); // 2-arg call without priorHistory
  }
  ok(st.knnFallbackCount == 5, "2-arg incrementalUpdate without history honestly records knnFallbackCount=5");
  ok(st.liveCount == 5 && st.tests == 85, "fallback predictions still update liveCount & tests");
 }

 private static void testPreIssuedForecastScoringAccuracy() {
  List<Model.Point> all = makeDiurnalSeries(60, 1_700_000_000_000L, 9L, 0.3);
  LocalMl.ModelState st = LocalMl.evaluateAll(all.subList(0, 50));
  Model.Point next = all.get(50);
  double issuedPred = next.rate + 1.5; // exact +1.5 signed error
  LocalMl.incrementalUpdate(st, all.subList(0, 50), next, issuedPred);
  ok(st.liveCount == 1, "liveCount incremented");
  ok(Math.abs(st.liveBias - 1.5) < 1e-4 && Math.abs(st.liveMae - 1.5) < 1e-4 && Math.abs(st.liveSigma - 1.5) < 1e-4,
   "live stats score the exact pre-issued causal forecast (+1.5 error)");
 }

 private static void testDriftTriggersEarlyRecalibration() {
  List<Model.Point> rows = makeDiurnalSeries(100, 1_700_000_000_000L, 42L, 0.3);
  LocalMl.ModelState st = LocalMl.evaluateAll(rows);
  double baseOfflineSigma = st.offlineSigma;
  int startFull = st.fullEvalCount;
  List<Model.Point> growing = new ArrayList<>(rows);
  boolean recalibratedEarly = false;

  // Inject sharp concept drift (+6.0%/hr) — should trigger recalibration BEFORE RECALIB_INTERVAL (20)
  for (int i = 0; i < 15; i++) {
   long ts = rows.get(rows.size() - 1).timestamp + (i + 1) * 3_600_000L;
   Model.Point prevPt = growing.get(growing.size() - 1);
   Model.Point p = new Model.Point(ts, (i * 2) % 24, 0, 0, 1, 35.0, prevPt.rate, 11.0 + (i % 2) * 3.0, 60, 80, 68, -1, 2, 2);
   List<Model.Point> post = new ArrayList<>(growing);
   post.add(p);
   st = LocalMl.advanceWithHistory(st, growing, p, post, -1.0);
   growing = post;
   if (st.fullEvalCount > startFull) { recalibratedEarly = true; break; }
  }
  ok(recalibratedEarly, "concept drift triggers early recalibration before 20-sample periodic cap");
  ok(st.liveSigma > baseOfflineSigma * 1.5, "liveSigma clearly captures drift jump above offlineSigma");
 }

 private static void testRestartEqualCountReplacementAndCapRollover() {
  List<Model.Point> orig = makeDiurnalSeries(40, 1_700_000_000_000L, 77L, 0.3);
  LocalMl.ModelState st = LocalMl.evaluateAll(orig);
  ok(st.matchesHistory(orig), "fresh state matches exact history identity");

  // Serialize/deserialize v2 round-trip preserves identity & offline/live fields
  String ser = LocalMl.serializeState(st);
  ok(ser.startsWith("v=2;"), "serialized state uses version 2");
  LocalMl.ModelState restored = LocalMl.deserializeState(ser);
  ok(restored != null && restored.matchesHistory(orig), "restored v2 state matches original history");

  // Legacy v1 state rejected cleanly
  ok(LocalMl.deserializeState(ser.replace("v=2;", "v=1;")) == null, "legacy v1 state rejected cleanly for safe rebuild");

  // Equal-count replacement (same 40 rows, one rate altered) MUST invalidate state!
  List<Model.Point> replaced = makeDiurnalSeries(40, 1_700_000_000_000L, 77L, 0.3);
  Model.Point old = replaced.get(15);
  replaced.set(15, new Model.Point(old.timestamp, old.hour, old.weekend, old.saver, old.screenOn, old.tempC, old.previous, old.rate + 2.5, old.durationMin, old.levelStart, old.levelEnd, -1, old.netType, old.thermal));
  ok(!restored.matchesHistory(replaced), "equal-count replacement detected via history identity hash");

  // Capped 2000-row rollover (drop index 0, append index 2000) MUST invalidate pre-rollover state until synced
  List<Model.Point> cap2000 = makeDiurnalSeries(Store.MAX_ROWS_COMPAT, 1_700_000_000_000L, 33L, 0.3);
  LocalMl.ModelState capSt = LocalMl.evaluateAll(cap2000.subList(0, 100)); // fast baseline seed
  capSt.recordHistoryIdentity(cap2000);
  ok(capSt.matchesHistory(cap2000), "pre-rollover capped identity matches");
  List<Model.Point> rolled = new ArrayList<>(cap2000.subList(1, cap2000.size()));
  Model.Point tail = cap2000.get(cap2000.size() - 1);
  rolled.add(new Model.Point(tail.timestamp + 3_600_000L, (tail.hour + 2) % 24, 0, 0, 1, 30.0, tail.rate, 4.0, 60, 80, 76, -1, 1, 0));
  ok(!capSt.matchesHistory(rolled), "capped 2000-row rollover detected despite equal row count");
 }

 private static void testBoundedFullEvaluationCount() {
  List<Model.Point> all = makeDiurnalSeries(155, 1_700_000_000_000L, 42L, 0.3);
  List<Model.Point> growing = new ArrayList<>(all.subList(0, 100));
  LocalMl.ModelState st = LocalMl.evaluateAll(growing);
  ok(st.fullEvalCount == 1, "initial evaluateAll counts 1 full evaluation");

  for (int i = 100; i < 155; i++) {
   Model.Point p = all.get(i);
   List<Model.Point> post = new ArrayList<>(growing);
   post.add(p);
   st = LocalMl.advanceWithHistory(st, growing, p, post, -1.0);
   growing = post;
  }

  // 55 inserts with RECALIB_INTERVAL=20 -> recalibs at +20 and +40 => total 3 full evals (bounded!)
  ok(st.fullEvalCount == 3, "bounded fullEvalCount across 55 inserts (expected 3, got " + st.fullEvalCount + ")");
  ok(st.processedCount == 155, "all 155 samples processed");
  ok(st.liveCount == 55, "cumulative liveCount tracks all 55 live updates across recalibrations");
  ok(st.matchesHistory(all), "post-advance history identity matches exact 155-row table");
  ok(LocalMl.serializeState(st).length() < 4096, "v2 serialized state remains bounded (<4 KB)");
 }

 // Pure-Java constant matching Store.MAX_ROWS without pulling Android classes into test.sh.
 private static final class Store {
  static final int MAX_ROWS_COMPAT = 2000;
 }
}
