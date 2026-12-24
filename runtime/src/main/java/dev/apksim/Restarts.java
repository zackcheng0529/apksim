package dev.apksim;

import android.content.ComponentName;
import android.content.Intent;

/**
 * An app restarting its own process (issue 658): restart helpers (ProcessPhoenix, a developer screen that switches a
 * feature flag or the backend and wants a clean process, a sign-out, a language switch) start the launcher activity,
 * usually with {@code Intent.makeRestartActivityTask}, then call {@code System.exit}, {@code Runtime.exit} or
 * {@code Process.killProcess(myPid())}. On a device the activity manager starts a new process for the pending start;
 * apksim's process is the device, so the instance used to end there.
 *
 * <p><b>Recognising it:</b> the last start of one of the app's activities that has not landed yet (no activity resumed
 * since); when an exit follows within {@link #WINDOW_MS} of real time it is a restart, and Exits prints
 * {@code [apksim] restart: ...} before anything else. Running instances only: in test runs the exit keeps ending the
 * run, as a killed process fails the instrumentation on a device.
 *
 * <p><b>Launching it again</b> is always a new process, never this JVM again: only a real exit guarantees the app's
 * threads, native libraries and statics are gone. Who starts it ({@code -Dapksim.relaunch}):
 * <ul>
 *   <li>a plain launch (the default): the instance itself. From a standby, it tells the launcher's client, which runs
 *       the launch again once this process has gone ({@link Standby#relaunch}); a cold launch replaces itself with a
 *       new JVM on the same command line (an exec: the PID, the terminal and the sandbox stay).</li>
 *   <li>{@code session} (a serve or beam session, which sets APKSIM_RELAUNCH): the instance exits as it always did and
 *       the session, which read the restart line, starts the next one for the same tab.</li>
 *   <li>{@code off} ({@code --no-relaunch-on-exit}): the exit ends the instance, as before.</li>
 * </ul>
 * What the next instance keeps travels in {@code -Dapksim.restart} ({@code slot=NAME;control=PORT;at=X:Y;shown=1;float=on|off;times=...}):
 * the data slot (never emptied again, whatever {@code --fresh} said), the control port's number, the window's place and whether it floats on top,
 * and when the last restarts were (more than {@link #MAX} within {@link #PER_MS} is a loop: the exit then stands).
 * The new launch starts the launcher activity; the intent the app started is only named in the line.
 */
final class Restarts {
  private Restarts() {}

  /** How long before an exit a start still counts as the restart's. */
  static final long WINDOW_MS = 1000;

  private static volatile long lastStartNanos;
  private static volatile String lastStart;

  /** From Instrumentation.execStartActivity (every startActivity of the app, from an activity or another context). */
  static void started(Intent intent) {
    try {
      if (intent == null || TestActivities.testRun()) return;
      ComponentName c = intent.getComponent();
      String pkg = System.getProperty("apksim.package");
      if (c == null) {
        android.content.pm.ResolveInfo r =
            org.robolectric.RuntimeEnvironment.getApplication().getPackageManager().resolveActivity(intent, 0);
        if (r == null || r.activityInfo == null) return;
        c = new ComponentName(r.activityInfo.packageName, r.activityInfo.name);
      }
      if (pkg == null || !pkg.equals(c.getPackageName())) return;
      lastStart = c.getShortClassName() + flags(intent.getFlags());
      lastStartNanos = System.nanoTime();
    } catch (Throwable ignored) {
      // Only a record for the exit line.
    }
  }

  /**
   * ProcessPhoenix 3 starts a helper in a separate process. Its onCreate kills the original PID
   * <em>before</em> starting the activities it was handed. Here both share a PID, so the kill
   * ends the instance before those starts reach Instrumentation. The helper start itself may
   * already have timed out or been cleared by a resume. Record the actual pending start now.
   */
  static void beforeCreate(String className, Intent intent) {
    if (!"com.jakewharton.processphoenix.PhoenixActivity".equals(className)) return;
    try {
      if (intent.getIntExtra("phoenix_main_process_pid", -1) != android.os.Process.myPid()) return;
      java.util.List<Intent> targets = intent.getParcelableArrayListExtra("phoenix_restart_intents", Intent.class);
      if (targets != null && !targets.isEmpty()) started(targets.get(0));
    } catch (RuntimeException ignored) {
      // Leave malformed extras to the activity itself.
    }
  }

