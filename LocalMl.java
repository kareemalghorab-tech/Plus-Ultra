package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java on-device Machine Learning module (Phase 3B).
 * Uses identical causal features for training and inference (fixes ML-01).
 * Runs incremental chronological walk-forward validation across simple baselines
 * (prev_rate, recent_mean, ema, hourly) and lightweight personalized models (ml, knn),
 * tracking MAE, RMSE, bias, and empirical 80% interval coverage, with automatic fallback
 * to the best baseline when personalized models do not beat it out-of-sample.
 * Supports bounded O(1) incremental updates and versioned state persistence.
 */
class LocalMl {
 static final int DIM = 10;
 static final int STATE_VERSION = 3;
 static final int MIN_SELECTION_TESTS = 10;
 static final int RECALIB_INTERVAL = 20;
 static final int MIN_LIVE_SIGMA_SAMPLES = 8;
 static final int MAX_RECENT = 12;
 static final int MAX_RESIDUALS = 40;
 static final double EMA_ALPHA = 0.30;
 static final double Z_80 = 1.2816;
 private static final double WEIGHT_CLIP = 20.0;
 // Features: bias, sin(h), cos(h), weekend, saver, screenOn, cellular, excessTemp, thermal, prevRate
 // During causal training & inference, Model.beforeInterval(p) masks screenOn/netType/thermal/screenOnFrac.

 static class ModelState {
  int version = STATE_VERSION;
  final double[] weights = new double[DIM];
  double mae = -1;
  double knnMae = -1;
  double baseMae = -1;          // prev_rate baseline MAE
  double recentMeanMae = -1;
  double emaMae = -1;
  double hourlyMae = -1;

  double rmse = -1;             // effective RMSE
  double bias = 0.0;            // effective bias mean(pred - actual)
  double residualSigma = -1;    // effective sigma used by BatteryBudget & ForecastEngine
  double coveragePct = -1;      // effective 80% interval coverage %

  // 1) Offline chronological walk-forward metrics (latest window, max 80)
  int offlineTests = 0;
  double offlineMae = -1;
  double offlineRmse = -1;
  double offlineBias = 0.0;
  double offlineSigma = -1;
  double offlineCoveragePct = -1;

  // 2) Live metrics from PRE-ISSUED saved forecasts ONLY (never reconstructed estimates!)
  int liveCount = 0;
  int liveCovHits = 0;
  int liveCovTotal = 0;
  int preIssuedSinceOffline = 0;
  int preIssuedSinceWinnerChange = 0;
  double liveMae = -1;
  double liveRmse = -1;
  double liveBias = 0.0;
  double liveSigma = -1;
  double liveCoveragePct = -1;

  // 3) Reconstructed (shadow) metrics when no pre-issued forecast was saved (never labeled live!)
  int reconstructedCount = 0;
  int knnFallbackCount = 0;
  double reconMae = -1;
  double reconRmse = -1;
  double reconBias = 0.0;
  double reconSigma = -1;
  final double[] reconBuf = new double[MAX_RESIDUALS];
  int reconCount = 0;
  int reconHead = 0;

  // Recalibration, model-change & history identity tracking
  int samplesSinceRecalib = 0;
  int fullEvalCount = 0;
  int winnerChangeCount = 0;
  long historySig = 0L;
  int historySize = 0;
  long firstHistoryTs = -1L;
  long lastHistoryTs = -1L;

  double mlRmse = -1;
  double knnRmse = -1;
  double prevRateRmse = -1;
  double recentMeanRmse = -1;
  double emaRmse = -1;
  double hourlyRmse = -1;

  double mlBias = 0.0;
  double knnBias = 0.0;
  double prevRateBias = 0.0;

  // Strictly non-overlapping evaluated sample count: offlineTests + preIssuedSinceOffline
  int tests = 0;
  String winner = "baseline";   // "ml", "knn", "hourly", "ema", "recent_mean", "baseline" (prev_rate)
  String bestBaseline = "prev_rate";
  boolean usingFallback = true;
  boolean causalOnly = true;
  boolean recoveredFromCorrupt = false;

  // Bounded incremental learning state
  long lastProcessedTs = -1L;
  int processedCount = 0;
  double emaRate = -1.0;
  final double[] recentBuf = new double[MAX_RECENT];
  int recentCount = 0;
  int recentHead = 0;
  final double[] hourlyAvg = new double[24];
  final int[] hourlyCnt = new int[24];
  // Rolling ring of PRE-ISSUED saved forecast residuals ONLY (preserved across recalibrations & restart)
  final double[] residualBuf = new double[MAX_RESIDUALS];
  int residualCount = 0;
  int residualHead = 0;

  ModelState() {
   Arrays.fill(hourlyAvg, -1.0);
   weights[0] = 3.5;
   weights[9] = 0.4;
  }

  void recordHistoryIdentity(List<Model.Point> rows) {
   long[] id = computeHistoryIdentity(rows);
   this.historySize = (int) id[0];
   this.firstHistoryTs = id[1];
   this.lastHistoryTs = id[2];
   this.historySig = id[3];
  }

  boolean matchesHistory(List<Model.Point> rows) {
   long[] id = computeHistoryIdentity(rows);
   return this.historySize == (int) id[0]
    && this.firstHistoryTs == id[1]
    && this.lastHistoryTs == id[2]
    && this.historySig == id[3];
  }

  double recentMean() {
   if (recentCount <= 0) return -1.0;
   double s = 0.0;
   for (int i = 0; i < recentCount; i++) s += recentBuf[i];
   return s / recentCount;
  }

  void pushRecent(double r) {
   recentBuf[recentHead] = r;
   recentHead = (recentHead + 1) % MAX_RECENT;
   if (recentCount < MAX_RECENT) recentCount++;
  }

  void pushResidual(double err) {
   if (!Double.isFinite(err)) return;
   residualBuf[residualHead] = err;
   residualHead = (residualHead + 1) % MAX_RESIDUALS;
   if (residualCount < MAX_RESIDUALS) residualCount++;
  }

  void pushRecon(double err) {
   if (!Double.isFinite(err)) return;
   reconBuf[reconHead] = err;
   reconHead = (reconHead + 1) % MAX_RESIDUALS;
   if (reconCount < MAX_RESIDUALS) reconCount++;
  }

  private static double bufRmse(double[] buf, int count) {
   if (count <= 0) return -1.0;
   double sq = 0.0;
   for (int i = 0; i < count; i++) sq += buf[i] * buf[i];
   return Math.sqrt(sq / count);
  }
  private static double bufMae(double[] buf, int count) {
   if (count <= 0) return -1.0;
   double s = 0.0;
   for (int i = 0; i < count; i++) s += Math.abs(buf[i]);
   return s / count;
  }
  private static double bufBias(double[] buf, int count) {
   if (count <= 0) return 0.0;
   double s = 0.0;
   for (int i = 0; i < count; i++) s += buf[i];
   return s / count;
  }

  double rollingResidualRmse() { return bufRmse(residualBuf, residualCount); }
  double rollingResidualMae() { return bufMae(residualBuf, residualCount); }
  double rollingResidualBias() { return bufBias(residualBuf, residualCount); }
  double rollingReconRmse() { return bufRmse(reconBuf, reconCount); }
  double rollingReconMae() { return bufMae(reconBuf, reconCount); }
  double rollingReconBias() { return bufBias(reconBuf, reconCount); }
 }

