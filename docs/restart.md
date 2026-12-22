# An app that restarts its own process

Some apps restart themselves on purpose: a developer screen switches a feature flag or the backend environment, a
sign-out or a language change wants a clean process. A common pattern is

```kotlin
startActivity(Intent.makeRestartActivityTask(launchIntent.component))   // or NEW_TASK | CLEAR_TASK
Runtime.getRuntime().exit(0)                                            // or System.exit, Process.killProcess(myPid())
```

On a device the activity manager starts a new process for the pending start, and the app comes back cold with its new
settings. apksim does the same: the instance ends and the app is launched again, as a new process, with the same
launch options, in the same data slot. This works for a plain launch, an `apksim serve` session and an `apksim beam`
session (issue 658).

## What counts as a restart

A start of one of the app's own activities that has not landed yet (no activity resumed since), followed within one
second of real time by `System.exit`, `Runtime.exit` or `Process.killProcess(Process.myPid())`
(`Process.sendSignal(myPid, SIGNAL_KILL)` too). The instance says so on stderr before anything else:

```
[apksim] restart: the app started .MainActivity (NEW_TASK|CLEAR_TASK) 2 ms before Runtime.exit(0), restarting its process; launching it again
```

ProcessPhoenix 3 hands its restart intents to a helper activity that kills the original process first. When the
helper starts, apksim treats its first target in the same app as pending. This also works when the main thread
took more than a second to deliver the helper. The new instance still opens at the launcher activity.

An exit with no start before it, or a start that landed before the exit, ends the instance as before, with its
`[apksim] exit N: ...` line. So does every exit in a test run (`--instrument`): there a killed process fails the
instrumentation, as on a device.

## What the new launch keeps, and what it does not

| | |
| --- | --- |
| Launch options | The same command line: device, locale, appearance, features, `--setting`, network options, and so on. |
| App data | The same data slot, with what the app just wrote. `--fresh` is not applied again. |
| Device state kept with the slot | `/sdcard` and the Settings values, as the app left them: `--sdcard-file` and `--setting` seeds are not written again, and `--broadcast` is not sent again. |
| `--data-file` | Written again, over what the app had there: it says how the app starts. Leave it out where the app's own change to that file must survive its restart. |
| Control port | The same number, also one `--control auto` picked. Connections end with the old process: connect again (`drive.py`, `ctl.py` and the MCP server do). The line `[apksim] control port N` is printed again for `auto`. |
| adb port | The same number, also one `--adb auto` or `--adb emulator` picked. |
| Build | The one that ran: also one `adb install` put in place ([adb device](../website/docs/adb-device.md)). |
| Window | A new window where the old one was, in the same window mode. A visible canvas window returns behind other windows without taking focus. A parked one stays in the menu. |
| Activity | The launcher activity, whatever `--activity` said and whichever activity the app started (the line names it). |
| Process | A new one: new `Application`, statics, threads and native libraries. `stats` shows the new `pid` after a warm launch; a cold launch keeps its PID (the JVM replaces itself). |
| Not kept | Anything set over the control channel after the launch (network rules and conditions, `sysfs` values, `logcat on`, a rotation, a clock), and the flight recorder's rings (`--rec`). Set them again once the app is back. |

How long it takes: the test app is back in ~0.25 s when a standby is ready (the usual case once an instance has run
for a second) and ~0.8 s otherwise.

## Loops, and turning it off

- More than three restarts within 60 s is taken for a loop: the fourth ends the instance (or the session) with its
  usual exit line, and the restart line says `not launched again (it restarted 4 times within 60 s)`.
- `--no-relaunch-on-exit`: the exit ends the instance, as it did before apksim launched such apps again. The restart line is still printed, ending
  `not launched again (--no-relaunch-on-exit)`. Use it where a script wants the exit: a crawl, a launch whose exit
  status is the result. `apksim serve` and `apksim beam` take it as an app's launch option, and the MCP server as a
  launch flag.
- Never launched again: a test run, `apksim replay`, a launch recording the network (`--network record`), and a
  launch that ends at its first frame (`--screenshot`).

## In a browser tab (serve and beam)

The session is what launches the app again, so the tab survives: the same session id, the same socket, the viewers'
connections stay open, and the picture continues.

1. The tab gets `d {"restart": N}` (N counts the session's restarts); viewers get `p restarting NAME`. The page shows
   "The app is restarting…" over the last frame.
2. Commands the old instance still owed an answer are answered `error: the app restarted its process`; commands sent
   meanwhile wait and reach the new instance in order.
3. The new instance starts with the session's options as they are now (a device, appearance, locale or font scale the
   tab changed since the start included), in the same data slot.
4. The tab gets `p first frame after N ms`, as at the start (and `c h264|jpeg`, `d {"skin","device"}`, `d {"adb"}`
   again where they apply), and frames from a keyframe.

The session keeps the network inspector's rules and `logcat on` itself and gives them to the new instance before its
first activity (`d {"restart": N, "kept": {"rules": R, "logcat": true}}`; rule ids are new; `/ws?keeprules=0` keeps no rules).
The rest of what the tab set over the socket that no launch option carries is the tab's to send again: `sysfs` values, a rotation other than the link's. The link's deep link
(`open=`) is not opened again.

If the new instance cannot start, the session ends as any other does, saying `the app restarted its process and could
not be launched again: WHY`; a fourth restart within a minute ends it with `the app restarted its process 4 times
within a minute`. A real device (`serve`'s device sessions) restarts the app itself: nothing changes there.

## Checking it

`scripts/restart-check.py APK` (the test app, whose `apksim://exit?kind=restart|restart-kill` screen does the
hand-off): a plain launch cold and from a standby (same control port, launcher activity, a new process, the same data
slot with a file written before the restart, `--fresh` not applied again, the loop guard, `--no-relaunch-on-exit`),
then a serve session and, on a Mac, a beam session (`d {"restart":1}`, frames and the first-frame line again on the
same socket, a new instance, input after it). `ci-smoke.sh` runs the cold case in the Linux image without a control
channel (`exit_kind=restart-once`: the launch after the restart finds the file the first one wrote and exits 7) and
`restart-check.py --serve-url` against its server.

## How it is built

Always a new process, never the same JVM again: only a real exit guarantees the app's threads, native libraries and
statics are gone (`process-death` keeps them). `Restarts` recognises the hand-off and decides; who launches:

- **From a standby (warm launch):** the instance tells the launcher's client (`apksim-client`, the process the shell
  waits for) with a restart message instead of an exit code. The client waits until the instance has gone (it holds
  the data slot and the port), then runs the launcher again with the launch's own arguments. The next standby takes
  it when one is ready.
- **Cold launch:** the JVM is the process the shell waits for, inside its sandbox, so it replaces itself: an `execv`
  of the same `java` with the same arguments (`Standby.relaunch`, `native/standby.c`). The PID, the terminal, the
  scratch folder and the sandbox stay; every descriptor but stdin, stdout and stderr closes at the exec.
- **serve and beam:** the instance is launched with `APKSIM_RELAUNCH=session`: it prints the restart line ending
  `the session launches it again` and exits as it always did. `Session.restart` starts the next instance.

What the new launch keeps travels as `-Dapksim.restart=slot=NAME;control=PORT;at=X:Y;float=on|off;adb=PORT;times=T1:T2` (from the client or
the session in `APKSIM_RESTART`, which the launcher checks and passes on). The slot is taken exactly, waiting up to
10 s for the old instance to let go of it, never another one.
