package eg.kareem.pulse;

import java.util.*;

/**
 * Deterministic pure-Java regression suite for Phase 3C (runs in EN & AR via bash test.sh).
 * Covers:
 *  - Overnight / screen-off / screen-on / mixed stratification & fallback ladder
 *  - Strictly earlier non-overlapping history (zero leakage from future or overlapping rows)
 *  - Duplicate & overlapping interval deduplication
 *  - Genuine spike detection with Median/MAD/robustZ/excess
 *  - Ordinary legitimate foreground screen-on use (no false positive)
 *  - Poor signal normalization (exact match vs unmatched signal downgrade)
 *  - Battery quantization (1% step margin) & short exposure guard
 *  - Charging / level rise / invalid / missing duration / clock-change exclusions
 *  - Missing / sparse data (< 6 comparable samples)
 *  - Gradual concept drift adaptation
 *  - Repeated incident 6h cooldown suppression
 *  - LocalMl & ScreenOffOptimizer informational-only integrations
 *  - ForecastEngine & BatteryBudget explicit estimated-band labels
 *  - EN/AR bilingual output checks
 */
public class Phase3CTest {
 private static int passed = 0;

 private static void ok(boolean cond, String msg) {
  if (!cond) throw new AssertionError("FAIL: " + msg);
  passed++;
 }

 private static Model.Point pt(long endTs, int hour, int scr, double frac, int mixed,
                               int net, int wifiRssi, int cellLevel, int durMin,
                               int lvlStart, int lvlEnd, double rate) {
  return new Model.Point(endTs, hour, 0, 0, scr, 30.0, rate, rate, durMin,
   lvlStart, lvlEnd, -1, net, 0, frac, 4000, 3000000L, wifiRssi, cellLevel, mixed, -1);
 }

 private static List<Model.Point> overnightWifiHistory(int n, long baseEndTs, double[] rates) {
  List<Model.Point> list = new ArrayList<>();
  for (int i = 0; i < n; i++) {
   double r = rates[i % rates.length];
   list.add(pt(baseEndTs + i * 2L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 79, r));
  }
  return list;
 }

 public static void main(String[] args) {
  testOvernightSpikeAndRobustStats();
  testZeroLeakageFutureAndOverlapExcluded();
  testDuplicateAndOverlappingHistoryDeduped();
  testLegitimateForegroundUseNoFalsePositive();
  testPoorSignalExactVsUnmatchedFallback();
  testBatteryQuantizationAndShortExposure();
  testChargingInvalidClockAndMixedExclusions();
  testSparseAndMissingData();
  testGradualDriftAdaptation();
  testCooldownSuppressionForRepeatedIncidents();
  testSignalIsolationAndRangeValidation();
  testMissingSignalNeverClaimsExactOrHigh();
  testIntegrationsAndEstimatedBandLabels();
  testBilingualOutputs();
  System.out.println("Phase3CTest OK (" + passed + " checks)");
 }

 private static void testOvernightSpikeAndRobustStats() {
  long base = 1_735_000_000_000L;
  double[] normal = {0.5, 0.6, 0.55, 0.65, 0.6, 0.5, 0.7, 0.55, 0.6, 0.65, 0.58, 0.62};
  List<Model.Point> hist = overnightWifiHistory(12, base, normal);

  long tEnd = base + 30L * 3_600_000L;
  Model.Point normalTarget = pt(tEnd, 3, 0, 0.0, 0, 1, -58, -1, 60, 80, 79, 0.65);
  DrainAnomalyEngine.Result rn = DrainAnomalyEngine.evaluate(normalTarget, hist);
  ok(DrainAnomalyEngine.STATUS_NORMAL.equals(rn.status), "normal overnight drain stays normal");
  ok(DrainAnomalyEngine.FALLBACK_EXACT.equals(rn.fallbackLevel) && rn.comparableCount == 12, "exact stratum with n=12");
  ok("high".equals(rn.confidence), "exact n=12 60m interval rated high confidence");

  Model.Point spike = pt(tEnd, 3, 0, 0.0, 0, 1, -58, -1, 60, 80, 76, 3.8);
  DrainAnomalyEngine.Result rs = DrainAnomalyEngine.evaluate(spike, hist);
  ok(DrainAnomalyEngine.STATUS_ABNORMAL.equals(rs.status) && rs.isFlagged(), "overnight 3.8%/h spike vs 0.6%/h median flagged abnormal");
  ok(Math.abs(rs.baselineMedian - 0.6) < 0.05 && rs.excessPctHr > 3.0 && rs.robustZ >= 3.5, "median/excess/robustZ exact");
  ok(rs.uncertaintyNote.toLowerCase(Locale.US).contains("info") || rs.uncertaintyNote.contains("للمعلومات فقط"), "explicit informational-only caveat");
 }

