package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java on-device closed-loop Adaptive AI (v2.0):
 * 1) Analyze app background activity / wakelocks / review flags / Smart Hibernation candidates.
 * 2) Confirm repeat offender and enforce SmartWhitelist immunity.
 * 3) Recommend gradual restriction level (0 monitor, 1 rare, 2 restricted).
 * 4) Evaluate outcome using per-app BatteryStats delta (mAh/hr & wakelock/hr) when available,
 *    falling back cleanly to device-level discharge rate.
 * 5) Auto-rollback ineffective restrictions and learn cooldowns per app.
 */
class AdaptiveAi {
 static final String STATUS_ACTIVE = "active";
 static final String STATUS_KEPT = "kept";
 static final String STATUS_ROLLED_BACK = "rolled_back";
 static final String STATUS_USER_BLOCKED = "user_blocked";

 static final long COOLDOWN_MS = 7L * 86400000L;

 static class ActionRecord {
  final String pkg;
  final int level;        // 1 rare, 2 restricted
  final String prevBucket;
  final double beforeRate;
  final long appliedAt;
  final double afterRate;
  final String status;
  final long cooldownUntil;
  final String reason;
  final double beforeMahHr;
  final double beforeWlMinHr;

  ActionRecord(String pkg, int level, String prevBucket, double beforeRate,
               long appliedAt, double afterRate, String status, long cooldownUntil, String reason) {
   this(pkg, level, prevBucket, beforeRate, appliedAt, afterRate, status, cooldownUntil, reason, -1, -1);
  }

  ActionRecord(String pkg, int level, String prevBucket, double beforeRate,
               long appliedAt, double afterRate, String status, long cooldownUntil, String reason,
               double beforeMahHr, double beforeWlMinHr) {
   this.pkg = pkg;
   this.level = level;
   this.prevBucket = prevBucket;
   this.beforeRate = beforeRate;
   this.appliedAt = appliedAt;
   this.afterRate = afterRate;
   this.status = status;
   this.cooldownUntil = cooldownUntil;
   this.reason = reason;
   this.beforeMahHr = beforeMahHr;
   this.beforeWlMinHr = beforeWlMinHr;
  }
 }

 static class Decision {
  final String pkg;
  final int targetLevel; // 1 = rare, 2 = restricted
  final double confidence;
  final String reason;
  final double curMahHr;
  final double curWlMinHr;

  Decision(String pkg, int targetLevel, double confidence, String reason, double curMahHr, double curWlMinHr) {
   this.pkg = pkg;
   this.targetLevel = targetLevel;
   this.confidence = confidence;
   this.reason = reason;
   this.curMahHr = curMahHr;
   this.curWlMinHr = curWlMinHr;
  }
 }

 static class Evaluation {
  final ActionRecord updated;
  final boolean shouldRollback;
  final String note;

  Evaluation(ActionRecord updated, boolean shouldRollback, String note) {
   this.updated = updated;
   this.shouldRollback = shouldRollback;
   this.note = note;
  }
 }

 static List<Decision> plan(Review review, BatteryStatsParser.Report stats,
                            Map<String, ActionRecord> history,
                            Set<String> userAddedWl, Set<String> userRemovedWl,
                            PowerMode.Profile mode, long nowMs) {
  return planWithHibernation(review, stats, null, history, userAddedWl, userRemovedWl, mode, nowMs);
 }

 static List<Decision> planWithHibernation(Review review, BatteryStatsParser.Report stats,
                                           Map<String, Long> foregroundTotals7d,
                                           Map<String, ActionRecord> history,
                                           Set<String> userAddedWl, Set<String> userRemovedWl,
                                           PowerMode.Profile mode, long nowMs) {
  return planWithPolicies(review, stats, foregroundTotals7d, history, null, userAddedWl, userRemovedWl, mode, nowMs);
 }

