# AI Collaboration Guide — Plus Ultra

This guide defines how the maintainer, **Antigravity**, and **ChatGPT** collaborate safely and consistently on `kareemalghorab-tech/Plus-Ultra`.

It covers **two distinct workflows**:
1. **Repository development collaboration** (using ChatGPT + Antigravity to plan, review, and implement code changes).
2. **In-app `ChatGptBridge` recommendation workflow** (the runtime prompt/JSON contract between Plus Ultra and ChatGPT).

---

## 1. Repository & Branch Workflow

| Branch | Purpose | Rules |
| --- | --- | --- |
| `main` | Stable baseline / verified snapshots | **Do not push directly** unless explicitly requested. Receives PRs from `develop` (or hotfixes) after tests pass and device impact is reviewed. |
| `develop` | Active integration branch | Default target for collaborative docs, fixes, and features prepared with ChatGPT/Antigravity. |
| `feat/<topic>` / `fix/<topic>` | Scoped task branches | Branch off `develop`, keep diffs small, open PR back into `develop`. |

### Suggested Handoff Loop (Maintainer ↔ ChatGPT ↔ Antigravity)

1. **Scope & Design (Maintainer + ChatGPT):** Agree on a single problem (e.g., an issue ID from [`KNOWN_ISSUES.md`](KNOWN_ISSUES.md) or a task from [`DEVELOPMENT_PLAN.md`](DEVELOPMENT_PLAN.md)). Produce a short spec with affected files, expected behavior, and rollback/safety impact.
2. **Context Pack:** Share only the relevant docs ([`PROJECT_STATUS.md`](PROJECT_STATUS.md), [`KNOWN_ISSUES.md`](KNOWN_ISSUES.md), [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)) and specific source files — never private device dumps or secrets.
3. **Implementation & Automated Checks (Antigravity):** Implement the change on a branch off `develop`, add regression coverage, run pure-Java tests in **both `en` and `ar`**, and verify `build.sh` when Android SDK/ECJ are available.
4. **Review (ChatGPT + Maintainer):** Review the diff against the checklist in Section 3. Distinguish clearly between **JVM-verified** and **physical-device pending** checks.
5. **Doc Sync:** Update [`CHANGELOG.md`](CHANGELOG.md) (`[Unreleased]`), [`KNOWN_ISSUES.md`](KNOWN_ISSUES.md), and [`PROJECT_STATUS.md`](PROJECT_STATUS.md) whenever status, schemas, or architecture change.

---

## 2. Hard Invariants (Do Not Break)

Any AI-generated patch must preserve these rules unless the maintainer explicitly approves a migration:

1. **Package & Upgrade Identity:** Keep `package="eg.kareem.pulse.save"` in [`AndroidManifest.xml`](AndroidManifest.xml), Java `package eg.kareem.pulse;`, `pulsek.db` database name, and backward-compatible `"app": "PulseK"` parsing in [`DataCodec.java`](DataCodec.java) / [`BackupCodec.java`](BackupCodec.java).
2. **Numeric Power Mode IDs:** Never renumber `PowerMode` constants (`0..12`); they are persisted in preferences, backups, and `ChatGptBridge` JSON.
3. **Core System Protection:** Never weaken `AppPolicy.CORE_INTEGRITY` or allow auto-restriction of UID `0`, system UIDs, isolated processes, work/Secure Folder profiles, or shared UID groups.
4. **Reversible Changes & Settings Ownership:** Read before writing, save original values before mutating system settings, verify after write, and document how users restore the change.
5. **Bilingual EN/AR Parity:** Every user-visible string must use `Lang.pick(en, ar)` (until migrated to `res/values/` + `res/values-ar/`), preserve format specifiers (`%s`, `%d`, `%.1f`), and consider RTL layout and large font sizes.
6. **Build & Test Lists:** Every new production `.java` file must be added to `SOURCES=(...)` in [`build.sh`](build.sh). Every new pure-Java dependency used by tests must be added to [`test.sh`](test.sh).
7. **Zero Paid APIs / Zero Cloud Requirement:** Do not introduce remote inference APIs, API keys, analytics SDKs, or telemetry uploads.
8. **No Secrets or Private Data in Git:** Never commit APKs, keystores, passwords, raw `dumpsys` files, `*.zip`, `*.csv`, `*.json` exports, or personal app inventories. (Note: `.gitignore` ignores `*.json`, `*.csv`, `*.zip`, `*.db*`, `*.apk`, `*.keystore`.)
9. **Honest Measurement Language:** Never guarantee battery savings percentages, treat cumulative `mAh` as proof of background drain, confuse CPU Deep Sleep with Android Doze, or mix rolling-window rates with `dumpsys --charged` system-window totals.

---

## 3. Code Review & PR Checklist

When reviewing a change with ChatGPT or Antigravity, confirm:

- [ ] Scope matches a single task/issue; no unrelated refactors bundled in.
- [ ] `build.sh` and `test.sh` file lists updated if classes were added/removed.
- [ ] Bilingual tests run in **both `en` and `ar`** (or explicitly marked unrun if ECJ is unavailable).
- [ ] Physical-device checks are explicitly marked **verified** vs **pending**.
- [ ] Backup/migration/restoration side effects documented and tested on disposable data.
- [ ] Threading/lifecycle safety checked (no new UI-thread SQLite/I/O, no unguarded Activity captures).
- [ ] No new broad permissions, background polling, or silent `catch` blocks added without justification.
- [ ] Relevant docs updated (`CHANGELOG.md`, `KNOWN_ISSUES.md`, `PROJECT_STATUS.md`, `docs/`).

---

## 4. Runtime `ChatGptBridge` JSON Contract (Schema v2)

