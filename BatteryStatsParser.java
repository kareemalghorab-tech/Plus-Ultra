package eg.kareem.pulse;

import java.util.*;
import java.util.regex.*;

/**
 * Pure Java BatteryStats Parser v3 (Phase 2.3 — Android 12–17 & Samsung One UI).
 * Supports both text dumps (`dumpsys batterystats --charged`) and `--checkin` CSV rows.
 * Uses UidResolver to prevent shared-UID misattribution (e.g. Samsung AASA +13 = 1661 mAh),
 * marks UID 0/system/isolated as non-restrictable, deduplicates identical entries,
 * distinguishes explicit UNKNOWN (-1) from zero, and supports scientific notation.
 */
class BatteryStatsParser {
 static final double UNKNOWN = -1.0;

 static class AppDrain {
  final String uid;
  final String label;
  double mah; // UNKNOWN (-1) when unavailable, never falsely reported as 0.0
  double fgMah = UNKNOWN; // Foreground mAh when explicitly reported in dump
  double bgMah = UNKNOWN; // Background mAh when explicitly reported in dump
  final boolean sharedUid;
  final boolean restrictable;
  final boolean isSystemUid;
  final int uidKind;
  final String attributionConfidence; // "high", "low", "none"
  final double attributionScore;      // 0.0..1.0 honest attribution quality score
  final String limitationNote;
  final List<String> packages;
  double sharePct = UNKNOWN;
  boolean backgroundEvidence = false;
  long fgMs = 0;
  long cpuMs = 0;
  long wakelockMs = 0;
  int wakelockCount = 0;
  int alarmWakeups = 0;
  int jobCount = 0;
  long sensorMs = 0;
  long gpsMs = 0;
  long mobileRadioMs = 0;

  AppDrain(String uid, String label, double mah) {
   this(uid, label, mah, false, true, "high", "", Collections.emptyList(), false, UidResolver.KIND_APP, mah > 0 ? 0.75 : 0.0);
  }

  AppDrain(String uid, String label, double mah, boolean sharedUid) {
   this(uid, label, mah, sharedUid, !sharedUid, sharedUid ? "low" : "high", "", Collections.emptyList(), false, UidResolver.KIND_APP, sharedUid ? 0.25 : (mah > 0 ? 0.75 : 0.0));
  }

  AppDrain(String uid, String label, double mah, boolean sharedUid, boolean restrictable,
           String attributionConfidence, String limitationNote, List<String> packages) {
   this(uid, label, mah, sharedUid, restrictable, attributionConfidence, limitationNote, packages, false, UidResolver.KIND_APP, "high".equals(attributionConfidence) ? 0.75 : ("low".equals(attributionConfidence) ? 0.25 : 0.0));
  }

  AppDrain(String uid, String label, double mah, boolean sharedUid, boolean restrictable,
           String attributionConfidence, String limitationNote, List<String> packages,
           boolean isSystemUid, int uidKind, double attributionScore) {
   this.uid = uid;
   this.label = label;
   this.mah = mah;
   this.sharedUid = sharedUid;
   this.restrictable = restrictable;
   this.attributionConfidence = attributionConfidence == null ? "none" : attributionConfidence;
   this.limitationNote = limitationNote == null ? "" : limitationNote;
   this.packages = packages == null ? Collections.emptyList() : packages;
   this.isSystemUid = isSystemUid;
   this.uidKind = uidKind;
   this.attributionScore = Math.max(0.0, Math.min(1.0, attributionScore));
  }
 }

 static class WakelockEntry {
  final String owner;
  final String name;
  final long durationMs;
  final int count;
  final boolean kernel;

  WakelockEntry(String owner, String name, long durationMs, int count, boolean kernel) {
   this.owner = owner;
   this.name = name;
   this.durationMs = durationMs;
   this.count = count;
   this.kernel = kernel;
  }
 }

 static class Report {
  String sourceFormat = "text"; // "text" or "checkin"
  String epoch="";
  double timeOnBatteryMs = 0;
  double realtimeMs = 0;
  double uptimeMs = 0;
  double screenOffMs = 0;
  double screenOffAwakeMs = -1;
  double dozeMs = 0;
  double screenOffDischargePct = -1;
  double screenOffDrainPerHr = -1;
  double deepSleepPct = -1;
  double cpuAwakePct = -1;
  double weakSignalPct = -1;
  double pulseKSelfMah = -1;
  double screenMah = -1;
  double cellStandbyMah = -1;
  double wifiMah = -1;
  double idleMah = -1;
  double cameraMah = -1;
  double audioMah = -1;
  double videoMah = -1;
  double totalEstMah = -1;
  double totalWifiScanMs = 0;
  double totalBleScanMs = 0;
  double totalMobileRadioMs = 0;
  int samsungHealthAsoc = -1;
  String firstUseDate = "";
  boolean truncated = false;
  boolean deltaVerified = false;
  boolean hasWakelockSection = false;
  final List<AppDrain> topApps = new ArrayList<>();
  final List<WakelockEntry> partialLocks = new ArrayList<>();
  final List<WakelockEntry> kernelLocks = new ArrayList<>();
  final Map<String, Integer> uidAlarms = new HashMap<>();
  final Map<String, String> uidToPkg = new HashMap<>();
  final Map<String, List<String>> uidToPkgs = new HashMap<>();

