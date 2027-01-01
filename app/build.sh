#!/bin/bash
# Build manual sem Gradle: javac -> d8 -> aapt2 -> zipalign -> apksigner
set -e
cd "$(dirname "$0")"
# Local defaults; CI overrides JAVA_HOME / ANDROID_HOME.
if [ -z "$JAVA_HOME" ] && [ -d "$HOME/workspace/tools/android/jdk" ]; then
  JAVA_HOME="$HOME/workspace/tools/android/jdk"
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/workspace/tools/android/sdk}}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
OUT=build
rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex"

"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 17 -target 17 -cp "$ANDROID_JAR" \
  -d "$OUT/classes" $(find src -name '*.java')

"$BT/d8" --lib "$ANDROID_JAR" --min-api 30 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml --min-sdk-version 30 --target-sdk-version 34 \
  --version-code 33 --version-name 1.23 \
  "$OUT/res.zip"

cd "$OUT/dex" && zip -q ../unsigned.apk classes.dex && cd ../..
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

if [ ! -f debug.keystore ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore debug.keystore \
    -storepass android -keypass android -alias debug \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=TV Bridge Teste" >/dev/null 2>&1
fi

"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android \
  --key-pass pass:android --out tv-bridge.apk "$OUT/aligned.apk"
"$BT/apksigner" verify tv-bridge.apk
"$BT/aapt2" dump badging tv-bridge.apk | head -5
ls -la tv-bridge.apk
