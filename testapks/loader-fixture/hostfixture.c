// Part of libloaderfixture.so: functions of bionic that macOS or glibc has under the same name, but with other
// constants, structs or types (scripts/native-census.tsv, native/bionic_libc.c), so that the host's own would answer
// wrongly or write past the caller's struct. A device passes all of it. NativeLoaderTest runs it (checkLibc).
#define _GNU_SOURCE
#include <android/log.h>
#include <arpa/inet.h>
#include <ctype.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <fenv.h>
#include <float.h>
#include <fnmatch.h>
#include <glob.h>
#include <grp.h>
#include <ifaddrs.h>
#include <jni.h>
#include <langinfo.h>
#include <libgen.h>
#include <limits.h>
#include <linux/netlink.h>
#include <linux/rtnetlink.h>
#include <locale.h>
#include <malloc.h>
#include <math.h>
#include <net/if.h>
#include <netdb.h>
#include <netinet/in.h>
#include <pthread.h>
#include <pwd.h>
#include <regex.h>
#include <sched.h>
#include <search.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/resource.h>
#include <sys/sendfile.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>
#include <wchar.h>
#include <wctype.h>
#include <zlib.h>

static char err[400];
#define FAIL(...) do { snprintf(err, sizeof err, __VA_ARGS__); return err; } while (0)
#define GUARDED(T, name) struct { T v; unsigned char after[512]; } name; memset(&name, 0xA5, sizeof name)
static int intact(const unsigned char *p, size_t n) {
  for (size_t i = 0; i < n; i++) if (p[i] != 0xA5) return 0;
  return 1;
}
#define INTACT(name) intact(name.after, sizeof name.after)

// The NDK aliases strerror_r to the GNU one under _GNU_SOURCE; this is the symbol the rest of the world links.
extern int posix_strerror_r(int, char *, size_t) __asm__("strerror_r");

static void *join_itself(void *arg) { return (void *)(intptr_t)pthread_join(pthread_self(), NULL); }

const char *check_numbers(void) {
  // Error 35 is EDEADLK here and EAGAIN on macOS.
  char text[128] = "";
  if (!strstr(strerror(EDEADLK), "eadlock")) FAIL("strerror(EDEADLK) is \"%.80s\"", strerror(EDEADLK));
  int r = posix_strerror_r(EDEADLK, text, sizeof text);
  if (r || !strstr(text, "eadlock")) FAIL("strerror_r(EDEADLK) is %d, \"%.80s\"", r, text);
  if (!posix_strerror_r(EDEADLK, text, 4)) FAIL("strerror_r into 4 bytes says nothing");
  // long double is an IEEE quad: 112 bits of fraction, in a vector register.
  char *end;
  locale_t c = newlocale(LC_ALL_MASK, "C", NULL);
  static const double values[] = {0.5, -2.5, 1.5e300, -1e-300, 4.9406564584124654e-324, 0.0};
  for (size_t i = 0; i < sizeof values / sizeof values[0]; i++) {
    char s[64];
    wchar_t w[64];
    snprintf(s, sizeof s, "%.17gx", values[i]);
    for (size_t k = 0; k <= strlen(s); k++) w[k] = (wchar_t)s[k];
    wchar_t *wend;
    if ((double)strtold(s, &end) != values[i] || *end != 'x') FAIL("strtold(\"%s\") is %.17g, strtod %.17g at \"%s\"", s, (double)strtold(s, &end), strtod(s, NULL), end);
    if ((double)strtold_l(s, NULL, c) != values[i]) FAIL("strtold_l(\"%s\") is %.17g", s, (double)strtold_l(s, NULL, c));
    if ((double)wcstold(w, &wend) != values[i] || *wend != L'x') FAIL("wcstold(L\"%s\") is %.17g", s, (double)wcstold(w, &wend));
  }
  freelocale(c);
  if (!isinf((double)strtold("-inf", NULL)) || !isnan((double)strtold("nan", NULL))) FAIL("strtold of inf or nan");
  volatile double zero = 0, nothing = NAN;
  if (ilogb(zero) != FP_ILOGB0 || ilogb(nothing) != FP_ILOGBNAN || ilogbf((float)zero) != FP_ILOGB0) FAIL("ilogb(0) is %d, of NAN %d", ilogb(zero), ilogb(nothing));
  if (ilogb(1024) != 10 || ilogbf(0.5f) != -1) FAIL("ilogb(1024) is %d", ilogb(1024));
  // A half goes away from zero, and a fraction a double cannot hold beside its integer counts.
  volatile long double wide[] = {0.5L, -2.5L, 0.4999999999999999999999999L, 4611686018427387904.5L, -9223372036854775807.6L, 0x1p-16000L, 1e30L};
  static const long long nearest[] = {1, -3, 0, 4611686018427387905LL, LLONG_MIN, 0, LLONG_MAX};
  for (size_t i = 0; i < sizeof nearest / sizeof nearest[0]; i++) {
    if (llroundl(wide[i]) != nearest[i] || lroundl(wide[i]) != nearest[i]) FAIL("llroundl of number %zu is %lld", i, llroundl(wide[i]));
  }
  static const int modes[] = {FE_UPWARD, FE_DOWNWARD, FE_TOWARDZERO, FE_TONEAREST};
  static const double up[] = {2, 1, 1, 1}, down[] = {-1, -2, -1, -1};
  volatile double plus = 1.2, minus = -1.2;
  for (int i = 0; i < 4; i++) {
    if (fesetround(modes[i])) FAIL("fesetround(%d) failed", modes[i]);
    int mode = fegetround();
    double a = nearbyint(plus), b = nearbyint(minus);
    if (mode != modes[i] || a != up[i] || b != down[i]) {
      fesetround(FE_TONEAREST);
      FAIL("fesetround(%d): fegetround %d, 1.2 is %g, -1.2 is %g", modes[i], mode, a, b);
    }
  }
  struct lconv *l = localeconv();
  if (strcmp(l->decimal_point, ".") || l->int_frac_digits != CHAR_MAX || l->p_sign_posn != CHAR_MAX) FAIL("localeconv: \"%s\", %d", l->decimal_point, l->int_frac_digits);
  if (sched_get_priority_max(SCHED_FIFO) != 99 || sched_get_priority_min(SCHED_RR) != 1 || sched_get_priority_max(SCHED_OTHER)) FAIL("sched_get_priority_max(SCHED_FIFO) is %d", sched_get_priority_max(SCHED_FIFO));
  pthread_mutexattr_t attr;
  int type = -1;
  pthread_mutexattr_init(&attr);
  pthread_mutexattr_settype(&attr, PTHREAD_MUTEX_RECURSIVE);
  if (pthread_mutexattr_setprotocol(&attr, PTHREAD_PRIO_INHERIT)) FAIL("pthread_mutexattr_setprotocol failed");
  if (pthread_mutexattr_gettype(&attr, &type) || type != PTHREAD_MUTEX_RECURSIVE) FAIL("the mutex type is %d after its protocol", type);
  pthread_mutex_t m;
  pthread_mutex_init(&m, &attr);
  if (pthread_mutex_lock(&m) || pthread_mutex_trylock(&m)) FAIL("a recursive mutex with a protocol does not recurse");
  pthread_mutex_unlock(&m);
  pthread_mutex_unlock(&m);
  pthread_mutex_destroy(&m);
  // The types a static initialiser carries, which glibc keeps in another place (on x86_64 the first lock hung).
  static pthread_mutex_t recursive = PTHREAD_RECURSIVE_MUTEX_INITIALIZER_NP, checked = PTHREAD_ERRORCHECK_MUTEX_INITIALIZER_NP;
  if (pthread_mutex_lock(&recursive) || pthread_mutex_lock(&recursive) || pthread_mutex_trylock(&recursive)) FAIL("a static recursive mutex does not recurse");
  for (int i = 0; i < 3; i++) if (pthread_mutex_unlock(&recursive)) FAIL("unlock %d of a static recursive mutex", i);
  if (pthread_mutex_trylock(&checked) || pthread_mutex_lock(&checked) != EDEADLK || pthread_mutex_unlock(&checked)) FAIL("a static error-checking mutex");
  pthread_t thread;
  void *joined = NULL;
  if (pthread_create(&thread, NULL, join_itself, NULL) || pthread_join(thread, &joined) || (intptr_t)joined != EDEADLK) FAIL("pthread_join of the thread itself is %ld", (long)(intptr_t)joined);
  struct passwd *pw = getpwuid(getuid());
  if (!pw || pw->pw_uid != getuid() || !pw->pw_name[0] || pw->pw_dir[0] != '/' || !strstr(pw->pw_shell, "sh")) FAIL("getpwuid(getuid()) is %s", pw ? pw->pw_name : "NULL");
  GUARDED(struct passwd, own);
  struct passwd *out = NULL;
  char buf[512];
  if (getpwuid_r(getuid(), &own.v, buf, sizeof buf, &out) || out != &own.v || strcmp(own.v.pw_name, pw->pw_name)) FAIL("getpwuid_r");
  if (!INTACT(own)) FAIL("getpwuid_r wrote past struct passwd");
  return "ok";
}

