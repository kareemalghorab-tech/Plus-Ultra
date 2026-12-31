package eg.kareem.pulse;

/**
 * Centralized, pure-Java evidence eligibility validator & state tracker (Phase 3A.1).
 *
 * Explicitly separates:
 *  - Informational display cache (allows epoch-less/stale reports with uncertainty labels)
 *  - Recommendation-grade evidence (non-truncated, non-system, attribution >= 0.35)
 *  - Automated-action-grade evidence (strict: verified non-empty epoch, no reset,
 *    non-truncated, non-stale, monotonic timing, non-shared single-app UID with
 *    attributionScore >= 0.60, known non-negative mAh)
 *
 * Invalidates decision-grade evidence on charging start/stop, brief charge bursts,
 * BatteryStats resets, reboots, monotonic discontinuities, and epoch changes,
 * requiring a fresh valid baseline before automated evaluations resume.
 */
final class EvidenceValidator {
 static final int GRADE_INFO = 0;
 static final int GRADE_RECOMMEND = 1;
 static final int GRADE_AUTO = 2;

 static final long MIN_DIFF_ELAPSED_MS = 10 * 60_000L;      // 10 min between snapshots to form a diff
 static final long MIN_ACTION_WINDOW_MS = 30 * 60_000L;     // 30 min minimum for action evaluation
 static final long MAX_DIFF_GAP_MS = 6L * 3600_000L;        // 6 hr maximum compatible window
 static final long MAX_EVIDENCE_AGE_MS = 60 * 60_000L;      // 1 hr staleness cap for action delta
 static final long CLOCK_SLACK_MS = 60_000L;                // 1 min jitter allowance vs elapsedRealtime
 static final double MIN_RECOMMEND_ATTRIBUTION = 0.35;
 static final double MIN_AUTO_ATTRIBUTION = 0.60;

 static final class Result {
  final int grade;          // GRADE_INFO / GRADE_RECOMMEND / GRADE_AUTO
  final boolean eligible;
  final String reasonCode;
  final String reasonText;

  Result(int grade, boolean eligible, String reasonCode, String reasonText) {
   this.grade = grade;
   this.eligible = eligible;
   this.reasonCode = reasonCode == null ? "" : reasonCode;
   this.reasonText = reasonText == null ? "" : reasonText;
  }
 }

 static boolean hasVerifiedEpoch(BatteryStatsParser.Report r) {
  return r != null && r.epoch != null && !r.epoch.trim().isEmpty();
 }

 static boolean isEligibleForRecommendation(BatteryStatsParser.AppDrain a) {
  if (a == null || a.sharedUid || !a.restrictable || a.isSystemUid) return false;
  if (a.uidKind != UidResolver.KIND_APP) return false;
  if (a.attributionScore < MIN_RECOMMEND_ATTRIBUTION) return false;
  return a.mah > 0 || a.backgroundEvidence;
 }

 static boolean isEligibleForAutoAction(BatteryStatsParser.AppDrain a) {
  if (a == null || a.sharedUid || !a.restrictable || a.isSystemUid) return false;
  if (a.uidKind != UidResolver.KIND_APP) return false;
  if (a.attributionScore < MIN_AUTO_ATTRIBUTION) return false;
  // Require at least one explicitly measured, usable per-UID metric (energy or wakelock).
  boolean hasEnergy = BatteryStatsParser.isMetricUsable(a.energyState) && a.mah >= 0.0;
  boolean hasWl = BatteryStatsParser.isMetricUsable(a.wakelockState) && a.wakelockMs >= 0L;
  return hasEnergy || hasWl;
 }

 static Result validateMetricForEvaluation(String metricName, int state, double value) {
  if (state == BatteryStatsParser.METRIC_UNSUPPORTED) {
   String code = "unsupported_" + metricName + "_data";
   return new Result(GRADE_INFO, false, code, reasonText(code));
  }
  if (state == BatteryStatsParser.METRIC_INVALID) {
   String code = "invalid_" + metricName + "_data";
   return new Result(GRADE_INFO, false, code, reasonText(code));
  }
  if (state == BatteryStatsParser.METRIC_RESET) {
   String code = metricName + "_reset";
   return new Result(GRADE_INFO, false, code, reasonText(code));
  }
  if (!BatteryStatsParser.isMetricUsable(state) || !Double.isFinite(value) || value < 0.0) {
   String code = "missing_" + metricName + "_data";
   return new Result(GRADE_RECOMMEND, false, code, reasonText(code));
  }
  return new Result(GRADE_AUTO, true, "ok", reasonText("ok"));
 }

