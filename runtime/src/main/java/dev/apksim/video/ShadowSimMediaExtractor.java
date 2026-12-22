package dev.apksim.video;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowMediaExtractor;
import org.robolectric.shadows.util.DataSource;
import org.robolectric.util.ReflectionHelpers;

/**
 * MediaExtractor on real files: an MP4's (M4A, 3GP, MOV; fragmented too) tracks, formats and samples, from its boxes
 * ({@link Mp4}), where Robolectric's knows only what a test registered with addTrack() and answered no tracks for
 * everything else, an Ogg file's Opus ({@link OggOpus}: voice notes), and a WebM's Opus, VP8, VP9 and AV1 ({@link WebM}).
 * Several tracks may be selected, and samples come in time order across them, as on a device. A source somebody
 * registered keeps Robolectric's behaviour. Another container (Ogg Vorbis, MP3...) still has no tracks, with a line on
 * stderr saying so, as before. HTTP sources are spooled before the first read.
 */
@Implements(MediaExtractor.class)
public class ShadowSimMediaExtractor extends ShadowMediaExtractor {
  private MediaInput input;
  private Mp4 mp4;
  private boolean[] selected;
  private int[] next;

  private interface Open {
    MediaInput open() throws IOException;
  }

  /** Opens an unregistered source; whether it is one this class answers for. */
  private boolean real(DataSource ds, Open open) throws IOException {
    close();
    Map<?, ?> registered = ReflectionHelpers.getStaticField(ShadowMediaExtractor.class, "tracksMap");
    if (registered.containsKey(ds)) return false;
    MediaInput in = open.open();
    if (in == null) return false;
    try {
      Mp4 found = Mp4.looksLike(in) ? Mp4.read(in) : WebM.looksLike(in) ? WebM.read(in) : OggOpus.read(in);
      if (found == null) {
        in.close();
        if (in.length() == 0) throw new IOException("Failed to instantiate extractor.");
        System.err.println("[apksim] MediaExtractor: not an MP4, a WebM or an Ogg Opus file with a track it reads here: no tracks");
        return false;
      }
      mp4 = found;
      input = in;
      selected = new boolean[mp4.tracks.size()];
      next = new int[selected.length];
      return true;
    } catch (IOException e) {
      in.close();
      throw new IOException("Failed to instantiate extractor.", e);
    }
  }

  private void close() {
    mp4 = null;
    if (input == null) return;
    try {
      input.close();
    } catch (IOException ignored) {
      // a file only read
    }
    input = null;
  }

  @Implementation
  @Override
  protected void setDataSource(AssetFileDescriptor afd) {
    unchecked(() -> {
      if (!real(DataSource.toDataSource(afd), () -> MediaInput.descriptor(afd.getFileDescriptor(), afd.getStartOffset(), afd.getDeclaredLength()))) super.setDataSource(afd);
    });
  }

  @Implementation
  @Override
  @SuppressWarnings("rawtypes")
  protected void setDataSource(Context context, Uri uri, Map headers) {
    unchecked(() -> {
      if (!real(DataSource.toDataSource(context, uri, headers), () -> MediaHttp.accepts(uri.toString()) ? MediaHttp.open(uri.toString(), headers, null) : MediaInput.uri(context, uri))) super.setDataSource(context, uri, headers);
    });
  }

  @Implementation
  @Override
  protected void setDataSource(FileDescriptor fd) {
    unchecked(() -> {
      if (!real(DataSource.toDataSource(fd), () -> MediaInput.descriptor(fd, 0, -1))) super.setDataSource(fd);
    });
  }

  @Implementation
  @Override
  protected void setDataSource(FileDescriptor fd, long offset, long length) {
    unchecked(() -> {
      if (!real(DataSource.toDataSource(fd, offset, length), () -> MediaInput.descriptor(fd, offset, length))) super.setDataSource(fd, offset, length);
    });
  }

  @Implementation
  @Override
  protected void setDataSource(MediaDataSource source) {
    unchecked(() -> {
      if (!real(DataSource.toDataSource(source), () -> MediaInput.source(source))) super.setDataSource(source);
    });
  }

  @Implementation
  @Override
  protected void setDataSource(String path) {
    unchecked(() -> {
      if (!real(DataSource.toDataSource(path), () -> MediaInput.open(path, null))) super.setDataSource(path);
    });
  }

  @Implementation
  @Override
  @SuppressWarnings("rawtypes")
  protected void setDataSource(String path, Map headers) {
    unchecked(() -> {
      if (!real(DataSource.toDataSource(path), () -> MediaInput.open(path, headers))) super.setDataSource(path, headers);
    });
  }

  private interface Io {
    void run() throws IOException;
  }

  /** Robolectric's signatures leave out the IOException every setDataSource declares; it goes to the app all the same. */
  private static void unchecked(Io io) {
    try {
      io.run();
    } catch (IOException e) {
      ShadowSimMediaExtractor.<RuntimeException>sneak(e);
    }
  }

  @SuppressWarnings("unchecked")
  private static <T extends Throwable> void sneak(Throwable e) throws T {
    throw (T) e;
  }

  @Implementation
  @Override
  protected int getTrackCount() {
    return mp4 == null ? super.getTrackCount() : mp4.tracks.size();
  }

  private Mp4.Track track(int index) {
    if (index < 0 || index >= selected.length) throw new IllegalArgumentException("track " + index + " of " + selected.length);
    return mp4.tracks.get(index);
  }

  @Implementation
  @Override
  protected MediaFormat getTrackFormat(int index) {
    return mp4 == null ? super.getTrackFormat(index) : format(mp4, track(index));
  }

