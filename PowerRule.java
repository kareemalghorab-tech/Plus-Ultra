package eg.kareem.pulse;

class PowerRule {
 static int tier(int level, boolean plugged, double recent, double forecast, int prior) {
  if (plugged) return 0;
  if (level <= 20 || recent >= 10 || forecast >= 10) return 2;
  if (prior == 2 && (level <= 23 || recent >= 8 || forecast >= 8)) return 2;
  return 1;
 }

 /**
  * Upgraded rule combining battery level, drain rates, thermal state, peak hour forecast, and runway to 20%.
  */
 static int smartTier(int level, boolean plugged, double recent, double forecast,
                      double tempC, int thermalStatus, double hourAvg, int hourCount,
                      double minutesTo20, int prior, boolean predictivePeak) {
  if (plugged) return 0;
  if (level <= 20 || recent >= 10 || forecast >= 10) return 2;
  if (Double.isFinite(tempC) && tempC >= 39.0) return 2;
  if (thermalStatus >= 2) return 2; // THERMAL_STATUS_MODERATE+
  if (minutesTo20 > 0 && minutesTo20 <= 90) return 2;
  if (predictivePeak && hourCount >= 2 && hourAvg >= 11.0 && level <= 45) return 2;
  if (prior == 2 && (level <= 23 || recent >= 8 || forecast >= 8
      || (Double.isFinite(tempC) && tempC >= 36.5) || thermalStatus >= 1)) {
   return 2;
  }
  return 1;
 }

 static String smartReason(int level, boolean plugged, double recent, double forecast,
                           double tempC, int thermalStatus, double hourAvg, int hourCount,
                           double minutesTo20, int prior, boolean predictivePeak) {
  if (plugged) return Lang.pick("Charging — settings restored","متصل بالشاحن — الإعدادات مسترجعة");
  if (level >= 0 && level <= 20) return Lang.pick("Battery ≤ 20% — strong saving","البطارية ≤ 20% — توفير قوي");
  if (Double.isFinite(tempC) && tempC >= 39.0) return Lang.pick("High temperature (","حرارة مرتفعة (") + String.format(java.util.Locale.US, "%.1f", tempC) + Lang.pick("°C) — battery protection","°C) — حماية البطارية");
  if (thermalStatus >= 2) return Lang.pick("CPU thermal throttling — strong saving","إجهاد حراري للمعالج — توفير قوي");
  if (recent >= 10) return Lang.pick("Recent drain high (≥ 10 %/hr)","آخر سحب مرتفع (≥ 10 نقطة/س)");
  if (forecast >= 10) return Lang.pick("Expected drain high (≥ 10 %/hr)","السحب المتوقع مرتفع (≥ 10 نقطة/س)");
  if (minutesTo20 > 0 && minutesTo20 <= 90) return Lang.pick("Less than 1.5 hr until 20%","أقل من ساعة ونصف للوصول إلى 20%");
  if (predictivePeak && hourCount >= 2 && hourAvg >= 11.0 && level <= 45) return Lang.pick("Expected peak drain hour & charge ≤ 45%","ساعة ذروة استهلاك متوقعة وشحن ≤ 45%");
  if (prior == 2 && (level <= 23 || recent >= 8 || forecast >= 8
      || (Double.isFinite(tempC) && tempC >= 36.5) || thermalStatus >= 1)) {
   return Lang.pick("Holding strong saving to prevent flapping","تثبيت التوفير القوي لمنع التذبذب");
  }
  if (predictivePeak && hourCount >= 2 && hourAvg >= 8.0) return Lang.pick("Measured peak hour — enabling balanced saving","ساعة ذروة مقاسة — تفعيل التوفير المتوازن");
  return Lang.pick("Balanced saving based on current drain","توفير متوازن حسب استهلاكك الحالي");
 }

 static int target(int original, boolean light, int tier) {
  if (tier == 0) return original;
  if (!light) return Math.min(original, tier == 2 ? 15000 : 30000);
  return Math.min(original, Math.max(45, Math.round(original * (tier == 2 ? .70f : .85f))));
 }
}
