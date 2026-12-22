package dev.apksim.gl;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLObjectHandle;
import android.opengl.EGLSurface;
import dev.apksim.video.EglWindow;
import dev.apksim.video.InputSurface;
import dev.apksim.video.VideoSurfaces;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowEGL14;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * android.opengl.EGL14 on a real EGL (see {@link Gl}); Robolectric's stand-ins where there is none. Handles are the
 * native pointers, as on a device, and the EGL_NO_* objects have handle 0. A window surface (there is no GLES
 * window to draw into here) is a pbuffer of the same size, whose frames a view shows or an encoder takes ({@link EglWindow}).
 */
@Implements(EGL14.class)
public class ShadowSimEGL14 extends ShadowEGL14 {
  private static volatile boolean noObjects;

  private static boolean on() {
    if (!Gl.on()) return false;
    if (!noObjects) {
      synchronized (ShadowSimEGL14.class) {
        if (!noObjects) {
          // Android's static initializer (native there) makes these; Robolectric leaves them null.
          EGL14.EGL_NO_DISPLAY = handle(EGLDisplay.class, 0);
          EGL14.EGL_NO_CONTEXT = handle(EGLContext.class, 0);
          EGL14.EGL_NO_SURFACE = handle(EGLSurface.class, 0);
          noObjects = true;
        }
      }
    }
    return true;
  }

  private static <T extends EGLObjectHandle> T handle(Class<T> type, long h) {
    return ReflectionHelpers.callConstructor(type, ClassParameter.from(long.class, h));
  }

  /** Android's own extensions (EGLExt) of these surfaces: the time of a window's next pictures. */
  @Implements(android.opengl.EGLExt.class)
  public static class Extensions {
    @Implementation
    protected static boolean eglPresentationTimeANDROID(EGLDisplay display, EGLSurface surface, long time) {
      if (surface == null || surface.getNativeHandle() == 0) return false;
      EglWindow.time(surface.getNativeHandle(), time);
      return true;
    }
  }

  private static MemorySegment ptr(EGLObjectHandle h) {
    return h == null ? MemorySegment.NULL : MemorySegment.ofAddress(h.getNativeHandle());
  }

  /** A surface: for a window, the pbuffer it has now. */
  private static MemorySegment ptr(EGLSurface s) {
    return s == null ? MemorySegment.NULL : MemorySegment.ofAddress(EglWindow.pbuffer(s.getNativeHandle()));
  }

  private static long addr(Object p) {
    return ((MemorySegment) p).address();
  }

  private static boolean ok(Object r) {
    return (int) r != 0;
  }

  @Implementation
  protected static int eglGetError() {
    if (!on()) return ShadowEGL14.eglGetError();
    return (int) Gl.call("eglGetError", "I");
  }

  @Implementation
  protected static EGLDisplay eglGetDisplay(int displayId) {
    if (!on()) return ShadowEGL14.eglGetDisplay(displayId);
    if (dev.apksim.HostOs.MAC) {
      long d = metalDisplay();
      if (d != 0) return handle(EGLDisplay.class, d);
    }
    return handle(EGLDisplay.class, addr(Gl.call("eglGetDisplay", "PP", MemorySegment.ofAddress(displayId))));
  }

  /**
   * ANGLE's display on Metal, or 0 when this ANGLE has none. Its default display on a Mac is desktop OpenGL (CGL), which
   * shares one context among all threads and remembers the threads it is current on by their address: a thread that ended
   * leaves its entry behind, so the next thread at that address was taken to have the context and its first call
   * (eglCreatePbufferSurface) wrote through freed memory. Any code that makes a surface on a thread of its own and ends
   * the thread did it, such as a video player's placeholder surface: the second or third one killed the process.
   */
  private static long metalDisplay() {
    try (Arena a = Arena.ofConfined()) {
      MemorySegment attribs = a.allocateFrom(ValueLayout.JAVA_INT,
          0x3203 /* EGL_PLATFORM_ANGLE_TYPE_ANGLE */, 0x3489 /* EGL_PLATFORM_ANGLE_TYPE_METAL_ANGLE */, EGL14.EGL_NONE);
      return addr(Gl.call("eglGetPlatformDisplayEXT", "PIPP", 0x3202 /* EGL_PLATFORM_ANGLE_ANGLE */, MemorySegment.NULL, attribs));
    } catch (UnsupportedOperationException e) {
      return 0;  // not an ANGLE (-Dapksim.gles.dir)
    }
  }

