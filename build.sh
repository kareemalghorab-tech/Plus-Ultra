#!/usr/bin/env bash
set -euo pipefail

# Auto-detect Android SDK paths (override with BUILD_TOOLS / ANDROID_JAR)
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
B="${BUILD_TOOLS:-$SDK_ROOT/build-tools/35.0.0}"
A="${ANDROID_JAR:-$SDK_ROOT/platforms/android-35/android.jar}"

if [[ ! -d "$B" || ! -f "$A" ]]; then
  echo "Error: Android SDK not found at BUILD_TOOLS=$B, ANDROID_JAR=$A" >&2
  exit 1
fi

rm -rf out
mkdir -p out/classes

"$B/aapt2" compile --dir res -o out/res.zip
"$B/aapt2" link -I "$A" --java out/gen --manifest AndroidManifest.xml -o out/base.apk out/res.zip
SOURCES=(UltraApp.java Lang.java BoltView.java DiagnosticZipExporter.java PerfMonitor.java AdaptiveScheduler.java CommandCache.java EvidenceValidator.java VersionHistory.java ForecastEngine.java DrainAnomalyEngine.java AppControlEngine.java FeedbackEngine.java Schema.java UidResolver.java WakelockEngine.java AppScorer.java AutopilotEngine.java BatteryBudget.java ConfidenceEngine.java ContextEngine.java IdleAnalyzer.java ScreenOffOptimizer.java Managed.java AppVersion.java AppPolicy.java ChatGptBridge.java SettingsOwnership.java IntervalEngine.java SavingsCalculator.java  out/gen/eg/kareem/pulse/save/R.java PulseWidget.java ExperimentEngine.java ExperimentStore.java BackupCodec.java LocalMl.java DiagLog.java AutoModeRule.java SleepSnapshot.java PowerRule.java PowerMode.java SmartWhitelist.java Insight.java Extras.java ShizukuBridge.java BatteryStatsParser.java AdaptiveAi.java AppController.java StudyEngine.java ChargeTracker.java ChargeRecorder.java PulseTile.java TipsEngine.java Notifier.java BootReceiver.java Saver.java Model.java DataCodec.java Store.java BatteryInfo.java Charts.java Main.java Chart.java Tracker.java History.java LinkPause.java Review.java)

# Compile with ECJ if explicitly provided, otherwise standard javac
if [[ -n "${ECJ:-}" && -f "${ECJ:-}" ]]; then
  echo "Compiling with ECJ: $ECJ"
  java -jar "$ECJ" -8 -nowarn -encoding UTF-8 -classpath "libs/api.jar:libs/aidl.jar:libs/shared.jar:libs/provider.jar" -bootclasspath "$A:$B/core-lambda-stubs.jar" -d out/classes "${SOURCES[@]}"
else
  echo "Compiling with javac"
  javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -classpath "libs/api.jar:libs/aidl.jar:libs/shared.jar:libs/provider.jar" -bootclasspath "$A:$B/core-lambda-stubs.jar" -d out/classes "${SOURCES[@]}"
fi

"$B/d8" --min-api 31 --lib "$A" --output out libs/*.jar $(find out/classes -name '*.class' | sort)
zip -qj out/base.apk out/classes.dex libs/LICENSE
"$B/zipalign" -f 4 out/base.apk out/aligned.apk

KS="${KEYSTORE:-}"
if [[ -n "$KS" ]]; then
  PASS_ARG=(--ks-pass env:KS_PASS)
  "$B/apksigner" sign --ks "$KS" "${PASS_ARG[@]}" --out PulseK.apk out/aligned.apk
else
  # Generate a local debug keystore in out/ if none was provided
  KS="out/debug.keystore"
  keytool -genkeypair -v -keystore "$KS" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=PulseK Debug,O=Local,C=EG" >/dev/null 2>&1
  "$B/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --out PulseK.apk out/aligned.apk
fi

"$B/apksigner" verify --verbose PulseK.apk
ls -lh PulseK.apk
