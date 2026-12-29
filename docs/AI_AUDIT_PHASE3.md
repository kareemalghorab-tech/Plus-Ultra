# AI, ML & Attribution Audit — Phase 3

> **Branch:** `feat/phase3-adaptive-battery-ai` (from merged `develop` @ `b5136f4`)  
> **Stage implemented in this PR:** **Phase 3A only** (measurement correctness & application attribution). Stages 3B–3E await independent review before implementation.  
> **Target device:** Samsung SM-S741B (Android 17 / API 37, 120Hz display, Shizuku + rootless).

---

## 1. Module-by-Module Audit (`ML-01`–`ML-10` + 11 Core Modules)

| Module | Current Role | Key Findings / Issues Identified | Target Stage |
| --- | --- | --- | --- |
| **`BatteryStatsParser.java`** | Text + `--checkin` dump parser & delta diff | `BUG-20`: `drainLimit = totalEstMah * 1.01` enforced only *after* `Computed drain:` line appeared. `BUG-10`: `parseCheckin()` omitted `epoch`, `cpu`, `fg`, `jb`, `wua`, `sr` and dropped counters on `pwi`. `diff()` dropped `fgMs`/`cpuMs`/`jobCount`/`mobileRadioMs`/`fgMah`/`bgMah` and skipped `realtimeMs`/`uptimeMs`/`screenOffMs` & per-app rollback checks. Inline `fg:`/`bg:` mAh was ignored. | **Fixed in 3A** |
| **`UidResolver.java`** | UID classification & shared-group protection | Negative integer UIDs (`"-1"`) evaluated `(-1 % 100000) < 10000` and misclassified as `KIND_SYSTEM`. Multi-user system UIDs (`u10s1000`) were unclassified. Shared UID groups correctly blocked single-package attribution. | **Fixed in 3A** |
| **`WakelockEngine.java`** | Partial/kernel wakelock & alarm ranking | `ML-06`: `LEGIT_HINTS` included broad `"alarm"` substring (hiding third-party ad/analytics alarm wakelocks); defaulted missing/short `timeOnBatteryMs <= 60s` to `hrs = 1.0` (fabricating `/hr` rates); owner label used `uidToPkg.getOrDefault()` instead of `UidResolver` (blaming first package of shared UID). | **Fixed in 3A** |
| **`IdleAnalyzer.java`** | Doze state & CPU Deep Sleep analyzer | `BUG-11`: `whitelistCount++` counted *header lines* (max 2) instead of actual whitelisted packages. `analyze()` silently clamped `uptimeMs > realtimeMs` instead of returning `"unknown"`. | **Fixed in 3A** |
| **`IntervalEngine.java`** | Discharging interval validation & summaries | `evaluateInterval()` did not check `endTs <= 0` or `level > 100`. `summarize()` double-counted duplicate `(ts, levelStart, levelEnd, rate)` samples and checked `screenOn == 0` before `screenOnFrac` in `overnightRate`. No `isSnapshotStale()` helper. | **Fixed in 3A** |
| **`LocalMl.java`** | Online L2 linear SGD model, anomaly check, drift check | `ML-01`: `train()` uses actual `screenOn`, `netType`, `thermal`, while `evaluateAll()` predicts on `Model.beforeInterval(target)` (which masks those fields to `-1`). `evaluateAll()` retrains from scratch at each of the last 35 steps (`O(T² × epochs)`). `detectAnomaly()` uses fixed `max(8.5, expected * 1.6)` rather than robust personal spread (MAD/IQR). `bestByTimeSlot()` & `estimateTimeSaved()` don't match confounding factors. | Planned: **3B / 3C** |
| **`Model.java`** | kNN forecaster, backtest, hourly stats | `ML-08`: `distance()` skips missing features without normalizing by active feature count; comment says `"Leave-one-out MAE"` though loop runs expanding-window walk-forward. `ML-10`: hardcodes Fri–Sat weekend. | Planned: **3B** |
| **`ConfidenceEngine.java`** | 10-metric confidence matrix | `ML-04`: `countApprox(minutes)` estimates sample counts as `minutes / 35` instead of counting real intervals. | Planned: **3B / 3E** |
| **`BatteryBudget.java`** | Endurance & target-hour budget forecast | `ML-05`: `reachProbabilityPct` is a fixed 5-step lookup (`92/78/52/28/12`) rather than calibrated against historical forecast residuals/MAE. Does not incorporate screen-on vs screen-off blend. | Planned: **3B** |
| **`ScreenOffOptimizer.java`** | 5-stage screen-off state machine | Uses fixed `offRate >= 1.2` threshold instead of personalized idle baseline (Wi-Fi vs cellular, weak vs strong signal, overnight vs daytime). | Planned: **3C** |
| **`AppScorer.java`** | Multi-signal background app scorer | Properly enforces shared UID & core-integrity immunity and avoids cumulative-only penalties; should incorporate `AppDrain.attributionScore` and `fgMah`/`bgMah` added in 3A, plus explicit protection categories for banking/health/VPN/keyboard/launcher/accessibility. | Planned: **3D** |
| **`AdaptiveAi.java`** | Closed-loop app restriction & rollback AI | `ML-07`: passes `null` for `userPolicies` into `SmartWhitelist.isProtected()`. `ML-02`: device-level fallback compares unweighted post-action mean against `beforeRate` without matching screen/network/thermal. Per-app evaluator should require `epochVerified` / consistent delta windows and persist full audit records. | Planned: **3D / 3E** |
| **`AutopilotEngine.java`** | 4-level autonomy coordinator | Level 2 (`ASSISTED`) and Level 3 (`AUTONOMOUS`) evaluate `canAutoApply` identically inside `decide()`. `ML-10`: hardcodes `"Work/clinic context"`. | Planned: **3D** |
| **`ExperimentEngine.java`** | Single-variable tweak A/B evaluator | `ML-02`: ignores `screenOnFrac`, `mixedFlag`, `durationMin`, and `thermal` when matching before/after samples. Only evaluates tweaks, not full causal-vs-correlational confidence. | Planned: **3E** |
| **`AutoModeRule.java`** | Mode scheduler with sanity guard | Hardcodes `nightStartHour:30` instead of `nightStartHour:00` (mismatch with UI/Saver expectations). `auto_pocket`/`auto_commute`/`auto_night` preferences have no UI controls. | Planned: **3D / 3E** |

