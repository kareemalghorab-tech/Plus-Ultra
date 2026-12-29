package eg.kareem.pulse;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-Java regression suite for Phase 2 modules (EN and AR via test.sh):
 *  - AdaptiveScheduler: context-aware intervals, screen-off deep idle, charging,
 *    thermal/low-battery protection, reschedule hysteresis, digest deferral.
 *  - CommandCache: TTLs, expiration (never stale), mutating bypass + invalidation,
 *    exponential backoff/cap/reset, transport backoff, concurrent in-flight dedup.
 *  - PerfMonitor: lock-free counters, hit ratio, avg/max BG ms, estimated overhead,
 *    reset, bilingual summary clearly separating measured counters from estimates.
 */
public class Phase2Test {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) throws Exception {
  testAdaptiveScheduler();
  testAdaptiveSchedulerStateConsistency();
  testCommandCacheTtlAndInvalidation();
  testCommandCacheBackoffAndRecovery();
  testCommandCacheConcurrentDedup();
  testCommandCacheInFlightInvalidationRace();
  testPerfMonitorMetricsAndFormatting();
  System.out.println("Phase2Test OK (" + passed + " checks)");
 }

 private static void testAdaptiveScheduler() {
  // Disabled learning -> 120m, defer, no idle scan
  AdaptiveScheduler.SchedulePlan disabled = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(false, false, false, true, 80, 5.0, 0, 0, 0, "high"));
  ok(disabled.intervalMin == AdaptiveScheduler.INTERVAL_DISABLED, "disabled -> 120m");
  ok(disabled.deferNonEssential && !disabled.allowIdleScan, "disabled defers non-essential and blocks idle scan");

  // Charging -> 120m, defer, no idle scan
  AdaptiveScheduler.SchedulePlan charging = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, true, false, 60, 4.0, 60 * 60_000L, 0, -1, "high"));
  ok(charging.intervalMin == AdaptiveScheduler.INTERVAL_CHARGING, "charging -> 120m");
  ok(charging.deferNonEssential && !charging.allowIdleScan, "charging defers non-essential");

  // Low battery screen-off -> 60m, defer, no idle scan
  AdaptiveScheduler.SchedulePlan lowOff = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, false, 12, 3.0, 45 * 60_000L, 0, -1, "high"));
  ok(lowOff.intervalMin == AdaptiveScheduler.INTERVAL_LOW_OR_HOT_OFF && !lowOff.allowIdleScan, "low battery off -> 60m no scan");

  // Low battery screen-on -> 30m, defer, no idle scan
  AdaptiveScheduler.SchedulePlan lowOn = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, true, 15, 6.0, 0, 0, 0, "high"));
  ok(lowOn.intervalMin == AdaptiveScheduler.INTERVAL_MIN_ACTIVE && lowOn.deferNonEssential && !lowOn.allowIdleScan, "low battery on -> 30m defer");

  // Thermal pressure -> defer, no idle scan
  AdaptiveScheduler.SchedulePlan hotOff = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, false, 70, 2.0, 40 * 60_000L, 2, -1, "high"));
  ok(hotOff.intervalMin == AdaptiveScheduler.INTERVAL_LOW_OR_HOT_OFF && !hotOff.allowIdleScan, "thermal >=2 off -> 60m no scan");

  // Deep idle + high confidence + stable drain -> 90m, defer, allow idle scan
  AdaptiveScheduler.SchedulePlan deepStable = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, false, 75, 0.8, 45 * 60_000L, 0, 20 * 60_000L, "high"));
  ok(deepStable.intervalMin == AdaptiveScheduler.INTERVAL_DEEP_IDLE_STABLE, "deep idle stable -> 90m");
  ok(deepStable.deferNonEssential && deepStable.allowIdleScan, "deep idle stable allows idle scan and defers digest");

  // Deep idle + low confidence -> 60m
  AdaptiveScheduler.SchedulePlan deepLowConf = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, false, 75, 0.8, 45 * 60_000L, 0, -1, "low"));
  ok(deepLowConf.intervalMin == AdaptiveScheduler.INTERVAL_DEEP_IDLE_LOW_CONF, "deep idle low conf -> 60m");

  // Deep idle + high rate -> 60m
  AdaptiveScheduler.SchedulePlan deepHighRate = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, false, 75, 3.2, 45 * 60_000L, 0, -1, "high"));
  ok(deepHighRate.intervalMin == AdaptiveScheduler.INTERVAL_DEEP_IDLE_LOW_CONF, "deep idle high rate -> 60m");

  // Shallow screen off -> 45m
  AdaptiveScheduler.SchedulePlan shallowOff = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, false, 75, 1.0, 10 * 60_000L, 0, -1, "high"));
  ok(shallowOff.intervalMin == AdaptiveScheduler.INTERVAL_SCREEN_OFF && shallowOff.allowIdleScan, "shallow screen off -> 45m");

  // Screen on steady high confidence -> 45m
  AdaptiveScheduler.SchedulePlan steadyOn = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, true, 75, 4.5, 0, 0, 30 * 60_000L, "medium"));
  ok(steadyOn.intervalMin == AdaptiveScheduler.INTERVAL_STEADY_ACTIVE && !steadyOn.deferNonEssential && !steadyOn.allowIdleScan, "steady screen on -> 45m");

  // Screen on high drain / recent activity -> 30m
  AdaptiveScheduler.SchedulePlan activeOn = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, true, 75, 9.5, 0, 0, 2 * 60_000L, "high"));
  ok(activeOn.intervalMin == AdaptiveScheduler.INTERVAL_MIN_ACTIVE, "active high drain -> 30m");

  // Minimum JobScheduler interval guard
  ok(new AdaptiveScheduler.SchedulePlan(5, false, false, "test").intervalMin == 15, "interval clamped >= 15m");

  // Hysteresis
  ok(!AdaptiveScheduler.shouldReschedule(30, 35), "5m shift suppressed by hysteresis");
  ok(!AdaptiveScheduler.shouldReschedule(30, 44), "14m shift suppressed by hysteresis");
  ok(AdaptiveScheduler.shouldReschedule(30, 45), "15m shift triggers reschedule");
  ok(AdaptiveScheduler.shouldReschedule(0, 30), "unset period triggers reschedule");

  // Digest deferral
  ok(!AdaptiveScheduler.shouldRunDailyDigest(true, false, false, 23 * 3600_000L), "digest skipped < 24h");
  ok(!AdaptiveScheduler.shouldRunDailyDigest(false, false, true, 25 * 3600_000L), "digest deferred during deep idle at 25h");
  ok(AdaptiveScheduler.shouldRunDailyDigest(true, false, true, 25 * 3600_000L), "digest runs screen-on at 25h");
  ok(AdaptiveScheduler.shouldRunDailyDigest(false, true, true, 25 * 3600_000L), "digest runs while charging at 25h");
  ok(AdaptiveScheduler.shouldRunDailyDigest(false, false, true, 36 * 3600_000L), "digest runs overdue at 36h even idle");
 }

 private static void testCommandCacheTtlAndInvalidation() {
  ok(CommandCache.ttlForCommand("dumpsys batterystats --charged") == CommandCache.TTL_BATTERYSTATS_MS, "batterystats TTL 5m");
  ok(CommandCache.ttlForCommand("dumpsys battery") == CommandCache.TTL_BATTERY_MS, "battery TTL 30s");
  ok(CommandCache.ttlForCommand("dumpsys power") == CommandCache.TTL_POWER_IDLE_MS, "power TTL 60s");
  ok(CommandCache.ttlForCommand("dumpsys alarm") == CommandCache.TTL_ALARM_JOBS_MS, "alarm TTL 2m");
  ok(CommandCache.ttlForCommand("pm list packages -U") == CommandCache.TTL_PACKAGES_MS, "pm list TTL 10m");
  ok(CommandCache.ttlForCommand("am get-standby-bucket com.example") == CommandCache.TTL_STANDBY_BUCKET_MS, "get-standby TTL 60s");
  ok(CommandCache.ttlForCommand("am set-standby-bucket com.example rare") == 0L, "mutating set-standby never cached");

  AtomicLong now = new AtomicLong(1_000_000L);
  AtomicInteger runs = new AtomicInteger();
  CommandCache<String> cache = new CommandCache<>(now::get, v -> v != null && v.startsWith("OK:"), 16);

  // First call misses and caches
  CommandCache.ExecutionResult<String> r1 = cache.execute("dumpsys battery", false, "BACKOFF", () -> {
   runs.incrementAndGet();
   return "OK:v1";
  });
  ok(!r1.fromCache && "OK:v1".equals(r1.value) && runs.get() == 1, "first call executes");

  // Second call within TTL hits cache
  now.addAndGet(15_000L);
  CommandCache.ExecutionResult<String> r2 = cache.execute("dumpsys battery", false, "BACKOFF", () -> {
   runs.incrementAndGet();
   return "OK:v2";
  });
  ok(r2.fromCache && "OK:v1".equals(r2.value) && runs.get() == 1, "call within TTL hits cache");

  // Expiration: NEVER return stale entry as fresh
  now.addAndGet(20_000L); // total 35s > 30s TTL
  CommandCache.ExecutionResult<String> r3 = cache.execute("dumpsys battery", false, "BACKOFF", () -> {
   runs.incrementAndGet();
   return "OK:v3";
  });
  ok(!r3.fromCache && "OK:v3".equals(r3.value) && runs.get() == 2, "expired entry refreshes instead of returning stale");

  // Bypass cache always executes
  CommandCache.ExecutionResult<String> r4 = cache.execute("dumpsys battery", true, "BACKOFF", () -> {
   runs.incrementAndGet();
   return "OK:v4";
  });
  ok(!r4.fromCache && "OK:v4".equals(r4.value) && runs.get() == 3, "bypassCache skips cached value");

  // Mutating command invalidates matching read entry
  cache.execute("am get-standby-bucket com.demo", false, "BACKOFF", () -> "OK:active");
  ok(cache.cacheSize() >= 2, "standby bucket cached");
  cache.execute("am set-standby-bucket com.demo rare", false, "BACKOFF", () -> "OK:set");
  AtomicInteger afterSet = new AtomicInteger();
  CommandCache.ExecutionResult<String> r5 = cache.execute("am get-standby-bucket com.demo", false, "BACKOFF", () -> {
   afterSet.incrementAndGet();
   return "OK:rare";
  });
  ok(!r5.fromCache && afterSet.get() == 1 && "OK:rare".equals(r5.value), "set-standby-bucket invalidates get-standby-bucket");

  // Prefix invalidation (charging transition invalidates batterystats)
  cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> "OK:bs1");
  cache.invalidatePrefix("dumpsys batterystats");
  AtomicInteger bsRuns = new AtomicInteger();
  CommandCache.ExecutionResult<String> bs2 = cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> {
   bsRuns.incrementAndGet();
   return "OK:bs2";
  });
  ok(!bs2.fromCache && bsRuns.get() == 1 && "OK:bs2".equals(bs2.value), "prefix invalidation clears batterystats");

  // Eviction cap
  CommandCache<String> small = new CommandCache<>(now::get, v -> v != null && v.startsWith("OK:"), 8);
  for (int i = 0; i < 12; i++) {
   final int idx = i;
   now.addAndGet(1L);
   small.execute("am get-standby-bucket com.app" + i, false, "BACKOFF", () -> "OK:" + idx);
  }
  ok(small.cacheSize() <= 8, "cache stays bounded at maxEntries");
 }

 private static void testCommandCacheBackoffAndRecovery() {
  ok(CommandCache.computeBackoffMs(0) == 0L, "0 failures -> 0ms backoff");
  ok(CommandCache.computeBackoffMs(1) == 10_000L, "1 failure -> 10s");
  ok(CommandCache.computeBackoffMs(2) == 20_000L, "2 failures -> 20s");
  ok(CommandCache.computeBackoffMs(3) == 40_000L, "3 failures -> 40s");
  ok(CommandCache.computeBackoffMs(20) == CommandCache.BACKOFF_MAX_MS, "backoff capped at 10m");

  AtomicLong now = new AtomicLong(500_000L);
  AtomicInteger runs = new AtomicInteger();
  CommandCache<String> cache = new CommandCache<>(now::get, v -> v != null && v.startsWith("OK:"), 16);

  // Failure triggers backoff
  CommandCache.ExecutionResult<String> f1 = cache.execute("dumpsys power", false, "BACKOFF", () -> {
   runs.incrementAndGet();
   return "ERR";
  });
  ok(!f1.blockedByBackoff && runs.get() == 1 && cache.isCommandInBackoff("dumpsys power"), "first failure arms backoff");

  // Within 10s backoff window -> blocked without calling runner
  now.addAndGet(5_000L);
  CommandCache.ExecutionResult<String> b1 = cache.execute("dumpsys power", false, "BACKOFF", () -> {
   runs.incrementAndGet();
   return "OK:should-not-run";
  });
  ok(b1.blockedByBackoff && "BACKOFF".equals(b1.value) && runs.get() == 1, "backoff blocks repeat execution");

  // After 10s -> retries and fails -> escalates to 20s backoff
  now.addAndGet(6_000L);
  cache.execute("dumpsys power", false, "BACKOFF", () -> {
   runs.incrementAndGet();
   return "ERR";
  });
  ok(runs.get() == 2 && cache.consecutiveFailures("dumpsys power") == 2, "second failure escalates count");
  now.addAndGet(15_000L);
  ok(cache.isCommandInBackoff("dumpsys power"), "15s < 20s escalated backoff still active");

  // After 20s -> succeeds and clears backoff
  now.addAndGet(6_000L);
  CommandCache.ExecutionResult<String> rec = cache.execute("dumpsys power", false, "BACKOFF", () -> {
   runs.incrementAndGet();
   return "OK:recovered";
  });
  ok(!rec.blockedByBackoff && "OK:recovered".equals(rec.value) && cache.consecutiveFailures("dumpsys power") == 0, "success clears backoff");

  // Transport backoff & recovery
  ok(!cache.isTransportInBackoff(), "transport initially healthy");
  cache.recordTransportFailure();
  ok(cache.isTransportInBackoff(), "transport failure enters backoff");
  now.addAndGet(11_000L);
  ok(!cache.isTransportInBackoff(), "transport backoff expires after 10s");
  cache.recordTransportFailure();
  ok(cache.isTransportInBackoff(), "second transport failure enters 20s backoff");
  cache.recordTransportSuccess();
  ok(!cache.isTransportInBackoff(), "transport success immediately recovers");
 }

 private static void testCommandCacheConcurrentDedup() throws Exception {
  AtomicLong now = new AtomicLong(1_000L);
  AtomicInteger runs = new AtomicInteger();
  CountDownLatch entered = new CountDownLatch(1);
  CountDownLatch release = new CountDownLatch(1);
  CommandCache<String> cache = new CommandCache<>(now::get, v -> v != null && v.startsWith("OK:"), 16);

  int threads = 6;
  ExecutorService pool = Executors.newFixedThreadPool(threads);
  List<Future<CommandCache.ExecutionResult<String>>> futures = new ArrayList<>();
  try {
   futures.add(pool.submit(() -> cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> {
    runs.incrementAndGet();
    entered.countDown();
    release.await(5, TimeUnit.SECONDS);
    return "OK:shared";
   })));
   ok(entered.await(5, TimeUnit.SECONDS), "leader entered execution");
   for (int i = 1; i < threads; i++) {
    futures.add(pool.submit(() -> cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> {
     runs.incrementAndGet();
     return "OK:duplicate";
    })));
   }
   Thread.sleep(60L);
   release.countDown();

   int dedupedCount = 0;
   for (Future<CommandCache.ExecutionResult<String>> f : futures) {
    CommandCache.ExecutionResult<String> r = f.get(5, TimeUnit.SECONDS);
    ok("OK:shared".equals(r.value), "all concurrent callers receive leader result");
    if (r.deduped) dedupedCount++;
   }
   ok(runs.get() == 1, "concurrent identical requests execute exactly once");
   ok(dedupedCount == threads - 1, "all followers marked deduped");
  } finally {
   pool.shutdownNow();
  }
 }

 private static void testPerfMonitorMetricsAndFormatting() {
  PerfMonitor.reset();
  PerfMonitor.Snapshot empty = PerfMonitor.snapshot();
  ok(empty.cacheHitRatioPct() == -1.0, "empty cache hit ratio is -1");
  ok(empty.estimatedOverheadPct() == -1.0, "empty overhead ratio is -1");

  PerfMonitor.recordSampleAttempt();
  PerfMonitor.recordSampleRecorded();
  PerfMonitor.recordSampleAttempt();
  PerfMonitor.recordSampleSkipped();
  PerfMonitor.recordOptimizationRun();
  PerfMonitor.recordOptimizationSkipped();
  PerfMonitor.recordOptimizationFailed();
  PerfMonitor.recordShizukuCall();
  PerfMonitor.recordShizukuCacheMiss();
  PerfMonitor.recordShizukuCacheHit();
  PerfMonitor.recordShizukuDeduped();
  PerfMonitor.recordShizukuBackoffSkip();
  PerfMonitor.recordShizukuFailure();
  PerfMonitor.recordBatteryStatsCollection();
  PerfMonitor.recordSqliteRead();
  PerfMonitor.recordSqliteWrite();
  PerfMonitor.recordSqliteCacheHit();
  PerfMonitor.recordSettingsWrite();
  PerfMonitor.recordSettingsSkippedUnchanged();
  PerfMonitor.recordWidgetUpdate();
  PerfMonitor.recordWidgetSkippedUnchanged();
  PerfMonitor.recordScheduleIntervalMin(90);
  PerfMonitor.recordBgDurationMs(10);
  PerfMonitor.recordBgDurationMs(30);

  PerfMonitor.Snapshot s = PerfMonitor.snapshot();
  ok(s.sampleAttempts == 2 && s.sampleRecorded == 1 && s.sampleSkipped == 1, "sample counters tracked");
  ok(s.optRuns == 1 && s.optSkipped == 1 && s.optFailed == 1, "opt counters tracked");
  ok(s.shizukuCalls == 1 && s.batteryStatsCollections == 1, "shizuku/batterystats counters tracked");
  ok(Math.abs(s.cacheHitRatioPct() - (200.0 / 3.0)) < 0.01, "cache hit ratio includes hits+deduped");
  ok(s.sqliteReads == 1 && s.sqliteWrites == 1 && s.sqliteCacheHits == 1, "sqlite counters tracked");
  ok(s.settingsWrites == 1 && s.settingsSkippedUnchanged == 1, "settings dedup counters tracked");
  ok(s.widgetUpdates == 1 && s.widgetSkippedUnchanged == 1, "widget dedup counters tracked");
  ok(s.lastScheduleIntervalMin == 90, "schedule interval tracked");
  ok(s.bgRuns == 2 && s.bgTotalMs == 40 && s.bgMaxMs == 30 && Math.abs(s.avgBgMs() - 20.0) < 0.01, "bg duration stats accurate");
  ok(s.monitorOverheadNs > 0L && s.estimatedOverheadPct() >= 0.0, "overhead tracked and non-negative");

  String summary = PerfMonitor.formatSummary(s);
  ok(summary.contains(Lang.pick("[Measured session counters]", "[عدّادات مقاسة للجلسة]")), "summary labels measured section");
  ok(summary.contains(Lang.pick("[Estimate]", "[تقدير]")), "summary labels estimate section");
  ok(summary.contains(Lang.pick("No battery savings are inferred", "لا تُستنتج أي نسبة توفير بطارية")), "summary disclaims fabricated savings");
  PerfMonitor.reset();
  ok(PerfMonitor.snapshot().sampleAttempts == 0, "reset clears counters");
 }

 private static void testAdaptiveSchedulerStateConsistency() {
  // Missing OS job must return 0 and force reschedule even with stale persisted interval
  int missing = AdaptiveScheduler.effectiveIntervalMin(false, 90 * 60_000L, 90);
  ok(missing == 0, "missing pending job returns 0");
  ok(AdaptiveScheduler.shouldReschedule(missing, AdaptiveScheduler.INTERVAL_DEEP_IDLE_STABLE),
   "missing pending job forces reschedule");

  // OS JobScheduler interval wins over stale SharedPreferences (e.g. after toggle/reboot/tile)
  int afterReset = AdaptiveScheduler.effectiveIntervalMin(true, 30 * 60_000L, 90);
  ok(afterReset == 30, "OS interval 30m overrides stale persisted 90m");
  ok(AdaptiveScheduler.shouldReschedule(afterReset, 90),
   "reschedule fires when OS has 30m despite stale persisted 90m");

  // Sub-15m interval clamped to JobScheduler minimum
  ok(AdaptiveScheduler.effectiveIntervalMin(true, 5 * 60_000L, 60) == 15,
   "sub-15m pending interval clamped to 15m");

  // Unknown pendingIntervalMs falls back to persisted interval
  ok(AdaptiveScheduler.effectiveIntervalMin(true, 0L, 60) == 60,
   "unknown pending ms falls back to persisted 60m");
  ok(AdaptiveScheduler.effectiveIntervalMin(true, -1L, 0) == 0,
   "unknown pending ms and unset persisted returns 0");
 }

 private static void testCommandCacheInFlightInvalidationRace() throws Exception {
  AtomicLong now = new AtomicLong(10_000L);
  CommandCache<String> cache = new CommandCache<>(now::get, v -> v != null && v.startsWith("OK:"), 16);
  ExecutorService pool = Executors.newFixedThreadPool(4);
  try {
   // 1) invalidatePrefix while Flight A is running; Flight B starts fresh and finishes BEFORE Flight A
   CountDownLatch aEntered = new CountDownLatch(1);
   CountDownLatch aRelease = new CountDownLatch(1);
   Future<CommandCache.ExecutionResult<String>> fA = pool.submit(() ->
    cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> {
     aEntered.countDown();
     aRelease.await(5, TimeUnit.SECONDS);
     return "OK:stale-A";
    }));
   ok(aEntered.await(5, TimeUnit.SECONDS), "flight A entered");
   ok(cache.inFlightSize() == 1, "flight A registered inFlight");

   // Charging transition invalidates batterystats while Flight A is mid-execution
   cache.invalidatePrefix("dumpsys batterystats");
   ok(cache.inFlightSize() == 0 && cache.cacheSize() == 0, "invalidatePrefix clears cache and inFlight");

   // Post-invalidation Flight B must NOT join stale Flight A
   CommandCache.ExecutionResult<String> rB = cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> "OK:fresh-B");
   ok(!rB.deduped && "OK:fresh-B".equals(rB.value), "post-invalidation caller runs fresh instead of joining stale flight A");

   // Now stale Flight A finishes AFTER Flight B cached OK:fresh-B
   aRelease.countDown();
   CommandCache.ExecutionResult<String> rA = fA.get(5, TimeUnit.SECONDS);
   ok("OK:stale-A".equals(rA.value), "flight A completes without hanging");

   // Cache must still hold OK:fresh-B (never poisoned by stale Flight A)
   CommandCache.ExecutionResult<String> check = cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> "OK:unexpected");
   ok(check.fromCache && "OK:fresh-B".equals(check.value), "stale flight A did not overwrite fresh cached B");

   // 2) invalidateAll during failing in-flight call must not cache or poison backoff
   CountDownLatch fEntered = new CountDownLatch(1);
   CountDownLatch fRelease = new CountDownLatch(1);
   Future<CommandCache.ExecutionResult<String>> fFail = pool.submit(() ->
    cache.execute("dumpsys power", false, "BACKOFF", () -> {
     fEntered.countDown();
     fRelease.await(5, TimeUnit.SECONDS);
     return "ERR:obsolete";
    }));
   ok(fEntered.await(5, TimeUnit.SECONDS), "failing flight entered");
   cache.invalidateAll();
   fRelease.countDown();
   fFail.get(5, TimeUnit.SECONDS);
   ok(!cache.isCommandInBackoff("dumpsys power"), "invalidated failing flight does not arm backoff");
   ok(cache.cacheSize() == 0 && cache.inFlightSize() == 0, "invalidateAll leaves cache and inFlight clean");

   // 3) Mutating am set-standby-bucket while am get-standby-bucket is in flight
   CountDownLatch gEntered = new CountDownLatch(1);
   CountDownLatch gRelease = new CountDownLatch(1);
   Future<CommandCache.ExecutionResult<String>> fGet = pool.submit(() ->
    cache.execute("am get-standby-bucket com.demo", false, "BACKOFF", () -> {
     gEntered.countDown();
     gRelease.await(5, TimeUnit.SECONDS);
     return "OK:active-stale";
    }));
   ok(gEntered.await(5, TimeUnit.SECONDS), "get-standby flight entered");
   CommandCache.ExecutionResult<String> rSet = cache.execute("am set-standby-bucket com.demo rare", false, "BACKOFF", () -> "OK:set");
   ok(!rSet.fromCache && "OK:set".equals(rSet.value), "mutating set-standby-bucket succeeds");
   gRelease.countDown();
   fGet.get(5, TimeUnit.SECONDS);
   ok(cache.cacheSize() == 0, "pre-mutation in-flight read did not poison cache");
   AtomicInteger afterMutRuns = new AtomicInteger();
   CommandCache.ExecutionResult<String> afterMut = cache.execute("am get-standby-bucket com.demo", false, "BACKOFF", () -> {
    afterMutRuns.incrementAndGet();
    return "OK:rare";
   });
   ok(!afterMut.fromCache && afterMutRuns.get() == 1 && "OK:rare".equals(afterMut.value),
    "read after mutation fetches fresh rare bucket");

   // 4) bypassCache supersedes older in-flight execution so older flight cannot overwrite cache
   CountDownLatch oldEntered = new CountDownLatch(1);
   CountDownLatch oldRelease = new CountDownLatch(1);
   Future<CommandCache.ExecutionResult<String>> fOld = pool.submit(() ->
    cache.execute("dumpsys battery", false, "BACKOFF", () -> {
     oldEntered.countDown();
     oldRelease.await(5, TimeUnit.SECONDS);
     return "OK:old";
    }));
   ok(oldEntered.await(5, TimeUnit.SECONDS), "old flight entered");
   CommandCache.ExecutionResult<String> rBypass = cache.execute("dumpsys battery", true, "BACKOFF", () -> "OK:bypass-new");
   ok(!rBypass.deduped && "OK:bypass-new".equals(rBypass.value), "bypassCache executes fresh without joining older flight");
   oldRelease.countDown();
   fOld.get(5, TimeUnit.SECONDS);
   CommandCache.ExecutionResult<String> postBypass = cache.execute("dumpsys battery", false, "BACKOFF", () -> "OK:unexpected");
   ok(postBypass.fromCache && "OK:bypass-new".equals(postBypass.value), "superseded older flight did not overwrite bypassCache result");
  } finally {
   pool.shutdownNow();
  }
 }
}
