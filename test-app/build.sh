#!/bin/bash
# Builds the qapilot test app (io.qapilot.testapp) with the Android SDK alone — aapt2, javac, d8, apksigner, no Gradle:
#   test-app/build.sh [out.apk]        default: $QAPILOT_HOME/test-app.apk (~/.qapilot)
# Then: adb install -r <apk>, and drive it with qapilot (launch io.qapilot.testapp). Log in with any name and 1234.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DATA="${QAPILOT_HOME:-$HOME/.qapilot}"
OUT="${1:-$DATA/test-app.apk}"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
newest() { ls -d "$1"/* 2>/dev/null | sort -V | tail -1; }
PLATFORM="$(newest "$SDK/platforms")/android.jar"
BT="$(newest "$SDK/build-tools")"
[ -f "$PLATFORM" ] && [ -x "$BT/aapt2" ] || { echo "needs an Android platform and build-tools (Android Studio → SDK Manager)" >&2; exit 1; }
JDK="$(/usr/libexec/java_home 2>/dev/null || echo "/Applications/Android Studio.app/Contents/jbr/Contents/Home")"
export JAVA_HOME="${JAVA_HOME:-$JDK}"
W="$(mktemp -d)"
trap 'rm -rf "$W"' EXIT
"$BT/aapt2" compile --dir "$HERE/res" -o "$W/res.zip"
"$BT/aapt2" link -o "$W/base.apk" -I "$PLATFORM" --manifest "$HERE/AndroidManifest.xml" --java "$W/gen" \
  --min-sdk-version 26 --target-sdk-version 34 --version-code 1 --version-name 1.0 "$W/res.zip"
"$JAVA_HOME/bin/javac" -source 11 -target 11 -nowarn -Xlint:-options -cp "$PLATFORM" -d "$W/classes" \
  $(find "$W/gen" "$HERE/src" -name '*.java')
"$BT/d8" --release --min-api 26 --lib "$PLATFORM" --output "$W" $(find "$W/classes" -name '*.class')
(cd "$W" && cp base.apk unsigned.apk && zip -q unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 "$W/unsigned.apk" "$W/aligned.apk"
KS="$DATA/test-app.keystore"
mkdir -p "$DATA" "$(dirname "$OUT")"
[ -f "$KS" ] || "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KS" -storepass qapilot -keypass qapilot -alias testapp \
  -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=qapilot test app" >/dev/null 2>&1
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:qapilot --key-pass pass:qapilot --out "$OUT" "$W/aligned.apk"
echo "$OUT"
