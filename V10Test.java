package eg.kareem.pulse;

import java.util.*;

class V10Test {
 public static void main(String[] args) {
  // 1) PowerMode preserves 120Hz in Smart AI, Work, Performance, Gaming
  if (!PowerMode.of(PowerMode.SMART_AI).keep120Hz
      || !PowerMode.of(PowerMode.WORK).keep120Hz
      || !PowerMode.of(PowerMode.PERFORMANCE).keep120Hz
      || !PowerMode.of(PowerMode.GAMING).keep120Hz) {
   throw new AssertionError("120Hz must be preserved in Smart AI, Work, Performance, Gaming");
  }
  if (PowerMode.targetTimeout(60000, 2, PowerMode.of(PowerMode.PERFORMANCE)) != 60000) {
   throw new AssertionError("Performance mode must not throttle timeout");
  }
  if (PowerMode.targetTimeout(60000, 2, PowerMode.of(PowerMode.EXTREME)) != 15000) {
   throw new AssertionError("Extreme mode must cap timeout at 15s");
  }

  // 2) v3.0 SmartWhitelist: protects core OS/telephony by default; ordinary apps only when user adds them
  Set<String> empty = Collections.emptySet();
  Set<String> userWl = new HashSet<>(Arrays.asList("com.whatsapp", "eg.myapp.bookings"));
  if (SmartWhitelist.isProtected("com.whatsapp", "WhatsApp", empty, empty)) throw new AssertionError("WhatsApp must NOT be default protected in v3.0");
  if (!SmartWhitelist.isProtected("com.whatsapp", "WhatsApp", userWl, empty)) throw new AssertionError("User-added WhatsApp must be protected");
  if (!SmartWhitelist.isProtected("com.samsung.android.dialer", "Phone", empty, empty)) throw new AssertionError("Dialer must be protected");
  if (!SmartWhitelist.isProtected("com.android.systemui", "SystemUI", empty, empty)) throw new AssertionError("SystemUI must be protected");
  if (SmartWhitelist.isProtected("eg.myapp.bookings", "مواعيد العيادة", empty, empty)) throw new AssertionError("Clinic app must NOT be default protected in v3.0");
  if (!SmartWhitelist.isProtected("eg.myapp.bookings", "مواعيد العيادة", userWl, empty)) throw new AssertionError("User-added Clinic app must be protected");
  if (SmartWhitelist.isProtected("com.instagram.android", "Instagram", empty, empty)) throw new AssertionError("Instagram must NOT be default protected");

  // 3) BatteryStatsParser parses real dumpsys batterystats snippet
  String sampleDump =
   "  Time on battery: 8h 0m 0s 0ms realtime, 2h 0m 0s 0ms uptime\n"
   + "  Time on battery screen off: 6h 0m 0s 0ms realtime\n"
   + "  Screen off discharge: 3.0%\n"
   + "  Signal strength time:\n"
   + "    none 30m 0s 0ms (6.2%)\n"
   + "    poor 1h 0m 0s 0ms (12.5%)\n"
   + "    good 6h 30m 0s 0ms (81.3%)\n"
   + "  Estimated power use (mAh):\n"
   + "    Screen: 320.5\n"
   + "    Wifi: 40.0\n"
   + "    Uid u0a101: 210.0\n"
   + "    Uid u0a102: 18.0\n"
   + "  All partial wake locks:\n"
   + "    Wake lock u0a101 *sync*: 25m 30s 0ms (42 times)\n"
   + "  All kernel wake locks:\n"
   + "    Kernel Wake lock RILJ: 15m 0s 0ms (80 times)\n"
   + "  u0a101:\n"
   + "    Apk com.instagram.android:\n"
   + "      Wakeup alarm *walarm*:com.instagram.sync: 55 times\n"
   + "  u0a102:\n"
   + "    Apk eg.kareem.pulse.save:\n";

  BatteryStatsParser.Report bs = BatteryStatsParser.parse(sampleDump, "eg.kareem.pulse.save");
  if (Math.abs(bs.deepSleepPct - 75.0) > 0.2) throw new AssertionError("Deep sleep expected 75%, got " + bs.deepSleepPct);
  if (Math.abs(bs.screenOffDrainPerHr - 0.5) > 0.05) throw new AssertionError("Screen off drain expected 0.5%/hr, got " + bs.screenOffDrainPerHr);
  if (Math.abs(bs.weakSignalPct - 18.7) > 0.2) throw new AssertionError("Weak signal expected 18.7%, got " + bs.weakSignalPct);
  if (Math.abs(bs.pulseKSelfMah - 18.0) > 0.1) throw new AssertionError("Self mAh expected 18.0, got " + bs.pulseKSelfMah);
  if (bs.topApps.isEmpty() || !"com.instagram.android".equals(bs.topApps.get(0).label)) {
   throw new AssertionError("Top app should resolve to com.instagram.android");
  }
  if (bs.topApps.get(0).alarmWakeups != 55) throw new AssertionError("Alarm wakeups expected 55");
  if (bs.partialLocks.size() != 1 || bs.kernelLocks.size() != 1) throw new AssertionError("Wakelock counts mismatch");

  // 4) AdaptiveAi plan & auto-rollback loop
  Review rev = new Review();
  List<AdaptiveAi.Decision> plan = AdaptiveAi.plan(rev, bs, Collections.emptyMap(), empty, empty, PowerMode.of(PowerMode.SMART_AI), 10000L);
  if (plan.size() != 1 || !"com.instagram.android".equals(plan.get(0).pkg) || plan.get(0).targetLevel != 2) {
   throw new AssertionError("Expected Instagram targeted at level 2 (wakelock + alarm + mAh)");
  }
  // Active restriction that does NOT improve -> auto-rollback!
  AdaptiveAi.ActionRecord activeBad = new AdaptiveAi.ActionRecord("com.instagram.android", 2, "active", 6.0, 1000L, -1, AdaptiveAi.STATUS_ACTIVE, 0, "test");
  List<Model.Point> worseRows = Arrays.asList(
   new Model.Point(2000L, 12, 0, 0, 1, 30.0, -1, 6.2, 30, 80, 77, -1),
   new Model.Point(3000L, 13, 0, 0, 1, 30.0, -1, 6.5, 30, 77, 74, -1),
   new Model.Point(4000L, 14, 0, 0, 1, 30.0, -1, 6.1, 30, 74, 71, -1)
  );
  AdaptiveAi.Evaluation evBad = AdaptiveAi.evaluate(activeBad, worseRows, 5000L);
  if (evBad == null || !evBad.shouldRollback || !AdaptiveAi.STATUS_ROLLED_BACK.equals(evBad.updated.status)) {
   throw new AssertionError("Ineffective restriction must auto-rollback");
  }
  // Cooldown prevents retrying immediately after rollback
  Map<String, AdaptiveAi.ActionRecord> hist = Collections.singletonMap("com.instagram.android", evBad.updated);
  if (!AdaptiveAi.plan(rev, bs, hist, empty, empty, PowerMode.of(PowerMode.SMART_AI), 6000L).isEmpty()) {
   throw new AssertionError("Cooldown must prevent immediate re-restriction after rollback");
  }

  // Active restriction that improves drain by >= 5% -> kept!
  List<Model.Point> betterRows = Arrays.asList(
   new Model.Point(2000L, 12, 0, 0, 1, 30.0, -1, 4.5, 30, 80, 78, -1),
   new Model.Point(3000L, 13, 0, 0, 1, 30.0, -1, 4.8, 30, 78, 76, -1),
   new Model.Point(4000L, 14, 0, 0, 1, 30.0, -1, 4.7, 30, 76, 74, -1)
  );
  AdaptiveAi.Evaluation evGood = AdaptiveAi.evaluate(activeBad, betterRows, 5000L);
  if (evGood == null || evGood.shouldRollback || !AdaptiveAi.STATUS_KEPT.equals(evGood.updated.status)) {
   throw new AssertionError("Effective restriction must be kept");
  }

  System.out.println("V10Test OK");
 }
}
