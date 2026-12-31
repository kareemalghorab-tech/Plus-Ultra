package eg.kareem.pulse;

import java.util.*;

/**
 * Pure-Java build-specific install boundary tracker and interval splitter (3.5B.1 Item 6).
 *
 * - Records actual install/update boundaries (code|name|installedAtMs), capped at MAX_ENTRIES.
 * - Never fabricates timestamps for legacy pre-tracking rows (classified as "unknown_legacy").
 * - Excludes intervals that cross an install boundary ("crossing_excluded") from single-version comparisons.
 * - Preserves all historical records without deletion.
 */
final class VersionHistory {
 static final int MAX_ENTRIES = 20;
 static final String LABEL_UNKNOWN_LEGACY = "unknown_legacy";
 static final String LABEL_CROSSING = "crossing_excluded";

 static final class Boundary {
  final long versionCode;
  final String versionName;
  final long installedAtMs;

  Boundary(long versionCode, String versionName, long installedAtMs) {
   this.versionCode = versionCode;
   this.versionName = (versionName == null || versionName.isEmpty()) ? ("code_" + versionCode)
    : versionName.replace('|', '_').replace(';', '_').replace('\n', ' ').trim();
   this.installedAtMs = installedAtMs;
  }

  String label() { return versionName + " (#" + versionCode + ")"; }
 }

 static final class BuildStats {
  final String buildLabel;
  final long versionCode; // -1 for unknown_legacy
  final int intervals;
  final long totalMin;
  final double weightedPctHr; // -1 if no duration
  final double screenOffPctHr; // -1 if no screen-off duration

  BuildStats(String buildLabel, long versionCode, int intervals, long totalMin,
             double weightedPctHr, double screenOffPctHr) {
   this.buildLabel = buildLabel;
   this.versionCode = versionCode;
   this.intervals = intervals;
   this.totalMin = totalMin;
   this.weightedPctHr = weightedPctHr;
   this.screenOffPctHr = screenOffPctHr;
  }
 }

 static final class ComparisonReport {
  final List<BuildStats> builds;
  final int legacyIntervals;
  final int crossingExcludedIntervals;

  ComparisonReport(List<BuildStats> builds, int legacyIntervals, int crossingExcludedIntervals) {
   this.builds = builds == null ? Collections.emptyList() : Collections.unmodifiableList(builds);
   this.legacyIntervals = legacyIntervals;
   this.crossingExcludedIntervals = crossingExcludedIntervals;
  }
 }

 static List<Boundary> decode(String raw) {
  ArrayList<Boundary> out = new ArrayList<>();
  if (raw == null || raw.isEmpty()) return out;
  for (String entry : raw.split(";")) {
   if (entry == null || entry.trim().isEmpty()) continue;
   String[] p = entry.split("\\|", 3);
   if (p.length != 3) continue;
   try {
    long code = Long.parseLong(p[0].trim());
    String name = p[1].trim();
    long ts = Long.parseLong(p[2].trim());
    if (code > 0L && ts > 0L) out.add(new Boundary(code, name, ts));
   } catch (NumberFormatException ignored) {}
  }
  out.sort(Comparator.comparingLong(b -> b.installedAtMs));
  return out;
 }

 static String encode(List<Boundary> list) {
  if (list == null || list.isEmpty()) return "";
  ArrayList<Boundary> sorted = new ArrayList<>(list);
  sorted.sort(Comparator.comparingLong(b -> b.installedAtMs));
  while (sorted.size() > MAX_ENTRIES) sorted.remove(0);
  StringBuilder sb = new StringBuilder();
  for (int i = 0; i < sorted.size(); i++) {
   Boundary b = sorted.get(i);
   if (i > 0) sb.append(';');
   sb.append(b.versionCode).append('|').append(b.versionName).append('|').append(b.installedAtMs);
  }
  return sb.toString();
 }

 /** Appends a new boundary only when versionCode changed vs the latest recorded boundary. */
 static List<Boundary> recordIfChanged(List<Boundary> existing, long versionCode, String versionName, long nowMs) {
  ArrayList<Boundary> out = existing == null ? new ArrayList<>() : new ArrayList<>(existing);
  out.sort(Comparator.comparingLong(b -> b.installedAtMs));
  if (versionCode <= 0L || nowMs <= 0L) return out;
  if (!out.isEmpty() && out.get(out.size() - 1).versionCode == versionCode) return out;
  out.add(new Boundary(versionCode, versionName, nowMs));
  while (out.size() > MAX_ENTRIES) out.remove(0);
  return out;
 }

