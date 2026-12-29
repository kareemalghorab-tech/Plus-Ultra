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

---

## 3. Staged Roadmap & Remaining Work

- **3B (next after 3A review):** Fix `ML-01` (train/eval feature alignment), `ML-04` (real interval counts), `ML-05` (calibrated budget intervals), `ML-08` (normalized kNN distance + comment accuracy), incremental/lightweight learning.
- **3C:** Robust anomaly detection & personalized screen-off baselines (Wi-Fi vs cellular, signal, overnight vs day).
- **3D:** Graduated L0–L3 app control with full policy sync (`BUG-12`), `ML-07` fix, expanded protection categories, and Level 2 vs Level 3 separation.
- **3E:** Closed-loop `autopilot_actions` SQLite persistence, matched-window evaluation (`ML-02`), bilingual AI dashboard, undo & learning reset controls.

---

## 4. Physical-Device Testing Checklist (Phase 3A — SM-S741B, Android 17 / API 37)

1. Upgrade install over Phase 2 APK: verify `pulsek.db` v8 records, preferences, and EN/AR setting remain intact.
2. Run Shizuku `dumpsys batterystats --charged` scan twice across the same charge cycle: verify `diff()` reports `epochVerified = true`, `resetDetected = false`, and preserves `fgMs`/`cpuMs`/`jobCount`/`mobileRadioMs`.
3. Plug/unplug or reset stats (`dumpsys batterystats --reset` if testing on a dev cycle): verify `resetDetected = true` with `epoch_changed` or `time_rollback`.
4. Verify a Samsung shared UID group (e.g., `android.uid.system` or multi-package AASA UID) stays marked non-restrictable and never blames a single package in wakelocks, alarms, or top apps.
5. Import a `--checkin` report: verify epoch, CPU, foreground, jobs, alarms, and sensors populate accurately.
6. Run `dumpsys deviceidle`: verify whitelist count matches actual unique packages listed under the whitelist headers.
7. Confirm **120Hz** display, rootless mode fallback, and EN/AR RTL display remain unchanged.