 /** Lightweight deterministic FNV-1a 64-bit fingerprint over exact ordered history. */
 static long[] computeHistoryIdentity(List<Model.Point> rows) {
  if (rows == null || rows.isEmpty()) return new long[]{0L, -1L, -1L, 0L};
  long h = 0xcbf29ce484222325L;
  long firstTs = rows.get(0) != null ? rows.get(0).timestamp : -1L;
  long lastTs = rows.get(rows.size() - 1) != null ? rows.get(rows.size() - 1).timestamp : -1L;
  for (Model.Point p : rows) {
   long v = p == null ? 0xdeadbeefL : (p.timestamp ^ (p.hour * 31L) ^ (p.saver * 131L)
    ^ (p.weekend * 997L) ^ (p.levelStart * 17L) ^ (p.levelEnd * 53L) ^ Math.round(p.rate * 1000.0));
   h ^= v;
   h *= 0x100000001b3L;
  }
  return new long[]{rows.size(), firstTs, lastTs, h};
 }

 static class Anomaly {
  final boolean abnormal;
  final double expected;
  final double actual;
  final double excess;
  final String message;

  Anomaly(boolean abnormal, double expected, double actual, double excess, String message) {
   this.abnormal = abnormal;
   this.expected = expected;
   this.actual = actual;
   this.excess = excess;
   this.message = message;
  }
 }

 static class SlotSummary {
  final String label;
  final int saverOnCount;
  final int saverOffCount;
  final double saverOnAvg;
  final double saverOffAvg;
  final String recommendation;

  SlotSummary(String label, int saverOnCount, int saverOffCount,
              double saverOnAvg, double saverOffAvg, String recommendation) {
   this.label = label;
   this.saverOnCount = saverOnCount;
   this.saverOffCount = saverOffCount;
   this.saverOnAvg = saverOnAvg;
   this.saverOffAvg = saverOffAvg;
   this.recommendation = recommendation;
  }
 }

 static class TimeSavedEstimate {
  final int minutesPerCharge;
  final String accuracy; // Lang.pick("High","عالية"), Lang.pick("Medium","متوسطة"), Lang.pick("Low","منخفضة"), Lang.pick("Insufficient","غير كافية")
  final String summary;

  TimeSavedEstimate(int minutesPerCharge, String accuracy, String summary) {
   this.minutesPerCharge = minutesPerCharge;
   this.accuracy = accuracy;
   this.summary = summary;
  }
 }

 static double[] features(Model.Point p) {
  double rad = 2.0 * Math.PI * p.hour / 24.0;
  double wk = p.weekend == 1 ? 1.0 : 0.0;
  double sav = p.saver == 1 ? 1.0 : 0.0;
  double scr = p.screenOn == 1 ? 1.0 : (p.screenOn == 0 ? 0.0 : 0.5);
  double cell = p.netType == 2 ? 1.0 : 0.0;
  double temp = Double.isFinite(p.tempC) ? Math.max(0.0, Math.min(20.0, p.tempC - 28.0)) / 10.0 : 0.0;
  double therm = p.thermal > 0 ? Math.min(4, p.thermal) / 4.0 : 0.0;
  double prev = p.previous >= 0 ? Math.min(25.0, p.previous) / 10.0 : 0.4;
  return new double[]{1.0, Math.sin(rad), Math.cos(rad), wk, sav, scr, cell, temp, therm, prev};
 }

 /**
  * Strictly causal feature vector shared identically between training and inference (ML-01).
  * Masks end-of-interval / unknown-at-start fields via Model.beforeInterval().
  */
 static double[] causalFeatures(Model.Point p) {
  if (p == null) return new double[DIM];
  return features(Model.beforeInterval(p));
 }

 static double dot(double[] w, double[] x) {
  double s = 0;
  for (int i = 0; i < DIM; i++) s += w[i] * x[i];
  return Model.clampRate(s);
 }

 private static void sgdStep(double[] w, double[] x, double targetRate, double lr, double reg, double recency) {
  double pred = dot(w, x);
  double err = pred - targetRate;
  for (int j = 0; j < DIM; j++) {
   double decay = (j == 0) ? 0.0 : reg * w[j];
   double next = w[j] - lr * recency * (err * x[j] + decay);
   if (!Double.isFinite(next)) next = 0.0;
   if (next > WEIGHT_CLIP) next = WEIGHT_CLIP;
   else if (next < -WEIGHT_CLIP) next = -WEIGHT_CLIP;
   w[j] = next;
  }
 }

 static double[] train(List<Model.Point> rows) {
  double[] w = new double[DIM];
  if (rows == null || rows.isEmpty()) return w;
  w[0] = 3.5; // reasonable bias prior
  w[9] = 0.4; // mild dependence on previous rate
  List<Model.Point> ordered = sortChronological(rows);
  double lr = 0.045;
  double reg = 0.01;
  int epochs = Math.min(10, Math.max(4, ordered.size() / 6));
  for (int ep = 0; ep < epochs; ep++) {
   double step = lr / (1.0 + ep * 0.2);
   for (int i = 0; i < ordered.size(); i++) {
    Model.Point p = ordered.get(i);
    double[] x = causalFeatures(p);
    double rec = 0.65 + 0.35 * ((i + 1.0) / ordered.size());
    sgdStep(w, x, p.rate, step, reg, rec);
   }
  }
  return w;
 }

 private static List<Model.Point> sortChronological(List<Model.Point> rows) {
  ArrayList<Model.Point> clean = new ArrayList<>();
  if (rows == null) return clean;
  boolean hasTs = false;
  for (Model.Point p : rows) {
   if (p != null && p.isValidSample()) {
    clean.add(p);
    if (p.timestamp > 0) hasTs = true;
   }
  }
  if (hasTs) {
   clean.sort((a, b) -> {
    if (a.timestamp <= 0 && b.timestamp <= 0) return 0;
    if (a.timestamp <= 0) return -1;
    if (b.timestamp <= 0) return 1;
    return Long.compare(a.timestamp, b.timestamp);
   });
  }
  return clean;
 }

 private static double hourlyPrediction(ModelState st, int hour, double fallback) {
  int h = ((hour % 24) + 24) % 24;
  int c = st.hourlyCnt[h];
  if (c <= 0 || st.hourlyAvg[h] < 0) return fallback;
  // Shrink toward fallback when count is small (empirical Bayes smoothing).
  double w = c / (c + 2.0);
  return fallback >= 0 ? (w * st.hourlyAvg[h] + (1.0 - w) * fallback) : st.hourlyAvg[h];
 }

 private static void updateHourly(ModelState st, int hour, double rate) {
  int h = ((hour % 24) + 24) % 24;
  if (st.hourlyCnt[h] <= 0 || st.hourlyAvg[h] < 0) {
   st.hourlyAvg[h] = rate;
   st.hourlyCnt[h] = 1;
  } else {
   // Bounded recency weight so concept drift adapts gradually without exploding memory.
   int nextCnt = Math.min(20, st.hourlyCnt[h] + 1);
   double alpha = Math.max(0.15, 1.0 / nextCnt);
   st.hourlyAvg[h] = st.hourlyAvg[h] * (1.0 - alpha) + rate * alpha;
   st.hourlyCnt[h] = nextCnt;
  }
 }

