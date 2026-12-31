package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java honest Battery Savings Calculator (v2.2).
 * Clearly separates observed measurements from counterfactual estimates,
 * subtracts Plus Ultra's own measured drain for NET savings, avoids double-counting,
 * and exposes explicit confidence levels.
 */
class SavingsCalculator {
 static class Report {
  final String confidence; // "insufficient", "low", "moderate", "high"
  final String confidenceAr;
  final int baselineSamples;
  final int optimizedSamples;
  final double baselinePctHr;
  final double optimizedPctHr;
  final double deltaPctHr;       // positive = saved
  final double pctSavedToday;    // -1 if insufficient
  final double pctSavedWeek;     // -1 if insufficient
  final double estMahSavedDay;   // -1 if capacity unknown
  final double extraSotMin;      // estimated extra screen-on min per 80% usable
  final double extraStandbyMin;  // estimated extra standby min per 80% usable
  final double extraTotalMin;    // per 80% usable
  final double selfDrainMah;     // -1 if unknown
  final double netMahSavedDay;   // -1 if unknown
  final String disclaimer;

  Report(String confidence, String confidenceAr, int baselineSamples, int optimizedSamples,
         double baselinePctHr, double optimizedPctHr, double deltaPctHr,
         double pctSavedToday, double pctSavedWeek, double estMahSavedDay,
         double extraSotMin, double extraStandbyMin, double extraTotalMin,
         double selfDrainMah, double netMahSavedDay, String disclaimer) {
   this.confidence = confidence;
   this.confidenceAr = confidenceAr;
   this.baselineSamples = baselineSamples;
   this.optimizedSamples = optimizedSamples;
   this.baselinePctHr = baselinePctHr;
   this.optimizedPctHr = optimizedPctHr;
   this.deltaPctHr = deltaPctHr;
   this.pctSavedToday = pctSavedToday;
   this.pctSavedWeek = pctSavedWeek;
   this.estMahSavedDay = estMahSavedDay;
   this.extraSotMin = extraSotMin;
   this.extraStandbyMin = extraStandbyMin;
   this.extraTotalMin = extraTotalMin;
   this.selfDrainMah = selfDrainMah;
   this.netMahSavedDay = netMahSavedDay;
   this.disclaimer = disclaimer;
  }
 }

