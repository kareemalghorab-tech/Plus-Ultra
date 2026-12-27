package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java CSV, JSON, and legacy v0.1 serializer/parser (Locale.US safe, zero external deps).
 */
class DataCodec {
 static final String CSV_HEADER =
  "timestamp,hour,weekend,saver,screen_on,temp_c,prev_rate,rate,duration_min,level_start,level_end,estimated,net_type,thermal,screen_frac,voltage_mv,charge_uah,wifi_rssi,cell_level,mixed,mah_hr";

 static List<Model.Point> parseLegacyV1(String raw) {
  List<Model.Point> out = new ArrayList<>();
  if (raw == null || raw.isEmpty()) return out;
  for (String row : raw.split(";")) {
   if (row == null || row.trim().isEmpty()) continue;
   String[] a = row.trim().split(",");
   if (a.length < 4) continue;
   try {
    int hour = Integer.parseInt(a[0].trim());
    int saver = Integer.parseInt(a[1].trim());
    double prev = Double.parseDouble(a[2].trim());
    double rate = Double.parseDouble(a[3].trim());
    if (hour >= 0 && hour <= 23 && Double.isFinite(rate) && rate >= 0 && rate<=Model.MAX_RATE) {
     out.add(new Model.Point(hour, saver, prev, rate));
    }
   } catch (NumberFormatException ignored) {
   }
  }
  return out;
 }

 static String toCsv(List<Model.Point> rows) {
  StringBuilder sb = new StringBuilder();
  sb.append(CSV_HEADER).append('\n');
  if (rows == null) return sb.toString();
  for (Model.Point p : rows) {
   if (p == null) continue;
   sb.append(p.timestamp).append(',')
     .append(p.hour).append(',')
     .append(p.weekend).append(',')
     .append(p.saver).append(',')
     .append(p.screenOn).append(',')
     .append(Double.isFinite(p.tempC) ? fmt(p.tempC, 1) : "").append(',')
     .append(p.previous >= 0 ? fmt(p.previous, 3) : "").append(',')
     .append(fmt(p.rate, 3)).append(',')
     .append(p.durationMin).append(',')
     .append(p.levelStart).append(',')
     .append(p.levelEnd).append(',')
     .append(p.estimated >= 0 ? fmt(p.estimated, 3) : "").append(',')
     .append(p.netType).append(',')
     .append(p.thermal).append(',').append(p.screenOnFrac).append(',').append(p.voltageMv).append(',').append(p.chargeUah).append(',').append(p.wifiRssi).append(',').append(p.cellLevel).append(',').append(p.mixedFlag).append(',').append(p.mahHr)
     .append('\n');
  }
  return sb.toString();
 }

 static List<Model.Point> fromCsv(String csv) {
  List<Model.Point> out = new ArrayList<>();
  if (csv == null || csv.trim().isEmpty()) return out;
  String[] lines = csv.replace("\r\n", "\n").replace('\r', '\n').split("\n");
  for (String raw : lines) {
   String line = raw.trim();
   if (line.isEmpty() || line.startsWith("timestamp") || line.startsWith("hour")) continue;
   String[] a = line.split(",", -1);
   try {
    if (a.length >= 8) {
     long ts = parseLong(a[0], 0L);
     int hour = parseInt(a[1], -1);
     int weekend = parseInt(a[2], -1);
     int saver = parseInt(a[3], 0);
     int screenOn = parseInt(a[4], -1);
     double tempC = parseDoubleOrNaN(a[5]);
     double prev = parseDoubleOrDefault(a[6], -1);
     double rate = parseDoubleOrNaN(a[7]);
     int dur = a.length > 8 ? parseInt(a[8], 0) : 0;
     int lStart = a.length > 9 ? parseInt(a[9], -1) : -1;
     int lEnd = a.length > 10 ? parseInt(a[10], -1) : -1;
     double est = a.length > 11 ? parseDoubleOrDefault(a[11], -1) : -1;
     int net = a.length > 12 ? parseInt(a[12], -1) : -1;
     int thermal = a.length > 13 ? parseInt(a[13], -1) : -1;
     if (hour >= 0 && hour <= 23 && Double.isFinite(rate) && rate >= 0 && rate<=Model.MAX_RATE) {
      out.add(new Model.Point(ts, hour, weekend, saver, screenOn, tempC, prev, rate, dur, lStart, lEnd, est, net, thermal,
      a.length>14?parseDoubleOrDefault(a[14],-1):-1,a.length>15?parseInt(a[15],-1):-1,a.length>16?parseLong(a[16],-1):-1,a.length>17?parseInt(a[17],Integer.MIN_VALUE):Integer.MIN_VALUE,a.length>18?parseInt(a[18],-1):-1,a.length>19?parseInt(a[19],0):0,a.length>20?parseDoubleOrDefault(a[20],-1):-1));
     }
    } else if (a.length == 4) {
     int hour = parseInt(a[0], -1);
     int saver = parseInt(a[1], 0);
     double prev = parseDoubleOrDefault(a[2], -1);
     double rate = parseDoubleOrNaN(a[3]);
     if (hour >= 0 && hour <= 23 && Double.isFinite(rate) && rate >= 0 && rate<=Model.MAX_RATE) {
      out.add(new Model.Point(hour, saver, prev, rate));
     }
    }
   } catch (Exception ignored) {
   }
  }
  return out;
 }