  /** From Instrumentation.callActivityOnResume: the pending start, if any, has landed. */
  static void resumed() {
    lastStart = null;
  }

  /** {@code -Dapksim.relaunch}: who launches a restarting app again. */
  static final int SELF = 0, SESSION = 1, OFF = 2;
  /** More restarts than this within {@link #PER_MS} is a loop. */
  static final int MAX = 3;
  static final long PER_MS = 60_000;
  /** What a session looks for at the end of the restart line (serve.Session). */
  static final String SESSION_MARK = "; the session launches it again";

  static int mode() {
    String m = System.getProperty("apksim.relaunch", "");
    return m.equals("off") ? OFF : m.equals("session") ? SESSION : SELF;
  }

  /**
   * The start of the restart line for an exit made by {@code call}, or null when no start of the app's came in the
   * window before it. Called once, by the exit that ends the process.
   */
  static String line(String call) {
    String start = lastStart;
    if (start == null) return null;
    long ago = (System.nanoTime() - lastStartNanos) / 1_000_000;
    if (ago > WINDOW_MS) return null;
    return "[apksim] restart: the app started " + start + " " + ago + " ms before " + call + ", restarting its process";
  }

  /**
   * Called by the exit that ends the process, before its exit line: says what happens to a restart and, in a plain
   * launch, makes it happen. Returns when the exit stands (no restart, not this instance's to relaunch, a loop, or the
   * relaunch failed); a relaunch never returns.
   */
  static void exiting(String call) {
    String line = line(call);
    if (line == null) return;
    int mode = mode();
    String why = mode == OFF ? "--no-relaunch-on-exit"
        : mode == SESSION ? null
        : System.getProperty("apksim.replay") != null ? "a replay runs once"
        : System.getProperty("apksim.network", "").startsWith("record:") ? "a network recording is one launch"
        : System.getProperty("apksim.screenshot") != null || Boolean.getBoolean("apksim.exitAfterFirstFrame") ? "the launch ends at its first frame"
        : null;
    java.util.List<Long> times = recent();
    if (why == null && mode == SELF && times.size() >= MAX) {
      why = "it restarted " + (times.size() + 1) + " times within " + PER_MS / 1000 + " s";
    }
    if (why != null) {
      System.err.println(line + "; not launched again (" + why + ")");
      return;
    }
    if (mode == SESSION) {
      System.err.println(line + SESSION_MARK);
      return;
    }
    System.err.println(line + "; launching it again");
    times.add(System.currentTimeMillis());
    String failed = relaunch(times, "");
    System.err.println("[apksim] restart: could not launch it again: " + failed);
  }

  static String restoreId() {
    String id = handed("restore");
    return id != null && id.matches("[a-f0-9]{32}") ? id : null;
  }

  static String restoreTask(String id) {
    // Explicit tests do not count towards the app's restart loop limit.
    return relaunch(recent(), "restore=" + id + ";");
  }

  // ---------------------------------------------------------------- adb's pm clear and install -r

  /** This launch follows a `pm clear` or an install over the running app: it starts stopped, as a device leaves it. */
  static boolean startStopped() {
    return "1".equals(handed("stopped"));
  }

  /** This launch follows a `pm clear`: the app's data goes before it starts (the slot's /sdcard and settings stay). */
  static boolean cleared() {
    return "1".equals(handed("clear"));
  }

  /** Why adb cannot have this instance launched again, or null. */
  private static String fixed() {
    return TestActivities.testRun() ? "a test run is one launch"
        : mode() != SELF ? "its session or --no-relaunch-on-exit launches it"
        : System.getProperty("apksim.replay") != null ? "a replay runs once"
        : System.getProperty("apksim.network", "").startsWith("record:") ? "a network recording is one launch" : null;
  }

  /**
   * `adb shell pm clear PACKAGE`: a device kills the app's process and deletes its data. The data cannot go from under
   * a running app (its databases are open), so the instance is launched again, as an app's own restart is, with
   * {@code clear=1;stopped=1}: the new launch empties the data first and starts no activity. The adb device is away
   * for the length of a launch. Returns why not, or null once the relaunch is under way ({@code delayMs} from now, so
   * that adb has pm's answer first).
   */
  static String clearData(long delayMs) {
    String why = fixed();
    if (why != null) return why;
    clearing = true;
    // Sooner when the start that follows a clear has come (startAfterClear), with time for its answer to leave.
    later(() -> {
      long end = System.nanoTime() + delayMs * 1_000_000L;
      while (!reopen && System.nanoTime() < end) Thread.sleep(20);
      if (reopen) Thread.sleep(100);
      // A test tool's helper that is part-way through a run finishes it first (LiveInstrumentation.launch).
      for (int i = 0; i < 150 && LiveInstrumentation.RUNNING.get() > 0; i++) Thread.sleep(20);
    }, () -> relaunch(recent(), reopen ? "clear=1;" : "clear=1;stopped=1;"));
    return null;
  }