 private static void testZeroLeakageFutureAndOverlapExcluded() {
  long base = 1_735_000_000_000L;
  double[] normal = {0.6, 0.6, 0.6, 0.6, 0.6, 0.6, 0.6, 0.6, 0.6, 0.6};
  List<Model.Point> hist = overnightWifiHistory(10, base, normal);
  long tEnd = base + 25L * 3_600_000L; // target window: [tEnd - 60m, tEnd]
  // Inject future samples & overlapping sample with extreme values (20%/h) that would inflate median/MAD if leaked!
  hist.add(pt(tEnd + 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 60, 20.0)); // future
  hist.add(pt(tEnd - 15 * 60_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 60, 20.0)); // overlaps target start!

  Model.Point spike = pt(tEnd, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 76, 3.5);
  DrainAnomalyEngine.Result res = DrainAnomalyEngine.evaluate(spike, hist);
  ok(res.comparableCount == 10 && Math.abs(res.baselineMedian - 0.6) < 0.01,
   "future and overlapping samples excluded from baseline (n=" + res.comparableCount + ")");
  ok(DrainAnomalyEngine.STATUS_ABNORMAL.equals(res.status), "leakage cannot mask genuine spike");
 }

 private static void testDuplicateAndOverlappingHistoryDeduped() {
  long base = 1_735_000_000_000L;
  List<Model.Point> hist = new ArrayList<>();
  // Only 3 distinct intervals duplicated 4 times each (would falsely pass n>=6 without dedup!)
  for (int i = 0; i < 3; i++) {
   long ts = base + i * 2L * 3_600_000L;
   for (int d = 0; d < 4; d++) {
    hist.add(pt(ts, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 79, 0.6));
   }
  }
  // Add an overlapping interval (ends 30m after interval 0 ended, with 60m duration -> overlaps!)
  hist.add(pt(base + 30 * 60_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 79, 0.7));

  Model.Point target = pt(base + 20L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 77, 3.0);
  DrainAnomalyEngine.Result res = DrainAnomalyEngine.evaluate(target, hist);
  ok(DrainAnomalyEngine.STATUS_INSUFFICIENT.equals(res.status) && res.comparableCount == 3,
   "duplicate & overlapping intervals deduped honestly to n=3 (got " + res.comparableCount + ")");
 }

 private static void testLegitimateForegroundUseNoFalsePositive() {
  long base = 1_735_000_000_000L;
  List<Model.Point> hist = new ArrayList<>();
  // Personal screen-on baseline around 8.5–10.5%/h (normal active use / gaming / nav)
  double[] fgRates = {8.5, 9.0, 9.2, 8.8, 10.0, 9.5, 9.8, 8.7, 9.1, 10.4, 9.3, 9.6};
  for (int i = 0; i < fgRates.length; i++) {
   hist.add(pt(base + i * 2L * 3_600_000L, 14, 1, 0.95, 0, 1, -60, -1, 60, 80, 71, fgRates[i]));
  }
  Model.Point activeTarget = pt(base + 30L * 3_600_000L, 15, 1, 0.95, 0, 1, -60, -1, 60, 80, 68, 11.8);
  DrainAnomalyEngine.Result res = DrainAnomalyEngine.evaluate(activeTarget, hist);
  ok(!DrainAnomalyEngine.STATUS_ABNORMAL.equals(res.status),
   "ordinary elevated screen-on foreground use not falsely flagged abnormal");
  ok(res.uncertaintyNote.contains("foreground") || res.uncertaintyNote.contains("النشط"),
   "foreground caveat included in uncertainty note");
 }

