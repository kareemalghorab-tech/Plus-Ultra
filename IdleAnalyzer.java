package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java Deep Sleep, Doze & CPU Awake Analyzer (Phase 2.3).
 * Explicitly distinguishes Android Doze (deviceidle) from Linux CPU Deep Sleep.
 */
class IdleAnalyzer {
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
  final double deepSleepPct; // -1 if unavailable
  final long screenOffMs;
  final long screenOffAwakeMs;
  final double screenOffSleepPct; // -1 if unavailable
  final double wakeupsPerHr; // -1 if unavailable
  final String verdict; // "strong", "suspected", "unknown"
  final String summaryAr;

  IdleReport(long totalMs, long cpuAwakeMs, long deepSleepMs, double deepSleepPct,
             long screenOffMs, long screenOffAwakeMs, double screenOffSleepPct,
             double wakeupsPerHr, String verdict, String summaryAr) {
   this.totalMs = totalMs;
   this.cpuAwakeMs = cpuAwakeMs;
   this.deepSleepMs = deepSleepMs;
   this.deepSleepPct = deepSleepPct;
   this.screenOffMs = screenOffMs;
   this.screenOffAwakeMs = screenOffAwakeMs;
   this.screenOffSleepPct = screenOffSleepPct;
   this.wakeupsPerHr = wakeupsPerHr;
   this.verdict = verdict;
   this.summaryAr = summaryAr;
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
  if (bs == null || bs.realtimeMs <= 60000 || bs.uptimeMs < 0 || bs.uptimeMs > bs.realtimeMs) {
   return new IdleReport(0, 0, 0, -1, 0, 0, -1, -1, "unknown",
    Lang.pick("Not enough data to analyze CPU Deep Sleep.","لا تتوفر بيانات كافية لتحليل السكون العميق (CPU Deep Sleep)."));
  }
  long total = (long) bs.realtimeMs;
  long awake = (long) bs.uptimeMs;
  long sleep = Math.max(0, total - awake);
  double deepPct = (sleep * 100.0) / total;

  long offTotal = (long) bs.screenOffMs;
  long offAwake = (long) Math.max(0, bs.screenOffAwakeMs);
  double offSleepPct = -1;
  if (offTotal > 60000 && bs.screenOffAwakeMs >= 0 && offAwake <= offTotal) {
   offSleepPct = ((offTotal - offAwake) * 100.0) / offTotal;
  }

  double hrs = total / 3600000.0;
  double wph = (totalWakeups >= 0 && hrs > 0.1) ? (totalWakeups / hrs) : -1;

  String verdict;
  String note;
  if (offSleepPct >= 0 && offSleepPct < 70.0) {
   verdict = "strong";
   note = String.format(Locale.US, Lang.pick("Supported finding: screen-off sleep efficiency is low (%.1f%%). CPU is waking up too often.","تشخيص مدعوم: كفاءة السكون أثناء إغلاق الشاشة منخفضة (%.1f%%). المعالج يستيقظ أكثر من اللازم."), offSleepPct);
  } else if (deepPct < 60.0) {
   verdict = "suspected";
   note = String.format(Locale.US, Lang.pick("Suspected: overall deep sleep is %.1f%% (may be lowered by long screen-on time).","مشتبه: نسبة السكون العميق الإجمالية %.1f%% (قد تتأثر بطول وقت الشاشة المفتوحة)."), deepPct);
  } else if (deepPct >= 88.0) {
   verdict = "strong";
   note = String.format(Locale.US, Lang.pick("Excellent sleep efficiency (%.1f%%). Note that Doze differs from CPU Deep Sleep.","كفاءة سكون ممتازة (%.1f%%). لاحظ أن Doze يختلف عن CPU Deep Sleep."), deepPct);
  } else {
   verdict = "suspected";
   note = String.format(Locale.US, Lang.pick("Moderate sleep (%.1f%%). Check Wakelocks and alarms if drain continues.","سكون متوسط (%.1f%%). راجع قائمة Wakelocks والتنبيهات في حالة استمرار السحب."), deepPct);
  }
  return new IdleReport(total, awake, sleep, deepPct, offTotal, offAwake, offSleepPct, wph, verdict, note);
 }
}