---

## 2. Phase 3A Fixes Implemented

- **[`BatteryStatsParser.java`](../BatteryStatsParser.java)**:
  - Deferred `Computed drain:` sanity cap (`totalEstMah * 1.01`) into `finalizeReport()` so oversize UID lines appearing before `Computed drain:` are excluded (`BUG-20`).
  - Upgraded `parseCheckin()` (`BUG-10`) to extract `startClockTime` epoch (`checkin:<ms>`), `cpu`, `fg`, `jb`, `wua`, and `sr`, and preserve all existing counters when `pwi` updates `mah`.
  - Added inline `fg:` / `bg:` mAh extraction and attribution metadata (`isSystemUid`, `uidKind`, `attributionScore`, `backgroundEvidence`) without breaking existing constructors.
  - Deduplicated by `uid` instead of dropping counters across labels.
  - Hardened `diff()` with `epochVerified`, `resetReason` (`missing_snapshot`, `format_mismatch`, `truncated`, `epoch_changed`, `time_rollback`, `counter_discontinuity`), `realtimeMs`/`uptimeMs`/`screenOffMs` rollback detection, per-app monotonic checks across `mah`/`wakelockMs`/`alarmWakeups`/`fgMs`/`cpuMs`/`jobCount`/`mobileRadioMs`, and complete delta field propagation. Shared UID groups remain `sharedUid = true`, `restrictable = false`, and low `attributionScore`.
- **[`UidResolver.java`](../UidResolver.java)**:
  - Negative integer UIDs now classify as `KIND_UNKNOWN` (not `KIND_SYSTEM`).
  - Added `uXsY` multi-user system UID classification and user ID extraction.
- **[`WakelockEngine.java`](../WakelockEngine.java)** (`ML-06`):
  - Removed overly broad `"alarm"` substring from `LEGIT_HINTS` (retaining specific clock/alarm descriptors).
  - Replaced fabricated `hrs = 1.0` fallback with `-1.0` rates and `"Insufficient window"` tag when `timeOnBatteryMs <= 60s`.
  - Resolved partial wakelock and wakeup alarm owners via `UidResolver.resolve()` so shared UID groups are never blamed on a single package.
- **[`IdleAnalyzer.java`](../IdleAnalyzer.java)** (`BUG-11`):
  - Counts unique indented package entries across `Whitelist user apps:`, `Whitelist (except idle)`, and `Whitelist system apps:` instead of counting header lines.
  - Returns `"unknown"` when `uptimeMs > realtimeMs` instead of silently clamping.
