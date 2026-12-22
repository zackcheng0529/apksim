package dev.apksim;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.runner.JUnitCore;
import org.junit.runner.Request;
import org.junit.runner.Result;
import org.junit.runner.notification.Failure;

/**
 * A pre-booted instance, as Android's zygote is a pre-booted app process. Started in the background by the launcher
 * ({@code apksim --standby SOCKET}), it boots the JVM and the framework (Robolectric's sandbox, the native runtime, a
 * throwaway application: {@link StandbyWarmup}), then waits on a Unix socket. The next launch from the same folder
 * hands it the APK and its own stdin, stdout and stderr (native/apksim-client.c), and this process becomes that
 * instance, minus the half of a cold start that does not depend on the APK. No app code runs before the launch.
 *
 * <p>Each instance starts the next standby once its first frame is up ({@link #spawnNext}), unless its launcher
 * refills standbys itself ({@code -Dapksim.standbyRefill=false}: apksim serve, from {@code APKSIM_STANDBY_REFILL=0},
 * which starts none while its sessions are at {@code --max}). With a pool
 * ({@code APKSIM_STANDBYS}, {@code -Dapksim.standbys}), each standby that is ready starts the next empty slot's.
 * A standby quits when apksim.jar changes (it would run the old build), after {@code -Dapksim.standbyIdle} seconds
 * unused, after 10 minutes unused while memory is tight ({@link #tightRule}), and at once under memory pressure.
 */
final class Standby {
  private static boolean adopted;
  /** Set before the client is told the exit code: its hanging up is then expected, not an interrupted launch. */
  private static volatile boolean exiting;
  private static boolean spawned;

  private Standby() {}

  static boolean requested() {
    return System.getProperty("apksim.standby") != null;
  }

  /** True when this process is a pre-booted standby handling a warm launch. */
  static boolean isAdopted() {
    return adopted;
  }

  /**
   * {percent, ms}: a standby unused for ms quits while less than percent of the machine's memory is left
   * (Footprint.availablePercent), well before macOS's pressure warning, which ends it at once. 25% and 10 minutes;
   * {@code APKSIM_STANDBY_TIGHT=PERCENT,SECONDS} (the environment: a standby boots before any launch's options exist)
   * for checks, {@code 0,0} off.
   */
  static long[] tightRule() {
    long[] rule = {25, 600_000};
    String env = System.getenv("APKSIM_STANDBY_TIGHT");
    if (env != null) {
      try {
        String[] p = env.split(",");
        rule = new long[] {Long.parseLong(p[0].strip()), Long.parseLong(p[1].strip()) * 1000};
      } catch (RuntimeException e) {
        System.err.println("[apksim] standby: APKSIM_STANDBY_TIGHT=" + env + " is not PERCENT,SECONDS; using 25,600");
      }
    }
    return rule;
  }