 /** Phase 3D (ML-07 fix): enforces full AppPolicy map and protected app categories during planning. */
 static List<Decision> planWithPolicies(Review review, BatteryStatsParser.Report stats,
                                        Map<String, Long> foregroundTotals7d,
                                        Map<String, ActionRecord> history,
                                        Map<String, String> userPolicies,
                                        Set<String> userAddedWl, Set<String> userRemovedWl,
                                        PowerMode.Profile mode, long nowMs) {
  List<Decision> out = new ArrayList<>();
  if (mode == null || !mode.autoRestrictApps || mode.maxRestrictLevel <= 0) return out;

  double statsHrs = (stats != null && stats.timeOnBatteryMs > 600000) ? (stats.timeOnBatteryMs / 3600000.0) : -1;
  Set<String> candidates = new LinkedHashSet<>();
  if (review != null) candidates.addAll(review.apps.keySet());
  if (stats != null) {
   for (BatteryStatsParser.AppDrain ad : stats.topApps) {
    if (ad.label != null && ad.label.contains(".")) candidates.add(ad.label);
   }
  }

  Map<String, BatteryStatsParser.AppDrain> statsByPkg = new HashMap<>();
  if (stats != null) {
   for (BatteryStatsParser.AppDrain ad : stats.topApps) statsByPkg.put(ad.label, ad);
  }

  for (String pkg : candidates) {
   if (SmartWhitelist.isProtected(pkg, null, userAddedWl, userRemovedWl)) continue;
   if (!AppPolicy.canAutoRestrict(pkg, userPolicies, userAddedWl, userRemovedWl)) continue;
   if (!AppControlEngine.protectedCategory(pkg).isEmpty()) continue;

   ActionRecord prev = history != null ? history.get(pkg) : null;
   if (prev != null) {
    if (STATUS_USER_BLOCKED.equals(prev.status)) continue;
    if (STATUS_ROLLED_BACK.equals(prev.status) && nowMs < prev.cooldownUntil) continue;
    if (STATUS_ACTIVE.equals(prev.status)) continue;
   }

   Review.Record rev = review != null ? review.apps.get(pkg) : null;
   BatteryStatsParser.AppDrain bs = statsByPkg.get(pkg);
   if (bs != null && !EvidenceValidator.isEligibleForAutoAction(bs)) continue; // never restrict shared/system/isolated/unknown/low-attribution UIDs
   boolean repeatReview = rev != null && rev.flag();
   boolean hasUsableWl = bs != null && bs.wakelockState != BatteryStatsParser.METRIC_INVALID
    && bs.wakelockState != BatteryStatsParser.METRIC_UNSUPPORTED
    && bs.wakelockState != BatteryStatsParser.METRIC_RESET;
   boolean hasUsableAlarm = bs != null && bs.alarmState != BatteryStatsParser.METRIC_INVALID
    && bs.alarmState != BatteryStatsParser.METRIC_UNSUPPORTED
    && bs.alarmState != BatteryStatsParser.METRIC_RESET;
   boolean hasUsableEnergy = bs != null && BatteryStatsParser.isMetricUsable(bs.energyState);
   boolean heavyWakelock = hasUsableWl && bs.wakelockMs >= 10 * 60000L;
   boolean heavyAlarm = hasUsableAlarm && bs.alarmWakeups >= 40;
   // Never restrict solely on cumulative mAh (e.g. Samsung Health 162 mAh without background proof)
   boolean heavyMah = hasUsableEnergy && bs.mah >= 120.0 && (heavyWakelock || heavyAlarm || repeatReview);
   long fgMs = foregroundTotals7d != null ? foregroundTotals7d.getOrDefault(pkg, -1L) : -1L;
   boolean unusedDrainer = (foregroundTotals7d != null && fgMs >= 0 && fgMs < 120000L)
    && bs != null && ((hasUsableEnergy && bs.mah >= 25.0) || (hasUsableWl && bs.wakelockMs >= 3 * 60000L));

   int signals = (repeatReview ? 1 : 0) + (heavyWakelock ? 1 : 0) + (heavyAlarm ? 1 : 0)
    + (heavyMah ? 1 : 0) + (unusedDrainer ? 1 : 0);
   if(!repeatReview && !heavyWakelock && !heavyAlarm && !unusedDrainer)continue;
   if(!repeatReview && !unusedDrainer && !(heavyWakelock && heavyAlarm))continue;
   if(bs!=null&&bs.fgMs>600000L&&!repeatReview&&!heavyWakelock&&!heavyAlarm)continue;

   int level = 1;
   if (mode.maxRestrictLevel >= 2 && (signals >= 2 || (prev != null && STATUS_KEPT.equals(prev.status) && (heavyWakelock || repeatReview)))) {
    level = 2;
   }
   double conf = Math.min(0.96, 0.45 + signals * 0.16);
   StringBuilder reason = new StringBuilder();
   if (unusedDrainer) reason.append(Lang.pick("Smart hibernation (idle in foreground + background drain)","سبات ذكي (خامل في الواجهة + يسحب بالخلفية)"));
   if (repeatReview) { if (reason.length() > 0) reason.append(" + "); reason.append(Lang.pick("Repeat drain (","سحب متكرر (")).append(rev.high).append("/").append(rev.seen).append(")"); }
   if (heavyWakelock) { if (reason.length() > 0) reason.append(" + "); reason.append("Wakelock ").append(Math.round(bs.wakelockMs / 60000.0)).append(Lang.pick(" min"," د")); }
   if (heavyAlarm) { if (reason.length() > 0) reason.append(" + "); reason.append(bs.alarmWakeups).append(Lang.pick(" alarms"," تنبيه")); }
   if (heavyMah) { if (reason.length() > 0) reason.append(" + "); reason.append(String.format(Locale.US, "%.0f mAh", bs.mah)); }

   double curMahHr = (bs != null && statsHrs > 0 && bs.mah > 0) ? (bs.mah / statsHrs) : -1;
   double curWlMinHr = (bs != null && statsHrs > 0 && bs.wakelockMs > 0) ? ((bs.wakelockMs / 60000.0) / statsHrs) : -1;
   out.add(new Decision(pkg, level, conf, reason.toString(), curMahHr, curWlMinHr));
  }

  out.sort((a, b) -> Double.compare(b.confidence, a.confidence));
  return out;
 }

