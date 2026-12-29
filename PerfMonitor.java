package eg.kareem.pulse;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight, lock-free internal self-consumption and overhead monitor (Phase 2).
 * Clearly separates directly measured operation counts/durations from estimated
 * monitoring overhead. Never fabricates battery savings or mAh attribution.
 */
final class PerfMonitor {
 private static final AtomicLong sampleAttempts = new AtomicLong();
 private static final AtomicLong sampleRecorded = new AtomicLong();
 private static final AtomicLong sampleSkipped = new AtomicLong();
 private static final AtomicLong optRuns = new AtomicLong();
 private static final AtomicLong optSkipped = new AtomicLong();
 private static final AtomicLong optFailed = new AtomicLong();
 private static final AtomicLong shizukuCalls = new AtomicLong();
 private static final AtomicLong shizukuCacheHits = new AtomicLong();
 private static final AtomicLong shizukuCacheMisses = new AtomicLong();
 private static final AtomicLong shizukuDeduped = new AtomicLong();
 private static final AtomicLong shizukuBackoffSkips = new AtomicLong();
 private static final AtomicLong shizukuFailures = new AtomicLong();
 private static final AtomicLong batteryStatsCollections = new AtomicLong();
 private static final AtomicLong sqliteReads = new AtomicLong();
 private static final AtomicLong sqliteWrites = new AtomicLong();
 private static final AtomicLong sqliteCacheHits = new AtomicLong();
 private static final AtomicLong settingsWrites = new AtomicLong();
 private static final AtomicLong settingsSkippedUnchanged = new AtomicLong();
 private static final AtomicLong widgetUpdates = new AtomicLong();
 private static final AtomicLong widgetSkippedUnchanged = new AtomicLong();
 private static final AtomicLong bgRuns = new AtomicLong();
 private static final AtomicLong bgTotalMs = new AtomicLong();
 private static final AtomicLong bgMaxMs = new AtomicLong();
 private static final AtomicLong monitorOverheadNs = new AtomicLong();
 private static final AtomicInteger lastScheduleIntervalMin = new AtomicInteger(30);

 static final class Snapshot {
  final long sampleAttempts;
  final long sampleRecorded;
  final long sampleSkipped;
  final long optRuns;
  final long optSkipped;
  final long optFailed;
  final long shizukuCalls;
  final long shizukuCacheHits;
  final long shizukuCacheMisses;
  final long shizukuDeduped;
  final long shizukuBackoffSkips;
  final long shizukuFailures;
  final long batteryStatsCollections;
  final long sqliteReads;
  final long sqliteWrites;
  final long sqliteCacheHits;
  final long settingsWrites;
  final long settingsSkippedUnchanged;
  final long widgetUpdates;
  final long widgetSkippedUnchanged;
  final long bgRuns;
  final long bgTotalMs;
  final long bgMaxMs;
  final long monitorOverheadNs;
  final int lastScheduleIntervalMin;

  Snapshot(long sampleAttempts, long sampleRecorded, long sampleSkipped,
           long optRuns, long optSkipped, long optFailed,
           long shizukuCalls, long shizukuCacheHits, long shizukuCacheMisses,
           long shizukuDeduped, long shizukuBackoffSkips, long shizukuFailures,
           long batteryStatsCollections, long sqliteReads, long sqliteWrites, long sqliteCacheHits,
           long settingsWrites, long settingsSkippedUnchanged,
           long widgetUpdates, long widgetSkippedUnchanged,
           long bgRuns, long bgTotalMs, long bgMaxMs,
           long monitorOverheadNs, int lastScheduleIntervalMin) {
   this.sampleAttempts = sampleAttempts;
   this.sampleRecorded = sampleRecorded;
   this.sampleSkipped = sampleSkipped;
   this.optRuns = optRuns;
   this.optSkipped = optSkipped;
   this.optFailed = optFailed;
   this.shizukuCalls = shizukuCalls;
   this.shizukuCacheHits = shizukuCacheHits;
   this.shizukuCacheMisses = shizukuCacheMisses;
   this.shizukuDeduped = shizukuDeduped;
   this.shizukuBackoffSkips = shizukuBackoffSkips;
   this.shizukuFailures = shizukuFailures;
   this.batteryStatsCollections = batteryStatsCollections;
   this.sqliteReads = sqliteReads;
   this.sqliteWrites = sqliteWrites;
   this.sqliteCacheHits = sqliteCacheHits;
   this.settingsWrites = settingsWrites;
   this.settingsSkippedUnchanged = settingsSkippedUnchanged;
   this.widgetUpdates = widgetUpdates;
   this.widgetSkippedUnchanged = widgetSkippedUnchanged;
   this.bgRuns = bgRuns;
   this.bgTotalMs = bgTotalMs;
   this.bgMaxMs = bgMaxMs;
   this.monitorOverheadNs = monitorOverheadNs;
   this.lastScheduleIntervalMin = lastScheduleIntervalMin;
  }

