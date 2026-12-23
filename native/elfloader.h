#pragma once
#include <locale.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>

#ifndef __APPLE__
// glibc before 2.38 has no strlcpy/strlcat.
#include <string.h>
static inline size_t apksim_strlcpy(char *d, const char *s, size_t n) {
  size_t l = strlen(s);
  if (n) {
    size_t c = l < n - 1 ? l : n - 1;
    memcpy(d, s, c);
    d[c] = 0;
  }
  return l;
}
static inline size_t apksim_strlcat(char *d, const char *s, size_t n) {
  size_t dl = strnlen(d, n);
  return dl == n ? n + strlen(s) : dl + apksim_strlcpy(d + dl, s, n - dl);
}
#define strlcpy apksim_strlcpy
#define strlcat apksim_strlcat
#endif

typedef struct Module {
  struct Module *next;
  char name[128];
  char soname[128];  // DT_SONAME if present, else ""
  // The class loader it was loaded for (ElfLoader numbers them; 0 is the app's own), as Android's linker keeps a
  // namespace for each: libraries of one name may be in several, and a loader's see their own and then the app's.
  uint64_t space;
  char *dir;   // the folder it came from, where what it needs is looked for first; NULL for the app's
  char *path;  // the path it was loaded from (alongside dev/ino, guards against concurrent cache re-extraction)
  uint64_t file_dev, file_ino;
  uintptr_t base;
  size_t size;
  const void *symtab;
  const char *strtab;
  const uint32_t *gnu_hash;
  const uint32_t *sysv_hash;
  const void *phdr;
  const uint64_t *dynamic;  // the DYNAMIC segment (DT_NEEDED for dlsym(RTLD_NEXT))
  void *phdr_copy;
  int phnum;
  int pending_irelative;
  const void *tls_image;
  size_t tls_filesz;
  size_t tls_memsz;
  pthread_key_t tls_key;
  int tls_key_ready;
  // arm64: the page this module's code sees as its thread pointer (see patch_thread_pointer).
  uintptr_t tp;
  // arm64: the code makes system calls itself, and reads a thread pointer of each thread's own (rawsyscalls.c).
  int raw;
  void *_Atomic on_segv, *_Atomic on_bus;  // macOS: that code's own handlers for a fault in it (raw_handler)
  // macOS only: writable data moved off a 16 KB page it shared with code (elfloader.c, plan_data_move): what the
  // file puts at [moved_lo, moved_hi) lives moved_by bytes further on.
  uintptr_t moved_lo, moved_hi;
  uintptr_t moved_by;
  int symbols_moved;  // the dynamic symbols' values were moved too: they are addresses as they are
  // Imports that resolved to nothing (a stub that says so when called): counted, the first names kept, logged once per library.
  int missing_count, missing_cut;  // distinct names; whether the list below left some out
  char missing_names[400];
  int refused_count;  // those of them the host has, but not as Android's (the census)
  char refused_names[200];
  char **missing_seen;  // every distinct name, to count each once
  int missing_cap;
  // JNI_OnLoad has run: at the app's first System.load/loadLibrary of this library, as ART runs it, whether or not
  // the library was already in the process as another's DT_NEEDED (the linker never runs it).
  int jni_onload_done;
} Module;

// Bounds of the address range all loaded ELF code lives in; read by the JNI bridge's assembly.
extern uintptr_t elf_arena_lo, elf_arena_hi;

Module *elf_load(const char *path, char *err, size_t errlen);
// For a class loader of the app's own making (space, not 0): its libraries are told apart by file, not by name alone.
Module *elf_load_for(uint64_t space, const char *path, char *err, size_t errlen);
void elf_set_search_dir(const char *dir);
#ifdef __APPLE__
void elf_set_move_shared_data(int on);  // --move-shared-data
#endif
Module *elf_modules(void);
Module *elf_loaded(const char *basename);  // of the app's own libraries (bare name: filename or DT_SONAME)
Module *elf_loaded_in(uint64_t space, const char *name);
Module *elf_loaded_file(uint64_t space, const char *path);  // already loaded in `space` for the file at `path` (dev/ino)
Module *elf_module_for(const void *addr);
void *elf_find(Module *m, const char *name);
int elf_local_group(Module *root, Module **group, int max);  // root and its transitive DT_NEEDEDs, breadth first
void *elf_find_in_group(Module *root, const char *name);  // dlsym(handle, name): root and its DT_NEEDEDs
void *elf_find_global(const char *name);  // in the app's own libraries
void *elf_find_visible(Module *from, const char *name);  // what from's code sees: its loader's libraries, the app's
void *elf_find_next(const void *caller, const char *name);  // dlsym(RTLD_NEXT) from code at caller