 static Result validateSnapshot(BatteryStatsParser.Report r, long snapshotWallMs, long nowWallMs, long maxAgeMs) {
  if (r == null || !r.hasData()) {
   return new Result(GRADE_INFO, false, "empty_snapshot", reasonText("empty_snapshot"));
  }
  if (r.truncated) {
   return new Result(GRADE_INFO, false, "truncated", reasonText("truncated"));
  }
  if (r.timeOnBatteryMs <= 0) {
   return new Result(GRADE_INFO, false, "invalid_window", reasonText("invalid_window"));
  }
  if (snapshotWallMs > 0L && nowWallMs > 0L && IntervalEngine.isSnapshotStale(snapshotWallMs, nowWallMs, maxAgeMs)) {
   return new Result(GRADE_INFO, false, "stale_snapshot", reasonText("stale_snapshot"));
  }
  if (!hasVerifiedEpoch(r)) {
   return new Result(GRADE_RECOMMEND, false, "missing_epoch", reasonText("missing_epoch"));
  }
  return new Result(GRADE_AUTO, true, "ok", reasonText("ok"));
 }

 static Result validateDiff(BatteryStatsParser.DiffResult diff, long elapsedMs, long maxGapMs) {
  if (diff == null) {
   return new Result(GRADE_INFO, false, "no_diff", reasonText("no_diff"));
  }
  if (diff.resetDetected) {
   String code = diff.resetReason.isEmpty() ? "stats_reset" : diff.resetReason;
   return new Result(GRADE_INFO, false, code, reasonText(code));
  }
  if (!diff.epochVerified) {
   return new Result(GRADE_RECOMMEND, false, "unverified_epoch", reasonText("unverified_epoch"));
  }
  if (elapsedMs < 0L) {
   return new Result(GRADE_INFO, false, "invalid_timing", reasonText("invalid_timing"));
  }
  if (elapsedMs > maxGapMs) {
   return new Result(GRADE_INFO, false, "window_too_long", reasonText("window_too_long"));
  }
  double deltaMs = diff.deltaTimeHrs * 3_600_000.0;
  if (!Double.isFinite(deltaMs) || deltaMs <= 0.0 || deltaMs > elapsedMs + CLOCK_SLACK_MS) {
   return new Result(GRADE_INFO, false, "window_mismatch", reasonText("window_mismatch"));
  }
  return new Result(GRADE_AUTO, true, "ok", reasonText("ok"));
 }

 static Result validateAppForAuto(BatteryStatsParser.AppDrain a) {
  if (a == null) return new Result(GRADE_INFO, false, "missing_app", reasonText("missing_app"));
  if (a.uidKind == UidResolver.KIND_ROOT_KERNEL || a.isSystemUid) {
   return new Result(GRADE_INFO, false, "system_uid", reasonText("system_uid"));
  }
  if (a.uidKind == UidResolver.KIND_ISOLATED) {
   return new Result(GRADE_INFO, false, "isolated_uid", reasonText("isolated_uid"));
  }
  if (a.uidKind == UidResolver.KIND_UNKNOWN) {
   return new Result(GRADE_INFO, false, "unknown_uid", reasonText("unknown_uid"));
  }
  if (a.sharedUid || !a.restrictable) {
   return new Result(GRADE_INFO, false, "shared_or_protected_uid", reasonText("shared_or_protected_uid"));
  }
  if (a.attributionScore < MIN_AUTO_ATTRIBUTION) {
   return new Result(GRADE_RECOMMEND, false, "low_attribution", reasonText("low_attribution"));
  }
  boolean hasEnergy = BatteryStatsParser.isMetricUsable(a.energyState) && a.mah >= 0.0;
  boolean hasWl = BatteryStatsParser.isMetricUsable(a.wakelockState) && a.wakelockMs >= 0L;
  if (!hasEnergy && !hasWl) {
   return new Result(GRADE_RECOMMEND, false, "missing_mah", reasonText("missing_mah"));
  }
  return new Result(GRADE_AUTO, true, "ok", reasonText("ok"));
 }

