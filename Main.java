package eg.kareem.pulse;

import android.app.*;
import android.app.job.*;
import android.content.*;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import static android.provider.Settings.System.*;

public class Main extends Activity {
 private static final int JOB_ID = 27;
 private static final int REQ_EXPORT_CSV = 101;
 private static final int REQ_EXPORT_JSON = 102;
 private static final int REQ_IMPORT = 103;
 private static final int REQ_IMPORT_BATTERYSTATS = 104;
 private static final int REQ_EXPORT_FULL_BACKUP = 105;
 private static final int REQ_IMPORT_FULL_BACKUP = 106;
 private static final int REQ_EXPORT_DIAG_ZIP_PRIV = 107;
 private static final int REQ_EXPORT_DIAG_ZIP_FULL = 108;
 private static final long CACHED_STATS_MAX_AGE_MS = 5 * 60 * 1000L;
 private final RenderCoordinator renderCoord = new RenderCoordinator();
 private final OptimizationCoordinator optCoord = new OptimizationCoordinator();
 private int nextReportReqCode = ReportCache.REQ_BASE - 1;

 /**
  * Pure-Java UI render coalescing and staleness coordinator.
  * Strictly scoped to UI rendering so rapid navigation can NEVER cancel or
  * drop background optimization requests.
  */
 static final class RenderCoordinator {
  private final java.util.concurrent.atomic.AtomicInteger latestGen = new java.util.concurrent.atomic.AtomicInteger(0);
  private final java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(false);
  private final java.util.concurrent.atomic.AtomicBoolean dirty = new java.util.concurrent.atomic.AtomicBoolean(false);

  int nextGen() { return latestGen.incrementAndGet(); }
  int currentGen() { return latestGen.get(); }
  boolean isLatest(int gen) { return gen == latestGen.get(); }

  boolean tryAcquireRun() {
   if (running.compareAndSet(false, true)) {
    dirty.set(false);
    return true;
   }
   dirty.set(true);
   return false;
  }

  boolean finishRunAndShouldRerun() {
   if (dirty.compareAndSet(true, false)) {
    return true;
   }
   running.set(false);
   if (dirty.compareAndSet(true, false) && running.compareAndSet(false, true)) {
    return true;
   }
   return false;
  }
 }

 /**
  * Pure-Java decoupled background optimization coordinator.
  * - Never cancelled by UI navigation or render staleness.
  * - Preserves pending requests until claimed by an actual execution attempt.
  * - Updates auto-optimize throttling timestamps ONLY after execution completes.
  * - Coalesces redundant requests safely and prevents concurrent Saver.run() calls.
  */
 static final class OptimizationCoordinator {
  static final long AUTO_MIN_INTERVAL_MS = 60_000L;
  private final Object lock = new Object();
  private boolean running = false;
  private boolean pendingAuto = false;
  private boolean pendingForce = false;
  private long lastAutoRunMs = 0L;

  private boolean isAutoDueLocked(long nowMs) {
   return lastAutoRunMs <= 0L || (nowMs - lastAutoRunMs) >= AUTO_MIN_INTERVAL_MS;
  }

  /** Returns true if caller must launch a serialized worker drain. */
  boolean request(boolean force, long nowMs) {
   synchronized (lock) {
    if (force) {
     pendingForce = true;
    } else {
     pendingAuto = true;
    }
    if (running) return false;
    if (pendingForce || (pendingAuto && isAutoDueLocked(nowMs))) {
     running = true;
     return true;
    }
    pendingAuto = false;
    return false;
   }
  }

  /** Consumes pending work ONLY at actual execution start inside the worker. */
  boolean claimNextRun(long nowMs) {
   synchronized (lock) {
    if (pendingForce) {
     pendingForce = false;
     pendingAuto = false;
     return true;
    }
    if (pendingAuto && isAutoDueLocked(nowMs)) {
     pendingAuto = false;
     return true;
    }
    pendingAuto = false;
    return false;
   }
  }

  /** Records completion timestamp ONLY after actual execution finishes cleanly. */
  void markExecuted(long finishedAtMs, boolean succeeded) {
   synchronized (lock) {
    if (succeeded) lastAutoRunMs = finishedAtMs;
   }
  }

  /** Returns true if a coalesced follow-up optimization pass must run immediately. */
  boolean finishRunAndShouldContinue(long nowMs) {
   synchronized (lock) {
    if (pendingForce || (pendingAuto && isAutoDueLocked(nowMs))) {
     running = true;
     return true;
    }
    pendingAuto = false;
    running = false;
    return false;
   }
  }

  boolean hasPendingForce() {
   synchronized (lock) { return pendingForce; }
  }

  boolean isRunning() {
   synchronized (lock) { return running; }
  }

  long lastAutoRunMs() {
   synchronized (lock) { return lastAutoRunMs; }
  }
 }

 /**
  * Pure-Java staged report cache with unique request codes, atomic write,
  * explicit oversize rejection (no silent truncation), streaming copy, expiry,
  * and cleanup for cancelled/abandoned exports.
  */
 static final class ReportCache {
  static final int REQ_BASE = 1200;
  static final int REQ_MAX = 1299;
  static final int MAX_REPORT_BYTES = 4 * 1024 * 1024;
  static final long MAX_AGE_MS = 10 * 60 * 1000L;
  static final String PREFIX = "pending_report_";
  static final String SUFFIX = ".txt";

  static boolean isReportRequest(int reqCode) {
   return reqCode >= REQ_BASE && reqCode <= REQ_MAX;
  }

  static int allocateReqCode(int lastReq) {
   if (lastReq < REQ_BASE || lastReq >= REQ_MAX) return REQ_BASE;
   return lastReq + 1;
  }

  static File fileFor(File cacheDir, int reqCode) {
   return new File(cacheDir, PREFIX + reqCode + SUFFIX);
  }

  static boolean isStale(File f, long nowMs) {
   return f == null || !f.exists() || (nowMs - f.lastModified()) > MAX_AGE_MS;
  }