  @Implementation
  protected static boolean eglInitialize(EGLDisplay dpy, int[] major, int majorOffset, int[] minor, int minorOffset) {
    if (!on()) return ShadowEGL14.eglInitialize(dpy, major, majorOffset, minor, minorOffset);
    int[] version = new int[2];
    boolean r = Gl.initialize(ptr(dpy).address(), version);
    if (major != null) major[majorOffset] = version[0];
    if (minor != null) minor[minorOffset] = version[1];
    return r;
  }

  @Implementation
  protected static boolean eglTerminate(EGLDisplay dpy) {
    if (!on()) return true;
    long display = ptr(dpy).address();
    java.util.List<EglWindow> windows = EglWindow.on(display);
    int ended = Gl.terminate(display);
    if (ended == 2) EglWindow.closeAll(windows);
    return ended != 0;
  }

  @Implementation
  protected static String eglQueryString(EGLDisplay dpy, int name) {
    if (!on()) return "";
    return Gl.string(Gl.call("eglQueryString", "PPI", ptr(dpy), name));
  }

  @Implementation
  protected static boolean eglChooseConfig(EGLDisplay dpy, int[] attribList, int attribOffset, EGLConfig[] configs,
      int configsOffset, int configSize, int[] numConfig, int numConfigOffset) {
    if (!on()) {
      // Robolectric's counts one config, and writes it whatever room there is: none may be asked for with an empty array.
      boolean r = ShadowEGL14.eglChooseConfig(dpy, attribList, attribOffset, null, 0, configSize, numConfig, numConfigOffset);
      if (configs == null) return r;
      if (configSize > 0) configs[configsOffset] = handle(EGLConfig.class, standInConfig(attribList, attribOffset));
      else numConfig[numConfigOffset] = 0;
      return r;
    }
    try (Arena a = Arena.ofConfined()) {
      Gl.Copy attribs = Gl.array(a, pbufferConfig(attribList, attribOffset), 0);
      MemorySegment out = a.allocate(ValueLayout.ADDRESS, Math.max(1, configSize));
      MemorySegment n = a.allocate(ValueLayout.JAVA_INT);
      boolean r = ok(Gl.call("eglChooseConfig", "IPPPIP", ptr(dpy), attribs.seg(),
          configs == null ? MemorySegment.NULL : out, configSize, n));
      int count = n.get(ValueLayout.JAVA_INT, 0);
      if (numConfig != null) numConfig[numConfigOffset] = count;
      if (configs != null) {
        for (int i = 0; i < Math.min(count, configSize); i++) {
          configs[configsOffset + i] = handle(EGLConfig.class, out.getAtIndex(ValueLayout.ADDRESS, i).address());
        }
        NO_ALPHA.set(asksNoAlpha(attribList, attribOffset) ? alphaOnly(dpy, configs, configsOffset, Math.min(count, configSize)) : null);
      }
      return r;
    }
  }

  /**
   * Configs this thread's last eglChooseConfig gave for an explicit EGL_ALPHA_SIZE of 0, when every one of them has alpha. A
   * device has RGBX window configs and GLSurfaceView's default chooser takes nothing else ("No config chosen"); ANGLE's
   * and Mesa's pbuffer configs all have alpha. These are said to have none: nobody sees the pbuffer's.
   */
  private static final ThreadLocal<java.util.Set<Long>> NO_ALPHA = new ThreadLocal<>();

  private static boolean asksNoAlpha(int[] attribList, int offset) {
    for (int i = offset; attribList != null && i + 1 < attribList.length && attribList[i] != EGL14.EGL_NONE; i += 2) {
      if (attribList[i] == EGL14.EGL_ALPHA_SIZE) return attribList[i + 1] == 0;
    }
    return false;
  }

  private static java.util.Set<Long> alphaOnly(EGLDisplay dpy, EGLConfig[] configs, int from, int count) {
    java.util.Set<Long> handles = new java.util.HashSet<>();
    int[] alpha = new int[1];
    NO_ALPHA.remove();
    for (int i = from; i < from + count; i++) {
      if (!eglGetConfigAttrib(dpy, configs[i], EGL14.EGL_ALPHA_SIZE, alpha, 0) || alpha[0] == 0) return null;
      handles.add(configs[i].getNativeHandle());
    }
    return handles;
  }

