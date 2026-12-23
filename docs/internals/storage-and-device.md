# Data slots, external storage, device paths and sysfs files

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes
- `Storage`: per-PID scratch under `work/tmp` (swept on next launch) and persistent app data under
  `work/cache/data/<pkg>/default` (or `instance-N` when several run); `--fresh` empties the slot it takes first.
  `work/` is a checkout's state folder; an installed release's is `~/Library/Application Support/apksim` (a space in
  the path; launch.md "State folders"), and data slots and their `.device/` folders are under its `cache/data` the same way.
  `SlotDevice`: what a device keeps outside the app's data, beside the slot in `<slot>.device/`, taken with the slot
  before Application.onCreate (warm or cold): `sdcard/` is external storage (`/sdcard`, its public folders such as
  Download inside it, mounted; Robolectric's was two temp folders per process, "removed"; the File overloads too:
  `getExternalStorageState(File)` for anything under it, emulated for it and the app's external folder; it is also the framework's first external folder, `UserEnvironment.getExternalDirs`, whose empty list made `Environment.isExternalStorageManager()` throw, and all-files access is its op's default, so that answers false as on a device: `apksim://slot`'s storage line; `SlotDevice.mount` does all of it for a test run too), and `settings.properties`
  the Settings.Global/Secure/System values that differ from the defaults (by the app or `adb shell settings put`;
  Robolectric's static maps, read every 250 ms from Host's loop and on exit (Host.exit, the warm client hanging up,
  a JVM shutdown hook for SIGTERM and the app's System.exit), as no write hook exists, and written a
  last time by `SlotDevice.close` at the start of `SimTestEnvironment.resetState`, which then ends it: the reset puts the
  defaults back, and a flush after it (the warm client hanging up after Host.run threw) erased the file; not
  animator_duration_scale or font_scale, which `animscale`/`fontscale` own). Apps keep a device id in /sdcard and a
  setup-done flag in Settings.Global on purpose; before, every launch lost them. `--fresh`, `ctl.py erase` and serve's
  cleanup clear it with the slot; `--sdcard-file PATH=text:TEXT|BASE64` (repeatable; `SdcardSeeds`, 64 KB a file, 72 KB in all, inline so serve and beam allow it) writes a file into the slot's `sdcard/` before onCreate, over what the slot had; `--data-file PATH=text:TEXT|BASE64` (issue 752; `DataSeeds`, `SlotDevice.seedDataFiles`) does the same into the app's own data, the slot itself, under `DataSeeds.DIRS` (the folders `TabFiles` takes), sharing those limits; unlike the other seeds it is written again when the app restarts itself (the issue asks for it, so the app's own change to the file is undone, except for an explicit task restore via `kill-restore`, which skips seeding); it deletes a preference file's `.bak` and a database's `-journal`/`-wal`/`-shm` first (`DataSeeds.stale`), never writes through a link the app made, and runs in running instances only; what the app reads in `attachBaseContext` comes before it (the slot is not linked in yet), and a preferences file opened there stays in ContextImpl's per-process cache, so `onCreate` misses the seed too and a later `apply()` rewrites the file (from the code, not run; any persisted preference has this limit). Checked: `scripts/slot-check.sh`; (the rewrite after `apksim://exit?kind=restart` and the `.bak` removal included); by hand, the journal and `-wal` removal, the refusals and a linked `files`; not driven through a serve or beam session. Not done: a tab message that relaunches the app in its session (issue 752's second part). `--broadcast 'ACTION;es|ez|ei|el|ef:K=V'` (repeatable, 64 at most, 1024 characters each: issue 422, each costs one ordered `sendBroadcast` before the first activity, and the `i` message says `maxBroadcasts`; `LaunchBroadcasts`, from `Host.run` just before the start activity, so after Application.onCreate; ordered, package-set, runtime and manifest receivers; logs `[apksim] broadcast ACTION: result=N`; the test app's `ComposeApp` has a `dev.apksim.testapp.SET_FLAG` receiver) sends one to the app; `--setting NS:KEY=VALUE` (repeatable) sets a value before onCreate, kept like a
  `settings put`, and in test runs at each test's setup (one for animator_duration_scale or font_scale runs the
  control's code, `setAnimatorScale`/`setFontScale`, and is not kept; `--anim-scale` wins over an
  animator_duration_scale seed; the font scale is `--font-scale`, else the last
  font_scale seed, with Settings.System FONT_SCALE beside it (as `fontscale` now sets too), set again after each setQualifiers that resets it: Host.run's, and a test's setup in SimRunner,
  so the test's activities get it too). Test runs otherwise start each test from a clean device.
  `scripts/slot-check.sh` checks it (CI: `ci-smoke.sh`). Files written beside their final name and renamed into place get `Storage.tmpTag()`, PID plus a random part:
  containers sharing a cache volume repeat PIDs (the image's JVM is PID 1).
- `DeviceSettings`: the 37 settings of the probe's list that every device has and Robolectric lacks (the brightness, the
  rotation lock, `accessibility_enabled`, `default_input_method`, `device_name`...), so `getInt` without a default no
  longer throws SettingNotFoundException. `seed` puts them straight into the shadows' maps where nothing is there yet:
  at the start of each launch and each test's setup (`SimRunner`, beside `ShadowSimProcess.starting`), so `Application.attachBaseContext` reads them;
  `SlotDevice.take` snapshots them as the defaults (so they are not written to `settings.properties`). What the slot stored and `--setting` come after
  them, just before the providers and onCreate: attachBaseContext does not see those. A phone's defaults, with the emulator's oddities left out (it never turns its screen off and stays on while
  plugged in). What mirrors apksim's own state follows it: `wifi_on`, `mobile_data` and `airplane_mode_on` (`network offline`, not
  both radios off) from `NetConnectivity.publish`, with ACTION_AIRPLANE_MODE_CHANGED, each only when its own state changed since it was last written
  (networks are published for other reasons too, and what a test, the app or `--setting` wrote stays); `ui_night_mode` from `--appearance` and
  `appearance`; `zen_mode` from `setInterruptionFilter`; `adb_enabled` from `--adb`; `device_name` from `--build MODEL`. Those but the last are `LIVE`:
  never kept in a slot nor read from one (last launch's airplane mode would come back), though `--setting` of one applies
  until its state changes, again after an app restarts its own process (`Restarts`; `scripts/slot-check.sh`). The default sounds are Uris of the emulator's files, which MediaStore here does not have: `getRingtone` and
  `MediaPlayer.create` of one are null as before, opening one is a FileNotFoundException. Writing a key does not move what it
  stands for (`settings put global airplane_mode_on 1` leaves the network up, as on a device). `DeviceDefaultsTest`; by hand, the options and that a relaunch
  starts from its own state.
- `DevicePaths`, `native/devicepaths.c` (`libdevicepaths`): the app's external storage is at a device's path. Before,
  Environment and the app's external folders answered the host folder of the data slot
  (`/Users/NAME/.apksim/cache/data/PKG/crawl-0.device/sdcard`), which an app shows (a "data folder" setting): it
  differed between instances and named the host's user. Now `SlotDevice.take` tells the framework
  `/storage/emulated/0` (Environment's directory and public directory, `UserEnvironment.getExternalDirs`, the storage
  state tables), and the library, put in front of libc in each instance's JVM by the launcher (`DYLD_INSERT_LIBRARIES` after
  `sandbox-exec` on macOS, beside libloopback; `LD_PRELOAD` on Linux, the image builds it), rewrites a path under
  `/storage/emulated/0`, `/storage/self/primary`, `/sdcard` or `/mnt/sdcard` to the slot's `sdcard` folder in every
  file call the process makes (`open`, `stat`, `opendir`, `rename`, `mkdir`, `remove`, `fopen`, `mkstemp` and its
  variants, xattrs, the `*at` and 64-bit variants; glibc's old `__xstat` family through `stat`, and `__xstat` when an
  old glibc has no `stat`; on the Mac `copyfile`, `renamex_np`, the plain `realpath` and UNIX03 `fopen` symbols that
  `bionic_lookup`'s dlsym hands an app's native code; and calls libc makes inside itself, which a preload or dyld
  interposing never sees, by wrapping their entry: `creat`, `scandir`, `glob` (matches unmapped back), `nftw`/`ftw`
  (the callback sees device paths), `fts_open` (its root only), `inotify_add_watch` on Linux), so the JDK,
  Robolectric's SQLite and the app's ELF code all reach it; `realpath` of a device path answers a device path (also
  in its buffer when it fails), and so does `getcwd` inside it, so `getCanonicalPath` shows nothing of the host. A
  device path is folded lexically first (`..` included: `/storage/emulated/0/..` is `/storage/emulated`, as the
  device resolves it), and the rest of `/storage` (`/storage`, `/storage/emulated`, `/storage/self`) is a skeleton of
  empty folders in the scratch folder (`STATE/tmp/PID/device-root`), so the parents exist and `toRealPath` and
  `getFileStore`, which walk them, work. Java names the folders once the slot is taken (`DevicePaths.map`) and checks
  that a marker written to the slot's folder is found through `/storage/emulated/0`; without the library in the
  process (an old standby, `-Dapksim.devicePaths=false`) the app is told the host folder, as before, and stderr says
  `[apksim] device paths off: REASON`. `APKSIM_DEVICE_PATHS=0` does the same without the line, and launches cold (a
  standby's JVM has the library from its start; the standby that launch spawns does not inherit the variable). On
  Linux the launcher puts the library in `LD_PRELOAD` once, whatever an inherited value holds. apksim's own code
  (adb's `/sdcard`, a tab's pushes, seeds) reaches it either way. Not mapped: a relative path that climbs out after a
  `chdir` into external storage, a symlink's target read back (an absolute device target is written as the host
  path, which a moved slot leaves dangling), a descriptor's path (`fcntl F_GETPATH`; `/proc/self/fd` on Linux), the entries
  `fts_read` walks, child processes (`ProcessBuilder.directory` in external storage fails), and test runs (they keep
  Robolectric's temp folders). `getExternalFilesDir(null)` is Robolectric's `.../Android/data/PKG` (a device adds
  `/files`), before and after. `apksim://slot`'s "paths:" and "fileops:" lines (mkdir, write, rename, list, copy,
  canonical and real paths, the parent and `..`, a SQLite database, delete in external storage), `scripts/slot-check.sh`
  (also with `APKSIM_DEVICE_PATHS=0`).
- The system's fonts, the same library (`DevicePaths.fonts`): `/system/fonts` and `/system/etc/fonts.xml` are the runtime's `fonts` folder, for reading (EROFS to a change), from the
  first native library an app loads (`ElfLoader`), so an app without one is as before. Skia's font manager in a Flutter engine reads the list and
  each file by path, and drew no text without them. Not done: other names under `/system`, but for `/system/bin/app_process64` ("/proc" below). `libcfixture.c` `deviceFiles`.
- The system's certificate authorities, the same library (`DevicePaths.cacerts`, `ca_path`): `/apex/com.android.conscrypt/cacerts` and
  `/system/etc/security/cacerts` have a PEM file per root, named by its subject's old hash (`openssl x509 -subject_hash_old`), where TLS code of an
  app's own looks: dart:io's in every Flutter app ("Failed to find root cert cache" for each HTTPS request before), curl's, Go's. They are the roots the
  JVM trusts, as for Java's TLS here, and `--network-trust`'s certificates. Made at the first call on either path, so a launch that never looks pays nothing, and kept
  in the APK's cache folder (`cacerts-1-SIZE-TIME` of the JVM's list), or in the scratch folder with `--network-trust` or where the cache cannot be written.
  On a Mac they are for reading, as a device's (EROFS to a change), so that what an app tries there does not stay for later launches.
  `CaFolderTest`; `flutter-check.py` `https_untrusted` and `https`, against a local server with a throwaway CA. Not done: the KeyStore type `AndroidCAStore`; in the Linux image an app can change the folder; not run on Linux.
