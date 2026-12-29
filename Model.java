package eg.kareem.pulse;

import java.util.*;

class Model {
 static final int MIN_SAMPLES = 12;
 static final double MAX_RATE = 45.0;
 static final double MIN_TIME_RATE = 0.2;
 static final double MAX_FORECAST_HOURS = 120.0;

 static class Point {
  long timestamp;
  int hour;
  int weekend; // -1 unknown, 0 weekday, 1 weekend (Fri/Sat)
  int saver;   // 0 off, 1 on
  int screenOn; // -1 unknown, 0 off, 1 on
  double tempC; // Double.NaN if unknown
  double previous; // -1 if unknown
  double rate;
  int durationMin; // 0 if unknown
  int levelStart;  // -1 if unknown
  int levelEnd;    // -1 if unknown
  double estimated; // -1 if not recorded
  int netType;     // -1 unknown, 0 offline, 1 wifi, 2 cellular
  int thermal;     // -1 unknown, 0+ PowerManager.THERMAL_STATUS_*
  double screenOnFrac; // -1 unknown, 0..1 exact fraction from UsageEvents
  int voltageMv;       // -1 unknown
  long chargeUah;      // -1 unknown
  int wifiRssi;        // Integer.MIN_VALUE unknown
  int cellLevel;       // -1 unknown, 0..4
  int mixedFlag;       // 0 pure/legacy, 1 mixed interval
  double mahHr;        // -1 unknown

  Point(int hour, int saver, double previous, double rate) {
   this(0L, hour, -1, saver, -1, Double.NaN, previous, rate, 0, -1, -1, -1, -1, -1);
  }

  Point(long timestamp, int hour, int weekend, int saver, int screenOn,
        double tempC, double previous, double rate, int durationMin,
        int levelStart, int levelEnd, double estimated) {
   this(timestamp, hour, weekend, saver, screenOn, tempC, previous, rate, durationMin, levelStart, levelEnd, estimated, -1, -1);
  }

  Point(long timestamp, int hour, int weekend, int saver, int screenOn,
        double tempC, double previous, double rate, int durationMin,
        int levelStart, int levelEnd, double estimated, int netType, int thermal) {
   this(timestamp, hour, weekend, saver, screenOn, tempC, previous, rate, durationMin,
    levelStart, levelEnd, estimated, netType, thermal, -1, -1, -1, Integer.MIN_VALUE, -1, 0, -1);
  }

  Point(long timestamp, int hour, int weekend, int saver, int screenOn,
        double tempC, double previous, double rate, int durationMin,
        int levelStart, int levelEnd, double estimated, int netType, int thermal,
        double screenOnFrac, int voltageMv, long chargeUah, int wifiRssi, int cellLevel, int mixedFlag, double mahHr) {
   this.timestamp = timestamp;
   this.hour = ((hour % 24) + 24) % 24;
   this.weekend = weekend;
   this.saver = saver == 1 ? 1 : 0;
   this.screenOn = (screenOn == 0 || screenOn == 1) ? screenOn : -1;
   this.tempC = Double.isFinite(tempC) ? tempC : Double.NaN;
   this.previous = (Double.isFinite(previous) && previous >= 0) ? clampRate(previous) : -1;
   this.rate = clampRate(rate);
   this.durationMin = Math.max(0, durationMin);
   this.levelStart = levelStart;
   this.levelEnd = levelEnd;
   this.estimated = (Double.isFinite(estimated) && estimated >= 0) ? clampRate(estimated) : -1;
   this.netType = (netType >= 0 && netType <= 3) ? netType : -1;
   this.thermal = thermal >= 0 ? thermal : -1;
   this.screenOnFrac = (Double.isFinite(screenOnFrac) && screenOnFrac >= 0 && screenOnFrac <= 1.0) ? screenOnFrac : -1;
   this.voltageMv = voltageMv > 0 ? voltageMv : -1;
   this.chargeUah = chargeUah > 0 ? chargeUah : -1;
   this.wifiRssi = (wifiRssi > -120 && wifiRssi < 0) ? wifiRssi : Integer.MIN_VALUE;
   this.cellLevel = (cellLevel >= 0 && cellLevel <= 4) ? cellLevel : -1;
   this.mixedFlag = mixedFlag == 1 ? 1 : 0;
   this.mahHr = (Double.isFinite(mahHr) && mahHr > 0) ? mahHr : -1;
  }

  boolean isValidSample() {
   return Double.isFinite(rate) && rate >= 0 && rate <= MAX_RATE;
  }

