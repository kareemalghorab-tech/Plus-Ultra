package eg.kareem.pulse;
import java.util.*;
class History {
 long first=-1,last=-1,screenStart=-1,screenTime;
 int wakes;
 final Map<String,Long> totals=new HashMap<>(), starts=new HashMap<>();
 final Map<String,Set<String>> active=new HashMap<>();
 final Map<String,Long> period=new HashMap<>();
 void split(long t){
  for(String pkg:new ArrayList<>(starts.keySet())){
   long delta=Math.max(0,t-starts.put(pkg,t));
   totals.put(pkg,totals.getOrDefault(pkg,0L)+delta);
   period.put(pkg,period.getOrDefault(pkg,0L)+delta);
  }
 }
 void stop(String name,long time){
  Long start=starts.remove(name);
  if(start!=null)period.put(name,period.getOrDefault(name,0L)+Math.max(0,time-start));
  if(start!=null) totals.put(name,totals.getOrDefault(name,0L)+Math.max(0,time-start));
  active.remove(name);
 }
 void end(long time){
  for(String name:new ArrayList<>(starts.keySet()))stop(name,time);
  if(screenStart>=0)screenTime+=Math.max(0,time-screenStart);
  screenStart=-1;
 }
 void add(long time,int type,String name,String id){
  if(type!=1&&type!=2&&type!=15&&type!=16&&type!=23&&type!=26&&type!=27)return;
  if(first<0)first=time;
  last=time;
  if(type==15){if(screenStart<0){screenStart=time;wakes++;}return;}
  if(type==16||type==26||type==27){end(time);return;}
  if(name==null)return;
  if(type==1){
   starts.putIfAbsent(name,time);
   active.computeIfAbsent(name,k->new HashSet<>()).add(id);
  }else{
   Set<String> set=active.get(name);
   if(set!=null&&set.remove(id)&&set.isEmpty())stop(name,time);
  }
 }
}
