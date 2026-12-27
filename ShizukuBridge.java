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
 static long lastOkTs() { return lastOkTs; }
 static long lastFailTs() { return lastFailTs; }
 static String lastOkCmd() { return lastOkCmd; }
 static String lastFailCmd() { return lastFailCmd; }
 static String lastFailReason() { return lastFailReason; }

 
 static boolean isInstalled(Context c){return isAlive()||c.getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api")!=null;}
 static int serverVersion(){try{return Shizuku.getVersion();}catch(Throwable e){return -1;}}
 static int serverUid(){try{return Shizuku.getUid();}catch(Throwable e){return -1;}}
 static boolean isAlive(){try{return Shizuku.pingBinder();}catch(Throwable e){return false;}}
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
  String line=String.join(" ",cmd);
  if(!line.matches("dumpsys (battery|power|deviceidle|alarm|jobscheduler|batterystats( --charged( --checkin)?)?)|pm list packages -U|am get-standby-bucket [a-zA-Z0-9_.]+|am set-standby-bucket [a-zA-Z0-9_.]+ (10|20|30|rare|restricted)"))return new CmdResult(false,-1,"","blocked");
  CmdResult r=runCmd(c,cmd,fallback);
  if(r.ok){lastOkTs=System.currentTimeMillis();lastOkCmd=line;}else{lastFailTs=System.currentTimeMillis();lastFailCmd=line;lastFailReason=r.error;}
  DiagLog.record(c,r.source,String.join(" ",cmd),r.ok,r.exitCode,r.error);
  return r;
 }
 static CmdResult runCmd(Context c, String[] cmd, boolean allowDumpFallback) {
  if (isAlive() && hasShizukuPermission(c)) {
   CmdResult r = execViaShizuku(cmd);
   if (r.ok || !allowDumpFallback) return r;
  }
  if (allowDumpFallback && hasDumpPermission(c)) {
   return execLocal(cmd);
  }
  return new CmdResult(false, -1, "", "none");
 }


 private static CmdResult execViaShizuku(String[] cmd) {
  IRemoteProcess proc=null;
  try{
   proc=IShizukuService.Stub.asInterface(Shizuku.getBinder()).newProcess(cmd,null,null);
   final IRemoteProcess remote=proc;
   Thread timer=new Thread(()->{try{Thread.sleep(15000);remote.destroy();}catch(Exception ignored){}});
   timer.start();
   try(InputStream in=new ParcelFileDescriptor.AutoCloseInputStream(proc.getInputStream())){
    String out=readCapped(in,8*1024*1024);
    int code=proc.waitFor();
    return new CmdResult(code==0,code,out,"shizuku");
   }finally{timer.interrupt();}
  }catch(Throwable e){return new CmdResult(false,-1,"","shizuku");}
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