void tlsdesc_resolver(void);
void *tls_descriptor(Module *m, uint64_t offset);

#ifdef __aarch64__
// rawsyscalls.c: libraries that make their own system calls (Go's runtime).
uint64_t elf_stack_guard(void);
uintptr_t raw_thread_pointer(void);
int raw_ready(void);
void raw_count(const uint8_t *code, size_t size, int *calls, int *reads);
size_t raw_thunks_size(int calls, int reads);
int raw_patch(uint8_t *code, size_t size, uint32_t **thunks);
#endif

// Whether a device has this library for every app: 0 no, else whether the shim has any of its functions.
enum { ELF_SYSTEM = 1, ELF_SYSTEM_UNIMPLEMENTED = 2 };
int elf_system_lib(const char *basename);

// bionic.c: the Android C library as seen by loaded code.
void *bionic_lookup(const char *name);
// bionic_common.c: what both hosts' shims share.
void *missing_stub(const char *name);
void *gles_symbol(const char *name);   // a GL or EGL function by name (dlsym, eglGetProcAddress), or NULL
void *common_lookup(const char *name);
void bionic_set_errno(int host);       // errno, and the copy Android code reads (macOS)
int bionic_keeps_output(int oldfd, int newfd);  // dup2 over 1 or 2, which are apksim's here
void *wchar_lookup(const char *name);  // bionic_wchar.c
void *signals_lookup(const char *name);  // bionic_signals.c, as are these: for pthread_create, whose thread has its maker's mask
void *signals_new_thread(void);          // its state; holds a lock until
void signals_made(void *state, pthread_t id, int failed);
void signals_begin(void *state);         // on the thread
int signal_syscall(long n, long a, long b, long c, long d, long *answer);  // 1: one of its system calls; minus the host's errno
locale_t bionic_locale(void);          // Android's: Unicode characters, all else as in "C"
void *libc_lookup(const char *name);   // bionic_libc.c
extern char bionic_sF[];               // bionic's __sF, and the host's FILE for a place in it
FILE *bionic_file(FILE *f);
// Takes every import and dlsym the shim has no function for from the host's libraries again, whatever the census says.
extern volatile int native_fallthrough;  // -Dapksim.nativeFallthrough=true
int bionic_host_has(const char *name);  // whether that switch finds it
#ifdef __APPLE__
int bionic_errno_to_host(int android);
int bionic_errno_to_android(int host);
void *sys_lookup(const char *name);  // bionic_sys.c
struct stat;
void bionic_stat_to_android(const struct stat *host, void *android);  // bionic.c: into 128 bytes
int *bionic_errno_location(void);                  // Android's errno, as __errno gives it
void bionic_errno_restore(int host, int android);  // both copies as they were
void raw_handler(int signal, void *handler, const void *caller);  // rawsyscalls.c: Linux's SIGSEGV or SIGBUS
void *bionic_alt_stack(size_t *size);        // what the thread's library set with sigaltstack, or NULL
long linux_syscall(long n, long a, long b, long c, long d, long e, long f);  // rawsyscalls.c: arm64's numbers; -errno
#else
static inline int bionic_errno_to_android(int host) { return host; }
#endif

// crashnotes.c: what a native crash's summary reads besides elf-modules.
void crash_note_missing(const Module *m, const char *name);  // the library's unimplemented imports, at its load
void crash_note_called(const char *name);                    // native code called one of them
void crash_note_engine_install(void);                        // and, for an app that ends before it has drawn,
void crash_note_engine(void);                                // the line that names the other engine
void crash_notes_install(void);                              // macOS: say why a library's own system call ended the process

