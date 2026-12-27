package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java unified Backup v3 JSON serializer and parser (backward compatible with v1/v2/CSV).
 * Includes device metadata, samples, charges, AI actions, user app policies, whitelist overrides,
 * experiments, settings ownership records, and mode preferences.
 */
class BackupCodec {
 static class Bundle {
  int backupVersion = 4;
  String appVersion = "";
  String deviceModel = "";
  String androidVersion = "";
  String firmwareBuild = "";
  int powerMode = PowerMode.AI_AUTOPILOT;
  int autopilotLevel = AutopilotEngine.LEVEL_RECOMMEND;
  int budgetTargetPct = 20;
  int budgetChargeHour = 22;
  boolean autoModeEnabled = false;
  boolean autoModeLock = false;
  final List<Model.Point> samples = new ArrayList<>();
  final List<ChargeTracker.Session> charges = new ArrayList<>();
  final List<AdaptiveAi.ActionRecord> aiActions = new ArrayList<>();
  final Map<String, String> appPolicies = new LinkedHashMap<>();
  final Set<String> wlAdded = new LinkedHashSet<>();
  final Set<String> wlRemoved = new LinkedHashSet<>();
  final List<ExperimentEngine.Record> experiments = new ArrayList<>();
  final List<SettingsOwnership.Entry> ownership = new ArrayList<>();
 }

 static String exportJson(List<Model.Point> samples,
                          List<ChargeTracker.Session> charges,
                          Collection<AdaptiveAi.ActionRecord> aiActions,
                          Set<String> wlAdded,
                          Set<String> wlRemoved,
                          Collection<ExperimentEngine.Record> experiments) {
  return exportV3(new Bundle(), samples, charges, aiActions, null, wlAdded, wlRemoved, experiments, null);
 }

