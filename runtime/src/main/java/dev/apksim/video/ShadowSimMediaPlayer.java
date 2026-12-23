package dev.apksim.video;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.net.Uri;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.HttpCookie;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.util.DataSource;
import org.robolectric.util.ReflectionHelpers;

/**
 * MediaPlayer over files: a data source nobody registered with addMediaInfo() is a sound or movie of the length its
 * container says (see {@link MediaProbe}) that plays silently and unseen, so prepare, start, onPrepared, getDuration,
 * a movie's getVideoWidth/Height and onCompletion are as on a device, where Robolectric's ShadowMediaPlayer throws
 * "Don't know what to do with dataSource" and ended the app (issue 488). A source registered by someone else stays as
 * registered; one this class registered is probed again at every call (Robolectric's keys are coarse: every
 * MediaDataSource is one key, a path its string, so a file rewritten in place or another MediaDataSource would get the
 * first one's duration). A local file that cannot be opened throws FileNotFoundException, as a device does. A source
 * whose length nothing here can read (a file of another kind) gets a placeholder length in a running instance; in
 * a test run it stays Robolectric's error, since a test that forgot addMediaInfo() should hear of it.
 */
@Implements(MediaPlayer.class)
public class ShadowSimMediaPlayer extends ShadowMediaPlayer {
  /** The MediaInfo this class put there, which it may therefore replace. */
  private static final Map<DataSource, MediaInfo> OURS = new ConcurrentHashMap<>();

  private static final boolean TEST_RUN = System.getProperty("apksim.instrument") != null;

  private int width, height;
  /** What the sound is read from once playback starts ({@link MediaSound}); null: silent. */
  private volatile Input soundSource;
  private MediaSound sound;
  private android.media.AudioAttributes attributes;
  private android.media.PlaybackParams params;
  private float leftVolume = 1, rightVolume = 1;
  private boolean loops;
  private volatile Input remote;
  private Thread download;
  private MediaInfo preparedInfo;

  /** A source's duration, -1 when it cannot be read. */
  private interface Probe {
    int durationMs() throws IOException;
  }

  private interface Input {
    MediaInput open() throws IOException;
  }

  private static void known(DataSource ds, Probe probe) throws IOException {
    MediaInfo there = getMediaInfo(ds);
    if (there != null && there != OURS.get(ds)) return;
    Map<DataSource, Exception> failing = ReflectionHelpers.getStaticField(ShadowMediaPlayer.class, "exceptions");
    if (failing.containsKey(ds)) return;  // addException(): the source's own failure, whatever is there
    int ms = probe.durationMs();
    if (TEST_RUN && ms < 0) return;
    MediaInfo info = new MediaInfo(ms < 0 ? MediaProbe.UNKNOWN_MS : ms, 0);
    OURS.put(ds, info);
    addMediaInfo(ds, info);
  }

  /** A movie's picture size, for getVideoWidth/Height once prepared; none for a sound or a source not read here. */
  private void size(Input input) {
    soundSource = input;
    width = height = 0;
    try (MediaInput in = input.open()) {
      dimensions(in);
    } catch (IOException | RuntimeException e) {
      // it plays without one
    }
  }

  private record Size(int width, int height) {}
  private static Size sizeOf(MediaInput in) {
    try {
      if (in != null && Mp4.looksLike(in)) {
        Mp4.Track t = Mp4.read(in).first(true);
        if (t != null) return t.rotation == 90 || t.rotation == 270 ? new Size(t.height, t.width) : new Size(t.width, t.height);
      }
    } catch (IOException | RuntimeException e) {
      // it plays without one
    }
    return new Size(0, 0);
  }

  private void dimensions(MediaInput in) {
    Size size = sizeOf(in);
    width = size.width;
    height = size.height;
  }

  @Implementation
  @Override
  protected int getVideoWidth() {
    int set = super.getVideoWidth();
    return set != 0 || !ready() ? set : width;
  }

  @Implementation
  @Override
  protected int getVideoHeight() {
    int set = super.getVideoHeight();
    return set != 0 || !ready() ? set : height;
  }