// Android's locale is always "C" with UTF-8, whatever this process's is, and its *_l functions ignore theirs.
const char *check_locale(void) {
  static const struct { nl_item item; const char *text; } items[] = {
      {CODESET, "UTF-8"}, {RADIXCHAR, "."}, {THOUSEP, ""}, {D_FMT, "%F"}, {DAY_1, "Sunday"}, {ABDAY_7, "Sat"}, {MON_1, "January"}, {ABMON_12, "Dec"}, {YESEXPR, "^[yY]"}, {CRNCYSTR, ""}, {9999, ""}};
  for (size_t i = 0; i < sizeof items / sizeof items[0]; i++) {
    const char *text = nl_langinfo(items[i].item);
    if (!text || strcmp(text, items[i].text)) FAIL("nl_langinfo(%d) is \"%.40s\"", items[i].item, text ? text : "NULL");
  }
  if (strcmp(nl_langinfo_l(CODESET, LC_GLOBAL_LOCALE), "UTF-8") || MB_CUR_MAX != 4) FAIL("MB_CUR_MAX is %zu", MB_CUR_MAX);
  static const int bytes[] = {0xe9, 0xa0, 0x85, 0xc9, EOF};
  for (size_t i = 0; i < 5; i++) {
    volatile int c = bytes[i];
    if (isalpha(c) || isspace(c) || isupper(c) || isalnum(c) || isprint(c) || ispunct(c) || iscntrl(c) || tolower(c) != c || toupper(c) != c) FAIL("byte %#x has a class", c);
  }
  static int (*const tests[])(int) = {isupper, islower, isdigit, isspace, ispunct, iscntrl, isxdigit, isblank};
  static const char *const members[] = {"AZ", "az", "09", " \t\r", "!~_", "\n\x7f", "afAF09", " \t"};
  for (size_t i = 0; i < 8; i++) for (const char *p = members[i]; *p; p++) if (!tests[i](*p)) FAIL("class %zu lacks %#x", i, *p);
  if (!isalpha_l('a', LC_GLOBAL_LOCALE) || strtol_l("12x", NULL, 10, LC_GLOBAL_LOCALE) != 12 || strtod_l("1.5", NULL, LC_GLOBAL_LOCALE) != 1.5 || strtold_l("1.5", NULL, LC_GLOBAL_LOCALE) != 1.5L || wcstold_l(L"1.5", NULL, LC_GLOBAL_LOCALE) != 1.5L || towupper_l(0xe9, LC_GLOBAL_LOCALE) != 0xc9) FAIL("a function with LC_GLOBAL_LOCALE");
  float scanned[2] = {0, 0};  // glibc's own %as allocates a string
  if (sscanf("1.5s", "%as", scanned) != 1 || scanned[0] != 1.5f || swscanf(L"2.5s", L"%as", scanned) != 1 || scanned[0] != 2.5f) FAIL("sscanf(%%as) is %g", scanned[0]);
  volatile wint_t wide = 0xe9;
  if (towupper(wide) != 0xc9 || !iswalpha(wide) || !iswlower(wide) || !iswctype(0x4e2d, wctype("alpha")) || towctrans(0x3b1, wctrans("toupper")) != 0x391) FAIL("wide classes: towupper(0xe9) is %#x", towupper(wide));
  if (wcwidth(0x4e2d) != 2 || wcwidth('a') != 1 || wcwidth(0x301) != 0 || wcwidth(7) != -1 || wcswidth(L"a\u4e2d", 9) != 3) FAIL("wcwidth(U+4E2D) is %d", wcwidth(0x4e2d));
  if (wcscasecmp(L"\u00e9t\u00e9", L"\u00c9T\u00c9") || strcasecmp("Content-Type", "content-type") || !strcasecmp("\xe9", "\xc9") || !strncasecmp("\xe9", "\xc9", 1)) FAIL("strcasecmp or wcscasecmp");
  char sorted[8];
  if (strcoll("a", "B") <= 0 || strcoll_l("a", "B", LC_GLOBAL_LOCALE) <= 0 || wcscoll(L"a", L"B") <= 0 || strxfrm(sorted, "abc", sizeof sorted) != 3 || strcmp(sorted, "abc")) FAIL("strcoll(\"a\", \"B\") is %d", strcoll("a", "B"));
  struct tm t = {.tm_year = 70, .tm_mday = 1, .tm_wday = 4}, parsed = {0};
  char text[64];
  if (!strftime(text, sizeof text, "%A %B %x", &t) || strcmp(text, "Thursday January 01/01/70")) FAIL("strftime is \"%s\"", text);
  if (!strptime("Thursday 2 March 1972", "%A %d %B %Y", &parsed) || parsed.tm_mon != 2 || parsed.tm_year != 72) FAIL("strptime: month %d", parsed.tm_mon);
  if (strcmp(strsignal(SIGUSR1), "User signal 1") || strcmp(sys_siglist[SIGBUS], "Bus error") || strcmp(sys_signame[SIGCHLD], "CHLD")) FAIL("signal 10 is \"%s\"", strsignal(SIGUSR1));
  // liblog's levels, which answered -1 (loggable, whatever the priority). API 30: looked up.
  int (*loggable)(int, const char *, size_t, int) = (int (*)(int, const char *, size_t, int))dlsym(RTLD_DEFAULT, "__android_log_is_loggable_len");
  int32_t (*minimum)(void) = (int32_t (*)(void))dlsym(RTLD_DEFAULT, "__android_log_get_minimum_priority");
  if (loggable && (loggable(ANDROID_LOG_VERBOSE, "t", 1, ANDROID_LOG_INFO) || !loggable(ANDROID_LOG_ERROR, "t", 1, ANDROID_LOG_INFO))) FAIL("__android_log_is_loggable_len(VERBOSE)");
  if (minimum && minimum() < 0) FAIL("__android_log_get_minimum_priority is %d", minimum());
  if (!dlvsym(RTLD_DEFAULT, "strlen", "LIBC")) FAIL("dlvsym(strlen): %s", dlerror());
  void *libc = dlopen("libc.so", RTLD_NOW);
  if (!libc || !dlvsym(libc, "strlen", "LIBC")) FAIL("dlvsym(libc.so, strlen): %s", dlerror());
  return "ok";
}

