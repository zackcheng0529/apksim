#!/bin/bash
# What an app run with --no-network can be reached on (macOS only: the launcher's sandbox and libloopback.dylib,
# through APKSIM_SANDBOX_TEST). The sandbox stops what goes out; an app that serves (it binds every address) was
# still open to other machines. Here a small program binds every address, one of this Mac's own addresses and
# nothing at all (listen alone), over IPv4 and IPv6, TCP and UDP, and each socket must end up on loopback: a client
# reaches it at 127.0.0.1 (or ::1 for an IPv6-only socket) and is refused at this Mac's network address.
# A Mac with no network address still checks where each socket was bound.
set -euo pipefail
[[ "$(uname -s)" == Darwin ]] || { echo "check-loopback-bind: macOS only, skipped"; exit 0; }
cd "$(dirname "$0")/.."
ROOT="$PWD"
[[ -f work/runtime/libloopback.dylib ]] || { echo "check-loopback-bind: no work/runtime/libloopback.dylib (scripts/build-native.sh)"; exit 1; }
T="$(cd "$(mktemp -d)" && pwd -P)"
trap 'rm -rf "$T"' EXIT
cat > "$T/binds.c" <<'C'
#include <arpa/inet.h>
#include <errno.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static int fails;
static void check(const char *what, int ok, const char *got) {
  printf("%s %s%s%s\n", ok ? "ok  " : "FAIL", what, ok ? "" : ": ", ok ? "" : got);
  if (!ok) fails = 1;
}

// Where fd is bound, as text, and its port.
static int where(int fd, char *text, size_t n) {
  struct sockaddr_storage s;
  socklen_t l = sizeof s;
  text[0] = 0;
  if (getsockname(fd, (struct sockaddr *)&s, &l) != 0) return 0;
  if (s.ss_family == AF_INET) {
    inet_ntop(AF_INET, &((struct sockaddr_in *)&s)->sin_addr, text, (socklen_t)n);
    return ntohs(((struct sockaddr_in *)&s)->sin_port);
  }
  inet_ntop(AF_INET6, &((struct sockaddr_in6 *)&s)->sin6_addr, text, (socklen_t)n);
  return ntohs(((struct sockaddr_in6 *)&s)->sin6_port);
}

// 1 when a TCP client reaches host:port, else 0 with errno's text in why.
static int reaches(int family, const char *host, int port, char *why, size_t n) {
  int c = socket(family, SOCK_STREAM, 0), r;
  if (family == AF_INET) {
    struct sockaddr_in a = {.sin_len = sizeof a, .sin_family = AF_INET, .sin_port = htons(port)};
    inet_pton(AF_INET, host, &a.sin_addr);
    r = connect(c, (struct sockaddr *)&a, sizeof a);
  } else {
    struct sockaddr_in6 a = {.sin6_len = sizeof a, .sin6_family = AF_INET6, .sin6_port = htons(port)};
    inet_pton(AF_INET6, host, &a.sin6_addr);
    r = connect(c, (struct sockaddr *)&a, sizeof a);
  }
  snprintf(why, n, "%s", r == 0 ? "connected" : strerror(errno));
  close(c);
  return r == 0;
}

