# Instrumentation tests (`--instrument`), UiAutomator, bundles and movies

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Instrumentation tests (androidTest APKs)
`./apksim --instrument app-debug-androidTest.apk [-e KEY VALUE]... app-debug.apk` runs a test APK against the app as
`am instrument -w -r` would and prints its raw output (INSTRUMENTATION_STATUS blocks, exit 1 on any failure). As on a
device, the test APK's classes join the app's in one process: `AppClasses.installTest` serves them from `apksim:/test/`
after the app's (their class cache hints are `<package>.test.classes`). `Instrument` reads `<instrumentation>` from the
test manifest, finds the test classes (library packages are not searched), and runs each under `SimRunner`
(`@RunWith(AndroidJUnit4)` is pointed there by `android.junit.runner`). Tests run the Robolectric way, not the device
way: the test body on the main thread, Espresso/ActivityScenario through Robolectric's in-process `LocalUiController`
and `LocalActivityInvoker`, a simulated clock that jumps over idle time, and no window or Host loop. The
instrumentation class itself (AndroidJUnitRunner or a subclass) is not run, except its `newApplication`: when it is
not plain AndroidJUnitRunner, `RunnerApplication` first runs a probe test (with a plain Application, so the app's
onCreate does not run) that creates the runner and calls its newApplication with the manifest's class; the
Instrumentation shadow records the class it hands on to Instrumentation.newApplication and stops there, and every test
then gets that Application (`SimTestEnvironment` sets `Config.application`; Robolectric's global config is fixed
before the probe). If the runner's newApplication fails with the probe's context, the manifest's is kept, with a
line in the log; `--jvm -Dapksim.runnerApplication=false` skips the probe. The test app's `HarnessRunner` swaps in
`HarnessTestApplication` (`RunnerApplicationTest`). The runner's onCreate runs too, once a process at the first
test's setup (`TestRunnerSetup`): up to its `super.onCreate(arguments)`, which the translator sends to
`TestRunnerSetup.superOnCreate` so it keeps the arguments the runner passes on instead of starting a run. The
listeners those arguments name (`listener`, which a report library's runner adds to) and any `-e listener` hear the
run through `TestRunnerSetup.LISTENERS`, as AndroidJUnitRunner registers them; they join at the first test, which
they hear started (tests ignored before it are replayed to them), and the arguments the runner passed on are the run's
from then on. Only a runner's own onCreate runs (AndroidJUnitRunner's would start a run), after `Instrumentation.init`
with the test APK's and the target's contexts. A listener that throws stops hearing the run and the run fails (exit
status), as JUnit drops a failing listener. A suite whose every test is ignored reaches no test setup, so its runner
and listeners are not set up. Robolectric resets its providers before JUnit reports a test's end, so the Test Storage provider
(`SimTestStorage`: test_outputfiles, test_runfiles, internal_use and testargs, files under `--test-outputs DIR`,
default `cache/test-outputs` in the state folder) is registered again before each listener call. The test app's
`HarnessRunner` adds `RecordingListener` (`RunnerListenersTest`).
`-e class a.B#m,a.C`, `notClass`, `package`, `notPackage`, `log true` (list only) work (`Class#method` also selects every parameter of a Parameterized `method[...]`, as androidx's MethodFilter strips the suffix; `Class#method[A]` stays exact; in `class`/`notClass`, `\,` is
a comma inside a name and `\\` a backslash, for Parameterized's `test[0: x, y]`: an apksim extension, which
`instrument.py` writes when it names tests; any other backslash is literal), and every `-e` reaches
`InstrumentationRegistry.getArguments()`; `--device tablet` is 2560x1600 at density 2, the emulator's Nexus 10.
Each test gets a fresh Application and data folder (the app's persistent data is not used), but app statics carry over
within a process. `scripts/instrument.py APP TEST [--isolate] [-j N|auto] [--shards N|auto [--timings XML] [--shard I]]
[--xml FILE] [--record-deps FILE | --affected-by FILE --changed PATH...|--diff REV] [--test-timeout SEC]
[--order interleave|longest-first|suite] [--exit-marks] [--reap-early SEC] [--run-ignored] [-- APKSIM_OPTS]` runs a
suite and writes JUnit XML (with each test's time, from when its output arrived); `--isolate` gives every test its own
process, as the AndroidX Test Orchestrator with `clearPackageData` does, except that a test `@Ignore`'d on its method or
class is reported ignored without one (its listing passes `-e apksimListIgnored true`, which makes `Instrument`'s `-e log
true` listing report such tests ignored rather than passed; an assumption's skip still needs its process;
`--run-ignored` gives them one, as the Orchestrator does; the app's runner listeners hear of them neither way, as a
process whose every test is ignored sets none up; issue 205); `--shards N` splits the suite over N processes
at once with AndroidJUnitRunner's `-e numShards N -e shardIndex I`, which `Instrument` takes as a device's runner does
(a test's shard is `abs(description.hashCode() % N)`, AndroidJUnitRunner's `abs(hash) % N` except for a hash of
`Integer.MIN_VALUE`, which matched no shard there; an empty shard is a run of no tests); with `--timings XML` (an
earlier run's JUnit XML) the shards are balanced by measured time instead, longest first, each named with `-e class`,
and `--shard I` runs only one of them (a CI matrix); with `--isolate` the tests' start order is `--order` (default
`interleave`: the longest and shortest remaining alternate, so a machine's heaviest tests do not all start together and
push one another past a `Timeout`; `longest-first` was the old order; docs/affected-tests.md). `--exit-marks`
(`-Dapksim.exitMarks=true`) prints under each isolated test where its process's exit went (`exit marks`: profile,
class cache, scratch removal, the non-daemon threads left; `halt marks` from `Standby.halt`: net flush, next standby,
cache sweep; after them a test run leaves with `_exit`, `Standby.leave`, not through the JVM's exit, which slept up to
0.4 s: perf-plan.md "Test processes, 2026-12-20"; `--jvm -Dapksim.quickExit=false` for the JVM's, set by the launcher,
just before it starts the JVM, for options that print or write as the JVM ends wherever they came from (`--jvm`, `--debug`, `JAVA_TOOL_OPTIONS`), `ApkAot`'s
recording runs included; `TestPool.endUnused` leaves the same way; `leaving with ...` names the exit taken, checked
by `scripts/exit-check.py`), and makes apksim print `APKSIM_EXIT: STATUS` right after `INSTRUMENTATION_CODE`; `--isolate --reap-early
SEC` takes that line as the process's end, frees its `-j` slot and finishes the teardown in the background, killing the
process group after SEC s; `--isolate --group-size N [--group-seconds T] [--isolate-classes REGEX] [--retry-isolated N]`
runs up to N tests of a class per process (a group also ends at T s of `--timings` time), keeps classes matching REGEX on a
process per test, runs a test that failed in a shared process again alone (last attempt wins, `apksim.retried` in the XML),
always gives a group's never-started tests a process each, and every entry gets its process's CPU seconds
(`apksim.cpu_seconds`, from `os.wait4`; docs/parallel.md "Groups"; `instrument-check.py`'s `group*` scenarios) and its peak
resident memory (`apksim.peak_rss_mb`) (reap-early is off by default; everything a test leaves, bundles, recordings, outputs, listeners, is
written before it; only the class cache save, scratch removal and cache sweep come after). `--isolate` keeps `--prewarm`
(2 x `-j`, or N) processes booted ahead (`TestPool`, launcher `--pooled`: boots the sandbox through a probe with no runner, then reads its test's
`-e` pairs on stdin), one test each as before; `--prewarm off` starts each cold (docs/test-pool.md).
`--workers N` (`scripts/workers.py`, which instrument.py passes itself to: it runs as `__main__`; launcher
`--test-worker`, `TestWorker`; docs/workers.md) keeps N processes up, each handed the next unit (a class or a slice of
one) when it finishes one. stdin holds frames (`UNIT <nonce> <number> <length>` and `KEY NUL VALUE NUL` pairs), stdout gets
`APKSIM_UNIT: <nonce> <number> <CPU ms at its start> <CPU ms at its end>` after each unit. One JUnit run spans the process: `TestWorker.Queue` is a Runner whose
children are the units, so the run's listeners, the runner's onCreate and newApplication, `SystemLimits.runEnded` and the coverage
dump happen once a process, and `Description` grows as units come. `RawListener.expect` makes numtests/current count per
unit, so instrument.py's `incomplete()` reads a unit's output as it reads a process's. The first process lists the suite (`log true`
in a frame, never as a property: `Bundles.ON` and `TestRecorder` read that property once) after its warm-up, since making
runners parses annotations, which must not happen before the sandbox is set up (see `isTestClass`). `--recycle-tests`
and `--recycle-seconds` are instrument.py's doing: it closes a process's stdin and gives its worker the next one, booted
ahead. For accounting.py a process's turn in its worker's slot (`Worker.turn`, `leave`) runs
from its first unit to its exit or its retirement, the listing a turn of its own; `Worker.end` reaps through `core.wait_cpu` and closes
the pipes at once (a recycling run goes through hundreds of processes), and `Run.started` holds only processes not ended yet.
`--replay-worker XML CLASS#METHOD` runs a test after the tests its process ran before it. `workers.plan` cuts the
suite for `--shards N --shard I` by N only (never by `--workers`, which may differ between machines: tests then fell out of every
share) and cuts the share again for the workers here. Listed `initializationError`s are kept (`workers.check` sets
`keep_class_errors`): the listing and the units use the same runners (`ErrorReportingRunner`), so each fails as in one process.
Where processes run tests at once (`--isolate` with `-j` over 1, `--shards`, `--workers` over 1), `--prepare on` (the default) fills the
APKs' caches once first with apksim's `--prepare`: in the listing process with `--isolate`, else in one of its own; with
`--workers` in the first worker (`--test-worker --prepare`: `Prepare.beside` from its start, `Prepare.await` before its
listing's end line, and `Bundles.repro` leaves the option out: with it the launch would run nothing). For accounting.py a fill is a listing turn, so it comes before the tests and is in the floor
(docs/parallel.md "A machine's first run", translator-and-caches.md `Prepare`; `instrument-check.py`'s `prepare-*`).
`-j auto`, `--shards auto` and `--workers auto` (`size_run`, before `workers.check` and `prepares` read the numbers) take their numbers from `scripts/capacity.py`: `machine()` (affinity, cgroup v2
and v1 limits up to the visible root, sysctl's core kinds and `kern.memorystatus_level`; all through injectable paths),
`shards()` and `jobs()` (the constants at the top are measured: docs/parallel.md "Sized to the machine"), each returning
the reason that is printed. Without `-j` it is `default_jobs()`, `min(4, cores // 3)` of the host, as before: `auto` as the default was
tried and taken back, since only a 12-core Mac was measured. With a container launcher in `--apksim`
`tests_machine` asks the engine instead (`engine_machine`: `docker info`). `APKSIM_JOBS=N|auto` is one budget of processes for every instrument.py whose state folder (or
`APKSIM_JOBS_DIR`) is the same: `apksim()` runs `run_apksim()` on a slot of `GATES[0]`, so every process goes through
that one place, and `Pool._start` boots ahead only on `try_take(spare=1)`, holding a place in `GATES[1]` (`jobs/pool`) until
the hand-over (`slots_ahead`, which `workers.Run.top_up` uses too). With `--workers` the slot is the worker's, not the process's (`Run.hold`, `let_go`): taken before
it takes a unit, so that no unit waits with it, kept over its processes, and given up when the queue is empty; `take(wanted=)` ends a wait whose queue has been
emptied (`wanted` runs under the gate's lock and takes none, as `top_up` calls the gate under `Run.lock`). `ACCOUNT.waited` gets every wait: `accounting.py`
counts it apart from busy and idle, as work in hand for the tail, and takes it out of the floor. `capacity.Gate` is the interface: `take(slots, memory)` waits first come first served, `try_take` never
waits nor passes a waiter, `Slot.release()`; weights may be fractions; with a folder it works over processes: each held
slot and each waiting run is a `claim-N` file its owner keeps `flock`ed, its weight or ticket in it, all read and
written under the `lock` file, so a killed owner's claim is free at once and no PID is read. A waiter touches its
claim at each look; one not touched for 5 s (`ASLEEP`: a suspended run) is passed, and keeps its ticket (not one stopped while it
holds `lock`, 0.1 ms of every look). `budget()` and
`pool_gate()` size from the memory in all, never what is free, or runs started one after another would get different Ns
and the smallest, first in line, would hold up the rest. A blocking `flock` as the queue
was tried first: on macOS a process that releases and asks again often passes those already waiting (one ran four times
in a row past five waiters), hence the tickets; the price is that the first in line looks every 50 ms (~1% of a core).
Never `take()` while holding a slot. `scripts/capacity-check.py` (CI) checks all of it without a JVM, and
`instrument-check.py`'s `auto-*` and `jobs-*` scenarios its use.

Remembered times (`scripts/suitetimes.py`; docs/parallel.md "Remembered times"): `remember()` adds a run's times to
`STATE/timings/TESTPACKAGE-HASH.times.json` just before `what_bounded`, and `recalled()` gives them to `workers.plan`
once the suite is listed, as `--timings` would (`--isolate` was tried too: no gain). It returns nothing with
`--shards N --shard I` (each machine's record differs), with any `--timings XML` (one without times pins the plan too), and below
`KNOWN_SHARE` of the tests (with few known, the median that stands for the rest cut units of a hundred tests). `remember()`
returns whether `recalled()` would then plan the same run, so that the block at the end promises it only where it is so.
`size_run` does not use them: it runs before the listing, and a record of ten tests would size the whole suite. "alone"
figures are the test's own seconds (`PHASES`, or the report's for a plain process that ran one test), and `ALONE_SECONDS`
is added where a process of its own is planned. Runs with probes or movies do not update the record.
`flake-hunt.py` passes `--timings off` and `throughput.py` sets `APKSIM_TIMINGS=off` for each run. The package names come from
`subsystem-audit.py`'s manifest reader (5-13 ms for both APKs). `instrument-check.py remembered` checks all of it.

Several suites (`scripts/suites.py`; docs/parallel.md "Several suites in one run"): `instrument.py --suites FILE` hands
over to `suites.main` before its own parsing. Each line is parsed and checked with instrument.py's own `options()` and
`check_options()` (`auto` stood in for by 2), the options after `--` against `launch-options.tsv` (shipped beside it for
that). The suites run as child `instrument.py`s with `APKSIM_JOBS=N` and `APKSIM_JOBS_DIR` set to one folder, so the
existing `capacity.Gate` is the shared budget, and `--suite-report FILE` (hidden) makes each leave its counts, failed
tests, units and `Account.figures()` there instead of printing what bounded it; `Account.absorb` adds them up. The merged
XML is put together as text (a failure's message may hold what a parser refuses), with bundle and recording paths made
relative to the merged file. `prepare_reports` checks generated names and clears stale XML before starting children.
Remembered times can order suites but may be partial, so only explicit timings can limit their width. `suites-check.py` checks it against instrument-check.py's stand-in.

`scripts/flake-hunt.py` reruns chosen tests under shuffled order (`-e apksimOrder`), isolation, CPU load and
`--realtime-clock`, and reduces order-dependent failures to their culprits by ddmin (docs/flake-hunt.md). `--record-deps FILE` records which of the app's and tests'
classes each test runs code of (`-Dapksim.deps=true`: the translator adds a probe to every method of the app's
packages, `dex/Probes`, and Instrument's `DepsListener` reports each test's classes on stdout), and `--affected-by FILE
--changed PATH...|--diff REV` runs only the tests that reached a class compiled from a changed `.kt`/`.java` file (by
DEX source file, package and Kotlin's SMAP), and the whole suite for any other change (docs/affected-tests.md). Test
runs stop the JIT at C1 (the launcher adds `-XX:TieredStopAtLevel=1` for `--instrument`, before `--jvm` options): ~40% less CPU at the same
wall time on a large app's suites, and no cliff when more processes run than there are cores (docs/parallel.md). Without it, a process that ends before every test has a result (a native crash or abort, or
the Timeout watchdog below) does not end the run: the test that was running is reported failed with the exit status
and the stderr tail (with none running, a failed "(run)" entry is, so the run still fails), the suite is listed (`-e log true`, the run's own `-e` arguments, only once a process has died),
and the tests with no result run in a new process, as `-e class` (whole classes where none of their tests ran, else
Class#method, chunked under Linux's 128 KB argument limit) with the other `-e` arguments kept. No test runs twice; a
new process that adds no result (a crash at startup) ends the run, the rest reported failed as not run.
`--test-timeout SEC` (default 900, 0 for none) handles a hang the same way: a process that goes SEC s without a test
starting or ending (stuck in teardown, or out of the watchdog's sight) gets a SIGQUIT (the JVM's thread dump: the
stacks of the threads in JUnit code go in the failure) and then SIGKILL to its process group (each process gets a
session of its own, so instrument.py forwards Ctrl-C/SIGTERM itself: a process starts and is noted for that under one
lock, and none starts once a stop has begun), and with `--apksim "docker|podman run ..."` a `docker rm -f` (by a
`--cidfile` instrument.py adds: SIGKILL to the client leaves the container running; the ID is read before the client is
killed and the client killed before `rm -f`, and a client that dies of any signal has its container removed too; each
process gets a cidfile of its own, as docker refuses one that exists, so a `--cidfile` in `--apksim` is taken out and
gets the ID of the last container to end); the test
fails "timed out after SEC s" with the dump's JUnit threads first (each whole from its header down, cut at the
bottom), then the stderr tail, which starts at a stack's header rather than inside it; a stack at the end of stderr
need not be where the process is stuck (issue 115's was CloseGuard reporting, at a GC, a descriptor a listener's
executeShellCommand returned and never closed), and with `--bundles` gets process.txt. Test runs launch cold, so
the process is the JVM itself (the launcher execs it), never a standby's client.
`ProcessDeathTest` checks it with `-e crashOnPurpose true` (otherwise its two crashing tests are skipped): one halts
the process, one ignores interrupts past its timeout, and the tests after each still pass; with `-e hangOnPurpose
true` one more hangs with nothing to end it but `--test-timeout`. `instrument-check.py` covers both against a stand-in
(hangs one process, sharded, isolated, through a stand-in docker, and Ctrl-C, also while a process starts).
**What bounded a run** (`scripts/accounting.py`, docs/parallel.md "What bounded a run"): `instrument.py` tells its
`ACCOUNT` about each process started (`spawn`), each turn in a slot (`apksim()`, or `Worker.leave` in workers.py, with the tests' start and end marks it
already had) and each reap (`wait_cpu`, the one place that waits for a process, the pool's leftovers and
`--reap-early`'s killed ones too, so none is counted twice or missed; one the watchdog's `send_signal` reaped first counts
as `uncounted`). On a Mac `peek` reads the peak footprint of a process that has ended and not been reaped yet (`waitid` with
`WNOWAIT`, then `proc_pid_rusage`): `ru_maxrss` alone understates it under memory pressure, 701 against 915 MB for one
shard of the test app. The machine's counters (`host_statistics`; `/proc/stat`, `/proc/vmstat`, or the files of the cgroup
that sets the quota or the memory limit) are read at each process's end, 2 µs on a Mac, which also gives the middle of the run
without the listing and the tail. `limit()` names the limit and returns None when unsure; its thresholds are constants or
beside their use. An error in a hook or in the report is one warning at the end instead of the block, never a failed run
(`accounting.observes`). The account keeps a small record per process, on the `Popen` and in its own list, never the
`Popen`: that would hold its two pipes open until the end, and a Mac's usual limit of 256 files is then reached at about 126
isolated tests. `/proc/stat` is summed over the CPUs in the affinity mask only. New code that waits for a test process must go
through `wait_cpu`. Checked by `instrument-check.py`: every scenario (processes counted once, no figures for docker's
client, `exec-docker`), `descriptors` (100 processes with at most 128 files open), `account`, `account-reap` (the CPU burnt against the CPU reported) and `limits` (made-up runs, and a container's
files read on any system).
**Failure bundles** (`--bundles DIR`, also `instrument.py --bundles DIR`; `Bundles`, docs/plan.md phase 5): each
failing test leaves `DIR/<class>/<method>-<8 hex of SHA-256("class#method")>/` with `failure.txt` (stack, settings,
which capture point wrote it, how long each part took), `screen.png` (every window, drawn as UiAutomation's screenshot
is), `windows.txt` (every window, those accessibility leaves out marked `covered`), `nodes.txt` (as the `nodes`
command: what UiAutomator could reach), `logcat.txt` (that test's lines only: `AdbLog` is installed
for the run), `threads.txt`, `looper.txt` (the main queue and androidx.test's activity stages) and `repro.sh` (the
launch narrowed to `-e class` that test, from `-Dapksim.argv`). Where it captures matters: listeners hear of a
failure after `@After` and rules have closed the activity, so `SimRunner`'s helper runner wraps `methodInvoker`
(the body), the handler Espresso has at the start of each body is wrapped through its holder (`Espresso.BASE
.failureHolder()`: the wrapper captures, then hands the failure to that handler, so a test's own still decides; a
scenario closed by `use {}` is gone by the time the exception leaves the body; a test that catches an Espresso failure
and passes loses its bundle), the listener takes the rest (@Before/@After/rule failures, classes with their own
`@RunWith`; with `--bundles-on all` it rewrites a body's "passed" bundle when teardown then fails), and
`FailOnTimeout`'s watchdog writes the failure, threads and log before it ends the process. A capture must not change
what the test does next, and reading the tree does: Compose's node provider adds a child view (AndroidViewsHandler) to
the AndroidComposeView and builds its accessibility caches, and a test polling past a handled Espresso failure then
failed (#73; `FailureBundleHandledTest`). So the Espresso handler's capture leaves `nodes.txt` for later (`nodesPending`:
a placeholder until then) and reads it once that screen cannot matter: when the failure leaves the body, as an activity
finishes (`ShadowSimActivity.finish`, before it: that activity's captured windows only, e.g. a `use {}` scenario
closing, as another shown below stays in use), or at the listener; each read is appended with a line saying when and
whose windows, until every captured window is read (`pendingRoots`), and failure.txt's parts get its time. Body and listener captures read it at once. A capture never runs the
main queue or moves the clock (uptime is read through `ApksimClock`, not SystemClock, which `--realtime-clock` would
advance); a part past its deadline (screen 2 s, others 5 s) has its thread interrupted and is skipped in later bundles;
a test's first 2,500 log lines are kept as they arrive (`AdbLog.keepHead`), past the ring's 20,000. A bundle's folder is
emptied before it is written. `--bundles-on all`, `--bundles-max N` (default 50 full bundles a process),
`--bundles-redact REGEX` (instrument.py applies it to process.txt and index.html's previews too, with Python's re:
`\Q...\E` is translated, other syntax must be what both read, and one Python cannot read stops the run before it
starts). A bundle follows the test's outcome: a different exception ending the test after a handled one rewrites it
(Espresso's handler throws its own exception for what it got, which counts as the same failure); with
`--bundles-on all` a test that passed, including one whose class has its own runner or whose body threw what
`@Test(expected)` expected, ends with a bundle that says passed.
**Test movies** (`--record failed|all --record-dir DIR [--record-size WxH] [--record-fps N]`, also `instrument.py`, which
links them from the JUnit XML like bundles; `TestRecorder`, `scripts/record-check.py`, issue 132): Motion-JPEG
`DIR/<class>/<method>-<hash>.avi` (`MjpegRecorder`, so headless and in the Linux image too), kept for a failed test (all
with `all`) and deleted otherwise. A test run has no display loop, so `ShadowSimViewRootImpl` offers a frame after each
window draw and `TestRecorder` rasterizes the windows' own recordings of that draw (`Bundles.screenBitmapDrawn`, below) at most N (default 15) times a second of
real time (each frame due an interval after the last capture ended and at least 4x its cost later, so a slow draw never starves the main looper: issue 360; `scripts/record-check.py` checks it with `-Dapksim.record.captureDelayMs`), fitted into WxH (default 1280x720, never up); the writer repeats the last frame, so a movie runs in real time
(the simulated clock's idle jumps do not show), and a test that never shows a window has none. A recording must never
fail a test (issue 144: a capture taken inside `ViewRootImpl.performDraw` through HWUI's `HardwareRenderingScreenshot`
never returned from `nSyncAndDrawFrame`), so a frame is taken from a main-thread message posted after the window's draw
(never inside one: `ShadowSimViewRootImpl.drawing`), and a frame slower than 2 s ends that test's movie with a line on stderr.
Nor may it change what the test sees (issue 881): until then a frame drew every window again on a CPU canvas
(`Bundles.screenBitmap(true)`), so each view's onDraw and computeScroll ran once more per frame, and a view that counts
or moves there saw more draws when watched (`WindowDrawTest.viewsDrawOnlyInWindowDraws`: 20 draws for 10 invalidates
with `--window`, 10 without). Now, while a movie or the viewer is on, `ShadowSimViewRootImpl.record` keeps the display
list each window draw records (it is otherwise discarded), and a frame rasterizes those lists through HWUI
(`Bundles.raster`: a HardwareRenderer on an ImageReader, as a bundle's screen.png is taken, from the posted message,
outside any draw); no view is drawn by the recorder, and elevation shadows now show. A frame still owed when an activity
pauses (before its stop and destroy drop its views' display lists; `ShadowSimInstrumentation.callActivityOnPause`) or a
window is removed (`ShadowSimViewRootImpl.die`) is taken then (`TestRecorder.windowGoing`), or a test rule closing its
activity lost the test's last drawn screen. A frame shows what the windows last drew: a change a test makes and
checks without the window drawing it before the test ends (a Compose assertion needs layout, not a draw) is not in it.
`--record-format mp4` (issue 454, `Mp4Recorder`) writes `<method>-<hash>.mp4` instead: the frames and real-time pacing of the
AVI, encoded by `H264Encoder` (VideoToolbox, OpenH264 in the image), as avc1 with `moov` before `mdat`, in `.part` while it
runs and put together at the end, so a dead process leaves no .mp4. A frame the encoder drops extends the previous one's
duration (stts has runs). In the image the encoder budgets by the time between frames (serve-and-beam.md "Linux encoder"): since 2026-12-15 a movie uses about 0.75x its `kbps` rather than 0.25x, 2.3x the bytes, sharper. With no encoder (Linux without libopenh264) apksim says so once on stderr and writes the AVI;
`instrument.py` links whichever exists. Each kept movie has a sidecar `<method>-<hash>.json` (`start_epoch_ms` of its first
frame, `duration_ms`, `fps`, `width`, `height`, `format`), and the JUnit XML a property `apksim.recording.startEpochMs`
(`scripts/record-check.py` checks both formats). Not done: `adb shell screenrecord` in test runs; a process that dies mid-test leaves an
unfinished (index-less) AVI.
**Watching a test run** (`--window MODE` with `--instrument`, issue 881; Mac): a test run is headless, and `--window`
was ignored there. Now a `--window` typed on the command line (`TYPED_WINDOW`, set by the option parser when fewer
arguments are left than were typed, `TYPED_ARGS`: saved options go in front; not `APKSIM_WINDOW`, which every launch
reads, nor a saved option, which would open a window in every shard of `instrument.py`, nor `--window` as an argument's
value, `-e NAME --window`) goes as
`-Dapksim.testWindow`, and `Main` opens a window (`SimWindow.openViewer`, titled per test as `Class#method` by
`TestRecorder.testStarted`) that only watches: `SimWindow.headless` stays true, so the display, insets, bars, the
keyboard and input a test sees are those of a headless run, and the window's input is dropped (`viewerFrame` drains it;
closing the window or Cmd+Q ends nothing). The window cannot be resized by its edges (`nativeOpenFixed`: a resize had
`viewerFrame` call `nativeResize` on the test's thread, which reallocates the IOSurfaces and waits on Cocoa); the menu's
zoom stays Cocoa's. Its frames are the test movie's (`TestRecorder.LIVE`: the windows' own draws rasterized, at most
`--record-fps` times a second with the same back-off, fitted into the window, letterboxed after a rotation), with or without `--record`; a slow frame stops the window's frames for that test with a line on
stderr, as for a movie; the window's own failure costs the movie nothing (its own try). Not with `-Dapksim.instrument.log` (listing runs), nor off a Mac (a line on stderr says the run
stays headless). Checked: `scripts/observer-gate.py --window background` on the whole test app's suite gave the same
460 tests and outcomes; a window-only run of the suite matched; `scripts/record-check.py` still passes; and
`scripts/test-window-check.py` saves the window's own pixels after each test (`-Dapksim.testWindow.shots=DIR`,
`Class#method.ppm`, the `wshot` capture, a binary PPM) and checks that each has at least 16 colours on a sample grid, that
two tests ending on different screens (Home, Trips) left different pictures and that most pictures differ (a frozen
window fails), and that neither a saved `--window` nor one typed as an argument's value opens the window. Not done: a window in `instrument.py`'s shards (each shard would
open one).
`instrument.py` also writes `DIR/index.json` (`write_index_json`: keyed by test, shard label and attempt, file links, `partial`/`missing` for a process that died, messages redacted; `scripts/bundle-index.py` merges shards', docs/ci-bundles.md, `scripts/bundle-index-check.py`) and removes an earlier run's bundles from DIR first, adds `process.txt` for a test whose process died, links bundles from the XML (a property, and
`[[ATTACHMENT|...]]` in `system-out`) and writes `DIR/index.html`; with `--apksim` it reads them from
`--bundles-local`. The sandbox allows writes to DIR. As root (the image) the folders are made writable by everyone,
for the host's `instrument.py`. `scripts/bundle-check.py` (CI) checks it with the test app's `FailureBundle*Test`
classes, which fail only with `-e failOnPurpose true` (`watchdog` for the one that ends the process). `scripts/observer-gate.py` (CI) runs a suite plain and with every observer on (bundles of all tests, movies, `--rec net,db`, coverage) and fails when a test's outcome or the set of tests differs: an observer must never change what it observes. Two things this needed in `SimRunner`: one shared injector (so one sandbox: a second
sandbox brought a second main thread to a main Looper already bound to the first), and `SimTestEnvironment`, whose
reset between tests asks the JVM's loader which classes are loaded (Robolectric casts its own loader to
`ClassTracker`, which `FlatLoader` bypasses). Every test runs on API 37 whatever the APK targets (`SimRunner.OneSdk`:
Robolectric otherwise picks the manifest's targetSdk, and an app targeting 38 had no tests left to run). Test classes
are found from their class bytes (ASM), not reflection: that runs before the sandbox exists, and parsing an annotation
whose default is a framework enum initialized that class without it, breaking it for the run. A library's test APK
(KMP `androidDeviceTest`, which instruments itself) is passed as both: `--instrument X-androidTest.apk X-androidTest.apk`
(no launcher activity needed in a test run). The test app's `src/androidTest` (Compose rule, Espresso, UiAutomator, an
animation clock check, a translator check and offscreen GLES) is the check:
`./gradlew :app:assembleDebug :app:assembleDebugAndroidTest`; CI runs it in the Linux image. The translator's own
regression check is `scripts/check-translator.sh` (CI too): `testapks/translator-fixture` is plain Java built with R8
(`fixture.dex`) and with D8 in debug mode (`fixture-d8-debug.dex`), whose register reuse produced the two liveness
miscompilations (an int returned in a synchronized block's lock register; a return shared by paths inside and outside
a lock's catch-all range); it translates them and runs them on a plain JVM. `multidex/` (from `src-multi`) is one app over two DEX
files, a class in `classes.dex` making a super call to a default method that only its superclass in `classes2.dex`
reaches (issue 522): the translator asks the whole app for superclasses and interfaces (`dex/Hierarchy`, AppClasses'
across every DEX file and the test APK's; the class cache keeps each answer used as 14 bits of a hash in two
one-byte entries, under a `NUL class NUL method` key and the same key with a trailing NUL (`AppClasses.shapeAnswer`), so a pack still depends on other DEX files only through recorded answers). Its `build.sh` rebuilds the committed
`.dex` files. When the translator miscompiles a new shape, add it there and check it fails before the fix.
The native loader's is `testapks/loader-fixture` (`loaderfixture.c`, built with the NDK by its `build.sh` into the
test app's `jniLibs` for arm64-v8a and x86_64; the `.so` files are committed so the test app needs no NDK), run by
`NativeLoaderTest` in the suite, so on the Mac and in both Linux images: the nonzero stack guard through the thread pointer,
a relocated string table after RELRO read on a native thread, fortified memchr,
TLS on several threads with registers live across the access (TLSDESC on arm64), barriers (reused, destroyed at once), mutexes and condition
variables at 4 mod 8 (boxed on both Linux architectures), unnamed semaphores at 4 mod 8 (`sem`: a wait that blocks until
another thread posts, timed waits), thread attributes with `pthread_getattr_np` and an app-supplied stack, setjmp/longjmp into bionic's jmp_buf, and
what Flutter's engine and Dart need first (`pipe2`, `eventfd`, epoll level-triggered, edge-triggered and one-shot, system
properties, CPU affinity; libandroid's asset calls, `assets`; native.md), ioctl's FIOCLEX with a stale third
argument, bionic-only fortify calls, h_errno and ATrace (`ioctl`, `bionicExtras`), overloads bound by their long JNI
names with a nested class in the signature (`overloaded`), bionic's structs (guard bytes after each), flags, signal and
resource numbers, multibyte and variadic functions and dlopen's failures (`libcfixture.c`, `LoaderFixture.checkLibc`), the processors' files and the kernel's others,
`process_vm_readv` and `nftw` (`processorfixture.c`),
imports nothing implements and GL in Java's context (`missingfixture.c`, `glesfixture.c`, a library of their own), inotify (`inotifyfixture.c`, its own library, run by `InotifyTest`), native EGL and windows (`eglfixture.c`, its own library, run by `NativeEglTest`: skipped
where native code has no EGL, as in the Linux images), JNI `IsAssignableFrom`'s argument order (`assignable`), and `onloadfixture.c`'s pair (a library loaded
first as another's DT_NEEDED, then by the app: its JNI_OnLoad must run; `nativeLibraryDir` and `mapLibraryName` as
Android's). It is
built for API 29, so it also has Android's own RELR tags (`DT_ANDROID_RELR`, which the NDK writes for API 28-29
libraries); the loader once skipped them and called an unrelocated initialiser. Beside it, `pagefixture.c` builds two
libraries linked for 4 KB pages: `libpagefixture4k.so` (code and RELRO on one 16 KB page: must load and run on the
Mac) and `libpagefixturenorelro.so` (`-z norelro`: code and writable data on one page: refused on the Mac by default,
moved with `--move-shared-data`), checked by `NativeLoaderTest` too (the move tests run on the Mac only with the switch,
whose property the test reads; the refusal test only without it) (relocated pointers, .data, .bss, an exported variable through the GOT and
dlsym, a load (literal) and an adr in assembly, and through dl_iterate_phdr: .data's PT_LOAD, PT_DYNAMIC, DT_PLTGOT's
live GOT and the symbol's st_value); `pagefixturefar.c` (moved data out of an adr's reach: an UnsatisfiedLinkError
naming the entry on every try) and `pagefixturecxx.cpp` (a C++ exception caught with its personality slot moved).
`build.sh` checks each still has code and data on one 16 KB page (issue 137). When the loader or a bionic
shim gets a new case wrong, add it there; a device passes every check.
UiAutomator works (`ShadowSimUiAutomation`): getWindows lists the windows `AccessibleWindows` reports (under a
Dialog, only the dialog, as on a device: issue 97), getRootInActiveWindow the topmost focusable one. Each window gets an
accessibility window id (`AttachInfo.mAccessibilityWindowId`, which the system assigns on a device): a node's
equals/hashCode include it, and without it every window's root was equal to every other's, so UiDevice (which keeps
the roots in a set) searched only the active window. Node bounds are on the screen for a window not at 0,0 (a
centred dialog): AccessibilityInteractionController takes the window's position off each node and applies the
window-to-screen matrix the accessibility service gives (`ShadowSimAccessibilityManager.getWindowTransformationSpec`;
Robolectric's is the identity, so a dialog's nodes sat at the top left and clicks missed). Each window's root node is
linked to its views with
`setQueryFromAppProcessEnabled` (API 34), so UiAutomator walks the real view and Compose tree through the framework's
AccessibilityInteractionController (By.text/desc/res with testTagsAsResourceId, clicks and gestures by injection,
setOrientation* as a real configuration change, waitForIdle advancing the simulated clock frame by frame until the
UI is quiet, for its quiet time at most: an open Compose Popup polls its position every frame, and with Robolectric's
unpaused Choreographer that frame loop never let the looper idle). UiAutomator waits for a Choreographer frame after each step of `UiDevice.swipe`/`drag`, `UiObject.swipe*`, `UiScrollable` and multi-pointer gestures (`InteractionController.waitForNextFrame`: a post to the main looper, then `latch.await(5 s)`); on the main thread that post never ran and each step waited out 5 s (a 20-step swipe took 100 s), so the translator sends that await to `TestActivities.awaitFrame`, which runs the main queue one task at a time until the frame has been drawn, checking the latch and timeout between tasks (an open Popup's frame loop never let `idle()` return) (`UiAutomatorTest.swipeScrollsTheListWithoutWaitingForFrames`, `PopupTouchTest.aSwipeWithAPopupOpenWaitsOnlyForFrames`). With `--realtime-clock` those steps take real time, so on a machine with no core to spare a list may not fling: to Compose, 40 ms without a step just before the lift means that the finger stopped, as on a device. Of 24 traced runs at 0.6 of a core 19 left the list at item 2, each with such a gap; the first of the two tests wanted more than item 3 (7 of 20 other runs there passed), and with `-e realtimeClock true` asks only that the list moved. No accessibility event stream: executeAndWaitForEvent reports, after the action settles, a
TYPE_VIEW_SCROLLED for each view whose scroll state changed (filled by the view's own onInitializeAccessibilityEvent:
scrollY/maxScrollY, or from/to/item count; changed means those or its first child's position, as a list moves its
children and a swipe within a tall item changes no index; sealed, its source the view, on the window's in-process
connection, so a filter's `getSource()` is that view's node, as a service receives it), then a window change; other
filters time out. UiAutomator's scroll, fling
and scrollUntil read the end from that scroll event (`Until.scrollFinished`); without it scrollUntil took each swipe
for a null scroll and gave up after five (`UiAutomatorConformanceTest`). Compose scrolling has no such view state, so
it gets none. With `--realtime-clock` the idle wait (`settle`) runs what comes due for its quiet time and stops once
nothing is scheduled within 50 ms, so a window just shown has its first layout before a query. `TestActivities` does the system server's part that Host's stack does otherwise: BACK goes to
the window's back callback as ViewRootImpl would (Robolectric injects past it), back on a launcher task's root moves it
to the background, finish() pauses/stops/destroys and resumes the one below, and a start for a running
singleTask/singleTop activity is delivered to its onNewIntent. More of a device's behaviour that a test run needs
(each found by a suite that passed on the emulator and failed here):
- An activity is paused, stopped and destroyed once each, in that order, however apksim's finishing and a controller
  meet (Robolectric's `ActivityScenario.close`/`moveToState(DESTROYED)`, `recreate`, a Robolectric-style test's own
  `ActivityController`). `ActivityScenario.close` calls `activity.finish()` itself and then drives pause, stop and
  destroy; finish() posts apksim's side of it (`TestActivities.finished`). A main-thread park inside onPause or onStop
  (a logger's `trySendBlocking`, `runBlocking`; see the parks below) runs the main queue in a test run, so that post
  ran inside the scenario's stop, destroyed the activity before it was stopped, and the scenario then destroyed it
  again: `NullPointerException ... "this.mHost" is null` in `FragmentManagerImpl.ensureExecReady` from
  `ActivityScenario.close`, in a third to half of the runs of a suite's test (traced: `finished` under
  `parkNanos` under the app's `onStop` under `ActivityController.stop` under `LocalActivityInvoker.finishActivity`).
  On a device such work is a message of its own, which never runs inside a lifecycle callback. Now apksim's copy of
  `ActivityController` counts its transitions (each lifecycle step, and `visible`/`windowFocusChanged` with their
  idles, as handleResumeActivity shows the window in the launch's message), and `ActivityController.whenSettled`
  holds the system's side of a finish (`finish`, `finishAndRemoveTask`, `AppTask.finishAndRemoveTask`), of
  `recreate()` (Robolectric's posted one, now also dropped once the activity is destroyed, where it threw "destroyed
  already"), of a start delivered to a running activity and of back on a launcher root until no transition is in
  progress, then posts it; one that finds the activity destroyed by a controller does nothing. The controller's
  pause, stop and destroy do nothing to a destroyed activity. A finish() in onResume therefore pauses the activity
  after its launch has shown and focused it, not inside onResume (before, the launch's focus step found no window:
  "No activity"). `Activity.finishAndRemoveTask` now destroys the caller as finish() does (Robolectric's only marked
  it finishing, so it stayed RESUMED until the test ended). `FinishLifecycleTest` (each case parks in a callback; four
  of the five about finishing failed before, and all five pass here and on an API 36 emulator; the three for `recreate()`, a start for the running
  activity and back fail with `whenSettled` running its work at once, and have not run on an emulator). Not done: a device would run a `recreate()`
  asked for in onPause of a finishing activity between its pause and stop (a relaunch, then the destroy); here it
  waits for the destroy and is dropped. `finishAffinity` still only marks the caller finishing.
- Compose's test clock posts to the UI thread behind what is queued there on a device; here the test is on the main
  thread, so the translator calls `TestActivities.beforeUiThreadAction` before Compose's `runOnUiThread`, which runs
  the main queue first (GlobalSnapshotManager's apply). Without it, with autoAdvance off, a state set in runOnIdle
  never reached the composition. The looper stays PAUSED: Compose's Robolectric idling needs it
  (INSTRUMENTATION_TEST mode made it call Espresso.onIdle on the main thread; a device fingerprint made it wait for
  draw passes that never come).
- The Compose rule's idling resource is noted where the translator sees `RobolectricIdlingStrategy`'s constructor, so
  Espresso's waits also wait for Compose (`TestActivities.composeIdling`). ui-test 1.12 gave that constructor a third
  argument; until both shapes were matched, `ComposeEspressoIdleTest` failed on Compose 1.12.
- `Thread.sleep` in app and test code is translated to `TestActivities.sleep`: in a test run, on the main thread and
  outside a message dispatch, it runs the main queue's due messages while sleeping (the clock does not move), as a
  device's main thread would run beside the test thread. A journey polling its fake server for a request that a
  Dispatchers.Main coroutine had not sent yet otherwise waited out its timeout (`MainThreadSleepTest`). Work Compose's
  test library hands to `runOnUiThread` (its clock's frames, runOnIdle) counts as a dispatch, as it is a main-thread
  message on a device: a composable's `runBlocking` in a frame the clock stepped ran a window frame from inside the
  measure, which Compose refused ("performMeasureAndLayout called during measure layout", `ComposeBlockingReadTest`).
- JUnit's `Timeout` rule (and `@Test(timeout)` in plain JUnit runners) runs the test on a thread of its own, and
  Robolectric refuses to drive the main looper from there ("Main looper can only be controlled from its thread in
  PAUSED mode"). apksim.jar comes first on the class path with its own `FailOnTimeout` (JUnit 4.13's API): the test
  stays on the main thread and a watchdog interrupts it when the time is up (`TimeoutRuleTest`). A test still running
  10 s later, ignoring interrupts, ends the process with its stack (a device abandons its thread and goes on; here it
  holds the main thread): `instrument.py` reports that test failed and runs the rest in a new process.
  The timeout failure carries a suppressed report (`TimeoutDiagnostics`, issue 604, read on a daemon thread waited for
  at most 1.5 s so a lock cannot stall the watchdog; the halt message has it too): the main looper thread's stack when it
  is not the timed-out one, each window root's owner (`activity C@id, resumed`, `dialog of C@id, stopped`, `popup of
  ...`, `toast of ...`; issue 735), has-window-focus and is-layout-requested, and the names of Espresso's registered
  idling resources, not asked if idle (their code must not run off the test thread).
- After each test (`SimRunner.afterTest`, after its rules and @After, before Robolectric's reset), the activities it
  left alive are finished, paused, stopped and destroyed, top first, and their windows (leaked dialogs and popups too)
  removed (`TestActivities.finishLeftOpen`; issue 735), as AndroidJUnitRunner's `ActivityFinisherRunListener` and
  ActivityThread do: the alive ones are those with a window and those androidx.test's lifecycle monitor has in any
  stage but DESTROYED. Robolectric's reset only forgot them, so in a shared process (`--group-size`, a shard) their
  ViewModels, lifecycle observers and process-lifecycle counts lived on into the next test, and a group of a
  parameterized class whose tests leave a started activity open hung on its third test in `RootViewPicker`. The main
  queue's due tasks then run (`runDue`, at most 500 ms, with a line on stderr when that is hit): without that, the detached Compose views' posted work was dropped
  by the reset and later tests' Compose screens stood still (seen as UiAutomatorTest and a Compose animation test
  failing after `LeftOpenActivityTest`, each passing alone). App code that throws there (a lifecycle callback, a
  posted task) is logged and the test's outcome stands. `-Dapksim.finishLeftOpenActivities=false` turns it off. `LeftOpenActivityTest` checks it.
- The process has one `ActivityLifecycleMonitor`, as on a device (`TestActivities.oneLifecycleMonitor`, issue 758).
  Robolectric makes an instrumentation and a monitor per test, so what held the first test's monitor (a
  `ViewInteraction` kept in a page object or a companion: its `RootViewPicker` holds it) saw no later test's
  activities. While left-open activities stayed RESUMED in the old monitor such a check still passed; once they were
  destroyed after their test (above, 0.81) it failed with "No activities found" after 30 s or so, in every test of a
  group but the first. Each later test's instrumentation now signals the first monitor (from its onCreate, before the
  Application is made), after marking destroyed there anything a teardown could not destroy. `finishLeftOpenActivities=false`
  keeps a monitor per test. The intent and application monitors are still per test. Differences left: the monitor's
  callbacks that each test's new Application adds are not replaced, so while an earlier one is still reachable it
  hears later tests' activities too (a device has one Application); and a failure bundle's "activities by stage" can
  list earlier tests' DESTROYED activities until they are collected. `LeftOpenActivityTest` and
  `LeftUndestroyedActivityTest` (a teardown that throws) check it.
- `UiAutomation.executeShellCommand` (UiDevice's too) runs apksim's adb shell (`AdbShell`) in the process, to the end,
  and returns what it printed: `getprop`, `settings put global animator_duration_scale 0` (as `animscale`: Views and
  Compose both follow it), `touch`/`ls`/`rm` in /sdcard, `logcat -c`/`-d` (the log is kept from the first `logcat` a
  test asks for), `am`, `pm`. On the main thread a command runs at once, not through the Host loop, and in a test run
  the control commands it reaches are animscale, fontscale, network, bars, timezone, bluetooth, thermal, compat, camera and gaps
  (`ShellCommandTest`, `ThermalTest`), and `pm grant|revoke PKG PERMISSION` (Robolectric's granted set, reset at the next
  test's setup; `CameraTest`).
- The framework's wall clock is the real one (`SimRunner.WallClock`): Robolectric pointed System.currentTimeMillis
  in framework code at its uptime clock, so the framework thought it was 1970 while the app's own code and the JDK
  knew the date (DateUtils.isToday(now) was false). The uptime clock stays simulated, and the wall clock does not jump
  when it skips idle time. `--timezone ZONE` sets the zone at each test's setup (`TimeZones`, as in running
  instances), and a test's `executeShellCommand("apksim timezone ZONE")` changes it until the next setup
  (`WallClockTest` with `-e timezone ZONE`).
- `--realtime-clock` (opt-in, test runs only; `RealTimeClock`): the simulated clock follows real time instead of
  skipping idle time, for suites written for a device whose timed UI must last (a banner that closes itself after
  5 s). By default Robolectric's Choreographer is not paused in a test run, so each frame asked for moves the clock
  15 ms and runs at once, and one Espresso check ran every frame of a running animation, closing the banner first.
  An app whose Application starts an endless frame callback (a performance SDK's frame-rate monitor) can be tested with
  the switch only: without it the setup's `setQualifiers` never returns, before the first test, nor would any later
  `idle()` (issue 1149; not solved for the default clock).
  With the switch the Choreographer is paused as Host runs it, each frame asked for queues an asynchronous vsync
  message (`ShadowRealTimeDisplayEventReceiver`), a main-thread clock read moves the clock up to real time
  (`ShadowRealTimeSystemClock`), a looper held by a traversal's sync barrier waits up to 100 ms for that frame
  (Espresso posts its check behind the barrier, drains, then blocks on it: without the wait it never ran) until
  barriers have kept coming back for 250 ms with gaps under 100 ms (an endless animation), after which a barrier with
  nothing due behind it counts as idle, as on a device; neither a message at the head between frames nor work due
  behind one barrier starts that streak again (issue 131: a 16 ms ticker made an Espresso swipe's nested idle wait
  frame after frame until the test's timeout; `RealTimeSwipeTest`), and
  that wait comes before the looper peeks at its queue (`ShadowRealTimeTestLooperManager`), not in the clock read after
  the peek, where a worker's message posted between the two ended the idle without the frame and a launch had no view
  root (issue 944; `RealTimeClockTest#aLaunchWaitsForItsFirstFrameWhileAWorkerAnswers`), and
  anything moving the clock past real time (idleFor, SystemClock.sleep) waits for it. Off, nothing is registered.
  Both `uptimeMillis` and `uptimeNanos` report the same advancing uptime to workers without moving the
  main thread's clock. Previously a worker reading nanoseconds between frames saw the last simulated tick,
  making a React Native timer due too early (`ReactTimerTest` with `-e realtimeClock true`, issue 1055).
  The test app's suite takes 13 s with it against 5.6 s (`RealTimeClockTest`, run with `-e realtimeClock true`).
  Short waits (`waitOutBarrier`, the wait for real time after `idleFor`, `pumpFor`'s steps) sleep only up to a margin
  before their deadline and spin the rest (`RealTimeClock.waitUntil`) where the OS overshoots sleeps: macOS VM CI
  runners woke a 16 ms sleep ~115 ms late, so a tap's idle took seconds (issue 201). `--precise-waits on|off|auto`
  (default auto: five 5 ms sleeps probed on first use; margin 4x the median overshoot, 200 ms at most, none under
  3 ms; one stderr line says so). Costs a core while a main thread waits. `-Dapksim.barrierStreakMs=N` sets the
  250 ms streak (issue 215): a DrawerLayout settling through ViewDragHelper's Scroller (no animator) looks like an
  endless animation for that long, so an Espresso click right after `openDrawer` acted mid-slide and missed
  (`DrawerSettleTest` on `apksim://drawer`, `-e drawerRepro true -e realtimeClock true`: fails at 250, passes at 500
  and 1000 with `RealTimeSwipeTest` still passing; the default is unchanged, and spotting a running Scroller is not done).
- **System limits** (`SystemLimits`, `ShadowSimJobScheduler`, `TimeZones.ShadowSimAlarmManager`): what the system server
  lets one app have registered, with AOSP's numbers and exceptions (read in android16-release). Robolectric's services
  keep whatever they get, so a suite that left one default-network callback a test passed here and had its process
  killed on an emulator near its 100th test.
  - Jobs: one list, by namespace, shared by the JobScheduler of every context, as the system server keeps it
    (Robolectric's has a list per scheduler object). `forNamespace`, `getPendingJobsInAllNamespaces` and
    `cancelInAllNamespaces` read it, and the cap counts over all namespaces. Not done: `BackgroundWork` runs only the
    default namespace's jobs.
  - Network requests: 99 outstanding per uid, the 100th throws `ConnectivityManager.TooManyRequestsException` in the
    caller (`MAX_NETWORK_REQUESTS_PER_UID` is 100, and the service passes its counter 100 - 1). registerNetworkCallback
    (a callback or a PendingIntent), registerDefaultNetworkCallback, registerBestMatchingNetworkCallback and
    requestNetwork count together, a callback registered twice counts twice, and unregistering it or its timeout
    (onUnavailable) releases it.
  - Receivers: 1000 a process, the next throws IllegalStateException "Too many receivers" (`BroadcastController`). Several
    filters of one receiver are one. One registered through an activity or a service goes when that is destroyed (`LoadedApk.removeContextRegistrations`),
    whatever it captures. They all share the Application's base context here, so apksim's copy of `ShadowContextWrapper`
    remembers which one a registerReceiver came through; a call straight on that base (`activity.baseContext`) is not
    counted, since nothing says whose it is.
  - Alarms: 500 a uid, then IllegalStateException for every set, a replacement too. Jobs: 151 (`MAX_JOBS_PER_APP` is 150,
    compared with `>` before the new one is added), then IllegalStateException for every schedule; `enqueue` to a job
    whose JobInfo is unchanged is none.
  Network requests and receivers count **across the tests of one process** where apksim can be sure a device would have
  them all. The hard part is that each test gets a fresh Application, where a device has one: what an app-wide object
  registers once a process it registers here once a test, and the heap looks the same when the app's code leaks one a
  test. So `testEnded` (SimRunner.resetState, before Robolectric forgets them) sorts what the test left registered:
  - Counted on: a call the test class made itself (its own code, a class nested in it or a base class of it is the
    innermost APK frame, `ContextCompat` aside), unless the next line applies, an activity is still alive, or a looper
    has a task due that may yet unregister.
  - Goes with the Application: made during its startup (attachBaseContext, providers, onCreate), or still held by it.
    Held: the callback, something it captures, or an object of a class whose code was on the stack is reachable from the
    Application's fields, its class's statics, its lifecycle and component callbacks or what its startup registered,
    through the APK's own objects and the JDK's containers. Fields are read, no app code runs; past 200,000 objects nothing
    is counted. System managers, handlers, contexts, Kotlin objects and coroutine dispatchers a callback captures say nothing.
  - Not counted, but reported: everything else, so every leak of the app's or a library's own code, a test rule's, or a
    helper's outside the test class. It may as well be a singleton that only a static, a thread or the system holds
    (a DI container's, one `ProcessLifecycleOwner` observes). `--jvm -Dapksim.systemLimits=strict` counts these too, and
    then such a singleton can be refused wrongly.
  - Neither: framework-class receivers (Robolectric remakes the framework's singletons for each test), receivers
    registered through an activity or a service, and a PendingIntent's request.
  At the limit stderr says where the registrations came from and in which test first; a run whose tests left half a limit
  or more, counted or not, says so as it ends (`instrument.py` passes both on, passing runs included), and
  `=report` says it whatever the number. `=test` counts each test alone, `=false` turns all four limits off. Checked:
  `SystemLimitsTest`, `LeakedCallbacksTest` (three tests leaking 40 each, the third is refused), `ApplicationCallbacksTest`
  and `ApplicationCallbacksInATestTest` (three tests sharing an Application-held singleton's 40, none is, in strict mode
  either) and `LeakedAppCallbacksTest` (`-e limits strict`: the app's own leak, refused; `-e limits leave`: reported),
  written as a device behaves but not run on one.
  Missed: a test's own callback that captures something the Application holds. Not done: alarms and jobs across tests
  (a device would have fired or run some meanwhile), the 128 sensor listeners (a SensorManager's own, and a device
  gives each activity one where apksim's activities share the application's, so an app whose recreated activity leaks
  a listener would be refused here alone), 50 telephony callbacks a process, 3000 service connections, the 50
  notifications a package (the rest are dropped, not refused), PendingIntents for requestNetwork,
  ConnectivityDiagnostics callbacks. ContentService only logs at 1000 observers of one URI; LocationManager has no
  cap.
- **Permission requests nobody has to answer** are answered in a test run, as the framework or the system's dialog does
  without showing anything (`ShadowSimActivity.requestPermissions`, `InstallState.answerWithoutDialog`): the app has every
  permission asked for, the manifest lacks the others (denied), or `--permissions deny`. Robolectric only recorded
  requests, so under `--permissions grant` an app that asks anyway waited for ever. One a device would show a dialog for
  still waits. The app's own `PackageInfo.requestedPermissionsFlags` and `PackageManager.checkPermission` answer from the
  set `checkSelfPermission` reads (`ShadowSimPackageManager`; Robolectric said granted for anything in the manifest).
  Not matched: without the permission, LocationManager still answers (docs/conformance.md), where a device throws. `InstallPermissionsTest`, also with `--grant-permissions
  -e permissions grant`.
- **Telephony, Bluetooth and a few other permission checks** (issue 955): Robolectric's telephony, telecom, subscription
  and carrier-config shadows read static flags that default to granted. Those flags sync lazily when a telephony shadow
  first loads (`<clinit>` -> `PermissionGuards.telephonyShadowsReady`), re-sync once loaded at install / test setup
  (`InstallState` -> `PermissionGuards.syncTelephony`), and follow each grant or revoke of a telephony permission
  (`ShadowContextWrapper` / `ShadowSimUiAutomation`). The setters write static fields, so a grant of an unrelated
  permission does not look up TelephonyManager and the other services, and install does not load those shadows until the
  app uses them. `TelephonyManager.getLine1Number` wants READ_PHONE_NUMBERS (READ_SMS, or READ_PHONE_STATE below target
  30). `getDataNetworkType`, `getVoiceNetworkType`, and (from target 30) `getNetworkType` also accept
  READ_BASIC_PHONE_STATE (`getNetworkType` returns `NETWORK_TYPE_UNKNOWN` at target 29 without permission and needs no
  permission below 29). `getCallState` and `getCallStateForSubscription` need no permission below target 31,
  `TelecomManager.getPhoneAccount` wants READ_PHONE_NUMBERS from target 31 and no permission below 31, and `placeCall`
  accepts CALL_PHONE, or MANAGE_OWN_CALLS when `EXTRA_PHONE_ACCOUNT_HANDLE` names a self-managed `PhoneAccount` owned by
  the caller. BluetoothAdapter getters a device guards (`getName`, `getBondedDevices`, `getScanMode`,
  `isDiscovering`...) check BLUETOOTH_CONNECT or BLUETOOTH_SCAN beside `Ble`'s checks. The same for
  `BiometricManager.canAuthenticate` (USE_BIOMETRIC), `DevicePolicyManager.getPasswordComplexity`
  (REQUEST_PASSWORD_COMPLEXITY), `E2eeContactKeysManager` (READ_CONTACTS) and
  `AdvancedProtectionManager` (QUERY_ADVANCED_PROTECTION_MODE). `PermissionGuardsTest`, `Target28Test`.
- **Notifications and exact alarms by permission**, in running instances too: `ShadowSimNotificationManager`
  answers `areNotificationsEnabled` and `getImportance` by the rule notifications are shown by (`Notifications.allowed`: POST_NOTIFICATIONS
  from target 33), `canUseFullScreenIntent` by its permission and app op, and a device's default policy instead of null.
  `TimeZones.ShadowSimAlarmManager.canScheduleExactAlarms` is AlarmManagerService's rule: true below target 31, with
  USE_EXACT_ALARM from 33, else by SCHEDULE_EXACT_ALARM's app op (unset: granted only below 33). A suite that counted on
  notifications being enabled without the permission has to grant it, as on a device (`--grant-permissions`). What a test sets on
  the shadows wins, with one exception: `ShadowAlarmManager.setCanScheduleExactAlarms(false)` is also Robolectric's
  initial value, so an app that holds the permission still may; set the app op instead. Not done: a notification posted without the permission is
  still in `getActiveNotifications`, and `setExact` without access does not throw. `DeviceDefaultsTest`.
- **Other answers that are a device's now and were Robolectric's before**, which a suite may have counted on: `Process.myPid()` and `Os.getpid()` are
  the real pid (0 before); the alarm and voice-call streams' lowest volume is 1, so `setStreamVolume(STREAM_ALARM, 0)` reads back 1;
  `setRingerMode` sends the sticky RINGER_MODE_CHANGED; `StatFs` throws for a path that does not exist.
- `robolectric.windowManager.useRequestedSize`: a window gets the size it asks for, so a Compose Dialog
  (WRAP_CONTENT) is not measured at its width and then at the display's on every traversal (it never got idle).
  Running instances set it too (`SimRunner`'s static block, issue 506): a dialog-themed activity's WRAP_CONTENT window
  had the display's frame, so it was remeasured at the display's width, got a status bar inset of its own and ended up
  shorter than on a device (`apksim://floating-tall`: 640x1686 at 91,48 as on the API 36 emulator, was 822x1638 at
  0,72; `apksim://floating` 640 wide, was 822). `--jvm -Drobolectric.windowManager.useRequestedSize=false` (cold)
  keeps the old frames. Not matched yet: a floating window that hides the bars itself stays inside them (the emulator
  gives it the whole display).
- Processes started together share one per-APK cache folder (`work/cache/<apk name>-<content key>`, `ApkCache`):
  `ElfLoader` extracts each `.so` to a per-process temporary file and renames it into place (and skips it by the
  entry's CRC, kept in `<name>.so.crc`), and `AppInfo` writes the manifest the same way. Copying in place let one of
  four `--isolate` processes load a library another was rewriting (`NoClassDefFoundError` for a bundled SQLite
  driver's native library, on the first test after a rebuild).
- The framework's 8 dp touch slop (`Host.useDeviceGestureThresholds`), JniConstants warmed on the main thread (Coil's
  ImageDecoder on a worker aborted the process; running instances too since issue 945, where `apksim serve`'s first
  frame did), and receivers registered before a test's reset can be unregistered
  (WebRTC's NetworkMonitor, a static, aborted at teardown otherwise).
- Before Application.onCreate, as installing and ActivityThread do (`InstallState`, in running instances too: see
  "Simulator features"): `Settings.Secure.ANDROID_ID` is set
  (Robolectric leaves it null), every requested permission of protection level normal is granted (runtime ones too
  with `--permissions grant`, `instrument.py --grant-permissions`; signature, privileged and internal ones stay denied unless the app defines them, with
  the framework's levels read from its own manifest, which Robolectric's package manager lacks), and the app's content
  providers are created, highest initOrder first (AndroidX Startup's initializers run; not for the runner probe's
  plain Application; a provider that fails fails the test's setup, as it crashes a device's app start, unless
  `-Dapksim.providerFailures=log`). A provider that came up earlier in the process and refuses a later install (LeakCanary's
  installer checks a static; a device's process creates providers once) is only logged, once per class
  (a RuntimeException of `onCreate` only, not of its constructor; an explicit `-Dapksim.providerFailures=fail` fails it; issue 353; the test app's
  `OnceOnlyProvider`, `OnceOnlyProviderTest`). Providers declared with another `android:process` are registered as
  `null` in `ShadowContentResolver` so they are never lazily created in the app's main process on first use
  (issue 799; `OtherProcessProvider`, `ContentProviderStartupTest`). Which process is the app's comes from its
  ApplicationInfo, and from the package's name if that says nothing (issue 896). A provider is made by the app's
  `AppComponentFactory.instantiateProvider`, as ActivityThread makes it.
- What installing fills in of the parsed manifest (`ShadowSimPackageParser.addInstalled`, as PackageManagerService does;
  running instances too): the application's process name (its `android:process`, else the package), that of every
  component which names none, and FLAG_INSTALLED. Robolectric sets them on the ApplicationInfo it gives the package
  manager, which is a copy when the application has `<meta-data>`, so the app's own `getApplicationInfo()` had
  `processName` null (issue 896: providers of other processes were created in the app's) and no FLAG_INSTALLED. The
  copy in turn had a device's `/data/user_de/0/PACKAGE` as its device-protected folder, which the app's had not
  (`ShadowSimPackageManager.shareStorage`). `Application.getProcessName()`, `Process.myProcessName()` (empty before) and
  `getRunningAppProcesses()` name the application's process (`AppCallbacks.ShadowSimApplication.callAttach`,
  `InstallState.nameRunningProcess`). `scripts/manifest-fixture-check.sh`, in a running instance and a test run.
- What each kind of component declared in another process gets (one process per app, open-work.md): activities
  (`Host.start`, `TestActivities`), started services and jobs (`BackgroundWork`), bound services (`BoundServices`) and
  manifest receivers (made and registered by Robolectric before Application.onCreate) all run in the app's process and
  do not look at `processName`; only providers do, and are not made. All but a provider Robolectric makes late (one that failed at startup) go
  through the app's AppComponentFactory.
- Before Application.onCreate, too: `--network-profile offline` still holds through `InstallState` (`NetConnectivity.networksReplaced`). The host's network is connected and VALIDATED (`HostNetworks`), as an app checks. A WebView provider is installed, as on a
  Google APIs emulator image (`InstallState.standInWebView`, issue 874): `com.google.android.webview` (130.0.6723.102,
  a system app) in the package manager and as `WebView.getCurrentWebViewPackage()` (Robolectric's `ShadowWebView`
  answers null until told), since apps read its version at startup for diagnostics and one that did not catch the
  NameNotFoundException stopped there. Google's provider rather than the AOSP images' `com.android.webview`: the
  comparison AVDs are Google APIs images and the stand-in browser is Chrome; `com.android.webview` is not there, as on
  those images. `WebViewUpdateService` registers the same package with `webviewupdate` for preloaders calling
  `WebViewFactory.getWebViewContextAndSetProvider`. The library name is metadata for the framework package check.
  The provider is fixed and no Chromium library is loaded. `WebViewProviderTest` checks the public package queries
  on both runtimes and exercises the hidden preload method only on apksim.
- Room's "Cannot access database on the main thread" check counts the test body as the instrumentation thread it is
  on a device: the translator sends `RoomDatabase`'s `Looper.getThread()` (Room 2.6+) or `ArchTaskExecutor.isMainThread()`
  (older) to `TestActivities.roomMainThread`/`roomIsMainThread`, which answer "not main" only for the test's own code
  (under JUnit's `FrameworkMethod`) outside any dispatch, `runOnMainSync`, `ActivityScenario.onActivity`,
  `Activity.runOnUiThread` or lifecycle call (`Instrumentation.call*`, a provider's `attachInfo`), so the app's
  startup, `onActivity`/`onFragment`/`runOnUiThread` blocks and the callbacks of an activity the body launches still
  throw, as on a device. A device test calling a blocking DAO method from its body failed here (`RoomConformanceTest`). Work an Espresso action runs inline from the
  body passes where a device would throw. Only an unminified `RoomDatabase` is matched (a test calling an R8 app's Room
  keeps Room's own check); `-Dapksim.roomTestBody=false` turns it off.
- StrictMode's incorrect-context check (`detectIncorrectContextUse`) passes for a context whose wrapper chain holds an Activity or a DecorContext (`TestActivities.ShadowSimStrictMode`, running instances too): a device's activity base is an activity-type ContextImpl, Robolectric's is the application's, so every View logged a violation (issue 341). Only the two StrictMode checks: `Context.isUiContext()` on an activity still answers false, and shadowing `ContextWrapper` for it throws ClassCastException (a superclass shadow must be the base of ShadowActivity's chain). `UiContextTest`.
- `Activity.getDisplay()` answers the default display, the one `getWindowManager().getDefaultDisplay()` gives (running instances too): the same shared base made `ContextImpl.getDisplay()` throw UnsupportedOperationException ("not associated with one"), as for a service (issue 810). `TestActivities.ShadowSimContextImpl.getDisplay` returns `getDisplayNoVerify()` when the ContextImpl is the application's base and calls the real method otherwise, so package, configuration and attribution contexts made from it keep the check (`UiContextTest` checks they still throw, and that a display context answers its display). The shadow cannot see which wrapper asked, so the Application's and a Service's `getDisplay()` (Robolectric attaches services to the same base) answer the display too where a device throws; giving each activity an activity-type ContextImpl (`robolectric.createActivityContexts`) would be exact, but changes per-activity Resources and configuration changes. `UiContextTest`.
- `getInstrumentation().getContext()` is the test APK's own context (its package and assets: JSON fixtures), through
  the translator (`TestActivities.instrumentationContext`).
- JUnit's `@RunWith(Parameterized)` runs inside the test environment, each parameter set as a SimRunner child
  (`SimParameterized`), so a constructor can read the instrumentation's arguments. `@Parameters` is called once;
  `@BeforeParam`/`@AfterParam` run around each set. Not yet: `@Parameters` itself runs before the test environment
  exists (a factory reading the instrumentation's arguments or the app's resources fails), class fixtures run once
  per set rather than once, and the test APK's context is published after the Application's onCreate (an Application
  or provider calling getInstrumentation().getContext() at startup gets the app's).
- bindService to a service no installed app has returns false and never calls back, in running instances too (see
  "Bound services"). `LockSupport.parkNanos` on the main thread in a test run
  (`runBlocking`'s event loop) runs the main queue meanwhile, the clock following real time, where `Thread.sleep` does;
  so does `CountDownLatch.await` (`TestActivities.await`: a test waiting for a post or a listener on the main thread
  timed out, `LatchConformanceTest`). All three run the queue's due tasks one at a time (`runDue`), checking the
  latch, an interrupt and the deadline between them, not `ShadowLooper.idle()`: an endless frame loop (a Compose
  Popup, an animation that never ends) never lets that return with Robolectric's unpaused Choreographer, nor a
  Runnable that posts itself again in either clock mode, and a wait or sleep under one never ended.
- Views draw after each traversal (`ShadowSimViewRootImpl`: recorded into a display list that is dropped, or kept for a test movie's frames, so
  View.computeScroll runs and Scroller-driven moves finish), a focusable window on top (a dialog) takes the window
  focus (`ShadowSimWindowManagerImpl`: Espresso looks in the focused window; in running instances too), and when the
  focused window goes, the topmost window left gets it, never one on its way out: one whose removal is under way (an
  app can close another window from inside it, a detach callback) or one that is dying (removed in its own traversal,
  it stays in WindowManagerGlobal's views until its die message runs). Either took the focus with it (issue 1090: a
  menu popup under two dialogs, all closed together). And Espresso's
  loopMainThreadUntilIdle also waits for the Compose rule's idling resource, as it is registered on a device.
- Compose lazy layouts prefetch: after a scroll the item past the viewport is composed and measured in idle time, as
  on a device (a suite counted a second "loading more" row only one of which was on screen). Compose picks a
  scheduler that does nothing when `Build.FINGERPRINT` is "robolectric" (`PrefetchScheduler_androidKt`); the
  translator sends that one read to `TestActivities.prefetchFingerprint`, so test runs get Compose's own
  `AndroidPrefetchScheduler` (view posts; `drawingTime` is 0 here, so every run counts as an idle frame, and a request
  past the first in a run waits for the next Choreographer frame). FINGERPRINT itself stays (`LazyPrefetchTest`).
  Running instances keep Compose's choice, so they do not prefetch (not yet measured for frame pacing).
- `--start-activities` (opt-in, `-Dapksim.startActivities`): a start of one of the app's activities that no running
  one takes launches it, as ActivityThread does (the one below is paused, then stopped), and NEW_TASK | CLEAR_TASK
  finishes the task's others; by default Robolectric only records the start, which Robolectric-style suites check.
  The stopped activity's window is hidden until it comes back (also for back on a launcher root, which sends the task
  to the background), so UiAutomator, UiAutomation's windows and screenshots, and failure bundles see only the top
  one, and gets the window focus back when it returns (`StackWindowsTest`). UiDevice rotation puts the windows back
  in the stack's order afterwards (a recreated activity's window is added last) and the focus on the top one.
  Robolectric's own stops (ActivityScenario.moveToState) leave windows as they were, and any resume shows a hidden
  window again with the focus (`ShadowSimInstrumentation.callActivityOnResume`), so `moveToState(RESUMED)` after one
  of apksim's stops brings the screen back.
  Not yet: a start for a result (startActivityForResult, ActivityResultContracts) is still only recorded, so a flow
  that waits for the started activity's result needs the test to supply it, as with Robolectric.
- Mockito (`MockMakers`, `--mock-maker MODE`, `-Dapksim.mockMaker`): a test APK's
  `mockito-extensions/org.mockito.plugins.MockMaker` names a maker for ART (mockito-android's, dexmaker's), whose first
  mock threw "Plugins.registry is null" here; `AppClasses` serves that resource through MockMakers. `auto` (default)
  swaps an ART maker for `mock-maker-subclass` (translated classes are JVM classes), `keep` leaves it, `subclass` or
  `inline` force Mockito's, anything else is used as given. `inline` (or `withSettings().mockMaker(MockMakers.INLINE)`
  for one mock) mocks final classes of the APK too (`MockitoTest`), through the agent below.
- Inline mocking (MockK, Mockito's inline maker, `ByteBuddyAgent.install()`; `JvmAgent`, `net.bytebuddy.agent.Installer`):
  on apksim mockk-android takes MockK's JVM path (`java.vendor` has no "android"), whose `JvmMockKGateway.<clinit>` asks
  Byte Buddy for an `Instrumentation`; that threw "Could not self-attach to current VM using external process"
  (ExceptionInInitializerError in every test that mocked). Byte Buddy attaches from a separate `java` whose attacher
  class it writes from the APK's: a translated class without stack map frames, which that JVM refused (VerifyError);
  attaching in-process needs `-Djdk.attach.allowAttachSelf` and the `jdk.attach` module, which the Linux image's JRE
  lacks. `ByteBuddyAgent.install()` first asks the system class loader for `net.bytebuddy.agent.Installer`; apksim.jar
  has its own, ahead of the APK's, whose `getInstrumentation()` loads `JvmAgent` as a Java agent in the running JVM with
  the `JVMTI.agent_load` diagnostic command (the platform MBean server; no socket, signal or attach module), the first
  time a test asks: ~40-95 ms, once per process, nothing for processes that never mock. Test runs get
  `-XX:+EnableDynamicAgentLoading` (the launcher), so the JDK prints no warning. The agent is loaded twice: Byte Buddy
  gets the first Instrumentation, and the second's only transformer (`JvmAgent.Frames`) computes the stack map frames
  of every retransformed class, after every other transformer (the JVM calls retransforming agents in the order they
  were loaded). The JVM verifies a redefined class whatever `-XX:-BytecodeVerificationRemote` says, the boot loader's
  too (MockK's object mocks retransform java.lang.Object), and neither translated classes nor the advice Byte Buddy
  inlines from the mocking library's (translated) classes have frames. The advice's writes to its parameters
  (`returned = callable.call()`, the stubbed answer) reach the advised method only because the translator keeps
  the parameters an advice may write in their own slots (translator-and-caches.md, "Byte Buddy advice"); before that,
  every stub answered null, as it still does with a test APK dexed by D8 `--release`, which drops that write.
  `MockkTest` (final class of the app, suspend function, a suspending operator called from a coroutine
  the main thread starts, `mockkObject`, `mockkStatic`, `mockkConstructor`, `ByteBuddyAgent.install()`).
  Checked by a trace: self-attach failing, then a VerifyError from `retransformClasses` (frames), then null answers
  (the advice's parameter copy). Not done: a JVM started without `jdk.management` (none apksim ships) gets no agent and
  the old error, after `[apksim] Java agent not loaded: ...`; an agent another library loads after apksim's runs after
  the frames pass, so its classes keep no frames; a live `am instrument` through `--adb` in a running instance (not a
  test run) loads it too but prints the JDK's dynamic-agent warning.
- Kotlin's metadata: a test process keeps every APK's `@kotlin.Metadata`, which launches of an app that does not read it
  leave out (translator-and-caches.md, "Kotlin's metadata"): MockK, which brings kotlin-reflect in the test APK only,
  tells an app's suspend function by it, and failed every `coEvery` on one with a concrete argument ("no answer found",
  the continuation matched with `eq`). `MockkTest.aSuspendFunctionOfTheAppIsStubbed`, `theAppsClassesKeepKotlinMetadata`.
- In app code everywhere (the translator): `KeyStore.getDefaultType()` is "BKS", Android's, with Bouncy Castle added
  after the JDK's providers (`KeyStores`), and AES/GCM set up again with the same key and IV is allowed, as Android's
  provider allows it (`Ciphers`: unsafe, but what the app gets on a device); `android.net.ssl.SSLSockets` supports
  the JDK's TLS sockets, so OkHttp's Android platform sets ALPN and offers HTTP/2 (`ShadowSimSSLSockets`);
  `android.net.http.X509TrustManagerExtensions` wraps the JDK's default trust manager, which the framework's refused
  (IllegalArgumentException: it wants Conscrypt's or a `checkServerTrusted(chain, authType, host)` overload; #815):
  a trust manager with that overload is called through it, as on a device (made accessible first: ART's reflection
  calls a public method of a private class, the JVM's refuses), any other is checked with the 2-argument
  check. For a generic authType such as `TLS` the default JDK trust manager reports an unknown type.
  Retry through that same validator with the leaf key's exchange name, including RSA key encipherment
  for a key restricted to it (#920). The same retry follows "KeyUsage does not allow ...": Chromium names `RSA` for every
  server, which the JDK's refuses for a signing-only certificate and Conscrypt does not. The result is the chain from the leaf to the trust anchor, as Conscrypt returns it (pinning code hashes
  it), built with the JDK's PKIX builder over the accepted issuers (`ShadowSimX509TrustManagerExtensions`,
  `TrustManagerExtensionsTest`). Not done: no network security config (the host changes nothing, every host has the
  same trust configuration), no OCSP or certificate transparency checks, no user CAs (`isUserAddedCertificate` is
  false).
**The UiAutomator engine** (`--uia engine`, `-Dapksim.uia=engine`; a prototype, off by default: `--uia classic` is
everything above; docs/uiautomator-engine.md has the design, the measurements and what is not done). `Uia` decides
what UiAutomator otherwise waits for: an idle wait runs the main queue until nothing is due soon, or frames keep
coming while a hash of the accessibility tree (`UiaTree`) has stood still for 250 ms of the app's time, or a tree
still moving has had 1000 ms; with `--realtime-clock` its own waits fast-forward (`RealTimeClock.fastForward`: the
clock moves to the next frame or message without the wall-clock wait, real time's base moved back by what was
skipped), which covers idle waits, the frame wait after a swipe's step and the sleeps UiAutomator paces gestures with
(the translator sends `SystemClock.sleep` in `androidx/test/uiautomator/` classes to `Uia.sleep` with its kind,
gesture or poll; without the engine that is the sleep itself); from a test's first use of UiAutomation
AccessibilityManager is enabled with no service listed, as on a device, and the events views send reach
UiAutomation's listener and executeAndWaitForEvent's filter, the synthesized ones remaining as the fallback; and with
the default clock a poll's sleep gives the app's other threads real time while they are at work (`UiaWorkers`), where
a wait's whole timeout used to pass in a few real milliseconds. The test app's UiAutomator tests with
`--realtime-clock`: 42.1 s classic (19 tests), 8.8 s with the engine (23); the suite's 342 tests pass with it on either
clock. `UiaEngineTest` (CI runs it and the other
UiAutomator tests with `--uia engine -e uiaEngine true`, on both clocks) checks it, and passes on the API 36 emulator.
`-Dapksim.uia.trace=true` prints each idle wait, sleep and event.

Not supported yet: `adb shell am instrument` of a test APK (only of a self-targeting instrumentation, see "adb device"), shell commands that need another process or the Host loop (input, screencap, `am instrument`), and
test-services shell calls. A test that reaches a
server compiled into the app reaches it from here when the Mac is on that network, where an emulator does not;
`--no-network` keeps only localhost (127.0.0.1 and ::1).
The device-difference probe catches framework getters that answer null, a default or an exception where a device gives a real value. One source (`testapks/composeapp/probe/src/shared`, package `dev.apksim.probe`: `DeviceProbe` runs each getter with a 3 s limit on a worker thread that ends, its Looper quit, before the probe returns (a live one keeps `SystemLimits.settled` false), `CommonGetters` the 294 hand-written ones, `Sweep` every system service's getters without arguments and those of the objects an app goes on to, from `SweepList`, which `scripts/gen-probe-sweep.py` writes from android.jar) runs in three contexts: `test` (`DeviceProbeTest#probe`, test app androidTest, skipped without `-e deviceProbe true`, which the scripts pass), and `app` and `activity` (the `:probe` module's app in a running instance, headless, which prints its values and exits). `scripts/gen-device-probe.py -s SERIAL APP TEST PROBE --reboot` makes `testapks/composeapp/device-probe-api37.tsv` (KEY, CONTEXTS, VALUE) from an API 37 emulator with a navigation bar (`hw.mainKeys=no` in the AVD's config.ini, refused without; it installs and uninstalls the three; runs that disagree write nothing), and `scripts/device-probe-check.py APP TEST PROBE [--apksim CMD]` compares apksim's runs with it, null and exceptions first: exit 1 for a difference not in `device-probe-known.tsv` (KEY, CONTEXTS, apksim's value, reason `(a)` can crash or mislead / `(b)` cosmetic or by design) and for a known one that no longer differs, so fixing one means deleting its line or the context it fixed. `device_probe.py` is what the two scripts share. CI's `options` leg runs it in the image (locally under Rosetta about 11 s). docs/conformance.md "Device-difference probe" lists today's differences (332 of 2,154 keys, 55 null or an exception); add a probe there when a getter bites an app.

## Code notes
- `Instrument`, `TestActivities`, `ShadowSimUiAutomation`: `--instrument` test runs, the system server's part of
  them, and UiAutomator (see "Instrumentation tests"). `Bundles`: failure bundles in test runs (`--bundles DIR`).
  `AccessibleWindows`: which windows accessibility reports (UiAutomation, `uiautomator dump`, `nodes`, bundles'
  nodes.txt), as the window manager computes them: top down, a window is left out once touch-modal windows above it
  (any Dialog, a dialog-themed activity, a focusable popup: their touchable region is the whole task) or their frames
  leave none of it uncovered, unless it has the focus. AOSP's `AccessibilityController.computeWindowsForAccessibility`
  (Android SDK sources, `android-33/com/android/server/wm`), down to its bounding-box test (`Region.quickReject`:
  a window inside a hole of what is left still counts, as there). Touch input does not use it (`Host.isTouchThrough`).
  `AccessibleWindows.stack()` is the one window order: WindowManagerGlobal's, in which windows were added, except that
  a sub-window (PopupWindow, attached dialog; `Host.stackSubWindows`, issue 613) sits just above its parent window
  (below it for the media types, by sublayer) and under windows added on top of the parent later, as Host
  draws them and sends touches down; every window list (UiAutomation, dump, `nodes`, bundles) uses it. Sorting by
  window type put a popup opened before a dialog above the dialog. Test app: `apksim://dialogs?open=popupfull|fullpopup`.
