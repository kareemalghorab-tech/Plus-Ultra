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

  System.out.println("Phase35AndroidTest OK (" + passed + " checks)");
 }
}
