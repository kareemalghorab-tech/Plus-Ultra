package eg.kareem.pulse;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Android-helper JVM verification suite for Phase 3D (compiled against out/classes + android.jar).
 * Covers:
 *  - BUG-12: AppController.syncPolicyWhitelist() clears legacy whitelist/added across ALL non-PROTECTED transitions
 *  - CommandCache bypass behavior for am get-standby-bucket (before/after write & rollback)
 *  - Legacy SQLite ai_actions level conversion compatibility (L2->1 rare, L3->2 restricted)
 */
public class Phase3DAndroidTest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  testBug12PolicyWhitelistSync();
  testStandbyBucketCacheBypassAndInvalidation();
  testLegacyActionLevelMapping();
  testEvidenceGenerationTransitions();
  System.out.println("Phase3DAndroidTest OK (" + passed + " checks)");
 }

 private static void testBug12PolicyWhitelistSync() {
  String pkg = "com.example.heavy";
  String[] nonProtected = {
   AppPolicy.AUTO_MANAGED, AppPolicy.MANUAL, AppPolicy.RESTRICTED,
   AppPolicy.EXCLUDED_EXPERIMENTS, AppPolicy.MONITOR_ONLY, AppPolicy.TEMP_RESTRICT
  };
  for (String pol : nonProtected) {
   Set<String> added = new HashSet<>(Collections.singleton(pkg));
   Set<String> removed = new HashSet<>();
   AppController.syncPolicyWhitelist(added, removed, pkg, pol);
   ok(!added.contains(pkg), "BUG-12: PROTECTED -> " + pol + " removes pkg from whitelist/added");
  }
  Set<String> added = new HashSet<>();
  Set<String> removed = new HashSet<>(Collections.singleton(pkg));
  AppController.syncPolicyWhitelist(added, removed, pkg, AppPolicy.PROTECTED);
  ok(added.contains(pkg) && !removed.contains(pkg), "PROTECTED adds pkg to whitelist/added and clears removed");
 }

 private static void testStandbyBucketCacheBypassAndInvalidation() {
  AtomicLong clock = new AtomicLong(1000L);
  AtomicInteger calls = new AtomicInteger();
  CommandCache<String> cache = new CommandCache<>(clock::get, s -> s != null && !s.isEmpty(), 32);
  String getCmd = "am get-standby-bucket com.example.heavy";
  String setCmd = "am set-standby-bucket com.example.heavy rare";

  // Populate 60s standby bucket cache with stale "active"
  CommandCache.ExecutionResult<String> r1 = cache.execute(getCmd, false, "", () -> {
   calls.incrementAndGet();
   return "active";
  });
  ok("active".equals(r1.value) && !r1.fromCache && calls.get() == 1, "initial read populates cache");

  // Cached read within TTL hits stale "active"
  clock.addAndGet(5000L);
  CommandCache.ExecutionResult<String> rHit = cache.execute(getCmd, false, "", () -> {
   calls.incrementAndGet();
   return "working_set";
  });
  ok("active".equals(rHit.value) && rHit.fromCache && calls.get() == 1, "normal read returns cached value");

  // bypassCache=true MUST ignore fresh 60s cache and observe live "working_set"!
  CommandCache.ExecutionResult<String> rFresh = cache.execute(getCmd, true, "", () -> {
   calls.incrementAndGet();
   return "working_set";
  });
  ok("working_set".equals(rFresh.value) && !rFresh.fromCache && calls.get() == 2, "bypassCache=true ignores 60s cache");

  // Mutating set-standby-bucket invalidates cached get-standby-bucket
  CommandCache.ExecutionResult<String> rSet = cache.execute(setCmd, false, "", () -> {
   calls.incrementAndGet();
   return "ok";
  });
  ok("ok".equals(rSet.value) && !rSet.fromCache && cache.cacheSize() == 0, "set-standby-bucket invalidates read cache");

  // Post-write fresh read sees "rare"
  CommandCache.ExecutionResult<String> rAfter = cache.execute(getCmd, true, "", () -> {
   calls.incrementAndGet();
   return "rare";
  });
  ok("rare".equals(rAfter.value) && !rAfter.fromCache && calls.get() == 4, "post-write bypass read sees live rare");
 }

 private static void testLegacyActionLevelMapping() {
  ok(AppControlEngine.toLegacyActionLevel(AppControlEngine.LEVEL_RARE) == 1, "L2 -> legacy 1");
  ok(AppControlEngine.toLegacyActionLevel(AppControlEngine.LEVEL_RESTRICTED) == 2, "L3 -> legacy 2");
  ok(AppControlEngine.toLegacyActionLevel(AppControlEngine.LEVEL_RECOMMEND) == 0, "L1 -> 0");
  ok(AppControlEngine.fromLegacyActionLevel(1) == AppControlEngine.LEVEL_RARE, "legacy 1 -> L2");
  ok(AppControlEngine.fromLegacyActionLevel(2) == AppControlEngine.LEVEL_RESTRICTED, "legacy 2 -> L3");
  ok(AppControlEngine.fromLegacyActionLevel(0) == AppControlEngine.LEVEL_RECOMMEND, "legacy 0 -> L1");
 }

 private static void testEvidenceGenerationTransitions() {
  EvidenceValidator.Tracker tr = new EvidenceValidator.Tracker();
  long g0 = tr.evidenceGeneration();
  tr.invalidateDecisionEvidence("charging_started");
  long g1 = tr.evidenceGeneration();
  ok(g1 > g0 && tr.isChargingBoundary(), "charging_started bumps evidenceGeneration and flags boundary");

  tr.invalidateDecisionEvidence("charging_stopped");
  long g2 = tr.evidenceGeneration();
  ok(g2 > g1 && tr.isChargingBoundary(), "charging_stopped bumps evidenceGeneration");

  tr.resetAll();
  long g3 = tr.evidenceGeneration();
  ok(g3 > g2 && !tr.isChargingBoundary(), "resetAll bumps evidenceGeneration");

  // Epoch change across two valid reports must bump evidenceGeneration!
  BatteryStatsParser.Report r1 = new BatteryStatsParser.Report();
  r1.epoch = "ep1";
  r1.timeOnBatteryMs = 3_600_000L;
  r1.topApps.add(new BatteryStatsParser.AppDrain("u0a200", "com.example.heavy", 20.0, false, true, "high", "", Collections.singletonList("com.example.heavy"), false, UidResolver.KIND_APP, 0.90));
  tr.recordSnapshot(r1, 1000L, 1_735_000_000_000L);
  long gSeed = tr.evidenceGeneration();

  BatteryStatsParser.Report r2 = new BatteryStatsParser.Report();
  r2.epoch = "ep2";
  r2.timeOnBatteryMs = 3_700_000L;
  r2.topApps.add(new BatteryStatsParser.AppDrain("u0a200", "com.example.heavy", 22.0, false, true, "high", "", Collections.singletonList("com.example.heavy"), false, UidResolver.KIND_APP, 0.90));
  tr.recordSnapshot(r2, 4_000_000L, 1_735_003_999_000L);
  long gEp = tr.evidenceGeneration();
  ok(gEp > gSeed, "epoch_changed bumps evidenceGeneration");
 }
}
