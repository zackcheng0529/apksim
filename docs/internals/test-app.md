# The test app, other test APKs and comparing with the emulator

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## The test app
- `testapks/composeapp`: the test app, and the sample app Greenroom ships (each release's `apksim-testapp-VERSION.apk`).
  Material 3 Expressive (material3 1.5.0's `MaterialExpressiveTheme`, expressive motion, its own colour roles in
  `ui/theme/Color.kt`, generated from seed #6A3DE8 with the 2025 colour spec's expressive variant; edge to edge). Home
  (`Home.kt`) has a counter card ("FAB clicks: N", its shapes turning a notch per count; first, so a watch shows it), a
  search field, an All/Saved filter and a list of 100 places ("Item N", a segmented list: a tap or the row's heart
  saves one, its arrow opens the place's page; every row has the heart, so saving changes no row's structure, which
  `crawl.py` would otherwise count as a screen per saved row);
  the place's page (`Detail.kt`: a large flexible app bar, a floating toolbar, a date picker, a slider, a single choice,
  checkboxes, a confirmation dialog, a snackbar; Back returns); Trips (`Trips.kt`; SQLite rename: "Italian vacation" ↔
  "Roman vacation"); Settings (grouped sections); and a **Shader** tab, a full-screen unthrottled noise shader used as
  the 120 fps stress test. The top bar's menu has "Clear saved places", "Reset counter" and "About". Nothing on Home,
  Trips or Settings animates at rest (`settle` answers). It is
  adaptive (material3-adaptive window size classes): below 600 dp of width a short navigation bar and a list, from
  600 dp a navigation rail and a grid; the top bar shows the class and window size in dp ("compact 411×891"), which
  `nodes` reads; Settings shows the wall clock in the locale's format. Scripts tap the tabs and the FAB by
  coordinate (AGENTS.md "Commands"): keep four equal navigation items and a FAB that covers 733,1533 on the phone.
  Its build needs AGP 9.1 and compile SDK 37 (Compose 1.12, which material3 1.5.0 brings); targetSdk stays 36. `apksim://stack` opens `SecondActivity` (plain views, a
colour and tap count per level) over what is running, and its "Deeper" stacks another, for stack checks;
`apksim-qa://home|item|late` opens it through the alias `.QaLinks`, whose filter has DEFAULT without BROWSABLE, `apksim-qa://web` with both,
and `apksim-qa://nodefault` has neither, so nothing may open it (`adb-check.py`, issue 1046);
`apksim://floating` a dialog-themed `FloatingActivity`; `apksim://floating-tall[?bars=hide]` a floating, translucent,
dimming WRAP_CONTENT window with a list taller than the display (`FloatingTallActivity`, issue 506; `ci-smoke.sh` checks its size);
`apksim://bottomsheet?kind=material|compose|plain[&rows=N]` (`BottomSheetActivity`) a bottom sheet over a screen that counts taps
behind it: Material Components' BottomSheetDialog (the test app's only use of that library), Material 3's ModalBottomSheet, or a
framework Dialog with BOTTOM gravity (`ci-smoke.sh` checks it ends at the navigation bar); its sheet has a "Count" button; `--feature dev.apksim.testapp.launch_overlay` has its
Application add an empty 0x0 overlay window before any activity (`ci-smoke.sh`: the first frame still comes). `snapshots/` has its screenshot-test specs
  (`spec.json`: 5 screens × 16 combinations; `ci.json`, the CI's). Build with `./gradlew :app:assembleDebug` inside it. Its `uiserver` module is an instrumentation-only APK, a
  tool's on-device server in miniature, for `scripts/adb-check.py` (`./gradlew :uiserver:assembleDebug`). Its `peer` module
  (`dev.apksim.peer`, plain views, no libraries) is a second app for cross-app activities: an exported ANSWER activity that
  shows the question it was asked and answers or declines (a request with a `token` extra is answered with that token,
  so a check can tell one delivery from another), one that is not exported, an exported `PeerService` answering
  the AIDL interface `IPeerService` (its `.aidl` files in `peer/src/main/aidl`, which the test app compiles too) and a
  `PrivateService` that is not, an exported `PeerProvider` (notes, a file, `whoami`) and a `SecretProvider` that is not, a manifest `PingReceiver` answering `dev.apksim.peer.PING` with `PONG`, a button that picks a sample from the test app's own picker, and no `<queries>`, so the test app stays invisible to it (`./gradlew :peer:assembleDebug`; `scripts/crossapp-check.py`, `scripts/multiapp-check.sh`).
  Its `probe` module (`dev.apksim.probe`, no libraries) is the device-difference probe as a running app: it reads the getters of
  `probe/src/shared`, which `:app`'s androidTest compiles too, from its application context and its Activity, prints them and
  exits (`./gradlew :probe:assembleDebug`; `scripts/device-probe-check.py`, docs/conformance.md).
  Its `plugin` module (`dev.apksim.plugin`, plain Java) is code loaded at run time: `:app`'s `pluginAsset` task puts its
  APK into the test APK's assets as `plugin.apk`, and `DexLoadingTest` hands it to each of Android's DEX class loaders
  as an APK, as bare `.dex` files and as buffers (translator-and-caches.md "Code loaded at run time"). The test APK has
  a `dev.apksim.plugin.Which` too, so the answer says whose a loader found. `FailInit` is only in the plugin: its
  static initializer always fails, and `FailInitAttempts` (plugin and test APK) counts those runs for
  `DexLoadingTest`'s failed-initialization tests. Those tests print each first and second attempt's cause chain as
  `failinit.*.init1=` and `failinit.*.init2=`; the ART vs apksim comparison of that chain is still open
  (docs/conformance.md). Its `plugin-part` module (a Java library `:plugin` depends on) is there for the APK's DEX
  files: a debug build puts a module's classes and its dependencies'
  in different files, so `Ping` (`:plugin`) and `Pong` (`:plugin-part`, compiled against a stub `Ping` of a source set
  that is in no jar) are two files that call each other. `org.objectweb.asm.Type` in `:plugin` is a plugin's own copy
  of a library the runtime has on its class path. `PluginNative` and the two libraries in `plugin/src/main/jniLibs`
  (`testapks/loader-fixture/pluginfixture.c`, built by its `build.sh`) are a plugin's native code: a library of the
  plugin's own, one it needs, and a `JNI_OnLoad` that looks up a plugin class. The classes of `dev.apksim.plugin.patch` are for files put
  on the app's own path: `Replaced` and `Kept` are in the test APK too, `Added`, `Helper` and `ByName` only in the
  plugin. `DexContainer.kt` writes a DEX 041 container of two classes, as no build tool does by default. Building `:app:assembleDebugAndroidTest` builds both; neither is
  installed.
  Its `webrtc` module (`dev.apksim.webrtc`, stream-webrtc-android) is an app of its own because the test app must stay
  without org.webrtc (media.md "Video"): one peer connection sends another H.264 (`ClipEncoder`, a Java encoder that
  hands out the frames of `pattern.h264`, as libwebrtc has no software H.264), or `webrtc://whep?url=URL` plays a WHEP
  server's stream, e.g. go2rtc's `http://HOST:1984/api/webrtc?src=NAME` (`./gradlew :webrtc:assembleDebug`;
  `scripts/webrtc-check.py`, whose `--url` wants the same pattern from the server).

The `minified` build type (`:app:assembleMinified`, `app/minified-rules.pro`) is the release build through R8 with the
debug signing key: the only build here whose Compose classes are renamed (`scripts/ui-inspect-check.py --minified`).

## The Android upgrade suite
`src/androidTest/kotlin/dev/apksim/composeapp/upgrade/` (and its `upg_*` resources) is for moving the runtime to
another Android version: what an app sees of windows, popups, resources, themes, views, input, lifecycle, system
services, rendering and the test app's own screens, written on Android 16 against both apksim and an API 36 emulator,
so a failure on a newer runtime is either the platform's change (look it up in the SDK's sources) or ours.
- Run it: `scripts/instrument.py APP TEST -e package dev.apksim.composeapp.upgrade`. Three tests need
  `-e startActivities true -- --start-activities` (CI runs them in "Test run with activities started"); a few need a
  scripted peripheral or another apksim command and are skipped on a device.
