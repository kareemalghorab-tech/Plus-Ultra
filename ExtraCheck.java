package eg.kareem.pulse;
import java.util.*;
class ExtraCheck {
 public static void main(String[] args){
  List<Model.Point> rows=new ArrayList<>();
  Model.Point q=new Model.Point(0,0,3,0);
  for(int i=0;i<11;i++)rows.add(new Model.Point(12,1,7,9));
  if(Model.estimate(rows,q)!=-1)throw new AssertionError();
  for(int i=0;i<5;i++)rows.add(new Model.Point(23,0,3,2));
  if(Math.abs(Model.estimate(rows,q)-2)>1e-6)throw new AssertionError();
  if(Math.abs(Model.estimate(rows,rows.get(0))-9)>1e-6)throw new AssertionError();
  double[] e=Model.evaluate(rows);
  if(e[2]!=4||Model.useKnn(e))throw new AssertionError();
  if(!Model.useKnn(new double[]{1,2,10})||Model.useKnn(new double[]{2,2,20}))throw new AssertionError();
  if(Tracker.step(50,48,1800000,0,0)!=Tracker.RECORD)throw new AssertionError();
  if(Tracker.step(50,50,60000,0,0)!=Tracker.WAIT)throw new AssertionError();
  if(Tracker.step(50,60,1800000,0,0)!=Tracker.RESET||Tracker.step(50,48,7200001,0,0)!=Tracker.RESET||Tracker.step(50,48,1800000,0,1)!=Tracker.RESET||Tracker.step(-1,48,1800000,0,0)!=Tracker.RESET)throw new AssertionError();
  java.lang.System.out.println("all checks passed");
 }
}
