package eg.kareem.pulse;
import java.util.*;
class Review {
 static class Record {
  int seen,high;
  double sum;
  boolean flag(){return seen>=3&&high>=3&&high*2>=seen;}
 }
 final Map<String,Record> apps=new HashMap<>();
 void add(Model.Point p,Map<String,Long> usage){
  if(p.durationMin<25||p.durationMin>120)return;
  double limit=Math.max(8,p.estimated>0?p.estimated*1.35:8);
  for(Map.Entry<String,Long> v:usage.entrySet()){
   if(v.getValue()<p.durationMin*15000L)continue;
   Record r=apps.computeIfAbsent(v.getKey(),s->new Record());
   r.seen++;r.sum+=p.rate;if(p.rate>=limit)r.high++;
  }
 }
}