- **[`IntervalEngine.java`](../IntervalEngine.java)**:
  - Validates `endTs > 0` and `0 <= level <= 100`.
  - Deduplicates identical `(timestamp, levelStart, levelEnd, rate)` rows in `summarize()`.
  - Uses `screenOnFrac` before legacy `screenOn` for `overnightRate`.
  - Added `isSnapshotStale(snapshotTs, nowMs, maxAgeMs)`.

### Phase 3A.1 — Verified Epoch & Evidence Isolation Follow-Up

- **[`EvidenceValidator.java`](../EvidenceValidator.java)** (pure Java): Centralized 3-grade validator (`GRADE_INFO`, `GRADE_RECOMMEND`, `GRADE_AUTO`) and stateful `Tracker` separating the informational display cache from decision-grade baseline & delta state. Requires verified non-empty epoch, non-truncated, non-stale (`IntervalEngine.isSnapshotStale()`), monotonic timing, `>= 30 min` / `<= 6 h` window, non-shared single-app UID (`attributionScore >= 0.60`), and non-negative mAh for automated evidence.
- **[`Saver.java`](../Saver.java)**, **[`Main.java`](../Main.java)**, **[`BootReceiver.java`](../BootReceiver.java)**: Invalidates decision-grade evidence on `charging_started`, `charging_stopped`, `charge_burst`, `reboot_detected`, `epoch_changed`, `truncated`, and monotonic discontinuities while preserving the informational display cache. Surfaces explicit EN/AR evidence status/uncertainty in the BatteryStats analytics card and logs rejection codes in `DiagLog`.
- **[`AdaptiveAi.java`](../AdaptiveAi.java)** & **[`BatteryStatsParser.java`](../BatteryStatsParser.java)**: Added `deltaVerified`, `hasWakelockSection`, `evaluateVerified()`, and `lastEvalRejection()`; blocks shared/system/isolated/unknown/low-attribution UIDs in both `planWithHibernation()` and `evaluateWithPerApp()`; rejects missing wakelock sections instead of treating `0` as `-100%` success; prevents falling back to unrelated device-level samples when per-app baselines exist. Preserves `V20Test` and `V22Test` compatibility.

### Phase 3A.2 — Per-UID, Per-Metric Validity Tracking

- **[`BatteryStatsParser.java`](../BatteryStatsParser.java)**: Added 6 explicit per-UID metric states (`METRIC_MISSING`, `METRIC_EXPLICIT_ZERO`, `METRIC_VALID_POS`, `METRIC_UNSUPPORTED`, `METRIC_INVALID`, `METRIC_RESET`) across `energy`, `fgEnergy`, `bgEnergy`, `wakelock`, `cpu`, `fg`, `alarm`, `job`, and `radio` (plus `wakelockCount` rollback checks in `diff()`). Preserves explicit-zero rows in `Report.allApps` for accurate diffing while keeping `Report.topApps` filtered to meaningful entries (`V30Test` compatible). Marks `fgEnergy`/`bgEnergy`/`radio` as `METRIC_UNSUPPORTED` in `--checkin` reports. Propagates `UNKNOWN` / `-1` for unavailable delta counters and rejects apps only on explicit `METRIC_RESET` discontinuities—never discarding an app's independently valid energy delta when wakelocks are missing.
- **[`EvidenceValidator.java`](../EvidenceValidator.java)** & **[`AdaptiveAi.java`](../AdaptiveAi.java)**: Added `validateMetricForEvaluation()`, completely removed reliance on report-wide `hasWakelockSection` in `evaluateWithPerApp()`, required usable per-UID `wakelockState` and `alarmState` in `countAutoEligibleIdleCandidates()`, guarded `planWithHibernation()` against `INVALID`/`UNSUPPORTED`/`RESET` states, recorded the evaluated metric's actual `afterRate`, and added bilingual EN/AR rejection reasons (`missing/unsupported/invalid/reset` energy and wakelock data).
- **[`Phase3A2Test.java`](../Phase3A2Test.java)**: Added 60 end-to-end parser-to-evaluation regression checks covering Reproductions A & B, missing ending wakelock/energy, explicit zero at both endpoints, positive-to-zero and worse deltas, `wakelockCount` rollback, truncated/checkin unsupported reports, shared UIDs, independent validity of energy vs wakelock, and recovery after complete measurements return.

