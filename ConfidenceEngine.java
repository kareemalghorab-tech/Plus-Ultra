package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java independent Confidence & Data Quality Engine (Phase 2.3).
 * Replaces the single global badge with 10 separate honest confidence metrics
 * and explains exactly how much more data is needed.
 */
class ConfidenceEngine {
 static final String INSUFFICIENT = "insufficient";
 static final String VERY_LOW = "very_low";
 static final String LOW = "low";
 static final String MODERATE = "moderate";
 static final String HIGH = "high";

 static class Score {
  final String level;
  final int scorePct; // 0..100
  final String reasonAr;

  Score(String level, int scorePct, String reasonAr) {
   this.level = level;
   this.scorePct = Math.max(0, Math.min(100, scorePct));
   this.reasonAr = reasonAr;
  }
 }

 static class Matrix {
  final Score overallDrain;
  final Score screenOnDrain;
  final Score screenOffDrain;
  final Score appAttribution;
  final Score network;
  final Score capacity;
  final Score deepSleep;
  final Score savings;
  final Score ml;
  final Score experiments;

  Matrix(Score overallDrain, Score screenOnDrain, Score screenOffDrain, Score appAttribution,
         Score network, Score capacity, Score deepSleep, Score savings, Score ml, Score experiments) {
   this.overallDrain = overallDrain;
   this.screenOnDrain = screenOnDrain;
   this.screenOffDrain = screenOffDrain;
   this.appAttribution = appAttribution;
   this.network = network;
   this.capacity = capacity;
   this.deepSleep = deepSleep;
   this.savings = savings;
   this.ml = ml;
   this.experiments = experiments;
  }
 }

 static Matrix evaluate(IntervalEngine.Summary sum, BatteryStatsParser.Report bs,
                        int validChargeSessions, int mlTests, int completedExps,
                        int savingsMinSamples) {
  return evaluateWithForecast(sum, bs, validChargeSessions, mlTests, completedExps, savingsMinSamples, -1.0, 0);
 }

