# Launcher, startup, warm launches and memory

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## The launcher
- Mac launches default to `--window canvas` (mac-window.md). The launcher passes `-Dapksim.owner` on every
  hand-off, even for `--headless` (`ctl.py list`). A standby's environment belongs to an earlier caller.
  The same applies to `APKSIM_CANVAS_PREVIEW` (`apksim.canvasPreview`, default local, 1 permits sending previews to the host, 0 disables all previews for this run).
  `APKSIM_OWNER` takes precedence, then T3 Code with the agent when known, Codex, Claude Code or Cursor,
  else Local. At most the last eight characters of a thread or session ID go in the label. Beam passes an empty owner.
- `apksim compat [--json] APP.apk` runs scripts/compat.py under isolated Python 3 after handing off to a
  pinned release and before standby or AOT work. It reads a local APK only. The running instance's `compat`
  command is unrelated (control-commands.md).
- `apksim use [X.Y.Z|latest|default]` (`scripts/use.sh`) pins an installed release to another one; `apksim inspect
  [optional|on|off]` sets the beam inspector and restarts the agent. Both are handled before the pin's hand-off
  (docs/beam.md "Versions"). `apksim avd ...` and `apksim emulator ...` (`scripts/avd.sh`, issue 878, adb.md
  "Android Studio's Device Manager") are handled there too: an AVD's shim names the launcher, and `emulator` ends by
  running the launcher again with `--avd`, which the pin then applies to. The pin and its releases are in `~/.apksim-versions`, never under the state folder: apps
  may write that, and the launcher runs the pin unsandboxed. `scripts/check-use.sh` (CI) checks both.
  The beam agent changes the pin too, for a page (`VersionSwitch`, docs/beam.md "Versions", issue 768): the launcher
  gives `apksim beam` the install's folder in `APKSIM_INSTALL`, kept across the hand-off, since a pinned release
  cannot find the install that pinned it, and the agent runs that install's `use.sh --check|--fetch|--pin X.Y.Z`, whose
  exit codes (3 unsupported, 4 download, 5 verification) are what the page is told.
