package dev.apksim.video;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.view.SurfaceView;
import android.view.View;
import dev.apksim.DirectBuffers;
import dev.apksim.HostOs;
import dev.apksim.gl.Gl;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An EGL window surface on a TextureView or a SurfaceView, or on an encoder's input Surface ({@link InputSurface}). EGL has no
 * window to draw into here, so the surface is a pbuffer (ShadowSimEGL14), and each swap reads it back and publishes it to the
 * view or the encoder ({@link VideoSurfaces}), as the display would take the buffer on a device (issue 900). A window whose view changed size gets a pbuffer of the new size after
 * a swap, under the handle the app has.
 */
public final class EglWindow {
  private static final int EGL_DRAW = 0x3059;
  private static final int EGL_READ = 0x305A;
  private static final int GL_BACK = 0x0405;

  /** Pictures in rotation: one being filled, the one published, and the last two the view recorded ({@link VideoSurfaces}). */
  private static final int POOL = 4;

  /** Open windows, by the handle the app has. */
  private static final Map<Long, EglWindow> WINDOWS = new ConcurrentHashMap<>();

  private final SurfaceTexture texture;
  private final long display;
  private final long config;
  private final boolean noAlpha;
  /** What the app calls the surface: the first pbuffer, kept until the surface is destroyed so that no other gets its address. */
  private final long handle;
  /** What GL draws into: that one, or its successor after a resize. */
  private volatile long pbuffer;
  private int width;
  private int height;
  private final Bitmap[] pool = new Bitmap[POOL];
  private int next;
  private ByteBuffer pixels;
  private boolean closed;
  /** eglPresentationTimeANDROID's, in nanoseconds: for every swap from then on, as on a device. */
  private volatile long time = InputSurface.NOW;

  private EglWindow(SurfaceTexture texture, long display, long config, boolean noAlpha, long handle, int[] size) {
    this.texture = texture;
    this.display = display;
    this.config = config;
    this.noAlpha = noAlpha;
    this.handle = handle;
    pbuffer = handle;
    width = size[0];
    height = size[1];
  }

  /** The size of the buffers a producer gets from a view's or an encoder's [texture], {width, height}, or null while no view with a size shows it. */
  public static int[] size(SurfaceTexture texture) {
    int[] size = VideoSurfaces.bufferSize(texture);
    if (size == null) size = VideoSurfaces.viewSize(texture);
    return size == null || size[1] <= 0 ? null : size;
  }

  /** Pbuffer [handle] of [size] is a window on [texture]'s view. [noAlpha]: the app chose a config without alpha. */
  public static void open(SurfaceTexture texture, long display, long config, boolean noAlpha, long handle, int[] size) {
    EglWindow w = new EglWindow(texture, display, config, noAlpha, handle, size);
    w.makePixels(handle);
    EglWindow gone = WINDOWS.put(handle, w);
    if (gone != null) gone.free();  // closed with its display by now, unless that call failed or came between: its address is this one's
  }

  /** The pbuffer that surface [handle] stands for now: itself unless it is a window that was resized. */
  public static long pbuffer(long handle) {
    EglWindow w = WINDOWS.get(handle);
    return w == null ? handle : w.pbuffer;
  }

  /** The app's handle of [pbuffer], the other way round. */
  public static long handle(long pbuffer) {
    for (EglWindow w : WINDOWS.values()) {
      if (w.pbuffer == pbuffer) return w.handle;
    }
    return pbuffer;
  }

  /** The time of what surface [handle] shows with its next swaps, if it is a window. */
  public static void time(long handle, long ns) {
    EglWindow w = WINDOWS.get(handle);
    if (w != null) w.time = ns;
  }

  /** Before a swap: waits while an encoder has more pictures than its app takes from it. No lock is held, so that all else goes on. */
  public static void awaitRoom(long handle) {
    EglWindow w = WINDOWS.get(handle);
    InputSurface input = w == null ? null : InputSurface.of(w.texture);
    if (input != null) input.awaitRoom();
  }

  /**
   * Surface [handle] was swapped: shows its frame if it is a window. Called on the thread that swapped, with its context
   * still current; the handle is all it needs, so any eglSwapBuffers can end here.
   */
  public static void swapped(long handle) {
    EglWindow w = WINDOWS.get(handle);
    if (w != null) w.present();
  }

  /** The app destroys surface [handle] (which the caller does): forgets it. The view keeps its last picture, as on a device. */
  public static void close(long handle) {
    EglWindow w = WINDOWS.remove(handle);
    if (w == null) return;
    w.free();
    if (w.pbuffer != handle) w.destroy(w.pbuffer);
  }

  /** The windows open on [display]: what {@link #closeAll} is to close if an eglTerminate ends it, and none made after that. */
  public static List<EglWindow> on(long display) {
    return WINDOWS.values().stream().filter(w -> w.display == display).toList();
  }

