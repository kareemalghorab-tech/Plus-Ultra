package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java Battery Budget & Endurance Predictor (Phase 3.0).
 * Computes safe hourly drain budget, expected battery % at target charging hour,
 * remaining endurance, remaining SOT, and probability of meeting the user's goal.
 */
class BatteryBudget {
 static final int MIN_CALIBRATION_TESTS = 10;

 static class Forecast {
  final double hoursUntilCharge;
  final double availablePct;
  final double safeBudgetPctHr;
  final double projectedPctAtTarget;
  final double projectedLowPct;   // 80% lower bound (-1 if uncalibrated)
  final double projectedHighPct;  // 80% upper bound (-1 if uncalibrated)
  final double remainingHours;
  final double remainingSotHours; // -1 if unknown
  final int reachProbabilityPct;  // 1..99 when calibrated, -1 when uncalibrated
  final boolean calibrated;
  final boolean pressureHigh;
  final String summaryAr;

  Forecast(double hoursUntilCharge, double availablePct, double safeBudgetPctHr,
           double projectedPctAtTarget, double remainingHours, double remainingSotHours,
           int reachProbabilityPct, boolean pressureHigh, String summaryAr) {
   this(hoursUntilCharge, availablePct, safeBudgetPctHr, projectedPctAtTarget, -1, -1,
    remainingHours, remainingSotHours, reachProbabilityPct, reachProbabilityPct >= 0, pressureHigh, summaryAr);
  }

  Forecast(double hoursUntilCharge, double availablePct, double safeBudgetPctHr,
           double projectedPctAtTarget, double projectedLowPct, double projectedHighPct,
           double remainingHours, double remainingSotHours,
           int reachProbabilityPct, boolean calibrated, boolean pressureHigh, String summaryAr) {
   this.hoursUntilCharge = hoursUntilCharge;
   this.availablePct = availablePct;
   this.safeBudgetPctHr = safeBudgetPctHr;
   this.projectedPctAtTarget = projectedPctAtTarget;
   this.projectedLowPct = projectedLowPct;
   this.projectedHighPct = projectedHighPct;
   this.remainingHours = remainingHours;
   this.remainingSotHours = remainingSotHours;
   this.reachProbabilityPct = reachProbabilityPct;
   this.calibrated = calibrated;
   this.pressureHigh = pressureHigh;
   this.summaryAr = summaryAr;
  }
 }

 static Forecast calculate(int currentLevel, int currentHour, int currentMin,
                           int nextChargeHour, int targetPct, int minReservePct,
                           double expectedRatePctHr, double screenOnRatePctHr) {
  return calculate(currentLevel, currentHour, currentMin, nextChargeHour, targetPct, minReservePct,
   expectedRatePctHr, screenOnRatePctHr, -1.0, 0);
 }

 static Forecast calculate(int currentLevel, int currentHour, int currentMin,
                           int nextChargeHour, int targetPct, int minReservePct,
                           double expectedRatePctHr, double screenOnRatePctHr,
                           double residualSigmaPctHr, int calibrationTests) {
  if (currentLevel < 0 || !Double.isFinite(expectedRatePctHr) || expectedRatePctHr <= 0.1) {
   return new Forecast(0, 0, -1, -1, -1, -1, -1, -1, -1, false, false,
    Lang.pick("Insufficient data to calculate battery budget.","بيانات غير كافية لحساب ميزانية البطارية."));
  }
  double curH = currentHour + currentMin / 60.0;
  double hrsLeft = nextChargeHour - curH;
  if (hrsLeft <= 0) hrsLeft += 24.0;
  double avail = Math.max(0, currentLevel - targetPct);
  double budget = hrsLeft > 0 ? (avail / hrsLeft) : 0;
  double projected = Math.max(0, currentLevel - expectedRatePctHr * hrsLeft);
  double remHrs = Math.min(96.0, Math.max(0, currentLevel - minReservePct) / expectedRatePctHr);
  double remSot = (Double.isFinite(screenOnRatePctHr) && screenOnRatePctHr > 0.5)
   ? Math.min(24.0, Math.max(0, currentLevel - minReservePct) / screenOnRatePctHr) : -1;

  boolean calibrated = calibrationTests >= MIN_CALIBRATION_TESTS
   && Double.isFinite(residualSigmaPctHr) && residualSigmaPctHr >= 0.0;
  int prob = -1;
  double lowPct = -1;
  double highPct = -1;
  if (calibrated) {
   // Scale hourly residual spread conservatively over horizon (sqrt(hours) growth, floor 2%).
   double sigmaPct = Math.max(2.0, residualSigmaPctHr * Math.sqrt(Math.max(1.0, hrsLeft)));
   double z = (projected - targetPct) / sigmaPct;
   prob = (int) Math.round(Math.max(1.0, Math.min(99.0, normalCdf(z) * 100.0)));
   double band = 1.2816 * sigmaPct;
   lowPct = Math.max(0.0, Math.min(100.0, projected - band));
   highPct = Math.max(0.0, Math.min(100.0, projected + band));
  }

  boolean pressure = projected < targetPct || currentLevel <= minReservePct + 5;
  String bandNote = calibrated
   ? String.format(Locale.US, Lang.pick(" [est. band %.0f–%.0f%%, ~%d%% est. chance]"," [نطاق تقديري %.0f–%.0f%%، احتمال تقديري ~%d%%]"), lowPct, highPct, prob)
   : Lang.pick(" [uncalibrated — need 10+ tests]"," [غير معاير — يحتاج 10+ اختبار]");
  String msg = pressure
   ? String.format(Locale.US, Lang.pick("Budget pressure: est. %.0f%% by %02d:00%s (below %d%% target). Safe budget %.1f%%/hr.","ضغط ميزانية: المتوقع %.0f%% عند %02d:00%s (أقل من هدفك %d%%). الميزانية الآمنة %.1f%%/س."), projected, nextChargeHour, bandNote, targetPct, budget)
   : String.format(Locale.US, Lang.pick("Comfortable budget: est. %.0f%% by %02d:00%s (budget %.1f%%/hr).","ميزانية مريحة: المتوقع %.0f%% عند %02d:00%s (الميزانية %.1f%%/س)."), projected, nextChargeHour, bandNote, budget);
  return new Forecast(hrsLeft, avail, budget, projected, lowPct, highPct, remHrs, remSot, prob, calibrated, pressure, msg);
 }

 /** Standard normal CDF via Abramowitz-Stegun erf approximation (pure Java). */
 static double normalCdf(double z) {
  if (!Double.isFinite(z)) return 0.5;
  double absZ = Math.abs(z) / Math.sqrt(2.0);
  double t = 1.0 / (1.0 + 0.3275911 * absZ);
  double poly = (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t;
  double erf = 1.0 - poly * Math.exp(-absZ * absZ);
  return z >= 0 ? 0.5 * (1.0 + erf) : 0.5 * (1.0 - erf);
 }
}
