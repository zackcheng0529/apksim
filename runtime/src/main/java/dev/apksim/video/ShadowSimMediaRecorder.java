package dev.apksim.video;

import android.graphics.Bitmap;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.view.Surface;
import dev.apksim.Descriptors;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.Arrays;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowMediaRecorder;

/** MP4 recording on the simulated device. The microphone supplies silence, never host microphone data. */
@Implements(MediaRecorder.class)
public class ShadowSimMediaRecorder extends ShadowMediaRecorder {
  private boolean sound, video, paused;
  private int rotation;
  private Boolean privacy;
  private FileDescriptor fd;
  private String path;
  private long started, elapsed;
  private Mp4Writer writer;
  private Mp4Writer.Track pictures, audio;
  private H264Encoder encoder;
  private InputSurface surface, persistent;
  /** The app's monotonic clock at start(), and at the last resume(): see {@link #timeUs(long)}. */
  private long startedNanos;
  private boolean toldEarly;
  private final InputSurface.Taker taker = this::frame;
  private IOException failure;

  protected boolean hasAudio() { return sound; }

  @Implementation protected void setOutputFile(File file) { setOutputFile(file.getPath()); }
  @Implementation protected void setOutputFile(String name) { super.setOutputFile(name); path = name; fd = null; }
  @Implementation protected void setOutputFile(FileDescriptor f) { super.setOutputFile(f); fd = f; path = null; }
  @Implementation protected void setAudioSource(int source) { super.setAudioSource(source); sound = true; }
  @Implementation protected void setVideoSource(int source) { super.setVideoSource(source); video = true; }
  @Implementation protected void setPrivacySensitive(boolean value) { privacy = value; }
  @Implementation protected boolean isPrivacySensitive() {
    return privacy != null ? privacy : getAudioSource() == MediaRecorder.AudioSource.CAMCORDER
        || getAudioSource() == MediaRecorder.AudioSource.VOICE_COMMUNICATION;
  }
  @Implementation protected int getMaxAmplitude() { return 0; }

  @Implementation
  protected void setOrientationHint(int degrees) {
    if (degrees < 0 || degrees >= 360 || degrees % 90 != 0) throw new IllegalArgumentException("orientation");
    rotation = degrees;
  }

  @Implementation
  protected synchronized void prepare() {
    if (writer != null) throw new IllegalStateException("already prepared");
    if (getOutputFormat() != MediaRecorder.OutputFormat.MPEG_4 && getOutputFormat() != MediaRecorder.OutputFormat.THREE_GPP)
      throw new UnsupportedOperationException("MediaRecorder needs MP4 or 3GP");
    if (!sound && !video) throw new IllegalStateException("no source");
    if (sound && getAudioEncoder() != 0 && getAudioEncoder() != MediaRecorder.AudioEncoder.AAC)
      throw new UnsupportedOperationException("MediaRecorder needs AAC");
    if (video && (getVideoSource() != MediaRecorder.VideoSource.SURFACE ||
        (getVideoEncoder() != 0 && getVideoEncoder() != MediaRecorder.VideoEncoder.H264)))
      throw new UnsupportedOperationException("MediaRecorder needs a Surface and H.264");
    try {
      if (fd == null && path == null) throw new IOException("no output file");
      writer = new Mp4Writer(fd == null ? path : Descriptors.path(fd), getOutputFormat() == MediaRecorder.OutputFormat.THREE_GPP);
      writer.rotation = rotation;
      if (video) {
        int w = getVideoWidth(), h = getVideoHeight();
        if (w < 16 || h < 16 || w > 4096 || h > 4096 || (w | h) % 2 != 0) throw new IllegalArgumentException("video size");
        encoder = openEncoder();
        if (encoder == null) throw new IOException("no H.264 encoder");
        pictures = new Mp4Writer.Track("video/avc", w, h, 0, 0, new byte[0][]);
        writer.tracks.add(pictures);
        if (persistent != null) (surface = persistent).take(taker, w, h);
      }
      if (sound) {
        int rate = getAudioSamplingRate() <= 0 ? 48000 : getAudioSamplingRate();
        int channels = getAudioChannels() <= 0 ? 1 : getAudioChannels();
        int index = java.util.List.of(96000,88200,64000,48000,44100,32000,24000,22050,16000,12000,11025,8000).indexOf(rate);
        if (index < 0 || channels > 2) throw new IllegalArgumentException("AAC sample rate or channel count");
        int config = 2 << 11 | index << 7 | channels << 3;
        audio = new Mp4Writer.Track("audio/mp4a-latm", 0, 0, rate, channels,
            new byte[][]{{(byte) (config >> 8), (byte) config}});
        writer.tracks.add(audio);
      }
      writer.start();
      super.prepare();
    } catch (IOException | RuntimeException e) {
      clear();
      if (e instanceof IOException io) ShadowSimMediaRecorder.<RuntimeException>raise(io);
      else throw (RuntimeException) e;
    }
  }

  @SuppressWarnings("unchecked")
  private static <T extends Throwable> void raise(Throwable e) throws T { throw (T) e; }

  @Implementation
  protected synchronized Surface getSurface() {
    if (pictures == null) throw new IllegalStateException("no prepared video source");
    if (surface == null) surface = new InputSurface(taker, pictures.width, pictures.height);
    return surface.surface;
  }

  @Implementation
  protected synchronized void native_setInputSurface(Surface surface) {
    if (writer != null) throw new IllegalStateException("already prepared");
    persistent = InputSurface.of(surface);
    if (persistent == null) throw new IllegalArgumentException("the Surface is released");
  }

