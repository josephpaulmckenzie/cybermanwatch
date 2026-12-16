#!/usr/bin/env bash
# Manual build (Gradle daemon socket is broken in the build VM; the Gradle
# project files are kept for Android Studio / normal environments).
# Requires: JAVA_HOME (JDK17), ANDROID_HOME with platforms/android-34 and
# build-tools/34.0.0, KOTLINC_HOME pointing at a Kotlin compiler install.
set -euo pipefail
cd "$(dirname "$0")"
: "${JAVA_HOME:?set JAVA_HOME}"
: "${ANDROID_HOME:?set ANDROID_HOME}"
: "${KOTLINC_HOME:?set KOTLINC_HOME}"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
OUT=build/manual
rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex"

# 1. Link resources/manifest -> unsigned APK skeleton
# (aapt2 needs a package attribute; Gradle/AGP supplies it from namespace,
#  so inject it into a temp copy here.)
sed 's|<manifest |<manifest package="com.joseph.cybermanwatch" |' \
  app/src/main/AndroidManifest.xml > "$OUT/AndroidManifest.xml"
"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  -R "$OUT/res.zip" --auto-add-overlay \
  --manifest "$OUT/AndroidManifest.xml" \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code 21 --version-name 2.0.3

# 2. Compile Kotlin sources
find app/src/main/java -name '*.kt' > "$OUT/sources.txt"
"$KOTLINC_HOME/bin/kotlinc" -J-Xmx3g @"$OUT/sources.txt" \
  -classpath "$ANDROID_JAR" \
  -jvm-target 17 \
  -d "$OUT/classes.jar"

# 3. Dex (app classes + Kotlin stdlib)
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  "$OUT/classes.jar" "$KOTLINC_HOME/lib/kotlin-stdlib.jar"

# 4. Add dex to APK, align, sign with a debug key
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q ../unsigned.apk classes.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
# Signing key lives OUTSIDE $OUT (which is wiped each build) so every
# build upgrades in place. NOTE: the 1.0 keystore was lost (it was inside
# build/manual), so 1.1+ uses this new key and needs one uninstall/
# reinstall over 1.0. Do not delete build/debug.keystore.
KEYSTORE="build/debug.keystore"
mkdir -p build
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -storepass android \
    -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android \
  --key-pass pass:android --out "$OUT/cybermanwatch.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "$OUT/cybermanwatch.apk"
echo "Built: $OUT/cybermanwatch.apk"
