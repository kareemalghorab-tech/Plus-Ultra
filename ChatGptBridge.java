package eg.kareem.pulse;

import java.util.*;
import java.util.regex.*;

/**
 * Pure Java ChatGPT Integration v2 (Section 30 — zero paid APIs, strict security).
 * Supports versioned schema, duplicate-key & unknown-key rejection, expiry, explanation,
 * autopilot_level, battery_budget, mode_lock, and all 13 power modes.
 * Rejects arbitrary shell commands, scripts, invalid package names, and elevated ops.
 */
class ChatGptBridge {
 static final int MAX_JSON_LEN = 16384;
 private static final Set<String> ALLOWED_KEYS = new HashSet<>(Arrays.asList(
  "schema_version", "mode", "predictive_peak", "alerts_enabled", "auto_mode_enabled",
  "auto_mode_lock", "autopilot_level", "budget_target_pct", "budget_charge_hour",
  "exp_auto_advance", "timeout_tier1_ms", "timeout_tier2_ms",
  "wifi_scan_off", "ble_scan_off", "mobile_data_idle_off",
  "expires_at_ms", "explanation", "app_recommendations"
 ));

 static class Recommendation {
  int schemaVersion = 2;
  Integer mode;                  // 0..12
  Integer autopilotLevel;        // 0..3
  Integer budgetTargetPct;       // 10..60
  Integer budgetChargeHour;      // 0..23
  Boolean predictivePeak;
  Boolean alertsEnabled;
  Boolean autoModeEnabled;
  Boolean autoModeLock;
  Boolean expAutoAdvance;
  Integer timeoutTier1Ms;        // clamped 15000..120000
  Integer timeoutTier2Ms;        // clamped 10000..60000
  Boolean wifiScanOff;
  Boolean bleScanOff;
  Boolean mobileDataIdleOff;
  Long expiresAtMs;
  String explanation = "";
  final Map<String, Integer> appBuckets = new LinkedHashMap<>();
  final List<String> rejectedFields = new ArrayList<>();
  boolean valid = false;
  String error = "";
 }