static int glob_names(const glob_t *g, const char *const *names, size_t n) {
  if (g->gl_pathc != n) return 0;
  for (size_t i = 0; i < n; i++) if (!strstr(g->gl_pathv[g->gl_offs + i], names[i])) return 0;
  return !g->gl_pathv[g->gl_offs + n];
}
static int told;
static int glob_failed(const char *path, int e) { return told = e; }

// glibc's glob_t, flags and results are others, and macOS's gl_matchc is an int.
const char *check_glob(const char *dir) {
  char made[300], pattern[400];
  snprintf(made, sizeof made, "%s/globXXXXXX", dir);
  if (!mkdtemp(made)) FAIL("mkdtemp: errno %d", errno);
  static const char *const files[] = {"B.txt", "a.txt", "c.dat"};
  for (int i = 0; i < 3; i++) {
    snprintf(pattern, sizeof pattern, "%s/%s", made, files[i]);
    close(open(pattern, O_CREAT | O_WRONLY, 0600));
  }
  GUARDED(glob_t, g);
  snprintf(pattern, sizeof pattern, "%s/*.txt", made);
  int r = glob(pattern, 0, NULL, &g.v);
  if (r || !glob_names(&g.v, files, 2) || g.v.gl_matchc != 2 || g.v.gl_offs) FAIL("glob is %d with %zu paths, %zu matches", r, g.v.gl_pathc, g.v.gl_matchc);
  snprintf(pattern, sizeof pattern, "%s/*.dat", made);
  r = glob(pattern, GLOB_APPEND, NULL, &g.v);
  if (r || !glob_names(&g.v, files, 3) || g.v.gl_matchc != 1) FAIL("glob(GLOB_APPEND) is %d with %zu paths, %zu matches", r, g.v.gl_pathc, g.v.gl_matchc);
  globfree(&g.v);
  if (!INTACT(g)) FAIL("glob wrote past glob_t");
  g.v.gl_offs = 2;
  snprintf(pattern, sizeof pattern, "%s/{c,a}.*", made);
  r = glob(pattern, GLOB_DOOFFS | GLOB_NOSORT | GLOB_BRACE, NULL, &g.v);
  if (r || g.v.gl_pathc != 2 || g.v.gl_pathv[0] || g.v.gl_pathv[1] || !strstr(g.v.gl_pathv[2], "c.dat")) FAIL("glob(GLOB_DOOFFS | GLOB_BRACE) is %d with %zu paths", r, g.v.gl_pathc);
  globfree(&g.v);
  snprintf(pattern, sizeof pattern, "%s/none*", made);
  if ((r = glob(pattern, 0, NULL, &g.v)) != GLOB_NOMATCH) FAIL("glob of nothing is %d", r);
  r = glob(pattern, GLOB_NOCHECK, NULL, &g.v);
  if (r || g.v.gl_pathc != 1 || g.v.gl_matchc || strcmp(g.v.gl_pathv[0], pattern)) FAIL("glob(GLOB_NOCHECK) is %d with %zu paths, %zu matches", r, g.v.gl_pathc, g.v.gl_matchc);
  globfree(&g.v);
  snprintf(pattern, sizeof pattern, "%s/a.txt/*", made);
  r = glob(pattern, GLOB_ERR, glob_failed, &g.v);
  if (r != GLOB_NOMATCH && (r != GLOB_ABORTED || (told && told != ENOTDIR))) FAIL("glob below a file is %d, error %d", r, told);
  for (int i = 0; i < 3; i++) {
    snprintf(pattern, sizeof pattern, "%s/%s", made, files[i]);
    unlink(pattern);
  }
  rmdir(made);

  // macOS's popen refuses "e", its hdestroy frees the app's keys and its CRC table has 64-bit entries.
  FILE *f = popen("echo hi", "re");
  char line[16] = "";
  if (!f || !fgets(line, sizeof line, f) || strcmp(line, "hi\n") || pclose(f)) FAIL("popen(\"re\") read \"%s\", errno %d", line, errno);
  if (!hcreate(16)) FAIL("hcreate");
  ENTRY *e = hsearch((ENTRY){"key", line}, ENTER), *found = hsearch((ENTRY){"key", NULL}, FIND);
  if (!e || found != e || e->data != line || hsearch((ENTRY){"none", NULL}, FIND)) FAIL("hsearch");
  hdestroy();
  const unsigned *crc = (const unsigned *)get_crc_table();
  if (crc[0] || crc[1] != 0x77073096u || crc[255] != 0x2d02ef8du) FAIL("get_crc_table()[1] is %#x", crc[1]);
  struct group *group = getgrgid(getgid());
  if (!group || group->gr_gid != getgid() || !group->gr_name[0] || !group->gr_mem) FAIL("getgrgid(getgid()) is %s", group ? group->gr_name : "NULL");
  return "ok";
}

