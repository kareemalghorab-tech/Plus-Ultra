package eg.kareem.pulse;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.admin.DevicePolicyManager;
import android.content.*;
import android.content.pm.*;
import android.media.AudioManager;
import android.net.*;
import android.provider.Settings;
import android.provider.Telephony;
import android.telecom.TelecomManager;
import android.view.accessibility.AccessibilityManager;
import java.util.*;

/**
 * Safe per-app background control backed by Native Shizuku when available.
 * Phase 3D guarantees:
 * - Bypasses CommandCache (60s bucket cache) BEFORE and AFTER every write and rollback.
 * - Serializes all standby-bucket mutations under a single lock.
 * - Persists ownership synchronously (checked commit()) BEFORE every write and rollback.
 * - Recovers pending/interrupted writes and rollbacks safely after process death.
 * - Never overrides manual user bucket changes.
 * - Protects core system, active call/media/navigation/foreground, accessibility, VPN,
 *   default keyboard/launcher, device admin, messaging, banking, health, and user whitelist.
 * - Fixes BUG-12 policy/whitelist synchronization across all 7 AppPolicy states.
 */
class AppController {
 private static final String WL_PREFS = "whitelist";
 private static final String POL_PREFS = "app_policies";
 private static final String AUTH_PREFS = "app_control_auth";
 private static final String OWN_PREFS = "app_control_ownership";
 private static final int MAX_REPEAT_EPOCHS = 10;
 private static final Object MUTATION_LOCK = new Object();

 static Set<String> getUserAddedWhitelist(Context c) {
  return new HashSet<>(c.getSharedPreferences(WL_PREFS, 0).getStringSet("added", Collections.emptySet()));
 }

 static Set<String> getUserRemovedWhitelist(Context c) {
  return new HashSet<>(c.getSharedPreferences(WL_PREFS, 0).getStringSet("removed", Collections.emptySet()));
 }

 static boolean isProtected(Context c, String pkg) {
  String label = pkg;
  try {
   label = c.getPackageManager().getApplicationLabel(c.getPackageManager().getApplicationInfo(pkg, 0)).toString();
  } catch (Exception ignored) {
  }
  return SmartWhitelist.isProtected(pkg, label, getUserAddedWhitelist(c), getUserRemovedWhitelist(c));
 }

 static void setUserProtected(Context c, String pkg, boolean protect) {
  SharedPreferences sp = c.getSharedPreferences(WL_PREFS, 0);
  Set<String> added = getUserAddedWhitelist(c);
  Set<String> removed = getUserRemovedWhitelist(c);
  if (protect) {
   added.add(pkg);
   removed.remove(pkg);
  } else {
   added.remove(pkg);
   removed.add(pkg);
  }
  sp.edit().putStringSet("added", added).putStringSet("removed", removed).apply();
 }

 static void replaceWhitelist(Context c, Set<String> added, Set<String> removed) {
  c.getSharedPreferences(WL_PREFS, 0).edit()
   .putStringSet("added", added == null ? new HashSet<String>() : new HashSet<>(added))
   .putStringSet("removed", removed == null ? new HashSet<String>() : new HashSet<>(removed))
   .apply();
 }

 static Map<String, String> getAllPolicies(Context c) {
  Map<String, String> out = new LinkedHashMap<>();
  for (Map.Entry<String, ?> e : c.getSharedPreferences(POL_PREFS, 0).getAll().entrySet()) {
   if (e.getValue() instanceof String && AppPolicy.isValidPolicy((String) e.getValue())) {
    out.put(e.getKey(), (String) e.getValue());
   }
  }
  return out;
 }

 static String getPolicy(Context c, String pkg) {
  return AppPolicy.effectivePolicy(pkg, getAllPolicies(c), getUserAddedWhitelist(c), getUserRemovedWhitelist(c));
 }

 /** Pure helper for BUG-12 policy-to-legacy-whitelist sync (directly unit-testable). */
 static void syncPolicyWhitelist(Set<String> added, Set<String> removed, String pkg, String policy) {
  if (pkg == null || pkg.isEmpty() || !AppPolicy.isValidPolicy(policy)) return;
  if (AppPolicy.PROTECTED.equals(policy)) {
   added.add(pkg);
   removed.remove(pkg);
  } else {
   // Switching from PROTECTED to ANY non-protected policy must clear legacy whitelist/added.
   added.remove(pkg);
   if (AppPolicy.AUTO_MANAGED.equals(policy) || AppPolicy.RESTRICTED.equals(policy)) {
    removed.add(pkg);
   }
  }
 }

