package eg.kareem.pulse;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;
import eg.kareem.pulse.save.R;
import java.util.Locale;

/**
 * Lightweight, zero-background-loop home-screen widget for Plus Ultra 2.0.
 * Displays battery level, active operating mode, and latest drain rate.
 */
public class PulseWidget extends AppWidgetProvider {
 private static volatile String lastSignature;

 static String widgetSignature(int level, boolean charging, String modeLabel, boolean keep120Hz,
                               boolean savingOn, float lastRate, double tempC, String version, String langCode) {
  int tempTenth = Double.isFinite(tempC) ? (int) Math.round(tempC * 10.0) : -9999;
  int rateTenth = lastRate >= 0f ? Math.round(lastRate * 10.0f) : -1;
  return version + "|" + langCode + "|" + level + "|" + (charging ? 1 : 0) + "|" + modeLabel
   + "|" + (keep120Hz ? 1 : 0) + "|" + (savingOn ? 1 : 0) + "|" + rateTenth + "|" + tempTenth;
 }

 public void onUpdate(Context c, AppWidgetManager mgr, int[] ids) {
  lastSignature = null; // Explicit OS update always refreshes widgets.
  if (ids == null || ids.length == 0) return;
  BatteryInfo.Snapshot snap = BatteryInfo.read(c);
  PowerMode.Profile mode = PowerMode.of(Saver.activeMode(c));
  float lastRate = Main.prefs(c).getFloat("last", -1f);
  boolean savingOn = Saver.active(c);
  String ver = AppVersion.name(c);
  for (int id : ids) {
   renderOne(c, mgr, id, snap, mode, lastRate, savingOn, ver);
  }
  PerfMonitor.recordWidgetUpdate();
 }

 static void updateAll(Context c) {
  updateAll(c, null);
 }

 static void updateAll(Context c, BatteryInfo.Snapshot preloaded) {
  if (c == null) return;
  try {
   AppWidgetManager mgr = AppWidgetManager.getInstance(c);
   int[] ids = mgr.getAppWidgetIds(new ComponentName(c, PulseWidget.class));
   if (ids == null || ids.length == 0) return;
   BatteryInfo.Snapshot snap = preloaded != null ? preloaded : BatteryInfo.read(c);
   PowerMode.Profile mode = PowerMode.of(Saver.activeMode(c));
   float lastRate = Main.prefs(c).getFloat("last", -1f);
   boolean savingOn = Saver.active(c);
   String ver = AppVersion.name(c);
   String sig = widgetSignature(snap.level, snap.isChargingOrFull(), mode.label, mode.keep120Hz,
    savingOn, lastRate, snap.tempC, ver, Lang.ar ? "ar" : "en");
   if (sig.equals(lastSignature)) {
    PerfMonitor.recordWidgetSkippedUnchanged();
    return;
   }
   for (int id : ids) renderOne(c, mgr, id, snap, mode, lastRate, savingOn, ver);
   lastSignature = sig;
   PerfMonitor.recordWidgetUpdate();
  } catch (Exception ignored) {
  }
 }

 private static void renderOne(Context c, AppWidgetManager mgr, int id,
                               BatteryInfo.Snapshot snap, PowerMode.Profile mode,
                               float lastRate, boolean savingOn, String ver) {
  RemoteViews rv = new RemoteViews(c.getPackageName(), R.layout.widget_pulse);

  String levelTxt = snap.level >= 0 ? (snap.level + "%" + (snap.isChargingOrFull() ? " ⚡" : "")) : Lang.pick("Unavailable","غير متاح");
  String rateTxt = lastRate >= 0 ? String.format(Locale.US, Lang.pick("%.1f%%/hr","%.1f%%/س"), lastRate) : Lang.pick("Measuring","جارٍ القياس");
  String detail = mode.label + " • " + (savingOn ? rateTxt : Lang.pick("Off","متوقف"));
  if (Double.isFinite(snap.tempC)) {
   detail += String.format(Locale.US, " • %.1f°", snap.tempC);
  }

  rv.setTextViewText(R.id.widget_title, "Plus Ultra "+ver+(mode.keep120Hz?" • 120Hz":" • Save"));
  rv.setTextViewText(R.id.widget_level, levelTxt);
  rv.setTextViewText(R.id.widget_detail, detail);

  Intent open = new Intent(c, Main.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
  PendingIntent pi = PendingIntent.getActivity(c, 91, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
  rv.setOnClickPendingIntent(R.id.widget_root, pi);
  mgr.updateAppWidget(id, rv);
 }
}
