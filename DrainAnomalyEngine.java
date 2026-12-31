package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java Phase 3C personalized drain anomaly detection engine (informational only).
 * - Compares completed valid intervals ONLY against strictly earlier, non-overlapping,
 *   deduplicated, comparable personal history.
 * - Stratifies by screen regime (overnight / screen_off / screen_on / mixed), network,
 *   and signal quality (when measured), with explicit fallback disclosure.
 * - Uses robust Median / MAD statistics, minimum exposure duration, 1% battery
 *   quantization margin, foreground-use false-positive protection, and cooldown
 *   suppression for repeated incidents.
 * - Strictly informational: NO automatic actions, NO package attribution from mere usage,
 *   NO extra polling or wakeups.
 */
final class DrainAnomalyEngine {
 static final String STATUS_NORMAL = "normal";
 static final String STATUS_WATCH = "watch";
 static final String STATUS_ABNORMAL = "abnormal";
 static final String STATUS_INSUFFICIENT = "insufficient";
 static final String STATUS_EXCLUDED = "excluded";

 static final String REGIME_OVERNIGHT = "overnight";
 static final String REGIME_SCREEN_OFF = "screen_off";
 static final String REGIME_SCREEN_ON = "screen_on";
 static final String REGIME_MIXED = "mixed";
 static final String REGIME_UNKNOWN = "unknown";

 static final String FALLBACK_EXACT = "exact";
 static final String FALLBACK_RELAXED_SIGNAL = "relaxed_signal";
 static final String FALLBACK_RELAXED_NETWORK = "relaxed_network";
 static final String FALLBACK_NONE = "none";

 static final int MIN_EXPOSURE_MIN = 25;
 static final int MIN_STRATUM_SAMPLES = 6;
 static final int HIGH_CONF_SAMPLES = 12;
 static final int MAX_COMPARABLE_HISTORY = 60;
 static final double MAD_SCALE = 1.4826;
 static final double MIN_ROBUST_SIGMA = 0.25;
 static final long COOLDOWN_MS = 6L * 3_600_000L;

 static final class Result {
  final String status;             // normal / watch / abnormal / insufficient / excluded
  final String reasonCode;         // machine-readable code
  final String stratumUsed;        // e.g. "overnight/wifi/normal"
  final String fallbackLevel;      // exact / relaxed_signal / relaxed_network / none
  final String confidence;         // high / medium / low / insufficient
  final int comparableCount;
  final double actualPctHr;        // -1 if excluded
  final double baselineMedian;     // -1 if insufficient
  final double baselineMad;        // -1 if insufficient
  final double robustZ;            // 0 if insufficient
  final double excessPctHr;        // 0 if insufficient
  final double quantMarginPctHr;   // 1% step uncertainty over durationMin
  final boolean cooldownSuppressed;
  final long nextAlertEligibleTs;
  final String message;            // EN/AR concise summary
  final String uncertaintyNote;    // EN/AR caveat / uncertainty explanation

  Result(String status, String reasonCode, String stratumUsed, String fallbackLevel, String confidence,
         int comparableCount, double actualPctHr, double baselineMedian, double baselineMad,
         double robustZ, double excessPctHr, double quantMarginPctHr,
         boolean cooldownSuppressed, long nextAlertEligibleTs,
         String message, String uncertaintyNote) {
   this.status = status;
   this.reasonCode = reasonCode;
   this.stratumUsed = stratumUsed;
   this.fallbackLevel = fallbackLevel;
   this.confidence = confidence;
   this.comparableCount = comparableCount;
   this.actualPctHr = actualPctHr;
   this.baselineMedian = baselineMedian;
   this.baselineMad = baselineMad;
   this.robustZ = robustZ;
   this.excessPctHr = excessPctHr;
   this.quantMarginPctHr = quantMarginPctHr;
   this.cooldownSuppressed = cooldownSuppressed;
   this.nextAlertEligibleTs = nextAlertEligibleTs;
   this.message = message;
   this.uncertaintyNote = uncertaintyNote;
  }

