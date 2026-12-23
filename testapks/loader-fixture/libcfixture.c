// Part of libloaderfixture.so: bionic calls whose structs, constants or calling convention differ from the host C
// library's, so that finding the host's function by name is wrong. Every struct a call fills is followed by guard
// bytes: the host's is often larger than Android's (a statfs of 2168 bytes against 120 on macOS), and the rest of it
// landed on whatever the caller kept next to it. Also the variadic functions (Android passes their arguments in
// registers, macOS on the stack) and dlopen's failures. A device passes all of it. NativeLoaderTest runs it.
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <linux/futex.h>
#include <net/if.h>
#include <netinet/in.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/timerfd.h>
#include <sys/uio.h>
#include <sys/utsname.h>
#include <termios.h>
#include <uchar.h>
#include <unistd.h>
#include <wchar.h>
#include <zlib.h>

static char err[400];
#define FAIL(...) do { snprintf(err, sizeof err, __VA_ARGS__); return err; } while (0)

// The struct, filled with 0xA5 like the bytes after it.
#define GUARDED(T, name) struct { T v; unsigned char after[2600]; } name; memset(&name, 0xA5, sizeof name)
#define INTACT(name) intact(name.after, sizeof name.after)
static int intact(const unsigned char *p, size_t n) {
  for (size_t i = 0; i < n; i++) if (p[i] != 0xA5) return 0;
  return 1;
}

static const char *check_uname(void) {
  GUARDED(struct utsname, u);
  if (uname(&u.v)) FAIL("uname: errno %d", errno);
  if (!INTACT(u)) FAIL("uname wrote past struct utsname");
  if (strcmp(u.v.sysname, "Linux")) FAIL("uname's sysname is \"%.60s\"", u.v.sysname);
#if defined(__aarch64__)
  if (strcmp(u.v.machine, "aarch64")) FAIL("uname's machine is \"%.60s\"", u.v.machine);
#else
  if (strcmp(u.v.machine, "x86_64")) FAIL("uname's machine is \"%.60s\"", u.v.machine);
#endif
  int major = 0, minor = -1;
  if (sscanf(u.v.release, "%d.%d", &major, &minor) != 2 || major < 3) FAIL("uname's release is \"%.60s\"", u.v.release);
  return "ok";
}

static const char *check_statfs(const char *dir) {
  int fd = open(dir, O_RDONLY | O_DIRECTORY);
  if (fd < 0) FAIL("open(%s): errno %d", dir, errno);
#define SAME(what, call, T)                                                                                       \
  do {                                                                                                            \
    GUARDED(T, s);                                                                                                \
    if (call) FAIL(what ": errno %d", errno);                                                                     \
    if (!INTACT(s)) FAIL(what " wrote past its struct");                                                          \
    if (s.v.f_bsize < 512 || s.v.f_bsize > (1 << 24) || s.v.f_frsize < 512 || s.v.f_frsize > (1 << 24))           \
      FAIL(what ": f_bsize %lu, f_frsize %lu", (unsigned long)s.v.f_bsize, (unsigned long)s.v.f_frsize);           \
    if (s.v.f_blocks * s.v.f_frsize < (1u << 24) || s.v.f_bavail > s.v.f_blocks || s.v.f_bfree > s.v.f_blocks)     \
      FAIL(what ": %lu blocks, %lu free", (unsigned long)s.v.f_blocks, (unsigned long)s.v.f_bfree);                \
  } while (0)
  SAME("statfs", statfs(dir, &s.v), struct statfs);
  SAME("statfs64", statfs64(dir, &s.v), struct statfs64);
  SAME("fstatfs", fstatfs(fd, &s.v), struct statfs);
  SAME("fstatfs64", fstatfs64(fd, &s.v), struct statfs64);
  SAME("statvfs", statvfs(dir, &s.v), struct statvfs);
  SAME("statvfs64", statvfs64(dir, &s.v), struct statvfs64);
  SAME("fstatvfs", fstatvfs(fd, &s.v), struct statvfs);
  SAME("fstatvfs64", fstatvfs64(fd, &s.v), struct statvfs64);
  struct statvfs v;
  if (statvfs(dir, &v) || v.f_namemax != 255) FAIL("statvfs: f_namemax %lu", v.f_namemax);
  errno = 0;
  if (statfs("/no/such/folder", &(struct statfs){0}) != -1 || errno != ENOENT) FAIL("statfs of no folder: errno %d", errno);
  close(fd);
  return "ok";
}

static const char *check_times(void) {
  GUARDED(struct timeval, t);
  if (gettimeofday(&t.v, NULL)) FAIL("gettimeofday: errno %d", errno);
  if (!INTACT(t)) FAIL("gettimeofday wrote past struct timeval");
  if (t.v.tv_usec < 0 || t.v.tv_usec >= 1000000) FAIL("gettimeofday gave %ld microseconds", (long)t.v.tv_usec);
  if (t.v.tv_sec < 1600000000) FAIL("gettimeofday gave %ld seconds", (long)t.v.tv_sec);
  GUARDED(struct rusage, r);
  if (getrusage(RUSAGE_SELF, &r.v)) FAIL("getrusage: errno %d", errno);
  if (!INTACT(r)) FAIL("getrusage wrote past struct rusage");
  if (r.v.ru_utime.tv_usec < 0 || r.v.ru_utime.tv_usec >= 1000000) FAIL("getrusage: ru_utime %ld us", (long)r.v.ru_utime.tv_usec);
  // Kilobytes on Linux, bytes on macOS.
  if (r.v.ru_maxrss < 1024 || r.v.ru_maxrss > 64L << 20) FAIL("getrusage: ru_maxrss %ld kB", r.v.ru_maxrss);
  return "ok";
}

// errno set to 0 and read through one pointer around a call, as the compiler does with __errno()'s answer (the function
// is const): a failure has to reach that copy.
static const char *check_socket_errno(void) {
  int *volatile where = &errno;
  int sv[2];
  char b[8];
  if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK, 0, sv)) FAIL("socketpair: errno %d", errno);
#define FAILS(call, want) *where = 0; if ((call) != -1 || *where != (want)) FAIL(#call ": errno %d, not %d", *where, want)
  FAILS(recv(sv[0], b, sizeof b, 0), EAGAIN);
  FAILS(recvfrom(sv[0], b, sizeof b, 0, NULL, NULL), EAGAIN);
  struct iovec part = {b, sizeof b};
  FAILS(recvmsg(sv[0], &(struct msghdr){.msg_iov = &part, .msg_iovlen = 1}, 0), EAGAIN);
  FAILS(read(sv[0], b, sizeof b), EAGAIN);
  FAILS(connect(-1, (struct sockaddr *)&(struct sockaddr_in){.sin_family = AF_INET}, sizeof(struct sockaddr_in)), EBADF);
  FAILS(accept(-1, NULL, NULL), EBADF);
  FAILS(send(-1, b, 1, 0), EBADF);
  FAILS(sendmsg(-1, &(struct msghdr){.msg_iov = &part, .msg_iovlen = 1}, 0), EBADF);
  FAILS(write(-1, b, 1), EBADF);
  FAILS(getsockopt(-1, SOL_SOCKET, SO_ERROR, b, &(socklen_t){4}), EBADF);
  FAILS(getpeername(-1, (struct sockaddr *)&(struct sockaddr_storage){0}, &(socklen_t){sizeof(struct sockaddr_storage)}), EBADF);
  struct ifreq none = {.ifr_name = "nosuch0"};
  FAILS(ioctl(sv[0], SIOCGIFINDEX, &none), ENODEV);
  int timer = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK), epoll = epoll_create1(0);
  uint64_t expired;
  if (timer < 0 || epoll < 0) FAIL("timerfd_create, epoll_create1: errno %d", errno);
  FAILS(read(timer, &expired, sizeof expired), EAGAIN);
  FAILS(close(-1), EBADF);  // with an epoll instance open, which looks up every fd that closes
#undef FAILS
  close(timer);
  close(epoll);
  close(sv[0]);
  close(sv[1]);
  return "ok";
}

static const char *check_termios(void) {
  int p[2];
  if (pipe(p)) FAIL("pipe failed");
  GUARDED(struct termios, t);
  errno = 0;
  if (tcgetattr(p[0], &t.v) != -1 || errno != ENOTTY) FAIL("tcgetattr on a pipe: errno %d", errno);
  if (!INTACT(t)) FAIL("tcgetattr wrote past struct termios");
  tcgetattr(0, &t.v);  // a terminal here when apksim runs in one
  if (!INTACT(t)) FAIL("tcgetattr(0) wrote past struct termios");
  errno = 0;
  if (tcgetattr(-1, &t.v) != -1 || errno != EBADF) FAIL("tcgetattr(-1): errno %d", errno);
  close(p[0]);
  close(p[1]);
  return "ok";
}

