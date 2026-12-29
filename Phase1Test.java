package eg.kareem.pulse;

/**
 * Pure Java regression tests for Phase 1 Stability & Data Integrity fixes
 * (BUG-03, BUG-04, BUG-05). Runs in both English and Arabic via SuiteRunner.
 */
public class Phase1Test {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  testExpiresAtZeroAllowed();
  testExplanationProseNotFalsePositive();
  testUnsafeStructuralJsonStillRejected();
  testPreviewIncludesAllFields();
  System.out.println("Phase1Test OK (" + passed + " checks)");
 }

 private static void testExpiresAtZeroAllowed() {
  String noExpiry = "{\"schema_version\":2,\"mode\":10,\"expires_at_ms\":0}";
  ok(Schema.valid(noExpiry, false), "Schema allows expires_at_ms: 0");
  ChatGptBridge.Recommendation rec = ChatGptBridge.parseAndValidate(noExpiry);
  ok(rec.valid && rec.expiresAtMs != null && rec.expiresAtMs == 0L,
   "ChatGptBridge accepts expires_at_ms: 0 as no expiry");

  String badShort = "{\"mode\":10,\"expires_at_ms\":12345}";
  ok(!Schema.valid(badShort, false) && !ChatGptBridge.parseAndValidate(badShort).valid,
   "Non-zero non-13-digit expires_at_ms still rejected");

  long future = System.currentTimeMillis() + 3600_000L;
  String validFuture = "{\"mode\":10,\"expires_at_ms\":" + future + "}";
  ok(ChatGptBridge.parseAndValidate(validFuture).valid, "Future 13-digit expires_at_ms accepted");

  long past = System.currentTimeMillis() - 3600_000L;
  String expired = "{\"mode\":10,\"expires_at_ms\":" + past + "}";
  ok(!ChatGptBridge.parseAndValidate(expired).valid, "Expired 13-digit expires_at_ms rejected");
 }

 private static void testExplanationProseNotFalsePositive() {
  String prose = "{\"schema_version\":2,\"mode\":10,\"explanation\":\"Avoid su commands, never run rm -rf or setprop scripts, use shell sparingly, exec no cmd\",\"auto_mode_lock\":true}";
  ChatGptBridge.Recommendation r = ChatGptBridge.parseAndValidate(prose);
  ok(r.valid, "Harmless prose mentioning command words in explanation is accepted: " + r.error);
  ok(r.mode != null && r.mode == 10 && Boolean.TRUE.equals(r.autoModeLock),
   "Sibling keys around explanation are preserved");
  ok(r.explanation.contains("Avoid su commands"), "Explanation text retained verbatim");
 }

 private static void testUnsafeStructuralJsonStillRejected() {
  String[] bad = {
   "{\"mode\":10,\"cmd\":\"pm uninstall com.whatsapp\"}",
   "{\"mode\":10,\"command\":\"setprop foo bar\"}",
   "{\"mode\":10,\"shell\":\"id\"}",
   "{\"mode\":10,\"exec\":\"su -c ls\"}",
   "{\"mode\":10,\"script\":\"rm -rf /\"}",
   "{\"mode\":10,\"app_recommendations\":{\"com.example.a\":\"shell\"}}"
  };
  for (String json : bad) {
   ok(!ChatGptBridge.parseAndValidate(json).valid, "Rejected unsafe JSON: " + json);
  }
 }

 private static void testPreviewIncludesAllFields() {
  long future = System.currentTimeMillis() + 7200_000L;
  String full = "{"
   + "\"schema_version\":2,"
   + "\"mode\":11,"
   + "\"autopilot_level\":2,"
   + "\"budget_target_pct\":25,"
   + "\"budget_charge_hour\":23,"
   + "\"predictive_peak\":true,"
   + "\"alerts_enabled\":false,"
   + "\"auto_mode_enabled\":true,"
   + "\"auto_mode_lock\":false,"
   + "\"exp_auto_advance\":true,"
   + "\"timeout_tier1_ms\":30000,"
   + "\"timeout_tier2_ms\":15000,"
   + "\"wifi_scan_off\":true,"
   + "\"ble_scan_off\":false,"
   + "\"mobile_data_idle_off\":true,"
   + "\"expires_at_ms\":" + future + ","
   + "\"explanation\":\"Balanced plan\","
   + "\"app_recommendations\":{\"com.example.app\":\"rare\",\"com.android.systemui\":\"restricted\"}"
   + "}";
  ChatGptBridge.Recommendation r = ChatGptBridge.parseAndValidate(full);
  ok(r.valid, "Full v2 payload valid");
  String preview = ChatGptBridge.previewAr(r);
  ok(preview.contains("23:00"), "preview includes budget_charge_hour");
  ok(preview.contains("auto_mode_enabled: true"), "preview includes auto_mode_enabled");
  ok(preview.contains("exp_auto_advance: true"), "preview includes exp_auto_advance");
  ok(preview.contains("timeout_tier1_ms: 30000 ms"), "preview includes timeout_tier1_ms");
  ok(preview.contains("timeout_tier2_ms: 15000 ms"), "preview includes timeout_tier2_ms");
  ok(preview.contains("expires_at_ms: " + future), "preview includes expires_at_ms");
  ok(preview.contains("protected:com.android.systemui"), "preview shows ignored protected pkg");

  ChatGptBridge.Recommendation noExp = ChatGptBridge.parseAndValidate("{\"mode\":10,\"expires_at_ms\":0}");
  String noExpPreview = ChatGptBridge.previewAr(noExp);
  ok(noExpPreview.contains("expires_at_ms:") && noExpPreview.contains(Lang.pick("no expiry (0)", "بدون انتهاء (0)")),
   "preview displays no-expiry label for expires_at_ms: 0");
 }
}
