package eg.kareem.pulse;

import java.util.*;

/**
 * Pure-Java Phase 3D graduated application control engine (L0-L3).
 *
 * Levels:
 *   L0 = Observe only (no mutations, no push)
 *   L1 = Recommend only (DEFAULT — EN/AR rationale & rootless guidance)
 *   L2 = Reversible "rare" standby bucket (requires explicit per-app L2 authorization
 *        + verified non-stale single-app evidence)
 *   L3 = "restricted" standby bucket (requires separate strong per-app L3 opt-in
 *        + repeated verified per-UID background evidence across >= 2 compatible windows)
 *
 * Hard invariants:
 * - NO force-stop, NO app disabling, NO uninstall.
 * - Fails closed on emergency stop, charging/boundary, stale/missing/unverified/truncated
 *   evidence, shared/system/isolated/unknown UID, UID identity change, attribution < 0.60
 *   (keeps wakelock-only 0.35 strictly recommendation-grade), protected categories,
 *   active call/media/navigation/foreground apps, user whitelist, and manual bucket overrides.
 * - Serializes all mutations, persists ownership BEFORE writes, bypasses bucket caches
 *   BEFORE and AFTER every write and rollback, and recovers safely after process death.
 */
final class AppControlEngine {
 static final int LEVEL_OBSERVE = 0;
 static final int LEVEL_RECOMMEND = 1;
 static final int LEVEL_RARE = 2;
 static final int LEVEL_RESTRICTED = 3;

 static final int MIN_L3_VERIFIED_REPEATS = 2;

 static final String OWN_PENDING_WRITE = "pending_write";
 static final String OWN_APPLIED = "applied";
 static final String OWN_PENDING_ROLLBACK = "pending_rollback";
 static final String OWN_ROLLBACK_FAILED = "rollback_failed";
 static final String OWN_MANUAL_CONFLICT = "manual_conflict";

 static final Set<String> REVERSIBLE_SOURCE_BUCKETS = Collections.unmodifiableSet(
  new HashSet<>(Arrays.asList("active", "working_set", "frequent"))
 );

 static String bucketForLevel(int controlLevel) {
  if (controlLevel == LEVEL_RESTRICTED) return "restricted";
  if (controlLevel == LEVEL_RARE) return "rare";
  return "";
 }

 static String numericBucket(String bucket) {
  if ("active".equals(bucket)) return "10";
  if ("working_set".equals(bucket)) return "20";
  if ("frequent".equals(bucket)) return "30";
  return "";
 }

 /** Maps L2->1 (rare), L3->2 (restricted) to preserve existing SQLite ai_actions.level compatibility. */
 static int toLegacyActionLevel(int controlLevel) {
  if (controlLevel == LEVEL_RESTRICTED) return 2;
  if (controlLevel == LEVEL_RARE) return 1;
  return 0;
 }

 /** Maps legacy SQLite ai_actions.level (1=rare, 2=restricted) back to L2/L3. */
 static int fromLegacyActionLevel(int actionLevel) {
  if (actionLevel == 2) return LEVEL_RESTRICTED;
  if (actionLevel == 1) return LEVEL_RARE;
  return LEVEL_RECOMMEND;
 }

 static String levelLabel(int level) {
  if (level == LEVEL_RESTRICTED) return Lang.pick("L3: Restricted (strong opt-in)", "L3: مقيّد (موافقة مشددة)");
  if (level == LEVEL_RARE) return Lang.pick("L2: Rare (authorized, reversible)", "L2: Rare (مصرح، قابل للاسترجاع)");
  if (level == LEVEL_RECOMMEND) return Lang.pick("L1: Recommend only", "L1: توصية فقط");
  return Lang.pick("L0: Observe only", "L0: مراقبة فقط");
 }

 static boolean isSafePackageName(String pkg) {
  return pkg != null && !pkg.isEmpty() && pkg.matches("[a-zA-Z0-9_.]+");
 }

 static boolean isReversibleSourceBucket(String bucket) {
  return bucket != null && REVERSIBLE_SOURCE_BUCKETS.contains(bucket);
 }

 /** Runtime-detected active and role-critical packages. */
 static final class RuntimeProtected {
  final boolean inActiveCall;
  final boolean mediaPlaybackActive;
  final String activeForegroundPkg;
  final Set<String> activeCalls;
  final Set<String> activeMedia;
  final Set<String> activeNavigation;
  final Set<String> accessibilityServices;
  final Set<String> vpnApps;
  final String defaultIme;
  final String defaultLauncher;
  final Set<String> deviceAdmins;
  final String defaultDialer;
  final String defaultSms;

  RuntimeProtected(boolean inActiveCall, boolean mediaPlaybackActive, String activeForegroundPkg,
                   Set<String> activeCalls, Set<String> activeMedia, Set<String> activeNavigation,
                   Set<String> accessibilityServices, Set<String> vpnApps,
                   String defaultIme, String defaultLauncher, Set<String> deviceAdmins,
                   String defaultDialer, String defaultSms) {
   this.inActiveCall = inActiveCall;
   this.mediaPlaybackActive = mediaPlaybackActive;
   this.activeForegroundPkg = safeStr(activeForegroundPkg);
   this.activeCalls = safeSet(activeCalls);
   this.activeMedia = safeSet(activeMedia);
   this.activeNavigation = safeSet(activeNavigation);
   this.accessibilityServices = safeSet(accessibilityServices);
   this.vpnApps = safeSet(vpnApps);
   this.defaultIme = safeStr(defaultIme);
   this.defaultLauncher = safeStr(defaultLauncher);
   this.deviceAdmins = safeSet(deviceAdmins);
   this.defaultDialer = safeStr(defaultDialer);
   this.defaultSms = safeStr(defaultSms);
  }

  static RuntimeProtected empty() {
   return new RuntimeProtected(false, false, "", null, null, null, null, null, "", "", null, "", "");
  }

  private static String safeStr(String s) { return s == null ? "" : s; }
  private static Set<String> safeSet(Set<String> s) {
   return (s == null || s.isEmpty()) ? Collections.emptySet() : Collections.unmodifiableSet(new HashSet<>(s));
  }
 }

 static final class ProtectionResult {
  final boolean isProtected;
  final String code;
  final String reason;