static const char *check_sigaltstack(void) {
  GUARDED(stack_t, old);
  if (sigaltstack(NULL, &old.v)) FAIL("sigaltstack(NULL): errno %d", errno);
  if (!INTACT(old)) FAIL("sigaltstack wrote past stack_t");
  if (old.v.ss_flags & ~(SS_DISABLE | SS_ONSTACK)) FAIL("sigaltstack: ss_flags %#x", old.v.ss_flags);
  static char stack[65536];
  stack_t ss = {.ss_sp = stack, .ss_size = sizeof stack}, now;
  if (sigaltstack(&ss, NULL)) FAIL("sigaltstack(64 KB): errno %d", errno);
  if (sigaltstack(NULL, &now) || now.ss_sp != stack || now.ss_size != sizeof stack || now.ss_flags) FAIL("the stack set is not the one reported");
  errno = 0;
  ss.ss_size = 16;
  if (sigaltstack(&ss, NULL) != -1 || errno != ENOMEM) FAIL("a 16-byte stack: errno %d", errno);
  if (sigaltstack(&old.v, NULL)) FAIL("sigaltstack (restore): errno %d", errno);
  if (sigaltstack(NULL, &now) || (now.ss_flags & SS_DISABLE) != (old.v.ss_flags & SS_DISABLE)) FAIL("the old stack was not restored");
  return "ok";
}

static const char *check_rlimits(void) {
  GUARDED(struct rlimit, files);
  if (getrlimit(RLIMIT_NOFILE, &files.v)) FAIL("getrlimit(NOFILE): errno %d", errno);
  if (!INTACT(files)) FAIL("getrlimit wrote past struct rlimit");
  if (files.v.rlim_cur < 64 || files.v.rlim_cur != (rlim_t)sysconf(_SC_OPEN_MAX))
    FAIL("getrlimit(NOFILE) is %lu, sysconf(_SC_OPEN_MAX) %ld", (unsigned long)files.v.rlim_cur, sysconf(_SC_OPEN_MAX));
  struct rlimit same = files.v, again;
  if (setrlimit(RLIMIT_NOFILE, &same)) FAIL("setrlimit(NOFILE) to itself: errno %d", errno);
  if (prlimit(0, RLIMIT_NOFILE, NULL, &again)) FAIL("prlimit(NOFILE): errno %d", errno);
  if (again.rlim_cur != files.v.rlim_cur) FAIL("prlimit(NOFILE) is %lu", (unsigned long)again.rlim_cur);
  struct rlimit as;
  if (getrlimit(RLIMIT_AS, &as)) FAIL("getrlimit(AS): errno %d", errno);
  // No limit, unless the container or shell this runs in has one; macOS's own RLIM_INFINITY is another number.
  if (as.rlim_cur == 0x7fffffffffffffffUL) FAIL("getrlimit(AS) is macOS's RLIM_INFINITY");
  errno = 0;
  if (getrlimit(99, &as) != -1 || errno != EINVAL) FAIL("getrlimit(99): errno %d", errno);
  return "ok";
}

static const char *check_multibyte(void) {
  // "a", e acute, the euro sign, an emoji outside the BMP.
  static const char text[] = "a\xc3\xa9\xe2\x82\xac\xf0\x9f\x98\x80";
  static const wchar_t wide[] = {'a', 0xe9, 0x20ac, 0x1f600, 0};
  GUARDED(mbstate_t, st);
  memset(&st.v, 0, sizeof st.v);
  const char *p = text;
  for (int i = 0; i < 4; i++) {
    wchar_t c = 0;
    size_t n = mbrtowc(&c, p, strlen(p), &st.v);
    if (n != (size_t)(i + 1) || c != wide[i]) FAIL("mbrtowc %d: %zd, U+%04x", i, n, c);
    p += n;
  }
  // A character a byte at a time: the state holds what came before.
  wchar_t c = 0;
  if (mbrtowc(&c, "\xe2", 1, &st.v) != (size_t)-2 || mbsinit(&st.v)) FAIL("mbrtowc of the first of three bytes");
  if (mbrtowc(&c, "\x82", 1, &st.v) != (size_t)-2) FAIL("mbrtowc of the second of three bytes");
  if (mbrtowc(&c, "\xac", 1, &st.v) != 1 || c != 0x20ac || !mbsinit(&st.v)) FAIL("mbrtowc of the third byte: U+%04x", c);
  errno = 0;
  if (mbrtowc(&c, "\xff", 1, &st.v) != (size_t)-1 || errno != EILSEQ) FAIL("mbrtowc of 0xff: errno %d", errno);
  memset(&st.v, 0, sizeof st.v);
  if (mbrtowc(&c, "\xc0\x80", 2, &st.v) != (size_t)-1) FAIL("mbrtowc took an overlong NUL");
  memset(&st.v, 0, sizeof st.v);
  if (mbrlen(text + 1, 8, &st.v) != 2) FAIL("mbrlen");
  if (mbrtowc(&c, "", 1, &st.v) != 0 || c != 0) FAIL("mbrtowc of NUL");
  wchar_t out[16];
  const char *src = text;
  if (mbsrtowcs(NULL, &src, 0, &st.v) != 4 || src != text) FAIL("mbsrtowcs(NULL) counts wrong");
  if (mbsrtowcs(out, &src, 16, &st.v) != 4 || src || wmemcmp(out, wide, 5)) FAIL("mbsrtowcs");
  src = text;
  if (mbsnrtowcs(out, &src, 4, 16, &st.v) != 2 || out[1] != 0xe9) FAIL("mbsnrtowcs of four bytes");
  memset(&st.v, 0, sizeof st.v);
  char mb[16];
  if (wcrtomb(mb, 0x20ac, &st.v) != 3 || memcmp(mb, "\xe2\x82\xac", 3)) FAIL("wcrtomb");
  errno = 0;
  if (wcrtomb(mb, 0x110000, &st.v) != (size_t)-1 || errno != EILSEQ) FAIL("wcrtomb past Unicode: errno %d", errno);
  const wchar_t *wsrc = wide;
  if (wcsrtombs(NULL, &wsrc, 0, &st.v) != 10) FAIL("wcsrtombs(NULL) counts wrong");
  if (wcsrtombs(mb, &wsrc, sizeof mb, &st.v) != 10 || wsrc || strcmp(mb, text)) FAIL("wcsrtombs");
  wsrc = wide;
  if (wcsrtombs(mb, &wsrc, 5, &st.v) != 3 || wsrc != wide + 2) FAIL("wcsrtombs into five bytes");
  wsrc = wide;
  if (wcsnrtombs(mb, &wsrc, 2, sizeof mb, &st.v) != 3) FAIL("wcsnrtombs of two");
  char16_t u16[2] = {0, 0};
  if (mbrtoc16(&u16[0], text + 6, 4, &st.v) != 4 || mbrtoc16(&u16[1], "x", 1, &st.v) != (size_t)-3 || u16[0] != 0xd83d || u16[1] != 0xde00)
    FAIL("mbrtoc16 gave %04x %04x", u16[0], u16[1]);
  size_t first = c16rtomb(mb, 0xd83d, &st.v);
  if (first != 0 || c16rtomb(mb, 0xde00, &st.v) != 4 || memcmp(mb, text + 6, 4)) FAIL("c16rtomb");
  char32_t u32 = 0;
  if (mbrtoc32(&u32, text + 6, 4, &st.v) != 4 || u32 != 0x1f600) FAIL("mbrtoc32");
  if (c32rtomb(mb, 0xe9, &st.v) != 2) FAIL("c32rtomb");
  if (!INTACT(st)) FAIL("a multibyte function wrote past mbstate_t");
  if (mbstowcs(out, text, 16) != 4 || wcstombs(mb, wide, sizeof mb) != 10) FAIL("mbstowcs, wcstombs");
  if (mbtowc(&c, text + 3, 3) != 3 || c != 0x20ac || wctomb(mb, 0xe9) != 2) FAIL("mbtowc, wctomb");
  return "ok";
}