  boolean hasData() {
   return !topApps.isEmpty() || !partialLocks.isEmpty() || !kernelLocks.isEmpty() || timeOnBatteryMs > 0;
  }
 }

 static class DiffResult {
  final boolean resetDetected;
  final boolean epochVerified;
  final String resetReason;
  final double deltaTimeHrs;
  final double deltaSelfMah;
  final List<AppDrain> deltaApps = new ArrayList<>();
  final List<AppDrain> pairedApps=new ArrayList<>();

  DiffResult(boolean resetDetected, double deltaTimeHrs, double deltaSelfMah) {
   this(resetDetected, false, resetDetected ? "reset" : "", deltaTimeHrs, deltaSelfMah);
  }

  DiffResult(boolean resetDetected, boolean epochVerified, String resetReason, double deltaTimeHrs, double deltaSelfMah) {
   this.resetDetected = resetDetected;
   this.epochVerified = epochVerified;
   this.resetReason = resetReason == null ? "" : resetReason;
   this.deltaTimeHrs = deltaTimeHrs;
   this.deltaSelfMah = deltaSelfMah;
  }
 }

 private static final String NUM = "([\\d.,]+(?:[eE][+-]?\\d+)?)";
 private static final Pattern P_DUR_TOKEN = Pattern.compile("(?<![0-9-])(\\d+)(ms|d|h|m|s)");
 private static final Pattern P_UID_EST = Pattern.compile("^\\s*(?i:uid)\\s+(u\\d+[ais]\\d+|\\d+):\\s*" + NUM);
 private static final Pattern P_UID_FG_MAH = Pattern.compile("\\bfg:\\s*" + NUM);
 private static final Pattern P_UID_BG_MAH = Pattern.compile("\\bbg:\\s*" + NUM);
 private static final Pattern P_PARTIAL_WL = Pattern.compile("^\\s*Wake lock\\s+(u\\d+[ais]\\d+|\\d+)\\s+(.+?):\\s*([\\dhms]+(?:\\s+[\\dhms]+)*)\\s*\\((\\d+)\\s*times\\)");
 private static final Pattern P_KERNEL_WL = Pattern.compile("^\\s*Kernel Wake lock\\s+(.+?):\\s*([\\dhms]+(?:\\s+[\\dhms]+)*)\\s*\\((\\d+)\\s*times\\)");
 private static final Pattern P_TIME_ON_BAT = Pattern.compile("Time on battery:\\s*([\\ddhms\\s]+?)(?:\\([\\d.,]+%\\)\\s*)?realtime,\\s*([\\ddhms\\s]+?)(?:\\([\\d.,]+%\\)\\s*)?uptime");
 private static final Pattern P_SCREEN_OFF = Pattern.compile("Time on battery screen off:\\s*([\\ddhms\\s]+?)(?:\\([\\d.,]+%\\)\\s*)?realtime(?:,\\s*([\\ddhms\\s]+?)(?:\\([\\d.,]+%\\)\\s*)?uptime)?");
 private static final Pattern P_DOZE = Pattern.compile("Time on battery screen doze:\\s*([\\dhms\\s]+?)\\(");
 private static final Pattern P_OFF_DISCHARGE = Pattern.compile("Screen off discharge:\\s*" + NUM + "%");
 private static final Pattern P_UID_HEADER = Pattern.compile("^\\s*(u\\d+[ais]\\d+|\\d+):$");
 private static final Pattern P_PKG_LINE = Pattern.compile("^\\s*Apk\\s+([a-zA-Z0-9_.]+):");
 private static final Pattern P_WAKEUP_ALARM = Pattern.compile("^\\s*Wakeup alarm\\s+(.+?):\\s*(\\d+)\\s*times");
 private static final Pattern P_SIG_LINE = Pattern.compile("^\\s*(none|poor|moderate|good|great)\\s+([\\dhms\\s]+?)\\(" + NUM + "%\\)");
 private static final Pattern P_TOTAL_CPU = Pattern.compile("^\\s*Total cpu time:\\s*u=([\\dhms]+)\\s*s=([\\dhms]+)");
 private static final Pattern P_FG_ACT = Pattern.compile("^\\s*Foreground activities:\\s*([\\dhms]+(?:\\s+[\\dhms]+)*)");
 private static final Pattern P_JOB = Pattern.compile("^\\s*Job\\s+.+?:\\s*[\\dhms\\s]+\\((\\d+)\\s*times\\)");
 private static final Pattern P_SENSOR = Pattern.compile("^\\s*Sensor\\s+\\S+:\\s*([\\dhms]+(?:\\s+[\\dhms]+)*)");
 private static final Pattern P_GPS = Pattern.compile("^\\s*Sensor\\s+gps:\\s*([\\dhms]+(?:\\s+[\\dhms]+)*)");
 private static final Pattern P_MOBILE_ACTIVE = Pattern.compile("^\\s*Mobile radio active:\\s*([\\dhms]+(?:\\s+[\\dhms]+)*)");
 private static final Pattern P_WIFI_SCAN = Pattern.compile("Wifi scan:\\s*([\\dhms]+(?:\\s+[\\dhms]+)*)");
 private static final Pattern P_BLE_SCAN = Pattern.compile("Bluetooth scan:\\s*([\\dhms]+(?:\\s+[\\dhms]+)*)");
 private static final Pattern P_SAM_ASOC = Pattern.compile("mSavedBatteryAsoc:\\s*\\[?(\\d+)\\]?");
 private static final Pattern P_FIRST_USE = Pattern.compile("FirstUseDate:\\s*\\[?(\\d{8})\\]?");

