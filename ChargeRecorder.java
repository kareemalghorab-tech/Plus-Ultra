package eg.kareem.pulse;

import android.content.*;

/**
 * Tracks live charging sessions in SharedPreferences and flushes completed
 * sessions into SQLite (charges table) when unplugged.
 */
class ChargeRecorder {
 private static final String PREFS = "charge_live";

 static boolean flushWith(java.util.function.BooleanSupplier persist, Runnable clearPending) {
  boolean saved;
  try {
   saved = persist.getAsBoolean();
  } catch (RuntimeException ex) {
   return false;
  }
  if (saved) clearPending.run();
  return saved;
 }

 static synchronized void update(Context c, BatteryInfo.Snapshot s) {
  if (s == null || s.level < 0) return;
  SharedPreferences sp = c.getSharedPreferences(PREFS, 0);
  long now = System.currentTimeMillis();
  boolean charging = s.isChargingOrFull();
  boolean active = sp.getBoolean("active", false);
  boolean pendingRetry = sp.getLong("pending_end_ts", 0L) > 0L;

  if (charging) {
   int ma = s.currentMaAbs();
   if (!active || pendingRetry) {
    SharedPreferences.Editor e = sp.edit()
     .clear()
     .putBoolean("active", true)
     .putLong("start_ts", now)
     .putInt("start_level", s.level)
     .putInt("end_level", s.level)
     .putLong("start_uah", s.chargeCounterUah)
     .putLong("end_uah", s.chargeCounterUah)
     .putInt("plug_type", s.plugType)
     .putLong("sum_ma", ma > 0 ? ma : 0)
     .putInt("cnt_ma", ma > 0 ? 1 : 0)
     .putInt("max_ma", ma > 0 ? ma : -1);
    if (Double.isFinite(s.tempC)) e.putFloat("peak_temp", (float) s.tempC);
    e.apply();
   } else {
    float oldPeak = sp.getFloat("peak_temp", Float.NaN);
    double peak = Double.isFinite(s.tempC)
     ? (Float.isFinite(oldPeak) ? Math.max(oldPeak, s.tempC) : s.tempC)
     : (Float.isFinite(oldPeak) ? oldPeak : Double.NaN);
    long sumMa = sp.getLong("sum_ma", 0);
    int cntMa = sp.getInt("cnt_ma", 0);
    int maxMa = sp.getInt("max_ma", -1);
    if (ma > 0 && ma < 15000) {
     sumMa += ma;
     cntMa++;
     if (ma > maxMa) maxMa = ma;
    }
    SharedPreferences.Editor e = sp.edit()
     .putInt("end_level", Math.max(sp.getInt("end_level", s.level), s.level))
     .putLong("end_uah", s.chargeCounterUah > 0 ? s.chargeCounterUah : sp.getLong("end_uah", -1))
     .putLong("sum_ma", sumMa)
     .putInt("cnt_ma", cntMa)
     .putInt("max_ma", maxMa);
    if (sp.getLong("start_uah", -1) <= 0 && s.chargeCounterUah > 0) {
     e.putLong("start_uah", s.chargeCounterUah);
    }
    if (Double.isFinite(peak)) e.putFloat("peak_temp", (float) peak);
    e.apply();
   }
  } else if (active) {
   long startTs = sp.getLong("start_ts", 0);
   long endTs = sp.getLong("pending_end_ts", 0L);
   if (endTs <= 0L) endTs = now;
   int startLvl = sp.getInt("start_level", -1);
   int endLvl = Math.max(sp.getInt("end_level", startLvl), startLvl);
   long startUah = sp.getLong("start_uah", -1);
   long endUah = sp.getLong("end_uah", -1);
   float peakF = sp.getFloat("peak_temp", Float.NaN);
   double peakTemp = Float.isFinite(peakF) ? peakF : Double.NaN;
   long sumMa = sp.getLong("sum_ma", 0);
   int cntMa = sp.getInt("cnt_ma", 0);
   int avgMa = cntMa > 0 ? (int) Math.round(sumMa / (double) cntMa) : -1;
   int maxMa = sp.getInt("max_ma", -1);
   int plugType = sp.getInt("plug_type", 0);

   long durMs = endTs - startTs;
   if (startTs <= 0 || durMs < 5 * 60000L || endLvl - startLvl < 3) {
    sp.edit().clear().commit();
    return;
   }
   double cap = ChargeTracker.estimateCapacityMah(startLvl, endLvl, startUah, endUah);
   final ChargeTracker.Session session = new ChargeTracker.Session(
    startTs, endTs, startLvl, endLvl, startUah, endUah, peakTemp, avgMa, maxMa, plugType, cap
   );
   final long pinnedEndTs = endTs;
   boolean ok = flushWith(
    () -> Store.get(c).insertCharge(session),
    () -> sp.edit().clear().commit()
   );
   if (!ok) {
    sp.edit().putLong("pending_end_ts", pinnedEndTs).commit();
    android.util.Log.w("PulseK", "ChargeRecorder deferred clear: SQLite insertCharge failed");
   }
  }
 }
}