static const char *check_files(const char *dir) {
  char a[512], b[512];
  snprintf(a, sizeof a, "%s/libcfixture", dir);
  snprintf(b, sizeof b, "%s/libcfixture/file", dir);
  unlink(b);
  rmdir(a);
  int at = open(dir, O_RDONLY | O_DIRECTORY);
  if (at < 0) FAIL("open(%s): errno %d", dir, errno);
  if (mkdirat(at, "libcfixture", 0700)) FAIL("mkdirat: errno %d", errno);
  int fd = openat(at, "libcfixture/file", O_RDWR | O_CREAT, 0600);
  if (fd < 0) FAIL("openat: errno %d", errno);
  // Writes that msync(MS_SYNC) must keep: Linux's 4 is macOS's MS_KILLPAGES.
  size_t page = (size_t)sysconf(_SC_PAGESIZE);
  if (ftruncate(fd, (off_t)page)) FAIL("ftruncate: errno %d", errno);
  char *m = mmap(NULL, page, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if (m == MAP_FAILED) FAIL("mmap: errno %d", errno);
  memset(m, 'x', page);
  if (msync(m, page, MS_SYNC)) FAIL("msync(MS_SYNC): errno %d", errno);
  if (m[0] != 'x' || m[page - 1] != 'x') FAIL("msync(MS_SYNC) lost the mapping's writes");
  char back = 0;
  if (pread(fd, &back, 1, (off_t)page - 1) != 1 || back != 'x') FAIL("msync(MS_SYNC) did not reach the file");
  errno = 0;
  if (msync(m, page, MS_SYNC | MS_ASYNC) != -1 || errno != EINVAL) FAIL("msync(MS_SYNC|MS_ASYNC): errno %d", errno);
  munmap(m, page);
  // utimensat's UTIME_OMIT and UTIME_NOW have other values on macOS, as AT_FDCWD has.
  struct timespec set[2] = {{1000, 0}, {2000, 0}}, omit[2] = {{0, UTIME_OMIT}, {3000, 0}};
  struct stat s;
  if (utimensat(AT_FDCWD, b, set, 0) || utimensat(at, "libcfixture/file", omit, 0)) FAIL("utimensat: errno %d", errno);
  if (stat(b, &s) || s.st_mtim.tv_sec != 3000) FAIL("utimensat set mtime to %ld", (long)s.st_mtim.tv_sec);
  struct timespec now[2] = {{0, UTIME_OMIT}, {0, UTIME_NOW}};
  if (futimens(fd, now) || fstat(fd, &s) || s.st_mtim.tv_sec < 1600000000) FAIL("futimens(UTIME_NOW) set mtime to %ld", (long)s.st_mtim.tv_sec);
  close(fd);
  if (faccessat(at, "libcfixture/file", R_OK, 0)) FAIL("faccessat: errno %d", errno);
  // AT_FDCWD is -100 here and -2 on macOS: a relative path is where that shows.
  errno = 0;
  if (faccessat(AT_FDCWD, "no-such-file-here", F_OK, 0) != -1 || errno != ENOENT) FAIL("faccessat(AT_FDCWD): errno %d", errno);
  errno = 0;
  if (unlinkat(AT_FDCWD, "no-such-file-here", 0) != -1 || errno != ENOENT) FAIL("unlinkat(AT_FDCWD): errno %d", errno);
  errno = 0;
  if (unlinkat(at, "libcfixture", AT_REMOVEDIR) != -1 || (errno != ENOTEMPTY && errno != EEXIST)) FAIL("unlinkat of a full folder: errno %d", errno);
  if (unlinkat(at, "libcfixture/file", 0)) FAIL("unlinkat(file): errno %d", errno);
  if (unlinkat(at, "libcfixture", AT_REMOVEDIR)) FAIL("unlinkat(AT_REMOVEDIR): errno %d", errno);
  if (!access(a, F_OK)) FAIL("unlinkat(AT_REMOVEDIR) left the folder");
  close(at);
  return "ok";
}

// A folder read every way there is, and the names with 64 (a Flutter app's Realm lists its folder with readdir64, which
// nothing implemented): on a 64-bit device each is the function without, with the same dirent.
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"  // readdir_r, which old code still calls
static int only_fruit(const struct dirent *e) { return e->d_name[0] != '.' && strcmp(e->d_name, "skipped"); }
static int only_fruit64(const struct dirent64 *e) { return only_fruit((const struct dirent *)e); }
static const char *check_folders(const char *dir) {
  static const char *const fruit[] = {"apple", "banana", "cherry"};
  char d[512], f[600];
  snprintf(d, sizeof d, "%s/libcfixture.folders", dir);
  mkdir(d, 0700);
  for (int i = 2; i >= 0; i--) {
    snprintf(f, sizeof f, "%s/%s", d, fruit[i]);
    int fd = creat64(f, 0600);
    if (fd < 0) FAIL("creat64(%s): errno %d", f, errno);
    close(fd);
  }
  snprintf(f, sizeof f, "%s/skipped", d);
  close(creat(f, 0600));
  if (sizeof(struct dirent) != 280 || sizeof(struct dirent64) != 280) FAIL("a dirent of %zu bytes", sizeof(struct dirent));

  DIR *o = opendir(d);
  if (!o) FAIL("opendir(%s): errno %d", d, errno);
  int seen = 0, files = 0;
  for (struct dirent64 *e; (e = readdir64(o));) {
    for (int i = 0; i < 3; i++) {
      if (!strcmp(e->d_name, fruit[i])) seen |= 1 << i, files += e->d_type == DT_REG && e->d_reclen >= 24 && e->d_ino != 0;
    }
  }
  if (seen != 7 || files != 3) FAIL("readdir64 saw %d, %d of them files with a size and a number", seen, files);
  rewinddir(o);
  struct { struct dirent e; char guard[16]; } one;
  struct { struct dirent64 e; char guard[16]; } one64;
  memset(one.guard, 0x5a, sizeof one.guard), memset(one64.guard, 0x5a, sizeof one64.guard);
  struct dirent *r;
  struct dirent64 *r64;
  int count = 0, rc;
  seen = 0;
  while (!(rc = count % 2 ? readdir_r(o, &one.e, &r) : readdir64_r(o, &one64.e, &r64)) && (count % 2 ? (void *)r : (void *)r64)) {
    const char *name = count % 2 ? r->d_name : r64->d_name;
    if (count % 2 ? r != &one.e : r64 != &one64.e) FAIL("readdir_r answered with another dirent than the caller's");
    for (int i = 0; i < 3; i++) seen |= !strcmp(name, fruit[i]) << i;
    count++;
  }
  if (rc || seen != 7 || count != 6) FAIL("readdir_r and readdir64_r: %d, saw %d in %d entries", rc, seen, count);
  for (int i = 0; i < 16; i++) {
    if (one.guard[i] != 0x5a || one64.guard[i] != 0x5a) FAIL("readdir_r wrote past the dirent");
  }
  closedir(o);

  struct dirent **list = NULL;
  int n = scandir(d, &list, only_fruit, alphasort);
  if (n != 3) FAIL("scandir: %d entries, errno %d", n, errno);
  for (int i = 0; i < 3; i++) {
    if (strcmp(list[i]->d_name, fruit[i]) || list[i]->d_type != DT_REG) FAIL("scandir with alphasort: entry %d is %s", i, list[i]->d_name);
    free(list[i]);
  }
  free(list);
  struct dirent64 **list64 = NULL;
  if ((n = scandir64(d, &list64, only_fruit64, alphasort64)) != 3 || strcmp(list64[2]->d_name, "cherry")) FAIL("scandir64: %d entries", n);
  for (int i = 0; i < n; i++) free(list64[i]);
  free(list64);
  if ((n = scandir(d, &list, NULL, NULL)) != 6) FAIL("scandir of everything: %d entries", n);  // ".", ".." and four files
  for (int i = 0; i < n; i++) free(list[i]);
  free(list);
  int at = open(dir, O_RDONLY | O_DIRECTORY);
  if ((n = scandirat(at, "libcfixture.folders", &list, only_fruit, alphasort)) != 3 || strcmp(list[0]->d_name, "apple")) FAIL("scandirat: %d entries, errno %d", n, errno);
  for (int i = 0; i < n; i++) free(list[i]);
  free(list);
  if ((n = scandirat64(at, "libcfixture.folders", &list64, only_fruit64, alphasort64)) != 3) FAIL("scandirat64: %d entries", n);
  for (int i = 0; i < n; i++) free(list64[i]);
  free(list64);
  close(at);
  errno = 0;
  snprintf(f, sizeof f, "%s/none", d);
  if (scandir(f, &list, NULL, NULL) != -1 || errno != ENOENT) FAIL("scandir of no folder: errno %d", errno);

  // The files' own names with 64.
  snprintf(f, sizeof f, "%s/apple", d);
  FILE *w = fopen64(f, "w+");
  if (!w) FAIL("fopen64(%s): errno %d", f, errno);
  fpos64_t at64;
  if (fputs("apksim", w) < 0 || fgetpos64(w, &at64) || fputs(" more", w) < 0 || fsetpos64(w, &at64) || ftello64(w) != 6) FAIL("fgetpos64 and fsetpos64");
  fclose(w);
  int fd = open64(f, O_RDWR);
  char a[4] = "", b[4] = "";
  struct iovec two[2] = {{a, 3}, {b, 3}};
  if (preadv64(fd, two, 2, 0) != 6 || memcmp(a, "apk", 3) || memcmp(b, "sim", 3)) FAIL("preadv64 read %.3s%.3s", a, b);
  struct iovec back[2] = {{"SIM", 3}, {"APK", 3}};
  if (pwritev64(fd, back, 2, 0) != 6 || pread64(fd, a, 3, 3) != 3 || memcmp(a, "APK", 3)) FAIL("pwritev64");
  if (lockf64(fd, F_TLOCK, 0) || lockf64(fd, F_ULOCK, 0)) FAIL("lockf64: errno %d", errno);
  close(fd);
  snprintf(f, sizeof f, "%s/tmpXXXXXX", d);
  if ((fd = mkstemp64(f)) < 0 || write(fd, "x", 1) != 1) FAIL("mkstemp64: errno %d", errno);
  close(fd), unlink(f);
  snprintf(f, sizeof f, "%s/tmpXXXXXX.txt", d);
  if ((fd = mkstemps64(f, 4)) < 0 || strcmp(f + strlen(f) - 4, ".txt")) FAIL("mkstemps64: errno %d", errno);
  close(fd), unlink(f);
  if (!(w = tmpfile64())) FAIL("tmpfile64: errno %d", errno);
  if (fputs("apksim", w) < 0 || fseeko64(w, 0, SEEK_SET) || fgetc(w) != 'a') FAIL("tmpfile64 kept nothing");
  fclose(w);
  for (int i = 0; i < 3; i++) snprintf(f, sizeof f, "%s/%s", d, fruit[i]), unlink(f);
  snprintf(f, sizeof f, "%s/skipped", d), unlink(f);
  if (rmdir(d)) FAIL("rmdir(%s): errno %d", d, errno);
  return "ok";
}
#pragma clang diagnostic pop

// Another thread's record past the room being set aside, which must still be there after: fallocate never shortens a file.
static struct { int fd; atomic_int go, done; } room_race;
static void *room_writer(void *rounds) {
  for (int i = 1; i <= (int)(intptr_t)rounds; i++) {
    while (atomic_load(&room_race.go) < i) sched_yield();
    for (volatile int k = i * 37 % 4000; k > 0; k--) {}
    pwrite(room_race.fd, "room", 4, 1 << 20);
    atomic_store(&room_race.done, i);
  }
  return NULL;
}

// Room set aside for a file that is mapped and written to after (Realm, issue 1179): posix_fallocate, whose error is its
// answer, and fallocate.
static const char *check_room(const char *dir) {
  char f[512], b[8];
  struct stat s;
  snprintf(f, sizeof f, "%s/libcfixture.room", dir);
  int fd = open(f, O_RDWR | O_CREAT | O_TRUNC, 0600);
  if (fd < 0) FAIL("open(%s): errno %d", f, errno);
  unlink(f);
  if (write(fd, "apksim", 6) != 6) FAIL("write: errno %d", errno);
  errno = 77;
  int r = posix_fallocate(fd, 0, 1 << 20);
  if (r || errno != 77) FAIL("posix_fallocate(0, 1 MB): %d, errno %d", r, errno);
  if (fstat(fd, &s) || s.st_size != 1 << 20 || s.st_blocks * 512 < 1 << 20) FAIL("then the file has %ld bytes and %ld blocks", (long)s.st_size, (long)s.st_blocks);
  memset(b, 9, sizeof b);
  if (pread(fd, b, 8, 0) != 8 || memcmp(b, "apksim\0\0", 8) || pread(fd, b, 1, (1 << 20) - 1) != 1 || b[0]) FAIL("what was in the file is not, or what is new is not 0");
  if ((r = posix_fallocate64(fd, 4096, 4096)) || fstat(fd, &s) || s.st_size != 1 << 20) FAIL("posix_fallocate64 inside the file: %d, %ld bytes", r, (long)s.st_size);
  if ((r = posix_fallocate(fd, 1 << 20, 100)) || fstat(fd, &s) || s.st_size != (1 << 20) + 100) FAIL("posix_fallocate past the end: %d, %ld bytes", r, (long)s.st_size);
  if (fallocate(fd, FALLOC_FL_KEEP_SIZE, 0, 2 << 20) || fstat(fd, &s) || s.st_size != (1 << 20) + 100) FAIL("fallocate(KEEP_SIZE): errno %d, %ld bytes", errno, (long)s.st_size);
  if (fallocate64(fd, 0, 0, 2 << 20) || fstat(fd, &s) || s.st_size != 2 << 20) FAIL("fallocate64: errno %d, %ld bytes", errno, (long)s.st_size);
  if (syscall(SYS_fallocate, fd, 0, (off_t)0, (off_t)(2 << 20) + 1) || fstat(fd, &s) || s.st_size != (2 << 20) + 1) FAIL("SYS_fallocate: errno %d, %ld bytes", errno, (long)s.st_size);
  int p[2], ro = open("/dev/null", O_RDONLY);
  if (ro < 0 || pipe(p)) FAIL("open or pipe: errno %d", errno);
  if ((r = posix_fallocate(fd, 0, 0)) != EINVAL || (r = posix_fallocate(fd, -1, 5)) != EINVAL) FAIL("posix_fallocate of nothing: %d", r);
  if ((r = posix_fallocate(-1, 0, 5)) != EBADF || (r = posix_fallocate(ro, 0, 5)) != EBADF) FAIL("posix_fallocate of a file that is not open, or to read: %d", r);
  if ((r = posix_fallocate(p[1], 0, 5)) != ESPIPE) FAIL("posix_fallocate of a pipe: %d", r);
  errno = 0;
  if (fallocate(fd, 0, 0, INT64_MAX) != -1 || (errno != EFBIG && errno != ENOSPC)) FAIL("fallocate of too much: errno %d", errno);
  if (fstat(fd, &s) || s.st_size != (2 << 20) + 1) FAIL("a call that failed left %ld bytes", (long)s.st_size);
  close(fd), close(ro), close(p[0]), close(p[1]);
  enum { ROUNDS = 1000 };
  pthread_t t;
  int lost = 0, failed = 0;
  atomic_store(&room_race.go, 0), atomic_store(&room_race.done, 0);
  if ((room_race.fd = open(f, O_RDWR | O_CREAT | O_TRUNC, 0600)) < 0) FAIL("open(%s): errno %d", f, errno);
  unlink(f);
  if (pthread_create(&t, NULL, room_writer, (void *)(intptr_t)ROUNDS)) FAIL("pthread_create");
  for (int i = 1; i <= ROUNDS; i++) {
    failed += ftruncate(room_race.fd, 0) != 0;
    atomic_store(&room_race.go, i);
    failed += posix_fallocate(room_race.fd, 0, 1 << 20) != 0;
    while (atomic_load(&room_race.done) < i) sched_yield();
    lost += pread(room_race.fd, b, 4, 1 << 20) != 4 || memcmp(b, "room", 4);
  }
  pthread_join(t, NULL);
  close(room_race.fd);
  if (lost || failed) FAIL("posix_fallocate cut off what another thread wrote past it %d times of %d, and %d calls failed", lost, ROUNDS, failed);
  // The room for a file opened to append to is where it was asked for too.
  if ((fd = open(f, O_RDWR | O_CREAT | O_TRUNC | O_APPEND, 0600)) < 0) FAIL("open(%s): errno %d", f, errno);
  unlink(f);
  if (write(fd, "apksim", 6) != 6 || (r = posix_fallocate(fd, 0, 4096)) || fstat(fd, &s) || s.st_size != 4096) FAIL("posix_fallocate of a file to append to: %d, %ld bytes", r, (long)s.st_size);
  close(fd);
  return "ok";
}

static void on_signal(int sig) { (void)sig; }
static const char *check_signals(void) {
  if (kill(getpid(), 0)) FAIL("kill(self, 0): errno %d", errno);
  struct sigaction sa = {.sa_handler = on_signal}, old;
  if (sigaction(SIGUSR1, &sa, &old)) FAIL("sigaction: errno %d", errno);
  // SIGUSR1 is 10 here, which macOS calls SIGBUS.
  if (raise(SIGUSR1) || kill(getpid(), SIGUSR1) || pthread_kill(pthread_self(), SIGUSR1)) FAIL("raising SIGUSR1 failed: errno %d", errno);
  sigaction(SIGUSR1, &old, NULL);
  if (raise(SIGCHLD)) FAIL("raise(SIGCHLD) failed");  // 17, macOS's SIGSTOP; ignored by default
  if (tgkill(getpid(), gettid(), 0)) FAIL("tgkill(0): errno %d", errno);
  errno = 0;
  if (tgkill(getpid(), gettid(), 99) != -1 || errno != EINVAL) FAIL("tgkill(99): errno %d", errno);
  if (pthread_kill(pthread_self(), 99) != EINVAL) FAIL("pthread_kill(99) was not EINVAL");
  // The real-time signals: bionic keeps the first for itself (seven in Android 5, ten in Android 16), glibc two.
  int first = SIGRTMIN, last = SIGRTMAX;
  if (first < 32 + 7 || first > 48 || last != 64) FAIL("SIGRTMIN is %d, SIGRTMAX %d", first, last);
  sigset_t set;
  sigemptyset(&set);
  if (sigaddset(&set, first) || sigaddset(&set, last) || !sigismember(&set, first) || !sigismember(&set, last) || sigismember(&set, first + 1)) FAIL("sigaddset(SIGRTMIN, SIGRTMAX)");
  if (sigaction(first, &sa, &old) || old.sa_handler != SIG_DFL) FAIL("sigaction(SIGRTMIN): errno %d", errno);
  int r = pthread_kill(pthread_self(), first);
  if (r || raise(first) || tgkill(getpid(), gettid(), first)) FAIL("sending SIGRTMIN with a handler set: %d, errno %d", r, errno);
  sigaction(first, &old, NULL);
  return "ok";
}

static int call_vswprintf(wchar_t *out, size_t n, const wchar_t *f, ...) {
  va_list v;
  va_start(v, f);
  int r = vswprintf(out, n, f, v);
  va_end(v);
  return r;
}
static int call_vdprintf(int fd, const char *f, ...) {
  va_list v;
  va_start(v, f);
  int r = vdprintf(fd, f, v);
  va_end(v);
  return r;
}

#pragma clang diagnostic ignored "-Wformat-truncation"
static const char *check_variadics(const char *dir) {
  wchar_t w[64];
  // More arguments than registers, integers and doubles mixed.
  int n = swprintf(w, 64, L"%d %s %ls %.2f %c %d %d %d %.1f", 7, "narrow", L"wide_", 1.5, 'z', 2, 3, 4, 9.25);
  if (n != 31 || wcscmp(w, L"7 narrow wide_ 1.50 z 2 3 4 9.2")) FAIL("swprintf gave %d characters", n);
  if (call_vswprintf(w, 64, L"%5d|%-4ls|%06.2f", 42, L"w", 3.14159) != 17 || wcscmp(w, L"   42|w   |003.14")) FAIL("vswprintf");
  if (swprintf(w, 4, L"%d", 12345) != -1) FAIL("swprintf into a short buffer was not -1");
  char s[700];
  char raw[4] = {'a', 'b', 'c', 'd'};  // no NUL: the precision bounds the read
  if (snprintf(s, sizeof s, "%.*s|%-6.3s|", 4, raw, raw) != 12 || strcmp(s, "abcd|abc   |")) FAIL("snprintf(%%.*s) gave \"%s\"", s);
  char *heap = NULL;
  if (asprintf(&heap, "%s-%d-%.3f", "asprintf", 5, 0.125) != 16 || !heap || strcmp(heap, "asprintf-5-0.125")) FAIL("asprintf gave \"%.60s\"", heap ? heap : "(null)");
  free(heap);
  int p[2];
  if (pipe(p)) FAIL("pipe failed");
  if (dprintf(p[1], "%s %d;", "dprintf", 11) != 11) FAIL("dprintf");
  if (call_vdprintf(p[1], "%s %.1f", "vdprintf", 2.5) != 12) FAIL("vdprintf");
  memset(s, 0, sizeof s);
  if (read(p[0], s, sizeof s) != 23 || strcmp(s, "dprintf 11;vdprintf 2.5")) FAIL("dprintf wrote \"%s\"", s);
  close(p[0]);
  close(p[1]);
  int a = 0, b = 0;
  wchar_t word[16];
  if (swscanf(L"12 euro 0x1f", L"%d %15ls %x", &a, word, &b) != 3 || a != 12 || b != 31 || wcscmp(word, L"euro")) FAIL("swscanf read %d and %d", a, b);
  char path[512];
  snprintf(path, sizeof path, "%s/libcfixture.txt", dir);
  FILE *f = fopen(path, "w+e");
  if (!f) FAIL("fopen: errno %d", errno);
  // Longer than any fixed buffer a formatter might use.
  static char big[9001];
  memset(big, 'b', 9000);
  if (fprintf(f, "%s", big) != 9000 || fflush(f) || ftell(f) != 9000) FAIL("fprintf of 9000 characters wrote %ld", ftell(f));
  fclose(f);
  f = fopen(path, "we");
  if (!f || fwprintf(f, L"%ls %d", L"w", 77) != 4) FAIL("fwprintf");
  fclose(f);
  memset(s, 0, sizeof s);
  f = fopen(path, "re");
  if (!f || !fgets(s, sizeof s, f) || strcmp(s, "w 77")) FAIL("fwprintf wrote \"%s\"", s);
  fclose(f);
  gzFile z = gzopen(path, "wb");
  if (!z || gzprintf(z, "%s:%d:%.1f", "gz", 3, 4.5) != 8) FAIL("gzprintf");
  gzclose(z);
  memset(s, 0, sizeof s);
  z = gzopen(path, "rb");
  if (!z || gzread(z, s, 64) != 8 || strcmp(s, "gz:3:4.5")) FAIL("gzprintf wrote \"%s\"", s);
  gzclose(z);
  unlink(path);
  errno = 0;
  if (execl("/no/such/program", "program", "one", "two", (char *)NULL) != -1 || errno != ENOENT) FAIL("execl: errno %d", errno);
  return "ok";
}

// Characters past ASCII through %ls and %lc: Android's locale is always UTF-8.
static const char *check_wide_text(void) {
  wchar_t w[16], word[16];
  char s[700];
  if (swprintf(w, 16, L"%4ls|%s", L"\u20ac", "\xc3\xa9") != 6 || wcscmp(w, L"   \u20ac|\u00e9")) FAIL("swprintf(%%ls, %%s)");
  if (snprintf(s, sizeof s, "%ls|%6.2ls|%lc", L"\u00e9\u20ac", L"abcd", (wint_t)0x20ac) != 5 + 1 + 6 + 1 + 3 ||
      strcmp(s, "\xc3\xa9\xe2\x82\xac|    ab|\xe2\x82\xac")) FAIL("snprintf(%%ls, %%lc) gave \"%s\"", s);
  static wchar_t lots[601];
  wmemset(lots, 'q', 600);
  if (snprintf(s, sizeof s, "%ls", lots) != 600 || strlen(s) != 600) FAIL("snprintf of 600 wide characters gave %zu", strlen(s));
  if (swscanf(L"\u20acuro", L"%15ls", word) != 1 || wcscmp(word, L"\u20acuro")) FAIL("swscanf(%%ls)");
  return "ok";
}

static const char *check_dlopen(const char *dir) {
  dlerror();
  void *self = dlopen(NULL, RTLD_NOW);
  if (!self || !dlsym(self, "getpid")) FAIL("dlopen(NULL) does not give the process's libraries");
  void *libc = dlopen("libc.so", RTLD_NOW);
  if (!libc || dlsym(libc, "getpid") != dlsym(RTLD_DEFAULT, "getpid")) FAIL("dlopen(libc.so)");
  // A system library's handle finds the library's own function, not one of that name an app's library defines: this one
  // defines getpagesize (loaderfixture.c, interposing it).
  Dl_info info;
  void *pagesize = dlsym(libc, "getpagesize");
  if (pagesize && dladdr(pagesize, &info) && info.dli_fname && strstr(info.dli_fname, "loaderfixture")) FAIL("dlsym(libc.so, getpagesize) is this library's own");
  static const char *system_libs[] = {"libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so", "libEGL.so", "libGLESv2.so"};
  for (size_t i = 0; i < sizeof system_libs / sizeof system_libs[0]; i++)
    if (!dlopen(system_libs[i], RTLD_NOW)) FAIL("dlopen(%s): %s", system_libs[i], dlerror());
  // The APK's own libraries, by name and through a folder that holds no such file.
  if (!dlopen("libloaderfixture.so", RTLD_NOW | RTLD_NOLOAD)) FAIL("dlopen(libloaderfixture.so, RTLD_NOLOAD): %s", dlerror());
  if (dlerror()) FAIL("dlerror after a dlopen that worked");
  static const char *absent[] = {"libdoesnotexist.so", "libOpenCL.so", "/vendor/lib64/libOpenCL.so", "/no/such/folder/libnope.so"};
  for (size_t i = 0; i < sizeof absent / sizeof absent[0]; i++) {
    if (dlopen(absent[i], RTLD_NOW)) {
      if (i == 0 || i == 3) FAIL("dlopen(%s) gave a handle", absent[i]);
      continue;  // a device may have OpenCL
    }
    const char *e = dlerror();
    if (!e || !strstr(e, strrchr(absent[i], '/') ? strrchr(absent[i], '/') + 1 : absent[i])) FAIL("dlerror after dlopen(%s): %s", absent[i], e ? e : "NULL");
    if (dlerror()) FAIL("dlerror did not clear the error");
  }
  if (dlopen("libdoesnotexist.so", RTLD_NOW | RTLD_NOLOAD)) FAIL("dlopen(RTLD_NOLOAD) of no library gave a handle");
  if (dlsym(RTLD_DEFAULT, "no_such_symbol_here")) FAIL("dlsym found a symbol nobody has");
  dlerror();
  // Functions of macOS, glibc and the JVM that Android has not.
  static const char *hosts[] = {"mach_absolute_time", "NSLog", "gnu_get_libc_version", "JNI_CreateJavaVM"};
  for (size_t i = 0; i < sizeof hosts / sizeof hosts[0]; i++) {
    if (dlsym(RTLD_DEFAULT, hosts[i])) FAIL("dlsym found %s", hosts[i]);
    const char *why = dlerror();
    if (!why || !strstr(why, hosts[i])) FAIL("dlerror after dlsym(%s): %s", hosts[i], why ? why : "NULL");
  }
  if (dlsym(RTLD_DEFAULT, "no_such_symbol_here")) FAIL("dlsym found a symbol nobody has");
  const char *e = dlerror();
  if (!e || !strstr(e, "no_such_symbol_here")) FAIL("dlerror after dlsym: %s", e ? e : "NULL");
  (void)dir;
  return "ok";
}

// Whether a probe for a system library apksim has nothing of finds it (a device has these).
static const char *probe_unimplemented(void) {
  static const char *libs[] = {"libvulkan.so", "libaaudio.so", "libOpenSLES.so", "libneuralnetworks.so", "/system/lib64/libvulkan.so"};
  for (size_t i = 0; i < sizeof libs / sizeof libs[0]; i++)
    if (dlopen(libs[i], RTLD_NOW)) FAIL("dlopen(%s) gave a handle", libs[i]);
  return "none";
}

// What every app process of a device has in its environment and file system: ANDROID_ROOT, the /proc/self/exe link
// (the Dart VM lstats and reads it as it starts, and copied -1 bytes when it was not there) and the system's fonts
// (Skia's Android font manager: /system/etc/fonts.xml, then each file under $ANDROID_ROOT/fonts).
static const char *check_device_files(const char *dir) {
  const char *root = getenv("ANDROID_ROOT");
  if (!root || strcmp(root, "/system")) FAIL("ANDROID_ROOT is %s", root ? root : "NULL");
  struct stat s;
  if (lstat("/proc/self/exe", &s)) FAIL("lstat(/proc/self/exe): errno %d", errno);
  if (!S_ISLNK(s.st_mode)) FAIL("/proc/self/exe has mode %o, not a link's", (unsigned)s.st_mode);
  char exe[256];
  ssize_t n = readlink("/proc/self/exe", exe, sizeof exe - 1);
  if (n <= 0) FAIL("readlink(/proc/self/exe): %zd, errno %d", n, errno);
  exe[n] = 0;
  if (strncmp(exe, "/system/bin/app_process", 23)) FAIL("/proc/self/exe is %s", exe);
  // As much is written as is said: many read it into zeroed memory and take that for a string.
  char zeroed[256] = "", in_own[256] = "";
  int own = open("/proc/self", O_RDONLY | O_DIRECTORY);
  if (own < 0) FAIL("open(/proc/self): errno %d", errno);
  if (readlink("/proc/self/exe", zeroed, sizeof zeroed - 1) != n || strcmp(zeroed, exe)) FAIL("/proc/self/exe in zeroed memory is %s", zeroed);
  if (readlinkat(own, "exe", in_own, sizeof in_own - 1) != n || strcmp(in_own, exe)) FAIL("exe in /proc/self in zeroed memory is %s", in_own);
  char part[8] = "";
  if (readlink("/proc/self/exe", part, 7) != 7 || strcmp(part, "/system")) FAIL("the first 7 bytes of /proc/self/exe are %s", part);
  if (readlinkat(own, "exe", part, 7) != 7 || strcmp(part, "/system")) FAIL("the first 7 bytes of exe in /proc/self are %s", part);
  close(own);
  // Where it leads: a program, which an app may read and run but not change, in a folder (Swift's Foundation makes its
  // main bundle of that folder, and traps without one).
  char real[PATH_MAX] = "";
  if (!realpath("/proc/self/exe", real) || strncmp(real, "/system/bin/app_process", 23)) FAIL("realpath(/proc/self/exe): %s, errno %d", real, errno);
  const char *ways[] = {"/proc/self/exe", exe};
  for (int i = 0; i < 2; i++) {
    char magic[4] = "";
    if (stat(ways[i], &s) || !S_ISREG(s.st_mode)) FAIL("stat(%s): errno %d, mode %o", ways[i], errno, (unsigned)s.st_mode);
    if (access(ways[i], R_OK | X_OK) || !access(ways[i], W_OK)) FAIL("access(%s): errno %d", ways[i], errno);
    int p = open(ways[i], O_RDONLY | O_CLOEXEC);
    if (p < 0 || read(p, magic, 4) != 4 || memcmp(magic, "\177ELF", 4)) FAIL("open(%s): %d, errno %d; it starts with %.4s", ways[i], p, errno, magic);
    char own_name[32], says[256] = "";
    snprintf(own_name, sizeof own_name, "/proc/self/fd/%d", p);
    if (readlink(own_name, says, sizeof says - 1) < 0 || strcmp(says, exe)) FAIL("the descriptor of %s is of %s, errno %d", ways[i], says, errno);
    close(p);
    if (open(ways[i], O_RDWR) >= 0) FAIL("%s can be written to", ways[i]);
  }
  if (stat("/system/bin", &s) || !S_ISDIR(s.st_mode)) FAIL("stat(/system/bin): errno %d, mode %o", errno, (unsigned)s.st_mode);
  if (open("/system/bin/apksim-none", O_CREAT | O_WRONLY, 0600) >= 0) FAIL("a new file in /system/bin");
  // The same by a name from the folder's descriptor, and from the working folder (issue 1135).
  char link[512];
  static const char *const folders[] = {"/system/bin", "/system/fonts", "/proc/self", "/apex/com.android.conscrypt/cacerts"};
  int was = open(".", O_RDONLY | O_DIRECTORY);
  for (int i = 0; i < 4; i++) {
    int in = open(folders[i], O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (in < 0) FAIL("open(%s): errno %d", folders[i], errno);
    const char *did = NULL;
    if (openat(in, "apksim-none", O_CREAT | O_WRONLY, 0600) >= 0) did = "openat", unlinkat(in, "apksim-none", 0);
    else if (!mkdirat(in, "./apksim-none", 0700)) did = "mkdirat", unlinkat(in, "apksim-none", AT_REMOVEDIR);
    else if (!symlinkat("x", in, "apksim-none")) did = "symlinkat", unlinkat(in, "apksim-none", 0);
    else if (i == 0 && openat(in, strrchr(exe, '/') + 1, O_RDWR) >= 0) did = "openat of the program";
    else if (i == 0 && !faccessat(in, strrchr(exe, '/') + 1, W_OK, 0)) did = "faccessat of the program";
    else if (i == 0) {
      int program = openat(in, strrchr(exe, '/') + 1, O_RDONLY);
      if (program < 0) did = "no openat to read the program";
      else close(program);
    }
    if (!did && was >= 0 && !fchdir(in)) {
      if (open("apksim-none", O_CREAT | O_WRONLY, 0600) >= 0) did = "open", unlink("apksim-none");
      else if (!mkdir("apksim-none", 0700)) did = "mkdir", rmdir("apksim-none");
      if (fchdir(was)) FAIL("back to the working folder: errno %d", errno);
    }
    close(in);
    if (did) FAIL("%s in %s changed it", did, folders[i]);
  }
  // But a descriptor's name leads to its file, which may be written to if the descriptor may.
  char name[16];
  snprintf(link, sizeof link, "%s/libcfixture.written", dir);
  int file = open(link, O_RDWR | O_CREAT | O_TRUNC, 0600), fds = open("/proc/self/fd", O_RDONLY | O_DIRECTORY);
  snprintf(name, sizeof name, "%d", file);
  DIR *listed = opendir("/proc/self/fd");  // a Mac's folder has what there was at the last listing
  if (listed) closedir(listed);
  int again = openat(fds, name, O_RDWR);
  if (file < 0 || fds < 0 || again < 0 || write(again, "x", 1) != 1) FAIL("%s in /proc/self/fd to write to: %d, errno %d", name, again, errno);
  if (faccessat(fds, name, W_OK, 0)) FAIL("faccessat of %s in /proc/self/fd: errno %d", name, errno);
  close(again);
  if (was >= 0 && !fchdir(fds)) {
    FILE *w = fopen(name, "r+");
    int no = access(name, W_OK), e = errno;
    if (fchdir(was)) FAIL("back to the working folder: errno %d", errno);
    if (!w || no) FAIL("%s from the working folder /proc/self/fd: fopen %d, access %d, errno %d", name, w != NULL, no, e);
    fclose(w);
  }
  close(file), unlink(link);
  int ends[2];  // the same of a pipe, which is no file to make or find there
  char through = 0;
  if (pipe(ends)) FAIL("pipe: errno %d", errno);
  snprintf(name, sizeof name, "%d", ends[1]);
  again = openat(fds, name, O_WRONLY);
  if (again < 0 || write(again, "x", 1) != 1 || fcntl(ends[0], F_SETFL, O_NONBLOCK) || read(ends[0], &through, 1) != 1 || through != 'x') FAIL("a pipe's %s in /proc/self/fd: %d, errno %d", name, again, errno);
  close(again), close(ends[0]), close(ends[1]), close(fds);
  if (was >= 0) close(was);
  // A link an app makes to a program says what it was given, whether or not the program is there.
  static const char *programs[] = {"/system/bin/sh", "/system/bin/app_process64", "/system/bin"};
  char to[PATH_MAX];
  snprintf(link, sizeof link, "%s/libcfixture.program", dir);
  for (int i = 0; i < 6; i++) {
    const char *program = programs[i / 2];
    unlink(link);
    if (i % 2 ? symlinkat(program, AT_FDCWD, link) : symlink(program, link)) FAIL("a link to %s: errno %d", program, errno);
    if ((n = readlink(link, to, sizeof to - 1)) < 0) FAIL("readlink of a link to %s: errno %d", program, errno);
    to[n] = 0;
    if (strcmp(to, program)) FAIL("a link to %s says %s", program, to);
  }
  unlink(link);
  FILE *f = fopen("/system/etc/fonts.xml", "r");
  if (!f) FAIL("fopen(/system/etc/fonts.xml): errno %d", errno);
  static char xml[8192];
  size_t got = fread(xml, 1, sizeof xml - 1, f);
  fclose(f);
  xml[got] = 0;
  if (!strstr(xml, "<familyset")) FAIL("/system/etc/fonts.xml has no <familyset> in its first %zu bytes", got);
  char path[256];
  snprintf(path, sizeof path, "%s/fonts/Roboto-Regular.ttf", root);
  int fd = open(path, O_RDONLY);
  if (fd < 0) FAIL("open(%s): errno %d", path, errno);
  unsigned char head[4] = {9, 9, 9, 9};
  ssize_t r = read(fd, head, sizeof head);
  close(fd);
  if (r != 4 || memcmp(head, "\0\1\0\0", 4)) FAIL("%s does not start as a TrueType file (%zd bytes read)", path, r);
  if (stat(path, &s) || !S_ISREG(s.st_mode) || s.st_size < 1000) FAIL("stat(%s): errno %d, mode %o", path, errno, (unsigned)s.st_mode);
  DIR *d = opendir("/system/fonts");
  if (!d) FAIL("opendir(/system/fonts): errno %d", errno);
  int fonts = 0;
  for (struct dirent *e; (e = readdir(d));) fonts += strstr(e->d_name, ".ttf") != NULL;
  closedir(d);
  if (fonts < 10) FAIL("/system/fonts lists %d .ttf files", fonts);
  return "ok";
}

// The calls a Rust async runtime (tokio, through mio) makes as it is built, in its order: the poller, its waker, the
// signal pipe's two ends and a duplicate of the reading one, each registered edge-triggered. One of them failing is the
// runtime's creation failing, which an app's Rust library unwraps.
static const char *check_async_runtime(void) {
  int ep = epoll_create1(EPOLL_CLOEXEC);
  if (ep < 0) FAIL("epoll_create1: errno %d", errno);
  int waker = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
  if (waker < 0) FAIL("eventfd: errno %d", errno);
  struct epoll_event ev = {.events = EPOLLIN | EPOLLRDHUP | EPOLLET, .data.u64 = 1};
  if (epoll_ctl(ep, EPOLL_CTL_ADD, waker, &ev)) FAIL("epoll_ctl(waker): errno %d", errno);
  int pair[2];
  if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, pair)) FAIL("socketpair: errno %d", errno);
  int copy = fcntl(pair[0], F_DUPFD_CLOEXEC, 3);
  if (copy < 0) FAIL("fcntl(F_DUPFD_CLOEXEC): errno %d", errno);
  // The registry the runtime keeps is a duplicate of the poller's descriptor: the same epoll instance.
  int registry = fcntl(ep, F_DUPFD_CLOEXEC, 3);
  if (registry < 0) FAIL("fcntl(epoll, F_DUPFD_CLOEXEC): errno %d", errno);
  ev.data.u64 = 2;
  if (epoll_ctl(registry, EPOLL_CTL_ADD, copy, &ev)) FAIL("epoll_ctl(the duplicate, signal pipe): errno %d", errno);
  if (epoll_ctl(ep, EPOLL_CTL_ADD, copy, &ev) != -1 || errno != EEXIST) FAIL("the duplicate is another epoll: adding twice gave errno %d", errno);
  struct epoll_event got[4];
  if (epoll_wait(ep, got, 4, 0) != 0) FAIL("events before anything was written");
  uint64_t one = 1;
  if (write(waker, &one, sizeof one) != sizeof one) FAIL("write(waker): errno %d", errno);
  if (write(pair[1], "x", 1) != 1) FAIL("write(signal pipe): errno %d", errno);
  int n = epoll_wait(ep, got, 4, 1000), seen = 0;
  for (int i = 0; i < n; i++) seen |= (int)got[i].data.u64;
  if (seen != 3) FAIL("epoll_wait: %d events, tokens %d", n, seen);
  // The duplicate outlives the first descriptor, and a dup's own duplicate is the instance too.
  close(ep);
  int third = dup(registry);
  if (third < 0) FAIL("dup(epoll): errno %d", errno);
  close(registry);
  if (write(pair[1], "y", 1) != 1) FAIL("write(signal pipe): errno %d", errno);
  n = epoll_wait(third, got, 4, 1000);
  if (n != 1 || got[0].data.u64 != 2) FAIL("epoll_wait on a duplicate: %d events", n);
  if (epoll_ctl(third, EPOLL_CTL_DEL, copy, NULL)) FAIL("epoll_ctl(DEL) on a duplicate: errno %d", errno);
  close(copy), close(pair[0]), close(pair[1]), close(waker), close(third);
  return "ok";
}

