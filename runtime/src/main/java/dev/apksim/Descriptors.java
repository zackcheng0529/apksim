package dev.apksim;

import android.system.ErrnoException;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowBlockGuardOs;
import org.robolectric.shadows.ShadowIoUtils;

/**
 * An open descriptor's file, its number and who closes it, for code outside this package too (the media stand-ins open
 * the file again for themselves).
 *
 * <p>On a device java.io.FileDescriptor has ART's own methods for the number and its owner (getInt$, setInt$, release$,
 * getOwnerId$, setOwnerId$, isSocket$), which the JDK's class lacks. Robolectric stands in for the first three where
 * framework code calls them; code that calls another ends in a NoSuchMethodError, so each framework method that does
 * and can run here has a shadow (scripts/stub-census.java fails for the next one). The owner is what the JDK has for it:
 * a FileDescriptor whose number the JDK closes, with the object or explicitly, has a cleanup, and one that merely names
 * a number (a SharedMemory's) has none.
 */
public final class Descriptors {
  private Descriptors() {}

  private static final Field FD;
  private static final Field CLEANUP;
  private static final Method SET;
  private static final Method CLOSE;
  private static final Method REGISTER;

  static {
    try {
      FD = FileDescriptor.class.getDeclaredField("fd");
      FD.setAccessible(true);
      CLEANUP = FileDescriptor.class.getDeclaredField("cleanup");
      CLEANUP.setAccessible(true);
      SET = FileDescriptor.class.getDeclaredMethod("set", int.class);
      SET.setAccessible(true);
      CLOSE = FileDescriptor.class.getDeclaredMethod("close");
      CLOSE.setAccessible(true);
      REGISTER = Class.forName("java.io.FileCleanable").getDeclaredMethod("register", FileDescriptor.class);
      REGISTER.setAccessible(true);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  /** The path of the file [fd] has open; IOException when it has none (closed, unlinked, a pipe). */
  public static String path(FileDescriptor fd) throws IOException {
    try {
      String p = RemoteFds.pathOf(fd);
      if (!java.nio.file.Files.isRegularFile(java.nio.file.Path.of(p))) throw new IOException("not a file: " + p);
      return p;
    } catch (ReflectiveOperationException e) {
      throw new IOException(e);
    }
  }

  /** The descriptor's number, -1 when closed or taken. */
  static int number(FileDescriptor fd) {
    try {
      return FD.getInt(fd);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A connected socket's descriptor. */
  static FileDescriptor of(java.net.Socket s) throws IOException {
    try {
      Method impl = java.net.Socket.class.getDeclaredMethod("getImpl");
      impl.setAccessible(true);
      Method fd = java.net.SocketImpl.class.getDeclaredMethod("getFileDescriptor");
      fd.setAccessible(true);
      return (FileDescriptor) fd.invoke(impl.invoke(s));
    } catch (ReflectiveOperationException e) {
      throw new IOException(e);
    }
  }

  /**
   * The descriptor's number, which is the caller's to close from here on: [fd] names nothing any more, and neither
   * closing it (or the stream it came from) nor collecting it closes the file. -1 when it was closed already.
   */
  static int take(FileDescriptor fd) {
    synchronized (fd) {
      int n = number(fd);
      set(fd, -1);  // drops the JDK's cleanup with the number
      return n;
    }
  }

  /** {@link #take}, with [fd] left owning a duplicate: for a file something else will still read through it. */
  static int takeLeavingCopy(FileDescriptor fd) throws IOException {
    synchronized (fd) {
      int copy = dup(number(fd));
      int n = take(fd);
      own(fd, copy);
      return n;
    }
  }

  /** A FileDescriptor that owns the number: closed with {@link #close}, or when nothing refers to it. */
  static FileDescriptor owning(int number) {
    FileDescriptor fd = new FileDescriptor();
    if (number >= 0) own(fd, number);
    return fd;
  }

  /** A FileDescriptor that only names the number: collecting it leaves the file open. */
  static FileDescriptor naming(int number) {
    FileDescriptor fd = new FileDescriptor();
    set(fd, number);
    return fd;
  }

  /** Leaves [fd] only naming its number, for something else that closes it. */
  static void disown(FileDescriptor fd) {
    synchronized (fd) {
      set(fd, take(fd));
    }
  }

  private static void own(FileDescriptor fd, int number) {
    set(fd, number);
    try {
      REGISTER.invoke(null, fd);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void set(FileDescriptor fd, int number) {
    try {
      SET.invoke(fd, number);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Os.close: [fd] names nothing from here on, and its number is closed once, whether [fd] owned it or only named it. An
   * IOException in the C library's words when it has none. The process's own input and output, which System.in and
   * System.out go on using, stay open.
   */
  static void close(FileDescriptor fd) throws IOException {
    synchronized (fd) {  // as the JDK's own close and set do
      int n = number(fd);
      if (n < 0) throw new IOException("Bad file descriptor");
      TOLD.remove(n);
      if (fd == FileDescriptor.in || fd == FileDescriptor.out || fd == FileDescriptor.err) return;
      if (n <= 2) {
        set(fd, -1);
        return;
      }
      try {
        if (CLEANUP.get(fd) == null) REGISTER.invoke(null, fd);
        CLOSE.invoke(fd);  // not by a stream of our own: a stream over fd may be closing it right now
      } catch (InvocationTargetException e) {
        throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
      } catch (IllegalAccessException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /**
   * The numbers the app was given or gave: getFd's, detachFd's, adoptFd's, and those fcntl and dup2 answered. A number names
   * whatever has it now, so this only tells the app's asking for it (dup2) from a guess.
   */
  private static final Map<Integer, WeakReference<FileDescriptor>> TOLD = new ConcurrentHashMap<>();
  private static final WeakReference<FileDescriptor> NO_HOLDER = new WeakReference<>(null);

  static int tell(int number) {
    TOLD.put(number, NO_HOLDER);
    return number;
  }

  /** The number of [fd], which is the app's for as long as [fd] has it: a stream or the collector may close it too. */
  static int tell(FileDescriptor fd) {
    int n = number(fd);
    if (n >= 0) TOLD.put(n, new WeakReference<>(fd));
    return n;
  }

  static boolean told(int number) {
    WeakReference<FileDescriptor> holder = TOLD.get(number);
    if (holder == null || holder == NO_HOLDER) return holder != null;
    FileDescriptor fd = holder.get();
    return fd != null && number(fd) == number;
  }

  /** {@link #dup(int)} of what [fd] has open; IOException when it is closed. */
  static int dup(FileDescriptor fd) throws IOException {
    synchronized (fd) {  // not closed, and its number not another file's, meanwhile
      return dup(number(fd));
    }
  }

  /** {@link #dup(FileDescriptor)} as a RandomAccessFile, which has no constructor for a descriptor: one opened on nothing gets it. */
  static java.io.RandomAccessFile dupAsFile(FileDescriptor fd) throws IOException {
    java.io.RandomAccessFile f = new java.io.RandomAccessFile("/dev/null", "rw");
    close(f.getFD());
    own(f.getFD(), dup(fd));
    return f;
  }

  /** Channels over the app's own [fd], for one call: a kept one would make a call wait for another thread's read. */
  static FileChannel reads(FileDescriptor fd) {
    return channel(fd, true);
  }

  static FileChannel writes(FileDescriptor fd) {
    return channel(fd, false);
  }

  private static Method open;
  private static final Closeable NOBODY = () -> {};

  /** Not a stream's: [fd] would keep every stream made over it until it is collected itself. */
  private static FileChannel channel(FileDescriptor fd, boolean read) {
    try {
      if (open == null) {
        Method m = Class.forName("sun.nio.ch.FileChannelImpl").getMethod("open", FileDescriptor.class, String.class, boolean.class,
            boolean.class, boolean.class, boolean.class, Closeable.class);
        m.setAccessible(true);
        open = m;
      }
      // With no parent, the channel would close the file when it is collected.
      return uninterruptible((FileChannel) open.invoke(null, fd, null, read, !read, false, false, NOBODY));
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Method uninterruptible;

  /** [ch], which would close its file when its thread is interrupted: a system call goes on, and the descriptor is the app's. */
  static FileChannel uninterruptible(FileChannel ch) {
    try {
      if (uninterruptible == null) {
        Method m = Class.forName("sun.nio.ch.FileChannelImpl").getMethod("setUninterruptible");
        m.setAccessible(true);
        uninterruptible = m;
      }
      uninterruptible.invoke(ch);
      return ch;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static MethodHandle fcntl;

  /** A new number for the same open file, sharing its offset. */
  static int dup(int number) throws IOException {
    boolean mac = System.getProperty("os.name").startsWith("Mac");
    int copy;
    try {
      synchronized (Descriptors.class) {
        if (fcntl == null) {
          Linker l = Linker.nativeLinker();
          fcntl = l.downcallHandle(l.defaultLookup().find("fcntl").orElseThrow(),
              FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
              Linker.Option.firstVariadicArg(2));
        }
      }
      copy = (int) fcntl.invokeExact(number, mac ? 67 : 1030 /* F_DUPFD_CLOEXEC */, 0);
    } catch (Throwable e) {
      throw new IOException(e);
    }
    if (copy < 0) throw new IOException("fcntl(F_DUPFD_CLOEXEC) failed for descriptor " + number);
    return copy;
  }

  /** IoUtils.acquireRawFd asks ART who owns the descriptor (getOwnerId$, fdsan's tag); here nobody is tagged. */
  @Implements(className = "libcore.io.IoUtils", isInAndroidSdk = false)
  public static class ShadowSimIoUtils extends ShadowIoUtils {
    @Implementation
    protected static int acquireRawFd(FileDescriptor fd) {
      return take(fd);
    }
  }
  /** Where Os.close ends (Libcore.os is a BlockGuardOs); Robolectric's does nothing. */
  @Implements(className = "libcore.io.BlockGuardOs", isInAndroidSdk = false)
  public static class ShadowSimBlockGuardOs extends ShadowBlockGuardOs {
    @Implementation
    @Override
    protected void close(FileDescriptor fd) throws ErrnoException {
      if (LocalSockets.close(fd)) return;
      try {
        Descriptors.close(fd);
      } catch (IOException e) {
        throw Errnos.of("close", e);
      }
    }
  }

  /**
   * IoUtils.close and closeQuietly, the framework's streams' and ParcelFileDescriptor's. libcore's own takes the number out
   * of the FileDescriptor and closes that, and the JDK's cleanup, left on the object, would close it again.
   */
  @Implements(className = "libcore.io.IoBridge", isInAndroidSdk = false)
  public static class ShadowSimIoBridge {
    @Implementation
    protected static void closeAndSignalBlockedThreads(FileDescriptor fd) throws IOException {
      if (fd != null && fd.valid()) close(fd);
    }
  }
}
