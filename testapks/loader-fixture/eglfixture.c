// libeglfixture.so: native EGL, GLES and ANativeWindow as an engine uses them (Flutter's, a game's, a video player's):
// a context on a pbuffer drawn into and read back, functions found through eglGetProcAddress, calls with arguments on
// the stack (glBlitFramebuffer's ten, glTexSubImage3D's eleven), a window surface on a view's Surface whose frames the
// view shows after eglSwapBuffers, the same Surface drawn in software (ANativeWindow_lock, unlockAndPost), and a render
// thread that draws frames until it is stopped. Each check returns "ok" (the window ones "ok WIDTHxHEIGHT") or what
// went wrong. A device passes them all. The test app's NativeEglTest and its apksim://nativegl screen call them through
// EglFixture. Built by build.sh into the test app's jniLibs.
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static __thread char err[256];
#define FAIL(...) do { snprintf(err, sizeof err, __VA_ARGS__); return err; } while (0)

typedef struct {
  EGLDisplay display;
  EGLConfig config;
  EGLContext context;
  int initialized;
} Egl;

static const char *egl_open(Egl *e) {
  e->display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
  if (e->display == EGL_NO_DISPLAY) FAIL("eglGetDisplay: no display (error 0x%x)", eglGetError());
  EGLint major = 0, minor = 0;
  if (!eglInitialize(e->display, &major, &minor)) FAIL("eglInitialize failed: 0x%x", eglGetError());
  e->initialized = 1;
  if (major != 1 || minor < 4) FAIL("EGL %d.%d", major, minor);
  if (!eglQueryString(e->display, EGL_EXTENSIONS) || !eglQueryString(e->display, EGL_VENDOR)) FAIL("eglQueryString is NULL");
  // What Flutter's engine asks for its window: RGBA 8888 with a stencil buffer, drawn by OpenGL ES 2 or later.
  const EGLint want[] = {EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                         EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                         EGL_DEPTH_SIZE, 0, EGL_STENCIL_SIZE, 8, EGL_NONE};
  EGLint count = 0;
  if (!eglChooseConfig(e->display, want, &e->config, 1, &count) || count < 1) FAIL("eglChooseConfig: %d configs, error 0x%x", count, eglGetError());
  EGLint stencil = 0, visual = -1;
  if (!eglGetConfigAttrib(e->display, e->config, EGL_STENCIL_SIZE, &stencil) || stencil < 8) FAIL("stencil size %d", stencil);
  if (!eglGetConfigAttrib(e->display, e->config, EGL_NATIVE_VISUAL_ID, &visual)) FAIL("no EGL_NATIVE_VISUAL_ID: 0x%x", eglGetError());
  const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
  e->context = eglCreateContext(e->display, e->config, EGL_NO_CONTEXT, version);
  if (e->context == EGL_NO_CONTEXT) FAIL("eglCreateContext failed: 0x%x", eglGetError());
  return NULL;
}

static void egl_close(Egl *e, EGLSurface surface) {
  eglMakeCurrent(e->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
  if (surface != EGL_NO_SURFACE) eglDestroySurface(e->display, surface);
  if (e->context != EGL_NO_CONTEXT) eglDestroyContext(e->display, e->context);
  if (e->initialized) eglTerminate(e->display);  // one user less: others go on drawing
  eglReleaseThread();
}

static int is(const uint8_t *px, int r, int g, int b) {
  return abs(px[0] - r) <= 2 && abs(px[1] - g) <= 2 && abs(px[2] - b) <= 2;
}

static GLuint program(const char *vertex, const char *fragment) {
  GLuint p = glCreateProgram();
  const char *sources[2] = {vertex, fragment};
  const GLenum kinds[2] = {GL_VERTEX_SHADER, GL_FRAGMENT_SHADER};
  for (int i = 0; i < 2; i++) {
    GLuint s = glCreateShader(kinds[i]);
    glShaderSource(s, 1, &sources[i], NULL);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) return 0;
    glAttachShader(p, s);
    glDeleteShader(s);
  }
  glBindAttribLocation(p, 0, "position");
  glLinkProgram(p);
  GLint ok = 0;
  glGetProgramiv(p, GL_LINK_STATUS, &ok);
  return ok ? p : 0;
}

// Blue, with the top left quarter red: the first row a view shows is the last one OpenGL has. [alpha] is what the clears
// leave in the alpha channel, which an opaque view ignores.
static void draw_quarters(int width, int height, float alpha) {
  glViewport(0, 0, width, height);
  glDisable(GL_SCISSOR_TEST);
  glClearColor(0, 0, 1, alpha);
  glClear(GL_COLOR_BUFFER_BIT);
  glEnable(GL_SCISSOR_TEST);
  glScissor(0, height - height / 2, width / 2, height / 2);
  glClearColor(1, 0, 0, alpha);
  glClear(GL_COLOR_BUFFER_BIT);
  glDisable(GL_SCISSOR_TEST);
}

