# The adb device

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## adb device
`./apksim --adb PORT ...` (or `--adb auto`; the port is written to `work/tmp/<pid>/adb.port`), then
`adb connect localhost:PORT`: the instance shows in `adb devices` as `apksim_phone` and standard adb tooling drives
it. `AdbServer` is the device side of the adb transport (CNXN without AUTH or TLS, OPEN/OKAY/WRTE/CLSE with one
WRTE in flight per stream) plus `sync:` v1 (STAT/LIST/SEND/RECV). `AdbShell` is a small shell (`;` `&&` `||`,
quotes, `>`/`>>`, an unquoted `*` in the last part of a path as a file name pattern (`rm -f /sdcard/Pictures/shot-*.jpg`;
one that matches nothing stays as written); no pipes: pipe on the Mac) whose commands go through `Control.QUEUE`, i.e. the same
`Host.runCommand`/`DeviceControls.run` code as `--control`; anything needing the main thread otherwise is posted to
the main looper (`AdbShell.onMain`). The port answers before the sandbox exists, so `shell:`/`exec:` requests are held
until the framework is ready (`AdbServer.frameworkReady`, from `Host.run`, or `SimRunner` in test runs; after 60 s:
`apksim: still starting, retry`): one that ran in that window initialised `android.os.Looper` on an adb thread outside
the sandbox and the app died with exit 10 (issue 189). Checked with adb 36 against the test app:
`adb shell input tap 733 1533` (FAB count goes up), `input swipe|text|keyevent` (BACK/HOME/POWER/MENU map to
back/home/lock/unlock; key codes by number too), `input tap|swipe` return once the Host has dispatched them, a swipe
after its duration, as on a device (they returned at once, and a 1.5 s hold lifted seconds later on a slow screen), `adb shell screenrecord [--time-limit N] FILE` (the control channel's `record`, run until the limit (180 s default and cap) or until the client goes; FILE is a device path such as /sdcard/x.mp4 for `adb pull`; the movie is the recorder's own format, AVI headless and QuickTime in a window, whatever the name says, at the display's size: `--size` and `--bit-rate` are accepted and not applied; checked by `adb-check.py`), `adb shell perfetto [-t DURATION] [-c CONFIG [--txt]] [-o FILE|-] [--samples [MS]]` and `adb shell atrace` (captures into `PerfettoTracer` and writes `.perfetto-trace` to `/data/misc/perfetto-traces/`, `/data/local/tmp/`, or stdout `-`; checked by `perfetto-check.py`), `adb exec-out screencap -p > shot.png` (the display: `shot --display`, the app's pixels with the drawn soft keyboard, bars and banner over them when there is a window; headless it is the unmasked app pixels, as `shot --raw`, so `screencap` stays rectangular on round watches; without `-p` raw RGBA),
`adb shell uiautomator dump [--compressed] [--windows] [FILE]` (`UiDump`: the stock tool's XML and its "UI hierchary
dumped to: FILE" line, AOSP's AccessibilityNodeInfoDumper attribute for attribute, NAF included, from the active
window's tree as UiAutomation reads it here (`--windows`: every window it reports, so none a dialog covers), so
Compose nodes and testTagsAsResourceId ids show; default
/sdcard/window_dump.xml, `/dev/tty` prints it, so `adb exec-out uiautomator dump /dev/tty`; `--compressed` drops views
not important for accessibility, lifting their children; it waits up to 1 s for the main thread to go idle first),
`adb shell am start -a android.intent.action.VIEW -d apksim://composeapp/trips` (= `open URL`; with `-p PKG`, `-c` or extras `AdbShell.start` resolves the intent as given, so `-c android.intent.category.BROWSABLE` finds only BROWSABLE filters. `resolveActivity(intent, 0)` there also takes a filter without DEFAULT, which a device refuses), `am start [-W] -n
PKG/.Act` (an already running activity is brought to the front, not stacked; `-W` returns once the launched activity is resumed and has drawn two frames, 3 s at most, as a device's waits
for its first frame; a redirecting activity makes it wait the full 3 s), `am broadcast|startservice`, `monkey -p
PKG 1`, `pm list packages|features|instrumentation`, `pm path|grant|revoke`, `wm size|density`, `settings get|put
global|system|secure` (`animator_duration_scale` = `animscale`, `font_scale` = `fontscale`, global `bluetooth_on` =
`bluetooth`), `svc wifi|data enable|disable`, `cmd wifi set-wifi-enabled enabled|disabled` and `cmd phone data enable|disable` (= `network wifi|cellular`), `appops set|get [--user N] PACKAGE [OP [MODE]]` (also `cmd appops`: the mode is kept and read back, and nothing consults it, so a test tool that sets an app's permissions up with `pm grant` and `appops set` opens the app, while `deny` takes no granted permission away), `pm clear-permission-flags` and `wm dismiss-keyguard` (nothing to clear or dismiss: they succeed), `cat /proc/uptime`, `content query|delete --uri URI [--projection A:B] [--where SQL] [--sort ORDER]` (the app's ContentResolver asked as the system, so MediaStore answers with everybody's media as it does adb's shell on a device; `insert`, `update`, `call` and `--bind` are not there), `cmd connectivity airplane-mode [enable|disable]` (= `network offline|online`; alone it answers `enabled` or `disabled`) and `dumpsys connectivity` (the one line scripts wait on, `Active default network: 100` or `none`), `svc bluetooth enable|disable` and `cmd bluetooth_manager enable|disable|wait-for-state:STATE_X` (=
`bluetooth`), `dumpsys bluetooth_manager` (enabled, state, address, name), `cmd uimode night yes|no`, `getprop`
(`sys.boot_completed=1` once the app is up), `run-as PKG`, `ls/cat/rm/mkdir`, `dumpsys` (below), and
`adb shell apksim CMD...` for any control command. `adb shell dumpsys SERVICE` is `Dumpsys`: text in the layout of a device's dump where tools grep it, built from state
this process keeps, and only that (no battery stats or per-uid policy). `activity activities` has `Display #0`, the
task, one `Hist #N: ActivityRecord{hash u0 PKG/.Act t1}` per stack entry with its `state=RESUMED|PAUSED|STOPPED`
(Host's `stack` control command, top first), then `mResumedActivity:`, `ResumedActivity:` and `topResumedActivity=`;
`activity top` is the `TASK PKG id=1` / `  ACTIVITY PKG/.Act hash pid=N` form. `window windows` lists each window
`Window #N Window{hash u0 PKG/CLASS}:` top first, with `mFrame=[l,t][r,b]`, `mHasSurface`, then `mCurrentFocus`
(the resumed window when none has window focus, as headless) and `mFocusedApp`. `package PKG` is `Package [PKG]`
with `versionCode=N minSdk=N targetSdk=N`, `versionName=`, flags, install times, requested, install and runtime
permissions with `granted=`; another name prints `Unable to find package: NAME`. `alarm` has `Pending alarm batches:`
and a `Batch{}` with `ELAPSED_REALTIME #0: Alarm{hash type 3 origWhen N whenElapsed N package PKG}` per alarm the
shadow AlarmManager holds; `jobscheduler` has `Registered jobs:` with `JOB #u0aN/ID: hash PKG/.Service`, its
JobInfo constraints and latency, and `Active jobs:` (those `jobs` shows as running); `notification` has
`NotificationRecord(0xhash: pkg=PKG user=UserHandle{0} id=N tag=T importance=N key=0|PKG|N|T|UID: Notification(...))`
and the extras (`android.title=String (...)`). `bluetooth_manager` is unchanged; `dumpsys -l` lists these.
Not done: the dumps' device-wide sections, `dumpsys meminfo|battery|display|...`, and an `activity` subcommand other
than `activities` and `top`. `scripts/adb-check.py` checks the deep links above, the activity, window, package and notification formats, and the alarm and job entries after the Settings tab's Background button.
`adb logcat` reads `AdbLog`: ShadowLog.stream is replaced by a
tee that timestamps lines into a 20k-line ring and still passes them on (`logcat on` keeps working; a watcher puts the
tee back when the stream is reassigned); supports `-d -c -t N|TIME -T N|TIME -s -e`, `TAG:LEVEL` and `*:S`.
Formats (issue 880, `LogcatFormat`): `-v brief|process|tag|thread|raw|time|threadtime|long` with `epoch`, `usec`, `nsec`,
`uid`, `year`, `zone` and a zone's name, worded as AOSP's logprint.cpp (`epoch` right-aligned in 19 columns, `%19lld`;
`uid` as getpwuid names it, `u0_a1`, when that fits 5 columns, else the number, then `:` before the pid, a space in
threadtime; `zone` appends strftime's ` %z` and each one toggles it; any other word that names a zone, `UTC` or
`Europe/Paris`, sets the zone the times are in and toggles the offset, as logprint's TzSetter, and is the zone a
`-T 'MM-DD ...'` time is read in). Numbers are ASCII whatever the device's locale (Locale.ROOT: under ar-EG
String.format gave Arabic-Indic digits, which Studio's header regex refuses); `process` keeps logprint's two spaces
before `(TAG)`. `log [-p PRIORITY] [-t TAG] MESSAGE` writes a line as the app's `Log` would (a device's
/system/bin/log), so checks can read back a known line. `-B`/`--binary`:
one `logger_entry` per line, header v4 (28 bytes, little-endian: len, hdr_size, pid, tid, sec, nsec, lid 0, uid), then
the priority byte (2-7), tag and message each NUL-terminated, the payload cut at 4068 bytes on a UTF-8 boundary;
streaming like the text form, through `shell:` as through `exec-out` (no line-ending translation). Android Studio
Narwhal's Logcat window does not ask for `-B`: its `LogcatServiceImpl` reads `logcat -v long -v epoch -T N` (`-v epoch`
when the API level has it; `logcat --proto` only for API 36 and up, behind a Studio flag). apksim printed threadtime whatever `-v` asked, which Studio's `LogcatHeaderParser` matches
nowhere: the empty window of the report. Checked by running Studio's own `LogcatHeaderParser` (EPOCH_FORMAT and
STANDARD_FORMAT) over the output (every header parsed) and a parser of AOSP's `struct logger_entry` over `-B`, live
and with `-d`; `adb-check.py` checks both (Studio's header regex, ASCII digits only, the record layout), and with lines
of its own (`log -t`): streaming through `shell:` in text and `-B`, a 4071-byte message cut to 4063 bytes (not inside
a character), `-T` at a line's own time in both forms, `threadtime,uid` and `time,uid`, `time,year,UTC` against the
epoch, `zone` and `zone,zone`, and four formats under `locale ar-EG`. Each line of a multi-line message (a stack trace) is an entry of its own, so `-v long` gives it a header and `-B` a
record per line, where a device has one per `Log` call (Studio still reads it). Not done: `--proto` (answered
with an error), the other buffers (`-b`), `-v monotonic|color|printable` (accepted, no effect), and a device's
ground truth (no emulator image was at hand).
`adb push/pull` (and `ls`) see `/data/data/PKG` = `/data/user/0/PKG` (the app's persistent data folder),
`/sdcard` = `/storage/emulated/0` (the data slot's external storage, kept across launches: `SlotDevice`; per test in
test runs) and `/data/local/tmp` (this
instance's scratch); anything else is refused. `pm clear PKG`, `am force-stop PKG` and `adb install -r` of another
build of the running app are in "A test harness's emulator" below.
Tools with an on-device server work (checked with the Android CLI: `android layout`, `input tap|text|scroll|key`,
`screen capture`): `adb install` (push + `pm install`, or `pm install-create/-write/-commit` as adblib streams it)
takes an APK that only brings an instrumentation (`Packages`; the running app's own APK again is a no-op, any other
app is refused with the reason; with `-g`, on `pm install`, `install-multiple` or the session, the running app's runtime
permissions are granted, as `pm grant` would), `am instrument [-w] [-r] [-e K V] PKG/CLASS [&]` runs an instrumentation that
targets its own package live in this process (`LiveInstrumentation`: its classes in a loader of their own, since such
servers bring their own Kotlin and AndroidX Test; its own package name and assets; sendStatus/finish print as `am
instrument` does; it outlives the adb stream that started it, and its receivers go when it finishes), `am broadcast`
is ordered and prints the result code and data, `adb forward tcp:N localabstract:NAME` (or `tcp:PORT`) reaches an
`android.net.LocalServerSocket` (`LocalSockets`: names on loopback ports, `Os.poll` on the server's descriptor, adb's
connections from the shell uid 2000; a connection's own descriptor, `LocalSocket.getFileDescriptor`, is a duplicate of
the loopback socket's that closes with it, and `Os.poll`, `recvfrom` and `sendto` on it are the host's calls with
Android's flags and errno numbers, `SocketIo`, since a server that bounds each read by a deadline reads that way; it
was null, and agent-device's snapshot helper dropped every connection), and UiAutomation in a running instance reads the windows as in test runs and
injects through the Host's input queue (`touch down|move|up X Y`, `key NAME`) without moving the clock: by
`injectInputEvent`'s public overload and by the hidden one of three arguments (API 31), with a modifier told by either of
its bits, and Num Lock and Caps Lock. An event that cannot be delivered (a second finger, hover, scroll, a mouse button, a code without a name) answers
false and is logged once a reason. A second finger is not sent as `touch second-down` (#1108): that contact stays where it
went down while an injected pinch moves both, so the app would get another gesture and the tool a true. A key that types is
logged by its length (control-commands.md). Not done: `recvfrom` and
`sendto` on any descriptor but a LocalSocket's (ENOTSOCK), a LocalSocket's `SO_PEERCRED` through `Os`, and `Os.poll` once
the peer has shut down only its output: a Mac says `POLLHUP` and drops `POLLOUT`, a device's Unix socket says `POLLIN` with
`POLLOUT` still set. `scripts/adb-check.py`
checks all of it with the test app project's `uiserver` module (CI: `ci-smoke.sh`), and with `--log FILE` what the
injected events left in the instance's log; `-Dapksim.adbTrace=true` logs every service a client opens, with the text of an
`input text` or `input keyevent`. Test APKs that target the app still run with `--instrument`, not over adb: they need
Robolectric's test environment. The server runs in the app's process, so a crash in it ends the app too.
A launch from a set of splits (`apksim app.apks`, translator-and-caches.md "Split APKs") is one package with several
APKs: `pm path` lists the base and each split, and `adb install-multiple` (adb's `pm install-create/-write/-commit`
with several APKs, or `pm install-multiple` of device paths) of the running app answers Success when every APK is the
one it runs (a split for another ABI, which the launch left out, included), and refuses another build, a split it was
not launched with, or another app's splits, with the reason (`Packages.installSplits`; `split-fixture-check.sh`).
Not supported: other apps beside the running one, new splits into a running instance or another build into one that
was launched warm (relaunch with them), an instrumentation with splits, `jdwp`, a separate stderr (it comes with
stdout) and logcat's `--proto`. Bound to loopback, or to the `--control-bind` address (containers). The adb server only discovers emulator ports at its own start, so use `adb connect`, not port 5555, or `--adb emulator`, which tells the server (below).

## A test harness's emulator
A harness written for the Android emulator (a test engine that drives the device over adb, and the scripts round it)
stops the app before each case, clears or reinstalls it between runs, records the screen as a background job of the
shell and reads exit statuses. What it needs, found by running such an engine (its adb calls logged through a shim)
against a Flutter app, and checked by `scripts/adb-harness-check.py APK` on the test app (Mac, by hand):

- **`--adb emulator:N`**: console port N (even) and adb port N + 1, not the first free pair in 5554-5584, for a
  harness that keeps its own port range and serial. The adb server is told as before (`host:emulator`), which is how
  a pair it does not scan gets listed; a server started later does not find one beyond 5585. A fixed pair is tried
  for 3 s (the relaunches below bind what the instance before has just let go).
- **The shell protocol** (`shell,v2`, now in the CNXN features, so adb's client asks for it): stdout in frames, stdin
  frames read (an interactive `adb shell` works; a command's stdin is its `pm install -S`), and the exit status, which
  adb then returns: `adb shell test -e FILE` says whether FILE is there. stderr is not apart. Before, adb's client
  used the plain `shell:` service and every command ended 0 for it; dadb (Maestro) asked for v2 unprompted and got it.
- **Shell commands:** `test`/`[` (files `-e -f -d -s -r -w -x`, strings, whole numbers, `!`), `printf` (`%s %d %c
  %%` and the backslash escapes), `mv [-f]`, `stat -c FORMAT` (`%s %n %Y %X %F`), `kill [-SIG] PID`, `ps -A -o pid=`, and `cmd package
  has-feature NAME`. One trailing `&` runs a `screenrecord` as a job (`AdbShell.Jobs`): `$!` is its id (from 21001:
  no process stands behind it), `/proc/ID` is a directory with a `stat` (the comm and field 22, a start time, are
  what a harness compares to know its own recording) and a `cmdline`, and `kill -2 ID` ends the recording with the
  file complete, as SIGINT does on a device. `kill` of the app's own pid is refused: `am force-stop`.
  Without a window, a FILE named `.mp4` is H.264 (`Mp4Recorder`, the test movies' writer, 30 pictures a second) where
  an encoder opens, which is every Mac: the Motion-JPEG fallback (`MjpegRecorder`, Linux without OpenH264, or any
  other file name) wrote 306 MB for 80 s of a 2560x1600 screen, which a harness then pulls and uploads as evidence;
  the same screen was 31 MB for 97 s as H.264 (a few KB a second while nothing moves). `--bit-rate` is still read and ignored.
- **A helper run once per look** (`LiveInstrumentation.endPools`): the engine tried reads the screen by running its
  helper's instrumentation anew each time, some 540 times in a seven-minute test. The helper leaves a pool of eight
  idle threads at `finish()`, which on a device ends its process; here the process is the app's, the threads stayed,
  and at 4096 (macOS's limit for one process) `pthread_create` failed and every later look did too ("unable to
  create native thread"). A finished instrumentation's pools are now shut down: those whose threads carry its loader
  as context loader and whose thread factory is one of its classes, so a pool that app code made on a test's thread
  is left. This reads `Thread.holder.task` and the worker's pool, hence `--add-opens java.base/java.util.concurrent`
  in the launcher. Not ended: its plain threads and `HandlerThread`s (none seen left by the helpers tried).
  `adb-check.py` runs the `uiserver` module with `-e look once` three times (it failed at the second: `leftover=4`).
- **`am force-stop PKG`** (`Host.stopApp`, the control command `stop-app`): every activity is finished and destroyed
  and the instance stays, with nothing on screen, until one is started (`am start`, `monkey -p`, `restart`). Until
  then `pidof` finds nothing and `dumpsys activity` has no resumed activity; the device answers throughout, and a
  recording runs across it (the engine tried starts its recording before it stops the app). A device kills the
  process; here statics, the Application, its threads, services and alarms stay. A Flutter app's engine goes with
  its activity (seen: the app's listening socket closed at the stop). Of any other package it does nothing (a tool's
  helper has no process here). In a test run it is ignored.
- **`pm clear PKG`** (`Restarts.clearData`): the data cannot go from under a running app, so pm answers `Success`
  and half a second later the instance launches again as an app's own restart does (`-Dapksim.restart` with
  `clear=1;stopped=1`): the new launch empties the app's data folder first (the slot's /sdcard and settings stay, as
  on a device) and starts no activity. The device is away for the time of a launch (2-3 s for the apps tried), the
  ports and the data slot are the same after it, and jobs of the shell end. Refused, with the reason, in a test run,
  a serve or beam session, a replay, a network recording and with `--no-relaunch-on-exit`. In the half second before
  the relaunch the app is stopped (as `am force-stop`), so what asks sees no app, and a start of the app in that time
  (`am start` or `monkey` without data or extras: a test's "clear, then open", two commands a few milliseconds apart)
  is not made on the data that is going: it is answered as a start, the relaunch follows at once without `stopped=1`,
  and the launch that empties the data opens the app (`Restarts.startAfterClear`). Before, such a start opened the app
  on its old data (a test saw the signed-in screen after a clear) and the relaunch then left it stopped.
  `adb-harness-check.py` has both orders. Not done: a start with data or extras in that window runs on the old data.
  The relaunch itself comes between two of adb's commands (`AdbServer.leave`): a test tool sends an install, a
  `dumpsys` and an `am instrument` of its screen-reading helper right behind the start, and one of them cut off
  part-way read to the tool as its helper failing (two cases of a suite that clears first failed on it every time),
  where the next command finding no device is a device restarting, which it waits out. So the relaunch waits for a
  moment with no shell, exec or sync stream being answered (150 ms of quiet at first, any gap after 1.5 s, 5 s at
  most; a stream open for over 2 s, as logcat, is not waited for), closes the adb port and its connections, and
  only then launches. Found with `-Dapksim.adbTrace=true`, which prints every service adb opens.
- **`adb install -r` of another build of the running app** (`Restarts.reinstall`): the APK is copied to
  `installed/PKG/` under the cache root and the instance becomes the launcher again (an exec, the PID stays), on the
  launch's own arguments with the new APK in the old one's place: the launcher, not the JVM's command line, because
  it chooses the caches and JVM options by APK. Data is kept and the app starts stopped. Only a cold launch knows
  its arguments (`APKSIM_LAUNCH_ARGV`, exported by the launcher, a --header's value left out): one that came from a
  standby, or from a URL, answers as before with the reason. `adb uninstall` of the running app is still refused:
  `pm clear` and `install -r` do the same between them.
- **A node's children with an uninterruptible prefetch:** `AccessibilityWindowInfo.getRoot(int)` and
  `AccessibilityNodeInfo.getChild(int, int)` with `FLAG_PREFETCH_UNINTERRUPTIBLE` make the client wait for a list of
  nodes, where the direct window connection (which drops prefetching) answers with the one node: every child came
  back null and a snapshot helper saw one node of the screen. `ShadowSimUiAutomation.ShadowSimInteractionClient`
  takes the flag off the request (`UiAutomatorConformanceTest.aChildFetchedWithAnUninterruptiblePrefetchIsThere`,
  which failed before).

Not done: pipes inside `adb shell` (answered with the reason; pipe on the Mac), `cmd clipboard` (the engine polls it
and takes the failure), `ime` (an engine whose keyboard helper cannot be installed falls back to `input text`, ASCII
only), the helper's session mode over `adb forward` (it falls back to one instrumentation per snapshot), `am start`
with LAUNCHER and DEFAULT of an activity whose filter has no DEFAULT (as a device; the engine then resolves the
activity and starts it by name).

## Code notes
- `AdbServer`, `AdbShell`, `AdbLog`, `UiDump`: the adb device (`--adb PORT`, see "adb device").

`--adb emulator` (issue 879; `EmulatorConsole`): adb's client sends `adb emu CMD` to an emulator's console, not to the
device: `adb_send_emulator_command` takes the console port from an `emulator-N` serial (N; any other serial fails
before connecting) or from the only `emulator-*` line of `adb devices`, connects to localhost:N, writes `auth TOKEN\n`
(from `~/.emulator_console_auth_token`, when it has one), the command and `quit\n`, and prints what follows the
second `OK\r\n` (the banner's and the auth reply's), all checked against a stand-in console with adb 35.0.1. So
`emu` cannot reach an instance added with `adb connect`. `AdbServer.startEmulator` binds the first free pair in
adb's emulator range (console N even, 5554-5584, adb N + 1, loopback only, never `--control-bind`), and sends the adb
server (5037 or `$ANDROID_ADB_SERVER_PORT`) `host:emulator:N+1`, as the emulator does at its start: the server connects
to N + 1 and lists `emulator-N`; a server started later scans 5555-5585 itself. The console speaks the emulator's
words: the authentication banner (or none when the token file is missing or empty: the emulator creates the file,
apksim does not write in the home folder). The file is `$HOME`'s, read at each connection (the launcher passes it as
`-Dapksim.consoleTokenFile`: Java's `user.home` is the passwd entry's, and a warm launch has its standby's
environment). Without a token adb's client sends no `auth` but still skips two OKs, so with the emulator's one-OK
banner `adb emu ping` printed nothing (adb 37.0.1 against the emulator 37.1 banner, read from its `console.cpp`
disassembly: one `OK` when authentication is not required): the no-auth banner is a `no authentication required` line
and OK, then the usual one and OK. Any other failure to read the file (unreadable, a directory, a token on several
lines) refuses every client with a `KO: cannot read ...` line and a log line, as the emulator's console rejects clients
when it cannot read or create the file: it fails closed. The token is compared as bytes (Latin-1 both sides) and as
the whole rest of the `auth` line. `KO: unknown command, try 'help'` before auth and for anything it lacks,
`kill` (`OK: killing emulator, bye bye`, then the control command `quit adb emu kill`, whose words become the exit
line, `[apksim] exit 0: adb emu kill`; refused in a test run), `ping` (`I am alive!`), `avd name|id|path|status` (see "Android Studio's Device Manager"), `help`,
and `status` (apksim's: state, package, top activity, seconds since launch, adb port; the emulator has no such
command, the issue asked for one). A line that looks like an HTTP request ends the session (`Control.looksLikeHttp`: a page's cross-site POST with `kill` as its body, the attack the emulator's token is for, would otherwise work when there is no token file), as do five refused commands before auth; `kill` before the framework is ready logs the exit line and halts at once (Host's loop, which runs `quit`, is not there yet). The launcher always passes its adb server port as `-Dapksim.adbServerPort` (`$ANDROID_ADB_SERVER_PORT`, else 5037): a warm launch has the environment its standby booted with, which may name another port. Loopback only: `--control-bind` does not apply (a note says so). Not done: the emulator's other commands (geo, sms, power, network, sensor,
rotate, screenrecord...; their control commands are `adb shell apksim CMD`), `--adb emulator` with serve or beam
(they choose ports themselves), and a check in CI (`scripts/adb-emu-check.py`, Mac, by hand: listed, shell, ping, avd,
status, an unknown command, a wrong token on a raw socket, kill and the exit line, gone from `adb devices`; then under
an isolated `$HOME`: `emu ping` with no token file, an unreadable one refusing `kill`, an empty one).

## Android Studio's Device Manager (`apksim avd`)
Issue 878: an AVD that Studio's Device Manager lists, whose Start runs apksim and whose Stop ends it. `scripts/avd.sh`
(the launcher's `avd` and `emulator` words, both before the pin's hand-off; the final launch goes through the
launcher again, which applies the pin).

**The hook.** Studio's `EmulatorCommandBuilder` (its constructor) reads the AVD's `user-settings.ini` key
`emulatorBinary` and runs `sdkEmulator.resolveSibling(value).normalize()` in place of the SDK's emulator; an absolute
value is used as written (decompiled from Android Studio 2026.2.2's `plugins/android/lib/android.jar`). `avd install`
writes that key, naming a shim script in the AVD's own folder (`environments/apksim-emulator`, which `exec`s `LAUNCHER emulator
"$@"`; LAUNCHER is the path the launcher was run as, Homebrew's `bin/apksim`, as `beam install` does). So nothing in
the SDK, Studio or its settings is written, every other AVD still runs the emulator, SDK updates replace nothing of
apksim's, and deleting the AVD removes everything. Rejected: replacing `sdk/emulator/emulator` (breaks its code
signature seal, overwritten by updates, every AVD then depends on apksim), a second SDK (one per IDE: it would take
over builds), `studio.emu.params` (adds arguments only, to every AVD) and `config.ini`'s `commandLineOptions` (behind a
Studio flag, cannot change the binary). Studio still needs an SDK emulator package of 35.6.11 or later (it runs the
real `emulator-check`); `install` and `status` read `$SDK/emulator/package.xml` and warn.

**The files**, in `$ANDROID_AVD_HOME`, else `$ANDROID_USER_HOME/avd`, else `~/.android/avd` (sdklib's order):
`NAME.ini` (`path=` the physical folder, written once with no trailing slash; `path.rel` only under the user's Android
folder, and sdklib reads it only when `path=` is no folder, so a symlinked home does not matter; `target=android-37`)
and `NAME.avd/` with `config.ini` (`image.sysdir.1` an existing folder outside the SDK, `environments/apksim-image/`
with a README, so sdklib's status is OK with no system image; arm64; `hw.lcd.*` from the device's pixels; no
`hw.device.name`, which would make sdklib look the device up, call it missing and rewrite `config.ini` at each
listing), `user-settings.ini`, `apksim-app-data` (below), and in `environments/` the shim, the image folder and
`apksim-avd.conf`, apksim's marker (`apksim.avd=1`, `apk`, `device`, `config`, `launcher`, `version`), a file Studio's
Edit wizard does not write. `environments/` because Studio's Wipe Data (`AvdManagerConnection.wipeUserData`) deletes
every entry of the folder but sdklib's `isFoundationalAvdFile` names (`config.ini`, `user-settings.ini`, `sdcard.img`,
`userdata.img`, `boot.prop`, `environment.ini`, `environments`): anywhere else it took the shim and the marker, and
the AVD could neither start nor be uninstalled. An AVD is apksim's only when `NAME.ini`'s folder holds that marker:
`install` refuses another AVD's name, `uninstall` refuses another AVD. `install` writes each file through a `.tmp`
and `NAME.ini` last, so an interrupted one leaves no AVD that Studio lists and apksim disowns; `--device` must be a
name `Device.java` or `Fold.java` knows (`scripts/check-avd.sh` compares the lists) or a size, since the launcher's
own error would not reach Studio as a `FATAL` line.

**Start.** Studio runs `shim [-netdelay X -netspeed Y] [boot flags] -avd NAME [-qt-hide-window -grpc-use-token
-idle-grpc-timeout 300]` with `ANDROID_AVD_HOME` and `ANDROID_HOME` set. `apksim emulator` (bash builtins) takes
`-avd NAME`/`@NAME`, drops the emulator's options it has no use for (a `WARNING | apksim ignores -x` line for
unknown ones), maps `-no-window` to `--headless` and `-wipe-data` to `--fresh`, answers `-version`, `-accel-check`
and `-list-avds` itself, and prints `FATAL | reason` on stdout (Studio shows those in a balloon) for a missing marker
or APK. It writes its pid, with no newline, to `NAME.avd/hardware-qemu.ini.lock` (sdklib's `AvdManager.getPid` reads it
with a `\0` delimiter, so a newline would make it 0); the sandboxed JVM cannot write there. One instance per AVD: a
start that finds that pid alive and this AVD's prints `FATAL | NAME is already running`, and the look and the write are
one step (under a `flock` on `apksim-start.lock`, which the kernel drops with its process; `uninstall` takes it too), else the second of two starts would take the first one's place in the
lock file and `uninstall` could remove a running AVD. **Wipe Data:** Studio
does not pass `-wipe-data`; it deletes the folder's other entries, `apksim-app-data` among them (`install` writes it
for a new AVD, a repair leaves it missing). A start that finds it gone writes a new id into it, and every start passes the id on as `--avd-wipe ID`.
`Host.usePersistentDataDir` erases the data slot when the id is not the one recorded for it
(`work/cache/avd-wipes/PKG/NAME@SLOT`), and records it once that is done: so the data goes once per wipe, and a start
that fails earlier (no APK, a bad `--config`) leaves the wipe to the next one. `install` writes `kept` for an id: a
new AVD has the app's data as it is, and two AVDs of one app share its data slot. Then `exec LAUNCHER --avd
NAME --avd-path PATH --device D [--config C] APK`: the launcher, then the JVM or a warm launch's `apksim-client`, each
`exec`, so the pid Studio started stays the instance's. `--avd` sets `-Dapksim.avdName`/`avdPath` (both on the
warm-launch allow-list) and implies `--adb emulator`.

**Running.** Studio's start waits for ddmlib to see `emulator-N` online with that AVD name (console `avd name`) and
`dev.bootcomplete`. The Device Manager (`LocalEmulatorProvisionerPlugin.claim`) connects to console N, authenticates
with the token file, asks `avd path` and looks the AVD up by `Path.equals` with its data folder, so `EmulatorConsole`
answers `avd path` with `--avd-path` exactly as `NAME.ini` has it (`KO` for an instance that is no AVD), and `avd
id` with the name. `AdbShell`'s `getprop` adds `ro.boot.qemu.avd_name` and `ro.kernel.qemu.avd_name`, `ro.kernel.qemu=1`
(sdklib's `DeviceProperties.isVirtual`; without it the Device Manager says "Physical" while it runs) and
`ro.hardware=ranchu` (its `EmulatorType.GOLDFISH`: `StreamingToolWindowManager` mirrors every other device, and opened
a Running Devices tab with "Failed to initialize the device agent"; a local emulator with no gRPC entry it leaves
alone). Only adb shell shows these, not the app's own `Build` or property reads, and `am start` ignores
`--splashscreen-show-icon`, which Studio's Run sends. No `pid_N.ini` discovery file: Studio rejects one without a gRPC
port, and one with a port would bring gRPC calls.

**Stop.** Studio sends `kill` on the console it claimed (`OK: killing emulator, bye bye`, the `[apksim] exit 0: adb
emu kill` line); when that fails it ends the pid in the lock file (SIGTERM: a cold JVM runs its shutdown hooks; a
warm launch's client takes it and the instance ends with exit 130). The lock file stays (the shim has `exec`ed, and
the sandboxed JVM cannot remove it): Studio's `reloadAvd` and the next start treat a dead pid as stale, as for the
emulator's own lock after a crash. `avd status`, `list` and `uninstall` call the AVD running only when the pid is
alive and its command line names this AVD, so a pid the system has handed to another process (another apksim
instance included) blocks neither `uninstall` nor a start. `install` and `uninstall` refuse a folder that another
`NAME.ini` names too (by `path=` or `path.rel=`), and `uninstall` a `NAME.ini` with no `path=`.

**Measured** (`scripts/avd-check.py`, Android Studio 2026.2.2 with SDK emulator 37.1.11, on clones in a scratch HOME,
with a private adb server): sdklib's `AvdManager.getAllAvds()` gives the AVD status OK, API 37 and the shim as
`emulatorBinary`, and leaves `config.ini` alone; `EmulatorCommandBuilder.build()` runs the shim for the tool window,
quick boot, cold boot and a snapshot; each of those command lines boots `emulator-N` (cold and warm), adblib's
`EmulatorConsole` authenticates and gets back an `avd path` equal to the AVD's data folder, `getPid` reads the
started pid, and `adb emu kill` and `ProcessHandle.destroy` each end it; Wipe Data done as `wipeUserData` does it
(the probe's `wipe`, with sdklib's own `isFoundationalAvdFile` and `updateUserSettings`) leaves the AVD OK and the next
start boots. `scripts/check-avd.sh` (CI quick check, no Studio, SDK or JVM: a stand-in launcher) covers `avd.sh`
itself: the files, the refusals, the failed write, Studio's flag sets to launcher arguments, the FATAL lines, Wipe
Data and uninstall's pid check. By hand, in a running Studio 2026.2.2: the Device Manager lists the AVD, a click on Start opens the app's window in
front of Studio (`applyWindowMode` also calls `orderFrontRegardless`: macOS may refuse the activation, and the window
then came up behind Studio's) and the row shows Virtual, running, with Stop; a click on Stop ends the instance (`exit 0:
adb emu kill`). Not done: the Running Devices window (needs the
emulator's gRPC `EmulatorController`; the instance shows in apksim's window), Run of another build than the
registered APK (refused as for any instance; relaunch-on-install is a follow-up), a Wipe Data click (its code is run,
not its button), cold boot and snapshots (no effect on app data), `-netspeed`/`-netdelay`/`-port`, `apksim os` or several APKs per AVD, and whether Studio's
Edit wizard keeps `emulatorBinary` (`avd status` says when it is gone; `install` again repairs).

## Maestro
Maestro CLI 2.2.0 uses dadb, which requests `shell,v2,raw:` even without shell_v2 in CNXN. AdbServer frames
stdout and exit status for one command (and now stdin; the feature is advertised: "A test harness's emulator").
`Packages` also accepts Maestro's companion APK. Only its test APK can target it. LiveInstrumentation searches
both DEX sets in one isolated loader and hides the host RobolectricTestRunner so AndroidJUnit4 picks the Android
runner. ShadowSimPackageManager supplies the instrumentation info AndroidJUnitRunner reads at startup.

The CLI forwards the same TCP port on host and device. Both live on the Mac, so a direct forward would connect
back to the CLI in a loop. MaestroDriver adapts the translated grpcServer method in the tool's loader to bind
Netty on an ephemeral loopback port and records the started server. AdbServer routes the requested device port
there. Uninstall shuts down gRPC and interrupts the waiting test thread so a later run can start a new driver.
Check with `maestro --device localhost:PORT test scripts/maestro-check.yaml` against the headless Compose app.
The flow goes Home → Trips → Home and checks Trip note appears and disappears. No process reset or pm clear on a plain --adb connection.

`apksim maestro APP.apk FLOW.yaml` runs `scripts/maestro.py` with the active Python (grpcio). It keeps the
CLI's adb transport and unary gRPC calls on loopback across changes of worker. The worker is a headless cold JVM
(standbys off so its PID and scratch are known), on an auto adb port under a temporary APKSIM_HOME. The script
forwards adb shell and sync streams through the local adb server, intercepting the target's force-stop, kill and
pm clear. Stop waits for exit before deleting anything. Clear removes only this package's data, leaving Settings
and public files. The package queries and sync RECV of the APK that Maestro issues before launching work while
stopped. The next launch installs the driver's pair again from the CLI jar. InstallState applies the saved
`pm grant` and `pm revoke` choices for requested runtime permissions before onCreate (`apksim.maestroPermissions`).
**Typing** (issue 1129): `inputText` and `eraseText` inject a key press per character through UiAutomation, 2.2.0 by
`UiDevice.pressKeyCode`, 2.13.0 by reflection on the three-argument `injectInputEvent`, whose answer it ignores. Upper
case is the letter with META_SHIFT_ON, `!` and its like the key with META_SHIFT_LEFT_ON alone, `+` is NUMPAD_ADD.
`pressKey` is `adb shell input keyevent CODE`. Neither version types other than ASCII here: 2.2.0 refuses it, 2.13.0
switches to an input method of its own with `ime`, which `AdbShell` does not have. Check with `scripts/maestro-text.yaml`
(`apksim maestro --client DIR/lib/maestro-client.jar`, that version's `maestro` first on PATH).
Check with `./apksim maestro testapks/composeapp/app/build/outputs/apk/debug/app-debug.apk scripts/maestro-lifecycle.yaml`:
rename a SQLite row, stop and launch (new PID, rename kept), clear and launch (original name again).
A grant made through an in-app dialog is not recorded by this path. The temporary listeners are loopback-only
and unauthenticated, like the worker's adb port. This local check needs Maestro 2.2.0. `maestro-text.yaml` and `maestro-lifecycle.yaml` also passed with
2.13.0 on a Mac, as did typing into a React Native `TextInput` (an open-source app) with both; no other version was run. The proxy handles the services this client uses, not arbitrary adb clients.

The temporary APKSIM_HOME has no startup cache, so the launcher passes its own state folder (`--startup-cache`, only
when the cache there fits this install) and the script links `app.aot` and its two stamps. With no cache that fits, the
starts go without: `APKSIM_NO_TRAIN=1` keeps an installed Mac release from training one in the folder that the end of the
run deletes. (Not `APKSIM_NOCACHE`, which also leaves the sandbox off.) Translated classes are not shared: each run
translates the app again.
In the Linux image, `docs/linux-docker.md` "Maestro in Docker" has what to add; the script names every missing thing at once.

**Maestro 2.14 and Flutter** (December 2026, a Flutter app with Maestro identifiers, 2.14.0 on a Mac, by `maestro --device localhost:PORT test`
against an instance started with `--adb PORT`, and by `apksim maestro`). Three things stood in the way:
- *The driver's server.* 2.14's `grpcServer` makes its builder with `NettyServerBuilder.forAddress(new InetSocketAddress(any, port))`, no longer
  `forPort(port)`: `MaestroDriver.adapt` threw "Unsupported Maestro driver" in the instrumentation's thread, which ended the instance (exit 10) and left the CLI with
  an EOFException. It replaces that address too. `scripts/check-maestro-driver.sh` (`MaestroDriverCheck`, quick checks: both shapes on a made-up class, and one with neither still refused).
- *A screen that says what it shows only while accessibility is on.* On a device UiAutomation's connection turns accessibility on, so a Flutter app has built its
  semantics tree long before a tool asks. In a running instance nothing did (`Uia.connect` is the test runs' engine), and the FlutterView's node was a null child of its parent ("Null child 0/1" in
  Maestro's log): every `assertVisible` failed on an empty screen. `ShadowSimUiAutomation.getRootInActiveWindow` and `getWindows` now ask `LateTrees` first, as `uiautomator dump` does, and wait
  for the first tree (3 s at most) when the caller is not the main thread. Not in a test run (`--instrument`): there `LateTrees` stays out, so UiAutomator in a test APK still sees a Flutter screen as one empty view.
- *`takeScreenshot`.* 2.14's driver takes it with `UiAutomation.takeScreenshot()` in a gRPC thread. Robolectric's asks for the started activities there
  ("Querying activity state off main thread is not allowed"), and draws views, which leaves out a surface's pictures. In a running instance it is `shot --display` now, as `screencap`.
  `adb-check.py` `late_tree`: the test app's `apksim://own-nodes?bars=late` read through the `uiserver` module's UiAutomation, and its new `screenshot` request.

`apksim maestro --launch=OPTION` (`maestro.py`, repeatable, one word each) adds an option to every start of the app: without it a run could not be offline (`--no-network`) or a tablet. The words the run sets
itself (`--adb`, `--headless`, ...) are refused. Not done: the flow's 9 steps took ~40 s on the Flutter app, most of it Maestro's own waits; `maestro.py` still names 2.2.0 as the version it needs.