 private static void testPoorSignalExactVsUnmatchedFallback() {
  long base = 1_735_000_000_000L;
  List<Model.Point> hist = new ArrayList<>();
  // Exact poor-signal cellular baseline around 2.8–3.2%/h
  for (int i = 0; i < 12; i++) {
   hist.add(pt(base + i * 2L * 3_600_000L, 12, 0, 0.0, 0, 2, Integer.MIN_VALUE, 1, 60, 80, 77, 2.8 + (i % 3) * 0.2));
  }
  Model.Point poorCellTarget = pt(base + 30L * 3_600_000L, 12, 0, 0.0, 0, 2, Integer.MIN_VALUE, 1, 60, 80, 77, 3.1);
  DrainAnomalyEngine.Result exact = DrainAnomalyEngine.evaluate(poorCellTarget, hist);
  ok(DrainAnomalyEngine.FALLBACK_EXACT.equals(exact.fallbackLevel) && DrainAnomalyEngine.STATUS_NORMAL.equals(exact.status),
   "poor-signal cellular drain normalized against matching poor-signal history");

  // Now suppose history ONLY has strong-signal cellular (normal signal, 1.0%/h) and target has POOR signal (3.0%/h)
  List<Model.Point> strongHist = new ArrayList<>();
  for (int i = 0; i < 12; i++) {
   strongHist.add(pt(base + i * 2L * 3_600_000L, 12, 0, 0.0, 0, 2, Integer.MIN_VALUE, 4, 60, 80, 79, 1.0));
  }
  DrainAnomalyEngine.Result unmatched = DrainAnomalyEngine.evaluate(poorCellTarget, strongHist);
  ok(DrainAnomalyEngine.FALLBACK_RELAXED_SIGNAL.equals(unmatched.fallbackLevel), "falls back to relaxed_signal");
  ok(!DrainAnomalyEngine.STATUS_ABNORMAL.equals(unmatched.status),
   "poor-signal spike downgraded to watch (not abnormal) when baseline signal unmatched");
  ok(unmatched.uncertaintyNote.contains("signal unmatched") || unmatched.uncertaintyNote.contains("الإشارة غير مطابقة"),
   "discloses unmatched signal uncertainty");
 }

 private static void testBatteryQuantizationAndShortExposure() {
  long base = 1_735_000_000_000L;
  double[] normal = {0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5};
  List<Model.Point> hist = overnightWifiHistory(12, base, normal);

  // 15-min interval -> short_exposure guard
  Model.Point shortPt = pt(base + 30L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 15, 80, 79, 4.0);
  DrainAnomalyEngine.Result rs = DrainAnomalyEngine.evaluate(shortPt, hist);
  ok(DrainAnomalyEngine.STATUS_INSUFFICIENT.equals(rs.status) && "short_exposure".equals(rs.reasonCode),
   "short 15m interval skipped by exposure guard");

  // 30-min interval with a SINGLE 1% step = 2.0%/h -> quantMargin = 2.0%/h -> must NOT flag abnormal!
  Model.Point oneStep = pt(base + 30L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 30, 80, 79, 2.0);
  DrainAnomalyEngine.Result rq = DrainAnomalyEngine.evaluate(oneStep, hist);
  ok(!DrainAnomalyEngine.STATUS_ABNORMAL.equals(rq.status) && Math.abs(rq.quantMarginPctHr - 2.0) < 0.01,
   "single 1% battery step over 30m protected by quantization margin");
 }

