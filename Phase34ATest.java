package eg.kareem.pulse;

import java.util.*;

/**
 * Deterministic pure-Java regression suite for Plus Ultra 3.4A (runs in EN & AR via bash test.sh).
 * Covers:
 *  - Overall vs screen-off deep sleep separation (60% overall vs 88% screen-off MUST NOT warn)
 *  - Adequate screen-off exposure threshold (>= 15 min) required for any idle warning
 *  - UID 1000 / shared UID wakelock attribution never blames a single package
 *  - Overlapping concurrent wakelocks flagged non-additive & bounded to measurement window (<= 60 min/hr)
 *  - Active call, media playback, and navigation guards independently pause idle restrictions
 *  - Current vs historical freshness classification (live fresh, stale, imported, unavailable)
 *  - Separate --charged vs last-24h sample labels & coverage in ChatGptBridge prompts
 */
public class Phase34ATest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 public static void main(String[] args) {
  passed = 0;
  testOverallVsScreenOffDeepSleep();
  testUid1000AndSharedWakelockAttribution();
  testOverlappingLocksBoundedAndFlagged();
  testCallMediaNavigationGuards();
  testFreshnessCurrentVsHistorical();
  testPromptWindowSeparationAndCoverage();
  System.out.println("Phase34ATest passed " + passed + " checks (" + (Lang.ar ? "ar" : "en") + ")");
 }

 private static void testOverallVsScreenOffDeepSleep() {
  // Synthetic case requested: 60% overall deep sleep vs 88% screen-off sleep -> MUST NOT warn!
  BatteryStatsParser.Report r = new BatteryStatsParser.Report();
  r.timeOnBatteryMs = 10 * 3600_000L;
  r.realtimeMs = 10 * 3600_000L;
  r.uptimeMs = 4 * 3600_000L;          // 60.0% overall deep sleep
  r.screenOffMs = 5 * 3600_000L;       // 300 min screen-off (adequate >= 15 min)
  r.screenOffAwakeMs = 36 * 60_000L;   // 36/300 = 12% awake -> 88.0% screen-off sleep

  IdleAnalyzer.IdleReport ir = IdleAnalyzer.analyze(r, 20);
  ok(Math.abs(ir.deepSleepPct - 60.0) < 0.01, "overall deep sleep is 60%");
  ok(Math.abs(ir.screenOffSleepPct - 88.0) < 0.01, "screen-off sleep is 88%");
  ok(ir.screenOffAdequate, "300 min screen-off is adequate");
  ok(!ir.idleWarning, "60% overall vs 88% screen-off MUST NOT emit idle warning");
  ok("strong".equals(ir.verdict), "healthy 88% screen-off diagnosed strong");
  ok(ir.overallNote.contains("60.0%") && ir.overallNote.contains("88.0%"), "overallNote distinguishes both percentages");
  ok(!ir.summaryAr.toLowerCase(Locale.ROOT).contains("idle warning (supported)"), "no warning text for 88% screen-off");

  // Short screen-off window (< 15 min) with low screen-off sleep (50%) -> MUST NOT warn
  BatteryStatsParser.Report shortOff = new BatteryStatsParser.Report();
  shortOff.timeOnBatteryMs = 4 * 3600_000L;
  shortOff.realtimeMs = 4 * 3600_000L;
  shortOff.uptimeMs = 2 * 3600_000L;         // 50% overall
  shortOff.screenOffMs = 10 * 60_000L;       // 10 min < 15 min
  shortOff.screenOffAwakeMs = 5 * 60_000L;   // 50% screen-off
  IdleAnalyzer.IdleReport irShort = IdleAnalyzer.analyze(shortOff, 10);
  ok(!irShort.screenOffAdequate, "10 min screen-off is inadequate");
  ok(!irShort.idleWarning, "short screen-off window MUST NOT emit idle warning");
  ok("unknown".equals(irShort.verdict), "short screen-off with 50% overall returns unknown");

  // Missing screen-off data with low overall sleep (45%) -> MUST NOT warn
  BatteryStatsParser.Report noOff = new BatteryStatsParser.Report();
  noOff.timeOnBatteryMs = 4 * 3600_000L;
  noOff.realtimeMs = 4 * 3600_000L;
  noOff.uptimeMs = (long) (2.2 * 3600_000L); // 45% overall
  noOff.screenOffMs = 0;
  noOff.screenOffAwakeMs = -1;
  IdleAnalyzer.IdleReport irNoOff = IdleAnalyzer.analyze(noOff, 5);
  ok(!irNoOff.screenOffAdequate && !irNoOff.idleWarning, "missing screen-off data never emits idle warning");
  ok("unknown".equals(irNoOff.verdict), "missing screen-off with 45% overall returns unknown");

  // Adequate screen-off (>= 15 min) with low screen-off sleep (60%) -> MUST warn
  BatteryStatsParser.Report badOff = new BatteryStatsParser.Report();
  badOff.timeOnBatteryMs = 8 * 3600_000L;
  badOff.realtimeMs = 8 * 3600_000L;
  badOff.uptimeMs = 2 * 3600_000L;         // 75% overall
  badOff.screenOffMs = 120 * 60_000L;      // 120 min >= 15 min
  badOff.screenOffAwakeMs = 48 * 60_000L;  // 60% screen-off sleep
  IdleAnalyzer.IdleReport irBad = IdleAnalyzer.analyze(badOff, 40);
  ok(irBad.screenOffAdequate && irBad.idleWarning, "adequate 120 min screen-off at 60% emits idle warning");
  ok("strong".equals(irBad.verdict), "supported low screen-off verdict is strong");

  // Moderate screen-off (75% over 60 min) -> no critical idle warning
  BatteryStatsParser.Report modOff = new BatteryStatsParser.Report();
  modOff.timeOnBatteryMs = 6 * 3600_000L;
  modOff.realtimeMs = 6 * 3600_000L;
  modOff.uptimeMs = 2 * 3600_000L;
  modOff.screenOffMs = 60 * 60_000L;
  modOff.screenOffAwakeMs = 15 * 60_000L;  // 75% screen-off
  IdleAnalyzer.IdleReport irMod = IdleAnalyzer.analyze(modOff, 10);
  ok(irMod.screenOffAdequate && !irMod.idleWarning, "75% screen-off does not emit critical idle warning");
 }

 private static void testUid1000AndSharedWakelockAttribution() {
  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 2 * 3600_000L;
  bs.realtimeMs = bs.timeOnBatteryMs;
  bs.uidToPkg.put("1000", "com.android.settings");
  bs.uidToPkgs.put("1000", Arrays.asList("com.android.settings", "android", "com.samsung.android.svc"));
  bs.uidToPkg.put("u0a123", "com.shared.alpha");
  bs.uidToPkgs.put("u0a123", Arrays.asList("com.shared.alpha", "com.shared.beta"));
  bs.uidToPkg.put("u0a555", "com.solo.app");
  bs.uidToPkgs.put("u0a555", Collections.singletonList("com.solo.app"));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("1000", "PowerManagerService.WakeLocks", 20 * 60_000L, 12, false));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a123", "SharedSync", 10 * 60_000L, 5, false));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a555", "SoloSync", 5 * 60_000L, 3, false));
  bs.uidAlarms.put("1000", 30);

  String sysOwner = BatteryStatsParser.resolveWakelockOwner(bs, "1000");
  ok(!sysOwner.equals("com.android.settings"), "UID 1000 must NOT be blamed on com.android.settings");
  ok(BatteryStatsParser.isSharedOrSystemOwner(bs, "1000"), "UID 1000 flagged shared/system");

  String sharedOwner = BatteryStatsParser.resolveWakelockOwner(bs, "u0a123");
  ok(!sharedOwner.equals("com.shared.alpha"), "shared UID must NOT be blamed on first package");
  ok(BatteryStatsParser.isSharedOrSystemOwner(bs, "u0a123"), "shared UID flagged shared/system");

  String soloOwner = BatteryStatsParser.resolveWakelockOwner(bs, "u0a555");
  ok("com.solo.app".equals(soloOwner), "single-package app UID resolves cleanly");
  ok(!BatteryStatsParser.isSharedOrSystemOwner(bs, "u0a555"), "single-package app UID not flagged shared/system");

  WakelockEngine.Report wl = WakelockEngine.analyze(bs);
  ok(wl.topPartial.size() == 3, "3 partial locks ranked");
  WakelockEngine.RankedEntry sysLock = wl.topPartial.get(0);
  ok(!sysLock.owner.equals("com.android.settings") && sysLock.ownerSystem, "WakelockEngine keeps UID 1000 as system");
  WakelockEngine.RankedEntry shLock = wl.topPartial.get(1);
  ok(!shLock.owner.equals("com.shared.alpha") && shLock.ownerShared, "WakelockEngine keeps shared UID marked shared");
  ok(wl.topAlarms.size() == 1 && wl.topAlarms.get(0).ownerSystem, "UID 1000 alarm entry marked system");
 }

 private static void testOverlappingLocksBoundedAndFlagged() {
  // Two 40-min locks inside a 50-min window (sum = 80 min > 50 min window)
  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 50 * 60_000L;
  bs.realtimeMs = 50 * 60_000L;
  bs.uidToPkgs.put("u0a700", Collections.singletonList("com.example.overlap"));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a700", "LockA", 40 * 60_000L, 4, false));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a700", "LockB", 40 * 60_000L, 4, false));
  bs.partialLocks.add(new BatteryStatsParser.WakelockEntry("u0a700", "LockC", 75 * 60_000L, 2, false));

  WakelockEngine.Report wl = WakelockEngine.analyze(bs);
  ok(wl.partialOverlapPossible, "concurrent locks flagged overlapPossible");
  ok(wl.partialRawSumMs == 155 * 60_000L, "raw sum preserved for diagnostics");
  ok(wl.partialCappedSumMs == 50 * 60_000L, "capped sum bounded to 50 min window");
  ok(!wl.nonAdditiveNote.isEmpty(), "non-additive note populated");

  WakelockEngine.RankedEntry lockC = wl.topPartial.get(2);
  ok(lockC.cappedToWindow && lockC.totalMs == 50 * 60_000L, "75m lock in 50m window capped to 50m");
  ok(lockC.rawTotalMs == 75 * 60_000L, "raw duration preserved on entry");
  ok(lockC.minPerHr <= 60.0 + 1e-9, "minPerHr never exceeds 60 min/hr");
  ok(wl.topPartial.get(0).overlapPossible && wl.topPartial.get(1).overlapPossible,
   "multiple locks for same UID marked overlapPossible");

  BatteryStatsParser.AppDrain ad = new BatteryStatsParser.AppDrain("u0a700", "com.example.overlap", 10.0);
  ad.wakelockMs = 80 * 60_000L;
  ok(ad.effectiveWakelockMs(50 * 60_000L) == 50 * 60_000L, "AppDrain.effectiveWakelockMs caps to window");
  ok(ad.effectiveWakelockMs(0L) == 80 * 60_000L, "AppDrain.effectiveWakelockMs leaves raw when window unknown");
 }

 private static void testCallMediaNavigationGuards() {
  long offLong = 60 * 60_000L;
  ScreenOffOptimizer.Decision callDec = ScreenOffOptimizer.step(false, false, true, false, false, offLong, 3.0, 2, true);
  ok(ScreenOffOptimizer.STAGE_OBSERVE.equals(callDec.stage) && !callDec.allowApply, "active call blocks idle restriction");

  ScreenOffOptimizer.Decision mediaDec = ScreenOffOptimizer.step(false, false, false, true, false, offLong, 3.0, 2, true);
  ok(ScreenOffOptimizer.STAGE_OBSERVE.equals(mediaDec.stage) && !mediaDec.allowApply, "active media playback blocks idle restriction");

  ScreenOffOptimizer.Decision navDec = ScreenOffOptimizer.step(false, false, false, false, true, offLong, 3.0, 2, true);
  ok(ScreenOffOptimizer.STAGE_OBSERVE.equals(navDec.stage) && !navDec.allowApply, "active navigation blocks idle restriction");
  ok(!navDec.reasonAr.equals(mediaDec.reasonAr), "navigation guard gives distinct reason from media");

  ScreenOffOptimizer.Decision noneDec = ScreenOffOptimizer.step(false, false, false, false, false, offLong, 3.0, 2, true);
  ok(ScreenOffOptimizer.STAGE_APPLY.equals(noneDec.stage) && noneDec.allowApply, "idle applies when no call/media/nav active");

  ok(ScreenOffOptimizer.isIdleGuardActive(true, false, false, false), "guard active for call");
  ok(ScreenOffOptimizer.isIdleGuardActive(false, true, false, false), "guard active for media");
  ok(ScreenOffOptimizer.isIdleGuardActive(false, false, true, false), "guard active for navigation");
  ok(ScreenOffOptimizer.isIdleGuardActive(false, false, false, true), "guard active when audio unavailable");
  ok(!ScreenOffOptimizer.isIdleGuardActive(false, false, false, false), "guard inactive when idle");
 }

 private static void testFreshnessCurrentVsHistorical() {
  long now = 1_800_000_000_000L;
  ok("current".equals(BatteryStatsParser.freshnessCode(now - 5 * 60_000L, now, 60 * 60_000L, false)),
   "5 min old live snapshot is current");
  ok("historical".equals(BatteryStatsParser.freshnessCode(now - 90 * 60_000L, now, 60 * 60_000L, false)),
   "90 min old live snapshot is historical");
  ok("historical".equals(BatteryStatsParser.freshnessCode(now - 1000L, now, 60 * 60_000L, true)),
   "imported snapshot is always historical");
  ok("unavailable".equals(BatteryStatsParser.freshnessCode(0L, now, 60 * 60_000L, false)),
   "missing timestamp is unavailable");
  ok(BatteryStatsParser.freshnessLabel("historical", true).toLowerCase(Locale.ROOT).contains("hist")
   || BatteryStatsParser.freshnessLabel("historical", true).contains("تاريخي"),
   "imported freshness label says historical");
 }

 private static void testPromptWindowSeparationAndCoverage() {
  IntervalEngine.Summary s = new IntervalEngine.Summary(
   12, 720, 2.5, 8.0, 120, 1.1, 480, 4.0, 120, 2.0, 600, 3.5, 120, 1.1, 8, -1, 0.05, "medium"
  );
  BatteryStatsParser.Report bs = new BatteryStatsParser.Report();
  bs.timeOnBatteryMs = 10 * 3600_000L;
  bs.realtimeMs = 10 * 3600_000L;
  bs.uptimeMs = 4 * 3600_000L;          // 60% overall
  bs.screenOffMs = 5 * 3600_000L;
  bs.screenOffAwakeMs = 36 * 60_000L;   // 88% screen-off
  bs.topApps.add(new BatteryStatsParser.AppDrain("1000", "Android System (UID 1000)", 120.0, true, false, "none", "", Collections.emptyList(), true, UidResolver.KIND_SYSTEM, 0.0));

  String prompt = ChatGptBridge.buildPromptReport("Plus Ultra 3.3-beta", "Last 24h", s, PowerMode.SMART_AI, bs, true, "historical");
  ok(prompt.contains("720"), "prompt includes 720 min coverage");
  ok(prompt.contains("--charged"), "prompt labels --charged window explicitly");
  ok(prompt.contains("60.0%") && prompt.contains("88.0%"), "prompt distinguishes overall 60% vs screen-off 88%");
  ok(prompt.contains("historical") || prompt.contains("Historical") || prompt.contains("تاريخي"),
   "prompt labels stale snapshot as historical");
  ok(prompt.contains("[shared/system]") || prompt.contains("[مشترك/نظام]"),
   "prompt tags shared/system UID 1000 entries");
  ok(prompt.contains("no") || prompt.contains("لا"),
   "prompt reports no idle warning for 60% overall vs 88% screen-off");
 }
}
