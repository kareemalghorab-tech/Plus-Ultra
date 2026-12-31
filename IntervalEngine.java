package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java interval-based battery measurement engine.
 * Fixes snapshot-end screen-state bias by integrating actual screen-on/off durations,
 * flagging mixed intervals, rejecting reboots/clock jumps/charging bursts/counter resets,
 * and computing honest confidence levels and breakdown metrics.
 */
class IntervalEngine {
 static final int CLASS_UNKNOWN = -1;
 static final int CLASS_SCREEN_OFF = 0;
 static final int CLASS_SCREEN_ON = 1;
 static final int CLASS_MIXED = 2;

 static final int NET_UNKNOWN = -1;
 static final int NET_OFFLINE = 0;
 static final int NET_WIFI = 1;
 static final int NET_CELLULAR = 2;
 static final int NET_MIXED = 3;

 static final long MIN_INTERVAL_MS = 15 * 60000L; // 15 min minimum for usable rate
 static final long MAX_INTERVAL_MS = 6 * 3600000L; // 6 hr max gap

 static class ScreenEvent {
  final long ts;
  final boolean interactive;

  ScreenEvent(long ts, boolean interactive) {
   this.ts = ts;
   this.interactive = interactive;
  }
 }

 static class IntervalResult {
  final boolean valid;
  final String invalidReason;
  final long startTs;
  final long endTs;
  final long durationMs;
  final long screenOnMs;
  final long screenOffMs;
  final double screenOnFraction; // -1 if unknown, 0..1 otherwise
  final int screenClass;         // CLASS_*
  final int networkClass;        // NET_*
  final double pctPerHr;
  final double mahPerHr;         // -1 if charge counter unavailable/unreliable
  final String confidence;       // "high", "medium", "low", "insufficient"

  IntervalResult(boolean valid, String invalidReason, long startTs, long endTs,
                 long durationMs, long screenOnMs, long screenOffMs, double screenOnFraction,
                 int screenClass, int networkClass, double pctPerHr, double mahPerHr, String confidence) {
   this.valid = valid;
   this.invalidReason = invalidReason;
   this.startTs = startTs;
   this.endTs = endTs;
   this.durationMs = durationMs;
   this.screenOnMs = screenOnMs;
   this.screenOffMs = screenOffMs;
   this.screenOnFraction = screenOnFraction;
   this.screenClass = screenClass;
   this.networkClass = networkClass;
   this.pctPerHr = pctPerHr;
   this.mahPerHr = mahPerHr;
   this.confidence = confidence;
  }
 }

 /**
  * Computes exact screen-on and screen-off duration inside [startTs, endTs]
  * given ordered transition events and the screen state at startTs.
  */
 static long[] integrateScreenTime(long startTs, long endTs, boolean initialInteractive, List<ScreenEvent> events) {
  if (endTs <= startTs) return new long[]{0, 0};
  long onMs = 0, offMs = 0;
  long cursor = startTs;
  boolean state = initialInteractive;
  if (events != null && !events.isEmpty()) {
   ArrayList<ScreenEvent> sorted = new ArrayList<>(events);
   sorted.sort(Comparator.comparingLong(e -> e.ts));
   for (ScreenEvent ev : sorted) {
    if (ev.ts <= startTs) {
     state = ev.interactive;
     continue;
    }
    if (ev.ts >= endTs) break;
    long seg = ev.ts - cursor;
    if (state) onMs += seg; else offMs += seg;
    cursor = ev.ts;
    state = ev.interactive;
   }
  }
  long tail = endTs - cursor;
  if (state) onMs += tail; else offMs += tail;
  return new long[]{onMs, offMs};
 }

 static int classifyScreenFraction(double frac) {
  if (!Double.isFinite(frac) || frac < 0) return CLASS_UNKNOWN;
  if (frac >= 0.80) return CLASS_SCREEN_ON;
  if (frac <= 0.20) return CLASS_SCREEN_OFF;
  return CLASS_MIXED;
 }

 static int classifyNetwork(int startNet, int endNet) {
  if (startNet < 0 && endNet < 0) return NET_UNKNOWN;
  if (startNet < 0) return endNet;
  if (endNet < 0) return startNet;
  if (startNet == endNet) return startNet;
  return NET_MIXED;
 }

