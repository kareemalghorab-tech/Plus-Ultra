package eg.kareem.pulse;

/**
 * Android-helper verification suite for Phase 3E (compiled against out/classes + android.jar).
 */
public class Phase3EAndroidTest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  ok(Store.DB_VERSION == 9, "SQLite schema remains v9");
  ok(Store.MAX_AUTOPILOT_HISTORY == 200, "autopilot_actions bounded to 200 rows");
  ok(AppVersion.name(null) != null && !AppVersion.name(null).isEmpty(), "AppVersion fallback name non-empty");
  ok(AppVersion.code(null) >= 17L, "AppVersion fallback code >= 17");
  ok(AppVersion.label(null).equals("Plus Ultra " + AppVersion.name(null) + " (build " + AppVersion.code(null) + ")"),
   "AppVersion label format matches name and code");

  String k1 = FeedbackEngine.buildEventKey("com.example.heavy", 10200, 1000L, FeedbackEngine.ACTION_APPLY, "rare");
  String k2 = FeedbackEngine.buildEventKey("com.example.heavy", 10200, 1000L, FeedbackEngine.ACTION_APPLY, "rare");
  ok(k1.equals(k2) && k1.contains("10200"), "idempotent eventKey format stable");
  System.out.println("Phase3EAndroidTest OK (" + passed + " checks)");
 }
}
