package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java consumption study engine that turns recorded battery samples into:
 * - personalized Reddit tip priorities
 * - A/B before-vs-after proof when tips/plans are applied
 * - dedicated overnight / deep-idle drain analysis
 */
class StudyEngine {
 static class Report {
  double screenOnAvg = -1;
  int screenOnCount = 0;
  double standbyAvg = -1;
  int standbyCount = 0;

  double wifiAvg = -1;
  int wifiCount = 0;
  double cellAvg = -1;
  int cellCount = 0;

  double warmAvg = -1;
  int warmCount = 0;
  double coolAvg = -1;
  int coolCount = 0;

  double saverOnAvg = -1;
  int saverOnCount = 0;
  double saverOffAvg = -1;
  int saverOffCount = 0;

  int peakHour = -1;
  double peakHourAvg = -1;
  int peakHourCount = 0;

  int currentHourCount = 0;
  double currentHourAvg = -1;

  String dominantSource = "unknown";
  String headline = "";
  final Set<String> recommendedTips = new LinkedHashSet<>();

  boolean hasBreakdown() {
   return (screenOnCount >= 2 && standbyCount >= 2)
    || (wifiCount >= 2 && cellCount >= 2)
    || (warmCount >= 2 && coolCount >= 2)
    || (saverOnCount >= 2 && saverOffCount >= 2)
    || peakHour >= 0;
  }

  boolean isPeakHour(int hour) {
   return peakHour == hour && peakHourCount >= 2 && peakHourAvg >= 8.0;
  }
 }

 static class AbResult {
  final long appliedAt;
  final int beforeCount;
  final int afterCount;
  final double beforeAvg;
  final double afterAvg;
  final double pctChange; // negative = improvement (less drain)
  final String verdict;
  final boolean ready;

  AbResult(long appliedAt, int beforeCount, int afterCount, double beforeAvg, double afterAvg,
           double pctChange, String verdict, boolean ready) {
   this.appliedAt = appliedAt;
   this.beforeCount = beforeCount;
   this.afterCount = afterCount;
   this.beforeAvg = beforeAvg;
   this.afterAvg = afterAvg;
   this.pctChange = pctChange;
   this.verdict = verdict;
   this.ready = ready;
  }
 }

 static class OvernightReport {
  final int count;
  final double avgRate;
  final double worstRate;
  final double totalHours;
  final String status; // "excellent", "normal", "high", "none"
  final String message;

  OvernightReport(int count, double avgRate, double worstRate, double totalHours,
                  String status, String message) {
   this.count = count;
   this.avgRate = avgRate;
   this.worstRate = worstRate;
   this.totalHours = totalHours;
   this.status = status;
   this.message = message;
  }
 }

 static AbResult analyzeAb(List<Model.Point> rows, long appliedAtMs) {
  if (appliedAtMs <= 0 || rows == null || rows.isEmpty()) {
   return new AbResult(appliedAtMs, 0, 0, -1, -1, 0,
    Lang.pick("Tap \"Apply all tips\" to start measuring real before/after impact.","اضغط «تطبيق جميع النصائح» لبدء قياس الفرق الفعلي قبل وبعد."), false);
  }
  double beforeSum = 0, afterSum = 0;
  int bc = 0, ac = 0;
  for (Model.Point p : rows) {
   if (p == null || !p.isValidSample() || p.timestamp <= 0) continue;
   if (p.timestamp < appliedAtMs) {
    beforeSum += p.rate;
    bc++;
   } else {
    afterSum += p.rate;
    ac++;
   }
  }
  double bAvg = bc > 0 ? beforeSum / bc : -1;
  double aAvg = ac > 0 ? afterSum / ac : -1;
  if (bc < 3 || ac < 3 || bAvg <= 0.1) {
   return new AbResult(appliedAtMs, bc, ac, bAvg, aAvg, 0,
    String.format(Locale.US, Lang.pick("Collecting comparison samples (before: %d/3 • after: %d/3).","جارٍ تجميع عينات المقارنة (قبل: %d/3 • بعد: %d/3)."), Math.min(3, bc), Math.min(3, ac)),
    false);
  }
  double pct = ((aAvg - bAvg) / bAvg) * 100.0;
  String verdict;
  if (pct <= -10.0) {
   verdict = String.format(Locale.US, Lang.pick("Real improvement: drain dropped %.0f%% after applying tips.","تحسّن فعلي: السحب انخفض بنسبة %.0f%% بعد تطبيق النصائح."), Math.abs(pct));
  } else if (pct <= -3.0) {
   verdict = String.format(Locale.US, Lang.pick("Slight improvement (%.0f%%) — keep collecting to confirm impact.","تحسّن طفيف (%.0f%%) — استمر في الجمع لتأكيد الأثر."), Math.abs(pct));
  } else if (pct >= 10.0) {
   verdict = String.format(Locale.US, Lang.pick("Drain rose %.0f%% — may be usage change, or try restoring tweaks.","السحب زاد بـ %.0f%% — قد يكون بسبب تغيّر الاستخدام، أو جرّب استرجاع التعديلات."), pct);
  } else {
   verdict = Lang.pick("Negligible difference so far — review app/network drain or retry.","فرق غير مؤثر حاليًا — راجع استهلاك التطبيقات والشبكة أو أعد التجربة.");
  }
  return new AbResult(appliedAtMs, bc, ac, bAvg, aAvg, pct, verdict, true);
 }

