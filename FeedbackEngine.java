package eg.kareem.pulse;

import java.util.*;

/**
 * Pure-Java Phase 3E closed-loop feedback, comparable pre/post window evaluation,
 * durable idempotent action-event modeling, and bilingual AI dashboard formatter.
 *
 * Hard invariants:
 * - Never classifies missing, stale, truncated, unverified, charging-boundary,
 *   incompatible-window, low-attribution, or UID-mismatched data as success or rollback.
 * - Never falls back to unrelated device-level averages when per-UID baselines exist.
 * - Never performs force-stop, app disabling, or silent overrides of manual changes.
 * - Clearly distinguishes observational correlation from causal evidence.
 * - Produces deterministic event keys so SQLite persistence is strictly idempotent.
 */
final class FeedbackEngine {
 static final String ACTION_APPLY = "apply";
 static final String ACTION_KEEP = "keep";
 static final String ACTION_ROLLBACK = "rollback";
 static final String ACTION_UNDO = "undo";
 static final String ACTION_UNKNOWN = "unknown";
 static final String ACTION_MANUAL_CONFLICT = "manual_conflict";
 static final String ACTION_IDENTITY_MISMATCH = "identity_mismatch";
 static final String ACTION_RESET_LEARNING = "reset_learning";

 static final String OUTCOME_PENDING = "pending";
 static final String OUTCOME_IMPROVED = "improved";
 static final String OUTCOME_NO_GAIN = "no_gain";
 static final String OUTCOME_REGRESSED = "regressed";
 static final String OUTCOME_UNKNOWN = "unknown";
 static final String OUTCOME_ROLLED_BACK = "rolled_back";
 static final String OUTCOME_MANUAL_OVERRIDE = "manual_override";
 static final String OUTCOME_IDENTITY_MISMATCH = "identity_mismatch";

 static final String RB_NONE = "none";
 static final String RB_DONE = "restored";
 static final String RB_SKIPPED_UNKNOWN = "skipped_unknown";
 static final String RB_MANUAL_CONFLICT = "manual_conflict";
 static final String RB_IDENTITY_MISMATCH = "identity_mismatch";
 static final String RB_FAILED = "failed";

 static final long COOLDOWN_MS = AdaptiveAi.COOLDOWN_MS; // 7 days
 static final double MAX_WINDOW_DURATION_RATIO = 4.0;
 static final double IMPROVE_ENERGY_PCT = -10.0;
 static final double IMPROVE_WAKELOCK_PCT = -15.0;
 static final double REGRESS_PCT = 15.0;

 /** Durable audit event stored idempotently in SQLite autopilot_actions (schema v9). */
 static final class ActionEvent {
  final String eventKey;
  final long ts;
  final String pkg;
  final int uid;
  final String actionType;
  final String prevState;
  final String newState;
  final String reason;
  final String confidence;
  final String expectedOutcome;
  final String observedOutcome;
  final String outcomeStatus;
  final String rollbackStatus;
  final String uncertaintyCode;
  final boolean verified;

  ActionEvent(String eventKey, long ts, String pkg, int uid, String actionType,
              String prevState, String newState, String reason, String confidence,
              String expectedOutcome, String observedOutcome,
              String outcomeStatus, String rollbackStatus,
              String uncertaintyCode, boolean verified) {
   this.eventKey = safe(eventKey);
   this.ts = ts;
   this.pkg = safe(pkg);
   this.uid = uid;
   this.actionType = safe(actionType);
   this.prevState = safe(prevState);
   this.newState = safe(newState);
   this.reason = safe(reason);
   this.confidence = safe(confidence);
   this.expectedOutcome = safe(expectedOutcome);
   this.observedOutcome = safe(observedOutcome);
   this.outcomeStatus = safe(outcomeStatus).isEmpty() ? OUTCOME_UNKNOWN : outcomeStatus;
   this.rollbackStatus = safe(rollbackStatus).isEmpty() ? RB_NONE : rollbackStatus;
   this.uncertaintyCode = safe(uncertaintyCode);
   this.verified = verified;
  }

  private static String safe(String s) { return s == null ? "" : s; }
 }

