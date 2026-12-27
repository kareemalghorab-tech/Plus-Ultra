package eg.kareem.pulse;
import java.util.*;
public class PlusTest {
 public static void main(String[] args){
  for(int id:PowerMode.ALL){
   String desc=PowerMode.of(id).desc;
   if(desc.matches(".*[ا-ي].*")!=Lang.ar)throw new AssertionError("Language "+id);
  }
  Model.Point p=new Model.Point(1800000000000L,6,1,0,1,29.5,1,3,55,80,77,4,2,1,.89,4140,3900000,-50,3,0,88.5);
  for(Model.Point q:Arrays.asList(DataCodec.fromJson(DataCodec.toJson(Arrays.asList(p))).get(0),DataCodec.fromCsv(DataCodec.toCsv(Arrays.asList(p))).get(0))){
   if(q.chargeUah!=p.chargeUah||q.screenOnFrac!=p.screenOnFrac||q.mahHr!=p.mahHr||q.cellLevel!=3)throw new AssertionError("Backup telemetry");
  }
  if(Math.abs(LocalMl.features(p)[1]-1)>1e-6||Model.beforeInterval(p).screenOn!=-1)throw new AssertionError("forecast input");
  if(UidResolver.resolve("u10a200",Arrays.asList("com.example.app")).restrictable)throw new AssertionError("work profile");
  if(BatteryStatsParser.parseDurationMs("-5m")!=0)throw new AssertionError("duration");
  System.out.println("Plus Ultra: modes, language, CSV, JSON, prediction and profile checks OK");
 }
}