  @Implementation
  protected synchronized void start() {
    if (writer == null || getState() == STATE_RECORDING) throw new IllegalStateException("not prepared");
    started = SystemClock.elapsedRealtimeNanos();
    startedNanos = System.nanoTime();
    super.start();
  }

  private long timeUs() {
    return (elapsed + (paused ? 0 : SystemClock.elapsedRealtimeNanos() - started)) / 1000;
  }

  @Implementation protected synchronized void pause() {
    if (getState() != STATE_RECORDING) throw new IllegalStateException("not recording");
    if (!paused) elapsed += SystemClock.elapsedRealtimeNanos() - started;
    paused = true;
  }

  @Implementation protected synchronized void resume() {
    if (getState() != STATE_RECORDING) throw new IllegalStateException("not recording");
    if (paused) {
      started = SystemClock.elapsedRealtimeNanos();
      startedNanos = System.nanoTime();
    }
    paused = false;
  }

  private H264Encoder openEncoder() {
    int rate = getVideoEncodingBitRate();
    if (rate <= 0) rate = getVideoWidth() * getVideoHeight() * 6;
    return H264Encoder.open(getVideoWidth(), getVideoHeight(), Math.max(128, rate / 1000));
  }

  /**
   * Where in the movie a picture its producer gave a time belongs: how long after start() (or resume()) that is, less than 0 for one
   * from before. An app may read either of two clocks here, System.nanoTime() or the device's (SystemClock),
   * where a device has one: the picture's is the one it is nearer to.
   */
  private long timeUs(long ns) {
    if (ns == InputSurface.NOW) return timeUs();
    boolean nanos = Math.abs(ns - System.nanoTime()) < Math.abs(ns - SystemClock.elapsedRealtimeNanos());
    long since = ns - (nanos ? startedNanos : started);
    return since < 0 ? -1 : (elapsed + since) / 1000;
  }

  private synchronized void frame(Bitmap b, long timeNs) {
    if (surface == null || getState() != STATE_RECORDING || paused || failure != null) return;
    long us = timeUs(timeNs);
    if (us < 0) {
      // As Android's recorder does ("skip-frames-before", MediaCodecSource): times that count from 0 record nothing.
      if (!toldEarly) System.err.println("[apksim] MediaRecorder: a picture with a time from before start() is left out, as on a device");
      toldEarly = true;
      return;
    }
    if (pictures.count > 0 && us <= pictures.pts[pictures.count - 1]) return;
    byte[] unit = encoder.encode(b, us, pictures.count == 0);
    // A real-time encoder can drop a frame under load. As in FrameStream,
    // recover at a keyframe so later pictures never depend on the missing one.
    if (unit == null) {
      encoder.close();
      encoder = openEncoder();
      if (encoder != null) unit = encoder.encode(b, us, true);
    }
    if (unit == null || unit.length < 2) { failure = new IOException("H.264 encode failed"); return; }
    byte[] data = Arrays.copyOfRange(unit, 1, unit.length);
    if (pictures.count == 0) pictures.csd = new byte[][]{data};
    try {
      writer.write(pictures, data, us, unit[0] == 1);
    } catch (IOException e) {
      failure = e;
    }
  }

  @Implementation
  protected void stop() {
    Surface own = ownSurface();
    try {
      finish();
    } finally {
      dropFrames(own);
    }
  }

  private synchronized void finish() {
    if (getState() != STATE_RECORDING) throw new IllegalStateException("not recording");
    try {
      if (failure != null) throw failure;
      long us = Math.max(1, timeUs());
      if (pictures != null) {
        if (pictures.count == 0) throw new IOException("no video frames");
        pictures.endUs = Math.max(us, pictures.pts[pictures.count - 1] + 1);
      }
      if (audio != null) {
        // One AAC-LC raw_data_block of silence, 1024 samples, one single or channel-pair element.
        byte[] silence = audio.channels == 1 ? new byte[]{1, 24, 32, 7} : new byte[]{33, 16, 4, 96, -116, 28};
        for (long i = 0; i * 1024000000L / audio.rate < us; i++)
          writer.write(audio, silence, i * 1024000000L / audio.rate, true);
        audio.endUs = us;
      }
      writer.stop();
    } catch (IOException e) {
      throw new RuntimeException("MediaRecorder.stop failed", e);
    } finally {
      clear();
      super.stop();
    }
  }

  @Implementation
  protected void reset() {
    Surface own = ownSurface();
    synchronized (this) {
      clear();
      super.reset();
    }
    dropFrames(own);
  }

  @Implementation
  protected void release() {
    Surface own = ownSurface();
    synchronized (this) {
      clear();
      super.release();
    }
    dropFrames(own);
  }

  /** The Surface made here (getSurface), or null. */
  private synchronized Surface ownSurface() {
    return surface == null || surface == persistent ? null : surface.surface;
  }

  /** Once [own] is closed: the pictures a Canvas drew into it. Without this object's lock, which a posted Canvas waits for. */
  private void dropFrames(Surface own) {
    if (own != null && ownSurface() != own) ShadowSimSurface.dropFrames(own);
  }

  private void clear() {
    if (surface != null && surface == persistent) surface.leave(taker);
    else if (surface != null) surface.close();
    if (encoder != null) encoder.close();
    if (writer != null) try { writer.close(); } catch (IOException ignored) {}
    surface = persistent = null;
    encoder = null;
    writer = null;
    pictures = audio = null;
    fd = null;
    path = null;
    failure = null;
    privacy = null;
    elapsed = rotation = 0;
    paused = sound = video = toldEarly = false;
  }
}
