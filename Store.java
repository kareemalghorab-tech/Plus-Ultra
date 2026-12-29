package eg.kareem.pulse;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import java.util.*;

class Store extends SQLiteOpenHelper {
 static final String DB_NAME = "pulsek.db";
 static final int DB_VERSION = 9;
 static final String TABLE = "samples";
 static final String CHARGES_TABLE = "charges";
 static final String AI_TABLE = "ai_actions";
 static final String OWN_TABLE = "settings_ownership";
 static final String GPT_TABLE = "chatgpt_history";
 static final String AUTOPILOT_TABLE = "autopilot_actions";
 static final int MAX_ROWS = 2000;
 static final int MAX_CHARGES = 200;
 static final int MAX_GPT_HISTORY = 200;
 static final int MAX_AUTOPILOT_HISTORY = 200;

 private static Store instance;
 private final java.util.concurrent.atomic.AtomicLong sampleRevision = new java.util.concurrent.atomic.AtomicLong(1L);
 private List<Model.Point> cachedSamples;
 private long cachedSamplesRev = -1L;
 private int approxSampleCount = -1;

 static synchronized Store get(Context c) {
  if (instance == null) {
   instance = new Store(c.getApplicationContext());
  }
  return instance;
 }

 private Store(Context c) {
  super(c, DB_NAME, null, DB_VERSION);
 }

 public void onCreate(SQLiteDatabase db) {
  db.execSQL(
   "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
   + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
   + "ts INTEGER NOT NULL DEFAULT 0,"
   + "hour INTEGER NOT NULL,"
   + "weekend INTEGER NOT NULL DEFAULT -1,"
   + "saver INTEGER NOT NULL,"
   + "screen_on INTEGER NOT NULL DEFAULT -1,"
   + "temp_c REAL,"
   + "prev_rate REAL,"
   + "rate REAL NOT NULL,"
   + "duration_min INTEGER NOT NULL DEFAULT 0,"
   + "level_start INTEGER NOT NULL DEFAULT -1,"
   + "level_end INTEGER NOT NULL DEFAULT -1,"
   + "estimated REAL,"
   + "net_type INTEGER NOT NULL DEFAULT -1,"
   + "thermal INTEGER NOT NULL DEFAULT -1,"
   + "screen_on_frac REAL NOT NULL DEFAULT -1,"
   + "voltage_mv INTEGER NOT NULL DEFAULT -1,"
   + "charge_uah INTEGER NOT NULL DEFAULT -1,"
   + "wifi_rssi INTEGER NOT NULL DEFAULT 0,"
   + "cell_level INTEGER NOT NULL DEFAULT -1,"
   + "mixed_flag INTEGER NOT NULL DEFAULT 0,"
   + "mah_hr REAL NOT NULL DEFAULT -1"
   + ")"
  );
  db.execSQL("CREATE INDEX IF NOT EXISTS idx_samples_ts ON " + TABLE + "(ts)");
  createChargesTable(db);
  createAiTable(db);
  createOwnershipTable(db);
  createGptTable(db);
  createAutopilotTable(db);
 }

 private void createAutopilotTable(SQLiteDatabase db) {
  db.execSQL(
   "CREATE TABLE IF NOT EXISTS " + AUTOPILOT_TABLE + " ("
   + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
   + "ts INTEGER NOT NULL,"
   + "action TEXT,"
   + "reason TEXT,"
   + "orig_val TEXT,"
   + "new_val TEXT,"
   + "verified INTEGER NOT NULL DEFAULT 0,"
   + "event_key TEXT,"
   + "pkg TEXT,"
   + "uid INTEGER NOT NULL DEFAULT -1,"
   + "confidence TEXT,"
   + "expected_outcome TEXT,"
   + "observed_outcome TEXT,"
   + "outcome_status TEXT NOT NULL DEFAULT 'unknown',"
   + "rollback_status TEXT NOT NULL DEFAULT 'none',"
   + "uncertainty_code TEXT"
   + ")"
  );
  ensureAutopilotIndex(db);
 }

 private void ensureAutopilotIndex(SQLiteDatabase db) {
  try {
   db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_ap_event_key ON " + AUTOPILOT_TABLE + "(event_key)");
   db.execSQL("CREATE INDEX IF NOT EXISTS idx_ap_ts ON " + AUTOPILOT_TABLE + "(ts)");
  } catch (Exception ignored) {}
 }

