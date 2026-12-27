package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java comprehensive test suite for Pulse K Save 2.2:
 * IntervalEngine, BatteryStatsParser v2.2 + diff, SettingsOwnership, AppPolicy,
 * Ultra Battery 120Hz, AutoModeRule guards, LocalMl windows/drift, ExperimentEngine,
 * SavingsCalculator, ChatGptBridge strict schema, and BackupCodec v3.
 */
public class V22Test {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  testIntervalEngine();
  testBatteryStatsV22();
  testSettingsOwnership();
  testAppPolicyAndSamsungHealth();
  testUltra120HzAndAutoGuards();
  testLocalMlV22();
  testExperimentEngineV22();
  testSavingsCalculator();
  testChatGptBridge();
  testBackupV3();
  System.out.println("V22Test OK (" + passed + " checks)");
 }

 private static void testIntervalEngine() {
  long t0 = 1700000000000L;
  long t1 = t0 + 60 * 60000L;
  List<IntervalEngine.ScreenEvent> evs = Arrays.asList(
   new IntervalEngine.ScreenEvent(t0 + 10 * 60000L, true),
   new IntervalEngine.ScreenEvent(t0 + 40 * 60000L, false)
  );
  // 30m ON, 30m OFF -> fraction 0.50 -> MIXED (NOT mislabeled screen_off even though ended off!)
  IntervalEngine.IntervalResult ir = IntervalEngine.evaluateInterval(
   t0, t1, 10000, 10000 + 3600000L, 80, 75, 4000000L, 3750000L,
   false, false, false, false, evs, true, 1, 2
  );
  ok(ir.valid, "valid mixed interval");
  ok(ir.screenClass == IntervalEngine.CLASS_MIXED, "50% screen classified as MIXED");
  ok(Math.abs(ir.screenOnFraction - 0.5) < 0.01, "exact screen fraction 0.5");
  ok(ir.networkClass == IntervalEngine.NET_MIXED, "wifi->cell classified as NET_MIXED");
  ok(Math.abs(ir.mahPerHr - 250.0) < 0.1, "mah/hr = 250");
  ok("high".equals(ir.confidence), "60m with events + counter = high confidence");

  // Reboot rejection
  IntervalEngine.IntervalResult reb = IntervalEngine.evaluateInterval(
   t0, t1, 500000L, 10000L, 80, 78, 4000000L, 3900000L,
   false, false, false, false, null, false, 1, 1
  );
  ok(!reb.valid && "reboot_detected".equals(reb.invalidReason), "reboot rejected");

  // Hidden charging burst rejection
  IntervalEngine.IntervalResult chg = IntervalEngine.evaluateInterval(
   t0, t1, 10000L, 10000L + 3600000L, 80, 79, 4000000L, 4050000L,
   false, false, false, false, null, false, 1, 1
  );
  ok(!chg.valid && "counter_rose_charge".equals(chg.invalidReason), "counter rise charge burst rejected");

  // Fuel gauge reset rejection
  IntervalEngine.IntervalResult rst = IntervalEngine.evaluateInterval(
   t0, t1, 10000L, 10000L + 3600000L, 80, 78, 4000000L, 100000L,
   false, false, false, false, null, false, 1, 1
  );
  ok(!rst.valid && "counter_reset".equals(rst.invalidReason), "counter reset rejected");

  // Short user-report style summary -> insufficient confidence
  List<Model.Point> s3 = Arrays.asList(
   new Model.Point(t0, 10, 0, 0, 1, 31.8, -1, 6.49, 74, 90, 82, -1, 1, 0),
   new Model.Point(t1, 12, 0, 0, 0, 31.8, 6.49, 7.01, 51, 82, 76, -1, 2, 0)
  );
  IntervalEngine.Summary sm = IntervalEngine.summarize(s3, 0);
  ok("insufficient".equals(sm.confidence), "2-sample summary flagged insufficient");
  ok(sm.stepUncertaintyPctHr > 0.4, "1% step uncertainty computed honestly");
 }

 private static void testBatteryStatsV22() {
  String raw1 = "Time on battery: 2h 0m 0s realtime, 30m 0s uptime\n"
   + "Time on battery screen off: 1h 0m 0s realtime\n"
   + "Screen off discharge: 2.0%\n"
   + "mSavedBatteryAsoc: [96]\n"
   + "FirstUseDate: [20260110]\n"
   + "Estimated power use (mAh):\n"
   + "  Screen: 200\n"
   + "  Uid u0a101: 162.0\n"
   + "  Uid u0a102: 38.0\n"
   + "All partial wake locks:\n"
   + "  Wake lock u0a101 HealthSync: 10m 0s (20 times)\n"
   + "u0a101:\n"
   + "  Apk com.sec.android.app.shealth:\n"
   + "  Apk com.samsung.android.health.helper:\n"
   + "  Total cpu time: u=5m 0s s=2m 0s\n"
   + "  Foreground activities: 1m 0s\n"
   + "  Mobile radio active: 3m 0s\n"
   + "u0a102:\n"
   + "  Apk eg.kareem.pulse.save:\n";
  BatteryStatsParser.Report r1 = BatteryStatsParser.parse(raw1, "eg.kareem.pulse.save");
  ok(r1.samsungHealthAsoc == 96, "parsed Samsung ASOC 96");
  ok("20260110".equals(r1.firstUseDate), "parsed FirstUseDate");
  ok(r1.deepSleepPct == 75.0 && r1.cpuAwakePct == 25.0, "deep sleep 75% / cpu awake 25%");
  ok(r1.topApps.get(0).sharedUid, "detected shared UID");
  ok(r1.topApps.get(0).sharePct > 30.0, "computed contribution share %");
  ok(Math.abs(r1.pulseKSelfMah - 38.0) < 0.01, "detected Pulse K self mAh");

  // Consecutive diff (normal increase)
  String raw2 = raw1.replace("2h 0m 0s", "4h 0m 0s").replace("162.0", "180.0");
  BatteryStatsParser.Report r2 = BatteryStatsParser.parse(raw2, "eg.kareem.pulse.save");
  BatteryStatsParser.DiffResult df = BatteryStatsParser.diff(r1, r2);
  ok(!df.resetDetected && Math.abs(df.deltaTimeHrs - 2.0) < 0.01, "normal diff 2h");
  ok(df.deltaApps.size() == 1 && Math.abs(df.deltaApps.get(0).mah - 18.0) < 0.1, "delta mAh = 18");

  // Reset detection
  String rawReset = raw1.replace("2h 0m 0s", "30m 0s");
  BatteryStatsParser.Report rReset = BatteryStatsParser.parse(rawReset, "eg.kareem.pulse.save");
  ok(BatteryStatsParser.diff(r2, rReset).resetDetected, "detected stats counter reset");
 }

 private static void testSettingsOwnership() {
  SettingsOwnership.Entry perm = SettingsOwnership.transition(
   null, "wifi_scan_always_enabled", 1, "1", "0",
   SettingsOwnership.MODE_PERMANENT, SettingsOwnership.SRC_PERMANENT, 1000L
  );
  ok("1".equals(perm.origValue) && SettingsOwnership.MODE_PERMANENT.equals(perm.mode), "perm saves orig=1");

  // Convert permanent -> temporary WITHOUT losing origValue=1!
  SettingsOwnership.Entry temp = SettingsOwnership.transition(
   perm, "wifi_scan_always_enabled", 1, "0", "0",
   SettingsOwnership.MODE_TEMPORARY, SettingsOwnership.SRC_ADAPTIVE, 2000L
  );
  ok("1".equals(temp.origValue) && SettingsOwnership.MODE_TEMPORARY.equals(temp.mode), "perm->temp preserves orig=1");

  // External manual change respected
  ok(SettingsOwnership.externallyModified(temp, "1"), "detected external change 0->1");
  ok(!SettingsOwnership.externallyModified(temp, "0"), "no false external change");

  // Restore marks restored=true and returns orig
  SettingsOwnership.Entry res = SettingsOwnership.transition(
   temp, "wifi_scan_always_enabled", 1, "0", "0",
   SettingsOwnership.MODE_DISABLED, SettingsOwnership.SRC_RESTORE, 3000L
  );
  ok(res.restored && "1".equals(res.currentValue), "restore reverts to orig=1");
 }

 private static void testAppPolicyAndSamsungHealth() {
  ok(!SmartWhitelist.isDefaultProtected("com.sec.android.app.shealth", "Samsung Health"),
   "Samsung Health must NOT be auto-protected");
  ok(AppPolicy.canAutoRestrict("com.sec.android.app.shealth", null, null, null),
   "Samsung Health defaults to AUTO_MANAGED");
  ok(AppPolicy.isCoreSystemProtected("com.android.systemui"), "systemui protected");
  ok(AppPolicy.isCoreSystemProtected("eg.kareem.pulse.save"), "self protected");
  Map<String, String> user = Collections.singletonMap("com.sec.android.app.shealth", AppPolicy.MANUAL);
  ok(!AppPolicy.canAutoRestrict("com.sec.android.app.shealth", user, null, null),
   "user MANUAL override blocks auto-restriction");
 }

 private static void testUltra120HzAndAutoGuards() {
  PowerMode.Profile u = PowerMode.of(PowerMode.ULTRA_120HZ);
  ok(u.keep120Hz && !u.allowAutoLowPower && u.preserveAnimations,
   "Ultra Battery 120Hz preserves 120Hz, animations, and avoids 60Hz saver");
  ok(PowerMode.ALL.length == 13, "13 modes in ALL");

  // Manual mode lock wins over everything
  AutoModeRule.Decision locked = AutoModeRule.chooseWithGuard(
   10, false, 2, 0, false, 2, 0, 12.0, 20, 42.0, 3, 0, 7, true, true, true,
   true, PowerMode.ULTRA_120HZ, PowerMode.SMART_AI, 0L, 1000L
  );
  ok(locked.locked && locked.mode == PowerMode.ULTRA_120HZ, "manual lock holds Ultra 120Hz");

  // Mode Sanity Guard exits Night during daytime screen-on
  AutoModeRule.Decision guard = AutoModeRule.chooseWithGuard(
   80, false, 14, 0, true, 1, 4, 5.0, 600, 32.0, 0, 0, 7, true, true, true,
   false, PowerMode.NIGHT, PowerMode.NIGHT, 0L, 3600000L
  );
  ok(guard.mode == PowerMode.DYNAMIC, "sanity guard exits Night in daytime");

  // Cooldown prevents flapping
  AutoModeRule.Decision cool = AutoModeRule.chooseWithGuard(
   70, false, 14, 0, false, 1, 4, 3.0, 800, 31.0, 0, 0, 7, true, true, true,
   false, PowerMode.DYNAMIC, PowerMode.DYNAMIC, 100000L, 150000L
  );
  ok(cool.mode == PowerMode.DYNAMIC, "cooldown prevents rapid switch");
 }

 private static void testLocalMlV22() {
  List<Model.Point> rows = new ArrayList<>();
  long now = 1700000000000L;
  for (int i = 0; i < 25; i++) {
   double rate = i < 15 ? 4.0 : 8.0; // sharp concept drift!
   rows.add(new Model.Point(now - (25 - i) * 3600000L, i % 24, i % 7 == 0 ? 1 : 0, 0, 1, 32.0, 4.0, rate, 60, 80, 75, -1, 1, 0));
  }
  LocalMl.WindowStats w7 = LocalMl.rollingWindow(rows, 7, now);
  ok(w7.count == 25 && w7.avgRate > 4.0, "rolling 7d window computed");
  LocalMl.LearnedSchedule ls = LocalMl.learnSchedule(rows);
  ok(ls.driftDetected, "concept drift detected on 4->8 spike");
  double maMae = LocalMl.movingAverageMae(rows, 4);
  ok(maMae > 0 && Double.isFinite(maMae), "moving average MAE valid");
 }

 private static void testExperimentEngineV22() {
  ok(ExperimentEngine.comparableBaseline(new ArrayList<>(), 0, 1, 10) == -1,
   "never fabricates baseline on empty data");
  Map<String, ExperimentEngine.Record> hist = new HashMap<>();
  hist.put("wifi_scan_off", new ExperimentEngine.Record("wifi_scan_off", ExperimentEngine.STATUS_REVERTED, 1000L, 2000L, 5.0, 0, 1, 5.1, 2.0, 4, "low"));
  ok("ble_scan_off".equals(ExperimentEngine.nextTipId(hist, 3000L)), "reverted tweak stays in cooldown");
  ok("wifi_scan_off".equals(ExperimentEngine.nextTipId(hist, 2000L + ExperimentEngine.FAILED_COOLDOWN_MS + 1000L)),
   "reverted tweak eligible after cooldown");
 }

 private static void testSavingsCalculator() {
  List<Model.Point> rows = new ArrayList<>();
  long ts = 1700000000000L;
  long cut = ts + 10 * 3600000L;
  for (int i = 0; i < 20; i++) {
   double rate = i < 10 ? 6.0 : 4.5;
   rows.add(new Model.Point(ts + (i + 1) * 3600000L, 14, 0, i < 10 ? 0 : 1, 1, 32, rate, rate, 60, 80, 75, -1, 1, 0));
  }
  SavingsCalculator.Report rep = SavingsCalculator.calculate(rows, cut, 5000.0, 20.0);
  ok("moderate".equals(rep.confidence), "10v10 samples = moderate confidence");
  ok(Math.abs(rep.deltaPctHr - 1.5) < 0.01, "saved 1.5%/hr");
  ok(rep.netMahSavedDay > 0 && rep.netMahSavedDay < rep.estMahSavedDay, "net mAh subtracts Pulse K self drain");
  ok("insufficient".equals(SavingsCalculator.calculate(new ArrayList<>(), 0, 5000, 10).confidence), "empty = insufficient");
 }

 private static void testChatGptBridge() {
  String bad = "{\"mode\":10,\"cmd\":\"pm uninstall com.whatsapp\"}";
  ok(!ChatGptBridge.parseAndValidate(bad).valid, "shell command JSON rejected");

  String good = "```json\n{\"mode\":10,\"predictive_peak\":true,\"alerts_enabled\":true,\"timeout_tier1_ms\":25000,\"app_recommendations\":{\"com.android.systemui\":\"restricted\",\"com.example.heavy\":\"rare\"}}\n```";
  ChatGptBridge.Recommendation r = ChatGptBridge.parseAndValidate(good);
  ok(r.valid && r.mode == 10 && Boolean.TRUE.equals(r.predictivePeak), "valid JSON in markdown fence parsed");
  ok(!r.appBuckets.containsKey("com.android.systemui") && r.appBuckets.containsKey("com.example.heavy"),
   "core protected package blocked in app_recommendations");

  IntervalEngine.Summary sm = IntervalEngine.summarize(new ArrayList<>(), 0);
  String prompt = ChatGptBridge.buildPromptReport("Pulse K Save 2.2", "آخر 24 ساعة", sm, 10, null, false);
  ok(prompt.contains("Pulse K Save 2.2") && prompt.contains("10 Ultra Battery 120Hz"), "prompt uses dynamic version and mode 10");
 }

 private static void testBackupV3() {
  BackupCodec.Bundle meta = new BackupCodec.Bundle();
  meta.appVersion = "2.2"; meta.deviceModel = "Samsung SM-S741B"; meta.androidVersion = "17"; meta.powerMode = 10; meta.autoModeLock = true;
  Map<String, String> pols = Collections.singletonMap("com.sec.android.app.shealth", AppPolicy.MANUAL);
  List<SettingsOwnership.Entry> own = Collections.singletonList(
   new SettingsOwnership.Entry("wifi_scan_always_enabled", 1, "1", "0", "0", SettingsOwnership.MODE_TEMPORARY, 5000L, SettingsOwnership.SRC_ADAPTIVE, false)
  );
  String json = BackupCodec.exportV3(meta, new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), pols,
   new LinkedHashSet<>(), new LinkedHashSet<>(), new ArrayList<>(), own);
  BackupCodec.Bundle parsed = BackupCodec.parse(json);
  ok(parsed.backupVersion == 4 && "2.2".equals(parsed.appVersion) && "Samsung SM-S741B".equals(parsed.deviceModel), "Backup v4 meta round-trip");
  ok(parsed.powerMode == 10 && parsed.autoModeLock, "Backup v3 mode & lock round-trip");
  ok(AppPolicy.MANUAL.equals(parsed.appPolicies.get("com.sec.android.app.shealth")), "Backup v3 app policies round-trip");
  ok(parsed.ownership.size() == 1 && "1".equals(parsed.ownership.get(0).origValue), "Backup v3 ownership round-trip");
 }
}
