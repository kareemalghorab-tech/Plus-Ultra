package eg.kareem.pulse;

/**
 * Pure Java unified settings ownership manager eliminating permanent vs temporary conflicts.
 * Tracks exact original baseline, current value, last value written by Plus Ultra, ownership mode,
 * external manual change detection, and clean transitions with zero baseline loss.
 */
class SettingsOwnership {
 static final String MODE_DISABLED = "disabled";
 static final String MODE_PERMANENT = "permanent";
 static final String MODE_TEMPORARY = "temporary";
 static final String MODE_ADAPTIVE = "adaptive";

 static final String SRC_USER = "user";
 static final String SRC_PERMANENT = "permanent";
 static final String SRC_ADAPTIVE = "adaptive";
 static final String SRC_EXPERIMENT = "experiment";
 static final String SRC_CHATGPT = "chatgpt";
 static final String SRC_RESTORE = "restore";

 static class Entry {
  final String key;
  final int scope; // TipsEngine.SCOPE_*
  final String origValue;
  final String currentValue;
  final String lastApplied;
  final String mode; // MODE_*
  final long updatedAt;
  final String source;
  final boolean restored;

  Entry(String key, int scope, String origValue, String currentValue, String lastApplied,
        String mode, long updatedAt, String source, boolean restored) {
   this.key = key;
   this.scope = scope;
   this.origValue = origValue;
   this.currentValue = currentValue;
   this.lastApplied = lastApplied;
   this.mode = mode == null ? MODE_DISABLED : mode;
   this.updatedAt = updatedAt;
   this.source = source == null ? SRC_USER : source;
   this.restored = restored;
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

 /**
  * Returns true if the user changed the system setting outside Plus Ultra after our last write.
  */
 static boolean externallyModified(Entry e, String liveValue) {
  if (e == null || MODE_DISABLED.equals(e.mode) || e.restored) return false;
  if (e.lastApplied == null || e.lastApplied.isEmpty() || liveValue == null) return false;
  return !valuesMatch(e.lastApplied, liveValue);
 }

 /**
  * Transitions ownership cleanly without ever overwriting the true original baseline.
  * Works symmetrically for permanent <-> temporary <-> adaptive <-> disabled.
  */
 static Entry transition(Entry existing, String key, int scope, String liveValue,
                         String targetValue, String newMode, String source, long nowMs) {
  String trueOrig;
  if (existing != null && !existing.restored && existing.origValue != null && !existing.origValue.isEmpty()) {
   trueOrig = existing.origValue; // preserve original baseline across mode switches!
  } else {
   trueOrig = liveValue == null ? "" : liveValue;
  }
  boolean restored = MODE_DISABLED.equals(newMode);
  String applied = restored ? trueOrig : (targetValue == null ? "" : targetValue);
  return new Entry(key, scope, trueOrig, applied, applied, newMode, nowMs, source, restored);
 }

 static String modeLabelAr(String mode) {
  if (MODE_PERMANENT.equals(mode)) return Lang.pick("Permanent","دائم");
  if (MODE_TEMPORARY.equals(mode)) return Lang.pick("Temporary","مؤقت");
  if (MODE_ADAPTIVE.equals(mode)) return Lang.pick("Adaptive","تكيّفي");
  return Lang.pick("Unmanaged","غير مُدار");
 }

 /**
  * Describes what will happen when converting ownership (for single-confirmation UI dialog).
  */
 static String transitionPreview(Entry existing, String newMode) {
  String from = existing == null ? MODE_DISABLED : existing.mode;
  if (from.equals(newMode)) return Lang.pick("Setting is already in mode \"","الإعداد بالفعل في وضع «") + modeLabelAr(newMode) + "».";
  if (MODE_PERMANENT.equals(from) && (MODE_TEMPORARY.equals(newMode) || MODE_ADAPTIVE.equals(newMode))) {
   return Lang.pick("Original value (","سيتم الاحتفاظ بالقيمة الأصلية (") + safe(existing.origValue) + Lang.pick(") will be kept while switching from permanent to ",") والتحويل من دائم إلى ") + modeLabelAr(newMode) + Lang.pick(" with safe reset."," مع إعادة الضبط الآمن.");
  }
  if ((MODE_TEMPORARY.equals(from) || MODE_ADAPTIVE.equals(from)) && MODE_PERMANENT.equals(newMode)) {
   return Lang.pick("Setting will be promoted from ","سيتم ترقية الإعداد من ") + modeLabelAr(from) + Lang.pick(" to permanent while keeping original value ("," إلى دائم مع الاحتفاظ بالقيمة الأصلية (") + safe(existing.origValue) + Lang.pick(") for anytime restore.",") للاسترجاع في أي وقت.");
  }
  return Lang.pick("Switching setting ownership to \"","تحويل ملكية الإعداد إلى «") + modeLabelAr(newMode) + Lang.pick("\" while keeping original value.","» مع حفظ القيمة الأصلية.");
 }

 private static String safe(String v) {
  return (v == null || v.isEmpty()) ? Lang.pick("Unavailable","غير متاح") : v;
 }
}
