package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java Phase 3B forecasting & live error-tracking engine.
 * - Produces horizon forecasts: remaining time, +1h/+3h/+6h %, target hour %,
 *   bedtime %, remaining SOT, idle drain rate, learned next charging opportunity,
 *   and empirical prediction intervals when supported.
 * - Stores forecasts BEFORE outcomes are observed and evaluates them ONLY against
 *   subsequent valid, non-charging, gap-free, compatible intervals.
 * - Persists bounded, versioned forecast error history with strict corruption recovery.
 */
final class ForecastEngine {
 static final int STATE_VERSION = 1;
 static final int MAX_HISTORY = 60;
 static final int MIN_CHARGE_SESSIONS_FOR_NEXT = 3;
 static final int MIN_LIVE_ERRORS = 3;
 static final int MIN_CALIBRATED_COVERAGE = 5;
 static final double Z_80 = 1.2816;

 static final class NextChargeEstimate {
  final int hour;            // 0..23 median start hour, or -1 if insufficient
  final int min;             // 0..59
  final int sessionCount;
  final double spreadHours;  // circular MAD-like spread in hours (-1 if unknown)
  final boolean sufficient;
  final String label;

  NextChargeEstimate(int hour, int min, int sessionCount, double spreadHours, boolean sufficient, String label) {
   this.hour = hour;
   this.min = min;
   this.sessionCount = sessionCount;
   this.spreadHours = spreadHours;
   this.sufficient = sufficient;
   this.label = label;
  }
 }

 static final class HorizonForecast {
  final double expectedRate;
  final double sigmaRate;          // -1 when uncalibrated
  final boolean calibrated;
  final String modelWinner;
  final boolean usingFallback;

  final double remHoursToReserve;  // -1 if insufficient
  final double remHoursToZero;     // -1 if insufficient
  final double pctIn1h;            // -1 if insufficient
  final double pctIn3h;
  final double pctIn6h;
  final double pctIn1hLow, pctIn1hHigh;
  final double pctIn3hLow, pctIn3hHigh;
  final double pctIn6hLow, pctIn6hHigh;

  final int targetHour;
  final double pctAtTarget;        // -1 if insufficient
  final int bedtimeHour;
  final double pctAtBedtime;       // -1 if insufficient

  final double remainingSotHours;  // -1 if insufficient
  final double idleRatePctHr;      // -1 if insufficient
  final NextChargeEstimate nextCharge;
  final BatteryBudget.Forecast budget;

  HorizonForecast(double expectedRate, double sigmaRate, boolean calibrated, String modelWinner, boolean usingFallback,
                  double remHoursToReserve, double remHoursToZero,
                  double pctIn1h, double pctIn3h, double pctIn6h,
                  double pctIn1hLow, double pctIn1hHigh,
                  double pctIn3hLow, double pctIn3hHigh,
                  double pctIn6hLow, double pctIn6hHigh,
                  int targetHour, double pctAtTarget,
                  int bedtimeHour, double pctAtBedtime,
                  double remainingSotHours, double idleRatePctHr,
                  NextChargeEstimate nextCharge, BatteryBudget.Forecast budget) {
   this.expectedRate = expectedRate;
   this.sigmaRate = sigmaRate;
   this.calibrated = calibrated;
   this.modelWinner = modelWinner == null ? "baseline" : modelWinner;
   this.usingFallback = usingFallback;
   this.remHoursToReserve = remHoursToReserve;
   this.remHoursToZero = remHoursToZero;
   this.pctIn1h = pctIn1h;
   this.pctIn3h = pctIn3h;
   this.pctIn6h = pctIn6h;
   this.pctIn1hLow = pctIn1hLow;
   this.pctIn1hHigh = pctIn1hHigh;
   this.pctIn3hLow = pctIn3hLow;
   this.pctIn3hHigh = pctIn3hHigh;
   this.pctIn6hLow = pctIn6hLow;
   this.pctIn6hHigh = pctIn6hHigh;
   this.targetHour = targetHour;
   this.pctAtTarget = pctAtTarget;
   this.bedtimeHour = bedtimeHour;
   this.pctAtBedtime = pctAtBedtime;
   this.remainingSotHours = remainingSotHours;
   this.idleRatePctHr = idleRatePctHr;
   this.nextCharge = nextCharge;
   this.budget = budget;
  }

  boolean hasForecast() { return Double.isFinite(expectedRate) && expectedRate > 0.1; }
 }

