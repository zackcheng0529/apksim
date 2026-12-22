package dev.apksim;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * {@code adb install} of another build of the running app (issue 1143). A device stops the app's process, puts the new
 * APKs in place and keeps the app's data. Here the process is the device as well, so the instance restarts (Restarts)
 * with the launch's options, in its data slot, running a copy of the new build: {@code STATE/cache/updates/ID/}, a
 * {@code base.apk} or a folder of a set of splits. The file the launch named is never touched, and an instance launched from
 * it again runs that file. The adb connections go on in the new process (AdbServer.handOver), which answers the install
 * once the new build is loaded (AdbServer.loaded), so {@code Success} means it is in place.
 *
 * <p>What the next instance needs besides {@code -Dapksim.restart} is in {@code ID/handover}, read once: the runtime
 * permissions the user granted, the install time, the instrumentations installed beside the app, and where each adb
 * stream was. {@code ID/tmp} is /data/local/tmp on its way there. The folder is locked while an instance runs from it and deleted when that one ends; what a killed one
 * leaves goes with the next install or cache sweep.
 */
final class Updates {
  /** The build this process runs, or null when it is the launch's own. */
  private static volatile String id;
  private static DataInputStream handover;
  private static FileLock lock;  // for the life of the process
  private static volatile boolean kept;
  private static Map<String, String> runningKeys;
  private static Set<String> runningCerts;

  private static final long RECENT_MS = 10 * 60_000L;

  private Updates() {}

  static String id() {
    return id;
  }

  private static Path root() {
    return Path.of(System.getProperty("apksim.cacheRoot"), "updates");
  }

  static String failure(String why) {
    return "Failure [INSTALL_FAILED_INTERNAL_ERROR: " + System.getProperty("apksim.package") + " is running from another build, and "
        + why + "; relaunch apksim with the new APK]";
  }

  // ---------------------------------------------------------------- the running build

  /**
   * Notes the running build's content keys and certificates once the launch is over: Gradle writes the next build over
   * the file this one was launched from, before it installs it.
   */
  static void rememberRunning() {
    if (AdbServer.port == 0 || TestActivities.testRun()) return;
    Thread t = new Thread(() -> {
      try {
        Thread.sleep(2000);
        running();
      } catch (IOException | InterruptedException e) {
        // Read when it is asked for.
      }
    }, "apksim-installed-build");
    t.setDaemon(true);
    t.setPriority(Thread.MIN_PRIORITY);
    t.start();
  }

  private static synchronized Map<String, String> running() throws IOException {
    if (runningKeys != null) return runningKeys;
    Path base = Path.of(System.getProperty("apksim.apk"));
    Splits.Apks set = Splits.current();
    Map<String, String> keys = new LinkedHashMap<>();
    // A single APK's key is in its cache entry's name, whatever its file holds by now.
    String entry = Path.of(System.getProperty("apksim.cache")).getFileName().toString();
    keys.put("", set == null ? entry.substring(entry.length() - 16) : ApkCache.key(base));
    for (int i = 0; set != null && i < set.names().size(); i++) keys.put(set.names().get(i), ApkCache.key(set.splits().get(i)));
    runningCerts = readableCerts(base);
    return runningKeys = keys;
  }

  /** The signing certificates, or none for an unsigned APK, which apksim runs too. */
  private static Set<String> certs(Path apk) throws IOException {
    Set<String> out = new HashSet<>();
    var c = dev.apksim.serve.ApkSigners.certificatesOf(apk);
    if (c != null) for (byte[] der : c.certs()) out.add(java.util.HexFormat.of().formatHex(der));
    return out;
  }

  /** {@link #certs}; none for a signature nothing here can read, too. */
  private static Set<String> readableCerts(Path apk) {
    try {
      return certs(apk);
    } catch (IOException e) {
      return Set.of();
    }
  }