 private static final class MetricAcc {
  double absSum = 0, sqSum = 0, biasSum = 0;
  int n = 0, covHits = 0;
  double rollingSq = 0;
  void add(double pred, double actual) {
   double err = pred - actual;
   if (n >= 3) {
    double sigma = Math.max(0.25, Math.sqrt(rollingSq / n));
    if (Math.abs(err) <= Z_80 * sigma) covHits++;
   }
   absSum += Math.abs(err);
   sqSum += err * err;
   rollingSq += err * err;
   biasSum += err;
   n++;
  }
  double mae() { return n > 0 ? absSum / n : -1; }
  double rmse() { return n > 0 ? Math.sqrt(sqSum / n) : -1; }
  double bias() { return n > 0 ? biasSum / n : 0; }
  double coveragePct() { return n > 3 ? (covHits * 100.0) / (n - 3) : -1; }
 }

 /**
  * Single-pass O(T) chronological walk-forward evaluator comparing simple baselines
  * (prev_rate, recent_mean, ema, hourly) against lightweight personalized models (ml, knn).
  * No future-data leakage: every prediction sees ONLY strictly earlier samples and causal features.
  */
 static ModelState evaluateAll(List<Model.Point> rows) {
  ModelState st = new ModelState();
  List<Model.Point> ordered = sortChronological(rows);
  if (ordered.size() < Model.MIN_SAMPLES + 2) {
   // Still seed online baseline state for cold/early forecasts.
   for (Model.Point p : ordered) {
    st.pushRecent(p.rate);
    st.emaRate = st.emaRate < 0 ? p.rate : (EMA_ALPHA * p.rate + (1.0 - EMA_ALPHA) * st.emaRate);
    updateHourly(st, p.hour, p.rate);
    if (p.timestamp > st.lastProcessedTs) st.lastProcessedTs = p.timestamp;
    st.processedCount++;
   }
   st.winner = st.emaRate >= 0 ? "ema" : "baseline";
   st.bestBaseline = st.emaRate >= 0 ? "ema" : "prev_rate";
   st.usingFallback = true;
   st.fullEvalCount = 1;
   st.recordHistoryIdentity(rows);
   return st;
  }

  MetricAcc mMl = new MetricAcc(), mKnn = new MetricAcc();
  MetricAcc mPrev = new MetricAcc(), mMean = new MetricAcc(), mEma = new MetricAcc(), mHour = new MetricAcc();
  int evalStart = Math.max(Model.MIN_SAMPLES, ordered.size() - 80);

  for (int i = 0; i < ordered.size(); i++) {
   Model.Point p = ordered.get(i);
   Model.Point blind = Model.beforeInterval(p);
   double[] xCausal = features(blind);

   double prevPred = p.previous >= 0 ? p.previous : st.emaRate;
   double meanPred = st.recentMean();
   double emaPred = st.emaRate;
   double hourPred = hourlyPrediction(st, p.hour, emaPred >= 0 ? emaPred : meanPred);
   double mlPred = dot(st.weights, xCausal);

   if (i >= evalStart && p.previous >= 0 && meanPred >= 0 && emaPred >= 0 && hourPred >= 0) {
    List<Model.Point> past = ordered.subList(0, i);
    double knnPred = Model.estimate(past, blind);
    if (knnPred >= 0) {
     mMl.add(mlPred, p.rate);
     mKnn.add(knnPred, p.rate);
     mPrev.add(prevPred, p.rate);
     mMean.add(meanPred, p.rate);
     mEma.add(emaPred, p.rate);
     mHour.add(hourPred, p.rate);
    }
   }

   // Strictly AFTER scoring, update incremental causal state with p.
   double lr = 0.045 / (1.0 + st.processedCount * 0.008);
   sgdStep(st.weights, xCausal, p.rate, lr, 0.01, 1.0);
   st.pushRecent(p.rate);
   st.emaRate = st.emaRate < 0 ? p.rate : (EMA_ALPHA * p.rate + (1.0 - EMA_ALPHA) * st.emaRate);
   updateHourly(st, p.hour, p.rate);
   if (p.timestamp > st.lastProcessedTs) st.lastProcessedTs = p.timestamp;
   st.processedCount++;
  }

  st.offlineTests = mMl.n;
  st.tests = mMl.n;
  if (mMl.n > 0) {
   st.mae = mMl.mae();
   st.mlRmse = mMl.rmse();
   st.mlBias = mMl.bias();
   st.knnMae = mKnn.mae();
   st.knnRmse = mKnn.rmse();
   st.knnBias = mKnn.bias();
   st.baseMae = mPrev.mae();
   st.prevRateRmse = mPrev.rmse();
   st.prevRateBias = mPrev.bias();
   st.recentMeanMae = mMean.mae();
   st.recentMeanRmse = mMean.rmse();
   st.emaMae = mEma.mae();
   st.emaRmse = mEma.rmse();
   st.hourlyMae = mHour.mae();
   st.hourlyRmse = mHour.rmse();

   // Pick best simple baseline first (prev_rate, recent_mean, ema, hourly).
   String bestB = "prev_rate";
   double bestBMae = st.baseMae, bestBRmse = st.prevRateRmse;
   MetricAcc bestBAcc = mPrev;
   if (st.recentMeanMae < bestBMae || (Math.abs(st.recentMeanMae - bestBMae) < 1e-6 && st.recentMeanRmse < bestBRmse)) {
    bestB = "recent_mean"; bestBMae = st.recentMeanMae; bestBRmse = st.recentMeanRmse; bestBAcc = mMean;
   }
   if (st.emaMae < bestBMae || (Math.abs(st.emaMae - bestBMae) < 1e-6 && st.emaRmse < bestBRmse)) {
    bestB = "ema"; bestBMae = st.emaMae; bestBRmse = st.emaRmse; bestBAcc = mEma;
   }
   if (st.hourlyMae < bestBMae || (Math.abs(st.hourlyMae - bestBMae) < 1e-6 && st.hourlyRmse < bestBRmse)) {
    bestB = "hourly"; bestBMae = st.hourlyMae; bestBRmse = st.hourlyRmse; bestBAcc = mHour;
   }
   st.bestBaseline = bestB;

   // Personalized model wins ONLY when it strictly beats best simple baseline on MAE
   // without materially degrading RMSE (<= +5%).
   boolean mlBeats = st.offlineTests >= MIN_SELECTION_TESTS && st.mae < bestBMae && st.mlRmse <= bestBRmse * 1.05;
   boolean knnBeats = st.offlineTests >= MIN_SELECTION_TESTS && st.knnMae < bestBMae && st.knnRmse <= bestBRmse * 1.05;

   MetricAcc winAcc = bestBAcc;
   if (mlBeats && (!knnBeats || st.mae <= st.knnMae)) {
    st.winner = "ml";
    st.usingFallback = false;
    winAcc = mMl;
   } else if (knnBeats) {
    st.winner = "knn";
    st.usingFallback = false;
    winAcc = mKnn;
   } else {
    st.winner = "prev_rate".equals(bestB) ? "baseline" : bestB;
    st.usingFallback = true;
   }
   st.offlineMae = winAcc.mae();
   st.offlineRmse = winAcc.rmse();
   st.offlineBias = winAcc.bias();
   st.offlineSigma = winAcc.rmse();
   st.offlineCoveragePct = winAcc.coveragePct();

   st.rmse = st.offlineRmse;
   st.bias = st.offlineBias;
   st.residualSigma = st.offlineSigma;
   st.coveragePct = st.offlineCoveragePct;
  }
  st.samplesSinceRecalib = 0;
  st.fullEvalCount = 1;
  st.recordHistoryIdentity(rows);
  return st;
 }