### Phase 3B — Personalized Incremental Learning & Calibrated Forecasting

- **Fixes implemented:** `ML-01` (identical causal features via `LocalMl.causalFeatures()` / `Model.beforeInterval()` for both train and inference; `Main.sample()` no longer leaks end-of-interval `tempC` or `saver`), `ML-04` (real `screenOnSamples`, `screenOffSamples`, and `networkSamples` in `IntervalEngine.Summary` and `ConfidenceEngine`), `ML-05` (`BatteryBudget` replaces fixed `92/78/52/28/12` lookup with normal-CDF calibrated probabilities and 80% bands only when `tests >= 10` and `residualSigma >= 0`), `ML-08` (normalized `Model.Point.distance()` by active feature weight and corrected `backtestMae()` comment), and `PERF-06` (single-pass `O(T)` chronological walk-forward evaluator + `O(1)` `LocalMl.incrementalUpdate()`).
- **Model comparison & fallback ([`LocalMl.java`](../LocalMl.java)):** Evaluates 4 simple baselines (`prev_rate`, `recent_mean`, `ema`, `hourly`) against 2 lightweight personalized models (`ml` causal linear SGD, `knn` normalized kNN) strictly chronologically with zero future-data leakage. Selects a personalized model only when `tests >= 10`, MAE strictly beats the best baseline, and RMSE stays within `<= 1.05x`; otherwise falls back to the best baseline. Persists versioned bounded state (`STATE_VERSION = 1`, `<= 4 KB`, ring buffers `MAX_RECENT = 12`, `MAX_RESIDUALS = 40`) with strict corruption recovery.
- **Horizon forecasts & live error tracking ([`ForecastEngine.java`](../ForecastEngine.java), [`Main.java`](../Main.java)):** Forecasts remaining time (to reserve and 0%), +1h/+3h/+6h % (with 80% bounds when calibrated), user target hour %, bedtime %, remaining SOT, idle drain rate, circular-mean next charging opportunity (requires `>= 3` consistent sessions), and calibrated `BatteryBudget`. Stores forecasts *before* intervals start and scores outcomes *only* on compatible valid, non-charging, gap-free, non-clock-jumped intervals (`ErrorLog`, bounded to 60 entries, versioned + corruption recovery). Compact EN/AR RTL Analytics card displays active winner/fallback, MAE/RMSE/bias/coverage, horizon forecasts, and live recorded errors; loaded off the UI thread.
- **Held-out synthetic benchmark (`Phase3BTest`, diurnal `n=100`, `tests=80`, JVM host):**
  - Winner: `knn` (`fallback=false`), **80%-interval coverage:** `90.9%`
  - **ML (causal linear):** MAE `0.81`, RMSE `1.03`, Bias `+0.05`
  - **kNN (normalized):** MAE `0.44`
  - **Baselines:** Hourly `0.89`, Prev-rate `1.22`, EMA `2.58`, Recent-mean `2.66`
  - **CPU & memory:** `evaluateAll(200) = 11 ms`, `200 × incrementalUpdate = 0 ms`, `serializedState = 1029 bytes`.
  - *Limitation:* Synthetic benchmarks confirm algorithmic correctness and cost bounds only; real-world prediction accuracy on Samsung SM-S741B (Android 17 / API 37) requires physical-device data. Gaussian `sqrt(h)` horizon scaling in `BatteryBudget` is an approximation and may underestimate non-stationary burst drain. `ML-10` (regional Fri/Sat weekend default) remains unchanged for a later stage.

### Phase 3B.1 — Live Calibration, History Identity & Revision Ordering

