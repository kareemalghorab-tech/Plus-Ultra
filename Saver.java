package eg.kareem.pulse;

import android.content.*;
import java.util.*;
import static android.provider.Settings.System.*;

class Saver {
 private static final java.util.concurrent.atomic.AtomicBoolean checking=new java.util.concurrent.atomic.AtomicBoolean();
 static SharedPreferences state(Context c) { return c.getSharedPreferences("saving", 0); }
 static boolean active(Context c) { return state(c).getBoolean("active", false); }
 static void start(Context c) {
  state(c).edit().clear().putBoolean("active", true).apply();
 }
 static int activeMode(Context c) {
  return PowerMode.normalize(Main.prefs(c).getInt("power_mode", PowerMode.SMART_AI));
 }
 static void setMode(Context c, int mode) {
  Main.prefs(c).edit().putInt("power_mode", PowerMode.normalize(mode)).apply();
 }
 static boolean manual(Context c) { return getInt(c.getContentResolver(), SCREEN_BRIGHTNESS_MODE, 1) == 0; }

 static String adjust(Context c, String key, int tier, PowerMode.Profile profile) {
  SharedPreferences p = state(c);
  ContentResolver r = c.getContentResolver();
  boolean light = key.equals(SCREEN_BRIGHTNESS);
  String base = "base_" + key, last = "last_" + key, skip = "skip_" + key;
  if (p.getBoolean(skip, false)) return Lang.pick("Left to your choice","متروك لاختيارك");
  if (light && !manual(c)) {
   p.edit().remove(base).remove(last).putBoolean(skip, true).apply();
   return Lang.pick("Auto — unchanged","تلقائي دون تغيير");
  }
  int now = getInt(r, key, -1);
  if (now < 0) return Lang.pick("Unavailable","غير متاح");
  if (p.contains(last) && p.getInt(last, now) != now) {
   p.edit().remove(base).remove(last).putBoolean(skip, true).apply();
   return Lang.pick("Your change was kept","تم الاحتفاظ بتعديلك");
  }
  int initial = p.getInt(base, now);
  if (!p.contains(base) && tier > 0) p.edit().putInt(base, now).putInt(last, now).commit();
  int goal = light ? PowerMode.targetBrightness(initial, tier, profile) : PowerMode.targetTimeout(initial, tier, profile);
  if(!light&&tier>0&&profile.enforceScreenCaps){
   int limit=Main.prefs(c).getInt(tier==1?"timeout_tier1_ms":"timeout_tier2_ms",-1);
   if(limit>=10000)goal=Math.min(initial,limit);
  }
  if (now != goal) {
   if (!putInt(r, key, goal) || getInt(r, key, -1) != goal) return Lang.pick("Failed to apply","تعذّر التطبيق");
   p.edit().putInt(last, goal).apply();
   PerfMonitor.recordSettingsWrite();
  } else {
   PerfMonitor.recordSettingsSkippedUnchanged();
  }
  if (tier == 0 && (p.contains(base) || p.contains(last))) p.edit().remove(base).remove(last).apply();
  String suffix = goal == initial ? Lang.pick(" (not lowered)"," (دون خفض)") : "";
  return (light ? initial + " ← " + goal : (initial / 1000) + " ← " + (goal / 1000) + Lang.pick(" s"," ث")) + suffix;
 }

 private static final EvidenceValidator.Tracker EVIDENCE = new EvidenceValidator.Tracker();
 private static volatile long statsTime;
 private static volatile long statsWallTime;
 private static volatile boolean navigationActive;
 private static volatile int lastChargingFlag = -1;
 private static final java.util.concurrent.atomic.AtomicBoolean scanning=new java.util.concurrent.atomic.AtomicBoolean();
 static boolean scanEnabled(Context c){
  SharedPreferences data=Main.prefs(c);
  int mode=activeMode(c);
  return active(c)&&data.getBoolean("enabled",false)&&data.getBoolean("idle_scan_opt_in",false)
   &&!data.getBoolean("autopilot_stop",false)&&!state(c).getBoolean("stop",false)
   &&(mode==PowerMode.ADAPTIVE_IDLE||(mode==PowerMode.AI_AUTOPILOT&&data.getInt("autopilot_level",1)==3));
 }
 static void scanIfDue(Context c){
  scanIfDue(c, true, null);
 }
 static void scanIfDue(Context c, boolean allowBySchedule){
  scanIfDue(c, allowBySchedule, null);
 }
 static void scanIfDue(Context c, boolean allowBySchedule, BatteryInfo.Snapshot preloaded){
  if(!allowBySchedule||!scanEnabled(c)||!scanning.compareAndSet(false,true))return;
  try{
   BatteryInfo.Snapshot b=preloaded!=null?preloaded:BatteryInfo.read(c);
   if(b.isChargingOrFull()){
    invalidateDecisionEvidence(c, "charging_started");
    return;
   }
   if(b.screenOn!=0||b.level<=15||b.thermalStatus>=2)return;
   long now=android.os.SystemClock.elapsedRealtime();
   SharedPreferences p=Main.prefs(c);
   long last=Math.max(statsTime,p.getLong("last_idle_attempt",-1L));
   if(last>0&&now>=last&&now-last<45*60000L)return;
   if(!ShizukuBridge.hasDumpPermission(c)&&!ShizukuBridge.hasShizukuPermission(c))return;
   p.edit().putLong("last_idle_attempt",now).apply();
   ShizukuBridge.CmdResult cmd=ShizukuBridge.exec(c,new String[]{"dumpsys","batterystats","--charged"},true);
   if(cmd.ok&&scanEnabled(c))setCachedStats(c, BatteryStatsParser.parse(cmd.output,c.getPackageName()));
  }catch(RuntimeException ignored){}finally{scanning.set(false);}
 }
 static final String PREFS_EVIDENCE_BASELINE = "evidence_baseline";
 static final String KEY_BASELINE_DATA = "minimal_v1";

 static int currentBootCount(Context c) {
  if (c == null) return -1;
  try {
   return android.provider.Settings.Global.getInt(c.getContentResolver(), android.provider.Settings.Global.BOOT_COUNT, -1);
  } catch (RuntimeException ignored) {
   return -1;
  }
 }

