package eg.kareem.pulse;

import java.util.*;

/**
 * Android-classpath regression checks for Plus Ultra 3.4A DiagnosticZipExporter helpers.
 */
public class Phase34AAndroidTest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  passed = 0;

  // 1) Shared UID 1000 & overlap JSON metadata + privacy redaction
  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 50 * 60_000L;
  bs.realtimeMs = 50 * 60_000L;
  bs.uidToPkg.put("1000", "com.android.settings");
  bs.uidToPkgs.put("1000", Arrays.asList("com.android.settings", "android"));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("1000", "PowerLockA", 40 * 60_000L, 4, false));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("1000", "PowerLockB", 65 * 60_000L, 2, false));

  WakelockEngine.Report wl = WakelockEngine.analyze(bs);
  String fullWl = DiagnosticZipExporter.buildWakelocksJson(wl, false, "historical");
  ok(fullWl.contains("\"window\":\"batterystats --charged\""), "wakelocks.json labels --charged window");
  ok(fullWl.contains("\"freshness\":\"historical\""), "wakelocks.json includes freshness");
  ok(fullWl.contains("\"overlapPossible\":true"), "wakelocks.json flags overlapPossible");
  ok(fullWl.contains("\"cappedToWindow\":true"), "wakelocks.json flags cappedToWindow");
  ok(fullWl.contains("\"isSystem\":true"), "wakelocks.json flags system owner");
  ok(!fullWl.contains("com.android.settings"), "full wakelocks.json never blames com.android.settings for UID 1000");

  String privWl = DiagnosticZipExporter.buildWakelocksJson(wl, true, "historical");
  ok(!privWl.contains("PowerLockA") && !privWl.contains("PowerLockB"), "privacy wakelocks.json redacts lock names");
  ok(privWl.contains("lock_0") && privWl.contains("\"hidden\""), "privacy wakelocks.json keeps redacted placeholders");
  ok(privWl.contains("\"system\"") || privWl.contains("\"shared_group\""), "privacy wakelocks.json redacts owner safely");

  // 2) battery_summary.json separates last_24h_samples with coverage and freshness
  IntervalEngine.Summary s24 = new IntervalEngine.Summary(
   10, 600, 2.2, 7.5, 100, 1.0, 400, 3.0, 100, 2.0, 500, 3.0, 100, 1.0, 6, -1, 0.05, "medium"
  );
  String bsJson = DiagnosticZipExporter.buildBatterySummaryJson(72, 31.2, 4020, 45, s24, PowerMode.SMART_AI, "current");
  ok(bsJson.contains("\"window\": \"last_24h_samples\""), "battery_summary.json labels last_24h_samples");
  ok(bsJson.contains("\"freshness\": \"current\""), "battery_summary.json includes freshness");
  ok(bsJson.contains("\"coverageMin\": 600"), "battery_summary.json includes coverageMin");
  ok(bsJson.contains("\"screenOffMin\": 400"), "battery_summary.json includes screenOffMin");

  // 3) sleep.json separates overall (60%) vs screen-off (88%) with idleWarning=false
  BatteryStatsParser.Report r = new BatteryStatsParser.Report();
  r.timeOnBatteryMs = 10 * 3600_000L;
  r.realtimeMs = 10 * 3600_000L;
  r.uptimeMs = 4 * 3600_000L;
  r.screenOffMs = 5 * 3600_000L;
  r.screenOffAwakeMs = 36 * 60_000L;
  IdleAnalyzer.IdleReport idr = IdleAnalyzer.analyze(r, 10);
  String sleepJson = DiagnosticZipExporter.buildSleepJson(idr, "current");
  ok(sleepJson.contains("\"overallDeepSleepPct\":60.000"), "sleep.json includes overallDeepSleepPct 60.000");
  ok(sleepJson.contains("\"screenOffSleepPct\":88.000"), "sleep.json includes screenOffSleepPct 88.000");
  ok(sleepJson.contains("\"screenOffAdequate\":true"), "sleep.json includes screenOffAdequate true");
  ok(sleepJson.contains("\"idleWarning\":false"), "sleep.json sets idleWarning false for 60% overall vs 88% off");

  // 4) privacy-safe ai_predictions.json (3.4C)
  ForecastEngine.CalibratedUncertainty cal = ForecastEngine.calibrateFromStrictlyPrior(
   1_800_000_000_000L, "screen_off", "wifi", 1.2, Collections.emptyList());
  ForecastEngine.LiveStats live = new ForecastEngine.LiveStats(4, 0.45, 0.55, 0.1, 0, -1);
  ForecastEngine.OutcomeCounts oc = new ForecastEngine.OutcomeCounts(5, 2, 1, 1, 1, 0, 1);
  String aiJson = DiagnosticZipExporter.buildAiPredictionsJson(1, false, true, s24, cal, live, oc, true);
  ok(aiJson.contains("\"manualNavGuardActive\": true"), "ai_predictions.json includes nav guard state");
  ok(aiJson.contains("\"privacyRedacted\": true"), "ai_predictions.json marks privacyRedacted");
  ok(aiJson.contains("\"intervals\": 10") && aiJson.contains("\"screenOffMin\": 400"), "ai_predictions.json includes coverage");
  ok(aiJson.contains("\"status\": \"insufficient\""), "ai_predictions.json reports cold-start insufficient honestly");
  ok(aiJson.contains("\"kept\": 1") && aiJson.contains("\"rolledBack\": 1") && aiJson.contains("\"undo\": 1"),
   "ai_predictions.json includes aggregated action outcomes");
  ok(aiJson.contains("\"savingsClaim\": \"none_without_device_validation\""),
   "ai_predictions.json makes no unsupported savings claim");
  ok(!aiJson.contains("com."), "privacy ai_predictions.json leaks zero package names");

  // 5) Version bump & SQLite v9 compatibility
  ok(AppVersion.name(null) != null && AppVersion.name(null).contains("-beta"), "AppVersion fallback name is beta series");
  ok(AppVersion.code(null) >= 18L, "AppVersion fallback code is >= 18");
  ok(Store.DB_VERSION == 9, "SQLite schema compatibility stays v9");

  System.out.println("Phase34AAndroidTest passed " + passed + " checks");
 }
}
