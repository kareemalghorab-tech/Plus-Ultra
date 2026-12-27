package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java transparent multi-signal background application scoring engine (Phase 2.5).
 * NEVER restricts UID 0, shared UID groups (e.g. Samsung AASA +13), zero/unknown mAh apps,
 * or cumulative-only high-usage apps (e.g. Samsung Health 162 mAh without background proof).
 */
class AppScorer {
 static class AppScore {
  final String pkg;
  final int impactScore;      // 0..100
  final int backgroundScore;  // 0..100
  final String recommendation; // "none", "monitor", "rare", "restricted"
  final String confidence;     // "high", "moderate", "low", "none"
  final String reasonAr;
  final String sideEffectAr;
  final boolean eligible;

  AppScore(String pkg, int impactScore, int backgroundScore, String recommendation,
           String confidence, String reasonAr, String sideEffectAr, boolean eligible) {
   this.pkg = pkg;
   this.impactScore = impactScore;
   this.backgroundScore = backgroundScore;
   this.recommendation = recommendation;
   this.confidence = confidence;
   this.reasonAr = reasonAr;
   this.sideEffectAr = sideEffectAr;
   this.eligible = eligible;
  }
 }

 static AppScore score(BatteryStatsParser.AppDrain ad, Review.Record rev, long fgMs7d,
                       Map<String, String> policies, Set<String> wlAdded, Set<String> wlRemoved) {
  if (ad == null) return new AppScore("", 0, 0, "none", "none", Lang.pick("Data unavailable","بيانات غير متاحة"), "", false);

  // Hard guard 1: shared UID groups & non-restrictable system/root UIDs (e.g. UID 0, AASA +13)
  if (!ad.restrictable || ad.sharedUid) {
   return new AppScore(ad.label, 0, 0, "monitor", "none",
    ad.limitationNote.isEmpty() ? Lang.pick("Shared UID group or system service — never auto-restricted.","مجموعة UID مشتركة أو خدمة نظام — لا يُقيّد تلقائيًا.") : ad.limitationNote,
    "", false);
  }
  String pkg = ad.packages.isEmpty() ? ad.label : ad.packages.get(0);
  if (!AppPolicy.canAutoRestrict(pkg, policies, wlAdded, wlRemoved)) {
   return new AppScore(pkg, 0, 0, "none", "high", Lang.pick("Protected by user policy or core system rule.","محمي بسياسة المستخدم أو النظام الأساسي."), "", false);
  }
  // Hard guard 2: zero or unknown mAh with no wakelock/alarm evidence
  boolean noEvidence = (ad.mah <= 0) && ad.wakelockMs < 60000L && ad.alarmWakeups < 10 && (rev == null || !rev.flag());
  if (noEvidence) {
   return new AppScore(pkg, 0, 0, "none", "none", Lang.pick("Insufficient background drain evidence.","لا توجد أدلة استنزاف خلفية كافية."), "", false);
  }

  // Multi-signal background score (distinct from active foreground use!)
  int bg = 0;
  int impact = 0;
  int signals = 0;
  StringBuilder why = new StringBuilder();

  if (ad.wakelockMs >= 10 * 60000L) { bg += 30; signals++; why.append("Wakelock ").append(Math.round(ad.wakelockMs / 60000.0)).append(Lang.pick(" min"," د")); }
  else if (ad.wakelockMs >= 3 * 60000L) { bg += 12; }

  if (ad.alarmWakeups >= 40) { bg += 25; signals++; if (why.length() > 0) why.append(" + "); why.append(ad.alarmWakeups).append(Lang.pick(" alarms"," تنبيه")); }
  if (ad.jobCount >= 30) { bg += 15; signals++; if (why.length() > 0) why.append(" + "); why.append(ad.jobCount).append(Lang.pick(" background job"," وظيفة خلفية")); }
  if (ad.mobileRadioMs >= 10 * 60000L) { bg += 15; signals++; if (why.length() > 0) why.append(" + "); why.append(Lang.pick("Active mobile radio","راديو خلوي نشط")); }

  boolean repeatReview = rev != null && rev.flag();
  if (repeatReview) { bg += 25; signals++; if (why.length() > 0) why.append(" + "); why.append(Lang.pick("Repeated high drain","تكرار السحب العالي")); }

  boolean lowFg = fgMs7d >= 0 && fgMs7d < 2 * 60000L;
  boolean heavyFg = (fgMs7d >= 30 * 60000L) || (ad.fgMs >= 20 * 60000L);
  if (lowFg && (ad.mah >= 25 || ad.wakelockMs >= 3 * 60000L)) {
   bg += 20; signals++;
   if (why.length() > 0) why.append(" + ");
   why.append(Lang.pick("Background activity despite low foreground use","نشاط خلفية رغم قلة الاستخدام الأمامي"));
  }
  if (ad.mah > 0) impact = (int) Math.min(100, Math.round(ad.mah / 3.0));
  if (heavyFg && signals == 0) {
   // User actively uses this app (e.g. heavy foreground use) — do not penalize!
   return new AppScore(pkg, impact, 0, "monitor", "low",
    Lang.pick("Drain from active foreground use without repeated background drain evidence.","استهلاك ناتج عن استخدام أمامي نشط بدون أدلة استنزاف خلفية متكررة."), "", false);
  }
  // Never restrict based solely on cumulative mAh value (e.g. Samsung Health 162 mAh alone!)
  if (signals < 1 || (signals == 1 && ad.mah > 0 && ad.wakelockMs < 3 * 60000L && ad.alarmWakeups < 40 && !repeatReview && !lowFg)) {
   return new AppScore(pkg, impact, bg, "monitor", "low",
    Lang.pick("Cumulative value only — not enough alone to auto-restrict.","قيمة تراكمية فقط — لا تكفي وحدها لتقييد التطبيق تلقائيًا."), Lang.pick("Monitor only to avoid breaking sync or notifications.","مراقبة فقط لتجنب تعطيل المزامنة أو الإشعارات."), false);
  }

  bg = Math.min(100, bg);
  String rec = (signals >= 2 && bg >= 50) ? "restricted" : "rare";
  String conf = signals >= 3 ? "high" : (signals == 2 ? "moderate" : "low");
  return new AppScore(pkg, impact, bg, rec, conf, why.toString(),
   Lang.pick("May delay background notifications or sync for this app (instantly reversible).","قد يؤخر الإشعارات أو المزامنة في الخلفية لهذا التطبيق (قابل للاسترجاع الفوري)."), true);
 }
}