  /** The stand-in's configs (one for each list of attributes asked for): what eglGetConfigAttrib answers about them. */
  private static final java.util.List<java.util.Map<Integer, Integer>> STAND_IN_CONFIGS = new java.util.ArrayList<>();

  /**
   * The handle of a stand-in config that has what was asked for. A GLSurfaceView (and any app that picks a config as it
   * does) reads the sizes back, and found none it could use where every eglGetConfigAttrib failed: "No config chosen".
   */
  private static long standInConfig(int[] attribList, int offset) {
    java.util.Map<Integer, Integer> asked = new java.util.HashMap<>();
    for (int i = offset; attribList != null && i + 1 < attribList.length && attribList[i] != EGL14.EGL_NONE; i += 2) {
      asked.put(attribList[i], Math.max(0, attribList[i + 1]));  // EGL_DONT_CARE is -1
    }
    synchronized (STAND_IN_CONFIGS) {
      int at = STAND_IN_CONFIGS.indexOf(asked);
      if (at < 0) {
        at = STAND_IN_CONFIGS.size();
        STAND_IN_CONFIGS.add(asked);
      }
      return at + 1;
    }
  }

  /**
   * An attribute of stand-in config [id]: what was asked for, and for the rest what a device's config says, since an app
   * may check that its choice draws into windows or with ES 2 before it uses it. A size nobody asked for is 0.
   */
  private static int standInAttribute(java.util.Map<Integer, Integer> asked, int id, int attribute) {
    int value = asked.getOrDefault(attribute, 0);
    return switch (attribute) {  // by number: the runtime's EGL14 has no compile-time constants
      case 0x3028 /* EGL_CONFIG_ID */ -> id;
      case EGL_SURFACE_TYPE -> value | EGL_WINDOW_BIT | EGL_PBUFFER_BIT;
      case 0x3040 /* EGL_RENDERABLE_TYPE */, 0x3042 /* EGL_CONFORMANT */ ->
          value | EGL14.EGL_OPENGL_ES_BIT | EGL14.EGL_OPENGL_ES2_BIT | 0x0040 /* EGL_OPENGL_ES3_BIT_KHR */;
      case 0x3020 /* EGL_BUFFER_SIZE */ -> Math.max(value, asked.getOrDefault(EGL14.EGL_RED_SIZE, 0) + asked.getOrDefault(EGL14.EGL_GREEN_SIZE, 0)
          + asked.getOrDefault(EGL14.EGL_BLUE_SIZE, 0) + asked.getOrDefault(EGL14.EGL_ALPHA_SIZE, 0));
      case 0x303F /* EGL_COLOR_BUFFER_TYPE */ -> EGL14.EGL_RGB_BUFFER;
      case 0x3027 /* EGL_CONFIG_CAVEAT */, 0x3034 /* EGL_TRANSPARENT_TYPE */ -> EGL14.EGL_NONE;
      default -> value;
    };
  }

  private static final int EGL_SURFACE_TYPE = 0x3033;
  private static final int EGL_WINDOW_BIT = 0x0004;
  private static final int EGL_PBUFFER_BIT = 0x0001;
  private static final int EGL_RECORDABLE_ANDROID = 0x3142;

  /**
   * An eglChooseConfig attribute list as this EGL can answer it. A window surface here is a pbuffer
   * (eglCreateWindowSurface), so a config asked for windows, or for no surface type at all (EGL then means windows: WebRTC's
   * EglBase does this), is asked for pbuffers instead; and EGL_RECORDABLE_ANDROID, which only Android's EGL knows, is left
   * out. Mesa's surfaceless platform has no window configs, so these found none and WebRTC threw.
   */
  static int[] pbufferConfig(int[] attribList, int offset) {
    if (attribList == null) return new int[] {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL14.EGL_NONE};
    java.util.ArrayList<Integer> out = new java.util.ArrayList<>();
    boolean surfaceType = false;
    for (int i = offset; i + 1 < attribList.length && attribList[i] != EGL14.EGL_NONE; i += 2) {
      int key = attribList[i];
      int value = attribList[i + 1];
      if (key == EGL_RECORDABLE_ANDROID) continue;
      if (key == EGL_SURFACE_TYPE) {
        surfaceType = true;
        if (value != -1 /* EGL_DONT_CARE */ && (value & EGL_WINDOW_BIT) != 0) value = (value & ~EGL_WINDOW_BIT) | EGL_PBUFFER_BIT;
      }
      out.add(key);
      out.add(value);
    }
    if (!surfaceType) {
      out.add(EGL_SURFACE_TYPE);
      out.add(EGL_PBUFFER_BIT);
    }
    out.add(EGL14.EGL_NONE);
    return out.stream().mapToInt(Integer::intValue).toArray();
  }

