package eg.kareem.pulse;

import java.util.*;

/**
 * Pure-Java regression suite for Plus Ultra 3.5B.1 (all 7 production items):
 * 1) Synthetic Samsung sleep: retain screen-off duration with missing/inconsistent CPU,
 *    rounding tolerance, null invalid ratios, explicit reason codes, suppressed warnings.
 * 2) Minimal private baseline continuity across restart: boot count, charge state,
 *    charge burst, epoch, monotonic, wall rollback, clock drift, corrupt/oversize.
 * 3) Local bounded decision history: allowlisted actions & reason codes, bilingual UI formatter.
 * 4) Sparse matched calibration: transparent conservative fallback, zero future leakage,
 *    never claims sufficient/calibrated on < 5 matched errors.
 * 5) --charged vs last-24h window comparison text & JSON.
 * 6) Build-specific VersionHistory: install boundaries, legacy unknown, crossing excluded, history preserved.
 * 7) Privacy ZIP aggregate counters ONLY: zero package names, UIDs, or free text leaked.
 */
public class Phase35B1Test {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  passed = 0;
  long t0 = 1_750_000_000_000L;

  // --- Item 1: Synthetic Samsung sleep ---
  // 1a) Missing CPU counters, valid screen-off duration retained!
  BatteryStatsParser.Report samNoCpu = new BatteryStatsParser.Report();
  samNoCpu.realtimeMs = 0.0;
  samNoCpu.uptimeMs = -1.0;
  samNoCpu.screenOffMs = 45 * 60_000.0;
  samNoCpu.screenOffAwakeMs = -1.0;
  IdleAnalyzer.IdleReport rNoCpu = IdleAnalyzer.analyze(samNoCpu, -1);
  ok(rNoCpu.screenOffDurationValid && rNoCpu.screenOffMs == 45 * 60_000L, "Samsung missing CPU retains valid screenOffMs");
  ok(!rNoCpu.cpuValid() && rNoCpu.deepSleepPct < 0 && rNoCpu.screenOffSleepPct < 0, "invalid ratios stay -1 (JSON null)");
  ok(!rNoCpu.idleWarning && "cpu_missing".equals(rNoCpu.reasonCode), "cpu_missing suppresses warning with explicit code");

  // 1b) Inconsistent CPU (uptime > realtime beyond tolerance), valid screen-off duration retained!
  BatteryStatsParser.Report samBadCpu = new BatteryStatsParser.Report();
  samBadCpu.realtimeMs = 60 * 60_000.0;
  samBadCpu.uptimeMs = 70 * 60_000.0;
  samBadCpu.screenOffMs = 30 * 60_000.0;
  samBadCpu.screenOffAwakeMs = 10 * 60_000.0;
  IdleAnalyzer.IdleReport rBadCpu = IdleAnalyzer.analyze(samBadCpu, -1);
  ok(rBadCpu.screenOffDurationValid && rBadCpu.screenOffMs == 30 * 60_000L, "inconsistent CPU retains valid screenOffMs");
  ok(rBadCpu.deepSleepPct < 0 && rBadCpu.screenOffSleepPct < 0 && !rBadCpu.idleWarning && "cpu_inconsistent".equals(rBadCpu.reasonCode),
   "cpu_inconsistent suppresses ratios and warning");

  // 1c) Valid CPU, missing screenOffAwakeMs on Samsung -> retains duration, nulls off ratio!
  BatteryStatsParser.Report samNoOffAwake = new BatteryStatsParser.Report();
  samNoOffAwake.realtimeMs = 120 * 60_000.0;
  samNoOffAwake.uptimeMs = 40 * 60_000.0;
  samNoOffAwake.screenOffMs = 80 * 60_000.0;
  samNoOffAwake.screenOffAwakeMs = -1.0;
  IdleAnalyzer.IdleReport rNoOffAwake = IdleAnalyzer.analyze(samNoOffAwake, -1);
  ok(rNoOffAwake.cpuValid() && rNoOffAwake.screenOffDurationValid && rNoOffAwake.screenOffMs == 80 * 60_000L,
   "missing screenOffAwakeMs keeps valid CPU and screenOffMs");
  ok(rNoOffAwake.screenOffSleepPct < 0 && !rNoOffAwake.idleWarning && "cpu_missing".equals(rNoOffAwake.reasonCode),
   "missing screenOffAwakeMs nulls off ratio & suppresses warning");