- **[`LocalMl.java`](../LocalMl.java) (`STATE_VERSION = 2`):** Fixed frozen `tests` / `residualSigma` by separating **offline walk-forward** metrics (`offlineTests`, `offlineMae`, `offlineRmse`, `offlineBias`, `offlineSigma`, `offlineCoveragePct`) from **live incremental** metrics (`liveCount`, `liveMae`, `liveRmse`, `liveBias`, `liveSigma`, `liveCoveragePct`) updated on every `incrementalUpdate()`. Added `incrementalUpdate(st, priorHistory, p)` and `preIssuedPred` overload so `knn` predicts with real history (and records `knnFallbackCount` honestly when history is absent). Added `advanceWithHistory()` with bounded periodic recalibration (`RECALIB_INTERVAL = 20`) and drift-triggered early recalibration (`liveSigma > 1.5x offlineSigma` after `>= 8` live samples), plus 64-bit FNV-1a `computeHistoryIdentity()` / `matchesHistory()` detecting equal-count replacements, imports, and capped 2,000-row rollovers.
- **[`Store.java`](../Store.java) & [`Main.java`](../Main.java):** Made `Store.insert()` return `boolean`; fetched consistent pre-insert `mlState` *before* `store.insert(record)` bumps `sampleRevision()`; published matching post-insert revision only when insert succeeds; reloaded capped 2,000-row tables after prune so `historyIdentity` stays exact; verified `matchesHistory()` on cache hit & restart restore; updated Analytics UI to display offline vs live metrics and recalibration count separately.
- **[`Phase3B1Test.java`](../Phase3B1Test.java):** Added regression tests for the reviewer's 140-point reproduction, honest `knnFallbackCount`, exact pre-issued forecast scoring, drift-triggered early recalibration, v2/v1 persistence recovery, equal-count replacement & capped 2,000-row rollover detection, and bounded `fullEvalCount` (3 full evaluations across 55 inserts).

### Phase 3B.2 — Recalibration Ring Continuity & Strict Metric Separation

- **[`LocalMl.java`](../LocalMl.java) (`STATE_VERSION = 3`):** Fixed loss of calibration across `advanceWithHistory()` recalibrations by preserving the full rolling pre-issued residual ring buffer (`residualBuf`, `residualCount`, `residualHead`) and live coverage counters across recalibration and serialization/restart. Strictly separated three metric families: **offline** walk-forward (`offlineTests`, `offlineSigma`, max 80), **live pre-issued** saved forecasts (`liveCount`, `residualBuf`, `liveSigma`, `liveCoveragePct`), and **reconstructed shadow** estimates (`reconstructedCount`, `reconBuf`, `reconSigma` — never labeled live and never counted toward `tests` / confidence). Prevented overlap double-counting via `tests = offlineTests + preIssuedSinceOffline` (resets `preIssuedSinceOffline` when recalibration absorbs rows into `offlineTests`). On winner change, `preIssued` history stays intact, `reconBuf` resets cleanly for the new model, `winnerChangeCount++`, and `residualSigma` stays conservative (`max(offlineSigma, liveSigma)`).
- **[`Main.java`](../Main.java):** Passed non-overlapping `offlineTests` to `ConfidenceEngine.evaluateWithForecast()`; updated Analytics card to display **Offline**, **Live pre-issued**, and **Reconstructed shadow (not live)** metrics separately alongside `[recalibs, switches]`.
- **[`Phase3B1Test.java`](../Phase3B1Test.java) & [`Phase3BTest.java`](../Phase3BTest.java):** Verified exact reviewer reproduction (`makeDiurnalSeries(141, ..., 42L, 0.3)` + `advanceWithHistory(..., 2.0)`) against independent rolling RMSE arithmetic across multiple recalibrations and a v3 serialize/deserialize restart, plus shadow continuity without saved forecasts and model-switch preservation.

### Phase 3C — Lightweight Personalized Drain Anomaly Detection (Informational Only)

- **[`DrainAnomalyEngine.java`](../DrainAnomalyEngine.java):** Pure-Java stratified anomaly detector comparing completed valid intervals strictly against earlier, non-overlapping, deduplicated personal history (`h.timestamp <= targetStartTs`, `>= 25 min` exposure, no level-rise/charging, latest 60 per stratum). Stratifies by screen regime (`overnight`, `screen_off`, `screen_on`, `mixed`), network (`wifi`, `cell`, `offline`, `unknown`), and measured signal (`poor`, `normal`, `unknown`) with explicit fallback disclosure (`exact` → `relaxed_signal` → `relaxed_network`, never mixing `mixed` vs pure). Uses robust Median / MAD (`1.4826 * MAD`, floored at `0.25`), 1% battery quantization guard (`60 / durationMin`), foreground-use false-positive guard (`screen_on` requires `>= 4.5%/h` excess & `>= 1.8x` & `z >= 3.5`), uncertainty downgrade to `watch` for unmatched poor signal / sparse baselines (`6..9`), and a bounded in-memory 6-hour per-stratum `IncidentTracker` cooldown.
- **Integrations ([`LocalMl.java`](../LocalMl.java), [`ScreenOffOptimizer.java`](../ScreenOffOptimizer.java), [`Main.java`](../Main.java)):** Added `LocalMl.detectAnomaly(target, priorHistory)` and `ScreenOffOptimizer.stepWithBaseline(...)` (strictly `allowApply = false`, informational only). Added compact EN/AR RTL `Personalized drain check` card in `drawAnalytics()` using already-loaded `rows` with zero extra polling, wakeups, actions, or package blame.
- **Horizon band labeling ([`ForecastEngine.java`](../ForecastEngine.java), [`BatteryBudget.java`](../BatteryBudget.java)):** Labeled `+1h / +3h / +6h` and `BatteryBudget` bands explicitly as **estimates** (`est. band` / `نطاق تقديري`) where no horizon-specific calibration exists.
- **Limitations:** `IncidentTracker` cooldown state is in-memory per process (resets on app restart); signal stratification depends on `wifiRssi`/`cellLevel` being captured; physical-device validation on SM-S741B (Android 17 / API 37) is still pending before any sensitivity tuning claims.