 /**
  * Separates measured Wi-Fi vs mobile, returning 4G/5G ONLY when explicitly observed,
  * and mixed/unknown otherwise. Never fabricates cellular generation.
  */
 static String classifyRadioLabel(int netType, String observedCellGen, boolean mixedTransport) {
  if (mixedTransport || netType == NET_MIXED) return "mixed";
  if (netType == NET_WIFI) return "wifi";
  if (netType == NET_OFFLINE) return "offline";
  if (netType == NET_CELLULAR) {
   if ("5G".equals(observedCellGen)) return "cell_5g";
   if ("4G".equals(observedCellGen)) return "cell_4g";
   if ("3G".equals(observedCellGen)) return "cell_3g";
   if ("2G".equals(observedCellGen)) return "cell_2g";
   return "cell";
  }
  return "unknown";
 }

 /**
  * Evaluates a discharging interval strictly rejecting charging bursts, reboots,
  * backward clock changes, counter resets, and impossible spikes.
  */
 static IntervalResult evaluateInterval(long startTs, long endTs,
                                        long startElapsedMs, long endElapsedMs,
                                        int startLevel, int endLevel,
                                        long startCounterUah, long endCounterUah,
                                        boolean wasCharging, boolean isCharging,
                                        boolean startScreenOn, boolean endScreenOn,
                                        List<ScreenEvent> screenEvents,
                                        boolean hasScreenEvents,
                                        int startNet, int endNet) {
  long wallDt = endTs - startTs;
  if (wasCharging || isCharging) return invalid("charging", startTs, endTs);
  if (startTs <= 0 || endTs <= 0 || wallDt < MIN_INTERVAL_MS) return invalid("too_short", startTs, endTs);
  if (wallDt > MAX_INTERVAL_MS) return invalid("gap_too_large", startTs, endTs);
  if (startElapsedMs > 0 && endElapsedMs > 0) {
   if (endElapsedMs < startElapsedMs) return invalid("reboot_detected", startTs, endTs);
   long elDt = endElapsedMs - startElapsedMs;
   if (Math.abs(wallDt - elDt) > 10 * 60000L) return invalid("clock_jump", startTs, endTs);
  }
  if (startLevel < 0 || endLevel < 0) return invalid("level_missing", startTs, endTs);
  if (startLevel > 100 || endLevel > 100) return invalid("level_out_of_range", startTs, endTs);
  if (endLevel > startLevel) return invalid("level_rose", startTs, endTs);

  // Detect hidden charging burst via charge counter increase (> 15 mAh)
  boolean counterValid = startCounterUah > 0 && endCounterUah > 0;
  if (counterValid && endCounterUah > startCounterUah + 15000L) {
   return invalid("counter_rose_charge", startTs, endTs);
  }
  // Detect fuel gauge reset (counter dropped > 90% when level barely moved)
  if (counterValid && endCounterUah < startCounterUah * 0.15 && (startLevel - endLevel) < 50) {
   return invalid("counter_reset", startTs, endTs);
  }

  double hrs = wallDt / 3600000.0;
  double pctPerHr = (startLevel - endLevel) / hrs;
  if (!Double.isFinite(pctPerHr) || pctPerHr < 0 || pctPerHr > Model.MAX_RATE) {
   return invalid("rate_outlier", startTs, endTs);
  }
  double mahPerHr = -1;
  if (counterValid && startCounterUah >= endCounterUah) {
   double dMah = (startCounterUah - endCounterUah) / 1000.0;
   double cand = dMah / hrs;
   if (cand >= 0 && cand <= 10000) mahPerHr = cand;
  }

  long onMs = 0, offMs = 0;
  double frac = -1;
  int screenClass = CLASS_UNKNOWN;
  if (hasScreenEvents) {
   long[] split = integrateScreenTime(startTs, endTs, startScreenOn, screenEvents);
   onMs = split[0];
   offMs = split[1];
   frac = onMs / (double) wallDt;
   screenClass = classifyScreenFraction(frac);
  } else if (startScreenOn == endScreenOn) {
   // Both ends agree, still mark moderate uncertainty without transition events
   frac = startScreenOn ? 1.0 : 0.0;
   screenClass = startScreenOn ? CLASS_SCREEN_ON : CLASS_SCREEN_OFF;
  } else {
   // Endpoints disagree and no transition log -> honestly mark MIXED
   frac = 0.5;
   screenClass = CLASS_MIXED;
  }

  int netClass = classifyNetwork(startNet, endNet);
  String conf;
  if (wallDt >= 50 * 60000L && hasScreenEvents && counterValid) conf = "high";
  else if (wallDt >= 25 * 60000L && (hasScreenEvents || counterValid)) conf = "medium";
  else conf = "low";

  return new IntervalResult(true, "", startTs, endTs, wallDt, onMs, offMs, frac, screenClass, netClass, pctPerHr, mahPerHr, conf);
 }