 static void clearPersistedBaseline(Context c) {
  if (c == null) return;
  try {
   c.getSharedPreferences(PREFS_EVIDENCE_BASELINE, 0).edit().remove(KEY_BASELINE_DATA).commit();
  } catch (RuntimeException ignored) {}
 }

 private static void savePersistedBaseline(Context c, BatteryInfo.Snapshot b, long nowWall) {
  if (c == null) return;
  try {
   int chg = (b != null && b.isChargingOrFull()) ? 1 : 0;
   int cc = b != null && b.chargeCounterUah > 0 && b.chargeCounterUah <= Integer.MAX_VALUE ? (int)b.chargeCounterUah : -1;
   EvidenceValidator.PersistedBaseline pb = EvidenceValidator.exportBaselineFrom(
    EVIDENCE, currentBootCount(c), chg, cc, nowWall);
   if (pb != null) {
    c.getSharedPreferences(PREFS_EVIDENCE_BASELINE, 0).edit().putString(KEY_BASELINE_DATA, pb.encode()).commit();
   }
  } catch (RuntimeException ignored) {}
 }

 /** Restores bounded minimal baseline metadata after process death; invalidates on reboot/charge/drift. */
 static synchronized EvidenceValidator.Result restoreBaselineIfNeeded(Context c) {
  if (c == null) return new EvidenceValidator.Result(EvidenceValidator.GRADE_INFO, false, "baseline_missing", "");
  if (!EVIDENCE.currentEpoch().isEmpty() || "baseline_restored".equals(EVIDENCE.lastStatusCode())) {
   return new EvidenceValidator.Result(EvidenceValidator.GRADE_RECOMMEND, true, "ok", EvidenceValidator.reasonText("ok"));
  }
  String raw = c.getSharedPreferences(PREFS_EVIDENCE_BASELINE, 0).getString(KEY_BASELINE_DATA, null);
  if (raw == null || raw.isEmpty()) {
   return new EvidenceValidator.Result(EvidenceValidator.GRADE_INFO, false, "baseline_missing", "");
  }
  BatteryInfo.Snapshot b = BatteryInfo.read(c);
  int chg = (b != null && b.isChargingOrFull()) ? 1 : 0;
  int cc = b != null && b.chargeCounterUah > 0 && b.chargeCounterUah <= Integer.MAX_VALUE ? (int)b.chargeCounterUah : -1;
  EvidenceValidator.Result res = EvidenceValidator.restoreBaselineInto(
   EVIDENCE, raw, currentBootCount(c), chg, cc,
   android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis(), EvidenceValidator.MAX_DIFF_GAP_MS);
  if (!res.eligible) {
   clearPersistedBaseline(c);
   DiagLog.record(c, "evidence", "baseline_invalid", false, 0, res.reasonCode);
  } else {
   DiagLog.record(c, "evidence", "baseline_restored", true, 0, "continuity_only_no_stale_actions");
  }
  return res;
 }

 static synchronized void resetEvidence(){EVIDENCE.resetAll();statsTime=0;statsWallTime=0;}
 static synchronized void resetEvidence(Context c){resetEvidence();clearPersistedBaseline(c);}
 static synchronized void invalidateDecisionEvidence(String reasonCode){EVIDENCE.invalidateDecisionEvidence(reasonCode);}
 static synchronized void invalidateDecisionEvidence(Context c, String reasonCode){
  EVIDENCE.invalidateDecisionEvidence(reasonCode);
  clearPersistedBaseline(c);
 }
 static String evidenceStatusLabel(){return EVIDENCE.statusText();}
 static String lastEvidenceRejectionCode(){return EVIDENCE.lastRejectionCode();}
 static long lastStatsWallMs(){return statsWallTime;}
 static String statsFreshnessCode(long nowWallMs){
  return BatteryStatsParser.freshnessCode(statsWallTime, nowWallMs, EvidenceValidator.MAX_EVIDENCE_AGE_MS, false);
 }
 static final String PREF_NAV_GUARD_UNTIL = "nav_guard_until_ms";
 static void setNavigationActive(boolean active){navigationActive=active;}
 static boolean isNavigationActive(){return navigationActive;}
 static long navGuardUntilMs(Context c){
  return Main.prefs(c).getLong(PREF_NAV_GUARD_UNTIL, 0L);
 }
 static void setNavigationGuardFor(Context c, long durationMs){
  long until = ScreenOffOptimizer.computeNavGuardExpiry(System.currentTimeMillis(), durationMs);
  SharedPreferences.Editor ed = Main.prefs(c).edit();
  if (until > 0L) ed.putLong(PREF_NAV_GUARD_UNTIL, until);
  else ed.remove(PREF_NAV_GUARD_UNTIL);
  ed.apply();
 }
 static boolean isNavigationGuardActive(Context c, long nowWallMs){
  if (navigationActive) return true;
  if (c == null) return false;
  SharedPreferences sp = Main.prefs(c);
  long until = sp.getLong(PREF_NAV_GUARD_UNTIL, 0L);
  if (ScreenOffOptimizer.isNavGuardActive(until, nowWallMs)) return true;
  if (until > 0L) sp.edit().remove(PREF_NAV_GUARD_UNTIL).apply();
  return false;
 }