 static NextChargeEstimate estimateNextCharge(List<ChargeTracker.Session> sessions) {
  if (sessions == null || sessions.isEmpty()) {
   return new NextChargeEstimate(-1, -1, 0, -1, false, Lang.pick("Insufficient data", "بيانات غير كافية"));
  }
  ArrayList<Double> hrs = new ArrayList<>();
  Calendar cal = Calendar.getInstance();
  for (ChargeTracker.Session s : sessions) {
   if (s == null || s.startTs <= 0 || s.endTs <= s.startTs) continue;
   if (s.deltaLevel() < 10) continue; // ignore brief accidental plug-ins
   cal.setTimeInMillis(s.startTs);
   hrs.add(cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60.0);
  }
  if (hrs.size() < MIN_CHARGE_SESSIONS_FOR_NEXT) {
   return new NextChargeEstimate(-1, -1, hrs.size(), -1, false,
    Lang.pick("Need " + (MIN_CHARGE_SESSIONS_FOR_NEXT - hrs.size()) + " more charge sessions",
              "نحتاج " + (MIN_CHARGE_SESSIONS_FOR_NEXT - hrs.size()) + " جلسات شحن إضافية"));
  }
  // Circular mean for robust wrap-around across midnight.
  double sinS = 0.0, cosS = 0.0;
  for (double h : hrs) {
   double ang = 2.0 * Math.PI * h / 24.0;
   sinS += Math.sin(ang);
   cosS += Math.cos(ang);
  }
  double meanAng = Math.atan2(sinS, cosS);
  if (meanAng < 0) meanAng += 2.0 * Math.PI;
  double meanHr = (meanAng / (2.0 * Math.PI)) * 24.0;

  double r = Math.hypot(sinS, cosS) / hrs.size();
  // If sessions are spread randomly across the whole day (r < 0.35), admit honestly.
  if (r < 0.35) {
   return new NextChargeEstimate(-1, -1, hrs.size(), 6.0, false,
    Lang.pick("No consistent charging time yet", "لا يوجد وقت شحن ثابت بعد"));
  }
  double madSum = 0.0;
  for (double h : hrs) {
   double d = Math.abs(h - meanHr);
   madSum += Math.min(d, 24.0 - d);
  }
  double spread = madSum / hrs.size();
  int hh = ((int) Math.floor(meanHr)) % 24;
  int mm = (int) Math.round((meanHr - Math.floor(meanHr)) * 60.0);
  if (mm == 60) { mm = 0; hh = (hh + 1) % 24; }
  String lbl = String.format(Locale.US, "%02d:%02d (±%.1fh)", hh, mm, spread);
  return new NextChargeEstimate(hh, mm, hrs.size(), spread, true, lbl);
 }

 static HorizonForecast buildHorizon(int currentLevel, int currentHour, int currentMin,
                                     int targetHour, int targetPct, int bedtimeHour, int minReservePct,
                                     double expectedRate, double screenOnRate, double screenOffRate,
                                     LocalMl.ModelState mlState, List<ChargeTracker.Session> sessions) {
  NextChargeEstimate nextChg = estimateNextCharge(sessions);
  double sigma = (mlState != null && mlState.tests >= BatteryBudget.MIN_CALIBRATION_TESTS && mlState.residualSigma >= 0)
   ? mlState.residualSigma : -1.0;
  int calTests = mlState != null ? mlState.tests : 0;
  boolean calibrated = sigma >= 0 && calTests >= BatteryBudget.MIN_CALIBRATION_TESTS;
  String winner = mlState != null ? mlState.winner : "baseline";
  boolean fallback = mlState == null || mlState.usingFallback;

  BatteryBudget.Forecast budget = BatteryBudget.calculate(
   currentLevel, currentHour, currentMin, targetHour, targetPct, minReservePct,
   expectedRate, screenOnRate, sigma, calTests
  );
  if (currentLevel < 0 || !Double.isFinite(expectedRate) || expectedRate <= 0.1) {
   return new HorizonForecast(-1, -1, false, winner, true,
    -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
    targetHour, -1, bedtimeHour, -1, -1, screenOffRate > 0 ? screenOffRate : -1,
    nextChg, budget);
  }

  double remReserve = Math.min(Model.MAX_FORECAST_HOURS, Math.max(0.0, currentLevel - minReservePct) / expectedRate);
  double remZero = Math.min(Model.MAX_FORECAST_HOURS, currentLevel / expectedRate);
  double sot = (Double.isFinite(screenOnRate) && screenOnRate > 0.5)
   ? Math.min(24.0, Math.max(0.0, currentLevel - minReservePct) / screenOnRate) : -1.0;

  double[] p1 = project(currentLevel, expectedRate, 1.0, sigma, calibrated);
  double[] p3 = project(currentLevel, expectedRate, 3.0, sigma, calibrated);
  double[] p6 = project(currentLevel, expectedRate, 6.0, sigma, calibrated);

  double curH = currentHour + currentMin / 60.0;
  double hrsBed = bedtimeHour - curH;
  if (hrsBed <= 0) hrsBed += 24.0;
  double pctBed = Math.max(0.0, currentLevel - expectedRate * hrsBed);

  return new HorizonForecast(expectedRate, sigma, calibrated, winner, fallback,
   remReserve, remZero,
   p1[0], p3[0], p6[0], p1[1], p1[2], p3[1], p3[2], p6[1], p6[2],
   targetHour, budget.projectedPctAtTarget, bedtimeHour, pctBed,
   sot, (Double.isFinite(screenOffRate) && screenOffRate >= 0) ? screenOffRate : -1.0,
   nextChg, budget);
 }

