package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java Deep Sleep, Doze & CPU Awake Analyzer (Phase 2.3).
 * Explicitly distinguishes Android Doze (deviceidle) from Linux CPU Deep Sleep,
 * and separates overall deep sleep from screen-off deep sleep (3.4A).
 */
class IdleAnalyzer {
 /** Minimum screen-off observation window required before emitting any idle warning. */
 static final long MIN_SCREEN_OFF_EVIDENCE_MS = 15 * 60_000L;

 static class DozeState {
  String deepState = "UNKNOWN";
  String lightState = "UNKNOWN";
  boolean deepEnabled = false;
  boolean lightEnabled = false;
  int whitelistCount = 0;
  long inactiveTimeoutMs = -1;
  boolean parsed = false;
 }

 static class IdleReport {
  final long totalMs;
  final long cpuAwakeMs;
  final long deepSleepMs;
  final double deepSleepPct; // -1 if unavailable (overall window)
  final long screenOffMs;
  final long screenOffAwakeMs;
  final double screenOffSleepPct; // -1 if unavailable
  final boolean screenOffAdequate; // true only when screenOffMs >= MIN_SCREEN_OFF_EVIDENCE_MS and valid awake time
  final boolean idleWarning;       // true ONLY when screenOffAdequate && screenOffSleepPct < 70.0
  final double wakeupsPerHr; // -1 if unavailable
  final String verdict; // "strong", "suspected", "unknown"
  final String summaryAr;
  final String overallNote;

  IdleReport(long totalMs, long cpuAwakeMs, long deepSleepMs, double deepSleepPct,
             long screenOffMs, long screenOffAwakeMs, double screenOffSleepPct,
             double wakeupsPerHr, String verdict, String summaryAr) {
   this(totalMs, cpuAwakeMs, deepSleepMs, deepSleepPct, screenOffMs, screenOffAwakeMs,
    screenOffSleepPct, false, false, wakeupsPerHr, verdict, summaryAr, "");
  }

  IdleReport(long totalMs, long cpuAwakeMs, long deepSleepMs, double deepSleepPct,
             long screenOffMs, long screenOffAwakeMs, double screenOffSleepPct,
             boolean screenOffAdequate, boolean idleWarning,
             double wakeupsPerHr, String verdict, String summaryAr, String overallNote) {
   this.totalMs = totalMs;
   this.cpuAwakeMs = cpuAwakeMs;
   this.deepSleepMs = deepSleepMs;
   this.deepSleepPct = deepSleepPct;
   this.screenOffMs = screenOffMs;
   this.screenOffAwakeMs = screenOffAwakeMs;
   this.screenOffSleepPct = screenOffSleepPct;
   this.screenOffAdequate = screenOffAdequate;
   this.idleWarning = idleWarning;
   this.wakeupsPerHr = wakeupsPerHr;
   this.verdict = verdict;
   this.summaryAr = summaryAr;
   this.overallNote = overallNote == null ? "" : overallNote;
  }
 }

 static DozeState parseDeviceIdle(String raw) {
  DozeState d = new DozeState();
  if (raw == null || raw.isEmpty()) return d;
  HashSet<String> wlPkgs = new HashSet<>();
  boolean inWhitelist = false;
  for (String line : raw.split("\\r?\\n")) {
   String t = line.trim();
   if (t.isEmpty()) { inWhitelist = false; continue; }
   if (inWhitelist) {
    if (line.startsWith(" ") || line.startsWith("\t")) {
     // Entries typically look like "com.example.app" or "com.example.app,10123"
     String pkg = t.split("[,\\s:]", 2)[0].trim();
     if (!pkg.isEmpty() && pkg.contains(".")) wlPkgs.add(pkg);
     continue;
    }
    inWhitelist = false;
   }
   if (t.startsWith("mState=")) { d.deepState = t.substring(7).trim(); d.parsed = true; }
   else if (t.startsWith("mLightState=")) { d.lightState = t.substring(12).trim(); d.parsed = true; }
   else if (t.startsWith("mDeepEnabled=")) { d.deepEnabled = t.endsWith("true"); d.parsed = true; }
   else if (t.startsWith("mLightEnabled=")) { d.lightEnabled = t.endsWith("true"); d.parsed = true; }
   else if (t.startsWith("inactive_to=")) {
    d.inactiveTimeoutMs = BatteryStatsParser.parseDurationMs(t.substring(12).replace("+", "").trim());
   } else if (t.startsWith("Whitelist user apps:") || t.startsWith("Whitelist (except idle)") || t.startsWith("Whitelist system apps:")) {
    inWhitelist = true;
    d.parsed = true;
   }
  }
  d.whitelistCount = wlPkgs.size();
  return d;
 }

