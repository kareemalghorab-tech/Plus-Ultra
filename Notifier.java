package eg.kareem.pulse;

import android.app.*;
import android.content.*;
import android.os.Build;
import java.util.*;

/**
 * Throttled local battery alerts using POST_NOTIFICATIONS (zero cloud, zero spam).
 */
class Notifier {
 private static final String CHANNEL = "alerts";
 private static final long HEAT_COOLDOWN_MS = 2 * 3600000L;
 private static final long DRAIN_COOLDOWN_MS = 3 * 3600000L;
 private static final long PEAK_COOLDOWN_MS = 6 * 3600000L;

 static boolean enabled(Context c) {
  return Main.prefs(c).getBoolean("alerts_enabled", true) && TipsEngine.hasNotifications(c);
 }

 static void check(Context c, BatteryInfo.Snapshot snap, double recent, double forecast, List<Model.Point> rows) {
  check(c, snap, recent, forecast, rows, null);
 }

 static void check(Context c, BatteryInfo.Snapshot snap, double recent, double forecast, List<Model.Point> rows, Model.HourlyStats precomputedHp) {
  if (!enabled(c) || snap == null) return;
  SharedPreferences sp = c.getSharedPreferences("alerts_state", 0);
  long now = System.currentTimeMillis();

  // 1) 80% charge protection reminder (once per charging cycle)
  if (snap.isChargingOrFull()) {
   if (snap.level >= 80 && snap.level < 98 && !sp.getBoolean("sent_80", false)) {
    post(c, 41, Lang.pick("Charge reached ","وصل الشحن إلى ") + snap.level + "%",
     Lang.pick("Reddit battery-care tip: unplugging at 80%–85% reduces cell stress and extends lifespan.","توصية Reddit لحماية البطارية: فصل الشاحن عند 80%–85% يقلل إجهاد الخلية ويطيل عمرها."));
    sp.edit().putBoolean("sent_80", true).apply();
   }
  } else if (snap.level >= 0 && snap.level <= 75 && sp.contains("sent_80")) {
   sp.edit().remove("sent_80").apply();
  }

  // 2) Heat warning (battery >= 39.5°C or thermal status >= MODERATE)
  boolean hot = (Double.isFinite(snap.tempC) && snap.tempC >= 39.5) || snap.thermalStatus >= 2;
  if (hot && now - sp.getLong("last_heat", 0) > HEAT_COOLDOWN_MS) {
   String detail = Double.isFinite(snap.tempC)
    ? (Lang.pick("Battery temperature ","حرارة البطارية ") + String.format(Locale.US, "%.1f", snap.tempC) + Lang.pick("°C. Avoid fast charging and heavy gaming right now.","°C. تجنّب الشحن السريع والألعاب الثقيلة الآن."))
    : Lang.pick("Device is noticeably warm. Lower brightness and close heavy apps.","الجهاز يسخن بشكل ملحوظ. يُنصح بخفض السطوع وإيقاف التطبيقات الثقيلة.");
   post(c, 42, Lang.pick("Battery temperature alert","تنبيه حرارة البطارية"), detail);
   sp.edit().putLong("last_heat", now).apply();
  }

  // 3) High drain spike alert
  if (!snap.isChargingOrFull() && recent >= 10.0 && now - sp.getLong("last_drain", 0) > DRAIN_COOLDOWN_MS) {
   post(c, 43, Lang.pick("High battery drain","سحب مرتفع للبطارية"),
    Lang.pick("Last interval recorded ","آخر فترة سجّلت ") + String.format(Locale.US, "%.1f", recent) + Lang.pick(" %/hr. Open Optimization or review apps."," نقطة/ساعة. افتح التحسين أو راجع التطبيقات."));
   sp.edit().putLong("last_drain", now).apply();
  }

  // 4) Measured peak-hour heads-up
  if (!snap.isChargingOrFull() && (precomputedHp != null || (rows != null && !rows.isEmpty()))
      && now - sp.getLong("last_peak", 0) > PEAK_COOLDOWN_MS) {
   int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
   Model.HourlyStats hp = precomputedHp != null ? precomputedHp : Model.hourlyProfile(rows);
   if (hp.counts[hour] >= 3 && hp.avgRates[hour] >= 8.5 && snap.saver == 0) {
    post(c, 44, Lang.pick("Typical peak drain hour","ساعة ذروة استهلاك معتادة"),
     String.format(Locale.US, Lang.pick("Drain usually rises at %02d:00 to %.1f pp/h. Consider enabling Saver.","عادةً يرتفع السحب في الساعة %02d:00 إلى %.1f نقطة/س. فكّر في تفعيل التوفير."), hour, hp.avgRates[hour]));
    sp.edit().putLong("last_peak", now).apply();
   }
  }
 }

 static void post(Context c, int id, String title, String body) {
  try {
   NotificationManager nm = c.getSystemService(NotificationManager.class);
   if (nm == null) return;
   if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
    nm.createNotificationChannel(new NotificationChannel(CHANNEL, Lang.pick("Smart battery alerts","تنبيهات البطارية الذكية"), NotificationManager.IMPORTANCE_DEFAULT));
   }
   PendingIntent open = PendingIntent.getActivity(c, id, new Intent(c, Main.class), PendingIntent.FLAG_IMMUTABLE);
   Notification n = new Notification.Builder(c, CHANNEL)
    .setSmallIcon(android.R.drawable.ic_lock_idle_low_battery)
    .setContentTitle(title)
    .setContentText(body)
    .setStyle(new Notification.BigTextStyle().bigText(body))
    .setAutoCancel(true)
    .setContentIntent(open)
    .build();
   nm.notify(id, n);
  } catch (Exception ignored) {
  }
 }
}