 private static double[] project(int level, double rate, double hrs, double sigmaRate, boolean calibrated) {
  double mid = Math.max(0.0, Math.min(100.0, level - rate * hrs));
  if (!calibrated) return new double[]{mid, -1.0, -1.0};
  double band = Z_80 * Math.max(1.5, sigmaRate * Math.sqrt(Math.max(1.0, hrs)));
  return new double[]{mid, Math.max(0.0, mid - band), Math.min(100.0, mid + band)};
 }

 /** Forecast stored strictly BEFORE the interval starts. */
 static final class PendingForecast {
  final long createdAtTs;
  final int startLevel;
  final double predictedRate;
  final double sigmaRate; // -1 if uncalibrated
  final String modelName;

  PendingForecast(long createdAtTs, int startLevel, double predictedRate, double sigmaRate, String modelName) {
   this.createdAtTs = createdAtTs;
   this.startLevel = startLevel;
   this.predictedRate = predictedRate;
   this.sigmaRate = sigmaRate;
   this.modelName = modelName == null ? "baseline" : modelName;
  }
 }

 static final class ErrorEntry {
  final long issuedTs; // 0 when legacy v1 entry lacks issued timestamp
  final long ts;       // outcome completion timestamp
  final double predicted;
  final double actual;
  final double sigma; // -1 if uncalibrated when issued
  final boolean inBand80;
  final String regime;
  final String network;

  ErrorEntry(long ts, double predicted, double actual, double sigma, boolean inBand80) {
   this(0L, ts, predicted, actual, sigma, inBand80, "unknown", "unknown");
  }

  ErrorEntry(long issuedTs, long ts, double predicted, double actual, double sigma,
             boolean inBand80, String regime, String network) {
   this.issuedTs = issuedTs;
   this.ts = ts;
   this.predicted = predicted;
   this.actual = actual;
   this.sigma = sigma;
   this.inBand80 = inBand80;
   this.regime = (regime == null || regime.isEmpty()) ? "unknown" : regime;
   this.network = (network == null || network.isEmpty()) ? "unknown" : network;
  }
 }

 /** Completed out-of-sample forecast error used for strictly-prior matched calibration (3.4C). */
 static final class ContextErrorRecord {
  final long issuedTs;
  final long outcomeTs;
  final String regime;
  final String network;
  final double predictedRate;
  final double actualRate;

  ContextErrorRecord(long issuedTs, long outcomeTs, String regime, String network,
                     double predictedRate, double actualRate) {
   this.issuedTs = issuedTs;
   this.outcomeTs = outcomeTs;
   this.regime = (regime == null || regime.isEmpty()) ? "unknown" : regime;
   this.network = (network == null || network.isEmpty()) ? "unknown" : network;
   this.predictedRate = predictedRate;
   this.actualRate = actualRate;
  }
 }

 /** Empirical uncertainty calibrated strictly from prior matched out-of-sample errors. */
 static final class CalibratedUncertainty {
  final String status;          // "calibrated" or "insufficient"
  final String stratumUsed;     // "regime/network", "regime", or "none"
  final int priorMatchedCount;
  final double mae;             // -1 when insufficient
  final double bias;            // mean(pred - actual), 0 when insufficient
  final double p80AbsError;     // empirical 80th percentile |err|, -1 when insufficient
  final double lowRate;         // -1 when insufficient
  final double highRate;        // -1 when insufficient
  final boolean sufficient;
  final boolean fallbackUsed;   // true when sparse matched data uses conservative uncalibrated band
  final String fallbackSource;  // "sparse_exact", "sparse_regime", "sparse_global", or "none"
  final double fallbackBandPctHr; // conservative half-width pp/h (-1 when unavailable)
  final String note;

