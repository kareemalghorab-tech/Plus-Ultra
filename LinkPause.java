package eg.kareem.pulse;
import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.os.*;
import android.net.*;
import android.widget.Toast;
public class LinkPause extends VpnService {
 static volatile String active;
 private ParcelFileDescriptor tunnel;
 private final Handler timer=new Handler(Looper.getMainLooper());
 static boolean eligible(Context c,String pkg){
  try{
   PackageManager pm=c.getPackageManager();
   ApplicationInfo ai=pm.getApplicationInfo(pkg,0);
   PackageInfo pi=pm.getPackageInfo(pkg,0);
   return !pkg.equals(c.getPackageName())&&pi.sharedUserId==null&&(ai.flags&ApplicationInfo.FLAG_SYSTEM)==0&&pm.getLaunchIntentForPackage(pkg)!=null;
  }catch(Exception ex){return false;}
 }
 static boolean occupied(Context c){
  ConnectivityManager cm=c.getSystemService(ConnectivityManager.class);
  for(Network n:cm.getAllNetworks()){
   NetworkCapabilities caps=cm.getNetworkCapabilities(n);
   if(caps!=null&&caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))return true;
  }
  return false;
 }
 static final int START_OK = 0;
 static final int START_ALREADY_RUNNING = 1;
 static final int START_REJECT_INVALID = 2;
 static final int START_REJECT_OCCUPIED = 3;
 static final int START_REJECT_CONSENT = 4;

 /** Pure-Java lifecycle decision helper (unit-testable without Android). */
 static int evaluateStart(boolean alreadyRunning, boolean validTarget, boolean vpnOccupied, boolean vpnPrepared) {
  if (alreadyRunning) return START_ALREADY_RUNNING;
  if (!validTarget) return START_REJECT_INVALID;
  if (vpnOccupied) return START_REJECT_OCCUPIED;
  if (!vpnPrepared) return START_REJECT_CONSENT;
  return START_OK;
 }

 private Notification buildNotification(String pkg) {
  NotificationManager nm = getSystemService(NotificationManager.class);
  if (nm != null && nm.getNotificationChannel("pause") == null) {
   nm.createNotificationChannel(new NotificationChannel("pause", Lang.pick("Connection control","التحكم في الاتصال"), NotificationManager.IMPORTANCE_LOW));
  }
  PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, LinkPause.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
  String label = (pkg == null || pkg.isEmpty()) ? Lang.pick("Validating…","جارٍ التحقق…") : pkg;
  return new Notification.Builder(this, "pause").setSmallIcon(android.R.drawable.ic_lock_idle_lock)
   .setContentTitle(Lang.pick("Pause internet temporarily • 30 min","إيقاف إنترنت مؤقت • 30 دقيقة")).setContentText(label).setOngoing(true)
   .setContentIntent(PendingIntent.getActivity(this, 3, new Intent(this, Main.class), PendingIntent.FLAG_IMMUTABLE))
   .addAction(android.R.drawable.ic_delete, Lang.pick("Restore connection","إعادة الاتصال"), stop).build();
 }

 private void enterForeground(Notification note) {
  if (Build.VERSION.SDK_INT >= 34) {
   startForeground(31, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED);
  } else {
   startForeground(31, note);
  }
 }

 public int onStartCommand(Intent intent,int flags,int id){
  if(intent==null||!"pause".equals(intent.getAction())){stopSelf();return START_NOT_STICKY;}
  String pkg=intent.getStringExtra("target");
  // Enter foreground immediately before any validation/early exit to avoid
  // ForegroundServiceDidNotStartInTimeException on API 31+.
  boolean fgEntered=false;
  try{
   enterForeground(buildNotification(pkg));
   fgEntered=true;
  }catch(Exception ex){
   android.util.Log.w("PulseK","LinkPause startForeground failed",ex);
   Toast.makeText(this,Lang.pick("Couldn't pause connection","تعذّر تفعيل إيقاف الاتصال"),Toast.LENGTH_LONG).show();
   stopSelf();
   return START_NOT_STICKY;
  }
  int decision=evaluateStart(tunnel!=null,pkg!=null&&eligible(this,pkg),occupied(this),prepare(this)==null);
  if(decision==START_ALREADY_RUNNING){
   String cur=active!=null?active:Lang.pick("another app","تطبيق آخر");
   Toast.makeText(this,Lang.pick("Connection pause is already active for ","إيقاف الاتصال نشط بالفعل للتطبيق ")+cur,Toast.LENGTH_SHORT).show();
   return START_NOT_STICKY;
  }
  if(decision!=START_OK){
   if(fgEntered)stopForeground(STOP_FOREGROUND_REMOVE);
   Toast.makeText(this,Lang.pick("Couldn't pause connection","تعذّر تفعيل إيقاف الاتصال"),Toast.LENGTH_LONG).show();
   stopSelf();
   return START_NOT_STICKY;
  }
  try{
   // Only the selected UID is routed to this local sink. No packet capture or forwarding.
   tunnel=new Builder().setSession("Plus Ultra • "+pkg).addAllowedApplication(pkg)
    .addAddress("192.0.2.1",32).addAddress("2001:db8::1",128)
    .addRoute("0.0.0.0",0).addRoute("::",0).establish();
   if(tunnel==null)throw new IllegalStateException("VPN tunnel establish returned null");
   active=pkg;
   long end=SystemClock.elapsedRealtime()+1800000;
   getSystemService(AlarmManager.class).set(AlarmManager.ELAPSED_REALTIME,end,"restore",alarm,timer);
   timer.postDelayed(()->stopSelf(),1800000);
   Toast.makeText(this,Lang.pick("Connection paused temporarily","تم إيقاف الاتصال مؤقتًا"),Toast.LENGTH_SHORT).show();
  }catch(Exception ex){
   android.util.Log.w("PulseK","LinkPause tunnel failed",ex);
   stopForeground(STOP_FOREGROUND_REMOVE);
   Toast.makeText(this,Lang.pick("Couldn't pause connection","تعذّر تفعيل إيقاف الاتصال"),Toast.LENGTH_LONG).show();
   stopSelf();
  }
  return START_NOT_STICKY;
 }
 final AlarmManager.OnAlarmListener alarm=()->stopSelf();
 public void onDestroy(){
  timer.removeCallbacksAndMessages(null);
  try{AlarmManager am=getSystemService(AlarmManager.class);if(am!=null)am.cancel(alarm);}catch(Exception ignored){}
  try{if(tunnel!=null){tunnel.close();tunnel=null;}}catch(Exception ignored){}
  active=null;stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy();
 }
}