  @Implementation
  protected static boolean eglGetConfigAttrib(EGLDisplay dpy, EGLConfig config, int attribute, int[] value, int offset) {
    if (!on()) {
      synchronized (STAND_IN_CONFIGS) {
        long at = config == null ? 0 : config.getNativeHandle();
        if (at < 1 || at > STAND_IN_CONFIGS.size()) return false;
        value[offset] = standInAttribute(STAND_IN_CONFIGS.get((int) at - 1), (int) at, attribute);
        return true;
      }
    }
    try (Arena a = Arena.ofConfined()) {
      MemorySegment v = a.allocate(ValueLayout.JAVA_INT);
      boolean r = ok(Gl.call("eglGetConfigAttrib", "IPPIP", ptr(dpy), ptr(config), attribute, v));
      value[offset] = v.get(ValueLayout.JAVA_INT, 0);
      if (attribute == EGL14.EGL_ALPHA_SIZE && config != null) {
        java.util.Set<Long> noAlpha = NO_ALPHA.get();
        if (noAlpha != null && noAlpha.contains(config.getNativeHandle())) value[offset] = 0;
      }
      // A window surface here is a pbuffer, so what draws into these draws into windows (Mesa's surfaceless have no such bit).
      if (r && attribute == EGL_SURFACE_TYPE && (value[offset] & EGL_PBUFFER_BIT) != 0) value[offset] |= EGL_WINDOW_BIT;
      return r;
    }
  }

  @Implementation
  protected static EGLContext eglCreateContext(EGLDisplay dpy, EGLConfig config, EGLContext share, int[] attribList, int offset) {
    if (!on()) {
      // No list, or one that names no version, asks for OpenGL ES 1, as a GLSurfaceView does by default; Robolectric's
      // reads the list whatever it is, and has versions 2 and 3 only. The handle is the version (Gl.current).
      boolean named = false;
      for (int i = offset; attribList != null && i + 1 < attribList.length && attribList[i] != EGL14.EGL_NONE; i += 2) {
        named |= attribList[i] == EGL14.EGL_CONTEXT_CLIENT_VERSION && attribList[i + 1] != 1;
      }
      return named ? ShadowEGL14.eglCreateContext(dpy, config, share, attribList, offset) : handle(EGLContext.class, 1);
    }
    try (Arena a = Arena.ofConfined()) {
      Gl.Copy attribs = Gl.array(a, attribList, offset);
      return handle(EGLContext.class, addr(Gl.call("eglCreateContext", "PPPPP", ptr(dpy), ptr(config), ptr(share), attribs.seg())));
    }
  }

  @Implementation
  protected static boolean eglDestroyContext(EGLDisplay dpy, EGLContext ctx) {
    if (!on()) return true;
    return ok(Gl.call("eglDestroyContext", "IPP", ptr(dpy), ptr(ctx)));
  }

  @Implementation
  protected static boolean eglQueryContext(EGLDisplay dpy, EGLContext ctx, int attribute, int[] value, int offset) {
    if (!on()) return ShadowEGL14.eglQueryContext(dpy, ctx, attribute, value, offset);
    try (Arena a = Arena.ofConfined()) {
      MemorySegment v = a.allocate(ValueLayout.JAVA_INT);
      boolean r = ok(Gl.call("eglQueryContext", "IPPIP", ptr(dpy), ptr(ctx), attribute, v));
      value[offset] = v.get(ValueLayout.JAVA_INT, 0);
      return r;
    }
  }

  @Implementation
  protected static EGLSurface eglCreatePbufferSurface(EGLDisplay dpy, EGLConfig config, int[] attribList, int offset) {
    if (!on()) return ShadowEGL14.eglCreatePbufferSurface(dpy, config, attribList, offset);
    try (Arena a = Arena.ofConfined()) {
      Gl.Copy attribs = Gl.array(a, attribList, offset);
      return handle(EGLSurface.class, addr(Gl.call("eglCreatePbufferSurface", "PPPP", ptr(dpy), ptr(config), attribs.seg())));
    }
  }