  static void stage(File target, String body) throws IOException {
   if (target == null || body == null) throw new IOException("Empty report");
   byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
   if (bytes.length > MAX_REPORT_BYTES) {
    throw new IOException("Report exceeds 4 MB staging limit");
   }
   File parent = target.getParentFile();
   if (parent != null && !parent.exists() && !parent.mkdirs()) {
    throw new IOException("Cannot create cache directory");
   }
   File tmp = new File(parent, target.getName() + ".tmp");
   try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 8192)) {
    out.write(bytes);
    out.flush();
   } catch (IOException ex) {
    deleteQuietly(tmp);
    throw ex;
   }
   if (target.exists()) deleteQuietly(target);
   if (!tmp.renameTo(target)) {
    // Fallback copy if atomic rename fails across filesystem semantics
    try (InputStream in = new FileInputStream(tmp);
         OutputStream out = new BufferedOutputStream(new FileOutputStream(target), 8192)) {
     byte[] buf = new byte[8192];
     int n;
     while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
     out.flush();
    } catch (IOException ex) {
     deleteQuietly(target);
     throw ex;
    } finally {
     deleteQuietly(tmp);
    }
   }
  }

  static long copyAndDelete(File target, OutputStream out, long nowMs) throws IOException {
   if (out == null) {
    deleteQuietly(target);
    throw new IOException("null stream");
   }
   if (isStale(target, nowMs)) {
    deleteQuietly(target);
    throw new IOException("Staged report expired or missing");
   }
   long total = 0L;
   try (InputStream in = new BufferedInputStream(new FileInputStream(target), 8192)) {
    byte[] buf = new byte[8192];
    int n;
    while ((n = in.read(buf)) > 0) {
     out.write(buf, 0, n);
     total += n;
    }
    out.flush();
   } finally {
    deleteQuietly(target);
   }
   return total;
  }

  static int cleanupExpired(File cacheDir, long nowMs) {
   if (cacheDir == null || !cacheDir.isDirectory()) return 0;
   File[] files = cacheDir.listFiles();
   if (files == null) return 0;
   int removed = 0;
   for (File f : files) {
    String name = f.getName();
    if (!name.startsWith(PREFIX)) continue;
    if ((name.endsWith(SUFFIX) || name.endsWith(SUFFIX + ".tmp")) && (nowMs - f.lastModified()) > MAX_AGE_MS) {
     if (f.delete()) removed++;
    }
   }
   return removed;
  }

  static void deleteQuietly(File f) {
   if (f != null && f.exists()) {
    //noinspection ResultOfMethodCallIgnored
    f.delete();
   }
  }
 }
 private static final java.util.concurrent.ExecutorService BG_EXECUTOR =
  java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
   Thread t = new Thread(r, "PulseWorker");
   t.setDaemon(true);
   return t;
  });
 private int selectedPeriodHrs = 24;
 private List<ChargeTracker.Session> renderCharges = Collections.emptyList();
 private LocalMl.ModelState renderMlState = new LocalMl.ModelState();
 private ForecastEngine.ErrorLog renderForecastLog = new ForecastEngine.ErrorLog();
 private static volatile long cachedMlRev = -1L;
 private static volatile LocalMl.ModelState cachedMlState;
 private static volatile ForecastEngine.ErrorLog cachedForecastLog;
 private static final DrainAnomalyEngine.IncidentTracker anomalyTracker = new DrainAnomalyEngine.IncidentTracker();

 private static synchronized LocalMl.ModelState getCachedMlState(Context c, Store store, List<Model.Point> rows) {
  long rev = store.sampleRevision();
  if (cachedMlState != null && cachedMlRev == rev && cachedMlState.matchesHistory(rows)) return cachedMlState;
  SharedPreferences p = prefs(c);
  if (cachedMlState == null) {
   String raw = p.getString("local_ml_state", "");
   if (raw != null && !raw.isEmpty()) {
    LocalMl.ModelState restored = LocalMl.deserializeState(raw);
    if (restored != null && restored.matchesHistory(rows)) {
     cachedMlState = restored;
     cachedMlRev = rev;
     return restored;
    }
    if (restored == null) {
     DiagLog.record(c, "ML", "ML_RECOVER", false, 0, "Corrupt local_ml_state rebuilt from SQLite history");
    } else {
     DiagLog.record(c, "ML", "ML_REBUILD", true, 0, "History identity changed; rebuilt ML state");
    }
   }
  }
  LocalMl.ModelState st = LocalMl.evaluateAll(rows);
  cachedMlState = st;
  cachedMlRev = rev;
  p.edit().putString("local_ml_state", LocalMl.serializeState(st)).apply();
  return st;
 }

 private static synchronized ForecastEngine.ErrorLog getForecastErrorLog(Context c) {
  if (cachedForecastLog != null) return cachedForecastLog;
  SharedPreferences p = prefs(c);
  ForecastEngine.ErrorLog log = ForecastEngine.ErrorLog.deserialize(p.getString("forecast_history_state", ""));
  if (log.recoveredFromCorrupt) {
   DiagLog.record(c, "ML", "FC_RECOVER", false, 0, "Corrupt forecast_history_state reset cleanly");
   p.edit().putString("forecast_history_state", log.serialize()).apply();
  }
  cachedForecastLog = log;
  return log;
 }
 private static final long MIN_INTERVAL_MS = 1500000L; // 25 min
 private static final long MAX_INTERVAL_MS = 7200000L; // 2 hr
 private static final long CHARGE_RISE_UAH = 15000L;   // 15 mAh jitter guard

 private static volatile BatteryStatsParser.Report prevStats;
 private static volatile BatteryStatsParser.Report lastStats;
 private static volatile String lastStatsSource = "";
 private static volatile long lastStatsTime = 0L;
 private static volatile boolean lastStatsImported = false;
 private static volatile String lastRawBsHeader = "";
 private static volatile Review lastReview;
 private static volatile Map<String, Long> lastFgTotals = Collections.emptyMap();
 private static volatile int lastWakes7d = -1;

 static final int BG_DARK = 0xff061027;
 static final int CARD_BG = 0xff0e2040;
 static final int CARD_ALT = 0xff13294b;
 static final int BORDER = 0xff25436b;
 static final int MINT = 0xff50f7d4;
 static final int TEAL = 0xff6bcaff;
 static final int AMBER = 0xfff5b95b;
 static final int CORAL = 0xffff7a70;
 static final int WHITE = 0xfff2f6fa;
 static final int MUTED = 0xffb1c6df;

 static SharedPreferences prefs(Context c) {
  return c.getSharedPreferences("local", 0);
 }

 static synchronized void sample(Context c) {
  PerfMonitor.recordSampleAttempt();
  SharedPreferences p = prefs(c);
  Store store = Store.get(c);
  store.migrateFromLegacy(p);
  if (!p.getBoolean("enabled", false)) {
   PerfMonitor.recordSampleSkipped();
   return;
  }

  BatteryInfo.Snapshot snap = BatteryInfo.read(c);
  int oldLevel = p.getInt("level", -1);
  long oldCounter = p.getLong("counter", -1);
  long oldTime = p.getLong("time", 0);
  int oldSaver = p.getInt("save", -1);
  long now = java.lang.System.currentTimeMillis();
  long dt = now - oldTime;

  SharedPreferences.Editor e = p.edit();
  if (snap.isChargingOrFull() || snap.level < 0) {
   if (snap.isChargingOrFull()) Saver.invalidateDecisionEvidence(c, "charging_started");
   e.remove("level").remove("last").remove("predict").remove("predict_sigma").remove("forecast_for_start").remove("forecast_model").remove("counter").remove("minutes").apply();
   PerfMonitor.recordSampleSkipped();
   return;
  }

  // Detect brief charging between samples via charge counter rise
  boolean chargeDetected = oldCounter > 0 && snap.chargeCounterUah > 0
   && snap.chargeCounterUah > oldCounter + CHARGE_RISE_UAH;
  if (chargeDetected) {
   ShizukuBridge.invalidateBatteryStats();
   Saver.invalidateDecisionEvidence(c, "charge_burst");
   saveBaseline(e, snap, now).remove("last").remove("predict").remove("predict_sigma").remove("forecast_for_start").remove("forecast_model").remove("minutes").apply();
   PerfMonitor.recordSampleSkipped();
   return;
  }

  int step=Tracker.step(oldLevel,snap.level,dt,oldSaver,snap.saver);
  if(step==Tracker.WAIT) {
   PerfMonitor.recordSampleSkipped();
   return;
  }
  long oldElapsed = p.getLong("elapsed_ms", -1);
  long curElapsed = android.os.SystemClock.elapsedRealtime();
  int startScreen = p.getInt("screen", snap.screenOn);
  int startNet = p.getInt("net", snap.networkType);
  List<IntervalEngine.ScreenEvent> scrEvs = new ArrayList<>();
  boolean hasScrEvs = false,usageRead=false;
  if (oldTime > 0 && dt >= IntervalEngine.MIN_INTERVAL_MS && TipsEngine.hasUsageStats(c)) {
   try {
    android.app.usage.UsageStatsManager usm = c.getSystemService(android.app.usage.UsageStatsManager.class);
    if (usm != null) {
     android.app.usage.UsageEvents uev = usm.queryEvents(oldTime, now);
     android.app.usage.UsageEvents.Event ev = new android.app.usage.UsageEvents.Event();
     while (uev.hasNextEvent()) {
      uev.getNextEvent(ev);
      int et = ev.getEventType();
      if (et == 15) { scrEvs.add(new IntervalEngine.ScreenEvent(ev.getTimeStamp(), true)); hasScrEvs = true; }
      else if (et == 16) { scrEvs.add(new IntervalEngine.ScreenEvent(ev.getTimeStamp(), false)); hasScrEvs = true; }
     }
     usageRead=true;
    }
   } catch (Exception ignored) {}
  }
  IntervalEngine.IntervalResult ir = IntervalEngine.evaluateInterval(
   oldTime, now, oldElapsed, curElapsed, oldLevel, snap.level, oldCounter, snap.chargeCounterUah,
   false, snap.isChargingOrFull(), startScreen == 1, snap.screenOn == 1,
   scrEvs, hasScrEvs, startNet, snap.networkType
  );
  boolean valid = (step == Tracker.RECORD) && ir.valid;
  if (valid) {
   double rate = ir.pctPerHr;
   double previous = p.getFloat("last", -1);
   int startHour = p.getInt("hour", Calendar.getInstance().get(Calendar.HOUR_OF_DAY));
   int startWeekend = p.getInt("weekend", Model.isWeekendDay(Calendar.getInstance().get(Calendar.DAY_OF_WEEK)));
   float startTempF = p.getFloat("temp", Float.NaN);
   double startTemp = Float.isFinite(startTempF) ? startTempF : Double.NaN;
   int startSaver = oldSaver >= 0 ? oldSaver : snap.saver;
   int startThermal = Math.max(p.getInt("thermal", -1), snap.thermalStatus);
   int durMin = (int) Math.max(1, Math.round(dt / 60000.0));
   int effScreen = ir.screenClass == IntervalEngine.CLASS_SCREEN_ON ? 1
    : (ir.screenClass == IntervalEngine.CLASS_SCREEN_OFF ? 0 : -1);
   int mixed = ir.screenClass == IntervalEngine.CLASS_MIXED ? 1 : 0;
   boolean complete=usageRead && startScreen>=0 && snap.screenOn>=0 &&
    (scrEvs.isEmpty()?startScreen==snap.screenOn:scrEvs.get(scrEvs.size()-1).interactive==(snap.screenOn==1));
   if(!complete){effScreen=-1;mixed=1;}

   List<Model.Point> history = store.loadAll();
   // Obtain consistent pre-insert ML state BEFORE store.insert() bumps sampleRevision().
   LocalMl.ModelState mlState = getCachedMlState(c, store, history);

   // Only score a forecast saved strictly BEFORE the interval started.
   long fcStart = p.getLong("forecast_for_start", -1L);
   double est = fcStart == oldTime ? p.getFloat("predict", -1f) : -1.0;
   double estSigma = fcStart == oldTime ? p.getFloat("predict_sigma", -1f) : -1.0;
   String estModel = p.getString("forecast_model", "baseline");
   if (fcStart == oldTime && est >= 0.0) {
    ForecastEngine.PendingForecast pending = new ForecastEngine.PendingForecast(fcStart, oldLevel, est, estSigma, estModel);
    ForecastEngine.ErrorLog fcLog = getForecastErrorLog(c);
    String fcRegime = mixed == 1 ? DrainAnomalyEngine.REGIME_MIXED
     : (effScreen == 0 ? ((startHour >= 0 && startHour <= 6) ? DrainAnomalyEngine.REGIME_OVERNIGHT : DrainAnomalyEngine.REGIME_SCREEN_OFF)
     : (effScreen == 1 ? DrainAnomalyEngine.REGIME_SCREEN_ON : DrainAnomalyEngine.REGIME_UNKNOWN));
    String fcNet = IntervalEngine.classifyRadioLabel(ir.networkClass, "unknown", ir.networkClass == IntervalEngine.NET_MIXED);
    if (fcLog.recordIfCompatible(pending, oldTime, now, ir, rate, fcRegime, fcNet)) {
     e.putString("forecast_history_state", fcLog.serialize());
    }
   }

   Model.Point record = new Model.Point(now, startHour, startWeekend, startSaver, effScreen, startTemp, previous, rate, durMin, oldLevel, snap.level, est, ir.networkClass, startThermal, complete?ir.screenOnFraction:-1, snap.voltageMv, snap.chargeCounterUah, snap.wifiRssi, snap.cellSignalLevel, mixed, ir.mahPerHr);
   boolean inserted = store.insert(record);
   if (inserted) {
    PerfMonitor.recordSampleRecorded();
    List<Model.Point> postHistory;
    if (history.size() >= Store.MAX_ROWS) {
     postHistory = store.loadAll(); // exact capped 2000-row table after prune
    } else {
     ArrayList<Model.Point> tmp = new ArrayList<>(history.size() + 1);
     tmp.addAll(history);
     tmp.add(record);
     postHistory = tmp;
    }
    double preIssuedForScore = (fcStart == oldTime && est >= 0.0) ? est : -1.0;
    LocalMl.ModelState updatedState = LocalMl.advanceWithHistory(mlState, history, record, postHistory, preIssuedForScore);
    DrainAnomalyEngine.evaluate(record, history, anomalyTracker, true);
    synchronized (Main.class) {
     cachedMlState = updatedState;
     cachedMlRev = store.sampleRevision(); // exact post-insert revision
    }
    e.putString("local_ml_state", LocalMl.serializeState(updatedState));

    Calendar cal = Calendar.getInstance();
    Model.Point fq = new Model.Point(now, cal.get(11), Model.isWeekendDay(cal.get(7)), snap.saver, -1, snap.tempC, rate, 0, 0, -1, -1, -1, -1, -1);
    double forecast = LocalMl.predictBest(postHistory, fq, updatedState);
    double nextSigma = (updatedState.tests >= BatteryBudget.MIN_CALIBRATION_TESTS && updatedState.residualSigma >= 0) ? updatedState.residualSigma : -1.0;
    e.putLong("forecast_for_start", now)
     .putFloat("evaluated_forecast", (float) est)
     .putFloat("predict", (float) forecast)
     .putFloat("predict_sigma", (float) nextSigma)
     .putString("forecast_model", updatedState.winner)
     .putFloat("last", (float) rate)
     .putLong("minutes", durMin);
   } else {
    DiagLog.record(c, "DB", "SAMPLE_INSERT", false, -1, "SQLite insert returned -1; ML state not advanced");
    PerfMonitor.recordSampleSkipped();
    e.remove("last").remove("predict").remove("predict_sigma").remove("forecast_for_start").remove("forecast_model").remove("minutes");
   }
  } else {
   PerfMonitor.recordSampleSkipped();
   e.remove("last").remove("predict").remove("predict_sigma").remove("forecast_for_start").remove("forecast_model").remove("minutes");
  }
  e.putLong("elapsed_ms", curElapsed);
  saveBaseline(e, snap, now).apply();
 }

 private static SharedPreferences.Editor saveBaseline(SharedPreferences.Editor e, BatteryInfo.Snapshot snap, long now) {
  Calendar cal = Calendar.getInstance();
  e.putInt("level", snap.level)
   .putInt("save", snap.saver)
   .putInt("screen", snap.screenOn)
   .putInt("net", snap.networkType)
   .putInt("thermal", snap.thermalStatus)
   .putInt("hour", cal.get(Calendar.HOUR_OF_DAY))
   .putInt("weekend", Model.isWeekendDay(cal.get(Calendar.DAY_OF_WEEK)))
   .putLong("elapsed_ms",android.os.SystemClock.elapsedRealtime()).putLong("time", now);
  if (snap.chargeCounterUah > 0) e.putLong("counter", snap.chargeCounterUah); else e.remove("counter");
  if (Double.isFinite(snap.tempC)) e.putFloat("temp", (float) snap.tempC); else e.remove("temp");
  return e;
 }

 private static String quickConfidenceLabel(int sampleCount) {
  if (sampleCount >= 30) return "high";
  if (sampleCount >= 12) return "medium";
  if (sampleCount >= 3) return "low";
  return "insufficient";
 }

 public static class Sampler extends JobService {
  private volatile JobParameters active;
  public boolean onStartJob(JobParameters params) {
   active=params;
   Thread t = new Thread(()->{
    try{
     sample(this);
     if(active!=params)return;
     SharedPreferences daily=prefs(this);
     BatteryInfo.Snapshot snap=BatteryInfo.read(this);
     long offSince=Saver.state(this).getLong("off_since",-1L);
     long elapsed=android.os.SystemClock.elapsedRealtime();
     long offDurMs=(snap.screenOn==0&&offSince>0&&elapsed>=offSince)?(elapsed-offSince):0L;
     long now=java.lang.System.currentTimeMillis();
     long lastAct=daily.getLong("last_user_activity_ms",-1L);
     long sinceAct=lastAct>0&&now>=lastAct?(now-lastAct):-1L;
     String conf=quickConfidenceLabel(Store.get(this).count());
     AdaptiveScheduler.SchedulePlan plan=AdaptiveScheduler.plan(new AdaptiveScheduler.ContextState(
      daily.getBoolean("enabled",false),
      Saver.active(this),
      snap.isChargingOrFull(),
      snap.screenOn==1,
      snap.level,
      daily.getFloat("last",-1f),
      offDurMs,
      snap.thermalStatus,
      sinceAct,
      conf
     ));
     Saver.scanIfDue(this, plan.allowIdleScan, snap);
     if(active!=params)return;
     Saver.run(this, false, snap);
     if(active!=params)return;
     if(daily.getBoolean("enabled",false)){
      JobScheduler jobs=getSystemService(JobScheduler.class);
      if(jobs!=null){
       JobInfo pending=jobs.getPendingJob(JOB_ID);
       int persistedMin=daily.getInt("adaptive_interval_min",0);
       int actualMin=AdaptiveScheduler.effectiveIntervalMin(pending!=null,pending!=null?pending.getIntervalMillis():-1L,persistedMin);
       if(AdaptiveScheduler.shouldReschedule(actualMin,plan.intervalMin)){
        JobInfo j=new JobInfo.Builder(JOB_ID,new ComponentName(this,Sampler.class))
         .setPeriodic(plan.intervalMs)
         .setPersisted(true)
         .build();
        if(jobs.schedule(j)==JobScheduler.RESULT_SUCCESS){
         actualMin=plan.intervalMin;
         if(persistedMin!=actualMin)daily.edit().putInt("adaptive_interval_min",actualMin).apply();
        }
       }else if(actualMin>0&&persistedMin!=actualMin){
        daily.edit().putInt("adaptive_interval_min",actualMin).apply();
       }
       if(actualMin>0)PerfMonitor.recordScheduleIntervalMin(actualMin);
      }
     }else if(daily.contains("adaptive_interval_min")){
      daily.edit().remove("adaptive_interval_min").apply();
     }
     long sinceDigest=now-daily.getLong("digest_time",0);
     if(AdaptiveScheduler.shouldRunDailyDigest(snap.screenOn==1,snap.isChargingOrFull(),plan.deferNonEssential,sinceDigest)){
      List<Model.Point> recent=Store.get(this).loadSince(now-86400000L);
      if(!recent.isEmpty())daily.edit().putLong("digest_time",now).putString("digest_text",ChatGptBridge.buildPromptReport(AppVersion.label(this),Lang.pick("Last day","آخر يوم"),IntervalEngine.summarize(recent,now-86400000L),Saver.activeMode(this),null,false)).apply();
     }
    }
    catch(RuntimeException ex){android.util.Log.e("PulseK","Sample failed",ex);}
    finally{
     new android.os.Handler(getMainLooper()).post(()->{
      if(active==params){active=null;jobFinished(params,false);}
     });
    }
   },"PulseSampler");
   t.setDaemon(true);
   t.start();
   return true;
  }
  public boolean onStopJob(JobParameters params){
   if(active==params)active=null;
   return false;
  }
 }

 private SharedPreferences p;
 private Store store;
 private LinearLayout tabBar;
 private LinearLayout content;
 private int activeTab = 0; // 0 overview, 1 analytics, 2 data
 private TextView selectedSampleLabel;

 private int dp(int n) {
  return Math.round(n * getResources().getDisplayMetrics().density);
 }

 private GradientDrawable box(int fill, int radiusDp, int strokeColor) {
  GradientDrawable g = new GradientDrawable();
  g.setColor(fill);
  g.setCornerRadius(dp(radiusDp));
  if (strokeColor != 0) g.setStroke(dp(1), strokeColor);
  return g;
 }

 private TextView text(String s, int sizeSp, int color, boolean bold, int gravity) {
  TextView v = new TextView(this);
  v.setText(s);
  v.setTextSize(Math.max(12,sizeSp));
  v.setTextColor(color);
  v.setGravity(gravity);
  v.setLineSpacing(dp(3), 1.0f);
  if (bold) v.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
  return v;
 }

 private LinearLayout card(LinearLayout parent, int fill, int padH, int padV, int bottomMargin) {
  LinearLayout c = new LinearLayout(this);
  c.setOrientation(LinearLayout.VERTICAL);
  c.setBackground(box(fill, 18, BORDER));
  c.setPadding(dp(padH), dp(padV), dp(padH), dp(padV));
  LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
  lp.bottomMargin = dp(bottomMargin);
  parent.addView(c, lp);
  return c;
 }

 private TextView button(LinearLayout parent, String label, int textColor, int bgColor, int strokeColor, Runnable action) {
  TextView v = text(label, 15, textColor, true, Gravity.CENTER);
  v.setMinHeight(dp(48));v.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x442881df),box(bgColor,16,strokeColor),null));
  v.setPadding(dp(14), dp(13), dp(14), dp(13));
  LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
  lp.bottomMargin = dp(8);
  v.setOnClickListener(view -> action.run());
  parent.addView(v, lp);
  return v;
 }

 private void addTelemetryCell(LinearLayout row, String title, String value, int valueColor, boolean endGap) {
  LinearLayout cell = new LinearLayout(this);
  cell.setOrientation(LinearLayout.VERTICAL);
  cell.setBackground(box(CARD_BG, 16, BORDER));
  cell.setPadding(dp(12), dp(12), dp(12), dp(12));
  cell.setGravity(Gravity.CENTER);
  cell.addView(text(title, 12, MUTED, false, Gravity.CENTER));
  TextView val = text(value, 17, valueColor, true, Gravity.CENTER);
  val.setTextDirection(View.TEXT_DIRECTION_LTR);
  LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-1, -2);
  vlp.topMargin = dp(3);
  cell.addView(val, vlp);
  LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
  if (endGap) lp.setMarginEnd(dp(8));
  row.addView(cell, lp);
 }

 private void msg(String s) {
  Toast.makeText(this, s, Toast.LENGTH_LONG).show();
 }

 private void launch(Intent i) {
  try {
   startActivity(i);
  } catch (Exception e) {
   msg(Lang.pick("Couldn't open; open Settings manually","تعذّر الفتح، افتح الإعدادات يدويًا"));
  }
 }

 private String fmt(double d) {
  return String.format(Locale.US, "%.1f", d);
 }

 private String fmtDuration(double minutes) {
  if (minutes <= 0) return "—";
  int m = (int) Math.round(minutes);
  if (m >= 60 * 120) return Lang.pick("+120 hr","+120 ساعة");
  int h = m / 60;
  int rem = m % 60;
  if (h == 0) return rem + Lang.pick(" min"," دقيقة");
  if (rem == 0) return h + Lang.pick(" hr"," ساعة");
  return h + Lang.pick(" hr "," س ") + rem + Lang.pick(" min"," د");
 }

 private String confidenceLabel(String c) {
  if ("high".equals(c)) return Lang.pick("High confidence","ثقة عالية");
  if ("medium".equals(c)) return Lang.pick("Medium confidence","ثقة متوسطة");
  if ("low".equals(c)) return Lang.pick("Low confidence","ثقة منخفضة");
  return Lang.pick("Waiting for data","بانتظار البيانات");
 }

 private int confidenceColor(String c) {
  if ("high".equals(c)) return MINT;
  if ("medium".equals(c)) return TEAL;
  if ("low".equals(c)) return AMBER;
  return MUTED;
 }

 private boolean isUiAlive() { return !isFinishing() && !isDestroyed(); }
 private void runOnUiIfAlive(Runnable r) {
  runOnUiThread(() -> { if (isUiAlive()) r.run(); });
 }
 public void onCreate(Bundle b) {
  super.onCreate(b);
  if(b!=null){
   activeTab=b.getInt("tab",0);
   detail=b.getBoolean("detail",false);
   pending=b.getString("pending_vpn_pkg",null);
   nextReportReqCode=b.getInt("next_report_req",ReportCache.REQ_BASE-1);
  }
  final File cacheDir=getCacheDir();
  BG_EXECUTOR.execute(()->ReportCache.cleanupExpired(cacheDir,java.lang.System.currentTimeMillis()));
  getWindow().getDecorView().setLayoutDirection(Lang.ar?View.LAYOUT_DIRECTION_RTL:View.LAYOUT_DIRECTION_LTR);
  p = prefs(this);
  long curVerCode = AppVersion.code(this);
  String curVerName = AppVersion.name(this);
  long nowVerMs = java.lang.System.currentTimeMillis();
  try {
   long installed = getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime;
   if (installed > 0 && installed <= nowVerMs) nowVerMs = installed;
  } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException ignored) {}
  long prevVerCode = p.getLong("tracked_version_code", -1L);
  List<VersionHistory.Boundary> vHist = VersionHistory.decode(p.getString("version_history", ""));
  List<VersionHistory.Boundary> vNext = VersionHistory.recordIfChanged(vHist, curVerCode, curVerName, nowVerMs);
  SharedPreferences.Editor verEd = p.edit();
  if (prevVerCode <= 0L) {
   verEd.putLong("tracked_version_code", curVerCode);
  } else if (prevVerCode != curVerCode) {
   verEd.putLong("tracked_version_code", curVerCode)
    .putLong("app_version_changed_at", nowVerMs);
  }
  if (!VersionHistory.encode(vNext).equals(VersionHistory.encode(vHist))) {
   verEd.putString("version_history", VersionHistory.encode(vNext));
  }
  verEd.apply();
  final Context bootAppCtx = getApplicationContext();
  BG_EXECUTOR.execute(() -> Saver.restoreBaselineIfNeeded(bootAppCtx));
  installDiagnostics();
  String last=getSharedPreferences("diagnostics",0).getString("failure",null);
  if(last!=null){recovery(last);return;}
  try{setup();}catch(RuntimeException|LinkageError e){recovery(report(e));}
 }

 private boolean recovering;
 private static boolean installed;
 private static String report(Throwable e){
  StringBuilder sb=new StringBuilder("Plus Ultra 3.2 / Android "+Build.VERSION.SDK_INT);
  for(int i=0;i<4&&e!=null;i++,e=e.getCause()){
   sb.append("\n").append(e.getClass().getName());
   int count=0;
   for(StackTraceElement frame:e.getStackTrace()){
    if(count<2||frame.getClassName().startsWith("eg.kareem.pulse."))sb.append("\n").append(frame);
    if(++count>22)break;
   }
  }
  return sb.toString();
 }
 private void installDiagnostics(){
  if(installed)return;
  final SharedPreferences diag=getSharedPreferences("diagnostics",0);
  final Thread.UncaughtExceptionHandler prior=Thread.getDefaultUncaughtExceptionHandler();
  if(prior==null)return;
  Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
   try{diag.edit().putString("failure",report(error)).commit();}
   finally{prior.uncaughtException(thread,error);}
  });
  installed=true;
 }
 private void recovery(String trace){
  recovering=true;version++;
  ScrollView page=new ScrollView(this);
  LinearLayout body=new LinearLayout(this);
  body.setOrientation(1);body.setPadding(dp(22),dp(65),dp(22),dp(64));
  page.addView(body);page.setBackgroundColor(BG_DARK);
  body.addView(text(Lang.pick("Plus Ultra  •  Recovery Mode","Plus Ultra  •  وضع الاسترداد"),21,MINT,true,17));
  body.addView(text(Lang.pick("Failed to load part of the app. Copy the report to help identify the cause. Retrying does not erase your measurements.","تعذّر تحميل جزء من التطبيق. انسخ التقرير للمساعدة في تحديد السبب. إعادة المحاولة لا تمسح قياساتك."),16,WHITE,false,17));
  button(body,Lang.pick("Copy error report","نسخ تقرير الخطأ"),BG_DARK,MINT,0,()->{
   getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Plus Ultra",trace));msg(Lang.pick("Report copied","تم نسخ التقرير"));
  });
  button(body,Lang.pick("Retry","إعادة المحاولة"),WHITE,CARD_ALT,BORDER,()->{
   getSharedPreferences("diagnostics",0).edit().clear().apply();recreate();
  });
  if(Saver.active(this))button(body,Lang.pick("Stop saving & restore display","إيقاف التوفير واسترجاع الشاشة"),WHITE,CARD_BG,BORDER,()->{
   final Context appCtx=getApplicationContext();
   BG_EXECUTOR.execute(()->{
    try{
     Saver.run(appCtx,true);
     boolean stillActive=Saver.active(appCtx);
     runOnUiIfAlive(()->msg(stillActive?Lang.pick("Check Modify System Settings permission","راجع إذن تعديل الإعدادات"):Lang.pick("Saving stopped","تم إيقاف التوفير")));
    }catch(RuntimeException|LinkageError ex){
     android.util.Log.w("PulseK","Recovery stop Saver failed",ex);
     runOnUiIfAlive(()->msg(Lang.pick("Check Modify System Settings permission","راجع إذن تعديل الإعدادات")));
    }
   });
  });
  if(LinkPause.active!=null)button(body,Lang.pick("Restore connectivity","استرجاع الاتصال"),WHITE,CARD_BG,BORDER,()->stopService(new Intent(this,LinkPause.class)));
  TextView log=text(trace,13,MUTED,false,Gravity.LEFT);
  log.setTextIsSelectable(true);body.addView(log);setContentView(page);
 }
 private void setup(){
  store=Store.get(this);
  LinearLayout root = new LinearLayout(this);
  root.setOrientation(LinearLayout.VERTICAL);
  root.setBackgroundColor(BG_DARK);
  root.setLayoutDirection(Lang.ar?View.LAYOUT_DIRECTION_RTL:View.LAYOUT_DIRECTION_LTR);
  root.setOnApplyWindowInsetsListener((v, i) -> {
   android.graphics.Insets x = i.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
   v.setPadding(x.left + dp(16), x.top + dp(12), x.right + dp(16), x.bottom + dp(8));
   return i;
  });

  // Compact header
  LinearLayout header = new LinearLayout(this);
  header.setOrientation(LinearLayout.HORIZONTAL);
  header.setGravity(Gravity.CENTER_VERTICAL);
  header.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
  header.setPadding(dp(4), dp(2), dp(4), dp(10));
  ImageView logo=new ImageView(this);logo.setImageResource(eg.kareem.pulse.save.R.drawable.pulse);header.addView(logo,new LinearLayout.LayoutParams(dp(46),dp(46)));
  TextView brand = text("PLUS ULTRA", 18, WHITE, true, Gravity.START);
  brand.setLetterSpacing(0.108f);
  header.addView(brand, new LinearLayout.LayoutParams(0, -2, 1f));
  TextView ver=text(Lang.ar?"English":"العربية",14,MINT,true,Gravity.CENTER);
  ver.setBackground(box(CARD_BG,18,BORDER));ver.setMinHeight(dp(44));ver.setPadding(dp(14),0,dp(14),0);
  ver.setOnClickListener(v->language());
  ver.setContentDescription(Lang.ar?"Switch to English":"التبديل إلى العربية");
  header.addView(ver, new LinearLayout.LayoutParams(-2, -2));
  root.addView(header);

  // Segmented tab bar
  tabBar = new LinearLayout(this);
  tabBar.setOrientation(LinearLayout.HORIZONTAL);
  tabBar.setBackground(box(CARD_BG, 14, BORDER));
  tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
  LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(-1, -2);
  tblp.bottomMargin = dp(12);
  tblp.bottomMargin=0;tblp.topMargin=dp(6);

  // Scrollable content area
  ScrollView scroll = new ScrollView(this);
  scroll.setVerticalScrollBarEnabled(false);
  content = new LinearLayout(this);
  content.setOrientation(LinearLayout.VERTICAL);
  content.setPadding(0, 0, 0, dp(20));
  scroll.addView(content);
  root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

  root.addView(tabBar,tblp);
  setContentView(root);
 }

 protected void onResume() {
  super.onResume();
  long nowResume = java.lang.System.currentTimeMillis();
  if (p != null && nowResume - p.getLong("last_user_activity_ms", 0L) >= 60000L) {
   p.edit().putLong("last_user_activity_ms", nowResume).apply();
  }
  if(!recovering)content.post(()->{if(isUiAlive()&&!recovering){requestOptimization(false);draw();}});
  final Context appCtx = getApplicationContext();
  BG_EXECUTOR.execute(() -> {
   try {
    if (AppController.hasPendingOwnership(appCtx) && ShizukuBridge.hasShizukuPermission(appCtx)) {
     AppController.recoverPending(appCtx);
    }
    if (AppController.hasActiveLease(appCtx) && ShizukuBridge.hasShizukuPermission(appCtx)) {
     AppController.reconcileActiveLeases(appCtx);
    }
   } catch (RuntimeException ignored) {}
  });
 }

 private void toggleLearning() {
  JobScheduler jobs = getSystemService(JobScheduler.class);
  if (p.getBoolean("enabled", false)) {
   if (jobs != null) jobs.cancel(JOB_ID);
   p.edit().putBoolean("enabled", false).remove("level").remove("last").remove("predict").remove("counter").remove("minutes").remove("adaptive_interval_min").apply();
   PerfMonitor.recordScheduleIntervalMin(AdaptiveScheduler.INTERVAL_MIN_ACTIVE);
  } else {
   JobInfo j = new JobInfo.Builder(JOB_ID, new ComponentName(this, Sampler.class))
    .setPeriodic(1800000L)
    .setPersisted(true)
    .build();
   if (jobs != null && jobs.schedule(j) == JobScheduler.RESULT_SUCCESS) {
    p.edit().putBoolean("enabled", true).putInt("adaptive_interval_min", AdaptiveScheduler.INTERVAL_MIN_ACTIVE).apply();
    PerfMonitor.recordScheduleIntervalMin(AdaptiveScheduler.INTERVAL_MIN_ACTIVE);
   } else {
    msg(Lang.pick("Failed to schedule sampling","تعذّرت جدولة القياس"));
   }
  }
  draw();
 }

 private void syncBrightnessState() {
  if (!p.contains("before")) return;
  try {
   ContentResolver r = getContentResolver();
   int mode = getInt(r, SCREEN_BRIGHTNESS_MODE, 1);
   int val = getInt(r, SCREEN_BRIGHTNESS, -1);
   if (mode != 0 || val != p.getInt("after", -1)) {
    p.edit().remove("before").remove("after").apply();
   }
  } catch (Exception ignored) {
  }
 }

 private void brightness() {
  ContentResolver r = getContentResolver();
  if (!canWrite(this)) {
   new AlertDialog.Builder(this)
    .setTitle(Lang.pick("Brightness permission","إذن تعديل السطوع"))
    .setMessage(Lang.pick("Modify System Settings is optional and used only to control manual brightness. After granting it, tap the button again.","إذن تعديل إعدادات النظام اختياري ويُستخدم للتحكم في السطوع اليدوي فقط. بعد منح الإذن اضغط الزر مرة أخرى."))
    .setPositiveButton(Lang.pick("Open Settings","فتح الإعدادات"), (d, i) -> launch(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + getPackageName()))))
    .setNegativeButton(Lang.pick("Cancel","إلغاء"), null)
    .show();
   return;
  }
  syncBrightnessState();
  boolean undo = p.contains("before");
  try {
   int val = getInt(r, SCREEN_BRIGHTNESS);
   if (getInt(r, SCREEN_BRIGHTNESS_MODE) != 0) {
    msg(Lang.pick("Auto-brightness is on; no change made","السطوع التلقائي مفعّل، لم يتم التغيير"));
    return;
   }
   int target = undo ? p.getInt("before", val) : Math.max(35, Math.round(val * 0.8f));
   if (!undo && target >= val) {
    msg(Lang.pick("Brightness is already low","السطوع منخفض بالفعل"));
    return;
   }
   if (!putInt(r, SCREEN_BRIGHTNESS, target)) throw new Exception();
   if (undo) p.edit().remove("before").remove("after").apply();
   else p.edit().putInt("before", val).putInt("after", target).apply();
   draw();
  } catch (Exception e) {
   msg(Lang.pick("Couldn't adjust brightness","تعذّر تعديل السطوع"));
  }
 }

 private void requestExport(int reqCode, String mime, String fileName) {
  Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
  i.addCategory(Intent.CATEGORY_OPENABLE);
  i.setType(mime);
  i.putExtra(Intent.EXTRA_TITLE, fileName);
  try {
   startActivityForResult(i, reqCode);
  } catch (Exception e) {
   msg(Lang.pick("Couldn't open file save dialog","تعذّر فتح نافذة حفظ الملف"));
  }
 }

 private void requestImport() {
  Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
  i.addCategory(Intent.CATEGORY_OPENABLE);
  i.setType("*/*");
  try {
   startActivityForResult(i, REQ_IMPORT);
  } catch (Exception e) {
   msg(Lang.pick("Couldn't open file manager","تعذّر فتح مدير الملفات"));
  }
 }

 protected void onActivityResult(int req, int res, Intent data) {
  if(req==904){if(res==RESULT_OK)content.post(this::beginPause);else pending=null;return;}
  if(ReportCache.isReportRequest(req)){
   final File staged = ReportCache.fileFor(getCacheDir(), req);
   if(res!=RESULT_OK||data==null||data.getData()==null){
    BG_EXECUTOR.execute(()->ReportCache.deleteQuietly(staged));
    return;
   }
   final Uri uri = data.getData();
   final Context appCtx = getApplicationContext();
   BG_EXECUTOR.execute(()->{
    try(OutputStream out=appCtx.getContentResolver().openOutputStream(uri)){
     ReportCache.copyAndDelete(staged, out, java.lang.System.currentTimeMillis());
    }catch(IOException ex){
     ReportCache.deleteQuietly(staged);
     runOnUiIfAlive(()->msg(ex.getMessage()!=null&&ex.getMessage().contains("expired")
      ?Lang.pick("Report expired; please regenerate it","انتهت صلاحية التقرير؛ أعد إنشاءه")
      :Lang.pick("Save failed","فشل الحفظ")));
     return;
    }catch(Exception ex){
     ReportCache.deleteQuietly(staged);
     runOnUiIfAlive(()->msg(Lang.pick("Save failed","فشل الحفظ")));
     return;
    }
    runOnUiIfAlive(()->msg(Lang.pick("Report saved","تم حفظ التقرير")));
   });
   return;
  }
  super.onActivityResult(req, res, data);
  if (res != RESULT_OK || data == null || data.getData() == null) return;
  final Uri uri = data.getData();
  final Context appCtx = getApplicationContext();
  if(req==982){
   BG_EXECUTOR.execute(()->{
    try(InputStream in=appCtx.getContentResolver().openInputStream(uri)){
     if(in==null)throw new IOException("null stream");
     ByteArrayOutputStream buf=new ByteArrayOutputStream();byte[] tmp=new byte[4096];
     for(int n;(n=in.read(tmp))!=-1;){if(buf.size()+n>16384)throw new IOException();buf.write(tmp,0,n);}
     String raw=buf.toString("UTF-8");List<Model.Point> rows=store.loadAll();
     runOnUiIfAlive(()->previewRec(raw,rows));
    }catch(Exception ex){runOnUiIfAlive(()->msg(Lang.pick("Couldn't read recommendation; limit is 16 KB","تعذر قراءة التوصية، الحد 16 كيلوبايت")));}
   });
   return;
  }

  if (req == REQ_EXPORT_CSV || req == REQ_EXPORT_JSON) {
   final boolean asCsv = (req == REQ_EXPORT_CSV);
   BG_EXECUTOR.execute(() -> {
    try {
     List<Model.Point> rows = store.loadAll();
     String payload = asCsv ? DataCodec.toCsv(rows) : DataCodec.toJson(rows);
     try (OutputStream os = appCtx.getContentResolver().openOutputStream(uri)) {
      if (os == null) throw new IOException("null stream");
      os.write(payload.getBytes(StandardCharsets.UTF_8));
     }
     final int count = rows.size();
     runOnUiIfAlive(() -> msg(Lang.pick("Exported ","تم تصدير ") + count + Lang.pick(" samples successfully"," عينة بنجاح")));
    } catch (Exception e) {
     runOnUiIfAlive(() -> msg(Lang.pick("File export failed","فشل تصدير الملف")));
    }
   });
  } else if (req == REQ_EXPORT_FULL_BACKUP) {
   BG_EXECUTOR.execute(() -> {
    try {
     List<Model.Point> rows = store.loadAll();
     List<ChargeTracker.Session> charges = store.loadCharges();
     Map<String, AdaptiveAi.ActionRecord> ai = store.loadAiActions();
     Map<String, String> pols = AppController.getAllPolicies(appCtx);
     Set<String> wlAdd = AppController.getUserAddedWhitelist(appCtx);
     Set<String> wlRem = AppController.getUserRemovedWhitelist(appCtx);
     Map<String, ExperimentEngine.Record> exps = ExperimentStore.loadAll(appCtx);
     Managed.sync(appCtx);
     Map<String, SettingsOwnership.Entry> own = store.loadOwnership();
     BackupCodec.Bundle meta = new BackupCodec.Bundle();
     meta.appVersion = AppVersion.name(appCtx);
     meta.deviceModel = Build.MANUFACTURER + " " + Build.MODEL;
     meta.androidVersion = Build.VERSION.RELEASE;
     meta.firmwareBuild = Build.DISPLAY;
     meta.powerMode = Saver.activeMode(appCtx);
     meta.autopilotLevel = p.getInt("autopilot_level", AutopilotEngine.LEVEL_RECOMMEND);
     meta.budgetTargetPct = p.getInt("budget_target_pct", 20);
     meta.budgetChargeHour = p.getInt("budget_charge_hour", 22);
     meta.autoModeEnabled = p.getBoolean("auto_mode_enabled", false);
     meta.autoModeLock = p.getBoolean("auto_mode_lock", false);
     String payload = BackupCodec.exportV3(meta, rows, charges, ai.values(), pols, wlAdd, wlRem, exps.values(), own.values());
     try {
      org.json.JSONObject extension = new org.json.JSONObject();
      extension.put("preferences", new org.json.JSONObject(p.getAll()));
      extension.put("saving", new org.json.JSONObject(Saver.state(appCtx).getAll()));
      extension.put("tips", new org.json.JSONObject(TipsEngine.prefs(appCtx).getAll()));
      extension.put("diagnostics", DiagLog.read(appCtx));
      extension.put("recommendation", store.lastGptSummary());
      payload = payload.substring(0, payload.lastIndexOf('}')) + ",\"snapshot\":" + extension.toString() + "}";
     } catch (Exception e) {
      runOnUiIfAlive(() -> msg(Lang.pick("Couldn't save settings details","تعذر حفظ تفاصيل الإعدادات")));
      return;
     }
     try (OutputStream os = appCtx.getContentResolver().openOutputStream(uri)) {
      if (os == null) throw new IOException("null stream");
      os.write(payload.getBytes(StandardCharsets.UTF_8));
     }
     final int rs = rows.size(), cs = charges.size(), osz = own.size();
     runOnUiIfAlive(() -> msg(Lang.pick("Exported Backup v3 (","تم تصدير Backup v3 (") + rs + Lang.pick(" samples • "," عينة • ") + cs + Lang.pick(" charges • "," شحنة • ") + osz + Lang.pick(" managed settings)"," إعداد مُدار)")));
    } catch (Exception e) {
     runOnUiIfAlive(() -> msg(Lang.pick("Full backup export failed","فشل تصدير النسخة الكاملة")));
    }
   });
  } else if (req == REQ_IMPORT_FULL_BACKUP) {
   BG_EXECUTOR.execute(() -> {
    try (InputStream is = appCtx.getContentResolver().openInputStream(uri)) {
     if (is == null) throw new IOException("null stream");
     ByteArrayOutputStream bos = new ByteArrayOutputStream();
     byte[] buf = new byte[8192];
     int n;
     while ((n = is.read(buf)) > 0 && bos.size() < 8 * 1024 * 1024) bos.write(buf, 0, n);
     String raw = new String(bos.toByteArray(), StandardCharsets.UTF_8);
     final BackupCodec.Bundle bundle = BackupCodec.parse(raw);
     final String preview = Lang.pick("Version: Backup v","نسخة: Backup v") + bundle.backupVersion
      + (bundle.deviceModel.isEmpty() ? "" : (Lang.pick("\nDevice: ","\nالجهاز: ") + bundle.deviceModel + " / Android " + bundle.androidVersion))
      + Lang.pick("\n• Samples: ","\n• العينات: ") + bundle.samples.size()
      + Lang.pick("\n• Charging sessions: ","\n• جلسات الشحن: ") + bundle.charges.size()
      + Lang.pick("\n• AI actions: ","\n• إجراءات AI: ") + bundle.aiActions.size()
      + Lang.pick("\n• App policies: ","\n• سياسات التطبيقات: ") + bundle.appPolicies.size()
      + Lang.pick("\n• Experiments: ","\n• التجارب: ") + bundle.experiments.size()
      + Lang.pick("\n• Managed settings: ","\n• إعدادات مُدارة: ") + bundle.ownership.size()
      + Lang.pick("\n\nMeasurements will be imported and available policies and exceptions replaced. Restriction, experiment, and system setting logs are for documentation only.","\n\nسيتم استيراد القياسات واستبدال السياسات والاستثناءات المتاحة. سجل القيود والتجارب وإعدادات النظام للتوثيق فقط.");
     runOnUiIfAlive(() -> new AlertDialog.Builder(this)
      .setTitle(Lang.pick("Preview before import","معاينة قبل الاستيراد"))
      .setMessage(preview)
      .setPositiveButton(Lang.pick("Import now","استيراد الآن"), (d, i) -> BG_EXECUTOR.execute(() -> {
       int addedSamples = store.importPoints(bundle.samples);
       int addedCharges = store.importCharges(bundle.charges);
       if (!bundle.appPolicies.isEmpty()) AppController.replacePolicies(appCtx, bundle.appPolicies);
       if (!bundle.wlAdded.isEmpty() || !bundle.wlRemoved.isEmpty()) AppController.replaceWhitelist(appCtx, bundle.wlAdded, bundle.wlRemoved);
       runOnUiIfAlive(() -> {
        msg(Lang.pick("Imported: ","تم الاستيراد: ") + addedSamples + Lang.pick(" samples • "," عينة • ") + addedCharges + Lang.pick(" charges • "," شحنة • ") + bundle.appPolicies.size() + Lang.pick(" policies"," سياسة"));
        draw();
       });
      }))
      .setNegativeButton(Lang.pick("Cancel","إلغاء"), null)
      .show());
    } catch (Exception e) {
     runOnUiIfAlive(() -> msg(Lang.pick("Full backup import failed","فشل استيراد النسخة الكاملة")));
    }
   });
  } else if (req == REQ_IMPORT) {
   BG_EXECUTOR.execute(() -> {
    try (InputStream is = appCtx.getContentResolver().openInputStream(uri)) {
     if (is == null) throw new IOException("null stream");
     ByteArrayOutputStream bos = new ByteArrayOutputStream();
     byte[] buf = new byte[4096];
     int n;
     while ((n = is.read(buf)) > 0 && bos.size() < 4 * 1024 * 1024) {
      bos.write(buf, 0, n);
     }
     String raw = new String(bos.toByteArray(), StandardCharsets.UTF_8);
     List<Model.Point> parsed = DataCodec.parseAuto(raw);
     if (parsed.isEmpty()) {
      runOnUiIfAlive(() -> {
       msg(Lang.pick("No valid samples found in file","لم يتم العثور على عينات صالحة في الملف"));
       draw();
      });
     } else {
      int added = store.importPoints(parsed);
      final int total = parsed.size();
      runOnUiIfAlive(() -> {
       msg(Lang.pick("Imported ","تم استيراد ") + added + Lang.pick(" new samples (total read: "," عينة جديدة (إجمالي المقروء: ") + total + ")");
       draw();
      });
     }
    } catch (Exception e) {
     runOnUiIfAlive(() -> msg(Lang.pick("Failed to read file","فشل قراءة الملف")));
    }
   });
  } else if (req == REQ_EXPORT_DIAG_ZIP_PRIV || req == REQ_EXPORT_DIAG_ZIP_FULL) {
   msg(Lang.pick("Creating diagnostic archive (PlusUltra-Diagnostics ZIP)…","جارٍ إنشاء ملف التشخيص المضغوط (PulseK-Diagnostics ZIP)…"));
   final boolean fullMode = (req == REQ_EXPORT_DIAG_ZIP_FULL);
   BG_EXECUTOR.execute(() -> {
    try {
     BatteryStatsParser.Report cached = (lastStats != null && (java.lang.System.currentTimeMillis() - lastStatsTime) <= CACHED_STATS_MAX_AGE_MS) ? lastStats : null;
     long bytesWritten;
     try (OutputStream os = appCtx.getContentResolver().openOutputStream(uri)) {
      if (os == null) throw new IOException("null stream");
      bytesWritten = DiagnosticZipExporter.writeZip(appCtx, os, fullMode, !fullMode, BatteryInfo.read(appCtx), cached, store.loadAll());
     }
     final long kb = Math.round(bytesWritten / 1024.0);
     runOnUiIfAlive(() -> msg(Lang.pick("Diagnostic ZIP exported successfully (","تم تصدير ZIP التشخيصي بنجاح (") + kb + " KB)"));
    } catch (Exception ex) {
     runOnUiIfAlive(() -> msg(Lang.pick("Failed to create diagnostic ZIP: ","تعذّر إنشاء ZIP التشخيصي: ") + ex.getMessage()));
    }
   });
  } else if (req == REQ_IMPORT_BATTERYSTATS) {
   BG_EXECUTOR.execute(() -> {
    try (InputStream is = appCtx.getContentResolver().openInputStream(uri)) {
     if (is == null) throw new IOException("null stream");
     ByteArrayOutputStream bos = new ByteArrayOutputStream();
     byte[] buf = new byte[8192];
     int n;
     while ((n = is.read(buf)) > 0 && bos.size() < 4 * 1024 * 1024) {
      bos.write(buf, 0, n);
     }
     String raw = new String(bos.toByteArray(), StandardCharsets.UTF_8);
     BatteryStatsParser.Report rep = BatteryStatsParser.parse(raw, appCtx.getPackageName());
     if (!rep.hasData()) {
      runOnUiIfAlive(() -> {
       msg(Lang.pick("File does not contain a valid batterystats report","الملف لا يحتوي على تقرير batterystats صالح"));
       draw();
      });
     } else {
      if (lastStats != null) prevStats = lastStats;
      lastStats = rep;
      // Imported reports are for display only.
      lastRawBsHeader = firstLines(raw, 12);
      lastStatsSource = Lang.pick("Imported file","ملف مستورد");
      lastStatsTime = java.lang.System.currentTimeMillis();
      lastStatsImported = true;
      final int appsCnt = rep.topApps.size(), locksCnt = rep.partialLocks.size();
      runOnUiIfAlive(() -> {
       activeTab = 3; detail = true;
       msg(Lang.pick("Report analyzed: ","تم تحليل التقرير: ") + appsCnt + Lang.pick(" apps • "," تطبيق • ") + locksCnt + " wakelock");
       draw();
      });
     }
    } catch (Exception e) {
     runOnUiIfAlive(() -> msg(Lang.pick("Failed to read batterystats report","فشل قراءة تقرير batterystats")));
    }
   });
  }
 }

 private void renderTabs() {
  tabBar.removeAllViews();
  String[] names=Lang.ar?new String[]{"الرئيسية","الطيار","تطبيقات","التحليل","المزيد"}:new String[]{"Home","Pilot","Apps","Stats","More"};
  for (int i = 0; i < names.length; i++) {
   final int idx = i;
   boolean active = (activeTab == i);
   TextView t = text(names[i], 12, active ? BG_DARK : MUTED, active, Gravity.CENTER);
   t.setMinHeight(dp(48));t.setSelected(active);t.setPadding(dp(1),dp(6),dp(1),dp(6));
   if (active) t.setBackground(box(MINT, 11, 0));
   t.setOnClickListener(v -> {
    if (activeTab != idx||detail) {
     detail=false;
     activeTab = idx; ((ScrollView)content.getParent()).scrollTo(0,0);
     draw();
    }
   });
   tabBar.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
  }
 }

 String pending;
 int version;
 void beginPause(){
  if(pending==null)return;
  try{
   if(!LinkPause.eligible(this,pending)){pending=null;msg(Lang.pick("This app is not eligible for temporary pause","هذا التطبيق غير مؤهل لإيقاف الاتصال المؤقت"));return;}
   if(LinkPause.occupied(this)){pending=null;msg(Lang.pick("A VPN is already active","فيه VPN شغال بالفعل"));return;}
   Intent consent=android.net.VpnService.prepare(this);
   if(consent!=null){startActivityForResult(consent,904);return;}
   startForegroundService(new Intent(this,LinkPause.class).setAction("pause").putExtra("target",pending));
   pending=null;
   content.postDelayed(()->{if(isUiAlive()){((ScrollView)content.getParent()).scrollTo(0,0);draw();}},900);
  }catch(Exception ex){pending=null;msg(Lang.pick("Couldn't start connection control","تعذّر تشغيل التحكم في الاتصال"));}
 }
 public void onRequestPermissionsResult(int code,String[] perms,int[] results){
  super.onRequestPermissionsResult(code,perms,results);
  if(code==903&&results.length>0&&results[0]==0)beginPause();
  else if(code==903)msg(Lang.pick("Enable notifications to show the restore button","فعّل الإشعارات لعرض زر الاسترجاع"));
  else if(code==905){
   if(results.length>0&&results[0]==0)msg(Lang.pick("Smart alerts enabled","تم تفعيل التنبيهات الذكية"));
   else msg(Lang.pick("Notification permission not granted","لم يتم منح إذن الإشعارات"));
   draw();
  }
 }
 void confirmPause(String pkg){
  new AlertDialog.Builder(this).setTitle(Lang.pick("Pause internet for ~30 minutes?","إيقاف الإنترنت لمدة 30 دقيقة تقريبًا؟"))
   .setMessage(pkg+Lang.pick("\nInternet will be blocked for this app even while open. Messages and sync may be delayed. Avoid important apps. Uses a local VPN without reading or sending traffic contents. Restore may be delayed during Doze. Stop it anytime from the notification or Home. Savings are not guaranteed.","\nهيتوقف الإنترنت للتطبيق ده حتى لو فتحته. الرسائل والمزامنة ممكن تتأخر. تجنب التطبيقات المهمة. بنستخدم VPN محلي بدون قراءة أو إرسال محتوى الاتصال. ممكن الاسترجاع يتأخر أثناء سكون الهاتف. تقدر توقفه من الإشعار أو الرئيسية. الوفر مش مضمون."))
   .setNegativeButton(Lang.pick("Cancel","إلغاء"),null).setPositiveButton(Lang.pick("Continue","متابعة"),(d,i)->{
    pending=pkg;
    if(Build.VERSION.SDK_INT>=33&&checkSelfPermission("android.permission.POST_NOTIFICATIONS")!=0)
     requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},903);
    else beginPause();
   }).show();
 }
 void restoreButton(){
  if(LinkPause.active!=null)button(content,Lang.pick("Restore internet now • ","استرجاع الإنترنت الآن • ")+LinkPause.active,WHITE,CARD_ALT,CORAL,()->{
   stopService(new Intent(this,LinkPause.class));content.postDelayed(this::draw,350);
  });
 }
 boolean allowed(){
  return getSystemService(AppOpsManager.class).unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,android.os.Process.myUid(),getPackageName())==AppOpsManager.MODE_ALLOWED;
 }
 void access(){
  try{startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS,Uri.parse("package:"+getPackageName())));}
  catch(Exception ex){launch(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));}
 }
 void apps(List<Model.Point> rows){
  int tick=version;
  LinearLayout c=card(content,CARD_BG,14,14,10);
  c.addView(text(Lang.pick("App review  •  last 7 days as available","مراجعة التطبيقات  •  آخر 7 أيام حسب المتاح"),16,MINT,true,Gravity.START));
  button(c,allowed()?Lang.pick("Manage usage access","إدارة إذن الاستخدام"):Lang.pick("Allow usage history access","السماح بقراءة سجل الاستخدام"),WHITE,CARD_ALT,BORDER,this::access);
  if(!allowed())return;
  TextView summary=text(Lang.pick("Comparing usage log with battery measurements…","بنقارن السجل بقياسات البطارية…"),14,WHITE,false,Gravity.START);c.addView(summary);
  new Thread(()->{
   try{
    long now=java.lang.System.currentTimeMillis(),start=now-604800000L;
    android.app.usage.UsageEvents events=getSystemService(android.app.usage.UsageStatsManager.class).queryEvents(start,now);
    android.app.usage.UsageEvents.Event e=new android.app.usage.UsageEvents.Event();
    History h=new History();Review review=new Review();
    boolean more=events.getNextEvent(e);
    ArrayList<Model.Point> windows=new ArrayList<>(rows);
    windows.sort(Comparator.comparingLong(pt->pt.timestamp));
    long previous=start;
    for(Model.Point pt:windows){
     long from=pt.timestamp-pt.durationMin*60000L;
     if(from<previous-30000||pt.timestamp>now||pt.durationMin<25||pt.durationMin>120)continue;
     while(more&&e.getTimeStamp()<from){feed(h,e);more=events.getNextEvent(e);}
     h.split(Math.max(previous,from));h.period.clear();
     while(more&&e.getTimeStamp()<pt.timestamp){feed(h,e);more=events.getNextEvent(e);}
     h.split(pt.timestamp);review.add(pt,h.period);previous=pt.timestamp;
    }
    while(more){feed(h,e);more=events.getNextEvent(e);}
    h.end(now);
    ArrayList<String> order=new ArrayList<>(h.totals.keySet());
    order.sort((x,y)->{
     boolean a=review.apps.containsKey(x)&&review.apps.get(x).flag(),b=review.apps.containsKey(y)&&review.apps.get(y).flag();
     return a==b?Long.compare(h.totals.get(y),h.totals.get(x)):Boolean.compare(b,a);
    });
    SimpleDateFormat f=new SimpleDateFormat("dd/MM HH:mm",Locale.US);
    String desc=h.first<0?Lang.pick("No events available","لا توجد أحداث متاحة"):f.format(new Date(h.first))+" — "+f.format(new Date(h.last))+Lang.pick("\nInteractive screen ","\nالشاشة التفاعلية ")+fmtDuration(h.screenTime/60000.0)+Lang.pick(" • Activations "," • مرات التنشيط ")+h.wakes;
    runOnUiThread(()->{
     if(tick!=version||isDestroyed()||!allowed())return;
     summary.setText(desc+Lang.pick("\nPrioritized by repeated high drain then usage time. Figures cover the whole device during those intervals and do not prove a specific app caused it.","\nالأولوية للسحب المرتفع المتكرر ثم وقت الاستخدام. الأرقام تخص الجهاز كله أثناء الفترات، ولا تثبت مسؤولية تطبيق بعينه."));
     int count=0;
     boolean anyFlagged=false;
     lastReview=review;
     lastFgTotals=new HashMap<>(h.totals);
     lastWakes7d=h.wakes;
     for(String pkg:order){
      if(pkg.equals(getPackageName())||h.totals.get(pkg)<60000)continue;
      String name=pkg;
      try{name=getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg,0)).toString();}catch(Exception ignored){}
      Review.Record r=review.apps.get(pkg);
      boolean flagged=r!=null&&r.flag();
      boolean wl=AppController.isProtected(this,pkg);
      if(flagged&&!wl)anyFlagged=true;
      String caption=(wl?Lang.pick("Protected  • ","محمي  •  "):(flagged?Lang.pick("Review  • ","راجع  •  "):""))+name+"   "+fmtDuration(h.totals.get(pkg)/60000.0);
      if(r!=null)caption+=Lang.pick("\nHigh drain in ","\nسحب مرتفع في ")+r.high+Lang.pick(" of "," من ")+r.seen+Lang.pick(" intervals • avg "," فترات • المتوسط ")+fmt(r.sum/r.seen)+Lang.pick(" %/hr"," نقطة/س");
      button(c,caption,wl?MINT:(flagged?AMBER:WHITE),CARD_ALT,BORDER,()->new AlertDialog.Builder(this)
       .setTitle(pkg).setMessage(wl?Lang.pick("This app is protected in Smart Whitelist to prevent delayed notifications or calls.","هذا التطبيق محمي داخل Smart Whitelist حتى لا تتأخر الإشعارات أو المكالمات."):Lang.pick("For persistent restriction, open App Info > Battery and choose Restricted if available, or use Shizuku from the Optimization tab.","للتقييد المستمر افتح معلومات التطبيق ثم البطارية واختر مقيّد إن توفر، أو استخدم Shizuku من تبويب التحسين."))
       .setPositiveButton(Lang.pick("App Info","معلومات التطبيق"),(d,i)->launch(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+pkg))))
       .setNeutralButton(!wl&&LinkPause.active==null&&LinkPause.eligible(this,pkg)?Lang.pick("Pause internet temporarily","إيقاف الإنترنت مؤقتًا"):null,(d,i)->confirmPause(pkg))
       .setNegativeButton(Lang.pick("Back","رجوع"),null).show());
      if(++count==8)break;
     }
     p.edit().putBoolean("has_flagged_apps",anyFlagged).apply();
     c.addView(text(Lang.pick("Tap an app to manage it. An interval counts if the app was visible for at least 25% of it. Flagging requires at least 3 high-drain intervals representing 50% or more of its intervals.","اضغط على التطبيق للتحكم. بنحسب الفترة لو التطبيق ظاهر ربع مدتها على الأقل. الترشيح يتطلب 3 فترات مرتفعة على الأقل تمثل نصف فتراته أو أكثر."),12,MUTED,false,Gravity.START));
    });
   }catch(Exception ex){runOnUiThread(()->summary.setText(Lang.pick("Couldn't read usage history","تعذّر قراءة سجل الاستخدام")));}
  }).start();
 }
 static void feed(History h,android.app.usage.UsageEvents.Event e){h.add(e.getTimeStamp(),e.getEventType(),e.getPackageName(),e.getClassName());}

 protected void onSaveInstanceState(Bundle out){super.onSaveInstanceState(out);out.putInt("tab",activeTab);out.putBoolean("detail",detail);out.putInt("next_report_req",nextReportReqCode);if(pending!=null)out.putString("pending_vpn_pkg",pending);}
 protected void attachBaseContext(Context c){
  android.content.res.Configuration cfg=new android.content.res.Configuration(c.getResources().getConfiguration());
  Lang.ar=prefs(c).getBoolean("plus_arabic",false);
  Locale loc=new Locale(Lang.ar?"ar":"en");cfg.setLocale(loc);cfg.setLayoutDirection(loc);
  super.attachBaseContext(c.createConfigurationContext(cfg));
 }
 private boolean detail=false;
 private String tr(String en,String ar){return Lang.pick(en,ar);}
 private void jump(int tab,boolean expanded){
  activeTab=tab;detail=expanded;((ScrollView)content.getParent()).scrollTo(0,0);draw();
 }
 public void onBackPressed(){
  if(!recovering&&(detail||activeTab!=0)){jump(detail?activeTab:0,false);return;}
  super.onBackPressed();
 }
 private void language(){
  p.edit().putBoolean("plus_arabic",!Lang.ar).apply();
  Lang.ar=!Lang.ar;
  TipsEngine.reloadLanguage();PulseWidget.updateAll(this);recreate();
 }
 private String modeName(int id){
  return Lang.ar?new String[]{"الأداء","ذكي","العمل","الليل","أقصى توفير","الألعاب","الجيب","المواصلات","ديناميكي","تنبؤي","توفير 120Hz","الطيار الآلي","السكون التكيفي"}[PowerMode.normalize(id)]:PowerMode.of(id).label;
 }
 private void pickMode(){
  String[] names=new String[PowerMode.ALL.length];int pos=0;
  for(int i=0;i<names.length;i++){names[i]=modeName(PowerMode.ALL[i]);if(PowerMode.ALL[i]==Saver.activeMode(this))pos=i;}
  new AlertDialog.Builder(this).setTitle(tr("Power mode","وضع الطاقة")).setSingleChoiceItems(names,pos,(d,i)->{
   int id=PowerMode.ALL[i];d.dismiss();
   new AlertDialog.Builder(this).setTitle(modeName(id)).setMessage(PowerMode.of(id).desc)
    .setPositiveButton(tr("Use mode","اختيار"),(a,k)->{Saver.setMode(this,id);draw();})
    .setNegativeButton(android.R.string.cancel,null).show();
  }).setNegativeButton(android.R.string.cancel,null).show();
 }
 private void route(String title,String sub,Runnable open){
  LinearLayout tile=card(content,CARD_BG,16,14,10);
  tile.setClickable(true);tile.setFocusable(true);tile.setOnClickListener(v->open.run());
  LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);
  row.addView(text(title,16,WHITE,true,Gravity.START),new LinearLayout.LayoutParams(0,-2,1f));
  row.addView(text(Lang.ar?"‹":"›",22,MINT,true,Gravity.END));tile.addView(row);
  tile.addView(text(sub,13,MUTED,false,Gravity.START));
 }
 private void dashboard(BatteryInfo.Snapshot b,List<Model.Point> rows){
  boolean running=Saver.active(this),stopped=p.getBoolean("autopilot_stop",false);
  boolean learn=p.getBoolean("enabled",false);
  int m=Saver.activeMode(this);
  if(activeTab==0){
   LinearLayout hero=card(content,CARD_BG,12,12,12);
   hero.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{0xff163362,0xff0b2148,0xff101b39}));
   ((GradientDrawable)hero.getBackground()).setCornerRadius(dp(26));
   boolean watching=m==PowerMode.AI_AUTOPILOT&&p.getInt("autopilot_level",1)<2;
   String status=stopped?tr("Automation paused","التحكم متوقف"):b.isChargingOrFull()?tr("Charging","جارٍ الشحن"):running&&watching?tr("Monitoring only","مراقبة فقط"):running?tr("Saver enabled","التوفير مفعّل"):tr("On battery","على البطارية");
   hero.addView(text(status,14,MINT,true,Gravity.CENTER));
   hero.addView(new BoltView(this,b.level),new LinearLayout.LayoutParams(-1,dp(201)));
   String temp=Double.isFinite(b.tempC)?String.format(Locale.US,"%.1f°C",b.tempC):"—";
   hero.addView(text(temp+"    •    "+b.networkLabel(),13,WHITE,false,Gravity.CENTER));
   View gap=new View(this);hero.addView(gap,new LinearLayout.LayoutParams(-1,dp(14)));
   if((stopped||watching)&&!running)button(hero,tr("Review Pilot settings","مراجعة إعدادات الطيار"),BG_DARK,MINT,0,()->jump(1,false));
   else button(hero,running?tr("Stop & restore","إيقاف واسترجاع"):tr("Start battery saver","تشغيل التوفير"),BG_DARK,running?0xffa9cfff:MINT,0,this::changeSaver);
   if(watching||stopped)hero.addView(text(stopped?tr("Emergency stop is on","الإيقاف الطارئ مفعّل"):tr("Pilot is set to monitoring or advice only.","الطيار مضبوط على المراقبة أو التوصيات فقط."),12,AMBER,false,Gravity.CENTER));
   route(tr("Power mode","وضع الطاقة"),modeName(m)+(p.getBoolean("auto_mode_enabled",false)?tr("  ·  Auto","  ·  تلقائي"):""),this::pickMode);
   IntervalEngine.Summary day=IntervalEngine.summarize(rows,System.currentTimeMillis()-86400000L);
   route(tr("Last 24 hours","آخر ٢٤ ساعة"),day.totalMin>0?String.format(Locale.US,tr("%.2f%% per hour  ·  %d min recorded","%.2f%% في الساعة  ·  %d دقيقة مسجلة"),day.allRate,day.totalMin):tr("No readings yet. Enable local learning.","لا توجد قراءات بعد. شغّل التعلّم المحلي."),()->jump(3,false));
   route(tr("Local learning","التعلم المحلي"),learn?tr("On  ·  Manage sampling","مفعّل  ·  إدارة القياس"):tr("Off  ·  Set up sampling","متوقف  ·  إعداد القياس"),()->jump(1,false));
   route(tr("All battery controls","كل أدوات البطارية"),tr("Forecast, screen controls and history","التوقعات وإعدادات الشاشة والسجل"),()->jump(0,true));
  }else if(activeTab==1){
   route(tr("Local learning","التعلّم المحلي"),learn?tr("Tap to pause scheduled measurements","اضغط لإيقاف القياس الدوري"):tr("Tap to learn from battery readings on this phone","اضغط لتفعيل القياس المحلي على الجهاز"),this::toggleLearning);
   drawAutopilotTab(b,rows);
  }else if(activeTab==2){
   route(tr("App policies","سياسات التطبيقات"),tr("Choose which apps to protect or manage","حدد التطبيقات المحمية وسياسة كل تطبيق"),this::showAppPolicyEditor);
   route(tr("Scan battery use","فحص الاستهلاك"),tr("Read system data using Shizuku or DUMP","قراءة بيانات النظام باستخدام Shizuku أو DUMP"),()->runBatteryStatsScan(true));
   route(tr("Manage apps","إدارة التطبيقات"),tr("Drain scores, background activity and connections","تقييم الاستهلاك ونشاط الخلفية والاتصال"),()->jump(2,true));
  }else if(activeTab==3){
   IntervalEngine.Summary day=IntervalEngine.summarize(rows,System.currentTimeMillis()-86400000L);
   LinearLayout panel=card(content,CARD_ALT,16,16,12);
   panel.addView(text(tr("Recorded drain  ·  24h","السحب المسجل  ·  ٢٤ ساعة"),17,MINT,true,Gravity.START));
   double[] rate={day.screenOnRate,day.screenOffRate,day.mixedRate,day.wifiRate,day.cellRate};
   int[] minutes={day.screenOnMin,day.screenOffMin,day.mixedMin,day.wifiMin,day.cellMin};
   String[] labels=Lang.ar?new String[]{"شاشة مفتوحة","شاشة مغلقة","مختلط","واي فاي","بيانات الهاتف"}:new String[]{"Screen on","Screen off","Mixed","Wi-Fi","Mobile data"};
   for(int i=0;i<rate.length;i++){
    TextView cell=text(labels[i]+"    "+(minutes[i]>0?String.format(Locale.US,"%.2f%%/h   ·   %d min",rate[i],minutes[i]):"—"),14,WHITE,false,Gravity.START);
    cell.setPadding(0,dp(14),0,dp(4));panel.addView(cell);
    View bar=new View(this);bar.setBackground(box(i%2==0?TEAL:MINT,3,0));
    if(rate[i]>0)panel.addView(bar,new LinearLayout.LayoutParams(dp((int)Math.min(190,rate[i]*13+2)),dp(4)));
   }
   route(tr("Full analysis","التحليل الكامل"),tr("Charts, deep sleep and savings estimates","الرسوم والسكون وتقدير التوفير"),()->jump(3,true));
   route(tr("System scan","فحص النظام"),tr("Read the current battery cycle","تحليل دورة البطارية الحالية"),()->runBatteryStatsScan(true));
  }else{
   route(tr("Language","اللغة"),Lang.ar?"العربية  →  English":"English  →  العربية",this::language);
   route(tr("Permissions & tools","الصلاحيات والأدوات"),tr("Shizuku, ADB, experiments and system settings","التجارب وإعدادات النظام وShizuku وADB"),()->jump(1,true));
   route(tr("Data & reports","البيانات والتقارير"),tr("Backup, restore, diagnostics and sharing","النسخ الاحتياطي والاسترجاع والتشخيص والمشاركة"),()->jump(4,true));
   content.addView(text("PLUS ULTRA    /    "+AppVersion.name(this),12,MUTED,true,Gravity.CENTER));
  }
 }

 private void draw(){
  if(recovering)return;
  try{renderPage();}catch(RuntimeException|LinkageError ex){recovery(report(ex));}
 }
 private void drawAndOptimize(){
  requestOptimization(true);
  draw();
 }
 private void requestOptimization(boolean force) {
  final long now = java.lang.System.currentTimeMillis();
  if (!optCoord.request(force, now)) return;
  scheduleOptimizationDrain();
 }
 private void scheduleOptimizationDrain() {
  final Context appCtx = getApplicationContext();
  BG_EXECUTOR.execute(() -> {
   boolean ranAny = false;
   try {
    // Do NOT check renderCoord.isLatest(): UI navigation must never cancel optimization.
    if (optCoord.claimNextRun(java.lang.System.currentTimeMillis())) {
     boolean ok = true;
     try {
      sample(appCtx);
     } catch (RuntimeException | LinkageError ex) {
      ok = false;
      android.util.Log.w("PulseK", "Background sample failed", ex);
     }
     try {
      Saver.run(appCtx, false);
     } catch (RuntimeException | LinkageError ex) {
      ok = false;
      android.util.Log.w("PulseK", "Background Saver.run failed", ex);
     }
     optCoord.markExecuted(java.lang.System.currentTimeMillis(), ok);
     ranAny = true;
    }
   } catch (RuntimeException | LinkageError ex) {
    android.util.Log.w("PulseK", "Background optimization pass failed", ex);
   } finally {
    if (optCoord.finishRunAndShouldContinue(java.lang.System.currentTimeMillis())) {
     scheduleOptimizationDrain();
    }
   }
   if (ranAny) {
    runOnUiIfAlive(() -> { if (!recovering) draw(); });
   }
  });
 }
 private void renderPage() {
  version = renderCoord.nextGen();
  renderTabs();
  if (!renderCoord.tryAcquireRun()) return;
  scheduleRenderPass();
 }
 private void scheduleRenderPass() {
  final int gen = renderCoord.currentGen();
  final int tab = activeTab;
  final boolean showDetail = detail;
  final Context appCtx = getApplicationContext();
  BG_EXECUTOR.execute(() -> {
   try {
    if (!renderCoord.isLatest(gen)) return;
    final BatteryInfo.Snapshot snap = BatteryInfo.read(appCtx);
    final List<Model.Point> rows;
    final List<ChargeTracker.Session> charges;
    try {
     rows = store.loadAll();
     if (!renderCoord.isLatest(gen)) return;
     charges = (showDetail && tab == 3) ? store.loadCharges() : Collections.emptyList();
    } catch (RuntimeException | LinkageError ex) {
     final String trace = report(ex);
     runOnUiIfAlive(() -> { if (!recovering) recovery(trace); });
     return;
    }
    if (!renderCoord.isLatest(gen)) return;
    LocalMl.ModelState mlState = null;
    ForecastEngine.ErrorLog fcLog = null;
    if (showDetail && (tab == 0 || tab == 3)) {
     try {
      mlState = getCachedMlState(Main.this, store, rows);
      fcLog = getForecastErrorLog(Main.this);
     } catch (RuntimeException | LinkageError ex) {
      android.util.Log.w("PulseK", "Background LocalMl evaluation failed", ex);
      mlState = new LocalMl.ModelState();
      fcLog = new ForecastEngine.ErrorLog();
     }
    }
    if (!renderCoord.isLatest(gen)) return;
    final LocalMl.ModelState finalMlState = mlState;
    final ForecastEngine.ErrorLog finalFcLog = fcLog;
    runOnUiIfAlive(() -> {
     if (!renderCoord.isLatest(gen) || recovering || content == null) return;
     try {
      renderCharges = charges;
      renderMlState = finalMlState;
      renderForecastLog = finalFcLog != null ? finalFcLog : new ForecastEngine.ErrorLog();
      syncBrightnessState();
      renderTabs();
      content.removeAllViews();
      restoreButton();
      if (!showDetail) { dashboard(snap, rows); return; }
      button(content, tr("Back to summary","رجوع للملخص"), MINT, CARD_BG, BORDER, () -> jump(activeTab, false));
      if (activeTab == 0) drawOverview(snap, rows);
      else if (activeTab == 1) drawAutopilotTab(snap, rows);
      else if (activeTab == 2) drawApplicationsTab(snap, rows);
      else if (activeTab == 3) drawAnalytics(snap, rows);
      else drawSettingsTab(snap, rows);
     } catch (RuntimeException | LinkageError ex) {
      recovery(report(ex));
     }
    });
   } catch (RuntimeException | LinkageError ex) {
    final String trace = report(ex);
    runOnUiIfAlive(() -> { if (!recovering) recovery(trace); });
   } finally {
    if (renderCoord.finishRunAndShouldRerun()) {
     scheduleRenderPass();
    }
   }
  });
 }

 private void changeSaver(){
  if(!canWrite(this)){
   new AlertDialog.Builder(this).setTitle(Lang.pick("Modify display settings","تعديل إعدادات الشاشة"))
    .setMessage(Lang.pick("Allow Modify System Settings, then return and tap again. Changes apply only to screen timeout and manual brightness.","اسمح بتعديل إعدادات النظام، وارجع واضغط الزر تاني. التغيير يخص مهلة الشاشة والسطوع اليدوي فقط."))
    .setPositiveButton(Lang.pick("Open Settings","فتح الإعدادات"),(d,i)->launch(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,Uri.parse("package:"+getPackageName()))))
    .setNegativeButton(Lang.pick("Back","رجوع"),null).show();return;
  }
  if(Saver.active(this)){
   final boolean auto=Saver.state(this).getBoolean("started",false);
   final Context appCtx=getApplicationContext();
   BG_EXECUTOR.execute(()->{
    try{
     Saver.run(appCtx,true);
     final boolean stopped=!Saver.active(appCtx);
     runOnUiIfAlive(()->{
      if(stopped&&auto&&p.getBoolean("enabled",false))toggleLearning();
      else draw();
     });
    }catch(RuntimeException|LinkageError ex){
     final String trace=report(ex);
     runOnUiIfAlive(()->{if(!recovering)recovery(trace);});
    }
   });
   return;
  }
  new AlertDialog.Builder(this).setTitle(Lang.pick("Enable Adaptive Saver","تفعيل التوفير المتكيّف"))
   .setMessage(Lang.pick("Enables periodic sampling and lowers screen timeout to 30s and manual brightness by up to 15%. At 20% charge or high drain, timeout drops to 15s and brightness by up to 30%. Auto-brightness and refresh rate are unchanged. Restores on charging or stop. Turn off before uninstalling.","هنفعّل القياس الدوري ونقلّل مهلة الشاشة لحد 30 ثانية والسطوع اليدوي بنسبة تصل لـ15٪. عند 20٪ شحن أو سحب مرتفع المهلة توصل لـ15 ثانية والخفض لـ30٪. السطوع التلقائي والتردد دون تغيير. الاسترجاع عند رصد الشحن أو إيقاف الوضع. أوقف الوضع قبل حذف التطبيق."))
   .setPositiveButton(Lang.pick("Enable now","تفعيل الآن"),(d,i)->{
    boolean start=!p.getBoolean("enabled",false);
    if(start)toggleLearning();
    if(!p.getBoolean("enabled",false))return;
    Saver.start(this);
    Saver.state(this).edit().putBoolean("started",start).apply();
    draw();
   }).setNegativeButton(Lang.pick("Back","رجوع"),null).show();
 }
 private void savingCard(){
  boolean enabled=Saver.active(this);
  LinearLayout c=card(content,CARD_ALT,14,12,10);
  c.addView(text(Lang.pick("Adaptive Saver","التوفير المتكيّف"),17,MINT,true,Gravity.START));
  TextView t=text(enabled?Saver.state(this).getString("status",Lang.pick("Checking","جارٍ التحقق")):Lang.pick("Reduces screen timeout and manual brightness while preserving refresh rate.","تقليل مهلة الشاشة والسطوع اليدوي مع الحفاظ على معدل التحديث."),14,WHITE,false,Gravity.START);
  t.setPadding(0,dp(7),0,dp(10));c.addView(t);
  button(c,enabled?Lang.pick("Stop & restore settings","إيقاف واسترجاع الإعدادات"):Lang.pick("Enable saver now","تفعيل التوفير الآن"),BG_DARK,enabled?AMBER:MINT,0,this::changeSaver);
  if(enabled)c.addView(text(Lang.pick("Checks on app open and periodically as allowed by Android. Manual changes take priority.","فحص عند فتح التطبيق ودوريًا حسب سماح النظام. التعديلات اليدوية لها الأولوية."),12,MUTED,false,Gravity.START));
 }

 private void drawOverview(BatteryInfo.Snapshot snap, List<Model.Point> rows) {
  boolean on = p.getBoolean("enabled", false);
  boolean charging = snap.isChargingOrFull();
  double lastRate = p.getFloat("last", -1);
  Object elapsed=p.getAll().get("minutes");
  long lastMin=elapsed instanceof Number?((Number)elapsed).longValue():0;

  // Hero Ring
  LinearLayout hero = new LinearLayout(this);
  hero.setOrientation(LinearLayout.VERTICAL);
  hero.setGravity(Gravity.CENTER);
  hero.setPadding(0, dp(2), 0, dp(8));
  Charts.GaugeRingView gauge = new Charts.GaugeRingView(this);
  gauge.setState(snap.level, charging, snap.saver);
  hero.addView(gauge);
  TextView statusLine = text(
   snap.statusLabel() + "  •  " + (snap.saver == 1 ? Lang.pick("Saver active","التوفير مفعّل") : Lang.pick("Saver off","التوفير متوقف"))
    + "  •  " + snap.networkLabel(),
   12, MUTED, false, Gravity.CENTER
  );
  hero.addView(statusLine);
  content.addView(hero);

  // Anomaly Drain Alert banner (Local ML)
  double ovPred = p.getFloat("evaluated_forecast", -1f);
  if (lastRate >= 0 && ovPred >= 0) {
   LocalMl.Anomaly an = LocalMl.detectAnomaly(lastRate, ovPred);
   if (an.abnormal) {
    LinearLayout alertCard = card(content, CARD_ALT, 13, 10, 10);
    alertCard.addView(text(Lang.pick("⚠ Sudden drain alert (Local ML)","⚠ تنبيه استنزاف مفاجئ (Local ML)"), 13, CORAL, true, Gravity.START));
    alertCard.addView(text(an.message, 12, WHITE, false, Gravity.START));
   }
  }
  String lastMorning = SleepSnapshot.lastMorningReport(this);
  if (lastMorning != null && !lastMorning.isEmpty()) {
   LinearLayout mrCard = card(content, CARD_BG, 12, 10, 10);
   mrCard.addView(text(Lang.pick("Latest morning sleep summary","آخر ملخص نوم صباحي"), 12, TEAL, true, Gravity.START));
   mrCard.addView(text(lastMorning, 11, WHITE, false, Gravity.START));
  }

  float curHz = currentDisplayHz();
  // 11 Operating Modes selector card
  int curMode = Saver.activeMode(this);
  PowerMode.Profile curProfile = PowerMode.of(curMode);
  boolean autoModeFlag = p.getBoolean("auto_mode_enabled", false);
  LinearLayout modeCard = card(content, CARD_BG, 12, 10, 10);
  LinearLayout mHead = new LinearLayout(this);
  mHead.setOrientation(LinearLayout.HORIZONTAL);
  mHead.setGravity(Gravity.CENTER_VERTICAL);
  mHead.addView(text(Lang.pick("Power mode","وضع التشغيل") + (autoModeFlag ? Lang.pick(" (auto)"," (تلقائي)") : ""), 13, MINT, true, Gravity.START), new LinearLayout.LayoutParams(0, -2, 1f));
  String hzStr = curProfile.keep120Hz ? (curHz > 0 ? String.format(Locale.US, Lang.pick("120Hz (now %.0fHz)","120Hz (الآن %.0fHz)"), curHz) : Lang.pick("120Hz preserved ✓","120Hz محفوظ ✓")) : Lang.pick("Extreme saving","أقصى توفير");
  TextView hzBadge = text(hzStr, 11, curProfile.keep120Hz ? MINT : AMBER, true, Gravity.CENTER);
  hzBadge.setBackground(box(CARD_ALT, 9, BORDER));
  hzBadge.setPadding(dp(8), dp(2), dp(8), dp(2));
  mHead.addView(hzBadge, new LinearLayout.LayoutParams(-2, -2));
  modeCard.addView(mHead);

  HorizontalScrollView hsv = new HorizontalScrollView(this);
  hsv.setHorizontalScrollBarEnabled(false);
  LinearLayout strip = new LinearLayout(this);
  strip.setOrientation(LinearLayout.HORIZONTAL);
  strip.setPadding(0, dp(8), 0, dp(4));
  for (int mId : PowerMode.ALL) {
   PowerMode.Profile mp = PowerMode.of(mId);
   boolean sel = (mId == curMode);
   TextView chip = text(mp.label, 12, sel ? BG_DARK : WHITE, sel, Gravity.CENTER);
   chip.setBackground(box(sel ? MINT : CARD_ALT, 12, sel ? 0 : BORDER));
   chip.setPadding(dp(12), dp(7), dp(12), dp(7));
   LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
   clp.setMarginEnd(dp(6));
   chip.setOnClickListener(v -> {
    Saver.setMode(this, mId);
    drawAndOptimize();
   });
   strip.addView(chip, clp);
  }
  hsv.addView(strip);
  modeCard.addView(hsv);
  TextView mDesc = text(curProfile.desc, 11, MUTED, false, Gravity.START);
  mDesc.setPadding(0, dp(2), 0, 0);
  modeCard.addView(mDesc);

  // v3.2 Personalized Context & Battery Budget Card
  Calendar ovCal = Calendar.getInstance();
  String ovCtx = ContextEngine.detect(ovCal.get(Calendar.DAY_OF_WEEK), ovCal.get(Calendar.HOUR_OF_DAY), ovCal.get(Calendar.MINUTE),
   charging, snap.screenOn == 1, snap.networkType, snap.cellSignalLevel, 9, 17, Calendar.FRIDAY,
   p.getInt("night_start_hour", 0), p.getInt("night_end_hour", 7));
  double ovExpRate = rows.size()>=4 ? Model.averageRate(rows,12) : -1;
  IntervalEngine.Summary ovS24 = IntervalEngine.summarize(rows, java.lang.System.currentTimeMillis() - 86400000L);
  double ovSigma = (renderMlState != null && renderMlState.tests >= BatteryBudget.MIN_CALIBRATION_TESTS) ? renderMlState.residualSigma : -1.0;
  int ovCalTests = renderMlState != null ? renderMlState.tests : 0;
  BatteryBudget.Forecast bf = BatteryBudget.calculate(snap.level, ovCal.get(Calendar.HOUR_OF_DAY), ovCal.get(Calendar.MINUTE),
   p.getInt("budget_charge_hour", 22), p.getInt("budget_target_pct", 20), 15, ovExpRate, ovS24.screenOnRate, ovSigma, ovCalTests);
  LinearLayout ctxCard = card(content, CARD_BG, 13, 11, 10);
  ctxCard.addView(text(Lang.pick("Current context: ","السياق الآن: ") + ContextEngine.labelAr(ovCtx) + Lang.pick(" •  Battery budget","  •  ميزانية البطارية"), 13, MINT, true, Gravity.START));
  String bTxt = bf.summaryAr
   + (bf.remainingHours > 0 ? String.format(Locale.US, Lang.pick("\n• Est. remaining: %.1f hr","\n• المتبقي المتوقع: %.1f س"), bf.remainingHours) : "")
   + (bf.remainingSotHours > 0 ? String.format(Locale.US, Lang.pick(" (SOT %.1f hr)"," (SOT %.1f س)"), bf.remainingSotHours) : "");
  ctxCard.addView(text(bTxt, 12, bf.pressureHigh ? AMBER : WHITE, false, Gravity.START));
  savingCard();

  // Smart study banner
  int curHourNow = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
  StudyEngine.Report study = StudyEngine.analyze(rows, curHourNow, snap.tempC, snap.thermalStatus, p.getBoolean("has_flagged_apps", false));
  LinearLayout studyCard = card(content, CARD_BG, 14, 12, 10);
  LinearLayout sHead = new LinearLayout(this);
  sHead.setOrientation(LinearLayout.HORIZONTAL);
  sHead.setGravity(Gravity.CENTER_VERTICAL);
  sHead.addView(text(Lang.pick("Smart saving plan (Reddit + your study)","خطة التوفير الذكية (Reddit + دراستك)"), 13, MINT, true, Gravity.START), new LinearLayout.LayoutParams(0, -2, 1f));
  int activeTips = TipsEngine.countActiveTips(this);
  TextView sBadge = text(activeTips + " / " + TipsEngine.CATALOG.size() + Lang.pick(" active"," مفعّل"), 11, MINT, true, Gravity.CENTER);
  sBadge.setBackground(box(CARD_ALT, 10, BORDER));
  sBadge.setPadding(dp(8), dp(3), dp(8), dp(3));
  sHead.addView(sBadge, new LinearLayout.LayoutParams(-2, -2));
  studyCard.addView(sHead);
  TextView sBody = text(study.headline, 13, WHITE, false, Gravity.START);
  sBody.setPadding(0, dp(6), 0, dp(8));
  studyCard.addView(sBody);
  button(studyCard, Lang.pick("Open Reddit tips & apply plan","فتح نصائح Reddit وتطبيق الخطة"), BG_DARK, MINT, 0, () -> {
   activeTab = 1; ((ScrollView) content.getParent()).scrollTo(0, 0); draw();
  });

  // Forecast card
  Calendar cal = Calendar.getInstance();
  Model.Point query = new Model.Point(
   java.lang.System.currentTimeMillis(),
   cal.get(Calendar.HOUR_OF_DAY),
   Model.isWeekendDay(cal.get(Calendar.DAY_OF_WEEK)),
   snap.saver,
   snap.screenOn,
   snap.tempC,
   lastRate,
   0, 0, -1, -1, -1,
   snap.networkType,
   snap.thermalStatus
  );
  Model.Forecast fc = Model.forecast(rows, query, snap.level);

  boolean baseline=lastRate>=0&&!Model.useKnn(Model.evaluate(rows));
  if(baseline)fc=new Model.Forecast(lastRate,-1,-1,0,Model.estimateMinutes(snap.level,20,lastRate),Model.estimateMinutes(snap.level,0,lastRate),"none");
  LinearLayout fCard = card(content, CARD_BG, 16, 14, 10);
  LinearLayout fHead = new LinearLayout(this);
  fHead.setOrientation(LinearLayout.HORIZONTAL);
  fHead.setGravity(Gravity.CENTER_VERTICAL);
  fHead.addView(text(Lang.pick("Local smart forecast","التوقع الذكي المحلي"), 13, MUTED, true, Gravity.START), new LinearLayout.LayoutParams(0, -2, 1f));
  TextView badge = text(confidenceLabel(fc.confidence), 11, confidenceColor(fc.confidence), true, Gravity.CENTER);
  badge.setBackground(box(CARD_ALT, 10, (confidenceColor(fc.confidence) & 0x00ffffff) | 0x55000000));
  badge.setPadding(dp(9), dp(3), dp(9), dp(3));
  fHead.addView(badge, new LinearLayout.LayoutParams(-2, -2));
  fCard.addView(fHead);

  String headline;
  String detail;
  if (!on) {
   headline = Lang.pick("Learning is currently off","التعلّم متوقف حاليًا");
   detail = Lang.pick("Enable learning to collect local samples every 30 min and build your personal forecast.","فعّل التعلّم ليجمع التطبيق عينات محلية كل نصف ساعة ويبني توقعك الخاص.");
  } else if (charging) {
   headline = Lang.pick("Sampling paused while charging","القياس متوقف أثناء الشحن");
   detail = Lang.pick("Sampling resumes automatically after unplugging to protect model accuracy.","سيستأنف القياس تلقائيًا بعد فصل الشاحن لحماية دقة النموذج.");
  } else if (fc.rate >= 0) {
   headline = Lang.pick("Expected drain: ","السحب المتوقع: ") + fmt(fc.rate) + Lang.pick(" %/hr"," نقطة/ساعة");
   StringBuilder sb = new StringBuilder();
   if (fc.spread >= 0) sb.append(Lang.pick("Spread ±","هامش التذبذب ±")).append(fmt(fc.spread)).append("  •  ");
   if(baseline)sb.append(Lang.pick("Based on last reading","اعتمادًا على آخر قراءة"));else sb.append(fc.neighborsUsed).append(Lang.pick(" similar intervals"," فترات مشابهة"));
   if (lastRate >= 0) sb.append(Lang.pick("\nLast reading: ","\nآخر قياس: ")).append(fmt(lastRate)).append(Lang.pick(" %/hr (over "," نقطة/ساعة (خلال ")).append(lastMin).append(Lang.pick(" min)"," د)"));
   if (fc.minutesTo20 > 0) sb.append(Lang.pick("\nTime to 20% approx: ","\nالوصول إلى 20٪ تقريبًا خلال: ")).append(fmtDuration(fc.minutesTo20));
   if (fc.minutesTo0 > 0) sb.append(Lang.pick("\nTime to 0% approx: ","\nإلى 0٪ تقريبًا خلال: ")).append(fmtDuration(fc.minutesTo0));
   if (snap.level > 20 && fc.rate >= snap.level - 20 && snap.saver == 0) {
    sb.append(Lang.pick("\nAlert: battery may reach 20% within an hour — consider enabling saving.","\nتنبيه: قد تصل البطارية لـ 20٪ خلال ساعة — جرّب تفعيل التوفير."));
   } else if (fc.rate >= 6.5 && snap.saver == 0) {
    sb.append(Lang.pick("\nExpected drain is high; check brightness or active apps.","\nالسحب المتوقع مرتفع، راجع السطوع أو التطبيقات النشطة."));
   }
   detail = sb.toString();
  } else if (lastRate >= 0) {
   headline = Lang.pick("Last reading: ","آخر قياس: ") + fmt(lastRate) + Lang.pick(" %/hr"," نقطة/ساعة");
   detail = Lang.pick("Over ","خلال ") + lastMin + Lang.pick(" min  • "," دقيقة  •  متبقي ") + Math.max(0, Model.MIN_SAMPLES - rows.size()) + Lang.pick(" more samples to start forecasting."," عينة لبدء التوقع.");
  } else {
   headline = Lang.pick("Waiting for first completed interval","بانتظار أول فترة قياس مكتملة");
   detail = Lang.pick("Recorded ","مسجّل ") + rows.size() + Lang.pick(" samples  •  forecast starts after "," عينة  •  التوقع يبدأ بعد ") + Model.MIN_SAMPLES + Lang.pick(" samples."," عينة.");
  }
  TextView hl = text(headline, 18, WHITE, true, Gravity.START);
  LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, -2);
  hlp.topMargin = dp(8);
  fCard.addView(hl, hlp);

  TextView dt = text(detail, 13, MUTED, false, Gravity.START);
  LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, -2);
  dlp.topMargin = dp(5);
  fCard.addView(dt, dlp);

  // Telemetry 2x2 Grid
  LinearLayout row1 = new LinearLayout(this);
  row1.setOrientation(LinearLayout.HORIZONTAL);
  String tempStr = Double.isFinite(snap.tempC) ? fmt(snap.tempC) + " °C" : "—";
  int tempColor = Double.isFinite(snap.tempC) && snap.tempC >= 39 ? CORAL : (Double.isFinite(snap.tempC) && snap.tempC >= 35 ? AMBER : MINT);
  String voltStr = snap.voltageMv > 0 ? snap.voltageMv + " mV" : "—";
  addTelemetryCell(row1, Lang.pick("Battery temperature (","حرارة البطارية (") + snap.thermalLabel() + ")", tempStr, tempColor, true);
  addTelemetryCell(row1, Lang.pick("Voltage","الجهد الكهربائي"), voltStr, WHITE, false);
  LinearLayout.LayoutParams r1lp = new LinearLayout.LayoutParams(-1, -2);
  r1lp.bottomMargin = dp(8);
  content.addView(row1, r1lp);

  LinearLayout row2 = new LinearLayout(this);
  row2.setOrientation(LinearLayout.HORIZONTAL);
  double watts = snap.powerWatts();
  String ccStr = (snap.isChargingOrFull() && watts > 0.2)
   ? (fmt(watts) + " W")
   : (snap.chargeCounterUah > 0 ? (Math.round(snap.chargeCounterUah / 1000.0) + " mAh") : (snap.technology.isEmpty() ? "—" : snap.technology));
  String cellTitle3 = (snap.isChargingOrFull() && watts > 0.2) ? Lang.pick("Approx. charge power","قدرة الشحن التقريبية") : Lang.pick("Available charge","الشحنة المتاحة");
  String healthStr = snap.cycleCount >= 0 ? (snap.healthLabel() + " • " + snap.cycleCount + Lang.pick(" cycles"," دورة")) : snap.healthLabel();
  int healthColor = snap.health == BatteryManager.BATTERY_HEALTH_GOOD ? MINT : (snap.health == BatteryManager.BATTERY_HEALTH_UNKNOWN ? MUTED : AMBER);
  addTelemetryCell(row2, cellTitle3, ccStr, TEAL, true);
  addTelemetryCell(row2, Lang.pick("Battery health","صحة البطارية"), healthStr, healthColor, false);
  LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(-1, -2);
  r2lp.bottomMargin = dp(12);
  content.addView(row2, r2lp);

  // Actions
  if(!Saver.active(this))button(content, on ? Lang.pick("Stop periodic learning","إيقاف التعلّم الدوري") : Lang.pick("Start on-device learning","بدء التعلّم على الجهاز"), on ? WHITE : BG_DARK, on ? CARD_ALT : MINT, on ? BORDER : 0, this::toggleLearning);

  LinearLayout dual = new LinearLayout(this);
  dual.setOrientation(LinearLayout.HORIZONTAL);
  LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(0, -2, 1f);
  dl.setMarginEnd(dp(8));
  TextView b1 = text(Lang.pick("Saving settings","إعدادات التوفير"), 14, MINT, true, Gravity.CENTER);
  b1.setBackground(box(CARD_BG, 14, BORDER));
  b1.setPadding(dp(8), dp(12), dp(8), dp(12));
  b1.setOnClickListener(v -> launch(new Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)));
  dual.addView(b1, dl);

  TextView b2 = text(Lang.pick("App usage","استهلاك التطبيقات"), 14, MINT, true, Gravity.CENTER);
  b2.setBackground(box(CARD_BG, 14, BORDER));
  b2.setPadding(dp(8), dp(12), dp(8), dp(12));
  b2.setOnClickListener(v -> launch(new Intent(Intent.ACTION_POWER_USAGE_SUMMARY)));
  dual.addView(b2, new LinearLayout.LayoutParams(0, -2, 1f));
  LinearLayout.LayoutParams duallp = new LinearLayout.LayoutParams(-1, -2);
  duallp.bottomMargin = dp(8);
  content.addView(dual, duallp);

  if(Saver.active(this)){ /* managed by saver */ } else if (getInt(getContentResolver(), SCREEN_BRIGHTNESS_MODE, 1) == 0) {
   button(content, p.contains("before") ? Lang.pick("Restore previous brightness","استرجاع السطوع السابق") : Lang.pick("Lower manual brightness 20%","خفض السطوع اليدوي 20٪"), MINT, CARD_BG, BORDER, this::brightness);
  } else {
   button(content, Lang.pick("Auto-brightness on • Display settings","السطوع التلقائي مفعّل • إعدادات الشاشة"), MUTED, CARD_BG, BORDER, () -> launch(new Intent(Settings.ACTION_DISPLAY_SETTINGS)));
  }
  button(content,Lang.pick("Review apps & connection control","مراجعة التطبيقات والتحكم في الاتصال"),MINT,CARD_ALT,BORDER,()->{activeTab=2;((ScrollView)content.getParent()).scrollTo(0,0);draw();});
  button(content, Lang.pick("Refresh reading","تحديث القراءة"), WHITE, CARD_ALT, BORDER, this::draw);
 }

 private void addPermRow(LinearLayout parent, String title, boolean ok, String stateText, Runnable action) {
  LinearLayout row = new LinearLayout(this);
  row.setOrientation(LinearLayout.HORIZONTAL);
  row.setGravity(Gravity.CENTER_VERTICAL);
  row.setBackground(box(CARD_ALT, 12, ok ? BORDER : 0x44f5b95b));
  row.setPadding(dp(12), dp(10), dp(12), dp(10));
  LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
  rlp.bottomMargin = dp(6);
  LinearLayout left = new LinearLayout(this);
  left.setOrientation(LinearLayout.VERTICAL);
  left.addView(text(title, 13, WHITE, true, Gravity.START));
  left.addView(text(stateText, 11, ok ? MINT : AMBER, false, Gravity.START));
  row.addView(left, new LinearLayout.LayoutParams(0, -2, 1f));
  TextView chip = text(ok ? Lang.pick("Available ✓","متاح ✓") : Lang.pick("Enable","تفعيل"), 11, ok ? BG_DARK : BG_DARK, true, Gravity.CENTER);
  chip.setBackground(box(ok ? MINT : AMBER, 9, 0));
  chip.setPadding(dp(9), dp(4), dp(9), dp(4));
  row.addView(chip, new LinearLayout.LayoutParams(-2, -2));
  if (action != null) row.setOnClickListener(v -> action.run());
  parent.addView(row, rlp);
 }

 private void addToggleRow(LinearLayout parent, String title, String subtitle, boolean enabled, boolean allowed, Runnable toggle) {
  LinearLayout row = new LinearLayout(this);
  row.setOrientation(LinearLayout.HORIZONTAL);
  row.setGravity(Gravity.CENTER_VERTICAL);
  row.setBackground(box(CARD_ALT, 12, enabled ? BORDER : 0));
  row.setPadding(dp(12), dp(10), dp(12), dp(10));
  LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
  rlp.bottomMargin = dp(6);
  LinearLayout left = new LinearLayout(this);
  left.setOrientation(LinearLayout.VERTICAL);
  left.addView(text(title, 13, allowed ? WHITE : MUTED, true, Gravity.START));
  left.addView(text(subtitle, 11, MUTED, false, Gravity.START));
  row.addView(left, new LinearLayout.LayoutParams(0, -2, 1f));
  TextView chip = text(!allowed ? Lang.pick("Needs permission","يحتاج إذن") : (enabled ? Lang.pick("Enabled","مفعّل") : Lang.pick("Off","متوقف")), 11,
   !allowed ? MUTED : (enabled ? BG_DARK : WHITE), true, Gravity.CENTER);
  chip.setBackground(box(!allowed ? CARD_BG : (enabled ? MINT : 0xff274555), 9, 0));
  chip.setPadding(dp(10), dp(4), dp(10), dp(4));
  row.addView(chip, new LinearLayout.LayoutParams(-2, -2));
  row.setOnClickListener(v -> toggle.run());
  parent.addView(row, rlp);
 }

 private void showAdbDialog() {
  new AlertDialog.Builder(this)
   .setTitle(Lang.pick("Enable advanced permission (no root)","تفعيل الصلاحية المتقدمة (بدون روت)"))
   .setMessage(Lang.pick("WRITE_SECURE_SETTINGS lets the app automatically apply deep Reddit tips (disable background Wi-Fi/Bluetooth scanning, disable mobile data always active, 0.5x animations, App Standby, Samsung CPU light mode, and auto system saver in emergencies).\n\nRun via ADB or Shizuku:\n\n","تمنح صلاحية WRITE_SECURE_SETTINGS التطبيق إمكانية تطبيق نصائح Reddit العميقة تلقائيًا (إيقاف فحص Wi-Fi وBluetooth الخلفي، إيقاف بقاء البيانات نشطة، 0.5x أنيميشن، App Standby، خفض معالج سامسونج، وتوفير النظام التلقائي عند الطوارئ).\n\nالأمر عبر ADB أو Shizuku:\n\n") + TipsEngine.ADB_GRANT_CMD)
   .setPositiveButton(Lang.pick("Copy command","نسخ الأمر"), (d, i) -> {
    getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("PulseK ADB", TipsEngine.ADB_GRANT_CMD));
    msg(Lang.pick("ADB command copied","تم نسخ أمر ADB"));
   })
   .setNegativeButton(Lang.pick("Close","إغلاق"), null)
   .show();
 }

 private void showApplyReport(TipsEngine.ApplyResult res) {
  StringBuilder sb = new StringBuilder();
  sb.append(Lang.pick("Applied: ","تم التطبيق: ")).append(res.applied)
   .append(Lang.pick(" •  Already applied: ","  •  مطبّق مسبقًا: ")).append(res.already)
   .append(Lang.pick("\nNeeds permission: ","\nيحتاج إذن: ")).append(res.skippedPerm)
   .append(Lang.pick(" •  Unavailable on device: ","  •  غير متوفر بجهازك: ")).append(res.unsupported)
   .append(Lang.pick(" •  Failed: ","  •  فشل: ")).append(res.failed);
  if (!res.lines.isEmpty()) {
   sb.append("\n\n");
   for (String line : res.lines) sb.append(line).append('\n');
  }
  new AlertDialog.Builder(this)
   .setTitle(Lang.pick("Reddit tips apply result","نتيجة تطبيق نصائح Reddit"))
   .setMessage(sb.toString().trim())
   .setPositiveButton(Lang.pick("OK","تمام"), (d, i) -> draw())
   .show();
 }

 private void requestBatteryStatsImport() {
  Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
  i.addCategory(Intent.CATEGORY_OPENABLE);
  i.setType("*/*");
  try {
   startActivityForResult(i, REQ_IMPORT_BATTERYSTATS);
  } catch (Exception e) {
   msg(Lang.pick("Couldn't open file manager","تعذّر فتح مدير الملفات"));
  }
 }

 private void showDumpAdbDialog() {
  new AlertDialog.Builder(this)
   .setTitle(Lang.pick("BatteryStats analysis permission (no root)","صلاحية تحليل BatteryStats (بدون روت)"))
   .setMessage(Lang.pick("DUMP permission allows reading dumpsys batterystats (estimated drain, wakelocks, deep sleep, and alarms) directly without Shizuku or via Shizuku.\n\nCommand:\n\n","تسمح صلاحية DUMP بقراءة dumpsys batterystats (الاستهلاك التقديري، Wakelocks، السكون العميق، والتنبيهات) مباشرة بدون Shizuku أو عبر Shizuku.\n\nالأمر:\n\n") + ShizukuBridge.ADB_DUMP_CMD)
   .setPositiveButton(Lang.pick("Copy command","نسخ الأمر"), (d, i) -> {
    getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("PulseK DUMP", ShizukuBridge.ADB_DUMP_CMD));
    msg(Lang.pick("DUMP command copied","تم نسخ أمر DUMP"));
   })
   .setNeutralButton(Lang.pick("Import .txt file","استيراد ملف .txt"), (d, i) -> requestBatteryStatsImport())
   .setNegativeButton(Lang.pick("Close","إغلاق"), null)
   .show();
 }

 private static String firstLines(String raw, int count) {
  if (raw == null || raw.isEmpty()) return "";
  String[] lines = raw.split("\n");
  StringBuilder sb = new StringBuilder();
  int lim = Math.min(count, lines.length);
  for (int i = 0; i < lim; i++) {
   if (i > 0) sb.append('\n');
   sb.append(lines[i].length() > 120 ? lines[i].substring(0, 120) : lines[i]);
  }
  return sb.toString();
 }

 private void requestFullBackupImport() {
  Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
  i.addCategory(Intent.CATEGORY_OPENABLE);
  i.setType("*/*");
  try { startActivityForResult(i, REQ_IMPORT_FULL_BACKUP); }
  catch (Exception e) { msg(Lang.pick("Couldn't open file manager","تعذّر فتح مدير الملفات")); }
 }

 private void present(String report){
  new AlertDialog.Builder(this).setTitle(Lang.pick("Preview report","معاينة التقرير")).setMessage(report)
   .setPositiveButton(Lang.pick("Share","مشاركة"),(d,i)->launch(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,report),Lang.pick("Share with ChatGPT","شارك مع ChatGPT"))))
   .setNegativeButton(Lang.pick("Cancel","إلغاء"),null).setNeutralButton(Lang.pick("Save","حفظ"),(d,i)->new AlertDialog.Builder(this).setItems(new String[]{"TXT","JSON"},(x,k)->{
    final String outBody=k==0?report:"{\"report\":"+org.json.JSONObject.quote(report)+"}";
    final String mime=k==0?"text/plain":"application/json";
    final String fileName=k==0?"PulseK.txt":"PulseK.json";
    final int reqCode=ReportCache.allocateReqCode(nextReportReqCode);
    nextReportReqCode=reqCode;
    final File staged=ReportCache.fileFor(getCacheDir(),reqCode);
    BG_EXECUTOR.execute(()->{
     try{
      ReportCache.stage(staged,outBody);
     }catch(Exception ex){
      ReportCache.deleteQuietly(staged);
      runOnUiIfAlive(()->msg(Lang.pick("Couldn't stage report for saving: ","تعذر تجهيز التقرير للحفظ: ")+(ex.getMessage()!=null?ex.getMessage():"I/O error")));
      return;
     }
     runOnUiIfAlive(()->{
      Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT);
      intent.addCategory(Intent.CATEGORY_OPENABLE);
      intent.setType(mime);
      intent.putExtra(Intent.EXTRA_TITLE,fileName);
      try{
       startActivityForResult(intent,reqCode);
      }catch(Exception ex){
       BG_EXECUTOR.execute(()->ReportCache.deleteQuietly(staged));
       msg(Lang.pick("Couldn't open file save dialog","تعذّر فتح نافذة حفظ الملف"));
      }
     });
    });
   }).show()).show();
 }
 private void previewRec(String raw,List<Model.Point> rows){
  ChatGptBridge.Recommendation rec=ChatGptBridge.parseAndValidate(raw);
  if(!rec.valid){msg(rec.error);return;}
  new AlertDialog.Builder(this).setTitle(Lang.pick("Review recommendation","مراجعة التوصية")).setMessage(ChatGptBridge.previewAr(rec)+Lang.pick("\nApp recommendations are for manual review only. Disabling scanning may affect location accuracy.","\nتوصيات التطبيقات للمراجعة اليدوية فقط. تعطيل المسح قد يؤثر على دقة الموقع."))
   .setPositiveButton(Lang.pick("Apply","تطبيق"),(d,i)->applyChatGptRec(rec,rows)).setNegativeButton(Lang.pick("Cancel","إلغاء"),null).show();
 }
 private void rememberCoach(){
  SharedPreferences.Editor ed=getSharedPreferences("coach_undo",0).edit().clear();
  Map<String,?> all=p.getAll();
  for(String key:new String[]{"autopilot_level","budget_target_pct","budget_charge_hour","power_mode","fallback_power_mode","predictive_peak","alerts_enabled","auto_mode_enabled","auto_mode_lock","exp_auto_advance","timeout_tier1_ms","timeout_tier2_ms"}){
   Object v=all.get(key);if(v instanceof Integer)ed.putInt(key,(Integer)v);else if(v instanceof Boolean)ed.putBoolean(key,(Boolean)v);else ed.putString(key,"unset");
  }
  ed.commit();
 }
 private void undoCoach(){
  SharedPreferences u=getSharedPreferences("coach_undo",0);
  if(u.getAll().isEmpty()){msg(Lang.pick("No saved recommendation","لا توجد توصية محفوظة"));return;}
  new AlertDialog.Builder(this).setTitle(Lang.pick("Restore app preferences","استرجاع تفضيلات التطبيق")).setMessage(Lang.pick("Mode, timeout, alerts, switching, and experiments will revert to your choices before the last recommendation. System settings such as scanning restore separately from Optimization.","سيعود الوضع والمؤقت والتنبيهات والتبديل والتجارب لاختياراتك قبل آخر توصية. إعدادات النظام مثل المسح لها استرجاع مستقل من التحسين."))
   .setPositiveButton(Lang.pick("Restore","استرجاع"),(d,i)->{
    SharedPreferences.Editor e=p.edit();
    for(Map.Entry<String,?> a:u.getAll().entrySet()){
     Object v=a.getValue();String k=a.getKey();
     if(v instanceof Integer)e.putInt(k,(Integer)v);else if(v instanceof Boolean)e.putBoolean(k,(Boolean)v);else e.remove(k);
    }
    if(e.commit()){u.edit().clear().apply();drawAndOptimize();}
   }).setNegativeButton(Lang.pick("Cancel","إلغاء"),null).show();
 }
 private void addReports(LinearLayout panel,List<Model.Point> rows,boolean names){
  if(p.contains("digest_text"))button(panel,Lang.pick("Last auto summary","آخر ملخص تلقائي"),WHITE,CARD_BG,BORDER,()->present(new Date(p.getLong("digest_time",0))+"\n"+p.getString("digest_text","")));
  for(int days:new int[]{1,7,14,30}){
   button(panel,Lang.pick("Review & share • ","مراجعة ومشاركة • ")+days+Lang.pick(" days"," يوم"),WHITE,CARD_BG,BORDER,()->{
    IntervalEngine.Summary sum=IntervalEngine.summarize(rows,System.currentTimeMillis()-days*86400000L);
    String bsFresh=BatteryStatsParser.freshnessCode(lastStatsTime,System.currentTimeMillis(),EvidenceValidator.MAX_EVIDENCE_AGE_MS,lastStatsImported);
    String report=ChatGptBridge.buildPromptReport(AppVersion.label(this),Lang.pick("Last ","آخر ")+days+Lang.pick(" days"," يوم"),sum,Saver.activeMode(this),lastStats,names,bsFresh);
    if(lastStats!=null)report+=Lang.pick("\nNote • system data (--charged, ","\nملاحظة • بيانات النظام (--charged، ")+BatteryStatsParser.freshnessLabel(bsFresh,lastStatsImported)+Lang.pick(") is from an independent scan on ",") من فحص مستقل بتاريخ ")+new Date(lastStatsTime)+Lang.pick(" and may cover a different period."," وقد تغطي فترة مختلفة.");
    present(report);
   });
  }
  button(panel,Lang.pick("Developer report • may contain app names","تقرير المطور • قد يحتوي أسماء التطبيقات"),WHITE,CARD_BG,BORDER,()->present(DiagLog.buildFullReport(this,BatteryInfo.read(this),lastStats,"")));
  button(panel,Lang.pick("Open JSON recommendation","فتح توصية JSON"),WHITE,CARD_BG,BORDER,()->{
   try{startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),982);}catch(Exception x){msg(Lang.pick("Couldn't open files","تعذر فتح الملفات"));}
  });
  button(panel,Lang.pick("Restore pre-recommendation preferences","استرجاع تفضيلات ما قبل آخر توصية"),WHITE,CARD_BG,BORDER,this::undoCoach);
 }

 private void showChatGptPasteDialog(List<Model.Point> rows) {
  EditText input = new EditText(this);
  input.setHint(Lang.pick("Paste JSON from ChatGPT here, e.g. {\"mode\":10,\"predictive_peak\":true,\"alerts_enabled\":true}","الصق هنا JSON القادم من ChatGPT مثل {\"mode\":10,\"predictive_peak\":true,\"alerts_enabled\":true}"));
  input.setTextColor(WHITE);
  input.setHintTextColor(MUTED);
  input.setMinLines(4);
  input.setTextDirection(View.TEXT_DIRECTION_LTR);
  input.setPadding(dp(14), dp(12), dp(14), dp(12));
  new AlertDialog.Builder(this)
   .setTitle(Lang.pick("Import ChatGPT recommendations (safe & validated)","استيراد توصيات ChatGPT (آمن ومُتحقق منه)"))
   .setView(input)
   .setPositiveButton(Lang.pick("Preview before apply","معاينة قبل التطبيق"), (d, i) -> {
    previewRec(input.getText().toString(),rows);
   })
   .setNegativeButton(Lang.pick("Back","رجوع"), null)
   .show();
 }

 private void applyChatGptRec(ChatGptBridge.Recommendation rec, List<Model.Point> rows) {
  if(rec.expiresAtMs!=null&&rec.expiresAtMs<=System.currentTimeMillis()){msg(Lang.pick("Recommendation expired","انتهت صلاحية التوصية"));return;}
  rememberCoach();
  int prevMode = Saver.activeMode(this);
  double beforeRate = Model.averageRate(rows, 12);
  SharedPreferences.Editor ed = p.edit();
  StringBuilder sum = new StringBuilder();
  if(rec.timeoutTier1Ms!=null)ed.putInt("timeout_tier1_ms",rec.timeoutTier1Ms);
  if(rec.timeoutTier2Ms!=null)ed.putInt("timeout_tier2_ms",rec.timeoutTier2Ms);
  if (rec.mode != null) {
   Saver.setMode(this, rec.mode);
   ed.putInt("fallback_power_mode", rec.mode);
   sum.append("mode=").append(rec.mode).append(" ");
  }
  if (rec.predictivePeak != null) { ed.putBoolean("predictive_peak", rec.predictivePeak); sum.append("peak=").append(rec.predictivePeak).append(" "); }
  if (rec.alertsEnabled != null) { ed.putBoolean("alerts_enabled", rec.alertsEnabled); sum.append("alerts=").append(rec.alertsEnabled).append(" "); }
  if (rec.autoModeEnabled != null) { ed.putBoolean("auto_mode_enabled", rec.autoModeEnabled); sum.append("auto=").append(rec.autoModeEnabled).append(" "); }
  if (rec.autoModeLock != null) { ed.putBoolean("auto_mode_lock", rec.autoModeLock); sum.append("lock=").append(rec.autoModeLock).append(" "); }
  if (rec.autopilotLevel != null) { ed.putInt("autopilot_level", rec.autopilotLevel); sum.append("ap=").append(rec.autopilotLevel).append(" "); }
  if (rec.budgetTargetPct != null) { ed.putInt("budget_target_pct", rec.budgetTargetPct); sum.append("tgt=").append(rec.budgetTargetPct).append(" "); }
  if (rec.budgetChargeHour != null) { ed.putInt("budget_charge_hour", rec.budgetChargeHour); sum.append("chgH=").append(rec.budgetChargeHour).append(" "); }
  if (rec.expAutoAdvance != null) { ed.putBoolean("exp_auto_advance", rec.expAutoAdvance); sum.append("expAuto=").append(rec.expAutoAdvance).append(" "); }
  ed.apply();
  int rejected=0;
  String[] ids={"wifi_scan_off","ble_scan_off","mobile_data_idle_off"};
  Boolean[] selections={rec.wifiScanOff,rec.bleScanOff,rec.mobileDataIdleOff};
  for(int i=0;i<ids.length;i++){
   if(selections[i]==null)continue;
   String id=ids[i];TipsEngine.Tip t=TipsEngine.findTip(id);
   if(t==null||Managed.temp(this,id)||Managed.busy(this,id)||!TipsEngine.hasWriteSecure(this)
     ||TipsEngine.inspect(this,t).code==TipsEngine.STATUS_USER_CHANGED
     ||!(selections[i]?TipsEngine.applyTip(this,t,null):TipsEngine.restoreTip(this,t)))rejected++;
  }
  sum.append(" skipped=").append(rejected);
  if(!rec.appBuckets.isEmpty())sum.append("manual app review=").append(rec.appBuckets.size());
  store.logGptAction(java.lang.System.currentTimeMillis(), sum.toString().trim(), prevMode, beforeRate, "applied");
  msg(Lang.pick("Preferences saved. Failed or conflicting system settings ","تم حفظ التفضيلات. إعدادات نظام متعذرة أو متعارضة ")+rejected+Lang.pick(" • Apps for manual review"," • التطبيقات للمراجعة اليدوية"));
  drawAndOptimize();
 }

 private float currentDisplayHz() {
  try { Display d = getDisplay(); if (d != null) return d.getRefreshRate(); } catch (Exception ignored) {}
  return -1f;
 }

 private void showAppPolicyEditor() {
  try {
   android.content.pm.PackageManager pm = getPackageManager();
   List<android.content.pm.ApplicationInfo> list = pm.getInstalledApplications(0);
   ArrayList<String> pkgs = new ArrayList<>();
   for (android.content.pm.ApplicationInfo ai : list) {
    if (pm.getLaunchIntentForPackage(ai.packageName) == null && !AppPolicy.isCoreSystemProtected(ai.packageName)) continue;
    pkgs.add(ai.packageName);
   }
   Collections.sort(pkgs);
   String[] labels = new String[pkgs.size()];
   for (int i = 0; i < pkgs.size(); i++) {
    String pkg = pkgs.get(i), name = pkg;
    try { name = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString(); } catch (Exception ignored) {}
    labels[i] = name + " — " + AppPolicy.labelAr(AppController.getPolicy(this, pkg));
   }
   new AlertDialog.Builder(this)
    .setTitle(Lang.pick("App management policy (L0–L3 & 7 policies)","سياسة إدارة التطبيقات (L0–L3 و7 سياسات)"))
    .setItems(labels, (d, idx) -> {
     String pkg = pkgs.get(idx);
     if (AppPolicy.isCoreSystemProtected(pkg)) { msg(Lang.pick("Core system component — protected for stability","مكوّن نظام أساسي — محمي لضمان الاستقرار")); return; }
     String cat = AppControlEngine.protectedCategory(pkg);
     AppControlEngine.AppAuth auth = AppController.getAppAuth(this, pkg);
     int curUid = AppController.resolveSingleAppUid(this, pkg);
     String l2State = auth.l2Authorized && (auth.l2BoundUid <= 0 || auth.l2BoundUid == curUid) ? Lang.pick("ON","مفعّل") : Lang.pick("OFF","متوقف");
     String l3State = auth.l3OptIn && (auth.l3BoundUid <= 0 || auth.l3BoundUid == curUid) ? Lang.pick("ON","مفعّل") : Lang.pick("OFF","متوقف");
     String[] pols = {AppPolicy.AUTO_MANAGED, AppPolicy.PROTECTED, AppPolicy.MANUAL, AppPolicy.RESTRICTED, AppPolicy.EXCLUDED_EXPERIMENTS, AppPolicy.MONITOR_ONLY, AppPolicy.TEMP_RESTRICT};
     String[] polNames = {
      Lang.pick("Auto-managed","إدارة تلقائية"),
      Lang.pick("Fully protected","محمي بالكامل"),
      Lang.pick("Manual control only","تحكم يدوي فقط"),
      Lang.pick("Restricted","مقيّد"),
      Lang.pick("Excluded from experiments","مستثنى من التجارب"),
      Lang.pick("Monitor only","مراقبة فقط"),
      Lang.pick("Temporary restriction","تقييد مؤقت"),
      Lang.pick("Toggle L2 Rare auth (" + l2State + ")","تبديل تفويض L2 Rare (" + l2State + ")"),
      Lang.pick("Toggle L3 Restricted strong opt-in (" + l3State + ", " + auth.verifiedRepeatBgCount + "/2)","تبديل موافقة L3 المشددة (" + l3State + "، " + auth.verifiedRepeatBgCount + "/2)"),
      Lang.pick("Open App Info (rootless control)","فتح معلومات التطبيق (بدون روت)")
     };
     new AlertDialog.Builder(this)
      .setTitle(pkg + (cat.isEmpty() ? "" : " [" + cat + "]"))
      .setItems(polNames, (d2, pi) -> {
       if (pi < pols.length) {
        AppController.setPolicy(this, pkg, pols[pi]);
        msg(Lang.pick("Updated policy for ","تم تحديث سياسة ") + pkg + " ← " + polNames[pi]);
        draw();
       } else if (pi == pols.length) {
        if (!cat.isEmpty()) { msg(Lang.pick("Protected category (" + cat + ") — cannot authorize auto-restriction.","فئة محمية (" + cat + ") — لا يمكن تفويض التقييد التلقائي.")); return; }
        if (curUid < 0) { msg(Lang.pick("Shared/system/unavailable UID — cannot authorize.","UID مشترك أو غير صالح — لا يمكن التفويض.")); return; }
        boolean nextL2 = !(auth.l2Authorized && auth.l2BoundUid == curUid);
        if (nextL2) {
         new AlertDialog.Builder(this)
          .setTitle(Lang.pick("Authorize L2 Rare for ","تفويض L2 Rare لـ ") + pkg)
          .setMessage(Lang.pick("Allows reversible Rare bucket (UID " + curUid + ") only when verified non-stale background evidence exists. Notifications may be delayed. Undo anytime.",
                                "يسمح بحالة Rare القابلة للاسترجاع (UID " + curUid + ") عند وجود أدلة خلفية موثّقة فقط. قد تتأخر الإشعارات. يمكنك التراجع في أي وقت."))
          .setPositiveButton(Lang.pick("Authorize L2","تفويض L2"), (dd, ww) -> {
           boolean ok = AppController.setL2Authorized(this, pkg, curUid, true);
           msg(ok ? Lang.pick("L2 authorized (UID-bound)","تم تفويض L2 (مرتبط بـ UID)") : Lang.pick("Failed to save auth","تعذّر حفظ التفويض"));
           draw();
          })
          .setNegativeButton(Lang.pick("Cancel","إلغاء"), null).show();
        } else {
         AppController.setL2Authorized(this, pkg, -1, false);
         msg(Lang.pick("L2/L3 authorization revoked","تم إلغاء تفويض L2/L3"));
         draw();
        }
       } else if (pi == pols.length + 1) {
        if (!cat.isEmpty()) { msg(Lang.pick("Protected category (" + cat + ") — cannot opt in to L3.","فئة محمية (" + cat + ") — لا يمكن تفعيل L3.")); return; }
        if (curUid < 0) { msg(Lang.pick("Shared/system/unavailable UID — cannot opt in.","UID مشترك أو غير صالح — لا يمكن التفعيل.")); return; }
        boolean nextL3 = !(auth.l3OptIn && auth.l3BoundUid == curUid);
        if (nextL3) {
         new AlertDialog.Builder(this)
          .setTitle(Lang.pick("Strong L3 opt-in for ","موافقة مشددة L3 لـ ") + pkg)
          .setMessage(Lang.pick("Separate opt-in for Restricted bucket (UID " + curUid + "). Applied ONLY after ≥2 verified repeat background-drain windows. May strongly delay background sync/notifications. Never force-stops or disables app.",
                                "موافقة منفصلة لحالة Restricted (UID " + curUid + "). تُطبّق فقط بعد ≥2 فترات استنزاف خلفية موثّقة ومتكررة. قد يؤخر المزامنة والإشعارات بشدة. لا يقوم بإيقاف إجباري أو تعطيل التطبيق."))
          .setPositiveButton(Lang.pick("Confirm L3 opt-in","تأكيد موافقة L3"), (dd, ww) -> {
           boolean ok = AppController.setL3OptIn(this, pkg, curUid, true);
           msg(ok ? Lang.pick("L3 opt-in saved (needs ≥2 verified windows)","تم حفظ موافقة L3 (يلزم ≥2 فترات موثّقة)") : Lang.pick("Failed to save opt-in","تعذّر حفظ الموافقة"));
           draw();
          })
          .setNegativeButton(Lang.pick("Cancel","إلغاء"), null).show();
        } else {
         AppController.setL3OptIn(this, pkg, -1, false);
         msg(Lang.pick("L3 opt-in revoked","تم إلغاء موافقة L3"));
         draw();
        }
       } else {
        launch(AppController.appInfoIntent(pkg));
       }
      }).show();
    }).setNegativeButton(Lang.pick("Close","إغلاق"), null).show();
  } catch (Exception ex) { msg(Lang.pick("Couldn't load apps","تعذّر تحميل التطبيقات")); }
 }

 private void runDiagnosticSelfTest() {
  msg(Lang.pick("Running permission & control test…","جارٍ تشغيل اختبار للصلاحيات والتحكم…"));
  new Thread(() -> {
   StringBuilder r = new StringBuilder();
   boolean shzAlive = ShizukuBridge.isAlive();
   boolean shzPerm = ShizukuBridge.hasShizukuPermission(this);
   r.append(TipsEngine.hasWriteSettings(this) ? "🟢 " : "🔴 ").append("WRITE_SETTINGS\n");
   r.append(TipsEngine.hasWriteSecure(this) ? "🟢 " : "🟡 ").append("WRITE_SECURE_SETTINGS\n");
   r.append(TipsEngine.hasUsageStats(this) ? "🟢 " : "🟡 ").append("PACKAGE_USAGE_STATS\n");
   r.append(ShizukuBridge.hasDumpPermission(this) ? "🟢 " : "🟡 ").append("DUMP permission\n");
   r.append(shzAlive && shzPerm ? "🟢 " : (shzAlive ? "🟡 " : "🔴 "))
    .append("Shizuku: ").append(ShizukuBridge.statusLabel(this));
   if (shzAlive) {
    r.append(" • uid=").append(ShizukuBridge.serverUid());
   }
   r.append('\n');
   ShizukuBridge.CmdResult bsRes = ShizukuBridge.exec(this, new String[]{"dumpsys", "batterystats", "--charged"}, true);
   r.append(bsRes.ok && bsRes.output.length() > 50 ? "🟢 " : "🔴 ")
    .append("dumpsys batterystats (").append(bsRes.source).append(", rc=").append(bsRes.exitCode).append(", ").append(bsRes.output.length()).append(" B)");
   if (!bsRes.ok && !bsRes.error.isEmpty()) r.append("\n  stderr: ").append(bsRes.error);
   r.append('\n');
   if (shzAlive && shzPerm) {
    ShizukuBridge.CmdResult amRes = ShizukuBridge.exec(this, new String[]{"am", "get-standby-bucket", getPackageName()}, false);
    r.append(amRes.ok ? "🟢 " : "🔴 ")
     .append("am get-standby-bucket (rc=").append(amRes.exitCode).append("): ").append(amRes.output.trim());
    if (!amRes.ok && !amRes.error.isEmpty()) r.append(" • err: ").append(amRes.error);
    r.append('\n');
   }
   int[] cnt = DiagLog.counts(this);
   r.append(Lang.pick("\nCommand log (DiagLog): OK ","\nسجل الأوامر (DiagLog): نجاح ")).append(cnt[0]).append(Lang.pick(" • Fail "," • فشل ")).append(cnt[1]);
   runOnUiThread(() -> {
    if (isDestroyed()) return;
    new AlertDialog.Builder(this)
     .setTitle(Lang.pick("Permission test result","نتيجة اختبار الصلاحيات"))
     .setMessage(r.toString())
     .setPositiveButton(Lang.pick("Copy full report","نسخ التقرير الكامل"), (d, i) -> {
      String full = DiagLog.buildFullReport(this, BatteryInfo.read(this), lastStats, lastRawBsHeader);
      getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("PulseK Diag", full));
      msg(Lang.pick("Full diagnostic report copied","تم نسخ التقرير التشخيصي الكامل"));
     })
     .setNeutralButton(Lang.pick("Clear log","مسح السجل"), (d, i) -> { DiagLog.clear(this); msg(Lang.pick("DiagLog cleared","تم مسح سجل DiagLog")); })
     .setNegativeButton(Lang.pick("Close","إغلاق"), null)
     .show();
   });
  }).start();
 }

 private void runBatteryStatsScan(boolean switchToAnalytics) {
  msg(Lang.pick("Scanning BatteryStats & Wakelocks…","جارٍ فحص BatteryStats وWakelocks…"));
  new Thread(() -> {
   ShizukuBridge.CmdResult res = ShizukuBridge.exec(this, new String[]{"dumpsys", "batterystats","--charged"}, true);
   BatteryStatsParser.Report result;
   try{result=BatteryStatsParser.parse(res.ok?res.output:"",getPackageName());}
   catch(RuntimeException e){result=new BatteryStatsParser.Report();}
   final BatteryStatsParser.Report parsed=result;
   runOnUiThread(() -> {
    if (isDestroyed()) return;
    if (!res.ok || res.output.isEmpty()) {
     showDumpAdbDialog();
     return;
    }
    BatteryStatsParser.Report rep = parsed;
    if (!rep.hasData()) {
     msg(Lang.pick("Parser found insufficient data in report","لم يعثر المحلل على بيانات كافية في التقرير"));
     return;
    }
    if (lastStats != null) prevStats = lastStats;
    lastStats = rep;
    Saver.setCachedStats(getApplicationContext(), rep);
    Saver.recordVerifiedBgEpochs(getApplicationContext());
    lastRawBsHeader = firstLines(res.output, 12);
    lastStatsSource = "shizuku".equals(res.source) ? Lang.pick("Direct Shizuku","Shizuku مباشر") : Lang.pick("DUMP permission","صلاحية DUMP");
    lastStatsTime = java.lang.System.currentTimeMillis();
    lastStatsImported = false;
    msg(Lang.pick("Analyzed (","تم التحليل (") + lastStatsSource + "): " + rep.topApps.size() + Lang.pick(" apps • "," تطبيق • ") + rep.partialLocks.size() + " wakelock");
    if (switchToAnalytics) {
     activeTab = 3;detail=true;
     ((ScrollView) content.getParent()).scrollTo(0, 0);
    }
    draw();
   });
  }).start();
 }

 private void showWhitelistDialog() {
  try {
   android.content.pm.PackageManager pm = getPackageManager();
   List<android.content.pm.ApplicationInfo> appsList = pm.getInstalledApplications(0);
   ArrayList<String> pkgs = new ArrayList<>();
   ArrayList<String> names = new ArrayList<>();
   for (android.content.pm.ApplicationInfo ai : appsList) {
    if ((ai.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        && !SmartWhitelist.isDefaultProtected(ai.packageName, null)) continue;
    if (pm.getLaunchIntentForPackage(ai.packageName) == null
        && !SmartWhitelist.isDefaultProtected(ai.packageName, null)) continue;
    pkgs.add(ai.packageName);
   }
   pkgs.sort((a, b) -> {
    boolean pa = AppController.isProtected(this, a);
    boolean pb = AppController.isProtected(this, b);
    if (pa != pb) return Boolean.compare(pb, pa);
    return a.compareTo(b);
   });
   String[] labels = new String[pkgs.size()];
   boolean[] checked = new boolean[pkgs.size()];
   for (int i = 0; i < pkgs.size(); i++) {
    String pkg = pkgs.get(i);
    String name = pkg;
    try { name = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString(); } catch (Exception ignored) {}
    boolean prot = AppController.isProtected(this, pkg);
    labels[i] = name + (prot ? "  (" + SmartWhitelist.reason(pkg, name) + ")" : "");
    checked[i] = prot;
   }
   new AlertDialog.Builder(this)
    .setTitle(Lang.pick("Smart Whitelist (protect important apps)","Smart Whitelist (حماية التطبيقات المهمة)"))
    .setMultiChoiceItems(labels, checked, (d, idx, isChecked) -> {
     AppController.setUserProtected(this, pkgs.get(idx), isChecked);
    })
    .setPositiveButton(Lang.pick("Done","تم"), (d, i) -> draw())
    .show();
  } catch (Exception ex) {
   msg(Lang.pick("Couldn't load app list","تعذّر تحميل قائمة التطبيقات"));
  }
 }

 private void runAdaptiveAiPlan(List<AdaptiveAi.Decision> decisions, List<Model.Point> rows) {
  if (!ShizukuBridge.hasShizukuPermission(this)) {
   String samplePkg = (decisions != null && !decisions.isEmpty()) ? decisions.get(0).pkg : "";
   new AlertDialog.Builder(this)
    .setTitle(Lang.pick("Rootless mode — manual guidance","الوضع بدون روت — إرشاد يدوي"))
    .setMessage(AppControlEngine.rootlessAdvice(samplePkg))
    .setPositiveButton(Lang.pick("Open Shizuku","فتح Shizuku"), (d, i) -> launch(ShizukuBridge.openShizukuIntent(this)))
    .setNeutralButton(samplePkg.isEmpty() ? Lang.pick("Close","إغلاق") : Lang.pick("App Info","معلومات التطبيق"),
     samplePkg.isEmpty() ? null : (d, i) -> launch(AppController.appInfoIntent(samplePkg)))
    .setNegativeButton(Lang.pick("Close","إغلاق"), null)
    .show();
   return;
  }
  double beforeRate = Model.averageRate(rows, 12);
  if (beforeRate < 0) beforeRate = p.getFloat("last", -1);
  final double baselineRate = beforeRate;
  final Context appCtx = getApplicationContext();
  BG_EXECUTOR.execute(() -> {
   int ok = 0;
   StringBuilder log = new StringBuilder();
   long now = java.lang.System.currentTimeMillis();
   BatteryInfo.Snapshot snap = BatteryInfo.read(appCtx);
   for (AdaptiveAi.Decision dec : decisions) {
    int controlLevel = AppControlEngine.fromLegacyActionLevel(dec.targetLevel);
    int uid = AppController.resolveSingleAppUid(appCtx, dec.pkg);
    String prevBucket = AppController.getStandbyBucketFresh(appCtx, dec.pkg);
    BatteryStatsParser.Report verifiedStats = Saver.getVerifiedDeltaForApp(dec.pkg);
    BatteryStatsParser.AppDrain ad = null;
    if (verifiedStats != null) {
     for (BatteryStatsParser.AppDrain item : verifiedStats.topApps) {
      if (dec.pkg.equals(item.label)) { ad = item; break; }
     }
    }
    AppControlEngine.GateInput in = new AppControlEngine.GateInput(
     dec.pkg, controlLevel, p.getBoolean("autopilot_stop", false),
     snap.isChargingOrFull(), Saver.isChargingBoundaryActive(),
     uid, uid < 0, uid < 0, uid >= 0 ? UidResolver.KIND_APP : UidResolver.KIND_UNKNOWN, uid >= 0 ? 1 : 0,
     verifiedStats, ad, Saver.evidenceSnapshotWallMs(), now, EvidenceValidator.MAX_EVIDENCE_AGE_MS,
     lastReview != null && lastReview.apps.get(dec.pkg) != null && lastReview.apps.get(dec.pkg).flag(),
     AppController.getAppAuth(appCtx, dec.pkg, uid),
     AppController.getAllPolicies(appCtx), AppController.getUserAddedWhitelist(appCtx), AppController.getUserRemovedWhitelist(appCtx),
     AppController.collectRuntimeProtected(appCtx), prevBucket, prevBucket, false, dec.reason,
     uid, Saver.evidenceEpoch(), Saver.evidenceGeneration(), Saver.evidenceGeneration(), true
    );
    AppControlEngine.MutationOutcome out = AppController.applyControlled(appCtx, in, prevBucket);
    if (out.ok && out.record != null) {
     store.upsertAiAction(new AdaptiveAi.ActionRecord(
      dec.pkg, dec.targetLevel, out.record.prevBucket, baselineRate, now, -1,
      AdaptiveAi.STATUS_ACTIVE, 0, dec.reason, dec.curMahHr, dec.curWlMinHr
     ));
     String ek = FeedbackEngine.buildEventKey(dec.pkg, out.record.uid, now, FeedbackEngine.ACTION_APPLY, out.record.targetBucket);
     store.insertAutopilotEvent(new FeedbackEngine.ActionEvent(
      ek, now, dec.pkg, out.record.uid, FeedbackEngine.ACTION_APPLY,
      out.record.prevBucket, out.record.targetBucket, dec.reason, "medium",
      dec.curMahHr > 0.5 ? String.format(Locale.US, Lang.pick("≥10%% drop vs %.1f mAh/h", "انخفاض ≥10%% عن %.1f mAh/س"), dec.curMahHr)
       : Lang.pick("Comparable per-UID reduction", "انخفاض مقارن لكل UID"),
      Lang.pick("Applied and verified fresh", "تم التطبيق والتحقق المباشر"),
      FeedbackEngine.OUTCOME_PENDING, FeedbackEngine.RB_NONE, "", true
     ));
     ok++;
     log.append("✓ ").append(dec.pkg).append(" (").append(out.record.prevBucket).append(" → ").append(out.record.targetBucket).append(")\n");
    } else {
     log.append("• ").append(dec.pkg).append(": ").append(out.message).append('\n');
    }
   }
   final int done = ok;
   runOnUiIfAlive(() -> {
    new AlertDialog.Builder(this)
     .setTitle(Lang.pick("Adaptive AI result (","نتيجة Adaptive AI (") + done + Lang.pick(" applied)"," مطبّق)"))
     .setMessage(log.toString().trim() + Lang.pick("\n\nChanges are serialized with fresh pre/post verification and can be undone anytime.","\n\nالتعديلات متسلسلة مع تحقق مباشر قبل وبعد الكتابة ويمكن التراجع عنها في أي وقت."))
     .setPositiveButton(Lang.pick("OK","تمام"), (d, i) -> draw())
     .show();
   });
  });
 }

 private void drawAutopilotTab(BatteryInfo.Snapshot snap, List<Model.Point> rows) {
  int apLevel = p.getInt("autopilot_level", AutopilotEngine.LEVEL_RECOMMEND);
  boolean eStop = p.getBoolean("autopilot_stop", false);
  LinearLayout apCard = card(content, CARD_ALT, 15, 13, 10);
  apCard.addView(text(Lang.pick("AI Battery Autopilot","AI Battery Autopilot • الطيار الآلي"), 16, MINT, true, Gravity.START));
  apCard.addView(text(eStop ? Lang.pick("Emergency Stop is active. Review prior restrictions and permanent changes to restore them manually.","الإيقاف الطارئ نشط. راجع القيود السابقة والتعديلات الدائمة لاسترجاعها يدويًا.") : AutopilotEngine.levelLabelAr(apLevel), 12, eStop ? CORAL : WHITE, false, Gravity.START));
  button(apCard, eStop ? Lang.pick("Resume Autopilot (clear Emergency Stop)","استئناف Autopilot (إلغاء الإيقاف الطارئ)") : Lang.pick("Stop automatic changes","إيقاف التغييرات التلقائية"), eStop ? BG_DARK : WHITE, eStop ? MINT : CORAL, BORDER, () -> {
   p.edit().putBoolean("autopilot_stop", !eStop).apply();
   if(!eStop){
    Saver.resetEvidence();
    p.edit().putBoolean("exp_auto_advance",false).apply();
    if(ExperimentStore.loadActive(this)!=null&&!ExperimentStore.abortActive(this))msg(Lang.pick("Couldn't restore experiment; check permissions","تعذر استرجاع التجربة، راجع الأذونات"));
    final Context appCtx = getApplicationContext();
    BG_EXECUTOR.execute(() -> AppController.reconcileActiveLeases(appCtx));
   }
   drawAndOptimize();
  });
  apCard.addView(text(Lang.pick("Level applies to AI Autopilot mode. App restrictions require your confirmation, and Emergency Stop halts automatic changes in all modes.","المستوى يخص وضع AI Autopilot. تقييد التطبيقات يحتاج تأكيدك، وإيقاف الطوارئ يوقف التغييرات الآلية في كل الأوضاع."),11,MUTED,false,Gravity.START));
  button(apCard, Lang.pick("Change autonomy level (0–3)","تغيير مستوى الاستقلالية (0–3)"), WHITE, CARD_BG, BORDER, () -> {
   String[] names = {
    AutopilotEngine.levelLabelAr(0), AutopilotEngine.levelLabelAr(1),
    AutopilotEngine.levelLabelAr(2), AutopilotEngine.levelLabelAr(3)
   };
   new AlertDialog.Builder(this).setTitle(Lang.pick("Autopilot autonomy level","مستوى استقلالية الطيار الآلي")).setSingleChoiceItems(names, apLevel, (d, which) -> {
    p.edit().putInt("autopilot_level", which).apply();
    if (which == AppControlEngine.LEVEL_OBSERVE) {
     final Context appCtx = getApplicationContext();
     BG_EXECUTOR.execute(() -> AppController.reconcileActiveLeases(appCtx));
    }
    d.dismiss(); drawAndOptimize();
   }).show();
  });
  boolean optScan=p.getBoolean("idle_scan_opt_in",false);
  button(apCard,optScan?Lang.pick("Stop periodic idle scan","إيقاف فحص السكون الدوري"):Lang.pick("Enable periodic idle scan","تشغيل فحص السكون الدوري"),WHITE,CARD_BG,BORDER,()->{
   p.edit().putBoolean("idle_scan_opt_in",!optScan).apply();
   Saver.resetEvidence();draw();
  });
  apCard.addView(text(Lang.pick("Optional with learning and saving in Adaptive Idle or Autopilot level 3. Reads system stats locally while screen is off at least every 45 min with no extra wakeups. Comparison requires two readings in the same app session.","اختياري مع التعلّم والتوفير في وضع السكون أو الطيار مستوى ٣. يقرأ إحصاءات النظام محليًا والشاشة مقفولة بفاصل ٤٥ دقيقة على الأقل، بدون إيقاظ إضافي. المقارنة تحتاج قراءتين في نفس تشغيل التطبيق."),11,MUTED,false,Gravity.START));
  long navNow = java.lang.System.currentTimeMillis();
  long navUntil = Saver.navGuardUntilMs(this);
  boolean navOn = ScreenOffOptimizer.isNavGuardActive(navUntil, navNow);
  long navRemMin = ScreenOffOptimizer.navGuardRemainingMin(navUntil, navNow);
  button(apCard,
   navOn
    ? Lang.pick("Navigation guard ON (", "حارس الملاحة مفعّل (") + navRemMin + Lang.pick(" min left) — tap to change", " د متبقية) — اضغط للتعديل")
    : Lang.pick("Temporary navigation guard: Off", "حارس الملاحة المؤقت: متوقف"),
   navOn ? BG_DARK : WHITE, navOn ? MINT : CARD_BG, BORDER, () -> {
    String[] opts = {
     Lang.pick("Off", "إيقاف"),
     Lang.pick("30 minutes", "30 دقيقة"),
     Lang.pick("1 hour", "ساعة واحدة"),
     Lang.pick("2 hours", "ساعتان"),
     Lang.pick("4 hours", "4 ساعات")
    };
    long[] durs = {0L, 30 * 60_000L, 60 * 60_000L, 120 * 60_000L, 240 * 60_000L};
    new AlertDialog.Builder(this)
     .setTitle(Lang.pick("Temporary navigation guard", "حارس الملاحة المؤقت"))
     .setItems(opts, (d, idx) -> {
      Saver.setNavigationGuardFor(this, durs[idx]);
      msg(durs[idx] == 0L
       ? Lang.pick("Navigation guard turned off", "تم إيقاف حارس الملاحة")
       : Lang.pick("Idle restrictions paused for ", "تم إيقاف قيود الخمول لمدة ") + opts[idx]);
      drawAndOptimize();
     }).show();
   });
  apCard.addView(text(Lang.pick("Silent turn-by-turn navigation cannot be detected reliably without extra permissions or polling. Turn this on manually to pause idle restrictions until expiry.","لا يمكن رصد الملاحة الصامتة بدقة بدون أذونات أو فحص إضافي. فعّل هذا الحارس يدويًا لإيقاف قيود الخمول مؤقتًا حتى انتهاء المدة."),11,MUTED,false,Gravity.START));
  int bTgt = p.getInt("budget_target_pct", 20);
  int bHr = p.getInt("budget_charge_hour", 22);
  LinearLayout bCard = card(content, CARD_BG, 14, 12, 10);
  bCard.addView(text(Lang.pick("Battery budget setup (target: ","إعداد ميزانية البطارية (الهدف: ") + bTgt + Lang.pick("% by ","% عند ") + String.format(Locale.US, "%02d:00", bHr) + ")", 14, TEAL, true, Gravity.START));
  button(bCard, Lang.pick("Edit battery target & charge time","تعديل هدف البطارية وموعد الشحن"), WHITE, CARD_ALT, BORDER, () -> {
   String[] presets = {Lang.pick("20% by 22:00 (balanced)","20% عند 22:00 (متوازن)"), Lang.pick("30% by 22:00 (conservative)","30% عند 22:00 (محافظ)"), Lang.pick("25% by 23:00 (long day)","25% عند 23:00 (يوم طويل)"), Lang.pick("15% by 21:00 (light)","15% عند 21:00 (خفيف)")};
   int[][] vals = {{20,22},{30,22},{25,23},{15,21}};
   new AlertDialog.Builder(this).setTitle(Lang.pick("Battery budget","ميزانية البطارية")).setItems(presets, (d, idx) -> {
    p.edit().putInt("budget_target_pct", vals[idx][0]).putInt("budget_charge_hour", vals[idx][1]).apply();
    draw();
   }).show();
  });
  if(detail)drawTips(snap, rows);else route(tr("Advanced controls","الأدوات المتقدمة"),tr("Permissions, recommendations and experiments","الأذونات والتوصيات والتجارب"),()->jump(1,true));
 }

 private void drawApplicationsTab(BatteryInfo.Snapshot snap, List<Model.Point> rows) {
  LinearLayout appHdr = card(content, CARD_ALT, 14, 12, 10);
  appHdr.addView(text(Lang.pick("Full user-controlled app management (v3.2)","إدارة التطبيقات بتحكم كامل للمستخدم (v3.2)"), 15, MINT, true, Gravity.START));
  appHdr.addView(text(Lang.pick("No ordinary app is protected by default (not WhatsApp, Samsung Health, or others). You choose each app's policy; no Shared UID or UID 0 is restricted automatically.","لا تتم حماية أي تطبيق عادي افتراضيًا (لا WhatsApp ولا Samsung Health ولا تطبيقات أخرى). أنت تختار السياسة لكل تطبيق، ولا يُقيّد أي Shared UID أو UID 0 تلقائيًا."), 11, WHITE, false, Gravity.START));
  button(appHdr, Lang.pick("Edit all app policies (7 policies)","تعديل سياسة كل التطبيقات (7 سياسات)"), BG_DARK, MINT, 0, this::showAppPolicyEditor);
  if (lastStats != null && !lastStats.topApps.isEmpty()) {
   LinearLayout scCard = card(content, CARD_BG, 14, 12, 10);
   scCard.addView(text(Lang.pick("Background drain scoring (transparent AppScorer)","تقييم الاستنزاف الخلفي (AppScorer الشفاف)"), 14, TEAL, true, Gravity.START));
   Map<String, String> pols = AppController.getAllPolicies(this);
   Set<String> wlA = AppController.getUserAddedWhitelist(this);
   Set<String> wlR = AppController.getUserRemovedWhitelist(this);
   int shown = 0;
   for (BatteryStatsParser.AppDrain ad : lastStats.topApps) {
    AppScorer.AppScore sc = AppScorer.score(ad, lastReview != null ? lastReview.apps.get(ad.label) : null, lastFgTotals.getOrDefault(ad.label, -1L), pols, wlA, wlR);
    String mahStr = ad.mah > 0 ? String.format(Locale.US, "%.1f mAh", ad.mah) : Lang.pick("Unavailable","غير متاح");
    String line = "• " + ad.label + " (" + mahStr + ")"
     + (ad.sharedUid ? Lang.pick(" [Shared UID group]"," [مجموعة UID مشتركة]") : "")
     + Lang.pick("\n  Recommendation: ","\n  التوصية: ") + sc.recommendation + Lang.pick(" • Confidence: "," • ثقة: ") + sc.confidence + " • " + sc.reasonAr;
    TextView tv = text(line, 11, sc.eligible ? AMBER : MUTED, false, Gravity.START);
    tv.setPadding(0, dp(4), 0, dp(4));
    scCard.addView(tv);
    if (++shown >= 12) break;
   }
  } else {
   button(appHdr, Lang.pick("Scan BatteryStats to show app scoring","فحص BatteryStats لإظهار تقييم التطبيقات"), WHITE, CARD_BG, BORDER, () -> runBatteryStatsScan(false));
  }
  apps(rows);
 }

 private void drawSettingsTab(BatteryInfo.Snapshot snap, List<Model.Point> rows) {
  LinearLayout dzCard = card(content, CARD_ALT, 15, 13, 10);
  dzCard.addView(text(Lang.pick("Export full diagnostic report (no PC)","تصدير تقرير التشخيص الكامل (بدون كمبيوتر)"), 15, MINT, true, Gravity.START));
  dzCard.addView(text(Lang.pick("Creates a PlusUltra-Diagnostics ZIP directly on your phone via Shizuku or granted permissions (no auto-upload).","يُنشئ ملف PulseK-Diagnostics ZIP على هاتفك مباشرة عبر Shizuku أو الصلاحيات المتاحة (بدون أي رفع تلقائي)."), 11, WHITE, false, Gravity.START));
  button(dzCard, Lang.pick("Export full diagnostic report (privacy-friendly)","تصدير تقرير التشخيص الكامل (خصوصية عالية)"), BG_DARK, MINT, 0, () -> {
   new AlertDialog.Builder(this).setTitle(Lang.pick("Privacy summary","ملخص الخصوصية")).setMessage(Lang.pick("Device info, permissions, drain summaries, and settings without app names or raw system reports.","بيانات الجهاز والصلاحيات وملخصات الاستهلاك والإعدادات، بدون أسماء التطبيقات أو تقارير النظام الخام.")).setNegativeButton(Lang.pick("Cancel","إلغاء"),null).setPositiveButton(Lang.pick("Save","حفظ"),(d,i)->{
    requestExport(REQ_EXPORT_DIAG_ZIP_PRIV,"application/zip","PulseK-Diagnostics-privacy.zip");
   }).show();
  });
  button(dzCard, Lang.pick("Export full diagnostic report (Full developer)","تصدير تقرير التشخيص الكامل (للمطور Full)"), WHITE, CARD_BG, BORDER, () -> {
   new AlertDialog.Builder(this).setTitle(Lang.pick("Private developer report","تقرير المطور الخاص")).setMessage(Lang.pick("Includes app names, alarm/job/wakelock logs, and raw system reports. Logs may contain personal info. Save locally and review before sharing.","يتضمن أسماء التطبيقات وسجلات المنبهات والمهام وأقفال التنبيه وتقارير النظام الخام. قد تحتوي السجلات على معلومات شخصية. احفظه محليًا وراجعه قبل المشاركة.")).setNegativeButton(Lang.pick("Cancel","إلغاء"),null).setPositiveButton(Lang.pick("Choose save location","اختيار مكان الحفظ"),(d,w)->{
    requestExport(REQ_EXPORT_DIAG_ZIP_FULL,"application/zip","PulseK-Diagnostics-full.zip");
   }).show();
  });
  int[] dc = DiagLog.counts(this);
  long ramMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024);
  LinearLayout ovCard = card(content, CARD_BG, 14, 12, 10);
  ovCard.addView(text(Lang.pick("Plus Ultra self-drain (target < 1%/day)","استهلاك Plus Ultra الذاتي (الهدف < 1%/يوم)"), 14, TEAL, true, Gravity.START));
  String selfTxt = Lang.pick("• Plus Ultra drain (BatteryStats): ","• استهلاك Plus Ultra (BatteryStats): ") + (lastStats != null && lastStats.pulseKSelfMah >= 0 ? String.format(Locale.US, "%.1f mAh", lastStats.pulseKSelfMah) : Lang.pick("Unavailable","غير متاح"))
   + Lang.pick("\n• Logged commands (DiagLog): OK ","\n• أوامر مسجّلة (DiagLog): نجاح ") + dc[0] + Lang.pick(" / Fail "," / فشل ") + dc[1]
   + Lang.pick("\n• Current memory: ~","\n• الذاكرة الحالية: ~") + ramMb + " MB";
  ovCard.addView(text(selfTxt, 12, WHITE, false, Gravity.START));
  LinearLayout perfCard = card(content, CARD_BG, 14, 12, 10);
  perfCard.addView(text(Lang.pick("Internal efficiency monitor","مراقب الكفاءة الداخلي"), 14, TEAL, true, Gravity.START));
  perfCard.addView(text(PerfMonitor.formatSummary(PerfMonitor.snapshot()), 12, WHITE, false, Gravity.START));
  drawData(rows);
 }

 private void manage(int i){
  new AlertDialog.Builder(this).setTitle(Extras.names()[i]).setItems(new String[]{Lang.pick("Restore & stop managing","استرجاع وإيقاف الإدارة"),Lang.pick("Pause temporarily while saving","إيقاف مؤقت أثناء التوفير"),Lang.pick("Turn off permanently","إيقاف دائم")},(d,opt)->
   new AlertDialog.Builder(this).setTitle(Lang.pick("Confirm change","تأكيد التغيير")).setMessage(Lang.pick("We will restore the saved value before switching control. Disabling scanning may reduce location accuracy.","هنرجع القيمة المحفوظة قبل تبديل التحكم. إيقاف المسح ممكن يقلل دقة الموقع.")).setNegativeButton(Lang.pick("Cancel","إلغاء"),null)
   .setPositiveButton(Lang.pick("Confirm","تأكيد"),(x,w)->{msg(Managed.change(this,i,opt));draw();}).show()).show();
 }
 private void drawTips(BatteryInfo.Snapshot snap, List<Model.Point> rows) {
  int curHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
  StudyEngine.Report study = StudyEngine.analyze(rows, curHour, snap.tempC, snap.thermalStatus, p.getBoolean("has_flagged_apps", false));

  boolean hasWrite = TipsEngine.hasWriteSettings(this);
  boolean hasSecure = TipsEngine.hasWriteSecure(this);
  boolean hasUsage = TipsEngine.hasUsageStats(this);
  boolean hasNotif = TipsEngine.hasNotifications(this);
  boolean hasShizuku = ShizukuBridge.hasShizukuPermission(this);
  boolean hasDump = ShizukuBridge.hasDumpPermission(this);
  boolean includeAggr = p.getBoolean("include_aggressive_tips", false);
  boolean predictivePeak = p.getBoolean("predictive_peak", true);
  boolean autoLowPower = p.getBoolean("auto_saver_tier2", false);
  boolean alertsOn = p.getBoolean("alerts_enabled", true);

  // 0) Native Shizuku & BatteryStats Scan Card
  LinearLayout shzCard = card(content, CARD_ALT, 15, 13, 10);
  shzCard.addView(text(Lang.pick("Shizuku & live BatteryStats analysis","Shizuku وتحليل BatteryStats المباشر"), 15, MINT, true, Gravity.START));
  TextView shzState = text(
   "• Shizuku: " + ShizukuBridge.statusLabel(this)
   + Lang.pick("\n• DUMP permission: ","\n• صلاحية DUMP: ") + (hasDump ? Lang.pick("Available ✓","متاحة ✓") : Lang.pick("Off (optional)","غير مفعّلة (اختياري)"))
   + Lang.pick("\n• Current status: ","\n• الوضع الحالي: ") + PowerMode.of(Saver.activeMode(this)).label
   + (lastStats != null ? (Lang.pick("\n• Last scan: ","\n• آخر فحص: ") + lastStatsSource + " (" + lastStats.topApps.size() + Lang.pick(" apps)"," تطبيق)")) : ""),
   12, WHITE, false, Gravity.START
  );
  shzState.setPadding(0, dp(5), 0, dp(8));
  shzCard.addView(shzState);
  button(shzCard, Lang.pick("Scan BatteryStats & Wakelocks now","فحص BatteryStats وWakelocks الآن"), BG_DARK, MINT, 0, () -> runBatteryStatsScan(true));
  LinearLayout shzBtns = new LinearLayout(this);
  shzBtns.setOrientation(LinearLayout.HORIZONTAL);
  TextView openShz = text(hasShizuku ? Lang.pick("Shizuku connected ✓","Shizuku متصل ✓") : Lang.pick("Open Shizuku","فتح Shizuku"), 12, MINT, true, Gravity.CENTER);
  openShz.setBackground(box(CARD_BG, 12, BORDER));
  openShz.setPadding(dp(8), dp(10), dp(8), dp(10));
  openShz.setOnClickListener(v -> {
   if(ShizukuBridge.isAlive()&&!ShizukuBridge.hasShizukuPermission(this)){
    try{rikka.shizuku.Shizuku.requestPermission(912);return;}catch(Throwable ignored){}
   }
   launch(ShizukuBridge.openShizukuIntent(this));
  });
  LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, -2, 1f);
  slp.setMarginEnd(dp(6));
  shzBtns.addView(openShz, slp);
  TextView dumpBtn = text(hasDump ? Lang.pick("Import .txt","استيراد .txt") : Lang.pick("Copy DUMP command","نسخ أمر DUMP"), 12, WHITE, true, Gravity.CENTER);
  dumpBtn.setBackground(box(CARD_BG, 12, BORDER));
  dumpBtn.setPadding(dp(8), dp(10), dp(8), dp(10));
  dumpBtn.setOnClickListener(v -> { if (hasDump) requestBatteryStatsImport(); else showDumpAdbDialog(); });
  shzBtns.addView(dumpBtn, new LinearLayout.LayoutParams(0, -2, 1f));
  shzCard.addView(shzBtns);
  LinearLayout diagBtns = new LinearLayout(this);
  diagBtns.setOrientation(LinearLayout.HORIZONTAL);
  LinearLayout.LayoutParams dRowLp = new LinearLayout.LayoutParams(-1, -2);
  dRowLp.topMargin = dp(6);
  TextView selfTestBtn = text(Lang.pick("Test permissions","اختبار الصلاحيات"), 11, AMBER, true, Gravity.CENTER);
  selfTestBtn.setBackground(box(CARD_BG, 12, BORDER));
  selfTestBtn.setPadding(dp(8), dp(9), dp(8), dp(9));
  selfTestBtn.setOnClickListener(v -> runDiagnosticSelfTest());
  LinearLayout.LayoutParams dlp1 = new LinearLayout.LayoutParams(0, -2, 1f);
  dlp1.setMarginEnd(dp(6));
  diagBtns.addView(selfTestBtn, dlp1);
  int[] diagCnt = DiagLog.counts(this);
  TextView copyDiagBtn = text(Lang.pick("Copy DiagLog (","نسخ DiagLog (") + diagCnt[0] + "✓/" + diagCnt[1] + "✗)", 11, TEAL, true, Gravity.CENTER);
  copyDiagBtn.setBackground(box(CARD_BG, 12, BORDER));
  copyDiagBtn.setPadding(dp(8), dp(9), dp(8), dp(9));
  copyDiagBtn.setOnClickListener(v -> {
   String full = DiagLog.buildFullReport(this, snap, lastStats, lastRawBsHeader);
   getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("PulseK Diag", full));
   msg(Lang.pick("Full diagnostic report copied","تم نسخ التقرير التشخيصي الكامل"));
  });
  diagBtns.addView(copyDiagBtn, new LinearLayout.LayoutParams(0, -2, 1f));
  shzCard.addView(diagBtns, dRowLp);
  button(shzCard, Lang.pick("Copy rish command (export PulseK-*.txt to Download)","نسخ أمر rish (تصدير PulseK-*.txt لـ Download)"), WHITE, CARD_BG, BORDER, () -> {
   getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("PulseK rish", ShizukuBridge.RISH_EXPORT_CMD));
   msg(Lang.pick("rish command copied — run it, then import PulseK-*.txt from the Data tab","تم نسخ أمر rish — شغّله ثم استورد ملف PulseK-*.txt من تبويب البيانات"));
  });

  // 0.25) Auto-Mode Scheduling & Autonomous Experiments Lab Cards
  boolean autoModeOn = p.getBoolean("auto_mode_enabled", false);
  boolean expAutoOn = p.getBoolean("exp_auto_advance", false);
  LinearLayout schedCard = card(content, CARD_BG, 14, 12, 10);
  schedCard.addView(text(Lang.pick("Auto-mode scheduling (Auto-Mode v2.0)","جدولة الأوضاع التلقائية (Auto-Mode v2.0)"), 14, MINT, true, Gravity.START));
  addToggleRow(schedCard, Lang.pick("Smart automatic mode switching","التبديل الذكي التلقائي بين الأوضاع"),
   Lang.pick("Night (00:30–07:00) • Pocket (screen off) • Commute (weak signal) • Predictive • Extreme (≤15%).","Night (00:30–07:00) • Pocket (الشاشة مغلقة) • Commute (ضعف الشبكة) • Predictive • Extreme (≤15%)."),
   autoModeOn, true, () -> {
    if (!autoModeOn) p.edit().putInt("fallback_power_mode", Saver.activeMode(this)).apply();
    p.edit().putBoolean("auto_mode_enabled", !autoModeOn).apply();
    drawAndOptimize();
   });
  boolean modeLocked = p.getBoolean("auto_mode_lock", false);
  addToggleRow(schedCard, Lang.pick("Manual mode lock (Mode Lock)","قفل الوضع اليدوي (Mode Lock)"),
   Lang.pick("Prevents auto switching and prioritizes your manual choice (e.g., Ultra Battery 120Hz).","يمنع التبديل التلقائي ويعطي الأولوية لاختيارك اليدوي (مثلاً Ultra Battery 120Hz)."),
   modeLocked, true, () -> {
    p.edit().putBoolean("auto_mode_lock", !modeLocked).apply();
    draw();
   });
  button(schedCard, Lang.pick("Capture / finish sleep snapshot (SleepSnapshot)","التقاط / إنهاء لقطة نوم (SleepSnapshot)"), WHITE, CARD_ALT, BORDER, () -> {
   SharedPreferences ss = getSharedPreferences("sleep_snap", 0);
   if (ss.getBoolean("active", false)) {
    String rep = SleepSnapshot.finishAndReport(this, snap, lastStats);
    msg(rep != null ? Lang.pick("Morning sleep report saved ✓","تم حفظ تقرير النوم الصباحي ✓") : Lang.pick("Duration under 2 hr or phone is charging","المدة أقل من ساعتين أو الهاتف على الشاحن"));
   } else {
    SleepSnapshot.captureIfNeeded(this, snap, lastStats);
    msg(snap.isChargingOrFull() ? Lang.pick("Unplug charger to start sleep snapshot","افصل الشاحن لبدء لقطة النوم") : Lang.pick("Sleep start snapshot saved ✓","تم حفظ لقطة بداية النوم ✓"));
   }
   draw();
  });

  // Autonomous Single-Variable Experiments Lab
  LinearLayout expCard = card(content, CARD_ALT, 14, 12, 10);
  expCard.addView(text(Lang.pick("Automatic experiments lab (v2.0)","مختبر التجارب التلقائية (v2.0)"), 14, MINT, true, Gravity.START));
  ExperimentEngine.Record activeExp = ExperimentStore.loadActive(this);
  Map<String, ExperimentEngine.Record> allExps = ExperimentStore.loadAll(this);
  if (activeExp != null) {
   TextView aex = text(
    Lang.pick("Running experiment: ","تجربة جارية: ") + activeExp.tipId
    + String.format(Locale.US, Lang.pick("\nReference baseline: %.1f/hr (screen=%d, net=%d)","\nالأساس المرجعي: %.1f/س (شاشة=%d، شبكة=%d)"), activeExp.beforeAvg, activeExp.refScreenOn, activeExp.refNetType)
    + Lang.pick("\nChange is kept automatically if drain drops ≥5%; otherwise original value is restored.","\nسيُثبّت التعديل تلقائيًا إذا قلّ السحب ≥5% وإلا يُسترجع الأصل."),
    12, WHITE, false, Gravity.START
   );
   aex.setPadding(0, dp(4), 0, dp(8));
   expCard.addView(aex);
   boolean isPaused = ExperimentEngine.STATUS_PAUSED.equals(activeExp.status);
   button(expCard, isPaused ? Lang.pick("Resume experiment","استئناف التجربة") : Lang.pick("Pause experiment","إيقاف مؤقت للتجربة"), WHITE, CARD_BG, BORDER, () -> {
    if (isPaused) ExperimentStore.resumeActive(this); else ExperimentStore.pauseActive(this);
    draw();
   });
   button(expCard, Lang.pick("Cancel experiment & restore original","إلغاء التجربة واسترجاع الأصل"), CORAL, CARD_BG, BORDER, () -> {
    p.edit().putBoolean("exp_auto_advance",false).apply();
    if(!ExperimentStore.abortActive(this)){msg(Lang.pick("Couldn't restore; check permission","تعذر الاسترجاع، راجع الإذن"));return;}
    msg(Lang.pick("Experiment cancelled and original setting restored","تم إلغاء التجربة واسترجاع الإعداد الأصلي"));
    draw();
   });
  } else {
   String nextExpId = ExperimentEngine.nextTipId(allExps);
   TextView exInfo = text(
    nextExpId != null
     ? (Lang.pick("Tests one change at a time under similar conditions and keeps it only if drain improves ≥5%.\nNext experiment: ","يجرّب تعديلًا واحدًا في كل مرة في ظروف مشابهة ويثبّته فقط لو حسّن السحب ≥5%.\nالتجربة التالية: ") + nextExpId)
     : Lang.pick("All available experiments completed ✓","اكتملت كل التجارب المتاحة في القائمة ✓"),
    12, MUTED, false, Gravity.START
   );
   exInfo.setPadding(0, dp(4), 0, dp(8));
   expCard.addView(exInfo);
   if (nextExpId != null) {
    button(expCard, Lang.pick("Start next experiment now","ابدأ التجربة التالية الآن"), BG_DARK, MINT, 0, () -> {
     ExperimentEngine.Record started = ExperimentStore.startNext(this, rows, snap);
     msg(started != null ? (Lang.pick("Started experiment: ","بدأت تجربة: ") + started.tipId) : Lang.pick("No setting ready — check permissions (WRITE_SETTINGS / WRITE_SECURE)","لا يوجد تعديل جاهز — راجع الصلاحيات (WRITE_SETTINGS / WRITE_SECURE)"));
     draw();
    });
   }
  }
  addToggleRow(expCard, Lang.pick("Auto-advance to next experiment","الانتقال التلقائي للتجربة التالية"),
   Lang.pick("Starts the next experiment automatically after the current one finishes if enough samples exist.","يبدأ التجربة التالية تلقائيًا بعد انتهاء الحالية إذا توفّرت عينات كافية."),
   expAutoOn, true, () -> {
    p.edit().putBoolean("exp_auto_advance", !expAutoOn).apply();
    draw();
   });
  if (!allExps.isEmpty()) {
   StringBuilder el = new StringBuilder();
   for (ExperimentEngine.Record er : allExps.values()) {
    String icon = ExperimentEngine.STATUS_KEPT.equals(er.status) ? "✓ "
     : (ExperimentEngine.STATUS_REVERTED.equals(er.status) ? "↩ " : "⏳ ");
    el.append(icon).append(er.tipId);
    if (er.afterAvg > 0) el.append(String.format(Locale.US, " (%+.0f%%)", er.deltaPct));
    el.append('\n');
   }
   TextView expHist = text(el.toString().trim(), 11, WHITE, false, Gravity.START);
   expHist.setPadding(0, dp(6), 0, 0);
   expCard.addView(expHist);
  }

  // 0.5) Smart Whitelist & Adaptive AI Closed-Loop Cards
  LinearLayout wlCard = card(content, CARD_BG, 14, 12, 10);
  int addedCount = AppController.getUserAddedWhitelist(this).size();
  wlCard.addView(text(Lang.pick("Smart Whitelist  •  Protect important apps","Smart Whitelist  •  حماية التطبيقات المهمة"), 14, MINT, true, Gravity.START));
  TextView wlDesc = text(
   Lang.pick("Ordinary apps are included only by your choice. Add an app if you need instant notifications. Core system components are exempt.","التطبيقات العادية حسب اختيارك فقط. لو محتاج إشعارات فورية أضف التطبيق للحماية. مكونات النظام الأساسية مستثناة.")
   + (addedCount > 0 ? (Lang.pick("\nManually added: ","\nمضاف يدويًا: ") + addedCount + Lang.pick(" apps"," تطبيق")) : ""),
   11, MUTED, false, Gravity.START
  );
  wlDesc.setPadding(0, dp(4), 0, dp(8));
  wlCard.addView(wlDesc);
  button(wlCard, Lang.pick("Set per-app policy (full user control)","تحديد سياسة كل تطبيق (تحكم المستخدم الكامل)"), BG_DARK, MINT, 0, this::showAppPolicyEditor);
  button(wlCard, Lang.pick("Quick whitelist exceptions","قائمة الاستثناءات السريعة (Whitelist)"), WHITE, CARD_ALT, BORDER, this::showWhitelistDialog);

  PowerMode.Profile activeProf = PowerMode.of(Saver.activeMode(this));
  Map<String, String> allPolicies = AppController.getAllPolicies(this);
  Set<String> wlAdded = AppController.getUserAddedWhitelist(this);
  Set<String> wlRemoved = AppController.getUserRemovedWhitelist(this);
  Map<String, AdaptiveAi.ActionRecord> aiHist = store.loadAiActions();
  List<AdaptiveAi.Decision> aiPlan = AdaptiveAi.planWithPolicies(
   lastReview, lastStats, lastFgTotals, aiHist,
   allPolicies, wlAdded, wlRemoved,
   activeProf, java.lang.System.currentTimeMillis()
  );
  int activeAi = 0, keptAi = 0, rolledAi = 0;
  for (AdaptiveAi.ActionRecord rec : aiHist.values()) {
   if (AdaptiveAi.STATUS_ACTIVE.equals(rec.status)) activeAi++;
   else if (AdaptiveAi.STATUS_KEPT.equals(rec.status)) keptAi++;
   else if (AdaptiveAi.STATUS_ROLLED_BACK.equals(rec.status) || AdaptiveAi.STATUS_USER_BLOCKED.equals(rec.status)) rolledAi++;
  }
  boolean eStopActive = p.getBoolean("autopilot_stop", false);
  LinearLayout aiCard = card(content, CARD_BG, 14, 12, 10);
  aiCard.addView(text(Lang.pick("Adaptive AI • Gradual L0–L3 control","Adaptive AI • تحكم تدريجي L0–L3"), 14, MINT, true, Gravity.START));
  TextView aiSummary = text(
   Lang.pick("Monitoring: ","قيد القياس: ") + activeAi + Lang.pick(" •  Kept: ","  •  مُثبّت: ") + keptAi + Lang.pick(" •  Rolled back / excluded: ","  •  تراجع/مستثنى: ") + rolledAi
   + Lang.pick("\nCandidates: ","\nمرشّحات: ") + aiPlan.size() + Lang.pick(" apps (L1 recommend by default)"," تطبيق (توصية L1 افتراضيًا)")
   + (eStopActive ? Lang.pick("\n⚠ Emergency Stop active — mutations blocked.","\n⚠ الإيقاف الطارئ نشط — التعديلات متوقفة.") : "")
   + (!ShizukuBridge.hasShizukuPermission(this) ? Lang.pick("\n• Rootless mode: manual guidance only (no auto bucket edits).","\n• بدون روت: إرشاد يدوي فقط (لا تعديل تلقائي).") : ""),
   12, WHITE, false, Gravity.START
  );
  aiSummary.setPadding(0, dp(5), 0, dp(8));
  aiCard.addView(aiSummary);
  if (!aiPlan.isEmpty()) {
   button(aiCard, Lang.pick("Preview & apply plan (","معاينة وتطبيق الخطة (") + aiPlan.size() + ")", BG_DARK, MINT, 0, ()->{
    if(rows.size()<Model.MIN_SAMPLES){msg(Lang.pick("At least 12 samples required before applying plan","يلزم 12 عينة على الأقل قبل تطبيق الخطة"));return;}
    if (!ShizukuBridge.hasShizukuPermission(this)) {
     new AlertDialog.Builder(this)
      .setTitle(Lang.pick("Rootless mode — manual guidance","الوضع بدون روت — إرشاد يدوي"))
      .setMessage(AppControlEngine.rootlessAdvice(aiPlan.get(0).pkg))
      .setPositiveButton(Lang.pick("App Info","معلومات التطبيق"), (d, w) -> launch(AppController.appInfoIntent(aiPlan.get(0).pkg)))
      .setNegativeButton(Lang.pick("Close","إغلاق"), null).show();
     return;
    }
    StringBuilder plan=new StringBuilder(Lang.pick("Only apps with explicit per-app L2 auth (or separate L3 strong opt-in + ≥2 verified windows) and fresh verified evidence will change. Notifications may be delayed.\n\n",
     "ستُعدّل فقط التطبيقات ذات التفويض الصريح L2 (أو موافقة L3 المنفصلة + ≥2 فترات موثّقة) وأدلة حديثة موثّقة. قد تتأخر الإشعارات.\n\n"));
    for(AdaptiveAi.Decision d:aiPlan){
     int cl = AppControlEngine.fromLegacyActionLevel(d.targetLevel);
     AppControlEngine.AppAuth au = AppController.getAppAuth(this, d.pkg);
     plan.append("• ").append(d.pkg).append(" [").append(AppControlEngine.levelLabel(cl))
      .append(", ").append(au.verifiedRepeatBgCount).append("/2]\n  ").append(d.reason).append("\n");
    }
    new AlertDialog.Builder(this).setTitle(Lang.pick("Preview app restrictions","معاينة قيود التطبيقات")).setMessage(plan.toString().trim()).setNegativeButton(Lang.pick("Cancel","إلغاء"),null).setPositiveButton(Lang.pick("Apply","تطبيق"),(d,w)->runAdaptiveAiPlan(aiPlan,rows)).show();
   });
  }
  if (activeAi > 0 || !eStopActive) {
   button(aiCard, eStopActive ? Lang.pick("Resume (clear Stop)","استئناف (إلغاء الإيقاف)") : Lang.pick("Stop all auto app changes","إيقاف كل تعديلات التطبيقات"), eStopActive ? BG_DARK : WHITE, eStopActive ? MINT : CORAL, BORDER, () -> {
    p.edit().putBoolean("autopilot_stop", !eStopActive).apply();
    if (!eStopActive) {
     Saver.resetEvidence();
     final Context appCtx = getApplicationContext();
     BG_EXECUTOR.execute(() -> AppController.reconcileActiveLeases(appCtx));
    }
    draw();
   });
  }
  if (!aiHist.isEmpty()) {
   for (AdaptiveAi.ActionRecord rec : aiHist.values()) {
    String stAr = AdaptiveAi.STATUS_ACTIVE.equals(rec.status) ? Lang.pick("Monitoring","قيد المراقبة")
     : (AdaptiveAi.STATUS_KEPT.equals(rec.status) ? Lang.pick("Kept ✓","مُثبّت ✓")
     : (AdaptiveAi.STATUS_USER_BLOCKED.equals(rec.status) ? Lang.pick("Manually excluded","مستثنى يدويًا") : Lang.pick("Auto-rolled back","تم التراجع تلقائيًا")));
    TextView row = text("• " + rec.pkg + " — " + stAr + "\n  " + rec.reason, 11, MUTED, false, Gravity.START);
    row.setPadding(0, dp(4), 0, dp(4));
    row.setOnClickListener(v -> {
     if (AdaptiveAi.STATUS_ACTIVE.equals(rec.status) || AdaptiveAi.STATUS_KEPT.equals(rec.status)) {
      new AlertDialog.Builder(this)
       .setTitle(rec.pkg)
       .setMessage(Lang.pick("Undo and restore this app to its original bucket (" + rec.prevBucket + ") using a fresh check? Manual changes are never overwritten. Also excludes it from Adaptive AI.",
        "هل تريد التراجع واسترجاع التطبيق لحالته الأصلية (" + rec.prevBucket + ") بعد تحقق مباشر؟ لا تُستبدل التعديلات اليدوية، وسيُستثنى من Adaptive AI."))
       .setPositiveButton(Lang.pick("Undo & exclude","تراجع واستثناء"), (d, i) -> {
        final Context appCtx = getApplicationContext();
        BG_EXECUTOR.execute(() -> {
         AppControlEngine.OwnershipRecord ownPre = AppController.loadOwnership(appCtx, rec.pkg);
         if(!AppController.restoreApp(appCtx,rec.pkg,rec.prevBucket,rec.level)){runOnUiIfAlive(()->msg(Lang.pick("Couldn't confirm restoration (manual change, missing ownership, or UID changed); check App Info","تعذر تأكيد الاسترجاع (تعديل يدوي أو ملكية مفقودة أو تغيّر UID)؛ راجع معلومات التطبيق")));return;}
         AppController.setUserProtected(appCtx,rec.pkg,true);
         AppController.setL2Authorized(appCtx,rec.pkg,-1,false);
         store.upsertAiAction(new AdaptiveAi.ActionRecord(
          rec.pkg, rec.level, rec.prevBucket, rec.beforeRate, rec.appliedAt,
          rec.afterRate, AdaptiveAi.STATUS_USER_BLOCKED, 0, Lang.pick("Rolled back by user","تراجع بطلب المستخدم")
         ));
         long uNow = java.lang.System.currentTimeMillis();
         int uUid = ownPre != null ? ownPre.uid : -1;
         String uKey = FeedbackEngine.buildEventKey(rec.pkg, uUid, rec.appliedAt, FeedbackEngine.ACTION_UNDO, String.valueOf(uNow / 1000L));
         store.insertAutopilotEvent(new FeedbackEngine.ActionEvent(
          uKey, uNow, rec.pkg, uUid, FeedbackEngine.ACTION_UNDO,
          AppControlEngine.bucketForLevel(AppControlEngine.fromLegacyActionLevel(rec.level)),
          rec.prevBucket, Lang.pick("User undo & exclude","تراجع واستثناء المستخدم"), "high",
          Lang.pick("Restore original bucket","استرجاع الحالة الأصلية"),
          Lang.pick("Restored and verified fresh","تم الاسترجاع والتحقق المباشر"),
          FeedbackEngine.OUTCOME_ROLLED_BACK, FeedbackEngine.RB_DONE, "", true
         ));
         runOnUiIfAlive(()->{msg(Lang.pick("Restored and excluded","تم الاسترجاع والاستثناء"));draw();});
        });
       })
       .setNegativeButton(Lang.pick("Keep","إبقاء"), null)
       .show();
     }
    });
    aiCard.addView(row);
   }
  }

  // 1) Action Plan Header Card
  LinearLayout planCard = card(content, CARD_BG, 15, 14, 10);
  int activeTips = TipsEngine.countActiveTips(this);
  planCard.addView(text(Lang.pick("Smart optimization plan  • ","خطة التحسين الذكية  •  ") + activeTips + " / " + TipsEngine.CATALOG.size(), 16, MINT, true, Gravity.START));
  TextView planDesc = text(study.headline, 13, WHITE, false, Gravity.START);
  planDesc.setPadding(0, dp(6), 0, dp(10));
  planCard.addView(planDesc);

  button(planCard, Lang.pick("Apply all available tips now","تطبيق جميع النصائح المتاحة الآن"), BG_DARK, MINT, 0, () -> {
   if (!hasWrite && !hasSecure) {
    msg(Lang.pick("Grant Modify System Settings or WRITE_SECURE_SETTINGS first","امنح إذن تعديل الإعدادات أو WRITE_SECURE_SETTINGS أولًا"));
    return;
   }
   StringBuilder list=new StringBuilder();
   for(TipsEngine.Tip t:TipsEngine.CATALOG)if(TipsEngine.eligible(this,t,study,includeAggr))list.append("• ").append(t.title).append("\n");
   if(list.length()==0){msg(Lang.pick("No changes available","لا توجد تعديلات متاحة"));return;}
   new AlertDialog.Builder(this).setTitle(Lang.pick("Confirm permanent changes","تأكيد التعديلات الدائمة")).setMessage(list.toString()).setNegativeButton(Lang.pick("Cancel","إلغاء"),null).setPositiveButton(Lang.pick("Apply","تطبيق"),(d,w)->showApplyReport(TipsEngine.applyRecommended(this,study,includeAggr))).show();
  });

  int savedCount = TipsEngine.countSavedOverrides(this);
  for(String id:Managed.ids)if(Managed.temp(this,id))savedCount++;
  if (savedCount > 0) {
   button(planCard, Lang.pick("Restore all changes to original (","استرجاع جميع التعديلات للأصل (") + savedCount + ")", WHITE, CARD_ALT, AMBER, () -> {
    new AlertDialog.Builder(this)
     .setTitle(Lang.pick("Restore original settings","استرجاع الإعدادات الأصلية"))
     .setMessage(Lang.pick("Includes permanent tips and temporary pauses. Stop experiments and Adaptive Saver from their own buttons.","يشمل النصائح الدائمة والإيقاف المؤقت. أوقف التجارب والتوفير من أزرارهما الخاصة."))
     .setPositiveButton(Lang.pick("Restore","استرجاع"), (d, i) -> {
      for(int k=0;k<3;k++)if(Managed.temp(this,Managed.ids[k]))Managed.change(this,k,0);
      int n = TipsEngine.restoreAll(this);
      boolean pending=TipsEngine.countSavedOverrides(this)>0;for(String id:Managed.ids)pending|=Managed.temp(this,id);msg(pending?Lang.pick("Some settings are still managed. Check permissions and experiments","بعض الإعدادات ما زالت مُدارة. راجع الصلاحيات والتجارب"):Lang.pick("Restore complete","انتهى الاسترجاع"));
      draw();
     })
     .setNegativeButton(Lang.pick("Cancel","إلغاء"), null)
     .show();
   });
  }

  // 2) Permissions Utilization Card
  LinearLayout permCard = card(content, CARD_BG, 14, 13, 10);
  permCard.addView(text(Lang.pick("Permission status (use all available)","حالة الصلاحيات (استغلال كل المتاح)"), 15, WHITE, true, Gravity.START));
  TextView pHint = text(Lang.pick("Every permission is optional and used only to save battery or improve local analysis without cloud access.","كل صلاحية اختيارية ومخصصة لتوفير البطارية أو تحسين دقة دراستك محليًا بدون إنترنت سحابي."), 11, MUTED, false, Gravity.START);
  pHint.setPadding(0, dp(3), 0, dp(8));
  permCard.addView(pHint);

  addPermRow(permCard, Lang.pick("Modify System Settings (WRITE_SETTINGS)","تعديل إعدادات النظام (WRITE_SETTINGS)"), hasWrite,
   Lang.pick("Screen timeout, brightness, haptics, touch sounds, AOD","مهلة الشاشة، السطوع، الاهتزاز، صوت اللمس، AOD"),
   () -> launch(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + getPackageName()))));

  addPermRow(permCard, Lang.pick("Advanced permission (WRITE_SECURE_SETTINGS)","صلاحيات متقدمة (WRITE_SECURE_SETTINGS)"), hasSecure,
   hasSecure ? Lang.pick("Unlocks: Wi-Fi/BT scanning, mobile data, animations, Samsung CPU","مفتوح: فحص Wi-Fi/BT، البيانات، الأنيميشن، معالج سامسونج") : Lang.pick("Tap to copy ADB / Shizuku command (no root)","اضغط لنسخ أمر ADB / Shizuku (بدون روت)"),
   hasSecure ? () -> msg(Lang.pick("Advanced permission is fully enabled!","الصلاحية المتقدمة مفعّلة بالكامل!")) : this::showAdbDialog);

  addPermRow(permCard, Lang.pick("Usage access (PACKAGE_USAGE_STATS)","سجل الاستخدام (PACKAGE_USAGE_STATS)"), hasUsage,
   Lang.pick("Links draining apps to high-drain intervals","ربط التطبيقات المستنزفة بفترات السحب العالي"), this::access);

  addPermRow(permCard, Lang.pick("Smart alerts (POST_NOTIFICATIONS)","التنبيهات الذكية (POST_NOTIFICATIONS)"), hasNotif,
   Lang.pick("80% charge reminder, battery temp, high drain & peak hours","تذكير الشحن 80%، حرارة البطارية، السحب العالي وساعات الذروة"), () -> {
    if (Build.VERSION.SDK_INT >= 33 && !hasNotif) {
     requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 905);
    } else {
     launch(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
    }
   });

  addPermRow(permCard, Lang.pick("Resume after reboot (BOOT_COMPLETED)","الاستئناف بعد إعادة التشغيل (BOOT_COMPLETED)"), true,
   Lang.pick("Enabled automatically to reschedule sampling and adaptive saving","مفعّل تلقائيًا لإعادة جدولة القياس والتوفير التكيّفي"), null);

  addPermRow(permCard, Lang.pick("Network & Wi-Fi read (NETWORK/WIFI_STATE)","قراءة الشبكة وWi-Fi (NETWORK/WIFI_STATE)"), true,
   Lang.pick("Current status: ","الحالة الآن: ") + snap.networkLabel(), null);

  // 3) Smart Study Automation Toggles
  LinearLayout autoCard = card(content, CARD_BG, 14, 13, 10);
  autoCard.addView(text(Lang.pick("Manage permanent & temporary pauses","إدارة الإيقاف الدائم والمؤقت"),15,MINT,true,Gravity.START));
  for(int j=0;j<3;j++){
   final int idx=j;
   TipsEngine.Tip t=TipsEngine.findTip(Managed.ids[j]);
   String mode=Managed.temp(this,t.id)?Lang.pick("Temporary","مؤقت"):TipsEngine.prefs(this).contains(TipsEngine.origKey(t.specs[0]))?Lang.pick("Permanent","دائم"):Lang.pick("Unmanaged","غير مُدار");
   button(autoCard,Extras.names()[j]+" • "+mode,WHITE,CARD_ALT,BORDER,()->manage(idx));
  }
  autoCard.addView(text(Lang.pick("Automation based on your studies","أتمتة مبنية على دراساتك"), 15, WHITE, true, Gravity.START));
  TextView aHint = text(Lang.pick("Connect analysis results directly to saving behavior and alerts.","اربط نتائج التحليل مباشرةً بسلوك التوفير والتنبيهات."), 11, MUTED, false, Gravity.START);
  aHint.setPadding(0, dp(3), 0, dp(8));
  autoCard.addView(aHint);

  addToggleRow(autoCard, Lang.pick("Adaptive saving during measured peak hours","التوفير التكيّفي عند ساعات الذروة المقاسة"),
   Lang.pick("Automatically strengthens saving if the current hour is among your highest-drain hours.","يشدد التوفير تلقائيًا لو كانت الساعة الحالية من أعلى ساعاتك سحبًا."),
   predictivePeak, true, () -> {
    p.edit().putBoolean("predictive_peak", !predictivePeak).apply();
    draw();
   });

  addToggleRow(autoCard, Lang.pick("Enable system Battery Saver in emergencies","تفعيل توفير النظام التلقائي عند الطوارئ"),
   Lang.pick("Enables Battery Saver in tier 2 (≤20%, high temp, or high drain) and restores it on charging.","يفعّل Battery Saver في المستوى 2 (≤20% أو حرارة أو سحب عالي) ويعيده عند الشحن."),
   autoLowPower && hasSecure, hasSecure, () -> {
    if (!hasSecure) { showAdbDialog(); return; }
    p.edit().putBoolean("auto_saver_tier2", !autoLowPower).apply();
    if (autoLowPower) TipsEngine.setLowPower(this, false);
    draw();
   });

  boolean autoSyncTier2 = p.getBoolean("auto_sync_tier2", false);
  addToggleRow(autoCard, Lang.pick("Pause auto-sync temporarily (tier 2)","إيقاف المزامنة التلقائية مؤقتًا (المستوى 2)"),
   Lang.pick("Pauses auto-sync only in emergencies and restores it immediately on charging or exit (standard permission).","يوقف Auto-sync فقط في الطوارئ ويعيدها فورًا عند الشحن أو الخروج (صلاحية عادية)."),
   autoSyncTier2, true, () -> {
    p.edit().putBoolean("auto_sync_tier2", !autoSyncTier2).apply();
    if (autoSyncTier2) TipsEngine.setAutoSyncPaused(this, false);
    draw();
   });

  addToggleRow(autoCard, Lang.pick("80% charge, temperature & peak-hour alerts","تنبيهات 80% والحرارة وساعات الذروة"),
   Lang.pick("Lightweight local notifications without annoying repeats.","إشعارات محلية خفيفة بدون تكرار مزعج."),
   alertsOn && hasNotif, hasNotif, () -> {
    if (!hasNotif && Build.VERSION.SDK_INT >= 33) {
     requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 905);
     return;
    }
    p.edit().putBoolean("alerts_enabled", !alertsOn).apply();
    draw();
   });

  addToggleRow(autoCard, Lang.pick("Include aggressive options (AOD / 60Hz)","تضمين الخيارات القوية (AOD / 60Hz)"),
   Lang.pick("Keeps Always On Display and refresh rate unchanged unless you enable this option.","يُبقي Always On Display ومعدل التحديث كما هما إلا لو فعّلت هذا الخيار."),
   includeAggr, true, () -> {
    p.edit().putBoolean("include_aggressive_tips", !includeAggr).apply();
    draw();
   });

  TextView tileHint = text(Lang.pick("• Quick tile: Add the \"Plus Ultra\" tile to Quick Settings for one-tap toggle with zero background drain.","• زر سريع: يمكنك إضافة مربع «Plus Ultra» في شريط الإشعارات (Quick Settings) للتشغيل والإيقاف بضغطة واحدة بدون استهلاك خلفية."), 11, TEAL, false, Gravity.START);
  tileHint.setPadding(0, dp(4), 0, 0);
  autoCard.addView(tileHint);

  // 4) Auto Reddit Tweaks List
  LinearLayout tipsCard = card(content, CARD_BG, 14, 13, 10);
  tipsCard.addView(text(Lang.pick("Automatic Reddit tips","نصائح Reddit التلقائية"), 15, MINT, true, Gravity.START));
  TextView tHint = text(Lang.pick("Original value is saved before each change and verified after write. ★ marks tips specifically recommended by your study.","كل تعديل يُحفظ أصله قبل التغيير ويتم التحقق منه بعد الكتابة. العلامة ★ تعني أن دراستك أوصت به تحديدًا."), 11, MUTED, false, Gravity.START);
  tHint.setPadding(0, dp(3), 0, dp(8));
  tipsCard.addView(tHint);

  for (TipsEngine.Tip tip : TipsEngine.CATALOG) {
   if (tip.isManual() && !"timeout_cap".equals(tip.id) && !"brightness_cap".equals(tip.id)) continue;
   if ("auto_battery_saver".equals(tip.id)) continue; // shown as toggle above
   TipsEngine.TipState st = TipsEngine.inspect(this, tip);
   boolean rec = StudyEngine.isRecommended(study, tip.id);
   boolean good = st.code == TipsEngine.STATUS_APPLIED || st.code == TipsEngine.STATUS_MANAGED_BY_SAVER;

   LinearLayout item = new LinearLayout(this);
   item.setOrientation(LinearLayout.VERTICAL);
   item.setBackground(box(CARD_ALT, 12, good ? BORDER : (rec ? 0x556bcaff : 0)));
   item.setPadding(dp(12), dp(10), dp(12), dp(10));
   LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(-1, -2);
   ilp.bottomMargin = dp(8);

   String prefix = rec ? "★ " : "";
   item.addView(text(prefix + tip.title, 13, good ? MINT : WHITE, true, Gravity.START));
   TextView why = text(tip.why, 11, MUTED, false, Gravity.START);
   why.setPadding(0, dp(3), 0, dp(4));
   item.addView(why);
   long at=TipsEngine.prefs(this).getLong("at_"+tip.id,0);if(at>0)item.addView(text(Insight.study(rows,at),11,MINT,false,Gravity.START));

   int stColor = good ? MINT : (st.code == TipsEngine.STATUS_NEEDS_SECURE || st.code == TipsEngine.STATUS_NEEDS_WRITE ? AMBER : TEAL);
   item.addView(text(st.detail, 11, stColor, false, Gravity.START));

   item.setOnClickListener(v -> {
    if(Managed.index(tip.id)>=0){manage(Managed.index(tip.id));return;}
    if(Managed.busy(this,tip.id)){msg(Lang.pick("Stop the active experiment first","أوقف التجربة أولًا"));return;}
    if ("timeout_cap".equals(tip.id) || "brightness_cap".equals(tip.id)) {
     changeSaver();
    } else if (st.code == TipsEngine.STATUS_NEEDS_SECURE) {
     showAdbDialog();
    } else if (st.code == TipsEngine.STATUS_NEEDS_WRITE) {
     launch(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + getPackageName())));
    } else if (st.code == TipsEngine.STATUS_UNSUPPORTED) {
     launch(TipsEngine.settingsIntent(tip));
    } else if (st.code == TipsEngine.STATUS_APPLIED) {
     new AlertDialog.Builder(this)
      .setTitle(tip.title)
      .setMessage(Lang.pick("This tip is currently applied. Restore original value?","هذه النصيحة مطبّقة حاليًا. هل تريد استرجاع القيمة الأصلية؟"))
      .setPositiveButton(Lang.pick("Restore original","استرجاع الأصل"), (d, i) -> {
       if(!TipsEngine.restoreTip(this,tip))msg(Lang.pick("Couldn't restore; check permissions","تعذر الاسترجاع، راجع الصلاحيات"));
       draw();
      })
      .setNegativeButton(Lang.pick("Keep","إبقاء"), null)
      .show();
    } else {
     TipsEngine.ApplyResult r = new TipsEngine.ApplyResult();
     TipsEngine.applyTip(this, tip, r);
     if (r.applied > 0) msg(Lang.pick("Applied and verified: ","تم تطبيق والتحقق من: ") + tip.title);
     else if (r.failed > 0) msg(Lang.pick("Couldn't apply on your device — you can open Settings manually","تعذّر التطبيق على جهازك — يمكنك فتح الإعدادات يدويًا"));
     draw();
    }
   });
   tipsCard.addView(item, ilp);
  }

  // 5) Manual Settings Checklist
  LinearLayout manualCard = card(content, CARD_BG, 14, 13, 10);
  manualCard.addView(text(Lang.pick("Manual Reddit steps (Samsung / Android)","خطوات Reddit اليدوية (سامسونج / أندرويد)"), 15, WHITE, true, Gravity.START));
  TextView mHint = text(Lang.pick("Android prevents apps from changing these directly. Tap to open its page or mark complete.","هذه الإعدادات يمنع أندرويد تعديلها من التطبيقات مباشرةً. اضغط لفتح صفحتها أو علّمها كمكتملة."), 11, MUTED, false, Gravity.START);
  mHint.setPadding(0, dp(3), 0, dp(8));
  manualCard.addView(mHint);

  for (TipsEngine.Tip tip : TipsEngine.CATALOG) {
   if (!tip.isManual() || "timeout_cap".equals(tip.id) || "brightness_cap".equals(tip.id)) continue;
   TipsEngine.TipState st = TipsEngine.inspect(this, tip);
   boolean rec = StudyEngine.isRecommended(study, tip.id);

   LinearLayout item = new LinearLayout(this);
   item.setOrientation(LinearLayout.VERTICAL);
   item.setBackground(box(CARD_ALT, 12, st.manualDone ? BORDER : (rec ? 0x55f5b95b : 0)));
   item.setPadding(dp(12), dp(10), dp(12), dp(10));
   LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(-1, -2);
   ilp.bottomMargin = dp(8);

   item.addView(text((st.manualDone ? "✓ " : (rec ? "★ " : "○ ")) + tip.title, 13, st.manualDone ? MINT : WHITE, true, Gravity.START));
   TextView why = text(tip.why, 11, MUTED, false, Gravity.START);
   why.setPadding(0, dp(3), 0, dp(4));
   item.addView(why);
   long at=TipsEngine.prefs(this).getLong("at_"+tip.id,0);if(at>0)item.addView(text(Insight.study(rows,at),11,MINT,false,Gravity.START));
   item.addView(text(st.detail, 11, st.manualDone ? MINT : TEAL, false, Gravity.START));

   item.setOnClickListener(v -> {
    AlertDialog.Builder b = new AlertDialog.Builder(this)
     .setTitle(tip.title)
     .setMessage(tip.why)
     .setPositiveButton(Lang.pick("Open Settings","فتح الإعدادات"), (d, i) -> launch(TipsEngine.settingsIntent(tip)))
     .setNeutralButton(st.manualDone ? Lang.pick("Unmark complete","إلغاء الإكمال") : Lang.pick("Done ✓","تم التنفيذ ✓"), (d, i) -> {
      TipsEngine.setManualDone(this, tip.id, !st.manualDone);
      draw();
     });
    if (tip.fallbackUrl != null) {
     b.setNegativeButton(Lang.pick("Samsung guide","دليل سامسونج"), (d, i) -> launch(new Intent(Intent.ACTION_VIEW, Uri.parse(tip.fallbackUrl))));
    } else {
     b.setNegativeButton(Lang.pick("Close","إغلاق"), null);
    }
    b.show();
   });
   manualCard.addView(item, ilp);
  }

  // 6) Reddit Myths Card
  LinearLayout myths = card(content, CARD_BG, 14, 12, 10);
  myths.addView(text(Lang.pick("Common myths warned against on Reddit (r/S24Ultra)","خرافات شائعة حذّر منها Reddit (r/S24Ultra)"), 13, AMBER, true, Gravity.START));
  myths.addView(text(
   Lang.pick("• Don't repeatedly force-close background apps — reopening them uses more battery.\n","• لا تغلق التطبيقات من الخلفية باستمرار (Force Close) — إعادة فتحها تستهلك بطارية أكبر.\n")
   + Lang.pick("• Don't turn off auto-brightness if comfortable with it — the system usually dims smarter than manual tweaking.\n","• لا توقف السطوع التلقائي إن كنت مرتاحًا معه — النظام يخفض الإضاءة أذكى من التعديل اليدوي غالبًا.\n")
   + Lang.pick("• Security updates matter and don't ruin battery; drain settles a few days after updating.\n","• تحديثات الأمان مهمة ولا تضر البطارية؛ الاستهلاك يستقر بعد بضعة أيام من التحديث.\n")
   + Lang.pick("• Wi-Fi uses less power than mobile data, especially with weak signal.","• استخدام Wi-Fi أوفر للطاقة من بيانات الهاتف، خاصةً مع ضعف الإشارة."),
   11, MUTED, false, Gravity.START
  ));
 }

 private void drawAnalytics(BatteryInfo.Snapshot snap, List<Model.Point> rows) {
  double avgAll = Model.averageRate(rows, 0);
  double avg24 = Model.averageRate(rows, 24);
  double btMae = Model.backtestMae(rows);
  double recMae = Model.recordedMae(rows);

  // 1) BatteryStats & Wakelock Analyzer card (live via Shizuku/DUMP or imported .txt)
  BatteryStatsParser.Report bs = lastStats;
  LinearLayout bsCard = card(content, CARD_ALT, 14, 13, 10);
  bsCard.addView(text(Lang.pick("BatteryStats & Wakelocks analyzer (like BetterBatteryStats)","محلل BatteryStats وWakelocks (مثل BetterBatteryStats)"), 15, MINT, true, Gravity.START));
  if (bs == null || !bs.hasData()) {
   TextView emptyBs = text(
    Lang.pick("BatteryStats scan has not been run yet.\nEnable Shizuku or grant DUMP for live scanning, or import a dumpsys batterystats (.txt) file.","لم يتم تشغيل فحص BatteryStats بعد.\nفعّل Shizuku أو امنح صلاحية DUMP للفحص المباشر، أو استورد ملف dumpsys batterystats (.txt)."),
    12, MUTED, false, Gravity.START
   );
   emptyBs.setPadding(0, dp(5), 0, dp(8));
   bsCard.addView(emptyBs);
   button(bsCard, Lang.pick("Scan BatteryStats live now","فحص BatteryStats مباشر الآن"), BG_DARK, MINT, 0, () -> runBatteryStatsScan(false));
   button(bsCard, Lang.pick("Import batterystats.txt","استيراد ملف batterystats.txt"), WHITE, CARD_BG, BORDER, this::requestBatteryStatsImport);
  } else {
   StringBuilder bsb = new StringBuilder();
   long nowBsUi = java.lang.System.currentTimeMillis();
   String bsFresh = BatteryStatsParser.freshnessCode(lastStatsTime, nowBsUi, EvidenceValidator.MAX_EVIDENCE_AGE_MS, lastStatsImported);
   bsb.append(Lang.pick("Window: batterystats --charged (separate from 24h samples)", "النافذة: batterystats --charged (مستقلة عن عينات 24س)"));
   bsb.append(Lang.pick("\n• Freshness: ", "\n• الحداثة: ")).append(BatteryStatsParser.freshnessLabel(bsFresh, lastStatsImported));
   bsb.append(Lang.pick(" | Source: "," | المصدر: ")).append(lastStatsSource);
   String evNote = lastStatsImported
    ? Lang.pick("Display only (imported historical report)", "للعرض فقط (تقرير تاريخي مستورد)")
    : (!EvidenceValidator.hasVerifiedEpoch(bs)
       ? EvidenceValidator.reasonText("missing_epoch")
       : Saver.evidenceStatusLabel());
   if (evNote != null && !evNote.isEmpty()) {
    bsb.append(Lang.pick("\n• Evidence: ","\n• الأدلة: ")).append(evNote);
   }
   IdleAnalyzer.IdleReport idrUi = IdleAnalyzer.analyze(bs, -1);
   bsb.append("\n• ").append(idrUi.overallNote);
   if (idrUi.idleWarning) {
    bsb.append(Lang.pick("\n• Idle status: warning (adequate screen-off evidence)", "\n• حالة الخمول: تحذير (أدلة شاشة مغلقة كافية)"));
   } else if (idrUi.screenOffAdequate) {
    bsb.append(Lang.pick("\n• Idle status: no idle warning", "\n• حالة الخمول: لا يوجد تحذير خمول"));
   } else {
    bsb.append(Lang.pick("\n• Idle status: no warning (", "\n• حالة الخمول: لا تحذير ("))
       .append(idrUi.reasonCode).append(')');
   }
   long bsAgeMin = (lastStatsTime > 0L && nowBsUi >= lastStatsTime) ? ((nowBsUi - lastStatsTime) / 60_000L) : -1L;
   IntervalEngine.Summary s24Bs = IntervalEngine.summarize(rows, nowBsUi - 86_400_000L);
   bsb.append("\n\n").append(DiagnosticZipExporter.buildWindowComparisonText(bs, bsAgeMin, s24Bs));
   if(bs.totalEstMah>0) bsb.append(String.format(Locale.US,Lang.pick("\n• System est. total energy %.1f mAh","\n• تقدير النظام لإجمالي الطاقة %.1f mAh"),bs.totalEstMah));
   if (bs.screenOffDrainPerHr >= 0) bsb.append(String.format(Locale.US, Lang.pick("\n• Screen-off drain in system window: %.2f%%/hr","\n• سحب إغلاق الشاشة في فترة النظام: %.2f%%/س"), bs.screenOffDrainPerHr));
   if (bs.weakSignalPct >= 0) bsb.append(String.format(Locale.US, Lang.pick("\n• Weak signal time: %.1f%%","\n• وقت الشبكة الضعيفة: %.1f%%"), bs.weakSignalPct));
   if (bs.pulseKSelfMah >= 0) bsb.append(String.format(Locale.US, Lang.pick("\n• Plus Ultra self-drain: %.1f mAh","\n• استهلاك Plus Ultra نفسه: %.1f mAh"), bs.pulseKSelfMah));
   if (bs.screenMah > 0 || bs.cellStandbyMah > 0 || bs.wifiMah > 0) {
    bsb.append(Lang.pick("\n• Breakdown: ","\n• مكونات: "));
    if (bs.screenMah > 0) bsb.append(String.format(Locale.US, Lang.pick("screen %.0f ","شاشة %.0f "), bs.screenMah));
    if (bs.cellStandbyMah > 0) bsb.append(String.format(Locale.US, Lang.pick("network %.0f ","شبكة %.0f "), bs.cellStandbyMah));
    if (bs.wifiMah > 0) bsb.append(String.format(Locale.US, "Wi-Fi %.0f ", bs.wifiMah));
    bsb.append("mAh");
   }
   TextView bsMeta = text(bsb.toString(), 12, WHITE, false, Gravity.START);
   bsMeta.setPadding(0, dp(5), 0, dp(8));
   bsCard.addView(bsMeta);

   int shownApps = 0;
   for (BatteryStatsParser.AppDrain ad : bs.topApps) {
    boolean isPkg = ad.restrictable&&!ad.sharedUid&&AppController.isSafePackageName(ad.label)&&ad.label.contains(".");
    boolean prot = isPkg && AppController.isProtected(this, ad.label);
    StringBuilder line = new StringBuilder();
    line.append(prot ? Lang.pick("Protected • ","محمي • ") : "").append(ad.label)
     .append(ad.mah>0?String.format(Locale.US,"  (%.1f mAh)",ad.mah):Lang.pick(" (energy unavailable)"," (الطاقة غير متاحة)"));
    if (ad.wakelockMs >= 60000L) line.append(" • WL ").append(Math.round(ad.wakelockMs / 60000.0)).append(Lang.pick("min","د"));
    if (ad.alarmWakeups >= 5) line.append(" • ").append(ad.alarmWakeups).append(Lang.pick(" alarms"," تنبيه"));
    final String targetPkg = ad.label;
    button(bsCard, line.toString(), prot ? MINT : (ad.wakelockMs >= 600000L ? AMBER : WHITE), CARD_BG, BORDER, () -> {
     if (!isPkg) { msg(Lang.pick("System component (","مكوّن نظام (") + targetPkg + ")"); return; }
     String cat = AppControlEngine.protectedCategory(targetPkg);
     boolean shzOk = ShizukuBridge.hasShizukuPermission(this);
     String dialogMsg = prot
      ? Lang.pick("App is protected in Smart Whitelist.","التطبيق محمي داخل Smart Whitelist.")
      : (!cat.isEmpty()
         ? Lang.pick("Protected category (" + cat + ") — automatic restriction is blocked.","فئة محمية (" + cat + ") — التقييد التلقائي محظور.")
         : (shzOk
            ? Lang.pick("Preview before applying reversible L2 Rare restriction (verified fresh).","معاينة قبل تطبيق تقييد L2 Rare القابل للاسترجاع (تحقق مباشر).")
            : AppControlEngine.rootlessAdvice(targetPkg)));
     AlertDialog.Builder db = new AlertDialog.Builder(this)
      .setTitle(targetPkg)
      .setMessage(dialogMsg);
     db.setPositiveButton(Lang.pick("App Info","معلومات التطبيق"), (d, i) -> launch(AppController.appInfoIntent(targetPkg)));
     if (!prot && cat.isEmpty() && shzOk) {
      db.setNeutralButton(Lang.pick("Preview L2 (Rare)","معاينة L2 (Rare)"), (d, i) -> {
       final Context appCtx = getApplicationContext();
       BG_EXECUTOR.execute(() -> {
        int uid = AppController.resolveSingleAppUid(appCtx, targetPkg);
        String freshBucket = AppController.getStandbyBucketFresh(appCtx, targetPkg);
        BatteryInfo.Snapshot curSnap = BatteryInfo.read(appCtx);
        BatteryStatsParser.Report verifiedStats = Saver.getVerifiedDeltaForApp(targetPkg);
        BatteryStatsParser.AppDrain vAd = null;
        if (verifiedStats != null) {
         for (BatteryStatsParser.AppDrain it : verifiedStats.topApps) {
          if (targetPkg.equals(it.label)) { vAd = it; break; }
         }
        }
        // Preview assumes L2 auth will be granted on explicit user confirmation below.
        long previewGen = Saver.evidenceGeneration();
        String previewEpoch = Saver.evidenceEpoch();
        AppControlEngine.AppAuth existingAuth = AppController.getAppAuth(appCtx, targetPkg, uid);
        AppControlEngine.AppAuth previewAuth = new AppControlEngine.AppAuth(true, uid, existingAuth.l3OptIn, existingAuth.l3BoundUid, existingAuth.verifiedRepeatBgCount);
        AppControlEngine.GateInput previewIn = new AppControlEngine.GateInput(
         targetPkg, AppControlEngine.LEVEL_RARE, p.getBoolean("autopilot_stop", false),
         curSnap.isChargingOrFull(), Saver.isChargingBoundaryActive(),
         uid, uid < 0, uid < 0, uid >= 0 ? UidResolver.KIND_APP : UidResolver.KIND_UNKNOWN, uid >= 0 ? 1 : 0,
         verifiedStats, vAd, Saver.evidenceSnapshotWallMs(), java.lang.System.currentTimeMillis(), EvidenceValidator.MAX_EVIDENCE_AGE_MS,
         false, previewAuth,
         AppController.getAllPolicies(appCtx), AppController.getUserAddedWhitelist(appCtx), AppController.getUserRemovedWhitelist(appCtx),
         AppController.collectRuntimeProtected(appCtx), freshBucket, freshBucket, false,
         Lang.pick("Manual BatteryStats review","مراجعة BatteryStats يدوية"),
         uid, previewEpoch, previewGen, previewGen, true
        );
        AppControlEngine.GateResult res = AppControlEngine.evaluateGate(previewIn);
        String previewText = AppControlEngine.buildPreview(previewIn, res, freshBucket);
        runOnUiIfAlive(() -> {
         AlertDialog.Builder pb = new AlertDialog.Builder(this)
          .setTitle(Lang.pick("Preview: L2 Rare","معاينة: L2 Rare"))
          .setMessage(previewText)
          .setNegativeButton(Lang.pick("Cancel","إلغاء"), null);
         if (res.allowed) {
          pb.setPositiveButton(Lang.pick("Authorize & Apply","تفويض وتطبيق"), (dd, ww) -> {
           BG_EXECUTOR.execute(() -> {
            if (!AppController.setL2Authorized(appCtx, targetPkg, uid, true)) {
             runOnUiIfAlive(() -> msg(Lang.pick("Failed to persist authorization","تعذّر حفظ التفويض")));
             return;
            }
            AppControlEngine.MutationOutcome out = AppController.applyControlled(appCtx, previewIn, freshBucket);
            if (out.ok && out.record != null) {
             long aNow = java.lang.System.currentTimeMillis();
             double hrs = (verifiedStats != null && verifiedStats.timeOnBatteryMs > 600_000) ? (verifiedStats.timeOnBatteryMs / 3_600_000.0) : -1;
             BatteryStatsParser.AppDrain fAd = previewIn.appDrain;
             double bMahHr = (fAd != null && hrs > 0 && BatteryStatsParser.isMetricUsable(fAd.energyState) && fAd.mah > 0) ? (fAd.mah / hrs) : -1;
             double bWlHr = (fAd != null && hrs > 0 && BatteryStatsParser.isMetricUsable(fAd.wakelockState) && fAd.wakelockMs > 0) ? ((fAd.wakelockMs / 60_000.0) / hrs) : -1;
             store.upsertAiAction(new AdaptiveAi.ActionRecord(
              targetPkg, 1, out.record.prevBucket, Math.max(0, avg24),
              aNow, -1, AdaptiveAi.STATUS_ACTIVE, 0,
              Lang.pick("Authorized L2 restriction from BatteryStats","تقييد L2 مصرح من BatteryStats"),
              bMahHr, bWlHr
             ));
             String ek = FeedbackEngine.buildEventKey(targetPkg, out.record.uid, aNow, FeedbackEngine.ACTION_APPLY, out.record.targetBucket);
             store.insertAutopilotEvent(new FeedbackEngine.ActionEvent(
              ek, aNow, targetPkg, out.record.uid, FeedbackEngine.ACTION_APPLY,
              out.record.prevBucket, out.record.targetBucket,
              Lang.pick("Authorized L2 from BatteryStats","تقييد L2 مصرح من BatteryStats"), "medium",
              bMahHr > 0.5 ? String.format(Locale.US, Lang.pick("≥10%% drop vs %.1f mAh/h", "انخفاض ≥10%% عن %.1f mAh/س"), bMahHr)
               : Lang.pick("Comparable per-UID reduction", "انخفاض مقارن لكل UID"),
              Lang.pick("Applied and verified fresh", "تم التطبيق والتحقق المباشر"),
              FeedbackEngine.OUTCOME_PENDING, FeedbackEngine.RB_NONE, "", true
             ));
            }
            runOnUiIfAlive(() -> { msg(out.message); draw(); });
           });
          });
         }
         pb.setNeutralButton(Lang.pick("Preview L3 (4h)","معاينة L3 (4 س)"), (dd, ww) -> {
          BG_EXECUTOR.execute(() -> {
           AppControlEngine.OwnershipRecord exOwn = AppController.loadOwnership(appCtx, targetPkg);
           boolean ownsL2Now = exOwn != null && AppControlEngine.OWN_APPLIED.equals(exOwn.state)
            && exOwn.level == AppControlEngine.LEVEL_RARE && exOwn.uid == uid;
           AppControlEngine.AppAuth l3PreviewAuth = new AppControlEngine.AppAuth(
            existingAuth.l2Authorized, existingAuth.l2BoundUid, true, uid, existingAuth.verifiedRepeatBgCount);
           AppControlEngine.GateInput l3In = new AppControlEngine.GateInput(
            targetPkg, AppControlEngine.LEVEL_RESTRICTED, p.getBoolean("autopilot_stop", false),
            curSnap.isChargingOrFull(), Saver.isChargingBoundaryActive(),
            uid, uid < 0, uid < 0, uid >= 0 ? UidResolver.KIND_APP : UidResolver.KIND_UNKNOWN, uid >= 0 ? 1 : 0,
            verifiedStats, previewIn.appDrain, Saver.evidenceSnapshotWallMs(), java.lang.System.currentTimeMillis(), EvidenceValidator.MAX_EVIDENCE_AGE_MS,
            false, l3PreviewAuth,
            AppController.getAllPolicies(appCtx), AppController.getUserAddedWhitelist(appCtx), AppController.getUserRemovedWhitelist(appCtx),
            AppController.collectRuntimeProtected(appCtx), freshBucket, freshBucket, ownsL2Now,
            Lang.pick("Explicit temporary L3 opt-in (4h lease)","موافقة L3 مؤقتة صريحة (مهلة 4 ساعات)"),
            uid, previewEpoch, previewGen, previewGen, true
           );
           AppControlEngine.GateResult l3Res = AppControlEngine.evaluateGate(l3In);
           String l3Text = AppControlEngine.buildPreview(l3In, l3Res, freshBucket);
           runOnUiIfAlive(() -> {
            AlertDialog.Builder lb = new AlertDialog.Builder(this)
             .setTitle(Lang.pick("Preview: L3 Temporary (4h)","معاينة: L3 مؤقت (4 س)"))
             .setMessage(l3Text)
             .setNegativeButton(Lang.pick("Cancel","إلغاء"), null);
            if (l3Res.allowed) {
             lb.setPositiveButton(Lang.pick("Strong Opt-In & Apply","موافقة مشددة وتطبيق"), (d3, w3) -> {
              BG_EXECUTOR.execute(() -> {
               if (!AppController.setL3OptIn(appCtx, targetPkg, uid, true)) {
                runOnUiIfAlive(() -> msg(Lang.pick("Failed to persist L3 opt-in","تعذّر حفظ موافقة L3")));
                return;
               }
               AppControlEngine.MutationOutcome out3 = AppController.applyControlled(appCtx, l3In, freshBucket);
               if (out3.ok && out3.record != null) {
                long aNow3 = java.lang.System.currentTimeMillis();
                store.upsertAiAction(new AdaptiveAi.ActionRecord(
                 targetPkg, 2, out3.record.prevBucket, Math.max(0, avg24),
                 aNow3, -1, AdaptiveAi.STATUS_ACTIVE, 0,
                 Lang.pick("Temporary L3 opt-in (4h bounded lease)","تقييد L3 مؤقت (مهلة 4 س)")
                ));
                String ek3 = FeedbackEngine.buildEventKey(targetPkg, out3.record.uid, aNow3, FeedbackEngine.ACTION_APPLY, out3.record.targetBucket);
                store.insertAutopilotEvent(new FeedbackEngine.ActionEvent(
                 ek3, aNow3, targetPkg, out3.record.uid, FeedbackEngine.ACTION_APPLY,
                 out3.record.prevBucket, out3.record.targetBucket,
                 Lang.pick("Temporary L3 opt-in (4h)","موافقة L3 مؤقتة (4 س)"), "high",
                 Lang.pick("Auto-restores after 4h if unchanged","استرجاع تلقائي بعد 4 س إن لم يُعدَّل"),
                 Lang.pick("Applied and verified fresh","تم التطبيق والتحقق المباشر"),
                 FeedbackEngine.OUTCOME_PENDING, FeedbackEngine.RB_NONE, "", true
                ));
               }
               runOnUiIfAlive(() -> { msg(out3.message); draw(); });
              });
             });
            }
            lb.show();
           });
          });
         });
         pb.show();
        });
       });
      });
     }
     db.setNegativeButton(prot ? Lang.pick("Remove protection","إزالة الحماية") : Lang.pick("Add to protection","إضافة للحماية"), (d, i) -> {
      AppController.setUserProtected(this, targetPkg, !prot);
      if (!prot) {
       final Context appCtx = getApplicationContext();
       BG_EXECUTOR.execute(() -> AppController.reconcileActiveLeases(appCtx));
      }
      msg(prot ? Lang.pick("Protection removed","تمت إزالة الحماية") : Lang.pick("App added to Smart Whitelist","تمت إضافة التطبيق إلى Smart Whitelist"));
      draw();
     });
     db.show();
    });
    if (++shownApps >= 10) break;
   }

   if (!bs.partialLocks.isEmpty() || !bs.kernelLocks.isEmpty()) {
    long wlWinMs = bs.timeOnBatteryMs > 0 ? (long) bs.timeOnBatteryMs : (long) bs.realtimeMs;
    StringBuilder wlTxt = new StringBuilder();
    if (!bs.partialLocks.isEmpty()) {
     wlTxt.append(Lang.pick("Top Partial Wakelocks (concurrent locks may overlap; bounded to window):","أعلى Partial Wakelocks (قد تتداخل الأقفال المتزامنة؛ مُقيّدة بالنافذة):"));
     for (int i = 0; i < Math.min(10, bs.partialLocks.size()); i++) {
      BatteryStatsParser.WakelockEntry w = bs.partialLocks.get(i);
      String owner = BatteryStatsParser.resolveWakelockOwner(bs, w.owner);
      String sharedMark = BatteryStatsParser.isSharedOrSystemOwner(bs, w.owner) ? Lang.pick(" [shared/system]"," [مشترك/نظام]") : "";
      long effDur = (wlWinMs > 0L && w.durationMs > wlWinMs) ? wlWinMs : Math.max(0L, w.durationMs);
      wlTxt.append("\n• ").append(w.name).append(" (").append(owner).append(sharedMark).append(") — ")
       .append(fmtDuration(effDur / 60000.0)).append(" / ").append(w.count).append("×");
     }
    }
    if (!bs.kernelLocks.isEmpty()) {
     if (wlTxt.length() > 0) wlTxt.append("\n\n");
     wlTxt.append(Lang.pick("Top Kernel Wakelocks:","أعلى Kernel Wakelocks:"));
     for (int i = 0; i < Math.min(3, bs.kernelLocks.size()); i++) {
      BatteryStatsParser.WakelockEntry w = bs.kernelLocks.get(i);
      long effDur = (wlWinMs > 0L && w.durationMs > wlWinMs) ? wlWinMs : Math.max(0L, w.durationMs);
      wlTxt.append("\n• ").append(w.name).append(" — ")
       .append(fmtDuration(effDur / 60000.0)).append(" / ").append(w.count).append("×");
     }
    }
    TextView wv = text(wlTxt.toString(), 11, MUTED, false, Gravity.START);
    wv.setPadding(0, dp(4), 0, dp(8));
    bsCard.addView(wv);
   }
   button(bsCard, Lang.pick("Refresh BatteryStats scan","تحديث فحص BatteryStats"), WHITE, CARD_BG, BORDER, () -> runBatteryStatsScan(false));
  }

  // 1.1) Selectable Period Strip (1h..90d) + 10-Metric Confidence Matrix
  HorizontalScrollView pStripSv = new HorizontalScrollView(this);
  pStripSv.setHorizontalScrollBarEnabled(false);
  LinearLayout pStrip = new LinearLayout(this);
  pStrip.setOrientation(LinearLayout.HORIZONTAL);
  int[] pHrs = {1, 6, 24, 72, 168, 336, 720, 2160};
  String[] pLbl = {Lang.pick("1h","1س"), Lang.pick("6h","6س"), Lang.pick("24h","24س"), Lang.pick("3d","3ي"), Lang.pick("7d","7ي"), Lang.pick("14d","14ي"), Lang.pick("30d","30ي"), Lang.pick("90d","90ي")};
  for (int i = 0; i < pHrs.length; i++) {
   final int h = pHrs[i];
   boolean sel = (selectedPeriodHrs == h);
   TextView ch = text(pLbl[i], 11, sel ? BG_DARK : WHITE, sel, Gravity.CENTER);
   ch.setBackground(box(sel ? MINT : CARD_ALT, 10, sel ? 0 : BORDER));
   ch.setPadding(dp(10), dp(6), dp(10), dp(6));
   LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
   lp.setMarginEnd(dp(5));
   ch.setOnClickListener(v -> { selectedPeriodHrs = h; draw(); });
   pStrip.addView(ch, lp);
  }
  pStripSv.addView(pStrip);
  content.addView(pStripSv);

  long anNow = java.lang.System.currentTimeMillis();
  IntervalEngine.Summary pSum = IntervalEngine.summarize(rows, anNow - (long) selectedPeriodHrs * 3600000L);
  WakelockEngine.Report wlRep = WakelockEngine.analyze(bs);
  IdleAnalyzer.IdleReport idRep = IdleAnalyzer.analyze(bs, wlRep.totalWakeups);
  ChargeTracker.HealthSummary chSumTmp = ChargeTracker.summarize(renderCharges);
  int mlTestsCount = renderMlState != null ? renderMlState.offlineTests : 0;
  ForecastEngine.LiveStats fcLive = renderForecastLog != null ? renderForecastLog.stats() : new ForecastEngine.LiveStats(0, -1, -1, 0, 0, -1);
  ConfidenceEngine.Matrix cm = ConfidenceEngine.evaluateWithForecast(pSum, bs, chSumTmp.validSessions, mlTestsCount, ExperimentStore.loadAll(this).size(), Math.min(rows.size() / 2, 10), fcLive.coverage80Pct, fcLive.calibratedCount);
  LinearLayout cfCard = card(content, CARD_BG, 14, 12, 10);
  cfCard.addView(text(Lang.pick("Confidence & data quality matrix (10 independent metrics)","مصفوفة الثقة وجودة البيانات (10 مؤشرات مستقلة)"), 14, TEAL, true, Gravity.START));
  String cfTxt = Lang.pick("• Overall drain: ","• الاستهلاك العام: ") + ConfidenceEngine.labelAr(cm.overallDrain.level) + " (" + cm.overallDrain.scorePct + "%)"
   + Lang.pick("\n• Screen on: ","\n• شاشة مفتوحة: ") + ConfidenceEngine.labelAr(cm.screenOnDrain.level) + Lang.pick(" | Screen off: "," | شاشة مغلقة: ") + ConfidenceEngine.labelAr(cm.screenOffDrain.level)
   + Lang.pick("\n• App attribution (UID): ","\n• نسبة التطبيقات (UID): ") + ConfidenceEngine.labelAr(cm.appAttribution.level)
   + Lang.pick("\n• Network: ","\n• الشبكة: ") + ConfidenceEngine.labelAr(cm.network.level) + Lang.pick(" | Deep sleep: "," | السكون العميق: ") + ConfidenceEngine.labelAr(cm.deepSleep.level)
   + Lang.pick("\n• Capacity health: ","\n• صحة السعة: ") + ConfidenceEngine.labelAr(cm.capacity.level) + Lang.pick(" | Savings: "," | التوفير: ") + ConfidenceEngine.labelAr(cm.savings.level)
   + Lang.pick("\n• Local ML: ","\n• التعلّم المحلي ML: ") + ConfidenceEngine.labelAr(cm.ml.level) + Lang.pick(" | Experiments: "," | التجارب: ") + ConfidenceEngine.labelAr(cm.experiments.level)
   + Lang.pick("\n• Sleep diagnosis: ","\n• تشخيص السكون: ") + idRep.summaryAr;
  cfCard.addView(text(cfTxt, 11, WHITE, false, Gravity.START));

  if (!wlRep.topPartial.isEmpty()) {
   LinearLayout wkCard = card(content, CARD_BG, 14, 12, 10);
   wkCard.addView(text(Lang.pick("Wakelock & alarm intelligence (top 20)","ذكاء Wakelocks والتنبيهات (أعلى 20)"), 14, AMBER, true, Gravity.START));
   StringBuilder wb = new StringBuilder();
   for (int i = 0; i < Math.min(10, wlRep.topPartial.size()); i++) {
    WakelockEngine.RankedEntry w = wlRep.topPartial.get(i);
    wb.append("• ").append(w.name).append(" (").append(w.owner).append("): ")
      .append(Math.round(w.totalMs / 60000.0)).append(Lang.pick("min / ","د / ")).append(w.count).append("× [").append(w.tag).append("]\n");
   }
   wkCard.addView(text(wb.toString().trim(), 11, WHITE, false, Gravity.START));
  }

  // 1.25) Accurate Interval Breakdown (24h / 7d / 14d / 30d) + Battery Savings Calculator
  long nowAn = java.lang.System.currentTimeMillis();
  IntervalEngine.Summary sum24 = IntervalEngine.summarize(rows, nowAn - 86400000L);
  LinearLayout ivCard = card(content, CARD_BG, 14, 12, 10);
  ivCard.addView(text(Lang.pick("Recorded interval analysis","تحليل الفترات المسجلة"), 15, MINT, true, Gravity.START));
  long latestPtTs = 0L;
  for (Model.Point pt : rows) if (pt != null && pt.timestamp > latestPtTs) latestPtTs = pt.timestamp;
  String s24Fresh = BatteryStatsParser.freshnessCode(latestPtTs, nowAn, 2L * 3600_000L, false);
  StringBuilder ivb = new StringBuilder();
  ivb.append(Lang.pick("Last 24h samples (independent from --charged): ", "عينات آخر 24 ساعة (مستقلة عن --charged): "))
     .append(sum24.totalSamples).append(Lang.pick(" intervals ("," فترة ("))
     .append(sum24.totalMin).append(Lang.pick(" min coverage) • ", " د تغطية) • "))
     .append(BatteryStatsParser.freshnessLabel(s24Fresh, false))
     .append(" • ").append(IntervalEngine.confidenceLabelAr(sum24.confidence));
  if (sum24.stepUncertaintyPctHr > 0) ivb.append(String.format(Locale.US, Lang.pick(" (1-point impact on avg %.2f/hr)"," (أثر نقطة واحدة على المتوسط %.2f/س)"), sum24.stepUncertaintyPctHr));
  if (sum24.allRate >= 0) ivb.append(String.format(Locale.US, Lang.pick("\n• All: %.2f/hr (%d min)","\n• الكل: %.2f/س (%d د)"), sum24.allRate, sum24.totalMin));
  if (sum24.screenOnRate >= 0) ivb.append(String.format(Locale.US, Lang.pick("\n• Screen on: %.2f/hr (%d min)","\n• شاشة مفتوحة: %.2f/س (%d د)"), sum24.screenOnRate, sum24.screenOnMin));
  if (sum24.screenOffRate >= 0) ivb.append(String.format(Locale.US, Lang.pick("\n• Screen off: %.2f/hr (%d min)","\n• شاشة مغلقة: %.2f/س (%d د)"), sum24.screenOffRate, sum24.screenOffMin));
  if (sum24.mixedRate >= 0) ivb.append(String.format(Locale.US, Lang.pick("\n• Mixed intervals: %.2f/hr (%d min)","\n• فترات مختلطة: %.2f/س (%d د)"), sum24.mixedRate, sum24.mixedMin));
  if (sum24.wifiRate >= 0) ivb.append(String.format(Locale.US, Lang.pick("\n• Wi-Fi: %.2f/hr (%d min)","\n• Wi-Fi: %.2f/س (%d د)"), sum24.wifiRate, sum24.wifiMin));
  if (sum24.cellRate >= 0) ivb.append(String.format(Locale.US, Lang.pick("\n• Mobile data: %.2f/hr (%d min)","\n• بيانات محمول: %.2f/س (%d د)"), sum24.cellRate, sum24.cellMin));
  ivb.append(Lang.pick("\n• Charge cycles: ","\n• دورات الشحن: ")).append(snap.cycleCount > 0 ? String.valueOf(snap.cycleCount) : Lang.pick("Unavailable","غير متاح"));
  if (bs != null && bs.samsungHealthAsoc > 0) ivb.append(Lang.pick("\n• Battery health (Samsung ASOC): ","\n• صحة البطارية (Samsung ASOC): ")).append(bs.samsungHealthAsoc).append('%');
  LocalMl.WindowStats w7 = LocalMl.rollingWindow(rows, 7, nowAn);
  LocalMl.WindowStats w14 = LocalMl.rollingWindow(rows, 14, nowAn);
  LocalMl.WindowStats w30 = LocalMl.rollingWindow(rows, 30, nowAn);
  ivb.append(Lang.pick("\n• Rolling windows: 7d=","\n• النوافذ المتدحرجة: 7ي=")).append(w7.avgRate >= 0 ? fmt(w7.avgRate) : "—")
     .append(Lang.pick(" | 14d="," | 14ي=")).append(w14.avgRate >= 0 ? fmt(w14.avgRate) : "—")
     .append(Lang.pick(" | 30d="," | 30ي=")).append(w30.avgRate >= 0 ? fmt(w30.avgRate) : "—");
  List<VersionHistory.Boundary> vBoundsUi = VersionHistory.decode(p.getString("version_history", ""));
  VersionHistory.ComparisonReport vRepUi = VersionHistory.compareByVersion(rows, vBoundsUi);
  ivb.append(Lang.pick("\n• By app build (boundaries excluded):\n", "\n• حسب إصدار التطبيق (مع استبعاد فترات العبور):\n"))
     .append(VersionHistory.summaryText(vRepUi));
  if (prevStats != null && bs != null) {
   BatteryStatsParser.DiffResult df = BatteryStatsParser.diff(prevStats, bs);
   ivb.append(df.resetDetected ? Lang.pick("\n• BatteryStats diff: counter reset detected","\n• فرق BatteryStats: تم رصد إعادة تعيين للعداد")
    : String.format(Locale.US, Lang.pick("\n• Report diff: %.1f hr • %d active apps","\n• فرق التقريرين: %.1f س • %d تطبيق نشط"), df.deltaTimeHrs, df.deltaApps.size()));
  }
  double sot=0,covered=0;
  for(Model.Point point:rows)if(point.timestamp-point.durationMin*60000L>=nowAn-86400000L&&point.screenOnFrac>=0){
   covered+=point.durationMin;sot+=point.durationMin*point.screenOnFrac;
  }
  if(covered>0)ivb.append(String.format(Locale.US,Lang.pick("\nEst. interactive time %.0f min of %.0f min coverage (includes mixed intervals)","\nوقت التفاعل المقدّر %.0f د من %.0f د تغطية، يتضمن الفترات المختلطة"),sot,covered));
  TextView ivTv = text(ivb.toString(), 12, WHITE, false, Gravity.START);
  ivTv.setPadding(0, dp(5), 0, 0);
  ivCard.addView(ivTv);

  ChargeTracker.HealthSummary chSum = ChargeTracker.summarize(renderCharges);
  SavingsCalculator.Report savRep = SavingsCalculator.calculate(
   rows, TipsEngine.appliedAt(this), chSum.medianCapacityMah > 0 ? chSum.medianCapacityMah : -1,
   -1 // Whole-device observations already include Plus Ultra.
  );
  LinearLayout savCard = card(content, CARD_ALT, 14, 12, 10);
  savCard.addView(text(Lang.pick("Battery savings calculator • ","حاسبة توفير البطارية • ") + savRep.confidenceAr, 15, MINT, true, Gravity.START));
  StringBuilder svb = new StringBuilder();
  if (!"insufficient".equals(savRep.confidence)) {
   svb.append(String.format(Locale.US, Lang.pick("Before: %.2f/hr (%d samples) → After: %.2f/hr (%d samples)","قبل: %.2f/س (%d عينة) ← بعد: %.2f/س (%d عينة)"), savRep.baselinePctHr, savRep.baselineSamples, savRep.optimizedPctHr, savRep.optimizedSamples));
   svb.append(String.format(Locale.US,Lang.pick("\n• Change in drain %+.2f percentage points/h","\n• التغير في السحب بعد التعديل %+.2f نقطة/س"),-savRep.deltaPctHr));
   if (savRep.pctSavedToday >= 0) svb.append(String.format(Locale.US, Lang.pick("\n• Est. saved today: %.1f%%","\n• توفير مقدّر اليوم: %.1f%%"), savRep.pctSavedToday));
   if (savRep.pctSavedWeek >= 0) svb.append(String.format(Locale.US, Lang.pick(" • Week: %.1f%%"," • الأسبوع: %.1f%%"), savRep.pctSavedWeek));
   if (savRep.estMahSavedDay >= 0) svb.append(String.format(Locale.US, Lang.pick("\n• Est. mAh today: %.0f mAh","\n• مقدّر بالـ mAh اليوم: %.0f mAh"), savRep.estMahSavedDay));
   if (savRep.netMahSavedDay >= 0) svb.append(String.format(Locale.US, Lang.pick(" • Net after Plus Ultra: %.0f mAh"," • الصافي بعد Plus Ultra: %.0f mAh"), savRep.netMahSavedDay));
   if (savRep.extraTotalMin != 0) svb.append(String.format(Locale.US, Lang.pick("\n• Extra time per 80%%: %+.0f min","\n• وقت إضافي لكل 80%%: %+.0f د"), savRep.extraTotalMin));
   if (savRep.extraSotMin >= 0) svb.append(String.format(Locale.US, Lang.pick(" (SOT %+.0f min)"," (SOT %+.0f د)"), savRep.extraSotMin));
   svb.append("\n");
  }
  svb.append(savRep.disclaimer);
  double selfMahUi = (bs != null && bs.pulseKSelfMah >= 0.0) ? bs.pulseKSelfMah : -1.0;
  Saver.MatchedImpactBundle impBundle = Saver.buildMatchedImpactBundle(this, rows, nowAn, selfMahUi);
  SavingsCalculator.ActionImpactReport aiImp35 = impBundle.aiImpact;
  SavingsCalculator.ActionImpactReport tipsImp35 = impBundle.tipsImpact;
  svb.append(String.format(Locale.US,
   Lang.pick("\n\nMatched AI action impact (3.5E, persisted actions=%d, kept=%d, rolledBack=%d): %s • %s",
             "\n\nأثر إجراءات الذكاء المتطابق (3.5E، محفوظ=%d، مثبّت=%d، متراجع=%d): %s • %s"),
   impBundle.aiActionCount, impBundle.aiKeptCount, impBundle.aiRolledBackCount,
   aiImp35.outcome, aiImp35.confidenceLabel));
  if (!SavingsCalculator.IMPACT_INSUFFICIENT.equals(aiImp35.outcome)) {
   svb.append(String.format(Locale.US,
    Lang.pick("\n• AI change: %+.2f %s (before %.2f / %dm, after %.2f / %dm) | %s",
              "\n• تغيّر الذكاء: %+.2f %s (قبل %.2f / %dد، بعد %.2f / %dد) | %s"),
    -aiImp35.deltaPctHr, aiImp35.unit, aiImp35.beforePctHr, aiImp35.beforeMin, aiImp35.afterPctHr, aiImp35.afterMin, aiImp35.stratumSummary));
  } else {
   svb.append("\n• ").append(aiImp35.stratumSummary);
  }
  svb.append(String.format(Locale.US,
   Lang.pick("\n• Manual tips baseline (separate): %s • %s",
             "\n• خط أساس النصائح اليدوية (منفصل): %s • %s"),
   tipsImp35.outcome, tipsImp35.confidenceLabel));
  if (!SavingsCalculator.IMPACT_INSUFFICIENT.equals(tipsImp35.outcome)) {
   svb.append(String.format(Locale.US,
    Lang.pick("\n• Tips change: %+.2f %s (before %.2f / %dm, after %.2f / %dm) | %s",
              "\n• تغيّر النصائح: %+.2f %s (قبل %.2f / %dد، بعد %.2f / %dد) | %s"),
    -tipsImp35.deltaPctHr, tipsImp35.unit, tipsImp35.beforePctHr, tipsImp35.beforeMin, tipsImp35.afterPctHr, tipsImp35.afterMin, tipsImp35.stratumSummary));
  }
  svb.append(String.format(Locale.US,
   Lang.pick("\n• Excluded (AI/tips): dup %d/%d • overlap %d/%d • boundary %d/%d • other-int %d/%d • future %d/%d • confounded %d/%d",
             "\n• المستبعد (ذكاء/نصائح): مكرر %d/%d • متداخل %d/%d • حدودي %d/%d • تدخّل آخر %d/%d • مستقبلي %d/%d • مشوّش %d/%d"),
   aiImp35.rejectedDuplicateCount, tipsImp35.rejectedDuplicateCount,
   aiImp35.rejectedOverlapCount, tipsImp35.rejectedOverlapCount,
   aiImp35.rejectedBoundaryCount, tipsImp35.rejectedBoundaryCount,
   aiImp35.rejectedOtherInterventionCount, tipsImp35.rejectedOtherInterventionCount,
   aiImp35.rejectedFutureCount, tipsImp35.rejectedFutureCount,
   aiImp35.rejectedConfoundedCount, tipsImp35.rejectedConfoundedCount));
  svb.append(Lang.pick("\n• Plus Ultra self-drain: ", "\n• استهلاك Plus Ultra نفسه: "))
     .append(selfMahUi >= 0.0 ? String.format(Locale.US, "%.1f mAh", selfMahUi) : Lang.pick("unavailable", "غير متاح"));
  svb.append("\n• ").append(aiImp35.disclaimer);
  TextView savTv = text(svb.toString(), 12, WHITE, false, Gravity.START);
  savTv.setPadding(0, dp(5), 0, 0);
  savCard.addView(savTv);

  LocalMl.LearnedSchedule ls = LocalMl.learnSchedule(rows);
  if (ls.driftDetected) {
   LinearLayout driftCard = card(content, CARD_BG, 12, 10, 10);
   driftCard.addView(text(Lang.pick("⚠ Usage pattern shift (Concept Drift)","⚠ تغيّر نمط الاستخدام (Concept Drift)"), 13, AMBER, true, Gravity.START));
   driftCard.addView(text(ls.driftNote, 12, WHITE, false, Gravity.START));
  }

  Map<String, SettingsOwnership.Entry> ownMap = store.loadOwnership();
  if (!ownMap.isEmpty()) {
   LinearLayout owCard = card(content, CARD_BG, 14, 12, 10);
   owCard.addView(text(Lang.pick("Managed settings ownership (no permanent/temp conflict)","ملكية الإعدادات المُدارة (بدون تعارض دائم/مؤقت)"), 14, TEAL, true, Gravity.START));
   StringBuilder owb = new StringBuilder();
   for (SettingsOwnership.Entry oe : ownMap.values()) {
    owb.append("• ").append(oe.key).append(": ").append(SettingsOwnership.modeLabelAr(oe.mode))
       .append(Lang.pick(" (orig "," (الأصل ")).append(oe.origValue).append(Lang.pick(" → curr "," ← الحالي ")).append(oe.currentValue).append(")\n");
   }
   owCard.addView(text(owb.toString().trim(), 11, WHITE, false, Gravity.START));
  }

  // 1.5) v2.0 Autonomous Diagnostics Dashboard + Time Saved
  StudyEngine.OvernightReport onTargetCheck = StudyEngine.analyzeOvernight(rows);
  StudyEngine.AbResult abTargetCheck = StudyEngine.analyzeAb(rows, TipsEngine.appliedAt(this));
  LocalMl.TimeSavedEstimate tsEst = LocalMl.estimateTimeSaved(abTargetCheck, rows);
  double scrOnSum = 0, scrOffSum = 0;
  int scrOnCnt = 0, scrOffCnt = 0;
  for (Model.Point pt : rows) {
   if (pt == null || !pt.isValidSample()) continue;
   if (pt.screenOn == 1) { scrOnSum += pt.rate; scrOnCnt++; }
   else if (pt.screenOn == 0) { scrOffSum += pt.rate; scrOffCnt++; }
  }
  int totalAlarms = 0;
  if (bs != null) for (Integer v : bs.uidAlarms.values()) if (v != null) totalAlarms += v;
  LinearLayout dashCard = card(content, CARD_BG, 14, 12, 10);
  dashCard.addView(text(Lang.pick("Full diagnostics dashboard (v2.0)","لوحة التشخيص الشاملة (v2.0)"), 15, MINT, true, Gravity.START));
  StringBuilder db = new StringBuilder();
  db.append(Lang.pick("• Screen on: ","• الشاشة مفتوحة: ")).append(scrOnCnt > 0 ? fmt(scrOnSum / scrOnCnt) + Lang.pick(" /hr ("," /س (") + scrOnCnt + ")" : "—");
  db.append(Lang.pick("\n• Screen off: ","\n• الشاشة مغلقة: ")).append(scrOffCnt > 0 ? fmt(scrOffSum / scrOffCnt) + Lang.pick(" /hr ("," /س (") + scrOffCnt + ")" : "—");
  if (bs != null && bs.hasData()) {
   IdleAnalyzer.IdleReport idrDash = IdleAnalyzer.analyze(bs, -1);
   String dashFresh = BatteryStatsParser.freshnessCode(lastStatsTime, nowAn, EvidenceValidator.MAX_EVIDENCE_AGE_MS, lastStatsImported);
   db.append(Lang.pick("\n• Deep Sleep (--charged, ", "\n• السكون العميق (--charged، "))
     .append(BatteryStatsParser.freshnessLabel(dashFresh, lastStatsImported))
     .append("): ").append(idrDash.overallNote);
  }
  if (lastWakes7d >= 0 || totalAlarms > 0) {
   db.append(Lang.pick("\n• Device wakeups: ","\n• إيقاظات الجهاز: "));
   if (lastWakes7d >= 0) db.append(lastWakes7d).append(Lang.pick(" (last 7 days) "," (آخر 7 أيام) "));
   if (totalAlarms > 0) db.append(Lang.pick("• BatteryStats alarms: ","• تنبيهات BatteryStats: ")).append(totalAlarms);
  }
  if (bs != null && (bs.screenMah > 0 || bs.cellStandbyMah > 0 || bs.wifiMah > 0 || bs.idleMah > 0 || bs.pulseKSelfMah >= 0)) {
   db.append(Lang.pick("\n• mAh breakdown: ","\n• توزيع mAh: "));
   if (bs.screenMah > 0) db.append(String.format(Locale.US, Lang.pick("screen %.0f ","شاشة %.0f "), bs.screenMah));
   if (bs.cellStandbyMah > 0) db.append(String.format(Locale.US, Lang.pick("network %.0f ","شبكة %.0f "), bs.cellStandbyMah));
   if (bs.wifiMah > 0) db.append(String.format(Locale.US, "Wi-Fi %.0f ", bs.wifiMah));
   if (bs.idleMah > 0) db.append(String.format(Locale.US, Lang.pick("idle %.0f ","خمول %.0f "), bs.idleMah));
   if (bs.pulseKSelfMah >= 0) db.append(String.format(Locale.US, "PulseK %.1f ", bs.pulseKSelfMah));
  }
  db.append("\n• ").append(tsEst.summary);
  TextView dashTv = text(db.toString(), 12, WHITE, false, Gravity.START);
  dashTv.setPadding(0, dp(5), 0, 0);
  dashCard.addView(dashTv);

  // 1.75) Local ML Leaderboard, Horizon Forecasts & Live Error Tracking (Phase 3B)
  LocalMl.ModelState mlSt = renderMlState != null ? renderMlState : new LocalMl.ModelState();
  LinearLayout mlCard = card(content, CARD_BG, 14, 12, 10);
  mlCard.addView(text(Lang.pick("Local AI & Horizon Forecasts","الذكاء المحلي وتوقعات المدى"), 15, TEAL, true, Gravity.START));
  StringBuilder mlb = new StringBuilder();
  if (mlSt.offlineTests > 0 || mlSt.liveCount > 0 || mlSt.reconstructedCount > 0) {
   String winLbl = LocalMl.winnerLabel(mlSt.winner) + (mlSt.usingFallback ? Lang.pick(" (fallback)"," (مرجع احتياطي)") : " ✓");
   mlb.append(Lang.pick("Active model: ","النموذج النشط: ")).append(winLbl)
      .append(String.format(Locale.US, Lang.pick(" [recalibs: %d, switches: %d]"," [معايرة: %d، تبديل: %d]"), mlSt.fullEvalCount, mlSt.winnerChangeCount));
   if (mlSt.offlineTests > 0) {
    mlb.append(String.format(Locale.US,
     Lang.pick("\n• Offline (%d): MAE %.2f | RMSE %.2f | σ %.2f","\n• بدون اتصال (%d): MAE %.2f | RMSE %.2f | σ %.2f"),
     mlSt.offlineTests, mlSt.offlineMae, mlSt.offlineRmse, mlSt.offlineSigma));
    if (mlSt.offlineCoveragePct >= 0) {
     mlb.append(String.format(Locale.US, Lang.pick(" | cov %.0f%%"," | تغطية %.0f%%"), mlSt.offlineCoveragePct));
    }
   }
   if (mlSt.liveCount > 0) {
    mlb.append(String.format(Locale.US,
     Lang.pick("\n• Live pre-issued (%d): MAE %.2f | σ %.2f | Bias %+.2f","\n• حي مسبق (%d): MAE %.2f | σ %.2f | انحياز %+.2f"),
     mlSt.liveCount, mlSt.liveMae, mlSt.liveSigma, mlSt.liveBias));
    if (mlSt.liveCoveragePct >= 0) {
     mlb.append(String.format(Locale.US, Lang.pick(" | cov %.0f%%"," | تغطية %.0f%%"), mlSt.liveCoveragePct));
    }
   }
   if (mlSt.reconstructedCount > 0) {
    mlb.append(String.format(Locale.US,
     Lang.pick("\n• Reconstructed shadow (%d, not live): MAE %.2f | σ %.2f","\n• مُعاد بناؤه (%d، غير حي): MAE %.2f | σ %.2f"),
     mlSt.reconstructedCount, mlSt.reconMae, mlSt.reconSigma));
   }
   mlb.append(String.format(Locale.US, "\n• ML %.2f | kNN %.2f | Hr %.2f | EMA %.2f | Mean %.2f | Prev %.2f",
    mlSt.mae, mlSt.knnMae, mlSt.hourlyMae, mlSt.emaMae, mlSt.recentMeanMae, mlSt.baseMae));
  } else {
   mlb.append(Lang.pick("Insufficient data — need ","بيانات غير كافية — نحتاج ")).append(Math.max(1, Model.MIN_SAMPLES + 2 - rows.size())).append(Lang.pick(" more valid samples to compare models."," عينات صالحة إضافية لمقارنة النماذج."));
  }
  Calendar fcCal = Calendar.getInstance();
  Model.Point fcQuery = new Model.Point(anNow, fcCal.get(Calendar.HOUR_OF_DAY), Model.isWeekendDay(fcCal.get(Calendar.DAY_OF_WEEK)),
   snap.saver, -1, snap.tempC, p.getFloat("last", -1f), 0, 0, -1, -1, -1, -1, -1);
  double fcExpRate = rows.size() >= 4 ? LocalMl.predictBest(rows, fcQuery, mlSt) : -1;
  ForecastEngine.HorizonForecast hf = ForecastEngine.buildHorizon(
   snap.level, fcCal.get(Calendar.HOUR_OF_DAY), fcCal.get(Calendar.MINUTE),
   p.getInt("budget_charge_hour", 22), p.getInt("budget_target_pct", 20), p.getInt("night_start_hour", 0), 15,
   fcExpRate, pSum.screenOnRate, pSum.screenOffRate, mlSt, renderCharges
  );
  mlb.append("\n\n").append(ForecastEngine.compactSummary(hf, renderForecastLog));
  String calReg = snap.screenOn == 0 ? DrainAnomalyEngine.REGIME_SCREEN_OFF
   : (snap.screenOn == 1 ? DrainAnomalyEngine.REGIME_SCREEN_ON : DrainAnomalyEngine.REGIME_UNKNOWN);
  String calNet = IntervalEngine.classifyRadioLabel(snap.networkType, snap.cellGen, false);
  ForecastEngine.CalibratedUncertainty priorCal = renderForecastLog != null
   ? renderForecastLog.calibrateFor(anNow, calReg, calNet, fcExpRate)
   : ForecastEngine.calibrateFromStrictlyPrior(anNow, calReg, calNet, fcExpRate, Collections.emptyList());
  mlb.append("\n• ").append(priorCal.note);
  if (priorCal.sufficient) {
   mlb.append(String.format(Locale.US,
    Lang.pick(" | MAE %.2f | Bias %+.2f | p80 ±%.2f/h", " | MAE %.2f | انحياز %+.2f | p80 ±%.2f/س"),
    priorCal.mae, priorCal.bias, priorCal.p80AbsError));
  }
  mlb.append(String.format(Locale.US,
   Lang.pick("\n• Sample coverage (24h): %d intervals / %d min (on %d, off %d, mixed %d)",
             "\n• تغطية العينات (24س): %d فترة / %d د (مفتوحة %d، مغلقة %d، مختلط %d)"),
   sum24.totalSamples, sum24.totalMin, sum24.screenOnMin, sum24.screenOffMin, sum24.mixedMin));
  mlb.append(Lang.pick("\n\nBest setting by time of day:","\n\nأفضل إعداد حسب فترة اليوم:"));
  for (LocalMl.SlotSummary sl : LocalMl.bestByTimeSlot(rows)) {
   mlb.append("\n• ").append(sl.label).append(": ").append(sl.recommendation);
  }
  TextView mlTv = text(mlb.toString(), 11, WHITE, false, Gravity.START);
  mlTv.setPadding(0, dp(5), 0, 0);
  mlCard.addView(mlTv);

  // 1.8) Personalized Drain Anomaly Check (Phase 3C — informational only, no actions/blame)
  if (!rows.isEmpty()) {
   Model.Point latestPt = rows.get(rows.size() - 1);
   List<Model.Point> priorPts = rows.size() > 1 ? rows.subList(0, rows.size() - 1) : Collections.emptyList();
   DrainAnomalyEngine.Result anRes = DrainAnomalyEngine.evaluate(latestPt, priorPts, anomalyTracker, false);
   int anColor = DrainAnomalyEngine.STATUS_ABNORMAL.equals(anRes.status) ? CORAL
    : (DrainAnomalyEngine.STATUS_WATCH.equals(anRes.status) ? AMBER : MINT);
   LinearLayout anCard = card(content, CARD_BG, 14, 12, 10);
   anCard.addView(text(Lang.pick("Personalized drain check (","فحص استنزاف شخصي (") + DrainAnomalyEngine.statusLabel(anRes.status) + ")", 14, anColor, true, Gravity.START));
   StringBuilder anb = new StringBuilder();
   anb.append(anRes.message);
   if (anRes.baselineMedian >= 0) {
    anb.append(String.format(Locale.US,
     Lang.pick("\n• Stratum: %s [%s, n=%d] | quant ±%.1f%%/h", "\n• الفئة: %s [%s، n=%d] | دقة ±%.1f%%/س"),
     anRes.stratumUsed, anRes.fallbackLevel, anRes.comparableCount, anRes.quantMarginPctHr));
   }
   if (anRes.cooldownSuppressed) {
    anb.append(Lang.pick("\n• Repeated alert suppressed by 6h cooldown.", "\n• تم كتم التكرار لفترة تهدئة 6 ساعات."));
   }
   anb.append("\n• ").append(anRes.uncertaintyNote);
   DrainAnomalyEngine.CorrelatedEvidenceInput evIn35 = Saver.buildDrainEvidenceInput(
    this, anNow, android.os.SystemClock.elapsedRealtime());
   DrainAnomalyEngine.RepeatedDrainFinding rep35 = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, anNow, evIn35);
   anb.append("\n\n").append(Lang.pick("Repeated idle check (3.5A): ", "فحص الخمول المتكرر (3.5A): "))
      .append(rep35.message);
   if (!rep35.versionBoundaryNote.isEmpty()) anb.append("\n• ").append(rep35.versionBoundaryNote);
   if (rep35.correlationAvailable && !rep35.correlatedSignals.isEmpty()) {
    anb.append(Lang.pick("\n• Verified signals: ", "\n• إشارات موثّقة: ")).append(String.join(", ", rep35.correlatedSignals));
    if (rep35.excludedUnsafeCount > 0) {
     anb.append(Lang.pick(" (excluded unsafe/protected: ", " (تم استبعاد غير آمن/محمي: ")).append(rep35.excludedUnsafeCount).append(")");
    }
   } else if (!rep35.correlationReason.isEmpty()) {
    anb.append(Lang.pick("\n• Correlation unavailable: ", "\n• الارتباط غير متاح: ")).append(rep35.correlationReason);
   }
   anb.append("\n• ").append(rep35.uncertaintyNote);
   TextView anTv = text(anb.toString(), 11, WHITE, false, Gravity.START);
   anTv.setPadding(0, dp(4), 0, 0);
   anCard.addView(anTv);
  }

  // 1.9) Phase 3E AI Performance & Closed-Loop Feedback Dashboard (EN/AR RTL, existing dark navy theme)
  DrainAnomalyEngine.Result dashAn = rows.isEmpty() ? null
   : DrainAnomalyEngine.evaluate(rows.get(rows.size() - 1), rows.size() > 1 ? rows.subList(0, rows.size() - 1) : Collections.emptyList(), anomalyTracker, false);
  Map<String, AdaptiveAi.ActionRecord> dashActions = store.loadAiActions();
  List<FeedbackEngine.ActionEvent> dashHistory = store.loadRecentAutopilotEvents(10);
  int dashProt = AppController.getUserAddedWhitelist(this).size() + AppPolicy.CORE_INTEGRITY.size();
  int dashOwned = AppController.loadAllOwnership(this).size();
  boolean dashStop = p.getBoolean("autopilot_stop", false);
  boolean dashShz = ShizukuBridge.hasShizukuPermission(this);
  LinearLayout fbCard = card(content, CARD_ALT, 14, 12, 10);
  fbCard.addView(text(Lang.pick("AI Performance & Feedback Dashboard", "لوحة أداء الذكاء والتغذية الراجعة"), 14, TEAL, true, Gravity.START));
  String fbSummary = FeedbackEngine.buildDashboardSummary(
   rows.size(), mlSt, cm, dashAn, dashActions, dashHistory, dashProt, dashOwned, dashStop, dashShz
  );
  ForecastEngine.OutcomeCounts fbOut = ForecastEngine.summarizeOutcomes(dashHistory);
  FeedbackEngine.DecisionCounts fbDec = FeedbackEngine.summarizeDecisions(dashHistory);
  fbSummary += String.format(Locale.US,
   Lang.pick("\n• Action outcomes (recent log): applied %d • kept %d • rolled back %d • unknown %d • undo %d (no battery-savings claim without device validation)",
             "\n• نتائج الإجراءات (السجل الأخير): مطبّق %d • مثبّت %d • متراجع %d • غير معروف %d • تراجع يدوي %d (لا يوجد ادعاء توفير بدون اختبار جهاز)"),
   fbOut.applied, fbOut.kept, fbOut.rolledBack, fbOut.unknown, fbOut.undo);
  fbSummary += String.format(Locale.US,
   Lang.pick("\n• Decision log counts: skipped %d • failed %d • non-intervention %d",
             "\n• إحصاء القرارات: متخطّى %d • فشل %d • بدون تدخّل %d"),
   fbDec.actionCounts.get("skipped"), fbDec.actionCounts.get("failed"), fbDec.actionCounts.get("nonIntervention"));
  fbSummary += Lang.pick("\n\nRecent local app decisions:\n", "\n\nأحدث قرارات التطبيقات المحلية:\n")
   + FeedbackEngine.formatRecentDecisions(dashHistory, 8);
  String leaseTxt = AppController.activeLeaseSummary(this, java.lang.System.currentTimeMillis());
  if (!leaseTxt.isEmpty()) {
   fbSummary += Lang.pick("\n\nBounded temporary leases (3.5B):\n", "\n\nالقيود المؤقتة المحددة (3.5B):\n") + leaseTxt;
  }
  TextView fbTv = text(fbSummary, 11, WHITE, false, Gravity.START);
  fbTv.setPadding(0, dp(5), 0, dp(8));
  fbCard.addView(fbTv);
  if (dashOwned > 0) {
   button(fbCard, Lang.pick("Disable & restore owned (", "تعطيل واسترجاع المملوك (") + dashOwned + ")", WHITE, CORAL, BORDER, () -> {
    final Context appCtx = getApplicationContext();
    BG_EXECUTOR.execute(() -> {
     AppControlEngine.RecoveryReport rep = AppController.disableAndRestoreOwned(appCtx);
     String note = String.format(Locale.US,
      Lang.pick("Restored: %d • Deferred (no perm): %d • Conflicts: %d • UID mismatch: %d",
                "مُسترجَع: %d • مؤجّل (بدون إذن): %d • تعارض يدوي: %d • تغيّر UID: %d"),
      rep.restored, rep.deferred, rep.manualConflicts, rep.identityMismatches);
     runOnUiIfAlive(() -> { msg(note); draw(); });
    });
   });
  }
  AdaptiveAi.ActionRecord firstActive = null;
  for (AdaptiveAi.ActionRecord ar : dashActions.values()) {
   if (ar != null && AdaptiveAi.STATUS_ACTIVE.equals(ar.status)) { firstActive = ar; break; }
  }
  if (firstActive != null) {
   final AdaptiveAi.ActionRecord undoRec = firstActive;
   button(fbCard, Lang.pick("Undo active: ", "تراجع عن النشط: ") + undoRec.pkg, WHITE, CARD_BG, BORDER, () -> {
    new AlertDialog.Builder(this)
     .setTitle(Lang.pick("Undo ", "تراجع عن ") + undoRec.pkg)
     .setMessage(Lang.pick("Restore original bucket (" + undoRec.prevBucket + ") using a fresh UID-verified check? Manual changes are never overwritten.",
                           "استرجاع الحالة الأصلية (" + undoRec.prevBucket + ") بعد تحقق مباشر من UID؟ لا تُستبدل التغييرات اليدوية."))
     .setNegativeButton(Lang.pick("Cancel", "إلغاء"), null)
     .setPositiveButton(Lang.pick("Undo", "تراجع"), (d, w) -> {
      final Context appCtx = getApplicationContext();
      BG_EXECUTOR.execute(() -> {
       AppControlEngine.OwnershipRecord ownPre = AppController.loadOwnership(appCtx, undoRec.pkg);
       boolean ok = AppController.restoreApp(appCtx, undoRec.pkg, undoRec.prevBucket, undoRec.level);
       if (!ok) {
        runOnUiIfAlive(() -> msg(Lang.pick("Undo skipped (manual change, missing ownership, or UID mismatch); check App Info",
                                           "تم تخطي التراجع (تعديل يدوي أو ملكية مفقودة أو تغيّر UID)؛ راجع معلومات التطبيق")));
        return;
       }
       AppController.setL2Authorized(appCtx, undoRec.pkg, -1, false);
       store.upsertAiAction(new AdaptiveAi.ActionRecord(
        undoRec.pkg, undoRec.level, undoRec.prevBucket, undoRec.beforeRate, undoRec.appliedAt,
        undoRec.afterRate, AdaptiveAi.STATUS_USER_BLOCKED, 0, Lang.pick("Undone from AI dashboard", "تراجع من لوحة الذكاء")
       ));
       long uNow = java.lang.System.currentTimeMillis();
       int uUid = ownPre != null ? ownPre.uid : -1;
       String ek = FeedbackEngine.buildEventKey(undoRec.pkg, uUid, undoRec.appliedAt, FeedbackEngine.ACTION_UNDO, "dash:" + (uNow / 1000L));
       store.insertAutopilotEvent(new FeedbackEngine.ActionEvent(
        ek, uNow, undoRec.pkg, uUid, FeedbackEngine.ACTION_UNDO,
        AppControlEngine.bucketForLevel(AppControlEngine.fromLegacyActionLevel(undoRec.level)),
        undoRec.prevBucket, Lang.pick("User undo from dashboard", "تراجع يدوي من اللوحة"), "high",
        Lang.pick("Restore original bucket", "استرجاع الحالة الأصلية"),
        Lang.pick("Restored and verified fresh", "تم الاسترجاع والتحقق المباشر"),
        FeedbackEngine.OUTCOME_ROLLED_BACK, FeedbackEngine.RB_DONE, "", true
       ));
       runOnUiIfAlive(() -> { msg(Lang.pick("Restored cleanly ✓", "تم الاسترجاع بنجاح ✓")); draw(); });
      });
     }).show();
   });
  }
  button(fbCard, Lang.pick("Reset AI learning & history", "إعادة ضبط تعلّم الذكاء والسجل"), WHITE, CARD_BG, BORDER, () -> {
   new AlertDialog.Builder(this)
    .setTitle(Lang.pick("Reset AI learning?", "إعادة ضبط تعلّم الذكاء؟"))
    .setMessage(Lang.pick(
     "Clears the learned forecast model, forecast error tracking, anomaly cooldowns, and closed-loop action log.\n\nPreserves all battery samples, charging sessions, user whitelist/policies, and active owned app records.",
     "يمسح نموذج التوقع المتعلّم، وسجل أخطاء التوقعات، وتهدئة الشذوذ، وسجل الحلقة المغلقة.\n\nيحتفظ بجميع عينات البطارية، وجلسات الشحن، وسياسات/استثناءات المستخدم، وسجلات ملكية التطبيقات النشطة."
    ))
    .setNegativeButton(Lang.pick("Cancel", "إلغاء"), null)
    .setPositiveButton(Lang.pick("Reset learning", "إعادة الضبط"), (d, w) -> {
     p.edit().remove("local_ml_state").remove("forecast_for_start").remove("forecast_pred_rate")
      .remove("forecast_pred_sigma").remove("evaluated_forecast").apply();
     synchronized (Main.class) { cachedMlState = null; cachedMlRev = -1L; }
     anomalyTracker.clear();
     Saver.resetEvidence();
     final Context appCtx = getApplicationContext();
     BG_EXECUTOR.execute(() -> {
      store.clearAutopilotEvents();
      long rNow = java.lang.System.currentTimeMillis();
      store.insertAutopilotEvent(new FeedbackEngine.ActionEvent(
       FeedbackEngine.buildEventKey("system", 0, rNow, FeedbackEngine.ACTION_RESET_LEARNING, ""),
       rNow, "", 0, FeedbackEngine.ACTION_RESET_LEARNING, "learned", "reset",
       Lang.pick("User reset AI learning", "إعادة ضبط تعلّم الذكاء بواسطة المستخدم"), "high",
       Lang.pick("Fresh baseline on next scan", "خط أساس جديد في الفحص القادم"),
       Lang.pick("Learning state cleared; raw data preserved", "تم مسح حالة التعلّم مع حفظ البيانات الخام"),
       FeedbackEngine.OUTCOME_UNKNOWN, FeedbackEngine.RB_NONE, "user_reset", false
      ));
      runOnUiIfAlive(() -> { msg(Lang.pick("AI learning reset ✓", "تمت إعادة ضبط تعلّم الذكاء ✓")); draw(); });
     });
    }).show();
  });

  String lastSleepRep = SleepSnapshot.lastMorningReport(this);
  if (lastSleepRep != null && !lastSleepRep.isEmpty()) {
   LinearLayout ssCard = card(content, CARD_ALT, 14, 12, 10);
   ssCard.addView(text(Lang.pick("Morning sleep report (SleepSnapshot)","تقرير النوم الصباحي (SleepSnapshot)"), 14, MINT, true, Gravity.START));
   ssCard.addView(text(lastSleepRep, 12, WHITE, false, Gravity.START));
  }

  // 2) Daily Report & 5 Engineering Targets Card
  boolean keep120 = PowerMode.of(Saver.activeMode(this)).keep120Hz;
  boolean sleepGoal = onTargetCheck.count > 0 && onTargetCheck.avgRate <= 0.5;
  boolean selfGoal = bs != null && bs.pulseKSelfMah >= 0 && bs.pulseKSelfMah <= 50.0;
  boolean gainGoal = abTargetCheck.ready && abTargetCheck.pctChange <= -10.0;
  LinearLayout drCard = card(content, CARD_BG, 14, 12, 10);
  drCard.addView(text(Lang.pick("Daily report & test goals (v","التقرير اليومي وأهداف الاختبار (v") + AppVersion.name(this) + ")", 15, MINT, true, Gravity.START));
  String drText =
   (sleepGoal ? "✓" : "○") + Lang.pick(" Sleep drain < 0.5%/hr  ("," استنزاف النوم < 0.5%/س  (") + (onTargetCheck.avgRate >= 0 ? fmt(onTargetCheck.avgRate) + Lang.pick("/hr","/س") : Lang.pick("Waiting for sleep","بانتظار نوم")) + ")\n"
   + (selfGoal ? "✓" : "○") + Lang.pick(" Plus Ultra drain < 1%/day  ("," استهلاك Plus Ultra < 1%/يوم  (") + (bs != null && bs.pulseKSelfMah >= 0 ? fmt(bs.pulseKSelfMah) + " mAh" : Lang.pick("Scan BatteryStats","افحص BatteryStats")) + ")\n"
   + (keep120 ? "✓" : "○") + Lang.pick(" Keep 120Hz in smart modes\n"," الحفاظ على 120Hz في الأوضاع الذكية\n")
   + Lang.pick("✓ Protect important notifications (Smart Whitelist active)\n","✓ حماية الإشعارات المهمة (Smart Whitelist نشطة)\n")
   + (gainGoal ? "✓" : "○") + Lang.pick(" 10–20% endurance gain  ("," تحسّن الاستخدام 10–20%  (") + (abTargetCheck.ready ? String.format(Locale.US, "%+.0f%%", abTargetCheck.pctChange) : Lang.pick("Measuring","قيد القياس")) + ")\n"
   + Lang.pick("Note: these are engineering test targets, not guaranteed results.","ملاحظة: هذه أهداف اختبار هندسية وليست نتائج مضمونة.");
  TextView drView = text(drText, 12, WHITE, false, Gravity.START);
  drView.setPadding(0, dp(5), 0, 0);
  drCard.addView(drView);

  // 3) Network & Signal Analyzer card
  StudyEngine.Report study = StudyEngine.analyze(rows, Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
   snap.tempC, snap.thermalStatus, p.getBoolean("has_flagged_apps", false));
  LinearLayout netCard = card(content, CARD_BG, 14, 12, 10);
  netCard.addView(text(Lang.pick("Network & weak-signal analyzer","محلل الشبكة وضعف الإشارة"), 14, TEAL, true, Gravity.START));
  StringBuilder nsb = new StringBuilder();
  nsb.append(Lang.pick("Current network: ","الشبكة الآن: ")).append(snap.networkLabel());
  if (snap.networkType == 2) {
   String genObs = ("4G".equals(snap.cellGen) || "5G".equals(snap.cellGen) || "3G".equals(snap.cellGen) || "2G".equals(snap.cellGen))
    ? snap.cellGen : Lang.pick("unobserved (mixed/unknown)", "غير مرصود (مختلط/غير معروف)");
   nsb.append(Lang.pick("\n• Radio generation: ", "\n• جيل الشبكة الخلوية: ")).append(genObs);
  }
  if (study.wifiCount > 0 || study.cellCount > 0) {
   nsb.append(Lang.pick("\n• Wi-Fi avg: ","\n• متوسط Wi-Fi: ")).append(study.wifiCount > 0 ? fmt(study.wifiAvg) + Lang.pick(" /hr ("," /س (") + study.wifiCount + ")" : "—")
    .append(Lang.pick("\n• Mobile data avg: ","\n• متوسط البيانات: ")).append(study.cellCount > 0 ? fmt(study.cellAvg) + Lang.pick(" /hr ("," /س (") + study.cellCount + ")" : "—");
  }
  if (bs != null && bs.weakSignalPct >= 0) {
   nsb.append(String.format(Locale.US, Lang.pick("\n• Weak/no signal time: %.1f%%","\n• نسبة الإشارة الضعيفة/المفقودة: %.1f%%"), bs.weakSignalPct));
   if (bs.weakSignalPct >= 15.0) nsb.append(Lang.pick(" ⚠ Weak signal sharply raises modem drain — if using 5G, consider 4G/LTE."," ⚠ ضعف الشبكة يرفع سحب المودم بشدة — إن كنت على 5G فكّر في 4G/LTE."));
  }
  if (snap.networkType == 2 && snap.cellSignalLevel >= 0 && snap.cellSignalLevel <= 1) {
   String tipGen = "5G".equals(snap.cellGen)
    ? Lang.pick("\n⚠ 5G signal is currently weak — switching to 4G/LTE or Wi-Fi reduces modem drain.", "\n⚠ إشارة 5G ضعيفة حاليًا — التبديل إلى 4G/LTE أو Wi-Fi يقلل سحب المودم.")
    : Lang.pick("\n⚠ Cellular signal is currently weak — Wi-Fi or 4G/LTE (if on 5G) reduces modem drain.", "\n⚠ الإشارة الخلوية ضعيفة حاليًا — Wi-Fi أو 4G/LTE (إن كنت على 5G) يقلل سحب المودم.");
   nsb.append(tipGen);
  }
  TextView nView = text(nsb.toString(), 12, WHITE, false, Gravity.START);
  nView.setPadding(0, dp(5), 0, 0);
  netCard.addView(nView);
  LinearLayout brk = card(content, CARD_BG, 14, 12, 10);
  brk.addView(text(Lang.pick("Your usage study summary","ملخص دراسة استهلاكك"), 15, MINT, true, Gravity.START));
  StringBuilder sb = new StringBuilder();
  sb.append(study.headline);
  if (study.screenOnCount > 0 || study.standbyCount > 0) {
   sb.append(Lang.pick("\n• Screen on: ","\n• الشاشة: "))
    .append(study.screenOnCount > 0 ? fmt(study.screenOnAvg) + Lang.pick(" /hr ("," /س (") + study.screenOnCount + ")" : "—")
    .append(Lang.pick(" |  Idle: ","  |  السكون: "))
    .append(study.standbyCount > 0 ? fmt(study.standbyAvg) + Lang.pick(" /hr ("," /س (") + study.standbyCount + ")" : "—");
  }
  if (study.wifiCount > 0 || study.cellCount > 0) {
   sb.append("\n• Wi-Fi: ")
    .append(study.wifiCount > 0 ? fmt(study.wifiAvg) + Lang.pick(" /hr ("," /س (") + study.wifiCount + ")" : "—")
    .append(Lang.pick(" |  Mobile data: ","  |  البيانات: "))
    .append(study.cellCount > 0 ? fmt(study.cellAvg) + Lang.pick(" /hr ("," /س (") + study.cellCount + ")" : "—");
  }
  if (study.warmCount > 0 || study.coolCount > 0) {
   sb.append(Lang.pick("\n• Warm ≥36°: ","\n• حرارة ≥36°: "))
    .append(study.warmCount > 0 ? fmt(study.warmAvg) + Lang.pick(" /hr ("," /س (") + study.warmCount + ")" : "—")
    .append(Lang.pick(" |  Cool: ","  |  بارد: "))
    .append(study.coolCount > 0 ? fmt(study.coolAvg) + Lang.pick(" /hr ("," /س (") + study.coolCount + ")" : "—");
  }
  if (study.saverOnCount > 0 || study.saverOffCount > 0) {
   sb.append(Lang.pick("\n• Saver on: ","\n• التوفير مفعّل: "))
    .append(study.saverOnCount > 0 ? fmt(study.saverOnAvg) + Lang.pick(" /hr ("," /س (") + study.saverOnCount + ")" : "—")
    .append(Lang.pick(" |  Normal: ","  |  عادي: "))
    .append(study.saverOffCount > 0 ? fmt(study.saverOffAvg) + Lang.pick(" /hr ("," /س (") + study.saverOffCount + ")" : "—");
  }
  if (study.peakHour >= 0) {
   sb.append(String.format(Locale.US, Lang.pick("\n• Peak drain hour: %02d:00 (%.1f pp/h)","\n• أعلى ساعة استهلاك: %02d:00 (%.1f نقطة/س)"), study.peakHour, study.peakHourAvg));
  }
  TextView brkTxt = text(sb.toString(), 12, WHITE, false, Gravity.START);
  brkTxt.setPadding(0, dp(6), 0, dp(8));
  brk.addView(brkTxt);
  button(brk, Lang.pick("Apply tips recommended by your study","تطبيق النصائح الموصى بها لدراستك"), BG_DARK, MINT, 0, () -> {
   activeTab = 1; ((ScrollView) content.getParent()).scrollTo(0, 0); draw();
  });

  // A/B Before vs After proof card
  long appliedAt = TipsEngine.appliedAt(this);
  StudyEngine.AbResult ab = StudyEngine.analyzeAb(rows, appliedAt);
  LinearLayout abCard = card(content, CARD_BG, 14, 12, 10);
  abCard.addView(text(Lang.pick("Before/after proof (A/B Proof)","إثبات الفرق قبل وبعد (A/B Proof)"), 14, ab.ready && ab.pctChange <= -10 ? MINT : WHITE, true, Gravity.START));
  StringBuilder abTxt = new StringBuilder(ab.verdict);
  if (ab.beforeCount > 0 && ab.beforeAvg >= 0) abTxt.append(Lang.pick("\nBefore: ","\nقبل: ")).append(fmt(ab.beforeAvg)).append(Lang.pick(" /hr ("," /س (")).append(ab.beforeCount).append(Lang.pick(" samples)"," عينة)"));
  if (ab.afterCount > 0 && ab.afterAvg >= 0) abTxt.append(Lang.pick(" •  After: ","  •  بعد: ")).append(fmt(ab.afterAvg)).append(Lang.pick(" /hr ("," /س (")).append(ab.afterCount).append(Lang.pick(" samples)"," عينة)"));
  TextView abView = text(abTxt.toString(), 12, ab.ready && ab.pctChange <= -10 ? MINT : MUTED, false, Gravity.START);
  abView.setPadding(0, dp(5), 0, appliedAt > 0 ? 0 : dp(6));
  abCard.addView(abView);
  if (appliedAt == 0 && !rows.isEmpty()) {
   button(abCard, Lang.pick("Start a new comparison baseline now","بدء نقطة مقارنة جديدة الآن"), WHITE, CARD_ALT, BORDER, () -> {
    TipsEngine.markAppliedNow(this);
    msg(Lang.pick("Baseline recorded — comparison appears after 3 new samples","تم تسجيل نقطة البداية — ستظهر المقارنة بعد 3 عينات جديدة"));
    draw();
   });
  }

  // Overnight Drain Report card
  StudyEngine.OvernightReport onRep = StudyEngine.analyzeOvernight(rows);
  int onColor = "excellent".equals(onRep.status) ? MINT : ("high".equals(onRep.status) ? CORAL : ("normal".equals(onRep.status) ? TEAL : MUTED));
  LinearLayout onCard = card(content, CARD_BG, 14, 12, 10);
  onCard.addView(text(Lang.pick("Overnight & idle drain report","تقرير استنزاف الليل والسكون"), 14, onColor, true, Gravity.START));
  StringBuilder onTxt = new StringBuilder(onRep.message);
  if (onRep.count > 0) {
   onTxt.append(String.format(Locale.US, Lang.pick("\nIntervals: %d  •  Total %.1f hr  •  Worst interval %.1f /hr","\nالفترات: %d  •  إجمالي %.1f ساعة  •  أسوأ فترة %.1f /س"), onRep.count, onRep.totalHours, onRep.worstRate));
  }
  TextView onView = text(onTxt.toString(), 12, WHITE, false, Gravity.START);
  onView.setPadding(0, dp(5), 0, 0);
  onCard.addView(onView);

  // Battery Health & Charging Sessions card
  List<ChargeTracker.Session> charges = renderCharges;
  ChargeTracker.HealthSummary hs = ChargeTracker.summarize(charges);
  LinearLayout chCard = card(content, CARD_BG, 14, 12, 10);
  chCard.addView(text(Lang.pick("Battery health & charge history","صحة البطارية وسجل الشحن"), 14, MINT, true, Gravity.START));
  StringBuilder chTxt = new StringBuilder();
  if (snap.cycleCount >= 0) chTxt.append(Lang.pick("Charge cycles (system): ","دورات الشحن (النظام): ")).append(snap.cycleCount).append(Lang.pick(" cycles\n"," دورة\n"));
  else chTxt.append(Lang.pick("Charge cycles (system): not exposed by this build\n","دورات الشحن (النظام): غير معروض من هذا الإصدار\n"));
  if (hs.medianCapacityMah > 0) {
   chTxt.append(String.format(Locale.US, Lang.pick("Est. real capacity: %.0f mAh (from %d sessions)\n","السعة الفعلية المقدّرة: %.0f mAh (من %d جلسات)\n"), hs.medianCapacityMah, hs.validSessions));
  } else {
   chTxt.append(Lang.pick("Est. real capacity: needs at least one +20% charge session\n","السعة الفعلية المقدّرة: تحتاج جلسة شحن +20% على الأقل\n"));
  }
  if (!charges.isEmpty()) {
   chTxt.append(Lang.pick("Recorded charge sessions: ","جلسات الشحن المسجّلة: ")).append(charges.size());
   if (Double.isFinite(hs.avgPeakTemp)) chTxt.append(String.format(Locale.US, Lang.pick(" •  Avg peak temp %.1f°C","  •  متوسط أعلى حرارة %.1f°C"), hs.avgPeakTemp));
   if (hs.hotSessions > 0) chTxt.append(Lang.pick("\n⚠ Hot sessions (≥39°C): ","\n⚠ جلسات ساخنة (≥39°C): ")).append(hs.hotSessions).append(Lang.pick(" — heat during fast charging shortens battery lifespan."," — الحرارة أثناء الشحن السريع تقلل عمر البطارية."));
   SimpleDateFormat cf = new SimpleDateFormat("MM/dd HH:mm", Locale.US);
   int show = Math.min(3, charges.size());
   chTxt.append(Lang.pick("\n\nLatest sessions:","\n\nأحدث الجلسات:"));
   for (int i = 0; i < show; i++) {
    ChargeTracker.Session cs = charges.get(i);
    chTxt.append("\n• ").append(cf.format(new Date(cs.endTs)))
     .append("  ").append(cs.startLevel).append("%→").append(cs.endLevel).append("%")
     .append(" (").append(cs.durationMin()).append(Lang.pick(" min)"," د)"));
    if (Double.isFinite(cs.peakTemp)) chTxt.append(" • ").append(fmt(cs.peakTemp)).append("°C");
    if (cs.estCapacityMah > 0) chTxt.append(String.format(Locale.US, " • ~%.0f mAh", cs.estCapacityMah));
   }
  } else {
   chTxt.append(Lang.pick("No completed charge sessions yet — they appear automatically after unplugging.","لم تُسجّل جلسات شحن مكتملة بعد — ستظهر تلقائيًا بعد فصل الشاحن."));
  }
  TextView chView = text(chTxt.toString(), 12, WHITE, false, Gravity.START);
  chView.setPadding(0, dp(5), 0, 0);
  chCard.addView(chView);

  apps(rows);
  button(content,Lang.pick("Samsung background restriction guide ↗","دليل سامسونج لتقييد الخلفية ↗"),MINT,CARD_BG,BORDER,()->launch(new Intent(Intent.ACTION_VIEW,Uri.parse("https://www.samsung.com/us/support/answer/ANS10003442/"))));
  double[] score=Model.evaluate(rows);
  if(score[2]>0)card(content,CARD_BG,12,12,10).addView(text(Lang.pick("Sequential test • ","اختبار متتابع • ")+(int)score[2]+Lang.pick(" intervals\nModel error "," فترات\nخطأ النموذج ")+fmt(score[0])+Lang.pick(" • Last reading "," • آخر قراءة ")+fmt(score[1])+Lang.pick(" %/hr\n"," نقطة/س\n")+(Model.useKnn(score)?Lang.pick("Model selection","اختيار النموذج"):Lang.pick("Uses last reading until the model wins 10 or more tests","اختيار آخر قراءة حتى يتفوق النموذج في 10 اختبارات أو أكثر")),14,WHITE,false,Gravity.START));
  if(!rows.isEmpty()){
   content.addView(text(Lang.pick("Last 48 intervals • Yellow indicates Saver active","آخر 48 فترة • الأصفر وقت التوفير"),13,MUTED,false,Gravity.START));
   content.addView(new Chart(this,rows),new LinearLayout.LayoutParams(-1,dp(125)));
  }
  // Stats grid
  LinearLayout r1 = new LinearLayout(this);
  r1.setOrientation(LinearLayout.HORIZONTAL);
  addTelemetryCell(r1, Lang.pick("Total samples","إجمالي العينات"), String.valueOf(rows.size()), MINT, true);
  addTelemetryCell(r1, Lang.pick("Last 24 avg","متوسط آخر 24 عينة"), avg24 >= 0 ? fmt(avg24) + Lang.pick(" /hr"," /س") : "—", TEAL, false);
  LinearLayout.LayoutParams r1lp = new LinearLayout.LayoutParams(-1, -2);
  r1lp.bottomMargin = dp(8);
  content.addView(r1, r1lp);

  LinearLayout r2 = new LinearLayout(this);
  r2.setOrientation(LinearLayout.HORIZONTAL);
  addTelemetryCell(r2, Lang.pick("Forecast error (Backtest)","خطأ التوقع (Backtest)"), btMae >= 0 ? "±" + fmt(btMae) : "—", AMBER, true);
  addTelemetryCell(r2, Lang.pick("Live forecast error","خطأ التوقع الفعلي"), recMae >= 0 ? "±" + fmt(recMae) : (avgAll >= 0 ? Lang.pick("Avg ","متوسط ") + fmt(avgAll) : "—"), WHITE, false);
  LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(-1, -2);
  r2lp.bottomMargin = dp(10);
  content.addView(r2, r2lp);

  // Recent drain bar chart
  LinearLayout barCard = card(content, CARD_BG, 14, 12, 10);
  barCard.addView(text(Lang.pick("Last 24 intervals (percentage points/hr)","آخر 24 فترة قياس (نقطة مئوية/ساعة)"), 13, WHITE, true, Gravity.START));
  barCard.addView(text(Lang.pick("Bars = actual  •  White dot = forecast  •  Tap any bar for details","الأعمدة = الفعلي  •  النقطة البيضاء = التوقع  •  المس أي عمود للتفاصيل"), 11, MUTED, false, Gravity.START));

  selectedSampleLabel = text("—", 12, MINT, false, Gravity.START);
  selectedSampleLabel.setPadding(0, dp(4), 0, dp(4));

  Charts.DrainBarChart barChart = new Charts.DrainBarChart(this);
  barChart.setData(rows, this::updateSelectedSample);
  LinearLayout.LayoutParams bclp = new LinearLayout.LayoutParams(-1, -2);
  bclp.topMargin = dp(6);
  barCard.addView(barChart, bclp);
  barCard.addView(selectedSampleLabel);
  if (!rows.isEmpty()) updateSelectedSample(rows.get(rows.size() - 1));

  // 24-hour profile chart
  LinearLayout profCard = card(content, CARD_BG, 14, 12, 10);
  profCard.addView(text(Lang.pick("Drain curve by hour of day","منحنى الاستهلاك حسب ساعة اليوم"), 13, WHITE, true, Gravity.START));
  profCard.addView(text(Lang.pick("Light green bar marks the current hour","العمود الأخضر الفاتح يمثّل الساعة الحالية"), 11, MUTED, false, Gravity.START));
  Charts.HourlyProfileChart profChart = new Charts.HourlyProfileChart(this);
  profChart.setData(Model.hourlyProfile(rows), Calendar.getInstance().get(Calendar.HOUR_OF_DAY));
  LinearLayout.LayoutParams pclp = new LinearLayout.LayoutParams(-1, -2);
  pclp.topMargin = dp(6);
  profCard.addView(profChart, pclp);

  // Recent history rows
  LinearLayout histCard = card(content, CARD_BG, 14, 12, 10);
  histCard.addView(text(Lang.pick("Latest recorded samples","أحدث العينات المسجّلة"), 13, WHITE, true, Gravity.START));
  if (rows.isEmpty()) {
   histCard.addView(text(Lang.pick("No samples yet.","لا توجد عينات بعد."), 13, MUTED, false, Gravity.START));
  } else {
   SimpleDateFormat sdf = new SimpleDateFormat("MM/dd HH:mm", Locale.US);
   int stop = Math.max(0, rows.size() - 10);
   for (int i = rows.size() - 1; i >= stop; i--) {
    Model.Point pt = rows.get(i);
    String when = pt.timestamp > 0 ? sdf.format(new Date(pt.timestamp)) : String.format(Locale.US, Lang.pick("Hr %02d (v0.1)","س %02d (v0.1)"), pt.hour);
    String meta = (pt.saver == 1 ? Lang.pick("Saver","توفير") : Lang.pick("Normal","عادي"))
     + (Double.isFinite(pt.tempC) ? (" • " + fmt(pt.tempC) + "°") : "")
     + (pt.estimated >= 0 ? (Lang.pick(" • est. "," • توقع ") + fmt(pt.estimated)) : "");
    LinearLayout line = new LinearLayout(this);
    line.setOrientation(LinearLayout.HORIZONTAL);
    line.setPadding(0, dp(6), 0, dp(6));
    TextView left = text(when + "  " + meta, 12, MUTED, false, Gravity.START);
    left.setTextDirection(View.TEXT_DIRECTION_LTR);
    TextView right = text(fmt(pt.rate) + Lang.pick(" /hr"," /س"), 13, Charts.rateColor(pt.rate), true, Gravity.END);
    right.setTextDirection(View.TEXT_DIRECTION_LTR);
    line.addView(left, new LinearLayout.LayoutParams(0, -2, 1f));
    line.addView(right, new LinearLayout.LayoutParams(-2, -2));
    histCard.addView(line);
   }
  }
 }

 private void updateSelectedSample(Model.Point pt) {
  if (selectedSampleLabel == null || pt == null) return;
  SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
  String when = pt.timestamp > 0 ? sdf.format(new Date(pt.timestamp)) : String.format(Locale.US, Lang.pick("Hour %02d (legacy)","ساعة %02d (قديمة)"), pt.hour);
  StringBuilder sb = new StringBuilder();
  sb.append(when).append(Lang.pick(" •  Actual: ","  •  الفعلي: ")).append(fmt(pt.rate)).append(Lang.pick(" /hr"," /س"));
  if (pt.estimated >= 0) sb.append(Lang.pick(" •  Expected: ","  •  المتوقع: ")).append(fmt(pt.estimated)).append(Lang.pick(" /hr"," /س"));
  if (pt.levelStart >= 0 && pt.levelEnd >= 0) sb.append("  (").append(pt.levelStart).append("%←").append(pt.levelEnd).append("%)");
  if (Double.isFinite(pt.tempC)) sb.append("  •  ").append(fmt(pt.tempC)).append("°C");
  selectedSampleLabel.setText(sb.toString());
 }

 private void drawData(List<Model.Point> rows) {
  LinearLayout info = card(content, CARD_BG, 16, 14, 10);
  info.addView(text(Lang.pick("Local database (SQLite)","قاعدة البيانات المحلية (SQLite)"), 14, WHITE, true, Gravity.START));
  String dateRange = Lang.pick("No data yet","لا توجد بيانات بعد");
  if (!rows.isEmpty()) {
   SimpleDateFormat sdf = new SimpleDateFormat("yyyy/MM/dd", Locale.US);
   long firstTs = 0, lastTs = 0;
   for (Model.Point pt : rows) {
    if (pt.timestamp > 0) {
     if (firstTs == 0) firstTs = pt.timestamp;
     lastTs = pt.timestamp;
    }
   }
   dateRange = firstTs > 0
    ? (Lang.pick("From ","من ") + sdf.format(new Date(firstTs)) + Lang.pick(" to "," إلى ") + sdf.format(new Date(lastTs)))
    : Lang.pick("Contains samples imported from v0.1","تحتوي على عينات مستوردة من v0.1");
  }
  TextView meta = text(
   Lang.pick("Saved samples: ","العينات المحفوظة: ") + rows.size() + " / " + Store.MAX_ROWS + "\n"
   + dateRange + "\n"
   + Lang.pick("Analysis is local. Temporary control uses a local VPN and never uploads history.","التحليل محلي. التحكم المؤقت يستخدم VPN محليًا ولا يرفع السجل."),
   13, MUTED, false, Gravity.START
  );
  LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, -2);
  mlp.topMargin = dp(6);
  info.addView(meta, mlp);

  // Free ChatGPT Manual Integration Card
  LinearLayout gptCard = card(content, CARD_ALT, 14, 12, 10);
  gptCard.addView(text(Lang.pick("Free ChatGPT integration (no paid API)","تكامل ChatGPT المجاني (بدون API مدفوع)"), 15, MINT, true, Gravity.START));
  String lastGpt = store.lastGptSummary();
  boolean privNames = p.getBoolean("gpt_include_apps", false);
  TextView gptDesc = text(
   Lang.pick("Copy or share your detailed report to ChatGPT, then paste the suggested JSON to preview and apply safely.","انسخ أو شارك تقريرك الدقيق لـ ChatGPT، ثم الصق JSON المقترح للمعاينة والتطبيق الآمن.")
   + (lastGpt != null ? (Lang.pick("\nLast recommendation: ","\nآخر توصية: ") + lastGpt) : ""),
   12, WHITE, false, Gravity.START
  );
  gptDesc.setPadding(0, dp(4), 0, dp(8));
  gptCard.addView(gptDesc);
  addToggleRow(gptCard, Lang.pick("Include app names in reports","تضمين أسماء التطبيقات في التقارير"),
   Lang.pick("Turn off for higher privacy when sharing reports.","أغلق هذا الخيار لو أردت خصوصية أعلى عند مشاركة التقرير."), privNames, true, () -> {
    p.edit().putBoolean("gpt_include_apps", !privNames).apply();
    draw();
   });
  button(gptCard, Lang.pick("Copy 24-hr report for ChatGPT","نسخ تقرير 24 ساعة لـ ChatGPT"), BG_DARK, MINT, 0, () -> {
   IntervalEngine.Summary s24 = IntervalEngine.summarize(rows, java.lang.System.currentTimeMillis() - 86400000L);
   String txt = ChatGptBridge.buildPromptReport(AppVersion.label(this), Lang.pick("Last 24 hr","آخر 24 ساعة"), s24, Saver.activeMode(this), lastStats, privNames);
   getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("PulseK Prompt", txt));
   msg(Lang.pick("24-hr report copied for ChatGPT","تم نسخ تقرير 24 ساعة لـ ChatGPT"));
  });
  addReports(gptCard,rows,privNames);
  button(gptCard, Lang.pick("Paste & preview JSON from ChatGPT","لصق ومعاينة JSON من ChatGPT"), WHITE, CARD_BG, BORDER, () -> showChatGptPasteDialog(rows));
  int prevGptMode = store.lastGptPrevMode();
  if (prevGptMode >= 0) {
   button(gptCard, Lang.pick("Roll back last ChatGPT mode","التراجع عن آخر وضع من ChatGPT"), AMBER, CARD_BG, BORDER, () -> {
    Saver.setMode(this, prevGptMode);
    store.logGptAction(java.lang.System.currentTimeMillis(), "rollback mode->" + prevGptMode, prevGptMode, -1, "rolled_back");
    msg(Lang.pick("Restored previous mode: ","تم استرجاع الوضع السابق: ") + PowerMode.of(prevGptMode).label);
    draw();
   });
  }

  button(content, Lang.pick("Export full backup (Backup v4 JSON)","تصدير نسخة احتياطية كاملة (Backup v4 JSON)"), BG_DARK, MINT, 0, () -> requestExport(REQ_EXPORT_FULL_BACKUP, "application/json", "pulsek-v4-backup.json"));
  button(content, Lang.pick("Import full backup with preview (v1/v2/v3 JSON)","استيراد نسخة كاملة مع معاينة (v1/v2/v3 JSON)"), MINT, CARD_BG, BORDER, this::requestFullBackupImport);
  button(content, Lang.pick("Export samples only (CSV)","تصدير العينات فقط (CSV)"), WHITE, CARD_ALT, BORDER, () -> requestExport(REQ_EXPORT_CSV, "text/csv", "pulsek-samples.csv"));
  button(content, Lang.pick("Export samples only (JSON)","تصدير العينات فقط (JSON)"), WHITE, CARD_ALT, BORDER, () -> requestExport(REQ_EXPORT_JSON, "application/json", "pulsek-samples.json"));
  button(content, Lang.pick("Import samples (CSV / JSON / v0.1)","استيراد عينات (CSV / JSON / v0.1)"), WHITE, CARD_ALT, BORDER, this::requestImport);
  button(content, Lang.pick("Import dumpsys batterystats report (.txt)","استيراد تقرير dumpsys batterystats (.txt)"), TEAL, CARD_BG, BORDER, this::requestBatteryStatsImport);

  button(content, Lang.pick("Erase all learning data","مسح جميع بيانات التعلّم"), CORAL, CARD_BG, 0x55ff7a70, () ->
   new AlertDialog.Builder(this)
    .setTitle(Lang.pick("Erase data","مسح البيانات"))
    .setMessage(Lang.pick("Delete the entire measurement history (","هل تريد حذف سجل القياسات بالكامل (") + rows.size() + Lang.pick(" samples)? You can export a backup first."," عينة)؟ يمكنك تصديره أولًا كنسخة احتياطية."))
    .setPositiveButton(Lang.pick("Erase","مسح"), (d, i) -> {
     store.clear();
     p.edit().remove("level").remove("last").remove("predict").remove("counter").remove("minutes").apply();
     draw();
    })
    .setNegativeButton(Lang.pick("Cancel","إلغاء"), null)
    .show()
  );

  LinearLayout about = card(content, CARD_BG, 16, 14, 8);
  about.addView(text(Lang.pick("How it works: ","كيف يعمل ") + AppVersion.label(this) + " — AI Battery Autopilot", 14, MINT, true, Gravity.START));
  TextView desc = text(
   Lang.pick("• Built-in diagnostics: permission self-test + DiagLog for every command (ok/fail/rc) + direct Shizuku with DUMP and .txt fallbacks.\n","• تشخيص مدمج: اختبار ذاتي للصلاحيات + سجل DiagLog لجميع الأوامر (نجاح/فشل/rc) + ربط Shizuku مباشر مع بديل DUMP و.txt.\n")
   + Lang.pick("• Local ML competes with kNN and baseline, detects sudden drain, picks the best setting per period, and estimates time saved with explicit accuracy.\n","• نموذج Local ML محلي يتنافس مع kNN والمرجع، يكتشف الاستنزاف المفاجئ، يرشّح الإعداد الأنسب لكل فترة، ويقدّر الوقت الموفّر مع درجة دقة صريحة.\n")
   + Lang.pick("• Experiment lab tests one tweak at a time under similar conditions and keeps it only if drain drops ≥5%, otherwise restores original.\n","• مختبر التجارب التلقائية يختبر تعديلًا واحدًا في كل مرة تحت ظروف مشابهة ويثبّته فقط لو قلّل السحب ≥5% وإلا يسترجع الأصل.\n")
   + Lang.pick("• Smart Hibernation + Adaptive AI using per-app delta (mAh/hr & wakelock/hr) + your chosen Smart Whitelist.\n","• Smart Hibernation + Adaptive AI بقياس دلتا لكل تطبيق (mAh/س وwakelock/س) + Smart Whitelist حسب اختيارك.\n")
   + Lang.pick("• 10 modes (Dynamic, Smart AI, Predictive, Commute, Pocket, Night, Work, Gaming, Performance, Extreme) with auto-scheduling, 120Hz preservation, and home-screen widget.\n","• 10 أوضاع (Dynamic, Smart AI, Predictive, Commute, Pocket, Night, Work, Gaming, Performance, Extreme) مع جدولة تلقائية وحفاظ على 120Hz + Widget للشاشة الرئيسية.\n")
   + Lang.pick("• No Root, Knox stays intact, and no cloud uploads.","• بدون Root، بدون التأثير على Knox، وبدون رفع بيانات للسحابة."),
   12, MUTED, false, Gravity.START
  );
  LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, -2);
  dlp.topMargin = dp(6);
  about.addView(desc, dlp);
 }
}