  boolean isFlagged() { return STATUS_ABNORMAL.equals(status); }
  boolean shouldNotify() { return STATUS_ABNORMAL.equals(status) && !cooldownSuppressed; }
 }

 /** Lightweight per-stratum cooldown tracker (bounded, pure Java, informational only). */
 static final class IncidentTracker {
  private static final int MAX_KEYS = 32;
  private final LinkedHashMap<String, Long> lastAlertByStratum = new LinkedHashMap<>();

  synchronized boolean allowAlert(String stratumKey, long nowMs) {
   if (stratumKey == null || stratumKey.isEmpty() || nowMs <= 0L) return true;
   Long prev = lastAlertByStratum.get(stratumKey);
   if (prev == null) return true;
   if (nowMs == prev) return true; // same incident re-evaluated (e.g. UI render right after sample())
   return nowMs < prev || (nowMs - prev) >= COOLDOWN_MS;
  }

  synchronized long lastAlertTs(String stratumKey) {
   if (stratumKey == null || stratumKey.isEmpty()) return 0L;
   Long prev = lastAlertByStratum.get(stratumKey);
   return prev == null ? 0L : prev;
  }

  synchronized long nextEligibleTs(String stratumKey) {
   Long prev = lastAlertByStratum.get(stratumKey);
   return prev == null ? 0L : (prev + COOLDOWN_MS);
  }

  synchronized void recordAlert(String stratumKey, long nowMs) {
   if (stratumKey == null || stratumKey.isEmpty() || nowMs <= 0L) return;
   lastAlertByStratum.put(stratumKey, nowMs);
   while (lastAlertByStratum.size() > MAX_KEYS) {
    Iterator<String> it = lastAlertByStratum.keySet().iterator();
    if (it.hasNext()) { it.next(); it.remove(); }
   }
  }

  synchronized void clear() { lastAlertByStratum.clear(); }
 }

 static String classifyRegime(Model.Point p) {
  if (p == null) return REGIME_UNKNOWN;
  if (p.mixedFlag == 1 || (p.screenOnFrac >= 0.0 && p.screenOnFrac > 0.05 && p.screenOnFrac < 0.80)) {
   return REGIME_MIXED;
  }
  boolean off = (p.screenOnFrac >= 0.0 && p.screenOnFrac <= 0.05) || (p.screenOnFrac < 0.0 && p.screenOn == 0);
  if (off) {
   return (p.hour >= 0 && p.hour <= 6) ? REGIME_OVERNIGHT : REGIME_SCREEN_OFF;
  }
  boolean on = p.screenOnFrac >= 0.80 || (p.screenOnFrac < 0.0 && p.screenOn == 1);
  if (on) return REGIME_SCREEN_ON;
  return REGIME_UNKNOWN;
 }

 /** Maps Android TelephonyManager NETWORK_TYPE_* constants strictly when observed; never guesses 4G/5G. */
 static String mapDataNetworkGen(int telephonyType) {
  if (telephonyType == 20) return "5G";      // NETWORK_TYPE_NR
  if (telephonyType == 13) return "4G";      // NETWORK_TYPE_LTE
  if (telephonyType == 3 || telephonyType == 8 || telephonyType == 9 || telephonyType == 10
      || telephonyType == 15 || telephonyType == 17) return "3G";
  if (telephonyType == 1 || telephonyType == 2 || telephonyType == 4 || telephonyType == 7
      || telephonyType == 11 || telephonyType == 16) return "2G";
  return "unknown";
 }

 static String classifyNetwork(Model.Point p) {
  if (p == null) return "unknown";
  if (p.netType == 1) return "wifi";
  if (p.netType == 2) return "cell";
  if (p.netType == 3) return "mixed";
  if (p.netType == 0) return "offline";
  return "unknown";
 }