 static String buildEventKey(String pkg, int uid, long appliedAt, String actionType, String suffix) {
  String p = pkg == null ? "" : pkg;
  String a = actionType == null ? "" : actionType;
  String s = suffix == null ? "" : suffix;
  return p + "|" + uid + "|" + appliedAt + "|" + a + (s.isEmpty() ? "" : ("|" + s));
 }

 static String causalCaveat() {
  return Lang.pick(
   "Observational comparison (correlation, not causal proof — user activity may vary).",
   "مقارنة رصدية (ارتباط وليس إثباتًا سببيًا — قد يتغير نشاط المستخدم)."
  );
 }

 static final class EvalRequest {
  final AdaptiveAi.ActionRecord action;
  final int persistedUid;
  final int liveUid;
  final String expectedEpoch;
  final long preWindowMs;
  final BatteryStatsParser.Report verifiedDelta;
  final long deltaStartWallMs;
  final long deltaEndWallMs;
  final long nowWallMs;
  final long maxEvidenceAgeMs;
  final boolean chargingOrBoundary;

  EvalRequest(AdaptiveAi.ActionRecord action, int persistedUid, int liveUid,
              String expectedEpoch, long preWindowMs,
              BatteryStatsParser.Report verifiedDelta,
              long deltaStartWallMs, long deltaEndWallMs,
              long nowWallMs, long maxEvidenceAgeMs,
              boolean chargingOrBoundary) {
   this.action = action;
   this.persistedUid = persistedUid;
   this.liveUid = liveUid;
   this.expectedEpoch = expectedEpoch == null ? "" : expectedEpoch;
   this.preWindowMs = preWindowMs;
   this.verifiedDelta = verifiedDelta;
   this.deltaStartWallMs = deltaStartWallMs;
   this.deltaEndWallMs = deltaEndWallMs;
   this.nowWallMs = nowWallMs;
   this.maxEvidenceAgeMs = maxEvidenceAgeMs > 0 ? maxEvidenceAgeMs : EvidenceValidator.MAX_EVIDENCE_AGE_MS;
   this.chargingOrBoundary = chargingOrBoundary;
  }
 }

 static final class FeedbackResult {
  final String outcomeStatus;
  final String uncertaintyCode;
  final String confidence;
  final boolean shouldRollback;
  final AdaptiveAi.ActionRecord updated; // null when UNKNOWN / IDENTITY_MISMATCH (keep active!)
  final double beforeMetric;
  final double afterMetric;
  final double deltaPct;
  final String observedSummary;
  final String note;
  final ActionEvent event;

  FeedbackResult(String outcomeStatus, String uncertaintyCode, String confidence,
                 boolean shouldRollback, AdaptiveAi.ActionRecord updated,
                 double beforeMetric, double afterMetric, double deltaPct,
                 String observedSummary, String note, ActionEvent event) {
   this.outcomeStatus = outcomeStatus;
   this.uncertaintyCode = uncertaintyCode == null ? "" : uncertaintyCode;
   this.confidence = confidence == null ? "insufficient" : confidence;
   this.shouldRollback = shouldRollback;
   this.updated = updated;
   this.beforeMetric = beforeMetric;
   this.afterMetric = afterMetric;
   this.deltaPct = deltaPct;
   this.observedSummary = observedSummary == null ? "" : observedSummary;
   this.note = note == null ? "" : note;
   this.event = event;
  }

  boolean isUnknown() { return OUTCOME_UNKNOWN.equals(outcomeStatus); }
  boolean isIdentityMismatch() { return OUTCOME_IDENTITY_MISMATCH.equals(outcomeStatus); }
 }

