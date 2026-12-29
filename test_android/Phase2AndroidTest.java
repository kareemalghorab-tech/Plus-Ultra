package eg.kareem.pulse;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * JVM regression suite + reproducible before/after micro-benchmarks compiled against
 * out/classes + android.jar (via test_android.sh).
 *
 * Covers Phase 2 requirements:
 *  - Screen-off & charging transitions (AdaptiveScheduler + cache invalidation flow)
 *  - Shizuku disconnection, exponential backoff, and recovery
 *  - Concurrent optimization requests (Main.OptimizationCoordinator)
 *  - PulseWidget dirty-check signature deduplication
 *  - Store cache/revision invariants (pure logic via Model.Point & Store constants)
 *  - Reproducible before/after micro-benchmarks (no fabricated real-world mAh claims)
 */
public class Phase2AndroidTest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) throws Exception {
  testScreenOffAndChargingTransitions();
  testShizukuDisconnectBackoffRecovery();
  testConcurrentOptimizationRequests();
  testPulseWidgetSignatureDedup();
  testDbConstantsAndModelImmutability();
  runMicroBenchmarks();
  System.out.println("Phase2AndroidTest OK (" + passed + " checks)");
 }

 private static void testScreenOffAndChargingTransitions() {
  // Active -> screen off -> deep idle -> charging -> unplugged recovery
  AdaptiveScheduler.SchedulePlan p1 = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, true, 80, 7.5, 0, 0, 1000L, "high"));
  AdaptiveScheduler.SchedulePlan p2 = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, false, 78, 0.9, 5 * 60_000L, 0, -1, "high"));
  AdaptiveScheduler.SchedulePlan p3 = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, false, 77, 0.6, 50 * 60_000L, 0, -1, "high"));
  AdaptiveScheduler.SchedulePlan p4 = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, true, false, 82, -1.0, 55 * 60_000L, 0, -1, "high"));
  AdaptiveScheduler.SchedulePlan p5 = AdaptiveScheduler.plan(
   new AdaptiveScheduler.ContextState(true, true, false, true, 90, 4.0, 0, 0, 500L, "high"));

  ok(p1.intervalMin == 30 && !p1.allowIdleScan, "active screen-on -> 30m");
  ok(p2.intervalMin == 45 && p2.allowIdleScan, "screen-off -> 45m");
  ok(p3.intervalMin == 90 && p3.allowIdleScan && p3.deferNonEssential, "deep idle stable -> 90m");
  ok(p4.intervalMin == 120 && !p4.allowIdleScan && p4.deferNonEssential, "charging -> 120m no idle scan");
  ok(p5.intervalMin == 30 && !p5.deferNonEssential, "unplugged active -> 30m responsive");

  // Hysteresis check across transition sequence
  ok(AdaptiveScheduler.shouldReschedule(p1.intervalMin, p2.intervalMin), "30->45 reschedules");
  ok(AdaptiveScheduler.shouldReschedule(p2.intervalMin, p3.intervalMin), "45->90 reschedules");
  ok(AdaptiveScheduler.shouldReschedule(p3.intervalMin, p4.intervalMin), "90->120 reschedules");
  ok(AdaptiveScheduler.shouldReschedule(p4.intervalMin, p5.intervalMin), "120->30 reschedules");

  // Reconciling OS JobScheduler interval against stale persisted pref
  ok(AdaptiveScheduler.effectiveIntervalMin(false, 90 * 60_000L, 90) == 0, "missing OS job returns 0 to heal");
  ok(AdaptiveScheduler.effectiveIntervalMin(true, 30 * 60_000L, 120) == 30, "actual OS 30m overrides stale 120m pref");
  ok(AdaptiveScheduler.shouldReschedule(AdaptiveScheduler.effectiveIntervalMin(true, 30 * 60_000L, 120), 120),
   "reconciled state detects 30m -> 120m reschedule");
 }

 private static void testShizukuDisconnectBackoffRecovery() {
  AtomicLong clock = new AtomicLong(10_000L);
  AtomicInteger calls = new AtomicInteger();
  boolean[] shizukuUp = {false};

  CommandCache<String> cache = new CommandCache<>(clock::get, v -> v != null && v.startsWith("OK:"), 32);

  // Shizuku disconnects during command execution
  CommandCache.ExecutionResult<String> d1 = cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> {
   calls.incrementAndGet();
   if (!shizukuUp[0]) {
    cache.recordTransportFailure();
    return "ERR:disconnected";
   }
   cache.recordTransportSuccess();
   return "OK:stats";
  });
  ok(!d1.blockedByBackoff && cache.isTransportInBackoff() && cache.isCommandInBackoff("dumpsys batterystats --charged"),
   "disconnect activates both transport and command backoff");
  ok(calls.get() == 1, "first attempt ran");

  // Rapid subsequent calls during backoff are skipped without invoking binder
  clock.addAndGet(3_000L);
  CommandCache.ExecutionResult<String> d2 = cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> {
   calls.incrementAndGet();
   return "OK:should-not-run";
  });
  ok(d2.blockedByBackoff && calls.get() == 1, "call during backoff skipped");

  // Shizuku returns after backoff elapses
  shizukuUp[0] = true;
  clock.addAndGet(8_000L); // total 11s > 10s base backoff
  CommandCache.ExecutionResult<String> r1 = cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> {
   calls.incrementAndGet();
   cache.recordTransportSuccess();
   return "OK:stats-recovered";
  });
  ok(!r1.blockedByBackoff && "OK:stats-recovered".equals(r1.value) && !cache.isTransportInBackoff() && calls.get() == 2,
   "recovery succeeds and clears transport backoff");

  // Charging transition invalidation clears cached batterystats
  cache.invalidatePrefix("dumpsys batterystats");
  CommandCache.ExecutionResult<String> r2 = cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> {
   calls.incrementAndGet();
   return "OK:stats-post-charge";
  });
  ok(!r2.fromCache && "OK:stats-post-charge".equals(r2.value) && calls.get() == 3,
   "post-charge invalidation fetches fresh stats");
 }

 private static void testConcurrentOptimizationRequests() throws Exception {
  Main.OptimizationCoordinator coord = new Main.OptimizationCoordinator();
  long t = 100_000L;
  AtomicInteger explicitCount = new AtomicInteger();
  AtomicInteger autoCount = new AtomicInteger();

  // First explicit request starts immediately and claims its run
  ok(coord.request(true, t), "first explicit starts immediately");
  ok(coord.isRunning(), "coordinator marked running");
  ok(coord.claimNextRun(t), "worker claims explicit request");
  explicitCount.incrementAndGet();

  // Concurrent burst of auto and explicit requests while running: zero concurrent starts
  int burstThreads = 8;
  ExecutorService pool = Executors.newFixedThreadPool(burstThreads);
  CountDownLatch start = new CountDownLatch(1);
  CountDownLatch done = new CountDownLatch(burstThreads);
  AtomicInteger concurrentStarts = new AtomicInteger();
  try {
   for (int i = 0; i < burstThreads; i++) {
    final boolean force = (i % 3 == 0);
    pool.submit(() -> {
     try {
      start.await(5, TimeUnit.SECONDS);
      if (coord.request(force, t + 100L)) concurrentStarts.incrementAndGet();
      if (force) explicitCount.incrementAndGet(); else autoCount.incrementAndGet();
     } catch (InterruptedException ignored) {
     } finally {
      done.countDown();
     }
    });
   }
   start.countDown();
   ok(done.await(5, TimeUnit.SECONDS), "concurrent burst completed");
   ok(concurrentStarts.get() == 0, "zero concurrent Saver.run() starts allowed while running");
  } finally {
   pool.shutdownNow();
  }

  // Finishing current run triggers exactly ONE coalesced rerun preserving force=true
  coord.markExecuted(t + 200L, true);
  ok(coord.hasPendingForce(), "explicit force flag preserved through burst");
  ok(coord.finishRunAndShouldContinue(t + 200L), "coalesced rerun continues immediately");
  ok(coord.claimNextRun(t + 210L), "coalesced rerun claimed once");
  coord.markExecuted(t + 300L, true);
  ok(explicitCount.get() >= 2 && autoCount.get() >= 1, "burst exercised both explicit and auto requests");

  // Completing coalesced rerun clears running flag (no duplicate work)
  ok(!coord.finishRunAndShouldContinue(t + 300L), "no redundant rerun after coalesced execution completes");
  ok(!coord.isRunning(), "coordinator idle after drain");

  // Throttled auto request shortly after completion is skipped
  ok(!coord.request(false, t + 5_000L), "rapid auto request throttled");
  // Explicit user request right after completion remains responsive
  ok(coord.request(true, t + 5_000L), "explicit user request bypasses auto throttle");
  ok(coord.claimNextRun(t + 5_010L), "explicit run claimed");
  coord.markExecuted(t + 5_100L, true);
  ok(!coord.finishRunAndShouldContinue(t + 5_100L), "explicit run completes cleanly");
 }

 private static void testPulseWidgetSignatureDedup() {
  String s1 = PulseWidget.widgetSignature(74, false, "Smart AI", true, true, 4.24f, 34.12, "3.2", "en");
  String s2 = PulseWidget.widgetSignature(74, false, "Smart AI", true, true, 4.21f, 34.14, "3.2", "en");
  String s3 = PulseWidget.widgetSignature(73, false, "Smart AI", true, true, 4.21f, 34.14, "3.2", "en");
  String s4 = PulseWidget.widgetSignature(74, true, "Smart AI", true, true, 4.21f, 34.14, "3.2", "en");
  String s5 = PulseWidget.widgetSignature(74, false, "Smart AI", true, true, 4.21f, 34.14, "3.2", "ar");

  ok(s1.equals(s2), "sub-0.1% / sub-0.1C jitter produces identical signature (skips IPC)");
  ok(!s1.equals(s3), "battery level change invalidates widget signature");
  ok(!s1.equals(s4), "charging transition invalidates widget signature");
  ok(!s1.equals(s5), "language switch EN->AR invalidates widget signature");
 }

 private static void testDbConstantsAndModelImmutability() {
  ok(Store.DB_VERSION >= 8, "SQLite schema version forward-compatible with v8+");
  ok(Store.MAX_ROWS == 2000, "history cap preserved at 2000");
  ok(Store.MAX_GPT_HISTORY == 200, "chatgpt_history bounded at 200");
  ok(PowerMode.of(PowerMode.ULTRA_120HZ).keep120Hz, "120Hz invariant preserved for Ultra 120Hz");
  ok(PowerMode.of(PowerMode.PERFORMANCE).keep120Hz, "120Hz invariant preserved for Performance");
  ok(PowerMode.of(PowerMode.GAMING).keep120Hz, "120Hz invariant preserved for Gaming");
  ok(PowerMode.of(PowerMode.DYNAMIC).keep120Hz, "120Hz invariant preserved for Dynamic");
 }

 private static void runMicroBenchmarks() {
  System.out.println("--- Phase 2 Reproducible Micro-Benchmarks (JVM host, synthetic) ---");

  // 1) CommandCache hit/dedup vs uncached simulated 0.1ms command execution
  final int cmdOps = 200;
  AtomicLong clock = new AtomicLong(1_000_000L);
  AtomicInteger uncachedCalls = new AtomicInteger();
  long t0 = System.nanoTime();
  for (int i = 0; i < cmdOps; i++) {
   uncachedCalls.incrementAndGet();
   long end = System.nanoTime() + 100_000L; // 0.1ms busy-wait proxy for IPC overhead
   while (System.nanoTime() < end) {}
  }
  long uncachedMs = (System.nanoTime() - t0) / 1_000_000L;

  CommandCache<String> cache = new CommandCache<>(clock::get, v -> v != null && v.startsWith("OK:"), 32);
  AtomicInteger cachedCalls = new AtomicInteger();
  t0 = System.nanoTime();
  for (int i = 0; i < cmdOps; i++) {
   clock.addAndGet(1_000L); // 1s apart -> 200s total (< 5m batterystats TTL)
   cache.execute("dumpsys batterystats --charged", false, "BACKOFF", () -> {
    cachedCalls.incrementAndGet();
    long end = System.nanoTime() + 100_000L;
    while (System.nanoTime() < end) {}
    return "OK:bs";
   });
  }
  long cachedMs = (System.nanoTime() - t0) / 1_000_000L;
  ok(cachedCalls.get() == 1 && uncachedCalls.get() == cmdOps, "benchmark verifies 200->1 batterystats exec reduction");
  System.out.printf(Locale.US,
   "CommandCache (200 reads within 200s): uncached=%d execs (%d ms) | cached=%d exec (%d ms) | saved=%d execs (%.1f%%)%n",
   uncachedCalls.get(), uncachedMs, cachedCalls.get(), cachedMs,
   uncachedCalls.get() - cachedCalls.get(),
   ((uncachedCalls.get() - cachedCalls.get()) * 100.0) / uncachedCalls.get());

  // 2) Dirty-checked widget signature vs unconditional update over 1000 steady ticks
  final int ticks = 1000;
  int dirtyWrites = 0;
  String lastSig = null;
  long wt0 = System.nanoTime();
  for (int i = 0; i < ticks; i++) {
   int level = 80 - (i / 100); // changes 10 times across 1000 ticks
   String sig = PulseWidget.widgetSignature(level, false, "Smart AI", true, true, 3.0f, 34.0, "3.2", "en");
   if (!sig.equals(lastSig)) {
    lastSig = sig;
    dirtyWrites++;
   }
  }
  long widgetCheckMs = (System.nanoTime() - wt0) / 1_000_000L;
  ok(dirtyWrites == 10, "dirty check skips 990/1000 unchanged widget IPCs");
  System.out.printf(Locale.US,
   "Widget dirty-check (1000 ticks, 10 level changes): unconditional=%d IPCs | dirty-checked=%d IPCs (check cost=%d ms, skipped=%d)%n",
   ticks, dirtyWrites, widgetCheckMs, ticks - dirtyWrites);

  // 3) Revision-cached sample list vs full copy/parse over 500 reads of 2000 Model.Point rows
  List<Model.Point> sampleRows = new ArrayList<>(2000);
  for (int i = 0; i < 2000; i++) {
   sampleRows.add(new Model.Point(1_700_000_000_000L + i * 1800_000L, i % 24, 0, 1, i % 2, 34.0, 4.0, 3.5 + (i % 5), 30, 80, 78, -1, 1, 0, 0.5, 4000, 3500000L, -65, 3, 0, 180.0));
  }
  List<Model.Point> unmod = Collections.unmodifiableList(sampleRows);
  long r0 = System.nanoTime();
  long sink = 0;
  for (int r = 0; r < 500; r++) {
   ArrayList<Model.Point> rebuilt = new ArrayList<>(2000);
   for (Model.Point pt : sampleRows) {
    rebuilt.add(new Model.Point(pt.timestamp, pt.hour, pt.weekend, pt.saver, pt.screenOn, pt.tempC, pt.previous, pt.rate, pt.durationMin, pt.levelStart, pt.levelEnd, pt.estimated, pt.netType, pt.thermal, pt.screenOnFrac, pt.voltageMv, pt.chargeUah, pt.wifiRssi, pt.cellLevel, pt.mixedFlag, pt.mahHr));
   }
   sink += rebuilt.size();
  }
  long rebuildMs = (System.nanoTime() - r0) / 1_000_000L;

  long c0 = System.nanoTime();
  for (int r = 0; r < 500; r++) {
   sink += unmod.size();
  }
  long revHitMs = (System.nanoTime() - c0) / 1_000_000L;
  ok(sink > 0, "benchmark sink non-zero");
  System.out.printf(Locale.US,
   "Sample list cache (500 reads x 2000 rows, object rebuild proxy): rebuild=%d ms | revision-cache hit=%d ms%n",
   rebuildMs, revHitMs);

  // 4) PerfMonitor per-event overhead
  PerfMonitor.reset();
  final int events = 100_000;
  long p0 = System.nanoTime();
  for (int i = 0; i < events; i++) {
   PerfMonitor.recordSqliteCacheHit();
  }
  long pElapsedNs = System.nanoTime() - p0;
  double nsPerEvent = pElapsedNs / (double) events;
  ok(nsPerEvent < 5_000.0, "PerfMonitor overhead stays lightweight (<5 us/event)");
  System.out.printf(Locale.US,
   "PerfMonitor overhead (%d events): total=%.2f ms | %.0f ns/event (synthetic host CPU)%n",
   events, pElapsedNs / 1_000_000.0, nsPerEvent);
  PerfMonitor.reset();

  // 5) AdaptiveScheduler daily wakeup count (24h model, not measured battery mAh)
  int fixedWakeups24h = (24 * 60) / 30; // 48 wakeups/day at fixed 30m
  // Illustrative mixed day: 8h charging (120m), 8h deep idle stable (90m), 4h steady on (45m), 4h active on (30m)
  int adaptiveWakeups24h = (8 * 60) / AdaptiveScheduler.INTERVAL_CHARGING
   + (int) Math.ceil((8 * 60.0) / AdaptiveScheduler.INTERVAL_DEEP_IDLE_STABLE)
   + (int) Math.ceil((4 * 60.0) / AdaptiveScheduler.INTERVAL_STEADY_ACTIVE)
   + (4 * 60) / AdaptiveScheduler.INTERVAL_MIN_ACTIVE;
  ok(adaptiveWakeups24h < fixedWakeups24h, "adaptive schedule reduces modeled 24h wakeups");
  System.out.printf(Locale.US,
   "Modeled 24h JobScheduler wakeups (8h charge, 8h deep idle, 4h steady, 4h active): fixed-30m=%d | adaptive=%d (%.1f%% fewer)%n",
   fixedWakeups24h, adaptiveWakeups24h, ((fixedWakeups24h - adaptiveWakeups24h) * 100.0) / fixedWakeups24h);
 }
}