const char *check_text(const char *dir) {
  // bionic's regex_t is 32 bytes against glibc's 64, its regmatch_t 16 against 8; REG_NEWLINE and REG_NOSUB swap.
  GUARDED(regex_t, re);
  regmatch_t m[4];
  int r = regcomp(&re.v, "^([a-z]+)=(.*)$", REG_EXTENDED | REG_NEWLINE);
  if (r || !INTACT(re)) FAIL("regcomp is %d%s", r, INTACT(re) ? "" : " and wrote past regex_t");
  if (re.v.re_nsub != 2) FAIL("re_nsub is %zu", re.v.re_nsub);
  r = regexec(&re.v, "one\nkey=value\ntwo", 4, m, 0);
  if (r || m[0].rm_so != 4 || m[0].rm_eo != 13 || m[1].rm_so != 4 || m[1].rm_eo != 7 || m[2].rm_so != 8 || m[3].rm_so != -1) FAIL("regexec is %d, %d to %d, %d to %d", r, (int)m[0].rm_so, (int)m[0].rm_eo, (int)m[1].rm_so, (int)m[1].rm_eo);
  if (regexec(&re.v, "nothing", 4, m, 0) != REG_NOMATCH) FAIL("regexec matched nothing");
  regfree(&re.v);
  r = regcomp(&re.v, "(", REG_EXTENDED);
  char text[80] = "";
  if (r != REG_EPAREN || !regerror(r, &re.v, text, sizeof text) || !text[0]) FAIL("regcomp(\"(\") is %d, \"%s\"", r, text);
  if (fnmatch("a/*", "a/b/c", FNM_PATHNAME) != FNM_NOMATCH || fnmatch("a/*", "a/b/c", 0)) FAIL("fnmatch(FNM_PATHNAME)");
  if (fnmatch("\\*", "\\x", FNM_NOESCAPE) || fnmatch("\\*", "\\x", 0) != FNM_NOMATCH) FAIL("fnmatch(FNM_NOESCAPE)");
  // In read-only memory: bionic's leave the path alone, glibc's dirname writes into it.
  if (strcmp(basename("/usr/lib/"), "lib") || strcmp(dirname("/usr/lib/"), "/usr")) FAIL("basename is \"%s\", dirname \"%s\"", basename("/usr/lib/"), dirname("/usr/lib/"));
  if (strcmp(basename("/"), "/") || strcmp(basename(""), ".") || strcmp(dirname("file"), ".") || strcmp(dirname("/file"), "/")) FAIL("basename or dirname of a short path");
  int fd = open(dir, O_RDONLY | O_DIRECTORY);
  if (pathconf(dir, _PC_NAME_MAX) != 255 || fpathconf(fd, _PC_NAME_MAX) != 255) FAIL("pathconf(_PC_NAME_MAX) is %ld", pathconf(dir, _PC_NAME_MAX));
  close(fd);
  // The streams of code built for an old Android, &__sF[0..2], each 152 bytes.
  extern char old_streams[] __asm__("__sF");
  FILE *old_in = (FILE *)old_streams, *old_err = (FILE *)(old_streams + 304);
  if (fileno(old_in) != 0 || fileno(old_err) != 2 || ferror(old_err) || fputs("", old_err) < 0 || fflush(old_err)) FAIL("__sF[2] is file %d", fileno(old_err));
  if (fileno(stdin) != 0 || fileno(stderr) != 2 || ferror(stderr) || isatty(2)) FAIL("stderr is file %d", fileno(stderr));
  return "ok";
}

const char *check_transfers(const char *dir) {
  char a[512], buf[64] = "";
  snprintf(a, sizeof a, "%s/hostfixtureXXXXXX", dir);
  int in = mkostemp(a, O_CLOEXEC | O_APPEND);
  if (in < 0) FAIL("mkostemp: errno %d", errno);
  if (!(fcntl(in, F_GETFD) & FD_CLOEXEC) || !(fcntl(in, F_GETFL) & O_APPEND)) FAIL("mkostemp: no O_CLOEXEC or O_APPEND");
  unlink(a);
  if (write(in, "0123456789", 10) != 10) FAIL("write: errno %d", errno);
  if (lseek(in, 0, SEEK_DATA) != 0 || lseek(in, 0, SEEK_HOLE) != 10) FAIL("lseek: data at %ld, a hole at %ld", (long)lseek(in, 0, SEEK_DATA), (long)lseek(in, 0, SEEK_HOLE));
  if (posix_fadvise(in, 0, 0, POSIX_FADV_SEQUENTIAL)) FAIL("posix_fadvise failed");
  // sendfile's arguments are out, in, offset, count; macOS's another order, and to a socket only.
  int pair[2];
  if (socketpair(AF_UNIX, SOCK_STREAM, 0, pair)) FAIL("socketpair: errno %d", errno);
  off_t at = 2;
  if (sendfile(pair[0], in, &at, 5) != 5 || at != 7 || read(pair[1], buf, sizeof buf) != 5 || memcmp(buf, "23456", 5)) FAIL("sendfile: offset %ld, \"%.5s\"", (long)at, buf);
  lseek(in, 6, SEEK_SET);
  if (sendfile(pair[0], in, NULL, 100) != 4 || lseek(in, 0, SEEK_CUR) != 10 || read(pair[1], buf, sizeof buf) != 4 || memcmp(buf, "6789", 4)) FAIL("sendfile from the position: \"%.4s\"", buf);
  close(pair[0]);
  close(pair[1]);
  if (ftruncate64(in, 4) || pread64(in, buf, sizeof buf, 1) != 3) FAIL("ftruncate64 or pread64");
  close(in);
  snprintf(a, sizeof a, "%s/hostfixture_iovXXXXXX", dir);
  int iovfd = mkstemp(a);
  if (iovfd < 0) FAIL("mkstemp: errno %d", errno);
  unlink(a);
  if (write(iovfd, "0123456789", 10) != 10) FAIL("write iovfd: errno %d", errno);
  struct iovec wiov[2] = {{"ab", 2}, {"cde", 3}};
  if (pwritev64(iovfd, wiov, 2, 2) != 5) FAIL("pwritev64: errno %d", errno);
  char v1[3] = "", v2[4] = "";
  struct iovec riov[2] = {{v1, 2}, {v2, 3}};
  if (preadv64(iovfd, riov, 2, 1) != 5 || memcmp(v1, "1a", 2) || memcmp(v2, "bcd", 3)) {
    FAIL("preadv64: errno %d, \"%.2s\" \"%.3s\"", errno, v1, v2);
  }
  close(iovfd);
  int event = eventfd(0, 0);
  eventfd_t count = 0;
  if (eventfd_write(event, 3) || eventfd_read(event, &count) || count != 3) FAIL("eventfd_read gave %llu", (unsigned long long)count);
  close(event);
  void *p = memalign(4096, 100);
  if (!p || (uintptr_t)p % 4096) FAIL("memalign(4096) is %p", p);
  free(p);
  if (memrchr("a/b/c", '/', 5) == NULL || *(const char *)memrchr("a/b/c", '/', 5) != '/' || memrchr("abc", '/', 3)) FAIL("memrchr");

  struct sockaddr_in6 six = {.sin6_family = AF_INET6, .sin6_port = htons(80), .sin6_addr = in6addr_loopback};
  struct sockaddr_in four = {.sin_family = AF_INET, .sin_port = htons(443), .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
  char host[NI_MAXHOST] = "", service[NI_MAXSERV] = "";
  int r = getnameinfo((struct sockaddr *)&six, sizeof six, host, sizeof host, service, sizeof service, NI_NUMERICHOST | NI_NUMERICSERV);
  if (r || strcmp(host, "::1") || strcmp(service, "80")) FAIL("getnameinfo(IPv6) is %d, %s, %s", r, host, service);
  r = getnameinfo((struct sockaddr *)&four, sizeof four, host, sizeof host, service, sizeof service, NI_NUMERICHOST | NI_NUMERICSERV);
  if (r || strcmp(host, "127.0.0.1") || strcmp(service, "443")) FAIL("getnameinfo(IPv4) is %d, %s, %s", r, host, service);
  struct ifaddrs *list = NULL;
  if (getifaddrs(&list)) FAIL("getifaddrs: errno %d", errno);
  int loopback = 0;
  for (struct ifaddrs *i = list; i; i = i->ifa_next) {
    if (!i->ifa_addr || i->ifa_addr->sa_family != AF_INET || !i->ifa_netmask) continue;
    const struct sockaddr_in *mask = (const struct sockaddr_in *)i->ifa_netmask;
    if (((struct sockaddr_in *)i->ifa_addr)->sin_addr.s_addr == htonl(INADDR_LOOPBACK) && (i->ifa_flags & IFF_LOOPBACK) && (i->ifa_flags & IFF_UP) && mask->sin_family == AF_INET && mask->sin_addr.s_addr == htonl(0xff000000)) loopback = 1;
  }
  freeifaddrs(list);
  if (!loopback) FAIL("getifaddrs has no 127.0.0.1/8");

  int listener = socket(AF_INET, SOCK_STREAM, 0), client = socket(AF_INET, SOCK_STREAM, 0);
  four.sin_port = 0;
  socklen_t len = sizeof four;
  if (bind(listener, (struct sockaddr *)&four, sizeof four) || listen(listener, 1) || getsockname(listener, (struct sockaddr *)&four, &len)) FAIL("listen: errno %d", errno);
  if (connect(client, (struct sockaddr *)&four, sizeof four)) FAIL("connect: errno %d", errno);
  struct sockaddr_in peer = {0};
  len = sizeof peer;
  int server = accept4(listener, (struct sockaddr *)&peer, &len, SOCK_NONBLOCK | SOCK_CLOEXEC);
  if (server < 0 || peer.sin_family != AF_INET) FAIL("accept4: errno %d, family %d", errno, peer.sin_family);
  if (!(fcntl(server, F_GETFL) & O_NONBLOCK) || !(fcntl(server, F_GETFD) & FD_CLOEXEC)) FAIL("accept4: no SOCK_NONBLOCK or SOCK_CLOEXEC");
  close(server);
  close(client);
  close(listener);
  return "ok";
}

// recvmmsg and sendmmsg (QUIC libraries): several datagrams a call, the kernel's rules for how many and when it waits.
const char *check_messages(void) {
  struct sockaddr_in to = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)}, from = to, names[4];
  socklen_t len = sizeof to;
  int in = socket(AF_INET, SOCK_DGRAM, 0), out = socket(AF_INET, SOCK_DGRAM, 0), pair[2];
  if (bind(in, (struct sockaddr *)&to, sizeof to) || getsockname(in, (struct sockaddr *)&to, &len)) FAIL("bind: errno %d", errno);
  if (bind(out, (struct sockaddr *)&from, sizeof from) || getsockname(out, (struct sockaddr *)&from, &len)) FAIL("bind: errno %d", errno);
  if (socketpair(AF_UNIX, SOCK_DGRAM, 0, pair)) FAIL("socketpair: errno %d", errno);
  static char big[70000], buf[4][8];
  struct iovec sent[4] = {{"one", 3}, {"tw", 2}, {"o!", 2}, {"thirteen here", 13}}, got[4];
  struct mmsghdr s[3] = {{{&to, sizeof to, &sent[0], 1}}, {{&to, sizeof to, &sent[1], 2}}, {{&to, sizeof to, &sent[3], 1}}}, own[3];
  struct mmsghdr fresh[4], many[4];
  for (int i = 0; i < 4; i++) {
    got[i] = (struct iovec){buf[i], sizeof buf[i]};
    fresh[i] = (struct mmsghdr){{&names[i], sizeof names[i], &got[i], 1}, 77};
  }