 static Recommendation parseAndValidate(String raw) {
  Recommendation rec = new Recommendation();
  if (raw == null || raw.trim().isEmpty()) { rec.error = Lang.pick("Input is empty.","النص فارغ."); return rec; }
  if (raw.length() > MAX_JSON_LEN) { rec.error = Lang.pick("File exceeds maximum allowed size (16KB).","الملف أكبر من الحد المسموح (16KB)."); return rec; }
  String json = raw.trim();
  int fStart = json.indexOf('{');
  int fEnd = json.lastIndexOf('}');
  if (fStart < 0 || fEnd <= fStart) { rec.error = Lang.pick("No valid JSON block found.","لم يتم العثور على كتلة JSON صالحة."); return rec; }
  json = json.substring(fStart, fEnd + 1);

  if(!Schema.valid(json,false)){rec.error=Lang.pick("Invalid recommendation format or field value","صيغة التوصية أو قيمة أحد الحقول غير صالحة");return rec;}
  // Scan structural JSON outside the display-only explanation string so harmless
  // prose (e.g. "avoid su commands" or "do not run rm -rf") does not false-positive.
  String structuralLower = stripExplanationValue(json).toLowerCase(Locale.ROOT);
  if (structuralLower.contains("\"cmd\"") || structuralLower.contains("\"command\"") || structuralLower.contains("\"shell\"")
      || structuralLower.contains("\"exec\"") || structuralLower.contains("\"script\"") || structuralLower.contains("su ")
      || structuralLower.contains("pm uninstall") || structuralLower.contains("rm -") || structuralLower.contains("setprop")) {
   rec.error = Lang.pick("Rejected JSON: contains shell commands or unsafe fields.","تم رفض JSON لأنه يحتوي على أوامر shell أو حقول غير آمنة.");
   return rec;
  }

  // Strict top-level key scan: reject duplicate keys & unknown keys
  Set<String> seenKeys = new HashSet<>();
  Matcher topKey = Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:").matcher(stripNestedObjects(json));
  while (topKey.find()) {
   String k = topKey.group(1);
   if (!seenKeys.add(k)) { rec.error = Lang.pick("Rejected JSON: duplicate key (","تم رفض JSON: مفتاح مكرر (") + k + ")."; return rec; }
   if (!ALLOWED_KEYS.contains(k)) { rec.error = Lang.pick("Rejected JSON: unsupported key (","تم رفض JSON: مفتاح غير مدعوم (") + k + ")."; return rec; }
  }

  Integer sv = parseIntField(json, "schema_version");
  if (sv != null) rec.schemaVersion = sv;

  rec.mode = parseIntField(json, "mode");
  if (rec.mode != null && (rec.mode < 0 || rec.mode > PowerMode.ADAPTIVE_IDLE)) {
   rec.error = Lang.pick("mode value outside allowed range (0–12).","قيمة mode خارج النطاق المسموح (0–12)."); return rec;
  }
  rec.autopilotLevel = parseIntField(json, "autopilot_level");
  if (rec.autopilotLevel != null && (rec.autopilotLevel < 0 || rec.autopilotLevel > 3)) {
   rec.error = Lang.pick("autopilot_level value outside allowed range (0–3).","قيمة autopilot_level خارج النطاق (0–3)."); return rec;
  }
  rec.budgetTargetPct = parseIntField(json, "budget_target_pct");
  if (rec.budgetTargetPct != null && (rec.budgetTargetPct < 10 || rec.budgetTargetPct > 60)) {
   rec.error = Lang.pick("budget_target_pct value outside allowed range (10–60).","قيمة budget_target_pct خارج النطاق (10–60)."); return rec;
  }
  rec.budgetChargeHour = parseIntField(json, "budget_charge_hour");
  if (rec.budgetChargeHour != null && (rec.budgetChargeHour < 0 || rec.budgetChargeHour > 23)) {
   rec.error = Lang.pick("budget_charge_hour value outside allowed range (0–23).","قيمة budget_charge_hour خارج النطاق (0–23)."); return rec;
  }
  rec.predictivePeak = parseBoolField(json, "predictive_peak");
  rec.alertsEnabled = parseBoolField(json, "alerts_enabled");
  rec.autoModeEnabled = parseBoolField(json, "auto_mode_enabled");
  rec.autoModeLock = parseBoolField(json, "auto_mode_lock");
  rec.expAutoAdvance = parseBoolField(json, "exp_auto_advance");
  Integer t1 = parseIntField(json, "timeout_tier1_ms");
  if (t1 != null) rec.timeoutTier1Ms = Math.max(15000, Math.min(120000, t1));
  Integer t2 = parseIntField(json, "timeout_tier2_ms");
  if (t2 != null) rec.timeoutTier2Ms = Math.max(10000, Math.min(60000, t2));
  rec.wifiScanOff = parseBoolField(json, "wifi_scan_off");
  rec.bleScanOff = parseBoolField(json, "ble_scan_off");
  rec.mobileDataIdleOff = parseBoolField(json, "mobile_data_idle_off");
  rec.expiresAtMs = parseLongField(json, "expires_at_ms");
  if (rec.expiresAtMs != null && rec.expiresAtMs > 0 && rec.expiresAtMs < System.currentTimeMillis()) {
   rec.error = Lang.pick("Recommendation expired (expires_at_ms).","انتهت صلاحية التوصية (expires_at_ms)."); return rec;
  }
  Matcher expM = Pattern.compile("\"explanation\"\\s*:\\s*\"([^\"]{0,240})\"").matcher(json);
  if (expM.find()) rec.explanation = expM.group(1);

  Matcher appBlock = Pattern.compile("\"app_recommendations\"\\s*:\\s*\\{([^}]*)\\}").matcher(json);
  if (appBlock.find()) {
   Matcher pair = Pattern.compile("\"([a-zA-Z0-9_.]+)\"\\s*:\\s*\"?(rare|restricted|1|2)\"?").matcher(appBlock.group(1));
   while (pair.find()) {
    String pkg = pair.group(1);
    if (AppPolicy.isCoreSystemProtected(pkg)) { rec.rejectedFields.add("protected:" + pkg); continue; }
    String lv = pair.group(2);
    rec.appBuckets.put(pkg, ("restricted".equals(lv) || "2".equals(lv)) ? 2 : 1);
   }
  }

  boolean anyValid = rec.mode != null || rec.autopilotLevel != null || rec.budgetTargetPct != null
   || rec.budgetChargeHour != null || rec.predictivePeak != null || rec.alertsEnabled != null
   || rec.autoModeEnabled != null || rec.autoModeLock != null || rec.expAutoAdvance != null
   || rec.timeoutTier1Ms != null || rec.timeoutTier2Ms != null
   || rec.wifiScanOff != null || rec.bleScanOff != null || rec.mobileDataIdleOff != null
   || !rec.appBuckets.isEmpty();
  if (!anyValid) { rec.error = Lang.pick("No supported keys found inside JSON block.","لا توجد مفاتيح مدعومة داخل كتلة JSON."); return rec; }
  rec.valid = true;
  return rec;
 }