 /** Returns true when bounded periodic recalibration or drift-triggered reselection is due. */
 static boolean shouldRecalibrate(ModelState st) {
  if (st == null) return false;
  if (st.samplesSinceRecalib >= RECALIB_INTERVAL) return true;
  if (st.samplesSinceRecalib < MIN_LIVE_SIGMA_SAMPLES || st.offlineSigma <= 0.0) return false;
  boolean liveDrift = st.liveCount >= MIN_LIVE_SIGMA_SAMPLES && st.liveSigma > st.offlineSigma * 1.5;
  boolean reconDrift = st.reconstructedCount >= MIN_LIVE_SIGMA_SAMPLES && st.reconSigma > st.offlineSigma * 1.5;
  return liveDrift || reconDrift;
 }

 /**
  * Bounded O(1) incremental update without history (if winner is knn, honestly records
  * fallback count and tracks the error as reconstructed, never live).
  */
 static void incrementalUpdate(ModelState st, Model.Point p) {
  incrementalUpdate(st, null, p, -1.0);
 }

 /**
  * Incremental update with real prior history so kNN predicts accurately when it is the winner.
  * Without a pre-issued saved forecast, errors go into reconstructed (shadow) tracking only.
  */
 static void incrementalUpdate(ModelState st, List<Model.Point> priorHistory, Model.Point p) {
  incrementalUpdate(st, priorHistory, p, -1.0);
 }

 /**
  * Incremental update strictly separating:
  *  - Pre-issued saved forecasts (preIssuedPred >= 0) -> live* metrics & residualBuf
  *  - Reconstructed shadow estimates (preIssuedPred < 0) -> recon* metrics & reconBuf (NEVER labeled live!)
  * Updates effective residualSigma continuously with zero overlap double counting.
  */
 static void incrementalUpdate(ModelState st, List<Model.Point> priorHistory, Model.Point p, double preIssuedPred) {
  if (st == null || p == null || !p.isValidSample()) return;
  if (p.timestamp > 0 && st.lastProcessedTs > 0 && p.timestamp <= st.lastProcessedTs) return; // skip duplicate/clock-reversed

  boolean isPreIssued = Double.isFinite(preIssuedPred) && preIssuedPred >= 0.0;
  double pred;
  if (isPreIssued) {
   pred = preIssuedPred;
  } else {
   if ("knn".equals(st.winner) && (priorHistory == null || priorHistory.isEmpty())) {
    st.knnFallbackCount++;
   }
   pred = predictCausal(st, priorHistory, p);
  }

  st.samplesSinceRecalib++;
  if (Double.isFinite(pred) && pred >= 0.0) {
   double err = pred - p.rate;
   if (isPreIssued) {
    // Check 80% coverage strictly against prior sigma BEFORE pushing the new residual.
    if (Double.isFinite(st.residualSigma) && st.residualSigma >= 0.0) {
     st.liveCovTotal++;
     if (Math.abs(err) <= Z_80 * Math.max(0.25, st.residualSigma)) st.liveCovHits++;
    }
    st.pushResidual(err);
    st.liveCount++;
    st.preIssuedSinceOffline++;
    st.preIssuedSinceWinnerChange++;
    st.liveMae = st.rollingResidualMae();
    st.liveRmse = st.rollingResidualRmse();
    st.liveBias = st.rollingResidualBias();
    st.liveSigma = st.liveRmse;
    st.liveCoveragePct = st.liveCovTotal >= 5 ? (st.liveCovHits * 100.0) / st.liveCovTotal : -1.0;

    // Non-overlapping confidence count: offline window + new pre-issued live forecasts since offline eval
    st.tests = st.offlineTests + st.preIssuedSinceOffline;
    if (st.residualCount >= MIN_LIVE_SIGMA_SAMPLES && st.liveSigma >= 0.0) {
     st.residualSigma = st.liveSigma;
     st.rmse = st.liveRmse;
     st.bias = st.liveBias;
     if (st.liveCoveragePct >= 0.0) st.coveragePct = st.liveCoveragePct;
    } else if (st.offlineSigma >= 0.0 && st.liveSigma >= 0.0 && st.tests > 0) {
     st.residualSigma = (st.offlineTests * st.offlineSigma + st.residualCount * st.liveSigma)
      / (st.offlineTests + st.residualCount);
     st.rmse = (st.offlineTests * Math.max(0.0, st.offlineRmse) + st.residualCount * st.liveRmse)
      / (st.offlineTests + st.residualCount);
     st.bias = (st.offlineTests * st.offlineBias + st.residualCount * st.liveBias)
      / (st.offlineTests + st.residualCount);
    } else if (st.liveSigma >= 0.0) {
     st.residualSigma = st.liveSigma;
     st.rmse = st.liveRmse;
     st.bias = st.liveBias;
    }
   } else {
    // Reconstructed (shadow) estimate: NEVER increment liveCount, liveCov*, or tests!
    st.pushRecon(err);
    st.reconstructedCount++;
    st.reconMae = st.rollingReconMae();
    st.reconRmse = st.rollingReconRmse();
    st.reconBias = st.rollingReconBias();
    st.reconSigma = st.reconRmse;
    // Update effective spread only when no pre-issued live errors are active yet.
    if (st.residualCount == 0 && st.reconSigma >= 0.0) {
     if (st.reconCount >= MIN_LIVE_SIGMA_SAMPLES) {
      st.residualSigma = st.reconSigma;
      st.rmse = st.reconRmse;
      st.bias = st.reconBias;
     } else if (st.offlineSigma >= 0.0 && (st.offlineTests + st.reconCount) > 0) {
      st.residualSigma = (st.offlineTests * st.offlineSigma + st.reconCount * st.reconSigma)
       / (st.offlineTests + st.reconCount);
     } else {
      st.residualSigma = st.reconSigma;
     }
    }
   }
  }

  // Strictly AFTER scoring, update causal SGD + baseline state.
  double[] x = causalFeatures(p);
  double lr = 0.045 / (1.0 + st.processedCount * 0.008);
  sgdStep(st.weights, x, p.rate, lr, 0.01, 1.0);
  st.pushRecent(p.rate);
  st.emaRate = st.emaRate < 0 ? p.rate : (EMA_ALPHA * p.rate + (1.0 - EMA_ALPHA) * st.emaRate);
  updateHourly(st, p.hour, p.rate);
  if (p.timestamp > st.lastProcessedTs) st.lastProcessedTs = p.timestamp;
  st.processedCount++;
 }

