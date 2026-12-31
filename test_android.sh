#!/usr/bin/env bash
set -euo pipefail

SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
ANDROID_JAR_PATH="${ANDROID_JAR:-$SDK_ROOT/platforms/android-35/android.jar}"

if [[ ! -f "$ANDROID_JAR_PATH" ]]; then
  echo "Error: android.jar not found at $ANDROID_JAR_PATH" >&2
  exit 1
fi

if [[ ! -d out/classes ]]; then
  echo "out/classes not found — running build.sh first"
  bash build.sh
fi

rm -rf out/test_android
mkdir -p out/test_android

javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 \
  -cp "out/classes:$ANDROID_JAR_PATH" \
  -d out/test_android \
  test_android/*.java

java -cp "out/test_android:out/classes:$ANDROID_JAR_PATH" eg.kareem.pulse.Phase1AndroidTest
java -cp "out/test_android:out/classes:$ANDROID_JAR_PATH" eg.kareem.pulse.Phase2AndroidTest
java -cp "out/test_android:out/classes:$ANDROID_JAR_PATH" eg.kareem.pulse.Phase3DAndroidTest
java -cp "out/test_android:out/classes:$ANDROID_JAR_PATH" eg.kareem.pulse.Phase3EAndroidTest
java -cp "out/test_android:out/classes:$ANDROID_JAR_PATH" eg.kareem.pulse.Phase34AAndroidTest
java -cp "out/test_android:out/classes:$ANDROID_JAR_PATH" eg.kareem.pulse.Phase35AndroidTest