  /** Whether `pm clear` was answered and the launch that empties the data has yet to come. */
  static boolean clearing() {
    return clearing;
  }

  private static volatile boolean clearing;
  private static volatile boolean reopen;

  /**
   * A start of the app's launcher activity that comes after `pm clear` was answered and before the instance has
   * launched itself again (a test's "clear, then open" is two commands a few milliseconds apart): it would open the
   * app on the data that is about to go, and the relaunch would then end it. The launch that empties the data makes
   * the start instead. True when taken: the caller answers as for a start, and starts nothing.
   */
  static boolean startAfterClear(android.content.Intent in, String pkg) {
    if (!clearing || in == null || in.getData() != null || (in.getExtras() != null && !in.getExtras().isEmpty())) return false;
    android.content.ComponentName c = in.getComponent();
    if (c != null ? !c.getPackageName().equals(pkg) : in.getPackage() != null && !in.getPackage().equals(pkg)) return false;
    reopen = true;
    return true;
  }

  /**
   * `adb install -r` of another build of the running app: the instance becomes the launcher again, on the launch's
   * own arguments with the new APK for the old (the launcher chooses the caches and JVM options by APK, so the JVM's
   * own command line would not do), keeping the data and starting stopped. Only a cold launch knows its arguments
   * (APKSIM_LAUNCH_ARGV, from the launcher); a warm one answers why not.
   */
  static String reinstall(java.nio.file.Path apk, String pkg, long delayMs) {
    String why = fixed();
    if (why != null) return why;
    String argv = System.getenv("APKSIM_LAUNCH_ARGV");
    String root = System.getProperty("apksim.root");
    if (argv == null || root == null || Standby.adopted()) return "only a cold launch (APKSIM_STANDBY=0) can be given another build";
    java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of(argv.split("\u001f")));
    if (args.contains("--header-file")) return "it was launched from a URL";
    java.nio.file.Path running = java.nio.file.Path.of(System.getProperty("apksim.apk"));
    int at = -1;
    for (int i = args.size() - 1; i >= 0 && at < 0; i--) {
      String a = args.get(i);
      try {
        if (!a.startsWith("-") && (a.equals(Main.launchArgs[0]) || java.nio.file.Files.isSameFile(Storage.absolute(a), running))) at = i;
      } catch (java.io.IOException | RuntimeException e) {
        // Not a file: an option's value.
      }
    }
    if (at < 0) return "its launch does not name the APK";
    java.nio.file.Path to;
    try {
      java.nio.file.Path dir = java.nio.file.Path.of(System.getProperty("apksim.cacheRoot"), "installed", pkg);
      java.nio.file.Files.createDirectories(dir);
      to = dir.resolve(Long.toString(System.currentTimeMillis(), 36) + ".apk");
      java.nio.file.Files.copy(apk, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      try (java.util.stream.Stream<java.nio.file.Path> old = java.nio.file.Files.list(dir)) {
        for (java.nio.file.Path f : old.toList()) {
          if (!f.equals(to) && !f.equals(running)) java.nio.file.Files.deleteIfExists(f);  // builds before the running one
        }
      }
    } catch (java.io.IOException e) {
      return e.toString();
    }
    args.set(at, to.toString());
    later(delayMs, () -> {
      java.util.List<String> cmd = new java.util.ArrayList<>();
      cmd.add("/usr/bin/env");
      cmd.add("APKSIM_RESTART=" + state(recent(), "stopped=1;"));
      cmd.add(root + "/apksim");
      cmd.addAll(args);
      return Standby.relaunch(null, cmd);
    });
    return null;
  }

  private static void later(long delayMs, java.util.function.Supplier<String> relaunch) {
    later(() -> Thread.sleep(delayMs), relaunch);
  }

  private interface Wait {
    void until() throws InterruptedException;
  }

