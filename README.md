![Plus Ultra Android battery manager](docs/banner.svg)

# Plus Ultra

**Plus Ultra helps you investigate Android battery drain and decide what to change.** It separates screen-on, screen-off and mixed use, learns from readings on your phone, and lets you review changes before restricting individual apps.

**3.2 · Build 16 · Preview**  |  Android 12+  |  Java  |  English & Arabic (RTL)

[Getting started](docs/USER_GUIDE.md) · [Build instructions](docs/BUILD.md) · [How it works](docs/ARCHITECTURE.md) · [Privacy](PRIVACY.md) · [Testing](docs/TESTING.md) · [Changes](CHANGELOG.md)

> This is a source preview. The APK was built and signature-verified, and the local JVM suites passed in both languages. Installation, background behavior and battery savings still need physical-device validation. No percentage improvement is guaranteed.

## What you can do

| Screen | Start here |
| --- | --- |
| **Home** | Check charge, temperature and connection. Start or stop saving, pick a power profile, or open the full controls. |
| **Pilot** | Enable scheduled learning, set a target charge for a particular hour, choose how much the app can do, or pause automation. |
| **Apps** | Review usage and wakeups, choose an app policy, inspect system statistics and manage temporary connectivity controls. |
| **Stats** | Compare drain by screen state and network. Open charts, inspect CPU sleep and review estimates from similar periods. |
| **More** | Change language, inspect permissions, export diagnostics or back up and restore local data. |

The home screen uses a dark navy palette and a custom electric gauge. The header language control switches between English and Arabic. Existing Pulse K installations keep the original package identity, **eg.kareem.pulse.save**.

## First run

1. Build from [the source](docs/BUILD.md) or use a trusted APK signed by the same publisher as your installed version. Back up before upgrading.
2. Start in **Pilot → Local learning** and collect ordinary unplugged usage. You can explore the interface without Shizuku.
3. Review **Stats** before applying changes. Missing readings mean the device did not provide evidence for that metric.
4. Try one reversible change at a time. If display smoothness matters, start with **Ultra Battery 120Hz**. Android and the device firmware determine the actual refresh rate.
5. Check message delivery, alarms, calls and navigation. Stop and restore changes if they interfere with normal use.

## What makes a reading useful?

Suppose a phone spends four hours with its screen off and loses three percentage points. The rate for that window is **0.75 percentage points per hour**. Comparing it to a full day of mixed activity would hide the effect of screen use. Plus Ultra keeps the rolling sample window separate from the system battery report.

A shared system UID can cover several packages. The app presents it as a group. An unknown energy value stays unknown. A process disappearing from the next report does not prove that its consumption fell to zero.

## Capabilities and limits

- **13 profiles** and four autonomy levels, with separate controls for study, recommendations and temporary adjustments.
- **On-device forecasting** compares recent observations, nearest neighbors and a trained local model. No paid inference service or API key is required.
- **Optional system diagnostics** through Shizuku or Android shell-granted access. Basic sampling does not require root.
- **User control** over screen timeout, manual brightness and selected system settings. Restore earlier persistent changes separately.
- **Data portability** through local backup, CSV, JSON and diagnostic ZIP export. Review full exports privately. A shared report may contain identifiable app activity.
- **Android integrations** include a home-screen widget, Quick Settings tile and an optional per-app local VPN pause.

## Explore the project

Java files live at the repository root. This project uses shell scripts and Android SDK tools directly. There is no Gradle wrapper.

| Area | Entry points |
| --- | --- |
| Interface, language and artwork | [Main](Main.java), [Lang](Lang.java), [BoltView](BoltView.java), [resources](res) |
| Sampling and storage | [Tracker](Tracker.java), [IntervalEngine](IntervalEngine.java), [Store](Store.java) |
| Battery analysis | [BatteryStatsParser](BatteryStatsParser.java), [UidResolver](UidResolver.java), [IdleAnalyzer](IdleAnalyzer.java) |
| Decisions | [Saver](Saver.java), [AutopilotEngine](AutopilotEngine.java), [AppPolicy](AppPolicy.java) |
| Forecasts and comparisons | [LocalMl](LocalMl.java), [Model](Model.java), [SavingsCalculator](SavingsCalculator.java) |
| Portability | [BackupCodec](BackupCodec.java), [DiagnosticZipExporter](DiagnosticZipExporter.java), [Schema](Schema.java) |

## Development and reuse

Read [CONTRIBUTING.md](CONTRIBUTING.md) before proposing changes. See [SECURITY.md](SECURITY.md) for private reporting guidance. No license has been selected for the original application code. The bundled Shizuku components have their own [MIT notice](libs/LICENSE). This is an independent project.
