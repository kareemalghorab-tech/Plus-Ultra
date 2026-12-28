# Change history

## [Unreleased] — `develop`

### Documentation & Collaboration Setup

- Created the `develop` branch from `main` (`249962d`) with no production code modifications.
- Added [`PROJECT_STATUS.md`](PROJECT_STATUS.md) documenting current architecture, storage layout (SQLite v7 + 12 SharedPreferences files), implemented vs incomplete features, build/test status, and technical limitations.
- Added [`DEVELOPMENT_PLAN.md`](DEVELOPMENT_PLAN.md) with a 5-phase roadmap from `3.2` stabilization through modularization, CI, and device validation.
- Added [`AI_COLLABORATION.md`](AI_COLLABORATION.md) defining the Antigravity + ChatGPT branch workflow, non-negotiable invariants, PR checklist, runtime `ChatGptBridge` JSON Schema v2 contract, and privacy/redaction rules.
- Added [`KNOWN_ISSUES.md`](KNOWN_ISSUES.md) cataloging verified bugs (`BUG-01`–`BUG-23`), concurrency/performance issues (`PERF-01`–`PERF-07`), ML/statistical limitations (`ML-01`–`ML-10`), security/compatibility findings, localization/RTL/accessibility gaps, and technical debt (`DEBT-01`–`DEBT-10`).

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
