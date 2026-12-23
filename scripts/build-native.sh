#!/bin/bash
# Builds the native window. The app's own dylib must be arm64 like the JVM.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/jdk.sh"   # JNI headers
mkdir -p "$ROOT/work/runtime"
# The compilers run side by side; a failure of any fails the build once all are done.
pids=()
cc() { "$@" & pids+=("$!"); }
cc clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" \
  -framework Cocoa -framework Accelerate -framework QuartzCore -framework Metal -framework SceneKit -framework IOSurface -framework AVFoundation -framework CoreMedia -framework CoreVideo -framework UniformTypeIdentifiers -framework AuthenticationServices \
  -o "$ROOT/work/runtime/libsimwindow.dylib.new" "$ROOT/native/simwindow.m" "$ROOT/native/canvas.m"
cc clang -O2 -dynamiclib -Wno-deprecated-declarations -I"$JDK/include" -I"$JDK/include/darwin" \
  -framework AudioToolbox -lobjc "$ROOT/native/aaudio.c" -o "$ROOT/work/runtime/libelfloader.dylib.new" "$ROOT/native/elfloader.c" "$ROOT/native/bionic.c" "$ROOT/native/bionic_common.c" "$ROOT/native/bionic_signals.c" "$ROOT/native/bionic_libc.c" "$ROOT/native/bionic_sys.c" "$ROOT/native/bionic_wchar.c" "$ROOT/native/bionic_net.c" "$ROOT/native/bionic_events.c" "$ROOT/native/bionic_inotify.c" "$ROOT/native/jnibridge.c" "$ROOT/native/jnigraphics.c" "$ROOT/native/nativegl.c" "$ROOT/native/assets.c" "$ROOT/native/alooper.c" "$ROOT/native/atrace.c" "$ROOT/native/sharedmem.c" "$ROOT/native/crashnotes.c" "$ROOT/native/rawsyscalls.c"
cc clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -framework Metal -framework Foundation \
  -o "$ROOT/work/runtime/libgpushader.dylib.new" "$ROOT/native/gpushader.m"
cc clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" \
  -framework VideoToolbox -framework CoreMedia -framework CoreVideo -framework CoreFoundation -framework Accelerate \
  -o "$ROOT/work/runtime/libvtdecoder.dylib.new" "$ROOT/native/videotoolbox.m"
# apksim serve's H.264 stream (dev.apksim.video.H264Encoder).
cc clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" \
  -framework VideoToolbox -framework CoreMedia -framework CoreVideo -framework CoreFoundation \
  -o "$ROOT/work/runtime/libh264enc.dylib.new" "$ROOT/native/h264enc.m"
cc clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" \
  -framework AudioToolbox -framework CoreAudio -framework Foundation \
  -o "$ROOT/work/runtime/libsimaudio.dylib.new" "$ROOT/native/audio.m"
# apksim serve's sound as Opus (dev.apksim.video.OpusEncoder): AudioToolbox's own Opus encoder.
cc clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -framework AudioToolbox \
  -o "$ROOT/work/runtime/libaudioenc.dylib.new" "$ROOT/native/opusenc.m"
# Warm launches (Standby.java): the standby's socket hand-off and the launcher's client.
cc clang -O2 -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -o "$ROOT/work/runtime/libstandby.dylib.new" "$ROOT/native/standby.c"
cc clang -O2 -o "$ROOT/work/runtime/apksim-client.new" "$ROOT/native/apksim-client.c"
# Unused heap pages given back while idle (HeapTrim.java).
cc clang -O2 -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -o "$ROOT/work/runtime/libheaptrim.dylib.new" "$ROOT/native/heaptrim.c"
# The screen as shared IOSurfaces for a host on the same Mac (SharedSurface.java, `surfacewatch`).
cc clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -framework Foundation -framework IOSurface \
  -o "$ROOT/work/runtime/libsharedsurface.dylib.new" "$ROOT/native/sharedsurface.m"
# The scheduling class of the threads a launch waits for (ThreadQos.java).
cc clang -O2 -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -o "$ROOT/work/runtime/libthreadqos.dylib.new" "$ROOT/native/threadqos.c"
# --no-network: Java's IPv4 loopback connects over IPv4 sockets, which the sandbox allows (loopback.c).
cc clang -O2 -dynamiclib -o "$ROOT/work/runtime/libloopback.dylib.new" "$ROOT/native/loopback.c"
# External storage at /storage/emulated/0 (DevicePaths): file calls on it reach the data slot's sdcard folder.
cc clang -O2 -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -o "$ROOT/work/runtime/libdevicepaths.dylib.new" "$ROOT/native/devicepaths.c"
# android.util.Xml.parse with a SAX handler (NativeExpat.java): Android's ExpatParser over macOS's Expat.
cc clang -O2 -Wall -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -lexpat -o "$ROOT/work/runtime/libexpatparser.dylib.new" "$ROOT/native/expatparser.c"
# The system shell (`apksim os`, docs/multi-app.md): several apps' screens in one window, from their shared surfaces.
cc clang -O2 -fobjc-arc -Wall -framework Cocoa -framework QuartzCore -framework IOSurface -framework ImageIO \
  -framework CoreText -framework CoreImage -framework UniformTypeIdentifiers -lbsm -o "$ROOT/work/runtime/apksim-shell.new" "$ROOT/native/shell.m" "$ROOT/native/surfaceclient.m"
failed=""
for p in "${pids[@]}"; do wait "$p" || failed=1; done
[[ -z "$failed" ]] || { echo "build-native.sh: a library did not compile (above)" >&2; exit 1; }
mv -f "$ROOT/work/runtime/apksim-client.new" "$ROOT/work/runtime/apksim-client"
mv -f "$ROOT/work/runtime/apksim-shell.new" "$ROOT/work/runtime/apksim-shell"
# Rename into place, so running instances keep the libraries they mapped.
for l in libsimwindow libelfloader libgpushader libvtdecoder libh264enc libsimaudio libaudioenc libstandby libheaptrim libthreadqos libloopback libdevicepaths libsharedsurface libexpatparser; do mv -f "$ROOT/work/runtime/$l.dylib.new" "$ROOT/work/runtime/$l.dylib"; done