 static void setPolicy(Context c, String pkg, String policy) {
  if (pkg == null || pkg.isEmpty() || !AppPolicy.isValidPolicy(policy)) return;
  if (AppPolicy.isCoreSystemProtected(pkg)) return;
  c.getSharedPreferences(POL_PREFS, 0).edit().putString(pkg, policy).apply();
  // BUG-12 fix: keep legacy whitelist in sync for all non-PROTECTED transitions.
  SharedPreferences wl = c.getSharedPreferences(WL_PREFS, 0);
  Set<String> added = getUserAddedWhitelist(c);
  Set<String> removed = getUserRemovedWhitelist(c);
  syncPolicyWhitelist(added, removed, pkg, policy);
  wl.edit().putStringSet("added", added).putStringSet("removed", removed).apply();
  // Revoke any prior L2/L3 authorizations when user moves app to a non-restrictable policy.
  if (!AppPolicy.canAutoRestrict(pkg, getAllPolicies(c), added, removed)) {
   setL2Authorized(c, pkg, -1, false);
   setL3OptIn(c, pkg, -1, false);
  }
 }

 static void replacePolicies(Context c, Map<String, String> map) {
  SharedPreferences.Editor ed = c.getSharedPreferences(POL_PREFS, 0).edit().clear();
  if (map != null) {
   for (Map.Entry<String, String> e : map.entrySet()) {
    if (e.getKey() != null && AppPolicy.isValidPolicy(e.getValue())) ed.putString(e.getKey(), e.getValue());
   }
  }
  ed.apply();
 }

 // --- Per-app durable authorization & repeated verified evidence (UID-bound) ---

 static boolean setL2Authorized(Context c, String pkg, int uid, boolean authorized) {
  if (!isSafePackageName(pkg)) return false;
  SharedPreferences.Editor ed = c.getSharedPreferences(AUTH_PREFS, 0).edit();
  if (authorized) {
   if (!AppControlEngine.isValidAppUid(uid)) return false;
   ed.putBoolean("l2_auth:" + pkg, true).putInt("l2_uid:" + pkg, uid);
  } else {
   ed.remove("l2_auth:" + pkg).remove("l2_uid:" + pkg);
   // Revoking L2 also revokes L3 for safety.
   ed.remove("l3_opt_in:" + pkg).remove("l3_uid:" + pkg);
  }
  return ed.commit();
 }

 static boolean setL3OptIn(Context c, String pkg, int uid, boolean optIn) {
  if (!isSafePackageName(pkg)) return false;
  SharedPreferences.Editor ed = c.getSharedPreferences(AUTH_PREFS, 0).edit();
  if (optIn) {
   if (!AppControlEngine.isValidAppUid(uid)) return false;
   ed.putBoolean("l3_opt_in:" + pkg, true).putInt("l3_uid:" + pkg, uid);
  } else {
   ed.remove("l3_opt_in:" + pkg).remove("l3_uid:" + pkg);
  }
  return ed.commit();
 }

 static boolean recordVerifiedBgEpoch(Context c, String pkg, int uid, String epochKey) {
  if (!isSafePackageName(pkg) || !AppControlEngine.isValidAppUid(uid)
      || epochKey == null || epochKey.trim().isEmpty()) return false;
  SharedPreferences sp = c.getSharedPreferences(AUTH_PREFS, 0);
  String k = "bg_epochs:" + pkg;
  String ku = "bg_epochs_uid:" + pkg;
  int prevUid = sp.getInt(ku, -1);
  SharedPreferences.Editor ed = sp.edit();
  LinkedHashSet<String> set;
  if (prevUid != uid) {
   // Identity changed (reinstall / new UID): clear stale repeats AND old UID-bound authorizations!
   set = new LinkedHashSet<>();
   if (sp.getInt("l2_uid:" + pkg, -1) != uid) {
    ed.remove("l2_auth:" + pkg).remove("l2_uid:" + pkg);
   }
   if (sp.getInt("l3_uid:" + pkg, -1) != uid) {
    ed.remove("l3_opt_in:" + pkg).remove("l3_uid:" + pkg);
   }
  } else {
   set = new LinkedHashSet<>(sp.getStringSet(k, Collections.emptySet()));
   if (set.contains(epochKey)) return true;
  }
  set.add(epochKey);
  while (set.size() > MAX_REPEAT_EPOCHS) {
   Iterator<String> it = set.iterator();
   if (it.hasNext()) { it.next(); it.remove(); }
  }
  return ed.putInt(ku, uid).putStringSet(k, new HashSet<>(set)).commit();
 }

 static AppControlEngine.AppAuth getAppAuth(Context c, String pkg) {
  return getAppAuth(c, pkg, resolveSingleAppUid(c, pkg));
 }

