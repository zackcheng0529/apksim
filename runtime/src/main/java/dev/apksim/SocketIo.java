package dev.apksim;

import android.system.ErrnoException;
import android.system.OsConstants;
import java.io.FileDescriptor;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;

/**
 * recv, send and poll on a connected socket's descriptor, for the android.system.Os calls of an app that reads a
 * LocalSocket through getFileDescriptor() (LocalSockets): the host's calls ({@link Libc}), with Android's flags. A
 * blocking call waits in short polls and takes the descriptor's lock only around a call that cannot block, so a close
 * from another thread ends it and never hands it another file's number.
 */
final class SocketIo {
  private SocketIo() {}

  // Linux's flags, which OsConstants does not have, and the host's.
  private static final int ANDROID_DONTWAIT = 0x40;
  private static final int ANDROID_NOSIGNAL = 0x4000;
  // On a Mac MSG_NBIO too: its send(2) takes no notice of MSG_DONTWAIT and blocks.
  private static final int DONTWAIT = HostOs.MAC ? 0x80 | 0x20000 : ANDROID_DONTWAIT;
  private static final int NOSIGNAL = HostOs.MAC ? 0x80000 : ANDROID_NOSIGNAL;
  private static final int SLICE_MS = 100;

  /** recv(2) into [to] from its position, which moves on; 0 at the end of the stream. */
  static int receive(FileDescriptor fd, ByteBuffer to, int flags, int timeoutMs) throws ErrnoException {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment bytes = arena.allocate(Math.max(1, to.remaining()));
      int n = transfer("recvfrom", "recv", fd, bytes, to.remaining(), flags, OsConstants.POLLIN, deadline(timeoutMs));
      to.put(bytes.asSlice(0, n).asByteBuffer());
      return n;
    }
  }

  /** send(2) of what [from] has left, which moves on by what was taken: all, unless MSG_DONTWAIT, or an error after some. */
  static int send(FileDescriptor fd, ByteBuffer from, int flags, int timeoutMs) throws ErrnoException {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment bytes = arena.allocate(Math.max(1, from.remaining()));
      bytes.asByteBuffer().put(from.duplicate());
      long deadline = deadline(timeoutMs);
      int size = from.remaining();
      int n = 0;
      try {
        do {
          n += transfer("sendto", "send", fd, bytes.asSlice(n), size - n, flags | ANDROID_NOSIGNAL, OsConstants.POLLOUT, deadline);
        } while (n < size && (flags & ANDROID_DONTWAIT) == 0);
      } catch (ErrnoException e) {
        if (n == 0) throw e;
      }
      from.position(from.position() + n);
      return n;
    }
  }

  private static long deadline(int timeoutMs) {
    return timeoutMs == 0 ? Long.MAX_VALUE : System.nanoTime() / 1_000_000 + timeoutMs;
  }

  /** One call that moves something, or an error: EAGAIN after [deadline], as with a socket's SO_RCVTIMEO and SO_SNDTIMEO. */
  private static int transfer(String call, String function, FileDescriptor fd, MemorySegment bytes, long size, int flags, int event,
      long deadline) throws ErrnoException {
    // MSG_OOB and MSG_PEEK have one number; the others' differ, and none is needed yet.
    int same = flags & (OsConstants.MSG_OOB | OsConstants.MSG_PEEK);
    if ((flags & ~(ANDROID_DONTWAIT | ANDROID_NOSIGNAL)) != same) throw new ErrnoException(call, OsConstants.EINVAL);
    int host = same | DONTWAIT | ((flags & ANDROID_NOSIGNAL) != 0 ? NOSIGNAL : 0);
    while (true) {
      try {
        synchronized (fd) {
          if (!fd.valid()) throw new ErrnoException(call, OsConstants.EBADF);
          return (int) Libc.callLong(function, Descriptors.number(fd), bytes, size, host);
        }
      } catch (ErrnoException e) {
        if (e.errno != OsConstants.EAGAIN || (flags & ANDROID_DONTWAIT) != 0) throw new ErrnoException(call, e.errno);
      }
      long left = deadline - System.nanoTime() / 1_000_000;
      if (left <= 0) throw new ErrnoException(call, OsConstants.EAGAIN);
      poll(fd, event, (int) Math.min(SLICE_MS, left));
    }
  }

  /** poll(2) of one descriptor: what is ready of [events], and POLLERR, POLLHUP or POLLNVAL; 0 when the time is up. */
  static int poll(FileDescriptor fd, int events, int timeoutMs) throws ErrnoException {
    int number = Descriptors.number(fd);
    if (number < 0) return OsConstants.POLLNVAL;
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment p = arena.allocate(8, 4);  // struct pollfd: int fd, short events, short revents; the same bits on both
      p.set(ValueLayout.JAVA_INT, 0, number);
      p.set(ValueLayout.JAVA_SHORT, 4, (short) events);
      Object one = 1;  // nfds_t is an int on a Mac and a long on Linux
      if (!HostOs.MAC) one = 1L;
      return Libc.call("poll", p, one, timeoutMs) == 0 ? 0 : p.get(ValueLayout.JAVA_SHORT, 6);
    }
  }
}
