# Change history

## [Unreleased] — `develop`

### Documentation & Collaboration Setup

- Created the `develop` branch from `main` (`249962d`) with no production code modifications.
- Added [`PROJECT_STATUS.md`](PROJECT_STATUS.md) documenting current architecture, storage layout (SQLite v7 + 12 SharedPreferences files), implemented vs incomplete features, build/test status, and technical limitations.
- Added [`DEVELOPMENT_PLAN.md`](DEVELOPMENT_PLAN.md) with a 5-phase roadmap from `3.2` stabilization through modularization, CI, and device validation.
- Added [`AI_COLLABORATION.md`](AI_COLLABORATION.md) defining the Antigravity + ChatGPT branch workflow, non-negotiable invariants, PR checklist, runtime `ChatGptBridge` JSON Schema v2 contract, and privacy/redaction rules.
- Added [`KNOWN_ISSUES.md`](KNOWN_ISSUES.md) cataloging verified bugs (`BUG-01`–`BUG-23`), concurrency/performance issues (`PERF-01`–`PERF-07`), ML/statistical limitations (`ML-01`–`ML-10`), security/compatibility findings, localization/RTL/accessibility gaps, and technical debt (`DEBT-01`–`DEBT-10`).

### Phase 1 — Stability & Data Integrity (`fix/phase1-stability`)

- **`BUG-01` ([`LinkPause.java`](LinkPause.java), [`Main.java`](Main.java)):** Enter foreground immediately on `"pause"` with explicit `FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED` on API 34+, validate before tunnel creation, notify user if already running, and guard `beginPause()` eligibility.
- **`BUG-02` ([`Store.java`](Store.java), [`ChargeRecorder.java`](ChargeRecorder.java)):** Wrap `Store.insertCharge()` (now returning `boolean`) and `Store.importCharges()` in SQLite transactions; clear `charge_live` only after persistence succeeds and pin `pending_end_ts` across retries.
- **`BUG-03`–`BUG-05` ([`Schema.java`](Schema.java), [`ChatGptBridge.java`](ChatGptBridge.java)):** Allow `expires_at_ms: 0` as no-expiry in `Schema.java`, exclude the display-only `explanation` string from unsafe command keyword scanning, and include all supported fields (`budget_charge_hour`, `auto_mode_enabled`, `exp_auto_advance`, `timeout_tier1_ms`, `timeout_tier2_ms`, `expires_at_ms`) in `previewAr()`.
- **`BUG-06` & `PERF-03` ([`DiagnosticZipExporter.java`](DiagnosticZipExporter.java), [`Main.java`](Main.java)):** Stream ZIP output directly to the SAF `OutputStream` with bounded memory, reuse cached fresh `BatteryStats` to prevent duplicate `dumpsys batterystats --charged` runs, redact `settings.json` keys/values and `device.json` firmware build in privacy mode, and escape JSON control chars in `escJson()`.
- **`BUG-18` ([`Main.java`](Main.java)):** Replaced static `diagZipFullMode` with distinct `REQ_EXPORT_DIAG_ZIP_PRIV` / `REQ_EXPORT_DIAG_ZIP_FULL` request codes, persisted pending VPN package in `onSaveInstanceState`, and staged pending report payloads in app cache.
- **`PERF-02` ([`Main.java`](Main.java)):** Added shared single-thread `BG_EXECUTOR`, moved `renderPage()` (`sample`, `Saver.run`, SQLite loads, `LocalMl.evaluateAll`), recovery/stop-saver actions, and all SAF imports/exports off the UI thread with `isFinishing()`/`isDestroyed()` guards, and reused preloaded `renderCharges`/`renderMlState` in `drawAnalytics()`.
- **Tests & tooling ([`test.sh`](test.sh), [`Phase1Test.java`](Phase1Test.java)):** Added `javac` fallback to `test.sh` when `ECJ` is unavailable and added 23 bilingual Phase 1 regression checks.