  CalibratedUncertainty(String status, String stratumUsed, int priorMatchedCount,
                        double mae, double bias, double p80AbsError,
                        double lowRate, double highRate, boolean sufficient, String note) {
   this(status, stratumUsed, priorMatchedCount, mae, bias, p80AbsError, lowRate, highRate,
    sufficient, false, "none", -1.0, note);
  }

  CalibratedUncertainty(String status, String stratumUsed, int priorMatchedCount,
                        double mae, double bias, double p80AbsError,
                        double lowRate, double highRate, boolean sufficient,
                        boolean fallbackUsed, String fallbackSource, double fallbackBandPctHr, String note) {
   this.status = status;
   this.stratumUsed = stratumUsed;
   this.priorMatchedCount = priorMatchedCount;
   this.mae = mae;
   this.bias = bias;
   this.p80AbsError = p80AbsError;
   this.lowRate = lowRate;
   this.highRate = highRate;
   this.sufficient = sufficient;
   this.fallbackUsed = fallbackUsed;
   this.fallbackSource = fallbackSource == null ? "none" : fallbackSource;
   this.fallbackBandPctHr = fallbackBandPctHr;
   this.note = note == null ? "" : note;
  }
 }

 /** Aggregated closed-loop action outcomes (no package names, privacy-safe). */
 static final class OutcomeCounts {
  final int total;
  final int applied;
  final int kept;
  final int rolledBack;
  final int unknown;
  final int identityMismatch;
  final int undo;

  OutcomeCounts(int total, int applied, int kept, int rolledBack,
                int unknown, int identityMismatch, int undo) {
   this.total = total;
   this.applied = applied;
   this.kept = kept;
   this.rolledBack = rolledBack;
   this.unknown = unknown;
   this.identityMismatch = identityMismatch;
   this.undo = undo;
  }
 }

 static OutcomeCounts summarizeOutcomes(List<FeedbackEngine.ActionEvent> events) {
  int total = 0, applied = 0, kept = 0, rb = 0, unk = 0, mm = 0, undo = 0;
  if (events != null) {
   for (FeedbackEngine.ActionEvent ev : events) {
    if (ev == null) continue;
    total++;
    if (FeedbackEngine.ACTION_APPLY.equals(ev.actionType)) applied++;
    if (FeedbackEngine.ACTION_UNDO.equals(ev.actionType)) undo++;
    if (FeedbackEngine.OUTCOME_IMPROVED.equals(ev.outcomeStatus) || FeedbackEngine.ACTION_KEEP.equals(ev.actionType)) kept++;
    else if (FeedbackEngine.OUTCOME_ROLLED_BACK.equals(ev.outcomeStatus)
             || FeedbackEngine.OUTCOME_NO_GAIN.equals(ev.outcomeStatus)
             || FeedbackEngine.OUTCOME_REGRESSED.equals(ev.outcomeStatus)) rb++;
    else if (FeedbackEngine.OUTCOME_IDENTITY_MISMATCH.equals(ev.outcomeStatus)) mm++;
    else if (FeedbackEngine.OUTCOME_UNKNOWN.equals(ev.outcomeStatus)) unk++;
   }
  }
  return new OutcomeCounts(total, applied, kept, rb, unk, mm, undo);
 }