  /** Window surfaces a view shows, by handle: the System.nanoTime() each one's last swap counts as. */
  private static final java.util.concurrent.ConcurrentHashMap<Long, Long> SWAPPED = new java.util.concurrent.ConcurrentHashMap<>();
  private static final java.util.concurrent.atomic.AtomicLong STAND_IN_WINDOWS = new java.util.concurrent.atomic.AtomicLong(1000);

  /**
   * A window surface. A view's swaps wait for the display ({@link #awaitDisplay}), in test runs too: an idle wait ends when the
   * main thread has nothing due, which it always had with a thread that drew as fast as it could.
   */
  @Implementation
  protected static EGLSurface eglCreateWindowSurface(EGLDisplay dpy, EGLConfig config, Object win, int[] attribList, int offset) {
    EGLSurface s = on() ? windowPbuffer(dpy, config, win) : handle(EGLSurface.class, STAND_IN_WINDOWS.incrementAndGet());
    if (s.getNativeHandle() != 0 && shown(win)) {
      SWAPPED.put(s.getNativeHandle(), System.nanoTime());
    }
    if (!on() && win instanceof android.view.Surface to && InputSurface.of(to) != null && !toldNoGl) {
      toldNoGl = true;
      System.err.println("[apksim] an encoder's Surface is drawn into with OpenGL, which draws nothing here: its video stays empty (--gles on)");
    }
    return s;
  }

  private static volatile boolean toldNoGl;

  /** Whether the display takes a window's frames: not a video encoder's, an ImageReader's or a lone SurfaceTexture's. */
  private static boolean shown(Object win) {
    if (win instanceof android.view.SurfaceView || win instanceof android.view.SurfaceHolder) return true;
    return VideoSurfaces.viewOf(textureOf(win)) != null;
  }

  /** The SurfaceTexture that names a window's surface ({@link VideoSurfaces}), or null when it has none. */
  private static android.graphics.SurfaceTexture textureOf(Object win) {
    if (win instanceof android.graphics.SurfaceTexture t) return t;
    if (win instanceof android.view.SurfaceView v) win = v.getHolder();
    if (win instanceof android.view.SurfaceHolder h) win = h.getSurface();
    return win instanceof android.view.Surface s ? VideoSurfaces.textureOf(s) : null;
  }

  /**
   * On a device a shown window's eglSwapBuffers waits until the display has taken an earlier frame. A pbuffer's returns at once,
   * so a render thread that draws all the time (GLSurfaceView's default) kept a core busy with thousands of
   * frames a second. The rate is the instance's (120, --max-fps).
   */
  private static void awaitDisplay(EGLSurface surface) {
    Long last = surface == null ? null : SWAPPED.get(surface.getNativeHandle());
    if (last == null) return;
    long due = last + 1_000_000_000L / dev.apksim.Features.maxFps();
    long now;
    while ((now = System.nanoTime()) < due && !Thread.currentThread().isInterrupted()) {
      java.util.concurrent.locks.LockSupport.parkNanos(due - now);
    }
    // The grid goes on where it was unless the frame was late, so that a wakeup's jitter does not add up.
    SWAPPED.replace(surface.getNativeHandle(), now - due > 4_000_000L ? now : Math.min(due, now));
  }

  /** A pbuffer of the window's size (512 square when that is unknown); a view's shows its frames. */
  private static EGLSurface windowPbuffer(EGLDisplay dpy, EGLConfig config, Object win) {
    int w = 512;
    int h = 512;
    android.graphics.SurfaceTexture texture = textureOf(win);
    int[] size = EglWindow.size(texture);
    if (size != null) {
      w = size[0];
      h = size[1];
    } else if (win instanceof android.view.SurfaceView sv && sv.getWidth() > 0) {
      w = sv.getWidth();
      h = sv.getHeight();
    } else if (win instanceof android.view.SurfaceHolder holder && holder.getSurfaceFrame().width() > 0) {
      w = holder.getSurfaceFrame().width();
      h = holder.getSurfaceFrame().height();
    }
    EGLSurface s = eglCreatePbufferSurface(dpy, config, new int[] {0x3057 /* EGL_WIDTH */, w, 0x3056 /* EGL_HEIGHT */, h, EGL14.EGL_NONE}, 0);
    if (size != null && s.getNativeHandle() != 0) {
      int[] alpha = {1};
      eglGetConfigAttrib(dpy, config, EGL14.EGL_ALPHA_SIZE, alpha, 0);
      EglWindow.open(texture, dpy.getNativeHandle(), config.getNativeHandle(), alpha[0] == 0, s.getNativeHandle(), size);
    }
    return s;
  }

