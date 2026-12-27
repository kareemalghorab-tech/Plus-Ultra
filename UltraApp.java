package eg.kareem.pulse;
public class UltraApp extends android.app.Application {
 public void onCreate(){
  super.onCreate();
  Lang.ar=Main.prefs(this).getBoolean("plus_arabic",false);
 }
}
