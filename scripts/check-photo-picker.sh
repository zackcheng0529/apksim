#!/bin/bash
# The photo picker of a headless instance (dev.apksim.PhotoPicker) and the adb shell commands a test rig uses around
# it, with the test app's apksim://pick-photo screen: pictures pushed to /sdcard/Pictures are tiles described "Photo
# taken on DATE", newest first, beside the picker's note and its Dismiss button; a tap on a tile (found in `uiautomator
# dump`, as a test tool finds it) answers the app with that picture; Back cancels; with no picture on the device the
# picker waits for `pick` as before. Then the clean-up a rig does: `rm -f` with a file name pattern, and `content
# query` / `content delete --where` on MediaStore; and what a test tool sends when it opens an app (`appops set`).
#   scripts/check-photo-picker.sh [APK]     needs adb on the PATH or in $ANDROID_HOME/platform-tools; skipped without
set -uo pipefail
cd "$(dirname "$0")/.."
APK="${1:-testapks/composeapp/app/build/outputs/apk/debug/app-debug.apk}"
ADB="$(command -v adb || true)"
[[ -n "$ADB" ]] || ADB="${ANDROID_HOME:-/nonexistent}/platform-tools/adb"
[[ -x "$ADB" ]] || { echo "check-photo-picker: no adb, skipped"; exit 0; }
T="$(cd "$(mktemp -d)" && pwd -P)"
free_port() { python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])'; }
PORT=$(free_port); ADB_PORT=$(free_port); ADB_SERVER=$(free_port)
export ANDROID_ADB_SERVER_PORT=$ADB_SERVER  # a server of this check's own: a developer's devices stay as they are
export ADB_MDNS=0  # no device discovery: a server that looks for devices on the network was seen to end and start again mid-check
S="localhost:$ADB_PORT"
drive() { python3 scripts/drive.py "$PORT" "$@"; }
trap 'APKSIM_DRIVE_TRIES=1 drive quit >/dev/null 2>&1; "$ADB" kill-server >/dev/null 2>&1; rm -rf "$T"' EXIT
fails=0
check() { if [[ "$2" == *"$3"* ]]; then echo "ok   $1"; else echo "FAIL $1: wanted '$3' in: ${2:0:600}"; fails=1; fi; }
checknot() { if [[ "$2" != *"$3"* ]]; then echo "ok   $1"; else echo "FAIL $1: did not want '$3' in: ${2:0:600}"; fails=1; fi; }

# Two pictures of different sizes, so the one that comes back is known by its size.
python3 - "$T" <<'PY'
import struct, sys, zlib
def png(path, side, rgb):
    row = b"\0" + bytes(rgb) * side
    chunk = lambda kind, data: struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    open(path, "wb").write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", side, side, 8, 2, 0, 0, 0))
                           + chunk(b"IDAT", zlib.compress(row * side, 0)) + chunk(b"IEND", b""))
png(sys.argv[1] + "/older.png", 40, (200, 30, 30))
png(sys.argv[1] + "/newer.png", 80, (30, 30, 200))
PY
NEWER=$(wc -c < "$T/newer.png" | tr -d ' ')
NEWER_SHA=$(shasum -a 256 "$T/newer.png" | cut -d' ' -f1)

APKSIM_HOME="$T/state" APKSIM_STANDBY=0 ./apksim --headless --control "$PORT" --adb "$ADB_PORT" "$APK" > "$T/log.txt" 2>&1 &
for _ in $(seq 1 240); do APKSIM_DRIVE_TRIES=1 drive ping 2>/dev/null | grep -q pong && break; sleep 0.25; done
online() {
  for _ in $(seq 1 40); do
    "$ADB" connect "$S" >> "$T/adb.txt" 2>&1
    [[ "$("$ADB" -s "$S" get-state 2>/dev/null)" == device ]] && return
    sleep 0.5
  done
}
online
# (adb's server now and then drops a TCP device between two commands and takes it back: asked once more then.)
sh() {
  local out
  out="$("$ADB" -s "$S" shell "$@" 2>&1)"
  if [[ "$out" == *"device '$S' not found"* || "$out" == *"device offline"* ]]; then online; out="$("$ADB" -s "$S" shell "$@" 2>&1)"; fi
  printf '%s\n' "$out"
}

