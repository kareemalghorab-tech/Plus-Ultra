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
    if (jobs != null) {
     JobInfo pending = jobs.getPendingJob(27);
     if (pending == null) {
      JobInfo j = new JobInfo.Builder(27, new ComponentName(c, Main.Sampler.class))
       .setPeriodic(1800000L)
       .setPersisted(true)
       .build();
      if (jobs.schedule(j) == JobScheduler.RESULT_SUCCESS) {
       p.edit().putInt("adaptive_interval_min", AdaptiveScheduler.INTERVAL_MIN_ACTIVE).apply();
       PerfMonitor.recordScheduleIntervalMin(AdaptiveScheduler.INTERVAL_MIN_ACTIVE);
      }
     } else {
      int actualMin = AdaptiveScheduler.effectiveIntervalMin(true, pending.getIntervalMillis(), p.getInt("adaptive_interval_min", 0));
      if (actualMin > 0 && p.getInt("adaptive_interval_min", -1) != actualMin) {
       p.edit().putInt("adaptive_interval_min", actualMin).apply();
      }
      if (actualMin > 0) PerfMonitor.recordScheduleIntervalMin(actualMin);
     }
    }
   } else if (p.contains("adaptive_interval_min")) {
    p.edit().remove("adaptive_interval_min").apply();
   }
   p.edit().remove("last_idle_attempt").apply();Saver.state(c).edit().remove("off_since").apply();
   Saver.invalidateDecisionEvidence(c, "reboot_detected");
   boolean saverOn = Saver.active(c);
   boolean hasOwn = AppController.hasAnyOwnership(c);
   if (saverOn || hasOwn) {
    final PendingResult pending = goAsync();
    final Context app = c.getApplicationContext();
    Thread t = new Thread(() -> {
     try {
      if (AppController.hasPendingOwnership(app)) {
       AppController.recoverPending(app);
      }
      if (AppController.hasActiveLease(app)) {
       AppController.reconcileActiveLeases(app);
      }
      if (Saver.active(app)) {
       Saver.run(app, false);
      }
     } catch (RuntimeException ex) {
      android.util.Log.e("PulseK", "Boot saver/lease resume failed", ex);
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