### Phase 3C.1 — Signal Isolation, Missing-Signal Honesty & Cooldown Fix (PR #5)

- **`classifySignal()` active-radio isolation ([`DrainAnomalyEngine.java`](../DrainAnomalyEngine.java)):** Now inspects strictly the active transport using exact [`BatteryInfo`](../BatteryInfo.java) ranges (`netType == 1` → `wifiRssi` in `(-120, 0)`, `<= -82` `"poor"`; `netType == 2` → `cellLevel` in `[0, 4]`, `<= 1` `"poor"`; `0` offline / `-1` unknown → `"unknown"`). Eliminates cross-radio reads across all 4 reproduced `(netType, wifiRssi, cellLevel)` cases.
- **Missing-signal & unknown-network stratum honesty:** Matching `"unknown"` to `"unknown"` on Wi-Fi or cellular never selects `FALLBACK_EXACT` or `"high"` confidence; falls back to `relaxed_signal`, discloses `"signal missing (unmatched)"` / `"الإشارة غير متوفرة (غير مطابقة)"`, and downgrades spikes to `watch`. Unknown network falls back to `relaxed_network`/`low`. Offline uses `na` for signal.
- **UI self-suppression fix:** `IncidentTracker.allowAlert()` returns `true` when `nowMs == prev` so re-evaluating the exact same recorded incident (e.g., `drawAnalytics()` right after `Main.sample()`) is not suppressed as its own repeat; subsequent distinct incidents within 6 h remain suppressed.
- **Verification:** `Phase3CTest` expanded to **64 checks** (both `en` and `ar`); all 23 JVM suites, `PulseK.apk` (309K, v3 sig), `Phase1AndroidTest` (100 checks), and `Phase2AndroidTest` (48 checks) pass.

### Phase 3D — Graduated L0–L3 Application Control & Safety Hardening

- **[`AppControlEngine.java`](../AppControlEngine.java):** Pure-Java L0–L3 controller (`L0` observe, `L1` recommend default, `L2` reversible `"rare"` requiring explicit UID-bound per-app authorization, `L3` `"restricted"` requiring separate strong UID-bound opt-in AND `>= 2` verified repeat per-UID background-drain windows). Never force-stops, disables, or uninstalls apps.
- **Fail-closed protections & apply-time re-check:** Rejects emergency stop, charging/charging boundary, missing/stale/truncated/unverified/short-window evidence, shared/system/isolated/unknown/multi-package UIDs, UID identity change, attribution `< 0.60` (keeps single-package wakelock-only `0.35` strictly at L1 recommend), cumulative mAh alone, protected categories (calls, messaging, media, navigation, banking/auth, health/medical, alarm/calendar, VPN, keyboard/launcher/GMS, core system), runtime active/role apps (foreground, call, dialer, SMS, media, navigation, enabled accessibility, VPN service, IME, launcher, device admin), user whitelist, and manual bucket overrides.
- **Cache bypass, serialization, pre-write ownership & recovery ([`AppController.java`](../AppController.java)):** Added `getStandbyBucketFresh()` (`bypassCache = true`) before AND after every write and rollback (eliminating the 60 s cached bucket risk); serialized all mutations under one lock; persists ownership synchronously (`commit()`) BEFORE every write/rollback (aborts on commit failure); reconciles `pending_write`, `pending_rollback`, and `rollback_failed` after process death on `BG_EXECUTOR` without overriding manual changes.
- **Fixed IDs:** `BUG-12` (`AppController.syncPolicyWhitelist()` clears `whitelist/added` on ALL non-`PROTECTED` transitions), `ML-07` (`AdaptiveAi.planWithPolicies()` enforces full `AppPolicy` map + protected categories), and `AutopilotEngine` L2 vs L3 separation (`canAutoRestrictApps` / `allowAggressiveIdle` true only at L3).
- **EN/AR UI ([`Main.java`](../Main.java)):** Per-app L2/L3 opt-in toggles with UID binding & repeat counter in policy editor, EN/AR preview before apply, Stop & Undo controls, and rootless manual App Info guidance when Shizuku is inactive. Zero new polling or wakeups.
- **Remaining limitations:** Physical-device validation on SM-S741B (Android 17 / API 37) pending; Phase 3E (`autopilot_actions` SQLite audit log, matched-window causal evaluation, full AI dashboard) awaits review of 3D.

