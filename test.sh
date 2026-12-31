#!/bin/bash
set -eu
mkdir -p tests
TEST_SOURCES=(SuiteRunner.java Lang.java *Test.java Check.java ExtraCheck.java PerfMonitor.java AdaptiveScheduler.java CommandCache.java EvidenceValidator.java VersionHistory.java ForecastEngine.java DrainAnomalyEngine.java AppControlEngine.java FeedbackEngine.java AppPolicy.java ChatGptBridge.java SettingsOwnership.java IntervalEngine.java SavingsCalculator.java Schema.java UidResolver.java WakelockEngine.java AppScorer.java AutopilotEngine.java BatteryBudget.java ConfidenceEngine.java ContextEngine.java IdleAnalyzer.java ScreenOffOptimizer.java Model.java DataCodec.java Tracker.java History.java Review.java PowerRule.java StudyEngine.java Insight.java PowerMode.java SmartWhitelist.java AdaptiveAi.java BatteryStatsParser.java ChargeTracker.java AutoModeRule.java LocalMl.java ExperimentEngine.java BackupCodec.java)
if [ -n "${ECJ:-}" ] && [ -f "${ECJ:-}" ]; then
 java -jar "$ECJ" -8 -nowarn -encoding UTF-8 -d tests "${TEST_SOURCES[@]}"
else
 javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -d tests "${TEST_SOURCES[@]}"
fi
for lang in en ar; do
 echo "$lang"
 for f in Check ExtraCheck *Test.java; do
  java -cp tests eg.kareem.pulse.SuiteRunner "$lang" "${f%.java}"
 done
done
