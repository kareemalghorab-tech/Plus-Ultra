package eg.kareem.pulse;
import java.io.*;
import java.util.*;
class Insight {
 static final long WEEK=604800000L;
 static double avg(List<Model.Point> rows,java.util.function.Predicate<Model.Point> f,int min){
  double s=0;int n=0;
  for(Model.Point p:rows)if(f.test(p)){s+=p.rate;n++;}
  return n<min?-1:s/n;
 }
 static String n(double d){return String.format(Locale.US,"%.1f",d);}
 static String study(List<Model.Point> rows,long at){
  double a=avg(rows,p->p.timestamp>=at-WEEK&&p.timestamp<at,10);
  double b=avg(rows,p->p.timestamp-p.durationMin*60000L>=at&&p.timestamp<at+WEEK,10);
  if(a<0||b<0)return Lang.pick("Collecting comparison readings (need 10 intervals before and 10 after)","بنجمع قياسات للمقارنة (محتاج 10 فترات قبل و10 بعد)");
  return Lang.pick("Before: ","قبل: ")+n(a)+Lang.pick(" • After: "," • بعد: ")+n(b)+Lang.pick(" %/hr (observation, not proof of causation)"," نقطة/س (ملاحظة، مش إثبات إنه السبب)");
 }
 static String parse(InputStream in)throws IOException {
  ByteArrayOutputStream buf=new ByteArrayOutputStream();
  byte[] part=new byte[8192];
  for(int n;(n=in.read(part))!=-1;){
   if(buf.size()+n>8388608)throw new IOException();
   buf.write(part,0,n);
  }
  StringBuilder power=new StringBuilder(),wake=new StringBuilder();
  BufferedReader lines=new BufferedReader(new StringReader(buf.toString("UTF-8")));
  boolean section=false;
  for(String line;(line=lines.readLine())!=null;){
   String s=line.trim();
   if(s.length()>2048)continue;
   if(s.startsWith("Estimated power use"))section=true;
   if(section&&s.isEmpty())section=false;
   if(section&&power.length()<3500)power.append(s).append('\n');
   if((s.startsWith("Wake lock ")||s.startsWith("WakeLock ")||s.startsWith("Wake lock:"))&&wake.length()<3500)wake.append(s).append('\n');
  }
  if(power.length()+wake.length()==0)return Lang.pick("No matching data found in report.","ملقتش بيانات متوافقة في التقرير.");
  return Lang.pick("System estimates (top results)\n","تقديرات النظام (أول النتائج)\n")+power+Lang.pick("\nWake locks • activity that may prevent sleep\n","\nWake locks • نشاط ممكن يمنع السكون\n")+wake+Lang.pick("\nA wakelock alone does not prove battery drain.","\nوجود قفل لوحده مش دليل على استنزاف.");
 }
}