  private static void later(Wait wait, java.util.function.Supplier<String> relaunch) {
    Thread t = new Thread(() -> {
      try {
        wait.until();
      } catch (InterruptedException e) {
        return;
      }
      System.err.println("[apksim] adb: launching the app again");
      System.err.println("[apksim] adb: could not launch it again: " + relaunch.get());
    }, "apksim-adb-relaunch");
    t.setDaemon(true);
    t.start();
  }

  private static String relaunch(java.util.List<Long> times, String prefix) {
    return Standby.relaunch(state(times, prefix), null);
  }

  private static String state(java.util.List<Long> times, String prefix) {
    StringBuilder state = new StringBuilder(prefix);
    String slot = Storage.heldSlot();
    if (slot != null) state.append("slot=").append(slot).append(';');
    int port = Control.port();
    if (port > 0) state.append("control=").append(port).append(';');
    String placement = SimWindow.restartPlacement();
    if (placement != null) state.append(placement);
    Boolean floating = SimWindow.floating();
    if (floating != null) state.append("float=").append(floating ? "on" : "off").append(';');
    state.append("times=");
    for (int i = 0; i < times.size(); i++) state.append(i == 0 ? "" : ":").append(times.get(i));
    try {
      SlotDevice.flush();  // what a device has already written to disk survives the restart
      ClassCache.flush();
    } catch (Throwable ignored) {
      // Restarting anyway.
    }
    return state.toString();
  }

  // ---------------------------------------------------------------- what a restarted launch was handed

  /** This launch is an app's restart of its process: it starts as the device was, not as a first launch is set up. */
  static boolean restarted() {
    return System.getProperty("apksim.restart") != null;
  }

  private static String handed(String key) {
    String s = System.getProperty("apksim.restart");
    if (s == null) return null;
    for (String kv : s.split(";")) {
      if (kv.startsWith(key + "=")) return kv.substring(key.length() + 1);
    }
    return null;
  }

  /** The data slot the app restarted in ({@code default}, {@code instance-2}, {@code serve-0}), or null. */
  static String slot() {
    String s = handed("slot");
    return s != null && s.matches("default|instance-[0-9]{1,6}|[a-z][a-z0-9]{0,15}-[0-9]{1,6}") ? s : null;
  }

  /** The control port the restarting instance listened on, for a launch that takes any ({@code --control auto}), or 0. */
  static int controlPort() {
    String s = handed("control");
    return s != null && s.matches("[0-9]{1,5}") && Integer.parseInt(s) <= 65535 ? Integer.parseInt(s) : 0;
  }

  /** Where the restarting instance's window was (its content's origin in screen points), or null. */
  static int[] windowAt() {
    String s = handed("at");
    if (s == null || !s.matches("-?[0-9]{1,6}:-?[0-9]{1,6}")) return null;
    int colon = s.indexOf(':');
    return new int[] {Integer.parseInt(s.substring(0, colon)), Integer.parseInt(s.substring(colon + 1))};
  }

  static boolean canvasShown() {
    return "1".equals(handed("shown"));
  }

  /** Whether the restarting instance's window floated on top (the menu may have changed what its launch said), or null. */
  static Boolean floating() {
    String s = handed("float");
    return "on".equals(s) ? Boolean.TRUE : "off".equals(s) ? Boolean.FALSE : null;
  }

  /** When this launch's chain of restarts happened (epoch ms), those within {@link #PER_MS}; mutable. */
  private static java.util.List<Long> recent() {
    java.util.List<Long> out = new java.util.ArrayList<>();
    String s = handed("times");
    long now = System.currentTimeMillis();
    if (s != null && s.matches("[0-9]{1,15}(:[0-9]{1,15}){0,15}")) {
      for (String t : s.split(":")) {
        long at = Long.parseLong(t);
        if (now - at < PER_MS && at <= now) out.add(at);
      }
    }
    return out;
  }

  private static String flags(int f) {
    StringBuilder s = new StringBuilder();
    if ((f & Intent.FLAG_ACTIVITY_NEW_TASK) != 0) s.append("|NEW_TASK");
    if ((f & Intent.FLAG_ACTIVITY_CLEAR_TASK) != 0) s.append("|CLEAR_TASK");
    if ((f & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0) s.append("|CLEAR_TOP");
    return s.length() == 0 ? "" : " (" + s.substring(1) + ")";
  }
}
