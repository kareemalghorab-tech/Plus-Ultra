package eg.kareem.pulse;

import android.content.*;
import android.os.Build;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

/**
 * One-button on-device Diagnostic ZIP exporter (Section 29).
 * Generates structured PulseK-Diagnostics/ archive directly on the phone via SAF.
 * Supports Privacy-Friendly (redacted app names) and Full Developer modes.
 * Never includes credentials, tokens, message contents, or personal files.
 */
class DiagnosticZipExporter {
 static final int MAX_IN_MEMORY_ZIP_BYTES = 16 * 1024 * 1024;
 private static final int STREAM_BUFFER_BYTES = 8192;

 private static final class CountingOutputStream extends FilterOutputStream {
  long count;
  CountingOutputStream(OutputStream out) { super(out); }
  public void write(int b) throws IOException { out.write(b); count++; }
  public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); count += len; }
 }

 private static final class BoundedByteArrayOutputStream extends ByteArrayOutputStream {
  private final int limit;
  BoundedByteArrayOutputStream(int limit) { this.limit = limit; }
  public synchronized void write(int b) {
   if (count + 1 > limit) throw new IllegalStateException("ZIP exceeds in-memory limit");
   super.write(b);
  }
  public synchronized void write(byte[] b, int off, int len) {
   if (len > limit - count) throw new IllegalStateException("ZIP exceeds in-memory limit");
   super.write(b, off, len);
  }
 }

 /** Pure-Java decision helper: avoid re-running dumpsys batterystats when cached data suffices. */
 static boolean shouldFetchBatteryStats(boolean needRawDump, boolean hasCachedReport, boolean hasPrivilege) {
  if (!hasPrivilege) return false;
  return needRawDump || !hasCachedReport;
 }

 /** Pure-Java helper: builds settings.json with redaction in privacy mode. */
 static String buildSettingsJson(Collection<SettingsOwnership.Entry> entries, boolean privacyRedact) {
  StringBuilder stJson = new StringBuilder("[\n");
  if (entries != null) {
   int oi = 0;
   for (SettingsOwnership.Entry e : entries) {
    if (e == null) continue;
    if (oi > 0) stJson.append(",\n");
    String key = privacyRedact ? ("setting_" + oi) : escJson(e.key);
    String orig = privacyRedact ? "redacted" : escJson(e.origValue);
    String last = privacyRedact ? "redacted" : escJson(e.lastApplied);
    stJson.append("  {\"key\":\"").append(key).append("\",\"mode\":\"").append(escJson(e.mode))
      .append("\",\"orig\":\"").append(orig).append("\",\"last\":\"").append(last)
      .append("\",\"restored\":").append(e.restored).append("}");
    oi++;
   }
  }
  stJson.append("\n]\n");
  return stJson.toString();
 }

 /** Pure-Java invariant: blocks raw/unredacted entries in privacy mode. */
 static boolean isPrivacyEntryAllowed(String entryPath) {
  if (entryPath == null) return false;
  if (entryPath.contains("/raw/") || entryPath.startsWith("raw/")) return false;
  if (entryPath.endsWith("/developer.txt") || entryPath.equals("developer.txt")) return false;
  if (entryPath.endsWith("/measurements.json") || entryPath.equals("measurements.json")) return false;
  return true;
 }

 /** Pure-Java helper: builds app_consumption.json with redaction in privacy mode. */
 static String buildAppsJson(BatteryStatsParser.Report bs, boolean privacyRedact) {
  StringBuilder appsJson = new StringBuilder("[\n");
  if (bs != null) {
   for (int i = 0; i < Math.min(20, bs.topApps.size()); i++) {
    BatteryStatsParser.AppDrain a = bs.topApps.get(i);
    if (i > 0) appsJson.append(",\n");
    String lbl = privacyRedact ? ("app_" + (i + 1)) : a.label;
    appsJson.append(String.format(Locale.US,
     "  {\"uid\":\"%s\",\"label\":\"%s\",\"mah\":%s,\"shared\":%s,\"restrictable\":%s,\"wlMin\":%.1f,\"alarms\":%d}",
     privacyRedact ? "hidden" : escJson(a.uid), escJson(lbl), a.mah > 0 ? String.format(Locale.US, "%.2f", a.mah) : "null", a.sharedUid, a.restrictable, a.wakelockMs / 60000.0, a.alarmWakeups));
   }
  }
  appsJson.append("\n]\n");
  return appsJson.toString();
 }

 /** Pure-Java helper: builds wakelocks.json with redaction in privacy mode. */
 static String buildWakelocksJson(WakelockEngine.Report wl, boolean privacyRedact) {
  StringBuilder wlJson = new StringBuilder("{\"partial\":[\n");
  if (wl != null) {
   for (int i = 0; i < wl.topPartial.size(); i++) {
    WakelockEngine.RankedEntry w = wl.topPartial.get(i);
    if (i > 0) wlJson.append(",\n");
    wlJson.append(String.format(Locale.US, "  {\"name\":\"%s\",\"min\":%.1f,\"count\":%d,\"tag\":\"%s\"}",
     privacyRedact ? "lock_" + i : escJson(w.name), w.totalMs / 60000.0, w.count, privacyRedact ? "hidden" : escJson(w.tag)));
   }
  }
  wlJson.append("\n]}\n");
  return wlJson.toString();
 }

 /** Pure-Java helper: builds optimizer_actions.json with redaction in privacy mode. */
 static String buildOptimizerActionsJson(String diagLog, boolean privacyRedact) {
  return "{\"diagLog\":\"" + (privacyRedact ? "redacted" : escJson(diagLog)) + "\"}\n";
 }

 /** Pure-Java helper: builds network.json without signal strength/RSSI identifiers in privacy mode. */
 static String buildNetworkJson(String networkLabel, int wifiMin, int cellMin, boolean privacyRedact) {
  String current = networkLabel == null ? "unknown" : networkLabel;
  if (privacyRedact) {
   String lower = current.toLowerCase(Locale.US);
   if (lower.startsWith("wi-fi") || lower.contains("wifi")) current = "Wi-Fi";
   else if (lower.contains("mobile") || lower.contains("بيانات")) current = "Cellular";
   else if (lower.contains("offline") || lower.contains("بدون")) current = "Offline";
   else current = "unknown";
  }
  return "{\"current\":\"" + escJson(current) + "\",\"wifiMin\":" + wifiMin + ",\"cellMin\":" + cellMin + "}\n";
 }

 /** Pure-Java helper: builds device.json, redacting firmware build string in privacy mode. */
 static String buildDeviceJson(String appVersion, long versionCode, String manufacturer, String model,
                               String androidRel, int sdk, String buildDisplay, boolean privacyRedact) {
  return "{\n  \"appVersion\": \"" + escJson(appVersion) + "\",\n"
   + "  \"versionCode\": " + versionCode + ",\n"
   + "  \"manufacturer\": \"" + escJson(manufacturer) + "\",\n"
   + "  \"model\": \"" + escJson(model) + "\",\n"
   + "  \"android\": \"" + escJson(androidRel) + "\",\n"
   + "  \"sdk\": " + sdk + ",\n"
   + "  \"build\": \"" + (privacyRedact ? "redacted" : escJson(buildDisplay)) + "\",\n"
   + "  \"privacyRedacted\": " + privacyRedact + "\n}\n";
 }

 /** Compatibility wrapper with bounded memory cap; prefer writeZip(OutputStream) for SAF exports. */
 static byte[] buildZip(Context c, boolean includeRawDumps, boolean privacyRedactApps,
                        BatteryInfo.Snapshot snap, BatteryStatsParser.Report bs, List<Model.Point> rows) throws IOException {
  BoundedByteArrayOutputStream bos = new BoundedByteArrayOutputStream(MAX_IN_MEMORY_ZIP_BYTES);
  try {
   writeZip(c, bos, includeRawDumps, privacyRedactApps, snap, bs, rows);
  } catch (IllegalStateException ex) {
   throw new IOException("Diagnostic archive exceeds bounded memory limit; use streaming writeZip()", ex);
  }
  return bos.toByteArray();
 }

 /**
  * Streams the diagnostic ZIP directly to {@code out} with bounded memory.
  * Returns the total compressed byte count written.
  */
 static long writeZip(Context c, OutputStream out, boolean includeRawDumps, boolean privacyRedactApps,
                      BatteryInfo.Snapshot snap, BatteryStatsParser.Report bs, List<Model.Point> rows) throws IOException {
  boolean hasPriv = ShizukuBridge.hasShizukuPermission(c) || ShizukuBridge.hasDumpPermission(c);
  boolean needRawDump = includeRawDumps && !privacyRedactApps && hasPriv;
  boolean hasCached = bs != null && bs.hasData();
  ShizukuBridge.CmdResult fresh = null;
  if (shouldFetchBatteryStats(needRawDump, hasCached, hasPriv)) {
   fresh = ShizukuBridge.exec(c, new String[]{"dumpsys", "batterystats", "--charged"}, true);
   bs = fresh.ok ? BatteryStatsParser.parse(fresh.output, c.getPackageName()) : bs;
  }

  CountingOutputStream counter = new CountingOutputStream(new BufferedOutputStream(out, STREAM_BUFFER_BYTES));
  try (ZipOutputStream zos = new ZipOutputStream(counter)) {
   put(zos, privacyRedactApps, "PulseK-Diagnostics/device.json",
    buildDeviceJson(AppVersion.name(c), AppVersion.code(c), Build.MANUFACTURER, Build.MODEL,
     Build.VERSION.RELEASE, Build.VERSION.SDK_INT, Build.DISPLAY, privacyRedactApps));

   put(zos, privacyRedactApps, "PulseK-Diagnostics/permissions.json",
    "{\n  \"WRITE_SETTINGS\": " + TipsEngine.hasWriteSettings(c) + ",\n"
    + "  \"WRITE_SECURE_SETTINGS\": " + TipsEngine.hasWriteSecure(c) + ",\n"
    + "  \"DUMP\": " + ShizukuBridge.hasDumpPermission(c) + ",\n"
    + "  \"USAGE_STATS\": " + TipsEngine.hasUsageStats(c) + ",\n"
    + "  \"POST_NOTIFICATIONS\": " + TipsEngine.hasNotifications(c) + ",\n"
    + "  \"shizukuAlive\": " + ShizukuBridge.isAlive() + ",\n"
    + "  \"shizukuPerm\": " + ShizukuBridge.hasShizukuPermission(c) + ",\n"
    + "  \"shizukuApi\": " + ShizukuBridge.serverVersion() + ",\n"
    + "  \"shizukuUid\": " + ShizukuBridge.serverUid() + "\n}\n");

   IntervalEngine.Summary s24 = IntervalEngine.summarize(rows, System.currentTimeMillis() - 86400000L);
   put(zos, privacyRedactApps, "PulseK-Diagnostics/battery_summary.json",
    String.format(Locale.US,
     "{\n  \"level\": %d,\n  \"tempC\": %s,\n  \"voltageMv\": %d,\n  \"cycleCount\": %s,\n"
     + "  \"samples24h\": %d,\n  \"allPctHr\": %.2f,\n  \"screenOnPctHr\": %.2f,\n  \"screenOffPctHr\": %.2f,\n  \"mixedPctHr\": %.2f,\n  \"mode\": %d\n}\n",
     snap != null ? snap.level : -1,
     (snap != null && Double.isFinite(snap.tempC)) ? String.format(Locale.US, "%.1f", snap.tempC) : "null",
     snap != null ? snap.voltageMv : -1,
     (snap != null && snap.cycleCount > 0) ? String.valueOf(snap.cycleCount) : "\"unavailable\"",
     s24.totalSamples, s24.allRate, s24.screenOnRate, s24.screenOffRate, s24.mixedRate,
     Saver.activeMode(c)));

   put(zos, privacyRedactApps, "PulseK-Diagnostics/app_consumption.json", buildAppsJson(bs, privacyRedactApps));

   WakelockEngine.Report wl = WakelockEngine.analyze(bs);
   put(zos, privacyRedactApps, "PulseK-Diagnostics/wakelocks.json", buildWakelocksJson(wl, privacyRedactApps));

   put(zos, privacyRedactApps, "PulseK-Diagnostics/alarms.json", "{\"totalWakeupAlarms\":" + wl.totalWakeups + "}\n");
   put(zos, privacyRedactApps, "PulseK-Diagnostics/network.json",
    buildNetworkJson(snap != null ? snap.networkLabel() : "unknown", s24.wifiMin, s24.cellMin, privacyRedactApps));

   IdleAnalyzer.IdleReport idr = IdleAnalyzer.analyze(bs, wl.totalWakeups);
   put(zos, privacyRedactApps, "PulseK-Diagnostics/system_window.json", bs == null ? "null\n" : String.format(Locale.US,
    "{\"window\":\"batterystats --charged\",\"durationMs\":%.0f,\"screenOffMs\":%.0f,\"offSleepPct\":%s,\"offPctHr\":%s,\"computedMah\":%s,\"wifiMah\":%s,\"mobileRadioMah\":%s}\n",
    bs.realtimeMs, bs.screenOffMs, value(idr.screenOffSleepPct), value(bs.screenOffDrainPerHr), value(bs.totalEstMah), value(bs.wifiMah), value(bs.cellStandbyMah)));
   put(zos, privacyRedactApps, "PulseK-Diagnostics/sleep.json",
    String.format(Locale.US, "{\"deepSleepPct\":%.1f,\"verdict\":\"%s\",\"summary\":\"%s\"}\n",
     idr.deepSleepPct, escJson(idr.verdict), escJson(idr.summaryAr)));

   put(zos, privacyRedactApps, "PulseK-Diagnostics/temperature.json",
    "{\"tempC\":" + (snap != null && Double.isFinite(snap.tempC) ? snap.tempC : "null")
    + ",\"thermalStatus\":" + (snap != null ? snap.thermalStatus : -1) + "}\n");

   put(zos, privacyRedactApps, "PulseK-Diagnostics/optimizer_actions.json",
    buildOptimizerActionsJson(DiagLog.read(c), privacyRedactApps));

   put(zos, privacyRedactApps, "PulseK-Diagnostics/experiments.json", "{\"count\":" + ExperimentStore.loadAll(c).size() + "}\n");
   put(zos, privacyRedactApps, "PulseK-Diagnostics/ai_predictions.json",
    "{\"autopilotLevel\":" + Main.prefs(c).getInt("autopilot_level", 1) + ",\"emergencyStop\":" + Main.prefs(c).getBoolean("autopilot_stop", false) + "}\n");

   if (includeRawDumps && !privacyRedactApps) {
    put(zos, false, "PulseK-Diagnostics/measurements.json", DataCodec.toJson(rows));
    put(zos, false, "PulseK-Diagnostics/developer.txt", DiagLog.buildFullReport(c, snap, bs, ""));
   }
   Map<String, SettingsOwnership.Entry> own = Store.get(c).loadOwnership();
   put(zos, privacyRedactApps, "PulseK-Diagnostics/settings.json", buildSettingsJson(own.values(), privacyRedactApps));

   if (needRawDump) {
    // Reuse the single fresh batterystats capture rather than running dumpsys twice.
    String rawBs = (fresh != null && fresh.ok) ? fresh.output : "UNAVAILABLE";
    put(zos, false, "PulseK-Diagnostics/raw/batterystats.txt", rawBs);
    fresh = null; // allow GC before fetching remaining raw dumps
    addCmd(zos, c, "PulseK-Diagnostics/raw/batterystats_checkin.txt", new String[]{"dumpsys", "batterystats", "--charged", "--checkin"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/battery.txt", new String[]{"dumpsys", "battery"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/power.txt", new String[]{"dumpsys", "power"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/deviceidle.txt", new String[]{"dumpsys", "deviceidle"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/alarm.txt", new String[]{"dumpsys", "alarm"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/jobscheduler.txt", new String[]{"dumpsys", "jobscheduler"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/packages.txt", new String[]{"pm", "list", "packages", "-U"}, false);
   }
   zos.finish();
  }
  return counter.count;
 }

 private static void addCmd(ZipOutputStream zos, Context c, String path, String[] cmd, boolean allowDump) throws IOException {
  ShizukuBridge.CmdResult r = ShizukuBridge.exec(c, cmd, allowDump);
  String content = r.ok ? r.output : ("UNAVAILABLE (source=" + r.source + ", rc=" + r.exitCode + ", err=" + r.error + ")\n");
  put(zos, false, path, content);
 }

 private static void put(ZipOutputStream zos, boolean privacyMode, String name, String content) throws IOException {
  if (privacyMode && !isPrivacyEntryAllowed(name)) {
   throw new IOException("Privacy policy blocked archive entry: " + name);
  }
  zos.putNextEntry(new ZipEntry(name));
  if (content != null && !content.isEmpty()) {
   zos.write(content.getBytes(StandardCharsets.UTF_8));
  }
  zos.closeEntry();
 }

 private static String value(double x) { return x < 0 || !Double.isFinite(x) ? "null" : String.format(Locale.US, "%.3f", x); }

 static String escJson(String s) {
  if (s == null) return "";
  StringBuilder sb = new StringBuilder(s.length() + 8);
  for (int i = 0; i < s.length(); i++) {
   char ch = s.charAt(i);
   if (ch == '\\') sb.append("\\\\");
   else if (ch == '"') sb.append("\\\"");
   else if (ch == '\n') sb.append("\\n");
   else if (ch == '\r') sb.append("\\r");
   else if (ch == '\t') sb.append("\\t");
   else if (ch < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) ch));
   else sb.append(ch);
  }
  return sb.toString();
 }
}
