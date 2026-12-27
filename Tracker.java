package eg.kareem.pulse;
/** Pure sampling rules, testable without Android. */
class Tracker {
 static final int RESET=0,WAIT=1,RECORD=2;
 static int step(int old,int now,long dt,int oldSaver,int saver){
  if(old<now||dt<=0||dt>7200000||oldSaver!=saver)return RESET;
  return dt<1500000?WAIT:RECORD;
 }
}