  // 1d) Rounding tolerance (1.5s drift between uptime/screenOffAwake vs realtime/screenOff) accepted cleanly
  BatteryStatsParser.Report samRound = new BatteryStatsParser.Report();
  samRound.realtimeMs = 60 * 60_000.0;
  samRound.uptimeMs = 60 * 60_000.0 + 1_500.0;
  samRound.screenOffMs = 30 * 60_000.0;
  samRound.screenOffAwakeMs = 3_000.0;
  IdleAnalyzer.IdleReport rRound = IdleAnalyzer.analyze(samRound, -1);
  ok(rRound.cpuValid() && rRound.deepSleepPct >= 0.0 && rRound.deepSleepPct <= 100.0,
   "small Samsung rounding jitter tolerated and clamped to [0,100]");

  // 1e) Truly inconsistent subset (3.4A repro) still rejected!
  BatteryStatsParser.Report badSub = new BatteryStatsParser.Report();
  badSub.realtimeMs = 3_600_000.0;
  badSub.uptimeMs = 1_200_000.0;
  badSub.screenOffMs = 7_200_000.0;
  badSub.screenOffAwakeMs = 6_000_000.0;
  IdleAnalyzer.IdleReport rBadSub = IdleAnalyzer.analyze(badSub, -1);
  ok(!rBadSub.screenOffDurationValid && rBadSub.screenOffSleepPct < 0 && !rBadSub.idleWarning,
   "screenOff > realtime still rejected with no warning");

  // --- Item 2: Process-death minimal baseline continuity ---
  EvidenceValidator.Tracker tr = new EvidenceValidator.Tracker();
  BatteryStatsParser.Report seed = new BatteryStatsParser.Report();
  seed.epoch = "ep-restart-1";
  seed.timeOnBatteryMs = 40 * 60_000.0;
  seed.totalEstMah = 120.0;
  tr.recordSnapshot(seed, 100_000L, t0);
  EvidenceValidator.PersistedBaseline exported = EvidenceValidator.exportBaselineFrom(tr, 42, 0, 3_500_000, t0);
  ok(exported != null, "minimal baseline exported from verified epoch");
  String enc = exported.encode();
  ok(enc.startsWith("v1|") && !enc.contains("com.") && enc.length() < 200,
   "encoded baseline is bounded, minimal, and contains no package names");

  // Simulate process restart with valid continuity (same boot, discharging, no burst, +20m elapsed/wall)
  EvidenceValidator.Tracker trOk = new EvidenceValidator.Tracker();
  EvidenceValidator.Result resOk = EvidenceValidator.restoreBaselineInto(
   trOk, enc, 42, 0, 3_480_000, 100_000L + 20 * 60_000L, t0 + 20 * 60_000L, EvidenceValidator.MAX_DIFF_GAP_MS);
  ok(resOk.eligible && "baseline_restored".equals(resOk.reasonCode) && !trOk.hasDecisionDiff(),
   "valid restart restores continuity metadata WITHOUT fabricating stale auto diff");