#define RECV(fd, n, flags, t) (memcpy(many, fresh, sizeof many), recvmmsg(fd, many, n, flags, t))
  errno = 0;
  if (RECV(in, 4, MSG_DONTWAIT, NULL) != -1 || errno != EAGAIN) FAIL("recvmmsg of nothing: errno %d", errno);
  int n = sendmmsg(out, s, 3, 0);
  if (n != 3 || s[0].msg_len != 3 || s[1].msg_len != 4 || s[2].msg_len != 13) FAIL("sendmmsg is %d (errno %d), %u %u %u bytes", n, errno, s[0].msg_len, s[1].msg_len, s[2].msg_len);
  n = RECV(in, 3, 0, NULL);  // waits for all three
  if (n != 3) FAIL("recvmmsg of three is %d, errno %d", n, errno);
  if (many[0].msg_len != 3 || many[1].msg_len != 4 || many[2].msg_len != 8 || memcmp(buf[0], "one", 3) || memcmp(buf[1], "two!", 4) || memcmp(buf[2], "thirteen", 8))
    FAIL("recvmmsg gave %u, %u, %u bytes: %.3s, %.4s, %.8s", many[0].msg_len, many[1].msg_len, many[2].msg_len, buf[0], buf[1], buf[2]);
  if (many[3].msg_len != 77) FAIL("recvmmsg wrote a fourth message: %u bytes", many[3].msg_len);
  if ((many[1].msg_hdr.msg_flags & MSG_TRUNC) || !(many[2].msg_hdr.msg_flags & MSG_TRUNC)) FAIL("MSG_TRUNC: %#x, %#x", many[1].msg_hdr.msg_flags, many[2].msg_hdr.msg_flags);
  if (many[1].msg_hdr.msg_namelen != sizeof from || names[1].sin_family != AF_INET || names[1].sin_port != from.sin_port || names[1].sin_addr.s_addr != from.sin_addr.s_addr)
    FAIL("the sender: %u bytes, family %d, port %d", many[1].msg_hdr.msg_namelen, names[1].sin_family, ntohs(names[1].sin_port));
  // How many, on a pair whose datagrams are there once sent (macOS's loopback takes a moment).
  for (int i = 0; i < 3; i++) own[i] = (struct mmsghdr){{NULL, 0, s[i].msg_hdr.msg_iov, s[i].msg_hdr.msg_iovlen}};
  if (sendmmsg(pair[0], own, 3, 0) != 3) FAIL("sendmmsg to a pair: errno %d", errno);
  // On a socket that waits: the first at least, then what is there.
  if ((n = RECV(pair[1], 4, MSG_WAITFORONE, NULL)) != 3) FAIL("recvmmsg(MSG_WAITFORONE) of three is %d, errno %d", n, errno);
  // The time limit is looked at after each datagram, and what is left of it is written back.
  struct timespec none = {0, 0}, some = {30, 0}, bad = {0, 1000000000};
  if (sendmmsg(pair[0], own, 3, 0) != 3) FAIL("sendmmsg to a pair: errno %d", errno);
  if ((n = RECV(pair[1], 4, 0, &none)) != 1 || none.tv_sec || none.tv_nsec) FAIL("recvmmsg without time is %d", n);
  if ((n = RECV(pair[1], 2, 0, &some)) != 2 || some.tv_sec < 1 || some.tv_sec > 29) FAIL("recvmmsg with 30 s is %d, %ld s left", n, (long)some.tv_sec);
  errno = 0;
  if (RECV(pair[1], 1, 0, &bad) != -1 || errno != EINVAL) FAIL("recvmmsg with 10^9 ns: errno %d", errno);
  // Sending stops at the first that fails: the ones before it are the answer, its error the next call's.
  sent[1] = (struct iovec){big, sizeof big};
  if ((n = sendmmsg(out, s, 3, 0)) != 1) FAIL("sendmmsg with a second datagram too large is %d, errno %d", n, errno);
  errno = 0;
  if (sendmmsg(out, s + 1, 2, 0) != -1 || errno != EMSGSIZE) FAIL("sendmmsg of one too large: errno %d", errno);
  if (RECV(in, 1, 0, NULL) != 1 || RECV(in, 4, MSG_DONTWAIT, NULL) != -1) FAIL("more than the first datagram was sent");
  // None at all, and descriptors that are no sockets.
  int file = open("/dev/null", O_RDWR);
  if (RECV(in, 0, 0, NULL) || sendmmsg(out, s, 0, 0)) FAIL("no messages: errno %d", errno);
  errno = 0;
  if (recvmmsg(-1, many, 0, 0, NULL) != -1 || errno != EBADF) FAIL("recvmmsg(-1): errno %d", errno);
  errno = 0;
  if (sendmmsg(file, s, 1, 0) != -1 || errno != ENOTSOCK) FAIL("sendmmsg to a file: errno %d", errno);
  // As system calls, which Go's runtime makes itself (rawfixture.c).
  errno = 0;
  if (syscall(__NR_sendmmsg, file, s, 1, 0) != -1 || errno != ENOTSOCK) FAIL("the sendmmsg system call: errno %d", errno);
  if (sendmmsg(pair[0], own, 1, 0) != 1 || syscall(__NR_recvmmsg, pair[1], memcpy(many, fresh, sizeof many), 4, MSG_DONTWAIT, NULL) != 1 || many[0].msg_len != 3)
    FAIL("the recvmmsg system call: errno %d", errno);
  // The addresses of the interfaces, whose socket is not a real one on a Mac.
  struct { struct nlmsghdr h; struct ifaddrmsg m; } ask = {{sizeof ask, RTM_GETADDR, NLM_F_REQUEST | NLM_F_DUMP, 7, 0}, {0}};
  struct iovec question = {&ask, sizeof ask}, answer = {big, sizeof big};
  struct mmsghdr q = {{NULL, 0, &question, 1}}, a = {{NULL, 0, &answer, 1}};
  int nl = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
  if (nl < 0 || sendmmsg(nl, &q, 1, 0) != 1 || q.msg_len != sizeof ask) FAIL("sendmmsg to netlink: errno %d", errno);
  struct nlmsghdr *first = (struct nlmsghdr *)big;
  if ((n = recvmmsg(nl, &a, 1, 0, NULL)) != 1 || a.msg_len < sizeof *first || first->nlmsg_type != RTM_NEWADDR || first->nlmsg_seq != 7)
    FAIL("recvmmsg from netlink is %d (errno %d), %u bytes, type %d", n, errno, a.msg_len, first->nlmsg_type);
  close(nl);
  close(file);
  close(in);
  close(out);
  close(pair[0]);
  close(pair[1]);
  return "ok";
}

