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
  final boolean kernel;
  final long totalMs;
  final int count;
  final double minPerHr;
  final double countPerHr;
  final double avgSec;
  final boolean likelyLegitimate;
  final String tag; // Lang.pick("Likely legitimate","شرعي غالبًا"), Lang.pick("Frequent short wakeups","إيقاظات قصيرة متكررة"), Lang.pick("Long wakelock","قفل طويل"), Lang.pick("Monitor","مراقبة")

  RankedEntry(String name, String owner, boolean kernel, long totalMs, int count,
              double minPerHr, double countPerHr, double avgSec, boolean likelyLegitimate, String tag) {
   this.name = name;
   this.owner = owner;
   this.kernel = kernel;
   this.totalMs = totalMs;
   this.count = count;
   this.minPerHr = minPerHr;
   this.countPerHr = countPerHr;
   this.avgSec = avgSec;
   this.likelyLegitimate = likelyLegitimate;
   this.tag = tag;
  }
 }

 static class Report {
  final List<RankedEntry> topPartial = new ArrayList<>();
  final List<RankedEntry> topKernel = new ArrayList<>();
  final List<RankedEntry> topAlarms = new ArrayList<>();
  final int totalWakeups;

  Report(int totalWakeups) { this.totalWakeups = totalWakeups; }
 }

 private static final String[] LEGIT_HINTS = {
  "audio", "media", "exo", "music", "spotify", "telecom", "call", "rilj", "ims",
  "navigation", "maps", "alarm", "clock", "download"
 };

 static boolean isLikelyLegitimate(String name) {
  if (name == null) return false;
  String s = name.toLowerCase(Locale.ROOT);
  for (String h : LEGIT_HINTS) if (s.contains(h)) return true;
  return false;
 }

 static Report analyze(BatteryStatsParser.Report bs) {
  if (bs == null || !bs.hasData()) return new Report(0);
  double hrs = bs.timeOnBatteryMs > 60000 ? (bs.timeOnBatteryMs / 3600000.0) : 1.0;
  int totalAlarms = 0;
  for (Integer v : bs.uidAlarms.values()) if (v != null) totalAlarms += v;
  Report out = new Report(totalAlarms);

  for (int i = 0; i < Math.min(20, bs.partialLocks.size()); i++) {
   out.topPartial.add(rank(bs.partialLocks.get(i), bs.uidToPkg, hrs));
  }
  for (int i = 0; i < Math.min(20, bs.kernelLocks.size()); i++) {
   out.topKernel.add(rank(bs.kernelLocks.get(i), bs.uidToPkg, hrs));
  }
  List<Map.Entry<String, Integer>> alList = new ArrayList<>(bs.uidAlarms.entrySet());
  alList.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
  for (int i = 0; i < Math.min(20, alList.size()); i++) {
   String uid = alList.get(i).getKey();
   int cnt = alList.get(i).getValue();
   double cph = cnt / hrs;
   String owner = bs.uidToPkg.getOrDefault(uid, uid);
   String tag = cph >= 15.0 ? Lang.pick("Frequent short wakeups","إيقاظات قصيرة متكررة") : Lang.pick("Monitor","مراقبة");
   out.topAlarms.add(new RankedEntry("WakeupAlarms", owner, false, 0, cnt, 0, cph, 0, false, tag));
  }
  return out;
 }

 private static RankedEntry rank(BatteryStatsParser.WakelockEntry w, Map<String, String> uidToPkg, double hrs) {
  String owner = w.kernel ? "kernel" : uidToPkg.getOrDefault(w.owner, w.owner);
  double mph = (w.durationMs / 60000.0) / hrs;
  double cph = w.count / hrs;
  double avgSec = w.count > 0 ? (w.durationMs / 1000.0) / w.count : 0;
  boolean legit = isLikelyLegitimate(w.name);
  String tag;
  if (legit) tag = Lang.pick("Likely legitimate","شرعي غالبًا");
  else if (cph >= 25.0 && avgSec < 5.0) tag = Lang.pick("Frequent short wakeups","إيقاظات قصيرة متكررة");
  else if (mph >= 5.0 || w.durationMs >= 15 * 60000L) tag = Lang.pick("Long wakelock","قفل طويل");
  else tag = Lang.pick("Monitor","مراقبة");
  return new RankedEntry(w.name, owner, w.kernel, w.durationMs, w.count, mph, cph, avgSec, legit, tag);
 }
}
