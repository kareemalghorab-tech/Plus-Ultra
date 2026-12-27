# Architecture and measurement model

## Data path

```mermaid
flowchart LR
  A[Battery and usage events] --> B[Interval validation]
  B --> C[(Local history)]
  C --> D[Forecast and budget]
  E[Optional BatteryStats] --> F[UID and idle analysis]
  F --> G[Policy checks]
  D --> G
  G --> H[Temporary changes and restore]
  C --> I[Dashboard and local export]
  F --> I
```

## Collection and storage

Main.Sampler runs through JobScheduler. BootReceiver handles boot and package replacement. Tracker decides when to wait, record or reset the baseline. IntervalEngine checks timestamps, elapsed time, charge state, counter behavior and level changes. The live sampler uses a nominal 30-minute schedule and a narrower acceptance window than the general interval parser.

Store manages SQLite rows and migrations. Shared preferences hold options and temporary state. DataCodec reads legacy data and extended telemetry fields including screen fraction, voltage, charge counter and network signal. BackupCodec handles the wider backup envelope. The PulseK identifier remains in serialization for compatibility.

## Three different quantities

| Quantity | Definition | Common pitfall |
| --- | --- | --- |
| Drain rate | Battery percentage-point drop divided by unplugged hours | Short intervals amplify fuel-gauge rounding. |
| Energy estimate | Device estimate attributed to a component or UID, in mAh | Adding both views double-counts consumption. |
| Screen-off sleep | 100 × (screen-off realtime − screen-off uptime) / screen-off realtime | This CPU sleep estimate is distinct from Android Doze state. |

Samples with at least 80% screen-on time are classified as on. At most 20% is off. Intermediate use is mixed. Reports weight interval rates by duration. A network category describes the sampled conditions and cannot establish that Wi-Fi or cellular caused the difference.

BatteryStatsParser handles human-readable reports and selected check-in records. The parser distinguishes the estimated power section from per-packet timing. It retains unknown values and resolves system, shared, isolated and other-profile identities conservatively. The rolling dashboard and the system charge window have different boundaries. Compare like windows only.

## Learning and action boundaries

Model evaluates nearest neighbors. LocalMl evaluates a small local predictor against the previous rate and neighbor estimates. Time-of-day features use a daily sine/cosine cycle. Historical evaluation uses prior rows and hides interval-end screen and network state. The live sampler scores an earlier stored forecast against the matching interval. Prediction errors describe the observed history, with no guarantee of future accuracy.

SavingsCalculator compares durations across similar screen, network, time-of-day and thermal groups within a 14-day window on either side of a known change. It excludes mixed and crossing intervals and requires comparable evidence. Results are observational. Whole-device readings already include Plus Ultra's own drain.

Saver coordinates the selected mode, available permissions, current conditions and user settings. SettingsOwnership, Managed and Extras track changes. AppController verifies the current standby bucket and checks package identity. A changed bucket can block restoration to avoid overwriting another choice. Temporary restoration can fail if privileges disappear. No background scheduler can promise immediate execution.

## Diagnostics

DiagnosticZipExporter generates the summary and raw battery report from the same fresh scan when available. system_window.json records system-window fields separately. The privacy export removes raw dumps and replaces app labels and wake-lock names. The full archive is intended for private troubleshooting. See [privacy details](../PRIVACY.md).