 static Report calculate(List<Model.Point> rows, long appliedAtMs, double capacityMah, double selfMahPerDay) {
  if (rows == null || rows.isEmpty()) {
   return insufficient(Lang.pick("No measurement samples yet.","لا توجد عينات قياس بعد."));
  }
  if(appliedAtMs<=0)return insufficient(Lang.pick("Set an experiment start point before computing the difference.","حدد بداية تجربة قبل حساب الفرق."));
  class Group {
   double before,after;long bMin,aMin;int nb,na;boolean on;
   List<Model.Point> later=new ArrayList<>();
  }
  Map<String,Group> groups=new HashMap<>();
  long now=0;
  Set<Long> seen=new HashSet<>();
  for(Model.Point p:rows){
   if(p==null||!p.isValidSample()||p.durationMin<=0||p.durationMin>120||p.mixedFlag!=0
     ||p.netType<0||p.netType>2||!seen.add(p.timestamp))continue;
   int screen=p.screenOnFrac<0?p.screenOn:p.screenOnFrac<=.20?0:p.screenOnFrac>=.80?1:-1;
   if(screen<0)continue;
   long start=p.timestamp-p.durationMin*60000L;
   if(start<appliedAtMs&&p.timestamp>appliedAtMs)continue;
   if(Math.abs(p.timestamp-appliedAtMs)>14L*86400000)continue;
   String key=screen+"/"+p.netType+"/"+(p.hour/6)+"/"+(p.thermal>=2);
   Group g=groups.computeIfAbsent(key,k->new Group());g.on=screen==1;
   now=Math.max(now,p.timestamp);
   if(start>=appliedAtMs){g.after+=p.rate*p.durationMin;g.aMin+=p.durationMin;g.na++;g.later.add(p);}
   else{g.before+=p.rate*p.durationMin;g.bMin+=p.durationMin;g.nb++;}
  }
  double baseSum=0,optSum=0,weight=0,day=0,week=0;
  long dayMin=0,weekMin=0;int baseCnt=0,optCnt=0;
  for(Group g:groups.values()){
   if(g.nb<2||g.na<2||g.bMin<60||g.aMin<60)continue;
   double before=g.before/g.bMin,after=g.after/g.aMin,w=Math.min(g.aMin,g.bMin);
   baseSum+=w*before;optSum+=w*after;weight+=w;baseCnt+=g.nb;optCnt+=g.na;
   for(Model.Point p:g.later){
    long start=p.timestamp-p.durationMin*60000L;
    if(start>=now-86400000L){day+=(before-p.rate)*p.durationMin;dayMin+=p.durationMin;}
    if(start>=now-7L*86400000){week+=(before-p.rate)*p.durationMin;weekMin+=p.durationMin;}
   }
  }
  int minN=Math.min(baseCnt,optCnt);
  if(minN<4||weight<120)return insufficient(Lang.pick("Need at least 4 intervals before and 4 after, and 2 hr matched by screen state, network, time of day, and temperature.","محتاجين ٤ فترات قبل التعديل و٤ بعده على الأقل، وساعتين متطابقتين في حالة الشاشة والشبكة ووقت اليوم والحرارة."));
  double baseAvg=baseSum/weight,optAvg=optSum/weight,delta=baseAvg-optAvg;
  double pctToday=dayMin>0?day/60:-1,pctWeek=weekMin>0?week/60:-1;
  double mahDay=capacityMah>1000&&pctToday>=0?capacityMah*pctToday/100:-1;
  double netMah=mahDay>=0&&selfMahPerDay>=0?mahDay-selfMahPerDay:-1;
  double extraTotal=0,extraSot=-1,extraStdby=-1;
  String conf;
  String confAr;
  if (minN >= 20) { conf = "high"; confAr = Lang.pick("High confidence","ثقة عالية"); }
  else if (minN >= 10) { conf = "moderate"; confAr = Lang.pick("Medium confidence","ثقة متوسطة"); }
  else { conf = "low"; confAr = Lang.pick("Low confidence","ثقة منخفضة"); }

  String note=Lang.pick("Descriptive comparison of similar intervals only within 14 days before and after the change. Day and week run through the last eligible sample. Difference does not prove causation.","مقارنة وصفية للفترات المتشابهة فقط في حدود ١٤ يوم قبل وبعد التعديل. اليوم والأسبوع محسوبان حتى آخر عينة مؤهلة. الفرق لا يثبت إن التطبيق هو السبب.");
  return new Report(conf, confAr, baseCnt, optCnt, baseAvg, optAvg, delta,
   pctToday, pctWeek, mahDay, extraSot, extraStdby, extraTotal,
   selfMahPerDay, netMah, note);
 }

 private static double extraMinutes(double baseRate, double optRate, double usablePct) {
  if (baseRate <= 0.2 || optRate <= 0.2) return 0;
  double hBefore = Math.min(96.0, usablePct / baseRate);
  double hAfter = Math.min(96.0, usablePct / optRate);
  return Math.round((hAfter - hBefore) * 60.0);
 }

 private static Report insufficient(String msg) {
  return new Report("insufficient", Lang.pick("Insufficient data","بيانات غير كافية"), 0, 0, -1, -1, 0, -1, -1, -1, -1, -1, 0, -1, -1, msg);
 }

 // --- Phase 3.5E: Matched non-overlapping before/after action impact (observational, non-causal) ---

 static final String IMPACT_IMPROVED = "improved";
 static final String IMPACT_REGRESSED = "regressed";
 static final String IMPACT_MIXED = "mixed";
 static final String IMPACT_NO_CHANGE = "no_change";
 static final String IMPACT_INSUFFICIENT = "insufficient";

 static final class ActionImpactReport {
  final String sourceLabel;           // "ai_action" or "manual_tip"
  final String outcome;               // improved / regressed / mixed / no_change / insufficient
  final String confidence;            // high / moderate / low / insufficient
  final String confidenceLabel;
  final int beforeIntervals;
  final int afterIntervals;
  final long beforeMin;
  final long afterMin;
  final long matchedWeightMin;
  final int matchedStrata;
  final int rejectedDuplicateCount;
  final int rejectedOverlapCount;
  final int rejectedBoundaryCount;
  final int rejectedConfoundedCount;
  final int rejectedFutureCount;
  final int rejectedOtherInterventionCount;
  final double beforePctHr;           // -1 if insufficient
  final double afterPctHr;            // -1 if insufficient
  final double deltaPctHr;            // before - after (positive = lower drain), 0 if insufficient
  final String unit;                  // "pp/h"
  final double coveragePct;           // matchedWeightMin / totalEligibleMin * 100
  final double selfDrainMah;          // -1 when unmeasured (never fabricated as 0)
  final String stratumSummary;
  final String disclaimer;

