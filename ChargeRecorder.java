package eg.kareem.pulse;

import android.content.*;

/**
 * Tracks live charging sessions in SharedPreferences and flushes completed
 * sessions into SQLite (charges table) when unplugged.
 */
class ChargeRecorder {
 private static final String PREFS = "charge_live";
 private static final String KEY_PENDING_QUEUE = "pending_queue";
 static final int MAX_PENDING_QUEUE = 200;

 static final class DrainResult {
  final java.util.List<ChargeTracker.Session> remaining;
  final int flushed;
  final boolean failed;

  DrainResult(java.util.List<ChargeTracker.Session> remaining, int flushed, boolean failed) {
   this.remaining = remaining;
   this.flushed = flushed;
   this.failed = failed;
  }
 }

 /**
  * Pure-Java durable pending-session queue (unit-testable without Android).
  * Preserves unsaved completed charging sessions across replugging, repeated
  * DB failures, and process death without overwriting older entries.
  */
 static final class PendingQueue {
  static String keyOf(ChargeTracker.Session s) {
   return s.startTs + ":" + s.endTs;
  }

  static String serialize(java.util.List<ChargeTracker.Session> list) {
   if (list == null || list.isEmpty()) return "";
   StringBuilder sb = new StringBuilder();
   for (ChargeTracker.Session s : list) {
    if (s == null || s.endTs <= s.startTs) continue;
    if (sb.length() > 0) sb.append('\n');
    sb.append(s.startTs).append(',')
      .append(s.endTs).append(',')
      .append(s.startLevel).append(',')
      .append(s.endLevel).append(',')
      .append(s.startUah).append(',')
      .append(s.endUah).append(',')
      .append(Double.isFinite(s.peakTemp) ? String.format(java.util.Locale.US, "%.2f", s.peakTemp) : "").append(',')
      .append(s.avgMa).append(',')
      .append(s.maxMa).append(',')
      .append(s.plugType).append(',')
      .append(s.estCapacityMah > 0 ? String.format(java.util.Locale.US, "%.2f", s.estCapacityMah) : "-1");
   }
   return sb.toString();
  }

  static java.util.List<ChargeTracker.Session> parse(String raw) {
   java.util.List<ChargeTracker.Session> out = new java.util.ArrayList<>();
   if (raw == null || raw.trim().isEmpty()) return out;
   java.util.Set<String> seen = new java.util.HashSet<>();
   for (String line : raw.split("\\r?\\n")) {
    String trimmed = line.trim();
    if (trimmed.isEmpty()) continue;
    String[] a = trimmed.split(",", -1);
    if (a.length < 11) continue;
    try {
     long st = Long.parseLong(a[0]);
     long et = Long.parseLong(a[1]);
     if (st <= 0 || et <= st) continue;
     int sl = Integer.parseInt(a[2]);
     int el = Integer.parseInt(a[3]);
     long su = Long.parseLong(a[4]);
     long eu = Long.parseLong(a[5]);
     double pt = a[6].isEmpty() ? Double.NaN : Double.parseDouble(a[6]);
     int am = Integer.parseInt(a[7]);
     int mm = Integer.parseInt(a[8]);
     int pl = Integer.parseInt(a[9]);
     double ec = a[10].isEmpty() ? -1 : Double.parseDouble(a[10]);
     ChargeTracker.Session s = new ChargeTracker.Session(st, et, sl, el, su, eu, pt, am, mm, pl, ec);
     if (seen.add(keyOf(s))) out.add(s);
    } catch (NumberFormatException ignored) {
    }
   }
   return out;
  }

  static java.util.List<ChargeTracker.Session> enqueue(java.util.List<ChargeTracker.Session> current, ChargeTracker.Session incoming) {
   java.util.ArrayList<ChargeTracker.Session> out = new java.util.ArrayList<>();
   java.util.Set<String> seen = new java.util.HashSet<>();
   if (current != null) {
    for (ChargeTracker.Session s : current) {
     if (s != null && s.endTs > s.startTs && seen.add(keyOf(s))) out.add(s);
    }
   }
   if (incoming != null && incoming.endTs > incoming.startTs && seen.add(keyOf(incoming))) {
    out.add(incoming);
   }
   while (out.size() > MAX_PENDING_QUEUE) {
    out.remove(0);
   }
   return out;
  }