 static Matrix evaluateWithForecast(IntervalEngine.Summary sum, BatteryStatsParser.Report bs,
                                    int validChargeSessions, int mlTests, int completedExps,
                                    int savingsMinSamples, double forecastCoveragePct, int liveEvalCount) {
  int onSamples = sum.screenOnSamples >= 0 ? sum.screenOnSamples : countApprox(sum.screenOnMin);
  int offSamples = sum.screenOffSamples >= 0 ? sum.screenOffSamples : countApprox(sum.screenOffMin);
  int netSamples = sum.networkSamples >= 0 ? sum.networkSamples : countApprox(sum.wifiMin + sum.cellMin);

  Score ov = scoreByDuration(sum.totalSamples, sum.totalMin, 4, 180, 12, 480, 30, 1200, Lang.pick("Overall drain","الاستهلاك العام"));
  Score on = scoreByDuration(onSamples, sum.screenOnMin, 2, 60, 5, 180, 12, 420, Lang.pick("Screen on","شاشة مفتوحة"));
  Score off = scoreByDuration(offSamples, sum.screenOffMin, 2, 120, 6, 360, 15, 720, Lang.pick("Screen off","شاشة مغلقة"));

  int sharedCnt = 0;
  int zeroCnt = 0;
  if (bs != null) {
   for (BatteryStatsParser.AppDrain a : bs.topApps) {
    if (a.sharedUid) sharedCnt++;
    if (a.mah <= 0) zeroCnt++;
   }
  }
  Score app = (bs == null || !bs.hasData())
   ? new Score(INSUFFICIENT, 0, Lang.pick("BatteryStats has not been scanned yet.","لم يتم فحص BatteryStats بعد."))
   : (sharedCnt > 0 || zeroCnt > 2
     ? new Score(LOW, 35, Lang.pick("Shared UID groups or unavailable/zero values detected.","توجد مجموعات UID مشتركة أو قيم غير متاحة/صفرية."))
     : new Score(MODERATE, 72, Lang.pick("UID attribution is relatively clear (estimated values, not direct per-app measurements).","توزيع UID واضح نسبيًا (قيم تقديرية وليست قياسًا مباشرًا لكل تطبيق).")));

  Score net = scoreByDuration(netSamples, sum.wifiMin + sum.cellMin, 2, 90, 6, 300, 15, 720, Lang.pick("Network","الشبكة"));

  Score cap = validChargeSessions >= 8 ? new Score(HIGH, 88, validChargeSessions + Lang.pick(" valid charge sessions."," جلسات شحن صالحة."))
   : (validChargeSessions >= 4 ? new Score(MODERATE, 64, Lang.pick("Need ","نحتاج ") + (8 - validChargeSessions) + Lang.pick(" more charge sessions for high confidence."," جلسات شحن إضافية لثقة عالية."))
   : (validChargeSessions >= 2 ? new Score(LOW, 35, Lang.pick("Only 2 sessions — insufficient for a final battery health verdict.","جلستان فقط — غير كافية لحكم نهائي على صحة البطارية."))
   : new Score(INSUFFICIENT, 10, Lang.pick("Need valid charge sessions (≥20% rise per session).","نحتاج جلسات شحن صالحة (≥20% ارتفاع لكل جلسة)."))));

  Score ds = (bs != null && bs.deepSleepPct >= 0)
   ? (bs.realtimeMs >= 4 * 3600000L ? new Score(HIGH, 85, Lang.pick("Measured from dumpsys batterystats (≥4 hr).","مقاس من dumpsys batterystats (≥4 ساعات)."))
     : new Score(MODERATE, 55, Lang.pick("Measurement window is short (<4 hr).","نافذة القياس قصيرة (<4 ساعات).")))
   : new Score(INSUFFICIENT, 0, Lang.pick("Scan BatteryStats to measure deep sleep.","افحص BatteryStats لقياس السكون العميق."));

  Score sav = savingsMinSamples >= 20 ? new Score(HIGH, 85, savingsMinSamples + Lang.pick(" before/after samples."," عينة قبل/بعد."))
   : (savingsMinSamples >= 10 ? new Score(MODERATE, 62, savingsMinSamples + Lang.pick(" before/after samples."," عينة قبل/بعد."))
   : (savingsMinSamples >= 4 ? new Score(LOW, 32, Lang.pick("Small sample — estimate is preliminary only.","عينة صغيرة — التقدير مبدئي فقط."))
   : new Score(INSUFFICIENT, 5, Lang.pick("Need ≥4 samples before and 4 after optimization.","تحتاج ≥4 عينات قبل التحسين و4 بعده."))));

  String covNote = (forecastCoveragePct >= 0 && liveEvalCount >= 5)
   ? String.format(Locale.US, Lang.pick(" (%.0f%% 80%%-band coverage, %d live)"," (تغطية %.0f%%، %d حي)"), forecastCoveragePct, liveEvalCount)
   : "";
  boolean wellCalibrated = forecastCoveragePct < 0 || liveEvalCount < 5 || (forecastCoveragePct >= 65.0 && forecastCoveragePct <= 95.0);
  Score ml = (mlTests >= 25 && wellCalibrated)
   ? new Score(HIGH, 82, mlTests + Lang.pick(" chronological walk-forward tests"," اختبار تحقق زمني") + covNote + ".")
   : (mlTests >= 12 ? new Score(MODERATE, 60, mlTests + Lang.pick(" validation tests"," اختبار تحقق") + covNote + ".")
   : (mlTests >= 5 ? new Score(LOW, 30, Lang.pick("Limited training data.","بيانات تدريب محدودة."))
   : new Score(INSUFFICIENT, 5, Lang.pick("Need ≥12 sequential samples to run ML reliably.","تحتاج ≥12 عينة متتابعة لتشغيل ML بثقة."))));

  Score exp = completedExps >= 4 ? new Score(MODERATE, 70, completedExps + Lang.pick(" completed experiments."," تجارب مكتملة."))
   : (completedExps >= 1 ? new Score(LOW, 35, completedExps + Lang.pick(" completed experiment."," تجربة مكتملة."))
   : new Score(INSUFFICIENT, 0, Lang.pick("No automatic experiments completed yet.","لم تكتمل أي تجربة تلقائية بعد.")));

  return new Matrix(ov, on, off, app, net, cap, ds, sav, ml, exp);
 }

 private static int countApprox(int minutes) {
  return minutes <= 0 ? 0 : Math.max(1, minutes / 35);
 }

 private static Score scoreByDuration(int samples, int minutes, int lowS, int lowM, int modS, int modM, int hiS, int hiM, String label) {
  if (minutes <= 0 || samples <= 0) return new Score(INSUFFICIENT, 0, label + Lang.pick(": no data.",": لا توجد بيانات."));
  if (samples >= hiS && minutes >= hiM) return new Score(HIGH, 90, label + ": " + minutes + Lang.pick(" min ("," د (") + samples + Lang.pick(" intervals)."," فترة)."));
  if (samples >= modS && minutes >= modM) return new Score(MODERATE, 68, label + ": " + minutes + Lang.pick(" min — need "," د — تحتاج ") + Math.max(0, hiM - minutes) + Lang.pick(" more min for high confidence."," د إضافية لثقة عالية."));
  if (samples >= lowS && minutes >= lowM) return new Score(LOW, 40, label + ": " + minutes + Lang.pick(" min — limited sample."," د — عينة محدودة."));
  return new Score(VERY_LOW, 18, label + ": " + minutes + Lang.pick(" min only — insufficient for automatic decisions."," د فقط — غير كافية لقرارات تلقائية."));
 }

 static String labelAr(String level) {
  if (HIGH.equals(level)) return Lang.pick("High","عالية");
  if (MODERATE.equals(level)) return Lang.pick("Medium","متوسطة");
  if (LOW.equals(level)) return Lang.pick("Low","منخفضة");
  if (VERY_LOW.equals(level)) return Lang.pick("Very low","منخفضة جدًا");
  return Lang.pick("Insufficient","غير كافية");
 }
}
