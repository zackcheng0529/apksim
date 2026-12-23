package dev.apksim;

import java.nio.file.Path;

/** Target of rewritten System/Runtime library-loading calls from app code. */
public final class Natives {
  private Natives() {}

  /**
   * The app loaded a SQLite library of its own (androidx.sqlite's bundled driver, SQLCipher...). The flight recorder's
   * checkpoints then do not open the app's databases with the framework's SQLite: POSIX locks are per process, and a
   * second library closing a file would drop the app's library's locks on it.
   */
  public static volatile boolean ownSqlite;

  /**
   * Whether the app has made a loader of DEX code (DexLoading): until it does, all code that loads a library is the
   * app's own, and nothing looks for who calls.
   */
  static volatile boolean otherLoaders;

  public static void loadLibrary(String name) {
    if (name.toLowerCase(java.util.Locale.ROOT).contains("sqlite")) ownSqlite = true;
    ClassLoader caller = otherLoader();
    if (caller != null) {
      // Runtime.loadLibrary0: the loader's own library path, and no other loader's.
      String file = DexLoading.findLibrary(caller, name);
      if (file == null) throw new UnsatisfiedLinkError(caller + " couldn't find \"" + mapLibraryName(name) + "\"");
      ElfLoader.loadFile(file, caller);
    } else {
      String added = AppLoader.addedLibrary(name);
      if (added != null) ElfLoader.loadFile(added, null);
      else ElfLoader.load("lib" + name + ".so");
    }
    Timing.mark("loaded lib" + name + ".so");
  }

  /**
   * The file at {@code path}, for the code that asks. For the app's own: a library already loaded for that file
   * (matched by device/inode or load path) is that one, and a path that is no library of this machine's (one built
   * from a device's folders) means the APK's of the name.
   */
  public static void load(String path) {
    if (path.toLowerCase(java.util.Locale.ROOT).contains("sqlite")) ownSqlite = true;
    ClassLoader caller = otherLoader();
    Path file = Path.of(path);
    if (caller != null) {
      if (path.contains("!/") || ElfLoader.loadable(file)) {
        ElfLoader.loadFile(path, caller);
        return;
      }
      if (java.nio.file.Files.exists(file)) throw new UnsatisfiedLinkError("dlopen failed: \"" + path + "\" is no library of this machine's");
      throw new UnsatisfiedLinkError("dlopen failed: library \"" + path + "\" not found");
    }
    if (!AppLoader.inLibraryDir(file) && ElfLoader.loadable(file)) ElfLoader.loadFile(path, null);
    else ElfLoader.load(file.getFileName().toString());
  }

  /** The class loader of the code calling System.load or loadLibrary when it is one the app made, else null. */
  private static ClassLoader otherLoader() {
    if (!otherLoaders) return null;
    Class<?> caller = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(
        frames -> frames.<Class<?>>map(StackWalker.StackFrame::getDeclaringClass).filter(c -> c != Natives.class).findFirst().orElse(null));
    ClassLoader loader = caller == null ? null : caller.getClassLoader();
    // (apksim's own loader, LiveInstrumentation's, holds an instrumentation's APK, whose libraries are looked up as the app's.)
    return loader == null || loader == Natives.class.getClassLoader() || loader.getClass().getName().startsWith("dev.apksim.") ? null : loader;
  }

  /** System.mapLibraryName as on Android: libNAME.so, whatever the host's convention (SoLoader builds paths with it). */
  public static String mapLibraryName(String name) {
    if (name == null) throw new NullPointerException("libname == null");
    return "lib" + name + ".so";
  }

  public static void runtimeLoadLibrary(Runtime rt, String name) {
    loadLibrary(name);
  }

  public static void runtimeLoad(Runtime rt, String path) {
    load(path);
  }
}
