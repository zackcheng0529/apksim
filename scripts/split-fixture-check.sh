#!/bin/bash
# Checks that an app delivered as splits runs as one app (testapks/split-fixture: a base APK whose German string,
# xhdpi value, native library and feature class are each only in a split). The committed .apks archive (bundletool's
# layout) is repacked with a bundletool table of contents of several variants, as an .xapk (APKPure's: the APKs at the top with a manifest.json), an .apkm (APKMirror's:
# base.apk and split_*.apk with an info.json) and a folder of APKs, and each is launched headless, --locale de-DE on
# the phone (xhdpi), to its first frame: a split not seen fails the fixture (exit 10). The base APK alone must fail,
# so the check cannot pass without the splits. With adb on the PATH (not in the image), `adb install-multiple` of the
# running set succeeds and another build of it replaces it. docs/internals/translator-and-caches.md "Split APKs".
#   scripts/split-fixture-check.sh                     the Mac (a built checkout)
#   APKSIM="docker run ... -v DIR:/work IMAGE" OUTDIR=DIR scripts/split-fixture-check.sh   the Linux image
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/testapks/split-fixture/split-fixture.apks"
OUT="${OUTDIR:-$(mktemp -d)}"
[[ -n "${OUTDIR:-}" ]] || trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT/split-unpacked" "$OUT/split-dir"
python3 - "$SRC" "$OUT" <<'PY'
import json, os, sys, zipfile
src, out = sys.argv[1], sys.argv[2]
z = zipfile.ZipFile(src)
apks = {os.path.basename(n): z.read(n) for n in z.namelist() if n.endswith(".apk")}
names = {"base-master.apk": "base", "feature-master.apk": "feature"}
def split_name(f):
    return names.get(f) or "config." + f[len("base-"):-len(".apk")]
with open(os.path.join(out, "split-fixture.apks"), "wb") as f:
    f.write(open(src, "rb").read())
with zipfile.ZipFile(os.path.join(out, "split-fixture.xapk"), "w", zipfile.ZIP_DEFLATED) as x:
    x.writestr("manifest.json", json.dumps({"package_name": "dev.apksim.splitfixture", "xapk_version": 2,
        "split_apks": [{"file": ("dev.apksim.splitfixture.apk" if split_name(f) == "base" else split_name(f) + ".apk"),
                        "id": split_name(f)} for f in sorted(apks)]}))
    for f, b in sorted(apks.items()):
        x.writestr("dev.apksim.splitfixture.apk" if split_name(f) == "base" else split_name(f) + ".apk", b)
with zipfile.ZipFile(os.path.join(out, "split-fixture.apkm"), "w", zipfile.ZIP_DEFLATED) as x:
    x.writestr("info.json", json.dumps({"pname": "dev.apksim.splitfixture", "apks": [split_name(f) for f in sorted(apks)]}))
    for f, b in sorted(apks.items()):
        x.writestr("base.apk" if split_name(f) == "base" else "split_" + split_name(f) + ".apk", b)
# bundletool's table of contents (toc.pb, a BuildApksResult) with variants: a standalone one (min SDK 21), the base
# alone (26), the whole set (29) and one for a later Android (40). The set must be the 29 variant's: the highest minimum
# not above 36. A reader that fails takes every APK, and refuses three bases.
def varint(n):
    o = b""
    while True:
        o += bytes([(n & 0x7f) | (0x80 if n > 0x7f else 0)])
        n >>= 7
        if not n: return o
def field(num, payload):
    return varint(num << 3 | 2) + varint(len(payload)) + payload
def variant(min_sdk, splits, standalone=()):
    targeting = field(1, field(1, field(1, field(1, varint(1 << 3) + varint(min_sdk)))))
    descs = b"".join(field(2, field(2, p.encode()) + field(3, field(1, n.encode()))) for p, n in splits)
    descs += b"".join(field(2, field(2, p.encode()) + field(4, b"")) for p in standalone)
    return field(1, targeting + field(2, field(1, field(1, b"base")) + descs))
