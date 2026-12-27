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
 public void onUpdate(Context c, AppWidgetManager mgr, int[] ids) {
  for (int id : ids) {
   renderOne(c, mgr, id);
  }
 }

 static void updateAll(Context c) {
  if (c == null) return;
  try {
   AppWidgetManager mgr = AppWidgetManager.getInstance(c);
   int[] ids = mgr.getAppWidgetIds(new ComponentName(c, PulseWidget.class));
   if (ids != null && ids.length > 0) {
    for (int id : ids) renderOne(c, mgr, id);
   }
  } catch (Exception ignored) {
  }
 }

 private static void renderOne(Context c, AppWidgetManager mgr, int id) {
  RemoteViews rv = new RemoteViews(c.getPackageName(), R.layout.widget_pulse);
  BatteryInfo.Snapshot snap = BatteryInfo.read(c);
  PowerMode.Profile mode = PowerMode.of(Saver.activeMode(c));
  float lastRate = Main.prefs(c).getFloat("last", -1f);
  boolean savingOn = Saver.active(c);

  String levelTxt = snap.level >= 0 ? (snap.level + "%" + (snap.isChargingOrFull() ? " ⚡" : "")) : Lang.pick("Unavailable","غير متاح");
  String rateTxt = lastRate >= 0 ? String.format(Locale.US, Lang.pick("%.1f%%/hr","%.1f%%/س"), lastRate) : Lang.pick("Measuring","جارٍ القياس");
  String detail = mode.label + " • " + (savingOn ? rateTxt : Lang.pick("Off","متوقف"));
  if (Double.isFinite(snap.tempC)) {
   detail += String.format(Locale.US, " • %.1f°", snap.tempC);
  }

  rv.setTextViewText(R.id.widget_title, "Plus Ultra "+AppVersion.name(c)+(mode.keep120Hz?" • 120Hz":" • Save"));
  rv.setTextViewText(R.id.widget_level, levelTxt);
  rv.setTextViewText(R.id.widget_detail, detail);

  Intent open = new Intent(c, Main.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
  PendingIntent pi = PendingIntent.getActivity(c, 91, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
  rv.setOnClickPendingIntent(R.id.widget_root, pi);
  mgr.updateAppWidget(id, rv);
 }
}
