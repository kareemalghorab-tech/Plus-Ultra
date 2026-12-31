# Known Issues & Technical Limitations — Plus Ultra

> **Audited revision:** `main` @ `249962d` (Plus Ultra `3.2`, `versionCode 16`, `minSdkVersion 31`, `targetSdkVersion 35`).  
> **Merged into `develop`:** PR #1 (`c082b16`), PR #2 (`b5136f4`), PR #3 (`f529911`), PR #4 (`98df881`), PR #5 (`ec8be08`), and PR #6 (`dff7385`, Phase 3D–3D.1).  
> **Active PR branch (`feat/phase3e-feedback` → `develop`):** Phase 3E (`3.3-beta`, `versionCode 17`) adds closed-loop comparable per-UID feedback ([`FeedbackEngine.java`](FeedbackEngine.java)), idempotent SQLite v9 `autopilot_actions` history, safe rollback/manual-override/UID-mismatch handling, and a compact EN/AR AI Performance Dashboard with undo & learning reset (preserving raw data). `MIN_AUTO_ATTRIBUTION` stays `0.60`.  
> **Stacked PR branch (`feat/3.4-context` → `feat/phase3e-feedback`, PR #8):** Plus Ultra `3.4-beta` (`versionCode 18`) completes 3.4A/3.4B/3.4C: rejects inconsistent/nonfinite `IdleAnalyzer` subsets, adds manual expiry-checked nav guard, fixes UID 1000/shared wakelock blame & overlap bounds, separates observed-only radio gen & idle baselines (`<= 5%` screen-on), adds strictly-prior matched forecast uncertainty calibration, dashboard coverage/outcomes, and privacy-safe `ai_predictions.json` (see [`docs/PHASE_34A.md`](docs/PHASE_34A.md)).  
> **Stacked 3.5 branch (`feat/3.5-drain-evidence` → `feat/3.4-context`, PR #9):** Plus Ultra `3.5-beta` (`versionCode 19`) includes 3.5A + 3.5E + **3.5B** (bounded temporary L2 12h/24h & L3 4h/6h Shizuku standby leases, `recentApps` guard, restart/expiry/stop/protection auto-restore on owned unchanged records; see [`docs/PHASE_35.md`](docs/PHASE_35.md)).  
> Issue IDs are stable references for [`DEVELOPMENT_PLAN.md`](DEVELOPMENT_PLAN.md) and PRs into `develop`.

---

## Severity Legend

- **Critical / High:** Crash risk, silent data loss, broken security/privacy guarantee, or materially misleading output.
- **Medium:** Incorrect edge-case behavior, UI/state bug, thread leak, or incomplete feature contract.
- **Low:** Minor bug, inconsistency, dead code, localization/RTL/accessibility gap, or tech debt.

---

## 1. Confirmed Bugs & Edge-Case Defects

| ID | Severity | Area | Location | Summary & Recommended Fix |
| --- | --- | --- | --- | --- |
| `BUG-01` | **High** | Foreground Service / API 31+ | [`LinkPause.java`](LinkPause.java#L28-L53), [`Main.java`](Main.java#L709) | If `eligible()`, `occupied()`, or `prepare()` fails inside `LinkPause.onStartCommand()`, it throws, catches, shows a toast, and calls `stopSelf()` **without calling `startForeground()`**, which can trigger `ForegroundServiceDidNotStartInTimeException` after `startForegroundService()`. Also calls `startForeground(31, note)` without explicit `ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED` on API 34+, and returns silently if already running (`tunnel != null`). Validate before starting FGS and pass explicit FGS type on API 34+. |
| `BUG-02` | **High** | Data loss | [`ChargeRecorder.java`](ChargeRecorder.java#L76-L85) | Clears `"charge_live"` SharedPreferences *before* verifying `Store.get(c).insertCharge(session)` succeeds; if SQLite insert fails (swallowed in empty catch), the session is permanently lost. Clear prefs only after insert succeeds. |
| `BUG-03` | **Medium** | Schema mismatch | [`Schema.java`](Schema.java#L21), [`ChatGptBridge.java`](ChatGptBridge.java#L106) | `ChatGptBridge` explicitly checks `expiresAtMs > 0` to treat `0` as "no expiry", but `Schema.java` enforces `[0-9]{13}`, rejecting `0` outright. Align both contracts. |
| `BUG-04` | **Medium** | Validation false positive | [`ChatGptBridge.java`](ChatGptBridge.java#L57-L63) | Scans raw JSON lowercase text for substrings (`"su "`, `"rm -"`, `"setprop"`, `"cmd"`, `"shell"`, `"exec"`, `"script"`, `"pm uninstall"`), which can falsely reject harmless prose inside `explanation` (e.g., `"avoid su commands"`). Check key names / non-prose fields cleanly while preserving safety. |
| `BUG-05` | **Medium** | Safety UX gap | [`ChatGptBridge.java`](ChatGptBridge.java#L156-L172) | `previewAr()` omits `autoModeEnabled`, `budgetChargeHour`, `expAutoAdvance`, `timeoutTier1Ms`, `timeoutTier2Ms`, and `expiresAtMs` from the pre-apply confirmation summary. Users cannot inspect all fields before applying. |
| `BUG-06` | **High** | Privacy / Export | [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java#L19-L20), [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java#L110-L119) | (1) Unconditionally re-runs `dumpsys batterystats --charged`, overwriting caller-passed `bs` even in privacy mode. (2) `settings.json` exports unredacted keys and `orig`/`last` values even when `privacyRedactApps == true`. (3) Privacy mode also retains `device.json` model/build and `network.json` current state. |
| `BUG-07` | **Medium** | Export serialization | [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java#L49), [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java#L91), [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java#L150-L153) | `sleep.json` prints `deepSleepPct` as `-1.0` instead of `null` when unknown; `battery_summary.json` prints `-1.00` for unknown rates; `esc()` does not escape `\t` or control chars `< 0x20`, risking malformed JSON. Use `org.json.JSONObject`. |
| `BUG-08` | **Low** | Dead guard / minor | [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java#L87-L89), [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java#L129) | Redundant `if (!privacyRedactApps)` inside an outer `&& !privacyRedactApps` block; `system_window.json` lacks trailing newline. |
| `BUG-09` | **Medium** | Truncation mismatch | [`BatteryStatsParser.java`](BatteryStatsParser.java#L171), [`ShizukuBridge.java`](ShizukuBridge.java#L74), [`ShizukuBridge.java`](ShizukuBridge.java#L87) | `ShizukuBridge` caps output at **8 MB** and throws `IOException("Oversize dump")` (losing the entire output), while `BatteryStatsParser` flags `truncated = true` at **1.95 MB** (`1950000`). Also `ShizukuBridge.java:104` has redundant `Math.min(...)` after the throw check. |
| `BUG-10` | **Medium** | Parser / diff bug | [`BatteryStatsParser.java`](BatteryStatsParser.java#L389-L426), [`BatteryStatsParser.java`](BatteryStatsParser.java#L481) | `parseCheckin()` never populates `r.epoch` (remains `""`), so `diff()` evaluates `"".equals("") == true` and may fail to detect charge-cycle resets across two `--checkin` reports. It also skips alarms, CPU/foreground time, jobs, sensors, radio, signal strength, and screen-off discharge %. |
| `BUG-11` | **Medium** | Parser bug | [`IdleAnalyzer.java`](IdleAnalyzer.java#L59-L61) | `whitelistCount++` counts *header lines* containing `"Whitelist user apps:"` or `"Whitelist (except idle)"` (so max is 2), not the actual number of whitelisted apps. |
| `BUG-12` | **Medium** | Policy sync bug | [`AppController.java`](AppController.java#L69-L75) | `setPolicy()` only removes a package from legacy `whitelist/added` when switching to `AUTO_MANAGED` or `RESTRICTED` — switching from `PROTECTED` to `MANUAL`, `MONITOR_ONLY`, `EXCLUDED_EXPERIMENTS`, or `TEMP_RESTRICT` leaves it protected in `whitelist/added`. |
| `BUG-13` | **Low** | Hardcoded version | [`Main.java`](Main.java#L321) | Crash report hardcodes `"Plus Ultra 3.2"` instead of calling `AppVersion.label(this)`. |
| `BUG-14` | **Low** | Stale forecast state | [`Main.java`](Main.java#L149-L151), [`Main.java`](Main.java#L420-L423) | Resetting invalid sample / toggling learning clears `last`, `predict`, `minutes`, etc., but forgets to clear `forecast_for_start` and `evaluated_forecast`. |
| `BUG-15` | **Low** | Tile stop behavior | [`PulseTile.java`](PulseTile.java#L30-L32) | Stopping `Saver` from the Quick Settings tile does not cancel Job `27` (unlike `Main.changeSaver` at `Main.java:941-943`). |
| `BUG-16` | **Low** | Mode fallback mismatch | [`PowerMode.java`](PowerMode.java#L118), [`PowerMode.java`](PowerMode.java#L137) | `normalize()` maps invalid mode IDs to `AI_AUTOPILOT` (`11`), whereas `of()` defaults to `SMART_AI` (`1`). |
| `BUG-17` | **Low** | Backup version drift | [`BackupCodec.java`](BackupCodec.java#L6), [`BackupCodec.java`](BackupCodec.java#L54-L55), [`Main.java`](Main.java#L574), [`Main.java`](Main.java#L2843) | Code comment and method name say `v3`, toast says `Backup v3`, import button says `(v1/v2/v3 JSON)`, while serialized `backupVersion` is `4` and default `appVersion` fallback is `"3.0"`. |
| `BUG-18` | **High** | Static Activity state | [`Main.java`](Main.java#L29), [`Main.java`](Main.java#L512), [`Main.java`](Main.java#L638), [`Main.java`](Main.java#L701) | `diagZipFullMode`, `reportPayload`, and `pending` are stored as `static` fields instead of instance state / distinct request codes. Process death or recreation while the SAF picker is open resets `diagZipFullMode` to `false`, silently exporting a redacted Privacy ZIP instead of the requested Full ZIP. |
| `BUG-19` | **Medium** | Backup JSON fragility | [`BackupCodec.java`](BackupCodec.java#L248-L264), [`BackupCodec.java`](BackupCodec.java#L370-L390), [`DataCodec.java`](DataCodec.java#L143), [`Main.java`](Main.java#L569) | `BackupCodec.extractScalar()` uses raw `indexOf("\"key\"")` (collision risk); `unquote()` does not unescape `\n`, `\"`, `\\` on top-level metadata; `q()` omits control chars `< 0x20`; `DataCodec.fromJson()` uses naive `indexOf('{')`/`indexOf('}')`/`split(",")`; `Main.java:569` injects `"snapshot"` via `lastIndexOf('}')` string slicing. |
| `BUG-20` | **Medium** | Parser ordering | [`BatteryStatsParser.java`](BatteryStatsParser.java#L183), [`BatteryStatsParser.java`](BatteryStatsParser.java#L270-L272), [`BatteryStatsParser.java`](BatteryStatsParser.java#L376-L379) | `drainLimit = totalEstMah * 1.01` is only applied to UID lines appearing *after* `Computed drain:`. `Wifi scan:` and `Bluetooth scan:` are only accumulated inside `curUidSection != null` (global totals only, no per-UID breakdown). |
| `BUG-21` | **Medium** | Shizuku subprocess I/O | [`ShizukuBridge.java`](ShizukuBridge.java#L66-L96) | `execViaShizuku()` never drains `stderr` (potential pipe deadlock), does not synchronize/join its 15 s killer thread with `finally`, and `execLocal()` discards `IOException("Oversize dump")` message, returning generic `"exit -1"`. |
| `BUG-22` | **Medium** | Crash recovery trap | [`Main.java`](Main.java#L312-L361) | Any uncaught exception (including on a background thread) writes `"diagnostics"/"failure"` and locks the UI into `recovery()` on next launch. `recovery()` lacks `WindowInsets` padding (can clip under bars/cutouts on API 35). |
| `BUG-23` | **Low** | Start vs end saver state | [`Main.java`](Main.java#L136), [`Main.java`](Main.java#L152-L153) | `sample()` records `snap.saver` (end-of-interval saver state) alongside start-of-interval `hour`/`weekend`/`tempC`, and writes `elapsed_ms` twice in succession. |

---

## 2. Concurrency, Performance & Memory Issues

| ID | Severity | Location | Summary |
| --- | --- | --- | --- |
| `PERF-01` | **Medium** | [`Store.java`](Store.java#L307-L352) | `importCharges()` inserts rows outside a transaction and runs the `DELETE ... NOT IN (... LIMIT 200)` prune SQL on every single row (`O(N²)` I/O). |
| `PERF-02` | **High** | [`Main.java`](Main.java#L415), [`Main.java`](Main.java#L530-L678), [`Main.java`](Main.java#L912-L931) | UI thread synchronously executes `Main.sample()`, `Saver.run()`, SQLite `loadAll()` (often twice per render), `LocalMl.evaluateAll()`, and SAF CSV/JSON/Backup/BatteryStats import/export (up to 8 MB). Risk of ANRs. |
| `PERF-03` | **High** | [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java#L21), [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java#L121-L134) | Full Developer ZIP runs 8 `dumpsys`/`pm` commands sequentially and buffers the entire archive in memory (`ByteArrayOutputStream`), risking `OutOfMemoryError` on large dumps. |
| `PERF-04` | **Medium** | [`Main.java`](Main.java#L175-L188), [`Main.java`](Main.java#L513-L2313) | 10 raw `new Thread(...)` spawns with no `ExecutorService` or cancellation; several capture `Activity` (`this`) and call UI updates (`msg()`, `draw()`, `summary.setText()`) without checking `isDestroyed()`/`isFinishing()`. |
| `PERF-05` | **Medium** | [`Saver.java`](Saver.java#L156), [`Main.java`](Main.java#L1981), [`Main.java`](Main.java#L2307) | Background `"PulseReview"` thread (`evaluateAiRollbacks()`) and manual restrict/restore threads mutate `AppController` / `Store` state without holding the `Saver.class` lock used by `Saver.run()` and `Managed.change()`. |
| `PERF-06` | **Low** | [`LocalMl.java`](LocalMl.java#L121-L137) | `evaluateAll()` retrains from scratch at each of the last 35 walk-forward steps (`O(T² × epochs)`). Fine at 2,000 rows cap, slow on UI thread. |
| `PERF-07` | **Low** | [`Notifier.java`](Notifier.java#L71-L73), [`LinkPause.java`](LinkPause.java#L35) | Recreates `NotificationChannel` on every notification / service start (extra IPC). |

---

## 3. Analytics, ML & Statistical Limitations

| ID | Area | Location | Limitation |
| --- | --- | --- | --- |
| `ML-01` | Train / eval mismatch | [`LocalMl.java`](LocalMl.java#L99-L131), [`Model.java`](Model.java#L232-L234) | `train()` uses actual interval `screenOn`, `netType`, and `thermal`, while `evaluateAll()` tests on `Model.beforeInterval(target)` (which masks those fields to `-1`). |
| `ML-02` | Unmatched A/B evaluation | [`StudyEngine.java`](StudyEngine.java#L106-L115), [`ExperimentEngine.java`](ExperimentEngine.java#L124-L144), [`AdaptiveAi.java`](AdaptiveAi.java#L192-L224) | `StudyEngine.analyzeAb()` averages all samples before vs after without matching screen/network/thermal; `ExperimentEngine` ignores `screenOnFrac`, `mixedFlag`, `durationMin`, and `thermal`; `AdaptiveAi` device-level fallback uses unweighted means across ≥3 post-action samples and per-app comparison compares two different `dumpsys` windows. |
| `ML-03` | Unknown screen overnight | [`StudyEngine.java`](StudyEngine.java#L148-L155) | `analyzeOvernight()` includes intervals with `screenOn == -1` (unknown) when `hour` is `0..6`. |
| `ML-04` | Approximated sample counts | [`ConfidenceEngine.java`](ConfidenceEngine.java#L106-L108) | `countApprox(minutes)` estimates sample counts via `minutes / 35` instead of actual interval counts. |
| `ML-05` | Coarse probability table | [`BatteryBudget.java`](BatteryBudget.java#L53-L58) | `reachProbabilityPct` is a fixed 5-step lookup (`92/78/52/28/12`), not calibrated from sample variance. |
| `ML-06` | Wakelock heuristic | [`WakelockEngine.java`](WakelockEngine.java#L47-L61), [`WakelockEngine.java`](WakelockEngine.java#L78) | `LEGIT_HINTS` matches substrings `"alarm"` and `"clock"` (tagging third-party ad/analytics alarm wakelocks as `"Likely legitimate"`); defaults missing duration `hrs = 1.0`; does not use `UidResolver` labels for alarms. |
| `ML-07` | Policy disconnect | [`AdaptiveAi.java`](AdaptiveAi.java#L117) | Calls `SmartWhitelist.isProtected(pkg, null, userAddedWl, userRemovedWl)` — passing `null` for `userPolicies`, so newer `AppPolicy` settings other than legacy `whitelist` aren't read inside `AdaptiveAi.plan()`. |
| `ML-08` | Unnormalized kNN distance & mislabel | [`Model.java`](Model.java#L82-L100), [`Model.java`](Model.java#L230-L249) | Missing features are skipped instead of normalized; comment at line 230 says `"Leave-one-out MAE"` though the loop runs expanding-window walk-forward (`j < i`). |
| `ML-09` | Unverified tip claims | [`TipsEngine.java`](TipsEngine.java#L122) | Quotes `"saves 1%–2%/hr"` from Reddit without device-specific caveat. |
| `ML-10` | Regional/author defaults | [`Model.java`](Model.java#L141-L144), [`ContextEngine.java`](ContextEngine.java#L7), [`ContextEngine.java`](ContextEngine.java#L42), [`PowerMode.java`](PowerMode.java#L75) | Hardcodes Fri–Sat weekend, `"Work / clinic"`, `"Off day (Friday)"`, and `"Sat–Thu"` regardless of user locale or settings. |

---

## 4. Security, Permissions & Platform Compatibility

| ID | Severity | Location | Summary |
| --- | --- | --- | --- |
| `SEC-01` | **Medium** | [`AndroidManifest.xml`](AndroidManifest.xml#L14) | Declares `android.permission.INTERNET` even though the app documents itself as offline/no-cloud and contains no HTTP client code. Audit and remove if unused. |
| `SEC-02` | **Low** | [`Main.java`](Main.java#L1263), [`Main.java`](Main.java#L1304), [`Main.java`](Main.java#L1518), [`Main.java`](Main.java#L1818), [`Main.java`](Main.java#L2828) | Diagnostic logs and commands copied to clipboard omit `ClipDescription.EXTRA_IS_SENSITIVE` (Android 13+ preview masking). |
| `SEC-03` | **Low** | [`Main.java`](Main.java#L564-L568) | Full backup `"snapshot"` exports raw key/value dumps of `local`, `saving`, and `tips_state` prefs (plus `DiagLog` and `lastGptSummary`), which may contain package names and timestamps. |
| `COMP-01` | **Medium** | [`ShizukuBridge.java`](ShizukuBridge.java#L69) | Uses legacy/private `IShizukuService.newProcess(...)` instead of Shizuku API v13+ `UserService` pattern. |
| `COMP-02` | **Low** | [`Main.java`](Main.java#L489), [`Main.java`](Main.java#L825-L828), [`BatteryInfo.java`](BatteryInfo.java#L166), [`PulseTile.java`](PulseTile.java#L20-L28), [`AndroidManifest.xml`](AndroidManifest.xml#L33) | Deprecated APIs: `onBackPressed()` (predictive back on API 34/35), `startActivityForResult()`, `WifiManager.getConnectionInfo()` (RSSI often `-127` without location permission), `startActivityAndCollapse(Intent)` (<34). Also locks `Main` to portrait orientation. |
| `COMP-03` | **Low** | [`LinkPause.java`](LinkPause.java#L49), [`Main.java`](Main.java#L717) | Inexact `AlarmManager.set()` can drift under Doze; denying `POST_NOTIFICATIONS` blocks starting `LinkPause` altogether. |
| `COMP-04` | **Low** | [`BatteryInfo.java`](BatteryInfo.java#L100), [`PulseTile.java`](PulseTile.java#L59), [`Notifier.java`](Notifier.java#L71), [`AppVersion.java`](AppVersion.java#L28) | Redundant `SDK_INT >= 26/28/29` checks despite `minSdkVersion="31"`. |

---

## 5. Localization, RTL & Accessibility Gaps

- **No Android string resources:** Zero `res/values/strings.xml` or `res/values-ar/strings.xml`; all text is inline Java strings; `res/layout/widget_pulse.xml` hardcodes `"Plus Ultra"` and `"Smart AI"`.
- **English text leaking into Arabic mode:** `Extras.java:6` (`"Always On Display"`), `PowerMode.java:70-119` (`Profile.label` English-only for all 13 modes), `PulseWidget.java:50`, `Main.java:893` (`"%.2f%%/h · %d min"`), `Main.java:1018` (hardcoded `"120Hz"` label), `Main.java:1437` (missing space before `"manual app review="`), `Main.java:1834` (hardcoded `"Night (00:30–07:00)"` vs `Saver` default `00:00`), `Main.java:2239` (`r/S24Ultra` header).
- **RTL defects:** `Saver.java:51` and `Main.java:2776` use left arrow `←` in English LTR; `Main.java:1629` arrow direction mismatch; `Main.java:378` forces header `LAYOUT_DIRECTION_LTR`; `Main.java:359` uses `Gravity.LEFT` instead of `Gravity.START`; `Main.java:258` `TEXT_DIRECTION_LTR` may reorder mixed Arabic telemetry strings; `Chart.java:19` draws left-aligned canvas label.
- **Accessibility:** Only **3 views** set `contentDescription` (`BoltView.java:8`, `Chart.java:13`, `Main.java:387`). `Charts.*` lack descriptions and `DrainBarChart.onTouchEvent` omits `performClick()`. Many interactive chips/rows (`Main.java:385,1033-1035,1228-1231,1805-1821`) are below the `48dp` minimum touch target and lack `AccessibilityNodeInfo` button/switch roles. Bottom tab labels (`12sp`, `1dp` horizontal padding) risk clipping at large font scales.

---

## 6. Technical Debt & Maintainability

| ID | Area | Location | Summary |
| --- | --- | --- | --- |
| `DEBT-01` | Monolithic UI class | [`Main.java`](Main.java) | 2,878 lines (~202 KB) mixing Activity lifecycle, `JobService`, sampling, crash recovery, design helpers, 5 tabs, SAF I/O, Shizuku tests, and ChatGPT UI. |
| `DEBT-02` | Flat package layout & manual build | Root `*.java`, [`build.sh`](build.sh), [`test.sh`](test.sh) | All 73 Java files sit at repo root despite `package eg.kareem.pulse;`. `build.sh` maintains an explicit 56-entry `SOURCES` array; `test.sh` requires manual `$ECJ` (unlike `build.sh` which falls back to `javac`). No Gradle, no R8, no Android Lint, no `.github/workflows/` CI. |
| `DEBT-03` | Silent exception swallowing | Repo-wide | 25+ empty single-line `catch (...) {}` blocks across `Store`, `Saver`, `Main`, `LinkPause`, `ShizukuBridge`, `ChargeRecorder`, `BatteryInfo`, etc. |
| `DEBT-04` | Unbounded table & dead schema | [`Store.java`](Store.java#L68-L109) | `chatgpt_history` is never pruned; `autopilot_actions` table is created but never used. |
| `DEBT-05` | Legacy branding & inconsistent counts | 15 Java files, [`Main.java`](Main.java#L201), [`Main.java`](Main.java#L1009), [`Main.java`](Main.java#L2870) | 70 `PulseK` / `pulse.save` references remain (some intentional for compatibility, some stale branding like `PulseK-Diagnostics/` ZIP paths and `Main.java:637,1726` EN/AR mismatch). Comments/About text say `"10 modes"` / `"11 Operating Modes"` / `"3 tabs"` while code has 13 modes and 5 tabs. Legacy `*Ar` method names (`previewAr`, `labelAr`, `confidenceLabelAr`, `levelLabelAr`) now return bilingual text. |
| `DEBT-06` | Duplicated helpers & fragmented prefs | Multiple files | 12 separate `SharedPreferences` files with overlapping state; `Main.allowed()` duplicates `TipsEngine.hasUsageStats()`; `SettingsOwnership.valuesMatch()` duplicates `TipsEngine.valuesMatch()`; legacy `Chart.java` coexists with `Charts.java`. |
| `DEBT-07` | Missing license | Repo root | No `LICENSE` file selected for original application code (only [`libs/LICENSE`](libs/LICENSE) MIT for Shizuku). |
| `DEBT-08` | Testing gaps | [`test.sh`](test.sh), [`docs/TESTING.md`](docs/TESTING.md) | Pure-Java JVM tests only — zero Android instrumentation / Robolectric / UI tests, and physical-device validation gate (10 scenarios) is still pending. |
| `DEBT-09` | `.gitignore` blocks JSON | [`.gitignore`](.gitignore#L21) | Global `*.json` ignore prevents committing test JSON fixtures or a formal `ChatGptBridge` JSON Schema file unless explicitly negated. |
| `DEBT-10` | Unused code | Various | `Store.deleteAiAction`/`clearAiActions`, `ExperimentStore.clearAll`, `SettingsOwnership.transitionPreview`/`externallyModified` (tests only), `ShizukuBridge.lastOkTs`/`lastFailTs`, `SavingsCalculator.extraMinutes`, `Main.MIN_INTERVAL_MS`/`MAX_INTERVAL_MS`. |
