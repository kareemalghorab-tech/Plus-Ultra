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
 static byte[] buildZip(Context c, boolean includeRawDumps, boolean privacyRedactApps,
                        BatteryInfo.Snapshot snap, BatteryStatsParser.Report bs, List<Model.Point> rows) throws IOException {
  ShizukuBridge.CmdResult fresh=ShizukuBridge.exec(c,new String[]{"dumpsys","batterystats","--charged"},true);
  bs=fresh.ok?BatteryStatsParser.parse(fresh.output,c.getPackageName()):null;
  ByteArrayOutputStream bos = new ByteArrayOutputStream();
  try (ZipOutputStream zos = new ZipOutputStream(bos)) {
   // JSON summaries
   put(zos, "PulseK-Diagnostics/device.json",
    "{\n  \"appVersion\": \"" + esc(AppVersion.name(c)) + "\",\n"
    + "  \"versionCode\": " + AppVersion.code(c) + ",\n"
    + "  \"manufacturer\": \"" + esc(Build.MANUFACTURER) + "\",\n"
    + "  \"model\": \"" + esc(Build.MODEL) + "\",\n"
    + "  \"android\": \"" + esc(Build.VERSION.RELEASE) + "\",\n"
    + "  \"sdk\": " + Build.VERSION.SDK_INT + ",\n"
    + "  \"build\": \"" + esc(Build.DISPLAY) + "\",\n"
    + "  \"privacyRedacted\": " + privacyRedactApps + "\n}\n");

   put(zos, "PulseK-Diagnostics/permissions.json",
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
   put(zos, "PulseK-Diagnostics/battery_summary.json",
    String.format(Locale.US,
     "{\n  \"level\": %d,\n  \"tempC\": %s,\n  \"voltageMv\": %d,\n  \"cycleCount\": %s,\n"
     + "  \"samples24h\": %d,\n  \"allPctHr\": %.2f,\n  \"screenOnPctHr\": %.2f,\n  \"screenOffPctHr\": %.2f,\n  \"mixedPctHr\": %.2f,\n  \"mode\": %d\n}\n",
     snap != null ? snap.level : -1,
     (snap != null && Double.isFinite(snap.tempC)) ? String.format(Locale.US, "%.1f", snap.tempC) : "null",
     snap != null ? snap.voltageMv : -1,
     (snap != null && snap.cycleCount > 0) ? String.valueOf(snap.cycleCount) : "\"unavailable\"",
     s24.totalSamples, s24.allRate, s24.screenOnRate, s24.screenOffRate, s24.mixedRate,
     Saver.activeMode(c)));

   StringBuilder appsJson = new StringBuilder("[\n");
   if (bs != null) {
    for (int i = 0; i < Math.min(20, bs.topApps.size()); i++) {
     BatteryStatsParser.AppDrain a = bs.topApps.get(i);
     if (i > 0) appsJson.append(",\n");
     String lbl = privacyRedactApps ? ("app_" + (i + 1)) : a.label;
     appsJson.append(String.format(Locale.US,
      "  {\"uid\":\"%s\",\"label\":\"%s\",\"mah\":%s,\"shared\":%s,\"restrictable\":%s,\"wlMin\":%.1f,\"alarms\":%d}",
      privacyRedactApps?"hidden":esc(a.uid), esc(lbl), a.mah>0?String.format(Locale.US,"%.2f",a.mah):"null", a.sharedUid, a.restrictable, a.wakelockMs / 60000.0, a.alarmWakeups));
    }
   }
   appsJson.append("\n]\n");
   put(zos, "PulseK-Diagnostics/app_consumption.json", appsJson.toString());

   WakelockEngine.Report wl = WakelockEngine.analyze(bs);
   StringBuilder wlJson = new StringBuilder("{\"partial\":[\n");
   for (int i = 0; i < wl.topPartial.size(); i++) {
    WakelockEngine.RankedEntry w = wl.topPartial.get(i);
    if (i > 0) wlJson.append(",\n");
    wlJson.append(String.format(Locale.US, "  {\"name\":\"%s\",\"min\":%.1f,\"count\":%d,\"tag\":\"%s\"}",
     privacyRedactApps?"lock_"+i:esc(w.name), w.totalMs / 60000.0, w.count, privacyRedactApps?"hidden":esc(w.tag)));
   }
   wlJson.append("\n]}\n");
   put(zos, "PulseK-Diagnostics/wakelocks.json", wlJson.toString());

   put(zos, "PulseK-Diagnostics/alarms.json", "{\"totalWakeupAlarms\":" + wl.totalWakeups + "}\n");
   put(zos, "PulseK-Diagnostics/network.json",
    "{\"current\":\"" + esc(snap != null ? snap.networkLabel() : "unknown") + "\",\"wifiMin\":" + s24.wifiMin + ",\"cellMin\":" + s24.cellMin + "}\n");

   IdleAnalyzer.IdleReport idr = IdleAnalyzer.analyze(bs, wl.totalWakeups);
   put(zos,"PulseK-Diagnostics/system_window.json",bs==null?"null":String.format(Locale.US,
    "{\"window\":\"batterystats --charged\",\"durationMs\":%.0f,\"screenOffMs\":%.0f,\"offSleepPct\":%s,\"offPctHr\":%s,\"computedMah\":%s,\"wifiMah\":%s,\"mobileRadioMah\":%s}",
    bs.realtimeMs,bs.screenOffMs,value(idr.screenOffSleepPct),value(bs.screenOffDrainPerHr),value(bs.totalEstMah),value(bs.wifiMah),value(bs.cellStandbyMah)));
   put(zos, "PulseK-Diagnostics/sleep.json",
    String.format(Locale.US, "{\"deepSleepPct\":%.1f,\"verdict\":\"%s\",\"summary\":\"%s\"}\n",
     idr.deepSleepPct, esc(idr.verdict), esc(idr.summaryAr)));

   put(zos, "PulseK-Diagnostics/temperature.json",
    "{\"tempC\":" + (snap != null && Double.isFinite(snap.tempC) ? snap.tempC : "null")
    + ",\"thermalStatus\":" + (snap != null ? snap.thermalStatus : -1) + "}\n");

   put(zos, "PulseK-Diagnostics/optimizer_actions.json",
    "{\"diagLog\":\"" + (privacyRedactApps?"redacted":esc(DiagLog.read(c))) + "\"}\n");

   put(zos, "PulseK-Diagnostics/experiments.json", "{\"count\":" + ExperimentStore.loadAll(c).size() + "}\n");
   put(zos, "PulseK-Diagnostics/ai_predictions.json",
    "{\"autopilotLevel\":" + Main.prefs(c).getInt("autopilot_level", 1) + ",\"emergencyStop\":" + Main.prefs(c).getBoolean("autopilot_stop", false) + "}\n");

   if(includeRawDumps&&!privacyRedactApps){
    put(zos,"PulseK-Diagnostics/measurements.json",DataCodec.toJson(rows));
    put(zos,"PulseK-Diagnostics/developer.txt",DiagLog.buildFullReport(c,snap,bs,""));
   }
   Map<String, SettingsOwnership.Entry> own = Store.get(c).loadOwnership();
   StringBuilder stJson = new StringBuilder("[\n");
   int oi = 0;
   for (SettingsOwnership.Entry e : own.values()) {
    if (oi++ > 0) stJson.append(",\n");
    stJson.append("  {\"key\":\"").append(esc(e.key)).append("\",\"mode\":\"").append(esc(e.mode))
      .append("\",\"orig\":\"").append(esc(e.origValue)).append("\",\"last\":\"").append(esc(e.lastApplied))
      .append("\",\"restored\":").append(e.restored).append("}");
   }
   stJson.append("\n]\n");
   put(zos, "PulseK-Diagnostics/settings.json", stJson.toString());

   if (includeRawDumps && !privacyRedactApps && (ShizukuBridge.hasShizukuPermission(c) || ShizukuBridge.hasDumpPermission(c))) {
    put(zos,"PulseK-Diagnostics/raw/batterystats.txt",fresh.ok?fresh.output:"UNAVAILABLE");
    addCmd(zos, c, "PulseK-Diagnostics/raw/batterystats_checkin.txt", new String[]{"dumpsys", "batterystats", "--charged", "--checkin"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/battery.txt", new String[]{"dumpsys", "battery"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/power.txt", new String[]{"dumpsys", "power"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/deviceidle.txt", new String[]{"dumpsys", "deviceidle"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/alarm.txt", new String[]{"dumpsys", "alarm"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/jobscheduler.txt", new String[]{"dumpsys", "jobscheduler"}, true);
    if (!privacyRedactApps) {
     addCmd(zos, c, "PulseK-Diagnostics/raw/packages.txt", new String[]{"pm", "list", "packages", "-U"}, false);
    }
   }
  }
  return bos.toByteArray();
 }

 private static void addCmd(ZipOutputStream zos, Context c, String path, String[] cmd, boolean allowDump) throws IOException {
  ShizukuBridge.CmdResult r = ShizukuBridge.exec(c, cmd, allowDump);
  String content = r.ok ? r.output : ("UNAVAILABLE (source=" + r.source + ", rc=" + r.exitCode + ", err=" + r.error + ")\n");
  put(zos, path, content);
 }

 private static void put(ZipOutputStream zos, String name, String content) throws IOException {
  zos.putNextEntry(new ZipEntry(name));
  zos.write((content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
  zos.closeEntry();
 }

 private static String value(double x){return x<0||!Double.isFinite(x)?"null":String.format(Locale.US,"%.3f",x);}
 private static String esc(String s) {
  if (s == null) return "";
  return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
 }
}
