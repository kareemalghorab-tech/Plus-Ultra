# Building Plus Ultra

## Requirements

Use Bash on Linux or a compatible environment, JDK 17, zip, Android SDK platform 35 and build-tools 35.0.0. The app targets SDK 35 with a minimum of 31. The test script uses the Eclipse Java compiler (ECJ). Use a trusted ECJ distribution supporting Java 8 source. The Android build can also use javac when ECJ is unset. The bundled libraries are in libs/.

After cloning the project, adjust both paths to match your environment.

```bash
git clone https://github.com/kareemalghorab-tech/Plus-Ultra.git
cd Plus-Ultra
export ANDROID_HOME="$HOME/Android/Sdk"
export ECJ="/absolute/path/to/ecj.jar"
bash test.sh
bash build.sh
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --verbose --print-certs PulseK.apk
```

The legacy output filename is **PulseK.apk**. Android displays **Plus Ultra**. BUILD_TOOLS and ANDROID_JAR override individual SDK paths. The build compiles resources via AAPT2, generates R.java, compiles Java, converts classes to DEX with D8, aligns and signs the APK, then verifies it.

## Signing and updates

The default build regenerates a temporary debug key inside out/ each time. The build clears out/ on startup. Keep a persistent keystore **outside** the repository and out/. To sign your own builds consistently, set KEYSTORE to its path and KS_PASS through your local secret manager. Never commit either credential.

A source build using your own key cannot update a previously distributed APK signed by another key. Do not uninstall to fix a signature mismatch without first restoring managed settings and securing a verified backup. A package name alone does not establish publisher identity.

For a test device with an authorized ADB connection, inspect the target first.

```bash
adb devices
adb install -r PulseK.apk
```

Use a single test device. Do not grant extra permissions as part of installation. For a failed build check SDK paths, ECJ availability and executable permissions on the SDK tools. The explicit source list in build.sh must include any new production classes. Keep JVM-only test dependencies listed in test.sh.
