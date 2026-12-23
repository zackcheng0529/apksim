// C library functions that macOS or glibc has under the same name but not as Android's are (scripts/native-census.tsv
// lists every one, with what differs): other constants, other structs, a pointer into __sF for a FILE. Both hosts'
// shims ask here (bionic.c, linux/bionic_linux.c).
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <fcntl.h>
#include <fenv.h>
#include <fnmatch.h>
#include <ftw.h>
#include <glob.h>
#include <grp.h>
#include <limits.h>
#include <locale.h>
#include <math.h>
#include <pthread.h>
#include <pwd.h>
#include <regex.h>
#include <sched.h>
#include <search.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/uio.h>
#include <unistd.h>
#include <wchar.h>

#include "elfloader.h"

// ---------------------------------------------------------------- stdio
// Code built for old Android versions has `stdin`, `stdout` and `stderr` as &__sF[0], [1] and [2]: places in this
// array, not FILEs of the host's. Every function that takes a FILE goes through bionic_file.
char bionic_sF[3 * 256];
FILE *bionic_file(FILE *f) {
  if ((char *)f >= bionic_sF && (char *)f < bionic_sF + sizeof bionic_sF) {
    int i = (int)(((char *)f - bionic_sF) / 152);
    return i == 0 ? stdin : i == 1 ? stdout : stderr;
  }
  return f;
}
#define F bionic_file(f)
// Wide text goes to a stream as UTF-8, which is the locale's to say on both hosts.
#define WIDE(T, call) { \
    locale_t was = uselocale(bionic_locale()); \
    T r = call; \
    uselocale(was); \
    return r; \
  }
static void l_clearerr(FILE *f) { clearerr(F); }
// The process's own three streams are the JVM's too, and stay open.
static int standard(FILE *host) { return host == stdin || host == stdout || host == stderr; }
static int l_fclose(FILE *f) { return standard(F) ? fflush(F) : fclose(F); }
static int l_feof(FILE *f) { return feof(F); }
static int l_ferror(FILE *f) { return ferror(F); }
static int l_fgetc(FILE *f) { return fgetc(F); }
static char *l_fgets(char *s, int n, FILE *f) { return fgets(s, n, F); }
static wchar_t *l_fgetws(wchar_t *s, int n, FILE *f) WIDE(wchar_t *, fgetws(s, n, F))
static int l_fseek(FILE *f, long at, int whence) { return fseek(F, at, whence); }
static long l_ftell(FILE *f) { return ftell(F); }
static wint_t l_fgetwc(FILE *f) WIDE(wint_t, fgetwc(F))
static int l_fileno(FILE *f) { return fileno(F); }
static wint_t l_fputwc(wchar_t c, FILE *f) WIDE(wint_t, fputwc(c, F))
static int l_fputws(const wchar_t *s, FILE *f) WIDE(int, fputws(s, F))
static int l_fwide(FILE *f, int mode) { return fwide(F, mode); }
static size_t l_fread(void *p, size_t a, size_t b, FILE *f) { return fread(p, a, b, F); }
static int l_getc_unlocked(FILE *f) { return getc_unlocked(F); }
static ssize_t l_getdelim(char **s, size_t *n, int d, FILE *f) { return getdelim(s, n, d, F); }
static ssize_t l_getline(char **s, size_t *n, FILE *f) { return getline(s, n, F); }
static int l_putc_unlocked(int c, FILE *f) { return putc_unlocked(c, F); }
static int l_fputc(int c, FILE *f) { return fputc(c, F); }
static void l_setbuf(FILE *f, char *b) { setbuf(F, b); }
static void l_setbuffer(FILE *f, char *b, int n) { setbuffer(F, b, n); }
static int l_setlinebuf(FILE *f) { return setvbuf(F, NULL, _IOLBF, 0); }
static int l_setvbuf(FILE *f, char *b, int mode, size_t n) { return setvbuf(F, b, mode, n); }
static int l_ungetc(int c, FILE *f) { return ungetc(c, F); }
static wint_t l_ungetwc(wint_t c, FILE *f) WIDE(wint_t, ungetwc(c, F))
static void l_flockfile(FILE *f) { flockfile(F); }
static void l_funlockfile(FILE *f) { funlockfile(F); }
static int l_ftrylockfile(FILE *f) { return ftrylockfile(F); }
static void l_rewind(FILE *f) { rewind(F); }
static FILE *l_freopen(const char *path, const char *mode, FILE *f) {
  if (!standard(F)) return freopen(path, mode, F);
  return path ? fopen(path, mode) : F;  // an app's stdout sent to a file would take apksim's log along
}
#ifdef __APPLE__
static int l_fgetpos(FILE *f, fpos_t *at) { return fgetpos(F, at); }
static int l_fsetpos(FILE *f, const fpos_t *at) { return fsetpos(F, at); }
static char *l_fgetln(FILE *f, size_t *n) { return fgetln(F, n); }
static int l_fpurge(FILE *f) { return fpurge(F); }
// macOS takes fopen's "e" (close on exec) and does nothing for it, and popen refuses it.
static FILE *l_fopen(const char *path, const char *mode) {
  FILE *f = fopen(path, mode);
  if (f && strchr(mode, 'e')) fcntl(fileno(f), F_SETFD, FD_CLOEXEC);
  return f;
}
static FILE *l_popen(const char *command, const char *mode) {
  char plain[8] = "";
  for (size_t n = 0; *mode && n < sizeof plain - 1; mode++) if (*mode != 'e') plain[n++] = *mode;
  return popen(command, plain);  // the pipe's end is closed on exec anyway
}
#endif
#undef F

