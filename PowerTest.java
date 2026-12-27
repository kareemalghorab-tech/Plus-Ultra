package eg.kareem.pulse;
class PowerTest {
 public static void main(String[] args){
  for(int v=0;v<=255;v++){
   int a=PowerRule.target(v,true,1),b=PowerRule.target(v,true,2);
   if(a>v||b>a||b<0||PowerRule.target(v,true,0)!=v)throw new AssertionError();
  }
  if(PowerRule.target(60000,false,1)!=30000||PowerRule.target(60000,false,2)!=15000||PowerRule.target(10000,false,1)!=10000||PowerRule.tier(10,true,11,15,2)!=0||PowerRule.tier(20,false,0,0,0)!=2||PowerRule.tier(80,false,1,12,1)!=2||PowerRule.tier(80,false,2,3,2)!=1)throw new AssertionError();
  System.out.println("Power rules OK");
 }
}
