package eg.kareem.pulse;
public class SuiteRunner {
 public static void main(String[] args)throws Exception{
  Lang.ar="ar".equals(args[0]);
  Class.forName("eg.kareem.pulse."+args[1]).getMethod("main",String[].class).invoke(null,(Object)new String[0]);
 }
}