- Run it for every candidate alone, with `--shards 3` and in one process: order and load each showed faults of their own.
- It does not see frame rate, idle memory or a running instance's `settle`. Measure those beside it: `fps` while
  scrolling, `startup-gate.py --config scripts/footprint-gate.json`, `replay-check.py`, `crawl-check.py --quick`.
- Known gaps of apksim's the tests work around (not the upgrade's): a mouse's hover and wheel reach the wrong place in
  a window that is not at the screen's origin; a popup over a dialog is drawn at the top left of a UiAutomation
  screenshot; a spinner's pick is reported twice; a BLE report delay under 5 s is not raised to 5 s; an activity's
  result arrives without a pause and resume around it; TelecomManager names no dialer; eight window tests assume no
  bars, and fail with `--status-bar on --nav-bar gesture`.

## Test APKs
- `testapks/composeapp/app/build/outputs/apk/debug/app-debug.apk`: the main regression app.
- `apksim://web?url=ADDRESS[&eval=SCRIPT][&clear=1]` (`WebPageActivity`): a WebView under a line of text that lists what its
  clients heard (also `I/webpage:` in the log): started, finished with the page's cookie and `canGoBack`, errors, a link
  the client took (an address ending in `#taken`), messages through the `Host` JavaScript interface; Back goes back in
  the page's history. `scripts/check-web-engine.py` (web-engine.md).
