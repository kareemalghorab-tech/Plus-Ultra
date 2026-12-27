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
}