  /** Boots, waits for a launch, and returns its arguments for {@link Main} (the APK). */
  static String[] await() throws Exception {
    String sock = System.getProperty("apksim.standby");
    Path pidFile = Path.of(sock + ".pid");
    long jar = jarStamp();
    // The standby's own log counts from its process start.
    Timing.restart(ProcessHandle.current().info().startInstant().map(java.time.Instant::toEpochMilli).orElse(System.currentTimeMillis()));
    Timing.mark("standby-boot");
    // Not into memory already short, before the warm-up allocates (a container could go over its limit and have a
    // running instance killed): whoever started it (an instance, a pool, apksim serve) checks too, this is the last word.
    // Linux only: a Mac's pressure is the whole machine's, and there a standby boots and quits at its first check while
    // waiting (2 s), as before; one declining at boot gave a Mac at the warning level, often a busy one, no warm launch
    // at all (startup-gate.py on such a Mac never got a standby).
    if (!HostOs.MAC && Footprint.memoryShort()) {
      System.err.println("[apksim] standby: the system is short of memory, not booting");
      quit(pidFile, null);
    }
    Result r = new JUnitCore().run(Request.aClass(StandbyWarmup.class));
    for (Failure f : r.getFailures()) f.getException().printStackTrace();
    if (!r.wasSuccessful() || r.getRunCount() == 0) {
      System.err.println("[apksim] standby: warm-up failed, quitting");
      quit(pidFile, sock);
    }
    awaitCompilerIdle();
    // Launch work that needs no APK: sweeping dead instances' scratch.
    // SimWindow.preload() is deferred to SimWindow.open() so headless launches and waiting standbys do not map AppKit/Metal.
    Storage.initScratch();
    // Pre-initialize HeapTrim (ManagementFactory's ServiceLoader walks the class path) and libstandby + Footprint
    // BEFORE closing the class path's JarFiles so nothing reopens them right after.
    HeapTrim.available();
    Footprint.memoryShort();
    Footprint.availablePercent();
    System.load(HostOs.runtimeLib("libstandby").toString());
    // Replace class-path JarLoaders with zero-heap mapped ZIP readers (android-all-flat.jar alone is ~7.4 MB of
    // ZipFile$Source CEN/entries), closing the already-opened JarFiles while single-threaded before listening.
    MappedClassPath.install(true);
    org.robolectric.res.android.ZipArchiveHandle.trimIdle();
    org.robolectric.internal.bytecode.ShadowWrangler.trimIdle();
    org.robolectric.res.android.CppAssetManager2.trimIdle();
    // First GC queues Cleaners (HardwareRenderer's native proxy) and Finalizers (ResStringPool) and advances the
    // SoftReference clock; runFinalization drains them; the second GC clears dead SoftReferences and trims pages.
    System.gc();
    System.runFinalization();
    Thread.sleep(20);
    HeapTrim.trim(true);
    // Another standby claimed the slot while this one booted (two spawns at once: the launcher's clean-up of a dead
    // one's files can remove a live claim): that one's socket is the slot's, and binding here would take it over.
    if (!ownsPidFile(pidFile)) {
      System.err.println("[apksim] standby: another standby took this slot while this one booted, quitting");
      quit(pidFile, sock);
    }
    int listen = nativeListen(sock);
    if (listen < 0) {
      System.err.println("[apksim] standby: cannot listen on " + sock + " (errno " + -listen + ")");
      quit(pidFile, null);
    }
    Timing.mark("standby-ready");
    // A pool (APKSIM_STANDBYS above 1): the next empty slot boots now, after this one, so standbys never boot together
    // and a pool fills one at a time. Several apps opened one after another then each find one ready.
    if (Integer.getInteger("apksim.standbys", 1) > 1) spawnNext();
    long idleMs = Long.getLong("apksim.standbyIdle", 3600) * 1000;
    long readyAt = System.currentTimeMillis();
    long until = readyAt + idleMs;
    long[] tight = tightRule();
    boolean postMallocTrimmed = false;
    while (true) {
      byte[] msg = nativeAccept(listen, 2000);
      boolean stale = jarStamp() != jar || !ownsPidFile(pidFile);
      if (msg == null) {
        // HotSpot's WatcherThread purges freed C1 compiler arena chunks every 5 s: flush malloc once after that so
        // waiting standbys return those empty arena pages to macOS.
        long now = System.currentTimeMillis();
        if (!postMallocTrimmed && now - readyAt >= 5500) {
          postMallocTrimmed = true;
          HeapTrim.trimMalloc();
        }
        // A standby is a cache: it gives way when the Mac, or the container on Linux, runs short of
        // memory, and the next launch is cold.
        if (Footprint.memoryShort()) {
          System.err.println("[apksim] standby: the system is short of memory, quitting");
          quit(pidFile, sock);
        }
        // Before that: with memory getting tight, a standby unused for a while is unlikely to be wanted soon enough
        // to be worth what it holds.
        if (now - readyAt > tight[1] && Footprint.availablePercent() < tight[0]) {
          System.err.printf("[apksim] standby: unused for %d s with %d%% of memory left, quitting%n", (now - readyAt) / 1000,
              Footprint.availablePercent());
          quit(pidFile, sock);
        }
        if (stale || now > until) quit(pidFile, sock);
        continue;
      }
      List<String> parts = split(msg);
      if (stale || parts.size() < 3) {
        // An old build (or a malformed message): the client launches cold.
        nativeDecline();
        if (stale) quit(pidFile, sock);
        continue;
      }
      // Nobody else may find this standby now: drop its name before telling the client it is taken.
      Files.deleteIfExists(Path.of(sock));
      Files.deleteIfExists(pidFile);
      nativeClose(listen);
      if (!nativeAdopt()) Runtime.getRuntime().halt(1);  // the client went away
      adopted = true;
      // The instance this becomes refills the slot it leaves (spawnNextSoon), even if the standby started another.
      synchronized (Standby.class) {
        spawned = false;
      }
      // Relative paths (in control commands, say) are the launch's, wherever this JVM started.
      if (nativeChdir(parts.get(1))) System.setProperty("user.dir", parts.get(1));
      System.clearProperty("apksim.standby");
      Timing.restart(Long.parseLong(parts.get(0)));
      HeapTrim.busy();
      List<String> args = new ArrayList<>();
      for (String a : parts.subList(2, parts.size())) {
        int eq = a.indexOf('=');
        if (a.startsWith("-D") && eq > 2) System.setProperty(a.substring(2, eq), a.substring(eq + 1)); else args.add(a);
      }
      // Options a class read while this standby booted (volatile, so they can be read again).
      SoftKeyboard.enabled = Boolean.getBoolean("apksim.softKeyboard");
      Biometrics.enrolled = Boolean.getBoolean("apksim.biometricsEnrolled");
      Biometrics.autoMatch = Boolean.getBoolean("apksim.biometricsAutoMatch");
      dev.apksim.dex.Probes.reload();  // -Dapksim.deps=true (crawl.py --record-deps): class probes and resource hits
      // --max-fps, --video, --audio: the warm-up read the standby's own; the app's onCreate must see the launch's.
      Features.load();
      dev.apksim.net.TabRelay.load();  // --tab-relay (beam sessions that asked for it)
      dev.apksim.net.ForwardLink.load();  // --forward-link (beam sessions that run the network inspector)
      Timing.mark("handoff");
      Thread hangup = new Thread(() -> {
        nativeAwaitHangup();
        // Told the exit code, the client hangs up: halt goes on (ApkCache.beforeExit's sweep) and ends the process.
        if (exiting) return;
        // The launch was interrupted (Ctrl-C, terminal closed, killed): the instance goes with it.
        try {
          if (!Exits.ending) Exits.log(130, "the launcher's client went away (Ctrl-C, its terminal closed, or killed)");
        } catch (Throwable ignored) {
          // Going anyway.
        }
        SlotDevice.flush();
        ClassCache.flush();
        Storage.deleteScratch();
        Runtime.getRuntime().halt(130);
      }, "apksim-client");
      hangup.setDaemon(true);
      hangup.start();
      // A JVM exit apksim did not make itself (Halt reports its own): the app's System.exit or Runtime.exit, whose code
      // Exits noted, or a SIGTERM.
      Runtime.getRuntime().addShutdownHook(new Thread(() -> nativeSendExit(exitCode), "apksim-exit-code"));
      return args.toArray(new String[0]);
    }
  }

