# Performance Audit & Phase 2 Efficiency Notes

> **Baseline commit (`develop`):** `c082b16` (post-PR #1, Phase 1.2)  
> **Phase 2 branch:** `feat/phase2-battery-efficiency`  
> **Target device:** Samsung SM-S741B (Android 17 / API 37), Shizuku available, rootless operation required

> [!IMPORTANT]
> Real-world battery savings (mAh / % per day) **cannot** be inferred from JVM host micro-benchmarks or internal operation counters. All numbers in the benchmark section measure synthetic host CPU/operation reductions only; real-world savings remain unverified until physical-device testing on SM-S741B completes.

---

## 1. Baseline Audit Findings (`c082b16`, before Phase 2)

| Area | Finding | Impact |
| --- | --- | --- |
| **Sampling schedule** (`Main.java`, `BootReceiver.java`, `PulseTile.java`) | Hardcoded `JobInfo.setPeriodic(1800000L)` (30 min) regardless of charging, deep idle, thermal state, battery level, or measurement confidence. | 48 wakeups/day even overnight while charging or in deep Doze. |
| **SQLite queries & pruning** (`Store.java`) | `loadAll()` executed a full 2,000-row scan on every call with no revision cache; `insert()` ran `DELETE ... NOT IN (... LIMIT 2000)` unconditionally even when below `MAX_ROWS`; `loadSince()` / `loadRecent()` did not exist; `chatgpt_history` had no row cap (`DEBT-04`). | Repeated cursor allocations and unnecessary write/prune SQLite I/O. |
| **Shizuku & `dumpsys`** (`ShizukuBridge.java`) | Zero result caching, zero concurrent in-flight deduplication, zero exponential backoff on failures/disconnects, repeated `Shizuku.pingBinder()` calls, and uncached `isInstalled()`. | Redundant Binder IPC and `dumpsys batterystats` executions; repeated failed retries when Shizuku is disconnected. |
| **Redundant IPC / SharedPreferences writes** (`Saver.java`, `PulseWidget.java`, `Notifier.java`) | `Saver.run()` loaded all 2,000 rows even when inactive; computed `Model.hourlyProfile()` in `Saver` and again in `Notifier.check()`; read `BatteryInfo.read()` twice per widget update batch with no dirty check; rewrote `off_since`, `tier`, `reason`, `status` every run even when unchanged; called `TipsEngine.setLowPower()` / `setAutoSyncPaused()` unconditionally; `Notifier.post()` recreated the `NotificationChannel` on every post (`PERF-07`). | Extra Binder/ContentResolver IPCs, prefs writes, and allocations on every tick. |
| **Background concurrency** (`Saver.java`, `BootReceiver.java`, `Main.java`) | `Saver.run()` spawned `"PulseReview"` without locking against `Saver.class` and even when no active AI actions existed (`PERF-05`); `BootReceiver.onReceive()` called `Saver.run(c, false)` synchronously on the main thread; two raw UI helper threads in `Main.java` called `runOnUiThread()` without `isUiAlive()` guards (`PERF-04`). | Unnecessary thread creation, race risk with `Saver.class`, boot ANR risk, and detached-activity callback risk. |
| **ML re-evaluation** (`Main.java`) | `scheduleRenderPass()` called `LocalMl.evaluateAll(rows)` every time the Analytics tab rendered, even when `samples` had not changed (`PERF-06`). | Repeated walk-forward SGD evaluation on unchanged history (no changes made to `LocalMl.java` or `Model.java` algorithms). |
| **Daily digest** (`Main.java`) | `Sampler.onStartJob()` ran `loadAll()` and generated the daily digest immediately once 24 h elapsed, even during deep idle. | Unnecessary full history scan and string formatting during screen-off idle. |

---

## 2. Phase 2 Changes Implemented

- **[`AdaptiveScheduler.java`](../AdaptiveScheduler.java)** (pure Java): Context-aware `JobScheduler` planning (30m active/high drain/learning, 45m steady screen-on or shallow screen-off, 60m deep idle low-conf / low-battery / thermal, 90m deep idle stable, 120m charging or disabled), 15-minute reschedule hysteresis (`shouldReschedule()`), and idle-safe daily digest deferral (`shouldRunDailyDigest()`, overdue fallback at 36 h). Zero exact alarms, zero wake locks.
- **[`CommandCache.java`](../CommandCache.java)** (pure Java): Timestamped TTL cache (`batterystats` 5m, `battery` 30s, `power`/`deviceidle` 60s, `alarm`/`jobscheduler` 2m, `pm list packages` 10m, `am get-standby-bucket` 60s), zero-TTL bypass + automatic read invalidation for mutating `am set-standby-bucket`, concurrent in-flight deduplication via `CompletableFuture`, bounded exponential backoff (10s → 10m) for both per-command and transport failures, and eviction cap. Never returns expired entries as fresh.
- **[`PerfMonitor.java`](../PerfMonitor.java)** (pure Java): Lock-free `AtomicLong`/`AtomicInteger` internal metrics clearly distinguishing `[Measured session counters]` from `[Estimate]` overhead, never inferring mAh or battery savings. Displayed in one compact read-only card below the existing self-drain card in Settings (no UI redesign).
- **[`ShizukuBridge.java`](../ShizukuBridge.java)**: Integrated `CommandCache` (monotonic `SystemClock::elapsedRealtime`), cached `isInstalled()` (5m TTL), transport-backoff gating around `Shizuku.pingBinder()`, 4-arg `exec(..., bypassCache)` overload preserving the 3-arg signature, `invalidateBatteryStats()` / `invalidateAllCache()` / `resetBackoffs()`, daemon timeout thread, and rootless `DUMP` / `"none"` fallback preservation.
- **[`Store.java`](../Store.java)**: Added `sampleRevision()`, unmodifiable revision-cached `loadAll()`, indexed `loadSince(long)` and `loadRecent(int)`, `cur.getCount()` pre-sized `ArrayList`, conditional pruning via tracked `approxSampleCount`, and `MAX_GPT_HISTORY = 200` cap on `chatgpt_history` (`DEBT-04`). Schema remains **v8**.
- **[`Saver.java`](../Saver.java)**: Single `Model.hourlyProfile()` pass passed to `Notifier.check()`, skips `loadAll()` when inactive (bounded 24 h `loadSince()` only if alerts enabled), charging-transition `ShizukuBridge.invalidateBatteryStats()`, dirty-checked `off_since` / `(tier, reason, status)` / `setLowPower()` / `setAutoSyncPaused()`, `hasActiveAiActions()` gate using `AdaptiveAi.STATUS_ACTIVE` + `Saver.class` lock on `evaluateAiRollbacks()` (`PERF-05`), `scanIfDue(c, allowBySchedule)`, preloaded `BatteryInfo.Snapshot` passed to `PulseWidget.updateAll(c, b)`, and `PerfMonitor` metrics.
- **[`Notifier.java`](../Notifier.java)**: Checks `nm.getNotificationChannel(CHANNEL) == null` before creating the notification channel (`PERF-07`) and skips redundant `remove("sent_80")` writes.
- **[`PulseWidget.java`](../PulseWidget.java)**: Reads `BatteryInfo` once per widget update batch, accepts preloaded snapshot from `Saver`, and skips unchanged `updateAppWidget()` IPCs using `widgetSignature(...)`.
- **[`BootReceiver.java`](../BootReceiver.java)**: Moves `Saver.run(c, false)` off the main thread via `goAsync()` + daemon thread.
- **[`Main.java`](../Main.java)**: Wires `AdaptiveScheduler` into `Sampler.onStartJob()` with hysteresis rescheduling and bounded 24 h digest query, records throttled `last_user_activity_ms` in `onResume()`, caches `LocalMl.ModelState` by `store.sampleRevision()` without modifying `LocalMl.java` or `Model.java` (`PERF-06`), appends the compact `PerfMonitor` card in Settings, guards two raw UI helper callbacks with `runOnUiIfAlive()` (`PERF-04`), and copies `history` in `sample()` before appending `record`.

---

## 3. Reproducible Benchmark Results

Command: `ANDROID_HOME=/opt/android-sdk bash test_android.sh` (synthetic JVM host benchmarks — **not** physical-device mAh measurements).

| Benchmark (synthetic) | Baseline (before) | Phase 2 (after) | Measured Delta |
| --- | --- | --- | --- |
| `CommandCache` (200 reads within 200 s, 0.1 ms proxy IPC) | `200` execs (`20 ms`) | `1` exec (`1 ms`) | `199` execs skipped (`99.5%`) |
| `PulseWidget` dirty-check (1,000 ticks, 10 level changes) | `1,000` IPCs | `10` IPCs (`3 ms` check cost) | `990` IPCs skipped (`99.0%`) |
| Sample list cache (500 reads × 2,000 rows, rebuild proxy) | `113 ms` | `0 ms` (revision-cache hit) | Eliminates repeat rebuilds while unchanged |
| `PerfMonitor` overhead (100,000 events) | n/a | `10.09 ms` total (`101 ns/event`) | Synthetic host CPU overhead |
| Modeled 24 h `JobScheduler` wakeups (8 h charge, 8 h deep idle, 4 h steady, 4 h active) | `48` wakeups (fixed 30 m) | `24` wakeups (adaptive) | `50.0%` fewer modeled wakeups |

---

## 4. Invariants Preserved

- **120Hz display refresh rate:** Zero changes to refresh-rate logic (`PowerMode.keep120Hz` verified in `Phase2AndroidTest`).
- **No CPU/GPU throttling, no root requirement, no paid APIs, no external telemetry.**
- **ML & optimization algorithms unchanged:** `Model.java`, `LocalMl.java`, and `PowerMode.java` unmodified.
- **Compatibility:** Package `eg.kareem.pulse.save`, SQLite `pulsek.db` v8, EN/AR + RTL, existing preferences, and backup compatibility preserved.
- **No UI redesign:** Added one read-only `PerfMonitor` card in Settings using existing helpers.

---

## 5. Remaining Limitations & Follow-Ups

- `Main.java` still has several raw `new Thread(...)` call sites (`PERF-04` partially mitigated via `runOnUiIfAlive()`); full consolidation into managed executors belongs to a later modularization phase.
- `LinkPause.java` still creates its notification channel on service start (minor `PERF-07` remainder).
- `ShizukuBridge.execViaShizuku()` stderr draining / `UserService` migration (`BUG-21`, `COMP-01`) remain open.
- `PerfMonitor` counters are in-memory per process session (intentionally avoids extra disk/SharedPreferences writes).
- `LocalMl` walk-forward cost (`PERF-06`) is cached across unchanged `sampleRevision()` but still runs full evaluation once per newly recorded sample.

---

## 6. Physical-Device Validation Checklist (Samsung SM-S741B, Android 17 / API 37)

1. Install signed `PulseK.apk` over existing install (verify preferences, `pulsek.db` v8 data, and EN/AR language setting preserved).
2. Confirm **120Hz** refresh rate remains untouched across Home, Pilot, Apps, Stats, More, and active saving modes (`Ultra 120Hz`, `Dynamic`, `Performance`, `Gaming`).
3. Verify rootless mode (Shizuku stopped): no repeated Binder errors, `PerfMonitor` shows backoff skips rather than thrashing, app remains responsive, and `DUMP` fallback works if granted.
4. Start Shizuku and grant permission: verify `dumpsys batterystats --charged` succeeds, repeated scans within 5 min hit cache (`shizukuCacheHits` increments), and concurrent scans deduplicate.
5. Toggle charging (plug → wait → unplug): verify `dumpsys batterystats` cache invalidates on transition and `AdaptiveScheduler` moves interval to `120 min` while charging and back to `30–45 min` after unplugging.
6. Leave screen off > 45 min in Doze: verify `JobScheduler` cadence widens to `60–90 min`, daily digest defers until screen-on/charging (or 36 h overdue), and zero excessive wake locks appear in `dumpsys batterystats`.
7. Toggle rapid tab navigation including Analytics: verify `LocalMl` does not re-evaluate redundantly and UI stays smooth at 120Hz.
8. Inspect Settings → `Internal efficiency monitor`: verify measured session counters vs `[Estimate]` label and disclaimer render cleanly in both **English (LTR)** and **Arabic (RTL)**.
9. Reboot device with saving enabled: verify `BootReceiver` resumes cleanly with no ANR and preserves `JobScheduler` job 27.
10. Collect 48h `dumpsys batterystats` comparison on SM-S741B before making any real-world battery claim.
