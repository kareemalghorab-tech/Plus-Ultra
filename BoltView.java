package eg.kareem.pulse;
import android.graphics.*;
import android.view.View;
import android.content.Context;
final class BoltView extends View {
 final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
 final int value;
 BoltView(Context c,int v){super(c);value=v;setContentDescription(Lang.pick("Battery ","البطارية ")+(v<0?"—":v+"%"));}
 protected void onDraw(Canvas c){
  float x=getWidth()/2f,y=getHeight()/2f;
  c.translate(x,y);float s=Math.min(x/170,y/106);c.scale(s,s);
  p.setShader(new RadialGradient(0,0,150,0x662579e9,0x00072850,Shader.TileMode.CLAMP));
  c.drawCircle(0,0,150,p);p.setShader(null);
  for(int side:new int[]{-1,1}){
   c.save();c.scale(side,side);
   Path z=new Path();z.moveTo(165,-42);z.lineTo(136,-10);z.lineTo(148,-9);z.lineTo(106,18);z.lineTo(116,-4);z.lineTo(87,12);
   p.setStyle(Paint.Style.STROKE);p.setStrokeJoin(Paint.Join.MITER);
   for(int j=3;j>0;j--){p.setStrokeWidth(j==1?1.7f:j*3);p.setColor(j==1?0xff65ffe0:0x2024caff);c.drawPath(z,p);}
   p.setColor(0x998affef);p.setStrokeWidth(1);c.drawLine(122,8,145,13,p);c.drawLine(145,13,157,28,p);
   c.restore();
  }
  p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(8);p.setStrokeCap(Paint.Cap.ROUND);
  RectF r=new RectF(-82,-82,82,82);
  p.setColor(0xff1c3559);c.drawArc(r,126,288,false,p);
  if(value>0){p.setShader(new LinearGradient(-82,0,82,0,new int[]{0xff397aff,0xff22cffb,0xff64ffcd},null,Shader.TileMode.CLAMP));c.drawArc(r,126,2.88f*value,false,p);p.setShader(null);}
  p.setStrokeWidth(1);p.setColor(0x7796cbff);
  for(int i=0;i<=48;i++){c.save();c.rotate(126+6*i);c.drawLine(92,0,i%6==0?99:95,0,p);c.restore();}
  p.setStyle(Paint.Style.FILL);p.setTextAlign(Paint.Align.CENTER);p.setColor(Color.WHITE);
  p.setTypeface(Typeface.create("sans-serif-medium",0));p.setTextSize(value==100?47:53);c.drawText(value<0?"—":value+"%",0,12,p);
  p.setTextSize(12);p.setColor(0xffa5bfde);c.drawText(Lang.pick("BATTERY","البطارية"),0,36,p);
  Path b=new Path();b.moveTo(6,56);b.lineTo(-10,76);b.lineTo(-1,76);b.lineTo(-6,93);b.lineTo(11,70);b.lineTo(2,70);b.close();p.setColor(0xff56ffdc);c.drawPath(b,p);
 }
}
