package eg.kareem.pulse;

import android.content.Context;
import android.graphics.*;
import android.view.MotionEvent;
import android.view.View;
import java.util.*;

class Charts {
 static final int BG_CARD = 0xff112530;
 static final int GRID = 0x26aec1d0;
 static final int MINT = 0xff74f1d0;
 static final int TEAL = 0xff46c2cb;
 static final int AMBER = 0xfff5b95b;
 static final int CORAL = 0xffff7a70;
 static final int WHITE = 0xfff2f6fa;
 static final int MUTED = 0xff9bb1c0;
 static final int TRACK = 0xff1c3745;

 static int rateColor(double r) {
  if (r <= 3.0) return MINT;
  if (r <= 6.0) return TEAL;
  if (r <= 10.0) return AMBER;
  return CORAL;
 }

 static float dp(Context c, float n) {
  return n * c.getResources().getDisplayMetrics().density;
 }

 /**
  * Circular battery ring gauge.
  */
 static class GaugeRingView extends View {
  private int level = -1;
  private boolean charging = false;
  private int saver = 0;
  private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final RectF oval = new RectF();

  GaugeRingView(Context c) {
   super(c);
   trackPaint.setStyle(Paint.Style.STROKE);
   trackPaint.setColor(TRACK);
   trackPaint.setStrokeCap(Paint.Cap.ROUND);
   arcPaint.setStyle(Paint.Style.STROKE);
   arcPaint.setStrokeCap(Paint.Cap.ROUND);
   textPaint.setColor(WHITE);
   textPaint.setTextAlign(Paint.Align.CENTER);
   textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
   subPaint.setColor(MUTED);
   subPaint.setTextAlign(Paint.Align.CENTER);
  }

  void setState(int level, boolean charging, int saver) {
   this.level = level;
   this.charging = charging;
   this.saver = saver;
   invalidate();
  }

  protected void onMeasure(int wSpec, int hSpec) {
   int size = Math.round(dp(getContext(), 172));
   setMeasuredDimension(resolveSize(size, wSpec), resolveSize(size, hSpec));
  }

  protected void onDraw(Canvas canvas) {
   int w = getWidth(), h = getHeight();
   int min = Math.min(w, h);
   float stroke = dp(getContext(), 12);
   float pad = stroke / 2f + dp(getContext(), 8);
   oval.set((w - min) / 2f + pad, (h - min) / 2f + pad, (w + min) / 2f - pad, (h + min) / 2f - pad);
   trackPaint.setStrokeWidth(stroke);
   arcPaint.setStrokeWidth(stroke);

   // Subtle open ring (270 degrees)
   canvas.drawArc(oval, 135f, 270f, false, trackPaint);

   int color = MINT;
   if (charging) color = TEAL;
   else if (level >= 0 && level <= 20) color = CORAL;
   else if (level >= 0 && level <= 35) color = AMBER;
   else if (saver == 1) color = 0xff9be7c4;
   arcPaint.setColor(color);

   if (level >= 0) {
    float sweep = 270f * Math.max(0, Math.min(100, level)) / 100f;
    canvas.drawArc(oval, 135f, sweep, false, arcPaint);
   }

   textPaint.setTextSize(dp(getContext(), 44));
   String mainTxt = level < 0 ? "—" : (level + "%");
   float cx = w / 2f;
   float cy = h / 2f + dp(getContext(), 10);
   canvas.drawText(mainTxt, cx, cy, textPaint);

   subPaint.setTextSize(dp(getContext(), 13));
   subPaint.setColor(charging ? TEAL : (saver == 1 ? MINT : MUTED));
   String subTxt = charging ? Lang.pick("⚡ Charging now","⚡ يشحن الآن") : (saver == 1 ? Lang.pick("Power saving","توفير الطاقة") : Lang.pick("On battery","على البطارية"));
   canvas.drawText(subTxt, cx, cy + dp(getContext(), 28), subPaint);
  }
 }

 /**
  * Interactive bar chart for recent drain samples with optional forecast dots.
  */
 static class DrainBarChart extends View {
  interface OnSelectListener {
   void onSelect(Model.Point p);
  }

  private List<Model.Point> points = Collections.emptyList();
  private int selected = -1;
  private OnSelectListener listener;
  private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint dotStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint selPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final RectF rect = new RectF();