 private static IntervalResult invalid(String reason, long startTs, long endTs) {
  return new IntervalResult(false, reason, startTs, endTs, Math.max(0, endTs - startTs), 0, 0, -1, CLASS_UNKNOWN, NET_UNKNOWN, -1, -1, "insufficient");
 }

 static class Summary {
  final int totalSamples;
  final int totalMin;
  final double allRate;
  final double screenOnRate;
  final int screenOnMin;
  final double screenOffRate;
  final int screenOffMin;
  final double mixedRate;
  final int mixedMin;
  final double wifiRate;
  final int wifiMin;
  final double cellRate;
  final int cellMin;
  final double overnightRate;
  final int overnightSamples;
  final double avgMahHr;
  final double stepUncertaintyPctHr; // +/- uncertainty from 1% rounding
  final String confidence; // "high", "medium", "low", "insufficient"
  final int screenOnSamples;  // -1 if legacy caller did not supply real count
  final int screenOffSamples; // -1 if legacy caller did not supply real count
  final int networkSamples;   // -1 if legacy caller did not supply real count

  Summary(int totalSamples, int totalMin, double allRate,
          double screenOnRate, int screenOnMin,
          double screenOffRate, int screenOffMin,
          double mixedRate, int mixedMin,
          double wifiRate, int wifiMin,
          double cellRate, int cellMin,
          double overnightRate, int overnightSamples,
          double avgMahHr, double stepUncertaintyPctHr, String confidence) {
   this(totalSamples, totalMin, allRate, screenOnRate, screenOnMin, screenOffRate, screenOffMin,
    mixedRate, mixedMin, wifiRate, wifiMin, cellRate, cellMin, overnightRate, overnightSamples,
    avgMahHr, stepUncertaintyPctHr, confidence, -1, -1, -1);
  }

  Summary(int totalSamples, int totalMin, double allRate,
          double screenOnRate, int screenOnMin,
          double screenOffRate, int screenOffMin,
          double mixedRate, int mixedMin,
          double wifiRate, int wifiMin,
          double cellRate, int cellMin,
          double overnightRate, int overnightSamples,
          double avgMahHr, double stepUncertaintyPctHr, String confidence,
          int screenOnSamples, int screenOffSamples, int networkSamples) {
   this.totalSamples = totalSamples;
   this.totalMin = totalMin;
   this.allRate = allRate;
   this.screenOnRate = screenOnRate;
   this.screenOnMin = screenOnMin;
   this.screenOffRate = screenOffRate;
   this.screenOffMin = screenOffMin;
   this.mixedRate = mixedRate;
   this.mixedMin = mixedMin;
   this.wifiRate = wifiRate;
   this.wifiMin = wifiMin;
   this.cellRate = cellRate;
   this.cellMin = cellMin;
   this.overnightRate = overnightRate;
   this.overnightSamples = overnightSamples;
   this.avgMahHr = avgMahHr;
   this.stepUncertaintyPctHr = stepUncertaintyPctHr;
   this.confidence = confidence;
   this.screenOnSamples = screenOnSamples;
   this.screenOffSamples = screenOffSamples;
   this.networkSamples = networkSamples;
  }
 }

