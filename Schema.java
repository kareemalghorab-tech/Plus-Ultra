package eg.kareem.pulse;
import java.util.*;
import java.util.regex.*;
final class Schema {
 private static final Pattern FIELD=Pattern.compile("\\s*\"([A-Za-z_0-9]+)\"\\s*:\\s*(true|false|0|[1-9][0-9]{0,14}|\"[^\"\\\\\\x00-\\x1F]{0,240}\"|\\{[^{}]*\\})\\s*([,}]?)");
 private static final Pattern APP=Pattern.compile("\\s*\"([A-Za-z][A-Za-z0-9_.]+)\"\\s*:\\s*(\"rare\"|\"restricted\"|1|2)\\s*([,}]?)");
 static boolean valid(String json,boolean apps){
  if(!json.startsWith("{")||!json.endsWith("}"))return false;
  if(apps&&json.substring(1,json.length()-1).trim().isEmpty())return true;
  int i=1;Set<String> seen=new HashSet<>();
  Matcher m=(apps?APP:FIELD).matcher(json);
  while(i<json.length()){
   if(!m.region(i,json.length()).lookingAt()||!seen.add(m.group(1)))return false;
   String key=m.group(1),v=m.group(2);
   if(!apps){
    switch(key){
     case "schema_version":if(!v.matches("[12]"))return false;break;
     case "autopilot_level":if(!v.matches("[0-3]"))return false;break;
     case "budget_target_pct":if(!v.matches("[1-5][0-9]|60"))return false;break;
     case "budget_charge_hour":if(!v.matches("[0-9]|1[0-9]|2[0-3]"))return false;break;
     case "expires_at_ms":if(!v.equals("0")&&!v.matches("[0-9]{13}"))return false;break;
     case "explanation":if(!v.startsWith("\""))return false;break;
     case "mode":if(!v.matches("[0-9]|1[0-2]"))return false;break;
     case "timeout_tier1_ms":case "timeout_tier2_ms":
      if(!v.matches("[0-9]{1,6}"))return false;
      int t=Integer.parseInt(v);if(key.contains("tier1")?(t<15000||t>120000):(t<10000||t>60000))return false;break;
     case "app_recommendations":if(!valid(v,true))return false;break;
     case "predictive_peak":case "alerts_enabled":case "auto_mode_enabled":case "auto_mode_lock":case "exp_auto_advance":case "wifi_scan_off":case "ble_scan_off":case "mobile_data_idle_off":
      if(!v.equals("true")&&!v.equals("false"))return false;break;
     default:return false;
    }
   }
   i=m.end();
   if(m.group(3).equals("}"))return i==json.length();
   if(!m.group(3).equals(","))return false;
  }
  return false;
 }
}