 static AppControlEngine.AppAuth getAppAuth(Context c, String pkg, int currentUid) {
  if (!isSafePackageName(pkg) || !AppControlEngine.isValidAppUid(currentUid)) {
   return AppControlEngine.AppAuth.none();
  }
  SharedPreferences sp = c.getSharedPreferences(AUTH_PREFS, 0);
  boolean l2 = sp.getBoolean("l2_auth:" + pkg, false);
  int l2Uid = sp.getInt("l2_uid:" + pkg, -1);
  boolean l3 = sp.getBoolean("l3_opt_in:" + pkg, false);
  int l3Uid = sp.getInt("l3_uid:" + pkg, -1);
  int repUid = sp.getInt("bg_epochs_uid:" + pkg, -1);
  int repeats = sp.getStringSet("bg_epochs:" + pkg, Collections.emptySet()).size();
  // Clear stale identity-bound auth or repeat epochs if UID changed.
  SharedPreferences.Editor ed = null;
  if (l2 && l2Uid != currentUid) { ed = (ed == null ? sp.edit() : ed).remove("l2_auth:" + pkg).remove("l2_uid:" + pkg); }
  if (l3 && l3Uid != currentUid) { ed = (ed == null ? sp.edit() : ed).remove("l3_opt_in:" + pkg).remove("l3_uid:" + pkg); }
  if (repeats > 0 && repUid != currentUid) { ed = (ed == null ? sp.edit() : ed).remove("bg_epochs:" + pkg).remove("bg_epochs_uid:" + pkg); }
  if (ed != null) ed.commit();
  return AppControlEngine.reconcileAuthForUid(
   new AppControlEngine.AppAuth(l2, l2Uid, l3, l3Uid, repeats), repUid, currentUid
  );
 }

 static boolean isSafePackageName(String pkg) {
  return AppControlEngine.isSafePackageName(pkg);
 }

 static String bucketName(String raw) {
  if (raw == null) return "unknown";
  String s = raw.trim().toLowerCase(Locale.US);
  if (s.equals("5") || s.contains("exempted")) return "exempted";
  if (s.equals("10") || s.contains("active")) return "active";
  if (s.equals("20") || s.contains("working_set")) return "working_set";
  if (s.equals("30") || s.contains("frequent")) return "frequent";
  if (s.equals("40") || s.contains("rare")) return "rare";
  if (s.equals("45") || s.contains("restricted")) return "restricted";
  return "unknown";
 }

 /** Cached informational bucket read (NOT for pre/post mutation checks). */
 static String getStandbyBucket(Context c, String pkg) {
  if (!isSafePackageName(pkg) || !ShizukuBridge.hasShizukuPermission(c)) return "unknown";
  ShizukuBridge.CmdResult r = ShizukuBridge.exec(c, new String[]{"am", "get-standby-bucket", pkg}, false, false);
  return r.ok ? bucketName(r.output) : "unknown";
 }

 /** Uncached live bucket read bypassing CommandCache (required before/after all writes & rollbacks). */
 static String getStandbyBucketFresh(Context c, String pkg) {
  if (!isSafePackageName(pkg) || !ShizukuBridge.hasShizukuPermission(c)) return "unknown";
  ShizukuBridge.CmdResult r = ShizukuBridge.exec(c, new String[]{"am", "get-standby-bucket", pkg}, false, true);
  return r.ok ? bucketName(r.output) : "unknown";
 }

 /** Resolves single-app UID metadata safely; returns -1 if missing/shared/system/isolated. */
 static int resolveSingleAppUid(Context c, String pkg) {
  if (!isSafePackageName(pkg)) return -1;
  try {
   PackageManager pm = c.getPackageManager();
   PackageInfo info = pm.getPackageInfo(pkg, 0);
   if (info.applicationInfo == null || info.sharedUserId != null) return -1;
   int uid = info.applicationInfo.uid;
   if (!AppControlEngine.isValidAppUid(uid)) return -1;
   String[] pkgs = pm.getPackagesForUid(uid);
   if (pkgs == null || pkgs.length != 1 || !pkg.equals(pkgs[0])) return -1;
   return uid;
  } catch (Exception unavailable) {
   return -1;
  }
 }

