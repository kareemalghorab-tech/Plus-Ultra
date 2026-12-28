# Development Plan — Plus Ultra

This plan sequences improvements from the **3.2 Build 16 preview** (`main` @ `249962d`) toward a reliable, device-validated, maintainable codebase. All production work should happen on feature branches merged into `develop`, then promoted to `main` after review and device verification.

> See [`KNOWN_ISSUES.md`](KNOWN_ISSUES.md) for exact bug IDs and line citations referenced below.

---

## Phase 1 — Correctness, Crash Safety & Security Quick Fixes (Target: 3.2.1 / 3.3-alpha)

**Goal:** Eliminate crash risks, data-loss bugs, validation mismatches, and misleading outputs with minimal structural churn.

| Task | Key Files | Issue Refs | Acceptance Criteria |
| --- | --- | --- | --- |
| **Fix `LinkPause` API 31+ FGS crash path** | [`LinkPause.java`](LinkPause.java), [`Main.java`](Main.java) | `BUG-01` | Validate eligibility, VPN occupancy, and `prepare()` cleanly without throwing after `startForegroundService()` without calling `startForeground()`. Pass explicit `ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED` on API 34+. |
| **Fix `ChargeRecorder` data-loss order** | [`ChargeRecorder.java`](ChargeRecorder.java) | `BUG-02` | Clear `charge_live` only *after* `Store.insertCharge()` returns success; log failures instead of swallowing. |
| **Fix `ChatGptBridge` / `Schema` contract bugs** | [`ChatGptBridge.java`](ChatGptBridge.java), [`Schema.java`](Schema.java) | `BUG-03`, `BUG-04`, `BUG-05` | Align `expires_at_ms: 0` handling between `Schema.java` and `ChatGptBridge.java`; restrict unsafe-command keyword scan so prose inside `explanation` does not false-positive; display **all** parsed fields (`autoModeEnabled`, `budgetChargeHour`, `expAutoAdvance`, `timeoutTier1Ms`, `timeoutTier2Ms`, `expiresAtMs`) in `previewAr()`. |
| **Fix `DiagnosticZipExporter` redaction & JSON bugs** | [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java) | `BUG-06`, `BUG-07`, `BUG-08` | Reuse caller-supplied `bs` when fresh; redact or omit sensitive `settings.json` values in privacy mode; serialize unknown `-1` values in `sleep.json` and `battery_summary.json` as `null`; escape all control chars (`\t`, `< 0x20`) or switch to `org.json.JSONObject`; remove redundant `if (!privacyRedactApps)` guard. |
| **Fix `BatteryStatsParser` truncation & `--checkin` epoch** | [`BatteryStatsParser.java`](BatteryStatsParser.java), [`ShizukuBridge.java`](ShizukuBridge.java) | `BUG-09`, `BUG-10` | Align truncation threshold with `ShizukuBridge` 8 MB cap (or stream/truncate gracefully); prevent `diff()` from treating two empty `epoch` strings in `--checkin` dumps as the same charge cycle. |
| **Fix `IdleAnalyzer` whitelist count & `AppController.setPolicy` sync** | [`IdleAnalyzer.java`](IdleAnalyzer.java), [`AppController.java`](AppController.java) | `BUG-11`, `BUG-12` | Parse actual whitelisted package entries instead of counting header lines; clear `whitelist/added` whenever switching away from `PROTECTED` to any other policy. |
| **Fix stale version & minor UI/state bugs** | [`Main.java`](Main.java), [`PulseTile.java`](PulseTile.java), [`BackupCodec.java`](BackupCodec.java), [`PowerMode.java`](PowerMode.java) | `BUG-13`–`BUG-17` | Use `AppVersion.label(this)` in crash report (`Main.java:321`); clear `forecast_for_start`/`evaluated_forecast` on reset; cancel Job 27 in `PulseTile.onClick` when stopping; align `PowerMode.normalize()` / `of()` fallback mode and `BackupCodec` default `appVersion` (`"3.2"`). |
| **Fix `Saver` / `Main` `diagZipFullMode` static state & `INTERNET` audit** | [`Main.java`](Main.java), [`AndroidManifest.xml`](AndroidManifest.xml) | `BUG-18`, `SEC-01` | Replace static `diagZipFullMode` / `reportPayload` with distinct SAF request codes or `onSaveInstanceState`; confirm and remove unused `INTERNET` permission if unneeded; mark diagnostic clipboard copies `ClipDescription.EXTRA_IS_SENSITIVE` on API 33+. |
| **Wrap `Store.importCharges` in a transaction & prune `chatgpt_history`** | [`Store.java`](Store.java) | `PERF-01`, `DEBT-04` | Single SQLite transaction + one prune pass on import; cap `chatgpt_history` (e.g., 200 rows) to prevent unbounded growth. |

