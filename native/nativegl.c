// Native code's own EGL and windows on macOS: what a Flutter engine, a game or a video player's native code draws with.
// libEGL.so, and libGLESv2.so and libGLESv3.so in the contexts it makes, are ANGLE's (GLES on Metal), the library
// dev.apksim.gl already uses for Java's android.opengl: work/runtime/gles, or the Android SDK emulator's
// (dev.apksim.gl.Gl.libraryDir). libandroid's ANativeWindow_* needs no such library.
//
// - The GL functions, and the EGL ones that need nothing of apksim, are not here: an import of one is a missing_stub that
//   calls the library's function (gles_target in jnigraphics.c, with the ABI's differences and the lock, the same path
//   as a call in a context Java made). The library is loaded at the first EGL call (12 ms), not with a library that only
//   links it.
// - There is no window to present to (docs/internals/rendering.md): a window surface is a pbuffer of the window's size.
//   eglSwapBuffers reads it back and hands the frame to the view that shows the Surface (NativeWindows.post, then
//   VideoSurfaces), which draws it with the rest of the window, so `shot`, a recording and a stream see it. It then
//   waits for the display as a device's does (the instance's --max-fps), and follows the window's size.
// - An ANativeWindow is a reference-counted handle on a Java NativeWindows.Window. ANativeWindow_lock gives memory of
//   ours, and unlockAndPost posts it the same way.
// - Calls into the library hold gles_lock (but those that only read the thread's own state), calls into Java never do: a
//   Java thread may hold it for a collection to wait for. `lock` guards the two lists here, over neither.
// What is not done is listed in docs/internals/native.md "Native EGL".
#if defined(__APPLE__) && defined(__aarch64__)
#include <CommonCrypto/CommonDigest.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <objc/message.h>
#include <objc/runtime.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include "elfloader.h"

typedef void *EGLDisplay, *EGLConfig, *EGLSurface, *EGLContext;
typedef unsigned EGLBoolean;
typedef int EGLint;
enum {
  EGL_FALSE = 0, EGL_TRUE = 1, EGL_SUCCESS = 0x3000, EGL_NOT_INITIALIZED = 0x3001, EGL_BAD_ALLOC = 0x3003,
  EGL_BAD_NATIVE_WINDOW = 0x300B, EGL_BAD_SURFACE = 0x300D, EGL_ALPHA_SIZE = 0x3021, EGL_RED_SIZE = 0x3024,
  EGL_NATIVE_VISUAL_ID = 0x302E, EGL_NONE = 0x3038, EGL_HEIGHT = 0x3056, EGL_WIDTH = 0x3057, EGL_DRAW = 0x3059,
  EGL_READ = 0x305A, EGL_CONTEXT_PRIORITY_LEVEL_IMG = 0x3100, EGL_RECORDABLE_ANDROID = 0x3142,
  EGL_FRAMEBUFFER_TARGET_ANDROID = 0x3147, EGL_PLATFORM_ANGLE_ANGLE = 0x3202, EGL_PLATFORM_ANGLE_TYPE_ANGLE = 0x3203,
  EGL_PLATFORM_ANGLE_TYPE_METAL_ANGLE = 0x3489,
};
enum {
  GL_PACK_ROW_LENGTH = 0x0D02, GL_PACK_SKIP_ROWS = 0x0D03, GL_PACK_SKIP_PIXELS = 0x0D04, GL_PACK_ALIGNMENT = 0x0D05,
  GL_MAP_READ_BIT = 0x0001, GL_UNSIGNED_BYTE = 0x1401, GL_RGBA = 0x1908, GL_EXTENSIONS = 0x1F03, GL_VERSION = 0x1F02, GL_BGRA_EXT = 0x80E1,
  GL_STREAM_READ = 0x88E1, GL_PIXEL_PACK_BUFFER = 0x88EB, GL_PIXEL_PACK_BUFFER_BINDING = 0x88ED, GL_FRAMEBUFFER_BINDING = 0x8CA6, GL_READ_FRAMEBUFFER = 0x8CA8,
  GL_READ_FRAMEBUFFER_BINDING = 0x8CAA, GL_FRAMEBUFFER = 0x8D40,
};
// <android/native_window.h>
enum { WINDOW_FORMAT_RGBA_8888 = 1, WINDOW_FORMAT_RGBX_8888 = 2, WINDOW_FORMAT_RGB_565 = 4 };
typedef struct {
  int32_t width, height, stride, format;
  void *bits;
  uint32_t reserved[6];
} WindowBuffer;  // ANativeWindow_Buffer

// ---------------------------------------------------------------- Java (dev.apksim.NativeWindows)
static JavaVM *vm;
static jclass helper;
static jmethodID m_dir, m_sources, m_open, m_size, m_format, m_covers, m_post, m_close, m_bgra, m_surface, m_java_windows, m_display_ended, m_id;
static jmethodID m_frame_info, m_frame_pixels;  // optional: hardware buffers as external textures

void nativegl_init(void *jenv) {
  JNIEnv *env = jenv;
  if (helper) return;
  (*env)->GetJavaVM(env, &vm);
  jclass c = (*env)->FindClass(env, "dev/apksim/NativeWindows");
  if (!c) {
    (*env)->ExceptionClear(env);
    fprintf(stderr, "[apksim] no dev.apksim.NativeWindows: native EGL and ANativeWindow_* are missing imports\n");
    return;
  }
  m_dir = (*env)->GetStaticMethodID(env, c, "glesDir", "()Ljava/lang/String;");
  m_sources = !m_dir ? NULL : (*env)->GetStaticMethodID(env, c, "shaderSources", "()Ljava/lang/String;");
  m_open = !m_sources ? NULL : (*env)->GetStaticMethodID(env, c, "open", "(Landroid/view/Surface;)Ljava/lang/Object;");
  m_size = !m_open ? NULL : (*env)->GetStaticMethodID(env, c, "size", "(Ljava/lang/Object;)J");
  m_format = !m_size ? NULL : (*env)->GetStaticMethodID(env, c, "format", "(Ljava/lang/Object;)I");
  m_covers = !m_format ? NULL : (*env)->GetStaticMethodID(env, c, "covers", "(Ljava/lang/Object;)Z");
  m_post = !m_covers ? NULL : (*env)->GetStaticMethodID(env, c, "post", "(Ljava/lang/Object;Ljava/nio/ByteBuffer;II)J");
  m_close = !m_post ? NULL : (*env)->GetStaticMethodID(env, c, "close", "(Ljava/lang/Object;)V");
  m_bgra = !m_close ? NULL : (*env)->GetStaticMethodID(env, c, "bgra", "()Z");
  m_surface = !m_bgra ? NULL : (*env)->GetStaticMethodID(env, c, "surface", "(Ljava/lang/Object;)Landroid/view/Surface;");
  m_java_windows = !m_surface ? NULL : (*env)->GetStaticMethodID(env, c, "javaWindows", "(J)Ljava/lang/Object;");
  m_display_ended = !m_java_windows ? NULL : (*env)->GetStaticMethodID(env, c, "displayEnded", "(Ljava/lang/Object;)V");
  m_id = !m_display_ended ? NULL : (*env)->GetStaticMethodID(env, c, "id", "(Ljava/lang/Object;)J");
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionDescribe(env);
    return;
  }
  m_frame_info = (*env)->GetStaticMethodID(env, c, "frameInfo", "(Ljava/lang/Object;)[J");
  m_frame_pixels = !m_frame_info ? NULL : (*env)->GetStaticMethodID(env, c, "framePixels", "(Ljava/lang/Object;)Ljava/nio/ByteBuffer;");
  if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
  helper = (*env)->NewGlobalRef(env, c);
}

// A Java exception from a call of ours is reported and cleared: native code calling the NDK does not expect one.
static int threw(JNIEnv *env, const char *fn) {
  if (!(*env)->ExceptionCheck(env)) return 0;
  fprintf(stderr, "[apksim] %s: ", fn);
  (*env)->ExceptionDescribe(env);
  return 1;
}

// A JNI method of the app's may tidy up here with an exception pending, which is its caller's: no call of Java may be made
// with it, so it is held during ours and thrown again after.
static jthrowable hold(JNIEnv *env) {
  jthrowable app = env ? (*env)->ExceptionOccurred(env) : NULL;
  if (app) (*env)->ExceptionClear(env);
  return app;
}
static void let_go(JNIEnv *env, jthrowable app) {
  if (!app) return;
  (*env)->Throw(env, app);
  (*env)->DeleteLocalRef(env, app);
}

// A thread the JVM never saw (an engine's raster thread) is attached at its first call and detached when it ends.
static pthread_key_t attached_key;
static pthread_once_t attached_once = PTHREAD_ONCE_INIT;
static void detach_thread(void *unused) {
  (void)unused;
  (*vm)->DetachCurrentThread(vm);
}
static void make_key(void) { pthread_key_create(&attached_key, detach_thread); }

static JNIEnv *env_for_call(void) {
  JNIEnv *env = NULL;
  if (!vm || !helper) return NULL;
  if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) return env;
  pthread_once(&attached_once, make_key);
  if ((*vm)->AttachCurrentThreadAsDaemon(vm, (void **)&env, NULL) != JNI_OK) return NULL;
  pthread_setspecific(attached_key, (void *)1);
  return env;
}

// ---------------------------------------------------------------- the library
static char angle_dir[1024], source_dir[1024], problem[700];
static pthread_once_t dir_once = PTHREAD_ONCE_INIT;
#define GET_ONE "install the Android SDK's emulator, which has ANGLE, or set APKSIM_GLES_DIR to a folder with ANGLE's libEGL.dylib and libGLESv2.dylib"
static void find_dir(void) {
  JNIEnv *env = env_for_call();
  strlcpy(problem, "no GLES library was found: " GET_ONE, sizeof problem);
  if (!env) return;
  jthrowable app = hold(env);
  jstring dir = (*env)->CallStaticObjectMethodA(env, helper, m_dir, NULL);
  const char *chars = threw(env, "native EGL") || !dir ? NULL : (*env)->GetStringUTFChars(env, dir, NULL);
  if (chars) {
    strlcpy(angle_dir, chars, sizeof angle_dir);
    if (!chars[0]) strlcpy(problem, "--gles off turns native code's GLES off too", sizeof problem);
    (*env)->ReleaseStringUTFChars(env, dir, chars);
  }
  if (dir) (*env)->DeleteLocalRef(env, dir);
  jstring sources = (*env)->CallStaticObjectMethodA(env, helper, m_sources, NULL);
  chars = threw(env, "native EGL") || !sources ? NULL : (*env)->GetStringUTFChars(env, sources, NULL);
  if (chars) {
    strlcpy(source_dir, chars, sizeof source_dir);
    (*env)->ReleaseStringUTFChars(env, sources, chars);
  }
  if (sources) (*env)->DeleteLocalRef(env, sources);
  let_go(env, app);
}