  /** The display of these [windows] ended, and its surfaces with it. An eglTerminate while others use the display ends nothing. */
  public static void closeAll(List<EglWindow> windows) {
    for (EglWindow w : windows) {
      if (WINDOWS.remove(w.handle, w)) w.free();
    }
  }

  private synchronized void free() {
    closed = true;
    DirectBuffers.free(pixels);
    pixels = null;
    for (int i = 0; i < POOL; i++) {
      if (pool[i] != null) VideoSurfaces.retire(pool[i]);
      pool[i] = null;
    }
  }

  private synchronized void present() {
    View view = VideoSurfaces.viewOf(texture);
    boolean encoded = view == null && InputSurface.of(texture) != null;
    if (closed || view == null && !encoded) return;
    long draw = pbuffer;
    if (current(EGL_DRAW) != draw) return;
    long read = current(EGL_READ);
    // glReadPixels reads the context's read surface, which the app may have made another one.
    if (read != draw && !makeCurrent(draw, draw)) return;
    boolean opaque = noAlpha || encoded || (view instanceof SurfaceView s ? !ShadowSimSurfaceView.translucent(s) : view.isOpaque());
    Bitmap picture = read(opaque);
    if (picture != null) VideoSurfaces.publish(texture, picture, time);
    int[] size = size(texture);
    if (size != null && (size[0] != width || size[1] != height)) resize(size);
    if (read != draw) makeCurrent(pbuffer, read);
  }

  /** A device's window takes its view's new size with the first buffer after a swap. */
  private void resize(int[] size) {
    long old = pbuffer;
    long made;
    try (Arena a = Arena.ofConfined()) {
      MemorySegment attribs = a.allocateFrom(ValueLayout.JAVA_INT, 0x3057 /* EGL_WIDTH */, size[0], 0x3056 /* EGL_HEIGHT */, size[1],
          0x3038 /* EGL_NONE */);
      made = address(Gl.call("eglCreatePbufferSurface", "PPPP", Gl.address(display), Gl.address(config), attribs));
    }
    if (made == 0) return;
    if (!makeCurrent(made, made)) {
      destroy(made);
      return;
    }
    if (HostOs.MAC) {  // as makePixels, with the app's context, which is current on it already
      try (Arena a = Arena.ofConfined()) {
        readPixels(a.allocate(4), 1, 1);
      }
    }
    pbuffer = made;
    width = size[0];
    height = size[1];
    DirectBuffers.free(pixels);
    pixels = null;
    if (old != handle) destroy(old);
  }

  // ---------------------------------------------------------------- the frame

  /**
   * The window's picture, with the context's state as it was. The pixels go in as they are: a window's colours are
   * premultiplied by its alpha, as a Bitmap's are. GL's first row is the bottom one.
   */
  private Bitmap read(boolean opaque) {
    if (pixels == null) pixels = ByteBuffer.allocateDirect(width * height * 4);
    MemorySegment px = MemorySegment.ofBuffer(pixels.clear());
    if (!readPixels(px, width, height)) return null;
    int alpha = opaque ? 0xff000000 : 0;
    int[] top = new int[width];
    int[] bottom = new int[width];
    for (int y = 0; y < (height + 1) / 2; y++) {
      long up = 4L * width * y;
      long down = 4L * width * (height - 1 - y);
      MemorySegment.copy(px, ValueLayout.JAVA_INT, up, bottom, 0, width);
      MemorySegment.copy(px, ValueLayout.JAVA_INT, down, top, 0, width);
      convert(top, alpha);
      convert(bottom, alpha);
      MemorySegment.copy(top, 0, px, ValueLayout.JAVA_INT, up, width);
      MemorySegment.copy(bottom, 0, px, ValueLayout.JAVA_INT, down, width);
    }
    int slot = VideoSurfaces.spare(pool, next, width, height);
    next = (slot + 1) % POOL;
    Bitmap b = pool[slot];
    b.copyPixelsFromBuffer(pixels);
    return b;
  }

  /** A row of GL's R, G, B, A bytes to the order a Bitmap holds here, with [alpha] added. */
  private static void convert(int[] row, int alpha) {
    if (VideoToolbox.BITMAP_BGRA) {
      for (int x = 0; x < row.length; x++) {
        int v = row[x];
        row[x] = v & 0xff00ff00 | (v & 0xff) << 16 | v >>> 16 & 0xff | alpha;
      }
    } else if (alpha != 0) {
      for (int x = 0; x < row.length; x++) row[x] |= alpha;
    }
  }