- `apksim://nativegl` (`NativeSurfaceActivity`): views native code alone draws, a SurfaceView with a render thread's EGL frames and a TextureView with a software
  buffer (`eglfixture.c`; native.md "Native EGL"). Run by `scripts/native-gl-check.py`; the label says why where there is no native EGL.
- Its protocol and media screens, run by `scripts/media-protocols-check.py APK [--serial SERIAL] [--rules]` (by hand; not in CI
  yet: it needs a LAN address and the Mac's decoders): `apksim://grpc` (grpc-okhttp: unary, server and bidi streams, a
  failing status, a deadline, 300 KB; TLS and plain h2), `apksim://websocket` (OkHttp: text, binary, a burst, 200 KB,
  close; wss with permessage-deflate and ws), `apksim://media` (every sample in `app/src/main/assets/media`, from
  `testapks/composeapp/media/make-samples.sh`: H.264 baseline and High with forced B-frames, HEVC Main and Main10, VP8,
  VP9, AV1; AAC-LC, HE-AAC v1 and v2 (MP4 and ADTS), MP3, Opus, FLAC; through Media3, through MediaCodec alone on elementary streams, and encode
  round trips) and `apksim://media?only=hls` (HLS over HTTP/2). Their server is `testapks/composeapp/fixture`
  (`./gradlew :fixture:installDist`): gRPC-java's own server and OkHttp's MockWebServer, so the network tap is checked
  against real implementations, with a certificate made per run that the screens trust alone (`cert=` in their deep
  links). Each video sample's frames show their own index as stripes, read back from the TextureView, so a frame
  decoded wrong, out of order, mirrored or not shown is caught; audio is checked by pitch and output rate. The script
  compares every line with an expected table per platform (apksim on the Mac, the API 36 emulator) and, under apksim,
  checks the `--rec net` recording holds the gRPC trailers, WebSocket messages and HLS segments. Known apksim gaps it
  records: no VP8, AV1 or FLAC decoders, and no HEVC, VP8 or VP9 encoders.
- The owner's own app (R8 and debug builds, the latter 179 MB and exercising method splitting): see
  `~/.config/apksim/NOTES.md`.
- An app whose native libraries are 4 KB-aligned (a debug build with Flipper): libflipper and libc++_shared load, but
  libevent_core/extra need `--move-shared-data`; without it Flipper's uncaught UnsatisfiedLinkError ends the app (exit 10).
