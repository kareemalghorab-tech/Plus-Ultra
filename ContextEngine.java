package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java Personalized Context Engine (Phase 3.0).
 * Default editable routine: Saturday–Thursday work (clinic), Friday off.
 * Uses low-power context signals only (NO GPS tracking).
 */
class ContextEngine {
 static final String CTX_SLEEP = "sleep";
 static final String CTX_WORK = "work";
 static final String CTX_COMMUTE = "commute";
 static final String CTX_HOME_WIFI = "home_wifi";
 static final String CTX_IDLE = "idle";
 static final String CTX_OFF_DAY = "off_day";
 static final String CTX_CHARGING = "charging";
 static final String CTX_GENERAL = "general";

 static String detect(int dayOfWeek, int hour, int minute, boolean charging, boolean screenOn,
                      int networkType, int cellSignalLevel, int workStartH, int workEndH, int offDayOfWeek,
                      int sleepStartH, int sleepEndH) {
  if (charging) return CTX_CHARGING;
  if (AutoModeRule.inWindow(hour, minute, sleepStartH, 30, sleepEndH, 0) && !screenOn) return CTX_SLEEP;
  if (!screenOn && networkType == 1) return CTX_IDLE;
  boolean weakCell = networkType == 2 && cellSignalLevel >= 0 && cellSignalLevel <= 1;
  boolean commuteWin = (hour >= Math.max(0, workStartH - 1) && hour < workStartH)
   || (hour >= workEndH && hour < Math.min(23, workEndH + 2));
  if (networkType == 2 && (commuteWin || weakCell)) return CTX_COMMUTE;
  if (dayOfWeek == offDayOfWeek) return CTX_OFF_DAY;
  if (hour >= workStartH && hour < workEndH) return CTX_WORK;
  if (networkType == 1) return CTX_HOME_WIFI;
  return CTX_GENERAL;
 }

 static String labelAr(String ctx) {
  if (CTX_SLEEP.equals(ctx)) return Lang.pick("Sleep","نوم");
  if (CTX_WORK.equals(ctx)) return Lang.pick("Work / clinic","عمل / عيادة");
  if (CTX_COMMUTE.equals(ctx)) return Lang.pick("Commute / cellular","مواصلات / شبكة خلوية");
  if (CTX_HOME_WIFI.equals(ctx)) return Lang.pick("Home (Wi-Fi)","منزل (Wi-Fi)");
  if (CTX_IDLE.equals(ctx)) return Lang.pick("Long idle","خمول طويل");
  if (CTX_OFF_DAY.equals(ctx)) return Lang.pick("Off day (Friday)","يوم إجازة (الجمعة)");
  if (CTX_CHARGING.equals(ctx)) return Lang.pick("Charging","أثناء الشحن");
  return Lang.pick("General use","استخدام عام");
 }
}