  ProtectionResult(boolean isProtected, String code, String reason) {
   this.isProtected = isProtected;
   this.code = code == null ? "" : code;
   this.reason = reason == null ? "" : reason;
  }
 }

 // Strict segment/token lists for fail-closed protection of sensitive app categories.
 private static final Set<String> CAT_CALLS = setOf(
  "dialer", "incallui", "incall", "telecom", "telephony", "callui", "voicemail", "emergency"
 );
 private static final Set<String> CAT_MESSAGING = setOf(
  "whatsapp", "telegram", "viber", "messaging", "messages", "mms", "sms", "orca", "discord", "slack", "signal"
 );
 private static final Set<String> CAT_MEDIA = setOf(
  "spotify", "youtube", "netflix", "music", "podcast", "podcasts", "vlc", "soundcloud", "deezer"
 );
 private static final Set<String> CAT_NAV = setOf(
  "maps", "waze", "navigation", "osmand", "navit"
 );
 private static final Set<String> CAT_BANKING = setOf(
  "bank", "banking", "wallet", "paypal", "venmo", "revolut", "wise", "stripe", "instapay",
  "fawry", "vodafonecash", "pay", "authenticator", "totp", "authy", "bitwarden", "1password", "keepass", "passkey"
 );
 private static final Set<String> CAT_HEALTH = setOf(
  "shealth", "health", "medical", "clinic", "hospital", "pharma", "dexcom", "libre",
  "fitbit", "garmin", "medisafe", "mychart"
 );
 private static final Set<String> CAT_ALARM_CAL = setOf(
  "deskclock", "alarm", "alarms", "clock", "calendar"
 );
 private static final Set<String> CAT_VPN = setOf(
  "vpn", "wireguard", "openvpn", "nordvpn", "protonvpn", "tailscale"
 );
 private static final Set<String> CAT_SYSTEM_UX = setOf(
  "launcher", "inputmethod", "gboard", "honeyboard", "swiftkey", "keychain", "gms"
 );
 private static final Set<String> EXACT_PROTECTED_PKGS = setOf(
  "org.thoughtcrime.securesms",
  "com.cloudflare.onedotonedotonedotone",
  "com.google.android.apps.maps",
  "com.google.android.gms",
  "com.google.android.apps.messaging",
  "com.samsung.android.messaging",
  "com.android.mms",
  "com.google.android.apps.authenticator2",
  "com.android.deskclock",
  "com.sec.android.app.clockpackage",
  "com.google.android.calendar",
  "com.samsung.android.calendar",
  "com.sec.android.app.shealth",
  "com.whatsapp",
  "com.whatsapp.w4b",
  "org.telegram.messenger",
  "com.facebook.orca"
 );

