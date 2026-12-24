# Open work, and ideas measured and not kept

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Open work
- **UI inspection (`ui`, docs/ui-inspection.md):** a snapshot is one piece of main-thread work after a frame (about
  1 µs a node), so on an app whose frames leave less slack than that a client's refresh delays the next frame. Not
  done: splitting a capture across frames (the tree would mix two frames) or deferring it to a frame with slack; a
  cheaper box than `localBoundingBoxOf` from the root (offsets handed down the tree where no layer transforms);
  subtree requests; reading minified Compose by shape; counts from a host's very first composition (a new host is
  found within 16 frames); the first snapshot of a run, which is uncompiled code (15 to 45 ms once).
- **`android:process` (issue 877):** an app runs as one JVM process, so components declared in another process
  share the main process's Application (created once in an ordinary launch; a test run makes one per test, statics kept), statics, main looper and one copy of each native library;
  `Process.myPid()` and `getpid()` are the same for all of them. A library that each process initialises with its own
  implementation of a singleton can fail its second initialisation. Today's handling: a service in another process is
  bound in-process with its own binder (`BoundServices`), and a provider in another process is never created
  (`InstallState.installProviders`, issue 799; instrumentation-tests.md says what each kind of component gets). Not done: a second process. The likely route is the multi-app
  machinery (docs/multi-app.md): a standby JVM per declared process, with binders, broadcasts and providers crossing
  as they already do between apps, the same data folder shared, and the Application created in each. Documented as a
  limit in website/pages/limitations.md "One process per app".
- **The owner's app's tests in CI:** docs/plan.md phase 0 (measure on a Linux runner, the four failures that are the
  app's).
- **Launches on a busy Mac (2026-12-12, launch.md "Launches on a busy machine"):** the main, drawing and VM threads
  now run at a foreground app's priority, which brought a warm launch beside 24 spinning processes from 3-5x its
  quiet time to about 1.5x. Left: a cold launch's JVM boot and a standby's boot run at the default priority (a
  standby booting at utility would also keep off the cores of the app that just launched: not tried); the app's own
  threads stay at 31 (Android runs a foreground app's in the top-app group), so an app whose first frame waits for
  its own background work is still slowed; Linux has no equivalent without CAP_SYS_NICE; and an instance that ends
  waits in `VM_Exit` for threads in native code (~0.7 s under load in a sample, after the first frame, so only
  `--exit-after-first-frame` loops see it).
- **Launches of apps the cache was not trained on (2026-12-12, launch.md "Apps the cache was not trained on"):** the
  seven corpus apps that launch reach a first frame warm in 150-521 ms. Left: manifest receivers instantiated at
  process start (homeassistant, ~50 ms), the manifest parses on the main thread (~45 ms of every launch),
  Robolectric's Java resource tables interpreted at a launch (a sixth of a Views app's), static initializers of app
  classes that loop over their own fields, and the three corpus apps that do not launch at all.
- **First launches of an app (2026-12-03):** a launch with no load hints still trails one with exact hints: the large
  R8 app with no class cache, ~515-540 ms speculating with its baseline profile, ~355 ms with exact hints, ~250 ms
  cached. The speculation finds the classes in another order than the app asks for them. Measured and not kept:
  warming the translator's JIT in each standby before the hand-off (~10% off a first launch, but CPU at every standby
  boot); 5 speculation threads instead of 3 (534 against 539 ms); the baseline profile as a plain filler after the
  other queues (594 against 590 ms: it helps only as a filter); reusing translated classes across apps by content (the
  test app and a debug app share 8% of their classes by `ClassHash`). Known, rare and older than the narrower key: a
  debug app's main code calling, by a static, super or method-handle call, an interface that only its test APK
  defines is translated for a plain launch as a call to a class, and the entry is kept for test runs (a `NOT_APP`
  answer is not checked again, and `ClassCache.open` gives test runs no key of their own).