 static String classifySignal(Model.Point p) {
  if (p == null) return "unknown";
  // Match BatteryInfo sentinels/ranges strictly on the active network transport only.
  if (p.netType == 1) {
   if (p.wifiRssi > -120 && p.wifiRssi < 0) {
    return p.wifiRssi <= -82 ? "poor" : "normal";
   }
   return "unknown";
  }
  if (p.netType == 2) {
   if (p.cellLevel >= 0 && p.cellLevel <= 4) {
    return p.cellLevel <= 1 ? "poor" : "normal";
   }
   return "unknown";
  }
  return "unknown";
 }

 static Result evaluate(Model.Point target, List<Model.Point> history) {
  return evaluate(target, history, null, false);
 }

 static Result evaluate(Model.Point target, List<Model.Point> history, IncidentTracker tracker, boolean recordIncident) {
  if (target == null || !target.isValidSample() || target.timestamp <= 0L) {
   return excluded("invalid_sample", target == null ? -1 : target.rate,
    Lang.pick("Excluded: invalid or missing timestamp/rate.", "مستبعد: عيّنة أو وقت غير صالح."));
  }
  if (target.levelStart >= 0 && target.levelEnd >= 0 && target.levelEnd > target.levelStart) {
   return excluded("charging_or_rise", target.rate,
    Lang.pick("Excluded: battery level rose (charging/rebound).", "مستبعد: ارتفع مستوى البطارية (شحن/ارتداد)."));
  }
  if (target.durationMin <= 0) {
   return excluded("missing_duration", target.rate,
    Lang.pick("Excluded: interval duration unknown.", "مستبعد: مدة الفترة غير معروفة."));
  }

  double quantMargin = 60.0 / Math.max(1, target.durationMin);
  String regime = classifyRegime(target);
  String net = classifyNetwork(target);
  String sig = classifySignal(target);
  boolean targetNetMeasured = !"unknown".equals(net);
  boolean targetSigMeasured = !"unknown".equals(sig);
  boolean signalApplicable = "wifi".equals(net) || "cell".equals(net);
  boolean missingSignal = signalApplicable && !targetSigMeasured;
  String exactKey = regime + "/" + net + "/" + (signalApplicable ? sig : "na");

  if (target.durationMin < MIN_EXPOSURE_MIN) {
   return new Result(STATUS_INSUFFICIENT, "short_exposure", exactKey, FALLBACK_NONE, "insufficient",
    0, target.rate, -1, -1, 0, 0, quantMargin, false, 0L,
    Lang.pick("Short interval — skipped anomaly check.", "فترة قصيرة — تم تجاوز فحص الشذوذ."),
    String.format(Locale.US, Lang.pick("Need ≥%d min exposure (1%% step ≈ ±%.1f%%/h).", "يلزم ≥%d دقيقة (خطوة 1%% ≈ ±%.1f%%/س)."), MIN_EXPOSURE_MIN, quantMargin));
  }
  if (REGIME_UNKNOWN.equals(regime)) {
   return new Result(STATUS_INSUFFICIENT, "unknown_regime", exactKey, FALLBACK_NONE, "insufficient",
    0, target.rate, -1, -1, 0, 0, quantMargin, false, 0L,
    Lang.pick("Screen state unknown — cannot compare fairly.", "حالة الشاشة غير معروفة — لا يمكن المقارنة بعدالة."),
    Lang.pick("Record screen-on/off state before flagging drain.", "يلزم معرفة حالة الشاشة قبل رصد الشذوذ."));
  }

  long targetStartTs = target.timestamp - target.durationMin * 60_000L;
  List<Model.Point> nonOverlap = selectStrictlyEarlierNonOverlapping(history, targetStartTs);

  // Build stratum pools (exact -> relax signal -> relax network; never compare mixed vs pure!)
  ArrayList<Double> exactVals = new ArrayList<>();
  ArrayList<Double> relaxSigVals = new ArrayList<>();
  ArrayList<Double> relaxNetVals = new ArrayList<>();
  for (Model.Point h : nonOverlap) {
   String hr = classifyRegime(h);
   if (!regime.equals(hr)) continue;
   String hn = classifyNetwork(h);
   String hs = classifySignal(h);
   if (!REGIME_MIXED.equals(regime)) relaxNetVals.add(h.rate);
   if (targetNetMeasured && net.equals(hn)) {
    relaxSigVals.add(h.rate);
    // Never treat unknown-to-unknown signal on wifi/cell as an exact signal-matched baseline.
    if ((!signalApplicable || targetSigMeasured) && sig.equals(hs)) exactVals.add(h.rate);
   }
  }

  List<Double> pool;
  String fallbackLevel;
  String stratumUsed;
  if (exactVals.size() >= MIN_STRATUM_SAMPLES) {
   pool = takeLatest(exactVals, MAX_COMPARABLE_HISTORY);
   fallbackLevel = FALLBACK_EXACT;
   stratumUsed = exactKey;
  } else if (!"unknown".equals(net) && relaxSigVals.size() >= MIN_STRATUM_SAMPLES) {
   pool = takeLatest(relaxSigVals, MAX_COMPARABLE_HISTORY);
   fallbackLevel = FALLBACK_RELAXED_SIGNAL;
   stratumUsed = regime + "/" + net;
  } else if (!REGIME_MIXED.equals(regime) && relaxNetVals.size() >= MIN_STRATUM_SAMPLES) {
   pool = takeLatest(relaxNetVals, MAX_COMPARABLE_HISTORY);
   fallbackLevel = FALLBACK_RELAXED_NETWORK;
   stratumUsed = regime;
  } else {
   String reason = REGIME_MIXED.equals(regime) ? "mixed_insufficient" : "sparse_baseline";
   return new Result(STATUS_INSUFFICIENT, reason, exactKey, FALLBACK_NONE, "insufficient",
    REGIME_MIXED.equals(regime) ? relaxSigVals.size() : relaxNetVals.size(),
    target.rate, -1, -1, 0, 0, quantMargin, false, 0L,
    Lang.pick("Insufficient comparable personal history for anomaly detection.", "تاريخ شخصي مقارن غير كافٍ لرصد الشذوذ."),
    String.format(Locale.US, Lang.pick("Need ≥%d earlier non-overlapping %s intervals.", "يلزم ≥%d فترات سابقة غير متداخلة (%s)."), MIN_STRATUM_SAMPLES, regimeLabel(regime)));
  }

  double med = median(pool);
  double mad = computeMad(pool, med);
  double sigma = Math.max(MIN_ROBUST_SIGMA, MAD_SCALE * mad);
  double excess = target.rate - med;
  double ratio = med > 0.1 ? (target.rate / med) : (target.rate > 0.1 ? 99.0 : 1.0);
  double robustZ = excess / sigma;

  double minExcess;
  double minRatio;
  double minZ = 3.5;
  if (REGIME_OVERNIGHT.equals(regime)) { minExcess = 0.8; minRatio = 1.6; }
  else if (REGIME_SCREEN_OFF.equals(regime)) { minExcess = 1.0; minRatio = 1.6; }
  else if (REGIME_SCREEN_ON.equals(regime)) { minExcess = 4.5; minRatio = 1.8; }
  else { minExcess = 3.0; minRatio = 1.8; }

  double requiredExcess = Math.max(minExcess, quantMargin * 1.1);
  boolean rawAbnormal = excess >= requiredExcess && ratio >= minRatio && robustZ >= minZ;
  boolean watchBand = !rawAbnormal && excess >= Math.max(minExcess * 0.7, quantMargin) && robustZ >= 2.5;

  // Build explicit uncertainty notes & downgrade high-uncertainty spikes to "watch"
  ArrayList<String> notes = new ArrayList<>();
  boolean highUncertainty = false;
  if (FALLBACK_RELAXED_SIGNAL.equals(fallbackLevel)) {
   if (missingSignal) {
    notes.add(Lang.pick("signal missing (unmatched)", "الإشارة غير متوفرة (غير مطابقة)"));
    highUncertainty = true;
   } else {
    notes.add(Lang.pick("signal unmatched", "الإشارة غير مطابقة"));
    if ("poor".equals(sig)) highUncertainty = true;
   }
  } else if (FALLBACK_RELAXED_NETWORK.equals(fallbackLevel)) {
   notes.add(Lang.pick("network/signal unmatched", "الشبكة/الإشارة غير مطابقة"));
   if ("cell".equals(net) || "poor".equals(sig) || missingSignal) highUncertainty = true;
  }
  if (pool.size() < 10) {
   notes.add(Lang.pick("sparse baseline (" + pool.size() + ")", "خط أساس محدود (" + pool.size() + ")"));
   highUncertainty = true;
  }
  if (quantMargin >= 1.5) {
   notes.add(String.format(Locale.US, Lang.pick("quantization ±%.1f%%/h", "دقة القياس ±%.1f%%/س"), quantMargin));
  }
  if (REGIME_SCREEN_ON.equals(regime)) {
   notes.add(Lang.pick("foreground use may explain higher drain", "الاستخدام النشط قد يفسّر الارتفاع"));
  }

  String status = STATUS_NORMAL;
  String reasonCode = "within_baseline";
  if (rawAbnormal) {
   if (highUncertainty) {
    status = STATUS_WATCH;
    reasonCode = "elevated_uncertain";
   } else {
    status = STATUS_ABNORMAL;
    reasonCode = "above_personal_baseline";
   }
  } else if (watchBand) {
   status = STATUS_WATCH;
   reasonCode = "mildly_elevated";
  }

  String conf;
  if (FALLBACK_EXACT.equals(fallbackLevel) && (!signalApplicable || targetSigMeasured)
      && pool.size() >= HIGH_CONF_SAMPLES && quantMargin <= 1.2) conf = "high";
  else if (!FALLBACK_RELAXED_NETWORK.equals(fallbackLevel) && pool.size() >= 8) conf = "medium";
  else conf = "low";

  boolean suppressed = false;
  long nextEligible = 0L;
  if (STATUS_ABNORMAL.equals(status) && tracker != null) {
   long prevTs = tracker.lastAlertTs(stratumUsed);
   if (!tracker.allowAlert(stratumUsed, target.timestamp)) {
    suppressed = true;
    nextEligible = tracker.nextEligibleTs(stratumUsed);
   } else if (prevTs == target.timestamp) {
    // Re-evaluating the same recorded incident (e.g. UI render after sample()): not self-suppressed.
    nextEligible = prevTs + COOLDOWN_MS;
   } else if (recordIncident) {
    tracker.recordAlert(stratumUsed, target.timestamp);
    nextEligible = target.timestamp + COOLDOWN_MS;
   }
  }

  String msg;
  if (STATUS_ABNORMAL.equals(status)) {
   msg = String.format(Locale.US,
    Lang.pick("Unusual %s drain: %.2f%%/h vs baseline %.2f ± %.2f (z=%.1f, %s).",
              "استنزاف %s غير معتاد: %.2f%%/س مقابل خط الأساس %.2f ± %.2f (z=%.1f، %s)."),
    regimeLabel(regime), target.rate, med, mad, robustZ,
    suppressed ? Lang.pick("cooldown", "فترة تهدئة") : Lang.pick("info only", "للمعلومات فقط"));
  } else if (STATUS_WATCH.equals(status)) {
   msg = String.format(Locale.US,
    Lang.pick("Elevated %s drain (watch): %.2f%%/h vs baseline %.2f ± %.2f.",
              "استنزاف %s مرتفع نسبيًا (مراقبة): %.2f%%/س مقابل %.2f ± %.2f."),
    regimeLabel(regime), target.rate, med, mad);
  } else {
   msg = String.format(Locale.US,
    Lang.pick("Normal %s drain: %.2f%%/h vs baseline %.2f ± %.2f.",
              "استنزاف %s طبيعي: %.2f%%/س مقابل %.2f ± %.2f."),
    regimeLabel(regime), target.rate, med, mad);
  }

  String uncNote = notes.isEmpty()
   ? Lang.pick("Informational only — no automatic action or app blame.", "للمعلومات فقط — لا إجراء تلقائي ولا لوم لتطبيق.")
   : (String.join(" • ", notes) + Lang.pick(" • info only", " • للمعلومات فقط"));

  return new Result(status, reasonCode, stratumUsed, fallbackLevel, conf,
   pool.size(), target.rate, med, mad, robustZ, excess, quantMargin,
   suppressed, nextEligible, msg, uncNote);
 }