 /**
  * Production incremental path: runs O(1) incrementalUpdate with real priorHistory,
  * and triggers bounded periodic chronological recalibration & model reselection only when due.
  * Preserves error ring buffers and calibration continuity across recalibrations and model changes!
  * Avoids double-counting overlapping windows in tests.
  */
 static ModelState advanceWithHistory(ModelState st, List<Model.Point> priorHistory,
                                      Model.Point newPoint, List<Model.Point> postHistory,
                                      double preIssuedPred) {
  if (st == null) {
   return evaluateAll(postHistory);
  }
  incrementalUpdate(st, priorHistory, newPoint, preIssuedPred);
  if (shouldRecalibrate(st) && postHistory != null && postHistory.size() >= Model.MIN_SAMPLES + 2) {
   String prevWinner = st.winner;
   ModelState recalib = evaluateAll(postHistory);
   boolean modelChanged = !recalib.winner.equals(prevWinner);

   recalib.fullEvalCount = st.fullEvalCount + 1;
   recalib.winnerChangeCount = st.winnerChangeCount + (modelChanged ? 1 : 0);
   recalib.knnFallbackCount = st.knnFallbackCount;
   recalib.samplesSinceRecalib = 0;

   // ALWAYS preserve pre-issued saved forecast residual ring & cumulative live counters.
   System.arraycopy(st.residualBuf, 0, recalib.residualBuf, 0, MAX_RESIDUALS);
   recalib.residualCount = st.residualCount;
   recalib.residualHead = st.residualHead;
   recalib.liveCount = st.liveCount;
   recalib.liveCovHits = st.liveCovHits;
   recalib.liveCovTotal = st.liveCovTotal;
   recalib.liveMae = st.liveMae;
   recalib.liveRmse = st.liveRmse;
   recalib.liveBias = st.liveBias;
   recalib.liveSigma = st.liveSigma;
   recalib.liveCoveragePct = st.liveCoveragePct;

   // Overlap prevention: postHistory now includes all observations up to newPoint inside offlineTests.
   recalib.preIssuedSinceOffline = 0;
   recalib.tests = recalib.offlineTests;

   if (modelChanged) {
    // New model starts a fresh shadow reconstruction ring; pre-issued history stays intact.
    recalib.preIssuedSinceWinnerChange = 0;
    recalib.reconCount = 0;
    recalib.reconHead = 0;
    recalib.reconstructedCount = st.reconstructedCount;
    // Conservative sigma on winner change: never drop below active pre-issued error or offline sigma.
    if (recalib.residualCount >= 1 && recalib.liveSigma >= 0.0) {
     recalib.residualSigma = Math.max(recalib.offlineSigma, recalib.liveSigma);
     recalib.rmse = Math.max(Math.max(0.0, recalib.offlineRmse), recalib.liveRmse);
     recalib.bias = recalib.liveBias;
     if (recalib.liveCoveragePct >= 0.0) recalib.coveragePct = recalib.liveCoveragePct;
    }
   } else {
    // Same model winner: preserve full continuity of BOTH pre-issued AND reconstructed rings!
    recalib.preIssuedSinceWinnerChange = st.preIssuedSinceWinnerChange;
    System.arraycopy(st.reconBuf, 0, recalib.reconBuf, 0, MAX_RESIDUALS);
    recalib.reconCount = st.reconCount;
    recalib.reconHead = st.reconHead;
    recalib.reconstructedCount = st.reconstructedCount;
    recalib.reconMae = st.reconMae;
    recalib.reconRmse = st.reconRmse;
    recalib.reconBias = st.reconBias;
    recalib.reconSigma = st.reconSigma;

    if (recalib.residualCount >= MIN_LIVE_SIGMA_SAMPLES && recalib.liveSigma >= 0.0) {
     recalib.residualSigma = recalib.liveSigma;
     recalib.rmse = recalib.liveRmse;
     recalib.bias = recalib.liveBias;
     if (recalib.liveCoveragePct >= 0.0) recalib.coveragePct = recalib.liveCoveragePct;
    } else if (recalib.residualCount >= 1 && recalib.offlineSigma >= 0.0 && recalib.liveSigma >= 0.0) {
     recalib.residualSigma = (recalib.offlineTests * recalib.offlineSigma + recalib.residualCount * recalib.liveSigma)
      / (recalib.offlineTests + recalib.residualCount);
     recalib.rmse = (recalib.offlineTests * Math.max(0.0, recalib.offlineRmse) + recalib.residualCount * recalib.liveRmse)
      / (recalib.offlineTests + recalib.residualCount);
     recalib.bias = (recalib.offlineTests * recalib.offlineBias + recalib.residualCount * recalib.liveBias)
      / (recalib.offlineTests + recalib.residualCount);
    } else if (recalib.residualCount == 0 && recalib.reconCount >= MIN_LIVE_SIGMA_SAMPLES && recalib.reconSigma >= 0.0) {
     recalib.residualSigma = recalib.reconSigma;
     recalib.rmse = recalib.reconRmse;
     recalib.bias = recalib.reconBias;
    }
   }
   return recalib;
  }
  st.recordHistoryIdentity(postHistory);
  return st;
 }

 private static double predictCausal(ModelState st, List<Model.Point> rows, Model.Point query) {
  if (query == null) return st != null ? st.emaRate : -1.0;
  Model.Point blind = Model.beforeInterval(query);
  if (st != null) {
   if ("ml".equals(st.winner)) return dot(st.weights, features(blind));
   if ("knn".equals(st.winner) && rows != null && !rows.isEmpty()) {
    double k = Model.estimate(rows, blind);
    if (k >= 0) return k;
   }
   if ("hourly".equals(st.winner)) {
    double f = st.emaRate >= 0 ? st.emaRate : st.recentMean();
    double h = hourlyPrediction(st, blind.hour, f);
    if (h >= 0) return h;
   }
   if ("ema".equals(st.winner) && st.emaRate >= 0) return st.emaRate;
   if ("recent_mean".equals(st.winner) && st.recentMean() >= 0) return st.recentMean();
   // Honest causal fallback when knn was selected but caller had no history.
   if ("knn".equals(st.winner) && st.emaRate >= 0) return st.emaRate;
  }
  if (blind.previous >= 0) return blind.previous;
  if (st != null && st.emaRate >= 0) return st.emaRate;
  return Model.estimate(rows, blind);
 }

 static double predictBest(List<Model.Point> rows, Model.Point query, ModelState state) {
  return predictCausal(state, rows, query);
 }

 static String winnerLabel(String winner) {
  if ("ml".equals(winner)) return Lang.pick("Causal Linear ML", "نموذج خطي سببي");
  if ("knn".equals(winner)) return Lang.pick("Normalized kNN", "الجيران الأقرب (kNN)");
  if ("hourly".equals(winner)) return Lang.pick("Hourly baseline", "مرجع ساعي");
  if ("ema".equals(winner)) return Lang.pick("EMA smoothing baseline", "مرجع تمهيد EMA");
  if ("recent_mean".equals(winner)) return Lang.pick("Recent mean baseline", "مرجع المتوسط الحديث");
  return Lang.pick("Previous-rate baseline", "مرجع المعدل السابق");
 }

