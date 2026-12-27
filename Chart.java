package eg.kareem.pulse;
import android.content.Context;
import android.graphics.*;
import android.view.View;
import java.util.*;
/** Bars of the latest 48 measured periods (oldest on the left). */
class Chart extends View {
 private final List<Model.Point> rows;
 private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
 Chart(Context c,List<Model.Point> all){
  super(c);rows=all.subList(Math.max(0,all.size()-48),all.size());
  double max=0;for(Model.Point p:rows)max=Math.max(max,p.rate);
  setContentDescription(Lang.pick("Drain rate chart, peak value ","رسم لمعدل السحب، أعلى قيمة ")+Math.round(max)+Lang.pick(" percent/hr"," نقطة في الساعة"));
 }
 protected void onDraw(Canvas c){
  float d=getResources().getDisplayMetrics().density,w=getWidth(),h=getHeight(),top=20*d;
  double max=1;for(Model.Point p:rows)max=Math.max(max,p.rate);
  paint.setColor(0xffaec1d0);paint.setTextSize(12*d);
  c.drawText(Lang.pick("Peak: ","أعلى: ")+Math.round(max)+Lang.pick("%/hr","٪/ساعة"),0,12*d,paint);
  float slot=w/48;
  for(int i=0;i<rows.size();i++){
   Model.Point p=rows.get(i);
   paint.setColor(p.saver==1?0xffffc857:0xff74f1d0);
   float y=h-Math.max(2*d,(float)(p.rate/max)*(h-top));
   c.drawRect(i*slot+d,y,(i+1)*slot-d,h,paint);
  }
 }
}