 /** Selects strictly earlier, non-overlapping, deduplicated valid discharging intervals. */
 static List<Model.Point> selectStrictlyEarlierNonOverlapping(List<Model.Point> history, long targetStartTs) {
  if (history == null || history.isEmpty() || targetStartTs <= 0L) return Collections.emptyList();
  ArrayList<Model.Point> cand = new ArrayList<>();
  HashSet<String> seen = new HashSet<>();
  for (Model.Point p : history) {
   if (p == null || !p.isValidSample() || p.timestamp <= 0L) continue;
   if (p.durationMin < MIN_EXPOSURE_MIN) continue;
   if (p.levelStart >= 0 && p.levelEnd >= 0 && p.levelEnd > p.levelStart) continue;
   if (p.timestamp > targetStartTs) continue; // strictly earlier & ends before target starts
   String dk = p.timestamp + ":" + p.levelStart + ":" + p.levelEnd + ":" + Math.round(p.rate * 100.0);
   if (!seen.add(dk)) continue;
   cand.add(p);
  }
  cand.sort(Comparator.comparingLong(a -> a.timestamp));
  ArrayList<Model.Point> out = new ArrayList<>(cand.size());
  long prevEnd = Long.MIN_VALUE;
  for (Model.Point p : cand) {
   long start = p.timestamp - p.durationMin * 60_000L;
   if (start < prevEnd) continue; // drop overlapping interval
   out.add(p);
   prevEnd = p.timestamp;
  }
  return out;
 }

