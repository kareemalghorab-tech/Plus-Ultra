package eg.kareem.pulse;

import java.util.*;
import java.util.concurrent.*;

/**
 * Pure-Java command caching, TTL, invalidation, in-flight deduplication, and
 * exponential backoff coordinator for Shizuku/DUMP execution (Phase 2).
 *
 * Guarantees:
 * - Never returns expired entries as fresh.
 * - Never caches mutating commands (e.g. `am set-standby-bucket`).
 * - Deduplicates concurrent identical cacheable requests onto a single execution.
 * - Applies bounded exponential backoff after repeated failures.
 */
final class CommandCache<V> {
 static final long TTL_BATTERYSTATS_MS = 5 * 60_000L;
 static final long TTL_BATTERY_MS = 30_000L;
 static final long TTL_POWER_IDLE_MS = 60_000L;
 static final long TTL_ALARM_JOBS_MS = 2 * 60_000L;
 static final long TTL_PACKAGES_MS = 10 * 60_000L;
 static final long TTL_STANDBY_BUCKET_MS = 60_000L;

 static final long BACKOFF_BASE_MS = 10_000L;
 static final long BACKOFF_MAX_MS = 10 * 60_000L;

 interface ResultProbe<V> {
  boolean isSuccess(V value);
 }

 interface Clock {
  long nowMs();
 }

 static final class CacheEntry<V> {
  final V value;
  final long storedAtMs;
  final long ttlMs;

  CacheEntry(V value, long storedAtMs, long ttlMs) {
   this.value = value;
   this.storedAtMs = storedAtMs;
   this.ttlMs = ttlMs;
  }

  boolean isFresh(long nowMs) {
   return ttlMs > 0L && nowMs >= storedAtMs && (nowMs - storedAtMs) < ttlMs;
  }
 }

 static final class ExecutionResult<V> {
  final V value;
  final boolean fromCache;
  final boolean deduped;
  final boolean blockedByBackoff;

  ExecutionResult(V value, boolean fromCache, boolean deduped, boolean blockedByBackoff) {
   this.value = value;
   this.fromCache = fromCache;
   this.deduped = deduped;
   this.blockedByBackoff = blockedByBackoff;
  }
 }

 private static final class BackoffState {
  int consecutiveFailures = 0;
  long blockedUntilMs = 0L;
 }

 private static final class InFlight<V> {
  final CompletableFuture<V> future = new CompletableFuture<>();
  boolean invalidated = false; // Guarded by lock
 }

 private final Object lock = new Object();
 private final Map<String, CacheEntry<V>> cache = new HashMap<>();
 private final Map<String, InFlight<V>> inFlight = new HashMap<>();
 private final Map<String, BackoffState> backoffs = new HashMap<>();
 private final BackoffState transportBackoff = new BackoffState();
 private final Clock clock;
 private final ResultProbe<V> probe;
 private final int maxEntries;

 CommandCache(Clock clock, ResultProbe<V> probe, int maxEntries) {
  this.clock = clock;
  this.probe = probe;
  this.maxEntries = Math.max(8, maxEntries);
 }

 static long ttlForCommand(String cmdLine) {
  if (cmdLine == null) return 0L;
  String c = cmdLine.trim();
  if (c.startsWith("am set-standby-bucket ")) return 0L; // mutating command
  if (c.startsWith("am get-standby-bucket ")) return TTL_STANDBY_BUCKET_MS;
  if (c.startsWith("pm list packages")) return TTL_PACKAGES_MS;
  if (c.startsWith("dumpsys batterystats")) return TTL_BATTERYSTATS_MS;
  if (c.equals("dumpsys battery")) return TTL_BATTERY_MS;
  if (c.equals("dumpsys power") || c.equals("dumpsys deviceidle")) return TTL_POWER_IDLE_MS;
  if (c.equals("dumpsys alarm") || c.equals("dumpsys jobscheduler")) return TTL_ALARM_JOBS_MS;
  return 0L;
 }

 static String invalidationKeyFor(String cmdLine) {
  if (cmdLine == null) return null;
  String c = cmdLine.trim();
  if (c.startsWith("am set-standby-bucket ")) {
   String[] parts = c.split("\\s+");
   if (parts.length >= 3) return "am get-standby-bucket " + parts[2];
  }
  return null;
 }

 static long computeBackoffMs(int consecutiveFailures) {
  if (consecutiveFailures <= 0) return 0L;
  int shift = Math.min(10, consecutiveFailures - 1);
  long delay = BACKOFF_BASE_MS * (1L << shift);
  return Math.min(BACKOFF_MAX_MS, delay);
 }

 boolean isTransportInBackoff() {
  long now = clock.nowMs();
  synchronized (lock) {
   return now < transportBackoff.blockedUntilMs;
  }
 }

 void recordTransportFailure() {
  long now = clock.nowMs();
  synchronized (lock) {
   transportBackoff.consecutiveFailures++;
   transportBackoff.blockedUntilMs = now + computeBackoffMs(transportBackoff.consecutiveFailures);
  }
 }

 void recordTransportSuccess() {
  synchronized (lock) {
   transportBackoff.consecutiveFailures = 0;
   transportBackoff.blockedUntilMs = 0L;
  }
 }

 boolean isCommandInBackoff(String key) {
  long now = clock.nowMs();
  synchronized (lock) {
   BackoffState bs = backoffs.get(key);
   return bs != null && now < bs.blockedUntilMs;
  }
 }

