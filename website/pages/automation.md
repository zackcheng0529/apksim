---
description: "Drive a running Android app from scripts over a line-based control port: taps, text, screenshots, the accessibility tree, device settings and parallel fleets."
title: "Script and automate Android apps: control commands"
---

<div class="page-hero" markdown>

# Automation &amp; control channel

<p class="sim-lead">Start any instance with <code>--control PORT</code> (or <code>auto</code>) to drive it over a simple, line-based TCP protocol — one command per line, one reply per line.</p>

<div class="sim-pills">
<span class="sim-pill">drive.py · single instance</span>
<span class="sim-pill">ctl.py · simctl-style CLI</span>
<span class="sim-pill">fleet.py · parallel runs</span>
<span class="sim-pill">Accessibility tree &amp; settle</span>
</div>

</div>

## Three ways to drive instances

=== "By port (`drive.py`)"

    ```bash
    apksim --control 7400 app.apk &
    scripts/drive.py 7400 'tap 720 1690' 'wait 1000' 'shot /tmp/home.png' 'quit'
    ```

=== "By running instance (`ctl.py`)"

    ```bash
    scripts/ctl.py list                                                      # list active instances
    scripts/ctl.py @myapp appearance dark ';' wait 500 ';' shot /tmp/dark.png
    scripts/ctl.py apps                                                      # list apps with stored data
    scripts/ctl.py container com.example.app                                 # show app data folder
    scripts/ctl.py erase com.example.app                                     # wipe app data
    ```

=== "Many instances at once (`fleet.py`)"

    ```bash
    scripts/fleet.py 16 app.apk -- 'tap-text Trips' 'until 3000 Tokyo' 'shot /tmp/out.png'
    ```

    Launches `N` headless instances in parallel, drives each through the same script, and reports pass/fail status and memory usage. See [Parallel runs](parallel.md).

!!! info "Before you script"

    - **Coordinates** are in device pixels (the default phone is `822 × 1782`). Use `nodes` to inspect bounds or `tap-text TEXT` to tap by label: a whole text or description, else a whole line of one, else a field's hint.
    - **Relative paths** resolve against the launch's working directory.
    - **macOS sandbox paths:** `shot` and `record` can write to `/tmp` (anywhere outside `$HOME`) or inside apksim's state folder (`~/Library/Application Support/apksim` for an installed release on a Mac). Other paths under `$HOME` return `error:`.
    - **Errors are non-fatal:** a failing command replies `error: ...` and leaves the app running.

## Command reference

