package dev.apksim.video;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * A Surface whose pictures go to an encoder rather than to a view: MediaCodec.createInputSurface's, MediaRecorder's, and a
 * persistent one that goes from one encoder to the next. It is a SurfaceTexture's Surface like a view's, so whoever draws into
 * that (EGL: {@link EglWindow}; a Canvas: {@link ShadowSimSurface}; a decoder, the camera, native code's windows) finds
 * this one the same way, and {@link VideoSurfaces#publish} hands its pictures to the {@link Taker}, on the thread that drew.
 */
public final class InputSurface {
  /** The time of a picture that was given none: when it came. Android's NATIVE_WINDOW_TIMESTAMP_AUTO, which native code may pass. */
  public static final long NOW = Long.MIN_VALUE;

  interface Taker {
    /** Takes a picture; the bitmap is its producer's again on return. [timeNs]: its time, or {@link #NOW}. */
    void picture(Bitmap picture, long timeNs);

    /** Whether there is room for another picture without waiting. */
    default boolean room() {
      return true;
    }

    /** Waits until there is, as a producer on a device waits for a free buffer. */
    default void awaitRoom() {}
  }

  private static final Map<SurfaceTexture, InputSurface> OPEN = new ConcurrentHashMap<>();

  public final SurfaceTexture texture = new SurfaceTexture(false);
  final Surface surface;
  private volatile Taker taker;
  /** A BufferQueue's own size until its consumer says another. */
  private volatile int[] size = {1, 1};

  /** An encoder's own Surface. */
  InputSurface(Taker taker, int width, int height) {
    surface = new Surface(texture);
    OPEN.put(texture, this);
    take(taker, width, height);
  }

  /** MediaCodec.createPersistentInputSurface's, which nobody takes the pictures of yet. Its class is the framework's own. */
  InputSurface() {
    surface = (Surface) ReflectionHelpers.callConstructor(ReflectionHelpers.loadClass(Surface.class.getClassLoader(),
        "android.media.MediaCodec$PersistentSurface"));
    ReflectionHelpers.setField(Surface.class, surface, "mName", texture.toString());
    ReflectionHelpers.callInstanceMethod(Surface.class, surface, "setNativeObjectLocked",
        ClassParameter.from(long.class, ShadowSimSurface.nativeCreateFromSurfaceTexture(texture)));
    OPEN.put(texture, this);
  }

  /** The one [texture] stands for, or null: a view's, an app's own. */
  public static InputSurface of(SurfaceTexture texture) {
    return texture == null ? null : OPEN.get(texture);
  }

  /** The one [surface] is, or null. Its name is what says so, as {@link VideoSurfaces#textureOf} has it. */
  public static InputSurface of(Surface surface) {
    return surface == null || OPEN.isEmpty() ? null : of(VideoSurfaces.textureOf(surface));
  }

  static Iterable<SurfaceTexture> textures() {
    return OPEN.keySet();
  }

  void take(Taker taker, int width, int height) {
    size = new int[] {width, height};
    this.taker = taker;
  }

  /** [taker] is done with it: what is drawn from now on goes nowhere, until another takes it. */
  void leave(Taker taker) {
    if (this.taker == taker) this.taker = null;
  }

  /** Nobody takes its pictures any more; the app may still have the Surface, and is to release it. */
  void close() {
    taker = null;
    if (OPEN.remove(texture, this)) texture.release();
  }

  public int width() {
    return size[0];
  }

  public int height() {
    return size[1];
  }

  public boolean room() {
    Taker t = taker;
    return t != null && t.room();
  }

  public void awaitRoom() {
    Taker t = taker;
    if (t != null) t.awaitRoom();
  }

  void picture(Bitmap picture, long timeNs) {
    // A window from before the first encoder took a persistent Surface has 1x1 buffers until its first swap. The device
    // would have made that one at the encoder's size; here what was drawn is lost, and is not to be a frame of one colour.
    if (picture.getWidth() == 1 && picture.getHeight() == 1) return;
    Taker t = taker;
    if (t != null) t.picture(picture, timeNs);
  }
}
