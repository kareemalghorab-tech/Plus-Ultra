package eg.kareem.pulse;

/**
 * Pure Java AI Battery Autopilot coordinator (Phase 3.0).
 * 4 Autonomy Levels:
 *   0 = Monitoring Only (no changes)
 *   1 = Recommendations (manual confirmation required)
 *   2 = Assisted Optimization (reversible authorized tweaks only)
 *   3 = Autonomous Optimization (bounded management within user policy)
 */
class AutopilotEngine {
 static final int LEVEL_MONITOR = 0;
 static final int LEVEL_RECOMMEND = 1;
 static final int LEVEL_ASSISTED = 2;
 static final int LEVEL_AUTONOMOUS = 3;

 static class Plan {
  final int level;
  final int recommendedMode;
  final boolean canAutoApply;
  final boolean canAutoRestrictApps;
  final boolean allowAggressiveIdle;
  final boolean emergencyStopped;
  final String context;
  final String reasonAr;

  Plan(int level, int recommendedMode, boolean canAutoApply, boolean emergencyStopped,
       String context, String reasonAr) {
   this(level, recommendedMode, canAutoApply, false, false, emergencyStopped, context, reasonAr);
  }

  Plan(int level, int recommendedMode, boolean canAutoApply, boolean canAutoRestrictApps,
       boolean allowAggressiveIdle, boolean emergencyStopped,
       String context, String reasonAr) {
   this.level = level;
   this.recommendedMode = recommendedMode;
   this.canAutoApply = canAutoApply;
   this.canAutoRestrictApps = canAutoRestrictApps;
   this.allowAggressiveIdle = allowAggressiveIdle;
   this.emergencyStopped = emergencyStopped;
   this.context = context;
   this.reasonAr = reasonAr;
  }
 }

 static Plan decide(int autonomyLevel, boolean emergencyStop, boolean modeLocked, int currentMode,
                    String context, BatteryBudget.Forecast budget, ScreenOffOptimizer.Decision offDec,
                    int batteryLevel, boolean charging) {
  if (emergencyStop) {
   return new Plan(LEVEL_MONITOR, PowerMode.PERFORMANCE, false, false, false, true, context,
    Lang.pick("Emergency Stop active — no automatic changes.","تم تفعيل زر الإيقاف الطارئ — لا توجد تغييرات تلقائية."));
  }
  if (charging) {
   return new Plan(autonomyLevel, PowerMode.DYNAMIC, false, false, false, false, context,
    Lang.pick("Charging — settings restored to normal.","الهاتف على الشاحن — الإعدادات مسترجعة للوضع الطبيعي."));
  }
  int targetMode = currentMode;
  String reason;
  if (modeLocked) {
   reason = Lang.pick("Mode manually locked by user.","الوضع مقفل يدويًا بواسطة المستخدم.");
  } else if (batteryLevel >= 0 && batteryLevel <= 15) {
   targetMode = PowerMode.EXTREME;
   reason = Lang.pick("Battery ≤ 15% — emergency protection.","البطارية ≤ 15% — حماية طارئة.");
  } else if (ContextEngine.CTX_SLEEP.equals(context)) {
   targetMode = PowerMode.ADAPTIVE_IDLE;
   reason = Lang.pick("Sleep context — Adaptive Idle to reduce screen-off drain.","سياق نوم — Adaptive Idle لخفض استنزاف إغلاق الشاشة.");
  } else if (ContextEngine.CTX_IDLE.equals(context) && offDec != null && ScreenOffOptimizer.STAGE_APPLY.equals(offDec.stage)) {
   targetMode = PowerMode.ADAPTIVE_IDLE;
   reason = offDec.reasonAr;
  } else if (ContextEngine.CTX_COMMUTE.equals(context)) {
   targetMode = PowerMode.COMMUTE;
   reason = Lang.pick("Commute/cellular context — cutting radio drain with 120Hz.","سياق مواصلات/شبكة خلوية — تقليل سحب الراديو مع 120Hz.");
  } else if (budget != null && budget.pressureHigh) {
   targetMode = PowerMode.ULTRA_120HZ;
   reason = budget.summaryAr;
  } else if (ContextEngine.CTX_WORK.equals(context)) {
   targetMode = PowerMode.WORK;
   reason = Lang.pick("Work context — stable balance with 120Hz.","سياق عمل — توازن مستقر مع 120Hz.");
  } else {
   targetMode = PowerMode.ULTRA_120HZ;
   reason = Lang.pick("Default smart mode preserving adaptive 120Hz.","الوضع الافتراضي الذكي مع الحفاظ على 120Hz التكيّفي.");
  }

  boolean canApply = !modeLocked && (autonomyLevel == LEVEL_ASSISTED || autonomyLevel == LEVEL_AUTONOMOUS);
  // Strict L2 vs L3 separation: only Level 3 may propose aggressive idle / app-control actions
  // (still gated per-app by AppControlEngine explicit opt-in & verified evidence).
  boolean allowAggressive = !modeLocked && autonomyLevel == LEVEL_AUTONOMOUS;
  boolean canRestrictApps = !modeLocked && autonomyLevel == LEVEL_AUTONOMOUS;
  return new Plan(autonomyLevel, targetMode, canApply, canRestrictApps, allowAggressive, false, context, reason);
 }

 static String levelLabelAr(int level) {
  if (level == LEVEL_AUTONOMOUS) return Lang.pick("Level 3: Restricted (strong opt-in + repeat evidence)","المستوى 3: تحكم مشدد (موافقة منفصلة + أدلة متكررة)");
  if (level == LEVEL_ASSISTED) return Lang.pick("Level 2: Assisted (reversible authorized tweaks)","المستوى 2: تحسين بمساعدة (مصرح وقابل للاسترجاع)");
  if (level == LEVEL_RECOMMEND) return Lang.pick("Level 1: Recommendations only (default)","المستوى 1: توصيات فقط (الافتراضي)");
  return Lang.pick("Level 0: Monitor only (no changes)","المستوى 0: مراقبة فقط (بدون تعديل)");
 }
}