 /**
  * Calibrates empirical forecast uncertainty using ONLY completed out-of-sample records
  * with {@code outcomeTs < targetIssuedTs} (strict zero future leakage).
  * Matches exact (regime, network) first, then same regime (never mixing screen-on with screen-off).
  * When matched count is sparse (< MIN_CALIBRATED_COVERAGE), stays {@code status="insufficient"}
  * (no false confidence) and attaches a transparent conservative fallback band if prior errors exist.
  */
 static CalibratedUncertainty calibrateFromStrictlyPrior(long targetIssuedTs,
                                                       String targetRegime,
                                                       String targetNetwork,
                                                       double expectedRate,
                                                       List<ContextErrorRecord> records) {
  String reg = (targetRegime == null || targetRegime.isEmpty()) ? "unknown" : targetRegime;
  String net = (targetNetwork == null || targetNetwork.isEmpty()) ? "unknown" : targetNetwork;
  if (targetIssuedTs <= 0L || "unknown".equals(reg) || records == null || records.isEmpty()) {
   return new CalibratedUncertainty("insufficient", "none", 0, -1, 0, -1, -1, -1, false,
    false, "none", -1.0,
    Lang.pick("Cold start / insufficient strictly prior matched outcomes.", "بداية باردة / نتائج سابقة مطابقة غير كافية."));
  }
  ArrayList<ContextErrorRecord> exact = new ArrayList<>();
  ArrayList<ContextErrorRecord> sameRegime = new ArrayList<>();
  ArrayList<ContextErrorRecord> allPrior = new ArrayList<>();
  for (ContextErrorRecord r : records) {
   if (r == null) continue;
   // STRICT ZERO LEAKAGE: outcome must have completed strictly BEFORE target forecast was issued.
   if (r.outcomeTs <= 0L || r.outcomeTs >= targetIssuedTs) continue;
   if (r.issuedTs > 0L && r.outcomeTs <= r.issuedTs) continue;
   if (!Double.isFinite(r.predictedRate) || !Double.isFinite(r.actualRate)
       || r.predictedRate < 0.0 || r.actualRate < 0.0
       || r.predictedRate > Model.MAX_RATE || r.actualRate > Model.MAX_RATE) continue;
   allPrior.add(r);
   if (!reg.equals(r.regime)) continue;
   sameRegime.add(r);
   if (!"unknown".equals(net) && net.equals(r.network)) exact.add(r);
  }

  List<ContextErrorRecord> chosen;
  String stratumUsed;
  if (exact.size() >= MIN_CALIBRATED_COVERAGE) {
   chosen = exact;
   stratumUsed = reg + "/" + net;
  } else if (sameRegime.size() >= MIN_CALIBRATED_COVERAGE) {
   chosen = sameRegime;
   stratumUsed = reg;
  } else {
   int have = Math.max(exact.size(), sameRegime.size());
   // Transparent conservative fallback (NEVER marks calibrated/sufficient!) using strictly prior errors only.
   List<ContextErrorRecord> fbPool;
   String fbSource;
   if (!exact.isEmpty()) { fbPool = exact; fbSource = "sparse_exact"; }
   else if (!sameRegime.isEmpty()) { fbPool = sameRegime; fbSource = "sparse_regime"; }
   else if (!allPrior.isEmpty()) { fbPool = allPrior; fbSource = "sparse_global"; }
   else { fbPool = null; fbSource = "none"; }
   boolean fbUsed = fbPool != null && !fbPool.isEmpty();
   double fbBand = -1.0;
   if (fbUsed) {
    double maxAe = 0.0;
    for (ContextErrorRecord r : fbPool) {
     double ae = Math.abs(r.predictedRate - r.actualRate);
     if (ae > maxAe) maxAe = ae;
    }
    // Conservative widening: 1.5x max strictly prior |error|, floored at 1.0 pp/h.
    fbBand = Math.min(Model.MAX_RATE, Math.max(1.0, maxAe * 1.5));
   }
   boolean hasRate = fbUsed && Double.isFinite(expectedRate) && expectedRate >= 0.0;
   double lo = hasRate ? Math.max(0.0, expectedRate - fbBand) : -1.0;
   double hi = hasRate ? Math.min(Model.MAX_RATE, expectedRate + fbBand) : -1.0;
   String msg = fbUsed
    ? String.format(Locale.US,
       Lang.pick("Insufficient matched %s errors (%d/%d) — uncalibrated conservative fallback (±%.2f pp/h from %s n=%d).",
                 "أخطاء %s المطابقة غير كافية (%d/%d) — احتياطي متحفظ غير معاير (±%.2f pp/h من %s n=%d)."),
       reg, have, MIN_CALIBRATED_COVERAGE, fbBand, fbSource, fbPool.size())
    : String.format(Locale.US,
       Lang.pick("Insufficient strictly prior %s errors (%d/%d) — uncalibrated.", "أخطاء %s السابقة غير كافية (%d/%d) — غير معايرة."),
       reg, have, MIN_CALIBRATED_COVERAGE);
   return new CalibratedUncertainty("insufficient", "none", have, -1, 0, -1, lo, hi, false,
    fbUsed, fbSource, fbBand, msg);
  }

  // Keep most recent MAX_HISTORY strictly prior outcomes ordered by outcomeTs.
  chosen.sort(Comparator.comparingLong(a -> a.outcomeTs));
  if (chosen.size() > MAX_HISTORY) {
   chosen = new ArrayList<>(chosen.subList(chosen.size() - MAX_HISTORY, chosen.size()));
  }
  int n = chosen.size();
  double[] absErrs = new double[n];
  double absSum = 0.0, biasSum = 0.0;
  for (int i = 0; i < n; i++) {
   ContextErrorRecord r = chosen.get(i);
   double err = r.predictedRate - r.actualRate;
   double ae = Math.abs(err);
   absErrs[i] = ae;
   absSum += ae;
   biasSum += err;
  }
  Arrays.sort(absErrs);
  int p80Idx = Math.min(n - 1, Math.max(0, (int) Math.ceil(0.80 * n) - 1));
  double mae = absSum / n;
  double bias = biasSum / n;
  double p80 = absErrs[p80Idx];
  boolean hasRate = Double.isFinite(expectedRate) && expectedRate >= 0.0;
  double lo = hasRate ? Math.max(0.0, expectedRate - p80) : -1.0;
  double hi = hasRate ? Math.min(Model.MAX_RATE, expectedRate + p80) : -1.0;
  String note = String.format(Locale.US,
   Lang.pick("Empirical p80 estimate from %d strictly prior %s outcomes (not a guaranteed bound).",
             "تقدير تجريبي p80 من %d نتيجة سابقة مطابقة [%s] (ليس حدًا مضمونًا)."),
   n, stratumUsed);
  return new CalibratedUncertainty("calibrated", stratumUsed, n, mae, bias, p80, lo, hi, true,
   false, "none", -1.0, note);
 }

