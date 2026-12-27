# Validation plan

## Automated checks

Run **bash test.sh** with ECJ configured. The runner invokes Check, ExtraCheck and each root file ending in Test.java in English and Arabic. See [captured output](../TESTS.txt). These are local Java tests. They do not execute Android activities or grant privileges.

The tests cover interval handling, power rules, backup parsing, mode decisions, policy guards, reports, UID grouping, sleep, forecast inputs and bilingual data round trips. V31Test includes a synthetic regression for packet timing being mistaken for energy. PlusTest checks both mode descriptions and telemetry preservation.

## Physical-device release gate

| Scenario | Expected result |
| --- | --- |
| Clean install without extra access | English home loads, unavailable metrics and optional controls are understandable |
| Update a signed build 15 installation | Build 16 opens with history and preferences intact |
| Switch language, rotate where supported and restart | Arabic RTL and English LTR remain readable at large font sizes |
| Offline or missing Shizuku | Sampling remains usable and unsupported operations report their state |
| Screen on, off, mixed and plugged transitions | Durations remain plausible and charging is excluded |
| Charging, emergency stop or manual setting change | Restoration is attempted for owned values and other choices are preserved |
| Reboot, revoked access or killed process | No automatic escalation and no reuse of invalid deltas |
| Calls, navigation, alarms, music and notifications | Normal behavior is verified before keeping a restriction |
| ZIP privacy and full export | No raw dump in privacy mode. System totals refer to the correct report window |
| CSV, JSON and full backup import | Preview restored fields on a test installation before replacing real data |

## Battery benchmark

Compare repeated baseline and intervention periods under similar workloads. Record time coverage, network type, signal, brightness, thermal state, refresh behavior, app usage, charge interruptions and missed notifications. Keep only one intervention active. Report rate differences alongside sample sizes and limitations. A single overnight reading is insufficient for a causal claim.