 /** Versioned, compact, pure-Java serialization for SharedPreferences persistence (v3). */
 static String serializeState(ModelState st) {
  if (st == null) return "";
  StringBuilder sb = new StringBuilder(1024);
  sb.append("v=").append(STATE_VERSION)
    .append(";win=").append(safeToken(st.winner))
    .append(";bb=").append(safeToken(st.bestBaseline))
    .append(";fb=").append(st.usingFallback ? 1 : 0)
    .append(";t=").append(st.tests)
    .append(";ot=").append(st.offlineTests)
    .append(";omae=").append(fmtNum(st.offlineMae))
    .append(";ormse=").append(fmtNum(st.offlineRmse))
    .append(";obias=").append(fmtNum(st.offlineBias))
    .append(";osig=").append(fmtNum(st.offlineSigma))
    .append(";ocov=").append(fmtNum(st.offlineCoveragePct))
    .append(";lc=").append(st.liveCount)
    .append(";lch=").append(st.liveCovHits)
    .append(";lct=").append(st.liveCovTotal)
    .append(";pso=").append(st.preIssuedSinceOffline)
    .append(";psw=").append(st.preIssuedSinceWinnerChange)
    .append(";lmae=").append(fmtNum(st.liveMae))
    .append(";lrmse=").append(fmtNum(st.liveRmse))
    .append(";lbias=").append(fmtNum(st.liveBias))
    .append(";lsig=").append(fmtNum(st.liveSigma))
    .append(";lcov=").append(fmtNum(st.liveCoveragePct))
    .append(";rnc=").append(st.reconstructedCount)
    .append(";kfb=").append(st.knnFallbackCount)
    .append(";rnmae=").append(fmtNum(st.reconMae))
    .append(";rnrmse=").append(fmtNum(st.reconRmse))
    .append(";rnbias=").append(fmtNum(st.reconBias))
    .append(";rnsig=").append(fmtNum(st.reconSigma))
    .append(";ssr=").append(st.samplesSinceRecalib)
    .append(";fec=").append(st.fullEvalCount)
    .append(";wcc=").append(st.winnerChangeCount)
    .append(";hs=").append(st.historySig)
    .append(";hsz=").append(st.historySize)
    .append(";hf=").append(st.firstHistoryTs)
    .append(";hl=").append(st.lastHistoryTs)
    .append(";lp=").append(st.lastProcessedTs)
    .append(";pc=").append(st.processedCount)
    .append(";ema=").append(fmtNum(st.emaRate))
    .append(";mae=").append(fmtNum(st.mae))
    .append(";kmae=").append(fmtNum(st.knnMae))
    .append(";bmae=").append(fmtNum(st.baseMae))
    .append(";rmae=").append(fmtNum(st.recentMeanMae))
    .append(";emae=").append(fmtNum(st.emaMae))
    .append(";hmae=").append(fmtNum(st.hourlyMae))
    .append(";rmse=").append(fmtNum(st.rmse))
    .append(";bias=").append(fmtNum(st.bias))
    .append(";sig=").append(fmtNum(st.residualSigma))
    .append(";cov=").append(fmtNum(st.coveragePct))
    .append(";rc=").append(st.recentCount)
    .append(";rh=").append(st.recentHead)
    .append(";w=").append(joinDoubles(st.weights))
    .append(";rb=").append(joinDoubles(st.recentBuf))
    .append(";ha=").append(joinDoubles(st.hourlyAvg))
    .append(";hc=").append(joinInts(st.hourlyCnt))
    .append(";resc=").append(st.residualCount)
    .append(";resh=").append(st.residualHead)
    .append(";resb=").append(joinDoubles(st.residualBuf))
    .append(";rnbc=").append(st.reconCount)
    .append(";rnbh=").append(st.reconHead)
    .append(";rnb=").append(joinDoubles(st.reconBuf));
  return sb.toString();
 }

 /** Strict deserialization with version, bounds & finiteness checks. Returns null on any corruption. */
 static ModelState deserializeState(String raw) {
  if (raw == null || raw.isEmpty() || raw.length() > 8192) return null;
  try {
   Map<String, String> kv = new HashMap<>();
   for (String part : raw.split(";")) {
    int eq = part.indexOf('=');
    if (eq <= 0 || eq >= part.length() - 1) return null;
    kv.put(part.substring(0, eq), part.substring(eq + 1));
   }
   int v = Integer.parseInt(kv.getOrDefault("v", "-1"));
   if (v != STATE_VERSION) return null;
   ModelState st = new ModelState();
   st.version = v;
   st.winner = kv.getOrDefault("win", "baseline");
   st.bestBaseline = kv.getOrDefault("bb", "prev_rate");
   st.usingFallback = "1".equals(kv.getOrDefault("fb", "1"));
   st.tests = parseIntBounded(kv.get("t"), 0, 1000000);
   st.offlineTests = parseIntBounded(kv.get("ot"), 0, 1000000);
   st.offlineMae = parseDoubleFinite(kv.get("omae"));
   st.offlineRmse = parseDoubleFinite(kv.get("ormse"));
   st.offlineBias = parseDoubleFinite(kv.get("obias"));
   st.offlineSigma = parseDoubleFinite(kv.get("osig"));
   st.offlineCoveragePct = parseDoubleFinite(kv.get("ocov"));
   st.liveCount = parseIntBounded(kv.get("lc"), 0, 1000000);
   st.liveCovHits = parseIntBounded(kv.get("lch"), 0, 1000000);
   st.liveCovTotal = parseIntBounded(kv.get("lct"), 0, 1000000);
   st.preIssuedSinceOffline = parseIntBounded(kv.get("pso"), 0, 1000000);
   st.preIssuedSinceWinnerChange = parseIntBounded(kv.get("psw"), 0, 1000000);
   st.liveMae = parseDoubleFinite(kv.get("lmae"));
   st.liveRmse = parseDoubleFinite(kv.get("lrmse"));
   st.liveBias = parseDoubleFinite(kv.get("lbias"));
   st.liveSigma = parseDoubleFinite(kv.get("lsig"));
   st.liveCoveragePct = parseDoubleFinite(kv.get("lcov"));
   st.reconstructedCount = parseIntBounded(kv.get("rnc"), 0, 1000000);
   st.knnFallbackCount = parseIntBounded(kv.get("kfb"), 0, 1000000);
   st.reconMae = parseDoubleFinite(kv.get("rnmae"));
   st.reconRmse = parseDoubleFinite(kv.get("rnrmse"));
   st.reconBias = parseDoubleFinite(kv.get("rnbias"));
   st.reconSigma = parseDoubleFinite(kv.get("rnsig"));
   st.samplesSinceRecalib = parseIntBounded(kv.get("ssr"), 0, 1000000);
   st.fullEvalCount = parseIntBounded(kv.get("fec"), 0, 1000000);
   st.winnerChangeCount = parseIntBounded(kv.get("wcc"), 0, 1000000);
   st.historySig = Long.parseLong(kv.get("hs"));
   st.historySize = parseIntBounded(kv.get("hsz"), 0, 1000000);
   st.firstHistoryTs = Long.parseLong(kv.get("hf"));
   st.lastHistoryTs = Long.parseLong(kv.get("hl"));
   st.lastProcessedTs = Long.parseLong(kv.get("lp"));
   st.processedCount = parseIntBounded(kv.get("pc"), 0, 1000000);
   st.emaRate = parseDoubleFinite(kv.get("ema"));
   st.mae = parseDoubleFinite(kv.get("mae"));
   st.knnMae = parseDoubleFinite(kv.get("kmae"));
   st.baseMae = parseDoubleFinite(kv.get("bmae"));
   st.recentMeanMae = parseDoubleFinite(kv.get("rmae"));
   st.emaMae = parseDoubleFinite(kv.get("emae"));
   st.hourlyMae = parseDoubleFinite(kv.get("hmae"));
   st.rmse = parseDoubleFinite(kv.get("rmse"));
   st.bias = parseDoubleFinite(kv.get("bias"));
   st.residualSigma = parseDoubleFinite(kv.get("sig"));
   st.coveragePct = parseDoubleFinite(kv.get("cov"));
   st.recentCount = parseIntBounded(kv.get("rc"), 0, MAX_RECENT);
   st.recentHead = parseIntBounded(kv.get("rh"), 0, MAX_RECENT - 1);
   if (!readDoubles(kv.get("w"), st.weights, -WEIGHT_CLIP, WEIGHT_CLIP)) return null;
   if (!readDoubles(kv.get("rb"), st.recentBuf, -1.0, Model.MAX_RATE)) return null;
   if (!readDoubles(kv.get("ha"), st.hourlyAvg, -1.0, Model.MAX_RATE)) return null;
   if (!readInts(kv.get("hc"), st.hourlyCnt, 0, 1000)) return null;
   st.residualCount = parseIntBounded(kv.get("resc"), 0, MAX_RESIDUALS);
   st.residualHead = parseIntBounded(kv.get("resh"), 0, MAX_RESIDUALS - 1);
   if (!readDoubles(kv.get("resb"), st.residualBuf, -Model.MAX_RATE, Model.MAX_RATE)) return null;
   st.reconCount = parseIntBounded(kv.get("rnbc"), 0, MAX_RESIDUALS);
   st.reconHead = parseIntBounded(kv.get("rnbh"), 0, MAX_RESIDUALS - 1);
   if (!readDoubles(kv.get("rnb"), st.reconBuf, -Model.MAX_RATE, Model.MAX_RATE)) return null;
   return st;
  } catch (Exception ignored) {
   return null;
  }
 }