 static boolean isSnapshotStale(long snapshotTs, long nowMs, long maxAgeMs) {
  return snapshotTs <= 0L || nowMs < snapshotTs || (nowMs - snapshotTs) > Math.max(0L, maxAgeMs);
 }

 static Summary summarize(List<Model.Point> rows, long sinceTs) {
  double allW = 0, onW = 0, offW = 0, mixW = 0, wifiW = 0, cellW = 0, nightW = 0, mahSum = 0;
  int allM = 0, onM = 0, offM = 0, mixM = 0, wifiM = 0, cellM = 0, nightM = 0;
  int cnt = 0, nightCnt = 0, mahCnt = 0;
  int onCnt = 0, offCnt = 0, netCnt = 0;
  HashSet<String> seen = new HashSet<>();
  if (rows != null) {
   for (Model.Point p : rows) {
    if (p == null || !p.isValidSample()) continue;
    if (sinceTs > 0 && p.timestamp < sinceTs) continue;
    if (p.timestamp > 0) {
     String dk = p.timestamp + ":" + p.levelStart + ":" + p.levelEnd + ":" + Math.round(p.rate * 100.0);
     if (!seen.add(dk)) continue;
    }
    int m = Math.max(1, p.durationMin > 0 ? p.durationMin : 30);
    if(sinceTs>0){m=(int)Math.min(m,(p.timestamp-sinceTs)/60000L);if(m<=0)continue;}
    cnt++;
    allW += p.rate * m; allM += m;
    // Use screenOnFrac when recorded; fall back to legacy screenOn if clear
    if (p.mixedFlag == 1 || (p.screenOnFrac >= 0 && p.screenOnFrac > 0.20 && p.screenOnFrac < 0.80)) {
     mixW += p.rate * m; mixM += m;
    } else if (p.screenOnFrac >= 0.80 || (p.screenOnFrac < 0 && p.screenOn == 1)) {
     onW += p.rate * m; onM += m; onCnt++;
    } else if (p.screenOnFrac >= 0 && p.screenOnFrac <= 0.20 || (p.screenOnFrac < 0 && p.screenOn == 0)) {
     offW += p.rate * m; offM += m; offCnt++;
    }
    if (p.netType == 1) { wifiW += p.rate * m; wifiM += m; netCnt++; }
    else if (p.netType == 2) { cellW += p.rate * m; cellM += m; netCnt++; }
    boolean overnightScreenOff = p.screenOnFrac >= 0 ? p.screenOnFrac <= 0.15 : p.screenOn == 0;
    if (p.hour >= 0 && p.hour <= 6 && overnightScreenOff) {
     nightW += p.rate * m; nightM += m; nightCnt++;
    }
    if (p.mahHr > 0) { mahSum += p.mahHr*m; mahCnt+=m; }
   }
  }
  double avgAll = allM > 0 ? allW / allM : -1;
  double unc = allM > 0 ? (60.0 / allM) : -1; // 1% fuel-gauge resolution spread over total minutes
  String conf;
  if (cnt >= 16 && allM >= 480) conf = "high";
  else if (cnt >= 8 && allM >= 240) conf = "medium";
  else if (cnt >= 4 && allM >= 90) conf = "low";
  else conf = "insufficient";

  return new Summary(
   cnt, allM, avgAll,
   onM > 0 ? onW / onM : -1, onM,
   offM > 0 ? offW / offM : -1, offM,
   mixM > 0 ? mixW / mixM : -1, mixM,
   wifiM > 0 ? wifiW / wifiM : -1, wifiM,
   cellM > 0 ? cellW / cellM : -1, cellM,
   nightM > 0 ? nightW / nightM : -1, nightCnt,
   mahCnt > 0 ? mahSum / mahCnt : -1,
   unc, conf,
   onCnt, offCnt, netCnt
  );
 }

 static String confidenceLabelAr(String c) {
  if ("high".equals(c)) return Lang.pick("High confidence","ثقة عالية");
  if ("medium".equals(c)) return Lang.pick("Medium confidence","ثقة متوسطة");
  if ("low".equals(c)) return Lang.pick("Low confidence (exploratory)","ثقة منخفضة (استكشافية)");
  return Lang.pick("Insufficient data","بيانات غير كافية");
 }
}
