package eg.kareem.pulse;
class ReviewTest {
 public static void main(String[] args){
  History h=new History();h.add(0,1,"app","x");Review r=new Review();
  Model.Point p=new Model.Point(1,0,5,10);p.durationMin=30;
  for(int i=1;i<=3;i++){
   h.period.clear();h.split(i*1800000L);r.add(p,h.period);
   if(r.apps.get("app").flag()!=(i==3))throw new AssertionError();
  }
  h.end(6000000);if(h.totals.get("app")!=6000000)throw new AssertionError();
  p.estimated=10;for(int i=0;i<4;i++)r.add(p,h.period);
  if(r.apps.get("app").flag())throw new AssertionError();
  System.out.println("review ok");
 }
}
