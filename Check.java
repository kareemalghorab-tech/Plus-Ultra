package eg.kareem.pulse;

import java.util.*;

class Check {
 private static int passed = 0;

 private static void check(boolean cond, String name) {
  if (!cond) throw new AssertionError("FAILED: " + name);
  passed++;
 }

 private static void checkClose(double a, double b, double eps, String name) {
  check(Math.abs(a - b) <= eps, name + " (got " + a + ", expected " + b + ")");
 }

 public static void main(String[] args) {
  // 1. Cold start (< 12 samples)
  List<Model.Point> rows = new ArrayList<>();
  Model.Point q = new Model.Point(0, 0, 3, 0);
  for (int i = 0; i < 11; i++) rows.add(new Model.Point(12, 1, 7, 9));
  check(Model.estimate(rows, q) == -1, "cold start returns -1");
  check("none".equals(Model.forecast(rows, q, 60).confidence), "cold start confidence is none");

  // 2. Circular hour wraparound (hour 23 close to hour 0)
  for (int i = 0; i < 5; i++) rows.add(new Model.Point(23, 0, 3, 2));
  checkClose(Model.estimate(rows, q), 2.0, 1e-6, "circular midnight wraparound");
  checkClose(Model.estimate(rows, rows.get(0)), 9.0, 1e-6, "exact noon saver match");

  // 3. Outlier clamping
  Model.Point extreme = new Model.Point(14, 0, 10, 120.0);
  checkClose(extreme.rate, Model.MAX_RATE, 1e-6, "outlier clamped to MAX_RATE");
  Model.Point neg = new Model.Point(14, 0, -5, -3);
  checkClose(neg.rate, 0.0, 1e-6, "negative rate clamped to 0");

  // 4. Time remaining calculation
  checkClose(Model.estimateMinutes(60, 20, 10.0), 240.0, 1e-6, "minutes to 20%");
  checkClose(Model.estimateMinutes(60, 0, 10.0), 360.0, 1e-6, "minutes to 0%");
  check(Model.estimateMinutes(20, 20, 10.0) == -1, "already at 20% returns -1");
  check(Model.estimateMinutes(80, 20, 0.05) == -1, "tiny rate returns -1");

  // 5. Weekend & temperature & screen-on features influence prediction
  List<Model.Point> rich = new ArrayList<>();
  long now = 1_760_000_000_000L;
  for (int i = 0; i < 6; i++) {
   rich.add(new Model.Point(now - i * 3600_000L, 15, 0, 0, 1, 36.0, 6.0, 8.0, 30, 70, 66, 7.8));
  }
  for (int i = 0; i < 6; i++) {
   rich.add(new Model.Point(now - i * 3600_000L, 15, 1, 0, 0, 26.0, 6.0, 2.0, 30, 70, 69, 2.2));
  }
  Model.Point hotScreenOn = new Model.Point(now + 1000L, 15, 0, 0, 1, 36.0, 6.0, 0, 0, -1, -1, -1);
  Model.Point coolScreenOff = new Model.Point(now + 1000L, 15, 1, 0, 0, 26.0, 6.0, 0, 0, -1, -1, -1);
  Model.Forecast fHot = Model.forecast(rich, hotScreenOn, 70);
  Model.Forecast fCool = Model.forecast(rich, coolScreenOff, 70);
  check(fHot.rate > 6.5 && fCool.rate < 3.5, "rich features separate hot screen-on vs cool screen-off");
  check(fHot.minutesTo20 > 0 && fHot.minutesTo20 < fCool.minutesTo20, "forecast time reflects drain rate");

  // 6. Recency weighting favors newer samples when features match
  List<Model.Point> recRows = new ArrayList<>();
  long oldTs = now - 60L * 86400_000L;
  for (int i = 0; i < 6; i++) {
   recRows.add(new Model.Point(oldTs, 10, 0, 0, 1, 30.0, 4.0, 10.0, 30, 80, 75, -1));
  }
  for (int i = 0; i < 6; i++) {
   recRows.add(new Model.Point(now - 3600_000L, 10, 0, 0, 1, 30.0, 4.0, 3.0, 30, 80, 78, -1));
  }
  double recPred = Model.estimate(recRows, new Model.Point(now, 10, 0, 0, 1, 30.0, 4.0, 0, 0, -1, -1, -1));
  check(recPred < 5.0, "recency weighting favors recent samples (got " + recPred + ")");

  // 7. Backtest MAE & recorded MAE & hourly profile
  check(Model.backtestMae(rich) == -1, "backtest MAE requires MIN_SAMPLES + 1");
  List<Model.Point> richPlus = new ArrayList<>(rich);
  richPlus.add(new Model.Point(now - 7 * 3600_000L, 15, 0, 0, 1, 36.0, 6.0, 8.0, 30, 70, 66, 7.8));
  richPlus.add(new Model.Point(now - 8 * 3600_000L, 15, 1, 0, 0, 26.0, 6.0, 2.0, 30, 70, 69, 2.2));
  double btMae = Model.backtestMae(richPlus);
  check(btMae >= 0 && btMae < 1.0, "backtest MAE is reasonable (got " + btMae + ")");
  double recMae = Model.recordedMae(rich);
  checkClose(recMae, 0.2, 1e-6, "recorded out-of-sample MAE");
  Model.HourlyStats hs = Model.hourlyProfile(rich);
  check(hs.counts[15] == 12, "hourly profile counts hour 15");
  checkClose(hs.avgRates[15], 5.0, 1e-6, "hourly profile avg rate");
  check(hs.avgRates[3] == -1, "empty hour returns -1");

  // 8. Egyptian weekend helper (Fri/Sat)
  check(Model.isWeekendDay(Calendar.FRIDAY) == 1, "Friday is weekend");
  check(Model.isWeekendDay(Calendar.SATURDAY) == 1, "Saturday is weekend");
  check(Model.isWeekendDay(Calendar.SUNDAY) == 0, "Sunday is weekday");

  // 9. DataCodec CSV roundtrip
  String csv = DataCodec.toCsv(rich);
  List<Model.Point> fromCsv = DataCodec.fromCsv(csv);
  check(fromCsv.size() == rich.size(), "CSV roundtrip count");
  checkClose(fromCsv.get(0).tempC, 36.0, 1e-6, "CSV tempC preserved");
  checkClose(fromCsv.get(0).estimated, 7.8, 1e-6, "CSV estimated preserved");
  check(fromCsv.get(0).levelStart == 70 && fromCsv.get(0).levelEnd == 66, "CSV levels preserved");

  // 10. DataCodec JSON roundtrip
  String json = DataCodec.toJson(rich);
  List<Model.Point> fromJson = DataCodec.fromJson(json);
  check(fromJson.size() == rich.size(), "JSON roundtrip count");
  checkClose(fromJson.get(6).rate, 2.0, 1e-6, "JSON rate preserved");
  check(fromJson.get(6).weekend == 1 && fromJson.get(6).screenOn == 0, "JSON flags preserved");

  // 11. Legacy v0.1 migration & auto-detect & malformed rows
  String legacy = "22,0,3.5,4.2;bad,row;23,1,2.0,1.5;25,0,1.0,1.0;";
  List<Model.Point> parsedLegacy = DataCodec.parseAuto(legacy);
  check(parsedLegacy.size() == 2, "legacy v0.1 skips malformed/out-of-range rows");
  check(parsedLegacy.get(0).hour == 22 && parsedLegacy.get(1).saver == 1, "legacy v0.1 values");
  check(Double.isNaN(parsedLegacy.get(0).tempC), "legacy v0.1 missing tempC is NaN");

  // 12. Auto-detect CSV and JSON
  check(DataCodec.parseAuto(csv).size() == rich.size(), "parseAuto detects CSV");
  check(DataCodec.parseAuto(json).size() == rich.size(), "parseAuto detects JSON");

  java.lang.System.out.println(passed + " checks passed");
 }
}
