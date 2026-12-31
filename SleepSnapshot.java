package eg.kareem.pulse;

import android.content.*;
import java.util.*;

/**
 * Captures a clean Night/Sleep baseline snapshot and computes the exact
 * last-night delta + morning summary upon waking.
 */
class SleepSnapshot {
 private static final String PREFS = "sleep_snap";

 static void captureIfNeeded(Context c, BatteryInfo.Snapshot snap, BatteryStatsParser.Report bs) {
  if (snap == null || snap.level < 0 || snap.isChargingOrFull()) return;
  SharedPreferences sp = c.getSharedPreferences(PREFS, 0);
  if (sp.getBoolean("active", false)) return;
  SharedPreferences.Editor e = sp.edit()
   .putBoolean("active", true)
   .putLong("ts", System.currentTimeMillis())
   .putInt("level", snap.level);
  if (bs != null && bs.hasData()) {
   e.putFloat("screen_off_pct", (float) bs.screenOffDischargePct);
   e.putFloat("deep_sleep", (float) bs.deepSleepPct);
   if (!bs.partialLocks.isEmpty()) {
    BatteryStatsParser.WakelockEntry top = bs.partialLocks.get(0);
    String owner = BatteryStatsParser.resolveWakelockOwner(bs, top.owner);
    e.putString("top_wl_name", top.name + " (" + owner + ")");
    e.putLong("top_wl_ms", top.durationMs);
   }
  }
  e.apply();
 }

 static String finishAndReport(Context c, BatteryInfo.Snapshot snap, BatteryStatsParser.Report bs) {
  SharedPreferences sp = c.getSharedPreferences(PREFS, 0);
  if (!sp.getBoolean("active", false) || snap == null || snap.level < 0) return null;
  long startTs = sp.getLong("ts", 0);
  int startLvl = sp.getInt("level", snap.level);
  long elapsedMs = System.currentTimeMillis() - startTs;
  String prevWlName = sp.getString("top_wl_name", "");
  long prevWlMs = sp.getLong("top_wl_ms", 0);
  sp.edit().clear().apply();

  if (elapsedMs < 2 * 3600000L || snap.level > startLvl) return null;
  double hrs = elapsedMs / 3600000.0;
  int drop = startLvl - snap.level;
  double rate = drop / hrs;
  String status = rate <= 0.5 ? Lang.pick("Excellent ✓","ممتاز ✓") : (rate <= 1.2 ? Lang.pick("Good","جيد") : Lang.pick("High ⚠","مرتفع ⚠"));
  StringBuilder msg = new StringBuilder();
  msg.append(String.format(Locale.US, Lang.pick("Sleep summary (%.1f hr): dropped %d%% = %.2f%%/hr (%s)","ملخص النوم (%.1f س): انخفاض %d%% = %.2f%%/س (%s)"), hrs, drop, rate, status));
  if (bs != null && bs.hasData()) {
   IdleAnalyzer.IdleReport idr = IdleAnalyzer.analyze(bs, -1);
   if (idr.deepSleepPct >= 0 || idr.screenOffSleepPct >= 0) {
    msg.append(Lang.pick("\nSystem --charged snapshot: ","\nلقطة النظام (--charged): ")).append(idr.overallNote);
   }
  }
  if (bs != null && !bs.partialLocks.isEmpty()) {
   BatteryStatsParser.WakelockEntry top = bs.partialLocks.get(0);
   String owner = BatteryStatsParser.resolveWakelockOwner(bs, top.owner);
   String curName = top.name + " (" + owner + ")";
   long deltaMs = curName.equals(prevWlName) ? Math.max(0, top.durationMs - prevWlMs) : top.durationMs;
   if (deltaMs >= 60000L) {
    long boundedMs = Math.min(deltaMs, Math.max(60000L, elapsedMs));
    msg.append(Lang.pick("\nTop Wakelock (may overlap): ","\nأعلى Wakelock (قد تتداخل): "))
       .append(curName).append(" (").append(Math.round(boundedMs / 60000.0)).append(Lang.pick(" min)"," د)"));
   }
  }
  String report = msg.toString();
  c.getSharedPreferences(PREFS, 0).edit().putString("last_morning_report", report).apply();
  return report;
 }

 static String lastMorningReport(Context c) {
  return c.getSharedPreferences(PREFS, 0).getString("last_morning_report", null);
 }
}