 static long parseDurationMs(String s) {
  if (s == null || s.isEmpty()) return 0;
  long total = 0;
  Matcher m = P_DUR_TOKEN.matcher(s);
  while (m.find()) {
   if(m.group(1).length()>10)continue;long v = Long.parseLong(m.group(1));
   String u = m.group(2);
   if ("d".equals(u)) total += v * 86400000L;
   else if ("h".equals(u)) total += v * 3600000L;
   else if ("m".equals(u)) total += v * 60000L;
   else if ("s".equals(u)) total += v * 1000L;
   else if ("ms".equals(u)) total += v;
  }
  return total;
 }

 static Report parse(String raw, String selfPkg) {
  Report r = new Report();
  if (raw == null || raw.isEmpty()) return r;
  if (raw.length() >= 1950000) r.truncated = true;

  String[] lines = raw.split("\\r?\\n");
  // Auto-detect `--checkin` CSV format
  int checkinHits = 0;
  for (int i = 0; i < Math.min(25, lines.length); i++) {
   if (lines[i].startsWith("9,")) checkinHits++;
  }
  if (checkinHits >= 2) {
   return parseCheckin(lines, selfPkg, r);
  }

  boolean global=false;
  boolean inEstimated = false, inPartial = false, inKernel = false, inSignal = false;
  String curUidSection = null;
  double weakPctSum = 0;
  boolean sawSignal = false;
  Map<String, AppDrain> appMap = new LinkedHashMap<>();

  for (String line : lines) {
   String trimmed = line.trim();
   if (trimmed.isEmpty()) continue;
   if(trimmed.startsWith("Start clock time:"))r.epoch=trimmed.substring(17).trim();

   if (r.samsungHealthAsoc < 0 && trimmed.contains("mSavedBatteryAsoc")) {
    Matcher am = P_SAM_ASOC.matcher(trimmed);
    if (am.find()) r.samsungHealthAsoc = safeInt(am.group(1));
    continue;
   }
   if (r.firstUseDate.isEmpty() && trimmed.contains("FirstUseDate")) {
    Matcher fm = P_FIRST_USE.matcher(trimmed);
    if (fm.find()) r.firstUseDate = fm.group(1);
    continue;
   }
   if (trimmed.startsWith("Time on battery:")) {
    Matcher m = P_TIME_ON_BAT.matcher(trimmed);
    if (m.find()) {
     r.realtimeMs = parseDurationMs(m.group(1));
     r.uptimeMs = parseDurationMs(m.group(2));
     r.timeOnBatteryMs = r.realtimeMs;
    }
    continue;
   }
   if (trimmed.startsWith("Time on battery screen off:")) {
    Matcher m = P_SCREEN_OFF.matcher(trimmed);
    if (m.find()) {
     r.screenOffMs = parseDurationMs(m.group(1));
     if (m.group(2) != null) r.screenOffAwakeMs = parseDurationMs(m.group(2));
    }
    continue;
   }
   if (trimmed.startsWith("Time on battery screen doze:")) {
    Matcher m = P_DOZE.matcher(trimmed);
    if (m.find()) r.dozeMs = parseDurationMs(m.group(1));
    continue;
   }
   if(trimmed.startsWith("Amount discharged permil while screen off:")||trimmed.startsWith("Amount discharged while screen off:")){
    boolean permil=trimmed.contains("permil");
    double val=extractFirstNumberAfterColon(trimmed)/(permil?10.0:1.0);
    if(val>=0&&val<=100&&(permil||r.screenOffDischargePct<0))r.screenOffDischargePct=val;
    continue;
   }
   if (trimmed.startsWith("Screen off discharge:")) {
    Matcher m = P_OFF_DISCHARGE.matcher(trimmed);
    if (m.find()) r.screenOffDischargePct = safeDouble(m.group(1));
    continue;
   }

   if (trimmed.startsWith("Estimated power use (mAh)")) { global=false; inEstimated = true; inPartial = false; inKernel = false; inSignal = false; curUidSection = null; continue; }
   if (trimmed.startsWith("All partial wake locks:")) { r.hasWakelockSection = true; inPartial = true; inEstimated = false; inKernel = false; inSignal = false; curUidSection = null; continue; }
   if (trimmed.startsWith("All kernel wake locks:")) { inKernel = true; inEstimated = false; inPartial = false; inSignal = false; curUidSection = null; continue; }
   if (trimmed.startsWith("Signal strength time:")) { inSignal = true; inEstimated = false; inPartial = false; inKernel = false; continue; }
   if (trimmed.startsWith("All wakeup reasons:") || trimmed.startsWith("Per-PID Stats:") || trimmed.startsWith("CPU freqs:") || trimmed.startsWith("Statistics since last charge:")) {
    inEstimated = false; inPartial = false; inKernel = false; inSignal = false; continue;
   }
   Matcher uidHeaderEarly = P_UID_HEADER.matcher(line);
   if (uidHeaderEarly.matches()) {
    inEstimated = false; inPartial = false; inKernel = false; inSignal = false;
    curUidSection = uidHeaderEarly.group(1);
    continue;
   }

   if (inSignal) {
    Matcher m = P_SIG_LINE.matcher(line);
    if (m.find()) {
     String level = m.group(1);
     double pct = safeDouble(m.group(3));
     if (pct >= 0) {
      sawSignal = true;
      if ("none".equals(level) || "poor".equals(level)) weakPctSum += pct;
     }
    } else if (!line.startsWith(" ")) inSignal = false;
    continue;
   }

   if (inEstimated) {
    if(trimmed.startsWith("Per-app ")||trimmed.startsWith("Estimated power breakdown")){inEstimated=false;continue;}
    if(trimmed.equals("Global")) {global=true; continue;}
    if(trimmed.contains("Computed drain:")) {
     Matcher limit=Pattern.compile("Computed drain:\\s*([0-9.]+)").matcher(trimmed);
     if(limit.find()&&safeDouble(limit.group(1))>0) r.totalEstMah=safeDouble(limit.group(1));
    }
    if(trimmed.startsWith("(")||trimmed.regionMatches(true,0,"uid ",0,4))global=false;
    if(global) {
     if(trimmed.startsWith("screen:"))r.screenMah=extractFirstNumberAfterColon(trimmed);
     if(trimmed.startsWith("wifi:"))r.wifiMah=extractFirstNumberAfterColon(trimmed);
     if(trimmed.startsWith("mobile_radio:"))r.cellStandbyMah=extractFirstNumberAfterColon(trimmed);
    }
    if(trimmed.contains("rx=")||trimmed.contains("tx=")||trimmed.contains("packet")||trimmed.contains("bytes")||trimmed.contains(" over "))continue;
    Matcher m = P_UID_EST.matcher(line);
    if (m.find()) {
     String uid = m.group(1);
     double mah = safeDouble(m.group(2));
     if (mah > 0.05) {
      AppDrain existing = appMap.get(uid);
      if (existing == null) {
       existing = new AppDrain(uid, uid, mah);
       appMap.put(uid, existing);
      } else if (mah > existing.mah) {
       existing.mah = mah;
      }
      Matcher fgm = P_UID_FG_MAH.matcher(line);
      if (fgm.find()) {
       double fg = safeDouble(fgm.group(1));
       if (fg >= 0) existing.fgMah = existing.fgMah < 0 ? fg : Math.max(existing.fgMah, fg);
      }
      Matcher bgm = P_UID_BG_MAH.matcher(line);
      if (bgm.find()) {
       double bg = safeDouble(bgm.group(1));
       if (bg >= 0) existing.bgMah = existing.bgMah < 0 ? bg : Math.max(existing.bgMah, bg);
      }
     }
    } else if (trimmed.startsWith("Screen:")) r.screenMah = extractFirstNumberAfterColon(trimmed);
    else if (trimmed.startsWith("Cell standby:") || trimmed.startsWith("Mobile radio:")) {
     double v = extractFirstNumberAfterColon(trimmed);
     if (v > 0) r.cellStandbyMah = r.cellStandbyMah > 0 ? Math.max(r.cellStandbyMah, v) : v;
    } else if (trimmed.startsWith("Wifi:")) r.wifiMah = extractFirstNumberAfterColon(trimmed);
    else if (trimmed.startsWith("Idle:")) r.idleMah = extractFirstNumberAfterColon(trimmed);
    else if (trimmed.startsWith("Camera:")) r.cameraMah = extractFirstNumberAfterColon(trimmed);
    else if (trimmed.startsWith("Audio:")) r.audioMah = extractFirstNumberAfterColon(trimmed);
    else if (trimmed.startsWith("Video:")) r.videoMah = extractFirstNumberAfterColon(trimmed);
    continue;
   }

   if (inPartial) {
    Matcher m = P_PARTIAL_WL.matcher(line);
    if (m.find()) {
     String uid = m.group(1);
     long dur = parseDurationMs(m.group(3));
     int cnt = safeInt(m.group(4));
     r.partialLocks.add(new WakelockEntry(uid, m.group(2).trim(), dur, cnt, false));
     AppDrain ad = appMap.computeIfAbsent(uid, k -> new AppDrain(k, k, UNKNOWN));
     ad.wakelockMs += dur;
     ad.wakelockCount += cnt;
    }
    continue;
   }

   if (inKernel) {
    Matcher m = P_KERNEL_WL.matcher(line);
    if (m.find()) {
     r.kernelLocks.add(new WakelockEntry("kernel", m.group(1).trim(), parseDurationMs(m.group(2)), safeInt(m.group(3)), true));
    }
    continue;
   }

   if (curUidSection != null) {
    Matcher pm = P_PKG_LINE.matcher(line);
    if (pm.find()) {
     String pkg = pm.group(1);
     r.uidToPkg.putIfAbsent(curUidSection, pkg);
     List<String> list = r.uidToPkgs.computeIfAbsent(curUidSection, k -> new ArrayList<>());
     if (!list.contains(pkg)) list.add(pkg);
     continue;
    }
    AppDrain cur = appMap.get(curUidSection);
    Matcher am = P_WAKEUP_ALARM.matcher(line);
    if (am.find()) {
     r.uidAlarms.put(curUidSection, r.uidAlarms.getOrDefault(curUidSection, 0) + safeInt(am.group(2)));
     continue;
    }
    Matcher cm = P_TOTAL_CPU.matcher(line);
    if (cm.find()) {
     if (cur == null) { cur = new AppDrain(curUidSection, curUidSection, UNKNOWN); appMap.put(curUidSection, cur); }
     cur.cpuMs += parseDurationMs(cm.group(1)) + parseDurationMs(cm.group(2));
     continue;
    }
    Matcher fgm = P_FG_ACT.matcher(line);
    if (fgm.find()) {
     if (cur == null) { cur = new AppDrain(curUidSection, curUidSection, UNKNOWN); appMap.put(curUidSection, cur); }
     cur.fgMs += parseDurationMs(fgm.group(1));
     continue;
    }
    Matcher jm = P_JOB.matcher(line);
    if (jm.find()) {
     if (cur == null) { cur = new AppDrain(curUidSection, curUidSection, UNKNOWN); appMap.put(curUidSection, cur); }
     cur.jobCount += safeInt(jm.group(1));
     continue;
    }
    Matcher gm = P_GPS.matcher(line);
    if (gm.find()) {
     if (cur == null) { cur = new AppDrain(curUidSection, curUidSection, UNKNOWN); appMap.put(curUidSection, cur); }
     cur.gpsMs += parseDurationMs(gm.group(1));
     continue;
    }
    Matcher sm = P_SENSOR.matcher(line);
    if (sm.find()) {
     if (cur == null) { cur = new AppDrain(curUidSection, curUidSection, UNKNOWN); appMap.put(curUidSection, cur); }
     cur.sensorMs += parseDurationMs(sm.group(1));
     continue;
    }
    Matcher rm = P_MOBILE_ACTIVE.matcher(line);
    if (rm.find()) {
     long ms = parseDurationMs(rm.group(1));
     r.totalMobileRadioMs += ms;
     if (cur == null) { cur = new AppDrain(curUidSection, curUidSection, UNKNOWN); appMap.put(curUidSection, cur); }
     cur.mobileRadioMs += ms;
     continue;
    }
    Matcher ws = P_WIFI_SCAN.matcher(line);
    if (ws.find()) r.totalWifiScanMs += parseDurationMs(ws.group(1));
    Matcher bs = P_BLE_SCAN.matcher(line);
    if (bs.find()) r.totalBleScanMs += parseDurationMs(bs.group(1));
   }
  }

  return finalizeReport(r, appMap, selfPkg, sawSignal, weakPctSum);
 }

