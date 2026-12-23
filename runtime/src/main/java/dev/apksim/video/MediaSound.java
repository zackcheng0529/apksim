package dev.apksim.video;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The sound of a framework MediaPlayer in a running instance on a Mac ({@link ShadowSimMediaPlayer}): the source's
 * bytes go to a file of the instance's scratch folder, AudioToolbox reads it as PCM (MP3, WAV, AAC, M4A, FLAC: by its
 * content), and a thread writes that to an AudioTrack, so the stream's volume, `audio mute` and the audio tap hold for it
 * as for any track. The copy and the decoder are made on the sound's own thread, never the app's. The player's states and times stay Robolectric's; this only follows them (start, pause, seek,
 * volume, looping, release). Before, a MediaPlayer was silent: an order's chime, a scanner's beep.
 *
 * <p>Not done: a source over {@link #MAX_BYTES}, a MediaDataSource and a stream with no end stay silent; the speed of
 * setPlaybackParams; a movie's sound runs beside a picture nothing draws.
 */
final class MediaSound {
  /** Larger sources stay silent: the copy is made as playback starts. */
  static final long MAX_BYTES = 96L << 20;
  private static final int CHUNK_FRAMES = 2048;

  /** Opens the source: called on the sound's own thread, as it may copy megabytes. */
  interface Source {
    MediaInput open() throws IOException;
  }

  private final Source source;
  private final AudioAttributes attributes;
  private final Thread feeder;
  private final Object lock = new Object();
  private Path copy;
  private long file;
  private int rate, channels;
  private AudioTrack track;
  private boolean playing, looping, released;
  private float left = 1, right = 1;
  private long seekMs = -1;

  /** A player's sound from here on; nothing is read before its thread runs. Null where there is no output. */
  static MediaSound of(Source source, AudioAttributes attributes) {
    return source != null && SimAudio.filesAvailable() ? new MediaSound(source, attributes) : null;
  }

  private MediaSound(Source source, AudioAttributes attributes) {
    this.source = source;
    this.attributes = attributes;
    feeder = Thread.ofPlatform().daemon().name("apksim-mediaplayer-sound").unstarted(this::feed);
    feeder.start();
  }

  /** The source's sound ready to play, or false: too large, or nothing AudioToolbox reads. */
  private boolean open() {
    try (MediaInput in = source.open()) {
      if (in == null) return false;
      long size = in.length();
      if (size <= 0 || size > MAX_BYTES) return false;
      copy = Files.createTempFile("mediaplayer-", ".sound");
      byte[] b = new byte[1 << 16];
      try (OutputStream out = Files.newOutputStream(copy)) {
        for (long at = 0; at < size; ) {
          int n = in.read(at, b, 0, (int) Math.min(b.length, size - at));
          if (n <= 0) break;
          out.write(b, 0, n);
          at += n;
        }
      }
      file = SimAudio.nativeFileOpen(copy.toString());
      if (file == 0) return false;
      rate = SimAudio.nativeFileRate(file);
      channels = SimAudio.nativeFileChannels(file);
      AudioFormat format = new AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
          .setChannelMask(channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO).build();
      AudioTrack made = new AudioTrack.Builder()
          .setAudioAttributes(attributes != null ? attributes : new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
          .setAudioFormat(format).setTransferMode(AudioTrack.MODE_STREAM)
          .setBufferSizeInBytes(Math.max(CHUNK_FRAMES * 4 * 2 * channels, AudioTrack.getMinBufferSize(rate, format.getChannelMask(), AudioFormat.ENCODING_PCM_16BIT)))
          .build();
      synchronized (lock) {
        track = made;
        track.setStereoVolume(left, right);
        if (playing) track.play();
      }
      return true;
    } catch (IOException | RuntimeException | UnsatisfiedLinkError e) {
      System.err.println("[apksim] MediaPlayer plays silently: " + e);
      return false;
    }
  }

  void start() {
    synchronized (lock) {
      if (released) return;
      playing = true;
      if (track != null) track.play();
      lock.notifyAll();
    }
  }

  void pause() {
    synchronized (lock) {
      if (released) return;
      playing = false;
      if (track != null) track.pause();
    }
  }

  void seekTo(long ms) {
    synchronized (lock) {
      if (released) return;
      seekMs = Math.max(0, ms);
      lock.notifyAll();
    }
  }

  void setLooping(boolean on) {
    synchronized (lock) {
      looping = on;
    }
  }

  void setVolume(float left, float right) {
    synchronized (lock) {
      this.left = left;
      this.right = right;
      if (!released && track != null) track.setStereoVolume(left, right);
    }
  }

  void release() {
    synchronized (lock) {
      if (released) return;
      released = true;
      playing = false;
      lock.notifyAll();
    }
    feeder.interrupt();
  }

  private void feed() {
    try {
      if (!open()) return;
      ByteBuffer pcm = ByteBuffer.allocateDirect(CHUNK_FRAMES * 2 * channels).order(ByteOrder.nativeOrder());
      while (true) {
        synchronized (lock) {
          while (!released && !playing && seekMs < 0) lock.wait();
          if (released) break;
          if (seekMs >= 0) {
            SimAudio.nativeFileSeek(file, seekMs * rate / 1000);
            seekMs = -1;
            track.pause();
            track.flush();
            if (playing) track.play();
            continue;
          }
        }
        pcm.clear();
        int frames = SimAudio.nativeFileRead(file, pcm, CHUNK_FRAMES);
        if (frames > 0) {
          pcm.limit(frames * 2 * channels);
          track.write(pcm, pcm.remaining(), AudioTrack.WRITE_BLOCKING);  // a paused track holds it until play or release
          continue;
        }
        synchronized (lock) {
          if (released) break;
          if (seekMs >= 0) continue;
          SimAudio.nativeFileSeek(file, 0);
          if (looping && frames == 0) continue;
          playing = false;  // the end: what is written plays out, and a later start begins again
          track.stop();
        }
      }
    } catch (InterruptedException | RuntimeException e) {
      // released, or the track was
    } finally {
      synchronized (lock) {
        released = true;
      }
      try {
        if (track != null) track.release();
      } catch (RuntimeException ignored) {
        // already released
      }
      if (file != 0) SimAudio.nativeFileClose(file);
      try {
        if (copy != null) Files.deleteIfExists(copy);
      } catch (IOException ignored) {
        // the scratch folder goes with the instance
      }
    }
  }
}
