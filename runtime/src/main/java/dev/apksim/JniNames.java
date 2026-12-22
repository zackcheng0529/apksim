package dev.apksim;

import dev.apksim.dex.ArtAccess;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * {@code ClassLoader.loadClass} for a name as JNI spells it ("a/b/C", "[I"). ART turns the name it is given into a
 * descriptor, slashes or dots alike, so every loader takes both spellings, from native code and from Java. The JDK's
 * loaders refuse slashes: for a class on the class path with NoClassDefFoundError ("IllegalName: a/b/C"), which code
 * that expects ClassNotFoundException does not catch. That refusal is in the JDK's own loader, which a loader the app
 * wrote reaches through {@code ClassLoader.loadClass}, so libcore's version of that method is here: Chromium's native
 * code (the embedded Cronet) asks a loader of its own for "internal/J/N" (issue 1067).
 *
 * <p>Native code comes by the JNI bridges (native/jninames.h), Java code by the translator ({@code
 * MethodTranslator.byJniName}), which asks {@link #is} before each call of {@code loadClass} and leaves the call as it
 * was for any other name, and passes the Method of each {@code Method.invoke} through {@link #method}.
 */
public final class JniNames {
  private JniNames() {}

  private static final Class<?>[] PUBLIC = {String.class}, PROTECTED = {String.class, boolean.class};

  public static boolean is(String name) {
    return name != null && (name.startsWith("[") || name.indexOf('/') >= 0);
  }

  /** As {@link #is(String)}: the arguments of {@code loadClass(String, boolean)}, copied from the top of the stack. */
  public static boolean is(String name, boolean resolve) {
    return is(name);
  }

  /** {@code loader.loadClass(name)}, for any name. */
  public static Class<?> load(ClassLoader loader, String name) throws ClassNotFoundException {
    if (!is(name) || !takesDots(loader) && overrides(loader, PUBLIC)) return loader.loadClass(name);
    return loadProtected(loader, name);
  }

  /** {@code loader.loadClass(name, false)} for a JNI name, which {@code ClassLoader.loadClass(name)} comes to. */
  public static Class<?> loadProtected(ClassLoader loader, String name) throws ClassNotFoundException {
    return loadProtected(loader, name, false);
  }

  /** As above, {@code resolve} as the caller has it: libcore's method does not read it, an override of the app's may. */
  public static Class<?> loadProtected(ClassLoader loader, String name, boolean resolve) throws ClassNotFoundException {
    if (takesDots(loader)) {
      return Class.forName(name.replace('/', '.'), false, AppLoader.isCurrent(loader) ? ClassLoader.getSystemClassLoader() : loader);
    }
    if (overrides(loader, PROTECTED)) return DexLoading.<Class<?>, ClassNotFoundException>call(Loads.LOAD_CLASS, loader, name, resolve);
    return loadInherited(loader, name, resolve);
  }

  /**
   * libcore's {@code ClassLoader.loadClass(name, resolve)} for a JNI name, what {@code super.loadClass} is to a loader:
   * the class if it is loaded, else the parent's, else its own {@code findClass}, which gets the name as it came. It
   * does not read {@code resolve}, and asks the parent with false.
   */
  public static Class<?> loadInherited(ClassLoader loader, String name, boolean resolve) throws ClassNotFoundException {
    if (takesDots(loader)) return loadProtected(loader, name);  // native code's call: its findClass is the JDK's too
    String dots = name.replace('/', '.');
    Class<?> loaded = DexLoading.<Class<?>, RuntimeException>call(DexLoading.FIND_LOADED, loader, dots);
    if (loaded != null) return loaded;
    ClassLoader parent = loader.getParent();
    try {
      return parent != null ? loadProtected(parent, name) : Class.forName(dots, false, null);
    } catch (ClassNotFoundException e) {
      return DexLoading.<Class<?>, ClassNotFoundException>call(DexLoading.FIND_CLASS, loader, name);
    }
  }

  /** The JDK's loaders and the runtime's: no code of the app's in them sees the name, which they know with dots. */
  private static boolean takesDots(ClassLoader loader) {
    return loader.getClass().getClassLoader() == null || AppLoader.isCurrent(loader)
        || loader instanceof LiveInstrumentation.Loader || loader instanceof org.robolectric.internal.bytecode.SandboxClassLoader;
  }

  /** Whether the loader's class, or one above it, has a {@code loadClass} of its own. */
  private static boolean overrides(ClassLoader loader, Class<?>[] parameters) {
    for (Class<?> c = loader.getClass(); c != ClassLoader.class; c = c.getSuperclass()) {
      try {
        c.getDeclaredMethod("loadClass", parameters);
        return true;
      } catch (NoSuchMethodException e) {
        // the next one up
      } catch (LinkageError e) {
        return true;  // a method of it names a class the app lacks: it cannot be told, so the loader is asked
      }
    }
    return false;
  }

  /**
   * The method app code's {@code m.invoke(receiver, args)} runs: the one {@link ArtAccess} answers, or for a class
   * loader's {@code loadClass} with a JNI name the method here, which gets {@link #arguments}. The call itself stays
   * the app's, so what is thrown comes in an InvocationTargetException as ever. For javax.xml's parser factories it is
   * {@link AndroidXml}'s, as for a call.
   */
  public static Method method(Method m, Object receiver, Object[] args, Class<?> caller) {
    Method open = ArtAccess.method(m, receiver, caller);
    // (Static methods: a receiver is ignored.)
    if (open != null && open.getName().startsWith("new") && java.lang.reflect.Modifier.isStatic(open.getModifiers())) {
      return AndroidXml.reflected(open);
    }
    return receiver instanceof ClassLoader && open != null ? reflected(open, receiver, args) : open;
  }

  /** What {@code m}, from {@link #method}, takes for the app's {@code args}: {@code args}, or with the loader before them. */
  public static Object[] arguments(Method m, Object receiver, Object[] args) {
    if (!(receiver instanceof ClassLoader) || m == null || m.getDeclaringClass() != JniNames.class) return args;
    return args.length == 1 ? new Object[] {receiver, args[0]} : new Object[] {receiver, args[0], args[1]};
  }

  /** A call the JDK would refuse ({@code m} is not accessible, the arguments are not its own) is left for it to refuse. */
  private static Method reflected(Method m, Object receiver, Object[] args) {
    if (!"loadClass".equals(m.getName()) || args == null || args.length == 0 || !(args[0] instanceof String name) || !is(name)
        || Modifier.isStatic(m.getModifiers()) || m.getReturnType() != Class.class
        || !m.getDeclaringClass().isInstance(receiver)) return m;
    Class<?>[] parameters = m.getParameterTypes();
    if (parameters.length != args.length || parameters[0] != String.class) return m;
    boolean resolve = args.length == 2 && parameters[1] == boolean.class && args[1] instanceof Boolean;
    if (args.length != 1 && !resolve) return m;
    boolean open = Modifier.isPublic(m.getModifiers()) && Modifier.isPublic(m.getDeclaringClass().getModifiers());
    if (!open && !ArtAccess.accessible(m)) return m;
    return resolve ? Reflected.LOAD_PROTECTED : Reflected.LOAD;
  }

  private static final class Reflected {
    static final Method LOAD, LOAD_PROTECTED;

    static {
      try {
        LOAD = JniNames.class.getMethod("load", ClassLoader.class, String.class);
        LOAD_PROTECTED = JniNames.class.getMethod("loadProtected", ClassLoader.class, String.class, boolean.class);
      } catch (ReflectiveOperationException e) {
        throw new ExceptionInInitializerError(e);
      }
    }
  }

  private static final class Loads {
    static final Method LOAD_CLASS;

    static {
      try {
        LOAD_CLASS = ClassLoader.class.getDeclaredMethod("loadClass", PROTECTED);
        LOAD_CLASS.setAccessible(true);
      } catch (ReflectiveOperationException e) {
        throw new ExceptionInInitializerError(e);
      }
    }
  }
}
