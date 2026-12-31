package eg.kareem.pulse;

import java.util.*;

/**
 * Android-classpath verification suite for Plus Ultra 3.5A + 3.5E privacy-safe exports.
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
   true, "Possible post-update regression", true, "ok",
   Arrays.asList("wakelock", "energy"),
   Collections.singletonList("com.secret.app"), 3,
   "msg", "unc");

  SavingsCalculator.ActionImpactReport imp = new SavingsCalculator.ActionImpactReport(
   SavingsCalculator.IMPACT_MIXED, "moderate", "Medium confidence",
   6, 6, 300, 300, 300, 2,
   1, 2, 1, 3,
   2.5, 2.1, 0.4, 75.0, -1.0, "2 matched strata", "non-causal");

  String privJson = DiagnosticZipExporter.buildDrainEvidenceJson(f, imp, true);
  ok(privJson.contains("\"observationalOnly\": true"), "marks observationalOnly");
  ok(privJson.contains("\"causalClaim\": false"), "marks causalClaim false");
  ok(privJson.contains("\"privacyRedacted\": true"), "marks privacyRedacted true");
  ok(privJson.contains("\"status\":\"repeated_anomalous\""), "includes 3.5A status");
  ok(privJson.contains("\"postUpdateRegressionSuspected\":true"), "includes post-update flag");
  ok(privJson.contains("\"correlatedCandidateCount\":1"), "includes aggregate candidate count");
  ok(privJson.contains("\"excludedUnsafeCount\":3"), "includes excluded unsafe count");
  ok(!privJson.contains("com.secret.app"), "privacy drain_evidence.json leaks zero package names");
  ok(privJson.contains("\"outcome\":\"mixed\""), "includes mixed outcome");
  ok(privJson.contains("\"unit\":\"pp/h\""), "includes pp/h unit");
  ok(privJson.contains("\"selfDrainMah\":null"), "unmeasured self-drain emitted as null");
  ok(privJson.contains("\"rejectedDuplicate\":1") && privJson.contains("\"rejectedOverlap\":2"),
   "includes rejected dup/overlap counts");

  System.out.println("Phase35AndroidTest OK (" + passed + " checks)");
 }
}