 static String reasonText(String code) {
  if (code == null || code.isEmpty()) return "";
  if ("ok".equals(code)) return Lang.pick("Verified same-epoch evidence", "أدلة موثّقة من نفس دورة القياس");
  if ("missing_epoch".equals(code) || "unverified_epoch".equals(code)) {
   return Lang.pick("Display-only: missing/unverified measurement epoch", "للعرض فقط: دورة القياس (epoch) مفقودة أو غير موثّقة");
  }
  if ("truncated".equals(code)) return Lang.pick("Rejected: truncated BatteryStats dump", "مرفوض: تقرير BatteryStats مبتور");
  if ("stale_snapshot".equals(code)) return Lang.pick("Rejected: stale BatteryStats snapshot", "مرفوض: لقطة BatteryStats قديمة");
  if ("charging_started".equals(code)) return Lang.pick("Evidence reset: charging started", "تم تصفير الأدلة: بدأ الشحن");
  if ("charging_stopped".equals(code)) return Lang.pick("Evidence reset: charging stopped", "تم تصفير الأدلة: توقف الشحن");
  if ("charge_burst".equals(code)) return Lang.pick("Evidence reset: brief charging burst detected", "تم تصفير الأدلة: رُصد شحن قصير");
  if ("epoch_changed".equals(code)) return Lang.pick("Evidence reset: new charge cycle epoch", "تم تصفير الأدلة: دورة شحن جديدة");
  if ("reboot_detected".equals(code)) return Lang.pick("Evidence reset: device rebooted", "تم تصفير الأدلة: أُعيد تشغيل الجهاز");
  if ("invalid_timing".equals(code) || "time_rollback".equals(code) || "counter_discontinuity".equals(code)) {
   return Lang.pick("Evidence reset: monotonic timing or counter discontinuity", "تم تصفير الأدلة: عدم استمرارية الوقت أو العدادات");
  }
  if ("window_too_long".equals(code) || "window_mismatch".equals(code) || "invalid_window".equals(code)) {
   return Lang.pick("Rejected: incompatible measurement window", "مرفوض: نافذة قياس غير متوافقة");
  }
  if ("window_too_short".equals(code)) return Lang.pick("Insufficient window (<30 min)", "نافذة غير كافية (أقل من 30 د)");
  if ("baseline_seeded".equals(code)) return Lang.pick("Baseline recorded — waiting for next compatible snapshot", "تم تسجيل خط الأساس — بانتظار اللقطة المتوافقة التالية");
  if ("shared_or_protected_uid".equals(code)) return Lang.pick("Blocked: shared or protected UID", "محظور: UID مشترك أو محمي");
  if ("system_uid".equals(code)) return Lang.pick("Blocked: system/kernel UID", "محظور: UID خاص بالنظام أو النواة");
  if ("isolated_uid".equals(code)) return Lang.pick("Blocked: isolated process UID", "محظور: عملية معزولة");
  if ("unknown_uid".equals(code)) return Lang.pick("Blocked: unresolved UID", "محظور: UID غير محلّل");
  if ("low_attribution".equals(code)) return Lang.pick("Insufficient attribution confidence for auto action", "ثقة نسبة الاستهلاك غير كافية للإجراء التلقائي");
  if ("missing_mah".equals(code) || "missing_energy_data".equals(code)) return Lang.pick("Missing energy measurement (unknown)", "قياس الطاقة غير متاح (غير معروف)");
  if ("unsupported_energy_data".equals(code)) return Lang.pick("Energy measurement unsupported in source format", "قياس الطاقة غير مدعوم في صيغة التقرير");
  if ("invalid_energy_data".equals(code) || "energy_reset".equals(code)) return Lang.pick("Invalid or reset energy counter", "عداد الطاقة غير صالح أو أُعيد ضبطه");
  if ("missing_wakelock_data".equals(code)) return Lang.pick("Missing per-UID wakelock evidence", "بيانات Wakelock الخاصة بهذا التطبيق غير متاحة");
  if ("unsupported_wakelock_data".equals(code)) return Lang.pick("Wakelock measurement unsupported in source format", "قياس Wakelock غير مدعوم في صيغة التقرير");
  if ("invalid_wakelock_data".equals(code) || "wakelock_reset".equals(code)) return Lang.pick("Invalid or reset wakelock counter", "عداد Wakelock غير صالح أو أُعيد ضبطه");
  if ("no_eligible_apps".equals(code)) return Lang.pick("No auto-eligible single-app entries in delta", "لا توجد تطبيقات فردية مؤهلة للقرار التلقائي");
  if ("predates_action".equals(code)) return Lang.pick("Delta window started before optimization action", "نافذة القياس بدأت قبل تنفيذ الإجراء");
  if ("baseline_restored".equals(code)) return Lang.pick("Continuity verified across restart — awaiting fresh snapshot", "تم التحقق من الاستمرارية بعد إعادة التشغيل — بانتظار لقطة جديدة");
  if ("baseline_corrupt".equals(code)) return Lang.pick("Saved baseline corrupt or missing — cleared safely", "خط الأساس المحفوظ تالف أو مفقود — تم مسحه بأمان");
  if ("boot_count_unavailable".equals(code)) return Lang.pick("Evidence reset: boot count unavailable", "تم تصفير الأدلة: عداد الإقلاع غير متاح");
  if ("clock_rollback".equals(code)) return Lang.pick("Evidence reset: wall clock moved backward", "تم تصفير الأدلة: تراجع ساعة النظام");
  if ("clock_drift".equals(code)) return Lang.pick("Evidence reset: excessive clock drift vs monotonic time", "تم تصفير الأدلة: انحراف كبير بين ساعة النظام والوقت الرتيب");
  return Lang.pick("Evidence unavailable or unverified", "الأدلة غير متاحة أو غير موثّقة");
 }