// ---------------------------------------------------------------- names and numbers
static int l_strerror_r(int e, char *buf, size_t n) {
  int saved = errno, r = 0;
  char text[256];
#ifdef __APPLE__
  int h = bionic_errno_to_host(e);  // a number macOS has no errno for comes back as it is
  if ((e > ERANGE && h == e) || strerror_r(h, text, sizeof text)) snprintf(text, sizeof text, "Unknown error %d", e);
#else
  snprintf(text, sizeof text, "%s", strerror_r(e, (char[128]){0}, 128));  // _GNU_SOURCE's, which returns the text
#endif
  if (strlen(text) >= n) r = ERANGE;  // 34 on both
  if (n) snprintf(buf, n, "%s", text);
  errno = saved;
  return r;
}

// What Android's _PC_* numbers (bits/posix_limits.h, unistd.h) are on the host.
static const int path_names[] = {
    _PC_FILESIZEBITS, _PC_LINK_MAX, _PC_MAX_CANON, _PC_MAX_INPUT, _PC_NAME_MAX, _PC_PATH_MAX, _PC_PIPE_BUF, _PC_2_SYMLINKS,
    _PC_ALLOC_SIZE_MIN, _PC_REC_INCR_XFER_SIZE, _PC_REC_MAX_XFER_SIZE, _PC_REC_MIN_XFER_SIZE, _PC_REC_XFER_ALIGN,
    _PC_SYMLINK_MAX, _PC_CHOWN_RESTRICTED, _PC_NO_TRUNC, _PC_VDISABLE, _PC_ASYNC_IO, _PC_PRIO_IO, _PC_SYNC_IO,
};
static int path_name(int a) {
  if (a >= 0 && a < (int)(sizeof path_names / sizeof path_names[0])) return path_names[a];
  bionic_set_errno(EINVAL);
  return -1;
}
static long l_pathconf(const char *p, int name) { return (name = path_name(name)) < 0 ? -1 : pathconf(p, name); }
static long l_fpathconf(int fd, int name) { return (name = path_name(name)) < 0 ? -1 : fpathconf(fd, name); }

#if defined __APPLE__ || defined __x86_64__
// FP_ILOGB0 and FP_ILOGBNAN are -INT_MAX and INT_MAX on Android (and on arm64 glibc).
static int l_ilogb(double x) { return x == 0 ? -INT_MAX : isnan(x) ? INT_MAX : ilogb(x); }
static int l_ilogbf(float x) { return l_ilogb(x); }
#endif

#ifdef __aarch64__
// FE_UPWARD, FE_DOWNWARD and FE_TOWARDZERO are 1 to 3 on Android, and the control register's bits on both hosts.
static const int rounding[] = {FE_TONEAREST, FE_UPWARD, FE_DOWNWARD, FE_TOWARDZERO};
static int l_fegetround(void) {
  int r = fegetround(), a = 3;
  while (a && rounding[a] != r) a--;
  return a;
}
static int l_fesetround(int a) { return a >= 0 && a < 4 ? fesetround(rounding[a]) : -1; }
#endif
// An app's descriptors are never a terminal on a device; here 0 to 2 can be the one apksim was started from
// (tcgetattr fails the same way).
static int l_isatty(int fd) {
  bionic_set_errno(fcntl(fd, F_GETFD) < 0 ? EBADF : ENOTTY);
  return 0;
}