 private static String stripExplanationValue(String json) {
  return Pattern.compile("(\"explanation\"\\s*:\\s*)\"[^\"]{0,240}\"").matcher(json).replaceAll("$1\"\"");
 }

 private static String stripNestedObjects(String json) {
  if (json.length() < 2) return json;
  String inner = json.substring(1, json.length() - 1);
  StringBuilder out = new StringBuilder();
  int depth = 0; boolean inStr = false, esc = false;
  for (int i = 0; i < inner.length(); i++) {
   char ch = inner.charAt(i);
   if (inStr) {
    if (esc) esc = false;
    else if (ch == '\\') esc = true;
    else if (ch == '"') inStr = false;
    if (depth == 0) out.append(ch);
    continue;
   }
   if (ch == '"') { inStr = true; if (depth == 0) out.append(ch); }
   else if (ch == '{') depth++;
   else if (ch == '}') depth = Math.max(0, depth - 1);
   else if (depth == 0) out.append(ch);
  }
  return out.toString();
 }

 static String previewAr(Recommendation r) {
  if (r == null || !r.valid) return r == null ? Lang.pick("Invalid","غير صالح") : r.error;
  StringBuilder sb = new StringBuilder(Lang.pick("Pre-apply recommendation summary (Schema v","ملخص التوصية قبل التطبيق (Schema v") + r.schemaVersion + "):\n");
  if (r.mode != null) sb.append(Lang.pick("• Mode: ","• الوضع: ")).append(PowerMode.of(r.mode).label).append(" (").append(r.mode).append(")\n");
  if (r.autopilotLevel != null) sb.append(Lang.pick("• Autopilot level: ","• مستوى Autopilot: ")).append(AutopilotEngine.levelLabelAr(r.autopilotLevel)).append('\n');
  if (r.budgetTargetPct != null) sb.append(Lang.pick("• Battery target: ","• هدف البطارية: ")).append(r.budgetTargetPct).append("%\n");
  if (r.budgetChargeHour != null) sb.append(Lang.pick("• Target charge hour: ","• ساعة الشحن المستهدفة: ")).append(String.format(Locale.US, "%02d:00", r.budgetChargeHour)).append('\n');
  if (r.predictivePeak != null) sb.append("• predictive_peak: ").append(r.predictivePeak).append('\n');
  if (r.alertsEnabled != null) sb.append("• alerts_enabled: ").append(r.alertsEnabled).append('\n');
  if (r.autoModeEnabled != null) sb.append("• auto_mode_enabled: ").append(r.autoModeEnabled).append('\n');
  if (r.autoModeLock != null) sb.append("• auto_mode_lock: ").append(r.autoModeLock).append('\n');
  if (r.expAutoAdvance != null) sb.append("• exp_auto_advance: ").append(r.expAutoAdvance).append('\n');
  if (r.timeoutTier1Ms != null) sb.append("• timeout_tier1_ms: ").append(r.timeoutTier1Ms).append(" ms\n");
  if (r.timeoutTier2Ms != null) sb.append("• timeout_tier2_ms: ").append(r.timeoutTier2Ms).append(" ms\n");
  if (r.wifiScanOff != null) sb.append("• wifi_scan_off: ").append(r.wifiScanOff).append('\n');
  if (r.bleScanOff != null) sb.append("• ble_scan_off: ").append(r.bleScanOff).append('\n');
  if (r.mobileDataIdleOff != null) sb.append("• mobile_data_idle_off: ").append(r.mobileDataIdleOff).append('\n');
  if (r.expiresAtMs != null) {
   sb.append("• expires_at_ms: ").append(r.expiresAtMs == 0L ? Lang.pick("no expiry (0)","بدون انتهاء (0)") : String.valueOf(r.expiresAtMs)).append('\n');
  }
  if (!r.appBuckets.isEmpty()) sb.append(Lang.pick("• App recommendations: ","• توصيات تطبيقات: ")).append(r.appBuckets.size()).append('\n');
  if (!r.explanation.isEmpty()) sb.append(Lang.pick("• Explanation: ","• الشرح: ")).append(r.explanation).append('\n');
  if (!r.rejectedFields.isEmpty()) sb.append(Lang.pick("⚠ Ignored: ","⚠ تم تجاهل: ")).append(r.rejectedFields).append('\n');
  return sb.toString().trim();
 }

