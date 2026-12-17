#!/bin/bash
# Builds qapilot's Android agent (Agent.java) into a dex jar that app_process runs on the device — no APK, no Gradle:
#   android-agent/build.sh <out.jar>
# Needs a JDK (javac) and the Android SDK: a platform (android.jar) and build-tools (d8).
set -euo pipefail
OUT="${1:?usage: build.sh <out.jar>}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
newest() { ls -d "$1"/* 2>/dev/null | sort -V | tail -1; }
PLATFORM="$(newest "$SDK/platforms")"
BUILD_TOOLS="$(newest "$SDK/build-tools")"
[ -f "$PLATFORM/android.jar" ] || { echo "no Android platform in $SDK/platforms (Android Studio → SDK Manager)" >&2; exit 1; }
[ -x "$BUILD_TOOLS/d8" ] || { echo "no build-tools with d8 in $SDK/build-tools (Android Studio → SDK Manager)" >&2; exit 1; }
JAVAC="$(command -v javac || true)"
if [ -z "$JAVAC" ]; then
  for home in "$(/usr/libexec/java_home 2>/dev/null || true)" "/Applications/Android Studio.app/Contents/jbr/Contents/Home"; do
    [ -x "$home/bin/javac" ] && JAVAC="$home/bin/javac" && break
  done
fi
[ -n "$JAVAC" ] || { echo "no JDK (javac) found — install one, or Android Studio" >&2; exit 1; }
export JAVA_HOME="${JAVA_HOME:-$(dirname "$(dirname "$JAVAC")")}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
"$JAVAC" -source 11 -target 11 -nowarn -Xlint:-options -cp "$PLATFORM/android.jar" -d "$WORK/classes" "$HERE/Agent.java"
"$BUILD_TOOLS/d8" --release --min-api 26 --lib "$PLATFORM/android.jar" --output "$WORK" $(find "$WORK/classes" -name '*.class')
mkdir -p "$(dirname "$OUT")"
(cd "$WORK" && zip -q -X "agent.jar" classes.dex)
mv "$WORK/agent.jar" "$OUT"
echo "$OUT"
