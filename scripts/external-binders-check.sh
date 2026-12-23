#!/bin/bash
# End-to-end verification of ExternalBinders (works both in a source checkout and inside the
# apksim Linux Docker image):
#   - idle fast-path and deferred collection allocation on ordinary launch
#   - multi-caller synthetic PackageInfo merging (signatures + signingInfo + higher versionCode)
#   - PackageManager.resolveService / queryIntentServices discovery without eager factory call
#   - Context.bindService / unbindService delivery, multi-service bind without unbind,
#     rebind token isolation, and null-binder failure handling
#   - two-test single-JVM instrumentation teardown isolation under SimRunner
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APK="${1:-$ROOT/testapks/library-fixture/library-fixture.apk}"
APKSIM_ROOT="${2:-$ROOT}"

if [[ -n "${APKSIM_JDK:-}" && -x "$APKSIM_JDK/bin/java" ]]; then
  JAVA="$APKSIM_JDK/bin/java"
  export JAVA_HOME="$APKSIM_JDK"
elif [[ -f "$APKSIM_ROOT/scripts/jdk.sh" ]] && (source "$APKSIM_ROOT/scripts/jdk.sh") >/dev/null 2>&1; then
  source "$APKSIM_ROOT/scripts/jdk.sh"
  JAVA="$JDK/bin/java"
  export JAVA_HOME="$JDK"
else
  JAVA="$(command -v java)"
fi

DRIVE="$APKSIM_ROOT/scripts/drive.py"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/apksim-extbind-check.XXXXXX")"
PORT=17660
"$APKSIM_ROOT/apksim" --headless --control "$PORT" "$APK" >"$TMP/run.log" 2>&1 &
PID=$!
trap 'python3 "$DRIVE" "$PORT" quit >/dev/null 2>&1 || true; wait "$PID" 2>/dev/null || true; rm -rf "$TMP"' EXIT

for _ in $(seq 1 60); do
  if python3 "$DRIVE" "$PORT" ping >/dev/null 2>&1; then break; fi
  sleep 0.5
done

OUT="$(python3 "$DRIVE" "$PORT" 'selftest external-binders')"
echo "$OUT"
grep -q "ok external-binders merged=200 lazy=1 bind=ok nullFail=ok multi=ok rebind=ok" <<<"$OUT"

echo "=== Two-test instrumentation isolation in one JVM ==="
CP="$APKSIM_ROOT/work/apksim.jar:$APKSIM_ROOT/work/runtime/android-all-flat.jar:$(ls "$APKSIM_ROOT"/work/runtime/lib/*.jar | grep -v nativeruntime-dist | grep -v android-all-instrumented- | tr '\n' ':')"
ISO_OUT="$("$JAVA" --enable-native-access=ALL-UNNAMED \
  --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.reflect=ALL-UNNAMED \
  --add-opens=java.base/java.io=ALL-UNNAMED --add-opens=java.base/java.net=ALL-UNNAMED \
  --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED \
  --add-opens=java.base/java.util.concurrent=ALL-UNNAMED \
  --add-exports=java.base/jdk.internal.access=ALL-UNNAMED --add-opens=java.base/jdk.internal.access=ALL-UNNAMED \
  --add-exports=java.base/sun.net.www.protocol.jar=ALL-UNNAMED --add-opens=java.base/sun.net.www.protocol.jar=ALL-UNNAMED \
  --add-opens=java.base/jdk.internal.loader=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
  -Dapksim.root="$APKSIM_ROOT" -Dapksim.runtime="$APKSIM_ROOT/work/runtime" \
  -Dapksim.qualifiers="w411dp-h891dp-xhdpi" \
  -Dapksim.cacheRoot="$TMP/cache" -Dapksim.dataRoot="$TMP/data" \
  -Drobolectric.offline=true -Drobolectric.dependency.dir="$APKSIM_ROOT/work/runtime/lib" -Drobolectric.enabledSdks=37 \
  -Djava.awt.headless=true \
  -cp "$CP" dev.apksim.ExternalBindersIsolationTest "$APK")"
echo "$ISO_OUT"
grep -q "ok external-binders-isolation tests=2" <<<"$ISO_OUT"
echo "external-binders-check: ALL PASSED"
