package dev.apksim;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Packages installed over adb (`adb install`, `pm install`) beside the running app. One instance runs one app, so
 * what can be installed is an APK that only brings an instrumentation (a tool's on-device server, such as the Android
 * CLI's layout server), which `am instrument` then runs in this process (LiveInstrumentation). Installing the running
 * app's own APK again succeeds when it is the same file. Maestro also ships a companion APK containing the
 * driver's dependencies. It is loaded only with the test APK, never launched as another app.
 */
public final class Packages {
  static final String MAESTRO = "dev.mobile.maestro";
  static final String MAESTRO_TEST = MAESTRO + ".test";

  /** AndroidJUnitRunner reads its own manifest before it parses the command line. */
  public static android.content.pm.InstrumentationInfo instrumentationInfo(android.content.ComponentName name) {
    Installed p = get(name.getPackageName());
    if (p == null || !name.getClassName().equals(p.instrumentation())) return null;
    android.content.pm.InstrumentationInfo info = new android.content.pm.InstrumentationInfo();
    info.packageName = p.pkg();
    info.name = p.instrumentation();
    info.targetPackage = p.target();
    info.sourceDir = p.apk().toString();
    return info;
  }

  /** An installed package: its APK (copied into this instance's scratch folder) and its first instrumentation. */
  record Installed(String pkg, Path apk, String instrumentation, String target) {}

  private static final Map<String, Installed> INSTALLED = new ConcurrentHashMap<>();

  private Packages() {}

  static Installed get(String pkg) {
    return INSTALLED.get(pkg);
  }

  static List<Installed> all() {
    return new ArrayList<>(INSTALLED.values());
  }

  static boolean uninstall(String pkg) {
    Installed i = INSTALLED.remove(pkg);
    if (i == null) return false;
    try {
      Files.deleteIfExists(i.apk);
    } catch (IOException e) {
      // A running instrumentation still has it mapped; the scratch folder goes when the instance exits.
    }
    return true;
  }

  static boolean installed(String pkg) {
    return INSTALLED.containsKey(pkg);
  }

  /** Installs an APK file, as `pm install` does, and returns pm's answer: "Success" or "Failure [REASON: why]". */
  static String install(Path apk) {
    String[] info;
    try {
      info = manifest(apk);
    } catch (Exception e) {
      return "Failure [INSTALL_PARSE_FAILED_NOT_APK: " + e.getMessage() + "]";
    }
    String pkg = info[0];
    String running = System.getProperty("apksim.package");
    if (pkg.equals(running)) {
      String appApk = System.getProperty("apksim.apk");
      try {
        if (appApk != null && Files.mismatch(apk, Path.of(appApk)) == -1) return "Success";
      } catch (IOException e) {
        // Treated as a different build.
      }
      // Another build of the running app: the instance is launched again with it, data kept (Restarts.reinstall).
      String why = Restarts.reinstall(apk, pkg, 500);
      if (why == null) return "Success";
      return "Failure [INSTALL_FAILED_INTERNAL_ERROR: apksim runs one app per instance and " + pkg
          + " is running from another build (" + why + "); relaunch apksim with the new APK]";
    }
    if (info[1] == null && !pkg.equals(MAESTRO)) {
      return "Failure [INSTALL_FAILED_INTERNAL_ERROR: apksim runs one app per instance (" + running
          + "); beside it, it installs only APKs that bring an instrumentation]";
    }
    try {
      Path dir = Path.of(System.getProperty("java.io.tmpdir"), "packages");
      Files.createDirectories(dir);
      Path to = dir.resolve(pkg + "-" + System.nanoTime() + ".apk");
      Files.copy(apk, to, StandardCopyOption.REPLACE_EXISTING);
      Installed old = INSTALLED.put(pkg, new Installed(pkg, to, info[1], info[2]));
      if (old != null && LiveInstrumentation.running(pkg) == null) Files.deleteIfExists(old.apk);
      System.err.println("[apksim] adb: installed " + pkg + " (instrumentation " + info[1] + ")");
      return "Success";
    } catch (IOException e) {
      return "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE: " + e.getMessage() + "]";
    }
  }

  /**
   * Installs a base APK and its splits (`adb install-multiple`, one install session's APKs; or splits alone with `-p`,
   * added to the installed package), as `pm install-commit` does. One instance runs one app, launched from its set of
   * splits (Splits), so a set of the running app succeeds when every APK is the one it runs (a split for another ABI,
   * which the launch left out as Play would, included); another build of it, or splits of another app, are refused
   * with the reason, as {@link #install} refuses a single APK.
   */
  static String installSplits(List<Path> apks) {
    if (apks.isEmpty()) return "Failure [INSTALL_FAILED_INVALID_APK: no APKs in the session]";
    String pkg = null;
    Path base = null;
    List<String[]> infos = new ArrayList<>();
    for (Path apk : apks) {
      String[] info;
      try {
        info = Splits.packageAndSplit(apk);
      } catch (Exception e) {
        return "Failure [INSTALL_PARSE_FAILED_NOT_APK: " + e.getMessage() + "]";
      }
      if (pkg != null && !pkg.equals(info[0])) {
        return "Failure [INSTALL_FAILED_INVALID_APK: split " + info[1] + " is of " + info[0] + ", not " + pkg + "]";
      }
      pkg = info[0];
      if (info[1].isEmpty()) {
        if (base != null) return "Failure [INSTALL_FAILED_INVALID_APK: two base APKs in one session]";
        base = apk;
      }
      infos.add(info);
    }
    String running = System.getProperty("apksim.package");
    if (!pkg.equals(running)) {
      if (base == null) return "Failure [INSTALL_FAILED_INVALID_APK: splits of " + pkg + ", which is not installed]";
      String instrumentation;
      try {
        instrumentation = manifest(base)[1];
      } catch (Exception e) {
        return "Failure [INSTALL_PARSE_FAILED_NOT_APK: " + e.getMessage() + "]";
      }
      return instrumentation == null
          ? "Failure [INSTALL_FAILED_INTERNAL_ERROR: apksim runs one app per instance (" + running
              + "); beside it, it installs only APKs that bring an instrumentation]"
          : "Failure [INSTALL_FAILED_INTERNAL_ERROR: apksim installs an instrumentation as a single APK, not with splits]";
    }
    String again = "Failure [INSTALL_FAILED_INTERNAL_ERROR: apksim runs one app per instance and " + pkg
        + " is running from another build; relaunch apksim with the new set of APKs]";
    try {
      String appApk = System.getProperty("apksim.apk");
      if (base != null && (appApk == null || Files.mismatch(base, Path.of(appApk)) != -1)) return again;
      Splits.Apks set = Splits.current();
      String ownAbi = Splits.ownAbiSplit();
      for (int i = 0; i < apks.size(); i++) {
        String name = infos.get(i)[1];
        if (name.isEmpty()) continue;
        int at = set == null ? -1 : set.names().indexOf(name);
        if (at < 0) {
          if (Splits.isOtherAbi(name, ownAbi)) continue;  // left out on this machine, as the launch left it out
          return "Failure [INSTALL_FAILED_INTERNAL_ERROR: " + pkg + " is running without split " + name
              + "; relaunch apksim with the new set of APKs]";
        }
        if (Files.mismatch(apks.get(i), set.splits().get(at)) != -1) return again;
      }
    } catch (IOException e) {
      return again;
    }
    return "Success";
  }

  /** {package, instrumentation class or null, its target package or null}. */
  private static String[] manifest(Path apk) throws Exception {
    String xml;
    try (ZipFile zip = new ZipFile(apk.toFile())) {
      var entry = zip.getEntry("AndroidManifest.xml");
      if (entry == null) throw new IOException("no AndroidManifest.xml");
      try (InputStream in = zip.getInputStream(entry)) {
        xml = Axml.decode(in.readAllBytes());
      }
    }
    Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))).getDocumentElement();
    String pkg = root.getAttribute("package");
    NodeList list = root.getElementsByTagName("instrumentation");
    if (list.getLength() == 0) return new String[] {pkg, null, null};
    Element e = (Element) list.item(0);
    String name = e.getAttribute("android:name");
    if (name.startsWith(".")) name = pkg + name;
    else if (!name.contains(".")) name = pkg + "." + name;
    return new String[] {pkg, name, e.getAttribute("android:targetPackage")};
  }
}
