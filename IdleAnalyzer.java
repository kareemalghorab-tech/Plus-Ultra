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
 /** Small tolerance for Samsung dumpsys rounding between realtime/uptime/screen-off totals. */
 static final long ROUNDING_TOLERANCE_MS = 2_000L;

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
  final double deepSleepPct; // -1 if unavailable/invalid (overall window)
  final long screenOffMs;
  final long screenOffAwakeMs;
  final double screenOffSleepPct; // -1 if unavailable/invalid
  final boolean screenOffDurationValid; // true whenever screenOffMs is finite & valid, even if CPU missing
  final boolean screenOffAdequate; // true only when screenOffMs >= MIN_SCREEN_OFF_EVIDENCE_MS and valid awake time
  final boolean idleWarning;       // true ONLY when screenOffAdequate && screenOffSleepPct < 70.0
  final double wakeupsPerHr; // -1 if unavailable
  final String verdict; // "strong", "suspected", "unknown"
  final String reasonCode; // explicit status code for UI/exports
  final String summaryAr;
  final String overallNote;

  IdleReport(long totalMs, long cpuAwakeMs, long deepSleepMs, double deepSleepPct,
             long screenOffMs, long screenOffAwakeMs, double screenOffSleepPct,
             double wakeupsPerHr, String verdict, String summaryAr) {
   this(totalMs, cpuAwakeMs, deepSleepMs, deepSleepPct, screenOffMs, screenOffAwakeMs,
    screenOffSleepPct, screenOffMs > 60_000L, false, false, wakeupsPerHr, verdict, "unknown", summaryAr, "");
  }

  IdleReport(long totalMs, long cpuAwakeMs, long deepSleepMs, double deepSleepPct,
             long screenOffMs, long screenOffAwakeMs, double screenOffSleepPct,
             boolean screenOffAdequate, boolean idleWarning,
             double wakeupsPerHr, String verdict, String summaryAr, String overallNote) {
   this(totalMs, cpuAwakeMs, deepSleepMs, deepSleepPct, screenOffMs, screenOffAwakeMs,
    screenOffSleepPct, screenOffMs > 60_000L, screenOffAdequate, idleWarning,
    wakeupsPerHr, verdict, idleWarning ? "low_screen_off" : (screenOffAdequate ? "ok" : "unknown"),
    summaryAr, overallNote);
  }

  IdleReport(long totalMs, long cpuAwakeMs, long deepSleepMs, double deepSleepPct,
             long screenOffMs, long screenOffAwakeMs, double screenOffSleepPct,
             boolean screenOffDurationValid, boolean screenOffAdequate, boolean idleWarning,
             double wakeupsPerHr, String verdict, String reasonCode, String summaryAr, String overallNote) {
   this.totalMs = totalMs;
   this.cpuAwakeMs = cpuAwakeMs;
   this.deepSleepMs = deepSleepMs;
   this.deepSleepPct = deepSleepPct;
   this.screenOffMs = screenOffMs;
   this.screenOffAwakeMs = screenOffAwakeMs;
   this.screenOffSleepPct = screenOffSleepPct;
   this.screenOffDurationValid = screenOffDurationValid;
   this.screenOffAdequate = screenOffAdequate;
   this.idleWarning = idleWarning;
   this.wakeupsPerHr = wakeupsPerHr;
   this.verdict = verdict;
   this.reasonCode = (reasonCode == null || reasonCode.isEmpty()) ? "unknown" : reasonCode;
   this.summaryAr = summaryAr;
   this.overallNote = overallNote == null ? "" : overallNote;
  }

  boolean cpuValid() { return deepSleepPct >= 0.0 && Double.isFinite(deepSleepPct); }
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
  if (bs == null) {
   return new IdleReport(0, 0, 0, -1, 0, 0, -1, false, false, false, -1, "unknown", "no_data",
    Lang.pick("Not enough valid data to analyze CPU Deep Sleep.","لا تتوفر بيانات صالحة كافية لتحليل السكون العميق (CPU Deep Sleep)."),
    Lang.pick("Overall: unavailable | Screen-off: unavailable","الإجمالي: غير متاح | الشاشة مغلقة: غير متاح"));
  }
  boolean rtFinite = Double.isFinite(bs.realtimeMs);
  boolean upFinite = Double.isFinite(bs.uptimeMs);
  boolean offFinite = Double.isFinite(bs.screenOffMs);
  boolean offAwakeFinite = Double.isFinite(bs.screenOffAwakeMs);
  boolean anyNonFinite = !rtFinite || !upFinite || !offFinite || !offAwakeFinite;

  boolean cpuValid = rtFinite && upFinite
   && bs.realtimeMs > 60_000.0
   && bs.uptimeMs >= 0.0
   && bs.uptimeMs <= bs.realtimeMs + ROUNDING_TOLERANCE_MS;
  boolean cpuMissing = rtFinite && upFinite && (bs.realtimeMs <= 60_000.0 || bs.uptimeMs < 0.0);
  boolean cpuInconsistent = !rtFinite || !upFinite || (bs.realtimeMs > 60_000.0 && bs.uptimeMs > bs.realtimeMs + ROUNDING_TOLERANCE_MS);

  long total = (rtFinite && bs.realtimeMs > 60_000.0) ? (long) bs.realtimeMs : 0L;
  long awake = cpuValid ? Math.min(total, (long) Math.max(0.0, bs.uptimeMs)) : 0L;
  long sleep = cpuValid ? Math.max(0L, total - awake) : 0L;
  double deepPct = cpuValid ? ((sleep * 100.0) / total) : -1.0;

  double hrs = total / 3_600_000.0;
  double wph = (cpuValid && totalWakeups >= 0 && hrs > 0.1) ? (totalWakeups / hrs) : -1.0;

  // Retain valid screen-off duration independently even when CPU counters are missing/inconsistent.
  boolean offDurBase = offFinite && bs.screenOffMs > 60_000.0;
  boolean offExceedsRt = offDurBase && cpuValid && bs.screenOffMs > bs.realtimeMs + ROUNDING_TOLERANCE_MS;
  boolean offDurationValid = offDurBase && !offExceedsRt;
  long offTotal = offDurationValid
   ? (cpuValid ? Math.min(total, (long) bs.screenOffMs) : (long) bs.screenOffMs)
   : 0L;

  // If CPU is missing or inconsistent, KEEP valid screen-off duration, NULL sleep ratios, and suppress warnings.
  if (!cpuValid) {
   String rc = (!rtFinite || !upFinite || !offFinite || !offAwakeFinite) ? "nonfinite"
    : (cpuInconsistent ? "cpu_inconsistent" : "cpu_missing");
   double offMinOnly = offTotal / 60_000.0;
   String overallTxt = String.format(Locale.US,
    Lang.pick("Overall: unavailable (%s) | Screen-off: %s",
              "الإجمالي: غير متاح (%s) | الشاشة مغلقة: %s"),
    rc,
    offDurationValid
     ? String.format(Locale.US, Lang.pick("%.0f min (sleep ratio unavailable)", "%.0f د (نسبة السكون غير متاحة)"), offMinOnly)
     : Lang.pick("unavailable", "غير متاح"));
   String note = offDurationValid
    ? String.format(Locale.US,
       Lang.pick("Screen-off duration retained (%.0f min), but CPU counters are %s — sleep ratios suppressed (no idle warning).",
                 "تم حفظ مدة إغلاق الشاشة (%.0f د)، لكن عدادات المعالج %s — تم إخفاء نسب السكون (لا يوجد تحذير خمول)."),
       offMinOnly, "cpu_missing".equals(rc) ? Lang.pick("missing", "مفقودة") : Lang.pick("inconsistent", "غير متسقة"))
    : Lang.pick("Not enough valid data to analyze CPU Deep Sleep (reason: " + rc + ").",
                "لا تتوفر بيانات صالحة كافية لتحليل السكون العميق (السبب: " + rc + ").");
   return new IdleReport(total, 0L, 0L, -1.0, offTotal, 0L, -1.0,
    offDurationValid, false, false, -1.0, "unknown", rc, note, overallTxt);
  }

  boolean offProvided = !offFinite || bs.screenOffMs > 0.0 || bs.screenOffAwakeMs >= 0.0;
  boolean offAwakeMissing = offDurationValid && offAwakeFinite && bs.screenOffAwakeMs < 0.0;
  boolean offSubsetOk = offDurationValid && offAwakeFinite
   && bs.screenOffAwakeMs >= 0.0
   && bs.screenOffAwakeMs <= bs.screenOffMs + ROUNDING_TOLERANCE_MS
   && bs.screenOffAwakeMs <= bs.uptimeMs + ROUNDING_TOLERANCE_MS
   && (bs.uptimeMs - Math.min(bs.screenOffAwakeMs, bs.screenOffMs))
      <= (bs.realtimeMs - Math.min(bs.screenOffMs, bs.realtimeMs)) + ROUNDING_TOLERANCE_MS;
  boolean offInconsistent = (offProvided && !offSubsetOk && !offAwakeMissing) || anyNonFinite || offExceedsRt;

  long offAwake = offSubsetOk ? Math.min(offTotal, (long) Math.max(0.0, bs.screenOffAwakeMs)) : 0L;
  boolean offValid = offSubsetOk;
  double offSleepPct = offValid ? Math.max(0.0, Math.min(100.0, ((offTotal - offAwake) * 100.0) / offTotal)) : -1.0;
  boolean offAdequate = offValid && offTotal >= MIN_SCREEN_OFF_EVIDENCE_MS;

  double offMin = offTotal / 60_000.0;
  String offStatusLbl;
  if (offValid) {
   offStatusLbl = String.format(Locale.US, "%.1f%% (%.0f min%s)", offSleepPct, offMin,
    offAdequate ? "" : Lang.pick(", short window", ", نافذة قصيرة"));
  } else if (offAwakeMissing && offDurationValid) {
   offStatusLbl = String.format(Locale.US, Lang.pick("%.0f min (awake counter unavailable)", "%.0f د (عداد الاستيقاظ غير متاح)"), offMin);
  } else if (offInconsistent) {
   offStatusLbl = offDurationValid
    ? String.format(Locale.US, Lang.pick("%.0f min (ratio inconsistent)", "%.0f د (النسبة غير متسقة)"), offMin)
    : Lang.pick("inconsistent/invalid", "غير متسق/غير صالح");
  } else {
   offStatusLbl = Lang.pick("unavailable", "غير متاح");
  }
  String overallNote = String.format(Locale.US,
   Lang.pick("Overall: %.1f%% | Screen-off: %s",
             "الإجمالي: %.1f%% | الشاشة مغلقة: %s"),
   deepPct, offStatusLbl);

  String verdict;
  String reasonCode;
  String note;
  boolean idleWarning = false;
  if (offAdequate && offSleepPct < 70.0) {
   verdict = "strong";
   reasonCode = "low_screen_off";
   idleWarning = true;
   note = String.format(Locale.US,
    Lang.pick("Idle warning (supported): screen-off sleep is low (%.1f%% over %.0f min). Overall deep sleep is %.1f%%.",
              "تحذير خمول (مدعوم): كفاءة السكون أثناء إغلاق الشاشة منخفضة (%.1f%% خلال %.0f د). السكون الإجمالي %.1f%%."),
    offSleepPct, offMin, deepPct);
  } else if (offAdequate && offSleepPct >= 80.0) {
   verdict = "strong";
   reasonCode = "ok";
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
   verdict = "unknown";
   reasonCode = "moderate";
   idleWarning = false;
   note = String.format(Locale.US,
    Lang.pick("Moderate screen-off sleep (%.1f%% over %.0f min; overall %.1f%%). No idle warning triggered; keep monitoring.",
              "سكون متوسط أثناء إغلاق الشاشة (%.1f%% خلال %.0f د؛ الإجمالي %.1f%%). لا يوجد تحذير خمول حاليًا؛ استمر في المراقبة."),
    offSleepPct, offMin, deepPct);
  } else {
   idleWarning = false;
   if (!offFinite || !offAwakeFinite) {
    verdict = "unknown";
    reasonCode = "nonfinite";
    note = String.format(Locale.US,
     Lang.pick("Screen-off counters are inconsistent or nonfinite — rejected with no idle warning. Overall deep sleep is %.1f%%.",
               "بيانات إغلاق الشاشة غير متسقة أو غير صالحة — تم رفضها بدون تحذير خمول. السكون الإجمالي %.1f%%."),
     deepPct);
   } else if (offAwakeMissing && offDurationValid) {
    verdict = "unknown";
    reasonCode = "cpu_missing";
    note = String.format(Locale.US,
     Lang.pick("Screen-off duration retained (%.0f min), but screen-off awake counter is missing — ratio suppressed (no idle warning). Overall %.1f%%.",
               "تم حفظ مدة إغلاق الشاشة (%.0f د)، لكن عداد استيقاظ الشاشة المغلقة مفقود — تم إخفاء النسبة (لا تحذير خمول). الإجمالي %.1f%%."),
     offMin, deepPct);
   } else if (offInconsistent) {
    verdict = "unknown";
    reasonCode = "subset_inconsistent";
    note = String.format(Locale.US,
     Lang.pick("Screen-off counters are inconsistent or nonfinite — rejected with no idle warning. Overall deep sleep is %.1f%%.",
               "بيانات إغلاق الشاشة غير متسقة أو غير صالحة — تم رفضها بدون تحذير خمول. السكون الإجمالي %.1f%%."),
     deepPct);
   } else if (offValid) {
    verdict = deepPct >= 88.0 ? "strong" : "unknown";
    reasonCode = "short_screen_off";
    note = String.format(Locale.US,
     Lang.pick("Insufficient screen-off evidence (%.0f min < 15 min) — no idle warning. Overall deep sleep is %.1f%%.",
               "أدلة إغلاق الشاشة غير كافية (%.0f د < 15 د) — لا يوجد تحذير خمول. السكون الإجمالي %.1f%%."),
     offMin, deepPct);
   } else {
    verdict = deepPct >= 88.0 ? "strong" : "unknown";
    reasonCode = "no_screen_off";
    note = String.format(Locale.US,
     Lang.pick("Screen-off window unavailable — no idle warning. Overall deep sleep is %.1f%%.",
               "نافذة إغلاق الشاشة غير متاحة — لا يوجد تحذير خمول. السكون الإجمالي %.1f%%."),
     deepPct);
   }
  }
  return new IdleReport(total, awake, sleep, deepPct, offTotal, offAwake, offSleepPct,
   offDurationValid, offAdequate, idleWarning, wph, verdict, reasonCode, note, overallNote);
 }
}