  double distance(Point x) {
   double num = 0.0;
   double den = 0.0;

   // Hour of day (cyclical, always available)
   int dh = Math.abs(hour - x.hour);
   double hDiff = Math.min(dh, 24 - dh) / 6.0; // 0..2
   num += 1.5 * hDiff;
   den += 1.5;

   // Saver state (always available)
   num += 1.1 * Math.abs(saver - x.saver);
   den += 1.1;

   if (previous >= 0 && x.previous >= 0) {
    double pDiff = Math.min(25.0, Math.abs(previous - x.previous)) / 10.0; // 0..2.5
    num += 1.5 * pDiff;
    den += 1.5;
   }
   if ((weekend == 0 || weekend == 1) && (x.weekend == 0 || x.weekend == 1)) {
    num += 0.6 * Math.abs(weekend - x.weekend);
    den += 0.6;
   }
   if ((screenOn == 0 || screenOn == 1) && (x.screenOn == 0 || x.screenOn == 1)) {
    num += 0.8 * Math.abs(screenOn - x.screenOn);
    den += 0.8;
   }
   if (Double.isFinite(tempC) && Double.isFinite(x.tempC)) {
    double tDiff = Math.min(15.0, Math.abs(tempC - x.tempC)) / 8.0; // 0..1.875
    num += 0.9 * tDiff;
    den += 0.9;
   }
   if (netType >= 0 && netType < 3 && x.netType >= 0 && x.netType < 3) {
    num += 0.6 * (netType != x.netType ? 1.0 : 0.0);
    den += 0.6;
   }
   return den > 0.0 ? (num / den) * 2.0 : 0.0;
  }
 }

 static class Forecast {
  final double rate;
  final double spread;
  final double avgDistance;
  final int neighborsUsed;
  final double minutesTo20;
  final double minutesTo0;
  final String confidence; // "high", "medium", "low", "none"

  Forecast(double rate, double spread, double avgDistance, int neighborsUsed,
           double minutesTo20, double minutesTo0, String confidence) {
   this.rate = rate;
   this.spread = spread;
   this.avgDistance = avgDistance;
   this.neighborsUsed = neighborsUsed;
   this.minutesTo20 = minutesTo20;
   this.minutesTo0 = minutesTo0;
   this.confidence = confidence;
  }

  static Forecast unavailable() {
   return new Forecast(-1, -1, -1, 0, -1, -1, "none");
  }
 }

 static class HourlyStats {
  final double[] avgRates = new double[24];
  final int[] counts = new int[24];
  HourlyStats() {
   Arrays.fill(avgRates, -1);
  }
 }

 static double clampRate(double r) {
  if (!Double.isFinite(r) || r < 0) return 0;
  return Math.min(MAX_RATE, r);
 }

 static int isWeekendDay(int calendarDayOfWeek) {
  // Friday & Saturday weekend default (Egypt / MENA)
  return (calendarDayOfWeek == Calendar.FRIDAY || calendarDayOfWeek == Calendar.SATURDAY) ? 1 : 0;
 }

 static double recencyWeight(long sampleTs, long queryTs) {
  if (sampleTs <= 0 || queryTs <= 0 || sampleTs >= queryTs) return 1.0;
  double ageDays = (queryTs - sampleTs) / 86400000.0;
  double w = Math.exp(-ageDays / 21.0);
  return Math.max(0.35, w);
 }

 static double estimateMinutes(int currentLevel, int targetLevel, double hourlyRate) {
  if (currentLevel <= targetLevel || !Double.isFinite(hourlyRate) || hourlyRate < MIN_TIME_RATE) {
   return -1;
  }
  double hours = (currentLevel - targetLevel) / hourlyRate;
  if (hours > MAX_FORECAST_HOURS) return MAX_FORECAST_HOURS * 60.0;
  return hours * 60.0;
 }

 static double[] evaluate(List<Point> h){
  double knn=0,base=0;int n=0;
  for(int i=Math.max(12,h.size()-40);i<h.size();i++){
   Point p=h.get(i);if(p.previous<0)continue;
   knn+=Math.abs(estimate(h.subList(0,i),beforeInterval(p))-p.rate);
   base+=Math.abs(p.previous-p.rate);n++;
  }
  return n==0?new double[]{0,0,0}:new double[]{knn/n,base/n,n};
 }
 /** kNN is used only after it beats the simple baseline on 10+ tests. */
 static boolean useKnn(double[] e){return e[2]>=10&&e[0]<e[1];}
 static double estimate(List<Point> history, Point query) {
  return forecast(history, query, -1).rate;
 }

