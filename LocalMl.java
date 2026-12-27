package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java on-device Machine Learning module (online L2-regularized linear model).
 * Compares walk-forward MAE against baseline & kNN and auto-selects the best predictor.
 * Also detects drain anomalies, finds best settings per period of day, and estimates
 * extra battery minutes saved with an honest confidence badge.
 */
class LocalMl {
 private static final int DIM = 10;
 // Features: bias, sin(h), cos(h), weekend, saver, screenOn, cellular, excessTemp, thermal, prevRate

 static class ModelState {
  final double[] weights = new double[DIM];
  double mae = -1;
  double knnMae = -1;
  double baseMae = -1;
  int tests = 0;
  String winner = "baseline"; // "ml", "knn", "baseline"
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

 static double dot(double[] w, double[] x) {
  double s = 0;
  for (int i = 0; i < DIM; i++) s += w[i] * x[i];
  return Model.clampRate(s);
 }

 static double[] train(List<Model.Point> rows) {
  double[] w = new double[DIM];
  if (rows == null || rows.isEmpty()) return w;
  w[0] = 3.5; // reasonable bias prior
  w[9] = 0.4; // mild dependence on previous rate
  double lr = 0.045;
  double reg = 0.008;
  int epochs = Math.min(18, Math.max(6, rows.size() / 4));
  for (int ep = 0; ep < epochs; ep++) {
   double step = lr / (1.0 + ep * 0.15);
   for (int i = 0; i < rows.size(); i++) {
    Model.Point p = rows.get(i);
    if (p == null || !p.isValidSample()) continue;
    double[] x = features(p);
    double pred = dot(w, x);
    double err = pred - p.rate;
    // Slight recency boost toward later indices
    double rec = 0.65 + 0.35 * ((i + 1.0) / rows.size());
    for (int j = 0; j < DIM; j++) {
     double decay = (j == 0) ? 0.0 : reg * w[j];
     w[j] -= step * rec * (err * x[j] + decay);
     if (!Double.isFinite(w[j])) w[j] = 0;
    }
   }
  }
  return w;
 }

 static ModelState evaluateAll(List<Model.Point> rows) {
  ModelState st = new ModelState();
  if (rows == null || rows.size() < Model.MIN_SAMPLES + 2) return st;

  int start = Math.max(Model.MIN_SAMPLES, rows.size() - 35);
  double mlErr = 0, knnErr = 0, baseErr = 0;
  int n = 0;
  for (int i = start; i < rows.size(); i++) {
   Model.Point target = rows.get(i);
   if (target == null || !target.isValidSample() || target.previous < 0) continue;
   List<Model.Point> hist = rows.subList(0, i);
   double[] w = train(hist);
   Model.Point blind=Model.beforeInterval(target);
   double mlPred = dot(w, features(blind));
   double knnPred = Model.estimate(hist, blind);
   if (knnPred < 0) continue;
   mlErr += Math.abs(mlPred - target.rate);
   knnErr += Math.abs(knnPred - target.rate);
   baseErr += Math.abs(target.previous - target.rate);
   n++;
  }
  System.arraycopy(train(rows), 0, st.weights, 0, DIM);
  if (n > 0) {
   st.mae = mlErr / n;
   st.knnMae = knnErr / n;
   st.baseMae = baseErr / n;
   st.tests = n;
   if (n >= 10 && st.mae <= st.knnMae && st.mae < st.baseMae) st.winner = "ml";
   else if (n >= 10 && st.knnMae < st.baseMae) st.winner = "knn";
   else st.winner = "baseline";
  }
  return st;
 }

 static double predictBest(List<Model.Point> rows, Model.Point query, ModelState state) {
  if (state != null && "ml".equals(state.winner)) return dot(state.weights, features(query));
  if (state != null && "knn".equals(state.winner)) {
   double k = Model.estimate(rows, query);
   if (k >= 0) return k;
  }
  if (query != null && query.previous >= 0) return query.previous;
  return Model.estimate(rows, query);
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
