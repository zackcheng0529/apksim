#!/bin/bash
# UI smoke test against the Linux image, for CI: the first frame, then a scripted session over the control
# channel (switch to Trips, rename a trip in SQLite, check the list changed), and `--activity`. With UISERVER_APK (the test app
# project's uiserver module) and adb on the PATH, also the adb device as a tool's on-device server uses it
# (scripts/adb-check.py). Then the network check (scripts/network-check.sh), what a data slot keeps across launches
# (scripts/slot-check.sh), an APK pair's caches filled ahead (scripts/class-cache-fill-check.sh), the per-APK cache folder staying bounded (scripts/apk-cache-check.sh), screenshot tests on a small matrix
# (scripts/snapshot.py): goldens recorded, matched on a rerun, and a changed screen caught, and `apksim serve` in the
# image, driven as a browser tab would (scripts/serve-check.py). The crawler (scripts/crawl-check.py) explores the test app's screens. Screens, logs and snapshot reports go to OUT.
#   scripts/ci-smoke.sh IMAGE APK OUT [UISERVER_APK]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
# The image may hold the test app's classes translated ahead (scripts/ci-load-image.sh), so that a check's instance does not
# spend its start on them; SHIPPED_IMAGE is then the image as released, for the checks of a first launch.
IMAGE="$1" APK="$2" OUT="$(mkdir -p "$3" && cd "$3" && pwd)" UISERVER="${4:-}"
SHIPPED_IMAGE="${SHIPPED_IMAGE:-$IMAGE}"
PORT=7400 ADB_PORT=7401 NAME=apksim-smoke-$$
# The image's own platform (linux/amd64 or linux/arm64), so Docker never pulls or emulates another.
PLATFORM="linux/$(docker image inspect -f '{{.Architecture}}' "$IMAGE")"
cp "$APK" "$OUT/app.apk"
drive() { python3 "$ROOT/scripts/drive.py" "$PORT" "$@"; }
# SMOKE_PARTS (space-separated; default all) runs only some parts, as CI's parallel legs do: app (one instance driven
# over the control channel, the adb device, --activity, the camera, crashes and exits), timing (what compares times or counts
# pictures: gestures, still frames, a decoder; run it with nothing beside it), minified (the test app's R8 build, where
# :app:assembleMinified built it), wear (the Wear Compose app on a watch, where it was built), device (network, data slot, APK
# cache, standby pool and spawn race, memory pressure), replay (replay, journeys, scenes, coverage, Baseline Profiles,
# a skin drawn around the screen), bisect (a recording's first bad build, and screenshot tests), crawl (the walk of the test app and what is compared with it), sweep
# (the crawler's other checks), evidence (a bug's recording to pull request evidence), serve (with its standby at --max
# and a read-only cache folder) and share (a session's viewers, which counts pictures: with nothing beside it).
part() { [[ " ${SMOKE_PARTS:-all} " == *" all "* || " ${SMOKE_PARTS:-all} " == *" $1 "* ]]; }

# limit SECONDS CMD...: CMD, stopped after SECONDS where coreutils' timeout exists (not on a Mac).
limit() { if command -v timeout >/dev/null; then timeout "$@"; else shift; "$@"; fi; }

. "$ROOT/scripts/ci-lanes.sh"  # run_lanes

wait_ping() {  # wait_ping PORT [MAX_TRIES=480]
  local p="$1" max="${2:-480}"
  for _ in $(seq 1 "$max"); do
    APKSIM_DRIVE_TRIES=1 python3 "$ROOT/scripts/drive.py" "$p" ping 2>/dev/null | grep -q pong && return 0
    sleep 0.25
  done
  return 1
}

new_token() { head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n' > "$OUT/serve.token"; }  # for apksim serve
# Collect a serve container's stdout/stderr, session logs and any hs_err* reports (plus standby logs when requested)
# before removal. Checks container existence first so an EXIT trap never clobbers logs already dumped before rm.
dump_serve_container() {
  local cname="$1" prefix="$2" with_standby="${3:-0}"
  docker container inspect "$cname" >/dev/null 2>&1 || return 0
  docker logs "$cname" > "$OUT/$prefix.log" 2>&1 || true
  rm -rf "$OUT/$prefix-sessions" "$OUT/$prefix-hs_err"
  docker cp "$cname:/opt/apksim/work/serve/logs" "$OUT/$prefix-sessions" >/dev/null 2>&1 || true
  local tmp_tar="$OUT/$prefix-hs_err.tar"
  if docker exec "$cname" bash -c '
    files=()
    while IFS= read -r -d "" f; do files+=("${f#/}"); done < <(
      find /opt/apksim /tmp /work -maxdepth 5 -type f -name "hs_err*" -print0 2>/dev/null
    )
    if [ "${1:-0}" = 1 ]; then
      while IFS= read -r -d "" f; do files+=("${f#/}"); done < <(
        find /tmp -maxdepth 2 -type f -name "apksim-standby-*.log" -print0 2>/dev/null
      )
    fi
    [ "${#files[@]}" -gt 0 ] || exit 1
    tar -cf - -C / -- "${files[@]}" 2>/dev/null
  ' _ "$with_standby" > "$tmp_tar" 2>/dev/null && [ -s "$tmp_tar" ]; then
    mkdir -p "$OUT/$prefix-hs_err"
    tar -xf "$tmp_tar" -C "$OUT/$prefix-hs_err" 2>/dev/null || true
  fi
  rm -f "$tmp_tar"
}

wait_health() {  # wait_health PORT TOKEN_FILE [MAX_TRIES=240]
  local p="$1" tf="$2" max="${3:-240}"
  for _ in $(seq 1 "$max"); do
    curl -sf -H "Authorization: Bearer $(cat "$tf")" "http://127.0.0.1:$p/api/health" >/dev/null && return 0
    sleep 0.25
  done
  return 1
}

start_session() {  # start_session LABEL PORT: this lane's instance (NAME, PORT, ADB_PORT for the checks below)
  NAME="$NAME-$1" PORT="$2" ADB_PORT="$(($2 + 1))"
  SESSION_LOG="$OUT/run-$1.log"
  docker run -d --name "$NAME" --platform "$PLATFORM" -p "127.0.0.1:$PORT:$PORT" -p "127.0.0.1:$ADB_PORT:$ADB_PORT" \
    -v "$OUT:/work" "$IMAGE" --control "$PORT" --adb "$ADB_PORT" --control-bind 0.0.0.0 \
    --timezone America/New_York --sensor light=75 --jvm -Dapksim.caretBlink=true app.apk >/dev/null
  trap 'docker logs "$NAME" > "$SESSION_LOG" 2>&1 || true; docker rm -f "$NAME" >/dev/null 2>&1 || true' EXIT
  # Docker's port proxy accepts before the app listens, so wait for an answer rather than a connection.
  wait_ping "$PORT" || { echo "the app never answered on the control channel" >&2; exit 1; }
  drive 'wait 3000' >/dev/null
}
# The gap tripwire (dev.apksim.Gaps): a session so far must have called no framework native that has no shadow and is
# neither in runtime/src/main/resources/dev/apksim/gaps-baseline.txt (harmless as defaults) nor one of the open gaps
# below. A new one is looked at when it appears: shadow it, add it to the baseline when its default is harmless for any
# app, or list it here with what is wrong. GAPS_CHECK=strict (ci.yml's smoke legs) fails for it; else a warning.
session_gaps() {
gaps_out="$(drive gaps)"
echo "$gaps_out"
new_gaps="$(python3 - "$gaps_out" <<'EOF'
import sys
out = sys.argv[1].split("gaps -> ", 1)[-1].split("; known gap: ")[0]
known = (  # open gaps: a default an app could notice (no apostrophes here: macOS bash 3.2 misreads them)
    "CameraMetadataNative.nativeGetBufferSize(",  # 0: used for native-allocation accounting only
    "AssetManager.nativeAttributeResolutionStack(",  # none: View.getAttributeResolutionStack is empty (inspection only)
    "AssetManager.nativeGetParentThemeIdentifier(",  # 0: Theme.toString leaves the parents out
    "MediaCodec.native_stop(",  # a codec stopped and configured again keeps what was queued
    # EGL_NO_DISPLAY and the like stay null outside test runs, where EGL14 is a stand-in: ExoPlayer makes a placeholder
    # surface when its own goes before the player is released, so whether these are called is a matter of timing.
    "EGL14._nativeClassInit(",
    "GLES20._nativeClassInit(",
    "MediaCodec.setVideoScalingMode(",  # VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING does not crop
    "libcore.io.AsynchronousCloseMonitor.signalBlockedThreads(",  # a thread blocked on a descriptor another closes stays so; here a file (the diff command)
)
if out.startswith("no unshadowed") or out.startswith("not counted"):
    sys.exit(0)
for e in out.rsplit(" (", 1)[0].split("; "):
    if not any(k in e for k in known):
        print(e)
EOF
)"
if [[ -n "$new_gaps" ]]; then
  echo "unshadowed framework natives called, not in the baseline:" >&2; echo "$new_gaps" >&2
  [[ "${GAPS_CHECK:-warn}" == strict ]] && exit 1
fi
# What the test app's manifest declares and apksim ignores is in the same answer (OtherProcessProvider).
[[ "$gaps_out" == *"; known gap: manifest: "*"1 content provider with android:process (:other) is not created"* ]] \
  || { echo "gaps does not name the provider declared in another process" >&2; exit 1; }
}

if part app; then
# scripts/conformance.py reads `am instrument` output and tables two runs (docs/conformance.md); no device needed.
python3 "$ROOT/scripts/conformance-check.py"
python3 "$ROOT/scripts/visual-conformance-check.py"
app_first_checks() {
  docker run --rm --platform "$PLATFORM" -v "$OUT:/work" "$IMAGE" compat --json app.apk > "$OUT/compat.json"
  python3 "$ROOT/scripts/compat-check.py" "$APK" "$OUT/compat.json"
  # maestro.py is in the image and lists what an image built on this one must add (docs/linux-docker.md); a Mac-only
  # command refuses with a line, not a shell error or a Java stack trace (issue 1130).
  said="$(docker run --rm --platform "$PLATFORM" "$IMAGE" maestro x y 2>&1 || true)"
  [[ "$said" == *"  - adb on PATH"*"  - maestro on PATH"* ]] || { echo "apksim maestro does not list what is missing: $said" >&2; exit 1; }
  for command in use "beam install"; do
    status=0; said="$(docker run --rm --platform "$PLATFORM" "$IMAGE" $command 2>&1)" || status=$?
    [[ $status == 2 && "$said" == "apksim $command: Mac only"* ]] || { echo "apksim $command in the image: exit $status: $said" >&2; exit 1; }
  done
  docker run --rm --platform "$PLATFORM" -v "$OUT:/work" "$SHIPPED_IMAGE" --exit-after-first-frame --shot first.png --jvm -Xlog:cds app.apk \
    > "$OUT/first.log" 2>&1 || { cat "$OUT/first.log"; exit 1; }
  grep first-frame "$OUT/first.log"
  # Where the startup cache was mapped (the launcher's ArchiveRelocationMode=0 asks for the address it was built for, so
  # its pages stay shared file pages). Reported, not required: a cache that cannot go there is moved, as before.
  if ! grep -q "Opened archive .*app\.aot" "$OUT/first.log"; then echo "startup cache: not used"
  elif grep -q "alternative address" "$OUT/first.log"; then echo "startup cache: moved to another address"
  elif grep -q "Mapped static  *region #0" "$OUT/first.log"; then echo "startup cache: mapped at its requested address"
  else echo "startup cache: not mapped"; fi
  test -s "$OUT/first.png" || { echo "no screenshot after the first frame" >&2; exit 1; }
  docker run --rm --platform "$PLATFORM" -v "$OUT:/work" "$IMAGE" --device watch --exit-after-first-frame --shot watch-first.png app.apk \
    > "$OUT/watch-first.log" 2>&1 || { cat "$OUT/watch-first.log"; exit 1; }
  python3 "$ROOT/scripts/watch-round-check.py" "$OUT/watch-first.png"
  # An app's own copy of a library the runtime uses (Guava) is the one its code gets, in the image's relocated class path
  # too (testapks/library-fixture; a hidden Joiner throws NoSuchMethodError before the first frame).
  cp "$ROOT/testapks/library-fixture/library-fixture.apk" "$OUT/"
  APKSIM="docker run --rm --platform $PLATFORM -v $OUT:/work $IMAGE" "$ROOT/scripts/library-fixture-check.sh" --launch-only
  # The JVM client (client/) starts the image's launcher and drives it, on the image's JRE.
  "$ROOT/scripts/client-check.sh" --image "$IMAGE"
  # Lazy external binder registration, PackageManager service discovery, multi-service & rebind tokens, and SimRunner teardown isolation (#1051).
  docker run --rm --platform "$PLATFORM" -v "$OUT:/work" -v "$ROOT/scripts:/checks:ro" \
    --entrypoint bash "$IMAGE" /checks/external-binders-check.sh /work/library-fixture.apk /opt/apksim
  # What apksim lacks is said when an app meets it: the manifest's declarations it ignores, the first WebView page, SMS or
  # recording, and a native crash's missing functions (testapks/gaps-fixture); an app that meets none hears nothing. --init:
  # abort() does not end a container's process 1 by its signal, and the status of a native crash is then 127, not 134.
  APKSIM="docker run --rm --init --platform $PLATFORM -v $OUT:/work $IMAGE" OUTDIR="$OUT" python3 "$ROOT/scripts/known-gaps-check.py"
}
app_split_and_overlay() {
  # An app delivered as splits (.apks, .xapk, .apkm, a folder) runs as one app: its language, density, ABI and feature
  # splits' resources, library and code (testapks/split-fixture; the base alone throws before its first frame).
  APKSIM="docker run --rm --platform $PLATFORM -e APKSIM_LOGCAT=1 -v $OUT:/work $IMAGE" OUTDIR="$OUT" "$ROOT/scripts/split-fixture-check.sh"
  # An overlay window the app adds before its activity and never sizes (0x0) is the bottom window: the first frame must
  # not wait for it (issue 83, the screen stayed black). The test app adds one with this feature. Without the fix the run
  # never ends, hence the timeout (where there is one: macOS has no timeout).
  OVERLAY_NAME=apksim-overlay-smoke-$$
  if ! limit 300 docker run --rm --name "$OVERLAY_NAME" --platform "$PLATFORM" -e APKSIM_LOGCAT=1 -v "$OUT:/work" "$IMAGE" \
      --exit-after-first-frame --feature dev.apksim.testapp.launch_overlay app.apk > "$OUT/overlay.log" 2>&1; then
    docker rm -f "$OVERLAY_NAME" >/dev/null 2>&1 || true
    tail -20 "$OUT/overlay.log"; echo "no first frame with an unsized overlay window at the bottom" >&2; exit 1
  fi
  grep -q "launch overlay added" "$OUT/overlay.log" || { echo "the test app added no launch overlay" >&2; exit 1; }
  grep first-frame "$OUT/overlay.log"
  # A frame callback that posts itself again, started in Application.onCreate as performance SDKs do: the launch ran the
  # main queue before its frames were paced, and never ended either (issue 1149).
  MONITOR_NAME=apksim-frame-monitor-smoke-$$
  if ! limit 300 docker run --rm --name "$MONITOR_NAME" --platform "$PLATFORM" -e APKSIM_LOGCAT=1 -v "$OUT:/work" "$IMAGE" \
      --exit-after-first-frame --feature dev.apksim.testapp.frame_monitor app.apk > "$OUT/frame-monitor.log" 2>&1; then
    docker rm -f "$MONITOR_NAME" >/dev/null 2>&1 || true
    tail -20 "$OUT/frame-monitor.log"; echo "no first frame with a frame callback that posts itself again" >&2; exit 1
  fi
  grep -q "frame monitor started" "$OUT/frame-monitor.log" || { echo "the test app started no frame monitor" >&2; exit 1; }
  grep first-frame "$OUT/frame-monitor.log"
}
app_manifest_and_late() {
  # What installing gives an app with everything in its manifest (testapks/manifest-fixture).
  APKSIM="docker run --rm --platform $PLATFORM -e APKSIM_LOGCAT=1 -v $OUT:/work $IMAGE" OUTDIR="$OUT" "$ROOT/scripts/manifest-fixture-check.sh"
  # A minified app's enum has its primary constructor for kotlin-reflect (testapks/kotlin-reflect-fixture; issue 1162).
  APKSIM="docker run --rm --platform $PLATFORM -e APKSIM_LOGCAT=1 -v $OUT:/work $IMAGE" OUTDIR="$OUT" "$ROOT/scripts/kotlin-reflect-check.sh"
  # A main thread slow to name the APK (here held on the APK cache's lock) must not leave the app without its manifest:
  # the runner built ahead read it first in 0.58.0, and the app ran with no Application or resources of its own.
  LATE_NAME=apksim-late-manifest-$$
  if ! limit 300 docker run --rm --name "$LATE_NAME" --platform "$PLATFORM" -v "$OUT:/work" -v "$ROOT/scripts:/checks:ro" \
      --entrypoint bash "$IMAGE" /checks/late-manifest-check.sh /opt/apksim/work app.apk; then
    docker rm -f "$LATE_NAME" >/dev/null 2>&1 || true
    exit 1
  fi
}
app_replaced_class() {
  # The framework's own subclasses of the classes whose shadow apksim replaces (testapks/replaced-class-fixture; issue 898).
  APKSIM="docker run --rm --platform $PLATFORM -e APKSIM_LOGCAT=1 -v $OUT:/work $IMAGE" OUTDIR="$OUT" "$ROOT/scripts/replaced-class-check.sh"
}
run_lanes "first::app_first_checks" "splits::app_split_and_overlay" "manifest::app_manifest_and_late" "replaced::app_replaced_class"