// ---- Metal's shader cache, for ANGLE's sources ----
// Metal keeps what it compiled from source in a cache on disk, by the source's text. The emulator's ANGLE writes the
// same shader's Metal source with its declarations in another order at each launch (and numbers its padding members
// differently), so nothing was ever found there: a Flutter app's 260 shaders were compiled again at every launch,
// 1.5 s before its first frame. The first text seen of a shader is kept in `source_dir`, under a key that is the same
// for every order of its blocks, and handed to Metal instead of this launch's: the same program, and one Metal has.
static IMP metal_compile;  // Metal's newLibraryWithSource:options:error:

static int by_digest(const void *a, const void *b) { return memcmp(a, b, CC_SHA256_DIGEST_LENGTH); }

// One digest for every order of the text's blocks (what a blank line parts), whatever number a padding member has.
static int source_key(const char *text, size_t length, char hex[2 * CC_SHA256_DIGEST_LENGTH + 1]) {
  size_t blocks = 1;
  for (const char *p = text; (p = strstr(p, "\n\n")) != NULL; p += 2) blocks++;
  unsigned char (*digests)[CC_SHA256_DIGEST_LENGTH] = malloc(blocks * CC_SHA256_DIGEST_LENGTH);
  if (!digests) return 0;
  size_t n = 0;
  for (const char *p = text, *end = text + length; p <= end && n < blocks; n++) {
    const char *stop = strstr(p, "\n\n");
    if (!stop) stop = end;
    CC_SHA256_CTX c;
    CC_SHA256_Init(&c);
    const char *from = p;
    for (const char *q = p; q + 6 < stop; q++) {  // ANGLE_33_pad is hashed as ANGLE__pad
      if (memcmp(q, "ANGLE_", 6)) continue;
      const char *digits = q + 6, *after = digits;
      while (after < stop && *after >= '0' && *after <= '9') after++;
      if (after == digits || stop - after < 4 || memcmp(after, "_pad", 4)) continue;
      CC_SHA256_Update(&c, from, (CC_LONG)(digits - from));
      from = after;
      q = after;
    }
    CC_SHA256_Update(&c, from, (CC_LONG)(stop - from));
    CC_SHA256_Final(digests[n], &c);
    p = stop + 2;
  }
  qsort(digests, n, CC_SHA256_DIGEST_LENGTH, by_digest);
  unsigned char all[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(digests, (CC_LONG)(n * CC_SHA256_DIGEST_LENGTH), all);
  free(digests);
  for (int i = 0; i < CC_SHA256_DIGEST_LENGTH; i++) snprintf(hex + 2 * i, 3, "%02x", all[i]);
  return 1;
}

// The text kept under [path], or NULL: malloc'd, with a 0 after it.
static char *source_kept(const char *path, size_t *length) {
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return NULL;
  struct stat st;
  char *text = fstat(fd, &st) || st.st_size <= 0 || st.st_size > (16 << 20) ? NULL : malloc((size_t)st.st_size + 1);
  if (text && read(fd, text, (size_t)st.st_size) != st.st_size) {
    free(text);
    text = NULL;
  }
  close(fd);
  if (!text) return NULL;
  text[st.st_size] = 0;
  *length = (size_t)st.st_size;
  return text;
}

static void source_keep(const char *path, const char *text, size_t length) {
  char temporary[1200];
  snprintf(temporary, sizeof temporary, "%s.%d.%p", path, (int)getpid(), (void *)pthread_self());
  int fd = open(temporary, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
  if (fd < 0) return;
  int written = write(fd, text, length) == (ssize_t)length;
  close(fd);
  if (!written || rename(temporary, path)) unlink(temporary);  // renamed, so a reader has all of it or none
}

static id metal_compile_kept(id device, SEL selector, id source, id options, id *error) {
  typedef id (*Compile)(id, SEL, id, id, id *);
  const char *text = source && source_dir[0] ? ((const char *(*)(id, SEL))objc_msgSend)(source, sel_registerName("UTF8String")) : NULL;
  char key[2 * CC_SHA256_DIGEST_LENGTH + 1], path[1200];
  size_t length = text ? strlen(text) : 0;
  if (!text || !strstr(text, "ANGLE_") || !source_key(text, length, key)) return ((Compile)metal_compile)(device, selector, source, options, error);
  snprintf(path, sizeof path, "%s/%s.metal", source_dir, key);
  size_t kept_length = 0;
  char *kept = source_kept(path, &kept_length), kept_key[sizeof key];
  if (kept && (!source_key(kept, kept_length, kept_key) || strcmp(key, kept_key))) {  // not what was written there
    free(kept);
    kept = NULL;
  }
  if (!kept) source_keep(path, text, length);
  id library = nil;
  if (kept && (kept_length != length || memcmp(kept, text, length))) {
    id string = ((id (*)(id, SEL))objc_msgSend)((id)objc_getClass("NSString"), sel_registerName("alloc"));
    string = ((id (*)(id, SEL, const char *))objc_msgSend)(string, sel_registerName("initWithUTF8String:"), kept);
    if (string) {
      id failed = nil;
      library = ((Compile)metal_compile)(device, selector, string, options, &failed);
      ((void (*)(id, SEL))objc_msgSend)(string, sel_registerName("release"));
    }
  }
  free(kept);
  // This launch's own text for a kept one Metal refuses: its error, if any, is the app's then.
  return library ? library : ((Compile)metal_compile)(device, selector, source, options, error);
}

// Once ANGLE, and so Metal, is loaded. A folder with more than 4096 texts is emptied: an app has a few hundred.
static void metal_sources_install(void) {
  if (!source_dir[0]) return;
  char parent[1024];
  strlcpy(parent, source_dir, sizeof parent);
  char *slash = strrchr(parent, '/');
  if (slash) *slash = 0;
  if (access(parent, W_OK) || (mkdir(source_dir, 0755) && errno != EEXIST)) {  // a sandbox that keeps the caches out
    source_dir[0] = 0;
    return;
  }
  DIR *d = opendir(source_dir);
  if (d) {
    int count = 0;
    while (readdir(d)) count++;
    if (count > 4096) {
      rewinddir(d);
      for (struct dirent *e; (e = readdir(d)) != NULL;) {
        char path[1300];
        snprintf(path, sizeof path, "%s/%s", source_dir, e->d_name);
        if (e->d_name[0] != '.') unlink(path);
      }
    }
    closedir(d);
  }
  id (*create)(void) = dlsym(RTLD_DEFAULT, "MTLCreateSystemDefaultDevice");
  id device = create ? create() : nil;
  Method m = device ? class_getInstanceMethod(object_getClass(device), sel_registerName("newLibraryWithSource:options:error:")) : NULL;
  if (m) metal_compile = method_setImplementation(m, (IMP)metal_compile_kept);
  if (device) ((void (*)(id, SEL))objc_msgSend)(device, sel_registerName("release"));
}

// Asked at the load of a library that imports GL or EGL, before anything is loaded.
int nativegl_available(void) {
  if (!helper) return 0;
  pthread_once(&dir_once, find_dir);
  return angle_dir[0] != 0;
}
const char *nativegl_problem(void) { return problem; }

static _Atomic int loaded;  // 1 once `real` is filled
static struct {
  EGLDisplay (*GetPlatformDisplayEXT)(int, void *, const EGLint *);
  EGLDisplay (*GetDisplay)(void *);
  EGLBoolean (*Initialize)(EGLDisplay, EGLint *, EGLint *);
  EGLBoolean (*Terminate)(EGLDisplay);
  EGLBoolean (*ChooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *);
  EGLBoolean (*GetConfigAttrib)(EGLDisplay, EGLConfig, EGLint, EGLint *);
  EGLSurface (*CreatePbufferSurface)(EGLDisplay, EGLConfig, const EGLint *);
  EGLBoolean (*DestroySurface)(EGLDisplay, EGLSurface);
  EGLBoolean (*QuerySurface)(EGLDisplay, EGLSurface, EGLint, EGLint *);
  EGLBoolean (*SurfaceAttrib)(EGLDisplay, EGLSurface, EGLint, EGLint);
  EGLBoolean (*MakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
  EGLBoolean (*ReleaseThread)(void);
  EGLSurface (*GetCurrentSurface)(EGLint);
  EGLContext (*GetCurrentContext)(void);
  EGLBoolean (*SwapBuffers)(EGLDisplay, EGLSurface);
  EGLint (*GetError)(void);
  void *(*GetProcAddress)(const char *);
  EGLContext (*CreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
  EGLBoolean (*CopyBuffers)(EGLDisplay, EGLSurface, void *);
  EGLBoolean (*BindTexImage)(EGLDisplay, EGLSurface, EGLint);
  EGLBoolean (*ReleaseTexImage)(EGLDisplay, EGLSurface, EGLint);
  const unsigned char *(*glGetString)(unsigned);
  void (*glGetIntegerv)(unsigned, int *);
  void (*glBindFramebuffer)(unsigned, unsigned);
  void (*glBindBuffer)(unsigned, unsigned);
  void (*glPixelStorei)(unsigned, int);
  void (*glReadPixels)(int, int, int, int, unsigned, unsigned, void *);
  void (*glGenBuffers)(int, unsigned *);
  void (*glDeleteBuffers)(int, const unsigned *);
  void (*glBufferData)(unsigned, long, const void *, unsigned);
  void *(*glMapBufferRange)(unsigned, long, long, unsigned);
  unsigned char (*glUnmapBuffer)(unsigned);
} real;

static pthread_once_t load_once = PTHREAD_ONCE_INIT;
static void load_library(void) {
  if (!nativegl_available()) return;
  char path[1100];
  snprintf(path, sizeof path, "%s/libEGL.dylib", angle_dir);
  void *egl = dlopen(path, RTLD_NOW | RTLD_LOCAL);
  snprintf(path, sizeof path, "%s/libGLESv2.dylib", angle_dir);
  void *gles = egl ? dlopen(path, RTLD_NOW | RTLD_LOCAL) : NULL;
  const char *why = gles ? NULL : dlerror();
#define EGL(name) real.name = dlsym(egl, "egl" #name)
#define GL(name) real.name = dlsym(gles, #name)
  if (gles) {
    EGL(GetPlatformDisplayEXT); EGL(GetDisplay); EGL(Initialize); EGL(Terminate); EGL(ChooseConfig); EGL(GetConfigAttrib); EGL(CreatePbufferSurface);
    EGL(DestroySurface); EGL(QuerySurface); EGL(SurfaceAttrib); EGL(MakeCurrent); EGL(ReleaseThread);
    EGL(GetCurrentSurface); EGL(GetCurrentContext); EGL(SwapBuffers); EGL(GetError); EGL(GetProcAddress);
    EGL(CreateContext); EGL(CopyBuffers); EGL(BindTexImage); EGL(ReleaseTexImage);
    GL(glGetString); GL(glGetIntegerv); GL(glBindFramebuffer); GL(glBindBuffer); GL(glPixelStorei); GL(glReadPixels);
    GL(glGenBuffers); GL(glDeleteBuffers); GL(glBufferData); GL(glMapBufferRange); GL(glUnmapBuffer);
    void **all = (void **)&real;
    for (size_t i = 1; i < sizeof real / sizeof(void *); i++) {  // all but eglGetPlatformDisplayEXT, an extension
      if (!all[i]) why = "it lacks a function this needs";
    }
  }
#undef EGL
#undef GL
  if (why) {
    snprintf(problem, sizeof problem, "the GLES library in %s cannot be loaded (%.300s): " GET_ONE, angle_dir, why);
    fprintf(stderr, "[apksim] native EGL: %s\n", problem);
    return;
  }
  fprintf(stderr, "[apksim] native EGL: %s\n", angle_dir);
  metal_sources_install();
  gles_library(real.GetProcAddress);
  atomic_store(&loaded, 1);
}

int nativegl_load(void) {
  if (!helper) return 0;
  pthread_once(&load_once, load_library);
  return atomic_load(&loaded);
}

int nativegl_current(void) { return atomic_load(&loaded) && real.GetCurrentContext(); }

// The names the NDK has that ANGLE does not (its eglGetProcAddress gives NULL for them; the emulator 37.1.11's): an import
// of one is a missing one. scripts/so-imports.py reads this list: native code gets every other GL and EGL name.
static const char *const lacking[] = {
    "eglCreateStreamFromFileDescriptorKHR", "eglCreateStreamProducerSurfaceKHR", "eglGetStreamFileDescriptorKHR",
    "eglGetSystemTimeFrequencyNV", "eglGetSystemTimeNV", "eglQueryStreamTimeKHR", "glAlphaFuncxOES",
    "glBeginPerfMonitorAMD", "glBlendEquationOES", "glBlendEquationSeparateOES", "glBlendFuncSeparateOES",
    "glClearColorxOES", "glClearDepthfOES", "glClearDepthxOES", "glClipPlanefIMG", "glClipPlanefOES",
    "glClipPlanexIMG", "glClipPlanexOES", "glColor4xOES", "glColorPointerBounds", "glCoverageMaskNV",
    "glCoverageOperationNV", "glDeletePerfMonitorsAMD", "glDepthRangefOES", "glDepthRangexOES",
    "glDisableDriverControlQCOM", "glEnableDriverControlQCOM", "glEndPerfMonitorAMD", "glEndTilingQCOM",
    "glExtGetBufferPointervQCOM", "glExtGetBuffersQCOM", "glExtGetFramebuffersQCOM",
    "glExtGetProgramBinarySourceQCOM", "glExtGetProgramsQCOM", "glExtGetRenderbuffersQCOM", "glExtGetShadersQCOM",
    "glExtGetTexLevelParameterivQCOM", "glExtGetTexSubImageQCOM", "glExtGetTexturesQCOM", "glExtIsProgramBinaryQCOM",
    "glExtTexObjectStateOverrideiQCOM", "glFogxOES", "glFogxvOES", "glFramebufferTexture2DMultisampleIMG",
    "glFramebufferTextureMultisampleMultiviewOVR", "glFrustumfOES", "glFrustumxOES", "glGenPerfMonitorsAMD",
    "glGetClipPlanefOES", "glGetClipPlanexOES", "glGetDriverControlStringQCOM", "glGetDriverControlsQCOM",
    "glGetFixedvOES", "glGetLightxvOES", "glGetMaterialxvOES", "glGetPerfMonitorCounterDataAMD",
    "glGetPerfMonitorCounterInfoAMD", "glGetPerfMonitorCounterStringAMD", "glGetPerfMonitorCountersAMD",
    "glGetPerfMonitorGroupStringAMD", "glGetPerfMonitorGroupsAMD", "glGetTexEnvxvOES", "glGetTexParameterxvOES",
    "glLightModelxOES", "glLightModelxvOES", "glLightxOES", "glLightxvOES", "glLineWidthxOES", "glLoadMatrixxOES",
    "glMaterialxOES", "glMaterialxvOES", "glMatrixIndexPointerOESBounds", "glMultMatrixxOES", "glMultiDrawArraysEXT",
    "glMultiDrawElementsEXT", "glMultiTexCoord4xOES", "glNormal3xOES", "glNormalPointerBounds", "glOrthofOES",
    "glOrthoxOES", "glPointParameterxOES", "glPointParameterxvOES", "glPointSizePointerOESBounds", "glPointSizexOES",
    "glPolygonOffsetxOES", "glRenderbufferStorageMultisampleIMG", "glRotatexOES", "glSampleCoveragexOES",
    "glScalexOES", "glSelectPerfMonitorCountersAMD", "glStartTilingQCOM", "glTexCoordPointerBounds", "glTexEnvxOES",
    "glTexEnvxvOES", "glTexParameterxOES", "glTexParameterxvOES", "glTranslatexOES", "glVertexPointerBounds",
    "glWeightPointerOESBounds",
};

int nativegl_binds(const char *name) {
  if (!is_gl(name) && !is_egl(name)) return 0;
  for (size_t i = 0; i < sizeof lacking / sizeof lacking[0]; i++) {
    if (!strcmp(name, lacking[i])) return 0;
  }
  return nativegl_available();
}

// [call] with the library's lock.
#define LOCKED(call) ({ gles_lock(); __typeof__(call) result_ = (call); gles_unlock(); result_; })

// ---------------------------------------------------------------- windows
typedef struct Window {
  struct Window *next;
  int refs;      // under `lock`: a window whose last one is gone is no longer in the list
  jobject java;  // global reference to the NativeWindows.Window
  jlong id;      // its number (NativeWindows.id): two references to one Window have the same
  // Under `lock` too, as several threads may each have a reference:
  int format;  // WINDOW_FORMAT_* as setBuffersGeometry or an EGL surface set it, 0: as the Surface's view has it now
  int fixed_w, fixed_h;  // setBuffersGeometry's size, 0: the window's own
  int surfaces;          // the EGL surfaces on it that have not ended
  // ANativeWindow_lock's buffer, in the app's byte order, and what is posted of it (the Bitmap's order).
  uint8_t *bits, *posted;
  int bits_w, bits_h, bits_format;
  enum { W_FREE, W_LOCKED, W_BUSY } state;  // under `lock`: of the buffer; W_BUSY while ANativeWindow_lock or unlockAndPost runs
  jobject posted_buffer;  // global reference to a direct ByteBuffer over `posted`
} Window;  // ANativeWindow

typedef struct WinSurface {
  struct WinSurface *next;
  int refs;  // under `lock`: one while it is in the list, one for each call that uses it
  EGLDisplay display;
  EGLConfig config;
  EGLSurface pbuffer;  // NULL once the display has ended, and the pbuffer with it
  Window *window;  // a reference of ours
  int w, h;
  uint8_t *pixels;  // the frame read back, top row first
  jobject buffer;   // global reference to a direct ByteBuffer over `pixels`
  int buffer_w, buffer_h;
  EGLContext checked;  // the context `es3` and `bgra_read` were read for
  int es3, bgra_read;
  EGLContext pack_context;  // the context `pack` is a buffer of: a frame is read through it (read_frame)
  unsigned pack;
  size_t pack_size;
  int pack_failed;
  int interval;  // eglSwapInterval: 0 does not wait for the display
  uint64_t pace_ns, last_swap;
} WinSurface;

static Window *windows;
static WinSurface *surfaces;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static int bitmap_bgra = -1;  // whether a Bitmap's bytes run B, G, R, A here (NativeWindows.bgra)

static Window *window_find(void *p) {
  pthread_mutex_lock(&lock);
  Window *w = windows;
  while (w && w != p) w = w->next;
  pthread_mutex_unlock(&lock);
  return w;
}

// The window surface [s] is, for this call to use until surface_done, or NULL: the library's own surface, or none.
static WinSurface *surface_use(EGLSurface s) {
  if (!s) return NULL;
  pthread_mutex_lock(&lock);
  WinSurface *ws = surfaces;
  while (ws && ws != s) ws = ws->next;
  if (ws) ws->refs++;
  pthread_mutex_unlock(&lock);
  return ws;
}

// The library's surface for one of the app's: a window surface's pbuffer.
static EGLSurface inner(EGLSurface s) {
  pthread_mutex_lock(&lock);
  WinSurface *ws = s ? surfaces : NULL;
  while (ws && ws != s) ws = ws->next;
  EGLSurface r = ws ? ws->pbuffer : s;
  pthread_mutex_unlock(&lock);
  return r;
}

static int bgra(JNIEnv *env) {
  if (bitmap_bgra < 0) {
    int b = (*env)->CallStaticBooleanMethodA(env, helper, m_bgra, NULL) ? 1 : 0;
    if (!threw(env, "native EGL")) bitmap_bgra = b;
  }
  return bitmap_bgra == 1;
}

// The window's size as its view has it now, or setBuffersGeometry's.
static void window_size(Window *w, int *width, int *height) {
  *width = *height = 0;
  JNIEnv *env = env_for_call();
  if (env) {
    jthrowable app = hold(env);
    jvalue a[1] = {{.l = w->java}};
    jlong size = (*env)->CallStaticLongMethodA(env, helper, m_size, a);
    if (!threw(env, "ANativeWindow")) {
      *width = (int)(size >> 32);
      *height = (int)(size & 0xffffffff);
    }
    let_go(env, app);
  }
  pthread_mutex_lock(&lock);
  if (w->fixed_w > 0 && w->fixed_h > 0) {
    *width = w->fixed_w;
    *height = w->fixed_h;
  }
  pthread_mutex_unlock(&lock);
}

// The format of the window's next buffer.
static int window_format(Window *w) {
  pthread_mutex_lock(&lock);
  int set = w->format;
  pthread_mutex_unlock(&lock);
  JNIEnv *env = set ? NULL : env_for_call();
  if (!env) return set ? set : WINDOW_FORMAT_RGBA_8888;
  jthrowable app = hold(env);
  jvalue a[1] = {{.l = w->java}};
  int format = (*env)->CallStaticIntMethodA(env, helper, m_format, a);
  if (threw(env, "ANativeWindow")) format = WINDOW_FORMAT_RGBA_8888;
  let_go(env, app);
  return format;
}

// Whether the view that shows the window ignores its pixels' alpha.
static int covers(JNIEnv *env, Window *w) {
  jvalue a[1] = {{.l = w->java}};
  int r = (*env)->CallStaticBooleanMethodA(env, helper, m_covers, a);
  return !threw(env, "native window") && r;
}

// Hands [w] x [h] pixels in a Bitmap's byte order to the view; the display's frame time in ns, 0 when nothing waits
// for one (a test run, a Surface no view shows).
static uint64_t post(JNIEnv *env, Window *w, jobject buffer, int width, int height) {
  jvalue a[4] = {{.l = w->java}, {.l = buffer}, {.i = width}, {.i = height}};
  jlong pace = (*env)->CallStaticLongMethodA(env, helper, m_post, a);
  return threw(env, "ANativeWindow") || pace < 0 ? 0 : (uint64_t)pace;
}

// One Surface is one window for as long as a reference to it is held, as on a device, where the pointer is the Surface's
// own: engines compare it, and a size or format set through one reference is the other's. NativeWindows.open gives the
// same Window for it, which has a number to compare: IsSameObject under `lock` would wait for a collection.
static Window *w_from_surface(JNIEnv *env, jobject surface) {
  if (!env || !surface || !helper) return NULL;
  jthrowable app = hold(env);
  jvalue a[1] = {{.l = surface}};
  jobject java = (*env)->CallStaticObjectMethodA(env, helper, m_open, a);
  if (threw(env, "ANativeWindow_fromSurface")) java = NULL;
  Window *w = java ? calloc(1, sizeof *w) : NULL, *same = NULL;
  a[0].l = java;
  if (w) {
    w->java = (*env)->NewGlobalRef(env, java);
    w->id = (*env)->CallStaticLongMethodA(env, helper, m_id, a);
    w->refs = 1;
    threw(env, "ANativeWindow_fromSurface");
    pthread_mutex_lock(&lock);
    for (same = windows; same && same->id != w->id;) same = same->next;
    if (same) {
      same->refs++;
    } else {
      w->next = windows;
      windows = w;
    }
    pthread_mutex_unlock(&lock);
  }
  if (java && (same || !w)) {  // `open` counted this call: `same` has its own
    (*env)->CallStaticVoidMethodA(env, helper, m_close, a);
    threw(env, "ANativeWindow_fromSurface");
  }
  if (same) {
    (*env)->DeleteGlobalRef(env, w->java);
    free(w);
    w = same;
  }
  if (java) (*env)->DeleteLocalRef(env, java);
  let_go(env, app);
  return w;
}

// Another reference to the window [p] is, or NULL when it is none.
static Window *window_use(void *p) {
  pthread_mutex_lock(&lock);
  Window *w = windows;
  while (w && w != p) w = w->next;
  if (w) w->refs++;
  pthread_mutex_unlock(&lock);
  return w;
}

static void w_acquire(Window *w) { window_use(w); }

static void w_release(Window *w) {
  pthread_mutex_lock(&lock);
  Window **l = &windows;
  while (*l && *l != w) l = &(*l)->next;
  int last = *l && !--w->refs;
  if (last) *l = w->next;
  pthread_mutex_unlock(&lock);
  if (!last) return;
  JNIEnv *env = env_for_call();
  if (env) {
    jthrowable app = hold(env);
    jvalue a[1] = {{.l = w->java}};
    (*env)->CallStaticVoidMethodA(env, helper, m_close, a);
    threw(env, "ANativeWindow_release");
    if (w->posted_buffer) (*env)->DeleteGlobalRef(env, w->posted_buffer);
    (*env)->DeleteGlobalRef(env, w->java);
    let_go(env, app);
  }
  free(w->bits);
  free(w->posted);
  free(w);
}

static int32_t w_width(Window *w) {
  int width, height;
  if (!window_find(w)) return -EINVAL;
  window_size(w, &width, &height);
  return width;
}

static int32_t w_height(Window *w) {
  int width, height;
  if (!window_find(w)) return -EINVAL;
  window_size(w, &width, &height);
  return height;
}

static int32_t w_format(Window *w) { return window_find(w) ? window_format(w) : -EINVAL; }

static int32_t w_set_geometry(Window *w, int32_t width, int32_t height, int32_t format) {
  if (!window_find(w) || width < 0 || height < 0) return -EINVAL;
  pthread_mutex_lock(&lock);
  // Both or neither, as libnativewindow: a size of 0 is the window's own again.
  w->fixed_w = width && height ? width : 0;
  w->fixed_h = width && height ? height : 0;
  // 0 is the Surface's own again.
  if (!format || format == WINDOW_FORMAT_RGBA_8888 || format == WINDOW_FORMAT_RGBX_8888 || format == WINDOW_FORMAT_RGB_565) w->format = format;
  pthread_mutex_unlock(&lock);
  return 0;
}

// The window's buffer goes from one state to another, if it is in the first: one thread at a time has it.
static int w_turn(Window *w, int from, int to) {
  pthread_mutex_lock(&lock);
  int was = w->state;
  if (was == from) w->state = to;
  pthread_mutex_unlock(&lock);
  return was == from;
}

static int32_t w_take(Window *w, WindowBuffer *out, void *dirty) {
  int width, height;
  window_size(w, &width, &height);
  if (width <= 0 || height <= 0 || width > 16384 || height > 16384) return -EINVAL;
  int format = window_format(w), bpp = format == WINDOW_FORMAT_RGB_565 ? 2 : 4;
  if (!w->bits || w->bits_w != width || w->bits_h != height || w->bits_format != format) {
    // A new size or format starts from black: a device's first buffer of a size has nothing of the last frame either.
    uint8_t *bits = calloc((size_t)width * height, bpp);
    uint8_t *posted = malloc((size_t)width * height * 4);
    if (!bits || !posted) {
      free(bits);
      free(posted);
      return -ENOMEM;
    }
    JNIEnv *env = env_for_call();
    if (env && w->posted_buffer) (*env)->DeleteGlobalRef(env, w->posted_buffer);
    w->posted_buffer = NULL;
    free(w->bits);
    free(w->posted);
    w->bits = bits;
    w->posted = posted;
    w->bits_w = width;
    w->bits_h = height;
    w->bits_format = format;
  }
  out->width = width;
  out->height = height;
  out->stride = width;
  out->format = format;
  out->bits = w->bits;
  if (dirty) {  // ARect: the whole buffer is redrawn
    int32_t *r = dirty;
    r[0] = r[1] = 0;
    r[2] = width;
    r[3] = height;
  }
  return 0;
}

static int32_t w_lock(Window *w, WindowBuffer *out, void *dirty) {
  if (!window_find(w) || !out || !w_turn(w, W_FREE, W_BUSY)) return -EINVAL;
  int32_t r = w_take(w, out, dirty);
  w_turn(w, W_BUSY, r ? W_FREE : W_LOCKED);
  return r;
}

static int32_t w_post(JNIEnv *env, Window *w) {
  size_t n = (size_t)w->bits_w * w->bits_h;
  int swap = bgra(env);
  if (w->bits_format == WINDOW_FORMAT_RGB_565) {
    const uint16_t *s = (const uint16_t *)w->bits;
    for (size_t i = 0; i < n; i++) {
      unsigned r = s[i] >> 11, g = (s[i] >> 5) & 63, b = s[i] & 31;
      r = r << 3 | r >> 2;
      g = g << 2 | g >> 4;
      b = b << 3 | b >> 2;
      uint8_t *d = w->posted + i * 4;
      d[0] = swap ? b : r;
      d[1] = g;
      d[2] = swap ? r : b;
      d[3] = 255;
    }
  } else if (swap) {
    const uint32_t *s = (const uint32_t *)w->bits;
    uint32_t *d = (uint32_t *)w->posted;
    for (size_t i = 0; i < n; i++) d[i] = (s[i] & 0xff00ff00u) | ((s[i] >> 16) & 0xff) | ((s[i] & 0xff) << 16);
  } else {
    memcpy(w->posted, w->bits, n * 4);
  }
  if (w->bits_format == WINDOW_FORMAT_RGBX_8888 || covers(env, w)) {  // X means nothing, and players leave it 0
    for (size_t i = 0; i < n; i++) w->posted[i * 4 + 3] = 255;
  }
  if (!w->posted_buffer) {
    jobject local = (*env)->NewDirectByteBuffer(env, w->posted, (jlong)(n * 4));
    if (local) w->posted_buffer = (*env)->NewGlobalRef(env, local);
    if (local) (*env)->DeleteLocalRef(env, local);
    if (threw(env, "ANativeWindow_unlockAndPost") || !w->posted_buffer) return -ENOMEM;
  }
  post(env, w, w->posted_buffer, w->bits_w, w->bits_h);
  return 0;
}

static int32_t w_unlock_and_post(Window *w) {
  if (!window_find(w) || !w_turn(w, W_LOCKED, W_BUSY)) return -EINVAL;
  JNIEnv *env = env_for_call();
  jthrowable app = hold(env);
  int32_t r = env ? w_post(env, w) : -EINVAL;
  let_go(env, app);
  w_turn(w, W_BUSY, W_FREE);
  return r;
}

static jobject w_to_surface(JNIEnv *env, Window *w) {
  if (!env || !window_find(w)) return NULL;
  jthrowable app = hold(env);
  jvalue a[1] = {{.l = w->java}};
  jobject surface = (*env)->CallStaticObjectMethodA(env, helper, m_surface, a);
  if (threw(env, "ANativeWindow_toSurface")) surface = NULL;
  let_go(env, app);
  return surface;
}

static int32_t w_ok(void) { return 0; }
static int32_t w_data_space(Window *w) { return window_find(w) ? 0 /* ADATASPACE_UNKNOWN */ : -EINVAL; }
static void w_nothing(void) {}

// ---------------------------------------------------------------- EGL
// An error of ours, for the eglGetError after a call that failed here and not in the library.
static __thread EGLint pending;
static EGLBoolean fail(EGLint error) {
  pending = error;
  return EGL_FALSE;
}

// What each EGL call here starts with: the library is there, and an error of ours that nobody asked about is over.
static int ready(void) {
  pending = 0;
  return nativegl_load() || fail(EGL_NOT_INITIALIZED);
}

static EGLint e_get_error(void) {
  if (pending) {
    EGLint e = pending;
    pending = 0;
    return e;
  }
  return nativegl_load() ? real.GetError() : EGL_NOT_INITIALIZED;
}

// Android has one display. The library's default one on a Mac is desktop OpenGL (rendering.md "GLES"): its Metal one.
static EGLDisplay e_get_display(void *native) {
  if (native || !nativegl_load()) return NULL;
  if (real.GetPlatformDisplayEXT) {
    static const EGLint metal[] = {EGL_PLATFORM_ANGLE_TYPE_ANGLE, EGL_PLATFORM_ANGLE_TYPE_METAL_ANGLE, EGL_NONE};
    EGLDisplay d = LOCKED(real.GetPlatformDisplayEXT(EGL_PLATFORM_ANGLE_ANGLE, NULL, metal));
    if (d) return d;
  }
  return LOCKED(real.GetDisplay(NULL));
}

static EGLDisplay e_get_platform_display(unsigned platform, void *native, const void *attributes) {
  (void)platform;
  (void)attributes;
  return e_get_display(native);
}

static EGLBoolean e_initialize(EGLDisplay display, EGLint *major, EGLint *minor) {
  return ready() ? gles_initialize((void *)real.Initialize, display, major, minor) : EGL_FALSE;
}

// Java's windows on its views (EglWindow) go with the display when this was its last user.
static EGLBoolean e_terminate(EGLDisplay display) {
  if (!ready()) return EGL_FALSE;
  JNIEnv *env = env_for_call();
  jthrowable app = hold(env);
  jvalue a[1] = {{.j = (jlong)(uintptr_t)display}};
  jobject java = env ? (*env)->CallStaticObjectMethodA(env, helper, m_java_windows, a) : NULL;
  if (env && threw(env, "eglTerminate")) java = NULL;
  int ended = 0;
  EGLBoolean r = gles_terminate((void *)real.Terminate, display, &ended);
  if (java) {
    a[0].l = java;
    if (ended) (*env)->CallStaticVoidMethodA(env, helper, m_display_ended, a);
    threw(env, "eglTerminate");
    (*env)->DeleteLocalRef(env, java);
  }
  let_go(env, app);
  return r;
}

// Attributes without those [drop] names, in [out] (room for [n] ints).
static const EGLint *without(const EGLint *in, const EGLint *drop, EGLint *out, size_t n) {
  if (!in) return NULL;
  size_t o = 0;
  for (size_t i = 0; in[i] != EGL_NONE && o + 3 <= n; i += 2) {
    int dropped = 0;
    for (const EGLint *d = drop; *d != EGL_NONE; d++) dropped |= in[i] == *d;
    if (!dropped) {
      out[o++] = in[i];
      out[o++] = in[i + 1];
    }
  }
  out[o] = EGL_NONE;
  return out;
}

// A window surface is a pbuffer, and the library's configs draw into both. Android's own attributes are not the
// library's to match: every config here can be recorded and is a framebuffer target.
static EGLBoolean e_choose_config(EGLDisplay display, const EGLint *attributes, EGLConfig *configs, EGLint size, EGLint *count) {
  if (!ready()) return EGL_FALSE;
  static const EGLint android[] = {EGL_RECORDABLE_ANDROID, EGL_FRAMEBUFFER_TARGET_ANDROID, EGL_NONE};
  EGLint copy[129];
  return LOCKED(real.ChooseConfig(display, without(attributes, android, copy, 129), configs, size, count));
}

// The window format of the config's buffers.
static EGLBoolean config_format(EGLDisplay display, EGLConfig config, int *format) {
  EGLint red = 0, alpha = 0;
  if (!LOCKED(real.GetConfigAttrib(display, config, EGL_RED_SIZE, &red) && real.GetConfigAttrib(display, config, EGL_ALPHA_SIZE, &alpha))) return EGL_FALSE;
  *format = red == 5 ? WINDOW_FORMAT_RGB_565 : alpha ? WINDOW_FORMAT_RGBA_8888 : WINDOW_FORMAT_RGBX_8888;
  return EGL_TRUE;
}

static EGLBoolean e_get_config_attrib(EGLDisplay display, EGLConfig config, EGLint attribute, EGLint *value) {
  if (!ready()) return EGL_FALSE;
  if (attribute == EGL_RECORDABLE_ANDROID || attribute == EGL_FRAMEBUFFER_TARGET_ANDROID) {
    EGLint red;
    if (!LOCKED(real.GetConfigAttrib(display, config, EGL_RED_SIZE, &red))) return EGL_FALSE;
    if (value) *value = 1;
    return EGL_TRUE;
  }
  if (attribute == EGL_NATIVE_VISUAL_ID) {
    // Apps hand it to ANativeWindow_setBuffersGeometry.
    int format;
    if (!config_format(display, config, &format)) return EGL_FALSE;
    if (value) *value = format;
    return EGL_TRUE;
  }
  return LOCKED(real.GetConfigAttrib(display, config, attribute, value));
}

static EGLContext e_create_context(EGLDisplay display, EGLConfig config, EGLContext share, const EGLint *attributes) {
  if (!ready()) return NULL;
  static const EGLint android[] = {EGL_CONTEXT_PRIORITY_LEVEL_IMG, EGL_NONE};
  EGLint copy[65];
  return LOCKED(real.CreateContext(display, config, share, without(attributes, android, copy, 65)));
}

static EGLSurface pbuffer(EGLDisplay display, EGLConfig config, int w, int h) {
  const EGLint size[] = {EGL_WIDTH, w, EGL_HEIGHT, h, EGL_NONE};
  return real.CreatePbufferSurface(display, config, size);
}

static EGLSurface e_create_window_surface(EGLDisplay display, EGLConfig config, void *native, const EGLint *attributes) {
  (void)attributes;  // EGL_RENDER_BUFFER, a colour space: the pbuffer has a back buffer in sRGB
  if (!ready()) return NULL;
  Window *w = window_use(native);  // the surface's reference
  if (!w) return fail(EGL_BAD_NATIVE_WINDOW), NULL;
  int width, height;
  window_size(w, &width, &height);
  WinSurface *ws = width > 0 && height > 0 ? calloc(1, sizeof *ws) : NULL;
  if (!ws) {
    w_release(w);
    return fail(width > 0 && height > 0 ? EGL_BAD_ALLOC : EGL_BAD_NATIVE_WINDOW), NULL;
  }
  ws->pbuffer = LOCKED(pbuffer(display, config, width, height));
  if (!ws->pbuffer) {  // the library's error stands
    w_release(w);
    free(ws);
    return NULL;
  }
  int format = 0;
  config_format(display, config, &format);
  ws->display = display;
  ws->config = config;
  ws->window = w;
  ws->w = width;
  ws->h = height;
  ws->interval = 1;
  ws->refs = 1;
  pthread_mutex_lock(&lock);
  if (format) w->format = format;  // the window's while the surface is there, as Android's libEGL has it
  w->surfaces++;
  ws->next = surfaces;
  surfaces = ws;
  pthread_mutex_unlock(&lock);
  return ws;
}

static EGLSurface e_create_platform_window_surface(EGLDisplay display, EGLConfig config, void *native, const void *attributes) {
  (void)attributes;
  return e_create_window_surface(display, config, native, NULL);
}

static void surface_buffers_free(JNIEnv *env, WinSurface *ws) {
  if (env && ws->buffer) (*env)->DeleteGlobalRef(env, ws->buffer);
  ws->buffer = NULL;
  free(ws->pixels);
  ws->pixels = NULL;
  ws->buffer_w = ws->buffer_h = 0;
}

// The end of one use of [ws]. The last one frees it, whichever thread's it is, and its pbuffer with it: a swap may have
// put a new one there since eglDestroySurface (follow_window). The library keeps a surface that is current somewhere until
// it is not. A window with no other EGL surface then has its own size and format again, as AOSP's Surface::disconnect
// leaves it: the next surface on it may be there already, while the last one's frame is still being shown.
static EGLBoolean surface_done(WinSurface *ws) {
  Window *w = ws->window;
  pthread_mutex_lock(&lock);
  int left = --ws->refs;
  if (!left && !--w->surfaces) w->fixed_w = w->fixed_h = w->format = 0;
  pthread_mutex_unlock(&lock);
  if (left) return EGL_TRUE;
  // The pack buffer goes with the surface where its context is this thread's, as it is for an engine that destroys its
  // surface on the thread that drew; anywhere else it goes with the context.
  gles_lock();
  if (ws->pack && ws->pbuffer && gles_current() && real.GetCurrentContext() == ws->pack_context) real.glDeleteBuffers(1, &ws->pack);
  EGLBoolean r = ws->pbuffer ? real.DestroySurface(ws->display, ws->pbuffer) : EGL_TRUE;
  gles_unlock();
  surface_buffers_free(env_for_call(), ws);
  w_release(w);
  free(ws);
  return r;
}

// The library destroys the pbuffers with the display, under gles_lock. What is ours goes when no call uses it.
void *nativegl_surfaces_end(void) {
  pthread_mutex_lock(&lock);
  WinSurface *all = surfaces;
  for (WinSurface *ws = all; ws; ws = ws->next) ws->pbuffer = NULL;
  surfaces = NULL;
  pthread_mutex_unlock(&lock);
  return all;
}
void nativegl_surfaces_free(void *all) {
  for (WinSurface *ws = all, *next; ws; ws = next) {
    next = ws->next;
    surface_done(ws);
  }
}

static EGLBoolean e_destroy_surface(EGLDisplay display, EGLSurface surface) {
  if (!ready()) return EGL_FALSE;
  pthread_mutex_lock(&lock);
  WinSurface **l = &surfaces;
  while (*l && *l != surface) l = &(*l)->next;
  WinSurface *ws = surface && *l && (*l)->display == display ? *l : NULL;  // another display's answer is the library's
  if (ws) *l = ws->next;
  pthread_mutex_unlock(&lock);
  return ws ? surface_done(ws) : LOCKED(real.DestroySurface(display, surface));
}

static EGLBoolean e_query_surface(EGLDisplay display, EGLSurface surface, EGLint attribute, EGLint *value) {
  if (!ready()) return EGL_FALSE;
  WinSurface *ws = surface_use(surface);
  EGLBoolean r = EGL_TRUE;
  // The size is the window's: the library says 0 for a pbuffer nothing has drawn into yet.
  if (ws && (attribute == EGL_WIDTH || attribute == EGL_HEIGHT)) {
    if (value) *value = attribute == EGL_WIDTH ? ws->w : ws->h;
  } else {
    r = LOCKED(real.QuerySurface(display, ws ? ws->pbuffer : surface, attribute, value));
  }
  if (ws) surface_done(ws);
  return r;
}

static EGLBoolean e_surface_attrib(EGLDisplay display, EGLSurface surface, EGLint attribute, EGLint value) {
  return ready() ? LOCKED(real.SurfaceAttrib(display, inner(surface), attribute, value)) : EGL_FALSE;
}

static EGLBoolean e_bind_tex_image(EGLDisplay display, EGLSurface surface, EGLint buffer) {
  return ready() ? LOCKED(real.BindTexImage(display, inner(surface), buffer)) : EGL_FALSE;
}

static EGLBoolean e_release_tex_image(EGLDisplay display, EGLSurface surface, EGLint buffer) {
  return ready() ? LOCKED(real.ReleaseTexImage(display, inner(surface), buffer)) : EGL_FALSE;
}

static EGLBoolean e_copy_buffers(EGLDisplay display, EGLSurface surface, void *target) {
  return ready() ? LOCKED(real.CopyBuffers(display, inner(surface), target)) : EGL_FALSE;
}

static EGLBoolean e_make_current(EGLDisplay display, EGLSurface draw, EGLSurface read, EGLContext context) {
  if (!ready()) return EGL_FALSE;
  EGLBoolean r = LOCKED(real.MakeCurrent(display, inner(draw), inner(read), context));
  if (r) gles_set_current(context ? real.glGetString : NULL);
  return r;
}

static EGLBoolean e_release_thread(void) {
  if (!atomic_load(&loaded)) return EGL_TRUE;
  EGLBoolean r = LOCKED(real.ReleaseThread());
  if (!real.GetCurrentContext()) gles_set_current(NULL);
  return r;
}

static EGLSurface e_get_current_surface(EGLint which) {
  if (!gles_current() || !nativegl_load()) return NULL;
  EGLSurface s = real.GetCurrentSurface(which);
  if (!s) return NULL;
  pthread_mutex_lock(&lock);
  WinSurface *ws = surfaces;
  while (ws && ws->pbuffer != s) ws = ws->next;
  pthread_mutex_unlock(&lock);
  return ws ? (EGLSurface)ws : s;
}

// Asks for no library: code calls it to see whether it may use GL at all.
static EGLContext e_get_current_context(void) { return gles_current() && nativegl_load() ? real.GetCurrentContext() : NULL; }

static uint64_t now_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000u + (uint64_t)t.tv_nsec;
}

// Waits until the display takes another frame, as a device's eglSwapBuffers does when its buffers are all queued: a
// loop that draws and swaps would otherwise keep a core busy (ShadowSimEGL14.awaitDisplay does the same for Java's).
static void await_display(WinSurface *ws) {
  if (!ws->pace_ns || !ws->interval) return;
  uint64_t due = ws->last_swap + ws->pace_ns, now = now_ns();
  while (now < due) {
    struct timespec wait = {(time_t)((due - now) / 1000000000u), (long)((due - now) % 1000000000u)};
    nanosleep(&wait, NULL);
    now = now_ns();
  }
  // The grid goes on where it was unless the frame was late, so that a wakeup's jitter does not add up.
  ws->last_swap = now - due > 4000000u ? now : due;
}

// Reads the pbuffer into ws->pixels, top row first, in a Bitmap's byte order, leaving the context's state as it was.
static int read_frame(JNIEnv *env, WinSurface *ws) {
  size_t stride = (size_t)ws->w * 4;
  if (!ws->pixels || ws->buffer_w != ws->w || ws->buffer_h != ws->h) {
    surface_buffers_free(env, ws);
    ws->pixels = malloc(stride * ws->h);
    if (!ws->pixels) return 0;
    jobject local = (*env)->NewDirectByteBuffer(env, ws->pixels, (jlong)(stride * ws->h));
    if (local) ws->buffer = (*env)->NewGlobalRef(env, local);
    if (local) (*env)->DeleteLocalRef(env, local);
    if (threw(env, "eglSwapBuffers") || !ws->buffer) return 0;
    ws->buffer_w = ws->w;
    ws->buffer_h = ws->h;
  }
  int swap = bgra(env);
  gles_lock();
  EGLContext context = real.GetCurrentContext();
  if (ws->checked != context) {
    const char *version = (const char *)real.glGetString(GL_VERSION);
    const char *extensions = (const char *)real.glGetString(GL_EXTENSIONS);
    ws->es3 = version && !strncmp(version, "OpenGL ES ", 10) && version[10] >= '3';
    ws->bgra_read = extensions && strstr(extensions, "GL_EXT_read_format_bgra") != NULL;
    ws->checked = context;
  }
  int framebuffer = 0, pack_buffer = 0, row_length = 0, skip_rows = 0, skip_pixels = 0, alignment = 4;
  real.glGetIntegerv(ws->es3 ? GL_READ_FRAMEBUFFER_BINDING : GL_FRAMEBUFFER_BINDING, &framebuffer);
  if (framebuffer) real.glBindFramebuffer(ws->es3 ? GL_READ_FRAMEBUFFER : GL_FRAMEBUFFER, 0);
  real.glGetIntegerv(GL_PACK_ALIGNMENT, &alignment);
  if (alignment > 4) real.glPixelStorei(GL_PACK_ALIGNMENT, 4);  // 8 would pad the rows of an odd width past `pixels`
  if (ws->es3) {
    real.glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &pack_buffer);
    real.glGetIntegerv(GL_PACK_ROW_LENGTH, &row_length);
    real.glGetIntegerv(GL_PACK_SKIP_ROWS, &skip_rows);
    real.glGetIntegerv(GL_PACK_SKIP_PIXELS, &skip_pixels);
    if (pack_buffer) real.glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    if (row_length) real.glPixelStorei(GL_PACK_ROW_LENGTH, 0);
    if (skip_rows) real.glPixelStorei(GL_PACK_SKIP_ROWS, 0);
    if (skip_pixels) real.glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
  }
  int as_bgra = swap && ws->bgra_read, copied = 0;
  uint32_t opaque = covers(env, ws->window) ? 0xff000000u : 0;  // an opaque view shows the pixels whatever alpha the app left in them
  if (ws->es3 && !ws->pack_failed) {
    // Through a pixel pack buffer the GPU copies the frame out, and what is left for this thread is one pass over
    // mapped memory. Read straight into `pixels`, Metal's driver unpacks its compressed render target on this
    // thread: 3.5 ms for each million pixels, which held a 2560x1600 window at 70 frames a second.
    if (ws->pack_context != context) {
      ws->pack = 0;
      real.glGenBuffers(1, &ws->pack);
      ws->pack_context = context;
      ws->pack_size = 0;
    }
    real.glBindBuffer(GL_PIXEL_PACK_BUFFER, ws->pack);
    if (ws->pack_size != stride * ws->h) {
      ws->pack_size = stride * ws->h;
      real.glBufferData(GL_PIXEL_PACK_BUFFER, (long)ws->pack_size, NULL, GL_STREAM_READ);
    }
    real.glReadPixels(0, 0, ws->w, ws->h, as_bgra ? GL_BGRA_EXT : GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    const uint8_t *from = real.glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, (long)ws->pack_size, GL_MAP_READ_BIT);
    if (from) {
      int exchange = swap && !as_bgra;
      for (int y = 0; y < ws->h; y++) {  // OpenGL's first row is the bottom one
        const uint32_t *in = (const uint32_t *)(from + stride * (ws->h - 1 - y));
        uint32_t *out = (uint32_t *)(ws->pixels + stride * y);
        if (exchange) {
          for (int x = 0; x < ws->w; x++) out[x] = (in[x] & 0xff00ff00u) | ((in[x] >> 16) & 0xff) | ((in[x] & 0xff) << 16) | opaque;
        } else if (opaque) {
          for (int x = 0; x < ws->w; x++) out[x] = in[x] | opaque;
        } else {
          memcpy(out, in, stride);
        }
      }
      real.glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
      copied = 1;
    } else {
      ws->pack_failed = 1;
    }
    real.glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
  }
  if (!copied) real.glReadPixels(0, 0, ws->w, ws->h, as_bgra ? GL_BGRA_EXT : GL_RGBA, GL_UNSIGNED_BYTE, ws->pixels);
  if (ws->es3) {
    if (skip_pixels) real.glPixelStorei(GL_PACK_SKIP_PIXELS, skip_pixels);
    if (skip_rows) real.glPixelStorei(GL_PACK_SKIP_ROWS, skip_rows);
    if (row_length) real.glPixelStorei(GL_PACK_ROW_LENGTH, row_length);
    if (pack_buffer) real.glBindBuffer(GL_PIXEL_PACK_BUFFER, (unsigned)pack_buffer);
  }
  if (alignment > 4) real.glPixelStorei(GL_PACK_ALIGNMENT, alignment);
  if (framebuffer) real.glBindFramebuffer(ws->es3 ? GL_READ_FRAMEBUFFER : GL_FRAMEBUFFER, (unsigned)framebuffer);
  gles_unlock();
  if (copied) return 1;
  // OpenGL's first row is the bottom one.
  for (int y = 0; y < (ws->h + 1) / 2; y++) {
    uint32_t *top = (uint32_t *)(ws->pixels + stride * y), *bottom = (uint32_t *)(ws->pixels + stride * (ws->h - 1 - y));
    for (int x = 0; x < ws->w; x++) {
      uint32_t from_top = top[x] | opaque;
      top[x] = bottom[x] | opaque;
      bottom[x] = from_top;
    }
  }
  if (swap && !as_bgra) {
    uint32_t *p = (uint32_t *)ws->pixels;
    for (size_t i = 0, n = (size_t)ws->w * ws->h; i < n; i++) p[i] = (p[i] & 0xff00ff00u) | ((p[i] >> 16) & 0xff) | ((p[i] & 0xff) << 16);
  }
  return 1;
}

// The surface takes its window's size at the next frame, as a device's does when it dequeues a buffer.
static void follow_window(WinSurface *ws) {
  int width, height;
  window_size(ws->window, &width, &height);
  if (width <= 0 || height <= 0 || (width == ws->w && height == ws->h)) return;
  gles_lock();
  if (!ws->pbuffer) {  // the display has ended since the frame was read
    gles_unlock();
    return;
  }
  EGLSurface fresh = pbuffer(ws->display, ws->config, width, height);
  if (fresh) {
    EGLSurface old = ws->pbuffer, read = real.GetCurrentSurface(EGL_READ);
    pthread_mutex_lock(&lock);
    ws->pbuffer = fresh;
    ws->w = width;
    ws->h = height;
    pthread_mutex_unlock(&lock);
    real.MakeCurrent(ws->display, fresh, read == old ? fresh : read, real.GetCurrentContext());
    real.DestroySurface(ws->display, old);
  } else {
    real.GetError();  // not the app's call's
  }
  gles_unlock();
}

static EGLBoolean e_swap_buffers(EGLDisplay display, EGLSurface surface) {
  if (!ready()) return EGL_FALSE;
  WinSurface *ws = surface_use(surface);
  if (!ws) return LOCKED(real.SwapBuffers(display, surface));
  EGLBoolean r = EGL_TRUE;
  if (!gles_current() || !ws->pbuffer || real.GetCurrentSurface(EGL_DRAW) != ws->pbuffer) {
    r = fail(EGL_BAD_SURFACE);
  } else {
    JNIEnv *env = env_for_call();
    jthrowable app = hold(env);
    if (env && read_frame(env, ws)) ws->pace_ns = post(env, ws->window, ws->buffer, ws->w, ws->h);
    let_go(env, app);
    await_display(ws);
    follow_window(ws);
  }
  surface_done(ws);
  return r;
}

static EGLBoolean e_swap_with_damage(EGLDisplay display, EGLSurface surface, const EGLint *rects, EGLint count) {
  (void)rects;
  (void)count;
  return e_swap_buffers(display, surface);
}

static EGLBoolean e_swap_interval(EGLDisplay display, EGLint interval) {
  (void)display;
  if (!ready()) return EGL_FALSE;
  WinSurface *ws = surface_use(e_get_current_surface(EGL_DRAW));
  if (ws) ws->interval = interval, surface_done(ws);
  return EGL_TRUE;
}

// Nothing schedules frames by time, and every frame is read whole.
static EGLBoolean e_true(void) { return EGL_TRUE; }

// ---------------------------------------------------------------- hardware buffers as external textures
// An engine draws a picture Java made (a platform view, a camera or video frame in an ImageReader) as an external
// texture: Image.getHardwareBuffer, AHardwareBuffer_fromHardwareBuffer, eglGetNativeClientBufferANDROID,
// eglCreateImageKHR, glEGLImageTargetTexture2DOES on GL_TEXTURE_EXTERNAL_OES, and a shader with a samplerExternalOES.
// ANGLE on Metal has neither the buffers nor the sampler. Here the buffer is the frame's pixels in Java's memory
// (NativeWindows.frameInfo and framePixels), the image is the buffer, binding the image uploads the pixels into an
// ordinary 2D texture, the external target is the 2D one and the sampler a sampler2D. An external texture and a 2D one
// therefore share a unit's binding, which a device keeps apart: a program that samples both from one unit is not served.
enum {
  GL_TEXTURE_2D = 0x0DE1, GL_TEXTURE_EXTERNAL_OES = 0x8D65, GL_TEXTURE_MAG_FILTER = 0x2800, GL_TEXTURE_MIN_FILTER = 0x2801,
  GL_TEXTURE_WRAP_S = 0x2802, GL_TEXTURE_WRAP_T = 0x2803, GL_LINEAR = 0x2601, GL_CLAMP_TO_EDGE = 0x812F,
  EGL_NATIVE_BUFFER_ANDROID = 0x3140, HBUFFERS_KEPT = 12,
};
typedef struct HBuffer {
  struct HBuffer *next;
  int refs;       // AHardwareBuffer_acquire's and our images'
  int kept;       // among the newest HBUFFERS_KEPT, which need no reference (the Java object has a device's)
  jobject pixels; // global reference to the direct ByteBuffer
  uint8_t *address;
  int w, h;
  uint64_t id;
} HBuffer;  // AHardwareBuffer, and an EGLImage of one
static HBuffer *hbuffers;  // under `lock`, newest first

static HBuffer *hbuffer_find(const void *p) {  // under `lock`
  for (HBuffer *b = hbuffers; b; b = b->next) {
    if (b == p) return b;
  }
  return NULL;
}

// Under `lock`: takes [b] out if nothing holds it. The Java reference it had, for the caller to delete outside the lock.
static jobject hbuffer_drop(HBuffer *b) {
  if (b->refs > 0 || b->kept) return NULL;
  for (HBuffer **at = &hbuffers; *at; at = &(*at)->next) {
    if (*at == b) {
      *at = b->next;
      break;
    }
  }
  jobject pixels = b->pixels;
  free(b);
  return pixels;
}

static HBuffer *hb_from_java(JNIEnv *env, jobject buffer) {
  if (!env || !buffer || !helper || !m_frame_pixels) return NULL;
  jthrowable app = hold(env);
  HBuffer *found = NULL;
  jlongArray info = (jlongArray)(*env)->CallStaticObjectMethod(env, helper, m_frame_info, buffer);
  if (!threw(env, "AHardwareBuffer_fromHardwareBuffer") && info) {
    jlong v[3];
    (*env)->GetLongArrayRegion(env, info, 0, 3, v);
    pthread_mutex_lock(&lock);
    for (HBuffer *b = hbuffers; b; b = b->next) {
      if (b->id == (uint64_t)v[0]) found = b;
    }
    pthread_mutex_unlock(&lock);
    jobject local = found ? NULL : (*env)->CallStaticObjectMethod(env, helper, m_frame_pixels, buffer);
    if (!found && !threw(env, "AHardwareBuffer_fromHardwareBuffer") && local) {
      uint8_t *address = (*env)->GetDirectBufferAddress(env, local);
      HBuffer *b = address && (*env)->GetDirectBufferCapacity(env, local) >= v[1] * v[2] * 4 ? calloc(1, sizeof *b) : NULL;
      if (b) {
        b->pixels = (*env)->NewGlobalRef(env, local);
        b->address = address;
        b->w = (int)v[1];
        b->h = (int)v[2];
        b->id = (uint64_t)v[0];
        b->kept = 1;
        jobject gone[HBUFFERS_KEPT];
        int n = 0, kept = 0;
        pthread_mutex_lock(&lock);
        b->next = hbuffers;
        hbuffers = b;
        for (HBuffer *o = hbuffers, *after; o; o = after) {
          after = o->next;
          if (o->kept && ++kept > HBUFFERS_KEPT) {
            o->kept = 0;
            jobject p = hbuffer_drop(o);
            if (p && n < HBUFFERS_KEPT) gone[n++] = p;
          }
        }
        pthread_mutex_unlock(&lock);
        while (n > 0) (*env)->DeleteGlobalRef(env, gone[--n]);
        found = b;
      }
    }
    if (local) (*env)->DeleteLocalRef(env, local);
    (*env)->DeleteLocalRef(env, info);
  }
  let_go(env, app);
  return found;
}

static void hb_acquire(HBuffer *b) {
  pthread_mutex_lock(&lock);
  if (hbuffer_find(b)) b->refs++;
  pthread_mutex_unlock(&lock);
}

static void hb_release(HBuffer *b) {
  pthread_mutex_lock(&lock);
  jobject pixels = NULL;
  if (hbuffer_find(b) && b->refs > 0 && --b->refs == 0) pixels = hbuffer_drop(b);
  pthread_mutex_unlock(&lock);
  JNIEnv *env = pixels ? env_for_call() : NULL;
  if (env) (*env)->DeleteGlobalRef(env, pixels);
}

typedef struct {
  uint32_t width, height, layers, format;
  uint64_t usage;
  uint32_t stride, rfu0;
  uint64_t rfu1;
} HBufferDesc;  // AHardwareBuffer_Desc

static void hb_describe(HBuffer *b, HBufferDesc *out) {
  if (!out) return;
  memset(out, 0, sizeof *out);
  pthread_mutex_lock(&lock);
  if (hbuffer_find(b)) {
    out->width = (uint32_t)b->w;
    out->height = (uint32_t)b->h;
    out->layers = 1;
    out->format = 1;         // AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM
    out->usage = 0x100 | 3;  // GPU_SAMPLED_IMAGE, CPU_READ_OFTEN
    out->stride = (uint32_t)b->w;
  }
  pthread_mutex_unlock(&lock);
}

static int hb_get_id(HBuffer *b, uint64_t *out) {
  pthread_mutex_lock(&lock);
  int ok = hbuffer_find(b) != NULL;
  if (ok && out) *out = b->id;
  pthread_mutex_unlock(&lock);
  return ok ? 0 : -EINVAL;
}

static int hb_is_ours(const void *p) {
  if (!p) return 0;
  pthread_mutex_lock(&lock);
  int ok = hbuffer_find(p) != NULL;
  pthread_mutex_unlock(&lock);
  return ok;
}

static void *e_native_client_buffer(HBuffer *b) { return hb_is_ours(b) ? b : NULL; }

static void *library_call(const char *name, _Atomic(void *) *slot) {
  void *fn = atomic_load(slot);
  if (!fn) {
    fn = gles_symbol(name);
    atomic_store(slot, fn);
  }
  return fn;
}
#define LIBRARY(name, type) ({ static _Atomic(void *) slot_; (type)library_call(name, &slot_); })

static void *e_create_image(EGLDisplay display, EGLContext context, unsigned target, void *buffer, const EGLint *attributes) {
  if (target == EGL_NATIVE_BUFFER_ANDROID && hb_is_ours(buffer)) {
    hb_acquire(buffer);
    return buffer;
  }
  void *(*fn)(EGLDisplay, EGLContext, unsigned, void *, const EGLint *) =
      LIBRARY("eglCreateImageKHR", void *(*)(EGLDisplay, EGLContext, unsigned, void *, const EGLint *));
  return fn ? fn(display, context, target, buffer, attributes) : NULL;
}

static EGLBoolean e_destroy_image(EGLDisplay display, void *image) {
  if (hb_is_ours(image)) {
    hb_release(image);
    return EGL_TRUE;
  }
  EGLBoolean (*fn)(EGLDisplay, void *) = LIBRARY("eglDestroyImageKHR", EGLBoolean (*)(EGLDisplay, void *));
  return fn ? fn(display, image) : EGL_FALSE;
}

static unsigned plain(unsigned target) { return target == GL_TEXTURE_EXTERNAL_OES ? GL_TEXTURE_2D : target; }

static void g_image_target_texture(unsigned target, void *image) {
  if (!hb_is_ours(image)) {
    void (*fn)(unsigned, void *) = LIBRARY("glEGLImageTargetTexture2DOES", void (*)(unsigned, void *));
    if (fn) fn(target, image);
    return;
  }
  HBuffer *b = image;  // its image holds a reference
  void (*tex_image)(unsigned, int, int, int, int, int, unsigned, unsigned, const void *) =
      LIBRARY("glTexImage2D", void (*)(unsigned, int, int, int, int, int, unsigned, unsigned, const void *));
  void (*parameter)(unsigned, unsigned, int) = LIBRARY("glTexParameteri", void (*)(unsigned, unsigned, int));
  void (*store)(unsigned, int) = LIBRARY("glPixelStorei", void (*)(unsigned, int));
  if (!tex_image || !parameter || !store) return;
  store(0x0CF5 /* GL_UNPACK_ALIGNMENT */, 4);
  tex_image(GL_TEXTURE_2D, 0, GL_RGBA, b->w, b->h, 0, GL_RGBA, GL_UNSIGNED_BYTE, b->address);
  // An external texture has one level and is complete as it is.
  parameter(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
  parameter(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
  parameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
  parameter(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
}

static void g_bind_texture(unsigned target, unsigned texture) {
  void (*fn)(unsigned, unsigned) = LIBRARY("glBindTexture", void (*)(unsigned, unsigned));
  if (fn) fn(plain(target), texture);
}
static void g_tex_parameteri(unsigned target, unsigned name, int value) {
  void (*fn)(unsigned, unsigned, int) = LIBRARY("glTexParameteri", void (*)(unsigned, unsigned, int));
  if (fn) fn(plain(target), name, value);
}
static void g_tex_parameterf(unsigned target, unsigned name, float value) {
  void (*fn)(unsigned, unsigned, float) = LIBRARY("glTexParameterf", void (*)(unsigned, unsigned, float));
  if (fn) fn(plain(target), name, value);
}
static void g_tex_parameteriv(unsigned target, unsigned name, const int *values) {
  void (*fn)(unsigned, unsigned, const int *) = LIBRARY("glTexParameteriv", void (*)(unsigned, unsigned, const int *));
  if (fn) fn(plain(target), name, values);
}
static void g_tex_parameterfv(unsigned target, unsigned name, const float *values) {
  void (*fn)(unsigned, unsigned, const float *) = LIBRARY("glTexParameterfv", void (*)(unsigned, unsigned, const float *));
  if (fn) fn(plain(target), name, values);
}

// A shader that samples an external texture, as one that samples a 2D texture: the extension lines go, the sampler's
// type changes, and every other byte stays where it was (a compiler's line and column numbers still fit).
static void g_shader_source(unsigned shader, int count, const char *const *strings, const int *lengths) {
  void (*fn)(unsigned, int, const char *const *, const int *) =
      LIBRARY("glShaderSource", void (*)(unsigned, int, const char *const *, const int *));
  if (!fn) return;
  static const char type[] = "samplerExternalOES", extension[] = "GL_OES_EGL_image_external";
  size_t total = 0;
  int external = 0;
  for (int i = 0; i < count && strings; i++) {
    if (!strings[i]) continue;
    size_t n = lengths && lengths[i] >= 0 ? (size_t)lengths[i] : strlen(strings[i]);
    if (n >= sizeof type - 1 && memmem(strings[i], n, type, sizeof type - 1)) external = 1;
    total += n;
  }
  char *text = external ? malloc(total + 1) : NULL;
  if (!text) {
    fn(shader, count, strings, lengths);
    return;
  }
  size_t at = 0;
  for (int i = 0; i < count; i++) {
    if (!strings[i]) continue;
    size_t n = lengths && lengths[i] >= 0 ? (size_t)lengths[i] : strlen(strings[i]);
    memcpy(text + at, strings[i], n);
    at += n;
  }
  text[total] = 0;
  for (char *line = text; line && *line; line = strchr(line, '\n') ? strchr(line, '\n') + 1 : NULL) {
    char *end = strchr(line, '\n');
    size_t n = end ? (size_t)(end - line) : strlen(line);
    const char *first = line;
    while (first < line + n && (*first == ' ' || *first == '\t')) first++;
    if (*first == '#' && memmem(line, n, "extension", 9) && memmem(line, n, extension, sizeof extension - 1)) memset(line, ' ', n);
  }
  for (char *found = text; (found = strstr(found, type));) {
    memcpy(found, "sampler2D         ", sizeof type - 1);
    found += sizeof type - 1;
  }
  const char *one = text;
  fn(shader, 1, &one, NULL);
  free(text);
}

static void *override_lookup(const char *name);

// What an engine asks for its functions by name: the same as an import of that name gets.
static void *e_get_proc_address(const char *name) {
  if (!name || !(is_gl(name) || is_egl(name))) return NULL;
  void *p = override_lookup(name);
  return p ? p : gles_symbol(name);
}

static const struct { const char *name; void *fn; } overrides[] = {
    {"eglGetDisplay", (void *)e_get_display}, {"eglGetPlatformDisplay", (void *)e_get_platform_display},
    {"eglGetPlatformDisplayEXT", (void *)e_get_platform_display}, {"eglInitialize", (void *)e_initialize}, {"eglTerminate", (void *)e_terminate},
    {"eglChooseConfig", (void *)e_choose_config}, {"eglGetConfigAttrib", (void *)e_get_config_attrib},
    {"eglCreateContext", (void *)e_create_context}, {"eglCreateWindowSurface", (void *)e_create_window_surface},
    {"eglCreatePlatformWindowSurface", (void *)e_create_platform_window_surface},
    {"eglCreatePlatformWindowSurfaceEXT", (void *)e_create_platform_window_surface},
    {"eglDestroySurface", (void *)e_destroy_surface}, {"eglQuerySurface", (void *)e_query_surface},
    {"eglSurfaceAttrib", (void *)e_surface_attrib}, {"eglBindTexImage", (void *)e_bind_tex_image},
    {"eglReleaseTexImage", (void *)e_release_tex_image}, {"eglCopyBuffers", (void *)e_copy_buffers},
    {"eglMakeCurrent", (void *)e_make_current}, {"eglGetCurrentSurface", (void *)e_get_current_surface},
    {"eglGetCurrentContext", (void *)e_get_current_context}, {"eglSwapBuffers", (void *)e_swap_buffers},
    {"eglSwapBuffersWithDamageKHR", (void *)e_swap_with_damage}, {"eglSwapBuffersWithDamageEXT", (void *)e_swap_with_damage},
    {"eglSwapInterval", (void *)e_swap_interval}, {"eglPresentationTimeANDROID", (void *)e_true},
    {"eglSetDamageRegionKHR", (void *)e_true}, {"eglGetError", (void *)e_get_error},
    {"eglGetProcAddress", (void *)e_get_proc_address}, {"eglReleaseThread", (void *)e_release_thread},
    {"eglGetNativeClientBufferANDROID", (void *)e_native_client_buffer}, {"eglCreateImageKHR", (void *)e_create_image},
    {"eglDestroyImageKHR", (void *)e_destroy_image}, {"glEGLImageTargetTexture2DOES", (void *)g_image_target_texture},
    {"glBindTexture", (void *)g_bind_texture}, {"glTexParameteri", (void *)g_tex_parameteri},
    {"glTexParameterf", (void *)g_tex_parameterf}, {"glTexParameteriv", (void *)g_tex_parameteriv},
    {"glTexParameterfv", (void *)g_tex_parameterfv}, {"glShaderSource", (void *)g_shader_source},
    {"AHardwareBuffer_fromHardwareBuffer", (void *)hb_from_java}, {"AHardwareBuffer_acquire", (void *)hb_acquire},
    {"AHardwareBuffer_release", (void *)hb_release}, {"AHardwareBuffer_describe", (void *)hb_describe},
    {"AHardwareBuffer_getId", (void *)hb_get_id},
    {"ANativeWindow_fromSurface", (void *)w_from_surface}, {"ANativeWindow_acquire", (void *)w_acquire},
    {"ANativeWindow_release", (void *)w_release}, {"ANativeWindow_getWidth", (void *)w_width},
    {"ANativeWindow_getHeight", (void *)w_height}, {"ANativeWindow_getFormat", (void *)w_format},
    {"ANativeWindow_setBuffersGeometry", (void *)w_set_geometry}, {"ANativeWindow_lock", (void *)w_lock},
    {"ANativeWindow_unlockAndPost", (void *)w_unlock_and_post}, {"ANativeWindow_toSurface", (void *)w_to_surface},
    {"ANativeWindow_setBuffersTransform", (void *)w_ok}, {"ANativeWindow_setBuffersDataSpace", (void *)w_ok},
    {"ANativeWindow_getBuffersDataSpace", (void *)w_data_space}, {"ANativeWindow_setFrameRate", (void *)w_ok},
    {"ANativeWindow_setFrameRateWithChangeStrategy", (void *)w_ok}, {"ANativeWindow_tryAllocateBuffers", (void *)w_nothing},
};

static void *override_lookup(const char *name) {
  for (size_t i = 0; i < sizeof overrides / sizeof overrides[0]; i++) {
    if (!strcmp(name, overrides[i].name)) return overrides[i].fn;
  }
  return NULL;
}

void *nativegl_lookup(const char *name) {
  if (!strcmp(name, "eglGetCurrentContext")) return (void *)e_get_current_context;  // answers without a library too
  if (is_gl(name)) return nativegl_available() && helper ? override_lookup(name) : NULL;
  if (is_egl(name) ? !nativegl_available() : (strncmp(name, "ANativeWindow_", 14) && strncmp(name, "AHardwareBuffer_", 16)) || !helper) return NULL;
  return override_lookup(name);
}
#endif