 /**
  * Classifies an interval [startTs, endTs]:
  * - "unknown_legacy" if no boundaries exist or interval ends at/before first tracked boundary
  * - "crossing_excluded" if interval strictly crosses any install boundary
  * - Otherwise the active build label (e.g. "3.5.1-beta (#20)")
  */
 static String classifyInterval(long startTs, long endTs, List<Boundary> boundaries) {
  if (startTs <= 0L || endTs <= startTs) return LABEL_UNKNOWN_LEGACY;
  if (boundaries == null || boundaries.isEmpty()) return LABEL_UNKNOWN_LEGACY;
  long firstTs = boundaries.get(0).installedAtMs;
  if (endTs <= firstTs) return LABEL_UNKNOWN_LEGACY;
  for (Boundary b : boundaries) {
   if (startTs < b.installedAtMs && endTs > b.installedAtMs) return LABEL_CROSSING;
  }
  Boundary active = null;
  for (Boundary b : boundaries) {
   if (b.installedAtMs <= startTs) active = b;
   else break;
  }
  return active != null ? active.label() : LABEL_UNKNOWN_LEGACY;
 }

 static ComparisonReport compareByVersion(List<Model.Point> rows, List<Boundary> boundaries) {
  if (rows == null || rows.isEmpty()) return new ComparisonReport(Collections.emptyList(), 0, 0);
  LinkedHashMap<String, double[]> acc = new LinkedHashMap<>(); // [count, min, weightedRateSum, offMin, offRateSum]
  LinkedHashMap<String, Long> codes = new LinkedHashMap<>();
  int legacy = 0, crossing = 0;

  for (Model.Point p : rows) {
   if (p == null || !Double.isFinite(p.rate) || p.rate < 0.0 || p.rate > Model.MAX_RATE) continue;
   long endTs = p.timestamp;
   long durMs = p.durationMin > 0 ? (p.durationMin * 60_000L) : 0L;
   long startTs = durMs > 0L ? (endTs - durMs) : endTs;
   String lbl = classifyInterval(startTs, endTs, boundaries);
   if (LABEL_CROSSING.equals(lbl)) {
    crossing++;
    continue;
   }
   if (LABEL_UNKNOWN_LEGACY.equals(lbl)) legacy++;
   double min = durMs > 0L ? (durMs / 60_000.0) : 30.0;
   double[] a = acc.computeIfAbsent(lbl, k -> new double[5]);
   a[0] += 1.0;
   a[1] += min;
   a[2] += p.rate * min;
   if (p.screenOnFrac >= 0.0 && p.screenOnFrac <= 0.05) {
    a[3] += min;
    a[4] += p.rate * min;
   }
   if (!codes.containsKey(lbl)) {
    long c = -1L;
    if (!LABEL_UNKNOWN_LEGACY.equals(lbl) && boundaries != null) {
     for (Boundary b : boundaries) if (lbl.equals(b.label())) { c = b.versionCode; break; }
    }
    codes.put(lbl, c);
   }
  }

  ArrayList<BuildStats> list = new ArrayList<>();
  for (Map.Entry<String, double[]> e : acc.entrySet()) {
   double[] a = e.getValue();
   double wRate = a[1] > 0.0 ? (a[2] / a[1]) : -1.0;
   double offRate = a[3] > 0.0 ? (a[4] / a[3]) : -1.0;
   list.add(new BuildStats(e.getKey(), codes.getOrDefault(e.getKey(), -1L),
    (int) a[0], Math.round(a[1]), wRate, offRate));
  }
  return new ComparisonReport(list, legacy, crossing);
 }

 static String summaryText(ComparisonReport rep) {
  if (rep == null || rep.builds.isEmpty()) {
   return Lang.pick("No version-separated intervals yet.", "لا توجد فترات مفصولة حسب الإصدار بعد.");
  }
  StringBuilder sb = new StringBuilder();
  for (int i = 0; i < rep.builds.size(); i++) {
   BuildStats b = rep.builds.get(i);
   if (i > 0) sb.append('\n');
   String name = LABEL_UNKNOWN_LEGACY.equals(b.buildLabel)
    ? Lang.pick("Legacy (unknown build)", "سجل قديم (إصدار غير معروف)")
    : b.buildLabel;
   sb.append(String.format(Locale.US, "• %s: %d (%d min) • %.2f pp/h",
    name, b.intervals, b.totalMin, b.weightedPctHr));
   if (b.screenOffPctHr >= 0.0) {
    sb.append(String.format(Locale.US, Lang.pick(" (idle %.2f)", " (خمول %.2f)"), b.screenOffPctHr));
   }
  }
  if (rep.crossingExcludedIntervals > 0) {
   sb.append(String.format(Locale.US,
    Lang.pick("\n• Excluded %d boundary-crossing intervals (all raw history preserved).",
              "\n• استُبعدت %d فترات تعبر حد التحديث (جميع السجلات الخام محفوظة)."),
    rep.crossingExcludedIntervals));
  }
  return sb.toString();
 }
}