static const char *offscreen_drawn(Egl *e, EGLSurface surface) {
  enum { N = 16 };
  if (eglGetCurrentContext() != e->context) FAIL("eglGetCurrentContext is not the context made current");
  if (eglGetCurrentSurface(EGL_DRAW) != surface || eglGetCurrentSurface(EGL_READ) != surface) FAIL("eglGetCurrentSurface is not the pbuffer");
  if (eglGetCurrentDisplay() != e->display) FAIL("eglGetCurrentDisplay is not the display");
  // eglGetError is the last call's: a failure nobody asked about is over once another call succeeds.
  EGLint id = 0;
  if (eglCreateWindowSurface(e->display, e->config, NULL, NULL) != EGL_NO_SURFACE || eglGetError() != EGL_BAD_NATIVE_WINDOW) FAIL("eglCreateWindowSurface(NULL) was not EGL_BAD_NATIVE_WINDOW");
  eglCreateWindowSurface(e->display, e->config, NULL, NULL);
  if (!eglQuerySurface(e->display, surface, EGL_CONFIG_ID, &id) || !id) FAIL("eglQuerySurface gives no config");
  EGLint left = eglGetError();
  if (left != EGL_SUCCESS) FAIL("eglGetError after a call that succeeded: 0x%x", left);
  const char *version = (const char *)glGetString(GL_VERSION);
  if (!version || strncmp(version, "OpenGL ES ", 10)) FAIL("GL_VERSION is %s", version ? version : "NULL");
  uint8_t px[N * N * 4];
  draw_quarters(N, N, 1);
  glReadPixels(0, 0, N, N, GL_RGBA, GL_UNSIGNED_BYTE, px);
  if (!is(px + ((N - 1) * N + 1) * 4, 255, 0, 0)) FAIL("the top left is not red: %d %d %d", px[((N - 1) * N + 1) * 4], px[((N - 1) * N + 1) * 4 + 1], px[((N - 1) * N + 1) * 4 + 2]);
  if (!is(px + 4, 0, 0, 255) || !is(px + ((N - 1) * N + N - 1) * 4, 0, 0, 255)) FAIL("the bottom left or top right is not blue");

  // A program, a uniform and a triangle over the whole target.
  GLuint p = program("attribute vec2 position; void main() { gl_Position = vec4(position, 0.0, 1.0); }",
                     "precision mediump float; uniform vec4 colour; void main() { gl_FragColor = colour; }");
  if (!p) FAIL("the shaders did not compile or link");
  glUseProgram(p);
  glUniform4f(glGetUniformLocation(p, "colour"), 0, 1, 0, 1);
  static const GLfloat corners[] = {-1, -1, 3, -1, -1, 3};
  glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, corners);
  glEnableVertexAttribArray(0);
  glDrawArrays(GL_TRIANGLES, 0, 3);
  glReadPixels(0, 0, N, N, GL_RGBA, GL_UNSIGNED_BYTE, px);
  if (!is(px + (8 * N + 8) * 4, 0, 255, 0)) FAIL("the triangle is not green: %d %d %d", px[(8 * N + 8) * 4], px[(8 * N + 8) * 4 + 1], px[(8 * N + 8) * 4 + 2]);
  glDeleteProgram(p);

  // Ten arguments, the last two on the stack: the default framebuffer's green into a texture, read back from it. Once
  // by the imported name and once through eglGetProcAddress, as engines find their functions.
  typedef void (*Blit)(GLint, GLint, GLint, GLint, GLint, GLint, GLint, GLint, GLbitfield, GLenum);
  Blit blits[2] = {glBlitFramebuffer, (Blit)eglGetProcAddress("glBlitFramebuffer")};
  if (!blits[1]) FAIL("eglGetProcAddress(glBlitFramebuffer) is NULL");
  if (!eglGetProcAddress("glClear") || !eglGetProcAddress("eglSwapBuffers")) FAIL("eglGetProcAddress(glClear or eglSwapBuffers) is NULL");
  for (int i = 0; i < 2; i++) {
    GLuint texture = 0, target = 0;
    glGenTextures(1, &texture);
    glBindTexture(GL_TEXTURE_2D, texture);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, N, N, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    glGenFramebuffers(1, &target);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
    glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
    if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) FAIL("the texture's framebuffer is incomplete");
    glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
    blits[i](0, 0, N, N, 0, 0, N, N, GL_COLOR_BUFFER_BIT, GL_NEAREST);
    GLenum error = glGetError();
    if (error) FAIL("glBlitFramebuffer (%s): error 0x%x", i ? "eglGetProcAddress" : "imported", error);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, target);
    memset(px, 0, sizeof px);
    glReadPixels(0, 0, N, N, GL_RGBA, GL_UNSIGNED_BYTE, px);
    if (!is(px + (8 * N + 8) * 4, 0, 255, 0)) FAIL("the blitted texture is not green (%s)", i ? "eglGetProcAddress" : "imported");
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glDeleteFramebuffers(1, &target);
    glDeleteTextures(1, &texture);
  }

  // Eleven arguments, three on the stack: one layer of a 2x2x2 array texture written, then read back.
  GLuint layers = 0, reader = 0;
  glGenTextures(1, &layers);
  glBindTexture(GL_TEXTURE_2D_ARRAY, layers);
  glTexImage3D(GL_TEXTURE_2D_ARRAY, 0, GL_RGBA8, 2, 2, 2, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
  static const uint8_t yellow[16] = {255, 255, 0, 255, 255, 255, 0, 255, 255, 255, 0, 255, 255, 255, 0, 255};
  glTexSubImage3D(GL_TEXTURE_2D_ARRAY, 0, 0, 0, 1, 2, 2, 1, GL_RGBA, GL_UNSIGNED_BYTE, yellow);
  GLenum error = glGetError();
  if (error) FAIL("glTexSubImage3D: error 0x%x", error);
  glGenFramebuffers(1, &reader);
  glBindFramebuffer(GL_FRAMEBUFFER, reader);
  glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, layers, 0, 1);
  memset(px, 0, sizeof px);
  glReadPixels(0, 0, 2, 2, GL_RGBA, GL_UNSIGNED_BYTE, px);
  if (!is(px + 12, 255, 255, 0)) FAIL("the array texture's second layer is not yellow: %d %d %d", px[12], px[13], px[14]);
  glBindFramebuffer(GL_FRAMEBUFFER, 0);
  glDeleteFramebuffers(1, &reader);
  glDeleteTextures(1, &layers);
  if (!eglSwapBuffers(e->display, surface)) FAIL("eglSwapBuffers of a pbuffer failed: 0x%x", eglGetError());
  while ((error = glGetError())) FAIL("a GL error was left: 0x%x", error);
  return "ok";
}