  /** A track as a device's extractor describes it. */
  static MediaFormat format(Mp4 file, Mp4.Track t) {
    MediaFormat f = new MediaFormat();
    f.setString(MediaFormat.KEY_MIME, t.mime == null ? "application/octet-stream" : t.mime);
    f.setInteger(MediaFormat.KEY_TRACK_ID, t.id);
    f.setString(MediaFormat.KEY_LANGUAGE, t.language);
    if (t.durationUs >= 0) f.setLong(MediaFormat.KEY_DURATION, t.durationUs);
    if (t.count > 0) f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (int) Math.min(t.maxSize(), file.length) + (t.nalLength == 4 ? 20 : 1024));
    if (t.video()) {
      f.setInteger(MediaFormat.KEY_WIDTH, t.width);
      f.setInteger(MediaFormat.KEY_HEIGHT, t.height);
      if (t.rotation != 0) f.setInteger(MediaFormat.KEY_ROTATION, t.rotation);
      if (t.count > 0 && t.durationUs > 0) {
        f.setInteger(MediaFormat.KEY_FRAME_RATE, (int) Math.round(t.count * 1e6 / t.durationUs));
      }
    } else if (t.audio()) {
      f.setInteger(MediaFormat.KEY_SAMPLE_RATE, t.rate);
      f.setInteger(MediaFormat.KEY_CHANNEL_COUNT, t.channels);
    }
    for (int i = 0; i < t.csd.size(); i++) f.setByteBuffer("csd-" + i, ByteBuffer.wrap(t.csd.get(i).clone()));
    return f;
  }

  @Implementation
  @Override
  protected void selectTrack(int index) {
    if (mp4 == null) {
      super.selectTrack(index);
      return;
    }
    Mp4.Track t = track(index);
    if (selected[index]) return;
    int at = current();
    next[index] = at < 0 || next[at] == 0 ? 0 : t.syncBefore(mp4.tracks.get(at).pts[next[at]]);
    selected[index] = true;
  }

  @Implementation
  @Override
  protected void unselectTrack(int index) {
    if (mp4 == null) {
      super.unselectTrack(index);
      return;
    }
    track(index);
    selected[index] = false;
  }

  /** The selected track whose next sample is earliest, or -1 at the end (or with none selected). */
  private int current() {
    int best = -1;
    for (int i = 0; i < selected.length; i++) {
      Mp4.Track t = mp4.tracks.get(i);
      if (!selected[i] || next[i] >= t.count) continue;
      if (best < 0 || t.pts[next[i]] < mp4.tracks.get(best).pts[next[best]]) best = i;
    }
    return best;
  }

  @Implementation
  @Override
  protected int getSampleTrackIndex() {
    return mp4 == null ? super.getSampleTrackIndex() : current();
  }

  @Implementation
  protected long getSampleTime() {
    if (mp4 == null) return 0;
    int i = current();
    return i < 0 ? -1 : mp4.tracks.get(i).pts[next[i]];
  }

  @Implementation
  protected int getSampleFlags() {
    if (mp4 == null) return 0;
    int i = current();
    return i < 0 ? -1 : mp4.tracks.get(i).sync[next[i]] ? MediaExtractor.SAMPLE_FLAG_SYNC : 0;
  }

  @Implementation
  protected long getSampleSize() {
    if (mp4 == null) return 0;
    int i = current();
    try {
      return i < 0 ? -1 : mp4.sampleSize(mp4.tracks.get(i), next[i]);
    } catch (IOException e) {
      return -1;
    }
  }

  @Implementation
  @Override
  protected boolean advance() {
    if (mp4 == null) return super.advance();
    int i = current();
    if (i < 0) return false;
    next[i]++;
    return current() >= 0;
  }

  @Implementation
  @Override
  protected int readSampleData(ByteBuffer buffer, int offset) {
    if (mp4 == null) return super.readSampleData(buffer, offset);
    int i = current();
    if (i < 0) return -1;
    byte[] sample;
    try {
      sample = mp4.sample(mp4.tracks.get(i), next[i]);
    } catch (IOException e) {
      return -1;  // the file was cut short under it
    }
    if (offset < 0 || offset > buffer.capacity() || sample.length > buffer.capacity() - offset) {
      throw new IllegalArgumentException("a sample of " + sample.length + " bytes at " + offset + " in a buffer of " + buffer.capacity());
    }
    // As the platform leaves it: position at the sample, limit at its end.
    buffer.limit(buffer.capacity());
    buffer.position(offset);
    buffer.put(sample);
    buffer.limit(offset + sample.length);
    buffer.position(offset);
    return sample.length;
  }

  @Implementation
  protected void seekTo(long timeUs, int mode) {
    if (mp4 == null) return;
    for (int i = 0; i < selected.length; i++) {
      Mp4.Track t = mp4.tracks.get(i);
      if (t.count == 0) continue;
      int before = t.syncBefore(timeUs), after = t.syncAfter(timeUs);
      next[i] = switch (mode) {
        case 1 /* SEEK_TO_NEXT_SYNC */ -> after < 0 ? t.count : after;
        case 2 /* SEEK_TO_CLOSEST_SYNC */ -> after < 0 || timeUs - t.pts[before] <= t.pts[after] - timeUs ? before : after;
        default -> before;
      };
    }
  }

  @Implementation
  protected long getCachedDuration() {
    return mp4 == null ? 0 : -1;  // a local file has no cache
  }

  @Implementation
  protected boolean hasCacheReachedEndOfStream() {
    return mp4 != null;
  }

  @Implementation
  protected void release() {
    close();
  }
}