 static String exportV3(Bundle meta,
                        List<Model.Point> samples,
                        List<ChargeTracker.Session> charges,
                        Collection<AdaptiveAi.ActionRecord> aiActions,
                        Map<String, String> appPolicies,
                        Set<String> wlAdded,
                        Set<String> wlRemoved,
                        Collection<ExperimentEngine.Record> experiments,
                        Collection<SettingsOwnership.Entry> ownership) {
  StringBuilder sb = new StringBuilder();
  sb.append("{\n");
  sb.append("  \"app\": \"PulseK\",\n");
  sb.append("  \"backupVersion\": 4,\n");
  sb.append("  \"appVersion\": ").append(q(meta != null ? meta.appVersion : "3.0")).append(",\n");
  sb.append("  \"deviceModel\": ").append(q(meta != null ? meta.deviceModel : "")).append(",\n");
  sb.append("  \"androidVersion\": ").append(q(meta != null ? meta.androidVersion : "")).append(",\n");
  sb.append("  \"firmwareBuild\": ").append(q(meta != null ? meta.firmwareBuild : "")).append(",\n");
  sb.append("  \"powerMode\": ").append(meta != null ? meta.powerMode : PowerMode.AI_AUTOPILOT).append(",\n");
  sb.append("  \"autopilotLevel\": ").append(meta != null ? meta.autopilotLevel : AutopilotEngine.LEVEL_RECOMMEND).append(",\n");
  sb.append("  \"budgetTargetPct\": ").append(meta != null ? meta.budgetTargetPct : 20).append(",\n");
  sb.append("  \"budgetChargeHour\": ").append(meta != null ? meta.budgetChargeHour : 22).append(",\n");
  sb.append("  \"autoModeEnabled\": ").append(meta != null && meta.autoModeEnabled).append(",\n");
  sb.append("  \"autoModeLock\": ").append(meta != null && meta.autoModeLock).append(",\n");

  String samplesJson = DataCodec.toJson(samples);
  int sa = samplesJson.indexOf('[');
  int sbEnd = samplesJson.lastIndexOf(']');
  sb.append("  \"samples\": ").append((sa >= 0 && sbEnd > sa) ? samplesJson.substring(sa, sbEnd + 1) : "[]").append(",\n");

  sb.append("  \"charges\": [");
  if (charges != null) {
   boolean first = true;
   for (ChargeTracker.Session s : charges) {
    if (s == null) continue;
    if (!first) sb.append(',');
    first = false;
    sb.append("\n    {\"st\":").append(s.startTs).append(",\"et\":").append(s.endTs)
      .append(",\"sl\":").append(s.startLevel).append(",\"el\":").append(s.endLevel)
      .append(",\"su\":").append(s.startUah).append(",\"eu\":").append(s.endUah)
      .append(",\"pt\":").append(Double.isFinite(s.peakTemp) ? fmt(s.peakTemp, 1) : "null")
      .append(",\"am\":").append(s.avgMa).append(",\"mm\":").append(s.maxMa)
      .append(",\"pl\":").append(s.plugType)
      .append(",\"ec\":").append(s.estCapacityMah > 0 ? fmt(s.estCapacityMah, 1) : "null").append('}');
   }
   if (!first) sb.append("\n  ");
  }
  sb.append("],\n");

  sb.append("  \"ai_actions\": [");
  if (aiActions != null) {
   boolean first = true;
   for (AdaptiveAi.ActionRecord a : aiActions) {
    if (a == null || a.pkg == null) continue;
    if (!first) sb.append(',');
    first = false;
    sb.append("\n    {\"pkg\":").append(q(a.pkg)).append(",\"lv\":").append(a.level)
      .append(",\"pb\":").append(q(a.prevBucket)).append(",\"br\":").append(fmt(a.beforeRate, 3))
      .append(",\"at\":").append(a.appliedAt).append(",\"ar\":").append(fmt(a.afterRate, 3))
      .append(",\"st\":").append(q(a.status)).append(",\"cd\":").append(a.cooldownUntil)
      .append(",\"rs\":").append(q(a.reason)).append(",\"bm\":").append(fmt(a.beforeMahHr, 2))
      .append(",\"bw\":").append(fmt(a.beforeWlMinHr, 2)).append('}');
   }
   if (!first) sb.append("\n  ");
  }
  sb.append("],\n");

  sb.append("  \"app_policies\": [");
  if (appPolicies != null) {
   boolean first = true;
   for (Map.Entry<String, String> e : appPolicies.entrySet()) {
    if (!first) sb.append(',');
    first = false;
    sb.append("{\"pkg\":").append(q(e.getKey())).append(",\"pol\":").append(q(e.getValue())).append('}');
   }
  }
  sb.append("],\n");

  sb.append("  \"whitelist_added\": ").append(stringArrayJson(wlAdded)).append(",\n");
  sb.append("  \"whitelist_removed\": ").append(stringArrayJson(wlRemoved)).append(",\n");

  sb.append("  \"experiments\": [");
  if (experiments != null) {
   boolean first = true;
   for (ExperimentEngine.Record r : experiments) {
    if (r == null || r.tipId == null) continue;
    if (!first) sb.append(',');
    first = false;
    sb.append("\n    {\"id\":").append(q(r.tipId)).append(",\"st\":").append(q(r.status))
      .append(",\"ts\":").append(r.startTs).append(",\"et\":").append(r.endTs)
      .append(",\"ba\":").append(fmt(r.beforeAvg, 3)).append(",\"rs\":").append(r.refScreenOn)
      .append(",\"rn\":").append(r.refNetType).append(",\"aa\":").append(fmt(r.afterAvg, 3))
      .append(",\"dp\":").append(fmt(r.deltaPct, 2)).append(",\"sc\":").append(r.sampleCount)
      .append(",\"cf\":").append(q(r.confidence)).append('}');
   }
   if (!first) sb.append("\n  ");
  }
  sb.append("],\n");

  sb.append("  \"settings_ownership\": [");
  if (ownership != null) {
   boolean first = true;
   for (SettingsOwnership.Entry e : ownership) {
    if (e == null || e.key == null) continue;
    if (!first) sb.append(',');
    first = false;
    sb.append("\n    {\"k\":").append(q(e.key)).append(",\"sc\":").append(e.scope)
      .append(",\"ov\":").append(q(e.origValue)).append(",\"cv\":").append(q(e.currentValue))
      .append(",\"lv\":").append(q(e.lastApplied)).append(",\"md\":").append(q(e.mode))
      .append(",\"ut\":").append(e.updatedAt).append(",\"sr\":").append(q(e.source))
      .append(",\"rs\":").append(e.restored).append('}');
   }
   if (!first) sb.append("\n  ");
  }
  sb.append("]\n}\n");
  return sb.toString();
 }