 static AppControlEngine.RuntimeProtected collectRuntimeProtected(Context c) {
  if (c == null) return AppControlEngine.RuntimeProtected.unknown();
  long now = System.currentTimeMillis();
  boolean audioKnown = false;
  boolean inCall = false;
  boolean mediaActive = false;
  HashSet<String> a11y = new HashSet<>();
  HashSet<String> vpn = new HashSet<>();
  HashSet<String> admins = new HashSet<>();
  String ime = "";
  String launcher = "";
  String dialer = "";
  String sms = "";
  try {
   AudioManager am = c.getSystemService(AudioManager.class);
   if (am != null) {
    int mode = am.getMode();
    inCall = (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE);
    mediaActive = am.isMusicActive();
    audioKnown = true;
   }
  } catch (RuntimeException ignored) {
   audioKnown = false;
  }
  try {
   AccessibilityManager acm = c.getSystemService(AccessibilityManager.class);
   if (acm != null) {
    List<AccessibilityServiceInfo> list = acm.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
    if (list != null) {
     for (AccessibilityServiceInfo info : list) {
      if (info != null && info.getResolveInfo() != null && info.getResolveInfo().serviceInfo != null) {
       a11y.add(info.getResolveInfo().serviceInfo.packageName);
      }
     }
    }
   }
  } catch (Exception ignored) {}
  try {
   String rawIme = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
   if (rawIme != null && rawIme.contains("/")) ime = rawIme.substring(0, rawIme.indexOf('/'));
  } catch (Exception ignored) {}
  try {
   PackageManager pm = c.getPackageManager();
   Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
   ResolveInfo ri = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
   if (ri != null && ri.activityInfo != null) launcher = ri.activityInfo.packageName;
   // Flag apps holding BIND_VPN_SERVICE permission as VPN apps for protection.
   List<ResolveInfo> vpnSvcs = pm.queryIntentServices(new Intent("android.net.VpnService"), 0);
   if (vpnSvcs != null) {
    for (ResolveInfo vi : vpnSvcs) {
     if (vi != null && vi.serviceInfo != null) vpn.add(vi.serviceInfo.packageName);
    }
   }
  } catch (Exception ignored) {}
  try {
   DevicePolicyManager dpm = c.getSystemService(DevicePolicyManager.class);
   if (dpm != null) {
    List<ComponentName> active = dpm.getActiveAdmins();
    if (active != null) {
     for (ComponentName cn : active) if (cn != null) admins.add(cn.getPackageName());
    }
   }
  } catch (Exception ignored) {}
  try {
   TelecomManager tm = c.getSystemService(TelecomManager.class);
   if (tm != null && tm.getDefaultDialerPackage() != null) dialer = tm.getDefaultDialerPackage();
  } catch (Exception ignored) {}
  try {
   String s = Telephony.Sms.getDefaultSmsPackage(c);
   if (s != null) sms = s;
  } catch (Exception ignored) {}
  boolean recentAvail = false;
  String activeFg = "";
  long bestFgTs = 0L;
  HashSet<String> recent = new HashSet<>();
  try {
   if (TipsEngine.hasUsageStats(c)) {
    android.app.usage.UsageStatsManager usm = c.getSystemService(android.app.usage.UsageStatsManager.class);
    if (usm != null && now > AppControlEngine.RECENT_APP_WINDOW_MS) {
     long start = now - AppControlEngine.RECENT_APP_WINDOW_MS;
     long fgCutoff = now - 2L * 60_000L;
     List<android.app.usage.UsageStats> stats = usm.queryUsageStats(
      android.app.usage.UsageStatsManager.INTERVAL_BEST, start, now
     );
     if (stats != null && !stats.isEmpty()) {
      recentAvail = true;
      for (android.app.usage.UsageStats us : stats) {
       if (us == null || us.getPackageName() == null) continue;
       long lastUsed = us.getLastTimeUsed();
       if (lastUsed >= start) {
        recent.add(us.getPackageName());
        if (lastUsed >= fgCutoff && lastUsed >= bestFgTs) {
         bestFgTs = lastUsed;
         activeFg = us.getPackageName();
        }
       }
      }
     }
    }
   }
  } catch (RuntimeException ignored) {
   recentAvail = false;
   recent.clear();
   activeFg = "";
  }
  boolean navGuardActive = Saver.isNavigationGuardActive(c, now);
  return new AppControlEngine.RuntimeProtected(
   inCall, mediaActive, activeFg, Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
   a11y, vpn, ime, launcher, admins, dialer, sms, recent,
   recentAvail, audioKnown, navGuardActive
  );
 }

 static AppControlEngine.OwnershipRecord loadOwnership(Context c, String pkg) {
  if (!isSafePackageName(pkg)) return null;
  String raw = c.getSharedPreferences(OWN_PREFS, 0).getString(pkg, null);
  return AppControlEngine.OwnershipRecord.decode(raw);
 }

 static List<AppControlEngine.OwnershipRecord> loadAllOwnership(Context c) {
  ArrayList<AppControlEngine.OwnershipRecord> out = new ArrayList<>();
  for (Map.Entry<String, ?> e : c.getSharedPreferences(OWN_PREFS, 0).getAll().entrySet()) {
   if (e.getValue() instanceof String) {
    AppControlEngine.OwnershipRecord rec = AppControlEngine.OwnershipRecord.decode((String) e.getValue());
    if (rec != null) out.add(rec);
   }
  }
  return out;
 }

