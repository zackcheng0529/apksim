package dev.apksim.video;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.HardwareBuffer;
import android.media.ImageReader;
import android.os.Parcel;
import android.view.Surface;
import dev.apksim.camera.ShadowSimImageReader;
import java.util.concurrent.atomic.AtomicLong;
import org.robolectric.annotation.Filter;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowNativeSurface;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import org.robolectric.util.reflector.Static;

/**
 * A Surface made from a SurfaceTexture is valid, as on a device. Robolectric's native Surface gives it no native object
 * (0), so {@code isValid()} was false and a consumer that checks (CameraX's SurfaceRequest.provideSurface: "invalid
 * surface", so no preview and no camera session at all) refused it. Such a Surface is only a name here (pictures for it
 * go to {@link VideoSurfaces}), so it gets a handle of its own, negative, which no native code ever sees: every native
 * method taking one answers for it here (valid, no buffers, nothing to release). Every other Surface is Robolectric's,
 * except that its native runtime lacks some of SurfaceNatives' JNI methods (isValid, release: an ImageReader's Surface
 * released by CameraX threw UnsatisfiedLinkError), which answer as a live Surface with nothing to report would.
 */
@Implements(value = Surface.class, minSdk = 26, isInAndroidSdk = false, callNativeMethodsByDefault = true)
public class ShadowSimSurface extends ShadowNativeSurface {
  private static final AtomicLong NEXT = new AtomicLong();
  /** The SurfaceTexture each of our handles was made from, until the Surface is released (weakly: a handle is only a name). */
  private static final java.util.concurrent.ConcurrentHashMap<Long, java.lang.ref.WeakReference<SurfaceTexture>> TEXTURES =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * The SurfaceTexture [surface] was made from (new Surface(texture)), or null: a Surface of another kind, or one
   * released. What native code's ANativeWindow_fromSurface draws into (dev.apksim.NativeWindows).
   */
  public static SurfaceTexture textureOf(Surface surface) {
    if (surface == null) return null;
    long handle = org.robolectric.util.ReflectionHelpers.getField(surface, "mNativeObject");
    java.lang.ref.WeakReference<SurfaceTexture> t = ours(handle) ? TEXTURES.get(handle) : null;
    return t == null ? null : t.get();
  }

  @RealObject private Surface real;
  private SurfaceTexture lockedTexture;
  private ImageReader lockedReader;
  private Canvas lockedCanvas;
  private Bitmap lockedFrame;
  private Bitmap[] frames;
  private int next;

  // Native renderers such as Rive fall back to drawing through Surface.lockCanvas when EGL
  // is unavailable. Keep the posted image unchanged while the producer draws the next frame.
  @Implementation
  protected Canvas lockCanvas(Rect dirty) throws Surface.OutOfResourcesException {
    InputSurface input = InputSurface.of(real);
    if (input != null) input.awaitRoom();  // without this object's lock, which release() takes
    return lock(dirty);
  }

  /**
   * On a view's or an encoder's Surface: a software canvas, as there is no buffer for HWUI to draw into. The picture is the same;
   * the canvas says it is not hardware accelerated.
   */
  @Implementation
  protected Canvas lockHardwareCanvas() {
    if (VideoSurfaces.textureOf(real) != null) return lockCanvas(null);
    return reflector(SurfaceReflector.class, real).lockHardwareCanvas();
  }

