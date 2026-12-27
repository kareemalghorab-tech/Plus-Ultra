package eg.kareem.pulse;

import android.app.AppOpsManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import java.util.*;

/**
 * Applies and restores Reddit-recommended Android / Samsung battery tips safely.
 * Always reads before writing, verifies after writing, saves exact originals for
 * one-tap restore, and gracefully falls back to settings shortcuts when Android
 * restricts direct modification.
 */
class TipsEngine {
 static final String PREFS = "tips_state";
 static final String MISSING = "__MISSING__";
 static final String ADB_GRANT_CMD = "adb shell pm grant eg.kareem.pulse.save android.permission.WRITE_SECURE_SETTINGS";

 static final int SCOPE_SYSTEM = 0;
 static final int SCOPE_GLOBAL = 1;
 static final int SCOPE_SECURE = 2;
 static final int SCOPE_MANUAL = 3;

 static final int PERM_NONE = 0;
 static final int PERM_WRITE_SETTINGS = 1;
 static final int PERM_WRITE_SECURE = 2;

 static final int STATUS_APPLIED = 0;
 static final int STATUS_READY = 1;
 static final int STATUS_NEEDS_WRITE = 2;
 static final int STATUS_NEEDS_SECURE = 3;
 static final int STATUS_UNSUPPORTED = 4;
 static final int STATUS_USER_CHANGED = 5;
 static final int STATUS_MANUAL = 6;
 static final int STATUS_MANAGED_BY_SAVER = 7;

 static class SettingSpec {
  final int scope;
  final String key;
  final String target;
  final boolean requireExisting;

  SettingSpec(int scope, String key, String target, boolean requireExisting) {
   this.scope = scope;
   this.key = key;
   this.target = target;
   this.requireExisting = requireExisting;
  }
 }

 static class Tip {
  final String id;
  final String title;
  final String why;
  final int permission;
  final boolean optInAggressive;
  final SettingSpec[] specs;
  final String settingsAction; // optional Settings.ACTION_* shortcut
  final String fallbackUrl;    // optional external URL (e.g. Samsung guide)

  Tip(String id, String title, String why, int permission, boolean optInAggressive,
      SettingSpec[] specs, String settingsAction, String fallbackUrl) {
   this.id = id;
   this.title = title;
   this.why = why;
   this.permission = permission;
   this.optInAggressive = optInAggressive;
   this.specs = specs;
   this.settingsAction = settingsAction;
   this.fallbackUrl = fallbackUrl;
  }

  boolean isManual() {
   return specs == null || specs.length == 0;
  }
 }

 static class TipState {
  final int code;
  final String detail;
  final boolean manualDone;

  TipState(int code, String detail, boolean manualDone) {
   this.code = code;
   this.detail = detail;
   this.manualDone = manualDone;
  }
 }

 static volatile List<Tip> CATALOG = buildCatalog();
 static void reloadLanguage(){CATALOG=buildCatalog();}

