package dev.apksim;

import java.nio.file.Path;
import org.junit.runner.JUnitCore;
import org.junit.runner.Request;
import org.junit.runner.Result;
import org.junit.runner.notification.Failure;

/** Process entry point. Everything Android runs on this one process's threads. */
public final class Main {
  private static volatile java.util.concurrent.CompletableFuture<org.junit.runner.Runner> prebuiltHostRunner;

  private Main() {}

  /** What this launch was started with (the APK), for the launch a restarting app comes back in (Standby.relaunch). */
  static volatile String[] launchArgs;

  public static void main(String[] args) throws Exception {
    ClassCache.JarNote.note();  // before anything else: the jar this process runs, which a build may replace (runtimeHash)
    if (Prepare.requested() && !Boolean.getBoolean("apksim.instrument.log") && !TestWorker.requested()) {
      try {
        Prepare.main(args);
      } catch (Throwable t) {
        t.printStackTrace();
        Standby.haltNow(1);  // (Robolectric's threads may have started: leaving main would not end the process)
      }
      return;
    }
    if (Standby.requested()) {
      args = Standby.await();
    } else {
      Timing.mark("jvm-main");
      // Still single-threaded before initTestEnvironmentAhead(): replace JarLoaders with zero-heap mmapped readers
      // so cold launches never retain ~9 MB of ZipFile$Source CEN tables on the Java heap (disabled during AOT train).
      MappedClassPath.install(true);
      initTestEnvironmentAhead();
    }
    try {
      launch(args);
    } catch (Throwable t) {
      // A launch that fails with an exception ends here, at once, with the JVM's own report and status. Leaving main
      // would not end it from a standby: its warm-up left Robolectric's non-daemon sandbox thread ("SDK 37 Main
      // Thread"), so the JVM, and the launcher's client waiting for its exit code, stayed up for good (a read-only
      // cache folder, traced 2026-12-16).
      try {
        System.err.print("Exception in thread \"main\" ");
        t.printStackTrace();
        Exits.log(1, "the launch failed: " + t);
        String hint = EngineHint.of(t);
        if (hint != null) System.err.println(hint);
      } catch (Throwable ignored) {
        // Ending anyway.
      }
      Standby.haltNow(1);
    }
  }