 /**
  * Stateful separator between informational display cache and decision-grade
  * BatteryStats delta evidence. Used directly by Saver and regression tests.
  */
 static final class Tracker {
  private BatteryStatsParser.Report displayStats;
  private BatteryStatsParser.Report decisionBaseline;
  private BatteryStatsParser.DiffResult decisionDiff;
  private long decisionBaselineElapsedMs = -1L;
  private long decisionUpdatedElapsedMs = -1L;
  private long decisionDeltaStartWallMs = -1L;
  private long decisionDeltaEndWallMs = -1L;
  private String lastStatusCode = "no_diff";
  private String lastRejectionCode = "";
  private long evidenceGen = 1L;

  synchronized void resetAll() {
   displayStats = null;
   clearDecisionState("user_reset");
  }

  synchronized void invalidateDecisionEvidence(String reasonCode) {
   clearDecisionState(reasonCode == null || reasonCode.isEmpty() ? "invalidated" : reasonCode);
  }

  private PersistedBaseline pendingRestart;
  private void clearDecisionState(String code) {
   pendingRestart = null;
   decisionBaseline = null;
   decisionDiff = null;
   decisionBaselineElapsedMs = -1L;
   decisionUpdatedElapsedMs = -1L;
   decisionDeltaStartWallMs = -1L;
   decisionDeltaEndWallMs = -1L;
   lastStatusCode = code;
   lastRejectionCode = code;
   evidenceGen++;
  }

  synchronized BatteryStatsParser.Report displayStats() { return displayStats; }
  synchronized String lastStatusCode() { return lastStatusCode; }
  synchronized String lastRejectionCode() { return lastRejectionCode; }
  synchronized long lastDeltaStartWallMs() { return decisionDeltaStartWallMs; }
  synchronized long lastDeltaEndWallMs() { return decisionDeltaEndWallMs; }
  synchronized long evidenceGeneration() { return evidenceGen; }
  synchronized String currentEpoch() { return decisionBaseline != null && decisionBaseline.epoch != null ? decisionBaseline.epoch : ""; }
  synchronized boolean isChargingBoundary() {
   return "charging_started".equals(lastStatusCode) || "charging_stopped".equals(lastStatusCode)
    || "charge_burst".equals(lastStatusCode) || "epoch_changed".equals(lastStatusCode);
  }
  synchronized boolean hasDecisionDiff() { return decisionDiff != null && !decisionDiff.resetDetected && decisionDiff.epochVerified; }
  synchronized String statusText() { return reasonText(lastStatusCode); }

