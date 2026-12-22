// The launcher's fast path: hands a launch to a standby JVM that has already booted the framework (Standby.java,
// native/standby.c), instead of starting a JVM.
//
//   apksim-client launch LAUNCHER ROOT FLAGS -- ARG...   hand ARG... (-D options, then the APK) to the standby for this
//                                                        folder; if there is none, run LAUNCHER again for a cold launch
//   apksim-client sock ROOT FLAGS [N]                    print the standby socket path for ROOT and FLAGS (N: the
//                                                        paths of pool slots 0 to N-1, a line each)
//   apksim-client detach LOG CMD ARG...                  run CMD in a session of its own, output to LOG
//
// A standby is per apksim folder and sandbox flags (FLAGS: "", "n" no network, "s" no sandbox): those are fixed
// when its JVM starts. Several may wait for the same folder and flags (APKSIM_STANDBYS, a pool of up to POOL_MAX
// slots, so that several apps opened one after another all launch warm): slot 0 has the name a lone standby always
// had, and a launch takes whichever slot answers first. It changes to the launch's working directory when it takes the launch. While a launch runs, this process stands in for it: the instance writes to
// this process's terminal, and its exit code becomes this process's. If this process is killed, the instance quits.
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

// Pool slots a launch looks in (APKSIM_STANDBYS is capped to this by the launcher). A connect to a name nobody
// listens on fails at once, so looking in empty slots costs microseconds.
#define POOL_MAX 8

// Sockets an instance hands the one that takes its place (`adb install` of a new build: the adb connection), at most.
#define HAND_MAX 8

static void sock_path(char *out, size_t n, const char *root, const char *flags, int slot) {
  // FNV-1a over everything a standby's JVM fixes at its start: the apksim folder and the sandbox flags, and the pool
  // slot past the first, so that slot 0 keeps the name a lone standby always had. (Not the working directory: the
  // standby moves to the launch's.)
  uint64_t h = 1469598103934665603ULL;
  char slotname[16];
  snprintf(slotname, sizeof slotname, "p%d", slot);
  const char *parts[3] = {root, flags, slotname};
  for (int i = 0; i < (slot > 0 ? 3 : 2); i++) {
    for (const char *p = parts[i]; *p; p++) h = (h ^ (unsigned char) *p) * 1099511628211ULL;
    h = (h ^ '|') * 1099511628211ULL;
  }
  const char *tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = "/tmp/";
  snprintf(out, n, "%s%sapksim-standby-%016llx.sock", tmp, tmp[strlen(tmp) - 1] == '/' ? "" : "/", (unsigned long long) h);
}

static long long now_ms(void) {
  struct timeval tv;
  gettimeofday(&tv, NULL);
  return (long long) tv.tv_sec * 1000 + tv.tv_usec / 1000;
}

// How long ago a standby started booting (its pid file's age), in ms, or -1.
static long long age_ms(const char *pidfile) {
  struct stat st;
  if (stat(pidfile, &st) != 0) return -1;
#ifdef __APPLE__
  long long t = (long long) st.st_mtimespec.tv_sec * 1000 + st.st_mtimespec.tv_nsec / 1000000;
#else
  long long t = (long long) st.st_mtim.tv_sec * 1000 + st.st_mtim.tv_nsec / 1000000;
#endif
  return now_ms() - t;
}

static int pid_alive(const char *pidfile) {
  FILE *f = fopen(pidfile, "r");
  if (!f) return 0;
  long pid = 0;
  int ok = fscanf(f, "%ld", &pid) == 1;
  fclose(f);
  return ok && pid > 0 && (kill((pid_t) pid, 0) == 0 || errno == EPERM);
}

static int try_connect(const char *path) {
  struct sockaddr_un addr;
  memset(&addr, 0, sizeof addr);
  addr.sun_family = AF_UNIX;
  strncpy(addr.sun_path, path, sizeof addr.sun_path - 1);
  int fd = socket(AF_UNIX, SOCK_STREAM, 0);
  if (fd < 0) return -1;
  if (connect(fd, (struct sockaddr *) &addr, sizeof addr) != 0) {
    close(fd);
    return -1;
  }
  return fd;
}