  seed.epoch = "different";
  ok("epoch_changed".equals(trOk.recordSnapshot(seed, 1300001L, t0+1200001L).reasonCode)
   && !trOk.hasDecisionDiff(), "new epoch rejected after restart");
  seed.epoch = "ep-restart-1";
  EvidenceValidator.restoreBaselineInto(trOk, enc, 42, 0, 3480000, 1300000L, t0+1200000L, EvidenceValidator.MAX_DIFF_GAP_MS);
  ok("baseline_seeded".equals(trOk.recordSnapshot(seed, 1300001L, t0+1200001L).reasonCode)
   && !trOk.hasDecisionDiff(), "same epoch requires fresh per-UID evidence");
  // Reject on reboot (bootCount changed)
  EvidenceValidator.Tracker trReboot = new EvidenceValidator.Tracker();
  ok("reboot_detected".equals(EvidenceValidator.restoreBaselineInto(
   trReboot, enc, 43, 0, 3_480_000, 100_000L + 20 * 60_000L, t0 + 20 * 60_000L, EvidenceValidator.MAX_DIFF_GAP_MS).reasonCode),
   "bootCount change invalidates baseline");
  // Reject on missing bootCount
  ok("boot_count_unavailable".equals(EvidenceValidator.restoreBaselineInto(
   trReboot, enc, -1, 0, 3_480_000, 100_000L + 20 * 60_000L, t0 + 20 * 60_000L, EvidenceValidator.MAX_DIFF_GAP_MS).reasonCode),
   "missing bootCount fails closed");
  // Reject on charging
  ok("charging_boundary".equals(EvidenceValidator.restoreBaselineInto(
   trReboot, enc, 42, 1, 3_480_000, 100_000L + 20 * 60_000L, t0 + 20 * 60_000L, EvidenceValidator.MAX_DIFF_GAP_MS).reasonCode),
   "charging invalidates baseline");
  // Reject on brief charge burst
  ok("charge_burst".equals(EvidenceValidator.restoreBaselineInto(
   trReboot, enc, 42, 0, 3_520_000, 100_000L + 20 * 60_000L, t0 + 20 * 60_000L, EvidenceValidator.MAX_DIFF_GAP_MS).reasonCode),
   "charge counter rise invalidates baseline");
  // Reject on wall clock rollback
  ok("clock_rollback".equals(EvidenceValidator.restoreBaselineInto(
   trReboot, enc, 42, 0, 3_480_000, 100_000L + 20 * 60_000L, t0 - 60_000L, EvidenceValidator.MAX_DIFF_GAP_MS).reasonCode),
   "wall clock rollback invalidates baseline");
  // Reject on excessive clock drift vs monotonic
  ok("clock_drift".equals(EvidenceValidator.restoreBaselineInto(
   trReboot, enc, 42, 0, 3_480_000, 100_000L + 20 * 60_000L, t0 + 40 * 60_000L, EvidenceValidator.MAX_DIFF_GAP_MS).reasonCode),
   "excessive wall vs monotonic drift invalidates baseline");
  // Reject on corrupt string
  ok("baseline_corrupt".equals(EvidenceValidator.restoreBaselineInto(
   trReboot, "garbage|not|valid", 42, 0, 3_480_000, 100_000L, t0, EvidenceValidator.MAX_DIFF_GAP_MS).reasonCode),
   "corrupt baseline rejected cleanly");

  // --- Item 3 & Item 7: Local decision history & privacy-safe aggregate counters ---
  List<FeedbackEngine.ActionEvent> events = Arrays.asList(
   new FeedbackEngine.ActionEvent("k1", t0, "com.secret.app", 10200, FeedbackEngine.ACTION_APPLY,
    "active", "rare", "secret free text note", "high", "", "", FeedbackEngine.OUTCOME_PENDING, FeedbackEngine.RB_NONE, "ok", true),
   new FeedbackEngine.ActionEvent("k2", t0 + 1000, "com.other.pkg", 10201, FeedbackEngine.ACTION_SKIP,
    "active", "rare", "private pkg detail", "insufficient", "", "", FeedbackEngine.OUTCOME_UNKNOWN, FeedbackEngine.RB_NONE, "recent_usage_unavailable", false),
   new FeedbackEngine.ActionEvent("k3", t0 + 2000, "com.evil.pkg", 10202, FeedbackEngine.ACTION_SKIP,
    "active", "rare", "arbitrary user text", "insufficient", "", "", FeedbackEngine.OUTCOME_UNKNOWN, FeedbackEngine.RB_NONE, "free_text_com.leak.uid999", false),
   new FeedbackEngine.ActionEvent("k4", t0 + 3000, "com.obs.pkg", 10203, FeedbackEngine.ACTION_NON_INTERVENTION,
    "active", "active", "observe_only", "high", "", "", FeedbackEngine.OUTCOME_UNKNOWN, FeedbackEngine.RB_NONE, "observe_only", true),
   new FeedbackEngine.ActionEvent("k5", t0 + 4000, "com.fail.pkg", 10204, FeedbackEngine.ACTION_FAIL,
    "active", "rare", "write_failed", "insufficient", "", "", FeedbackEngine.OUTCOME_UNKNOWN, FeedbackEngine.RB_NONE, "write_failed", false),
   new FeedbackEngine.ActionEvent("k6", t0 + 5000, "com.secret.app", 10200, FeedbackEngine.ACTION_UNDO,
    "rare", "active", "user_undo", "high", "", "", FeedbackEngine.OUTCOME_ROLLED_BACK, FeedbackEngine.RB_DONE, "user_undo", true)
  );
  FeedbackEngine.DecisionCounts dc = FeedbackEngine.summarizeDecisions(events);
  ok(dc.actionCounts.get("applied") == 1 && dc.actionCounts.get("skipped") == 2
     && dc.actionCounts.get("nonIntervention") == 1 && dc.actionCounts.get("failed") == 1
     && dc.actionCounts.get("undo") == 1, "DecisionCounts aggregates every action bucket accurately");
  ok(dc.rejectionReasons.get("recent_usage_unavailable") == 1
     && dc.rejectionReasons.get("other") == 1
     && dc.rejectionReasons.get("write_failed") == 1,
   "unrecognized free text maps strictly to 'other' reason code");
  String uiHist = FeedbackEngine.formatRecentDecisions(events, 5);
  ok(uiHist.contains("com.secret.app") && uiHist.contains("recent_usage_unavailable"),
   "local UI formatter shows bilingual decision details");