  @Implementation
  protected static boolean eglDestroySurface(EGLDisplay dpy, EGLSurface surface) {
    if (surface != null) SWAPPED.remove(surface.getNativeHandle());
    if (!on()) return true;
    if (surface != null) EglWindow.close(surface.getNativeHandle());
    return ok(Gl.call("eglDestroySurface", "IPP", ptr(dpy), ptr(surface)));
  }

  @Implementation
  protected static boolean eglQuerySurface(EGLDisplay dpy, EGLSurface surface, int attribute, int[] value, int offset) {
    if (!on()) return false;
    try (Arena a = Arena.ofConfined()) {
      MemorySegment v = a.allocate(ValueLayout.JAVA_INT);
      boolean r = ok(Gl.call("eglQuerySurface", "IPPIP", ptr(dpy), ptr(surface), attribute, v));
      value[offset] = v.get(ValueLayout.JAVA_INT, 0);
      return r;
    }
  }

  @Implementation
  protected static boolean eglMakeCurrent(EGLDisplay dpy, EGLSurface draw, EGLSurface read, EGLContext ctx) {
    boolean bound = on() ? ok(Gl.call("eglMakeCurrent", "IPPPP", ptr(dpy), ptr(draw), ptr(read), ptr(ctx)))
        : ShadowEGL14.eglMakeCurrent(dpy, draw, read, ctx);
    if (bound) Gl.current(ctx == null ? 0 : ctx.getNativeHandle());
    return bound;
  }

  @Implementation
  protected static EGLContext eglGetCurrentContext() {
    if (!on()) return ShadowEGL14.eglGetCurrentContext();
    return handle(EGLContext.class, addr(Gl.call("eglGetCurrentContext", "P")));
  }

  @Implementation
  protected static EGLSurface eglGetCurrentSurface(int readdraw) {
    if (!on()) return null;
    return handle(EGLSurface.class, EglWindow.handle(addr(Gl.call("eglGetCurrentSurface", "PI", readdraw))));
  }

  @Implementation
  protected static EGLDisplay eglGetCurrentDisplay() {
    if (!on()) return null;
    return handle(EGLDisplay.class, addr(Gl.call("eglGetCurrentDisplay", "P")));
  }

  @Implementation
  protected static boolean eglSwapBuffers(EGLDisplay dpy, EGLSurface surface) {
    awaitDisplay(surface);
    if (surface != null) EglWindow.awaitRoom(surface.getNativeHandle());
    if (!on()) return ShadowEGL14.eglSwapBuffers(dpy, surface);
    boolean swapped = ok(Gl.call("eglSwapBuffers", "IPP", ptr(dpy), ptr(surface)));
    if (swapped && surface != null) EglWindow.swapped(surface.getNativeHandle());
    return swapped;
  }

  @Implementation
  protected static boolean eglSwapInterval(EGLDisplay dpy, int interval) {
    if (!on()) return true;
    return ok(Gl.call("eglSwapInterval", "IPI", ptr(dpy), interval));
  }

  @Implementation
  protected static boolean eglBindAPI(int api) {
    if (!on()) return true;
    return ok(Gl.call("eglBindAPI", "II", api));
  }

  @Implementation
  protected static int eglQueryAPI() {
    if (!on()) return 0x30A0; // EGL_OPENGL_ES_API
    return (int) Gl.call("eglQueryAPI", "I");
  }

  @Implementation
  protected static boolean eglReleaseThread() {
    boolean released = !on() || ok(Gl.call("eglReleaseThread", "I"));
    if (released) Gl.current(0);
    return released;
  }

  @Implementation
  protected static boolean eglWaitGL() {
    if (!on()) return true;
    return ok(Gl.call("eglWaitGL", "I"));
  }

  @Implementation
  protected static boolean eglWaitClient() {
    if (!on()) return true;
    return ok(Gl.call("eglWaitClient", "I"));
  }

  @Implementation
  protected static boolean eglSurfaceAttrib(EGLDisplay dpy, EGLSurface surface, int attribute, int value) {
    if (!on()) return true;
    return ok(Gl.call("eglSurfaceAttrib", "IPPII", ptr(dpy), ptr(surface), attribute, value));
  }
}