Plus Ultra's **offline** AI bridge lives in [`ChatGptBridge.java`](ChatGptBridge.java) and [`Schema.java`](Schema.java). ChatGPT generates a JSON object (≤ `16384` chars, flat top-level keys plus optional `app_recommendations` object) which the user copies/imports manually.

### Allowed Keys, Types & Validated Bounds

| Key | Type | Allowed Values / Bounds | Notes |
| --- | --- | --- | --- |
| `schema_version` | int | `1` or `2` | Prefer `2`. |
| `mode` | int | `0..12` | See table below. |
| `autopilot_level` | int | `0..3` | `0` Monitor, `1` Recommend, `2` Assisted, `3` Autonomous. |
| `budget_target_pct` | int | `10..60` | Reserve % target. |
| `budget_charge_hour` | int | `0..23` | Expected next charge hour (24h). |
| `predictive_peak` | bool | `true` / `false` | Preemptive peak-hour saving. |
| `alerts_enabled` | bool | `true` / `false` | Local battery alerts. |
| `auto_mode_enabled` | bool | `true` / `false` | Automatic profile switching. |
| `auto_mode_lock` | bool | `true` / `false` | Lock current mode manually. |
| `exp_auto_advance` | bool | `true` / `false` | Auto-advance experiment queue. |
| `timeout_tier1_ms` | int | `15000..120000` | Tier-1 screen timeout cap (ms). |
| `timeout_tier2_ms` | int | `10000..60000` | Tier-2 screen timeout cap (ms). |
| `wifi_scan_off` | bool | `true` / `false` | Requires `WRITE_SECURE_SETTINGS`. |
| `ble_scan_off` | bool | `true` / `false` | Requires `WRITE_SECURE_SETTINGS`. |
| `mobile_data_idle_off` | bool | `true` / `false` | Requires `WRITE_SECURE_SETTINGS`. |
| `expires_at_ms` | long | 13-digit epoch ms | **`0` is currently rejected by `Schema.java:21`** (see `BUG-03`). Omit instead of passing `0`. |
| `explanation` | string | `0..240` chars, no `"`, `\`, or control chars | **Avoid** substrings `"cmd"`, `"command"`, `"shell"`, `"exec"`, `"script"`, `"su "`, `"pm uninstall"`, `"rm -"`, `"setprop"` (see `BUG-04`). |
| `app_recommendations` | object | `{ "<pkg>": "rare"\|"restricted"\|1\|2 }` | Core protected packages are stripped and listed in `rejectedFields`. |

### Power Mode ID Reference

| ID | Label | Notes |
| --- | --- | --- |
| `0` | Performance | Unrestricted display, keeps 120Hz |
| `1` | Smart AI | Balanced local-learning mode |
| `2` | Work | Work-hour balance |
| `3` | Night (`SLEEP`) | Overnight background reduction |
| `4` | Extreme | Low-battery emergency (**may lower refresh rate**) |
| `5` | Gaming | Interactive priority, keeps 120Hz |
| `6` | Pocket | Screen-off emphasis |
| `7` | Commute | Cellular / weak-signal emphasis |
| `8` | Dynamic | Thermal/load balance |
| `9` | Predictive | Forecast-driven saving |
| `10` | Ultra Battery 120Hz | Saving without forcing 60Hz |
| `11` | AI Autopilot | Context + budget + autonomy level |
| `12` | Adaptive Idle | Screen-off evidence gated |

### Example Valid Payload

```json
{
  "schema_version": 2,
  "mode": 10,
  "auto_mode_lock": true,
  "autopilot_level": 2,
  "budget_target_pct": 20,
  "budget_charge_hour": 22,
  "predictive_peak": true,
  "alerts_enabled": true,
  "exp_auto_advance": false,
  "explanation": "Keep adaptive 120Hz while testing conservative standby tuning."
}
```

### Strict Parser Rules to Respect

- **No duplicate keys** and **no unknown keys** at top level or inside `app_recommendations`.
- **No escaped quotes, newlines, or backslashes** inside `explanation` (rejected by `Schema.java:5`).
- **No shell commands or scripts** anywhere in the JSON block.
- **No trailing commas** or comments inside JSON.
- Note current limitation `BUG-05`: `ChatGptBridge.previewAr()` does not yet display every supported field in the pre-apply UI dialog; always review the raw JSON before applying.

---

## 5. Privacy & Redaction Rules for AI Sessions

Before pasting any device output into ChatGPT or an issue:

- Use **Privacy ZIP** mode or synthetic examples — never paste full developer ZIPs, raw `dumpsys`, `packages.txt`, Wi-Fi SSIDs/BSSIDs, serial numbers, or personal app inventories.
- Be aware that Privacy ZIP currently leaves `settings.json` keys/values and device model/build unredacted (see `BUG-06` in [`KNOWN_ISSUES.md`](KNOWN_ISSUES.md)).
- Follow [`PRIVACY.md`](PRIVACY.md) and [`SECURITY.md`](SECURITY.md) for sensitive reports.

---

## 6. Recommended Prompt Template for Coding Tasks

```text
Repo: kareemalghorab-tech/Plus-Ultra (branch: develop, baseline: 3.2 Build 16)
Task / Issue ID: <e.g., BUG-01 from KNOWN_ISSUES.md>
Files in scope: <explicit list>
Constraints:
- Preserve package eg.kareem.pulse.save, PowerMode IDs (0..12), AppPolicy.CORE_INTEGRITY, and EN/AR parity.
- Update build.sh / test.sh if adding or removing Java files.
- Do not modify unrelated files or add paid/network APIs.
Expected deliverables:
- Focused patch + regression test(s) runnable in both en and ar.
- Summary of rollback/restoration impact and pending device checks.
```
