package eg.kareem.pulse;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

/**
 * Dynamically reads the installed versionName and versionCode from PackageManager
 * so diagnostic reports and UI headers never show stale hardcoded versions.
 */
class AppVersion {
 static String name(Context c) {
  if (c == null) return "3.5.1-beta";
  try {
   PackageInfo pi = getInfo(c);
   return pi != null && pi.versionName != null ? pi.versionName : "3.5.1-beta";
  } catch (Exception ignored) {
   return "3.5.1-beta";
  }
 }

 static long code(Context c) {
  if (c == null) return 20L;
  try {
   PackageInfo pi = getInfo(c);
   if (pi == null) return 20L;
   return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
  } catch (Exception ignored) {
   return 20L;
  }
 }

 static String label(Context c) {
  return "Plus Ultra " + name(c) + " (build " + code(c) + ")";
 }

 @SuppressWarnings("deprecation")
 private static PackageInfo getInfo(Context c) throws PackageManager.NameNotFoundException {
  PackageManager pm = c.getPackageManager();
  if (Build.VERSION.SDK_INT >= 33) {
   return pm.getPackageInfo(c.getPackageName(), PackageManager.PackageInfoFlags.of(0));
  }
  return pm.getPackageInfo(c.getPackageName(), 0);
 }
}