whole = [("splits/" + f, split_name(f)) for f in sorted(apks)]
toc = (variant(21, [], ["standalones/standalone.apk"]) + variant(26, [("splits/alone-master.apk", "base")])
       + variant(29, whole) + variant(40, [("splits/later-master.apk", "base")]))
with zipfile.ZipFile(os.path.join(out, "split-fixture-toc.apks"), "w", zipfile.ZIP_DEFLATED) as x:
    x.writestr("toc.pb", toc)
    for f, b in sorted(apks.items()):
        x.writestr("splits/" + f, b)
    for other in ("standalones/standalone.apk", "splits/alone-master.apk", "splits/later-master.apk"):
        x.writestr(other, apks["base-master.apk"])
for f, b in apks.items():
    open(os.path.join(out, "split-dir", "base.apk" if split_name(f) == "base" else "split_" + split_name(f) + ".apk"), "wb").write(b)
    open(os.path.join(out, "split-unpacked", f), "wb").write(b)
PY
fail=0
show_failure() {  # LOG: the fixture's own lines, then the crash with its first stack lines and causes, else the tail
  grep -m 5 -E "splitfixture: |\[apksim\] (split|archive)" "$1" || true
  if grep -q -E "FATAL EXCEPTION|^Exception in thread|^[A-Za-z0-9_.$]+(Exception|Error)(: |$)" "$1"; then
    awk '/FATAL EXCEPTION|^Exception in thread|^[A-Za-z0-9_.$]+(Exception|Error)(: |$)/ && !n { n = 1 }
         n && (/^[[:space:]]+at / ? at++ < 12 : 1) { print; if (++lines >= 40) exit }
         n && /^Caused by/ { at = 0 }' "$1"
  else
    tail -8 "$1"
  fi
}
launch() {  # NAME TARGET (relative to OUT): the exit status, the log in OUT/NAME.log
  local code=0
  if [[ -n "${APKSIM:-}" ]]; then
    APKSIM_LOGCAT=1 $APKSIM --exit-after-first-frame --locale de-DE "$2" > "$OUT/$1.log" 2>&1 || code=$?
  else
    APKSIM_LOGCAT=1 "$ROOT/apksim" --headless --exit-after-first-frame --locale de-DE "$OUT/$2" > "$OUT/$1.log" 2>&1 || code=$?
  fi
  return $code
}
for t in split-fixture.apks split-fixture-toc.apks split-fixture.xapk split-fixture.apkm split-dir; do
  code=0; launch "$t" "$t" || code=$?
  if [[ "$code" == 0 ]] && grep -q "splitfixture: ok" "$OUT/$t.log"; then
    echo "ok   $t: $(grep -o 'splitfixture: ok.*' "$OUT/$t.log" | head -1)"
  else
    echo "FAIL $t did not run as one app (exit $code):"
    show_failure "$OUT/$t.log"
    fail=1
  fi
done
code=0; launch base-only split-unpacked/base-master.apk || code=$?
if [[ "$code" == 0 ]]; then
  echo "FAIL the base APK alone reached its first frame: the fixture does not need its splits"; fail=1
elif ! grep -q -E "UnsatisfiedLinkError|splitfixture:" "$OUT/base-only.log"; then
  echo "FAIL the base APK alone failed (exit $code) for another reason than its missing splits:"; tail -5 "$OUT/base-only.log"; fail=1
else
  echo "ok   the base APK alone fails (exit $code), as it must without its splits"