 static boolean hasPendingOwnership(Context c) {
  for (AppControlEngine.OwnershipRecord r : loadAllOwnership(c)) {
   if (AppControlEngine.OWN_PENDING_WRITE.equals(r.state)
       || AppControlEngine.OWN_PENDING_ROLLBACK.equals(r.state)
       || AppControlEngine.OWN_ROLLBACK_FAILED.equals(r.state)) return true;
  }
  return false;
 }

 private static AppControlEngine.MutationCoordinator newCoordinator(Context c) {
  final Context app = c.getApplicationContext();
  return new AppControlEngine.MutationCoordinator(new AppControlEngine.MutationBackend() {
   public int resolveCurrentUid(String pkg) {
    return resolveSingleAppUid(app, pkg);
   }

   public String readBucketFresh(String pkg) {
    return getStandbyBucketFresh(app, pkg);
   }

   public boolean writeBucket(String pkg, String bucketArg) {
    if (!ShizukuBridge.hasShizukuPermission(app)) return false;
    return ShizukuBridge.exec(app, new String[]{"am", "set-standby-bucket", pkg, bucketArg}, false, true).ok;
   }

   public boolean persistOwnership(AppControlEngine.OwnershipRecord rec) {
    if (rec == null || !isSafePackageName(rec.pkg)) return false;
    return app.getSharedPreferences(OWN_PREFS, 0).edit().putString(rec.pkg, rec.encode()).commit();
   }

   public boolean removeOwnership(String pkg) {
    return app.getSharedPreferences(OWN_PREFS, 0).edit().remove(pkg).commit();
   }

   public AppControlEngine.OwnershipRecord loadOwnership(String pkg) {
    return AppController.loadOwnership(app, pkg);
   }

   public List<AppControlEngine.OwnershipRecord> loadAllOwnership() {
    return AppController.loadAllOwnership(app);
   }

   public boolean isEmergencyStop() {
    return Main.prefs(app).getBoolean("autopilot_stop", false);
   }

   public long nowMs() {
    return System.currentTimeMillis();
   }

   public AppControlEngine.GateResult recheckGate(AppControlEngine.GateInput in, String liveFreshBucket) {
    // Reacquire ALL live identity, charging/boundary, verified evidence, gen/epoch,
    // policies, whitelist, auth, and runtime protections immediately before mutation.
    int freshUid = resolveSingleAppUid(app, in.pkg);
    boolean uidOk = AppControlEngine.isValidAppUid(freshUid);
    BatteryInfo.Snapshot freshSnap = BatteryInfo.read(app);
    boolean freshCharging = freshSnap.isChargingOrFull();
    boolean freshBoundary = Saver.isChargingBoundaryActive();
    long freshGen = Saver.evidenceGeneration();
    long freshSnapWallMs = Saver.evidenceSnapshotWallMs();
    BatteryStatsParser.Report freshStats = Saver.getVerifiedDeltaForApp(in.pkg);
    BatteryStatsParser.AppDrain freshDrain = null;
    if (freshStats != null) {
     for (BatteryStatsParser.AppDrain d : freshStats.topApps) {
      if (in.pkg.equals(d.label)) { freshDrain = d; break; }
     }
    }
    AppControlEngine.GateInput live = new AppControlEngine.GateInput(
     in.pkg, in.requestedLevel, isEmergencyStop() || in.emergencyStop,
     freshCharging, freshBoundary,
     freshUid, !uidOk, !uidOk,
     uidOk ? UidResolver.KIND_APP : UidResolver.KIND_UNKNOWN,
     uidOk ? 1 : 0,
     freshStats, freshDrain, freshSnapWallMs, System.currentTimeMillis(), in.maxEvidenceAgeMs,
     in.repeatReviewFlag, getAppAuth(app, in.pkg, freshUid),
     getAllPolicies(app), getUserAddedWhitelist(app), getUserRemovedWhitelist(app),
     collectRuntimeProtected(app), in.expectedBucket, liveFreshBucket,
     in.ownsExistingL2, in.reasonSummary,
     in.expectedUid > 0 ? in.expectedUid : in.currentUid,
     in.expectedEpoch, in.expectedEvidenceGen, freshGen, true
    );
    return AppControlEngine.evaluateGate(live);
   }

   public void onRecoveredApplied(AppControlEngine.OwnershipRecord rec) {
    if (rec == null) return;
    int legacyLevel = AppControlEngine.toLegacyActionLevel(rec.level);
    if (legacyLevel <= 0) return;
    Store.get(app).upsertAiAction(new AdaptiveAi.ActionRecord(
     rec.pkg, legacyLevel, rec.prevBucket, -1, rec.updatedAt, -1,
     AdaptiveAi.STATUS_ACTIVE, 0, rec.reason
    ));
   }

   public void onLog(String action, boolean ok, String detail) {
    DiagLog.record(app, "appctl", action, ok, ok ? 0 : -1, detail);
   }
  });
 }

