package eg.kareem.pulse;

import android.content.*;
import java.util.*;

/**
 * SharedPreferences persistence for ExperimentEngine (v2.2).
 * Refuses to start an experiment with a fabricated baseline.
 */
class ExperimentStore {
 private static final String PREFS = "experiments";

 static SharedPreferences sp(Context c) {
  return c.getSharedPreferences(PREFS, 0);
 }

 static void save(Context c, ExperimentEngine.Record r) {
  if (r == null || r.tipId == null) return;
  String encoded = r.status + "|" + r.startTs + "|" + r.beforeAvg + "|"
   + r.refScreenOn + "|" + r.refNetType + "|" + r.afterAvg + "|" + r.deltaPct
   + "|" + r.endTs + "|" + r.sampleCount + "|" + r.confidence;
  SharedPreferences.Editor e = sp(c).edit().putString("r_" + r.tipId, encoded);
  if (ExperimentEngine.STATUS_RUNNING.equals(r.status) || ExperimentEngine.STATUS_PAUSED.equals(r.status)) {
   e.putString("active_id", r.tipId);
  } else if (r.tipId.equals(sp(c).getString("active_id", ""))) {
   e.remove("active_id");
  }
  e.apply();
 }

 static ExperimentEngine.Record loadOne(Context c, String tipId) {
  String raw = sp(c).getString("r_" + tipId, null);
  if (raw == null) return null;
  String[] a = raw.split("\\|");
  if (a.length < 7) return null;
  try {
   long endTs = a.length > 7 ? Long.parseLong(a[7]) : 0L;
   int cnt = a.length > 8 ? Integer.parseInt(a[8]) : 0;
   String conf = a.length > 9 ? a[9] : "low";
   return new ExperimentEngine.Record(tipId, a[0], Long.parseLong(a[1]), endTs, Double.parseDouble(a[2]),
    Integer.parseInt(a[3]), Integer.parseInt(a[4]), Double.parseDouble(a[5]), Double.parseDouble(a[6]), cnt, conf);
  } catch (Exception ignored) {
   return null;
  }
 }

 static ExperimentEngine.Record loadActive(Context c) {
  String id = sp(c).getString("active_id", null);
  return id == null ? null : loadOne(c, id);
 }

 static Map<String, ExperimentEngine.Record> loadAll(Context c) {
  LinkedHashMap<String, ExperimentEngine.Record> map = new LinkedHashMap<>();
  for (String id : ExperimentEngine.QUEUE) {
   ExperimentEngine.Record r = loadOne(c, id);
   if (r != null) map.put(id, r);
  }
  return map;
 }

 static void clearAll(Context c) {
  sp(c).edit().clear().apply();
 }

 static ExperimentEngine.Record startNext(Context c, List<Model.Point> rows, BatteryInfo.Snapshot snap) {
  if (loadActive(c) != null) return null;
  Map<String, ExperimentEngine.Record> all = loadAll(c);
  long now = System.currentTimeMillis();
  String candidateId = ExperimentEngine.nextTipId(all, now);
  if (candidateId == null) return null;

  int refScr = snap != null ? snap.screenOn : -1;
  int refNet = snap != null ? snap.networkType : -1;
  double base = ExperimentEngine.comparableBaseline(rows, refScr, refNet, 24);
  // Strict v2.2 rule: NEVER fabricate a baseline when historical data is insufficient!
  if (base <= 0) {
   DiagLog.record(c, "exp", "skip " + candidateId, false, 0, "insufficient_baseline");
   return null;
  }

  for (String id : ExperimentEngine.QUEUE) {
   ExperimentEngine.Record prev = all.get(id);
   if (prev != null && !((ExperimentEngine.STATUS_REVERTED.equals(prev.status) || ExperimentEngine.STATUS_CANCELLED.equals(prev.status))
       && now - (prev.endTs > 0 ? prev.endTs : prev.startTs) >= ExperimentEngine.FAILED_COOLDOWN_MS)) {
    continue;
   }
   TipsEngine.Tip tip = TipsEngine.findTip(id);
   if (tip == null || tip.isManual()) continue;
   TipsEngine.TipState st = TipsEngine.inspect(c, tip);
   if (st.code != TipsEngine.STATUS_READY) continue;
   TipsEngine.ApplyResult res = new TipsEngine.ApplyResult();
   if (TipsEngine.applyTip(c, tip, res)) {
    ExperimentEngine.Record rec = new ExperimentEngine.Record(
     id, ExperimentEngine.STATUS_RUNNING, now, 0L, base, refScr, refNet, -1, 0, 0, "pending"
    );
    save(c, rec);
    DiagLog.record(c, "exp", "start " + id, true, 0, "base=" + String.format(Locale.US, "%.1f", base));
    return rec;
   }
  }
  return null;
 }

 static boolean pauseActive(Context c) {
  ExperimentEngine.Record r = loadActive(c);
  if (r == null || !ExperimentEngine.STATUS_RUNNING.equals(r.status)) return false;
  save(c, new ExperimentEngine.Record(r.tipId, ExperimentEngine.STATUS_PAUSED, r.startTs, r.endTs,
   r.beforeAvg, r.refScreenOn, r.refNetType, r.afterAvg, r.deltaPct, r.sampleCount, r.confidence));
  return true;
 }

 static boolean resumeActive(Context c) {
  ExperimentEngine.Record r = loadActive(c);
  if (r == null || !ExperimentEngine.STATUS_PAUSED.equals(r.status)) return false;
  save(c, new ExperimentEngine.Record(r.tipId, ExperimentEngine.STATUS_RUNNING, r.startTs, r.endTs,
   r.beforeAvg, r.refScreenOn, r.refNetType, r.afterAvg, r.deltaPct, r.sampleCount, r.confidence));
  return true;
 }

 static ExperimentEngine.EvalResult tick(Context c, List<Model.Point> rows) {
  ExperimentEngine.Record active = loadActive(c);
  if (active == null || !ExperimentEngine.STATUS_RUNNING.equals(active.status)) return null;
  ExperimentEngine.EvalResult ev = ExperimentEngine.evaluate(active, rows, System.currentTimeMillis());
  if (ev == null) return null;
  if (!ev.keep) {
   TipsEngine.Tip tip = TipsEngine.findTip(active.tipId);
   if(tip==null||!TipsEngine.restoreTip(c,tip))return null;
  }
  save(c, ev.updated);
  DiagLog.record(c, "exp", (ev.keep ? "keep " : "revert ") + active.tipId, true, 0, ev.summary);
  if (Notifier.enabled(c)) {
   Notifier.post(c, 77, ev.keep ? Lang.pick("Automatic experiment succeeded ✓","نجحت تجربة تلقائية ✓") : Lang.pick("Automatic experiment reverted","استرجاع تجربة تلقائية"), ev.summary);
  }
  return ev;
 }

 static boolean abortActive(Context c) {
  ExperimentEngine.Record active = loadActive(c);
  if (active == null) return false;
  TipsEngine.Tip tip = TipsEngine.findTip(active.tipId);
  if(tip==null||!TipsEngine.restoreTip(c,tip))return false;
  ExperimentEngine.Record cancelled = new ExperimentEngine.Record(
   active.tipId, ExperimentEngine.STATUS_CANCELLED, active.startTs, System.currentTimeMillis(),
   active.beforeAvg, active.refScreenOn, active.refNetType, -1, 0, 0, "cancelled"
  );
  save(c, cancelled);
  DiagLog.record(c, "exp", "cancel " + active.tipId, true, 0, "restored");
  return true;
 }
}
