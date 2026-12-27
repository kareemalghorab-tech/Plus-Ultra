# Using Plus Ultra

## A first experiment

Start local learning from Pilot and allow a few unplugged intervals to accumulate. Android schedules the job, so observations may arrive later than expected. Check coverage in Stats. An empty chart at first launch is normal. Pick one change, record its time, and compare similar periods on the same network and at a similar temperature. Keep display settings consistent during the experiment.

If you rely on alarms, messaging, navigation or health tracking, verify them after every change. Start with monitoring. Avoid testing multiple restrictions together.

## Profiles

The numeric IDs are also used in recommendation JSON. A mode describes an intended policy. Device support, permission state, user choices, charging and measured conditions determine what is applied.

| ID | Profile | Typical use |
| --- | --- | --- |
| 0 | Performance | Return to unrestricted display behavior |
| 1 | Smart AI | Balance recent drain, level and projected usage |
| 2 | Work | Balance availability and consumption during a shift |
| 3 | Night | Track sleep periods and reduce optional activity |
| 4 | Extreme | Stronger saving when remaining charge matters most |
| 5 | Gaming | Keep interactive performance a priority |
| 6 | Pocket | Respond to screen-off periods |
| 7 | Commute | Account for cellular use and weak signal |
| 8 | Dynamic | React to device conditions, including heat |
| 9 | Predictive | Use projected time to a lower charge threshold |
| 10 | Ultra Battery 120Hz | Favor saving without requesting a refresh-rate reduction |
| 11 | AI Autopilot | Combine context, reserve target and autonomy level |
| 12 | Adaptive Idle | Gate temporary changes on screen-off evidence |

Selecting a mode and enabling the saver are separate operations. Auto mode can change the profile. Use the mode lock when isolating one profile in a test. A 120 Hz preference does not force the panel to run at 120 Hz.

## Pilot levels and app policies

- **0 · Monitor** collects information without Pilot applying changes.
- **1 · Recommend** provides advice for manual review.
- **2 · Assisted** allows supported reversible controls under budget pressure.
- **3 · Autonomous** also considers eligible idle evidence. It does not authorize unrestricted shell access.

The autonomy level applies to AI Autopilot. Individual app restrictions still need confirmation. Apps can be assigned automatic, protected, manual, restricted, excluded-from-experiments, monitor-only or temporary-restriction policies. Choose protection for critical apps yourself. Shared UIDs and system components are guarded independently.

Optional periodic idle scanning reuses the scheduled job. It requires learning and saving, an eligible mode, sufficient charge, screen off and a supported diagnostic route. Automatic attempts are at least 45 minutes apart. A process restart clears the in-memory comparison pair. Two compatible reports are needed again.

## Restore control

1. Use Pilot emergency stop to pause automatic changes.
2. Stop saving from Home and check the restoration status. Keep permissions available until restoration succeeds.
3. Review app standby buckets, experiments, persistent system changes and any active connection pause individually. Restore persistent changes explicitly.
4. Verify settings on the phone before revoking access or uninstalling. Android may reject writes or change values independently.

## Offline recommendations

Use the data tools to copy a report manually. If you use an external assistant, redact the text first. Review the suggested profile and options before applying them. A simple example follows.

```json
{"schema_version":2,"mode":10,"auto_mode_lock":true,"predictive_peak":false,"alerts_enabled":true,"exp_auto_advance":false}
```

The recommendation parser accepts a constrained schema. It is separate from full backup import. Never paste shell commands into a recommendation.

## Troubleshooting

| Symptom | Check |
| --- | --- |
| No samples | Enable learning, unplug the phone, allow time for an uninterrupted interval and check job restrictions. |
| No screen split | Check Usage Access. Missing transitions can produce mixed intervals. |
| Unknown app energy | Scan a supported system report. The app cannot infer missing mAh from packet counts. |
| Scan unavailable | Check Shizuku availability and authorization, or the optional DUMP route. Recheck after reboot. |
| Display changes did not revert | Check write permissions and whether a manual setting superseded an earlier app value. |
| App will not update | Compare package, version code and signing certificate. Retain the installed copy if the signing identity differs. |