  private synchronized Canvas lock(Rect dirty) throws Surface.OutOfResourcesException {
    if (lockedCanvas != null) throw new IllegalArgumentException("Surface was already locked");
    SurfaceTexture texture = VideoSurfaces.textureOf(real);
    boolean valid = texture != null && real.isValid();
    int[] size = valid ? VideoSurfaces.bufferSize(texture) : null;
    if (valid && size == null) size = VideoSurfaces.viewSize(texture);
    // A native render thread can already be entering JNI when the UI thread releases the
    // surface. Rive's Canvas fallback dereferences the result even when lockCanvas throws.
    // Let that last frame finish offscreen. Never expose a stale buffer or revive the surface.
    if ((size == null || size[1] <= 0) && nativeProducer() && (texture != null || frames != null || fromTexture())) {
      if (dirty != null) dirty.set(0, 0, 1, 1);
      lockedFrame = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
      lockedCanvas = new Canvas(lockedFrame);
      return lockedCanvas;
    }
    if (texture == null) {
      try {
        return reflector(SurfaceReflector.class, real).lockCanvas(dirty);
      } catch (UnsatisfiedLinkError missing) {
        // Some native runtimes have no SurfaceNatives.nativeLockCanvas. Use the reader's
        // existing RGBA queue so a notification always has real pixels behind it.
        ImageReader reader = ShadowSimImageReader.rgbaReader(real);
        if (reader == null || !real.isValid()) throw missing;
        int w = reader.getWidth(), h = reader.getHeight();
        if (dirty != null) dirty.set(0, 0, w, h);
        lockedFrame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        lockedReader = reader;
        lockedCanvas = new Canvas(lockedFrame);
        return lockedCanvas;
      }
    }
    if (!valid) throw new IllegalStateException("Surface has been released");
    if (size == null || size[1] <= 0) throw new IllegalArgumentException("Surface has no size");
    // A new buffer has no preserved pixels. Android allows widening the dirty rect to the whole surface.
    // Rotate like SimEglRenderer: a full-size ARGB allocation per frame outruns native GC.
    if (frames == null) frames = new Bitmap[3];
    Bitmap frame = frames[next];
    if (frame == null || frame.getWidth() != size[0] || frame.getHeight() != size[1]
        || VideoSurfaces.inUse(frame)) {
      Bitmap old = frame;
      frames[next] = frame = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888);
      if (old != null) VideoSurfaces.retire(old);
    } else {
      frame.eraseColor(0);
    }
    Canvas canvas = new Canvas(frame);
    if (dirty != null) dirty.set(0, 0, size[0], size[1]);
    lockedFrame = frame;
    lockedTexture = texture;
    lockedCanvas = canvas;
    return canvas;
  }

  @Implementation
  protected synchronized void unlockCanvasAndPost(Canvas canvas) {
    if (lockedCanvas == null) {
      if (VideoSurfaces.textureOf(real) != null) throw new IllegalStateException("Surface was not locked");
      reflector(SurfaceReflector.class, real).unlockCanvasAndPost(canvas);
      // The direct call bypassed ShadowNativeSurface's AFTER filter for ImageReader.
      super.unlockCanvasAndPost(canvas);
      return;
    }
    if (canvas != lockedCanvas) throw new IllegalArgumentException("Canvas was not locked by this surface");
    canvas.setBitmap(null);
    Bitmap frame = lockedFrame;
    SurfaceTexture texture = lockedTexture;
    lockedTexture = null;
    lockedCanvas = null;
    lockedFrame = null;
    if (lockedReader != null) {
      ImageReader reader = lockedReader;
      lockedReader = null;
      try {
        if (real.isValid()) ShadowSimImageReader.postCanvas(reader, frame);
      } finally {
        frame.recycle();
      }
      return;
    }
    if (texture == null || frames == null) {
      // JNI discard canvas or an outstanding lock whose pool was released.
      frame.recycle();
      return;
    }
    next = (next + 1) % frames.length;
    if (real.isValid()) VideoSurfaces.publish(texture, frame);
  }

  @Override
  @Filter(order = Filter.Order.AFTER)
  protected synchronized void release() {
    super.release();
    dropFrames();
  }

  /**
   * Frees the Canvas pictures of [surface], which its consumer has closed and the app may never release (MediaRecorder's).
   * Not with a lock held that a consumer's {@link VideoSurfaces#publish} takes: posting a Canvas holds this Surface's.
   */
  static void dropFrames(Surface surface) {
    if (org.robolectric.shadow.api.Shadow.extract(surface) instanceof ShadowSimSurface s) s.dropFrames();
  }

  private synchronized void dropFrames() {
    if (frames == null) return;
    for (Bitmap frame : frames) {
      if (frame != null && frame != lockedFrame) VideoSurfaces.retire(frame);
    }
    frames = null;
    next = 0;
  }

  // After detach, the registry no longer has the texture. Surface retains its original name.
  private boolean fromTexture() {
    String name = org.robolectric.util.ReflectionHelpers.getField(real, "mName");
    return name != null && name.startsWith("android.graphics.SurfaceTexture@");
  }

  // A direct call from a JNI-attached worker ends at Surface.lockCanvas.
  // Java callers must still see the normal released-surface exception.
  private static boolean nativeProducer() {
    return StackWalker.getInstance().walk(stack -> stack.reduce((first, last) -> last)
        .map(frame -> frame.getClassName().equals("android.view.Surface") && frame.getMethodName().equals("lockCanvas"))
        .orElse(false));
  }

  private static boolean ours(long handle) {
    return handle < 0;
  }

  /** Robolectric's native call, or {@code fallback} where its runtime does not have it. */
  private static <T> T or(java.util.function.Supplier<T> call, T fallback) {
    try {
      return call.get();
    } catch (UnsatisfiedLinkError e) {
      return fallback;
    }
  }

  private static void or(Runnable call) {
    try {
      call.run();
    } catch (UnsatisfiedLinkError e) {
      // nothing to do without it
    }
  }

  @Implementation
  protected static long nativeCreateFromSurfaceTexture(SurfaceTexture texture) {
    long handle = -NEXT.incrementAndGet();
    if (texture != null) TEXTURES.put(handle, new java.lang.ref.WeakReference<>(texture));
    return handle;
  }

  @Implementation
  protected static boolean nativeIsValid(long handle) {
    return ours(handle) || or(() -> ShadowNativeSurface.nativeIsValid(handle), handle != 0);
  }

  @Implementation
  protected static void nativeRelease(long handle) {
    if (ours(handle)) TEXTURES.remove(handle);
    if (ours(handle) || handle == 0) return;
    try {
      ShadowNativeSurface.nativeRelease(handle);
    } catch (UnsatisfiedLinkError e) {
      dev.apksim.HeapTrim.releaseRefBase(handle);
    }
  }

  @Implementation
  protected static void nativeDestroy(long handle) {
    if (!ours(handle)) or(() -> reflector(SurfaceReflector.class).nativeDestroy(handle));
  }

  @Implementation
  protected static long nativeLockCanvas(long handle, Canvas canvas, Rect dirty) throws Surface.OutOfResourcesException {
    if (ours(handle)) throw new IllegalArgumentException("apksim: lockCanvas on a SurfaceTexture's Surface is not supported");
    return ShadowNativeSurface.nativeLockCanvas(handle, canvas, dirty);
  }

  @Implementation
  protected static void nativeUnlockCanvasAndPost(long handle, Canvas canvas) {
    if (!ours(handle)) ShadowNativeSurface.nativeUnlockCanvasAndPost(handle, canvas);
  }

  @Implementation
  protected static boolean nativeIsConsumerRunningBehind(long handle) {
    return !ours(handle) && or(() -> ShadowNativeSurface.nativeIsConsumerRunningBehind(handle), false);
  }

  @Implementation
  protected static long nativeReadFromParcel(long handle, Parcel parcel) {
    return ShadowNativeSurface.nativeReadFromParcel(ours(handle) ? 0 : handle, parcel);
  }

  @Implementation
  protected static void nativeWriteToParcel(long handle, Parcel parcel) {
    ShadowNativeSurface.nativeWriteToParcel(ours(handle) ? 0 : handle, parcel);
  }

  @Implementation
  protected static void nativeAllocateBuffers(long handle) {
    if (!ours(handle)) or(() -> ShadowNativeSurface.nativeAllocateBuffers(handle));
  }

  @Implementation
  protected static int nativeGetWidth(long handle) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeGetWidth(handle), 0);
  }

  @Implementation
  protected static int nativeGetHeight(long handle) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeGetHeight(handle), 0);
  }

  @Implementation
  protected static long nativeGetNextFrameNumber(long handle) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeGetNextFrameNumber(handle), 0L);
  }

  @Implementation
  protected static int nativeSetScalingMode(long handle, int mode) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeSetScalingMode(handle, mode), 0);
  }

  @Implementation
  protected static int nativeForceScopedDisconnect(long handle) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeForceScopedDisconnect(handle), 0);
  }

  @Implementation
  protected static int nativeAttachAndQueueBufferWithColorSpace(long handle, HardwareBuffer buffer, int colorSpaceId) {
    return ours(handle) ? 0 : ShadowNativeSurface.nativeAttachAndQueueBufferWithColorSpace(handle, buffer, colorSpaceId);
  }

  @Implementation
  protected static int nativeSetSharedBufferModeEnabled(long handle, boolean enabled) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeSetSharedBufferModeEnabled(handle, enabled), 0);
  }

  @Implementation
  protected static int nativeSetAutoRefreshEnabled(long handle, boolean enabled) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeSetAutoRefreshEnabled(handle, enabled), 0);
  }

  @Implementation
  protected static int nativeSetFrameRate(long handle, float frameRate, int compatibility, int strategy) {
    return ours(handle) ? 0 : or(() -> ShadowNativeSurface.nativeSetFrameRate(handle, frameRate, compatibility, strategy), 0);
  }

  @Implementation
  protected static long nHwuiCreate(long rootNode, long surface, boolean isWideColorGamut) {
    if (ours(surface)) throw new IllegalArgumentException("apksim: lockHardwareCanvas on a SurfaceTexture's Surface is not supported");
    return ShadowNativeSurface.nHwuiCreate(rootNode, surface, isWideColorGamut);
  }

  @Implementation
  protected static void nHwuiSetSurface(long renderer, long surface) {
    if (ours(surface)) throw new IllegalArgumentException("apksim: lockHardwareCanvas on a SurfaceTexture's Surface is not supported");
    ShadowNativeSurface.nHwuiSetSurface(renderer, surface);
  }

  @ForType(Surface.class)
  interface SurfaceReflector {
    @Direct
    Canvas lockCanvas(Rect dirty) throws Surface.OutOfResourcesException;

    @Direct
    void unlockCanvasAndPost(Canvas canvas);

    @Direct
    Canvas lockHardwareCanvas();

    @Static
    @Direct
    void nativeDestroy(long handle);
  }
}
