package eg.kareem.pulse;

/**
 * Pure Java definitions for all 13 Plus Ultra 3.0 operating modes.
 * Adds Mode 11: AI Autopilot and Mode 12: Adaptive Idle.
 * Ultra Battery 120Hz v2 preserves adaptive 120Hz, animations, resolution, camera, and touch.
 */
class PowerMode {
 static final int PERFORMANCE = 0;
 static final int SMART_AI = 1;
 static final int WORK = 2;
 static final int SLEEP = 3;
 static final int NIGHT = 3;
 static final int EXTREME = 4;
 static final int GAMING = 5;
 static final int POCKET = 6;
 static final int COMMUTE = 7;
 static final int DYNAMIC = 8;
 static final int PREDICTIVE = 9;
 static final int ULTRA_120HZ = 10;
 static final int AI_AUTOPILOT = 11;
 static final int ADAPTIVE_IDLE = 12;

 static final int[] ALL = {
  AI_AUTOPILOT, ULTRA_120HZ, ADAPTIVE_IDLE, DYNAMIC, SMART_AI,
  PREDICTIVE, COMMUTE, POCKET, NIGHT, WORK, GAMING, PERFORMANCE, EXTREME
 };

 static class Profile {
  final int id;
  final String label;
  final String desc;
  final boolean keep120Hz;
  final boolean autoRestrictApps;
  final int maxRestrictLevel; // 0 none, 1 rare, 2 restricted
  final boolean allowAutoLowPower;
  final boolean allowPauseSync;
  final boolean enforceScreenCaps;
  final boolean preserveAnimations;
  final int tier1TimeoutMs;
  final int tier2TimeoutMs;
  final float tier1BrightScale;
  final float tier2BrightScale;

  Profile(int id, String label, String desc, boolean keep120Hz,
          boolean autoRestrictApps, int maxRestrictLevel,
          boolean allowAutoLowPower, boolean allowPauseSync, boolean enforceScreenCaps,
          boolean preserveAnimations,
          int tier1TimeoutMs, int tier2TimeoutMs, float tier1BrightScale, float tier2BrightScale) {
   this.id = id;
   this.label = label;
   this.desc = desc;
   this.keep120Hz = keep120Hz;
   this.autoRestrictApps = autoRestrictApps;
   this.maxRestrictLevel = maxRestrictLevel;
   this.allowAutoLowPower = allowAutoLowPower;
   this.allowPauseSync = allowPauseSync;
   this.enforceScreenCaps = enforceScreenCaps;
   this.preserveAnimations = preserveAnimations;
   this.tier1TimeoutMs = tier1TimeoutMs;
   this.tier2TimeoutMs = tier2TimeoutMs;
   this.tier1BrightScale = tier1BrightScale;
   this.tier2BrightScale = tier2BrightScale;
  }
 }

