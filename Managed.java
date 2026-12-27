package eg.kareem.pulse;
import android.content.*;
final class Managed {
 static final String[] ids={"aod_off","wifi_scan_off","ble_scan_off"};
 static int index(String id){for(int i=0;i<3;i++)if(ids[i].equals(id))return i;return -1;}
 static boolean temp(Context c,String id){
  int i=index(id);if(i<0)return false;
  String k=Extras.keys[i];
  return Main.prefs(c).getBoolean("choice"+k,false)||Saver.state(c).getBoolean("restore"+k,false);
 }
 static boolean busy(Context c,String id){
  ExperimentEngine.Record r=ExperimentStore.loadActive(c);
  return r!=null&&r.tipId.equals(id);
 }
 static boolean avoid(Context c,String id){
  return Saver.activeMode(c)==PowerMode.ULTRA_120HZ&&("refresh_60".equals(id)||"anim_half".equals(id));
 }
 static String change(Context c,int i,int option){
  synchronized(Saver.class){
   String k=Extras.keys[i];TipsEngine.Tip t=TipsEngine.findTip(ids[i]);
   if(busy(c,t.id))return Lang.pick("Stop the active experiment first","أوقف التجربة الجارية أولًا");
   if(Extras.read(c,i)<0||(i==0?!TipsEngine.hasWriteSettings(c):!Extras.secure(c)))return Lang.pick("Check setting availability and permission","راجع إتاحة الإعداد والصلاحية");
   SharedPreferences p=Main.prefs(c),s=Saver.state(c);
   if(temp(c,t.id)){
    p.edit().putBoolean("choice"+k,false).commit();
    if(s.getBoolean("restore"+k,false)&&Extras.read(c,i)==0&&!Extras.write(c,i,1))return Lang.pick("Couldn't restore; kept original value","تعذر الاسترجاع، احتفظنا بالأصل");
    s.edit().remove("restore"+k).remove("manual"+k).commit();
   }
   if(!TipsEngine.restoreTip(c,t))return Lang.pick("Couldn't restore original; check permission","تعذر استرجاع الأصل، راجع الصلاحية");
   if(option==1){
    if(!p.edit().putBoolean("choice"+k,true).commit())return Lang.pick("Couldn't save choice","تعذر حفظ الاختيار");
    s.edit().remove("manual"+k).apply();
    if(Saver.active(c))Extras.apply(c,s.getInt("tier",0));
    sync(c);
    if(Saver.active(c)&&s.getInt("tier",0)>0&&Extras.read(c,i)!=0)return Lang.pick("Temporary selected, but system did not apply it","تم اختيار المؤقت لكن النظام لم يطبقه");
    return Lang.pick("Temporary pause is tied to Saver being active","الإيقاف المؤقت مرتبط بتشغيل التوفير");
   }
   if(option==2)return TipsEngine.applyTip(c,t,null)?Lang.pick("Permanent disable verified","تم التحقق من الإيقاف الدائم"):Lang.pick("Permanent change failed","تعذر التعديل الدائم");
   return Lang.pick("Management stopped while respecting external changes","تم إيقاف الإدارة مع احترام التعديلات الخارجية");
  }
 }
 static void sync(Context c){
  Store db=Store.get(c);
  java.util.Map<String,SettingsOwnership.Entry> all=db.loadOwnership();
  for(int i=0;i<3;i++){
   String k=Extras.keys[i];TipsEngine.SettingSpec spec=TipsEngine.findTip(ids[i]).specs[0];
   int v=Extras.read(c,i);if(v<0)continue;
   String live=""+v;
   boolean held=Saver.state(c).getBoolean("restore"+k,false),temp=temp(c,ids[i]);
   SharedPreferences sp=TipsEngine.prefs(c);
   String orig=sp.getString(TipsEngine.origKey(spec),null);
   SettingsOwnership.Entry prev=all.get(k);
   if(!temp&&orig==null&&(prev==null||prev.restored))continue;
   String mode=temp?"temporary":orig!=null?"permanent":"disabled";
   if(prev!=null&&mode.equals(prev.mode)&&live.equals(prev.currentValue))continue;
   db.upsertOwnership(new SettingsOwnership.Entry(k,spec.scope,held?"1":orig==null?live:orig,live,held?"0":sp.getString(TipsEngine.lastKey(spec),live),mode,System.currentTimeMillis(),temp?"adaptive":orig!=null?"permanent":"restore",!temp&&orig==null));
  }
 }
}