- `testapks/library-fixture`: an app that brings its own `com.google.common.base.Joiner`, with a `(String, int)`
  constructor the runtime's Guava lacks (the shape R8 left in a Media3 player), and its own small
  `org.bouncycastle.jce.provider.BouncyCastleProvider`, which it puts in the place of the platform's; built by its `build.sh` (D8, aapt2,
  unsigned), the APK committed. `scripts/library-fixture-check.sh` (translator-and-caches.md "The runtime's
  libraries").
- `testapks/split-fixture`: an app delivered as splits, `split-fixture.apks` in bundletool's layout (base-master plus
  config.de, config.xhdpi, config.arm64_v8a, config.x86_64 and a code-only `feature` split): its German greeting, its
  xhdpi value, its native library and its `Feature` class are each only in a split, so the base alone throws before
  its first frame. Built by its `build.sh` (javac, D8, aapt2 `--split`, the NDK's clang; unsigned), the archive
  committed. `scripts/split-fixture-check.sh` (translator-and-caches.md "Split APKs").
- `testapks/manifest-fixture`: "everything in the manifest" in one small app: `<meta-data>` and `<property>` on the application, a
  provider, service, receiver and activity in other processes, a provider with two authorities, an
  `AppComponentFactory` that injects every constructor, an `<activity-alias>`, launchers of different priority. It is
  apart from the test app because that one is the startup cache's training workload. Its `build.sh` also makes a variant
  whose application names its process and a test APK (one class, on the runtime's JUnit); all three are committed.
  `expected.txt` has what a device gives, from the platform's documentation: not compared with an emulator yet.
  `scripts/manifest-fixture-check.sh`.
- `testapks/replaced-class-fixture`: an activity each for GLSurfaceView, VideoView, ActivityGroup and TabActivity, one
  with its own EGL code on a SurfaceView, one that checks what TextureViews and SurfaceViews show of it, one that notes what a SurfaceView's callbacks hear, and a test APK that uses three of them in a test run and waits for idle while a thread draws into a TextureView; both APKs are committed.
  `scripts/replaced-class-check.sh` (robolectric-overrides.md "Replaced shadows").
- `testapks/gaps-fixture`: an app that declares what apksim ignores (other processes, an isolated service, a shared user
  id) and does one thing apksim lacks per `gapsfixture://NAME` link or `--feature gapsfixture.NAME`: `web-url`, `web-data`,
  `web-post`..., `sms`, `recorder`, `missing`, `crash` (a native crash after missing functions), `syscall` (its own `svc #1`, which the loader does not rewrite),
  `abort` (a missing function, then `abort()`), `no-library` (an UnsatisfiedLinkError), `throw`, `processes`. `gaps-fixture-quiet.apk` is the same code with nothing declared. Built by its `build.sh`, the APKs
  committed. `scripts/known-gaps-check.py` (robolectric-overrides.md "Known gaps").
- `testapks/fd-fixture`: a small native library (`libfdfixture.so`) that opens, reads, writes and closes raw descriptors
  and tells which inode one has open, for `DescriptorOwnershipTest`. Built by its `build.sh` (needs the NDK) into the
  test app's `jniLibs`, committed there.
- `testapks/flutter-fixture` (`dev.apksim.flutterfixture`): a Flutter app on the Flutter SDK alone (no pub packages; no
  network but for the route `https`, which asks the address it is given: `flutter-check.py` makes a local server, with
  the `openssl` command), one route per feature, opened by `flutterfixture://app/ROUTE`, by FlutterActivity's `route` extra or from its
  first screen: `counter`, `list`, `text`, `animation`, `dialog`, `channels`, `platformview` (AndroidView), `hybridview`
  (hybrid composition), `webview` (an `android.webkit.WebView` as the webview_flutter package shows one, with a page of
  the app's own: web-engine.md), `texture?kind=surfacetexture|producer`, `semantics`, `images`, `glyphs`, `shader`, `lifecycle`,
  `files`, `https`, `isolate`, `metrics`, `clipboard`; `.TextureModeActivity` is the same app in a TextureView. A route prints
  what it sees as `fixture ROUTE KEY=VALUE` (I/flutter; Kotlin's half `fixture-kt ...`), starts with a band in a colour of
  its own, and says where its widgets are (`fixture spot NAME=X,Y`), so a check can tell "ran" from "drew" without the
  accessibility tree. `app settled=` is a page transition's real length, `app slowFrame=` a frame whose Dart or raster
  half took over 100 ms, `app vsyncOverhead=` the age of a frame's vsync on the engine's clock.
  Not committed (17 MB for an arm64 release, 18 for x86_64, 77 to 92 for a debug build): its `build.sh` builds them into
  `work/flutter-fixture/` with a pinned Flutter SDK (version, revision and SHA-256 in the script), whose settings and
  caches stay in `work/flutter-sdk` (`FLUTTER_SDK_ROOT` to share one between worktrees). `make-assets.py` made its
  pictures and its font of blocks. Its expected values come from Flutter's documentation and source: not compared with
  an emulator yet. `scripts/flutter-check.py`.
- `testapks/loader-fixture`: a native library of loader and bionic checks inside the test app (see "Instrumentation tests").

## Comparing with the emulator
`ApksimCmp36` is an API 36 AVD (Pixel 2 profile, so no cutout) set with `adb shell wm size 822x1782` and
`wm density 320` to match the phone device pixel for pixel; dark mode on, gesture navigation overlay enabled.
`scripts/both.py PORT work/cmp 'tap x y' 'drag x1 y1 x2 y2' 'shot NAME' ...` sends the same input to both and writes
`e-`, `s-` and `c-NAME.png` (side by side plus a difference map; `work/cmp/.venv` has Pillow). `scripts/vshift.py`
measures a vertical offset between two shots. Under heavy machine load the emulator lags by seconds and its system
server can ANR; `both.py` retakes shots until the two agree.

`ApksimCmp30` is the same on Android 11 (`system-images;android-30;google_apis;arm64-v8a`, `pixel_2`, 2 GB), the
ground truth for an app that targets 28 and tests on API 30. `avdmanager create avd` refuses that image here ("Package
path is not valid": the SDK manager's XML is newer than the tool), so the AVD is `ApksimCmp36`'s `config.ini` with
`android-36` replaced (`image.sysdir.1`, `target`) and an `.ini` beside it. Start it on its own port so it never takes
`emulator-5580`'s: `emulator -avd ApksimCmp30 -port 5582 -no-window -no-audio -no-boot-anim -no-snapshot-save -gpu
swiftshader_indirect`, then `wm size 822x1782`, `wm density 320`. Its tablet case is the Nexus 10 the consumer's tests
use, landscape 2560x1600 at density 2 = `--device tablet` here (the emulator side: `wm size 1600x2560`/`2560x1600`,
`wm density 320`, and a `user_rotation` of 1; not measured). The target-28 test app is
`./gradlew -Papksim.targetSdk=28 :app:assembleDebug :app:assembleDebugAndroidTest` in `testapks/composeapp`: its
outputs are `app/build-t28/outputs/apk/{debug/app-t28-debug.apk,androidTest/debug/app-t28-debug-androidTest.apk}`
(a build folder of its own: AGP deletes the other APKs of an outputs folder, so the default `app-debug.apk` would
vanish), the same sources with `src/t28/AndroidManifest.xml` as the debug manifest (legacy Bluetooth permissions only); build
it last and both tasks together. The property takes any target (below `minSdk` 26 too; every one under 31 gets the
`src/t28` overlay): every target draws (README "One framework level"; below 14 windows are drawn in software: `HwRenderer.displayList`). `Target28Test` is its target-dependent checks (run with `-e expectTarget 28`, else skipped
by an assumption; its `probe` prints one `t28.KEY=VALUE` status line per observation, which docs/conformance.md tables for
API 30, API 36 and apksim, with the full-suite comparison). On API 33+ a target-28 app raises the POST_NOTIFICATIONS prompt,
which takes the focus from later tests of an emulator run: close it (Back) while the run goes. `scripts/target-gate-check.sh
DEFAULT.apk T28.apk` checks the notification gate of a running instance (`Notifications.allowed()`); CI's `options` leg runs
Target28Test, BleTest, BluetoothTest and InstallPermissionsTest on the target-28 pair.

## Visual and motion checks

`VisualConformanceTest` (only with `-e visualRun ID`, scripts/visual-conformance.py) uses the real Root and
HomeScreen with a fixed 4000 px/s fling and Material sheet, and a dialog with an AndroidView to track release.
It reserves and consumes 24 dp at top and bottom because the two instrumentation hosts dispatch different system
insets. Each motion step advances the paused Compose clock one frame. After waitForIdle for layout and draw,
two host frame callbacks and three identical shots guard against late presentation of a separate dim layer.
The tab action uses semantics because Android's touch ripple runs on RenderThread even with Compose paused.
UiAutomation's cache is cleared before walking the active window. Test Storage carries the PNGs and frames.json
under the run ID. The test checks weak references after the fifth dismissal and again after teardown.
The report records the jar and APK hashes and rejects changes to those files during a run.
See docs/conformance.md "Visual and motion checks".

## Wear Compose

`testapks/wearapp` builds separately so the phone test app has no Wear dependencies.
`MainActivity` uses the shared library, `ModernActivity` uses `rememberAmbientModeManager`.
Both keep the same list state through ambient. See the fixture README for commands.
`MeasureActivity` shows what Health Services' client is told (health-services.md).
