# Change history

## [Unreleased] — `develop`

### Documentation & Collaboration Setup

- Created the `develop` branch from `main` (`249962d`) with no production code modifications.
- Added [`PROJECT_STATUS.md`](PROJECT_STATUS.md) documenting current architecture, storage layout (SQLite v7 + 12 SharedPreferences files), implemented vs incomplete features, build/test status, and technical limitations.
- Added [`DEVELOPMENT_PLAN.md`](DEVELOPMENT_PLAN.md) with a 5-phase roadmap from `3.2` stabilization through modularization, CI, and device validation.
- Added [`AI_COLLABORATION.md`](AI_COLLABORATION.md) defining the Antigravity + ChatGPT branch workflow, non-negotiable invariants, PR checklist, runtime `ChatGptBridge` JSON Schema v2 contract, and privacy/redaction rules.
- Added [`KNOWN_ISSUES.md`](KNOWN_ISSUES.md) cataloging verified bugs (`BUG-01`–`BUG-23`), concurrency/performance issues (`PERF-01`–`PERF-07`), ML/statistical limitations (`ML-01`–`ML-10`), security/compatibility findings, localization/RTL/accessibility gaps, and technical debt (`DEBT-01`–`DEBT-10`).

### Phase 1 — Stability & Data Integrity (`fix/phase1-stability`)

- **`BUG-01` ([`LinkPause.java`](LinkPause.java), [`Main.java`](Main.java)):** Enter foreground immediately on `"pause"` with explicit `FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED` on API 34+, validate before tunnel creation, notify user if already running, and guard `beginPause()` eligibility.
- **`BUG-02` ([`Store.java`](Store.java), [`ChargeRecorder.java`](ChargeRecorder.java)):** Wrap `Store.insertCharge()` (now returning `boolean`) and `Store.importCharges()` in SQLite transactions; clear `charge_live` only after persistence succeeds and pin `pending_end_ts` across retries.
- **`BUG-03`–`BUG-05` ([`Schema.java`](Schema.java), [`ChatGptBridge.java`](ChatGptBridge.java)):** Allow `expires_at_ms: 0` as no-expiry in `Schema.java`, exclude the display-only `explanation` string from unsafe command keyword scanning, and include all supported fields (`budget_charge_hour`, `auto_mode_enabled`, `exp_auto_advance`, `timeout_tier1_ms`, `timeout_tier2_ms`, `expires_at_ms`) in `previewAr()`.
- **`BUG-06` & `PERF-03` ([`DiagnosticZipExporter.java`](DiagnosticZipExporter.java), [`Main.java`](Main.java)):** Stream ZIP output directly to the SAF `OutputStream` with bounded memory, reuse cached fresh `BatteryStats` to prevent duplicate `dumpsys batterystats --charged` runs, redact `settings.json` keys/values and `device.json` firmware build in privacy mode, and escape JSON control chars in `escJson()`.
- **`BUG-18` ([`Main.java`](Main.java)):** Replaced static `diagZipFullMode` with distinct `REQ_EXPORT_DIAG_ZIP_PRIV` / `REQ_EXPORT_DIAG_ZIP_FULL` request codes, persisted pending VPN package in `onSaveInstanceState`, and staged pending report payloads in app cache.
- **`PERF-02` ([`Main.java`](Main.java)):** Added shared single-thread `BG_EXECUTOR`, moved `renderPage()` (`sample`, `Saver.run`, SQLite loads, `LocalMl.evaluateAll`), recovery/stop-saver actions, and all SAF imports/exports off the UI thread with `isFinishing()`/`isDestroyed()` guards, and reused preloaded `renderCharges`/`renderMlState` in `drawAnalytics()`.
- **Tests & tooling ([`test.sh`](test.sh), [`Phase1Test.java`](Phase1Test.java)):** Added `javac` fallback to `test.sh` when `ECJ` is unavailable and added 23 bilingual Phase 1 regression checks.

## 3.2 · Build 16 · Plus Ultra preview

- Added a five-tab dashboard, custom battery gauge, adaptive icon and navy theme.
- Added English-first navigation and Arabic RTL switching.
- Preserved the earlier Android package and backup identity.
- Improved forecast scoring, telemetry round trips and matched-period comparisons.

## 3.1 · Build 15 · Pulse K Save

- Separated per-packet timing from UID power estimates and improved screen-off sleep parsing.
- Added optional idle scanning and stronger checks for stale measurements, shared identities and restoration.
- Separated the system reporting window from rolling observations.

## 3.0 · Build 14 · Pulse K Save

- Added Autopilot and Adaptive Idle, a battery budget, grouped UID reporting and two diagnostic export modes.
