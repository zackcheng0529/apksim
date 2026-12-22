#!/bin/bash
# Checks that a minified app reads its classes' @kotlin.Metadata (testapks/kotlin-reflect-fixture; issue 1162: an enum's
# primaryConstructor was null, as the annotation was left out of an app whose kotlin-reflect had other names). The
# translator leaves the annotation out where nothing reads it, and tells by two things (AppClasses.readsKotlinMetadata),
# so the fixture runs as built and in copies without one of them, or either: R8's marker, the annotation's name as a
# string. Without the name kotlin-reflect itself finds nothing, on a device too, but the annotation is there. Two more
# copies without either have a DEX file with an empty class of kotlin-metadata-jvm's (its name now, and before Kotlin
# 2.0), which an app that is not minified is told by.
#   scripts/kotlin-reflect-check.sh                                                      the Mac (a built checkout)
#   APKSIM="docker run ... -v DIR:/work IMAGE" OUTDIR=DIR scripts/kotlin-reflect-check.sh  the Linux image
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${OUTDIR:-$(mktemp -d)}"
[[ -n "${OUTDIR:-}" ]] || trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT"
python3 - "$ROOT/testapks/kotlin-reflect-fixture/kotlin-reflect-fixture.apk" "$OUT" <<'EOF'
import struct, sys, zipfile
MARKER, NAME = (b"~~R8{", b"~~D8{"), (b"\x0fkotlin.Metadata\0", b"\x0fkotlin.MetadatA\0")  # of one length, sorted alike


def dex(name):
    """A DEX file with one empty class: header, string_ids, type_ids, class_defs, a map of no items, strings."""
    strings = sorted((f"L{name};".encode(), b"Ljava/lang/Object;"))
    this, parent = strings.index(f"L{name};".encode()), strings.index(b"Ljava/lang/Object;")
    types, defs, data = 0x78, 0x80, 0xa0
    body = bytes(4) + b"".join(bytes([len(s)]) + s + b"\0" for s in strings)
    ids = struct.pack("<4I", data + 4, data + 4 + len(strings[0]) + 2, 0, 1)
    size = data + len(body)
    return (b"dex\n035\0" + bytes(24) + struct.pack("<20I", size, 0x70, 0x12345678, 0, 0, data, 2, 0x70, 2, types,
            0, 0, 0, 0, 0, 0, 1, defs, len(body), data)
            + ids + struct.pack("<8I", this, 1, parent, 0, 0xffffffff, 0, 0, 0) + body)


KMJ = "metadata/jvm/KotlinClassMetadata"
for name, edits, extra in (("built", [], None), ("no-marker", [MARKER], None), ("no-name", [NAME], None),
                           ("neither", [MARKER, NAME], None), ("metadata-jvm", [MARKER, NAME], f"kotlin/{KMJ}"),
                           ("metadata-jvm-old", [MARKER, NAME], f"kotlinx/{KMJ}")):
    with zipfile.ZipFile(sys.argv[1]) as src, zipfile.ZipFile(f"{sys.argv[2]}/kotlin-reflect-{name}.apk", "w") as out:
        for entry in src.infolist():
            data = src.read(entry)
            for old, new in edits if entry.filename == "classes.dex" else []:
                assert data.count(old) == 1, f"{old} is {data.count(old)} times in the fixture's DEX file"
                data = data.replace(old, new)
            out.writestr(entry, data)
        if extra:
            out.writestr("classes2.dex", dex(extra))
EOF
fail=0
check() {  # NAME CONSTRUCTOR ANNOTATION
  local name="kotlin-reflect-$1" code=0
  local log="$OUT/$name.log" expected="primary constructor's parameters: $2
annotation: $3"
  if [[ -n "${APKSIM:-}" ]]; then
    APKSIM_LOGCAT=1 $APKSIM --timeout 60 "$name.apk" > "$log" 2>&1 || code=$?
  else
    APKSIM_LOGCAT=1 "$ROOT/apksim" --headless --fresh --timeout 60 "$OUT/$name.apk" > "$log" 2>&1 || code=$?
  fi
  if ! diff <(echo "$expected") <(sed -n 's/^I\/kotlinreflect: //p' "$log") > "$OUT/kotlin-reflect.diff" || [[ "$code" != 0 ]]; then
    echo "FAIL $1 (exit $code): < expected, > said:"; grep '^[<>]' "$OUT/kotlin-reflect.diff" || true
    grep -m 1 -A 8 "FATAL EXCEPTION" "$log" || tail -5 "$log"
    fail=1
  else
    echo "ok   $1"
  fi
}
check built "value: kotlin.String" true
check no-marker "value: kotlin.String" true
check no-name null true
check neither null false
check metadata-jvm null true
check metadata-jvm-old null true
exit $fail