  private boolean ready() {
    return switch (getState()) {
      case PREPARED, STARTED, PAUSED, STOPPED, PLAYBACK_COMPLETED -> true;
      default -> false;
    };
  }

  /**
   * The duration of the app's descriptor, read in place. Positional reads leave its offset alone, and nothing here
   * closes it: a channel read on an interrupted thread would close the stream and with it the app's descriptor
   * (ClosedByInterruptException), so the flag is cleared for the read and put back after.
   */
  private static int fdDuration(FileDescriptor fd, long offset, long length) {
    boolean interrupted = Thread.interrupted();
    try {
      FileChannel ch = new FileInputStream(fd).getChannel();
      long size = Math.max(0, Math.min(ch.size() - offset, length < 0 ? Long.MAX_VALUE : length));
      return MediaProbe.readMs(new MediaProbe.Source() {
        @Override public long length() { return size; }
        @Override public int read(long pos, byte[] b, int off, int len) throws IOException {
          if (pos >= size) return -1;
          return ch.read(ByteBuffer.wrap(b, off, (int) Math.min(len, size - pos)), offset + pos);
        }
      });
    } catch (Exception e) {
      return -1;
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  /** A local file's duration; FileNotFoundException when it cannot be read, as a device's setDataSource throws. */
  private static int pathDuration(String path) throws IOException {
    try (RandomAccessFile f = new RandomAccessFile(path, "r")) {
      return MediaProbe.readMs(new MediaProbe.Source() {
        @Override public long length() throws IOException { return f.length(); }
        @Override public int read(long pos, byte[] b, int off, int len) throws IOException {
          f.seek(pos);
          return f.read(b, off, len);
        }
      });
    }
  }

  private static boolean local(String path) {
    return path.startsWith("/") || path.startsWith("file:");
  }

  private static String filePath(String path) {
    return path.startsWith("file:") ? Uri.parse(path).getPath() : path;
  }

  private static int uriDuration(Context context, Uri uri) throws IOException {
    String scheme = uri.getScheme();
    if (scheme == null || ContentResolver.SCHEME_FILE.equals(scheme)) return pathDuration(uri.getPath());
    if (!ContentResolver.SCHEME_CONTENT.equals(scheme) && !ContentResolver.SCHEME_ANDROID_RESOURCE.equals(scheme)) {
      return -1;  // http(s), rtsp...: nothing to read here
    }
    try (AssetFileDescriptor afd = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
      if (afd == null) return -1;
      return fdDuration(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
    } catch (FileNotFoundException | SecurityException e) {
      // A device's MediaPlayer falls back to the Uri as a string here and fails at prepare; a placeholder length
      // keeps the app going.
      return -1;
    }
  }

  /** Registration only. In particular a UI thread calling prepareAsync must never wait for the server. */
  private void remote(DataSource ds, String path, Map<String, String> headers, List<HttpCookie> cookies) throws IOException {
    width = height = 0;
    known(ds, () -> {
      Map<String, String> copy = headers == null ? null : Map.copyOf(headers);
      List<HttpCookie> jar = cookies == null ? null : List.copyOf(cookies);
      remote = () -> MediaHttp.open(path, copy, jar);
      return MediaProbe.UNKNOWN_MS;
    });
  }

  private record Movie(int duration, Size size) {}
  private static Movie fetch(Input source) throws IOException {
    try (MediaInput in = source.open()) {
      return new Movie(MediaProbe.durationMs(in), sizeOf(in));
    }
  }

  private void loaded(Movie movie) {
    width = movie.size.width;
    height = movie.size.height;
    preparedInfo = new MediaInfo(movie.duration, 0);
    remote = null;
    download = null;
  }

  @Override
  public MediaInfo getMediaInfo() {
    return preparedInfo == null ? super.getMediaInfo() : preparedInfo;
  }

  @Implementation
  @Override
  protected void prepare() {
    if (remote != null) {
      try {
        loaded(fetch(remote));
      } catch (IOException e) {
        setState(State.ERROR);
        ShadowSimMediaPlayer.<RuntimeException>raise(e);
      }
    }
    super.prepare();
  }

  // ShadowMediaPlayer omits the checked exception from MediaPlayer.prepare().
  @SuppressWarnings("unchecked")
  private static <T extends Throwable> void raise(Throwable e) throws T { throw (T) e; }

  @Implementation
  @Override
  protected void prepareAsync() {
    Input source = remote;
    if (source == null) {
      super.prepareAsync();
      return;
    }
    // A negative delay asks Robolectric to enter PREPARING without scheduling its own callback.
    preparedInfo = new MediaInfo(MediaProbe.UNKNOWN_MS, -1);
    super.prepareAsync();
    android.os.Handler handler = getHandler();
    download = Thread.ofPlatform().daemon().name("apksim-media-download").unstarted(() -> {
      Movie movie;
      try {
        movie = fetch(source);
      } catch (IOException | RuntimeException error) {
        handler.post(() -> {
          if (source != remote || getState() != State.PREPARING) return;
          cancelDownload();
          invokeErrorListener(MediaPlayer.MEDIA_ERROR_UNKNOWN, MediaPlayer.MEDIA_ERROR_IO);
        });
        return;
      }
      handler.post(() -> {
        if (source != remote || getState() != State.PREPARING) return;
        loaded(movie);
        invokePreparedListener();
      });
    });
    download.start();
  }

  private void cancelDownload() {
    remote = null;
    preparedInfo = null;
    if (download != null) download.interrupt();
    download = null;
  }

  @Implementation @Override protected void _reset() { cancelDownload(); silence(); soundSource = null; params = null; super._reset(); }
  @Implementation @Override protected void _release() { cancelDownload(); silence(); soundSource = null; super._release(); }

  // ---- Sound (a running instance on a Mac): MediaSound follows the states Robolectric keeps.

  /** A descriptor's sound is read later, by its path as it is now: the app may close the descriptor meanwhile. */
  private void soundOf(FileDescriptor fd, long offset, long length) {
    try {
      String path = dev.apksim.Descriptors.path(fd);
      soundSource = () -> MediaInput.region(path, offset, length);
    } catch (IOException | RuntimeException e) {
      soundSource = null;  // a file with no path: silent
    }
  }

  private void silence() {
    if (sound != null) sound.release();
    sound = null;
  }

  @Implementation
  @Override
  protected void start() {
    boolean ended = getState() == State.PLAYBACK_COMPLETED;
    super.start();
    if (TEST_RUN || getState() != State.STARTED) return;
    Input source = soundSource;
    if (sound == null && source != null) {
      sound = MediaSound.of(source::open, attributes);
      if (sound != null) {
        sound.setVolume(leftVolume, rightVolume);
        sound.setLooping(loops);
        int at = getCurrentPositionRaw();
        if (at > 0 && !ended) sound.seekTo(at);
      }
    }
    if (sound != null) {
      if (ended) sound.seekTo(0);
      sound.start();
    }
  }

  @Implementation
  @Override
  protected void _pause() {
    super._pause();
    if (sound != null) sound.pause();
  }

  @Implementation
  @Override
  protected void _stop() {
    super._stop();
    silence();  // prepared again before it plays again
  }

  @Implementation
  @Override
  protected void seekTo(long msec, int mode) {
    super.seekTo(msec, mode);
    if (sound != null) sound.seekTo(msec);
  }

  @Implementation
  @Override
  protected void seekTo(int msec) {
    super.seekTo(msec);
    if (sound != null) sound.seekTo(msec);
  }

  @Implementation
  @Override
  protected void setVolume(float left, float right) {
    super.setVolume(left, right);
    leftVolume = left;
    rightVolume = right;
    if (sound != null) sound.setVolume(left, right);
  }

  @Implementation
  @Override
  protected void setLooping(boolean looping) {
    super.setLooping(looping);
    loops = looping;
    if (sound != null) sound.setLooping(looping);
  }

  @Implementation
  @Override
  protected void setAudioAttributes(android.media.AudioAttributes a) {
    super.setAudioAttributes(a);
    attributes = a;
  }

  /**
   * Robolectric has neither, so the framework's own answered null, and a caller that sets a speed on what it is given
   * (Flutter's audioplayers, before every start) threw a NullPointerException: no sound, and an error to the app.
   * As on a device, a speed other than 0 starts a player that is prepared or paused, and 0 pauses one that plays. The
   * speed itself is kept and not applied: positions and the sound run at 1.
   */
  @Implementation
  protected android.media.PlaybackParams getPlaybackParams() {
    if (params == null) params = new android.media.PlaybackParams().allowDefaults();
    android.media.PlaybackParams copy = new android.media.PlaybackParams().allowDefaults();
    try {
      copy.setSpeed(params.getSpeed());
    } catch (IllegalStateException unset) {
      copy.setSpeed(1f);
    }
    try {
      copy.setPitch(params.getPitch());
    } catch (IllegalStateException unset) {
      copy.setPitch(1f);
    }
    return copy;
  }

  @Implementation
  protected void setPlaybackParams(android.media.PlaybackParams p) {
    if (p == null) throw new IllegalArgumentException("params is null");
    params = p;
    float speed;
    try {
      speed = p.getSpeed();
    } catch (IllegalStateException unset) {
      return;
    }
    State state = getState();
    if (speed != 0f && (state == State.PREPARED || state == State.PAUSED || state == State.PLAYBACK_COMPLETED)) {
      ReflectionHelpers.<MediaPlayer>getField(this, "player").start();
    } else if (speed == 0f && state == State.STARTED) {
      ReflectionHelpers.<MediaPlayer>getField(this, "player").pause();
    }
  }

  @Implementation
  @Override
  protected void setDataSource(String path) throws IOException {
    if (MediaHttp.accepts(path)) {
      remote(DataSource.toDataSource(path), path, null, null);
      super.setDataSource(path);
      return;
    }
    known(DataSource.toDataSource(path), () -> local(path) ? pathDuration(filePath(path)) : -1);
    super.setDataSource(path);
    size(() -> MediaInput.local(path) ? MediaInput.path(path) : null);
  }

  @Implementation
  @Override
  protected void setDataSource(String path, Map<String, String> headers) throws IOException {
    if (MediaHttp.accepts(path)) {
      remote(DataSource.toDataSource(path, headers), path, headers, null);
      super.setDataSource(path, headers);
      return;
    }
    known(DataSource.toDataSource(path, headers), () -> local(path) ? pathDuration(filePath(path)) : -1);
    super.setDataSource(path, headers);
    size(() -> MediaInput.local(path) ? MediaInput.path(path) : null);
  }

  // Robolectric's (Context, Uri) and (Context, Uri, Map) overloads call this one.
  @Implementation
  @Override
  protected void setDataSource(Context context, Uri uri, Map<String, String> headers, List<HttpCookie> cookies) throws IOException {
    if (MediaHttp.accepts(uri.toString())) {
      remote(DataSource.toDataSource(context, uri, headers, cookies), uri.toString(), headers, cookies);
      super.setDataSource(context, uri, headers, cookies);
      return;
    }
    known(DataSource.toDataSource(context, uri, headers, cookies), () -> uriDuration(context, uri));
    super.setDataSource(context, uri, headers, cookies);
    size(() -> MediaInput.uri(context, uri));
  }

  @Implementation
  @Override
  protected void setDataSource(FileDescriptor fd, long offset, long length) throws IOException {
    known(DataSource.toDataSource(fd, offset, length), () -> fdDuration(fd, offset, length));
    super.setDataSource(fd, offset, length);
    size(() -> MediaInput.descriptor(fd, offset, length));
    soundOf(fd, offset, length);
  }

  @Implementation
  @Override
  protected void setDataSource(AssetFileDescriptor afd) throws IOException {
    known(DataSource.toDataSource(afd), () -> fdDuration(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength()));
    super.setDataSource(afd);
    size(() -> MediaInput.descriptor(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength()));
    soundOf(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
  }

  // The app's own reader is not called: it may block on a network or decrypt as it goes. A placeholder length.
  @Implementation
  @Override
  protected void setDataSource(MediaDataSource source) throws IOException {
    known(DataSource.toDataSource(source), () -> -1);
    super.setDataSource(source);
  }
}
