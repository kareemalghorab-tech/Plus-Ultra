package eg.kareem.pulse;

import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;
import moe.shizuku.server.*;
class ShizukuBridge {
 static final String ADB_DUMP_CMD="adb shell pm grant eg.kareem.pulse.save android.permission.DUMP";
 static final String RISH_EXPORT_CMD = "rish -c 'dumpsys batterystats --charged > /sdcard/Download/PulseK-$(date +%s).txt'";
 private static volatile long lastOkTs,lastFailTs;
 private static volatile String lastOkCmd="",lastFailCmd="",lastFailReason="";
 private static volatile Boolean cachedInstalled;
 private static volatile long cachedInstalledAtMs;
 private static final long INSTALLED_TTL_MS = 5 * 60_000L;
 private static final CommandCache<CmdResult> CACHE = new CommandCache<>(
  SystemClock::elapsedRealtime,
  r -> r != null && r.ok,
  64
 );

 static long lastOkTs() { return lastOkTs; }
 static long lastFailTs() { return lastFailTs; }
 static String lastOkCmd() { return lastOkCmd; }
 static String lastFailCmd() { return lastFailCmd; }
 static String lastFailReason() { return lastFailReason; }

 static void invalidateBatteryStats() { CACHE.invalidatePrefix("dumpsys batterystats"); }
 static void invalidateAllCache() { CACHE.invalidateAll(); }
 static void resetBackoffs() { CACHE.resetBackoffs(); cachedInstalled = null; cachedInstalledAtMs = 0L; }