static int read_full(int fd, void *buf, size_t n) {
  size_t got = 0;
  while (got < n) {
    ssize_t r = read(fd, (char *) buf + got, n - got);
    if (r < 0 && errno == EINTR) continue;
    if (r <= 0) return -1;
    got += (size_t) r;
  }
  return 0;
}

// The sockets the instance before this launch handed over, open in this process: "fds=N:N" in APKSIM_RESTART (below, or
// passed on by a launcher this process ran). Returns how many.
static int handed_fds(int *out) {
  const char *s = getenv("APKSIM_RESTART");
  if (!s || !(s = strstr(s, ";fds="))) return 0;
  int n = 0;
  for (s += 5; n < HAND_MAX && *s >= '0' && *s <= '9'; s++) {
    char *end;
    out[n] = (int) strtol(s, &end, 10);
    if (fcntl(out[n], F_GETFD) < 0) return 0;  // not a launch's own: nothing is handed over
    n++;
    s = end;
    if (*s != ':') break;
  }
  return n;
}

// Reads the instance's answer's first bytes, and the sockets that came with them. Returns -1 at the connection's end.
static int read_answer(int fd, unsigned char x[5], int *fds, int *n) {
  char control[CMSG_SPACE(HAND_MAX * sizeof(int))];
  struct iovec iov = {x, 5};
  struct msghdr msg;
  memset(&msg, 0, sizeof msg);
  msg.msg_iov = &iov;
  msg.msg_iovlen = 1;
  msg.msg_control = control;
  msg.msg_controllen = sizeof control;
  ssize_t r;
  do r = recvmsg(fd, &msg, 0); while (r < 0 && errno == EINTR);
  if (r <= 0) return -1;
  struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
  if (cm && cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
    *n = (int) ((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int));
    memcpy(fds, CMSG_DATA(cm), (size_t) *n * sizeof(int));
  }
  return r < 5 ? read_full(fd, x + r, (size_t) (5 - r)) : 0;
}