  static DrainResult drain(java.util.List<ChargeTracker.Session> queue, java.util.function.Predicate<ChargeTracker.Session> persist) {
   if (queue == null || queue.isEmpty()) {
    return new DrainResult(new java.util.ArrayList<ChargeTracker.Session>(), 0, false);
   }
   java.util.ArrayList<ChargeTracker.Session> remaining = new java.util.ArrayList<>();
   int flushed = 0;
   boolean failed = false;
   for (int i = 0; i < queue.size(); i++) {
    ChargeTracker.Session s = queue.get(i);
    if (s == null || s.endTs <= s.startTs) continue;
    if (failed) {
     remaining.add(s);
     continue;
    }
    boolean saved;
    try {
     saved = persist.test(s);
    } catch (RuntimeException ex) {
     saved = false;
    }
    if (saved) {
     flushed++;
    } else {
     failed = true;
     remaining.add(s);
    }
   }
   return new DrainResult(remaining, flushed, failed);
  }
 }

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

 private static ChargeTracker.Session buildActiveSession(SharedPreferences sp, long endTs) {
  long startTs = sp.getLong("start_ts", 0L);
  int startLvl = sp.getInt("start_level", -1);
  int endLvl = Math.max(sp.getInt("end_level", startLvl), startLvl);
  long startUah = sp.getLong("start_uah", -1L);
  long endUah = sp.getLong("end_uah", -1L);
  float peakF = sp.getFloat("peak_temp", Float.NaN);
  double peakTemp = Float.isFinite(peakF) ? peakF : Double.NaN;
  long sumMa = sp.getLong("sum_ma", 0L);
  int cntMa = sp.getInt("cnt_ma", 0);
  int avgMa = cntMa > 0 ? (int) Math.round(sumMa / (double) cntMa) : -1;
  int maxMa = sp.getInt("max_ma", -1);
  int plugType = sp.getInt("plug_type", 0);
  long durMs = endTs - startTs;
  if (startTs <= 0L || durMs < 5 * 60000L || endLvl - startLvl < 3) return null;
  double cap = ChargeTracker.estimateCapacityMah(startLvl, endLvl, startUah, endUah);
  return new ChargeTracker.Session(startTs, endTs, startLvl, endLvl, startUah, endUah, peakTemp, avgMa, maxMa, plugType, cap);
 }

 private static final java.util.List<ChargeTracker.Session> volatileUnsaved = new java.util.ArrayList<>();

 interface QueueStateStore {
  boolean commitQueueAndClearActive(java.util.List<ChargeTracker.Session> queue);
  boolean commitQueue(java.util.List<ChargeTracker.Session> queue);
  boolean commitClearActive();
 }

 static final class DrainOutcome {
  final java.util.List<ChargeTracker.Session> remaining;
  final int flushed;
  final boolean persistFailed;
  final boolean ackFailed;

  DrainOutcome(java.util.List<ChargeTracker.Session> remaining, int flushed, boolean persistFailed, boolean ackFailed) {
   this.remaining = remaining;
   this.flushed = flushed;
   this.persistFailed = persistFailed;
   this.ackFailed = ackFailed;
  }
 }

 static final class EnqueueOutcome {
  final java.util.List<ChargeTracker.Session> queue;
  final boolean durableInPrefs;
  final boolean persistedDirectly;
  final boolean retainedInMemory;

  EnqueueOutcome(java.util.List<ChargeTracker.Session> queue, boolean durableInPrefs, boolean persistedDirectly, boolean retainedInMemory) {
   this.queue = queue;
   this.durableInPrefs = durableInPrefs;
   this.persistedDirectly = persistedDirectly;
   this.retainedInMemory = retainedInMemory;
  }
 }

