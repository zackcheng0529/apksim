package dev.apksim;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ThreadPoolExecutor.setCorePoolSize from app code (MethodTranslator). The JDK refuses a core size above the pool's
 * maximum with an IllegalArgumentException; Android took that check out again, for "a commonly used third party
 * library that does something like exec.setCorePoolSize(N) before doing exec.setMaxPoolSize(N)" ("Android-changed" in
 * libcore's ojluni ThreadPoolExecutor, android16-release). Picasso does: its network listener killed an app at startup
 * (issue 1194). Such a size is set here as libcore sets it; every other call stays the app's own.
 */
public final class ThreadPools {
  private ThreadPools() {}

  /**
   * Whether {@code pool.setCorePoolSize(size)} is one ART takes and the JDK does not. An app's override runs as it is:
   * its super call comes here. Called through an interface of the app's, [pool] may be anything.
   */
  public static boolean aboveMaximum(Object pool, int size) {
    if (!(pool instanceof ThreadPoolExecutor p) || !superAboveMaximum(p, size)) return false;
    try {
      return pool.getClass().getMethod("setCorePoolSize", int.class).getDeclaringClass() == ThreadPoolExecutor.class;
    } catch (NoSuchMethodException | LinkageError e) {  // (a method of the pool's names a class the app lacks)
      return false;
    }
  }

  /** The same for {@code super.setCorePoolSize(size)}. */
  public static boolean superAboveMaximum(ThreadPoolExecutor pool, int size) {
    if (pool.getClass().getClassLoader() == null) return size > pool.getMaximumPoolSize();
    try {
      return size > Jdk.MAXIMUM.getInt(pool);  // a class of the app's may report another
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  /** libcore's setCorePoolSize after its check, whose fields and methods the JDK's class has too: no getter an app may override. */
  public static void setCorePoolSize(ThreadPoolExecutor pool, int size) {
    try {
      int delta = size - Jdk.CORE.getInt(pool);
      Jdk.CORE.setInt(pool, size);
      if ((int) Jdk.WORKERS.invoke(null, ((AtomicInteger) Jdk.CTL.get(pool)).get()) > size) {
        Jdk.INTERRUPT_IDLE.invoke(pool);
      } else if (delta > 0) {
        BlockingQueue<?> queue = (BlockingQueue<?>) Jdk.QUEUE.get(pool);
        int k = Math.min(delta, queue.size());
        while (k-- > 0 && (boolean) Jdk.ADD_WORKER.invoke(pool, null, true)) {
          if (queue.isEmpty()) break;
        }
      }
    } catch (InvocationTargetException e) {
      // What starting a thread throws: the pool's ThreadFactory is the app's, and memory can run out.
      if (e.getCause() instanceof RuntimeException r) throw r;
      if (e.getCause() instanceof Error r) throw r;
      throw new IllegalStateException(e.getCause());
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  /** ThreadPoolExecutor's private members, opened when a call first needs them: no other launch pays for it. */
  private static final class Jdk {
    static final Field CORE, MAXIMUM, CTL, QUEUE;
    static final Method WORKERS, INTERRUPT_IDLE, ADD_WORKER;

    static {
      try {
        Method opens = Module.class.getDeclaredMethod("implAddOpensToAllUnnamed", String.class);
        opens.setAccessible(true);
        opens.invoke(Object.class.getModule(), "java.util.concurrent");
        CORE = field("corePoolSize");
        MAXIMUM = field("maximumPoolSize");
        CTL = field("ctl");
        QUEUE = field("workQueue");
        WORKERS = method("workerCountOf", int.class);
        INTERRUPT_IDLE = method("interruptIdleWorkers");
        ADD_WORKER = method("addWorker", Runnable.class, boolean.class);
      } catch (ReflectiveOperationException e) {
        throw new ExceptionInInitializerError(e);
      }
    }

    private static Field field(String name) throws NoSuchFieldException {
      Field f = ThreadPoolExecutor.class.getDeclaredField(name);
      f.setAccessible(true);
      return f;
    }

    private static Method method(String name, Class<?>... parameters) throws NoSuchMethodException {
      Method m = ThreadPoolExecutor.class.getDeclaredMethod(name, parameters);
      m.setAccessible(true);
      return m;
    }
  }
}