// Android's "C" and "C.UTF-8" have no monetary data: CHAR_MAX, 255 for arm64's unsigned char. The
// host's are its own locale's (en_US.UTF-8 in the image).
static struct lconv *l_localeconv(void) {
  static struct lconv c;
  static char empty[] = "", point[] = ".";
  for (char **s = &c.decimal_point; s <= &c.negative_sign; s++) *s = empty;
  c.decimal_point = point;
#ifdef __aarch64__
  const int none = 255;
#else
  const int none = 127;
#endif
  memset(&c.int_frac_digits, none, sizeof c - offsetof(struct lconv, int_frac_digits));
  return &c;
}

// Android's items have numbers of their own, and one answer each (bionic's langinfo.cpp).
static const char *l_nl_langinfo(int item) {
  static const char *const texts[] = {
      [1] = "UTF-8", "%F %T %z", "%F", "%T", "%I:%M:%S %p", "AM", "PM",
      "Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat",
      "January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December",
      "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
      [51] = ".", [53] = "^[yY]", "^[nN]"};
  const char *text = item > 0 && item < (int)(sizeof texts / sizeof texts[0]) ? texts[item] : NULL;
  return text ? text : "";
}
static const char *l_nl_langinfo_l(int item, void *l) { return l_nl_langinfo(item); }

// ---------------------------------------------------------------- nftw, ftw
// The caller's callback takes bionic's struct stat (macOS's is another) and bionic's FTW_* numbers (glibc's are others;
// struct FTW is the same everywhere). One walk per thread at a time, and one inside another's callback. A failure's
// errno goes to Android's copy too, whose address the caller may have from before the call.
typedef int (*WalkFn)(const char *, const void *, int, struct FTW *);
static __thread WalkFn walk_fn;
static int walked(const char *path, const struct stat *s, int type, struct FTW *f) {
  int a = type == FTW_F ? 0 : type == FTW_D ? 1 : type == FTW_DNR ? 2 : type == FTW_DP ? 3 : type == FTW_NS ? 4 : type == FTW_SL ? 5 : 6;
#ifdef __APPLE__
  uint64_t android[16] = {0};
  if (s && a != 4) bionic_stat_to_android(s, android);
  s = (const struct stat *)android;
#endif
  WalkFn mine = walk_fn;
  int r = mine(path, s, a, f);
  walk_fn = mine;  // the callback may have walked something itself
  return r;
}
static int walked_plain(const char *path, const struct stat *s, int type) { return walked(path, s, type, NULL); }
static int l_nftw(const char *path, WalkFn fn, int fds, int af) {
  int f = (af & 1 ? FTW_PHYS : 0) | (af & 2 ? FTW_MOUNT : 0) | (af & 4 ? FTW_DEPTH : 0) | (af & 8 ? FTW_CHDIR : 0);
  walk_fn = fn;
  int r = nftw(path, walked, fds, f);
  if (r == -1) bionic_set_errno(errno);
  return r;
}
// ftw's callback has no fourth argument, and does not look at the one it gets.
static int l_ftw(const char *path, WalkFn fn, int fds) {
  walk_fn = fn;
  int r = ftw(path, walked_plain, fds);
  if (r == -1) bionic_set_errno(errno);
  return r;
}

