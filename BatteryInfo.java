package eg.kareem.pulse;

import android.content.*;
import android.os.*;

class BatteryInfo {
 static class Snapshot {
  int level = -1;
  boolean plugged = true;
  int plugType = 0;
  int status = BatteryManager.BATTERY_STATUS_UNKNOWN;
  int saver = 0;
  int screenOn = -1;
  double tempC = Double.NaN;
  int voltageMv = -1;
  int health = BatteryManager.BATTERY_HEALTH_UNKNOWN;
  long chargeCounterUah = -1;
  int currentNowUa = Integer.MIN_VALUE;
  String technology = "";
  int thermalStatus = 0; // PowerManager.THERMAL_STATUS_*
  int networkType = -1;  // -1 unknown, 0 offline, 1 wifi, 2 cellular
  int wifiRssi = Integer.MIN_VALUE;
  int cellSignalLevel = -1; // 0..4
  String cellGen = "unknown"; // "4G", "5G", "3G", "2G", or "unknown" (never guessed)
  int cycleCount = -1;   // Android 14+ EXTRA_CYCLE_COUNT

  double powerWatts() {
   if (currentNowUa == Integer.MIN_VALUE || voltageMv <= 0) return -1;
   double ma = Math.abs(currentNowUa) / 1000.0;
   // Some devices report currentNow in mA instead of uA when magnitude is small
   if (Math.abs(currentNowUa) < 10000) ma = Math.abs(currentNowUa);
   return (ma * voltageMv) / 1000000.0;
  }

  int currentMaAbs() {
   if (currentNowUa == Integer.MIN_VALUE || currentNowUa == 0) return -1;
   int abs = Math.abs(currentNowUa);
   return abs >= 10000 ? Math.round(abs / 1000f) : abs;
  }

  boolean isChargingOrFull() {
   return plugged
    || status == BatteryManager.BATTERY_STATUS_CHARGING
    || status == BatteryManager.BATTERY_STATUS_FULL;
  }

  String statusLabel() {
   if (status == BatteryManager.BATTERY_STATUS_FULL) return Lang.pick("Fully charged","مكتملة الشحن");
   if (plugged || status == BatteryManager.BATTERY_STATUS_CHARGING) {
    if (plugType == BatteryManager.BATTERY_PLUGGED_AC) return Lang.pick("AC charging","شحن بالكهرباء");
    if (plugType == BatteryManager.BATTERY_PLUGGED_USB) return Lang.pick("USB charging","شحن عبر USB");
    if (plugType == BatteryManager.BATTERY_PLUGGED_WIRELESS) return Lang.pick("Wireless charging","شحن لاسلكي");
    return Lang.pick("Charging","متصل بالشاحن");
   }
   return Lang.pick("On battery","على البطارية");
  }

  String healthLabel() {
   switch (health) {
    case BatteryManager.BATTERY_HEALTH_GOOD: return Lang.pick("Good","جيدة");
    case BatteryManager.BATTERY_HEALTH_OVERHEAT: return Lang.pick("Overheating","سخونة زائدة");
    case BatteryManager.BATTERY_HEALTH_DEAD: return Lang.pick("Dead","تالفة");
    case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE: return Lang.pick("Over-voltage","جهد مرتفع");
    case BatteryManager.BATTERY_HEALTH_COLD: return Lang.pick("Too cold","باردة جدًا");
    case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE: return Lang.pick("Unspecified failure","عطل غير محدد");
    default: return Lang.pick("Unknown","غير معروف");
   }
  }

  String thermalLabel() {
   switch (thermalStatus) {
    case PowerManager.THERMAL_STATUS_NONE: return Lang.pick("Normal","طبيعية");
    case PowerManager.THERMAL_STATUS_LIGHT: return Lang.pick("Light warmth","دفء خفيف");
    case PowerManager.THERMAL_STATUS_MODERATE: return Lang.pick("Moderate heat","سخونة متوسطة");
    case PowerManager.THERMAL_STATUS_SEVERE: return Lang.pick("Severe heat","سخونة مرتفعة");
    case PowerManager.THERMAL_STATUS_CRITICAL:
    case PowerManager.THERMAL_STATUS_EMERGENCY:
    case PowerManager.THERMAL_STATUS_SHUTDOWN: return Lang.pick("Thermal danger","خطر حرارة");
    default: return Lang.pick("Normal","طبيعية");
   }
  }