  /**
   * Waits until the JIT has compiled what the warm-up made hot (no compilation for 300 ms, at most 10 s), so a launch
   * finds the compiler threads free for the app's own methods.
   */
  private static void awaitCompilerIdle() {
    if (!Boolean.parseBoolean(System.getProperty("apksim.standbyJitIdle", "true"))) return;
    // Brief pause for C1 to drain any queued warm-up compilations without loading java.lang.management / JMX / JFR
    // (~24-40 unshared classes in Metaspace).
    try {
      Thread.sleep(150);
    } catch (InterruptedException ignored) {
      Thread.currentThread().interrupt();
    }
    Timing.mark("standby-jit-idle");
  }

  /** The status an exit through the JVM's shutdown (no halt of ours) gives the client: the app's System.exit code. */
  static volatile int exitCode;

  private static volatile java.util.concurrent.CopyOnWriteArrayList<Runnable> haltHooks;

  /** Registers a cleanup hook run on normal exit ({@link #halt}) and relaunch ({@link #relaunch}), since both bypass JVM shutdown hooks. */
  public static void onHalt(Runnable hook) {
    if (hook == null) return;
    java.util.concurrent.CopyOnWriteArrayList<Runnable> list = haltHooks;
    if (list == null) {
      synchronized (Standby.class) {
        list = haltHooks;
        if (list == null) {
          list = new java.util.concurrent.CopyOnWriteArrayList<>();
          haltHooks = list;
        }
      }
    }
    list.add(hook);
  }

  private static void runHaltHooks() {
    try {
      java.util.concurrent.CopyOnWriteArrayList<Runnable> list = haltHooks;
      if (list == null) return;
      for (Runnable r : list) {
        try {
          r.run();
        } catch (Throwable ignored) {
        }
      }
    } catch (Throwable ignored) {
    }
  }