  DrainBarChart(Context c) {
   super(c);
   gridPaint.setColor(GRID);
   gridPaint.setStrokeWidth(dp(c, 1));
   labelPaint.setColor(MUTED);
   labelPaint.setTextSize(dp(c, 10));
   dotPaint.setColor(WHITE);
   dotStroke.setColor(BG_CARD);
   dotStroke.setStyle(Paint.Style.STROKE);
   dotStroke.setStrokeWidth(dp(c, 1.5f));
   selPaint.setColor(0x2274f1d0);
  }

  void setData(List<Model.Point> all, OnSelectListener l) {
   this.listener = l;
   if (all == null || all.isEmpty()) {
    this.points = Collections.emptyList();
   } else {
    int start = Math.max(0, all.size() - 24);
    this.points = new ArrayList<>(all.subList(start, all.size()));
   }
   this.selected = this.points.isEmpty() ? -1 : this.points.size() - 1;
   invalidate();
  }

  protected void onMeasure(int wSpec, int hSpec) {
   int h = Math.round(dp(getContext(), 175));
   setMeasuredDimension(resolveSize(dpInt(300), wSpec), resolveSize(h, hSpec));
  }

  private int dpInt(float n) { return Math.round(dp(getContext(), n)); }

  public boolean onTouchEvent(MotionEvent ev) {
   if (points.isEmpty()) return false;
   if (ev.getAction() == MotionEvent.ACTION_DOWN || ev.getAction() == MotionEvent.ACTION_MOVE) {
    float left = dp(getContext(), 32);
    float right = getWidth() - dp(getContext(), 10);
    float usable = right - left;
    if (usable <= 0) return false;
    int idx = (int) ((ev.getX() - left) / (usable / points.size()));
    idx = Math.max(0, Math.min(points.size() - 1, idx));
    if (idx != selected) {
     selected = idx;
     invalidate();
     if (listener != null) listener.onSelect(points.get(idx));
    }
    return true;
   }
   return super.onTouchEvent(ev);
  }

  protected void onDraw(Canvas canvas) {
   float w = getWidth(), h = getHeight();
   float left = dp(getContext(), 32);
   float right = w - dp(getContext(), 10);
   float top = dp(getContext(), 14);
   float bottom = h - dp(getContext(), 26);
   float usableW = right - left;
   float usableH = bottom - top;

   if (points.isEmpty()) {
    labelPaint.setTextAlign(Paint.Align.CENTER);
    labelPaint.setTextSize(dp(getContext(), 13));
    canvas.drawText(Lang.pick("Not enough samples yet","لا توجد عينات كافية بعد"), w / 2f, h / 2f, labelPaint);
    return;
   }

   double maxVal = 8.0;
   for (Model.Point p : points) {
    if (p.rate > maxVal) maxVal = p.rate;
    if (p.estimated > maxVal) maxVal = p.estimated;
   }
   maxVal = Math.ceil(maxVal / 2.0) * 2.0;

   // Grid lines + Y labels
   labelPaint.setTextAlign(Paint.Align.LEFT);
   labelPaint.setTextSize(dp(getContext(), 10));
   for (int g = 0; g <= 4; g++) {
    float frac = g / 4f;
    float y = bottom - frac * usableH;
    canvas.drawLine(left, y, right, y, gridPaint);
    double val = maxVal * frac;
    canvas.drawText(String.format(Locale.US, "%.0f", val), dp(getContext(), 4), y + dp(getContext(), 3.5f), labelPaint);
   }

   int n = points.size();
   float slot = usableW / n;
   float barW = Math.max(dp(getContext(), 4), slot * 0.62f);

   for (int i = 0; i < n; i++) {
    Model.Point p = points.get(i);
    float cx = left + slot * i + slot / 2f;
    if (i == selected) {
     rect.set(left + slot * i, top, left + slot * (i + 1), bottom);
     canvas.drawRoundRect(rect, dp(getContext(), 4), dp(getContext(), 4), selPaint);
    }
    float barH = (float) (p.rate / maxVal) * usableH;
    if (barH < dp(getContext(), 3) && p.rate >= 0) barH = dp(getContext(), 3);
    rect.set(cx - barW / 2f, bottom - barH, cx + barW / 2f, bottom);
    barPaint.setColor(rateColor(p.rate));
    if (i != selected) barPaint.setAlpha(200);
    else barPaint.setAlpha(255);
    canvas.drawRoundRect(rect, dp(getContext(), 3), dp(getContext(), 3), barPaint);

    if (p.estimated >= 0) {
     float ey = bottom - (float) (p.estimated / maxVal) * usableH;
     canvas.drawCircle(cx, ey, dp(getContext(), 3.2f), dotPaint);
     canvas.drawCircle(cx, ey, dp(getContext(), 3.2f), dotStroke);
    }

    if (i == 0 || i == n - 1 || (n > 8 && i % Math.max(1, n / 5) == 0)) {
     labelPaint.setTextAlign(Paint.Align.CENTER);
     labelPaint.setColor(i == selected ? MINT : MUTED);
     canvas.drawText(String.format(Locale.US, "%02d", p.hour), cx, bottom + dp(getContext(), 16), labelPaint);
    }
   }
   labelPaint.setColor(MUTED);
  }
 }

