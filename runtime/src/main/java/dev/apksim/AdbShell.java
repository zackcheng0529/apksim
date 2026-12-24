package dev.apksim;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.robolectric.RuntimeEnvironment;

/**
 * `adb shell`: a small shell whose commands are the device's usual tools, mapped onto apksim. Input, `am start` of a
 * URL, `settings put global animator_duration_scale`, `pm grant`, screencap and the rest go through the control
 * commands (Host.runCommand and DeviceControls.run), so adb, ctl.py, drive.py and the Mac menus share one
 * implementation; `apksim CMD...` sends any control command as is. Files live in the app's folders (see Paths).
 * Supports `;`, `&&`, `||`, quoting and `>`/`>>` into a file; no pipes (pipe on the Mac: `adb shell ... | grep`).
 */
final class AdbShell {
  /** The device's kernel: `uname -a` and SecurityStateManager. */
  static final String KERNEL_VERSION = "6.6.0";

  /** A property set with `setprop` in this process, or null (LogTags reads `log.tag.*` from here). */
  static String setProp(String name) {
    return SET_PROPS.get(name);
  }

  private static final Map<String, String> SET_PROPS = new ConcurrentHashMap<>();
  private static final AtomicInteger SHOTS = new AtomicInteger();

  private OutputStream out;
  private String cwd = "/";
  private boolean interactive;
  /** Run for UiAutomation.executeShellCommand: output is read once the command ends, so nothing may stream. */
  private boolean inProcess;
  /** For a browser tab's command (runForTab): System.nanoTime() past which it gives up; 0 otherwise. */
  private long tabDeadline;
  /** The command's standard input (the adb stream's), for `pm install-write ... -`; empty when there is none. */
  private final InputStream in;
  /** An interactive shell's keys, where a command that waits (`screenrecord`) looks for Ctrl-C; null otherwise. */
  private InputStream keys;
  /** Whether the client closed the stream, for commands that wait (`am instrument -w`). */
  private final java.util.function.BooleanSupplier gone;

  /** The process id of the last background job this line started (`$!`); -1 before the first. */
  private int lastJob = -1;

  AdbShell(OutputStream out) {
    this(out, InputStream.nullInputStream(), () -> false);
  }

  /**
   * Background jobs: `screenrecord FILE &` runs on a thread of its own and has a process id, which `$!` gives, `kill`
   * takes (any signal ends the recording and saves the file, as SIGINT does on a device), `ps -A -o pid=` lists and
   * /proc/PID/stat and /proc/PID/cmdline describe (`test -d`, `cat`). A tool that records for a whole test starts the
   * recorder this way, checks that the process is its own by those two files, and stops it with `kill -2` (the
   * agent-device engine). Other commands ended by `&` still run in turn, as before: their output belongs to the
   * stream that started them (`am instrument -w ... &`).
   */
  static final class Jobs {
    private Jobs() {}

    record Job(int pid, List<String> argv, long startTicks, java.util.concurrent.atomic.AtomicBoolean ended, Thread thread) {}

    private static final Map<Integer, Job> ALL = new ConcurrentHashMap<>();
    private static final AtomicInteger NEXT = new AtomicInteger(21000);

    static int start(List<String> argv, String cwd) {
      int pid = NEXT.incrementAndGet();
      java.util.concurrent.atomic.AtomicBoolean ended = new java.util.concurrent.atomic.AtomicBoolean();
      List<String> args = List.copyOf(argv);
      Thread t = new Thread(() -> {
        try {
          AdbShell shell = new AdbShell(OutputStream.nullOutputStream(), InputStream.nullInputStream(), ended::get);
          shell.cwd = cwd;
          shell.exec(new ArrayList<>(args));
        } catch (Exception e) {
          System.err.println("[apksim] adb shell job " + pid + " (" + String.join(" ", args) + "): " + e);
        } finally {
          ALL.remove(pid);
        }
      }, "apksim-adb-job-" + pid);
      t.setDaemon(true);
      // 100 ticks a second since boot, as the kernel counts a process's start.
      ALL.put(pid, new Job(pid, args, System.nanoTime() / 10_000_000L, ended, t));
      t.start();
      return pid;
    }

    static Job get(String pid) {
      try {
        return ALL.get(Integer.parseInt(pid));
      } catch (NumberFormatException e) {
        return null;
      }
    }

    static java.util.Collection<Job> all() {
      return ALL.values();
    }

    /** /proc/PID or /proc/PID/FILE of a job: the job, else null. */
    static Job ofProc(String path) {
      java.util.regex.Matcher m = PROC.matcher(path);
      return m.matches() ? get(m.group(1)) : null;
    }

    private static final Pattern PROC = Pattern.compile("/proc/(\\d+)(?:/(stat|cmdline))?/?");

    /** What `cat` prints for /proc/PID/stat or /proc/PID/cmdline of a job; null for another path. */
    static byte[] procFile(String path) {
      java.util.regex.Matcher m = PROC.matcher(path);
      if (!m.matches() || m.group(2) == null) return null;
      Job j = get(m.group(1));
      if (j == null) return null;
      if (m.group(2).equals("cmdline")) return (String.join("\0", j.argv) + "\0").getBytes(StandardCharsets.UTF_8);
      // The kernel's 52 fields; field 22 is the start time, which tells this process from a later one with its id.
      StringBuilder s = new StringBuilder(j.pid + " (" + j.argv.get(0) + ") S 1 " + j.pid + " " + j.pid + " 0 -1 4194304");
      for (int f = 10; f <= 52; f++) s.append(' ').append(f == 18 ? "20" : f == 20 ? "1" : f == 22 ? String.valueOf(j.startTicks) : "0");
      return s.append('\n').toString().getBytes(StandardCharsets.UTF_8);
    }
  }

  AdbShell(OutputStream out, InputStream in, java.util.function.BooleanSupplier gone) {
    this.out = out;
    this.in = in;
    this.gone = gone;
  }

  // ---------------------------------------------------------------- entry points

  /** Runs one command line, as `adb shell CMD` does. */
  int run(String line) throws Exception {
    int status = 0;
    for (Command c : parse(line)) {
      if (c.after.equals("&&") && status != 0 || c.after.equals("||") && status == 0) continue;
      if (c.args.isEmpty()) continue;
      c.args.replaceAll(w -> w.equals("$!") ? (lastJob < 0 ? "" : String.valueOf(lastJob)) : w);
      if (c.background && c.args.get(0).equals("screenrecord")) {
        lastJob = Jobs.start(c.args, cwd);
        status = 0;
        continue;
      }
      if (c.args.contains("|")) {
        print("apksim shell: pipes are not supported; pipe on the Mac instead (adb shell CMD | grep ...)\n");
        status = 1;
        continue;
      }
      OutputStream saved = out;
      if (c.redirect != null) {
        Path p = Paths.host(c.redirect, cwd);
        if (c.redirect.equals("/dev/null")) {
          out = OutputStream.nullOutputStream();
        } else if (p == null) {
          print("sh: " + c.redirect + ": Read-only file system\n");
          status = 1;
          continue;
        } else {
          out = Files.newOutputStream(p, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
              c.append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING);
        }
      }
      try {
        status = exec(expand(c));
      } finally {
        if (out != saved) {
          out.close();
          out = saved;
        }
      }
      out.flush();
      if (status == EXIT) return status;
    }
    return status;
  }