  /** Cache hit ratio across Shizuku/DUMP read requests (0..100, or -1 if no lookups). */
  double cacheHitRatioPct() {
   long total = shizukuCacheHits + shizukuCacheMisses + shizukuDeduped;
   if (total <= 0L) return -1.0;
   return ((shizukuCacheHits + shizukuDeduped) * 100.0) / total;
  }

  double avgBgMs() {
   return bgRuns > 0L ? (bgTotalMs / (double) bgRuns) : 0.0;
  }

  /**
   * Rough estimate of bookkeeping overhead ratio against total measured background
   * runtime. Always labeled as an estimate; never converted into fabricated mAh.
   */
  double estimatedOverheadPct() {
   if (bgTotalMs <= 0L) return -1.0;
   double ovMs = monitorOverheadNs / 1_000_000.0;
   return Math.min(100.0, (ovMs * 100.0) / bgTotalMs);
  }
 }

 private static void addOverhead(long startNs) {
  long dt = System.nanoTime() - startNs;
  if (dt > 0L) monitorOverheadNs.addAndGet(dt);
 }

 static void recordSampleAttempt() { long t = System.nanoTime(); sampleAttempts.incrementAndGet(); addOverhead(t); }
 static void recordSampleRecorded() { long t = System.nanoTime(); sampleRecorded.incrementAndGet(); addOverhead(t); }
 static void recordSampleSkipped() { long t = System.nanoTime(); sampleSkipped.incrementAndGet(); addOverhead(t); }
 static void recordOptimizationRun() { long t = System.nanoTime(); optRuns.incrementAndGet(); addOverhead(t); }
 static void recordOptimizationSkipped() { long t = System.nanoTime(); optSkipped.incrementAndGet(); addOverhead(t); }
 static void recordOptimizationFailed() { long t = System.nanoTime(); optFailed.incrementAndGet(); addOverhead(t); }
 static void recordShizukuCall() { long t = System.nanoTime(); shizukuCalls.incrementAndGet(); addOverhead(t); }
 static void recordShizukuCacheHit() { long t = System.nanoTime(); shizukuCacheHits.incrementAndGet(); addOverhead(t); }
 static void recordShizukuCacheMiss() { long t = System.nanoTime(); shizukuCacheMisses.incrementAndGet(); addOverhead(t); }
 static void recordShizukuDeduped() { long t = System.nanoTime(); shizukuDeduped.incrementAndGet(); addOverhead(t); }
 static void recordShizukuBackoffSkip() { long t = System.nanoTime(); shizukuBackoffSkips.incrementAndGet(); addOverhead(t); }
 static void recordShizukuFailure() { long t = System.nanoTime(); shizukuFailures.incrementAndGet(); addOverhead(t); }
 static void recordBatteryStatsCollection() { long t = System.nanoTime(); batteryStatsCollections.incrementAndGet(); addOverhead(t); }
 static void recordSqliteRead() { long t = System.nanoTime(); sqliteReads.incrementAndGet(); addOverhead(t); }
 static void recordSqliteWrite() { long t = System.nanoTime(); sqliteWrites.incrementAndGet(); addOverhead(t); }
 static void recordSqliteCacheHit() { long t = System.nanoTime(); sqliteCacheHits.incrementAndGet(); addOverhead(t); }
 static void recordSettingsWrite() { long t = System.nanoTime(); settingsWrites.incrementAndGet(); addOverhead(t); }
 static void recordSettingsSkippedUnchanged() { long t = System.nanoTime(); settingsSkippedUnchanged.incrementAndGet(); addOverhead(t); }
 static void recordWidgetUpdate() { long t = System.nanoTime(); widgetUpdates.incrementAndGet(); addOverhead(t); }
 static void recordWidgetSkippedUnchanged() { long t = System.nanoTime(); widgetSkippedUnchanged.incrementAndGet(); addOverhead(t); }
 static void recordScheduleIntervalMin(int min) { long t = System.nanoTime(); lastScheduleIntervalMin.set(Math.max(15, min)); addOverhead(t); }

 static void recordBgDurationMs(long durationMs) {
  long t = System.nanoTime();
  long d = Math.max(0L, durationMs);
  bgRuns.incrementAndGet();
  bgTotalMs.addAndGet(d);
  long prev;
  while (d > (prev = bgMaxMs.get())) {
   if (bgMaxMs.compareAndSet(prev, d)) break;
  }
  addOverhead(t);
 }

 static Snapshot snapshot() {
  return new Snapshot(
   sampleAttempts.get(), sampleRecorded.get(), sampleSkipped.get(),
   optRuns.get(), optSkipped.get(), optFailed.get(),
   shizukuCalls.get(), shizukuCacheHits.get(), shizukuCacheMisses.get(),
   shizukuDeduped.get(), shizukuBackoffSkips.get(), shizukuFailures.get(),
   batteryStatsCollections.get(), sqliteReads.get(), sqliteWrites.get(), sqliteCacheHits.get(),
   settingsWrites.get(), settingsSkippedUnchanged.get(),
   widgetUpdates.get(), widgetSkippedUnchanged.get(),
   bgRuns.get(), bgTotalMs.get(), bgMaxMs.get(),
   monitorOverheadNs.get(), lastScheduleIntervalMin.get()
  );
 }