// Rust's thread parking and its mutexes and condition variables (std, parking_lot, so every tokio worker): the futex
// system call with FUTEX_WAIT_BITSET, whose deadline is absolute on CLOCK_MONOTONIC. Answered with ENOSYS, each parked
// thread took it for a wake-up and asked again: a core per idle thread.
static _Atomic uint32_t futex_word;
static void *futex_waker(void *arg) {
  (void)arg;
  usleep(60000);
  atomic_store(&futex_word, 1);
  syscall(SYS_futex, &futex_word, FUTEX_WAKE | FUTEX_PRIVATE_FLAG, 1);
  return NULL;
}
static long ms_since(const struct timespec *start) {
  struct timespec now;
  clock_gettime(CLOCK_MONOTONIC, &now);
  return (now.tv_sec - start->tv_sec) * 1000 + (now.tv_nsec - start->tv_nsec) / 1000000;
}
static const char *check_futex(void) {
  struct timespec start, deadline;
  clock_gettime(CLOCK_MONOTONIC, &start);
  deadline = start;
  deadline.tv_nsec += 80 * 1000000;
  if (deadline.tv_nsec >= 1000000000) deadline.tv_nsec -= 1000000000, deadline.tv_sec++;
  atomic_store(&futex_word, 0);
  long r;
  do {
    errno = 0;
    r = syscall(SYS_futex, &futex_word, FUTEX_WAIT_BITSET | FUTEX_PRIVATE_FLAG, 0, &deadline, NULL, FUTEX_BITSET_MATCH_ANY);
  } while (r == 0 || (r == -1 && errno == EINTR));  // a wake-up nobody sent is allowed; the deadline stays
  if (r != -1 || errno != ETIMEDOUT) FAIL("FUTEX_WAIT_BITSET until a deadline: %ld, errno %d", r, errno);
  long waited = ms_since(&start);
  if (waited < 70 || waited > 5000) FAIL("FUTEX_WAIT_BITSET until a deadline 80 ms away returned after %ld ms", waited);
  errno = 0;
  r = syscall(SYS_futex, &futex_word, FUTEX_WAIT_BITSET | FUTEX_PRIVATE_FLAG, 0, &deadline, NULL, FUTEX_BITSET_MATCH_ANY);
  if (r != -1 || errno != ETIMEDOUT) FAIL("FUTEX_WAIT_BITSET with a deadline that has passed: %ld, errno %d", r, errno);
  atomic_store(&futex_word, 5);
  errno = 0;
  r = syscall(SYS_futex, &futex_word, FUTEX_WAIT_BITSET | FUTEX_PRIVATE_FLAG, 0, NULL, NULL, FUTEX_BITSET_MATCH_ANY);
  if (r != -1 || errno != EAGAIN) FAIL("FUTEX_WAIT_BITSET on a word that changed: %ld, errno %d", r, errno);
  // Parked with no deadline until another thread wakes it: few returns, not one per turn of a spinning loop.
  atomic_store(&futex_word, 0);
  clock_gettime(CLOCK_MONOTONIC, &start);
  pthread_t waker;
  if (pthread_create(&waker, NULL, futex_waker, NULL)) FAIL("pthread_create failed");
  int returns = 0;
  while (atomic_load(&futex_word) == 0) {
    errno = 0;
    r = syscall(SYS_futex, &futex_word, FUTEX_WAIT_BITSET | FUTEX_PRIVATE_FLAG, 0, NULL, NULL, FUTEX_BITSET_MATCH_ANY);
    if (r == -1 && errno != EAGAIN && errno != EINTR) { pthread_join(waker, NULL); FAIL("FUTEX_WAIT_BITSET with no deadline: errno %d", errno); }
    if (++returns > 1000) { pthread_join(waker, NULL); FAIL("FUTEX_WAIT_BITSET returned %d times before anything woke it", returns); }
  }
  pthread_join(waker, NULL);
  waited = ms_since(&start);
  if (waited < 50) FAIL("woken after %ld ms by a thread that waits 60", waited);
  if (syscall(SYS_futex, &futex_word, FUTEX_WAKE_BITSET | FUTEX_PRIVATE_FLAG, 1, NULL, NULL, FUTEX_BITSET_MATCH_ANY) != 0) FAIL("FUTEX_WAKE_BITSET with nobody waiting: errno %d", errno);
  return "ok";
}