static const char *offscreen(void) {
  Egl e = {EGL_NO_DISPLAY, NULL, EGL_NO_CONTEXT, 0};
  const char *bad = egl_open(&e);
  if (bad) {
    egl_close(&e, EGL_NO_SURFACE);
    return bad;
  }
  const EGLint size[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
  EGLSurface surface = eglCreatePbufferSurface(e.display, e.config, size);
  if (surface == EGL_NO_SURFACE) {
    snprintf(err, sizeof err, "eglCreatePbufferSurface failed: 0x%x", eglGetError());
    egl_close(&e, EGL_NO_SURFACE);
    return err;
  }
  const char *r;
  if (!eglMakeCurrent(e.display, surface, surface, e.context)) {
    snprintf(err, sizeof err, "eglMakeCurrent failed: 0x%x", eglGetError());
    r = err;
  } else {
    r = offscreen_drawn(&e, surface);
  }
  egl_close(&e, surface);
  if (!strcmp(r, "ok") && eglGetCurrentContext() != EGL_NO_CONTEXT) return "a context is still current after it was released";
  return r;
}

// Whether this machine has an EGL for native code at all: a display that initializes. A device always has; apksim has
// where a GLES library was found (NativeEglTest skips its cases elsewhere).
JNIEXPORT jboolean JNICALL Java_dev_apksim_composeapp_EglFixture_available(JNIEnv *env, jobject self) {
  (void)env, (void)self;
  EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
  EGLint major = 0, minor = 0;
  if (display == EGL_NO_DISPLAY || (intptr_t)display == -1 || eglInitialize(display, &major, &minor) != EGL_TRUE) return 0;
  eglTerminate(display);
  return major == 1;
}

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_EglFixture_offscreen(JNIEnv *env, jobject self) {
  (void)self;
  return (*env)->NewStringUTF(env, offscreen());
}

// Two users of the display, as two libraries of an app are: the first one's eglTerminate leaves the second's context and
// window surface drawing. With [last] (apksim, where nobody else is left) the second leaves without destroying them, and
// they are gone, as is what they held of the window.
static const char *users(JNIEnv *env, jobject surface, int last) {
  Egl a = {EGL_NO_DISPLAY, NULL, EGL_NO_CONTEXT, 0}, b = a;
  ANativeWindow *native = ANativeWindow_fromSurface(env, surface);
  if (!native) FAIL("ANativeWindow_fromSurface returned NULL");
  const char *r = egl_open(&a);
  if (!r) r = egl_open(&b);
  if (r) return r;
  EGLSurface egl = eglCreateWindowSurface(b.display, b.config, native, NULL);
  if (egl == EGL_NO_SURFACE) FAIL("eglCreateWindowSurface failed: 0x%x", eglGetError());
  egl_close(&a, EGL_NO_SURFACE);
  if (!eglMakeCurrent(b.display, egl, egl, b.context)) FAIL("eglMakeCurrent after another user's eglTerminate: 0x%x", eglGetError());
  draw_quarters(ANativeWindow_getWidth(native), ANativeWindow_getHeight(native), 1);
  if (!eglSwapBuffers(b.display, egl)) FAIL("eglSwapBuffers after another user's eglTerminate: 0x%x", eglGetError());
  if (!last) {
    egl_close(&b, egl);
    ANativeWindow_release(native);
    return "ok";
  }
  eglMakeCurrent(b.display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
  if (!eglTerminate(b.display)) FAIL("the last eglTerminate failed: 0x%x", eglGetError());
  if (!eglTerminate(b.display)) FAIL("eglTerminate of a display that nobody uses failed: 0x%x", eglGetError());
  EGLint width = 0;
  if (!eglInitialize(b.display, NULL, NULL)) FAIL("eglInitialize again: 0x%x", eglGetError());
  if (eglQuerySurface(b.display, egl, EGL_WIDTH, &width)) r = "the window surface outlived the display";
  else if (eglMakeCurrent(b.display, EGL_NO_SURFACE, EGL_NO_SURFACE, b.context)) r = "the context outlived the display";
  eglTerminate(b.display);
  ANativeWindow_release(native);
  return r ? r : "ok";
}

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_EglFixture_users(JNIEnv *env, jobject self, jobject surface, jboolean last) {
  (void)self;
  return (*env)->NewStringUTF(env, users(env, surface, last));
}

// The WINDOW_FORMAT_* of the Surface itself, with no EGL surface on it: as it is, and once [change] (a Runnable, or NULL)
// has run; -1 when setBuffersGeometry does not set another, or format 0 does not take that back.
JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_EglFixture_ownFormat(JNIEnv *env, jobject self, jobject surface, jobject change) {
  (void)self;
  ANativeWindow *native = ANativeWindow_fromSurface(env, surface);
  if (!native) return -1;
  int own = ANativeWindow_getFormat(native);
  ANativeWindow_setBuffersGeometry(native, 0, 0, WINDOW_FORMAT_RGBX_8888);
  if (ANativeWindow_getFormat(native) != WINDOW_FORMAT_RGBX_8888) own = -1;
  ANativeWindow_setBuffersGeometry(native, 0, 0, 0);
  if (ANativeWindow_getFormat(native) != own) own = -1;
  if (change && own != -1) {
    (*env)->CallVoidMethod(env, change, (*env)->GetMethodID(env, (*env)->GetObjectClass(env, change), "run", "()V"));
    own = ANativeWindow_getFormat(native);
  }
  ANativeWindow_release(native);
  return own;
}

// Tidies up with an exception of the app's pending, which the caller is to get: the size and the last release.
JNIEXPORT void JNICALL Java_dev_apksim_composeapp_EglFixture_throwAndRelease(JNIEnv *env, jobject self, jobject surface) {
  (void)self;
  ANativeWindow *native = ANativeWindow_fromSurface(env, surface);
  (*env)->ThrowNew(env, (*env)->FindClass(env, "java/lang/IllegalStateException"), "the app's own");
  if (!native) return;
  int32_t width = ANativeWindow_getWidth(native);
  ANativeWindow_release(native);
  if (width <= 0) (*env)->ExceptionClear(env);  // the caller then hears of no exception, and fails
}

// A window surface on [surface], with buffers of [fixed_w] x [fixed_h] (0: the window's own size): two frames of
// draw_quarters, shown by the view once eglSwapBuffers returns, which leaves the context's state as it was. They have
// the times 1 s and 1.1 s, which only an encoder's surface makes anything of (both are long past for a view's).
static const char *window(JNIEnv *env, jobject surface, int fixed_w, int fixed_h, float alpha) {
  ANativeWindow *native = ANativeWindow_fromSurface(env, surface);
  if (!native) FAIL("ANativeWindow_fromSurface returned NULL");
  ANativeWindow_acquire(native);
  ANativeWindow_release(native);
  if (fixed_w && ANativeWindow_setBuffersGeometry(native, fixed_w, fixed_h, 0)) FAIL("ANativeWindow_setBuffersGeometry(%d, %d) failed", fixed_w, fixed_h);
  int width = ANativeWindow_getWidth(native), height = ANativeWindow_getHeight(native), format = ANativeWindow_getFormat(native);
  static char result[64];
  const char *r = NULL;
  Egl e = {EGL_NO_DISPLAY, NULL, EGL_NO_CONTEXT, 0};
  EGLSurface egl = EGL_NO_SURFACE;
  if (width <= 0 || height <= 0) {
    snprintf(err, sizeof err, "the window is %dx%d", width, height);
    r = err;
  } else if (format != WINDOW_FORMAT_RGBA_8888 && format != WINDOW_FORMAT_RGBX_8888 && format != WINDOW_FORMAT_RGB_565) {
    snprintf(err, sizeof err, "the window's format is %d", format);
    r = err;
  } else if ((r = egl_open(&e)) == NULL) {
    EGLint visual = 0, w = 0, h = 0;
    eglGetConfigAttrib(e.display, e.config, EGL_NATIVE_VISUAL_ID, &visual);
    if (ANativeWindow_setBuffersGeometry(native, fixed_w, fixed_h, visual)) {
      r = "ANativeWindow_setBuffersGeometry failed";
    } else if ((egl = eglCreateWindowSurface(e.display, e.config, native, NULL)) == EGL_NO_SURFACE) {
      snprintf(err, sizeof err, "eglCreateWindowSurface failed: 0x%x", eglGetError());
      r = err;
    } else if (!eglMakeCurrent(e.display, egl, egl, e.context)) {
      snprintf(err, sizeof err, "eglMakeCurrent failed: 0x%x", eglGetError());
      r = err;
    } else if (!eglQuerySurface(e.display, egl, EGL_WIDTH, &w) || !eglQuerySurface(e.display, egl, EGL_HEIGHT, &h) || w != width || h != height) {
      snprintf(err, sizeof err, "the surface is %dx%d, the window %dx%d", w, h, width, height);
      r = err;
    } else if (eglGetCurrentSurface(EGL_DRAW) != egl) {
      r = "eglGetCurrentSurface is not the window surface";
    } else {
      GLint alignment = 0;
      PFNEGLPRESENTATIONTIMEANDROIDPROC time = (PFNEGLPRESENTATIONTIMEANDROIDPROC)eglGetProcAddress("eglPresentationTimeANDROID");
      if (!time) r = "eglGetProcAddress(eglPresentationTimeANDROID) is NULL";
      glPixelStorei(GL_PACK_ALIGNMENT, 8);  // pads the rows of an odd width, for whoever reads them
      for (int frame = 0; frame < 2 && !r; frame++) {
        draw_quarters(width, height, alpha);
        if (!time(e.display, egl, 1000000000LL + frame * 100000000LL)) {
          snprintf(err, sizeof err, "eglPresentationTimeANDROID failed: 0x%x", eglGetError());
          r = err;
        } else if (!eglSwapBuffers(e.display, egl)) {
          snprintf(err, sizeof err, "eglSwapBuffers failed: 0x%x", eglGetError());
          r = err;
        }
      }
      glGetIntegerv(GL_PACK_ALIGNMENT, &alignment);
      if (!r && alignment != 8) r = "eglSwapBuffers changed GL_PACK_ALIGNMENT";
      GLenum error = glGetError();
      if (!r && error) {
        snprintf(err, sizeof err, "a GL error was left: 0x%x", error);
        r = err;
      }
    }
  }
  egl_close(&e, egl);
  ANativeWindow_release(native);
  if (r) return r;
  snprintf(result, sizeof result, "ok %dx%d", width, height);
  return result;
}

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_EglFixture_window(JNIEnv *env, jobject self, jobject surface, jint width, jint height, jfloat alpha) {
  (void)self;
  return (*env)->NewStringUTF(env, window(env, surface, width, height, alpha));
}

// The same picture drawn in software into 32x24 buffers the view scales: green, with the top left quarter red. With [rgbx]
// the buffers are RGBX_8888, whose fourth byte means nothing: it is left 0.
static const char *software(JNIEnv *env, jobject surface, int rgbx) {
  int format = rgbx ? WINDOW_FORMAT_RGBX_8888 : WINDOW_FORMAT_RGBA_8888;
  enum { W = 32, H = 24 };
  ANativeWindow *native = ANativeWindow_fromSurface(env, surface);
  if (!native) FAIL("ANativeWindow_fromSurface returned NULL");
  const char *r = "ok";
  ANativeWindow_Buffer buffer;
  memset(&buffer, 0, sizeof buffer);
  if (ANativeWindow_setBuffersGeometry(native, W, H, format)) {
    r = "ANativeWindow_setBuffersGeometry failed";
  } else if (ANativeWindow_getWidth(native) != W || ANativeWindow_getHeight(native) != H) {
    snprintf(err, sizeof err, "the window is %dx%d after setBuffersGeometry(%d, %d)", ANativeWindow_getWidth(native), ANativeWindow_getHeight(native), W, H);
    r = err;
  } else if (ANativeWindow_lock(native, &buffer, NULL)) {
    r = "ANativeWindow_lock failed";
  } else {
    if (buffer.width != W || buffer.height != H || buffer.stride < W || buffer.format != format || !buffer.bits) {
      snprintf(err, sizeof err, "the buffer is %dx%d, stride %d, format %d, bits %p", buffer.width, buffer.height, buffer.stride, buffer.format, buffer.bits);
      r = err;
    } else {
      for (int y = 0; y < H; y++) {
        uint8_t *row = (uint8_t *)buffer.bits + (size_t)y * buffer.stride * 4;
        for (int x = 0; x < W; x++) {
          int red = x < W / 2 && y < H / 2;
          row[x * 4] = red ? 255 : 0;
          row[x * 4 + 1] = red ? 0 : 255;
          row[x * 4 + 2] = 0;
          row[x * 4 + 3] = rgbx ? 0 : 255;
        }
      }
    }
    if (ANativeWindow_unlockAndPost(native) && !strcmp(r, "ok")) r = "ANativeWindow_unlockAndPost failed";
  }
  ANativeWindow_release(native);
  return r;
}

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_EglFixture_software(JNIEnv *env, jobject self, jobject surface, jboolean rgbx) {
  (void)self;
  return (*env)->NewStringUTF(env, software(env, surface, rgbx));
}

// One Surface is one window however often it is asked for: the same pointer, and a size or format set through one
// reference is the other's. Destroying the EGL surface on it gives it its own back (AOSP's Surface::disconnect), but not
// the last use of a reference.
static const char *same_window(JNIEnv *env, jobject surface) {
  ANativeWindow *a = ANativeWindow_fromSurface(env, surface), *b = ANativeWindow_fromSurface(env, surface);
  if (!a || !b) FAIL("ANativeWindow_fromSurface returned NULL");
  if (a != b) FAIL("two ANativeWindow_fromSurface calls for one Surface gave two windows");
  int width = ANativeWindow_getWidth(a), height = ANativeWindow_getHeight(a), own = ANativeWindow_getFormat(a);
  if (ANativeWindow_setBuffersGeometry(a, 40, 30, WINDOW_FORMAT_RGB_565)) FAIL("ANativeWindow_setBuffersGeometry failed");
  ANativeWindow_release(a);
  if (ANativeWindow_getWidth(b) != 40 || ANativeWindow_getHeight(b) != 30) FAIL("the window is %dx%d, not 40x30, once one reference is released", ANativeWindow_getWidth(b), ANativeWindow_getHeight(b));
  if (ANativeWindow_getFormat(b) != WINDOW_FORMAT_RGB_565) FAIL("the window's format is %d, not 565, once one reference is released", ANativeWindow_getFormat(b));
  Egl e = {EGL_NO_DISPLAY, NULL, EGL_NO_CONTEXT};
  const char *bad = egl_open(&e);
  if (bad) return bad;
  EGLint w = 0, h = 0;
  EGLSurface egl = eglCreateWindowSurface(e.display, e.config, b, NULL);
  if (egl == EGL_NO_SURFACE || !eglQuerySurface(e.display, egl, EGL_WIDTH, &w) || !eglQuerySurface(e.display, egl, EGL_HEIGHT, &h)) FAIL("no window surface: 0x%x", eglGetError());
  if (w != 40 || h != 30) FAIL("the surface is %dx%d, not 40x30", w, h);
  egl_close(&e, egl);
  w = ANativeWindow_getWidth(b), h = ANativeWindow_getHeight(b);
  if (w != width || h != height) FAIL("the window is %dx%d after eglDestroySurface, its own size is %dx%d", w, h, width, height);
  if (ANativeWindow_getFormat(b) != own) FAIL("the window's format is %d after eglDestroySurface, its own is %d", ANativeWindow_getFormat(b), own);
  ANativeWindow_release(b);
  return "ok";
}

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_EglFixture_sameWindow(JNIEnv *env, jobject self, jobject surface) {
  (void)self;
  return (*env)->NewStringUTF(env, same_window(env, surface));
}

// Two EGL surfaces on one window, as when the next one is made while the last one's frame is still being shown: the first
// one's end takes nothing from the second. A device refuses the second (EGL_BAD_ALLOC), which is as good.
static const char *two_surfaces(JNIEnv *env, jobject surface) {
  ANativeWindow *native = ANativeWindow_fromSurface(env, surface);
  if (!native) FAIL("ANativeWindow_fromSurface returned NULL");
  int own_width = ANativeWindow_getWidth(native), own_format = ANativeWindow_getFormat(native);
  Egl e = {EGL_NO_DISPLAY, NULL, EGL_NO_CONTEXT};
  const char *bad = egl_open(&e);
  if (bad) return bad;
  const char *r = "ok";
  EGLSurface first = eglCreateWindowSurface(e.display, e.config, native, NULL), second = eglCreateWindowSurface(e.display, e.config, native, NULL);
  EGLint error = eglGetError();
  if (first == EGL_NO_SURFACE || (second == EGL_NO_SURFACE && error != EGL_BAD_ALLOC)) {
    snprintf(err, sizeof err, "no window surface: 0x%x", error);
    r = err;
  }
  if (second != EGL_NO_SURFACE) {
    ANativeWindow_setBuffersGeometry(native, 40, 30, WINDOW_FORMAT_RGB_565);
    eglDestroySurface(e.display, first);
    int width = ANativeWindow_getWidth(native), format = ANativeWindow_getFormat(native);
    if (width != 40 || format != WINDOW_FORMAT_RGB_565) {
      snprintf(err, sizeof err, "the window is %d wide with format %d once the first surface is gone", width, format);
      r = err;
    }
  }
  egl_close(&e, second == EGL_NO_SURFACE ? first : second);
  int width = ANativeWindow_getWidth(native), format = ANativeWindow_getFormat(native);
  if (!strcmp(r, "ok") && (width != own_width || format != own_format)) {
    snprintf(err, sizeof err, "the window is %d wide with format %d once both are gone, not %d and %d", width, format, own_width, own_format);
    r = err;
  }
  ANativeWindow_release(native);
  return r;
}

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_EglFixture_twoSurfaces(JNIEnv *env, jobject self, jobject surface) {
  (void)self;
  return (*env)->NewStringUTF(env, two_surfaces(env, surface));
}

// Threads that each ask for one Surface's window, draw into it and let it go. One of them has its buffer at a time (the
// others' ANativeWindow_lock fails, as on a device), and nobody's window or pictures go while another holds it.
typedef struct {
  JavaVM *vm;
  jobject surface;
  ANativeWindow *native;
  atomic_int inside, posted;
  _Atomic(const char *) bad;
} Shared;

static void *share(void *arg) {
  Shared *s = arg;
  JNIEnv *env;
  if ((*s->vm)->AttachCurrentThread(s->vm, &env, NULL)) return NULL;
  for (int i = 0; i < 400 && !atomic_load(&s->bad); i++) {
    ANativeWindow *native = ANativeWindow_fromSurface(env, s->surface);
    ANativeWindow_Buffer buffer;
    if (!native || (s->native && native != s->native)) {
      atomic_store(&s->bad, "ANativeWindow_fromSurface gave another window");
    } else if (!ANativeWindow_lock(native, &buffer, NULL)) {
      if (atomic_fetch_add(&s->inside, 1)) atomic_store(&s->bad, "two threads had the window's buffer");
      for (int y = 0; y < buffer.height; y++) memset((uint8_t *)buffer.bits + (size_t)y * buffer.stride * 4, 255, (size_t)buffer.width * 4);
      atomic_fetch_sub(&s->inside, 1);
      if (ANativeWindow_unlockAndPost(native)) atomic_store(&s->bad, "ANativeWindow_unlockAndPost failed");
      atomic_fetch_add(&s->posted, 1);
    }
    if (native) ANativeWindow_release(native);
  }
  (*s->vm)->DetachCurrentThread(s->vm);
  return NULL;
}

// Once with a reference held all the time, and once with none, when a thread's may be the last while another asks.
static const char *shared(JNIEnv *env, jobject surface) {
  Shared s = {.surface = (*env)->NewGlobalRef(env, surface)};
  (*env)->GetJavaVM(env, &s.vm);
  ANativeWindow *native = ANativeWindow_fromSurface(env, surface);
  if (!native || ANativeWindow_setBuffersGeometry(native, 32, 24, WINDOW_FORMAT_RGBA_8888)) FAIL("no window");
  for (int held = 1; held >= 0; held--) {
    s.native = held ? native : NULL;
    if (!held) ANativeWindow_release(native);
    pthread_t threads[4];
    for (int i = 0; i < 4; i++) if (pthread_create(&threads[i], NULL, share, &s)) FAIL("no thread");
    for (int i = 0; i < 4; i++) pthread_join(threads[i], NULL);
  }
  (*env)->DeleteGlobalRef(env, s.surface);
  if (atomic_load(&s.bad)) return atomic_load(&s.bad);
  if (atomic_load(&s.posted) < 10) FAIL("only %d of 3200 frames were posted", atomic_load(&s.posted));
  return "ok";
}

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_EglFixture_shared(JNIEnv *env, jobject self, jobject surface) {
  (void)self;
  return (*env)->NewStringUTF(env, shared(env, surface));
}

// A surface that another thread destroys while its last frame is being shown, just after the window changed size: the
// swap that was under way succeeds and leaves no error behind. [frames] times, "ok N": N swaps were under way.
typedef struct {
  ANativeWindow *native;
  EGLDisplay display;
  _Atomic(EGLSurface) surface;
  atomic_int swapping, swapped;
  int frames, met;
  char error[256];
} Destroyed;

static void *swap_destroyed(void *arg) {
  Destroyed *d = arg;
  Egl e = {EGL_NO_DISPLAY, NULL, EGL_NO_CONTEXT};
  const char *bad = egl_open(&e);
  d->display = e.display;
  for (int i = 0; i < d->frames && !bad; i++) {
    ANativeWindow_setBuffersGeometry(d->native, 1024, 1024, 0);
    EGLSurface egl = eglCreateWindowSurface(e.display, e.config, d->native, NULL);
    if (egl == EGL_NO_SURFACE || !eglMakeCurrent(e.display, egl, egl, e.context)) {
      bad = "no window surface";
      break;
    }
    draw_quarters(1024, 1024, 1);
    glFinish();
    eglGetError();
    atomic_store(&d->surface, egl);
    atomic_store(&d->swapping, i + 1);
    EGLBoolean ok = eglSwapBuffers(e.display, egl);
    EGLint error = eglGetError();
    atomic_store(&d->swapped, i + 1);
    // One that began after eglDestroySurface has no surface to show, which is the caller's error.
    if (ok ? error != EGL_SUCCESS : error != EGL_BAD_SURFACE) {
      snprintf(d->error, sizeof d->error, "frame %d: eglSwapBuffers returned %d and left error 0x%x", i, ok, error);
      break;
    }
    draw_quarters(1024, 1024, 1);  // still current here: legal, and shown nowhere
    glFinish();
    while (atomic_load(&d->surface)) sched_yield();
    eglMakeCurrent(e.display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
  }
  if (bad) snprintf(d->error, sizeof d->error, "%s (error 0x%x)", bad, eglGetError());
  atomic_store(&d->swapping, -1);
  egl_close(&e, EGL_NO_SURFACE);
  return NULL;
}

static const char *destroyed_while_swapping(JNIEnv *env, jobject surface, int frames) {
  static char result[64];
  Destroyed d = {.frames = frames};
  d.native = ANativeWindow_fromSurface(env, surface);
  if (!d.native) FAIL("ANativeWindow_fromSurface returned NULL");
  pthread_t thread;
  if (pthread_create(&thread, NULL, swap_destroyed, &d)) FAIL("no thread");
  for (int i = 1; i <= frames; i++) {
    int at;
    while ((at = atomic_load(&d.swapping)) >= 0 && at < i) sched_yield();
    if (at < 0) break;
    nanosleep(&(struct timespec){0, (i % 8) * 100000}, NULL);  // somewhere in the swap
    ANativeWindow_setBuffersGeometry(d.native, 1100, 1100, 0);
    eglDestroySurface(d.display, atomic_load(&d.surface));
    if (atomic_load(&d.swapped) < i) d.met++;
    atomic_store(&d.surface, EGL_NO_SURFACE);
  }
  pthread_join(thread, NULL);
  ANativeWindow_release(d.native);
  if (d.error[0]) FAIL("%s", d.error);
  snprintf(result, sizeof result, "ok %d", d.met);
  return result;
}

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_EglFixture_destroyedWhileSwapping(JNIEnv *env, jobject self, jobject surface, jint frames) {
  (void)self;
  return (*env)->NewStringUTF(env, destroyed_while_swapping(env, surface, frames));
}

// A render thread, as an engine's: frames of draw_quarters with a white bar that moves a pixel a frame, one
// eglSwapBuffers each (which waits for the display), until stop. frames() says how many were shown.
typedef struct {
  ANativeWindow *native;
  pthread_t thread;
  atomic_int stop, frames, failed;
  float alpha;
  char error[256];
} Renderer;

static void *render(void *arg) {
  Renderer *r = arg;
  Egl e = {EGL_NO_DISPLAY, NULL, EGL_NO_CONTEXT, 0};
  EGLSurface egl = EGL_NO_SURFACE;
  const char *bad = egl_open(&e);
  if (!bad && (egl = eglCreateWindowSurface(e.display, e.config, r->native, NULL)) == EGL_NO_SURFACE) bad = "eglCreateWindowSurface failed";
  if (!bad && !eglMakeCurrent(e.display, egl, egl, e.context)) bad = "eglMakeCurrent failed";
  while (!bad && !atomic_load(&r->stop)) {
    // The size is read each frame: the surface follows its window, as a device's does at the next buffer.
    EGLint width = 0, height = 0;
    eglQuerySurface(e.display, egl, EGL_WIDTH, &width);
    eglQuerySurface(e.display, egl, EGL_HEIGHT, &height);
    draw_quarters(width, height, r->alpha);
    glEnable(GL_SCISSOR_TEST);
    glScissor(atomic_load(&r->frames) % (width > 8 ? width - 8 : 1), 0, 8, height / 8);
    glClearColor(1, 1, 1, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    glDisable(GL_SCISSOR_TEST);
    if (!eglSwapBuffers(e.display, egl)) bad = "eglSwapBuffers failed";
    else atomic_fetch_add(&r->frames, 1);
  }
  if (bad) {
    snprintf(r->error, sizeof r->error, "%s (error 0x%x)", bad, eglGetError());
    atomic_store(&r->failed, 1);
  }
  egl_close(&e, egl);
  return NULL;
}

JNIEXPORT jlong JNICALL Java_dev_apksim_composeapp_EglFixture_start(JNIEnv *env, jobject self, jobject surface, jfloat alpha) {
  (void)self;
  Renderer *r = calloc(1, sizeof *r);
  if (!r) return 0;
  r->alpha = alpha;
  r->native = ANativeWindow_fromSurface(env, surface);
  if (!r->native || pthread_create(&r->thread, NULL, render, r)) {
    if (r->native) ANativeWindow_release(r->native);
    free(r);
    return 0;
  }
  return (jlong)(intptr_t)r;
}

JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_EglFixture_frames(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  Renderer *r = (Renderer *)(intptr_t)handle;
  return !r ? -1 : atomic_load(&r->failed) ? -1 : atomic_load(&r->frames);
}

// The WINDOW_FORMAT_* its window has now: the EGL config's, RGBA_8888.
JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_EglFixture_format(JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  Renderer *r = (Renderer *)(intptr_t)handle;
  return r ? ANativeWindow_getFormat(r->native) : -1;
}

// Stops the thread and frees the renderer: "ok", or what its thread failed with.
JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_EglFixture_stop(JNIEnv *env, jobject self, jlong handle) {
  (void)self;
  Renderer *r = (Renderer *)(intptr_t)handle;
  if (!r) return (*env)->NewStringUTF(env, "no renderer");
  atomic_store(&r->stop, 1);
  pthread_join(r->thread, NULL);
  ANativeWindow_release(r->native);
  jstring result = (*env)->NewStringUTF(env, atomic_load(&r->failed) ? r->error : "ok");
  free(r);
  return result;
}