 static void reset() {
  sampleAttempts.set(0); sampleRecorded.set(0); sampleSkipped.set(0);
  optRuns.set(0); optSkipped.set(0); optFailed.set(0);
  shizukuCalls.set(0); shizukuCacheHits.set(0); shizukuCacheMisses.set(0);
  shizukuDeduped.set(0); shizukuBackoffSkips.set(0); shizukuFailures.set(0);
  batteryStatsCollections.set(0); sqliteReads.set(0); sqliteWrites.set(0); sqliteCacheHits.set(0);
  settingsWrites.set(0); settingsSkippedUnchanged.set(0);
  widgetUpdates.set(0); widgetSkippedUnchanged.set(0);
  bgRuns.set(0); bgTotalMs.set(0); bgMaxMs.set(0);
  monitorOverheadNs.set(0); lastScheduleIntervalMin.set(30);
 }

 static String formatSummary(Snapshot s) {
  if (s == null) return "";
  double hitPct = s.cacheHitRatioPct();
  String hitTxt = hitPct >= 0 ? String.format(Locale.US, "%.0f%%", hitPct) : Lang.pick("n/a","غير متاح");
  double ovPct = s.estimatedOverheadPct();
  String ovTxt = ovPct >= 0
   ? String.format(Locale.US, Lang.pick("~%.2f%% of measured BG CPU time (est.)","~%.2f%% من وقت الخلفية المقاس (تقديري)"), ovPct)
   : Lang.pick("unavailable (est.)","غير متاح (تقديري)");

  StringBuilder sb = new StringBuilder();
  sb.append(Lang.pick("[Measured session counters]","[عدّادات مقاسة للجلسة]"));
  sb.append(String.format(Locale.US,
   Lang.pick("\n• Sampling: %d attempts (%d recorded, %d skipped) • Interval %d min",
             "\n• القياس: %d محاولة (%d مسجّلة، %d متخطّاة) • الفاصل %d د"),
   s.sampleAttempts, s.sampleRecorded, s.sampleSkipped, s.lastScheduleIntervalMin));
  sb.append(String.format(Locale.US,
   Lang.pick("\n• Optimization: %d runs (%d skipped, %d failed)",
             "\n• التحسين: %d تنفيذ (%d متخطّى، %d فشل)"),
   s.optRuns, s.optSkipped, s.optFailed));
  sb.append(String.format(Locale.US,
   Lang.pick("\n• Shizuku/DUMP: %d execs • %d hits / %d deduped / %d misses • %d backoff / %d failed (%s hit rate)",
             "\n• Shizuku/DUMP: %d تنفيذ • %d كاش / %d مدمج / %d جديد • %d تراجع / %d فشل (نسبة إصابة %s)"),
   s.shizukuCalls, s.shizukuCacheHits, s.shizukuDeduped, s.shizukuCacheMisses, s.shizukuBackoffSkips, s.shizukuFailures, hitTxt));
  sb.append(String.format(Locale.US,
   Lang.pick("\n• BatteryStats collections: %d", "\n• عمليات جمع BatteryStats: %d"),
   s.batteryStatsCollections));
  sb.append(String.format(Locale.US,
   Lang.pick("\n• SQLite: %d reads (%d cache hits), %d writes",
             "\n• SQLite: %d قراءة (%d من الكاش)، %d كتابة"),
   s.sqliteReads, s.sqliteCacheHits, s.sqliteWrites));
  sb.append(String.format(Locale.US,
   Lang.pick("\n• Settings/Widget dedup: %d writes / %d skipped • %d widget updates / %d skipped",
             "\n• تقليل التكرار: %d كتابة إعداد / %d متخطّاة • %d تحديث ويدجت / %d متخطّى"),
   s.settingsWrites, s.settingsSkippedUnchanged, s.widgetUpdates, s.widgetSkippedUnchanged));
  sb.append(String.format(Locale.US,
   Lang.pick("\n• Background runtime: %d runs, avg %.1f ms, max %d ms, total %d ms",
             "\n• زمن الخلفية: %d تشغيل، متوسط %.1f مللي، أقصى %d مللي، إجمالي %d مللي"),
   s.bgRuns, s.avgBgMs(), s.bgMaxMs, s.bgTotalMs));
  sb.append(Lang.pick("\n[Estimate]\n• Monitor bookkeeping overhead: ","\n[تقدير]\n• عبء المراقبة الداخلي: "))
    .append(String.format(Locale.US, "%.2f ms • ", s.monitorOverheadNs / 1_000_000.0))
    .append(ovTxt)
    .append(Lang.pick("\nNo battery savings are inferred from internal counters.","لا تُستنتج أي نسبة توفير بطارية من العدادات الداخلية."));
  return sb.toString();
 }
}
