package eg.kareem.pulse;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * JVM regression suite compiled against out/classes + android.jar (via test_android.sh).
 * Directly exercises real compiled Android-adjacent Phase 1 & 1.1 helpers:
 *  - LinkPause.evaluateStart (BUG-01)
 *  - ChargeRecorder.flushWith & PendingQueue (BUG-02 + Phase 1.1 durable queue)
 *  - Main.RenderCoordinator (Phase 1.1 coalescing, staleness, throttling)
 *  - Main.ReportCache (Phase 1.1 unique IDs, >2MB no-truncation, expiry, cleanup)
 *  - DiagnosticZipExporter (BUG-06, PERF-03 + Phase 1.1 privacy across all entries)
 */
public class Phase1AndroidTest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) throws Exception {
  testLinkPauseLifecycle();
  testChargeFlushWith();
  testChargePendingQueueReplugFailuresRestartDedup();
  testChargeCommitFailureInjection();
  testRenderCoordinatorSafety();
  testOptimizationCoordinatorDecoupled();
  testReportCacheLifecycleAndPrivacy();
  testDiagnosticZipPrivacyAndDedup();
  System.out.println("Phase1AndroidTest OK (" + passed + " checks)");
 }

 private static void testLinkPauseLifecycle() {
  ok(LinkPause.evaluateStart(false, true, false, true) == LinkPause.START_OK, "valid start allowed");
  ok(LinkPause.evaluateStart(true, true, false, true) == LinkPause.START_ALREADY_RUNNING, "already running detected");
  ok(LinkPause.evaluateStart(false, false, false, true) == LinkPause.START_REJECT_INVALID, "invalid target rejected");
  ok(LinkPause.evaluateStart(false, true, true, true) == LinkPause.START_REJECT_OCCUPIED, "occupied VPN rejected");
  ok(LinkPause.evaluateStart(false, true, false, false) == LinkPause.START_REJECT_CONSENT, "missing consent rejected");
 }

 private static void testChargeFlushWith() {
  boolean[] cleared = {false};
  ok(!ChargeRecorder.flushWith(() -> false, () -> cleared[0] = true) && !cleared[0],
   "returns false and keeps pending when persist returns false");

  cleared[0] = false;
  ok(!ChargeRecorder.flushWith(() -> { throw new RuntimeException("sqlite busy"); }, () -> cleared[0] = true) && !cleared[0],
   "returns false and keeps pending when persist throws");

  List<String> order = new ArrayList<>();
  ok(ChargeRecorder.flushWith(() -> { order.add("persist"); return true; }, () -> order.add("clear"))
   && order.equals(Arrays.asList("persist", "clear")),
   "clears ONLY after persist succeeds");
 }

 private static void testChargePendingQueueReplugFailuresRestartDedup() {
  ChargeTracker.Session s1 = new ChargeTracker.Session(1000L, 400000L, 20, 60, 1000000L, 3000000L, 36.5, 1800, 2400, 1, 5000.0);
  ChargeTracker.Session s2 = new ChargeTracker.Session(500000L, 900000L, 55, 90, 2700000L, 4400000L, Double.NaN, -1, -1, 2, -1);
  ChargeTracker.Session s3 = new ChargeTracker.Session(1000000L, 1600000L, 15, 80, 800000L, 4000000L, 38.2, 2200, 3100, 1, 4923.1);

  // 1) Replugging: enqueue s2 without overwriting s1
  List<ChargeTracker.Session> q = ChargeRecorder.PendingQueue.enqueue(null, s1);
  q = ChargeRecorder.PendingQueue.enqueue(q, s2);
  ok(q.size() == 2 && q.get(0).startTs == s1.startTs && q.get(1).startTs == s2.startTs,
   "replug preserves older unsaved session alongside new session");

  // 2) Duplicate enqueue rejected idempotently
  ChargeTracker.Session s1Dup = new ChargeTracker.Session(1000L, 400000L, 20, 61, 1000000L, 3000000L, 36.5, 1800, 2400, 1, 5000.0);
  q = ChargeRecorder.PendingQueue.enqueue(q, s1Dup);
  ok(q.size() == 2, "duplicate (startTs, endTs) not added twice to queue");

  // 3) Restart recovery via serialize/parse round-trip (tolerates corrupt line)
  String persisted = ChargeRecorder.PendingQueue.serialize(q) + "\ncorrupt,line\n";
  List<ChargeTracker.Session> reloaded = ChargeRecorder.PendingQueue.parse(persisted);
  ok(reloaded.size() == 2, "serialize/parse round-trips 2 sessions and skips corrupt line");
  ok(Double.isNaN(reloaded.get(1).peakTemp) && reloaded.get(1).estCapacityMah == -1,
   "NaN peakTemp and unknown capacity preserved");
  ok(Math.abs(reloaded.get(0).peakTemp - 36.5) < 0.01 && Math.abs(reloaded.get(0).estCapacityMah - 5000.0) < 0.1,
   "numeric fields preserved across restart serialization");

  // 4) Repeated failures keep full FIFO queue intact
  q = ChargeRecorder.PendingQueue.enqueue(reloaded, s3);
  ChargeRecorder.DrainResult rFail = ChargeRecorder.PendingQueue.drain(q, s -> { throw new RuntimeException("disk full"); });
  ok(rFail.failed && rFail.flushed == 0 && rFail.remaining.size() == 3,
   "exception during drain keeps all 3 sessions pending");

  // 5) Partial failure flushes prefix in FIFO order and preserves rest
  Set<String> dbRows = new LinkedHashSet<>();
  int[] calls = {0};
  ChargeRecorder.DrainResult rPartial = ChargeRecorder.PendingQueue.drain(rFail.remaining, s -> {
   calls[0]++;
   if (calls[0] == 2) return false; // s2 fails
   dbRows.add(ChargeRecorder.PendingQueue.keyOf(s));
   return true;
  });
  ok(rPartial.failed && rPartial.flushed == 1 && rPartial.remaining.size() == 2,
   "partial failure flushes s1 and retains s2, s3 in FIFO order");
  ok(rPartial.remaining.get(0).startTs == s2.startTs && rPartial.remaining.get(1).startTs == s3.startTs,
   "FIFO order preserved on remaining queue");

  // 6) Simulate process death after s1 committed before queue ack: idempotent retry inserts NO duplicate
  List<ChargeTracker.Session> staleRestartQueue = ChargeRecorder.PendingQueue.parse(ChargeRecorder.PendingQueue.serialize(q));
  ChargeRecorder.DrainResult rRecover = ChargeRecorder.PendingQueue.drain(staleRestartQueue, s -> {
   dbRows.add(ChargeRecorder.PendingQueue.keyOf(s)); // Set models UNIQUE(start_ts, end_ts) + CONFLICT_IGNORE -> true
   return true;
  });
  ok(!rRecover.failed && rRecover.flushed == 3 && rRecover.remaining.isEmpty(),
   "idempotent retry drains entire queue cleanly after simulated post-commit crash");
  ok(dbRows.size() == 3, "no duplicate charge rows created in DB after idempotent retry");

  // 7) Queue bound sanity
  List<ChargeTracker.Session> big = new ArrayList<>();
  for (int i = 1; i <= ChargeRecorder.MAX_PENDING_QUEUE + 15; i++) {
   big = ChargeRecorder.PendingQueue.enqueue(big, new ChargeTracker.Session(i * 1000L, i * 1000L + 500L, 10, 20, -1, -1, Double.NaN, -1, -1, 0, -1));
  }
  ok(big.size() == ChargeRecorder.MAX_PENDING_QUEUE, "queue bounded to MAX_PENDING_QUEUE");
  ok(big.get(0).startTs == 16000L, "oldest sessions dropped only past MAX_PENDING_QUEUE");
 }

 private static void testChargeCommitFailureInjection() {
  final ChargeTracker.Session older = new ChargeTracker.Session(1000L, 400000L, 20, 50, 1000000L, 2500000L, 35.0, 1500, 2000, 1, 5000.0);
  final ChargeTracker.Session newer = new ChargeTracker.Session(500000L, 900000L, 40, 80, 2000000L, 4000000L, 37.0, 1900, 2600, 1, 5000.0);
  final List<ChargeTracker.Session> existing = Collections.singletonList(older);

  // 1) Normal enqueue: commit() succeeds -> durableInPrefs=true, directPersist untouched
  boolean[] directCalled = {false};
  ChargeRecorder.QueueStateStore okStore = new ChargeRecorder.QueueStateStore() {
   public boolean commitQueueAndClearActive(List<ChargeTracker.Session> q) { return true; }
   public boolean commitQueue(List<ChargeTracker.Session> q) { return true; }
   public boolean commitClearActive() { return true; }
  };
  ChargeRecorder.EnqueueOutcome eOk = ChargeRecorder.enqueueDurable(existing, newer, okStore, s -> { directCalled[0] = true; return true; });
  ok(eOk.durableInPrefs && !eOk.persistedDirectly && !eOk.retainedInMemory && !directCalled[0] && eOk.queue.size() == 2,
   "successful commit marks session durable in prefs without calling direct SQLite fallback");

  // 2) Prefs commit() fails, SQLite succeeds -> persistedDirectly=true, no silent loss, clearActive attempted
  boolean[] clearAttempted = {false};
  Set<String> dbRows = new LinkedHashSet<>();
  ChargeRecorder.QueueStateStore failCommitStore = new ChargeRecorder.QueueStateStore() {
   public boolean commitQueueAndClearActive(List<ChargeTracker.Session> q) { return false; }
   public boolean commitQueue(List<ChargeTracker.Session> q) { return false; }
   public boolean commitClearActive() { clearAttempted[0] = true; return false; }
  };
  ChargeRecorder.EnqueueOutcome eDirect = ChargeRecorder.enqueueDurable(existing, newer, failCommitStore, s -> {
   dbRows.add(ChargeRecorder.PendingQueue.keyOf(s));
   return true;
  });
  ok(!eDirect.durableInPrefs && eDirect.persistedDirectly && !eDirect.retainedInMemory && clearAttempted[0],
   "prefs commit failure falls back directly to SQLite and attempts clearActive");
  ok(eDirect.queue.size() == 1 && eDirect.queue.get(0).startTs == older.startTs,
   "older unsaved session preserved intact during direct SQLite fallback");
  ok(dbRows.size() == 1, "completed session persisted directly into SQLite");

  // 3) Both prefs commit() AND SQLite fail/throw -> retainedInMemory=true, queue keeps both older & newer
  ChargeRecorder.EnqueueOutcome eBothFail = ChargeRecorder.enqueueDurable(existing, newer, failCommitStore, s -> {
   throw new RuntimeException("sqlite locked");
  });
  ok(!eBothFail.durableInPrefs && !eBothFail.persistedDirectly && eBothFail.retainedInMemory && eBothFail.queue.size() == 2,
   "dual prefs+SQLite failure retains session in memory and never overwrites older unsaved session");

  // 4) Drain succeeds in SQLite, ack commitQueue() fails -> ackFailed=true, retry stays idempotent (no duplicate)
  ChargeRecorder.DrainOutcome dAckFail = ChargeRecorder.drainDurable(eBothFail.queue, s -> {
   dbRows.add(ChargeRecorder.PendingQueue.keyOf(s));
   return true;
  }, failCommitStore);
  ok(dAckFail.flushed == 2 && !dAckFail.persistFailed && dAckFail.ackFailed && dAckFail.remaining.isEmpty(),
   "drain explicitly reports ackFailed when commitQueue returns false after SQLite insert");
  ok(dbRows.size() == 2, "idempotent DB contains exactly 2 unique sessions");

  // 5) Retry drain when prefs commit recovers -> ackFailed=false, queue cleared cleanly with 0 duplicates
  ChargeRecorder.DrainOutcome dAckOk = ChargeRecorder.drainDurable(eBothFail.queue, s -> {
   dbRows.add(ChargeRecorder.PendingQueue.keyOf(s));
   return true;
  }, okStore);
  ok(dAckOk.flushed == 2 && !dAckOk.persistFailed && !dAckOk.ackFailed && dAckOk.remaining.isEmpty() && dbRows.size() == 2,
   "recovered ack commit clears queue idempotently with zero duplicate rows");

  // 6) Drain partial SQLite failure + ack failure both reported explicitly
  int[] n = {0};
  ChargeRecorder.DrainOutcome dBoth = ChargeRecorder.drainDurable(eBothFail.queue, s -> ++n[0] == 1, failCommitStore);
  ok(dBoth.flushed == 1 && dBoth.persistFailed && dBoth.ackFailed && dBoth.remaining.size() == 1,
   "drain reports both persistFailed and ackFailed explicitly");
 }

 private static void testRenderCoordinatorSafety() {
  Main.RenderCoordinator rc = new Main.RenderCoordinator();

  // Staleness tracking
  int g1 = rc.nextGen();
  int g2 = rc.nextGen();
  ok(!rc.isLatest(g1) && rc.isLatest(g2), "older generation marked stale immediately");

  // Coalescing rapid bursts (UI rendering only)
  ok(rc.tryAcquireRun(), "first render acquires run");
  ok(!rc.tryAcquireRun(), "second render coalesced");
  ok(!rc.tryAcquireRun(), "third render coalesced");
  ok(rc.finishRunAndShouldRerun(), "exactly one coalesced rerun triggered");
  ok(!rc.finishRunAndShouldRerun(), "no extra rerun after coalesced pass finishes");
 }

 private static void testOptimizationCoordinatorDecoupled() {
  Main.RenderCoordinator rc = new Main.RenderCoordinator();
  Main.OptimizationCoordinator oc = new Main.OptimizationCoordinator();

  // Exact Phase 1.2 reviewer reproduction: explicit optimization requested,
  // then rapid navigation invalidates 5 UI render generations BEFORE worker runs.
  ok(oc.request(true, 10_000L), "explicit optimize starts serialized worker");
  ok(oc.hasPendingForce() && oc.isRunning(), "force request preserved until actual execution start");
  for (int i = 0; i < 5; i++) rc.nextGen();
  ok(oc.hasPendingForce(), "rapid UI navigation NEVER cancels pending explicit optimization");
  ok(oc.lastAutoRunMs() == 0L, "throttle timestamp NOT updated before execution");
  ok(oc.claimNextRun(10_050L), "worker still claims explicit optimization after navigation storm");
  ok(!oc.hasPendingForce(), "force flag consumed ONLY upon actual execution start");

  // Failed execution must NOT advance auto-optimize throttle timestamp
  oc.markExecuted(10_100L, false);
  ok(oc.lastAutoRunMs() == 0L, "failed execution does NOT advance throttle timestamp");

  // Rapid additional requests while running coalesce safely into ONE follow-up pass
  ok(!oc.request(true, 10_110L), "concurrent force request coalesced (no concurrent Saver.run)");
  ok(!oc.request(false, 10_120L), "concurrent auto request coalesced");
  ok(oc.finishRunAndShouldContinue(10_130L), "coalesced follow-up pass scheduled for latest config");
  ok(oc.claimNextRun(10_140L), "follow-up pass claims coalesced force request");
  oc.markExecuted(10_200L, true);
  ok(oc.lastAutoRunMs() == 10_200L, "throttle timestamp updated ONLY after successful completion");
  ok(!oc.finishRunAndShouldContinue(10_201L) && !oc.isRunning(), "worker returns idle after draining");

  // Auto-optimize throttling (60s window)
  ok(!oc.request(false, 40_000L), "auto-optimize inside 60s window skipped");
  ok(oc.request(false, 70_200L), "auto-optimize allowed once 60s window elapses");
  ok(oc.claimNextRun(70_210L), "auto-optimize claimed inside worker");
  oc.markExecuted(70_300L, true);
  ok(!oc.finishRunAndShouldContinue(70_301L), "no extra rerun after auto-optimize");

  // Explicit force bypasses throttle window immediately
  ok(oc.request(true, 70_500L), "force optimize bypasses 60s throttle");
  ok(oc.claimNextRun(70_510L), "forced optimize executes immediately");
  oc.markExecuted(70_550L, true);
  ok(!oc.finishRunAndShouldContinue(70_551L), "idle after forced run");
 }

 private static void testReportCacheLifecycleAndPrivacy() throws Exception {
  Path tmpDir = Files.createTempDirectory("plus_ultra_report_test_");
  File cacheDir = tmpDir.toFile();
  try {
   // Unique cycling request codes
   int r1 = Main.ReportCache.allocateReqCode(Main.ReportCache.REQ_BASE - 1);
   int r2 = Main.ReportCache.allocateReqCode(r1);
   int rWrap = Main.ReportCache.allocateReqCode(Main.ReportCache.REQ_MAX);
   ok(r1 == Main.ReportCache.REQ_BASE && r2 == r1 + 1 && rWrap == Main.ReportCache.REQ_BASE,
    "unique request codes cycle cleanly across REQ_BASE..REQ_MAX");
   ok(Main.ReportCache.isReportRequest(r1) && !Main.ReportCache.isReportRequest(981),
    "isReportRequest matches only dedicated report range");

   // > 2 MB report (2.5 MB) streams completely with ZERO silent truncation and deletes after export
   int targetChars = 2_500_000;
   StringBuilder sb = new StringBuilder(targetChars);
   for (int i = 0; i < targetChars; i++) sb.append((char) ('a' + (i % 26)));
   String largeBody = sb.toString();
   File staged = Main.ReportCache.fileFor(cacheDir, r1);
   Main.ReportCache.stage(staged, largeBody);
   ok(staged.exists() && staged.length() == targetChars, "2.5 MB report staged without truncation");
   ByteArrayOutputStream exported = new ByteArrayOutputStream();
   long now = System.currentTimeMillis();
   long written = Main.ReportCache.copyAndDelete(staged, exported, now);
   ok(written == targetChars && exported.toString(StandardCharsets.UTF_8.name()).equals(largeBody),
    "2.5 MB report exported verbatim without silent 2 MB truncation");
   ok(!staged.exists(), "staged report deleted immediately after successful export");

   // Oversize (> 4 MB) rejected explicitly without leaving temp/target file
   StringBuilder tooBig = new StringBuilder(Main.ReportCache.MAX_REPORT_BYTES + 100);
   for (int i = 0; i < Main.ReportCache.MAX_REPORT_BYTES + 100; i++) tooBig.append('x');
   File oversizeFile = Main.ReportCache.fileFor(cacheDir, r2);
   boolean threw = false;
   try {
    Main.ReportCache.stage(oversizeFile, tooBig.toString());
   } catch (IOException ex) {
    threw = true;
   }
   ok(threw && !oversizeFile.exists(), "oversize report rejected explicitly with no stray file");

   // Stale report rejected and deleted
   File staleFile = Main.ReportCache.fileFor(cacheDir, 1205);
   Main.ReportCache.stage(staleFile, "stale payload");
   staleFile.setLastModified(now - Main.ReportCache.MAX_AGE_MS - 5000L);
   boolean staleThrew = false;
   try {
    Main.ReportCache.copyAndDelete(staleFile, new ByteArrayOutputStream(), now);
   } catch (IOException ex) {
    staleThrew = true;
   }
   ok(staleThrew && !staleFile.exists(), "stale report rejected and deleted");

   // Abandoned cleanup removes expired .txt and .tmp only; preserves fresh and unrelated files
   File abandonedTxt = Main.ReportCache.fileFor(cacheDir, 1210);
   File abandonedTmp = new File(cacheDir, Main.ReportCache.PREFIX + "1211" + Main.ReportCache.SUFFIX + ".tmp");
   File freshTxt = Main.ReportCache.fileFor(cacheDir, 1212);
   File unrelated = new File(cacheDir, "keep_me.txt");
   Files.write(abandonedTxt.toPath(), "old".getBytes(StandardCharsets.UTF_8));
   Files.write(abandonedTmp.toPath(), "old".getBytes(StandardCharsets.UTF_8));
   Files.write(freshTxt.toPath(), "new".getBytes(StandardCharsets.UTF_8));
   Files.write(unrelated.toPath(), "other".getBytes(StandardCharsets.UTF_8));
   abandonedTxt.setLastModified(now - Main.ReportCache.MAX_AGE_MS - 1000L);
   abandonedTmp.setLastModified(now - Main.ReportCache.MAX_AGE_MS - 1000L);
   int removed = Main.ReportCache.cleanupExpired(cacheDir, now);
   ok(removed == 2 && !abandonedTxt.exists() && !abandonedTmp.exists() && freshTxt.exists() && unrelated.exists(),
    "cleanupExpired removes only abandoned expired report files");
  } finally {
   File[] left = cacheDir.listFiles();
   if (left != null) for (File f : left) f.delete();
   cacheDir.delete();
  }
 }

 private static void testDiagnosticZipPrivacyAndDedup() {
  // Dedup matrix
  ok(!DiagnosticZipExporter.shouldFetchBatteryStats(false, true, true), "reuses cached bs in privacy mode");
  ok(!DiagnosticZipExporter.shouldFetchBatteryStats(false, true, false), "no fetch without privilege");
  ok(DiagnosticZipExporter.shouldFetchBatteryStats(false, false, true), "fetches once when cache empty and privileged");
  ok(DiagnosticZipExporter.shouldFetchBatteryStats(true, true, true), "fetches once when raw dump requested");
  ok(!DiagnosticZipExporter.shouldFetchBatteryStats(true, true, false), "no fetch for raw dump without privilege");

  // Entry-level privacy allowlist covering every ZIP entry
  String[] allowedPrivacy = {
   "PulseK-Diagnostics/device.json",
   "PulseK-Diagnostics/permissions.json",
   "PulseK-Diagnostics/battery_summary.json",
   "PulseK-Diagnostics/app_consumption.json",
   "PulseK-Diagnostics/wakelocks.json",
   "PulseK-Diagnostics/alarms.json",
   "PulseK-Diagnostics/network.json",
   "PulseK-Diagnostics/system_window.json",
   "PulseK-Diagnostics/sleep.json",
   "PulseK-Diagnostics/temperature.json",
   "PulseK-Diagnostics/optimizer_actions.json",
   "PulseK-Diagnostics/experiments.json",
   "PulseK-Diagnostics/ai_predictions.json",
   "PulseK-Diagnostics/settings.json"
  };
  for (String p : allowedPrivacy) {
   ok(DiagnosticZipExporter.isPrivacyEntryAllowed(p), "privacy allows safe summary: " + p);
  }
  String[] blockedPrivacy = {
   "PulseK-Diagnostics/raw/batterystats.txt",
   "PulseK-Diagnostics/raw/batterystats_checkin.txt",
   "PulseK-Diagnostics/raw/packages.txt",
   "PulseK-Diagnostics/developer.txt",
   "PulseK-Diagnostics/measurements.json"
  };
  for (String p : blockedPrivacy) {
   ok(!DiagnosticZipExporter.isPrivacyEntryAllowed(p), "privacy blocks raw/unredacted entry: " + p);
  }

  // settings.json redaction
  List<SettingsOwnership.Entry> entries = Collections.singletonList(
   new SettingsOwnership.Entry("custom_secret_key", 1, "orig_val_1", "cur_val", "applied_val_2", "temporary", 1000L, "adaptive", false)
  );
  String privSettings = DiagnosticZipExporter.buildSettingsJson(entries, true);
  ok(!privSettings.contains("custom_secret_key") && !privSettings.contains("orig_val_1") && !privSettings.contains("applied_val_2"),
   "privacy settings.json redacts key, orig, and last");
  ok(privSettings.contains("\"setting_0\"") && privSettings.contains("\"redacted\"") && privSettings.contains("\"restored\":false"),
   "privacy settings.json retains mode and restored status");
  ok(DiagnosticZipExporter.buildSettingsJson(entries, false).contains("custom_secret_key"),
   "full settings.json retains keys");

  // device.json redaction
  String privDev = DiagnosticZipExporter.buildDeviceJson("3.2", 16, "Samsung", "SM-S741B", "16", 36, "S741BXXU1ABCD", true);
  ok(!privDev.contains("S741BXXU1ABCD") && privDev.contains("\"build\": \"redacted\""),
   "privacy device.json redacts firmware build");
  ok(DiagnosticZipExporter.buildDeviceJson("3.2", 16, "Samsung", "SM-S741B", "16", 36, "S741BXXU1ABCD", false).contains("S741BXXU1ABCD"),
   "full device.json keeps firmware build");

  // app_consumption.json redaction
  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 3600000;
  bs.topApps.add(new BatteryStatsParser.AppDrain("u0a399", "com.private.messenger", 42.5));
  String privApps = DiagnosticZipExporter.buildAppsJson(bs, true);
  ok(!privApps.contains("com.private.messenger") && !privApps.contains("u0a399") && privApps.contains("app_1") && privApps.contains("\"hidden\""),
   "privacy app_consumption.json redacts uid and package");
  ok(DiagnosticZipExporter.buildAppsJson(bs, false).contains("com.private.messenger"),
   "full app_consumption.json keeps package");

  // wakelocks.json redaction
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a399", "SecretSyncLock", 600000L, 12, false));
  WakelockEngine.Report wl = WakelockEngine.analyze(bs);
  String privWl = DiagnosticZipExporter.buildWakelocksJson(wl, true);
  ok(!privWl.contains("SecretSyncLock") && privWl.contains("lock_0") && privWl.contains("\"hidden\""),
   "privacy wakelocks.json redacts lock name and tag");

  // network.json redacts RSSI/signal level in privacy mode
  String privWifi = DiagnosticZipExporter.buildNetworkJson("Wi-Fi (-67 dBm)", 120, 30, true);
  ok(!privWifi.contains("-67") && privWifi.contains("\"Wi-Fi\""), "privacy network.json strips Wi-Fi RSSI");
  String privCell = DiagnosticZipExporter.buildNetworkJson("Mobile data (1/4 weak)", 10, 90, true);
  ok(!privCell.contains("1/4") && privCell.contains("\"Cellular\""), "privacy network.json strips cell level");

  // optimizer_actions.json redaction
  String privOpt = DiagnosticZipExporter.buildOptimizerActionsJson("am set-standby-bucket com.private.messenger rare", true);
  ok(!privOpt.contains("com.private.messenger") && privOpt.contains("\"redacted\""),
   "privacy optimizer_actions.json redacts diagLog");

  // Control char JSON escaping & bounded cap
  ok(DiagnosticZipExporter.escJson("a\tb\nc\rd\u0007\"\\").equals("a\\tb\\nc\\rd\\u0007\\\"\\\\"),
   "escJson escapes control chars, quotes, and backslashes");
  ok(DiagnosticZipExporter.MAX_IN_MEMORY_ZIP_BYTES == 16 * 1024 * 1024, "bounded memory cap is 16 MB");
 }
}