 static Forecast forecast(List<Point> history, Point query, int currentLevel) {
  if (history == null || history.size() < MIN_SAMPLES || query == null) {
   return Forecast.unavailable();
  }
  ArrayList<Point> rows = new ArrayList<>(history.size());
  for (Point p : history) {
   if (p != null && p.isValidSample()) rows.add(p);
  }
  if (rows.size() < MIN_SAMPLES) return Forecast.unavailable();

  Collections.reverse(rows);
  rows.sort((a, b) -> Double.compare(a.distance(query), b.distance(query)));

  int k = rows.size() >= 60 ? 7 : 5;
  double sum = 0;
  double total = 0;
  double distSum = 0;
  double[] vals = new double[k];
  double[] weights = new double[k];

  for (int i = 0; i < k; i++) {
   Point p = rows.get(i);
   double dist = p.distance(query);
   double w = (1.0 / (1.0 + dist)) * recencyWeight(p.timestamp, query.timestamp);
   vals[i] = p.rate;
   weights[i] = w;
   sum += w * p.rate;
   total += w;
   distSum += dist;
  }
  if (total <= 0) return Forecast.unavailable();

  double mean = sum / total;
  double varSum = 0;
  for (int i = 0; i < k; i++) {
   double diff = vals[i] - mean;
   varSum += weights[i] * diff * diff;
  }
  double spread = Math.sqrt(varSum / total);
  double avgDist = distSum / k;

  String confidence;
  if (rows.size() >= 48 && avgDist <= 0.7 && spread <= 1.8) confidence = "high";
  else if (rows.size() >= 24 && avgDist <= 1.25 && spread <= 3.5) confidence = "medium";
  else confidence = "low";

  double to20 = currentLevel >= 0 ? estimateMinutes(currentLevel, 20, mean) : -1;
  double to0 = currentLevel >= 0 ? estimateMinutes(currentLevel, 0, mean) : -1;

  return new Forecast(mean, spread, avgDist, k, to20, to0, confidence);
 }

 /**
  * Expanding-window walk-forward MAE on the most recent up to 40 samples (j < i only).
  */
 static Point beforeInterval(Point p){
  return new Point(p.timestamp,p.hour,p.weekend,p.saver,-1,p.tempC,p.previous,0,0,-1,-1,-1,-1,-1);
 }
 static double backtestMae(List<Point> history) {
  if (history == null || history.size() < MIN_SAMPLES + 1) return -1;
  int n = history.size();
  int start = Math.max(0, n - 40);
  double errSum = 0;
  int count = 0;
  ArrayList<Point> subset = new ArrayList<>(n - 1);
  for (int i = start; i < n; i++) {
   Point target = history.get(i);
   if (target == null || !target.isValidSample()) continue;
   subset.clear();
   for (int j = 0; j < i; j++) {
    if (j != i) subset.add(history.get(j));
   }
   double pred = estimate(subset, beforeInterval(target));
   if (pred >= 0) {
    errSum += Math.abs(pred - target.rate);
    count++;
   }
  }
  return count == 0 ? -1 : errSum / count;
 }

 /**
  * Real out-of-sample MAE for rows that recorded a forecast at sample time.
  */
 static double recordedMae(List<Point> history) {
  if (history == null) return -1;
  double errSum = 0;
  int count = 0;
  for (Point p : history) {
   if (p != null && p.estimated >= 0 && p.isValidSample()) {
    errSum += Math.abs(p.estimated - p.rate);
    count++;
   }
  }
  return count < 3 ? -1 : errSum / count;
 }

 static HourlyStats hourlyProfile(List<Point> history) {
  HourlyStats stats = new HourlyStats();
  if (history == null) return stats;
  double[] sums = new double[24];
  for (Point p : history) {
   if (p == null || !p.isValidSample()) continue;
   int h = ((p.hour % 24) + 24) % 24;
   sums[h] += p.rate;
   stats.counts[h]++;
  }
  for (int h = 0; h < 24; h++) {
   if (stats.counts[h] > 0) {
    stats.avgRates[h] = sums[h] / stats.counts[h];
   }
  }
  return stats;
 }

 static double averageRate(List<Point> history, int lastN) {
  if (history == null || history.isEmpty()) return -1;
  int start = lastN > 0 ? Math.max(0, history.size() - lastN) : 0;
  double sum = 0;
  int count = 0;
  for (int i = start; i < history.size(); i++) {
   Point p = history.get(i);
   if (p != null && p.isValidSample()) {
    sum += p.rate;
    count++;
   }
  }
  return count == 0 ? -1 : sum / count;
 }
}
