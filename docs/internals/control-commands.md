# Control commands (`--control`) and what stands behind each

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Control commands

Control commands: `tap x y`, `swipe x1 y1 x2 y2 [ms]` (a finger moving over ms of the app's time and of real time, whichever takes longer, 300 by default as `input swipe`, lifting in the same turn as the last move (#948) so the release
velocity flings as on a device; Host's `Drag` follows the clock, not a count of queued events: the app's clock, which also stamps each move, and after a turn that took long
the moves missed meanwhile go out as the event's history, 8 ms apart, as a device's do; before 2026-11-13 it held
120 ms before every lift, so a timed swipe never flung), `drag x1 y1 x2 y2 [ms]` (the same path, then still at the end for 120 ms of the app's time and 24 moves, or 250 ms, before lifting:
no fling, so a scroll by the same distance every time; what screenshot specs, crawl.py and the MCP swipe tool send. Its
moves are a fixed series of points, one per 8.3 ms of MS, one per loop turn, not read off the clock: a list that takes
a touch over at the slop starts from the first sample past it, which the clock put anywhere within a step; and
Robolectric's VelocityTracker reads its last 20 samples in 200 ms, so a 120 ms hold of ~16 moves still flung. The same
drag landed up to ~50 px apart before. On a screen slower than 120 fps the moves take longer than MS (a turn each: a
300 ms drag at 20 fps ~1.8 s), and a drag under the touch slop stays down ~0.5 s, near a long press; `scripts/drag-check.py`, in ci-smoke.sh),
`wheel x y amount`, `type text`, `key NAME [count] [ctrl|shift|alt|meta|numlock|capslock]` (e.g. `key A 1 ctrl`, `key DEL 5`; the number pad's digits type only with `numlock`), `back`,
`paste`, `shot file.png` (on round watches, `Host.saveFrame` applies `FrameStream.roundMask` to a private copy, also for first-frame `--shot`), `shot --raw file.png` (all app pixels, including corners), `shot --skin file.png` (in the skin's frame), `wshot file.ppm` (the real window, captured in-process, or its content layers without chrome when WindowServer has no image for a parked canvas window), `activity`, `stack` (the activity stack from the top, `Class=resumed|paused|stopped|finishing; ...`, or `none`; `adb shell dumpsys activity` reads it), `windows`
(each window's position, size, focus, visibility and owning activity with its lifecycle flags, e.g.
`.MainActivity{stopped}`), `viewtree [FILE]` (`ViewTree`: every view of every window, indented: class, id name, screen
position and size, and only what differs from a plain view: invisible/gone, alpha, translate, z, scale, rotation,
click/longclick listeners, focus; `[compose]` marks an AndroidComposeView and `[AndroidView]` the holders of its
AndroidViews; the reply joins lines with `; `, FILE gets them as lines, `adb shell apksim viewtree` prints lines),
`selftest gpu` (checks the fallback decisions on an isolated recording and a View, also in CPU-only mode),
`selftest external-binders` (checks `ExternalBinders` lazy allocation, synthetic package merging, `PackageManager` service discovery, multi-service and rebind tokens, null-binder refusal, and `clear()`; `scripts/external-binders-check.sh`),
`insets` (system bar insets the app sees), `slop` (gesture thresholds), `frames` (frame-interval percentiles since the
last call, then what reached the screen per display vsync, GPU fallbacks by reason, affectedFrames and peakPerFrame), `fps` (per-stage cost), `display`, `shaders` (which AGSL runs on GPU vs CPU, cumulative fallback reasons, see rendering.md), `stats`
(frames, heap, `gpuFallbacks` since launch, `footprintMb`: the physical footprint as `footprint PID` shows it (`Footprint`), `cpuMs`, PID, data slot, `clockAheadMs`: how far SystemClock has run ahead of real time, `lastDown`: where the last touch went down, in display pixels, `inputMerged`: queued moves and wheel events merged into a later one), `redraw`, `stream [QUALITY] [h264 [KBPS]] [bars]` (the connection becomes a JPEG or H.264 frame stream: see "apksim serve"; `bars`, which serve and beam send: the system bars are drawn into the frames, `StreamBars`, laid over each frame by FrameStream's encoder and taken out again after it, so "unchanged" still compares the app's pixels; while such a stream is attached a headless instance follows the app's bars every 50 ms as a window does, and the three-button bar takes its touches, `SystemBars.buttonTouch`; issue 738, `scripts/stream-bars-check.py`), whose connection may then send `key`, `pace MS` and `viewport W H` (serve.html sends the canvas's size: a display shown at half size or less is encoded divided by a whole factor, the device's size in the header's upper 16 bits, `0 0` for full; issue 499, docs/serve.md, `scripts/viewport-check.py`, `viewport-page-check.py`), `appicon FILE.png [SIZE]` (the app's launcher icon drawn SIZE px square, its label in the answer: `ok LABEL`) and `sysbars` (the system bars' heights, whether their icons are dark, and `hidden=home|lock|none`), both for the system shell (`apksim os`, docs/multi-app.md), `system peer APK | deliver TOKEN INTENT | result ID CODE DATA | bind TOKEN INTENT | unbind TOKEN | bound ID ENDPOINT HANDLE | unbound ID | broadcast INTENT` (the system process's side of cross-app activities and services, `SystemLink`: another app it runs, which this app's PackageManager then shows when the app's `<queries>` make it visible; an intent another app started for one of this app's activities, base64 of its Parcel, with the token its result goes back under; the answer to this app's request ID; another app binding one of this app's exported services, and unbinding it; this app's bind ID answered with the service's binder at another app's binder endpoint, `PORT:KEY` (`0`: its onBind returned null), or ended. The app's side is lines on stderr, `[apksim] system: start ID INTENT APK` for an intent that resolves to another app's exported activity (ID 0: not for a result), `[apksim] system: result TOKEN CODE DATA`, `bind ID INTENT APK`, `provider ID INTENT APK` (another app's content provider: a bind of the made-up component `dev.apksim.system.ContentProvider`, whose `system bound` and `system unbound` the control thread answers itself, off Host's loop, as the main thread may be waiting for them), `broadcast INTENT APK` (APK `-`: every other running app; delivered with `system broadcast INTENT`), `unbind ID`, `bound TOKEN ENDPOINT HANDLE` and `unbound TOKEN`; `RemoteServices`, `RemoteBinders`, `RemoteBroadcasts`, `RemoteProviders`; docs/multi-app.md phases 3 and 4, `scripts/crossapp-check.py`), `surfacewatch NAME` (the connection becomes a feed of the screen as shared IOSurfaces, their Mach rights sent to the host's service NAME; the host releases frames with `r SEQ`; Mac only: `SharedSurface`, `native/sharedsurface.m`, docs/shared-surfaces.md), `ping`, `quit [fast | WHY...]` (fast: no flushing; WHY: the exit line's reason instead of `quit command`, as the emulator console's `kill` gives it),
`audio [on|mute]` (sound or silence now, open AudioTracks included; off is launch only) and `video [on|blank]` (next codec),
`maxfps [N]` (frame rate cap, 1-120; see media.md "Per-instance costs"), `animscale N` (animation speed, any time),
`vsync [PERIOD_US SHIFT_US|off]` (pace to a viewer's display: see `Host`).
`tap-text TEXT` (a tap at the centre of the first element showing or described by TEXT, whatever the letters' case: `tapped X,Y` or `not found: TEXT`; the whole text or
description first, wherever it is on the screen, then a whole line of one (a Flutter bottom tab is "Send", line break, "Tab 2 of 3"), then a field's hint, which
is all an empty Flutter field has; never a part of a line: `Nodes.centreOf`, `ui-inspect-check.py` on `apksim://labels`) and
`autofill [on|off|fill FIELDS]` (`Autofill`: the saved sign-in's state, or a sign-in handed over as URL-encoded
`Label=value&...&submit=Button`, logged by length only; media.md "Video", at its end): serve and beam tabs may send both.
`gaps` (`Gaps`, see robolectric-overrides.md): framework natives with no shadow that this process called, outside the baseline of harmless ones; then `known gap: ...` per known gap this run met (`KnownGaps`: the manifest's ignored declarations, WebView pages, SMS, MediaRecorder).
`gaps services [on|off|all|reset]` (`ServiceReport`, robolectric-overrides.md "The service report"): per system service, the calls the app made on its manager and who answered, with the answers that look like a default; `on` starts counting (off by default).
`profile [save|startup|counts FILE]` (`ProfileRecorder`; with `--record-profile FILE`): the Baseline Profile being recorded, docs/baseline-profile.md "Commands"; one of the commands the ANR watchdog takes for Host's own work.
`trace [status | start [FILE] [--samples [MS]] | stop [FILE]]` (`trace/PerfettoTracer`; also `--trace FILE [--trace-samples]`): starts/stops in-process Perfetto tracing (`android.os.Trace`, `com.android.internal.dev.perfetto.sdk.PerfettoTrace`, native `ATrace_*`, `Host`/`HwRenderer` spans, optional runnable-thread stack samples) and writes a `.perfetto-trace` protobuf (recording.md); host-owned in `Watchdog`.
`deps [reset|read|mark|resources [all]|start [resources]]` (`dex.Probes`, `ResourceHits`; with `--jvm -Dapksim.deps=true`): the app classes whose code ran and the resources resolved since the last reset or `restart` (each `restart` opens a span), and the app-start span; `crawl.py --record-deps` reads them per screen (docs/crawl.md "Per-screen dependencies").
Input commands (`tap`, `swipe`, `type`, `key`, `back`...) are answered once queued, and Host's loop dispatches them on its next turns.
A command that starts an activity (`open`, `system deliver`, `notifications open|action`) runs and is answered after the input queued before it, and what that input posted (Back on the root activity only posts the way to the home screen: an `open` read in the turn that dispatched it was started behind that screen), at most 20 s later (then it runs anyway, with a log line); every other command, and other clients' reads, run at once, a gesture or a long `type` going on or not, and `restart` drops what is queued, answering such an `open` with an error. Before (issue 1178) an `open` read in the same loop turn as a `back` just answered covered the screen it was for, and Back was lost.
Back, keys and text sent before a new activity's window has its first layout wait for it (`Host.windowTakes`), 5 s at most, as a device's input dispatcher does; with no window to wait for they are dropped, and the log says so (`[apksim] no window takes keys: dropped ...`). Behind the home or lock screen they are dropped silently, and touches do not wait. `scripts/input-order-check.py`.
For screenshot tests (docs/snapshots.md): `settle [MAX_MS] [QUIET_MS] [HORIZON_MS]` (answers once nothing is queued,
dirty or wanting a frame (a vsync requested for HORIZON_MS with no frame drawn, as an open Compose Popup's position polling does, is ignored and the answer says so: issue 612, `Host.busy`) and no main-thread message is due within HORIZON_MS (not counting a caret blink or AndroidX ProfileInstaller's delayed startup write), for QUIET_MS of real time with no frame
drawn; else `error: not settled ...: REASON` ("a frame is wanted" says what wants it when it can: `: a spinning ProgressBar #id at X,Y`, or `: animators running: ...`); while the app is in the background (`home`, `lock`, Back on the root launcher activity) nothing draws and either answer ends `(app in background: ...)`: match the `settled`/`error:` prefix, as mcp.py does), `restart [URL]` (every activity destroyed, the start activity (launcher or
`--activity`) or the URL's started fresh: no saved state, ViewModels cleared), `stop-app` (`adb shell am force-stop`:
every activity destroyed and none started; the instance stays until one is, adb.md "A test harness's emulator"), `diff GOLDEN ACTUAL [MAP] [DELTA]` (pixels differing by more
than DELTA, and a difference map), `clock [ISO|epoch-ms|real]` (the app's wall clock starts there and runs on).
`back` is input, dispatched a loop turn after its answer: a command read in that same turn (`open` straight after it, on a busy
machine) runs first, and Back then closes what it opened; put a `wait` between them. `back` on the last activity finishes
it and the process exits a second later (`[apksim] exit 0: the last activity,
...`, see `Exits`): there is no soft keyboard for it to dismiss. Except on the task's root activity when it was started
from the launcher intent (MAIN/LAUNCHER, the only activity in the stack) and nothing handles back: as on Android 12+
(`ActivityClientController.onBackPressed` -> `moveTaskToBack`) the task goes to the back, as `home` does without
`onUserLeaveHint` (`Host.moveRootToBack`, `DeviceControls.backToHome`; test runs do the same in `ShadowSimActivityClient`),
the instance stays and `resume` or a click brings it back (issue 480). The launcher test reads the activity's current intent, so one that called `setIntent` with another still finishes (a device uses the task's base intent).
Simulator-style device controls (`DeviceControls.java`; each is also a Mac menu item, see "Simulator features"):
`appearance dark|light|toggle`, `locale fr-FR`, `fontscale 1.3|+|-`, `timezone [ZONE]` (the zone the app sees; set at
launch with `--timezone America/New_York`; see `TimeZones` in mac-window.md), `config` (configuration the app sees),
`fold [open|half|closed|toggle|angle DEGREES]` (a folding device's posture and hinge angle, see `Fold`),
`device [phone|foldable|tablet|desktop|tv|pixel-10-pro-fold|galaxy-...|WxH[@density]]` (switch devices while the app runs: size, density, system
bars, and for TV UI_MODE_TYPE_TELEVISION, no touchscreen and a D-pad), `size WxH` (display size in dp, same device),
`window WxH [MS]` (the Mac window's content in points, as dragging its corner would: checks the drag path; with MS a
live drag over that much real time, 120 steps a second: `scripts/window-resize-check.py PORT`, run by hand on the Mac),
`window front|show|background|minimize|hide` (as `--window`, mac-window.md; `window` alone reports visible/minimized/hidden,
whether the app is active, "floating" while it floats on top, the content's size in points and the device pixels per point and, on the canvas, menu count with any pending prompt or membership, plus the run’s policy "preview local", "preview shared" or "preview off"), `window float on|off|toggle` (Window > Float on Top, as `--float-on-top`), `window click X Y` (a left
click at a point of the window's content, in points from its top left, sent through the window as a real one: checks
which view takes it), `skin [NAME|off]` (`Skinning`: a stored skin around the screen; alone, where it falls), `window close` (as the close button: while a stream viewer is attached, apksim beam's
tab, or in canvas mode, it only hides the window),
`animscale 10|1|0|toggle`, `memory [moderate|low|critical]`, `home`/`resume`, `lock`/`unlock` (a click on the window
also returns), `open URL` (deep link into the app, `DeviceControls.link`: the activity a browser's intent (VIEW, BROWSABLE) resolves to, else, for a filter with DEFAULT but not BROWSABLE, the plain VIEW of `am start -a VIEW -d URL` (issue 1046: links kept for test automation or other apps answered "no activity in PKG handles URL"); `restart URL` resolves the same way; `adb-check.py` compares both with `am start`, with and without `-p`, on the test app's `apksim-qa://` links. A redirect from the Mac's sign-in session needs BROWSABLE, as from a browser; `am start -c android.intent.category.BROWSABLE` asks for one), `clipboard [set TEXT]`, `record start [file.mov|file.mp4]|stop|toggle` (Mac
window only; a `.mp4` name gets MP4, else QuickTime; the last picture is held to the stop time, so the file lasts as long as the recording), `reveal`, `pinch CX CY FROM TO [ms]` (two fingers), `rotate left|right|portrait|landscape`,
`zoom actual|fit|in|out` (window size only), `permission [allow|deny|grant NAME|revoke NAME|reset]`,
`notifications [open N|KEY|last|clear|watch|shell|action KEY N|dismiss KEY]` (`Notifications`; for the system
shell, `apksim os`: `watch` prints `[apksim] system: notifications` at each change to what is shown, `shell` answers
base64 of a JSON array with each one's key, texts, time, ongoing, progress, small icon as a white 48 px PNG, color,
action titles and whether it pops up as a heads-up; `action` sends an action's intent, `dismiss` cancels one that is
not ongoing and sends its deleteIntent; docs/multi-app.md), `backgesture start X Y left|right | progress X Y P | cancel
| commit` (`Host.backGesture`: a back swipe as the system's gesture handler sends it; start answers
`target=home|activity|app animated=0|1`, where Back would go, and an app whose Back takes the swipe gets its progress:
an OnBackAnimationCallback on top of the window's dispatcher, else an androidx OnBackPressedDispatcher with an enabled
callback through its dispatchOnBack* methods (by reflection: an R8 app's renamed ones get a plain Back); commit is the
Back; the shell's predictive back, docs/multi-app.md), `location LAT LNG|run|bike|drive|gpx FILE|none`,
`network [online|offline|3g|lossy|latency MS|bandwidth KBPS|unmatched [clear]|failures [clear]|save|reconnect]` (see "Network";
`failures`: the app's failed requests since launch, counted with or without a `--network` option, `NetFailures`),
`network wifi [on|off|toggle|signal DBM|signal level N]` and `network cellular [on|off|toggle]` (`Radios`: Wi-Fi and
mobile data as a phone's two switches, and Wi-Fi's signal; `--wifi on|off`, `--cellular on|off`, `--wifi-signal
DBM|level:N` at launch; Wi-Fi off with mobile data on makes a metered TYPE_MOBILE/TRANSPORT_CELLULAR network the default,
both off is offline as `network offline` is; the signal reaches WifiInfo, the network's capabilities and
RSSI_CHANGED_ACTION; Features > Network > Wi-Fi / Mobile Data, `svc wifi|data`, `cmd wifi set-wifi-enabled`, `cmd phone
data`; mobile data is off by default, as apksim never showed a cellular network; docs/network.md "Wi-Fi and mobile
data", `RadiosTest`),
`biometrics [enroll|unenroll|match|nomatch|cancel]`, `bluetooth [on|off|toggle]` (`Bluetooth`: the adapter, on at
launch as an emulator boots, `--bluetooth off` otherwise; each switch, the app's own BluetoothAdapter.enable()/disable()
included (`ShadowSimBluetoothAdapter`, allowed at any targetSdk as Robolectric allowed it), goes TURNING_ON then ON, or
TURNING_OFF then OFF, with an ACTION_STATE_CHANGED broadcast for each and Settings.Global `bluetooth_on` following
(written even when there is nothing to switch); `toggle` and a `device` switch read the adapter's own state, which is the
only record of it; name Build.MODEL, address
02:00:00:00:00:00 as a device tells apps; Robolectric's LE scanner, which finds nothing; no adapter at all without
android.hardware.bluetooth; in test runs each test starts with the launch's state, and `executeShellCommand("svc
bluetooth disable")` switches it, `BluetoothTest`), `recreate` (as a configuration change: ViewModels kept),
`process-death` (state saved, activities destroyed and rebuilt from it; statics and the Application survive, so this
tests state saving, not a cold start), `kill-restore ID` (MCP's `device` setting `process-death`, a standalone
launch with control). Host backgrounds the task and FlightRecorder writes the intents and saved bundles
in checkpoint format to a private file in the slot's device folder. A failed parcel stops the handoff.
Restarts passes the 32 lowercase hex digits in `restore=` through Standby.relaunch. The replacement JVM
consumes the file once and runs Replay.restoreStack in place of the launcher activity. The socket closes
on success. MCP reconnects and requires the same ID from `kill-restore status` before reporting success.
A failed save or relaunch returns a previously visible task to the foreground. An exec can keep the PID. A failed launch before Host starts can leave the file until the slot is cleared.
Other controls include `debug layout on|off|toggle` (Show layout bounds, Views and Compose; minified
Compose apps need a `recreate`), `a11y [show]` (unlabeled controls, touch targets under 48 dp), `pick FILE...|cancel`
(answers a document/photo picker). Activities started for a result now get one (`ActivityResults`): an in-app
activity's setResult when it finishes; OPEN_DOCUMENT/GET_CONTENT/PICK/PICK_IMAGES open the Mac file panel (sheet;
headless: `pick`) and return `content://dev.apksim.files/N/NAME` (`PickedFiles`: name, size, stream); anything else
leaving the app answers RESULT_CANCELED. Headless, a pick of images also shows a screen (`PhotoPicker`, a dialog over the
requester) when the device has pictures: MediaStore's images, read as the system (`MediaStoreProvider.asSystem`, so
without the app's media permission, as a device's picker), newest first, each a tile described "Photo taken on DATE"
under the picker's privacy note and its Dismiss button, which is what a test written for a device looks for after an
`adb push` to /sdcard/Pictures. A tap on a tile answers with that file, Back cancels, and `pick` still answers and
closes it. With no picture on the device nothing is shown and the request waits for `pick`, as before. One picture per
pick; videos are not listed. Checked by `scripts/check-photo-picker.sh` with the test app's `apksim://pick-photo`
(not in CI: it needs adb and a test app built from this commit). They resolve to a stand-in for the system's documents app (`InstallState.standInPicker`), as
libraries ask before they open one (Flutter's file_picker: "Can't find a valid activity to handle the request"; `PickerDiscoveryTest`). A pick from the images or videos resolves with a type or by MediaStore's collection alone (Robolectric's PackageManager does not ask the provider for its type). ACTION_CREATE_DOCUMENT (saving a file)
and ACTION_OPEN_DOCUMENT_TREE (a folder) are not done, and resolve to nothing. The stand-in is a system package named Files and comes last (priority -1; a
device's has 100, and offers the others' pickers inside it): the app's own picker for the type opens before it, then another app's under `apksim os`, also
one its PackageManager does not show (`Host.updateActivityStack`; `crossapp-check.py`), and only then the file panel. The launcher sandbox blocks ~/Documents and ~/Desktop, so pick from
Downloads. ACTION_SEND (and choosers) go to the Mac share menu and the log.
Background work (`BackgroundWork`): started services run (and stop on stopSelf), JobScheduler jobs run once their
delay passes (charging/idle ones wait for `jobs run ID`; WorkManager rides on this), alarms fire on the simulated clock
(Robolectric's auto-schedule) and reach manifest receivers. `jobs [run ID]`, `services`, `alarms` list them.
Bound services (`BoundServices`, from `TestActivities.ShadowSimInstrumentation`'s bindService/unbindService, so in
test runs and running instances alike): Robolectric never runs a service on bind and calls onServiceConnected with a
registered binder, else with (null, null). For a service in the app's own manifest apksim binds as a device does: a
BIND_AUTO_CREATE binding creates it, onBind runs once per intent, and each connection gets onServiceConnected with
that binder or, when onBind returned null, onNullBinding; unbinding calls onUnbind (then onDestroy once no
BIND_AUTO_CREATE binding is left) and never onServiceDisconnected; connections bound without the flag that outlive
the service get onServiceDisconnected and onBindingDied, and are not connected again. As on the API 36 emulator (`NullBindingTest`), the
service class initializes on the main thread, onBind gets the first binding's intent for its filter even if that
binding ended before the service ran, and a connection bound twice hears of a binder once but of a null binding once
per binding (LoadedApk's ServiceDispatcher). Intents a binder was registered for through ShadowApplication (the FCM
service below) stay Robolectric's. A bind no installed service resolves (another app's: a companion app, Play
services) returns false and never calls back, and unbinding that connection calls nothing either, as on a device;
Robolectric returned true and called onServiceConnected(null, null), then onServiceDisconnected(null) on unbind, which
a Kotlin connection's non-null parameters threw on (a running instance died on its first idle; `apksim://install`,
`BindServiceTest`). Broadcasts (`ShadowSimBroadcastReceiver`, issue 452): each ordered delivery to a registered receiver has its own
PendingResult. Robolectric sets it on the receiver object when the delivery is queued, so two ordered broadcasts
(`sendOrderedBroadcast`, `am broadcast`) queued to one receiver before either ran both finished the second's and the
second `finish()` threw "Broadcast already finished", ending the app (`BroadcastQueueTest`). In a running
instance startService runs the instance that is bound (`BoundServices.start`): it outlives its bindings, and after
stopSelf or stopService it lives until the last BIND_AUTO_CREATE one goes (`apksim://started-service`). Starts and stops
are posted to the main looper as binds are, so all four take effect in the order the app called them. Not done: `stopSelf(id)`
stops whatever the id, and the messaging service `push` binds is an instance of its own. An
`android:process` service gets its local binder, not a proxy.
`push key=value...` or `push {"data":{..},"notification":{..}}` delivers an FCM message as Play Services would: the
c2dm RECEIVE broadcast to the app's FCM receiver, with the messaging service pre-bound (Robolectric connects a binding
only to a registered binder). Checked with the owner's app: its messaging service posts the alert.
`ble [add FILE|PRESET[:ADDR]|remove ADDR|all|rssi ADDR N|notify|set ADDR CHAR HEX|disconnect ADDR]` and `--ble FILE|PRESET`
(`dev.apksim.ble`, docs/ble.md): scripted BLE peripherals that the framework's own BluetoothLeScanner and BluetoothGatt
find and talk to (apksim answers their IBluetoothScan/IBluetoothGatt binders), in running instances and test runs
(`BleTest`; `scripts/ble-check.py` drives `apksim://ble`).
`health [add FILE|PRESET|JSON|clear [TYPE]|list TYPE|types]` and `--health FILE|PRESET` (repeatable; `dev.apksim.health`,
docs/health-connect.md): Health Connect. On API 34+ AndroidX's HealthConnectClient asks `getSystemService("healthconnect")`
(null before: no such service in Robolectric's ServiceManager, so SDK_UNAVAILABLE) and uses the framework's own
HealthConnectManager; `Health.reset` (from DeviceIdentity, before every Application.onCreate, in a try of its own)
publishes a `LazyBinder` whose interface, `HealthService` (a Proxy: methods it lacks answer ERROR_UNSUPPORTED_OPERATION
through their callback or throw UnsupportedOperationException), is made at the first lookup, over a store of the
framework's RecordInternal objects (`Store`, copied through their parcels, so every record type), kept in
`<slot>.device/health.store` in running instances (read on first use, written by `apksim-health-store` after each change
and by `SlotDevice.flush`; tied to the framework build), seeds alone per test in test runs; seeds (`Seeds`, origin
`dev.apksim.health`, preset `week`, ids from their content) replace the last launch's, and one that does not load is exit
2. Insert, read (a filter takes an interval by its start; a write-only app must name itself as the origin; both as an
emulator does), update, delete, change tokens (log of 20,000; older is expired) and aggregates (`Aggregates`: every
AggregationType by reflection, sums split by overlap, session durations less DURATION_EXCLUDE_TYPES, at most 5000
groups; no priority lists) with the platform's permission checks (`HealthConnectMappings`: the type's permission
category); an open filter end the framework filled from the real clock is moved by SimClock's offset (`openEnd`).
Health permissions are runtime permissions (InstallState, `permission grant health.X`), and `ShadowSimPackageManager`
keeps the app's PackageInfo GRANTED flags for them in step with its grants, which AndroidX's getGrantedPermissions
reads. `HealthConnectTest` (18; all but three apksim-only ones pass on an API 36 emulator), `apksim://health`
(`HealthActivity`, ci-smoke.sh, with the week preset's stability across clocks).
`camera [pattern|image PATH|off]` (`Cameras`, see "Camera": what the simulated cameras see; alone, their state: source,
open and streaming devices, frames, images, drops, outputs, then `manager: idLists N availabilityCallbacks N (registered N) announced N opens N open [...]`: what the app asked CameraManager, also logged as `[apksim] camera: ...` lines on stderr outside test runs).

`touch down X Y` starts a contact. While held, `touch second-down X Y` adds a stationary second finger in the same
window. `touch move X Y` moves the first finger, `touch second-up X Y` lifts the second, and `touch up X Y`
ends the gesture (lifting a still-held second finger first). `touch cancel X Y` cancels both. Run
`scripts/second-touch-check.sh` to check the pointer IDs, action indices, coordinates and down times.
An out-of-sequence second contact answers `ok` without changing the gesture. Serve tabs refuse these commands.

`touchmode [on|off]` (`TouchMode`, issue 424): the display's touch mode as a device's window manager keeps it. A handheld's
windows start in touch mode (Robolectric's window session already did), a touch (`tap`, `drag`, `swipe`, `pinch`, the
window's clicks) enters it, and a navigation key (Tab, D-pad) or a typing key (`key`, `type`, the Mac keyboard: a hardware
keyboard's keys, as `adb shell input text`) leaves it, through ViewRootImpl's own `checkForLeavingTouchModeAndConsume`,
which Host's direct dispatch to the views bypassed; every window is told (`ensureTouchModeLocally`), and the window
session's answer for later windows set (not through IWindowManager.setInTouchMode, which Robolectric's stand-in drops). A
TV starts out of touch mode (`--device tv`, and a `device` switch to or from one); pasted text (`paste`, Cmd+V) keeps
touch mode, as text an IME commits does (FLAG_KEEP_TOUCH_MODE). `TouchMode.start` (each launch and test setup, once the Application is up) also clears
ViewRootImpl's `sCompatibilityDone`: the framework decides once per process, from its first window's app, whether focus is
always assigned (`sAlwaysAssignFocus`, targetSdk below 28), and in a warm launch that window was the standby's warm-up's,
so every warm launch gave the first text field focus at launch and whenever a window gained focus with none (a resume,
a recreation; Compose then scrolled to it), which a cold launch never showed. The command alone reports the mode, "focus
always assigned" when that flag is set, and per window `touch|keys`, the window focus and the focused view's class; in
test runs through `executeShellCommand("apksim touchmode")`. Test runs get the starting mode only (Robolectric's
injection does not leave touch mode on keys). `-Dapksim.touchMode=false` leaves all of it as before (launches cold).
`TouchModeTest`, `ci-smoke.sh` (the Linux image starts no standby unless asked, so the warm case is checked by hand: launch twice,
`restart apksim://composeapp/trips`, `touchmode` must show no `focus=`).
`screenreader [on|off|status|next|previous|first|last|focus|activate|traversal|log [N|clear]|outline on|off]` (`ScreenReader`,
issue 805): an opt-in screen reader for testing accessibility without a device. `on` makes AccessibilityManager report what it
does under TalkBack (`isEnabled`, `isTouchExplorationEnabled`, one enabled spoken-feedback service, state and touch-exploration
listeners called; Robolectric's `ShadowAccessibilityManager`), so apps and Compose publish their semantics as for a screen
reader; `off` reverses it (not while a test's UiAutomation keeps accessibility on). `next`/`previous`/`first`/`last` move one
focus through the topmost accessibility window's elements in tree order (visible, important for accessibility, not under
noHideDescendants, labelled or actionable; a clickable view's labelled children merge into it, Compose nodes arrive merged as
Compose published them) and reply `#index [l,t,r,b] "utterance"`; `activate` performs ACTION_CLICK on the focus (a double
tap); `traversal` lists every stop (a missing label shows as "Unlabeled", a wrong order as the sequence). An utterance reads
as TalkBack's: label (content description, else text, else a field's hint, else merged children), role, state, then "double tap
to activate". `log [N]` returns what was said and announced, each `#seq kind "text"` with kind focus, activate, announcement,
window (title change), toast or live (a live-region change whose event carries text; Compose live regions send none and are not
heard), also echoed to stderr as `[apksim] screen reader: ...`. `outline` (on by default) draws a blue rectangle over the focus
in a ViewOverlay of the window's root view, so it shows in `shot` (it does not follow later layout changes until focus moves or
`outline on` is called again). No speech engine: utterances are text only. Simplified: no
TalkBack sort of siblings by position, no gestures, headings/links navigation or reading controls. Test runs (`adb shell apksim`) do not
route it yet.
`thermal [none|light|moderate|severe|critical|emergency|shutdown]` (`Thermal`, issue 149): PowerManager's thermal status,
NONE at launch; `addThermalStatusListener(Executor, listener)` registers (Robolectric's shadow covered only the one-argument
overload, and the real one threw "Thermal status listener failed to set"), is called at once with the status and again on
each `thermal` change, and `getCurrentThermalStatus` agrees (`apksim://system-sources` has a "thermal" line). `getThermalHeadroomThresholds` gives the
API 37 emulator's values, and `getThermalHeadroom` the threshold of the current status (0.9 with none), so the two agree.
`sensor [list|accel X Y Z|gyro X Y Z|tilt PITCH ROLL|shake [MS]|light LUX|proximity near|far|CM|pressure HPA|humidity PCT|temperature C|steps N|+N|heart-rate BPM|off|reset|NAME off|on]`
and `--sensor NAME=VALUE` (repeatable; `accel=0:9.8:0`, `tilt=-45:0`; `-Dapksim.sensors`, kept by warm launches) (`Sensors`): SensorManager's sensors, which
Robolectric's ShadowSensorManager has none of (an app coroutine awaiting a first sensor value hung silently: issue 96's
class). A device has what an API 36 emulator lists (`dumpsys sensorservice`: names, types, ranges and resolutions as it
gives them; accelerometer, gyroscope, magnetometer, hardware and software orientation, light, proximity, pressure,
humidity, ambient temperature, the three uncalibrated ones, gravity, linear acceleration, the rotation vectors), plus a
step counter and detector (a phone has them, the emulator does not) and heart rate on a watch; a TV has none, a
desktop no proximity, temperature, humidity, pressure or step sensors; the matching `android.hardware.sensor.*`
features follow (`SystemFeatures`, re-applied by `device` and `sensor NAME off`). `ShadowSimSensorManager` replaces
Robolectric's: each (listener, sensor) registration is a delayed message on its Handler's looper (the main looper
without one), re-posted after each event at the rate asked (SENSOR_DELAY_* or microseconds, clamped to the sensor's
minimum and maximum delay); a continuous sensor delivers at registration, then each period, with
`SystemClock.elapsedRealtimeNanos` timestamps; an on-change one (light, proximity, humidity, temperature, step counter,
heart rate) delivers its value at registration and on each change, none when the value is unchanged; the step detector
fires once per step added. A second registration of a listener for the same sensor returns false and keeps the first,
as the emulator does (SensorsTest checks that and the rest on both). No thread and nothing while nothing is
registered, and the clock is never moved. Values are one pose: gravity in the device's frame, at rest from the display
rotation (portrait upright 0 9.81 0; `rotate right`, ROTATION_90, gives 9.81 0 0), or set by `accel` and `tilt`
(`tilt 0 0` is flat: 0 0 9.81); the magnetometer is the emulator's field (47.75 uT horizontal, 9.88 vertical) in that
frame, and orientation and the rotation vectors come from both through SensorManager's own getRotationMatrix, so the
sensors agree (upright: rotation vector 0.71 0 0 0.71; the emulator 0.68 0 0 0.74 at its slight tilt); `gyro` sets a
rotation rate that stays; `shake` adds a decaying 8 Hz burst to the accelerometer and linear acceleration. Defaults are
the emulator's: light 0, proximity 1 (far, its range), pressure 1013.25, humidity 0, temperature 20 (the emulator
reports -1e28). A sensor that needs a permission (heart rate: BODY_SENSORS; step sensors: ACTIVITY_RECOGNITION,
which binds only apps targeting 29 and up) returns false from registerListener without it, as the sensor service
refuses. `sensor NAME off` makes getDefaultSensor return null and stops that sensor's events. Test runs: `reset()` at
each setup, `executeShellCommand("apksim sensor ...")` as `thermal`; events follow the handler looper's clock, which in
a default test run is simulated, so a test that does not move it sees each registration's first event only, and a continuous sensor there also delivers at most one event per period of real time (Robolectric's unpaused Choreographer moves the clock 15 ms a frame, so a main-looper listener updating a view per event made each frame bring the next event due inside one `idle()` and the first Espresso check hung: `SensorsTest.zz_...`); waiting on
the main thread with a `CountDownLatch` (clock following real time) or `idleFor` delivers them, and
`ShadowLooper.runToEndOfTasks` never returns while a continuous listener is registered. A device switch (and `NAME off`) drops the registrations of sensors the device no longer has; one `Sensor` object per sensor lives as long as the device, so `on` restores it. `heart-rate off` clears the reading (the sensor stays). Under `--snapshot` a continuous sensor delivers its first event only. A sensor's tick is not work that changes the screen: `Host.dueMessage` skips it (before, `settle` never settled while a listener was registered, naming `Sensors$Reg`), and Host's idle sleep is cut to the next tick of a listener on another looper (`nextOtherLooperMs`; a GAME listener on a HandlerThread got ~32 events a second, now 50). Each registration posts on a Handler of its own on the app's looper (an app clearing its handler's messages does not end the stream), tells `onAccuracyChanged(HIGH)` once before its first event as the event queue does, and gives strictly rising timestamps. Sensors that need a permission are hidden from `getDefaultSensor`/`getSensorList` without it (ACTIVITY_RECOGNITION only for apps targeting 29+; heart rate BODY_SENSORS, or on an app targeting 36+ also `android.permission.health.READ_HEART_RATE`: from memory, not checked on a device: the emulator has neither sensor), and an app targeting 31+ without HIGH_SAMPLING_RATE_SENSORS gets the emulator's SecurityException for FASTEST. The `Sensor` objects live for the process (an app static from an earlier test still registers); a negative rate returns false and `flush` true for any registered listener. Robolectric's own test hooks (`shadowOf(sm).sendSensorEventToListeners`, `addSensor`, `getListeners`, `setForceListenersToFail`) do not see these registrations. The control channel's `sensor` is also allowed from a serve tab, values only
(`Session.check`). Not done: Device > Shake in the Mac menu, a tilt panel, `SensorDirectChannel`, trigger sensors
(`requestTriggerSensor` returns false), batching, dynamic sensors, data injection, the emulator's two debug sensors, the
flight recorder (only the commands are kept). The test app's `apksim://edittext` (`EditTextActivity`, a focused View EditText: `settle` must answer despite the caret blink, issue 479; `ci-smoke.sh`, whose instance runs with `-Dapksim.caretBlink=true`, as a headless caret is otherwise steady and there is no blink) and `apksim://idle-zoo?on=a,b,c` (`IdleZooActivity`, plain Views, one switch and button per source: `ticker` 16 ms and `slowticker` 500 ms reposting Runnables, `caret`, `scroller` (OverScroller through computeScroll, 1000 ms), `animator` (INFINITE ValueAnimator), `viewanim` (300 ms AlphaAnimation), `sensor` (GAME accelerometer listener), `overlay` (0x0 window), `popup`, `worker` (thread posting a no-op every 50 ms), `progress` (indeterminate ProgressBar: turns for as long as it is shown, see `ShadowUiThreadVectorAnimations`); each label says what a device user would call it, "expect idle|busy|busy then idle within N ms", and its counter shows only after Refresh, so nothing changes the screen by itself; `IdleZooTest` is the Espresso side, run on both clocks, busy sources with `-e idleZooBusy true`) and `apksim://sensors[?rate=fastest|game|ui|normal]`
(`SensorsActivity`) lists every sensor with its range, event count and last values; `SensorsTest` (23 tests, 8 need the
`sensor` command; 15 run on the emulator) passes on apksim and on the API 36 emulator, and `ci-smoke.sh` drives the screen (the first event,
gravity per rotation, light and proximity changes, flat, `sensor light off`).
`compat [all]` (`CompatTable`, `CompatShadows`, `runtime/src/main/resources/dev/apksim/compat-table.tsv`): platform compat
changes follow the app's targetSdk. Robolectric's `ShadowCompatibility.isChangeEnabled(long)` answered false for
78294732, compared the target for two ids and otherwise called the real `Compatibility`, whose default delegate says
true: an app targeting 28 got every target-gated behaviour of the latest SDK. The table (393 changes, sorted so a
regeneration diffs cleanly; per-package overrides ignored) combines the 344 framework ids from Android 17's
`*_compat_config.xml` files inside the framework jar with the 49 extra mainline/system ids from an API 36 emulator's
`dumpsys platform_compat`. To regenerate from scratch against a device or saved dump, run
`scripts/gen-compat-table.py [-s SERIAL] [--from FILE] --jar JAR` (overlays the jar's XML onto the dump); to update
the committed `-o` table in place from a new framework jar, run `scripts/gen-compat-table.py --merge-jar JAR` (each
maps `enableSinceTargetSdk` as is, `enableAfterTargetSdk` + 1, and `disabled`/`loggingOnly` flags). Each row gives
its enableSinceTargetSdk or `disabled`; `ShadowSimCompatibility` answers disabled → false, since N →
min(targetSdk, 37) >= N (as a device's `CompatChange.isEnabled` clamps to the platform's SDK, so 38- and 10000-gated
changes are off for every app, one targeting 38 too), and an id the table lacks as before. 78294732 stays off
(Robolectric's activity controller delivers results itself). The target is the manifest's `uses-sdk` (else
minSdkVersion, else 1), set by `AppInfo.load` per launch (`CompatTable.configure`: a standby boots before the APK is
known, so nothing is kept; with no target known the old answers stand). `CompatChanges.isChangeEnabled(long, pkg, user)`
and `(long, uid)` asked Robolectric's platform_compat stand-in, which said false to everything; they answer for the app's
own package or uid from the same table, for another installed package by its own targetSdk, and for one that is not
installed by the change's default (on unless disabled), as a device does; with the table off, false as before. The lookup is a binary search and an array
increment: no allocation. `compat` lists the changes this process asked about, "NAME (id): on x3, off x1 [since N]",
ids the table lacks as "(not in table)"; `compat all` adds the table's size and the target in use. It works in test runs
too (`executeShellCommand("apksim compat")`; counts restart each test), to see which gates a target-N app hits.
`-Dapksim.compatTable=false` restores the old answers for A/B runs. `scripts/check-compat-table.sh` (CI,
`CompatTableCheck`) checks the logic, verifies that every `compat-change` in the framework jar's `*_compat_config.xml`
is present in `compat-table.tsv` with the same target gate/disabled flag, and confirms a lookup allocates nothing;
`CompatChangeTest` (test app, target 36: a 36-gated change on, a 37-gated one and a disabled one off) passes on the
API 36 emulator and here. The table is parsed in the standby's warm-up (`CompatTable.preload`), not on a launch's main
thread.
`keyboard soft on|off` / `keyboard show|hide` (`SoftKeyboard`): as in the iOS Simulator a hardware keyboard counts as
connected, so no soft keyboard by default; with it on (Device > Software Keyboard Cmd+K, `--soft-keyboard`) a focused
text field raises a drawn keyboard and the app gets real IME insets (imePadding/adjustResize), Back closes it first.
If a transparent editor opens while the keyboard is up, `SoftKeyboard.tick` removes the IME source from
the previous window and installs it on the new one. Tick, show and hide use the same focusable window search as
keys, skipping `FLAG_ALT_FOCUSABLE_IM` too. A plain confirmation alert takes keys but leaves the keyboard
with the editor below it. A resize updates both the IME frame and the keyboard drawn by the Mac window. On `apksim://dialogs?ime=1`, open the editor and check its visible frame, then press Back
to hide the keyboard and again to close the editor. The visible frame underneath should return to its previous height.
`rotary N [COUNT [INTERVAL_MS]]` (the crown, `SOURCE_ROTARY_ENCODER`/`AXIS_SCROLL`; the wheel sends it on a watch device).
Each repeat is a separate event at display centre, at least 20 ms apart by default.
On a watch, `ShadowSimInputManagerGlobal` lists the encoder with an `AXIS_SCROLL` range. `Host.dispatchWheel`
sets both the event ID and Robolectric's separate device reference. `apksim://rotary` checks both directions
and the framework scroll factors across device switches in `ci-smoke.sh`.
`ambient [on [burnin] [lowbit]|off]` (Wear OS
ambient mode through `com.google.android.wearable.compat.WearableActivityController`, apksim's stand-in for the watch's shared
library, which androidx.wear.ambient finds; never entered unless asked). `burnin` and `lowbit` are what the display asks of an
ambient screen (`EXTRA_BURN_IN_PROTECTION`, `EXTRA_LOWBIT_AMBIENT`, `ConfigurationDetails`; Wear Compose's
`isBurnInProtectionRequired` and `isLowBitAmbientSupported`): told once, as a screen enters, so changing them needs `ambient
off` first. apksim itself neither shifts the pixels nor drops colours. On watches, Wear Compose's
`rememberAmbientModeManager()` obtains `AmbientManager` through `com.google.wear.Sdk` (`getWearManager`, `hasApiFeature`
and `isApiVersionAtLeast` returning false, `VERSION_CODES.lookup` returning null, `VERSION.WEAR_SDK_INT`/`RELEASE` 0,
`VERSION.isIncrementalRelease()` false). Its activity controller delegates to the shared library, including resume,
pause, destroy and the minute update (`SimRunner.resetState` resets `WearableActivityController` between instrumentation
tests). Only the activity API is implemented (not `Controller.setAmbientSupportLevel`/`getAmbientSupportLevel`/
`isAmbientSupportEnabled`/`isAutoResumeEnabled`, `AmbientTransitionListener` transition types, `VERSION_CODES` constants,
or other Wear SDK managers). Transitions are immediate (`onEnterAmbient(..., true)`). The runtime jar precedes APK classes and `ClassCache.keyPart`
already covers the SDK classes outside `dev/apksim`. `--device watch|watch-small|watch-large`: round
(qualifier `round`), UI_MODE_TYPE_WATCH, `android.hardware.type.watch`, no bars; `FrameStream.roundMask` clears the corners of
streamed frames and default `shot` / first-frame `--shot` captures (unless `shot --raw`). Not done: a round mask in the Mac window, tiles and complications.
`bars [status on|off|toggle] [nav gesture|buttons|off|toggle]` (`SystemBars`; `buttons`: three-button navigation, a
48 dp bar as a Pixel's, which Robolectric's THREE_BUTTON_NAVIGATION would make 56 dp on any display taller than 600 dp,
so apksim gives SystemUi a behaviour of its own (a proxy: bottom, or the side of a phone turned sideways), and
Settings.Secure navigation_mode 0, 2 with gestures; `SystemBarsTest.threeButtonNavigationIsA48dpBar`; Device > Status Bar / Navigation Bar,
`--status-bar on|off`, `--nav-bar gesture|buttons|off`): which system bars the device has, overriding the `--device` preset
(phone, foldable, tablet: both; desktop, TV: neither) and kept across `device` switches. A bar that is off is not drawn
and gets no inset (Robolectric's `SystemUi` behaviour NO_STATUS_BAR / NO_NAVIGATION_BAR), as on a device without it;
`bars` alone says what the app sees ("status on (hidden by the app), nav gesture (shown)"). The app hiding the bars needs
no hook of ours: `WindowInsetsController.hide` reaches Robolectric's window session as the window's requested visible
types, which sets the bar invisible in `SystemUi` (inset 0), and ViewRootImpl's compatibility code turns the legacy
`SYSTEM_UI_FLAG_FULLSCREEN`/`HIDE_NAVIGATION`/`IMMERSIVE*` flags and `FLAG_FULLSCREEN` into the same hide;
`SystemBars.drawn` reads that visibility every 50 ms and draws only the bars that show. A swipe in from a hidden bar's
edge (from within 24 dp, moving 24 dp inward; `Host.dispatchTouch`, the app still gets the touch) shows them as the
system does for the window's behaviour: BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE (legacy IMMERSIVE_STICKY) draws them over
the app for 2.25 s with the insets unchanged, anything else calls the window's `show` (a device's `IWindow.showInsets`),
and the deprecated show-by-touch behaviour (legacy flags without IMMERSIVE) shows them on any touch. Test runs keep
Robolectric's no bars unless `--status-bar`/`--nav-bar` ask for them, reset at each test's setup; a test's
`executeShellCommand("apksim bars ...")` changes them for that test (`SystemBarsTest`). The test app's
`apksim://systembars` screen shows its insets ("bars: status=48 nav=48") and has buttons that hide the bars each way.
The Android Keystore (`SimKeyStore`, provider "AndroidKeyStore": KeyStore including `KeyStore.Entry` methods
`getEntry`/`setEntry`/`entryInstanceOf` without entry passwords, AES/HMAC KeyGenerator, EC/RSA
KeyPairGenerator with KeyGenParameterSpec) is a test keystore: keys, their certificate chains and trusted certificates
persist in the app's data folder in the clear and no use restriction is enforced (`scripts/check-simkeystore.sh`,
`SimKeyStoreCheck`). A generated pair's certificate is a stand-in with only its public key. Its keys are ordinary
JDK keys, so its second provider, "AndroidKeyStoreBCWorkaround" (`KeyStoreCiphers`: the ciphers, MACs and signatures that work on the store's
keys, which some libraries name in `Cipher.getInstance`), passes each to the first of the other providers that takes the key
(Bouncy Castle's AES takes a key that does not call itself AES, the JDK's does not). It serves only who names it: a request that names no provider
(but see `KeyStoreCiphers` for one asked about itself before it has a key) tries the others anyway, and once went round through this one to a StackOverflowError with a key they all refuse. Without it Flutter's secure storage plugin threw
NoSuchProviderException at its first read, and an app waiting for it showed a spinner for good
(`KeyStoreTest.keystoreKeysWorkWithTheWorkaroundProvidersCiphers`, `aKeyNoCipherTakesIsRefusedAndAKeyOneTakesWorks`).
`record` without a Mac window (headless, Linux) writes Motion-JPEG `.avi` (`MjpegRecorder`, 30 fps, Android's JPEG
encoder), or H.264 when the file is named `.mp4` and an encoder opens (`Mp4Recorder`: what `adb shell screenrecord`
is asked for); with a window `.mov` H.264, or `.avi` if the file name says so. Configuration changes recreate activities as on a device (state not in
`rememberSaveable`/`onSaveInstanceState` resets). A command that throws answers `error: ...` instead of ending the app.
Every answer is one line (`Control.oneLine`: line breaks become `; `), as every client reads one line per command.
`nodes tree [all]` (every accessibility node with depth, class, id and flags, records split by U+001E: what `scripts/crawl.py`
hashes and taps),
*Views that say nothing until asked* (`LateTrees`): Flutter builds its semantics tree only while AccessibilityManager is enabled, so `nodes` had one empty view
until `screenreader on`. A command that reads the tree (`LateTrees.reads`) first looks for a shown view whose class, not the framework's, overrides
`getAccessibilityNodeProvider` (R8 renames FlutterView, not that) and answers null: accessibility is then enabled, without a service or touch
exploration, and the command is held at the head of the queue (`Host.heldQuery`), the loop turning, until the view's
provider has a first child, or 3 s, once for each class until one of its views has a tree (`apksim://own-nodes?bars=none`: an empty chart was waited for again after each
`recreate`). The 3 s are the class's, not the view's: an empty chart made and laid out again every 200 ms held the query, and all commands behind it, for good (`bars=churn`), as would one beside a full chart of its class if that ended the wait (`bars=mixed`).
`wait until` is not held: it asks at each check, as the screen it waits for may come after it (`bars=late`), its timeout runs meanwhile, and nothing counts as absent before the first tree. `wait-tree` does both. A view that throws as it is asked is not waited for: the query meets the exception itself and answers `error:` (`bars=broken`; thrown from the wait, it ended the app). `ui tree` and `at`, answered on the control thread, wait in `Inspect.serve`, and `uiautomator dump` in
`AdbShell`. *The side effect*: accessibility stays on to the end of the process, the app builds its tree with every frame and may behave as with a
service connected; stderr and `screenreader status` say so. Observers (recorder, bundles, `settle`) never enable it, nor a test run,
whose UiAutomation does. An accessibility event moves `ui rev`, whoever enabled accessibility, as such a tree changes without a frame, and with it ends what `ui-tree fast` kept (`bars=renamed`). Robolectric's
list of every event sent, which nothing empties, is kept in test runs only. `flutter-check.py` `semantics`; `ui-inspect-check.py`
holds that an app without a view that answers null is not told. *Not done*: `apksim replay --journey` finds no labels in a Flutter app's recording made before a query.
`nodes` gives each node `role="..."` (`Nodes.Node.role`: the role description Compose sets for a Tab or Switch, else the
class's simple name, so a Compose node without a role is `View`) and, when it has any, `actions="click,long-click,set-text,scroll"`
(from its accessibility actions; any scroll direction is `scroll`), after the attributes it had (none renamed: readers
that list the keys they know, as `mcp.py` did, add these two).
`ui find SELECTOR [limit=N]` (`Selector`, issue 836): the accessibility nodes of the windows `nodes` reads that meet every
`KEY=VALUE` word, as `{"count":N,"nodes":[...]}`, the first N (20) in `nodes` order, each with its `ui tree` id (as
`nodes tree ids`), `bounds`, `text`/`desc`/`hint`/`resId`/`testTag` when set, `role`, `actions`, `clickable`, `enabled`,
`field` and `offscreen` when scrolled away. Keys: `text` (whole, any case), `textContains`, `desc`, `resId` = `testTag`
(the resource id whole or after `:id/`, or the test tag), `role` (any case), `clickable`/`enabled`/`field`/`visible` `true|false`.
A word without `KEY=` continues the value before it (`text=Add trip`), since the line is split at spaces; an unknown key,
a key twice or an empty value is an `error:`. A Compose test tag reaches accessibility as a resource id only with
testTagsAsResourceId; otherwise Compose lists it as extra data (`androidx.compose.ui.semantics.testTag`) and fills it only
when asked with a non-null argument Bundle (`Node.testTag`). It answers in `Host`'s loop (no snapshot);
not in test runs, whose shell has no `ui` (`AdbShell.testRunControl`). `Selector.parse`/`find` are the one place selectors are read and matched: `mcp.py`'s `selector` sends `ui find`.
`ui-inspect-check.py` (tag with testTagsAsResourceId off, a view id), `ci-smoke.sh` (three same-label icons told apart
by tag, `role`/`actions` in `nodes`), `mcp-check.py` (selectors in `nodes`, `tap`, `type`; an ambiguous one refused).
`wait until SELECTOR [present|absent] [timeout=MS]` (`WaitUntil`, issue 837; also `adb shell apksim wait until ...`): waits in the
instance for a node that meets the `ui find` selector to be there (`present`, the default) or gone (`absent`: a dialog,
a loading label), up to 60000 ms (default 5000). Host's loop reads the reported windows' tree once per frame drawn (every 100 ms
when none is, as in the background), on the turn of that frame, so it answers in the frame that shows the condition, and
a spinner or an animation elsewhere does not hold it up as it does `settle`. Answers `ok MS` and the matches as `ui
find` gives them (`ok MS` alone for `absent`), or `error: timed out after MS:` and what was there last: `still there:
{...}` for `absent`, else `closest, K of N keys: {node}` (the first node meeting the most keys) or `none`, so a wrong key
is told from a slow app. A value is a selector key, so `text=VALUE` is `present` with that text. A final number belongs to the label (`text=Page 2`) unless it follows an explicit mode
(`text=Page 2 present 5000`). Append `present` to match a label ending in a literal `absent` or `present`.
A word like `x=value` starts another key and cannot continue a label. `visible=true` filters before the result limit.
Between frames the host sleeps until the next check or timeout and may still trim idle memory. A node
scrolled away counts as there by default (`ui find` lists it, `offscreen`). MCP adds `visible=true` to both
`ui find` and `wait until` so a clipped node neither satisfies a presence check nor appears in a read. A second `wait until` replaces the first (`error:
replaced`). Not in `--instrument` runs (no Host loop). `drive.py`/`ctl.py` sleep for `wait MS` only. `ci-smoke.sh`:
beside a spinning ProgressBar, a node after 1.5 s and a label going away (`apksim://faults?load=MS`), a timeout.
`ctl.py apps|container PKG|erase PKG` lists, locates and deletes app data (erase refuses while an instance holds it),
erase with each slot's `<slot>.device/` (its /sdcard and Settings values, `SlotDevice`).
`scripts/ctl.py list` / `ctl.py [@PID|@PORT|@APKNAME] CMD [ARGS] [';' CMD...]` finds running instances by themselves
(each writes `work/tmp/<pid>/control.port`, and `launch.info` with APK, device and launch owner); `--control auto` takes a free port.
`ctl.py` (for a chain of commands) and `drive.py` print the length instead of the text of `type`, `type64`, `autofill fill`,
`devpush` (not its package), the last word (the extras) of `system deliver|result|bind|broadcast`, a `key` that types, `clipboard set` and `auth`: the list the
instance's own log line uses (`CommandLog`), plus the last two. A `key` that types (`CommandLog.typingKey`: letters, digits, symbols, Space, the number pad,
Shift and Alt; the flight recorder's rule for a password field too) is `key (1 characters)`, its modifiers left out, since a password also comes a key at a
time: UiAutomation's `injectInputEvent` (Maestro's `inputText`) and `adb shell input keyevent` (issue 1129). A line a key tells the length, as `type` does.
Enter, Delete, Tab, Back, arrows and anything with `ctrl` or `meta` are shown as sent. The reply to a character no key is named by
(`key !`) does not repeat it, since the clients print replies. `scripts/control-echo-check.py` (CI quick check, a fake control socket)
keeps both clients to it, `scripts/check-control-auth.sh` the instance's line, `adb-check.py --log` a running instance's log;
`Host.sendChar` falls back to `InputConnection.commitText` (with UTF-16 surrogate pair
buffering and `ACTION_MULTIPLE` fallback) for non-ASCII characters: through the connection InputMethodManager has open to
the focused view (robolectric-overrides.md "The served view"), else (a dialog in a snapshot run, whose window has no focus)
through one made for it.
A view that answers a key later than it takes it needs more (`mayAnswerKeysLate`: it has a connection and does not call itself
a text editor, `onCheckIsTextEditor`; Flutter's engine asks Dart about each key and gives it to the text field when the answer
comes). A committed "é" overtook the "h" typed just before it ("héllo" became "éhllo"), so to such a view a run of `type` with any character
no key types goes through the connection whole, and a commit waits 100 ms after the last key (`key DEL`, then `type é`).
Pasted text always goes through the connection there, `paste`'s and Cmd+V's: the window posts a paste character by character, so its first letters may be out before one no
key types is in. The window's characters pass through the script queue one at a time (`Host.nextInput`), to wait as a script's do. `flutter-check.py` `text_pasted`, headless: `scripts/jdi/Paste.java`
answers `SimWindow.poll` as the window would; Cmd+V in a real window was not tried.
After Tab or Enter (an arrow or a tap too, in a view with its own `getAccessibilityNodeProvider`) every character waits those 100 ms while the focused view does not call itself a text editor (`focusUnsettled`): the key may
move the focus, the recorder asks the view what its field is, and on a busy Mac Flutter took 70 ms to say, so the first letter of a password was recorded (`text_recorded`).
A replay types each character at its recorded time, and commits a run whole as it was (`Replay.runHas`: characters less than 100 ms apart; `text_replayed`: "aébécé..." came out of order in 1 of 2 runs).
*Not covered*: an app that takes longer than 100 ms to move the focus.
Who the control channel lets in (`Control.admit`, 2026-11-19): a connection whose first line is an HTTP request
line is closed unanswered, always: a page in the user's browser can POST to a loopback port, and the lines of its body
ran as commands (checked: `clipboard set` from a `curl` POST with an Origin header). `--control-token-file FILE`
(`-Dapksim.controlTokenFile`, warm launches too; a host app's option, not for serve, beam or mcp) makes every connection
send `auth TOKEN` first (FILE's content, 16+ characters, compared in constant time; answered `ok`; anything else gets one
`error:` line and is closed), streams included; a file that cannot be read stops the launch (exit 2; the launcher's
sandbox profile lets that one file be read wherever it is, but a warm launch's standby has its own profile, so a
launch whose token is in the home folder goes cold: releases-and-linux.md on the sandbox's reads). The file's mode is the owner's to keep private, and
there is no limit on wrong tokens: use a long random one. Any first line shaped `METHOD TARGET HTTP/N` counts as HTTP. Without the option `auth X`
is answered `ok`, so a client may always send it. `scripts/drive.py` reads `APKSIM_CONTROL_TOKEN_FILE`; `ctl.py`,
`mcp.py` and serve do not send a token yet (they start instances without one). The JVM client (`client/`, docs/jvm-client.md) always makes one, and reads two launcher lines, `[apksim] control port N` (`--control auto`) and `[apksim] exit N: REASON`: keep their form (`client-check.sh` fails otherwise). `scripts/check-control-auth.sh` (CI,
`ControlCheck`). The adb port has no such option.

## Shared control and agent feedback

- `claim [status|release|--force|use ID]` (`WriteLease`) runs after authentication, before
  tabshell, network rules, UI inspection or Host's queue. Streams (including relaywatch and fwdwatch)
  and the immediate reply to an outstanding provider request pass first. Otherwise a lease can block the
  thread waiting in RemoteServices.acquire (`crossapp-check.py` takes a lease while routing that reply).
  Other system commands and input from the shell or a tab count as writes. Use leases on standalone instances.
  Only listed reads pass for another client. Even `settle` and `wait` would
  replace the writer's pending wait. Existing streams and admitted work continue. A UUID lets a later
  `ctl.py --lease ID` resume the lease. The ten-minute idle clock uses nanoTime, including across disconnects.
  `ControlCheck` advances a test clock. No lease on adb, the Mac window or internal Control.submit calls.
- `events on|off`, `events [SEQUENCE]` (alias `what-happened`) (`AgentEvents`, docs/mcp.md).
  Host samples its existing roots for a focused application window over the activity, the top activity and
  ShadowToast's count. Weak references keep no previous screen alive. DeviceControls, Permissions, SoftKeyboard
  and Crashes report transitions directly. NetFailures reports only counted failures. A read settles only
  expired address fallbacks, leaving a later successful connect free to cancel a recent failure. The ring
  stores 128 events with up to 200 characters of detail, discarded on off. MCP starts it at launch.
- `mode cursor [on|off]` overrides the input recording default. MCP enables it for windowed launches and
  Host for replay. SimWindow sends only scripted one-finger events to a layer on the Mac window, separate
  from app pixels. The trace viewer already draws the input track. No overlay on a headless stream.
- `scripts/agent-controls-check.py PORT` (ci-smoke app) drives two clients on the test app, including
  `apksim://dialogs?toast=1&open=modal`, a permission request and a failed load. `scripts/mcp-check.py`
  checks the three tools. On Mac, compare `wshot` with a scripted finger down before and after `mode cursor off`.

## UI inspection (`ui`)
The contract (commands, every key, examples) is docs/ui-inspection.md: this is how it is made and why.
`Inspect` (commands, the revision, the snapshot queue), `InspectTree` (the model `N`, views, JSON, hit test, `ui node`
of a view), `InspectCompose` (layout nodes by reflection, the accessibility stand-in, `ui node` of a layout node),
`InspectCalls` (composables: slot table walk, names, the calls table), `InspectParams` (a call's arguments),
`InspectCounts` (recompositions), `JsonOut`, `WeakIds`.
- **Two phases.** The main thread copies the hierarchy into plain `N` objects (`InspectTree.capture`); the thread of
  the control connection writes the JSON (`Inspect.json`, cached per snapshot and `since`). `Control` answers `ui rev`,
  `ui tree` and `ui at` itself (`Inspect.fromControl`) rather than queueing a `Pending`: an unchanged `since` is a
  counter read, and a wanted snapshot is a `Request` that `Host`'s loop serves after `render` (`Inspect.serve`), in the
  slack of the frame just drawn; with a frame on its way it waits for it (25 ms at most). One capture answers every
  request waiting. `rev` is frames drawn plus `Inspect.bump()`s (a window or activity change is a frame; counts and
  switches bump). Not a push channel: a poll of a still screen never reaches the main thread, a changed tree is
  cheaper to send whole than to diff (1 ms for 140 KB), and a client cannot miss an update.
- **Views** come from `Host.rootViews()` bottom to top, bounds from `getBoundsOnScreen`, ids from `WeakIds` (not the
  accessibility view id: every window's root has `ROOT_ITEM_ID`). A window that is not shown is listed without its
  views unless `all` (a stopped activity under the top one cost as much as the screen). The XML a view came from is
  `View.getSourceLayoutResId`, which the framework fills at inflation in every build; `ui attributes on` is
  `View.sDebugViewAttributes`.
- **Compose layout nodes** are read by reflection, resolved once per `AndroidComposeView` class into method handles
  (`InspectCompose.Api`; Kotlin's `$ui`/`$ui_release` and inline-class name suffixes are matched by prefix):
  `getRoot`, `LayoutNode._foldedChildren` (virtual nodes flattened), `semanticsId` (the id: Compose's own, the
  accessibility node id, renewed on reuse), the outer coordinator and `LayoutCoordinates.localBoundingBoxOf` from the
  root (one ascent a node, transforms included), `getModifierInfo`, the semantics configuration. Per node a `Memo`
  keeps the modifier chain's names and the semantics by the identity of the objects they were read from, so an
  unchanged node costs a few field reads; the per-host state is in a tag of the host view (`STATE_TAG`; a weak map
  by view would never let go, since what is remembered reaches the view again through the app's lambdas). A node a
  lazy list keeps for reuse (`isDeactivated`) and all under it are `attached: false` and asked nothing more: their
  coordinates throw "not attached" (a fling on the test app's list ended layout-node reading for good before that
  was handled; `ui-inspect-check.py` flings it). An exception while reading a host gives that snapshot the
  accessibility nodes, and only five in a row turn the layout nodes off. An `AndroidView`'s holder is put under its layout node
  (`interopViewFactoryHolder`). A member that is not there sets `Api.missing` and the host falls back to its
  accessibility provider's virtual nodes (same ids; 1.5 ms a snapshot while drawing, the last list kept and marked
  `stale` past that): what a minified app gets. Reading minified Compose by shape was not done: a wrong guess shows a
  wrong tree.
- **Names and call sites** need Compose to record source information, which it does for compositions made while
  `androidx.compose.ui.platform.isDebugInspectorInfoEnabled` is true (the switch Android Studio's inspector sets):
  `setContent` then keeps each composition's `CompositionData` in the host's `R.id.inspection_slot_table_set` tag,
  subcompositions included. Hence `recreate` after `ui names on`, or `--ui-inspect names` (`Inspect.start`, after the
  Application is up, on cold and warm launches: `-Dapksim.uiInspect` is on the launcher's warm list). The walk
  (`InspectCalls.walk`) goes through `CompositionGroup`s with the public tooling API, parses `sourceInfo`
  (`C(Name)...:File.kt#hash`, a call's line is the next location of its parent group's string, as ui-tooling-data
  does), and attributes each layout node the chain of calls above it. It runs only when a captured node has no call
  yet or counting met new scopes, per table by the slot table's `version` (found through the composition's
  `slotStorage` by the object's own class: the declared type is abstract in Compose 1.12), in slices of 1.5 ms while
  the app draws (`-Dapksim.inspectNamesBudgetUs`); a table that changed between two slices is resumed at the same
  place (`resume`: the same number of groups in at each level, checked by the group's identity) rather than read
  again from the top, so a screen that recomposes every frame is still named in slices. Package names come from the
  hash (`|String.hashCode|` in base 36) over the app class loader's defined packages. A call's id is a `WeakIds`
  number of the group's identity (an anchor; for source-information-only groups a value-equal object, hence
  `canonical`). The calls table is copied on the main thread (`CallsTable`, arrays) and written as JSON by the first
  thread that sends it; `callsRev` keeps it out of every later tree.
- **Recomposition counts** are a `java.lang.reflect.Proxy` of the app's
  `androidx.compose.runtime.tooling.CompositionObserver` set on each host's root composition
  (`CompositionImpl.setObserver`, found through `wrapped_composition_tag`); `onScopeExit` counts a composition or,
  when `RecomposeScopeImpl.getSkipped` says so, a skip, per scope object, forgotten when Compose says the scope is disposed (`onScopeDisposed`). Hosts are observed at the switch
  and, while counts are on, looked for every 16 frames and whenever the number of windows changes (`Inspect.frame`),
  so a new screen is counted without a client asking. Nothing is registered while counts are off.
- `JsonOut` keeps "this container has a member" per depth in an array that grows: a tree level is two containers, and
  the first version's 64 bits made invalid JSON of a screen 31 levels deep (`apksim://inspect?depth=40` in the check).
  `InspectCalls` holds a composition's data and its scopes weakly (Compose's own set of a host's compositions is
  weak; a lazy list makes one per item), and the observer's handle is in a tag of the host view.
- **Tried and not used:** `Recomposer`'s hot-reload flag to get source information (it changes how composition errors
  are handled); `Composer.setDiagnosticStackTraceMode` (changes exceptions); `CompositionTracer` and the
  `traceEventStart` strings (per function, not per place in the tree, R8 removes them, and a tracer costs every
  composable call while set); translator hooks on `startRestartGroup` as Studio's JVMTI agent does (the observer gives
  the same counts with no bytecode change); a diff or push protocol.
- **Measured** (2026-12-01, M-series Mac under other load, headless, AOT cache, test app; `frames`/`fps`/`ui` over
  8 s windows, no client and a client polling `ui tree since=REV` at 10 Hz, interleaved): docs/ui-inspection.md
  "What it costs" has the table. A snapshot is about 1 µs a node on the main thread, after the frame.
- A snapshot is put off, three frames at most, when the loop turn that drew the frame took over 3.5 ms
  (`Inspect.serve`, `captures.putOff`): opening a 1,000-node screen under a 10 Hz client otherwise put the first
  snapshot (every node new: 3 to 8 ms) right behind the frame that composed the screen.
- **Not done:** a subtree request, diffs, minified Compose by shape, retracing with a mapping file, why a composable
  recomposed, test runs (`--instrument` has no control loop), serve and beam tabs (`--ui-inspect` is refused there).
  A capture is not split across frames: on an app whose every frame leaves less slack than a snapshot takes, a
  refresh delays the next frame (open-work.md). The first snapshot of a run is cold code (15 to 45 ms once).
- `scripts/ui-inspect-check.py PORT` (`ci-smoke.sh`, app leg; in the minified leg `--minified` against the test app's R8 build type,
  `:app:assembleMinified`): tree shape, provenance through include and merge, stable ids, `since`, hit test, details,
  the `nodes tree ids` join, names after `recreate`, counts after taps, attributes. `apksim mcp` has an `inspect`
  tool that turns the tree into an outline (`scripts/mcp-check.py`).