 private static List<Tip> buildCatalog() {
  ArrayList<Tip> list = new ArrayList<>();

  // Managed dynamically by Saver (shown in plan so StudyEngine can highlight them)
  list.add(new Tip("timeout_cap", Lang.pick("Adaptive screen timeout (30/15s)","مهلة الشاشة التكيّفية (30/15 ثانية)"),
   Lang.pick("One of the strongest Reddit tips to cut screen drain without hurting smoothness.","من أقوى نصائح Reddit لتقليل استهلاك الشاشة بدون التأثير على سلاسة الاستخدام."),
   PERM_WRITE_SETTINGS, false, null, Settings.ACTION_DISPLAY_SETTINGS, null));

  list.add(new Tip("brightness_cap", Lang.pick("Adaptive manual brightness cap","خفض السطوع اليدوي التكيّفي"),
   Lang.pick("Leaves auto-brightness unchanged per Reddit advice; trims manual brightness 15%–30% when needed.","يُبقي السطوع التلقائي دون تغيير كما ينصح Reddit، ويخفض اليدوي 15٪–30٪ عند الحاجة."),
   PERM_WRITE_SETTINGS, false, null, Settings.ACTION_DISPLAY_SETTINGS, null));

  // Direct WRITE_SETTINGS tweaks (no ADB needed!)
  list.add(new Tip("haptic_off", Lang.pick("Disable touch vibration (Haptic Feedback)","إيقاف اهتزاز اللمس (Haptic Feedback)"),
   Lang.pick("Vibration motor draws extra power on every keyboard and button press.","موتور الاهتزاز يسحب طاقة إضافية مع كل ضغطة على لوحة المفاتيح والأزرار."),
   PERM_WRITE_SETTINGS, false,
   new SettingSpec[]{new SettingSpec(SCOPE_SYSTEM, Settings.System.HAPTIC_FEEDBACK_ENABLED, "0", false)},
   Settings.ACTION_SOUND_SETTINGS, null));

  list.add(new Tip("touch_sounds_off", Lang.pick("Disable touch & click sounds","إيقاف أصوات اللمس والنقر"),
   Lang.pick("Playing sounds on every tap wakes the audio processor and uses extra energy.","تشغيل سماعة النظام مع كل لمسة يوقظ معالج الصوت ويستهلك طاقة إضافية."),
   PERM_WRITE_SETTINGS, false,
   new SettingSpec[]{new SettingSpec(SCOPE_SYSTEM, Settings.System.SOUND_EFFECTS_ENABLED, "0", false)},
   Settings.ACTION_SOUND_SETTINGS, null));

  list.add(new Tip("aod_off", Lang.pick("Disable Always On Display (Samsung)","إيقاف Always On Display (سامسونج)"),
   Lang.pick("Frequently recommended on r/S24Ultra & r/samsunggalaxy: off or tap-to-show saves 1%–2%/hr.","توصية متكررة في r/S24Ultra وr/samsunggalaxy: إيقافه أو جعله بالنقر يوفّر 1%–2% في الساعة."),
   PERM_WRITE_SETTINGS, true,
   new SettingSpec[]{new SettingSpec(SCOPE_SYSTEM, "aod_mode", "0", true)},
   Settings.ACTION_DISPLAY_SETTINGS, null));

  list.add(new Tip("refresh_60", Lang.pick("Limit refresh rate to 60Hz (optional)","تحديد التحديث على 60Hz (اختياري)"),
   Lang.pick("Recommended only when battery is low or drain is high to save screen power.","ينصح به فقط عند انخفاض البطارية أو السحب العالي لتوفير استهلاك الشاشة."),
   PERM_WRITE_SETTINGS, true,
   new SettingSpec[]{new SettingSpec(SCOPE_SYSTEM, "peak_refresh_rate", "60.0", true)},
   Settings.ACTION_DISPLAY_SETTINGS, null));

  // Deep automatic tweaks via optional WRITE_SECURE_SETTINGS (ADB / Shizuku once, rootless!)
  list.add(new Tip("wifi_scan_off", Lang.pick("Disable background Wi-Fi scanning","إيقاف فحص Wi-Fi في الخلفية"),
   Lang.pick("Top Reddit tip: stops the phone from constantly scanning Wi-Fi networks even when off.","من أكثر نصائح Reddit فائدة: يمنع الهاتف من البحث المستمر عن شبكات Wi-Fi حتى عند إغلاقه."),
   PERM_WRITE_SECURE, false,
   new SettingSpec[]{new SettingSpec(SCOPE_GLOBAL, "wifi_scan_always_enabled", "0", false)},
   Settings.ACTION_WIFI_SETTINGS, null));

  list.add(new Tip("ble_scan_off", Lang.pick("Disable background Bluetooth scanning","إيقاف فحص Bluetooth في الخلفية"),
   Lang.pick("Stops location services from running continuous Bluetooth scans that raise idle drain.","يمنع خدمات الموقع من عمل مسح Bluetooth مستمر يرفع استهلاك السكون."),
   PERM_WRITE_SECURE, false,
   new SettingSpec[]{new SettingSpec(SCOPE_GLOBAL, "ble_scan_always_enabled", "0", false)},
   Settings.ACTION_BLUETOOTH_SETTINGS, null));

  list.add(new Tip("mobile_data_idle_off", Lang.pick("Disable mobile data always active","إيقاف بقاء بيانات الهاتف نشطة"),
   Lang.pick("Stops keeping the cellular modem awake on Wi-Fi, reducing radio drain.","يوقف إبقاء المودم الخلوي متأهبًا أثناء اتصالك بـ Wi-Fi، فيقلل استنزاف الراديو."),
   PERM_WRITE_SECURE, false,
   new SettingSpec[]{new SettingSpec(SCOPE_GLOBAL, "mobile_data_always_on", "0", false)},
   Settings.ACTION_WIRELESS_SETTINGS, null));

  list.add(new Tip("anim_half", Lang.pick("Speed up animations to 0.5x","تسريع الحركات والأنيميشن إلى 0.5x"),
   Lang.pick("Classic Reddit tip: lowers GPU work and feels snappier without removing smoothness.","توصية Reddit الكلاسيكية: يقلل شغل المعالج الرسومي GPU ويعطي إحساسًا أسرع بدون إلغاء السلاسة."),
   PERM_WRITE_SECURE, false,
   new SettingSpec[]{
    new SettingSpec(SCOPE_GLOBAL, "window_animation_scale", "0.5", false),
    new SettingSpec(SCOPE_GLOBAL, "transition_animation_scale", "0.5", false),
    new SettingSpec(SCOPE_GLOBAL, "animator_duration_scale", "0.5", false)
   },
   Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, null));

  list.add(new Tip("app_standby_on", Lang.pick("Enable App Standby for unused apps","تفعيل سكون التطبيقات غير المستخدمة (App Standby)"),
   Lang.pick("Ensures Android puts idle apps into low-power buckets automatically.","يضمن أن نظام Android يضع التطبيقات الخاملة في وضع طاقة منخفض تلقائيًا."),
   PERM_WRITE_SECURE, false,
   new SettingSpec[]{new SettingSpec(SCOPE_GLOBAL, "app_standby_enabled", "1", false)},
   Settings.ACTION_BATTERY_SAVER_SETTINGS, null));

  list.add(new Tip("samsung_cpu_light", Lang.pick("Disable enhanced CPU boost (Samsung)","إيقاف تعزيز سرعة المعالج (سامسونج)"),
   Lang.pick("Similar to Light Performance profile by reducing unnecessary CPU clock boosts.","يعادل تقريبًا نمط الأداء الخفيف Light Performance بتقليل رفع تردد المعالج غير الضروري."),
   PERM_WRITE_SECURE, false,
   new SettingSpec[]{
    new SettingSpec(SCOPE_GLOBAL, "sem_enhanced_cpu_responsiveness", "0", true),
    new SettingSpec(SCOPE_GLOBAL, "enhanced_processing", "0", true)
   },
   Settings.ACTION_BATTERY_SAVER_SETTINGS, null));

  list.add(new Tip("auto_battery_saver", Lang.pick("Enable system Battery Saver in emergencies","تفعيل توفير النظام التلقائي عند الطوارئ"),
   Lang.pick("Inspired by r/tasker: enables native Battery Saver automatically at tier 2/peak and disables on charge.","خيار مستوحى من r/tasker: يفعّل Battery Saver الأصلي تلقائيًا في المستوى 2 أو الذروة ويوقفه عند الشحن."),
   PERM_WRITE_SECURE, true,
   new SettingSpec[]{new SettingSpec(SCOPE_GLOBAL, "low_power", "1", false)},
   Settings.ACTION_BATTERY_SAVER_SETTINGS, null));

  list.add(new Tip("disable_blurs", Lang.pick("Reduce window blurs","تقليل ضبابية النوافذ (Window Blurs)"),
   Lang.pick("From r/Android & One UI tips: cuts GPU work on translucent menus and panels.","من نصائح r/Android وOne UI: يقلل شغل المعالج الرسومي GPU في القوائم والخلفيات الشفافة."),
   PERM_WRITE_SECURE, false,
   new SettingSpec[]{new SettingSpec(SCOPE_GLOBAL, "disable_window_blurs", "1", false)},
   Settings.ACTION_ACCESSIBILITY_SETTINGS, null));

  list.add(new Tip("reduce_transparency", Lang.pick("Reduce transparency & visual effects","تقليل الشفافية والتأثيرات البصرية"),
   Lang.pick("Lowers GPU draw and heat while scrolling (applied only if supported on your device).","يخفف استهلاك الـ GPU والحرارة أثناء التمرير (يُطبّق فقط إذا كان المفتاح مدعومًا على جهازك)."),
   PERM_WRITE_SECURE, false,
   new SettingSpec[]{new SettingSpec(SCOPE_GLOBAL, "accessibility_reduce_transparency", "1", true)},
   Settings.ACTION_ACCESSIBILITY_SETTINGS, null));

  // Manual Reddit tips with exact Settings deep links (cannot be modified directly by 3rd-party apps)
  list.add(new Tip("manual_battery_protect", Lang.pick("Battery protection (80%–85% charge limit)","حماية البطارية (حد الشحن 80%–85%)"),
   Lang.pick("Top tip on r/GalaxyS23 & r/GalaxyA54 to slow chemical aging and oxidation.","أهم نصيحة في r/GalaxyS23 وr/GalaxyA54 لإطالة عمر البطارية الكيميائي وتقليل الأكسدة."),
   PERM_NONE, false, null, Settings.ACTION_BATTERY_SAVER_SETTINGS, null));

  list.add(new Tip("manual_dark_mode", Lang.pick("Enable OLED Dark Mode","تفعيل الوضع الداكن (OLED Dark Mode)"),
   Lang.pick("On AMOLED/OLED screens black pixels turn off completely, noticeably lowering display draw.","على شاشات AMOLED/OLED البكسل الأسود يُطفأ تمامًا ويقلل سحب الشاشة بشكل واضح."),
   PERM_NONE, false, null, Settings.ACTION_DISPLAY_SETTINGS, null));

  list.add(new Tip("manual_deep_sleep", Lang.pick("Deep sleep draining apps","النوم العميق للتطبيقات المستنزفة"),
   Lang.pick("Put candidate apps from the Analytics tab (not critical messaging apps) into Deep Sleep.","ضع التطبيقات المرشّحة في تبويب التحليل (وليس تطبيقات المراسلة المهمة) داخل Deep Sleep."),
   PERM_NONE, false, null, Settings.ACTION_BATTERY_SAVER_SETTINGS,
   "https://www.samsung.com/us/support/answer/ANS10003442/"));

  list.add(new Tip("manual_5g_4g", Lang.pick("Use 4G/LTE instead of 5G on weak signal","استخدام 4G/LTE بدل 5G عند ضعف الشبكة"),
   Lang.pick("Consensus Reddit tip: 5G modems burn far more battery and heat when signal is weak.","توصية Reddit المتفق عليها: مودم 5G يستهلك حرارة وبطارية أكبر بكثير أثناء ضعف الإشارة."),
   PERM_NONE, false, null, Settings.ACTION_NETWORK_OPERATOR_SETTINGS, null));

  list.add(new Tip("manual_print_service", Lang.pick("Disable Default Print Service","إيقاف Default Print Service"),
   Lang.pick("Cited in r/S24Ultra guides as a common hidden cause of background printer scanning.","ذكرتها أدلة r/S24Ultra كأحد أكثر الأسباب الخفية بحثًا عن طابعات في الخلفية."),
   PERM_NONE, false, null, "android.settings.ACTION_PRINT_SETTINGS", null));

  list.add(new Tip("manual_nearby_scan", Lang.pick("Disable Nearby Device Scanning","إيقاف فحص الأجهزة القريبة (Nearby Scanning)"),
   Lang.pick("Continuously scans for nearby earbuds or Samsung devices even when not pairing.","يبحث طوال الوقت عن سماعات أو أجهزة سامسونج قريبة حتى لو لم تكن تربط شيئًا."),
   PERM_NONE, false, null, Settings.ACTION_LOCATION_SOURCE_SETTINGS, null));

  list.add(new Tip("manual_dev_freezer", Lang.pick("Suspend cached apps & turn off Logger","تجميد التطبيقات المخبأة وإيقاف سجل Logger"),
   Lang.pick("From r/GalaxyS24 (2026) tips: in Developer Options enable Suspend execution for cached apps and set Logger buffer to Off.","من نصائح r/GalaxyS24 (2026): من خيارات المطوّرين فعّل Suspend execution for cached apps واضبط Logger buffer على Off."),
   PERM_NONE, false, null, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, null));

  list.add(new Tip("manual_oneui_sharing", Lang.pick("Review One UI sharing & Wi-Fi labs","إيقاف مشاركة الأجهزة القريبة ومراجعة One UI"),
   Lang.pick("On Samsung: turn off Find people you can share with in Samsung Account, and check Connectivity Labs for Wi-Fi.","في سامسونج: أوقف Find people you can share with من حساب سامسونج، وراجع Connectivity Labs لإدارة Wi-Fi."),
   PERM_NONE, false, null, Settings.ACTION_WIFI_SETTINGS, null));

  list.add(new Tip("manual_oneui_adaptive", Lang.pick("Review One UI Adaptive Power Saving","مراجعة Adaptive Power Saving في One UI"),
   Lang.pick("r/oneui users note Samsung's built-in Adaptive Power Saving may trigger early at 70%; adjust to preference.","ينبّه مستخدمو r/oneui أن التوفير التكيّفي الرسمي في سامسونج قد يعمل مبكرًا عند 70%؛ اضبطه حسب راحتك."),
   PERM_NONE, false, null, Settings.ACTION_BATTERY_SAVER_SETTINGS, null));

  list.add(new Tip("manual_ram_plus", Lang.pick("Turn off RAM Plus (Samsung)","إيقاف RAM Plus (سامسونج)"),
   Lang.pick("RAM Plus uses internal storage as virtual memory, increasing read/write activity.","RAM Plus يستخدم التخزين الداخلي كذاكرة افتراضية مما يزيد عمليات القراءة والكتابة."),
   PERM_NONE, false, null, Settings.ACTION_SETTINGS, null));

  list.add(new Tip("manual_notifications", Lang.pick("Mute non-essential app notifications","كتم إشعارات التطبيقات غير الضرورية"),
   Lang.pick("Every notification wakes the screen and CPU, delaying Deep Doze.","كل إشعار يوقظ الشاشة والمعالج ويؤخر دخول الهاتف في وضع Deep Doze."),
   PERM_NONE, false, null, Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS, null));

  return Collections.unmodifiableList(list);
 }