 private static void recordDecision(Context c, String pkg, int uid, String actionType,
                                    String prevState, String newState, String code, boolean verified) {
  if (c == null) return;
  try {
   long now = System.currentTimeMillis();
   String cleanCode = FeedbackEngine.sanitizeReasonCode(code);
   if (cleanCode.isEmpty()) cleanCode = FeedbackEngine.ACTION_NON_INTERVENTION.equals(actionType) ? "observe_only" : "other";
   String key = FeedbackEngine.buildEventKey(pkg == null ? "" : pkg, uid, now, actionType, cleanCode + ":" + (now % 1000L));
   Store.get(c.getApplicationContext()).insertAutopilotEvent(new FeedbackEngine.ActionEvent(
    key, now, pkg == null ? "" : pkg, uid, actionType,
    prevState == null ? "" : prevState, newState == null ? "" : newState,
    cleanCode, verified ? "high" : "insufficient",
    "", cleanCode,
    FeedbackEngine.ACTION_APPLY.equals(actionType) ? FeedbackEngine.OUTCOME_PENDING
     : (FeedbackEngine.ACTION_UNDO.equals(actionType) || FeedbackEngine.ACTION_ROLLBACK.equals(actionType) ? FeedbackEngine.OUTCOME_ROLLED_BACK
     : FeedbackEngine.OUTCOME_UNKNOWN),
    FeedbackEngine.ACTION_ROLLBACK.equals(actionType) ? FeedbackEngine.RB_DONE : FeedbackEngine.RB_NONE,
    cleanCode, verified
   ));
  } catch (RuntimeException ignored) {}
 }

 /** Strict Phase 3D apply entrypoint using full GateInput, fresh reads, and pre-write ownership. */
 static AppControlEngine.MutationOutcome applyControlled(Context c, AppControlEngine.GateInput in, String expectedBucket) {
  synchronized (MUTATION_LOCK) {
   AppControlEngine.MutationOutcome out = newCoordinator(c).apply(in, expectedBucket);
   String pkg = in != null ? in.pkg : "";
   int uid = (out.record != null && out.record.uid > 0) ? out.record.uid : (in != null ? in.currentUid : -1);
   String prev = out.record != null ? out.record.prevBucket : (expectedBucket != null ? expectedBucket : "");
   String target = out.record != null ? out.record.targetBucket : "";
   if (out.ok) {
    if (in != null && in.requestedLevel <= AppControlEngine.LEVEL_RECOMMEND) {
     recordDecision(c, pkg, uid, FeedbackEngine.ACTION_NON_INTERVENTION, prev, prev, out.code, true);
    }
    // Note: callers (Main.runAdaptiveAiPlan / Preview L2 / Preview L3) also insert detailed ACTION_APPLY rows.
   } else {
    boolean isFail = "ownership_persist_failed".equals(out.code) || "write_failed".equals(out.code)
     || "verify_failed".equals(out.code) || "verify_pending".equals(out.code);
    recordDecision(c, pkg, uid, isFail ? FeedbackEngine.ACTION_FAIL : FeedbackEngine.ACTION_SKIP,
     prev, target, out.code, false);
   }
   return out;
  }
 }

 /**
  * Legacy-signature helper (legacy level 1 = rare/L2, 2 = restricted/L3).
  * Enforces fresh cache-bypassed reads, single-app UID identity, runtime protections,
  * emergency stop, charging check, pre-write ownership persistence, and explicit auth.
  */
 static boolean restrictApp(Context c, String pkg, int level, String expected) {
  if (level != 1 && level != 2) return false;
  int controlLevel = AppControlEngine.fromLegacyActionLevel(level);
  int uid = resolveSingleAppUid(c, pkg);
  if (!AppControlEngine.isValidAppUid(uid)) return false;
  BatteryInfo.Snapshot snap = BatteryInfo.read(c);
  if (snap.isChargingOrFull()) return false;
  long gen = Saver.evidenceGeneration();
  String epoch = Saver.evidenceEpoch();
  BatteryStatsParser.Report stats = Saver.getVerifiedDeltaForApp(pkg);
  BatteryStatsParser.AppDrain ad = null;
  if (stats != null) {
   for (BatteryStatsParser.AppDrain d : stats.topApps) {
    if (pkg.equals(d.label)) { ad = d; break; }
   }
  }
  long snapWall = Saver.evidenceSnapshotWallMs();
  AppControlEngine.GateInput in = new AppControlEngine.GateInput(
   pkg, controlLevel, Main.prefs(c).getBoolean("autopilot_stop", false),
   snap.isChargingOrFull(), Saver.isChargingBoundaryActive(),
   uid, false, false, UidResolver.KIND_APP, 1,
   stats, ad, snapWall, System.currentTimeMillis(), EvidenceValidator.MAX_EVIDENCE_AGE_MS,
   false, getAppAuth(c, pkg, uid),
   getAllPolicies(c), getUserAddedWhitelist(c), getUserRemovedWhitelist(c),
   collectRuntimeProtected(c), expected, null, false, "",
   uid, epoch, gen, gen, true
  );
  return applyControlled(c, in, expected).ok;
 }

