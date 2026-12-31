# Plus Ultra 3.4A — Context Correctness & Attribution Safety

> **Branch:** `feat/3.4-context` (stacked on PR #7 `feat/phase3e-feedback` @ `aca9d8c`)  
> **No new permissions, no new polling, no paid services, no signing keys, no binaries in git.**

## Summary of Changes

1. **Overall vs Screen-Off Deep Sleep ([`IdleAnalyzer.java`](../IdleAnalyzer.java))**
   - Added `MIN_SCREEN_OFF_EVIDENCE_MS = 15 * 60_000L`, `screenOffAdequate`, `idleWarning`, and `overallNote`.
   - `idleWarning` is `true` **only** when `screenOffAdequate && screenOffSleepPct < 70.0`.
   - Verified synthetic test: **60% overall vs 88% screen-off** → `screenOffAdequate = true`, `idleWarning = false`, `verdict = "strong"` (no warning).
   - Short (`< 15 min`) or missing screen-off windows never emit idle warnings from overall deep sleep alone.

2. **UID 1000 / Shared Wakelock Attribution Safety ([`BatteryStatsParser.java`](../BatteryStatsParser.java), [`WakelockEngine.java`](../WakelockEngine.java), [`SleepSnapshot.java`](../SleepSnapshot.java), [`DiagLog.java`](../DiagLog.java), [`Main.java`](../Main.java), [`DiagnosticZipExporter.java`](../DiagnosticZipExporter.java))**
   - Eliminated every `uidToPkg.getOrDefault()` single-package blame site across the codebase.
   - All display, log, export, and ranking paths use `BatteryStatsParser.resolveWakelockOwner()` / `UidResolver.resolve()`.
   - Shared/system owners are explicitly marked `ownerShared` / `ownerSystem` in `WakelockEngine`, `[shared/system]` in `DiagLog` / `Main` / `ChatGptBridge`, and safely redacted to `"system"` / `"shared_group"` in Privacy ZIP exports.

3. **Overlapping Wakelock Double-Counting Protection ([`BatteryStatsParser.java`](../BatteryStatsParser.java), [`WakelockEngine.java`](../WakelockEngine.java), [`DiagnosticZipExporter.java`](../DiagnosticZipExporter.java), [`DiagLog.java`](../DiagLog.java), [`Main.java`](../Main.java))**
   - Preserves raw monotonic counters for `BatteryStatsParser.diff()` correctness.
   - Adds `AppDrain.effectiveWakelockMs(windowMs)`, `rawWakelockSumMs`, `wakelockEntryCount`, `wakelockOverlapPossible`, and `WakelockEngine.RankedEntry.{rawTotalMs, overlapPossible, cappedToWindow}` plus report-level `partialRawSumMs`, `partialCappedSumMs`, `partialOverlapPossible`, and `nonAdditiveNote`.
   - Display, log, export, and `/hr` rate calculations bound durations to the measurement window (`minPerHr <= 60.0`) and disclose non-additive concurrent locks.

4. **Active Call / Media Playback / Navigation Guards ([`ScreenOffOptimizer.java`](../ScreenOffOptimizer.java), [`Saver.java`](../Saver.java))**
   - Added explicit 9-arg `ScreenOffOptimizer.step()` and 7-arg `stepWithBaseline()` overloads separating `activeCall`, `activeMedia`, and `activeNav`, plus `isIdleGuardActive()` / `activeGuardReason()`.
   - Expanded `Saver.run()` guard evaluation to all automatic saving/idle modes (excluding only `PERFORMANCE` and `GAMING`, which stay tier 0).
   - Added `Saver.setNavigationActive(boolean)` / `isNavigationActive()` hook without adding permissions or background polling.

5. **Window Separation & Freshness Labels ([`BatteryStatsParser.java`](../BatteryStatsParser.java), [`ChatGptBridge.java`](../ChatGptBridge.java), [`DiagnosticZipExporter.java`](../DiagnosticZipExporter.java), [`Main.java`](../Main.java))**
   - Explicitly separates `batterystats --charged` (`system_window.json`, `sleep.json`, `wakelocks.json`, `alarms.json`, Analytics `bsCard`) from `last_24h_samples` (`battery_summary.json`, Analytics `ivCard`, `ChatGptBridge`).
   - Adds coverage minutes (`coverageMin`, `screenOnMin`, `screenOffMin`, `mixedMin`) and freshness codes (`current` / `historical` / `unavailable`). Imported `.txt` files are always labeled `Historical (imported)` and display-only.

## Verification Results

- **JVM test suites (`bash test.sh`):** **26/26** suites passed in both `en` and `ar`, including [`Phase34ATest.java`](../Phase34ATest.java) (**56 checks** EN, **56 checks** AR).
- **APK build (`ANDROID_HOME=/opt/android-sdk bash build.sh`):** `PulseK.apk` (`349K`), verified with **APK Signature Scheme v3** (1 signer).
- **Android-helper suites (`ANDROID_HOME=/opt/android-sdk bash test_android.sh`):**
  - `Phase1AndroidTest`: 100 checks OK
  - `Phase2AndroidTest`: 48 checks OK
  - `Phase3DAndroidTest`: 22 checks OK
  - `Phase3EAndroidTest`: 6 checks OK
  - [`Phase34AAndroidTest`](../test_android/Phase34AAndroidTest.java): 17 checks OK

## Remaining Limitations

- **Automatic navigation detection without new permissions:** `Saver.isNavigationActive()` is an explicit hook; without adding new permissions (e.g., notification listener or extra continuous `UsageStats` polling), third-party turn-by-turn navigation that produces no audio playback is not automatically inferred in `Saver.run()`. `AppControlEngine` continues to protect known navigation packages from background restrictions.
- **Exact wakelock overlap interval reconstruction:** `dumpsys batterystats` summary tables provide per-lock totals and counts without start/end timestamps, so true union duration cannot be computed from summary text alone. Durations are therefore explicitly disclosed as non-additive and bounded to the measurement window (`<= 60 min/hr`).
- **Physical-device validation pending:** Samsung SM-S741B (Android 17 / API 37) validation has not yet been executed in this remote environment; no real-world battery savings are claimed.