  String networkLabel() {
   if (networkType == 1) return wifiRssi != Integer.MIN_VALUE ? ("Wi-Fi (" + wifiRssi + " dBm)") : "Wi-Fi";
   if (networkType == 2) {
    String gen = ("4G".equals(cellGen) || "5G".equals(cellGen) || "3G".equals(cellGen) || "2G".equals(cellGen))
     ? (" " + cellGen) : "";
    if (cellSignalLevel >= 0) return Lang.pick("Mobile data","بيانات") + gen + " (" + cellSignalLevel + "/4" + (cellSignalLevel <= 1 ? Lang.pick(" weak"," ضعيفة") : "") + ")";
    return Lang.pick("Mobile data","بيانات الهاتف") + gen;
   }
   if (networkType == 0) return Lang.pick("Offline","بدون اتصال");
   return Lang.pick("Unknown","غير معروف");
  }
 }

 static Snapshot read(Context c) {
  Snapshot s = new Snapshot();
  try {
   PowerManager pm = c.getSystemService(PowerManager.class);
   if (pm != null) {
    s.saver = pm.isPowerSaveMode() ? 1 : 0;
    s.screenOn = pm.isInteractive() ? 1 : 0;
    if (Build.VERSION.SDK_INT >= 29) {
     s.thermalStatus = pm.getCurrentThermalStatus();
    }
   }
  } catch (Exception ignored) {
  }

  try {
   Intent i = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
   if (i != null) {
    int lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
    int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 0);
    if (lvl >= 0 && scale > 0) s.level = Math.round(100f * lvl / scale);
    s.plugType = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
    s.plugged = s.plugType != 0;
    s.status = i.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
    int tempTenth = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
    if (tempTenth != Integer.MIN_VALUE && tempTenth > -200 && tempTenth < 1200) {
     s.tempC = tempTenth / 10.0;
    }
    int volt = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1);
    if (volt > 0) s.voltageMv = volt;
    s.health = i.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN);
    String tech = i.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY);
    if (tech != null) s.technology = tech;
    if (Build.VERSION.SDK_INT >= 34) {
     int cc = i.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1);
     if (cc > 0) s.cycleCount = cc; // 0 is commonly returned when unsupported
    }
   }
  } catch (Exception ignored) {
  }

  try {
   BatteryManager bm = c.getSystemService(BatteryManager.class);
   if (bm != null) {
    long cc = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
    if (cc > 0) s.chargeCounterUah = cc;
    int curr = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
    if (curr != Integer.MIN_VALUE && curr != 0) s.currentNowUa = curr;
   }
  } catch (Exception ignored) {
  }

  try {
   android.net.ConnectivityManager cm = c.getSystemService(android.net.ConnectivityManager.class);
   if (cm != null) {
    android.net.Network active = cm.getActiveNetwork();
    if (active == null) {
     s.networkType = 0;
    } else {
     android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(active);
     if (caps == null) s.networkType = 0;
     else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) s.networkType = 1;
     else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) s.networkType = 2;
     else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) s.networkType = 1;
     else s.networkType = 0;
    }
   }
  } catch (Exception ignored) {
  }

  if (s.networkType == 1) {
   try {
    android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
    if (wm != null) {
     android.net.wifi.WifiInfo wi = wm.getConnectionInfo();
     if (wi != null) {
      int rssi = wi.getRssi();
      if (rssi > -120 && rssi < 0) s.wifiRssi = rssi;
     }
    }
   } catch (Exception ignored) {
   }
  } else if (s.networkType == 2) {
   try {
    android.telephony.TelephonyManager tm = c.getSystemService(android.telephony.TelephonyManager.class);
    if (tm != null && Build.VERSION.SDK_INT >= 29) {
     android.telephony.SignalStrength ss = tm.getSignalStrength();
     if (ss != null) s.cellSignalLevel = ss.getLevel();
     // Opportunistic read only; never adds permissions or guesses 4G/5G if denied.
     try {
      int dataType = tm.getDataNetworkType();
      s.cellGen = DrainAnomalyEngine.mapDataNetworkGen(dataType);
     } catch (RuntimeException ignored) {
      s.cellGen = "unknown";
     }
    }
   } catch (Exception ignored) {
   }
  }
  return s;
 }
}