 static Bundle parse(String json) {
  Bundle b = new Bundle();
  if (json == null || json.trim().isEmpty()) return b;
  if (!json.contains("\"backupVersion\"")) {
   b.backupVersion = 1;
   b.samples.addAll(DataCodec.parseAuto(json));
   return b;
  }
  b.backupVersion = parseInt(extractScalar(json, "backupVersion"), 2);
  b.appVersion = unquote(extractScalar(json, "appVersion"));
  b.deviceModel = unquote(extractScalar(json, "deviceModel"));
  b.androidVersion = unquote(extractScalar(json, "androidVersion"));
  b.firmwareBuild = unquote(extractScalar(json, "firmwareBuild"));
  b.powerMode = PowerMode.normalize(parseInt(extractScalar(json, "powerMode"), PowerMode.AI_AUTOPILOT));
  b.autopilotLevel = parseInt(extractScalar(json, "autopilotLevel"), AutopilotEngine.LEVEL_RECOMMEND);
  b.budgetTargetPct = parseInt(extractScalar(json, "budgetTargetPct"), 20);
  b.budgetChargeHour = parseInt(extractScalar(json, "budgetChargeHour"), 22);
  b.autoModeEnabled = "true".equalsIgnoreCase(extractScalar(json, "autoModeEnabled"));
  b.autoModeLock = "true".equalsIgnoreCase(extractScalar(json, "autoModeLock"));

  String sArr = extractArray(json, "samples");
  if (sArr != null) b.samples.addAll(DataCodec.fromJson(sArr));

  String cArr = extractArray(json, "charges");
  if (cArr != null) {
   for (String obj : splitObjects(cArr)) {
    Map<String, String> m = parseObj(obj);
    long st = parseLong(m.get("st"), 0), et = parseLong(m.get("et"), 0);
    if (et <= st) continue;
    b.charges.add(new ChargeTracker.Session(st, et, parseInt(m.get("sl"), 0), parseInt(m.get("el"), 0),
     parseLong(m.get("su"), -1), parseLong(m.get("eu"), -1), parseDoubleOrNaN(m.get("pt")),
     parseInt(m.get("am"), -1), parseInt(m.get("mm"), -1), parseInt(m.get("pl"), 0),
     parseDoubleOrDefault(m.get("ec"), -1)));
   }
  }

  String aArr = extractArray(json, "ai_actions");
  if (aArr != null) {
   for (String obj : splitObjects(aArr)) {
    Map<String, String> m = parseObj(obj);
    String pkg = m.get("pkg"), status = m.get("st");
    if (pkg == null || pkg.isEmpty() || status == null || status.isEmpty()) continue;
    b.aiActions.add(new AdaptiveAi.ActionRecord(pkg, parseInt(m.get("lv"), 1), m.getOrDefault("pb", ""),
     parseDoubleOrDefault(m.get("br"), -1), parseLong(m.get("at"), 0), parseDoubleOrDefault(m.get("ar"), -1),
     status, parseLong(m.get("cd"), 0), m.getOrDefault("rs", ""),
     parseDoubleOrDefault(m.get("bm"), -1), parseDoubleOrDefault(m.get("bw"), -1)));
   }
  }

  String polArr = extractArray(json, "app_policies");
  if (polArr != null) {
   for (String obj : splitObjects(polArr)) {
    Map<String, String> m = parseObj(obj);
    String pkg = m.get("pkg"), pol = m.get("pol");
    if (pkg != null && !pkg.isEmpty() && AppPolicy.isValidPolicy(pol)) b.appPolicies.put(pkg, pol);
   }
  }

  b.wlAdded.addAll(parseStringArray(extractArray(json, "whitelist_added")));
  b.wlRemoved.addAll(parseStringArray(extractArray(json, "whitelist_removed")));

  String eArr = extractArray(json, "experiments");
  if (eArr != null) {
   for (String obj : splitObjects(eArr)) {
    Map<String, String> m = parseObj(obj);
    String id = m.get("id"), st = m.get("st");
    if (id == null || id.isEmpty() || st == null || st.isEmpty()) continue;
    b.experiments.add(new ExperimentEngine.Record(id, st, parseLong(m.get("ts"), 0), parseLong(m.get("et"), 0),
     parseDoubleOrDefault(m.get("ba"), -1), parseInt(m.get("rs"), -1), parseInt(m.get("rn"), -1),
     parseDoubleOrDefault(m.get("aa"), -1), parseDoubleOrDefault(m.get("dp"), 0),
     parseInt(m.get("sc"), 0), m.getOrDefault("cf", "low")));
   }
  }

  String oArr = extractArray(json, "settings_ownership");
  if (oArr != null) {
   for (String obj : splitObjects(oArr)) {
    Map<String, String> m = parseObj(obj);
    String k = m.get("k");
    if (k == null || k.isEmpty()) continue;
    b.ownership.add(new SettingsOwnership.Entry(k, parseInt(m.get("sc"), 0),
     m.getOrDefault("ov", ""), m.getOrDefault("cv", ""), m.getOrDefault("lv", ""),
     m.getOrDefault("md", SettingsOwnership.MODE_DISABLED), parseLong(m.get("ut"), 0),
     m.getOrDefault("sr", SettingsOwnership.SRC_USER), "true".equalsIgnoreCase(m.get("rs"))));
   }
  }
  return b;
 }