  /**
   * Whether these APKs of the running app are the ones it runs: all of them, or with [partial] (splits added to the
   * installed package, `install-multiple -p`) those that are given. A split for another ABI is one the launch left out.
   * One with the same content signed with another key is not: its content key can be the same, as apksigner pads the
   * signing block.
   */
  static boolean same(List<Path> apks, List<String> names, boolean partial) throws IOException {
    Map<String, String> running = running();
    Set<String> missing = new HashSet<>(running.keySet());
    for (int i = 0; i < apks.size(); i++) {
      String name = names.get(i);
      if (Splits.isOtherAbi(name, Splits.ownAbiSplit())) continue;
      if (!ApkCache.key(apks.get(i)).equals(running.get(name)) || !readableCerts(apks.get(i)).equals(runningCerts)) return false;
      missing.remove(name);
    }
    return partial || missing.isEmpty();
  }

  // ---------------------------------------------------------------- the install

  /** What a build's manifest says that an install checks. */
  private record Manifest(long version, String split, boolean launcher) {}

  private static Manifest manifest(Path apk) throws IOException {
    byte[] raw;
    try (var zip = new java.util.zip.ZipFile(apk.toFile()); var in = zip.getInputStream(zip.getEntry("AndroidManifest.xml"))) {
      raw = in.readAllBytes();
    }
    String[] head = {"0", "0", ""};
    boolean[] launcher = {false};
    Set<String> filter = new HashSet<>();
    Axml.parse(raw, Integer.MAX_VALUE, false, new Axml.Visitor() {
      @Override
      public void startTag(String tag, Map<String, String> a) {
        String name = a == null ? "" : a.getOrDefault("android:name", "");
        if (tag.equals("manifest") && a != null) {
          head[0] = a.getOrDefault("android:versionCode", "0");
          head[1] = a.getOrDefault("android:versionCodeMajor", "0");
          head[2] = a.getOrDefault("split", "");
        } else if (tag.equals("intent-filter")) {
          filter.clear();
        } else if (tag.equals("action") || tag.equals("category")) {
          filter.add(name);
        }
      }

      @Override
      public void endTag(String tag) {
        if (tag.equals("intent-filter") && filter.contains("android.intent.action.MAIN")
            && (filter.contains("android.intent.category.LAUNCHER") || filter.contains("android.intent.category.HOME"))) launcher[0] = true;
      }
    });
    return new Manifest(version(head[0], head[1]), head[2], launcher[0]);
  }