 static boolean isInstalled(Context c){
  long now = SystemClock.elapsedRealtime();
  Boolean prev = cachedInstalled;
  if (prev != null && now >= cachedInstalledAtMs && (now - cachedInstalledAtMs) < INSTALLED_TTL_MS) {
   return prev;
  }
  boolean installed = isAlive() || c.getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api") != null;
  cachedInstalled = installed;
  cachedInstalledAtMs = now;
  return installed;
 }
 static int serverVersion(){try{return Shizuku.getVersion();}catch(Throwable e){return -1;}}
 static int serverUid(){try{return Shizuku.getUid();}catch(Throwable e){return -1;}}
 static boolean isAlive(){
  if (CACHE.isTransportInBackoff()) return false;
  try{
   boolean ok = Shizuku.pingBinder();
   if (ok) CACHE.recordTransportSuccess();
   return ok;
  }catch(Throwable e){
   CACHE.recordTransportFailure();
   return false;
  }
 }
 static boolean hasDumpPermission(Context c){return c.checkSelfPermission("android.permission.DUMP")==0;}
 static boolean hasShizukuPermission(Context c){try{return isAlive()&&Shizuku.checkSelfPermission()==0;}catch(Throwable e){return false;}}
 static Intent openShizukuIntent(Context c){Intent i=c.getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");return i==null?new Intent(android.provider.Settings.ACTION_SETTINGS):i;}
 static String statusLabel(Context c){return hasShizukuPermission(c)?Lang.pick("Connected","متصل"):isAlive()?Lang.pick("Needs approval","محتاج موافقتك"):Lang.pick("Disconnected","غير متصل");}
 static class CmdResult {
  final boolean ok;
  final int exitCode;
  final String output; final String error;
  final String source; // "shizuku", "dump", "none"

  CmdResult(boolean ok, int exitCode, String output, String source) {
   this.ok = ok; error=ok?"":"exit "+exitCode;
   this.exitCode = exitCode;
   this.output = output == null ? "" : output;
   this.source = source;
  }
 }

 static CmdResult exec(Context c,String[] cmd,boolean fallback){
  return exec(c, cmd, fallback, false);
 }

 static CmdResult exec(Context c,String[] cmd,boolean fallback,boolean bypassCache){
  String line=String.join(" ",cmd);
  if(!line.matches("dumpsys (battery|power|deviceidle|alarm|jobscheduler|batterystats( --charged( --checkin)?)?)|pm list packages -U|am get-standby-bucket [a-zA-Z0-9_.]+|am set-standby-bucket [a-zA-Z0-9_.]+ (10|20|30|rare|restricted)"))return new CmdResult(false,-1,"","blocked");

  boolean shizukuReady = !CACHE.isTransportInBackoff() && hasShizukuPermission(c);
  boolean dumpReady = fallback && hasDumpPermission(c);
  boolean isStats = line.startsWith("dumpsys batterystats");

  // Mutating commands always bypass cache and invalidate related reads inside CommandCache.
  boolean cacheable = CommandCache.ttlForCommand(line) > 0L;
  if (cacheable && !shizukuReady && !dumpReady) {
   PerfMonitor.recordShizukuFailure();
   CmdResult none = new CmdResult(false, -1, "", "none");
   lastFailTs = System.currentTimeMillis(); lastFailCmd = line; lastFailReason = none.error;
   DiagLog.record(c, none.source, line, false, none.exitCode, none.error);
   return none;
  }

  CmdResult backoffFallback = new CmdResult(false, -1, "", "backoff");
  CommandCache.ExecutionResult<CmdResult> er = CACHE.execute(line, bypassCache, backoffFallback, () -> {
   PerfMonitor.recordShizukuCall();
   if (isStats) PerfMonitor.recordBatteryStatsCollection();
   return runCmdResolved(c, cmd, shizukuReady, dumpReady);
  });

  CmdResult r = er.value != null ? er.value : backoffFallback;
  if (er.fromCache) {
   PerfMonitor.recordShizukuCacheHit();
   return r;
  }
  if (er.deduped) {
   PerfMonitor.recordShizukuDeduped();
   return r;
  }
  if (er.blockedByBackoff) {
   PerfMonitor.recordShizukuBackoffSkip();
   return r;
  }
  if (cacheable) PerfMonitor.recordShizukuCacheMiss();
  if(r.ok){lastOkTs=System.currentTimeMillis();lastOkCmd=line;}else{PerfMonitor.recordShizukuFailure();lastFailTs=System.currentTimeMillis();lastFailCmd=line;lastFailReason=r.error;}
  DiagLog.record(c,r.source,line,r.ok,r.exitCode,r.error);
  return r;
 }
 static CmdResult runCmd(Context c, String[] cmd, boolean allowDumpFallback) {
  boolean shizukuReady = !CACHE.isTransportInBackoff() && hasShizukuPermission(c);
  boolean dumpReady = allowDumpFallback && hasDumpPermission(c);
  return runCmdResolved(c, cmd, shizukuReady, dumpReady);
 }
 private static CmdResult runCmdResolved(Context c, String[] cmd, boolean shizukuReady, boolean dumpReady) {
  if (shizukuReady) {
   CmdResult r = execViaShizuku(cmd);
   if (r.ok || !dumpReady) return r;
  }
  if (dumpReady) {
   return execLocal(cmd);
  }
  return new CmdResult(false, -1, "", "none");
 }


 private static CmdResult execViaShizuku(String[] cmd) {
  IRemoteProcess proc=null;
  try{
   proc=IShizukuService.Stub.asInterface(Shizuku.getBinder()).newProcess(cmd,null,null);
   final IRemoteProcess remote=proc;
   Thread timer=new Thread(()->{try{Thread.sleep(15000);remote.destroy();}catch(Exception ignored){}},"PulseShizukuTO");
   timer.setDaemon(true);
   timer.start();
   try(InputStream in=new ParcelFileDescriptor.AutoCloseInputStream(proc.getInputStream())){
    String out=readCapped(in,8*1024*1024);
    int code=proc.waitFor();
    CACHE.recordTransportSuccess();
    return new CmdResult(code==0,code,out,"shizuku");
   }finally{timer.interrupt();}
  }catch(Throwable e){
   CACHE.recordTransportFailure();
   return new CmdResult(false,-1,"","shizuku");
  }
  finally{if(proc!=null)try{proc.destroy();}catch(Exception ignored){}}
 }
 private static CmdResult execLocal(String[] cmd) {
  java.lang.Process p = null; java.util.Timer timer=new java.util.Timer(true);
  try {
   p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
   final java.lang.Process child=p;
   timer.schedule(new java.util.TimerTask(){public void run(){child.destroyForcibly();}},15000L);
   String out = readCapped(p.getInputStream(), 8 * 1024 * 1024);
   boolean finished = p.waitFor(8, TimeUnit.SECONDS);
   int code = finished ? p.exitValue() : -1;
   return new CmdResult(code == 0, code, out, "dump");
  } catch (Exception ex) {
   return new CmdResult(false, -1, "", "dump");
  } finally {
   timer.cancel(); if (p != null) p.destroy();
  }
 }

 private static String readCapped(InputStream is, int maxBytes) throws IOException {
  ByteArrayOutputStream bos = new ByteArrayOutputStream();
  byte[] buf = new byte[8192];
  int n;
  while ((n = is.read(buf)) > 0) {
   if(n>maxBytes-bos.size()) throw new IOException("Oversize dump");
   bos.write(buf, 0, Math.min(n, maxBytes - bos.size()));
  }
  return new String(bos.toByteArray(), StandardCharsets.UTF_8);
 }
}