 /**
  * Safe rollback/restore using fresh cache-bypassed reads, persisted UID verification,
  * and manual-override protection. Never synthesizes ownership from current UID for
  * legacy records without persisted ownership proof.
  */
 static boolean restoreApp(Context c, String pkg, String prevBucket, int level) {
  if (!isSafePackageName(pkg) || !AppControlEngine.isReversibleSourceBucket(prevBucket)) return false;
  synchronized (MUTATION_LOCK) {
   AppControlEngine.OwnershipRecord existing = loadOwnership(c, pkg);
   if (existing == null || !AppControlEngine.isValidAppUid(existing.uid)) {
    DiagLog.record(c.getApplicationContext(), "appctl", "restore_deny " + pkg, false, -1, "no_verified_ownership");
    recordDecision(c, pkg, -1, FeedbackEngine.ACTION_SKIP, "", prevBucket, "no_baseline", false);
    return false;
   }
   AppControlEngine.MutationOutcome rb = newCoordinator(c).rollback(pkg, "restore");
   if (!rb.ok) {
    String aType = "manual_conflict".equals(rb.code) ? FeedbackEngine.ACTION_MANUAL_CONFLICT
     : ("identity_mismatch".equals(rb.code) ? FeedbackEngine.ACTION_IDENTITY_MISMATCH : FeedbackEngine.ACTION_FAIL);
    recordDecision(c, pkg, existing.uid, aType, existing.targetBucket, prevBucket, rb.code, false);
   }
   return rb.ok;
  }
 }

 /** Recovers pending writes and rollbacks after process death (call off UI thread). */
 static AppControlEngine.RecoveryReport recoverPending(Context c) {
  if (!ShizukuBridge.hasShizukuPermission(c) || !hasPendingOwnership(c)) {
   return new AppControlEngine.RecoveryReport(0, 0, 0, 0, 0, 0);
  }
  synchronized (MUTATION_LOCK) {
   return newCoordinator(c).recoverPending();
  }
 }

 static boolean hasAnyOwnership(Context c) {
  return AppControlEngine.hasActiveOrPending(loadAllOwnership(c));
 }

 static boolean hasActiveLease(Context c) {
  for (AppControlEngine.OwnershipRecord r : loadAllOwnership(c)) {
   if (r != null && AppControlEngine.OWN_APPLIED.equals(r.state)) return true;
  }
  return false;
 }

 /** True when global Emergency Stop, L0 Observe-only, or explicit Saver stop disables active leases. */
 static boolean isAutoControlDisabled(Context c) {
  SharedPreferences p = Main.prefs(c);
  if (p.getBoolean("autopilot_stop", false)) return true;
  if (p.getInt("autopilot_level", AutopilotEngine.LEVEL_RECOMMEND) == AppControlEngine.LEVEL_OBSERVE) return true;
  return Saver.state(c).getBoolean("stop", false);
 }

