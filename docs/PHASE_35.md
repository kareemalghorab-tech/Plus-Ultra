# Plus Ultra 3.5A + 3.5E — Repeated Drain Evidence & Matched Impact Dashboard

> **Branch:** `feat/3.5-drain-evidence` (stacked on PR #8 `feat/3.4-context` @ `dc3ce2860ab6b1674011362755837a1da6584081`)  
> **Scope:** Observational only — **no new restrictions**, no new polling, no new permissions, no paid tools, no private data, no committed binaries or keys.  
> **Preserved:** `eg.kareem.pulse.save` (`3.4-beta`, code `18`), SQLite **v9**, 120Hz, 5G, sync, notifications, Shizuku/rootless, EN default / AR RTL, ownership & undo safety.

## Summary of Changes

### 3.5A — Repeated Anomalous Screen-Off/Background Drain & Verified Correlation ([`DrainAnomalyEngine.java`](../DrainAnomalyEngine.java))
- Added `CorrelatedEvidenceInput`, `RepeatedDrainFinding`, and `detectRepeatedScreenOffDrain(rows, nowWallMs, ctx)`.
- **Repeated pattern detection:** Evaluates up to the last `6` non-overlapping pure idle (`overnight_idle` / `screen_off_idle`, `screenOnFrac <= 0.05`) intervals strictly against **earlier** non-overlapping comparable personal history (zero future leakage). Flags `repeated_anomalous` (`>= 2`), `single_spike` (`1`), `normal`, or `insufficient`.
- **Context separation:** Distinguishes `overnight_idle` and `screen_off_idle` from `active_call`, `active_navigation`, `active_playback`, and `unknown` (active contexts return `excluded` with zero blame).
- **Post-update regression check:** Flags `postUpdateRegressionSuspected = true` **only** with an actual recorded version boundary (`tracked_version_code` → `app_version_changed_at` in `Main.onCreate()`, never fabricated on first install) AND sufficient comparable non-straddling history (`>= 4` pre, `>= 3` post, `>= 120 min` pre, `>= 90 min` post).
- **Verified per-UID correlation & safety exclusions:** Accepts only fresh, non-truncated, non-charging-boundary, epoch-verified `deltaVerified` reports. Distinguishes missing/unsupported/reset vs explicit zero (`isMetricUsable()`). Excludes shared, system, protected, core-system, and low-attribution (`< 0.60`) UIDs (`excludedUnsafeCount`). Never triggers enforcement.

### 3.5E — Matched Non-Overlapping Before/After Impact ([`SavingsCalculator.java`](../SavingsCalculator.java))
- Added `ActionImpactReport` and `evaluateMatchedImpact(rows, appliedAtMs, selfDrainMahMeasured)` while preserving existing `calculate()` intact (`V22Test`).
- **Confounding control & non-overlap:** Deduplicates rows, drops overlapping intervals within before and after windows separately, drops boundary-straddling intervals, and rejects missing/mixed screen/network/temperature entries. Matches strictly across `(screen, netType, timeOfDay, tempBand, usageBucket)` with `>= 2` intervals and `>= 60 min` per side per stratum.
- **Honest reporting:** Duration-weighted `deltaPctHr` with explicit unit `"pp/h"`, `coveragePct`, `confidence`, rejected counts (`dup`, `overlap`, `boundary`, `confounded`), explicit `"mixed"` outcome when strata disagree (never hidden in an average), measured `selfDrainMah` (or `-1` / `null` when unmeasured), and non-causal disclaimer.

### UI & Privacy-Safe Aggregate Diagnostics ([`Saver.java`](../Saver.java), [`EvidenceValidator.java`](../EvidenceValidator.java), [`Main.java`](../Main.java), [`DiagnosticZipExporter.java`](../DiagnosticZipExporter.java))
- **Shared real production provider (`Saver.buildDrainEvidenceInput`):** Reads atomic `EvidenceValidator.Tracker.getVerifiedCorrelationSnapshot()` (verified delta + real `deltaStartWallMs`/`deltaEndWallMs` + charging boundary + rejection code), live `AudioManager` conservatively (`liveContextUnknown` when unavailable — never relabels older history), manual/active nav guard, Plus Ultra-only version label (`self-update only`), and full protected set (`CORE_INTEGRITY` + user whitelist + non-auto-restrictable user policies + `AppController.collectRuntimeProtected`).
- **Temporal overlap gating (`DrainAnomalyEngine.java`):** Requires verified delta `[deltaStartWallMs, deltaEndWallMs]` to actually overlap an anomalous idle window (or latest idle window when non-anomalous); otherwise returns `correlationAvailable = false` with `"temporally_unrelated"` / `"missing_delta_window"`. Live call/nav/media or unknown audio blocks only overlapping live correlation windows.
- **Shared 3.5E bundle (`Saver.buildMatchedImpactBundle`):** Separately evaluates the latest persisted AI action (`"ai_action"`) and manual tips baseline (`"manual_tip"`), passes explicit `evalCutoffMs` (`rejectedFutureCount`), and excludes intervals straddling or confounded by any other intervention (`rejectedOtherInterventionCount`).
- **`Main.java` & `DiagnosticZipExporter.java`:** Both call the exact same `Saver` providers; `drain_evidence.json` emits separate `"aiActionImpact35E"` and `"manualTipsImpact35E"` blocks, `"versionBoundaryScope": "plus_ultra_self_only"`, `"observationalOnly": true`, `"causalClaim": false`, and zero package names/UIDs in privacy mode.

## Verification Results

- **JVM suites (`bash test.sh`):** **27/27** passed in both `en` and `ar`, including [`Phase35Test.java`](../Phase35Test.java) (**33 checks** EN, **33 checks** AR — includes provider-level `EvidenceValidator.Tracker` positive, missing, stale, active, unknown live context, temporally unrelated, historical-not-relabeled, cutoff, and other-intervention tests).
- **APK build & signature (`ANDROID_HOME=/opt/android-sdk bash build.sh`):** `PulseK.apk` (`365K`), verified with **APK Signature Scheme v3** (`1 signer`).
- **Android-helper suites (`ANDROID_HOME=/opt/android-sdk bash test_android.sh`):**
  - `Phase1AndroidTest`: 100 checks OK
  - `Phase2AndroidTest`: 48 checks OK
  - `Phase3DAndroidTest`: 22 checks OK
  - `Phase3EAndroidTest`: 6 checks OK
  - `Phase34AAndroidTest`: 27 checks OK
  - [`Phase35AndroidTest.java`](../test_android/Phase35AndroidTest.java): 11 checks OK

## Remaining Gaps (Stopping Before 3.5B/C/D)

- **No historical per-interval call/playback/silent-navigation flag in SQLite v9:** Active context exclusions protect live/overlapping correlation windows without falsely relabeling older completed intervals.
- **No external app-update tracking:** Post-update regression checks track Plus Ultra's own `versionCode` boundary only (`plus_ultra_self_only`), never inferring updates to other apps.
- **Physical-device validation pending:** SM-S741B (Android 17 / API 37) validation is not executed in this remote environment; no real-world battery savings are claimed.
- **Stopped for review** after 3.5B (before 3.5C/3.5D).

---

### 3.5B — Temporary Bounded Shizuku Standby Control (`3.5-beta`, code `19`)

- **Default observation & explicit opt-in ([`AppControlEngine.java`](../AppControlEngine.java), [`Main.java`](../Main.java)):** L0 observe / L1 recommend remain default. L2 (`rare`) requires explicit per-app L2 authorization + fresh verified single-app evidence; L3 (`restricted`) requires separate strong per-app opt-in + `>= 2` distinct verified background-drain windows (`Saver.recordVerifiedBgEpochs()` now requires `> MIN_ACTION_WINDOW_MS` and keys by epoch + start-minute + end-hour to prevent duplicate counting).
- **Durable bounded leases (`OwnershipRecord` `v2|`):** Added `leaseExpiresAtMs` (`DEFAULT_L2_LEASE_MS = 12h`, `MAX_L2_LEASE_MS = 24h`, `DEFAULT_L3_LEASE_MS = 4h`, `MAX_L3_LEASE_MS = 6h`), backward-compatible legacy 8-field decode (`leaseExpiresAtMs = 0`), synchronous persistence **before** `writeBucket()`, and fresh cache-bypassed readback verification.
- **Recent-app & protected-category guards:** Added `recentApps` (`30m` window via `UsageStatsManager` only when `PACKAGE_USAGE_STATS` is already granted — zero new permissions) alongside existing foreground, calls, messaging, media, navigation, banking/auth, health, alarm/calendar, accessibility, VPN, IME, launcher, device admin, user whitelist, and shared/system/unknown UID checks. Fails closed if uncertain or permission is gone.
- **Automatic restore & restart recovery ([`AppControlEngine.java`](../AppControlEngine.java), [`AppController.java`](../AppController.java), [`BootReceiver.java`](../BootReceiver.java), [`Saver.java`](../Saver.java), [`Main.java`](../Main.java)):** Added `MutationCoordinator.reconcileLeases(LeasePolicy)` and `AppController.reconcileActiveLeases()` / `disableAndRestoreOwned()`. Restores **only owned unchanged settings** on lease expiry, Emergency Stop / disable / L0 observe, protection/recent-app activation, or auth revocation — wired into `BootReceiver` (even when `Saver` is off), `Main.onResume()`, `Saver.run()` / `evaluateAiRollbacks()`, stop/L0 toggles, whitelist addition, and the EN/AR AI dashboard (`fbCard`). Defers safely (preserving ownership) if Shizuku permission is gone; refuses overwrite on `OWN_MANUAL_CONFLICT` or `OWN_IDENTITY_MISMATCH`.
- **UI & invariants:** Added **Preview L3 (4h)** strong opt-in dialog, bounded-lease status summary, and **Disable & restore owned** button in `fbCard` (EN/AR RTL). No force-stop, no changes to 120Hz, network, notifications, or sync; zero new permissions; SQLite **v9** preserved; `AndroidManifest.xml` & `AppVersion.java` bumped to `3.5-beta` (`versionCode 19`).

### 3.5B Verification Results

- **JVM suites (`bash test.sh`):** **28/28** passed in both `en` and `ar`, including [`Phase35BTest.java`](../Phase35BTest.java) (**37 checks** EN, **37 checks** AR).
- **APK build & signature (`ANDROID_HOME=/opt/android-sdk bash build.sh`):** `PulseK.apk` (`373K`), **APK Signature Scheme v3** (`1 signer`), SHA-256 `bc9e3e5b523c2b7fca2f325815d880f5236c8455b1466313f4d4cdc7880af13e`.
- **Android-helper suites (`ANDROID_HOME=/opt/android-sdk bash test_android.sh`):** **6/6** passed (`Phase1AndroidTest`: 100, `Phase2AndroidTest`: 48, `Phase3DAndroidTest`: 22, `Phase3EAndroidTest`: 6, `Phase34AAndroidTest`: 27, `Phase35AndroidTest`: 17).
- **Stopped for review** before starting 3.5C or 3.5D.