  /**
   * Records a parsed BatteryStats snapshot.
   * Valid reports update the display cache (even if epoch-less).
   * Only non-truncated, epoch-verified snapshots can seed or advance decision-grade diffs.
   */
  synchronized Result recordSnapshot(BatteryStatsParser.Report r, long nowElapsedMs, long nowWallMs) {
   if (r == null || !r.hasData()) {
    lastRejectionCode = "empty_snapshot";
    return new Result(GRADE_INFO, false, "empty_snapshot", reasonText("empty_snapshot"));
   }
   if (r.truncated) {
    lastRejectionCode = "truncated";
    return new Result(GRADE_INFO, false, "truncated", reasonText("truncated"));
   }
   if (r.timeOnBatteryMs <= 0) {
    lastRejectionCode = "invalid_window";
    return new Result(GRADE_INFO, false, "invalid_window", reasonText("invalid_window"));
   }

   // Always preserve informational display cache for valid non-truncated snapshots.
   displayStats = r;

   if (!hasVerifiedEpoch(r)) {
    // Never allow epoch-less snapshots to seed or advance automated decision evidence.
    clearDecisionState("missing_epoch");
    return new Result(GRADE_RECOMMEND, false, "missing_epoch", reasonText("missing_epoch"));
   }

   if (pendingRestart != null) {
    PersistedBaseline old = pendingRestart;
    pendingRestart = null;
    String reason = !old.epoch.equals(r.epoch) ? "epoch_changed"
      : (!Double.isFinite(r.timeOnBatteryMs) || r.timeOnBatteryMs < old.timeOnBatteryMs) ? "time_rollback"
      : nowElapsedMs < old.baselineElapsedMs || nowWallMs < old.baselineWallMs ? "invalid_timing"
      : nowElapsedMs - old.baselineElapsedMs > MAX_DIFF_GAP_MS ? "window_too_long"
      : Math.abs((nowWallMs-old.baselineWallMs)-(nowElapsedMs-old.baselineElapsedMs)) > PersistedBaseline.MAX_CLOCK_DRIFT_MS ? "clock_drift" : "";
    if (!reason.isEmpty()) {
     clearDecisionState(reason);
     return new Result(GRADE_INFO, false, reason, reasonText(reason));
    }
   }
   if (decisionBaseline == null || decisionBaselineElapsedMs < 0L) {
    decisionBaseline = r;
    decisionBaselineElapsedMs = nowElapsedMs;
    decisionUpdatedElapsedMs = nowElapsedMs;
    decisionDiff = null;
    decisionDeltaStartWallMs = -1L;
    decisionDeltaEndWallMs = -1L;
    lastStatusCode = "baseline_seeded";
    lastRejectionCode = "";
    return new Result(GRADE_RECOMMEND, false, "baseline_seeded", reasonText("baseline_seeded"));
   }

   if (nowElapsedMs < decisionBaselineElapsedMs || nowElapsedMs < decisionUpdatedElapsedMs) {
    clearDecisionState("invalid_timing");
    return new Result(GRADE_INFO, false, "invalid_timing", reasonText("invalid_timing"));
   }

   long elapsed = nowElapsedMs - decisionBaselineElapsedMs;
   BatteryStatsParser.DiffResult diff = BatteryStatsParser.diff(decisionBaseline, r);
   if (diff.resetDetected || !diff.epochVerified) {
    String code = diff.resetDetected ? (diff.resetReason.isEmpty() ? "stats_reset" : diff.resetReason) : "unverified_epoch";
    decisionDiff = null;
    decisionDeltaStartWallMs = -1L;
    decisionDeltaEndWallMs = -1L;
    decisionBaseline = r;
    decisionBaselineElapsedMs = nowElapsedMs;
    decisionUpdatedElapsedMs = nowElapsedMs;
    lastStatusCode = code;
    lastRejectionCode = code;
    evidenceGen++;
    return new Result(GRADE_INFO, false, code, reasonText(code));
   }

   if (elapsed < MIN_DIFF_ELAPSED_MS) {
    return new Result(GRADE_RECOMMEND, false, "window_too_short", reasonText("window_too_short"));
   }

   Result vr = validateDiff(diff, elapsed, MAX_DIFF_GAP_MS);
   if (!vr.eligible) {
    decisionDiff = null;
    decisionDeltaStartWallMs = -1L;
    decisionDeltaEndWallMs = -1L;
    decisionBaseline = r;
    decisionBaselineElapsedMs = nowElapsedMs;
    decisionUpdatedElapsedMs = nowElapsedMs;
    lastStatusCode = vr.reasonCode;
    lastRejectionCode = vr.reasonCode;
    evidenceGen++;
    return vr;
   }

   decisionDeltaStartWallMs = nowWallMs - elapsed;
   decisionDeltaEndWallMs = nowWallMs;
   decisionDiff = diff;
   decisionBaseline = r;
   decisionBaselineElapsedMs = nowElapsedMs;
   decisionUpdatedElapsedMs = nowElapsedMs;
   lastStatusCode = "ok";
   lastRejectionCode = "";
   return vr;
  }