- **State folders** (`STATE` in the launcher; `scripts/check-state-folders.sh`, quick checks, `--e2e APK` on a Mac for a
  real launch). A source checkout keeps its state in `work/`, `APKSIM_HOME` chooses any folder, and an installed release
  (`work/release`) used `~/.apksim` until 0.99.0: the droidsim CLI uses that folder too (`run/`, `cache/webview/`), so it
  is now `~/Library/Application Support/apksim` on a Mac and `${XDG_STATE_HOME:-~/.local/state}/apksim` on Linux (the image sets
  `APKSIM_HOME`). Everything stays in that one folder, `cache/` (class caches, app data, `cds/`) and `app.aot*`
  included: `cacheRoot`'s parent is the state folder in ~40 places (the sandbox's rules, `Standby`, `Autofill`, the
  secrets, `BeamStore`, CI's gates), and `cache/data` is app data, which a Caches folder would let macOS purge. The path
  has a space on a Mac, which the launcher quotes everywhere (sandbox rules by `subpath`, regex-escaped, the AOT flag,
  the standby key `ROOT:STATE`); the crash report's `-XX:OnError` command, once left out for such a path, is built
  with single quotes (it runs under `sh -c`; paths with other odd characters still get no hook). The launch that finds
  `~/.apksim` and no `STATE/.migrated` runs `scripts/migrate-state.sh` once (one fork: the hot path
  has only the two `[[ ]]` tests, and none of them forks once `~/.apksim` is gone or marked): it renames every apksim
  entry of `~/.apksim` into `STATE` (a name already there wins and the old one stays; `tmp/`'s folders of live PIDs stay,
  the dead ones' go), leaves droidsim's `run/` and `cache/webview/`, removes `~/.apksim` when nothing is left in it, and
  writes the mark last (`.migrating` is its lock; another launch waits up to 60 s). A migration killed half way leaves its lock: the next launch waits, then takes it and moves the rest. It can move files from under an older instance still running (only `tmp/PID` of live ones is spared), so upgrade with none open. Never inside a sandbox
  (`APKSIM_SANDBOXED`) or for a link. A pinned older release (`apksim use`) still uses `~/.apksim`, so it starts with an empty cache
  and keeps its own files there. The sandbox no longer lets an app write `~/.apksim` (droidsim's folder). The skin store
  follows: `STATE/skins` for an installed release (the launcher exports `APKSIM_SKINS_DIR` when unset, so `apksim skin`, serve and instances agree; checked by `check-state-folders.sh`), `~/.apksim/skins` otherwise.
  The scripts that mirror the rule: `train.sh`, `ctl.py`, `mcp.py`, `snapshot.py` (`state_dir()`, which `crawl.py` and
  `crawl-check.py` use), `startup-gate.py`, `beam-bench.py`, `beam-parity.py`.
- `apksim`: launcher (bash). Hands the launch to a standby when it can (`work/runtime/apksim-client`), otherwise
  builds the classpath, sandbox (`sandbox-exec`) and AOT cache flags, then runs `dev.apksim.Main`. Builtins only up
  to that hand-off: each fork there cost a few ms. Two of its settings are for memory (docs/perf-plan.md, "Memory,
  2026-11-14"): `-XX:ArchiveRelocationMode=0` maps the AOT cache at the address `train.sh` built it for (16 TB on
  macOS, where nothing else is placed: the JDK's 32 GB default sits among malloc's regions and the heap, and was taken
  in most launches), so its 60 MB of read-only metadata stay shared file pages rather than ~45 MB rewritten in every
  process (not for a beamed instance: it gives up the random placement of the JVM's class metadata, which stays for a
  site's APK; `APKSIM_AOT_RELOCATE=1` keeps the JDK's relocation for any other launch, read as a JVM starts. In the
  Linux image the default address is free, 60 of 60 launches, and the gain is ~38 MB of each process moved from private
  memory to file pages its other processes share, not a smaller resident size); and `MallocSpaceEfficient=1` in the
  JVM's environment (macOS;
  `MallocSpaceEfficient=0` keeps the default), without which macOS's malloc keeps freed memory dirty and counted for
  good (the JIT's arenas after a launch, a busy screen's buffers; `malloc_zone_pressure_relief` returns none of it;
  seen on macOS 26.1, and the variable is not in malloc's man page: an OS that ignores it behaves as before). On Linux
  glibc keeps freed memory in its arenas the same way, and the launcher passes `-XX:TrimNativeHeapInterval=5000`: the
  JVM calls `malloc_trim` every 5 s (docs/perf-plan.md, "Memory in the Linux image"; `--jvm
  -XX:TrimNativeHeapInterval=0` turns it off).
  And `-XX:+UseCompressedOops` on every OS: without it a machine with 128 GB or more gets a default heap past ~30 GB,
  the JVM turns compressed pointers off, and the startup cache (built with them) is refused altogether, ~1.1 s
  (Linux) to ~1.9 s (Mac) more on every cold launch; asked for, the JVM caps that default heap at ~30 GB. An
  `--jvm -Xmx` of 32 GB or more still loses the cache (the JVM warns "Max heap size too large for Compressed Oops").
  Cold launches, standbys and test runs stop the JIT at C1 (`TieredStopAtLevel=1`), which shrinks the JVM's code cache to
  48 MB; the launcher reserves more (`-XX:ReservedCodeCacheSize=64m`, address space only; 240m, tiered's size, until
  0.92.0) and runs one C1 compiler thread (`-XX:CICompilerCount=1`): at 48 MB every ~7 MB of new code started a full
  collection ("CodeCache GC Threshold"), 35-60 ms on the test app and up to 226 ms on a large app, dropping video
  frames (issue 492). The heap flags for running apps: `-Xmn24m -Xms40m -XX:SurvivorRatio=4 -XX:MaxHeapFreeRatio=25
  -XX:MinHeapFreeRatio=10 -XX:MetaspaceSize=64m -XX:MarkSweepAlwaysCompactCount=1 -XX:-ResizeTLAB -XX:TLABSize=64k
  -Xss2m` (shrunk from `-Xmn64m -Xms80m`, which `--instrument` test runs keep), and `-Dapksim.singleShadowMap=true`
  outside test runs (`InvokeDynamicSupport`: one ShadowMap for the process's life, so call sites other than managers'
  bind to a `ConstantCallSite`, ~1-1.5 MB less Tenured; `HeapTrim` also clears `InstallState.frameworkProtection` on
  idle full trims, and `Host.Memory` runs another full trim on a later idle only when footprint rose >32 MB above what
  the last full trim left, at most once every 30 s).
  0.96.0 had `-Xmn16m -Xms32m -XX:MetaspaceSize=32m`, which made warm launches slower: more young collections, and on
  a large app a full one ("Metadata GC Threshold") before the first frame. Interleaved on one Mac, headless, against
  those flags: warm first frame 280 -> 266 ms (test app, 36 launches each) and 431 -> 386 ms (a large R8 app, 24 each;
  `MetaspaceSize=64m` alone gives 390 there and nothing on the test app); cold launches the same. What it costs in
  the test app: the Shader tab 204 -> 207 MB, bitmaps 155 -> 159, video 171 -> 177, 1.5 s after a launch 112 -> 118;
  idle (about 90) and the waiting standby (47-48) the same. While flinging, 3 young collections of 4-5 ms (longest 8.4) where there were 5 of 3-5
  (longest 6.4), at the same frame rate. `-Xmn32m` was no faster and held more. `APKSIM_CRAWL_MEM` runs keep 16 MB.
  `ApkAot` records with `-Dapksim.exitAfterSettleMs=700` so classes loaded during post-first-frame startup settle are
  also archived in the per-APK AOT cache (`7,251` vs `4,902` classes on the test app, cutting Metaspace from `9.5` to
  `4.2 MB`). `APKSIM_STANDBY_C2=1` restores full tiered compilation on
  standbys for A/B checks. `-XX:SoftRefLRUPolicyMSPerMB=0` clears dead `SoftReference`s (such as `Class$ReflectionData`
  from Robolectric's boot) on full collections instead of retaining them across idle trims.

### Other engines (`--engine droidsim`)
docs/droidsim-engine.md is the user's page. `--engine droidsim` hands the whole launch to
`scripts/droidsim-engine.py`, which starts the user's own Android CLI and translates options, control commands and output.
- The rules it is written under: from the tool's own help and output and `scripts/compare.py` only; nothing of
  the vendor's in the repo, a release or a download apksim makes; no terms accepted for the user. So: no launch before the user has run
  the CLI once (`~/.android/cli/tos_displayed` or a pack), and a missing pack (`packs/<cli version>/apksim`) is a question on a
  terminal and a refusal elsewhere. Those names in the CLI's state folder are the one thing not from its help or output: no
  command tells them without starting the download. Only their existence is looked at, and if a CLI moves them a launch is refused
  or asked about, never let through. Keep new work inside these rules.
- The launcher dispatches after its option loop, not at the first sight of the option: the loop has then refused unknown
  options and merged the saved ones. The adapter gets `CONF_ARGS` and `REST` (as typed) and reads them again, refusing
  by name what droidsim has no equivalent for. A default launch pays one comparison with an empty variable (no fork).
  `serve`, `beam`, `mcp` and `os` refuse it (`refuse_engine`), and `defaults.conf` may not hold it: scripts and checks
  that start `apksim` would change engine unseen.
- The instance is `apksim-PACKAGE`, not droidsim's default (the package): `--fresh` erases it, and a build signed with another key is
  refused where the user's own droidsim runs left data. `APKSIM_DROIDSIM_INSTANCE` is for the check.
- It publishes `control.port` and `launch.info` (`engine=droidsim`) in `STATE/tmp/PID`, so `ctl.py` finds it; the
  control channel follows `Control` (loopback, `auth`, HTTP request lines refused, one line an answer). Commands wait
  for the first frame (the log line `DROIDSIM-GPU first frame`, or `windows` after 15 s without it).
- `EngineHint`: the one-line suggestion when apksim itself could not start an app. Java ends (`Crashes` exit 10, `Main`
  exit 1) give it for a `LinkageError`, `ClassNotFoundException` or their kin in the causes; native ends (the launcher's
  `--crash-summary`, `crashnotes.c` for an abort) when native code had called a missing import. `Host` creates
  `first-frame` in the scratch folder at the first frame, and none speaks once it exists (`Main` creates it at once for `--instrument`, which the engine does not take). The text is in three places
  (Java, C, the launcher); `droidsim-engine-check.py --offline` fails when they differ. `serve/Crash` and
  `pr-evidence.py` skip the line, so it is never a run's reason. Never switch engines by itself: the exit status, the
  sandbox and the data would silently be another program's.

Checked on a Mac: the test app in droidsim 0.1.0, every command above; the hint on `testapks/gaps-fixture`
(`known-gaps-check.py`). Not checked: droidsim on Linux, the download question with the real CLI (only with the stand-in).

## Warm launches
A launch is handed to a **standby**: a JVM started in the background that has booted everything that does not depend
on the APK, as Android's zygote does, and waits on a Unix socket (`$TMPDIR/apksim-standby-<hash>.sock`, log beside
it). The launcher's client (`native/apksim-client.c`) sends the APK, the launch's options and working directory, and
its own stdin/stdout/stderr (SCM_RIGHTS); the standby (`Standby.java`, `native/standby.c`) puts those on fds 0-2,
moves to that directory, and becomes the instance, so its output reaches the terminal and its exit code becomes the
client's. If the client is killed (Ctrl-C, closed terminal, `kill`), the instance quits. Before waiting, a standby runs
`StandbyWarmup` as a Robolectric test with no APK: the sandbox `Host` reuses, the native runtime, an application,
then three rounds of a framework-only activity (views, text, a RenderNode drawn through `GpuCanvas`, HWUI frames
through `HwRenderer` on a 128×160 surface so Robolectric's native `HostBufferQueue` stays ~80 KB and 1:1 bitmaps avoid
initializing Metal/`GpuBitmaps` in every standby, touches), so call sites Robolectric links through invokedynamic and
framework classes are done, plus the codec list, networks, XML parser, runtime hash and the natives' class cache
(`TestActivities.ShadowSimInstrumentation.initJniConstants before providers and Application.onCreate`, issue 945); Robolectric then resets as
between tests. No app code runs before the launch. It then waits for the JIT queue to drain, replaces class-path
`JarLoader`s with `MappedClassPath` (below), drains finalizers, collects, and gives the heap's unused pages back
(`HeapTrim`): ~1.5 s from start to ready, ~44 MB while it waits on macOS (PR 830, 0.92.0; ~100 MB in 0.91.0 after Track
A4, 2026-12-13, ~147 MB on `v0.88.0`, ~350 MB before 2026-11-14).
- `-Dapksim.prewarmShaders=record|true` passes through the launcher to a standby. Host reads it after
  hand-off, with the APK known, before starting the first activity (rendering.md). A waiting standby
  never reads another APK's shader profile.
- One standby per apksim folder and sandbox flags (`--no-network`, `--no-sandbox`, and `b` for `apksim beam`'s
  instances, which the agent starts itself: docs/beam.md "The beam sandbox"), not per working directory.
  Instances start the next one 1 s after their first frame (`--spawn-standby`, inside their own sandbox) or on exit.
  A launch waits for a booting standby only past its first second (a cold launch is ~1.3 s), else launches cold.
- **A pool** (`APKSIM_STANDBYS=N`, 1 to 8, default 1; phase 1 of docs/multi-app.md): up to N standbys wait for the
  same name, so several apps opened one after another, or together, each launch warm in a JVM of its own. Slot 0 has
  the name a lone standby always had; slot K's socket name also hashes `pK` (`apksim-client sock ROOT FLAGS N` prints
  all N). `--spawn-standby FLAGS N` starts the first empty slot's standby; a standby that is ready starts the next
  (`Standby.await`), so a pool's first fill boots one standby at a time; an instance refills the slot it took, as before
  (several launches taken together then refill together, a second after their first frames). A launch tries every slot (`POOL_MAX` 8, slot 0 first: a connect to a name nobody listens
  on fails in microseconds), and one that loses a race for a standby (two launches connected to slot 0; the standby
  takes one and closes its socket, so the other is never answered) goes on to the next slot instead of launching
  cold. `-Dapksim.standbys` is on the warm list and always passed, since a standby keeps the value it booted with.
  Not with a crawl worker's own slot (`wN`) or beamed instances. Each standby is ~44 MB while it waits since 0.92.0 (PR 830; ~155 MB when docs/multi-app.md measured pools), so the
  default stays 1. `scripts/standby-pool-check.sh` (CI, device leg) starts 3 launches together after a pool of 3
  filled and fails if any went cold.
- A beamed launch that goes cold prints `[apksim] cold launch: WHY (standby name "..")` (any launch with `APKSIM_COLD_WHY_LOG=1`;
  the agent echoes it as `[serve] session ID: cold launch: ...`; issue 577), and `/beam/hello` from a trusted page boots a
  standby (docs/beam.md "Standbys").
- A standby quits after an hour unused (`-Dapksim.standbyIdle` seconds) and when `work/apksim.jar` or `work/app.aot`
  change, so after `build.sh` + `train.sh` the next launch is cold and starts a fresh one. `./apksim --stop-standbys`
  stops them; `APKSIM_STANDBY=0` launches cold and starts none. `--jvm` options other than the `-D` switches listed in
  the launcher (read after the hand-off), `--debug`, `--instrument` and training launch cold: a property read while
  the standby booted would be ignored. A standby gives way when memory runs short (`Footprint.memoryShort`: macOS's
  pressure above normal; on Linux under a tenth of the cgroup's limit, or of MemTotal without one, and under 256 MB
  left, the inactive file cache counted free), and the next launch is cold. Before that, one unused for 10 minutes
  quits while less than 25% of memory is left (`Footprint.availablePercent`: macOS's `kern.memorystatus_level`, on
  Linux the same rule's free share; `Standby.tightRule`, `APKSIM_STANDBY_TIGHT=PERCENT,SECONDS` for checks, `0,0`
  off): one app and its standby are ~113 MB since 0.92.0 (the test app; ~350 MB on 2026-12-12, before PRs 793 and 830), and
  a standby nobody used for that long is rarely worth its ~44 MB to a Mac running short. The 25% is a choice, not measured against when macOS's pressure
  warning comes. Trimming an idle standby harder was measured and not kept (2026-12-12, before PRs 793 and 830): a ready standby settles at ~153 MB within
  30 s and creeps to ~162 MB over 20 minutes (2026-12-12), but a full collection then gives back 3 MB: the growth is
  outside the Java heap (`VM_ALLOCATE` 76 → 82 MB: JIT code and metaspace as the compiler finishes). What it holds
  (`footprint`, `jcmd`): the heap's live old generation ~50 MB (20 MB of `byte[]`), the AOT cache's written pages
  27-31 MB, malloc ~30 MB, metaspace 14 MB, JIT code 12 MB.
- Linux (issue 561): opt-in for a plain launch, `APKSIM_STANDBY=1` (the client hands a refused launch back as `cold`,
  which still starts the next one); off by default there, as a container running one app or suite has no next launch.
  `apksim serve` keeps one by default on Linux too (`Serve.standbys`; `--warm-standby 0` or `APKSIM_STANDBY=0` off),
  measured before turning it on (PR 854, `scripts/standby-linux-bench.py`, the test app, its cache warm): first frame
  516 ms cold against 222 ms from the standby in the arm64 image (7 interleaved pairs), 1689 against 697 ms in the
  amd64 one under Rosetta (5 pairs); an idle standby adds ~56 MB to the container's cgroup memory on arm64 (~47 MB
  anonymous, ~138 MB resident) and ~105 MB on amd64, and takes 0.2-0.4% of a core; four sessions and one standby fit
  in 1.5 GiB on arm64 (1 GiB does not fit four sessions with or without it). The image builds `libstandby.so` and
  `apksim-client` from the same sources. The plain launcher's Linux default was left off: nothing measured it outside
  serve, and a one-app container pays for a standby it never uses.