- `/proc`, the same library (`DevicePaths.processStarts`, "/proc" in `native/devicepaths.c`; issue 1057): the files an app reads about its own process, at
  `/proc/self/...` and `/proc/PID/...`, for the JDK's file calls (RandomAccessFile, FileReader, `File.exists`, `Files`) and native code's.
  A Mac has no /proc, so a startup-metrics library that reads its start from `/proc/self/stat` in Application.onCreate got
  FileNotFoundException, and an app that does not catch it died there; in the Linux image the file was the JVM's (named `java`, the host's uid, a start counted from the host's boot).
  - On a Mac: `stat`, `status`, `comm`, `statm`, `cmdline`, `limits` and `io`, the folders `task` and `fd` (below), `/proc/meminfo` (what `getMemoryInfo` says, as at the process's start) and `/proc/cpuinfo`.
    Each open for reading gets a fresh text (CPU times, threads and memory are the process's now) in an unlinked file of the scratch folder; `stat`, `access`
    and `opendir` see a folder of empty files (`STATE/tmp/PID/device-proc`), as a device's /proc says 0 bytes.
  - `/proc/self/exe` (issue 1135) says `/system/bin/app_process64`, as every app process's does on a device, where an app may read and run that file (AOSP's
    sepolicy, `app.te`: `allow appdomain zygote_exec:file rx_file_perms`) and a read-only `/system` refuses a change (EROFS). The Dart VM reads the link as it starts (without one it
    copied -1 bytes, and every Flutter app died). Swift's Foundation makes `Bundle.main` of the folder the link names and traps when that is none (`_CFBundleCreate`), so on the Mac
    `/system/bin` is there too, with one file in it: 64 bytes, the header of an arm64 program that has nothing in it. Opening, `stat` and `realpath` of the link reach it.
    The link in the folder behind /proc is a relative one, and `readlink` is where it gets the device's name (`exe_readlink`): macOS's `realpath` calls the replaced `readlink` too, with the host's
    path, and has to get the link itself. In the Linux image the link is the kernel's, to the JVM's `java`, which exists and can be read (what Foundation needs), and there is no `/system/bin`.
    A change is refused by a relative name too, from a descriptor of the folder (`openat`) or from the working folder, there and in `/proc`, the processors' folder, the fonts' and the certificate authorities' (`proc_refuses_at`), but for a descriptor's name in `/proc/self/fd`, which is opened as its path from the root is (`descriptor_name`): before, only a path from the root was
    looked at, and a file made that way landed in the folder behind it.
    `libcfixture.c` `deviceFiles`, `ProcFilesTest.exeLeadsToAppProcess`, `aLinkToAProgramSaysWhatItWasGiven`. A link an app makes to a program keeps the target it was given (`map_target`), so on the Mac it leads nowhere, as it did before the folder was there. Not done: other programs of a device (`/system/bin/sh`), and starting this one; no app with Swift's Foundation was run.
  - `limits` (issue 1095) is Linux's table with the numbers native code's `getrlimit` gives (`bionic_sys.c`), so the six macOS has no such limit for are "unlimited".
    `io` has the bytes macOS counted to and from the disk (`proc_pid_rusage`); it does not count calls or the bytes they moved, so `rchar`, `wchar`, `syscr` and `syscw` are 0.
  - `task` (issue 1095; "Threads" in `devicepaths.c`) has a folder for each thread of the process, the JVM's and apksim's own among them, with `stat`,
    `status` and `comm`. Its name is the id `Process.myTid`, `Os.gettid` and native code's `gettid` give (`apksim_thread_id`): macOS's own, but the process's for the
    Android main thread, as on a device (`myTid() == myPid()`). Before, `myTid` was the number Java gave the thread, `Os.gettid` 0, and native code had a third. In the Linux image they are the kernel's ids now,
    the main thread's too, which there is not the process's first. Robolectric keeps thread priorities by id, so `ShadowSimProcess` hands it these; logcat's lines have them too. A thread's name is the one
    Java or native code (`pthread_setname_np`, `prctl(PR_SET_NAME)`, which did nothing) gave it, cut to 15 characters as ART does it, or the process's; its faults, and its start but for the main thread's, are 0.
    macOS lets a thread name only itself, so a name native code gives another thread is kept in the library (`apksim_name_thread`), where `pthread_getname_np` and `prctl(PR_GET_NAME)` find it too,
    until the thread names itself, in native code or with Java's `Thread.setName` (seen by the name macOS has for it having changed since, so not when Java gives it that same name again). A name Java gives a thread other than its own, or the main thread, is Java's only: HotSpot names just the calling thread, and the main thread's name here is the process's.
    `/proc/TID` is found as Linux finds it, though not listed: the process's folder, with the thread's id, name and state in its `stat`, `status` and `comm` (and, unlike `task/TID/stat`, the process's CPU times).
    `/proc/thread-self` is not there.
  - `fd` (issue 1095; "Open files"): `/proc/self/fd/N`, which an app hands a library that takes a file name, leads to what descriptor N has open: `readlink`, `stat`, `lstat`,
    `realpath` and opening it (again, from its start; a deleted file and a pipe are the same open file as before, a socket ENXIO), read or write as the file or the
    descriptor allows. The path is the one the app knows: its data folder's (not the slot's behind it), `/storage/emulated/0/...`, its APK's; `pipe:[N]`, `socket:[N]`, ` (deleted)` as Linux says them. A file that is none of the
    app's (the JVM's jars, a log, the slot's `.lock`, any other file of the Mac's) can be opened by its number, as the app could through the descriptor, but `readlink` is EACCES: its path is the host's.
    The folder's listing has only files in the app's data, `/sdcard`, Robolectric's temp folder and, but for `apksim-...`, those right in `java.io.tmpdir`: leak monitors count and close what
    they find there, and this process holds apksim's files and sockets too. Pipes, sockets and devices cannot be told from apksim's, so they are left out, and so is the listing's own descriptor. Looking leaves nothing open. apksim's own use of
    the kernel's folder asks `HostOs`, not whether it exists (`RemoteFds.pathOf`).
  - Both folders are links and folders in `device-proc`, brought up to date when they are listed (`proc_look`: `opendir`, `scandir`, an open of the folder, `glob` and the walks); only what changed is written. On a busy Mac, one run:
    0.4 ms for the first listing of 5 files, then 0.1; 0.8 ms for the first of 24 threads, then 0.1. A path relative to the folder's descriptor (`readlinkat(dirfd, "7")`) sees them as they were at the last listing.
  - The library knows the app's folders from just before its first code (`DevicePaths.foldersAreMade`): Robolectric's temp folder, which holds the data folder, and `java.io.tmpdir`. Its APKs
    are named only once the Application is attached; until then reading the link of one by its number is EACCES.
  - `Os.readlink` answered null for any path (no shadow): it reads links now (`LocalSockets.ShadowSimLinux`). `Os.stat`, `Os.lstat` and `Os.fstat` say what
    native code's do, there and elsewhere (`OsFiles`, robolectric-overrides.md; until issue 1170 only in `/proc`).
  - On Linux the kernel's `stat`, `status` and `comm`, with the app's name, uid and start put in, and only for the JDK's opens: native code and the
    JVM (`ProcessHandle` uses `fopen`) go on reading the kernel's.
  - Field 22 of `stat`, the start, is in ticks of 1/100 s (`Os.sysconf(_SC_CLK_TCK)`, which answered -1, as the page size and the processor
    counts did: `LocalSockets.ShadowSimOs`) on the clock the reader has: `Process.getStartElapsedRealtime` for Java, whose SystemClock starts with the
    instance, and the host's monotonic clock for native code. The library tells them apart by who called `open` (`from_java`).
  - The process is named at the top of `setUpApplicationState` (`ShadowSimProcess.starting`, from the manifest's package and `android:process`), before the
    Application class and the AppComponentFactory run any code: an app that read `/proc/self/stat` in a companion object got none when it was named at
    `callAttach`, which now only corrects it (`processIs`). In a test run the runner's probe has named it before, so only `slot-check.sh` sees a fault there.
  - Nothing can be changed there on a Mac (`proc_refuses`: EACCES to a write, create, delete, rename or chmod; `canWrite` is false). The folder behind it is
    an ordinary one, where all of these worked. `Files.copy` of a served file copies its text (`clonefile` answers ENOTSUP; it would clone the empty file).
  - `Os.sysconf` also answers `_SC_PHYS_PAGES` and `_SC_AVPHYS_PAGES`, from the memory `getMemoryInfo` tells of. Native code's `sysconf` still tells of the host's memory (bionic.c).
  - The name in brackets is the last 15 characters of the process name, as the runtime sets it.
  - Not there on a Mac (ENOENT, as before): `/proc/stat`, `uptime`, `loadavg` and `version`, which SELinux refuses an app on a device (there: EACCES;
    in the Linux image the host's can be read), the folders of other processes, which a device hides from an app too (its /proc is mounted with `hidepid=2`; it would show the app's own second process), and, though a device has them, `maps` and `smaps`. Native
    hooking libraries take a library's load address and file offsets from `maps` and patch its code by them, and no true listing says here what they rely on: a loaded library is a copy in the
    loader's own memory, whose code was rewritten as it loaded and whose data may have moved (native.md; `dl_iterate_phdr` tells of that), and macOS refuses to make its code writable. `dl_iterate_phdr` answers for the loaded libraries. The same goes for every other name (but native code's `/proc/self/auxv`, which bionic.c answers), `cgroup`, `oom_score_adj` and `/proc/sys/kernel/random/boot_id` among them (whether an app may read those on a device was not checked). Fields nothing here knows are 0. With `APKSIM_DEVICE_PATHS=0` only `cmdline` is served (`SysFiles`).
  - The processors' files (Mac only; Linux has its own): `/sys/devices/system/cpu` goes the same way as `/proc` (`kernels` in `devicepaths.c`; issue 1045; why,
    native.md), from the same moment and with the same refusals. `possible`, `present`, `online`, `offline`, `kernel_max` and `cpuN/topology/` (one package,
    no hyperthreads) hold their text, as it never changes: they are written in `device-proc/sys` at the first look at one of them, so a launch that reads
    none pays nothing, and written again by a cold restart's JVM, which has the last one's PID and folder (`restart-check.py`). `online` lists the processors of
    `/proc/cpuinfo`, which are `Runtime.availableProcessors()`; `possible` and `present` list `sysconf`'s, which `sched_getcpu` stays below. They are the same
    but under `-XX:ActiveProcessorCount`: then the files call the rest offline, while native code's `sysconf` still counts all as online. A `--sysfs` value for
    one of these paths wins in Java code. The features in `/proc/cpuinfo` are those of `/proc/self/auxv` (`bionic.c` `open_auxv`): keep them the same.
    Not there: `cpufreq` (Apple Silicon gives no such numbers), caches, `cpuidle`, the folders above `cpu`, and all of it with `APKSIM_DEVICE_PATHS=0`.
    A path relative to a folder's descriptor (`unlinkat` after `opendir`) is not refused, here and in `/proc`: it changes the instance's own copy.
  - Checked by `ProcFilesTest`, `NativeLoaderTest#aLibraryReadsItsOwnProcessInProc` and `#aLibraryReadsItsLimitsOpenFilesAndThreadsInProc` (`hostfixture.c` `proc`, `procLists`) and the "proc:" and "open files:" lines of `apksim://slot`
    (`slot-check.sh`: a running instance's static initializer and `attachBaseContext`; `restart-check.py`: after a restart in place); on a Mac in CI by `native-loader-check.sh` (`mac-native`). Not compared with a device.
- `MediaStoreProvider`: MediaStore, the content provider `media`, over the files of `/sdcard` (in a test run,
  Robolectric's temp folder for it). Robolectric puts its `FakeMediaProvider` there (`robolectric.installFakeMediaProvider`,
  which `SimRunner` now turns off): random file names, a video refused in Downloads, no IS_PENDING, sizes or owners, so
  no app could publish anything. `InstallState` registers ours at each test's setup and before a running instance's
  Application.onCreate; it opens nothing until it is used. The table is SQLite, `media.db` in `<slot>.device/` (a saved
  picture is still listed at the next launch; `--fresh` and `erase` clear it with the slot) or in memory in a test run.
  Its columns are the `@Column` constants of the framework's own `MediaStore` classes; a slot an older apksim wrote gets
  those it lacks.
  - Volumes `external` and `external_primary` (`internal` is empty), `images/media`, `video/media`, `audio/media`,
    `downloads`, `file` and their items. Kept as on a device with a targetSdk of 30 or more: the folders and types each
    collection takes (its exception texts too), RELATIVE_PATH and DATA as places, defaults for what is left out,
    an extension made to agree with the type, `name (1).ext`; a pending or trashed file under `.pending-SECOND-name`/
    `.trashed-...` and out of every listing unless asked for (`QUERY_ARG_MATCH_PENDING`, `setIncludePending`, an item's
    own Uri); read-only columns ignored; a strict projection, and a strict grammar for selections and sort orders (a
    `LIMIT` in one throws); query Bundles (SQL and column sorts, limit, offset) and `?limit=`; GENERATION_ADDED/MODIFIED.
  - Who sees what: an app its own rows; others' images, videos and sounds with `READ_MEDIA_*` (`READ_EXTERNAL_STORAGE`
    below a targetSdk of 33); everything with all-files access. Writing to another's throws RecoverableSecurityException
    where the app may read it, SecurityException else. Others' means put there from outside the app (`adb push`,
    `--sdcard-file`, a file pushed from a shared tab: `markPushed`, an extended attribute, so a file system without those makes it the app's).
  - The files are the truth (`sync`): each answer first walks `/sdcard` (not `Android/`), adds what the app wrote with
    `File` or adb pushed, reads again what changed and drops what is gone. A device's scanner does that on its own a moment
    later, so here a row is never late. A file behind a dot or a `.nomedia` is a row of no media type.
    Size and dates always; WIDTH, HEIGHT, DURATION, ORIENTATION, BITRATE, tags from the file (`MediaFacts`, `BitmapFactory`
    bounds, EXIF) once it is not pending. A file that does not parse is listed without them: `Mp4` believes no count or
    length the file has no bytes for, and stops at 4 million samples, as one broken video would otherwise fail every query.
  - Names are compared without case, as on shared storage, also on a Linux host, whose file system has `A.txt` beside
    `a.txt`: `photo.txt` after `Photo.txt` is `photo (1).txt`, `download/` is the `Download` there is (RELATIVE_PATH
    keeps the app's spelling), and of two such files written by path one is listed. Checked on a Mac by pointing
    `java.io.tmpdir` at a case-sensitive disk image.
  - `openFile` opens the file itself, so everything that plays a file plays the item. On the writer's close the row is read
    again and observers told, on the main thread; `insert`, `update`, `delete` tell them before they return, under
    both volumes' names and every collection that lists the item. `loadThumbnail` gives a JPEG of a picture or a video's
    first frame; `Images.Media.getBitmap` (`ShadowSimImagesMedia`: Robolectric's made up a 100x100 picture) and the old
    `Thumbnails.getThumbnail` go the same way. `MediaStore.scanFile` and `MediaScannerConnection` (`ShadowSimMediaScannerConnection`; Robolectric's
    never called the listener) answer with the item's Uri; `getVersion`, `getGeneration`.
  - A stream a test registered (`ShadowContentResolver.registerInputStream`, `registerOutputStream`) still wins, as it
    does over any provider.
  - Not done: rows for folders; albums, artists, genres, playlists and thumbnails as collections (empty); the
    confirmation dialogs (`createWriteRequest`, `createDeleteRequest`...: UnsupportedOperationException); the photo picker's and
    cloud calls; `getDocumentUri`; location redaction; pending files cleared a week later; SD cards.
  - In a test run too the storage is mounted and emulated (`SlotDevice.mount`, at each test's setup), its public folders
    are inside `getExternalStorageDirectory`, and it is StorageManager's one volume and `external_primary` of
    `getExternalVolumeNames` (`ShadowSimEnvironment`, `ShadowSimStorageManager`). A state or folder a test sets in
    `ShadowEnvironment` wins, and volumes it adds to `ShadowStorageManager` replace this one. /sdcard is the framework's first external
    folder there too (`getObbDirs`, `getExternalMediaDirs`, `isExternalStorageManager`), with a folder a test adds after it.
  - `ShadowSimStorageManager` also answers `getUuidForPath`, `getCacheQuotaBytes` (64 MiB, not enforced) and
    `getCacheSizeBytes` (the real size of the app's cache) and `getAllocatableBytes` (what `StatFs` says is available, less
    the 5%, at most 500 MB, the system keeps).
  - There is no index kept up behind the app's back: each call compares the rows with the files. With 3,000 pictures
    (M-series Mac) the first query after they arrive reads them all in 1.1 s, and each later one takes about 27 ms.
  - What tells a pushed file from the app's own is the extended attribute `user.apksim.pushed`, which the app's own calls do not show or remove (robolectric-overrides.md). A file system without user attributes
    keeps none: the file is then listed without READ_MEDIA_*, and the log says so once.
  - `MediaStoreTest` in the suite states a device's behaviour; `scripts/slot-check.sh` has the download that outlives its
    process, `adb pull` of it and a pushed file the app may not see (`apksim://slot`'s "media:" line).
- `SysFiles`: hardware state files under `/sys` an app reads itself (a camera privacy cover's `cam_privacy_state`;
  issue 376). `--sysfs /sys/PATH=VALUE` (repeatable, `-Dapksim.sysfs.N`, warm launches too) and the `sysfs` command
  (`sysfs`, `sysfs PATH`, `sysfs PATH VALUE...`, `sysfs clear PATH|all`; chain `key CAMERA` for the app to re-read) back a path with a file in the
  process's scratch folder (value plus a newline). The translator sends the path String of `new File(String)`,
  `new FileInputStream(String)` and `new FileReader(String)` through `SysFiles.map`, so File.exists, FileReader and
  `File.toPath()` reads see it; `Paths.get`/`Path.of` and `File(parent, child)` are not mapped. Only `/sys/` paths (at most 32 entries); a page may carry `--sysfs` (8 seeds, values to 128 characters) and send `sysfs /sys/PATH VALUE` and `sysfs clear /sys/PATH` (`SysFiles.validPath`: 1-16 plain segments, no `.`/`..`; a tab's runs of spaces in a value become one); the app sees the backing file's path from `File.getPath`. Seeded just before Application.onCreate, so the constructor and attachBaseContext read nothing. The translator's output for every class calling those three constructors changed on purpose.
  Running instances only (seeded in `Host` after `SlotDevice.take`). The test app's `apksim://slot` shows
  `/sys/devices/apksim-test/state` ("sysfs: 1") with a Reread button.

## System state an app reads
Values every device has and Robolectric leaves at zero, null or an exception, found by the device-difference probe (docs/conformance.md).
Each is a lazy shadow (`SimRunner.BASE_SHADOWS`) that works the answer out in the call, so a launch pays nothing for one nobody asks; what a test sets
through Robolectric's shadow, or the app through the framework, wins. In test runs and running instances alike. `DeviceStateTest` and `AppTaskTest` state
it; both also pass on an API 37 emulator (but for the shadow-only tests, skipped there).
- `ShadowSimStatFs`: the host's disk, with the JDK's own calls, so a full Mac is a full device. A path of a device that the host lacks (`/data`,
  `/system`...) has the figures of the app's data folder; another that does not exist throws IllegalArgumentException, as `statvfs` failing does on a
  device (Robolectric: zeros). `getBlockCount()` and the other int getters stop at `Integer.MAX_VALUE` (8 TB). A beamed app sees a 128 GB device, half of
  it free, always: a web site's APK must not learn the size of the visitor's disk nor follow its free space (`Os.statvfs` and `Os.fstatvfs` say the same; only in part: `java.io.File`'s getTotalSpace and getFreeSpace, and native `statvfs`, still show the host's).
  Not done: `StorageStatsManager`.
- `ShadowSimActivityManager`: `getMemoryInfo` is a phone sold with 8 GB (7,600 MB in total, about 4,600 less this process' Java heap available, threshold
  216 MB, never `lowMemory`), on every `--device`, not the host's memory: an app on a 64 GB Mac would size its caches for it. The
  `memory` command sends trim callbacks and does not change these figures. `getDeviceConfigurationInfo`: touch screen, keyboard and navigation from
  the system's Configuration (`Device.configuration`; a TV's follow), GLES 3.0, the newest a context here has (`ShadowSimGLES30`; nothing of GLES loads for the question).
- `AppTasks`: the app's one task, whose id `Activity.getTaskId()`, `getAppTasks()` and `dumpsys activity` give (`Host` keeps one stack). Its info is read from
  the activities alive at the call, the one whose onCreate is running included (`appTasks[0].setExcludeFromRecents(true)` is called there).
  `AppTask.finishAndRemoveTask` takes the task out of `getAppTasks()` in the call and finishes the activities it had then on the main thread
  after the call returns, without the app's own `finish()`, as the system does: a running instance then exits, and its exit line names the caller.
  Ids, as an API 36 emulator gives them: an activity asked for while no other is alive starts a new task with a new id (1, then one more
  each time), whether the last one was removed (`finishAndRemoveTask`, either kind) or only finished (`finish()`, `ActivityScenario.close()`):
  the emulator gave each `ActivityScenario.launch` after a close a new id too, and never gives one twice, so an app that warns once per task
  warns again. Which task a start goes to is settled when the app asks for it (`AppTasks.requested`, from `execStartActivity`), as in the
  system's call, not when apksim makes the activity: after `startActivity(next); finish()` the caller is finishing by then, and `next` got a new id.
  As AOSP 16's `ActivityStarter` does it: the task with an activity that is not finishing; else, without `NEW_TASK`, the finishing caller's own
  (`finish(); startActivity(next)`); else a new one. Once `finishAndRemoveTask`, either kind, has left no activity, it is a new one: with `NEW_TASK` that is
  AOSP's rule, without it not compared with a device. A start asked for before the removal and made after it gets a new id too, where a device removes that activity with the task. A finishing caller's start of a `singleTask` activity, which the system treats as `NEW_TASK`, stays in the
  caller's task here. `StartActivityTest` has the hand-offs (`--start-activities`). One started while another is alive joins its task, so `FLAG_ACTIVITY_MULTIPLE_TASK`, `NEW_DOCUMENT` and `documentLaunchMode` get a
  new id only when no task is left; over a live activity they share its id, where a device makes a second task (one task, one stack: two would
  need a stack per task). An activity keeps its task's id while it finishes (an AppTask handle for a removed task then throws, "Unable to find task
  ID n"), -1 once destroyed; a recreated one keeps it (the same `ActivityController`, `ShadowSimActivity.attachController`), and so do those the
  `process-death` command rebuilds (`AppTasks.rebuild`), as the system keeps a task through its process's death. A running instance's
  first task is 1, cold or warm (the activity of a standby's warm-up had it too, so `StandbyWarmup` ends with `AppTasks.reset`; until then a warm
  launch began at 2), also after an MCP process death in a new JVM, and stays 1 while an activity is left (a hand-off
  included); the `restart` command, which drops the stack first, and a start after the last one finished, by the rules above, give the next id. The ids of launches, removals and `recreate()` were checked with `AppTaskTest` on the emulator and here.
  `moveToFront` comes back from `home` (not from `lock`; not under `apksim os`, where the shell
  says who is in front: one stderr line). `addAppTask` answers -1. Not done: there is no Recents screen, so an app whose last activity has finished has no
  task, where a device keeps the entry until it is removed; none in Application.onCreate before the first activity; `moveTaskTo` and
  `requestWindowingLayer` never call back; `getRunningTasks` and `getRecentTasks` are still empty; `Activity.finishAndRemoveTask` finishes
  only the caller (a device takes the rest of its task too; in a test run it is destroyed as finish() does, `FinishLifecycleTest`), and `isTaskRoot` is Robolectric's (true).
- `ShadowSimBatteryManager`: the properties come from the sticky ACTION_BATTERY_CHANGED (`SystemBroadcasts.battery`: full, discharging, as before; now with its
  icon, cycle count and charging status), so the two agree, also after a sticky broadcast a test sends. 4,000 mAh when full; the current is negative while
  discharging. The energy counter stays `Long.MIN_VALUE`, as on the emulator.
- `ShadowSimUiModeManager`: the mode type and night mode of the system's Configuration, so `--device tv` and `appearance dark` are seen; not the caller's
  resources, whose night mode AppCompat overrides. After `setNightMode` the app's own value stays until the next `appearance`, and no configuration follows from it (as
  before). Providers and Application.onCreate run before the launch's qualifiers and `--appearance` reach the Configuration: there
  both it and `getDeviceConfigurationInfo` read what the launch asks for (`Device.configuration`), while `Resources` still has Robolectric's light phone.
- `PackageManager.getProperty` and `queryApplicationProperty`/`Activity`/`Provider`/`Receiver`/`Service` (`ManifestProperties`): the app's `<property>`
  elements (API 31), which Robolectric answers `NameNotFoundException: unsupported` and its `PackageParser` drops. Read from the APK's
  `AndroidManifest.xml` through its own `AssetManager` when an app first asks, so a launch that never asks pays nothing; typed as
  `ParsingPackageUtils.parseMetaData` types them. As in the system's `PackageProperty`, a component's and its application's do not
  answer for each other. Not done: a query sees the app's own package only.
- `getInstallSourceInfo` (`ShadowSimPackageManager`): as after `adb install`: initiated by `com.android.shell`, no installer, source OTHER; an installer given with
  `setInstallerPackageName` is named. `getInstallerPackageName` is null then, where Robolectric could throw "not installed".
- `getApplicationIcon` (`ShadowSimPackageManager`) is the package's own icon, or the system's default one, unless a test set one. Robolectric had only what was set, and threw
  NameNotFoundException or gave null for the app itself: LocalSend's list of apps ended in a Dart type error. `PackageIconTest`.
- `EmptyServices`: RestrictionsManager (an empty Bundle, no admin), the global search's searchables and LauncherApps' installer sessions (none), and
  TranslationManager, whose every request is refused at once as on a device without a translation service: `getOnDeviceTranslationSettingsActivityIntent` held
  its caller for the framework's 60 s, and a translator's callback never came.
- `ViewConfiguration.hasPermanentMenuKey()` is false (`ShadowSimViewConfiguration`), as on every device with a navigation bar.