  /**
   * Builds a strictly validated, verified-epoch delta Report suitable for automated
   * AI action evaluation, or returns null and records lastRejectionCode.
   */
  synchronized BatteryStatsParser.Report buildVerifiedActionDelta(long appliedAtWallMs,
                                                                   long nowElapsedMs,
                                                                   long nowWallMs,
                                                                   long maxAgeMs) {
   if (decisionDiff == null || decisionDiff.resetDetected || !decisionDiff.epochVerified) {
    lastRejectionCode = decisionDiff == null ? (lastStatusCode.isEmpty() ? "no_diff" : lastStatusCode) : "unverified_epoch";
    return null;
   }
   if (nowElapsedMs < decisionUpdatedElapsedMs) {
    clearDecisionState("invalid_timing");
    return null;
   }
   if ((nowElapsedMs - decisionUpdatedElapsedMs) > maxAgeMs
       || IntervalEngine.isSnapshotStale(decisionDeltaEndWallMs, nowWallMs, maxAgeMs)) {
    lastRejectionCode = "stale_snapshot";
    return null;
   }
   if (decisionDeltaStartWallMs < appliedAtWallMs) {
    lastRejectionCode = "predates_action";
    return null;
   }
   double deltaMs = decisionDiff.deltaTimeHrs * 3_600_000.0;
   if (deltaMs <= MIN_ACTION_WINDOW_MS || deltaMs > MAX_DIFF_GAP_MS) {
    lastRejectionCode = deltaMs <= MIN_ACTION_WINDOW_MS ? "window_too_short" : "window_too_long";
    return null;
   }

   BatteryStatsParser.Report d = new BatteryStatsParser.Report();
   d.epoch = decisionBaseline != null ? decisionBaseline.epoch : "";
   d.sourceFormat = decisionBaseline != null ? decisionBaseline.sourceFormat : "text";
   d.timeOnBatteryMs = deltaMs;
   d.deltaVerified = true;
   d.hasWakelockSection = false;
   for (BatteryStatsParser.AppDrain a : decisionDiff.pairedApps) {
    if (isEligibleForAutoAction(a)) {
     d.topApps.add(a);
     if (BatteryStatsParser.isMetricUsable(a.wakelockState)) d.hasWakelockSection = true;
    }
   }
   if (d.topApps.isEmpty()) {
    lastRejectionCode = "no_eligible_apps";
    return null;
   }
   lastRejectionCode = "";
   return d;
  }

  /** Counts auto-eligible candidate apps in the current verified, non-stale diff (for ScreenOffOptimizer). */
  synchronized int countAutoEligibleIdleCandidates(long nowElapsedMs, long nowWallMs, long maxAgeMs) {
   if (decisionDiff == null || decisionDiff.resetDetected || !decisionDiff.epochVerified) return 0;
   if (nowElapsedMs < decisionUpdatedElapsedMs || (nowElapsedMs - decisionUpdatedElapsedMs) > maxAgeMs) return 0;
   if (IntervalEngine.isSnapshotStale(decisionDeltaEndWallMs, nowWallMs, maxAgeMs)) return 0;
   if (decisionDiff.deltaTimeHrs < 0.166 || decisionDiff.deltaTimeHrs > 6.0) return 0;
   int count = 0;
   for (BatteryStatsParser.AppDrain item : decisionDiff.deltaApps) {
    if (isEligibleForAutoAction(item)
        && BatteryStatsParser.isMetricUsable(item.wakelockState) && item.wakelockMs >= 600_000L
        && BatteryStatsParser.isMetricUsable(item.alarmState) && item.alarmWakeups >= 40) {
     count++;
    }
   }
   return count;
  }