  /** The launch itself, from a standby's hand-off or a cold JVM's start: it always ends in {@link Standby#halt}. */
  private static void launch(String[] args) throws Exception {
    if (System.getProperty("apksim.replay.secrets") != null) Secrets.readLauncher();
    Watchdog.startTimeout();  // --timeout
    if (Boolean.getBoolean("apksim.profile")) Sampler.start();
    if (System.getProperty("apksim.trace") != null) dev.apksim.trace.PerfettoTracer.startFromProperties(Storage::absolute);
    java.util.Map<String, String> downloadHeaders = takeDownloadHeaders();
    boolean downloadNetrc = Boolean.parseBoolean(System.clearProperty("apksim.downloadNetrc"));
    launchArgs = args;
    String targetArg = args[0];
    Path update = Updates.take();  // the build `adb install` put in place of the launch's, in a restarted instance
    boolean isUrl = update == null && ApkDownloader.isUrl(targetArg);
    java.util.concurrent.CompletableFuture<ApkDownloader.Result> downloadFuture = null;
    if (isUrl) {
      if (BeamSandbox.ON) {
        System.err.println("[apksim] URL launches are not allowed inside the beam sandbox");
        Standby.halt(2);
        return;
      }
      // (Not again for an app's restart of its process: the build it runs is the one it restarted in.)
      boolean freshDl = !Restarts.restarted() && (Boolean.getBoolean("apksim.freshDownload") || Boolean.getBoolean("apksim.fresh"));
      downloadFuture = ApkDownloader.downloadToCacheAsync(targetArg, Path.of(System.getProperty("apksim.cacheRoot")),
          freshDl, downloadHeaders, downloadNetrc);
    }
    // For scripts/corpus-run.py, which stops an app that runs on with a SIGTERM: no exit line, so no gaps line either.
    if (Gaps.atExit()) {
      Runtime.getRuntime().addShutdownHook(new Thread(() -> {
        String gaps = Exits.ending ? null : Gaps.exitLine();
        if (gaps != null) System.err.println(gaps);
      }, "apksim-gaps-at-exit"));
    }
    if (Boolean.getBoolean("apksim.traceExit")) {
      Runtime.getRuntime().addShutdownHook(new Thread(() -> Thread.getAllStackTraces().forEach((t, st) -> {
        for (StackTraceElement f : st) {
          if (f.getClassName().equals("java.lang.Shutdown")) {
            System.err.println("[apksim] exit from thread " + t.getName());
            for (StackTraceElement e : st) System.err.println("    " + e);
            return;
          }
        }
      })));
    }
    dev.apksim.net.TabRelay.load();
    dev.apksim.net.ForwardLink.load();
    dev.apksim.net.Net.configure();  // --network options: before any app code makes a connection
    dev.apksim.rec.Rec.launch();  // --rec: its net and db channels are on before the app's first connection or query
    if (!ProfileRecorder.launch()) {  // --record-profile
      Standby.halt(2);
      return;
    }
    String zone = System.getProperty("apksim.timezone");
    if (zone != null) TimeZones.parse(zone);  // an unknown zone stops the launch here (TimeZones applies it)
    // --skin: its device unless --device names one; an unknown skin stops the launch as a bad --device does.
    if (!Skinning.launch()) {
      Standby.halt(2);
      return;
    }
    // A bad --device stops the launch here, one line and exit 2, before any port is opened or announced.
    Device device;
    try {
      device = Device.current();
    } catch (IllegalArgumentException e) {
      System.err.println("[apksim] --device: " + e.getMessage());
      Standby.halt(2);
      return;
    }
    Path apkCacheRoot = BeamSandbox.ON ? BeamSandbox.apkCacheRoot() : Path.of(System.getProperty("apksim.cacheRoot"));
    // The APK's cache entry (a content key, locks, ~2 ms) while the ports and the window open.
    ApkCache.Taking taking = isUrl ? null : ApkCache.start(apkCacheRoot, update != null ? update : Path.of(targetArg).toAbsolutePath());
    String control = System.getProperty("apksim.control");
    if (control != null) {
      String tokenFile = System.getProperty("apksim.controlTokenFile");
      try {
        // An app that restarted its process keeps its port's number, a picked one too (issue 658): tools holding it
        // connect again. Taken by something else meanwhile, any port, announced as always.
        int kept = control.equals("auto") ? Restarts.controlPort() : 0;
        if (kept > 0) {
          try {
            Control.start(kept, tokenFile);
            System.err.println("[apksim] control port " + kept);
          } catch (java.net.BindException e) {
            kept = 0;
          }
        }
        if (kept == 0) Control.start(control.equals("auto") ? 0 : Integer.parseInt(control), tokenFile);
      } catch (java.io.IOException e) {
        if (tokenFile == null) throw e;
        // No channel without its token. In a warm launch the standby's sandbox may be what keeps the file unread
        // (~/.config, ~/Documents, ~/Desktop): keep it elsewhere, or launch cold (APKSIM_STANDBY=0).
        System.err.println("[apksim] --control-token-file: cannot use " + tokenFile + ": " + e
            + " (the sandbox keeps ~/.config, ~/Documents and ~/Desktop from a warm launch)");
        Standby.halt(2);
        return;
      }
    }
    String adb = System.getProperty("apksim.adb");
    if (adb != null && adb.equals("emulator")) AdbServer.startEmulator();
    else if (adb != null) AdbServer.start(adb.equals("auto") ? 0 : Integer.parseInt(adb));
    String testApk = System.getProperty("apksim.instrument");
    if (testApk != null) EngineHint.silence();  // the other engine runs no tests
    // A test run is headless (tests run on a simulated clock, see Instrument); `--window` only adds a viewer (below).
    if (testApk != null) System.setProperty("apksim.headless", "true");
    System.setProperty("apksim.qualifiers", device.qualifiers());
    String displayName = ApkDownloader.isUrl(targetArg) ? ApkDownloader.fileNameFromUrl(targetArg) : Path.of(targetArg).getFileName().toString();
    System.setProperty("apksim.windowTitle", displayName);
    SimWindow.open(device.widthPx(), device.heightPx(), device.density(),
        displayName + " - " + device.name() + " " + device.widthDp() + "\u00d7" + device.heightDp() + " dp");
    // `--window MODE` with --instrument (issue 881): a window that only shows the test run's screen; the run stays
    // headless (SimWindow.openViewer).
    String testWindow = System.getProperty("apksim.testWindow");
    if (testApk != null && testWindow != null && !Boolean.getBoolean("apksim.instrument.log")
        && !SimWindow.openViewer(device.widthPx(), device.heightPx(), device.density(), displayName + " - tests", testWindow)) {
      System.err.println("[apksim] --window with --instrument: no window here (a Mac's); the tests run headless");
    }
    // From here the launch is what a person waits for (the window, if any, is open: a process has its role by now).
    ThreadQos.ui();
    ThreadQos.jvm();
    if (Skinning.current() != null) SimWindow.setSkin(Skinning.layout(device.widthPx(), device.heightPx(), 0));
    if (!SimWindow.isHeadless()) {
      // Device > Skin: the store is read off the launch's path (a few small files, but nothing a first frame needs).
      Thread menu = new Thread(DeviceControls::fillSkinMenu, "apksim-skin-menu");
      menu.setDaemon(true);
      menu.start();
    }
    Storage.initScratch();
    AppClasses[] classesHolder = new AppClasses[1];
    boolean directOverlap = downloadFuture != null && !downloadFuture.isDone() && !Standby.isAdopted() && testApk == null
        && Boolean.parseBoolean(System.getProperty("apksim.overlapDownload", "true"));
    if (directOverlap) {
      // Zero-reset overlap: boot sandbox + native runtime directly inside Host's runner while the APK downloads,
      // then finish download + APK indexing right before Robolectric parses the manifest.
      var dlFut = downloadFuture;
      SimRunner.deferredApkSetup = () -> {
        try {
          Path apk = awaitDownload(dlFut, displayName);
          ApkCache.Taking t = ApkCache.start(apkCacheRoot, apk);
          classesHolder[0] = prepareApk(apk, t);
          Path cache = Path.of(System.getProperty("apksim.cache"));
          String pkg = System.getProperty("apksim.package");
          return new org.robolectric.manifest.AndroidManifest(cache.resolve("AndroidManifest.xml"), null, null,
              java.util.List.of(), pkg, apk);
        } catch (Exception e) {
          throw new RuntimeException(e);
        }
      };
    } else {
      Path apk;
      if (downloadFuture != null) {
        apk = awaitDownload(downloadFuture, displayName);
        if (apk == null) return;
        taking = ApkCache.start(apkCacheRoot, apk);
      } else {
        apk = update != null ? update : Path.of(targetArg).toAbsolutePath();
      }
      classesHolder[0] = prepareApk(apk, taking);
      if (classesHolder[0] == null) return;
    }
    if (testApk != null) {
      int code = Instrument.run(Path.of(testApk).toAbsolutePath(), classesHolder[0]);
      // -Dapksim.exitMarks=true (instrument.py --exit-marks / --reap-early): where the time between the result and
      // the process ending goes, and the exit status ahead of it, so a caller can count the slot free once the
      // result and the outputs are complete and let the rest (class cache save, scratch removal) finish unwatched.
      boolean marks = Boolean.getBoolean("apksim.exitMarks");
      long tn = System.nanoTime();
      if (marks) {
        dev.apksim.net.Net.flush();  // a recording's last exchanges, before a caller may stop waiting
        System.out.println("APKSIM_EXIT: " + code);
        System.out.flush();
      }
      long t0 = System.nanoTime();
      if (Boolean.getBoolean("apksim.profile")) Sampler.report();  // -Dapksim.profile=true: the whole run's samples
      Uia.report();  // --uia engine: what the UiAutomator engine did
      long t1 = System.nanoTime();
      TestAot.finish(code);
      ClassCache.flush();
      AppClasses.flushDexCache();
      long t2 = System.nanoTime();
      Storage.deleteScratch();
      long t3 = System.nanoTime();
      if (marks) {
        StringBuilder live = new StringBuilder();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
          if (t.isAlive() && !t.isDaemon() && t != Thread.currentThread()) live.append(' ').append(t.getName());
        }
        System.err.printf("[apksim] exit marks: net flush %d ms, profile %d ms, class cache %d ms, scratch %d ms; non-daemon threads:%s%n",
            (t0 - tn) / 1_000_000, (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000, (t3 - t2) / 1_000_000, live.length() == 0 ? " none" : live);
      }
      Standby.halt(code);
    }
    // A device's default uncaught-exception handler (RuntimeInit's): FATAL EXCEPTION in the log, then the process ends.
    Crashes.install();
    org.junit.runner.Runner hostRunner = null;
    java.util.concurrent.CompletableFuture<org.junit.runner.Runner> pre = prebuiltHostRunner;
    prebuiltHostRunner = null;
    if (pre != null) {
      try {
        hostRunner = pre.join();
      } catch (Throwable ignored) {
        // Fall through to build on the main thread so any error reports normally.
      }
      // Robolectric reads the app's manifest while it builds the runner (getChildren). Built ahead, it can get there
      // before AppInfo.load has named the APK (a main thread slowed by load, or waiting on the APK cache's lock while
      // another process sweeps a new state folder): it then keeps the standby warm-up's manifest, with no app at all,
      // and the app ran with Robolectric's default Application, theme and data folder and none of its own resources
      // ("No package ID 7f"). Such a runner is built again now that the APK is known. An overlapped URL launch is not
      // one: its manifest comes later on purpose (deferredApkSetup), and apksim.apk is still unset here.
      if (hostRunner != null && SimRunner.manifestWithoutApk && System.getProperty("apksim.apk") != null) {
        if (!Boolean.getBoolean("apksim.quiet")) {
          System.err.println("[apksim] the runner built ahead read the manifest before the APK was known: built again");
        }
        SimRunner.manifestWithoutApk = false;
        hostRunner = null;
      }
    }
    Result r = hostRunner != null ? new JUnitCore().run(hostRunner) : new JUnitCore().run(Request.aClass(Host.class));
    for (Failure f : r.getFailures()) {
      if (!Crashes.wasLogged(f.getException())) StackTraces.clean(f.getException()).printStackTrace();
    }
    AppClasses classes = classesHolder[0];
    if (classes != null) {
      System.err.printf("[apksim] translated %d classes in %d ms, %d from cache, %d ahead%n", classes.translated,
          classes.translateNanos / 1_000_000, classes.cached(), classes.translatedAhead());
    }
    if (r.getRunCount() == 0) System.err.println("[apksim] the app did not start: runner found nothing to run");
    Exits.log(r.wasSuccessful() ? 0 : 1, "the main loop ended" + (r.wasSuccessful() ? "" : " with an error (above)"));
    ClassCache.flush();
    AppClasses.flushDexCache();
    Storage.deleteScratch();
    Standby.halt(r.wasSuccessful() ? 0 : 1);
  }