int main(void) {
  char lan[64] = "", text[80], why[160], label[200];
  struct ifaddrs *list = NULL;
  if (getifaddrs(&list) == 0)
    for (struct ifaddrs *i = list; i; i = i->ifa_next)
      if (i->ifa_addr && i->ifa_addr->sa_family == AF_INET && !(i->ifa_flags & IFF_LOOPBACK) && (i->ifa_flags & IFF_UP) && !lan[0])
        inet_ntop(AF_INET, &((struct sockaddr_in *)i->ifa_addr)->sin_addr, lan, sizeof lan);
  printf("this Mac's network address: %s\n", lan[0] ? lan : "none (only where sockets are bound is checked)");

  // IPv4, every address; then this Mac's own address.
  for (int pass = 0; pass < 2; pass++) {
    if (pass == 1 && !lan[0]) break;
    int s = socket(AF_INET, SOCK_STREAM, 0);
    struct sockaddr_in a = {.sin_len = sizeof a, .sin_family = AF_INET};
    if (pass == 1) inet_pton(AF_INET, lan, &a.sin_addr);
    int b = bind(s, (struct sockaddr *)&a, sizeof a);
    listen(s, 4);
    int port = where(s, text, sizeof text);
    snprintf(label, sizeof label, "IPv4 TCP bound to %s is on 127.0.0.1", pass ? "this Mac's address" : "every address");
    check(label, b == 0 && !strcmp(text, "127.0.0.1"), text);
    check("  reached at 127.0.0.1", reaches(AF_INET, "127.0.0.1", port, why, sizeof why), why);
    if (lan[0]) check("  refused at this Mac's address", !reaches(AF_INET, lan, port, why, sizeof why), why);
    close(s);
  }

  // IPv6 that takes IPv4 too (the JDK's server sockets), every address.
  {
    int s = socket(AF_INET6, SOCK_STREAM, 0), off = 0;
    setsockopt(s, IPPROTO_IPV6, IPV6_V6ONLY, &off, sizeof off);
    struct sockaddr_in6 a = {.sin6_len = sizeof a, .sin6_family = AF_INET6};
    int b = bind(s, (struct sockaddr *)&a, sizeof a);
    listen(s, 4);
    int port = where(s, text, sizeof text);
    check("IPv6 dual TCP bound to every address is on ::ffff:127.0.0.1", b == 0 && !strcmp(text, "::ffff:127.0.0.1"), text);
    check("  reached at 127.0.0.1", reaches(AF_INET, "127.0.0.1", port, why, sizeof why), why);
    if (lan[0]) check("  refused at this Mac's address", !reaches(AF_INET, lan, port, why, sizeof why), why);
    close(s);
  }

  // IPv6 only, every address.
  {
    int s = socket(AF_INET6, SOCK_STREAM, 0), on = 1;
    setsockopt(s, IPPROTO_IPV6, IPV6_V6ONLY, &on, sizeof on);
    struct sockaddr_in6 a = {.sin6_len = sizeof a, .sin6_family = AF_INET6};
    int b = bind(s, (struct sockaddr *)&a, sizeof a);
    listen(s, 4);
    int port = where(s, text, sizeof text);
    check("IPv6-only TCP bound to every address is on ::1", b == 0 && !strcmp(text, "::1"), text);
    check("  reached at ::1", reaches(AF_INET6, "::1", port, why, sizeof why), why);
    if (lan[0]) check("  refused at this Mac's address", !reaches(AF_INET, lan, port, why, sizeof why), why);
    close(s);
  }

  // listen() with no bind before it.
  {
    int s = socket(AF_INET, SOCK_STREAM, 0);
    int l = listen(s, 4);
    int port = where(s, text, sizeof text);
    check("IPv4 TCP that listens without binding is on 127.0.0.1", l == 0 && port != 0 && !strcmp(text, "127.0.0.1"), text);
    if (lan[0]) check("  refused at this Mac's address", !reaches(AF_INET, lan, port, why, sizeof why), why);
    close(s);
  }

  // UDP, every address.
  {
    int s = socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in a = {.sin_len = sizeof a, .sin_family = AF_INET};
    int b = bind(s, (struct sockaddr *)&a, sizeof a);
    where(s, text, sizeof text);
    check("IPv4 UDP bound to every address is on 127.0.0.1", b == 0 && !strcmp(text, "127.0.0.1"), text);
    close(s);
  }

  // A bind to loopback is left alone, with its port.
  {
    int s = socket(AF_INET, SOCK_STREAM, 0);
    struct sockaddr_in a = {.sin_len = sizeof a, .sin_family = AF_INET};
    inet_pton(AF_INET, "127.0.0.1", &a.sin_addr);
    int b = bind(s, (struct sockaddr *)&a, sizeof a);
    where(s, text, sizeof text);
    check("IPv4 TCP bound to 127.0.0.1 stays there", b == 0 && !strcmp(text, "127.0.0.1"), text);
    close(s);
  }
  return fails;
}
C
cc -O1 -o "$T/binds" "$T/binds.c"
: > "$T/app.apk"
# The launcher's own sandbox and preload for --no-network. /bin/sh is a system binary, for which dyld drops the
# variable, so the test program gets it again; the launcher's value (APKSIM_PRELOADED or DYLD_INSERT_LIBRARIES) is not
# needed for that.
out="$(APKSIM_STANDBY=0 APKSIM_SANDBOX_TEST="DYLD_INSERT_LIBRARIES='$ROOT/work/runtime/libloopback.dylib' '$T/binds'; echo \"exit \$?\"" ./apksim --no-network "$T/app.apk" 2>&1 || true)"
echo "$out"
[[ "$out" == *"exit 0"* && "$out" != *FAIL* ]] || { echo "check-loopback-bind: FAILED"; exit 1; }
# Without the library the same program binds every address: the check above is the library's doing.
plain="$("$T/binds" 2>&1 || true)"
[[ "$plain" == *"FAIL IPv4 TCP bound to every address"* ]] || { echo "check-loopback-bind: FAILED: without the library every address should be bound, got: $plain"; exit 1; }
echo "check-loopback-bind: ok"
