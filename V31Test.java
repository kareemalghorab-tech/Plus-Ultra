package eg.kareem.pulse;
import java.nio.file.*;
public class V31Test {
 public static void main(String[] args)throws Exception{
 String input="Time on battery: 5h 38m 54s 578ms (100.0%) realtime, 2h 6m 5s 352ms (37.2%) uptime\nTime on battery screen off: 4h 13m 25s 120ms (74.8%) realtime, 40m 35s 894ms (12.0%) uptime\nAmount discharged permil while screen off: 32\nEstimated power use (mAh):\n Global\n screen: 136 apps: 136\n mobile_radio: 56.0 apps: 54\n wifi: 23.1 apps: 20\n UID 1000: 144 bg: 144\n UID 0: 72.9 bg: 72.9\n UID u0a378: 23.1 fg: 1.23\n Uid 1000: 1547 (616 packets over 15m) 31x\n Uid 0: 635 (34 packets over 21s) 5x";
 if(args.length>0)input=new String(Files.readAllBytes(Paths.get(args[0])),"UTF-8");
 BatteryStatsParser.Report r=BatteryStatsParser.parse(input,"eg.kareem.pulse.save");
 double off=IdleAnalyzer.analyze(r,0).screenOffSleepPct;
 System.out.println("sleep "+r.deepSleepPct+" off "+off+" drain "+r.screenOffDrainPerHr+" wifi "+r.wifiMah+" radio "+r.cellStandbyMah);
 int n=0;
 for(BatteryStatsParser.AppDrain a:r.topApps){
 if(a.uid.equals("1000")&&a.mah==144&&!a.restrictable)n++;
 if(a.uid.equals("0")&&a.mah==72.9&&!a.restrictable)n++;
 if(a.uid.equals("u0a378")&&a.mah==23.1)n++;
 }
 if(n!=3||Math.abs(off-83.98)>.1||Math.abs(r.screenOffDrainPerHr-.758)>.01||r.wifiMah!=23.1||r.cellStandbyMah!=56)throw new AssertionError("matched "+n);
 System.out.println("V31Test OK");
 }
}
