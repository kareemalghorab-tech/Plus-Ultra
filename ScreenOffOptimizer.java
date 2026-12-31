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

 static final long MAX_NAV_GUARD_MS = 8L * 3_600_000L;

 static long computeNavGuardExpiry(long nowWallMs, long durationMs) {
  if (nowWallMs <= 0L || durationMs <= 0L) return 0L;
  long clamped = Math.min(durationMs, MAX_NAV_GUARD_MS);
  return nowWallMs + clamped;
 }

 static boolean isNavGuardActive(long untilWallMs, long nowWallMs) {
  return untilWallMs > 0L && nowWallMs > 0L
   && nowWallMs < untilWallMs
   && (untilWallMs - nowWallMs) <= MAX_NAV_GUARD_MS;
 }

 static long navGuardRemainingMin(long untilWallMs, long nowWallMs) {
  if (!isNavGuardActive(untilWallMs, nowWallMs)) return 0L;
  return Math.max(1L, ((untilWallMs - nowWallMs) + 59_999L) / 60_000L);
 }

 static boolean isIdleGuardActive(boolean activeCall, boolean activeMedia, boolean activeNav, boolean audioUnavailable) {
  return activeCall || activeMedia || activeNav || audioUnavailable;
 }

 static String activeGuardReason(boolean activeCall, boolean activeMedia, boolean activeNav, boolean audioUnavailable) {
  if (activeCall) return Lang.pick("Active call — pausing idle restrictions.","مكالمة نشطة — إيقاف قيود الخمول مؤقتًا.");
  if (activeNav) return Lang.pick("Active/manual navigation guard — pausing idle restrictions.","حارس الملاحة النشط/اليدوي — إيقاف قيود الخمول مؤقتًا.");
  if (activeMedia) return Lang.pick("Active media playback — pausing idle restrictions.","تشغيل وسائط نشط — إيقاف قيود الخمول مؤقتًا.");
  if (audioUnavailable) return Lang.pick("Audio state unavailable — pausing idle restrictions safely.","حالة الصوت غير متاحة — إيقاف قيود الخمول احتياطيًا.");
  return "";
 }

 static Decision step(boolean screenOn, boolean charging, boolean activeCall,
                      boolean activeMediaOrNav, long offDurationMs, double offRatePctHr,
                      int eligibleBgApps, boolean autoAllowed) {
  return step(screenOn, charging, activeCall, activeMediaOrNav, false,
   offDurationMs, offRatePctHr, eligibleBgApps, autoAllowed);
 }

 static Decision step(boolean screenOn, boolean charging, boolean activeCall,
                      boolean activeMedia, boolean activeNav, long offDurationMs,
                      double offRatePctHr, int eligibleBgApps, boolean autoAllowed) {
  if (screenOn || charging) {
   return new Decision(STAGE_RESTORE, false, screenOn ? Lang.pick("Screen on — restoring temporary settings.","الشاشة مفتوحة — استرجاع الإعدادات المؤقتة.") : Lang.pick("Phone charging — restoring.","الهاتف على الشاحن — استرجاع."));
  }
  if (activeCall || activeMedia || activeNav) {
   return new Decision(STAGE_OBSERVE, false, activeGuardReason(activeCall, activeMedia, activeNav, false));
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

 /**
  * Phase 3C informational baseline-aware screen-off check.
  * Never triggers automatic actions — uses personalized median/MAD instead of fixed 1.2%/hr.
  */
 static Decision stepWithBaseline(boolean screenOn, boolean charging, boolean activeCall,
                                  boolean activeMediaOrNav, long offDurationMs,
                                  DrainAnomalyEngine.Result anomaly) {
  return stepWithBaseline(screenOn, charging, activeCall, activeMediaOrNav, false, offDurationMs, anomaly);
 }

 static Decision stepWithBaseline(boolean screenOn, boolean charging, boolean activeCall,
                                  boolean activeMedia, boolean activeNav, long offDurationMs,
                                  DrainAnomalyEngine.Result anomaly) {
  if (screenOn || charging) {
   return new Decision(STAGE_RESTORE, false, screenOn
    ? Lang.pick("Screen on — idle diagnostics paused.","الشاشة مفتوحة — توقف تشخيص الخمول.")
    : Lang.pick("Phone charging — idle diagnostics paused.","الهاتف على الشاحن — توقف تشخيص الخمول."));
  }
  if (activeCall || activeMedia || activeNav) {
   return new Decision(STAGE_OBSERVE, false, activeGuardReason(activeCall, activeMedia, activeNav, false));
  }
  if (offDurationMs < 10 * 60000L) {
   return new Decision(STAGE_OBSERVE, false, Lang.pick("Screen just turned off — observing only.","بداية إغلاق الشاشة — مراقبة فقط."));
  }
  if (anomaly == null || DrainAnomalyEngine.STATUS_INSUFFICIENT.equals(anomaly.status)
      || DrainAnomalyEngine.STATUS_EXCLUDED.equals(anomaly.status)) {
   return new Decision(STAGE_OBSERVE, false, anomaly != null ? anomaly.message
    : Lang.pick("Insufficient comparable idle history — continuing observation.","تاريخ خمول مقارن غير كافٍ — استمرار المراقبة."));
  }
  if (DrainAnomalyEngine.STATUS_NORMAL.equals(anomaly.status)) {
   return new Decision(STAGE_EVALUATE, false, anomaly.message);
  }
  // Informational only: never allowApply = true from anomaly detection alone.
  return new Decision(STAGE_DIAGNOSE, false, anomaly.message + " (" + anomaly.uncertaintyNote + ")");
 }
}