// hostfixture.c
const char *check_numbers(void);
const char *check_locale(void);
const char *check_glob(const char *dir);
const char *check_traceme(void);
const char *check_proc(void);
const char *check_proc_lists(const char *folder);
const char *check_java_names_last(JNIEnv *env);
const char *check_text(const char *dir);
const char *check_transfers(const char *dir);
const char *check_messages(void);
const char *check_attributes(const char *dir);
const char *check_pushed(const char *dir);
// processorfixture.c
const char *check_processors(void);
const char *check_kernel_files(void);
const char *check_own_memory(void);
const char *check_walk(const char *dir);
// sharedfixture.c
const char *check_shared_memory(void);
// futexfixture.c
const char *check_pi_futex(void);
const char *check_pi_futex_owner(void);
const char *check_pi_futex_contended(void);
// signalfixture.c
const char *check_signal_masks(void);
const char *check_signal_queue(void);
const char *check_signalfd(void);
const char *check_process_signals(void);
const char *check_block_all(int block);

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_LoaderFixture_checkLibc(JNIEnv *env, jobject self, jstring jname, jstring jdir) {
  (void)self;
  const char *name = (*env)->GetStringUTFChars(env, jname, NULL), *dir = (*env)->GetStringUTFChars(env, jdir, NULL);
  const char *r = !strcmp(name, "uname")          ? check_uname()
                  : !strcmp(name, "statfs")       ? check_statfs(dir)
                  : !strcmp(name, "times")        ? check_times()
                  : !strcmp(name, "socketErrno")  ? check_socket_errno()
                  : !strcmp(name, "termios")      ? check_termios()
                  : !strcmp(name, "sigaltstack")  ? check_sigaltstack()
                  : !strcmp(name, "rlimits")      ? check_rlimits()
                  : !strcmp(name, "multibyte")    ? check_multibyte()
                  : !strcmp(name, "files")        ? check_files(dir)
                  : !strcmp(name, "signals")      ? check_signals()
                  : !strcmp(name, "variadics")    ? check_variadics(dir)
                  : !strcmp(name, "wideText")     ? check_wide_text()
                  : !strcmp(name, "numbers")      ? check_numbers()
                  : !strcmp(name, "locale")       ? check_locale()
                  : !strcmp(name, "glob")         ? check_glob(dir)
                  : !strcmp(name, "traceme")      ? check_traceme()
                  : !strcmp(name, "proc")         ? check_proc()
                  : !strcmp(name, "procLists")    ? check_proc_lists(dir)
                  : !strcmp(name, "javaNames")    ? check_java_names_last(env)
                  : !strcmp(name, "text")         ? check_text(dir)
                  : !strcmp(name, "transfers")    ? check_transfers(dir)
                  : !strcmp(name, "messages")     ? check_messages()
                  : !strcmp(name, "attributes")   ? check_attributes(dir)
                  : !strcmp(name, "pushed")       ? check_pushed(dir)
                  : !strcmp(name, "processors")   ? check_processors()
                  : !strcmp(name, "kernelFiles")  ? check_kernel_files()
                  : !strcmp(name, "ownMemory")    ? check_own_memory()
                  : !strcmp(name, "walk")         ? check_walk(dir)
                  : !strcmp(name, "sharedMemory") ? check_shared_memory()
                  : !strcmp(name, "signalMasks")  ? check_signal_masks()
                  : !strcmp(name, "signalQueue")  ? check_signal_queue()
                  : !strcmp(name, "signalfd")     ? check_signalfd()
                  : !strcmp(name, "processSignals") ? check_process_signals()
                  : !strcmp(name, "blockAll")     ? check_block_all(1)
                  : !strcmp(name, "unblockAll")   ? check_block_all(0)
                  : !strcmp(name, "dlopen")       ? check_dlopen(dir)
                  : !strcmp(name, "unimplemented") ? probe_unimplemented()
                  : !strcmp(name, "deviceFiles")  ? check_device_files(dir)
                  : !strcmp(name, "asyncRuntime") ? check_async_runtime()
                  : !strcmp(name, "futex")        ? check_futex()
                  : !strcmp(name, "piFutex")      ? check_pi_futex()
                  : !strcmp(name, "piFutexOwner") ? check_pi_futex_owner()
                  : !strcmp(name, "piFutexContended") ? check_pi_futex_contended()
                  : !strcmp(name, "room")         ? check_room(dir)
                  : !strcmp(name, "folders")      ? check_folders(dir)
                                                  : "no such check";
  (*env)->ReleaseStringUTFChars(env, jname, name);
  (*env)->ReleaseStringUTFChars(env, jdir, dir);
  return (*env)->NewStringUTF(env, r);
}
