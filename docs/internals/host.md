# Host: the main loop, activity stack, windows, crashes and exits

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes

- On activity restart, Android's `WindowManagerGlobal.setStoppedState` can wait indefinitely in
  `Handler.runWithScissors` on a secondary window. Its looper can itself need the host clock.
  `ShadowSimWindowManagerGlobal` collects matching roots and their subwindows under the window lock,
  updates local roots immediately and posts to other owners without blocking. A removed root is skipped.
  Cross-thread updates are ordered on their handler but can finish after the activity resumes.
  StackWindowsTest holds the secondary looper behind a latch until the returning activity is visible.

- When an activity finishes, `Host.destroyActivity` also removes windows left attached by the activity.
  Only a window on the current looper can be removed immediately. For another looper,
  an asynchronous handler posts removal to the owner and rechecks the root before removing it. A normal
  `MSG_DIE` left a zero-sized root registered after finish. Calling `doDie` directly from the main
  thread threw `CalledFromWrongThreadException` when a link dispatcher finished with an auxiliary window.
  Instrumented finishes and task clearing share this cleanup. Test teardown observes the same threading rule.
  `StackWindowsTest.secondaryWindowFollowsActivityOnItsOwnLooper` leaves its secondary view attached through
  finish and checks detachment on its owner.

