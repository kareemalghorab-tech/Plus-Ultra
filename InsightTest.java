package eg.kareem.pulse;
import java.io.*;
class InsightTest{
 public static void main(String[] args)throws Exception{
 String s=Insight.parse(new ByteArrayInputStream("Estimated power use (mAh):\n Uid 123: 15\n\nignored\n Wake lock demo: 23s partial".getBytes("UTF-8")));
 if(!s.contains("Uid 123")||!s.contains("demo")||s.contains("ignored"))throw new AssertionError();
 try{Insight.parse(new ByteArrayInputStream(new byte[8388609]));throw new AssertionError();}catch(IOException expected){}
 System.out.println("Report filters OK");
 }
}
