package eg.kareem.pulse;

import java.util.*;

/**
 * Pure Java SmartWhitelist v3.0.
 * Protects ONLY essential Android OS/emergency/telephony/SystemUI/PulseK/Shizuku integrity
 * by default — plus explicit user-chosen exceptions. Ordinary apps (WhatsApp, Samsung Health,
 * Instagram, Facebook, Telegram, Gmail, Calendar, Medical, Fitness) are NOT auto-whitelisted.
 */
class SmartWhitelist {
 static final Set<String> DEFAULT_PACKAGES = AppPolicy.CORE_INTEGRITY;

 static boolean isDefaultProtected(String pkg, String label) {
  return AppPolicy.isCoreSystemProtected(pkg);
 }

 static boolean isProtected(String pkg, String label, Set<String> userAdded, Set<String> userRemoved) {
  if (AppPolicy.isCoreSystemProtected(pkg)) return true;
  if (userAdded != null && userAdded.contains(pkg)) return true;
  if (userRemoved != null && userRemoved.contains(pkg)) return false;
  return false;
 }

 static String reason(String pkg, String label) {
  if (pkg == null) return Lang.pick("System","نظام");
  if (AppPolicy.isCoreSystemProtected(pkg)) {
   if (pkg.contains("pulse")) return Lang.pick("Plus Ultra itself","Plus Ultra نفسه");
   if (pkg.contains("shizuku")) return Lang.pick("Shizuku bridge","جسر Shizuku");
   if (pkg.contains("emergency")) return Lang.pick("Emergency","الطوارئ");
   if (pkg.contains("dialer") || pkg.contains("incall") || pkg.contains("telecom")) return Lang.pick("Core telephony","الاتصالات الأساسية");
   return Lang.pick("Core system integrity","تكامل النظام الأساسي");
  }
  return Lang.pick("User-selected exception","استثناء يختاره المستخدم");
 }
}
