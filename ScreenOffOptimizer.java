package eg.kareem.pulse;

/**
 * Pure Java 5-stage Screen-Off Optimization state machine (Phase 2.5):
 * OBSERVE -> DIAGNOSE -> APPLY -> EVALUATE -> RESTORE.
 * Respects calls, audio playback, navigation, downloads, and charging.
 */
class ScreenOffOptimizer {
 static final String STAGE_OBSERVE = "observe";
 static final String STAGE_DIAGNOSE = "diagnose";
 static final String STAGE_APPLY = "apply";
 static final String STAGE_EVALUATE = "evaluate";
 static final String STAGE_RESTORE = "restore";

 static class Decision {
  final String stage;
  final boolean allowApply;
  final String reasonAr;

  Decision(String stage, boolean allowApply, String reasonAr) {
   this.stage = stage;
   this.allowApply = allowApply;
   this.reasonAr = reasonAr;
  }
 }

 static Decision step(boolean screenOn, boolean charging, boolean activeCall,
                      boolean activeMediaOrNav, long offDurationMs, double offRatePctHr,
                      int eligibleBgApps, boolean autoAllowed) {
  if (screenOn || charging) {
   return new Decision(STAGE_RESTORE, false, screenOn ? Lang.pick("Screen on — restoring temporary settings.","الشاشة مفتوحة — استرجاع الإعدادات المؤقتة.") : Lang.pick("Phone charging — restoring.","الهاتف على الشاحن — استرجاع."));
  }
  if (activeCall || activeMediaOrNav) {
   return new Decision(STAGE_OBSERVE, false, Lang.pick("Active call or media/nav — not interrupting background.","مكالمة أو وسائط/ملاحة نشطة — عدم مقاطعة الخلفية."));
  }
  if (offDurationMs < 10 * 60000L) {
   return new Decision(STAGE_OBSERVE, false, Lang.pick("Screen just turned off — observing only.","بداية إغلاق الشاشة — مرحلة المراقبة فقط."));
  }
  if (offRatePctHr < 0 || (offRatePctHr <= 0.6 && eligibleBgApps == 0)) {
   return new Decision(STAGE_EVALUATE, false, Lang.pick("Good sleep efficiency or incomplete data — continuing measurement.","كفاءة السكون جيدة أو البيانات غير مكتملة — استمرار القياس."));
  }
  if (offRatePctHr >= 1.2 && eligibleBgApps > 0) {
   if (autoAllowed) {
    return new Decision(STAGE_APPLY, true, Lang.pick("High screen-off drain with background evidence — applying reversible temporary tweak.","سحب إغلاق شاشة مرتفع مع أدلة خلفية — تطبيق تحسين مؤقت قابل للاسترجاع."));
   }
   return new Decision(STAGE_DIAGNOSE, false, Lang.pick("Background drain detected while screen off (awaiting user approval).","تم رصد استنزاف خلفية أثناء إغلاق الشاشة (بانتظار موافقة المستخدم)."));
  }
  return new Decision(STAGE_DIAGNOSE, false, Lang.pick("Diagnostic stage — check Wakelocks and BatteryStats reports.","مرحلة التشخيص — راقب Wakelocks وتقارير BatteryStats."));
 }
}
