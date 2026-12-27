package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java user-controlled Application Policy model (v3.0).
 * 7 user policies: auto, protected, manual, restricted, no_exp, monitor, temp_restrict.
 * Strict v3.0 requirement: NO ordinary third-party apps (Samsung Health, WhatsApp, Instagram,
 * Facebook, Telegram, Gmail, Calendar, Medical, Appointment, Social, Fitness) are auto-protected.
 * Only critical Android OS/telephony/emergency/System UI/self integrity packages remain shielded.
 */
class AppPolicy {
 static final String AUTO_MANAGED = "auto";
 static final String PROTECTED = "protected";
 static final String MANUAL = "manual";
 static final String RESTRICTED = "restricted";
 static final String EXCLUDED_EXPERIMENTS = "no_exp";
 static final String MONITOR_ONLY = "monitor";
 static final String TEMP_RESTRICT = "temp_restrict";

 static final Set<String> CORE_INTEGRITY = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
  "android",
  "com.android.systemui",
  "com.android.server.telecom",
  "com.android.incallui",
  "com.samsung.android.incallui",
  "com.android.dialer",
  "com.samsung.android.dialer",
  "com.google.android.dialer",
  "com.android.emergency",
  "com.samsung.android.emergency",
  "com.samsung.android.kgclient",
  "eg.kareem.pulse.save",
  "moe.shizuku.privileged.api"
 )));

 static boolean isCoreSystemProtected(String pkg) {
  return pkg == null || pkg.isEmpty() || CORE_INTEGRITY.contains(pkg);
 }

 static boolean isValidPolicy(String policy) {
  return AUTO_MANAGED.equals(policy) || PROTECTED.equals(policy) || MANUAL.equals(policy)
   || RESTRICTED.equals(policy) || EXCLUDED_EXPERIMENTS.equals(policy)
   || MONITOR_ONLY.equals(policy) || TEMP_RESTRICT.equals(policy);
 }

 static String effectivePolicy(String pkg, Map<String, String> userPolicies,
                               Set<String> legacyAdded, Set<String> legacyRemoved) {
  if (isCoreSystemProtected(pkg)) return PROTECTED;
  if (userPolicies != null && userPolicies.containsKey(pkg)) {
   String p = userPolicies.get(pkg);
   if (isValidPolicy(p)) return p;
  }
  if (legacyAdded != null && legacyAdded.contains(pkg)) return PROTECTED;
  if (legacyRemoved != null && legacyRemoved.contains(pkg)) return AUTO_MANAGED;
  return AUTO_MANAGED;
 }

 static boolean canAutoRestrict(String pkg, Map<String, String> userPolicies,
                                Set<String> legacyAdded, Set<String> legacyRemoved) {
  String eff = effectivePolicy(pkg, userPolicies, legacyAdded, legacyRemoved);
  return AUTO_MANAGED.equals(eff) || RESTRICTED.equals(eff) || TEMP_RESTRICT.equals(eff);
 }

 static boolean canExperiment(String pkg, Map<String, String> userPolicies,
                              Set<String> legacyAdded, Set<String> legacyRemoved) {
  String eff = effectivePolicy(pkg, userPolicies, legacyAdded, legacyRemoved);
  return AUTO_MANAGED.equals(eff);
 }

 static String labelAr(String policy) {
  if (PROTECTED.equals(policy)) return Lang.pick("Fully protected","محمي بالكامل");
  if (MANUAL.equals(policy)) return Lang.pick("Manual control only","تحكم يدوي فقط");
  if (RESTRICTED.equals(policy)) return Lang.pick("Restricted","مقيّد");
  if (EXCLUDED_EXPERIMENTS.equals(policy)) return Lang.pick("Excluded from experiments","مستثنى من التجارب");
  if (MONITOR_ONLY.equals(policy)) return Lang.pick("Monitor only","مراقبة فقط");
  if (TEMP_RESTRICT.equals(policy)) return Lang.pick("Temporary restriction","تقييد مؤقت");
  return Lang.pick("Auto-managed","إدارة تلقائية");
 }
}