 static String buildPromptReport(String appVersionLabel, String periodLabel,
                                 IntervalEngine.Summary sum, int currentMode,
                                 BatteryStatsParser.Report bs, boolean includeAppNames) {
  return buildPromptReport(appVersionLabel, periodLabel, sum, currentMode, bs, includeAppNames, "unavailable");
 }

 static String buildPromptReport(String appVersionLabel, String periodLabel,
                                 IntervalEngine.Summary sum, int currentMode,
                                 BatteryStatsParser.Report bs, boolean includeAppNames,
                                 String statsFreshness) {
  StringBuilder sb = new StringBuilder();
  sb.append(appVersionLabel).append(" • ")
    .append(Lang.pick("Sample window: ", "نافذة العينات: ")).append(periodLabel)
    .append(" • ").append(sum.totalSamples).append(Lang.pick(" intervals (", " فترة ("))
    .append(sum.totalMin).append(Lang.pick(" min coverage)\n", " د تغطية)\n"));
  sb.append(Lang.pick("Measurement confidence: ","ثقة القياس: ")).append(IntervalEngine.confidenceLabelAr(sum.confidence));
  if (sum.stepUncertaintyPctHr > 0) sb.append(String.format(Locale.US, Lang.pick(" (1-point impact on avg %.2f/hr, not a confidence interval)"," (أثر نقطة واحدة على المتوسط %.2f/س، وليس هامش ثقة)"), sum.stepUncertaintyPctHr));
  sb.append(Lang.pick("\nAverage drain in percentage points/hr by sample state\n","\nمتوسط السحب بنقطة مئوية/ساعة حسب حالة العينة\n"));
  if (sum.allRate >= 0) sb.append(String.format(Locale.US, Lang.pick("All • %.2f (%d min)\n","الكل • %.2f (%d دقيقة)\n"), sum.allRate, sum.totalMin));
  if (sum.screenOnRate >= 0) sb.append(String.format(Locale.US, Lang.pick("Screen on • %.2f (%d min)\n","شاشة مفتوحة • %.2f (%d دقيقة)\n"), sum.screenOnRate, sum.screenOnMin));
  if (sum.screenOffRate >= 0) sb.append(String.format(Locale.US, Lang.pick("Screen off • %.2f (%d min)\n","شاشة مغلقة • %.2f (%d دقيقة)\n"), sum.screenOffRate, sum.screenOffMin));
  if (sum.mixedRate >= 0) sb.append(String.format(Locale.US, Lang.pick("Mixed • %.2f (%d min)\n","مختلط • %.2f (%d دقيقة)\n"), sum.mixedRate, sum.mixedMin));
  if (sum.wifiRate >= 0) sb.append(String.format(Locale.US, Lang.pick("Wi-Fi • %.2f (%d min)\n","Wi-Fi • %.2f (%d دقيقة)\n"), sum.wifiRate, sum.wifiMin));
  if (sum.cellRate >= 0) sb.append(String.format(Locale.US, Lang.pick("Mobile data • %.2f (%d min)\n","بيانات محمول • %.2f (%d دقيقة)\n"), sum.cellRate, sum.cellMin));
  if (bs != null && bs.hasData()) {
   String freshLbl = BatteryStatsParser.freshnessLabel(statsFreshness, false);
   sb.append(Lang.pick("\n[Separate window] batterystats --charged (", "\n[نافذة مستقلة] batterystats --charged ("))
     .append(freshLbl).append(Lang.pick(") — do not merge with the sample window above.\n", ") — لا تدمجها مع نافذة العينات أعلاه.\n"));
   if(bs.timeOnBatteryMs>0)sb.append(String.format(Locale.US,Lang.pick("Discharge duration %.1f hr\n","مدة التفريغ %.1f ساعة\n"),bs.timeOnBatteryMs/3600000.0));
   IdleAnalyzer.IdleReport idr = IdleAnalyzer.analyze(bs, -1);
   sb.append(idr.overallNote).append('\n');
   sb.append(Lang.pick("Idle warning: ", "تحذير الخمول: "))
     .append(idr.idleWarning ? Lang.pick("yes (adequate screen-off evidence)", "نعم (أدلة شاشة مغلقة كافية)") : Lang.pick("no", "لا")).append('\n');
   if(bs.screenOffDrainPerHr>=0)sb.append(String.format(Locale.US,Lang.pick("Screen-off drain in --charged window %.2f pp/h\n","سحب الشاشة المغلقة في نافذة --charged %.2f نقطة/س\n"),bs.screenOffDrainPerHr));
   if (includeAppNames && !bs.topApps.isEmpty()) {
    sb.append(Lang.pick("Top drainers (cumulative mAh — shared/UID 1000 groups are not attributed to a single package; concurrent wakelocks are non-additive):\n","أعلى الاستهلاك (mAh تراكمي — المجموعات المشتركة/UID 1000 لا تُنسب لحزمة واحدة؛ الأقفال المتزامنة غير قابلة للجمع):\n"));
    for (int i = 0; i < Math.min(10, bs.topApps.size()); i++) {
     BatteryStatsParser.AppDrain a = bs.topApps.get(i);
     if (a.mah > 0) sb.append(String.format(Locale.US, "- %s: %.1f mAh%s\n", a.label, a.mah, (a.sharedUid || a.isSystemUid) ? Lang.pick(" [shared/system]"," [مشترك/نظام]") : ""));
    }
   }
  }
  sb.append(Lang.pick("Current mode • ","الوضع الحالي • ")).append(PowerMode.of(currentMode).label).append(" (").append(currentMode).append(")\n");
  sb.append(Lang.pick("Analyze clearly and explain data limitations. Suggest settings without lowering refresh rate, and attach JSON only in a separate block using the same keys such as ","حلل بالعربي ووضح حدود البيانات. اقترح إعدادات بدون خفض تردد الشاشة وأرفق JSON فقط في كتلة مستقلة بنفس المفاتيح مثل "));
  sb.append("{\"schema_version\":2,\"mode\":11,\"autopilot_level\":2,\"predictive_peak\":true,\"alerts_enabled\":true}. ");
  sb.append(Lang.pick("Modes: 0 Performance, 1 Smart AI, 2 Work, 3 Night, 4 Extreme, 5 Gaming, 6 Pocket, 7 Commute, 8 Dynamic, 9 Predictive, 10 Ultra Battery 120Hz, 11 AI Autopilot, 12 Adaptive Idle.","الأوضاع: 0 أداء، 1 ذكي، 2 عمل، 3 ليل، 4 أقصى توفير، 5 ألعاب، 6 جيب، 7 مواصلات، 8 ديناميكي، 9 تنبؤي، 10 Ultra Battery 120Hz، 11 AI Autopilot، 12 Adaptive Idle."));
  return sb.toString();
 }

 private static Integer parseIntField(String json, String key) {
  Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)").matcher(json);
  if (!m.find()) return null;
  try { return Integer.parseInt(m.group(1)); } catch (Exception ignored) { return null; }
 }
 private static Long parseLongField(String json, String key) {
  Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)").matcher(json);
  if (!m.find()) return null;
  try { return Long.parseLong(m.group(1)); } catch (Exception ignored) { return null; }
 }
 private static Boolean parseBoolField(String json, String key) {
  Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)", Pattern.CASE_INSENSITIVE).matcher(json);
  if (!m.find()) return null;
  return Boolean.parseBoolean(m.group(1));
 }
}