- **Who refills** (`-Dapksim.standbyRefill`, always passed, from `APKSIM_STANDBY_REFILL`): an instance starts the
  next standby itself unless it is `false`. serve sets `APKSIM_STANDBY_REFILL=0` for its instances and refills itself
  (`Serve.warmStandby`: at its start, a second after each session's first frame, and as a session ends), and starts
  none while its sessions are at `--max`, where no start could take it (the PR 854 measurement found a fifth JVM
  left idle in a full container). A waiting standby filling a pool (`Standby.await`) is not affected. A booting
  standby a session launched cold beside is not stopped when the sessions reach `--max`: it quits by the usual rules.
  serve's spawns run one at a time (`standbyLock`), and none while memory is short (`Footprint.memoryShort`, as
  `spawnNext` declines; serve's JVM gets `-Dapksim.runtime` for the Mac's reading). On Linux every standby also checks
  it before its warm-up allocates (`Standby.await`), so no spawner can boot one into a container about to hit its limit;
  not on the Mac, where a standby boots and quits at its first waiting check (2 s) as before: declining at boot gave a
  Mac at the warning level no warm launch at all, and `startup-gate.py` there never got a standby
  (`scripts/standby-memory-check.sh`: both, through a test level that `Footprint.memoryShort` honours on Linux too). A clean
  stop of serve (not the beam agent, whose next start wants it) stops the standby it started, if that one still waits:
  serve notes the pid that appeared in the slot's `.pid` after its spawn and kills it only while the `.pid` still names
  it (a standby that took a launch has removed it), so another serve's standby in the same folder is never touched. A
  crashed or killed serve leaves its standby, which quits after an hour unused (`--stop-standbys` sooner).
- **Two spawns at once** (fixed 2026-12-16; reproduced in the arm64 image, `scripts/standby-race-check.sh`, 11 spawns
  1 ms apart): `--spawn-standby` removed the slot's socket and `.pid` whenever it found no live claim, so a spawner
  that checked just before another spawn's child wrote its `.pid` (4-9 ms after its spawner started) removed that
  fresh claim; its own child then claimed the slot too and two JVMs booted. The one whose claim was overwritten saw
  itself stale within 2 s of listening and `Standby.quit` deleted the socket, by then the other's: a live pid and no
  socket, so every later spawn saw a live standby and did nothing, and every launch went cold for up to an hour. Now
  the launcher removes a slot's files only when it read a dead pid there (an empty `.pid` only once a minute old: one
  being written is a live claim), and only if the `.pid` still holds that pid; a standby checks it still owns the slot
  before it binds, and `quit` deletes the socket and `.pid` only when they are its own.
