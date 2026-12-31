package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java Wakelock and Wakeup Alarm Intelligence Engine (Phase 2.3).
 * Ranks top 20 partial/kernel wakelocks and alarm sources, normalizes per hour,
 * and distinguishes legitimate foreground/media/call activity from suspicious wakeups.
 */
class WakelockEngine {
 static class RankedEntry {
  final String name;
  final String owner;
  final String ownerUid;
  final boolean ownerShared;
  final boolean ownerSystem;
  final boolean kernel;
  final long totalMs;       // window-bounded duration when window is known
  final long rawTotalMs;    // original reported duration before capping
  final int count;
  final double minPerHr;    // bounded to <= 60.0 when window is known
  final double countPerHr;
  final double avgSec;
  final boolean likelyLegitimate;
  final boolean overlapPossible;
  final boolean cappedToWindow;
  final String tag;

  RankedEntry(String name, String owner, boolean kernel, long totalMs, int count,
              double minPerHr, double countPerHr, double avgSec, boolean likelyLegitimate, String tag) {
   this(name, owner, "", false, false, kernel, totalMs, totalMs, count, minPerHr, countPerHr,
    avgSec, likelyLegitimate, false, false, tag);
  }

  RankedEntry(String name, String owner, String ownerUid, boolean ownerShared, boolean ownerSystem,
              boolean kernel, long totalMs, long rawTotalMs, int count,
              double minPerHr, double countPerHr, double avgSec, boolean likelyLegitimate,
              boolean overlapPossible, boolean cappedToWindow, String tag) {
   this.name = name;
   this.owner = owner;
   this.ownerUid = ownerUid == null ? "" : ownerUid;
   this.ownerShared = ownerShared;
   this.ownerSystem = ownerSystem;
   this.kernel = kernel;
   this.totalMs = totalMs;
   this.rawTotalMs = rawTotalMs;
   this.count = count;
   this.minPerHr = minPerHr;
   this.countPerHr = countPerHr;
   this.avgSec = avgSec;
   this.likelyLegitimate = likelyLegitimate;
   this.overlapPossible = overlapPossible;
   this.cappedToWindow = cappedToWindow;
   this.tag = tag;
  }
 }

 static class Report {
  final List<RankedEntry> topPartial = new ArrayList<>();
  final List<RankedEntry> topKernel = new ArrayList<>();
  final List<RankedEntry> topAlarms = new ArrayList<>();
  final int totalWakeups;
  final boolean windowKnown;
  final long windowMs;
  final long partialRawSumMs;
  final long partialCappedSumMs;
  final boolean partialOverlapPossible;
  final String nonAdditiveNote;

  Report(int totalWakeups) {
   this(totalWakeups, false, 0L, 0L, 0L, false, "");
  }

  Report(int totalWakeups, boolean windowKnown, long windowMs, long partialRawSumMs,
         long partialCappedSumMs, boolean partialOverlapPossible, String nonAdditiveNote) {
   this.totalWakeups = totalWakeups;
   this.windowKnown = windowKnown;
   this.windowMs = windowMs;
   this.partialRawSumMs = partialRawSumMs;
   this.partialCappedSumMs = partialCappedSumMs;
   this.partialOverlapPossible = partialOverlapPossible;
   this.nonAdditiveNote = nonAdditiveNote == null ? "" : nonAdditiveNote;
  }
 }

 private static final String[] LEGIT_HINTS = {
  "audio", "media", "exo", "music", "spotify", "telecom", "call", "rilj", "ims",
  "navigation", "maps", "alarmclock", "deskclock", "clock.alarm", "next_alarm", "download"
 };

 static boolean isLikelyLegitimate(String name) {
  if (name == null) return false;
  String s = name.toLowerCase(Locale.ROOT);
  for (String h : LEGIT_HINTS) if (s.contains(h)) return true;
  return false;
 }

 static UidResolver.UidInfo resolveOwnerInfo(BatteryStatsParser.Report bs, String uid) {
  return BatteryStatsParser.resolveOwnerInfo(bs, uid);
 }

 static String resolveOwner(BatteryStatsParser.Report bs, String uid) {
  return BatteryStatsParser.resolveWakelockOwner(bs, uid);
 }