 /**
  * Evaluates an active restriction using strictly comparable, verified, per-UID
  * pre/post windows. Never falls back to unrelated device-level averages and never
  * declares success or triggers rollback on unknown/stale/incompatible evidence.
  */
 static FeedbackResult evaluateComparable(EvalRequest req) {
  if (req == null || req.action == null || !AdaptiveAi.STATUS_ACTIVE.equals(req.action.status)) {
   return unknownResult(null, -1, 0L, "inactive_record",
    Lang.pick("Action is not active.", "الإجراء غير نشط."));
  }
  AdaptiveAi.ActionRecord rec = req.action;
  long now = req.nowWallMs;
  int controlLvl = AppControlEngine.fromLegacyActionLevel(rec.level);
  String curBucket = AppControlEngine.bucketForLevel(controlLvl);

  // 1) Ownership & installed UID identity verification (zero mutations on mismatch!)
  if (!AppControlEngine.isValidAppUid(req.persistedUid) || !AppControlEngine.isValidAppUid(req.liveUid)
      || req.persistedUid != req.liveUid) {
   String msg = Lang.pick("App identity changed or missing — skipping evaluation and rollback.",
                          "تغيّرت هوية التطبيق أو فُقدت — تم تجاوز التقييم والتراجع.");
   String key = buildEventKey(rec.pkg, req.persistedUid, rec.appliedAt, ACTION_IDENTITY_MISMATCH, "eval");
   ActionEvent ev = new ActionEvent(key, now, rec.pkg, req.persistedUid, ACTION_IDENTITY_MISMATCH,
    curBucket, curBucket, rec.reason, "insufficient",
    expectedText(rec), msg, OUTCOME_IDENTITY_MISMATCH, RB_IDENTITY_MISMATCH, "identity_mismatch", false);
   return new FeedbackResult(OUTCOME_IDENTITY_MISMATCH, "identity_mismatch", "insufficient",
    false, null, -1, -1, 0, msg, msg, ev);
  }

  // 2) Charging or charging boundary invalidates comparability
  if (req.chargingOrBoundary) {
   return unknownResult(rec, req.persistedUid, now, "charging_boundary",
    EvidenceValidator.reasonText("charging_started"));
  }

  // 3) Require verified, non-truncated, non-stale, same-epoch post-action delta
  BatteryStatsParser.Report d = req.verifiedDelta;
  if (d == null || !d.hasData()) {
   return unknownResult(rec, req.persistedUid, now, "no_diff",
    Lang.pick("No verified post-action delta yet.", "لا يوجد فرق موثّق بعد الإجراء بعد."));
  }
  if (d.truncated) {
   return unknownResult(rec, req.persistedUid, now, "truncated", EvidenceValidator.reasonText("truncated"));
  }
  if (!d.deltaVerified || !EvidenceValidator.hasVerifiedEpoch(d)) {
   return unknownResult(rec, req.persistedUid, now, "unverified_epoch", EvidenceValidator.reasonText("unverified_epoch"));
  }
  if (!req.expectedEpoch.isEmpty() && !req.expectedEpoch.equals(d.epoch)) {
   return unknownResult(rec, req.persistedUid, now, "epoch_changed", EvidenceValidator.reasonText("epoch_changed"));
  }
  if (req.deltaEndWallMs > 0L && now > 0L && IntervalEngine.isSnapshotStale(req.deltaEndWallMs, now, req.maxEvidenceAgeMs)) {
   return unknownResult(rec, req.persistedUid, now, "stale_snapshot", EvidenceValidator.reasonText("stale_snapshot"));
  }
  if (req.deltaStartWallMs > 0L && rec.appliedAt > 0L && req.deltaStartWallMs < rec.appliedAt) {
   return unknownResult(rec, req.persistedUid, now, "predates_action", EvidenceValidator.reasonText("predates_action"));
  }
  double postMs = d.timeOnBatteryMs;
  if (postMs <= EvidenceValidator.MIN_ACTION_WINDOW_MS) {
   return unknownResult(rec, req.persistedUid, now, "window_too_short", EvidenceValidator.reasonText("window_too_short"));
  }
  if (postMs > EvidenceValidator.MAX_DIFF_GAP_MS) {
   return unknownResult(rec, req.persistedUid, now, "window_too_long", EvidenceValidator.reasonText("window_too_long"));
  }
  // Ensure pre and post windows are comparable in duration when preWindowMs is known.
  if (req.preWindowMs > 0L) {
   double ratio = Math.max((double) req.preWindowMs, postMs) / Math.max(1.0, Math.min((double) req.preWindowMs, postMs));
   if (ratio > MAX_WINDOW_DURATION_RATIO) {
    return unknownResult(rec, req.persistedUid, now, "incompatible_window",
     Lang.pick("Pre/post window durations differ too much to compare fairly.", "مدة فترتي قبل/بعد غير متقاربة بما يكفي للمقارنة العادلة."));
   }
  }

  // 4) Strict per-UID baseline required (never fall back to unmatched device-level rates!)
  boolean hasEnergyBase = rec.beforeMahHr > 0.5;
  boolean hasWlBase = rec.beforeWlMinHr > 0.5;
  if (!hasEnergyBase && !hasWlBase) {
   return unknownResult(rec, req.persistedUid, now, "no_baseline",
    Lang.pick("No comparable per-UID baseline recorded — outcome stays unknown.", "لا يوجد خط أساس مقارن لكل UID — تبقى النتيجة غير معروفة."));
  }

  // 5) Locate exact target app and verify normalized UID + attribution >= 0.60
  BatteryStatsParser.AppDrain match = null;
  for (BatteryStatsParser.AppDrain ad : d.topApps) {
   if (rec.pkg.equals(ad.label)) { match = ad; break; }
  }
  if (match == null) {
   return unknownResult(rec, req.persistedUid, now, "missing_app",
    Lang.pick("Target app missing from verified delta.", "التطبيق غير موجود في الفرق الموثّق."));
  }
  if (!AppControlEngine.appDrainMatchesPackageAndUid(match, rec.pkg, req.liveUid)) {
   return unknownResult(rec, req.persistedUid, now, "evidence_uid_mismatch",
    Lang.pick("Delta UID/package does not match owned app.", "UID/اسم التطبيق في الفرق لا يطابق التطبيق المملوك."));
  }
  EvidenceValidator.Result ar = EvidenceValidator.validateAppForAuto(match);
  if (!ar.eligible) {
   return unknownResult(rec, req.persistedUid, now, ar.reasonCode, ar.reasonText);
  }

  // 6) Strictly compare matching metric with per-UID validity propagation
  double hrs = postMs / 3_600_000.0;
  double before;
  double after;
  double pct;
  boolean improved;
  String obs;
  if (hasEnergyBase) {
   EvidenceValidator.Result er = EvidenceValidator.validateMetricForEvaluation("energy", match.energyState, match.mah);
   if (!er.eligible) return unknownResult(rec, req.persistedUid, now, er.reasonCode, er.reasonText);
   before = rec.beforeMahHr;
   after = match.mah / hrs;
   pct = ((after - before) / before) * 100.0;
   improved = pct <= IMPROVE_ENERGY_PCT;
   obs = String.format(Locale.US, Lang.pick("Energy %.1f → %.1f mAh/h (%+.0f%%)", "الطاقة %.1f ← %.1f mAh/س (%+.0f%%)"), before, after, pct);
  } else {
   EvidenceValidator.Result wr = EvidenceValidator.validateMetricForEvaluation("wakelock", match.wakelockState, match.wakelockMs);
   if (!wr.eligible) return unknownResult(rec, req.persistedUid, now, wr.reasonCode, wr.reasonText);
   before = rec.beforeWlMinHr;
   after = (match.wakelockMs / 60_000.0) / hrs;
   pct = ((after - before) / before) * 100.0;
   improved = pct <= IMPROVE_WAKELOCK_PCT;
   obs = String.format(Locale.US, Lang.pick("Wakelock %.1f → %.1f min/h (%+.0f%%)", "Wakelock %.1f ← %.1f د/س (%+.0f%%)"), before, after, pct);
  }

  String conf = (match.attributionScore >= 0.80 && postMs >= 60 * 60_000L) ? "high" : "medium";
  if (improved) {
   AdaptiveAi.ActionRecord kept = new AdaptiveAi.ActionRecord(
    rec.pkg, rec.level, rec.prevBucket, rec.beforeRate,
    rec.appliedAt, after, AdaptiveAi.STATUS_KEPT, 0L, rec.reason,
    rec.beforeMahHr, rec.beforeWlMinHr
   );
   String note = obs + Lang.pick(" — kept (correlational).", " — تم التثبيت (مقارنة رصدية).");
   String key = buildEventKey(rec.pkg, req.persistedUid, rec.appliedAt, ACTION_KEEP, d.epoch);
   ActionEvent ev = new ActionEvent(key, now, rec.pkg, req.persistedUid, ACTION_KEEP,
    curBucket, curBucket, rec.reason, conf, expectedText(rec), obs,
    OUTCOME_IMPROVED, RB_NONE, "", true);
   return new FeedbackResult(OUTCOME_IMPROVED, "", conf, false, kept, before, after, pct, obs, note, ev);
  }

  String outcome = pct >= REGRESS_PCT ? OUTCOME_REGRESSED : OUTCOME_NO_GAIN;
  AdaptiveAi.ActionRecord rb = new AdaptiveAi.ActionRecord(
   rec.pkg, rec.level, rec.prevBucket, rec.beforeRate,
   rec.appliedAt, after, AdaptiveAi.STATUS_ROLLED_BACK, now + COOLDOWN_MS, rec.reason,
   rec.beforeMahHr, rec.beforeWlMinHr
  );
  String note = obs + Lang.pick(" — rolling back (7d cooldown).", " — جارٍ التراجع (تهدئة 7 أيام).");
  String key = buildEventKey(rec.pkg, req.persistedUid, rec.appliedAt, ACTION_ROLLBACK, d.epoch);
  ActionEvent ev = new ActionEvent(key, now, rec.pkg, req.persistedUid, ACTION_ROLLBACK,
   curBucket, rec.prevBucket, rec.reason, conf, expectedText(rec), obs,
   outcome, RB_NONE, "", true);
  return new FeedbackResult(outcome, "", conf, true, rb, before, after, pct, obs, note, ev);
 }