**Milestone gate:** Bilingual JVM tests (`en` + `ar`) pass with regression tests added for every fixed bug.

---

## Phase 2 — Concurrency, Lifecycle & Analytics Accuracy (Target: 3.3)

**Goal:** Eliminate UI-thread stalls, race conditions, and statistical bias in evaluations and forecasts.

1. **Shared background execution & lifecycle safety** ([`Main.java`](Main.java), [`Saver.java`](Saver.java), [`DiagnosticZipExporter.java`](DiagnosticZipExporter.java))
   - Introduce a single shared `ExecutorService` + main-thread `Handler`.
   - Move `Main.sample()`, `Saver.run()`, SQLite loads, SAF import/export, and ZIP generation off the UI thread.
   - Stream `DiagnosticZipExporter` directly to the SAF `OutputStream` instead of buffering up to ~64 MB in memory.
   - Guard all background UI callbacks with `isFinishing() || isDestroyed()`.
   - Synchronize `evaluateAiRollbacks()` and manual restrict/restore paths against `Saver.class` (or move to a serialized worker queue).
   - Guard `Main.onCreate` recovery mode so background-thread exceptions do not lock the UI out unnecessarily, and add `WindowInsets` padding to `recovery()`.
2. **Shizuku robustness** ([`ShizukuBridge.java`](ShizukuBridge.java), [`Main.java`](Main.java))
   - Register `Shizuku.addRequestPermissionResultListener` and binder received/dead listeners for immediate UI feedback.
   - Drain stderr in `execViaShizuku` and propagate real error messages (e.g., `"Oversize dump"`) from `execLocal`.
   - Plan migration from legacy `IShizukuService.newProcess` toward `Shizuku.UserService` (API v13+ guidance).
3. **Complete or prune partial features**
   - Either wire `BackupCodec` import for `aiActions`, `experiments`, `ownership`, and metadata prefs, or explicitly separate metadata backup from sample import and align Backup v3/v4 naming across UI and code.
   - Expose UI settings for `auto_pocket`, `auto_commute`, `auto_night`, `night_start_hour`, `night_end_hour` (fixing hardcoded `"00:30–07:00"` text).
   - Wire `autopilot_actions` audit logging in `Store.java` or drop the unused table in schema v8.
   - Export full experiment records and ML model stats (`MAE`, `winner`, weights) in `DiagnosticZipExporter` (`experiments.json`, `ai_predictions.json`).
   - Differentiate `AutopilotEngine.LEVEL_ASSISTED` vs `LEVEL_AUTONOMOUS` explicitly in policy logic (or document the exact boundary).
4. **Statistical & ML accuracy upgrades**
   - Align `LocalMl.train()` and `LocalMl.evaluateAll()` feature sets so both use pre-interval features (no train/eval leakage from interval-end `screenOn`/`netType`/`thermal`).
   - Replace `ConfidenceEngine.countApprox(minutes)` with real interval counts per category.
   - Make `StudyEngine.analyzeAb()` and `AdaptiveAi.evaluateWithPerApp()` window- and screen-state-aware (reusing `SavingsCalculator` matching principles), and exclude `screenOn == -1` from `StudyEngine.analyzeOvernight()`.
   - Replace `WakelockEngine.LEGIT_HINTS` naive `"alarm"`/`"clock"` substring match with package/prefix-aware heuristics and avoid defaulting missing `hrs` to `1.0`.
   - Implement or remove `SavingsCalculator.extraMinutes()` (`extraSotMin`/`extraStandbyMin`/`extraTotalMin`).
   - Add configurable weekend days (`Model.isWeekendDay`) and neutral default context labels (`ContextEngine`, `PowerMode.WORK`).
   - Wire `AdaptiveAi.plan()` to `AppPolicy` (not `null` `userPolicies`).
   - Expand `BatteryStatsParser.parseCheckin()` to extract `uidAlarms`, `fgMs`, `cpuMs`, `jobs`, `sensors`, `mobileRadioMs`, and cycle epoch if present.

---

## Phase 3 — Internationalization, RTL, Accessibility & Branding (Target: 3.4)

1. **Fix EN/AR parity & RTL defects**
   - Translate hardcoded English strings (`Extras.java:6`, `PowerMode.Profile.label`, `PulseWidget.java:50`, `Main.java:893`, `Main.java:1018`).
   - Fix directional arrows (`Saver.java:51`, `Main.java:1629,2776`), header/recovery layout directions (`Main.java:359,378`), and `addTelemetryCell` `TEXT_DIRECTION_LTR` mixed-text ordering.
   - Consider migrating UI copy to `res/values/strings.xml` + `res/values-ar/strings.xml` (keeping pure-Java engines decoupled via a lightweight string bundle or interface).
