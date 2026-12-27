# Privacy and permissions

Plus Ultra performs its core sampling and forecasting locally. No cloud inference account is required. Users can choose to export or share reports. Any recipient or external AI service then controls its copy. Review files before sharing them.

## Data on the phone

Local data may include battery levels, timestamps, temperatures, charging history, screen activity, network type and signal, per-app usage, settings, decisions, action logs and prior values needed for restoration. The manifest disables automatic application backup. Files saved to other locations can persist independently of the app.

| Capability | Purpose | What to consider |
| --- | --- | --- |
| Usage Access | Screen transitions and usage patterns | Reveals information about app activity |
| Modify system settings | Selected display and related controls | Review original values before changing them |
| WRITE_SECURE_SETTINGS | Optional protected system settings | Broad access. Leave disabled if unused |
| DUMP or Shizuku | System battery information and supported shell operations | Read diagnostic outputs privately. Shizuku is optional |
| Notifications | Alerts, summaries and active service status | Notification previews may be visible on the lock screen |
| Network and Wi-Fi state | Connectivity context | Signal and network categories can reveal habits |
| Sync settings | Optional temporary synchronization changes | Pausing sync can delay updates |
| Boot receiver and jobs | Resume enabled measurement after restart or update | Scheduling remains subject to Android |
| Local VPN and foreground service | Temporarily pause connectivity for a chosen app | Requires separate Android consent and may conflict with an existing VPN |

The manifest includes INTERNET. The optional LinkPause service uses a local VPN interface for one selected app and schedules a stop after 30 minutes. It is a connectivity control, not an anonymity service. Restore connectivity earlier if needed.

## Sharing safely

A privacy ZIP can still disclose device build, settings, timings and usage patterns. A developer ZIP can contain package names, jobs, alarms, wake locks and other raw system information. Never post either archive publicly without careful review. Prefer synthetic examples when filing issues.

Before removing the app, restore managed settings and review app restrictions. Delete exports separately from their chosen storage locations. This document describes the included source preview. It is not an independent privacy audit.