### Phase 1.1 — Stabilization Follow-up (`fix/phase1-stability`, PR #1)

- **Durable charge session queue & SQLite v8 ([`ChargeRecorder.java`](ChargeRecorder.java), [`Store.java`](Store.java)):** Added `ChargeRecorder.PendingQueue` (FIFO, bounded to 200, deduplicated by `(start_ts, end_ts)`), automatic migration of legacy `pending_end_ts`, atomic enqueue + active-slot clear before SQLite flush, and independent new-session startup when replugging. Bumped `pulsek.db` to **v8** with deduplication preserving latest row + `UNIQUE INDEX idx_charges_span(start_ts, end_ts)` and idempotent `insertWithOnConflict(CONFLICT_IGNORE)` + `chargeExists()` check.
- **Background execution safety & throttling ([`Main.java`](Main.java)):** Added `Main.RenderCoordinator` to coalesce rapid redraws, skip stale tasks at each stage, prevent UI navigation from triggering `sample()`/`Saver.run()`, and throttle automatic `onResume()` optimization to once per 60 s. Wrapped `sample()`, `Saver.run()`, SQLite loads, and `LocalMl.evaluateAll()` separately on `BG_EXECUTOR` with main-thread recovery delivery for fatal errors.
- **Staged report cache & ZIP privacy ([`Main.java`](Main.java), [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java)):** Added `Main.ReportCache` with unique rolling request codes (`1200..1299`), off-UI-thread atomic staging, explicit 4 MB oversize rejection (no silent 2 MB truncation), streaming export with immediate deletion on success/cancel/expiry/failure, 10-minute staleness rejection, and abandoned cache sweep on startup. Added `isPrivacyEntryAllowed()` runtime enforcement across every ZIP entry plus pure-Java redaction builders for `apps`, `wakelocks`, `network` (strips RSSI/signal level), and `optimizer_actions`.
- **Android-helper test infrastructure ([`test_android/Phase1AndroidTest.java`](test_android/Phase1AndroidTest.java), [`test_android.sh`](test_android.sh), [`docs/TESTING.md`](docs/TESTING.md)):** Committed reproducible JVM regression suite compiled against `out/classes` + `android.jar` covering all Phase 1 & 1.1 fixes, and added **Android API 37** to the compatibility validation plan.

### Phase 1.2 — Correctness Patch (`fix/phase1-stability`, PR #1)

- **Decoupled optimization execution ([`Main.java`](Main.java)):** Split `Main.OptimizationCoordinator` out of `Main.RenderCoordinator` so UI navigation and render staleness never cancel explicit optimization requests. Pending force/auto flags are consumed only at actual worker execution start (`claimNextRun()`), `lastAutoRunMs` updates only after execution succeeds (`markExecuted()`), and concurrent requests coalesce safely into a single serialized follow-up pass applying the latest config.
- **Checked `SharedPreferences.commit()` durability ([`ChargeRecorder.java`](ChargeRecorder.java)):** Added failure-injectable `QueueStateStore`, `enqueueDurable()`, `drainDurable()`, and `volatileUnsaved` in-memory recovery buffer. Every `commit()` return value (migration, queue ack, active start, invalid clear, unplug enqueue, fallback `pending_end_ts`) is explicitly checked; failed prefs commits fall back to direct idempotent SQLite persistence and retain sessions in memory if both fail.
- **Regression tests ([`test_android/Phase1AndroidTest.java`](test_android/Phase1AndroidTest.java)):** Added reproduction tests for rapid navigation during sampling/optimization, throttle/coalescing invariants, and `SharedPreferences.commit()` / SQLite failure-injection tests.

### Phase 2 — Battery Efficiency & Background Optimization (`feat/phase2-battery-efficiency`)