  /**
   * The launcher's {@code --header} values: a file of this user's alone (-Dapksim.downloadHeaders), read and deleted at
   * once, and the property cleared. Never -D properties of their own: a JVM's arguments are in `ps` and in
   * RuntimeMXBean, which app code in this process can read.
   */
  private static java.util.Map<String, String> takeDownloadHeaders() {
    java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
    String file = System.clearProperty("apksim.downloadHeaders");
    if (file == null || file.isEmpty()) return out;
    Path f = Path.of(file);
    try {
      for (String raw : java.nio.file.Files.readAllLines(f, java.nio.charset.StandardCharsets.UTF_8)) {
        int colon = raw.indexOf(':');
        if (colon <= 0) continue;
        String name = raw.substring(0, colon).trim();
        String val = raw.substring(colon + 1).trim();
        if (!name.isEmpty() && out.size() < 16) out.put(name, val);
      }
    } catch (java.io.IOException e) {
      System.err.println("[apksim] --header: cannot read the headers the launcher wrote: " + e.getMessage());
    } finally {
      try {
        java.nio.file.Files.deleteIfExists(f);
      } catch (java.io.IOException ignored) {
        // the launch's STATE/tmp is the user's own; a file left there is read by nobody else
      }
    }
    return out;
  }

  private static Path awaitDownload(java.util.concurrent.CompletableFuture<ApkDownloader.Result> future, String displayName) {
    ApkDownloader.Result dl;
    try {
      dl = future.join();
    } catch (java.util.concurrent.CompletionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof java.io.UncheckedIOException uio && uio.getCause() != null) cause = uio.getCause();
      System.err.println("[apksim] download failed: " + (cause != null ? cause.getMessage() : e.getMessage()));
      Storage.deleteScratch();
      Standby.halt(2);
      return null;
    }
    if (dl.connectionsUsed() > 0 && !Boolean.getBoolean("apksim.quiet")) {
      System.err.printf("[apksim] downloaded %s (%.1f MB) in %d ms (%d streams)%n",
          displayName, dl.bytes() / 1048576.0, dl.elapsedMs(), dl.connectionsUsed());
    }
    Timing.mark("download-ready");
    return dl.path();
  }

  /** The APK opened for this process: its cache entry, manifest and classes. Null when it cannot be, after saying why and ending. */
  static AppClasses prepareApk(Path apk, ApkCache.Taking taking) throws Exception {
    // For scripts/ctl.py: an instance from a standby has no APK on its command line.
    java.nio.file.Files.writeString(Path.of(System.getProperty("java.io.tmpdir"), "launch.info"),
        "apk=" + apk + "\ndevice=" + System.getProperty("apksim.device", "phone") + "\nowner=" + SimWindow.owner() + "\n");
    try {
      Path entry;
      try {
        entry = taking.await();
      } catch (java.io.IOException e) {
        if (!Splits.isSet(apk)) throw e;
        throw new AppInfo.LaunchError(e.getMessage());  // an archive or folder that is no app's set of splits
      }
      Timing.detail("apkcache");
      // An archive or a folder of splits runs as its base APK, with the splits beside it (Splits).
      Splits.Apks splits = taking.splits();
      if (splits != null) {
        Splits.publish(splits);
        apk = splits.base();
      }
      AppInfo.load(apk, entry);
    } catch (AppInfo.LaunchError e) {
      System.err.println("[apksim] " + e.getMessage());
      Storage.deleteScratch();
      Standby.halt(2);
      return null;
    }
    Timing.detail("appinfo");
    if (Boolean.parseBoolean(System.getProperty("apksim.initAhead", "true"))) {
      org.robolectric.res.android.CppApkAssets.preload(apk, false);
    }
    AppClasses classes = AppClasses.install(apk);
    Timing.detail("appclasses");
    if (!Boolean.parseBoolean(System.getProperty("apksim.initAhead", "true"))) {
      SimKeyStore.install();  // before the app's code runs: Robolectric has no Android Keystore
    }
    classes.loadAhead();
    Timing.mark("apk-indexed");
    return classes;
  }

  /**
   * Robolectric's AndroidTestEnvironment builds a BouncyCastleProvider in its static initializer, which loads and
   * registers every algorithm class: ~180 ms of a cold launch, on the main thread, interpreted, once the sandbox is
   * made. Nothing in it depends on the sandbox or the APK, so the class is initialized here on a thread of its own,
   * while the APK is indexed and the runner built; the main thread finds it done, or waits only for the rest. A standby
   * did it during its warm-up. -Dapksim.initAhead=false turns it off (A/B), and SimRunner's Conscrypt load with it.
   */
  private static void initTestEnvironmentAhead() {
    if (!Boolean.parseBoolean(System.getProperty("apksim.initAhead", "true"))) return;
    // Preload the framework's 17 MB resources.arsc on its own thread while the JVM initializes Robolectric + natives.
    String deps = System.getProperty("robolectric.dependency.dir");
    if (deps != null) {
      try (var stream = java.nio.file.Files.newDirectoryStream(Path.of(deps), "android-all-instrumented-*.jar")) {
        Path newest = null;
        for (Path jar : stream) {
          if (newest == null || compareJarVersions(jar, newest) > 0) newest = jar;
        }
        if (newest != null) org.robolectric.res.android.CppApkAssets.preload(newest, true);
      } catch (Throwable ignored) {
        // Loaded on demand otherwise.
      }
    }
    // Register AndroidKeyStore synchronously (<0.2 ms) before AndroidTestEnvironment installs LazyBouncyCastle.
    SimKeyStore.install();

    if (System.getProperty("apksim.instrument") == null) {
      java.util.concurrent.CompletableFuture<org.junit.runner.Runner> rf = new java.util.concurrent.CompletableFuture<>();
      prebuiltHostRunner = rf;
      SimRunner.manifestWithoutApk = false;
      Thread rt = new Thread(() -> {
        try {
          rf.complete(Request.aClass(Host.class).getRunner());
        } catch (Throwable e) {
          rf.completeExceptionally(e);
        }
      }, "apksim-init-runner");
      rt.setDaemon(true);
      rt.start();
    } else {
      Thread rt = new Thread(() -> {
        try {
          Class.forName("dev.apksim.SimRunner", true, ClassLoader.getSystemClassLoader());
        } catch (Throwable ignored) {}
      }, "apksim-init-runner");
      rt.setDaemon(true);
      rt.start();
    }

    Thread meta = new Thread(() -> {
      try {
        CompatTable.preload();
        Gaps.preload();
        InstallState.frameworkProtection();
      } catch (Throwable ignored) {}
    }, "apksim-init-meta");
    meta.setDaemon(true);
    meta.start();
  }

  private static int compareJarVersions(Path a, Path b) {
    String sa = a.getFileName().toString(), sb = b.getFileName().toString();
    int i = 0, j = 0;
    while (i < sa.length() && j < sb.length()) {
      char ca = sa.charAt(i), cb = sb.charAt(j);
      if (Character.isDigit(ca) && Character.isDigit(cb)) {
        int i0 = i, j0 = j;
        while (i < sa.length() && Character.isDigit(sa.charAt(i))) i++;
        while (j < sb.length() && Character.isDigit(sb.charAt(j))) j++;
        int c = Long.compare(Long.parseLong(sa.substring(i0, i)), Long.parseLong(sb.substring(j0, j)));
        if (c != 0) return c;
      } else {
        if (ca != cb) return Character.compare(ca, cb);
        i++;
        j++;
      }
    }
    return Integer.compare(sa.length(), sb.length());
  }
}
