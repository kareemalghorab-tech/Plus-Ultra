package eg.kareem.pulse;

/**
 * Pure Java Auto-Mode scheduler (v2.2) with hysteresis, cooldown, manual mode lock,
 * thermal awareness, and Mode Sanity Guard (exits Night during active daytime use).
 */
class AutoModeRule {
 static final long SWITCH_COOLDOWN_MS = 15 * 60000L; // 15 min hysteresis cooldown

 static class Decision {
  final int mode;
  final String reason;
  final boolean locked;

  Decision(int mode, String reason, boolean locked) {
   this.mode = mode;
   this.reason = reason;
   this.locked = locked;
  }
 }

 static int choose(int level, boolean plugged, int hour, int minute, boolean screenOn,
                   int networkType, int cellSignalLevel, double forecastRate, double minutesTo20,
                   int nightStartHour, int nightEndHour, boolean autoPocket, boolean autoCommute,
                   boolean autoNight, int fallbackMode) {
  return chooseWithGuard(level, plugged, hour, minute, screenOn, networkType, cellSignalLevel,
   forecastRate, minutesTo20, Double.NaN, 0, nightStartHour, nightEndHour,
   autoPocket, autoCommute, autoNight, false, fallbackMode, fallbackMode, 0L, 1000L).mode;
 }

 static Decision chooseWithGuard(int level, boolean plugged, int hour, int minute, boolean screenOn,
                                 int networkType, int cellSignalLevel, double forecastRate, double minutesTo20,
                                 double tempC, int thermalStatus,
                                 int nightStartHour, int nightEndHour,
                                 boolean autoPocket, boolean autoCommute, boolean autoNight,
                                 boolean manualLocked, int currentMode, int fallbackMode,
                                 long lastSwitchMs, long nowMs) {
  if (manualLocked) {
   return new Decision(PowerMode.normalize(currentMode), Lang.pick("Mode manually locked by user","الوضع مقفل يدويًا بواسطة المستخدم"), true);
  }
  if (plugged) {
   return new Decision(PowerMode.normalize(fallbackMode), Lang.pick("Charging — using default mode","متصل بالشاحن — استخدام الوضع الافتراضي"), false);
  }
  // Emergency override bypasses cooldown
  if (level >= 0 && level <= 15) {
   return new Decision(PowerMode.EXTREME, Lang.pick("Battery ≤ 15% — emergency mode","البطارية ≤ 15% — وضع الطوارئ"), false);
  }
  // Mode Sanity Guard: exit Night if active during daytime while screen is on!
  boolean inNight = inWindow(hour, minute, nightStartHour, 30, nightEndHour, 0);
  if (currentMode == PowerMode.NIGHT && !inNight && screenOn) {
   int target = PowerMode.normalize(fallbackMode == PowerMode.NIGHT ? PowerMode.DYNAMIC : fallbackMode);
   return new Decision(target, Lang.pick("Auto-exited Night during daytime use (Mode Sanity Guard)","خروج تلقائي من Night أثناء الاستخدام النهاري (Mode Sanity Guard)"), false);
  }

  int cand = fallbackMode;
  String reason = Lang.pick("Default selected mode","الوضع الافتراضي المختار");
  if (thermalStatus >= 2 || (Double.isFinite(tempC) && tempC >= 39.0)) {
   cand = PowerMode.DYNAMIC;
   reason = Lang.pick("High temperature — Dynamic balance with 120Hz","حرارة مرتفعة — التوازن الديناميكي مع 120Hz");
  } else if (autoNight && inNight) {
   cand = PowerMode.NIGHT;
   reason = Lang.pick("Within Night window (","ضمن نافذة الليل (") + nightStartHour + ":30–" + nightEndHour + ":00)";
  } else if (autoPocket && !screenOn) {
   cand = PowerMode.POCKET;
   reason = Lang.pick("Screen off — Pocket mode to cut drain","الشاشة مغلقة — وضع الجيب لتقليل السحب");
  } else {
   boolean weakCell = (networkType == 2 && cellSignalLevel >= 0 && cellSignalLevel <= 1);
   boolean commuteHours = (hour >= 8 && hour < 10) || (hour >= 16 && hour < 19);
   if (autoCommute && (weakCell || (networkType == 2 && commuteHours))) {
    cand = PowerMode.COMMUTE;
    reason = weakCell ? Lang.pick("Weak mobile signal — Commute mode","إشارة خلوية ضعيفة — وضع المواصلات") : Lang.pick("Commute hours on mobile data","ساعات التنقل على بيانات المحمول");
   } else if ((minutesTo20 > 0 && minutesTo20 <= 120) || forecastRate >= 9.0) {
    cand = PowerMode.PREDICTIVE;
    reason = Lang.pick("Preemptive saving for low battery or high forecast drain","استباق انخفاض البطارية أو سحب متوقع مرتفع");
   }
  }

  cand = PowerMode.normalize(cand);
  // Hysteresis cooldown prevents rapid flapping between non-emergency modes
  if (cand != currentMode && lastSwitchMs > 0 && (nowMs - lastSwitchMs) >= 0 && (nowMs - lastSwitchMs) < SWITCH_COOLDOWN_MS) {
   return new Decision(PowerMode.normalize(currentMode), Lang.pick("Holding mode briefly to prevent rapid switching (cooldown)","تثبيت الوضع مؤقتًا لمنع التبديل المتكرر (cooldown)"), false);
  }
  return new Decision(cand, reason, false);
 }

 static boolean inWindow(int hour, int minute, int startH, int startM, int endH, int endM) {
  int cur = ((hour % 24) + 24) % 24 * 60 + Math.max(0, Math.min(59, minute));
  int s = ((startH % 24) + 24) % 24 * 60 + startM;
  int e = ((endH % 24) + 24) % 24 * 60 + endM;
  if (s <= e) return cur >= s && cur < e;
  return cur >= s || cur < e; // wraps past midnight
 }
}
