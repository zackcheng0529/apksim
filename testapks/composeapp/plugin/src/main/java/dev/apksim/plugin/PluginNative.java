package dev.apksim.plugin;

/** Natives of the plugin's own library (testapks/loader-fixture/pluginfixture.c), on the library path of its loader. */
public final class PluginNative {
  private PluginNative() {}

  /** System.loadLibrary from a class of this loader: what decides whose library path is looked in. */
  public static void load(String name) {
    System.loadLibrary(name);
  }

  public static void loadThroughRuntime(String name) {
    Runtime.getRuntime().loadLibrary(name);
  }

  public static void loadFile(String path) {
    System.load(path);
  }

  /** Bound by its exported name; 40 of it comes from the library that library needs. */
  public static native int answer();

  /** Exported by the plugin library's DT_NEEDED dependency, never passed to System.loadLibrary itself. */
  public static native int depAnswer();

  /** How many times JNI_OnLoad ran in this copy of the library. */
  public static native int loads();

  /** Registered by JNI_OnLoad, which finds this class by name. */
  public static native int registered(int n);

  /** FindClass of {@link Tone}, a class only this loader has. */
  public static native Class<?> findTone();

  /** What a test has JNI_OnLoad call. */
  public static Runnable whileLoading;

  /** Called by JNI_OnLoad between two FindClass. */
  static void loading() {
    if (whileLoading != null) whileLoading.run();
  }

  /** Calls dlopen(path, RTLD_NOW | (noload ? RTLD_NOLOAD : 0)) from the plugin's native code, returning the handle. */
  public static native long dlopenPath(String path, boolean noload);
}