 /**
  * Reconciles active bounded leases off the UI thread.
  * Restores ONLY owned unchanged apps when disabled/stopped, expired, protected/recent/active,
  * or authorization revoked. Fails closed (defers, keeping ownership) if Shizuku permission is gone.
  */
 static AppControlEngine.RecoveryReport reconcileActiveLeases(Context c) {
  if (!hasActiveLease(c)) {
   return new AppControlEngine.RecoveryReport(0, 0, 0, 0, 0, 0);
  }
  final Context app = c.getApplicationContext();
  final boolean shzOk = ShizukuBridge.hasShizukuPermission(app);
  if (!shzOk) {
   DiagLog.record(app, "appctl", "lease_defer_all", false, -1, "shizuku_permission_missing");
   return new AppControlEngine.RecoveryReport(0, 0, 0, 0, 0, loadAllOwnership(app).size());
  }
  synchronized (MUTATION_LOCK) {
   final Map<String, String> policies = getAllPolicies(app);
   final Set<String> added = getUserAddedWhitelist(app);
   final Set<String> removed = getUserRemovedWhitelist(app);
   final AppControlEngine.RuntimeProtected rt = collectRuntimeProtected(app);
   return newCoordinator(app).reconcileLeases(new AppControlEngine.LeasePolicy() {
    public boolean isAutoControlDisabled() {
     return AppController.isAutoControlDisabled(app);
    }

    public boolean isPermissionAvailable() {
     return ShizukuBridge.hasShizukuPermission(app);
    }

    public String restoreReasonIfInvalid(AppControlEngine.OwnershipRecord rec, long nowMs) {
     AppControlEngine.ProtectionResult pr = AppControlEngine.checkProtection(rec.pkg, policies, added, removed, rt);
     if (pr.isProtected) return "protected:" + pr.code;
     AppControlEngine.AppAuth auth = getAppAuth(app, rec.pkg, rec.uid);
     if (rec.level == AppControlEngine.LEVEL_RARE && (!auth.l2Authorized || auth.l2BoundUid != rec.uid)) {
      return "auth_revoked";
     }
     if (rec.level == AppControlEngine.LEVEL_RESTRICTED && (!auth.l3OptIn || auth.l3BoundUid != rec.uid)) {
      return "auth_revoked";
     }
     return "";
    }

    public void onLeaseRestored(AppControlEngine.OwnershipRecord rec, String reason, long nowMs) {
     try {
      Store store = Store.get(app);
      Map<String, AdaptiveAi.ActionRecord> actions = store.loadAiActions();
      AdaptiveAi.ActionRecord act = actions != null ? actions.get(rec.pkg) : null;
      if (act != null && AdaptiveAi.STATUS_ACTIVE.equals(act.status)) {
       store.upsertAiAction(new AdaptiveAi.ActionRecord(
        act.pkg, act.level, act.prevBucket, act.beforeRate, act.appliedAt,
        act.afterRate, AdaptiveAi.STATUS_ROLLED_BACK, 0,
        Lang.pick("Lease restored (" + reason + ")", "تم استرجاع القيد (" + reason + ")"),
        act.beforeMahHr, act.beforeWlMinHr
       ));
      }
      String ek = FeedbackEngine.buildEventKey(rec.pkg, rec.uid, rec.updatedAt, FeedbackEngine.ACTION_ROLLBACK, reason + ":" + (nowMs / 1000L));
      store.insertAutopilotEvent(new FeedbackEngine.ActionEvent(
       ek, nowMs, rec.pkg, rec.uid, FeedbackEngine.ACTION_ROLLBACK,
       rec.targetBucket, rec.prevBucket, reason, "high",
       Lang.pick("Restore original bucket", "استرجاع الحالة الأصلية"),
       Lang.pick("Restored and verified fresh", "تم الاسترجاع والتحقق المباشر"),
       FeedbackEngine.OUTCOME_ROLLED_BACK, FeedbackEngine.RB_DONE, reason, true
      ));
     } catch (RuntimeException ignored) {}
    }
   });
  }
 }

 /** Activates Emergency Stop and restores all owned unchanged leases (call off UI thread). */
 static AppControlEngine.RecoveryReport disableAndRestoreOwned(Context c) {
  Main.prefs(c).edit().putBoolean("autopilot_stop", true).commit();
  Saver.resetEvidence(c);
  return reconcileActiveLeases(c);
 }

 /** Compact EN/AR summary of active bounded leases for the AI dashboard. */
 static String activeLeaseSummary(Context c, long nowMs) {
  List<AppControlEngine.OwnershipRecord> all = loadAllOwnership(c);
  if (all.isEmpty()) return "";
  StringBuilder sb = new StringBuilder();
  int shown = 0;
  for (AppControlEngine.OwnershipRecord r : all) {
   if (r == null) continue;
   if (shown > 0) sb.append('\n');
   long remMin = AppControlEngine.leaseRemainingMin(r, nowMs);
   String remTxt = remMin < 0 ? Lang.pick("legacy/no expiry", "قديم/بلا مهلة")
    : (remMin == 0 ? Lang.pick("expired — pending restore", "منتهي — بانتظار الاسترجاع")
    : (remMin + Lang.pick(" min left", " د متبقية")));
   String lvl = r.level == AppControlEngine.LEVEL_RESTRICTED ? "L3" : (r.level == AppControlEngine.LEVEL_RARE ? "L2" : ("L" + r.level));
   sb.append("• ").append(r.pkg).append(" [").append(lvl).append("] ")
     .append(r.prevBucket).append(" → ").append(r.targetBucket)
     .append(" • ").append(r.state).append(" • ").append(remTxt);
   shown++;
   if (shown >= 6) {
    if (all.size() > shown) sb.append('\n').append("• +").append(all.size() - shown).append(Lang.pick(" more", " أخرى"));
    break;
   }
  }
  return sb.toString();
 }

 static Intent appInfoIntent(String pkg) {
  return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
 }
}