// jnigraphics.c: libjnigraphics (AndroidBitmap_*), through dev.apksim.NativeBitmaps. Init takes a JNIEnv *.
void jnigraphics_init(void *env);
void *jnigraphics_lookup(const char *name);
// And GL and EGL, called by missing_stub's gl* and egl* stubs. A call: gles_target, NULL where nothing can answer it
// (GL without a real context current on this thread, EGL without a GLES library to load); gles_enter with what the
// caller passed; the function, with x and the first of out; gles_unlock when gles_enter said it locked.
#ifdef __x86_64__
enum { STUB_REGISTERS = 6 };
#else
enum { STUB_REGISTERS = 8 };
#endif
enum { GLES_STACK = 10 };  // stack arguments of a call: glCopyImageSubData has 15 in all, 9 of them there on x86_64
typedef struct { _Atomic(void *) fn; const char *args; char waits; } GlesCall;  // what gles_target found out for a name
void *gles_target(const char *name, GlesCall *call);
int gles_enter(const GlesCall *call, uint64_t *x, const uint64_t *stack, uint64_t *out);
void gles_lock(void);  // for native code: one call at a time goes into the library, Java's too. Never held over a call of JNI
void gles_unlock(void);
int gles_has(const char *name);  // whether the real GLES has this function: the one Java loaded, or the one nativegl.c would (NULL: whether there is one)
typedef const unsigned char *(*GlesString)(unsigned);
typedef void *(*GlesProc)(const char *);
void gles_library(GlesProc get_proc);     // the real library's eglGetProcAddress, once it is loaded
void gles_set_current(GlesString get_string);  // this thread now has a context of it current (its glGetString), or none (NULL)
int gles_current(void);                   // whether it has
// eglInitialize and eglTerminate for Java and native code, by the library's own [fn]: the display is one, and goes with its last user.
unsigned gles_initialize(void *fn, void *display, int *major, int *minor);
unsigned gles_terminate(void *fn, void *display, int *ended);
int gles_stand_in(void);                  // whether it has none, but a context of Java's EGL stand-in instead
// assets.c: libandroid's AAssetManager_*, AAsset_*, AAssetDir_*, through dev.apksim.NativeAssets. Init takes a JNIEnv *.
void assets_init(void *env);
void *assets_lookup(const char *name);
// nativegl.c (macOS on arm64): native code's own EGL on a GLES library (ANGLE), and libandroid's ANativeWindow_*, through
// dev.apksim.NativeWindows. Init takes a JNIEnv *. lookup has the functions that are apksim's; every other gl* and egl*
// name is the library's, through missing_stub.
#if defined(__APPLE__) && defined(__aarch64__)
void nativegl_init(void *env);
void *nativegl_lookup(const char *name);
int nativegl_available(void);              // whether there is such a library on this machine; loads nothing
int nativegl_binds(const char *name);      // whether an import of this gl* or egl* name is that library's
int nativegl_load(void);                   // loads it, once; 0 if there is none or it cannot be
const char *nativegl_problem(void);        // why it could not
int nativegl_current(void);                // whether native code has a context of it current on this thread
void *nativegl_surfaces_end(void);         // the display ends: takes every window surface off the list, for
void nativegl_surfaces_free(void *all);    // this, which calls Java: not under gles_lock
#else
static inline void nativegl_init(void *env) { (void)env; }
static inline int nativegl_available(void) { return 0; }
static inline int nativegl_binds(const char *name) { (void)name; return 0; }
static inline int nativegl_load(void) { return 0; }
static inline int nativegl_current(void) { return 0; }
static inline void *nativegl_surfaces_end(void) { return NULL; }
static inline void nativegl_surfaces_free(void *all) { (void)all; }
#endif
static inline int is_gl(const char *n) { return n[0] == 'g' && n[1] == 'l' && n[2] >= 'A' && n[2] <= 'Z'; }
static inline int is_egl(const char *n) { return n[0] == 'e' && n[1] == 'g' && n[2] == 'l' && n[3] >= 'A' && n[3] <= 'Z'; }
// alooper.c: the NDK's ALooper_*, backed by a thread's Java Looper when it has one (dev.apksim.NativeLoopers).
void alooper_init(void *env);
void *alooper_lookup(const char *name);
// atrace.c: libandroid's ATrace_*, through dev.apksim.NativeTrace -> PerfettoTracer.
void atrace_init(void *env);
void *atrace_lookup(const char *name);
// sharedmem.c: libandroid's ASharedMemory_*, and what mmap asks of a descriptor: minus the errno (the host's) it fails
// with, else what the map may ever do (PROT_*).
void *sharedmem_lookup(const char *name);
int sharedmem_limit(int fd, size_t length, int prot);