 static SharedPreferences prefs(Context c) {
  return c.getSharedPreferences(PREFS, 0);
 }

 static boolean hasWriteSettings(Context c) {
  return Settings.System.canWrite(c);
 }

 static boolean hasWriteSecure(Context c) {
  return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED;
 }

 static boolean hasUsageStats(Context c) {
  AppOpsManager ops = c.getSystemService(AppOpsManager.class);
  return ops != null && ops.unsafeCheckOpNoThrow(
   AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), c.getPackageName()) == AppOpsManager.MODE_ALLOWED;
 }

 static boolean hasNotifications(Context c) {
  if (Build.VERSION.SDK_INT < 33) return true;
  return c.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
 }

 static boolean isManualDone(Context c, String tipId) {
  return prefs(c).getBoolean("done_" + tipId, false);
 }

 static void setManualDone(Context c, String tipId, boolean done) {
  prefs(c).edit().putBoolean("done_" + tipId, done).apply();
 }

 static String readSetting(Context c, int scope, String key) {
  try {
   ContentResolver r = c.getContentResolver();
   if (scope == SCOPE_SYSTEM) return Settings.System.getString(r, key);
   if (scope == SCOPE_GLOBAL) return Settings.Global.getString(r, key);
   if (scope == SCOPE_SECURE) return Settings.Secure.getString(r, key);
  } catch (Exception ignored) {
  }
  return null;
 }

 private static String scopeName(int scope) {
  if (scope == SCOPE_SYSTEM) return "system";
  if (scope == SCOPE_GLOBAL) return "global";
  if (scope == SCOPE_SECURE) return "secure";
  return "other";
 }

 static boolean writeSetting(Context c, int scope, String key, String value) {
  String label = scopeName(scope) + ":" + key + "=" + value;
  try {
   ContentResolver r = c.getContentResolver();
   boolean ok;
   if (value == null || MISSING.equals(value)) {
    // Cannot reliably delete via ContentResolver without shell; restore empty if needed
    return false;
   }
   if (scope == SCOPE_SYSTEM) ok = Settings.System.putString(r, key, value);
   else if (scope == SCOPE_GLOBAL) ok = Settings.Global.putString(r, key, value);
   else if (scope == SCOPE_SECURE) ok = Settings.Secure.putString(r, key, value);
   else return false;
   if (!ok) {
    DiagLog.record(c, "settings", label, false, 1, "put_false");
    return false;
   }
   String verify = readSetting(c, scope, key);
   boolean match = valuesMatch(verify, value);
   DiagLog.record(c, "settings", label, match, match ? 0 : 1, match ? "" : ("verify=" + verify));
   return match;
  } catch (SecurityException | IllegalArgumentException ex) {
   DiagLog.record(c, "settings", label, false, 1, ex.getClass().getSimpleName());
   return false;
  } catch (Exception ex) {
   DiagLog.record(c, "settings", label, false, 1, ex.getClass().getSimpleName());
   return false;
  }
 }

 static boolean valuesMatch(String a, String b) {
  if (a == null || b == null) return false;
  if (a.equals(b)) return true;
  try {
   return Math.abs(Double.parseDouble(a) - Double.parseDouble(b)) < 0.01;
  } catch (NumberFormatException ignored) {
   return false;
  }
 }

 static String samsungProtectStatus(Context c) {
  String v = readSetting(c, SCOPE_GLOBAL, "protect_battery");
  if (v == null) return null;
  if ("0".equals(v)) return Lang.pick("Battery protection is currently off","حماية البطارية متوقفة حاليًا");
  if ("1".equals(v)) return Lang.pick("Battery protection is on (charge limit)","حماية البطارية مفعّلة (حد الشحن)");
  return Lang.pick("Battery protection mode: ","وضع حماية البطارية: ") + v;
 }

 private static boolean hasPerm(Context c, int perm) {
  if (perm == PERM_WRITE_SETTINGS) return hasWriteSettings(c);
  if (perm == PERM_WRITE_SECURE) return hasWriteSecure(c);
  return true;
 }

 static String origKey(SettingSpec s) {
  return "orig_" + s.scope + "_" + s.key;
 }

 static String lastKey(SettingSpec s) {
  return "last_" + s.scope + "_" + s.key;
 }

 static TipState inspect(Context c, Tip tip) {
  if ("timeout_cap".equals(tip.id) || "brightness_cap".equals(tip.id)) {
   boolean active = Saver.active(c);
   if (!hasWriteSettings(c)) return new TipState(STATUS_NEEDS_WRITE, Lang.pick("Requires Modify System Settings permission","يتطلب إذن تعديل الإعدادات"), false);
   return new TipState(active ? STATUS_MANAGED_BY_SAVER : STATUS_READY,
    active ? Lang.pick("Managed automatically by Adaptive Saver","مُدار تلقائيًا بواسطة التوفير المتكيّف") : Lang.pick("Activates automatically with Adaptive Saver","يتفعّل تلقائيًا مع التوفير المتكيّف"), active);
  }
  if (tip.isManual()) {
   boolean done = isManualDone(c, tip.id);
   String extra = "";
   if ("manual_battery_protect".equals(tip.id)) {
    String p = samsungProtectStatus(c);
    if (p != null) extra = p;
   }
   return new TipState(STATUS_MANUAL, extra.isEmpty() ? (done ? Lang.pick("Completed manually ✓","مكتمل يدويًا ✓") : Lang.pick("Tap to open Settings","اضغط لفتح الإعدادات")) : extra, done);
  }
  if (!hasPerm(c, tip.permission)) {
   return new TipState(tip.permission == PERM_WRITE_SECURE ? STATUS_NEEDS_SECURE : STATUS_NEEDS_WRITE,
    tip.permission == PERM_WRITE_SECURE ? Lang.pick("Requires WRITE_SECURE_SETTINGS (ADB or Shizuku)","يتطلب WRITE_SECURE_SETTINGS (ADB أو Shizuku)") : Lang.pick("Requires Modify System Settings permission","يتطلب إذن تعديل الإعدادات"), false);
  }
  SharedPreferences sp = prefs(c);
  boolean anySupported = false;
  boolean allApplied = true;
  boolean anyUserChanged = false;
  StringBuilder diff = new StringBuilder();
  for (SettingSpec s : tip.specs) {
   String cur = readSetting(c, s.scope, s.key);
   if (cur == null) continue;
   anySupported = true;
   if (sp.contains(lastKey(s))) {
    String lastWritten = sp.getString(lastKey(s), "");
    if (cur != null && !valuesMatch(cur, lastWritten)) anyUserChanged = true;
   }
   if (!valuesMatch(cur, s.target)) allApplied = false;
   if (diff.length() > 0) diff.append(" • ");
   diff.append(cur == null ? "—" : cur).append(" → ").append(s.target);
  }
  if (!anySupported) return new TipState(STATUS_UNSUPPORTED, Lang.pick("This key is unavailable on your device version","هذا المفتاح غير متوفر على إصدار جهازك"), false);
  if (allApplied) return new TipState(STATUS_APPLIED, Lang.pick("Applied and verified (","مطبّق ومتحقّق منه (") + diff + ")", false);
  if (anyUserChanged) return new TipState(STATUS_USER_CHANGED, Lang.pick("Manually modified (","تم تعديله يدويًا (") + diff + ")", false);
  return new TipState(STATUS_READY, Lang.pick("Ready to apply (","جاهز للتطبيق (") + diff + ")", false);
 }

 static class ApplyResult {
  int applied = 0;
  int already = 0;
  int skippedPerm = 0;
  int unsupported = 0;
  int failed = 0;
  final List<String> lines = new ArrayList<>();
 }

 static boolean applyTip(Context c, Tip tip, ApplyResult out) {
  if(tip==null||Managed.temp(c,tip.id)||Managed.avoid(c,tip.id)||Managed.busy(c,tip.id)){
   if(out!=null)out.failed++;return false;
  }
  if (tip == null || tip.isManual()) return false;
  if (!hasPerm(c, tip.permission)) {
   if (out != null) {
    out.skippedPerm++;
    out.lines.add("• " + tip.title + Lang.pick(": needs permission",": يحتاج إذن"));
   }
   return false;
  }
  SharedPreferences sp = prefs(c);
  SharedPreferences.Editor ed = sp.edit();
  int wrote = 0;
  int matched = 0;
  int supported = 0;
  for (SettingSpec s : tip.specs) {
   String cur = readSetting(c, s.scope, s.key);
   if (cur == null) continue;
   supported++;
   if (valuesMatch(cur, s.target)) {
    matched++;
    continue;
   }
   if(!sp.contains(origKey(s))&&!sp.edit().putString(origKey(s),cur).putString(lastKey(s),s.target).commit()){
    if(out!=null)out.failed++;return false;
   }
   if (writeSetting(c, s.scope, s.key, s.target)) {
    ed.putString(lastKey(s), s.target).putLong("at_"+tip.id,System.currentTimeMillis());
    try {
     Store st = Store.get(c);
     SettingsOwnership.Entry prev = st.loadOwnership().get(s.key);
     st.upsertOwnership(SettingsOwnership.transition(prev, s.key, s.scope, cur, s.target,
      SettingsOwnership.MODE_PERMANENT, SettingsOwnership.SRC_PERMANENT, System.currentTimeMillis()));
    } catch (Exception ignored) {}
    wrote++;
   } else {
    if (out != null) {
     out.failed++;
     out.lines.add("✗ " + tip.title + " (" + s.key + Lang.pick("): failed to apply","): تعذّر التطبيق"));
    }
    ed.apply();
    return false;
   }
  }
  ed.apply();
  if (supported == 0) {
   if (out != null) out.unsupported++;
   return false;
  }
  if (wrote > 0) {
   if (out != null) {
    out.applied++;
    out.lines.add("✓ " + tip.title + Lang.pick(": applied and verified",": تم التطبيق والتحقق"));
   }
   return true;
  }
  if (matched == supported && out != null) {
   out.already++;
  }
  return matched == supported;
 }

 static boolean restoreTip(Context c, Tip tip) {
  if (tip == null || tip.isManual()) return false;
  if (!hasPerm(c, tip.permission)) return false;
  SharedPreferences sp = prefs(c);
  SharedPreferences.Editor ed = sp.edit();
  boolean ok = true;
  for (SettingSpec s : tip.specs) {
   if (!sp.contains(origKey(s))) continue;
   String orig = sp.getString(origKey(s), MISSING);
   if (!MISSING.equals(orig)) {
    String cur = readSetting(c, s.scope, s.key);
    // Only restore if user hasn't manually overwritten it
    String last = sp.getString(lastKey(s), null);
    if(cur==null||last==null){ok=false;continue;}
    if (valuesMatch(cur,last)){
     if(!writeSetting(c,s.scope,s.key,orig)){ok=false;continue;}
    }
   }
   try {
    Store st = Store.get(c);
    SettingsOwnership.Entry prev = st.loadOwnership().get(s.key);
    if (prev != null) {
     st.upsertOwnership(SettingsOwnership.transition(prev, s.key, s.scope, orig, orig,
      SettingsOwnership.MODE_DISABLED, SettingsOwnership.SRC_RESTORE, System.currentTimeMillis()));
    }
   } catch (Exception ignored) {}
   ed.remove(origKey(s)).remove(lastKey(s));
  }
  if(ok)ed.remove("at_"+tip.id);
  ed.apply();
  return ok;
 }

 static boolean eligible(Context c,Tip t,StudyEngine.Report report,boolean aggressive){
  return !t.isManual()&&!"auto_battery_saver".equals(t.id)&&!Managed.avoid(c,t.id)&&!Managed.temp(c,t.id)&&!Managed.busy(c,t.id)&&(!t.optInAggressive||aggressive&&StudyEngine.isRecommended(report,t.id))&&inspect(c,t).code==STATUS_READY;
 }
 static ApplyResult applyRecommended(Context c, StudyEngine.Report report, boolean includeAggressive) {
  ApplyResult res = new ApplyResult();
  for (Tip t : CATALOG) {
   if (t.isManual()) continue;
   if (t.optInAggressive && !includeAggressive) continue;
   if ("auto_battery_saver".equals(t.id)) continue; // controlled dynamically by Saver
   if (eligible(c,t,report,includeAggressive)) {
    applyTip(c, t, res);
   }
  }
  if (res.applied > 0) {
   prefs(c).edit().putLong("applied_at", System.currentTimeMillis()).apply();
  }
  return res;
 }

 static long appliedAt(Context c) {
  return prefs(c).getLong("applied_at", 0L);
 }

 static void markAppliedNow(Context c) {
  prefs(c).edit().putLong("applied_at", System.currentTimeMillis()).apply();
 }

 static int restoreAll(Context c) {
  int count = 0;
  for (Tip t : CATALOG) {
   if (t.isManual()) continue;
   SharedPreferences sp = prefs(c);
   boolean tracked = false;
   for (SettingSpec s : t.specs) {
    if (sp.contains(origKey(s))) tracked = true;
   }
   if (tracked && !Managed.busy(c,t.id) && restoreTip(c, t)) count++;
  }
  setLowPower(c, false);
  setAutoSyncPaused(c, false);
  prefs(c).edit().remove("applied_at").apply();
  return count;
 }

 /**
  * Safely pauses master auto-sync only during Tier 2 saving when opted in.
  * Remembers whether PulseK turned it off so it never turns on a user-disabled sync.
  */
 static void setAutoSyncPaused(Context c, boolean pause) {
  try {
   SharedPreferences sp = prefs(c);
   boolean wePaused = sp.getBoolean("we_paused_sync", false);
   boolean cur = ContentResolver.getMasterSyncAutomatically();
   if (pause) {
    if (!cur) return;
    ContentResolver.setMasterSyncAutomatically(false);
    sp.edit().putBoolean("we_paused_sync", true).apply();
    DiagLog.record(c, "sync", "pause_master_sync", true, 0, "ok");
   } else if (wePaused) {
    if (!cur) ContentResolver.setMasterSyncAutomatically(true);
    sp.edit().remove("we_paused_sync").apply();
    DiagLog.record(c, "sync", "restore_master_sync", true, 0, "ok");
   }
  } catch (Exception ex) {
   DiagLog.record(c, "sync", pause ? "pause_master_sync" : "restore_master_sync", false, 1, ex.getClass().getSimpleName());
  }
 }

 /**
  * Safely toggles native Android Battery Saver (low_power) only when WRITE_SECURE_SETTINGS
  * is granted AND the user enabled auto_saver_tier2. Remembers whether PulseK turned it on
  * so it never disables a user-initiated Battery Saver.
  */
 static void setLowPower(Context c, boolean enable) {
  if (!hasWriteSecure(c)) return;
  SharedPreferences sp = prefs(c);
  boolean weEnabled = sp.getBoolean("we_low_power", false);
  String cur = readSetting(c, SCOPE_GLOBAL, "low_power");
  if(cur==null)return;
  if (enable) {
   if ("1".equals(cur)) return;
   if (writeSetting(c, SCOPE_GLOBAL, "low_power", "1")) {
    sp.edit().putBoolean("we_low_power", true).apply();
   }
  } else if (weEnabled) {
   if ("1".equals(cur)) {
    if(!writeSetting(c, SCOPE_GLOBAL, "low_power", "0"))return;
   }
   sp.edit().remove("we_low_power").apply();
  }
 }

 static int countSavedOverrides(Context c) {
  SharedPreferences sp = prefs(c);
  int count = 0;
  for (Tip t : CATALOG) {
   if (t.isManual()) continue;
   for (SettingSpec s : t.specs) {
    if (sp.contains(origKey(s))) {
     count++;
     break;
    }
   }
  }
  if (sp.getBoolean("we_low_power", false)) count++;
  if (sp.getBoolean("we_paused_sync", false)) count++;
  return count;
 }

 static int countActiveTips(Context c) {
  int n = 0;
  for (Tip t : CATALOG) {
   TipState st = inspect(c, t);
   if (st.code == STATUS_APPLIED || st.code == STATUS_MANAGED_BY_SAVER || st.manualDone) n++;
  }
  return n;
 }

 static Tip findTip(String id) {
  for (Tip t : CATALOG) if (t.id.equals(id)) return t;
  return null;
 }

 static Intent settingsIntent(Tip tip) {
  if (tip.settingsAction != null) return new Intent(tip.settingsAction);
  return new Intent(Settings.ACTION_SETTINGS);
 }
}