 private static void testChargingInvalidClockAndMixedExclusions() {
  long base = 1_735_000_000_000L;
  List<Model.Point> hist = overnightWifiHistory(12, base, new double[]{0.6});

  // Charging / level rise
  Model.Point chg = pt(base + 30L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 70, 75, 0.0);
  ok(DrainAnomalyEngine.STATUS_EXCLUDED.equals(DrainAnomalyEngine.evaluate(chg, hist).status), "level rise excluded");

  // Missing duration
  Model.Point noDur = pt(base + 30L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 0, 80, 79, 1.0);
  ok(DrainAnomalyEngine.STATUS_EXCLUDED.equals(DrainAnomalyEngine.evaluate(noDur, hist).status), "zero duration excluded");

  // Zero/negative clock timestamp
  Model.Point badTs = pt(0L, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 79, 1.0);
  ok(DrainAnomalyEngine.STATUS_EXCLUDED.equals(DrainAnomalyEngine.evaluate(badTs, hist).status), "missing timestamp excluded");

  // Mixed interval MUST NOT compare against pure overnight screen-off history
  Model.Point mixed = pt(base + 30L * 3_600_000L, 3, -1, 0.5, 1, 1, -60, -1, 60, 80, 76, 4.0);
  DrainAnomalyEngine.Result rm = DrainAnomalyEngine.evaluate(mixed, hist);
  ok(DrainAnomalyEngine.STATUS_INSUFFICIENT.equals(rm.status) && "mixed_insufficient".equals(rm.reasonCode),
   "mixed interval never compared against pure screen-off history");
 }

 private static void testSparseAndMissingData() {
  long base = 1_735_000_000_000L;
  List<Model.Point> sparse = overnightWifiHistory(4, base, new double[]{0.5, 0.6});
  Model.Point spike = pt(base + 20L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 75, 5.0);
  ok(DrainAnomalyEngine.STATUS_INSUFFICIENT.equals(DrainAnomalyEngine.evaluate(spike, null).status), "null history insufficient");
  DrainAnomalyEngine.Result res = DrainAnomalyEngine.evaluate(spike, sparse);
  ok(DrainAnomalyEngine.STATUS_INSUFFICIENT.equals(res.status) && res.comparableCount == 4, "sparse n=4 returns insufficient");
 }

 private static void testGradualDriftAdaptation() {
  long base = 1_735_000_000_000L;
  // 20 old rows at 0.5%/h, then 60 newer rows at 1.4%/h (e.g. battery aging / new routine)
  List<Model.Point> hist = new ArrayList<>();
  for (int i = 0; i < 20; i++) hist.add(pt(base + i * 2L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 79, 0.5));
  for (int i = 20; i < 80; i++) hist.add(pt(base + i * 2L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 79, 1.4));
  Model.Point cur = pt(base + 170L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 78, 1.5);
  DrainAnomalyEngine.Result res = DrainAnomalyEngine.evaluate(cur, hist);
  ok(DrainAnomalyEngine.STATUS_NORMAL.equals(res.status) && Math.abs(res.baselineMedian - 1.4) < 0.05,
   "bounded latest-60 history adapts cleanly to gradual drift");
 }

 private static void testCooldownSuppressionForRepeatedIncidents() {
  long base = 1_735_000_000_000L;
  List<Model.Point> hist = overnightWifiHistory(12, base, new double[]{0.5, 0.6, 0.55, 0.65, 0.6, 0.58});
  DrainAnomalyEngine.IncidentTracker tracker = new DrainAnomalyEngine.IncidentTracker();

  long t1 = base + 30L * 3_600_000L;
  Model.Point sp1 = pt(t1, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 76, 3.8);
  DrainAnomalyEngine.Result r1 = DrainAnomalyEngine.evaluate(sp1, hist, tracker, true);
  ok(r1.isFlagged() && !r1.cooldownSuppressed && r1.shouldNotify(), "first incident alerts");

  // UI render immediately after sample() (recordIncident=false, same timestamp) MUST NOT self-suppress!
  DrainAnomalyEngine.Result r1Ui = DrainAnomalyEngine.evaluate(sp1, hist, tracker, false);
  ok(r1Ui.isFlagged() && !r1Ui.cooldownSuppressed && r1Ui.shouldNotify(),
   "first incident UI re-render not suppressed as its own repeat");
  ok(r1Ui.nextAlertEligibleTs == t1 + DrainAnomalyEngine.COOLDOWN_MS,
   "UI re-render preserves nextAlertEligibleTs");

  // Duplicate recordIncident=true for same timestamp is idempotent
  DrainAnomalyEngine.Result r1Dup = DrainAnomalyEngine.evaluate(sp1, hist, tracker, true);
  ok(r1Dup.isFlagged() && !r1Dup.cooldownSuppressed && r1Dup.shouldNotify(),
   "idempotent re-evaluation of same timestamp stays unsuppressed");

  // Repeat 2h later (< 6h cooldown) -> still flagged raw, alert suppressed!
  Model.Point sp2 = pt(t1 + 2L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 76, 72, 3.9);
  DrainAnomalyEngine.Result r2 = DrainAnomalyEngine.evaluate(sp2, hist, tracker, true);
  ok(r2.isFlagged() && r2.cooldownSuppressed && !r2.shouldNotify(), "repeated incident within 6h suppressed by cooldown");
  DrainAnomalyEngine.Result r2Ui = DrainAnomalyEngine.evaluate(sp2, hist, tracker, false);
  ok(r2Ui.isFlagged() && r2Ui.cooldownSuppressed && !r2Ui.shouldNotify(), "UI render of repeat incident stays suppressed");

  // After 7h (> 6h cooldown) -> eligible again (and UI re-render not self-suppressed)
  Model.Point sp3 = pt(t1 + 7L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 72, 68, 3.9);
  DrainAnomalyEngine.Result r3 = DrainAnomalyEngine.evaluate(sp3, hist, tracker, true);
  ok(r3.isFlagged() && !r3.cooldownSuppressed && r3.shouldNotify(), "incident after 6h cooldown eligible again");
  DrainAnomalyEngine.Result r3Ui = DrainAnomalyEngine.evaluate(sp3, hist, tracker, false);
  ok(r3Ui.isFlagged() && !r3Ui.cooldownSuppressed && r3Ui.shouldNotify(), "UI render of post-cooldown incident not self-suppressed");
 }

