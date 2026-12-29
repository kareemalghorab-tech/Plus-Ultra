package eg.kareem.pulse;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic pure-Java regression suite for Phase 3D (runs in EN & AR via bash test.sh).
 * Covers:
 *  - Graduated L0 observe / L1 recommend default / L2 rare (explicit auth) / L3 restricted (separate opt-in + >=2 verified repeats)
 *  - Wakelock-only attribution (0.35) kept strictly recommendation-grade (MIN_AUTO_ATTRIBUTION = 0.60 intact)
 *  - Cumulative mAh alone rejected (missing per-UID background evidence)
 *  - All protected categories (calls, messaging, media, navigation, banking/auth, health/medical, alarm/calendar, VPN, keyboard/launcher/GMS, core system)
 *  - All runtime active/role guards (foreground, call, dialer, SMS, media, navigation, accessibility, VPN, IME, launcher, device admin)
 *  - User whitelist & restrictive AppPolicy states + ML-07 AdaptiveAi.planWithPolicies()
 *  - Fail-closed checks: stale, missing, truncated, unverified epoch, short window, charging/boundary, emergency stop, shared/system/isolated/ambiguous UID, identity change
 *  - Fresh bucket reads before AND after every write and rollback (no stale cache trust)
 *  - Pre-write ownership persistence failure aborts before write
 *  - Failed write cleanup & ambiguous post-write retention
 *  - Process-death recovery for pending_write and pending_rollback / rollback_failed
 *  - Manual bucket override refusal on apply and rollback
 *  - Serialized concurrent mutations & L2->L3 escalation preserving original prevBucket
 *  - AutopilotEngine L2 vs L3 separation
 *  - OwnershipRecord codec, EN/AR preview & rootless advice
 */