 private static FeedbackResult unknownResult(AdaptiveAi.ActionRecord rec, int uid, long now,
                                             String code, String msg) {
  ActionEvent ev = null;
  if (rec != null) {
   long hourBucket = now > 0L ? (now / 3_600_000L) : 0L;
   String key = buildEventKey(rec.pkg, uid, rec.appliedAt, ACTION_UNKNOWN, code + ":" + hourBucket);
   String curBucket = AppControlEngine.bucketForLevel(AppControlEngine.fromLegacyActionLevel(rec.level));
   ev = new ActionEvent(key, now, rec.pkg, uid, ACTION_UNKNOWN, curBucket, curBucket,
    rec.reason, "insufficient", expectedText(rec), msg,
    OUTCOME_UNKNOWN, RB_SKIPPED_UNKNOWN, code, false);
  }
  return new FeedbackResult(OUTCOME_UNKNOWN, code, "insufficient", false, null, -1, -1, 0, msg, msg, ev);
 }

 private static String expectedText(AdaptiveAi.ActionRecord rec) {
  if (rec == null) return "";
  if (rec.beforeMahHr > 0.5) {
   return String.format(Locale.US, Lang.pick("≥10%% drop vs %.1f mAh/h", "انخفاض ≥10%% عن %.1f mAh/س"), rec.beforeMahHr);
  }
  if (rec.beforeWlMinHr > 0.5) {
   return String.format(Locale.US, Lang.pick("≥15%% drop vs %.1f min/h WL", "انخفاض ≥15%% عن %.1f د/س WL"), rec.beforeWlMinHr);
  }
  return Lang.pick("Comparable per-UID reduction", "انخفاض مقارن لكل UID");
 }

