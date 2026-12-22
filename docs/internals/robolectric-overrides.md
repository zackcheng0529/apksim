# Robolectric: apksim's copies of its classes, call sites, the gap tripwire, resources

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes
- `RemoteBinders` (binder calls across apps, docs/multi-app.md phase 4) reads and fills Robolectric's Parcel by
  reflection on private names of `ShadowParcel`: `NATIVE_BYTE_BUFFER_REGISTRY`, `ByteBuffer.data`, `dataSize` and
  `writeItem`, and `FakeEncodedItem(int, Object)` with its `sizeBytes` and `value`. Re-check them at every Robolectric
  upgrade: only `scripts/crossapp-check.py` (ci-smoke's device leg) would catch a break. ShadowParcel stores a file
  descriptor as its int, so a bare descriptor cannot cross (the other app reads null). `RemoteFds` subclasses `ShadowParcelFileDescriptor`
  (running instances; SimRunner adds it) and reads its private `file`, `origFile`, `origMode`, `lazyFileId`,
  `fileIdPledgedOnClose`, `filesInTransitById` and `NEXT_FILE_ID`, and for `LocalSockets.ShadowSimParcelFileDescriptor`
  `closed`, `handler` and `onCloseListener`: the same rule applies to them (`DescriptorOwnershipTest` reads those).
- ART's own methods of `java.io.FileDescriptor` (`getInt$`, `setInt$`, `release$`, `getOwnerId$`, `setOwnerId$`,
  `isSocket$`, `cloneForFork`), which the JDK's class lacks on the Mac and Linux alike. Robolectric's instrumentation
  answers the first three at the call site; `ShadowIoUtils.setFdOwner` and the shadow of `BlockGuardOs.close` replace callers of
  the others. `IoUtils.acquireRawFd` was the one caller left, so `ParcelFileDescriptor.detachFd` (and `wrap`, which calls
  it) threw NoSuchMethodError (issue 1053). `Descriptors.ShadowSimIoUtils` replaces it, and
  `scripts/stub-census.sh` (CI's quick checks) now fails for a framework method that calls such a method, runs here and
  has no registered shadow (`checkDescriptorCalls`; the system server's and zygote's code is listed as never run).
  Who owns a number: the JDK has no owner tag but a cleanup on each FileDescriptor it opened, which closes the number when
  the object is collected. `release$` alone leaves that cleanup behind, and the caller's number would be closed under it at
  some later collection, so `Descriptors.take` goes through `FileDescriptor.set(-1)`, which drops it. `adoptFd` and
  `fromFd` register one (`owning`), so close, and the collector, close the number; before, nothing did, and `getFd`
  and `getStatSize` threw on them. A Parcel that holds the file keeps a duplicate when its writer detaches.
  Both `dup`s are `fcntl(F_DUPFD_CLOEXEC)`: the copy shares the open file and its offset and closes on its own.
  Robolectric's opened the path again (at offset 0, truncating again, failing once unlinked), returned a wrapper that
  closed the original with it when it knew no path (ContentResolver's, one read from a Parcel), and for a
  FileDescriptor gave a copy of the content in a temporary file, so writes were lost. The copy of one that has a file
  has one too (`Descriptors.dupAsFile`, `RemoteFds.dup`), with its path and mode, so it still goes into a Parcel and
  to another app.
  `Os.close` closes (issue 1171; Robolectric's was an empty method on `BlockGuardOs`, which is what `Libcore.os` is, so a shadow
  of `Linux.close` would never be asked). `Descriptors.close` has the JDK close the number, with a cleanup registered first when the
  object only names it, so whichever way a FileDescriptor got its number it is closed once, and what closes it again (a stream's close, a
  collection) finds -1. `IoBridge.closeAndSignalBlockedThreads` (`IoUtils.closeQuietly`, `ParcelFileDescriptor`'s own close) has a shadow that
  goes the same way: the framework's takes the number out with `release$`, whose cleanup would close it a second time, by then another
  file's. `FileDescriptor.in`, `out` and `err` stay open: the process goes on printing. `dup` gives an owner, as `open` does; `dup2`'s only names its number.
  `dup2` onto a number in use is EBUSY unless the app was told of that number (`getFd`, `detachFd`, `adoptFd`, `fcntlInt`, an earlier `dup2`: `Descriptors.told`): the others are
  mostly the JVM's jars and apksim's own files and sockets, and a device's `dup2` closes whatever is there. So a number only native code knows is refused too; onto 1 and 2 it does nothing (native.md).
  Who keeps the file once its sender closes it has a descriptor of its own: `ShadowSimParcel` writes the number of a duplicate, closed with the
  Parcel's data (recycle, a smaller data size; an `appendFrom` shares it), and gives each reader another; a `ParcelFileDescriptor` made from a descriptor puts a duplicate
  in Robolectric's transit (its reader threw before), which is closed again when the Parcel goes to another app (`RemoteFds.NONE`; that app gets one it cannot read). `SharedMemory` closes its number with a cleaner of its own, so its constructor
  takes the JDK's cleanup off the descriptor it is given.
  A non-blocking descriptor with nothing to read or no room is EAGAIN (0, which is the end of a file); `sendfile` and `splice` stop there, with what had no room still in the input. `OsDescriptorsTest`; its last test has eight threads open, share and
  close at once. Not done: sockets (`Os.socket`), `Os.poll` of a pipe, fdsan's tags, `Parcel.hasFileDescriptors`; `Os.close` of a `ParcelFileDescriptor`'s own descriptor between its
  `writeToParcel` and its `close` takes the reader's file, as Robolectric hands over the file itself then; on a Mac `fcntl` has only the
  commands to duplicate and to get and set flags. A number closed behind its owner's back (by native code, or through a second FileDescriptor of the
  same number) is closed again when the owner is collected, where ART's FileDescriptor is no owner.
- `org.robolectric.internal.bytecode.InvokeDynamicSupport` and `ShadowInvalidator` (apksim's copies, ahead of
  Robolectric's on the class path): every framework call site is bound straight to its shadow or original, without
  Robolectric's SwitchPoint guard, fallback and per-site stack-trace cleaning (a quarter of a cold launch in method
  handle chains, ~35-50 MB). An invalidation resets that class's sites to bind again at their next call. Traces are
  cleaned where apksim reports them (`StackTraces`: crashes, test failures, bundles); one the app prints itself shows
  `$$robo$$` frames. `-Dapksim.directCallSites=false` is Robolectric's binding (docs/perf-plan.md, B1).
  `scripts/check-call-sites.sh` (CI) checks re-binding and a binding racing an invalidation (`CallSiteCheck`).
  The gap tripwire (`Gaps`): a site bound with no shadow whose method is native (`bindCallSite`: Robolectric's
  handler found none and `isNative`) runs the instrumenter's default body (0/false/null), the class of bug behind
  issue 514 (Visualizer). Only those sites get a counting handle in front (`foldArguments`, one `AtomicLong` per
  "Class.method(desc)"); every other site is bound as before. `gaps` (control, `adb shell apksim gaps`, `executeShellCommand("apksim gaps")`)
  lists them, most called first, one per line (joined `; `); `Exits.log` (every exit, crashes too) adds `[apksim] gaps: N unshadowed
  framework natives called: A xN, ... (apksim gaps)` when N > 0; `AppInfo.load` resets the counts per launch.
  The baseline (`runtime/src/main/resources/dev/apksim/gaps-baseline.txt`, sorted `Class.method(desc)`): 85 natives
  that are harmless as defaults (Trace, Binder, Parcel fds, Perfetto, VMRuntime (`setHiddenApiExemptions` among them: Media3's
  player calls it at startup; `CompatChangeTest.hiddenApiExemptionsIsNotAGap`), SurfaceControl, BLASTBufferQueue,
  MotionEvent, input channels, XmlBlock flag info, OsConstantsHolder, finalizers), taken from the test app's session
  over the bottom tabs and ~30 `apksim://` screens
  (`--camera fake`, warm and cold: the same set). They are bound as if not gaps, with no counter (`Trace.nativeIsTagEnabled`
  was ~5,000 counted calls), parsed by `Gaps.preload` (standby warm-up, Main's ahead thread). `gaps` lists the others and
  ends "(N baseline natives not counted)"; the exit line shows only those. Each entry was looked at: a getter whose default
  could mislead stays out. `OsConstants.initConstants` is in: Robolectric's `ShadowOsConstants` sets the constants itself
  (read in a running instance: ENOENT=2, EACCES=13, O_RDONLY=0, S_IFMT=61440). `CameraMetadataNative.nativeGetBufferSize`
  (0; its only caller is the object's native-allocation accounting, where 0 is harmless) is left out for now, so `gaps`
  shows it once the camera screen is used; a plain test-app session shows none. The tripwire's first find, `Os.chmod`
  (a no-op that the test app's launch calls), has a shadow now (`LocalSockets.ShadowSimLinux`: the mode's owner rwx
  bits to the host file, its group/other bits left to the host: they belong to the host's users and tools reading the slot,
  and ContextImpl's 0771 applied whole made a root container's slot unlistable for CI's runner user; ENOENT for a
  missing file; `CompatChangeTest.chmodAppliesTheMode`).
  Counts reset per launch (`AppInfo.load`) and per test (`SimRunner.resetState`; `CompatChangeTest.gapsCommandAnswers`).
  `ci-smoke.sh` (app part) prints `gaps` and, with `GAPS_CHECK=strict` (ci.yml's app and arm64 legs; a warning
  elsewhere), fails for anything beyond the baseline and the open gaps its `known` list names with what each gets
  wrong. Of the 24 natives CI's legs called before that (the same 21 in 36 runs, three more that hang on the collector
  or timing), 15 went into the baseline (setup and teardown of media, sensor and VelocityTracker objects that shadows
  stand in for, two Binder calls to the driver), three got shadows and six are open. The three: `MotionEvent`'s cursor
  position answered 0, and ViewGroup looks for the child under a *mouse* event there, so a wheel or hover went to the
  view in the parent's top left corner instead of the one under the pointer (`ShadowSimMotionEvent`: a mouse's pointer,
  NaN for every other source, as the framework sets it); `MediaCodec.getCanonicalName` was null, and with it `getName`
  for a codec made by type (a type with no codec here gets a made-up name, `apksim.flac.decoder`; `FrameworkNativesTest`, which failed before). The eighth, `SharedMemory.nSetProt`,
  showed in a local run of the arm64 image, not in those 36 (`FastNativeLoader.saveFontMapAsync` serializes the font map). `-Dapksim.gaps=false` (cold launches: a standby has read it) binds them all plainly;
  `CallSiteCheck` covers counting, the baseline and both bindings.
  Three more have shadows since issue 1058 (`FrameworkNativesTest`), the eighth among them:
  - `SharedMemory.nSetProt` (`ShadowSimSharedMemory`; the font map's, `FastNativeLoader.saveFontMapAsync`): `setProtect` answered true and took
    nothing away. Now a later map that asks for more than is allowed is EPERM, a wider protection is refused (false), as ashmem's
    driver does, a map without PROT_WRITE is a read-only buffer (it was writable), and `isRegionReadOnly` follows. It is
    kept in the file's permission bits, which native code reads and writes too (native.md "Shared memory"), so a Parcel's copy, a
    duplicate and native code's descriptor have it, as they have the size, which is the file's; the map is of the descriptor's file:
    Robolectric went by the number, which is another file's after a close. Not done: a memory sent to another app, PROT_EXEC and PROT_NONE of the map itself.
  - `libcore.io.Linux.chown`, with `lchown` and `fchown` (`FileAttributes`): the app's own uid, its own, cache, shared and user
    groups and -1 succeed and change nothing, any other id is EPERM, a missing file ENOENT; before, all succeeded.
    ContextImpl asks for the cache group as it makes the cache folders. Not done: groups a permission gives (inet), and a file of the host's
    that would not be the app's (EPERM on a device). `stat`, `lstat` and `fstat` answer the app's uid as owner and group too, and 0 for the system's folders (`/system`, `/dev`, `/proc` but for the process's own folders there...; `fstat` by the path the descriptor has open, so a file
    apksim serves from a host folder under a system path is the app's there). `getuid`, `geteuid`, `getgid` and `getegid` are
    `Process.myUid()` (they were 0, so `chown(f, getuid(), getgid())` would be EPERM). `setuid`, `setgid`, `seteuid`, `setegid`, `setreuid` and `setregid`
    take the app's own id and are EPERM for another (they succeeded and changed nothing). That differs from a device on purpose: its seccomp filter
    ends an app with SIGSYS for each of them but `seteuid`, whatever the id. A Mac's
    `/proc/meminfo` and other files of the system's there are root's to `stat` and the app's to `fstat`, as an open one is a file of apksim's; a group of shared storage
    (`media_rw`) is not told. `fchmod`, which did nothing, is `chmod` of the file the descriptor has open.
  - `libcore.io.Linux`'s calls on files (`OsFiles`; issue 1170): `stat`, `lstat`, `fstat`, `statvfs`, `fstatvfs`, `access`, `open`, `mkdir`, `mkfifo`,
    `pipe2`, `rename`, `link`, `symlink`, `remove`, `unlink`, `realpath`, `sendfile`, `splice`, `readv`, `writev`, `ftruncate` and `posix_fallocate` do what the
    system call of the name does or throw its errno. Most had no shadow and answered as if done (`rename` left both files, so a save through a
    temporary file was lost), and Robolectric's `open` took its mode for the flags (`O_APPEND` wrote over the start), `stat` told of no inode, type or missing
    file, `fstat` of nothing, and `mkdir` made parents. Names go through the JDK where its call is the system call (`Files.move` with `ATOMIC_MOVE` is
    `rename(2)`): a launch asks `stat` and `mkdir`, and linking a first foreign function there would be time. `open`, `mkfifo`, `pipe2`, `statvfs` and `ftruncate` are the C
    library's (`Libc`, looked up at the first call), with a Mac's flags and errors put into Linux's numbers; `OsConstants`' open flags are x86's, so
    arm64 Linux needs that too. `fstat` is a stat of `/proc/self/fd/N`, or the Mac's own where devicepaths.c is not loaded (a stat of `/dev/fd/N` tells of another device and mode). The JDK's IOExceptions become errnos in `Errnos` (by class, else by the C library's words),
    also for `read`, `write` and the like, which said EIO for everything; `strerror` has bionic's texts (every ErrnoException ended in `(null)`).
    `FileUtils.copy` takes `sendfile` or `splice` once `fstat` tells the type (it read and wrote itself while the mode was 0), so those have to work, and `pipe2`,
    through which it copies a socket: they copy through a buffer. These calls and `read`, `write`, `lseek` and `fsync` go through the JDK's channels, which close their file when the
    thread is interrupted; `Descriptors.uninterruptible` turns that off (a cancelled job's `FileUtils.copy` closed the app's descriptor). A beamed app's `statvfs` is `StatFs`' made-up disk
    (storage-and-device.md). `OsFilesTest`. Not done: `st_blocks` is the size's (a sparse file looks full), `posix_fallocate` sets no blocks aside on a Mac, only the length (by a 0 at the new last byte: `ftruncate` after a look at the size cut off what another thread wrote past it meanwhile; in the Linux image it is `fallocate`), `sendfile` to
    an `O_APPEND` file works (EINVAL on a device), group and other bits stay the host's (as for `chmod`), and `Os.link` is allowed (SELinux refuses an app hard links).
  - `libcore.io.Linux.mmap`, `munmap`, `msync`, `mincore`, `mlock` and `munlock` (`OsMemory`; issue 1172): the host's calls through `Libc`, so the address is
    good for native code. They answered 0 and did nothing, and native code given that address crashed. A Mac's flags are translated; `mincore`, which has no error there for
    memory that is not mapped, asks `msync` first. `MAP_FIXED` is EINVAL outside what the app mapped with `Os.mmap` and has not unmapped: anywhere else
    it would be over the JVM's memory. `munmap` is passed on whatever the address, as native code's is (the memory may be native code's); a wrong one takes the JVM's away as a
    device's takes ART's. A `mincore` array too short is EFAULT (AOSP writes past its end). Pages are the host's. `OsMemoryTest`. Not done: `madvise` (hidden;
    nothing happens), executable mappings, and `SharedMemory` and `FileChannel.map`, which have their own.
  - `libcore.io.Linux.setxattr`, with `getxattr`, `listxattr` and `removexattr`: `user.` attributes, kept on the host's file through the JDK
    (macOS's and Linux's own, named alike), with the kernel's answers for flags, names and other namespaces (native.md, the same rules for native code). Before, nothing was kept, and
    `getxattr` and `listxattr` were null. Names under `user.apksim.` are apksim's (`markPushed`): not listed, ENODATA, and EPERM to set. EOPNOTSUPP where the host's file system has no attributes. Not done: external storage takes
    them too, where a device's (FUSE) may refuse.
- `ShadowSimKeyEvent` gives `KeyEvent.keyCodeToString` its names (Robolectric has only the way back, so it answered the
  number, to apps too): injected keys, `input keyevent CODE` and a journey's `key` steps are named by it (issue 1129;
  `InputUpgradeTest.aKeyCodeHasItsName`). `ShadowDeviceKeyCharacterMap` answers for the number pad's keys as Android's Virtual.kcm does:
  character (none with Alt, digits only with Num Lock), label, number, match (`InputUpgradeTest.theNumberPadTypes`), and Caps Lock turns a letter's case around (`capsLockIsForLetters`). Not done: the other keys keep
  Robolectric's answers, which differ with Alt (the plain letter, not an accent or nothing) and for the number of a letter (the letter, not 0), and the
  number pad without Num Lock falls back to no arrow or Home.
- `org.robolectric.shadows.ShadowSimDisplayManagerGlobal` (host.md) is apksim's subclass, not a copy: it overrides
  `ShadowDisplayManagerGlobal.addDisplay` and `changeDisplay`. Check both still exist at a Robolectric upgrade (the
  `@Override`s fail the build).
- **Replaced shadows and the classes below them** (issue 898): an object has one shadow, of its own class or the
  nearest superclass with one, and a method is called on the shadow class of the class that declares it. So when
  `SimRunner` replaces the shadow of a class, Robolectric's shadows of its subclasses must be replaced too, with ones that
  extend the replacement, or the first replaced method throws ClassCastException: GLSurfaceView and VideoView
  (`ShadowSimSurfaceView`), ActivityGroup and TabActivity (`TestActivities.ShadowSimActivity`). Those four run the framework's own code
  now, and so do TabHost, its TabSpec and TabWidget (`ShadowSimTabHost`), whose Robolectric shadows only listed the tabs: none was
  ever shown, in a TabActivity or an AndroidX FragmentTabHost. A tab that is an activity is launched by ActivityThread,
  which needs its system context and `getSdkSandboxPackageName`. `scripts/stub-census.sh` (CI) fails on the next such class:
  it reads every registration in `SimRunner`, conditional ones too, and the framework's class hierarchy.
- Known gaps (`KnownGaps`, `ShadowKnownGaps`): what apksim is known to lack, said when an app meets it (the tripwire above
  finds the natives nobody knew of). Two kinds, each in `gaps` (`known gap: ...` after the natives), after the exit line
  (`[apksim] known gaps in this run: ...`, `Exits.log`) and in a native crash's summary (host.md "Fatal signals"):
  - The manifest's declarations apksim ignores, one line at launch: components with another `android:process` (count and
    names; providers apart, as `InstallState.installProviders` never creates those), `isolatedProcess` services,
    `sharedUserId` (not with a `sharedUserMaxSdkVersion` below 37, which a device's Android 17 ignores too). A
    component with `enabled="false"`, and a process name that is the app's own, do not count. `AppInfo.load` collects
    them in the parse of the manifest every launch makes anyway, so nothing is stored in the APK's cache entry and an
    old entry needs nothing. `apksim compat` words the same finding (`compat.py` `declared`); `-Dapksim.quiet=true`
    leaves this line and the next kind's out, not the one after the exit line.
  - The first real use in a run of a subsystem with only a silent stand-in, one line (`KnownGaps.used`): a WebView page
    (`loadUrl`, `loadData`, `loadDataWithBaseURL`, `postUrl`; not `about:` or `javascript:`, nor creating the view),
    `SmsManager.sendTextMessage`/`sendMultipartTextMessage`, `MediaRecorder.start` with audio (now writes silence, issue 940). Each was first seen to do nothing
    and say nothing on `testapks/gaps-fixture`. Left out, not tried there: `AudioRecord`
    (Robolectric's shadow is final, so it needs another way in), `SpeechRecognizer`, classic Bluetooth sockets, the legacy
    camera, data and multimedia messages. A new entry needs a `missing` row in `subsystem-audit.py`'s STATUS.

  The state is in system properties: `AppInfo` runs outside the sandbox, the shadows inside it, each with its own copy of
  the class. In a test run the lines come once per process, whatever the test; `serve` and `beam` sessions have them in
  their log, never as the reason a session ended (`Crash.Reason`). `scripts/known-gaps-check.py` (`--static` in CI's quick
  checks, the launches in ci-smoke's app leg).
- The service report (`ServiceReport`, `gaps services [on|off|all|reset]`; control, `adb shell apksim gaps services`): the
  list of what to build next for an app, as droidsim's `--trace-services` is. For every call site on a framework service
  manager (an `android.*` class named `*Manager`, `*ManagerImpl` or `*ManagerGlobal`, and `Vibrator`; not `AssetManager`
  or `ServiceManager`) it counts the calls under "Class.method(desc)" and who answered them: `stand-in` (a shadow
  answered), `framework` (no shadow, the framework's own code ran and reached the service's binder) or `native, no
  stand-in` (an unshadowed native: the default body, the same finding as `gaps`); and how many answers *look like a
  default* (null, false, 0, an empty string, collection, map or array: a `hasSystemFeature` false may be right, a
  `getActiveNotifications` empty array may not be). The short list shows the methods with a default answer, most first,
  grouped by service (`SystemServiceRegistry`'s name, read when the report is asked for); `all` every method called. It is
  off by default and costs nothing then: `on` (or `-Dapksim.serviceReport=true` on a cold launch; a standby has read it)
  has `InvokeDynamicSupport.rebindWhere` reset the managers' sites, which bind again with a counting handle (`call`
  count in front, `answer` filter on the return) and never alter an argument or answer; `off` binds them plainly again.
  Counts start at `on` and reset with `Gaps.reset` (a launch, and each test under `--instrument`, where the report shows the last test); a control `restart` does not clear them, so for an app's launch use `-Dapksim.serviceReport=true`. Only with
  direct call sites (the default): `-Dapksim.directCallSites=false` does not rebind. Test app, bottom tabs: 45 methods, 7
  with a default answer, among them `AccessibilityManager.isEnabled` x1052 (stand-in), `NotificationManager.getActiveNotifications`
  (stand-in); `CallSiteCheck` covers the counting, the three answerers, defaults and the rebind on `on`/`off`. Not done:
  a call a stand-in answers with a default by design is not told apart from one it answers by lack of work; a void
  method's answer is not judged.
- `Gaps`, `gaps-baseline.txt`: the gap tripwire, framework natives no shadow covers that were called (described under `InvokeDynamicSupport` below; `gaps` command, exit line).
- `org.robolectric.shadows.ShadowContextWrapper` (apksim's copy of Robolectric 4.18.1's): `registerReceiver` remembers the
  Activity, Service or Application it was called on while the shared base context registers (`registering()`), for
  `SystemLimits`. A copy, because every wrapper's shadow extends this class. The four grant and deny overloads
  (`grantPermissions(String...)`, `grantPermissions(int, int, String...)`, `denyPermissions(String...)`,
  `denyPermissions(int, int, String...)`) also call `PermissionGuards.syncTelephony` when a telephony permission
  changes, so a Robolectric upgrade that recopies this class must keep those four hooks.
- `ShadowSimTelephony` reads private fields of Robolectric's telephony shadows by reflection so per-getter permission
  rules never toggle Robolectric's shared static `readPhoneStatePermission` flag across threads: `ShadowTelephonyManager`
  (`line1Number`, `meid`, `slotIndexToMeid`, `dataEnabled`, `isDataConnectionAllowed`, `isDataRoamingEnabled`,
  `isTtyModeSupported`, `dataNetworkType`, `voiceNetworkType`, `networkType`, `callState`), `ShadowSubscriptionManager`
  (`throwException`, `subscriptionList`), and `ShadowTelecomManager` (`accounts`). Re-check those field names at every
  Robolectric upgrade (`PermissionGuardsTest`, `Target28Test`).
- `org.robolectric.android.controller.ActivityController` (apksim's copy of Robolectric 4.18.1's, ahead of it on the
  class path), four changes. First, a configuration change that recreates an activity no longer calls `System.gc()`.
  Robolectric collects there after destroying the old activity (its activities share one base context, and
  it wants AppCompat's weak per-context caches flushed so tests do not depend on when a collection last ran): a full
  stop-the-world collection inside every rotation, appearance, locale or font-scale change, for each activity of the
  stack that is recreated, shown or not; ~60 ms on the test app's heap, 180-250 ms with 500 MB live (JFR's
  jdk.SystemGC gave the stack), where a device collects nothing. Test runs kept it until 2026-12-20; there it was 12% of
  the CPU of most of the test app's suite in one process (perf-plan.md, "Test processes, 2026-12-20").
  `-Dapksim.recreateGc=true` brings it back (launches cold). The test app's `apksim://appcompat` (`AppCompatCheckActivity`: a
  night-qualified colour and vector read through AppCompatResources with the activity's and the application's
  context, "appcompat: activity color=#.. vector=#.., app color=#.. vector=#.., instances N") shows the same values
  with and without the collection across appearance switches and rotations; `ci-smoke.sh` checks it. The trade is
  deliberate: a destroyed activity's native-backed objects (Bitmap pixels, renderers) now wait for the next
  collection that reaches them, or Host.Memory's idle one, instead of going at the recreation. Second, both
  `configurationChange` and `recreate` instantiate the new activity through `LoadedApk.getAppFactory()` on API 28+
  (matching `Robolectric.buildActivity`) before falling back to `ReflectionHelpers.callConstructor`, so activities
  created via `AppComponentFactory` constructor injection (no default no-arg constructor) survive window resize,
  configuration changes and `ActivityScenario.recreate()` (issue 867; `InjectedActivity`, `ActivityConformanceTest`
  and `ci-smoke.sh`). Third, it counts lifecycle transitions on the main thread (each step through `transition` or
  `invokeWhilePaused`, and `visible`/`windowFocusChanged` with their idles), and `whenSettled(Runnable)` runs the
  system's side of a finish, recreate or start now when none is in progress, else posts it once the outermost one
  ends: a main-thread park inside onStop ran apksim's posted finish between `ActivityScenario.close`'s stop and
  destroy (instrumentation-tests.md, `FinishLifecycleTest`). Fourth, `pause`, `stop` and `destroy` do nothing to an
  activity that is destroyed already. At an upgrade: re-apply all four (the comment at the top of the file lists them).
- `org.robolectric.res.android.CppAssetManager2` (apksim's copy of Robolectric 4.18.1's, ahead of it on the class
  path) and `ResourceHits`: two hook lines (`GetResource`, and `GetBag(int, List)` before its cache) record every
  resource id the framework resolves, for the `deps resources` command and `crawl.py --record-deps`. Off unless
  `-Dapksim.deps=true` in a running instance (read at start and again by `Probes.reload` as a standby takes the launch, so `--record-deps --standby` is warm; test runs never). Re-copy the file and put the two
  lines back at every Robolectric upgrade.
  Robolectric 4.18.1 adopted the sparse `Theme.SetTo` and reverse-loop `Theme.ApplyStyle` optimizations upstream;
  apksim's copy keeps clearing absent types (`packages_[p].types[t] = null`) in `Theme.SetTo` and adds `trimIdle()`
  (clearing `cached_bags_` and `cachedResolvedValues` via `ConcurrentHashMap` on standby ready and first idle trim).
  - `GetResourceId` skips one leading `@` of the name, as `ResourceTypes.cpp`'s does: `getIdentifier("@mipmap/ic_launcher", null, package)`
    is the resource, not 0 (Flutter's local notifications plugin asks so for its icon, and refused with `invalid_icon`).
    `ResourcesUpgradeTest.missingResourcesAreReportedAsMissing`.
- `org.robolectric.internal.bytecode.ShadowWrangler` (apksim's copy of Robolectric 4.18.1's, ahead of it on the class
  path): Robolectric 4.18.1 added a permanent `ClassValueMap<ShadowMethods>` cache (`cachedShadowMethods`) that eagerly
  calls `method.getParameters()` on every shadow method and pins ~1.9 MB of reflected `Method`, `Parameter`,
  `AnnotationInvocationHandler`, and `LinkedHashMap` objects in Tenured for the life of the process. apksim's copy
  guards `method.getParameters()` to methods with an `Object.class` parameter and replaces the four `ClassValueMap`
  caches with clearable `ConcurrentHashMap`s dropped by `ShadowWrangler.trimIdle()` on standby ready (`Standby`) and
  first idle trim (`HeapTrim`), bringing Android 17 idle and standby footprints back to Android 16 levels. Re-copy and
  re-apply at every Robolectric upgrade.
- `scripts/relocate-libs.java` `patchVelocityMovement`: `ShadowVelocityTracker.Movement.clear` also forgets its positions.
  Robolectric resets only the pointer count while `hasPointer` looks at the positions, so a recycled tracker counted an
  earlier gesture's samples, and a fling soon after another (or after a test whose clock had run further) got a wrong
  speed or none (`InputUpgradeTest.aFlingHasTheFingersSpeed`, after any test that had flung). The build fails if the
  class changes shape.
- `patchShadowView` drops Robolectric's full-display answer for `getWindowVisibleDisplayFrame`. Android's
  `ViewRootImpl` already subtracts the window's visible insets. In a transparent editor a global layout listener
  read a bottom of 1782 with a 642 px keyboard up, while the framework returned 1140.
- Android 17 (API 37) and Robolectric 4.18.1, where Robolectric changes its mind at 37 and apksim does not (each patch in
  `relocate-libs.java` fails the build if what it patches is gone):
  - `patchShadowView`: real draw traversals are not forced on. They draw each window a second time on the main thread,
    beside HwRenderer or a screenshot: slower scrolling and captures of the frame before. Without them
    `ShadowSimViewRootImpl.updateRenderTargetIfNeeded` keeps 37's `mRenderTargetIsValid` false while there is no
    surface, or ViewRootImpl waits for a draw that never comes.
  - `patchShadowChoreographer`: 37 keeps the vsync Choreographer. The one without vsync paces frames 15 ms apart
    whatever `setFrameDelay` says: 66 fps for 118. Its DisplayEventReceiver shadow is capped at 36, and the capped
    class's methods are not found through a subclass either, so `ShadowSimDisplayEventReceiver` declares each again
    (and `nativeInit` with 37's arguments).
  - `SimRunner.setUpApplicationState` turns 37's lock-free MessageQueue off (`setUseDeliQueue(false)`): it leaves
    `mMessages` empty, which `settle`, the crawler and `Host` read, so `settle` answered while a message was due.
  - `ShadowSimViewConfiguration`: the framework's own timeouts, and no permanent menu key.
  - `CppAssetManager2.Theme.SetTo` between two AssetManagers maps cookies and package ids and leaves out what the
    destination cannot resolve, as AOSP has since Android 11 (`setToAcrossAssetManagers`); both managers first take the
    framework's packages as they are now, or a copy into the first context of a second language lost every framework
    reference (`ThemesUpgradeTest.aThemeCopiedToAnotherLanguageKeepsTheFrameworksReferences`, run alone).
- The copies name Guava (and errorprone's annotations) as `apksim.relocated.com.google...`, as the relocated
  Robolectric jars in `work/runtime/lib` do (translator-and-caches.md "The runtime's libraries"): a fresh copy's
  `com.google.common` imports must be changed the same way, or it compiles against nothing.
- `org.robolectric.res.android.ZipArchiveHandle`, `ZipFileRO` and `FileMap` (apksim's copies of Robolectric 4.18.1's,
  ahead of them on the class path): replace per-archive `java.util.zip.ZipFile` + `localHeaderOffsets`
  `HashMap<String, Long>` (2.5-8.5 MB of `ZipFile$Source` CEN/entries/table + ~4.3 MB of boxed header offsets per
  process) with a read-only `MappedByteBuffer` and a compact open-addressed `int[]` hash table of CEN offsets (~256 KB
  for the framework jar, ~8 KB for a typical APK), supporting ZIP64 EOCD for >65,535 entries and falling back to
  `ZipFile` for >2 GB archives or 64-bit per-entry fields (`-Dapksim.mappedZip=false` disables). `ZipFileRO` drops the
  throwing `finalize()`; `FileMap.createFromHandle` reads entries directly from `ZipArchiveHandle.readEntryBytes`, and
  `MappedResources.table` slices stored `resources.arsc` or inflates deflated ones straight from the mapped archive.
  Re-copy and re-apply on Robolectric upgrades.
- `MappedResources`, `org.robolectric.res.android.CppApkAssets` and `ResourceString` (apksim's copies of
  Robolectric 4.18.1's, ahead of them on the class path): a `resources.arsc` is a mapped file, not a `byte[]` on the
  heap. Robolectric inflates the framework's table (16.7 MB, the largest object of an idle instance's heap) and
  reads the app's own into arrays in every process; `CppApkAssets.LoadImpl`, the one place a table becomes a buffer,
  now asks `MappedResources.table` first. A stored table (an APK's) is mapped where it lies in the APK
  (`ZipArchiveHandle.dataOffset`), as AppClasses maps DEX files; a deflated one is inflated once into a file named
  by the entry's CRC and length and mapped from there: the framework's in `STATE/cache/framework/` (a standby has no
  APK), another APK's in its cache entry (`arsc/`, swept with it). The buffer is read-only and direct, so the copy
  of `ResourceString.decodeString`, the only reader that asked a buffer for its array, copies a string's bytes out
  first when there is none. Anything that fails answers null and the table is read as before; a beamed instance may
  read `cache/framework` (the launcher's profile) and never writes it, so it maps the table once any other launch
  or training has left it; the Linux image keeps the file from its training (a volume mounted at its `work/cache`
  hides it, and the first run inflates it into the volume). A table inflated for a cache folder that cannot be
  written serves that launch from the heap. Old framework tables, one per framework jar ever used, are not
  removed. `-Dapksim.mappedResources=false`, or `APKSIM_MAPPED_RESOURCES=0` in the environment, reads tables into
  arrays again (A/B; a standby keeps the environment it was started with, so `--stop-standbys` between runs).
  `scripts/check-mapped-resources.sh [APK...]` (CI, `MappedResourcesCheck`) decodes every string of the framework's
  table and the APKs' both ways and compares them, with a deflated copy of the first APK's table, then
  (`--system-locales`) the framework table's re-parse for a second language (below).
- The framework table parsed for one language (`CppApkAssets.addResType`/`ensureSystemLocale`, PR 830; launch.md
  "Lazy framework start"): the first `CppAssetManager2.SetConfiguration` with another language re-parses the whole
  table from the mapped buffer. Two things the re-parse must keep (fixed after 0.92.0, whose release image's split
  fixture crashed in `new TextView` with "Could not find object with nativeId: 1"):
  - The value pool's native id. The Java `ApkAssets`' `StringBlock` names the framework table's global
    `ResStringPool` by the id `ShadowArscApkAssets9.nativeGetStringBlock` handed out; Robolectric's registry holds
    pools weakly and a pool's finalizer unregisters its id, so a re-parse that dropped the old `LoadedArsc` left the
    id dangling after the next GC (timing-dependent: CI images missed the window, the release image hit it every
    time). The re-parsed table now takes the old one's pool (the same bytes: only type chunks were left out), set
    reflectively since `LoadedArsc.global_string_pool_` is final; if that ever fails the old pool is kept in a static
    field instead (and the check below fails). That is the only pool handed to Java by id (`nativeGetStringBlock`; the
    package type and key pools are read in Java). Memory: none extra, one pool as before; the filtered table's
    packages are collected once no manager holds them (a manager not configured again keeps them, ~14% of the type
    chunks' ~2.3 MB, as in 0.92.0; the proposed alternative, keeping the whole old `LoadedArsc` reachable, would
    have kept them for good and left two pools).
  - Every manager's packages, not only the one that asked. A `CppAssetManager2` holds the `LoadedPackage`s of the
    table it was built from in its package groups; before, only the manager whose `SetConfiguration` caused the
    re-parse rebuilt them, so any other manager built earlier (`Resources.getSystem()`'s, an earlier context's)
    kept the one-language table and answered, for example, `android:string/cancel` in English after being configured
    for French. Each manager now records `CppApkAssets.systemTableGeneration()` when it builds its package groups and
    rebuilds them at its next `SetConfiguration` once the generation moved (once per manager; a manager is only asked
    for another language through `SetConfiguration`). The fast path's flag (`allSystemLocalesLoaded_`) turns true only
    after the re-parsed table and the new generation are published (filtering reads `parseAllSystemLocales_`, set at
    the start), so a manager configured on another thread during the re-parse waits for it rather than keeping the
    filtered packages.
  - A framework table read without the mapped buffer (`-Dapksim.mappedResources=false`, a cache folder that cannot be
    written, a beam sandbox without the cached table) has nothing to re-parse from, so it is not filtered at all
    (before, it kept English only and never recovered).
  `scripts/check-mapped-resources.sh` (`MappedResourcesCheck --system-locales`, a plain JVM, `-Dapksim.locale=en`):
  loads the framework table, keeps only its pool's id, builds a manager for English, one for French (the re-parse),
  GCs and runs finalizers five times, then looks the id up and configures the first manager for French. On 0.92.0's
  runtime both fail (the id names nothing, or a collected pool; "Cancel" for "Annuler"); after, both pass. It runs
  again with `-Dapksim.mappedResources=false` (the unmapped table: "Cancel" in French before, "Annuler" after).
  docs/perf-plan.md, "Resources mapped", has the measurements.
- `CppApkAssets.ForEachFile` (the same copy; `AssetManager.list`): answers from an index of the archive's `assets/`
  entries, built at the first call, with the device's rule (ApkAssets::ForEachFile, quoted in the file): the files
  directly in the directory, and each directory directly in it once. Robolectric's port walked every entry of every
  archive at each call (the framework jar has ~77,000: 2.8 ms a call once compiled), named a file in a subdirectory
  as `sub/file`, and named a subdirectory only if the archive had an entry for the directory itself, which APKs do
  not; an app that walks its assets by `list` therefore saw no directories at all. `AssetManager.list` holds the
  manager's lock, so a keyboard app indexing 40 asset directories on a background thread kept its main thread
  waiting at every resource read: its warm launch went from ~770 to ~240 ms. `scripts/check-asset-list.sh` (CI quick checks, `AssetListCheck`, a plain JVM) checks the names for an
  archive with and without directory entries and that 200 listings beside the framework jar take under 0.4 s (1-2 ms;
  Robolectric's file fails every part of it). An archive with no entries used to end the whole listing (`false`, which AOSP keeps for an iteration error) and no longer does. Not done: the same listing compared on an emulator (a test app screen).
- `FrameworkFlattener`'s `STATICS_APART`: tagsoup's `HTMLScanner` (android-all's, behind `Html.fromHtml`) has its
  static fields in `HTMLScanner$ApksimStatics` in `android-all-flat.jar`, and every `getstatic`/`putstatic` of them
  is redirected (launch.md "Static initializers that loop over their own fields" for why). Nothing may read those
  fields by name; `APKSIM_FLAT_FRAMEWORK=0` runs the class as Robolectric ships it.
- `org.robolectric.util.reflector.Reflector` (apksim's copy ahead of Robolectric's on the class path): checks for a
  pre-generated `<Interface>$$ApksimReflector` class emitted into `android-all-flat.jar` by `FrameworkFlattener`
  (`b2-v15`, 359 `@ForType` interfaces, framed at Java 8 so JDK 24 CDS archives all 51 startup reflectors into shared
  RO pages) and isolates `ReflectorClassWriter`/ASM inside `Reflector$RuntimeGen` so ASM is never loaded on the fast
  path. `FrameworkFlattener` (`b2-v17`) also prunes duplicate `__robo_data__` / `$$robo$init()` / `$$robo$getData()` on unshadowed
  subclasses (`roboDupPruned=12742`), synthesizes `Activity.isUiContext()`, `isConfigurationContext()`, and
  `getDisplay()` (keeping `Application.getDisplay()` throwing as on a device; `UiContextTest`), and `scripts/relocate-libs.java` upgrades pre-Java-6 library classes (`< 50`) to
  `V1_8` with `JSRInlinerAdapter` + `COMPUTE_FRAMES` so JDK 24 CDS archives `javax.inject`, `junit`, `hamcrest`,
  `sqlite4java`, and `asm`. Re-copy and re-apply at every Robolectric upgrade.

## Stand-ins for the JDK classes the framework calls

On a device the framework and libcore's `sun.*` and `jdk.internal.*` are one boot class path. Here those are the JDK's,
in packages java.base does not export, or gone from it: such a call threw IllegalAccessError or NoClassDefFoundError
(issue 1078). `FrameworkFlattener` (`JdkInternalRefs`) rewrites the references in `android-all-flat.jar` to the nested
classes of `JdkInternals`, which have the members the framework uses, on public API. No `--add-exports`: that would
change every launch and the AOT cache, and open the JDK's internals to app code.

- `PKCS7`, `SignerInfo`: `RecoverySystem.verifyPackage` (public API) and the v1 signature of an APK (below) read the block
  and check the signature with them. The framework's own Bouncy Castle parses the block; the steps after that are libcore's,
  on `MessageDigest` and `Signature`, streaming the package. (Bouncy Castle's CMS verifier did them first. It knows no
  signature for an EC key named by its own id, which is how Google's apksigner writes a v1 EC signer, and hands a
  provider's raw DSA a 32-byte digest.) The framework's body still finds the footer, compares the
  key with the trusted certificates and reports progress. As in libcore, an expired certificate passes, and one whose key
  usage excludes signing does not. Bouncy Castle throws unchecked for a malformed signer, which it parses late: that
  becomes the SignatureException or IOException of a device, and what the
  app's progress listener throws passes through. `RecoverySystemTest`: blocks made with OpenSSL, RSA without signed
  attributes and EC with; a changed package, a changed signature and an untrusted certificate are SignatureExceptions.
- `ApkSignatures`: `PackageManager.getVerifiedSigningInfo` (public API, 35), who signed an APK file. The verifier
  (`android.util.apk`) is the framework's; what it lacked here (issue 1096):
  - Schemes v2 and up threw IllegalAccessError: `MemoryMappedFileDataSource` wraps its mmap in a
    `java.nio.DirectByteBuffer`. `feedIntoDataDigester` maps the same part with `FileChannel.map`, unmapped as it returns.
  - v1: `StrictJarFile` found no entry in any file, so a v1-signed APK was refused as an unsigned one is. Its five
    natives read the archive as libziparchive does, by the descriptor, and refuse what it refuses (two entries of one name,
    bytes after the end record, a local header that disagrees with the central directory). `ZipEntry.getDataOffset`
    (`JDK_MEMBERS`) and `sun.security.jca.Providers` are its other two gaps.
  - `SigningInfo` answered null: Robolectric's shadow tells only what a test gave it, and writes that to a Parcel. An empty
    shadow replaces it, so the framework's own body answers, for the package manager's too.
  - `VerifiedSigningInfoTest`: APKs from apksigner (`scripts/make-signing-fixtures.sh`; assets `signing/`) with v1, v2 and
    v3 signatures, RSA, EC and DSA keys, several signers, a verity digest and a rotated key with its history, against the
    digests `apksigner verify` prints; each minimum scheme against each APK; the test app's own APK; unsigned, stripped
    and changed files, each refused for its own reason.
  - Not done: ZIP64 archives signed with v1 alone are refused. Scheme v4 needs a signature in the file system (incfs), so
    asking for it is always refused, as on a device for a file outside of it.
- `CalendarDataUtility`, `LanguageTag`: `libcore.icu.LocaleData`, and through it `SimpleDateFormatData` and
  `DecimalFormatData`. Hidden API, which older code reads by reflection for month names or the first day of the week.
- `CompoundEnumeration` (gone since JDK 9): `getResources` of a `BaseDexClassLoader` with shared libraries
  (`DexLoadingTest.resourcesOfSharedLibrariesAreListed`).
- Members libcore added to public JDK classes (`JDK_MEMBERS`, static methods of `JdkInternals`), which threw
  NoSuchMethodError, mostly out of public API (`LibcoreMembersTest`):
  - `InetAddress.getAllByNameOnNet`, `getByNameOnNet`: `Network.getAllByName` and `getByName`, now the JDK's lookup,
    and so `NetResolver`'s. `parseNumericAddress`: `VpnService.Builder`'s methods that take addresses as text.
    It parses with `InetAddresses`, whose Robolectric shadow looked names up (`isNumericAddress("localhost")` was true, a
    host name sent a DNS query); `ShadowSimInetAddressUtils` lets through only addresses written out, as a device.
  - `DatagramSocket.getFileDescriptor$`: `TrafficStats.untagDatagramSocket`, `VpnService.protect` (false). The JDK does
    not give the descriptor out, so it is one that is no open file, and `ParcelFileDescriptor.fromDatagramSocket` throws.
  - `ByteBuffer.setAccessible` does nothing: a MediaCodec buffer the app has given back stays usable. `System.logI`,
    `logW` go to logcat.
  - `DateFormat.is24Hour`, a field, is read from `Settings.System.TIME_12_24`, from which ActivityThread sets it on a
    device (`SimpleDateFormatData.getTimeFormat`).
- `ShadowSimICU`: `ICU.getBestDateTimePattern`, which those time patterns come from. Robolectric's shadow answers four
  skeletons in US English and gives any other back as it is ("Hm" for "HH:mm"); ICU's own generator answers now.
  `LocaleDataTest` compares names, weeks, date patterns and number symbols with `android.icu` for 19 locales (right to
  left, Persian, Buddhist and Japanese calendars, other digits, `-u-fw-` and `-u-nu-`), and a few with CLDR's values.
- `ShadowSimZoneStrings`: `libcore.icu.TimeZoneNames.getZoneStrings`, hidden API for a table of zone names (id, long and
  short standard name, long and short daylight name). It asked a native method of `com.android.icu.text.TimeZoneNamesNative`,
  a class Robolectric does not instrument, so the call was an UnsatisfiedLinkError (issue 1096). The names are
  `android.icu`'s, asked as that native asks ICU's; a zone without one gets its offset (`GMT+05:30`). The rows are sorted by
  id, as on a device: `TimeZone.getAvailableIDs` is the JDK's here, which is not, and `TimeZoneNames.getDisplayName`
  searches them. The ids are the JDK's too, with a few a device lacks (`ACT`, `SystemV/...`). `ZoneStringsTest`: 12 locales
  against `android.icu`, a few names against CLDR's values, and every id found again.
- `ShadowSimSystemCleaner`: `android.system.SystemCleaner.cleaner()` (API 33) is one shared `java.lang.ref.Cleaner`,
  made on the first call, with an `apksim-system-cleaner` daemon thread set up as the JDK's common cleaner's is (its
  priority, no context class loader, no inherited thread-locals), whichever thread asks first. The framework's body
  returns `jdk.internal.ref.CleanerFactory.cleaner()`, so the first call threw, and with it every library whose
  uniffi-generated Kotlin bindings free their Rust objects through it (issue 1077, `SystemCleanerTest`). The
  framework's own callers (`JobParameters`, `TaskSnapshotManager`, `CancellationSignalBeamer`) get the same cleaner.

`JDK_LEFT` names every other reference, class and target, with the reason it stays. **`build.sh` fails** for a reference
to an internal class, or to a member the JDK's class does not have or keeps to itself, that is in none of the tables, for
a stand-in without the member called, and for a reason no longer needed, so a framework upgrade cannot bring one in
unseen. The stamp covers `JdkInternals`, so an edit there is checked too. ART's own methods of `java.io.FileDescriptor`
get no stand-in: their callers are shadowed (above, who owns a number), or never run. Their rows in `JDK_LEFT` name the
same classes as `checkDescriptorCalls` in the stub census, which verifies that each such shadow is there. Left out: the system server's classes
(com.android.server), and the constructor without arguments the instrumentor adds. The internal classes by hand (the
`sun.misc.Unsafe` rows are fine, `jdk.unsupported` exports it; the `java.*` classes are the JDK's own copies here):

    jdeps --multi-release 21 --ignore-missing-deps -verbose:class -e '^(jdk\.internal|sun)\..*' \
      work/lib/android-all-instrumented-*.jar

Not done: reflection into the JDK's internals is not seen; nothing was compared with a device.

Native methods of classes Robolectric does not instrument (issue 1096 fixed the zone names') are an UnsatisfiedLinkError
when called, not a default.

`android.util.Xml.parse` with a SAX handler, and `android.sax`, met that in `org.apache.harmony.xml.ExpatParser` and
`ExpatAttributes` (issue 1168). `native/expatparser.c` (`libexpatparser`) answers their 20 natives: a C port of AOSP's
`org_apache_harmony_xml_ExpatParser.cpp` over the system's Expat, macOS's `libexpat.1.dylib` and Ubuntu's `libexpat1` in
the Linux image. So events, columns, messages and what is refused are Expat's, which a stand-in over the JDK's parser would
not give (Xerces counts columns differently, words its errors differently and opens external entities).

- No shadow can answer for these classes. The library exports the methods under their JNI names, and the JVM finds them there
  because `NativeExpat`, which loads it, has the framework's class loader. `FrameworkFlattener` puts the call to
  `NativeExpat.load` into ExpatParser's static initializer, ahead of its first native, so only an app that parses loads
  the library. Like the stand-ins above it is missing with `APKSIM_FLAT_FRAMEWORK=0`.
- HotSpot's `NewStringUTF` and `GetStringUTFChars` use modified UTF-8 and Expat UTF-8: the port converts names, values and
  lookups itself, or a character outside the BMP is garbage. HotSpot also allows no call into Java with an exception pending.
- An external entity or DTD is never opened: `ExpatParser.handleExternalEntity` returns without an `EntityResolver`. An
  entity bomb ends in Expat's own limit (`limit on input amplification factor ... breached`, Expat 2.4 on).
- A parser's native memory waits for its finalizer, as on a device: a `Locator` kept past the parse still answers.
- Checked: `XmlSaxTest`, in the image's suite over Ubuntu's Expat and in `mac-native` over macOS's; by hand also over
  Expat 2.5.0, 2.6.1, 2.6.4 and 2.7.3, so its columns and messages are not one version's. And, by hand on a plain JVM with the framework's classes, 200,000 documents (cut short, bytes
  changed, five encodings, namespaces on and off, resolvers, handlers that throw or parse again) gave the same events
  and errors as AOSP's file over the same Expat, 50,000 of them under AddressSanitizer. Not compared with a device.

`javax.xml.parsers`' two factories are Android's too, for app code and for the framework's own (issue 1169). libcore's
`SAXParserFactory` and `DocumentBuilderFactory` make `org.apache.harmony.xml.parsers`' classes, whatever the system
properties and `META-INF/services` say; the class loaded here is the JDK's, whose Xerces opened a document's external DTD
(a request, and an exception when it was not there) and put an external entity's file into the text. The framework jar has
Android's: SAX over `ExpatParser`, DOM over KXmlParser and `org.apache.harmony.xml.dom`. Neither opens anything by itself.

- `dev.apksim.AndroidXml` makes them. The translator sends the calls there (`MethodTranslator.XML_HOOKS`: SAX's
  `newInstance()`, DOM's and its three siblings of API 37), `JniNames.method` the same by reflection, and `FrameworkFlattener`
  the framework's own calls (Passpoint and entitlement documents, certificates). Not system properties: apksim parses in
  the same JVM (`Packages`, `SystemLink`, `Instrument`) and the JDK looks the factories up itself. Both keep the JDK's parsers.
  `SAXParserFactory` has no `newNSInstance()` and the like on Android (API 37.2); `javap -cp android.jar` shows the JDK's
  class, which has them: unpack the class file to see Android's.
- What Android refuses is refused, by its own code: `disallow-doctype-decl`, secure processing (`SAXNotRecognizedException`,
  `ParserConfigurationException`), attributes, validating parsers. `setXIncludeAware(false)` throws on Android and not in the
  JDK's base class, which these classes extend here: the flattener adds the override.
- `javax.xml.transform` and `javax.xml.xpath` are still the JDK's, over Android's DOM, and that needed help in two places.
  Android's DOM takes nodes of its own classes only (`importNode` casts, `adoptNode` answers null), and the JDK makes Xerces
  documents. So a `DOMResult` without a node gets an empty Android document, as Android's own Xalan begins, and XPath over
  an `InputSource` parses it with Android's parser. And the JDK's `SAX2DOM` passes `""` for no namespace, which Xerces made null and
  Android's DOM keeps (`getElementsByTagNameNS(null, ..)` then finds nothing): the transformer writes SAX events to
  `AndroidXml.DomFiller` instead, which makes it null as Xalan's `DOMBuilder` does. CDATA sections become text there, as with
  `SAX2DOM` (Xalan keeps them): the JDK reports a section's end only at the next tag, so text after it would land in it.
  All this only for the JDK's classes, not for a transformer or XPath the app brought.
- Android's DOM is stricter or poorer than Xerces in ways an app meets on a device too: a Document is not cloned
  (`NOT_SUPPORTED_ERR`), an internal entity stays an `EntityReference` without children, `compareDocumentPosition` is unsupported. A
  parser from a SAX factory that was told nothing is namespace-aware. A transformer without a stylesheet refuses a
  `SAXSource` over a namespace-aware `ExpatReader`: Xalan and the JDK both ask it for `namespace-prefixes` as well.
- Checked: `JavaxXmlTest` (expected values read in AOSP's source, not a device's). `translate-all.java` before and after over
  the test app and 13 corpus apps that name these classes: only classes that call them changed, 27 of 210,000. AntennaPod
  reads a feed whose DTD is not there, with no request for it.
- Not done: `XMLReaderFactory`, which gives the JDK's Xerces reader (AOSP's throws unless `org.xml.sax.driver` or a
  service names one), and a `StreamSource` read by a transformer: these still open external DTDs and entities.
  `SchemaFactory` works here, where AOSP finds none and throws.
  `newInstance(String, ClassLoader)` is the JDK's and finds its internal classes. A method handle on a factory gets the
  JDK's. With `APKSIM_FLAT_FRAMEWORK=0` the framework's own calls and `setXIncludeAware(false)` would be the JDK's and
  SAX would lack its natives; no app starts in that mode now (`MessageQueue`'s initializer fails before the app's code).

Public API that still fails so, seen in a probe of 2026-12-21, no issue yet:

- `android.util.TimeUtils.getTimeZone` and `getTimeZoneIdsForCountryCode`: `com.android.i18n.util.Log`, reporting that the
  time zone module's files are missing. The log alone would not help: without the files `android.text.format.Time` fails
  too, in its constructor (NullPointerException in `com.android.i18n.timezone.ZoneInfoDb`). Nor would the files alone:
  `ZoneInfoDb` maps `tzdata` with `Os.mmap`, which works (`OsMemory`), but reads the mapping through the `peek`
  natives of `com.android.i18n.timezone.internal.Memory`, whose 22 have no answer (read in the bytecode, not run). It
  needs both: the files, and those natives (or a `MemoryMappedFile` and iterator on a ByteBuffer).

`com.android.org.conscrypt.NativeCrypto` has the most such methods, and the probe found no public API that gets to one:
`X509TrustManagerExtensions` and `SSLSockets` are shadowed; `SSLEngines` takes Conscrypt's engines only, and those here are
the JDK's; `DevicePolicyManager`'s certificate store hashes names in Java; `KeyChain`'s keys and chains are refused before
that ("User must be unlocked"). `SSLCertificateSocketFactory.createSocket` fails, but for another reason: it casts the JDK's socket
to Conscrypt's (ClassCastException). No check fails for a new path onto such a native: `docs/stub-census.tsv` lists them
as `unshadowed`, and `scripts/stub-census.java` would be the place, beside `checkDescriptorCalls`.

## Services Robolectric lacks

The device-difference probe (docs/conformance.md) found 16 system services `getSystemService` gave null for, and getters
that threw because a proxy without a service answered null for an object or a list. An app's `getSystemService(X)!!` or the
first call on the manager then crashed. The answers below were compared with an API 37 emulator.

- `SimServices` has the binders: `LazyBinderServices.onMiss` asks it on a service's first lookup, so nothing is built at
  launch. Each extends the AIDL interface's `Default` and answers what a phone with nothing of that kind answers: game
  (mode, configuration), domain_verification (the web links the manifest declares), midi (no devices), people (conversation
  statuses), lights (none), hardware_properties, security_state (patch levels, kernel), serial (no ports), blob_store,
  sdk_sandbox (no sandbox to load into: the documented load error), device_lock, pcc_sandbox, file, uri_grants,
  media_communication. `reset()` drops them between tests.
- `SimBlobStore` is a working blob store: sessions, the digest check on commit, leases and their quota. Blobs are temporary
  files that live as long as the process and are not shared between instances.
- `ServiceAnswers` holds the shadows for managers whose answer is not a binder's: performance hints (sessions are accepted
  and their reports dropped), PackageInstaller's staged sessions, GnssCapabilities, the managed subscriptions policy, contact
  keys (the permission check, then nothing stored) and AutofillManager's user data and field classification (no service:
  empty). Values a test sets win. `VolumeKeys` answers `getSession2Tokens`.
- `SystemFeatures` lists `android.software.midi` and `android.software.device_lock` for handhelds, as the emulator does.
- Left null: `app_search` (the platform's document index is not simulated; a service that failed every session would be no
  better) and `app_function`, which is indexed by it.
- Not done: the app's own MidiDeviceService and MediaSession2 sessions are not listed; `createHintSession` accepts another
  process's thread ids (a device gives null); security_state has no WebView or module keys; conversation statuses end with
  the process.
- `SystemServiceManagersTest` and `ServiceAnswersTest` in the test app's suite state the behaviour; the latter's
  `theHeadroomFollowsTheThermalStatus` needs apksim's `thermal` command and is skipped on a device.
- Additional device-probe shadows: `LocalSockets.ShadowSimOs` / `ShadowSimParcelFileDescriptor` / `ShadowSimLinux`
  implement real fd `lseek`, `ftruncate`, `fsync`, `fdatasync`, `read`/`write`/`pread`/`pwrite` (`OsLinuxFdTest`), and who
  owns a descriptor (`DescriptorOwnershipTest`; "ART's own methods of `java.io.FileDescriptor`" above);
  `ShadowSimInputMethodManager` lists a default `en_US` system keyboard subtype, focused-window `isActive` and
  `isAcceptingText` for a focused text editor, and `ShadowSimActivity.getCurrentFocus` is the window's focused view
  (`InputMethodManagerTest`); `ShadowSimInputManagerGlobal` exposes a virtual keyboard (`-1`) and touchscreen (`1`)
  with display motion ranges matching `Host` touch `MotionEvent` device IDs (`InputDeviceTest`); and
  `ShadowSimTelephony` (`TelephonyManager`, `TelecomManager`), `ShadowAnnouncedSmsManager.getSubscriptionId`, and a
  sticky `SIM_STATE_CHANGED = ABSENT` broadcast in `SystemBroadcasts` return consistent no-SIM answers
  (`NoSimTelephonyTest`). Robolectric's telephony permission flags follow the real grant (issue 955,
  `PermissionGuards`); `getLine1Number` checks READ_PHONE_NUMBERS, and `getOwnSelfManagedPhoneAccounts` MANAGE_OWN_CALLS.
  Getters a device answers without READ_PHONE_STATE read the shadow fields directly, so they never flip the shared flag.
  `getDataNetworkType` also accepts READ_BASIC_PHONE_STATE, `getCallState` needs no permission below target 31,
  `getPhoneAccount` wants READ_PHONE_NUMBERS from target 31, and `placeCall` accepts CALL_PHONE or MANAGE_OWN_CALLS.
  The flags are applied when a telephony shadow first loads, not at install.