 static final class LiveStats {
  final int count;
  final double mae;          // -1 if < MIN_LIVE_ERRORS
  final double rmse;         // -1 if < MIN_LIVE_ERRORS
  final double bias;         // mean(pred - actual)
  final int calibratedCount;
  final double coverage80Pct; // -1 if calibratedCount < MIN_CALIBRATED_COVERAGE

  LiveStats(int count, double mae, double rmse, double bias, int calibratedCount, double coverage80Pct) {
   this.count = count;
   this.mae = mae;
   this.rmse = rmse;
   this.bias = bias;
   this.calibratedCount = calibratedCount;
   this.coverage80Pct = coverage80Pct;
  }
 }

 /** Bounded, versioned ring of live forecast-vs-outcome errors. */
 static final class ErrorLog {
  private final ArrayList<ErrorEntry> entries = new ArrayList<>();
  private long lastScoredTs = -1L;
  boolean recoveredFromCorrupt = false;

  int size() { return entries.size(); }

  /**
   * Scores a pre-stored forecast against a subsequent interval ONLY if:
   * - pending matches exact interval start timestamp
   * - intervalResult is valid (non-charging, no gap, no clock jump, no reboot, no counter reset)
   * - actualRate is finite and valid
   */
  boolean recordIfCompatible(PendingForecast pending, long intervalStartTs, long intervalEndTs,
                             IntervalEngine.IntervalResult ir, double actualRate) {
   return recordIfCompatible(pending, intervalStartTs, intervalEndTs, ir, actualRate, "unknown", "unknown");
  }

  boolean recordIfCompatible(PendingForecast pending, long intervalStartTs, long intervalEndTs,
                             IntervalEngine.IntervalResult ir, double actualRate,
                             String regime, String network) {
   if (pending == null || ir == null || !ir.valid) return false;
   if (pending.createdAtTs <= 0 || pending.createdAtTs != intervalStartTs) return false;
   if (intervalEndTs <= intervalStartTs) return false;
   if (lastScoredTs > 0 && intervalEndTs <= lastScoredTs) return false; // reject clock-reversed / duplicate
   if (!Double.isFinite(pending.predictedRate) || pending.predictedRate < 0) return false;
   if (!Double.isFinite(actualRate) || actualRate < 0 || actualRate > Model.MAX_RATE) return false;

   double err = pending.predictedRate - actualRate;
   boolean hasBand = Double.isFinite(pending.sigmaRate) && pending.sigmaRate >= 0;
   boolean inBand = hasBand && Math.abs(err) <= Z_80 * Math.max(0.25, pending.sigmaRate);
   entries.add(new ErrorEntry(pending.createdAtTs, intervalEndTs, pending.predictedRate, actualRate,
    hasBand ? pending.sigmaRate : -1.0, inBand, sanitizeTag(regime), sanitizeTag(network)));
   if (entries.size() > MAX_HISTORY) entries.remove(0);
   lastScoredTs = intervalEndTs;
   return true;
  }