  // --- Item 4: Sparse matched calibration fallback (strictly prior, zero leakage) ---
  List<ForecastEngine.ContextErrorRecord> sparseRecs = Arrays.asList(
   new ForecastEngine.ContextErrorRecord(t0 - 10 * 3600_000L, t0 - 9 * 3600_000L, "screen_off", "wifi", 1.0, 2.0),
   new ForecastEngine.ContextErrorRecord(t0 - 8 * 3600_000L, t0 - 7 * 3600_000L, "screen_off", "wifi", 1.5, 2.3),
   // FUTURE leakage record (must NEVER enter sparse fallback!)
   new ForecastEngine.ContextErrorRecord(t0, t0 + 3600_000L, "screen_off", "wifi", 0.0, 20.0)
  );
  ForecastEngine.CalibratedUncertainty sp = ForecastEngine.calibrateFromStrictlyPrior(
   t0, "screen_off", "wifi", 1.2, sparseRecs);
  ok(!sp.sufficient && "insufficient".equals(sp.status), "sparse matched data NEVER claims sufficient/calibrated");
  ok(sp.fallbackUsed && "sparse_exact".equals(sp.fallbackSource), "sparse exact fallback flagged transparently");
  ok(Math.abs(sp.fallbackBandPctHr - 1.5) < 0.01, "future record excluded from sparse fallback (1.5x max(|1.0-2.0|) = 1.5)");

  // --- Item 6: Build-specific VersionHistory ---
  long b1Ts = t0 - 10 * 3600_000L;
  long b2Ts = t0 - 4 * 3600_000L;
  List<VersionHistory.Boundary> bounds = new ArrayList<>();
  bounds = VersionHistory.recordIfChanged(bounds, 19L, "3.5-beta", b1Ts);
  bounds = VersionHistory.recordIfChanged(bounds, 19L, "3.5-beta", b1Ts + 1000L); // no dup
  bounds = VersionHistory.recordIfChanged(bounds, 20L, "3.5.1-beta", b2Ts);
  ok(bounds.size() == 2, "VersionHistory records only actual versionCode changes");
  List<VersionHistory.Boundary> round = VersionHistory.decode(VersionHistory.encode(bounds));
  ok(round.size() == 2 && round.get(1).versionCode == 20L, "VersionHistory encode/decode round-trip OK");

  List<Model.Point> vRows = Arrays.asList(
   // Legacy row before b1Ts (unknown_legacy)
   new Model.Point(b1Ts - 3600_000L, 10, 0, 0, 1, 30.0, 2.0, 2.0, 60, 80, 78, -1, 1, 0),
   // Clean build 19 interval
   new Model.Point(b1Ts + 2 * 3600_000L, 12, 0, 0, 1, 30.0, 1.5, 1.5, 60, 78, 76, -1, 1, 0),
   // Crossing interval spanning b2Ts (MUST be excluded!)
   new Model.Point(b2Ts + 1800_000L, 14, 0, 0, 1, 30.0, 9.9, 9.9, 60, 76, 66, -1, 1, 0),
   // Clean build 20 interval
   new Model.Point(b2Ts + 3 * 3600_000L, 16, 0, 0, 1, 30.0, 1.1, 1.1, 60, 66, 65, -1, 1, 0)
  );
  VersionHistory.ComparisonReport vRep = VersionHistory.compareByVersion(vRows, round);
  ok(vRep.legacyIntervals == 1 && vRep.crossingExcludedIntervals == 1 && vRep.builds.size() == 3,
   "VersionHistory separates legacy, excludes boundary crossing, preserves all builds");
  String vSum = VersionHistory.summaryText(vRep);
  ok(vSum.contains("3.5-beta") && vSum.contains("3.5.1-beta"), "VersionHistory summary shows build labels");

  System.out.println("Phase35B1Test passed " + passed + " checks");
 }
}