 static synchronized void setCachedStats(BatteryStatsParser.Report r) {
  setCachedStats(null, r);
 }
 static synchronized void setCachedStats(Context c, BatteryStatsParser.Report r) {
  long nowElapsed=android.os.SystemClock.elapsedRealtime();
  long nowWall=System.currentTimeMillis();
  EvidenceValidator.Result res=EVIDENCE.recordSnapshot(r, nowElapsed, nowWall);
  if(r!=null&&r.hasData()&&!r.truncated&&r.timeOnBatteryMs>0){
   statsTime=nowElapsed;
   statsWallTime=nowWall;
  }
  if(!res.eligible&&!"baseline_seeded".equals(res.reasonCode)&&!"window_too_short".equals(res.reasonCode)){
   // Leave display cache intact while explicitly rejecting decision-grade evidence.
   if(r!=null&&r.hasData()&&!r.truncated){
    statsTime=nowElapsed;
    statsWallTime=nowWall;
   }
   clearPersistedBaseline(c);
  } else if (c != null && r != null && !"window_too_short".equals(res.reasonCode) && EvidenceValidator.hasVerifiedEpoch(r)) {
   savePersistedBaseline(c, BatteryInfo.read(c), nowWall);
  }
 }
 private static synchronized BatteryStatsParser.Report actionDelta(long applied){
  return EVIDENCE.buildVerifiedActionDelta(
   applied,
   android.os.SystemClock.elapsedRealtime(),
   System.currentTimeMillis(),
   EvidenceValidator.MAX_EVIDENCE_AGE_MS
  );
 }
 static synchronized BatteryStatsParser.Report getVerifiedDeltaForApp(String pkg) {
  if (pkg == null || pkg.isEmpty()) return null;
  BatteryStatsParser.Report d = EVIDENCE.buildVerifiedActionDelta(
   0L,
   android.os.SystemClock.elapsedRealtime(),
   System.currentTimeMillis(),
   EvidenceValidator.MAX_EVIDENCE_AGE_MS
  );
  if (d == null) return null;
  for (BatteryStatsParser.AppDrain a : d.topApps) {
   if (pkg.equals(a.label)) return d;
  }
  return null;
 }
 static long evidenceSnapshotWallMs() { return EVIDENCE.lastDeltaEndWallMs(); }
 static long evidenceGeneration() { return EVIDENCE.evidenceGeneration(); }
 static String evidenceEpoch() { return EVIDENCE.currentEpoch(); }
 static boolean isChargingBoundaryActive() { return EVIDENCE.isChargingBoundary(); }