// ---------------------------------------------------------------- glob
// bionic's glob_t is BSD's with a 64-bit gl_matchc (an int on macOS, which left the upper half as it was). glibc's has
// gl_pathv at 8, where that one is, other numbers for the flags, and results of the other sign.
typedef struct { size_t pathc, matchc, offs; int flags; char **pathv; void *errfunc, *functions[5]; } AGlob;
_Static_assert(sizeof(AGlob) == 88, "glob_t");
typedef int (*GlobError)(const char *, int);
static __thread GlobError glob_error;
static int tell_glob_error(const char *path, int e) { return glob_error(path, bionic_errno_to_android(e)); }
static int l_glob(const char *pattern, int af, GlobError error, AGlob *a) {
  GlobError outer = glob_error;
  glob_error = error;
  locale_t was = uselocale(bionic_locale());  // sorted as strcmp does
#ifdef __APPLE__
  int r = -1;
  if (af & GLOB_ALTDIRFUNC) bionic_set_errno(ENOSYS);  // the app's readdir and stat give Android's structs
  else {
    r = glob(pattern, af, error ? tell_glob_error : NULL, (glob_t *)a);
    a->matchc = (size_t)((glob_t *)a)->gl_matchc;
  }
#else
  glob_t h = {0};
  enum { APPEND = 1, DOOFFS = 2, NOCHECK = 0x10, NOMAGIC = 0x200 };
  if (af & DOOFFS) h.gl_offs = a->offs;
  if (af & APPEND) h.gl_pathc = a->pathc, h.gl_pathv = a->pathv, h.gl_offs = a->offs;
  h.gl_closedir = (void (*)(void *))a->functions[0];
  h.gl_readdir = (struct dirent *(*)(void *))a->functions[1];
  h.gl_opendir = (void *(*)(const char *))a->functions[2];
  h.gl_lstat = (int (*)(const char *, struct stat *))a->functions[3];
  h.gl_stat = (int (*)(const char *, struct stat *))a->functions[4];
  int f = (af & APPEND ? GLOB_APPEND : 0) | (af & DOOFFS ? GLOB_DOOFFS : 0) | (af & 4 ? GLOB_ERR : 0) | (af & 8 ? GLOB_MARK : 0) |
          (af & 0x20 ? GLOB_NOSORT : 0) | (af & 0x40 ? GLOB_ALTDIRFUNC : 0) | (af & 0x80 ? GLOB_BRACE : 0) |
          (af & 0x800 ? GLOB_TILDE : 0) | (af & 0x2000 ? GLOB_NOESCAPE : 0);
  size_t before = h.gl_pathc;
  int r = glob(pattern, f, error ? tell_glob_error : NULL, &h);
  a->matchc = r ? 0 : h.gl_pathc - before;  // of this call, GLOB_APPEND or not
  // The pattern itself as the result, which is no match.
  if (r == GLOB_NOMATCH && af & (NOCHECK | NOMAGIC)) {
    r = glob(pattern, f | (af & NOCHECK ? GLOB_NOCHECK : 0) | (af & NOMAGIC ? GLOB_NOMAGIC : 0), error ? tell_glob_error : NULL, &h);
  }
  a->pathc = h.gl_pathc;
  a->pathv = h.gl_pathv;
  a->offs = h.gl_offs;
  a->flags = (af & ~0x100) | (h.gl_flags & GLOB_MAGCHAR ? 0x100 : 0);
  a->errfunc = (void *)error;
  r = r == GLOB_NOSPACE ? -1 : r == GLOB_ABORTED ? -2 : r == GLOB_NOMATCH ? -3 : r;
#endif
  uselocale(was);
  glob_error = outer;
  return r;
}
#ifndef __APPLE__
static void l_globfree(AGlob *a) {
  glob_t h = {.gl_pathc = a->pathc, .gl_pathv = a->pathv, .gl_offs = a->offs};
  globfree(&h);
  a->pathc = 0;
  a->pathv = NULL;
}
#endif