 /**
  * Pure-Java helper: drains pending sessions and checks the queue-ack commit() result.
  * If commit fails after a successful SQLite insert, items stay unacked and the next
  * retry is safe because Store.insertCharge() is idempotent on (start_ts, end_ts).
  */
 static DrainOutcome drainDurable(java.util.List<ChargeTracker.Session> queue,
                                  java.util.function.Predicate<ChargeTracker.Session> persist,
                                  QueueStateStore store) {
  if (queue == null || queue.isEmpty()) {
   return new DrainOutcome(new java.util.ArrayList<ChargeTracker.Session>(), 0, false, false);
  }
  DrainResult res = PendingQueue.drain(queue, persist);
  boolean ackFailed = false;
  if (res.flushed > 0) {
   if (!store.commitQueue(res.remaining)) {
    ackFailed = true;
   }
  }
  return new DrainOutcome(res.remaining, res.flushed, res.failed, ackFailed);
 }

 /**
  * Pure-Java helper: never assumes an enqueue is durable if commit() returns false.
  * Falls back to direct idempotent SQLite persistence, and retains the session in
  * memory if both SharedPreferences and SQLite fail.
  */
 static EnqueueOutcome enqueueDurable(java.util.List<ChargeTracker.Session> current,
                                      ChargeTracker.Session completed,
                                      QueueStateStore store,
                                      java.util.function.Predicate<ChargeTracker.Session> directPersist) {
  java.util.List<ChargeTracker.Session> next = PendingQueue.enqueue(current, completed);
  if (store.commitQueueAndClearActive(next)) {
   return new EnqueueOutcome(next, true, false, false);
  }
  // commit() failed — do NOT assume enqueue is durable; try direct SQLite write.
  boolean savedDirect = false;
  try {
   savedDirect = directPersist.test(completed);
  } catch (RuntimeException ex) {
   savedDirect = false;
  }
  if (savedDirect) {
   // Best-effort active reset; even if this fails, SQLite UNIQUE(start_ts, end_ts)
   // prevents duplicate rows on the next retry.
   store.commitClearActive();
   java.util.List<ChargeTracker.Session> base = current == null
    ? new java.util.ArrayList<ChargeTracker.Session>()
    : new java.util.ArrayList<ChargeTracker.Session>(current);
   return new EnqueueOutcome(base, false, true, false);
  }
  return new EnqueueOutcome(next, false, false, true);
 }

 private static SharedPreferences.Editor clearActiveKeys(SharedPreferences.Editor e) {
  return e.remove("active")
   .remove("pending_end_ts")
   .remove("start_ts")
   .remove("start_level")
   .remove("end_level")
   .remove("start_uah")
   .remove("end_uah")
   .remove("plug_type")
   .remove("sum_ma")
   .remove("cnt_ma")
   .remove("max_ma")
   .remove("peak_temp");
 }

 private static SharedPreferences.Editor writeQueue(SharedPreferences.Editor e, java.util.List<ChargeTracker.Session> queue) {
  String serialized = PendingQueue.serialize(queue);
  if (serialized.isEmpty()) return e.remove(KEY_PENDING_QUEUE);
  return e.putString(KEY_PENDING_QUEUE, serialized);
 }

 private static QueueStateStore prefsStore(final SharedPreferences sp) {
  return new QueueStateStore() {
   public boolean commitQueueAndClearActive(java.util.List<ChargeTracker.Session> queue) {
    return writeQueue(clearActiveKeys(sp.edit()), queue).commit();
   }
   public boolean commitQueue(java.util.List<ChargeTracker.Session> queue) {
    return writeQueue(sp.edit(), queue).commit();
   }
   public boolean commitClearActive() {
    return clearActiveKeys(sp.edit()).commit();
   }
  };
 }

 private static void syncVolatileRecovery(java.util.List<ChargeTracker.Session> queue) {
  volatileUnsaved.clear();
  if (queue != null) volatileUnsaved.addAll(queue);
 }

