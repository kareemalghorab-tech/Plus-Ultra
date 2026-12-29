package eg.kareem.pulse;

/**
 * Pure-Java context-aware adaptive sampling & screen-off scheduling engine (Phase 2).
 * Minimizes background CPU wakeups while respecting Android JobScheduler (min 15 min)
 * and Doze constraints. Never requests exact alarms or wake locks.
 */
final class AdaptiveScheduler {
 static final int INTERVAL_MIN_ACTIVE = 30;
 static final int INTERVAL_STEADY_ACTIVE = 45;
 static final int INTERVAL_SCREEN_OFF = 45;
 static final int INTERVAL_DEEP_IDLE_LOW_CONF = 60;
 static final int INTERVAL_DEEP_IDLE_STABLE = 90;
 static final int INTERVAL_LOW_OR_HOT_OFF = 60;
 static final int INTERVAL_CHARGING = 120;
 static final int INTERVAL_DISABLED = 120;

 static final long DEEP_IDLE_MIN_MS = 30 * 60_000L;
 static final long RECENT_ACTIVITY_MS = 10 * 60_000L;
 static final long DIGEST_NORMAL_INTERVAL_MS = 24L * 3600_000L;
 static final long DIGEST_OVERDUE_INTERVAL_MS = 36L * 3600_000L;
 static final int RESCHEDULE_HYSTERESIS_MIN = 15;

 static final class ContextState {
  final boolean learningEnabled;
  final boolean saverActive;
  final boolean charging;
  final boolean screenOn;
  final int batteryLevel;          // -1 if unknown
  final double recentRatePctHr;    // -1 if unknown
  final long screenOffDurationMs;  // 0 if screen on or unknown
  final int thermalStatus;         // 0..6 (PowerManager.THERMAL_STATUS_*)
  final long sinceLastUserActivityMs; // -1 if unknown
  final String confidence;         // "high", "medium", "low", "insufficient"

  ContextState(boolean learningEnabled, boolean saverActive, boolean charging, boolean screenOn,
               int batteryLevel, double recentRatePctHr, long screenOffDurationMs,
               int thermalStatus, long sinceLastUserActivityMs, String confidence) {
   this.learningEnabled = learningEnabled;
   this.saverActive = saverActive;
   this.charging = charging;
   this.screenOn = screenOn;
   this.batteryLevel = batteryLevel;
   this.recentRatePctHr = recentRatePctHr;
   this.screenOffDurationMs = Math.max(0L, screenOffDurationMs);
   this.thermalStatus = thermalStatus;
   this.sinceLastUserActivityMs = sinceLastUserActivityMs;
   this.confidence = confidence == null ? "insufficient" : confidence;
  }
 }

 static final class SchedulePlan {
  final int intervalMin;
  final long intervalMs;
  final boolean deferNonEssential;
  final boolean allowIdleScan;
  final String reason;

  SchedulePlan(int intervalMin, boolean deferNonEssential, boolean allowIdleScan, String reason) {
   this.intervalMin = Math.max(15, intervalMin);
   this.intervalMs = this.intervalMin * 60_000L;
   this.deferNonEssential = deferNonEssential;
   this.allowIdleScan = allowIdleScan;
   this.reason = reason;
  }
 }