  /**
   * As {@link #halt}, for a crash: every step best-effort (an OutOfMemoryError may be why it ends), and whatever fails,
   * the client still gets the exit code and the process halts with it.
   */
  static void haltNow(int status) {
    runHaltHooks();
    int code = ProfileRecorder.exiting(status);
    try {
      dev.apksim.trace.PerfettoTracer.stopOnExit();
    } catch (Throwable ignored) {
    }
    try {
      dev.apksim.net.Net.flush();
    } catch (Throwable ignored) {
      // A recording in progress loses its end.
    }
    try {
      spawnNext();
    } catch (Throwable ignored) {
      // The next launch starts one.
    }
    try {
      System.err.flush();
      System.out.flush();
    } catch (Throwable ignored) {
      // Ending anyway.
    }
    try {
      exiting = true;
      if (adopted) nativeSendExit(code);
    } catch (Throwable ignored) {
      // The client then reports that the instance died without an exit code.
    } finally {
      Runtime.getRuntime().halt(code);
    }
  }

  /**
   * The app restarted its process (Restarts): this instance ends and the launch runs again, as a new process. From a
   * standby, the launcher's client is told and runs the launcher again once this process has gone; a cold launch is
   * the process its shell waits for, so it becomes the new JVM itself (the same command line, with {@code state} as
   * {@code -Dapksim.restart}). [sockets] stay open for the next instance, which finds them in {@link #handedSockets}.
   * Returns only when that failed, with why.
   */
  static String relaunch(String state, int[] sockets) {
    runHaltHooks();
    ProfileRecorder.flush();
    try {
      dev.apksim.trace.PerfettoTracer.stopOnExit();
    } catch (Throwable ignored) {
    }
    try {
      dev.apksim.net.Net.flush();
    } catch (Throwable ignored) {
      // A fetch file in progress loses its end.
    }
    try {
      System.err.flush();
      System.out.flush();
      System.load(HostOs.runtimeLib("libstandby").toString());
      if (adopted) {
        spawnNext();
        exiting = true;
        if (!nativeSendRestart(state.getBytes(StandardCharsets.UTF_8), sockets)) {
          exiting = false;
          return "the launcher's client did not take it";
        }
        Runtime.getRuntime().halt(0);
      }
      String[] main = Main.launchArgs;
      if (main == null) return "the launch's arguments are not known";
      List<String> cmd = new ArrayList<>();
      cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
      // The startup cache of the launch's own APK (ApkAot) holds that build's classes, first on the class path: not for a
      // build `adb install` put in place, which starts with the runtime's (the launcher leaves it out too).
      boolean update = state.startsWith("update=") || state.contains(";update=");
      Path cache = Path.of(System.getProperty("apksim.cacheRoot"));
      String own = "-XX:AOTCache=" + cache.resolve("cds");
      for (String a : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
        // Not the state of a restart before this one, nor the --header file Main read and deleted (the APK is cached).
        if (!a.startsWith("-Dapksim.restart=") && !a.startsWith("-Dapksim.downloadHeaders=")
            && !(update && a.startsWith("-Dapksim.apkAot="))) {
          cmd.add(update && a.startsWith(own) ? "-XX:AOTCache=" + cache.resolveSibling("app.aot") : a);
        }
      }
      for (int i = 0; i < sockets.length; i++) state += (i == 0 ? ";fds=" : ":") + sockets[i];
      cmd.add("-Dapksim.restart=" + state);
      cmd.add("-cp");
      String cp = System.getProperty("java.class.path");
      cmd.add(!update ? cp : java.util.Arrays.stream(cp.split(java.io.File.pathSeparator))
          .filter(e -> !e.startsWith(cache.resolve("cds").toString())).collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator)));
      cmd.add(Main.class.getName());
      cmd.addAll(List.of(main));
      int errno = nativeExec(cmd.toArray(new String[0]), sockets);
      return "exec " + cmd.get(0) + ": errno " + errno;
    } catch (Throwable t) {
      return t.toString();
    }
  }

  /** The sockets the instance before this one left open for it ({@link #relaunch}), in its order; this process's to close. */
  static int[] handedSockets() {
    if (adopted) return nativeHanded();
    String fds = Restarts.handed("fds");
    return fds == null || !fds.matches("[0-9]{1,5}(:[0-9]{1,5}){0,7}") ? new int[0]
        : java.util.Arrays.stream(fds.split(":")).mapToInt(Integer::parseInt).toArray();
  }

  /**
   * A java.net socket on the connection [fd]: one connected to nothing much, whose descriptor becomes that one's. [fd]
   * is closed either way.
   */
  static java.net.Socket takeSocket(int fd) throws java.io.IOException {
    System.load(HostOs.runtimeLib("libstandby").toString());
    java.net.InetAddress lo = java.net.InetAddress.getLoopbackAddress();
    boolean taken = false;
    java.net.Socket s = new java.net.Socket(java.net.Proxy.NO_PROXY);
    try (java.net.ServerSocket other = new java.net.ServerSocket(0, 1, lo)) {
      s.connect(other.getLocalSocketAddress());
      taken = nativeTakeSocket(fd, Descriptors.number(Descriptors.of(s)));
      if (!taken) throw new java.io.IOException("descriptor " + fd + " is no open connection");
      return s;
    } finally {
      if (!taken) {
        s.close();
        closeHanded(fd);
      }
    }
  }

  static void closeHanded(int fd) {
    try {
      Descriptors.close(Descriptors.owning(fd));
    } catch (java.io.IOException e) {
      // Closed all the same, as close(2) does.
    }
  }

  /** Ends the process, passing the exit code to the launcher's client when this instance came from a standby. */
  static void halt(int status) {
    long t0 = System.nanoTime();
    runHaltHooks();
    dev.apksim.trace.PerfettoTracer.stopOnExit();
    dev.apksim.net.Net.flush();  // a recording in progress
    int code = ProfileRecorder.exiting(status);
    spawnNext();
    System.err.flush();
    System.out.flush();
    long t1 = System.nanoTime();
    // A short launch's cache sweep (at most once an hour), before the client is told: once told, the next launch may
    // start while this process still holds its data slot, and take instance-1 instead of default.
    ApkCache.beforeExit();
    if (Boolean.getBoolean("apksim.exitMarks")) {  // (test runs: see Main)
      System.err.printf("[apksim] halt marks: net flush and next standby %d ms, cache sweep %d ms%n",
          (t1 - t0) / 1_000_000, (System.nanoTime() - t1) / 1_000_000);
      System.err.flush();
    }
    exiting = true;
    if (adopted) nativeSendExit(code);
    if (System.getProperty("apksim.instrument") != null) leave(code);
    Runtime.getRuntime().halt(code);
  }

  /**
   * Ends a test run's process without the JVM's own exit. Before it exits, HotSpot waits for threads that are in native
   * code to stop: 30 tries of 10 ms (~0.4 s on a Mac) whenever one stays there, and a looper waiting for messages does
   * ({@code ConnectivityThread}, an app's HandlerThread), so nearly every process of an app's tests slept that long
   * after its last test (docs/perf-plan.md, "Test processes, 2026-12-20"). Everything a run leaves is written by now,
   * a worker's last lines, class cache and lists too; its CPU time is the kernel's (wait4), whichever way it ends.
   * What only the JVM's exit does is lost: its performance data file stays until the next JVM deletes it, and options
   * that print or write as the JVM ends do nothing, so the launcher sets {@code -Dapksim.quickExit=false} with those and
   * in the runs that record a startup cache.
   * Returns when it is off, or when the native library is an older build's: {@code -Dapksim.exitMarks=true} prints
   * which exit it was (scripts/exit-check.py). With an older build's library the "_exit" mark is printed before the
   * call fails, and then the JVM's exit's: two marks, which exit-check.py fails on, as it should.
   */
  static void leave(int code) {
    String why = "apksim.quickExit=false";
    if (!"false".equals(System.getProperty("apksim.quickExit"))) {
      try {
        System.load(HostOs.runtimeLib("libstandby").toString());
        leaveMark("_exit");
        nativeLeave(code);
      } catch (Throwable t) {
        why = t.toString();
      }
    }
    leaveMark("the JVM's exit (" + why + ")");
  }

  private static void leaveMark(String how) {
    if (!Boolean.getBoolean("apksim.exitMarks")) return;
    System.err.println("[apksim] leaving with " + how);
    System.err.flush();
  }

  /**
   * Starts the next standby a second after the first frame, off the main thread: its boot (~2 s of CPU) then does not
   * compete with this launch or the app's first animations. An instance that exits sooner starts it on the way out.
   */
  static void spawnNextSoon() {
    if (System.getProperty("apksim.spawnStandby") == null || !refills()) return;
    long delay = Long.getLong("apksim.standbySpawnDelayMs", 1000L);
    Thread t = new Thread(() -> {
      try {
        if (delay > 0) Thread.sleep(delay);
      } catch (InterruptedException e) {
        return;
      }
      spawnNext();
    }, "apksim-spawn-standby");
    t.setDaemon(true);
    t.start();
  }

  /**
   * Starts the standby for the next launch, if the launcher allowed one ({@code -Dapksim.spawnStandby=FLAGS}) and
   * there is none yet (the launcher checks).
   */
  static synchronized void spawnNext() {
    String flags = System.getProperty("apksim.spawnStandby");
    if (spawned || flags == null) return;
    if (!refills()) return;
    spawned = true;
    // Not into memory already short: it would quit once booted, and its boot (-Xms512m) could push a container over its
    // limit and get the running instance killed.
    if (Footprint.memoryShort()) return;
    try {
      // FLAGS (possibly empty), then the pool's size: the launcher fills its first empty slot.
      int pool = Math.max(1, Math.min(8, Integer.getInteger("apksim.standbys", 1)));
      List<String> cmd = new ArrayList<>(
          List.of(System.getProperty("apksim.root") + "/apksim", "--spawn-standby", flags, String.valueOf(pool)));
      new ProcessBuilder(cmd).redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
          .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    } catch (Exception e) {
      System.err.println("[apksim] could not start a standby: " + e);
    }
  }

  /**
   * Whether this process starts the next standby: not an instance whose launcher refills the standby itself (apksim
   * serve, which knows whether a session could still take one: -Dapksim.standbyRefill=false). A waiting standby
   * filling a pool (await) always does.
   */
  private static boolean refills() {
    return requested() || !"false".equals(System.getProperty("apksim.standbyRefill"));
  }

  /** Ends the standby. The slot's socket and pid file go only when they are this one's: the slot may be another's now. */
  private static void quit(Path pidFile, String sock) {
    try {
      if (ownsPidFile(pidFile)) {
        if (sock != null) Files.deleteIfExists(Path.of(sock));
        Files.deleteIfExists(pidFile);
      }
    } catch (Exception e) {
      // Leftovers are cleaned by the next spawn.
    }
    Storage.deleteScratch();
    Runtime.getRuntime().halt(0);
  }

  private static boolean ownsPidFile(Path pidFile) {
    try {
      return Files.readString(pidFile).trim().equals(String.valueOf(ProcessHandle.current().pid()));
    } catch (Exception e) {
      return false;
    }
  }

  private static long jarStamp() {
    // A rebuilt runtime, or a retrained startup cache (a standby booted without it is slow).
    java.io.File jar = new java.io.File(System.getProperty("apksim.root"), "work/apksim.jar");
    // The cache lives in the state folder (work/ in a checkout, ~/Library/Application Support/apksim for an installed
    // release on a Mac), cacheRoot's parent.
    java.io.File aot = new java.io.File(new java.io.File(System.getProperty("apksim.cacheRoot")).getParentFile(), "app.aot");
    return (jar.lastModified() * 31 + jar.length()) * 31 + aot.lastModified();
  }

  private static List<String> split(byte[] msg) {
    List<String> out = new ArrayList<>();
    int start = 0;
    for (int i = 0; i < msg.length; i++) {
      if (msg[i] == 0) {
        out.add(new String(msg, start, i - start, StandardCharsets.UTF_8));
        start = i + 1;
      }
    }
    return out;
  }

  private static native int nativeListen(String path);

  private static native byte[] nativeAccept(int listenFd, int timeoutMs);

  private static native boolean nativeAdopt();

  private static native void nativeDecline();

  private static native void nativeClose(int fd);

  private static native void nativeAwaitHangup();

  private static native void nativeSendExit(int code);

  private static native void nativeLeave(int code);

  private static native boolean nativeChdir(String dir);

  private static native boolean nativeSendRestart(byte[] state, int[] sockets);

  private static native int nativeExec(String[] argv, int[] sockets);

  private static native int[] nativeHanded();

  private static native boolean nativeTakeSocket(int fd, int onto);
}