  private static long version(String code, String major) {
    try {
      return Long.decode(major) << 32 | Long.decode(code) & 0xffffffffL;
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private static long runningVersion() throws IOException {
    String xml = Files.readString(Path.of(System.getProperty("apksim.cache"), "AndroidManifest.xml"));
    var m = java.util.regex.Pattern.compile("\\sandroid:(versionCode|versionCodeMajor)=\"([^\"]*)\"")
        .matcher(xml.substring(0, xml.indexOf('>', xml.indexOf("<manifest")) + 1));
    String code = "0";
    String major = "0";
    while (m.find()) {
      if (m.group(1).equals("versionCode")) code = m.group(2);
      else major = m.group(2);
    }
    return version(code, major);
  }

  /**
   * Installs these APKs, another build of the running app, with pm's [options]: checks them as a device does, then
   * restarts the instance with them. Returns only pm's "Failure [...]"; [leaving] is called once nothing but the
   * restart is left, to note where the calling stream goes on.
   */
  static synchronized String install(List<Path> apks, List<String> options, java.util.concurrent.Callable<?> leaving) throws Exception {
    String pkg = System.getProperty("apksim.package");
    String why = TestActivities.testRun() ? "a test run keeps its build"
        : BeamSandbox.ON || Restarts.mode() == Restarts.SESSION ? "a browser session keeps the build it was started with"
        : System.getProperty("apksim.recordProfile") != null || System.getProperty("apksim.recordStartupProfile") != null ? "--record-profile records one build"
        : Restarts.launchedOnce();
    if (why != null) return failure(why);
    if (options.contains("-R")) {
      return "Failure [INSTALL_FAILED_ALREADY_EXISTS: Attempt to re-install " + pkg + " without first uninstalling.]";
    }
    sweep();
    String next = UUID.randomUUID().toString().replace("-", "");
    Path dir = root().resolve(next);
    String r;
    AdbServer.Handed handed = null;
    try {
      r = stage(pkg, dir, apks, options);
      if (r == null) {
        try (DataOutputStream to = new DataOutputStream(Files.newOutputStream(dir.resolve("handover")))) {
          text(to, id == null ? "" : id);
          text(to, permissions(options));
          to.writeLong(firstInstalled());
          List<Packages.Installed> beside = Packages.all();
          to.writeInt(beside.size());
          for (int i = 0; i < beside.size(); i++) Files.copy(beside.get(i).apk(), dir.resolve("beside-" + i + ".apk"));
          leaving.call();
          ByteArrayOutputStream streams = new ByteArrayOutputStream();
          handed = AdbServer.handOver(new DataOutputStream(streams));
          to.write(streams.toByteArray());
        }
        // Not left in this process's scratch folder: another launch, or a standby booting, sweeps that once it has ended.
        move(pushed(), dir.resolve("tmp"));
        System.err.println("[apksim] restart: adb installed another build of " + pkg + " (version " + manifest(base(dir)).version
            + "); launching it");
        r = "Failure [INSTALL_FAILED_INTERNAL_ERROR: could not restart: " + Restarts.update(next, handed.sockets) + "]";
        System.err.println("[apksim] adb: " + r);
      }
    } catch (java.util.zip.ZipException e) {
      r = "Failure [INSTALL_PARSE_FAILED_NOT_APK: " + e.getMessage() + "]";
    } catch (java.nio.file.FileSystemException e) {
      r = "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE: " + e + "]";
    } catch (IOException e) {
      r = "Failure [INSTALL_FAILED_INVALID_APK: " + e.getMessage() + "]";
    } finally {
      // Not reached when the restart worked: this build runs on.
      if (handed != null) kept = false;
      try {
        move(dir.resolve("tmp"), pushed());
      } catch (IOException e) {
        System.err.println("[apksim] update: /data/local/tmp is lost: " + e);
      }
      Storage.deleteTree(dir);
      if (handed != null) AdbServer.resume(handed);
    }
    return r;
  }

  /** /data/local/tmp (AdbShell.Paths). */
  private static Path pushed() {
    return Path.of(System.getProperty("java.io.tmpdir"), "data-local-tmp");
  }

  private static void move(Path from, Path to) throws IOException {
    if (!Files.isDirectory(from)) return;
    try {
      Files.move(from, to);
    } catch (IOException e) {  // the cache on a volume of its own (a container's)
      FlightRecorder.cloneTree(from, to, List.of(), new ArrayList<>());
      Storage.deleteTree(from);
    }
  }

  private static Path base(Path dir) {
    Path set = dir.resolve("app");
    return Files.isDirectory(set) ? set.resolve("base.apk") : dir.resolve("base.apk");
  }

  /** Copies the build into [dir] and checks the copy. Returns why it is refused, as a device words it, or null. */
  private static String stage(String pkg, Path dir, List<Path> apks, List<String> options) throws IOException {
    Path set = dir.resolve("app");
    Files.createDirectories(set);
    Map<String, Path> build = new LinkedHashMap<>();
    boolean hasBase = false;
    Map<String, String> installed = Map.of();
    for (Path apk : apks) hasBase |= Splits.packageAndSplit(apk)[1].isEmpty();
    if (!hasBase) {
      if (!options.contains("-p")) return "Failure [INSTALL_FAILED_INVALID_APK: Full install must include a base package]";
      build.put("", Path.of(System.getProperty("apksim.apk")));
      Splits.Apks now = Splits.current();
      installed = running();
      for (int i = 0; now != null && i < now.names().size(); i++) build.put(now.names().get(i), now.splits().get(i));
    }
    for (Path apk : apks) build.put(Splits.packageAndSplit(apk)[1], apk);
    Set<Path> given = Set.copyOf(apks);
    Set<String> certs = null;
    long version = 0;
    for (Map.Entry<String, Path> e : build.entrySet()) {
      String split = e.getKey();
      Path to = set.resolve(split.isEmpty() ? "base.apk" : "split_" + split.replaceAll("[^A-Za-z0-9._-]", "_") + ".apk");
      Path from = e.getValue();
      if (!given.contains(from) && !(Files.exists(from) && ApkCache.key(from).equals(installed.get(split)))) {
        return "Failure [INSTALL_FAILED_INTERNAL_ERROR: " + from.getFileName() + ", which " + pkg + " was launched from, has changed since;"
            + " install the base and every split together]";
      }
      Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
      e.setValue(to);
    }
    List<String> order = new ArrayList<>(build.keySet());
    order.sort(null);  // the base's name is the empty one
    for (String split : order) {
      Path apk = build.get(split);
      Set<String> own;
      try {
        own = certs(apk);
        if (!own.isEmpty()) dev.apksim.serve.ApkSigners.of(apk);
      } catch (IOException e) {
        return "Failure [INSTALL_PARSE_FAILED_NO_CERTIFICATES: Failed to collect certificates from " + apk.getFileName() + ": "
            + e.getMessage() + "]";
      }
      Manifest m = manifest(apk);
      if (certs == null) {
        certs = own;
        version = m.version;
        if (!m.launcher && !AppInfo.noActivity()) {
          return "Failure [INSTALL_FAILED_INTERNAL_ERROR: this build has no launcher activity for apksim to start]";
        }
      } else if (!own.equals(certs)) {
        return "Failure [INSTALL_FAILED_INVALID_APK: " + apk.getFileName() + " signatures are inconsistent]";
      } else if (m.version != version) {
        return "Failure [INSTALL_FAILED_INVALID_APK: " + apk.getFileName() + " version code " + m.version + " inconsistent with " + version + "]";
      }
    }
    // PackageManagerServiceUtils.verifySignatures and checkDowngrade. An unsigned build no device installs; apksim runs
    // one, so it updates another unsigned one.
    running();
    if (certs.isEmpty() && !runningCerts.isEmpty()) {
      return "Failure [INSTALL_PARSE_FAILED_NO_CERTIFICATES: Failed to collect certificates from base.apk: it is not signed]";
    }
    if (!certs.equals(runningCerts)) {
      return "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package " + pkg + " signatures do not match newer version; ignoring!]";
    }
    long current = runningVersion();
    if (version < current && !options.contains("-d")) {
      return "Failure [INSTALL_FAILED_VERSION_DOWNGRADE: Downgrade detected: Update version code " + version
          + " is older than current " + current + "]";
    }
    if (build.size() == 1) {
      Files.move(build.get(""), dir.resolve("base.apk"));
      Files.delete(set);
    } else {
      try {
        Splits.choose(new ArrayList<>(build.values()), set);
      } catch (IOException e) {
        return "Failure [INSTALL_FAILED_INVALID_APK: " + e.getMessage() + "]";
      }
    }
    return null;
  }

  /** The runtime permissions the new build starts with: every one with -g, else as they are now (InstallState's list). */
  private static String permissions(List<String> options) {
    if (options.contains("-g") || options.contains("--grant-runtime-permissions")) return "+*";
    var app = AdbShell.app();
    List<String> runtime = InstallState.granted(app, true);
    runtime.removeAll(InstallState.granted(app, false));
    StringBuilder b = new StringBuilder();
    for (String p : runtime) {
      boolean granted = app.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED;
      b.append(b.isEmpty() ? "" : ",").append(granted ? '+' : '-').append(p);
    }
    return b.toString();
  }

  private static long firstInstalled() {
    try {
      var app = AdbShell.app();
      return app.getPackageManager().getPackageInfo(app.getPackageName(), 0).firstInstallTime;
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      return 0;
    }
  }

  // ---------------------------------------------------------------- the next instance

  /** The build this launch runs in place of its command line's: an APK, or a folder of a set of splits. Null when none. */
  static Path take() {
    String update = Restarts.updateId();
    if (update == null) return null;
    Path dir = root().resolve(update);
    Path app = Files.isDirectory(dir.resolve("app")) ? dir.resolve("app") : dir.resolve("base.apk");
    if (!Files.exists(app)) {
      System.err.println("[apksim] the build adb installed is gone (" + dir + "): running the launch's own");
      return null;
    }
    id = update;
    Standby.onHalt(() -> {
      if (!kept) Storage.deleteTree(dir);
    });
    try {
      lock = FileChannel.open(dir.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).tryLock();
      Path file = dir.resolve("handover");
      if (!Files.exists(file)) return app;  // the app restarted itself since
      DataInputStream from = new DataInputStream(new java.io.ByteArrayInputStream(Files.readAllBytes(file)));
      Files.delete(file);
      String previous = text(from), permissions = text(from);
      long firstInstall = from.readLong();
      int beside = from.readInt();
      handover = from;  // read up to the adb connections, whatever fails below
      if (previous.matches("[a-f0-9]{32}")) Storage.deleteTree(root().resolve(previous));
      String set = System.getProperty("apksim.maestroPermissions", "");
      System.setProperty("apksim.maestroPermissions", set + (set.isEmpty() ? "" : ",") + permissions);
      System.setProperty("apksim.firstInstallTime", String.valueOf(firstInstall));
      System.setProperty("apksim.updated", "true");  // read inside the sandbox: InstallState, LaunchBroadcasts, SlotDevice
      for (int i = 0; i < beside; i++) Packages.keep(dir.resolve("beside-" + i + ".apk"));
      Files.createDirectories(pushed().getParent());
      move(dir.resolve("tmp"), pushed());
    } catch (Exception e) {
      System.err.println("[apksim] update: " + e);
    }
    return app;
  }

  /** Whether this launch is the first of a build adb just installed over another. */
  static boolean justInstalled() {
    return Boolean.getBoolean("apksim.updated");
  }

  /** Goes on with the last instance's adb connections. Returns whether there are any. */
  static boolean adopt() {
    int[] sockets = Restarts.updateId() == null ? new int[0] : Standby.handedSockets();
    if (sockets.length == 0) return false;
    try {
      if (handover != null) return AdbServer.adopt(handover, sockets);
      AdbServer.drop(sockets, 0);
      return false;
    } catch (IOException e) {
      System.err.println("[apksim] adb: the last instance's connections: " + e);
      return false;
    }
  }

  /** This process's build stays for the instance that takes its place (Restarts). */
  static void keep() {
    kept = true;
    if (id == null) return;
    try {  // not old to a sweep that comes while neither process has it locked
      Files.setLastModifiedTime(root().resolve(id), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
    } catch (IOException e) {
      // As it was.
    }
  }

  /** Deletes the builds of instances that were killed: not locked, and not one an instance is about to take. */
  static void sweep() {
    if (!Files.isDirectory(root())) return;
    try (Stream<Path> dirs = Files.list(root())) {
      for (Path d : (Iterable<Path>) dirs::iterator) {
        if (d.getFileName().toString().equals(id)
            || System.currentTimeMillis() - Files.getLastModifiedTime(d).toMillis() < RECENT_MS) continue;
        boolean free;
        try (FileChannel ch = FileChannel.open(d.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
          free = ch.tryLock() != null;
        }
        if (free) Storage.deleteTree(d);
      }
    } catch (IOException | java.io.UncheckedIOException e) {
      // The next one's.
    }
  }

  // DataOutputStream.writeUTF takes 64 KB at most; an adb command line can be longer.
  static void text(DataOutputStream to, String s) throws IOException {
    byte[] b = s.getBytes(StandardCharsets.UTF_8);
    to.writeInt(b.length);
    to.write(b);
  }

  static String text(DataInputStream from) throws IOException {
    return new String(from.readNBytes(from.readInt()), StandardCharsets.UTF_8);
  }
}