// ---------------------------------------------------------------- users
// The app's user and group, as a device has them: the host's databases have the Mac's user and home folder, or the
// image's. macOS's passwd is another struct too; struct group is one everywhere.
typedef struct { char *name, *passwd; uid_t uid; gid_t gid; char *gecos, *dir, *shell; } APasswd;
// Whether ID, or a user or group of that NAME, is root or the app's own; *id and text (32 bytes) are then its.
static int known_user(uid_t *id, const char *name, int group, char *text) {
  uid_t ids[] = {0, getuid(), group ? getgid() : 0};  // the app's group is its user's number on a device, not here
  for (int i = 0; i < 3; i++) {
    if (ids[i]) snprintf(text, 32, "u0_a%u", ids[i] >= 10000 ? ids[i] - 10000 : ids[i]);
    else strcpy(text, "root");
    if (name ? strcmp(name, text) : ids[i] != *id) continue;
    *id = ids[i];
    return 1;
  }
  return 0;
}
static int app_user(uid_t uid, const char *name, APasswd *p, char *buf, size_t n, APasswd **out) {
  char user[32];
  *out = NULL;
  if (!known_user(&uid, name, 0, user)) return 0;  // no such user
  const char *dir = uid ? "/data" : "/", *shell = "/system/bin/sh";
  size_t need = strlen(user) + strlen(dir) + strlen(shell) + 4;
  if (n < need) return ERANGE;
  *p = (APasswd){.name = buf, .uid = uid, .gid = uid};
  buf = stpcpy(buf, user);
  p->passwd = p->gecos = buf;  // ""
  p->dir = buf + 1;
  p->shell = stpcpy(p->dir, dir) + 1;
  strcpy(p->shell, shell);
  *out = p;
  return 0;
}
static int l_getpwuid_r(uid_t uid, APasswd *p, char *buf, size_t n, APasswd **out) { return app_user(uid, NULL, p, buf, n, out); }
static int l_getpwnam_r(const char *name, APasswd *p, char *buf, size_t n, APasswd **out) { return app_user(0, name, p, buf, n, out); }
static __thread struct { APasswd p; char text[64]; } user;
static APasswd *l_getpwuid(uid_t uid) {
  APasswd *r;
  app_user(uid, NULL, &user.p, user.text, sizeof user.text, &r);
  return r;
}
static APasswd *l_getpwnam(const char *name) {
  APasswd *r;
  app_user(0, name, &user.p, user.text, sizeof user.text, &r);
  return r;
}
static char *l_getlogin(void) { return l_getpwuid(getuid())->name; }
static int l_getlogin_r(char *buf, size_t n) { return (size_t)snprintf(buf, n, "%s", l_getlogin()) < n ? 0 : ERANGE; }
static int l_getgrouplist(const char *name, gid_t gid, gid_t *out, int *n) {  // no group but the given one, as bionic's
  int room = *n;
  *n = 1;
  if (room < 1) return -1;
  *out = gid;
  return 1;
}
static int app_group(gid_t gid, const char *name, struct group *g, char *buf, size_t n, struct group **out) {
  char text[32];
  *out = NULL;
  if (!known_user(&gid, name, 1, text)) return 0;
  char **members = (char **)(((uintptr_t)buf + 7) & ~(uintptr_t)7);
  char *own = (char *)(members + 2);
  if (own + strlen(text) + 1 > buf + n) return ERANGE;
  strcpy(own, text);
  members[0] = own;
  members[1] = NULL;
  *g = (struct group){.gr_name = own, .gr_passwd = own + strlen(own), .gr_gid = gid, .gr_mem = members};
  *out = g;
  return 0;
}
static int l_getgrgid_r(gid_t gid, struct group *g, char *buf, size_t n, struct group **out) { return app_group(gid, NULL, g, buf, n, out); }
static int l_getgrnam_r(const char *name, struct group *g, char *buf, size_t n, struct group **out) { return app_group(0, name, g, buf, n, out); }
static __thread struct { struct group g; char text[64]; } own_group;
static struct group *l_getgrgid(gid_t gid) {
  struct group *r;
  app_group(gid, NULL, &own_group.g, own_group.text, sizeof own_group.text, &r);
  return r;
}
static struct group *l_getgrnam(const char *name) {
  struct group *r;
  app_group(0, name, &own_group.g, own_group.text, sizeof own_group.text, &r);
  return r;
}

#ifdef __APPLE__
static int l_gethostname(char *buf, size_t n) {  // uname's; the Mac's is the user's own name for it
  if (strlcpy(buf, "localhost", n) < n) return 0;
  bionic_set_errno(ENAMETOOLONG);
  return -1;
}
// macOS's hdestroy frees the keys, which are the app's (often literals): it gets copies.
static ENTRY *l_hsearch(ENTRY e, ACTION a) {
  ENTRY *r = hsearch(e, FIND);
  if (r || a == FIND) return r;
  e.key = strdup(e.key);
  return e.key ? hsearch(e, ENTER) : NULL;
}
static const char *l_strchrnul(const char *s, int c) {  // in macOS since 15.4
  while (*s && *s != (char)c) s++;
  return s;
}
static uint32_t crc_table[256];  // macOS's has 64-bit entries
static void make_crc_table(void) {
  for (uint32_t i = 0; i < 256; i++) {
    uint32_t c = i;
    for (int k = 0; k < 8; k++) c = c & 1 ? 0xedb88320u ^ c >> 1 : c >> 1;
    crc_table[i] = c;
  }
}
static const uint32_t *l_get_crc_table(void) {
  static pthread_once_t once = PTHREAD_ONCE_INIT;
  pthread_once(&once, make_crc_table);
  return crc_table;
}
static char *l_strerror(int e) {
  static __thread char text[256];
  l_strerror_r(e, text, sizeof text);
  return text;
}
// Android's long double is an IEEE quad, returned in q0; macOS has none. A double's value is exact in it.
typedef uint64_t Quad __attribute__((vector_size(16)));
static Quad quad(double x) {
  uint64_t b, hi, lo = 0;
  memcpy(&b, &x, 8);
  uint64_t sign = b & (1ull << 63), exp = b >> 52 & 0x7ff, m = b & ((1ull << 52) - 1);
  if (exp == 0x7ff) exp = 0x7fff;
  else if (exp) exp += 16383 - 1023;
  else if (m) {  // subnormal here, normal there
    int shift = __builtin_clzll(m) - 11;
    m = m << shift & ((1ull << 52) - 1);
    exp = (uint64_t)(16383 - 1023 + 1 - shift);
  }
  hi = sign | exp << 48 | m >> 4;
  lo = m << 60;
  return (Quad){lo, hi};
}
// The nearest integer, a half away from zero; bionic's answer for one that does not fit, and for NaN, is LONG_MAX.
static long l_lroundl(Quad q) {
  uint64_t hi = q[1], lo = q[0], m = (hi & ((1ull << 48) - 1)) | 1ull << 48;
  int exp = (int)(hi >> 48 & 0x7fff) - 16383;  // the value is m.lo * 2^(exp - 48)
  int negative = hi >> 63;
  if (exp < -1) return 0;
  if (exp > 63) return LONG_MAX;
  // Twice the value, cut to an integer: its lowest bit is the half.
  unsigned __int128 whole = ((unsigned __int128)m << 64 | lo) >> (112 - exp - 1);
  uint64_t n = (uint64_t)((whole >> 1) + (whole & 1));
  if (exp == 63 && !(negative && n == 1ull << 63)) return LONG_MAX;
  return n > (uint64_t)LONG_MAX ? (negative && n == 1ull << 63 ? LONG_MIN : LONG_MAX) : negative ? -(long)n : (long)n;
}
static Quad l_strtold(const char *s, char **end) { return quad(strtod(s, end)); }
static Quad l_strtold_l(const char *s, char **end, locale_t l) { return quad(strtod(s, end)); }
static Quad l_wcstold(const wchar_t *s, wchar_t **end) { return quad(wcstod(s, end)); }
static Quad l_wcstold_l(const wchar_t *s, wchar_t **end, locale_t l) { return quad(wcstod(s, end)); }