 static double median(List<Double> values) {
  if (values == null || values.isEmpty()) return -1.0;
  ArrayList<Double> sorted = new ArrayList<>(values);
  Collections.sort(sorted);
  int mid = sorted.size() / 2;
  return (sorted.size() % 2 == 1) ? sorted.get(mid) : (sorted.get(mid - 1) + sorted.get(mid)) / 2.0;
 }

 static double computeMad(List<Double> values, double med) {
  if (values == null || values.isEmpty()) return -1.0;
  ArrayList<Double> devs = new ArrayList<>(values.size());
  for (double v : values) devs.add(Math.abs(v - med));
  return median(devs);
 }

 private static List<Double> takeLatest(List<Double> vals, int max) {
  if (vals.size() <= max) return vals;
  return new ArrayList<>(vals.subList(vals.size() - max, vals.size()));
 }

 private static Result excluded(String code, double actual, String msg) {
  return new Result(STATUS_EXCLUDED, code, "none", FALLBACK_NONE, "insufficient",
   0, actual, -1, -1, 0, 0, -1, false, 0L, msg,
   Lang.pick("Excluded from anomaly detection.", "مستبعد من رصد الشذوذ."));
 }

 static String regimeLabel(String regime) {
  if (REGIME_OVERNIGHT.equals(regime)) return Lang.pick("overnight", "الليل");
  if (REGIME_SCREEN_OFF.equals(regime)) return Lang.pick("screen-off", "الشاشة مغلقة");
  if (REGIME_SCREEN_ON.equals(regime)) return Lang.pick("screen-on", "الشاشة مفتوحة");
  if (REGIME_MIXED.equals(regime)) return Lang.pick("mixed", "مختلط");
  return Lang.pick("unknown", "غير معروف");
 }

 static String statusLabel(String status) {
  if (STATUS_ABNORMAL.equals(status)) return Lang.pick("Unusual", "غير معتاد");
  if (STATUS_WATCH.equals(status)) return Lang.pick("Watch", "مراقبة");
  if (STATUS_NORMAL.equals(status)) return Lang.pick("Normal", "طبيعي");
  if (STATUS_EXCLUDED.equals(status)) return Lang.pick("Excluded", "مستبعد");
  return Lang.pick("Insufficient", "غير كافٍ");
 }
}
