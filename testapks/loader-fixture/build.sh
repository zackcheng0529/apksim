#!/bin/bash
# Rebuilds libloaderfixture.so (loaderfixture.c, libcfixture.c, hostfixture.c, processorfixture.c, sharedfixture.c, signalfixture.c, futexfixture.c), libmissingfixture.so (missingfixture.c, glesfixture.c), librawfixture.so (rawfixture.c), libeglfixture.so (eglfixture.c), libinotifyfixture.so (inotifyfixture.c), libfortifyfixture.so (fortifyfixture.c), libonload{grand,child,later1,later2,parent}.so (onloadfixture.c), libdepjava{grand,child,parent,other,reg,reguser}.so (depjavafixture.c), libsoname{dep,dep_dup,user,dep2,user2,dep3,clash_v2,clash}.so (sonamefixture.c) for arm64-v8a and x86_64 with the Android NDK, into the test app's
# jniLibs, where NativeLoaderTest loads it, and lib{pluginfixture,onloadgrand}.so (pluginfixture.c) into the :plugin module's (DexLoadingTest). The libraries are committed so the test app builds without an NDK.
# NDK: $ANDROID_NDK_HOME, else the newest under the SDK's ndk/ (sdkmanager --install "ndk;29.0.14206865").
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
NDK="${ANDROID_NDK_HOME:-$( (ls -d "$SDK"/ndk/* 2>/dev/null || true) | sort -V | tail -1)}"
[ -d "$NDK" ] || { echo "no Android NDK under $SDK/ndk (install one, or set ANDROID_NDK_HOME)" >&2; exit 1; }
BIN="$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin | head -1)"
OUT="$HERE/../composeapp/app/src/main/jniLibs"
PLUGIN_OUT="$HERE/../composeapp/plugin/src/main/jniLibs"
# Whether the last 16 KB page of a library's code also holds the start of its first writable segment.
shares_page() {
  local end=0 rw=0 type off va pa fsz msz f1 f2
  while read -r type off va pa fsz msz f1 f2 _; do
    [[ "$type" == LOAD ]] || continue
    if [[ "$f2" == E ]]; then end=$((va + msz - 1)); fi
    if [[ "$f1" == RW && $rw == 0 ]]; then rw=$((va)); fi
  done < <("$BIN/llvm-readelf" -lW "$1")
  (( end && rw && end / 16384 == rw / 16384 ))
}
for pair in arm64-v8a:aarch64 x86_64:x86_64; do
  abi="${pair%%:*}" arch="${pair##*:}"
  mkdir -p "$OUT/$abi"
  # 16 KB pages: macOS refuses 4 KB-aligned libraries (no W+X pages). No debug info, so no build paths inside.
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -fstack-protector-all -Wall -Werror \
    -Wl,-z,max-page-size=16384 -Wl,--build-id=none -o "$OUT/$abi/libloaderfixture.so" "$HERE/loaderfixture.c" "$HERE/libcfixture.c" "$HERE/hostfixture.c" "$HERE/processorfixture.c" "$HERE/sharedfixture.c" "$HERE/signalfixture.c" "$HERE/futexfixture.c" -lz -landroid -lGLESv2 -llog
  "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/libloaderfixture.so"
  # Imports nothing here implements (missingfixture.c), and GL in a context of Java's (glesfixture.c).
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -Wl,-z,max-page-size=16384 -Wl,--build-id=none \
    -o "$OUT/$abi/libmissingfixture.so" "$HERE/missingfixture.c" "$HERE/glesfixture.c" -lEGL -lGLESv3 -lmediandk -landroid
  "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/libmissingfixture.so"
  # A library that makes its own system calls (rawfixture.c); API 29 on is what makes its __thread a TLSDESC.
  "$BIN/clang" --target="$arch-linux-android30" -O2 -fPIC -shared -fstack-protector-all -Wall -Werror -Wl,-z,max-page-size=16384 -Wl,--build-id=none \
    -o "$OUT/$abi/librawfixture.so" "$HERE/rawfixture.c" -llog
  "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/librawfixture.so"
  # Native EGL, GLES and ANativeWindow, as an engine uses them (eglfixture.c).
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -Wl,-z,max-page-size=16384 -Wl,--build-id=none \
    -o "$OUT/$abi/libeglfixture.so" "$HERE/eglfixture.c" -lEGL -lGLESv3 -landroid
  "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/libeglfixture.so"
  # inotify (inotifyfixture.c). The same checks as a program, to hold them against a Linux kernel:
  #   clang --target=aarch64-linux-android29 -static -DMAIN inotifyfixture.c
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -Wl,-z,max-page-size=16384 -Wl,--build-id=none \
    -o "$OUT/$abi/libinotifyfixture.so" "$HERE/inotifyfixture.c"
  "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/libinotifyfixture.so"
  # What _FORTIFY_SOURCE makes of ordinary calls, by name (fortifyfixture.c).
  "$BIN/clang" --target="$arch-linux-android30" -O2 -U_FORTIFY_SOURCE -fPIC -shared -Wall -Werror -Wl,-z,max-page-size=16384 -Wl,--build-id=none \
    -o "$OUT/$abi/libfortifyfixture.so" "$HERE/fortifyfixture.c"
  "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/libfortifyfixture.so"
  # A library first loaded as another's dependency, then by the app (onloadfixture.c): its JNI_OnLoad must still run.
  # With dlsym(RTLD_NEXT) cases: a grandchild only the child needs, and two libraries the parent opens later.
  for v in grand:-DGRAND later1:-DLATER=1 later2:-DLATER=2; do
    "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror "${v#*:}" -Wl,-z,max-page-size=16384 \
      -Wl,--build-id=none -Wl,-soname,libonload${v%%:*}.so -o "$OUT/$abi/libonload${v%%:*}.so" "$HERE/onloadfixture.c"
  done
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DCHILD -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libonloadchild.so -o "$OUT/$abi/libonloadchild.so" "$HERE/onloadfixture.c" -L"$OUT/$abi" -lonloadgrand
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -o "$OUT/$abi/libonloadparent.so" "$HERE/onloadfixture.c" -L"$OUT/$abi" -lonloadchild
  for name in grand later1 later2 child parent; do "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/libonload$name.so"; done
  # Exported Java_* symbols in direct and transitive DT_NEEDED dependencies (depjavafixture.c).
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DGRAND -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libdepjavagrand.so -o "$OUT/$abi/libdepjavagrand.so" "$HERE/depjavafixture.c"
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DCHILD -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libdepjavachild.so -o "$OUT/$abi/libdepjavachild.so" "$HERE/depjavafixture.c" -L"$OUT/$abi" -ldepjavagrand
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -o "$OUT/$abi/libdepjavaparent.so" "$HERE/depjavafixture.c" -L"$OUT/$abi" -ldepjavachild
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DOTHER -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libdepjavaother.so -o "$OUT/$abi/libdepjavaother.so" "$HERE/depjavafixture.c"
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DREG -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libdepjavareg.so -o "$OUT/$abi/libdepjavareg.so" "$HERE/depjavafixture.c"
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DREGUSER -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -o "$OUT/$abi/libdepjavareguser.so" "$HERE/depjavafixture.c" -L"$OUT/$abi" -ldepjavareg
  for name in grand child parent other reg reguser; do "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/libdepjava$name.so"; done
  # Libraries packaged as lib*.so whose DT_SONAME differs from their filename, referenced by DT_NEEDED and dlopen.
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DDEP1 -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libsonamedep.so.1 -o "$OUT/$abi/libsonamedep.so" "$HERE/sonamefixture.c"
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DDEP1DUP -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libsonamedep.so.1 -o "$OUT/$abi/libsonamedep_dup.so" "$HERE/sonamefixture.c"
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DUSER1 -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -o "$OUT/$abi/libsonameuser.so" "$HERE/sonamefixture.c" -L"$OUT/$abi" -lsonamedep
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DDEP2 -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libsonamedep2.so.2 -o "$OUT/$abi/libsonamedep2.so" "$HERE/sonamefixture.c"
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DUSER2 -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -o "$OUT/$abi/libsonameuser2.so" "$HERE/sonamefixture.c" -L"$OUT/$abi" -lsonamedep2
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DDEP3 -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libsonamedep3.so.3 -o "$OUT/$abi/libsonamedep3.so" "$HERE/sonamefixture.c"
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DCLASH_V2 -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libsonameclash.so -o "$OUT/$abi/libsonameclash_v2.so" "$HERE/sonamefixture.c"
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DCLASH -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libsonameclash.so -o "$OUT/$abi/libsonameclash.so" "$HERE/sonamefixture.c"
  for name in dep dep_dup user dep2 user2 dep3 clash_v2 clash; do "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/libsoname$name.so"; done
  # 4 KB pages on purpose (pagefixture.c): code sharing a 16 KB page with RELRO, and with writable data (-z norelro),
  # which the loader moves on macOS.
  for v in 4k:check4k: norelro:checkNoRelro:-Wl,-z,norelro; do
    name="${v%%:*}" rest="${v#*:}"
    method="${rest%%:*}" extra="${rest#*:}"
    "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DFIXTURE_METHOD="$method" -DFIXTURE_LIB="libpagefixture$name.so" \
      -Wl,-z,max-page-size=4096 ${extra:+"$extra"} -Wl,--build-id=none -o "$OUT/$abi/libpagefixture$name.so" "$HERE/pagefixture.c"
    "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/libpagefixture$name.so"
  done
  # Moved data an adr can no longer reach (pagefixturefar.c), and C++ exceptions through a moved personality slot
  # (pagefixturecxx.cpp, libc++ linked in).
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -Wl,-z,max-page-size=4096 \
    -Wl,-z,norelro -Wl,--build-id=none -o "$OUT/$abi/libpagefixturefar.so" "$HERE/pagefixturefar.c"
  for pad in 0 4096; do
    "$BIN/clang++" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -static-libstdc++ -DTEXT_PAD=$pad \
      -Wl,-z,max-page-size=4096 -Wl,-z,norelro -Wl,--build-id=none -o "$OUT/$abi/libpagefixturecxx.so" "$HERE/pagefixturecxx.cpp"
    shares_page "$OUT/$abi/libpagefixturecxx.so" && break
  done
  # The :plugin module's own libraries (pluginfixture.c): code loaded at run time loads them from its loader's path.
  mkdir -p "$PLUGIN_OUT/$abi"
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -DPART -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libonloadgrand.so -o "$PLUGIN_OUT/$abi/libonloadgrand.so" "$HERE/pluginfixture.c"
  "$BIN/clang" --target="$arch-linux-android29" -O2 -fPIC -shared -Wall -Werror -Wl,-z,max-page-size=16384 \
    -Wl,--build-id=none -Wl,-soname,libpluginfixture.so -o "$PLUGIN_OUT/$abi/libpluginfixture.so" "$HERE/pluginfixture.c" \
    -L"$PLUGIN_OUT/$abi" -lonloadgrand
  for name in onloadgrand pluginfixture; do "$BIN/llvm-strip" --strip-unneeded "$PLUGIN_OUT/$abi/lib$name.so"; done
  for name in far cxx; do "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/libpagefixture$name.so"; done
  # The point of each: code and data on one 16 KB page (on arm64; x86_64's are stand-ins built the same way).
  for name in 4k norelro far cxx; do
    shares_page "$OUT/$abi/libpagefixture$name.so" || { echo "libpagefixture$name.so ($abi): no 16 KB page with code and data" >&2; exit 1; }
  done
done
echo "wrote libloaderfixture.so, libmissingfixture.so, librawfixture.so, libeglfixture.so, libinotifyfixture.so, libfortifyfixture.so, libonload{grand,child,later1,later2,parent}.so, libdepjava{grand,child,parent,other,reg,reguser}.so, libsoname{dep,dep_dup,user,dep2,user2,dep3,clash_v2,clash}.so and libpagefixture{4k,norelro,far,cxx}.so (and the :plugin module's libpluginfixture.so, libonloadgrand.so) for arm64-v8a and x86_64 with NDK $(basename "$NDK")"