 private static String safeToken(String s) {
  return s == null ? "baseline" : s.replaceAll("[^a-zA-Z0-9_]", "");
 }
 private static String fmtNum(double d) {
  return Double.isFinite(d) ? String.format(Locale.US, "%.5f", d) : "-1";
 }
 private static String joinDoubles(double[] arr) {
  StringBuilder sb = new StringBuilder();
  for (int i = 0; i < arr.length; i++) {
   if (i > 0) sb.append(',');
   sb.append(fmtNum(arr[i]));
  }
  return sb.toString();
 }
 private static String joinInts(int[] arr) {
  StringBuilder sb = new StringBuilder();
  for (int i = 0; i < arr.length; i++) {
   if (i > 0) sb.append(',');
   sb.append(arr[i]);
  }
  return sb.toString();
 }
 private static int parseIntBounded(String s, int min, int max) {
  int val = Integer.parseInt(s);
  if (val < min || val > max) throw new IllegalArgumentException("out of bounds");
  return val;
 }
 private static double parseDoubleFinite(String s) {
  double val = Double.parseDouble(s);
  if (!Double.isFinite(val)) throw new IllegalArgumentException("non-finite");
  return val;
 }
 private static boolean readDoubles(String s, double[] out, double min, double max) {
  if (s == null) return false;
  String[] parts = s.split(",");
  if (parts.length != out.length) return false;
  for (int i = 0; i < out.length; i++) {
   double v = Double.parseDouble(parts[i]);
   if (!Double.isFinite(v) || v < min || v > max) return false;
   out[i] = v;
  }
  return true;
 }
 private static boolean readInts(String s, int[] out, int min, int max) {
  if (s == null) return false;
  String[] parts = s.split(",");
  if (parts.length != out.length) return false;
  for (int i = 0; i < out.length; i++) {
   int v = Integer.parseInt(parts[i]);
   if (v < min || v > max) return false;
   out[i] = v;
  }
  return true;
 }

 static DrainAnomalyEngine.Result detectAnomaly(Model.Point target, List<Model.Point> priorHistory) {
  return DrainAnomalyEngine.evaluate(target, priorHistory);
 }

 static Anomaly detectAnomaly(double actualRate, double expectedRate) {
  if (actualRate < 0 || expectedRate < 0) {
   return new Anomaly(false, expectedRate, actualRate, 0, Lang.pick("Not enough data to detect anomalies.","لا توجد بيانات كافية لاكتشاف الشذوذ."));
  }
  double excess = actualRate - expectedRate;
  boolean abnormal = (actualRate >= Math.max(8.5, expectedRate * 1.6)) && excess >= 3.5;
  if (abnormal) {
   return new Anomaly(true, expectedRate, actualRate, excess,
    String.format(Locale.US, Lang.pick("Sudden drain: actual %.1f/hr vs expected %.1f/hr (+%.1f/hr).","استنزاف مفاجئ: الفعلي %.1f/س مقابل المتوقع %.1f/س (+%.1f/س)."), actualRate, expectedRate, excess));
  }
  return new Anomaly(false, expectedRate, actualRate, excess, Lang.pick("Drain is within your device's normal pattern.","الاستهلاك ضمن النمط الطبيعي لهاتفك."));
 }

 /**
  * Identifies best-performing settings across 4 daily periods.
  */
 static List<SlotSummary> bestByTimeSlot(List<Model.Point> rows) {
  String[] names = {Lang.pick("Morning (06–12)","الصباح (06–12)"), Lang.pick("Work/Afternoon (12–18)","العمل/الظهر (12–18)"), Lang.pick("Evening (18–00)","المساء (18–00)"), Lang.pick("Night (00–06)","الليل (00–06)")};
  double[] onSum = new double[4], offSum = new double[4];
  int[] onCnt = new int[4], offCnt = new int[4];
  if (rows != null) {
   for (Model.Point p : rows) {
    if (p == null || !p.isValidSample()) continue;
    int s = (p.hour >= 6 && p.hour < 12) ? 0 : (p.hour >= 12 && p.hour < 18 ? 1 : (p.hour >= 18 ? 2 : 3));
    if (p.saver == 1) { onSum[s] += p.rate; onCnt[s]++; }
    else { offSum[s] += p.rate; offCnt[s]++; }
   }
  }
  ArrayList<SlotSummary> out = new ArrayList<>();
  for (int i = 0; i < 4; i++) {
   double onAvg = onCnt[i] > 0 ? onSum[i] / onCnt[i] : -1;
   double offAvg = offCnt[i] > 0 ? offSum[i] / offCnt[i] : -1;
   String rec;
   if (onCnt[i] >= 2 && offCnt[i] >= 2) {
    if (offAvg - onAvg >= 1.2) rec = Lang.pick("Saving helps here (","التوفير يفرّق هنا (") + String.format(Locale.US, Lang.pick("-%.1f/hr","-%.1f/س"), offAvg - onAvg) + ")";
    else rec = Lang.pick("Small difference — keep Dynamic/120Hz","الفرق بسيط — حافظ على Dynamic/120Hz");
   } else if (offCnt[i] >= 2 && offAvg >= 7.0) {
    rec = Lang.pick("High-drain period — Predictive/Work mode recommended","فترة سحب مرتفع — يُنصح بوضع Predictive/Work");
   } else if (i == 3 && offCnt[i] >= 2 && offAvg >= 1.5) {
    rec = Lang.pick("High overnight drain — enable Night mode","سحب ليلي مرتفع — فعّل وضع Night");
   } else {
    rec = Lang.pick("Need more samples comparing Saver on vs off","تحتاج عينات أكثر مقارنةً بالتوفير");
   }
   out.add(new SlotSummary(names[i], onCnt[i], offCnt[i], onAvg, offAvg, rec));
  }
  return out;
 }

