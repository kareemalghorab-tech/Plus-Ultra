# Project Status — Plus Ultra

> **Snapshot date:** 2026-12-29  
> **Baseline commit (`main`):** `249962d` (`Add Plus Ultra 3.2 Android source, bilingual tests and English documentation`)  
> **Integrated `develop` commit:** `dff7385` (PR #1–#6 merged: Phase 1–3D.1)  
> **Active PR branch:** `feat/phase3e-feedback` → `develop` (PR #7, Phase 3E, `3.3-beta` build `17`)  
> **Stacked PR branch:** `feat/3.4-context` → `feat/phase3e-feedback` (PR #8, Plus Ultra `3.4-beta` build `18`: 3.4A/3.4B/3.4C — sleep subset/nonfinite validation, manual temp nav guard, UID 1000/shared safety, overlap bounds, observed-only radio gen, idle baseline separation, strictly-prior matched calibration, dashboard & privacy-safe `ai_predictions.json`; see [`docs/PHASE_34A.md`](docs/PHASE_34A.md))  
> **Status:** Source preview (`3.4-beta`, `versionCode 18`, package `eg.kareem.pulse.save`, SQLite v9, `minSdkVersion 31`, `targetSdkVersion 35`, compatibility validation plan includes API 31–37; target device Samsung SM-S741B).

---

## 1. Executive Summary

Plus Ultra is a bilingual (English LTR / Arabic RTL) Android battery investigation and reversible power-management app written in Java without Gradle. It combines interval-based drain sampling, optional `dumpsys batterystats` parsing (via Shizuku, `DUMP`, or manual SAF import), on-device forecasting (`Model` kNN + `LocalMl` online L2 linear model), 13 power profiles, a 4-level Autopilot coordinator, per-app policy guards, single-variable experiments, and an offline `ChatGptBridge` JSON recommendation importer.

With Phase 2 added on `feat/phase2-battery-efficiency`, the codebase adds **3 pure-Java efficiency modules** ([`AdaptiveScheduler.java`](AdaptiveScheduler.java), [`CommandCache.java`](CommandCache.java), [`PerfMonitor.java`](PerfMonitor.java)), **2 Phase 2 test suites** ([`Phase2Test.java`](Phase2Test.java), [`test_android/Phase2AndroidTest.java`](test_android/Phase2AndroidTest.java)), and [`docs/PERFORMANCE_AUDIT.md`](docs/PERFORMANCE_AUDIT.md). All **17 pure-Java suites** pass in both `en` and `ar`, both Android-helper suites pass (`Phase1AndroidTest`: 100 checks, `Phase2AndroidTest`: 45 checks + benchmarks), and `PulseK.apk` (`277K`) verifies with APK Signature Scheme v3.

While core stability and efficiency foundations are implemented, the project has **not yet undergone physical-device validation** on SM-S741B (Android 17 / API 37). Real-world battery savings are **not claimed** without physical-device evidence.

---

## 2. Current Architecture

See [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) and [`docs/PERFORMANCE_AUDIT.md`](docs/PERFORMANCE_AUDIT.md) for the measurement model, data flow, and Phase 2 efficiency notes. The table below documents the concrete implementation layout across the repository.

### 2.1 Layer Breakdown

| Layer | Files | Responsibilities |
| --- | --- | --- |
| **App entry & platform components** | [`UltraApp.java`](UltraApp.java), [`Main.java`](Main.java), [`BootReceiver.java`](BootReceiver.java), [`PulseTile.java`](PulseTile.java), [`PulseWidget.java`](PulseWidget.java), [`LinkPause.java`](LinkPause.java), [`Notifier.java`](Notifier.java) | Language bootstrap, single-activity programmatic UI (5 tabs: Home / Pilot / Apps / Stats / More), `JobService` (`Main$Sampler`, Job ID `27`, adaptive 30–120 min cadence), async `goAsync()` boot/update receiver, Quick Settings tile, dirty-checked 2×1 home widget, optional 30-min local VPN sink (`VpnService`), channel-cached alert notifications. |
| **Control & system settings** | [`Saver.java`](Saver.java), [`Managed.java`](Managed.java), [`Extras.java`](Extras.java), [`TipsEngine.java`](TipsEngine.java), [`SettingsOwnership.java`](SettingsOwnership.java), [`AppController.java`](AppController.java), [`ShizukuBridge.java`](ShizukuBridge.java) | Profile enforcement, dirty-checked screen timeout/brightness/saver/sync writes, `aod_mode`/scan toggles, original-value ownership tracking, standby bucket control (`am get/set-standby-bucket`), cached/deduped/backoff-protected Shizuku / `DUMP` command execution. |
| **Efficiency & scheduling (Phase 2)** | [`AdaptiveScheduler.java`](AdaptiveScheduler.java), [`CommandCache.java`](CommandCache.java), [`PerfMonitor.java`](PerfMonitor.java) | Context-aware `JobScheduler` planning with 15-min hysteresis & digest deferral; TTL command caching, invalidation, in-flight dedup & exponential backoff; lock-free internal monitoring clearly separating measured counters from estimates. |
| **Storage & diagnostics** | [`Store.java`](Store.java), [`ExperimentStore.java`](ExperimentStore.java), [`ChargeRecorder.java`](ChargeRecorder.java), [`SleepSnapshot.java`](SleepSnapshot.java), [`DiagLog.java`](DiagLog.java), [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java), [`BatteryInfo.java`](BatteryInfo.java), [`AppVersion.java`](AppVersion.java) | SQLite (`pulsek.db`, schema v8, revision-cached reads, indexed `loadSince`/`loadRecent`, conditional pruning, capped `chatgpt_history`), 12 `SharedPreferences` files, durable charging-session pending queue, overnight snapshot, rolling diagnostic log (80 entries), streaming Privacy vs Full Developer ZIP export via SAF, battery/thermal/network telemetry reads. |
| **UI graphics & localization** | [`BoltView.java`](BoltView.java), [`Chart.java`](Chart.java), [`Charts.java`](Charts.java), [`Lang.java`](Lang.java), [`res/`](res/) | Custom battery gauge, legacy bar chart (`Chart.java`), `GaugeRingView` / `DrainBarChart` / `HourlyProfileChart` (`Charts.java`), runtime EN/AR toggle via `Lang.pick(en, ar)`. |
| **Pure-Java analytics & ML** | [`IntervalEngine.java`](IntervalEngine.java), [`Tracker.java`](Tracker.java), [`History.java`](History.java), [`Model.java`](Model.java), [`LocalMl.java`](LocalMl.java), [`SavingsCalculator.java`](SavingsCalculator.java), [`StudyEngine.java`](StudyEngine.java), [`ConfidenceEngine.java`](ConfidenceEngine.java), [`ChargeTracker.java`](ChargeTracker.java), [`Insight.java`](Insight.java), [`Review.java`](Review.java) | Interval validation & screen-on integration, kNN forecasting, online L2-regularized linear SGD model (algorithms unchanged in Phase 2), anomaly & drift detection, matched-period savings comparison, 10-metric confidence matrix, charge capacity estimation, repeat-drain app review. |
| **Pure-Java parsers & intelligence** | [`BatteryStatsParser.java`](BatteryStatsParser.java), [`UidResolver.java`](UidResolver.java), [`WakelockEngine.java`](WakelockEngine.java), [`IdleAnalyzer.java`](IdleAnalyzer.java), [`ScreenOffOptimizer.java`](ScreenOffOptimizer.java), [`AppScorer.java`](AppScorer.java), [`AppPolicy.java`](AppPolicy.java), [`SmartWhitelist.java`](SmartWhitelist.java), [`AdaptiveAi.java`](AdaptiveAi.java), [`AutopilotEngine.java`](AutopilotEngine.java), [`BatteryBudget.java`](BatteryBudget.java), [`ContextEngine.java`](ContextEngine.java), [`PowerMode.java`](PowerMode.java), [`PowerRule.java`](PowerRule.java), [`AutoModeRule.java`](AutoModeRule.java), [`ExperimentEngine.java`](ExperimentEngine.java) | Text & `--checkin` `dumpsys batterystats` parsing, multi-user/shared/isolated UID classification, wakelock/alarm ranking, CPU sleep vs Doze analysis, 5-stage screen-off state machine, multi-signal app scoring, 7-policy app model, closed-loop restriction/rollback AI, 4-level autopilot, battery budget, context classification, 13 modes, single-variable experiment queue. |
| **Codecs & ChatGPT bridge** | [`DataCodec.java`](DataCodec.java), [`BackupCodec.java`](BackupCodec.java), [`ChatGptBridge.java`](ChatGptBridge.java), [`Schema.java`](Schema.java) | CSV / JSON / legacy v0.1 sample codecs, Backup JSON envelope (version `4`, legacy `exportV3` naming), strict schema-validated offline AI prompt builder and JSON recommendation parser (16 KB cap). |
| **Tests** | [`SuiteRunner.java`](SuiteRunner.java), [`Check.java`](Check.java), [`ExtraCheck.java`](ExtraCheck.java), 15 `*Test.java` files (incl. [`Phase1Test.java`](Phase1Test.java), [`Phase2Test.java`](Phase2Test.java)), [`test_android/Phase1AndroidTest.java`](test_android/Phase1AndroidTest.java), [`test_android/Phase2AndroidTest.java`](test_android/Phase2AndroidTest.java) | Pure-Java bilingual (`en` and `ar`) test suites runnable via `bash test.sh` (`ECJ` or `javac` fallback) plus Android-helper JVM tests & synthetic micro-benchmarks runnable via `bash test_android.sh`. See [`TESTS.txt`](TESTS.txt). |

### 2.2 Storage Inventory

- **SQLite (`pulsek.db`, `DB_VERSION = 8`, [`Store.java`](Store.java)):**
  - `samples` (indexed on `ts`, pruned to `MAX_ROWS = 2000`)
  - `charges` (unique index `idx_charges_span(start_ts, end_ts)`, idempotent inserts, pruned to `MAX_CHARGES = 200`)
  - `ai_actions` (PK `pkg`)
  - `settings_ownership` (PK `setting_key`)
  - `chatgpt_history` (autoincrement — **unbounded, never pruned**)
  - `autopilot_actions` (autoincrement — **unused, no DAO callers**)
- **SharedPreferences (12 distinct `MODE_PRIVATE` files):** `local`, `saving`, `tips_state`, `experiments`, `whitelist`, `app_policies`, `charge_live`, `alerts_state`, `diag_log`, `sleep_snap`, `diagnostics`, `coach_undo`.

### 2.3 Privileged Execution Routes

| Route | Mechanism | Available Capabilities |
| --- | --- | --- |
| **Rootless (default)** | Standard Android permissions / user grants | Battery/usage sampling (`PACKAGE_USAGE_STATS`), `WRITE_SETTINGS` (timeout, brightness, haptics, sounds, OEM keys), optional `WRITE_SECURE_SETTINGS` (ADB one-time), `WRITE_SYNC_SETTINGS`, local VPN (`LinkPause`), SAF `.txt` report import. |
| **`DUMP` fallback** | Local `ProcessBuilder` when `android.permission.DUMP` granted | `dumpsys` commands allowlisted in [`ShizukuBridge.java`](ShizukuBridge.java#L48) (`allowDumpFallback = true`). Cannot run `pm` or `am`. |
| **Shizuku** | `IShizukuService.newProcess` (allowlisted `String[]`, 8 MB cap, 15 s timeout) | All allowlisted `dumpsys` commands plus `pm list packages -U` and `am get/set-standby-bucket`. |

### 2.4 Android Manifest Components & Permissions

- **Components:** `UltraApp`, `Main` (portrait-locked, `exported="true"`), `Main$Sampler` (`BIND_JOB_SERVICE`), `PulseTile` (`BIND_QUICK_SETTINGS_TILE`), `rikka.shizuku.ShizukuProvider` (`INTERACT_ACROSS_USERS_FULL`), `BootReceiver` (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`), `LinkPause` (`BIND_VPN_SERVICE`, `foregroundServiceType="systemExempted"`), `PulseWidget` (`APPWIDGET_UPDATE`, 30 min period).
- **Backup:** `android:allowBackup="false"`, `android:supportsRtl="true"`.
- **Notable permissions:** `WRITE_SETTINGS`, `WRITE_SECURE_SETTINGS`, `DUMP`, `moe.shizuku.manager.permission.API_V23`, `READ_SYNC_SETTINGS`, `WRITE_SYNC_SETTINGS`, `RECEIVE_BOOT_COMPLETED`, `PACKAGE_USAGE_STATS`, `INTERNET` (unused in app code — see [`KNOWN_ISSUES.md`](KNOWN_ISSUES.md)), `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SYSTEM_EXEMPTED`, `POST_NOTIFICATIONS`.

---

## 3. Implemented Features

- **5-tab bilingual UI** (Home, Pilot, Apps, Stats, More) with summary/detail toggle, dark navy palette, custom `BoltView` gauge, adaptive launcher icon, and EN/AR header switcher.
- **Interval-based battery telemetry** with `UsageEvents` screen-on/off fraction integration, charging burst detection (`> 15 mAh`), reboot/clock-jump/fuel-gauge reset rejection, and confidence labels.
- **13 power modes** (`0..12`: Performance, Smart AI, Work, Night/Sleep, Extreme, Gaming, Pocket, Commute, Dynamic, Predictive, Ultra Battery 120Hz, AI Autopilot, Adaptive Idle) with mode lock and hysteresis cooldown.
- **On-device forecasting** comparing previous-rate baseline, weighted kNN (`Model.java`), and 10-feature online L2 linear SGD (`LocalMl.java`), plus anomaly detection, 4-slot daily breakdown, and drift detection.
- **BatteryStats & UID analysis** supporting text dumps and `--checkin` CSV, conservative shared/system/isolated/multi-user UID grouping (`UidResolver.java`), wakelock/alarm ranking (`WakelockEngine.java`), CPU sleep vs Doze distinction (`IdleAnalyzer.java`), and cross-report diffing.
- **Reversible settings & safety guards** tracking original values (`SettingsOwnership.java`, `Managed.java`, `Extras.java`, `TipsEngine.java`), protecting core OS/telephony/emergency/self/Shizuku packages (`AppPolicy.CORE_INTEGRITY`), and guarding against overwriting externally modified standby buckets.
- **Optional idle-only scanning** (`Saver.scanIfDue`), overnight `SleepSnapshot`, charging session & median capacity tracking (`ChargeTracker` / `ChargeRecorder`).
- **Single-variable experiments** (`ExperimentEngine` / `ExperimentStore`) with an 8-item tweak queue, baseline checks, and 14-day cooldown for reverted/cancelled tweaks.
- **Closed-loop Adaptive AI** (`AdaptiveAi`) proposing `rare`/`restricted` buckets from multi-signal evidence and evaluating rollbacks.
- **Matched-period savings estimate** (`SavingsCalculator`) matching screen state, network, 6-hour time bucket, and thermal state within ±14 days.
- **Offline ChatGPT collaboration bridge** (`ChatGptBridge` + `Schema`) generating bilingual prompt reports and strictly validating pasted/imported JSON recommendations (schema v1/v2, 16 KB cap, duplicate/unknown key rejection, command keyword rejection, expiry check, pre-apply undo snapshot in `coach_undo`).
- **Exports & portability:** CSV/JSON samples (`DataCodec`), Backup v4 JSON export (`BackupCodec`), Privacy-friendly and Full Developer ZIP export (`DiagnosticZipExporter`), home-screen widget, Quick Settings tile, and optional 30-min per-app local VPN pause (`LinkPause`).

---

## 4. Incomplete, Stubbed, Dead, or Unwired Features

| Item | Location | Status |
| --- | --- | --- |
| **Full Backup v4 import** | [`Main.java`](Main.java#L578-L614), [`BackupCodec.java`](BackupCodec.java) | Export writes `samples`, `charges`, `aiActions`, `appPolicies`, `wlAdded`/`wlRemoved`, `experiments`, `ownership`, and raw `"snapshot"` prefs. Import **only restores** `samples`, `charges`, `appPolicies`, and `wlAdded`/`wlRemoved`; everything else is skipped as documentation-only. |
| **`autopilot_actions` SQLite table** | [`Store.java`](Store.java#L68-L80) | Created on install/upgrade, but has zero insert/query/delete methods or callers. |
| **Auto-mode preferences without UI** | [`Saver.java`](Saver.java#L249-L253) | Reads `auto_pocket`, `auto_commute`, `auto_night`, `night_start_hour`, `night_end_hour`, but no UI controls exist to edit them. |
| **Extra SOT / standby minutes saved** | [`SavingsCalculator.java`](SavingsCalculator.java#L98-L116) | `extraSotMin` and `extraStandbyMin` are always `-1`; `extraTotalMin` is always `0`; `extraMinutes(...)` helper is unused dead code. |
| **Shizuku permission result listener** | [`Main.java`](Main.java#L1788) | Requests permission (`912`), but never registers `addRequestPermissionResultListener` or binder lifecycle listeners — UI does not auto-refresh on grant/deny. |
| **Autopilot Level 2 vs Level 3 distinction** | [`AutopilotEngine.java`](AutopilotEngine.java#L74) | Both `LEVEL_ASSISTED` and `LEVEL_AUTONOMOUS` evaluate `canAutoApply` identically inside `AutopilotEngine.decide()`; only `Saver.scanIfDue` checks level 3 separately. |
| **7-policy `AppPolicy` persistence sync** | [`AppController.java`](AppController.java#L69-L75) | Only syncs legacy `whitelist/added` when switching to `PROTECTED`, `AUTO_MANAGED`, or `RESTRICTED` — switching from `PROTECTED` to `MANUAL`, `MONITOR_ONLY`, `EXCLUDED_EXPERIMENTS`, or `TEMP_RESTRICT` leaves the app in `whitelist/added`. `TEMP_RESTRICT` and `RESTRICTED` are not actively differentiated. |
| **ChatGPT pre-apply preview coverage** | [`ChatGptBridge.java`](ChatGptBridge.java#L156-L172) | `previewAr()` omits `autoModeEnabled`, `budgetChargeHour`, `expAutoAdvance`, `timeoutTier1Ms`, `timeoutTier2Ms`, and `expiresAtMs`. |
| **Diagnostic ZIP sub-files** | [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java#L101-L103) | `experiments.json` exports only `{"count": N}`; `ai_predictions.json` exports only `autopilotLevel` and `emergencyStop` (no ML MAE/weights/winner or predictions). |
| **Dead methods & constants** | [`Store.java`](Store.java#L398-L405), [`ExperimentStore.java`](ExperimentStore.java#L61-L63), [`SettingsOwnership.java`](SettingsOwnership.java#L59-L102), [`ShizukuBridge.java`](ShizukuBridge.java#L17-L18), [`Main.java`](Main.java#L31-L32) | `deleteAiAction`, `clearAiActions`, `ExperimentStore.clearAll`, `SettingsOwnership.transitionPreview`, `ShizukuBridge.lastOkTs`/`lastFailTs`, `Main.MIN_INTERVAL_MS`/`MAX_INTERVAL_MS` have no production callers. |
| **Android instrumentation tests & CI** | Repository root / `.github/` | No `androidTest`, Robolectric, Espresso, or `.github/workflows/` CI checks exist. |

---

## 5. Build, Test, and Environment Status

- **JDK in current workspace:** OpenJDK `21.0.13.0.3` (`docs/BUILD.md` recommends JDK 17; `build.sh` compiles with `-source 8 -target 8`).
- **Android SDK in current workspace:** `/opt/android-sdk` has `build-tools` `33.0.2`, `34.0.0`, `35.0.0` and `platforms` `android-34`, `android-35`, `android-36`.
- **ECJ compiler:** Not preinstalled on `PATH` — required by [`test.sh`](test.sh) (`build.sh` falls back to `javac`).
- **Recorded JVM test run ([`TESTS.txt`](TESTS.txt)):** Passed all 15 suites in both `en` and `ar` (V20: 40 checks, V22: 53 checks, V30: 48 checks, Check: 34 checks, plus remaining suites). **Not re-run during this docs-only pass** because ECJ is not installed in the VM.
- **Physical-device validation:** **Pending** — see the 10-scenario release gate in [`docs/TESTING.md`](docs/TESTING.md).
- **Licensing:** Original application code has **no license selected yet** (`LICENSE` absent at repo root); bundled Shizuku JARs include [`libs/LICENSE`](libs/LICENSE) (MIT, Copyright 2021 RikkaW).

---

## 6. Key Technical Limitations

1. **Fuel-gauge rounding & observational attribution:** Whole-device percentage drops include Plus Ultra's own drain; 1% quantization dominates short intervals; matched-period comparisons are observational, not causal proof.
2. **Android 12–17 `dumpsys` variability:** Text regexes in [`BatteryStatsParser.java`](BatteryStatsParser.java) rely on English headers and Android 12–14/One UI phrasing; `--checkin` parsing omits alarms, CPU/FG time, jobs, sensors, radio, signal, and `epoch`.
3. **Background scheduling limits:** `JobScheduler` (30-min periodic) and inexact `AlarmManager` (`LinkPause`) are subject to Doze and OEM battery killers (especially Samsung One UI).
4. **No cloud or real-time LLM API:** `ChatGptBridge` is intentionally copy/paste or file-import only (zero paid API keys, zero network inference).
5. **Single-author/regional defaults:** Weekend detection (`Model.java:141-144`: Fri–Sat), work routine labels (`ContextEngine.java:7,42`: `"Work / clinic"`, `"Off day (Friday)"`), and `PowerMode.WORK` (`"Sat–Thu"`) reflect MENA/author defaults rather than user locale or editable preferences.
6. **Legacy `PulseK` identity preserved intentionally:** Package ID `eg.kareem.pulse.save`, `pulsek.db`, `PulseK.apk`, and `"app": "PulseK"` in JSON exports remain for upgrade/backup compatibility (`70` references across 15 Java files).