# The checks of a running instance, in sessions side by side: each a lane with an instance of its own, driven over its
# control channel. They mostly wait (for an animation, a timeout, a second of sensor events), so one after another they
# took five minutes of a nearly idle machine. A session starts on the app's first screen, leaves each screen it opens, and
# ends with `session_gaps`. A new check goes into the session whose subject it fits, or the shortest; one that compares times
# or counts pictures goes into `timing`, which has the machine to itself.
app_session_inspect() {
start_session inspect 7420
python3 "$ROOT/scripts/gpu-check.py" "$PORT"
python3 "$ROOT/scripts/agent-controls-check.py" "$PORT"
# The `ui` inspection (docs/ui-inspection.md): the tree of views and Compose layout nodes, XML provenance, ids, `since`,
# the hit test, node details, composables' names and call sites, recomposition counts, on apksim://inspect.
python3 "$ROOT/scripts/ui-inspect-check.py" "$PORT" --file /work/ui-tree.json "$OUT/ui-tree.json"
drive 'settle 10000 100' >/dev/null

trip() { drive nodes | grep -oE 'text="(Italian|Roman) vacation"' | head -1; }
drive 'tap 350 1690' 'wait 1500' >/dev/null
before="$(trip)"
drive 'tap 300 256' 'wait 1500' 'shot /work/trips.png' >/dev/null
after="$(trip)"
echo "Trips: $before -> $after"
[[ -n "$before" && -n "$after" && "$before" != "$after" ]] || { echo "the trip rename did not show" >&2; exit 1; }
# `ui find` (docs/internals/control-commands.md): the trips' three "Rename" icons share a label, and their test tags
# (testTagsAsResourceId on here) tell them apart; `nodes` gives every node its role and actions.
renames="$(drive 'ui find desc=Rename' | grep -oE '"count":[0-9]+')"
second="$(drive 'ui find desc=Rename resId=rename-1')"
echo "ui find: $renames"
[[ "$renames" == '"count":3' && "$second" == *'"count":1,'* && "$second" == *'"resId":"rename-1"'* ]] \
  || { echo "ui find did not tell the Rename icons apart: $second" >&2; exit 1; }
drive nodes | grep -q 'clickable role="[A-Za-z]*" actions="click' || { echo "nodes has no role and actions" >&2; exit 1; }

# Touch mode (issue 424): on from the start with no view focused, a navigation key leaves it (and gives a view focus,
# as a device does), the next touch enters it again. The activity's window has the window focus throughout.
touchmode() { drive touchmode | sed 's/.*-> //'; }
tm0="$(touchmode)"
drive 'key TAB' 'wait 300' >/dev/null
tm1="$(touchmode)"
drive 'tap 400 900' 'wait 300' >/dev/null
tm2="$(touchmode)"
echo "Touch mode: $tm0 | $tm1 | $tm2"
[[ "$tm0" == "touch mode on; DecorView touch window-focus" && "$tm1" == "touch mode off; DecorView keys window-focus focus="* \
    && "$tm2" == "touch mode on; DecorView touch window-focus"* ]] || { echo "touch mode did not follow the input" >&2; exit 1; }

# Adaptive layout: the test app shows its window size class in the top bar. Another device, then a custom size.
sizeclass() { drive nodes | grep -oE 'text="(compact|medium|expanded) [0-9]+×[0-9]+"' | head -1; }
drive 'device tablet' 'wait 2000' >/dev/null
tablet="$(sizeclass)"
drive 'size 700x900' 'wait 2000' >/dev/null
medium="$(sizeclass)"
drive 'device phone' 'wait 2000' >/dev/null
echo "Size classes: $tablet, $medium, $(sizeclass)"
[[ "$tablet" == 'text="expanded 1280×800"' && "$medium" == 'text="medium 700×900"' ]] \
  || { echo "the app did not follow the display's new size" >&2; exit 1; }

# An already running app gains a crown on a watch and loses it on a phone. One notch is 64 dp at xhdpi.
rotary=$(drive 'open apksim://rotary' 'wait until text=No encoder present 5000' \
  'device watch' 'wait until text=Encoder ready present 5000' \
  'rotary 1 2 30' 'wait until text=Offset 256 factors 128.0/128.0 present 5000' \
  'rotary -1 2' 'wait until text=Offset 0 factors 128.0/128.0 present 5000' \
  'device phone' 'wait until text=No encoder present 5000')
[[ $(grep -c '^wait until .* -> ok ' <<<"$rotary") == 5 ]] || { echo "Rotary input failed: $rotary" >&2; exit 1; }
drive 'back' 'wait 800' >/dev/null
session_gaps
}

app_session_windows() {
start_session windows 7422
# A Trace async section begun twice is a no-op, as on an untraced device, and a tap outside a non-focusable popup (a
# slider's value tooltip) reaches the window behind it (the test app's apksim://popup-trace).
# "Tap me" (behind the popup) counts the tap and closes the tooltip.
popup() { drive nodes | grep -oE 'text="(trace: begun twice [0-9]+ times|tooltip: [a-z]+|taps: [0-9]+|outside: [0-9]+)"' | tr '\n' ' '; }
drive 'open apksim://popup-trace' 'wait 2000' 'tap 168 152' 'wait 500' 'tap 168 152' 'wait 500' \
  'swipe 200 392 500 392 300' 'wait 1000' >/dev/null
shown="$(popup)"
# The open Popup polls its position every frame and draws nothing: settle answers (issue 612).
said="$(drive 'settle 5000 200' | tail -1)"
[[ "$said" == *'settled in'* ]] || { echo "settle never answered with a Compose Popup open (its position-polling frame loop): $said" >&2; exit 1; }
drive 'tap 143 632' 'wait 1000' >/dev/null
tapped="$(popup)"
# A full-screen FLAG_NOT_TOUCHABLE overlay above the activity takes no touch (issue 323): a tap on Settings lands.
drive 'open apksim://composeapp/trips?overlay=full' 'wait 2500' 'tap 550 1690' 'wait 1000' >/dev/null
drive nodes | grep -q 'text="Notifications"' || { echo "a tap did not pass an untouchable overlay" >&2; exit 1; }
echo "Popup and Trace: $shown-> $tapped"
[[ "$shown" == 'text="trace: begun twice 2 times" text="tooltip: shown" text="taps: 0" text="outside: 0" ' \
   && "$tapped" == 'text="trace: begun twice 2 times" text="tooltip: hidden" text="taps: 1" text="outside: 1" ' ]] \
  || { echo "a Trace section begun twice or a tap outside a non-focusable popup went wrong" >&2; exit 1; }
# A framework PopupMenu's rows (a ListView in a popup window, as an overflow menu or a ListPopupWindow sheet) read as
# clickable nodes, as on a device: a ListView marks its rows so only while accessibility is on, normally never here, and the
# crawler found nothing to tap in such menus (Nodes.listItem).
drive 'open apksim://popup-trace' 'wait 2000' 'tap-text Open menu' 'wait 1000' >/dev/null
rows="$(drive nodes | { grep -oE '\] clickable [^;]*; \[[0-9,]+\] text="Menu (alpha|beta)"' || true; } | wc -l | tr -d ' ')"
drive 'tap-text Menu beta' 'wait 1000' >/dev/null
chosen="$(drive nodes | grep -oE 'text="menu: [a-z]+"' || true)"
drive back 'wait 500' >/dev/null
echo "Popup menu: $rows clickable rows, $chosen"
[[ "$rows" == 2 && "$chosen" == 'text="menu: beta"' ]] || { echo "a popup menu's rows are not clickable nodes" >&2; exit 1; }
# A floating WRAP_CONTENT window whose list is taller than the display is the size its views measured, inside the
# bars, as the API 36 emulator gives it (issue 506): it was the display's width and a status bar shorter.
drive 'open apksim://floating-tall' 'wait 2000' >/dev/null
floating="$(drive windows | grep -oE 'DecorView@[0-9,]+ [0-9x]+( focused)? \.FloatingTallActivity' | sed 's/ focused//')"
drive back 'wait 500' >/dev/null
echo "Floating window: $floating"
[[ "$floating" == 'DecorView@91,48 640x1686 .FloatingTallActivity' ]] \
  || { echo "a floating wrap_content window is not the emulator's size" >&2; exit 1; }
# A BOTTOM-gravity dialog (a hand-made bottom sheet) sits on the navigation bar, not over it, and a PopupWindow is
# placed in the window it is attached to, here a floating activity's at 91,733, and kept on the display unless its
# clipping is off (FLAG_LAYOUT_NO_LIMITS) (issue 506; all as the API 36 emulator places them). Only the sheet's bottom
# edge is checked: its height follows the fonts.
drive 'open apksim://bottomsheet?kind=plain' 'wait 2500' >/dev/null
sheet="$(drive windows | grep -oE 'DecorView@0,[0-9]+ 822x[0-9]+( focused)? \.BottomSheetActivity\{resumed\}' | sed 's/ focused//' | tail -1)"
drive back 'wait 500' back 'wait 500' >/dev/null
sheet_y="$(sed -E 's/DecorView@0,([0-9]+) .*/\1/' <<<"$sheet")" sheet_h="$(sed -E 's/.* 822x([0-9]+) .*/\1/' <<<"$sheet")"
echo "Bottom sheet: $sheet"
[[ -n "$sheet" && $((sheet_y + sheet_h)) -eq 1734 ]] \
  || { echo "a BOTTOM-gravity dialog does not end at the navigation bar (1734)" >&2; exit 1; }
# Window focus moves in running instances as on the emulator: the sheet's window has it, its activity's not (a
# window told before its focus message ran used to keep it too). One `windows` answer, bottom window first; the
# answer is "focused windows, then whether the top one is focused".
drive 'open apksim://bottomsheet?kind=compose' 'wait 2500' >/dev/null
sheetwins="$(drive windows | grep -oE '[0-9x]+( focused)? \.BottomSheetActivity' || true)"
drive back 'wait 500' back 'wait 500' >/dev/null
focus="$(awk '{ f = / focused / ? 1 : 0; n += f; top = f } END { print n + 0 " " top + 0 }' <<<"$sheetwins")"
echo "Compose sheet focus: $focus"
[[ "$focus" == '1 1' ]] || { echo "a Compose sheet over its activity: not only the top window focused ($focus: $sheetwins)" >&2; exit 1; }
for kind in 1 offscreen; do
  drive "open apksim://floating?popup=$kind" 'wait 2500' >/dev/null
  popupat="$(drive windows | grep -oE 'PopupDecorView@-?[0-9]+,[0-9]+ [0-9x]+( focused)? \.FloatingActivity\{resumed\}' | sed -E 's/ [0-9x]+( focused)? .*//')"
  # Back until the floating activity is gone: apksim's first Back dismisses the popup (non-focusable, so on a device
  # it never gets Back and one Back finishes the activity).
  for _ in 1 2 3; do [[ "$(drive activity)" == *FloatingActivity ]] || break; drive back 'wait 500' >/dev/null; done
  want='PopupDecorView@139,833'; [[ $kind == offscreen ]] && want='PopupDecorView@-9,833'
  echo "PopupWindow ($kind): $popupat"
  [[ "$popupat" == "$want" ]] || { echo "a PopupWindow on a floating window is not at ${want#*@}" >&2; exit 1; }
done
# A frame's drawing comes before the messages posted while the frame ran, as on a device, whose frame is one message
# (issue 1079): Compose lays out a text set in one step in the window's draw, and its LaunchedEffect ran first, with the
# layout of the text before. The same of a View's onDraw and a message posted beside its invalidate();
# and a view that asks for its next draw from onDraw is drawn once a frame.
"$ROOT/scripts/frame-order-check.sh" "$PORT" /work || exit 1
drive 'back' >/dev/null
session_gaps
}