 /**
  * Parses `dumpsys batterystats --checkin` CSV format (Android 12–17).
  */
 private static Report parseCheckin(String[] lines, String selfPkg, Report r) {
  r.sourceFormat = "checkin";
  Map<String, AppDrain> appMap = new LinkedHashMap<>();
  for (String line : lines) {
   if (!line.startsWith("9,")) continue;
   String[] f = line.split(",");
   if (f.length < 5) continue;
   String uid = f[1];
   String sec = f[3];
   if ("uid".equals(sec) && f.length >= 6) {
    String uKey = f[4];
    String pkg = f[5];
    r.uidToPkg.putIfAbsent(uKey, pkg);
    List<String> list = r.uidToPkgs.computeIfAbsent(uKey, k -> new ArrayList<>());
    if (!list.contains(pkg)) list.add(pkg);
   } else if ("bt".equals(sec) && f.length >= 9) {
    r.realtimeMs = safeLong(f[5]);
    r.uptimeMs = safeLong(f[6]);
    r.timeOnBatteryMs = r.realtimeMs;
    if (f.length >= 10) {
     long startClock = safeLong(f[9]);
     if (startClock >= 1_000_000_000_000L) r.epoch = "checkin:" + startClock;
    }
    r.screenOffMs = f.length >= 12 ? safeLong(f[10]) : 0;
    r.screenOffAwakeMs = f.length >= 12 ? safeLong(f[11]) : -1;
   } else if ("pwi".equals(sec) && f.length >= 6 && "uid".equals(f[4])) {
    double mah = safeDouble(f[5]);
    if (mah > 0.05) {
     AppDrain ad = appMap.computeIfAbsent(uid, key -> new AppDrain(key, key, UNKNOWN));
     if (mah > ad.mah) ad.mah = mah;
    }
   } else if ("wl".equals(sec) && f.length >= 8) {
    int k = 6; while (k < f.length && !"p".equals(f[k])) k++;
    if (k + 1 >= f.length) continue;
    long dur = safeLong(f[k - 1]); int cnt = safeInt(f[k + 1]);
    if (dur > 0 && cnt >= 0) {
     r.hasWakelockSection = true;
     r.partialLocks.add(new WakelockEntry(uid, f[4], dur, cnt, false));
     AppDrain ad = appMap.computeIfAbsent(uid, key -> new AppDrain(key, key, UNKNOWN));
     ad.wakelockMs += dur;
     ad.wakelockCount += cnt;
    }
   } else if ("cpu".equals(sec) && f.length >= 6) {
    long uMs = Math.max(0L, safeLong(f[4]));
    long sMs = Math.max(0L, safeLong(f[5]));
    if (uMs + sMs > 0) {
     AppDrain ad = appMap.computeIfAbsent(uid, key -> new AppDrain(key, key, UNKNOWN));
     ad.cpuMs += uMs + sMs;
    }
   } else if ("fg".equals(sec) && f.length >= 5) {
    long fgMs = Math.max(0L, safeLong(f[4]));
    if (fgMs > 0) {
     AppDrain ad = appMap.computeIfAbsent(uid, key -> new AppDrain(key, key, UNKNOWN));
     ad.fgMs += fgMs;
    }
   } else if ("jb".equals(sec) && f.length >= 7) {
    int cnt = Math.max(0, safeInt(f[6]));
    if (cnt > 0) {
     AppDrain ad = appMap.computeIfAbsent(uid, key -> new AppDrain(key, key, UNKNOWN));
     ad.jobCount += cnt;
    }
   } else if ("wua".equals(sec) && f.length >= 6) {
    int cnt = Math.max(0, safeInt(f[5]));
    if (cnt > 0) {
     r.uidAlarms.put(uid, r.uidAlarms.getOrDefault(uid, 0) + cnt);
    }
   } else if ("sr".equals(sec) && f.length >= 6) {
    long dur = Math.max(0L, safeLong(f[5]));
    if (dur > 0) {
     AppDrain ad = appMap.computeIfAbsent(uid, key -> new AppDrain(key, key, UNKNOWN));
     ad.sensorMs += dur;
    }
   }
  }
  return finalizeReport(r, appMap, selfPkg, false, 0);
 }

