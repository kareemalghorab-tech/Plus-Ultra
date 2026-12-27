package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java charging session model and real battery capacity estimator.
 */
class ChargeTracker {
 static class Session {
  final long startTs;
  final long endTs;
  final int startLevel;
  final int endLevel;
  final long startUah;
  final long endUah;
  final double peakTemp;
  final int avgMa;
  final int maxMa;
  final int plugType;
  final double estCapacityMah;

  Session(long startTs, long endTs, int startLevel, int endLevel,
          long startUah, long endUah, double peakTemp, int avgMa, int maxMa,
          int plugType, double estCapacityMah) {
   this.startTs = startTs;
   this.endTs = endTs;
   this.startLevel = startLevel;
   this.endLevel = endLevel;
   this.startUah = startUah;
   this.endUah = endUah;
   this.peakTemp = Double.isFinite(peakTemp) ? peakTemp : Double.NaN;
   this.avgMa = avgMa;
   this.maxMa = maxMa;
   this.plugType = plugType;
   this.estCapacityMah = estCapacityMah;
  }

  int deltaLevel() { return endLevel - startLevel; }
  long durationMin() { return Math.max(1, Math.round((endTs - startTs) / 60000.0)); }
 }

 /**
  * Estimates real full battery capacity (mAh) from a single charging session
  * when level rose by at least 20% and charge counter rose cleanly.
  */
 static double estimateCapacityMah(int startLevel, int endLevel, long startUah, long endUah) {
  int dPct = endLevel - startLevel;
  if (dPct < 20 || startUah <= 0 || endUah <= startUah) return -1;
  double addedMah = (endUah - startUah) / 1000.0;
  double fullMah = addedMah / (dPct / 100.0);
  // Sanity guard against noisy fuel gauges (1,500–12,000 mAh)
  if (!Double.isFinite(fullMah) || fullMah < 1500 || fullMah > 12000) return -1;
  return fullMah;
 }

 static class HealthSummary {
  final double medianCapacityMah;
  final int validSessions;
  final double avgPeakTemp;
  final int hotSessions; // peakTemp >= 39C
  final int fastSessions; // avgMa >= 2200 or maxMa >= 3000

  HealthSummary(double medianCapacityMah, int validSessions, double avgPeakTemp,
                int hotSessions, int fastSessions) {
   this.medianCapacityMah = medianCapacityMah;
   this.validSessions = validSessions;
   this.avgPeakTemp = avgPeakTemp;
   this.hotSessions = hotSessions;
   this.fastSessions = fastSessions;
  }
 }

 static HealthSummary summarize(List<Session> sessions) {
  if (sessions == null || sessions.isEmpty()) {
   return new HealthSummary(-1, 0, Double.NaN, 0, 0);
  }
  ArrayList<Double> caps = new ArrayList<>();
  double tempSum = 0;
  int tempCount = 0;
  int hot = 0;
  int fast = 0;
  for (Session s : sessions) {
   if (s == null) continue;
   if (s.estCapacityMah > 0) caps.add(s.estCapacityMah);
   if (Double.isFinite(s.peakTemp)) {
    tempSum += s.peakTemp;
    tempCount++;
    if (s.peakTemp >= 39.0) hot++;
   }
   if (s.avgMa >= 2200 || s.maxMa >= 3000) fast++;
  }
  double median = -1;
  if (!caps.isEmpty()) {
   Collections.sort(caps);
   int mid = caps.size() / 2;
   median = (caps.size() % 2 == 1) ? caps.get(mid) : (caps.get(mid - 1) + caps.get(mid)) / 2.0;
  }
  return new HealthSummary(median, caps.size(), tempCount > 0 ? tempSum / tempCount : Double.NaN, hot, fast);
 }
}
