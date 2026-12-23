---
description: "Reference for apksim's environment variables, the JVM switches passed with --jvm, and the files and folders it keeps under its state folder."
title: "Environment variables, JVM switches and files"
---

# Configuration reference

## Environment variables

| Variable | Effect |
|---|---|
| `APKSIM_HOME` | Where apksim keeps its state: caches, app data, screenshots (default `~/Library/Application Support/apksim` for a release on a Mac, `$XDG_STATE_HOME/apksim` or `~/.local/state/apksim` on Linux, `work/` for a checkout) |
| `APKSIM_STANDBY=0` | Launch cold and start no warm-launch standby |
| `APKSIM_STANDBY_REFILL=0` | A launch's instance doesn't start the next standby itself (`apksim serve` sets it for its sessions and refills the standby itself, none while its sessions are at `--max`) |
| `APKSIM_STANDBYS=N` | Keep up to N warm-launch standbys ready (1 to 8, default 1), so several apps opened one after another all launch warm, each in its own process. Each waiting standby uses about 45 MB once idle (the test app's, measured for 0.92.0) |
| `APKSIM_LOGCAT=1` | Copy the app's log output to stderr from the start |
| `APKSIM_AAUDIO=1` | On a Mac, give native code AAudio output with callbacks (muted), and report SDK 37 to native property queries, so libraries such as Oboe start. Without it, or for recording, blocking writes and OpenSL ES, native audio does not work |
| `APKSIM_GLES_DIR` | On a Mac, the folder of the ANGLE libraries to use for OpenGL ES, instead of those of the Android SDK's emulator. The Mac releases 0.99.0 to 0.103.0 can load neither, so Flutter apps do not start in them |
| `APKSIM_APK_AOT=0` | Don't build or use per-APK startup caches (`cache/cds/`) on cold launches; `APKSIM_APK_AOT_AUTO=0` uses existing ones but builds none |
| `APKSIM_TEST_AOT=N` | In test runs, build a startup cache for the app and its test APK in the background, once tests of N classes have run (32 is a good number). For running the same two APKs many times with a process per test: each process then takes 5-16% less CPU. The 8 pairs built last are kept, so it does not help a run over more. The processes of `--workers` use it but do not count towards N, and the build takes no slot of `APKSIM_JOBS`. Not set, none is built; one that exists is used, unless `APKSIM_APK_AOT=0` |
| `APKSIM_FLAT_FRAMEWORK=0` | Use the stock `android-all-instrumented-*.jar` instead of the B2-flattened `work/runtime/android-all-flat.jar` (source checkouts) |
| `APKSIM_JDK` | The JDK 24 that build scripts use (from-source builds) |

## JVM switches

Pass these with `--jvm`, for example `--jvm -Dapksim.vsync=grid`.

| Switch | Effect |
|---|---|
| `-Dapksim.timing=verbose` | Finer startup timing marks |
| `-Dapksim.vsync=grid` | Pace frames on a fixed 120 Hz grid instead of the display's vsync |
| `-Dapksim.classCache=false` | Don't reuse translated classes from earlier launches |
| `-Dapksim.baselineProfile=false` | On an app's first launch, don't let its baseline profile choose which classes to translate ahead |
| `-Dapksim.freshDownload=true` | Re-download an `http(s)://` APK URL instead of reusing `cache/downloads/` |
| `-Dapksim.downloadCacheMB=N` | LRU cap in MB for `cache/downloads/` (default 512; 0 for unlimited) |
| `-Dapksim.noCurl=true` | Use the pure-Java parallel ranged HTTP downloader (`-Dapksim.downloadConnections=N`, default 6) instead of `/usr/bin/curl` (useful on high-latency VPNs or custom Java truststores) |
| `-Dapksim.cachedFontMap=false` | Rebuild Android's system font map from `fonts.xml` instead of mapping the cached serialized map |
| `-XX:TieredStopAtLevel=4` | Re-enable C2 compilation on cold launches (cold launches default to C1 after B2 flattening; warm standbys keep C2) |
| `-XX:ReservedCodeCacheSize=N` | Code cache reservation for C1-only launches (default 64m: C1's own 48 MB default forced a full collection every ~7 MB of new code) |
| `-Dapksim.agslCpu=true` | Compile the APK's AGSL shader text to native 4-wide NEON CPU code via `clang++` instead of Metal (macOS arm64; ~95 MB less active shader memory, slower first shader draw; syntax filter is not a security boundary — use only with trusted APKs) |
| `-Dapksim.cpuLayerEffects=true` | Run layer shader effects on the CPU, as HWUI does (for comparisons) |
| `-Dapksim.gpuBitmaps=false` | Resample scaled bitmaps on the CPU |
| `-Dapksim.gpuBitmapsSnap=false` | Leave big scaled bitmap draws that land off whole pixels to the CPU, not snapped |
| `-Dapksim.prewarmShaders=record\|true` | On a Mac, `record` saves the shaders a session ran on Metal when it exits normally, and `true` compiles them before the first activity (off by default, works on a warm launch; [Debugging](debugging.md#prewarm-shaders-on-a-mac)) |
| `-Dapksim.videoAtViewSize=false` | Keep decoded video at the picture's size when the view is bigger, instead of scaling it on VideoToolbox |
| `-Dapksim.mute=true` | Keep audio timing, but play silence |
| `-Dapksim.audio=false` | Turn off sound, and the audio decoders and encoders |
| `-Dapksim.runnerApplication=false` | In test runs, ignore the runner's `newApplication` |
| `-Dapksim.crashes=log` | Log an uncaught exception and keep running, instead of ending the app (to look at a broken screen) |
| `-Dapksim.nativeFallthrough=true` | For one release: bind a native library's imports to any Mac or Linux function of the same name again, as before 0.97.0, instead of refusing those that behave differently from Android's (`gl*` functions stay refused on a Mac). If an app needs it, please report it |
| `-Dapksim.providerFailures=fail` | In running instances, a content provider that throws at startup crashes the launch, as on a device (by default it is logged) |

A launch is warm when it's handed to a pre-booted standby. `--debug`, test runs and most JVM options launch cold,
because the standby read them when it booted. Of the switches above, only `timing`, `vsync`, `classCache`, `baselineProfile`,
`agslCpu`, `crashes`, `providerFailures`, `freshDownload`, `prewarmShaders` and `nativeFallthrough` still launch warm.

## Files and folders

| Path, under the state folder | Contents |
|---|---|
| `app.aot` | The JVM startup cache (`apksim --train` builds it) |
| `cache/cds/` | Per-APK startup caches for cold launches, the 5 built last (and the 8 last of an app and its test APK): built in the background after an APK's first cold launch, or with `apksim --build-apk-aot APK`, and for an app and its test APK together with `APKSIM_TEST_AOT`; read-only to the app on the Mac |
| `cache/classes/` | Translated app classes, per DEX file |
| `cache/downloads/` | APKs downloaded from `http(s)://` CLI URLs (LRU-capped at 512 MB) |
| `cache/framework/` | Inflated framework `resources.arsc` and serialized system font map |
| `cache/NAME.apk-KEY/` | Each APK's manifest, native libraries and inflated DEX files, keyed by the APK's contents (below) |
| `cache/data/PKG/` | Each app's persistent data (`default`, or `instance-N` for extra instances) |
| `cache/data/PKG/SLOT.device/` | What that data slot keeps of the device: `sdcard/` (the app's `/sdcard`), `media.db` (MediaStore's list of it, once the app has used MediaStore) and `settings.properties` (Settings values that differ from the defaults) |
| `tmp/PID/` | Per-instance scratch, including `control.port` and `adb.port` |
| `screenshots/` | Saved screenshots, recordings and flight recorder bundles (`.apkrec`) |

The per-APK cache is keyed by contents, so a copy or re-download of the same build reuses its entry:

- Entries unused for 14 days go, then the least recently used until the rest fit in 2 GB
    (`--jvm -Dapksim.apkCacheMB=N`).
- An entry a running instance uses is never removed.
- Entries from earlier versions (`NAME.apk-MTIME`, no `in-use.lock`) go only after 14 days unused.
- It is safe to delete while nothing runs.

Translated classes are kept to 2 GB too (`--jvm -Dapksim.classCacheMB=N`), the packs used longest ago going first.