- **Adaptive scheduling ([`AdaptiveScheduler.java`](AdaptiveScheduler.java), [`Main.java`](Main.java)):** Added pure-Java context-aware `JobScheduler` planning (30m active/high drain/learning, 45m steady on / shallow off, 60m deep idle low-conf / low battery / thermal, 90m deep idle stable, 120m charging / disabled), 15-minute reschedule hysteresis, idle-safe daily digest deferral (36 h overdue fallback), and throttled `onResume()` user-activity tracking.
- **Shizuku & BatteryStats efficiency ([`CommandCache.java`](CommandCache.java), [`ShizukuBridge.java`](ShizukuBridge.java)):** Centralized execution with TTL caches (never returning expired entries as fresh), mutating-command bypass + automatic read invalidation (`am set-standby-bucket`), `CompletableFuture` in-flight deduplication, exponential backoff (10 s → 10 m) for command & transport failures, cached `isInstalled()` (5 m TTL), charging-transition `invalidateBatteryStats()`, and preserved rootless `DUMP` / `"none"` fallback.
- **Database & memory optimization ([`Store.java`](Store.java)):** Added `sampleRevision()`, unmodifiable revision-cached `loadAll()`, indexed `loadSince()` / `loadRecent()`, `cur.getCount()` pre-sized lists, conditional pruning via `approxSampleCount`, and `MAX_GPT_HISTORY = 200` pruning on `chatgpt_history` (`DEBT-04`). Schema remains **v8**.
- **Screen-off, settings & concurrency efficiency ([`Saver.java`](Saver.java), [`PulseWidget.java`](PulseWidget.java), [`Notifier.java`](Notifier.java), [`BootReceiver.java`](BootReceiver.java), [`Main.java`](Main.java)):** Single `Model.hourlyProfile()` pass; skips `loadAll()` when inactive; dirty-checks `off_since`, `(tier, reason, status)`, `setLowPower()`, `setAutoSyncPaused()`, and `PulseWidget.widgetSignature(...)` (single `BatteryInfo` read per batch); gates `"PulseReview"` with `hasActiveAiActions()` (`AdaptiveAi.STATUS_ACTIVE`) and `Saver.class` lock (`PERF-05`); checks `getNotificationChannel()` before recreating channel (`PERF-07`); moves `BootReceiver` `Saver.run()` off the main thread via `goAsync()`; caches `LocalMl.ModelState` by `store.sampleRevision()` without modifying ML algorithms (`PERF-06`); guards raw UI helper callbacks with `runOnUiIfAlive()` (`PERF-04`).
- **Self-consumption monitor ([`PerfMonitor.java`](PerfMonitor.java), [`Main.java`](Main.java)):** Added lock-free internal counters and one compact read-only card in Settings clearly separating `[Measured session counters]` from `[Estimate]` overhead, never inferring mAh or fabricated battery savings.
- **Tests, benchmarks & audit ([`Phase2Test.java`](Phase2Test.java), [`test_android/Phase2AndroidTest.java`](test_android/Phase2AndroidTest.java), [`docs/PERFORMANCE_AUDIT.md`](docs/PERFORMANCE_AUDIT.md)):** Added 79 bilingual pure-Java checks + 45 Android-helper checks and reproducible synthetic JVM micro-benchmarks. 120Hz, Shizuku/rootless, EN/AR RTL, ML algorithms, and package/DB compatibility preserved.
- **Phase 2.1 corrective patch (`b46f811`, merged via PR #2 `b5136f4`):** Fixed in-flight `CommandCache` invalidation race, reconciled `JobScheduler.getPendingJob(27)` as source of truth (`AdaptiveScheduler.effectiveIntervalMin()`), deduplicated Binder IPCs in `ShizukuBridge`/`Saver`, and reused preloaded `BatteryInfo.Snapshot` in `Main.Sampler`.

### Phase 3A — Measurement Correctness & Application Attribution (`feat/phase3-adaptive-battery-ai`)

- **Full AI/ML audit ([`docs/AI_AUDIT_PHASE3.md`](docs/AI_AUDIT_PHASE3.md)):** Audited `ML-01`–`ML-10` and all 11 AI/attribution modules; staged roadmap splits Phase 3 into 3A–3E. Stages 3B–3E await independent review of 3A.
- **`BUG-10` & `BUG-20` ([`BatteryStatsParser.java`](BatteryStatsParser.java)):** Deferred `Computed drain:` sanity cap until `finalizeReport()`, parsed `--checkin` `startClockTime` epoch + `cpu`/`fg`/`jb`/`wua`/`sr` counters while preserving counters on `pwi`, extracted inline `fg:`/`bg:` mAh, added `isSystemUid`/`uidKind`/`attributionScore`/`backgroundEvidence`, deduplicated by `uid`, and hardened `diff()` with `epochVerified`, `resetReason`, `realtimeMs`/`uptimeMs`/`screenOffMs` and per-app monotonic rollback checks while preserving all delta fields.
- **UID classification ([`UidResolver.java`](UidResolver.java)):** Fixed negative integer UIDs misclassifying as `KIND_SYSTEM` (now `KIND_UNKNOWN`) and added `uXsY` multi-user system UID classification.
- **`ML-06` ([`WakelockEngine.java`](WakelockEngine.java)):** Tightened `LEGIT_HINTS` (removed broad `"alarm"` substring), stopped fabricating `hrs = 1.0` on missing/short windows (returns `-1.0` + `"Insufficient window"`), and resolved shared/system owners via `UidResolver`.
- **`BUG-11` ([`IdleAnalyzer.java`](IdleAnalyzer.java)):** Counted unique indented packages across Doze whitelist sections instead of header lines, and returned `"unknown"` when `uptimeMs > realtimeMs`.
- **Interval validation ([`IntervalEngine.java`](IntervalEngine.java)):** Validated `endTs > 0` and `0 <= level <= 100`, deduplicated identical rows in `summarize()`, used `screenOnFrac` before legacy `screenOn` for `overnightRate`, and added `isSnapshotStale()`.
- **Regression tests ([`Phase3ATest.java`](Phase3ATest.java)):** Added bilingual coverage for resets, shared UIDs, charging boundaries, missing data, duplicates, insufficient history, counter discontinuities, clock changes, invalid/stale snapshots, and legacy v1 migration codec.

### Phase 3A.1 — Verified Epochs & Evidence Isolation (`feat/phase3-adaptive-battery-ai`, PR #3)

- **Centralized evidence validator ([`EvidenceValidator.java`](EvidenceValidator.java)):** Added 3-grade validation (`GRADE_INFO`, `GRADE_RECOMMEND`, `GRADE_AUTO`) and stateful `Tracker` separating informational display cache from verified decision-grade baseline/diff state.
- **Charging & reset boundary isolation ([`Saver.java`](Saver.java), [`Main.java`](Main.java), [`BootReceiver.java`](BootReceiver.java)):** Invalidates decision-grade evidence on `charging_started`, `charging_stopped`, `charge_burst`, `reboot_detected`, `epoch_changed`, and monotonic discontinuities while preserving display cache; displays explicit EN/AR evidence status/uncertainty in the BatteryStats card; records rejection codes in `DiagLog`.
- **Prevent false AI success ([`AdaptiveAi.java`](AdaptiveAi.java), [`BatteryStatsParser.java`](BatteryStatsParser.java)):** Added `deltaVerified`, `hasWakelockSection`, `evaluateVerified()`, and `lastEvalRejection()`; blocks shared/system/isolated/unknown/low-attribution UIDs in planning and evaluation; rejects missing wakelock sections and disables device-level fallback when per-app baselines exist. Preserves `V20Test` and `V22Test` compatibility.
- **Regression tests ([`Phase3A1Test.java`](Phase3A1Test.java)):** Deterministic EN/AR coverage of epoch-less snapshots, charging transitions, brief bursts, stale snapshots, shared/system/isolated/unknown/low-attribution UIDs, missing mAh/wakelock data, counter resets, unverified AI boundary rejection, same-epoch evaluation, and recovery.

### Phase 3A.2 — Per-UID, Per-Metric Validity Tracking (`feat/phase3-adaptive-battery-ai`, PR #3)

- **Independent per-metric states ([`BatteryStatsParser.java`](BatteryStatsParser.java)):** Tracked `METRIC_MISSING`, `METRIC_EXPLICIT_ZERO`, `METRIC_VALID_POS`, `METRIC_UNSUPPORTED`, `METRIC_INVALID`, and `METRIC_RESET` independently for `energy`, `fgEnergy`, `bgEnergy`, `wakelock`, `cpu`, `fg`, `alarm`, `job`, and `radio` (including `wakelockCount` rollback checks). Preserved explicit zeros in `Report.allApps` for accurate diffing while keeping `Report.topApps` filtered (`V30Test` compatible). Marked unsupported `--checkin` metrics as `METRIC_UNSUPPORTED`.
- **Strict delta & evaluation propagation ([`EvidenceValidator.java`](EvidenceValidator.java), [`AdaptiveAi.java`](AdaptiveAi.java)):** Added `validateMetricForEvaluation()`, removed report-wide `hasWakelockSection` reliance in `evaluateWithPerApp()`, required usable per-UID states in `countAutoEligibleIdleCandidates()` and `planWithHibernation()`, preserved independent energy evaluation when wakelocks are missing, recorded measured `afterRate` accurately, and added EN/AR rejection reasons.
- **End-to-end tests ([`Phase3A2Test.java`](Phase3A2Test.java)):** Added 60 parser-to-evaluation checks covering Reproductions A & B, missing endpoints, explicit zeros, positive-to-zero and rollback deltas, truncated/checkin reports, shared UIDs, independent validity, and recovery.

### Phase 3B — Personalized Incremental Learning & Calibrated Forecasting (`feat/phase3b-personalized-learning`)

- **`ML-01` & `PERF-06` ([`LocalMl.java`](LocalMl.java), [`Main.java`](Main.java)):** Unified causal features (`LocalMl.causalFeatures()` / `Model.beforeInterval()`) across training, walk-forward validation, incremental updates, and inference; stopped leaking end-of-interval `tempC`/`saver` in `Main.sample()`. Replaced `O(T² × epochs)` retraining with single-pass `O(T)` chronological comparison across `prev_rate`, `recent_mean`, `ema`, `hourly`, `ml`, and `knn` with MAE/RMSE/bias/80%-coverage tracking, automatic fallback to the best simple baseline, bounded `O(1)` `incrementalUpdate()`, and versioned persistence with corruption recovery.
- **`ML-04` ([`IntervalEngine.java`](IntervalEngine.java), [`ConfidenceEngine.java`](ConfidenceEngine.java)):** Tracked real `screenOnSamples`, `screenOffSamples`, and `networkSamples` instead of `minutes / 35` approximations; added `evaluateWithForecast()` incorporating live 80%-interval coverage.
- **`ML-05` ([`BatteryBudget.java`](BatteryBudget.java)):** Replaced fixed `92/78/52/28/12` lookup table with normal-CDF calibrated probabilities and 80% projected bounds only when `tests >= 10` and `residualSigma >= 0` (otherwise `-1` / explicit uncalibrated label).
- **`ML-08` ([`Model.java`](Model.java)):** Normalized `Point.distance()` by active feature weight sum and corrected `backtestMae()` comment to describe expanding-window walk-forward validation.
- **Horizon forecasts, live error log & compact UI ([`ForecastEngine.java`](ForecastEngine.java), [`Main.java`](Main.java)):** Added remaining time, +1h/+3h/+6h %, target/bedtime %, SOT, idle rate, learned circular-mean next-charge estimate, pre-outcome `PendingForecast` evaluation excluding charging/gaps/clock jumps/reboots, versioned `ErrorLog` persistence with corruption recovery, and compact EN/AR RTL Analytics card loaded off the UI thread.
- **Tests & docs ([`Phase3BTest.java`](Phase3BTest.java), [`docs/AI_AUDIT_PHASE3.md`](docs/AI_AUDIT_PHASE3.md)):** Added 65 deterministic EN/AR checks (leakage, drift, cold start, restart/corruption, exclusions, calibration, circular next charge, CPU/memory benchmarks) and documented wakelock-only `0.35` attribution for Phase 3D without lowering `MIN_AUTO_ATTRIBUTION` (`0.60`).

### Phase 3B.1 — Live Calibration & Revision Ordering (`feat/phase3b-personalized-learning`, PR #4)

- **Dynamic calibration & offline/live separation ([`LocalMl.java`](LocalMl.java)):** Bumped `STATE_VERSION = 2`; eliminated frozen `tests` / `residualSigma`; added `priorHistory` and `preIssuedPred` overloads to `incrementalUpdate()` with honest `knnFallbackCount`; added `advanceWithHistory()` with bounded periodic (`RECALIB_INTERVAL = 20`) and drift-triggered recalibration plus FNV-1a `historyIdentity`.
- **Insert ordering & history checks ([`Store.java`](Store.java), [`Main.java`](Main.java)):** `Store.insert()` returns `boolean`; `Main.sample()` obtains pre-insert state before insert and publishes post-insert revision only on success (handling capped 2,000-row rollover); `getCachedMlState()` checks `matchesHistory()`; Analytics UI distinguishes offline vs live metrics.
- **Tests ([`Phase3B1Test.java`](Phase3B1Test.java)):** Added reviewer 140-point reproduction, fallback, pre-issued scoring, drift recalibration, equal-count replacement, capped rollover, and bounded `fullEvalCount` tests.

### Phase 3B.2 — Recalibration Ring Continuity & Metric Separation (`feat/phase3b-personalized-learning`, PR #4)

- **Continuous error rings & winner changes ([`LocalMl.java`](LocalMl.java)):** Bumped `STATE_VERSION = 3`; preserved `residualBuf` (pre-issued) and `reconBuf` (reconstructed shadow, same winner) across recalibration & restart; strictly separated offline, live pre-issued, and reconstructed shadow metrics (never calling reconstructed estimates live); prevented overlap double-counting (`tests = offlineTests + preIssuedSinceOffline`); tracked `winnerChangeCount` and kept sigma conservative across model switches.
- **Confidence & UI ([`Main.java`](Main.java)):** Passed non-overlapping `offlineTests` to `ConfidenceEngine` and displayed Offline, Live pre-issued, and Reconstructed shadow (not live) metrics separately.
- **Tests ([`Phase3B1Test.java`](Phase3B1Test.java), [`Phase3BTest.java`](Phase3BTest.java)):** Added exact 141-row `advanceWithHistory(..., 2.0)` continuity checks against independent rolling RMSE across recalibrations & restart, shadow continuity without saved forecasts, and model-switch preservation.

## 3.2 · Build 16 · Plus Ultra preview

- Added a five-tab dashboard, custom battery gauge, adaptive icon and navy theme.
- Added English-first navigation and Arabic RTL switching.
- Preserved the earlier Android package and backup identity.
- Improved forecast scoring, telemetry round trips and matched-period comparisons.

## 3.1 · Build 15 · Pulse K Save

- Separated per-packet timing from UID power estimates and improved screen-off sleep parsing.
- Added optional idle scanning and stronger checks for stale measurements, shared identities and restoration.
- Separated the system reporting window from rolling observations.

## 3.0 · Build 14 · Pulse K Save

- Added Autopilot and Adaptive Idle, a battery budget, grouped UID reporting and two diagnostic export modes.