 private static void testSignalIsolationAndRangeValidation() {
  long ts = 1_735_000_000_000L;
  // Exact 4 reviewer reproductions (netType, wifiRssi, cellLevel)
  ok("normal".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 1, -55, 0, 60, 80, 79, 0.6))),
   "(1,-55,0) wifi ignores cellLevel=0 -> normal");
  ok("poor".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 1, -92, 4, 60, 80, 79, 0.6))),
   "(1,-92,4) wifi ignores cellLevel=4 -> poor");
  ok("unknown".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 2, -55, -1, 60, 80, 79, 0.6))),
   "(2,-55,-1) cell ignores wifiRssi=-55 -> unknown");
  ok("unknown".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 0, -55, 4, 60, 80, 79, 0.6))),
   "(0,-55,4) offline ignores both radios -> unknown");

  // BatteryInfo sentinels and out-of-range values
  ok("unknown".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 1, Integer.MIN_VALUE, 3, 60, 80, 79, 0.6))),
   "wifi with MIN_VALUE RSSI -> unknown");
  ok("unknown".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 1, 0, 2, 60, 80, 79, 0.6))),
   "wifi with 0 dBm RSSI -> unknown");
  ok("unknown".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 1, -120, 2, 60, 80, 79, 0.6))),
   "wifi with -120 dBm RSSI -> unknown");
  ok("unknown".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 1, -125, 2, 60, 80, 79, 0.6))),
   "wifi with -125 dBm RSSI -> unknown");
  ok("unknown".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 2, -60, 5, 60, 80, 79, 0.6))),
   "cell with level 5 -> unknown");
  ok("unknown".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 2, -60, -2, 60, 80, 79, 0.6))),
   "cell with level -2 -> unknown");
  ok("unknown".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, -1, -55, 4, 60, 80, 79, 0.6))),
   "unknown netType ignores both radios -> unknown");

  // Valid boundary checks
  ok("poor".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 1, -82, 4, 60, 80, 79, 0.6))),
   "wifi -82 dBm boundary -> poor");
  ok("normal".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 1, -81, 0, 60, 80, 79, 0.6))),
   "wifi -81 dBm boundary -> normal");
  ok("poor".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 2, -95, 0, 60, 80, 79, 0.6))),
   "cell level 0 -> poor");
  ok("poor".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 2, -95, 1, 60, 80, 79, 0.6))),
   "cell level 1 -> poor");
  ok("normal".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 2, -95, 2, 60, 80, 79, 0.6))),
   "cell level 2 -> normal");
  ok("normal".equals(DrainAnomalyEngine.classifySignal(pt(ts, 3, 0, 0.0, 0, 2, -95, 4, 60, 80, 79, 0.6))),
   "cell level 4 -> normal");

  // Real stratum selection with cross-radio stale/garbage fields
  List<Model.Point> wifiStrongHist = new ArrayList<>();
  for (int i = 0; i < 12; i++) {
   wifiStrongHist.add(pt(ts + i * 2L * 3_600_000L, 3, 0, 0.0, 0, 1, -55, 0, 60, 80, 79, 0.6));
  }
  Model.Point wifiStrongTarget = pt(ts + 30L * 3_600_000L, 3, 0, 0.0, 0, 1, -58, 0, 60, 80, 79, 0.6);
  DrainAnomalyEngine.Result rStrong = DrainAnomalyEngine.evaluate(wifiStrongTarget, wifiStrongHist);
  ok(DrainAnomalyEngine.FALLBACK_EXACT.equals(rStrong.fallbackLevel) && "overnight/wifi/normal".equals(rStrong.stratumUsed),
   "real stratum selects overnight/wifi/normal despite cellLevel=0 (got " + rStrong.stratumUsed + ")");

  List<Model.Point> wifiPoorHist = new ArrayList<>();
  for (int i = 0; i < 12; i++) {
   wifiPoorHist.add(pt(ts + i * 2L * 3_600_000L, 3, 0, 0.0, 0, 1, -90, 4, 60, 80, 79, 1.5));
  }
  Model.Point wifiPoorTarget = pt(ts + 30L * 3_600_000L, 3, 0, 0.0, 0, 1, -92, 4, 60, 80, 79, 1.5);
  DrainAnomalyEngine.Result rPoor = DrainAnomalyEngine.evaluate(wifiPoorTarget, wifiPoorHist);
  ok(DrainAnomalyEngine.FALLBACK_EXACT.equals(rPoor.fallbackLevel) && "overnight/wifi/poor".equals(rPoor.stratumUsed),
   "real stratum selects overnight/wifi/poor despite cellLevel=4 (got " + rPoor.stratumUsed + ")");
 }

 private static void testMissingSignalNeverClaimsExactOrHigh() {
  long base = 1_735_000_000_000L;
  // 12 Wi-Fi rows with missing RSSI + target with missing RSSI must NOT match unknown-to-unknown as exact/high!
  List<Model.Point> wifiNoSig = new ArrayList<>();
  for (int i = 0; i < 12; i++) {
   wifiNoSig.add(pt(base + i * 2L * 3_600_000L, 3, 0, 0.0, 0, 1, Integer.MIN_VALUE, 4, 60, 80, 79, 0.6));
  }
  Model.Point targetNoSig = pt(base + 30L * 3_600_000L, 3, 0, 0.0, 0, 1, Integer.MIN_VALUE, 4, 60, 80, 76, 3.8);
  DrainAnomalyEngine.Result rWifi = DrainAnomalyEngine.evaluate(targetNoSig, wifiNoSig);
  ok(DrainAnomalyEngine.FALLBACK_RELAXED_SIGNAL.equals(rWifi.fallbackLevel) && "overnight/wifi".equals(rWifi.stratumUsed),
   "missing Wi-Fi signal falls back to relaxed_signal (got " + rWifi.fallbackLevel + " " + rWifi.stratumUsed + ")");
  ok(!"high".equals(rWifi.confidence), "missing Wi-Fi signal never rated high confidence");
  ok(!DrainAnomalyEngine.STATUS_ABNORMAL.equals(rWifi.status), "missing Wi-Fi signal spike downgraded to watch");
  ok(rWifi.uncertaintyNote.contains("signal missing") || rWifi.uncertaintyNote.contains("الإشارة غير متوفرة"),
   "missing Wi-Fi signal disclosed in uncertaintyNote");

  // 12 cellular rows with missing cellLevel + stale wifiRssi=-55
  List<Model.Point> cellNoSig = new ArrayList<>();
  for (int i = 0; i < 12; i++) {
   cellNoSig.add(pt(base + i * 2L * 3_600_000L, 3, 0, 0.0, 0, 2, -55, -1, 60, 80, 79, 1.0));
  }
  Model.Point cellTargetNoSig = pt(base + 30L * 3_600_000L, 3, 0, 0.0, 0, 2, -55, -1, 60, 80, 76, 4.0);
  DrainAnomalyEngine.Result rCell = DrainAnomalyEngine.evaluate(cellTargetNoSig, cellNoSig);
  ok(DrainAnomalyEngine.FALLBACK_RELAXED_SIGNAL.equals(rCell.fallbackLevel) && !"high".equals(rCell.confidence),
   "missing cellular signal never claims exact or high confidence");
  ok(rCell.uncertaintyNote.contains("signal missing") || rCell.uncertaintyNote.contains("الإشارة غير متوفرة"),
   "missing cellular signal disclosed in uncertaintyNote");

  // 12 unknown-network rows with bogus radio fields must NOT match unknown-to-unknown as exact or relaxed_signal
  List<Model.Point> unkNet = new ArrayList<>();
  for (int i = 0; i < 12; i++) {
   unkNet.add(pt(base + i * 2L * 3_600_000L, 3, 0, 0.0, 0, -1, -55, 4, 60, 80, 79, 0.8));
  }
  Model.Point unkTarget = pt(base + 30L * 3_600_000L, 3, 0, 0.0, 0, -1, -55, 4, 60, 80, 79, 0.8);
  DrainAnomalyEngine.Result rUnk = DrainAnomalyEngine.evaluate(unkTarget, unkNet);
  ok(DrainAnomalyEngine.FALLBACK_RELAXED_NETWORK.equals(rUnk.fallbackLevel) && "low".equals(rUnk.confidence),
   "unknown network falls back to relaxed_network/low (got " + rUnk.fallbackLevel + "/" + rUnk.confidence + ")");
 }

 private static void testIntegrationsAndEstimatedBandLabels() {
  long base = 1_735_000_000_000L;
  List<Model.Point> hist = overnightWifiHistory(12, base, new double[]{0.5, 0.6, 0.55, 0.65, 0.6, 0.58});
  Model.Point spike = pt(base + 30L * 3_600_000L, 3, 0, 0.0, 0, 1, -60, -1, 60, 80, 76, 3.8);

  DrainAnomalyEngine.Result mlRes = LocalMl.detectAnomaly(spike, hist);
  ok(mlRes.isFlagged(), "LocalMl.detectAnomaly(point, history) delegates cleanly");

  // ScreenOffOptimizer.stepWithBaseline MUST stay informational only (allowApply == false)
  ScreenOffOptimizer.Decision dec = ScreenOffOptimizer.stepWithBaseline(false, false, false, false, 3_600_000L, mlRes);
  ok(ScreenOffOptimizer.STAGE_DIAGNOSE.equals(dec.stage) && !dec.allowApply,
   "ScreenOffOptimizer.stepWithBaseline never triggers automatic actions");

  // Horizon bands explicitly labeled as estimates where no horizon-specific calibration exists
  LocalMl.ModelState st = new LocalMl.ModelState();
  st.tests = 20;
  st.residualSigma = 0.7;
  ForecastEngine.HorizonForecast hf = ForecastEngine.buildHorizon(80, 10, 0, 22, 20, 0, 15, 3.0, 8.0, 0.8, st, Collections.emptyList());
  String sum = ForecastEngine.compactSummary(hf, new ForecastEngine.ErrorLog());
  ok(sum.contains("est.") || sum.contains("تقديري"), "horizon bands explicitly labeled as estimates");
  ok(hf.budget.summaryAr.contains("est.") || hf.budget.summaryAr.contains("تقديري"), "BatteryBudget band explicitly labeled as estimate");
 }

 private static void testBilingualOutputs() {
  String lbl = DrainAnomalyEngine.statusLabel(DrainAnomalyEngine.STATUS_ABNORMAL);
  String reg = DrainAnomalyEngine.regimeLabel(DrainAnomalyEngine.REGIME_OVERNIGHT);
  ok(Lang.ar ? lbl.contains("معتاد") : lbl.contains("Unusual"), "localized statusLabel");
  ok(Lang.ar ? reg.contains("الليل") : reg.contains("overnight"), "localized regimeLabel");
 }
}