  /**
   * glReadPixels of [width] by [height] in the window's corner: from its framebuffer, not one of the app's, and with no pack
   * state of the app's.
   */
  private boolean readPixels(MemorySegment to, int width, int height) {
    String version = Gl.string(Gl.call("glGetString", "PI", 0x1F02 /* GL_VERSION */));
    if (version == null) return false;
    boolean es1 = version.startsWith("OpenGL ES-");  // "OpenGL ES-CM 1.1": framebuffer objects are an extension there
    boolean es3 = !es1 && !version.startsWith("OpenGL ES 2");
    int target = es3 ? 0x8CA8 /* GL_READ_FRAMEBUFFER */ : 0x8D40 /* GL_FRAMEBUFFER */;
    int framebuffer = es1 ? 0 : get(es3 ? 0x8CAA /* GL_READ_FRAMEBUFFER_BINDING */ : 0x8CA6 /* GL_FRAMEBUFFER_BINDING */);
    if (framebuffer != 0) Gl.call("glBindFramebuffer", "VII", target, 0);
    int source = es3 ? get(0x0C02 /* GL_READ_BUFFER */) : GL_BACK;
    if (source != GL_BACK) Gl.call("glReadBuffer", "VI", GL_BACK);
    int buffer = es3 ? get(0x88ED /* GL_PIXEL_PACK_BUFFER_BINDING */) : 0;
    if (buffer != 0) Gl.call("glBindBuffer", "VII", 0x88EB /* GL_PIXEL_PACK_BUFFER */, 0);
    int alignment = pack(0x0D05 /* GL_PACK_ALIGNMENT */, 4);
    int rowLength = es3 ? pack(0x0D02 /* GL_PACK_ROW_LENGTH */, 0) : 0;
    int skipRows = es3 ? pack(0x0D03 /* GL_PACK_SKIP_ROWS */, 0) : 0;
    int skipPixels = es3 ? pack(0x0D04 /* GL_PACK_SKIP_PIXELS */, 0) : 0;

    Gl.call("glReadPixels", "VIIIIIIP", 0, 0, width, height, 0x1908 /* GL_RGBA */, 0x1401 /* GL_UNSIGNED_BYTE */, to);

    if (skipPixels != 0) pack(0x0D04, skipPixels);
    if (skipRows != 0) pack(0x0D03, skipRows);
    if (rowLength != 0) pack(0x0D02, rowLength);
    if (alignment != 4) pack(0x0D05, alignment);
    if (buffer != 0) Gl.call("glBindBuffer", "VII", 0x88EB, buffer);
    if (source != GL_BACK) Gl.call("glReadBuffer", "VI", source);
    if (framebuffer != 0) Gl.call("glBindFramebuffer", "VII", target, framebuffer);
    return true;
  }

  /** Sets a glPixelStorei parameter, and answers what it was. */
  private static int pack(int name, int value) {
    int was = get(name);
    if (was != value) Gl.call("glPixelStorei", "VII", name, value);
    return was;
  }

  private static int get(int name) {
    try (Arena a = Arena.ofConfined()) {
      MemorySegment v = a.allocate(ValueLayout.JAVA_INT);
      Gl.call("glGetIntegerv", "VIP", name, v);
      return v.get(ValueLayout.JAVA_INT, 0);
    }
  }

  // ---------------------------------------------------------------- EGL

  /**
   * Gives a window's first pbuffer its size. ANGLE on Metal makes a pbuffer's pixels with the first draw or read, and until
   * then it is 0 by 0: for eglQuerySurface, for the viewport of the first context made current on it, and for a scissored
   * glClear, which drew nothing. So a pixel is read, with a context and on a thread of its own: the app's current context
   * stays as it is.
   */
  private void makePixels(long surface) {
    if (!HostOs.MAC) return;
    CompletableFuture.runAsync(() -> {
      try (Arena a = Arena.ofConfined()) {
        MemorySegment d = Gl.address(display), s = Gl.address(surface), none = MemorySegment.NULL;
        MemorySegment es2 = a.allocateFrom(ValueLayout.JAVA_INT, 0x3098 /* EGL_CONTEXT_CLIENT_VERSION */, 2, 0x3038 /* EGL_NONE */);
        Object context = Gl.call("eglCreateContext", "PPPPP", d, Gl.address(config), none, es2);
        if ((int) Gl.call("eglMakeCurrent", "IPPPP", d, s, s, context) != 0) {
          Gl.call("glReadPixels", "VIIIIIIP", 0, 0, 1, 1, 0x1908 /* GL_RGBA */, 0x1401 /* GL_UNSIGNED_BYTE */, a.allocate(4));
          Gl.call("eglMakeCurrent", "IPPPP", d, none, none, none);
        }
        Gl.call("eglDestroyContext", "IPP", d, context);
        Gl.call("eglReleaseThread", "I");
      }
    }, r -> new Thread(r, "apksim-egl-window").start()).join();
  }

  private static long address(Object pointer) {
    return ((MemorySegment) pointer).address();
  }

  private static long current(int which) {
    return address(Gl.call("eglGetCurrentSurface", "PI", which));
  }

  private boolean makeCurrent(long draw, long read) {
    Object context = Gl.call("eglGetCurrentContext", "P");
    return (int) Gl.call("eglMakeCurrent", "IPPPP", Gl.address(display), Gl.address(draw), Gl.address(read), context) != 0;
  }

  private void destroy(long surface) {
    Gl.call("eglDestroySurface", "IPP", Gl.address(display), Gl.address(surface));
  }
}