 static Report analyze(BatteryStatsParser.Report bs) {
  if (bs == null || !bs.hasData()) return new Report(0);
  long windowMs = bs.timeOnBatteryMs > 60000
   ? (long) bs.timeOnBatteryMs
   : (bs.realtimeMs > 60000 ? (long) bs.realtimeMs : 0L);
  boolean hasWindow = bs.timeOnBatteryMs > 60000;
  double hrs = hasWindow ? (bs.timeOnBatteryMs / 3600000.0) : -1.0;
  int totalAlarms = 0;
  for (Integer v : bs.uidAlarms.values()) if (v != null && v > 0) totalAlarms += v;

  Map<String, Integer> uidEntryCounts = new HashMap<>();
  long rawSum = 0L;
  for (BatteryStatsParser.WakelockEntry w : bs.partialLocks) {
   long d = Math.max(0L, w.durationMs);
   rawSum += d;
   if (w.owner != null && !w.owner.isEmpty()) {
    uidEntryCounts.put(w.owner, uidEntryCounts.getOrDefault(w.owner, 0) + 1);
   }
  }
  boolean overlapAny = bs.partialLocks.size() > 1 || (windowMs > 0L && rawSum > windowMs);
  long cappedSum = (windowMs > 0L && rawSum > windowMs) ? windowMs : rawSum;
  String note = overlapAny
   ? Lang.pick(
      "Concurrent wakelocks may overlap — durations are non-additive and bounded to the measurement window.",
      "قد تتداخل الأقفال المتزامنة — المدد غير قابلة للجمع ومُقيّدة بنافذة القياس.")
   : "";

  Report out = new Report(totalAlarms, windowMs > 0L, windowMs, rawSum, cappedSum, overlapAny, note);

  for (int i = 0; i < Math.min(20, bs.partialLocks.size()); i++) {
   BatteryStatsParser.WakelockEntry w = bs.partialLocks.get(i);
   boolean multiForUid = w.owner != null && uidEntryCounts.getOrDefault(w.owner, 0) > 1;
   out.topPartial.add(rank(w, bs, hrs, windowMs, multiForUid));
  }
  for (int i = 0; i < Math.min(20, bs.kernelLocks.size()); i++) {
   out.topKernel.add(rank(bs.kernelLocks.get(i), bs, hrs, windowMs, bs.kernelLocks.size() > 1));
  }
  List<Map.Entry<String, Integer>> alList = new ArrayList<>(bs.uidAlarms.entrySet());
  alList.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
  for (int i = 0; i < Math.min(20, alList.size()); i++) {
   String uid = alList.get(i).getKey();
   int cnt = Math.max(0, alList.get(i).getValue());
   double cph = hrs > 0 ? (cnt / hrs) : -1.0;
   UidResolver.UidInfo info = resolveOwnerInfo(bs, uid);
   boolean isSys = info.kind == UidResolver.KIND_SYSTEM || info.kind == UidResolver.KIND_ROOT_KERNEL;
   String tag = hrs <= 0 ? Lang.pick("Insufficient window","نافذة غير كافية")
    : (cph >= 15.0 ? Lang.pick("Frequent short wakeups","إيقاظات قصيرة متكررة") : Lang.pick("Monitor","مراقبة"));
   out.topAlarms.add(new RankedEntry("WakeupAlarms", info.displayLabel, uid == null ? "" : uid,
    info.sharedGroup, isSys, false, 0, 0, cnt, 0, cph, 0, false, false, false, tag));
  }
  return out;
 }

 private static RankedEntry rank(BatteryStatsParser.WakelockEntry w, BatteryStatsParser.Report bs,
                                 double hrs, long windowMs, boolean multiEntry) {
  String uid = w.kernel ? "kernel" : (w.owner == null ? "" : w.owner);
  UidResolver.UidInfo info = w.kernel ? null : resolveOwnerInfo(bs, uid);
  String owner = w.kernel ? "kernel" : info.displayLabel;
  boolean shared = !w.kernel && info.sharedGroup;
  boolean sys = w.kernel || info.kind == UidResolver.KIND_SYSTEM || info.kind == UidResolver.KIND_ROOT_KERNEL;
  long rawDur = Math.max(0L, w.durationMs);
  boolean capped = windowMs > 0L && rawDur > windowMs;
  long dur = capped ? windowMs : rawDur;
  boolean overlap = capped || multiEntry;
  int cnt = Math.max(0, w.count);
  double mph = hrs > 0 ? ((dur / 60000.0) / hrs) : -1.0;
  if (mph > 60.0) mph = 60.0;
  double cph = hrs > 0 ? (cnt / hrs) : -1.0;
  double avgSec = cnt > 0 ? ((dur / 1000.0) / cnt) : 0.0;
  boolean legit = isLikelyLegitimate(w.name);
  String tag;
  if (legit) tag = Lang.pick("Likely legitimate","شرعي غالبًا");
  else if (hrs <= 0) tag = Lang.pick("Insufficient window","نافذة غير كافية");
  else if (cph >= 25.0 && avgSec < 5.0) tag = Lang.pick("Frequent short wakeups","إيقاظات قصيرة متكررة");
  else if (mph >= 5.0 || dur >= 15 * 60000L) tag = Lang.pick("Long wakelock","قفل طويل");
  else tag = Lang.pick("Monitor","مراقبة");
  return new RankedEntry(w.name, owner, uid, shared, sys, w.kernel, dur, rawDur, cnt,
   mph, cph, avgSec, legit, overlap, capped, tag);
 }
}