// Attributes of the app's files: names under "user.", which the calls by path, by descriptor and Java (FrameworkNativesTest) share.
const char *check_attributes(const char *dir) {
  char p[512], link[520], v[16], names[256];
  snprintf(p, sizeof p, "%s/attributesXXXXXX", dir);
  int fd = mkstemp(p);
  if (fd < 0) FAIL("mkstemp: errno %d", errno);
  snprintf(link, sizeof link, "%s.link", p);
  if (symlink(p, link)) FAIL("symlink: errno %d", errno);
#define ERRNO(call, e) do { errno = 0; if ((call) != -1 || errno != (e)) FAIL("%s: errno %d, not %d", #call, errno, e); } while (0)
  ERRNO(getxattr(p, "user.a", v, sizeof v), ENODATA);
  ERRNO(setxattr(p, "user.a", "1", 1, XATTR_REPLACE), ENODATA);
  if (setxattr(p, "user.a", "12345", 5, XATTR_CREATE)) FAIL("setxattr: errno %d", errno);
  ERRNO(setxattr(p, "user.a", "1", 1, XATTR_CREATE), EEXIST);
  if (getxattr(link, "user.a", NULL, 0) != 5 || fgetxattr(fd, "user.a", v, sizeof v) != 5 || memcmp(v, "12345", 5)) FAIL("getxattr: errno %d", errno);
  ERRNO(getxattr(p, "user.a", v, 2), ERANGE);
  if (syscall(__NR_getxattr, p, "user.a", v, sizeof v) != 5) FAIL("the getxattr system call: errno %d", errno);
  if (fsetxattr(fd, "user.bc", "", 0, 0) || getxattr(p, "user.bc", v, sizeof v)) FAIL("an empty value: errno %d", errno);
  ssize_t n = listxattr(p, NULL, 0);
  if (n < 15 || n > (ssize_t)sizeof names || flistxattr(fd, names, sizeof names) != n) FAIL("listxattr is %zd, errno %d", n, errno);
  int seen = 0;
  for (char *s = names; s < names + n; s += strlen(s) + 1) {
    if (!strcmp(s, "user.a") || !strcmp(s, "user.bc")) seen++;
    else if (strncmp(s, "security.", 9)) FAIL("listxattr has \"%s\"", s);
  }
  if (seen != 2) FAIL("listxattr has %d of 2", seen);
  ERRNO(listxattr(p, names, 3), ERANGE);
  // What an app may not: other namespaces, a link's own.
  ERRNO(setxattr(p, "plain", "1", 1, 0), EOPNOTSUPP);
  ERRNO(getxattr(p, "plain", v, sizeof v), EOPNOTSUPP);
  ERRNO(setxattr(p, "user.a", "1", 1, 4), EINVAL);
  ERRNO(setxattr(p, "", "1", 1, 0), ERANGE);
  ERRNO(lsetxattr(link, "user.a", "1", 1, 0), EPERM);
  ERRNO(lgetxattr(link, "user.a", v, sizeof v), ENODATA);
  ERRNO(getxattr("/no/such/file", "user.a", v, sizeof v), ENOENT);
  if (removexattr(p, "user.a") || fremovexattr(fd, "user.bc")) FAIL("removexattr: errno %d", errno);
  ERRNO(removexattr(p, "user.a"), ENODATA);
  ERRNO(fgetxattr(-1, "user.a", v, sizeof v), EBADF);
  close(fd);
  unlink(link);
  unlink(p);
  return "ok";
}

// The file "pushed" has apksim's own mark (NativeLoaderTest), which is not there for the app.
const char *check_pushed(const char *dir) {
  char p[512], v[16];
  snprintf(p, sizeof p, "%s/pushed", dir);
  ssize_t n = listxattr(p, v, sizeof v);
  if (n) FAIL("listxattr is %zd, errno %d", n, errno);
  ERRNO(getxattr(p, "user.apksim.pushed", v, sizeof v), ENODATA);
  ERRNO(removexattr(p, "user.apksim.pushed"), ENODATA);
  ERRNO(setxattr(p, "user.apksim.pushed", "", 0, 0), EPERM);
  return "ok";
}

// A library's own "let nobody debug this": answered, but whoever started this process does not become its tracer.
// Not for a device, where zygote would.
const char *check_traceme(void) {
  if (ptrace(PTRACE_TRACEME, 0, NULL, NULL)) FAIL("PTRACE_TRACEME: errno %d", errno);
  char line[256];
  int tracer = 0;
  FILE *f = fopen("/proc/self/status", "r");
  while (f && fgets(line, sizeof line, f)) sscanf(line, "TracerPid: %d", &tracer);
  if (f) fclose(f);
  if (tracer) FAIL("process %d traces this one", tracer);
  return "ok";
}