- **Faint lines round a tinted picture in a Flutter app (2026-12-23, found, not fixed):** an `Image` with a `color` (an icon from a
  PNG, drawn in one colour) has a faint line of that colour along each edge of its box that does not fall on whole pixels, also where
  the picture is clear; without `color` there is none. Seen in a Flutter app's tab bar at density 1.5 (a 96x97 PNG at 21.33 dp), and
  again in the sample Flutter app with a 96x97 PNG that is clear at its edges, at 32 and 96 px, moved by sixths of a pixel. The
  lines are brighter beside the picture's content, as a far smaller mipmap level would be. The cause as far as it was followed:
  the emulator's ANGLE (ES 3.0 on Metal) does not offer `GL_EXT_texture_border_clamp`, so Impeller's tint shader samples "decal" by
  hand: it returns clear outside 0..1 and calls `texture()` inside that branch. ANGLE's Metal source keeps the call inside the
  branch with implicit derivatives (`texture.sample(sampler, coord, bias)`), and Metal leaves those undefined in a pixel whose
  neighbour took the other branch, which is every pixel on the edge. Not proven by an experiment (one would be: the same source
  with the sample taken before the branch). Not done: a fix. It belongs in the translation to Metal (a sample hoisted out of
  the branch, or explicit gradients), which apksim does not own, and rewriting the app's shaders in `nativegl.c` was not tried.