fi
if [[ -z "${APKSIM:-}" ]] && command -v adb > /dev/null; then
  port=$((7700 + RANDOM % 200)); ctl=$((port + 200))
  "$ROOT/apksim" --headless --locale de-DE --adb "$port" --control "$ctl" "$OUT/split-dir" > "$OUT/adb.log" 2>&1 &
  pid=$!
  up=""
  for _ in $(seq 1 60); do
    if python3 "$ROOT/scripts/drive.py" "$ctl" settle > /dev/null 2>&1; then up=1; break; fi
    sleep 0.5
  done
  if [[ -z "$up" ]]; then
    echo "FAIL the set did not start with --adb"; tail -5 "$OUT/adb.log"; fail=1
  else
    adb connect "localhost:$port" > /dev/null || true
    U="$OUT/split-unpacked"
    same="$(adb -s "localhost:$port" install-multiple "$U/base-master.apk" "$U/base-de.apk" "$U/base-xhdpi.apk" "$U/base-arm64_v8a.apk" "$U/base-x86_64.apk" "$U/feature-master.apk" 2>&1 || true)"
    paths="$(adb -s "localhost:$port" shell pm path dev.apksim.splitfixture 2>&1 | tr -d '\r' | wc -l | tr -d ' ')"
    # A build tool writes the next base over the one this instance was launched from: a split alone does not install it.
    cp "$OUT/split-dir/base.apk" "$OUT/next.apk"
    python3 -c 'import sys, zipfile; zipfile.ZipFile(sys.argv[1], "a").writestr("next", "1")' "$OUT/next.apk"
    mv "$OUT/next.apk" "$OUT/split-dir/base.apk"
    cp "$U/base-de.apk" "$OUT/next-de.apk"
    python3 -c 'import sys, zipfile; zipfile.ZipFile(sys.argv[1], "a").writestr("next", "1")' "$OUT/next-de.apk"
    stale="$(adb -s "localhost:$port" install-multiple -p dev.apksim.splitfixture "$OUT/next-de.apk" 2>&1 || true)"
    # Another build: the German split changed. The instance restarts with it (issue 1143).
    cp "$U/base-de.apk" "$OUT/other-de.apk"
    python3 -c 'import sys, zipfile; zipfile.ZipFile(sys.argv[1], "a").writestr("other", "1")' "$OUT/other-de.apk"
    other="$(adb -s "localhost:$port" install-multiple "$U/base-master.apk" "$OUT/other-de.apk" "$U/base-xhdpi.apk" "$U/base-arm64_v8a.apk" "$U/base-x86_64.apk" "$U/feature-master.apk" 2>&1 || true)"
    after="$(adb -s "localhost:$port" shell pm path dev.apksim.splitfixture 2>&1 | tr -d '\r')"
    # And one split alone, added to the installed set (-p).
    added="$(adb -s "localhost:$port" install-multiple -p dev.apksim.splitfixture "$U/base-de.apk" 2>&1 || true)"
    now="$(adb -s "localhost:$port" shell pm path dev.apksim.splitfixture 2>&1 | tr -d '\r')"
    adb disconnect "localhost:$port" > /dev/null || true
    if [[ "$same" == *Success* ]]; then echo "ok   adb install-multiple of the running set: Success"
    else echo "FAIL adb install-multiple of the running set: $same"; fail=1; fi
    if [[ "$paths" -ge 2 ]]; then echo "ok   pm path lists the base and its splits ($paths lines)"
    else echo "FAIL pm path listed $paths line(s)"; fail=1; fi
    if [[ "$stale" == *"base.apk, which"*"has changed since"* ]]; then echo "ok   adb install-multiple -p over a base that was rebuilt is refused"
    else echo "FAIL adb install-multiple -p over a base that was rebuilt: $stale"; fail=1; fi
    if [[ "$other" == *Success* && "$after" == */updates/* && "$(wc -l <<< "$after" | tr -d ' ')" == "$paths" ]]; then echo "ok   adb install-multiple of another build restarts with it"
    else echo "FAIL adb install-multiple of another build: $other; pm path $after"; fail=1; fi
    if [[ "$added" == *Success* && "$now" != "$after" && "$(wc -l <<< "$now" | tr -d ' ')" == "$paths" ]]; then echo "ok   adb install-multiple -p of one split keeps the others"
    else echo "FAIL adb install-multiple -p of one split: $added; pm path $now"; fail=1; fi
  fi
  python3 "$ROOT/scripts/drive.py" "$ctl" quit > /dev/null 2>&1 || true
  wait "$pid" 2>/dev/null || true
fi
exit $fail
