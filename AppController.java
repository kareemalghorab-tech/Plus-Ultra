package eg.kareem.pulse;

import android.content.*;
import android.net.Uri;
import android.provider.Settings;
import java.util.*;

/**
 * Safe per-app background control backed by Native Shizuku when available,
 * with a hard SmartWhitelist guard and exact previous-bucket restoration.
 */
class AppController {
 private static final String WL_PREFS = "whitelist";

 static Set<String> getUserAddedWhitelist(Context c) {
  return new HashSet<>(c.getSharedPreferences(WL_PREFS, 0).getStringSet("added", Collections.emptySet()));
 }

 static Set<String> getUserRemovedWhitelist(Context c) {
  return new HashSet<>(c.getSharedPreferences(WL_PREFS, 0).getStringSet("removed", Collections.emptySet()));
 }

 static boolean isProtected(Context c, String pkg) {
  String label = pkg;
  try {
   label = c.getPackageManager().getApplicationLabel(c.getPackageManager().getApplicationInfo(pkg, 0)).toString();
  } catch (Exception ignored) {
  }
  return SmartWhitelist.isProtected(pkg, label, getUserAddedWhitelist(c), getUserRemovedWhitelist(c));
 }

 static void setUserProtected(Context c, String pkg, boolean protect) {
  SharedPreferences sp = c.getSharedPreferences(WL_PREFS, 0);
  Set<String> added = getUserAddedWhitelist(c);
  Set<String> removed = getUserRemovedWhitelist(c);
  if (protect) {
   added.add(pkg);
   removed.remove(pkg);
  } else {
   added.remove(pkg);
   removed.add(pkg);
  }
  sp.edit().putStringSet("added", added).putStringSet("removed", removed).apply();
 }

 static void replaceWhitelist(Context c, Set<String> added, Set<String> removed) {
  c.getSharedPreferences(WL_PREFS, 0).edit()
   .putStringSet("added", added == null ? new HashSet<String>() : new HashSet<>(added))
   .putStringSet("removed", removed == null ? new HashSet<String>() : new HashSet<>(removed))
   .apply();
 }

 private static final String POL_PREFS = "app_policies";

 static Map<String, String> getAllPolicies(Context c) {
  Map<String, String> out = new LinkedHashMap<>();
  for (Map.Entry<String, ?> e : c.getSharedPreferences(POL_PREFS, 0).getAll().entrySet()) {
   if (e.getValue() instanceof String && AppPolicy.isValidPolicy((String) e.getValue())) {
    out.put(e.getKey(), (String) e.getValue());
   }
  }
  return out;
 }

 static String getPolicy(Context c, String pkg) {
  return AppPolicy.effectivePolicy(pkg, getAllPolicies(c), getUserAddedWhitelist(c), getUserRemovedWhitelist(c));
 }

 static void setPolicy(Context c, String pkg, String policy) {
  if (pkg == null || pkg.isEmpty() || !AppPolicy.isValidPolicy(policy)) return;
  if (AppPolicy.isCoreSystemProtected(pkg)) return;
  c.getSharedPreferences(POL_PREFS, 0).edit().putString(pkg, policy).apply();
  if (AppPolicy.PROTECTED.equals(policy)) setUserProtected(c, pkg, true);
  else if (AppPolicy.AUTO_MANAGED.equals(policy) || AppPolicy.RESTRICTED.equals(policy)) setUserProtected(c, pkg, false);
 }

 static void replacePolicies(Context c, Map<String, String> map) {
  SharedPreferences.Editor ed = c.getSharedPreferences(POL_PREFS, 0).edit().clear();
  if (map != null) {
   for (Map.Entry<String, String> e : map.entrySet()) {
    if (e.getKey() != null && AppPolicy.isValidPolicy(e.getValue())) ed.putString(e.getKey(), e.getValue());
   }
  }
  ed.apply();
 }

 static boolean isSafePackageName(String pkg) {
  return pkg != null && pkg.matches("[a-zA-Z0-9_.]+");
 }

 static String bucketName(String raw) {
  if (raw == null) return "unknown";
  String s = raw.trim().toLowerCase(Locale.US);
  if (s.equals("5") || s.contains("exempted")) return "exempted";
  if (s.equals("10") || s.contains("active")) return "active";
  if (s.equals("20") || s.contains("working_set")) return "working_set";
  if (s.equals("30") || s.contains("frequent")) return "frequent";
  if (s.equals("40") || s.contains("rare")) return "rare";
  if (s.equals("45") || s.contains("restricted")) return "restricted";
  return "unknown";
 }

 static String getStandbyBucket(Context c, String pkg) {
  if (!isSafePackageName(pkg) || !ShizukuBridge.hasShizukuPermission(c)) return "unknown";
  ShizukuBridge.CmdResult r = ShizukuBridge.exec(c, new String[]{"am", "get-standby-bucket", pkg}, false);
  return r.ok ? bucketName(r.output) : "unknown";
 }

 /**
  * Applies gradual restriction (level 1 = rare, level 2 = restricted).
  * Hard-refuses any package protected by SmartWhitelist.
  */
 static boolean restrictApp(Context c, String pkg, int level,String expected) {
  if (Main.prefs(c).getBoolean("autopilot_stop",false)||!isSafePackageName(pkg) || isProtected(c, pkg)||!AppPolicy.canAutoRestrict(pkg,getAllPolicies(c),getUserAddedWhitelist(c),getUserRemovedWhitelist(c))) return false;
  if (!ShizukuBridge.hasShizukuPermission(c)) return false;
  if(level!=1&&level!=2)return false;
  try{
   android.content.pm.PackageManager pm=c.getPackageManager();
   android.content.pm.PackageInfo info=pm.getPackageInfo(pkg,0);
   if(info.applicationInfo==null||info.sharedUserId!=null||info.applicationInfo.uid<10000||info.applicationInfo.uid>=99000)return false;
   String[] packages=pm.getPackagesForUid(info.applicationInfo.uid);
   if(packages==null||packages.length!=1||!pkg.equals(packages[0]))return false;
  }catch(Exception unavailable){return false;}
  String before=getStandbyBucket(c,pkg);
  if(!before.equals(expected)||!java.util.Arrays.asList("active","working_set","frequent").contains(before))return false;
  if(Main.prefs(c).getBoolean("autopilot_stop",false))return false;
  String targetBucket = level >= 2 ? "restricted" : "rare";
  ShizukuBridge.CmdResult r1 = ShizukuBridge.exec(c, new String[]{"am", "set-standby-bucket", pkg, targetBucket}, false);
  if (!r1.ok) return false;
  return targetBucket.equals(getStandbyBucket(c,pkg));
 }
 static boolean restoreApp(Context c,String pkg,String prevBucket,int level){
  if(!isSafePackageName(pkg)||!java.util.Arrays.asList("active","working_set","frequent").contains(prevBucket))return false;
  String cur=getStandbyBucket(c,pkg);
  if(prevBucket.equals(cur))return true;
  if(!(level==1?"rare":"restricted").equals(cur))return false;
  String target="working_set".equals(prevBucket)?"20":"active".equals(prevBucket)?"10":"30";
  return ShizukuBridge.exec(c,new String[]{"am","set-standby-bucket",pkg,target},false).ok&&prevBucket.equals(getStandbyBucket(c,pkg));
 }
 static Intent appInfoIntent(String pkg) {
  return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
 }
}