 private static Set<String> setOf(String... items) {
  return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(items)));
 }

 /**
  * Returns a non-empty category code if the package matches a protected category
  * (calls, messaging, media, navigation, banking/auth, health/medical, alarm/calendar,
  * VPN, keyboard/launcher/GMS), or empty string otherwise.
  */
 static String protectedCategory(String pkg) {
  if (pkg == null || pkg.isEmpty()) return "unknown_pkg";
  if (AppPolicy.isCoreSystemProtected(pkg)) return "core_system";
  String lp = pkg.toLowerCase(Locale.US);
  if (EXACT_PROTECTED_PKGS.contains(lp)) {
   if (lp.contains("maps")) return "navigation";
   if (lp.contains("messaging") || lp.contains("mms") || lp.contains("whatsapp") || lp.contains("telegram") || lp.contains("orca") || lp.contains("securesms")) return "messaging";
   if (lp.contains("authenticator")) return "banking_auth";
   if (lp.contains("clock")) return "alarm_calendar";
   if (lp.contains("calendar")) return "alarm_calendar";
   if (lp.contains("shealth")) return "health";
   if (lp.contains("cloudflare")) return "vpn";
   if (lp.contains("gms")) return "system_essential";
  }
  String[] parts = lp.split("[._\\-]+");
  for (String t : parts) {
   if (t.isEmpty()) continue;
   if (CAT_CALLS.contains(t)) return "calls";
   if (CAT_MESSAGING.contains(t)) return "messaging";
   if (CAT_MEDIA.contains(t)) return "media";
   if (CAT_NAV.contains(t)) return "navigation";
   if (CAT_BANKING.contains(t)) return "banking_auth";
   if (CAT_HEALTH.contains(t)) return "health";
   if (CAT_ALARM_CAL.contains(t)) return "alarm_calendar";
   if (CAT_VPN.contains(t)) return "vpn";
   if (CAT_SYSTEM_UX.contains(t)) return "system_essential";
  }
  return "";
 }

 static ProtectionResult checkProtection(String pkg, Map<String, String> userPolicies,
                                         Set<String> wlAdded, Set<String> wlRemoved,
                                         RuntimeProtected rt) {
  if (!isSafePackageName(pkg)) {
   return new ProtectionResult(true, "invalid_package", Lang.pick("Invalid package identity.", "هوية التطبيق غير صالحة."));
  }
  if (AppPolicy.isCoreSystemProtected(pkg)) {
   return new ProtectionResult(true, "core_system", Lang.pick("Core system / telephony / self component.", "مكوّن نظام أو اتصال أساسي."));
  }
  if (wlAdded != null && wlAdded.contains(pkg)) {
   return new ProtectionResult(true, "user_whitelist", Lang.pick("Protected by user whitelist.", "محمي في قائمة المستخدم البيضاء."));
  }
  if (!AppPolicy.canAutoRestrict(pkg, userPolicies, wlAdded, wlRemoved)) {
   return new ProtectionResult(true, "user_policy", Lang.pick("Protected by user app policy.", "محمي بسياسة التطبيق المختارة."));
  }
  if (rt != null) {
   if (pkg.equals(rt.activeForegroundPkg)) {
    return new ProtectionResult(true, "active_foreground", Lang.pick("App is currently in foreground.", "التطبيق نشط حاليًا في الواجهة."));
   }
   if (rt.activeCalls.contains(pkg) || pkg.equals(rt.defaultDialer)) {
    return new ProtectionResult(true, "active_or_default_call", Lang.pick("Calling / dialer app protected.", "تطبيق المكالمات محمي."));
   }
   if (pkg.equals(rt.defaultSms)) {
    return new ProtectionResult(true, "default_sms", Lang.pick("Default SMS/messaging app protected.", "تطبيق الرسائل الافتراضي محمي."));
   }
   if (rt.activeMedia.contains(pkg)) {
    return new ProtectionResult(true, "active_media", Lang.pick("Active media playback protected.", "تشغيل الوسائط النشط محمي."));
   }
   if (rt.activeNavigation.contains(pkg)) {
    return new ProtectionResult(true, "active_navigation", Lang.pick("Active navigation app protected.", "تطبيق الملاحة النشط محمي."));
   }
   if (rt.accessibilityServices.contains(pkg)) {
    return new ProtectionResult(true, "accessibility_service", Lang.pick("Enabled accessibility service protected.", "خدمة تسهيلات الوصول محمية."));
   }
   if (rt.vpnApps.contains(pkg)) {
    return new ProtectionResult(true, "vpn_app", Lang.pick("VPN application protected.", "تطبيق VPN محمي."));
   }
   if (pkg.equals(rt.defaultIme)) {
    return new ProtectionResult(true, "default_ime", Lang.pick("Default keyboard protected.", "لوحة المفاتيح الافتراضية محمية."));
   }
   if (pkg.equals(rt.defaultLauncher)) {
    return new ProtectionResult(true, "default_launcher", Lang.pick("Default launcher protected.", "المشغّل الافتراضي محمي."));
   }
   if (rt.deviceAdmins.contains(pkg)) {
    return new ProtectionResult(true, "device_admin", Lang.pick("Device admin app protected.", "تطبيق مسؤول الجهاز محمي."));
   }
  }
  String cat = protectedCategory(pkg);
  if (!cat.isEmpty()) {
   return new ProtectionResult(true, "category_" + cat,
    Lang.pick("Protected category (" + cat + ") — never auto-restricted.", "فئة محمية (" + cat + ") — لا تُقيّد تلقائيًا."));
  }
  return new ProtectionResult(false, "", "");
 }

 /** Per-app authorization & repeated verified evidence counters (UID-bound). */
 static final class AppAuth {
  final boolean l2Authorized;
  final int l2BoundUid;
  final boolean l3OptIn;
  final int l3BoundUid;
  final int verifiedRepeatBgCount;

  AppAuth(boolean l2Authorized, int l2BoundUid, boolean l3OptIn, int l3BoundUid, int verifiedRepeatBgCount) {
   this.l2Authorized = l2Authorized;
   this.l2BoundUid = l2BoundUid;
   this.l3OptIn = l3OptIn;
   this.l3BoundUid = l3BoundUid;
   this.verifiedRepeatBgCount = Math.max(0, verifiedRepeatBgCount);
  }

  static AppAuth none() { return new AppAuth(false, -1, false, -1, 0); }
 }

 static final class GateInput {
  final String pkg;
  final int requestedLevel; // L0..L3
  final boolean emergencyStop;
  final boolean charging;
  final boolean chargingBoundary;
  final int currentUid;
  final boolean sharedUid;
  final boolean isSystemUid;
  final int uidKind;
  final int uidPackageCount;
  final BatteryStatsParser.Report stats;
  final BatteryStatsParser.AppDrain appDrain;
  final long snapshotWallMs;
  final long nowWallMs;
  final long maxEvidenceAgeMs;
  final boolean repeatReviewFlag;
  final AppAuth auth;
  final Map<String, String> userPolicies;
  final Set<String> wlAdded;
  final Set<String> wlRemoved;
  final RuntimeProtected runtime;
  final String expectedBucket; // nullable during preview
  final String liveBucket;     // nullable during preview
  final boolean ownsExistingL2; // true when escalating our own L2 "rare" to L3 "restricted"
  final String reasonSummary;

  GateInput(String pkg, int requestedLevel, boolean emergencyStop, boolean charging, boolean chargingBoundary,
            int currentUid, boolean sharedUid, boolean isSystemUid, int uidKind, int uidPackageCount,
            BatteryStatsParser.Report stats, BatteryStatsParser.AppDrain appDrain,
            long snapshotWallMs, long nowWallMs, long maxEvidenceAgeMs,
            boolean repeatReviewFlag, AppAuth auth,
            Map<String, String> userPolicies, Set<String> wlAdded, Set<String> wlRemoved,
            RuntimeProtected runtime, String expectedBucket, String liveBucket,
            boolean ownsExistingL2, String reasonSummary) {
   this.pkg = pkg;
   this.requestedLevel = requestedLevel;
   this.emergencyStop = emergencyStop;
   this.charging = charging;
   this.chargingBoundary = chargingBoundary;
   this.currentUid = currentUid;
   this.sharedUid = sharedUid;
   this.isSystemUid = isSystemUid;
   this.uidKind = uidKind;
   this.uidPackageCount = uidPackageCount;
   this.stats = stats;
   this.appDrain = appDrain;
   this.snapshotWallMs = snapshotWallMs;
   this.nowWallMs = nowWallMs;
   this.maxEvidenceAgeMs = maxEvidenceAgeMs > 0 ? maxEvidenceAgeMs : EvidenceValidator.MAX_EVIDENCE_AGE_MS;
   this.repeatReviewFlag = repeatReviewFlag;
   this.auth = auth == null ? AppAuth.none() : auth;
   this.userPolicies = userPolicies;
   this.wlAdded = wlAdded;
   this.wlRemoved = wlRemoved;
   this.runtime = runtime == null ? RuntimeProtected.empty() : runtime;
   this.expectedBucket = expectedBucket;
   this.liveBucket = liveBucket;
   this.ownsExistingL2 = ownsExistingL2;
   this.reasonSummary = reasonSummary == null ? "" : reasonSummary;
  }

  GateInput withLiveBucket(String freshBucket) {
   return new GateInput(pkg, requestedLevel, emergencyStop, charging, chargingBoundary,
    currentUid, sharedUid, isSystemUid, uidKind, uidPackageCount, stats, appDrain,
    snapshotWallMs, nowWallMs, maxEvidenceAgeMs, repeatReviewFlag, auth,
    userPolicies, wlAdded, wlRemoved, runtime, expectedBucket, freshBucket, ownsExistingL2, reasonSummary);
  }
 }

 static final class GateResult {
  final boolean allowed;
  final int requestedLevel;
  final int allowedLevel;
  final String reasonCode;
  final String reasonText;
  final String targetBucket;

  GateResult(boolean allowed, int requestedLevel, int allowedLevel,
             String reasonCode, String reasonText, String targetBucket) {
   this.allowed = allowed;
   this.requestedLevel = requestedLevel;
   this.allowedLevel = allowedLevel;
   this.reasonCode = reasonCode == null ? "" : reasonCode;
   this.reasonText = reasonText == null ? "" : reasonText;
   this.targetBucket = targetBucket == null ? "" : targetBucket;
  }
 }

 /** True when an AppDrain entry has usable per-UID background evidence (not cumulative mAh alone). */
 static boolean hasPerUidBackgroundEvidence(BatteryStatsParser.AppDrain a, boolean repeatReviewFlag) {
  if (a == null) return false;
  boolean wl = BatteryStatsParser.isMetricUsable(a.wakelockState) && a.wakelockMs >= 3 * 60_000L;
  boolean alarm = BatteryStatsParser.isMetricUsable(a.alarmState) && a.alarmWakeups >= 20;
  boolean job = BatteryStatsParser.isMetricUsable(a.jobState) && a.jobCount >= 15;
  boolean radio = BatteryStatsParser.isMetricUsable(a.radioState) && a.mobileRadioMs >= 5 * 60_000L;
  boolean bgEnergy = BatteryStatsParser.isMetricUsable(a.bgEnergyState) && a.bgMah > 0.0;
  return wl || alarm || job || radio || bgEnergy || repeatReviewFlag;
 }

 /** Fail-closed policy, identity, evidence, authorization, and live-bucket gate. */
 static GateResult evaluateGate(GateInput in) {
  if (in == null) {
   return deny(LEVEL_OBSERVE, LEVEL_OBSERVE, "null_input", Lang.pick("Missing control input.", "مدخلات التحكم مفقودة."));
  }
  if (!isSafePackageName(in.pkg)) {
   return deny(in.requestedLevel, LEVEL_OBSERVE, "invalid_package", Lang.pick("Invalid package name.", "اسم الحزمة غير صالح."));
  }
  if (in.emergencyStop) {
   return deny(in.requestedLevel, LEVEL_OBSERVE, "emergency_stop",
    Lang.pick("Emergency Stop is active — all app changes blocked.", "الإيقاف الطارئ نشط — تم حظر جميع تعديلات التطبيقات."));
  }
  if (in.requestedLevel <= LEVEL_OBSERVE) {
   return new GateResult(true, LEVEL_OBSERVE, LEVEL_OBSERVE, "observe_only",
    Lang.pick("Observe only (L0).", "مراقبة فقط (L0)."), "");
  }
  if (in.requestedLevel == LEVEL_RECOMMEND) {
   return new GateResult(true, LEVEL_RECOMMEND, LEVEL_RECOMMEND, "recommend_only",
    Lang.pick("Recommendation only (L1) — no automatic change.", "توصية فقط (L1) — بدون تعديل تلقائي."), "");
  }
  if (in.requestedLevel != LEVEL_RARE && in.requestedLevel != LEVEL_RESTRICTED) {
   return deny(in.requestedLevel, LEVEL_OBSERVE, "invalid_level",
    Lang.pick("Invalid control level requested.", "مستوى تحكم غير صالح."));
  }

  // Protection & active-app guard runs before everything else.
  ProtectionResult pr = checkProtection(in.pkg, in.userPolicies, in.wlAdded, in.wlRemoved, in.runtime);
  if (pr.isProtected) {
   return deny(in.requestedLevel, LEVEL_OBSERVE, pr.code, pr.reason);
  }
  if (in.charging || in.chargingBoundary) {
   return deny(in.requestedLevel, LEVEL_RECOMMEND, "charging_boundary",
    Lang.pick("Paused during charging or charging boundary.", "متوقف أثناء الشحن أو حدود الشحن."));
  }
  // Strict single-app UID identity check.
  if (in.currentUid < 10000 || in.currentUid >= 99000 || in.sharedUid || in.isSystemUid
      || in.uidKind != UidResolver.KIND_APP || in.uidPackageCount != 1) {
   return deny(in.requestedLevel, LEVEL_OBSERVE, "shared_or_system_uid",
    Lang.pick("Blocked: shared, system, isolated, or ambiguous UID.", "محظور: UID مشترك أو للنظام أو معزول أو غير واضح."));
  }
  // Evidence validity checks.
  if (in.stats == null || !in.stats.hasData()) {
   return deny(in.requestedLevel, LEVEL_RECOMMEND, "missing_evidence",
    Lang.pick("Missing BatteryStats evidence.", "بيانات BatteryStats غير متاحة."));
  }
  if (in.stats.truncated) {
   return deny(in.requestedLevel, LEVEL_RECOMMEND, "truncated",
    EvidenceValidator.reasonText("truncated"));
  }
  if (!in.stats.deltaVerified || !EvidenceValidator.hasVerifiedEpoch(in.stats)) {
   return deny(in.requestedLevel, LEVEL_RECOMMEND, "unverified_epoch",
    EvidenceValidator.reasonText("unverified_epoch"));
  }
  if (in.snapshotWallMs > 0L && in.nowWallMs > 0L
      && IntervalEngine.isSnapshotStale(in.snapshotWallMs, in.nowWallMs, in.maxEvidenceAgeMs)) {
   return deny(in.requestedLevel, LEVEL_RECOMMEND, "stale_evidence",
    EvidenceValidator.reasonText("stale_snapshot"));
  }
  if (in.stats.timeOnBatteryMs <= EvidenceValidator.MIN_ACTION_WINDOW_MS) {
   return deny(in.requestedLevel, LEVEL_RECOMMEND, "window_too_short",
    EvidenceValidator.reasonText("window_too_short"));
  }
  if (in.appDrain == null) {
   return deny(in.requestedLevel, LEVEL_RECOMMEND, "missing_app",
    Lang.pick("Target app missing from verified delta.", "التطبيق غير موجود في الفرق الموثّق."));
  }
  EvidenceValidator.Result ar = EvidenceValidator.validateAppForAuto(in.appDrain);
  if (!ar.eligible) {
   // Keeps single-package wakelock-only attribution (0.35) strictly at L1 recommendation.
   return deny(in.requestedLevel, LEVEL_RECOMMEND, ar.reasonCode, ar.reasonText);
  }
  if (!hasPerUidBackgroundEvidence(in.appDrain, in.repeatReviewFlag)) {
   return deny(in.requestedLevel, LEVEL_RECOMMEND, "missing_bg_evidence",
    Lang.pick("No verified per-UID background evidence (cumulative mAh alone is insufficient).", "لا توجد أدلة استنزاف خلفية موثّقة لكل UID (mAh التراكمي وحده لا يكفي)."));
  }

  // Authorization checks (UID-bound).
  if (in.requestedLevel == LEVEL_RARE) {
   if (!in.auth.l2Authorized) {
    return deny(LEVEL_RARE, LEVEL_RECOMMEND, "missing_l2_auth",
     Lang.pick("Explicit per-app L2 authorization required before setting Rare.", "يلزم تفويض صريح لكل تطبيق قبل تطبيق Rare (L2)."));
   }
   if (in.auth.l2BoundUid > 0 && in.auth.l2BoundUid != in.currentUid) {
    return deny(LEVEL_RARE, LEVEL_RECOMMEND, "identity_changed",
     Lang.pick("App UID changed since authorization — re-authorize required.", "تغيّر UID الخاص بالتطبيق بعد التفويض — يلزم إعادة التفويض."));
   }
  } else {
   // L3 requires separate strong opt-in AND repeated verified per-UID background evidence!
   if (!in.auth.l3OptIn) {
    int fallback = (in.auth.l2Authorized && (in.auth.l2BoundUid <= 0 || in.auth.l2BoundUid == in.currentUid))
     ? LEVEL_RARE : LEVEL_RECOMMEND;
    return deny(LEVEL_RESTRICTED, fallback, "missing_l3_opt_in",
     Lang.pick("Separate strong per-app L3 opt-in required for Restricted.", "يلزم موافقة منفصلة ومشددة لكل تطبيق لتفعيل Restricted (L3)."));
   }
   if (in.auth.l3BoundUid > 0 && in.auth.l3BoundUid != in.currentUid) {
    return deny(LEVEL_RESTRICTED, LEVEL_RECOMMEND, "identity_changed",
     Lang.pick("App UID changed since L3 opt-in — re-confirm required.", "تغيّر UID الخاص بالتطبيق بعد موافقة L3 — يلزم إعادة التأكيد."));
   }
   if (in.auth.verifiedRepeatBgCount < MIN_L3_VERIFIED_REPEATS) {
    return deny(LEVEL_RESTRICTED, LEVEL_RECOMMEND, "insufficient_repeated_evidence",
     String.format(Locale.US,
      Lang.pick("L3 requires ≥%d verified repeat background-drain windows (got %d).",
                "يتطلب L3 ≥%d فترات استنزاف خلفية موثّقة ومتكررة (المتاح %d)."),
      MIN_L3_VERIFIED_REPEATS, in.auth.verifiedRepeatBgCount));
   }
  }

  // Apply-time fresh bucket checks (never override manual changes).
  if (in.liveBucket != null) {
   if ("unknown".equals(in.liveBucket) || in.liveBucket.isEmpty()) {
    return deny(in.requestedLevel, LEVEL_RECOMMEND, "bucket_unreadable",
     Lang.pick("Unable to read live standby bucket — aborting safely.", "تعذّرت قراءة حالة standby bucket الحالية — تم الإلغاء بأمان."));
   }
   if (in.expectedBucket != null && !in.expectedBucket.isEmpty() && !in.liveBucket.equals(in.expectedBucket)) {
    return deny(in.requestedLevel, LEVEL_RECOMMEND, "manual_bucket_override",
     Lang.pick("Standby bucket changed since preview/plan — refusing to override.", "تغيّرت حالة التطبيق منذ المعاينة — تم رفض الكتابة فوقها."));
   }
   boolean allowedSource = isReversibleSourceBucket(in.liveBucket)
    || (in.requestedLevel == LEVEL_RESTRICTED && in.ownsExistingL2 && "rare".equals(in.liveBucket));
   if (!allowedSource) {
    return deny(in.requestedLevel, LEVEL_RECOMMEND, "bucket_not_eligible",
     Lang.pick("Current bucket (" + in.liveBucket + ") is not eligible for automated change.", "الحالة الحالية (" + in.liveBucket + ") غير مؤهلة للتغيير التلقائي."));
   }
  }

  String target = bucketForLevel(in.requestedLevel);
  return new GateResult(true, in.requestedLevel, in.requestedLevel, "ok",
   Lang.pick("Eligible for " + target + " (" + levelLabel(in.requestedLevel) + ").", "مؤهل لتطبيق " + target + " (" + levelLabel(in.requestedLevel) + ")."),
   target);
 }

 private static GateResult deny(int req, int allowed, String code, String msg) {
  return new GateResult(false, req, allowed, code, msg, "");
 }

 /** Durable ownership record persisted BEFORE any standby bucket write or rollback. */
 static final class OwnershipRecord {
  final String pkg;
  final int uid;
  final String prevBucket;   // original reversible bucket (active/working_set/frequent)
  final String targetBucket; // rare / restricted
  final int level;           // LEVEL_RARE (2) or LEVEL_RESTRICTED (3)
  final String state;        // OWN_*
  final long updatedAt;
  final String reason;

  OwnershipRecord(String pkg, int uid, String prevBucket, String targetBucket,
                  int level, String state, long updatedAt, String reason) {
   this.pkg = pkg == null ? "" : pkg;
   this.uid = uid;
   this.prevBucket = prevBucket == null ? "" : prevBucket;
   this.targetBucket = targetBucket == null ? "" : targetBucket;
   this.level = level;
   this.state = state == null ? "" : state;
   this.updatedAt = updatedAt;
   this.reason = reason == null ? "" : reason;
  }

  OwnershipRecord withState(String newState, long ts) {
   return new OwnershipRecord(pkg, uid, prevBucket, targetBucket, level, newState, ts, reason);
  }

  String encode() {
   String cleanReason = reason.replace('|', '/').replace('\n', ' ').replace('\r', ' ');
   return pkg + "|" + uid + "|" + prevBucket + "|" + targetBucket + "|" + level + "|" + state + "|" + updatedAt + "|" + cleanReason;
  }

  static OwnershipRecord decode(String raw) {
   if (raw == null || raw.isEmpty()) return null;
   String[] p = raw.split("\\|", 8);
   if (p.length < 7 || !isSafePackageName(p[0])) return null;
   try {
    int uid = Integer.parseInt(p[1]);
    int lvl = Integer.parseInt(p[4]);
    long ts = Long.parseLong(p[6]);
    String reason = p.length >= 8 ? p[7] : "";
    return new OwnershipRecord(p[0], uid, p[2], p[3], lvl, p[5], ts, reason);
   } catch (NumberFormatException ignored) {
    return null;
   }
  }
 }

 static final class MutationOutcome {
  final boolean ok;
  final String code;
  final String message;
  final OwnershipRecord record;
  final String observedBucket;

  MutationOutcome(boolean ok, String code, String message, OwnershipRecord record, String observedBucket) {
   this.ok = ok;
   this.code = code == null ? "" : code;
   this.message = message == null ? "" : message;
   this.record = record;
   this.observedBucket = observedBucket == null ? "" : observedBucket;
  }
 }

 static final class RecoveryReport {
  final int promotedApplied;
  final int cleanedUnapplied;
  final int restored;
  final int manualConflicts;
  final int deferred;

  RecoveryReport(int promotedApplied, int cleanedUnapplied, int restored, int manualConflicts, int deferred) {
   this.promotedApplied = promotedApplied;
   this.cleanedUnapplied = cleanedUnapplied;
   this.restored = restored;
   this.manualConflicts = manualConflicts;
   this.deferred = deferred;
  }
 }

 /** Abstraction over live Shizuku reads/writes and synchronous durable ownership storage. */
 interface MutationBackend {
  String readBucketFresh(String pkg);       // MUST bypass CommandCache
  boolean writeBucket(String pkg, String bucketArg);
  boolean persistOwnership(OwnershipRecord rec); // MUST commit synchronously; false aborts write
  boolean removeOwnership(String pkg);
  OwnershipRecord loadOwnership(String pkg);
  List<OwnershipRecord> loadAllOwnership();
  boolean isEmergencyStop();
  long nowMs();
  GateResult recheckGate(GateInput input, String liveFreshBucket);
  void onRecoveredApplied(OwnershipRecord rec);
  void onLog(String action, boolean ok, String detail);
 }

 /**
  * Serialized fail-closed mutation coordinator for apply, rollback, and process-death recovery.
  */
 static final class MutationCoordinator {
  private final Object lock = new Object();
  private final MutationBackend backend;

  MutationCoordinator(MutationBackend backend) {
   this.backend = backend;
  }

  MutationOutcome apply(GateInput input, String expectedBucket) {
   synchronized (lock) {
    if (input == null || !isSafePackageName(input.pkg)) {
     return new MutationOutcome(false, "invalid_package", Lang.pick("Invalid package.", "تطبيق غير صالح."), null, "");
    }
    if (backend.isEmergencyStop()) {
     return new MutationOutcome(false, "emergency_stop", Lang.pick("Emergency Stop active.", "الإيقاف الطارئ نشط."), null, "");
    }
    OwnershipRecord existing = backend.loadOwnership(input.pkg);
    if (existing != null && OWN_MANUAL_CONFLICT.equals(existing.state)) {
     return new MutationOutcome(false, "manual_conflict",
      Lang.pick("Manual change detected earlier — refusing to override.", "رُصد تعديل يدوي سابق — تم رفض الكتابة فوقه."),
      existing, "");
    }
    boolean ownsL2 = existing != null && OWN_APPLIED.equals(existing.state) && existing.level == LEVEL_RARE;
    String liveBefore = backend.readBucketFresh(input.pkg);
    if ("unknown".equals(liveBefore) || liveBefore == null || liveBefore.isEmpty()) {
     return new MutationOutcome(false, "bucket_unreadable",
      Lang.pick("Could not read fresh standby bucket.", "تعذّرت قراءة حالة التطبيق الحالية."),
      existing, "unknown");
    }
    String effectiveExpected = (expectedBucket != null && !expectedBucket.isEmpty()) ? expectedBucket : liveBefore;
    GateInput recheckIn = new GateInput(
     input.pkg, input.requestedLevel, backend.isEmergencyStop() || input.emergencyStop,
     input.charging, input.chargingBoundary,
     input.currentUid, input.sharedUid, input.isSystemUid, input.uidKind, input.uidPackageCount,
     input.stats, input.appDrain, input.snapshotWallMs, input.nowWallMs, input.maxEvidenceAgeMs,
     input.repeatReviewFlag, input.auth, input.userPolicies, input.wlAdded, input.wlRemoved,
     input.runtime, effectiveExpected, liveBefore, ownsL2, input.reasonSummary
    );
    GateResult gate = backend.recheckGate(recheckIn, liveBefore);
    if (gate == null || !gate.allowed || gate.targetBucket.isEmpty()) {
     String code = gate == null ? "gate_failed" : gate.reasonCode;
     String msg = gate == null ? Lang.pick("Blocked by safety gate.", "محظور بواسطة بوابة الأمان.") : gate.reasonText;
     backend.onLog("deny " + input.pkg, false, code);
     return new MutationOutcome(false, code, msg, existing, liveBefore);
    }

    String truePrev = (ownsL2 && isReversibleSourceBucket(existing.prevBucket)) ? existing.prevBucket : liveBefore;
    if (!isReversibleSourceBucket(truePrev)) {
     return new MutationOutcome(false, "bucket_not_eligible",
      Lang.pick("Original bucket is not safely reversible.", "الحالة الأصلية غير قابلة للاسترجاع الآمن."),
      existing, liveBefore);
    }

    long now = backend.nowMs();
    OwnershipRecord pending = new OwnershipRecord(
     input.pkg, input.currentUid, truePrev, gate.targetBucket,
     input.requestedLevel, OWN_PENDING_WRITE, now, input.reasonSummary
    );
    // CRITICAL: persist ownership synchronously BEFORE any system mutation!
    if (!backend.persistOwnership(pending)) {
     backend.onLog("abort_persist " + input.pkg, false, "ownership_persist_failed");
     return new MutationOutcome(false, "ownership_persist_failed",
      Lang.pick("Failed to persist ownership record — aborted before changing app.", "فشل حفظ سجل الملكية — تم الإلغاء قبل تعديل التطبيق."),
      null, liveBefore);
    }
    if (backend.isEmergencyStop()) {
     backend.removeOwnership(input.pkg);
     return new MutationOutcome(false, "emergency_stop", Lang.pick("Emergency Stop active.", "الإيقاف الطارئ نشط."), null, liveBefore);
    }

    boolean writeOk = backend.writeBucket(input.pkg, gate.targetBucket);
    // CRITICAL: fresh post-write read bypassing cache!
    String liveAfter = backend.readBucketFresh(input.pkg);
    if (gate.targetBucket.equals(liveAfter)) {
     OwnershipRecord applied = pending.withState(OWN_APPLIED, backend.nowMs());
     backend.persistOwnership(applied);
     backend.onLog("apply " + input.pkg + "->" + gate.targetBucket, true, "verified");
     return new MutationOutcome(true, "applied",
      Lang.pick("Applied " + gate.targetBucket + " and verified fresh ✓", "تم تطبيق " + gate.targetBucket + " والتحقق المباشر ✓"),
      applied, liveAfter);
    }
    if (!writeOk && liveBefore.equals(liveAfter)) {
     backend.removeOwnership(input.pkg);
     backend.onLog("write_fail " + input.pkg, false, "bucket_unchanged");
     return new MutationOutcome(false, "write_failed",
      Lang.pick("Write failed — app bucket unchanged.", "فشل التطبيق — بقيت حالة التطبيق كما هي."),
      null, liveAfter);
    }
    if (liveBefore.equals(liveAfter)) {
     backend.removeOwnership(input.pkg);
     backend.onLog("verify_fail " + input.pkg, false, "bucket_unchanged");
     return new MutationOutcome(false, "verify_failed",
      Lang.pick("Post-write check did not confirm change.", "لم يؤكد التحقق بعد الكتابة تطبيق التغيير."),
      null, liveAfter);
    }
    // Ambiguous / unreadable post-write state: keep OWN_PENDING_WRITE for process-death recovery!
    backend.onLog("pending_ambiguous " + input.pkg, false, "after=" + liveAfter);
    return new MutationOutcome(false, "verify_pending",
     Lang.pick("Write outcome unconfirmed — kept pending record for safe recovery.", "نتيجة الكتابة غير مؤكدة — تم حفظ السجل للاسترداد الآمن."),
     pending, liveAfter);
   }
  }

  MutationOutcome rollback(String pkg, String reason) {
   synchronized (lock) {
    if (!isSafePackageName(pkg)) {
     return new MutationOutcome(false, "invalid_package", Lang.pick("Invalid package.", "تطبيق غير صالح."), null, "");
    }
    OwnershipRecord rec = backend.loadOwnership(pkg);
    if (rec == null || !isReversibleSourceBucket(rec.prevBucket)) {
     return new MutationOutcome(false, "no_ownership",
      Lang.pick("No reversible ownership record found.", "لا يوجد سجل ملكية قابل للاسترجاع."), rec, "");
    }
    String liveBefore = backend.readBucketFresh(pkg);
    if ("unknown".equals(liveBefore) || liveBefore == null || liveBefore.isEmpty()) {
     return new MutationOutcome(false, "bucket_unreadable",
      Lang.pick("Could not read fresh standby bucket.", "تعذّرت قراءة حالة التطبيق الحالية."), rec, "unknown");
    }
    if (rec.prevBucket.equals(liveBefore)) {
     backend.removeOwnership(pkg);
     backend.onLog("already_restored " + pkg, true, rec.prevBucket);
     return new MutationOutcome(true, "already_restored",
      Lang.pick("Already restored to " + rec.prevBucket + ".", "التطبيق مسترجع بالفعل إلى " + rec.prevBucket + "."),
      null, liveBefore);
    }
    if (!rec.targetBucket.equals(liveBefore)) {
     OwnershipRecord conflict = rec.withState(OWN_MANUAL_CONFLICT, backend.nowMs());
     backend.persistOwnership(conflict);
     backend.onLog("manual_conflict " + pkg, false, "expected=" + rec.targetBucket + " live=" + liveBefore);
     return new MutationOutcome(false, "manual_conflict",
      Lang.pick("Bucket was changed manually (" + liveBefore + ") — refusing to overwrite.", "تم تغيير الحالة يدويًا (" + liveBefore + ") — تم رفض الكتابة فوقها."),
      conflict, liveBefore);
    }

    String numeric = numericBucket(rec.prevBucket);
    if (numeric.isEmpty()) {
     return new MutationOutcome(false, "invalid_prev_bucket", Lang.pick("Invalid original bucket.", "الحالة الأصلية غير صالحة."), rec, liveBefore);
    }
    OwnershipRecord pendingRb = rec.withState(OWN_PENDING_ROLLBACK, backend.nowMs());
    if (!backend.persistOwnership(pendingRb)) {
     return new MutationOutcome(false, "ownership_persist_failed",
      Lang.pick("Could not record pending rollback — aborted safely.", "تعذر حفظ حالة التراجع — تم الإلغاء بأمان."),
      rec, liveBefore);
    }
    boolean ok = backend.writeBucket(pkg, numeric);
    String liveAfter = backend.readBucketFresh(pkg);
    if (rec.prevBucket.equals(liveAfter)) {
     backend.removeOwnership(pkg);
     backend.onLog("rollback " + pkg + "->" + rec.prevBucket, true, reason == null ? "" : reason);
     return new MutationOutcome(true, "restored",
      Lang.pick("Restored to " + rec.prevBucket + " and verified fresh ✓", "تم الاسترجاع إلى " + rec.prevBucket + " والتحقق المباشر ✓"),
      null, liveAfter);
    }
    if (rec.targetBucket.equals(liveAfter)) {
     OwnershipRecord failed = rec.withState(OWN_ROLLBACK_FAILED, backend.nowMs());
     backend.persistOwnership(failed);
     backend.onLog("rollback_fail " + pkg, false, "ok=" + ok);
     return new MutationOutcome(false, "rollback_failed",
      Lang.pick("Rollback failed — ownership kept for retry.", "فشل التراجع — تم الاحتفاظ بالملكية لإعادة المحاولة."),
      failed, liveAfter);
    }
    if ("unknown".equals(liveAfter) || liveAfter == null || liveAfter.isEmpty()) {
     return new MutationOutcome(false, "rollback_pending",
      Lang.pick("Rollback unconfirmed — kept pending for recovery.", "التراجع غير مؤكد — محفوظ للاسترداد."),
      pendingRb, "unknown");
    }
    OwnershipRecord conflict = rec.withState(OWN_MANUAL_CONFLICT, backend.nowMs());
    backend.persistOwnership(conflict);
    return new MutationOutcome(false, "manual_conflict",
     Lang.pick("Bucket changed externally during rollback (" + liveAfter + ").", "تغيّرت الحالة خارجيًا أثناء التراجع (" + liveAfter + ")."),
     conflict, liveAfter);
   }
  }

  RecoveryReport recoverPending() {
   synchronized (lock) {
    int promoted = 0, cleaned = 0, restored = 0, conflicts = 0, deferred = 0;
    List<OwnershipRecord> all = backend.loadAllOwnership();
    if (all == null || all.isEmpty()) return new RecoveryReport(0, 0, 0, 0, 0);
    for (OwnershipRecord rec : all) {
     if (rec == null || !isSafePackageName(rec.pkg)) continue;
     if (OWN_APPLIED.equals(rec.state) || OWN_MANUAL_CONFLICT.equals(rec.state)) continue;
     String live = backend.readBucketFresh(rec.pkg);
     if ("unknown".equals(live) || live == null || live.isEmpty()) { deferred++; continue; }

     if (OWN_PENDING_WRITE.equals(rec.state)) {
      if (rec.targetBucket.equals(live)) {
       OwnershipRecord applied = rec.withState(OWN_APPLIED, backend.nowMs());
       if (backend.persistOwnership(applied)) {
        backend.onRecoveredApplied(applied);
        promoted++;
       } else {
        deferred++;
       }
      } else if (rec.prevBucket.equals(live)) {
       backend.removeOwnership(rec.pkg);
       cleaned++;
      } else {
       backend.persistOwnership(rec.withState(OWN_MANUAL_CONFLICT, backend.nowMs()));
       conflicts++;
      }
     } else if (OWN_PENDING_ROLLBACK.equals(rec.state) || OWN_ROLLBACK_FAILED.equals(rec.state)) {
      if (rec.prevBucket.equals(live)) {
       backend.removeOwnership(rec.pkg);
       restored++;
      } else if (rec.targetBucket.equals(live)) {
       MutationOutcome rb = rollback(rec.pkg, "crash_recovery");
       if (rb.ok) restored++;
       else if ("manual_conflict".equals(rb.code)) conflicts++;
       else deferred++;
      } else {
       backend.persistOwnership(rec.withState(OWN_MANUAL_CONFLICT, backend.nowMs()));
       conflicts++;
      }
     }
    }
    return new RecoveryReport(promoted, cleaned, restored, conflicts, deferred);
   }
  }
 }

 static String buildPreview(GateInput in, GateResult res, String liveBucket) {
  if (in == null || res == null) return "";
  StringBuilder sb = new StringBuilder();
  sb.append(in.pkg);
  if (in.currentUid > 0) sb.append(" (UID ").append(in.currentUid).append(")");
  sb.append("\n• ").append(Lang.pick("Level: ", "المستوى: ")).append(levelLabel(in.requestedLevel));
  if (liveBucket != null && !liveBucket.isEmpty()) {
   sb.append("\n• ").append(Lang.pick("Standby bucket: ", "حالة السكون: ")).append(liveBucket);
   if (!res.targetBucket.isEmpty()) sb.append(" → ").append(res.targetBucket);
  }
  if (in.appDrain != null) {
   sb.append(String.format(Locale.US, Lang.pick("\n• Attribution: %.2f (min auto %.2f)", "\n• ثقة النسبة: %.2f (الحد الأدنى %.2f)"),
    in.appDrain.attributionScore, EvidenceValidator.MIN_AUTO_ATTRIBUTION));
  }
  sb.append("\n• ").append(Lang.pick("Verified repeat windows: ", "فترات التحقق المتكررة: "))
    .append(in.auth.verifiedRepeatBgCount).append("/").append(MIN_L3_VERIFIED_REPEATS);
  if (!in.reasonSummary.isEmpty()) {
   sb.append("\n• ").append(Lang.pick("Evidence: ", "الأدلة: ")).append(in.reasonSummary);
  }
  if (res.allowed) {
   sb.append("\n\n").append(Lang.pick(
    "Background notifications or sync for this app may be delayed. You can Undo anytime (manual changes are never overwritten).",
    "قد تتأخر إشعارات أو مزامنة هذا التطبيق في الخلفية. يمكنك التراجع في أي وقت (لا تُستبدل التغييرات اليدوية)."
   ));
  } else {
   sb.append("\n\n").append(Lang.pick("Blocked: ", "محظور: ")).append(res.reasonText);
  }
  return sb.toString();
 }

 static String rootlessAdvice(String pkg) {
  String name = (pkg == null || pkg.isEmpty()) ? Lang.pick("the app", "التطبيق") : pkg;
  return Lang.pick(
   "Shizuku is not active (rootless mode). No automatic Standby Bucket change was made.\n\nManual step: Open App Info for " + name + " → Battery → choose Optimized or Restricted. Undo anytime in the same screen.",
   "Shizuku غير نشط (الوضع بدون روت). لم يُجرَ أي تعديل تلقائي على Standby Bucket.\n\nخطوة يدوية: افتح معلومات التطبيق لـ " + name + " ← البطارية ← اختر محسّن أو مقيّد. يمكنك التراجع من نفس الشاشة."
  );
 }
}
