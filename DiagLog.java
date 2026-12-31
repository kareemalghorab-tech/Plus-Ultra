package eg.kareem.pulse;

import android.content.*;
import android.os.Build;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Ring-buffer diagnostic log & dynamic developer report generator (v2.2).
 * Fixes stale hardcoded versions by reading PackageManager dynamically via AppVersion.
 */
class DiagLog {
 private static final String PREFS = "diag_log";
 private static final String KEY_ENTRIES = "entries";
 private static final int MAX_ENTRIES = 80;

 static synchronized void record(Context c, String source, String cmd, boolean ok, int exitCode, String note) {
  if (c == null) return;
  try {
   SharedPreferences sp = c.getSharedPreferences(PREFS, 0);
   String prev = sp.getString(KEY_ENTRIES, "");
   SimpleDateFormat f = new SimpleDateFormat("MM/dd HH:mm:ss", Locale.US);
   String line = f.format(new Date()) + " | " + source + " | " + (ok ? "OK" : "FAIL")
    + " (rc=" + exitCode + ") | " + sanitize(cmd, 90)
    + (note != null && !note.trim().isEmpty() ? (" | " + sanitize(note, 140)) : "");
   StringBuilder sb = new StringBuilder(line);
   if (!prev.isEmpty()) {
    String[] old = prev.split("\n");
    int keep = Math.min(MAX_ENTRIES - 1, old.length);
    for (int i = 0; i < keep; i++) {
     if (!old[i].trim().isEmpty()) sb.append('\n').append(old[i]);
    }
   }
   sp.edit().putString(KEY_ENTRIES, sb.toString()).apply();
  } catch (Exception ignored) {
  }
 }

 static String read(Context c) {
  if (c == null) return "";
  return c.getSharedPreferences(PREFS, 0).getString(KEY_ENTRIES, "");
 }

 static void clear(Context c) {
  if (c != null) c.getSharedPreferences(PREFS, 0).edit().clear().apply();
 }

 static int[] counts(Context c) {
  String raw = read(c);
  if (raw.isEmpty()) return new int[]{0, 0};
  int ok = 0, fail = 0;
  for (String line : raw.split("\n")) {
   if (line.contains(" | OK ")) ok++;
   else if (line.contains(" | FAIL ")) fail++;
  }
  return new int[]{ok, fail};
 }

