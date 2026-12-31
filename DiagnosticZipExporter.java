package eg.kareem.pulse;

import android.content.*;
import android.os.Build;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

/**
 * One-button on-device Diagnostic ZIP exporter (Section 29).
 * Generates structured PulseK-Diagnostics/ archive directly on the phone via SAF.
 * Supports Privacy-Friendly (redacted app names) and Full Developer modes.
 * Never includes credentials, tokens, message contents, or personal files.
 */
class DiagnosticZipExporter {
 static final int MAX_IN_MEMORY_ZIP_BYTES = 16 * 1024 * 1024;
 private static final int STREAM_BUFFER_BYTES = 8192;

 private static final class CountingOutputStream extends FilterOutputStream {
  long count;
  CountingOutputStream(OutputStream out) { super(out); }
  public void write(int b) throws IOException { out.write(b); count++; }
  public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); count += len; }
 }

 private static final class BoundedByteArrayOutputStream extends ByteArrayOutputStream {
  private final int limit;
  BoundedByteArrayOutputStream(int limit) { this.limit = limit; }
  public synchronized void write(int b) {
   if (count + 1 > limit) throw new IllegalStateException("ZIP exceeds in-memory limit");
   super.write(b);
  }
  public synchronized void write(byte[] b, int off, int len) {
   if (len > limit - count) throw new IllegalStateException("ZIP exceeds in-memory limit");
   super.write(b, off, len);
  }
 }

 /** Pure-Java decision helper: avoid re-running dumpsys batterystats when cached data suffices. */
 static boolean shouldFetchBatteryStats(boolean needRawDump, boolean hasCachedReport, boolean hasPrivilege) {
  if (!hasPrivilege) return false;
  return needRawDump || !hasCachedReport;
 }

 /** Pure-Java helper: builds settings.json with redaction in privacy mode. */
 static String buildSettingsJson(Collection<SettingsOwnership.Entry> entries, boolean privacyRedact) {
  StringBuilder stJson = new StringBuilder("[\n");
  if (entries != null) {
   int oi = 0;
   for (SettingsOwnership.Entry e : entries) {
    if (e == null) continue;
    if (oi > 0) stJson.append(",\n");
    String key = privacyRedact ? ("setting_" + oi) : escJson(e.key);
    String orig = privacyRedact ? "redacted" : escJson(e.origValue);
    String last = privacyRedact ? "redacted" : escJson(e.lastApplied);
    stJson.append("  {\"key\":\"").append(key).append("\",\"mode\":\"").append(escJson(e.mode))
      .append("\",\"orig\":\"").append(orig).append("\",\"last\":\"").append(last)
      .append("\",\"restored\":").append(e.restored).append("}");
    oi++;
   }
  }
  stJson.append("\n]\n");
  return stJson.toString();
 }

 /** Pure-Java invariant: blocks raw/unredacted entries in privacy mode. */
 static boolean isPrivacyEntryAllowed(String entryPath) {
  if (entryPath == null) return false;
  if (entryPath.contains("/raw/") || entryPath.startsWith("raw/")) return false;
  if (entryPath.endsWith("/developer.txt") || entryPath.equals("developer.txt")) return false;
  if (entryPath.endsWith("/measurements.json") || entryPath.equals("measurements.json")) return false;
  return true;
 }

 /** Pure-Java helper: builds app_consumption.json with redaction in privacy mode. */
 static String buildAppsJson(BatteryStatsParser.Report bs, boolean privacyRedact) {
  StringBuilder appsJson = new StringBuilder("[\n");
  if (bs != null) {
   for (int i = 0; i < Math.min(20, bs.topApps.size()); i++) {
    BatteryStatsParser.AppDrain a = bs.topApps.get(i);
    if (i > 0) appsJson.append(",\n");
    String lbl = privacyRedact ? ("app_" + (i + 1)) : a.label;
    appsJson.append(String.format(Locale.US,
     "  {\"uid\":\"%s\",\"label\":\"%s\",\"mah\":%s,\"shared\":%s,\"restrictable\":%s,\"wlMin\":%.1f,\"alarms\":%d}",
     privacyRedact ? "hidden" : escJson(a.uid), escJson(lbl), a.mah > 0 ? String.format(Locale.US, "%.2f", a.mah) : "null", a.sharedUid, a.restrictable, a.wakelockMs / 60000.0, a.alarmWakeups));
   }
  }
  appsJson.append("\n]\n");
  return appsJson.toString();
 }

 /** Pure-Java helper: builds wakelocks.json with shared-safe owners, overlap flags, and redaction in privacy mode. */
 static String buildWakelocksJson(WakelockEngine.Report wl, boolean privacyRedact) {
  return buildWakelocksJson(wl, privacyRedact, "unavailable");
 }

 static String buildWakelocksJson(WakelockEngine.Report wl, boolean privacyRedact, String freshness) {
  StringBuilder wlJson = new StringBuilder();
  boolean overlap = wl != null && wl.partialOverlapPossible;
  wlJson.append(String.format(Locale.US,
   "{\"window\":\"batterystats --charged\",\"freshness\":\"%s\",\"overlapPossible\":%s,\"nonAdditiveNote\":\"%s\",\"partial\":[\n",
   escJson(freshness == null ? "unavailable" : freshness),
   overlap,
   escJson(overlap ? "Concurrent wakelocks may overlap; durations are non-additive and bounded to the window." : "")));
  if (wl != null) {
   for (int i = 0; i < wl.topPartial.size(); i++) {
    WakelockEngine.RankedEntry w = wl.topPartial.get(i);
    if (i > 0) wlJson.append(",\n");
    String ownerOut = privacyRedact
     ? (w.ownerShared ? "shared_group" : (w.ownerSystem ? "system" : "hidden"))
     : escJson(w.owner);
    wlJson.append(String.format(Locale.US,
     "  {\"name\":\"%s\",\"owner\":\"%s\",\"shared\":%s,\"isSystem\":%s,\"min\":%.1f,\"rawMin\":%.1f,\"cappedToWindow\":%s,\"overlapPossible\":%s,\"count\":%d,\"tag\":\"%s\"}",
     privacyRedact ? "lock_" + i : escJson(w.name),
     ownerOut, w.ownerShared, w.ownerSystem,
     w.totalMs / 60000.0, w.rawTotalMs / 60000.0, w.cappedToWindow, w.overlapPossible,
     w.count, privacyRedact ? "hidden" : escJson(w.tag)));
   }
  }
  wlJson.append("\n]}\n");
  return wlJson.toString();
 }

 /** Pure-Java helper: builds battery_summary.json explicitly labeled as last_24h_samples with coverage & freshness. */
 static String buildBatterySummaryJson(int level, double tempC, int voltageMv, int cycleCount,
                                       IntervalEngine.Summary s24, int mode, String freshness) {
  return String.format(Locale.US,
   "{\n  \"window\": \"last_24h_samples\",\n  \"freshness\": \"%s\",\n  \"level\": %d,\n  \"tempC\": %s,\n  \"voltageMv\": %d,\n  \"cycleCount\": %s,\n"
   + "  \"samples24h\": %d,\n  \"coverageMin\": %d,\n  \"screenOnMin\": %d,\n  \"screenOffMin\": %d,\n  \"mixedMin\": %d,\n  \"confidence\": \"%s\",\n"
   + "  \"allPctHr\": %.2f,\n  \"screenOnPctHr\": %.2f,\n  \"screenOffPctHr\": %.2f,\n  \"mixedPctHr\": %.2f,\n  \"mode\": %d\n}\n",
   escJson(freshness == null ? "unavailable" : freshness),
   level,
   Double.isFinite(tempC) ? String.format(Locale.US, "%.1f", tempC) : "null",
   voltageMv,
   cycleCount > 0 ? String.valueOf(cycleCount) : "\"unavailable\"",
   s24.totalSamples, s24.totalMin, s24.screenOnMin, s24.screenOffMin, s24.mixedMin, escJson(s24.confidence),
   s24.allRate, s24.screenOnRate, s24.screenOffRate, s24.mixedRate, mode);
 }

 /** Pure-Java helper: builds sleep.json clearly separating overall vs screen-off deep sleep, duration validity, reasonCode, and idleWarning. */
 static String buildSleepJson(IdleAnalyzer.IdleReport idr, String freshness) {
  if (idr == null) return "null\n";
  return String.format(Locale.US,
   "{\"window\":\"batterystats --charged\",\"freshness\":\"%s\",\"cpuValid\":%s,\"screenOffDurationValid\":%s,\"deepSleepPct\":%s,\"overallDeepSleepPct\":%s,\"screenOffSleepPct\":%s,\"screenOffMin\":%.1f,\"screenOffAdequate\":%s,\"idleWarning\":%s,\"reasonCode\":\"%s\",\"verdict\":\"%s\",\"summary\":\"%s\"}\n",
   escJson(freshness == null ? "unavailable" : freshness),
   idr.cpuValid(), idr.screenOffDurationValid,
   value(idr.deepSleepPct), value(idr.deepSleepPct), value(idr.screenOffSleepPct),
   idr.screenOffMs / 60000.0, idr.screenOffAdequate, idr.idleWarning,
   escJson(idr.reasonCode), escJson(idr.verdict), escJson(idr.summaryAr));
 }

 /** Shared EN/AR explanation of why system --charged and sampled last-24h windows differ (Item 5). */
 static String buildWindowComparisonText(BatteryStatsParser.Report bs, long bsAgeMin, IntervalEngine.Summary s24) {
  String sysDur = (bs != null && Double.isFinite(bs.realtimeMs) && bs.realtimeMs > 0)
   ? String.format(Locale.US, "%.1fh (%.0f min)", bs.realtimeMs / 3_600_000.0, bs.realtimeMs / 60_000.0)
   : Lang.pick("unavailable", "غير متاح");
  String sysOff = (bs != null && Double.isFinite(bs.screenOffMs) && bs.screenOffMs > 0)
   ? String.format(Locale.US, "%.0f min", bs.screenOffMs / 60_000.0)
   : Lang.pick("unavailable", "غير متاح");
  int sMin = s24 != null ? s24.totalMin : 0;
  int sCnt = s24 != null ? s24.totalSamples : 0;
  double covPct = Math.min(100.0, (sMin * 100.0) / 1440.0);
  int gapMin = Math.max(0, 1440 - sMin);
  return String.format(Locale.US,
   Lang.pick(
    "System --charged: %s (screen-off %s, units: mAh / min / %%, age: %s) — cumulative since last full charge or reset.\n"
    + "Sampled last 24h: %d intervals (%d min, %.0f%% coverage, %d min unsampled gaps, units: pp/h / %%) — rolling periodic samples.\n"
    + "Why they differ: different start/end boundaries, reset-on-charge vs rolling 24h, unsampled gaps, and system power-model estimation vs battery-level delta.",
    "تقرير النظام --charged: %s (شاشة مغلقة %s، الوحدات: mAh / د / %%, العمر: %s) — تراكمي منذ آخر شحن كامل أو تصفير.\n"
    + "عينات آخر 24س: %d فترة (%d د، تغطية %.0f%%، فجوات %d د، الوحدات: pp/h / %%) — عينات دورية متتابعة.\n"
    + "سبب الاختلاف: حدود بداية/نهاية مختلفة، تصفير مع الشحن مقابل 24س متتابعة، فجوات القياس، وتقدير نموذج النظام مقابل فرق نسبة البطارية."
   ),
   sysDur, sysOff, bsAgeMin >= 0 ? (bsAgeMin + " min") : "?", sCnt, sMin, covPct, gapMin);
 }

 /** Pure-Java window_comparison.json comparing --charged vs sampled last 24h (Item 5). */
 static String buildWindowComparisonJson(BatteryStatsParser.Report bs, long bsAgeMin, IntervalEngine.Summary s24) {
  double sysMin = (bs != null && Double.isFinite(bs.realtimeMs) && bs.realtimeMs > 0) ? (bs.realtimeMs / 60_000.0) : -1.0;
  double sysOffMin = (bs != null && Double.isFinite(bs.screenOffMs) && bs.screenOffMs > 0) ? (bs.screenOffMs / 60_000.0) : -1.0;
  double sysMah = (bs != null && bs.totalEstMah > 0) ? bs.totalEstMah : -1.0;
  int sMin = s24 != null ? s24.totalMin : 0;
  int sCnt = s24 != null ? s24.totalSamples : 0;
  double covPct = Math.min(100.0, (sMin * 100.0) / 1440.0);
  int gapMin = Math.max(0, 1440 - sMin);
  return String.format(Locale.US,
   "{\n  \"systemCharged\": {\"durationMin\": %s, \"screenOffMin\": %s, \"estimatedMah\": %s, \"ageMin\": %d, \"units\": [\"mAh\",\"min\",\"%%\"], \"semantics\": \"cumulative_since_last_full_charge_or_reset\"},\n"
   + "  \"sampledLast24h\": {\"intervals\": %d, \"coverageMin\": %d, \"coveragePct\": %.1f, \"gapMin\": %d, \"units\": [\"pp/h\",\"%%\"], \"semantics\": \"rolling_periodic_intervals\"},\n"
   + "  \"reasonsForDifference\": [\"different_window_boundaries\",\"charge_reset_vs_rolling_24h\",\"sampling_gaps\",\"system_model_vs_level_delta\"]\n}\n",
   value(sysMin), value(sysOffMin), value(sysMah), bsAgeMin,
   sCnt, sMin, covPct, gapMin);
 }

 /** Pure-Java version_comparison.json with install boundaries, legacy separation, and zero PII (Item 6). */
 static String buildVersionComparisonJson(VersionHistory.ComparisonReport rep) {
  StringBuilder sb = new StringBuilder("{\n  \"legacyIntervals\": ");
  sb.append(rep != null ? rep.legacyIntervals : 0)
    .append(",\n  \"crossingExcludedIntervals\": ")
    .append(rep != null ? rep.crossingExcludedIntervals : 0)
    .append(",\n  \"historyPreserved\": true,\n  \"builds\": [\n");
  if (rep != null) {
   for (int i = 0; i < rep.builds.size(); i++) {
    VersionHistory.BuildStats b = rep.builds.get(i);
    if (i > 0) sb.append(",\n");
    sb.append(String.format(Locale.US,
     "    {\"build\":\"%s\",\"versionCode\":%d,\"intervals\":%d,\"totalMin\":%d,\"weightedPctHr\":%s,\"screenOffPctHr\":%s,\"unit\":\"pp/h\"}",
     escJson(b.buildLabel), b.versionCode, b.intervals, b.totalMin,
     value(b.weightedPctHr), value(b.screenOffPctHr)));
   }
  }
  sb.append("\n  ]\n}\n");
  return sb.toString();
 }

 /**
  * Pure-Java decision_counters.json (Item 7):
  * Privacy-safe aggregate counts of fixed allowlisted action buckets & rejection reason codes ONLY.
  * NEVER contains package names, UIDs, or free text.
  */
 static String buildDecisionCountersJson(List<FeedbackEngine.ActionEvent> events) {
  FeedbackEngine.DecisionCounts dc = FeedbackEngine.summarizeDecisions(events);
  StringBuilder sb = new StringBuilder("{\n  \"privacyGuaranteed\": true,\n  \"containsPackages\": false,\n  \"containsUids\": false,\n  \"containsFreeText\": false,\n  \"actions\": {");
  int ai = 0;
  for (Map.Entry<String, Integer> e : dc.actionCounts.entrySet()) {
   if (ai++ > 0) sb.append(',');
   sb.append('"').append(escJson(e.getKey())).append("\":").append(e.getValue());
  }
  sb.append("},\n  \"rejectionReasons\": {");
  int ri = 0;
  for (Map.Entry<String, Integer> e : dc.rejectionReasons.entrySet()) {
   if (ri++ > 0) sb.append(',');
   sb.append('"').append(escJson(e.getKey())).append("\":").append(e.getValue());
  }
  sb.append("}\n}\n");
  return sb.toString();
 }

 /**
  * Pure-Java privacy-safe ai_predictions.json builder (3.4C).
  * Includes sample coverage, strictly-prior matched forecast uncertainty, live error stats,
  * and aggregated closed-loop action outcomes. Never includes package names, UIDs, or
  * unsupported savings claims.
  */
 static String buildAiPredictionsJson(int autopilotLevel, boolean emergencyStop, boolean navGuardActive,
                                      IntervalEngine.Summary s24,
                                      ForecastEngine.CalibratedUncertainty cal,
                                      ForecastEngine.LiveStats live,
                                      ForecastEngine.OutcomeCounts outcomes,
                                      boolean privacyRedact) {
  int totalSamples = s24 != null ? s24.totalSamples : 0;
  int totalMin = s24 != null ? s24.totalMin : 0;
  int onMin = s24 != null ? s24.screenOnMin : 0;
  int offMin = s24 != null ? s24.screenOffMin : 0;
  int mixMin = s24 != null ? s24.mixedMin : 0;
  int wifiMin = s24 != null ? s24.wifiMin : 0;
  int cellMin = s24 != null ? s24.cellMin : 0;
  String calStatus = cal != null ? cal.status : "insufficient";
  String calStratum = cal != null ? cal.stratumUsed : "none";
  int calN = cal != null ? cal.priorMatchedCount : 0;
  double calMae = cal != null ? cal.mae : -1.0;
  double calBias = (cal != null && cal.sufficient) ? cal.bias : Double.NaN;
  double calP80 = cal != null ? cal.p80AbsError : -1.0;
  boolean calFbUsed = cal != null && cal.fallbackUsed;
  String calFbSrc = cal != null ? cal.fallbackSource : "none";
  double calFbBand = cal != null ? cal.fallbackBandPctHr : -1.0;
  int liveN = live != null ? live.count : 0;
  double liveMae = live != null ? live.mae : -1.0;
  double liveBias = (live != null && live.mae >= 0) ? live.bias : Double.NaN;
  int oTotal = outcomes != null ? outcomes.total : 0;
  int oApplied = outcomes != null ? outcomes.applied : 0;
  int oKept = outcomes != null ? outcomes.kept : 0;
  int oRb = outcomes != null ? outcomes.rolledBack : 0;
  int oUnk = outcomes != null ? outcomes.unknown : 0;
  int oMm = outcomes != null ? outcomes.identityMismatch : 0;
  int oUndo = outcomes != null ? outcomes.undo : 0;
  return String.format(Locale.US,
   "{\n  \"autopilotLevel\": %d,\n  \"emergencyStop\": %s,\n  \"manualNavGuardActive\": %s,\n  \"privacyRedacted\": %s,\n"
   + "  \"sampleCoverage24h\": {\"intervals\": %d, \"totalMin\": %d, \"screenOnMin\": %d, \"screenOffMin\": %d, \"mixedMin\": %d, \"wifiMin\": %d, \"cellMin\": %d},\n"
   + "  \"forecastCalibration\": {\"status\": \"%s\", \"stratum\": \"%s\", \"priorMatchedCount\": %d, \"maePctHr\": %s, \"biasPctHr\": %s, \"p80AbsErrorPctHr\": %s, \"fallbackUsed\": %s, \"fallbackSource\": \"%s\", \"fallbackBandPctHr\": %s, \"estimateOnly\": true},\n"
   + "  \"liveForecastErrors\": {\"count\": %d, \"maePctHr\": %s, \"biasPctHr\": %s},\n"
   + "  \"actionOutcomes\": {\"total\": %d, \"applied\": %d, \"kept\": %d, \"rolledBack\": %d, \"unknown\": %d, \"identityMismatch\": %d, \"undo\": %d},\n"
   + "  \"savingsClaim\": \"none_without_device_validation\"\n}\n",
   autopilotLevel, emergencyStop, navGuardActive, privacyRedact,
   totalSamples, totalMin, onMin, offMin, mixMin, wifiMin, cellMin,
   escJson(calStatus), escJson(calStratum), calN,
   value(calMae), Double.isFinite(calBias) ? String.format(Locale.US, "%.3f", calBias) : "null", value(calP80),
   calFbUsed, escJson(calFbSrc), value(calFbBand),
   liveN, value(liveMae), Double.isFinite(liveBias) ? String.format(Locale.US, "%.3f", liveBias) : "null",
   oTotal, oApplied, oKept, oRb, oUnk, oMm, oUndo);
 }

 /**
  * Pure-Java privacy-safe drain_evidence.json builder (3.5A + 3.5E).
  * Privacy mode emits aggregate counts/rates/statuses ONLY (zero package names, zero UIDs).
  * Always marks causalClaim=false and observationalOnly=true.
  */
 static String buildDrainEvidenceJson(DrainAnomalyEngine.RepeatedDrainFinding f,
                                      SavingsCalculator.ActionImpactReport imp,
                                      boolean privacyRedact) {
  return buildDrainEvidenceJson(f, null, imp, privacyRedact);
 }

 static String buildDrainEvidenceJson(DrainAnomalyEngine.RepeatedDrainFinding f,
                                      SavingsCalculator.ActionImpactReport aiImp,
                                      SavingsCalculator.ActionImpactReport tipsImp,
                                      boolean privacyRedact) {
  String rStatus = f != null ? f.status : DrainAnomalyEngine.REPEAT_INSUFFICIENT;
  String rCtx = f != null ? f.contextType : DrainAnomalyEngine.CTX_UNKNOWN;
  int rAnom = f != null ? f.anomalousCount : 0;
  int rEval = f != null ? f.evaluatedCount : 0;
  double rMed = f != null ? f.baselineMedianPctHr : -1.0;
  double rExc = (f != null && f.evaluatedCount > 0) ? f.latestExcessPctHr : Double.NaN;
  String rConf = f != null ? f.confidence : "insufficient";
  boolean rPost = f != null && f.postUpdateRegressionSuspected;
  boolean rCorrOk = f != null && f.correlationAvailable;
  String rCorrReason = f != null ? f.correlationReason : "none";
  int rCandCnt = f != null ? f.correlatedSingleAppCandidates.size() : 0;
  int rExclUnsafe = f != null ? f.excludedUnsafeCount : 0;
  StringBuilder sigArr = new StringBuilder("[");
  if (f != null) {
   for (int i = 0; i < f.correlatedSignals.size(); i++) {
    if (i > 0) sigArr.append(',');
    sigArr.append('"').append(escJson(f.correlatedSignals.get(i))).append('"');
   }
  }
  sigArr.append(']');

  return String.format(Locale.US,
   "{\n  \"observationalOnly\": true,\n  \"causalClaim\": false,\n  \"privacyRedacted\": %s,\n  \"versionBoundaryScope\": \"plus_ultra_self_only\",\n"
   + "  \"repeatedDrain35A\": {\"status\":\"%s\",\"contextType\":\"%s\",\"anomalousCount\":%d,\"evaluatedCount\":%d,"
   + "\"baselineMedianPctHr\":%s,\"latestExcessPctHr\":%s,\"confidence\":\"%s\",\"postUpdateRegressionSuspected\":%s,"
   + "\"correlationAvailable\":%s,\"correlationReason\":\"%s\",\"signals\":%s,\"correlatedCandidateCount\":%d,\"excludedUnsafeCount\":%d},\n"
   + "  \"aiActionImpact35E\": %s,\n"
   + "  \"manualTipsImpact35E\": %s,\n"
   + "  \"matchedImpact35E\": %s\n}\n",
   privacyRedact,
   escJson(rStatus), escJson(rCtx), rAnom, rEval,
   value(rMed), Double.isFinite(rExc) ? String.format(Locale.US, "%.3f", rExc) : "null",
   escJson(rConf), rPost, rCorrOk, escJson(rCorrReason), sigArr.toString(), rCandCnt, rExclUnsafe,
   formatImpactJson(aiImp),
   formatImpactJson(tipsImp),
   formatImpactJson(aiImp != null && !SavingsCalculator.IMPACT_INSUFFICIENT.equals(aiImp.outcome) ? aiImp : tipsImp));
 }

 private static String formatImpactJson(SavingsCalculator.ActionImpactReport imp) {
  String src = imp != null ? imp.sourceLabel : "unknown";
  String iOutcome = imp != null ? imp.outcome : SavingsCalculator.IMPACT_INSUFFICIENT;
  String iConf = imp != null ? imp.confidence : "insufficient";
  int iBInt = imp != null ? imp.beforeIntervals : 0;
  int iAInt = imp != null ? imp.afterIntervals : 0;
  long iBMin = imp != null ? imp.beforeMin : 0L;
  long iAMin = imp != null ? imp.afterMin : 0L;
  long iWMin = imp != null ? imp.matchedWeightMin : 0L;
  int iStrata = imp != null ? imp.matchedStrata : 0;
  int iDup = imp != null ? imp.rejectedDuplicateCount : 0;
  int iOv = imp != null ? imp.rejectedOverlapCount : 0;
  int iBd = imp != null ? imp.rejectedBoundaryCount : 0;
  int iCf = imp != null ? imp.rejectedConfoundedCount : 0;
  int iFu = imp != null ? imp.rejectedFutureCount : 0;
  int iOt = imp != null ? imp.rejectedOtherInterventionCount : 0;
  double iBefore = imp != null ? imp.beforePctHr : -1.0;
  double iAfter = imp != null ? imp.afterPctHr : -1.0;
  double iDelta = (imp != null && !SavingsCalculator.IMPACT_INSUFFICIENT.equals(imp.outcome)) ? imp.deltaPctHr : Double.NaN;
  double iCov = imp != null ? imp.coveragePct : 0.0;
  double iSelf = imp != null ? imp.selfDrainMah : -1.0;
  return String.format(Locale.US,
   "{\"source\":\"%s\",\"outcome\":\"%s\",\"confidence\":\"%s\",\"unit\":\"pp/h\","
   + "\"beforeIntervals\":%d,\"afterIntervals\":%d,\"beforeMin\":%d,\"afterMin\":%d,\"matchedWeightMin\":%d,\"matchedStrata\":%d,"
   + "\"rejectedDuplicate\":%d,\"rejectedOverlap\":%d,\"rejectedBoundary\":%d,\"rejectedConfounded\":%d,"
   + "\"rejectedFuture\":%d,\"rejectedOtherIntervention\":%d,"
   + "\"beforePctHr\":%s,\"afterPctHr\":%s,\"deltaPctHr\":%s,\"coveragePct\":%.1f,\"selfDrainMah\":%s}",
   escJson(src), escJson(iOutcome), escJson(iConf),
   iBInt, iAInt, iBMin, iAMin, iWMin, iStrata,
   iDup, iOv, iBd, iCf, iFu, iOt,
   value(iBefore), value(iAfter), Double.isFinite(iDelta) ? String.format(Locale.US, "%.3f", iDelta) : "null",
   iCov, value(iSelf));
 }

 /** Pure-Java helper: builds optimizer_actions.json with redaction in privacy mode. */
 static String buildOptimizerActionsJson(String diagLog, boolean privacyRedact) {
  return "{\"diagLog\":\"" + (privacyRedact ? "redacted" : escJson(diagLog)) + "\"}\n";
 }

 /** Pure-Java helper: builds network.json without signal strength/RSSI identifiers in privacy mode. */
 static String buildNetworkJson(String networkLabel, int wifiMin, int cellMin, boolean privacyRedact) {
  String current = networkLabel == null ? "unknown" : networkLabel;
  if (privacyRedact) {
   String lower = current.toLowerCase(Locale.US);
   if (lower.startsWith("wi-fi") || lower.contains("wifi")) current = "Wi-Fi";
   else if (lower.contains("mobile") || lower.contains("بيانات")) current = "Cellular";
   else if (lower.contains("offline") || lower.contains("بدون")) current = "Offline";
   else current = "unknown";
  }
  return "{\"current\":\"" + escJson(current) + "\",\"wifiMin\":" + wifiMin + ",\"cellMin\":" + cellMin + "}\n";
 }

 /** Pure-Java helper: builds device.json, redacting firmware build string in privacy mode. */
 static String buildDeviceJson(String appVersion, long versionCode, String manufacturer, String model,
                               String androidRel, int sdk, String buildDisplay, boolean privacyRedact) {
  return "{\n  \"appVersion\": \"" + escJson(appVersion) + "\",\n"
   + "  \"versionCode\": " + versionCode + ",\n"
   + "  \"manufacturer\": \"" + escJson(manufacturer) + "\",\n"
   + "  \"model\": \"" + escJson(model) + "\",\n"
   + "  \"android\": \"" + escJson(androidRel) + "\",\n"
   + "  \"sdk\": " + sdk + ",\n"
   + "  \"build\": \"" + (privacyRedact ? "redacted" : escJson(buildDisplay)) + "\",\n"
   + "  \"privacyRedacted\": " + privacyRedact + "\n}\n";
 }

 /** Compatibility wrapper with bounded memory cap; prefer writeZip(OutputStream) for SAF exports. */
 static byte[] buildZip(Context c, boolean includeRawDumps, boolean privacyRedactApps,
                        BatteryInfo.Snapshot snap, BatteryStatsParser.Report bs, List<Model.Point> rows) throws IOException {
  BoundedByteArrayOutputStream bos = new BoundedByteArrayOutputStream(MAX_IN_MEMORY_ZIP_BYTES);
  try {
   writeZip(c, bos, includeRawDumps, privacyRedactApps, snap, bs, rows);
  } catch (IllegalStateException ex) {
   throw new IOException("Diagnostic archive exceeds bounded memory limit; use streaming writeZip()", ex);
  }
  return bos.toByteArray();
 }

 /**
  * Streams the diagnostic ZIP directly to {@code out} with bounded memory.
  * Returns the total compressed byte count written.
  */
 static long writeZip(Context c, OutputStream out, boolean includeRawDumps, boolean privacyRedactApps,
                      BatteryInfo.Snapshot snap, BatteryStatsParser.Report bs, List<Model.Point> rows) throws IOException {
  boolean hasPriv = ShizukuBridge.hasShizukuPermission(c) || ShizukuBridge.hasDumpPermission(c);
  boolean needRawDump = includeRawDumps && !privacyRedactApps && hasPriv;
  boolean hasCached = bs != null && bs.hasData();
  ShizukuBridge.CmdResult fresh = null;
  long nowWall = System.currentTimeMillis();
  long bsWallMs = Saver.lastStatsWallMs();
  if (shouldFetchBatteryStats(needRawDump, hasCached, hasPriv)) {
   fresh = ShizukuBridge.exec(c, new String[]{"dumpsys", "batterystats", "--charged"}, true);
   if (fresh.ok) {
    bs = BatteryStatsParser.parse(fresh.output, c.getPackageName());
    bsWallMs = nowWall;
   }
  }
  String bsFreshness = BatteryStatsParser.freshnessCode(bsWallMs, nowWall, EvidenceValidator.MAX_EVIDENCE_AGE_MS, false);
  long latestSampleTs = 0L;
  if (rows != null) {
   for (Model.Point pt : rows) if (pt != null && pt.timestamp > latestSampleTs) latestSampleTs = pt.timestamp;
  }
  String sampleFreshness = BatteryStatsParser.freshnessCode(latestSampleTs, nowWall, 2L * 3600_000L, false);

  CountingOutputStream counter = new CountingOutputStream(new BufferedOutputStream(out, STREAM_BUFFER_BYTES));
  try (ZipOutputStream zos = new ZipOutputStream(counter)) {
   put(zos, privacyRedactApps, "PulseK-Diagnostics/device.json",
    buildDeviceJson(AppVersion.name(c), AppVersion.code(c), Build.MANUFACTURER, Build.MODEL,
     Build.VERSION.RELEASE, Build.VERSION.SDK_INT, Build.DISPLAY, privacyRedactApps));

   put(zos, privacyRedactApps, "PulseK-Diagnostics/permissions.json",
    "{\n  \"WRITE_SETTINGS\": " + TipsEngine.hasWriteSettings(c) + ",\n"
    + "  \"WRITE_SECURE_SETTINGS\": " + TipsEngine.hasWriteSecure(c) + ",\n"
    + "  \"DUMP\": " + ShizukuBridge.hasDumpPermission(c) + ",\n"
    + "  \"USAGE_STATS\": " + TipsEngine.hasUsageStats(c) + ",\n"
    + "  \"POST_NOTIFICATIONS\": " + TipsEngine.hasNotifications(c) + ",\n"
    + "  \"shizukuAlive\": " + ShizukuBridge.isAlive() + ",\n"
    + "  \"shizukuPerm\": " + ShizukuBridge.hasShizukuPermission(c) + ",\n"
    + "  \"shizukuApi\": " + ShizukuBridge.serverVersion() + ",\n"
    + "  \"shizukuUid\": " + ShizukuBridge.serverUid() + "\n}\n");

   IntervalEngine.Summary s24 = IntervalEngine.summarize(rows, nowWall - 86400000L);
   put(zos, privacyRedactApps, "PulseK-Diagnostics/battery_summary.json",
    buildBatterySummaryJson(
     snap != null ? snap.level : -1,
     snap != null ? snap.tempC : Double.NaN,
     snap != null ? snap.voltageMv : -1,
     snap != null ? snap.cycleCount : -1,
     s24, Saver.activeMode(c), sampleFreshness));

   put(zos, privacyRedactApps, "PulseK-Diagnostics/app_consumption.json", buildAppsJson(bs, privacyRedactApps));

   WakelockEngine.Report wl = WakelockEngine.analyze(bs);
   put(zos, privacyRedactApps, "PulseK-Diagnostics/wakelocks.json", buildWakelocksJson(wl, privacyRedactApps, bsFreshness));

   put(zos, privacyRedactApps, "PulseK-Diagnostics/alarms.json", "{\"totalWakeupAlarms\":" + wl.totalWakeups + ",\"window\":\"batterystats --charged\",\"freshness\":\"" + escJson(bsFreshness) + "\"}\n");
   put(zos, privacyRedactApps, "PulseK-Diagnostics/network.json",
    buildNetworkJson(snap != null ? snap.networkLabel() : "unknown", s24.wifiMin, s24.cellMin, privacyRedactApps));

   IdleAnalyzer.IdleReport idr = IdleAnalyzer.analyze(bs, wl.totalWakeups);
   long ageMin = (bsWallMs > 0L && nowWall >= bsWallMs) ? ((nowWall - bsWallMs) / 60000L) : -1L;
   put(zos, privacyRedactApps, "PulseK-Diagnostics/system_window.json", bs == null ? "null\n" : String.format(Locale.US,
    "{\"window\":\"batterystats --charged\",\"freshness\":\"%s\",\"snapshotAgeMin\":%d,\"epochVerified\":%s,\"cpuValid\":%s,\"screenOffDurationValid\":%s,\"reasonCode\":\"%s\",\"durationMs\":%.0f,\"screenOffMs\":%.0f,\"overallDeepSleepPct\":%s,\"offSleepPct\":%s,\"screenOffAdequate\":%s,\"idleWarning\":%s,\"offPctHr\":%s,\"computedMah\":%s,\"wifiMah\":%s,\"mobileRadioMah\":%s}\n",
    escJson(bsFreshness), ageMin, EvidenceValidator.hasVerifiedEpoch(bs),
    idr.cpuValid(), idr.screenOffDurationValid, escJson(idr.reasonCode),
    bs.realtimeMs, (double) idr.screenOffMs, value(idr.deepSleepPct), value(idr.screenOffSleepPct),
    idr.screenOffAdequate, idr.idleWarning, value(bs.screenOffDrainPerHr),
    value(bs.totalEstMah), value(bs.wifiMah), value(bs.cellStandbyMah)));
   put(zos, privacyRedactApps, "PulseK-Diagnostics/sleep.json", buildSleepJson(idr, bsFreshness));
   put(zos, privacyRedactApps, "PulseK-Diagnostics/window_comparison.json", buildWindowComparisonJson(bs, ageMin, s24));

   List<VersionHistory.Boundary> vBounds = VersionHistory.decode(Main.prefs(c).getString("version_history", ""));
   VersionHistory.ComparisonReport vRep = VersionHistory.compareByVersion(rows, vBounds);
   put(zos, privacyRedactApps, "PulseK-Diagnostics/version_comparison.json", buildVersionComparisonJson(vRep));

   put(zos, privacyRedactApps, "PulseK-Diagnostics/temperature.json",
    "{\"tempC\":" + (snap != null && Double.isFinite(snap.tempC) ? snap.tempC : "null")
    + ",\"thermalStatus\":" + (snap != null ? snap.thermalStatus : -1) + "}\n");

   put(zos, privacyRedactApps, "PulseK-Diagnostics/optimizer_actions.json",
    buildOptimizerActionsJson(DiagLog.read(c), privacyRedactApps));

   put(zos, privacyRedactApps, "PulseK-Diagnostics/experiments.json", "{\"count\":" + ExperimentStore.loadAll(c).size() + "}\n");
   ForecastEngine.ErrorLog fcLog = ForecastEngine.ErrorLog.deserialize(Main.prefs(c).getString("forecast_history_state", ""));
   String fcRegime = (snap != null && snap.screenOn == 0) ? DrainAnomalyEngine.REGIME_SCREEN_OFF
    : ((snap != null && snap.screenOn == 1) ? DrainAnomalyEngine.REGIME_SCREEN_ON : DrainAnomalyEngine.REGIME_UNKNOWN);
   String fcNet = snap == null ? "unknown"
    : (snap.networkType == 1 ? "wifi" : (snap.networkType == 2 ? "cell" : (snap.networkType == 0 ? "offline" : "unknown")));
   ForecastEngine.CalibratedUncertainty fcCal = fcLog.calibrateFor(nowWall, fcRegime, fcNet, -1);
   List<FeedbackEngine.ActionEvent> apEvents = Store.get(c).loadRecentAutopilotEvents(200);
   ForecastEngine.OutcomeCounts fcOutcomes = ForecastEngine.summarizeOutcomes(apEvents);
   put(zos, privacyRedactApps, "PulseK-Diagnostics/decision_counters.json", buildDecisionCountersJson(apEvents));
   put(zos, privacyRedactApps, "PulseK-Diagnostics/ai_predictions.json",
    buildAiPredictionsJson(
     Main.prefs(c).getInt("autopilot_level", 1),
     Main.prefs(c).getBoolean("autopilot_stop", false),
     Saver.isNavigationGuardActive(c, nowWall),
     s24, fcCal, fcLog.stats(), fcOutcomes, privacyRedactApps));

   DrainAnomalyEngine.CorrelatedEvidenceInput evIn35 = Saver.buildDrainEvidenceInput(
    c, nowWall, android.os.SystemClock.elapsedRealtime());
   DrainAnomalyEngine.RepeatedDrainFinding rep35 = DrainAnomalyEngine.detectRepeatedScreenOffDrain(rows, nowWall, evIn35);
   double selfMahMeasured = (bs != null && bs.pulseKSelfMah >= 0.0) ? bs.pulseKSelfMah : -1.0;
   Saver.MatchedImpactBundle impBundle = Saver.buildMatchedImpactBundle(c, rows, nowWall, selfMahMeasured);
   put(zos, privacyRedactApps, "PulseK-Diagnostics/drain_evidence.json",
    buildDrainEvidenceJson(rep35, impBundle.aiImpact, impBundle.tipsImpact, privacyRedactApps));

   if (includeRawDumps && !privacyRedactApps) {
    put(zos, false, "PulseK-Diagnostics/measurements.json", DataCodec.toJson(rows));
    put(zos, false, "PulseK-Diagnostics/developer.txt", DiagLog.buildFullReport(c, snap, bs, ""));
   }
   Map<String, SettingsOwnership.Entry> own = Store.get(c).loadOwnership();
   put(zos, privacyRedactApps, "PulseK-Diagnostics/settings.json", buildSettingsJson(own.values(), privacyRedactApps));

   if (needRawDump) {
    // Reuse the single fresh batterystats capture rather than running dumpsys twice.
    String rawBs = (fresh != null && fresh.ok) ? fresh.output : "UNAVAILABLE";
    put(zos, false, "PulseK-Diagnostics/raw/batterystats.txt", rawBs);
    fresh = null; // allow GC before fetching remaining raw dumps
    addCmd(zos, c, "PulseK-Diagnostics/raw/batterystats_checkin.txt", new String[]{"dumpsys", "batterystats", "--charged", "--checkin"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/battery.txt", new String[]{"dumpsys", "battery"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/power.txt", new String[]{"dumpsys", "power"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/deviceidle.txt", new String[]{"dumpsys", "deviceidle"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/alarm.txt", new String[]{"dumpsys", "alarm"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/jobscheduler.txt", new String[]{"dumpsys", "jobscheduler"}, true);
    addCmd(zos, c, "PulseK-Diagnostics/raw/packages.txt", new String[]{"pm", "list", "packages", "-U"}, false);
   }
   zos.finish();
  }
  return counter.count;
 }

 private static void addCmd(ZipOutputStream zos, Context c, String path, String[] cmd, boolean allowDump) throws IOException {
  ShizukuBridge.CmdResult r = ShizukuBridge.exec(c, cmd, allowDump);
  String content = r.ok ? r.output : ("UNAVAILABLE (source=" + r.source + ", rc=" + r.exitCode + ", err=" + r.error + ")\n");
  put(zos, false, path, content);
 }

 private static void put(ZipOutputStream zos, boolean privacyMode, String name, String content) throws IOException {
  if (privacyMode && !isPrivacyEntryAllowed(name)) {
   throw new IOException("Privacy policy blocked archive entry: " + name);
  }
  zos.putNextEntry(new ZipEntry(name));
  if (content != null && !content.isEmpty()) {
   zos.write(content.getBytes(StandardCharsets.UTF_8));
  }
  zos.closeEntry();
 }

 private static String value(double x) { return x < 0 || !Double.isFinite(x) ? "null" : String.format(Locale.US, "%.3f", x); }

 static String escJson(String s) {
  if (s == null) return "";
  StringBuilder sb = new StringBuilder(s.length() + 8);
  for (int i = 0; i < s.length(); i++) {
   char ch = s.charAt(i);
   if (ch == '\\') sb.append("\\\\");
   else if (ch == '"') sb.append("\\\"");
   else if (ch == '\n') sb.append("\\n");
   else if (ch == '\r') sb.append("\\r");
   else if (ch == '\t') sb.append("\\t");
   else if (ch < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) ch));
   else sb.append(ch);
  }
  return sb.toString();
 }
}