  ActionImpactReport(String outcome, String confidence, String confidenceLabel,
                     int beforeIntervals, int afterIntervals, long beforeMin, long afterMin,
                     long matchedWeightMin, int matchedStrata,
                     int rejectedDuplicateCount, int rejectedOverlapCount,
                     int rejectedBoundaryCount, int rejectedConfoundedCount,
                     double beforePctHr, double afterPctHr, double deltaPctHr,
                     double coveragePct, double selfDrainMah,
                     String stratumSummary, String disclaimer) {
   this("manual_tip", outcome, confidence, confidenceLabel,
    beforeIntervals, afterIntervals, beforeMin, afterMin, matchedWeightMin, matchedStrata,
    rejectedDuplicateCount, rejectedOverlapCount, rejectedBoundaryCount, rejectedConfoundedCount,
    0, 0, beforePctHr, afterPctHr, deltaPctHr, coveragePct, selfDrainMah, stratumSummary, disclaimer);
  }

  ActionImpactReport(String sourceLabel, String outcome, String confidence, String confidenceLabel,
                     int beforeIntervals, int afterIntervals, long beforeMin, long afterMin,
                     long matchedWeightMin, int matchedStrata,
                     int rejectedDuplicateCount, int rejectedOverlapCount,
                     int rejectedBoundaryCount, int rejectedConfoundedCount,
                     int rejectedFutureCount, int rejectedOtherInterventionCount,
                     double beforePctHr, double afterPctHr, double deltaPctHr,
                     double coveragePct, double selfDrainMah,
                     String stratumSummary, String disclaimer) {
   this.sourceLabel = (sourceLabel == null || sourceLabel.isEmpty()) ? "manual_tip" : sourceLabel;
   this.outcome = outcome;
   this.confidence = confidence;
   this.confidenceLabel = confidenceLabel;
   this.beforeIntervals = beforeIntervals;
   this.afterIntervals = afterIntervals;
   this.beforeMin = beforeMin;
   this.afterMin = afterMin;
   this.matchedWeightMin = matchedWeightMin;
   this.matchedStrata = matchedStrata;
   this.rejectedDuplicateCount = rejectedDuplicateCount;
   this.rejectedOverlapCount = rejectedOverlapCount;
   this.rejectedBoundaryCount = rejectedBoundaryCount;
   this.rejectedConfoundedCount = rejectedConfoundedCount;
   this.rejectedFutureCount = rejectedFutureCount;
   this.rejectedOtherInterventionCount = rejectedOtherInterventionCount;
   this.beforePctHr = beforePctHr;
   this.afterPctHr = afterPctHr;
   this.deltaPctHr = deltaPctHr;
   this.unit = "pp/h";
   this.coveragePct = coveragePct;
   this.selfDrainMah = selfDrainMah;
   this.stratumSummary = stratumSummary == null ? "" : stratumSummary;
   this.disclaimer = disclaimer == null ? "" : disclaimer;
  }
 }

 /** Backward-compatible 3-arg wrapper (labels source as "manual_tip"). */
 static ActionImpactReport evaluateMatchedImpact(List<Model.Point> rows, long appliedAtMs, double selfDrainMahMeasured) {
  return evaluateMatchedImpact(rows, appliedAtMs, Long.MAX_VALUE, Collections.emptyList(), "manual_tip", selfDrainMahMeasured);
 }