  synchronized CorrelationSnapshot getVerifiedCorrelationSnapshot(long nowElapsedMs, long nowWallMs, long maxAgeMs) {
   boolean boundary = isChargingBoundary();
   BatteryStatsParser.Report d = buildVerifiedActionDelta(0L, nowElapsedMs, nowWallMs, maxAgeMs);
   String code = d != null ? "ok" : (lastRejectionCode.isEmpty() ? lastStatusCode : lastRejectionCode);
   return new CorrelationSnapshot(d, decisionDeltaStartWallMs, decisionDeltaEndWallMs, boundary, code);
  }
 }

 /** Atomic snapshot of current decision-grade delta and real timestamps for 3.5A correlation. */
 static final class CorrelationSnapshot {
  final BatteryStatsParser.Report verifiedDelta;
  final long deltaStartWallMs;
  final long deltaEndWallMs;
  final boolean chargingBoundary;
  final String rejectionCode;

  CorrelationSnapshot(BatteryStatsParser.Report verifiedDelta, long deltaStartWallMs,
                      long deltaEndWallMs, boolean chargingBoundary, String rejectionCode) {
   this.verifiedDelta = verifiedDelta;
   this.deltaStartWallMs = deltaStartWallMs;
   this.deltaEndWallMs = deltaEndWallMs;
   this.chargingBoundary = chargingBoundary;
   this.rejectionCode = rejectionCode == null ? "" : rejectionCode;
  }
 }

 /**
  * Bounded private minimal baseline persisted across process death (Item 2).
  * Stores strictly numeric continuity metadata + verified epoch — zero raw dumps,
  * zero package names, zero UIDs. Never triggers stale automatic actions.
  */
 static final class PersistedBaseline {
  static final int VERSION = 1;
  static final long MAX_CLOCK_DRIFT_MS = 5 * 60_000L;
  static final int CHARGE_BURST_DELTA_UAH = 5_000;

  final int bootCount;
  final int chargingFlag;      // 0 discharging, 1 charging/full
  final int chargeCounter;     // -1 if unavailable
  final String epoch;
  final long baselineElapsedMs;
  final long baselineWallMs;
  final long timeOnBatteryMs;
  final long savedAtWallMs;

  PersistedBaseline(int bootCount, int chargingFlag, int chargeCounter, String epoch,
                    long baselineElapsedMs, long baselineWallMs, long timeOnBatteryMs, long savedAtWallMs) {
   this.bootCount = bootCount;
   this.chargingFlag = chargingFlag;
   this.chargeCounter = chargeCounter;
   this.epoch = epoch == null ? "" : epoch.replace('|', '_').replace('\n', ' ').trim();
   this.baselineElapsedMs = baselineElapsedMs;
   this.baselineWallMs = baselineWallMs;
   this.timeOnBatteryMs = timeOnBatteryMs;
   this.savedAtWallMs = savedAtWallMs;
  }

  String encode() {
   return "v" + VERSION + "|" + bootCount + "|" + chargingFlag + "|" + chargeCounter + "|"
    + epoch + "|" + baselineElapsedMs + "|" + baselineWallMs + "|" + timeOnBatteryMs + "|" + savedAtWallMs;
  }

  static PersistedBaseline decode(String raw) {
   if (raw == null || raw.isEmpty() || raw.length() > 512) return null;
   String[] p = raw.split("\\|", 9);
   if (p.length != 9 || !("v" + VERSION).equals(p[0])) return null;
   try {
    int boot = Integer.parseInt(p[1]);
    int chg = Integer.parseInt(p[2]);
    int cc = Integer.parseInt(p[3]);
    String ep = p[4].trim();
    long el = Long.parseLong(p[5]);
    long wa = Long.parseLong(p[6]);
    long bat = Long.parseLong(p[7]);
    long sv = Long.parseLong(p[8]);
    if (ep.isEmpty() || el < 0L || wa <= 0L || bat < 0L) return null;
    return new PersistedBaseline(boot, chg, cc, ep, el, wa, bat, sv);
   } catch (NumberFormatException ignored) {
    return null;
   }
  }

