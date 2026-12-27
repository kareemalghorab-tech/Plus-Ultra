package eg.kareem.pulse;

import java.util.*;

class StudyTest {
 public static void main(String[] args) {
  // 1) Empty history gives baseline Reddit tips
  StudyEngine.Report empty = StudyEngine.analyze(Collections.emptyList(), 12, Double.NaN, 0, false);
  if (!StudyEngine.isRecommended(empty, "wifi_scan_off") || !StudyEngine.isRecommended(empty, "manual_battery_protect")) {
   throw new AssertionError("Empty report missing baseline tips");
  }

  // 2) Cellular drain penalty detected
  List<Model.Point> cellRows = new ArrayList<>();
  for (int i = 0; i < 4; i++) {
   cellRows.add(new Model.Point(i * 1800000L, 14, 0, 0, 1, 31.0, -1, 6.5, 30, 80, 78, -1, 1, 0));
   cellRows.add(new Model.Point((i + 10) * 1800000L, 14, 0, 0, 1, 31.0, -1, 10.5, 30, 78, 74, -1, 2, 0));
  }
  StudyEngine.Report cellRep = StudyEngine.analyze(cellRows, 14, 31.0, 0, false);
  if (!"cellular".equals(cellRep.dominantSource)) throw new AssertionError("Expected cellular dominant source, got " + cellRep.dominantSource);
  if (!StudyEngine.isRecommended(cellRep, "manual_5g_4g") || !StudyEngine.isRecommended(cellRep, "mobile_data_idle_off")) {
   throw new AssertionError("Expected cellular tips recommended");
  }
  if (!cellRep.isPeakHour(14)) throw new AssertionError("Expected hour 14 as peak hour");

  // 3) Standby drain detected
  List<Model.Point> stbRows = new ArrayList<>();
  for (int i = 0; i < 4; i++) {
   stbRows.add(new Model.Point(i * 1800000L, 3, 0, 0, 0, 29.0, -1, 3.8, 30, 90, 88, -1, 1, 0));
  }
  StudyEngine.Report stbRep = StudyEngine.analyze(stbRows, 3, 29.0, 0, true);
  if (!"standby".equals(stbRep.dominantSource)) throw new AssertionError("Expected standby dominant source, got " + stbRep.dominantSource);
  if (!StudyEngine.isRecommended(stbRep, "manual_deep_sleep") || !StudyEngine.isRecommended(stbRep, "manual_print_service")) {
   throw new AssertionError("Expected standby tips recommended");
  }

  // 4) Smart PowerRule thermal & peak hour tests
  if (PowerRule.smartTier(80, false, 3, 3, 40.0, 0, 3, 0, -1, 1, true) != 2) {
   throw new AssertionError("Heat >= 39C must trigger tier 2");
  }
  if (PowerRule.smartTier(80, false, 3, 3, 31.0, 2, 3, 0, -1, 1, true) != 2) {
   throw new AssertionError("Thermal status MODERATE must trigger tier 2");
  }
  if (PowerRule.smartTier(35, false, 3, 3, 31.0, 0, 3, 0, 80, 1, true) != 2) {
   throw new AssertionError("Runway <= 90m to 20% must trigger tier 2");
  }
  if (PowerRule.smartTier(40, false, 3, 3, 31.0, 0, 12.0, 3, -1, 1, true) != 2) {
   throw new AssertionError("Predictive peak hour >=11 with level <=45 must trigger tier 2");
  }
  if (PowerRule.smartTier(80, true, 12, 12, 42.0, 3, 15.0, 5, 30, 2, true) != 0) {
   throw new AssertionError("Plugged in must always return tier 0");
  }
  // Hysteresis holds tier 2 when temp cools slightly above 36.5
  if (PowerRule.smartTier(80, false, 3, 3, 37.0, 0, 3, 0, -1, 2, true) != 2) {
   throw new AssertionError("Thermal hysteresis must hold tier 2 at 37.0C");
  }

  // 5) DataCodec round-trip preserves netType and thermal
  String csv = DataCodec.toCsv(cellRows);
  List<Model.Point> fromCsv = DataCodec.fromCsv(csv);
  if (fromCsv.size() != cellRows.size() || fromCsv.get(5).netType != 2 || fromCsv.get(4).netType != 1) {
   throw new AssertionError("CSV round-trip failed for netType");
  }
  String json = DataCodec.toJson(cellRows);
  List<Model.Point> fromJson = DataCodec.fromJson(json);
  if (fromJson.size() != cellRows.size() || fromJson.get(5).netType != 2 || fromJson.get(4).netType != 1) {
   throw new AssertionError("JSON round-trip failed for netType");
  }

  System.out.println("StudyEngine & smart PowerRule OK");
 }
}