 private static double computeAttributionScore(UidResolver.UidInfo info, double mah, boolean bgEvidence) {
  if (info.kind == UidResolver.KIND_ROOT_KERNEL || info.kind == UidResolver.KIND_ISOLATED || info.kind == UidResolver.KIND_UNKNOWN) {
   return 0.0;
  }
  if (info.kind == UidResolver.KIND_SYSTEM) {
   return info.packages.size() == 1 && mah > 0 ? 0.25 : 0.0;
  }
  if (info.sharedGroup) {
   return mah > 0 ? 0.25 : 0.10;
  }
  if (info.packages.size() != 1) return 0.0;
  if (mah <= 0) return bgEvidence ? 0.35 : 0.0;
  return bgEvidence ? 0.90 : 0.65;
 }

 private static Report finalizeReport(Report r, Map<String, AppDrain> appMap, String selfPkg, boolean sawSignal, double weakPctSum) {
  // Enforce Computed drain sanity cap AFTER scanning the whole report (BUG-20).
  double cap = r.totalEstMah > 0 ? r.totalEstMah * 1.01 : Double.MAX_VALUE;
  double denominator = r.totalEstMah;
  if (denominator <= 0) {
   denominator = 0;
   for (AppDrain a : appMap.values()) if (a.mah > 0 && a.mah <= cap) denominator += a.mah;
  }

  Map<String, AppDrain> dedupByUid = new LinkedHashMap<>();
  for (AppDrain ad : appMap.values()) {
   double mah = ad.mah > 0 && ad.mah <= cap ? ad.mah : UNKNOWN;
   UidResolver.UidInfo info = UidResolver.resolve(ad.uid, r.uidToPkgs.get(ad.uid));
   boolean isSys = info.kind == UidResolver.KIND_SYSTEM || info.kind == UidResolver.KIND_ROOT_KERNEL;
   int alarms = r.uidAlarms.getOrDefault(ad.uid, 0);
   boolean bgEv = ad.wakelockMs >= 60000L || alarms >= 5 || ad.jobCount >= 5 || ad.mobileRadioMs >= 60000L || ad.bgMah > 0.5;
   double attrScore = computeAttributionScore(info, mah, bgEv);
   AppDrain resolved = new AppDrain(ad.uid, info.displayLabel, mah,
    info.sharedGroup, info.restrictable, info.attributionConfidence, info.limitationNote, info.packages,
    isSys, info.kind, attrScore);
   resolved.fgMah = ad.fgMah >= 0 && ad.fgMah <= cap ? ad.fgMah : UNKNOWN;
   resolved.bgMah = ad.bgMah >= 0 && ad.bgMah <= cap ? ad.bgMah : UNKNOWN;
   resolved.backgroundEvidence = bgEv;
   resolved.fgMs = ad.fgMs;
   resolved.cpuMs = ad.cpuMs;
   resolved.wakelockMs = ad.wakelockMs;
   resolved.wakelockCount = ad.wakelockCount;
   resolved.alarmWakeups = alarms;
   resolved.jobCount = ad.jobCount;
   resolved.sensorMs = ad.sensorMs;
   resolved.gpsMs = ad.gpsMs;
   resolved.mobileRadioMs = ad.mobileRadioMs;
   if (denominator > 0 && mah > 0) resolved.sharePct = (mah / denominator) * 100.0;
   if (selfPkg != null && info.packages.contains(selfPkg) && !info.sharedGroup && mah > 0) {
    r.pulseKSelfMah = mah;
   }
   // Filter out meaningless 0/unknown entries unless they have real wakelock/alarm/CPU evidence
   boolean meaningful = resolved.mah > 0.1 || resolved.wakelockMs >= 60000L || resolved.alarmWakeups >= 5 || resolved.cpuMs >= 60000L;
   if (!meaningful) continue;
   dedupByUid.put(resolved.uid, resolved);
  }
  r.topApps.addAll(dedupByUid.values());
  r.topApps.sort((a, b) -> {
   int c = Double.compare(b.mah, a.mah);
   return c != 0 ? c : Long.compare(b.wakelockMs, a.wakelockMs);
  });
  r.partialLocks.sort((a, b) -> Long.compare(b.durationMs, a.durationMs));
  r.kernelLocks.sort((a, b) -> Long.compare(b.durationMs, a.durationMs));

  if (r.realtimeMs > 0 && r.uptimeMs >= 0 && r.uptimeMs <= r.realtimeMs) {
   r.deepSleepPct = ((r.realtimeMs - r.uptimeMs) / r.realtimeMs) * 100.0;
   r.cpuAwakePct = 100.0 - r.deepSleepPct;
  }
  if (r.screenOffMs > 60000 && r.screenOffDischargePct >= 0) {
   r.screenOffDrainPerHr = r.screenOffDischargePct / (r.screenOffMs / 3600000.0);
  }
  if (sawSignal) r.weakSignalPct = Math.min(100.0, Math.max(0.0, weakPctSum));
  return r;
 }