 /**
  * Analyzes overnight / deep-idle periods (screen off, or hours 00:00–06:59 when screen wasn't recorded on).
  */
 static OvernightReport analyzeOvernight(List<Model.Point> rows) {
  if (rows == null || rows.isEmpty()) {
   return new OvernightReport(0, -1, -1, 0, "none", Lang.pick("No sleep/idle samples recorded yet.","لا توجد عينات نوم/سكون مسجّلة بعد."));
  }
  double sum = 0, worst = 0, mins = 0;
  int count = 0;
  for (Model.Point p : rows) {
   if (p == null || !p.isValidSample()) continue;
   boolean nightHour = (p.hour >= 0 && p.hour <= 6);
   boolean idle = (p.screenOn == 0) || (nightHour && p.screenOn != 1);
   if (nightHour && idle) {
    sum += p.rate;
    if (p.rate > worst) worst = p.rate;
    mins += (p.durationMin > 0 ? p.durationMin : 30);
    count++;
   }
  }
  // Fallback: if no nighttime samples yet, use any screen-off samples
  if (count == 0) {
   for (Model.Point p : rows) {
    if (p == null || !p.isValidSample()) continue;
    if (p.screenOn == 0) {
     sum += p.rate;
     if (p.rate > worst) worst = p.rate;
     mins += (p.durationMin > 0 ? p.durationMin : 30);
     count++;
    }
   }
  }
  if (count == 0) {
   return new OvernightReport(0, -1, -1, 0, "none",
    Lang.pick("No screen-off intervals recorded yet — keep learning on overnight.","لم تُسجّل فترات سكون (الشاشة مطفية) بعد — اترك التعلّم يعمل أثناء النوم."));
  }
  double avg = sum / count;
  double hours = mins / 60.0;
  if (avg <= 1.0) {
   return new OvernightReport(count, avg, worst, hours, "excellent",
    String.format(Locale.US, Lang.pick("Overnight idle drain is excellent (%.1f pp/h).","سحب السكون الليلي ممتاز (%.1f نقطة/س)."), avg));
  }
  if (avg <= 2.0) {
   return new OvernightReport(count, avg, worst, hours, "normal",
    String.format(Locale.US, Lang.pick("Overnight idle drain is normal (%.1f pp/h). Disabling background scanning may drop it under 1/hr.","سحب السكون الليلي طبيعي (%.1f نقطة/س). إيقاف الفحص الخلفي قد ينزله أقل من 1/س."), avg));
  }
  return new OvernightReport(count, avg, worst, hours, "high",
   String.format(Locale.US, Lang.pick("High overnight drain (%.1f pp/h — worst interval %.1f/hr). Check apps and Deep Sleep.","استنزاف ليلي مرتفع (%.1f نقطة/س — أعلى فترة %.1f/س). راجع التطبيقات والنوم العميق."), avg, worst));
 }