// Linux's policies: 0 SCHED_NORMAL, 1 FIFO, 2 RR, 3 BATCH, 5 IDLE, 6 DEADLINE.
static int priority_limit(int policy, int realtime) {
  if (policy == 1 || policy == 2) return realtime;
  if (policy == 0 || policy == 3 || policy == 5 || policy == 6) return 0;
  bionic_set_errno(EINVAL);
  return -1;
}
static int l_sched_get_priority_max(int policy) { return priority_limit(policy, 99); }
static int l_sched_get_priority_min(int policy) { return priority_limit(policy, 1); }
static int l_sched_getscheduler(int pid) { return 0; }

static void *l_memalign(size_t align, size_t n) {
  void *p = NULL;
  if (align < sizeof(void *)) align = sizeof(void *);
  int r = align & (align - 1) ? EINVAL : posix_memalign(&p, align, n);
  if (r) bionic_set_errno(r);
  return r ? NULL : p;
}
static void *l_memrchr(const void *s, int c, size_t n) {
  for (const unsigned char *p = (const unsigned char *)s + n; n--;) {
    if (*--p == (unsigned char)c) return (void *)p;
  }
  return NULL;
}
static void *l_reallocarray(void *p, size_t n, size_t size) {
  size_t all;
  if (!__builtin_mul_overflow(n, size, &all)) return realloc(p, all);
  bionic_set_errno(ENOMEM);
  return NULL;
}
static int l_posix_fadvise(int fd, off_t at, off_t n, int advice) { return fcntl(fd, F_GETFD) < 0 ? EBADF : 0; }
static ssize_t l_getrandom(void *buf, size_t n, unsigned flags) {
  arc4random_buf(buf, n);
  return (ssize_t)n;
}
#else

static char *l_strerror_l(int e, locale_t l) { return strerror(e); }  // newlocale's is the host's, and "C"

// bionic's leave the path as it is; glibc's dirname writes into it, and its basename of "a/" is "".
static char *l_dirname(const char *path) {
  static __thread char buf[PATH_MAX];
  const char *end = path ? path + strlen(path) : "";
  if (!path || !*path) return strcpy(buf, ".");
  while (end > path && end[-1] == '/') end--;
  while (end > path && end[-1] != '/') end--;
  if (end == path) return strcpy(buf, *path == '/' ? "/" : ".");
  while (end > path && end[-1] == '/') end--;
  if (end == path) return strcpy(buf, "/");
  if (end - path >= PATH_MAX) {
    errno = ENAMETOOLONG;
    return NULL;
  }
  memcpy(buf, path, (size_t)(end - path));
  buf[end - path] = 0;
  return buf;
}
static char *l_basename(const char *path) {
  static __thread char buf[PATH_MAX];
  if (!path || !*path) return strcpy(buf, ".");
  const char *end = path + strlen(path);
  while (end > path && end[-1] == '/') end--;
  if (end == path) return strcpy(buf, "/");
  const char *start = end;
  while (start > path && start[-1] != '/') start--;
  if (end - start >= PATH_MAX) {
    errno = ENAMETOOLONG;
    return NULL;
  }
  memcpy(buf, start, (size_t)(end - start));
  buf[end - start] = 0;
  return buf;
}