 int consecutiveFailures(String key) {
  synchronized (lock) {
   BackoffState bs = backoffs.get(key);
   return bs == null ? 0 : bs.consecutiveFailures;
  }
 }

 void invalidate(String key) {
  if (key == null) return;
  synchronized (lock) {
   cache.remove(key);
   InFlight<V> f = inFlight.remove(key);
   if (f != null) f.invalidated = true;
  }
 }

 void invalidatePrefix(String prefix) {
  if (prefix == null) return;
  synchronized (lock) {
   Iterator<String> it = cache.keySet().iterator();
   while (it.hasNext()) {
    if (it.next().startsWith(prefix)) it.remove();
   }
   Iterator<Map.Entry<String, InFlight<V>>> fit = inFlight.entrySet().iterator();
   while (fit.hasNext()) {
    Map.Entry<String, InFlight<V>> e = fit.next();
    if (e.getKey().startsWith(prefix)) {
     e.getValue().invalidated = true;
     fit.remove();
    }
   }
  }
 }

 void invalidateAll() {
  synchronized (lock) {
   cache.clear();
   for (InFlight<V> f : inFlight.values()) f.invalidated = true;
   inFlight.clear();
  }
 }

 void resetBackoffs() {
  synchronized (lock) {
   backoffs.clear();
   transportBackoff.consecutiveFailures = 0;
   transportBackoff.blockedUntilMs = 0L;
  }
 }

 int cacheSize() {
  synchronized (lock) { return cache.size(); }
 }

 int inFlightSize() {
  synchronized (lock) { return inFlight.size(); }
 }

 /**
  * Executes a command through cache + in-flight dedup + backoff.
  * Returns {@code backoffFallback} immediately when in failure backoff.
  * Guarantees invalidated in-flight executions cannot poison the cache,
  * replace newer flights, or attract post-invalidation callers.
  */
 ExecutionResult<V> execute(String key, boolean bypassCache, V backoffFallback, Callable<V> runner) {
  long ttl = ttlForCommand(key);
  long now = clock.nowMs();
  boolean cacheable = ttl > 0L;

  // Mutating commands always bypass cache and invalidate related reads & in-flight flights.
  String invKey = invalidationKeyFor(key);
  if (!cacheable) {
   if (invKey != null) invalidate(invKey);
   V val;
   try {
    val = runner.call();
   } catch (Exception ex) {
    val = backoffFallback;
   }
   if (invKey != null) invalidate(invKey);
   return new ExecutionResult<>(val, false, false, false);
  }

  InFlight<V> existingFlight = null;
  InFlight<V> ownFlight = null;

  synchronized (lock) {
   if (!bypassCache) {
    CacheEntry<V> ce = cache.get(key);
    if (ce != null) {
     if (ce.isFresh(now)) {
      return new ExecutionResult<>(ce.value, true, false, false);
     }
     cache.remove(key); // Never return stale entries as fresh.
    }

    BackoffState bs = backoffs.get(key);
    if (bs != null && now < bs.blockedUntilMs) {
     return new ExecutionResult<>(backoffFallback, false, false, true);
    }

    existingFlight = inFlight.get(key);
    if (existingFlight == null) {
     ownFlight = new InFlight<>();
     inFlight.put(key, ownFlight);
    }
   } else {
    // Explicit bypass supersedes any earlier in-flight execution so it cannot write stale data.
    InFlight<V> prev = inFlight.get(key);
    if (prev != null) prev.invalidated = true;
    ownFlight = new InFlight<>();
    inFlight.put(key, ownFlight);
   }
  }

  if (existingFlight != null) {
   try {
    V shared = existingFlight.future.get(20, TimeUnit.SECONDS);
    return new ExecutionResult<>(shared, false, true, false);
   } catch (Exception ex) {
    return new ExecutionResult<>(backoffFallback, false, true, false);
   }
  }

  V result = backoffFallback;
  try {
   V produced = runner.call();
   if (produced != null) result = produced;
  } catch (Exception ignored) {
   result = backoffFallback;
  } finally {
   long doneNow = clock.nowMs();
   boolean ok = result != null && probe.isSuccess(result);
   synchronized (lock) {
    if (inFlight.get(key) == ownFlight) {
     inFlight.remove(key);
    }
    if (!ownFlight.invalidated) {
     if (ok) {
      backoffs.remove(key);
      evictIfFullLocked(doneNow);
      cache.put(key, new CacheEntry<>(result, doneNow, ttl));
     } else {
      BackoffState bs = backoffs.computeIfAbsent(key, k -> new BackoffState());
      bs.consecutiveFailures++;
      bs.blockedUntilMs = doneNow + computeBackoffMs(bs.consecutiveFailures);
     }
    }
   }
   ownFlight.future.complete(result);
  }
  return new ExecutionResult<>(result, false, false, false);
 }

 private void evictIfFullLocked(long nowMs) {
  if (cache.size() < maxEntries) return;
  Iterator<Map.Entry<String, CacheEntry<V>>> it = cache.entrySet().iterator();
  while (it.hasNext()) {
   if (!it.next().getValue().isFresh(nowMs)) it.remove();
  }
  if (cache.size() >= maxEntries) {
   String oldestKey = null;
   long oldestTs = Long.MAX_VALUE;
   for (Map.Entry<String, CacheEntry<V>> e : cache.entrySet()) {
    if (e.getValue().storedAtMs < oldestTs) {
     oldestTs = e.getValue().storedAtMs;
     oldestKey = e.getKey();
    }
   }
   if (oldestKey != null) cache.remove(oldestKey);
  }
 }
}
