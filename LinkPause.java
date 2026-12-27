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
 public int onStartCommand(Intent intent,int flags,int id){
  if(intent==null||!"pause".equals(intent.getAction())){stopSelf();return START_NOT_STICKY;}
  if(tunnel!=null)return START_NOT_STICKY;
  String pkg=intent.getStringExtra("target");
  try{
   if(!eligible(this,pkg)||occupied(this)||prepare(this)!=null)throw new IllegalStateException();
   NotificationManager nm=getSystemService(NotificationManager.class);
   nm.createNotificationChannel(new NotificationChannel("pause",Lang.pick("Connection control","التحكم في الاتصال"),NotificationManager.IMPORTANCE_LOW));
   PendingIntent stop=PendingIntent.getService(this,2,new Intent(this,LinkPause.class).setAction("stop"),PendingIntent.FLAG_IMMUTABLE);
   Notification note=new Notification.Builder(this,"pause").setSmallIcon(android.R.drawable.ic_lock_idle_lock)
    .setContentTitle(Lang.pick("Pause internet temporarily • 30 min","إيقاف إنترنت مؤقت • 30 دقيقة")).setContentText(pkg).setOngoing(true)
    .setContentIntent(PendingIntent.getActivity(this,3,new Intent(this,Main.class),PendingIntent.FLAG_IMMUTABLE))
    .addAction(android.R.drawable.ic_delete,Lang.pick("Restore connection","إعادة الاتصال"),stop).build();
   startForeground(31,note);
   // Only the selected UID is routed to this local sink. No packet capture or forwarding.
   tunnel=new Builder().setSession("Plus Ultra • "+pkg).addAllowedApplication(pkg)
    .addAddress("192.0.2.1",32).addAddress("2001:db8::1",128)
    .addRoute("0.0.0.0",0).addRoute("::",0).establish();
   if(tunnel==null)throw new IllegalStateException();
   active=pkg;
   long end=SystemClock.elapsedRealtime()+1800000;
   getSystemService(AlarmManager.class).set(AlarmManager.ELAPSED_REALTIME,end,"restore",alarm,timer);
   timer.postDelayed(()->stopSelf(),1800000);
   Toast.makeText(this,Lang.pick("Connection paused temporarily","تم إيقاف الاتصال مؤقتًا"),Toast.LENGTH_SHORT).show();
  }catch(Exception ex){Toast.makeText(this,Lang.pick("Couldn't pause connection","تعذّر تفعيل إيقاف الاتصال"),Toast.LENGTH_LONG).show();stopSelf();}
  return START_NOT_STICKY;
 }
 final AlarmManager.OnAlarmListener alarm=()->stopSelf();
 public void onDestroy(){
  timer.removeCallbacksAndMessages(null);
  try{getSystemService(AlarmManager.class).cancel(alarm);}catch(Exception ignored){}
  try{if(tunnel!=null)tunnel.close();}catch(Exception ignored){}
  active=null;stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy();
 }
}
