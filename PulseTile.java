package eg.kareem.pulse;

import android.content.*;
import android.os.Build;
import android.provider.Settings;
import android.service.quicksettings.*;
import android.widget.Toast;

/**
 * Zero-drain Quick Settings Tile to toggle Plus Ultra adaptive saving in one tap.
 */
public class PulseTile extends TileService {
 public void onStartListening() {
  super.onStartListening();
  refresh();
 }

 public void onClick() {
  super.onClick();
  if (!Settings.System.canWrite(this)) {
   Intent i = new Intent(this, Main.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
   if (Build.VERSION.SDK_INT >= 34) {
    startActivityAndCollapse(android.app.PendingIntent.getActivity(this, 7, i, android.app.PendingIntent.FLAG_IMMUTABLE));
   } else {
    startActivityAndCollapse(i);
   }
   Toast.makeText(this, Lang.pick("Grant Modify System Settings permission from Plus Ultra first","امنح إذن تعديل الإعدادات من Plus Ultra أولًا"), Toast.LENGTH_LONG).show();
   return;
  }
  if (Saver.active(this)) {
   Saver.run(this, true);
   Toast.makeText(this, Lang.pick("Saver stopped and settings restored","تم إيقاف التوفير واسترجاع الإعدادات"), Toast.LENGTH_SHORT).show();
  } else {
   SharedPreferences p = Main.prefs(this);
   boolean start = !p.getBoolean("enabled", false);
   if (start) {
    android.app.job.JobScheduler jobs = getSystemService(android.app.job.JobScheduler.class);
    android.app.job.JobInfo j = new android.app.job.JobInfo.Builder(27, new ComponentName(this, Main.Sampler.class))
     .setPeriodic(1800000L).setPersisted(true).build();
    if (jobs != null && jobs.schedule(j) == android.app.job.JobScheduler.RESULT_SUCCESS) {
     p.edit().putBoolean("enabled", true).putInt("adaptive_interval_min", AdaptiveScheduler.INTERVAL_MIN_ACTIVE).apply();
     PerfMonitor.recordScheduleIntervalMin(AdaptiveScheduler.INTERVAL_MIN_ACTIVE);
    }
   }
   Saver.start(this);
   Saver.state(this).edit().putBoolean("started", start).apply();
   Saver.run(this, false);
   Toast.makeText(this, Lang.pick("Smart saver enabled","تم تفعيل التوفير الذكي"), Toast.LENGTH_SHORT).show();
  }
  refresh();
 }

 private void refresh() {
  Tile tile = getQsTile();
  if (tile == null) return;
  boolean on = Saver.active(this);
  int tier = Saver.state(this).getInt("tier", 1);
  tile.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
  tile.setLabel("Plus Ultra");
  if (Build.VERSION.SDK_INT >= 29) {
   tile.setSubtitle(on ? (tier == 2 ? Lang.pick("Strong saving","توفير قوي") : (tier == 0 ? Lang.pick("Paused","مؤقتًا") : Lang.pick("Balanced saving","توفير متوازن"))) : Lang.pick("Off","متوقف"));
  }
  tile.updateTile();
 }
}