 static SchedulePlan plan(ContextState s) {
  if (s == null || !s.learningEnabled) {
   return new SchedulePlan(INTERVAL_DISABLED, true, false,
    Lang.pick("Learning disabled — minimal monitoring","التعلّم متوقف — مراقبة بالحد الأدنى"));
  }
  if (s.charging) {
   return new SchedulePlan(INTERVAL_CHARGING, true, false,
    Lang.pick("Charging — extended interval, no discharge sampling","جارٍ الشحن — فاصل أطول بدون قياس تفريغ"));
  }
  boolean hot = s.thermalStatus >= 2;
  boolean lowBat = s.batteryLevel >= 0 && s.batteryLevel <= 15;
  if (hot || lowBat) {
   int min = s.screenOn ? INTERVAL_MIN_ACTIVE : INTERVAL_LOW_OR_HOT_OFF;
   String why = lowBat
    ? Lang.pick("Low battery (≤15%) — deferring non-essential work","بطارية منخفضة (≤15%) — تأجيل المهام غير الأساسية")
    : Lang.pick("Thermal pressure — deferring non-essential work","ضغط حراري — تأجيل المهام غير الأساسية");
   return new SchedulePlan(min, true, false, why);
  }

  boolean highConfidence = "high".equals(s.confidence) || "medium".equals(s.confidence);
  boolean recentlyActive = s.sinceLastUserActivityMs >= 0 && s.sinceLastUserActivityMs < RECENT_ACTIVITY_MS;

  if (!s.screenOn) {
   boolean deepIdle = s.screenOffDurationMs >= DEEP_IDLE_MIN_MS && !recentlyActive;
   boolean stableRate = s.recentRatePctHr < 0 || s.recentRatePctHr <= 1.5;
   if (deepIdle) {
    if (highConfidence && stableRate) {
     return new SchedulePlan(INTERVAL_DEEP_IDLE_STABLE, true, true,
      Lang.pick("Deep idle & stable drain — 90 min cadence","سكون عميق وسحب مستقر — كل 90 دقيقة"));
    }
    return new SchedulePlan(INTERVAL_DEEP_IDLE_LOW_CONF, true, true,
     Lang.pick("Deep idle — 60 min cadence to preserve sleep","سكون عميق — كل 60 دقيقة للحفاظ على السكون"));
   }
   return new SchedulePlan(INTERVAL_SCREEN_OFF, true, true,
    Lang.pick("Screen off — 45 min cadence","الشاشة مغلقة — كل 45 دقيقة"));
  }

  // Screen on
  boolean highDrain = s.recentRatePctHr >= 8.0;
  if (highDrain || !highConfidence || recentlyActive) {
   return new SchedulePlan(INTERVAL_MIN_ACTIVE, false, false,
    Lang.pick("Active use or learning phase — 30 min cadence","استخدام نشط أو مرحلة تعلّم — كل 30 دقيقة"));
  }
  return new SchedulePlan(INTERVAL_STEADY_ACTIVE, false, false,
   Lang.pick("Steady active drain with sufficient confidence — 45 min cadence","استهلاك نشط مستقر بثقة كافية — كل 45 دقيقة"));
 }

 /** Hysteresis guard preventing JobScheduler churn on small/transient shifts. */
 static boolean shouldReschedule(int currentPeriodMin, int targetPeriodMin) {
  if (currentPeriodMin <= 0) return true;
  return Math.abs(targetPeriodMin - currentPeriodMin) >= RESCHEDULE_HYSTERESIS_MIN;
 }

 /**
  * Reconciles the OS JobScheduler pending job interval against persisted prefs.
  * Returns 0 when the job is missing (forcing reschedule), otherwise prefers the
  * actual OS interval so external toggles/reboots never leave stale state.
  */
 static int effectiveIntervalMin(boolean pendingExists, long pendingIntervalMs, int persistedIntervalMin) {
  if (!pendingExists) return 0;
  if (pendingIntervalMs > 0L) {
   return Math.max(15, (int) Math.round(pendingIntervalMs / 60_000.0));
  }
  return persistedIntervalMin > 0 ? persistedIntervalMin : 0;
 }

 /**
  * Defers non-essential daily digest generation during deep idle so the app
  * avoids waking the device purely for summary formatting.
  */
 static boolean shouldRunDailyDigest(boolean screenOn, boolean charging, boolean deferNonEssential, long sinceLastDigestMs) {
  if (sinceLastDigestMs < DIGEST_NORMAL_INTERVAL_MS) return false;
  if (screenOn || charging || !deferNonEssential) return true;
  return sinceLastDigestMs >= DIGEST_OVERDUE_INTERVAL_MS;
 }
}
