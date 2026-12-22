# App classes, the DEX translator, the APK and class caches, debugging app code

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes
- DEX `const-class` for a primitive emits the wrapper's `TYPE` field. An `ldc` of the descriptor would make
  HotSpot look for a class named e.g. `I`. `primitive-class.dex` exercises a primitive literal passed to
  `Array.newInstance` to make a multidimensional array.
- Translated calls to `Thread.getStackTrace()` include ART's native `VMStack.getThreadStackTrace` frame when
  the thread captures its own stack. Some logging libraries index directly into the Android stack to find their
  caller. The translator applies the adjustment after the call so it preserves virtual dispatch and adds no
  apksim frame to the capture. `stack-trace.dex` checks the caller positions and that a terminated thread
  still returns an empty stack.
- `AppClasses`: adds an `apksim:` URL to the JVM app class path. Class bytes are translated from DEX on demand.
  The JDK percent-encodes the name it asks that URL for, so its handler decodes it (`MappedClassPath.decodePercent`, as
  the runtime's own class path does). Without that, a class or Java resource with a space or a non-ASCII letter in its
  name was not found: Kotlin names the classes of a method's body after the method, so a test called
  `when tapped then ...` ran until its first object or coroutine, then failed with NoClassDefFoundError. `EncodedNamesTest`
  in the test app checks it. DEX takes a space in a name only from minSdk 30 (D8 refuses it below), and no comma,
  parenthesis or `+` at any level. Not done: characters outside the BMP (emoji), whose surrogates the JDK encodes one by
  one; and the startup cache of a pair of APKs (`APKSIM_TEST_AOT`, `--build-apk-aot --test`; launch.md "Per-APK AOT
  cache, test runs") when a class the tests load, or one such a class refers to, has a space in its name. The JDK's
  `AOTMode=create` stops with `class list format error`, so no cache is built; the tests still pass without it. An APK's
  launch cache has the same limit when such a class is loaded at startup. Leaving those classes out of the class list
  `ApkAot` hands to `create` should fix it (tried by hand, on a launch cache only).
  DEX files are mapped from the APK (`DexFile` reads a `ByteBuffer`), not copied onto the heap; compressed ones
  (APKs for older Android versions) are inflated once into the APK's cache entry's `dex/` (`ApkCache`) and mapped from there
  (inflating the test app's 36 MB took ~60 ms a launch). Classes are found by binary search of the DEX's sorted
  type_ids (`DexFile.findClassType`), not a map of every class name (~80 ms for 21k classes). `loadAhead` defines
  the classes the app loaded last time (no static initializers, so no app code) on 2 threads while the main thread
  starts the framework: ~100 ms off a launch. Not in a test run (`-Dapksim.loadAhead=true` there for the old
  behaviour): one test uses a few of them, and defining them all was 11-20% of a one-test process's CPU
  (docs/perf-plan.md, "A test process's start"). It and translate-ahead (below) stop at the first frame: each worker
  finishes the class in hand and takes no more, since the list includes later screens' classes, which the app then
  loads when it asks for them. On a build whose first frame comes first, the `translated N of M ... ahead` line (and
  `beam-bench.py`'s `ahead` column) counts only what was done by then.
- `ApkCache`: the per-APK folder in `STATE/cache` (manifest, extracted `.so` files, inflated DEX), named
  `<file name>-<16 hex>`: CRC32 and Adler32 of the APK's ZIP central directory and its length, so a copy, `touch` or
  re-download of the same build reuses it (keyed by mtime, every rebuild and CI run left another, ~370 MB for a large
  app, for good: issue 125). Taken on a thread of its own at the top of `Main` (~2 ms: SHA-256's provider lookup was
  ~60 ms of a cold JVM, CRC32C and String.format ~3 ms interpreted), under a shared lock on `cache/apk-cache.lock`;
  the process then holds a shared lock on `<entry>/in-use.lock` until it dies and touches `<entry>/last-used`.
  A sweep runs at most once an hour (`cache/apk-cache.swept`), 3 s after startup on a background thread, or from
  `Standby.halt` (before the client gets its exit code, up to 10 s: told first, the next launch could start while
  this process still held the data slot) when the launch ends sooner: Runtime.halt would kill the thread, and short
  test listings never swept. It lists and sizes entries without a lock (a launch's take
  waits for an exclusive holder), picks those not this process's and unused for 10 minutes (unused 14 days first,
  then least recently used until the rest fit in `-Dapksim.apkCacheMB`, default 2048), then under the global lock
  held exclusively checks each again (used since, or locked: kept) and moves it into `cache/.apk-cache-trash/`,
  emptied after the lock (no entry can be named that: an entry's name ends in -16 hex). Old
  mtime-named entries (no lock file, so one may be running unseen) go only once 14 days unused by their manifest's
  mtime, never for the cap. File locks, not PIDs, as containers sharing a cache
  volume repeat PIDs. `scripts/apk-cache-check.sh` checks it (CI: `ci-smoke.sh`).
- `ClassCache`: translated classes kept between launches in `work/cache/classes/<runtime hash>/<dex crc>.pack`.
  An entry is used only while the "is X an interface?" answers it was translated with still hold, and the
  hierarchy answers a retargeted super call used (the translator's only inputs from other classes; each kept as 14
  bits of a hash in two one-byte answers, so a changed hierarchy leaves a stale entry in use once in ~16,000).
  `<package>.classes` lists what the app loaded, so worker threads pre-translate the classes of changed DEX files once
  the app asks for its first class. `--jvm -Dapksim.classCache=false` turns it off.
  *A pack* ("AXC2", `ClassCache.Pack`) is mapped, not read: its classes one after another, then a table of name hashes
  and offsets sorted by hash, in which a class is found when it is asked for. The old format was read whole into a map
  as the pack was opened, which a pack holding every class of its DEX file made dear for each test process.
  *Saves merge*: a save takes `save.lock` in the folder, reads the pack that is there then and adds its classes to it
  (raw copies of the entries), and renames the new file over it. Before, a process wrote what it had read at its start plus its own, so
  of the test processes that ended at the same moments the last to save lost the others' classes (the test app's packs
  were 33 MB after a first run of its suite in 4 processes at a time and 40 MB after the second). A lock not had in 3 s
  (a stopped process holds it) is done without, from then on at once. A damaged pack counts as empty until its file is replaced.
  *In a test run* a process looks again (at most every 50 ms a DEX file, by the file's inode and size) at a pack that
  lacked a class, for what another process has saved since: an `apksim --prepare` beside it, or its neighbours.
- `Prepare` (`apksim --prepare [--instrument TEST.apk] APP.apk`, also written `--prepare APP.apk TEST.apk`): fills what
  a first run would fill, running none of the APKs' code: `ApkCache`'s entry, and every class of every DEX file
  translated into its pack (`AppClasses.translateAll`: a DEX file at a time, on two thirds of the cores,
  `-Dapksim.prepareThreads`), under `prepare.lock`, so a second one beside it waits and finds the packs (60 s at most, then it goes on without the lock; a listing gives up after 5 s). A pack filled so
  says it is whole, and the next call only opens the files (~0.15 s, the JVM's start included). It works out no content
  index (an index entry costs as much as translating). Exit 0, also when there was nothing to do. With `-e log true`, or as `--workers`' first `--test-worker`, a process lists the suite and fills
  the caches on a thread beside it (`Prepare.beside`), ending when both are done, or 30 s after the listing (`Prepare.await`: a stuck fill once failed the listing by its `--test-timeout`): what `instrument.py` does
  (docs/parallel.md "A machine's first run"). It starts cold (not handed to a standby) and takes the launch options that change the
  translation (`--debug`, `--coverage`), which have packs of their own.
  Whole packs are 2-3 times what a suite loads (112 MB for the test app's pair, 168 MB for a large app), so
  A sweep also drops the temporary files of saves killed over an hour ago (a whole pack's can be 170 MB). `ClassCache.capPacks` keeps the folder under 2 GB (`-Dapksim.classCacheMB`), dropping the packs used longest ago, never one used
  within the hour; it runs with the sweep after a save or a fill. `scripts/class-cache-fill-check.sh` checks all of it.
  The runtime hash (the folder's name) covers what a translation depends on, not the whole of apksim
  (`ClassCache.keyPart`): the entries of `dev/apksim/dex/`, `AppClasses` and `ClassCache` (and their nested classes),
  the stand-ins outside `dev/apksim/` an app's code may call (window extensions, GLES, wearable: what a translation
  learned about a class the app does not define, whether it is an interface, is never checked again), the class
  path's jar names (framework, Robolectric and ASM versions), the names of `android-all*.jar` in Robolectric's
  dependency folder (the launcher puts `android-all-flat.jar`, a constant name, on the class path in place of the
  instrumented jar it was made from) and the JDK's release (it answers for `java.*`). Not apksim's copies of
  Robolectric's classes, which differ from Robolectric's own (whose jar's name is keyed) only in their code and which
  no app names, nor its copy of JUnit's (a test APK brings its own), nor the jar's manifest (the JDK that built it).
  It used to cover every entry of the jar, so every release and every local build started every app's classes again:
  of the 95 upgrades from one release to the next so far, 65 changed none of the classes the key now covers and no
  dependency's version (all ten from 0.72 to 0.82, and 5 that changed only the Robolectric copies). First frame after
  an upgrade, local, medians of 3 interleaved against 0.82 (which kept nothing): the large R8 app 565 ms on 0.82, 238
  ms when the release keeps the translator (cached: 232), 332 ms when it changes it (hints carried over, below); its
  debug build 1152, 401 and 696 ms (cached 399); the test app 490, 173 and 318 ms (cached 179). The rest of apksim reaches translated code only through what
  the translator writes: it names the runtime classes its output calls (`SimClock`, `GpuCanvas`...) as strings, so
  changing one of those calls means changing the translator. `scripts/class-cache-key-check.py` (CI quick checks)
  reads the constant pools of the translator and of the keyed classes, and fails on an apksim class outside the key
  that one uses (unless its `ALLOWED` table gives the reason it cannot change a translation: `AppInfo` and
  `BaselineProfile` only choose what to translate ahead, `ResourceHits` is used at run time only...), on a system
  property the translator reads that `ClassCache.open` adds no suffix for, and on a class or resource the translator
  loads by name. It runs `ClassCacheKeyCheck` first, with apksim's class path, for what a reference scan cannot see:
  each class outside `dev/apksim/` the key leaves out must be a copy of a class of another jar on the class path, of
  the same kind (interface or class), or one of apksim's own two it lists with the reason no app names them
  (`ApksimClock`, a thread of the `FailOnTimeout` copy); every `KEYED_CLASSES` name must be a class of the jar; and the
  key must change with the `android-all*.jar` names and the JDK's release. Narrowing the key to the translator alone,
  or dropping one of those inputs, fails it (each tried). Failure
  bundles' `runtime:` line names the whole jar (`ClassCache.jarHash`) and this key. `scripts/build.sh` renames a new
  jar over the old one while instances run, and a key read from the new jar would keep the old translator's output
  until the translator next changed: each process notes its jar first thing (`ClassCache.JarNote`) and keeps no
  classes if the file has changed by the time it reads the key (a rename during the JVM's own start is not seen).
  `scripts/check-class-cache-hints.sh` (CI quick checks) renames a file over a running check's jar, one of another
  time and one of another size, and checks that the key is the same from a copy of the jar in another folder and
  from one with its entries in another order and of another time (how two machines' builds differ).
- Load hints outlive the key (`ClassCache`): which classes an app loads does not depend on the translator, so a launch
  with none under its own key takes the newest under another (this machine's folders, or a beamed build's own cache,
  before its siblings'; read only, saved under the new key at the first save), and `sweep` links an old key's hint
  files into the current folder (when it has none for that app, and they are under 14 days old; a link, as a rename
  would replace a list another process had just saved there) before deleting the rest. It judges another key's folder
  by the folder's time, which every launch that opens the folder sets: one that finds every class cached writes
  nothing into it, and a `--debug` or coverage launch's sweep dropped a folder in daily use that had gone a day
  without a save. The first launch after a translator change then translates ahead what the app will load instead of
  speculating: the test app, `translated 2824 of 2851 classes missing from their pack ahead in 133 ms`. More threads
  for that do not help: 9 or 11 instead of 6 (`-Dapksim.translateAheadThreads`, on the launcher's warm list) made such
  a launch slower (the debug build 646, 694 and 700 ms, the R8 app 349, 363 and 379 ms; medians of 3, interleaved). A
  hint file is touched when read, as a pack is: a save rewrites it only when the app loaded a class it did not name,
  so an app that loaded the same classes every launch lost its list two weeks after it last changed.
- Load hints are kept per package (`AppClasses.hints`), so a debug build can find its minified build's list, in R8's
  names: the test app's debug build reached its first frame in 582 ms with it, its main thread translating all but 10
  of its classes itself. Such a list is not used: when fewer than a quarter of 64 names spread over the list are
  classes of the APK, and those, scaled to the whole list, come to fewer than one in 50 of the APK's classes, the
  launch speculates as if it had none (`load hints: 1 of 64 sampled names are classes of this APK, about 33 of its
  34818 classes (another build's list), not used`): 724 ms against 711 with no list (using the list, as before: 977
  against 701, in a run of its own; medians of 5, interleaved, on a busy machine). The share alone does not tell the
  two apart: a list only grows, with every class either build loaded (the debug build's test runs add thousands), so a
  build's own names can stay a minority of its package's list for good. A list that a launch of the build, or of an
  earlier build of it, added to holds the classes that launch loaded, a ninth to a third of the APK's (the test app's
  debug build 4,115 of 34,818, its minified build 2,123 of 7,239, the large R8 app 2,983 of 11,199); another build's
  holds the few names its R8 rules kept (24 of the debug build's classes in the minified build's list). Refusing every
  list under a quarter of the sample whose build had nothing cached made a rebuilt build's first launch (new DEX
  files) slower than using it: the minified test app, its names a quarter of the list behind the debug build's, 127 ms
  over its own list alone where using the list costs 60; the R8 app, its list four fifths other names, 174 where using
  it costs 6 (medians of 5 differences of interleaved pairs). A sample, not every name, because the threads that use
  the list wait for the check (and find each name anyway, in parallel): with every name checked, and each hierarchy
  answer's hash worked out once per key instead of once per question (`AppClasses.shapeHashes`), the debug build's
  cached launch took 427 ms against 0.82's 400 (medians of 3, interleaved); with the sample and the memo, 401 against
  399 (medians of 5). `scripts/check-class-cache-hints.sh` (CI quick checks) checks the rule at its bounds, the
  borrowing, the sweep's links and limits and the times a launch sets; each behaviour was shown to fail it on a jar
  with that behaviour broken.
- First launches with no load hints (`AppClasses.startSpeculateAhead`): 2 threads (3 from 12 cores: cores / 4, between 2 and 3; `-Dapksim.speculateThreads`) translate
  speculatively, a translation kept only if the app asks for its class before the first frame: the classes each class
  the main thread loads refers to (in front), a walk from the manifest's classes (capped at 400) and, when the APK has
  one made for it, the classes its baseline profile names (`BaselineProfile`: `assets/dexopt/baseline.prof`, ART's
  format V010_P, which the Android Gradle plugin writes for release builds; a DEX file's checksum there is its zip CRC,
  not its header's). With a profile, the queues keep to its classes, because most of a class's references are never
  loaded, and the walk is not capped. The large R8 app's profile (its own: it names the app's classes) names 5,772 classes, 96%
  of the 2,983 its first frame loads, in name order, which says nothing of load order (nor does the DEX files' class
  order: rank correlation 0.06 with the load order). One made of the libraries' rules alone holds the app's own
  classes back: the test app's minified build's names 75% of what it loads, and keeping to it slowed that first launch
  (910 against 441 ms, medians of 3). So a profile that does not name the activity the launch starts is not used
  (`baseline profile: 2726 classes, not used: ...`), and one that misses more than one in eight of the classes the app
  asks for, from the 200th on, is dropped mid-launch (`AppClasses.profileAsk`; the R8 app's misses stay under 5%).
  The R8 app's first launch, local, no class cache, medians of 5 interleaved: 633 ms without the profile and 539 ms
  with it (5 threads: 534 ms) one day, 542 and 514 ms another; 355 ms with exact hints and no translations (the main
  thread still translates 500-1,000 classes itself without them), 250 ms cached. `-Dapksim.baselineProfile=false`
  turns it off (on the launcher's warm list, as is `-Dapksim.speculateThreads`). `ci-smoke.sh`'s `minified` part
  checks that its first launch in the image finds, parses and matches its profile, and
  `scripts/check-baseline-profile.sh` (CI quick checks) reads profiles it encodes back field for field, refuses
  malformed ones (every cut of the file, sizes past it) in time without allocating what they claim, and with the
  minified APK there matches its profile to its DEX files by zip CRC (in CI the `minified` leg does that, which has the APK).
  A DEX file with a new CRC is not all new (issue 558): a rebuilt debug app changes nearly every file's checksum while
  ~99.7% of its classes are what they were, a string added anywhere moving every later index. Each saved class is also
  in `<package>.index` (content hash -> the pack holding it, entries whose pack is gone dropped at each save), by
  `dex/ClassHash`: a hash of the class's definition (header, system and runtime annotations, fields, methods, static
  values, source file name, code walked instruction by instruction) with every index operand resolved to the name it
  stands for. A class missing from its DEX file's pack is looked up there, and a hit is used and copied into the
  new pack, so the next launch takes the ordinary path (`saved N translated classes (M found by content ...)`).
  Anything the walk cannot read (invoke-custom, method handles, an unknown opcode) gives no hash: that class is keyed
  by its DEX file alone. `has(..., null)` asks the class's own pack only. Hashes of classes this process translated are worked out at the save (before anything leaves `fresh`; an exit's `flush` makes the saver let go at once) (idle saver thread; an exit gives them 1.5 s, the rest go unindexed; a test run (`--instrument`) hashes on one thread and gives the saver and the exit 150 ms each, issue 602), not on the translating thread, and the load-ahead workers do the content lookup in parallel, not the planner serially (issue 571). Known miss: const-string/jumbo against const-string (a string index crossing 65,535 between
  builds) changes the instruction's size and so the offsets after it, so that class hashes differently. The hash is worked out outside the cache's lock, and
  only once the index has an entry. The index is not age-swept (each save drops entries whose pack is gone); two
  processes saving at once keep the last writer's (missed reuse, never a wrong class); a beamed instance's content lookup also reads, read only,
  the caches of up to three earlier builds of the same package from the same site and signing key
  (`-Dapksim.beamSiblingCaches`, `Serve.beamSiblings`, issue 578; `scripts/check-class-cache-siblings.sh`, CI). Issue 583:
  a build whose own cache holds its `identity` and a pack gets no siblings (its signers, a read of the whole APK, are
  not needed); a new build's first launch takes the newest sibling's load hints (so lookups run on the ahead workers);
  the siblings' indexes are read on a thread of their own as the cache opens; and a save keeps index entries whose pack
  is in the seed (a beamed launch's index named only the packs it rewrote, and the agent moves it over the build's).
  Measured through a real agent on two debug builds of a large app (socket to first frame): a new build 4.3-4.5 s
  before, 3.5-3.6 s after (5.6 s with no earlier build), the same build again 3.4-3.6 s before, 2.4 s after. Off with
  debug info or coverage, and `-Dapksim.classContent=false`. `scripts/class-hash-check.java OLD.apk NEW.apk` hashes and
  translates every class of two builds: equal hashes must translate to equal bytes (exit 1 otherwise) and it counts
  the classes that translate alike but hash apart. It saves once translating pauses for 3 s, and again on the way out (`quit`, closing the window, Cmd+Q,
  `--exit-after-first-frame`), so `scripts/train.sh` leaves the test app's cache warm.
- `dex/`: the **DEX→JVM translator** (written from scratch; dex2jar miscompiled code and took 30 s). One Dalvik
  register is one JVM local; union-find type inference over values. A handler sees the registers before an
  instruction that can throw (returns cannot), and only there: merging more (a handler's live registers at every
  block of its range, or at a return) typed ints and floats as references and dropped them
  (`-Dapksim.debugTypes=owner/Class.method` reports such a merge). Methods over 64 KB are split automatically
  (`emitSplit`). Long straight-line blocks get extra boundaries so they fit into chunks. An invoke or filled-new-array stays with its move-result. A chunk holds 2,500 DEX code
  units, about 12 KB of JVM code in most initializers. When a chunk is still over the limit (a call with 40 arguments
  is 3 units and over 200 bytes), `ClassTranslator` translates the class again with half as many units for that
  method, until every chunk fits (issue 1047, `wide-calls.dex`). Overloads that are both split name their chunks apart
  (`fill$apksim$0`, `fill$1$apksim$0`): with one name the JVM ran one overload's code for both. A single oversized
  instruction can still exceed the limit.
  **Locks in a split method** (issue 1094, `monitors-d8-debug.dex`, `monitors-r8.dex`): a JVM method must release the
  locks it took, so no chunk takes one. A chunk that reaches a monitor-enter or -exit leaves the object in the result's
  register slot and returns `-2 - instruction`; the driver, the split method itself, does it and calls the chunk with
  the next block. So a `synchronized` block may be divided anywhere, be larger than a chunk, nest, and be left by an
  exception or a return; what the monitor instruction itself throws (a null lock) goes to its DEX handlers from the
  driver. A synchronized method is the same: D8 and R8 write its lock as explicit instructions. HotSpot does not compile
  a method whose locks it cannot pair (`COMPILE SKIPPED: ... unbalanced monitors`), so a driver with locks is always
  interpreted; the chunks are not affected. If the stack overflows between driver and chunk, the interpreter releases
  the driver's locks. Before this, a divided block failed with IllegalMonitorStateException and a long one with
  MethodTooLargeException. The driver has the size limit too: a `synchronized` block takes about 88 bytes of it, so a
  split method with more than about 740 of them still fails with MethodTooLargeException (650 worked). Not compared
  with a device; no app has been seen with the shape. The driver gives a monitor instruction its source line when lines
  are translated; `check-translator.sh` runs these two fixtures a second time with `-Dapksim.debugInfo=true` for that.
  It also rewrites app calls: `System.loadLibrary` → `Natives`, `new RuntimeShader` →
  `TrackedRuntimeShader`, `Canvas.draw*(…Paint)` of shapes and paths → `GpuCanvas`, `RenderEffect.create*` → `GpuEffects`,
  `new RenderNode` → `GpuRenderNode`, wall-clock reads (`System.currentTimeMillis`, java.time `X.now()`,
  `Clock.system*`, `new Date()`, `Calendar.getInstance`) → `SimClock`, and Compose's `CursorAnimationState(animate)`
  through `Snapshot.cursorBlink`. `Peephole` then shrinks each method (not with `--debug`): a parameter copy
  is read from the parameter, and an adjacent `xstore n; xload n` with n dead after (liveness, handlers included)
  goes, so a getter is `aload_0 getfield ireturn` rather than 7 bytecodes. ~15% fewer bytecodes, ~4% off a warm
  launch; `-Dapksim.peephole=false` for A/B (its own class cache). The translator runs on every class a launch
  after a change to it asks for, so its data is flat (2026-11-03, from a JFR profile of `scripts/translate-all.java`):
  Peephole and liveness work per basic block over `long` words, labels exist only at block starts (every
  instruction only with debug info), DEX references sit in arrays by index shared across threads' views. That
  halved translation time and allocation; a translator change must leave `translate-all.java`'s output identical
  unless it means to change the bytecode.
- **A line counter (`--coverage`) stays out of a try range whose handler reads an object from a register that holds none
  there** (`MethodTranslator.misleadsHandler`, `coveredTries`). A counter cannot throw, but HotSpot takes its bytecodes for
  ones that can: a GC that finds the method interpreted follows them to the handler with the registers as they are, and
  ends the process ("Rewriting method not allowed at this stage") when one is an int where the handler wants a lock. It ended a
  CI run with `--coverage` in `SystemLimitsTest#networkCallbacksRunOutAt100`, and only when a GC came at that moment. The other counters stay inside: one outside
  every try while a lock is held would keep the method from being compiled. `check-translator.sh`'s third pass covers D8's
  debug fixture and collects inside such a method; the translator before the fix ends the JVM there every time.
- **React Native timers** use a deadline from `nanoTime()` in `JavaTimerManager.createTimer`. The frame
  callback compares it with a Choreographer timestamp. The host JVM can have days of uptime while the simulated frame clock has seconds.
  `MethodTranslator` uses `android.os.SystemClock.uptimeNanos()` for that read, both through the React Native
  wrapper and after R8 inlines it (`ReactTimerTest`). Other reads keep host time, so polling loops can make progress.
  During a normal launch a worker can create a timer partway through a looper turn. `FrameTimerClock`
  projects the elapsed part of the turn onto simulated uptime without advancing the looper, bounded by
  the amount Host can catch up. Before polling, Host adds the requested idle sleep to the 50 ms
  allowance. The next frame anchor resets it. Instrumentation has no Host anchor and keeps its existing clock.
  `scripts/worker-timer-check.sh` exercises both call sites during one main-thread turn.
  The match follows a relocated `react/modules/core/JavaTimerManager` and its own `react/common/SystemClock`.
  In a video player, a relocated copy scheduled a 295 ms tap timer six days ahead of the frame clock. With both on uptime,
  tapping the video paused it, resumed it and paused it again. The D8 and R8 fixtures count both clock reads
  and check that a different caller, method or wrapper namespace still uses host time.
  In React Native 0.86.3, repeating timers reschedule
  from the frame itself and idle callbacks already use Android uptime. To check the full path, use the
  [Expo example in #1055](https://github.com/aglose/apksim/issues/1055) and verify the rendered text contains
  `setTimeout-0`, `setTimeout-200`, `setTimeout-3000` and `requestAnimationFrame` after the first frame.
- **Byte Buddy advice** (`MethodTranslator.parametersInPlace`, `ClassTranslator.isAdvice`): a method annotated
  `@Advice.OnMethodEnter` or `@Advice.OnMethodExit` (any package ending in `/asm/Advice`, so relocated copies too) keeps
  a parameter it may write in its argument slot, with or without debug info. Byte Buddy
  inlines advice code into the advised method and maps the advice's parameter slots onto that method's, so MockK's and
  Mockito's exit advice set the mocked call's answer with `returned = callable.call()`. Other methods' written
  parameters get a copy at entry (`copyParams`), and the write went to the copy: every inline mock answered null
  (instrumentation-tests.md, "Inline mocking"). The parameters it may write (`ClassTranslator.writableParams`) are those
  Byte Buddy takes a write to: `@Advice.Local`, and an `@Advice` annotation with `readOnly = false` (`Return`,
  `Argument`, `This`, `Enter`, `Exit`, `Thrown`, `FieldValue`, `AllArguments`; the default is true). MockK's and
  Mockito's answers go to `@Advice.Return(readOnly = false)`. The others keep the copy: D8 `--release` reuses a dead
  parameter's register, and Mockito's `MockMethodAdvice.enter` got its dispatcher stored in the slot of the
  `@Identifier String` constant ("Cannot write to constant value", so no inline mock was made). A register D8 also uses
  for a value of another kind or width keeps its copy even when the parameter is writable, or Byte Buddy would write
  that value into the advised method's argument; one of the same kind cannot be told from a write and is stored in
  place (none in MockK 1.14.11 or Mockito 5.11.0). Fixture: `testapks/translator-fixture/advice.dex` (`advice/`:
  `Checks` built with `javac -g` and D8 `--debug` as a library jar is, `Reuse` with D8 `--release`), in which
  `TranslatorCheck.adviceParameters` finds a writable parameter copied at entry (7 without any of this) and a store to
  a read-only parameter's slot (4 with every parameter kept in place). Not done: D8 `--release` removes the exit advice's
  `returned = callable.call()` itself, as nothing reads the parameter after it, so with a test APK dexed that way an
  inline mock is made but its stubs answer null, whatever the translator does. `translate-all.java`: the test app and a
  large app (96,916 classes) identical; in test APKs
  only the advice classes (MockK's three, Mockito's `MockMethodAdvice` and two nested ones).
- **Super calls to an interface's default**: HotSpot takes an `invokespecial` of an interface method only through a
  direct superinterface of the caller; ART's invoke-super naming an interface runs that interface's default
  (`FindVirtualMethodForInterfaceSuper` on the named interface) whatever the path to it. R8 leaves calls naming an
  indirect one (issues 275, 299, 522), and `MethodTranslator.emitInvoke` retargets them: to the direct superinterface
  that reaches the target, or to the direct superclass when the target is reached only through the superclasses'
  interfaces and nothing on the way redeclares the method. Where something on the way does redeclare it (Kotlin's
  compatibility bridges in React Native: `ReactScrollViewManager.removeAllViews` and 51 more view managers' bridges do
  invoke-super `IViewGroupManager.removeAllViews` past `ViewGroupManager`'s own bridge; `AwakeTimeSinceBootClock.now`
  past its interface's), the class gets the named interface as a direct superinterface too (`ClassTranslator`
  translates it again with it, `addedInterfaces`), so the call stays as written and runs what ART runs. The class is
  that interface already, through its superclass or interfaces (checked, every class on the way the app's), so no
  type, cast or virtual selection changes; `getInterfaces()` lists one more. Before, the call kept its owner and threw
  `IncompatibleClassChangeError` when reached (demodulate crashed at its first dismissed dialog). Fixture:
  `SuperCall3` (overriding superclass), `SuperCall4` (redeclaring own interface). Only those classes' bytecode changed
  (`translate-all.java`: the test app identical; jitsi 56 classes and demodulate 48, these and SoLoader's `mapLibraryName` call); the corpus's link check went from
  55 and 43 `icce-indirect-super` to 0.
- **Protected calls on a sibling** (`ProtectedCalls`): ART lets a class call a protected method it inherits from another
  package on any instance (`CanAccessMember` asks only whether the caller is a subclass of the declaring class).
  HotSpot also wants the class the call names to be the caller, a superclass or a subclass of it
  (`Reflection::verify_member_access`), and throws `IllegalAccessError`. javac refuses the shape, but
  play-services-wearable ships it: `DataItemRef.getAssets` calls `DataBufferRef.getString` on a `DataItemAssetRef`.
  Such an invoke-virtual names the closest superclass both share instead: the receiver is one, the same method
  is found from there, and the receiver's class still selects what runs. Methods keep their access flags (making each
  protected method public changes every class that has one, and what `getModifiers()` says). Only classes with a superclass of the app's in another package
  ask the hierarchy anything, as each question is kept in the class cache and checked when the class is read: 15,261
  questions in the test app against 1,143 before, its class cache 1% larger, cold launches the same within noise. Bytecode
  (`translate-all.java`): the test app (debug and minified) and the Wear test app identical; of
  play-services-wearable 18.2.0 and its dependencies (1,353 classes) that one class. Fixture: `ProtectedSibling`; only
  the D8 build fails without this, as R8 makes the method public. `link-check.java` applies HotSpot's rule. Not done:
  protected fields and constructors, a method declared by a framework class, a shared superclass that is itself
  package-private in another package.
- **Reflective access** (`dev.apksim.dex.ArtAccess`): ART's `Method.invoke`, `Constructor.newInstance` and `Field`
  reads and writes check only the member's own access against the caller (reflection.cc `VerifyAccess`), so a public
  member of a class that is not public is reachable from any package; the JDK checks the class's access too and throws
  `IllegalAccessException`. React Native's prop setters (`ViewManagersPropertyCache`) call public setters of
  react-native-svg's `VirtualViewManager$c`, a class that is not public, and demodulate's Settings tab crashed on it.
  R8 had stripped the class's inner-class record, so widening only nested classes would not have reached it, and
  marking every translated class public would change what `getModifiers()` reports. Instead, before each of app
  code's `Method.invoke`, `Constructor.newInstance`, `Field.get`/`set` and the eight primitive `getX`/`setX` pairs,
  `MethodTranslator.emitInvoke` passes the member, the receiver and the calling class (an `ldc` of the class being
  translated) to `ArtAccess.method` (by way of `JniNames.method`, "Class names with slashes")/`constructor`/`fieldRead`/`fieldWrite`, and makes the call as written on the member
  that comes back. That is the member itself for a public member of a public class or one already accessible (the
  usual call: two flag reads), and when ART would refuse the call too (a package-private or private member from
  elsewhere, a protected one on another class's instance, a final field written without `setAccessible`); else an
  accessible copy of it, made once per member and cached (found among `getDeclaredMethods`/`getDeclaredFields` by `equals`, which compares the type too: R8 gives fields of different types one name, and a by-name lookup could return the wrong one; no fixture case, as Java source cannot declare such a pair). The cache holds members strongly (apps do not unload classes), and remembers a member the JDK will not open (a named module's, `trySetAccessible` false) so a refused call does not search again. The call stays in the
  app's class, so a caller-sensitive target (`Class.forName` through `Method.invoke`) still sees the app's class and
  loader; and the app's own object is never made accessible, so a `Field` opened for a read by its own class still
  refuses a write to a final field, and a private `Method` opened for its own class still refuses another class (a
  first design wrapped the call in `ArtAccess` and called `setAccessible` on the app's object: the fixture's
  `forName`, final-field and reuse checks fail with it). Not covered: `Class.newInstance`,
  `MethodHandles.Lookup.unreflect*`, and reflection that runs in framework or runtime code on the app's behalf.
  Fixture: `fixture.Reflect`, `fixture.Sub` and `fixture.hidden.*` (a package-private class's public method,
  constructor and field from another package; its package-private and private members, a final field and a protected
  method on another instance staying refused; `Class.forName` invoked reflectively). In the R8 build R8 makes the
  package-private and protected methods public (so ART would allow those calls there too): only the D8 build checks
  them. Bytecode changes only in classes that call these methods
  (`translate-all.java`: 120 of the test app's 20,849 classes, 73 of demodulate's 7,375, exactly the classes whose
  DEX code names one of them); startup unchanged (`bench.py` interleaved on the test app from two fresh checkouts,
  warm medians 662/492/322/278 ms before against 381/281/266/262 after, the machine busy); the test app's suite
  passes (535 tests, none failed).
- **Final fields** (`dev.apksim.dex.ArtFields`, from `ArtAccess`): code written for Android makes a final field
  writable by clearing FINAL in `java.lang.reflect.Field`'s private `int accessFlags`. Expo does it twice: the dev
  client's `ReactActivityDelegateWrapper.onCreate` replaces `ReactActivity.mDelegate` (issue 1048: a dev build stopped
  there with `NoSuchFieldException: accessFlags`), and `ExpoLogBoxReflectionExtensionsKt.setProtectedDeclaredField`.
  The JDK's Field keeps the same number in `modifiers`, which reflection's filter leaves out. App code's
  `Class.getDeclaredField` and `getDeclaredFields` go to `ArtAccess`, one comparison for any class but Field; for Field
  it hands out the JDK's `modifiers` Field (from `Class.getDeclaredFields0`, which does not filter) under ART's name
  and flags. What the app writes is so what `getModifiers()` answers on that object, as on ART, and the JDK then lets
  the instance field be set; a field cleared but not made accessible is written as ART allows it (its own access
  only). No JVM option changes.
  - **Static final fields.** ART 17 lets `setAccessible` alone suffice while the app targets 36 or lower, and refuses
    from 37 on whatever the flags say, reading the field's own flags (`Field.cc ThrowIAEIfFieldIsNotOverwritable`,
    `art_field-inl.h IsUnmodifiable`). The JDK always refuses, and answers a read or write of one whose FINAL was
    cleared with `InternalError`. So a write ART allows goes to a copy of the Field whose accessor is the JDK's own for
    that type with a setter of `jdk.internal.misc.Unsafe`'s; the app's object is not touched, and the first such write
    opens `jdk.internal.misc` and `jdk.internal.reflect` to the runtime. Refused ones go to a copy with the declared
    flags, for the JDK's `IllegalAccessException`. The JDK's own classes (named modules) stay refused.
    **The limit:** HotSpot compiles a static final field's value into hot code as a constant, so a method compiled
    before the write keeps the old value (a getter called 2 million times first still answered it; one compiled after
    the write answers the new one). Apps write these at startup, before anything is hot.
  - **Not covered:** `Executable.accessFlags` and the native pointers `Executable.artMethod` and `Field.artFieldIndex`
    and `offset` stay `NoSuchFieldException`: nothing refuses a call for a Method's FINAL, and what reads the others
    goes on to patch ART's own structures in memory, which do not exist here (`Field.class.getDeclaredFields()` lists
    `accessFlags` alone). `Class` and `AccessibleObject` are passed to the JDK unchanged, so these throw it too:
    `Class.accessFlags` (HotSpot takes a loaded class's FINAL from its own structures, so a number handed out would not
    let anything extend the class) and the VM state ART keeps beside it (`classLoader`, `dexCache`, `status`,
    `vtable`...), and `AccessibleObject.override`, which `setAccessible` and `isAccessible` write and read. Whether a
    device's hidden-API policy lets an app reach those was not checked. Nor calls of `getDeclaredField` made through
    `Method.invoke` or a method handle; a write by framework code with the app's Field; ART's refusal of a record's
    final fields (translated records carry no `Record` attribute, so the JDK lets them be set).
  - **Checks:** `fixture.FinalFields` in the translator fixture, run for targets 36 and 37 (Expo's sequence, every
    primitive type, not accessible, refused, a class first initialized by the write), and `FinalFieldTest` in the test
    app (its `-Papksim.targetSdk=37` build too). Expo's own `setProtectedDeclaredField`, from the corpus's syncup, throws before and writes the field after.
    Bytecode changes only in the classes that call the two methods (`translate-all.java`: 57 of the test app's 34,862
    classes, 70 of syncup's 27,429, exactly the callers). The test app's suite passes (1,034 tests, none failed).
    ART's rules are read from its source (android17-release), not compared on a device.

- **`ThreadPoolExecutor.setCorePoolSize` above the pool's maximum** (`dev.apksim.ThreadPools`, issue 1194): the JDK throws
  IllegalArgumentException, Android took that check out for a library that sets the core size before the maximum
  ("Android-changed" in libcore's `ojluni` ThreadPoolExecutor, android16-release). Picasso does, from its network listener,
  and the crash ended an app at startup. A call on the class, on `ScheduledThreadPoolExecutor` or on a subclass of the
  app's (found with the app's hierarchy, as for `loadClass`), a super call, and a call through an interface of the app's
  whose receiver turns out to be a pool, first asks whether the size is above the maximum; if so `ThreadPools` sets it as
  libcore does. Both read the JDK's own fields, as libcore's method does, not getters an app's subclass may override; the
  package is opened only when one is needed (a size above the maximum, or a pool of a class of the app's). Every other
  call stays the app's own, an app's override too (its super call is the one replaced). As on Android the maximum stays
  as it was: a task given to the pool then gets a thread by the core size, while a thread started for a task already
  waiting finds too many threads and ends.
  - **Siblings:** android16-release's `java.util.concurrent` compared with JDK 24's, comments left out: no other
    constructor or setter there takes what the JDK's refuses. Two differences that throw nothing are not handled:
    `ScheduledThreadPoolExecutor` on Android drops delayed tasks already due when it is shut down with
    `setExecuteExistingDelayedTasksAfterShutdownPolicy(false)`, and may skip missed runs of `scheduleAtFixedRate` (a
    compat change). Calls by reflection keep the JDK's check.
  - **Checks:** `fixture.Pools` in the translator fixture (R8 and D8; both threw before) and `ThreadPoolTest` in the test
    app, not run on a device. `translate-all.java`: one of the test app's 34,904 classes changes, CameraX's
    `CameraExecutor`, which makes such a call.

- What the caches leave of a launch (2026-12-12, launch.md "Apps the cache was not trained on"): with a class cache
  and load hints, three corpus apps' warm launches translate nothing on the main thread and define their 2,000-2,600
  classes mostly on the load-ahead threads (4-7% of the main thread's samples are class loading); without the cache
  the same launches take 1.4x to 2.9x as long (wikipedia 480 against 1003 ms, florisboard 239 against 694, gramophone
  521 against 868). So translating ahead from a baseline profile, or a per-APK archive of loaded classes, would gain
  only on the first launch of a build. Known and not handled by the translator: a static initializer that loops over
  its own class's static fields runs each access through HotSpot's resolution path (launch.md "Static initializers
  that loop over their own fields"); caching such reads in locals is sound only between calls.

## Kotlin's metadata
A launch leaves `@kotlin.Metadata` out of an app that does not read it (`AppClasses.shouldStripKotlinMetadata`; 15-20% of
the translated bytes of a build that is not minified; packs without it are in a `-nokm` folder of their own, and DEX files
the app loads at run time follow the app's choice). `AppClasses.readsKotlinMetadata` tells, from all the app's DEX files as
they are opened, and one sign is enough:
- **A library's class by its name**: kotlin-reflect, Moshi's and Jackson's Kotlin modules, kotlin-metadata-jvm. In a
  minified app these have other names: in an Expo app with R8, `KClass.primaryConstructor` was null for every enum and a
  screen with a video player stayed blank (issue 1162).
- **The string `kotlin.Metadata`**, which R8 does not change: kotlin-reflect compares the names of a class's annotations with it
  (`JvmAnnotationNames.METADATA_FQ_NAME`), and Moshi looks the class up by it, also without its Kotlin module (it refuses
  a Kotlin class no adapter takes, by the annotation). So an app with plain Moshi keeps the annotation now, minified or
  not. Of about 50 public APKs, the five with kotlin-reflect have the string and no other.
- **R8's marker**, the string `~~R8{...}`: R8 removes the annotation itself, from every class unless a rule keeps
  `kotlin.Metadata`, and then from those no rule keeps (`KotlinMetadataEnqueuerExtension.done`). What is left was asked
  for, and code that names the annotation's class (a renamed kotlin-metadata-jvm, the app's own) has no string to go
  by. It costs little: 3% of the translated bytes of Markor, whose rules keep it on 1,902 of 8,986 classes and which never reads
  it; most minified apps have none.

Each is a binary search in a DEX file's sorted tables. `-Dapksim.stripKotlinMetadata=false` always keeps the annotation.
`scripts/kotlin-reflect-check.sh` covers R8's marker, the string and kotlin-metadata-jvm's two names; no check has
kotlin-reflect, Moshi's or Jackson's module under its own name.

**A test process** (`--instrument`, and `ApkAot`'s cache for a pair of APKs, `AppClasses.forTestHints`, whose classes such a
process loads) keeps it for every APK whatever they bring, as a device does. The decision used to look at the app APK (and
a test APK's target) only, so when only the test APK had kotlin-reflect (MockK brings it), MockK read an app's suspend
function as a Java method ending in an ordinary argument, matched the continuation with `eq` and found no answer
(`MockKException: no answer found ... eq(continuation {})`). Keeping it for test runs rather than when the test APK has
kotlin-reflect covers what reads it without kotlin-reflect too (Moshi's `ClassJsonAdapter` refuses a class with it, a test
may ask for it). A test run of an app that does not read it uses the cache without the suffix, not the launches'.
`MockkTest.aSuspendFunctionOfTheAppIsStubbed` and `theAppsClassesKeepKotlinMetadata` (the app's `Greeter`): both failed
before, pass now and on an API 36 emulator, and pass on the pair's startup cache (`APKSIM_TEST_AOT=1`), whose app classes
carry the annotation where the launch cache's do not. `scripts/class-cache-fill-check.sh` checks that `--prepare` for
a test run fills no `-nokm` folder.

Not done, each a launch without the annotation where a device has it: an app that is not minified and reads it only in its
own code, by the class (`Metadata::class.java`); an app without a sign of it that loads code with kotlin-reflect at run
time. The property helps in both.

## The runtime's libraries
An app's classes are on the same class path as the runtime's (`AppClasses` appends an `apksim:` URL to the system
loader's), after every jar: a class both have is the runtime's. On a device an app sees only the framework, so a
library the runtime uses and an app also brings was the runtime's version in the app: a Media3 player (gramophone in
the corpus) crashed before its first frame with `NoSuchMethodError: com.google.common.base.Joiner.<init>(String,
int)`, R8 having merged its own Guava's constructors, and the test app's 1,817 Guava classes all ran as Guava 33.6.

- **Relocation.** `scripts/relocate-libs.java` (run by `build.sh` before it compiles) builds the runtime's class path,
  `work/runtime/lib`, from `work/lib` (what `gradle deps` fetched, never read by a launch now): the runtime's own
  third-party packages move under `apksim.relocated.` (Guava's `com.google.common` and `com.google.thirdparty`,
  failureaccess; the annotation jars `com.google.errorprone.annotations`, `com.google.j2objc.annotations`,
  `org.jspecify.annotations`, `com.google.auto.value`; the test-parameter injector and its snakeyaml; Bouncy Castle,
  `org.bouncycastle`), in their own jars and in every jar that names them (Robolectric's, the shared test monitor's
  annotation references).
  ASM's `ClassRemapper`, plus string constants that name a relocated class or package, dotted or slashed (Guava loads
  its `Finalizer` by name), or several joined by `|`, resource and `META-INF/services` entries; a rewritten jar's
  `module-info` and signature files are dropped. Each
  other jar is a hard link to `work/lib`'s (a copy across file systems), so the folder costs ~9 MB. It is redone only
  when `work/lib`'s jars (name, size, time) or the script change (`.stamp`), in 1.3-2.4 s, each jar renamed into place
  so running instances keep theirs. The launcher puts `work/runtime/lib` on the class path and names it Robolectric's
  dependency folder through `$TMPDIR/apksim-rt-<hash>` (the old `apksim-<hash>` links pointed at `work/lib`; a new name
  leaves instances started before it alone). Packages ship it as `work/runtime/lib` (package-release.sh) and the image
  as `/opt/apksim/work/runtime/lib` (docker-build.sh copies it, not `work/lib`).
- **Why relocation, not app-first.** Both were weighed. Resolving app-first (the `apksim:` URL before the jars for
  packages the framework does not own) in the one loader would hand the app's Guava to the runtime too: Robolectric's
  shadows call Guava throughout, and an R8 app's Guava keeps only what the app calls (gramophone defines 116 of
  Guava's classes, the corpus's others 1 to 1,888), so the runtime would then fail the same way the app did. Two
  loaders (the app's child-first over the runtime's) would mean moving every app class off the system loader, which
  `Class.forName` calls throughout the runtime and Robolectric assume. Relocation keeps one loader, changes nothing a
  launch does (no lookup added, the same jars by name: the class cache key, which covers the class path's jar names,
  is unchanged), and follows Robolectric upgrades on its own: `gradle deps` fetches, `build.sh` relocates whatever
  jars name a relocated package. Measured (2026-12-12, interleaved `bench.py`, 6 rounds of 3, origin/main
  against this, medians of the rounds' medians, on a machine at load 40-90 from other builds): test app warm 431 →
  400 ms, cold 1697 → 1669 ms; a large debug app that also ships all of Guava warm 677 → 677 ms, cold 1844 → 2105 ms
  (rounds 906-2151 against 969-2865: noise at that load). At first frame either app loads one of its own Guava
  classes (`-Xlog:class+load`), so the AOT cache's copy of Guava it no longer uses cost it nothing.
- **What runtime code may name.** Guava's types reach apksim's code through Robolectric's API (`ShadowSettings`'s
  `Table`, `ImmutableList` returns), so apksim's sources import `apksim.relocated.com.google.common...`, compiled
  against `work/runtime/lib` (SlotDevice and apksim's copies of `CppApkAssets`, `ResourceString`,
  `ActivityController`: robolectric-overrides.md). Scripts that put the runtime on a class path use
  `work/runtime/lib/*.jar`, never `work/lib`, or they mix a relocated apksim.jar with unrelocated Robolectric.
- **What is left on the shared path, and why** (`corpus.py`'s `hidden by runtime` column lists any app class a
  runtime jar still answers for; the corpus's ten apps after this: javax.inject in two). The framework jar (the
  platform an app is built against). JUnit 4.13, Hamcrest, `androidx.test` monitor and espresso-idling-resource: the
  API `Instrument` drives a test APK's tests through, which must be one copy for both. `javax.inject` (one release,
  1, ever: an app's copy is the same six types). ASM (apksim's translator; apps almost never bring it; relocating it
  means relocating apksim's own sources). Conscrypt (`org.conscrypt`) and sqlite4java: their JNI functions are named
  after their classes, so they cannot move without their native libraries; an app's own Conscrypt is Android's build
  with an Android `.so`, which could not load here anyway, and OkHttp finds the runtime's. ICU4J (`com.ibm.icu`): the
  framework jar defines classes in that package itself (`com.ibm.icu.impl.CalendarAstronomer`, for TwilightService),
  Robolectric's shadows call it, and it finds its data by resource path, so it stays.
  `javax.annotation-api`: Robolectric's, a handful of JSR-250 annotations.
- **Bouncy Castle** (Robolectric's "BC" provider; `LazyBouncyCastle` and `KeyStores` load it as
  `apksim.relocated.org.bouncycastle.jce.provider.BouncyCastleProvider`). On a device the platform's copy is
  `com.android.org.bouncycastle`, so an app that brings 1.79 runs 1.79; here it ran the runtime's 1.86. What moving it
  took:
  - *Names in strings.* Its two providers register 2,503 services by class name, whole or put together at run time from
    constants that all start with the package (`"...provider.digest." + name + "$Mappings"`), so mapping a constant's
    start is enough. The exception is the `SupportedKeyClasses` attribute, names joined by `|`: only the first was
    mapped at first, and the JCA skips a key class it cannot load without a word. `scripts/bouncy-castle-check.java`
    makes every service and loads every key class (a Robolectric upgrade may bring a new shape).
  - *Its properties.* `org.bouncycastle.*` system and security properties are such constants too: the runtime's copy now
    reads `apksim.relocated.org.bouncycastle.*`, and what an app sets reaches only the app's copy, as on a device. One
    has to reach both: RobolectricTestRunner sets `org.bouncycastle.rsa.max_mr_tests=0` (no primality test of each RSA
    modulus read), and `SimRunner` sets it again under the original name. Without it an app's own provider, first in the
    list, took 6 s over the JDK's trust store at the first TLS setup (112 certificates; C1 has no `modPow` intrinsics),
    where it takes ~30 ms.
  - *Who answers apksim.* `Security.insertProviderAt(new BouncyCastleProvider(), 1)` is the line apps use, and the JCA
    then asks the app's provider for a SHA-256. `ClassHash` did ask it, while a class loaded: the provider needed a class
    of its own, hashed in turn, until the stack overflowed. Code that runs inside a class load (`ClassHash`,
    `MappedClassPath`'s index) names the JDK's `SUN` provider; the rest of the runtime may get an app's, as the
    framework's own code would on a device.
  - *Signature.* The published jar is signed. `gradle deps` strips that from `work/lib`, and relocation does too, since
    rewritten classes would no longer match it. OpenJDK's JCE asks no provider for a signature (its `Cipher` runs from
    the relocated jar and from an app's translated classes alike).
- Checked: `testapks/library-fixture` (an app whose own `Joiner` has a `(String, int)` constructor, and its own
  `BouncyCastleProvider` one too) failed before with the Media3 player's NoSuchMethodError (exit 10), and again for Bouncy
  Castle until that moved, and reaches its first frame after;
  `scripts/library-fixture-check.sh` checks it statically (link-check against the runtime's class path: no APK class
  hidden by a runtime jar, and `bouncy-castle-check.java`; CI quick checks) and with `--launch` (the Mac) or `--launch-only` (ci-smoke's
  app leg in the image, which has no built checkout).
  gramophone: exit 10 before, first frame after. `corpus.py`'s link check now resolves against apksim.jar, the
  framework and every jar of `work/runtime/lib`, ahead of the APK, as the launcher does: against unrelocated jars it
  finds the Joiner call (one of 379 Guava link errors in gramophone), which the old check (apksim.jar and the
  framework only) did not. Resolving Robolectric's instrumentation interface (`ShadowedObject`, in sandbox's jar) also
  completes lookups that were unresolved before, so some framework calls newer than API 36 (guarded by SDK checks in
  the apps) now show as `no-such-method`: wikipedia 0 → 10, homeassistant 5 → 24, gramophone 0 → 2.
  Bouncy Castle (2026-12-20): the relocated provider's table (14,387 lines of properties and services) equals the
  original's but for the prefix; an app with all of bcprov 1.79 in its DEX ran BKS and BCFKS keystores, ciphers, digests,
  a MAC, RSA, EC and Ed25519 signatures and X.509 with the platform's 1.86 and then with its own 1.79 in one process.
- Not done: a check that an androidTest APK bringing Truth and its Guava runs on its own
  copy (the test app's androidTest suite brings none).

## Split APKs
An app delivered as splits (`Splits`): `apksim app.apks`, `.xapk`, `.apkm` or a folder of APKs runs the base APK with
its configuration (language, density, ABI) and feature splits seen as one app, as Android sees a package installed
with several APKs.

- **What the set is.** Which APK is the base and what each split is comes from each manifest's `split` attribute, not
  from file names (bundletool's `splits/base-master.apk` and `base-de.apk`, APKPure's `<package>.apk` and
  `config.de.apk`, APKMirror's `base.apk` and `split_config.de.apk`, SAI's): the one APK with no split name is the
  base, every other must name the same package and a split of its own, or the launch stops with exit 2 and the reason.
  `config.<abi>` splits for another ABI (`config.x86_64` on a Mac) are left out, as Play leaves them out; every
  language and density split is kept, so `locale` and `device` changes at run time find their resources (Play
  installs the device's own and fetches the rest on a change). bundletool's `.apks` may hold several variants (the test
  app's: `base-master.apk` for SDK 26-28, `base-master_2.apk` for 29+): its `toc.pb` is read with a bare protobuf
  wire-format reader (`Splits.Toc`; no protobuf library on the class path) and the variant with the highest minimum SDK
  not above 36 is taken; without a table, `standalones/`, `instant/` and `system/` are left out. An archive is unpacked
  into its `ApkCache` entry's `splits-1/` (base.apk, split_NAME.apk, named from the manifests, never from the archive's
  entry names), once: the entry is keyed by the archive's central directory, which holds every inner APK's CRC and size,
  and a folder's by every APK's own key in name order (`Splits.folderKey`), so the entry and its manifest, libraries
  and inflated DEX are the set's. The folder's name changes with how a launch chooses what to unpack, so a newer
  apksim never takes an older one's choice. An entry whose set was refused (no manifest written) is still swept.
- **Resources.** `ShadowSimPackageParser` gives the package Robolectric parses from the base its splits
  (`splitNames`, `splitCodePaths`, and `ApplicationInfo.splitSourceDirs`/`splitPublicSourceDirs`/`splitNames`), as
  PackageManagerService records them. LoadedApk hands `splitSourceDirs` to ResourcesManager, which adds each split's
  resource table to the app's AssetManager after the base's, through apksim's copy of `CppApkAssets`: the framework's
  own path, so configuration splits (same package id) join the base's package group and the best match is picked
  across them. `getApplicationInfo().splitNames` is what Play's split checks and `createContextForSplit` read.
- **Code.** `AppClasses` maps the DEX files of the base and then of each split, in that order, as the class loader of
  a non-isolated package does (the base's `classes.dex` first); a split's DEX file is named `split_NAME.apk!classes.dex`
  for baseline profiles, and Java resources a split brings are found after the base's. The class cache keys DEX files
  by CRC as before.
- **Libraries.** `ElfLoader` extracts `lib/<abi>/` from the base and then each split into the entry's `lib/`.
- **adb.** `pm path` lists the base and each split. `adb install-multiple` (`pm install-create/-write/-commit` with
  several APKs, or `pm install-multiple`) of the running app succeeds when every APK is the one it runs (a split for
  another ABI included); another build of it, or another set of its splits, restarts the instance with that one, and splits
  of another app are refused with the reason (adb.md).
- Checked: `testapks/split-fixture` (`scripts/split-fixture-check.sh`): `.apks`, the same with a `toc.pb` of four
  variants (standalone at 21, the base alone at 26, the set at 29, another at 40), `.xapk`, `.apkm` and a folder each
  reach their first frame with `greeting=Hallo density=xhdpi native=42 feature=feature-ok` and four split names, warm
  and cold; the base alone ends with exit 10; `adb install-multiple` of the running set gives Success, a changed split
  runs after a restart, and `-p` of one split keeps the others. The test app's debug bundle split by bundletool 1.18.1 (`build-apks`, 93 APKs, two variants): 82
  splits chosen, three ABIs left out, first frame and a `locale de-DE` change. Before this an archive was read as an
  APK and failed (no `AndroidManifest.xml`).
- Not done: components a feature split's own manifest declares (AGP merges a dynamic feature's into the base's, so
  bundles built with it are not affected; a split whose manifest alone names an activity, service or provider: the
  code loads, but nothing knows the component), isolated splits (`isolatedSplits`, each split its own class loader and resources: they run as ordinary
  splits here), on-demand delivery (every feature in the archive is installed; Play Core's `SplitInstallManager`
  still has nothing to install), asset packs' `AssetPackManager` (install-time packs in `asset-slices/` are not
  unpacked), several APKs on the command line (`apksim base.apk split.apk`; use a folder), `--peer`, `serve`, `beam`
  and URL catalogs with a set (a URL launch of an archive works: the download keeps its `.apks`, `.xapk` or `.apkm`
  name, `ApkDownloader.fileNameFromUrl`), a cap on what an archive unpacks to (only the number of APKs, 256), and
  an encrypted `.apkm` (APKMirror's newer ones need its installer).

## Code loaded at run time
`DexLoading`: DEX code an app hands a class loader while it runs, through `DexClassLoader`, `PathClassLoader`,
`DelegateLastClassLoader` or `InMemoryDexClassLoader`, from an APK or jar, a bare `.dex` file, a path of several, or
buffers. Plugin frameworks, dexmaker's generated classes and SDKs that download their code end there. Before, every
class of such a loader was `ClassNotFoundException`: the loaders are libcore's own Java in the framework jar and ran,
but `dalvik.system.DexFile`'s natives, where ART opens the files and defines a class, had no shadow and answered null.
- `ShadowSimDexFile` (extends Robolectric's, which only has `isDexOptNeeded`): `openDexFileNative` reads the file by
  its first bytes, a DEX file mapped, an archive's `classes.dex`, `classes2.dex`... up to the first missing number (as
  ART reads them) inflated off the heap; `openInMemoryDexFilesNative` copies the buffers (ART does; the app may reuse
  them). The cookie is a `DexLoading.Opened`. `defineClassNative` translates the class with the app's translator
  (`AppClasses.loadedAtRunTime`: the same rewrites of app calls, no APK, nothing on the class path) and defines the
  bytes in the loader the app made (`ClassLoader.defineClass` by reflection), so `getClassLoader()`, class identity
  per loader, statics per loader and parent delegation are the JVM's own. Whether a class another file defines is an
  interface, the translator's one question about other classes, is asked first of the same loader's other files
  (`AppClasses.LOADED_BY`, in the path's order, filled when a file is opened) and only then of the loader
  (`AppClasses.resolver`: its parents). Not of the loader at once: loading a class translates it, and two files of
  one path that call each other (a debug APK's `classes2.dex` and `classes4.dex` as bare files) then waited on
  themselves, the class being translated asked for by the one it had asked about. A retargeted super call sees those
  files' classes and the app's and its test APK's (`AppClasses.installedShape`).
- A file is checked when it is opened (`wrongWith`: the magic, the endian tag, the header's own size, a file shorter
  than its header says, a table that ends after the file) and refused with an IOException, as ART refuses it. libcore's
  `DexPathList` logs that and goes on to the path's next file, so a download cut short is a class not found rather
  than an IndexOutOfBoundsException out of `loadClass`. The Adler-32 checksum is checked too, so a file with a byte
  changed is refused. Not checked: anything ART's verifier would find in the code itself.
- **DEX containers** (format 041, several DEX files behind each other in one `classes.dex`, sharing their strings):
  `split` cuts one into its logical files, each a view of the whole with its header at the buffer's position, which is
  where `dex.DexFile` reads the header; every offset in a container counts from its start. Its extra header fields
  (container size, header offset) and each file's own checksum are checked. Only for code loaded at run time: an app's
  own APK with such a `classes.dex` is still read as its first file (no build tool writes them by default).
- **The app's own loader** (`AppLoader`): `Context.getClassLoader()` is a real `PathClassLoader` over the app's APKs,
  its splits and `nativeLibraryDir`, made when the package's Context is first asked (`ShadowSimLoadedApk`,
  `TestActivities.ShadowSimContextImpl`, as Robolectric's answers the JVM's without asking `LoadedApk`). Its parent is
  the JVM's application loader, which defines the app's classes as before, so both give the same classes. It is there
  for code that puts files on the app's path by reflection on `pathList` (Play Core's SplitCompat, hot-fix libraries,
  the old MultiDex): `AppClasses.open`, which the JVM asks for each class of the app's, looks at `dexElements`
  (`AppLoader.added`, two field reads and an array comparison while nothing was added). A file ahead of the APK's own
  elements answers before the APK, one behind them after it, whether the class is asked of the Context's loader, by
  `Class.forName` or by the app's code naming it; the class is defined in the application loader, beside the app's.
  The added files' Java resources and native library folders are found too.
  MultiDex itself has nothing to add: code in its package is told the VM's version is 2.1.0, as on a device
  (`AppProperties`), where a JDK's "25+36" had it unpack the APK's DEX files onto that path.
  Making it takes about 2 ms of a launch, less in a warm one (`AppLoader.warm` in a standby's warm-up). Its two natives
  about oat files (`isBackedByOatFile`, `verifyInBackgroundNative`), which every `PathClassLoader` calls, are answered:
  none, and nothing to verify.
- **Hot fixes at the next launch** (`ReplacedClasses`): load-ahead and the per-APK AOT cache give the JVM the classes
  an app used last time before the app's code runs, so a fix installed in `attachBaseContext` would come too late from
  the second launch on. The names a file ahead of the APK replaces are written to
  `cache/replaced/INODE_SIZE_MTIME` (the launcher's name for the APK); load-ahead leaves them out, and the launcher
  takes no per-APK AOT cache while the list is there. A beamed instance keeps no such list.
- **The class cache** (`ClassCache.atRunTime`): one cache for all files loaded at run time, opened with the first
  (a launch that loads none opens nothing), a pack per DEX file named `rt-CRC32-SIZE` (and a container file's position).
  What a translation asked about classes outside its file is recorded with it and asked again before it is used, as
  nothing around such a file is fixed (`AppClasses.answer`); asked before the cache's lock is taken, since the answer
  may load a parent's class. No load hints, and no lookup by content: a changed file is translated again. DEX code from
  memory under 64 KB is not kept: that is dexmaker's, another at each run. A process that loaded such code says on exit
  `[apksim] code loaded at run time: N classes translated, M from the class cache`.
- **Native libraries** of a loader the app made: `System.loadLibrary` in its classes asks the loader's
  `findLibrary` (its library path, then its archive's `!/lib/ABI/`) and fails as ART does when it is not there; it does
  not fall back to the app's. `System.load(path)` loads the file at the path. The caller's loader comes from
  `StackWalker`, looked for only once the app has made a loader. native.md "Libraries of a loader the app made".
- **`ClassLoader.getSystemClassLoader()`** in the APK's code is `SystemLoader`'s (the translator rewrites the call): a
  loader that has the platform's classes and none of the app's, as a device's. Byte Buddy and Mockito are left the
  JVM's: they look for their agent's classes there. A loader with it as parent is kept apart from the app.
- **`DexFile.close()`** frees the bytes (a class path scanner opens the app's whole APK) when no loader ever took the
  file; one a loader reads is kept, and `close()` leaves the internal cookie set, as ART does for a file in use. Both
  under the `Opened`'s lock, which every reader holds. Only buffers `DexLoading` made or mapped are freed, never one of
  the app's; what was refused is freed by the collector.
- A loader with no parent, or one that does not lead to the app's loader, sees the platform on a device (the boot
  class loader) and nothing of the app. On a JVM its last parent is the JDK's, which has no `android.*`: there
  `defineClassNative` answers first with `DexLoading.platformClass`: the JDK's classes, the framework jar's, and
  apksim's own with Robolectric's, which translated code calls into. Not the app's or the test APK's
  (`AppClasses.installedHas`), and not the libraries the runtime runs on that are not relocated ("The runtime's
  libraries": ASM, ICU4J, JUnit...), told by the jar a class came from: a plugin that brings its own
  copy gets its own, as on a device, which has none of them.
- `ShadowSimDelegateLastClassLoader`: libcore's `loadClass`, `getResource` and `getResources` start at
  `Object.class.getClassLoader()`, null on a JVM (a NullPointerException). The same order here: the platform, the
  loader's own files, then the parent, under the loader's lock as `ClassLoader.loadClass` takes it.
- **Class names with slashes** (`JniNames`, issue 1067): ART makes a descriptor of the name `loadClass` gets, so
  "a/b/C" and "a.b.C" are one class to it. The JDK's loaders answer "a/b/C" with NoClassDefFoundError ("IllegalName")
  when the class path has the file, and native code or a loader that expects ClassNotFoundException does not catch it.
  The embedded Cronet's native code asks a ClassLoader of its own (`JNIUtils.JniClassLoader`, whose parent is the app's
  loader) for "internal/J/N": the process ended while the engine was built. The refusal is at the end of the
  parent chain, in a call the app's Java code makes, so accepting slashes from native code for the app's
  own loader was not enough. `JniNames` walks the chain as libcore's `ClassLoader.loadClass` does: an override of the
  app's is called and it and `findClass` get the name as it was asked for, the runtime's and the JDK's loaders get it
  with dots, a missing class is a ClassNotFoundException. Native code comes by `native/jninames.h` (native.md); for Java code
  `MethodTranslator.byJniName` puts a test of the name before each `loadClass` call on a class loader (super calls too)
  and leaves the app's own call for any other name, so stack traces of ordinary loads are unchanged. A `loadClass` call
  on an interface (a loader can implement one by the method it inherits) gets the test too, then one of the receiver's
  type: what is no class loader keeps its own call. An override of `loadClass(String, boolean)` gets the caller's second
  argument, by every route; libcore's method does not read it.
  - By reflection (issue 1097): app code's `Method.invoke` passed its Method through `ArtAccess` already ("Reflective
    access"); now it goes to `JniNames.method`, which asks `ArtAccess` and gets the arguments too. With a class loader as
    the receiver, a `loadClass` with a JNI name (either overload, a Method of any class or interface) is made on
    `JniNames.load` or `loadProtected` with the loader put before the app's arguments (`JniNames.arguments`). The invoke stays in the app's
    class, so exceptions come in its InvocationTargetException and `Class.forName` sees the same caller; a Method the
    JDK would refuse, or wrong arguments, go to the JDK as they are. The cost is a type test of the receiver, twice: a
    call in a loop took 4.0 ns before and after (3.9 and 4.3 ns on a class loader's other methods; best of 25 rounds,
    the machine busy). Bytecode changes only in the classes that call `Method.invoke` (`translate-all.java`: 142 of the
    test app's 34,893).
  - `NativeLoaderTest.ownLoadersFindClassesByJniName` (every way in, over four shapes of loader),
    `nonvirtualLoadClassSkipsTheLoadersOverride`, `loadClassKeepsResolveForAnOverride`,
    `loadClassThroughAnInterfaceTakesJniNames`, `reflectiveLoadClassKeepsMethodInvokesRules`,
    `DexLoadingTest.loadersTakeNamesWithSlashes` and `fixture.Reflect.loadClass` in the translator fixture pin it.
  - Not covered, so the JDK's error still comes out: `loadClass` through a method handle
    (`MethodHandles.Lookup.findVirtual` or `unreflect`), a `Method.invoke` that framework code makes for the app, and
    a JNI call whose method id came from an interface of the app's, not from ClassLoader or the loader's class.
  - More lenient than a device: ART's boot loader refuses a slashed name of a platform class nothing has loaded yet
    when it is asked directly.
- `ShadowSimClassPathUrls` (`libcore.io.ClassPathURLStreamHandler`): Java resources of an archive on a loader's path.
  libcore opens it with a `JarFile` constructor only Android has (NoSuchMethodError); the shadow reads it with the
  JDK's and answers the JDK's own `jar:file:/…/plugin.apk!/a/b.txt` URLs, the form a device's have.
- `isReadOnlyJavaDclEnforced` is the compat change ENFORCE_READ_ONLY_JAVA_DCL (218865702) answered for the app's
  target (`CompatShadows`): from target 34 a file with a write bit is refused with ART's message, "Writable dex file
  '…' is not allowed." The mode's bits are read, not `access(W_OK)`: root in a container may write any file. The
  app's own APK, its test APK and its splits are exempt (`installedApk`): on a device they are the system's files,
  which class path scanners open as a `DexFile`; here they are the user's, writable.
- **A library the runtime has too** (ASM, ICU4J, JUnit: "The runtime's libraries"): a plugin's own
  copy is what its classes get from a `DelegateLastClassLoader`, and from a `PathClassLoader` or `DexClassLoader` whose
  parent is null or `getSystemClassLoader()`. With the app's loader as parent, a parent-first loader gives the
  runtime's copy, where a device, whose app has none, gives the plugin's.
- Checked: `DexLoadingTest` (testapks/composeapp, 36 tests over the `:plugin` module's APK, test-app.md). The first 14
  also passed on an API 37 emulator; the later ones follow libcore's source and the DEX format's specification, not a
  device. The failed-initialization tests (`FailInit`) have been run on apksim only: the ART cause chain of a second
  initialization is expected, not yet observed (docs/conformance.md). `scripts/dex-cache-check.sh` (CI): a second
  launch translates none of the classes the first did, and a replaced class stays replaced. The container reader,
  once by hand, on what R8 9.6.0-alpha16 writes with
  `-Dcom.android.tools.r8.dexContainerExperiment=1` for the test app: 5 files in one, all 34,850 classes translated,
  34,585 byte for byte as from the same D8's ordinary DEX files and 265 with the same instructions but their exception
  handlers laid out in another order.
- Not done: `SomeClass.class.getClassLoader()` is the JVM's application loader, not the object
  `Context.getClassLoader()` answers, so code that looks for `pathList` in that one finds no such field; a
  `ClassLoader` subclass made with no parent argument has the app as its parent; a class the app has already used is
  not replaced (nor on a device); the super-call retargeting does not see classes of another run-time loader; an app's
  own APK whose `classes.dex` is a container; native libraries are never unloaded; `DexFile.loadClass` with a null
  loader. Hot fixes and loaded code were exercised in test runs only: no screen of the test app loads code (the shadows
  are the same list in both).

## Debugging app code
`./apksim --debug 5005 --control 7400 app.apk`, then IntelliJ/Android Studio "Remote JVM Debug" (Attach, localhost,
port 5005; the app does not wait for it). Breakpoints in app sources (`MainActivity.kt`, Java or Kotlin) stop, step
and show locals. `--debug` adds the JDWP agent and `-Dapksim.debugInfo=true`, which makes the translator read each
method's DEX `debug_info_item` (`MethodTranslator.readDebugInfo`) into a `LineNumberTable` and `LocalVariableTable`,
plus Kotlin's SMAP (`SourceDebugExtension`, for inlined code). A local's entry covers only instructions where its
register's JVM local holds the declared kind (`LocalRanges`), so a debugger never reads an int slot as a reference.
`this` is slot 0; parameters are the copies in Dalvik's registers, so JDI lists them as locals, not arguments.
Split methods (`emitSplit`) get line numbers but no locals (their registers live in arrays). Without `--debug`,
classes are byte-identical to before: debug info cost ~30 ms of a warm launch (bigger classes to load; R8 builds
such as the owner's app carry a line entry per instruction) and ~5% of a cold one. Debug classes have their own class
cache (`work/cache/classes/<hash>-debug`), so the first `--debug` launch after a build that changes the class cache's
key (the translator, `ClassCache.keyPart`) translates everything, ahead from the load hints a new folder borrows.
Checked with a JDI client (what IntelliJ uses): `count++` at MainActivity.kt:63 stops with `$count$delegate`.
R8-minified apps have pc-encoded lines (retrace them with the app's mapping file) and no locals.

## Rules
- **Debugging a test run or app code without sources:** start with `--jvm
  "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=PORT"` and attach `scripts/jdi/Trace.java` (which
  methods run, with arguments) or `Ret.java` (what they return). Suspect the translator when a value is impossible:
  `scripts/translate-class.java` and javap show `aconst_null`/`if_acmpne` where Dalvik had ints.