  CalibratedUncertainty calibrateFor(long targetIssuedTs, String targetRegime, String targetNetwork, double expectedRate) {
   ArrayList<ContextErrorRecord> recs = new ArrayList<>(entries.size());
   for (ErrorEntry e : entries) {
    recs.add(new ContextErrorRecord(e.issuedTs, e.ts, e.regime, e.network, e.predicted, e.actual));
   }
   return calibrateFromStrictlyPrior(targetIssuedTs, targetRegime, targetNetwork, expectedRate, recs);
  }

  LiveStats stats() {
   int n = entries.size();
   if (n == 0) return new LiveStats(0, -1, -1, 0, 0, -1);
   double absS = 0, sqS = 0, biasS = 0;
   int calN = 0, hits = 0;
   for (ErrorEntry e : entries) {
    double err = e.predicted - e.actual;
    absS += Math.abs(err);
    sqS += err * err;
    biasS += err;
    if (e.sigma >= 0) {
     calN++;
     if (e.inBand80) hits++;
    }
   }
   double mae = n >= MIN_LIVE_ERRORS ? absS / n : -1;
   double rmse = n >= MIN_LIVE_ERRORS ? Math.sqrt(sqS / n) : -1;
   double bias = n >= MIN_LIVE_ERRORS ? biasS / n : 0;
   double cov = calN >= MIN_CALIBRATED_COVERAGE ? (hits * 100.0) / calN : -1;
   return new LiveStats(n, mae, rmse, bias, calN, cov);
  }

  String serialize() {
   StringBuilder sb = new StringBuilder();
   sb.append("v=").append(STATE_VERSION).append(";ls=").append(lastScoredTs).append(";e=");
   for (int i = 0; i < entries.size(); i++) {
    ErrorEntry e = entries.get(i);
    if (i > 0) sb.append('|');
    sb.append(e.ts).append(',')
      .append(String.format(Locale.US, "%.4f", e.predicted)).append(',')
      .append(String.format(Locale.US, "%.4f", e.actual)).append(',')
      .append(String.format(Locale.US, "%.4f", e.sigma)).append(',')
      .append(e.inBand80 ? 1 : 0);
    if (!"unknown".equals(e.regime) || !"unknown".equals(e.network) || e.issuedTs > 0L) {
     sb.append(',').append(sanitizeTag(e.regime))
       .append(',').append(sanitizeTag(e.network))
       .append(',').append(Math.max(0L, e.issuedTs));
    }
   }
   return sb.toString();
  }

  static ErrorLog deserialize(String raw) {
   ErrorLog log = new ErrorLog();
   if (raw == null || raw.isEmpty()) return log;
   if (raw.length() > 24576) { log.recoveredFromCorrupt = true; return log; }
   try {
    int vIdx = raw.indexOf("v=");
    int lsIdx = raw.indexOf(";ls=");
    int eIdx = raw.indexOf(";e=");
    if (vIdx != 0 || lsIdx <= 2 || eIdx <= lsIdx + 4) { log.recoveredFromCorrupt = true; return log; }
    int v = Integer.parseInt(raw.substring(2, lsIdx));
    if (v != STATE_VERSION) { log.recoveredFromCorrupt = true; return log; }
    log.lastScoredTs = Long.parseLong(raw.substring(lsIdx + 4, eIdx));
    String body = raw.substring(eIdx + 3);
    if (!body.isEmpty()) {
     String[] rows = body.split("\\|");
     for (String row : rows) {
      String[] f = row.split(",");
      if (f.length != 5 && f.length != 8) { log.recoveredFromCorrupt = true; return new ErrorLog(true); }
      long ts = Long.parseLong(f[0]);
      double pred = Double.parseDouble(f[1]);
      double act = Double.parseDouble(f[2]);
      double sig = Double.parseDouble(f[3]);
      boolean inB = "1".equals(f[4]);
      String reg = f.length == 8 ? sanitizeTag(f[5]) : "unknown";
      String net = f.length == 8 ? sanitizeTag(f[6]) : "unknown";
      long iss = f.length == 8 ? Long.parseLong(f[7]) : 0L;
      if (ts <= 0 || iss < 0 || !Double.isFinite(pred) || !Double.isFinite(act) || !Double.isFinite(sig)
          || pred < 0 || pred > Model.MAX_RATE || act < 0 || act > Model.MAX_RATE) {
       return new ErrorLog(true);
      }
      log.entries.add(new ErrorEntry(iss, ts, pred, act, sig, inB, reg, net));
     }
     while (log.entries.size() > MAX_HISTORY) log.entries.remove(0);
    }
    return log;
   } catch (Exception ignored) {
    return new ErrorLog(true);
   }
  }

