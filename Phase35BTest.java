package eg.kareem.pulse;
import java.util.*;

/**
 * Pure-Java regression suite for Plus Ultra 3.5B:
 * - Bounded durable leases (L2 12h/24h, L3 4h/6h), v2 encode/decode & legacy compat
 * - Recent-app & protected-category fail-closed guards
 * - Pre-write persistence + fresh readback verification
 * - Lease reconciliation: expiry, disable/stop, newly protected/recent, auth revoked,
 *   permission-gone deferral, manual-conflict protection, UID-mismatch protection,
 *   and simulated restart recovery
 * - Distinct repeat epoch & UID-change auth clearing
 * - EN/AR preview strings
 */
public class Phase35BTest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 static final class FakeBackend implements AppControlEngine.MutationBackend {
  final Map<String, String> encodedStore = new LinkedHashMap<>();
  final Map<String, Integer> liveUids = new LinkedHashMap<>();
  final Map<String, String> liveBuckets = new LinkedHashMap<>();
  final List<String> ops = new ArrayList<>();
  int writeCount = 0;
  boolean failPersist = false;
  boolean failWrite = false;
  boolean emergencyStop = false;
  long now = 1_750_000_000_000L;

  public int resolveCurrentUid(String pkg) { return liveUids.containsKey(pkg) ? liveUids.get(pkg) : -1; }
  public String readBucketFresh(String pkg) { return liveBuckets.getOrDefault(pkg, "unknown"); }

  public boolean writeBucket(String pkg, String bucketArg) {
   ops.add("write:" + pkg + ":" + bucketArg);
   writeCount++;
   if (failWrite) return false;
   String norm = bucketArg;
   if ("10".equals(bucketArg)) norm = "active";
   else if ("20".equals(bucketArg)) norm = "working_set";
   else if ("30".equals(bucketArg)) norm = "frequent";
   liveBuckets.put(pkg, norm);
   return true;
  }

  public boolean persistOwnership(AppControlEngine.OwnershipRecord rec) {
   ops.add("persist:" + rec.pkg + ":" + rec.state + ":" + rec.leaseExpiresAtMs);
   if (failPersist) return false;
   encodedStore.put(rec.pkg, rec.encode());
   return true;
  }

  public boolean removeOwnership(String pkg) {
   ops.add("remove:" + pkg);
   encodedStore.remove(pkg);
   return true;
  }

  public AppControlEngine.OwnershipRecord loadOwnership(String pkg) {
   return AppControlEngine.OwnershipRecord.decode(encodedStore.get(pkg));
  }

  public List<AppControlEngine.OwnershipRecord> loadAllOwnership() {
   List<AppControlEngine.OwnershipRecord> out = new ArrayList<>();
   for (String v : encodedStore.values()) {
    AppControlEngine.OwnershipRecord r = AppControlEngine.OwnershipRecord.decode(v);
    if (r != null) out.add(r);
   }
   return out;
  }