### Phase 3D.1 — Strict UID Identity, Live Evidence Reacquisition & Recovery Safety (PR #6)

- **Persisted UID enforcement ([`AppControlEngine.java`](../AppControlEngine.java), [`AppController.java`](../AppController.java)):** `rollback()` and `recoverPending()` verify `isValidAppUid(rec.uid) && resolveCurrentUid(pkg) == rec.uid` before any read/write/adoption/restore (zero writes and zero `onRecoveredApplied()` on removed, reinstalled, shared, system, or legacy invalid UIDs; marks `OWN_IDENTITY_MISMATCH`). Removed legacy ownership synthesis from `AppController.restoreApp()`. Valid same-UID rollback stays allowed after revoking L2/L3 auth or enabling Emergency Stop.
- **Normalized `AppDrain` & UID-bound evidence:** Added `normalizeAppUid()` (including multi-user `u10a200`), `appDrainMatchesPackageAndUid()`, and strict positive UID binding on L2/L3 auth. Repeat background-drain epochs (`bg_epochs_uid:<pkg>`) are bound to UID and cleared on identity change via `reconcileAuthForUid()` / `AppController.getAppAuth()`.
- **Live reacquisition at apply time:** Added monotonic `evidenceGeneration()` on `EvidenceValidator.Tracker` / `Saver`. `AppController.recheckGate()` reacquires live UID, charging/boundary, verified delta, epoch, generation, auth, policies, whitelist, and runtime protections right before mutation — never reusing stale dialog `in.stats`, `in.appDrain`, or `in.chargingBoundary`.

> **Note for Phase 3D (Wakelock-only Attribution = `0.35`):** Single-package apps with valid background wakelock evidence but missing per-UID mAh (`UNKNOWN`) intentionally retain `attributionScore = 0.35` (recommendation-grade). `EvidenceValidator.MIN_AUTO_ATTRIBUTION` (`0.60`) remains unchanged; wakelock-only apps stay strictly at L1 recommend.

---

## 3. Staged Roadmap & Remaining Work

- **3E (next after 3D review):** Closed-loop `autopilot_actions` SQLite persistence, matched-window evaluation (`ML-02`), bilingual AI dashboard, undo & learning reset controls.

---

## 4. Physical-Device Testing Checklist (Phase 3A — SM-S741B, Android 17 / API 37)

1. Upgrade install over Phase 2 APK: verify `pulsek.db` v8 records, preferences, and EN/AR setting remain intact.
2. Run Shizuku `dumpsys batterystats --charged` scan twice across the same charge cycle: verify `diff()` reports `epochVerified = true`, `resetDetected = false`, and preserves `fgMs`/`cpuMs`/`jobCount`/`mobileRadioMs`.
3. Plug/unplug or reset stats (`dumpsys batterystats --reset` if testing on a dev cycle): verify `resetDetected = true` with `epoch_changed` or `time_rollback`.
4. Verify a Samsung shared UID group (e.g., `android.uid.system` or multi-package AASA UID) stays marked non-restrictable and never blames a single package in wakelocks, alarms, or top apps.
5. Import a `--checkin` report: verify epoch, CPU, foreground, jobs, alarms, and sensors populate accurately.
6. Run `dumpsys deviceidle`: verify whitelist count matches actual unique packages listed under the whitelist headers.
7. Confirm **120Hz** display, rootless mode fallback, and EN/AR RTL display remain unchanged.