 private void upgradeAutopilotV9(SQLiteDatabase db) {
  createAutopilotTable(db);
  String[] cols = {
   "event_key TEXT",
   "pkg TEXT",
   "uid INTEGER NOT NULL DEFAULT -1",
   "confidence TEXT",
   "expected_outcome TEXT",
   "observed_outcome TEXT",
   "outcome_status TEXT NOT NULL DEFAULT 'unknown'",
   "rollback_status TEXT NOT NULL DEFAULT 'none'",
   "uncertainty_code TEXT"
  };
  for (String col : cols) {
   try { db.execSQL("ALTER TABLE " + AUTOPILOT_TABLE + " ADD COLUMN " + col); } catch (Exception ignored) {}
  }
  ensureAutopilotIndex(db);
 }

 private void createOwnershipTable(SQLiteDatabase db) {
  db.execSQL(
   "CREATE TABLE IF NOT EXISTS " + OWN_TABLE + " ("
   + "setting_key TEXT PRIMARY KEY,"
   + "scope INTEGER NOT NULL DEFAULT 0,"
   + "orig_val TEXT,"
   + "cur_val TEXT,"
   + "last_val TEXT,"
   + "mode TEXT NOT NULL DEFAULT 'disabled',"
   + "updated_at INTEGER NOT NULL DEFAULT 0,"
   + "source TEXT,"
   + "restored INTEGER NOT NULL DEFAULT 0"
   + ")"
  );
 }

 private void createGptTable(SQLiteDatabase db) {
  db.execSQL(
   "CREATE TABLE IF NOT EXISTS " + GPT_TABLE + " ("
   + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
   + "applied_at INTEGER NOT NULL,"
   + "summary TEXT,"
   + "prev_mode INTEGER NOT NULL DEFAULT 1,"
   + "before_rate REAL NOT NULL DEFAULT -1,"
   + "status TEXT NOT NULL DEFAULT 'applied'"
   + ")"
  );
 }

 private void createChargesTable(SQLiteDatabase db) {
  db.execSQL(
   "CREATE TABLE IF NOT EXISTS " + CHARGES_TABLE + " ("
   + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
   + "start_ts INTEGER NOT NULL,"
   + "end_ts INTEGER NOT NULL,"
   + "start_level INTEGER NOT NULL,"
   + "end_level INTEGER NOT NULL,"
   + "start_uah INTEGER NOT NULL DEFAULT -1,"
   + "end_uah INTEGER NOT NULL DEFAULT -1,"
   + "peak_temp REAL,"
   + "avg_ma INTEGER NOT NULL DEFAULT -1,"
   + "max_ma INTEGER NOT NULL DEFAULT -1,"
   + "plug_type INTEGER NOT NULL DEFAULT 0,"
   + "est_capacity_mah REAL"
   + ")"
  );
  dedupAndIndexCharges(db);
 }

 private void dedupAndIndexCharges(SQLiteDatabase db) {
  // Preserve existing records: deduplicate any prior duplicate (start_ts, end_ts)
  // rows by keeping the highest id before enforcing the unique index.
  db.execSQL(
   "DELETE FROM " + CHARGES_TABLE + " WHERE id NOT IN ("
   + "SELECT MAX(id) FROM " + CHARGES_TABLE + " GROUP BY start_ts, end_ts)"
  );
  db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_charges_span ON " + CHARGES_TABLE + "(start_ts, end_ts)");
 }

 private void createAiTable(SQLiteDatabase db) {
  db.execSQL(
   "CREATE TABLE IF NOT EXISTS " + AI_TABLE + " ("
   + "pkg TEXT PRIMARY KEY,"
   + "level INTEGER NOT NULL,"
   + "prev_bucket TEXT,"
   + "before_rate REAL NOT NULL DEFAULT -1,"
   + "applied_at INTEGER NOT NULL DEFAULT 0,"
   + "after_rate REAL NOT NULL DEFAULT -1,"
   + "status TEXT NOT NULL,"
   + "cooldown_until INTEGER NOT NULL DEFAULT 0,"
   + "reason TEXT,"
   + "before_mah_hr REAL NOT NULL DEFAULT -1,"
   + "before_wl_hr REAL NOT NULL DEFAULT -1"
   + ")"
  );
 }