// Hands the launch to the standby at the other end of fd. Returns -1 if it did not take it (it declined, or another
// launch got it first: a standby accepts one connection and closes its socket, so a second launch that connected in
// the meantime is never answered), and the instance's exit code once it has; an app's restart execs the launcher.
static int handoff(int fd, long long t0, const char *launcher, int argc, char **argv, int sep, int *code) {
  // Message: T0, the working directory, then the launch's arguments, NUL-separated.
  char cwd[4096];
  if (!getcwd(cwd, sizeof cwd)) cwd[0] = 0;
  size_t len = 0;
  char t0s[32];
  snprintf(t0s, sizeof t0s, "%lld", t0);
  len += strlen(t0s) + 1 + strlen(cwd) + 1;
  for (int i = 6; i < sep; i++) len += strlen(argv[i]) + 1;
  char *body = malloc(len);
  char *p = body;
  p = stpcpy(p, t0s) + 1;
  p = stpcpy(p, cwd) + 1;
  for (int i = 6; i < sep; i++) p = stpcpy(p, argv[i]) + 1;
  uint32_t n = (uint32_t) len;
  int fds[3 + HAND_MAX] = {0, 1, 2};
  int handed = handed_fds(fds + 3);
  size_t fdlen = (size_t) (3 + handed) * sizeof(int);
  char control[CMSG_SPACE(sizeof fds)];
  memset(control, 0, sizeof control);
  struct iovec iov = {&n, sizeof n};
  struct msghdr msg;
  memset(&msg, 0, sizeof msg);
  msg.msg_iov = &iov;
  msg.msg_iovlen = 1;
  msg.msg_control = control;
  msg.msg_controllen = CMSG_SPACE(fdlen);
  struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
  cm->cmsg_level = SOL_SOCKET;
  cm->cmsg_type = SCM_RIGHTS;
  cm->cmsg_len = CMSG_LEN(fdlen);
  memcpy(CMSG_DATA(cm), fds, fdlen);
  signal(SIGPIPE, SIG_IGN);
  char ack = 0;
  if (sendmsg(fd, &msg, 0) == (ssize_t) sizeof n && write(fd, body, len) == (ssize_t) len && read_full(fd, &ack, 1) == 0 &&
      ack == 'A') {
    // The launch is the standby's now. Wait for its exit code; Ctrl-C or a kill ends this process, and the
    // instance, seeing the connection close, quits too.
    for (int i = 0; i < handed; i++) close(fds[3 + i]);  // the instance's own now: they close when it closes them
    unsigned char x[5];
    int next[HAND_MAX], nnext = 0;
    if (read_answer(fd, x, next, &nnext) != 0) return *code = 134, 1;  // the instance died without an exit code (crashed)
    if (x[0] == 'X') return *code = (x[1] << 24) | (x[2] << 16) | (x[3] << 8) | x[4], 1;
    if (x[0] == 'R') {
      // The app restarted its process (Restarts.java, issue 658): the same launch again, from this process, which
      // the shell and the terminal still know as the launch. What the new instance keeps of the old one (its data
      // slot, control port, window position) travels in APKSIM_RESTART, which the launcher passes on.
      uint32_t plen = ((uint32_t) x[1] << 24) | (x[2] << 16) | (x[3] << 8) | x[4];
      char payload[4097 + 5 + HAND_MAX * 12];
      if (plen > 4096 || read_full(fd, payload, plen) != 0) return *code = 134, 1;
      payload[plen] = 0;
      for (int i = 0; i < nnext; i++) {
        size_t at = strlen(payload);
        snprintf(payload + at, sizeof payload - at, "%s%d", i == 0 ? ";fds=" : ":", next[i]);
      }
      // Until the old instance has gone (its end closes the connection): it holds the data slot and the port. At
      // most 10 s; the new instance then waits for the slot itself.
      struct pollfd pf = {fd, POLLIN, 0};
      long long until = now_ms() + 10000;
      char b;
      while (now_ms() < until) {
        if (poll(&pf, 1, 200) <= 0) continue;
        ssize_t r = read(fd, &b, 1);
        if (r == 0 || (r < 0 && errno != EINTR)) break;
      }
      close(fd);
      setenv("APKSIM_RESTART", payload, 1);
      char now[32];
      snprintf(now, sizeof now, "%lld", now_ms());
      setenv("APKSIM_T0", now, 1);
      char **again = calloc((size_t) argc + 2, sizeof(char *));
      int n = 0;
      again[n++] = (char *) launcher;
      for (int i = sep + 1; i < argc; i++) again[n++] = argv[i];
      again[n] = NULL;
      execv(launcher, again);
      perror("apksim-client: exec launcher");
      return *code = 127, 1;
    }
    return *code = 134, 1;
  }
  free(body);
  close(fd);
  return 0;
}