 static DiffResult diff(Report prev, Report cur) {
  if (prev == null || cur == null || !prev.hasData() || !cur.hasData()) {
   return new DiffResult(true, false, "missing_snapshot", 0, UNKNOWN);
  }
  if (!prev.sourceFormat.equals(cur.sourceFormat)) {
   return new DiffResult(true, false, "format_mismatch", cur.timeOnBatteryMs / 3600000.0, cur.pulseKSelfMah);
  }
  if (prev.truncated || cur.truncated) {
   return new DiffResult(true, false, "truncated", cur.timeOnBatteryMs / 3600000.0, cur.pulseKSelfMah);
  }
  if (!prev.epoch.equals(cur.epoch)) {
   return new DiffResult(true, false, "epoch_changed", cur.timeOnBatteryMs / 3600000.0, cur.pulseKSelfMah);
  }
  if (prev.timeOnBatteryMs <= 0 || cur.timeOnBatteryMs <= prev.timeOnBatteryMs) {
   return new DiffResult(true, false, "time_rollback", cur.timeOnBatteryMs / 3600000.0, cur.pulseKSelfMah);
  }
  if ((prev.realtimeMs > 0 && cur.realtimeMs < prev.realtimeMs)
      || (prev.uptimeMs > 0 && cur.uptimeMs < prev.uptimeMs)
      || (prev.screenOffMs > 0 && cur.screenOffMs < prev.screenOffMs)) {
   return new DiffResult(true, false, "counter_discontinuity", cur.timeOnBatteryMs / 3600000.0, cur.pulseKSelfMah);
  }
  boolean epochVerified = !prev.epoch.isEmpty();
  double dtHrs = Math.max(0, (cur.timeOnBatteryMs - prev.timeOnBatteryMs) / 3600000.0);
  double dSelf = (prev.pulseKSelfMah >= 0 && cur.pulseKSelfMah >= 0 && cur.pulseKSelfMah >= prev.pulseKSelfMah)
   ? (cur.pulseKSelfMah - prev.pulseKSelfMah) : UNKNOWN;
  DiffResult dr = new DiffResult(false, epochVerified, "", dtHrs, dSelf);
  Map<String, AppDrain> pMap = new HashMap<>();
  for (AppDrain a : prev.topApps) pMap.put(a.uid, a);
  for (AppDrain a : cur.topApps) {
   AppDrain p = pMap.get(a.uid);
   if (p == null || p.mah < 0 || a.mah < 0 || a.mah < p.mah) continue;
   if (p.sharedUid != a.sharedUid || p.uidKind != a.uidKind || !p.label.equals(a.label)) continue;
   long dWl = a.wakelockMs - p.wakelockMs;
   int dAl = a.alarmWakeups - p.alarmWakeups;
   long dFg = a.fgMs - p.fgMs;
   long dCpu = a.cpuMs - p.cpuMs;
   int dJob = a.jobCount - p.jobCount;
   long dRadio = a.mobileRadioMs - p.mobileRadioMs;
   if (dWl < 0 || dAl < 0 || dFg < 0 || dCpu < 0 || dJob < 0 || dRadio < 0) continue;
   double dMah = a.mah - p.mah;
   AppDrain d = new AppDrain(a.uid, a.label, dMah, a.sharedUid, a.restrictable,
    a.attributionConfidence, a.limitationNote, a.packages, a.isSystemUid, a.uidKind, a.attributionScore);
   if (p.fgMah >= 0 && a.fgMah >= p.fgMah) d.fgMah = a.fgMah - p.fgMah;
   if (p.bgMah >= 0 && a.bgMah >= p.bgMah) d.bgMah = a.bgMah - p.bgMah;
   d.fgMs = dFg;
   d.cpuMs = dCpu;
   d.wakelockMs = dWl;
   d.wakelockCount = Math.max(0, a.wakelockCount - p.wakelockCount);
   d.alarmWakeups = dAl;
   d.jobCount = dJob;
   d.sensorMs = Math.max(0, a.sensorMs - p.sensorMs);
   d.gpsMs = Math.max(0, a.gpsMs - p.gpsMs);
   d.mobileRadioMs = dRadio;
   d.backgroundEvidence = dWl >= 60000L || dAl >= 5 || dJob >= 5 || dRadio >= 60000L || (d.bgMah > 0.5);
   dr.pairedApps.add(d);
   if (dMah >= 1.0 || dWl >= 60000L || dAl >= 5) dr.deltaApps.add(d);
  }
  dr.deltaApps.sort((x, y) -> Double.compare(y.mah, x.mah));
  return dr;
 }

 private static double extractFirstNumberAfterColon(String s) {
  int idx = s.indexOf(':');
  if (idx < 0) return UNKNOWN;
  Matcher m = Pattern.compile(NUM).matcher(s.substring(idx + 1));
  return m.find() ? safeDouble(m.group(1)) : UNKNOWN;
 }

 private static double safeDouble(String s) {
  if (s == null || s.trim().isEmpty()) return UNKNOWN;
  try {
   String norm = s.trim();
   if (norm.contains(",") && !norm.contains(".")) norm = norm.replace(',', '.');
   else norm = norm.replace(",", "");
   double v = Double.parseDouble(norm);
   return Double.isFinite(v) ? v : UNKNOWN;
  } catch (Exception ignored) { return UNKNOWN; }
 }

 private static int safeInt(String s) {
  try { return Integer.parseInt(s.trim()); } catch (Exception ignored) { return 0; }
 }
 private static long safeLong(String s) {
  try { return Long.parseLong(s.trim()); } catch (Exception ignored) { return 0L; }
 }
}
