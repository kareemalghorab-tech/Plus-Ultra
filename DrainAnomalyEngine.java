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

 // --- Phase 3.5A: Repeated anomalous screen-off/background drain & verified correlation (observational only) ---

 static final String REPEAT_REPEATED = "repeated_anomalous";
 static final String REPEAT_SINGLE = "single_spike";
 static final String REPEAT_NORMAL = "normal";
 static final String REPEAT_INSUFFICIENT = "insufficient";
 static final String REPEAT_EXCLUDED = "excluded";

 static final String CTX_OVERNIGHT = "overnight_idle";
 static final String CTX_SCREEN_OFF = "screen_off_idle";
 static final String CTX_CALL = "active_call";
 static final String CTX_NAV = "active_navigation";
 static final String CTX_PLAYBACK = "active_playback";
 static final String CTX_UNKNOWN = "unknown";

 static final int MIN_REPEAT_ANOMALIES = 2;
 static final int MAX_RECENT_IDLE_CHECK = 6;
 static final int MIN_PRE_UPDATE_IDLE = 4;
 static final int MIN_POST_UPDATE_IDLE = 3;

 static final class CorrelatedEvidenceInput {
  final BatteryStatsParser.Report verifiedDelta;
  final long deltaStartWallMs;
  final long deltaEndWallMs;
  final long snapshotWallMs;
  final long nowWallMs;
  final long maxEvidenceAgeMs;
  final boolean activeCall;
  final boolean activeNavigation;
  final boolean activePlayback;
  final boolean liveContextUnknown;
  final boolean chargingBoundary;
  final String trackerRejectionCode;
  final String versionTag;
  final long versionChangedAtMs;
  final Set<String> protectedPackages;

  CorrelatedEvidenceInput(BatteryStatsParser.Report verifiedDelta, long snapshotWallMs, long nowWallMs,
                          long maxEvidenceAgeMs, boolean activeCall, boolean activeNavigation,
                          boolean activePlayback, boolean chargingBoundary,
                          String versionTag, long versionChangedAtMs, Set<String> protectedPackages) {
   this(verifiedDelta, 0L, snapshotWallMs, snapshotWallMs, nowWallMs, maxEvidenceAgeMs,
    activeCall, activeNavigation, activePlayback, false, chargingBoundary, "",
    versionTag, versionChangedAtMs, protectedPackages);
  }

  CorrelatedEvidenceInput(BatteryStatsParser.Report verifiedDelta, long deltaStartWallMs, long deltaEndWallMs,
                          long snapshotWallMs, long nowWallMs, long maxEvidenceAgeMs,
                          boolean activeCall, boolean activeNavigation, boolean activePlayback,
                          boolean liveContextUnknown, boolean chargingBoundary, String trackerRejectionCode,
                          String versionTag, long versionChangedAtMs, Set<String> protectedPackages) {
   this.verifiedDelta = verifiedDelta;
   this.deltaStartWallMs = deltaStartWallMs;
   this.deltaEndWallMs = deltaEndWallMs;
   this.snapshotWallMs = snapshotWallMs;
   this.nowWallMs = nowWallMs;
   this.maxEvidenceAgeMs = maxEvidenceAgeMs > 0L ? maxEvidenceAgeMs : EvidenceValidator.MAX_EVIDENCE_AGE_MS;
   this.activeCall = activeCall;
   this.activeNavigation = activeNavigation;
   this.activePlayback = activePlayback;
   this.liveContextUnknown = liveContextUnknown;
   this.chargingBoundary = chargingBoundary;
   this.trackerRejectionCode = trackerRejectionCode == null ? "" : trackerRejectionCode;
   this.versionTag = versionTag == null ? "" : versionTag.trim();
   this.versionChangedAtMs = versionChangedAtMs;
   this.protectedPackages = protectedPackages == null ? Collections.emptySet() : protectedPackages;
  }
 }

 static final class RepeatedDrainFinding {
  final String status;                 // repeated_anomalous / single_spike / normal / insufficient / excluded
  final String contextType;            // overnight_idle / screen_off_idle / active_call / active_navigation / active_playback / unknown
  final int anomalousCount;
  final int evaluatedCount;
  final double baselineMedianPctHr;    // -1 if insufficient
  final double latestExcessPctHr;      // 0 if insufficient
  final String confidence;             // high / medium / low / insufficient
  final boolean postUpdateRegressionSuspected;
  final String versionBoundaryNote;
  final boolean correlationAvailable;
  final String correlationReason;
  final List<String> correlatedSignals;
  final List<String> correlatedSingleAppCandidates;
  final int excludedUnsafeCount;
  final String message;
  final String uncertaintyNote;

  RepeatedDrainFinding(String status, String contextType, int anomalousCount, int evaluatedCount,
                       double baselineMedianPctHr, double latestExcessPctHr, String confidence,
                       boolean postUpdateRegressionSuspected, String versionBoundaryNote,
                       boolean correlationAvailable, String correlationReason,
                       List<String> correlatedSignals, List<String> correlatedSingleAppCandidates,
                       int excludedUnsafeCount, String message, String uncertaintyNote) {
   this.status = status;
   this.contextType = contextType;
   this.anomalousCount = anomalousCount;
   this.evaluatedCount = evaluatedCount;
   this.baselineMedianPctHr = baselineMedianPctHr;
   this.latestExcessPctHr = latestExcessPctHr;
   this.confidence = confidence;
   this.postUpdateRegressionSuspected = postUpdateRegressionSuspected;
   this.versionBoundaryNote = versionBoundaryNote == null ? "" : versionBoundaryNote;
   this.correlationAvailable = correlationAvailable;
   this.correlationReason = correlationReason == null ? "" : correlationReason;
   this.correlatedSignals = correlatedSignals == null ? Collections.emptyList() : Collections.unmodifiableList(correlatedSignals);
   this.correlatedSingleAppCandidates = correlatedSingleAppCandidates == null ? Collections.emptyList() : Collections.unmodifiableList(correlatedSingleAppCandidates);
   this.excludedUnsafeCount = excludedUnsafeCount;
   this.message = message == null ? "" : message;
   this.uncertaintyNote = uncertaintyNote == null ? "" : uncertaintyNote;
  }
 }

 /** Pure-Java helper constructing CorrelatedEvidenceInput from an atomic EvidenceValidator.CorrelationSnapshot. */
 static CorrelatedEvidenceInput buildInputFromSnapshot(EvidenceValidator.CorrelationSnapshot snap,
                                                       long nowWallMs, long maxAgeMs,
                                                       boolean activeCall, boolean activeNav,
                                                       boolean activePlayback, boolean liveContextUnknown,
                                                       String plusUltraVersionLabel, long versionChangedAtMs,
                                                       Set<String> protectedPackages) {
  if (snap == null) {
   return new CorrelatedEvidenceInput(null, 0L, 0L, 0L, nowWallMs, maxAgeMs,
    activeCall, activeNav, activePlayback, liveContextUnknown, false, "no_diff",
    plusUltraVersionLabel, versionChangedAtMs, protectedPackages);
  }
  return new CorrelatedEvidenceInput(snap.verifiedDelta, snap.deltaStartWallMs, snap.deltaEndWallMs,
   snap.deltaEndWallMs, nowWallMs, maxAgeMs,
   activeCall, activeNav, activePlayback, liveContextUnknown, snap.chargingBoundary, snap.rejectionCode,
   plusUltraVersionLabel, versionChangedAtMs, protectedPackages);
 }

 private static boolean intervalsOverlap(long s1, long e1, long s2, long e2) {
  return s1 > 0L && e1 > s1 && s2 > 0L && e2 > s2 && e1 > s2 && s1 < e2;
 }

 /**
  * Detects repeated anomalous screen-off/overnight drain strictly against earlier
  * non-overlapping comparable personal history (zero future leakage), correlates only
  * temporally overlapping verified single-app per-UID metrics, never ascribes historical
  * sessions from current live audio state, and checks Plus Ultra-only update boundaries.
  * Strictly observational — never triggers enforcement or blames shared/system/protected UIDs.
  */
 static RepeatedDrainFinding detectRepeatedScreenOffDrain(List<Model.Point> rows, long nowWallMs,
                                                          CorrelatedEvidenceInput ctx) {
  long cutoff = nowWallMs > 0L ? nowWallMs : Long.MAX_VALUE;
  List<Model.Point> clean = selectStrictlyEarlierNonOverlapping(rows, cutoff);
  ArrayList<Model.Point> idle = new ArrayList<>();
  for (Model.Point p : clean) {
   String reg = classifyRegime(p);
   if (REGIME_OVERNIGHT.equals(reg) || REGIME_SCREEN_OFF.equals(reg)) {
    idle.add(p);
   }
  }
  long liveGuardWindowStart = nowWallMs > 0L ? (nowWallMs - 15 * 60_000L) : 0L;
  boolean liveActive = ctx != null && (ctx.activeCall || ctx.activeNavigation || ctx.activePlayback);
  boolean liveUnknown = ctx != null && ctx.liveContextUnknown;

  if (idle.isEmpty()) {
   String cType = CTX_UNKNOWN;
   String status = REPEAT_INSUFFICIENT;
   String corrReason = "no_idle_history";
   String msg = Lang.pick("Insufficient pure screen-off/overnight history for repeated drain analysis.",
                          "تاريخ إغلاق الشاشة/الليل الصافي غير كافٍ لتحليل الاستنزاف المتكرر.");
   if (liveActive) {
    cType = ctx.activeCall ? CTX_CALL : (ctx.activeNavigation ? CTX_NAV : CTX_PLAYBACK);
    status = REPEAT_EXCLUDED;
    corrReason = "active_context";
    msg = ctx.activeCall
     ? Lang.pick("Active call right now — skipped live idle attribution.", "مكالمة نشطة الآن — تم تخطي نسبة الخمول.")
     : (ctx.activeNavigation
        ? Lang.pick("Active/manual navigation guard — skipped live idle attribution.", "حارس ملاحة نشط/يدوي — تم تخطي نسبة الخمول.")
        : Lang.pick("Active media playback right now — skipped live idle attribution.", "تشغيل وسائط نشط الآن — تم تخطي نسبة الخمول."));
   }
   return new RepeatedDrainFinding(status, cType, 0, 0, -1, 0, "insufficient",
    false, "", false, corrReason, Collections.emptyList(), Collections.emptyList(), 0,
    msg, Lang.pick("Mixed/screen-on intervals are excluded from idle comparisons.", "تُستبعد الفترات المختلطة/المفتوحة من مقارنات الخمول."));
  }

  int startIdx = Math.max(0, idle.size() - MAX_RECENT_IDLE_CHECK);
  int anom = 0;
  int evalCnt = 0;
  double lastMed = -1.0;
  double lastExcess = 0.0;
  String lastRegime = classifyRegime(idle.get(idle.size() - 1));
  String bestConf = "insufficient";
  ArrayList<long[]> anomWindows = new ArrayList<>();
  for (int i = startIdx; i < idle.size(); i++) {
   Model.Point target = idle.get(i);
   // STRICT ZERO FUTURE LEAKAGE: evaluate against strictly earlier idle intervals only.
   List<Model.Point> prior = i > 0 ? idle.subList(0, i) : Collections.emptyList();
   Result r = evaluate(target, prior);
   if (STATUS_INSUFFICIENT.equals(r.status) || STATUS_EXCLUDED.equals(r.status)) continue;
   evalCnt++;
   lastMed = r.baselineMedian;
   lastExcess = r.excessPctHr;
   lastRegime = classifyRegime(target);
   bestConf = r.confidence;
   if (STATUS_ABNORMAL.equals(r.status)) {
    anom++;
    anomWindows.add(new long[]{target.timestamp - target.durationMin * 60_000L, target.timestamp});
   }
  }

  String ctxType = REGIME_OVERNIGHT.equals(lastRegime) ? CTX_OVERNIGHT
   : (REGIME_SCREEN_OFF.equals(lastRegime) ? CTX_SCREEN_OFF : CTX_UNKNOWN);
  long latestIdleEnd = idle.get(idle.size() - 1).timestamp;
  boolean latestOverlapsLive = liveGuardWindowStart > 0L && latestIdleEnd >= liveGuardWindowStart;
  // NEVER ascribe old historical intervals from current live audio state!
  if (liveActive && latestOverlapsLive) {
   ctxType = ctx.activeCall ? CTX_CALL : (ctx.activeNavigation ? CTX_NAV : CTX_PLAYBACK);
  }
  String status = evalCnt == 0 ? REPEAT_INSUFFICIENT
   : (anom >= MIN_REPEAT_ANOMALIES ? REPEAT_REPEATED : (anom == 1 ? REPEAT_SINGLE : REPEAT_NORMAL));
  if (liveActive && latestOverlapsLive && anom == 1) {
   status = REPEAT_EXCLUDED;
  }

  // Post-update regression check ONLY for Plus Ultra itself with an actual recorded upgrade boundary.
  boolean postReg = false;
  String verNote = "";
  if (ctx != null && !ctx.versionTag.isEmpty() && ctx.versionChangedAtMs > 0L) {
   double preW = 0, postW = 0;
   long preM = 0, postM = 0;
   int preN = 0, postN = 0;
   for (Model.Point p : idle) {
    long pStart = p.timestamp - p.durationMin * 60_000L;
    if (pStart < ctx.versionChangedAtMs && p.timestamp > ctx.versionChangedAtMs) continue;
    if (p.timestamp <= ctx.versionChangedAtMs) { preW += p.rate * p.durationMin; preM += p.durationMin; preN++; }
    else { postW += p.rate * p.durationMin; postM += p.durationMin; postN++; }
   }
   if (preN >= MIN_PRE_UPDATE_IDLE && postN >= MIN_POST_UPDATE_IDLE && preM >= 120L && postM >= 90L) {
    double preRate = preW / preM;
    double postRate = postW / postM;
    double qMargin = 60.0 / Math.max(1L, Math.min(preM, postM) / Math.max(1, Math.min(preN, postN)));
    double diff = postRate - preRate;
    if (diff >= Math.max(0.8, qMargin * 1.1) && (preRate <= 0.1 || postRate / preRate >= 1.4)) {
     postReg = true;
     verNote = String.format(Locale.US,
      Lang.pick("Possible regression after Plus Ultra update (%s; self-update only, not other apps): %.2f vs %.2f pp/h (pre n=%d, post n=%d).",
                "اشتباه تراجع بعد تحديث Plus Ultra فقط (%s؛ لا يشمل تحديثات التطبيقات الأخرى): %.2f مقابل %.2f نقطة/س (قبل n=%d، بعد n=%d)."),
      ctx.versionTag, postRate, preRate, preN, postN);
    } else {
     verNote = String.format(Locale.US,
      Lang.pick("No idle regression after Plus Ultra update (%s; self-update only): pre %.2f, post %.2f pp/h.",
                "لا يوجد تراجع خمول بعد تحديث Plus Ultra فقط (%s): قبل %.2f، بعد %.2f نقطة/س."),
      ctx.versionTag, preRate, postRate);
    }
   } else {
    verNote = String.format(Locale.US,
     Lang.pick("Plus Ultra self-update check insufficient (%s; not other apps: pre n=%d/%d, post n=%d/%d).",
               "فحص تحديث Plus Ultra فقط غير كافٍ (%s؛ لا يشمل التطبيقات الأخرى: قبل n=%d/%d، بعد n=%d/%d)."),
     ctx.versionTag, preN, MIN_PRE_UPDATE_IDLE, postN, MIN_POST_UPDATE_IDLE);
   }
  }

  // Verified, temporally overlapping per-UID correlation (never blames shared/system/protected/invalid/unrelated data).
  boolean corrAvail = false;
  String corrReason = (ctx != null && !ctx.trackerRejectionCode.isEmpty()) ? ctx.trackerRejectionCode : "no_verified_delta";
  LinkedHashSet<String> signals = new LinkedHashSet<>();
  ArrayList<String> candidates = new ArrayList<>();
  int excludedUnsafe = 0;

  if (ctx != null && ctx.verifiedDelta != null && ctx.verifiedDelta.hasData()) {
   BatteryStatsParser.Report d = ctx.verifiedDelta;
   boolean deltaTouchesLive = liveGuardWindowStart > 0L && ctx.deltaEndWallMs >= liveGuardWindowStart;
   if (ctx.chargingBoundary) corrReason = "charging_boundary";
   else if (d.truncated) corrReason = "truncated";
   else if (!d.deltaVerified || !EvidenceValidator.hasVerifiedEpoch(d)) corrReason = "unverified_or_reset";
   else if (d.timeOnBatteryMs <= 0) corrReason = "invalid_window";
   else if (ctx.snapshotWallMs > 0L && ctx.nowWallMs > 0L
            && IntervalEngine.isSnapshotStale(ctx.snapshotWallMs, ctx.nowWallMs, ctx.maxEvidenceAgeMs)) {
    corrReason = "stale_snapshot";
   } else if (liveActive && deltaTouchesLive) {
    corrReason = "active_context";
   } else if (liveUnknown && deltaTouchesLive) {
    corrReason = "unknown_live_context";
   } else {
    boolean hasDeltaSpan = ctx.deltaStartWallMs > 0L && ctx.deltaEndWallMs > ctx.deltaStartWallMs;
    boolean overlapsAnomaly = false;
    if (!anomWindows.isEmpty()) {
     if (!hasDeltaSpan) {
      corrReason = "missing_delta_window";
     } else {
      for (long[] aw : anomWindows) {
       if (intervalsOverlap(ctx.deltaStartWallMs, ctx.deltaEndWallMs, aw[0], aw[1])) {
        overlapsAnomaly = true;
        break;
       }
      }
      if (!overlapsAnomaly) corrReason = "temporally_unrelated";
     }
    } else if (hasDeltaSpan) {
     // No anomalous idle interval to attribute -> allow general correlation only when explicitly overlapping latest idle
     Model.Point lastIdle = idle.get(idle.size() - 1);
     long liStart = lastIdle.timestamp - lastIdle.durationMin * 60_000L;
     if (intervalsOverlap(ctx.deltaStartWallMs, ctx.deltaEndWallMs, liStart, lastIdle.timestamp)) {
      overlapsAnomaly = true;
     } else {
      corrReason = "temporally_unrelated";
     }
    } else {
     corrReason = "missing_delta_window";
    }

    if (overlapsAnomaly) {
     corrAvail = true;
     corrReason = "ok";
     double winHrs = d.timeOnBatteryMs / 3_600_000.0;
     for (BatteryStatsParser.AppDrain ad : d.topApps) {
      if (ad == null) continue;
      boolean unsafeOwner = ad.sharedUid || ad.isSystemUid || !ad.restrictable
       || ad.uidKind != UidResolver.KIND_APP
       || ad.attributionScore < EvidenceValidator.MIN_AUTO_ATTRIBUTION
       || AppPolicy.isCoreSystemProtected(ad.label)
       || ctx.protectedPackages.contains(ad.label);
      if (unsafeOwner) { excludedUnsafe++; continue; }

      boolean hasWl = BatteryStatsParser.isMetricUsable(ad.wakelockState) && ad.wakelockMs >= 5 * 60_000L;
      boolean hasAlarm = BatteryStatsParser.isMetricUsable(ad.alarmState) && ad.alarmWakeups >= 10;
      boolean hasJob = BatteryStatsParser.isMetricUsable(ad.jobState) && ad.jobCount >= 10;
      boolean hasEnergy = BatteryStatsParser.isMetricUsable(ad.energyState) && ad.mah >= 5.0 && (ad.mah / Math.max(0.25, winHrs)) >= 2.0;

      if (hasWl) signals.add("wakelock");
      if (hasAlarm) signals.add("alarm");
      if (hasJob) signals.add("job");
      if (hasEnergy) signals.add("energy");
      if ((hasWl || hasAlarm || hasJob || hasEnergy) && candidates.size() < 5) {
       candidates.add(ad.label);
      }
     }
    }
   }
  }

  String msg;
  if (REPEAT_EXCLUDED.equals(status)) {
   msg = String.format(Locale.US,
    Lang.pick("Recent interval overlapped active %s — excluded from idle anomaly attribution.",
              "الفترة الأخيرة تداخلت مع %s — استُبعدت من نسبة شذوذ الخمول."),
    ctxTypeLabel(ctxType));
  } else if (REPEAT_REPEATED.equals(status)) {
   msg = String.format(Locale.US,
    Lang.pick("Repeated anomalous %s drain: %d/%d recent intervals above baseline (latest %+.2f pp/h vs %.2f).",
              "استنزاف %s غير معتاد متكرر: %d/%d فترات أخيرة فوق خط الأساس (الأخيرة %+.2f نقطة/س مقابل %.2f)."),
    ctxTypeLabel(ctxType), anom, evalCnt, lastExcess, lastMed);
  } else if (REPEAT_SINGLE.equals(status)) {
   msg = String.format(Locale.US,
    Lang.pick("Single elevated %s interval (%d/%d evaluated); monitoring before flagging pattern.",
              "ارتفاع مفرد في %s (%d/%d مُقيّمة)؛ جارٍ المراقبة قبل اعتبارها نمطًا."),
    ctxTypeLabel(ctxType), anom, evalCnt);
  } else if (REPEAT_NORMAL.equals(status)) {
   msg = String.format(Locale.US,
    Lang.pick("No repeated anomalous %s drain across %d comparable intervals.",
              "لا يوجد استنزاف %s غير معتاد متكرر عبر %d فترة مقارنة."),
    ctxTypeLabel(ctxType), evalCnt);
  } else {
   msg = Lang.pick("Insufficient comparable idle intervals to detect repeated anomalies.",
                   "فترات الخمول المقارنة غير كافية لرصد شذوذ متكرر.");
  }

  String uncNote = Lang.pick(
   "Observational only — no enforcement, no causal claim; live audio state never relabels older history.",
   "للمراقبة فقط — بدون تقييد أو ادعاء سببية؛ حالة الصوت الحالية لا تغيّر تصنيف الفترات القديمة.");
  return new RepeatedDrainFinding(status, ctxType, anom, evalCnt, lastMed, lastExcess, bestConf,
   postReg, verNote, corrAvail, corrReason, new ArrayList<>(signals), candidates, excludedUnsafe, msg, uncNote);
 }

 static String ctxTypeLabel(String ctxType) {
  if (CTX_OVERNIGHT.equals(ctxType)) return Lang.pick("overnight idle", "خمول الليل");
  if (CTX_SCREEN_OFF.equals(ctxType)) return Lang.pick("screen-off idle", "خمول الشاشة المغلقة");
  if (CTX_CALL.equals(ctxType)) return Lang.pick("active call", "مكالمة نشطة");
  if (CTX_NAV.equals(ctxType)) return Lang.pick("active navigation", "ملاحة نشطة");
  if (CTX_PLAYBACK.equals(ctxType)) return Lang.pick("active playback", "تشغيل وسائط");
  return Lang.pick("unknown", "غير معروف");
 }
}