- `Host`: the Android main thread. Activity stack, input dispatch, the frame loop (on the display's vsync, else a 120 Hz grid), and the `--control`
  commands (`runCommand`). A frame is drawn when a shown window is dirty or the shown windows changed (`needsFrame`);
  hidden windows (an activity below the top one) never count, as nothing draws them clean: one left dirty made every
  loop turn draw, 150-400 frames a second on a video screen. It is drawn only on a turn that ran a vsync, or when
  none is pending (a TextureView's new picture): input dispatched at a turn's start dirtied the window, which was
  drawn then and again at the vsync (`frames` counts the frames `held for their vsync`). A vsync asked for since the
  last frame waits for the display's next one, and while a timed drag (`swipe ... MS`) runs the loop turns at each
  vsync and sends the move there, as a device consumes batched touch input in the vsync's frame (after a long turn with
  the moves missed meanwhile as its history: Compose's velocity tracker takes 40 ms without a sample for a finger that
  stopped, and one slow turn at the end of a swipe left the list where it was let go. With the image held to 0.6 of a
  core, 500 px in 300 ms scrolled 484, 5336 and 8394 px before, and 740 to 804 in 12 swipes since); other input goes
  out 7 ms apart, and scripted input that queued up meanwhile is batched as a device's input dispatcher does
  (`mergeQueued`, issue 450): consecutive queued `touch move`s go out as the newest, consecutive `wheel`s at one point
  as their sum, nothing else is merged or reordered (`stats` inputMerged counts them; `scripts/input-merge-check.py`).
  The same queue holds the place of an `open` behind the input sent before it (`AFTER_INPUT`), and Back, keys and text at
  its head wait for a new activity's first layout (`windowTakes`; issue 1178, control-commands.md).
  A burst sent with no time between its moves is therefore a down, a few moves (1-10 of 200 measured, whichever were queued at each dispatch) and an up, and its fling follows from those few, backwards when they bunch at the end: pace moves for a real drag. When nothing is wanted (no frame, no input for 100 ms, no command or `settle`), it sleeps in
  Robolectric's `ShadowPausedLooper.poll` until the next main-queue message is due, at most 250 ms (cold `-Dapksim.idleSleepMaxMs`, previously 40 ms; capped to 40 ms while `controls.busy()` has a permission/biometric/picker/sign-in prompt; waking catches up the clock before input/`stats` so idle CPU drops ~54%, 2.46% -> 1.05-1.22%, with no clock drift): a post to the main
  queue ends it, as do `Control.submit` and window input (`apksim-input-wait` thread); `-Dapksim.idleSleep=false`
  keeps the old 2 ms poll. While MediaCodec has received video input in the last 500 ms, `idleWait` caps the
  sleep at 8 ms. ExoPlayer's timed work runs on another looper whose deadlines the main queue cannot see.
  A 250 ms clock jump between pictures made the player drop late frames (#859, media.md). A paused player
  can retain its codec indefinitely, so an open codec alone does not keep the loop waking.
  `Host.Memory`: once the screen has been still for 2 s and the footprint has grown by
  cold `-Dapksim.idleGcMB` (64, lowered from 256) since the last check, GPU/HWUI caches are trimmed (`TRIM_MEMORY_UI_HIDDEN`) and a full collection runs then (HotSpot does not count native memory);
  when the Mac's memory pressure rises above normal GpuBitmaps' caches, pooled Metal render targets (`GpuNative.trimPools`) and HWUI caches (`HardwareRenderer.trimMemory(TRIM_MEMORY_COMPLETE)`) go and a collection runs at once, and a
  standby quits (`Footprint.pressure`); not during a launch, and not for a level that was already there when the
  instance started (launch.md "Launches on a busy machine"). Once the screen has been still for 3 s (`-Dapksim.idleTrimMs`, 0 for never) idle GPU/HWUI caches (`TRIM_MEMORY_UI_HIDDEN`; cold `-Dapksim.idleGpuTrim=false` disables) and the heap's
  unused pages go back to the system (`HeapTrim`, launch.md), again whenever the footprint has grown 16 MB past what
  the last trim left, at most every 10 s; the next frame or input ends it. Before (2026-11-07), slow drags drew ~170 frames a second at 120 Hz, a third never shown
  (`-Dapksim.offVsyncFrames=true` restores it). Without a window, `vsync PERIOD_US SHIFT_US` (sent by serve's page
  twice a second) makes a viewer's display the vsync to follow (`SimWindow.remoteVsync`) until 1.5 s pass without
  one. The first frame waits for the bottom window that is
  shown and sized to be laid out (`laidOut`), not for the bottom one: an app's overlay added before its activity and
  never sized (0x0) kept the screen black for good (issue 83). A touch goes to the top window it lands in, or on past one that is not touch-modal, as
  InputDispatcher decides: a window is touch-modal only when it is focusable and lacks FLAG_NOT_TOUCH_MODAL, so a
  non-focusable popup (a slider's value tooltip) takes only touches inside it (`isTouchThrough`). On a DOWN, each visible, touchable window above the target that has FLAG_WATCH_OUTSIDE_TOUCH and does not contain the point gets an ACTION_OUTSIDE in its own coordinates (`sendOutsideTouches`, as InputDispatcher does), so Compose popups dismiss on an outside tap. A touch event's
  raw coordinates are the screen's and x/y the window's, as a device delivers them (Compose reads the raw ones).
  Host places windows itself (`position`, as AOSP's `WindowLayout.computeFrames`: gravity, offsets and margins with
  `Gravity.apply` in the parent frame, then `Gravity.applyDisplay` on the display frame; the display frame is the
  display less the insets of the bars the window fits and that show (`getFitInsetsTypes`/`Sides`, bar sizes from
  Robolectric's `SystemUi` through `SystemBars.fitInsets`: a dialog stays off the bars, an edge-to-edge activity
  window does not), the parent frame that, or for a sub-window (a PopupWindow) without FLAG_LAYOUT_IN_SCREEN the
  window it is attached to; FLAG_LAYOUT_NO_LIMITS (a popup with clipping off) is not kept on the display; the
  attributes are ViewRootImpl's `mWindowAttributes`, adjusted for compatibility (FLAG_LAYOUT_IN_SCREEN and the
  translucent and legacy layout flags drop bars from the fitted types), as Robolectric sizes the frame from them;
  issue 506: a BOTTOM-gravity dialog sat over the navigation bar; not done: the cutout's safe area, an IME-inset
  parent, multi-window. Test app: `apksim://floating?popup=1|offscreen` (a PopupWindow on a window at 91,733:
  139,833, or -9,833 with clipping off) and `apksim://dialogs?open=inscreen` (0,0 822x1734). An axis with no gravity (NO_GRAVITY, a window's default) is centred; Robolectric's window session
  gives a window that is not full-screen its measured size placed inside the bars' insets, not where the window
  manager would; before issue 506 the display's size at lp.x/lp.y), and tells their views: `ShadowSimViewRootImpl`
  moves the frame a relayout gives to that place, and `syncWindowPositions` each loop turn, so AttachInfo's window
  position (getLocationOnScreen, boundsInScreen, Compose's window position) is where the window is drawn. Before, a
  centred dialog's views thought they were at the top left, and `nodes`, `tap-text` and UiAutomator missed them.
  A start that a running activity takes itself is delivered to its onNewIntent, not stacked (`Host.deliverToRunning`,
  issue 336: singleTask/singleInstance, singleTop on top, CLEAR_TOP with SINGLE_TOP or a non-standard mode; those
  above it finish; not a start for a result, which stacks as before. Starts that finish activities, which stayed
  stopped with their windows up (`adb-check.py` checks each): NEW_TASK | CLEAR_TASK starts a new instance and
  finishes every activity that was in the stack (issue 892: one more per app restart); CLEAR_TOP alone on a standard
  activity finishes it and those above it, then makes it again; a no-history activity (FLAG_ACTIVITY_NO_HISTORY or
  android:noHistory) finishes once an opaque start covers it (a see-through one leaves it paused). Not done: one
  stopped later (`home`, or an opaque start over the see-through one), which a device also finishes; `ci-smoke.sh` checks it on `apksim://signin`; an activity that finishes in onCreate, a redirect trampoline, is not arranged in `Host.start`, so the one below stays paused until the pending start's onNewIntent, issue 435: `apksim://signin?strict=1` cancels on a resume with no callback).
  The stack is kept as a device's activity manager keeps it (`Host.arrange`, where every
  path that changes it ends: start, finish (of the top or of one below it), `home`/`resume`, configuration changes,
  `recreate`, `process-death`, test runs' launches): the top resumed; below it, while everything above is translucent or floating (a
  dialog-themed activity: the test app's `FloatingActivity`, `apksim://floating`), paused and visible; the rest
  stopped with their windows hidden, so only what a device shows draws and takes touches. A visible activity with
  no window (recreated or rebuilt while stopped: Robolectric's recreate leaves it detached, and resumed whatever it
  was) gets one, windows are put in the stack's order, and the top has the focus. An activity's dialogs
  and popups hide with it (a destroyed activity's leaked ones are removed: `Host.destroyActivity`, as
  `WindowManagerGlobal.closeAll`, issue 614; not for configuration-change recreates), and a hidden window is
  FLAG_NOT_TOUCHABLE meanwhile (Robolectric's UiAutomation injection reads only that, and ranks dialogs above every
  activity window). Before, a rotation left the whole stack resumed,
  and finishing the top of a recreated stack left nothing on screen. In test runs a finish only brings activities
  up (a test may have launched several side by side), and UiDevice rotation restores each activity's own state
  (Robolectric's instrumentation recreates ActivityScenario's activities itself on `setQualifiers`).
- Both plain Back and gesture preview use `keyTarget` before querying a window's back dispatcher. The last root
  can be a hidden, empty or non-focusable overlay with a callback of its own. Sending Back there could leave
  the activity below resumed. A visible, sized, focusable dialog still takes priority over the activity.
  `scripts/overlay-input-check.py` opens a detail under a full overlay and closes it by both routes.
- `Host.recordIfRunning` (issue 1079): a window's display list is recorded at the end of its traversal, where
  ViewRootImpl draws it (`ShadowSimViewRootImpl.draw`), so its views' draw code runs inside the Choreographer's frame. On a device
  the whole frame (callbacks, measure, layout, draw) is one message of the main looper, before any the frame posted. The
  loop renders only once the looper has nothing due, and the recording used to happen there, after those messages:
  Compose lays out a node whose size cannot change its window's in the draw (`AndroidComposeView.dispatchDraw`; a text
  field in a fixed-size `ComposeView`), so an effect the recomposition started read the `TextLayoutResult` of the text
  before, and `getCursorRect` threw. A View's `onDraw` came after a message posted beside its `invalidate()` too.
  `Host.render` still rasterizes in the loop, and shows a window as its traversal recorded it (`HwRenderer.recording`), even
  when it is dirty again: a view that invalidates itself in `onDraw`, or from a message its `onDraw` posts, would
  otherwise draw twice a frame. That change has the next vsync's traversal. A window dirtied outside a traversal is
  recorded by `render` as before. Checked by `scripts/frame-order-check.sh` on `apksim://frame-order` (`ci-smoke.sh`) and, in
  a test run, which always drew in the traversal, by `FrameOrderTest`. Not compared with a device here: the issue's log
  from an emulator gives the order for the text. A message that removes, moves or hides a view before the loop renders
  discards that view's display list, which the recording refers to: the frame had a hole where the view was, and the
  rest of the window as before the message. `View.cleanupDraw` tells `ViewRootImpl.cancelInvalidate`, and through it
  `HwRenderer.lost`, so `render` records that window again: the change shows one frame early, and the views it dirtied
  draw a second time in that frame, as before 1079. A device shows the frame as it was before the message. A Compose layer
  released in such a message (a composition disposed) is the same: `GpuRenderNode.discardDisplayList`, which app code's
  `new RenderNode` gets, marks every window recorded and not yet shown, since a node does not know its window (`?move=layer`).
  In a session over the test app's tabs, scrolls, a popup and a bottom sheet (~1,470 frames) no such message came, so no window was
  recorded twice. Anything that hears of a frame from its view's `draw()` is now told before the messages posted earlier
  in that frame: `ShadowSimSurfaceView` notified its callbacks there and does so before the draw instead (media.md).
- `Host.dispatchOnDraw`: each window about to be drawn (in its traversal, or by `render`) gets `ViewTreeObserver.dispatchOnDraw`, as from
  ViewRootImpl.draw, which never reaches its own call here (its surface is not valid). Without it `OnDrawListener`s
  never ran, and androidx's ComponentActivity, whose `FullyDrawnReporter` (`ReportDrawnWhen`) waits for one, never
  called `reportFullyDrawn`. Running instances only: a test run does not draw frames through Host. Checked by
  `apksim://fullydrawn` (`baseline-profile-check.py`).
- `TestActivities.ShadowSimActivity.recreate` (running instances only; test runs keep Robolectric's):
  `Activity.recreate()` relaunches the activity as the `recreate` command does, through a configuration change on
  that one activity (`Host.recreate`, `DeviceControls.recreate`), then `Host.arrange`. Robolectric's own
  `ActivityController.recreate()` leaves the new window detached and then waits for its focus, so even one call
  threw a NullPointerException in `windowFocusChanged` and ended the app (issue 410: an in-app theme switch).
  Calls while one is pending for that activity are one relaunch, as on a device, and relaunches run one at a time
  (`runRecreate`: one asked for while another runs, the new activity's own from onCreate included, waits in a queue
  and is posted once that one is done; an activity destroyed since it asked is skipped). The test app's
  `apksim://recreate` (`RecreateActivity`: "Recreate twice", "Recreate from onCreate", "recreate: instances N, live
  1") is checked in `ci-smoke.sh`. The relaunched activity is made through the app's `AppComponentFactory` on API 28+,
  as at launch, so a constructor-injected one survives it (issue 867: apksim's `ActivityController`; the test app's
  `apksim://injected`, checked across `size` and `recreate` in `ci-smoke.sh`).
- `TimeTick`: ACTION_TIME_TICK (registered receivers only) from Host's loop at each minute of `SimClock`'s clock; not under `--snapshot` (issue 109).
- `Crashes`: uncaught exceptions in running instances, as RuntimeInit's KillApplicationHandler (issue 104). The JVM
  had no default handler, so ThreadGroup printed "Exception in thread" and the app ran on: kotlinx.coroutines hands a
  coroutine's exception to the thread's handler itself (traced: `propagateExceptionFinalResort`, ThreadGroup, no
  default; AndroidExceptionPreHandler does nothing past API 27), and a crash reporter passing it on to the handler it
  found (none) left nothing at all. Main sets `KillApplication` as the default before any app code: `E
  AndroidRuntime: FATAL EXCEPTION: <thread>` (the main looper's is `main`), `Process: PKG, PID: N` and the stack through
  android.util.Log (`adb logcat`; stderr too when logcat is off), then exit 10 (RuntimeInit's System.exit(10); warm,
  the client's). An app's own default handler replaces it, as on a device; one that passes the exception on reaches
  it. An exception leaving the main looper (Host's loop, the first activity's start, the Application's construction,
  attachBaseContext and onCreate (SimRunner, TestActivities), and app code a command's lifecycle transition runs:
  `Crashes.app` around restart, recreate, process-death, configuration changes, home/resume, memory, `Host.arrange`;
  the command, menu item or adb shell call is answered `error: app crashed: ...` first; a command's bad arguments stay
  `error:`/usage answers) is logged
  first, as the device's pre-handler does, then goes to the thread's handler, and the process ends even if that
  returns (the main thread is dead on a device). Not a device's: an app thread whose exception reaches the app's own
  non-passing handler is not logged (no pre-handler for JVM-dispatched exceptions). apksim's own threads (every thread
  apksim starts is named `apksim-...`: keep it so for new ones) are printed and end alone, as before; every other
  thread is the app's (not judged by the exception's stack, which may be a JDK one or have none). The adb log's tee is
  put back in front of ShadowLog.stream before logging, and stderr gets the crash whenever Log.e failed. `--jvm -Dapksim.crashes=log` logs and runs on (the
  main loop too), to look at a broken screen. Logging and each cleanup step are best-effort (an OutOfMemoryError may
  be the crash) and `Standby.haltNow` always halts with 10, the client told first; `-Dapksim.crashTest.failCleanup=true`
  makes the cache save throw, to check it. Test runs install nothing: AndroidJUnitRunner's handler
  (MonitoringInstrumentation's, set in its onCreate) logs and the test goes on (`UncaughtExceptionTest`).
- Fatal signals (a JVM crash in native code, issue 523): the launcher gives every launch that is not serve's or beam's
  `-XX:ErrorFile=STATE/tmp/PID/hs_err_pid%p.log` (its scratch: writable under the sandbox, kept until the next launch's
  sweep, which also covers a warm launch's standby, whose PID is the instance's) and `-XX:OnError` running `apksim
  --crash-summary FILE 134` (awk only, inside the JVM's crash handler, after the report is written): stderr gets
  `[apksim] exit 134: native crash: SIGSEGV in LIBRARY (FUNCTION)`, the first 15 lines of the report's `Native frames:`
  and `Java frames:`, and the report's path. It also prints the first `siginfo:` line with `si_addr` mapped through
  `elf-modules` when possible (issue 848). `CrashCheck` covers a fault in a different library from the instruction. A fault within 64 KB of the report's `sp`, in the guard pages at the low end of its `Stack:` range, is worded `native crash: stack overflow (SIGBUS) in ...` by both (issue 876; native.md "Stack overflows in ELF code").
  134 is the abort() the JVM ends with (a launch with core dumps disabled
  would end 1; serve's, which sets `APKSIM_NO_CORE`, reads the report itself in `Session.explainExit`, as beam does
  from its scratch, and words its end message and log the same way: `Crash.hsErrReason`). A warm launch's client
  exits 134 as well. A signal HotSpot does not handle (SIGKILL) leaves no report, and a native abort
  has `bionic.c`'s line instead (which stays silent after a summary: the summary leaves `crash-reported` in the scratch
  folder, `APKSIM_SCRATCH`, and the abort handler looks for it, since HotSpot ends a fatal error with abort()). The hook
  is set only when ROOT and STATE are made of `A-Za-z0-9_./+@:,=-` (OnError goes through `sh -c`; HotSpot expands `%`).
  An address in a library the ELF loader mapped is anonymous memory to the JVM (a bare `C  0x0000007000004608`): the
  loader appends `BASE SIZE lib/ABI/NAME.so` to `APKSIM_SCRATCH/elf-modules` as each library loads, and the summary
  names the address `lib/arm64-v8a/NAME.so+0xOFFSET` (checked by a library whose JNI function writes through NULL).
  With an APK library in the crash it also prints the last missing functions native code called (three at most, the
  last one first) and the imports nothing implements of the crashing library and of the one that imports the last one called, from
  `elf-called` (mapped memory, so a call costs no file write) and `elf-missing` (`native/crashnotes.c`, beside `elf-modules`); and on any crash this run's known gaps
  (`known-gaps`, written by `KnownGaps`). A call before the crash is a lead, not proof: another thread may have made it.
  If the app had not drawn yet (no `first-frame` file), such a crash also suggests `--engine droidsim` (launch.md "Other engines").
  SIGSYS, which HotSpot does not handle, ended the process with no line (issue 914: a library's own Linux system call;
  macOS takes the call's number from x16, where Linux code leaves anything). `crashnotes.c` handles it on
  macOS: `[apksim] exit 134: native crash: SIGSYS in lib/arm64-v8a/NAME.so+0xOFFSET: the library makes Linux system calls
  itself ...`, the known gaps, then `abort()`, so the status is 134 cold and warm (before, 140 cold). Go's, `svc #0` in the library's code,
  are rewritten at load and answered (native.md "Libraries that make their own system calls"); this is what is left,
  an `svc` with another number or in code made at run time, and one whose x16 happens to hold a macOS number still does something else unseen.
  Serve's and beam's reports are read by Java without that list: an app library's frame there is still an address. No flight-recorder bundle is written for a JVM crash (nothing is left to write
  it: only Java crashes, `Crashes`, save one). Checked by `kill -SEGV` of an instance (cold, warm, serve).
- `Watchdog` (`--timeout SEC`: 124; `--anr-timeout N`, default 5, 0 off: 11 with every thread's stack, docs/exit-statuses.md):
  `Host`'s loop calls `Watchdog.turn(firstFrame)` at a turn's start and after `pace`, and `idle()` before `pace` parks, so a thread
  waiting for a message is never late; `hold()`/`release()` bracket the host-owned commands (`Watchdog.hostOwned`: shot,
  wshot, record, rec, memory, selftest, diff, debug). A `settle`/`wait-tree`/`wait until` is answered between turns, so no hold. Off
  with `--debug` (`-Dapksim.debugInfo`) and a `jdwp` `--jvm` (the launcher adds `-Dapksim.anrTimeout=0`); at least 30 s
  through the whole turn that draws the first frame (#952, cold translation runs on the main thread). Ends with `Standby.haltNow` (no lock the stuck
  thread may hold). Both are read after the hand-off, so warm launches take them. Checked by
  `scripts/check-exit-statuses.sh` (which also holds the exit line of a crash over a library that did not load to that library's reason) on the test app's `apksim://anr?kind=sleep|spin&ms=N` and a first screenshot blocked on a pipe for 2 s with a 1 s limit.
- `Exits`: why a running instance ends, one `[apksim] exit N: REASON` line on stderr for every way (issue 116: a
  process ended 0 with nothing in the log). The last activity finishing names it and the call, with the stack of
  the code that made it (`finish`, `finishAffinity`, `finishAndRemoveTask` shadows in `TestActivities.ShadowSimActivity`,
  back included); the window closing, `quit`, `--exit-after-first-frame`, the launcher's client going away (130) and
  crashes (10) say so. Host's loop ends only once no activity has been left for `Exits.LINGER_MS` (1 s) of real
  time, the app running meanwhile: a device's process lingers, and a hand-off that finished first and started the
  next activity from a posted message or coroutine exited 0 before it landed. The app's own `System.exit`,
  `Runtime.exit` and `Runtime.halt` go here through the translator: logged with the code and caller, and that code
  reaches a warm launch's client (the standby's shutdown hook sent 0 for every exit, and a halt sent nothing: 134).
  `Process.killProcess(myPid())` and `sendSignal(myPid, SIGNAL_KILL)` end a running instance with 137, as a device
  kills the process (Robolectric only recorded the pid and the app ran on; test runs keep that). The test app's
  `apksim://exit?kind=finish|affinity|handoff|exit|halt|kill|restart|restart-kill` does each (`ci-smoke.sh`). An exit or kill within 1 s of a start of one of the app's activities that has not landed yet (no resume since) is the app restarting its process (`Restarts`, issue 658: ProcessPhoenix and the like): `[apksim] restart: the app started .Act (NEW_TASK|CLEAR_TASK) N ms before CALL, restarting its process; ...` comes first, and the app is launched again as a new process (docs/restart.md; "An app's restart" below). Running instances only. `-Dapksim.traceExit=true`
  still prints every thread's stack at a JVM shutdown.
- `ShadowSimProcess` (test runs too; `Exits.ShadowKillableProcess` extends it): `Process.myPid()`, the running process's
  entry and `Os.getpid()` are this process's pid, as native getpid() says (they were 0), and the four start times are
  SystemClock's at the launch (0 made a startup SDK report the uptime as a cold start). Set at the start of
  `setUpApplicationState`, so a warm launch's are its own and not the standby's, and before the first permission is granted: Robolectric keeps
  grants by pid. `/proc/PID/cmdline` of that pid (or `self`), opened by an app's `File`, `FileInputStream` or `FileReader` of a String, is a file with the
  process's name (`SysFiles.map`; on a Mac libdevicepaths): crash SDKs tell the main process by it, and in the Linux image it named the JVM. Native code there
  still reads the JVM's. `stat`, `status` and the rest: storage-and-device.md "`/proc`". `getElapsedCpuTime` is read when asked (about 10 ms the first time, then 0.1 ms) and includes the JVM's start, a
  standby's too: what apps use is a difference.
- Screenshot tests (docs/snapshots.md): `Snapshot` (`--snapshot`: CPU-only drawing, carets drawn and not
  blinking; headless running instances' carets are steady too, `-Dapksim.caretBlink=true|false` decides for any running instance, read when a caret is made, on the launcher's warm list), `SimClock` (`clock`, `--clock`), `ImageDiff` (`diff`), and in `Host` the
  `settle` idle signal and `restart`.
- `ShadowSimMagnifier` leaves the floating lens hidden. Android's two-coordinate `show` calls the four-coordinate
  overload, which the shadow skips. Without a compositor the popup's buffer queue returns a null surface, so
  dismissing it after a failed pixel copy used to crash text selection. Checked by `apksim://exit?kind=magnifier`.
- `ShadowFastRipple`: forces the SOLID ripple with software animation. The patterned ripple's per-pixel shader
  cost ~15 ms a frame, and its render-thread animation never finished, because there is no native looper.
- `ShadowUiThreadVectorAnimations` (running instances only): an AnimatedVectorDrawable (a framework indeterminate
  ProgressBar's spinner, checkbox and switch transitions) animates on AOSP's UI-thread animator, as the framework
  does for a software canvas. Its render-thread animator advanced only in frames the main thread drew anyway (HWUI
  has no render-thread vsync here), so a spinner turned for ~250 ms after its screen opened and then stood still,
  and `settle` answered "settled" (found by `idle-zoo-check.py`'s `progress`). The shadow is on
  `VectorDrawableAnimatorRT`'s start/reverse, which switch the drawable over (`forceAnimationOnUI`) before it has
  started: a shadow on AnimatedVectorDrawable itself made its natives, bound straight to libandroid_runtime, answer
  0. A ProgressBar stops its animation once not visible, so a stopped activity's spinner draws nothing. `settle`
  names what wants a frame when it can (`Host.frameWantedBy`: "a spinning ProgressBar #id at X,Y", else the
  running animators). Test runs keep Robolectric's behaviour; `-Dapksim.uiVectorAnimations=false` turns it off (launches cold).
  `ci-smoke.sh` checks the spinner keeps `settle` from answering.
- `ShadowRepeatingAnimator`: a ValueAnimator's `INFINITE` repeat count is kept in running instances and with
  `--realtime-clock`, where frames come at vsyncs. Robolectric's shadow makes it 1, so an endless View animation
  stopped after two cycles. Default test runs keep that cap: their unpaused Choreographer would never let the looper
  go idle. `-Dapksim.repeatForever=false` keeps the cap everywhere (docs/conformance.md, cause 4).
- ProcessPhoenix 3 runs its helper activity in a second process on Android. Here its first call to kill the old
  process ends the helper too. `Host.start` calls `Restarts.beforeCreate` to record the first target it carries
  when the PID matches, even if the original start of the helper has expired. The test app's `apksim://exit?kind=phoenix`
  delays delivery past one second. The smoke test uses a marker file to check that the launcher came back.
- **An app's restart** (`Restarts`, issue 658, docs/restart.md): `Restarts.started` (every `execStartActivity` of one
  of the app's activities) and `resumed` keep the last start that has not landed; `Exits.appExit`/`killed` call
  `Restarts.exiting(CALL)` before the exit line. Within 1 s of such a start it prints the restart line and, by
  `-Dapksim.relaunch`: nothing more for `off` (`--no-relaunch-on-exit`) and `session` (serve and beam set
  `APKSIM_RELAUNCH=session`; `Session.restart` launches the next instance, serve-and-beam.md), else `Standby.relaunch`:
  an adopted standby sends the client `R` + the state and halts (launch.md "Warm launches"), a cold JVM `execv`s the same
  `java` with its own input arguments (RuntimeMXBean), class path and `Main.launchArgs`, plus `-Dapksim.restart=STATE`
  (`nativeExec` in standby.c sets FD_CLOEXEC on every descriptor from 3 up, clears the signal mask and sets APKSIM_T0,
  so Timing counts from the restart). No shutdown hooks run on either path: what they would save is flushed first
  (`SlotDevice`, `ClassCache`, `Net`). STATE is `slot=NAME;control=PORT;at=X:Y;shown=1;float=on|off;adb=PORT;times=T1:T2`, with `update=ID` ahead of it once `adb install` put another build in place and `fds=N:N` after it for the adb sockets handed over (adb.md) (the launcher passes
  `APKSIM_RESTART` on only if it is made of `[a-z0-9=;:.-]`): `Storage.dataDir` takes exactly that slot (waiting up to
  10 s for its lock, and refusing one outside the launch's `--data-slots` name), `Host` skips `--fresh`, `SlotDevice`
  the `--sdcard-file` and `--setting` seeds (not `--data-file`, written again), `LaunchBroadcasts` its broadcasts, `AppInfo` `--activity`, `Main` binds the
  kept control port for `--control auto` and adb port for `--adb auto` and `emulator` (any port if it was taken meanwhile) and `SimWindow` opens at the old content
  origin (`nativeRestartPlacement` and `nativeSetOpenOrigin`, subject to screen limits. Only a visible canvas
  window sets `shown=1` and comes back in the background without activation). More than `Restarts.MAX` (3)
  restarts within 60 s, `apksim replay`, `--network record` and first-frame launches are not launched again. Checked:
  `scripts/restart-check.py` (cold and warm on the Mac: same port, PID kept cold and new warm, slot and a file kept
  under `--fresh`, the guard, the opt-out; a windowed launch by hand: `at=512:65` carried over two restarts) and
  ci-smoke's `restart-once`. Not done: the started intent is only named (the launcher intent is what starts); control
  state set after the launch is not replayed; the flight recorder starts empty; crawl.py
  and fleet.py treat the relaunched app as the same instance without knowing it restarted.

## Rules
- Robolectric's looper clock has **1 ms resolution and drops fractions**. Always advance by whole ms (see
  `Host.run`).
- **Nothing but Host's loop may move the clock in a running instance.** Robolectric's SystemClock.sleep moves it by
  the time asked and returns at once, from any thread; Host never gives that time back, so app timers fire early by
  as much, and a worker polling with SystemClock.sleep raced the clock minutes ahead (an app's 10-minute inactivity
  CountDownTimer fired after ~30 s, most likely this). `ShadowRealSleep` makes it a real sleep outside test runs; on the main thread it also moves the clock by the time
  slept (Host's loop cannot meanwhile, and a deadline loop there would never end), which Host then does not add again. `stats` clockAheadMs
  shows drift; `scripts/timer-check.py` checks it.
- Vsync uses `ShadowChoreographer.setPaused(true)` + frame delay 1 ms. The loop only advances the clock to 120 Hz
  grid lines while a frame is wanted (`lineAtOrBefore`). Unpaused Robolectric vsync spins forever on infinite
  animations. So `Host.run` pauses it before anything there runs the main queue: `setQualifiers` does (Robolectric's
  `changeDisplay` ends in `idle()`), and an Application whose onCreate had posted a frame callback that posts itself
  again (a performance SDK's frame-rate monitor) kept the launch there for good, a black window and one busy core
  (issue 1149; checked cold and warm with the test app's `frame_monitor` feature, test-app.md, and through `recreate`,
  `process-death`, a rotation and a dark-mode switch, which find it paused). Nothing between onCreate and `Host.run`
  runs the queue. A standby's warm-up does with it unpaused, but holds no app code. Test runs without
  `--realtime-clock` still hang on such an app (instrumentation-tests.md). Line k is at k * 1000 / hz ms rounded down, and `ms * hz / 1000` rounded down is not its inverse (8 ms
  gives line 0): until 2026-11-05 the loop took the line it stood on for the one before, waited for a line already
  passed, and spun the main thread for the rest of every frame (a core, headless, whenever anything animated).
  `lineAtOrBefore(ms, hz)`/`lineAfter` are exact for every rate (checked for 1-120 Hz). On the 120 Hz grid, `paceInner`
  aligns real-time wakes to the exact nanosecond grid (`k * 1e9 / 120`, avoiding the 9 ms quantization step while the
  looper clock still advances whole ms) and uses `parkPrecisely` (kernel park for most of the interval, finishing the
  last ~0.25 ms without macOS's ~0.5-1.5 ms timer-coalescing overshoot) while animating.
- Phone, foldable and tablet report a 24 dp status bar (taller for a top cutout) and 24 dp gesture-nav inset (Robolectric's `SystemUi`, set
  in `SystemBars.apply`; desktop and TV have none; `--status-bar`/`--nav-bar` and `bars` override it per bar, and a bar
  the app hides reports 0), and `useDeviceGestureThresholds` replaces Robolectric's 16 dp touch slop with the framework's 8 dp.
  Without them layouts sat 26 px higher and every drag scrolled 16 px short of the emulator.
- WindowMetrics' insets (`currentWindowMetrics.windowInsets`, `maximumWindowMetrics`) have the same bars and the skin's cutout
  as the window's root insets, hidden bars too (`ShadowSimWindowMetricsController`, `SystemBars.into`): Robolectric's window
  manager leaves them empty from API 33 on. Made only when an app asks for the insets; other displays have none. A test
  run has no bars, so none there either (`DisplayDetailsTest`).
- The default display's DisplayInfo (`org.robolectric.shadows.ShadowSimDisplayManagerGlobal`, in Robolectric's package
  because `addDisplay` and `changeDisplay` are package-private): mode id 1 (0 means "no preference" in
  `preferredDisplayModeId`), HDR capabilities with no HDR type, type INTERNAL, FLAG_SECURE, FLAG_SUPPORTS_PROTECTED_BUFFERS and
  FLAG_TRUSTED, the vsync offset and presentation deadline of the emulator. Each DisplayInfo is completed on its way in, so no
  listener hears of an extra change and a standby has done it before the launch; flags are added once, and only
  missing values are filled, so what a test sets through `ShadowDisplay` stays. `Display.getShape` is made when asked
  (`SkinShape.shape`: the skin's rounded rectangle, a watch's circle, else the rectangle). Not simulated: product information and the
  display topology (null, as their documentation allows), HDR output, a mode to switch to (the one mode says 60 Hz, whatever the frame rate is).