 public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
  onCreate(db);
  if (oldVersion < 2) {
   try { db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN net_type INTEGER NOT NULL DEFAULT -1"); } catch (Exception ignored) {}
   try { db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN thermal INTEGER NOT NULL DEFAULT -1"); } catch (Exception ignored) {}
  }
  if (oldVersion < 3) {
   createChargesTable(db);
  }
  if (oldVersion < 4) {
   createAiTable(db);
  }
  if (oldVersion < 5) {
   try { db.execSQL("ALTER TABLE " + AI_TABLE + " ADD COLUMN before_mah_hr REAL NOT NULL DEFAULT -1"); } catch (Exception ignored) {}
   try { db.execSQL("ALTER TABLE " + AI_TABLE + " ADD COLUMN before_wl_hr REAL NOT NULL DEFAULT -1"); } catch (Exception ignored) {}
  }
  if (oldVersion < 6) {
   try { db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN screen_on_frac REAL NOT NULL DEFAULT -1"); } catch (Exception ignored) {}
   try { db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN voltage_mv INTEGER NOT NULL DEFAULT -1"); } catch (Exception ignored) {}
   try { db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN charge_uah INTEGER NOT NULL DEFAULT -1"); } catch (Exception ignored) {}
   try { db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN wifi_rssi INTEGER NOT NULL DEFAULT 0"); } catch (Exception ignored) {}
   try { db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN cell_level INTEGER NOT NULL DEFAULT -1"); } catch (Exception ignored) {}
   try { db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN mixed_flag INTEGER NOT NULL DEFAULT 0"); } catch (Exception ignored) {}
   try { db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN mah_hr REAL NOT NULL DEFAULT -1"); } catch (Exception ignored) {}
   createOwnershipTable(db);
   createGptTable(db);
  }
  if (oldVersion < 7) {
   createAutopilotTable(db);
  }
  if (oldVersion < 8) {
   dedupAndIndexCharges(db);
  }
  if (oldVersion < 9) {
   upgradeAutopilotV9(db);
  }
 }

 synchronized long sampleRevision() {
  return sampleRevision.get();
 }

 private void invalidateSampleCache() {
  cachedSamples = null;
  cachedSamplesRev = -1L;
  sampleRevision.incrementAndGet();
 }

 private void ensureSampleCountLocked(SQLiteDatabase db) {
  if (approxSampleCount >= 0) return;
  Cursor c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE, null);
  try {
   approxSampleCount = c.moveToFirst() ? c.getInt(0) : 0;
  } finally {
   c.close();
  }
 }

 private void maybePruneLocked(SQLiteDatabase db, int addedRows) {
  ensureSampleCountLocked(db);
  approxSampleCount += addedRows;
  if (approxSampleCount > MAX_ROWS) {
   prune(db);
   approxSampleCount = MAX_ROWS;
  }
 }

 synchronized void migrateFromLegacy(SharedPreferences p) {
  if (p == null || p.getBoolean("migrated_v2", false)) return;
  String raw = p.getString("data", "");
  List<Model.Point> legacy = DataCodec.parseLegacyV1(raw);
  if (!legacy.isEmpty()) {
   SQLiteDatabase db = getWritableDatabase();
   db.beginTransaction();
   try {
    for (Model.Point pt : legacy) {
     db.insert(TABLE, null, toValues(pt));
    }
    approxSampleCount = -1;
    prune(db);
    db.setTransactionSuccessful();
    invalidateSampleCache();
    PerfMonitor.recordSqliteWrite();
    p.edit().remove("data").putBoolean("migrated_v2", true).apply();
   } finally {
    db.endTransaction();
   }
  } else {
   p.edit().putBoolean("migrated_v2", true).apply();
  }
 }

 synchronized boolean insert(Model.Point pt) {
  if (pt == null || !pt.isValidSample()) return false;
  SQLiteDatabase db = getWritableDatabase();
  long rowId = db.insert(TABLE, null, toValues(pt));
  if (rowId == -1L) return false;
  maybePruneLocked(db, 1);
  invalidateSampleCache();
  PerfMonitor.recordSqliteWrite();
  return true;
 }

 synchronized int importPoints(List<Model.Point> incoming) {
  if (incoming == null || incoming.isEmpty()) return 0;
  List<Model.Point> existing = loadAll();
  HashSet<String> seen = new HashSet<>(Math.max(16, existing.size() * 2));
  for (Model.Point p : existing) seen.add(dedupeKey(p));

  int added = 0;
  SQLiteDatabase db = getWritableDatabase();
  db.beginTransaction();
  try {
   for (Model.Point p : incoming) {
    if (p == null || !p.isValidSample()) continue;
    String key = dedupeKey(p);
    if (seen.contains(key)) continue;
    seen.add(key);
    db.insert(TABLE, null, toValues(p));
    added++;
   }
   if (added > 0) maybePruneLocked(db, added);
   db.setTransactionSuccessful();
   if (added > 0) {
    invalidateSampleCache();
    PerfMonitor.recordSqliteWrite();
   }
  } finally {
   db.endTransaction();
  }
  return added;
 }

 private static final String[] SAMPLE_COLS = new String[]{
  "ts", "hour", "weekend", "saver", "screen_on", "temp_c", "prev_rate", "rate",
  "duration_min", "level_start", "level_end", "estimated", "net_type", "thermal",
  "screen_on_frac", "voltage_mv", "charge_uah", "wifi_rssi", "cell_level", "mixed_flag", "mah_hr"
 };

 private static Model.Point readPoint(Cursor cur) {
  long ts = cur.getLong(0);
  int hour = cur.getInt(1);
  int weekend = cur.getInt(2);
  int saver = cur.getInt(3);
  int screenOn = cur.getInt(4);
  double tempC = cur.isNull(5) ? Double.NaN : cur.getDouble(5);
  double prev = cur.isNull(6) ? -1 : cur.getDouble(6);
  double rate = cur.getDouble(7);
  int dur = cur.getInt(8);
  int lStart = cur.getInt(9);
  int lEnd = cur.getInt(10);
  double est = cur.isNull(11) ? -1 : cur.getDouble(11);
  int netType = cur.isNull(12) ? -1 : cur.getInt(12);
  int thermal = cur.isNull(13) ? -1 : cur.getInt(13);
  double scrFrac = cur.isNull(14) ? -1 : cur.getDouble(14);
  int voltMv = cur.isNull(15) ? -1 : cur.getInt(15);
  long chgUah = cur.isNull(16) ? -1 : cur.getLong(16);
  int wifiRssi = cur.isNull(17) || cur.getInt(17) == 0 ? Integer.MIN_VALUE : cur.getInt(17);
  int cellLvl = cur.isNull(18) ? -1 : cur.getInt(18);
  int mixed = cur.isNull(19) ? 0 : cur.getInt(19);
  double mahHr = cur.isNull(20) ? -1 : cur.getDouble(20);
  return new Model.Point(ts, hour, weekend, saver, screenOn, tempC, prev, rate, dur, lStart, lEnd, est, netType, thermal, scrFrac, voltMv, chgUah, wifiRssi, cellLvl, mixed, mahHr);
 }

 synchronized List<Model.Point> loadAll() {
  long rev = sampleRevision.get();
  if (cachedSamples != null && cachedSamplesRev == rev) {
   PerfMonitor.recordSqliteCacheHit();
   return cachedSamples;
  }
  SQLiteDatabase db = getReadableDatabase();
  Cursor cur = db.query(TABLE, SAMPLE_COLS, null, null, null, null, "ts ASC, id ASC");
  ArrayList<Model.Point> list;
  try {
   list = new ArrayList<>(Math.max(0, cur.getCount()));
   while (cur.moveToNext()) list.add(readPoint(cur));
  } finally {
   cur.close();
  }
  List<Model.Point> unmod = Collections.unmodifiableList(list);
  cachedSamples = unmod;
  cachedSamplesRev = rev;
  approxSampleCount = list.size();
  PerfMonitor.recordSqliteRead();
  return unmod;
 }

 /** Bounded indexed query using idx_samples_ts. */
 synchronized List<Model.Point> loadSince(long sinceTs) {
  SQLiteDatabase db = getReadableDatabase();
  Cursor cur = db.query(TABLE, SAMPLE_COLS, "ts>=?", new String[]{String.valueOf(sinceTs)}, null, null, "ts ASC, id ASC");
  ArrayList<Model.Point> list;
  try {
   list = new ArrayList<>(Math.max(0, cur.getCount()));
   while (cur.moveToNext()) list.add(readPoint(cur));
  } finally {
   cur.close();
  }
  PerfMonitor.recordSqliteRead();
  return list;
 }

 /** Bounded recent query returning up to {@code limit} newest rows in ascending order. */
 synchronized List<Model.Point> loadRecent(int limit) {
  int lim = Math.max(1, Math.min(MAX_ROWS, limit));
  SQLiteDatabase db = getReadableDatabase();
  Cursor cur = db.query(TABLE, SAMPLE_COLS, null, null, null, null, "ts DESC, id DESC", String.valueOf(lim));
  ArrayList<Model.Point> list;
  try {
   list = new ArrayList<>(Math.max(0, cur.getCount()));
   while (cur.moveToNext()) list.add(readPoint(cur));
  } finally {
   cur.close();
  }
  Collections.reverse(list);
  PerfMonitor.recordSqliteRead();
  return list;
 }

 synchronized int count() {
  if (approxSampleCount >= 0) return approxSampleCount;
  SQLiteDatabase db = getReadableDatabase();
  Cursor c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE, null);
  try {
   approxSampleCount = c.moveToFirst() ? c.getInt(0) : 0;
   PerfMonitor.recordSqliteRead();
   return approxSampleCount;
  } finally {
   c.close();
  }
 }

 synchronized void clear() {
  SQLiteDatabase db = getWritableDatabase();
  db.delete(TABLE, null, null);
  db.delete(CHARGES_TABLE, null, null);
  approxSampleCount = 0;
  invalidateSampleCache();
  PerfMonitor.recordSqliteWrite();
 }

 private long insertChargeRow(SQLiteDatabase db, ChargeTracker.Session s) {
  ContentValues cv = new ContentValues();
  cv.put("start_ts", s.startTs);
  cv.put("end_ts", s.endTs);
  cv.put("start_level", s.startLevel);
  cv.put("end_level", s.endLevel);
  cv.put("start_uah", s.startUah);
  cv.put("end_uah", s.endUah);
  if (Double.isFinite(s.peakTemp)) cv.put("peak_temp", s.peakTemp); else cv.putNull("peak_temp");
  cv.put("avg_ma", s.avgMa);
  cv.put("max_ma", s.maxMa);
  cv.put("plug_type", s.plugType);
  if (s.estCapacityMah > 0) cv.put("est_capacity_mah", s.estCapacityMah); else cv.putNull("est_capacity_mah");
  return db.insertWithOnConflict(CHARGES_TABLE, null, cv, SQLiteDatabase.CONFLICT_IGNORE);
 }

 private boolean chargeExists(SQLiteDatabase db, long startTs, long endTs) {
  Cursor c = db.rawQuery(
   "SELECT 1 FROM " + CHARGES_TABLE + " WHERE start_ts=? AND end_ts=? LIMIT 1",
   new String[]{String.valueOf(startTs), String.valueOf(endTs)}
  );
  try {
   return c.moveToFirst();
  } finally {
   c.close();
  }
 }

 private void pruneCharges(SQLiteDatabase db) {
  db.execSQL(
   "DELETE FROM " + CHARGES_TABLE + " WHERE id NOT IN ("
   + "SELECT id FROM " + CHARGES_TABLE + " ORDER BY end_ts DESC, id DESC LIMIT " + MAX_CHARGES + ")"
  );
 }

 synchronized boolean insertCharge(ChargeTracker.Session s) {
  if (s == null || s.endTs <= s.startTs) return false;
  SQLiteDatabase db = getWritableDatabase();
  db.beginTransaction();
  try {
   long rowId = insertChargeRow(db, s);
   if (rowId == -1L) {
    if (chargeExists(db, s.startTs, s.endTs)) {
     // Idempotent success: duplicate retry after process death following commit.
     db.setTransactionSuccessful();
     return true;
    }
    return false;
   }
   pruneCharges(db);
   db.setTransactionSuccessful();
   return true;
  } finally {
   db.endTransaction();
  }
 }

 synchronized List<ChargeTracker.Session> loadCharges() {
  ArrayList<ChargeTracker.Session> list = new ArrayList<>();
  SQLiteDatabase db = getReadableDatabase();
  Cursor cur = db.query(
   CHARGES_TABLE,
   new String[]{"start_ts", "end_ts", "start_level", "end_level", "start_uah", "end_uah", "peak_temp", "avg_ma", "max_ma", "plug_type", "est_capacity_mah"},
   null, null, null, null,
   "end_ts DESC, id DESC"
  );
  try {
   while (cur.moveToNext()) {
    list.add(new ChargeTracker.Session(
     cur.getLong(0), cur.getLong(1), cur.getInt(2), cur.getInt(3),
     cur.getLong(4), cur.getLong(5),
     cur.isNull(6) ? Double.NaN : cur.getDouble(6),
     cur.getInt(7), cur.getInt(8), cur.getInt(9),
     cur.isNull(10) ? -1 : cur.getDouble(10)
    ));
   }
  } finally {
   cur.close();
  }
  return list;
 }

 synchronized int importCharges(List<ChargeTracker.Session> incoming) {
  if (incoming == null || incoming.isEmpty()) return 0;
  HashSet<String> seen = new HashSet<>();
  for (ChargeTracker.Session s : loadCharges()) seen.add(s.startTs + ":" + s.endTs);
  SQLiteDatabase db = getWritableDatabase();
  int added = 0;
  db.beginTransaction();
  try {
   for (ChargeTracker.Session s : incoming) {
    if (s == null || s.endTs <= s.startTs) continue;
    String k = s.startTs + ":" + s.endTs;
    if (seen.contains(k)) continue;
    if (insertChargeRow(db, s) != -1L) {
     seen.add(k);
     added++;
    }
   }
   if (added > 0) pruneCharges(db);
   db.setTransactionSuccessful();
  } finally {
   db.endTransaction();
  }
  return added;
 }

 synchronized void upsertAiAction(AdaptiveAi.ActionRecord a) {
  if (a == null || a.pkg == null) return;
  SQLiteDatabase db = getWritableDatabase();
  ContentValues cv = new ContentValues();
  cv.put("pkg", a.pkg);
  cv.put("level", a.level);
  cv.put("prev_bucket", a.prevBucket);
  cv.put("before_rate", a.beforeRate);
  cv.put("applied_at", a.appliedAt);
  cv.put("after_rate", a.afterRate);
  cv.put("status", a.status);
  cv.put("cooldown_until", a.cooldownUntil);
  cv.put("reason", a.reason);
  cv.put("before_mah_hr", a.beforeMahHr);
  cv.put("before_wl_hr", a.beforeWlMinHr);
  db.insertWithOnConflict(AI_TABLE, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
 }

 synchronized Map<String, AdaptiveAi.ActionRecord> loadAiActions() {
  LinkedHashMap<String, AdaptiveAi.ActionRecord> map = new LinkedHashMap<>();
  SQLiteDatabase db = getReadableDatabase();
  Cursor cur = db.query(
   AI_TABLE,
   new String[]{"pkg", "level", "prev_bucket", "before_rate", "applied_at", "after_rate", "status", "cooldown_until", "reason", "before_mah_hr", "before_wl_hr"},
   null, null, null, null,
   "applied_at DESC"
  );
  try {
   while (cur.moveToNext()) {
    AdaptiveAi.ActionRecord rec = new AdaptiveAi.ActionRecord(
     cur.getString(0), cur.getInt(1), cur.getString(2),
     cur.getDouble(3), cur.getLong(4), cur.getDouble(5),
     cur.getString(6), cur.getLong(7), cur.getString(8),
     cur.isNull(9) ? -1 : cur.getDouble(9),
     cur.isNull(10) ? -1 : cur.getDouble(10)
    );
    map.put(rec.pkg, rec);
   }
  } finally {
   cur.close();
  }
  return map;
 }

 synchronized void deleteAiAction(String pkg) {
  if (pkg == null) return;
  getWritableDatabase().delete(AI_TABLE, "pkg=?", new String[]{pkg});
 }

 synchronized void clearAiActions() {
  getWritableDatabase().delete(AI_TABLE, null, null);
 }

 synchronized boolean hasAutopilotEvent(String eventKey) {
  if (eventKey == null || eventKey.isEmpty()) return false;
  SQLiteDatabase db = getReadableDatabase();
  Cursor c = db.rawQuery("SELECT 1 FROM " + AUTOPILOT_TABLE + " WHERE event_key=? LIMIT 1", new String[]{eventKey});
  try {
   return c.moveToFirst();
  } finally {
   c.close();
  }
 }

 synchronized boolean insertAutopilotEvent(FeedbackEngine.ActionEvent ev) {
  if (ev == null || ev.eventKey.isEmpty()) return false;
  SQLiteDatabase db = getWritableDatabase();
  ContentValues cv = new ContentValues();
  cv.put("ts", ev.ts);
  cv.put("action", ev.actionType);
  cv.put("reason", ev.reason);
  cv.put("orig_val", ev.prevState);
  cv.put("new_val", ev.newState);
  cv.put("verified", ev.verified ? 1 : 0);
  cv.put("event_key", ev.eventKey);
  cv.put("pkg", ev.pkg);
  cv.put("uid", ev.uid);
  cv.put("confidence", ev.confidence);
  cv.put("expected_outcome", ev.expectedOutcome);
  cv.put("observed_outcome", ev.observedOutcome);
  cv.put("outcome_status", ev.outcomeStatus);
  cv.put("rollback_status", ev.rollbackStatus);
  cv.put("uncertainty_code", ev.uncertaintyCode);
  long id = db.insertWithOnConflict(AUTOPILOT_TABLE, null, cv, SQLiteDatabase.CONFLICT_IGNORE);
  if (id == -1L) return false; // duplicate event_key ignored idempotently
  db.execSQL(
   "DELETE FROM " + AUTOPILOT_TABLE + " WHERE id NOT IN ("
   + "SELECT id FROM " + AUTOPILOT_TABLE + " ORDER BY ts DESC, id DESC LIMIT " + MAX_AUTOPILOT_HISTORY + ")"
  );
  PerfMonitor.recordSqliteWrite();
  return true;
 }

 synchronized List<FeedbackEngine.ActionEvent> loadRecentAutopilotEvents(int limit) {
  int lim = Math.max(1, Math.min(MAX_AUTOPILOT_HISTORY, limit));
  SQLiteDatabase db = getReadableDatabase();
  Cursor cur = db.query(
   AUTOPILOT_TABLE,
   new String[]{"event_key", "ts", "pkg", "uid", "action", "orig_val", "new_val", "reason",
                "confidence", "expected_outcome", "observed_outcome", "outcome_status",
                "rollback_status", "uncertainty_code", "verified"},
   null, null, null, null, "ts DESC, id DESC", String.valueOf(lim)
  );
  ArrayList<FeedbackEngine.ActionEvent> out = new ArrayList<>();
  try {
   while (cur.moveToNext()) {
    String ek = cur.isNull(0) ? ("legacy:" + cur.getLong(1) + ":" + cur.getString(4)) : cur.getString(0);
    out.add(new FeedbackEngine.ActionEvent(
     ek, cur.getLong(1), cur.isNull(2) ? "" : cur.getString(2), cur.isNull(3) ? -1 : cur.getInt(3),
     cur.getString(4), cur.getString(5), cur.getString(6), cur.getString(7),
     cur.isNull(8) ? "insufficient" : cur.getString(8),
     cur.isNull(9) ? "" : cur.getString(9),
     cur.isNull(10) ? "" : cur.getString(10),
     cur.isNull(11) ? FeedbackEngine.OUTCOME_UNKNOWN : cur.getString(11),
     cur.isNull(12) ? FeedbackEngine.RB_NONE : cur.getString(12),
     cur.isNull(13) ? "" : cur.getString(13),
     cur.getInt(14) == 1
    ));
   }
  } finally {
   cur.close();
  }
  PerfMonitor.recordSqliteRead();
  return out;
 }

 synchronized void clearAutopilotEvents() {
  getWritableDatabase().delete(AUTOPILOT_TABLE, null, null);
  PerfMonitor.recordSqliteWrite();
 }

 synchronized void upsertOwnership(SettingsOwnership.Entry e) {
  if (e == null || e.key == null || e.key.isEmpty()) return;
  SQLiteDatabase db = getWritableDatabase();
  ContentValues cv = new ContentValues();
  cv.put("setting_key", e.key);
  cv.put("scope", e.scope);
  cv.put("orig_val", e.origValue);
  cv.put("cur_val", e.currentValue);
  cv.put("last_val", e.lastApplied);
  cv.put("mode", e.mode);
  cv.put("updated_at", e.updatedAt);
  cv.put("source", e.source);
  cv.put("restored", e.restored ? 1 : 0);
  db.insertWithOnConflict(OWN_TABLE, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
 }

 synchronized Map<String, SettingsOwnership.Entry> loadOwnership() {
  LinkedHashMap<String, SettingsOwnership.Entry> map = new LinkedHashMap<>();
  SQLiteDatabase db = getReadableDatabase();
  Cursor cur = db.query(
   OWN_TABLE,
   new String[]{"setting_key", "scope", "orig_val", "cur_val", "last_val", "mode", "updated_at", "source", "restored"},
   null, null, null, null, "updated_at DESC"
  );
  try {
   while (cur.moveToNext()) {
    SettingsOwnership.Entry e = new SettingsOwnership.Entry(
     cur.getString(0), cur.getInt(1), cur.getString(2), cur.getString(3),
     cur.getString(4), cur.getString(5), cur.getLong(6), cur.getString(7), cur.getInt(8) == 1
    );
    map.put(e.key, e);
   }
  } finally {
   cur.close();
  }
  return map;
 }

 synchronized void logGptAction(long ts, String summary, int prevMode, double beforeRate, String status) {
  SQLiteDatabase db = getWritableDatabase();
  ContentValues cv = new ContentValues();
  cv.put("applied_at", ts);
  cv.put("summary", summary);
  cv.put("prev_mode", prevMode);
  cv.put("before_rate", beforeRate);
  cv.put("status", status);
  db.insert(GPT_TABLE, null, cv);
  db.execSQL(
   "DELETE FROM " + GPT_TABLE + " WHERE id NOT IN ("
   + "SELECT id FROM " + GPT_TABLE + " ORDER BY id DESC LIMIT " + MAX_GPT_HISTORY + ")"
  );
  PerfMonitor.recordSqliteWrite();
 }

 synchronized String lastGptSummary() {
  SQLiteDatabase db = getReadableDatabase();
  Cursor cur = db.query(GPT_TABLE, new String[]{"applied_at", "summary", "prev_mode", "status"},
   null, null, null, null, "id DESC", "1");
  try {
   if (cur.moveToFirst()) {
    return cur.getString(1) + " [" + cur.getString(3) + "]";
   }
  } finally {
   cur.close();
  }
  return null;
 }

 synchronized int lastGptPrevMode() {
  SQLiteDatabase db = getReadableDatabase();
  Cursor cur = db.query(GPT_TABLE, new String[]{"prev_mode"},
   null, null, null, null, "id DESC", "1");
  try {
   if (cur.moveToFirst()) return cur.getInt(0);
  } finally {
   cur.close();
  }
  return -1;
 }

 private void prune(SQLiteDatabase db) {
  db.execSQL(
   "DELETE FROM " + TABLE + " WHERE id NOT IN ("
   + "SELECT id FROM " + TABLE + " ORDER BY ts DESC, id DESC LIMIT " + MAX_ROWS + ")"
  );
 }

 private static ContentValues toValues(Model.Point p) {
  ContentValues cv = new ContentValues();
  cv.put("ts", p.timestamp);
  cv.put("hour", p.hour);
  cv.put("weekend", p.weekend);
  cv.put("saver", p.saver);
  cv.put("screen_on", p.screenOn);
  if (Double.isFinite(p.tempC)) cv.put("temp_c", p.tempC); else cv.putNull("temp_c");
  if (p.previous >= 0) cv.put("prev_rate", p.previous); else cv.putNull("prev_rate");
  cv.put("rate", p.rate);
  cv.put("duration_min", p.durationMin);
  cv.put("level_start", p.levelStart);
  cv.put("level_end", p.levelEnd);
  if (p.estimated >= 0) cv.put("estimated", p.estimated); else cv.putNull("estimated");
  cv.put("net_type", p.netType);
  cv.put("thermal", p.thermal);
  cv.put("screen_on_frac", p.screenOnFrac);
  cv.put("voltage_mv", p.voltageMv);
  cv.put("charge_uah", p.chargeUah);
  cv.put("wifi_rssi", p.wifiRssi == Integer.MIN_VALUE ? 0 : p.wifiRssi);
  cv.put("cell_level", p.cellLevel);
  cv.put("mixed_flag", p.mixedFlag);
  cv.put("mah_hr", p.mahHr);
  return cv;
 }

 private static String dedupeKey(Model.Point p) {
  long roundedRate = Math.round(p.rate * 100.0);
  long roundedPrev = p.previous >= 0 ? Math.round(p.previous * 100.0) : -1;
  if (p.timestamp > 0) {
   return "T:" + (p.timestamp / 60000L) + ":" + p.levelStart + ":" + p.levelEnd + ":" + roundedRate;
  }
  return "L:" + p.hour + ":" + p.saver + ":" + roundedPrev + ":" + roundedRate;
 }
}