 private static String extractScalar(String json, String key) {
  String needle = "\"" + key + "\"";
  int k = json.indexOf(needle);
  if (k < 0) return "";
  int colon = json.indexOf(':', k + needle.length());
  if (colon < 0) return "";
  int i = colon + 1;
  while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
  if (i >= json.length()) return "";
  if (json.charAt(i) == '"') {
   int[] next = new int[1];
   return "\"" + readQuoted(json, i, next) + "\"";
  }
  int start = i;
  while (i < json.length() && json.charAt(i) != ',' && json.charAt(i) != '\n' && json.charAt(i) != '}') i++;
  return json.substring(start, i).trim();
 }

 private static String extractArray(String json, String key) {
  String needle = "\"" + key + "\"";
  int k = json.indexOf(needle);
  if (k < 0) return null;
  int colon = json.indexOf(':', k + needle.length());
  if (colon < 0) return null;
  int start = json.indexOf('[', colon + 1);
  if (start < 0) return null;
  int depth = 0; boolean inStr = false, esc = false;
  for (int i = start; i < json.length(); i++) {
   char ch = json.charAt(i);
   if (inStr) { if (esc) esc = false; else if (ch == '\\') esc = true; else if (ch == '"') inStr = false; continue; }
   if (ch == '"') inStr = true;
   else if (ch == '[') depth++;
   else if (ch == ']') { depth--; if (depth == 0) return json.substring(start, i + 1); }
  }
  return null;
 }

 private static List<String> splitObjects(String arr) {
  List<String> out = new ArrayList<>();
  int depth = 0, objStart = -1; boolean inStr = false, esc = false;
  for (int i = 0; i < arr.length(); i++) {
   char ch = arr.charAt(i);
   if (inStr) { if (esc) esc = false; else if (ch == '\\') esc = true; else if (ch == '"') inStr = false; continue; }
   if (ch == '"') inStr = true;
   else if (ch == '{') { if (depth == 0) objStart = i + 1; depth++; }
   else if (ch == '}') { depth--; if (depth == 0 && objStart >= 0) { out.add(arr.substring(objStart, i)); objStart = -1; } }
  }
  return out;
 }

