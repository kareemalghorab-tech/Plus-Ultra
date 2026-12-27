package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java regression test suite for Pulse K Save 3.0 — AI Battery Autopilot.
 * Includes synthetic fixtures reproducing ALL 6 real Galaxy S26 FE (SM-S741B) reported issues:
 *  - Samsung AASA shared UID (14 packages) reporting 1661 mAh
 *  - UID 0 reporting 579 mAh
 *  - Multiple zero/unavailable mAh entries
 *  - Duplicate Google Partner Setup entries
 *  - Screen-off drain 2.34%/hr (694 min) vs Screen-on 10.15%/hr (47 min)
 *  - Samsung Health 162 mAh cumulative without background proof
 */
public class V30Test {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  testRealS26FeFixtures();
  testCheckinAndScientificNotation();
  testIdleAndWakelockEngines();
  testConfidenceEngineHonesty();
  testStrictUserWhitelistPolicy();
  testScreenOffOptimizer();
  testBatteryBudgetAndContext();
  testAutopilotAnd13Modes();
  testChatGptV2StrictSchema();
  testBackupV4RoundTrip();
  System.out.println("V30Test OK (" + passed + " checks)");
 }

 private static void testRealS26FeFixtures() {
  StringBuilder raw = new StringBuilder();
  raw.append("Time on battery: 13h 20m 0s realtime, 2h 0m 0s uptime\n");
  raw.append("Time on battery screen off: 11h 34m 0s realtime, 1h 10m 0s uptime\n");
  raw.append("Screen off discharge: 27.0%\n");
  raw.append("Estimated power use (mAh):\n");
  raw.append("  Uid 1000: 1.661e3\n"); // scientific notation!
  raw.append("  Uid 0: 579.0\n");
  raw.append("  Uid u0a250: 162.0\n"); // Samsung Health cumulative only
  raw.append("  Uid u0a260: 0.0\n");   // WhatsApp zero/unavailable
  raw.append("  Uid u0a270: 0.0\n");   // Gmail zero/unavailable
  raw.append("  Uid u0a280: 0.0\n");   // PartnerSetup
  raw.append("  Uid u0a281: 0.0\n");   // Duplicate PartnerSetup
  raw.append("1000:\n");
  for (int i = 0; i < 14; i++) raw.append("  Apk com.samsung.aasaservice").append(i == 0 ? "" : ("." + i)).append(":\n");
  raw.append("0:\n");
  raw.append("u0a250:\n  Apk com.sec.android.app.shealth:\n");
  raw.append("u0a260:\n  Apk com.whatsapp:\n");
  raw.append("u0a270:\n  Apk com.google.android.gm:\n");
  raw.append("u0a280:\n  Apk com.google.android.partnersetup:\n");
  raw.append("u0a281:\n  Apk com.google.android.partnersetup:\n");

  BatteryStatsParser.Report rep = BatteryStatsParser.parse(raw.toString(), "eg.kareem.pulse.save");
  ok(rep.topApps.size() == 3, "zero entries filtered out; only 1000, UID 0, and sHealth remain: got " + rep.topApps.size());

  BatteryStatsParser.AppDrain sys = rep.topApps.get(0);
  ok(sys.sharedUid && !sys.restrictable, "Samsung AASA shared UID 1000 (1661 mAh) NEVER restrictable");
  ok(!sys.label.equals("com.samsung.aasaservice"), "1661 mAh NOT attributed solely to com.samsung.aasaservice: " + sys.label);

  BatteryStatsParser.AppDrain uid0 = rep.topApps.get(1);
  ok(!uid0.restrictable && uid0.label.contains("UID 0"), "UID 0 (579 mAh) classified as kernel/root and NOT restrictable");

  BatteryStatsParser.AppDrain sh = rep.topApps.get(2);
  AppScorer.AppScore shScore = AppScorer.score(sh, null, -1, null, null, null);
  ok(!shScore.eligible && "monitor".equals(shScore.recommendation),
   "Samsung Health 162 mAh cumulative-only NOT auto-restricted");

  // AdaptiveAi must also skip shared UID 1000, UID 0, and cumulative-only sHealth!
  List<AdaptiveAi.Decision> decs = AdaptiveAi.planWithHibernation(
   null, rep, null, new HashMap<>(), new HashSet<>(), new HashSet<>(),
   PowerMode.of(PowerMode.AI_AUTOPILOT), 1000L
  );
  ok(decs.isEmpty(), "AdaptiveAi refuses to restrict AASA shared UID, UID 0, and cumulative-only sHealth");
 }

 private static void testCheckinAndScientificNotation() {
  String checkin = "9,0,i,vers,35,360\n"
   + "9,0,i,uid,10222,com.example.checkin\n"
   + "9,0,l,bt,0,7200000,1800000,5400000,900000\n"
   + "9,u0a222,l,pwi,uid,145.5\n"
   + "9,u0a222,l,wl,TestLock,0,f,12,0,0,0,0,p,600000,0,0,0\n";
  BatteryStatsParser.Report r = BatteryStatsParser.parse(checkin, "eg.kareem.pulse.save");
  ok("checkin".equals(r.sourceFormat), "detected --checkin CSV format");
  ok(r.realtimeMs == 7200000 && r.deepSleepPct == 75.0, "parsed checkin deep sleep 75%");
  ok(r.topApps.size() == 1 && Math.abs(r.topApps.get(0).mah - 145.5) < 0.01, "parsed checkin pwi mAh");
 }

 private static void testIdleAndWakelockEngines() {
  String idleDump = "mDeepEnabled=true\nmLightEnabled=true\nmState=IDLE\nmLightState=IDLE\ninactive_to=+30m0s0ms\n";
  IdleAnalyzer.DozeState dz = IdleAnalyzer.parseDeviceIdle(idleDump);
  ok(dz.parsed && "IDLE".equals(dz.deepState) && dz.deepEnabled, "parsed dumpsys deviceidle");

  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 10 * 3600000L;
  bs.realtimeMs = bs.timeOnBatteryMs;
  bs.uptimeMs = 1 * 3600000L; // 90% deep sleep
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a1", "AudioMix", 12 * 60000L, 4, false));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a2", "MySyncSpam", 4 * 60000L, 400, false));
  WakelockEngine.Report wl = WakelockEngine.analyze(bs);
  ok(wl.topPartial.get(0).likelyLegitimate, "AudioMix marked likely legitimate");
  ok((Lang.ar?"إيقاظات قصيرة متكررة":"Frequent short wakeups").equals(wl.topPartial.get(1).tag), "short frequent wakelocks flagged");

  IdleAnalyzer.IdleReport ir = IdleAnalyzer.analyze(bs, 50);
  ok("strong".equals(ir.verdict) && ir.deepSleepPct == 90.0, "90% deep sleep diagnosed strong");
 }

 private static void testConfidenceEngineHonesty() {
  // User real report: 19 samples, 47m screen-on (10.15/hr), 694m screen-off (2.34/hr)
  IntervalEngine.Summary s = new IntervalEngine.Summary(
   19, 800, 3.22, 10.15, 47, 2.34, 694, 8.01, 59, 2.58, 441, 3.49, 241, 2.34, 10, -1, 0.08, "medium"
  );
  ConfidenceEngine.Matrix m = ConfidenceEngine.evaluate(s, null, 0, 0, 0, 0);
  ok(ConfidenceEngine.VERY_LOW.equals(m.screenOnDrain.level), "47m screen-on honestly rated VERY_LOW");
  ok(ConfidenceEngine.MODERATE.equals(m.screenOffDrain.level), "694m screen-off honestly rated MODERATE");
  ok(ConfidenceEngine.INSUFFICIENT.equals(m.savings.level), "no savings history = INSUFFICIENT");
  ok(ConfidenceEngine.INSUFFICIENT.equals(m.appAttribution.level), "no BatteryStats = INSUFFICIENT");
 }

 private static void testStrictUserWhitelistPolicy() {
  String[] ordinaryApps = {
   "com.whatsapp", "com.sec.android.app.shealth", "com.instagram.android",
   "com.facebook.katana", "org.telegram.messenger", "com.google.android.gm",
   "com.google.android.calendar", "com.example.medical.clinic"
  };
  for (String pkg : ordinaryApps) {
   ok(!SmartWhitelist.isDefaultProtected(pkg, pkg), "must NOT auto-whitelist " + pkg);
  }
  ok(AppPolicy.isCoreSystemProtected("com.android.systemui"), "SystemUI protected");
  ok(AppPolicy.isCoreSystemProtected("com.android.server.telecom"), "telecom protected");
  ok(AppPolicy.isCoreSystemProtected("eg.kareem.pulse.save"), "Pulse K self protected");
  ok(AppPolicy.isValidPolicy(AppPolicy.MONITOR_ONLY) && AppPolicy.isValidPolicy(AppPolicy.TEMP_RESTRICT), "7 policies valid");
 }

 private static void testScreenOffOptimizer() {
  ScreenOffOptimizer.Decision call = ScreenOffOptimizer.step(false, false, true, false, 3600000L, 3.0, 2, true);
  ok(ScreenOffOptimizer.STAGE_OBSERVE.equals(call.stage), "never disrupts active call");
  ScreenOffOptimizer.Decision apply = ScreenOffOptimizer.step(false, false, false, false, 3600000L, 2.34, 2, true);
  ok(ScreenOffOptimizer.STAGE_APPLY.equals(apply.stage) && apply.allowApply, "applies reversible idle tweak when authorized");
  ScreenOffOptimizer.Decision restore = ScreenOffOptimizer.step(true, false, false, false, 3600000L, 2.34, 2, true);
  ok(ScreenOffOptimizer.STAGE_RESTORE.equals(restore.stage), "restores when screen turns on");
 }

 private static void testBatteryBudgetAndContext() {
  BatteryBudget.Forecast bf = BatteryBudget.calculate(85, 8, 0, 22, 20, 15, 3.22, 10.15);
  ok(bf.hoursUntilCharge == 14.0 && bf.availablePct == 65.0, "budget math exact");
  ok(bf.remainingSotHours > 4.0, "remaining SOT estimated");

  String work = ContextEngine.detect(Calendar.SATURDAY, 11, 0, false, true, 1, 4, 9, 17, Calendar.FRIDAY, 0, 7);
  ok(ContextEngine.CTX_WORK.equals(work), "Saturday 11:00 = WORK");
  String friday = ContextEngine.detect(Calendar.FRIDAY, 11, 0, false, true, 1, 4, 9, 17, Calendar.FRIDAY, 0, 7);
  ok(ContextEngine.CTX_OFF_DAY.equals(friday), "Friday = OFF DAY");
  String commute = ContextEngine.detect(Calendar.SUNDAY, 8, 30, false, true, 2, 1, 9, 17, Calendar.FRIDAY, 0, 7);
  ok(ContextEngine.CTX_COMMUTE.equals(commute), "weak cell commute detected");
 }

 private static void testAutopilotAnd13Modes() {
  ok(PowerMode.ALL.length == 13, "13 total power modes");
  ok(PowerMode.of(PowerMode.AI_AUTOPILOT).keep120Hz, "AI Autopilot keeps 120Hz");
  ok(PowerMode.of(PowerMode.ADAPTIVE_IDLE).keep120Hz, "Adaptive Idle keeps 120Hz");
  ok(PowerMode.of(PowerMode.ULTRA_120HZ).preserveAnimations, "Ultra 120Hz v2 preserves animations");

  AutopilotEngine.Plan stopped = AutopilotEngine.decide(3, true, false, 11, ContextEngine.CTX_IDLE, null, null, 50, false);
  ok(stopped.emergencyStopped && !stopped.canAutoApply, "emergency stop blocks all actions");

  AutopilotEngine.Plan assist = AutopilotEngine.decide(2, false, false, 11, ContextEngine.CTX_SLEEP, null, null, 80, false);
  ok(assist.canAutoApply && assist.recommendedMode == PowerMode.ADAPTIVE_IDLE, "sleep triggers Adaptive Idle");
 }

 private static void testChatGptV2StrictSchema() {
  String dupKey = "{\"mode\":11,\"mode\":10}";
  ok(!ChatGptBridge.parseAndValidate(dupKey).valid, "duplicate key rejected");
  String unkKey = "{\"mode\":11,\"hack_flag\":true}";
  ok(!ChatGptBridge.parseAndValidate(unkKey).valid, "unknown key rejected");
  String expired = "{\"mode\":11,\"expires_at_ms\":1000000}";
  ok(!ChatGptBridge.parseAndValidate(expired).valid, "expired recommendation rejected");
  String valid = "{\"schema_version\":2,\"mode\":11,\"autopilot_level\":2,\"budget_target_pct\":25,\"budget_charge_hour\":23,\"predictive_peak\":true,\"explanation\":\"تحسين السكون\"}";
  ChatGptBridge.Recommendation r = ChatGptBridge.parseAndValidate(valid);
  ok(r.valid && r.mode == 11 && r.autopilotLevel == 2 && r.budgetTargetPct == 25, "valid v2 recommendation parsed");
 }

 private static void testBackupV4RoundTrip() {
  BackupCodec.Bundle meta = new BackupCodec.Bundle();
  meta.appVersion = "3.0"; meta.deviceModel = "samsung SM-S741B"; meta.androidVersion = "17";
  meta.powerMode = 11; meta.autopilotLevel = 2; meta.budgetTargetPct = 25; meta.budgetChargeHour = 23;
  String json = BackupCodec.exportV3(meta, new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), null,
   new LinkedHashSet<>(), new LinkedHashSet<>(), new ArrayList<>(), new ArrayList<>());
  BackupCodec.Bundle p = BackupCodec.parse(json);
  ok(p.backupVersion == 4 && p.autopilotLevel == 2 && p.budgetTargetPct == 25 && p.budgetChargeHour == 23,
   "Backup v4 autopilot & budget round-trip");
 }
}