  /**
   * A command line run for the app's own process (UiAutomation.executeShellCommand), returning all it printed. It
   * runs on the calling thread, which in a test run is the main thread: a device's shell is another process and
   * answers while the test waits, so here nothing may wait for the main thread. Commands that would stream (`logcat`
   * without -d) print what there is and end.
   */
  static byte[] runInProcess(String line) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    AdbShell shell = new AdbShell(out);
    shell.inProcess = true;
    try {
      shell.run(line);
    } catch (Crashes.AppCrash crash) {
      throw crash;  // app code a command ran on the main thread threw: Host's crash path, not an answer
    } catch (Exception e) {
      try {
        shell.print("error: " + e + "\n");
      } catch (IOException ignored) {
        // a ByteArrayOutputStream does not throw
      }
    }
    return out.toByteArray();
  }

  /**
   * A command line a browser tab sent (TabShell, issue 397), from a thread that is not the main one. Returns the last
   * command's exit status. Not `full`: one allowlisted command (TabShell.refusal), a broadcast kept to the app's own
   * package. Nothing streams (as for runInProcess), and a command that waits for a client (`am instrument -w`) gives up
   * after a minute.
   */
  static int runForTab(String line, boolean full, OutputStream out) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    AdbShell shell = new AdbShell(out, InputStream.nullInputStream(), () -> System.nanoTime() > deadline);
    shell.inProcess = true;
    shell.tabDeadline = deadline;
    if (full) {
      int status = shell.run(line);
      return status == EXIT ? 0 : status;
    }
    List<Command> cmds = parse(line);
    cmds.removeIf(c -> c.args.isEmpty() && c.redirect == null);
    String why;
    if (cmds.isEmpty()) why = "empty command";
    else if (cmds.size() > 1 || cmds.get(0).redirect != null || cmds.get(0).args.contains("|")) {
      why = "one command, without ; && || | or >";
    } else why = TabShell.refusal(cmds.get(0).args, pkg());
    if (why != null) {
      shell.print("apksim: not allowed from a page: " + why + "\n");
      return 126;
    }
    List<String> args = new ArrayList<>(cmds.get(0).args);
    if (args.get(0).equals("cat")) return tabCat(shell, args.get(1), out);
    // A broadcast naming no component or package goes to this app alone, never to whatever else is installed (the
    // instrumentation an adb client put here).
    // Decided from the options as parsed, not from tokens: `--es -p x` is an extra named -p, and pins nothing.
    if (args.get(0).equals("am") && args.get(1).equals("broadcast") && !TabShell.pinned(args)) {
      args.addAll(2, List.of("-p", pkg()));
    }
    int status = shell.exec(args);
    out.flush();
    return status;
  }

  /**
   * `cat PATH` from a page (issue 408): one file, which after `..` (resolved by Paths.normalize) and symlinks (toRealPath)
   * lies inside the app's getFilesDir, getCacheDir, getExternalFilesDir(null) or getExternalCacheDir. Anything else is 126.
   * Reads at most TabShell.MAX_OUT + 1 bytes, so a huge file costs no more than the cap.
   */
  private static int tabCat(AdbShell shell, String path, OutputStream out) throws Exception {
    Path real = null;
    try {
      Application app = app();
      Path host = app == null ? null : Paths.host(path, "/");
      if (host != null && Files.isRegularFile(host)) {
        real = host.toRealPath();
        boolean inside = false;
        List<java.io.File> roots = new ArrayList<>();
        roots.add(app.getFilesDir());
        roots.add(app.getCacheDir());
        roots.add(app.getExternalFilesDir(null));
        roots.add(app.getExternalCacheDir());
        for (java.io.File r : roots) {
          if (r != null && r.exists() && real.startsWith(r.toPath().toRealPath())) inside = true;
        }
        if (!inside) real = null;
      }
    } catch (IOException | RuntimeException e) {
      real = null;
    }
    if (real == null) {
      shell.print("apksim: not allowed from a page: cat reads only a file in the app's files, cache, external files or external cache folder\n");
      return 126;
    }
    try (InputStream in = Files.newInputStream(real, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      out.write(in.readNBytes(TabShell.MAX_OUT + 1));
    } catch (IOException e) {
      // Never e.getMessage(): it holds the host's path.
      shell.print("cat: " + path + ": cannot read\n");
      return 1;
    }
    out.flush();
    return 0;
  }

  /** `adb shell` with no command: a prompt that echoes, as a terminal would, since the client sends raw keys. */
  void interactive(InputStream in) throws Exception {
    interactive = true;
    keys = in;
    OutputStream terminal = out;
    out = new FilterOutputStream(terminal) {
      @Override
      public void write(int b) throws IOException {
        if (b == '\n') super.write('\r');
        super.write(b);
      }
    };
    StringBuilder line = new StringBuilder();
    prompt();
    int b;
    while ((b = in.read()) != -1) {
      if (b == '\r' || b == '\n') {
        print("\n");
        String cmd = line.toString();
        line.setLength(0);
        if (cmd.trim().equals("exit")) return;
        try {
          run(cmd);
        } catch (IOException e) {
          throw e;
        } catch (Exception e) {
          print("error: " + e + "\n");
        }
        prompt();
      } else if (b == 0x7f || b == 0x08) {
        if (line.length() > 0) {
          line.setLength(line.length() - 1);
          print("\b \b");
          out.flush();
        }
      } else if (b == 0x03) {
        line.setLength(0);
        print("^C\n");
        prompt();
      } else if (b == 0x04) {
        if (line.length() == 0) return;
      } else if (b >= 0x20 || b == '\t') {
        line.append((char) b);
        out.write(b);
        out.flush();
      }
    }
  }

  private void prompt() throws IOException {
    print("apksim:" + cwd + " # ");
    out.flush();
  }

  // ---------------------------------------------------------------- parsing

  private static final class Command {
    final List<String> args = new ArrayList<>();
    String after = ";";  // the operator before this command
    String redirect;
    boolean append;
    /** Ended by a lone `&`. */
    boolean background;
    /** The arguments with an unquoted `*`: file name patterns (expand). */
    final java.util.BitSet patterns = new java.util.BitSet();
  }

  /** Splits a line into commands at unquoted ; & && ||, with '' "" and \ quoting, and > / >> redirections. */
  static List<Command> parse(String line) {
    List<Command> cmds = new ArrayList<>();
    Command c = new Command();
    StringBuilder word = null;
    boolean redirectNext = false;
    boolean discardNext = false;  // the target of 2>
    boolean star = false;  // this word has an unquoted *
    for (int i = 0; i <= line.length(); i++) {
      char ch = i < line.length() ? line.charAt(i) : '\n';
      // An unquoted lone `&` (`am instrument -w ... &`) ends a command as `;` does: it runs here, and its output
      // still reaches this stream while the stream is open.
      boolean end = ch == '\n' || ch == ';' || ch == '&'
          || ch == '|' && i + 1 < line.length() && line.charAt(i + 1) == '|';
      if (Character.isWhitespace(ch) || end || ch == '>' || ch == '<') {
        String fd = null;
        if (ch == '>' && word != null && word.toString().matches("[0-9]")) {
          fd = word.toString();
          word = null;
        }
        if (word != null) {
          String w = word.toString();
          if (discardNext) discardNext = false;
          else if (redirectNext) c.redirect = w;
          else {
            if (star) c.patterns.set(c.args.size());
            c.args.add(w);
          }
          redirectNext = false;
          word = null;
          star = false;
        }
        // `< FILE`: standard input from a file; adb's own commands only ever give </dev/null.
        if (ch == '<') discardNext = true;
        if (ch == '>') {
          boolean twice = i + 1 < line.length() && line.charAt(i + 1) == '>';
          if (twice) i++;
          if (fd != null && !fd.equals("1")) {
            // 2>/dev/null and 2>&1: there is only one output stream here.
            if (i + 1 < line.length() && line.charAt(i + 1) == '&') i += 2;
            else discardNext = true;
          } else {
            c.append = twice;
            redirectNext = true;
          }
        }
        if (end) {
          boolean doubled = i + 1 < line.length() && line.charAt(i + 1) == ch;
          c.background = ch == '&' && !doubled;
          cmds.add(c);
          c = new Command();
          if ((ch == '&' || ch == '|') && doubled) {
            c.after = ch == '&' ? "&&" : "||";
            i++;
          }
        }
        continue;
      }
      if (word == null) word = new StringBuilder();
      if (ch == '\'') {
        int close = line.indexOf('\'', i + 1);
        if (close < 0) close = line.length();
        word.append(line, i + 1, close);
        i = close;
      } else if (ch == '"') {
        int j = i + 1;
        while (j < line.length() && line.charAt(j) != '"') {
          if (line.charAt(j) == '\\' && j + 1 < line.length()) j++;
          word.append(line.charAt(j++));
        }
        i = j;
      } else if (ch == '\\' && i + 1 < line.length()) {
        word.append(line.charAt(++i));
      } else {
        star |= ch == '*';
        word.append(ch);
      }
    }
    return cmds;
  }

  /**
   * The command's arguments with each file name pattern replaced by the files it matches, sorted, as sh does it (`rm -f
   * /sdcard/Pictures/shot-*.jpg`); a pattern that matches nothing stays as written. Only the last part of a path is a
   * pattern, and only `*` is one.
   */
  private List<String> expand(Command c) throws IOException {
    if (c.patterns.isEmpty()) return c.args;
    List<String> out = new ArrayList<>();
    for (int i = 0; i < c.args.size(); i++) {
      String a = c.args.get(i);
      int slash = a.lastIndexOf('/');
      String dir = slash < 0 ? "" : a.substring(0, slash + 1);
      Path in = !c.patterns.get(i) || i == 0 || dir.contains("*") ? null : Paths.host(dir.isEmpty() ? "." : dir, cwd);
      List<String> found = new ArrayList<>();
      if (in != null && Files.isDirectory(in)) {
        String name = a.substring(slash + 1);
        java.util.regex.Pattern like = java.util.regex.Pattern.compile(
            java.util.Arrays.stream(name.split("\\*", -1)).map(java.util.regex.Pattern::quote).collect(java.util.stream.Collectors.joining(".*")));
        try (java.util.stream.Stream<Path> files = Files.list(in)) {
          files.map(f -> f.getFileName().toString())
              .filter(f -> like.matcher(f).matches() && (name.startsWith(".") || !f.startsWith(".")))
              .sorted().forEach(f -> found.add(dir + f));
        }
      }
      if (found.isEmpty()) out.add(a);
      else out.addAll(found);
    }
    return out;
  }

  // ---------------------------------------------------------------- commands

  private static final int EXIT = Integer.MIN_VALUE;

  private int exec(List<String> a) throws Exception {
    // Leading NAME=VALUE assignments and `exec` change nothing here.
    while (!a.isEmpty() && (a.get(0).matches("[A-Za-z_][A-Za-z0-9_]*=.*") || a.get(0).equals("exec"))) a = a.subList(1, a.size());
    if (a.isEmpty()) return 0;
    String cmd = a.get(0);
    List<String> args = a.subList(1, a.size());
    switch (cmd) {
      case "export", "true", ":", "set", "stty", "umask", "unset" -> {
        return 0;
      }
      case "false" -> {
        return 1;
      }
      case "exit" -> {
        return EXIT;
      }
      case "echo" -> {
        boolean newline = !(args.size() > 0 && args.get(0).equals("-n"));
        print(String.join(" ", newline ? args : args.subList(1, args.size())) + (newline ? "\n" : ""));
        return 0;
      }
      case "sleep" -> {
        long ms = (long) (Double.parseDouble(args.isEmpty() ? "0" : args.get(0)) * 1000);
        // A browser tab's shell (runForTab) gives up on a command after a minute: its sleep never outlives that.
        if (tabDeadline != 0) ms = Math.max(0, Math.min(ms, (tabDeadline - System.nanoTime()) / 1_000_000));
        Thread.sleep(ms);
        return 0;
      }
      case "id" -> {
        print("uid=0(root) gid=0(root) groups=0(root) context=u:r:su:s0\n");
        return 0;
      }
      case "whoami" -> {
        print("root\n");
        return 0;
      }
      case "uname" -> {
        print(args.contains("-a") ? "Linux localhost " + KERNEL_VERSION + "-apksim #1 SMP PREEMPT " + System.getProperty("os.arch") + " Toybox\n"
            : args.contains("-m") ? (HostOs.apkAbi().equals("x86_64") ? "x86_64" : "aarch64") + "\n" : "Linux\n");
        return 0;
      }
      case "pwd" -> {
        print(cwd + "\n");
        return 0;
      }
      case "cd" -> {
        String to = Paths.normalize(args.isEmpty() ? "/" : args.get(0), cwd);
        if (!Paths.isDir(to)) {
          print("cd: " + to + ": No such file or directory\n");
          return 1;
        }
        cwd = to;
        return 0;
      }
      case "getprop" -> {
        return getprop(args);
      }
      case "setprop" -> {
        if (args.size() < 2) return usage("setprop NAME VALUE");
        SET_PROPS.put(args.get(0), args.get(1));
        return 0;
      }
      case "input" -> {
        return input(args);
      }
      case "am" -> {
        return am(args);
      }
      case "pm" -> {
        return pm(args);
      }
      case "wm" -> {
        return wm(args);
      }
      case "settings" -> {
        return settings(args);
      }
      case "cmd" -> {
        return cmd(args);
      }
      case "monkey" -> {
        return monkey(args);
      }
      case "appops" -> {
        return appops(args);
      }
      case "logcat" -> {
        return logcat(args);
      }
      case "log" -> {
        return log(args);
      }
      case "screencap" -> {
        return screencap(args);
      }
      case "screenrecord" -> {
        return screenrecord(args);
      }
      case "perfetto" -> {
        return perfetto(args);
      }
      case "atrace" -> {
        return atrace(args);
      }
      case "uiautomator" -> {
        return uiautomator(args);
      }
      case "run-as" -> {
        if (args.isEmpty()) return usage("run-as PACKAGE [COMMAND...]");
        if (!args.get(0).equals(pkg())) {
          print("run-as: unknown package: " + args.get(0) + "\n");
          return 1;
        }
        int i = 1;
        if (i + 1 < args.size() && args.get(i).equals("--user")) i += 2;
        String saved = cwd;
        cwd = "/data/data/" + pkg();
        try {
          return i < args.size() ? exec(new ArrayList<>(args.subList(i, args.size()))) : 0;
        } finally {
          cwd = saved;
        }
      }
      case "pidof" -> {
        if (args.contains(pkg()) && !Host.appStopped) {
          print(ProcessHandle.current().pid() + "\n");
          return 0;
        }
        return 1;
      }
      case "ps" -> {
        // `ps -A -o pid=` (toybox: a column with an empty title, no header line): the ids only.
        int o = args.indexOf("-o");
        if (o >= 0 && o + 1 < args.size() && args.get(o + 1).matches("(pid|PID)=?")) {
          if (!args.get(o + 1).endsWith("=")) print("  PID\n");
          print(String.format("%5d%n", ProcessHandle.current().pid()));
          for (Jobs.Job j : Jobs.all()) print(String.format("%5d%n", j.pid()));
          return 0;
        }
        print("USER            PID   PPID     VSZ    RSS WCHAN            ADDR S NAME\n");
        long rss = Runtime.getRuntime().totalMemory() >> 10;
        print(String.format("u0_a100      %6d      1       0 %6d 0                   0 S %s%n", ProcessHandle.current().pid(), rss, pkg()));
        for (Jobs.Job j : Jobs.all()) {
          print(String.format("shell        %6d      1       0      0 0                   0 S %s%n", j.pid(), j.argv().get(0)));
        }
        return 0;
      }
      case "ls" -> {
        return ls(args);
      }
      case "cat" -> {
        int status = 0;
        for (String f : args) {
          byte[] proc = Jobs.procFile(Paths.normalize(f, cwd));
          // /proc/uptime: seconds since boot and idle seconds, by the device's clock.
          if (proc == null && Paths.normalize(f, cwd).equals("/proc/uptime")) {
            proc = String.format(java.util.Locale.ROOT, "%.2f 0.00%n", android.os.SystemClock.elapsedRealtime() / 1000.0).getBytes(StandardCharsets.UTF_8);
          }
          if (proc != null) {
            out.write(proc);
            continue;
          }
          Path p = Paths.host(f, cwd);
          if (p == null || !Files.isRegularFile(p)) {
            print("cat: " + f + ": No such file or directory\n");
            status = 1;
          } else {
            Files.copy(p, out);
          }
        }
        return status;
      }
      case "test", "[" -> {
        List<String> w = new ArrayList<>(args);
        if (cmd.equals("[") && !w.isEmpty() && w.get(w.size() - 1).equals("]")) w.remove(w.size() - 1);
        return test(w) ? 0 : 1;
      }
      case "printf" -> {
        if (args.isEmpty()) return usage("printf FORMAT [ARGUMENT...]");
        print(printf(args.get(0), args.subList(1, args.size())));
        return 0;
      }
      case "mv" -> {
        List<String> files = new ArrayList<>(args);
        files.removeIf(o -> o.startsWith("-") && o.length() > 1);
        if (files.size() != 2) return usage("mv [-f] SOURCE DEST");
        Path from = Paths.host(files.get(0), cwd);
        Path to = Paths.host(files.get(1), cwd);
        if (from == null || !Files.exists(from)) {
          print("mv: bad '" + files.get(0) + "': No such file or directory\n");
          return 1;
        }
        if (to == null) {
          print("mv: '" + files.get(1) + "': Read-only file system\n");
          return 1;
        }
        if (Files.isDirectory(to)) to = to.resolve(from.getFileName());
        Files.move(from, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return 0;
      }
      case "stat" -> {
        return stat(args);
      }
      case "kill" -> {
        return kill(args);
      }
      case "rm" -> {
        return rm(args);
      }
      case "mkdir" -> {
        int status = 0;
        for (String f : args) {
          if (f.startsWith("-")) continue;
          Path p = Paths.host(f, cwd);
          if (p == null) {
            if (!Paths.isDir(Paths.normalize(f, cwd))) {
              print("mkdir: '" + f + "': Read-only file system\n");
              status = 1;
            }
            continue;
          }
          Files.createDirectories(p);
        }
        return status;
      }
      case "touch" -> {
        for (String f : args) {
          Path p = Paths.host(f, cwd);
          if (p == null) continue;
          if (Files.exists(p)) Files.setLastModifiedTime(p, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
          else Files.createFile(p);
        }
        return 0;
      }
      case "dumpsys" -> {
        return dumpsys(args);
      }
      case "svc" -> {
        // svc bluetooth|wifi|data enable|disable (Bluetooth, Radios); svc's other services (power, usb...) are not here.
        if (args.size() == 2 && args.get(0).equals("bluetooth") && args.get(1).matches("enable|disable")) {
          return bluetooth(args.get(1).equals("enable"));
        }
        if (args.size() == 2 && args.get(0).matches("wifi|data") && args.get(1).matches("enable|disable")) {
          return reply(control("network", args.get(0).equals("wifi") ? "wifi" : "cellular", args.get(1).equals("enable") ? "on" : "off"), false);
        }
        if (!args.isEmpty() && args.get(0).matches("bluetooth|wifi|data")) return usage("svc " + args.get(0) + " enable|disable");
        return unsupported("svc " + String.join(" ", args) + " (only svc bluetooth|wifi|data enable|disable)");
      }
      case "apksim" -> {
        // Any control command, as `ctl.py` or `drive.py` would send it: `adb shell apksim rotate left`.
        if (args.isEmpty()) return usage("apksim CONTROL-COMMAND [ARGS...] (see docs/internals/control-commands.md)");
        String r = control(args.toArray(new String[0]));
        // viewtree's lines, joined for the one-line control reply, are lines again here.
        if (args.get(0).equals("viewtree") && args.size() == 1) r = r.replace("; ", "\n");
        return reply(r, true);
      }
      case "content" -> {
        return content(args);
      }
      default -> {
        print("/system/bin/sh: " + cmd + ": inaccessible or not found\n");
        return 127;
      }
    }
  }

  private int getprop(List<String> args) throws IOException {
    Map<String, String> props = props();
    if (args.isEmpty()) {
      for (Map.Entry<String, String> e : props.entrySet()) print("[" + e.getKey() + "]: [" + e.getValue() + "]\n");
    } else {
      print(props.getOrDefault(args.get(0), args.size() > 1 ? args.get(1) : "") + "\n");
    }
    return 0;
  }

  /** What `getprop` reports: enough for adb, Android Studio and scripts to recognise a booted, debuggable device. */
  static Map<String, String> props() {
    Map<String, String> p = new TreeMap<>();
    Device d = Device.current();
    boolean booted = app() != null;
    if (booted) {
      int api = RuntimeEnvironment.getApiLevel();
      p.put("ro.build.version.sdk", String.valueOf(api));
      p.put("ro.build.version.release", android.os.Build.VERSION.RELEASE);
      p.put("ro.build.version.release_or_codename", android.os.Build.VERSION.RELEASE);
      p.put("sys.boot_completed", "1");
      p.put("dev.bootcomplete", "1");
      p.put("persist.sys.locale", app().getResources().getConfiguration().getLocales().get(0).toLanguageTag());
      p.put("persist.sys.timezone", java.util.TimeZone.getDefault().getID());
    }
    p.put("ro.build.version.codename", "REL");
    p.put("init.svc.bootanim", booted ? "stopped" : "running");
    p.put("ro.product.manufacturer", "apksim");
    p.put("ro.product.brand", "apksim");
    p.put("ro.product.name", "apksim");
    p.put("ro.product.model", "apksim_" + d.name());
    p.put("ro.product.device", "apksim_" + d.name());
    p.put("ro.hardware", "apksim");
    p.put("ro.product.cpu.abi", HostOs.apkAbi());
    p.put("ro.product.cpu.abilist", HostOs.apkAbi());
    p.put("ro.product.cpu.abilist64", HostOs.apkAbi());
    p.put("ro.build.characteristics", d.characteristics());
    p.put("ro.sf.lcd_density", String.valueOf(Math.round(d.density() * 160)));
    p.put("ro.serialno", "apksim-" + AdbServer.port);
    p.put("ro.boot.serialno", "apksim-" + AdbServer.port);
    p.put("ro.debuggable", "1");
    p.put("ro.secure", "0");
    p.put("ro.adb.secure", "0");
    p.put("service.adb.root", "1");
    p.put("ro.build.type", "userdebug");
    p.put("ro.build.tags", "test-keys");
    p.put("ro.build.display.id", "apksim");
    p.put("ro.build.fingerprint", "apksim/apksim/apksim_" + d.name() + ":REL/apksim/1:userdebug/test-keys");
    p.put("apksim.package", String.valueOf(System.getProperty("apksim.package")));
    // An instance started as an AVD (`apksim avd`): its name where an emulator reports it, for tools that read the
    // property rather than the console, and the two by which Android Studio takes a device for a local emulator: a
    // physical one it mirrors with an agent that cannot run here ("Failed to initialize the device agent"). Only adb
    // shell sees these: an app's Build.HARDWARE and its own look at the properties are as in any launch.
    String avd = System.getProperty("apksim.avdName");
    if (avd != null && !avd.isBlank()) {
      p.put("ro.boot.qemu.avd_name", avd);
      p.put("ro.kernel.qemu.avd_name", avd);
      p.put("ro.kernel.qemu", "1");
      p.put("ro.hardware", "ranchu");
    }
    p.putAll(SET_PROPS);
    return p;
  }

  // input tap|swipe|text|keyevent: through the control commands, so they queue with the rest of the scripted input.
  private int input(List<String> a) throws Exception {
    int i = 0;
    if (i < a.size() && a.get(i).matches("touchscreen|touchpad|touchnavigation|mouse|keyboard|stylus|trackball|dpad|gamepad|joystick|rotaryencoder")) i++;
    if (i + 1 < a.size() && a.get(i).equals("-d")) i += 2;
    if (i >= a.size()) return usage("input [SOURCE] tap X Y | swipe X1 Y1 X2 Y2 [MS] | text TEXT | keyevent [--longpress] KEY...");
    String op = a.get(i);
    List<String> r = a.subList(i + 1, a.size());
    switch (op) {
      case "tap" -> {
        if (r.size() < 2) return usage("input tap X Y");
        return reply(delivered(control("tap", r.get(0), r.get(1)), 0), false);
      }
      case "swipe", "draganddrop" -> {
        if (r.size() < 4) return usage("input swipe X1 Y1 X2 Y2 [DURATION_MS]");
        // A device's swipe takes 300 ms when no duration is given; so does the control command's.
        List<String> c = new ArrayList<>(List.of("swipe"));
        c.addAll(r.subList(0, Math.min(5, r.size())));
        long ms = r.size() > 4 ? Long.parseLong(r.get(4)) : 300;
        return reply(delivered(control(c.toArray(new String[0])), ms), false);
      }
      case "text" -> {
        if (r.isEmpty()) return usage("input text TEXT");
        // As on a device: %s is a space (adb strips the quoting a real space would need).
        return reply(control("type", String.join(" ", r).replace("%s", " ")), false);
      }
      case "keyevent", "keycombination" -> {
        int status = 0;
        for (String k : r) {
          if (k.startsWith("--")) continue;
          if (k.equals("-t")) continue;
          status |= key(k);
        }
        return status;
      }
      default -> {
        print("Error: Unknown command: " + op + "\n");
        return 1;
      }
    }
  }

  /**
   * As a device's `input tap|swipe` returns once its events are injected (a swipe after its duration): waits until the
   * Host has dispatched all queued input, so a tool that takes a screenshot or reads the UI next sees the finger lifted.
   */
  private static String delivered(String reply, long ms) throws Exception {
    if (!reply.equals("ok") || Looper.getMainLooper().isCurrentThread()) return reply;
    long end = System.nanoTime() + (ms + 10_000L) * 1_000_000L;
    while (Boolean.TRUE.equals(onMain(Host::inputQueued))) {
      if (System.nanoTime() > end) return "error: input still queued after " + (ms + 10_000L) + " ms";
      Thread.sleep(4);
    }
    return reply;
  }

  private int key(String k) throws Exception {
    String name = k.toUpperCase(Locale.ROOT);
    // A key code (`input keyevent 66`), as adb tools send them, by its name: the control command takes names.
    if (name.matches("\\d+")) name = KeyEvent.keyCodeToString(Integer.parseInt(name));
    if (name.startsWith("KEYCODE_")) name = name.substring(8);
    // KEYCODE_0..9 (codes 7..16) are the digit keys, not key codes 0..9 nor Back and Home below.
    if (name.matches("\\d")) return reply(control("key", name), false);
    switch (name) {
      case "BACK" -> {
        return reply(control("back"), false);
      }
      case "HOME" -> {
        return reply(control("home"), false);
      }
      case "SLEEP" -> {
        return reply(quiet(control("lock")), false);
      }
      case "WAKEUP" -> {
        return reply(quiet(control("unlock")), false);
      }
      case "POWER" -> {
        String r = control("lock");
        if (r.startsWith("already")) r = control("unlock");
        return reply(quiet(r), false);
      }
      case "MENU" -> {
        // The classic "unlock the screen" key; with the screen on, it is the menu key.
        String r = control("unlock");
        return r.equals("not hidden") ? reply(control("key", "MENU"), false) : reply(quiet(r), false);
      }
      default -> {
        return reply(control("key", name), false);
      }
    }
  }

  private static String quiet(String reply) {
    return reply.startsWith("already") || reply.equals("not hidden") ? "ok" : reply;
  }

  /** The last receiver of an ordered broadcast: what `am broadcast` prints once the receivers are done. */
  private static final class ResultReceiver extends android.content.BroadcastReceiver {
    private final CompletableFuture<String> result;

    ResultReceiver(CompletableFuture<String> result) {
      this.result = result;
    }

    @Override
    public void onReceive(android.content.Context context, Intent intent) {
      String data = getResultData();
      android.os.Bundle extras = getResultExtras(false);
      result.complete("result=" + getResultCode() + (data != null ? ", data=\"" + data + "\"" : "")
          + (extras != null && !extras.isEmpty() ? ", extras: " + extras : ""));
    }

    // Robolectric's instrumented BroadcastReceiver has this, but javac does not see it (synthetic) and asks an abstract
    // class's subclass for it; what it returns is the field Robolectric added.
    public Object $$robo$getData() {
      try {
        return android.content.BroadcastReceiver.class.getField("__robo_data__").get(this);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /** pm install sessions: id -> the folder their APK is written into. */
  private static final Map<Integer, Path> SESSIONS = new ConcurrentHashMap<>();
  private static final AtomicInteger SESSION_IDS = new AtomicInteger(1000);

  /** The sessions made with -g (`adb install -g`). */
  private static final java.util.Set<Integer> GRANTING = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /** -g, alone or as adb passes it on: `pm install -r -t -g`. */
  private static boolean grantsAll(List<String> args) {
    return args.contains("-g") || args.contains("--grant-runtime-permissions");
  }

  /**
   * `adb install -g` of the running app's own APK: every runtime permission its manifest asks for is granted, now and
   * for its next activity. Any other package it can install here is an instrumentation, which runs in the app's process.
   */
  private void grantRuntime(Path apk) throws Exception {
    String pkg = System.getProperty("apksim.package");
    if (!Splits.packageAndSplit(apk)[0].equals(pkg)) return;
    List<String> names = onMain(() -> {
      List<String> all = InstallState.granted(app(), true);
      all.removeAll(InstallState.granted(app(), false));
      return all;
    });
    if (names.isEmpty()) return;
    List<String> c = new ArrayList<>(List.of("permission", "grant"));
    c.addAll(names);
    control(c.toArray(new String[0]));
  }

  /** Copies SIZE bytes of standard input (all of it when SIZE is -1) into FILE: an APK streamed by `adb install`. */
  private void receive(Path file, long size) throws IOException {
    try (OutputStream o = Files.newOutputStream(file)) {
      byte[] buf = new byte[64 * 1024];
      long left = size < 0 ? Long.MAX_VALUE : size;
      while (left > 0) {
        int n = in.read(buf, 0, (int) Math.min(buf.length, left));
        if (n < 0) break;
        o.write(buf, 0, n);
        left -= n;
      }
    }
  }

  /** am instrument [-w] [-r] [-e KEY VALUE]... PKG/CLASS: see LiveInstrumentation. */
  private int instrument(List<String> a) throws Exception {
    boolean await = false;
    boolean raw = false;
    android.os.Bundle args = new android.os.Bundle();
    String target = null;
    for (int i = 0; i < a.size(); i++) {
      String o = a.get(i);
      switch (o) {
        case "-w" -> await = true;
        case "-r" -> raw = true;
        case "-e" -> {
          if (i + 2 >= a.size()) return usage("am instrument [-w] [-r] [-e KEY VALUE] PKG/CLASS");
          args.putString(a.get(i + 1), a.get(i + 2));
          i += 2;
        }
        case "-p", "--user", "--abi" -> i++;
        default -> {
          if (o.startsWith("-")) continue;  // --no-window-animation, --no-hidden-api-checks and the like
          target = o;
        }
      }
    }
    if (target == null) return usage("am instrument [-w] [-r] [-e KEY VALUE] PKG/CLASS");
    return LiveInstrumentation.start(target, args, raw, await, out, gone);
  }

  /** Held by a thread's `am broadcast` from its send to its result. */
  private static final java.util.concurrent.locks.ReentrantLock BROADCASTS = new java.util.concurrent.locks.ReentrantLock();

  // am start|broadcast|startservice|force-stop
  private int am(List<String> a) throws Exception {
    if (a.isEmpty()) return usage("am start|broadcast|startservice|force-stop ...");
    String op = a.get(0);
    switch (op) {
      case "start", "start-activity" -> {
        Parsed p = intent(a.subList(1, a.size()));
        if (p == null) return 1;
        Intent in = p.intent;
        print("Starting: " + describe(in) + "\n");
        if (!p.onlyView() && Restarts.startAfterClear(in, pkg())) {
          if (p.wait) print("Status: ok\nLaunchState: COLD\nActivity: " + pkg() + "\nTotalTime: 0\nWaitTime: 0\nComplete\n");
          return 0;
        }
        long t0 = System.nanoTime();
        String r;
        if (p.onlyView()) {
          // A plain deep link is the `open URL` control command.
          r = control("open", in.getDataString());
          if (r.startsWith("no activity")) r = "Error: Activity not started, unable to resolve " + describe(in);
        } else {
          r = start(in);
        }
        if (r.startsWith("Error")) {
          print(r + "\n");
          return 1;
        }
        if (p.wait) {
          String target = r.startsWith("opening in ") ? r.substring(11) : r;
          awaitLaunched(target);
          long ms = (System.nanoTime() - t0) / 1_000_000;
          print("Status: ok\nLaunchState: WARM\nActivity: " + target + "\nTotalTime: " + ms + "\nWaitTime: " + ms + "\nComplete\n");
        }
        return 0;
      }
      case "startservice", "start-service", "start-foreground-service", "startforegroundservice" -> {
        Parsed p = intent(a.subList(1, a.size()));
        if (p == null) return 1;
        Intent in = p.intent;
        print("Starting service: " + describe(in) + "\n");
        ComponentName c = onMain(() -> app().startService(in));
        if (c == null) {
          print("Error: Not found; no service started.\n");
          return 1;
        }
        return 0;
      }
      case "broadcast" -> {
        Parsed p = intent(a.subList(1, a.size()));
        if (p == null) return 1;
        Intent in = p.intent;
        // From the main thread (UiAutomation.executeShellCommand in a test), the receivers and the result come on this
        // thread's own queue, so it is run while waiting; inside a message's dispatch it cannot be, and nothing is sent.
        boolean main = Looper.getMainLooper().isCurrentThread();
        if (main && !TestActivities.canRunMainQueue()) {
          print("Error: am broadcast from the main thread inside a message cannot wait for its result: send it from"
              + " the test body or another thread\n");
          return 1;
        }
        print("Broadcasting: " + describe(in) + "\n");
        // Ordered, with a result receiver, as `am broadcast` sends it: a receiver's setResultCode/setResultData come back
        // (the Android CLI asks its instrumentation server for its version and socket this way).
        // One at a time from the threads' side (issue 412): two ordered broadcasts in flight to one registered receiver
        // share its object, and Robolectric keeps the PendingResult on it, so the second finish() found "Broadcast
        // already finished" and the uncaught exception ended the app. ShadowSimBroadcastReceiver now keeps a result per
        // delivery (issue 452); the lock stays, as sends from several threads can still pair them wrongly. Not taken on the main thread, which waits by
        // running the queue a holder on another thread needs, so a main-thread broadcast overlapping a thread's is not
        // serialized; and a broadcast whose 10 s wait times out lets the next one go while it may still be in flight.
        if (!main) BROADCASTS.lock();
        String r;
        try {
          CompletableFuture<String> result = new CompletableFuture<>();
          onMain(() -> {
            // `am broadcast` here reaches this app only (RemoteBroadcasts): each app under `apksim os` has its own shell.
            RemoteBroadcasts.locally(() -> app().sendOrderedBroadcast(in, null, new ResultReceiver(result), null, 0, null, null));
            return null;
          });
          if (main) TestActivities.runMainQueueUntil(result::isDone, TimeUnit.SECONDS.toNanos(10));
          try {
            r = result.get(main ? 0 : 10, TimeUnit.SECONDS);
          } catch (java.util.concurrent.TimeoutException e) {
            r = "result=0";
          }
        } finally {
          if (!main) BROADCASTS.unlock();
        }
        print("Broadcast completed: " + r + "\n");
        return 0;
      }
      case "instrument" -> {
        return instrument(a.subList(1, a.size()));
      }
      case "force-stop", "stop-app" -> {
        // The app is this process and the device: its activities go, and the device goes on answering (Host.stopApp).
        // Any other package (a tool's helper APK) has no process here: stopped already.
        String target = a.get(a.size() - 1);
        if (a.size() < 2 || target.startsWith("-")) return usage("am " + op + " PACKAGE");
        if (target.equals(pkg()) && !TestActivities.testRun()) {
          String r = control("stop-app");
          if (!r.equals("ok")) {
            print("Error: " + r + "\n");
            return 1;
          }
        }
        return 0;
      }
      case "kill", "kill-all" -> {
        // Only a background process is killed by these, and the app's is the device's.
        return 0;
      }
      case "get-current-user" -> {
        print("0\n");
        return 0;
      }
      default -> {
        print("Error: Unknown command: " + op + "\n");
        return 1;
      }
    }
  }

  /**
   * `am start -W` returns once the launched activity is on screen (a device waits for its first frame): the target
   * (`pkg/.Class` or a bare class name) is the top of the stack and resumed, and a frame has been drawn since. Before,
   * a tool that tapped right after `-W` could tap before a slow first composition and lose the tap. Not from the main
   * thread (a test's own `am start`): the launch cannot progress while it waits there. Gives up silently after 3 s
   * (an activity that redirects or finishes).
   */
  private void awaitLaunched(String target) throws InterruptedException {
    if (Looper.getMainLooper().isCurrentThread() || TestActivities.testRun()) return;
    int slash = target.indexOf('/');
    String cls = slash >= 0 ? target.substring(slash + 1) : target;
    if (cls.startsWith(".")) cls = pkg() + cls;
    cls = AppInfo.activityClass(cls);
    String want = cls + "=resumed";
    long deadline = System.nanoTime() + 3_000_000_000L, frameDeadline = 0;
    long drawn = -1;
    while (System.nanoTime() < deadline) {
      String stack = control("stack");
      if (stack.equals(want) || stack.startsWith(want + ";")) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("frames=(\\d+)").matcher(control("stats"));
        long frames = m.find() ? Long.parseLong(m.group(1)) : -1;
        if (frames < 0) return;
        if (drawn < 0) {
          drawn = frames;
          frameDeadline = System.nanoTime() + 300_000_000L;  // an idle screen may draw nothing more
        }
        if (frames >= drawn + 2 || System.nanoTime() > frameDeadline) return;
      } else {
        drawn = -1;
      }
      Thread.sleep(10);
    }
  }

  /** Starts an activity of the app (bringing it back from home or lock first), as `am start` does. */
  private String start(Intent in) throws Exception {
    String pkg = pkg();
    if (in.getComponent() != null && !in.getComponent().getPackageName().equals(pkg)) {
      return "Error: Activity class {" + in.getComponent().flattenToShortString() + "} does not exist.";
    }
    if (in.getComponent() == null && in.getPackage() == null) in.setPackage(pkg);
    ResolveInfo ri = onMain(() -> app().getPackageManager().resolveActivity(in, 0));
    if (ri == null || ri.activityInfo == null) return "Error: Activity not started, unable to resolve " + describe(in);
    control("resume");
    String target = ri.activityInfo.packageName + "/" + ri.activityInfo.name;
    // (An alias counts as its targetActivity, as a device's ActivityRecord.mActivityComponent does.)
    if (AppInfo.activityClass(ri.activityInfo.name).equals(control("activity")) && in.getData() == null && in.getExtras() == null
        && (in.getFlags() & ~Intent.FLAG_ACTIVITY_NEW_TASK) == 0) {
      // As on a device, launching what is already running brings it to the front instead of stacking a copy.
      print("Warning: Activity not started, its current task has been brought to the front\n");
      return target;
    }
    in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    onMain(() -> {
      app().startActivity(in);
      return null;
    });
    return target;
  }

  private static final class Parsed {
    Intent intent = new Intent();
    boolean wait;
    boolean brief;  // --brief, resolve-activity's
    boolean other;  // anything beyond -a VIEW -d URL

    boolean onlyView() {
      return !other && Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null && intent.getComponent() == null
          && intent.getType() == null;
    }
  }

  /** am's intent arguments: -a -d -t -c -n -p -f, --es/--ez/--ei/--el/--ef/--eu/--esn extras, a few flags, a trailing URI or package. */
  private Parsed intent(List<String> a) throws IOException {
    Parsed p = new Parsed();
    Intent in = p.intent;
    String data = null;
    String type = null;
    for (int i = 0; i < a.size(); i++) {
      String o = a.get(i);
      String v = i + 1 < a.size() ? a.get(i + 1) : null;
      try {
        switch (o) {
          case "-a" -> in.setAction(a.get(++i));
          case "-d" -> data = a.get(++i);
          case "-t" -> type = a.get(++i);
          case "-c" -> {
            in.addCategory(a.get(++i));
            p.other = true;
          }
          case "-n" -> {
            ComponentName c = ComponentName.unflattenFromString(a.get(++i));
            if (c == null) throw new IllegalArgumentException("Bad component name: " + v);
            in.setComponent(c);
          }
          case "-p" -> {
            in.setPackage(a.get(++i));
            p.other = true;
          }
          case "-f" -> {
            in.setFlags(Integer.decode(a.get(++i)));
            p.other = true;
          }
          case "-e", "--es" -> {
            in.putExtra(a.get(i + 1), a.get(i + 2));
            i += 2;
            p.other = true;
          }
          case "--esn" -> {
            in.putExtra(a.get(++i), (String) null);
            p.other = true;
          }
          case "--ez" -> {
            in.putExtra(a.get(i + 1), Boolean.parseBoolean(a.get(i + 2)) || a.get(i + 2).equals("1"));
            i += 2;
            p.other = true;
          }
          case "--ei" -> {
            in.putExtra(a.get(i + 1), Integer.decode(a.get(i + 2)));
            i += 2;
            p.other = true;
          }
          case "--el" -> {
            in.putExtra(a.get(i + 1), Long.decode(a.get(i + 2)));
            i += 2;
            p.other = true;
          }
          case "--ef" -> {
            in.putExtra(a.get(i + 1), Float.parseFloat(a.get(i + 2)));
            i += 2;
            p.other = true;
          }
          case "--ed" -> {
            in.putExtra(a.get(i + 1), Double.parseDouble(a.get(i + 2)));
            i += 2;
            p.other = true;
          }
          case "--eu" -> {
            in.putExtra(a.get(i + 1), Uri.parse(a.get(i + 2)));
            i += 2;
            p.other = true;
          }
          case "--ecn" -> {
            in.putExtra(a.get(i + 1), ComponentName.unflattenFromString(a.get(i + 2)));
            i += 2;
            p.other = true;
          }
          case "--activity-clear-top" -> in.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
          case "--activity-single-top" -> in.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
          case "--activity-new-task" -> in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
          case "--activity-clear-task" -> in.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
          case "--activity-no-history" -> in.addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY);
          case "--activity-reorder-to-front" -> in.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
          case "-W" -> p.wait = true;
          case "--brief" -> p.brief = true;
          // --splashscreen-show-icon: Android Studio's Run sends it.
          case "-S", "-D", "-N", "--splashscreen-show-icon", "--receiver-foreground", "--receiver-registered-only", "--track-allocation", "--streaming" -> {
            // Restart, debugger and profiler options: nothing to do here.
          }
          case "--user", "-R", "-P", "--start-profiler", "--sampling", "--attach-agent", "--display", "--windowingMode",
              "--activityType", "--task", "--receiver-permission" -> i++;
          default -> {
            if (o.startsWith("-")) {
              print("Error: Unknown option: " + o + "\n");
              return null;
            }
            if (o.startsWith("intent:") || o.startsWith("#Intent")) {
              Intent parsed = Intent.parseUri(o, Intent.URI_INTENT_SCHEME);
              if (in.getAction() != null) parsed.setAction(in.getAction());
              p.intent = in = parsed;
              p.other = true;
            } else if (o.contains(":")) {
              data = o;
            } else {
              in.setPackage(o);
              p.other = true;
            }
          }
        }
      } catch (IndexOutOfBoundsException | NumberFormatException | java.net.URISyntaxException e) {
        print("Error: bad argument for " + o + ": " + e.getMessage() + "\n");
        return null;
      }
    }
    if (data != null && type != null) in.setDataAndType(Uri.parse(data), type);
    else if (data != null) in.setData(Uri.parse(data));
    else if (type != null) in.setType(type);
    return p;
  }

  private static String describe(Intent in) {
    StringBuilder b = new StringBuilder("Intent { ");
    if (in.getAction() != null) b.append("act=").append(in.getAction()).append(' ');
    if (in.getCategories() != null) b.append("cat=").append(in.getCategories()).append(' ');
    if (in.getDataString() != null) b.append("dat=").append(in.getDataString()).append(' ');
    if (in.getType() != null) b.append("typ=").append(in.getType()).append(' ');
    if (in.getFlags() != 0) b.append("flg=0x").append(Integer.toHexString(in.getFlags())).append(' ');
    if (in.getPackage() != null) b.append("pkg=").append(in.getPackage()).append(' ');
    if (in.getComponent() != null) b.append("cmp=").append(in.getComponent().flattenToShortString()).append(' ');
    if (in.getExtras() != null) b.append("(has extras) ");
    return b.append('}').toString();
  }

  private int pm(List<String> a) throws Exception {
    if (a.isEmpty()) return usage("pm list packages | path PKG | grant PKG PERM | revoke PKG PERM | clear PKG");
    String pkg = pkg();
    String apk = System.getProperty("apksim.apk");
    switch (a.get(0)) {
      case "list" -> {
        String what = a.size() > 1 ? a.get(1) : "";
        if (what.equals("packages")) {
          boolean files = false;
          boolean systemOnly = false;
          String filter = null;
          for (int i = 2; i < a.size(); i++) {
            String o = a.get(i);
            if (o.equals("-f")) files = true;
            else if (o.equals("-s")) systemOnly = true;
            else if (o.equals("--user")) i++;
            else if (!o.startsWith("-")) filter = o;
          }
          if (!systemOnly && (filter == null || pkg.contains(filter))) print("package:" + (files ? apk + "=" : "") + pkg + "\n");
          for (Packages.Installed p : Packages.all()) {
            if (!systemOnly && (filter == null || p.pkg().contains(filter))) print("package:" + (files ? p.apk() + "=" : "") + p.pkg() + "\n");
          }
          return 0;
        }
        if (what.equals("instrumentation")) {
          for (Packages.Installed p : Packages.all()) {
            if (p.instrumentation() == null) continue;
            print("instrumentation:" + p.pkg() + "/" + p.instrumentation() + " (target=" + p.target() + ")\n");
          }
          return 0;
        }
        if (what.equals("users")) {
          print("Users:\n\tUserInfo{0:Owner:c13} running\n");
          return 0;
        }
        if (what.equals("features")) {
          // What hasSystemFeature answers true for (SystemFeatures: the device's defaults and --feature), as pm prints it.
          for (String f : onMain(SystemFeatures::present)) print("feature:" + f + "\n");
          return 0;
        }
        if (what.equals("libraries") || what.equals("permissions") || what.equals("instrumentation")) return 0;
        print("Error: unknown list type '" + what + "'\n");
        return 1;
      }
      case "has-feature" -> {
        // cmd package has-feature NAME [VERSION]: `true` or `false`, and the exit status says the same.
        if (a.size() < 2) return usage("pm has-feature NAME");
        boolean has = onMain(SystemFeatures::present).contains(a.get(1));
        print(has + "\n");
        return has ? 0 : 1;
      }
      case "path" -> {
        if (a.size() > 1 && a.get(a.size() - 1).equals(pkg)) {
          print("package:" + apk + "\n");
          for (Path split : Splits.splitPaths()) print("package:" + split + "\n");  // a set of splits: each, as a device lists them
          return 0;
        }
        Packages.Installed p = a.size() > 1 ? Packages.get(a.get(a.size() - 1)) : null;
        if (p != null) {
          print("package:" + p.apk() + "\n");
          return 0;
        }
        return 1;
      }
      case "install" -> {
        // pm install [-r -t -g -d ...] PATH, or pm install -S SIZE (the APK on standard input).
        long size = -1;
        boolean grant = grantsAll(a);
        String path = null;
        for (int i = 1; i < a.size(); i++) {
          String o = a.get(i);
          if (o.equals("-S")) size = Long.parseLong(a.get(++i));
          else if (o.equals("-i") || o.equals("--user") || o.equals("--install-location") || o.equals("--abi") || o.equals("-p")) i++;
          else if (!o.startsWith("-")) path = o;
        }
        Path file;
        boolean temp = false;
        if (size >= 0) {
          file = Files.createTempFile("adb-install", ".apk");
          temp = true;
          receive(file, size);
        } else {
          file = path == null ? null : Paths.host(path, cwd);
          if (file == null || !Files.isRegularFile(file)) {
            print("Failure [INSTALL_FAILED_INVALID_URI: " + path + "]\n");
            return 1;
          }
        }
        try {
          String r = Packages.install(file);
          if (grant && r.equals("Success")) grantRuntime(file);
          print(r + "\n");
          return r.equals("Success") ? 0 : 1;
        } finally {
          if (temp) Files.deleteIfExists(file);
        }
      }
      case "install-create" -> {
        int id = SESSION_IDS.incrementAndGet();
        Path dir = Files.createTempDirectory("adb-session");
        SESSIONS.put(id, dir);
        if (grantsAll(a)) GRANTING.add(id);
        print("Success: created install session [" + id + "]\n");
        return 0;
      }
      case "install-write" -> {
        // pm install-write [-S SIZE] SESSION NAME PATH|-
        long size = -1;
        List<String> rest = new ArrayList<>();
        for (int i = 1; i < a.size(); i++) {
          if (a.get(i).equals("-S")) size = Long.parseLong(a.get(++i));
          else rest.add(a.get(i));
        }
        Path dir = rest.isEmpty() ? null : SESSIONS.get(Integer.parseInt(rest.get(0)));
        if (dir == null || rest.size() < 2) {
          print("Error: invalid session\n");
          return 1;
        }
        String name = rest.get(1).replace('/', '_');
        if (!name.endsWith(".apk")) name += ".apk";
        Path to = dir.resolve(name);
        if (rest.size() < 3 || rest.get(2).equals("-")) {
          receive(to, size);
        } else {
          Path from = Paths.host(rest.get(2), cwd);
          if (from == null || !Files.isRegularFile(from)) {
            print("Error: Unable to open file: " + rest.get(2) + "\n");
            return 1;
          }
          Files.copy(from, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        print("Success: streamed " + Files.size(to) + " bytes\n");
        return 0;
      }
      case "install-commit" -> {
        Path dir = a.size() > 1 ? SESSIONS.remove(Integer.parseInt(a.get(1))) : null;
        if (dir == null) {
          print("Error: invalid session\n");
          return 1;
        }
        try (Stream<Path> files = Files.list(dir)) {
          List<Path> apks = files.sorted().toList();
          String r = apks.size() == 1 ? Packages.install(apks.get(0)) : Packages.installSplits(apks);
          if (GRANTING.remove(Integer.valueOf(a.get(1))) && r.equals("Success")) grantRuntime(apks.get(0));
          print(r + "\n");
          return r.equals("Success") ? 0 : 1;
        } finally {
          Storage.deleteTree(dir);
        }
      }
      case "install-abandon", "install-destroy" -> {
        Path dir = a.size() > 1 ? SESSIONS.remove(Integer.parseInt(a.get(1))) : null;
        if (dir != null) {
          Storage.deleteTree(dir);
          GRANTING.remove(Integer.valueOf(a.get(1)));
        }
        print("Success\n");
        return 0;
      }
      case "uninstall" -> {
        String which = a.get(a.size() - 1);
        if (which.equals(pkg)) {
          print("Failure [DELETE_FAILED_INTERNAL_ERROR: " + pkg + " is the app this instance runs]\n");
          return 1;
        }
        if (!LiveInstrumentation.canUninstall(which)) {
          print("Failure [DELETE_FAILED_INTERNAL_ERROR: " + which + " is running its instrumentation]\n");
          return 1;
        }
        boolean removed = Packages.uninstall(which);
        print(removed ? "Success\n" : "Failure [DELETE_FAILED_INTERNAL_ERROR]\n");
        return removed ? 0 : 1;
      }
      case "clear-permission-flags" -> {
        // user-set, user-fixed and the like: a grant here carries none, so there is nothing to clear.
        return a.size() < 4 ? usage("pm clear-permission-flags [--user USER] PACKAGE PERMISSION FLAG...") : 0;
      }
      case "grant", "revoke" -> {
        if (a.size() < 3) return usage("pm " + a.get(0) + " PACKAGE PERMISSION");
        int i = 1;
        if (a.get(i).equals("--user")) i += 2;
        if (!a.get(i).equals(pkg)) {
          print("Exception occurred while executing '" + a.get(0) + "': java.lang.IllegalArgumentException: Unknown package: " + a.get(i) + "\n");
          return 1;
        }
        List<String> c = new ArrayList<>(List.of("permission", a.get(0)));
        c.addAll(a.subList(i + 1, a.size()));
        return reply(control(c.toArray(new String[0])), false);
      }
      case "resolve-activity" -> {
        Parsed parsed = intent(a.subList(1, a.size()));
        if (parsed == null) return 1;
        boolean brief = parsed.brief;
        // The launcher activity a device resolves, not --activity's: a home-only app has none.
        String launcher = System.getProperty("apksim.launcher");
        if (parsed.intent.getAction() != null || parsed.intent.getData() != null) {
          // An intent (-a ACTION, -d URI, -c CATEGORY): what the package manager resolves for it, the stand-in browser
          // included (issue 236). A browser's filter needs BROWSABLE, which `am start` adds for a web link.
          Intent q = parsed.intent;
          // A package restriction (-p PKG, or a trailing PKG) keeps its meaning: none but the app's own package can
          // match, and the app's is searched alone.
          String only = q.getPackage();
          if (only != null && !only.equals(pkg)) {
            print("No activity found\n");
            return 1;
          }
          ResolveInfo ri = onMain(() -> app().getPackageManager().resolveActivity(q, 0));
          if (ri == null || ri.activityInfo == null) {
            print("No activity found\n");
            return 1;
          }
          String cn = ri.activityInfo.packageName + "/" + ri.activityInfo.name;
          if (brief) print("priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n" + cn + "\n");
          else print("Activity Resolver Table:\n  " + cn + "\n");
          return 0;
        }
        if (!a.get(a.size() - 1).equals(pkg) || launcher == null) {
          print("No activity found\n");
          return 1;
        }
        if (brief) print("priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n" + pkg + "/" + launcher + "\n");
        else print("Activity Resolver Table:\n  " + pkg + "/" + launcher + "\n");
        return 0;
      }
      case "clear" -> {
        // A device kills the app's process and deletes its data, and the device stays up. Here the instance is both
        // and the app's open files would outlive a delete underneath it: it is launched again with its data emptied,
        // stopped (Restarts.clearData), and the adb device is away for the length of a launch.
        String which = a.get(a.size() - 1);
        if (!which.equals(pkg)) {
          print(Packages.installed(which) ? "Success\n" : "Failed\n");
          return Packages.installed(which) ? 0 : 1;
        }
        String why = Restarts.clearData(500);
        // As a device has it once pm answers: the app's process is gone. What is asked in the moments before the
        // relaunch sees no app, not the app on the data that is going.
        if (why == null) control("stop-app");
        if (why != null) {
          print("Failed: APKSIM_RUNNING: the app's data is in use by this instance (" + why + "); relaunch it with --fresh,"
              + " or quit it and run scripts/ctl.py erase " + pkg + "\n");
          return 1;
        }
        print("Success\n");
        return 0;
      }
      case "install-multiple" -> {
        // pm install-multiple [-r -t ...] PATH... (APKs already on the device): one session's worth.
        List<Path> apks = new ArrayList<>();
        for (int i = 1; i < a.size(); i++) {
          String o = a.get(i);
          if (o.equals("-i") || o.equals("--user") || o.equals("--install-location") || o.equals("--abi") || o.equals("-p")
              || o.equals("-S")) i++;
          else if (!o.startsWith("-")) {
            Path f = Paths.host(o, cwd);
            if (f == null || !Files.isRegularFile(f)) {
              print("Failure [INSTALL_FAILED_INVALID_URI: " + o + "]\n");
              return 1;
            }
            apks.add(f);
          }
        }
        if (apks.isEmpty()) return usage("pm install-multiple APK...");
        String r = apks.size() == 1 ? Packages.install(apks.get(0)) : Packages.installSplits(apks);
        if (grantsAll(a) && r.equals("Success")) grantRuntime(apks.get(0));
        print(r + "\n");
        return r.equals("Success") ? 0 : 1;
      }
      default -> {
        print("Unknown command: " + a.get(0) + "\n");
        return 1;
      }
    }
  }

  private int wm(List<String> a) throws IOException, InterruptedException {
    Device d = Device.current();
    String op = a.isEmpty() ? "" : a.get(0);
    switch (op) {
      case "dismiss-keyguard" -> {
        return 0;  // the device is never locked
      }
      case "size" -> {
        // wm size WxH (pixels) resizes the display as dragging the window does; reset goes back to the preset.
        if (a.size() > 1) {
          String[] wh = a.get(1).split("x");
          if (!a.get(1).equals("reset") && wh.length != 2) return usage("wm size [WxH|reset]");
          // A device's name is also its preset size (a custom one is "WxH@density"), so reset is `device NAME`.
          String r = a.get(1).equals("reset") ? control("device", d.name())
              : control("size", Math.round(Integer.parseInt(wh[0]) / d.density()) + "x" + Math.round(Integer.parseInt(wh[1]) / d.density()));
          return reply(r, false);
        }
        Device preset = Device.named(d.name());
        print("Physical size: " + preset.widthPx() + "x" + preset.heightPx() + "\n");
        if (!preset.equals(d)) print("Override size: " + d.widthPx() + "x" + d.heightPx() + "\n");
        return 0;
      }
      case "density" -> {
        if (a.size() > 1 && !a.get(1).equals("reset")) return unsupported("wm density N");
        print("Physical density: " + Math.round(d.density() * 160) + "\n");
        return 0;
      }
      default -> {
        return usage("wm size | wm density");
      }
    }
  }

  // settings get|put|delete NAMESPACE KEY [VALUE]: animator_duration_scale and font_scale are control commands;
  // anything else is written to the app's Settings provider.
  private int settings(List<String> a) throws Exception {
    int i = 0;
    if (i + 1 < a.size() && a.get(i).equals("--user")) i += 2;
    if (a.size() - i < 3) return usage("settings get|put|delete global|system|secure KEY [VALUE]");
    String op = a.get(i);
    String ns = a.get(i + 1);
    String key = a.get(i + 2);
    String value = a.size() > i + 3 ? a.get(i + 3) : null;
    if (!ns.matches("global|system|secure")) {
      print("Invalid namespace '" + ns + "'\n");
      return 1;
    }
    switch (op) {
      case "get" -> {
        String v = onMain(() -> get(ns, key));
        print((v == null ? "null" : v) + "\n");
        return 0;
      }
      case "put" -> {
        if (value == null) return usage("settings put NAMESPACE KEY VALUE");
        if (key.equals(Settings.Global.ANIMATOR_DURATION_SCALE)) return reply(control("animscale", value), false);
        if (key.equals(Settings.System.FONT_SCALE)) return reply(control("fontscale", value), false);
        if (ns.equals("global") && key.equals(Settings.Global.BLUETOOTH_ON)) return bluetooth(!value.equals("0"));
        onMain(() -> {
          put(ns, key, value);
          return null;
        });
        return 0;
      }
      case "delete" -> {
        onMain(() -> {
          put(ns, key, null);
          return null;
        });
        print("Deleted 1 rows\n");
        return 0;
      }
      default -> {
        return usage("settings get|put|delete NAMESPACE KEY [VALUE]");
      }
    }
  }

  private static String get(String ns, String key) {
    android.content.ContentResolver cr = app().getContentResolver();
    return switch (ns) {
      case "global" -> Settings.Global.getString(cr, key);
      case "system" -> Settings.System.getString(cr, key);
      default -> Settings.Secure.getString(cr, key);
    };
  }

  private static void put(String ns, String key, String value) {
    android.content.ContentResolver cr = app().getContentResolver();
    Uri uri;
    switch (ns) {
      case "global" -> {
        Settings.Global.putString(cr, key, value);
        uri = Settings.Global.getUriFor(key);
      }
      case "system" -> {
        Settings.System.putString(cr, key, value);
        uri = Settings.System.getUriFor(key);
      }
      default -> {
        Settings.Secure.putString(cr, key, value);
        uri = Settings.Secure.getUriFor(key);
      }
    }
    cr.notifyChange(uri, null);
  }

  /** `cmd SERVICE ...`: the services that have a command line above. */
  private int cmd(List<String> a) throws Exception {
    if (a.isEmpty()) return usage("cmd SERVICE ...");
    List<String> r = a.subList(1, a.size());
    switch (a.get(0)) {
      case "package" -> {
        return pm(r);
      }
      case "activity" -> {
        return am(r);
      }
      case "window" -> {
        return wm(r);
      }
      case "settings" -> {
        return settings(r);
      }
      case "input" -> {
        return input(r);
      }
      case "uimode" -> {
        // cmd uimode night yes|no
        if (r.size() >= 2 && r.get(0).equals("night")) {
          String mode = r.get(1).equals("yes") ? "dark" : r.get(1).equals("no") ? "light" : null;
          if (mode == null) return unsupported("cmd uimode night " + r.get(1));
          return reply(control("appearance", mode), false);
        }
        return usage("cmd uimode night yes|no");
      }
      case "bluetooth_manager" -> {
        // cmd bluetooth_manager enable|disable|wait-for-state:STATE_ON|STATE_OFF (switches are immediate here).
        String op = r.isEmpty() ? "" : r.get(0);
        if (op.equals("enable") || op.equals("disable")) return bluetooth(op.equals("enable"));
        if (op.startsWith("wait-for-state:")) {
          String want = op.substring("wait-for-state:".length());
          String state = onMain(() -> {
            android.bluetooth.BluetoothAdapter ad = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            return ad == null ? "none" : Bluetooth.stateName(ad.getState());
          });
          if (state.equals(want)) return 0;
          print("Error: Bluetooth is " + state + ", not " + want + "\n");
          return 1;
        }
        return usage("cmd bluetooth_manager enable|disable|wait-for-state:STATE_ON|STATE_OFF");
      }
      case "wifi" -> {
        // cmd wifi set-wifi-enabled enabled|disabled, cmd wifi status (Radios).
        if (r.size() == 2 && r.get(0).equals("set-wifi-enabled") && r.get(1).matches("enabled|disabled")) {
          return reply(control("network", "wifi", r.get(1).equals("enabled") ? "on" : "off"), false);
        }
        if (r.size() == 1 && r.get(0).equals("status")) return reply(control("network", "wifi"), true);
        return usage("cmd wifi set-wifi-enabled enabled|disabled | cmd wifi status");
      }
      case "connectivity" -> {
        // cmd connectivity airplane-mode [enable|disable]: `network offline|online`, which is what airplane mode is
        // here (Net.airplane); with no word it says which, as a device does.
        if (!r.isEmpty() && r.get(0).equals("airplane-mode")) {
          if (r.size() == 1) {
            print(dev.apksim.net.Net.airplane() ? "enabled\n" : "disabled\n");
            return 0;
          }
          if (r.size() == 2 && r.get(1).matches("enable|disable")) {
            return reply(control("network", r.get(1).equals("enable") ? "offline" : "online"), false);
          }
        }
        return usage("cmd connectivity airplane-mode [enable|disable]");
      }
      case "phone" -> {
        // cmd phone data enable|disable (Radios' mobile data).
        if (r.size() == 2 && r.get(0).equals("data") && r.get(1).matches("enable|disable")) {
          return reply(control("network", "cellular", r.get(1).equals("enable") ? "on" : "off"), false);
        }
        return usage("cmd phone data enable|disable");
      }
      case "appops" -> {
        return appops(r);
      }
      default -> {
        print("Can't find service: " + a.get(0) + "\n");
        return 1;
      }
    }
  }

  private int monkey(List<String> a) throws Exception {
    // monkey -p PKG [-c android.intent.category.LAUNCHER] 1: the usual "launch the app" incantation.
    int i = a.indexOf("-p");
    if (i < 0 || i + 1 >= a.size() || !a.get(i + 1).equals(pkg())) {
      print("** No activities found to run, monkey aborted.\n");
      return 1;
    }
    Intent in = onMain(() -> app().getPackageManager().getLaunchIntentForPackage(pkg()));
    if (in == null) {
      print("** No activities found to run, monkey aborted.\n");
      return 1;
    }
    if (Restarts.startAfterClear(in, pkg())) {
      print("Events injected: 1\n");
      return 0;
    }
    String r = start(in);
    if (r.startsWith("Error")) {
      print(r + "\n");
      return 1;
    }
    print("Events injected: 1\n");
    return 0;
  }

  // dumpsys activity [activities|top] | window [windows] | package [PKG] | alarm | jobscheduler | notification |
  // bluetooth_manager: state this process keeps, in the layout of a device's dump (Dumpsys).
  private int dumpsys(List<String> a) throws Exception {
    String service = a.isEmpty() ? "" : a.get(0);
    switch (service) {
      case "-l" -> {
        print("Currently running services:\n  activity\n  alarm\n  bluetooth_manager\n  connectivity\n  jobscheduler\n  notification\n  package\n  window\n");
        return 0;
      }
      case "activity", "a" -> {
        String sub = a.size() > 1 ? a.get(1) : "activities";
        if (sub.equals("activities") || sub.equals("top") || sub.equals("a")) {
          print(Dumpsys.activities(pkg(), sub.equals("top")));
          return 0;
        }
        print("apksim: dumpsys activity supports `activities` and `top`\n");
        return 0;
      }
      case "window", "windows" -> {
        print(Dumpsys.windows(pkg()));
        return 0;
      }
      case "package" -> {
        print(onMain(() -> Dumpsys.pkg(a.size() > 1 && !a.get(a.size() - 1).startsWith("-") && !a.get(a.size() - 1).equals("packages") ? a.get(a.size() - 1) : null, app())));
        return 0;
      }
      case "alarm" -> {
        print(onMain(() -> Dumpsys.alarms(app(), pkg())));
        return 0;
      }
      case "jobscheduler" -> {
        java.util.Set<Integer> running = new java.util.HashSet<>();
        for (String j : control("jobs").split(" ; ")) {
          java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+): .* running").matcher(j);
          if (m.find()) running.add(Integer.parseInt(m.group(1)));
        }
        print(onMain(() -> Dumpsys.jobs(app(), pkg(), running)));
        return 0;
      }
      case "notification" -> {
        print(onMain(() -> Dumpsys.notifications(app(), pkg())));
        return 0;
      }
      case "connectivity" -> {
        // The line scripts wait on after switching airplane mode: a network id, or none.
        print("Active default network: " + (dev.apksim.net.Net.offline() ? "none" : "100") + "\n");
        return 0;
      }
      case "bluetooth_manager" -> {
        // The first lines of a device's dump, which scripts grep for "enabled: true".
        print(onMain(() -> {
          android.bluetooth.BluetoothAdapter ad = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
          if (ad == null) return "Bluetooth Status\n  enabled: false\n  state: none (no android.hardware.bluetooth)\n";
          return PermissionGuards.withoutBluetoothCheck(() ->
              "Bluetooth Status\n  enabled: " + ad.isEnabled() + "\n  state: " + Bluetooth.stateName(ad.getState())
                  .substring("STATE_".length()) + "\n  address: " + ad.getAddress() + "\n  name: " + ad.getName() + "\n");
        }));
        return 0;
      }
      default -> {
        print("Can't find service: " + service + "\n");
        return 0;
      }
    }
  }

  // logcat [-c] [-d] [-t N|TIME] [-T N|TIME] [-s] [-e REGEX] [-v FORMAT]... [-B] [TAG:LEVEL...]: the app's
  // android.util.Log lines (AdbLog), in logcat's text formats or its binary records (LogcatFormat, issue 880).
  private int logcat(List<String> a) throws Exception {
    AdbLog.install();
    boolean dump = false;
    boolean clear = false;
    boolean binary = false;
    List<String> formats = new ArrayList<>();
    long sinceNanos = Long.MIN_VALUE;
    String since = null;
    String sinceOption = null;
    int tail = -1;
    char fallback = 'V';
    Map<String, Character> levels = new HashMap<>();
    Pattern regex = null;
    for (int i = 0; i < a.size(); i++) {
      String o = a.get(i);
      switch (o) {
        case "-c", "--clear" -> clear = true;
        case "-d" -> dump = true;
        case "-s" -> fallback = 'S';
        case "-t", "-T" -> {
          String v = a.get(++i);
          if (v.matches("[0-9]+")) {
            tail = Integer.parseInt(v);
          } else {
            since = v;  // read once every -v is known: a zone one names (-v UTC) is the time's zone too
            sinceOption = o;
          }
          if (o.equals("-t")) dump = true;
        }
        case "-e", "--regex" -> regex = Pattern.compile(a.get(++i));
        case "-B", "--binary" -> binary = true;
        case "-v", "--format" -> {
          if (i + 1 >= a.size()) {
            print("logcat: option requires an argument -- '" + o + "'\n");
            return 1;
          }
          if (!addFormats(formats, a.get(++i))) return 1;
        }
        case "--proto" -> {
          // Android Studio asks API 36+ devices for it (behind a flag); apksim does not implement logcat --proto.
          print("logcat: --proto is not supported here; use -v long -v epoch or -B\n");
          return 1;
        }
        case "-b", "-m", "--max-count", "-f", "-r", "-n", "-G", "--pid", "--buffer" -> i++;
        case "-g" -> {
          print("main: ring buffer is " + 20_000 + " lines, " + AdbLog.since(0, 0).lines().size() + " used\n");
          return 0;
        }
        default -> {
          if (o.startsWith("--regex=")) regex = Pattern.compile(o.substring(8));
          else if (o.startsWith("--format=")) {
            if (!addFormats(formats, o.substring(9))) return 1;
          } else if (o.startsWith("-v") && o.length() > 2 && !o.startsWith("--")) {
            if (!addFormats(formats, o.substring(2))) return 1;
          }
          else if (o.startsWith("-")) continue;  // -D, --pid=...: printed the same here
          else {
            int colon = o.lastIndexOf(':');
            String tag = colon < 0 ? o : o.substring(0, colon);
            char level = colon < 0 ? 'V' : Character.toUpperCase(o.charAt(colon + 1));
            if (tag.equals("*")) fallback = level;
            else levels.put(tag, level);
          }
        }
      }
    }
    if (clear) {
      AdbLog.clear();
      return 0;
    }
    if (inProcess) dump = true;
    LogcatFormat format = formats.isEmpty() ? null : LogcatFormat.of(formats);
    if (since != null) {
      // 'MM-DD hh:mm:ss.mmm', 'YYYY-MM-DD hh:mm:ss.mmm' or 'SECONDS.mmm'
      sinceNanos = logcatTime(since, format != null ? format.zone() : java.util.TimeZone.getDefault().toZoneId());
      if (sinceNanos == Long.MIN_VALUE) {
        print("logcat: Invalid time \"" + since + "\" to " + sinceOption + " (a count, 'MM-DD hh:mm:ss.mmm' or 'SECONDS.mmm')\n");
        return 1;
      }
    }
    long pid = AdbLog.pid();
    int uid = appUid();
    long from = tail >= 0 ? Math.max(0, AdbLog.next() - tail) : 0;
    while (true) {
      AdbLog.Batch b = AdbLog.since(from, dump ? 0 : 500);
      for (AdbLog.Line l : b.lines()) {
        if (rank(l.level()) < rank(levels.getOrDefault(l.tag(), fallback))) continue;
        if (regex != null && !regex.matcher(l.text()).find()) continue;
        if (l.epochNanos() < sinceNanos) continue;
        if (binary) out.write(LogcatFormat.binary(l, pid, uid));
        else print(format == null ? l.text() + "\n" : format.text(l, pid, uid));
      }
      from = b.next();
      out.flush();  // also how a closed stream is noticed while nothing is logged
      if (dump) return 0;
    }
  }

  // log [-p v|d|i|w|e|f] [-t TAG] MESSAGE...: writes MESSAGE to the log as the app's android.util.Log would (tag "log",
  // priority i by default), as a device's /system/bin/log; what scripts use to put a known line in logcat.
  private int log(List<String> a) throws IOException {
    int priority = android.util.Log.INFO;
    String tag = "log";
    int i = 0;
    for (; i < a.size(); i++) {
      String o = a.get(i);
      if (o.equals("-p") && i + 1 < a.size()) {
        int p = "vdiwef".indexOf(Character.toLowerCase(a.get(++i).charAt(0)));
        if (p < 0) return usage("log [-p v|d|i|w|e|f] [-t TAG] MESSAGE");
        priority = p + android.util.Log.VERBOSE;
      } else if (o.equals("-t") && i + 1 < a.size()) {
        tag = a.get(++i);
      } else if (o.equals("--")) {
        i++;
        break;
      } else {
        break;
      }
    }
    if (i >= a.size()) return usage("log [-p v|d|i|w|e|f] [-t TAG] MESSAGE");
    AdbLog.install();
    android.util.Log.println(priority, tag, String.join(" ", a.subList(i, a.size())));
    return 0;
  }

  /** A -v/--format value's words into [formats]; false (with logcat's message) when one is unknown or there is none. */
  private boolean addFormats(List<String> formats, String value) throws IOException {
    String[] unknown = new String[1];
    List<String> w = LogcatFormat.words(value, unknown);
    if (w == null || w.isEmpty()) {
      print("logcat: Invalid parameter \"" + (w == null ? unknown[0] : value) + "\" to -v\n");
      return false;
    }
    formats.addAll(w);
    return true;
  }

  /** The app's uid, as logcat's `uid` and binary records show it (10000, the first app uid, when unknown). */
  private static int appUid() {
    try {
      return app().getApplicationInfo().uid;
    } catch (RuntimeException e) {
      return 10000;
    }
  }

  /**
   * A logcat -t/-T time in epoch nanoseconds: `SECONDS[.FRACTION]` (with `-v epoch`), or `[YYYY-]MM-DD
   * hh:mm:ss[.mmm]` in [zone] (the device's, or one `-v ZONE` named; this year when none is given). Long.MIN_VALUE if
   * unreadable.
   */
  static long logcatTime(String v, java.time.ZoneId zone) {
    v = v.strip().replaceAll("^'|'$", "");
    try {
      if (v.matches("[0-9]+(\\.[0-9]+)?")) {
        java.math.BigDecimal d = new java.math.BigDecimal(v);
        return d.movePointRight(9).longValue();
      }
      java.util.regex.Matcher m = Pattern.compile("(?:([0-9]{4})-)?([0-9]{2})-([0-9]{2}) ([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\\.([0-9]{1,9}))?").matcher(v);
      if (!m.matches()) return Long.MIN_VALUE;
      int year = m.group(1) != null ? Integer.parseInt(m.group(1)) : java.time.Year.now(zone).getValue();
      String frac = m.group(7) == null ? "0" : (m.group(7) + "000000000").substring(0, 9);
      java.time.ZonedDateTime t = java.time.ZonedDateTime.of(year, Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
          Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), Integer.parseInt(m.group(6)), Integer.parseInt(frac), zone);
      return t.toEpochSecond() * 1_000_000_000L + t.getNano();
    } catch (RuntimeException e) {
      return Long.MIN_VALUE;
    }
  }

  private static int rank(char level) {
    int r = "VDIWEFS".indexOf(level == 'A' ? 'F' : level);
    return r < 0 ? 0 : r;
  }

  // screencap [-p] [FILE]: the display as Host's `shot --display` saves it (app pixels with the drawn keyboard and bars over them); raw RGBA unless -p (or a .png file).
  private int screencap(List<String> a) throws Exception {
    boolean png = false;
    String file = null;
    for (int i = 0; i < a.size(); i++) {
      String o = a.get(i);
      if (o.equals("-p")) png = true;
      else if (o.equals("-d")) i++;
      else if (!o.startsWith("-")) file = o;
    }
    Path shot = Path.of(System.getProperty("java.io.tmpdir"), "screencap-" + SHOTS.incrementAndGet() + ".png");
    try {
      String r = control("shot", "--display", shot.toString());
      if (!r.equals("ok")) {
        print(r + "\n");
        return 1;
      }
      byte[] bytes = Files.readAllBytes(shot);
      if (file != null) {
        png |= file.endsWith(".png");
        Path p = Paths.host(file, cwd);
        if (p == null) {
          print("Error opening file: " + file + " (Read-only file system)\n");
          return 1;
        }
        Files.write(p, png ? bytes : raw(bytes));
      } else {
        out.write(png ? bytes : raw(bytes));
      }
      return 0;
    } finally {
      Files.deleteIfExists(shot);
    }
  }

  /**
   * screenrecord [--time-limit N] [--size WxH] [--bit-rate BPS] [--verbose] FILE: the control channel's recorder
   * (`record start|stop`), run until the time limit (180 s, the tool's own cap, by default), until the client closes
   * the stream (Ctrl-C on `adb shell screenrecord ...`) or until Ctrl-C is typed in an interactive shell, then
   * stopped. FILE is a device path, so /sdcard works for `adb pull`. The format is the recorder's (without a Mac window
   * H.264 for a .mp4 where an encoder opens, else Motion-JPEG AVI; QuickTime H.264 with one), whatever FILE's name says; --size and --bit-rate are accepted
   * and not applied (the movie is the display's size). The file is at FILE once it returns. Not from the main thread
   * (the app's own executeShellCommand): the wait would stop the app it records.
   */
  private int screenrecord(List<String> opts) throws Exception {
    List<String> a = new ArrayList<>(opts);
    long limit = 180;
    String file = null;
    for (int i = 0; i < a.size(); i++) {
      String o = a.get(i);
      if (o.startsWith("--") && o.indexOf('=') > 0) {  // getopt_long's --opt=value
        a.set(i, o.substring(0, o.indexOf('=')));
        a.add(i + 1, o.substring(o.indexOf('=') + 1));
        o = a.get(i);
      }
      switch (o) {
        case "--time-limit" -> {
          try {
            limit = Long.parseLong(i + 1 < a.size() ? a.get(++i) : "");
          } catch (NumberFormatException e) {
            print("Error: --time-limit needs a whole number of seconds\n");
            return 2;
          }
        }
        case "--size", "--bit-rate", "--display-id", "--output-format" -> i++;
        case "--verbose", "--bugreport", "--show-frame-time", "--rotate", "--help" -> {
        }
        default -> {
          if (o.startsWith("-")) {
            print("Unknown option " + o + "\n");
            return 2;
          }
          file = o;
        }
      }
    }
    if (file == null) {
      print("Usage: screenrecord [--time-limit N] [--size WxH] [--bit-rate BPS] FILE\n");
      return 2;
    }
    if (limit < 1 || limit > 180) {
      print("Time limit must be 1 to 180 seconds\n");
      return 2;
    }
    if (Looper.getMainLooper().isCurrentThread()) {
      print("screenrecord: cannot run on the app's main thread\n");
      return 1;
    }
    Path p = Paths.host(file, cwd);
    if (p == null) {
      print("Unable to open '" + file + "': Read-only file system\n");
      return 1;
    }
    Files.createDirectories(p.getParent());
    String r = control("record", "start", p.toString());
    if (!r.startsWith("recording to ")) {
      print("screenrecord: " + r + "\n");
      return 1;
    }
    long end = System.nanoTime() + limit * 1_000_000_000L;
    try {
      boolean interrupted = false;
      while (!interrupted && System.nanoTime() < end && !gone.getAsBoolean()) {
        Thread.sleep(50);
        while (keys != null && !interrupted && keys.available() > 0) interrupted = keys.read() == 0x03;
      }
      if (interrupted) print("^C\n");
    } catch (InterruptedException e) {
      // the client left: stop and keep what was recorded
    } finally {
      // "not recording": a rotation or resize ended the movie (a movie keeps one frame size), which is not an error
      String s = control("record", "stop");
      if (!s.startsWith("saved ") && !s.equals("not recording")) print("screenrecord: " + s + "\n");
    }
    return 0;
  }

  /**
   * Minimal {@code perfetto} CLI for {@code adb shell perfetto} and tools such as {@code record_android_trace} or
   * AndroidX Benchmark. Supports {@code -o/--out FILE} (including {@code -} for stdout), {@code -t DURATION}
   * ({@code 500ms}, {@code 5s}, {@code 1m}), {@code -c CONFIG} (textproto {@code duration_ms} or binary
   * {@code TraceConfig} field 2), {@code --txt}, {@code --samples}, {@code -b/-s/--app} (accepted), and Ctrl-C stop.
   */
  private int perfetto(List<String> opts) throws Exception {
    List<String> a = new ArrayList<>(opts);
    String outPath = null;
    String configPath = null;
    long durationMs = -1;
    boolean samples = false;
    long sampleMs = 5L;
    for (int i = 0; i < a.size(); i++) {
      String o = a.get(i);
      if (o.startsWith("--") && o.indexOf('=') > 0) {
        a.set(i, o.substring(0, o.indexOf('=')));
        a.add(i + 1, o.substring(o.indexOf('=') + 1));
        o = a.get(i);
      }
      switch (o) {
        case "-o", "--out" -> outPath = i + 1 < a.size() ? a.get(++i) : null;
        case "-c", "--config" -> configPath = i + 1 < a.size() ? a.get(++i) : null;
        case "-t", "--time" -> {
          String raw = i + 1 < a.size() ? a.get(++i) : "";
          durationMs = parseDurationMs(raw);
          if (durationMs < 0) {
            print("perfetto: invalid duration: " + raw + "\n");
            return 2;
          }
        }
        case "--samples" -> {
          samples = true;
          if (i + 1 < a.size() && a.get(i + 1).matches("[0-9]+")) sampleMs = Long.parseLong(a.get(++i));
        }
        case "-b", "--buffer", "-s", "--size", "--app", "--attach", "--detach", "--dropbox", "--upload", "--query" -> {
          if (i + 1 < a.size()) i++;
        }
        case "--txt", "-d", "--background", "--background-wait", "--stop", "--is-detached", "--reset-guardrails", "--save-for-bugreport" -> {
        }
        case "-h", "--help" -> {
          print("Usage: perfetto [-t DURATION] [-c CONFIG [--txt]] [-o FILE|-] [--samples [MS]] [CATEGORIES...]\n");
          return 0;
        }
        default -> {
          // Positional atrace categories (e.g. gfx view sched): accepted.
        }
      }
    }
    if (configPath != null && durationMs < 0) {
      byte[] cfgBytes = null;
      if (configPath.equals("-")) {
        cfgBytes = readStdinConfig(in, 1024 * 1024);
      } else {
        Path cp = Paths.host(configPath, cwd);
        if (cp != null && Files.isRegularFile(cp)) cfgBytes = Files.readAllBytes(cp);
      }
      if (cfgBytes != null && cfgBytes.length > 0) {
        long parsed = parsePerfettoConfigDurationMs(cfgBytes);
        if (parsed > 0) durationMs = parsed;
      }
    }
    if (durationMs <= 0) durationMs = 10_000L;
    if (outPath == null) outPath = "/data/misc/perfetto-traces/trace.perfetto-trace";
    boolean toStdout = outPath.equals("-");
    Path hostOut = null;
    if (!toStdout) {
      hostOut = Paths.host(outPath, cwd);
      if (hostOut == null) {
        print("perfetto: cannot write '" + outPath + "': Read-only file system\n");
        return 1;
      }
      Files.createDirectories(hostOut.getParent());
    }
    if (Looper.getMainLooper().isCurrentThread()) {
      print("perfetto: cannot run on the app's main thread\n");
      return 1;
    }
    String started = dev.apksim.trace.PerfettoTracer.start(hostOut, samples, sampleMs);
    if (started.startsWith("error:")) {
      print("perfetto: " + started + "\n");
      return 1;
    }
    long end = System.nanoTime() + durationMs * 1_000_000L;
    try {
      boolean interrupted = false;
      while (!interrupted && System.nanoTime() < end && !gone.getAsBoolean()) {
        Thread.sleep(25);
        while (keys != null && !interrupted && keys.available() > 0) interrupted = keys.read() == 0x03;
      }
      if (interrupted && !toStdout) print("^C\n");
    } catch (InterruptedException e) {
      // client left: stop and flush
    } finally {
      if (toStdout) {
        byte[] bytes = dev.apksim.trace.PerfettoTracer.stopToBytes();
        out.write(bytes);
        out.flush();
      } else {
        String res = dev.apksim.trace.PerfettoTracer.stop(hostOut);
        print(res + "\n");
      }
    }
    return 0;
  }

  /** Minimal {@code atrace} CLI delegating to {@link dev.apksim.trace.PerfettoTracer}. */
  private int atrace(List<String> opts) throws Exception {
    boolean asyncStart = false;
    boolean asyncStop = false;
    boolean asyncDump = false;
    long durationMs = 5_000L;
    String outPath = null;
    for (int i = 0; i < opts.size(); i++) {
      String o = opts.get(i);
      switch (o) {
        case "--async_start" -> asyncStart = true;
        case "--async_stop" -> asyncStop = true;
        case "--async_dump" -> asyncDump = true;
        case "-t" -> {
          if (i + 1 < opts.size()) durationMs = Math.max(100L, Long.parseLong(opts.get(++i)) * 1000L);
        }
        case "-o" -> {
          if (i + 1 < opts.size()) outPath = opts.get(++i);
        }
        case "-b", "-a", "-k" -> {
          if (i + 1 < opts.size()) i++;
        }
        case "-z", "-c", "-n", "--list_categories" -> {
          if (o.equals("--list_categories")) {
            print("  app - Application\n  gfx - Graphics\n  view - View System\n  input - Input\n  am - Activity Manager\n  wm - Window Manager\n");
            return 0;
          }
        }
        default -> {
        }
      }
    }
    Path hostOut = null;
    if (outPath != null) {
      hostOut = Paths.host(outPath, cwd);
      if (hostOut == null) {
        print("atrace: cannot write '" + outPath + "': Read-only file system\n");
        return 1;
      }
      Files.createDirectories(hostOut.getParent());
    }
    if (asyncStart) {
      String r = dev.apksim.trace.PerfettoTracer.start(hostOut, false, 5L);
      print(r + "\n");
      return r.startsWith("error:") ? 1 : 0;
    }
    if (asyncStop || asyncDump) {
      if (hostOut != null) {
        String r = dev.apksim.trace.PerfettoTracer.stop(hostOut);
        print(r + "\n");
        return r.startsWith("error:") ? 1 : 0;
      } else {
        byte[] bytes = dev.apksim.trace.PerfettoTracer.stopToBytes();
        out.write(bytes);
        out.flush();
      }
      return 0;
    }
    String started = dev.apksim.trace.PerfettoTracer.start(hostOut, false, 5L);
    if (started.startsWith("error:")) {
      print("atrace: " + started + "\n");
      return 1;
    }
    long end = System.nanoTime() + durationMs * 1_000_000L;
    try {
      while (System.nanoTime() < end && !gone.getAsBoolean()) Thread.sleep(25);
    } catch (InterruptedException ignored) {
    } finally {
      if (hostOut != null) {
        print(dev.apksim.trace.PerfettoTracer.stop(hostOut) + "\n");
      } else {
        byte[] bytes = dev.apksim.trace.PerfettoTracer.stopToBytes();
        out.write(bytes);
        out.flush();
      }
    }
    return 0;
  }

  /**
   * Reads a Perfetto config from stdin ({@code -c -}). ADB v1 {@code shell:}/{@code exec:} streams have no half-close
   * for stdin, so we wait briefly for the first bytes and stop once the stream goes idle for 50 ms (or hits EOF).
   */
  private byte[] readStdinConfig(InputStream s, int limit) throws IOException {
    if (s == null) return new byte[0];
    java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
    byte[] buf = new byte[4096];
    long deadline = System.nanoTime() + 500_000_000L;
    long idleSince = 0;
    while (b.size() < limit && !gone.getAsBoolean()) {
      int avail = s.available();
      if (avail > 0) {
        int n = s.read(buf, 0, Math.min(buf.length, Math.min(avail, limit - b.size())));
        if (n <= 0) break;
        b.write(buf, 0, n);
        idleSince = System.nanoTime();
      } else {
        long now = System.nanoTime();
        if (b.size() > 0 && now - idleSince >= 50_000_000L) break;
        if (b.size() == 0 && now >= deadline) break;
        try {
          Thread.sleep(5);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
    return b.toByteArray();
  }

  private static long parseDurationMs(String s) {
    if (s == null || s.isEmpty()) return -1;
    try {
      if (s.endsWith("ms")) return Long.parseLong(s.substring(0, s.length() - 2));
      if (s.endsWith("s")) return Long.parseLong(s.substring(0, s.length() - 1)) * 1000L;
      if (s.endsWith("m")) return Long.parseLong(s.substring(0, s.length() - 1)) * 60_000L;
      if (s.endsWith("h")) return Long.parseLong(s.substring(0, s.length() - 1)) * 3_600_000L;
      return Long.parseLong(s) * 1000L;
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /** Extracts {@code duration_ms} from a textproto or binary {@code perfetto.protos.TraceConfig}. */
  private static long parsePerfettoConfigDurationMs(byte[] data) {
    if (data == null || data.length == 0) return -1;
    // Try textproto first if printable ASCII
    boolean text = true;
    for (int i = 0; i < Math.min(data.length, 256); i++) {
      int b = data[i] & 0xFF;
      if (b < 9 || (b > 13 && b < 32) || b > 126) { text = false; break; }
    }
    if (text) {
      String s = new String(data, java.nio.charset.StandardCharsets.UTF_8);
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("duration_ms\\s*:\\s*([0-9]+)").matcher(s);
      if (m.find()) return Long.parseLong(m.group(1));
      return -1;
    }
    // Binary protobuf: TraceConfig.duration_ms is field 2 (varint, tag = (2 << 3) | 0 = 0x10)
    int pos = 0;
    while (pos < data.length) {
      long tag = 0;
      int shift = 0;
      while (pos < data.length) {
        int b = data[pos++] & 0xFF;
        tag |= (long) (b & 0x7F) << shift;
        if ((b & 0x80) == 0) break;
        shift += 7;
      }
      int field = (int) (tag >>> 3);
      int wt = (int) (tag & 7);
      if (wt == 0) {
        long val = 0;
        shift = 0;
        while (pos < data.length) {
          int b = data[pos++] & 0xFF;
          val |= (long) (b & 0x7F) << shift;
          if ((b & 0x80) == 0) break;
          shift += 7;
        }
        if (field == 2) return val;
      } else if (wt == 1) {
        pos += 8;
      } else if (wt == 2) {
        long len = 0;
        shift = 0;
        while (pos < data.length) {
          int b = data[pos++] & 0xFF;
          len |= (long) (b & 0x7F) << shift;
          if ((b & 0x80) == 0) break;
          shift += 7;
        }
        pos += (int) len;
      } else if (wt == 5) {
        pos += 4;
      } else {
        break;
      }
    }
    return -1;
  }

  /**
   * The stock `uiautomator dump [--compressed] [--windows] [FILE]` (UiDump): the active window's accessibility tree as
   * XML, to /sdcard/window_dump.xml by default, or printed for /dev/tty (`adb exec-out uiautomator dump /dev/tty`).
   * As the tool does, it first waits up to a second for the UI to go idle. Tests (`runtest`) and `events` are not here.
   */
  private int uiautomator(List<String> a) throws Exception {
    if (a.isEmpty() || !a.get(0).equals("dump")) {
      print("""
          Usage: uiautomator <subcommand> [options]

          Available subcommands:

          help: displays help message

          dump: creates an XML dump of current UI hierarchy
              dump [--verbose][file]
                [--compressed]: dumps compressed layout information.
                [file]: the location where the dumped XML should be stored, default is
                /sdcard/window_dump.xml

          (apksim: runtest and events are not supported)
          """);
      return a.isEmpty() || a.get(0).equals("help") ? 0 : 1;
    }
    boolean compressed = false;
    boolean windows = false;
    String file = "/sdcard/window_dump.xml";
    for (String o : a.subList(1, a.size())) {
      if (o.equals("--compressed")) compressed = true;
      else if (o.equals("--windows")) windows = true;
      else if (!o.startsWith("-")) file = o;
    }
    if (!TestActivities.testRun() && !Looper.getMainLooper().isCurrentThread()) ShadowSimUiAutomation.liveSettle(1000);
    if (!Looper.getMainLooper().isCurrentThread()) {
      while (onMain(() -> LateTrees.waking(Host.rootViews()))) Thread.sleep(10);
    }
    boolean c = compressed;
    boolean w = windows;
    String xml = onMain(() -> UiDump.xml(c, w));
    if (xml == null) {
      print("ERROR: null root node returned by UiTestAutomationBridge.\n");
      return 1;
    }
    String dev = Paths.normalize(file, cwd);
    if (dev.equals("/dev/tty") || dev.equals("/dev/stdout") || dev.equals("/proc/self/fd/1")) {
      print(xml);
    } else {
      Path p = Paths.host(dev, "/");
      if (p == null || Files.isDirectory(p)) {
        print("ERROR: could not write " + dev + " (" + (p == null ? "Read-only file system" : "Is a directory") + ")\n");
        return 1;
      }
      try {
        Files.writeString(p, xml);
      } catch (IOException e) {
        // Not thrown on: AdbServer reads an IOException as the client gone, and the command would end silently.
        String why = e instanceof java.nio.file.NoSuchFileException ? "No such file or directory"
            : e instanceof java.nio.file.AccessDeniedException ? "Permission denied" : String.valueOf(e.getMessage());
        print("ERROR: could not write " + dev + " (" + why + ")\n");
        return 1;
      }
    }
    // Spelled as the stock tool spells it: scripts match this line.
    print("UI hierchary dumped to: " + dev + "\n");
    return 0;
  }

  /** screencap's raw format: width, height, format (1 = RGBA_8888) and dataspace, then the pixels. */
  private static byte[] raw(byte[] png) throws IOException {
    java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png));
    int w = img.getWidth();
    int h = img.getHeight();
    java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(16 + w * h * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    b.putInt(w).putInt(h).putInt(1).putInt(0);
    int[] row = new int[w];
    for (int y = 0; y < h; y++) {
      img.getRGB(0, y, w, 1, row, 0, w);
      for (int argb : row) b.put((byte) (argb >> 16)).put((byte) (argb >> 8)).put((byte) argb).put((byte) (argb >>> 24));
    }
    return b.array();
  }

  private int ls(List<String> a) throws IOException {
    boolean longForm = false;
    boolean all = false;
    boolean dirOnly = false;
    List<String> paths = new ArrayList<>();
    for (String o : a) {
      if (o.startsWith("-") && o.length() > 1) {
        longForm |= o.contains("l");
        all |= o.contains("a");
        dirOnly |= o.contains("d");
      } else {
        paths.add(o);
      }
    }
    if (paths.isEmpty()) paths.add(cwd);
    int status = 0;
    for (String path : paths) {
      String dev = Paths.normalize(path, cwd);
      Path host = Paths.host(dev, "/");
      int[] st = Paths.stat(dev, host);
      if (st[0] == 0) {
        print("ls: " + path + ": No such file or directory\n");
        status = 1;
        continue;
      }
      if (paths.size() > 1 && (st[0] & 0040000) != 0 && !dirOnly) print(path + ":\n");
      List<Paths.Entry> entries = (st[0] & 0040000) != 0 && !dirOnly ? Paths.list(dev)
          : List.of(new Paths.Entry(path, st[0], st[1], st[2]));
      for (Paths.Entry e : entries) {
        if (!all && e.name().startsWith(".")) continue;
        if (longForm) {
          String perms = ((e.mode() & 0040000) != 0 ? "d" : "-") + rwx(e.mode() >> 6) + rwx(e.mode() >> 3) + rwx(e.mode());
          String when = new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date(e.mtime() * 1000L));
          print(String.format("%s 1 root root %8d %s %s%n", perms, e.size(), when, e.name()));
        } else {
          print(e.name() + "\n");
        }
      }
    }
    return status;
  }

  private static String rwx(int bits) {
    return ((bits & 4) != 0 ? "r" : "-") + ((bits & 2) != 0 ? "w" : "-") + ((bits & 1) != 0 ? "x" : "-");
  }

  /** `test` and `[`: files (-e -f -d -s -r -w -x), strings (-n -z = !=), whole numbers (-eq -ne -lt -le -gt -ge) and `!`. */
  private boolean test(List<String> w) throws IOException {
    if (w.isEmpty()) return false;
    if (w.get(0).equals("!")) return !test(w.subList(1, w.size()));
    if (w.size() == 1) return !w.get(0).isEmpty();
    if (w.size() == 2) {
      String v = w.get(1);
      switch (w.get(0)) {
        case "-n" -> {
          return !v.isEmpty();
        }
        case "-z" -> {
          return v.isEmpty();
        }
        case "-e", "-f", "-d", "-s", "-r", "-w", "-x" -> {
          String dev = Paths.normalize(v, cwd);
          if (Jobs.ofProc(dev) != null) {
            boolean dir = !dev.matches(".*/(stat|cmdline)");
            return switch (w.get(0)) {
              case "-d" -> dir;
              case "-f", "-s" -> !dir;
              default -> true;
            };
          }
          Path p = Paths.host(dev, "/");
          boolean exists = p != null && Files.exists(p);
          return switch (w.get(0)) {
            case "-e", "-r", "-w", "-x" -> exists || Paths.isDir(dev);
            case "-d" -> exists ? Files.isDirectory(p) : Paths.isDir(dev);
            case "-f" -> exists && Files.isRegularFile(p);
            default -> exists && Files.isRegularFile(p) && Files.size(p) > 0;
          };
        }
        default -> {
          return false;
        }
      }
    }
    if (w.size() == 3) {
      String a = w.get(0);
      String b = w.get(2);
      switch (w.get(1)) {
        case "=", "==" -> {
          return a.equals(b);
        }
        case "!=" -> {
          return !a.equals(b);
        }
        case "-eq", "-ne", "-lt", "-le", "-gt", "-ge" -> {
          try {
            long x = Long.parseLong(a.trim());
            long y = Long.parseLong(b.trim());
            return switch (w.get(1)) {
              case "-eq" -> x == y;
              case "-ne" -> x != y;
              case "-lt" -> x < y;
              case "-le" -> x <= y;
              case "-gt" -> x > y;
              default -> x >= y;
            };
          } catch (NumberFormatException e) {
            return false;
          }
        }
        default -> {
          return false;
        }
      }
    }
    return false;
  }

  /** printf's %s %d %c %% and the escapes \n \t \r \\ \0; the format is used again while arguments are left. */
  static String printf(String format, List<String> args) {
    StringBuilder s = new StringBuilder();
    int next = 0;
    do {
      int used = next;
      for (int i = 0; i < format.length(); i++) {
        char ch = format.charAt(i);
        if (ch == '\\' && i + 1 < format.length()) {
          char e = format.charAt(++i);
          s.append(switch (e) {
            case 'n' -> "\n";
            case 't' -> "\t";
            case 'r' -> "\r";
            case '0' -> "\0";
            case '\\' -> "\\";
            default -> "\\" + e;
          });
        } else if (ch == '%' && i + 1 < format.length()) {
          char e = format.charAt(++i);
          if (e == '%') {
            s.append('%');
          } else if (e == 's' || e == 'd' || e == 'c') {
            String v = next < args.size() ? args.get(next) : e == 'd' ? "0" : "";
            next++;
            s.append(e == 'c' ? (v.isEmpty() ? "" : v.substring(0, 1)) : v);
          } else {
            s.append('%').append(e);
          }
        } else {
          s.append(ch);
        }
      }
      if (next == used) break;  // a format that takes no argument is printed once
    } while (next < args.size());
    return s.toString();
  }

  /** `stat -c FORMAT FILE...`: %s size, %n name, %Y and %X modification time in seconds, %F kind. */
  private int stat(List<String> a) throws IOException {
    String format = null;
    List<String> files = new ArrayList<>();
    for (int i = 0; i < a.size(); i++) {
      if (a.get(i).equals("-c") && i + 1 < a.size()) format = a.get(++i);
      else if (a.get(i).startsWith("--format=")) format = a.get(i).substring(9);
      else if (!a.get(i).startsWith("-")) files.add(a.get(i));
    }
    if (format == null || files.isEmpty()) return usage("stat -c FORMAT FILE... (%s size, %n name, %Y modified, %F kind)");
    int status = 0;
    for (String f : files) {
      Path p = Paths.host(f, cwd);
      if (p == null || !Files.exists(p)) {
        print("stat: '" + f + "': No such file or directory\n");
        status = 1;
        continue;
      }
      long seconds = Files.getLastModifiedTime(p).toMillis() / 1000;
      print(format.replace("%s", String.valueOf(Files.isDirectory(p) ? 4096 : Files.size(p))).replace("%n", f)
          .replace("%Y", String.valueOf(seconds)).replace("%X", String.valueOf(seconds))
          .replace("%F", Files.isDirectory(p) ? "directory" : "regular file") + "\n");
    }
    return status;
  }

  /** `kill [-SIGNAL] PID...`: a background job ends (signal 0 only asks whether it is there); the app's own process is refused. */
  private int kill(List<String> a) throws IOException {
    String signal = "15";
    int status = 0;
    boolean any = false;
    for (int i = 0; i < a.size(); i++) {
      String w = a.get(i);
      if (w.equals("-s") && i + 1 < a.size()) {
        signal = a.get(++i);
        continue;
      }
      if (w.startsWith("-") && w.length() > 1) {
        signal = w.substring(1);
        continue;
      }
      any = true;
      Jobs.Job j = Jobs.get(w);
      if (j == null) {
        boolean app = w.equals(String.valueOf(ProcessHandle.current().pid()));
        print("kill: " + w + ": " + (app ? "Operation not permitted (the app is this process: adb shell am force-stop "
            + pkg() + ", or adb shell apksim quit)" : "No such process") + "\n");
        status = 1;
      } else if (!signal.equals("0")) {
        j.ended().set(true);
      }
    }
    return any ? status : usage("kill [-SIGNAL] PID...");
  }

  /** What `appops set` was told, by "OP" (the app's package is the only one): read back by `appops get`. */
  private static final Map<String, String> APP_OPS = new ConcurrentHashMap<>();

  /**
   * appops set|get [--user N] PACKAGE [OP [MODE]], as test tools call it beside `pm grant` when they set an app's
   * permissions up. The mode is kept and read back; nothing here consults it (what the app may do is `pm grant`'s
   * and `permission`'s), so `deny` for an op does not take a granted permission away.
   */
  private int appops(List<String> args) throws IOException {
    List<String> a = new ArrayList<>(args);
    String usage = "appops set|get [--user USER] PACKAGE [OP [MODE]]";
    if (a.isEmpty() || !a.get(0).matches("set|get")) return usage(usage);
    boolean set = a.remove(0).equals("set");
    if (a.size() >= 2 && a.get(0).equals("--user")) a.subList(0, 2).clear();
    if (a.isEmpty() || set && a.size() != 3 || !set && a.size() > 2) return usage(usage);
    if (!a.get(0).equals(pkg())) {
      print("Error: No UID for " + a.get(0) + " in user 0\n");
      return 255;
    }
    if (set) {
      if (!a.get(2).matches("allow|deny|ignore|default|foreground|errored")) {
        print("Error: Mode " + a.get(2) + " is not valid\n");
        return 255;
      }
      String op = a.get(1).replaceFirst("^android:", "").toUpperCase(java.util.Locale.ROOT);
      if (a.get(2).equals("default")) APP_OPS.remove(op);
      else APP_OPS.put(op, a.get(2));
      return 0;
    }
    List<String> ops = new ArrayList<>(a.size() == 2
        ? List.of(a.get(1).replaceFirst("^android:", "").toUpperCase(java.util.Locale.ROOT)) : new java.util.TreeSet<>(APP_OPS.keySet()));
    if (ops.isEmpty()) print("No operations.\n");
    for (String op : ops) print(op + ": " + APP_OPS.getOrDefault(op, "default") + "\n");
    return 0;
  }

  /**
   * content query|delete --uri URI [--projection A:B] [--where SQL] [--sort ORDER]: the app's own ContentResolver, so
   * the providers a device's `content` reaches from outside and this process has (MediaStore, Settings, the app's own).
   */
  private int content(List<String> a) throws Exception {
    String usage = "content query|delete --uri URI [--projection COLUMN:COLUMN...] [--where SQL] [--sort ORDER]";
    if (a.isEmpty() || !a.get(0).matches("query|delete")) return usage(usage);
    Map<String, String> o = new HashMap<>();
    for (int i = 1; i < a.size(); i += 2) {
      if (!a.get(i).matches("--(uri|projection|where|sort|user)") || i + 1 >= a.size()) return usage(usage);
      o.put(a.get(i).substring(2), a.get(i + 1));
    }
    if (!o.containsKey("uri")) return usage(usage);
    android.net.Uri uri = android.net.Uri.parse(o.get("uri"));
    boolean query = a.get(0).equals("query");
    if (!query && o.containsKey("projection") || !query && o.containsKey("sort")) return usage(usage);
    String[] columns = o.containsKey("projection") ? o.get("projection").split(":") : null;
    String said;
    try {
      // (As the system: adb's shell reads and removes everybody's media, whatever the app was granted.)
      said = onMain(() -> MediaStoreProvider.asSystem(() -> {
        android.content.ContentResolver cr = app().getContentResolver();
        if (!query) {
          cr.delete(uri, o.get("where"), null);
          return "";
        }
        StringBuilder rows = new StringBuilder();
        try (android.database.Cursor c = cr.query(uri, columns, o.get("where"), null, o.get("sort"))) {
          if (c == null) throw new IllegalArgumentException("Unknown URL " + uri);
          while (c.moveToNext()) {
            rows.append("Row: ").append(c.getPosition()).append(' ');
            for (int i = 0; i < c.getColumnCount(); i++) {
              String v = c.getType(i) == android.database.Cursor.FIELD_TYPE_BLOB ? "BLOB" : c.getString(i);
              rows.append(i == 0 ? "" : ", ").append(c.getColumnName(i)).append('=').append(v == null ? "NULL" : v);
            }
            rows.append('\n');
          }
          return c.getCount() == 0 ? "No result found.\n" : rows.toString();
        }
      }));
    } catch (RuntimeException e) {
      print("Error while accessing provider:" + uri.getAuthority() + "\n" + e + "\n");
      return 1;
    }
    print(said);
    return 0;
  }

  private int rm(List<String> a) throws IOException {
    boolean recursive = false;
    boolean force = false;
    int status = 0;
    for (String o : a) {
      if (o.startsWith("-") && o.length() > 1) {
        recursive |= o.contains("r") || o.contains("R");
        force |= o.contains("f");
        continue;
      }
      String dev = Paths.normalize(o, cwd);
      Path p = Paths.host(dev, "/");
      if (p == null || Paths.isMountRoot(dev)) {
        if (!force || Paths.isDir(dev)) {
          print("rm: " + o + ": " + (Paths.isDir(dev) ? "Is a directory" : "No such file or directory") + "\n");
          status = 1;
        }
        continue;
      }
      if (!Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        if (!force) {
          print("rm: " + o + ": No such file or directory\n");
          status = 1;
        }
        continue;
      }
      if (Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !recursive) {
        print("rm: " + o + ": Is a directory\n");
        status = 1;
        continue;
      }
      Storage.deleteTree(p);
    }
    return status;
  }

  // ---------------------------------------------------------------- helpers

  private void print(String s) throws IOException {
    out.write(s.getBytes(StandardCharsets.UTF_8));
  }

  private int usage(String s) throws IOException {
    print("usage: " + s + "\n");
    return 1;
  }

  /** svc bluetooth, cmd bluetooth_manager, settings put global bluetooth_on: silent on success, as on a device. */
  private int bluetooth(boolean on) throws Exception {
    String r = control("bluetooth", on ? "on" : "off");
    if (r.startsWith("ok")) return 0;
    print(r + "\n");
    return 1;
  }

  private int unsupported(String what) throws IOException {
    print("apksim: " + what + " is not supported\n");
    return 1;
  }

  /** Prints a control command's answer unless it is a plain "ok" (device tools print nothing on success). */
  private int reply(String r, boolean always) throws IOException {
    boolean failed = r.startsWith("error") || r.startsWith("unknown") || r.startsWith("usage") || r.startsWith("no ");
    if (always || failed || !r.equals("ok")) {
      if (!always && !failed && (r.startsWith("ok") || r.startsWith("opening"))) return 0;
      print(r + "\n");
    }
    return failed ? 1 : 0;
  }

  /**
   * Runs a control command on the Android main thread, exactly as `--control` would, and waits for its answer. From
   * the main thread itself it runs at once (the Host loop that takes the queue is that thread). A test run has no Host
   * loop: the few commands a test's shell calls need are done here (see {@link #testRunControl}).
   */
  static String control(String... args) throws InterruptedException {
    try {
      if (TestActivities.testRun()) return testRunControl(args);
      if (Looper.getMainLooper().isCurrentThread()) {
        String r = Host.runOnMain(args);
        if (r != null) return r;
      }
    } catch (InterruptedException | Crashes.AppCrash e) {
      throw e;  // a crash of the app's code (on the main thread here) goes to Host's crash path
    } catch (Exception e) {
      return "error: " + e;
    }
    Control.Pending p = new Control.Pending(args);
    Control.submit(p);
    return p.await();
  }

  /** Control commands in a test run, where there is no Host or device controls: what a test's shell calls reach. */
  private static String testRunControl(String[] a) {
    switch (a[0]) {
      case "animscale" -> {
        DeviceControls.setAnimatorScale(app(), a.length < 2 ? 1f : Float.parseFloat(a[1]));
        return "ok";
      }
      case "fontscale" -> {
        DeviceControls.setFontScale(app(), Float.parseFloat(a[1]));
        return "ok";
      }
      case "network" -> {
        return Radios.networkCommand(a);  // until the next test's setup
      }
      case "bars" -> {
        return SystemBars.command(a);
      }
      case "timezone" -> {
        return a.length < 2 ? TimeZones.describe() : TimeZones.change(app(), a[1]);  // until the next test's setup
      }
      case "bluetooth" -> {
        return Bluetooth.command(a);
      }
      case "ble" -> {
        return dev.apksim.ble.Ble.command(a);  // until the next test's setup, which loads --ble again
      }
      case "thermal" -> {
        return Thermal.command(a);
      }
      case "touchmode" -> {
        return TouchMode.command(a);  // until the next test's setup
      }
      case "fold" -> {
        return Fold.testRunCommand(a);  // until the next test's setup
      }
      case "sensor" -> {
        return Sensors.command(a);  // until the next test's setup
      }
      case "compat" -> {
        return CompatTable.report(a.length > 1 && a[1].equals("all"));
      }
      case "gaps" -> {
        return Gaps.command(a);
      }
      case "health" -> {
        return dev.apksim.health.Health.command(a);  // until the next test's setup, which starts from --health again
      }
      case "camera" -> {
        return Cameras.command(a);  // until the next test's setup
      }
      case "permission" -> {
        // `pm grant|revoke PKG NAME` in a test run: Robolectric's granted set, which the next test's setup resets.
        if (a.length < 3 || !a[1].matches("grant|revoke")) return "error: permission grant|revoke NAME... in a test run";
        for (int i = 2; i < a.length; i++) {
          String p = a[i].contains(".") ? a[i] : "android.permission." + a[i];
          if (a[1].equals("grant")) {
            org.robolectric.Shadows.shadowOf(app()).grantPermissions(p);
          } else {
            org.robolectric.Shadows.shadowOf(app()).denyPermissions(p);
          }
        }
        return "ok";
      }
      default -> {
        return "error: " + a[0] + " is not available in a test run";
      }
    }
  }

  /** Runs code on the Android main thread (the Host loop runs the looper's messages) and waits for it. */
  static <T> T onMain(Callable<T> c) throws Exception {
    if (app() == null) throw new IllegalStateException("the app has not started yet");
    if (Looper.getMainLooper().isCurrentThread()) return c.call();
    CompletableFuture<T> f = new CompletableFuture<>();
    new Handler(Looper.getMainLooper()).post(() -> {
      try {
        f.complete(c.call());
      } catch (Crashes.AppCrash crash) {
        f.completeExceptionally(crash);  // the shell answers with it, and the main thread crashes (Host's loop)
        throw crash;
      } catch (Throwable t) {
        f.completeExceptionally(t);
      }
    });
    try {
      return f.get(30, TimeUnit.SECONDS);
    } catch (java.util.concurrent.ExecutionException e) {
      throw e.getCause() instanceof Exception x ? x : e;
    }
  }

  static Application app() {
    return RuntimeEnvironment.getApplication();
  }

  static String pkg() {
    return System.getProperty("apksim.package");
  }

  // ---------------------------------------------------------------- files

  /**
   * The device's file system as adb sees it: /data/data/PKG (and /data/user/0/PKG) is the app's data folder,
   * /sdcard (and /storage/emulated/0) its external storage, /data/local/tmp a scratch folder of this instance. The
   * folders above them exist only as names to list; nothing else is visible.
   */
  static final class Paths {
    record Entry(String name, int mode, int size, int mtime) {}

    private static final int DIR = 0040755;
    private static final int FILE = 0100644;

    private Paths() {}

    static String normalize(String path, String cwd) {
      String p = path.startsWith("/") ? path : cwd + "/" + path;
      ArrayDeque<String> parts = new ArrayDeque<>();
      for (String s : p.split("/")) {
        if (s.isEmpty() || s.equals(".")) continue;
        if (s.equals("..")) parts.pollLast();
        else parts.addLast(s);
      }
      return "/" + String.join("/", parts);
    }

    private static Map<String, Path> mounts() throws IOException {
      Map<String, Path> m = new HashMap<>();
      Path tmp = Path.of(System.getProperty("java.io.tmpdir"), "data-local-tmp");
      Files.createDirectories(tmp);
      m.put("/data/local/tmp", tmp);
      Path traces = tmp.resolve("perfetto-traces");
      Files.createDirectories(traces);
      m.put("/data/misc/perfetto-traces", traces);
      Application app = app();
      if (app != null) {
        Path data = app.getDataDir().toPath();
        m.put("/data/data/" + pkg(), data);
        m.put("/data/user/0/" + pkg(), data);
        Path sd = android.os.Environment.getExternalStorageDirectory().toPath();
        for (String s : List.of("/sdcard", "/storage/emulated/0", "/storage/self/primary", "/mnt/sdcard")) m.put(s, sd);
      }
      return m;
    }

    /** Names that only hold other names: listing / shows data, sdcard, storage. */
    private static Map<String, List<String>> virtual() {
      String pkg = pkg();
      Map<String, List<String>> v = new HashMap<>();
      v.put("/", List.of("data", "mnt", "sdcard", "storage"));
      v.put("/data", List.of("data", "local", "misc", "user"));
      v.put("/data/misc", List.of("perfetto-traces"));
      v.put("/data/data", List.of(pkg));
      v.put("/data/user", List.of("0"));
      v.put("/data/user/0", List.of(pkg));
      v.put("/data/local", List.of("tmp"));
      v.put("/mnt", List.of("sdcard"));
      v.put("/storage", List.of("emulated", "self"));
      v.put("/storage/emulated", List.of("0"));
      v.put("/storage/self", List.of("primary"));
      return v;
    }

    /** The host file for a device path, or null if it is not inside one of the mapped folders. */
    static Path host(String path, String cwd) throws IOException {
      String dev = normalize(path, cwd);
      for (Map.Entry<String, Path> m : mounts().entrySet()) {
        String root = m.getKey();
        if (dev.equals(root)) return m.getValue();
        if (dev.startsWith(root + "/")) return m.getValue().resolve(dev.substring(root.length() + 1));
      }
      return null;
    }

    static boolean isMountRoot(String dev) throws IOException {
      return mounts().containsKey(dev);
    }

    static boolean isDir(String dev) throws IOException {
      if (virtual().containsKey(dev)) return true;
      Path p = host(dev, "/");
      return p != null && Files.isDirectory(p);
    }

    /** mode, size, mtime (seconds) as sync's STAT reports them; mode 0 if there is nothing there. */
    static int[] stat(String dev, Path host) throws IOException {
      String d = normalize(dev, "/");
      if (virtual().containsKey(d)) return new int[] {DIR, 4096, (int) (System.currentTimeMillis() / 1000)};
      if (host == null || !Files.exists(host)) return new int[] {0, 0, 0};
      BasicFileAttributes at = Files.readAttributes(host, BasicFileAttributes.class);
      return new int[] {at.isDirectory() ? DIR : FILE, (int) Math.min(at.size(), Integer.MAX_VALUE), (int) at.lastModifiedTime().to(TimeUnit.SECONDS)};
    }

    static List<Entry> list(String dev) throws IOException {
      String d = normalize(dev, "/");
      List<Entry> out = new ArrayList<>();
      List<String> names = virtual().get(d);
      if (names != null) {
        int now = (int) (System.currentTimeMillis() / 1000);
        for (String n : names) out.add(new Entry(n, DIR, 4096, now));
        return out;
      }
      Path p = host(d, "/");
      if (p == null || !Files.isDirectory(p)) return out;
      try (Stream<Path> s = Files.list(p)) {
        for (Path c : (Iterable<Path>) s.sorted()::iterator) {
          int[] st = stat(d + "/" + c.getFileName(), c);
          out.add(new Entry(c.getFileName().toString(), st[0], st[1], st[2]));
        }
      }
      return out;
    }
  }
}
