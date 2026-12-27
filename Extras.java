package eg.kareem.pulse;
import android.provider.Settings;
import android.content.*;
final class Extras {
 static final String[] keys={"aod_mode","wifi_scan_always_enabled","ble_scan_always_enabled"};
 static String[] names(){return new String[]{"Always On Display",Lang.pick("Wi-Fi location scanning","مسح Wi-Fi للموقع"),Lang.pick("Bluetooth location scanning","مسح Bluetooth للموقع")};}
 static boolean secure(Context c){return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")==0;}
 static int read(Context c,int id){
  try{
   String s=id==0?Settings.System.getString(c.getContentResolver(),keys[id]):Settings.Global.getString(c.getContentResolver(),keys[id]);
   return "1".equals(s)?1:"0".equals(s)?0:-1;
  }catch(RuntimeException e){return -1;}
 }
 static boolean write(Context c,int id,int v){
  try{
   if(id>0&&!secure(c))return false;
   ContentResolver r=c.getContentResolver();
   boolean ok=id==0?Settings.System.putInt(r,keys[id],v):Settings.Global.putInt(r,keys[id],v);
   return ok&&read(c,id)==v;
  }catch(RuntimeException e){return false;}
 }
 static boolean pending(SharedPreferences s){
  for(String k:keys)if(s.getBoolean("restore"+k,false))return true;
  return false;
 }
 static String apply(Context c,int tier){
  SharedPreferences s=Saver.state(c),opts=Main.prefs(c);
  StringBuilder report=new StringBuilder();
  for(int i=0;i<keys.length;i++){
   String k=keys[i],undo="restore"+k,skip="manual"+k;
   boolean held=s.getBoolean(undo,false),enabled=opts.getBoolean("choice"+k,false);
   if(!held&&!enabled)continue;
   int val=read(c,i);
   String result;
   if(val<0)result=Lang.pick("Unavailable","غير متاح");
   else if(held&&val==1){
    s.edit().remove(undo).putBoolean(skip,true).apply();result=Lang.pick("External change","تغيير خارجي");
   }else if(!enabled||tier==0){
    if(!held)continue;
    if(write(c,i,1)){s.edit().remove(undo).apply();result=Lang.pick("Restored","تم الاسترجاع");}
    else result=Lang.pick("Couldn't restore","تعذر الاسترجاع");
   }else if(s.getBoolean(skip,false))result=Lang.pick("Your change was respected","تم احترام تعديلك");
   else if(val==0)result=held?Lang.pick("Off","متوقف"):Lang.pick("Was off","كان متوقفًا");
   else if(i>0&&!secure(c))result=Lang.pick("Needs ADB","يحتاج ADB");
   else if(!s.edit().putBoolean(undo,true).commit())result=Lang.pick("Backup failed","فشل النسخ الاحتياطي");
   else if(write(c,i,0))result=Lang.pick("Value changed","تم تغيير القيمة");
   else{if(read(c,i)==1)s.edit().remove(undo).apply();result=Lang.pick("System rejected change","رفض النظام التعديل");}
   report.append("\n").append(names()[i]).append(" • ").append(result);
  }
  return report.toString();
 }
}
