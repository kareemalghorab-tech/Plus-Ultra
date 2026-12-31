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

  System.out.println("Phase34AAndroidTest passed " + passed + " checks");
 }
}