- **The runtime's preloads stay out of the launcher** (2026-12-17, found by CI's startup-gate on the race fix): an
  instance's JVM has `DYLD_INSERT_LIBRARIES` (libdevicepaths, and libloopback under `--no-network`, from `ENVP`), and
  the launchers it runs (`--spawn-standby` from `spawnNext`, `--crash-summary`) inherit it wherever macOS passes
  `DYLD_*` variables on: not on a Mac with System Integrity Protection, where `/bin/bash` drops them, but on GitHub's
  Mac runners. There dyld refuses the arm64 libraries to every arm64e system command the script runs and aborts it
  (`rm`, `cat`, the class path's `shasum`/`sha1sum`), and `set -e` ends the script. Before the race fix the spawner
  died at its first such command, the clean-up `rm` (traced with `bash -x`), before starting anything, so on the
  runner no instance ever started its next standby and the gate spawned every one itself; after it the spawner got
  past, its child claimed the slot and died at line 124's hash, leaving a dead `.pid` after every warm launch (the
  gate's "standby died while booting", four times, then a failure). Reproduced on a SIP Mac with abort-on-marker
  shims for the system commands (the marker set only in the JVM's environment, as the variable is on the runner):
  the race fix's launcher failed the gate as CI did, main's passed, and with the launcher dropping the variable at
  its start (`unset`, Darwin; the JVM still gets it from `ENVP`) the gate passed twice with no deaths and an
  instance's spawn boots a standby. Linux keeps its rule (an inherited `LD_PRELOAD` is kept, without a second
  libdevicepaths): a preloaded `.so` loads into any binary there. Since 2026-12-19 the Mac's libraries also take the
  variable out of the JVM's own environment once dyld has loaded them (`take_preload_variable`): its `-XX:OnError` shell
  is an arm64e system command too, so on such a Mac a native crash ended without its summary (CI's `mac-native`).
- **A launch that throws** (`Main.main`): any exception out of the launch is printed as the JVM prints it and ends
  the process with status 1 through `Standby.haltNow`, so the client gets its exit code. Before, `main` simply threw:
  a cold JVM then exited 1, but a standby's warm-up leaves Robolectric's non-daemon `SDK 37 Main Thread`, so a warm
  launch that threw stayed up with its client waiting (traced with `jstack` on a launch with a read-only
  `cache/apk-cache.lock`; in the Linux image with `work/cache:ro` the measurement's warm launch ran into its 120 s timeout).
  `ApkCache.take` now turns a cache folder it cannot write (permission denied, read-only file system) into one line
  saying to mount only `cache/classes` read-only, and exit 2: the folder also holds the launches' lock, each APK's
  entry and `cache/data` (Storage). The launcher skips the background per-APK AOT build when it cannot make
  `cache/cds` (an empty read-only cache once died there, `set -e`, exit 1, before Java could say why); CI's serve leg
  checks the exit 2 and the message. Making a read-only cache root work (lock and data elsewhere) was not done.
  A JVM a standby became is not the launching process's child: the container's PID 1 must reap it, or it stays a
  zombie (`docker run --init`; `apksim serve` re-runs itself under the image's tini when it is PID 1).
- The client's answer from the instance is `X` + the exit code, or `R` + a length + state when the app restarted its
  own process (`Standby.relaunch`, host.md "An app's restart"): the client waits for the connection's end (the old
  instance gone, at most 10 s), sets `APKSIM_RESTART` and `APKSIM_T0` and `execv`s the launcher with the launch's own
  arguments (the ones it keeps for a cold fallback), so the shell still waits for the same PID. Sockets sent with the
  `R` (adb's, `Updates`) stay open in the client, which adds `;fds=N:N` to the state; the launcher's next client hands them
  to a standby after stdin, stdout and stderr (`nativeHanded`), and a cold JVM inherits them. `-Dapksim.relaunch`
  and `-Dapksim.restart` are on the warm list. macOS's bash 3.2 refuses a regex repeat count above 255, hence the
  launcher's `+` and a length test for `APKSIM_RESTART`.
- An instance from a standby has the standby's environment and PID, not the launcher's: `scripts/ctl.py` reads the
  APK from `work/tmp/<pid>/launch.info`. Resolve paths from commands with `Storage.absolute`, not
  `Path.toAbsolutePath` (the JDK fixes that at JVM start).
- `-Dapksim.timing=verbose` prints finer startup marks (app info, classes, sandbox, application state, host setup),
  each with the process's CPU time so far (all threads) and the marking thread's own account: its CPU time, and the
  time it was blocked on monitors and waiting (parked, `Object.wait`, sleeping) since the first verbose mark. Wall
  time between two marks that is none of the three is time the thread was ready to run and had no core ("Launches on
  a busy machine").
- Tried without gain: one merged uncompressed class-path jar (the JDK's 40-jar search per app class was not the
  cost), lower JIT thresholds (`CompileThresholdScaling` flooded the compile queue), more compiler threads.
- Measured 2026-11-03 (JFR, `-Dapksim.timing=verbose`): of a ~310 ms warm launch of the test app, the APK index and
  class cache take ~10 ms (index load mostly off the main thread) and the main thread waits 1-2 ms on locks in all,
  none on AppClasses'; the rest is the app's own startup (Application ~45 ms, activity ~65 ms, resume to first frame
  ~160 ms). So the class cache's index and locking are not worth redesigning for launch time. Translation is: a warm
  launch that translates everything on its main thread (`-Dapksim.classCache=false`: no cache and no load hints, so
  nothing is translated ahead) took ~1.55 s, ~1.15 s since. After a change to the translator the cache's load hints
  are borrowed from the old key's folder, and worker threads translate their classes ahead (translator-and-caches.md).
- Not tried: a standby prepared for the last APK (classes defined, resources parsed: ~40 ms more, but a second
  standby's memory for rebuilt APKs), per-APK AOT caches for app classes, WhiteBox-queued JIT of last launch's hot
  methods.

## Launches on a busy machine
With every core taken (another simulator, a build, a test suite) a warm launch took 1.2-2.7 s for the test app and
up to 4.6 s for a larger app the cache was not trained on, against 0.3 s and 0.7-1 s on a quiet Mac. Measured with
`bench.py --load N` (N processes spinning; `cores` and `2x`), traced 2026-12-12:
- **What it was.** The verbose marks' thread account (above) showed the Android main thread using the same CPU time
  loaded as quiet (~160-200 ms from `activity-resumed` to `first-frame`), blocked 0 ms, waiting under 15 ms, while
  the wall time between the marks went from ~150 ms to 500-1300 ms: it was ready to run and had no core. `sample`
  on the instance agreed (no lock or condition wait of any size during the launch). Every thread of an instance ran
  at macOS's default priority (31; `ps -M`), so beside 24 spinning processes on 12 cores the main thread got its
  even share, a third of a core. With a window `SimWindow.boostThread` asked for the user-interactive class, but
  only from `framework-ready` on (after the application's own start-up code), and **headless it had no effect at
  all**: macOS honours the user-interactive and user-initiated classes only in a process with an application role,
  which AppKit gives one with a window. In any other process `pthread_set_qos_class_self_np` answers 0, the thread
  reports the class, and its priority stays 31 (a test program beside 24 spinners got 30-40% of a core with the
  class and without it, and 100% with its precedence raised or with a role).
- **The fix: `ThreadQos`** (`native/threadqos.c`, `libthreadqos`). The threads a person waits for ask for
  user-interactive and, where the priority is still the default afterwards, have their precedence within the task
  raised instead (`THREAD_PRECEDENCE_POLICY`, +16: priority 47, a foreground Mac app's UI thread's; no role needed).
  `ui()`: the JVM's `main` thread from the launch's start (`Main`, after the window is open, when a windowed process
  has its role), the Android main thread from `SimRunner.setUpApplicationState` (before `Application.onCreate`) and
  again in `Host.run`, `apksim-raster` and HWUI's render thread (`HwRenderer`). `jvm()`: the VM thread, which runs
  every collection and safepoint operation while the main thread waits for it (found by name among the process's
  threads, raised through its Mach port: `Java: VM Thread`). `ps -M` on a headless instance: 5 threads at 47, the
  rest at 31; with a window 5 at 46 (the class, honoured there) and 2 at 47.
- **Off** in a standby until it takes a launch (its boot is background work; `Standby.requested`), for test runs
  (`--instrument`: a suite's shards are batch work), on Linux (raising a priority there needs CAP_SYS_NICE), and with
  `--jvm -Dapksim.noBoost=true` (on the warm list), which `crawl.py`, `fleet.py` and `apksim serve`'s cache warm-up (`Warmer`, already niced) pass: N instances at an app's
  priority would take the Mac from the person at it.
- `scripts/check-thread-priority.sh APK` (Mac, by hand: CI's Mac job only times launches) launches headless and
  fails unless at least four threads are at priority 46 or above, and none with `noBoost`: the native calls' failures
  are silent, so a change to the sandbox or to macOS's rules would otherwise only show as slower launches.
- **Candidates ruled out** (interleaved, a larger app the cache was not trained on, 24 spinners, 8 launches each):
  the standby carrying a background class into its launch (its threads are at 31, with one dispatch thread at 20
  and one at 4, before and after the hand-off); the main thread waiting on worker threads (class loading and
  translation ahead, the APK's index and resource table at priority 37: 1098 ms against 1051 without, and the
  thread account shows no wait); the JIT's compiler threads (at 37 with everything else: 935 ms against 843; alone, at 37 and at 47, on a Mac busy
  with builds and short of memory: 1309 and 1444 ms against 1403). The VM thread is kept: 838 ms against 1051.
- **Memory pressure during a launch** (confirmed): `Host.Memory` answers the Mac's pressure rising above normal with
  a full collection, and its first reading compared against "normal", so on a Mac already at the warning level
  every launch collected at its first tick, 60-150 ms between `activity-resumed` and `first-frame` (seen in 29 of
  40 launches while the level was 2). Now the first reading only sets the level, and nothing is collected before the
  first frame (the level is read once during the launch, so a rise while the app starts is answered after it). `scripts/check-memory-pressure.sh` (CI, device leg; the level from a file, `-Dapksim.test.pressureFile`)
  fails on a collection for pressure that was already there and on a later rise left unanswered.
- **Measured after** (2026-12-12, headless, interleaved with `-Dapksim.noBoost=true` as before; the Mac was busy with
  other sessions' builds throughout, so "quiet" here is not idle), median warm first frame: the test app 647 ms quiet and 1530 ms beside 24 spinners
  before, 525 and 572 ms after; the larger app 2575 and 5044 ms before, 1184 and 1338 ms after. `bench.py --load
  cores,2x` in a calmer minute: the test app 359 ms quiet, 478 ms (12) and 428 ms (24, 1.19x); the larger app 990,
  1094 and 1154 ms (1.17x). Frame rate on the Shader tab is the same with and without.
- **Not done:** a cold launch's JVM boot (before `Main`) runs at the default priority, as does a standby's boot; the
  app's own threads (its executors, coroutine dispatchers, OkHttp) stay at 31 where Android would have them in the
  foreground group; nothing on Linux.

## Apps the cache was not trained on
The AOT cache is trained on the test app; `scripts/corpus.json`'s apps are what "another app" was measured on
(2026-12-12, plan task A2). Seven of the ten reach a first frame (not localsend, jitsi or wireguard).
Warm launches, headless, interleaved against the commit before, 7 rounds, medians in ms (min-max), on a 12-core Mac at
load 4-5:

| app | before | after |
|---|---|---|
| wikipedia (Views + Compose, R8) | 1023 (858-1469) | 480 (468-508) |
| florisboard (Compose) | 771 (766-786) | 239 (237-246) |
| gramophone (Material Views) | 605 (593-635) | 521 (507-543) |
| homeassistant (Compose, Hilt) | 460 (452-563) | 452 (444-519) |
| markor (Views) | 364 (351-393) | 352 (342-360) |
| fossify-gallery | 262 (258-293) | 253 (246-263) |
| mpv | 158 (155-165) | 150 (149-156) |
| the test app | 244 (239-247) | 242 (241-251) |

Cold (5 rounds): wikipedia 2340 to 1444, florisboard 2648 to 1055, gramophone 1482 to 1412, the test app 1071 to 1050.

**What the second was made of** (`-Dapksim.timing=verbose`, the sampler below, `jcmd PerfCounter.print` on a
standby started without the sandbox):
- *Translation:* nothing on a launch with the class cache (`translate stats: main=0`). Without it
  (`-Dapksim.classCache=false`, so no load hints either) wikipedia is 1003 ms, florisboard 694, gramophone 868: the
  first launch of an app, once.
- *Class loading:* 2,000-2,600 app classes defined per launch, ~160 ms of CPU, most of it on the load-ahead threads;
  the main thread spends 4-7% of its samples in `loadClass`. Verification is off (`-XX:-BytecodeVerificationRemote`),
  linking is ~50 ms and static initializers ~70 ms over all threads.
- *Resources:* Robolectric's Java resource tables (`AttributeResolution10.ApplyStyle`, `Theme.SetTo`, `FindEntry`):
  5% of the main thread's samples in a Compose app, 18% in a Material Views app.
- *Before the Application:* 40-60 ms (the test app 39): Robolectric's manifest parse through the JDK's DOM parser
  (~25 ms, half of it the parser factory reading the JDK's XML catalog), the framework's `PackageParser` (~20 ms).
- *The rest is the app's own startup code*, and in two apps one thing each that a device does not have:
  - wikipedia: 43% of the launch in one static initializer of the framework, tagsoup's `HTMLScanner`, under
    `Html.fromHtml` (next section).
  - florisboard: 70% of the main thread's samples waiting for `AssetManager`'s lock, held by the app's own thread
    listing its asset folders (`CppApkAssets.ForEachFile`, robolectric-overrides.md).

**What was built.** Of the plan's three candidates, none: translating ahead from the baseline profile and a per-APK
archive of loaded classes both aim at translation and class loading, which a warm launch with a class cache has
already taken off the main thread (above), and an archive cannot be given to a JVM that is already running as a
standby. The time was in four places, each fixed where it was:
1. `HTMLScanner`'s static fields moved to a holder class by `FrameworkFlattener` (next section).
2. `AssetManager.list` from an index, with the device's answers (robolectric-overrides.md, `check-asset-list.sh`).
3. `Theme.SetTo` allocating only what it copies (robolectric-overrides.md): gramophone 605 to 521 ms.
4. Three per-process one-offs run in the standby's warm-up (`StandbyWarmup.oneOffs`: the DOM parser's factory,
   `Html.fromHtml`, the asset index of the framework jar): ~25 ms off wikipedia, ~9 ms off the test app, for ~2 MB of
   an idle standby (151 to 153 MB) and ~0.1 s of its boot.

Measured and not kept: inflating 19 framework layouts under 5 themes in each warm-up round, so the resource table
code is compiled before a launch: gramophone 531 to 499 ms and markor 369 to 356 (alternating blocks of 3), but an
idle standby grows from 151 to 161 MB and boots in 2.49 s instead of 2.12.

Done since (2026-12-13): `AppInfo.fastManifest` feeds Robolectric a pre-populated `AndroidManifest` from `AppInfo.load`'s single-pass binary AXML parse (cold `-Dapksim.fastManifest=false` disables), skipping the JDK DOM XML parser (dropping `DocumentBuilderFactory` from `StandbyWarmup.oneOffs` and shrinking `app.aot` by ~2 MB, 101.4 -> 99.4 MB).
Not done: Robolectric still instantiates every manifest-declared BroadcastReceiver as the process starts
(`AndroidTestEnvironment.registerBroadcastReceivers`), which a device does only when a broadcast arrives:
homeassistant's sensor receiver's constructor is ~50 ms of its launch (a lazy proxy must match by real receiver class
name for explicit-component broadcasts and `RemoteBroadcasts`, forward `PendingResult`/`goAsync()`, and register before
`Application.onCreate`). `PackageParser` on another thread at the hand-off. Copy-on-write theme types
(`SetTo` still copies every set entry). The translator hoisting a static initializer's reads of its own fields
(next section): no corpus app showed it in app code.

### Static initializers that loop over their own fields
Until a class is fully initialized, HotSpot resolves each `getstatic`/`putstatic` of one of its fields again: the
interpreter does not rewrite the instruction and C1's code calls its patching stub each time, ~0.4 µs where a load is
under 1 ns. ART has no such cost. A copy of tagsoup's loops (36 states x 133 characters x up to 180 table rows, each
reading `statetable` through the static) on JDK 24: 61 ms with C2 (it compiles the loop on the stack), 323 ms
interpreted and 327 ms under C1 (cold launches stop at C1), against 2-7 ms for the same loops over locals.
`FrameworkFlattener` moves the static fields of the classes in its `STATICS_APART` list into `X$ApksimStatics`, a class
with no initializer (so initialized at first use), and redirects every access in the jar; fields with a constant
value stay. The list is `HTMLScanner` alone: a scan of the framework jar finds 46 static initializers that touch
their own statics in a loop, and it is the only one with nested loops (the others run a few hundred iterations).
A listed class with no static fields, or a volatile one, fails the build. The same applies to an app's classes
(a lookup table filled in a `static {}` block pays ~0.4 µs per element access); the translator does nothing about it.

### Profiling a launch
`--jvm -Dapksim.profile=true` samples the main thread from the launch on (`Sampler`; a warm launch too) and prints
the frames with the most samples. `--jvm -Dapksim.profile.out=FILE` (under the state folder for a sandboxed launch)
also writes every distinct stack with its count, and `scripts/prof-tree.py FILE [--min PCT] [--from FRAME] [--self N]`
prints them as a tree. `-Dapksim.profile.threads=all` records every thread under its name, which shows who holds
what the main thread waits for (a stack waiting for a monitor ends in `[blocked]`); `-Dapksim.profile.intervalMs`
(default 5). The sampler stops every thread at a safepoint for each sample: a launch sampled every 1 ms takes ~20%
longer, and a loop without a safepoint is charged to where it was entered. For JVM-side numbers (classes loaded,
link and initializer time, collections), start a standby without the sandbox and read `jcmd PID PerfCounter.print`
before the hand-off and after the first frame (`jcmd` cannot attach inside the sandbox).

## Code notes
- `Main`: entry point. Opens the window first, then installs app classes and runs Robolectric's JUnit runner on `Host`.
  A cold launch initializes Robolectric's `AndroidTestEnvironment` + `SimKeyStore`, `SimRunner`/`Host` runner,
  metadata (`CompatTable`, `Gaps`, `InstallState.frameworkProtection`), and framework `CppApkAssets.preload` on
  parallel threads (`-Dapksim.initAhead=false`). For `http(s)://` URL launches (`ApkDownloader`), `Main` immediately
  reads `--header` values from a file of the user's alone that the launcher writes in the launch's `STATE/tmp/PID` (swept with it) and Main deletes (never JVM arguments, which `ps` and RuntimeMXBean show; a warm launch's client, alive in `ps` as long as the app, gets the hidden `--header-file FILE` in place of the pairs, so a cold fallback reads the same file), starts downloading via native `/usr/bin/curl`
  HTTP/2 (or pure-Java 6-stream parallel ranged HTTP with `-Dapksim.noCurl=true`); redirects are followed hop by hop on
  the download itself (never curl's `-L`), and every caller header and `--netrc`'s credentials go to the first origin
  only (scheme, host and port), curl getting them on stdin (`scripts/check-download-auth.sh`); `cache/downloads/`
  LRU-capped at 512 MB via `-Dapksim.downloadCacheMB`), and on cold launches overlaps sandbox + `FastNativeLoader` boot
  directly inside `SimRunner.SimTestEnvironment.setUpApplicationState` (`SimRunner.deferredApkSetup`, zero warmup/reset).
  For `serve` (`Catalog.addUrl`) and `beam` (`Serve.beamDownloadApk`, both `source` and ticketed `/api/beam/apk`, where
  `Http.file` answers `HEAD` and single-range `206`), `ZipRangeFetch` (issue 674, `-Dapksim.rangeReuse=false` disables,
  `scripts/check-range-reuse.sh` in CI) reuses matching ZIP entries from builds already stored in `uploads/` whenever an
  expected SHA-256 is known ahead of time (from the request's `sha256`, else `HEAD`'s `X-Checksum-Sha256` / `Repr-Digest`
  / `Digest`), coalescing missing ranges and verifying the rebuilt file's full SHA-256 before storing (cloning same-offset
  runs CoW with `cp -c` / `--reflink=always` when worthwhile, falling back to a whole download on non-206, unread CD, low
  overlap or mismatch, and preserving cross-origin header stripping and beam's `allow-download`/content-type rules).
  Its jar is unsigned in `work/lib` (`gradle deps` strips the signature files): the JVM's AOT cache skips signed jars,
  and with them its ~670 classes are in the cache (issue 205).
  Conscrypt's native library (OkHttp's start asks for it) loads on a thread of its own as the first test environment
  is set up (`SimRunner.conscryptAhead`; not earlier: it reads android.os.Build, which must initialize inside the
  sandbox). docs/perf-plan.md is the plan for memory, launch and run time, with what was done and measured.
  Host's runner is built ahead on `apksim-init-runner`, and Robolectric reads the app's manifest while it builds it
  (`getChildren`): one that got there before `AppInfo.load` named the APK kept the standby warm-up's empty manifest,
  and the app ran with Robolectric's default Application, theme and data folder and none of its own resources ("No
  package ID 7f found"; 0.58.0, first launches beside the startup cache's training, under load). `SimRunner`'s factory
  notes such an answer (`manifestWithoutApk`) and Main builds the runner again once the APK is known (one stderr line);
  an overlapped URL launch keeps its runner, its manifest coming later on purpose. `scripts/late-manifest-check.sh`
  (CI, `ci-smoke.sh` app part; on the Mac with a new state folder) holds the APK cache's lock to make it happen.
- `FrameworkFlattener` (B2, `scripts/build.sh` -> `work/runtime/android-all-flat.jar`): offline ASM rewriter that
  flattens unshadowed non-native `invokedynamic` trampolines (97%), reflective `<clinit>` trampolines, and unshadowed-
  hierarchy `$$robo$init()` sites (using `InvokeDynamicSupport.NO_SHADOW`), stamp-cached and toggleable with
  `APKSIM_FLAT_FRAMEWORK=0`. It also redirects the framework's calls into JDK internals to `JdkInternals`
  (robolectric-overrides.md). `package-release.sh` and `docker/Dockerfile` strip duplicate `*.class` from
  `android-all-instrumented-*.jar`. With B2, cold launches and standbys default to `-XX:TieredStopAtLevel=1` (matching
  C2's 120 fps with lower CPU/memory; `APKSIM_STANDBY_C2=1` restores C2 on standbys, `--jvm -XX:TieredStopAtLevel=4` on
  cold). `scripts/relocate-libs.java` also strips per-entry SHA-256 digest blocks from `META-INF/MANIFEST.MF` (such as
  `bcprov`'s 7,214 `Name:` entries, ~2.5-3 MB of `LinkedHashMap`s per process).
- `MappedClassPath`: replaces `AppClassLoader`'s `URLClassPath$JarLoader` entries (other than `apksim.jar`) with
  read-only `MappedByteBuffer` ZIP readers and evicts `sun.net.www.protocol.jar.JarFileFactory`'s static `fileCache`
  (`--add-opens=java.base/sun.net.www.protocol.jar=ALL-UNNAMED`). `android-all-flat.jar` stays its own group (exact
  `file:` `CodeSource` for `InstallState` and `health.Store`) and the remaining library jars merge into one unified
  group (splitting only on `META-INF/services/` collisions, shrinking `URLClassPath.loaders` from ~37 to ~3). Multi-
  release entries are resolved at index build time; the compact open-addressed CEN hash tables are pre-built during
  single-threaded `Standby.await()` (0 ms on launch) and kept across idle trims to avoid post-idle rehash hitches
  (`DexFile` string/member caches and `ClassCache` parsed pack indices are dropped on `HeapTrim.idle(true)`). Installed
  only in single-threaded `Standby.await()`, never while app threads run and never during `-XX:AOTMode=record`.
  `APKSIM_MAPPED_CLASS_PATH=0` (standbys/warm launches) or `-Dapksim.mappedClassPath=false` (cold) disables it.
  `SimRunner$FlatLoader` also delegates `getResource`/`getResources`/`getResourceAsStream` to the system class loader
  and closes its inherited `URLClassLoader` so context-classloader resource lookups never reopen a second copy of the
  36 jars.
- Track A4 footprint results (2026-12-13, packaged release against `v0.88.0` on `apksim-testapp-0.88.0.apk`, 8
  interleaved rounds of `footprint-gate.json` + 10 rounds of `startup-gate.json`, 0 memory pressure events): standby
  147 → 100 MB (-32.0%), idle instance 207 → 130 MB (-37.2%), **with standby 354 → 230 MB (-35.0%, 16 MB under the
  246 MB budget)**; warm first frame 256 → 238 ms (-7.4%), cold 762 → 782 ms (+2.6%), Shader/fling 120 fps unchanged
  (118.1 fps / 94% on 120 Hz pace). Key fixes: `HwRenderer.close()` stopping `apksim-raster` so `HardwareRenderer`'s
  native proxy Cleaner runs (-17 MB/process), 128×160 `StandbyWarmup` surface with 1:1 bitmaps + lazy GPU scratch
  buffers (-14 MB/process), C1 standbys + `-XX:SoftRefLRUPolicyMSPerMB=0` (-36 MB across the pair), one-time full idle
  trim + `malloc_zone_pressure_relief`/`malloc_trim`, `ZipArchiveHandle`/`ZipFileRO`/`FileMap` mapped ZIPs for
  Robolectric resources, `MappedClassPath` + `FlatLoader` resource delegation + `JarFileFactory` eviction, and
  `DexFile`/`ClassCache` idle trimming. Measured and not kept: `-XX:+UnlockExperimentalVMOptions
  -XX:+UseCompactObjectHeaders` (JEP 450 on JDK 24 grew `app.aot` from 101 to 105 MB and its RW dirty mapping from 31
  to 35 MB, raising standby footprint 111 → 114 MB).
- Per-APK AOT cache (`ApkAot`, `apksim --build-apk-aot [--background] [--wait-pid PID] [--test TEST.apk] APK`, PR 830): a second JDK AOT
  cache per APK, in `STATE/cache/cds/KEY.{jar,aot,stamp}` (KEY: the APK's inode, size and mtime, digits only, or no
  cache: `apk_cds_info` calls `/usr/bin/stat` by its path on a Mac, as GNU coreutils' `stat -f` ahead of it in PATH
  gave file system text for a name and no cache was ever built, issue 1113; the stamp holds the
  folder, the runtime jar's, flattened framework jar's and `app.aot`'s stat, and the class path, any change
  invalidating it). `ApkAot` takes the APK's startup hints (`PKG.classes`, recorded before the first frame by
  `AppClasses`; one sandboxed `--no-network --fresh --exit-after-first-frame` launch makes them if missing) and their
  translated classes from the class cache, adds referenced APK classes one hop out with their supertypes, recomputes
  stack map frames offline (ASM `COMPUTE_FRAMES` over APK, framework and JDK), writes an uncompressed jar, then runs
  `-XX:AOTMode=record` in the normal sandbox (`--no-network --fresh --no-autofill`, a temporary data slot) and
  `-XX:AOTMode=create` (runs no app code). A cold launch with a current stamp puts that jar on the class path and that
  cache in place of `app.aot` (`-Dapksim.apkAot=true`), so the APK's startup classes and Compose/Kotlin lambdas come
  from clean shared file pages rather than private Metaspace (the launcher's comment: ~9 MB less idle, a faster cold
  first frame). Built in the background (`apksim-client detach`, `taskpolicy -c utility` / `nice`, log in
  `cache/cds/build.log`, one build at a time through `build.pid`, a `KEY.failed` marker stops retries until
  the runtime changes, after a timeout only from the second one on; the 5 built last are kept) by the first eligible cold launch that finds none. Eligible: a cold launch (not a standby, so warm
  launches do not use it), not beam, `--jvm` (but for `-Dapksim.gapsAtExit`, which corpus-run.py adds; a test run: below), `--debug`, `--coverage`, `--ui-inspect`, `-Dapksim.deps`,
  `-Dapksim.classCache=false`, `APKSIM_AOT_RELOCATE=1` or `APKSIM_FLAT_FRAMEWORK=0`, with `app.aot` built for this
  folder. Asked for by name it must be there at the end (issue 1176): `--build-apk-aot` without `--background` exits 0
  only with a current cache (the launcher looks at the stamp, not at `ApkAot`'s status), else 2 for a bad command line
  or 1, with a line saying why, and waits up to 15 minutes for another build; `train.sh` then exits 3, with the framework
  cache kept (1: that was not built). `setup.sh` goes on after a 3, the image trains with `APKSIM_APK_AOT=0` (it ships no
  such cache), and `--background` always exits 0 (background training asks for no such cache). `check-train-status.sh` (quick check).
  `APKSIM_APK_AOT=0` turns it off, `APKSIM_APK_AOT_AUTO=0` only the background build. The sandbox denies the
  app writes to `cache/cds/`.
- Per-APK AOT cache, test runs (`ApkAot --test`, `TestAot`, `APKSIM_TEST_AOT`): a process of `--instrument` uses a cache
  of its *pair*, the app's and the test APK's classes (KEY is both APKs' inode, size and mtime). It is used whenever
  there is a current one, and built only with `APKSIM_TEST_AOT=N`: the run that builds it gains nothing (below), so it is
  for running the same two APKs again and again. Then the pair's processes get
  `-Dapksim.testClasses=STATE/cache/test-classes/KEY`, and the first of each test class that passes leaves a list of the
  APK classes it loaded (`TestAot.finish`); the next process that finds N lists and no cache starts `--build-apk-aot
  --background --test TEST.apk APP.apk`, as above, and nothing waits for it. The same command without `--background`
  builds it from whatever lists there are (exit 1 when none). The classes are the lists' and their referenced APK
  classes one hop out. The recording is one of the listed tests run again, offline and for 180 s at most (the one
  under 15 s that loaded most), after which `TestAot` loads the rest of the classes without initializing them; should
  that test fail to end, a process that only boots is recorded (`-Dapksim.aotBoot=true`), under the same limit; making
  the cache from the recording may take 300 s. The recording process ends through the JVM's exit, which writes the configuration's resolved
  constants (`@cp` lines: none without it, and no error), not with a test run's `_exit` (the launcher sets `-Dapksim.quickExit=false` for `APKSIM_APK_AOT=build` and AOT options). After retraining, existing lists can seed the next build.
  Pruning can drop them two days after the last list was added. `--jvm` options a CI job gives (`-Xmx`, `-Xss`, `-Xlog`,
  `MaxRAM*`, heap dumps, the JIT's limits, `-D`) keep it; any other, `--coverage`, `--debug` and `-Dapksim.deps` do not.
  A worker (`--test-worker`) uses a cache there is and starts a build as any other, but leaves no list: what it loaded
  is every unit's, or the whole suite's when it listed it, and no test class's. A listing leaves none either, and a
  process that fills the caches beside its listing (`--prepare`) also starts no build (both would translate the same
  classes); one that only fills them has nothing to do with the cache. A build is no process of instrument.py's: it takes
  no slot of `APKSIM_JOBS` and is not in what a run says it used.
  A build took 13-20 s at background priority (7-9.5 CPU-s), 131 s on a Mac whose cores the suite itself filled, and
  120-165 MB of disk. The 8 pairs built last are kept, apart from the launch caches' 5, and using one does not renew it:
  a project that runs more than 8 pairs in turn rebuilds each every round and gains nothing. Not tried in the Linux image. What it gives is in docs/perf-plan.md, "A test process's start";
  checked by `scripts/test-aot-check.py` (with `instrument.py --workers` too), load-ahead in test runs (translator-and-caches.md) with it.
- Lazy framework start (PR 830): `LazySystemServices` (`SystemServiceRegistry`'s ~155 fetchers and ~31
  `*FrameworkInitializer`s, extracted by `FrameworkFlattener` into `META-INF/apksim-system-services.tsv`, run at a
  service's first lookup rather than in `<clinit>`: ~450-500 framework classes not loaded;
  `-Dapksim.lazySystemServices=false`), `LazyBinderServices` (~110 AIDL `I*Manager` interfaces at first
  `ServiceManager.getService`, Health Connect only with `--health`, the `health` command or an app asking for it),
  `LazyBouncyCastle` (a "BC" provider that loads the real `BouncyCastleProvider`, ~709 classes and ~6-8 MB, only when
  an algorithm falls through to it; `-Dapksim.lazyBouncyCastle=false`), `LazyShadows` (apksim's override shadows
  registered by name, not loaded), the framework's `resources.arsc` parsed for the default and active languages only
  (`CppApkAssets`: 86% of its 4,251 type chunks are other languages; all are parsed from the mapped buffer once an
  AssetManager asks for another, keeping the value pool and its native id and rebuilding every manager's packages at
  its next configuration: robolectric-overrides.md), Robolectric's `ResStringPool` cache decoded from the mapped buffer on demand,
  `FrameworkFlattener` b2-v13 (`$$robo$$` bodies and constructors inlined, legacy shadows pruned,
  `Typeface.staticInitializer()` a no-op), a smaller `StandbyWarmup`, and `HeapTrim`'s second malloc flush ~2.2 s
  after the idle trim (HotSpot frees C1's arenas every 5 s).
- Memory results of PR 830 (`bench.py 5 TESTAPP --mem`, the PR's local run on the Mac; idle footprints after the
  trim): cold idle 123 → 58 MB, a waiting standby 99 → 44 MB, warm idle 116 → 69 MB, warm with its standby 215 → 113
  MB; test app first frame 824 ms cold, 207 ms warm; Shader tab 115.6 fps (p50 8.1 ms, 95% on 120 Hz pace). A large
  debug APK (SQLite, WebRTC) idled at 97 MB cold with the per-APK cache, where it took 127 MB.
- `FastNativeLoader`: caches Android's serialized system font map in `STATE/cache/framework/fontmap-*.bin` (stamped
  by `fonts.xml` + native dylib; `-Dapksim.cachedFontMap=false` disables).
- `FastNativeLoader`: loads Robolectric's native runtime from pre-extracted `work/runtime`, not a fresh temp dir per launch.
- `Standby`, `StandbyWarmup`: warm launches (see "Warm launches").
- `HeapTrim`, `native/heaptrim.c` (`libheaptrim`): the Java heap's unused pages given back while an instance or a
  standby is idle (docs/perf-plan.md, "Memory, 2026-11-14"). The serial collector keeps every page it has touched:
  the 64 MB young generation is dirty for good after its first fill, and the old generation keeps what it held
  before a full collection. `HeapTrim.idle(boolean full)` (Host.Memory: after startup's first 3 s idle, drops lazy
  `DexFile`/`ClassCache` indices and cached `URLJarFile`s, advances the SoftReference clock with a GC, and if still
  idle runs `trim(true)` to clear dead SoftReferences and compact Tenured; `-Dapksim.idleFullTrim=false` disables;
  re-trims within the same idle period are young-only, made by filling eden with garbage as the JVM has no call for
  one, and a later idle period runs a full trim only after more than 32 MB of growth above the last full trim, at most
  every 30 s) and
  `trim(true)` (a full one: a standby once warmed up, memory pressure; also calls `malloc_zone_pressure_relief` on
  macOS / `malloc_trim` on Linux) arm the
  native side; while armed, JVMTI's GarbageCollectionFinish callback, which runs inside the collection's pause with
  every Java thread stopped, replaces the free part of eden, both survivor spaces and the old generation with fresh
  pages (`mmap` MAP_FIXED over the range, what HotSpot's own commit does; `madvise` MADV_DONTNEED on Linux), only
  above each space's top and only whole pages. Even when disarmed (`busy()`), if a full GC shrinks the old generation
  by more than 1 MB below its prior high-water mark, `gc_finish` immediately discards the freed Tenured tail pages
  without touching Eden/survivors (keeping active video/bitmap/shader footprints flat after bursts). The launcher also
  sets `-XX:SurvivorRatio=4 -XX:MaxHeapFreeRatio=25 -XX:MinHeapFreeRatio=10` (with `-Xmn24m`) so short-lived video
  and bitmap buffers stay in the survivor spaces rather than overflowing into Tenured, and `scripts/relocate-libs.java`
  strips the dead `finalize()` methods on Robolectric's `Asset$_FileAsset` and `Asset$_CompressedAsset` (which
  otherwise pinned multi-megabyte media `byte[]` buffers on `Finalizer` during video playback). `busy()` (Host's next
  frame or input, a standby's hand-off) disarms full/young-space trimming, so a running app's young collections cost
  what they did. The spaces are found through libjvm's own structure table
  (`gHotSpotVMStructs`, by name: Universe::_collectedHeap, SerialHeap's generations, their ContiguousSpaces' bottom,
  end and top), and Java arms only if what was read adds up to `Runtime.totalMemory()` and UseSerialGC is on: any
  other JDK layout or collector leaves it off. Never discard at any other time: outside a collection's pause a
  thread may be allocating there. `-Dapksim.heapTrim=false` (cold launches) or `APKSIM_HEAP_TRIM=0` (a standby
  boots before a launch's options exist) turn it off; `-Dapksim.heapTrim.log=true` prints each trim.
  `scripts/check-heap-trim.sh` (CI, `HeapTrimCheck`) runs it on a plain JVM with a small heap, twice (roomy and
  tight): the spaces must be found on the JDK in use (an unknown layout otherwise turns it off silently), a trim
  must return eden's pages, and checksummed objects must survive trims at every young and full collection while
  three threads allocate. Run it after any change to heaptrim.c and before moving to another JDK.
- `SimRunner`: points Robolectric at the APK. **FlatSandboxBuilder/FlatLoader** load the framework from the app
  class loader rather than Robolectric's instrumenting loader, so the JVM AOT cache can hold it. It also registers
  extra shadows. In running instances (not test runs) `android.os.Trace` is a device nobody traces
  (`untracedDevice`: ShadowTrace's tags 0, every call a no-op), set before every setup since Robolectric's reset,
  the standby's warmup included, turns its checks back on: ShadowTrace threw "Section is already running" for an
  async section begun twice, which ended a large app opening a screen. Test runs keep ShadowTrace as it is.
- `standby.c` (JNI) and `apksim-client.c` (the launcher's client): the warm-launch hand-off.
- `ThreadQos`, `native/threadqos.c`: the priority of the main, drawing and VM threads ("Launches on a busy machine").
- `heaptrim.c` (Mac and Linux): `HeapTrim`'s native side, see above.

## Rules
- **After any Java change, run `scripts/train.sh`** or timings silently get worse (no AOT). The cache is tied to the
  folder path (`work/app.aot.root`), and the launcher warns if it was built elsewhere. An installed release's cache is also stamped with its release (`app.aot.release`, written by `train.sh`): a cache whose stamp differs from `work/release`, is missing, or is older than `work/apksim.jar` counts as another folder (launch without it, retrain in the background), so an install that keeps its path across upgrades does not pass the JVM a refused cache at every launch (issue 645).
- **Launch benchmarks after a build:** after one that changes what the class cache's key covers (the translator,
  `AppClasses`, `ClassCache`: `ClassCache.keyPart`), the first launch of each APK other than the test app is cold (no
  class cache; other builds keep it). Run each APK once before `bench.py`, or compare against a baseline with the same
  cache state. Warm-launch timings swing with machine load (another VM, an emulator): compare interleaved A/B runs,
  and say what a change does on a busy Mac with `bench.py --load cores,2x` (each round takes a quiet launch and a
  loaded one in turn).
- **Memory figures need the machine's state beside them.** `footprint` counts compressed pages, malloc's share swung
  between 47 and 100 MB from run to run before `MallocSpaceEfficient`, and under memory pressure (`sysctl
  kern.memorystatus_vm_pressure_level` above 1) standbys quit and instances collect at once. Compare interleaved runs
  (`bench.py --mem`), and read an idle footprint after the 3 s idle trim, not at the first frame. CI's footprint gate
  holds the test app's idle footprint and its standby's to 5% over a fixed release (docs/startup-gate.md "Memory").
- Keep the young generation small (`-Xmn24m` for running apps, `-Xmn64m` for `--instrument` test runs). 256 MB gave 12-50 ms GC pauses mid-scroll; 16-64 MB
  gives about 1 ms. Measured with `--jvm -Xlog:gc:file=...` while flinging and on the Shader tab.
- The path has no spaces now, but Robolectric breaks on spaces in its dependency dir, so the launcher links
  `work/runtime/lib` (the runtime's class path, translator-and-caches.md "The runtime's libraries") through
  `$TMPDIR/apksim-rt-<hash>`.

## Saved launch options and the Finder opener (issue 802)
The launcher reads `defaults.conf` and `--config NAME` files from `~/.config/apksim` in a pre-pass (before the device
profile) and puts their lines in front of the command line: later options win, so typed ones override. `--config` and
`--no-defaults` are consumed there, so they have no row in `launch-options.tsv`. `apksim config` is `scripts/launch-config.sh`;
`apksim finder` is `scripts/finder.sh` (an osacompile'd applet with a `.apk` document type at Alternate rank; `--default`
uses `duti`). `scripts/check-launch-config.sh` (CI) runs the real loader text. The Finder part was written without a
Mac and is not run by CI. User page: docs/saved-options.md.