 static IdleReport analyze(BatteryStatsParser.Report bs, int totalWakeups) {
  if (bs == null
      || !Double.isFinite(bs.realtimeMs) || !Double.isFinite(bs.uptimeMs)
      || bs.realtimeMs <= 60000 || bs.uptimeMs < 0 || bs.uptimeMs > bs.realtimeMs) {
   return new IdleReport(0, 0, 0, -1, 0, 0, -1, false, false, -1, "unknown",
    Lang.pick("Not enough valid data to analyze CPU Deep Sleep.","لا تتوفر بيانات صالحة كافية لتحليل السكون العميق (CPU Deep Sleep)."),
    Lang.pick("Overall: unavailable | Screen-off: unavailable","الإجمالي: غير متاح | الشاشة مغلقة: غير متاح"));
  }
  long total = (long) bs.realtimeMs;
  long awake = (long) bs.uptimeMs;
  long sleep = Math.max(0, total - awake);
  double deepPct = (sleep * 100.0) / total;

  boolean offFinite = Double.isFinite(bs.screenOffMs) && Double.isFinite(bs.screenOffAwakeMs);
  boolean offProvided = !offFinite || bs.screenOffMs > 0.0 || bs.screenOffAwakeMs >= 0.0;
  boolean offSubsetOk = offFinite
   && bs.screenOffMs > 60000.0
   && bs.screenOffMs <= bs.realtimeMs
   && bs.screenOffAwakeMs >= 0.0
   && bs.screenOffAwakeMs <= bs.screenOffMs
   && bs.screenOffAwakeMs <= bs.uptimeMs
   && (bs.uptimeMs - bs.screenOffAwakeMs) <= (bs.realtimeMs - bs.screenOffMs);
  boolean offInconsistent = offProvided && !offSubsetOk
   && (!offFinite || bs.screenOffMs > bs.realtimeMs || bs.screenOffMs < 0.0
       || (bs.screenOffMs > 60000.0 && (bs.screenOffAwakeMs < 0.0 || bs.screenOffAwakeMs > bs.screenOffMs
           || bs.screenOffAwakeMs > bs.uptimeMs
           || (bs.uptimeMs - bs.screenOffAwakeMs) > (bs.realtimeMs - bs.screenOffMs))));

  long offTotal = offSubsetOk ? (long) bs.screenOffMs : 0L;
  long offAwake = offSubsetOk ? (long) bs.screenOffAwakeMs : 0L;
  boolean offValid = offSubsetOk;
  double offSleepPct = offValid ? (((offTotal - offAwake) * 100.0) / offTotal) : -1;
  boolean offAdequate = offValid && offTotal >= MIN_SCREEN_OFF_EVIDENCE_MS;

  double hrs = total / 3600000.0;
  double wph = (totalWakeups >= 0 && hrs > 0.1) ? (totalWakeups / hrs) : -1;

  double offMin = offTotal / 60000.0;
  String offStatusLbl = offValid
   ? String.format(Locale.US, "%.1f%% (%.0f min%s)", offSleepPct, offMin,
      offAdequate ? "" : Lang.pick(", short window", ", نافذة قصيرة"))
   : (offInconsistent
      ? Lang.pick("inconsistent/invalid", "غير متسق/غير صالح")
      : Lang.pick("unavailable", "غير متاح"));
  String overallNote = String.format(Locale.US,
   Lang.pick("Overall: %.1f%% | Screen-off: %s",
             "الإجمالي: %.1f%% | الشاشة مغلقة: %s"),
   deepPct,
   offValid
    ? String.format(Locale.US,
       Lang.pick("%.1f%% (%.0f min%s)", "%.1f%% (%.0f د%s)"),
       offSleepPct, offMin, offAdequate ? "" : Lang.pick(", short window", ", نافذة قصيرة"))
    : offStatusLbl);

  String verdict;
  String note;
  boolean idleWarning = false;
  if (offAdequate && offSleepPct < 70.0) {
   verdict = "strong";
   idleWarning = true;
   note = String.format(Locale.US,
    Lang.pick("Idle warning (supported): screen-off sleep is low (%.1f%% over %.0f min). Overall deep sleep is %.1f%%.",
              "تحذير خمول (مدعوم): كفاءة السكون أثناء إغلاق الشاشة منخفضة (%.1f%% خلال %.0f د). السكون الإجمالي %.1f%%."),
    offSleepPct, offMin, deepPct);
  } else if (offAdequate && offSleepPct >= 80.0) {
   verdict = "strong";
   idleWarning = false;
   if (deepPct < 70.0) {
    note = String.format(Locale.US,
     Lang.pick("Healthy screen-off sleep (%.1f%% over %.0f min). Lower overall deep sleep (%.1f%%) reflects screen-on use — no idle warning.",
               "سكون شاشة مغلقة سليم (%.1f%% خلال %.0f د). انخفاض الإجمالي (%.1f%%) سببه استخدام الشاشة — لا يوجد تحذير خمول."),
     offSleepPct, offMin, deepPct);
   } else {
    note = String.format(Locale.US,
     Lang.pick("Excellent screen-off sleep efficiency (%.1f%% over %.0f min; overall %.1f%%). Note that Doze differs from CPU Deep Sleep.",
               "كفاءة سكون ممتازة أثناء إغلاق الشاشة (%.1f%% خلال %.0f د؛ الإجمالي %.1f%%). لاحظ أن Doze يختلف عن CPU Deep Sleep."),
     offSleepPct, offMin, deepPct);
   }
  } else if (offAdequate) {
   // 70.0% <= offSleepPct < 80.0%: moderate, not a critical idle warning
   verdict = "unknown";
   idleWarning = false;
   note = String.format(Locale.US,
    Lang.pick("Moderate screen-off sleep (%.1f%% over %.0f min; overall %.1f%%). No idle warning triggered; keep monitoring.",
              "سكون متوسط أثناء إغلاق الشاشة (%.1f%% خلال %.0f د؛ الإجمالي %.1f%%). لا يوجد تحذير خمول حاليًا؛ استمر في المراقبة."),
    offSleepPct, offMin, deepPct);
  } else {
   // Insufficient, missing, nonfinite, or inconsistent screen-off evidence: NEVER emit an idle warning.
   idleWarning = false;
   if (offInconsistent) {
    verdict = "unknown";
    note = String.format(Locale.US,
     Lang.pick("Screen-off counters are inconsistent or nonfinite — rejected with no idle warning. Overall deep sleep is %.1f%%.",
               "بيانات إغلاق الشاشة غير متسقة أو غير صالحة — تم رفضها بدون تحذير خمول. السكون الإجمالي %.1f%%."),
     deepPct);
   } else if (deepPct >= 88.0) {
    verdict = "strong";
    note = String.format(Locale.US,
     Lang.pick("High overall sleep efficiency (%.1f%%), though screen-off window is %s (no idle warning).",
               "كفاءة سكون إجمالية مرتفعة (%.1f%%)، لكن نافذة إغلاق الشاشة %s (لا يوجد تحذير خمول)."),
     deepPct, offValid ? String.format(Locale.US, Lang.pick("short (%.0f min)", "قصيرة (%.0f د)"), offMin) : Lang.pick("unavailable", "غير متاحة"));
   } else {
    verdict = "unknown";
    note = String.format(Locale.US,
     Lang.pick("Insufficient screen-off evidence (%s) to judge idle sleep — no idle warning. Overall deep sleep is %.1f%% (affected by screen-on use).",
               "أدلة إغلاق الشاشة غير كافية (%s) للحكم على الخمول — لا يوجد تحذير خمول. السكون الإجمالي %.1f%% (يتأثر باستخدام الشاشة)."),
     offValid ? String.format(Locale.US, Lang.pick("%.0f min < 15 min", "%.0f د < 15 د"), offMin) : Lang.pick("unavailable", "غير متاحة"),
     deepPct);
   }
  }
  return new IdleReport(total, awake, sleep, deepPct, offTotal, offAwake, offSleepPct,
   offAdequate, idleWarning, wph, verdict, note, overallNote);
 }
}