 /**
  * Evaluates matched non-overlapping before/after intervals controlling for screen state,
  * network type, temperature band, time-of-day, and usage intensity.
  * - Rejects intervals past {@code evalCutoffMs} (strict zero future leakage).
  * - Rejects intervals overlapping or lying across any other intervention timestamp.
  * - Deduplicates rows, surfaces mixed outcomes explicitly, preserves measured self-drain
  *   (or -1 when unmeasured), and never makes causal claims.
  */
 static ActionImpactReport evaluateMatchedImpact(List<Model.Point> rows, long appliedAtMs,
                                                 long evalCutoffMs, List<Long> otherInterventionTs,
                                                 String sourceLabel, double selfDrainMahMeasured) {
  String src = (sourceLabel == null || sourceLabel.isEmpty()) ? "manual_tip" : sourceLabel;
  double selfMah = (Double.isFinite(selfDrainMahMeasured) && selfDrainMahMeasured >= 0.0) ? selfDrainMahMeasured : -1.0;
  String disc = Lang.pick(
   "Observational matched comparison only (non-overlapping, within 14 days). Does not prove causation.",
   "مقارنة رصدية متطابقة فقط (غير متداخلة، خلال 14 يومًا). لا تثبت السببية.");
  if (rows == null || rows.isEmpty() || appliedAtMs <= 0L) {
   return new ActionImpactReport(src, IMPACT_INSUFFICIENT, "insufficient", Lang.pick("Insufficient data", "بيانات غير كافية"),
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 0, 0, selfMah, "", disc);
  }
  long cutoff = evalCutoffMs > 0L ? evalCutoffMs : Long.MAX_VALUE;
  if (appliedAtMs > cutoff) {
   return new ActionImpactReport(src, IMPACT_INSUFFICIENT, "insufficient", Lang.pick("Insufficient data", "بيانات غير كافية"),
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 0, 0, selfMah,
    Lang.pick("Intervention timestamp is after evaluation cutoff.", "وقت الإجراء بعد حد التقييم."), disc);
  }

  // Compute nearest bounding other interventions to isolate this single intervention cleanly.
  long prevOther = Long.MIN_VALUE;
  long nextOther = Long.MAX_VALUE;
  ArrayList<Long> validOthers = new ArrayList<>();
  if (otherInterventionTs != null) {
   for (Long ot : otherInterventionTs) {
    if (ot == null || ot <= 0L || ot == appliedAtMs || ot > cutoff) continue;
    validOthers.add(ot);
    if (ot < appliedAtMs && ot > prevOther) prevOther = ot;
    if (ot > appliedAtMs && ot < nextOther) nextOther = ot;
   }
  }

  int dupCnt = 0, overlapCnt = 0, boundaryCnt = 0, confoundCnt = 0, futureCnt = 0, otherIntCnt = 0;
  HashSet<String> seen = new HashSet<>();
  ArrayList<Model.Point> dedup = new ArrayList<>(rows.size());
  for (Model.Point p : rows) {
   if (p == null || !p.isValidSample() || p.durationMin <= 0 || p.durationMin > 120 || p.timestamp <= 0L) {
    confoundCnt++; continue;
   }
   if (p.timestamp > cutoff) { futureCnt++; continue; }
   String dk = p.timestamp + ":" + p.durationMin + ":" + p.levelStart + ":" + p.levelEnd + ":" + Math.round(p.rate * 100.0);
   if (!seen.add(dk)) { dupCnt++; continue; }
   if (Math.abs(p.timestamp - appliedAtMs) > 14L * 86_400_000L) continue;
   long start = p.timestamp - p.durationMin * 60_000L;
   if (start < appliedAtMs && p.timestamp > appliedAtMs) { boundaryCnt++; continue; }

   boolean hitsOther = false;
   if (prevOther > Long.MIN_VALUE && p.timestamp <= appliedAtMs && start < prevOther) hitsOther = true;
   if (nextOther < Long.MAX_VALUE && start >= appliedAtMs && p.timestamp > nextOther) hitsOther = true;
   if (!hitsOther) {
    for (long ot : validOthers) {
     if (start < ot && p.timestamp > ot) { hitsOther = true; break; }
    }
   }
   if (hitsOther) { otherIntCnt++; continue; }

   if (p.mixedFlag != 0 || p.netType < 0 || p.netType > 2 || !Double.isFinite(p.tempC)) {
    confoundCnt++; continue;
   }
   int screen;
   String usageBucket;
   if (p.screenOnFrac >= 0.0) {
    if (p.screenOnFrac <= 0.05) { screen = 0; usageBucket = "idle"; }
    else if (p.screenOnFrac >= 0.80) { screen = 1; usageBucket = p.screenOnFrac >= 0.92 ? "heavy" : "light"; }
    else { confoundCnt++; continue; }
   } else if (p.screenOn == 0) {
    screen = 0; usageBucket = "idle";
   } else if (p.screenOn == 1) {
    screen = 1; usageBucket = "active";
   } else {
    confoundCnt++; continue;
   }
   if (screen < 0 || usageBucket.isEmpty()) { confoundCnt++; continue; }
   dedup.add(p);
  }

  dedup.sort(Comparator.comparingLong(a -> a.timestamp));
  long prevBeforeEnd = Long.MIN_VALUE;
  long prevAfterEnd = Long.MIN_VALUE;
  long totalEligibleMin = 0L;

  class Stratum {
   double bSum, aSum;
   long bMin, aMin;
   int nb, na;
  }
  LinkedHashMap<String, Stratum> strata = new LinkedHashMap<>();
  for (Model.Point p : dedup) {
   long start = p.timestamp - p.durationMin * 60_000L;
   boolean isAfter = start >= appliedAtMs;
   if (isAfter) {
    if (start < prevAfterEnd) { overlapCnt++; continue; }
    prevAfterEnd = p.timestamp;
   } else {
    if (start < prevBeforeEnd) { overlapCnt++; continue; }
    prevBeforeEnd = p.timestamp;
   }
   int screen = (p.screenOnFrac >= 0.0) ? (p.screenOnFrac <= 0.05 ? 0 : 1) : p.screenOn;
   String usageBucket = screen == 0 ? "idle" : (p.screenOnFrac >= 0.92 ? "heavy" : (p.screenOnFrac >= 0.80 ? "light" : "active"));
   int tempBand = (p.thermal >= 2 || p.tempC >= 36.0) ? 2 : (p.tempC >= 32.0 ? 1 : 0);
   String key = screen + "/" + p.netType + "/" + (p.hour / 6) + "/t" + tempBand + "/" + usageBucket;
   Stratum st = strata.computeIfAbsent(key, k -> new Stratum());
   totalEligibleMin += p.durationMin;
   if (isAfter) { st.aSum += p.rate * p.durationMin; st.aMin += p.durationMin; st.na++; }
   else { st.bSum += p.rate * p.durationMin; st.bMin += p.durationMin; st.nb++; }
  }

  double bWeighted = 0.0, aWeighted = 0.0;
  long wTotal = 0L, bMinTot = 0L, aMinTot = 0L;
  int bCnt = 0, aCnt = 0, matchedStrata = 0;
  int impStrata = 0, regStrata = 0;
  for (Stratum st : strata.values()) {
   if (st.nb < 2 || st.na < 2 || st.bMin < 60L || st.aMin < 60L) continue;
   double bRate = st.bSum / st.bMin;
   double aRate = st.aSum / st.aMin;
   long w = Math.min(st.bMin, st.aMin);
   bWeighted += w * bRate;
   aWeighted += w * aRate;
   wTotal += w;
   bMinTot += st.bMin;
   aMinTot += st.aMin;
   bCnt += st.nb;
   aCnt += st.na;
   matchedStrata++;
   double sDelta = bRate - aRate;
   if (sDelta >= 0.4) impStrata++;
   else if (sDelta <= -0.4) regStrata++;
  }

  int minN = Math.min(bCnt, aCnt);
  if (matchedStrata == 0 || minN < 4 || wTotal < 120L) {
   double cov = totalEligibleMin > 0L ? (wTotal * 100.0) / totalEligibleMin : 0.0;
   return new ActionImpactReport(src, IMPACT_INSUFFICIENT, "insufficient", Lang.pick("Insufficient data", "بيانات غير كافية"),
    bCnt, aCnt, bMinTot, aMinTot, wTotal, matchedStrata,
    dupCnt, overlapCnt, boundaryCnt, confoundCnt, futureCnt, otherIntCnt,
    -1, -1, 0, cov, selfMah,
    Lang.pick("Need ≥4 matched non-overlapping intervals before & after (≥120 min) controlling screen, network, temp & usage.",
              "يلزم ≥4 فترات متطابقة غير متداخلة قبل وبعد (≥120 د) مع ضبط الشاشة والشبكة والحرارة والاستخدام."),
    disc);
  }

  double bAvg = bWeighted / wTotal;
  double aAvg = aWeighted / wTotal;
  double delta = bAvg - aAvg;
  double cov = totalEligibleMin > 0L ? Math.min(100.0, (wTotal * 2.0 * 100.0) / totalEligibleMin) : 0.0;

  String outcome;
  if (impStrata > 0 && regStrata > 0) outcome = IMPACT_MIXED;
  else if (delta >= 0.4) outcome = IMPACT_IMPROVED;
  else if (delta <= -0.4) outcome = IMPACT_REGRESSED;
  else outcome = IMPACT_NO_CHANGE;

  String conf;
  String confLbl;
  if (minN >= 20 && cov >= 60.0) { conf = "high"; confLbl = Lang.pick("High confidence", "ثقة عالية"); }
  else if (minN >= 10 && cov >= 40.0) { conf = "moderate"; confLbl = Lang.pick("Medium confidence", "ثقة متوسطة"); }
  else { conf = "low"; confLbl = Lang.pick("Low confidence", "ثقة منخفضة"); }

  String sSum = String.format(Locale.US,
   Lang.pick("%d matched strata (%d improved, %d regressed) • coverage %.0f%%",
             "%d فئات متطابقة (%d تحسّن، %d تراجع) • تغطية %.0f%%"),
   matchedStrata, impStrata, regStrata, cov);

  return new ActionImpactReport(src, outcome, conf, confLbl,
   bCnt, aCnt, bMinTot, aMinTot, wTotal, matchedStrata,
   dupCnt, overlapCnt, boundaryCnt, confoundCnt, futureCnt, otherIntCnt,
   bAvg, aAvg, delta, cov, selfMah, sSum, disc);
 }
}