- **`am force-stop` does not end the app's native state (2026-12-24, reproduced, cause inferred, not fixed):** a device kills the process;
  here the instance stays, the Flutter engine is destroyed and the next start makes a new one in the same process,
  with the app's native libraries as they were. A Flutter app using Realm that begins an asynchronous write at start
  (`writeAsync` on its splash page) and is stopped within about 2 s (a test tool opens the app, then stops and starts
  it for the test) then waits on its splash for good at every later start. The reading, not traced to a waiting
  thread (`sample` gave no symbols): the write's lock stays held by the dead isolate. One `librealm_dart.so` mapping
  and one set of lock files show the database object is shared across the lives; a `memory critical` (a Dart collection, in case the dead isolate's handles only needed finalizing) does not
  free it. Reproduced by hand, every time: `am start`, 1-2 s, `am force-stop`, `am start`. A plain reopen 25 s after the start
  does not show it; suites whose cases start on an empty database pass, presumably because the write is over before
  the stop (not tested the other way round). The faithful fix is a new process, as
  `pm clear` gives (`Restarts.clearData`, now between two adb commands: adb.md), but a test tool starts its screen
  recording before that stop, and a recording does not carry over a relaunch (`Mp4Recorder` leaves a `.part`), so
  every case would lose its video: the recording has to survive the relaunch first (close the file at `leave`,
  continue in the new process, join at `record stop`). Until then such cases need a device.
- **Frame pacing to a strict 120 Hz:** remaining stragglers come from CPU raster (~6-7 ms for busy full-screen
  frames, single core) and GPU wait on heavy shaders. Not yet tried: zero-copy GPU output (render into Bitmap memory).
  Measured 2026-12-13 (hwui-gpu-spike.md): that raster cost is the owner's effect screens only (5-9 ms). On the test
  app's scroll screens raster is 0.4-1.3 ms and 12-23% of frames are still off the grid headless, so those
  stragglers are not raster and a GPU pipeline would not move them; HWUI on the GPU was a no-go as planned.
- **Display vsync pacing is the default (2026-11-03):** Host starts each animation frame 0.3 ms after the display's
  vsync (CADisplayLink on the window, `SimWindow.untilVsync`), falling back to its 120 Hz grid whenever no vsyncs
  arrive (window hidden, display asleep, headless, test runs); `--jvm -Dapksim.vsync=grid` keeps the grid. A/B on a
  lit 120 Hz display, 5 interleaved runs, `frames`' `screen` part (new frame on N% of real vsyncs): Shader tab grid
  99-100% in three runs and 69% in two (its phase drifts against the display: ~146 frames shown twice, ~146 never
  shown), display 98-99% in all five, p95 interval 10.1 against 11.3 ms; flings grid ~140 fps of which 96-178 frames
  were replaced before being shown (84-97% new), display ~118 fps, 3-5 replaced, 97% new in every run. The grid's
  "on 120 Hz pace" figure is not comparable: it measures intervals against the grid, not the screen.
- **Perf ideas measured and not kept (2026-11-03):** linear textures for effect-layer inputs (a full phone screen
  uploads in 0.25 ms tiled, 0.19 ms linear: the ~3 ms untiling cost is readback only, and linear textures can sample
  slower); skipping an `analyze()` pass when a value gains a non-array type name (no measurable time, and 2 of 32k
  classes translated differently); writing GPU readback and video straight into Bitmap memory (the copies are
  0.12 ms a frame on the Shader tab, and Robolectric exposes no pixel address); HWUI rendering into the window's
  IOSurface (its buffers belong to Robolectric's ImageReader and CPU pipeline; the copy is 0.25-0.4 ms on the raster
  thread, which is not the limit).
- **Partial (damage-rect) redraw: tried 2026-11-03, no gain for Compose apps, not kept.** Robolectric's
  `SkiaCpuPipeline` draws into one buffer it keeps, but `getFrame()` reports buffer age 0 and `swapBuffers()` is a
  `return false` stub, so `CanvasContext` never clears `mHaveNewSurface` and redraws everything. Swapping vtable slots
  3 (getFrame: age 1) and 5 (swapBuffers: set `*requireSwap`, return true) of
  `__ZTVN7android10uirenderer12skiapipeline15SkiaCpuPipelineE` made HWUI honour damage (checked in lldb on
  `CanvasContext::computeDirtyRect`: age 1, flag 0), and HwRenderer skipped re-recording its root when the windows
  had not changed. But the damage HWUI collects was the whole screen on every frame of the test app (taps, typing,
  caret, fling): Compose draws everything outside a `graphicsLayer` into the full-screen `AndroidComposeView`'s own
  display list, so any change re-records it. Only layer-property animations would get smaller damage.
- AGSL drawn as a paint with `uniform shader` inputs runs on Metal when every input is an image BitmapShader (CLAMP,
  linear filter, no local matrix): the bitmaps are bound as textures sampled with clamped edges (self-test
  "input shaders"). Other inputs (gradients, nested runtime shaders) stay on
  the CPU.
- MediaCodec has H.264, HEVC, VP9 (profile 0, `apksim.vp9.decoder`, issue 340: VideoToolbox's supplemental VP9 decoder
  with a `vpcC` format description built from each key frame's header, as WebM gives no codec data; libavcodec in a Linux
  image built with `VIDEO_DECODERS=h264,vp9`; `selftest work/media/clip.ivf`; listed on the Mac without a probe, as a trial session costs ~85 ms of a cold launch: a
  codec's configure makes it and logs when the system has none), AAC and MP3 (on Linux H.264 only for video, HEVC and VP9 as build options; AAC and MP3 are libavcodec's there, with no audio output); Opus decodes and AAC-LC and H.264 encode since
  issue 958 (media.md "Encoders"; not from an input Surface); AV1 and VP8 video and Vorbis and FLAC audio are not listed (the owner's app needs
  none of them).
- Layer-content RenderEffects run on Metal (`GpuRenderNode`). On the owner's app, fps with them on the CPU → on
  Metal: a camera page 49 → 130, a weather screen 23 → 86, a map screen 8.6 → 30, and panning the map 26 → 64-73 once
  scaled bitmaps went to the GPU and readback stopped untiling (2026-11-03). What is left is the content raster: each
  effect layer is a second HWUI frame on the one render thread, serialized after the screen's frame and waited for on
  the main thread (the map: two full-screen layers, ~6 ms raster + 0.8 ms shader each). Not
  tried: one frame behind (it would not help much: the render thread, not the main thread, is the limit), one
  renderer for all layers. Effects set with View.setRenderEffect (framework RenderNodes) and chained/blur effects stay
  on the CPU.
- Network recording (docs/network.md) covers OkHttp (minified too, HTTP/2, gRPC, WebSockets) and HttpURLConnection;
  Cronet's native stack and Ktor CIO (NIO) are not covered, nor is replay of WebSockets or gRPC. Not tried: the tap
  skipping the copy of bodies it will not keep (video segments: the decoder would have to tell the app's thread
  which bytes of an HTTP/2 stream are DATA), and letting the engine's HTTP/2 (`EngineH2`, for clients that speak nothing else)
  serve clients that offer HTTP/1.1 too, and replays, so neither costs the mocked host its protocol.
- Native EGL and `ANativeWindow_*` work on Apple Silicon Macs with ANGLE (native.md "Native EGL"), not on Linux, where native GLES works only in a context
  Java made current, with `--gles on` or in a test run. A release does not carry ANGLE. OpenSL ES remains unsupported. By default, `dlopen` of OpenSL ES or AAudio returns NULL and a
  library linked against them loads with stubs. On macOS, `APKSIM_AAUDIO=1` enables muted AAudio PCM callback output
  (native.md). `libflutter.so` needing `libEGL.so` is refused where there is no native EGL; what is left for Flutter is in native.md "Flutter". `dlopen` of EGL and GLES still gives a handle, whose functions `dlsym` finds as
  native.md says. See the [visible GLES and native EGL plan](rendering.md#visible-gles-and-native-egl-plan).
  Java AudioTrack plays (see "Video").
- Real mouse and keyboard in the window were first used by the owner on 2026-11-02. Scripted input goes through
  `--control` instead.