 /** Compact bilingual AI Performance & Closed-Loop Dashboard text builder. */
 static String buildDashboardSummary(int sampleCount,
                                       LocalMl.ModelState mlSt,
                                       ConfidenceEngine.Matrix conf,
                                       DrainAnomalyEngine.Result anomaly,
                                       Map<String, AdaptiveAi.ActionRecord> actions,
                                       List<ActionEvent> history,
                                       int protectedCount,
                                       int ownedCount,
                                       boolean emergencyStop,
                                       boolean shizukuReady) {
  StringBuilder sb = new StringBuilder();
  // Learning & accuracy progress
  sb.append(Lang.pick("Learning: ", "التعلّم: "))
    .append(sampleCount).append(Lang.pick(" samples", " عينة"));
  if (mlSt != null && (mlSt.offlineTests > 0 || mlSt.liveCount > 0)) {
   sb.append(" • ").append(LocalMl.winnerLabel(mlSt.winner));
   if (mlSt.offlineTests > 0) {
    sb.append(String.format(Locale.US, Lang.pick(" (off MAE %.2f", " (بدون اتصال MAE %.2f"), mlSt.offlineMae));
    if (mlSt.liveCount > 0) sb.append(String.format(Locale.US, Lang.pick(", live %.2f", "، حي %.2f"), mlSt.liveMae));
    sb.append(")");
   }
  } else {
   sb.append(Lang.pick(" (warming up)", " (قيد التجهيز)"));
  }
  if (conf != null && conf.ml != null) {
   sb.append("\n• ").append(Lang.pick("ML confidence: ", "ثقة الذكاء: "))
     .append(conf.ml.level).append(" (").append(conf.ml.scorePct).append("%)");
   if (conf.overallDrain != null) {
    sb.append(Lang.pick(" | Data: ", " | البيانات: ")).append(conf.overallDrain.level);
   }
  }
  if (anomaly != null) {
   sb.append("\n• ").append(Lang.pick("Anomaly: ", "الشذوذ: "))
     .append(DrainAnomalyEngine.statusLabel(anomaly.status));
  }

  // Action counts
  int active = 0, kept = 0, rb = 0, blocked = 0;
  if (actions != null) {
   for (AdaptiveAi.ActionRecord r : actions.values()) {
    if (r == null) continue;
    if (AdaptiveAi.STATUS_ACTIVE.equals(r.status)) active++;
    else if (AdaptiveAi.STATUS_KEPT.equals(r.status)) kept++;
    else if (AdaptiveAi.STATUS_ROLLED_BACK.equals(r.status)) rb++;
    else if (AdaptiveAi.STATUS_USER_BLOCKED.equals(r.status)) blocked++;
   }
  }
  sb.append(String.format(Locale.US,
   Lang.pick("\n• Actions: %d active • %d kept • %d rolled back • %d excluded",
             "\n• الإجراءات: %d نشط • %d مثبّت • %d متراجع • %d مستثنى"),
   active, kept, rb, blocked));
  sb.append(String.format(Locale.US,
   Lang.pick("\n• Protected: %d | Owned: %d | Shizuku: %s | 120Hz: preserved",
             "\n• المحمية: %d | المملوكة: %d | Shizuku: %s | 120Hz: محفوظ"),
   protectedCount, ownedCount,
   shizukuReady ? Lang.pick("ON", "متصل") : Lang.pick("Rootless", "بدون روت")));
  if (emergencyStop) {
   sb.append(Lang.pick("\n• ⚠ Emergency Stop active — mutations blocked.",
                       "\n• ⚠ الإيقاف الطارئ نشط — التعديلات متوقفة."));
  }

  // Recent durable history from autopilot_actions
  if (history != null && !history.isEmpty()) {
   sb.append(Lang.pick("\n\nRecent closed-loop log:", "\n\nسجل الحلقة المغلقة الأخير:"));
   int lim = Math.min(8, history.size());
   for (int i = 0; i < lim; i++) {
    ActionEvent ev = history.get(i);
    if (ev == null) continue;
    sb.append("\n• ").append(ev.pkg.isEmpty() ? ev.actionType : ev.pkg)
      .append(" [").append(ev.actionType).append("/").append(ev.outcomeStatus).append("]");
    if (!ev.prevState.isEmpty() || !ev.newState.isEmpty()) {
     sb.append(" ").append(ev.prevState).append("→").append(ev.newState);
    }
    if (!ev.observedOutcome.isEmpty()) {
     sb.append(" — ").append(ev.observedOutcome);
    }
    if (!ev.uncertaintyCode.isEmpty()) {
     sb.append(" (").append(ev.uncertaintyCode).append(")");
    }
   }
  } else {
   sb.append(Lang.pick("\n\nNo closed-loop action events recorded yet.", "\n\nلا توجد أحداث حلقة مغلقة مسجلة بعد."));
  }
  sb.append("\n\n• ").append(causalCaveat());
  return sb.toString();
 }
}