 static String toJson(List<Model.Point> rows) {
  StringBuilder sb = new StringBuilder();
  sb.append("{\n  \"app\": \"PulseK\",\n  \"schema\": 3,\n  \"samples\": [\n");
  if (rows != null) {
   boolean first = true;
   for (Model.Point p : rows) {
    if (p == null) continue;
    if (!first) sb.append(",\n");
    first = false;
    sb.append("    {")
      .append("\"t\":").append(p.timestamp)
      .append(",\"h\":").append(p.hour)
      .append(",\"w\":").append(p.weekend)
      .append(",\"s\":").append(p.saver)
      .append(",\"sc\":").append(p.screenOn)
      .append(",\"tc\":").append(Double.isFinite(p.tempC) ? fmt(p.tempC, 1) : "null")
      .append(",\"p\":").append(p.previous >= 0 ? fmt(p.previous, 3) : "null")
      .append(",\"r\":").append(fmt(p.rate, 3))
      .append(",\"d\":").append(p.durationMin)
      .append(",\"ls\":").append(p.levelStart)
      .append(",\"le\":").append(p.levelEnd)
      .append(",\"e\":").append(p.estimated >= 0 ? fmt(p.estimated, 3) : "null")
      .append(",\"nt\":").append(p.netType)
      .append(",\"th\":").append(p.thermal).append(",\"sf\":").append(p.screenOnFrac).append(",\"mv\":").append(p.voltageMv).append(",\"uah\":").append(p.chargeUah).append(",\"rssi\":").append(p.wifiRssi).append(",\"cell\":").append(p.cellLevel).append(",\"mix\":").append(p.mixedFlag).append(",\"mh\":").append(p.mahHr)
      .append('}');
   }
  }
  sb.append("\n  ]\n}\n");
  return sb.toString();
 }

 static List<Model.Point> fromJson(String json) {
  List<Model.Point> out = new ArrayList<>();
  if (json == null || json.trim().isEmpty()) return out;
  int arrStart = json.indexOf('[');
  int arrEnd = json.lastIndexOf(']');
  if (arrStart < 0 || arrEnd <= arrStart) return out;
  String body = json.substring(arrStart + 1, arrEnd);
  int idx = 0;
  while (idx < body.length()) {
   int objStart = body.indexOf('{', idx);
   if (objStart < 0) break;
   int objEnd = body.indexOf('}', objStart + 1);
   if (objEnd < 0) break;
   String obj = body.substring(objStart + 1, objEnd);
   idx = objEnd + 1;
   Map<String, String> m = parseFlatObject(obj);
   if (!m.containsKey("h") || !m.containsKey("r")) continue;
   try {
    long ts = parseLong(m.get("t"), 0L);
    int hour = parseInt(m.get("h"), -1);
    int weekend = parseInt(m.get("w"), -1);
    int saver = parseInt(m.get("s"), 0);
    int screenOn = parseInt(m.get("sc"), -1);
    double tempC = parseDoubleOrNaN(m.get("tc"));
    double prev = parseDoubleOrDefault(m.get("p"), -1);
    double rate = parseDoubleOrNaN(m.get("r"));
    int dur = parseInt(m.get("d"), 0);
    int lStart = parseInt(m.get("ls"), -1);
    int lEnd = parseInt(m.get("le"), -1);
    double est = parseDoubleOrDefault(m.get("e"), -1);
    int net = parseInt(m.get("nt"), -1);
    int thermal = parseInt(m.get("th"), -1);
    if (hour >= 0 && hour <= 23 && Double.isFinite(rate) && rate >= 0 && rate<=Model.MAX_RATE) {
     out.add(new Model.Point(ts, hour, weekend, saver, screenOn, tempC, prev, rate, dur, lStart, lEnd, est, net, thermal,
      parseDoubleOrDefault(m.get("sf"),-1),parseInt(m.get("mv"),-1),parseLong(m.get("uah"),-1),parseInt(m.get("rssi"),Integer.MIN_VALUE),parseInt(m.get("cell"),-1),parseInt(m.get("mix"),0),parseDoubleOrDefault(m.get("mh"),-1)));
    }
   } catch (Exception ignored) {
   }
  }
  return out;
 }

 static List<Model.Point> parseAuto(String content) {
  if (content == null) return Collections.emptyList();
  String trimmed = content.trim();
  if (trimmed.isEmpty()) return Collections.emptyList();
  if (trimmed.startsWith("{") || trimmed.startsWith("[")) return fromJson(trimmed);
  if (trimmed.contains(";") && !trimmed.contains("\n")) return parseLegacyV1(trimmed);
  return fromCsv(trimmed);
 }

 private static Map<String, String> parseFlatObject(String obj) {
  Map<String, String> map = new HashMap<>();
  for (String part : obj.split(",")) {
   int colon = part.indexOf(':');
   if (colon <= 0) continue;
   String k = unquote(part.substring(0, colon).trim());
   String v = unquote(part.substring(colon + 1).trim());
   if (!v.equalsIgnoreCase("null")) map.put(k, v);
  }
  return map;
 }

 private static String unquote(String s) {
  if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
   return s.substring(1, s.length() - 1);
  }
  return s;
 }

 private static String fmt(double v, int digits) {
  return String.format(Locale.US, "%." + digits + "f", v);
 }

 private static int parseInt(String s, int def) {
  if (s == null || s.trim().isEmpty()) return def;
  try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return def; }
 }

 private static long parseLong(String s, long def) {
  if (s == null || s.trim().isEmpty()) return def;
  try { return Long.parseLong(s.trim()); } catch (NumberFormatException e) { return def; }
 }

 private static double parseDoubleOrNaN(String s) {
  if (s == null || s.trim().isEmpty()) return Double.NaN;
  try { return Double.parseDouble(s.trim()); } catch (NumberFormatException e) { return Double.NaN; }
 }

 private static double parseDoubleOrDefault(String s, double def) {
  double v = parseDoubleOrNaN(s);
  return Double.isFinite(v) ? v : def;
 }
}
