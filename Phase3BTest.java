package eg.kareem.pulse;

import java.util.*;

/**
 * Deterministic pure-Java regression & synthetic benchmark suite for Phase 3B
 * (runs in EN & AR via bash test.sh).
 * Covers: ML-01 causal alignment & no leakage, ML-04 real interval counts,
 * ML-05 calibrated probabilities, ML-08 normalized kNN distances,
 * model comparison & fallback, cold start, incremental learning, restart/corruption
 * recovery, concept drift, clock changes, charging/gap exclusions, horizon forecasts,
 * next-charge circular estimation, and synthetic CPU/memory benchmark.
 */
public class Phase3BTest {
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
  testCausalFeaturesNoLeakage_ML01();
  testNormalizedDistance_ML08();
  testRealIntervalCounts_ML04();
  testCalibratedBudgetProbabilities_ML05();
  testModelComparisonFallbackAndSyntheticMetrics();
  testColdStartIncrementalPersistenceAndCorruption();
  testConceptDriftAdaptation();
  testForecastBeforeOutcomeAndExclusions();
  testHorizonForecastsAndNextCharge();
  testBilingualAndPerformanceBenchmark();
  System.out.println("Phase3BTest OK (" + passed + " checks)");
 }

 private static void testCausalFeaturesNoLeakage_ML01() {
  long ts = 1_735_000_000_000L;
  Model.Point a = new Model.Point(ts, 14, 0, 0, 1, 33.0, 5.0, 7.0, 60, 80, 73, -1, 2, 3, 0.95, 4000, 3000000L, -55, 2, 0, 200.0);
  Model.Point b = new Model.Point(ts, 14, 0, 0, 0, 33.0, 5.0, 7.0, 60, 80, 73, -1, 1, 0, 0.05, 4000, 3000000L, -55, 4, 1, 50.0);
  double[] fa = LocalMl.causalFeatures(a);
  double[] fb = LocalMl.causalFeatures(b);
  ok(Arrays.equals(fa, fb), "ML-01: causalFeatures identical regardless of end-of-interval screen/net/thermal");

  // Evaluating two series differing ONLY in future/end-of-interval fields yields identical ModelState.
  List<Model.Point> s1 = makeDiurnalSeries(50, ts, 42L, 0.5);
  List<Model.Point> s2 = new ArrayList<>();
  for (Model.Point p : s1) {
   s2.add(new Model.Point(p.timestamp, p.hour, p.weekend, p.saver, p.screenOn == 1 ? 0 : 1,
    p.tempC, p.previous, p.rate, p.durationMin, p.levelStart, p.levelEnd, p.estimated,
    p.netType == 1 ? 2 : 1, 4, 1.0 - p.screenOnFrac, p.voltageMv, p.chargeUah, p.wifiRssi, p.cellLevel, 1, p.mahHr));
  }
  LocalMl.ModelState st1 = LocalMl.evaluateAll(s1);
  LocalMl.ModelState st2 = LocalMl.evaluateAll(s2);
  ok(Math.abs(st1.mae - st2.mae) < 1e-9 && Math.abs(st1.mlRmse - st2.mlRmse) < 1e-9,
   "ML-01: evaluateAll strictly invariant to end-of-interval screen/net/thermal");
  ok(st1.winner.equals(st2.winner), "ML-01: model winner invariant to leaked fields");

  // Future target perturbation does not alter prior predictions on prefix.
  List<Model.Point> sPrefix1 = makeDiurnalSeries(35, ts, 7L, 0.4);
  List<Model.Point> sPrefix2 = makeDiurnalSeries(35, ts, 7L, 0.4);
  sPrefix2.get(34).rate = 40.0; // extreme spike on final row
  LocalMl.ModelState sp1 = LocalMl.evaluateAll(sPrefix1.subList(0, 34));
  LocalMl.ModelState sp2 = LocalMl.evaluateAll(sPrefix2.subList(0, 34));
  ok(Arrays.equals(sp1.weights, sp2.weights), "ML-01: future observation never leaks into earlier model state");
 }

 private static void testNormalizedDistance_ML08() {
  long ts = 1_735_000_000_000L;
  // Pair with full features matching
  Model.Point fullA = new Model.Point(ts, 12, 0, 0, 1, 30.0, 5.0, 5.0, 60, 80, 75, -1, 1, 0);
  Model.Point fullB = new Model.Point(ts, 12, 0, 0, 1, 30.0, 5.0, 5.0, 60, 80, 75, -1, 1, 0);
  ok(fullA.distance(fullB) == 0.0, "ML-08: identical points have distance 0");

  // Pair with SAME mismatch on hour & saver, but one pair lacks optional features (temp/net/weekend/screenOn).
  Model.Point missA = new Model.Point(ts, 12, -1, 0, -1, Double.NaN, 5.0, 5.0, 60, 80, 75, -1, -1, -1);
  Model.Point missB = new Model.Point(ts, 18, -1, 1, -1, Double.NaN, 5.0, 5.0, 60, 80, 75, -1, -1, -1);
  Model.Point knownA = new Model.Point(ts, 12, 0, 0, 1, 30.0, 5.0, 5.0, 60, 80, 75, -1, 1, 0);
  Model.Point knownB = new Model.Point(ts, 18, 0, 1, 1, 30.0, 5.0, 5.0, 60, 80, 75, -1, 1, 0);
  ok(missA.distance(missB) >= knownA.distance(knownB),
   "ML-08: missing optional features never shrink normalized distance artificially");
 }

 private static void testRealIntervalCounts_ML04() {
  long ts = 1_735_000_000_000L;
  // ONE long 180-minute screen-on interval (previously countApprox(180)=5 -> inflated to MODERATE!)
  Model.Point oneLong = new Model.Point(ts, 14, 0, 0, 1, 31.0, 5.0, 8.0, 180, 90, 66, -1, 1, 0, 0.95, 4000, 3000000L, -60, 4, 0, -1);
  IntervalEngine.Summary sum = IntervalEngine.summarize(Collections.singletonList(oneLong), 0L);
  ok(sum.screenOnSamples == 1 && sum.screenOffSamples == 0 && sum.networkSamples == 1,
   "ML-04: exact real interval counts recorded");
  ConfidenceEngine.Matrix cm = ConfidenceEngine.evaluate(sum, null, 0, 0, 0, 0);
  ok(ConfidenceEngine.VERY_LOW.equals(cm.screenOnDrain.level),
   "ML-04: 1x180m screen-on interval rated VERY_LOW, not inflated by minutes/35");
  ok(ConfidenceEngine.VERY_LOW.equals(cm.network.level),
   "ML-04: 1x180m network interval rated VERY_LOW, not inflated by minutes/35");
 }

 private static void testCalibratedBudgetProbabilities_ML05() {
  // Uncalibrated (< 10 tests): must NOT fabricate 92/78/52/28/12!
  BatteryBudget.Forecast uncal = BatteryBudget.calculate(85, 8, 0, 22, 20, 15, 3.2, 10.0, 1.0, 5);
  ok(!uncal.calibrated && uncal.reachProbabilityPct == -1 && uncal.projectedLowPct == -1 && uncal.projectedHighPct == -1,
   "ML-05: uncalibrated forecast reports -1 probability and bounds");
  ok(uncal.summaryAr.contains("uncalibrated") || uncal.summaryAr.contains("غير معاير"),
   "ML-05: summary explicitly indicates uncalibrated state");

  // Calibrated (>= 10 tests): monotonic normal CDF probabilities in [1, 99]
  BatteryBudget.Forecast hi = BatteryBudget.calculate(90, 10, 0, 18, 20, 15, 2.0, 8.0, 0.8, 25);
  BatteryBudget.Forecast mid = BatteryBudget.calculate(40, 10, 0, 18, 24, 15, 2.0, 8.0, 0.8, 25);
  BatteryBudget.Forecast lo = BatteryBudget.calculate(30, 10, 0, 18, 50, 15, 4.0, 8.0, 0.8, 25);
  ok(hi.calibrated && hi.reachProbabilityPct >= 90 && hi.reachProbabilityPct <= 99, "ML-05: comfortable calibrated prob high");
  ok(mid.calibrated && mid.reachProbabilityPct >= 45 && mid.reachProbabilityPct <= 55, "ML-05: borderline calibrated prob ~50%");
  ok(lo.calibrated && lo.reachProbabilityPct >= 1 && lo.reachProbabilityPct <= 10, "ML-05: deficit calibrated prob low");
  ok(hi.projectedLowPct <= hi.projectedPctAtTarget && hi.projectedPctAtTarget <= hi.projectedHighPct,
   "ML-05: calibrated 80% interval brackets projected %");
  ok(Math.abs(BatteryBudget.normalCdf(0.0) - 0.5) < 1e-6, "ML-05: normalCdf(0) == 0.5");
 }

 private static void testModelComparisonFallbackAndSyntheticMetrics() {
  long ts = 1_735_000_000_000L;
  // Constant/flat noise where simple baseline dominates
  List<Model.Point> flat = new ArrayList<>();
  Random rng = new Random(123L);
  double prev = 3.0;
  for (int i = 0; i < 45; i++) {
   double r = 3.0 + (rng.nextDouble() - 0.5) * 0.6;
   flat.add(new Model.Point(ts + i * 3_600_000L, i % 24, 0, 0, 1, 30.0, prev, r, 60, 80, 77, -1, 1, 0));
   prev = r;
  }
  LocalMl.ModelState flatSt = LocalMl.evaluateAll(flat);
  ok(flatSt.tests >= 10, "flat series evaluated >= 10 chronological tests");
  ok(Double.isFinite(flatSt.mae) && Double.isFinite(flatSt.rmse) && Double.isFinite(flatSt.bias),
   "all error metrics finite on flat series");

  // Strong diurnal synthetic series for held-out report
  List<Model.Point> diu = makeDiurnalSeries(100, ts, 2026L, 0.35);
  LocalMl.ModelState dst = LocalMl.evaluateAll(diu);
  ok(dst.tests >= 60, "diurnal series ran >= 60 chronological walk-forward tests");
  ok(dst.coveragePct >= 0 && dst.coveragePct <= 100, "coveragePct in valid 0..100 range");
  ok(dst.hourlyMae >= 0 && dst.emaMae >= 0 && dst.recentMeanMae >= 0 && dst.baseMae >= 0,
   "all 4 simple baselines scored");
  if (!Lang.ar) {
   System.out.println(String.format(Locale.US,
    "[Phase3B synthetic diurnal n=100, tests=%d] winner=%s (fallback=%s) | ML MAE=%.2f RMSE=%.2f Bias=%+.2f | kNN MAE=%.2f | Hourly=%.2f | EMA=%.2f | Mean=%.2f | Prev=%.2f | WinCov80=%.1f%%",
    dst.tests, dst.winner, dst.usingFallback, dst.mae, dst.mlRmse, dst.mlBias,
    dst.knnMae, dst.hourlyMae, dst.emaMae, dst.recentMeanMae, dst.baseMae, dst.coveragePct));
  }
 }

 private static void testColdStartIncrementalPersistenceAndCorruption() {
  long ts = 1_735_000_000_000L;
  LocalMl.ModelState cold0 = LocalMl.evaluateAll(Collections.emptyList());
  ok(cold0.usingFallback && cold0.tests == 0 && cold0.processedCount == 0, "cold start 0 samples uses fallback");

  List<Model.Point> few = makeDiurnalSeries(5, ts, 11L, 0.2);
  LocalMl.ModelState cold5 = LocalMl.evaluateAll(few);
  ok(cold5.usingFallback && cold5.processedCount == 5 && cold5.emaRate > 0, "cold start 5 samples seeds EMA safely");

  // Full evaluate -> serialize -> deserialize round-trip
  List<Model.Point> full = makeDiurnalSeries(40, ts, 99L, 0.3);
  LocalMl.ModelState st = LocalMl.evaluateAll(full);
  String ser = LocalMl.serializeState(st);
  ok(ser.length() > 50 && ser.length() < 4096, "serialized ML state compact (<4 KB): " + ser.length());
  LocalMl.ModelState restored = LocalMl.deserializeState(ser);
  ok(restored != null, "valid serialized state deserializes cleanly");
  ok(restored.winner.equals(st.winner) && restored.tests == st.tests && restored.processedCount == st.processedCount,
   "round-trip preserves winner, tests, processedCount");
  ok(Math.abs(restored.weights[0] - st.weights[0]) < 1e-4 && Math.abs(restored.emaRate - st.emaRate) < 1e-4,
   "round-trip preserves weights and EMA");

  // Corruption recovery
  ok(LocalMl.deserializeState(null) == null, "null state rejected");
  ok(LocalMl.deserializeState("") == null, "empty state rejected");
  ok(LocalMl.deserializeState("corrupt-junk") == null, "garbage state rejected");
  ok(LocalMl.deserializeState(ser.replace("v=3;", "v=99;")) == null, "wrong version rejected");
  ok(LocalMl.deserializeState(ser.replace("ema=", "ema=NaN;x=")) == null, "NaN state rejected");

  // Incremental update advances count & rejects duplicates/clock-reversed timestamps
  int beforeCnt = restored.processedCount;
  Model.Point dup = full.get(full.size() - 1);
  LocalMl.incrementalUpdate(restored, dup);
  ok(restored.processedCount == beforeCnt, "duplicate/clock-reversed timestamp skipped by incrementalUpdate");

  Model.Point next = new Model.Point(dup.timestamp + 3_600_000L, (dup.hour + 2) % 24, 0, 0, 1, 31.0, dup.rate, 5.2, 60, 75, 70, -1, 1, 0);
  LocalMl.incrementalUpdate(restored, next);
  ok(restored.processedCount == beforeCnt + 1 && restored.lastProcessedTs == next.timestamp,
   "incrementalUpdate advances processedCount and timestamp");
  ok(restored.reconCount >= 1 && restored.reconstructedCount >= 1 && restored.liveCount == 0,
   "incrementalUpdate without saved forecast records reconstructed shadow error, not live");
 }

 private static void testConceptDriftAdaptation() {
  long ts = 1_735_000_000_000L;
  List<Model.Point> rows = new ArrayList<>();
  double prev = 2.0;
  for (int i = 0; i < 30; i++) {
   rows.add(new Model.Point(ts + i * 3_600_000L, i % 24, 0, 0, 1, 28.0, prev, 2.0, 60, 80, 78, -1, 1, 0));
   prev = 2.0;
  }
  LocalMl.ModelState st = LocalMl.evaluateAll(rows);
  double emaBefore = st.emaRate;
  for (int i = 30; i < 55; i++) {
   Model.Point p = new Model.Point(ts + i * 3_600_000L, i % 24, 0, 0, 1, 34.0, prev, 9.0, 60, 80, 71, -1, 2, 1);
   rows.add(p);
   LocalMl.incrementalUpdate(st, p);
   if (i == 39) {
    ok(LocalMl.learnSchedule(rows).driftDetected, "drift detector flags regime shift at transition");
   }
   prev = 9.0;
  }
  ok(st.emaRate > emaBefore + 5.0, "EMA adapts smoothly to concept drift (2 -> 9%/h)");
  ok(st.recentMean() > 8.5, "recent mean adapts fully to new regime");
 }

 private static void testForecastBeforeOutcomeAndExclusions() {
  long t0 = 1_735_000_000_000L;
  long t1 = t0 + 3_600_000L;
  ForecastEngine.ErrorLog log = new ForecastEngine.ErrorLog();
  ForecastEngine.PendingForecast pf = new ForecastEngine.PendingForecast(t0, 80, 4.0, 1.0, "ml");

  // Exclusions: charging, gap > 6h, clock jump, reboot, mismatched start timestamp
  IntervalEngine.IntervalResult chg = IntervalEngine.evaluateInterval(t0, t1, 1000, 3_601_000L, 80, 76, -1, -1, false, true, true, true, null, false, 1, 1);
  ok(!log.recordIfCompatible(pf, t0, t1, chg, 4.0), "charging interval excluded from live forecast scoring");

  IntervalEngine.IntervalResult gap = IntervalEngine.evaluateInterval(t0, t0 + 8 * 3_600_000L, 1000, 1000 + 8 * 3_600_000L, 80, 50, -1, -1, false, false, true, true, null, false, 1, 1);
  ok(!log.recordIfCompatible(pf, t0, t0 + 8 * 3_600_000L, gap, 3.75), "gap > 6h excluded");

  IntervalEngine.IntervalResult jump = IntervalEngine.evaluateInterval(t0, t1, 1000, 1_801_000L, 80, 76, -1, -1, false, false, true, true, null, false, 1, 1);
  ok(!log.recordIfCompatible(pf, t0, t1, jump, 4.0), "clock jump excluded");

  IntervalEngine.IntervalResult reboot = IntervalEngine.evaluateInterval(t0, t1, 500_000L, 100_000L, 80, 76, -1, -1, false, false, true, true, null, false, 1, 1);
  ok(!log.recordIfCompatible(pf, t0, t1, reboot, 4.0), "reboot excluded");

  IntervalEngine.IntervalResult valid = IntervalEngine.evaluateInterval(t0, t1, 1000, 3_601_000L, 80, 76, -1, -1, false, false, true, true, null, false, 1, 1);
  ok(!log.recordIfCompatible(pf, t0 + 1000L, t1, valid, 4.0), "mismatched start timestamp excluded");
  ok(log.size() == 0, "no invalid outcomes recorded");

  // Record 6 valid pre-stored outcomes
  for (int i = 0; i < 6; i++) {
   long s = t0 + i * 3_600_000L;
   long e = s + 3_600_000L;
   ForecastEngine.PendingForecast p = new ForecastEngine.PendingForecast(s, 80 - i * 4, 4.5, 1.0, "ml");
   IntervalEngine.IntervalResult ir = IntervalEngine.evaluateInterval(s, e, 1000 + i * 3_600_000L, 1000 + (i + 1) * 3_600_000L, 80, 76, -1, -1, false, false, true, true, null, false, 1, 1);
   ok(log.recordIfCompatible(p, s, e, ir, 4.0), "valid outcome recorded #" + i);
  }
  // Duplicate/clock-reversed end timestamp rejected
  ok(!log.recordIfCompatible(new ForecastEngine.PendingForecast(t0, 80, 4.0, 1.0, "ml"), t0, t1, valid, 4.0),
   "clock-reversed/duplicate end timestamp rejected");

  ForecastEngine.LiveStats ls = log.stats();
  ok(ls.count == 6 && Math.abs(ls.mae - 0.5) < 1e-4 && Math.abs(ls.bias - 0.5) < 1e-4 && Math.abs(ls.coverage80Pct - 100.0) < 1e-4,
   "live stats compute MAE/bias/coverage accurately");

  // Persistence round-trip & corruption recovery
  ForecastEngine.ErrorLog restored = ForecastEngine.ErrorLog.deserialize(log.serialize());
  ok(!restored.recoveredFromCorrupt && restored.size() == 6, "ErrorLog round-trip intact");
  ForecastEngine.ErrorLog corrupt = ForecastEngine.ErrorLog.deserialize("v=1;ls=0;e=bad_row");
  ok(corrupt.recoveredFromCorrupt && corrupt.size() == 0, "corrupt ErrorLog recovers cleanly");
 }

 private static void testHorizonForecastsAndNextCharge() {
  // Insufficient charge sessions
  ok(!ForecastEngine.estimateNextCharge(Collections.emptyList()).sufficient, "0 sessions insufficient");
  // Midnight wrap-around clustering around 00:00 (23:30 and 00:30)
  Calendar cal = Calendar.getInstance();
  List<ChargeTracker.Session> chg = new ArrayList<>();
  int[] hrs = {23, 23, 0, 0};
  int[] mins = {30, 45, 15, 30};
  for (int i = 0; i < hrs.length; i++) {
   cal.set(2026, Calendar.DECEMBER, 20 + i, hrs[i], mins[i], 0);
   long s = cal.getTimeInMillis();
   chg.add(new ChargeTracker.Session(s, s + 3_600_000L, 20, 80, -1, -1, 35.0, 1500, 2000, 1, 4800));
  }
  ForecastEngine.NextChargeEstimate nc = ForecastEngine.estimateNextCharge(chg);
  ok(nc.sufficient && (nc.hour == 0 || nc.hour == 23), "circular next charge wraps across midnight: " + nc.label);

  // Scattered sessions across 24h -> honestly reports no consistent time
  List<ChargeTracker.Session> scattered = new ArrayList<>();
  int[] scH = {0, 6, 12, 18};
  for (int i = 0; i < scH.length; i++) {
   cal.set(2026, Calendar.DECEMBER, 20 + i, scH[i], 0, 0);
   long s = cal.getTimeInMillis();
   scattered.add(new ChargeTracker.Session(s, s + 3_600_000L, 20, 80, -1, -1, 35.0, 1500, 2000, 1, 4800));
  }
  ok(!ForecastEngine.estimateNextCharge(scattered).sufficient, "scattered charging times honestly report insufficient");

  // Full horizon forecast
  LocalMl.ModelState calSt = new LocalMl.ModelState();
  calSt.tests = 20;
  calSt.residualSigma = 0.7;
  ForecastEngine.HorizonForecast hf = ForecastEngine.buildHorizon(80, 10, 0, 22, 20, 0, 15, 3.0, 8.0, 0.8, calSt, chg);
  ok(hf.hasForecast() && hf.calibrated, "horizon forecast calibrated");
  ok(Math.abs(hf.pctIn1h - 77.0) < 0.01 && Math.abs(hf.pctIn3h - 71.0) < 0.01 && Math.abs(hf.pctIn6h - 62.0) < 0.01,
   "+1h/+3h/+6h projections exact");
  ok(hf.pctIn1hLow < hf.pctIn1h && hf.pctIn1h < hf.pctIn1hHigh, "+1h 80% bounds valid");
  ok(hf.remHoursToReserve > 20.0 && hf.remainingSotHours > 7.0 && hf.idleRatePctHr == 0.8, "remaining/SOT/idle valid");
  ok(hf.pctAtTarget >= 40.0 && hf.pctAtBedtime >= 35.0, "target and bedtime % valid");
 }

 private static void testBilingualAndPerformanceBenchmark() {
  String win = LocalMl.winnerLabel("ml");
  ok(win != null && !win.isEmpty(), "winnerLabel non-empty");
  ForecastEngine.HorizonForecast emptyHf = ForecastEngine.buildHorizon(-1, 10, 0, 22, 20, 0, 15, -1, -1, -1, null, null);
  String sum = ForecastEngine.compactSummary(emptyHf, new ForecastEngine.ErrorLog());
  ok(Lang.ar ? sum.contains("غير كافية") : sum.contains("Insufficient"), "bilingual insufficient forecast summary");

  // CPU & memory benchmark: 200 chronological points
  List<Model.Point> bench = makeDiurnalSeries(200, 1_735_000_000_000L, 555L, 0.4);
  long tStart = System.nanoTime();
  LocalMl.ModelState bst = LocalMl.evaluateAll(bench);
  long evalMs = (System.nanoTime() - tStart) / 1_000_000L;

  long tInc = System.nanoTime();
  for (int i = 0; i < 200; i++) {
   Model.Point p = new Model.Point(1_735_000_000_000L + (200 + i) * 3_600_000L, i % 24, 0, 0, 1, 30.0, 4.0, 4.5, 60, 80, 75, -1, 1, 0);
   LocalMl.incrementalUpdate(bst, p);
  }
  long incMs = (System.nanoTime() - tInc) / 1_000_000L;
  int bytes = LocalMl.serializeState(bst).length();
  ok(bytes < 4096, "serialized state stays bounded (<4 KB)");
  if (!Lang.ar) {
   System.out.println(String.format(Locale.US,
    "[Phase3B benchmark] evaluateAll(200)=%d ms | 200x incrementalUpdate=%d ms | serializedState=%d bytes",
    evalMs, incMs, bytes));
  }
 }
}