// FNM_NOESCAPE is 1 and FNM_PATHNAME 2 on Android, the other way round in glibc.
static int l_fnmatch(const char *pattern, const char *s, int a) {
  return fnmatch(pattern, s, (a & ~3) | (a & 1 ? FNM_NOESCAPE : 0) | (a & 2 ? FNM_PATHNAME : 0));
}

// bionic's regex_t is BSD's, 32 bytes against glibc's 64, and its regmatch_t has 64-bit offsets. The host's regex_t is
// kept behind re_g, where BSD keeps its own.
typedef struct { int magic; size_t re_nsub; const char *re_endp; regex_t *host; } ARegex;
typedef struct { int64_t so, eo; } AMatch;
_Static_assert(sizeof(ARegex) == 32, "regex_t");
static int l_regcomp(ARegex *a, const char *pattern, int af) {
  if (af & ~15) return REG_BADPAT;  // REG_NOSPEC and REG_PEND, BSD's own
  int f = (af & 1 ? REG_EXTENDED : 0) | (af & 2 ? REG_ICASE : 0) | (af & 4 ? REG_NOSUB : 0) | (af & 8 ? REG_NEWLINE : 0);
  a->host = calloc(1, sizeof *a->host);
  if (!a->host) return REG_ESPACE;
  int r = regcomp(a->host, pattern, f);
  a->re_nsub = r ? 0 : a->host->re_nsub;
  if (r) {
    free(a->host);
    a->host = NULL;
  }
  return r <= REG_BADRPT ? r : r == REG_EEND ? REG_EESCAPE : r == REG_ERPAREN ? REG_EPAREN : REG_ESPACE;
}
static int l_regexec(const ARegex *a, const char *s, size_t n, AMatch *m, int f) {
  if (!a->host) return REG_BADPAT;
  size_t have = a->re_nsub + 1 < n ? a->re_nsub + 1 : n;
  regmatch_t few[16], *h = have > 16 ? malloc(have * sizeof *h) : few;
  if (!h) return REG_ESPACE;
  if (f & REG_STARTEND) h[0] = (regmatch_t){(int)m[0].so, (int)m[0].eo};
  int r = regexec(a->host, s, have, h, f);
  if (!r) {
    for (size_t i = 0; i < n; i++) m[i] = i < have ? (AMatch){h[i].rm_so, h[i].rm_eo} : (AMatch){-1, -1};
  }
  if (h != few) free(h);
  return r;
}
static void l_regfree(ARegex *a) {
  if (a->host) regfree(a->host);
  free(a->host);
  a->host = NULL;
}
static size_t l_regerror(int e, const ARegex *a, char *buf, size_t n) { return regerror(e, a ? a->host : NULL, buf, n); }

#ifdef __x86_64__
// Android's long double is an IEEE quad on x86_64 too, returned in xmm0; glibc's is the x87's.
static long l_lroundl(_Float128 x) { return x > -0x1p63Q - 0.5Q && x < 0x1p63Q - 0.5Q ? lroundf128(x) : LONG_MAX; }
static _Float128 l_strtold(const char *s, char **end) { return strtof128(s, end); }
static _Float128 l_strtold_l(const char *s, char **end, void *l) { return strtof128(s, end); }  // a locale is ignored, as in bionic_wchar.c
static _Float128 l_wcstold(const wchar_t *s, wchar_t **end) { return wcstof128(s, end); }
static _Float128 l_wcstold_l(const wchar_t *s, wchar_t **end, void *l) { return wcstof128(s, end); }
#endif
#endif

