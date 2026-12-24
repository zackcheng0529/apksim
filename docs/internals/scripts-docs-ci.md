# Scripts, the docs folder, the documentation site and CI

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Layout notes
- `scripts/aaudio-output-check.sh` (Mac, default output device) checks PCM16 and float callback output, mono and stereo
  channel masks, mute, pause, flush and restart. `scripts/aaudio-launch-check.sh` (Mac, built runtime, Android SDK 35,
  build-tools 36 and NDK r27) builds a small JNI APK and checks the SDK property, `dlopen` and `dlsym` on cold and
  warm launches with opposite `APKSIM_AAUDIO` settings in a private standby pool.
- `scripts/canvas-check.py APK` (Mac, `mac-native`, start with no other canvas open) starts three instances together.
  It first runs `canvas-preview-check.m` with offscreen windows on a private service. Checks portrait and landscape
  frames, skipping unchanged pictures, refusing direct requests by default, opt-in and disabled previews, malformed messages, service file recovery, Show, Hide,
  switching, Hide All and teardown. The APK runs check one menu, launch labels, offscreen `wshot`, a parked camera permission sheet and its indicator through
  host death and re-election, dismissal, a parked process restart and standalone and headless opt-outs.
- `scripts/`: `setup.sh` (one-time; fetches Temurin 24 with `fetch-jdk.sh` and the released test app with
  `fetch-testapp.sh` when there is no JDK 24 or Android SDK; retries Gradle `deps` on HTTP 429 after
  20 and 60 seconds, as hosted Mac runners can hit Maven Central’s rate limit), `jdk.sh` (sourced: finds the JDK 24 every build script
  uses; `build.sh` records it in `work/jdk.path` for the launcher), `build.sh` (Java → `work/apksim.jar`), `build-native.sh`, `train.sh` (AOT cache; `check-train-status.sh`, a quick check, has its exit statuses),
  `bench.py` (launch times, cold and warm; `--mem` adds footprints; `--load cores,2x` adds launches beside that many spinning processes, interleaved with quiet ones; `--headless`; in the Linux image `--cold` only, mounted at `/opt/apksim/scripts`), `compare.py` (`compare.py RUNS APK... [--cold] [--hold SEC] [--no-android-cli]`: the same APK headless on apksim and, when the user's own Android CLI is installed (`ANDROID_CLI_APKSIM=1 android apksim -- APK --headless --instance NAME`; flags and log lines taken from its own `help` output and log, checked against droidsim 0.1.0; a different build may change them), interleaved with the order alternating each run, after one unmeasured launch per tool; wall time from starting the launcher to each tool's own first-frame log line, read on this script's clock, and footprint `--hold` seconds (default 10) after it, with apksim's standby beside an instance; prints the load average and warns when the machine is busy. The Android CLI leg is skipped, apksim measured alone, when `android` is missing, has no `apksim` command or asks for input (its first-run download is never accepted for the user). Needs the Mac, not run in CI, run by hand before a release note quotes a comparison. The Android SDK License Agreement (https://developer.android.com/studio/terms, read 2026-12-16) has no benchmark, results-disclosure or confidentiality clause, so the README quotes this script's numbers; rerun it on a quiet machine before changing them), `beam-bench.py` (beamed sessions through an agent of its own, in a temporary state folder with a clone of the startup cache (or `--state`; it stops when the launcher would not use that cache, unless `--no-startup-cache`), as a trusted page: page start to first frame for a build the agent never saw, the same build again, and a second build of the same app with the same DEX files (`--mode new|same|sibling`); with the instance's own counts of classes translated ahead and saved; by hand), `startup-gate.py` (CI's startup-time gate: this build against an anchor
  release, interleaved; with `--config scripts/footprint-gate.json` the idle-footprint gate against another;
  docs/startup-gate.md), `test-cpu-gate.py` (CPU-seconds of a slice of the test app's suite, this build against an
  anchor release in turns: one process, isolated processes, a first run on an empty class cache; folders or `image:NAME`;
  on a Mac that counts them it judges instructions retired, which vary by 1-4% where CPU-seconds vary by 8-11%;
  docs/test-cpu-gate.md), `drive.py` (control channel client), `ctl.py` (find and drive running instances, app
  data), `fleet.py` (N headless instances driven through one script at once: results, readiness, memory; see
  docs/parallel.md), `throughput.py` (tests a minute, CPU-seconds a test, cores busy and peak memory of instrument.py
  over a grid of workers, shards, isolation and groups (a number, `-auto` or several sizes), arms interleaved as in `bench.py`; usable
  cores and memory from the affinity and the cgroup; `--wrap CMD` puts each run under a lock and starts the clock inside
  it, `--max-others CORES` leaves out runs beside a busy neighbour, `--table FILE...` pools `--json` files; tests that passed only when `--retry-isolated` ran them
  again are counted apart (`apksim.retried` in the XML). The JSON stores `outcomes_sha256` over sorted (class, method,
  outcome) triples including repeats. Only complete, successful runs matching the first arm without retries can win.
  A missing digest (older JSON) leaves the table readable but the arm out of the recommendations. A run of no
  tests exits 1, and a signal ends the run with its processes; shipped beside `instrument.py` on Mac and in the Linux
  image; `throughput-check.py` in CI's quick checks runs it and the real
  `instrument.py` against a stand-in apksim, and `.github/workflows/throughput.yml` on GitHub's runners, by hand; docs/parallel.md "Measuring a machine").
  `docs/ci-quickstart.md` links the app-side `docs/skills/apksim-ci/SKILL.md` and both example workflows. Its nav
  entry puts it in the site's generated llms.txt when the release becomes latest. `docs/examples/device-tests.yml`
  starts with one process on Linux and optionally compares worker counts after the test gate. Its verify modes
  use `throughput.py --compare-xml` to check a fresh run and three runs with remembered timings against the
  reference by suite, class, method and outcome, including repeats. The docs job runs `ci-recipes-check.py`
  on both workflows and the skill (YAML, Bash syntax and the runner options).
  `docs/examples/parallel-tests.yml` shows a multi-suite job on a hosted Mac, a persistent Mac or a Linux runner
  (docs/parallel.md "Runner recipes"). The experiment and the remaining measurements are in docs/throughput-plan.md.
  Other scripts include `scene.py` (a scene: roles with their own APK, device and options driven step by step,
  waiting on one another, against one shared fixture; `scene-check.sh` in CI; docs/scenes.md), `snapshot.py` (ci-smoke.sh keeps the instance logs from each pass as snapshot-*.log, #952; screenshot tests: screens × device/appearance/locale/fontscale matrix against
  goldens, HTML report, `--update`; see docs/snapshots.md), `visual-diff.py` (the pull request's visual diff against the default branch: `report`, `default-branch`, `guard`; `visual-diff-check.py` checks it with a stand-in run; ci.yml's `visual-diff` job, and `.github/workflows/visual-diff.yml` for the goldens guard; docs/visual-diff.md), `instrument.py` (androidTest suites, JUnit XML;
  `--apksim CMD` runs the Linux image instead; `--test-timeout SEC` kills a process stuck SEC s on one test;
  `instrument-check.py` checks how it handles a process that dies or hangs,
  against a stand-in apksim), `accounting.py` (what instrument.py says bounded a run: docs/parallel.md, "What bounded a run"),
  `suitetimes.py` (the test times a suite's runs leave for the next: docs/parallel.md, "Remembered times"),
  `suites.py` (instrument.py `--suites FILE`: several suites in one run, one budget, one summary and XML: docs/parallel.md,
  "Several suites in one run"; `suites-check.py` in CI's quick checks, against instrument-check.py's stand-in apksim),
  `workers.py` (instrument.py `--workers`: processes that stay up and take classes from one
  queue, docs/workers.md; `workers-check.py` checks them on the test app), `affected.py` (instrument.py's test-impact recording and selection and its
  time-balanced shards, see docs/affected-tests.md; `affected-check.py` checks them on the test app, with files broken
  and rebuilt, in CI by a job of its own, `affected-apks`), `capacity.py` (the machine's usable cores and memory, what `-j auto` and `--shards auto` make of them, and
  the slots runs share with `APKSIM_JOBS`; `capacity-check.py` in CI's `instrument-checks`, made-up `/proc` and `/sys` trees and real
  processes), `affected-ci.py` (a pull request's affected-tests plan from the default branch's published map:
  `meta`, `plan` and `run`, falling back to the whole suite with a reason when the map is missing, foreign or stale;
  `affected-ci-check.py` checks it on a made-up repository in CI's quick checks; docs/examples/affected-tests.yml),
  `subsystem-audit.py APK...` (which device subsystems an APK refers to, against a status table at the top of the script:
  simulated / partial / in progress / missing and the option that drives each; references come from decoding every
  method's instructions and are counted for the app's own classes, its libraries and the manifest separately; also
  manifest attributes by resource id, `lib/*/*.so` imports, `--json`; update the table when a stand-in lands;
  `subsystem-audit-check.py` in CI's quick checks, with `testapks/subsystem-audit-fixture`'s binary manifest),
  `compat.py` (apksim compat, website/docs/devices-and-launch-options.md "Check an APK before launch"):
  reuse subsystem-audit's binary manifest reader, subsystem rules and status, read DEX type and method IDs
  instead of walking instructions, decode prototypes for candidate native methods and look up exact signatures.
  `stub-census.sh --update` also writes `scripts/compat-stubs.tsv` (public Android natives returning defaults,
  generated from unshadowed and registered-unbound rows, checked alongside the census). `so-imports.py` supplies
  the loader checks (native.md). `compat-check.py` checks the packaged report on the test app including loader-
  and bitmap-fixture in ci-smoke.sh's app leg and the installed Mac release check. Also checks split hints,
  absent ABI, missing DT_NEEDED libraries, missing imports and method overloads. The `native-activity`
  finding walks enabled `<activity>` entries and enabled `<activity-alias>` entries (targetActivity resolved
  the same way, with the alias's own launcher filter) through the DEX `class_defs` superclass chain,
  resolving relative names against the package, to `android.app.NativeActivity`; a launcher one is a
  likely blocker, another partial, and components disabled with a literal `android:enabled="false"` (or a
  disabled application) are ignored (resource-valued flags are not resolved). DEX files are read in
  Android's numeric `classes.dex`, `classes2.dex`, ... order and the first definition wins; `parse_axml(ends=True)`
  yields end tags, so launcher filters are counted only in the declaring component's subtree. The Mac release check
  passes its installed launcher for the extra APK cases. On a Mac the 55 MB Home Assistant APK in corpus.json took 0.58–0.79 s
  for a scan including process startup, the 123 MB mpv APK 0.11–0.17 s (three runs each).
  `coverage-diff.py` / `coverage-diff-check.py` (changed lines of a PR against merged coverage; CI quick check on made-up
  files; docs/coverage.md "Changed lines"),
  `native-census.py` (CI quick check: every NDK symbol has a status in `scripts/native-census.tsv`, the shims' tables and the
  generated `native/native_census.h` agree with it, and no variadic or `va_list` function is taken from macOS; `--update`,
  `--compare`; native.md "The native census"), `gen-ndk-returns.py` (makes `scripts/ndk-variadics.tsv`, `native/ndk_returns.h` and `native/gles_abi.h` from an NDK), `native-stubs-check.py` (in
  `native-loader-check.sh`, so in `mac-native`; or by hand after `build-native.sh`: what the stubs of missing imports return, how a `gl*` one calls a real GLES, and which of the host's names are bound; native.md "missing_stub"),
  `native-gl-check.py [APK] [--port N] [--require]` (by hand, on a Mac with ANGLE: native code's EGL window on screen, `apksim://nativegl`: pixels, pace, rotation, back and again; "skipped" without a GLES library; native.md "Native EGL"),
  `baseline-profile.py` (Baseline Profiles in ART's text form: `check` against an APK's DEX files with a DEX reader of its own, `merge`, `compare`; ships
  with the release and the image) / `baseline-profile-check.py APP [--image I]` (`--record-profile` on the test app: rules against the DEX files, where the start
  ends, the same screens with and without recording, a restart and a System.exit, files that cannot be written, bad options, and the SDK's `profgen` when it is installed; `ci-smoke.sh`'s replay leg),
  `check-claude-hooks.py` (CI quick check: which commands `.claude/hooks/guard-command.py` refuses, in a throwaway
  repository: a squash without an author email, auto-merge, `pkill` on apksim's JVMs, and discarding uncommitted work in
  the main checkout but not in a linked worktree, dropping stashes. It reads the command's text, so `sh -c '...'` or a script passes it. A
  pull request that changes only `.claude/` skips the quick checks: run it by hand),
  `check-shipped-scripts.py` (CI quick check, by reading: every script the launcher runs is in the release, and in the Linux
  image or, at each place that runs it, behind `has_script`, which refuses; the image's list is
  `docker/scripts.list`; issue 1130),
  `check-launch-options.py` (CI quick check: every option the launcher parses has a row in `launch-options.tsv`, yes /
  server-only (the server adds it itself; a page cannot name it) / `no: REASON` for serve, beam (a surface of its own:
  its few `serve.beam` branches are named in the script) and mcp, matched by line against `Catalog.LAUNCH_OPTIONS`, what Session/Serve add and
  mcp.py's list; `no: undecided` only for the cells in `launch-options-undecided.txt`: decide a new option, do not add it
  there), `check-avd.sh` (CI quick check: `scripts/avd.sh` in a scratch home with a stand-in launcher, no Studio,
  SDK or JVM: install's files, refusals and write order, the device names against `Device.java`/`Fold.java`, Studio's
  Start flags to launcher arguments, FATAL lines, Wipe Data, uninstall's pid check; see "adb device"), `check-exit-statuses.sh` (`--timeout` 124, the ANR watchdog 11 and what must not trip it, docs/exit-statuses.md, and why a library did not load in the exit line of a later crash, which ci-smoke's app leg checks too; the
  docker part is in `ci-smoke.sh`'s exit section),
  `second-touch-check.sh` (manual: SDK 35 and build-tools 36, headless pointer order and ignored contacts),
  `check-translator.sh` (runs `FrameTimerClockCheck.java` for busy and idle projections, then
  translates and runs `testapks/translator-fixture`, the `monitors-*` ones again with line numbers and D8's debug one with `--coverage`'s counters, see "Instrumentation tests"),
  `worker-timer-check.sh` (manual, Android SDK 35 and build-tools 36: starts an APK headless and checks
  worker deadlines during a normal Host turn),
  `class-cache-key-check.py` (CI quick check: the translator and the classes the class cache's key covers use nothing
  outside it that could change a translation: another apksim class unless its `ALLOWED` table says why it cannot, a
  system property `ClassCache.open` adds no suffix for, a class or resource loaded by name; and, through
  `ClassCacheKeyCheck` on the built jar, that what the key leaves out outside `dev/apksim/` are same-kind copies of
  keyed jars' classes and that the key changes with the Android jar's name and the JDK's release;
  translator-and-caches.md),
  `dex-cache-check.sh` (ci.yml's `suites` leg; `APP TEST OUT [IMAGE]`: two launches of `DexLoadingTest` tests on one
  state folder, where the second translates no class the app loads at run time and a class a hot fix replaced stays
  replaced; a run that loads no code opens no cache for it; translator-and-caches.md "Code loaded at run time"),
  `check-class-cache-hints.sh` (CI quick check, `ClassCacheHintsCheck`: which load-hint lists `AppClasses.hintsUsable`
  takes, both rules at their bounds; a cache with no list of its own borrows the newest under another key by the
  list's own time, read only, its first save writes it, and its own list wins; opening sets its folder's and its
  list's times; a save's sweep drops lists unused for 14 days, links a day-old key folder's younger lists into the
  current one, keeping their time and never over one it has, and leaves a folder used within the day; the key is
  the same from a copy of the jar in another folder or with its entries reordered and re-timed; a process whose jar
  is renamed over keeps no classes (`ClassCache.JarNote`), for a change of time or of size alone),
  `check-baseline-profile.sh [APK...]` (CI quick check; the `minified` leg runs its other half, on the minified test app: `BaselineProfileCheck` encodes
  V010_P profiles as androidx.profileinstaller writes them and reads them back field for field, up to 255 DEX files
  and one of 65,536 methods; malformed files (other magics and versions, every cut of the file, its zlib stream and
  its body, sizes and counts past them, a body over 16 MB) must throw what `AppClasses.queueProfile` catches, in
  time, without allocating what they claim; each APK's profile must name its `classes*.dex` entries by zip CRC-32
  with indices inside their tables), `check-upload-digest.sh` (CI quick check, `CatalogDigestCheck`: `Catalog.upload`
  and its `TrailingDigest` store an upload as `uploads/<sha256>.apk` of the bytes sent, for sizes around the 256 KB
  buffers, with and without a length, in odd read sizes, with a body that pauses and a hash held behind; a wrong
  expected SHA-256 is refused with nothing stored; every failure leaves no `incoming-*.part` and no digest thread).
  Each of these three takes `--jar PATH`, for its own proof: a copy of the jar with one behaviour broken must fail
  it.
  `gpu-check.py PORT` (GPU rejection reasons and interval reset on a settled test app, ci-smoke app leg,
  or `--metal APP.apk` on a Mac for two isolated launches recording and reusing the Shader tab's pipeline, and a `fast-drag` over it that must stay on the GPU),
  `input-order-check.py PORT [--limits]` (Back, keys and text before and after an `open` reach the screen they were sent to, Back on the root activity and in the three-button bar too, reads answered meanwhile; ci-smoke's app leg; `--limits`: the 5 s and 20 s waits instead, the first on `apksim://edittext?window=never`, which takes its window away before its first layout, on the `--sysfs` instance of the leg's shorter lane; the log line for text no window takes is in `crossapp-check.py`),
  `agent-controls-check.py PORT` (two clients, lease takeover, cursor toggle, IME transfer to and from an editor and retention under a confirmation alert, independent event reads in ci-smoke's app leg),
  `control-echo-check.py` (CI quick check, no instance: `drive.py` and `ctl.py` against a fake control socket with a made-up string; the instance must get each command whole, and the clients print its length, not the text; control-commands.md),
  `external-binders-check.sh [APK] [APKSIM_ROOT]` (runs `selftest external-binders` and `dev.apksim.ExternalBindersIsolationTest` in one JVM under `SimRunner`: lazy allocation, synthetic package merge, multi-service & rebind tokens, and instrumentation teardown isolation; in `ci-smoke.sh` app leg),
  `fused-location-pilot-check.sh [APK] [TEST_APK]` (manual source-checkout check for `--experimental-gms-location` #1011; not in `ci-smoke.sh` since the Docker image does not stage `work/experimental/`: out-of-JAR check, disabled baseline, fine/coarse-only/date-line/revoked/cleared/fresh-launch fixes, and `FusedLocationInstrumentTest` under `--instrument`),
  `mcp-check.py` (both MCP protocol eras, a test-app journey, the agent controls across an app restart, process death with an unsaved draft and a saved back stack, errors and timeouts),
  `webrtc-check.py PORT` (H.264 over a peer connection into the test app's `webrtc` module: frames decoded, the four
  colours and a moving square by pixels, ci-smoke's app leg; `--url` from a WHEP server, by hand),
  `wearable-pilot-check.sh [APK]` (manual source-checkout check for `--experimental-gms-wearable` #1026; not in `ci-smoke.sh` since the Docker image does not stage `work/experimental/`: out-of-JAR check, disabled baseline, unpaired error, 3-node targeted routing + `/sync today` path round-trip + broker-quit cleanup + socket rebind, two simultaneous parallel pairs, and fresh launch),
  `frame-order-check.sh PORT [DIR]` (a frame's drawing comes before the messages it posted, and once, on `apksim://frame-order`, frame commit callbacks run once per registration, and a view or a Compose layer such a message moves is in every frame; ci-smoke's app leg),
  `check-web-engine.py [--port N]` (a WebView's browser engine in the test app's `apksim://web` screen, pages from a server of its own: content for a test tool, taps, typing, a JavaScript interface, navigation callbacks, history, cookies and storage, fresh data, the allow-list from inside a page and the sandbox behind it; skipped with a line where no engine is installed; Mac, by hand, half a minute; not in CI: web-engine.md),
  `flutter-check.py [APK] [--launcher PATH] [--only CASE,...] [--list]` (Flutter apps with the APK's own engine, on `testapks/flutter-fixture`: a case per feature, each from the app's own lines, `shot`'s pixels and `nodes`; logs and pictures in `work/flutter-check`; Mac, by hand, about two minutes, `pace_large` holds a frame per vsync in a 2560x1600 window, `shader_cache` that a third launch keeps no new Metal source (native.md "Native EGL"), needs the APK from the fixture's `build.sh` and ANGLE (native.md "Native EGL"); not in CI),
  `test-window-check.py` (Mac, by hand: `--window` with `--instrument` shows each test's screen, issue 881), `mediaplayer-sound-check.py PORT` (Mac, by hand: the framework MediaPlayer is heard through `audiowatch` on the test app's `apksim://mediaplayer`, media.md), `check-maestro-driver.sh` (quick checks: `MaestroDriver.adapt` on the server of each Maestro driver it knows, adb.md "Maestro"), `maestro.py`, `maestro-lifecycle.yaml`, `maestro-text.yaml` and `maestro-check.yaml` (local Maestro lifecycle, typing and direct adb tests, see adb.md), `adb-check.py` (the adb device as a tool's on-device server uses it, and `logcat -v long -v epoch` and `-B` as Android Studio and liblog read them, see "adb device"), `perfetto-check.py` (Perfetto tracing: `--trace`/`--trace-samples`, control `trace start`/`stop`, `adb shell perfetto` and `atrace`, validating emitted `.perfetto-trace` protobuf packets, slices, counters and callstack samples; in `ci-smoke.sh` app leg), `adb-emu-check.py` (`--adb emulator`: listed as `emulator-N`, `adb emu ping|avd|status|kill`, a wrong console token refused, the exit line; Mac, by hand; issue 879), `adb-harness-check.py` (what a harness written for the emulator needs: `--adb emulator:N`, the shell's exit status and file commands, a `screenrecord` job with its `/proc/PID`, `am force-stop` with the device answering, `pm clear` and `adb install -r` of another build as relaunches; Mac, by hand; adb.md "A test harness's emulator"), `avd-check.py` (`apksim avd`, issue 878: install's files, Android Studio's own sdklib and EmulatorCommandBuilder and adblib console run against the AVD through `avd-studio-probe.java`, Start's command lines run as Studio runs them, Stop by `adb emu kill` and by SIGTERM, a second AVD, FATAL lines, a stale lock, Studio's Wipe Data, uninstall; all in a scratch HOME and SDK clone with a private adb server, and it fails if the real SDK or `~/.android/avd` changed; Mac, by hand), `video-check.py` (recorded
  video over `--control`: selftest on the H.264 fixture clip, `apksim://video`, no HEVC decoder listed; `--hevc` for an
  image built with it: the HEVC clip and the Settings clip; CI runs it in both Linux
  images from `ci-smoke.sh`), `multiapp-check.sh` (`apksim os`: two apps from the home screen, 120 fps in the window with the other in the background, gestures (home, recents, quick switch along the bar, Back from the edges, the drawer), predictive back, three-button navigation, the notification shade and quick settings, an icon moved on home, the weather line, cached icons, an app closed and reopened, a cross-app result that stays pending across a task switch and then arrives once, quit ends every app, SIGTERM ends one still starting, an HTTP request to the control port runs nothing; Mac only, by hand; `--parse-check` runs the nodes parsers on any host and is one of CI's quick checks; docs/multi-app.md), `surfacewatch-check.sh` (the shared-surface feed through `native/surfaceclient.m` on the test app: 120 fps, release protocol, rings, late attach; Mac only, by hand; docs/shared-surfaces.md), `swipe-check.py` (a timed swipe flings, a held press does not scroll; `ci-smoke.sh`), `ui-inspect-check.py` (the `ui` inspection on `apksim://inspect`: tree, provenance, ids, `since`, hit test, details, names, recomposition counts, attributes; `--minified` on the R8 build type, where Compose is read from accessibility; `ci-smoke.sh`, both, and the minified leg also checks that the build's baseline profile is found, parsed and matched to its DEX file at its first launch), `timer-check.py` (app timers
  against real time and onUserInteraction per input path, on the test app's `apksim://timer`), `idle-zoo-check.py` (`settle` against each source of "the app still has work" on `apksim://idle-zoo`, alone and in combinations, known failures in `idle-zoo-known.txt`; also against `--max-fps 10` with `--tag maxfps10`; by hand, not in CI), `bundle-index-check.py` (the bundle index and its merge, no apksim; CI quick check), `bundle-check.py` (failure
  bundles, see "Instrumentation tests"), `observer-gate.py` (a suite run plain and with every observer on, bundles
  of all tests, movies, the flight recorder's net and db channels and coverage, compared test by test: same tests, same
  outcomes, observed wall time within a factor (3); `--compare` runs the comparison on two XMLs; `--window MODE` adds the test-run window (issue 881) to the observed run; CI's `options` leg runs it alone on a
  subset: the UI-heavy classes and the FailureBundle* ones, run with `-e failOnPurpose true`; the whole test app's suite
  is 488 tests, 64 s plain on the Mac, and passes the gate),
  `beam-check.py` (`apksim beam` and
  `serve --allow-beam` started and driven as a page would, docs/beam.md), `beam-parity.py` (the app in its window
  against the same app beamed into Chrome, same input: new frames per display refresh, fps, CPU, latency),
  `beam-attach-page-check.py` (a session moved to apksim's window and back into a tab by the page, in headless Chrome:
  offered on a new visit instead of a second start, the same process, Stop on one the window has; the protocol is
  `beam-check.py --only attach`),
  `beam-page-check.py` (the page's start on this Mac in Chrome: Stop while the agent has not answered, a full agent's
  fallback to the server), `beam-size-check.py` (Fill mode and the simulator window as two views of one display, in
  Chrome), `beam-move-check.py` (a running session moved between the server and this Mac with no blank frame, and
  with its data, in Chrome), `beam-onboard-check.py` (`serve --offer-install`: the page's "Run it on your Mac" card
  drawn only when it should be (not in a browser without the loopback permission either), nothing the page hides
  drawn, `?install=0` and the server's default turning it off, no request to the agent's port
  before a click, and Continue waiting for an agent started meanwhile and moving the session there with its data, in
  Chrome), `beam-launchd-check.py` (the launchd agent's jobs and its socket-activated start and idle exit, with a
  stand-in for launchd; `--real` installs a test LaunchAgent), `beam-version-check.py` (a page switching the version,
  issue 768: upgrade, downgrade, refusals, busy, failed downloads, in a HOME of its own with stand-ins for launchd,
  `osascript` and GitHub; with an APK also switches before and after running sessions and their saves, with `--page` the
  built-in page's button in Chrome; run by hand on a Mac, CI has only `check-use.sh`),
  `check-launch-config.sh` (the launcher's saved-options loader and `launch-config.sh`; `finder.sh` is Mac-only),
  `runner-hook-check.py` (CI quick check: the self-hosted Mac's job-started hook, `runner-job-started.sh`, on 26 made-up events, forks, `main` and
  other jobs among them; a refusal must kill the process that stands for the runner's worker; about 5 s),
  `check-gnu-tools.sh` (CI quick check, issue 1113: GNU's tools ahead of macOS's in PATH, as with Homebrew coreutils'
  `gnubin`. Fails on a BSD-only call through PATH in any script, workflow or runtime class (`stat -f`, `cp -c`, `date -r`,
  `base64 -D`, `mktemp -t NAME`, `sed -i ''`...: name the system's tool, `/usr/bin/stat`, or use a form both take; by
  pattern, so not a command put together from variables), and runs the launcher's `apk_cds_info` with GNU-style
  stand-ins and with a `stat` that answers something else or a line too many. A pattern needs a line in the script's own
  list of BSD-only calls, or the check fails. `--shims DIR` writes the stand-ins, with which release.yml's
  package job trains the installed release and looks for a per-APK cache with a numeric name),
  `check-loopback-bind.sh` (quick check, Mac with built native libraries; skipped on Linux: a socket bound under `--no-network` is on loopback, network.md `loopback.c`),
  `check-state-folders.sh` (CI quick check: where an installed release keeps its state, the one-time move out of `~/.apksim` that leaves droidsim's files, `APKSIM_HOME` and a checkout, on stand-in installs in a HOME of its own, a space in the Mac's path included; `--e2e APK` on a Mac also launches the APK from an installed release made of this checkout, cold and with a standby, and crashes it for the hook),
  `watch-round-check.py` (the device sensor loop in `ci-smoke.sh` compares default and raw watch screenshots pixel by pixel and checks identical phone PNGs),
  `skin-check.py` (`apksim skin` against a frame drawn with a known hole), `share-check.py` and `share-swarm.java` (a
  shared serve session's view-only link and many viewers at once, see "apksim serve"), `rec-check.py` (the flight recorder against the test app and the network fixture: every channel, a checkpoint read
  back, the saved bundle, a crash bundle), `replay-check.py` (ci-smoke replay leg, the test app with the
  fixture stopped, including comparisons at quiet and mid-touch cutoffs, a live tap after cancellation,
  the checkpoint boundary, invalid offsets, conflicting input mode and missing timestamps),
  `takeover-check.py` (ci-smoke serve leg, token, inspector and cutoff refusals, a saved session replayed into
  Trips and a live rename in all three network modes. It runs inside the second server's container with
  `--state /opt/apksim/work` to check cleanup, an APK mismatch, refused checkpoint sizes and journal commands.
  By hand, `--chrome` checks the report and viewer, and `--short-idle` with `serve --idle 4` checks a longer
  replay and idle expiry after handoff),
  `replay-adb.py` (a flight recording replayed on a device over adb, shipped in
  releases; `replay-adb-check.py` checks its plan on a synthetic bundle, no device, CI quick checks), `device-profile-json-check.py` (JSON device profiles, the default profile, the `wear` and `auto` presets), `beam-device-check.py` (`apksim beam
  to-device` against a stand-in `adb` and a temporary state folder), `check-device-proxy.sh [APK[=yes|no]...]` (a device
  session's network inspector without a device, CI quick checks: the proxy driven by the JDK's HTTP client, the device's
  proxy setting put back on every end against `standin-adb.sh`, a stand-in `adb` with one device kept in a folder, and
  whether each APK trusts user CAs; docs/beam.md "The inspector on a device"; runs may overlap: none ends
  another's watchdog, which `check-proxy-watchdogs.sh`, a quick check too, looks at with two runs and a stand-in for a third's, issue 1177), `tabfiles-check.py` (a tab's file pushes and their
  refusals, and a recording saved and downloaded, against a running `apksim serve --allow-rec`), `kept-check.py` (kept
  sessions on a running `apksim serve --keep-max N`),
  `crawl.py` (explores an APK's screens breadth-first over the control channel: graph, replayable paths, a capture per
  screen per matrix combination, crashes, `--base` comparison of two builds, `--seed`/`--only` walks, `--record-deps` per-screen classes, sources and resources; each replay from the data the app had at its launch: an instance whose app wrote since is launched again on an emptied slot, `relaunches` in crawl.json, `--keep-app-state` for the old way; `--keep-data` with `-j N`, each instance on a clone of the prepared slot; `--autofill` signs each launch in with the app's saved sign-in and a start screen with a password field otherwise warns that the walk stays signed out (`signin` in crawl.json, which also records `timezone`: UTC); SIGTERM/SIGINT write what is known, `stopped`, exit 143; every crawl.json names `unexplored`, `partly_explored` and `cut_by`, and `--seed RUN --only-file IDS` goes on from there; docs/crawl.md; `crawl-select.py` picks the screens a PR's changed files can affect from a seed's per-screen deps (`crawl-select-check.py`; `crawl-diff-seed-check.py`: gone screens, `edge_changes` and unstable screens on a synthetic graph) and `--diff-seed SEED` walks only those, reusing the seed's other screens and writing a semantic `ui_diff` (docs/crawl.md; `--json` says why per screen (`screens`), `ignored`, `unplaced` (changed sources no screen ran), `full` (file and rule) and `diff_controls`; a constants-only file selects the screens of the files that mention its constants, a screen never explored is selected by any non-ignored change, so a baseline with one never answers `none`; a changed handler is only a `diff_controls: all` suggestion, and runtime `.txt`/`.md` content selects nothing); `crawl-check.py` checks it; a screen whose content changed when read again `--stable-ms` later, or that was reached while the app's requests failed (`network failures`), is `unstable` in crawl.json, and `--diff-seed`/`--base` list such pairs apart as `unstable`, not changed/new/gone (docs/crawl.md "Unstable screens", `apksim://unstable?mode=tick|fail`, `--no-stability-check`, `--fail-on-unstable`); a screen whose path no longer replays (live data) is `flaky` and its controls are still tried where the path leads now, docs/crawl.md "Screens whose replay is not exact", `crawl-replay-check.py` on a stand-in app; `--freeze-network` (one shared `OUT/network.har` via `--network-unmatched fetch:FILE`, clock pinned to start, `crawl-freeze-check.py`) and `--deterministic` (stop walking past routes that do not replay); screen ids ignore label length changes (`crawl-ids-check.py`); plain walks (no `--base`/`--sweep`) run on the GPU with `--max-fps 30 --audio off --anim-scale 0`, `-Dapksim.lazyRaster=true`, `-Dapksim.fastTransitions=true`, combined `ui-tree`, in-process `wait-tree`, `fast-drag`, `Settle.check` tree-quiet fast-exit, shared standby pool (`APKSIM_STANDBY_POOL=2`, 400 ms stagger), capped crawl JVM memory (`APKSIM_CRAWL_MEM=1`, `-Xms128m -Xmx512m`), async worker retirement on per-generation slots, WAL-incremental SQLite hashing, navigation-constant learning, screen-variant / sibling-template deduplication (`--no-dedup-variants`, `variant_aliases`, multi-window overlay guard, `--diff-seed` carried-destination protection), action-level work stealing, in-place / warm-`restart` reuse, and inline capture of the default combination: a ~169-screen app with `-j 6` and light captures, 8,762 s → 966 s, issue 623),
  `pr-evidence.py` (docs/bug-to-pr.md: a recorded bug to pull request evidence, shipped in releases and the image beside
  `crawl.py`: `baseline` (crawl.py `--record-deps` to `--depth`, crawl.py's `--max-depth`, going on from screens a budget
  left unexplored, counting the screens with no deps and why), `verify` (the recording replayed on a base and a new
  build side by side with `-Dapksim.networkTrace=true`: a pasteable verdict with the first divergence's label, pixels
  and region, read from the point's diff.png by crawl.py's `diff_regions`, and requests recorded against asked; exit 0
  for base matched and new diverged, or both matched with `--expect same`; a recording that ends in a crash (its manifest's `crash`) passes when the base
  crashes and the new build does not, and a base crash on any other recording is FAIL; no compared point, or a replay
  without a finished `report.json`, is no verdict, exit 2; unanswered requests are counted from the replay log's
  `network replay:` lines, and app text in the Markdown goes in code spans without query strings; the walks' `--data-slots` and `--fresh` after `--` are not given to
  a replay, which has its own slot), `diff` (`crawl-select.py --explored-only`
  by default, `--cautious` for its own default, then the `--seed --only-file --diff-seed` walk with the baseline's saved
  options), `comment` (Markdown, pictures copied under stable names, `--image-base URL`; a walk's section also names transitions added/removed/retargeted from `edge_changes`, drive.py commands that reach each new, gone or crashing screen, and an "incomplete" banner when a budget, signal or partly explored screen cut the walk, with a note on `gone` and `removed` that they may be unreached, issue 820; `unit_checks` in `pr-evidence-check.py` covers it; docs/bug-to-pr.md "Walking every pull request" has the two CI workflows) and `run` for all four;
  `--hermetic` (docs/ci-network-replay.md: unanswered requests or no network channel is INCONCLUSIVE, exit 2; a base that differs on a non-crash recording is labelled BASELINE NOT REPRODUCED; `redact` strips credentials and id-like path segments from what verify prints); `--base-option`/`--new-option` give one build its own launch options; `pr-evidence-check.py APP [OUT] [--image IMAGE]`
  checks it on the test app, the "fix" a `--feature android.hardware.bluetooth_le=false` launch whose line the Bluetooth
  screen shows, in `ci-smoke.sh`'s crawl part inside the image; a replay applies the flags a recording was made with
  over its own, so the recording is made without that flag; `docs/skills/apksim-bug-to-pr/SKILL.md` is a Claude Code
  skill a user's repository copies),
  `playout-check.cjs` (Node, CI quick-checks job via `run-quick-checks.py`, serve.html's decoded queue under simulated network jitter,
  startup and idle feedback, a slower display, delayed stills, a hidden tab, clock changes, resizing and teardown),
  `serve-check.py` (a running `apksim serve` driven as a browser tab, see
  "apksim serve"; `check_still`: still frames, docs/serve.md "Stream"), `netem-check.py` (measures `apksim serve` VP9 and
  H.264 streams, adaptive vs pinned bitrate, across `tc netem` RTT/loss/bandwidth grids in two Docker containers on a
  bridge network, reusing `serve-check.py`'s client; by hand, not in CI; serve-and-beam.md "Internet links and warm
  standbys on Linux"), `standby-linux-bench.py` (benchmarks `apksim serve --warm-standby 1` vs `0` in Linux Docker
  images: interleaved cold vs warm first frame, standby idle RSS/PSS/cgroup memory and CPU, 2-4 concurrent sessions
  including tight cgroup memory limits, and pre-warmed cache volume mounts; by hand, not in CI), `still-frame-check.py PORT [--shots INSTANCE_DIR
  LOCAL_DIR]` (an instance's still frames: one after each settled screen, the PNG equal to `shot`, H.264 deltas after
  it, none for a stream that did not ask; ci-smoke's app part), `still-page-check.py URL [--no-shot]` (the page's
  still frames in Chrome: the canvas equal to `shot`, the H.264 page's PSNR beside it; Mac, by hand),
  `serve-audio-check.py URL APP_ID [--opus required] [--decode-exec CMD]` (a tab's sound, docs/serve.md "Sound": `u`
  messages for a tab that did not ask for Opus, `o` messages for one that did, their TOC bytes and 20 ms steps, the
  packets decoded with libopus, here or in the image through `--decode-exec "docker exec -i NAME"`, into the test app's
  clip's tone against the PCM tab's, no silence inside the decoded sound except at stream breaks corroborated by a
  parallel raw-PCM `audiowatch` on the same instance (gaps > 3 ms matched within 10/15 ms once the stream's lag from joined underruns is taken out, falling back to > 30 ms when
  the control port is unreachable; `--self-test` in CI's quick checks covers the matching and watcher paths), no packet at
  the tab past the page's 120 ms after its time (`--link-delay MS`: through a proxy holding each byte MS ms each way;
  by hand with 40), `audio codec
  pcm|opus`, and no `o` message once the server has answered a `t` sent after `audio codec pcm`, 12 times mid-sound;
  ci-smoke's serve leg), `audio-page-check.py URL` (the
  same in Chrome: what the page hands Web Audio for PCM and for Opus; by hand), `check-gles-race.sh` (threads
  that first use GLES at the same moment; by hand, on a Mac: 150 JVMs, about a minute), `check-opus-tap.sh` (CI quick checks,
  `OpusTapCheck`: `Resampler` on tones and `OpusTap.Stream` with a stand-in encoder: 20 ms packets timed from the first
  chunk less the lookahead, a jump moving the times without silence put in, the end of a sound sent padded once quiet
  and played, at most 66.5 ms after its time; `OpusTap`'s thread with stand-ins: an encoder's error closes the stream
  and the track goes on, a write queued after its track's release opens no encoder, a release behind a full queue is
  not dropped; `OpusEncoder` where work/runtime has it: mono and stereo, closed twice, used after closing), `restart-check.py APK` (an app restarting its own process is launched again, docs/restart.md: a plain
  launch cold and warm, the processors' files read before and after, a serve session and, on a Mac, a beam session with an agent and state folder of its own;
  `--serve-url URL` checks a running server's session only, which ci-smoke's serve leg runs), `test-aot-check.py` (by hand, test app: the startup cache of a pair of APKs for test processes, `APKSIM_TEST_AOT`: which processes leave lists, one build, which use it and which do not, and that a test process does not define the last launch's classes ahead, and `instrument.py --workers` with and without the cache, its first worker filling the APKs' caches: used, no list left; launch.md), `slot-check.sh` (a data slot's /sdcard and Settings across launches, `SlotDevice`, and `--data-file`), `class-cache-fill-check.sh` (`apksim --prepare`: two at once, one
  with nothing to do, a pack cut short, tests after it translating nothing, a listing while another process keeps the locks, and no class lost between test processes that save together; ci-smoke's device leg), `exit-check.py` (how a test run's process ends: with `_exit`, passing or failing, a worker after its units, a worker or pooled process given nothing; through the JVM's exit with `--jvm -Xlog` or `--debug`, and, outside an image, with `JAVA_TOOL_OPTIONS`, with `-XX:+PerfDataSaveToFile`, whose file must be there, and for a run that records a startup cache, which must write its whole configuration; ci.yml's `options` leg, in the image), `native-loader-check.sh` (Mac, ci.yml's `mac-native` job: `NativeLoaderTest`, `NativeBitmapTest`, `DexLoadingTest`, `ProcFilesTest`, `CaFolderTest`, `InotifyTest`, `DescriptorOwnershipTest` and the `Os` tests, three shared memory tests in beam's sandbox, `NativeEglTest` (skipped without a GLES library), `native-stubs-check.py`, the loader tests again with `--move-shared-data`, `--skip-library` and `-Dapksim.nativeFallthrough=true`, two of them in a French locale, then `native-overflow-check.sh`; fails when a test was skipped in every run; ~10 s once built), `native-overflow-check.sh` (Mac, in `mac-native`: ELF code that overflows its stack on a Java thread and on a library thread ends with `exit 134: native crash: stack overflow (...)` naming the library, not a silent SIGILL; issue 876, native.md), `check-thread-priority.sh` (Mac, by hand: a headless instance's main, drawing and VM threads at a foreground app's priority, none with `-Dapksim.noBoost=true`; `ThreadQos`), `check-memory-pressure.sh` (`Host.Memory`: no collection during a launch or for pressure that was there before it, one for a rise afterwards; the level from a file), `standby-pool-check.sh` (`APKSIM_STANDBYS`: launches started together after a pool filled are all warm; ci-smoke's device part, in a container with `--init`), `standby-race-check.sh` (11 `--spawn-standby` 1 ms apart leave exactly one standby, its pid claimed and its socket answering: once a spawner's clean-up removed a fresh claim, two booted and the loser took the winner's socket with it; ci-smoke's device part), `serve-standby-check.py` (`apksim serve --max 1`: a standby ready before the session opens, none while the only session runs, one again once it ends; ci-smoke's serve leg, beside a read-only `work/cache` launch that must exit 2 with its one-line message, cold and warm), `standby-memory-check.sh` (no standby into memory already short: serve starts none, a standby asked for declines before its warm-up and leaves no claim, and one boots once memory is back; the level from a file through `JAVA_TOOL_OPTIONS`; ci-smoke's device part), `crossapp-check.py` (cross-app activities with the script as the system process, over `SystemLink`'s protocol: package visibility by `<queries>`, the test app's startActivityForResult answered and declined by the peer fixture, an activity that is not exported refused, a pick answered by the app's own picker and by the peer's; the peer's AIDL service bound and called with a callback and a one-way call, ParcelFileDescriptors handed each way with their offset, 10,000 calls timed (under 1 ms each), a service that is not exported refused, unbinding, the peer's content provider used from the test app (the main thread waiting for it, the caller's identity, a file, one that is not exported refused), an explicit broadcast with a URI grant answered by the peer's broadcast, and the binding's death when the peer ends; ci-smoke's device part, when the peer APK was built), `relaunch.sh PORT APK [LOG] [OPTIONS...]` (restarts the instance on PORT with the current build and waits for its first frame; OPTIONS go to apksim before the APK, `--window-x 900` without any; an argument starting with `-` is never the log; asks for a quit only when something listens, so a free port starts at once; an empty LOG is the default one; an apksim that exits before its first frame, such as for a mistyped option, fails at once with its last line, as the launcher stays the instance's process cold or warm; issue 1175; `check-relaunch.sh`, a stub apksim, no JVM, in `run-quick-checks.py`),
  `both.py`/`vshift.py` (emulator comparison),
  `device-probe-check.py APP TEST PROBE`, `gen-device-probe.py` and `gen-probe-sweep.py` (the device-difference probe against an API 37
  emulator's table, the table, and the probe's list of SDK getters; they share `device_probe.py`; instrumentation-tests.md, CI's `options` leg),
  `check-asset-list.sh` (CI quick checks, `AssetListCheck`: what `AssetManager.list` names, and that 200 listings do not walk the framework jar 200 times; robolectric-overrides.md),
  `prof.py` (summarise macOS `sample` output), `prof-tree.py FILE` (a launch's sampled Java stacks, `-Dapksim.profile.out`, as a tree; launch.md "Profiling a launch"), `so-imports.py` (native import audit), `prepare-runtime.sh`,
  `gen-gles-shadows.py` (writes `gl/ShadowSimGLES20/30`), `jdi/Trace.java` and `jdi/Ret.java` (breakpoints and return
  values over JDWP), `jdi/Paste.java` (Cmd+V in a headless instance, for `flutter-check.py text_pasted`), `translate-class.java` (one class's translation, for javap), `translate-all.java` (every class of
  an APK: time per pass and a hash per class, to profile the translator and check a change leaves output identical),
  `corpus.py` + `corpus.json` + `link-check.java` (the app corpus, offline half, docs/corpus.md: 50 open-source APKs
  by URL and SHA-256, never run; each class translated, the translated output's every invoke resolved as HotSpot would
  at its first run (IncompatibleClassChangeError, NoSuchMethodError, IllegalAccessError, AbstractMethodError: the shape
  of issues 275, 299, 522), and the arm64 libraries' imports no library, shim table or host provides; `--json`,
  `--imports-only` (no build), `--fail-on-new` and `--update-baseline` with `corpus-baseline.json`, `--selftest` runs the link check on `translator-fixture` with the translator's hierarchy
  knowledge removed, which must fail; a translator change that adds a shape the fixtures lack should add it there
  *and* be run through `corpus.py`; `.github/workflows/corpus.yml`, nightly, not required; the link check resolves
  against the runtime's whole class path ahead of the APK, as the launcher does, and `hidden by runtime` counts APK
  classes a runtime jar answers for instead), `corpus-run.py` (the launch half: each APK headless for 15 s, first frame
  or the failure's first line and its `kind` (vm, framework, native or other: regexes over the line and the trace's
  `Caused by:` lines, counted per run, the figure the gaps plan's ART question waits for; docs/corpus.md "Failure kinds"),
  the app's `gaps`; `--apksim` for the image; `--fail-on-drop` with
  `corpus-run-baseline.json`; the `launch` job, weekly, [dashboard](../compatibility-plan.md) and
  [community reports](../../CONTRIBUTING.md)),
  `relocate-libs.java` (run by `build.sh`: `work/runtime/lib`, the runtime's class path, from `work/lib` with the
  runtime's own libraries relocated under `apksim.relocated.`; translator-and-caches.md "The runtime's libraries"),
  `build-client.sh` (`work/dist/apksim-launcher.jar` from `client/`) and `client-check.sh` (`client-check/ClientCheck.java` compiled against that jar alone. CI quick check with `--no-launch`, as that job has no native runtime: a launcher that is missing, ends at once or never answers, and, against a stand-in app (`FakeApp`), a crash or a `close` during a command, an app that ignores `quit`, and a program that ends without `close`. ci-smoke's app leg with `--image IMAGE`, against the image's launcher on its JRE: also ready, commands, a screenshot, `quit`, `--timeout`'s 124, a bad APK, a launch too slow for its deadline, no process or file left),
  `library-fixture-check.sh` (CI quick check, and `--launch-only` in ci-smoke's app leg, which has no built checkout: `testapks/library-fixture`'s own
  Guava `Joiner` and Bouncy Castle provider are the ones its code gets, statically through `link-check.java` and by
  launching it; `bouncy-castle-check.java`, its static half's second step: the runtime's relocated Bouncy Castle loads all
  it registers by name, and no app's security provider is asked to hash classes),
  `known-gaps-check.py` (`--static` a CI quick check, the launches in ci-smoke's app leg and on the Mac: `testapks/gaps-fixture`'s
  ignored manifest declarations, first WebView page, SMS and recording, and native crashes say so, word for word as
  `apksim compat` does, and an app that meets none says nothing; a startup that ends on one suggests `--engine droidsim`; robolectric-overrides.md "Known gaps"),
  `droidsim-engine.py` (`--engine droidsim`, run by the launcher and shipped with it; launch.md "Other engines") /
  `droidsim-engine-check.py` (`--offline [APK]`, a CI quick check, needs no JVM but for the hint's own check: a stand-in
  `android` in a scratch home, so option mapping, refusals, a missing or never-run CLI, the download question on a pty,
  the control channel and its token, exit statuses, and the startup hint's text in its three sources. Without
  `--offline` it drives the test app in the real droidsim, in an instance of its own; status 0 and a `skipped` line where the CLI or
  droidsim is not there already: it installs, downloads and accepts nothing. Not in CI),
  `split-fixture-check.sh` (ci-smoke's app leg, and the Mac: `testapks/split-fixture`'s archive repacked as `.xapk`,
  `.apkm` and a folder, each launched `--locale de-DE` to its first frame, the base alone refused, and with adb on the
  PATH `adb install-multiple` of the running set and of another build; a launch that fails prints the fixture's lines
  and the crash with its first stack lines; translator-and-caches.md "Split APKs"),
  `manifest-fixture-check.sh` (ci-smoke's app leg, and the Mac: 51 install, process, component and `<property>` facts of
  `testapks/manifest-fixture` against its `expected.txt`, for two processes' names, four in a test run, and a
  provider's constructor that fails the second time failing the run),
  `replaced-class-check.sh` (the same places: `testapks/replaced-class-fixture`, the framework's subclasses of classes whose
  shadow apksim replaces, GLSurfaceView with and without `--gles on`, an app's own EGL code at
  `--max-fps 10`, what a SurfaceView's callbacks hear and when, what views show of EGL's frames where there is a real GLES, and a test
  run; robolectric-overrides.md "Replaced shadows"),
  `api-refs.py` (which framework classes, methods and fields apksim.jar uses that another level's android-all jar lacks,
  and which shadow methods stop binding there; docs/api-levels.md),
  `stub-census.sh` (`stub-census.java`; CI's quick checks: `docs/stub-census.tsv`, every native method of the
  framework jar, 6,189 on API 37: `shadowed-by CLASS` 969 (an @Implements shadow of that class, apksim's before
  Robolectric's, has an @Implementation of that name and parameter types, SDK 37 in range, ShadowLegacy* ignored, a
  shadow superclass counted, `Object` parameters only for looseSignatures), `native-runtime` 889 (a ShadowNative* shadow
  method, or libandroid_runtime registers the name AND the class's exact shadow, apksim's if any, has
  `callNativeMethodsByDefault`), `registered-unbound` 40 (registered, no such shadow: Robolectric's instrumented `X`
  returns the default and `ShadowWrangler` calls `$$robo$$X$nativeBinding` only for such a shadow; proved in a test run:
  `android.graphics.Camera` kept an identity matrix and `YuvImage.compressToJpeg` returned false while Bitmap worked),
  `apksim-native` 20 (a class Robolectric does not instrument, whose methods `native/*.c` exports: ExpatParser's) or
  `unshadowed` 4,271 (a call returns the default). The registered names are `docs/stub-census-registered.txt`, from one
  launch's `-Xlog:jni+resolve=debug` by `--update-registered APK` on a Mac (by name: every overload counts). Last column:
  public/protected member of a public class or internal. No argument checks the table against `work/runtime/lib` and
  `work/apksim.jar`, `--update` rewrites it, `--summary` prints natives per package; a changed shadow in `runtime/`
  changes rows, so `--update` after one. A native is a `$$robo$$X$nativeBinding` method with the native flag. Not told:
  a native of a `callNativeMethodsByDefault` class that nothing registers, which throws UnsatisfiedLinkError.
  It also fails when a registered shadow breaks the chain: every framework class below one whose shadow apksim replaces
  must have a shadow that extends the replacement (`checkReplacements`, robolectric-overrides.md "Replaced shadows"); that half has no table),
  and when a framework method that runs here calls a method of `java.io.FileDescriptor` only ART has (`checkDescriptorCalls`,
  issue 1053; no table either),
  `make-media.sh` (test clips), `make-signing-fixtures.sh` (the signed APKs of `VerifiedSigningInfoTest`, by apksigner; it prints the certificate digests the test needs), `docker-build.sh` and `ci-smoke.sh` (Linux image, CI; the image's build stage itself checks `libvtdecoder.so` on a clip per codec, media.md, and `libh264enc.so` with `native/linux/h264enc_bench.c --selftest`: keyframes only when asked, every frame decoding at once, the PSNR floor, the conversion against its reference, opening at 20000 and 100000 kbps, only JNI exports and no OpenH264 or FFmpeg linked; serve-and-beam.md "Linux encoder";
  `libvp9enc.so` with `vp9enc_check.c`; `libaudioenc.so` with `native/linux/opusenc_check.c`: a tone per channel decoded
  back with libopus within 0.5% of its pitch, 1 dB of its level and 30 dB SINAD, each packet's TOC, the rate on noise,
  `OPUSENC_MIN_SNR=99` failing, only JNI exports and no libopus linked; serve-and-beam.md "Opus"), `network-check.sh` and
  `network-fixture.py` (record, replay and conditions against the test app, see "Network"), `package-release.sh`,
  `sign-macos-check.py` (offline tests for ticket retries, header detection, submission failures and java's entitlements),
  `sign-macos.py` and `notarize-release.sh` (Developer ID signing, notarization and verification, releases-and-linux.md),
  `release-local.sh` (a release's signing, draft and Homebrew cask on the owner's Mac; the same file, "Signing on the owner's Mac";
  its image tags come from the `release-images.yml` workflow, which it starts),
  `promote-release.py` (a tag's release from main's candidate: `promote`, `candidate`, and its steps `mac`, `image`,
  `index`, `tag`, `check-image`), `promote-release-check.py` (CI quick check: it on a fake registry that wants a
  token and redirects blob reads, made-up runs and a made-up tarball, and `INERT` against release.yml's `paths-ignore`
  on every file in the repository; no network, under a second) `ci-leg.sh`, `ci-tests.sh`, `ci-lanes.sh`,
  `ci-changes.sh`, `ci-builder.sh`, `ci-class-apks.sh`, `ci-load-image.sh`, `ci-fetch-artifact.py` and `ci-visual-diff.sh` (what `ci.yml`'s jobs
  run, "How long a pull request waits"; `ci-changes.sh --files < LIST` says what a list of files starts;
  see "Releases" and "Releases from candidates"),
  `gen-device-skins.java` (every built-in skin, see `Fold`), `fold-frames.m` (the fold animation rendered
  from a skin's frames, no app: see `Fold`),
  `visual-conformance.py` (local API 36 and apksim paired pixels, motion, accessibility and object lifetimes,
  docs/conformance.md "Visual and motion checks"), `visual-conformance-check.py` (synthetic comparator cases in
  ci-smoke.sh's app leg, also checks visual-budget.json against the PR base in the changes job),
  `gen-window-frames.py` and `window-frames-check.py` (each window's frame of the test app's window screens on an API 36
  emulator, `testapks/composeapp/window-frames-api36.tsv`, against apksim's `windows`; scenes in `window-frames-scenes.txt`,
  known differences in `testapks/composeapp/window-frames-known.tsv`; docs/conformance.md "Window frames"; the check is
  not in CI yet),
  `hooks/` (`pre-push`: no direct pushes to main; `pre-commit`/`pre-push` run `check-private`, see "Git and pull
  requests").
- `docs/`: `architecture.svg` (the README’s hand-edited diagram of an interactive launch from APK to first frame).
  When the launch path changes, update the diagram and its text walkthrough in `website/pages/system-design.md`.
  `overlay_ui` copies both into every published version alongside the shared home page.
- Other guides in `docs/` include `ios-simulator-parity.md` (feature gaps and status), `flight-recorder.md` (`--rec`, checkpoints, `.apkrec` bundles, the replay plan), `serve.md` (APKs in a browser tab), `beam.md` (a tab's app run on the visitor's own Mac), `skins.md` (device skins: format and `apksim skin`), `jvm-client.md` (the JVM client), `linux-docker.md`, `crawl.md` (the crawler and screen map: what a screen is, budgets, safety, `--base`), `bug-to-pr.md` (a recording of a bug to a pull request that shows it fixed and what else it touched: `scripts/pr-evidence.py`, with a "before you start" list; `skills/apksim-bug-to-pr/` is the skill for users' repositories), `ci-testbed.md` (a large app's
  device tests here: results, CI cost, commands), `parallel.md` (many instances and test processes at once: shards,
  suites side by side, fleets, what limits them), `affected-tests.md` (running only the tests a change reaches, and
  shards balanced by measured time), `network.md` (record, replay and network conditions: the spec, where it hooks
  and why, what each client gets), `snapshots.md` (screenshot tests: spec, determinism, Mac against the Linux
  image), `visual-diff.md` (pull request screenshots against the default branch), `plan.md` (remaining work, in order), `startup-gate.md` (CI's
  launch-time budget: what it measures, why against a fixed anchor, moving the anchor), `test-cpu-gate.md` (the same for a test run's CPU: shapes, measured spread, budget), `conformance.md` (libraries'
  documented behaviour here against an emulator, `scripts/conformance.py`: the table per library, causes fixed and left),
  `api-levels.md` (a spike that ran the API 30 framework: how far it got, what broke, what `--api 30` would cost),
  `uiautomator-engine.md` (`--uia engine`: UiAutomator's idle waits, gesture time and accessibility events decided
  in-process; a prototype), `corpus.md` (the offline app corpus: what it checks, how to add an app, the findings and
  which are real), `stub-census.tsv` and `stub-census-registered.txt` (generated: every framework native and what
  covers it; `scripts/stub-census.sh`).
- `website/`, `scripts/docs-site.py`, `.github/workflows/docs.yml`: the documentation site
  (https://apksim.dev, Zensical with the Material theme, on Firebase Hosting in the Google Cloud project
  `apksim`: `website/firebase.json`). `README.md` is a concise summary pointing to the site; the site's pages come
  from `website/pages/*.md` (shared visual pages overlaid onto every published version), `website/docs/*.md`
  (version-specific site pages snapshotted per release) and `docs/*.md` (deep-dive docs, excluding `DOCS_HIDDEN` and
  `DOCS_REPLACED`). `docs-site.py` assembles them into `work/site/docs`, rewriting `docs/*.md` links (other
  repository paths to github.com) and list indentation
  (Python-Markdown wants a blank line before a list and each nesting level 4 spaces in; the sources nest by 2 or by 4), then builds with
  `website/mkdocs.yml` into `work/site/out`. A new `website/pages/*.md`, `website/docs/*.md` or `docs/*.md` file must
  be given a place in the nav (or `DOCS_HIDDEN`): the build says which. `--strict` (CI) fails on a link between pages with no target;
  `--serve` previews; `--deploy` builds and publishes (the firebase CLI, signed in as the owner, or CI's
  `FIREBASE_SERVICE_ACCOUNT` secret). The published site is versioned as mike lays a MkDocs site out, without a
  branch of built pages: `--all-versions` builds `work/site/tree` with a copy per published release whose tag has the script (a tag whose release is
  still a draft is not one, so `/latest/` moves at publishing)
  (`/X.Y.Z/`, the tag's README, docs and website exported and built by the tag's own `docs-site.py --version X.Y.Z
  --out DIR`: keep that command line working, later versions of the script call earlier ones with it), `/dev/` from
  the checkout, `/latest/` (a copy of the newest release's, or of dev while no tag has the script), `versions.json`
  for the theme's version picker, a root redirect to `/latest/`, and the root's `sitemap.xml` and `robots.txt`
  ("Search engines" below). Each deploy builds every copy again, so the
  tags are the only record; a copy that fails to build is left out with a `::warning::`, except the newest, which stops the deploy, as
  an unreadable release list does. CI builds with no credentials and publishes with `--deploy-only`. `changelog.md` is
  generated from GitHub's release notes (`fetch`: the API, with CI's token; no notes offline, and the page says
  so), in a release's copy only up to that release; `@VERSION@` in a `website/pages` file is the copy's release, or
  the newest. Needs Zensical on the PATH or in `work/site-venv` (`python3 -m venv work/site-venv && work/site-venv/bin/pip install -r
  website/requirements.txt`; nothing else of apksim needs it).
  In a table, a code span's `\|` becomes `|` with a break allowed after it. `website/assets/site.css` holds the
  site's colours, type and table styling, and the fonts: the theme's own loading from Google Fonts is off
  (`font: false` in `website/mkdocs.yml`) and site.css names the three files in `website/assets/fonts/` (Atkinson
  Hyperlegible Next upright and italic, JetBrains Mono upright; each the variable font's Latin part as Google
  Fonts serves it, with the two SIL Open Font Licences beside them), so a page asks no other host for anything.
  The built pages use no character of the two families outside that part but a λ in code, which is drawn in the
  system's font, as the arrows and ⌘ always were. A font file never changes under its name: a new cut is a new
  file name in site.css and in `FONT_PRELOAD` (each page's `<head>` asks for the text font itself, so the browser
  fetches it beside site.css and not after reading it); `check_tree` fails a tree whose site.css does not name
  that file, or that lacks it.
  The home page's heading and lead move into place when the page opens but are opaque from the first frame: a
  fade from nothing put off what a browser reports as the largest paint (the lead paragraph) by a few frames
  (headless Chrome on a local copy: about 75 ms without the fade, 105 to 160 ms with it). The README, home page
  and Features share the 2× WebP images in `website/assets/showcase/`. The banner is 2304×896, the transparent phone pair 1200×1148, and the six feature
  images 1320×824. They use the sample APK, never a personal build. Capture Home and Trips with `shot --skin`
  (Galaxy S25, dark and light) and the expanded layout on Pixel 10 Pro Fold. The bounds comparison uses
  `app-light.png` (Home in dark mode despite the filename) and `win-layout-bounds.png`. The other panels show a
  Chrome session with `serve --allow-share`, the output of `wm size` and `apksim tap-text Trips` in adb shell,
  a summary of the sample's `HomeScreenTest` run and a local trace viewer timeline from `--rec all`. Use
  `rec save 10` after opening Item 2. Retake the affected images when the sample, simulator window or web UI
  changes. Keep the README's paths relative to the repo and the site's relative to `site-assets/`.
  **Playground.** The home page embeds `website/assets/playground/index.html?embed=1`. The same document
  without the query adds the local launch form. It lives in site-assets, outside the indexed docs. `demo.js`
  implements a browser version of the Compose sample with in-memory state. Keep the main interactions and
  places in sync with the test app. Check search, saving, trips, reset, theme, keyboard navigation and reduced
  motion in both layouts. The home page has a skip link. Tab visits a single row and its heart, the arrow keys
  change rows and Back or Escape restores the selected place. The frame follows the parent’s palette toggle.
  Expand uses fullscreen or grows the current frame in place, keeping the app state. The inline layout
  stays non-modal. Escape closes a menu or a place before shrinking the frame. The phone pair is the
  fallback with scripts disabled.
  `launch.js` accepts a Play details link or package name and formats arguments for `apksim-play.py`, a local
  helper. The command downloads from the matching site version on apksim.dev to a temporary file, verifies
  its SHA-256 and removes it on exit. A mismatch asks the visitor to reload and copy again. Keep the
  digest in `launch.js` in sync with `shasum -a 256 website/assets/playground/apksim-play.py`. The docs
  check compares the digest and runs the command with matching and mismatched downloads. A manual link requests the original filename
  with Content-Disposition. The helper runs locally. For the sample it fetches the latest
  release APK from GitHub. For a connected device it checks the recorded installer and copies the APKs named
  by `pm path` (a filter, no guarantee of safety). For a publisher it uses Application Default Credentials
  locally to download the first available universal APK for a specific bundle from the Play Developer API.
  It starts a loopback `apksim serve` on an OS-assigned port, reads the catalog directly without a proxy and
  opens its one app. Ctrl+C, SIGHUP and SIGTERM stop the server and remove the temporary downloads. The runtime
  keeps its usual caches. Play link opens a provider page for a browser download. The mirror helper verifies
  the package and independent signing pin on each APK with Android Build Tools and repacks only checked APKs.
  Docker mounts that temporary folder read-only, with a random token and a host port on loopback. Ctrl+C removes
  the container. `APKSIM_PLAY_IMAGE` selects a local test image instead of pulling latest. Use `--file PATH`
  to test without the Mac file chooser. The browser subcommand accepts the pinned Play listing in a fresh Chrome
  profile through Playwright. Only the fixed APKMirror release page is opened. The original APKM stays under
  ~/Library/Caches/apksim-play only after its SHA-256 matches. Verify the package and signature again on every
  launch. Keep the 1Password pin and URL in launch.js and apksim-play.py in sync. The standard Docker image
  must carry the dev.apksim.jni.context-loader label. An explicit test image skips that release check.
  The preview and helper use Pixel 10 Pro XL proportions (420 × 935 dp at 2x locally). The canvas follows
  the actual frame ratio across rotation and older deployments. No third-party APK goes through the Cloud Run demo.
  `scripts/playground-check.py` tests the Play sources, sample download, local launch
  and the form and helper’s argument checks offline in docs CI (Python and Node). Check the real sample by
  running the helper with `sample` and rotating the app.
  Revalidate playground HTML, JS and CSS together. Versioned queries drop script copies cached before
  revalidation was enabled. The first demo script expects the old markup and leaves the new preview empty.
  **Live sample.** Only an explicit click opens the Cloud Run socket in `live.js`. The preview remains in
  memory so Stop or a failed connection can restore it. The phone shows three stages while connecting.
  Opening the socket advances from the container request to APK launch. The gateway’s codec message
  starts the wait for the first frame. Only drawing that frame replaces the animation. Reduced motion
  keeps the stage changes without the moving tiles or sweep. A socket that is refused, closes or stays shut for 12 s
  (35 s on the retry), or 20 s without a first frame once it is open, is tried once more after a 2 s pause, since a
  new request can get another container. A retry takes the focus only if it was in the phone. The second failure, or
  a stream that breaks after its first frame, restores the preview and a local install link. One retry per click: a
  service paused by its budget answers with free 404s, and the page must not hammer it.
  The service streams only the bundled sample. Play builds stay local. `scripts/playground-live-check.cjs` exercises decoder fallback, Stop and restart offline.
  `docker/playground/build.sh` builds the gateway and `docker/playground/check.py` checks its
  stream, immediate restart and idle expiry. See releases-and-linux.md "Cloud Run sample" for measurements.
  The workflow builds on pull requests that touch a source, and deploys every version on a push to `main` that
  touches one and whenever a release is published (which is what moves `/latest/`). Its `build` job is not a required
  check (ci.yml skips its jobs for these paths), so look at it before merging a docs change.
  **Titles and descriptions.** A page's `<title>` and meta description are its front matter's `title:` and
  `description:`. `website/pages/*.md` and `website/docs/*.md` carry front matter; `docs/*.md` cannot (github.com
  shows it as a table above the text), so theirs is in `website/descriptions.tsv` (`page.md<TAB>title<TAB>description`,
  an empty title keeps the nav label, `#` starts a comment; the generated `changelog.md` has a row), which the
  script writes into the assembled copy's front matter. `front_matter` reads the top-level scalars itself (plain,
  quoted, `>` and `|` blocks; no YAML library, the script runs under any Python), and `Site.load` keeps a page's
  front matter apart from its lines, so the heading, anchor and link checks and the list rewriting never see it.
  `--strict` also fails on a page of the nav with no description, on one shorter than 50 or longer than 160
  characters, and on a row that is malformed, repeated or names no page. Zensical 0.1.2 writes a front matter
  title into `<title>` and the header's title slot as it is, unescaped: keep `<` out of titles.
  **Search engines** (`finish_tree`, `finish_copy`, `check_tree`). The tree holds every page once per copy (54
  releases, `/dev/`, `/latest/` when this was written), each copy named itself as the canonical address, and
  `/latest/`, being a copy of the newest release's folder, named `/X.Y.Z/`: the address a search engine kept for a
  page changed at every release and was split over the copies. A tag's script knows nothing of the other copies,
  and a change to page assembly reaches `/latest/` only a release later, so this is a pass over the built tree,
  run when every copy is there (a plain build gets the same pass, with itself as the only copy; a `--version`
  build does not, the tree's pass does it). In each page's `<head>`, and nowhere else:
    - `<link rel="canonical">` is `SITE` + `latest/` + the page's path when `/latest/` has that page, in every
      copy. A page `/latest/` lacks (new on main, or removed since) keeps its own address and gets
      `<meta name="robots" content="noindex, follow">`; so does every `404.html`, with no canonical.
    - Where the meta description is still `site_description`, the description this checkout has for the page
      (front matter, `descriptions.tsv`) replaces it, and the checkout's title, when it has one, is the `<title>`
      (`TITLE - apksim`, or the title alone when it names apksim already). A release's own pages
      (`website/docs/*.md`, `docs/*.md`) were built without them: 37 of `/latest/`'s 54 pages got theirs this way.
    - Open Graph tags (`og:title`, `og:description`, `og:url` = the canonical, `og:type`, `og:site_name`), and
      `og:image` with its size and alt text plus `twitter:card` = `summary_large_image` when
      `website/assets/social-card.png` is in `/latest/` (the size is read from the file; without it the card is
      `summary`). `og:type` is `website` on a home page and `article` elsewhere, with `article:modified_time`
      where the page's day is known (below). JSON-LD: on a home page a `WebSite` (its `url` is `SITE`, the
      host's root, which is what a search engine names a site by; the root answers with the redirect to this
      page), a `SoftwareApplication` (free, Apache-2.0, the newest release as `softwareVersion`, the repository,
      its container page and the Homebrew tap as `sameAs`, the repository's owner as `author`) and a
      `SoftwareSourceCode` with `codeRepository`; elsewhere a `TechArticle` (headline, description, address,
      `dateModified` where known) and a `BreadcrumbList` from the copy's own nav (`nav_trails`; a section's entry
      points where the theme's tab for it goes, its first page).
    - The name is shared with two things the project has nothing to do with (the `apksim` subcommand of Google's
      Android CLI, and an APK download site), and search engines and language models mixed them up. When
      `/latest/` has the page that tells them apart (`NOT_THIS`), the home page's `SoftwareApplication` says so
      in `disambiguatingDescription` (`NOT_THIS_TEXT`) and points at that page, and so does `llms.txt`.
    - What the pass adds sits between `<!-- docs-site.py: ... -->` and `<!-- /docs-site.py -->` and is taken out
      and written again by the next run, so a second run changes nothing: keep the two comments' text.
  The root's `sitemap.xml` lists the dashboard and `/latest/` pages. `robots.txt` allows everything and names
  it: old copies are not disallowed, because a crawler has to read a page to see its canonical. Each copy keeps a
  `sitemap.xml` of its own, because the theme's script reads it (`navigation.instant` follows a link without a
  page load only when the list has it, and the version picker stays on the same page when the chosen version's
  list has it); it is rewritten to list the copy's pages under `/latest/`, which the script rebases onto the copy
  it runs in, so no list names a release's address. Nothing names those lists to a crawler; `/dev/`'s can hold a
  `/latest/` address that does not exist until the next release. `/latest/404.html`, the one page with absolute
  links, has its `/X.Y.Z/` rewritten to `/latest/` and is also the root's `404.html`. With `--strict` or a deploy
  the build fails when a `/latest/` page has no canonical, more than one, or one that is not its own `/latest/`
  address, when a `/latest/` `<head>` names `/X.Y.Z/`, when the root sitemap differs from those pages plus the dashboard,
  when a copy's sitemap names an address outside `/latest/`, or when `robots.txt` is missing.
  Checked on the tree of 54 releases and dev (2,763 pages): 2,706 canonicals to `/latest/`, one own address with
  noindex (a page new on main), 56 `404.html` with noindex; outside `<head>` no page changed but
  `/latest/404.html`; `versions.json` and each copy's `search.json` are untouched; a second run of the pass
  changed none of 3,888 files; every JSON-LD block parses. Not done: a title rewritten in the header's title
  slot of a copy built before the title existed (only its `<title>` is).
  **Dates** (`last_changed`). The root sitemap gives each page a `<lastmod>`, and the page's `TechArticle` the
  same day: the day of the last commit to its source, not of the deploy (every deploy builds every copy again,
  and an engine stops believing dates that all move together). A `website/pages/` page is this checkout's in
  every copy, so its day is its last commit here; any other page is the newest release's, so its day is its last
  commit up to that tag; the changelog's is the newest release's publication. A shallow clone gives no days
  (it would date every page by its one commit; `docs.yml` fetches the whole history), and neither does a build
  that cannot read the release list for the changelog. Checked on the tree: 53 of `/latest/`'s 54 addresses had
  a day in a build that could not reach GitHub's API, the changelog being the one without; 107 JSON-LD blocks in
  `/latest/` parse (1 `WebSite`, 1 `SoftwareApplication`, 1 `SoftwareSourceCode`, 53 `TechArticle`, 53
  `BreadcrumbList`); an older copy's pages carry no day.
  **llms.txt** (`llms_txt`, at the root). What the project is, in a paragraph, then `/latest/`'s pages under the
  nav's sections, each with its title and description as its own `<head>` has them: for a language model's or an
  agent's fetch tool that asks a site what it holds (llmstxt.org). It is made from the built pages, so it cannot
  list one that is not there. No search engine is known to rank by it.
  **404.** The theme's page is a heading alone. The tree's `404.html` (and `/latest/`'s, which it is a copy of)
  gets the title "Page not found", a sentence and links to the pages of `PAGE_404` that `/latest/` has. Firebase
  serves it for any missing address, an old release's included.
  **Link text and anchors.** A heading that names its anchor (`## Text {#id}`) is known to the link check by
  that id (`HEADING_ID`), so a Markdown link to it passes `--strict`. `website/pages/` is every copy's, but
  `website/docs/` is each release's own: a link from a shared page to a heading or a page that only newer
  releases have is dead in the older copies (their builds say so and go on), so prefer linking to what old
  releases have, or accept it for a page that matters more than the old copies do.
  **The changelog's links.** Release notes written before the site moved link to its old host; `changelog`
  rewrites `OLD_SITES` to `SITE`, so the page sends no reader through a redirect. It is each tag's own script
  that makes its changelog, so this shows from the first release that has it.
  `website/root/` is copied to the tree's root as it is (dot files left out; a name the build makes itself is a
  problem): a search engine's ownership file (`googleXXXX.html`, `BingSiteAuth.xml`) goes there, with no change
  to the script. Do not put a README in it: it would be published.
  The all-versions build runs `scripts/compatibility.py` once after the root copy. Its template and
  initial public report live in `website/compatibility/`. The docs job refreshes the generated directory
  before deploy with Actions read access, including on Mondays after the weekly launch job. Only complete
  scheduled and catalog-triggered main reports reach it. The previous public JSON retains up to eight runs across full deploys.
  A manual dispatch with `rebuild_history` (`--refresh --rebuild-history`) skips damaged live history.
  An Actions outage allows a normal deployment to use the previous results or the first-run seed.
  `python3 scripts/compatibility-check.py` exercises the report handling offline. See
  [the dashboard guide](../compatibility-plan.md) for manual refreshes and the limits of the data.
  The 32-hex-digit `.txt` file there is the site's IndexNow key (public by design: a file whose content is its
  own name): after a release's deploy of the tree, or one made by hand, `announce` posts the sitemap's addresses to
  api.indexnow.org, which Bing and the other engines that take it share; Google does not, and reads the sitemap.
  A deploy for a push to main does not announce (the protocol asks for changed addresses only), and a failed post
  is reported and nothing more. Not checked before the first deploy to the domain: the engines fetch the key from the live site.
  **Hosting** (`website/firebase.json`, the `apksim-docs` entry). `/` is a 301 to `/latest/`: Firebase applies configured redirects before
  it looks for a file, so the tree's `index.html` (a meta refresh, for another host or a preview) is no longer what
  `/` answers with. `deploy` drops the redirect when it publishes a plain build, which has no `/latest/`. Of the
  header rules that match a path the last one wins (seen on the live site: the theme's fingerprinted CSS got the
  five-minute rule that followed the year-long one), so the short rule (`html`, `css`, `json`,
  `xml`, `txt`: `sitemap.xml` and `robots.txt` with it) comes first and `**/assets/**` after it. A page asked
  for by its folder address (`/latest/quickstart/`) matches neither and keeps Firebase's one hour.
  Pictures (`svg`, `png`, `webp`, `jpg`, `gif`) are kept for 30 days, and `site-assets/site.css` and the fonts
  for a year. That is safe because `finish_copy` (`stamp`) ends each address of site.css or a picture in a page
  with `?v=` and the first ten digits of the file's SHA-256: a changed file has a new address, which the page
  names once the browser's copy of the page is renewed (within the hour for a folder address, five minutes for
  one that ends in `.html`; until then the old page asks by the old address and is given the new file, as it
  was before). Only an address in a tag's `src` or `href` is stamped, and only one that stays inside the build.
  An address without the hash (a link preview's picture, a picture's address pasted elsewhere) can be up to 30
  days old. `check_tree` fails a tree whose `/latest/` pages name site.css without the hash,
  since that rule is a year. The playground's own files keep `no-cache`. An `.html`
  file under `site-assets/` is no page and is served with `X-Robots-Tag: noindex`. `cleanUrls` and
  `trailingSlash` are left unset: a folder address without its slash already redirects to the one with it.
  Checked with `firebase emulators:start --only hosting --project demo-apksim` on the built tree (no sign-in):
  `/` and `/?x=1` redirect, every other address answers as before.
  **The domain and the old address.** The site is https://apksim.dev: the domain is registered with Cloud Domains
  in the Google Cloud project `apksim`, its records are in the Cloud DNS zone `apksim-dev` there, and it is
  connected to the Hosting site `apksim-docs` (`www.apksim.dev` redirects to it). The site was first published at
  apksim.web.app, the project's default Hosting site `apksim`, which cannot be deleted or given another host's
  name; a `firebase.json` redirect is matched against the path only, never the host, so one site cannot send one
  of its hosts to another. Hence two entries in `website/firebase.json`, both published by every deploy:
  `apksim-docs` serves the tree, and `apksim` serves `website/old-host/` (a search engine's ownership file for
  the old address) behind 301s to the same path on the new host for `/`, `/latest/...`, `/dev/...`, `/X.Y.Z/...`,
  `sitemap.xml`, `robots.txt` and `versions.json`; any other old address is a 404. `apksim.firebaseapp.com`
  answers as apksim.web.app does. A plain build's `--deploy` publishes to `apksim-docs` only, and puts that one
  copy at the site's root in place of the tree: `/latest/` and every versioned address are 404 until the next
  deploy of the tree, so it is for a preview site, not for this one. The new Hosting
  site has default hosts of its own (`apksim-docs.web.app`, `apksim-docs.firebaseapp.com`) that serve the same
  files: their pages' canonicals, absolute and on `SITE`'s host, are what points them at the domain.
  Checked with the Hosting emulator on both entries (the redirects keep nested paths, trailing slashes and query
  strings; an ownership file answers 200). Search Console has the domain as a property verified by a DNS record
  (the `google-site-verification` TXT record in the zone), owned by a service account in the project, which
  also submits the sitemap.
  **Moving the site again.** Every address the build writes (canonicals, `og:url`, `og:image`, the JSON-LD, both
  kinds of sitemap, `robots.txt`'s `Sitemap:` line, the root `index.html`) is made from `SITE` in `docs-site.py`,
  and `overlay_ui` sets the same `SITE` in each tag's script, so old releases' copies are built for the new host
  too. In the repository: (1) `SITE` in `scripts/docs-site.py`; (2) `site_url` in `website/mkdocs.yml` (the script
  stops when the two differ); (3) the old site's redirect destinations in `website/firebase.json`; (4) the prose
  that names the site (`grep -rn "apksim.dev" . --exclude-dir=work`; most of it is `README.md`'s links). Not from
  the repository: connecting the domain to the Hosting site and its DNS records; the new host's property and
  sitemap in each search engine's console; and whatever names the site elsewhere (the repository's website field
  on GitHub, release notes already published, which the changelog page repeats). In a built copy the host is
  otherwise only in the changelog page (GitHub's release notes link to the site) and its entry in `search.json`;
  the version picker, `versions.json` and every link between pages are relative.
- `.github/workflows/ci.yml` (why it is cut up this way: "How long a pull request waits" below). `changes`
  (`scripts/ci-changes.sh`, which `release.yml` and `startup-gate.yml` ask too; `ci-changes-check.sh`, a quick check, holds
  its answer for a file of each kind) says what a change can affect and runs the personal-information check (of `main`'s commits:
  `.github/workflows/main-commits.yml`). `build` does not wait
  for it (it works out its own answer): the runtime, the test app with its target-28 build, and the Linux
  image with the GHCR BuildKit cache `ghcr.io/aglose/apksim-candidate:buildcache-amd64`. `quick-checks`
  (`scripts/run-quick-checks.py -j 4`) runs after it: add an image-free check to `CHECKS` there, not as a step in
  `ci.yml`. `instrument-check.py` and `capacity-check.py` have a runner to themselves (`instrument-checks`, after
  `changes`): they check which processes run at once, which other checks beside them change. `minified`, beside `build`,
  makes the test app's R8 build and the Wear app, and `linux-minified` runs the checks that read them. Then the `linux` legs, `app`,
  `timing`, `serve`, `replay`, `crawl`, `sweep`, `suites`, `options` and `tools`: what each runs is in
  `scripts/ci-leg.sh`, which runs one on any machine with Docker (`scripts/ci-leg.sh replay`). `affected` runs beside
  them when a change can reach it (all runs on `main`). `linux-smoke`, the required check, passes when `changes`,
  `build`, `minified`, `instrument-checks`, `quick-checks`, `linux` and `linux-minified` did and `affected` did or was
  skipped as not wanted.
  - `scripts/ci-smoke.sh`'s parts are `app`, `minified`, `wear`, `timing`, `device`, `replay`, `bisect`, `crawl` and `sweep`
    (`crawl-check.py --part walk` and `sweep`), `evidence`, `serve` and `share`; `scripts/ci-tests.sh`'s, the
    androidTest suite with `--instrument`, are `observer`, `suites`, `options` and `tools`. Both run
    lanes side by side with `run_lanes` (`scripts/ci-lanes.sh`), each writing `lane-*.log` and ending with a `lanes:` line
    of seconds. `ci-leg.sh --check` (a quick check) fails for a part no leg runs and for a leg `ci.yml` does not name.
  - Lanes need host ports of their own: 7400-7410 and 7420-7435 in `app` and `timing`, 7470/7480/7490 in `device`,
    7491-7498 and 7510 in `replay`, but for 7496 in `bisect`, 7402-7406 in `serve`, 7408 in `share`, 7549 in `wear`. `drive.py` takes
    `APKSIM_DRIVE_TRIES`, so a probe of a free port skips the 20 s of retries.
  - What compares times or counts pictures must not share its cores: `timing`, `share` and `observer` run alone, and
    `serve`'s drag-window and sound checks one after the other before its lanes. On a full machine a decoder draws fewer
    pictures than it must, tests that follow the real clock miss their deadlines, `serve`'s drags see 4 video frames,
    and the test app's shader, drawn on the CPU, gives `share-check.py` 1 frame a second beside four other sessions
    instead of 7: each happened while the legs were packed.
  - A recording's steps wait for `settle` and then for a second one (`settle 10000 400 600`: the recorder draws a frame it
    skipped again 200 ms later), not for a time that is enough on an idle machine (`still` in `replay-check.py`): a replay is compared with the last frame recorded before each step. The sign-in's 0.6 s after
    each tap kept a text field's label half way through its animation when five lanes shared an arm64 runner, and every
    replay of it "diverged at point 4" by the same pixels. With the recording held to 0.6 of a core (`docker update
    --cpus`) the old waits fail each time, the new ones leave no pixel, nor at 0.35.
  `test-cpu-gate` (with the `build` job's image and the anchor's from GHCR, after `linux-smoke`; on pull requests only for
  what most of a test run's CPU goes to, `cpu` in `ci-changes.sh`, on `main` always) runs
  `scripts/test-cpu-gate.py --advisory`: a summary and a warning, never a failure, until about 30 jobs have shown
  the runner's spread; deleting `--advisory` makes it fail (docs/test-cpu-gate.md "Making it required").
  `changed-lines` (issue 821, PRs that change the test app's own sources, after `linux-smoke`, informational) runs the debug suite in
  three containers, each with its own coverage and test-output folders. Keep retries with their shard so a retry cannot
  hide another shard's absence. `coverage-diff.py` merges even after a failed run, marks it partial and writes the job
  summary and `coverage-diff` artifact. A depth-two checkout includes the base parent of the merge commit the APK came
  from. Checked on a three-shard Mac run and the diff of PR 831 against JaCoCo XML (docs/coverage.md).
  `build-arm64`, `linux-arm64` (`app`, `serve-tests`, `device-replay`, `crawl`: all of `ci-smoke.sh`'s parts and the suite) and `linux-smoke-arm64` (the arm64 image built on an arm64 runner with `buildcache-arm64`, then checked in four parallel legs; on pull requests after `linux-smoke` and only when natives, the image, the Gradle build, a native fixture or the scripts these jobs run change, always on `main`; not required, but `release-checks` is, and it runs every part on the arm64 image when `docker/Dockerfile` or the image's build changes).
  `.github/workflows/startup-gate.yml` runs
  `startup-gate` on an Apple Silicon runner (`macos-15`, or a self-hosted Mac while the `STARTUP_GATE_RUNNER` repository variable is set; caches `work/jdk-24` on GitHub-hosted runners only, takes the runtime's libraries (`work/lib`, `work/runtime/lib`) on every Mac from the cache the Linux builds fill (a self-hosted Mac that is a fresh virtual machine for each job fetched them from Maven Central every time, and got 429s), trains the anchor while this commit builds, packages with `APKSIM_PACKAGE_DIR_ONLY=1` to skip tar/untar, snapshots fresh APFS clones of the newly trained homes for `footprint-gate` when both gates name the same anchor release; the Mac's job-started hook, `scripts/runner-job-started.sh`, lets through only this job and, on pull requests, `release.yml`'s `package`, which `PACKAGE_RUNNER` sends there, and refuses forks: docs/startup-gate.md). ci.yml's `changes` job skips the build, test and Mac jobs for a pull request or push to `main` that
  touches only Markdown, `.txt`, `docs/`, `.claude/`, LICENSE or NOTICE, and startup-gate.yml's `gate-changes` skips `startup-gate` for one that touches
  nothing a packaged Mac launch is built from (only the test app, `docker/`, `native/linux/`, CI's check scripts or
  Python tools; skipped jobs count as passed for the required checks, which a workflow path filter would leave pending).
  A new push cancels a pull request's older run. On `main` the run that is going is finished and the newest push waits for it (scoped by `event_name`, so a push never waits for or replaces a manual `workflow_dispatch` run).
  `.github/workflows/retry-hosted-runner.yml`: when a `ci`, `startup-gate` or `release` run of a push to `main` or of a pull request
  completes, if its commit is still `main`'s or an open pull request's head, `run_attempt < 3`, and every non-success/non-skipped
  non-gate job was cancelled with `"not acquired by Runner of type hosted"`, reruns the failed jobs (`gh run rerun --failed`);
  never reruns real test/build failures. GitHub gives up on a job after about 25 minutes without a Mac, and a pull
  request's `release-checks` was then red until somebody looked. It does the same for a release's two runs of
  release.yml: the tag's push (`notarize`; dropped three times for v0.103.0), while the tag is still on that commit
  and has no newer run, and the publishing (`tap`, `image-latest`), while that release is the latest; those two also
  stop by themselves when a newer release was published while they waited. A tag's jobs look again for a release of
  that tag before they push an image or make a draft: it may have been made by hand while they waited. A `check` leg
  of the tag's that really failed leaves `notarize` to a rerun by hand. The file on `main` is what runs, for pull
  requests too.
  For a reviewed same-repository PR, an operator can reserve a disposable Mac for either `startup-gate` or
  `mac-native` by head SHA and attempt (`MAC_STARTUP_GATE_<sha>_<run>_<attempt>` or
  `MAC_NATIVE_<sha>_<run>_<attempt>`, docs/startup-gate.md). This takes precedence over the usual runner.
  `mac-native` (by default on `macos-15`; after `build`, for its APKs; on pull requests only when `native/`,
  the Java of the loader, `/proc`, file descriptors or `android.system.Os` (`loader_re` in scripts/ci-changes.sh lists the classes), the fixture libraries or their tests, MediaCodec's encoders or `XmlSaxTest`
  change, always on `main`; not required): `setup.sh --no-train`
  with no SDK in sight, as release.yml's `package` job builds, then `native-loader-check.sh`, `MediaCodecsTest` (media.md "Encoders") and `XmlSaxTest` (macOS's Expat). Its first runs here found
  the timerfd race native.md describes.

  `.github/workflows/issue-claims.yml` runs [issue claims](../../CONTRIBUTING.md#claim-an-issue)
  on new issue comments. One repository-wide `queue: max` group serializes commands so claims on
  different issues share the outside contributor limit of three active tasks. A rerun cannot replay a claim. `scripts/issue-claims.mjs` reads the
  current assignment and verifies changes. Only the repository owner can use `/unclaim @username`
  to release someone else. The action compares the numeric GitHub account IDs on the event and
  removes only the named login from the live assignee list.
  Only default-branch code runs with issue write permission. A manual GitHub assignment bypasses
  this queue, so maintainers should use the commands too. GitHub allows multiple manual assignees.
  The board at `website/root/contribute/` shares the eligibility rule and reads the public issues
  API without credentials. It drops stale results on errors, including rate limits. The assignment
  coordinates contributors and does not restrict who can open a PR. `node --test scripts/issue-claims-check.mjs`
  exercises queued requests, handoff and manual assignment races offline.

  `.github/workflows/outside-approval.yml`: sets the required `outside-approval` commit status
  (`scripts/outside-approval.py`, `--self-test` in the quick checks). GitHub's approval count cannot depend on the
  author, so the count stays 0 and this status passes when the author has write access, and otherwise once a
  collaborator with write access approved the current head and none still asks for changes; a push needs a new
  approval. Each run looks at every open pull request. It runs on `workflow_run`, with main's code only, after
  `outside-review.yml`, which marks that a pull request was opened, pushed to or reviewed, because a fork's own events
  get a read-only token (GitHub refuses `pull_request_target` on public repositories by default: `startup_failure`).
  It also runs every half hour, for what no event reports (a pull request with conflicts, a fork's run still waiting
  to be let start, a change of who may write); `gh workflow run outside-approval.yml` does not wait for that. A bot's pull request counts as outside. Two
  open pull requests with the same head commit share one status, which waits while either does. Not covered:
  whoever is on the ruleset's bypass list can still merge without it.
  `.github/workflows/visual-diff.yml` (`goldens`) holds only the guard for committed goldens, which labelling a pull
  request runs again; the screens are drawn by `ci.yml`'s `visual-diff` (docs/visual-diff.md, `scripts/ci-visual-diff.sh`).
  `.github/actions/linux-build` keeps two things in Actions' cache, whole, under a hash of what they are made of: the
  runtime's libraries (`gradle deps` and what `build.sh` relocates) and the test app's APKs. With both found there no Gradle
  runs. Only what `main` saved is there for every pull request; a pull request's own is there for its next pushes. A
  changed version, or any file under `testapks/composeapp`, is another key. Without them Gradle's own cache matters:
  Maven Central answered 429 to jobs that had none (21 December 2026: 8 of 200 jobs).
  `.github/workflows/corpus.yml` (docs/corpus.md "The baseline"): nightly and by hand, `linux-build` (no test app),
  `corpus.py --selftest`, then `corpus.py` over `scripts/corpus.json`, red for a finding `corpus-baseline.json` lacks;
  beside it `mac-imports`, the imports alone against the Mac's shim. The `launch` job (weekly, on main catalog pushes and by hand): the image
  built, `corpus-run.py --selftest`, then every app launched in it, red when one drops below `corpus-run-baseline.json`
  twice or is not there. `corpus_journeys.py` validates `scripts/journeys/APP/TASK.json`, invokes the image's
  `journey.py` twice with fresh offline installs and folds bounded JUnit outcomes into the launch JSON.
  The 50-app catalog includes journeys for apps that cannot launch. Each completed pair is saved before
  moving on, so even a timeout at the one-hour journey limit preserves earlier results. Changes to the
  runner also trigger collection on main. The launch baseline is independent. `docs.yml` refreshes on completion of the upstream main push run.
  None is a required check; the reports are artifacts either way.
  `.github/workflows/throughput.yml` (by hand only: `gh workflow run throughput.yml -f rounds=3 -f arms='one shards groups'`):
  `testapp` builds the two APKs, then `linux` (`ubuntu-24.04` and `ubuntu-24.04-arm`, the image built from ci.yml's BuildKit
  cache, `throughput.py` in one container beside `instrument.py`) and `mac` (`macos-15`, built and cached as `mac-native`,
  then trained) measure the test app's suite. The table is each job's summary, the JSON, logs and JUnit XML its artifact.
  Not run yet: GitHub starts a dispatched workflow only once the file is on `main` (checked with actionlint).

## How long a pull request waits

From a push to every required check green: a median of 26.4 minutes before 22 December 2026 (quarters 17.2 and 32.1, the
runs GitHub still had), 14 of them work on the longest path and the rest waiting for runners. The account runs 20 jobs at
once, 5 of them on Macs, for every branch and `main` together, so a job no required check needs still delays one that is.
What was changed, and what keeps it short:

- **The longest path is `build`, then one leg.** `build` does not wait for `changes`. Its Gradle work comes whole from
  Actions' cache where neither the libraries nor the test app changed, the image's cached layers are pulled while the runtime compiles (`ci-builder.sh`,
  `docker-build.sh --prefetch`). While Gradle still builds a changed test app, the layers that need only the runtime are
  built (`docker-build.sh --prebuild`: the flattened framework jar), and the image goes from BuildKit to a compressed file without Docker in between
  (`docker-build.sh --save`). A leg reads that file into Docker while it downloads, in parallel ranges
  (`ci-load-image.sh --artifact`, `ci-fetch-artifact.py`): `actions/download-artifact` took 8 to 60 s before the loading,
  another 15, could start.
  `affected` waits for `build` and for the broken test app (`affected-apks`), which comes whole from the cache too: built
  each time, 80 to 190 s, it made `affected` end after every leg.
- **Classes are translated once.** A container starts from the image, whose class cache was empty: each of a leg's ~50
  launches spent about 6 CPU-seconds translating the same APK (10.2 against 3.7 for a first launch). `build` translates the
  test APKs once (the Dockerfile's `ci-classes`, `docker-build.sh --classes`) and `ci-load-image.sh` lays the packs over
  the image as `apksim:ci`. `apksim:shipped` is the image as released: the first launch, the first launch of the minified
  app, the whole suite in one process and code loaded at run time are checked on it (`SHIPPED_IMAGE`). The packs are for
  this runtime alone (their folder is its hash), so stale ones cannot be used.
- **A changed test app is built without R8 first.** 29 of the 66 code changes before 22 December changed the test app's
  sources, so for almost half the pull requests the cache above misses. Everything built together then took up to 7
  minutes, before any leg could start: R8 alone 2.5, and the release lint Gradle runs beside it 2 more. The debug apps take
  1.5 after a change of the app's sources (4 cores, Gradle's own cache filled). So the R8 build is a job of its own
  beside `build` (`minified`: 5.2 minutes on its first run), without the lint; its cache key leaves out `src/androidTest`,
  which it does not contain. Only `linux-minified` waits for it, a leg with half a minute of checks.
- **Nine legs of about the same length.** The longest decides. On GitHub six had 184 to 210 s of checks each; nine had
  102 to 196 on their first run, after which the bisect part moved from `replay`, the longest, beside the sweep. Each
  leg also spends about 45 s on its runner's start and on fetching the image, and takes one of the 20 places, so a new
  check goes into a leg with room, beside something that waits: look at the `lanes:` lines of a run first. Most checks
  wait more than they work: the app leg, one session of five minutes for the most part, kept 1.1 of its 4 cores busy,
  and is now seven sessions beside each other. A check of several independent parts takes one to run (`replay-check.py
  --part`, `crawl-check.py --part`, `serve-check.py --rejoin-only`), so that its parts can be lanes or legs.
- **`release-checks` is required too**, and a pull request that changes `docker/`, the build action or `release.yml` (17 %
  of the code changes) waited longest for it: `changes`, `apks`, `image`, then eight minutes for half of the suite with a
  process per test on x86_64. Now `apks` reads the diff itself, the images are built as `ci.yml` builds them, the legs
  run on the image with the classes translated (after a promotion `ci-load-image.sh --image` fills them in 12 s), and
  the suite is in four shards on arm64. On x86_64 a pull request runs a fifth of it: `ci.yml`'s `suites` runs all of it
  on that image, and in ~60 releases a tag's legs never failed what a pull request's had passed.
- **Nothing advisory before `linux-smoke`.** `test-cpu-gate`, `visual-diff`, `changed-lines`, `mac-native` and the arm64
  jobs start after it on a pull request; `affected`, `test-cpu-gate` and the arm64 jobs run only for changes that can reach them.
  `affected` runs for every change to the device tests too, 28 of `main`'s last 66 commits: it runs them all, and a new one
  that notices a file it breaks would otherwise fail on `main` first. A job
  after `linux-smoke` needs `!cancelled()` in its `if:`: without a status function GitHub skips a job when any job it
  needs, directly or not, was skipped, as `affected` often is.
- **No job waits for another of its run inside a runner.** `quick-checks` once started beside `build`, and the release's image and Mac
  jobs beside `apks`, to compile the runtime meanwhile, then waited for the other's APKs. With runners to spare that saved
  a minute. On a busy day the other job was still queued: 47 `build-arm64` jobs of one day spent 368 minutes of runners
  waiting, and some reached their 30-minute limit. Such a job `needs:` the other.
- **`startup-gate` stops when it knows.** A commit well within its budget is accepted before the 20 rounds are over
  (docs/startup-gate.md); one near or over it is measured as long as before. The anchor is fetched and trained in the
  background from the job's first step, at a low priority; launches that only warm up run on both sides at once.
- **What is advisory waits for its turn.** After `linux-smoke` those jobs still took runners from the pull requests that
  were not done. Each kind now has a queue that all pull requests share (`concurrency` with `queue: max` on the job:
  `advisory-changed-lines`, `-test-cpu-gate`, `-visual-diff`, `-mac-native`, and `-arm64-…` for each leg, the image's build in
  `app`'s), so they hold 8 of the 20 places at most. A job in a queue holds none, and none is dropped (up to 100 wait).
  Replayed (below), the small ones were done 3 minutes after the pull request's green in the median and within 11 in 9 of 10,
  the arm64 legs after 14 and 66 minutes (without queues 11 and 24): **wait for them, or look at `main`'s, after a change they are the
  only check of.** Two arm64 queues in place of four made that 34 and 113, for a third of a minute of the others' time.
- **`main` has queues of its own** (`github.event_name` in the group's name). In the pull requests' queues its run
  stayed open for an hour or two, and the next push waits for all of it: a merge that breaks `main` was seen after 36
  minutes in the median and up to 196. With its own it is 27 and 73.
- **A job that waits for a reserved Mac takes no turn** (`mac-native`; docs/startup-gate.md): a turn begins before there is a runner,
  so a reservation for a Mac that has gone would hold the queue for up to a day.
- **`main`'s run is finished, with three legs at a time.** Each push to `main` cancelled the run before: 105 of the 137 runs
  of 20 to 22 December did not finish and 26 passed, so the runners they took checked nothing. Now the newest push waits
  for the run that is going, and `ci-changes.sh` compares it with the last commit whose run of that workflow passed, not
  with the push before, so what was left out or failed is checked then. Nobody waits for `main`'s legs: `max-parallel` 3.
  What must be read for each push, the commits' messages and addresses, is `main-commits.yml`, which has no queue. The test
  app's cache, which pull requests read, is filled by `release.yml`'s `apks` too, with the same key, as that starts at once.
- **`startup-gate` is a workflow of its own.** GitHub re-runs a failed job only when its whole run has ended. A Mac that
  never came (retry-hosted-runner.yml asks again) or a failed check then waited for the rest of the run, now with
  the queues above in it.
- **The release's images are built for what makes them.** Of 136 pull request pushes that built and checked both, 24 had only
  added a script to the image, by its name in the Dockerfile, and 26 had only changed `apksim compat`. The names are in
  `docker/scripts.list` now, which does not count (`shipped-scripts-check.sh` fails the image's build, so `build`, when a script
  that a shipped one loads is not in it), and a change of `compat` builds the arm64 image and runs the one leg that reads its
  report there (it looks at the APK's libraries for its own architecture; ci.yml's `app` leg reads the other). Both still run in
  full on what a tag promotes.
- **Not packed tighter.** Nine legs as seven would save the average pull request a minute. The legs were measured on 4
  cores with nothing else running: `sweep` kept 3.4 of them busy, `replay`, `tools` and `suites` 2.6 to 2.9, `app` and `serve`
  about 2. Seven legs would need three quarters of every core for the whole leg, and the checks that fail on a full machine (above) then
  cost more than the minute: a pull request with a job run again waited 146 minutes on average, one without 47.
- **The same suite, or walk, is not run for each question.** The run with two tests that end their process is also the
  sharded run (`ci-tests.sh`, `suite_sharded`). `crawl-check.py`'s second walk is also the one with `--record-deps`, its
  allow-list is matched against the full sweep's findings and walked with for one perturbation, and with `--quick` it has no
  walk that only prints a time. `affected-check.py` breaks its three files in one build and runs the broken suite once, which
  is also the run in shards balanced by time.

The numbers after the changes are replays, not measurements: a simulator ran the pushes of 20 to 22 December 2026 through
these job graphs, with the jobs' measured lengths and 20 places. Measured in those days, from the push to every required
check green, runs again included: 83 minutes on average, 50 in the median (149 pushes that ended green). Replayed, for one
attempt each: 45 with the workflows of 20 December, 14 with the shorter legs alone, 13 with what is above (10 in the median, 28 for
the slowest tenth; 12 before `affected` ran for device tests again), and 7.5 with 40 places (GitHub Pro). It does not know how long GitHub takes to find a Mac, which on 22 December was 7 to 19 minutes in the
median and for some jobs never.

Not done: Macs and runners are the account's. With 40 jobs at once (GitHub Pro) the same replay gives 7.5 on average;
with no limit it would be under 7, which is `changes`, `build` and one leg.

## Wear activity checks

`scripts/wear-check.sh APK OUT [IMAGE]` drives a round watch without plugins, checks the visible
rows after rotary input and compares the PNG before ambient with the restored frame, then enters ambient with each display
flag, both and neither. It also runs the modern activity when the runtime includes AmbientManager, and `scripts/health-services-check.sh` (health-services.md). It is `ci-smoke.sh`'s
part `wear`, beside `minified` in `linux-minified` and in the `linux-arm64` `app` leg, which require the app with
`SMOKE_WEAR=required`. The CI `minified` job builds it (kept in Actions' cache under a hash of `testapks/wearapp`) and
uploads it as `wearapp`: in `build` and the `app` leg, every other leg would wait for it. It is a Gradle project of its
own, so its heap is set in its own `gradle.properties`: with Gradle's default of 512 MB, `:mergeExtDexDebug` ran out of
memory (main's run of #1195, and 3 of 3 clean builds on a 4-core Linux machine). At 2 GB the most in use was 768 MB.
