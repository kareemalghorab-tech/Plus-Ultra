package eg.kareem.pulse;
class HistoryTest {
 public static void main(String[] args){
  History h=new History();
  h.add(1,2,"a","x");h.add(2,15,null,null);h.add(3,1,"a","x");h.add(4,1,"a","y");
  h.add(5,2,"a","x");h.add(6,23,"a","x");h.add(8,16,null,null);
  h.add(11,15,null,null);h.add(12,1,"b","z");h.end(15);
  if(h.screenTime!=10||h.wakes!=2||h.totals.get("a")!=5||h.totals.get("b")!=3)throw new AssertionError();
  System.out.println("History OK");
 }
}