 private static Map<String, String> parseObj(String obj) {
  Map<String, String> map = new HashMap<>();
  int n = obj.length(), i = 0;
  while (i < n) {
   while (i < n && (Character.isWhitespace(obj.charAt(i)) || obj.charAt(i) == ',')) i++;
   if (i >= n || obj.charAt(i) != '"') break;
   int[] next = new int[1];
   String key = readQuoted(obj, i, next); i = next[0];
   while (i < n && Character.isWhitespace(obj.charAt(i))) i++;
   if (i >= n || obj.charAt(i) != ':') break;
   i++;
   while (i < n && Character.isWhitespace(obj.charAt(i))) i++;
   if (i >= n) break;
   if (obj.charAt(i) == '"') {
    String val = readQuoted(obj, i, next); i = next[0];
    map.put(key, val);
   } else {
    int start = i;
    while (i < n && obj.charAt(i) != ',') i++;
    String val = obj.substring(start, i).trim();
    if (!"null".equalsIgnoreCase(val)) map.put(key, val);
   }
  }
  return map;
 }

 private static List<String> parseStringArray(String arr) {
  List<String> out = new ArrayList<>();
  if (arr == null) return out;
  int i = 0;
  while (i < arr.length()) {
   if (arr.charAt(i) == '"') {
    int[] next = new int[1];
    String s = readQuoted(arr, i, next);
    if (!s.isEmpty()) out.add(s);
    i = next[0];
   } else i++;
  }
  return out;
 }

 private static String readQuoted(String s, int start, int[] nextPos) {
  StringBuilder sb = new StringBuilder();
  int i = start + 1;
  while (i < s.length()) {
   char ch = s.charAt(i++);
   if (ch == '\\' && i < s.length()) {
    char e = s.charAt(i++);
    if (e == 'n') sb.append('\n'); else if (e == 'r') sb.append('\r'); else if (e == 't') sb.append('\t');
    else sb.append(e);
   } else if (ch == '"') break;
   else sb.append(ch);
  }
  nextPos[0] = i;
  return sb.toString();
 }

 private static String stringArrayJson(Set<String> items) {
  StringBuilder sb = new StringBuilder("[");
  if (items != null) {
   boolean first = true;
   for (String s : items) {
    if (s == null || s.isEmpty()) continue;
    if (!first) sb.append(',');
    first = false;
    sb.append(q(s));
   }
  }
  sb.append(']');
  return sb.toString();
 }

 private static String unquote(String s) {
  if (s != null && s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length() - 1);
  return s == null ? "" : s;
 }

 private static String q(String s) {
  StringBuilder sb = new StringBuilder("\"");
  if (s != null) {
   for (int i = 0; i < s.length(); i++) {
    char ch = s.charAt(i);
    if (ch == '"') sb.append("\\\"");
    else if (ch == '\\') sb.append("\\\\");
    else if (ch == '\n') sb.append("\\n");
    else if (ch == '\r') sb.append("\\r");
    else if (ch == '\t') sb.append("\\t");
    else sb.append(ch);
   }
  }
  sb.append('"');
  return sb.toString();
 }

 private static String fmt(double v, int digits) {
  return Double.isFinite(v) ? String.format(Locale.US, "%." + digits + "f", v) : "-1";
 }
 private static int parseInt(String s, int def) {
  try { return (s == null || s.isEmpty()) ? def : Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
 }
 private static long parseLong(String s, long def) {
  try { return (s == null || s.isEmpty()) ? def : Long.parseLong(s.trim()); } catch (Exception e) { return def; }
 }
 private static double parseDoubleOrNaN(String s) {
  try { return (s == null || s.isEmpty()) ? Double.NaN : Double.parseDouble(s.trim()); } catch (Exception e) { return Double.NaN; }
 }
 private static double parseDoubleOrDefault(String s, double def) {
  double v = parseDoubleOrNaN(s);
  return Double.isFinite(v) ? v : def;
 }
}
