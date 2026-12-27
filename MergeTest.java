package eg.kareem.pulse;
import java.util.*;
class MergeTest{
 public static void main(String[] a){
  for(String s:new String[]{"{\"mode\":13}","{\"mode\":1,\"unknown\":true}","{\"mode\":1,\"mode\":3}","{\"mode\":0,}","{\"mode\":1,\"timeout_tier1_ms\":1}","{\"mode\":1,\"app_recommendations\":{\"a.b\":\"shell\"}}"})if(ChatGptBridge.parseAndValidate(s).valid)throw new AssertionError(s);
  for(int i=0;i<=12;i++)if(PowerMode.of(i).id!=i||!ChatGptBridge.parseAndValidate("{\"mode\":"+i+"}").valid)throw new AssertionError();
  if(BatteryStatsParser.parseDurationMs("1m 7ms")!=60007L)throw new AssertionError();
  if(!SmartWhitelist.isProtected("com.sec.android.app.shealth","",Collections.singleton("com.sec.android.app.shealth"),null))throw new AssertionError();
  BatteryStatsParser.Report bs=new BatteryStatsParser.Report();
  bs.topApps.add(new BatteryStatsParser.AppDrain("u0a123","com.sec.android.app.shealth",162));
  if(!AdaptiveAi.plan(null,bs,Collections.emptyMap(),Collections.emptySet(),Collections.emptySet(),PowerMode.of(1),1000).isEmpty())throw new AssertionError("single cumulative reading");
  System.out.println("Merge tests OK");
 }
}