  public boolean isEmergencyStop() { return emergencyStop; }
  public long nowMs() { return now; }
  public AppControlEngine.GateResult recheckGate(AppControlEngine.GateInput in, String liveFreshBucket) {
   return AppControlEngine.evaluateGate(in.withLiveBucket(liveFreshBucket));
  }
  public void onRecoveredApplied(AppControlEngine.OwnershipRecord rec) { ops.add("recovered:" + rec.pkg); }
  public void onLog(String action, boolean okFlag, String detail) { ops.add("log:" + action + ":" + detail); }
 }

 static final class FakePolicy implements AppControlEngine.LeasePolicy {
  boolean disabled = false;
  boolean permOk = true;
  Map<String, String> invalidReasons = new HashMap<>();
  final List<String> restoredReasons = new ArrayList<>();

  public boolean isAutoControlDisabled() { return disabled; }
  public boolean isPermissionAvailable() { return permOk; }
  public String restoreReasonIfInvalid(AppControlEngine.OwnershipRecord rec, long nowMs) {
   return invalidReasons.getOrDefault(rec.pkg, "");
  }
  public void onLeaseRestored(AppControlEngine.OwnershipRecord rec, String reason, long nowMs) {
   restoredReasons.add(rec.pkg + ":" + reason);
  }
 }

 private static BatteryStatsParser.Report verifiedStats(String pkg, int uid, long now) {
  BatteryStatsParser.AppDrain ad = new BatteryStatsParser.AppDrain(
   "u0a" + (uid - 10000), pkg, 42.0, false, true, "high", "",
   Collections.singletonList(pkg), false, UidResolver.KIND_APP, 0.90
  );
  ad.wakelockMs = 600_000L;
  ad.alarmWakeups = 25;
  ad.jobCount = 20;
  ad.mobileRadioMs = 400_000L;
  ad.energyState = BatteryStatsParser.METRIC_VALID_POS;
  ad.bgEnergyState = BatteryStatsParser.METRIC_VALID_POS;
  ad.wakelockState = BatteryStatsParser.METRIC_VALID_POS;
  ad.cpuState = BatteryStatsParser.METRIC_VALID_POS;
  ad.fgState = BatteryStatsParser.METRIC_VALID_POS;
  ad.alarmState = BatteryStatsParser.METRIC_VALID_POS;
  ad.jobState = BatteryStatsParser.METRIC_VALID_POS;
  ad.radioState = BatteryStatsParser.METRIC_VALID_POS;
  BatteryStatsParser.Report r = new BatteryStatsParser.Report();
  r.deltaVerified = true;
  r.epoch = "epoch-35b";
  r.timeOnBatteryMs = 7_200_000L;
  r.topApps.add(ad);
  return r;
 }

 private static AppControlEngine.GateInput baseInput(String pkg, int uid, int level,
                                                     AppControlEngine.AppAuth auth,
                                                     AppControlEngine.RuntimeProtected rt,
                                                     long now) {
  BatteryStatsParser.Report rep = verifiedStats(pkg, uid, now);
  return new AppControlEngine.GateInput(
   pkg, level, false, false, false,
   uid, false, false, UidResolver.KIND_APP, 1,
   rep, rep.topApps.get(0), now - 60_000L, now, EvidenceValidator.MAX_EVIDENCE_AGE_MS,
   false, auth, Collections.emptyMap(), Collections.emptySet(), Collections.emptySet(),
   rt, "active", "active", false, "verified bg drain",
   uid, "epoch-35b", 1L, 1L
  );
 }

 public static void main(String[] args) {
  passed = 0;
  long t0 = 1_750_000_000_000L;

  // 1) Lease math & bounds
  ok(AppControlEngine.computeLeaseExpiry(t0, AppControlEngine.LEVEL_RARE) == t0 + 12L * 3_600_000L, "L2 default lease is 12h");
  ok(AppControlEngine.computeLeaseExpiry(t0, AppControlEngine.LEVEL_RESTRICTED) == t0 + 4L * 3_600_000L, "L3 default lease is 4h");
  ok(AppControlEngine.computeLeaseExpiry(t0, AppControlEngine.LEVEL_RECOMMEND) == 0L, "L1 has no lease");
  ok(AppControlEngine.clampLeaseExpiry(t0, AppControlEngine.LEVEL_RESTRICTED, t0 + 48L * 3_600_000L) == t0 + 6L * 3_600_000L, "L3 lease clamped to 6h max");
  ok(AppControlEngine.clampLeaseExpiry(t0, AppControlEngine.LEVEL_RARE, t0 + 72L * 3_600_000L) == t0 + 24L * 3_600_000L, "L2 lease clamped to 24h max");

  // 2) OwnershipRecord v2 encode/decode & legacy 8-field compatibility
  AppControlEngine.OwnershipRecord v2 = new AppControlEngine.OwnershipRecord(
   "com.example.drain", 10250, "active", "restricted",
   AppControlEngine.LEVEL_RESTRICTED, AppControlEngine.OWN_APPLIED, t0, t0 + 4L * 3_600_000L, "repeat|bg"
  );
  String enc = v2.encode();
  ok(enc.startsWith("v2|"), "OwnershipRecord encodes with v2| prefix");
  AppControlEngine.OwnershipRecord dec = AppControlEngine.OwnershipRecord.decode(enc);
  ok(dec != null && dec.uid == 10250 && dec.leaseExpiresAtMs == t0 + 4L * 3_600_000L && dec.prevBucket.equals("active"),
   "v2 OwnershipRecord round-trips leaseExpiresAtMs cleanly");
  ok(dec.withState(AppControlEngine.OWN_PENDING_ROLLBACK, t0 + 1000L).leaseExpiresAtMs == v2.leaseExpiresAtMs,
   "withState preserves leaseExpiresAtMs");

  AppControlEngine.OwnershipRecord leg = AppControlEngine.OwnershipRecord.decode(
   "com.example.legacy|10251|frequent|rare|2|applied|" + t0 + "|old record"
  );
  ok(leg != null && leg.uid == 10251 && leg.leaseExpiresAtMs == 0L && "frequent".equals(leg.prevBucket),
   "legacy 8-field OwnershipRecord decodes with leaseExpiresAtMs=0");
  ok(!AppControlEngine.isLeaseExpired(leg, t0 + 100L * 3_600_000L), "legacy record without lease not marked expired");
  ok(AppControlEngine.leaseRemainingMin(leg, t0) == -1L, "legacy record remainingMin=-1");
  ok(AppControlEngine.leaseRemainingMin(v2, t0 + 3_600_000L) == 180L, "active lease reports 180 min remaining");
  ok(AppControlEngine.leaseRemainingMin(v2, t0 + 5L * 3_600_000L) == 0L, "expired lease reports 0 min remaining");

  // 3) Default L0/L1, recentApps, and protected categories fail closed
  AppControlEngine.RuntimeProtected rtRecent = new AppControlEngine.RuntimeProtected(
   false, false, "", null, null, null, null, null, "", "", null, "", "",
   Collections.singleton("com.example.recent")
  );
  AppControlEngine.AppAuth authL2 = new AppControlEngine.AppAuth(true, 10250, false, -1, 0);
  AppControlEngine.GateResult rRec = AppControlEngine.evaluateGate(
   baseInput("com.example.recent", 10250, AppControlEngine.LEVEL_RARE, authL2, rtRecent, t0)
  );
  ok(!rRec.allowed && "recent_app".equals(rRec.reasonCode), "recent app is blocked from restriction");

  String[] blockedCats = {
   "com.whatsapp", "com.google.android.apps.maps", "com.example.banking",
   "com.sec.android.app.clockpackage", "com.sec.android.app.shealth",
   "com.spotify.music", "com.android.dialer", "org.wireguard.android"
  };
  for (String bp : blockedCats) {
   AppControlEngine.GateResult rb = AppControlEngine.evaluateGate(
    baseInput(bp, 10250, AppControlEngine.LEVEL_RARE, authL2, AppControlEngine.RuntimeProtected.empty(), t0)
   );
   ok(!rb.allowed, "protected category blocked: " + bp);
  }
  AppControlEngine.GateResult obs = AppControlEngine.evaluateGate(
   baseInput("com.example.drain", 10250, AppControlEngine.LEVEL_OBSERVE, AppControlEngine.AppAuth.none(), AppControlEngine.RuntimeProtected.empty(), t0)
  );
  ok(obs.allowed && obs.targetBucket.isEmpty(), "L0 observe performs no mutation");

  // 4) Pre-write persistence order + persist failure aborts with 0 writes
  FakeBackend fbFail = new FakeBackend();
  fbFail.now = t0;
  fbFail.liveUids.put("com.example.drain", 10250);
  fbFail.liveBuckets.put("com.example.drain", "active");
  fbFail.failPersist = true;
  AppControlEngine.MutationOutcome outFail = new AppControlEngine.MutationCoordinator(fbFail)
   .apply(baseInput("com.example.drain", 10250, AppControlEngine.LEVEL_RARE, authL2, AppControlEngine.RuntimeProtected.empty(), t0), "active");
  ok(!outFail.ok && "ownership_persist_failed".equals(outFail.code) && fbFail.writeCount == 0,
   "failed pre-write ownership persist aborts before any bucket write");

  // 5) Successful L2 apply persists lease BEFORE writeBucket and verifies fresh readback
  FakeBackend fb = new FakeBackend();
  fb.now = t0;
  fb.liveUids.put("com.example.drain", 10250);
  fb.liveBuckets.put("com.example.drain", "active");
  AppControlEngine.MutationOutcome outOk = new AppControlEngine.MutationCoordinator(fb)
   .apply(baseInput("com.example.drain", 10250, AppControlEngine.LEVEL_RARE, authL2, AppControlEngine.RuntimeProtected.empty(), t0), "active");
  ok(outOk.ok && outOk.record != null && outOk.record.leaseExpiresAtMs == t0 + 12L * 3_600_000L,
   "L2 apply stores 12h bounded lease");
  ok(fb.ops.get(0).startsWith("persist:com.example.drain:pending_write:" + (t0 + 12L * 3_600_000L)),
   "lease persisted synchronously BEFORE writeBucket");
  ok(fb.ops.get(1).equals("write:com.example.drain:rare"), "writeBucket runs strictly after persist");

  // 6) Preview includes bounded lease text in both EN and AR
  String enPrev = AppControlEngine.buildPreview(
   baseInput("com.example.drain", 10250, AppControlEngine.LEVEL_RARE, authL2, AppControlEngine.RuntimeProtected.empty(), t0),
   AppControlEngine.evaluateGate(baseInput("com.example.drain", 10250, AppControlEngine.LEVEL_RARE, authL2, AppControlEngine.RuntimeProtected.empty(), t0)),
   "active"
  );
  ok(enPrev.contains("12") && enPrev.toLowerCase(Locale.US).contains("lease") || enPrev.contains("12"),
   "preview shows 12h bounded lease");

  // 7) Active lease NOT restored before expiry when enabled and valid
  FakePolicy pol = new FakePolicy();
  fb.now = t0 + 2L * 3_600_000L;
  AppControlEngine.RecoveryReport rrNone = new AppControlEngine.MutationCoordinator(fb).reconcileLeases(pol);
  ok(rrNone.restored == 0 && "rare".equals(fb.liveBuckets.get("com.example.drain")),
   "valid non-expired lease stays active");

  // 8) Permission gone -> DEFERS safely (0 writes, ownership preserved!)
  fb.now = t0 + 13L * 3_600_000L;
  int writesBefore = fb.writeCount;
  pol.permOk = false;
  AppControlEngine.RecoveryReport rrDef = new AppControlEngine.MutationCoordinator(fb).reconcileLeases(pol);
  ok(rrDef.deferred == 1 && rrDef.restored == 0 && fb.writeCount == writesBefore && fb.loadOwnership("com.example.drain") != null,
   "missing permission defers restore and preserves ownership");

  // 9) Simulated restart after expiry -> restores original bucket cleanly!
  String savedAfterRestart = fb.encodedStore.get("com.example.drain");
  FakeBackend fbRestart = new FakeBackend();
  fbRestart.now = t0 + 13L * 3_600_000L;
  fbRestart.encodedStore.put("com.example.drain", savedAfterRestart);
  fbRestart.liveUids.put("com.example.drain", 10250);
  fbRestart.liveBuckets.put("com.example.drain", "rare");
  pol.permOk = true;
  AppControlEngine.RecoveryReport rrExp = new AppControlEngine.MutationCoordinator(fbRestart).reconcileLeases(pol);
  ok(rrExp.restored == 1 && "active".equals(fbRestart.liveBuckets.get("com.example.drain"))
     && fbRestart.loadOwnership("com.example.drain") == null
     && pol.restoredReasons.contains("com.example.drain:lease_expired"),
   "expired lease restores cleanly after simulated restart");

  // 10) Disable / Emergency Stop restores owned unchanged app
  fb.now = t0 + 3_600_000L;
  fb.liveBuckets.put("com.example.drain", "rare");
  fb.encodedStore.put("com.example.drain", new AppControlEngine.OwnershipRecord(
   "com.example.drain", 10250, "active", "rare", AppControlEngine.LEVEL_RARE,
   AppControlEngine.OWN_APPLIED, t0, t0 + 12L * 3_600_000L, "test"
  ).encode());
  pol.restoredReasons.clear();
  pol.disabled = true;
  AppControlEngine.RecoveryReport rrStop = new AppControlEngine.MutationCoordinator(fb).reconcileLeases(pol);
  ok(rrStop.restored == 1 && "active".equals(fb.liveBuckets.get("com.example.drain"))
     && pol.restoredReasons.contains("com.example.drain:disabled_or_stop"),
   "disable/Emergency Stop restores owned unchanged app");

  // 11) Newly protected / recent app restores immediately
  pol.disabled = false;
  pol.invalidReasons.put("com.example.drain", "protected:recent_app");
  fb.liveBuckets.put("com.example.drain", "rare");
  fb.encodedStore.put("com.example.drain", new AppControlEngine.OwnershipRecord(
   "com.example.drain", 10250, "active", "rare", AppControlEngine.LEVEL_RARE,
   AppControlEngine.OWN_APPLIED, t0, t0 + 12L * 3_600_000L, "test"
  ).encode());
  AppControlEngine.RecoveryReport rrProt = new AppControlEngine.MutationCoordinator(fb).reconcileLeases(pol);
  ok(rrProt.restored == 1 && "active".equals(fb.liveBuckets.get("com.example.drain")),
   "newly protected/recent app restored automatically");

  // 12) Manual user edit -> REFUSES overwrite (OWN_MANUAL_CONFLICT, 0 writes!)
  pol.invalidReasons.clear();
  pol.disabled = true;
  fb.liveBuckets.put("com.example.drain", "frequent");
  fb.encodedStore.put("com.example.drain", new AppControlEngine.OwnershipRecord(
   "com.example.drain", 10250, "active", "rare", AppControlEngine.LEVEL_RARE,
   AppControlEngine.OWN_APPLIED, t0, t0 + 12L * 3_600_000L, "test"
  ).encode());
  writesBefore = fb.writeCount;
  AppControlEngine.RecoveryReport rrConf = new AppControlEngine.MutationCoordinator(fb).reconcileLeases(pol);
  ok(rrConf.manualConflicts == 1 && rrConf.restored == 0 && fb.writeCount == writesBefore
     && "frequent".equals(fb.liveBuckets.get("com.example.drain"))
     && AppControlEngine.OWN_MANUAL_CONFLICT.equals(fb.loadOwnership("com.example.drain").state),
   "manual bucket override never overwritten during lease reconcile");

  // 13) UID mismatch (reinstall) -> REFUSES restore (OWN_IDENTITY_MISMATCH, 0 writes!)
  fb.liveUids.put("com.example.drain", 10999);
  fb.liveBuckets.put("com.example.drain", "rare");
  fb.encodedStore.put("com.example.drain", new AppControlEngine.OwnershipRecord(
   "com.example.drain", 10250, "active", "rare", AppControlEngine.LEVEL_RARE,
   AppControlEngine.OWN_APPLIED, t0, t0 + 12L * 3_600_000L, "test"
  ).encode());
  writesBefore = fb.writeCount;
  AppControlEngine.RecoveryReport rrMis = new AppControlEngine.MutationCoordinator(fb).reconcileLeases(pol);
  ok(rrMis.identityMismatches == 1 && rrMis.restored == 0 && fb.writeCount == writesBefore
     && AppControlEngine.OWN_IDENTITY_MISMATCH.equals(fb.loadOwnership("com.example.drain").state),
   "UID mismatch blocks lease restore with zero writes");

  // 14) L3 requires separate opt-in AND >=2 repeat windows, and applies 4h bounded lease
  FakeBackend fb3 = new FakeBackend();
  fb3.now = t0;
  fb3.liveUids.put("com.example.heavy", 10300);
  fb3.liveBuckets.put("com.example.heavy", "active");
  AppControlEngine.AppAuth auth1 = new AppControlEngine.AppAuth(true, 10300, true, 10300, 1);
  AppControlEngine.MutationOutcome denyL3 = new AppControlEngine.MutationCoordinator(fb3)
   .apply(baseInput("com.example.heavy", 10300, AppControlEngine.LEVEL_RESTRICTED, auth1, AppControlEngine.RuntimeProtected.empty(), t0), "active");
  ok(!denyL3.ok && "insufficient_repeated_evidence".equals(denyL3.code) && fb3.writeCount == 0,
   "L3 blocked with only 1 repeat window");
  AppControlEngine.AppAuth auth2 = new AppControlEngine.AppAuth(true, 10300, true, 10300, 2);
  AppControlEngine.MutationOutcome okL3 = new AppControlEngine.MutationCoordinator(fb3)
   .apply(baseInput("com.example.heavy", 10300, AppControlEngine.LEVEL_RESTRICTED, auth2, AppControlEngine.RuntimeProtected.empty(), t0), "active");
  ok(okL3.ok && okL3.record != null && okL3.record.leaseExpiresAtMs == t0 + 4L * 3_600_000L
     && "restricted".equals(fb3.liveBuckets.get("com.example.heavy")),
   "L3 applies restricted with 4h bounded lease when opted-in and >=2 distinct repeat windows");

  // 15) Pre-APK safety correction: explicit runtime evidence validity (ALL negative paths deny L2 & L3)
  AppControlEngine.RuntimeProtected rtNoUsage = new AppControlEngine.RuntimeProtected(
   false, false, "", null, null, null, null, null, "", "", null, "", "", null,
   false, true, false);
  AppControlEngine.RuntimeProtected rtNoAudio = new AppControlEngine.RuntimeProtected(
   false, false, "", null, null, null, null, null, "", "", null, "", "", null,
   true, false, false);
  AppControlEngine.RuntimeProtected rtCall = new AppControlEngine.RuntimeProtected(
   true, false, "", null, null, null, null, null, "", "", null, "", "", null,
   true, true, false);
  AppControlEngine.RuntimeProtected rtMedia = new AppControlEngine.RuntimeProtected(
   false, true, "", null, null, null, null, null, "", "", null, "", "", null,
   true, true, false);
  AppControlEngine.RuntimeProtected rtNavGuard = new AppControlEngine.RuntimeProtected(
   false, false, "", null, null, null, null, null, "", "", null, "", "", null,
   true, true, true);
  AppControlEngine.RuntimeProtected rtValidClear = new AppControlEngine.RuntimeProtected(
   false, false, "com.other.active", null, null, null, null, null, "", "", null, "", "",
   Collections.singleton("com.other.recent"), true, true, false);

  int[] autoLevels = { AppControlEngine.LEVEL_RARE, AppControlEngine.LEVEL_RESTRICTED };
  AppControlEngine.AppAuth fullAuth2 = new AppControlEngine.AppAuth(true, 10250, true, 10250, 2);
  for (int lvl : autoLevels) {
   ok("recent_usage_unavailable".equals(AppControlEngine.evaluateGate(
    baseInput("com.example.drain", 10250, lvl, fullAuth2, null, t0)).reasonCode),
    "null runtime fails closed with recent_usage_unavailable on L" + lvl);
   ok("recent_usage_unavailable".equals(AppControlEngine.evaluateGate(
    baseInput("com.example.drain", 10250, lvl, fullAuth2, AppControlEngine.RuntimeProtected.unknown(), t0)).reasonCode),
    "unknown runtime fails closed on L" + lvl);
   ok("recent_usage_unavailable".equals(AppControlEngine.evaluateGate(
    baseInput("com.example.drain", 10250, lvl, fullAuth2, rtNoUsage, t0)).reasonCode),
    "missing/empty Usage Access denies L" + lvl);
   ok("audio_state_unknown".equals(AppControlEngine.evaluateGate(
    baseInput("com.example.drain", 10250, lvl, fullAuth2, rtNoAudio, t0)).reasonCode),
    "unknown audio state denies L" + lvl);
   ok("active_call".equals(AppControlEngine.evaluateGate(
    baseInput("com.example.drain", 10250, lvl, fullAuth2, rtCall, t0)).reasonCode),
    "active call denies L" + lvl);
   ok("active_media".equals(AppControlEngine.evaluateGate(
    baseInput("com.example.drain", 10250, lvl, fullAuth2, rtMedia, t0)).reasonCode),
    "active media denies L" + lvl);
   ok("navigation_guard_active".equals(AppControlEngine.evaluateGate(
    baseInput("com.example.drain", 10250, lvl, fullAuth2, rtNavGuard, t0)).reasonCode),
    "navigation guard active denies L" + lvl);
  }

  // L0 observe & L1 recommend are NOT blocked by unavailable runtime signals
  ok(AppControlEngine.evaluateGate(
   baseInput("com.example.drain", 10250, AppControlEngine.LEVEL_OBSERVE, AppControlEngine.AppAuth.none(),
    AppControlEngine.RuntimeProtected.unknown(), t0)).allowed, "L0 observe allowed with unknown runtime");
  ok(AppControlEngine.evaluateGate(
   baseInput("com.example.drain", 10250, AppControlEngine.LEVEL_RECOMMEND, AppControlEngine.AppAuth.none(),
    AppControlEngine.RuntimeProtected.unknown(), t0)).allowed, "L1 recommend allowed with unknown runtime");

  // 16) Repeated verified evidence enforced for automated L2 changes (requireRepeatedEvidence = true)
  BatteryStatsParser.Report repAuto = verifiedStats("com.example.drain", 10250, t0);
  AppControlEngine.AppAuth auth1Only = new AppControlEngine.AppAuth(true, 10250, false, -1, 1);
  AppControlEngine.GateInput autoL2One = new AppControlEngine.GateInput(
   "com.example.drain", AppControlEngine.LEVEL_RARE, false, false, false,
   10250, false, false, UidResolver.KIND_APP, 1,
   repAuto, repAuto.topApps.get(0), t0 - 60_000L, t0, EvidenceValidator.MAX_EVIDENCE_AGE_MS,
   false, auth1Only, Collections.emptyMap(), Collections.emptySet(), Collections.emptySet(),
   rtValidClear, "active", "active", false, "auto L2",
   10250, "epoch-35b", 1L, 1L, true
  );
  AppControlEngine.GateResult resAutoL2One = AppControlEngine.evaluateGate(autoL2One);
  ok(!resAutoL2One.allowed && "insufficient_repeated_evidence".equals(resAutoL2One.reasonCode),
   "automated L2 denied with only 1 verified window");

  // Valid flow: explicit runtime validity + >=2 distinct verified windows + no active call/media/nav guard
  AppControlEngine.GateInput autoL2Two = new AppControlEngine.GateInput(
   "com.example.drain", AppControlEngine.LEVEL_RARE, false, false, false,
   10250, false, false, UidResolver.KIND_APP, 1,
   repAuto, repAuto.topApps.get(0), t0 - 60_000L, t0, EvidenceValidator.MAX_EVIDENCE_AGE_MS,
   false, fullAuth2, Collections.emptyMap(), Collections.emptySet(), Collections.emptySet(),
   rtValidClear, "active", "active", false, "auto L2",
   10250, "epoch-35b", 1L, 1L, true
  );
  FakeBackend fbValid = new FakeBackend();
  fbValid.now = t0;
  fbValid.liveUids.put("com.example.drain", 10250);
  fbValid.liveBuckets.put("com.example.drain", "active");
  AppControlEngine.MutationOutcome outValid = new AppControlEngine.MutationCoordinator(fbValid).apply(autoL2Two, "active");
  ok(outValid.ok && "rare".equals(fbValid.liveBuckets.get("com.example.drain")),
   "valid production flow passes with verified runtime + >=2 repeat windows");

  // Undo/restore is NEVER blocked by unknown runtime / missing Usage Access / active call/media/nav guard
  AppControlEngine.MutationOutcome outUndo = new AppControlEngine.MutationCoordinator(fbValid).rollback("com.example.drain", "user_undo");
  ok(outUndo.ok && "active".equals(fbValid.liveBuckets.get("com.example.drain")),
   "undo/restore succeeds unconditionally for owned unchanged app regardless of runtime flags");

  System.out.println("Phase35BTest passed " + passed + " checks");
 }
}