typedef struct { const char *name; void *fn; } Entry;
#define E(a, b) {a, (void *)b}
void *libc_lookup(const char *name) {
  static const Entry table[] = {
      E("__sF", bionic_sF),
      E("clearerr", l_clearerr), E("clearerr_unlocked", l_clearerr), E("fclose", l_fclose), E("feof", l_feof), E("feof_unlocked", l_feof),
      E("ferror", l_ferror), E("ferror_unlocked", l_ferror), E("fgetc", l_fgetc), E("getc", l_fgetc), E("fgets", l_fgets),
      E("fgetws", l_fgetws), E("fgetwc", l_fgetwc), E("getwc", l_fgetwc), E("fileno", l_fileno), E("fileno_unlocked", l_fileno), E("fputwc", l_fputwc),
      E("putwc", l_fputwc), E("fputws", l_fputws), E("fread", l_fread), E("getc_unlocked", l_getc_unlocked),
      E("getdelim", l_getdelim), E("getline", l_getline), E("putc", l_fputc), E("putc_unlocked", l_putc_unlocked),
      E("setbuf", l_setbuf), E("setbuffer", l_setbuffer), E("setlinebuf", l_setlinebuf), E("setvbuf", l_setvbuf),
      E("ungetc", l_ungetc), E("ungetwc", l_ungetwc), E("flockfile", l_flockfile), E("funlockfile", l_funlockfile),
      E("ftrylockfile", l_ftrylockfile), E("rewind", l_rewind), E("fseek", l_fseek), E("fseeko", l_fseek), E("fseeko64", l_fseek),
      E("ftell", l_ftell), E("ftello", l_ftell), E("ftello64", l_ftell), E("freopen", l_freopen), E("freopen64", l_freopen),
      E("strerror_r", l_strerror_r), E("pathconf", l_pathconf), E("fpathconf", l_fpathconf), E("isatty", l_isatty), E("localeconv", l_localeconv),
      E("nl_langinfo", l_nl_langinfo), E("nl_langinfo_l", l_nl_langinfo_l), E("glob", l_glob), E("nftw", l_nftw), E("nftw64", l_nftw), E("ftw", l_ftw), E("ftw64", l_ftw), E("fwide", l_fwide),
      E("getpwuid", l_getpwuid), E("getpwuid_r", l_getpwuid_r), E("getpwnam", l_getpwnam), E("getpwnam_r", l_getpwnam_r),
      E("getlogin", l_getlogin), E("getlogin_r", l_getlogin_r), E("getgrouplist", l_getgrouplist),
      E("getgrgid", l_getgrgid), E("getgrgid_r", l_getgrgid_r), E("getgrnam", l_getgrnam), E("getgrnam_r", l_getgrnam_r),
#ifdef __aarch64__
      E("fegetround", l_fegetround), E("fesetround", l_fesetround),
#endif
#if defined __APPLE__ || defined __x86_64__
      E("lroundl", l_lroundl), E("llroundl", l_lroundl), E("ilogb", l_ilogb), E("ilogbf", l_ilogbf),
      E("strtold", l_strtold), E("strtold_l", l_strtold_l), E("wcstold", l_wcstold), E("wcstold_l", l_wcstold_l),
#endif
#ifdef __APPLE__
      E("strerror", l_strerror), E("strerror_l", l_strerror),
      E("fgetpos", l_fgetpos), E("fsetpos", l_fsetpos), E("fgetln", l_fgetln), E("fpurge", l_fpurge), E("fopen", l_fopen), E("popen", l_popen),
      E("gethostname", l_gethostname), E("hsearch", l_hsearch), E("strchrnul", l_strchrnul), E("get_crc_table", l_get_crc_table),
      E("sched_get_priority_max", l_sched_get_priority_max), E("sched_get_priority_min", l_sched_get_priority_min),
      E("sched_getscheduler", l_sched_getscheduler), E("memalign", l_memalign), E("memrchr", l_memrchr), E("reallocarray", l_reallocarray),
      E("posix_fadvise", l_posix_fadvise), E("posix_fadvise64", l_posix_fadvise), E("getrandom", l_getrandom),
      E("ftruncate64", ftruncate), E("truncate64", truncate), E("pread64", pread), E("pwrite64", pwrite),
      // The other names with 64 that were missing imports: on a 64-bit device each is the function without.
      E("fopen64", l_fopen), E("fgetpos64", l_fgetpos), E("fsetpos64", l_fsetpos), E("creat64", creat), E("lockf64", lockf),
      E("mkstemp64", mkstemp), E("mkstemps64", mkstemps), E("tmpfile64", tmpfile), E("preadv64", preadv), E("pwritev64", pwritev),
      E("funopen64", funopen),
#else
      E("strerror_l", l_strerror_l), E("dirname", l_dirname), E("basename", l_basename), E("fnmatch", l_fnmatch),
      E("globfree", l_globfree), E("regcomp", l_regcomp), E("regexec", l_regexec), E("regfree", l_regfree), E("regerror", l_regerror),
#endif
  };
  for (size_t i = 0; i < sizeof table / sizeof table[0]; i++) {
    if (!strcmp(table[i].name, name)) return table[i].fn;
  }
  return NULL;
}