 /**
  * 24-hour average drain profile chart highlighting the current local hour.
  */
 static class HourlyProfileChart extends View {
  private Model.HourlyStats stats = new Model.HourlyStats();
  private int currentHour = 0;
  private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final RectF rect = new RectF();

  HourlyProfileChart(Context c) {
   super(c);
   gridPaint.setColor(GRID);
   gridPaint.setStrokeWidth(dp(c, 1));
   labelPaint.setColor(MUTED);
   labelPaint.setTextSize(dp(c, 10));
  }

  void setData(Model.HourlyStats stats, int currentHour) {
   this.stats = stats != null ? stats : new Model.HourlyStats();
   this.currentHour = ((currentHour % 24) + 24) % 24;
   invalidate();
  }

  protected void onMeasure(int wSpec, int hSpec) {
   int h = Math.round(dp(getContext(), 150));
   setMeasuredDimension(resolveSize(Math.round(dp(getContext(), 300)), wSpec), resolveSize(h, hSpec));
  }

  protected void onDraw(Canvas canvas) {
   float w = getWidth(), h = getHeight();
   float left = dp(getContext(), 30);
   float right = w - dp(getContext(), 8);
   float top = dp(getContext(), 12);
   float bottom = h - dp(getContext(), 24);
   float usableW = right - left;
   float usableH = bottom - top;

   double maxVal = 6.0;
   boolean any = false;
   for (int hr = 0; hr < 24; hr++) {
    if (stats.avgRates[hr] >= 0) {
     any = true;
     if (stats.avgRates[hr] > maxVal) maxVal = stats.avgRates[hr];
    }
   }
   if (!any) {
    labelPaint.setTextAlign(Paint.Align.CENTER);
    labelPaint.setTextSize(dp(getContext(), 13));
    canvas.drawText(Lang.pick("Today's curve appears after collecting samples","سيظهر منحنى اليوم بعد جمع عينات"), w / 2f, h / 2f, labelPaint);
    return;
   }
   maxVal = Math.ceil(maxVal / 2.0) * 2.0;

   labelPaint.setTextAlign(Paint.Align.LEFT);
   labelPaint.setTextSize(dp(getContext(), 10));
   for (int g = 0; g <= 2; g++) {
    float frac = g / 2f;
    float y = bottom - frac * usableH;
    canvas.drawLine(left, y, right, y, gridPaint);
    canvas.drawText(String.format(Locale.US, "%.0f", maxVal * frac), dp(getContext(), 4), y + dp(getContext(), 3.5f), labelPaint);
   }

   float slot = usableW / 24f;
   float barW = Math.max(dp(getContext(), 3), slot * 0.65f);
   for (int hr = 0; hr < 24; hr++) {
    float cx = left + slot * hr + slot / 2f;
    double v = stats.avgRates[hr];
    if (v >= 0) {
     float barH = Math.max(dp(getContext(), 3), (float) (v / maxVal) * usableH);
     rect.set(cx - barW / 2f, bottom - barH, cx + barW / 2f, bottom);
     barPaint.setColor(hr == currentHour ? MINT : TEAL);
     barPaint.setAlpha(hr == currentHour ? 255 : 155);
     canvas.drawRoundRect(rect, dp(getContext(), 2.5f), dp(getContext(), 2.5f), barPaint);
    } else {
     rect.set(cx - barW / 2f, bottom - dp(getContext(), 2), cx + barW / 2f, bottom);
     barPaint.setColor(hr == currentHour ? MINT : TRACK);
     barPaint.setAlpha(hr == currentHour ? 180 : 255);
     canvas.drawRect(rect, barPaint);
    }
    if (hr % 4 == 0 || hr == currentHour) {
     labelPaint.setTextAlign(Paint.Align.CENTER);
     labelPaint.setColor(hr == currentHour ? MINT : MUTED);
     canvas.drawText(String.format(Locale.US, "%02d", hr), cx, bottom + dp(getContext(), 15), labelPaint);
    }
   }
   labelPaint.setColor(MUTED);
  }
 }
}