public class Phase3DTest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 private static BatteryStatsParser.Report verifiedReport(long durMs, boolean truncated, String epoch, boolean deltaVerified, BatteryStatsParser.AppDrain app) {
  BatteryStatsParser.Report r = new BatteryStatsParser.Report();
  r.epoch = epoch;
  r.deltaVerified = deltaVerified;
  r.truncated = truncated;
  r.timeOnBatteryMs = durMs;
  if (app != null) r.topApps.add(app);
  return r;
 }

 private static BatteryStatsParser.AppDrain eligibleApp(String pkg, double mah, long wlMs, int alarms, double attr) {
  BatteryStatsParser.AppDrain a = new BatteryStatsParser.AppDrain("u0a200", pkg, mah, false, true, "high", "",
   Collections.singletonList(pkg), false, UidResolver.KIND_APP, attr);
  a.energyState = mah > 0 ? BatteryStatsParser.METRIC_VALID_POS : (mah == 0 ? BatteryStatsParser.METRIC_EXPLICIT_ZERO : BatteryStatsParser.METRIC_MISSING);
  a.wakelockMs = wlMs;
  a.wakelockState = wlMs > 0 ? BatteryStatsParser.METRIC_VALID_POS : BatteryStatsParser.METRIC_MISSING;
  a.alarmWakeups = alarms;
  a.alarmState = alarms > 0 ? BatteryStatsParser.METRIC_VALID_POS : BatteryStatsParser.METRIC_MISSING;
  a.backgroundEvidence = wlMs >= 3 * 60_000L || alarms >= 20;
  return a;
 }

 private static AppControlEngine.GateInput baseInput(String pkg, int level, AppControlEngine.AppAuth auth,
                                                     BatteryStatsParser.Report stats, BatteryStatsParser.AppDrain app,
                                                     String expected, String live) {
  long now = 1_735_000_000_000L;
  return new AppControlEngine.GateInput(
   pkg, level, false, false, false,
   10200, false, false, UidResolver.KIND_APP, 1,
   stats, app, now - 60_000L, now, EvidenceValidator.MAX_EVIDENCE_AGE_MS,
   false, auth, Collections.emptyMap(), Collections.emptySet(), Collections.emptySet(),
   AppControlEngine.RuntimeProtected.empty(), expected, live, false, "Wakelock 12 min"
  );
 }

 private static final class FakeBackend implements AppControlEngine.MutationBackend {
  String liveBucket = "active";
  String staleCachedBucket = "active"; // simulates stale cache that must NEVER be read
  boolean writeShouldSucceed = true;
  boolean writeMutatesBucket = true;
  boolean persistShouldSucceed = true;
  boolean emergencyStop = false;
  boolean allowManualOverrideDuringWrite = false;
  String externalBucketAfterWrite = null;
  long now = 1_735_000_000_000L;
  final Map<String, AppControlEngine.OwnershipRecord> ownership = new LinkedHashMap<>();
  final List<String> ops = Collections.synchronizedList(new ArrayList<>());
  final List<AppControlEngine.OwnershipRecord> recovered = Collections.synchronizedList(new ArrayList<>());
  final AtomicInteger activeCalls = new AtomicInteger();
  final AtomicInteger maxConcurrent = new AtomicInteger();
  final AtomicInteger freshReads = new AtomicInteger();
  final AtomicInteger writes = new AtomicInteger();
  int sleepOnWriteMs = 0;

  public String readBucketFresh(String pkg) {
   freshReads.incrementAndGet();
   ops.add("read_fresh:" + pkg);
   return liveBucket;
  }

  public boolean writeBucket(String pkg, String bucketArg) {
   int cur = activeCalls.incrementAndGet();
   maxConcurrent.updateAndGet(m -> Math.max(m, cur));
   try {
    writes.incrementAndGet();
    ops.add("write:" + pkg + ":" + bucketArg);
    if (sleepOnWriteMs > 0) {
     try { Thread.sleep(sleepOnWriteMs); } catch (InterruptedException ignored) {}
    }
    if (writeShouldSucceed && writeMutatesBucket) {
     liveBucket = "10".equals(bucketArg) ? "active" : "20".equals(bucketArg) ? "working_set" : "30".equals(bucketArg) ? "frequent" : bucketArg;
    }
    if (allowManualOverrideDuringWrite && externalBucketAfterWrite != null) {
     liveBucket = externalBucketAfterWrite;
    }
    return writeShouldSucceed;
   } finally {
    activeCalls.decrementAndGet();
   }
  }

  public boolean persistOwnership(AppControlEngine.OwnershipRecord rec) {
   ops.add("persist:" + rec.pkg + ":" + rec.state);
   if (!persistShouldSucceed) return false;
   ownership.put(rec.pkg, rec);
   return true;
  }

  public boolean removeOwnership(String pkg) {
   ops.add("remove:" + pkg);
   ownership.remove(pkg);
   return true;
  }

  public AppControlEngine.OwnershipRecord loadOwnership(String pkg) { return ownership.get(pkg); }
  public List<AppControlEngine.OwnershipRecord> loadAllOwnership() { return new ArrayList<>(ownership.values()); }
  public boolean isEmergencyStop() { return emergencyStop; }
  public long nowMs() { return now; }
  public AppControlEngine.GateResult recheckGate(AppControlEngine.GateInput input, String liveFreshBucket) {
   return AppControlEngine.evaluateGate(input.withLiveBucket(liveFreshBucket));
  }
  public void onRecoveredApplied(AppControlEngine.OwnershipRecord rec) { recovered.add(rec); }
  public void onLog(String action, boolean ok, String detail) { ops.add("log:" + action + ":" + ok); }
 }

 public static void main(String[] args) throws Exception {
  testGraduatedLevelsAndSeparateOptIns();
  testWakelockOnly035AndCumulativeOnlyBlocked();
  testProtectedCategoriesAndRuntimeGuards();
  testFailClosedEvidenceUidChargingAndStop();
  testFreshReadsPreWriteOwnershipAndFailedWrite();
  testProcessDeathRecoveryAndManualOverrides();
  testConcurrentSerializationAndL2ToL3Escalation();
  testAdaptiveAiMl07AndAutopilotSeparation();
  testCodecPreviewAndRootlessAdvice();
  System.out.println("Phase3DTest OK (" + passed + " checks)");
 }

 private static void testGraduatedLevelsAndSeparateOptIns() {
  String pkg = "com.example.heavy";
  BatteryStatsParser.AppDrain ad = eligibleApp(pkg, 30.0, 12 * 60_000L, 45, 0.90);
  BatteryStatsParser.Report r = verifiedReport(45 * 60_000L, false, "ep1", true, ad);

  // L0 observe & L1 recommend always allowed without auth (no mutation)
  ok(AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_OBSERVE, AppControlEngine.AppAuth.none(), r, ad, null, null)).allowed, "L0 observe allowed");
  ok(AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_RECOMMEND, AppControlEngine.AppAuth.none(), r, ad, null, null)).allowed, "L1 recommend allowed");

  // L2 denied without explicit per-app auth
  AppControlEngine.GateResult noL2 = AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_RARE, AppControlEngine.AppAuth.none(), r, ad, "active", "active"));
  ok(!noL2.allowed && "missing_l2_auth".equals(noL2.reasonCode) && noL2.allowedLevel == AppControlEngine.LEVEL_RECOMMEND, "L2 blocked without auth");

  // L2 allowed with UID-bound explicit auth + verified evidence
  AppControlEngine.AppAuth l2Only = new AppControlEngine.AppAuth(true, 10200, false, -1, 1);
  AppControlEngine.GateResult okL2 = AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_RARE, l2Only, r, ad, "active", "active"));
  ok(okL2.allowed && "rare".equals(okL2.targetBucket), "L2 allowed with explicit UID-bound auth");

  // L2 auth alone MUST NOT allow L3!
  AppControlEngine.GateResult noL3 = AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_RESTRICTED, l2Only, r, ad, "active", "active"));
  ok(!noL3.allowed && "missing_l3_opt_in".equals(noL3.reasonCode), "L3 blocked without separate strong opt-in");

  // L3 opt-in with only 1 verified window MUST fail closed!
  AppControlEngine.AppAuth l3One = new AppControlEngine.AppAuth(true, 10200, true, 10200, 1);
  AppControlEngine.GateResult lowRep = AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_RESTRICTED, l3One, r, ad, "active", "active"));
  ok(!lowRep.allowed && "insufficient_repeated_evidence".equals(lowRep.reasonCode), "L3 blocked with only 1 verified window");

  // L3 opt-in with >= 2 verified repeat windows succeeds!
  AppControlEngine.AppAuth l3Two = new AppControlEngine.AppAuth(true, 10200, true, 10200, 2);
  AppControlEngine.GateResult okL3 = AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_RESTRICTED, l3Two, r, ad, "active", "active"));
  ok(okL3.allowed && "restricted".equals(okL3.targetBucket), "L3 allowed with strong opt-in + 2 verified windows");

  // UID identity change after auth MUST fail closed!
  AppControlEngine.AppAuth staleUid = new AppControlEngine.AppAuth(true, 10999, true, 10999, 3);
  ok("identity_changed".equals(AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_RARE, staleUid, r, ad, "active", "active")).reasonCode), "L2 blocked on UID change");
  ok("identity_changed".equals(AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_RESTRICTED, staleUid, r, ad, "active", "active")).reasonCode), "L3 blocked on UID change");
 }

 private static void testWakelockOnly035AndCumulativeOnlyBlocked() {
  ok(Math.abs(EvidenceValidator.MIN_AUTO_ATTRIBUTION - 0.60) < 0.0001, "MIN_AUTO_ATTRIBUTION remains 0.60");
  String pkg = "com.example.heavy";
  AppControlEngine.AppAuth fullAuth = new AppControlEngine.AppAuth(true, 10200, true, 10200, 5);

  // Wakelock-only attribution = 0.35 (recommendation-grade only!)
  BatteryStatsParser.AppDrain wl035 = eligibleApp(pkg, BatteryStatsParser.UNKNOWN, 15 * 60_000L, 0, 0.35);
  BatteryStatsParser.Report r1 = verifiedReport(45 * 60_000L, false, "ep1", true, wl035);
  AppControlEngine.GateResult g2 = AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_RARE, fullAuth, r1, wl035, "active", "active"));
  AppControlEngine.GateResult g3 = AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_RESTRICTED, fullAuth, r1, wl035, "active", "active"));
  ok(!g2.allowed && "low_attribution".equals(g2.reasonCode) && g2.allowedLevel == AppControlEngine.LEVEL_RECOMMEND, "0.35 wakelock-only stays L1 at L2 gate");
  ok(!g3.allowed && "low_attribution".equals(g3.reasonCode), "0.35 wakelock-only blocked at L3 gate");

  // Cumulative mAh only (zero wakelock/alarm/job/radio/bg proof) rejected!
  BatteryStatsParser.AppDrain mahOnly = eligibleApp(pkg, 180.0, 0, 0, 0.90);
  BatteryStatsParser.Report r2 = verifiedReport(45 * 60_000L, false, "ep1", true, mahOnly);
  AppControlEngine.GateResult gMah = AppControlEngine.evaluateGate(baseInput(pkg, AppControlEngine.LEVEL_RARE, fullAuth, r2, mahOnly, "active", "active"));
  ok(!gMah.allowed && "missing_bg_evidence".equals(gMah.reasonCode), "cumulative mAh alone rejected");
 }

 private static void testProtectedCategoriesAndRuntimeGuards() {
  String[] protectedPkgs = {
   "com.android.systemui", "eg.kareem.pulse.save", "moe.shizuku.privileged.api",
   "com.android.dialer", "com.android.server.telecom",
   "com.whatsapp", "org.telegram.messenger", "org.thoughtcrime.securesms", "com.google.android.apps.messaging",
   "com.spotify.music", "com.google.android.youtube",
   "com.google.android.apps.maps", "com.waze",
   "com.example.bank", "com.google.android.apps.authenticator2", "com.paypal.android.p2pmobile", "com.egypt.instapay",
   "com.sec.android.app.shealth", "com.example.clinic", "com.dexcom.g6",
   "com.android.deskclock", "com.google.android.calendar",
   "com.wireguard.android", "net.openvpn.openvpn",
   "com.google.android.inputmethod.latin", "com.google.android.gms", "com.sec.android.app.launcher"
  };
  for (String p : protectedPkgs) {
   ok(!AppControlEngine.protectedCategory(p).isEmpty(), "protected category blocks " + p);
  }
  // Ensure ordinary non-sensitive test packages remain eligible for gate evaluation
  ok(AppControlEngine.protectedCategory("com.example.heavy").isEmpty(), "com.example.heavy not falsely blocked");
  ok(AppControlEngine.protectedCategory("com.social.zombie").isEmpty(), "com.social.zombie not falsely blocked");

  // Runtime active/role guards
  String pkg = "com.example.heavy";
  AppControlEngine.RuntimeProtected[] rts = {
   new AppControlEngine.RuntimeProtected(false, false, pkg, null, null, null, null, null, "", "", null, "", ""),
   new AppControlEngine.RuntimeProtected(true, false, "", Collections.singleton(pkg), null, null, null, null, "", "", null, "", ""),
   new AppControlEngine.RuntimeProtected(false, true, "", null, Collections.singleton(pkg), null, null, null, "", "", null, "", ""),
   new AppControlEngine.RuntimeProtected(false, false, "", null, null, Collections.singleton(pkg), null, null, "", "", null, "", ""),
   new AppControlEngine.RuntimeProtected(false, false, "", null, null, null, Collections.singleton(pkg), null, "", "", null, "", ""),
   new AppControlEngine.RuntimeProtected(false, false, "", null, null, null, null, Collections.singleton(pkg), "", "", null, "", ""),
   new AppControlEngine.RuntimeProtected(false, false, "", null, null, null, null, null, pkg, "", null, "", ""),
   new AppControlEngine.RuntimeProtected(false, false, "", null, null, null, null, null, "", pkg, null, "", ""),
   new AppControlEngine.RuntimeProtected(false, false, "", null, null, null, null, null, "", "", Collections.singleton(pkg), "", ""),
   new AppControlEngine.RuntimeProtected(false, false, "", null, null, null, null, null, "", "", null, pkg, ""),
   new AppControlEngine.RuntimeProtected(false, false, "", null, null, null, null, null, "", "", null, "", pkg)
  };
  for (int i = 0; i < rts.length; i++) {
   AppControlEngine.ProtectionResult pr = AppControlEngine.checkProtection(pkg, null, null, null, rts[i]);
   ok(pr.isProtected, "runtime guard #" + i + " protects active/role app");
  }
  // User whitelist & restrictive policy
  ok(AppControlEngine.checkProtection(pkg, null, Collections.singleton(pkg), null, null).isProtected, "user whitelist protects");
  ok(AppControlEngine.checkProtection(pkg, Collections.singletonMap(pkg, AppPolicy.MANUAL), null, null, null).isProtected, "MANUAL policy protects");
  ok(AppControlEngine.checkProtection(pkg, Collections.singletonMap(pkg, AppPolicy.MONITOR_ONLY), null, null, null).isProtected, "MONITOR_ONLY policy protects");
  ok(AppControlEngine.checkProtection(pkg, Collections.singletonMap(pkg, AppPolicy.EXCLUDED_EXPERIMENTS), null, null, null).isProtected, "no_exp policy protects");
 }

 private static void testFailClosedEvidenceUidChargingAndStop() {
  String pkg = "com.example.heavy";
  AppControlEngine.AppAuth auth = new AppControlEngine.AppAuth(true, 10200, true, 10200, 3);
  BatteryStatsParser.AppDrain ad = eligibleApp(pkg, 30.0, 12 * 60_000L, 45, 0.90);
  BatteryStatsParser.Report valid = verifiedReport(45 * 60_000L, false, "ep1", true, ad);
  long now = 1_735_000_000_000L;

  // Emergency stop
  AppControlEngine.GateInput eStop = new AppControlEngine.GateInput(pkg, 2, true, false, false, 10200, false, false, UidResolver.KIND_APP, 1, valid, ad, now, now, 3_600_000L, false, auth, null, null, null, null, "active", "active", false, "");
  ok("emergency_stop".equals(AppControlEngine.evaluateGate(eStop).reasonCode), "emergency stop blocks");

  // Charging / charging boundary
  AppControlEngine.GateInput chg = new AppControlEngine.GateInput(pkg, 2, false, true, false, 10200, false, false, UidResolver.KIND_APP, 1, valid, ad, now, now, 3_600_000L, false, auth, null, null, null, null, "active", "active", false, "");
  AppControlEngine.GateInput chgBnd = new AppControlEngine.GateInput(pkg, 2, false, false, true, 10200, false, false, UidResolver.KIND_APP, 1, valid, ad, now, now, 3_600_000L, false, auth, null, null, null, null, "active", "active", false, "");
  ok("charging_boundary".equals(AppControlEngine.evaluateGate(chg).reasonCode), "charging blocks");
  ok("charging_boundary".equals(AppControlEngine.evaluateGate(chgBnd).reasonCode), "charging boundary blocks");

  // Shared / system / isolated / multi-package UID
  AppControlEngine.GateInput shared = new AppControlEngine.GateInput(pkg, 2, false, false, false, 10200, true, false, UidResolver.KIND_APP, 2, valid, ad, now, now, 3_600_000L, false, auth, null, null, null, null, "active", "active", false, "");
  AppControlEngine.GateInput sysUid = new AppControlEngine.GateInput(pkg, 2, false, false, false, 1000, false, true, UidResolver.KIND_SYSTEM, 1, valid, ad, now, now, 3_600_000L, false, auth, null, null, null, null, "active", "active", false, "");
  AppControlEngine.GateInput isoUid = new AppControlEngine.GateInput(pkg, 2, false, false, false, 99100, false, false, UidResolver.KIND_ISOLATED, 1, valid, ad, now, now, 3_600_000L, false, auth, null, null, null, null, "active", "active", false, "");
  ok(!AppControlEngine.evaluateGate(shared).allowed, "shared UID blocked");
  ok(!AppControlEngine.evaluateGate(sysUid).allowed, "system UID blocked");
  ok(!AppControlEngine.evaluateGate(isoUid).allowed, "isolated UID blocked");

  // Missing / truncated / unverified / stale / short window
  ok("missing_evidence".equals(AppControlEngine.evaluateGate(baseInput(pkg, 2, auth, null, ad, "active", "active")).reasonCode), "null report blocked");
  ok("truncated".equals(AppControlEngine.evaluateGate(baseInput(pkg, 2, auth, verifiedReport(45 * 60_000L, true, "ep1", true, ad), ad, "active", "active")).reasonCode), "truncated report blocked");
  ok("unverified_epoch".equals(AppControlEngine.evaluateGate(baseInput(pkg, 2, auth, verifiedReport(45 * 60_000L, false, "", false, ad), ad, "active", "active")).reasonCode), "unverified epoch blocked");
  ok("window_too_short".equals(AppControlEngine.evaluateGate(baseInput(pkg, 2, auth, verifiedReport(10 * 60_000L, false, "ep1", true, ad), ad, "active", "active")).reasonCode), "short window blocked");
  AppControlEngine.GateInput stale = new AppControlEngine.GateInput(pkg, 2, false, false, false, 10200, false, false, UidResolver.KIND_APP, 1, valid, ad, now - 2 * 3_600_000L, now, 3_600_000L, false, auth, null, null, null, null, "active", "active", false, "");
  ok("stale_evidence".equals(AppControlEngine.evaluateGate(stale).reasonCode), "stale snapshot blocked");
 }

 private static void testFreshReadsPreWriteOwnershipAndFailedWrite() {
  String pkg = "com.example.heavy";
  BatteryStatsParser.AppDrain ad = eligibleApp(pkg, 30.0, 12 * 60_000L, 45, 0.90);
  BatteryStatsParser.Report r = verifiedReport(45 * 60_000L, false, "ep1", true, ad);
  AppControlEngine.AppAuth auth = new AppControlEngine.AppAuth(true, 10200, true, 10200, 2);

  // 1) Stale cache says "active", LIVE bucket is actually "working_set" -> apply with expected="active" MUST refuse!
  FakeBackend fb1 = new FakeBackend();
  fb1.staleCachedBucket = "active";
  fb1.liveBucket = "working_set";
  AppControlEngine.MutationCoordinator c1 = new AppControlEngine.MutationCoordinator(fb1);
  AppControlEngine.MutationOutcome o1 = c1.apply(baseInput(pkg, 2, auth, r, ad, "active", null), "active");
  ok(!o1.ok && "manual_bucket_override".equals(o1.code) && fb1.writes.get() == 0 && fb1.freshReads.get() == 1,
   "fresh read defeats stale cache and aborts before write");

  // 2) Pre-write ownership persistence failure MUST abort before any write!
  FakeBackend fb2 = new FakeBackend();
  fb2.persistShouldSucceed = false;
  AppControlEngine.MutationOutcome o2 = new AppControlEngine.MutationCoordinator(fb2).apply(baseInput(pkg, 2, auth, r, ad, "active", null), "active");
  ok(!o2.ok && "ownership_persist_failed".equals(o2.code) && fb2.writes.get() == 0, "persist failure aborts before write");

  // 3) Successful apply persists pending_write BEFORE write, then reads fresh AFTER write, then persists applied!
  FakeBackend fb3 = new FakeBackend();
  AppControlEngine.MutationOutcome o3 = new AppControlEngine.MutationCoordinator(fb3).apply(baseInput(pkg, 2, auth, r, ad, "active", null), "active");
  ok(o3.ok && "rare".equals(o3.observedBucket) && fb3.freshReads.get() == 2, "apply calls fresh read before AND after write");
  int idxPersist = fb3.ops.indexOf("persist:" + pkg + ":pending_write");
  int idxWrite = fb3.ops.indexOf("write:" + pkg + ":rare");
  int idxApplied = fb3.ops.indexOf("persist:" + pkg + ":applied");
  ok(idxPersist >= 0 && idxPersist < idxWrite && idxWrite < idxApplied, "strict ordering: persist pending -> write -> persist applied");

  // 4) Failed write (bucket unchanged) cleans up pending record cleanly!
  FakeBackend fb4 = new FakeBackend();
  fb4.writeShouldSucceed = false;
  fb4.writeMutatesBucket = false;
  AppControlEngine.MutationOutcome o4 = new AppControlEngine.MutationCoordinator(fb4).apply(baseInput(pkg, 2, auth, r, ad, "active", null), "active");
  ok(!o4.ok && "write_failed".equals(o4.code) && fb4.ownership.isEmpty(), "failed write cleans up pending record");

  // 5) Ambiguous post-write state keeps pending_write for recovery!
  FakeBackend fb5 = new FakeBackend();
  fb5.writeShouldSucceed = true;
  fb5.writeMutatesBucket = false;
  fb5.allowManualOverrideDuringWrite = true;
  fb5.externalBucketAfterWrite = "unknown";
  AppControlEngine.MutationOutcome o5 = new AppControlEngine.MutationCoordinator(fb5).apply(baseInput(pkg, 2, auth, r, ad, "active", null), "active");
  ok(!o5.ok && "verify_pending".equals(o5.code) && fb5.ownership.containsKey(pkg)
   && AppControlEngine.OWN_PENDING_WRITE.equals(fb5.ownership.get(pkg).state), "unconfirmed write retains pending_write");
 }

 private static void testProcessDeathRecoveryAndManualOverrides() {
  String pkg = "com.example.heavy";
  // Case A: pending_write where process died AFTER write actually landed -> promoted to applied + synced!
  FakeBackend fbA = new FakeBackend();
  fbA.liveBucket = "rare";
  fbA.ownership.put(pkg, new AppControlEngine.OwnershipRecord(pkg, 10200, "active", "rare", 2, AppControlEngine.OWN_PENDING_WRITE, 1000L, "wl"));
  AppControlEngine.RecoveryReport repA = new AppControlEngine.MutationCoordinator(fbA).recoverPending();
  ok(repA.promotedApplied == 1 && fbA.recovered.size() == 1 && AppControlEngine.OWN_APPLIED.equals(fbA.ownership.get(pkg).state),
   "pending_write promoted when fresh live bucket matches target");

  // Case B: pending_write where write never landed -> cleaned up!
  FakeBackend fbB = new FakeBackend();
  fbB.liveBucket = "active";
  fbB.ownership.put(pkg, new AppControlEngine.OwnershipRecord(pkg, 10200, "active", "rare", 2, AppControlEngine.OWN_PENDING_WRITE, 1000L, "wl"));
  AppControlEngine.RecoveryReport repB = new AppControlEngine.MutationCoordinator(fbB).recoverPending();
  ok(repB.cleanedUnapplied == 1 && fbB.ownership.isEmpty(), "unapplied pending_write cleaned up");

  // Case C: manual change while restricted -> rollback refuses to overwrite!
  FakeBackend fbC = new FakeBackend();
  fbC.liveBucket = "frequent"; // user changed it manually
  fbC.ownership.put(pkg, new AppControlEngine.OwnershipRecord(pkg, 10200, "active", "rare", 2, AppControlEngine.OWN_APPLIED, 1000L, "wl"));
  AppControlEngine.MutationOutcome rbC = new AppControlEngine.MutationCoordinator(fbC).rollback(pkg, "undo");
  ok(!rbC.ok && "manual_conflict".equals(rbC.code) && fbC.writes.get() == 0 && "frequent".equals(fbC.liveBucket),
   "rollback never overrides manual bucket change");

  // Case D: pending_rollback retry succeeds when Shizuku returns & bucket still matches target
  FakeBackend fbD = new FakeBackend();
  fbD.liveBucket = "rare";
  fbD.ownership.put(pkg, new AppControlEngine.OwnershipRecord(pkg, 10200, "active", "rare", 2, AppControlEngine.OWN_PENDING_ROLLBACK, 1000L, "wl"));
  AppControlEngine.RecoveryReport repD = new AppControlEngine.MutationCoordinator(fbD).recoverPending();
  ok(repD.restored == 1 && "active".equals(fbD.liveBucket) && fbD.ownership.isEmpty() && fbD.freshReads.get() >= 3,
   "pending_rollback retried and verified fresh");
 }

 private static void testConcurrentSerializationAndL2ToL3Escalation() throws Exception {
  String pkg = "com.example.heavy";
  BatteryStatsParser.AppDrain ad = eligibleApp(pkg, 30.0, 12 * 60_000L, 45, 0.90);
  BatteryStatsParser.Report r = verifiedReport(45 * 60_000L, false, "ep1", true, ad);
  AppControlEngine.AppAuth fullAuth = new AppControlEngine.AppAuth(true, 10200, true, 10200, 3);

  FakeBackend fb = new FakeBackend();
  fb.sleepOnWriteMs = 20;
  AppControlEngine.MutationCoordinator coord = new AppControlEngine.MutationCoordinator(fb);

  ExecutorService es = Executors.newFixedThreadPool(4);
  CountDownLatch start = new CountDownLatch(1);
  List<Future<AppControlEngine.MutationOutcome>> futs = new ArrayList<>();
  for (int i = 0; i < 4; i++) {
   futs.add(es.submit(() -> {
    start.await();
    return coord.apply(baseInput(pkg, 2, fullAuth, r, ad, "active", null), "active");
   }));
  }
  start.countDown();
  int okCount = 0;
  for (Future<AppControlEngine.MutationOutcome> f : futs) if (f.get(5, TimeUnit.SECONDS).ok) okCount++;
  es.shutdownNow();
  ok(fb.maxConcurrent.get() <= 1 && okCount == 1, "concurrent apply serialized; exactly one succeeds (ok=" + okCount + ")");

  // Escalate L2 (rare, originally active) -> L3 (restricted) preserving prevBucket = "active"!
  AppControlEngine.MutationOutcome esc = coord.apply(baseInput(pkg, 3, fullAuth, r, ad, "rare", null), "rare");
  ok(esc.ok && "restricted".equals(esc.observedBucket) && "active".equals(esc.record.prevBucket),
   "L2->L3 escalation preserves original prevBucket=active");
  AppControlEngine.MutationOutcome rb = coord.rollback(pkg, "undo");
  ok(rb.ok && "active".equals(rb.observedBucket), "rollback after L2->L3 restores original active bucket");
 }

 private static void testAdaptiveAiMl07AndAutopilotSeparation() {
  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 4 * 3600_000L;
  BatteryStatsParser.AppDrain heavy = eligibleApp("com.example.heavy", 90.0, 15 * 60_000L, 60, 0.90);
  BatteryStatsParser.AppDrain bank = eligibleApp("com.example.bank", 90.0, 15 * 60_000L, 60, 0.90);
  bs.topApps.add(heavy);
  bs.topApps.add(bank);
  Map<String, String> manualPol = Collections.singletonMap("com.example.heavy", AppPolicy.MANUAL);

  // ML-07: userPolicies respected inside AdaptiveAi.planWithPolicies()
  List<AdaptiveAi.Decision> blocked = AdaptiveAi.planWithPolicies(null, bs, null, new HashMap<>(), manualPol, Collections.emptySet(), Collections.emptySet(), PowerMode.of(PowerMode.AI_AUTOPILOT), 1000L);
  ok(blocked.isEmpty(), "ML-07: MANUAL policy and banking category both excluded inside AdaptiveAi");

  List<AdaptiveAi.Decision> allowed = AdaptiveAi.planWithPolicies(null, bs, null, new HashMap<>(), Collections.emptyMap(), Collections.emptySet(), Collections.emptySet(), PowerMode.of(PowerMode.AI_AUTOPILOT), 1000L);
  ok(allowed.size() == 1 && "com.example.heavy".equals(allowed.get(0).pkg), "eligible heavy app kept, bank excluded");

  // AutopilotEngine L2 vs L3 separation
  AutopilotEngine.Plan l2 = AutopilotEngine.decide(AutopilotEngine.LEVEL_ASSISTED, false, false, PowerMode.DYNAMIC, ContextEngine.CTX_SLEEP, null, null, 70, false);
  AutopilotEngine.Plan l3 = AutopilotEngine.decide(AutopilotEngine.LEVEL_AUTONOMOUS, false, false, PowerMode.DYNAMIC, ContextEngine.CTX_SLEEP, null, null, 70, false);
  AutopilotEngine.Plan l3Chg = AutopilotEngine.decide(AutopilotEngine.LEVEL_AUTONOMOUS, false, false, PowerMode.DYNAMIC, ContextEngine.CTX_SLEEP, null, null, 70, true);
  ok(l2.canAutoApply && !l2.canAutoRestrictApps && !l2.allowAggressiveIdle, "L2 assisted never grants L3 capabilities");
  ok(l3.canAutoApply && l3.canAutoRestrictApps && l3.allowAggressiveIdle, "L3 autonomous separates aggressive/app-control flag");
  ok(!l3Chg.canAutoApply && !l3Chg.canAutoRestrictApps && !l3Chg.allowAggressiveIdle, "charging disables L3 actions");
 }

 private static void testCodecPreviewAndRootlessAdvice() {
  AppControlEngine.OwnershipRecord rec = new AppControlEngine.OwnershipRecord(
   "com.example.heavy", 10200, "active", "rare", 2, AppControlEngine.OWN_PENDING_WRITE, 1735000000000L, "WL|test\nline");
  AppControlEngine.OwnershipRecord dec = AppControlEngine.OwnershipRecord.decode(rec.encode());
  ok(dec != null && rec.pkg.equals(dec.pkg) && rec.uid == dec.uid && rec.prevBucket.equals(dec.prevBucket)
   && rec.targetBucket.equals(dec.targetBucket) && rec.level == dec.level && rec.state.equals(dec.state),
   "OwnershipRecord encode/decode round-trip");
  ok(AppControlEngine.OwnershipRecord.decode("bad|data") == null, "malformed ownership rejected");

  BatteryStatsParser.AppDrain ad = eligibleApp("com.example.heavy", 30.0, 12 * 60_000L, 45, 0.90);
  BatteryStatsParser.Report r = verifiedReport(45 * 60_000L, false, "ep1", true, ad);
  AppControlEngine.GateInput in = baseInput("com.example.heavy", 2, new AppControlEngine.AppAuth(true, 10200, false, -1, 1), r, ad, "active", "active");
  AppControlEngine.GateResult res = AppControlEngine.evaluateGate(in);
  String preview = AppControlEngine.buildPreview(in, res, "active");
  ok(preview.contains("com.example.heavy") && preview.contains("active") && preview.contains("rare"), "EN/AR preview contains transition");
  String advice = AppControlEngine.rootlessAdvice("com.example.heavy");
  ok(advice.contains("Shizuku") && (advice.contains("App Info") || advice.contains("معلومات التطبيق")), "EN/AR rootless advice clear");
 }
}
