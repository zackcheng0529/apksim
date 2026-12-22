// The standby side of a warm launch (see Standby.java and native/apksim-client.c).
// A standby JVM has booted the framework and listens on a Unix socket. The launcher's client connects and sends one
// message: the launch's arguments plus its own stdin, stdout and stderr (SCM_RIGHTS). The standby puts those on fds
// 0-2, acknowledges, and from then on is that launch: its output reaches the user's terminal, and when it exits it
// sends the exit code back, which the client exits with. If the client goes away (Ctrl-C, terminal closed), the
// connection's end of file tells the instance to quit.
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

static int conn = -1;
static int pending[3] = {-1, -1, -1};

// Sockets an instance hands its successor (AdbServer's connections, when `adb install` puts a new build in place):
// through the launcher's client from one standby to the next, or kept open by the exec of a cold launch.
#define HAND_MAX 8
static int handed[HAND_MAX];
static int nhanded = 0;

static void drop_handed(void) {
  for (int i = 0; i < nhanded; i++) close(handed[i]);
  nhanded = 0;
}

JNIEXPORT jint JNICALL Java_dev_apksim_Standby_nativeListen(JNIEnv *env, jclass c, jstring jpath) {
  const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
  struct sockaddr_un addr;
  memset(&addr, 0, sizeof addr);
  addr.sun_family = AF_UNIX;
  if (strlen(path) >= sizeof addr.sun_path) {
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return -ENAMETOOLONG;
  }
  strcpy(addr.sun_path, path);
  // Bind under a temporary name and rename into place, so a client never finds the name before it accepts.
  char tmp[sizeof addr.sun_path + 8];
  snprintf(tmp, sizeof tmp, "%s.%d", path, (int) getpid());
  struct sockaddr_un taddr = addr;
  if (strlen(tmp) >= sizeof taddr.sun_path) {
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return -ENAMETOOLONG;
  }
  strcpy(taddr.sun_path, tmp);
  int fd = socket(AF_UNIX, SOCK_STREAM, 0);
  unlink(tmp);
  int rc = fd < 0 ? -errno : 0;
  if (rc == 0 && bind(fd, (struct sockaddr *) &taddr, sizeof taddr) != 0) rc = -errno;
  if (rc == 0 && listen(fd, 4) != 0) rc = -errno;
  if (rc == 0 && rename(tmp, path) != 0) rc = -errno;
  (*env)->ReleaseStringUTFChars(env, jpath, path);
  if (rc != 0) {
    if (fd >= 0) close(fd);
    unlink(tmp);
    return rc;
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

// Waits up to timeoutMs for a launch. Returns its message (NUL-separated strings), or null on timeout. The caller then
// takes the launch (nativeAdopt) or turns it down (nativeDecline).
JNIEXPORT jbyteArray JNICALL Java_dev_apksim_Standby_nativeAccept(JNIEnv *env, jclass c, jint lfd, jint timeoutMs) {
  for (;;) {
    struct pollfd p = {lfd, POLLIN, 0};
    int n = poll(&p, 1, timeoutMs);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return NULL;
    int fd = accept(lfd, NULL, NULL);
    if (fd < 0) continue;
    uint32_t len = 0;
    char control[CMSG_SPACE((3 + HAND_MAX) * sizeof(int))];
    struct iovec iov = {&len, sizeof len};
    struct msghdr msg;
    memset(&msg, 0, sizeof msg);
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof control;
    ssize_t r;
    do r = recvmsg(fd, &msg, MSG_WAITALL); while (r < 0 && errno == EINTR);
    int fds[3] = {-1, -1, -1};
    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    if (cm && cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS && cm->cmsg_len >= CMSG_LEN(3 * sizeof(int))
        && cm->cmsg_len <= CMSG_LEN((3 + HAND_MAX) * sizeof(int))) {
      memcpy(fds, CMSG_DATA(cm), sizeof fds);
      nhanded = (int) ((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int)) - 3;
      memcpy(handed, CMSG_DATA(cm) + sizeof fds, (size_t) nhanded * sizeof(int));
    }
    char *body = NULL;
    int ok = r == (ssize_t) sizeof len && fds[2] >= 0 && len < (1u << 20);
    if (ok) {
      body = malloc(len ? len : 1);
      ok = body && read_full(fd, body, len) == 0;
    }
    if (!ok) {
      // Not a launch (or a broken one): forget it and keep waiting.
      for (int i = 0; i < 3; i++) if (fds[i] >= 0) close(fds[i]);
      drop_handed();
      free(body);
      close(fd);
      continue;
    }
    memcpy(pending, fds, sizeof fds);
    conn = fd;
    jbyteArray out = (*env)->NewByteArray(env, (jsize) len);
    (*env)->SetByteArrayRegion(env, out, 0, (jsize) len, (jbyte *) body);
    free(body);
    return out;
  }
}

JNIEXPORT void JNICALL Java_dev_apksim_Standby_nativeClose(JNIEnv *env, jclass c, jint fd) {
  close(fd);
}

// Takes the launch: its stdio onto fds 0-2, and tells the client (which then waits for the exit code).
JNIEXPORT jboolean JNICALL Java_dev_apksim_Standby_nativeAdopt(JNIEnv *env, jclass c) {
  for (int i = 0; i < 3; i++) {
    dup2(pending[i], i);
    close(pending[i]);
    pending[i] = -1;
  }
  char b = 'A';
  return conn >= 0 && write(conn, &b, 1) == 1;
}

// Turns the launch down: the client then makes a cold launch itself.
JNIEXPORT void JNICALL Java_dev_apksim_Standby_nativeDecline(JNIEnv *env, jclass c) {
  for (int i = 0; i < 3; i++) {
    if (pending[i] >= 0) close(pending[i]);
    pending[i] = -1;
  }
  drop_handed();
  if (conn >= 0) close(conn);
  conn = -1;
}

// The sockets the launch brought after its stdio, in the order the last instance named them.
JNIEXPORT jintArray JNICALL Java_dev_apksim_Standby_nativeHanded(JNIEnv *env, jclass c) {
  jintArray out = (*env)->NewIntArray(env, nhanded);
  jint n[HAND_MAX];
  for (int i = 0; i < nhanded; i++) n[i] = handed[i];
  if (out) (*env)->SetIntArrayRegion(env, out, 0, nhanded, n);
  nhanded = 0;
  return out;
}

// Puts the connection FD, which the last instance (or this one, in AdbServer's hand-over) had, behind the connected
// socket ONTO of java.net, whose own connection ends. SO_LINGER 0 kept Java's close there from shutting it down: closing
// it is an ordinary close from here on. False when FD is no socket.
JNIEXPORT jboolean JNICALL Java_dev_apksim_Standby_nativeTakeSocket(JNIEnv *env, jclass c, jint fd, jint onto) {
  struct linger off = {0, 0};
  if (setsockopt(fd, SOL_SOCKET, SO_LINGER, &off, sizeof off) != 0) return JNI_FALSE;
  int f = fcntl(fd, F_GETFL);
  if (f >= 0) fcntl(fd, F_SETFL, f & ~O_NONBLOCK);
  if (dup2(fd, onto) < 0) return JNI_FALSE;
  fcntl(onto, F_SETFD, FD_CLOEXEC);
  close(fd);
  return JNI_TRUE;
}

// Blocks until the client goes away.
JNIEXPORT void JNICALL Java_dev_apksim_Standby_nativeAwaitHangup(JNIEnv *env, jclass c) {
  char b;
  for (;;) {
    ssize_t r = read(conn, &b, 1);
    if (r == 0 || (r < 0 && errno != EINTR)) return;
  }
}

JNIEXPORT jboolean JNICALL Java_dev_apksim_Standby_nativeChdir(JNIEnv *env, jclass c, jstring jdir) {
  const char *dir = (*env)->GetStringUTFChars(env, jdir, NULL);
  int ok = chdir(dir) == 0;
  (*env)->ReleaseStringUTFChars(env, jdir, dir);
  return ok;
}

JNIEXPORT void JNICALL Java_dev_apksim_Standby_nativeSendExit(JNIEnv *env, jclass c, jint code) {
  if (conn < 0) return;
  unsigned char b[5] = {'X', (unsigned char) (code >> 24), (unsigned char) (code >> 16), (unsigned char) (code >> 8),
                        (unsigned char) code};
  ssize_t r;
  do r = write(conn, b, sizeof b); while (r < 0 && errno == EINTR);
}

// Ends a test run's process at once (Standby.leave): no JVM exit, no exit handlers of the app's libraries. Standard output
// and error may hold text an app's native code printed (exit would flush them); nothing else is ours to flush.
JNIEXPORT void JNICALL Java_dev_apksim_Standby_nativeLeave(JNIEnv *env, jclass c, jint code) {
  fflush(stdout);
  fflush(stderr);
  _exit(code);
}

// The app restarted its process (Restarts.java, issue 658): tells the client, which waits for this process to end and
// runs the launch again with PAYLOAD in APKSIM_RESTART. 'R', the length, the bytes; the sockets to hand over go with the
// first of them.
JNIEXPORT jboolean JNICALL Java_dev_apksim_Standby_nativeSendRestart(JNIEnv *env, jclass c, jbyteArray jpayload, jintArray jkeep) {
  if (conn < 0) return JNI_FALSE;
  jsize n = (*env)->GetArrayLength(env, jpayload);
  if (n < 0 || n > 4096) return JNI_FALSE;
  unsigned char b[5 + 4096] = {'R', (unsigned char) (n >> 24), (unsigned char) (n >> 16), (unsigned char) (n >> 8), (unsigned char) n};
  (*env)->GetByteArrayRegion(env, jpayload, 0, n, (jbyte *) (b + 5));
  size_t sent = 0, len = (size_t) n + 5;
  int keep[HAND_MAX];
  jsize k = (*env)->GetArrayLength(env, jkeep);
  if (k > HAND_MAX) return JNI_FALSE;
  if (k > 0) {
    (*env)->GetIntArrayRegion(env, jkeep, 0, k, (jint *) keep);
    char control[CMSG_SPACE(sizeof keep)];
    memset(control, 0, sizeof control);
    struct iovec iov = {b, len};
    struct msghdr msg;
    memset(&msg, 0, sizeof msg);
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = CMSG_SPACE((size_t) k * sizeof(int));
    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN((size_t) k * sizeof(int));
    memcpy(CMSG_DATA(cm), keep, (size_t) k * sizeof(int));
    ssize_t r;
    do r = sendmsg(conn, &msg, 0); while (r < 0 && errno == EINTR);
    if (r <= 0) return JNI_FALSE;
    sent = (size_t) r;
  }
  while (sent < len) {
    ssize_t r = write(conn, b + sent, len - sent);
    if (r < 0 && errno == EINTR) continue;
    if (r <= 0) return JNI_FALSE;
    sent += (size_t) r;
  }
  return JNI_TRUE;
}

// A cold launch restarting (no client stands in for it): this process becomes the new JVM, so the shell that waits for
// it, its terminal, its PID (the scratch folder and the sandbox's rules name it) and its sandbox all stay. Every
// descriptor but stdin, stdout, stderr and the sockets handed over closes at the exec (the control port's listener, the
// data slot's lock). Returns errno when the exec failed; never returns otherwise.
JNIEXPORT jint JNICALL Java_dev_apksim_Standby_nativeExec(JNIEnv *env, jclass c, jobjectArray jargv, jintArray jkeep) {
  jsize n = (*env)->GetArrayLength(env, jargv);
  char **argv = calloc((size_t) n + 1, sizeof(char *));
  if (!argv || n < 1) return ENOMEM;
  for (jsize i = 0; i < n; i++) {
    jstring js = (jstring) (*env)->GetObjectArrayElement(env, jargv, i);
    const char *u = (*env)->GetStringUTFChars(env, js, NULL);
    argv[i] = strdup(u);
    (*env)->ReleaseStringUTFChars(env, js, u);
  }
  // Launch times count from here (Timing reads APKSIM_T0), not from the first launch's start.
  struct timeval tv;
  gettimeofday(&tv, NULL);
  char t0[32];
  snprintf(t0, sizeof t0, "%lld", (long long) tv.tv_sec * 1000 + tv.tv_usec / 1000);
  setenv("APKSIM_T0", t0, 1);
#ifdef __APPLE__
  // The runtime's preloads, which took themselves out of this JVM's environment (devicepaths.c take_preload_variable).
  const char *preloaded = getenv("APKSIM_PRELOADED");
  if (preloaded) setenv("DYLD_INSERT_LIBRARIES", preloaded, 1);
#endif
  struct rlimit rl;
  int max = getrlimit(RLIMIT_NOFILE, &rl) == 0 && rl.rlim_cur != RLIM_INFINITY && rl.rlim_cur < 65536 ? (int) rl.rlim_cur : 65536;
  for (int fd = 3; fd < max; fd++) {
    int f = fcntl(fd, F_GETFD);
    if (f >= 0) fcntl(fd, F_SETFD, f | FD_CLOEXEC);
  }
  jint keep[HAND_MAX];
  jsize k = (*env)->GetArrayLength(env, jkeep);
  if (k > HAND_MAX) k = HAND_MAX;
  (*env)->GetIntArrayRegion(env, jkeep, 0, k, keep);
  for (jsize i = 0; i < k; i++) fcntl(keep[i], F_SETFD, 0);
  sigset_t none;
  sigemptyset(&none);
  sigprocmask(SIG_SETMASK, &none, NULL);
  execv(argv[0], argv);
  return errno;
}