 /** Shared production provider for 3.5A: reads verified Tracker delta + real timestamps, live audio conservatively, and full protected sets. */
 static DrainAnomalyEngine.CorrelatedEvidenceInput buildDrainEvidenceInput(Context c, long nowWallMs, long nowElapsedMs) {
  EvidenceValidator.CorrelationSnapshot cs = EVIDENCE.getVerifiedCorrelationSnapshot(
   nowElapsedMs, nowWallMs, EvidenceValidator.MAX_EVIDENCE_AGE_MS);
  boolean activeCall = false;
  boolean activePlayback = false;
  boolean audioUnknown = false;
  boolean activeNav = isNavigationGuardActive(c, nowWallMs);
  if (c == null) {
   audioUnknown = true;
  } else {
   try {
    android.media.AudioManager am = (android.media.AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
    if (am == null) audioUnknown = true;
    else {
     activeCall = am.getMode() != android.media.AudioManager.MODE_NORMAL;
     activePlayback = am.isMusicActive();
    }
   } catch (RuntimeException ignored) {
    audioUnknown = true;
   }
  }
  Set<String> prot = collectProtectedSet(c);
  String verTag = c == null ? "" : (AppVersion.label(c) + " (self-update only)");
  long verAt = c == null ? 0L : Main.prefs(c).getLong("app_version_changed_at", 0L);
  return DrainAnomalyEngine.buildInputFromSnapshot(
   cs, nowWallMs, EvidenceValidator.MAX_EVIDENCE_AGE_MS,
   activeCall, activeNav, activePlayback, audioUnknown,
   verTag, verAt, prot);
 }

 static Set<String> collectProtectedSet(Context c) {
  HashSet<String> out = new HashSet<>(AppPolicy.CORE_INTEGRITY);
  if (c == null) return out;
  try { out.addAll(AppController.getUserAddedWhitelist(c)); } catch (RuntimeException ignored) {}
  try {
   Map<String, String> pols = AppController.getAllPolicies(c);
   Set<String> added = AppController.getUserAddedWhitelist(c);
   Set<String> removed = AppController.getUserRemovedWhitelist(c);
   if (pols != null) {
    for (String pkg : pols.keySet()) {
     if (!AppPolicy.canAutoRestrict(pkg, pols, added, removed)) out.add(pkg);
    }
   }
  } catch (RuntimeException ignored) {}
  try {
   AppControlEngine.RuntimeProtected rt = AppController.collectRuntimeProtected(c);
   if (rt != null) {
    out.addAll(rt.activeCalls);
    out.addAll(rt.activeMedia);
    out.addAll(rt.activeNavigation);
    out.addAll(rt.accessibilityServices);
    out.addAll(rt.vpnApps);
    out.addAll(rt.deviceAdmins);
    if (!rt.activeForegroundPkg.isEmpty()) out.add(rt.activeForegroundPkg);
    if (!rt.defaultDialer.isEmpty()) out.add(rt.defaultDialer);
    if (!rt.defaultSms.isEmpty()) out.add(rt.defaultSms);
    if (!rt.defaultIme.isEmpty()) out.add(rt.defaultIme);
    if (!rt.defaultLauncher.isEmpty()) out.add(rt.defaultLauncher);
   }
  } catch (RuntimeException ignored) {}
  return out;
 }

 /** Shared bundle separating persisted AI action impact from manual tips baseline (3.5E). */
 static final class MatchedImpactBundle {
  final SavingsCalculator.ActionImpactReport aiImpact;
  final SavingsCalculator.ActionImpactReport tipsImpact;
  final String latestAiActionPkg;
  final String latestAiActionStatus;
  final long latestAiActionAtMs;
  final int aiActionCount;
  final int aiKeptCount;
  final int aiRolledBackCount;

  MatchedImpactBundle(SavingsCalculator.ActionImpactReport aiImpact,
                      SavingsCalculator.ActionImpactReport tipsImpact,
                      String latestAiActionPkg, String latestAiActionStatus,
                      long latestAiActionAtMs, int aiActionCount,
                      int aiKeptCount, int aiRolledBackCount) {
   this.aiImpact = aiImpact;
   this.tipsImpact = tipsImpact;
   this.latestAiActionPkg = latestAiActionPkg == null ? "" : latestAiActionPkg;
   this.latestAiActionStatus = latestAiActionStatus == null ? "" : latestAiActionStatus;
   this.latestAiActionAtMs = latestAiActionAtMs;
   this.aiActionCount = aiActionCount;
   this.aiKeptCount = aiKeptCount;
   this.aiRolledBackCount = aiRolledBackCount;
  }
 }

 static MatchedImpactBundle buildMatchedImpactBundle(Context c, List<Model.Point> rows,
                                                     long evalCutoffMs, double selfDrainMah) {
  long tipsAt = c == null ? 0L : TipsEngine.appliedAt(c);
  Map<String, AdaptiveAi.ActionRecord> actions = Collections.emptyMap();
  if (c != null) {
   try { actions = Store.get(c).loadAiActions(); } catch (RuntimeException ignored) {}
  }
  ArrayList<Long> allTs = new ArrayList<>();
  if (tipsAt > 0L) allTs.add(tipsAt);
  AdaptiveAi.ActionRecord latestAi = null;
  int total = 0, kept = 0, rb = 0;
  for (AdaptiveAi.ActionRecord r : actions.values()) {
   if (r == null) continue;
   total++;
   if (AdaptiveAi.STATUS_KEPT.equals(r.status)) kept++;
   else if (AdaptiveAi.STATUS_ROLLED_BACK.equals(r.status)) rb++;
   if (r.appliedAt > 0L) {
    allTs.add(r.appliedAt);
    if (latestAi == null || r.appliedAt > latestAi.appliedAt) latestAi = r;
   }
  }
  long aiAt = latestAi != null ? latestAi.appliedAt : 0L;
  SavingsCalculator.ActionImpactReport aiImp = SavingsCalculator.evaluateMatchedImpact(
   rows, aiAt, evalCutoffMs, allTs, "ai_action", selfDrainMah);
  SavingsCalculator.ActionImpactReport tipsImp = SavingsCalculator.evaluateMatchedImpact(
   rows, tipsAt, evalCutoffMs, allTs, "manual_tip", selfDrainMah);
  return new MatchedImpactBundle(
   aiImp, tipsImp,
   latestAi != null ? latestAi.pkg : "",
   latestAi != null ? latestAi.status : "",
   aiAt, total, kept, rb);
 }
 static void recordVerifiedBgEpochs(Context c) {
  if (c == null) return;
  BatteryStatsParser.Report d = EVIDENCE.buildVerifiedActionDelta(
   0L,
   android.os.SystemClock.elapsedRealtime(),
   System.currentTimeMillis(),
   EvidenceValidator.MAX_EVIDENCE_AGE_MS
  );
  if (d == null || !d.deltaVerified || d.epoch == null || d.epoch.isEmpty()) return;
  if (d.timeOnBatteryMs <= EvidenceValidator.MIN_ACTION_WINDOW_MS) return;
  String windowKey = d.epoch + ":" + (EVIDENCE.lastDeltaStartWallMs() / 60_000L)
   + ":" + (EVIDENCE.lastDeltaEndWallMs() / 3_600_000L);
  for (BatteryStatsParser.AppDrain a : d.topApps) {
   if (!EvidenceValidator.isEligibleForAutoAction(a) || !AppControlEngine.hasPerUidBackgroundEvidence(a, false)) continue;
   int uid = AppController.resolveSingleAppUid(c, a.label);
   if (!AppControlEngine.isValidAppUid(uid)) continue;
   if (!AppControlEngine.appDrainMatchesPackageAndUid(a, a.label, uid)) continue;
   AppController.recordVerifiedBgEpoch(c, a.label, uid, windowKey);
  }
 }
 static BatteryStatsParser.Report getCachedStats() { return EVIDENCE.displayStats(); }

 private static boolean hasActiveAiActions(Context c) {
  try {
   Map<String, AdaptiveAi.ActionRecord> actions = Store.get(c).loadAiActions();
   if (actions == null || actions.isEmpty()) return false;
   for (AdaptiveAi.ActionRecord rec : actions.values()) {
    if (rec != null && AdaptiveAi.STATUS_ACTIVE.equals(rec.status)) return true;
   }
  } catch (Exception ignored) {}
  return false;
 }

 static long evidenceDeltaStartWallMs() { return EVIDENCE.lastDeltaStartWallMs(); }

 private static void evaluateAiRollbacks(Context c, List<Model.Point> rows) {
  synchronized (Saver.class) {
   try {
    if (AppController.hasPendingOwnership(c)) AppController.recoverPending(c);
    if (AppController.hasActiveLease(c)) AppController.reconcileActiveLeases(c);
   } catch (RuntimeException ignored) {}
   if (rows == null || rows.isEmpty()) return;
   try {
    Store store = Store.get(c);
    Map<String, AdaptiveAi.ActionRecord> actions = store.loadAiActions();
    long now = System.currentTimeMillis();
    boolean chgBoundary = isChargingBoundaryActive();
    String curEpoch = evidenceEpoch();

    for (AdaptiveAi.ActionRecord rec : actions.values()) {
     if (Main.prefs(c).getBoolean("autopilot_stop", false) || !active(c)) return;
     if (rec == null || !AdaptiveAi.STATUS_ACTIVE.equals(rec.status)) continue;

     AppControlEngine.OwnershipRecord own = AppController.loadOwnership(c, rec.pkg);
     int persistedUid = own != null ? own.uid : -1;
     int liveUid = AppController.resolveSingleAppUid(c, rec.pkg);
     BatteryStatsParser.Report bs = actionDelta(rec.appliedAt);

     FeedbackEngine.FeedbackResult res = FeedbackEngine.evaluateComparable(
      new FeedbackEngine.EvalRequest(
       rec, persistedUid, liveUid, curEpoch, 0L,
       bs, evidenceDeltaStartWallMs(), evidenceSnapshotWallMs(),
       now, EvidenceValidator.MAX_EVIDENCE_AGE_MS, chgBoundary
      )
     );

     if (res.isUnknown() || res.isIdentityMismatch() || res.updated == null) {
      if (res.event != null) store.insertAutopilotEvent(res.event);
      DiagLog.record(c, "ai", "skip_eval " + rec.pkg, false, 0, res.uncertaintyCode);
      continue;
     }

     String rbStatus = FeedbackEngine.RB_NONE;
     if (res.shouldRollback) {
      boolean restored = AppController.restoreApp(c, rec.pkg, rec.prevBucket, rec.level);
      if (!restored) {
       AppControlEngine.OwnershipRecord afterOwn = AppController.loadOwnership(c, rec.pkg);
       String failCode = afterOwn != null ? afterOwn.state : FeedbackEngine.RB_FAILED;
       if (AppControlEngine.OWN_MANUAL_CONFLICT.equals(failCode)) {
        rbStatus = FeedbackEngine.RB_MANUAL_CONFLICT;
       } else if (AppControlEngine.OWN_IDENTITY_MISMATCH.equals(failCode)) {
        rbStatus = FeedbackEngine.RB_IDENTITY_MISMATCH;
       } else {
        rbStatus = FeedbackEngine.RB_FAILED;
       }
       String fk = FeedbackEngine.buildEventKey(rec.pkg, persistedUid, rec.appliedAt,
        AppControlEngine.OWN_MANUAL_CONFLICT.equals(failCode) ? FeedbackEngine.ACTION_MANUAL_CONFLICT : FeedbackEngine.ACTION_ROLLBACK,
        rbStatus + ":" + (now / 3_600_000L));
       store.insertAutopilotEvent(new FeedbackEngine.ActionEvent(
        fk, now, rec.pkg, persistedUid,
        AppControlEngine.OWN_MANUAL_CONFLICT.equals(failCode) ? FeedbackEngine.ACTION_MANUAL_CONFLICT : FeedbackEngine.ACTION_ROLLBACK,
        AppControlEngine.bucketForLevel(AppControlEngine.fromLegacyActionLevel(rec.level)),
        rec.prevBucket, rec.reason, res.confidence,
        res.event != null ? res.event.expectedOutcome : "",
        res.observedSummary,
        AppControlEngine.OWN_MANUAL_CONFLICT.equals(failCode) ? FeedbackEngine.OUTCOME_MANUAL_OVERRIDE : res.outcomeStatus,
        rbStatus, rbStatus, false
       ));
       continue;
      }
      rbStatus = FeedbackEngine.RB_DONE;
     }

     store.upsertAiAction(res.updated);
     if (res.event != null) {
      store.insertAutopilotEvent(new FeedbackEngine.ActionEvent(
       res.event.eventKey, res.event.ts, res.event.pkg, res.event.uid,
       res.event.actionType, res.event.prevState, res.event.newState,
       res.event.reason, res.event.confidence, res.event.expectedOutcome,
       res.event.observedOutcome, res.event.outcomeStatus,
       rbStatus, res.event.uncertaintyCode, res.event.verified
      ));
     }
     DiagLog.record(c, "ai", (res.shouldRollback ? "rollback " : "keep ") + rec.pkg, true, 0, res.note);
     if (Notifier.enabled(c)) {
      Notifier.post(c, 50 + Math.abs(rec.pkg.hashCode() % 100),
       res.shouldRollback ? Lang.pick("Auto-rollback (Adaptive AI)","تراجع تلقائي (Adaptive AI)") : Lang.pick("Kept optimization (Adaptive AI)","تثبيت تحسين (Adaptive AI)"), res.note);
     }
    }
   } catch (Exception ignored) {
   }
  }
 }

 static synchronized void run(Context c, boolean stop) {
  run(c, stop, null);
 }

 static synchronized void run(Context c, boolean stop, BatteryInfo.Snapshot preloaded) {
  long runStartNs = System.nanoTime();
  PerfMonitor.recordOptimizationRun();
  SharedPreferences p = state(c);
  BatteryInfo.Snapshot b = preloaded != null ? preloaded : BatteryInfo.read(c);
  int chgFlag = b.isChargingOrFull() ? 1 : 0;
  if (lastChargingFlag != -1 && lastChargingFlag != chgFlag) {
   ShizukuBridge.invalidateBatteryStats();
   invalidateDecisionEvidence(c, chgFlag == 1 ? "charging_started" : "charging_stopped");
  } else if (chgFlag == 0) {
   restoreBaselineIfNeeded(c);
  }
  lastChargingFlag = chgFlag;
  SharedPreferences data = Main.prefs(c);
  boolean isActive = active(c);
  boolean paused=data.getBoolean("autopilot_stop",false)||(activeMode(c)==PowerMode.AI_AUTOPILOT&&data.getInt("autopilot_level",1)<2);
  long nowMs = System.currentTimeMillis();
  long age = nowMs - data.getLong("time", 0);
  boolean fresh = data.getBoolean("enabled", false) && age >= 0 && age < 7200000L;
  double last = fresh ? data.getFloat("last", -1) : -1;
  double next = fresh ? data.getFloat("predict", -1) : -1;

  boolean alertsOn = Notifier.enabled(c);
  List<Model.Point> rows = null;
  if (isActive || alertsOn) {
   try {
    rows = isActive ? Store.get(c).loadAll() : Store.get(c).loadSince(nowMs - 86400000L);
   } catch (Exception ignored) {
   }
  }
  Model.HourlyStats hp = (rows != null && !rows.isEmpty()) ? Model.hourlyProfile(rows) : null;

  try {
   ChargeRecorder.update(c, b);
  } catch (Exception ignored) {
  }

  // Reconcile bounded leases (expiry, disable, protection, crash recovery) and active AI actions (PERF-05)
  boolean needLeaseWork = AppController.hasAnyOwnership(c);
  boolean needAiReview = isActive && !stop && !paused && rows != null && !rows.isEmpty() && hasActiveAiActions(c);
  if ((needLeaseWork || needAiReview) && !checking.get() && checking.compareAndSet(false, true)) {
   final List<Model.Point> snapshot = rows;
   Context app = c.getApplicationContext();
   Thread reviewThread = new Thread(() -> { try { evaluateAiRollbacks(app, snapshot); } finally { checking.set(false); } }, "PulseReview");
   reviewThread.setDaemon(true);
   reviewThread.start();
  }

  // Autonomous single-variable experiment engine tick
  try {
   if(isActive&&!stop&&!paused)ExperimentStore.tick(c, rows);
   if (isActive&&!paused&&!stop&&data.getBoolean("exp_auto_advance", false) && ExperimentStore.loadActive(c) == null
       && rows != null && rows.size() >= Model.MIN_SAMPLES) {
    ExperimentStore.startNext(c, rows, b);
   }
  } catch (Exception ignored) {
  }

  // On-device ML Drain Alert (throttled to max once per 2 hours)
  try {
   double priorPrediction=data.getFloat("evaluated_forecast",-1);
   if (last >= 0 && priorPrediction >= 0 && alertsOn) {
    LocalMl.Anomaly an = LocalMl.detectAnomaly(last, priorPrediction);
    long lastAlert = data.getLong("last_anomaly_ts", 0);
    if (an.abnormal && (nowMs - lastAlert) >= 2L * 3600000L) {
     data.edit().putLong("last_anomaly_ts", nowMs).apply();
     Notifier.post(c, 88, Lang.pick("Sudden drain alert (Local ML)","تنبيه استنزاف مفاجئ (Local ML)"), an.message);
     DiagLog.record(c, "ml", "anomaly", true, 0, an.message);
    }
   }
  } catch (Exception ignored) {
  }

  // Always check throttled smart alerts even if adaptive screen saver is off
  try {
   if (alertsOn) Notifier.check(c, b, last, next, rows, hp);
  } catch (Exception ignored) {
  }

  if (!isActive) {
   PulseWidget.updateAll(c, b);
   PerfMonitor.recordOptimizationSkipped();
   PerfMonitor.recordBgDurationMs((System.nanoTime() - runStartNs) / 1_000_000L);
   return;
  }
  if (stop && !p.getBoolean("stop", false)) p.edit().putBoolean("stop", true).apply();
  try {
   if (!canWrite(c)) {
    if (stop) {
     if (TipsEngine.prefs(c).getBoolean("we_low_power", false)) TipsEngine.setLowPower(c, false);
     if (TipsEngine.prefs(c).getBoolean("we_paused_sync", false)) TipsEngine.setAutoSyncPaused(c, false);
    }
    String noPermStatus = Lang.pick("Modification stopped. Restore permission to revert.","التعديل متوقف. أعد الإذن للاسترجاع.");
    if (!noPermStatus.equals(p.getString("status", null))) p.edit().putString("status", noPermStatus).apply();
    PulseWidget.updateAll(c, b);
    PerfMonitor.recordOptimizationSkipped();
    PerfMonitor.recordBgDurationMs((System.nanoTime() - runStartNs) / 1_000_000L);
    return;
   }
   boolean ending = p.getBoolean("stop", false);
   boolean predictivePeak = data.getBoolean("predictive_peak", true);
   boolean autoLowPower = data.getBoolean("auto_saver_tier2", false);
   boolean autoSyncTier2 = data.getBoolean("auto_sync_tier2", false);
   boolean plugged = b.isChargingOrFull() || b.level < 0;

   Calendar cal = Calendar.getInstance();
   int curHour = cal.get(Calendar.HOUR_OF_DAY);
   int curMin = cal.get(Calendar.MINUTE);
   double hourAvg = -1;
   int hourCount = 0;
   if (hp != null) {
    hourAvg = hp.avgRates[curHour];
    hourCount = hp.counts[curHour];
   }
   double estRate = next >= 0 ? next : last;
   double to20 = (!b.isChargingOrFull() && b.level > 20 && estRate > 0)
    ? Model.estimateMinutes(b.level, 20, estRate) : -1;

   int fallbackMode = PowerMode.normalize(data.getInt("fallback_power_mode", activeMode(c)));
   int prevMode = activeMode(c);
   int chosenMode = prevMode;
   boolean autoModeOn = data.getBoolean("auto_mode_enabled", false);
   boolean modeLocked = data.getBoolean("auto_mode_lock", false);
   boolean emergencyStop = data.getBoolean("autopilot_stop", false);
   String autoReason = null;
   if (paused && !ending) {
    if (TipsEngine.prefs(c).getBoolean("we_low_power", false)) TipsEngine.setLowPower(c, false);
    if (TipsEngine.prefs(c).getBoolean("we_paused_sync", false)) TipsEngine.setAutoSyncPaused(c, false);
    Extras.apply(c,0);Managed.sync(c);
    String reason0 = !emergencyStop?Lang.pick("Monitoring & recommendations only","مراقبة وتوصيات فقط"):Lang.pick("Emergency Stop is active — no automatic changes","زر الإيقاف الطارئ مفعّل — لا توجد تغييرات تلقائية");
    String timeout0 = adjust(c, SCREEN_OFF_TIMEOUT, 0, PowerMode.of(PowerMode.PERFORMANCE));
    String light0 = adjust(c, SCREEN_BRIGHTNESS, 0, PowerMode.of(PowerMode.PERFORMANCE));
    String status0 = Lang.pick("Automatic changes paused\nScreen timeout ","التغيير الآلي متوقف\nمهلة الشاشة  ") + timeout0 + Lang.pick("\nManual brightness ","\nالسطوع اليدوي  ") + light0;
    if (p.getInt("tier", -1) != 0 || !reason0.equals(p.getString("reason", null)) || !status0.equals(p.getString("status", null))) {
     p.edit().putInt("tier", 0).putString("reason", reason0).putString("status", status0).apply();
    }
    PulseWidget.updateAll(c, b);
    PerfMonitor.recordBgDurationMs((System.nanoTime() - runStartNs) / 1_000_000L);
    return;
   }
   if (!ending && autoModeOn && !modeLocked && prevMode!=PowerMode.AI_AUTOPILOT) {
    AutoModeRule.Decision md = AutoModeRule.chooseWithGuard(
     b.level, plugged, curHour, curMin, b.screenOn == 1,
     b.networkType, b.cellSignalLevel, estRate, to20,
     b.tempC, b.thermalStatus,
     data.getInt("night_start_hour", 0),
     data.getInt("night_end_hour", 7),
     data.getBoolean("auto_pocket", true),
     data.getBoolean("auto_commute", true),
     data.getBoolean("auto_night", true),
     modeLocked, prevMode, fallbackMode,
     data.getLong("mode_switch_ts", 0L), nowMs
    );
    chosenMode = md.mode;
    autoReason = md.reason;
    if (chosenMode != prevMode) {
     setMode(c, chosenMode);
     data.edit().putLong("mode_switch_ts", nowMs).apply();
     DiagLog.record(c, "auto_mode", PowerMode.of(prevMode).label + "->" + PowerMode.of(chosenMode).label, true, 0, autoReason);
    }
   }

   // SleepSnapshot capture on entering Night/Pocket/Adaptive Idle and morning report on waking
   BatteryStatsParser.Report displayReport = EVIDENCE.displayStats();
   if (!ending && (chosenMode == PowerMode.NIGHT || chosenMode == PowerMode.POCKET || chosenMode == PowerMode.ADAPTIVE_IDLE)) {
    SleepSnapshot.captureIfNeeded(c, b, displayReport);
   } else if (!ending && prevMode == PowerMode.NIGHT && chosenMode != PowerMode.NIGHT) {
    String morning = SleepSnapshot.finishAndReport(c, b, displayReport);
    if (morning != null && Notifier.enabled(c)) {
     Notifier.post(c, 66, Lang.pick("Morning sleep report","تقرير النوم الصباحي"), morning);
    }
   }

   PowerMode.Profile profile = PowerMode.of(chosenMode);
   long clock=android.os.SystemClock.elapsedRealtime();
   long prevOff=p.getLong("off_since",-1L);
   long startOff=prevOff;
   if(b.screenOn!=0||plugged||ending) startOff=-1;
   else if(startOff<0||startOff>clock) startOff=clock;
   if(startOff!=prevOff) p.edit().putLong("off_since",startOff).apply();
   boolean activeCall = false;
   boolean activeMedia = false;
   boolean activeNav = isNavigationGuardActive(c, nowMs);
   boolean audioUnavailable = false;
   boolean checkGuard = !ending && !plugged
    && profile.id != PowerMode.PERFORMANCE && profile.id != PowerMode.GAMING;
   if (checkGuard) {
    try {
     android.media.AudioManager audio = (android.media.AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
     if (audio == null) {
      audioUnavailable = true;
     } else {
      activeCall = audio.getMode() != android.media.AudioManager.MODE_NORMAL;
      activeMedia = audio.isMusicActive();
     }
    } catch (RuntimeException ignored) {
     audioUnavailable = true;
    }
   }
   boolean inUse = checkGuard && ScreenOffOptimizer.isIdleGuardActive(activeCall, activeMedia, activeNav, audioUnavailable);
   ScreenOffOptimizer.Decision idlePlan = null;
   if (profile.id == PowerMode.ADAPTIVE_IDLE || profile.id == PowerMode.AI_AUTOPILOT || profile.id == PowerMode.ULTRA_120HZ) {
    int candidates = EVIDENCE.countAutoEligibleIdleCandidates(clock, nowMs, EvidenceValidator.MAX_EVIDENCE_AGE_MS);
    IntervalEngine.Summary window = rows == null ? null : IntervalEngine.summarize(rows, System.currentTimeMillis() - 86400000L);
    double offRate = window == null || window.screenOffMin < 90 ? -1 : window.screenOffRate;
    idlePlan = ScreenOffOptimizer.step(b.screenOn != 0, plugged, activeCall,
     activeMedia || audioUnavailable, activeNav, startOff < 0 ? 0 : clock - startOff, offRate, candidates, true);
   }
   int prior = p.getInt("tier", 0);
   int tier;
   String reason;
   if (ending) {
    tier = 0;
    reason = Lang.pick("Restoring","جارٍ الاسترجاع");
   } else if (plugged) {
    tier = 0;
    reason = Lang.pick("Charging — settings restored","متصل بالشاحن — الإعدادات مسترجعة");
   } else if (inUse) {
    tier = 0;
    reason = ScreenOffOptimizer.activeGuardReason(activeCall, activeMedia, activeNav, audioUnavailable);
   } else if (profile.id == PowerMode.PERFORMANCE) {
    tier = 0;
    reason = Lang.pick("Performance mode (120Hz & max smoothness)","وضع الأداء (120Hz وسلاسة قصوى)");
   } else if (profile.id == PowerMode.GAMING) {
    tier = 0;
    reason = Lang.pick("Gaming mode (quiet background + full 120Hz)","وضع اللعب (خلفية هادئة + 120Hz كامل)");
   } else if (profile.id == PowerMode.EXTREME) {
    tier = 2;
    reason = Lang.pick("Extreme emergency mode","وضع الطوارئ القصوى");
   } else if (profile.id == PowerMode.NIGHT) {
    tier = 2;
    reason = Lang.pick("Night mode (target < 0.5%/hr)","وضع الليل (هدف < 0.5%/س)");
   } else if (profile.id == PowerMode.ADAPTIVE_IDLE) {
    tier = idlePlan.allowApply ? 2 : 0;
    reason = idlePlan.reasonAr;
   } else if (profile.id == PowerMode.AI_AUTOPILOT) {
    int apLv = data.getInt("autopilot_level", AutopilotEngine.LEVEL_RECOMMEND);
    String ctx = ContextEngine.detect(cal.get(Calendar.DAY_OF_WEEK), curHour, curMin, plugged, b.screenOn == 1,
     b.networkType, b.cellSignalLevel, 9, 17, Calendar.FRIDAY,
     data.getInt("night_start_hour", 0), data.getInt("night_end_hour", 7));
    BatteryBudget.Forecast bf = BatteryBudget.calculate(b.level, curHour, curMin,
     data.getInt("budget_charge_hour", 22), data.getInt("budget_target_pct", 20), 15,
     estRate > 0 ? estRate : -1, -1);
    AutopilotEngine.Plan ap = AutopilotEngine.decide(apLv, false, modeLocked, chosenMode, ctx, bf, apLv==3?idlePlan:null, b.level, plugged);
    tier = ap.canAutoApply ? (bf.pressureHigh || (ap.allowAggressiveIdle&&idlePlan.allowApply) ? 2 : 1) : 0;
    reason = "AI Autopilot (" + ContextEngine.labelAr(ctx) + "): " + ap.reasonAr;
   } else if (profile.id == PowerMode.ULTRA_120HZ) {
    boolean highNeed = (b.level >= 0 && b.level <= 30) || estRate >= 8.0 || (Double.isFinite(b.tempC) && b.tempC >= 37.5);
    tier = highNeed ? 2 : 1;
    reason = Lang.pick("Ultra Battery 120Hz (no 60Hz, no animation or camera changes)","Ultra Battery 120Hz (بدون 60Hz، بدون تعديل أنيميشن أو كاميرا)");
   } else if (profile.id == PowerMode.POCKET) {
    tier = b.screenOn == 0 ? 2 : 1;
    reason = b.screenOn == 0 ? Lang.pick("Pocket mode (screen off)","وضع الجيب (الشاشة مغلقة)") : Lang.pick("Pocket mode (screen unlocked)","وضع الجيب (تم فتح الشاشة)");
   } else if (profile.id == PowerMode.COMMUTE) {
    tier = (b.networkType == 2 && b.cellSignalLevel >= 0 && b.cellSignalLevel <= 1) ? 2 : 1;
    reason = tier == 2 ? Lang.pick("Commute mode (weak cellular signal)","وضع المواصلات (إشارة خلوية ضعيفة)") : Lang.pick("Commute mode (reducing network drain)","وضع المواصلات (تقليل سحب الشبكة)");
   } else if (profile.id == PowerMode.PREDICTIVE) {
    tier = (to20 > 0 && to20 <= 90) || estRate >= 9.0 ? 2 : 1;
    reason = Lang.pick("Preemptive saving before battery drops","توفير استباقي قبل انخفاض البطارية");
   } else if (profile.id == PowerMode.DYNAMIC) {
    int smart = PowerRule.smartTier(
     b.level, false, last, next, b.tempC, b.thermalStatus, hourAvg, hourCount, to20, prior, predictivePeak
    );
    boolean warm = Double.isFinite(b.tempC) && b.tempC >= 37.0;
    tier = warm ? Math.max(smart, 1) : smart;
    reason = warm
     ? String.format(Locale.US, Lang.pick("Dynamic mode (temp %.1f°C — gentle reduction with 120Hz)","وضع Dynamic (حرارة %.1f°C — خفض لطيف مع 120Hz)"), b.tempC)
     : PowerRule.smartReason(b.level, false, last, next, b.tempC, b.thermalStatus, hourAvg, hourCount, to20, prior, predictivePeak);
   } else {
    tier = PowerRule.smartTier(
     b.level, false, last, next, b.tempC, b.thermalStatus, hourAvg, hourCount, to20, prior, predictivePeak
    );
    reason = PowerRule.smartReason(
     b.level, false, last, next, b.tempC, b.thermalStatus, hourAvg, hourCount, to20, prior, predictivePeak
    );
   }
   if (autoReason != null && !ending && !plugged) reason += " • " + autoReason;

   String timeout = adjust(c, SCREEN_OFF_TIMEOUT, tier, profile);
   String light = adjust(c, SCREEN_BRIGHTNESS, tier, profile);

   SharedPreferences tipPrefs = TipsEngine.prefs(c);
   String extraLines = "";
   if (!profile.keep120Hz && autoLowPower && profile.allowAutoLowPower && TipsEngine.hasWriteSecure(c)) {
    boolean wantLp = !ending && tier == 2;
    boolean weOn = tipPrefs.getBoolean("we_low_power", false);
    if (wantLp != weOn) {
     TipsEngine.setLowPower(c, wantLp);
     weOn = tipPrefs.getBoolean("we_low_power", false);
     PerfMonitor.recordSettingsWrite();
    } else {
     PerfMonitor.recordSettingsSkippedUnchanged();
    }
    extraLines += Lang.pick("\nSystem Battery Saver ","\nتوفير النظام  ") + (weOn ? Lang.pick("enabled automatically","مفعّل تلقائيًا") : Lang.pick("Off","متوقف"));
   } else if (tipPrefs.getBoolean("we_low_power", false)) {
    TipsEngine.setLowPower(c, false);
    PerfMonitor.recordSettingsWrite();
   }

   if (autoSyncTier2 && profile.allowPauseSync) {
    boolean wantPauseSync = !ending && tier == 2;
    boolean wePaused = tipPrefs.getBoolean("we_paused_sync", false);
    if (wantPauseSync != wePaused) {
     TipsEngine.setAutoSyncPaused(c, wantPauseSync);
     wePaused = tipPrefs.getBoolean("we_paused_sync", false);
     PerfMonitor.recordSettingsWrite();
    } else {
     PerfMonitor.recordSettingsSkippedUnchanged();
    }
    extraLines += Lang.pick("\nAuto-sync ","\nالمزامنة التلقائية  ") + (wePaused ? Lang.pick("paused temporarily","موقوفة مؤقتًا") : Lang.pick("running normally","تعمل كالمعتاد"));
   } else if (tipPrefs.getBoolean("we_paused_sync", false)) {
    TipsEngine.setAutoSyncPaused(c, false);
    PerfMonitor.recordSettingsWrite();
   }

   extraLines+=Extras.apply(c,tier);Managed.sync(c);
   boolean pending = Extras.pending(p)||tipPrefs.getBoolean("we_paused_sync",false)||tipPrefs.getBoolean("we_low_power",false)||p.contains("base_" + SCREEN_OFF_TIMEOUT) || p.contains("base_" + SCREEN_BRIGHTNESS);
   if (ending && !pending) {
    p.edit().clear().apply();
    PulseWidget.updateAll(c, b);
    PerfMonitor.recordBgDurationMs((System.nanoTime() - runStartNs) / 1_000_000L);
    return;
   }
   String hzTag = profile.keep120Hz ? Lang.pick(" • 120Hz kept"," • 120Hz محفوظ") : "";
   String autoTag = autoModeOn ? Lang.pick(" • auto"," • تلقائي") : "";
   String title = ending ? Lang.pick("Restore incomplete","الاسترجاع غير مكتمل") : (profile.label + hzTag + autoTag);
   String newStatus = title + Lang.pick("\nReason: ","\nالسبب: ") + reason + Lang.pick("\nScreen timeout ","\nمهلة الشاشة  ") + timeout + Lang.pick("\nManual brightness ","\nالسطوع اليدوي  ") + light + extraLines;
   if (p.getInt("tier", -1) != tier || !reason.equals(p.getString("reason", null)) || !newStatus.equals(p.getString("status", null))) {
    p.edit()
     .putInt("tier", tier)
     .putString("reason", reason)
     .putString("status", newStatus)
     .apply();
   }
  } catch (RuntimeException ex) {
   PerfMonitor.recordOptimizationFailed();
   p.edit().putString("status", Lang.pick("Couldn't update some settings. Check system permission.","تعذّر تعديل بعض الإعدادات. راجع إذن النظام.")).apply();
  }
  PulseWidget.updateAll(c, b);
  PerfMonitor.recordBgDurationMs((System.nanoTime() - runStartNs) / 1_000_000L);
 }
}