  private static String sanitizeTag(String s) {
   if (s == null || s.isEmpty()) return "unknown";
   String cleaned = s.replaceAll("[^a-zA-Z0-9_]", "");
   return cleaned.isEmpty() ? "unknown" : cleaned;
  }

  ErrorLog() {}
  private ErrorLog(boolean corrupt) { this.recoveredFromCorrupt = corrupt; }
 }

 static String compactSummary(HorizonForecast hf, ErrorLog errorLog) {
  if (hf == null || !hf.hasForecast()) {
   return Lang.pick("Insufficient data for horizon forecasts (need valid non-charging intervals).",
                    "بيانات غير كافية لتوقعات المدى الزمني (نحتاج فترات تفريغ صالحة).");
  }
  StringBuilder sb = new StringBuilder();
  sb.append(String.format(Locale.US, Lang.pick("• Remaining: %.1fh (to reserve) | %.1fh (to 0%%)", "• المتبقي: %.1fس (للاحتياطي) | %.1fس (إلى 0%%)"),
   hf.remHoursToReserve, hf.remHoursToZero));
  if (hf.remainingSotHours > 0) {
   sb.append(String.format(Locale.US, Lang.pick(" | SOT %.1fh", " | SOT %.1fس"), hf.remainingSotHours));
  }
  if (hf.idleRatePctHr >= 0) {
   sb.append(String.format(Locale.US, Lang.pick(" | Idle %.2f%%/h", " | الخمول %.2f%%/س"), hf.idleRatePctHr));
  }
  sb.append("\n• +1h: ").append(fmtPct(hf.pctIn1h, hf.pctIn1hLow, hf.pctIn1hHigh))
    .append(" | +3h: ").append(fmtPct(hf.pctIn3h, hf.pctIn3hLow, hf.pctIn3hHigh))
    .append(" | +6h: ").append(fmtPct(hf.pctIn6h, hf.pctIn6hLow, hf.pctIn6hHigh));
  if (hf.calibrated) {
   sb.append(Lang.pick(" (est. bands — not horizon-calibrated)", " (نطاقات تقديرية — غير معايرة لكل مدى)"));
  }
  sb.append(String.format(Locale.US, Lang.pick("\n• Target (%02d:00): %.0f%% | Bedtime (%02d:00): %.0f%%", "\n• الهدف (%02d:00): %.0f%% | وقت النوم (%02d:00): %.0f%%"),
   hf.targetHour, hf.pctAtTarget, hf.bedtimeHour, hf.pctAtBedtime));
  sb.append(Lang.pick("\n• Next charge (learned): ", "\n• الشحن التالي (متعلَّم): ")).append(hf.nextCharge.label);
  if (errorLog != null) {
   ForecastEngine.LiveStats ls = errorLog.stats();
   if (ls.mae >= 0) {
    sb.append(String.format(Locale.US,
     Lang.pick("\n• Live errors (%d): MAE %.2f | RMSE %.2f | Bias %+.2f", "\n• أخطاء حيّة (%d): MAE %.2f | RMSE %.2f | انحياز %+.2f"),
     ls.count, ls.mae, ls.rmse, ls.bias));
    if (ls.coverage80Pct >= 0) {
     sb.append(String.format(Locale.US, Lang.pick(" | 80%% cov %.0f%%", " | تغطية %.0f%%"), ls.coverage80Pct));
    }
   } else {
    sb.append(Lang.pick("\n• Live forecast errors: insufficient (", "\n• أخطاء التوقعات الحيّة: غير كافية ("))
      .append(ls.count).append("/").append(MIN_LIVE_ERRORS).append(")");
   }
  }
  return sb.toString();
 }

 private static String fmtPct(double mid, double low, double high) {
  if (mid < 0) return "—";
  if (low >= 0 && high >= 0) return String.format(Locale.US, "%.0f%% [est. %.0f–%.0f]", mid, low, high);
  return String.format(Locale.US, "%.0f%%", mid);
 }
}
