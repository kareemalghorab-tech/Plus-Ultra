package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java unit tests for Pulse K Save 2.0 (AutoModeRule, LocalMl, ExperimentEngine,
 * AdaptiveAi hibernation & per-app delta, BackupCodec round-trip, and expanded PowerModes).
 */
public class V20Test {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  testPowerModes();
  testAutoModeRule();
  testLocalMl();
  testExperimentEngine();
  testAdaptiveAiV2();
  testBackupCodec();
  System.out.println("V20Test OK (" + passed + " checks)");
 }

 private static void testPowerModes() {
  ok(PowerMode.ALL.length == 13, "expected 13 modes in ALL");
  ok(PowerMode.of(PowerMode.POCKET).keep120Hz, "Pocket keeps 120Hz");
  ok(PowerMode.of(PowerMode.COMMUTE).keep120Hz, "Commute keeps 120Hz");
  ok(PowerMode.of(PowerMode.DYNAMIC).keep120Hz, "Dynamic keeps 120Hz");
  ok(PowerMode.of(PowerMode.PREDICTIVE).keep120Hz, "Predictive keeps 120Hz");
  ok(PowerMode.of(PowerMode.NIGHT).keep120Hz, "Night keeps 120Hz");
  ok(!PowerMode.of(PowerMode.EXTREME).keep120Hz, "Extreme sacrifices 120Hz");
  ok(PowerMode.normalize(PowerMode.PREDICTIVE) == PowerMode.PREDICTIVE, "normalize keeps PREDICTIVE");
  ok(PowerMode.normalize(99) == PowerMode.AI_AUTOPILOT, "normalize invalid falls back to AI_AUTOPILOT");
 }

 private static void testAutoModeRule() {
  ok(AutoModeRule.inWindow(1, 0, 0, 30, 7, 0), "01:00 in 00:30-07:00");
  ok(AutoModeRule.inWindow(23, 50, 23, 30, 6, 0), "23:50 in wrap window");
  ok(AutoModeRule.inWindow(2, 15, 23, 30, 6, 0), "02:15 in wrap window");
  ok(!AutoModeRule.inWindow(12, 0, 23, 30, 6, 0), "12:00 outside wrap window");

  ok(AutoModeRule.choose(50, true, 2, 0, false, 1, 4, 2.0, 600, 0, 7, true, true, true, PowerMode.DYNAMIC) == PowerMode.DYNAMIC, "plugged returns fallback");
  ok(AutoModeRule.choose(14, false, 14, 0, true, 1, 4, 5.0, 90, 0, 7, true, true, true, PowerMode.DYNAMIC) == PowerMode.EXTREME, "<=15% chooses EXTREME");
  ok(AutoModeRule.choose(65, false, 2, 0, false, 1, 4, 1.0, 900, 0, 7, true, true, true, PowerMode.DYNAMIC) == PowerMode.NIGHT, "night window chooses NIGHT");
  ok(AutoModeRule.choose(70, false, 13, 0, false, 1, 4, 2.0, 800, 0, 7, true, true, true, PowerMode.DYNAMIC) == PowerMode.POCKET, "screen off chooses POCKET");
  ok(AutoModeRule.choose(70, false, 13, 0, true, 2, 1, 5.0, 500, 0, 7, true, true, true, PowerMode.DYNAMIC) == PowerMode.COMMUTE, "weak cell chooses COMMUTE");
  ok(AutoModeRule.choose(60, false, 14, 0, true, 1, 4, 10.5, 100, 0, 7, true, true, true, PowerMode.DYNAMIC) == PowerMode.PREDICTIVE, "high forecast chooses PREDICTIVE");
 }

 private static void testLocalMl() {
  List<Model.Point> rows = new ArrayList<>();
  long baseTs = 1700000000000L;
  for (int i = 0; i < 40; i++) {
   int hour = (i * 3) % 24;
   int scr = (hour >= 8 && hour <= 22) ? 1 : 0;
   int net = (i % 3 == 0) ? 2 : 1;
   int saver = (i % 2 == 0) ? 1 : 0;
   double trueRate = (scr == 1 ? 6.5 : 1.0) + (net == 2 ? 2.5 : 0.0) - (saver == 1 ? 1.5 : 0.0);
   trueRate = Math.max(0.4, trueRate);
   double prev = i == 0 ? 4.0 : rows.get(i - 1).rate;
   rows.add(new Model.Point(baseTs + i * 3600000L, hour, 0, saver, scr, 31.0, prev, trueRate, 60, 80, 74, -1, net, 0));
  }
  LocalMl.ModelState st = LocalMl.evaluateAll(rows);
  ok(st.tests >= 10, "LocalMl ran walk-forward tests");
  ok(st.mae >= 0 && Double.isFinite(st.mae), "LocalMl MAE valid");
  Model.Point q = new Model.Point(0, 14, 0, 0, 1, 31.0, 5.0, 0, 0, -1, -1, -1, 2, 0);
  double pred = LocalMl.predictBest(rows, q, st);
  ok(pred > 0 && pred < 25, "LocalMl prediction in valid range: " + pred);

  LocalMl.Anomaly abn = LocalMl.detectAnomaly(11.0, 4.5);
  ok(abn.abnormal, "anomaly triggered on sharp spike");
  LocalMl.Anomaly norm = LocalMl.detectAnomaly(5.0, 4.5);
  ok(!norm.abnormal, "no anomaly on normal rate");

  List<LocalMl.SlotSummary> slots = LocalMl.bestByTimeSlot(rows);
  ok(slots.size() == 4, "4 daily slots returned");

  StudyEngine.AbResult ab = new StudyEngine.AbResult(1000L, 10, 10, 8.0, 6.0, -25.0, "test", true);
  LocalMl.TimeSavedEstimate ts = LocalMl.estimateTimeSaved(ab, rows);
  ok(ts.minutesPerCharge > 60 && (Lang.ar?"متوسطة":"Medium").equals(ts.accuracy), "time saved estimate positive with medium accuracy");
 }

 private static void testExperimentEngine() {
  Map<String, ExperimentEngine.Record> done = new HashMap<>();
  done.put("wifi_scan_off", new ExperimentEngine.Record("wifi_scan_off", ExperimentEngine.STATUS_KEPT, 1, 5.0, 0, 1, 4.0, -20.0));
  ok("ble_scan_off".equals(ExperimentEngine.nextTipId(done)), "nextTipId skips completed");

  List<Model.Point> rows = new ArrayList<>();
  long start = 1000000L;
  for (int i = 0; i < 6; i++) {
   rows.add(new Model.Point(start - (6 - i) * 3600000L, 14, 0, 0, 0, 30, 3.0, 3.0, 60, 80, 77, -1, 1, 0));
  }
  double base = ExperimentEngine.comparableBaseline(rows, 0, 1, 24);
  ok(Math.abs(base - 3.0) < 0.01, "comparableBaseline matches 3.0");

  ExperimentEngine.Record runKeep = new ExperimentEngine.Record("wifi_scan_off", ExperimentEngine.STATUS_RUNNING, start, 5.0, 0, 1, -1, 0);
  List<Model.Point> afterGood = new ArrayList<>();
  for (int i = 0; i < 4; i++) {
   afterGood.add(new Model.Point(start + (i + 1) * 3600000L, 15, 0, 0, 0, 30, 4.5, 4.5, 60, 75, 71, -1, 1, 0));
  }
  ExperimentEngine.EvalResult evKeep = ExperimentEngine.evaluate(runKeep, afterGood);
  ok(evKeep != null && evKeep.keep && Math.abs(evKeep.updated.deltaPct + 10.0) < 0.1, "keeps tweak on -10% drop");

  List<Model.Point> afterFlat = new ArrayList<>();
  for (int i = 0; i < 4; i++) {
   afterFlat.add(new Model.Point(start + (i + 1) * 3600000L, 15, 0, 0, 0, 30, 5.1, 5.1, 60, 75, 70, -1, 1, 0));
  }
  ExperimentEngine.EvalResult evRev = ExperimentEngine.evaluate(runKeep, afterFlat);
  ok(evRev != null && !evRev.keep, "reverts tweak when drain rises +2%");
 }

 private static void testAdaptiveAiV2() {
  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 4 * 3600000L;
  BatteryStatsParser.AppDrain zombie = new BatteryStatsParser.AppDrain("u0a201", "com.social.zombie", 60.0);
  zombie.wakelockMs = 5 * 60000L;
  BatteryStatsParser.AppDrain wa = new BatteryStatsParser.AppDrain("u0a202", "com.whatsapp", 80.0);
  wa.wakelockMs = 15 * 60000L;
  bs.topApps.add(zombie);
  bs.topApps.add(wa);

  Map<String, Long> fgTotals = new HashMap<>();
  fgTotals.put("com.social.zombie", 30000L); // < 2 min -> Smart Hibernation candidate!
  fgTotals.put("com.whatsapp", 10000L);

  List<AdaptiveAi.Decision> decs = AdaptiveAi.planWithHibernation(
   null, bs, fgTotals, new HashMap<>(), Collections.singleton("com.whatsapp"), new HashSet<>(),
   PowerMode.of(PowerMode.DYNAMIC), 1000L
  );
  ok(decs.size() == 1 && "com.social.zombie".equals(decs.get(0).pkg), "hibernation flags zombie and spares WhatsApp");
  ok(Math.abs(decs.get(0).curMahHr - 15.0) < 0.01, "per-app curMahHr calculated accurately");

  // Per-app delta keeps even if global rate rose!
  AdaptiveAi.ActionRecord rec = new AdaptiveAi.ActionRecord(
   "com.social.zombie", 1, "active", 3.0, 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "hibernation", 15.0, 2.0
  );
  BatteryStatsParser.Report afterGood = new BatteryStatsParser.Report();
  afterGood.timeOnBatteryMs = 4 * 3600000L;
  afterGood.topApps.add(new BatteryStatsParser.AppDrain("u0a201", "com.social.zombie", 20.0)); // 5.0 mAh/hr (-67%)
  AdaptiveAi.Evaluation evKeep = AdaptiveAi.evaluateWithPerApp(rec, new ArrayList<>(), afterGood, 2000L);
  ok(evKeep != null && !evKeep.shouldRollback && AdaptiveAi.STATUS_KEPT.equals(evKeep.updated.status), "per-app drop keeps restriction");

  BatteryStatsParser.Report afterBad = new BatteryStatsParser.Report();
  afterBad.timeOnBatteryMs = 4 * 3600000L;
  afterBad.topApps.add(new BatteryStatsParser.AppDrain("u0a201", "com.social.zombie", 64.0)); // 16.0 mAh/hr (+6%)
  AdaptiveAi.Evaluation evRb = AdaptiveAi.evaluateWithPerApp(rec, new ArrayList<>(), afterBad, 2000L);
  ok(evRb != null && evRb.shouldRollback && AdaptiveAi.STATUS_ROLLED_BACK.equals(evRb.updated.status), "flat/worse per-app rolls back");
 }

 private static void testBackupCodec() {
  List<Model.Point> samples = Collections.singletonList(
   new Model.Point(1700000000000L, 14, 0, 1, 1, 32.5, 4.0, 3.5, 45, 80, 77, 3.8, 2, 1)
  );
  List<ChargeTracker.Session> charges = Collections.singletonList(
   new ChargeTracker.Session(1000L, 5000L, 20, 80, 1000000L, 4000000L, 38.0, 2200, 3000, 1, 4900.0)
  );
  List<AdaptiveAi.ActionRecord> ai = Collections.singletonList(
   new AdaptiveAi.ActionRecord("com.foo.bar", 2, "active", 5.5, 2000L, 4.1, AdaptiveAi.STATUS_KEPT, 0, "سبات، ذكي \"quoted\"", 12.5, 3.2)
  );
  Set<String> wlAdd = new LinkedHashSet<>(Arrays.asList("com.clinic.app"));
  Set<String> wlRem = new LinkedHashSet<>(Arrays.asList("com.example.rem"));
  List<ExperimentEngine.Record> exps = Collections.singletonList(
   new ExperimentEngine.Record("wifi_scan_off", ExperimentEngine.STATUS_KEPT, 3000L, 4.5, 0, 1, 3.8, -15.5)
  );
  String json = BackupCodec.exportJson(samples, charges, ai, wlAdd, wlRem, exps);
  BackupCodec.Bundle parsed = BackupCodec.parse(json);
  ok(parsed.samples.size() == 1, "backup samples round-trip");
  ok(parsed.charges.size() == 1 && parsed.charges.get(0).endLevel == 80, "backup charges round-trip");
  ok(parsed.aiActions.size() == 1 && "سبات، ذكي \"quoted\"".equals(parsed.aiActions.get(0).reason), "backup AI reason escaping round-trip");
  ok(Math.abs(parsed.aiActions.get(0).beforeMahHr - 12.5) < 0.01, "backup AI beforeMahHr round-trip");
  ok(parsed.wlAdded.contains("com.clinic.app") && parsed.wlRemoved.contains("com.example.rem"), "backup whitelist round-trip");
  ok(parsed.experiments.size() == 1 && Math.abs(parsed.experiments.get(0).deltaPct + 15.5) < 0.1, "backup experiments round-trip");
 }
}