2. **Accessibility pass**
   - Add `contentDescription` and `performClick()` to `Charts.*` custom views.
   - Ensure minimum `48dp` touch targets on all chips, rows, and the header language toggle.
   - Expose button/switch/tab roles and checked states via `AccessibilityNodeInfo` / `View.AccessibilityDelegate`.
   - Verify bottom tab bar and cards at `1.3x`–`2.0x` system font scales on Android 12–15.
3. **Android 13–15 API modernization**
   - Replace deprecated `onBackPressed()` with `OnBackInvokedCallback` (API 33+).
   - Replace deprecated `startActivityForResult()` where feasible and `WifiManager.getConnectionInfo()` with `ConnectivityManager.NetworkCallback` / `NetworkCapabilities`.
   - Revisit `android:screenOrientation="portrait"` for foldable/tablet layouts.
   - Add `<monochrome>` layer to adaptive launcher icon (`res/mipmap-anydpi-v26/ic_launcher.xml`).
4. **Branding cleanup** (preserving upgrade/data compatibility!)
   - Unify user-facing `PulseK` strings to `Plus Ultra` (ZIP names/paths, clipboard labels, logs, About text).
   - **Keep immutable identifiers** (`eg.kareem.pulse.save`, `pulsek.db`, backup `"app": "PulseK"` parser compatibility).

---

## Phase 4 — Modularization, Build System, CI & Testing (Target: 4.0)

1. **Standard directory layout & `Main.java` decomposition**
   - Move Java sources to `src/main/java/eg/kareem/pulse/` and tests to `src/test/java/eg/kareem/pulse/` (or `src/` + `tests/`).
   - Split `Main.java` (2,878 lines) into focused controllers/screens: `DashboardView`, `PilotView`, `AppsView`, `StatsView`, `SettingsDataView`, `CrashRecovery`, `UiFactory`, `SamplerService`.
   - Consolidate duplicate helpers (`Main.allowed()` vs `TipsEngine.hasUsageStats()`, `SettingsOwnership.valuesMatch()` vs `TipsEngine.valuesMatch()`, legacy `Chart.java` vs `Charts.java`).
2. **CI/CD automation (`.github/workflows/ci.yml`)**
   - Automated PR checks running pure-Java tests in `en` and `ar` (without requiring a manually downloaded `$ECJ` path, by supporting `javac` fallback in `test.sh` as `build.sh` already does!).
   - Automated debug APK build + `apksigner verify` + Android Lint.
3. **Testing expansion**
   - Add unit tests for currently uncovered/partially covered behaviors: `ChatGptBridge` / `Schema` edge cases (prose keywords, `expires_at_ms: 0`, preview completeness), `BatteryStatsParser --checkin` epoch diff, `DataCodec` malformed/escaped input, `BackupCodec` round-trip of all fields, `LocalMl` leakage-free evaluation, `WakelockEngine` false-positive tags, `IdleAnalyzer` whitelist parsing, and `AppPolicy` state transitions.
   - Add Android instrumentation / Robolectric tests for `Store` migrations (v1 → v7), `ChargeRecorder` failure handling, `LinkPause` FGS validation, and EN/AR screenshot/layout sanity.
4. **Build system decision**
   - Evaluate migrating from `build.sh` to a minimal Gradle (AGP) project to gain incremental builds, R8 shrinking, Android Lint, standard IDE support, and JUnit/Robolectric integration — **while preserving** zero-bloat dependencies and reproducible builds.

---

## Phase 5 — Physical-Device Validation & Licensing

1. Execute the full 10-scenario release gate in [`docs/TESTING.md`](docs/TESTING.md) on at least one physical Android 12–15 device (ideally including Samsung One UI, given OEM keys like `aod_mode` and `samsung_cpu_light`).
2. Run a controlled before/after battery benchmark (separate screen-on vs screen-off, fixed network/brightness/thermal logging, sample sizes reported alongside rate deltas).
3. Decide and add an explicit license (`LICENSE`) for original application code (preserving `libs/LICENSE` MIT notice for Shizuku).

---

## ChatGPT Collaboration Integration Ideas

- Add a versioned JSON Schema file (`docs/schemas/chatgpt_recommendation_v2.schema.md` — note `.gitignore` currently ignores `*.json`) generated/synced with `Schema.java`.
- Expand `ChatGptBridge.buildPromptReport()` to include exact allowed value ranges, `timeout_tier1_ms` / `timeout_tier2_ms` bounds, and valid `app_recommendations` values (`"rare"` / `"restricted"` / `1` / `2`).
- Add a pure-Java CLI tool (or test fixture generator) that validates sample AI JSON payloads against `ChatGptBridge.parseAndValidate()`.