// What crash reporters and metrics libraries read of their own process, with fopen and with open: the pid, and a start
// that fits the clock native code reads (CLOCK_BOOTTIME, in ticks of _SC_CLK_TCK).
static const char *stat_of_self(char *stat) {
  int pid = 0;
  long long start = -1, hz = sysconf(_SC_CLK_TCK);
  const char *p = strrchr(stat, ')');
  if (sscanf(stat, "%d (", &pid) != 1 || pid != getpid() || !p) FAIL("not this process's stat: %s", stat);
  for (int field = 2; p && field < 22; field++) p = strchr(p + 1, ' ');
  if (!p || sscanf(p, " %lld", &start) != 1) FAIL("no start time: %s", stat);
  struct timespec now;
  clock_gettime(CLOCK_BOOTTIME, &now);
  long long age = now.tv_sec - start / hz;
  // A test's process is minutes old at most, a machine that counts from its own boot seldom. In apksim's Linux image, whose
  // /proc/version can be read (a device refuses it, a Mac has none), it is the kernel's own answer, of a JVM of any age.
  long long most = access("/proc/version", R_OK) ? 300 : 24 * 3600;
  if (age < -1 || age > most) FAIL("started %lld s ago (start %lld, %lld a second)", age, start, hz);
  return NULL;
}
const char *check_proc(void) {
  char stat[1024] = "", line[256];
  FILE *f = fopen("/proc/self/stat", "re");
  if (!f) FAIL("fopen /proc/self/stat: errno %d", errno);
  size_t n = fread(stat, 1, sizeof stat - 1, f);
  fclose(f);
  stat[n] = 0;
  const char *bad = stat_of_self(stat);
  if (bad) return bad;
  snprintf(line, sizeof line, "/proc/%d/stat", getpid());
  int fd = open(line, O_RDONLY | O_CLOEXEC);
  if (fd < 0) FAIL("open %s: errno %d", line, errno);
  ssize_t r = read(fd, stat, sizeof stat - 1);
  close(fd);
  stat[r < 0 ? 0 : r] = 0;
  if ((bad = stat_of_self(stat))) return bad;

  int pid = 0, tracer = -1, threads = 0;
  if (!(f = fopen("/proc/self/status", "re"))) FAIL("fopen /proc/self/status: errno %d", errno);
  while (fgets(line, sizeof line, f)) {
    sscanf(line, "Pid: %d", &pid);
    sscanf(line, "TracerPid: %d", &tracer);
    sscanf(line, "Threads: %d", &threads);
  }
  fclose(f);
  if (pid != getpid() || tracer != 0 || threads < 2) FAIL("status: Pid %d, TracerPid %d, Threads %d", pid, tracer, threads);
  if (access("/proc/self/stat", R_OK) || access("/proc/self/no-such-file", F_OK) != -1) FAIL("access: errno %d", errno);
  if ((fd = open("/proc/self/apksim-probe", O_RDWR | O_CREAT, 0600)) >= 0) FAIL("a file was made in /proc/self");
  if (!unlink("/proc/self/stat") || !rename("/proc/self/stat", "/proc/self/apksim-probe") || access("/proc/self/stat", R_OK)) FAIL("/proc/self/stat could be deleted or renamed");
  return "ok";
}

