#!/usr/bin/env bash
# Standalone debug test APK, no Gradle, no installation or device changes.
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
JDK="${JAVA_HOME:-$HOME/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home}"
TOOLS="${ANDROID_BUILD_TOOLS:-$SDK/build-tools/37.0.0}"
JAR="${ANDROID_JAR:-$SDK/platforms/android-37.1/android.jar}"
out=$(mktemp -d "${TMPDIR:-/tmp}/direct-lan-probe.XXXXXX")
mkdir "$out/classes" "$out/dex"
"$JDK/bin/javac" --release 8 -classpath "$JAR" -d "$out/classes" ProbeActivity.java
"$TOOLS/d8" --min-api 24 --lib "$JAR" --output "$out/dex" "$out/classes/com/v2ray/ang/directprobe/ProbeActivity.class"
"$TOOLS/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -o "$out/unsigned.apk"
(cd "$out/dex" && zip -q "$out/unsigned.apk" classes.dex)
"$TOOLS/zipalign" -f 4 "$out/unsigned.apk" "$out/aligned.apk"
"$JDK/bin/keytool" -genkeypair -alias test -keyalg RSA -keysize 2048 -validity 30 -dname "CN=Local DirectCore test fixture" -keystore "$out/test.jks" -storepass android -keypass android >/dev/null 2>&1
"$TOOLS/apksigner" sign --ks "$out/test.jks" --ks-pass pass:android --out "$out/directprobe.apk" "$out/aligned.apk"
"$TOOLS/apksigner" verify "$out/directprobe.apk"
echo "$out/directprobe.apk"