 /**
  * Estimates extra minutes gained per 80% usable charge with explicit accuracy badge.
  */
 static TimeSavedEstimate estimateTimeSaved(StudyEngine.AbResult ab, List<Model.Point> rows) {
  double before = -1, after = -1;
  int n = 0;
  String src = "";
  if (ab != null && ab.ready && ab.beforeAvg > 0.3 && ab.afterAvg > 0.3) {
   before = ab.beforeAvg;
   after = ab.afterAvg;
   n = Math.min(ab.beforeCount, ab.afterCount);
   src = Lang.pick("before/after comparison","مقارنة قبل/بعد");
  } else if (rows != null) {
   double onS = 0, offS = 0;
   int onC = 0, offC = 0;
   for (Model.Point p : rows) {
    if (p == null || !p.isValidSample()) continue;
    if (p.saver == 1) { onS += p.rate; onC++; }
    else { offS += p.rate; offC++; }
   }
   if (onC >= 3 && offC >= 3) {
    before = offS / offC;
    after = onS / onC;
    n = Math.min(onC, offC);
    src = Lang.pick("Saver vs normal comparison","مقارنة التوفير/العادي");
   }
  }
  if (before <= 0 || after <= 0) {
   return new TimeSavedEstimate(0, Lang.pick("Insufficient","غير كافية"), Lang.pick("Need at least 3 samples before and after enabling to estimate time saved.","نحتاج 3 عينات على الأقل قبل وبعد التفعيل لتقدير الوقت الموفّر."));
  }
  double hrsBefore = Math.min(72.0, 80.0 / before);
  double hrsAfter = Math.min(72.0, 80.0 / after);
  int minSaved = (int) Math.round((hrsAfter - hrsBefore) * 60.0);
  String acc = n >= 12 ? Lang.pick("High","عالية") : (n >= 6 ? Lang.pick("Medium","متوسطة") : Lang.pick("Low","منخفضة"));
  if (minSaved > 5) {
   return new TimeSavedEstimate(minSaved, acc,
    String.format(Locale.US, Lang.pick("Est. time saved: +%d min per 80%% charge (%s • %s accuracy).","تقدير الوقت الموفّر: +%d دقيقة لكل شحنة 80%% (%s • دقة %s)."), minSaved, src, acc));
  }
  if (minSaved < -5) {
   return new TimeSavedEstimate(minSaved, acc,
    String.format(Locale.US, Lang.pick("No apparent savings (%d min • %s • %s accuracy).","لا يوجد توفير ظاهر (%d دقيقة • %s • دقة %s)."), minSaved, src, acc));
  }
  return new TimeSavedEstimate(0, acc,
   String.format(Locale.US, Lang.pick("Impact is near zero right now (%s • %s accuracy).","التأثير قريب من الصفر حاليًا (%s • دقة %s)."), src, acc));
 }

 static class WindowStats {
  final int days;
  final int count;
  final double avgRate;
  final double weekdayAvg;
  final double weekendAvg;
  final double warmAvg; // >= 35C
  final double coolAvg; // < 35C

  WindowStats(int days, int count, double avgRate, double weekdayAvg, double weekendAvg, double warmAvg, double coolAvg) {
   this.days = days;
   this.count = count;
   this.avgRate = avgRate;
   this.weekdayAvg = weekdayAvg;
   this.weekendAvg = weekendAvg;
   this.warmAvg = warmAvg;
   this.coolAvg = coolAvg;
  }
 }

 static WindowStats rollingWindow(List<Model.Point> rows, int days, long nowMs) {
  if (rows == null || rows.isEmpty()) return new WindowStats(days, 0, -1, -1, -1, -1, -1);
  long cutoff = nowMs > 0 ? nowMs - (long) days * 86400000L : 0;
  double sum = 0, wkS = 0, weS = 0, wmS = 0, clS = 0;
  int cnt = 0, wkC = 0, weC = 0, wmC = 0, clC = 0;
  for (Model.Point p : rows) {
   if (p == null || !p.isValidSample()) continue;
   if (cutoff > 0 && p.timestamp > 0 && p.timestamp < cutoff) continue;
   sum += p.rate; cnt++;
   if (p.weekend == 1) { weS += p.rate; weC++; }
   else if (p.weekend == 0) { wkS += p.rate; wkC++; }
   if (Double.isFinite(p.tempC)) {
    if (p.tempC >= 35.0) { wmS += p.rate; wmC++; }
    else { clS += p.rate; clC++; }
   }
  }
  return new WindowStats(days, cnt, cnt > 0 ? sum / cnt : -1,
   wkC > 0 ? wkS / wkC : -1, weC > 0 ? weS / weC : -1,
   wmC > 0 ? wmS / wmC : -1, clC > 0 ? clS / clC : -1);
 }

 static class LearnedSchedule {
  final int peakHour;
  final int quietestHour;
  final double avgSleepRate;
  final boolean driftDetected;
  final String driftNote;

  LearnedSchedule(int peakHour, int quietestHour, double avgSleepRate, boolean driftDetected, String driftNote) {
   this.peakHour = peakHour;
   this.quietestHour = quietestHour;
   this.avgSleepRate = avgSleepRate;
   this.driftDetected = driftDetected;
   this.driftNote = driftNote;
  }
 }

 static LearnedSchedule learnSchedule(List<Model.Point> rows) {
  if (rows == null || rows.size() < 6) {
   return new LearnedSchedule(-1, -1, -1, false, Lang.pick("Waiting for more data to detect daily patterns or behavior shifts.","بانتظار مزيد من البيانات لاكتشاف النمط اليومي أو تغيّر السلوك."));
  }
  Model.HourlyStats hs = Model.hourlyProfile(rows);
  int peak = -1, quiet = -1;
  double maxR = -1, minR = 999;
  double sleepS = 0; int sleepC = 0;
  for (int h = 0; h < 24; h++) {
   if (hs.counts[h] < 1) continue;
   if (hs.avgRates[h] > maxR) { maxR = hs.avgRates[h]; peak = h; }
   if (hs.avgRates[h] < minR) { minR = hs.avgRates[h]; quiet = h; }
   if (h >= 0 && h <= 6) { sleepS += hs.avgRates[h] * hs.counts[h]; sleepC += hs.counts[h]; }
  }
  // Concept drift check: recent 10 samples vs previous 20 samples
  boolean drift = false;
  String driftNote = Lang.pick("Drain pattern is stable.","سلوك الاستهلاك مستقر.");
  if (rows.size() >= 20) {
   double rec = Model.averageRate(rows, 10);
   double old = 0; int oc = 0;
   for (int i = Math.max(0, rows.size() - 30); i < rows.size() - 10; i++) {
    Model.Point p = rows.get(i);
    if (p != null && p.isValidSample()) { old += p.rate; oc++; }
   }
   if (oc >= 6 && old > 0) {
    double oldAvg = old / oc;
    double pct = ((rec - oldAvg) / oldAvg) * 100.0;
    if (Math.abs(pct) >= 25.0 && Math.abs(rec - oldAvg) >= 1.2) {
     drift = true;
     driftNote = String.format(Locale.US, Lang.pick("Notable drain pattern shift (%+.0f%%: %.1f → %.1f/hr) — forecasts will adjust gradually.","تغيّر ملحوظ في نمط الاستهلاك (%+.0f%%: %.1f ← %.1f/س) — سيُعاد ضبط التوقعات تدريجيًا."), pct, oldAvg, rec);
    }
   }
  }
  return new LearnedSchedule(peak, quiet, sleepC > 0 ? sleepS / sleepC : -1, drift, driftNote);
 }

 static double movingAverageMae(List<Model.Point> rows, int window) {
  if (rows == null || rows.size() < window + 4) return -1;
  double err = 0; int n = 0;
  for (int i = window; i < rows.size(); i++) {
   Model.Point t = rows.get(i);
   if (t == null || !t.isValidSample()) continue;
   double s = 0; int c = 0;
   for (int j = i - window; j < i; j++) {
    Model.Point p = rows.get(j);
    if (p != null && p.isValidSample()) { s += p.rate; c++; }
   }
   if (c > 0) { err += Math.abs((s / c) - t.rate); n++; }
  }
  return n > 0 ? err / n : -1;
 }
}