static int launch(int argc, char **argv) {
  // argv: launch LAUNCHER ROOT FLAGS -- ARG...
  const char *launcher = argv[2], *root = argv[3], *flags = argv[4];
  // The message arguments run up to a second "--"; after it come the launcher's own arguments, for a cold launch.
  int sep = argc;
  for (int i = 6; i < argc; i++) {
    if (strcmp(argv[i], "--") == 0) {
      sep = i;
      break;
    }
  }
  const char *t0env = getenv("APKSIM_T0");
  long long t0 = t0env && *t0env ? atoll(t0env) : now_ms();
  char path[POOL_MAX][1024], pidfile[POOL_MAX][1100];
  for (int s = 0; s < POOL_MAX; s++) {
    sock_path(path[s], sizeof path[s], root, flags, s);
    snprintf(pidfile[s], sizeof pidfile[s], "%s.pid", path[s]);
  }
  // Any ready standby, slot 0 first (the only one unless APKSIM_STANDBYS asked for more).
  int fd = -1, declined = 0;
  for (int s = 0; s < POOL_MAX; s++) {
    if ((fd = try_connect(path[s])) < 0) continue;
    int code;
    if (handoff(fd, t0, launcher, argc, argv, sep, &code)) return code;
    fd = -1, declined = 1;
  }
  // None ready, but one booting (~2.2 s to ready, a cold launch ~1.3 s): wait for the oldest that is past the first
  // second of it, and give up on one that is slow (a busy machine) after 6 s in all.
  int booting = -1;
  long long oldest = -1;
  for (int s = 0; s < POOL_MAX; s++) {
    if (!pid_alive(pidfile[s])) continue;
    long long age = age_ms(pidfile[s]);
    if (age > oldest) oldest = age, booting = s;
  }
  if (booting >= 0 && oldest >= 1000) {
    long long deadline = now_ms() + (6000 - oldest);
    while (fd < 0 && pid_alive(pidfile[booting]) && now_ms() < deadline) {
      usleep(2000);
      fd = try_connect(path[booting]);
    }
    if (fd >= 0) {
      int code;
      if (handoff(fd, t0, launcher, argc, argv, sep, &code)) return code;
      declined = 1;
    }
  }
  // No standby (or it declined): a cold launch, the same arguments through the launcher, which says why when asked
  // (issue 577: a beamed launch's log).
  if (getenv("APKSIM_BEAM_SANDBOX") || getenv("APKSIM_COLD_WHY_LOG")) {
    char why[1300];
    if (declined) snprintf(why, sizeof why, "the standby %s declined the launch, or another launch took it", flags);
    else if (booting >= 0) {
      if (oldest < 1000) snprintf(why, sizeof why, "the standby %s was still booting (%lld ms old: the hand-off waits only for one past 1 s)", flags, oldest);
      else snprintf(why, sizeof why, "the standby %s was still booting after 6 s", flags);
    } else snprintf(why, sizeof why, "no standby named %s (%s)", flags, path[0]);
    setenv("APKSIM_COLD_WHY", why, 1);
  }
  setenv("APKSIM_STANDBY", "cold", 1);
  char t0buf[32];
  snprintf(t0buf, sizeof t0buf, "%lld", t0);
  setenv("APKSIM_T0", t0buf, 1);
  char **args = calloc((size_t) argc + 2, sizeof(char *));
  int k = 0;
  args[k++] = (char *) launcher;
  for (int i = sep + 1; i < argc; i++) args[k++] = argv[i];
  args[k] = NULL;
  execv(launcher, args);
  perror("apksim-client: exec launcher");
  return 127;
}

int main(int argc, char **argv) {
  if (argc >= 4 && strcmp(argv[1], "sock") == 0) {
    char path[1024];
    int n = argc >= 5 ? atoi(argv[4]) : 0;
    if (n > POOL_MAX) n = POOL_MAX;
    for (int s = 0; s < (n > 0 ? n : 1); s++) {
      sock_path(path, sizeof path, argv[2], argv[3], s);
      puts(path);
    }
    return 0;
  }
  if (argc >= 4 && strcmp(argv[1], "detach") == 0) {
    pid_t pid = fork();
    if (pid < 0) return 1;
    if (pid > 0) return 0;
    setsid();
    int in = open("/dev/null", O_RDONLY);
    int out = open(argv[2], O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (in >= 0) dup2(in, 0);
    if (out >= 0) {
      dup2(out, 1);
      dup2(out, 2);
    }
    for (int i = 3; i < 256; i++) close(i);
    signal(SIGHUP, SIG_IGN);
    execv(argv[3], argv + 3);
    _exit(127);
  }
  if (argc >= 6 && strcmp(argv[1], "launch") == 0 && strcmp(argv[5], "--") == 0) return launch(argc, argv);
  fprintf(stderr, "usage: apksim-client launch LAUNCHER ROOT FLAGS -- ARG... [-- ORIG...] | sock ROOT FLAGS [N] | detach LOG CMD...\n");
  return 2;
}