  /**
   * Validates continuity across process death. Returns "ok" if continuous,
   * or an explicit invalidation reason code otherwise.
   */
  String validateContinuity(int curBootCount, int curChargingFlag, int curChargeCounter,
                            long nowElapsedMs, long nowWallMs, long maxAgeMs) {
   if (epoch.isEmpty()) return "missing_epoch";
   if (bootCount < 0 || curBootCount < 0) return "boot_count_unavailable";
   if (bootCount != curBootCount) return "reboot_detected";
   if (chargingFlag != 0 || curChargingFlag != 0) return "charging_boundary";
   if (chargeCounter > 0 && curChargeCounter > 0 && curChargeCounter > (long)chargeCounter + CHARGE_BURST_DELTA_UAH) {
    return "charge_burst";
   }
   if (nowElapsedMs < baselineElapsedMs) return "invalid_timing";
   if (nowWallMs < baselineWallMs) return "clock_rollback";
   long cap = maxAgeMs > 0L ? Math.min(maxAgeMs, MAX_DIFF_GAP_MS) : MAX_DIFF_GAP_MS;
   long elDelta = nowElapsedMs - baselineElapsedMs;
   long waDelta = nowWallMs - baselineWallMs;
   if (elDelta > cap || waDelta > cap) return "window_too_long";
   if (Math.abs(waDelta - elDelta) > MAX_CLOCK_DRIFT_MS) return "clock_drift";
   return "ok";
  }
 }

 /** Restores continuity metadata into a Tracker ONLY if all checks pass; never fabricates per-UID diffs. */
 static Result restoreBaselineInto(Tracker tracker, String encoded,
                                   int curBootCount, int curChargingFlag, int curChargeCounter,
                                   long nowElapsedMs, long nowWallMs, long maxAgeMs) {
  if (tracker == null) return new Result(GRADE_INFO, false, "baseline_missing", reasonText("baseline_missing"));
  PersistedBaseline pb = PersistedBaseline.decode(encoded);
  if (pb == null) {
   tracker.invalidateDecisionEvidence("baseline_corrupt");
   return new Result(GRADE_INFO, false, "baseline_corrupt",
    Lang.pick("Saved baseline missing or corrupt — cleared safely.", "خط الأساس المحفوظ مفقود أو تالف — تم مسحه بأمان."));
  }
  String vc = pb.validateContinuity(curBootCount, curChargingFlag, curChargeCounter, nowElapsedMs, nowWallMs, maxAgeMs);
  if (!"ok".equals(vc)) {
   tracker.invalidateDecisionEvidence(vc);
   return new Result(GRADE_INFO, false, vc, reasonText(vc));
  }
  // Continuity confirmed: record restored metadata WITHOUT fabricating any stale per-UID diff or auto action.
  synchronized (tracker) {
   tracker.pendingRestart = pb;
   tracker.decisionBaseline = null;
   tracker.decisionDiff = null;
   tracker.decisionBaselineElapsedMs = pb.baselineElapsedMs;
   tracker.decisionUpdatedElapsedMs = nowElapsedMs;
   tracker.decisionDeltaStartWallMs = pb.baselineWallMs;
   tracker.decisionDeltaEndWallMs = nowWallMs;
   tracker.lastStatusCode = "baseline_restored";
   tracker.lastRejectionCode = "awaiting_fresh_snapshot";
  }
  return new Result(GRADE_RECOMMEND, true, "baseline_restored",
   Lang.pick("Continuity verified across restart — awaiting fresh snapshot (no stale auto actions).",
             "تم التحقق من الاستمرارية بعد إعادة التشغيل — بانتظار لقطة جديدة (لا توجد إجراءات آلية قديمة)."));
 }

 /** Exports minimal continuity baseline from an active verified tracker, or null if unavailable. */
 static PersistedBaseline exportBaselineFrom(Tracker tracker, int bootCount, int chargingFlag,
                                             int chargeCounter, long nowWallMs) {
  if (tracker == null) return null;
  synchronized (tracker) {
   if (tracker.decisionBaseline == null || !hasVerifiedEpoch(tracker.decisionBaseline)) return null;
   if (tracker.decisionBaselineElapsedMs < 0L || chargingFlag != 0) return null;
   return new PersistedBaseline(bootCount, chargingFlag, chargeCounter,
    tracker.decisionBaseline.epoch, tracker.decisionBaselineElapsedMs,
    nowWallMs, (long) Math.max(0.0, tracker.decisionBaseline.timeOnBatteryMs), nowWallMs);
  }
 }
}
