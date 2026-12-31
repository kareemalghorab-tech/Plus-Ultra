# Plus Ultra 3.4 — Context Correctness, Radio Separation & Empirical Calibration (`3.4-beta`, build `18`)

> **Branch:** `feat/3.4-context` (PR #8, stacked on PR #7 `feat/phase3e-feedback` @ `aca9d8c`)  
> **Package:** `eg.kareem.pulse.save` · `versionName 3.4-beta` · `versionCode 18` · **SQLite v9** unchanged  
> **No new permissions, no new polling, no paid APIs, no private diagnostics, no signing keys, no binaries in git.**

## Summary of Changes

### 3.4A — Context Correctness, Sleep Validation & Reachable Guards
1. **Overall vs screen-off deep sleep & subset/nonfinite validation ([`IdleAnalyzer.java`](../IdleAnalyzer.java))**
   - Added `MIN_SCREEN_OFF_EVIDENCE_MS = 15 * 60_000L`, `screenOffAdequate`, `idleWarning`, and `overallNote`.
   - Emits `idleWarning = true` **only** when screen-off exposure is valid, consistent, `>= 15 min`, and `screenOffSleepPct < 70.0`.
   - Rejects **nonfinite** (`NaN`, `±Infinity`) inputs and **inconsistent subsets**: `screenOffMs > realtimeMs`, `screenOffAwakeMs > uptimeMs`, `screenOffAwakeMs > screenOffMs`, and `(uptimeMs - screenOffAwakeMs) > (realtimeMs - screenOffMs)` (fixes repro `realtime=3600000 uptime=1200000 screenOff=7200000 screenOffAwake=6000000`).
   - Synthetic test verified: **60% overall vs 88% screen-off** → `idleWarning = false`, `verdict = "strong"`.
2. **UID 1000 / shared wakelock attribution safety ([`BatteryStatsParser.java`](../BatteryStatsParser.java), [`WakelockEngine.java`](../WakelockEngine.java), [`SleepSnapshot.java`](../SleepSnapshot.java), [`DiagLog.java`](../DiagLog.java), [`Main.java`](../Main.java), [`DiagnosticZipExporter.java`](../DiagnosticZipExporter.java))**
   - Eliminated all `uidToPkg.getOrDefault()` single-package blame sites; all UI, log, export, and ranking paths use `BatteryStatsParser.resolveWakelockOwner()` / `UidResolver.resolve()`.
   - Shared/system owners are tagged `[shared/system]` and redacted to `"system"` / `"shared_group"` in Privacy ZIP exports.
3. **Overlapping wakelock double-counting protection ([`BatteryStatsParser.java`](../BatteryStatsParser.java), [`WakelockEngine.java`](../WakelockEngine.java), [`DiagnosticZipExporter.java`](../DiagnosticZipExporter.java), [`DiagLog.java`](../DiagLog.java), [`Main.java`](../Main.java))**
   - Preserves raw monotonic counters for `diff()` while bounding display/export/rate durations to the measurement window (`<= 60 min/hr`) and disclosing non-additive concurrent locks.
4. **Reachable silent navigation protection ([`ScreenOffOptimizer.java`](../ScreenOffOptimizer.java), [`Saver.java`](../Saver.java), [`Main.java`](../Main.java))**
   - Separate `activeCall`, `activeMedia`, and `activeNav` guards run across all automatic power-saving/idle modes (excluding tier-0 `PERFORMANCE`/`GAMING`).
   - Added a persisted, expiry-checked **manual temporary navigation guard** (`nav_guard_until_ms`, Off / 30 min / 1 hr / 2 hr / 4 hr, clamped max 8 hr, backward-clock safe) reachable in the Autopilot tab. Zero retrospective snapshot inference and zero extra permissions/polling.
5. **Window separation & freshness labels ([`BatteryStatsParser.java`](../BatteryStatsParser.java), [`ChatGptBridge.java`](../ChatGptBridge.java), [`DiagnosticZipExporter.java`](../DiagnosticZipExporter.java), [`Main.java`](../Main.java))**
   - Separates `batterystats --charged` from `last_24h_samples` with coverage minutes and `current` / `historical` / `unavailable` freshness (imported `.txt` reports are always `Historical (imported)` and display-only).

### 3.4B — Observed-Only Radio Separation & Idle Baseline Protection
- **Wi-Fi vs mobile / 4G / 5G ([`BatteryInfo.java`](../BatteryInfo.java), [`DrainAnomalyEngine.java`](../DrainAnomalyEngine.java), [`IntervalEngine.java`](../IntervalEngine.java), [`StudyEngine.java`](../StudyEngine.java), [`Main.java`](../Main.java))**
  - Added opportunistic `TelephonyManager.getDataNetworkType()` read (caught `RuntimeException`, zero new permissions) mapped via `DrainAnomalyEngine.mapDataNetworkGen()`.
  - `IntervalEngine.classifyRadioLabel()` reports `cell_4g` / `cell_5g` **only** when explicitly observed; generic `cell`, `mixed`, or `unknown` otherwise. Copy in `StudyEngine` and `Main` `netCard` no longer assumes 5G when unobserved.
- **No screen-on contamination of idle baselines ([`DrainAnomalyEngine.java`](../DrainAnomalyEngine.java))**
  - Tightened `classifyRegime()` pure idle threshold from `screenOnFrac <= 0.20` to `screenOnFrac <= 0.05`. Intervals with `0.05 < screenOnFrac < 0.80` are `REGIME_MIXED` and cannot be compared against `screen_off` / `overnight` baselines.

### 3.4C — Strictly Prior Matched Forecast Calibration, Dashboard & Privacy-Safe Export
- **Strictly prior matched calibration ([`ForecastEngine.java`](../ForecastEngine.java), [`Main.java`](../Main.java))**
  - Added `ContextErrorRecord`, `CalibratedUncertainty`, `calibrateFromStrictlyPrior()` (strict filter `outcomeTs < targetIssuedTs`, zero future leakage, cold-start `"insufficient"` below 5 matched prior errors, regime isolation so `screen_on` never calibrates `screen_off`).
  - Extended `ErrorEntry` / `ErrorLog` serialization with optional context fields (`regime`, `network`, `issuedTs`) while preserving full backward compatibility with legacy 5-field v1 entries.
  - Added `OutcomeCounts` and `summarizeOutcomes()` aggregating `applied` / `kept` / `rolledBack` / `unknown` / `identityMismatch` / `undo` counts.
- **Dashboard & privacy-safe `ai_predictions.json` ([`Main.java`](../Main.java), [`DiagnosticZipExporter.java`](../DiagnosticZipExporter.java))**
  - `mlCard` displays strictly prior matched calibration (stratum, prior count, MAE, bias, empirical p80 band or cold-start notice) and 24h sample coverage.
  - `fbCard` displays aggregated closed-loop action outcomes with explicit no-unsupported-savings notice.
  - `DiagnosticZipExporter.buildAiPredictionsJson()` emits sample coverage, calibration, live error stats, `manualNavGuardActive`, aggregated outcomes, and `"savingsClaim": "none_without_device_validation"` with zero package names/UIDs.

## Verification Results

- **JVM suites (`bash test.sh`):** **26/26** passed in both `en` and `ar`, including [`Phase34ATest.java`](../Phase34ATest.java) (**90 checks** EN, **90 checks** AR).
- **APK build & signature (`ANDROID_HOME=/opt/android-sdk bash build.sh`):** `PulseK.apk` (`353K`), verified with **APK Signature Scheme v3** (`1 signer`).
- **Android-helper suites (`ANDROID_HOME=/opt/android-sdk bash test_android.sh`):**
  - `Phase1AndroidTest`: 100 checks OK
  - `Phase2AndroidTest`: 48 checks OK
  - `Phase3DAndroidTest`: 22 checks OK
  - `Phase3EAndroidTest`: 6 checks OK
  - [`Phase34AAndroidTest.java`](../test_android/Phase34AAndroidTest.java): 27 checks OK
- **Manifest & DB checks:** `AndroidManifest.xml` changed **only** `versionCode: 17 → 18` and `versionName: "3.3-beta" → "3.4-beta"`; **zero new permissions**; `Store.DB_VERSION == 9` preserved.

## Remaining Limitations

- **Opportunistic cellular generation:** Without `READ_PHONE_STATE` (intentionally not added), `TelephonyManager.getDataNetworkType()` may throw `SecurityException` or return unknown on some builds; the app honestly reports `"unknown"` / generic `"cell"` in those cases.
- **Silent turn-by-turn navigation:** Requires the manual temporary navigation guard (with automatic expiry) when navigation emits no audio playback.
- **Empirical p80 uncertainty & non-additive wakelocks:** p80 bands are empirical estimates from strictly prior matched errors (not guaranteed bounds); `dumpsys batterystats` summary tables omit lock start/end timestamps, so overlapping lock durations are disclosed as non-additive and bounded to the window.
- **Physical-device validation pending:** Samsung SM-S741B (Android 17 / API 37) validation has not been executed in this remote environment; no real-world battery savings are claimed.
