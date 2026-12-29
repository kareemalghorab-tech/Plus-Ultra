package eg.kareem.pulse;

import java.util.*;
import java.util.regex.*;

/**
 * Pure Java UID resolution and power attribution engine (Phase 2.3).
 * Handles UID 0 (kernel/root), Android system UIDs (1000, 1001, ...),
 * multi-user / work profiles / Secure Folder (u10aXXX, u150aXXX),
 * isolated processes (u0iXXX), shared UID groups, and duplicate package aliases.
 */
class UidResolver {
 static final int KIND_APP = 0;
 static final int KIND_ROOT_KERNEL = 1;
 static final int KIND_SYSTEM = 2;
 static final int KIND_ISOLATED = 3;
 static final int KIND_UNKNOWN = 4;

 static class UidInfo {
  final String rawUid;
  final int userId;
  final int kind;
  final List<String> packages;
  final boolean sharedGroup;
  final boolean restrictable;
  final String displayLabel;
  final String attributionConfidence; // "high", "low", "none"
  final String limitationNote;

  UidInfo(String rawUid, int userId, int kind, List<String> packages, boolean sharedGroup,
          boolean restrictable, String displayLabel, String attributionConfidence, String limitationNote) {
   this.rawUid = rawUid;
   this.userId = userId;
   this.kind = kind;
   this.packages = packages;
   this.sharedGroup = sharedGroup;
   this.restrictable = restrictable;
   this.displayLabel = displayLabel;
   this.attributionConfidence = attributionConfidence;
   this.limitationNote = limitationNote;
  }
 }

 private static final Pattern P_MULTI_USER_APP = Pattern.compile("^u(\\d+)a(\\d+)$");
 private static final Pattern P_MULTI_USER_SYS = Pattern.compile("^u(\\d+)s(\\d+)$");
 private static final Pattern P_ISOLATED = Pattern.compile("^u(\\d+)i(\\d+)$");
 private static final Set<String> SYSTEM_UIDS = new HashSet<>(Arrays.asList(
  "0", "1000", "1001", "1002", "1010", "1013", "1019", "1021", "1027", "1036", "1041", "1046", "1047", "1068", "1073", "2000"
 ));

 static int parseUserId(String rawUid) {
  if (rawUid == null) return 0;
  String u = rawUid.trim();
  if (u.matches("[0-9]+")) return safeInt(u) / 100000;
  Matcher ma = P_MULTI_USER_APP.matcher(u);
  if (ma.matches()) return safeInt(ma.group(1));
  Matcher ms = P_MULTI_USER_SYS.matcher(u);
  if (ms.matches()) return safeInt(ms.group(1));
  Matcher mi = P_ISOLATED.matcher(u);
  if (mi.matches()) return safeInt(mi.group(1));
  return 0;
 }

 static int classifyKind(String rawUid) {
  if (rawUid == null || rawUid.trim().isEmpty()) return KIND_UNKNOWN;
  String u = rawUid.trim();
  if ("0".equals(u) || "root".equalsIgnoreCase(u)) return KIND_ROOT_KERNEL;
  if (P_ISOLATED.matcher(u).matches()) return KIND_ISOLATED;
  if (P_MULTI_USER_SYS.matcher(u).matches()) return KIND_SYSTEM;
  if (SYSTEM_UIDS.contains(u)) return KIND_SYSTEM;
  if (P_MULTI_USER_APP.matcher(u).matches()) return KIND_APP;
  try {
   int raw = Integer.parseInt(u);
   if (raw < 0) return KIND_UNKNOWN;
   int n = raw % 100000;
   if (n >= 99000) return KIND_ISOLATED;
   if (n == 0) return KIND_ROOT_KERNEL;
   if (n < 10000) return KIND_SYSTEM;
   return KIND_APP;
  } catch (NumberFormatException ignored) {
   return KIND_UNKNOWN;
  }
 }