 static Report analyze(List<Model.Point> rows, int currentHour, double tempC,
                       int thermalStatus, boolean hasFlaggedApps) {
  Report r = new Report();
  if (rows == null || rows.isEmpty()) {
   r.recommendedTips.add("timeout_cap");
   r.recommendedTips.add("wifi_scan_off");
   r.recommendedTips.add("ble_scan_off");
   r.recommendedTips.add("mobile_data_idle_off");
   r.recommendedTips.add("manual_battery_protect");
   r.headline = Lang.pick("Start by enabling core Reddit tips now while the app gathers data to personalize your plan automatically.","ابدأ بتفعيل نصائح Reddit الأساسية الآن بينما يجمع التطبيق قياساتك لتخصيص الخطة تلقائيًا.");
   return r;
  }

  double sonSum = 0, stbSum = 0, wifiSum = 0, cellSum = 0;
  double warmSum = 0, coolSum = 0, savOnSum = 0, savOffSum = 0;
  for (Model.Point p : rows) {
   if (p == null || !p.isValidSample()) continue;
   if (p.screenOn == 1) { sonSum += p.rate; r.screenOnCount++; }
   else if (p.screenOn == 0) { stbSum += p.rate; r.standbyCount++; }

   if (p.netType == 1) { wifiSum += p.rate; r.wifiCount++; }
   else if (p.netType == 2) { cellSum += p.rate; r.cellCount++; }

   if (Double.isFinite(p.tempC)) {
    if (p.tempC >= 36.0) { warmSum += p.rate; r.warmCount++; }
    else { coolSum += p.rate; r.coolCount++; }
   }

   if (p.saver == 1) { savOnSum += p.rate; r.saverOnCount++; }
   else { savOffSum += p.rate; r.saverOffCount++; }
  }

  if (r.screenOnCount > 0) r.screenOnAvg = sonSum / r.screenOnCount;
  if (r.standbyCount > 0) r.standbyAvg = stbSum / r.standbyCount;
  if (r.wifiCount > 0) r.wifiAvg = wifiSum / r.wifiCount;
  if (r.cellCount > 0) r.cellAvg = cellSum / r.cellCount;
  if (r.warmCount > 0) r.warmAvg = warmSum / r.warmCount;
  if (r.coolCount > 0) r.coolAvg = coolSum / r.coolCount;
  if (r.saverOnCount > 0) r.saverOnAvg = savOnSum / r.saverOnCount;
  if (r.saverOffCount > 0) r.saverOffAvg = savOffSum / r.saverOffCount;

  Model.HourlyStats hp = Model.hourlyProfile(rows);
  int hNorm = ((currentHour % 24) + 24) % 24;
  r.currentHourCount = hp.counts[hNorm];
  r.currentHourAvg = hp.avgRates[hNorm];

  for (int h = 0; h < 24; h++) {
   if (hp.counts[h] >= 2 && hp.avgRates[h] > r.peakHourAvg) {
    r.peakHour = h;
    r.peakHourAvg = hp.avgRates[h];
    r.peakHourCount = hp.counts[h];
   }
  }

  r.recommendedTips.add("timeout_cap");
  r.recommendedTips.add("wifi_scan_off");
  r.recommendedTips.add("ble_scan_off");

  double cellPenalty = (r.cellCount >= 2 && r.wifiCount >= 2) ? (r.cellAvg - r.wifiAvg) : 0;
  double heatPenalty = (r.warmCount >= 2 && r.coolCount >= 2) ? (r.warmAvg - r.coolAvg) : 0;
  boolean liveHot = (Double.isFinite(tempC) && tempC >= 37.5) || thermalStatus >= 1;

  if (liveHot || heatPenalty >= 2.0) {
   r.dominantSource = "heat";
   r.recommendedTips.add("samsung_cpu_light");
   r.recommendedTips.add("disable_blurs");
   r.recommendedTips.add("brightness_cap");
   r.recommendedTips.add("manual_5g_4g");
   r.recommendedTips.add("manual_battery_protect");
   r.headline = liveHot
    ? Lang.pick("Temperature is currently high — prioritize lowering CPU/screen load and protecting battery.","درجة الحرارة مرتفعة حاليًا — الأولوية لتخفيف حمل المعالج والشاشة وتفعيل حماية البطارية.")
    : String.format(Locale.US, Lang.pick("Your study shows drain rises %.1f pp/h when temp ≥36°C.","دراستك تظهر أن السحب يزيد بـ %.1f نقطة/س مع الحرارة ≥36°C."), heatPenalty);
  } else if (cellPenalty >= 1.8) {
   r.dominantSource = "cellular";
   r.recommendedTips.add("mobile_data_idle_off");
   r.recommendedTips.add("manual_5g_4g");
   r.recommendedTips.add("manual_nearby_scan");
   r.headline = String.format(Locale.US, Lang.pick("Mobile data drain is %.1f pp/h higher than Wi-Fi (radio gen unobserved) — if using 5G, consider 4G/LTE and disabling mobile data always active.","استهلاكك على بيانات الهاتف أعلى بـ %.1f نقطة/س من Wi-Fi (جيل الشبكة غير مرصود) — إن كنت على 5G فكّر في 4G/LTE وإيقاف بقاء البيانات نشطة."), cellPenalty);
  } else if (r.standbyCount >= 2 && r.standbyAvg >= 2.5) {
   r.dominantSource = "standby";
   r.recommendedTips.add("app_standby_on");
   r.recommendedTips.add("mobile_data_idle_off");
   r.recommendedTips.add("aod_off");
   r.recommendedTips.add("manual_deep_sleep");
   r.recommendedTips.add("manual_print_service");
   r.recommendedTips.add("manual_nearby_scan");
   r.recommendedTips.add("manual_ram_plus");
   r.recommendedTips.add("manual_dev_freezer");
   r.headline = String.format(Locale.US, Lang.pick("Idle/background drain is high (%.1f pp/h) — focus on disabling background scanning and deep-sleeping apps.","سحب السكون/الخلفية مرتفع (%.1f نقطة/س) — ركّز على إيقاف الفحص في الخلفية والنوم العميق للتطبيقات."), r.standbyAvg);
  } else if (r.screenOnCount >= 2 && r.screenOnAvg >= 8.0) {
   r.dominantSource = "screen";
   r.recommendedTips.add("brightness_cap");
   r.recommendedTips.add("anim_half");
   r.recommendedTips.add("disable_blurs");
   r.recommendedTips.add("aod_off");
   r.recommendedTips.add("refresh_60");
   r.recommendedTips.add("manual_dark_mode");
   r.headline = String.format(Locale.US, Lang.pick("Highest drain occurs with screen on (%.1f pp/h) — lower timeout/brightness and enable Dark Mode.","أعلى استهلاك لديك أثناء تشغيل الشاشة (%.1f نقطة/س) — خفّض المهلة والسطوع وفعل الوضع الداكن."), r.screenOnAvg);
  } else {
   r.dominantSource = "balanced";
   r.recommendedTips.add("mobile_data_idle_off");
   r.recommendedTips.add("anim_half");
   r.recommendedTips.add("app_standby_on");
   r.recommendedTips.add("manual_battery_protect");
   r.headline = r.peakHour >= 0 && r.peakHourAvg >= 6.5
    ? String.format(Locale.US, Lang.pick("Overall drain is balanced, though %02d:00 is your peak hour (%.1f pp/h).","استهلاكك متوازن إجمالًا، لكن الساعة %02d:00 هي الأعلى سحبًا (%.1f نقطة/س)."), r.peakHour, r.peakHourAvg)
    : Lang.pick("Drain is balanced — background scan tips and charge limits help extend battery life.","استهلاكك متوازن — تطبيق نصائح المسح الخلفي وحماية الشحن يطيل عمر البطارية.");
  }

  if (hasFlaggedApps) {
   r.recommendedTips.add("manual_deep_sleep");
   r.recommendedTips.add("manual_notifications");
  }
  if (r.saverOnCount >= 2 && r.saverOffCount >= 2 && r.saverOffAvg - r.saverOnAvg >= 1.5) {
   r.recommendedTips.add("auto_battery_saver");
  }
  if (r.peakHour >= 0 && r.peakHourAvg >= 8.0) {
   r.recommendedTips.add("auto_battery_saver");
  }

  r.recommendedTips.add("manual_battery_protect");
  r.recommendedTips.add("manual_dark_mode");
  r.recommendedTips.add("haptic_off");
  r.recommendedTips.add("touch_sounds_off");
  return r;
 }

 static boolean isRecommended(Report r, String tipId) {
  return r != null && r.recommendedTips.contains(tipId);
 }
}