| Category | Commands |
|---|---|
| **Input** | `tap X Y`, `tap-text TEXT`, `swipe X1 Y1 X2 Y2 [ms]` (flings), `drag X1 Y1 X2 Y2 [ms]` (no fling), `pinch CX CY FROM TO [ms]`, `wheel X Y AMOUNT`, `type TEXT`, `key NAME [count] [ctrl\|shift\|alt\|meta\|numlock\|capslock]`, `back`, `paste`, `autofill fill Label=value&...&submit=Button` (signs in by the fields' labels; URL-encoded, values never logged), `autofill` (where it is) |
| **Watch** | `ambient on [burnin] [lowbit]`, `ambient off` (resumed activities using the wearable shared library or Wear Compose's `rememberAmbientModeManager()` receive transitions and minute updates while ambient) |
| **Device &amp; window** | `device [NAME\|WxH[@d]]`, `fold [open\|half\|closed\|toggle\|angle DEG]`, `skin [NAME\|off]`, `size WxH`, `window WxH`, `window click X Y`, `window front\|show\|background\|minimize\|hide`, `window float on\|off\|toggle`, `rotate left\|right\|portrait\|landscape`, `zoom actual\|fit\|in\|out`, `home` / `resume`, `lock` / `unlock` |
| **Settings** | `appearance dark\|light\|toggle`, `locale TAG`, `fontscale N\|+\|-`, `timezone [ZONE]`, `animscale 10\|1\|0\|toggle`, `keyboard soft on\|off`, `bars [status on\|off] [nav gesture\|off]`, `config` |
| **Network** | `network` (status), `network online\|offline\|3g\|lossy`, `network latency MS`, `network bandwidth KBPS`, `network wifi [on\|off\|signal DBM]`, `network cellular [on\|off]`, `network unmatched [clear]`, `network save` |
| **Device state** | `permission [allow\|deny\|grant NAME\|revoke NAME\|reset]`, `biometrics [enroll\|unenroll\|match\|nomatch\|cancel]`, `bluetooth [on\|off\|toggle]`, `location LAT LNG\|run\|bike\|drive\|gpx FILE\|none`, `camera pattern\|image PATH\|off`, `memory [moderate\|low\|critical]` |
| **Lifecycle &amp; background** | `open URL` (deep link, as a web page or `am start -a android.intent.action.VIEW -d URL` opens it: an intent filter with `DEFAULT` needs no `BROWSABLE`), `recreate`, `process-death`, `pick FILE...\|cancel`, `jobs [run ID]`, `services`, `alarms`, `push key=value...` (FCM), `notifications [open N\|last\|clear]` |
| **Capture &amp; recorder** | `shot FILE.png`, `shot --raw FILE.png`, `shot --skin FILE.png`, `wshot FILE.ppm`, `record start [FILE]\|stop`, `clipboard [set TEXT]`, `rec [on\|off [CHANNEL...]]`, `rec save [SECONDS] [FILE]`, `rec checkpoint now\|every SEC\|off`, `rec clear` |
| **Selectors** | `ui find text=Save visible=true` lists visible matches. `wait until text=Save visible=true enabled=true timeout=5000` waits up to five seconds for a visible, enabled Save control. |
| **UI hierarchy** | `ui tree [all] [since=REV] [FILE]` (windows, views and Compose layout nodes as one JSON tree), `ui rev`, `ui at X Y` (hit test), `ui node ID`, `ui names on\|off` (composables' names and file:line), `ui recompositions on\|off\|reset`, `ui attributes on\|off`, `nodes tree ids`: [UI inspection](ui-inspection.md) |
| **Shared control** | `claim [--force\|status\|release\|use ID]` (reserve writes; other control clients can still read the screen. A lease ends after ten idle minutes, and `ctl.py --lease ID CMD` uses it from a later connection), `events on\|off`, then `events [SEQUENCE]` or `what-happened` (recent activity, screen, dialog, toast, keyboard, permission, network failure and exception events; nothing is collected while off), `mode cursor [on\|off]` (a dot under scripted taps and swipes in the Mac window; on by default while recording input, on replay and in windowed MCP launches; not in `shot` images) |
| **Inspection** | `activity`, `windows`, `viewtree [FILE]`, `nodes`, `insets`, `display`, `a11y [show]`, `screenreader on\|off\|next\|previous\|activate\|traversal\|log`, `debug layout on\|off`, `logcat on\|off`, `stack` (the activity stack with each activity's state), `gaps` (framework calls nothing here implements, and the [limits this run met](limitations.md#what-apksim-says-about-it)), `gaps services [on\|off\|all\|reset]` (per system service, what the app asked and which answers were a default, counted from `on`: what to build next for that app) |
| **Deterministic tests** | `settle [MAX_MS] [QUIET_MS] [HORIZON_MS]`, `restart [URL]`, `clock [ISO\|epoch-ms\|real]`, `diff GOLDEN ACTUAL [MAP] [DELTA]` |
| **Performance &amp; misc** | `frames`, `fps`, `shaders`, `video [blank\|on]`, `maxfps [N]`, `stats`, `ping`, `quit` |

With `keyboard soft on`, use `keyboard show` to bring up the keyboard. If a full-screen editor opens over the activity, the IME insets move to that window. A confirmation alert without an editor leaves them with the editor underneath. `getWindowVisibleDisplayFrame` reflects the space above the keyboard. Press Back once to hide it and again to dismiss the editor.

Looking for standard `adb` commands, Maestro flows or AI agent integration? See [adb device](adb-device.md) and [MCP server](mcp.md). [Agents, Bluetooth LE and scenes](agents-ble-scenes.md) is an overview of the scripted hardware an agent or a script can drive: BLE peripherals, Health Connect records, and several linked instances.
