---
description: "What apksim simulates and what it lacks: no Google Play Services, one Android version (API 37), one process per app, native library rules and sandbox limits."
title: "Limitations: what is real and what is simulated"
---

<div class="page-hero" markdown>

# Limitations

<p class="sim-lead">apksim is a fast UI and logic runtime, not a full Android device. Know where it simulates system behaviour before relying on it for release verification.</p>

</div>

This page is about apksim, the open-source project at [github.com/aglose/apksim](https://github.com/aglose/apksim). The limits of `android apksim`, the simulator in Google's Android CLI, are not the same: [apksim vs. Google's droidsim](apksim-vs-droidsim.md) tells the two apart.

[See weekly app launch results →](https://apksim.dev/compatibility/)

!!! tip "Audit your APK in seconds"

    Run `apksim compat app.apk` (needs Python 3) to check an APK without starting it: libraries for this CPU, 16 KB pages, missing native libraries and imports, incomplete split sets, what its manifest declares that apksim ignores, and the simulated or missing services it refers to. See [Check an APK before launch](devices-and-launch-options.md#check-an-apk-before-launch). `scripts/subsystem-audit.py app.apk` lists every Android subsystem the APK references (Play Services, camera, sensors, Bluetooth, NFC, telephony, Health Connect, etc.) with apksim's support status and the relevant flags for each.

## What is real vs. simulated

| Area | How apksim handles it |
|---|---|
| **Android framework & UI** | Real AOSP Android 17 (API 37), Skia, HWUI, and SQLite. In running apps, hardware-accelerated windows on the main thread receive one-shot `registerFrameCommitCallback` callbacks after the renderer submits the frame, even if the image reader returns no new image. Instrumentation-only draws do not deliver them. |
| **Thread stack traces** | Direct calls to `Thread.getStackTrace()` on the current thread include Android's native `VMStack` frame, so logging libraries can locate their callers at the expected stack depth. |
| **Text selection** | You can select and edit text. The floating magnifying lens stays hidden. |
| **Google Play Services** | Not present. Apps that require Play Services at launch must guard or mock those calls. A source checkout has two experimental stand-ins, off by default and not in releases: `--experimental-gms-location` answers `getLastLocation()`, and `--experimental-gms-wearable` answers connected nodes and messages once `Application.onCreate` has returned, but not in `--instrument` runs. |
| **Other apps & intents** | A launch runs one app, with no other apps installed; on a Mac, `apksim os` runs several together, with activities, bound services, broadcasts and content providers across them ([Several apps at once](multi-app.md)). `http(s)` and `mailto` open on the Mac; sharing uses macOS share sheet; a stand-in browser answers OAuth browser checks, and a stand-in WebView provider (`com.google.android.webview`, fixed provider) answers `WebView.getCurrentWebViewPackage()`, `getPackageInfo` and `webviewupdate` provider queries. Opening Android's general Settings (not for a result) shows a notice that points to the `locale` command and `--locale` for the language; Wi-Fi Settings, and general Settings asked for with a package, throw `ActivityNotFoundException` for the app to catch. |
| **Camera** | Simulated (`--camera fake`): 30 fps test pattern or static image via Camera2/CameraX, not the Mac's webcam. |
| **Sensors** | Simulated (`sensor` command): accelerometer follows rotation; light, proximity, steps, hinge angle, and shake can be scripted. |
| **Health Connect & BLE** | Scripted via `--health` and `--ble` presets/files rather than real hardware. |
| **App bundles & splits** | A bundletool `.apks`, `.xapk`, `.apkm` or a folder of APKs runs as one app (every feature split installed). Isolated splits, components declared only in a feature split's own manifest, and on-demand delivery (Play Core's `SplitInstallManager`) are not simulated. |
| **Code loaded at run time** | `DexClassLoader`, `PathClassLoader`, `DelegateLastClassLoader` and `InMemoryDexClassLoader` load APKs, jars, `.dex` files and buffers. Their classes are kept translated between launches, their native libraries are loaded (for the device's 64-bit ABI), and files a library adds to the app's class path by reflection on `Context.getClassLoader()` (Play Core's SplitCompat, hot-fix frameworks) are found. A hot fix cannot replace a class the app has already used, and a library that looks for `pathList` in `SomeClass.class.getClassLoader()` instead does not find it. Native libraries are never unloaded. |
| **Flutter, React Native and other toolkits** | Flutter release builds run on an Apple Silicon Mac as an early version: they draw with the engine in the APK and take touches and typed text, but they start slowly (3 to 6 seconds to the first frame), miss frames in animations, and show no video or camera textures. `nodes`, `tap-text` and `ui` see their screens, at a price: the first of them turns accessibility on in the app, which then builds its semantics tree with every frame, until it ends. They need a GLES library, ANGLE, which comes with the Android SDK's emulator (or name a folder with `APKSIM_GLES_DIR`). Without one apksim says so as the engine loads, and the app stops. They do not run in the Linux image, and debug builds have not been tried. All three React Native apps in the test corpus reach a first frame. For apps that wait on `setTimeout` or `requestAnimationFrame`, apksim aligns timer deadlines with Android frame time when it can identify `JavaTimerManager.createTimer`, including copies relocated under a different package prefix. Renaming or inlining that method can prevent the fix from applying. Worker timer starts include elapsed time within a frame and during an idle sleep, up to the time the main loop can replay. Go libraries (WireGuard, gomobile) run on arm64: their own Linux system calls are answered on a Mac, though they cannot start child processes there. |
| **WebView** | Pages load only with the optional browser engine installed (headless Chromium). Without it `loadUrl`, `loadData` and `postUrl` return and the view stays blank. See [WebView pages](#webview-pages). |
| **SMS, microphone** | `SmsManager` sends nothing and calls no sent or delivered intent back; `MediaRecorder` writes silent AAC audio. It never opens the host microphone. |
| **Processes (`android:process`)** | One process per app: activities, services and receivers declared in another process run in the app's one process; a content provider declared in another process is not created. See [One process per app](#one-process-per-app). |
| **Software rendering into a texture** | `Surface.lockCanvas` on a TextureView's surface supports full-frame redraws, including Rive's Canvas fallback. `lockHardwareCanvas` on that surface is unsupported. |
| **`GLSurfaceView` and `VideoView`** | A `GLSurfaceView` calls its renderer at the display's rate, and shows what it draws with `--gles on`; without it the view stays blank, as nothing is drawn. The same goes for an app's own EGL code on a `TextureView` or `SurfaceView`, as long as Java or Kotlin makes the context and calls `eglSwapBuffers`: native code can draw in between. (On an Apple Silicon Mac a library's own EGL shows its frames too, also without `--gles on`: see native code below.) In test runs (`--instrument`) only a `TextureView` shows its frames: a `SurfaceView` or `GLSurfaceView` gets no surface there. A `VideoView` prepares, reports its position and completes on time, without picture or sound. Media3 (ExoPlayer) shows video. |
| **Background work** | Supported: started/bound services, JobScheduler, WorkManager, alarms, and simulated FCM pushes (`push`). |

## One process per app

An app runs in one process in apksim, whatever its manifest declares. Activities, services and receivers declared with `android:process` (for example `android:process=":remote"`) run in that process too, on the same main thread:

- In an ordinary launch the `Application` is created, and its `onCreate` runs, once. On a device it runs again in each process the app starts. (A test run creates a fresh `Application` for each test, as it does for any app, but statics persist across tests.)
- Statics, Kotlin `object`s and other singletons exist once, shared by all of the app's components.
- Each native library is loaded once, so its static state (C++ singletons, globals, `JNI_OnLoad` work) is shared too. A library that each process initialises separately can fail on its second initialisation, for example with "already initialized".
- `Process.myPid()`, `getpid()` and other process-wide ids are the same for every component. Code that compares them, or keys state by them, sees one process.
- A service in another process is bound without IPC: `bindService` hands back the service's own binder object, not a proxy, so arguments are not copied through a `Parcel`.
- A content provider declared with another `android:process` is not created at all, neither at startup nor when the app queries its authority. A call to its authority finds no provider: `query`, `getType`, `call(Uri, ...)` and `acquireContentProviderClient` return `null`, and `call(String authority, ...)` throws `IllegalArgumentException` ("Unknown authority").

The supported answer today is one process per app. An app whose processes keep separate state (a library initialised once per process, a singleton with a different implementation in each) needs a guard for the case where both start in one process. Separate apps do get separate processes ([Several Apps at Once](multi-app.md)), but the components of one app do not. A second process for `android:process` is open work ([#877](https://github.com/aglose/apksim/issues/877)).

`android:isolatedProcess` services run in that process too, and `Process.isIsolated()` is false. `android:sharedUserId` is ignored: no other app shares this one's user id or files.

## Recording and media sources

With `--camera fake`, use Camera2 and `MediaRecorder.VideoSource.SURFACE` to record the simulated
camera. Both camcorder profile APIs report sizes up to 1080p. The recorder writes H.264 video and
silent AAC audio in MP4 or 3GP files. It also accepts Canvas frames. CameraX VideoCapture, the legacy
camera API, EGL recording, and recording limits and file rollover are unsupported.

`MediaExtractor`, `MediaMetadataRetriever` and `MediaPlayer` can open finite HTTP and HTTPS sources.
The extractor and retriever download the file during `setDataSource`, so call it off the UI thread.
MediaPlayer downloads during preparation. Use `prepareAsync()` on the UI thread. The limit is 256 MiB.
Redirects with caller-supplied headers or cookies are unsupported. The same format limits as local files
apply. Framework MediaPlayer reports size, duration and playback position, and on a Mac plays the sound of a local
file or asset that macOS can read (MP3, AAC, M4A, WAV, FLAC), which is how Flutter's `audioplayers` plays.
It draws no frames, and a source over HTTP, a `MediaDataSource` and SoundPool stay silent. `MediaSync` supports normal speed and pause with an AudioTrack and timestamped video.

## WebView pages

A `WebView` shows pages when a browser engine is installed beside the runtime: a headless Chromium (`chrome-headless-shell`) unpacked as `work/runtime/web-engine`, or named with `APKSIM_WEB_ENGINE`. It is not part of the download. With it, pages from a URL or a string of HTML load and draw, take touches and typing, navigate, run JavaScript and call the app's JavaScript interfaces, `WebViewClient` and `WebChromeClient`; a test tool reads the page's headings, fields and buttons; cookies and storage are the instance's own; and `--network-allow` and `--no-network` hold for pages as for the app. `file:` addresses (the APK's assets among them), `shouldInterceptRequest`, downloads and file choosers are not supported, and it is a desktop Chromium with a mobile page's emulation, not Android's WebView build.

Without the engine the view is created, takes its place in the layout and keeps its settings, but no page loads: it stays blank, `WebViewClient` and `WebChromeClient` callbacks are never called, JavaScript does not run, and nothing is requested from the network ([#903](https://github.com/aglose/apksim/issues/903)).

## What apksim says about it

When an app meets one of these limits, apksim says so on stderr instead of leaving a blank screen to explain:

- At launch, one line when the manifest declares something apksim ignores (`android:process`, `isolatedProcess`, `sharedUserId`).
- One line the first time in a run that the app loads a WebView page, sends an SMS or starts a `MediaRecorder` with audio. An app that only contains such code gets no line.
- The `gaps` command lists both, and they follow the `[apksim] exit N: ...` line. A native crash also names the functions the library called that apksim does not implement, and a library that makes Linux system calls itself is named as the cause when macOS ends the process for it.

## Key technical constraints

<div class="sim-cards sim-cards--2" markdown>
<div class="sim-card" markdown>
<div class="sim-card-label">Android version</div>
**Single OS version (Android 17 / API 37)**

Apps targeting any `targetSdk` run on Android 17, with `targetSdk`-gated compatibility flags answered per app. Older Android system images (e.g. API 30) are not bundled — use an emulator to test OS-version-specific quirks.
</div>
<div class="sim-card" markdown>
<div class="sim-card-label">Native code</div>
**ABI &amp; 16 KB page alignment on macOS**

Libraries must match the host CPU (`arm64-v8a` on Apple Silicon & arm64 Linux; `x86_64` on x86_64 Linux). On macOS, 4 KB-aligned libraries (pre-NDK r27) fail with a catchable `UnsatisfiedLinkError` if writable `.data`/`.bss` shares a 16 KB page with executable code. Rebuild for 16 KB pages, or use `--skip-library NAME` / experimental `--move-shared-data`.
</div>
<div class="sim-card" markdown>
<div class="sim-card-label">Native graphics &amp; C shim</div>
**JNI class names**

`ClassLoader.loadClass` takes JNI names, such as `java/lang/String` and `[B`, from Java and from native code, on the app's loader and on loaders the app wrote. Calls by reflection (`Method.invoke`) and through JNI's `CallNonvirtualObjectMethod` take them too, as does JNI's `FindClass`. A call through a method handle (`MethodHandles.Lookup`) still refuses them.

**Partial bionic &amp; native stubs**

`libjnigraphics` (`AndroidBitmap_*`) works (no hardware bitmaps), and so do libandroid's asset calls (`AAssetManager_*`, `AAsset_*`), which read the APK's assets. Test runs and `--gles on` use real offscreen GLES when available. Native code can then call OpenGL ES 2 and 3 in a context made current through Java EGL. Without it, native GL calls in such a context do nothing: they report no extensions, and a labelled ES version. On an Apple Silicon Mac with ANGLE (the Android SDK's emulator has it), a library can also make its own context with native EGL and draw into a view (`ANativeWindow_*`, `eglCreateWindowSurface`), without `--gles on`; `--gles off` turns this off. The Linux image has no native EGL. OpenSL ES remains unsupported. On macOS, `APKSIM_AAUDIO=1` enables muted AAudio PCM callback output on the default device. It also reports SDK 37 to native property queries. AAudio recording and blocking writes remain unsupported. Java `AudioTrack` plays audio. A native function apksim does not implement logs its name when called and fails as that function does (`NULL`, 0, an error number or -1). `dlopen` returns `NULL` for system libraries apksim has nothing of (Vulkan, AAudio by default, OpenSL ES, NNAPI, `libmediandk`, `libcamera2ndk`), so an app that probes for one takes its other path. The same holds for functions macOS or Linux has under an Android name but with another behaviour (on Linux `ANativeWindow_fromSurface` among them): they fail instead of crashing the app. The line apksim prints as a library loads names them, and `--jvm -Dapksim.nativeFallthrough=true` binds them to the Mac's or Linux's own again (for one release: say what broke in an issue). Signal handlers a native library installs never run.

**NativeActivity**

An enabled activity that is, or extends, `android.app.NativeActivity` cannot start: its `loadNativeCode` and `getDlError` framework natives are unshadowed, so the APK's native library cannot load. `apksim compat` reports a launcher one (or an enabled alias targeting one) as a likely blocker and another enabled one as partial; components explicitly disabled with `android:enabled="false"` (or a disabled application) are ignored (resource-valued flags are not resolved).
</div>
<div class="sim-card" markdown>
<div class="sim-card-label">Rendering &amp; test threading</div>
**CPU rasterisation &amp; main-thread tests**

AGSL shaders and layer effects run on Metal compute (with scaled bitmaps cached via native CPU bilinear resampling), while HWUI rasterises on one CPU core (busy full-screen frames can take 6–7 ms); a Metal pipeline for HWUI was measured on replayed frames and not adopted: raster time on effect screens fell to about 1 ms, but the process held 112–132 MB more and its first frame came 36–90 ms later. Instrumented tests run Robolectric-style on the main thread; `Thread.sleep` and `runBlocking` pump the main looper while waiting, and `--realtime-clock` switches from simulated to wall-clock time.
</div>
</div>

## Security &amp; sandboxing

An APK executes native and translated bytecode inside the apksim process. On macOS, `sandbox-exec` confines writes inside your home directory to apksim's state folder, denies them to apksim's own install, Homebrew's prefix, `/usr/local` and `/Applications`, and lets an app read nothing in your home directory but apksim's own folders, the Android SDK, your fonts, APK files, and the files or folders the launch names; `~/.ssh`, `~/Documents`, `~/Desktop`, keychains, browser profiles, and other tools' dot folders are all closed. A launch that names a file there other than its APK starts cold.

Treat the sandbox as a guardrail for your own builds — not a security boundary for untrusted or hostile APKs. In Linux Docker containers there is no `sandbox-exec`, so pass `docker run --network none` when you want network isolation.
