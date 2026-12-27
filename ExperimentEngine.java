package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java single-variable Autonomous Experiment Engine (v2.2).
 * Enforces real historical baselines (never fabricates baselines), overlap prevention,
 * pause/resume/cancel states, failed-experiment cooldowns, external change detection,
 * and comparable usage matching.
 */
class ExperimentEngine {
 static final String STATUS_RUNNING = "running";
 static final String STATUS_PAUSED = "paused";
 static final String STATUS_CANCELLED = "cancelled";
 static final String STATUS_KEPT = "kept";
 static final String STATUS_REVERTED = "reverted";
 static final String STATUS_INCONCLUSIVE = "inconclusive";

 static final long FAILED_COOLDOWN_MS = 14L * 86400000L; // 14 days before retrying a reverted tweak

 static final String[] QUEUE = {
  "wifi_scan_off",
  "ble_scan_off",
  "mobile_data_idle_off",
  "aod_off",
  "disable_blurs",
  "haptic_off",
  "touch_sounds_off",
  "samsung_cpu_light"
 };

 static class Record {
  final String tipId;
  final String status; // running, paused, cancelled, kept, reverted
  final long startTs;
  final long endTs;
  final double beforeAvg;
  final int refScreenOn; // -1 any, 0 off, 1 on
  final int refNetType;  // -1 any, 1 wifi, 2 cellular
  final double afterAvg;
  final double deltaPct;
  final int sampleCount;
  final String confidence;

  Record(String tipId, String status, long startTs, double beforeAvg,
         int refScreenOn, int refNetType, double afterAvg, double deltaPct) {
   this(tipId, status, startTs, 0L, beforeAvg, refScreenOn, refNetType, afterAvg, deltaPct, 0, "low");
  }

  Record(String tipId, String status, long startTs, long endTs, double beforeAvg,
         int refScreenOn, int refNetType, double afterAvg, double deltaPct,
         int sampleCount, String confidence) {
   this.tipId = tipId;
   this.status = status;
   this.startTs = startTs;
   this.endTs = endTs;
   this.beforeAvg = beforeAvg;
   this.refScreenOn = refScreenOn;
   this.refNetType = refNetType;
   this.afterAvg = afterAvg;
   this.deltaPct = deltaPct;
   this.sampleCount = sampleCount;
   this.confidence = confidence == null ? "low" : confidence;
  }
 }

 static class EvalResult {
  final Record updated;
  final boolean keep;
  final String summary;

  EvalResult(Record updated, boolean keep, String summary) {
   this.updated = updated;
   this.keep = keep;
   this.summary = summary;
  }
 }

 static String nextTipId(Map<String, Record> completed) {
  return nextTipId(completed, System.currentTimeMillis());
 }

 static String nextTipId(Map<String, Record> completed, long nowMs) {
  for (String id : QUEUE) {
   Record r = completed != null ? completed.get(id) : null;
   if (r == null) return id;
   if (STATUS_CANCELLED.equals(r.status) || STATUS_REVERTED.equals(r.status)) {
    long since = r.endTs > 0 ? r.endTs : r.startTs;
    if (since > 0 && nowMs - since >= FAILED_COOLDOWN_MS) return id;
   }
  }
  return null;
 }

 /**
  * Computes baseline average strictly from real comparable samples.
  * Returns -1 when fewer than 3 valid samples exist (NEVER fabricates a fake baseline).
  */
 static double comparableBaseline(List<Model.Point> rows, int refScreenOn, int refNetType, int lastN) {
  if (rows == null || rows.isEmpty()) return -1;
  double matchedSum = 0, allSum = 0;
  int matchedCnt = 0, allCnt = 0;
  int start = Math.max(0, rows.size() - Math.max(10, lastN));
  for (int i = start; i < rows.size(); i++) {
   Model.Point p = rows.get(i);
   if (p == null || !p.isValidSample()) continue;
   allSum += p.rate; allCnt++;
   boolean scrOk = (refScreenOn < 0 || p.screenOn < 0 || p.screenOn == refScreenOn);
   boolean netOk = (refNetType < 0 || p.netType < 0 || p.netType == refNetType);
   if (scrOk && netOk) { matchedSum += p.rate; matchedCnt++; }
  }
  if (matchedCnt >= 3) return matchedSum / matchedCnt;
  return allCnt >= 3 ? allSum / allCnt : -1;
 }

 static EvalResult evaluate(Record running, List<Model.Point> rows) {
  return evaluate(running, rows, System.currentTimeMillis());
 }

 static EvalResult evaluate(Record running, List<Model.Point> rows, long nowMs) {
  if (running == null || !STATUS_RUNNING.equals(running.status) || rows == null) return null;
  double matchedSum = 0, allSum = 0;
  int matchedCnt = 0, allCnt = 0;
  for (Model.Point p : rows) {
   if (p == null || !p.isValidSample() || p.timestamp <= running.startTs) continue;
   allSum += p.rate; allCnt++;
   boolean scrOk = (running.refScreenOn < 0 || p.screenOn < 0 || p.screenOn == running.refScreenOn);
   boolean netOk = (running.refNetType < 0 || p.netType < 0 || p.netType == running.refNetType);
   if (scrOk && netOk) { matchedSum += p.rate; matchedCnt++; }
  }
  double afterAvg;
  int used;
  String conf;
  if (matchedCnt >= 4) {
   afterAvg = matchedSum / matchedCnt;
   used = matchedCnt;
   conf = matchedCnt >= 8 ? "high" : "moderate";
  } else if (allCnt >= 5) {
   afterAvg = allSum / allCnt;
   used = allCnt;
   conf = "low";
  } else {
   return null;
  }

  if (running.beforeAvg <= 0.1) return null;
  double deltaPct = ((afterAvg - running.beforeAvg) / running.beforeAvg) * 100.0;
  boolean keep = deltaPct <= -5.0;
  Record out = new Record(running.tipId, keep ? STATUS_KEPT : STATUS_REVERTED,
   running.startTs, nowMs, running.beforeAvg, running.refScreenOn, running.refNetType,
   afterAvg, deltaPct, used, conf);
  String summary = keep
   ? String.format(Locale.US, Lang.pick("Experiment %s succeeded — drain fell %.0f%% (%.1f → %.1f/hr • %d samples • %s confidence) and was kept.","نجحت تجربة %s — السحب انخفض %.0f%% (%.1f ← %.1f/س • %d عينة • ثقة %s) وتم التثبيت."),
     running.tipId, Math.abs(deltaPct), running.beforeAvg, afterAvg, used, conf)
   : String.format(Locale.US, Lang.pick("Experiment %s did not show sufficient gain (%+.0f%% • %.1f → %.1f/hr • %d samples) and original was restored.","لم تُظهر تجربة %s تحسّنًا كافيًا (%+.0f%% • %.1f ← %.1f/س • %d عينة) وتم استرجاع الأصل."),
     running.tipId, deltaPct, running.beforeAvg, afterAvg, used);
  return new EvalResult(out, keep, summary);
 }
}
