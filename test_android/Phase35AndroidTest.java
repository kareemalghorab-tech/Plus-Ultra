package eg.kareem.pulse;

import java.util.*;

/**
 * Android-classpath verification suite for Plus Ultra 3.5A + 3.5E privacy-safe exports & providers.
 */
public class Phase35AndroidTest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  passed = 0;
  DrainAnomalyEngine.RepeatedDrainFinding f = new DrainAnomalyEngine.RepeatedDrainFinding(
   DrainAnomalyEngine.REPEAT_REPEATED, DrainAnomalyEngine.CTX_OVERNIGHT, 2, 5, 0.7, 2.8, "medium",
   true, "Possible regression after Plus Ultra update (self-update only)", true, "ok",
   Arrays.asList("wakelock", "energy"),
   Collections.singletonList("com.secret.app"), 3,
   "msg", "unc");

  SavingsCalculator.ActionImpactReport aiImp = new SavingsCalculator.ActionImpactReport(
   "ai_action", SavingsCalculator.IMPACT_MIXED, "moderate", "Medium confidence",
   6, 6, 300, 300, 300, 2,
   1, 2, 1, 3, 2, 1,
   2.5, 2.1, 0.4, 75.0, -1.0, "2 matched strata", "non-causal");
  SavingsCalculator.ActionImpactReport tipsImp = new SavingsCalculator.ActionImpactReport(
   "manual_tip", SavingsCalculator.IMPACT_INSUFFICIENT, "insufficient", "Insufficient data",
   0, 0, 0, 0, 0, 0,
   0, 0, 0, 0, 0, 0,
   -1, -1, 0, 0.0, -1.0, "insufficient", "non-causal");

  String privJson = DiagnosticZipExporter.buildDrainEvidenceJson(f, aiImp, tipsImp, true);
  ok(privJson.contains("\"observationalOnly\": true"), "marks observationalOnly");
  ok(privJson.contains("\"causalClaim\": false"), "marks causalClaim false");
  ok(privJson.contains("\"privacyRedacted\": true"), "marks privacyRedacted true");
  ok(privJson.contains("\"versionBoundaryScope\": \"plus_ultra_self_only\""), "marks plus_ultra_self_only scope");
  ok(privJson.contains("\"status\":\"repeated_anomalous\""), "includes 3.5A status");
  ok(privJson.contains("\"aiActionImpact35E\": {\"source\":\"ai_action\""), "emits separate aiActionImpact35E");
  ok(privJson.contains("\"manualTipsImpact35E\": {\"source\":\"manual_tip\""), "emits separate manualTipsImpact35E");
  ok(privJson.contains("\"rejectedFuture\":2") && privJson.contains("\"rejectedOtherIntervention\":1"),
   "emits rejectedFuture and rejectedOtherIntervention");
  ok(!privJson.contains("com.secret.app"), "privacy drain_evidence.json leaks zero package names");
  ok(privJson.contains("\"unit\":\"pp/h\"") && privJson.contains("\"selfDrainMah\":null"),
   "includes unit pp/h and null unmeasured self-drain");

  // Shared provider with null Context fails safe conservatively (audioUnknown=true, core integrity protected)
  DrainAnomalyEngine.CorrelatedEvidenceInput safeNull = Saver.buildDrainEvidenceInput(null, 1_750_000_000_000L, 1_000_000L);
  ok(safeNull.liveContextUnknown && safeNull.protectedPackages.contains("com.android.systemui"),
   "Saver.buildDrainEvidenceInput fails safe with unknown live context & core protected set");

  // 3.5B.1 version bump, SQLite v9, and OwnershipRecord v2 lease round-trip on Android classpath
  ok("3.5.1-beta".equals(AppVersion.name(null)), "AppVersion fallback name is 3.5.1-beta");
  ok(AppVersion.code(null) == 20L, "AppVersion fallback code is 20");
  ok(Store.DB_VERSION == 9, "SQLite schema compatibility stays v9");
  long tNow = 1_750_000_000_000L;
  AppControlEngine.OwnershipRecord rec = new AppControlEngine.OwnershipRecord(
   "com.example.app", 10200, "active", "rare", AppControlEngine.LEVEL_RARE,
   AppControlEngine.OWN_APPLIED, tNow, AppControlEngine.computeLeaseExpiry(tNow, AppControlEngine.LEVEL_RARE), "3.5B"
  );
  AppControlEngine.OwnershipRecord dec = AppControlEngine.OwnershipRecord.decode(rec.encode());
  ok(dec != null && dec.leaseExpiresAtMs == tNow + AppControlEngine.DEFAULT_L2_LEASE_MS,
   "OwnershipRecord v2 bounded lease round-trips on Android classpath");
  ok(AppControlEngine.hasActiveOrPending(Collections.singletonList(dec)),
   "hasActiveOrPending detects active v2 lease");
  AppControlEngine.RuntimeProtected rtRec = new AppControlEngine.RuntimeProtected(
   false, false, "", null, null, null, null, null, "", "", null, "", "",
   Collections.singleton("com.example.app")
  );
  ok(AppControlEngine.checkProtection("com.example.app", Collections.emptyMap(),
   Collections.emptySet(), Collections.emptySet(), rtRec).isProtected,
   "recentApps blocks restriction on Android classpath");
  AppControlEngine.RuntimeProtected rtNullCtx = AppController.collectRuntimeProtected(null);
  ok(!rtNullCtx.recentUsageAvailable && !rtNullCtx.audioStateKnown,
   "collectRuntimeProtected(null) returns fail-closed unknown runtime");
  ok("recent_usage_unavailable".equals(
   AppControlEngine.evaluateRuntimeValidity(rtNullCtx, AppControlEngine.LEVEL_RARE).reasonCode),
   "evaluateRuntimeValidity denies L2 on unknown runtime");
  ok(!Saver.restoreBaselineIfNeeded(null).eligible, "Saver.restoreBaselineIfNeeded(null) fails safe");
  String cJson = DiagnosticZipExporter.buildDecisionCountersJson(Collections.singletonList(
   new FeedbackEngine.ActionEvent("k", tNow, "com.hidden.app", 10222, FeedbackEngine.ACTION_SKIP,
    "active", "rare", "private text", "insufficient", "", "", FeedbackEngine.OUTCOME_UNKNOWN,
    FeedbackEngine.RB_NONE, "secret_free_text", false)
  ));
  ok(!cJson.contains("com.hidden.app") && !cJson.contains("10222") && !cJson.contains("secret_free_text")
     && cJson.contains("\"other\":1"), "decision_counters.json strictly strips packages/UIDs/free text");

  // Sleep JSON consistency on Samsung missing-CPU report
  BatteryStatsParser.Report samNoCpu = new BatteryStatsParser.Report();
  samNoCpu.realtimeMs = 0.0;
  samNoCpu.uptimeMs = -1.0;
  samNoCpu.screenOffMs = 45 * 60_000.0;
  samNoCpu.screenOffAwakeMs = -1.0;
  IdleAnalyzer.IdleReport idrNoCpu = IdleAnalyzer.analyze(samNoCpu, -1);
  String slJson = DiagnosticZipExporter.buildSleepJson(idrNoCpu, "fresh");
  ok(slJson.contains("\"cpuValid\":false") && slJson.contains("\"screenOffDurationValid\":true")
     && slJson.contains("\"screenOffSleepPct\":null") && slJson.contains("\"reasonCode\":\"cpu_missing\"")
     && slJson.contains("\"idleWarning\":false"),
   "sleep.json matches IdleAnalyzer with null ratios and explicit reasonCode");

  // --charged vs last-24h window comparison text & JSON
  List<Model.Point> sRows = Collections.singletonList(
   new Model.Point(tNow - 1800_000L, 12, 0, 0, 1, 30.0, 2.0, 2.0, 60, 80, 78, -1, 1, 0)
  );
  IntervalEngine.Summary s24 = IntervalEngine.summarize(sRows, tNow - 86_400_000L);
  BatteryStatsParser.Report sysRep = new BatteryStatsParser.Report();
  sysRep.realtimeMs = 10 * 3_600_000.0;
  sysRep.screenOffMs = 6 * 3_600_000.0;
  sysRep.totalEstMah = 850.0;
  String cmpTxt = DiagnosticZipExporter.buildWindowComparisonText(sysRep, 12, s24);
  String cmpJson = DiagnosticZipExporter.buildWindowComparisonJson(sysRep, 12, s24);
  ok(cmpTxt.contains("--charged") && cmpTxt.contains("mAh") && cmpTxt.contains("pp/h")
     && cmpJson.contains("charge_reset_vs_rolling_24h"),
   "window comparison text and JSON explain --charged vs last 24h");

  // version_comparison.json
  List<VersionHistory.Boundary> vb = VersionHistory.recordIfChanged(Collections.emptyList(), 20L, "3.5.1-beta", tNow - 3600_000L);
  String vJson = DiagnosticZipExporter.buildVersionComparisonJson(VersionHistory.compareByVersion(sRows, vb));
  ok(vJson.contains("\"historyPreserved\": true") && vJson.contains("\"crossingExcludedIntervals\": 1"),
   "version_comparison.json reports boundary-crossing exclusion");

  System.out.println("Phase35AndroidTest OK (" + passed + " checks)");
 }
}