app_session_activities() {
start_session activities 7424
# A browser sign-in's way back (issue 336): the redirect activity hands the callback to the waiting singleTask activity
# with CLEAR_TOP | SINGLE_TOP, which gets it in onNewIntent; stacked as a second copy, it showed "not started".
drive 'open apksim://signin' 'wait 1500' 'tap-text Sign in' 'wait 500' 'open apksim://signin-callback?code=smoke42' 'wait 1500' >/dev/null
signin="$(drive nodes | grep -oE 'text="signin: [^"]*"')"
echo "Sign-in: $signin"
[[ "$signin" == 'text="signin: code=smoke42 (instances 1, new intents 1)"' ]] \
  || { echo "a sign-in's redirect did not reach the waiting activity" >&2; exit 1; }
# The same with an SDK's strictness (Auth0): resumed while waiting with no callback in its intent, it reports a cancel.
# The trampoline finishes in onCreate, so the activity below must get onNewIntent before any resume (issue 435). The
# running one turns strict on the delivered start (new intents 2); the redirect is the third. Not a restart: the backs
# below expect the stack as it is.
drive 'open apksim://signin?strict=1' 'wait 1500' 'tap-text Sign in' 'wait 500' 'open apksim://signin-callback?code=strict7' 'wait 1500' >/dev/null
signin="$(drive nodes | grep -oE 'text="signin: [^"]*"')"
echo "Sign-in (strict): $signin"
[[ "$signin" == 'text="signin: code=strict7 (instances 1, new intents 3)"' ]] \
  || { echo "a strict sign-in saw a resume before the redirect's intent" >&2; exit 1; }
# Activity.recreate() relaunches the activity (issue 410: Robolectric's ActivityController.recreate threw in
# windowFocusChanged, exit 10); twice in a row is one relaunch, and one from the new activity's onCreate runs after.
recreated() { drive nodes | grep -oE 'text="recreate: [^"]*"'; }
drive 'open apksim://recreate' 'wait 1500' >/dev/null
r0="$(recreated)"
drive 'tap-text Recreate twice' 'wait 1500' >/dev/null
r1="$(recreated)"
drive 'tap-text Recreate from onCreate' 'wait 2000' >/dev/null
r2="$(recreated)"
echo "Recreate: $r0 -> $r1 -> $r2"
[[ "$r0" == 'text="recreate: instances 1, live 1"' && "$r1" == 'text="recreate: instances 2, live 1"' \
   && "$r2" == 'text="recreate: instances 4, live 1"' ]] \
  || { echo "repeated recreate() calls were not one relaunch at a time" >&2; exit 1; }
# Constructor-injected Activity via AppComponentFactory survives window resize / configuration change (issue 867).
injected() { drive nodes | grep -oE 'text="injected: [^"]*"'; }
drive 'open apksim://injected' 'wait 1500' >/dev/null
i0="$(injected)"
drive 'size 500x900' 'wait 1500' >/dev/null
i1="$(injected)"
drive 'recreate' 'wait 1500' >/dev/null
i2="$(injected)"
drive 'device phone' 'wait 800' back 'wait 800' >/dev/null  # back: the stack as it was for the backs below
echo "Injected: $i0 -> $i1 -> $i2"
[[ "$i0" == 'text="injected: from-factory (instances 1, intent=apksim://injected)"' \
   && "$i1" == 'text="injected: from-factory (instances 2, intent=apksim://injected)"' \
   && "$i2" == 'text="injected: from-factory (instances 3, intent=apksim://injected)"' ]] \
  || { echo "constructor-injected activity did not survive resize/recreate via AppComponentFactory" >&2; exit 1; }
# Views hosted in Compose through AndroidView are in `nodes` and `tap-text` reaches them (issue 478).
drive 'open apksim://interop' 'wait 2000' >/dev/null
drive nodes | grep -q 'text="Row 3"' || { echo "nodes lacks a View hosted in Compose (AndroidView)" >&2; exit 1; }
drive 'tap-text Row 3' 'wait 800' >/dev/null
drive nodes | grep -q 'text="tapped: Row 3"' || { echo "tap-text did not reach a View hosted in Compose" >&2; exit 1; }
echo "Interop: AndroidView rows listed and tapped"
# A window Android draws in software (android:hardwareAccelerated="false", every window of an app targeting API 13 or
# lower) reaches the screen and is drawn again after an invalidate; it drew blank before.
python3 "$ROOT/scripts/software-window-check.py" "$PORT" "$OUT" --instance-dir /work
# Resources read through AppCompat's per-context caches are the new configuration's after a recreation, which no
# longer collects in a running instance (Robolectric's System.gc() in ActivityController.configurationChange).
appcompat_line() { drive nodes | grep -o 'appcompat: activity color=#[0-9a-f]* vector=#[0-9a-f]*, app color=#[0-9a-f]* vector=#[0-9a-f]*' || true; }
appcompat_same() { [[ "$1" =~ ^appcompat:\ activity\ color=(#[0-9a-f]+)\ vector=(#[0-9a-f]+),\ app\ color=(#[0-9a-f]+)\ vector=(#[0-9a-f]+)$ \
  && "${BASH_REMATCH[1]}" == "${BASH_REMATCH[2]}" && "${BASH_REMATCH[1]}" == "${BASH_REMATCH[3]}" && "${BASH_REMATCH[1]}" == "${BASH_REMATCH[4]}" ]]; }
drive 'open apksim://appcompat' 'wait 2000' >/dev/null
ac1=$(appcompat_line)
drive 'appearance toggle' 'wait 2000' >/dev/null
ac2=$(appcompat_line)
drive 'rotate right' 'wait 2000' >/dev/null
ac3=$(appcompat_line)
drive 'rotate portrait' 'wait 1500' 'appearance toggle' 'wait 2000' >/dev/null
ac4=$(appcompat_line)
appcompat_same "$ac1" && appcompat_same "$ac2" && [[ "$ac1" != "$ac2" && "$ac3" == "$ac2" && "$ac4" == "$ac1" ]] \
  || { echo "AppCompat resources after a recreation: '$ac1' / '$ac2' / '$ac3' / '$ac4'" >&2; exit 1; }
echo "AppCompat: night colour and vector follow the appearance across recreations"
drive back 'wait 800' >/dev/null
drive back 'wait 800' >/dev/null  # the stack as it was for the backs below
drive back 'wait 800' >/dev/null
drive back 'wait 800' >/dev/null
drive back 'wait 1000' >/dev/null
session_gaps
}

app_session_system() {
start_session system 7426
# A ValueAnimator set to repeat INFINITE times repeats for ever: apksim://bitmaps' square, turning once a second, still
# turns after 3.5 s (Robolectric's shadow made INFINITE 1, so it stopped at 360 after two turns).
spin() { drive viewtree | tr ';' '\n' | grep -oE '48x48 rotation=[0-9.]+' || echo 'not turned'; }
drive 'open apksim://bitmaps' 'wait 3500' >/dev/null
turned="$(spin)"
drive 'wait 300' >/dev/null
later="$(spin)"
echo "Endless animator: $turned -> $later"
[[ "$turned" != "$later" ]] || { echo "a ValueAnimator repeating INFINITE times stopped" >&2; exit 1; }
drive back 'wait 1000' >/dev/null
# An accessibility provider that lists nodes under several parents and an ancestor as a child must not hang `nodes`
# (issue 114: the walk repeated every listing down to its depth cap). Each node is listed once.
drive 'open apksim://cyclic-nodes' 'wait 4000' >/dev/null
raw="$(perl -e 'alarm 20; exec @ARGV' python3 "$ROOT/scripts/drive.py" "$PORT" nodes)" \
  || { echo "nodes hung on a provider with repeated nodes" >&2; exit 1; }
cyc="$(echo "$raw" | grep -oE 'text="cyclic: [a-z0-9 ]+"' | tr '\n' ' ' || true)"
echo "Cyclic nodes: $cyc"
[[ "$cyc" == 'text="cyclic: root" text="cyclic: node 1" text="cyclic: node 2" text="cyclic: node 3" ' ]] \
  || { echo "$raw" | cut -c1-400; echo "nodes did not list each node of a repeating provider once" >&2; exit 1; }
drive back 'wait 1000' >/dev/null
# System state as apps read it and await it in coroutines (issue 96): Wi-Fi's signal level bucketed as
# level / (max / 4) (getMaxSignalLevel() was 0: a division by zero), Wi-Fi's, the network's and the battery's sticky
# broadcasts, network
# callbacks (one registered in Application.onCreate), VOLUME_CHANGED_ACTION, a settings observer
# (apksim://system-sources, 3 s each). Bluetooth's profile proxy waits for Bluetooth to be on, as on a device.
drive 'open apksim://system-sources' 'wait 5000' >/dev/null
sources="$(drive nodes | grep -oE 'text="[a-z ]+: [^"]*"' | grep -v 'bluetooth profile' || true)"
echo "System sources: $(echo "$sources" | wc -l | tr -d ' ') answered or timed out"
if [[ "$(echo "$sources" | grep -c ': ')" -lt 12 ]] || echo "$sources" | grep -qE 'timed out|: error'; then
  echo "$sources"; echo "a system source never answered" >&2; exit 1
fi
drive back 'wait 1000' >/dev/null
# The radios in a running instance (Radios): Wi-Fi off with mobile data on, both off is offline, then back.
radios="$(drive 'network cellular on' 'network wifi off' 'network' 'network cellular off' 'network' 'network wifi on' 'network wifi signal level 2' 'network' | sed 's/.*-> //' | tr '\n' '|')"
echo "Radios: $radios"
[[ "$radios" == *"wifi off; mobile data on, connected (LTE), the default network|"*"offline (Wi-Fi and mobile data are off)"*"wifi on, connected, -71 dBm (level 2 of 4); mobile data off|" ]] \
  || { echo "the radios did not switch as expected" >&2; exit 1; }
drive 'network wifi signal -50' >/dev/null

# Scripted BLE peripherals (docs/ble.md): apksim://ble scans, connects and shows a heart-rate preset's notifications.
python3 "$ROOT/scripts/ble-check.py" "$PORT" > "$OUT/ble.log" 2>&1 && tail -1 "$OUT/ble.log" || { cat "$OUT/ble.log"; exit 1; }
# Health Connect (docs/health-connect.md): a seeded week, the permissions granted, and apksim://health reads the week's
# steps, the latest heart rate and last night's sleep through AndroidX's client; its insert adds 100 to today's steps.
health() { drive nodes | grep -oE 'text="(health|permissions|steps today|steps this week|heart rate|sleep|inserted): [^"]*"' | tr '\n' ' '; }
drive 'health add week' 'permission grant health.READ_STEPS health.WRITE_STEPS health.READ_HEART_RATE health.WRITE_HEART_RATE health.READ_SLEEP' >/dev/null
drive 'open apksim://health' 'wait 4000' >/dev/null
seen="$(health)"
drive 'tap-text INSERT 100 STEPS' 'wait 3000' >/dev/null
inserted="$(health)"
echo "Health Connect: $seen-> $inserted"
num() { echo "$1" | grep -oE "$2: [0-9]+" | grep -oE '[0-9]+$'; }
[[ "$seen" == *'health: available'* && "$seen" == *'permissions: 5 of 5 granted'* && "$seen" =~ 'heart rate: '[0-9]+' bpm at' \
   && "$seen" =~ 'sleep: '[0-9]+' h' && "$(num "$seen" 'steps this week')" -gt 20000 \
   && "$(num "$inserted" 'steps today')" == "$(( $(num "$seen" 'steps today') + 100 ))" ]] \
  || { drive health; echo "apksim://health did not read the seeded week or its insert" >&2; exit 1; }
drive back 'wait 1000' >/dev/null
# The week preset is the same for the same days: seeded at two clocks a day apart, the records of the days both cover
# have the same ids (a seed's id comes from its content).
python3 - "$ROOT/scripts/drive.py" "$PORT" <<'EOF'
import subprocess, sys
drive, port = sys.argv[1], sys.argv[2]
def run(*cmds):
    return subprocess.run(["python3", drive, port, *cmds], capture_output=True, text=True).stdout
def ids(clock):
    out = run("health clear", f"clock {clock}", "health add week", "health list steps").splitlines()[-1]
    return {e.split()[1] for e in out.split(" -> ", 1)[1].split("; ")[1:] if "2026-01-06" <= e[:10] <= "2026-01-08"}
a, b = ids("2026-01-10T12:00:00Z"), ids("2026-01-11T12:00:00Z")
run("health clear", "clock real")
print(f"Health week preset: {len(a)} steps records on 6-8 Jan (UTC) at both clocks, {len(a ^ b)} differing")
assert a and a == b, f"the week preset changed between launches: {sorted(a ^ b)[:5]}"
EOF
# Every zone source an app reads follows --timezone, Joda-Time's (it reads user.timezone) included, and `timezone ZONE`
# changes them all and broadcasts ACTION_TIMEZONE_CHANGED, which the screen hears as joda-time-android does (the test
# app's apksim://timezone, issue 91).
zones() { drive nodes | grep -oE 'text="(jdk zone|icu zone|user.timezone|joda zone|tz changes): [^"]*"' | tr '\n' ' '; }
expect() { printf 'text="%s zone: %s" ' jdk "$1" icu "$1"; printf 'text="user.timezone: %s" text="joda zone: %s" text="tz changes: %s" ' "$1" "$1" "$2"; }
drive 'open apksim://timezone' 'wait 2000' >/dev/null
launched="$(zones)"
drive 'timezone Asia/Tokyo' 'wait 1000' >/dev/null
changed="$(zones)"
echo "Time zones: $launched-> $changed"
[[ "$launched" == "$(expect America/New_York 0)" && "$changed" == "$(expect Asia/Tokyo '1 to Asia/Tokyo')" ]] \
  || { echo "the app's time zones did not follow --timezone or the timezone command" >&2; exit 1; }
drive back 'wait 1000' >/dev/null

session_gaps
}

app_session_devices() {
start_session devices 7428
# A folding device (the test app's apksim://fold reads Jetpack WindowManager, which finds apksim's
# androidx.window.extensions stand-in): open, the inner display with a fold down its middle; half-open, the same fold
# half-opened (by the hinge's angle, which the hinge-angle sensor reports); closed, the cover display and no fold. Each switch of display is a size change the app is recreated for.
fold() { drive nodes | grep -oE 'text="(fold|window|hinge): [^"]*"' | tr '\n' ' '; }
drive 'device pixel-10-pro-fold' 'open apksim://fold' 'wait 2000' >/dev/null
opened="$(fold)"
drive 'fold angle 100' 'wait 1000' >/dev/null
half="$(fold)"
drive 'fold closed' 'wait 2000' >/dev/null
closed="$(fold)"
echo "Fold: $opened-> $half-> $closed"
[[ "$opened" == 'text="fold: flat vertical 1038,0-1038,2152" text="window: 852x883 dp" text="hinge: 180" ' \
  && "$half" == 'text="fold: half-opened vertical 1038,0-1038,2152" text="window: 852x883 dp" text="hinge: 100" ' \
  && "$closed" == 'text="fold: none" text="window: 443x970 dp" text="hinge: 0" ' ]] \
  || { echo "the fold the app sees did not follow the fold command" >&2; exit 1; }
# The built-in skin (read from apksim.jar) frames both displays, and comes off for a device that is not the fold.
skin_open="$(drive 'fold open' 'skin pixel-10-pro-fold')"
skin_closed="$(drive 'fold closed' 'wait 1000' skin)"
# (A pause after Back: a device switch sent with it recreates the activity before its finish lands, and it stays.)
skin_phone="$(drive 'fold open' back 'wait 500' 'device phone' 'wait 1000' skin)"
echo "Fold skin: $skin_open | $skin_closed | $skin_phone"
[[ "$skin_open" == *'frame 2234x2304 px'* && "$skin_closed" == *'frame 1240x2502 px'*'corners 96'* && "$skin_phone" == *'off; stored:'* ]] \
  || { echo "the built-in fold skin did not follow the fold, or stayed on a phone" >&2; exit 1; }
# Samsung's other ways of folding (Fold.Hinge): the Z Flip7's clamshell has its fold across the middle and a small
# cover display; the Z TriFold has two folds, down its thirds, and a tablet's density inside.
drive 'device galaxy-z-flip7' 'wait 1000' 'open apksim://fold' 'wait 2000' >/dev/null
flip_open="$(fold)"
drive 'fold closed' 'wait 2000' >/dev/null
flip_closed="$(fold)"
drive 'fold open' 'wait 1000' 'device galaxy-z-trifold' 'wait 2000' >/dev/null
tri_open="$(fold)"
drive back 'wait 500' 'device phone' 'wait 1000' >/dev/null
echo "Samsung folds: $flip_open-> $flip_closed-> $tri_open"
[[ "$flip_open" == 'text="fold: flat horizontal 0,1260-1078,1260" text="window: 411x960 dp" text="hinge: 180" ' \
  && "$flip_closed" == 'text="fold: none" text="window: 361x399 dp" text="hinge: 0" ' \
  && "$tri_open" == 'text="fold: flat vertical 720,0-720,1584 | flat vertical 1440,0-1440,1584" text="window: 1080x792 dp" text="hinge: 180" ' ]] \
  || { echo "a Samsung folding device's folds were not what the app saw" >&2; exit 1; }

# ACTION_TIME_TICK (issue 109): a receiver registered at runtime hears one tick when the app's clock crosses a minute,
# and none more within that minute (the test app's apksim://timezone counts them as "ticks: N").
ticks() { drive nodes | grep -oE 'text="ticks: [0-9]+"'; }
drive 'clock 2026-01-01T09:41:30Z' 'wait 1000' >/dev/null  # the clock change settles before the receiver registers
drive 'open apksim://timezone' 'wait 2000' >/dev/null
before="$(ticks)"
drive 'clock 2026-01-01T09:42:05Z' 'wait 1000' >/dev/null
crossed="$(ticks)"
drive 'clock 2026-01-01T09:42:20Z' 'wait 1000' >/dev/null
same="$(ticks)"
echo "Time ticks: $before -> $crossed -> $same"
[[ "$before" == 'text="ticks: 0"' && "$crossed" == 'text="ticks: 1"' && "$same" == 'text="ticks: 1"' ]] \
  || { echo "the app did not hear one ACTION_TIME_TICK at the minute boundary" >&2; exit 1; }
drive back 'wait 1000' >/dev/null

# Sensors (Sensors.java, the test app's apksim://sensors): the device lists an emulator's sensors, each registered
# listener gets a first event at once (an app awaiting one must not hang), at rest the accelerometer reads gravity on the
# axis the rotation gives, and `sensor ...` changes what the listeners hear: light and proximity (on-change), the pose.
sensor_line() { drive nodes | grep -oE "text=\"$1 \(type [0-9]+[^\"]*\"" | grep -oE ': [-0-9. ]+, n=[0-9]+' | head -1; }
drive 'open apksim://sensors' 'wait 2500' >/dev/null
count="$(drive nodes | grep -oE 'text="sensors: [0-9]+"')"
rest="$(sensor_line 'Goldfish 3-axis Accelerometer')"
light0="$(sensor_line 'Goldfish Light sensor')"
drive 'sensor light 300' 'sensor proximity near' 'wait 600' >/dev/null
light1="$(sensor_line 'Goldfish Light sensor')"
prox="$(sensor_line 'Goldfish Proximity sensor')"
drive 'rotate right' 'wait 800' >/dev/null
turned="$(sensor_line 'Goldfish 3-axis Accelerometer')"
drive 'rotate left' 'sensor tilt 0 0' 'wait 800' >/dev/null
flat="$(sensor_line 'Goldfish 3-axis Accelerometer')"
drive 'sensor light off' 'sensor' | grep -q 'removed: light' || { echo "sensor light off did not take the light sensor away" >&2; exit 1; }
echo "Sensors: $count; at rest$rest; light$light0 -> $light1; proximity$prox; rotated$turned; flat$flat"
[[ "$count" == 'text="sensors: 18"' && "$rest" == ': 0.00 9.81 0.00, n='* && "$light0" == ': 75.00, n=1' && "$light1" == ': 300.00, n=2' \
   && "$prox" == ': 0.00, n=2' && "$turned" == ': 9.81 0.00 0.00, n='* && "$flat" == ': 0.00 0.00 9.81, n='* ]] \
  || { echo "the sensors did not deliver, follow the rotation or follow the sensor command" >&2; exit 1; }
# A screen that registers listeners but does not redraw settles (the sensors' ticks are not work that changes the screen).
said="$(drive 'back' 'open apksim://sensors?redraw=0' 'wait 1500' 'settle 5000 300' | tail -1)"
[[ "$said" == *'settled in'* ]] || { echo "a screen with sensor listeners never settled: $said; $(drive stack)" >&2; exit 1; }
# Device kinds: what an emulator of each lists (a TV none, a watch adds heart rate, a desktop has no proximity or steps).
kinds=""
drive 'sensor light on' >/dev/null
for k in watch tv desktop phone; do
  kinds="$kinds $k=$(drive "device $k" 'wait 800' 'sensor' | grep -oE 'sensors: [0-9]+' | tail -1 | cut -d' ' -f2)"
  if [[ "$k" == watch ]]; then
    drive 'settle 5000 200' 'shot /work/watch-round.png' 'shot --raw /work/watch-raw.png' >"$OUT/watch-shots.log"
    grep -Fq 'shot /work/watch-round.png -> ok' "$OUT/watch-shots.log"
    grep -Fq 'shot --raw /work/watch-raw.png -> ok' "$OUT/watch-shots.log"
    python3 "$ROOT/scripts/watch-round-check.py" "$OUT/watch-round.png" "$OUT/watch-raw.png"
  fi
done
drive 'settle 5000 200' 'shot /work/phone.png' 'shot --raw /work/phone-raw.png' >"$OUT/phone-shots.log"
grep -Fq 'shot /work/phone.png -> ok' "$OUT/phone-shots.log"
grep -Fq 'shot --raw /work/phone-raw.png -> ok' "$OUT/phone-shots.log"
cmp "$OUT/phone.png" "$OUT/phone-raw.png"
echo "Sensors by device:$kinds"
[[ "$kinds" == " watch=18 tv=0 desktop=14 phone=20" ]] || { echo "a device kind did not list its sensors" >&2; exit 1; }
drive 'sensor reset' 'back' 'wait 1000' >/dev/null
session_gaps
}

app_session_settle() {
start_session settle 7430
# A focused EditText's caret blink (Editor$Blink, every 500 ms) is not pending work either (issue 479). Headless
# carets are steady unless asked, so this instance runs with -Dapksim.caretBlink=true: without it there is no blink.
said="$(drive 'open apksim://edittext' 'wait 1500' 'settle 5000 300' | tail -1)"
[[ "$said" == *'settled in'* ]] || { echo "a screen with a focused EditText never settled: $said" >&2; exit 1; }
# ... and it does blink: the caret repaints every 500 ms. None means the property did not reach the instance (or the
# window has no focus), and the check above would pass with nothing to ignore.
blinkframes() { drive stats | grep -oE 'frames=[0-9]+' | cut -d= -f2; }
f0="$(blinkframes)"; drive 'wait 2000' >/dev/null; f1="$(blinkframes)"
echo "Caret blink: $((f1 - f0)) frames in 2 s"
(( f1 - f0 >= 2 )) || { echo "a focused EditText's caret did not blink under -Dapksim.caretBlink=true" >&2; exit 1; }
drive 'back' >/dev/null  # leave the screen: the checks below expect the one under it
# An indeterminate ProgressBar turns for as long as it is shown (ShadowUiThreadVectorAnimations): settle must not
# answer, and must name it. Its render-thread animator stopped after ~250 ms, and settle said settled.
drive 'open apksim://idle-zoo?on=progress' 'wait 1500' 'settle 1500 300' | tail -1 | grep -q 'not settled.*spinning ProgressBar' \
  || { echo "a screen with a spinning ProgressBar settled, or settle did not name it" >&2; exit 1; }
# A disconnected caller cannot leave a wait running for hours.
drive 'wait until desc=refresh present timeout=60001' | grep -q -- '-> error: usage' \
  || { echo "wait until accepted an excessive timeout" >&2; exit 1; }
# `wait until` (issue 837) answers once a frame shows the node, with that spinner still turning.
drive 'wait until desc=refresh timeout=3000' | grep -q -- '-> ok [0-9]* {"count":1,' \
  || { echo "wait until did not answer beside a spinning ProgressBar" >&2; exit 1; }
drive 'back' >/dev/null
# A node shown after a delay and a spinner's label going away (apksim://faults?load=MS), and a timeout saying what is there.
# `open` returns once startActivity queues the intent, before the new activity draws its first frame, so wait for the
# loading label to appear before waiting for it to go away (otherwise `absent` can see the previous screen and answer ok 0).
reply() { sed -n '$s/.*-> //p'; }
shown="$(drive 'open apksim://faults?load=1500' 'wait until text=Trips loaded present 5000' | reply)"
gone="$(drive 'open apksim://faults?load=1500' 'wait until textContains=Loading trips present 5000' 'wait until textContains=Loading trips absent 5000' | reply)"
late="$(drive 'wait until text=Trips loaded absent 500' | reply)"
drive 'back' 'back' >/dev/null
echo "wait until: shown ${shown%% \{*}, gone $gone, ${late%%: still*}"
[[ "$shown" =~ ^ok\ ([0-9]+)\ \{\"count\":1, ]] && (( BASH_REMATCH[1] >= 1000 )) \
  || { echo "wait until did not wait for a node shown after 1.5 s: $shown" >&2; exit 1; }
[[ "$gone" =~ ^ok\ ([0-9]+)$ ]] && (( BASH_REMATCH[1] >= 1000 )) \
  || { echo "wait until absent did not wait for a loading label to go: $gone" >&2; exit 1; }
[[ "$late" == 'error: timed out after '*' ms: still there: {"count":1,'*'"text":"Trips loaded"'* ]] \
  || { echo "a wait until timeout did not say what was there: $late" >&2; exit 1; }
# A ValueAnimator that draws keeps resetting settle's idle-frame-loop count: not settled (issue 612).
drive 'open apksim://idle-zoo?on=animator' 'wait 1500' 'settle 2500 300' | tail -1 | grep -q 'not settled' \
  || { echo "a screen with a running ValueAnimator settled" >&2; exit 1; }
drive 'back' >/dev/null
# Backgrounded (home, or Back on the root launcher activity) nothing draws, so settle must answer, and say so (issue 489).
drive 'home' 'wait 500' 'settle 5000 300' | tail -1 | grep -q 'settled in .*app in background' \
  || { echo "settle did not answer while the app was in the background" >&2; exit 1; }
drive 'resume' 'wait 500' >/dev/null
# View animations play as on a device (issue 475): an animated fragment replace settles in about its 300 ms, not in the
# ~3-7 s Robolectric's 1 ms-per-frame AnimationRunner kept it busy (how long an AlphaAnimation runs is in `timing`).
drive 'open apksim://view-animations' 'wait 1500' >/dev/null
out=$(drive 'tap-text Replace' 'settle 15000 150' 'nodes')
ms=$(grep -o 'settled in [0-9]*' <<<"$out" | head -1 | grep -o '[0-9]*$')
echo "Fragment replace with animations settled in ${ms:-?} ms"
[[ -n "$ms" ]] && (( ms < 2000 )) && grep -q 'fragment: 2' <<<"$out" \
  || { echo "an animated fragment replace did not settle in time: $out" >&2; exit 1; }
# The framework MediaPlayer over an asset's descriptor, as an app plays a sound effect (issue 488): a source nobody
# registered plays silently for its file's own duration (MediaProbe) rather than ending the app.
out=$(drive 'open apksim://mediaplayer?src=mp3.mp3' 'wait 3000' 'nodes')
done_ms=$(grep -oE 'mp3.mp3 duration 1000 ms, completed after [0-9]+' <<<"$out" | grep -oE '[0-9]+$')
echo "MediaPlayer: mp3.mp3 completed after ${done_ms:-?} ms"
[[ -n "$done_ms" ]] && (( done_ms >= 1000 )) || { echo "MediaPlayer did not play a 1 s mp3 to its end: $out" >&2; exit 1; }
drive 'back' 'wait 800' >/dev/null
# Back on the root launcher activity moves the task to the back (Android 12+), not finish it: stopped, alive, resumable.
# `restart` first: earlier checks leave other activities on the stack, and only a lone launcher root goes to the back.
rootback="$(drive 'restart' 'wait 1500' 'back' 'wait 800' 'windows' 'ping')"
grep -q 'MainActivity{stopped}' <<< "$rootback" && grep -q 'pong' <<< "$rootback" \
  || { echo "back on the root launcher activity did not stop it: $rootback" >&2; exit 1; }
drive 'resume' 'wait 500' 'windows' | grep -q 'MainActivity{resumed}' \
  || { echo "resume after back on the root did not bring it back" >&2; exit 1; }

# What installing gives the app before Application.onCreate (a normal permission, ANDROID_ID, its providers), and a bind
# to a service nothing provides: false and no callbacks, so the screen's Kotlin connection does not end the app
# (the test app's apksim://install, issues 76 and 81).
install() { drive nodes | grep -oE 'text="(install|android id|provider|installed|bind missing): [^"]*"' | tr '\n' ' '; }
drive 'open apksim://install' 'wait 3000' >/dev/null
installed="$(install)"
echo "Install state: $installed"
[[ "$installed" == 'text="install: vibrate granted at create" text="android id: set at create" text="provider: before create" text="installed: set" text="bind missing: false, unbound, 0 callbacks" ' ]] \
  || { echo "the app did not start with what installing gives it, or a bind to nothing called back" >&2; exit 1; }
drive back 'wait 1000' >/dev/null

# A service that is bound and started is one instance: it outlives its bindings, and once stopped its last binding ends it.
drive 'open apksim://started-service' 'wait until textContains=started service: present 10000' nodes \
  | grep -Fq 'started service: create, bind, start, unbind, stop, still bound, destroy"' \
  || { echo "a bound and started service was not one instance" >&2; drive nodes >&2; exit 1; }
drive 'wait until textContains=at once: present 10000' nodes \
  | grep -Fq 'at once: create, start, bind, start, unbind, was started true, false, destroy"' \
  || { echo "service starts, binds and stops did not run in the order they were called" >&2; drive nodes >&2; exit 1; }
drive 'wait until textContains=again: present 10000' nodes \
  | grep -Fq 'again: create, start, stop, destroy, create, start, was started true, false, destroy"' \
  || { echo "a service that started itself again from onDestroy did not run again" >&2; drive nodes >&2; exit 1; }
drive back 'wait 1000' >/dev/null

# An unguarded Settings start shows a dismissible notice. Wi-Fi remains catchable (issue 504).
drive 'open apksim://settings-intent' 'wait 1500' nodes | grep -q 'Android Settings is unavailable' \
  || { echo "general Settings did not show the simulator notice" >&2; exit 1; }
drive back 'wait 1000' nodes | grep -q 'text="settings: wifi=notfound, scoped=notfound"' \
  || { echo "Back did not return to the app with the expected Settings fallbacks" >&2; exit 1; }
drive back 'wait 1000' >/dev/null

# Headless ACTION_OPEN_DOCUMENT picker: read returned display name, size, and exact bytes, then verify cancel clears (#1015).
PICK_DOC="$OUT/sample-doc.txt"
printf 'apksim-doc-bytes-42' > "$PICK_DOC"
drive 'tap 515 1690' 'wait 800' 'tap-text Open doc' 'wait 500' 'pick /work/sample-doc.txt' 'wait 800' nodes \
  | grep -q 'text="doc: #1 sample-doc.txt (19 bytes) = apksim-doc-bytes-42"' \
  || { echo "ACTION_OPEN_DOCUMENT pick did not return expected name, size, and bytes" >&2; exit 1; }
drive 'tap-text Open doc' 'wait 500' 'pick cancel' 'wait 800' nodes \
  | grep -q 'text="doc: #2 cancelled"' \
  || { echo "ACTION_OPEN_DOCUMENT pick cancel did not clear previous selection" >&2; exit 1; }
rm -f "$PICK_DOC"

session_gaps
}

app_session_adb() {
start_session adb 7432
if [[ -n "$UISERVER" ]]; then
  python3 "$ROOT/scripts/adb-check.py" "localhost:$ADB_PORT" "$UISERVER" "$APK"
  docker logs "$NAME" > "$OUT/adb-check.log" 2>&1
  python3 "$ROOT/scripts/adb-check.py" --log "$OUT/adb-check.log"
  adb disconnect "localhost:$ADB_PORT" >/dev/null 2>&1 || true
fi
python3 "$ROOT/scripts/perfetto-check.py" --port "$PORT" --adb-port "$ADB_PORT" --traces /work "$OUT"
session_gaps
# `adb install -r` of another build restarts the instance with it (issue 1143). After the gaps: the new process has
# counted none.
if [[ -n "$UISERVER" ]]; then
  python3 "$ROOT/scripts/adb-check.py" --update "$APK" "$UISERVER" "localhost:$ADB_PORT"
  adb disconnect "localhost:$ADB_PORT" >/dev/null 2>&1 || true
fi
}

app_aux_containers() {
# --activity: a non-exported activity started instead of the launcher one, kept by restart and process-death; back on
# it ends the app. One the manifest lacks stops the launch with exit 2 and the manifest's activities.
ACT_PORT=7403 ACT_NAME=$NAME-activity
act_done() { docker logs "$ACT_NAME" > "$OUT/activity.log" 2>&1 || true; docker rm -f "$ACT_NAME" >/dev/null 2>&1 || true; }
trap 'act_done' EXIT
docker run -d --name "$ACT_NAME" --platform "$PLATFORM" -p "127.0.0.1:$ACT_PORT:$ACT_PORT" -v "$OUT:/work" "$IMAGE" \
  --activity .TripChooserActivity --control "$ACT_PORT" --control-bind 0.0.0.0 app.apk >/dev/null
act() { python3 "$ROOT/scripts/drive.py" "$ACT_PORT" "$@"; }
wait_ping "$ACT_PORT" || { echo "--activity instance never answered" >&2; exit 1; }
started="$(act activity restart 'wait 1500' activity process-death 'wait 1500' activity | grep -c '^activity -> dev.apksim.composeapp.TripChooserActivity$' || true)"
act back >/dev/null || true
for _ in $(seq 1 60); do [[ "$(docker inspect -f '{{.State.Running}}' "$ACT_NAME")" == false ]] && break; sleep 0.5; done
running="$(docker inspect -f '{{.State.Running}}' "$ACT_NAME")"
act_done
trap '' EXIT
code=0
docker run --rm --platform "$PLATFORM" -v "$OUT:/work" "$IMAGE" --headless --activity .NoSuchActivity app.apk \
  > "$OUT/activity-missing.log" 2>&1 || code=$?
echo "--activity: started and kept $started of 3 times, running after back: $running, missing one: exit $code"
[[ "$started" == 3 && "$running" == false && "$code" == 2 ]] && grep -q 'no activity .*NoSuchActivity' "$OUT/activity-missing.log" \
  || { echo "--activity did not start, keep or refuse the activity asked for" >&2; cat "$OUT/activity-missing.log" >&2; exit 1; }

# A hardware state file under /sys (issue 376): seeded with --sysfs and read by the app's FileReader, changed and
# cleared with the `sysfs` command, and a path outside /sys refused.
SYS_PORT=7407 SYS_NAME=$NAME-sysfs
trap 'docker logs "$SYS_NAME" > "$OUT/sysfs.log" 2>&1 || true; docker rm -f "$SYS_NAME" >/dev/null 2>&1 || true' EXIT
docker run -d --name "$SYS_NAME" --platform "$PLATFORM" -p "127.0.0.1:$SYS_PORT:$SYS_PORT" -v "$OUT:/work" "$IMAGE" \
  --sysfs /sys/devices/apksim-test/state=1 --activity .SlotStateActivity --control "$SYS_PORT" --control-bind 0.0.0.0 app.apk >/dev/null
sys() { python3 "$ROOT/scripts/drive.py" "$SYS_PORT" "$@"; }
wait_ping "$SYS_PORT" || { echo "--sysfs instance never answered" >&2; exit 1; }
sysfs_out="$(sys 'wait 3000' 'nodes' 'sysfs /sys/devices/apksim-test/state 0' 'tap-text Reread' 'wait 1500' 'nodes' \
  'sysfs clear all' 'tap-text Reread' 'wait 1500' 'nodes' 'sysfs /etc/passwd 1' 2>&1 || true)"
# The longest an `open` and keys wait for each other (issue 1178): 30 s, in the lane that has them to spare.
python3 "$ROOT/scripts/input-order-check.py" "$SYS_PORT" --limits
sys quit >/dev/null 2>&1 || true
docker logs "$SYS_NAME" > "$OUT/sysfs.log" 2>&1 || true
docker rm -f "$SYS_NAME" >/dev/null 2>&1 || true
trap '' EXIT
sysfs_seen="$(grep -o 'text="sysfs: [a-z0-9]*"' <<<"$sysfs_out" | tr -d '"' | sed 's/^text=//' | tr '\n' ' ')"
echo "sysfs: $sysfs_seen"
[[ "$sysfs_seen" == "sysfs: 1 sysfs: 0 sysfs: missing " ]] && grep -q 'sysfs /etc/passwd 1 -> error' <<<"$sysfs_out" \
  || { echo "--sysfs or the sysfs command did not reach the app's FileReader" >&2; echo "$sysfs_out" >&2; cat "$OUT/sysfs.log" >&2; exit 1; }
}

app_camera_and_webrtc() {
# The simulated cameras (issue 219): with --camera fake CameraX binds the test app's apksim://camera (a Preview in a
# SurfaceView and an ImageAnalysis on the front camera), and both get the test pattern's frames.
CAM_PORT=7405 CAM_NAME=$NAME-camera
trap 'docker logs "$CAM_NAME" > "$OUT/camera.log" 2>&1 || true; docker rm -f "$CAM_NAME" >/dev/null 2>&1 || true' EXIT
docker run -d --name "$CAM_NAME" --platform "$PLATFORM" -p "127.0.0.1:$CAM_PORT:$CAM_PORT" -v "$OUT:/work" "$IMAGE" \
  --camera fake --permissions grant --activity .CameraActivity --control "$CAM_PORT" --control-bind 0.0.0.0 app.apk >/dev/null
cam() { python3 "$ROOT/scripts/drive.py" "$CAM_PORT" "$@"; }
wait_ping "$CAM_PORT" || { echo "camera instance never answered" >&2; exit 1; }
analysed=""
for _ in $(seq 1 30); do
  analysed="$(cam nodes | grep -oE 'text="camera: [1-9][0-9]* frames, 640x480 YUV, rotation 270"' || true)"
  [[ -n "$analysed" ]] && break
  sleep 1
done
previews="$(cam camera | grep -oE 'previews [0-9]+' || true)"
# A Preview that requires exactly 1440x1080 (4:3, FALLBACK_RULE_NONE) binds and opens the camera (issue 414: with 16:9
# sizes alone CameraX threw before any openCamera), and its pictures are that size, turned for the portrait display.
cam 'open apksim://camera?size=1440x1080' >/dev/null
exact=""
for _ in $(seq 1 30); do
  exact="$(cam nodes | grep -oE 'text="camera: preview 1440x1080"' || true)"
  [[ -n "$exact" ]] && cam camera | grep -q 'outputs \[.*1080x1440' && break
  exact=""
  sleep 1
done
[[ -n "$exact" ]] || { echo "a CameraX Preview requiring 1440x1080 did not bind or got no 1440x1080 pictures" >&2; cam nodes >&2; cam camera >&2; exit 1; }
cam quit >/dev/null 2>&1 || true
docker logs "$CAM_NAME" > "$OUT/camera.log" 2>&1 || true
docker rm -f "$CAM_NAME" >/dev/null 2>&1 || true
trap '' EXIT
echo "Camera: $analysed, $previews"
[[ -n "$analysed" && "$previews" =~ previews\ [1-9] ]] || { echo "CameraX got no frames from --camera fake" >&2; exit 1; }

# H.264 over WebRTC (scripts/webrtc-check.py): an app with libwebrtc (the test app project's webrtc module) receives a
# stream from a peer connection of its own, decoded by libavcodec behind DefaultVideoDecoderFactory, and its pixels are right.
WEBRTC_APK="$(dirname "$APK")/../../../../../webrtc/build/outputs/apk/debug/webrtc-debug.apk"
if [[ -f "$WEBRTC_APK" ]]; then
  RTC_PORT=7410 RTC_NAME=$NAME-webrtc
  cp "$WEBRTC_APK" "$OUT/webrtc.apk"
  trap 'docker logs "$RTC_NAME" > "$OUT/webrtc.log" 2>&1 || true
    docker rm -f "$RTC_NAME" >/dev/null 2>&1 || true' EXIT
  docker run -d --name "$RTC_NAME" --platform "$PLATFORM" -p "127.0.0.1:$RTC_PORT:$RTC_PORT" -v "$OUT:/work" "$IMAGE" \
    --control "$RTC_PORT" --control-bind 0.0.0.0 webrtc.apk >/dev/null
  for _ in $(seq 1 120); do python3 "$ROOT/scripts/drive.py" "$RTC_PORT" ping 2>/dev/null | grep -q pong && break; sleep 1; done
  python3 "$ROOT/scripts/webrtc-check.py" "$RTC_PORT" --shots /work "$OUT" | tee "$OUT/webrtc-check.log"
  docker logs "$RTC_NAME" > "$OUT/webrtc.log" 2>&1 || true
  docker rm -f "$RTC_NAME" >/dev/null 2>&1 || true
  trap '' EXIT
elif [[ "${SMOKE_WEBRTC:-}" == required ]]; then  # ci.yml's legs: a lost artifact path must not pass as "skipped"
  echo "no $WEBRTC_APK: linux-build builds it (:webrtc:assembleDebug) and the testapp artifact carries it" >&2; exit 1
else
  echo "webrtc-check: skipped (no $WEBRTC_APK: gradlew :webrtc:assembleDebug builds it)"
fi
}

app_crashes_and_exits() {
# Uncaught exceptions crash the app as on a device (issue 104): FATAL EXCEPTION in the log with the stack, and the
# process ends with RuntimeInit's exit status 10. One escaping a coroutine on the main thread (viewModelScope.launch),
# and one thrown in the Application's attachBaseContext, before onCreate. Named containers, removed after each timed
# run and by the trap meanwhile: `limit` ends only the docker client if the handler hangs, and --rm acts only on exit.
CRASH_NAME=$NAME-crash
trap 'docker rm -f "$CRASH_NAME" >/dev/null 2>&1 || true' EXIT
crash_run() {  # crash_run LOG APKSIM_ARGS...: the exit status in $code
  local log="$1"; shift
  code=0
  limit 300 docker run --rm --name "$CRASH_NAME" --platform "$PLATFORM" -v "$OUT:/work" "$IMAGE" --headless "$@" app.apk \
    > "$OUT/$log" 2>&1 || code=$?
  docker rm -f "$CRASH_NAME" >/dev/null 2>&1 || true
}
crashed() {  # crashed LOG EXCEPTION_LINE: exit 10 with the device's FATAL EXCEPTION lines and the exception
  [[ "$code" == 10 ]] && grep -q 'E/AndroidRuntime: FATAL EXCEPTION: main' "$OUT/$1" \
    && grep -q 'Process: dev.apksim.composeapp, PID: ' "$OUT/$1" && grep -qF "$2" "$OUT/$1"
}
crash_run crash.log --activity .CrashActivity
echo "Uncaught coroutine exception: exit $code, $(grep -c 'FATAL EXCEPTION: main' "$OUT/crash.log" || true) FATAL EXCEPTION line(s)"
crashed crash.log 'java.lang.ArithmeticException: / by zero' \
  || { echo "an uncaught coroutine exception did not crash the app" >&2; tail -40 "$OUT/crash.log" >&2; exit 1; }
crash_run crash-attach.log --jvm -Ddev.apksim.testapp.crash_in_attach=true
echo "Exception in Application.attachBaseContext: exit $code"
crashed crash-attach.log 'thrown in attachBaseContext' \
  || { echo "an exception in attachBaseContext did not crash the app" >&2; tail -40 "$OUT/crash-attach.log" >&2; exit 1; }
# A crash over a library that did not load, whose own message guesses at another reason: the exit line ends with the real one.
crash_run crash-library.log --activity .CrashActivity --skip-library loaderfixture --jvm -Ddev.apksim.testapp.crash_kind=library
echo "Crash over a library that did not load: exit $code, $(grep '^\[apksim\] exit ' "$OUT/crash-library.log" || true)"
[[ "$code" == 10 ]] && grep -q '^\[apksim\] exit 10: .*); earlier, lib/.*/libloaderfixture.so is skipped (--skip-library)$' "$OUT/crash-library.log" \
  || { echo "the exit line does not say why the library did not load" >&2; tail -40 "$OUT/crash-library.log" >&2; exit 1; }
# Every way the app ends itself says so in one `[apksim] exit N: ...` line (issue 116: a process ended with status 0
# and nothing in the log). The test app's ExitActivity: finishAffinity() on the only activity names the call and
# exits 0; finish() then a start 200 ms later from a posted message lands, as a device's process lingers (that
# ExitActivity calls System.exit(3)); Runtime.halt(4); Process.killProcess(myPid()) ends the process (137).
exit_run() {  # exit_run KIND STATUS LINE [APKSIM_ARGS...]
  crash_run "exit-$1.log" --activity .ExitActivity --jvm "-Ddev.apksim.testapp.exit_kind=$1" "${@:4}"
  echo "ExitActivity $1: exit $code"
  [[ "$code" == "$2" ]] && grep -qF "[apksim] exit $2: $3" "$OUT/exit-$1.log" \
    || { echo "ExitActivity $1 did not exit $2 saying '$3'" >&2; tail -40 "$OUT/exit-$1.log" >&2; exit 1; }
}
exit_run affinity 0 'the last activity, dev.apksim.composeapp.ExitActivity, finished (Activity.finishAffinity() from dev.apksim.composeapp.ExitActivity'
exit_run handoff 3 'the app called System.exit(3) on thread'
exit_run halt 4 'the app called Runtime.halt(4) on thread'
# A failed copy for the text-selection lens used to crash on dismiss instead of reaching the app's exit.
exit_run magnifier 3 'the app called System.exit(3) on thread'
exit_run kill 137 'the app called Process.killProcess(myPid()) on thread'
# An app restarting its own process (issue 658, docs/restart.md): a start of its launcher activity just before the
# exit is named. With --no-relaunch-on-exit the exit stands, as it did before apksim launched such an app again.
exit_run restart 0 'the app called Runtime.exit(0) on thread' --no-relaunch-on-exit
grep -qF '[apksim] restart: the app started .MainActivity (NEW_TASK|CLEAR_TASK) ' "$OUT/exit-restart.log" \
  && grep -qF 'not launched again (--no-relaunch-on-exit)' "$OUT/exit-restart.log" \
  || { echo "ExitActivity restart: no restart line" >&2; tail -40 "$OUT/exit-restart.log" >&2; exit 1; }
exit_run restart-kill 137 'the app called Process.killProcess(myPid()) on thread' --no-relaunch-on-exit
grep -qF 'ms before Process.killProcess(myPid()), restarting its process' "$OUT/exit-restart-kill.log" \
  || { echo "ExitActivity restart-kill: no restart line" >&2; tail -40 "$OUT/exit-restart-kill.log" >&2; exit 1; }
# By default it is launched again, as a new process (here the JVM replaces itself: the same container). The test app's
# restart-once writes a file, restarts, and the launch after it, at the launcher activity whatever --activity said,
# finds the file (--fresh did not empty the slot again) and exits 7.
exit_run restart-once 7 'the app called System.exit(7) on thread' --fresh
grep -qF 'ms before Runtime.exit(0), restarting its process; launching it again' "$OUT/exit-restart-once.log" \
  && [[ "$(grep -c '^\[apksim\] exit ' "$OUT/exit-restart-once.log")" == 1 ]] \
  || { echo "ExitActivity restart-once: the app was not launched again" >&2; tail -40 "$OUT/exit-restart-once.log" >&2; exit 1; }
# The helper can arrive after the original start timed out. Its own pending launcher must still win.
exit_run phoenix 7 'the app called System.exit(7) on thread' --fresh
grep -qF '[apksim] restart: the app started .MainActivity ' "$OUT/exit-phoenix.log" \
  || { echo "ProcessPhoenix did not restart the launcher" >&2; tail -40 "$OUT/exit-phoenix.log" >&2; exit 1; }
# --timeout ends the run with 124, and an unresponsive main thread (the test app's apksim://anr screen) with 11 and
# every thread's stack, after --anr-timeout seconds (docs/exit-statuses.md; scripts/check-exit-statuses.sh on the Mac).
crash_run timeout.log --timeout 5
echo "--timeout 5: exit $code"
[[ "$code" == 124 ]] && grep -qF '[apksim] exit 124: --timeout 5 reached' "$OUT/timeout.log" \
  || { echo "--timeout did not end the run with 124" >&2; tail -40 "$OUT/timeout.log" >&2; exit 1; }
crash_run anr.log --activity .AnrActivity --anr-timeout 2
echo "A blocked main thread, --anr-timeout 2: exit $code"
[[ "$code" == 11 ]] && grep -q '^\[apksim\] exit 11: the main thread did not answer for [0-9]* ms' "$OUT/anr.log" \
  && grep -q 'dev.apksim.composeapp.AnrActivity' "$OUT/anr.log" \
  || { echo "a blocked main thread did not end with 11 and its stack" >&2; tail -40 "$OUT/anr.log" >&2; exit 1; }
# Neither a kill with no start nor a start that landed before the exit (handoff) is a restart.
for k in kill handoff; do
  if grep -qF '[apksim] restart:' "$OUT/exit-$k.log"; then
    echo "ExitActivity $k: a restart line for no restart" >&2
    exit 1
  fi
done
}

run_lanes "inspect::app_session_inspect" "windows::app_session_windows" "activities::app_session_activities" \
  "system::app_session_system" "devices::app_session_devices" "settle::app_session_settle" "adb::app_session_adb" \
  "aux::app_aux_containers" "camera::app_camera_and_webrtc" "crashes::app_crashes_and_exits"
fi  # app

if part minified; then
app_minified() {
# The UI inspection (app_session_inspect) on the test app's R8 build (`gradlew :app:assembleMinified`): Compose's classes
# are renamed there, so the tree must come from accessibility and say so, and nothing may fail.
MINIFIED="$(dirname "$APK")/../minified/app-minified.apk"
if [[ -f "$MINIFIED" ]]; then
  MIN_PORT=7409 MIN_NAME=$NAME-minified
  cp "$MINIFIED" "$OUT/app-minified.apk"
  # Its baseline profile, as the reader sees it (scripts/check-baseline-profile.sh has the other half, without an APK).
  docker run --rm --platform "$PLATFORM" -v "$OUT:/work" --entrypoint bash "$SHIPPED_IMAGE" -c '
    cd /opt/apksim/work && java -Xmx128m -Dapksim.cacheRoot=/tmp/cache \
      -cp "apksim.jar:$(ls runtime/lib/*.jar | tr "\n" ":")" dev.apksim.BaselineProfileCheck /work/app-minified.apk'
  trap 'docker logs "$MIN_NAME" > "$OUT/minified.log" 2>&1 || true; docker rm -f "$MIN_NAME" >/dev/null 2>&1 || true' EXIT
  docker run -d --name "$MIN_NAME" --platform "$PLATFORM" -p "127.0.0.1:$MIN_PORT:$MIN_PORT" -v "$OUT:/work" "$SHIPPED_IMAGE" \
    --control "$MIN_PORT" --control-bind 0.0.0.0 app-minified.apk >/dev/null
  wait_ping "$MIN_PORT" || { echo "minified instance never answered" >&2; exit 1; }
  python3 "$ROOT/scripts/drive.py" "$MIN_PORT" 'wait 3000' >/dev/null
  python3 "$ROOT/scripts/ui-inspect-check.py" "$MIN_PORT" --minified \
    || { docker logs "$MIN_NAME" > "$OUT/minified.log" 2>&1 || true; tail -30 "$OUT/minified.log" >&2; exit 1; }
  # Its first launch (the shipped image keeps no class cache) reads the build's baseline profile (AppClasses.queueProfile):
  # the profile the Android Gradle plugin writes for an R8 build is found, parsed and matched to its DEX file. (The
  # test app's has its libraries' rules alone, not its activity, so it does not steer the translation.)
  docker logs "$MIN_NAME" > "$OUT/minified.log" 2>&1 || true
  grep -q 'baseline profile: [1-9][0-9]* classes' "$OUT/minified.log" \
    || { echo "the minified build's baseline profile was not read (AppClasses.queueProfile)" >&2; tail -30 "$OUT/minified.log" >&2; exit 1; }
  python3 "$ROOT/scripts/drive.py" "$MIN_PORT" quit >/dev/null 2>&1 || true
  docker rm -f "$MIN_NAME" >/dev/null 2>&1 || true
  trap '' EXIT
elif [[ "${SMOKE_MINIFIED:-}" == required ]]; then  # CI: a lost artifact path must not pass as "skipped"
  echo "no $MINIFIED: ci.yml's minified job builds it (:app:assembleMinified)" >&2; exit 1
else
  echo "ui-inspect-check --minified: skipped (no $MINIFIED: gradlew :app:assembleMinified builds it)"
fi
}
run_lanes "minified::app_minified"
fi  # minified

if part wear; then
# A Wear Compose activity on a round watch: the crown, and ambient and back (testapks/wearapp, an app of its own).
wear="$ROOT/testapks/wearapp/build/outputs/apk/debug/wearapp-debug.apk"
if [[ -f "$wear" || "${SMOKE_WEAR:-}" == required ]]; then  # CI: a lost artifact path must not pass as "skipped"
  "$ROOT/scripts/wear-check.sh" "$wear" "$OUT/wear" "$IMAGE"
  if [[ -f "$ROOT/runtime/src/main/java/com/google/wear/services/ambient/AmbientManager.java" ]]; then
    WEAR_MODERN=1 "$ROOT/scripts/wear-check.sh" "$wear" "$OUT/wear-modern" "$IMAGE"
  fi
  "$ROOT/scripts/health-services-check.sh" "$wear" "$OUT/health-services" "$IMAGE"
else
  echo "wear-check: skipped (no $wear: ../composeapp/gradlew assembleDebug in testapks/wearapp builds it)"
fi
fi  # wear

if part timing; then
# Timing-sensitive checks, with nothing beside them, so that VelocityTracker, still-frame timing, drag determinism
# and the pictures a decoder draws in a second are never perturbed by another container's start.
app_timing() {
start_session timing 7434
# A frame rate cap (maxfps, as --max-fps): the Shader tab animates without end, and draws no faster than the cap.
# Counted from `stats` over a timed window, not `frames`: that leaves out intervals of 100 ms or more, and under
# Rosetta a CPU-drawn Shader frame can take that long.
cap=20
drive "maxfps $cap" 'tap 720 1690' 'wait 1500' >/dev/null
capped="$(python3 - "$ROOT/scripts/drive.py" "$PORT" "$cap" <<'EOF'
import re, subprocess, sys, time
drive, port, cap = sys.argv[1], sys.argv[2], int(sys.argv[3])
def frames():
    out = subprocess.run(["python3", drive, port, "stats"], capture_output=True, text=True).stdout
    return int(re.search(r"frames=(\d+)", out).group(1))
f0, t0 = frames(), time.monotonic()
time.sleep(4)
n, secs = frames() - f0, time.monotonic() - t0
print(f"{n} frames in {secs:.1f} s ({n / secs:.1f} fps)")
assert 0 < n <= cap * secs + 2, f"not capped at {cap} fps: {n} frames in {secs:.1f} s"
EOF
)" || { echo "$capped" >&2; exit 1; }
drive 'maxfps 120' 'tap 130 1690' 'wait 1000' >/dev/null
echo "Capped at $cap fps: $capped"
# Recorded video on Linux (issue 229, libavcodec behind MediaCodec): selftest on the H.264 fixture clip, the 1080p60
# H.264 clip of apksim://video drawing pictures without decode errors, and no HEVC decoder listed (the image is built
# with H.264 alone; for one built with VIDEO_DECODERS=h264,hevc set VIDEO_CHECK_ARGS=--hevc, which plays the Settings
# tab's HEVC clip instead). scripts/video-check.py. Without libvtdecoder.so the image lists no video decoders and this fails.
cp "$ROOT/testapks/media-fixture/clip.h264" "$ROOT/testapks/media-fixture/clip.h265" "$OUT/"
python3 "$ROOT/scripts/video-check.py" "$PORT" --clips /work ${VIDEO_CHECK_ARGS:-} | tee "$OUT/video-check.log"
drive 'tap 130 1690' 'wait 500' >/dev/null
# Touch moves and wheel events that queue up are merged at dispatch; downs, ups and typed text are not (issue 450).
python3 "$ROOT/scripts/input-merge-check.py" "$PORT"
# Back, keys and text sent before and after an `open` reach the screen they were sent to (issue 1178).
python3 "$ROOT/scripts/input-order-check.py" "$PORT"
# The stream is encoded at the size a tab says it shows it at, and back at full size (issue 499).
python3 "$ROOT/scripts/viewport-check.py" "$PORT"
# A timed swipe flings in proportion to its speed and a press held in place does not scroll (issue 346).
python3 "$ROOT/scripts/swipe-check.py" "$PORT"
# A drag (screenshot specs, the crawler) scrolls a framework list by the same distance every time.
python3 "$ROOT/scripts/drag-check.py" "$PORT"
# Still frames (docs/serve.md "Stream"): a settled screen once more as a PNG equal to `shot`, outside the H.264 chain.
python3 "$ROOT/scripts/still-frame-check.py" "$PORT" --shots /work "$OUT"
# Sensors run at the rate asked for (UI, 15 Hz, on the main looper; GAME, 50 Hz, on a HandlerThread while the screen is
# still), not a few events a second (a background looper's tick only runs when Host's idle sleep lets the clock reach it).
acc_n() {
  drive nodes | grep -oE 'text="Goldfish 3-axis Accelerometer \(type [0-9]+[^"]*"' | grep -oE 'n=[0-9]+' | head -1 | cut -d= -f2
}
drive 'open apksim://sensors' 'wait 2500' >/dev/null
n0="$(acc_n)"; drive 'wait 2000' >/dev/null; n1="$(acc_n)"
drive back 'wait 500' 'open apksim://sensors?rate=game&thread=bg' 'wait 1500' >/dev/null
b0="$(acc_n)"; drive 'wait 2000' >/dev/null; b1="$(acc_n)"
echo "Sensor rates: UI $((n1 - n0)) in 2 s (15 Hz: 30), GAME on a HandlerThread $((b1 - b0)) in 2 s (50 Hz: 100)"
(( n1 - n0 >= 24 && n1 - n0 <= 36 && b1 - b0 >= 85 && b1 - b0 <= 115 )) \
  || { echo "the sensors did not run at the rate asked" >&2; exit 1; }
# An AlphaAnimation of 300 ms ends after its 300 ms (issue 475; the rest of it is in the settle session).
out=$(drive back 'wait 500' 'open apksim://view-animations' 'wait 1500' 'tap-text Fade' 'settle 15000 150' 'nodes')
grep -q 'fade: ended after [3-6][0-9][0-9] ms' <<<"$out" \
  || { echo "an AlphaAnimation of 300 ms did not end after about 300 ms: $out" >&2; exit 1; }
drive back 'wait 500' >/dev/null
session_gaps
# An app's own default uncaught-exception handler gets a coroutine's crash and decides: this one keeps the app running
# (issue 104, the test app's apksim://crash?kind=handled). Last: the handler stays the app's for the rest of the run.
handled="$(drive 'open apksim://crash?kind=handled' 'wait 2500' nodes | grep -oE 'text="crash: handled by the app [^"]*"' || true)"
echo "Crash with the app's own handler: $handled"
[[ -n "$handled" ]] && drive ping | grep -q pong || { echo "the app's own uncaught-exception handler was not called" >&2; exit 1; }
drive quit >/dev/null || true
}
run_lanes "timing::app_timing"
fi  # timing

if part device; then
device_slot() {
  # A data slot's /sdcard and Settings values across launches, a container each, the app data on a shared volume.
  SLOTCHECK_PORT=7480 "$ROOT/scripts/slot-check.sh" "$APK" "$OUT/slot" "$IMAGE"
  # The pair's caches filled ahead (apksim --prepare) and the packs processes started together share, when the
  # androidTest APK was built beside the APK.
  local tests; tests="$(dirname "$APK")/../androidTest/debug/app-debug-androidTest.apk"
  if [[ -f "$tests" ]]; then
    mkdir -p "$OUT/fill" && cp "$APK" "$OUT/fill/app.apk" && cp "$tests" "$OUT/fill/test.apk"
    docker run --rm --init --platform "$PLATFORM" -v "$OUT/fill:/work" -v "$ROOT/scripts:/checks:ro" --entrypoint bash "$IMAGE" \
      /checks/class-cache-fill-check.sh /opt/apksim/work app.apk test.apk apksim
  elif [[ -n "${CI:-}" ]]; then echo "no androidTest APK at $tests for the class cache fill check" >&2; return 1
  else echo "class cache fill check skipped: no androidTest APK at $tests"
  fi
}
device_net_cache_crossapp() {
  # The app's network recorded against a fixture server, replayed without it, offline and slow (docs/network.md).
  NETCHECK_PORT=7470 "$ROOT/scripts/network-check.sh" "$APK" "$OUT/network" "$IMAGE"
  APKCACHECHECK_PORT=7490 "$ROOT/scripts/apk-cache-check.sh" "$APK" "$OUT/apk-cache" "$IMAGE"
  # Cross-app activities and services (docs/multi-app.md phases 3 and 4): the test app and the peer fixture, each in an
  # instance of its own, with crossapp-check.py as their system process: package visibility, a result across apps, a
  # refused activity, a pending result across a task switch that must arrive once; the peer's AIDL service bound and
  # called (a callback, 10,000 timed calls), unbound, and its death.
  PEER_APK="$(dirname "$APK")/../../../../../peer/build/outputs/apk/debug/peer-debug.apk"
  if [[ -f "$PEER_APK" ]]; then
    cp "$PEER_APK" "$OUT/peer.apk"
    docker run --rm --init --platform "$PLATFORM" -v "$OUT:/work" -v "$ROOT/scripts:/checks:ro" --entrypoint python3 "$IMAGE" \
      /checks/crossapp-check.py apksim app.apk peer.apk
  elif [[ -n "${CI:-}" ]]; then
    echo "ci-smoke: no peer fixture at $PEER_APK: CI builds it (:peer:assembleDebug)" >&2
    exit 1
  else
    echo "ci-smoke: no peer fixture at $PEER_APK (testapks/composeapp: ./gradlew :peer:assembleDebug); cross-app check skipped" >&2
  fi
}
device_standby_and_pressure() {
  # A pool of standbys: several apps launched together all launch warm, each in a JVM of its own (APKSIM_STANDBYS).
  # --init: a JVM a standby became is not the script's child, and only PID 1 can reap it.
  docker run --rm --init --platform "$PLATFORM" -v "$OUT:/work" -v "$ROOT/scripts:/checks:ro" --entrypoint bash "$IMAGE" \
    /checks/standby-pool-check.sh /opt/apksim/work app.apk apksim 3
  # Standby spawns at once (apksim serve's refills can overlap) leave exactly one standby, reachable.
  docker run --rm --init --platform "$PLATFORM" -v "$ROOT/scripts:/checks:ro" --entrypoint bash "$IMAGE" \
    /checks/standby-race-check.sh /opt/apksim/work apksim
  # No standby into memory already short: serve's spawn and a standby's own boot both look first, and both boot one
  # again once memory is back (a test level, not a filled container).
  docker run --rm --init --platform "$PLATFORM" -v "$OUT:/work" -v "$ROOT/scripts:/checks:ro" --entrypoint bash "$IMAGE" \
    /checks/standby-memory-check.sh /opt/apksim/work app.apk apksim
  # Memory pressure: none answered during a launch or for a level that was there before it, a rise afterwards answered.
  docker run --rm --init --platform "$PLATFORM" -v "$OUT:/work" -v "$ROOT/scripts:/checks:ro" --entrypoint bash "$IMAGE" \
    /checks/check-memory-pressure.sh app.apk apksim
}
run_lanes "slot::device_slot" "net-cache-crossapp::device_net_cache_crossapp" "standby-pressure::device_standby_and_pressure"
fi  # device

if part replay; then
replay_part() {  # docs/replay.md; the parts record for themselves, so they run side by side
  REPLAYCHECK_PORT="$2" python3 "$ROOT/scripts/replay-check.py" "$APK" "$OUT/replay-$1" --image "$IMAGE" --part "$1"
}
replay_lane_basic() { replay_part basic 7491; }  # and 7492
replay_lane_signin_scenes() {
  replay_part signin 7493
  # Scenes of linked instances sharing one backend, a phone with a watch, and a failing step caught (docs/scenes.md).
  "$ROOT/scripts/scene-check.sh" "$IMAGE" "$APK" "$OUT/scenes"
}
replay_lane_cov_crash_profile() {
  # Coverage of test runs (docs/coverage.md), when the androidTest APK was built beside the APK.
  TESTAPK="$(dirname "$APK")/../androidTest/debug/app-debug-androidTest.apk"
  if [[ -f "$TESTAPK" ]]; then
    mkdir -p "$OUT/cov"
    cp "$APK" "$OUT/cov/app.apk"
    cp "$TESTAPK" "$OUT/cov/test.apk"
    python3 "$ROOT/scripts/coverage-check.py" app.apk test.apk out --apksim "docker run --rm --platform $PLATFORM -v $OUT/cov:/work $IMAGE" --local "$OUT/cov"
  fi
  replay_part crash 7494
  # A Baseline Profile recorded from a run: its rules against the APK's DEX files, the start's end, restarts (docs/baseline-profile.md).
  PROFILECHECK_PORT=7498 python3 "$ROOT/scripts/baseline-profile-check.py" "$APK" "$OUT/profile" --image "$IMAGE"
}
replay_lane_journey_skin() {
  JOURNEYCHECK_PORT=7497 python3 "$ROOT/scripts/journey-check.py" "$APK" "$OUT/journey" --image "$IMAGE"  # docs/replay.md
  # A skin drawn around the screen (docs/skins.md "Drawing"): the cutout and rounded corners the app is told, shot --skin's
  # pixels, a rotation turning both, skin off and an unknown skin refused (the window's clicks are Mac only: --window there).
  python3 "$ROOT/scripts/skin-window-check.py" "$APK" --docker "$IMAGE" --out "$OUT/skin" --port 7510 | tee "$OUT/skin-check.log"
}
run_lanes "replay-basic::replay_lane_basic" "signin-scenes::replay_lane_signin_scenes" "cov-crash-profile::replay_lane_cov_crash_profile" \
  "journey-skin::replay_lane_journey_skin"
fi  # replay

if part bisect; then
bisect_snapshots() {
  BISECTCHECK_PORT=7496 python3 "$ROOT/scripts/bisect-rec-check.py" "$APK" "$OUT/bisect" --image "$IMAGE"  # docs/replay.md
  # Screenshot tests in the image (scripts/snapshot.py, docs/snapshots.md), on a small matrix: record goldens, run again
  # against them (the image must give the same pixels), then a spec whose home screen shows something else (one FAB tap)
  # must fail on exactly those captures. Reports in OUT/snapshots/*/report.html.
  SNAP="$OUT/snapshots"
  rm -rf "$SNAP" && mkdir -p "$SNAP"
  cp "$APK" "$SNAP/app.apk"
  cp "$ROOT/testapks/composeapp/snapshots/ci.json" "$SNAP/ci.json"
  python3 - "$SNAP/ci.json" "$SNAP/changed.json" <<'EOF'
import json, sys
spec = json.load(open(sys.argv[1]))
for s in spec["screens"]:
    if s["name"] == "home":
        s["steps"] = ["tap-text Add"]
json.dump(spec, open(sys.argv[2], "w"), indent=1)
EOF
  snapshot() {
    local result=0 log pass="$1"
    shift
    docker run --rm --platform "$PLATFORM" -v "$SNAP:/work" --entrypoint snapshot.py "$IMAGE" "$@" --out "$pass" --apk app.apk --goldens goldens || result=$?
    # Both workflows collect OUT/*.log. Keep the instance logs even when snapshot.py failed (#952).
    for log in "$SNAP/$pass/logs/"*.log; do
      [[ -f "$log" ]] && cp "$log" "$OUT/snapshot-$pass-${log##*/}"
    done
    return "$result"
  }
  snapshot record ci.json --update > "$SNAP/record.log" 2>&1 || { cat "$SNAP/record.log"; exit 1; }
  tail -2 "$SNAP/record.log" | head -1
  snapshot rerun ci.json > "$SNAP/rerun.log" 2>&1 || { cat "$SNAP/rerun.log"; echo "a rerun did not match its goldens" >&2; exit 1; }
  tail -2 "$SNAP/rerun.log" | head -1
  status=0
  snapshot changed changed.json > "$SNAP/changed.log" 2>&1 || status=$?
  python3 - "$SNAP/changed/results.json" "$status" <<'EOF'
import json, sys
results = json.load(open(sys.argv[1]))["results"]
assert sys.argv[2] == "1", f"a changed screen should exit 1, not {sys.argv[2]}"
home = [r for r in results if r["screen"] == "home"]
rest = [r for r in results if r["screen"] != "home"]
assert home and all(r["status"] == "mismatch" for r in home), \
    f"every home capture should be a mismatch: {[(r['combo'], r['status'], r['detail']) for r in home]}"
assert rest and all(r["status"] == "match" for r in rest), \
    f"every other capture should match: {[(r['screen'], r['combo'], r['status']) for r in rest if r['status'] != 'match']}"
print(f"changed screen caught: all {len(home)} home captures differ, all {len(rest)} others match")
EOF
  # The pull request report (scripts/visual-diff.py, docs/visual-diff.md) on both runs: the unchanged rerun reports nothing
  # and passes a threshold of 0; the deliberate change reports exactly the home captures and fails it.
  python3 "$ROOT/scripts/visual-diff.py" report "$SNAP/rerun" --out "$SNAP/vd-same" --fail-threshold 0 > "$SNAP/vd-same.log" \
    || { cat "$SNAP/vd-same.log"; echo "an unchanged run failed the visual-diff threshold" >&2; exit 1; }
  vd=0
  python3 "$ROOT/scripts/visual-diff.py" report "$SNAP/changed" --out "$SNAP/vd-changed" --fail-threshold 0 > "$SNAP/vd-changed.log" || vd=$?
  python3 - "$SNAP/vd-changed/summary.json" "$vd" "$SNAP/changed/results.json" <<'EOF'
import json, sys
s = json.load(open(sys.argv[1]))
home = sum(1 for r in json.load(open(sys.argv[3]))["results"] if r["screen"] == "home")
assert sys.argv[2] == "1", f"a changed screen should fail visual-diff's threshold, exit {sys.argv[2]}"
assert s["counts"]["regression"] == home and s["counts"]["missing"] == 0, s["counts"]
print(f"visual diff: {home} regressions reported, threshold failed as asked")
EOF
}
run_lanes "bisect-snap::bisect_snapshots"
fi  # bisect

if part crawl || part sweep || part evidence; then
CRAWL_TIMING_FLAG="$OUT/.crawl-timing-done"
rm -f "$CRAWL_TIMING_FLAG"
crawl_lane_main() {
  trap 'touch "$CRAWL_TIMING_FLAG"' EXIT
  # Automated exploration (scripts/crawl.py, docs/crawl.md) in the image, to depth 2: the tabs, Trips, SecondActivity and the dialogs found,
  # every path replayed and captured, a second walk giving the same graph (`crawl`), and a changed screen reported against
  # a base launch, the resilience sweep, a sign-in form (`sweep`).
  local which=all
  part sweep || which=walk
  part crawl || which=sweep
  python3 "$ROOT/scripts/crawl-check.py" --docker "$IMAGE" --apk "$APK" --out "$OUT/crawl" --quick --part "$which" \
    ${CRAWL_PARALLEL:+--parallel "$CRAWL_PARALLEL"} --signal-after-timing "$CRAWL_TIMING_FLAG" | tee "$OUT/crawl-check.log"
}
crawl_lane_evidence() {
  # Wait until crawl-check's timing-sensitive baseline/seeded walks (#1 and #8) finish so they run uncontended.
  part crawl && for _ in $(seq 1 600); do [[ -f "$CRAWL_TIMING_FLAG" ]] && break; sleep 0.5; done
  # From a recorded bug to pull request evidence (scripts/pr-evidence.py, docs/bug-to-pr.md), inside the image: a bug recorded
  # through --network-host, replayed on a base and a "fixed" launch, the one screen the change reaches walked against a map
  # of the base, and the Markdown with its pictures.
  python3 "$ROOT/scripts/pr-evidence-check.py" "$APK" "$OUT/pr-evidence" --image "$IMAGE" | tee "$OUT/pr-evidence-check.log"
}
CRAWL_LANES=()
if part crawl || part sweep; then CRAWL_LANES+=("crawl::crawl_lane_main"); fi
if part evidence; then CRAWL_LANES+=("evidence::crawl_lane_evidence"); fi
run_lanes "${CRAWL_LANES[@]}"
fi  # crawl, sweep, evidence

if part serve; then
(
# apksim serve: a token (any address but loopback needs one), only serve's port published, the test app listed.
SERVE_NAME=apksim-serve-smoke-$$ SERVE_PORT=7402
new_token
start_serve() {  # start_serve NAME PORT: a server with the options most checks need
  docker run -d --name "$1" --platform "$PLATFORM" -p "127.0.0.1:$2:8080" -v "$OUT:/work" "$IMAGE" \
    serve --bind 0.0.0.0 --token /work/serve.token --apps /work/app.apk --max-upload 64 \
    --allow-origin https://dash.example --device-size hd720=1280x720@1.5 >/dev/null
}
start_serve "$SERVE_NAME" "$SERVE_PORT"
trap 'dump_serve_container "$SERVE_NAME" serve 0; docker rm -f "$SERVE_NAME" >/dev/null 2>&1 || true' EXIT
wait_health "$SERVE_PORT" "$OUT/serve.token"
# The timing-sensitive drag-window and real-time audio checks, one after the other before the parallel lanes start: at the
# default --in-flight, during a drag the window covers the 200 ms link and the video never drops to a keyframe (docs/serve.md
# "Stream"), and under parallel load audio underruns can break Opus packet lateness (120 ms budget) and SINAD.
python3 "$ROOT/scripts/serve-check.py" "http://127.0.0.1:$SERVE_PORT" --token "$OUT/serve.token" --ack-delay 200 --window-only \
  --allow-origin https://dash.example | tee "$OUT/serve-check-window.log"
# The app's sound in a tab (docs/serve.md "Sound"): 16-bit PCM, unchanged, for a tab that does not ask for Opus; Opus
# packets for one that does (audiocodec=opus), decoded by the image's own libopus into the clip's tone (the test app's
# Settings tab), and the switch back to PCM a page whose decoder fails sends.
APP_ID=$(curl -sf -H "Authorization: Bearer $(cat "$OUT/serve.token")" "http://127.0.0.1:$SERVE_PORT/api/apps" | python3 -c 'import json, sys; print(json.load(sys.stdin)[0]["id"])')
python3 "$ROOT/scripts/serve-audio-check.py" "http://127.0.0.1:$SERVE_PORT" "$APP_ID" --token "$OUT/serve.token" --opus required \
  --decode-exec "docker exec -i $SERVE_NAME" | tee "$OUT/serve-audio-check.log"
serve_lane_session() {
  python3 "$ROOT/scripts/serve-check.py" "http://127.0.0.1:$SERVE_PORT" --token "$OUT/serve.token" --max-upload-mb 64 \
    --allow-origin https://dash.example --device-size hd720=1280x720@1.5 --h264 required --vp9 required | tee "$OUT/serve-check.log"
}
serve_lane_page() {  # what else a page does, on a server of its own: compare-check.py waits for one with no session left
  SERVE_NAME=apksim-serve-page-$$ SERVE_PORT=7406
  trap 'dump_serve_container "$SERVE_NAME" serve-page 0; docker rm -f "$SERVE_NAME" >/dev/null 2>&1 || true' EXIT
  start_serve "$SERVE_NAME" "$SERVE_PORT"
  wait_health "$SERVE_PORT" "$OUT/serve.token"
  python3 "$ROOT/scripts/serve-check.py" "http://127.0.0.1:$SERVE_PORT" --token "$OUT/serve.token" --allow-origin https://dash.example \
    --rejoin-only | tee "$OUT/serve-check-rejoin.log"
  # An app that restarts its own process comes back for the same tab (docs/restart.md).
  python3 "$ROOT/scripts/restart-check.py" --serve-url "http://127.0.0.1:$SERVE_PORT" --token "$OUT/serve.token" | tee "$OUT/restart-check.log"
  # Issue 336: a web link the app opens (a browser sign-in) reaches the tab, and its final address comes back as `open URL`.
  python3 "$ROOT/scripts/serve-link-check.py" "http://127.0.0.1:$SERVE_PORT" --token "$OUT/serve.token" | tee "$OUT/serve-link-check.log"
  # Issue 397: a tab's `shell` message: am start, am broadcast and settings in its own session, everything else refused.
  python3 "$ROOT/scripts/tabshell-check.py" "http://127.0.0.1:$SERVE_PORT" --token "$OUT/serve.token" | tee "$OUT/tabshell-check.log"
  # Issue 307: a --broadcast launch option is validated on serve's own JVM (no framework classes there): accepted, and a bad one is a 400.
  tok="$(cat "$OUT/serve.token")"
  code=$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $tok" -H 'content-type: application/json' \
    -d '{"url":"http://127.0.0.1:9/b.apk","name":"b.apk","options":["--broadcast","com.example.ACTION;ez:flag=true"]}' "http://127.0.0.1:$SERVE_PORT/api/apps")
  [ "$code" = 200 ] || { echo "serve: --broadcast option answered $code, wanted 200" >&2; exit 1; }
  code=$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $tok" -H 'content-type: application/json' \
    -d '{"url":"http://127.0.0.1:9/b.apk","name":"b.apk","options":["--broadcast","com.example.ACTION;ez:flag=maybe"]}' "http://127.0.0.1:$SERVE_PORT/api/apps")
  [ "$code" = 400 ] || { echo "serve: bad --broadcast option answered $code, wanted 400" >&2; exit 1; }
  # Issue 422: 64 broadcasts are accepted, 65 refused.
  for want in 64:200 65:400; do
    opts=$(python3 -c "import json,sys; print(json.dumps({'url':'http://127.0.0.1:9/b%s.apk' % sys.argv[1],'name':'b.apk','options':[x for i in range(int(sys.argv[1])) for x in ('--broadcast','com.example.ACTION;ei:n=%d' % i)]}))" "${want%%:*}")
    code=$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $tok" -H 'content-type: application/json' -d "$opts" "http://127.0.0.1:$SERVE_PORT/api/apps")
    [ "$code" = "${want##*:}" ] || { echo "serve: ${want%%:*} --broadcast options answered $code, wanted ${want##*:}" >&2; exit 1; }
  done
  # Issue 393: --sysfs is a launch option a page may carry (a plain /sys path, a short value), others are a 400.
  for spec in '/sys/a/b=1:200' '/etc/x=1:400' '/sys/a/../b=1:400' '/sys/a/..=1:400'; do
    code=$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $tok" -H 'content-type: application/json' \
      -d "{\"url\":\"http://127.0.0.1:9/b.apk\",\"name\":\"b.apk\",\"options\":[\"--sysfs\",\"${spec%:*}\"]}" "http://127.0.0.1:$SERVE_PORT/api/apps")
    [ "$code" = "${spec##*:}" ] || { echo "serve: --sysfs ${spec%:*} answered $code, wanted ${spec##*:}" >&2; exit 1; }
  done
  # Compare mode and PR previews (docs/pr-preview.md): two mirrored sessions, a build added with a time to live, pr-preview.py.
  python3 "$ROOT/scripts/compare-check.py" "http://127.0.0.1:$SERVE_PORT" --token "$OUT/serve.token" --apk "$OUT/app.apk" | tee "$OUT/compare-check.log"
  # This server runs without --allow-rec and --inspect-network: the tab's rec and inspect commands are refused (the rest of that check needs both).
  python3 "$ROOT/scripts/inspector-check.py" "http://127.0.0.1:$SERVE_PORT" --token "$OUT/serve.token" | tee "$OUT/inspector-check.log"
  python3 "$ROOT/scripts/share-check.py" "http://127.0.0.1:$SERVE_PORT" --token "$OUT/serve.token" --off | tee "$OUT/share-check-off.log"
}
serve_lane_slow() {
  # A slow link's window: acks and pongs held 200 ms against a second serve with a cap of 4 (the check looks at the
  # stats' window right after its drag: it must be above 2 and within the cap).
  SERVE2_NAME=apksim-serve-slow-$$ SERVE2_PORT=7403
  trap 'dump_serve_container "$SERVE2_NAME" serve-slow 0; docker rm -f "$SERVE2_NAME" >/dev/null 2>&1 || true' EXIT
  # It also hands out a fixture skin (--skins, docs/serve.md "Skins"): /api/skins and its images, checked below.
  rm -rf "$OUT/skins" && python3 "$ROOT/scripts/serve-skin-check.py" --write-fixture "$OUT/skins"
  docker run -d --name "$SERVE2_NAME" --platform "$PLATFORM" -p "127.0.0.1:$SERVE2_PORT:8080" \
    -v "$OUT:/work" -v "$ROOT/scripts:/checks:ro" "$IMAGE" \
    serve --bind 0.0.0.0 --token /work/serve.token --apps /work/app.apk --in-flight 4 --skins /work/skins --allow-rec >/dev/null
  wait_health "$SERVE2_PORT" "$OUT/serve.token"
  python3 "$ROOT/scripts/serve-skin-check.py" --api "http://127.0.0.1:$SERVE2_PORT" --token "$OUT/serve.token" | tee "$OUT/serve-skin-check.log"
  # Run beside serve so the check can write rejected recording fixtures and verify slot and replay cleanup.
  # Reach the server without --allow-rec on the same Docker bridge.
  SERVE_IP=$(docker inspect -f '{{(index .NetworkSettings.Networks "bridge").IPAddress}}' "$SERVE_NAME")
  docker exec "$SERVE2_NAME" python3 /checks/takeover-check.py http://127.0.0.1:8080 --token /work/serve.token \
    --state /opt/apksim/work --disabled-url "http://$SERVE_IP:8080" | tee "$OUT/takeover-check.log"
  python3 "$ROOT/scripts/serve-check.py" "http://127.0.0.1:$SERVE2_PORT" --token "$OUT/serve.token" --ack-delay 200 --in-flight 4 \
    | tee "$OUT/serve-check-slow.log"
}
serve_lane_kept() {
  SERVE3_NAME=apksim-serve-kept-$$ SERVE3_PORT=7404
  trap 'dump_serve_container "$SERVE3_NAME" serve-kept 0; docker rm -f "$SERVE3_NAME" >/dev/null 2>&1 || true' EXIT
  # Kept sessions (issue 221): a third serve that keeps them; the check reads the running app's slot inside the container.
  docker run -d --name "$SERVE3_NAME" --platform "$PLATFORM" -p "127.0.0.1:$SERVE3_PORT:8080" -v "$OUT:/work" "$IMAGE" \
    serve --bind 0.0.0.0 --token /work/serve.token --apps /work/app.apk --max 3 --keep-max 10 --allow-share --max-viewers 44 --inspect-network --allow-logcat >/dev/null
  wait_health "$SERVE3_PORT" "$OUT/serve.token"
  python3 "$ROOT/scripts/kept-check.py" "http://127.0.0.1:$SERVE3_PORT" --token "$OUT/serve.token" --state /opt/apksim/work \
    --exec "docker exec $SERVE3_NAME" | tee "$OUT/kept-check.log"
  # An app's restart keeps the inspector's rules and logcat (issue 710): this server runs with both.
  python3 "$ROOT/scripts/restart-check.py" --serve-url "http://127.0.0.1:$SERVE3_PORT" --token "$OUT/serve.token" --inspect | tee "$OUT/restart-check-inspect.log"
}
serve_lane_standby() {
  SERVE4_NAME=apksim-serve-max1-$$ SERVE4_PORT=7405
  trap 'dump_serve_container "$SERVE4_NAME" serve-max1 1; docker rm -f "$SERVE4_NAME" >/dev/null 2>&1 || true' EXIT
  python3 "$ROOT/scripts/trace-viewer-check.py" --csp-only
  # The warm-launch standby (on by default) against --max: none while the only session allowed runs, one once it ends.
  docker run -d --name "$SERVE4_NAME" --platform "$PLATFORM" -p "127.0.0.1:$SERVE4_PORT:8080" -v "$OUT:/work" "$IMAGE" \
    serve --bind 0.0.0.0 --token /work/serve.token --apps /work/app.apk --max 1 --warm off >/dev/null
  wait_health "$SERVE4_PORT" "$OUT/serve.token"
  python3 "$ROOT/scripts/serve-standby-check.py" "http://127.0.0.1:$SERVE4_PORT" --token "$OUT/serve.token" \
    --exec "docker exec $SERVE4_NAME" | tee "$OUT/serve-standby-check.log"
  dump_serve_container "$SERVE4_NAME" serve-max1 1
  docker rm -f "$SERVE4_NAME" >/dev/null 2>&1 || true
  # A read-only cache folder: one line naming the mount to use instead, exit 2, at once (a warm launch once hung on it).
  mkdir -p "$OUT/rocache"
  set +e
  ro_out="$(limit 120 docker run --rm --platform "$PLATFORM" -v "$OUT:/work" -v "$OUT/rocache:/opt/apksim/work/cache:ro" "$IMAGE" \
    --headless --exit-after-first-frame app.apk 2>&1)"
  ro_code=$?
  set -e
  [[ "$ro_code" == 2 && "$ro_out" == *"is not writable"*"classes:ro"* ]] \
    || { echo "serve: a read-only work/cache: exit $ro_code, wanted 2 and the message; output:" >&2; echo "$ro_out" | tail -20 >&2; exit 1; }
  # The same launch taken by a standby (the hang was a warm one: the standby's warm-up leaves a non-daemon thread, so a
  # launch that threw stayed up with its client waiting). --init: the JVM a standby became is not bash's child.
  set +e
  ro_out="$(limit 180 docker run --rm --init --platform "$PLATFORM" -v "$OUT:/work" -v "$OUT/rocache:/opt/apksim/work/cache:ro" \
    -e APKSIM_STANDBY=1 --entrypoint bash "$IMAGE" -c 'apksim --spawn-standby "" 1
      for _ in $(seq 1 240); do ls /tmp/apksim-standby-*.sock >/dev/null 2>&1 && break; sleep 0.5; done
      exec apksim --headless --exit-after-first-frame app.apk' 2>&1)"
  ro_code=$?
  set -e
  [[ "$ro_code" == 2 && "$ro_out" == *"handoff"*"is not writable"*"classes:ro"* ]] \
    || { echo "serve: a read-only work/cache, warm: exit $ro_code, wanted 2 after a hand-off and the message; output:" >&2; echo "$ro_out" | tail -20 >&2; exit 1; }
}
run_lanes "serve-session::serve_lane_session" "serve-page::serve_lane_page" "serve-slow::serve_lane_slow" "serve-kept::serve_lane_kept" \
  "serve-standby::serve_lane_standby"
)
fi  # serve

if part share; then
(
# Shared sessions: a session's view-only link, its rules, and 40 viewers at once (the limit is 44: one more is refused).
# Not in a lane: it counts the frames of the test app's shader, drawn on the CPU (7 a second alone, 1 beside `serve`'s).
SHARE_NAME=apksim-serve-share-$$ SHARE_PORT=7408
new_token
docker run -d --name "$SHARE_NAME" --platform "$PLATFORM" -p "127.0.0.1:$SHARE_PORT:8080" -v "$OUT:/work" "$IMAGE" \
  serve --bind 0.0.0.0 --token /work/serve.token --apps /work/app.apk --max 1 --allow-share --max-viewers 44 >/dev/null
trap 'dump_serve_container "$SHARE_NAME" serve-share 0; docker rm -f "$SHARE_NAME" >/dev/null 2>&1 || true' EXIT
wait_health "$SHARE_PORT" "$OUT/serve.token"
python3 "$ROOT/scripts/share-check.py" "http://127.0.0.1:$SHARE_PORT" --token "$OUT/serve.token" --swarm python \
  --viewers 40 --seconds 6 --server-max 44 | tee "$OUT/share-check.log"
)
fi  # share
echo "smoke test passed (parts: ${SMOKE_PARTS:-all})"
