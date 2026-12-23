package dev.apksim.video;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.MediaDataSource;
import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * What an app hands MediaExtractor or MediaMetadataRetriever (a path, a descriptor and a range of it, a content Uri, a
 * MediaDataSource), read at any position. A file is opened again by its descriptor's path, so the app may close its
 * own descriptor right after setDataSource and its offset never moves, as the dup() a device's media server holds.
 */
final class MediaInput implements MediaProbe.Source, Closeable {
  private final RandomAccessFile file;
  private final MediaDataSource source;
  private final byte[] bytes;
  private final long start;
  private final long size;

  MediaInput(RandomAccessFile file, MediaDataSource source, byte[] bytes, long start, long size) {
    this.file = file;
    this.source = source;
    this.bytes = bytes;
    this.start = start;
    this.size = size;
  }

  static MediaInput path(String path) throws IOException {
    if (path.startsWith("file:")) path = Uri.parse(path).getPath();
    return file(path, 0, -1);
  }

  /** Part of a file by its path, for a reader that opens it after the app closed its descriptor (MediaPlayer's sound). */
  static MediaInput region(String path, long start, long length) throws IOException {
    return file(path, start, length);
  }

  private static MediaInput file(String path, long start, long length) throws IOException {
    RandomAccessFile f = new RandomAccessFile(path, "r");
    return new MediaInput(f, null, null, start, range(f.length(), start, length));
  }

  private static long range(long whole, long start, long length) {
    return Math.max(0, Math.min(whole - start, length < 0 ? Long.MAX_VALUE : length));
  }

  static MediaInput descriptor(FileDescriptor fd, long start, long length) throws IOException {
    try {
      return file(dev.apksim.Descriptors.path(fd), start, length);
    } catch (IOException e) {
      // A file with no path any more (unlinked while open): its bytes are read once, in place. An interrupted thread's
      // channel read would close the app's descriptor, so the flag is put aside (as ShadowSimMediaPlayer does).
      boolean interrupted = Thread.interrupted();
      try {
        FileChannel ch = new FileInputStream(fd).getChannel();
        long n = range(ch.size(), start, length);
        if (n > 256 << 20) throw new IOException("a descriptor of " + n + " bytes with no path", e);
        ByteBuffer b = ByteBuffer.allocate((int) n);
        while (b.hasRemaining() && ch.read(b, start + b.position()) > 0) { }
        return new MediaInput(null, null, b.array(), 0, b.position());
      } finally {
        if (interrupted) Thread.currentThread().interrupt();
      }
    }
  }

  /** A local source's bytes, or null for one that is not local (http, rtsp: nothing here reads a network). */
  static MediaInput uri(Context context, Uri uri) throws IOException {
    String scheme = uri.getScheme();
    if (scheme == null || ContentResolver.SCHEME_FILE.equals(scheme)) return path(uri.getPath());
    if (!ContentResolver.SCHEME_CONTENT.equals(scheme) && !ContentResolver.SCHEME_ANDROID_RESOURCE.equals(scheme)) return null;
    try (AssetFileDescriptor afd = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
      if (afd == null) throw new FileNotFoundException(uri.toString());
      return descriptor(afd.getFileDescriptor(), afd.getStartOffset(), afd.getDeclaredLength());
    }
  }

  static MediaInput source(MediaDataSource s) throws IOException {
    long n = s.getSize();
    if (n >= 0) return new MediaInput(null, s, null, 0, n);
    // A source that does not know its size: read to its end.
    ByteArrayOutputStream all = new ByteArrayOutputStream();
    byte[] b = new byte[1 << 16];
    for (int r; all.size() < 256 << 20 && (r = s.readAt(all.size(), b, 0, b.length)) > 0; ) all.write(b, 0, r);
    return new MediaInput(null, null, all.toByteArray(), 0, all.size());
  }

  static MediaInput open(String path, java.util.Map<String, String> headers) throws IOException {
    if (MediaHttp.accepts(path)) return MediaHttp.open(path, headers, null);
    return local(path) ? path(path) : null;
  }

  static boolean local(String path) {
    return path.startsWith("/") || path.startsWith("file:") || !path.contains("://");
  }

  @Override
  public long length() {
    return size;
  }

  @Override
  public int read(long pos, byte[] b, int off, int len) throws IOException {
    if (pos < 0 || pos >= size) return -1;
    int n = (int) Math.min(len, size - pos);
    if (bytes != null) {
      System.arraycopy(bytes, (int) pos, b, off, n);
      return n;
    }
    if (source != null) return source.readAt(pos, b, off, n);
    synchronized (file) {
      file.seek(start + pos);
      return file.read(b, off, n);
    }
  }

  @Override
  public void close() throws IOException {
    if (file != null) file.close();
  }
}
