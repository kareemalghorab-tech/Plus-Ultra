# Validation plan

## Automated checks

Run **bash test.sh** (uses `ECJ` if set, otherwise falls back to `javac -source 8 -target 8`). The runner invokes Check, ExtraCheck and each root file ending in Test.java (including `Phase1Test.java`) in English and Arabic. See [captured output](../TESTS.txt).

For Android-adjacent JVM regression tests compiled against `out/classes` and `android.jar`, run:

```bash
ANDROID_HOME="$HOME/Android/Sdk" bash test_android.sh
```

This executes `test_android/Phase1AndroidTest.java`, covering `LinkPause` start lifecycle guards, `ChargeRecorder` durable queue & restart/replug/idempotency behavior, `Main.RenderCoordinator` coalescing & optimization throttling, `Main.ReportCache` unique IDs / >2 MB streaming / expiry / cleanup, and `DiagnosticZipExporter` entry-level privacy redaction & deduplication.

These are local Java tests. They do not execute live Android activities, SQLite runtime drivers, or grant privileges.

## Physical-device release gate

| Scenario | Expected result |
| --- | --- |
| Clean install without extra access | English home loads, unavailable metrics and optional controls are understandable |
| Update a signed build 15/16 installation (DB v7 → v8) | Build opens with history, charges (deduped cleanly), and preferences intact |
| Switch language, rotate where supported and restart | Arabic RTL and English LTR remain readable at large font sizes |
| Offline or missing Shizuku | Sampling remains usable and unsupported operations report their state |
| Screen on, off, mixed and plugged transitions | Durations remain plausible and charging is excluded |
| Charging replug & interrupted persistence | Unsaved completed session stays queued; new session starts independently without duplicates |
| Charging, emergency stop or manual setting change | Restoration is attempted for owned values and other choices are preserved |
| Reboot, revoked access or killed process | No automatic escalation and no reuse of invalid deltas |
| Calls, navigation, alarms, music and notifications | Normal behavior is verified before keeping a restriction |
| ZIP privacy and full export | No raw dump, `developer.txt`, `measurements.json`, RSSI, firmware build, or unredacted settings keys/values in privacy mode. System totals refer to the correct report window |
| Report export cancel, abandon, >2 MB & stale | Cancelled/abandoned temp files cleaned up, >2 MB reports export intact, >4 MB rejected explicitly, stale files rejected |
| CSV, JSON and full backup import | Preview restored fields on a test installation before replacing real data |

## Android API 31–37 compatibility validation

Target compatibility checks must explicitly cover **Android 12–16 (API 31–36)** and **Android API 37** (when SDK/emulator/device builds are available):

- `LinkPause` `VpnService` foreground service launch (`FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED`) and clean stop/restore behavior.
- Edge-to-edge system bar and cutout insets, predictive back navigation, and large font scaling in EN/AR.
- `dumpsys batterystats --charged` and `--checkin` output format compatibility in `BatteryStatsParser` (watch for API 36/37 section renames).
- `JobScheduler` periodic sampling delivery and Doze/standby restrictions.
- SAF `ACTION_CREATE_DOCUMENT` / `ACTION_OPEN_DOCUMENT` streaming export/import and cache cleanup.
- `120Hz` adaptive refresh-rate preservation (no forced 60Hz reduction outside `Extreme` emergency mode).

## Battery benchmark

Compare repeated baseline and intervention periods under similar workloads. Record time coverage, network type, signal, brightness, thermal state, refresh behavior, app usage, charge interruptions and missed notifications. Keep only one intervention active. Report rate differences alongside sample sizes and limitations. A single overnight reading is insufficient for a causal claim.