# No picture on the device: no picker screen, and `pick cancel` answers as before.
out="$(drive 'open apksim://pick-photo' 'wait 1500' nodes)"
checknot "with no picture on the device there is no picker screen" "$out" "Photo taken on"
out="$(drive 'pick cancel' 'wait 800' nodes)"
check "and pick cancel answers the app" "$out" "photo: cancelled"
drive back 'wait 500' >/dev/null

online; "$ADB" -s "$S" push "$T/older.png" /sdcard/Pictures/check-older.png >/dev/null 2>&1
sleep 1.1
online; "$ADB" -s "$S" push "$T/newer.png" /sdcard/Pictures/check-newer.png >/dev/null 2>&1
sh touch /sdcard/Pictures/check-newer.png >/dev/null
out="$(sh "content query --uri content://media/external/images/media --projection _display_name --where \"_display_name LIKE 'check-%.png'\"")"
check "content query lists a pushed picture" "$out" "_display_name=check-newer.png"

out="$(drive 'open apksim://pick-photo' 'wait 1500' nodes)"
check "the picker shows the device's pictures" "$out" "Photo taken on"
check "and the picker's note with its Dismiss button" "$out" "Dismiss"
check "the log says how to answer" "$(cat "$T/log.txt")" "file picker waiting (image/*): tap a photo"
# The first tile in the tree a test tool reads, tapped where it is.
sh uiautomator dump /sdcard/check-dump.xml >/dev/null
online
at="$("$ADB" -s "$S" exec-out cat /sdcard/check-dump.xml | python3 -c '
import re, sys
tiles = re.findall(r"content-desc=\"Photo taken on[^\"]*\"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", sys.stdin.read())
print(len(tiles), *( [(int(tiles[0][0]) + int(tiles[0][2])) // 2, (int(tiles[0][1]) + int(tiles[0][3])) // 2] if tiles else [] ))')"
check "uiautomator dump has both pictures as tiles" "$at" "2 "
read -r _ x y <<< "$at"
sh input tap "${x:-0}" "${y:-0}" >/dev/null
out="$(drive 'wait 1500' nodes)"
check "a tap on the first tile picks the newest picture, byte for byte" "$out" "photo: $NEWER bytes, sha256 $NEWER_SHA"
checknot "and the picker is gone" "$out" "Photo taken on"
drive back 'wait 500' >/dev/null

out="$(drive 'open apksim://pick-photo' 'wait 1500' back 'wait 1000' nodes)"
check "Back in the picker cancels" "$out" "photo: cancelled"
drive back 'wait 500' >/dev/null

sh "rm -f /sdcard/Pictures/check-old*.png /sdcard/Pictures/none-*.png" >/dev/null
out="$(sh ls /sdcard/Pictures)"
checknot "rm with a file name pattern removes what matches" "$out" "check-older.png"
check "and leaves the rest" "$out" "check-newer.png"
sh "content delete --uri content://media/external/images/media --where \"_display_name LIKE 'check-%.png'\"" >/dev/null
out="$(sh ls /sdcard/Pictures)"
checknot "content delete --where removes the picture" "$out" "check-newer.png"
out="$(sh "content query --uri content://media/external/images/media --where \"_display_name LIKE 'check-%.png'\"")"
check "and content query finds none" "$out" "No result found."
out="$(sh "echo 'quoted-*' /sdcard/Pic*/check")"
check "a quoted pattern and one above the last part stay as written" "$out" "quoted-* /sdcard/Pic*/check"


# What a test tool sends as it opens an app with permissions set up, and must not fail on.
PK="$(sh pm list packages -3 | head -1 | tr -d '\r' | sed 's/^package://')"
out="$(sh "appops set $PK POST_NOTIFICATION allow && appops set --user 0 $PK CAMERA deny && appops get $PK CAMERA")"
check "appops set is taken and read back" "$out" "CAMERA: deny"
out="$(sh "appops set no.such.app CAMERA allow || echo refused")"
check "appops for another package is refused" "$out" "refused"
out="$(sh "pm clear-permission-flags $PK android.permission.CAMERA user-set user-fixed && wm dismiss-keyguard && cat /proc/uptime")"
check "pm clear-permission-flags, wm dismiss-keyguard and /proc/uptime answer" "$out" " 0.00"

[[ $fails == 0 ]] && echo "check-photo-picker: all ok" || { echo "check-photo-picker: FAILED"; tail -20 "$T/log.txt"; tail -5 "$T/adb.txt"; exit 1; }