 private static volatile String lastEvalRejection = "";
 static String lastEvalRejection() { return lastEvalRejection; }

 static Evaluation evaluate(ActionRecord rec, List<Model.Point> rows, long nowMs) {
  return evaluateWithPerApp(rec, rows, null, nowMs);
 }

 /**
  * Strict automated evaluation entrypoint (Phase 3A.1).
  * Requires verified same-epoch delta evidence whenever per-app baselines exist.
  * Never declares success on unverified, truncated, missing, or incomplete data.
  */
 static Evaluation evaluateVerified(ActionRecord rec, List<Model.Point> rows,
                                    BatteryStatsParser.Report verifiedDelta, long nowMs) {
  lastEvalRejection = "";
  if (rec == null || !STATUS_ACTIVE.equals(rec.status)) {
   lastEvalRejection = "inactive_record";
   return null;
  }
  boolean needsPerApp = rec.beforeMahHr > 0.5 || rec.beforeWlMinHr > 0.5;
  if (needsPerApp) {
   if (verifiedDelta == null) {
    lastEvalRejection = "no_diff";
    return null;
   }
   if (verifiedDelta.truncated) {
    lastEvalRejection = "truncated";
    return null;
   }
   if (!verifiedDelta.deltaVerified || !EvidenceValidator.hasVerifiedEpoch(verifiedDelta)) {
    lastEvalRejection = "unverified_epoch";
    return null;
   }
   if (verifiedDelta.timeOnBatteryMs <= EvidenceValidator.MIN_ACTION_WINDOW_MS) {
    lastEvalRejection = "window_too_short";
    return null;
   }
   return evaluateWithPerApp(rec, rows, verifiedDelta, nowMs);
  }
  return evaluateWithPerApp(rec, rows, null, nowMs);
 }

