package eg.kareem.pulse;

import java.util.*;

class V6Test {
 public static void main(String[] args) {
  // 1) ChargeTracker capacity estimation & summary
  double cap = ChargeTracker.estimateCapacityMah(20, 80, 1000000L, 3880000L);
  if (Math.abs(cap - 4800.0) > 1.0) throw new AssertionError("Expected ~4800 mAh, got " + cap);
  if (ChargeTracker.estimateCapacityMah(50, 65, 2000000L, 2600000L) != -1) {
   throw new AssertionError("Sessions < 20% delta must return -1");
  }
  List<ChargeTracker.Session> sessions = Arrays.asList(
   new ChargeTracker.Session(0, 3600000L, 20, 80, 1000000L, 3880000L, 39.5, 2600, 3200, 1, 4800.0),
   new ChargeTracker.Session(0, 3600000L, 30, 80, 1500000L, 3950000L, 34.0, 1800, 2100, 1, 4900.0)
  );
  ChargeTracker.HealthSummary hs = ChargeTracker.summarize(sessions);
  if (Math.abs(hs.medianCapacityMah - 4850.0) > 0.1 || hs.hotSessions != 1 || hs.fastSessions != 1) {
   throw new AssertionError("HealthSummary mismatch");
  }

  // 2) A/B before-vs-after proof
  long split = 10000000L;
  List<Model.Point> abRows = new ArrayList<>();
  for (int i = 0; i < 4; i++) {
   abRows.add(new Model.Point(split - (i + 1) * 1800000L, 12, 0, 0, 1, 32.0, -1, 8.0, 30, 80, 76, -1));
   abRows.add(new Model.Point(split + (i + 1) * 1800000L, 12, 0, 1, 1, 32.0, -1, 6.0, 30, 76, 73, -1));
  }
  StudyEngine.AbResult ab = StudyEngine.analyzeAb(abRows, split);
  if (!ab.ready || Math.abs(ab.pctChange - (-25.0)) > 0.1) {
   throw new AssertionError("Expected -25% A/B improvement, got " + ab.pctChange);
  }
  StudyEngine.AbResult notReady = StudyEngine.analyzeAb(abRows.subList(0, 2), split);
  if (notReady.ready) throw new AssertionError("Expected notReady with <3 samples");

  // 3) Overnight drain report
  List<Model.Point> nightHigh = Arrays.asList(
   new Model.Point(1000L, 2, 0, 0, 0, 28.0, -1, 2.5, 60, 80, 77, -1),
   new Model.Point(2000L, 3, 0, 0, 0, 28.0, -1, 3.1, 60, 77, 74, -1)
  );
  StudyEngine.OvernightReport onHigh = StudyEngine.analyzeOvernight(nightHigh);
  if (!"high".equals(onHigh.status) || Math.abs(onHigh.worstRate - 3.1) > 0.01) {
   throw new AssertionError("Expected high overnight drain status");
  }
  List<Model.Point> nightGood = Arrays.asList(
   new Model.Point(1000L, 2, 0, 0, 0, 27.0, -1, 0.7, 60, 80, 79, -1),
   new Model.Point(2000L, 4, 0, 0, 0, 27.0, -1, 0.9, 60, 79, 78, -1)
  );
  StudyEngine.OvernightReport onGood = StudyEngine.analyzeOvernight(nightGood);
  if (!"excellent".equals(onGood.status)) throw new AssertionError("Expected excellent overnight status");

  System.out.println("V6Test OK");
 }
}
