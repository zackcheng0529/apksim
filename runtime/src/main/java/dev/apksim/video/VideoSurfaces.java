package dev.apksim.video;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.Looper;
import android.view.TextureView;
import android.view.View;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.util.ReflectionHelpers;

/**
 * Where decoded pictures meet the views showing them. There is no GL here, so a TextureView's SurfaceTexture
 * is only a name ({@link ShadowSimTextureView} makes it, and {@link ShadowSimSurfaceView} one for a SurfaceView's
 * holder), and a renderer drawing "into" it publishes a Bitmap under that name instead; the view draws the latest one.
 */
public final class VideoSurfaces {
  private VideoSurfaces() {}

  private static final class Entry {
    final View view;
    volatile Bitmap picture;
    // HWUI can rasterize the preceding display list while the main thread records its successor.
    Bitmap recorded;
    Bitmap previous;
    /** Pictures published to this surface so far (the totals below are process-wide, this one is the view's own). */
    final java.util.concurrent.atomic.AtomicLong pictures = new java.util.concurrent.atomic.AtomicLong();
    /** A codec was configured with this surface, or something published to it (camera, WebRTC). */
    volatile boolean producer;
    /** The surface's buffer size (setDefaultBufferSize; a SurfaceView's fixed size or its own), packed, or 0. */
    volatile long bufferSize;
    /** The view is to hear of a picture: one post at a time, however fast they come. */
    final java.util.concurrent.atomic.AtomicBoolean posted = new java.util.concurrent.atomic.AtomicBoolean();
    /** Not the view's, which the app can clear (View.getHandler): with the post gone, [posted] would stay set for good. */
    final Handler main = new Handler(Looper.getMainLooper());

    Entry(View view) {
      this.view = view;
    }
  }

  private static final Map<SurfaceTexture, Entry> ENTRIES = new ConcurrentHashMap<>();
  private static final java.util.concurrent.atomic.AtomicLong published = new java.util.concurrent.atomic.AtomicLong();

  /** Pictures published to any surface so far: what the flight recorder counts as the app drawing, whatever the frame cap lets through. */
  public static long publishedCount() {
    return published.get();
  }
  /** libwebrtc frames dropped for --video blank (here: SimEglRenderer references org.webrtc, which not every app has). */
  static final java.util.concurrent.atomic.AtomicLong webrtcBlank = new java.util.concurrent.atomic.AtomicLong();

  // A paused player can keep its codec and surface indefinitely. Only recent input needs clock ticks.
  static volatile long lastVideoInputNanos;

  public static boolean videoPlaying() {
    long last = lastVideoInputNanos;
    return last != 0 && System.nanoTime() - last < 500_000_000L;
  }

  /** Video codecs configured so far, live or released (the report's `codecs` lists only live ones). */
  private static final java.util.concurrent.atomic.AtomicLong configured = new java.util.concurrent.atomic.AtomicLong();
  /** How long a laid-out view may hold its surface with nothing attached before one stderr line says so. */
  private static final long NO_CODEC_WARN_MS = 3000;
  private static java.util.concurrent.ScheduledExecutorService watch;

  /** A video codec was configured with [surface] (null: no surface). */
  static void codecConfigured(android.view.Surface surface) {
    configured.incrementAndGet();
    SurfaceTexture t = textureOf(surface);
    Entry e = t == null ? null : ENTRIES.get(t);
    if (e != null) e.producer = true;
  }

  /** A codec's output moved to [surface] (MediaCodec.setOutputSurface): it is that view's producer now. */
  static void codecMoved(android.view.Surface surface) {
    SurfaceTexture t = textureOf(surface);
    Entry e = t == null ? null : ENTRIES.get(t);
    if (e != null) e.producer = true;
  }

  /** Views already warned about, so a SurfaceView whose surface is recreated is named once. */
  private static final java.util.Set<View> warned =
      java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