 static Profile of(int mode) {
  switch (mode) {
   case PERFORMANCE:
    return new Profile(PERFORMANCE, "Performance",
     Lang.pick("Maximum smoothness & performance with no brightness, timeout, or app limits (120Hz kept).","أقصى سلاسة وأداء بدون تقييد للسطوع أو المهلة أو التطبيقات (120Hz محفوظ)."),
     true, false, 0, false, false, false, true, 60000, 60000, 1.0f, 1.0f);
   case WORK:
    return new Profile(WORK, "Work",
     Lang.pick("Balanced saving during work (Sat–Thu) while keeping 120Hz.","توفير متوازن أثناء العمل (السبت–الخميس) مع حماية 120Hz."),
     true, true, 1, false, false, true, true, 30000, 20000, 0.85f, 0.78f);
   case SLEEP:
    return new Profile(SLEEP, "Night",
     Lang.pick("Night mode: cuts non-essential background drain and takes a sleep snapshot (auto-exits in daytime use).","وضع الليل: تقليل استنزاف الخلفية غير المهمة وأخذ لقطة نوم (يخرج تلقائيًا عند الاستخدام النهاري)."),
     true, true, 2, false, true, true, true, 15000, 15000, 0.75f, 0.65f);
   case POCKET:
    return new Profile(POCKET, "Pocket",
     Lang.pick("Pocket mode: tightens saving while screen is off and restores smoothness when unlocked.","وضع الجيب: يشدد التوفير أثناء إغلاق الشاشة ويسترجع السلاسة فور فتح الهاتف."),
     true, true, 2, false, false, true, true, 15000, 15000, 0.80f, 0.70f);
   case COMMUTE:
    return new Profile(COMMUTE, "Commute",
     Lang.pick("Commute & weak-signal mode: reduces cellular modem drain without interrupting calls or navigation.","وضع المواصلات وضعف الشبكة: يقلل استنزاف المودم الخلوي دون مقاطعة المكالمات أو الملاحة."),
     true, true, 2, false, true, true, true, 20000, 15000, 0.80f, 0.72f);
   case DYNAMIC:
    return new Profile(DYNAMIC, "Dynamic",
     Lang.pick("Dynamic balance of heat, performance, and battery while keeping 120Hz.","توازن ديناميكي بين الحرارة والأداء والبطارية مع الحفاظ على 120Hz."),
     true, true, 2, false, false, true, true, 30000, 15000, 0.88f, 0.72f);
   case PREDICTIVE:
    return new Profile(PREDICTIVE, "Predictive",
     Lang.pick("Predictive saving: starts before battery drops based on budget and ML forecasts.","توفير استباقي: يبدأ قبل انخفاض البطارية بناءً على ميزانية البطارية وتوقعات ML."),
     true, true, 2, false, true, true, true, 25000, 15000, 0.82f, 0.70f);
   case ULTRA_120HZ:
    return new Profile(ULTRA_120HZ, "Ultra Battery 120Hz",
     Lang.pick("Ultra Battery 120Hz v2: maximum efficiency with adaptive 120Hz, animations, resolution, and camera without forcing 60Hz.","Ultra Battery 120Hz v2: أقصى كفاءة مع 120Hz التكيّفي والأنيميشن والدقة والكاميرا دون تفعيل 60Hz."),
     true, true, 2, false, true, true, true, 20000, 15000, 0.82f, 0.70f);
   case AI_AUTOPILOT:
    return new Profile(AI_AUTOPILOT, "AI Autopilot",
     Lang.pick("AI Autopilot: coordinates measurement, local learning, context, battery budget, and experiments within your permissions.","الطيار الآلي الذكي: ينسّق القياس والتعلّم المحلي والسياق وميزانية البطارية والتجارب ضمن صلاحياتك فقط."),
     true, true, 2, false, true, true, true, 25000, 15000, 0.84f, 0.70f);
   case ADAPTIVE_IDLE:
    return new Profile(ADAPTIVE_IDLE, "Adaptive Idle",
     Lang.pick("Adaptive Idle: focuses on cutting screen-off drain and boosting Deep Sleep with normal 120Hz in use.","سكون تكيّفي ذكي: يركز بالكامل على خفض استنزاف إغلاق الشاشة ورفع كفاءة Deep Sleep مع 120Hz طبيعي عند الاستخدام."),
     true, true, 2, false, true, true, true, 20000, 15000, 0.86f, 0.74f);
   case EXTREME:
    return new Profile(EXTREME, "Extreme",
     Lang.pick("Extreme emergency saving when low: 15s timeout, lower brightness, system saver & sync pause (may lower refresh rate).","أقصى توفير للطوارئ عند انخفاض الشحن: مهلة 15ث، خفض السطوع، توفير النظام والمزامنة (قد يخفض التردد)."),
     false, true, 2, true, true, true, false, 15000, 15000, 0.70f, 0.65f);
   case GAMING:
    return new Profile(GAMING, "Gaming",
     Lang.pick("Reduces background app activity while gaming while keeping full 120Hz, brightness, and performance.","تقليل نشاط التطبيقات في الخلفية أثناء اللعب مع الحفاظ على 120Hz والسطوع والأداء الكامل."),
     true, true, 1, false, false, false, true, 60000, 60000, 1.0f, 1.0f);
   case SMART_AI:
   default:
    return new Profile(SMART_AI, "Smart AI",
     Lang.pick("Automatic balance between performance and battery using local learning while keeping 120Hz.","التوازن التلقائي بين الأداء والبطارية باستخدام التعلّم المحلي مع الحفاظ على 120Hz."),
     true, true, 2, false, true, true, true, 30000, 15000, 0.85f, 0.70f);
  }
 }

 static int targetTimeout(int original, int tier, Profile profile) {
  if (tier <= 0 || profile == null || !profile.enforceScreenCaps) return original;
  return Math.min(original, tier == 2 ? profile.tier2TimeoutMs : profile.tier1TimeoutMs);
 }

 static int targetBrightness(int original, int tier, Profile profile) {
  if (tier <= 0 || profile == null || !profile.enforceScreenCaps) return original;
  float scale = tier == 2 ? profile.tier2BrightScale : profile.tier1BrightScale;
  return Math.min(original, Math.max(45, Math.round(original * scale)));
 }

 static int normalize(int mode) {
  return (mode >= 0 && mode <= ADAPTIVE_IDLE) ? mode : AI_AUTOPILOT;
 }
}
