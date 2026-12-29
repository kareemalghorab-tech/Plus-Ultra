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
 static final int STATE_VERSION = 1;
 static final int MIN_SELECTION_TESTS = 10;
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

  double rmse = -1;             // winning model RMSE
  double bias = 0.0;            // winning model mean(pred - actual)
  double residualSigma = -1;    // empirical residual RMSE for prediction intervals
  double coveragePct = -1;      // empirical 80% interval coverage %

  double mlRmse = -1;
  double knnRmse = -1;
  double prevRateRmse = -1;
  double recentMeanRmse = -1;
  double emaRmse = -1;
  double hourlyRmse = -1;

  double mlBias = 0.0;
  double knnBias = 0.0;
  double prevRateBias = 0.0;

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
  final double[] residualBuf = new double[MAX_RESIDUALS];
  int residualCount = 0;
  int residualHead = 0;

  ModelState() {
   Arrays.fill(hourlyAvg, -1.0);
   weights[0] = 3.5;
   weights[9] = 0.4;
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

  double rollingResidualRmse() {
   if (residualCount <= 0) return -1.0;
   double sq = 0.0;
   for (int i = 0; i < residualCount; i++) sq += residualBuf[i] * residualBuf[i];
   return Math.sqrt(sq / residualCount);
  }

  double rollingResidualMae() {
   if (residualCount <= 0) return -1.0;
   double s = 0.0;
   for (int i = 0; i < residualCount; i++) s += Math.abs(residualBuf[i]);
   return s / residualCount;
  }

  double rollingResidualBias() {
   if (residualCount <= 0) return 0.0;
   double s = 0.0;
   for (int i = 0; i < residualCount; i++) s += residualBuf[i];
   return s / residualCount;
  }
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
   boolean mlBeats = st.tests >= MIN_SELECTION_TESTS && st.mae < bestBMae && st.mlRmse <= bestBRmse * 1.05;
   boolean knnBeats = st.tests >= MIN_SELECTION_TESTS && st.knnMae < bestBMae && st.knnRmse <= bestBRmse * 1.05;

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
   st.rmse = winAcc.rmse();
   st.bias = winAcc.bias();
   st.residualSigma = winAcc.rmse();
   st.coveragePct = winAcc.coveragePct();
  }
  return st;
 }

 /**
  * Bounded O(1) incremental update on a single newly observed valid causal sample.
  * Never retrains over history. Updates rolling error stats using the pre-update prediction.
  */
 static void incrementalUpdate(ModelState st, Model.Point p) {
  if (st == null || p == null || !p.isValidSample()) return;
  if (p.timestamp > 0 && st.lastProcessedTs > 0 && p.timestamp <= st.lastProcessedTs) return; // skip duplicate/clock-reversed
  double[] x = causalFeatures(p);
  double pred = predictCausal(st, null, p);
  if (pred >= 0) st.pushResidual(pred - p.rate);

  double lr = 0.045 / (1.0 + st.processedCount * 0.008);
  sgdStep(st.weights, x, p.rate, lr, 0.01, 1.0);
  st.pushRecent(p.rate);
  st.emaRate = st.emaRate < 0 ? p.rate : (EMA_ALPHA * p.rate + (1.0 - EMA_ALPHA) * st.emaRate);
  updateHourly(st, p.hour, p.rate);
  if (p.timestamp > st.lastProcessedTs) st.lastProcessedTs = p.timestamp;
  st.processedCount++;
 }

 private static double predictCausal(ModelState st, List<Model.Point> rows, Model.Point query) {
  if (query == null) return st != null ? st.emaRate : -1.0;
  Model.Point blind = Model.beforeInterval(query);
  if (st != null) {
   if ("ml".equals(st.winner)) return dot(st.weights, features(blind));
   if ("knn".equals(st.winner) && rows != null) {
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

 /** Versioned, compact, pure-Java serialization for SharedPreferences persistence. */
 static String serializeState(ModelState st) {
  if (st == null) return "";
  StringBuilder sb = new StringBuilder(512);
  sb.append("v=").append(STATE_VERSION)
    .append(";win=").append(safeToken(st.winner))
    .append(";bb=").append(safeToken(st.bestBaseline))
    .append(";fb=").append(st.usingFallback ? 1 : 0)
    .append(";t=").append(st.tests)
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
    .append(";resb=").append(joinDoubles(st.residualBuf));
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
   st.tests = parseIntBounded(kv.get("t"), 0, 100000);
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