  private static synchronized void watchFor(SurfaceTexture surface, Entry e) {
    if (watch == null) {
      watch = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "apksim-video-watch");
        t.setDaemon(true);
        return t;
      });
    }
    watch.schedule(() -> {
      try {
        if (ENTRIES.get(surface) != e || e.producer) return;
        int w = e.view.getWidth(), h = e.view.getHeight();
        if (w <= 0 || h <= 0) return;
        // Only while video is in use somewhere: a map or game view in an app that never configures a codec says nothing.
        if (configured.get() == 0) return;
        synchronized (warned) {
          if (!warned.add(e.view)) return;
        }
        System.err.println("[apksim] " + e.view.getClass().getSimpleName() + " " + w + "x" + h + " has had its surface for "
            + NO_CODEC_WARN_MS / 1000 + " s with no codec attached and no picture published (expected for a map, game or camera view; a player that starts later is fine)");
      } catch (Throwable ignored) {
        // Diagnostics only.
      }
    }, NO_CODEC_WARN_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
  }

  /** For the `video` control command. */
  public static String report() {
    StringBuilder b = new StringBuilder("decoded=" + VideoToolbox.decoded.get() + " decodeErrors=" + VideoToolbox.failed.get()
        + " drawn=" + published.get() + " blank=" + webrtcBlank.get() + " surfaces=" + ENTRIES.size()
        + " codecsConfigured=" + configured.get());
    b.append(" | mediacodec");
    for (int i = 0; i < ShadowSimMediaCodec.STAT_NAMES.length; i++) {
      b.append(' ').append(ShadowSimMediaCodec.STAT_NAMES[i]).append('=').append(ShadowSimMediaCodec.STATS.get(i));
    }
    b.append(" | audiotrack opened=").append(ShadowSimAudioTrack.STATS.get(0)).append(" frames=").append(ShadowSimAudioTrack.STATS.get(1))
        .append(" underrunsOfClosed=").append(ShadowSimAudioTrack.STATS.get(2)).append(SimAudio.available() ? "" : " (no sound here)");
    b.append(" | listed").append(ShadowSimMediaCodec.listedReport());
    b.append(" | codecs").append(ShadowSimMediaCodec.liveReport()).append(" | views");
    for (Entry e : ENTRIES.values()) {
      Bitmap p = e.picture;
      b.append(" [").append(e.view.getWidth()).append('x').append(e.view.getHeight())
          .append(p == null ? " empty" : " " + p.getWidth() + "x" + p.getHeight())
          .append(", pictures=").append(e.pictures.get()).append(e.producer ? "" : ", no codec attached").append(']');
    }
    return b.toString();
  }

  static void attach(SurfaceTexture surface, View view) {
    Entry e = new Entry(view);
    synchronized (readers) {
      forget(ENTRIES.put(surface, e));
    }
    watchFor(surface, e);
  }

  static void detach(SurfaceTexture surface) {
    synchronized (readers) {
      forget(ENTRIES.remove(surface));
    }
  }

  private static void forget(Entry e) {
    if (e == null) return;
    unpin(e.picture);
    unpin(e.recorded);
    unpin(e.previous);
  }

  // One pin for the current picture, one per display list and one for each draw in progress.
  // Only ShadowSimSurface, EglWindow and NativeWindows own their pools: never recycle pictures supplied by codecs or cameras.
  private static final class Pins {
    int count;
    boolean retired;
  }

  private static final Map<Bitmap, Pins> readers = new IdentityHashMap<>();

  private static void pin(Bitmap frame) {
    if (frame != null) readers.computeIfAbsent(frame, ignored -> new Pins()).count++;
  }

  private static void unpin(Bitmap frame) {
    if (frame == null) return;
    Pins pins = readers.get(frame);
    if (--pins.count == 0) {
      readers.remove(frame);
      if (pins.retired) frame.recycle();
    }
  }

  /** [frame], of a producer's own pool, is recycled once nobody reads it. */
  public static void retire(Bitmap frame) {
    synchronized (readers) {
      Pins pins = readers.get(frame);
      if (pins == null) frame.recycle();
      else pins.retired = true;
    }
  }

  static boolean inUse(Bitmap frame) {
    synchronized (readers) {
      return readers.containsKey(frame);
    }
  }

  /**
   * The place in [pool], from [next] on, of a picture of [width] x [height] that nobody reads, for a producer to fill. One
   * still read when all are, or of another size, is retired and has a new one in its place.
   */
  public static int spare(Bitmap[] pool, int next, int width, int height) {
    int slot = next;
    for (int i = 0; i < pool.length && pool[slot] != null && inUse(pool[slot]); i++) slot = (slot + 1) % pool.length;
    Bitmap old = pool[slot];
    if (old != null && old.getWidth() == width && old.getHeight() == height && !old.isRecycled() && !inUse(old)) return slot;
    pool[slot] = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    if (old != null) retire(old);
    return slot;
  }

  static void withPicture(SurfaceTexture surface, Canvas canvas, java.util.function.Consumer<Bitmap> draw) {
    if (surface == null) return;
    // PictureCanvas is a software recording canvas. Ordinary software copies finish synchronously.
    boolean recording = canvas != null && (canvas.isHardwareAccelerated()
        || canvas.getClass().getName().equals("android.graphics.Picture$PictureCanvas"));
    Bitmap frame;
    synchronized (readers) {
      Entry e = ENTRIES.get(surface);
      if (e == null) return;
      frame = e.picture;
      if (recording && frame != e.recorded) {
        unpin(e.previous);
        e.previous = e.recorded;
        e.recorded = frame;
        pin(frame);
      }
      if (frame == null) return;
      pin(frame);
    }
    // A client Canvas can wait for the next frame. Never hold the lock through the draw.
    try {
      draw.accept(frame);
    } finally {
      synchronized (readers) {
        unpin(frame);
      }
    }
  }

  /** The picture [surface]'s view shows now, or null. */
  public static Bitmap picture(SurfaceTexture surface) {
    Entry e = surface == null ? null : ENTRIES.get(surface);
    return e == null ? null : e.picture;
  }

  /**
   * The SurfaceTexture a Surface was made from. Android's Surface(SurfaceTexture) names the surface after it, which is
   * all that survives here (the native half is a stand-in).
   */
  public static SurfaceTexture textureOf(android.view.Surface surface) {
    if (surface == null) return null;
    String name = ReflectionHelpers.getField(surface, "mName");
    if (name == null) return null;
    for (SurfaceTexture t : ENTRIES.keySet()) {
      if (name.equals(t.toString())) return t;
    }
    for (SurfaceTexture t : InputSurface.textures()) {
      if (name.equals(t.toString())) return t;
    }
    return null;
  }

  /** The view showing [surface] (a TextureView or a SurfaceView), or null. */
  public static View viewOf(SurfaceTexture surface) {
    Entry e = surface == null ? null : ENTRIES.get(surface);
    return e == null ? null : e.view;
  }

  /** Notes the buffer size [surface] was given (ShadowSimSurfaceTexture); 0 forgets it. */
  static void bufferSize(SurfaceTexture surface, int width, int height) {
    Entry e = surface == null ? null : ENTRIES.get(surface);
    if (e == null) return;
    e.bufferSize = width > 0 && height > 0 && width <= 16384 && height <= 16384 ? (long) width << 32 | height : 0;
  }

  /** [surface]'s buffer size, {width, height}, or null when nothing set one. An encoder's is the size it encodes. */
  public static int[] bufferSize(SurfaceTexture surface) {
    Entry e = surface == null ? null : ENTRIES.get(surface);
    InputSurface input = e == null ? InputSurface.of(surface) : null;
    if (input != null) return new int[] {input.width(), input.height()};
    long size = e == null ? 0 : e.bufferSize;
    return size == 0 ? null : new int[] {(int) (size >>> 32), (int) size};
  }

  /** The size the view showing [surface] draws at, or null. */
  static int[] viewSize(SurfaceTexture surface) {
    Entry e = surface == null ? null : ENTRIES.get(surface);
    return e == null || e.view.getWidth() <= 0 ? null : new int[] {e.view.getWidth(), e.view.getHeight()};
  }

  /**
   * Shows [picture] (null clears) and, as SurfaceTexture would, tells the view's listener on the main thread: once for the
   * pictures that came since it last heard, as the view shows only the latest.
   */
  public static void publish(SurfaceTexture surface, Bitmap picture) {
    publish(surface, picture, InputSurface.NOW);
  }

  /** The same, with the picture's time in nanoseconds: for an encoder, which has it in its stream. A view shows it at once. */
  public static void publish(SurfaceTexture surface, Bitmap picture, long timeNs) {
    Entry e = ENTRIES.get(surface);
    if (e == null) {
      InputSurface input = picture == null ? null : InputSurface.of(surface);
      if (input != null) input.picture(picture, timeNs);
      return;
    }
    if (picture != null) {
      published.incrementAndGet();
      e.pictures.incrementAndGet();
      e.producer = true;
    }
    synchronized (readers) {
      if (ENTRIES.get(surface) != e) return;
      pin(picture);
      Bitmap old = e.picture;
      e.picture = picture;
      unpin(old);
    }
    if (!e.posted.compareAndSet(false, true)) return;
    e.main.post(() -> {
      e.posted.set(false);  // before the view is drawn: a picture that comes meanwhile posts again
      if (ENTRIES.get(surface) != e) return;
      if (e.view instanceof TextureView) {
        TextureView.SurfaceTextureListener l = ReflectionHelpers.getField(e.view, "mListener");
        if (l != null) l.onSurfaceTextureUpdated(surface);
      }
      e.view.invalidate();
    });
  }
}