 static UidInfo resolve(String rawUid, List<String> rawPackages) {
  String uid = rawUid == null ? "unknown" : rawUid.trim();
  int userId = parseUserId(uid);
  int kind = classifyKind(uid);

  LinkedHashSet<String> dedup = new LinkedHashSet<>();
  if (rawPackages != null) {
   for (String p : rawPackages) {
    if (p != null && !p.trim().isEmpty()) dedup.add(p.trim());
   }
  }
  List<String> pkgs = new ArrayList<>(dedup);
  Collections.sort(pkgs);

  if (kind == KIND_ROOT_KERNEL) {
   return new UidInfo(uid, userId, kind, pkgs, true, false,
    Lang.pick("UID 0 (kernel & system — not an app)","UID 0 (النواة والنظام — ليس تطبيقًا)"), "none",
    Lang.pick("Kernel/system drain (UID 0) cannot be restricted or attributed to an ordinary app.","استهلاك النواة/النظام (UID 0) لا يمكن تقييده أو نسبته لتطبيق عادي."));
  }
  if (kind == KIND_SYSTEM) {
   String lbl = pkgs.isEmpty() ? (Lang.pick("System (UID ","نظام (UID ") + uid + ")")
    : (pkgs.size() > 1 ? (Lang.pick("Shared system UID group ","مجموعة نظام مشتركة UID ") + uid + " (" + pkgs.size() + Lang.pick(" pkgs)"," حزمة)")) : (pkgs.get(0) + Lang.pick(" [System]"," [نظام]")));
   return new UidInfo(uid, userId, kind, pkgs, pkgs.size() > 1, false,
    lbl, pkgs.size() == 1 ? "low" : "none",
    Lang.pick("Shared system group/service — power is not attributed to one package and is never auto-restricted.","مجموعة/خدمة نظام مشتركة — لا تُنسب الطاقة لحزمة واحدة ولا تُقيّد تلقائيًا."));
  }
  if (kind == KIND_ISOLATED) {
   return new UidInfo(uid, userId, kind, pkgs, false, false,
    Lang.pick("Isolated process (","عملية معزولة (") + uid + ")", "none", Lang.pick("Isolated process belonging to a browser/WebView or another service.","عملية معزولة (Isolated Process) تابعة لمتصفح/WebView أو خدمة أخرى."));
  }
  if (pkgs.size() > 1) {
   String profileTag = userId >= 150 ? Lang.pick(" [Secure Folder]"," [مجلد آمن]") : (userId > 0 ? (Lang.pick(" [Work profile u"," [ملف عمل u") + userId + "]") : "");
   String lbl = Lang.pick("Shared UID group (","مجموعة UID مشتركة (") + uid + ", " + pkgs.size() + Lang.pick(" packages)"," حزم)") + profileTag;
   return new UidInfo(uid, userId, kind, pkgs, true, false,
    lbl, "low",
    Lang.pick("Share ","تتشارك ") + pkgs.size() + Lang.pick(" packages share this UID; per-package drain cannot be separated accurately and the group must never be auto-restricted."," حزمة هذا الـ UID؛ لا يمكن فصل استهلاك كل حزمة بدقة ولا يجوز تقييد المجموعة كاملة تلقائيًا."));
  }
  if (pkgs.size() == 1) {
   String profileTag = userId >= 150 ? Lang.pick(" [Secure Folder]"," [مجلد آمن]") : (userId > 0 ? (Lang.pick(" [Work profile u"," [ملف عمل u") + userId + "]") : "");
   return new UidInfo(uid, userId, kind, pkgs, false, userId==0,
    pkgs.get(0) + profileTag, "high", "");
  }
  return new UidInfo(uid, userId, kind, pkgs, false, false,
   Lang.pick("Unresolved UID (","UID غير محلّل (") + uid + ")", "none", Lang.pick("Package name mapping was unavailable for this UID.","لم تتوفر خريطة اسم الحزمة لهذا الـ UID."));
 }

 private static int safeInt(String s) {
  try { return Integer.parseInt(s); } catch (Exception ignored) { return 0; }
 }
}
