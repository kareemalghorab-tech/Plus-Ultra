package eg.kareem.pulse;

import android.app.job.*;
import android.content.*;

/**
 * Uses the already-declared RECEIVE_BOOT_COMPLETED permission to ensure
 * periodic sampling and adaptive saving resume cleanly after reboot or update.
 */
public class BootReceiver extends BroadcastReceiver {
 public void onReceive(Context c, Intent intent) {
  if (intent == null) return;
  String action = intent.getAction();
  if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
  try {
   SharedPreferences p = Main.prefs(c);
   if (p.getBoolean("enabled", false)) {
    JobScheduler jobs = c.getSystemService(JobScheduler.class);
    if (jobs != null && jobs.getPendingJob(27) == null) {
     JobInfo j = new JobInfo.Builder(27, new ComponentName(c, Main.Sampler.class))
      .setPeriodic(1800000L)
      .setPersisted(true)
      .build();
     jobs.schedule(j);
    }
   }
   p.edit().remove("last_idle_attempt").apply();Saver.state(c).edit().remove("off_since").apply();
   if (Saver.active(c)) {
    final PendingResult pending = goAsync();
    final Context app = c.getApplicationContext();
    Thread t = new Thread(() -> {
     try {
      Saver.run(app, false);
     } catch (RuntimeException ex) {
      android.util.Log.e("PulseK", "Boot saver resume failed", ex);
     } finally {
      pending.finish();
     }
    }, "PulseBootResume");
    t.setDaemon(true);
    t.start();
   }
  } catch (RuntimeException ex) {
   android.util.Log.e("PulseK", "Boot resume failed", ex);
  }
 }
}