// The process's limits, open files and threads there, as crash reporters, leak monitors and native code that is handed a
// descriptor read them (issue 1095). [folder]: one the app may write to.
/** Whether the folder [dir] lists [name]; -1 when it cannot be opened. */
static int lists(const char *dir, long name) {
  char want[24];
  snprintf(want, sizeof want, "%ld", name);
  DIR *d = opendir(dir);
  if (!d) return -1;
  int found = 0;
  for (struct dirent *e; (e = readdir(d));) found |= !strcmp(e->d_name, want);
  closedir(d);
  return found;
}
static int limit_is(rlim_t v, const char *said) { return v == RLIM_INFINITY ? !strcmp(said, "unlimited") : strtoull(said, NULL, 10) == v; }
static const char *check_limits(void) {
  static const struct { const char *name; int resource; } rows[] = {
      {"Max open files", RLIMIT_NOFILE}, {"Max stack size", RLIMIT_STACK}, {"Max core file size", RLIMIT_CORE},
      {"Max address space", RLIMIT_AS}, {"Max pending signals", RLIMIT_SIGPENDING}, {"Max realtime timeout", RLIMIT_RTTIME}};
  char line[256];
  FILE *f = fopen("/proc/self/limits", "re");
  if (!f) FAIL("fopen /proc/self/limits: errno %d", errno);
  int seen = 0;
  while (fgets(line, sizeof line, f)) {
    for (size_t i = 0; i < sizeof rows / sizeof rows[0]; i++) {
      if (strncmp(line, rows[i].name, strlen(rows[i].name))) continue;
      char soft[32] = "", hard[32] = "";
      struct rlimit r;
      if (getrlimit(rows[i].resource, &r)) break;
      if (sscanf(line + 25, "%31s %31s", soft, hard) != 2 || !limit_is(r.rlim_cur, soft) || !limit_is(r.rlim_max, hard)) {
        fclose(f);
        FAIL("getrlimit says %llu %llu, the file %s", (unsigned long long)r.rlim_cur, (unsigned long long)r.rlim_max, line);
      }
      seen++;
    }
  }
  fclose(f);
  if (seen != (int)(sizeof rows / sizeof rows[0])) FAIL("%d of the limits in the file", seen);
  return NULL;
}
static const char *check_descriptors(const char *folder) {
  char path[512], link[64], target[512], text[8] = "";
  snprintf(path, sizeof path, "%s/proc-fd", folder);
  int fd = open(path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  if (fd < 0 || write(fd, "abcd", 4) != 4) FAIL("%s: errno %d", path, errno);
  snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
  if (lists("/proc/self/fd", fd) != 1) FAIL("/proc/self/fd does not list %d: errno %d", fd, errno);
  struct stat s, l;
  if (stat(link, &s) || !S_ISREG(s.st_mode) || s.st_size != 4) FAIL("stat %s: errno %d", link, errno);
  if (lstat(link, &l) || !S_ISLNK(l.st_mode)) FAIL("lstat %s: errno %d", link, errno);
  ssize_t n = readlink(link, target, sizeof target - 1);
  if (n <= 0) FAIL("readlink %s: errno %d", link, errno);
  target[n] = 0;
  struct stat t;
  if (stat(target, &t) || t.st_ino != s.st_ino || !strstr(target, "/proc-fd")) FAIL("%s leads to %s", link, target);
  // Opening the link opens the file again, from its start: what a library given such a path does.
  int again = open(link, O_RDONLY | O_CLOEXEC);
  if (again < 0 || read(again, text, sizeof text) != 4 || memcmp(text, "abcd", 4)) FAIL("open %s: errno %d, \"%.4s\"", link, errno, text);
  close(again);
  unlink(path);
  n = readlink(link, target, sizeof target - 1);
  target[n < 0 ? 0 : n] = 0;
  if (!strstr(target, "/proc-fd (deleted)")) FAIL("a deleted file's is \"%s\"", target);
  close(fd);
  if (lists("/proc/self/fd", fd) == 1 && readlink(link, target, sizeof target - 1) > 0 && strstr(target, "/proc-fd")) FAIL("%d is still listed", fd);

  int p[2];
  if (pipe2(p, O_CLOEXEC)) FAIL("pipe2: errno %d", errno);
  char ends[2][64] = {"", ""};
  for (int i = 0; i < 2; i++) {
    snprintf(link, sizeof link, "/proc/self/fd/%d", p[i]);
    n = readlink(link, ends[i], sizeof ends[i] - 1);
    if (n <= 0 || strncmp(ends[i], "pipe:[", 6)) FAIL("a pipe's is \"%s\", errno %d", ends[i], errno);
  }
  if (strcmp(ends[0], ends[1])) FAIL("a pipe's two ends are %s and %s", ends[0], ends[1]);
  snprintf(link, sizeof link, "/proc/self/fd/%d", p[0]);
  if ((again = open(link, O_RDONLY | O_CLOEXEC)) < 0 || write(p[1], "xy", 2) != 2 || read(again, text, 2) != 2) FAIL("a pipe by its number: errno %d", errno);
  close(again), close(p[0]), close(p[1]);
  int k = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
  snprintf(link, sizeof link, "/proc/self/fd/%d", k);
  n = readlink(link, target, sizeof target - 1);
  target[n < 0 ? 0 : n] = 0;
  close(k);
  if (strncmp(target, "socket:[", 8)) FAIL("a socket's is \"%s\"", target);
  if (access("/proc/self/fd/99999", F_OK) != -1 || errno != ENOENT) FAIL("a number that is not open: errno %d", errno);

  // Looking costs nothing: the next descriptor is the same after a hundred looks.
  int before = dup(0);
  close(before);
  for (int i = 0; i < 100; i++) lists("/proc/self/fd", 0);
  int after = dup(0);
  close(after);
  if (after > before + 20) FAIL("the next descriptor was %d, and is %d after 100 listings", before, after);
  return NULL;
}
struct worker { pthread_mutex_t lock; long tid; char own[16]; };
static void *named_worker(void *arg) {
  struct worker *w = arg;
  pthread_setname_np(pthread_self(), "proc-other");
  prctl(PR_SET_NAME, "proc-worker", 0L, 0L, 0L);  // the other way native code names a thread
  prctl(PR_GET_NAME, w->own, 0L, 0L, 0L);
  __atomic_store_n(&w->tid, (long)gettid(), __ATOMIC_SEQ_CST);
  pthread_mutex_lock(&w->lock);  // until the test has looked
  pthread_mutex_unlock(&w->lock);
  return NULL;
}
static const char *thread_is(long tid, const char *name) {
  char path[96], text[512] = "", want[64];
  snprintf(path, sizeof path, "/proc/self/task/%ld/stat", tid);
  FILE *f = fopen(path, "re");
  if (!f) FAIL("fopen %s: errno %d", path, errno);
  size_t n = fread(text, 1, sizeof text - 1, f);
  fclose(f);
  text[n] = 0;
  snprintf(want, sizeof want, "%ld (%s) ", tid, name);
  if (strncmp(text, want, strlen(want))) FAIL("%s is %s", path, text);
  snprintf(path, sizeof path, "/proc/%d/task/%ld/comm", getpid(), tid);
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  n = fd < 0 ? 0 : (size_t)read(fd, text, sizeof text - 1);
  close(fd);
  snprintf(want, sizeof want, "%s\n", name);
  if (n != strlen(want) || memcmp(text, want, n)) FAIL("%s is %.*s", path, (int)n, text);
  return NULL;
}
static const char *check_threads(void) {
  if (syscall(__NR_gettid) != gettid()) FAIL("gettid is %d, the system call %ld", gettid(), syscall(__NR_gettid));
  if (lists("/proc/self/task", gettid()) != 1) FAIL("/proc/self/task does not list this thread, %d: errno %d", gettid(), errno);
  struct worker w = {PTHREAD_MUTEX_INITIALIZER, 0, ""};
  pthread_mutex_lock(&w.lock);
  pthread_t t;
  if (pthread_create(&t, NULL, named_worker, &w)) FAIL("pthread_create");
  long tid;
  while (!(tid = __atomic_load_n(&w.tid, __ATOMIC_SEQ_CST))) usleep(1000);
  int listed = lists("/proc/self/task", tid);
  const char *bad = thread_is(tid, "proc-worker");
  // A thread may name another of its process, as the one that made it does.
  char name[16] = "";
  int named = pthread_setname_np(t, "proc-by-other"), read = pthread_getname_np(t, name, sizeof name), too_long = pthread_setname_np(t, "sixteen letters.");
  const char *renamed = thread_is(tid, "proc-by-other");
  pthread_mutex_unlock(&w.lock);
  pthread_join(t, NULL);
  if (bad) return bad;
  if (strcmp(w.own, "proc-worker")) FAIL("prctl(PR_GET_NAME) says \"%s\"", w.own);
  if (renamed) return renamed;
  if (named || read || strcmp(name, "proc-by-other")) FAIL("another thread's name: %d, %d, \"%s\"", named, read, name);
  if (too_long != ERANGE) FAIL("a name of 16 characters: %d", too_long);
  if (listed != 1) FAIL("/proc/self/task does not list a new thread, %ld", tid);
  for (int i = 0; i < 200 && lists("/proc/self/task", tid) == 1; i++) usleep(5000);  // the kernel lets go of it a moment later
  if (lists("/proc/self/task", tid) == 1) FAIL("an ended thread, %ld, is still listed", tid);
  return NULL;
}
static void *names_the_other(void *other) {
  return (void *)(long)pthread_setname_np(*(pthread_t *)other, "proc-by-other");
}
// Of the names a thread is given, by another and then by Java code of its own, the last is the one it has. On a Java thread, not the main one.
const char *check_java_names_last(JNIEnv *env) {
  pthread_t me = pthread_self(), t;
  void *named = NULL;
  char name[16] = "", own[16] = "";
  jclass c = (*env)->FindClass(env, "java/lang/Thread");
  jobject thread = (*env)->CallStaticObjectMethod(env, c, (*env)->GetStaticMethodID(env, c, "currentThread", "()Ljava/lang/Thread;"));
  jmethodID set = (*env)->GetMethodID(env, c, "setName", "(Ljava/lang/String;)V");
  if (pthread_create(&t, NULL, names_the_other, &me) || pthread_join(t, &named) || named) FAIL("naming a Java thread: %ld", (long)named);
  const char *other = thread_is(gettid(), "proc-by-other");
  if (other) return other;
  (*env)->CallVoidMethod(env, thread, set, (*env)->NewStringUTF(env, "proc-by-java"));
  const char *java = thread_is(gettid(), "proc-by-java");
  pthread_getname_np(me, name, sizeof name);
  prctl(PR_GET_NAME, own, 0L, 0L, 0L);
  if (java) return java;
  if (strcmp(name, "proc-by-java") || strcmp(own, name)) FAIL("named by Java last, a thread is \"%s\" and \"%s\"", name, own);
  return "ok";
}
const char *check_proc_lists(const char *folder) {
  const char *bad = check_limits();
  if (!bad) bad = check_descriptors(folder);
  if (!bad) bad = check_threads();
  return bad ? bad : "ok";
}