 /**
  * v1.1/2.0 precision evaluator: prefers the specific app's own BatteryStats delta
  * (mAh/hr or wakelock min/hr) to eliminate false rollbacks from unrelated gaming/GPS.
  * Rejects ambiguous/shared/system/isolated/low-attribution/incomplete evidence rather
  * than declaring false optimization success.
  */
 static Evaluation evaluateWithPerApp(ActionRecord rec, List<Model.Point> rows,
                                      BatteryStatsParser.Report freshStats, long nowMs) {
  lastEvalRejection = "";
  if (rec == null || !STATUS_ACTIVE.equals(rec.status)) {
   lastEvalRejection = "inactive_record";
   return null;
  }

  boolean hasPerAppBaseline = rec.beforeMahHr > 0.5 || rec.beforeWlMinHr > 0.5;
  // 1) Try per-app BatteryStats delta first
  if (freshStats != null && !freshStats.truncated && freshStats.timeOnBatteryMs > EvidenceValidator.MIN_ACTION_WINDOW_MS && hasPerAppBaseline) {
   double hrs = freshStats.timeOnBatteryMs / 3600000.0;
   BatteryStatsParser.AppDrain match = null;
   for (BatteryStatsParser.AppDrain ad : freshStats.topApps) {
    if (rec.pkg.equals(ad.label)) { match = ad; break; }
   }
   if (match == null) {
    lastEvalRejection = "missing_app";
    return null;
   }
   EvidenceValidator.Result ar = EvidenceValidator.validateAppForAuto(match);
   if (!ar.eligible) {
    lastEvalRejection = ar.reasonCode;
    return null;
   }

   boolean improved = false;
   String metricNote;
   double recordedAfter;
   if (rec.beforeMahHr > 0.5) {
    EvidenceValidator.Result er = EvidenceValidator.validateMetricForEvaluation("energy", match.energyState, match.mah);
    if (!er.eligible) {
     lastEvalRejection = er.reasonCode;
     return null;
    }
    double afterMahHr = match.mah / hrs;
    double pct = ((afterMahHr - rec.beforeMahHr) / rec.beforeMahHr) * 100.0;
    improved = pct <= -10.0;
    recordedAfter = afterMahHr;
    metricNote = String.format(Locale.US, Lang.pick("App drain %.1f → %.1f mAh/hr (%+.0f%%)","سحب التطبيق %.1f ← %.1f mAh/س (%+.0f%%)"), rec.beforeMahHr, afterMahHr, pct);
   } else {
    // STRICT per-UID check: never infer wakelock availability from report-wide hasWakelockSection.
    EvidenceValidator.Result wr = EvidenceValidator.validateMetricForEvaluation("wakelock", match.wakelockState, match.wakelockMs);
    if (!wr.eligible) {
     lastEvalRejection = wr.reasonCode;
     return null;
    }
    double afterWlMinHr = (match.wakelockMs / 60000.0) / hrs;
    double pct = ((afterWlMinHr - rec.beforeWlMinHr) / rec.beforeWlMinHr) * 100.0;
    improved = pct <= -15.0;
    recordedAfter = afterWlMinHr;
    metricNote = String.format(Locale.US, Lang.pick("Wakelock %.1f → %.1f min/hr (%+.0f%%)","Wakelock %.1f ← %.1f د/س (%+.0f%%)"), rec.beforeWlMinHr, afterWlMinHr, pct);
   }
   if (improved) {
    ActionRecord kept = new ActionRecord(rec.pkg, rec.level, rec.prevBucket, rec.beforeRate,
     rec.appliedAt, recordedAfter, STATUS_KEPT, 0, rec.reason, rec.beforeMahHr, rec.beforeWlMinHr);
    return new Evaluation(kept, false, Lang.pick("Restriction succeeded for ","نجح تقييد ") + rec.pkg + " (" + metricNote + Lang.pick(") — kept.",") — تم التثبيت."));
   }
   ActionRecord rb = new ActionRecord(rec.pkg, rec.level, rec.prevBucket, rec.beforeRate,
    rec.appliedAt, recordedAfter, STATUS_ROLLED_BACK, nowMs + COOLDOWN_MS, rec.reason, rec.beforeMahHr, rec.beforeWlMinHr);
   return new Evaluation(rb, true, Lang.pick("Auto-rolled back ","تراجع تلقائي عن ") + rec.pkg + " (" + metricNote + ").");
  }

  // Never fall back to unrelated device-level samples when a per-app baseline exists.
  if (hasPerAppBaseline) {
   lastEvalRejection = freshStats == null ? "no_diff" : (freshStats.truncated ? "truncated" : "window_too_short");
   return null;
  }

  // 2) Fallback: device-level discharge rate after >= 3 valid post-action samples
  if (rows == null) {
   lastEvalRejection = "insufficient_samples";
   return null;
  }
  double afterSum = 0;
  int afterCount = 0;
  for (Model.Point p : rows) {
   if (p == null || !p.isValidSample() || p.timestamp <= rec.appliedAt) continue;
   afterSum += p.rate;
   afterCount++;
  }
  if (afterCount < 3 || rec.beforeRate <= 0.1) {
   lastEvalRejection = "insufficient_samples";
   return null;
  }

  double afterAvg = afterSum / afterCount;
  double deltaPct = ((afterAvg - rec.beforeRate) / rec.beforeRate) * 100.0;
  if (deltaPct <= -5.0) {
   ActionRecord kept = new ActionRecord(rec.pkg, rec.level, rec.prevBucket, rec.beforeRate,
    rec.appliedAt, afterAvg, STATUS_KEPT, 0, rec.reason, rec.beforeMahHr, rec.beforeWlMinHr);
   return new Evaluation(kept, false,
    String.format(Locale.US, Lang.pick("Restricted %s (drain fell %.0f%%) — kept.","نجح تقييد %s (السحب قل %.0f%%) — تم التثبيت."), rec.pkg, Math.abs(deltaPct)));
  }
  ActionRecord rb = new ActionRecord(rec.pkg, rec.level, rec.prevBucket, rec.beforeRate,
   rec.appliedAt, afterAvg, STATUS_ROLLED_BACK, nowMs + COOLDOWN_MS, rec.reason, rec.beforeMahHr, rec.beforeWlMinHr);
  return new Evaluation(rb, true,
   String.format(Locale.US, Lang.pick("Auto-rolled back %s (no clear gain: %.1f → %.1f /hr).","تراجع تلقائي عن %s (لا يوجد تحسّن واضح: %.1f ← %.1f /س)."), rec.pkg, rec.beforeRate, afterAvg));
 }
}