 static String buildFullReport(Context c, BatteryInfo.Snapshot snap, BatteryStatsParser.Report bs, String rawBsHeader) {
  StringBuilder sb = new StringBuilder();
  sb.append("=== ").append(AppVersion.label(c)).append(" Diagnostic ===\n");
  sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
  sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
  sb.append("Build: ").append(Build.DISPLAY).append('\n');
  int mode = Saver.activeMode(c);
  sb.append("Mode: ").append(PowerMode.of(mode).label).append(" (id=").append(mode).append(')')
    .append(" | AutoMode: ").append(Main.prefs(c).getBoolean("auto_mode_enabled", false))
    .append(" | Locked: ").append(Main.prefs(c).getBoolean("auto_mode_lock", false)).append('\n');
  sb.append("Mode Reason: ").append(Saver.state(c).getString("reason", "—")).append('\n');

  sb.append("\n--- Permissions & Capabilities ---\n");
  sb.append("WRITE_SETTINGS: ").append(TipsEngine.hasWriteSettings(c)).append('\n');
  sb.append("WRITE_SECURE_SETTINGS: ").append(TipsEngine.hasWriteSecure(c)).append('\n');
  sb.append("DUMP: ").append(ShizukuBridge.hasDumpPermission(c)).append('\n');
  sb.append("USAGE_STATS: ").append(TipsEngine.hasUsageStats(c)).append('\n');
  sb.append("POST_NOTIFICATIONS: ").append(TipsEngine.hasNotifications(c)).append('\n');
  sb.append("Shizuku Installed: ").append(ShizukuBridge.isInstalled(c))
    .append(" | Alive: ").append(ShizukuBridge.isAlive())
    .append(" | Perm: ").append(ShizukuBridge.hasShizukuPermission(c))
    .append(" | API: ").append(ShizukuBridge.serverVersion())
    .append(" | UID: ").append(ShizukuBridge.serverUid()).append('\n');
  if (!ShizukuBridge.lastOkCmd().isEmpty()) {
   sb.append("Last OK Cmd: ").append(ShizukuBridge.lastOkCmd()).append('\n');
  }
  if (!ShizukuBridge.lastFailCmd().isEmpty()) {
   sb.append("Last FAIL Cmd: ").append(ShizukuBridge.lastFailCmd())
     .append(" (").append(ShizukuBridge.lastFailReason()).append(")\n");
  }

  if (snap != null) {
   sb.append("\n--- Live Battery ---\n");
   sb.append("Level: ").append(snap.level >= 0 ? (snap.level + "%") : "Unavailable")
     .append(" | Plugged: ").append(snap.isChargingOrFull())
     .append(" | Temp: ").append(Double.isFinite(snap.tempC) ? (snap.tempC + " C") : "Unavailable")
     .append(" | Voltage: ").append(snap.voltageMv > 0 ? (snap.voltageMv + " mV") : "Unavailable")
     .append(" | ChargeCounter: ").append(snap.chargeCounterUah > 0 ? (snap.chargeCounterUah + " uAh") : "Unavailable")
     .append(" | Cycles: ").append(snap.cycleCount > 0 ? String.valueOf(snap.cycleCount) : "Unavailable")
     .append(" | Thermal: ").append(snap.thermalStatus)
     .append(" | Net: ").append(snap.networkLabel()).append('\n');
  }

  if (bs != null && bs.hasData()) {
   IdleAnalyzer.IdleReport idr = IdleAnalyzer.analyze(bs, -1);
   long winMs = bs.timeOnBatteryMs > 0 ? (long) bs.timeOnBatteryMs : (long) bs.realtimeMs;
   String freshCode = BatteryStatsParser.freshnessCode(Saver.lastStatsWallMs(), System.currentTimeMillis(), EvidenceValidator.MAX_EVIDENCE_AGE_MS, false);
   sb.append("\n--- BatteryStats Summary (window=batterystats --charged, freshness=").append(freshCode).append(") ---\n");
   sb.append("OverallDeepSleep: ").append(bs.deepSleepPct >= 0 ? String.format(Locale.US, "%.1f%%", bs.deepSleepPct) : "Unavailable")
     .append(" | ScreenOffSleep: ").append(idr.screenOffSleepPct >= 0 ? String.format(Locale.US, "%.1f%% (%.0fm, adequate=%s)", idr.screenOffSleepPct, bs.screenOffMs / 60000.0, idr.screenOffAdequate) : "Unavailable")
     .append(" | IdleWarning: ").append(idr.idleWarning)
     .append(" | CPU Awake: ").append(bs.cpuAwakePct >= 0 ? String.format(Locale.US, "%.1f%%", bs.cpuAwakePct) : "Unavailable")
     .append(" | WeakSignal: ").append(bs.weakSignalPct >= 0 ? String.format(Locale.US, "%.1f%%", bs.weakSignalPct) : "Unavailable")
     .append(" | SelfMah: ").append(bs.pulseKSelfMah >= 0 ? String.format(Locale.US, "%.1f", bs.pulseKSelfMah) : "Unavailable")
     .append(" | SamsungASOC: ").append(bs.samsungHealthAsoc > 0 ? (bs.samsungHealthAsoc + "%") : "Unavailable").append('\n');
   sb.append(bs.totalEstMah>0?"Share of computed drain\n":"Share of listed UIDs only\n");
   sb.append("Top 10 Apps:\n");
   for (int i = 0; i < Math.min(10, bs.topApps.size()); i++) {
    BatteryStatsParser.AppDrain a = bs.topApps.get(i);
    long effWlMs = a.effectiveWakelockMs(winMs);
    String wlNote = a.wakelockOverlapPossible ? " (non-additive)" : "";
    sb.append(String.format(Locale.US, "  %d. %s: %s (share=%s, wl=%dm%s, fg=%dm)\n",
     i + 1, a.label, a.mah<0?"unknown":String.format(Locale.US,"%.1f mAh",a.mah), a.sharePct<0?"unknown":String.format(Locale.US,"%.1f%%",a.sharePct), Math.round(effWlMs / 60000.0), wlNote, Math.round(a.fgMs / 60000.0)));
   }
   sb.append("Top 10 Wakelocks (concurrent locks may overlap; bounded to window):\n");
   for (int i = 0; i < Math.min(10, bs.partialLocks.size()); i++) {
    BatteryStatsParser.WakelockEntry w = bs.partialLocks.get(i);
    long effDur = (winMs > 0 && w.durationMs > winMs) ? winMs : Math.max(0L, w.durationMs);
    String ownerLbl = BatteryStatsParser.resolveWakelockOwner(bs, w.owner);
    String sharedTag = BatteryStatsParser.isSharedOrSystemOwner(bs, w.owner) ? " [shared/system]" : "";
    sb.append(String.format(Locale.US, "  %d. %s (%s%s): %dm / %dx\n",
     i + 1, w.name, ownerLbl, sharedTag, Math.round(effDur / 60000.0), w.count));
   }
  }

  try {
   Map<String, SettingsOwnership.Entry> owned = Store.get(c).loadOwnership();
   if (!owned.isEmpty()) {
    sb.append("\n--- Managed Settings Ownership ---\n");
    for (SettingsOwnership.Entry e : owned.values()) {
     sb.append("  ").append(e.key).append(": mode=").append(e.mode)
       .append(", orig=").append(e.origValue).append(", last=").append(e.lastApplied)
       .append(", restored=").append(e.restored).append('\n');
    }
   }
  } catch (Exception ignored) {
  }

  if (rawBsHeader != null && !rawBsHeader.isEmpty()) {
   sb.append("\n--- BatteryStats Sample Lines ---\n").append(rawBsHeader).append('\n');
  }
  int[] cnt = counts(c);
  sb.append("\n--- Command Log (OK=").append(cnt[0]).append(", FAIL=").append(cnt[1]).append(") ---\n");
  String log = read(c);
  sb.append(log.isEmpty() ? "(empty)" : log);
  return sb.toString();
 }

 private static String sanitize(String s, int maxLen) {
  if (s == null) return "";
  String flat = s.replace('\n', ' ').replace('\r', ' ').trim();
  return flat.length() > maxLen ? flat.substring(0, maxLen) + "…" : flat;
 }
}