 private static java.util.List<ChargeTracker.Session> drainPersistedQueue(Context c, QueueStateStore qStore, java.util.List<ChargeTracker.Session> queue) {
  if (queue.isEmpty()) {
   volatileUnsaved.clear();
   return queue;
  }
  DrainOutcome out = drainDurable(queue, s -> Store.get(c).insertCharge(s), qStore);
  if (out.ackFailed) {
   android.util.Log.w("PulseK", "ChargeRecorder failed to commit updated pending_queue; retry remains idempotent (" + out.remaining.size() + " left)");
  }
  if (out.persistFailed) {
   android.util.Log.w("PulseK", "ChargeRecorder deferred " + out.remaining.size() + " pending session(s) for retry");
  }
  syncVolatileRecovery(out.remaining);
  return out.remaining;
 }

 static synchronized void update(Context c, BatteryInfo.Snapshot s) {
  if (s == null || s.level < 0) return;
  SharedPreferences sp = c.getSharedPreferences(PREFS, 0);
  QueueStateStore qStore = prefsStore(sp);
  long now = System.currentTimeMillis();
  boolean charging = s.isChargingOrFull();
  boolean active = sp.getBoolean("active", false);
  long legacyPendingEndTs = sp.getLong("pending_end_ts", 0L);

  java.util.List<ChargeTracker.Session> queue = PendingQueue.parse(sp.getString(KEY_PENDING_QUEUE, ""));
  // Merge any in-memory sessions retained from a prior failed SharedPreferences.commit().
  for (ChargeTracker.Session mem : volatileUnsaved) {
   queue = PendingQueue.enqueue(queue, mem);
  }

  // Migrate legacy single-slot pending_end_ts (from Phase 1 commit 2bcbc6c) into the durable queue.
  if (active && legacyPendingEndTs > 0L) {
   ChargeTracker.Session legacySession = buildActiveSession(sp, legacyPendingEndTs);
   if (legacySession != null) {
    EnqueueOutcome mig = enqueueDurable(queue, legacySession, qStore, ses -> Store.get(c).insertCharge(ses));
    queue = mig.queue;
    if (mig.durableInPrefs) {
     active = false;
     syncVolatileRecovery(queue);
    } else if (mig.persistedDirectly) {
     active = false;
     android.util.Log.w("PulseK", "ChargeRecorder legacy migration prefs commit failed; session persisted directly to SQLite");
    } else {
     syncVolatileRecovery(queue);
     android.util.Log.w("PulseK", "ChargeRecorder legacy migration failed on both prefs commit and SQLite; retaining in memory & active slot");
    }
   } else {
    if (qStore.commitClearActive()) {
     active = false;
    } else {
     android.util.Log.w("PulseK", "ChargeRecorder failed to clear invalid legacy active slot");
    }
   }
  }

  // Always retry previously unsaved pending sessions without affecting the active session.
  queue = drainPersistedQueue(c, qStore, queue);

  if (charging) {
   int ma = s.currentMaAbs();
   if (!active) {
    // Start a brand-new active session independently; NEVER clear pending_queue.
    SharedPreferences.Editor e = clearActiveKeys(sp.edit())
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
    if (!e.commit()) {
     android.util.Log.w("PulseK", "ChargeRecorder failed to commit start of new active charging session");
    }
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
   ChargeTracker.Session completed = buildActiveSession(sp, now);
   if (completed == null) {
    if (!qStore.commitClearActive()) {
     android.util.Log.w("PulseK", "ChargeRecorder failed to commit clear for short/invalid charging session");
    }
    return;
   }
   EnqueueOutcome enq = enqueueDurable(queue, completed, qStore, ses -> Store.get(c).insertCharge(ses));
   queue = enq.queue;
   if (enq.durableInPrefs) {
    syncVolatileRecovery(queue);
    drainPersistedQueue(c, qStore, queue);
   } else if (enq.persistedDirectly) {
    syncVolatileRecovery(queue);
    android.util.Log.w("PulseK", "ChargeRecorder prefs commit failed on unplug; persisted session directly to SQLite");
   } else {
    syncVolatileRecovery(queue);
    if (!sp.edit().putLong("pending_end_ts", completed.endTs).commit()) {
     android.util.Log.w("PulseK", "ChargeRecorder failed to commit pending_end_ts after prefs+SQLite failure; session retained in memory");
    }
   }
  }
 }
}
