package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java Battery Budget & Endurance Predictor (Phase 3.0).
 * Computes safe hourly drain budget, expected battery % at target charging hour,
 * remaining endurance, remaining SOT, and probability of meeting the user's goal.
 */
class BatteryBudget {
 static class Forecast {
  final double hoursUntilCharge;
  final double availablePct;
  final double safeBudgetPctHr;
  final double projectedPctAtTarget;
  final double remainingHours;
  final double remainingSotHours; // -1 if unknown
  final int reachProbabilityPct;  // 0..100
  final boolean pressureHigh;
  final String summaryAr;

  Forecast(double hoursUntilCharge, double availablePct, double safeBudgetPctHr,
           double projectedPctAtTarget, double remainingHours, double remainingSotHours,
           int reachProbabilityPct, boolean pressureHigh, String summaryAr) {
   this.hoursUntilCharge = hoursUntilCharge;
   this.availablePct = availablePct;
   this.safeBudgetPctHr = safeBudgetPctHr;
   this.projectedPctAtTarget = projectedPctAtTarget;
   this.remainingHours = remainingHours;
   this.remainingSotHours = remainingSotHours;
   this.reachProbabilityPct = reachProbabilityPct;
   this.pressureHigh = pressureHigh;
   this.summaryAr = summaryAr;
  }
 }

 static Forecast calculate(int currentLevel, int currentHour, int currentMin,
                           int nextChargeHour, int targetPct, int minReservePct,
                           double expectedRatePctHr, double screenOnRatePctHr) {
  if (currentLevel < 0 || expectedRatePctHr <= 0.1) {
   return new Forecast(0, 0, -1, -1, -1, -1, 0, false, Lang.pick("Insufficient data to calculate battery budget.","بيانات غير كافية لحساب ميزانية البطارية."));
  }
  double curH = currentHour + currentMin / 60.0;
  double hrsLeft = nextChargeHour - curH;
  if (hrsLeft <= 0) hrsLeft += 24.0;
  double avail = Math.max(0, currentLevel - targetPct);
  double budget = hrsLeft > 0 ? (avail / hrsLeft) : 0;
  double projected = Math.max(0, currentLevel - expectedRatePctHr * hrsLeft);
  double remHrs = Math.min(96.0, Math.max(0, currentLevel - minReservePct) / expectedRatePctHr);
  double remSot = screenOnRatePctHr > 0.5 ? Math.min(24.0, Math.max(0, currentLevel - minReservePct) / screenOnRatePctHr) : -1;

  double margin = projected - targetPct;
  int prob;
  if (margin >= 15) prob = 92;
  else if (margin >= 5) prob = 78;
  else if (margin >= -5) prob = 52;
  else if (margin >= -15) prob = 28;
  else prob = 12;

  boolean pressure = projected < targetPct || currentLevel <= minReservePct + 5;
  String msg = pressure
   ? String.format(Locale.US, Lang.pick("Budget pressure: est. %.0f%% by %02d:00 (below your %d%% target). Safe budget %.1f%%/hr.","ضغط ميزانية: المتوقع %.0f%% عند %02d:00 (أقل من هدفك %d%%). الميزانية الآمنة %.1f%%/س."), projected, nextChargeHour, targetPct, budget)
   : String.format(Locale.US, Lang.pick("Comfortable budget: est. %.0f%% by %02d:00 (budget %.1f%%/hr).","ميزانية مريحة: المتوقع %.0f%% عند %02d:00 (الميزانية %.1f%%/س)."), projected, nextChargeHour, budget);
  return new Forecast(hrsLeft, avail, budget, projected, remHrs, remSot, prob, pressure, msg);
 }
}
