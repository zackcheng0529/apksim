#!/bin/bash
# Rebuilds kotlin-reflect-fixture.apk from src/ and AndroidManifest.xml with kotlinc (its own kotlin-stdlib and
# kotlin-reflect), R8 as a release build runs it, and aapt2; unsigned: apksim does not check. The APK is committed so
# scripts/kotlin-reflect-check.sh needs no Android SDK or Kotlin compiler.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
# The compiler's own libraries are beside its bin/ (KOTLIN_HOME), or in libexec/ where Homebrew's kotlinc points.
KOTLIN_HOME="${KOTLIN_HOME:-$(cd "$(dirname "$(readlink -f "$(command -v kotlinc)")")/.." && pwd)}"
[[ ! -d "$KOTLIN_HOME/libexec/lib" ]] || KOTLIN_HOME="$KOTLIN_HOME/libexec"
KOTLIN_LIB="$KOTLIN_HOME/lib"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
kotlinc -no-stdlib -no-reflect -cp "$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$KOTLIN_LIB/kotlin-reflect.jar" -jvm-target 11 \
  -d "$OUT/in.jar" "$HERE"/src/*.kt
unzip -p "$KOTLIN_LIB/kotlin-reflect.jar" META-INF/com.android.tools/r8-from-1.6.0/kotlin-reflect.pro > "$OUT/reflect.pro"
mkdir -p "$OUT/r8"
java -cp "$BT/lib/d8.jar" com.android.tools.r8.R8 --release --min-api 26 --lib "$ANDROID_JAR" --pg-conf "$HERE/rules.pro" \
  --pg-conf "$OUT/reflect.pro" --output "$OUT/r8" "$OUT/in.jar" "$KOTLIN_LIB/kotlin-stdlib.jar" "$KOTLIN_LIB/kotlin-reflect.jar"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$ANDROID_JAR" --manifest "$HERE/AndroidManifest.xml"
# kotlin/ has the built-in classes' declarations (*.kotlin_builtins), which kotlin-reflect reads as resources.
(cd "$OUT/r8" && zip -q -X -r "$OUT/base.apk" classes.dex kotlin)
cp "$OUT/base.apk" "$HERE/kotlin-reflect-fixture.apk"
echo "wrote kotlin-reflect-fixture.apk, build-tools $(basename "$BT"), $(kotlinc -version 2>&1)"
