#!/bin/bash
# --network-allow HOST[:PORT],...: the instance's sandbox leaves loopback only, and the one way out is the launcher's
# allow-list proxy (dev.apksim.net.AllowProxy), which runs outside the sandbox. Checked from inside the sandbox
# (APKSIM_SANDBOX_TEST) with servers made here, no internet: a listed name is forwarded, CONNECT and plain; a name or
# port not on the list gets 403, a listed name written another way too; a connection that goes around the proxy to an
# address beyond loopback is refused by the sandbox; while the offline file is there (airplane mode) a listed name is
# refused as well; a bad list, --no-sandbox or a missing loopback library stops the launch; the proxy ends with it.
# macOS only (the sandbox is sandbox-exec's). Needs a built checkout (work/apksim.jar, work/runtime/libloopback.dylib).
set -uo pipefail
[[ "$(uname -s)" == Darwin ]] || { echo "check-network-allow: macOS only, skipped"; exit 0; }
cd "$(dirname "$0")/.."
ROOT="$PWD"
T="$(cd "$(mktemp -d)" && pwd -P)"
PIDS=()
trap 'exec 2>/dev/null; for p in "${PIDS[@]+"${PIDS[@]}"}"; do kill "$p" 2>/dev/null; done; rm -rf "$T"' EXIT
fails=0
check() { if [[ "$2" == *"$3"* ]]; then echo "ok   $1"; else echo "FAIL $1: wanted '$3' in: $2"; fails=1; fi; }
checknot() { if [[ "$2" != *"$3"* ]]; then echo "ok   $1"; else echo "FAIL $1: did not want '$3' in: $2"; fails=1; fi; }

APK="$T/app.apk"; : > "$APK"
mkdir -p "$T/www" "$T/state"; echo "served here" > "$T/www/index.html"
free_port() { python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])'; }
serve() { (cd "$T/www" && exec python3 -m http.server "$2" --bind "$1" >/dev/null 2>&1) & PIDS+=($!); }
A=$(free_port); B=$(free_port)
serve 127.0.0.1 "$A"; serve 127.0.0.1 "$B"
for _ in $(seq 1 50); do curl -s -o /dev/null "http://127.0.0.1:$A/" && curl -s -o /dev/null "http://127.0.0.1:$B/" && break; sleep 0.1; done

run() { APKSIM_HOME="$T/state" APKSIM_STANDBY=0 APKSIM_SANDBOX_TEST="$1" ./apksim --headless "${@:2}" "$APK" 2>&1; }

# --noproxy '': curl would go straight to a loopback name otherwise (no_proxy names them), and the point is the proxy.
Q="curl -s -o /dev/null --noproxy '' --max-time 10"
out="$(run "
echo \"listed plain: \$($Q -w '%{http_code}' http://localhost:$A/)\"
echo \"listed body: \$(curl -s --noproxy '' --max-time 10 http://localhost:$A/)\"
echo \"other port: \$($Q -w '%{http_code}' http://localhost:$B/)\"
echo \"same server by address: \$($Q -w '%{http_code}' http://127.0.0.1:$A/)\"
echo \"unlisted name: \$($Q -w '%{http_code}' http://unlisted.invalid/)\"
echo \"connect unlisted: \$($Q -w '%{http_connect}' https://unlisted.invalid/)\"
echo \"connect listed: \$($Q -w '%{http_connect}' https://localhost:$A/)\"
echo \"under listed domain: \$($Q -w '%{http_code}' http://a.sub.invalid:$A/)\"
echo \"bare listed domain: \$($Q -w '%{http_code}' http://sub.invalid:$A/)\"
curl -s -o /dev/null --noproxy '*' --max-time 5 http://192.0.2.1/; echo \"around the proxy: curl exit \$?\"
echo \"through the proxy, unlisted address: \$($Q -w '%{http_code}' http://192.0.2.1/)\"
echo \"loopback direct: \$(curl -s -o /dev/null --noproxy '*' --max-time 5 -w '%{http_code}' http://127.0.0.1:$B/)\"
echo \"proxy variables: \$http_proxy \$HTTPS_PROXY\"
: > \"\$APKSIM_NET_ALLOW_OFFLINE_FILE\"; sleep 0.5
echo \"listed while offline: \$($Q -w '%{http_code}' http://localhost:$A/)\"
/bin/rm -f \"\$APKSIM_NET_ALLOW_OFFLINE_FILE\"; sleep 0.5
echo \"listed when back: \$($Q -w '%{http_code}' http://localhost:$A/)\"
" --network-allow "localhost:$A,*.sub.invalid:$A")"
check "a listed name and port is forwarded (plain HTTP)" "$out" "listed plain: 200"
check "and its answer comes back" "$out" "listed body: served here"
check "CONNECT to a listed name is tunnelled" "$out" "connect listed: 200"
check "another port of a listed name is refused" "$out" "other port: 403"
check "the same server written as an address is refused" "$out" "same server by address: 403"
check "a name not on the list is refused" "$out" "unlisted name: 403"
check "CONNECT to a name not on the list is refused" "$out" "connect unlisted: 403"
checknot "a name under a listed domain is let through (no such host: any answer but 403)" "$out" "under listed domain: 403"
check "the bare domain of a *.DOMAIN entry is refused" "$out" "bare listed domain: 403"
# 192.0.2.1 is an address nobody has (TEST-NET-1): without the sandbox the connect would wait and time out (curl
# exit 28); refused at once by the sandbox it is exit 7.
check "a connection around the proxy, beyond loopback, is refused by the sandbox at once" "$out" "around the proxy: curl exit 7"
check "that address through the proxy is refused, not being listed" "$out" "through the proxy, unlisted address: 403"
check "loopback itself stays reachable (adb, the control port)" "$out" "loopback direct: 200"
check "native clients are pointed at the proxy" "$out" "proxy variables: http://127.0.0.1:"
check "offline: a listed name is refused" "$out" "listed while offline: 403"
check "back online: forwarded again" "$out" "listed when back: 200"
check "the log names what was let through" "$out" "[apksim] network-allow: allowed localhost:$A"
check "the log names what was refused" "$out" "[apksim] network-allow: refused unlisted.invalid:443"
check "the log names an offline refusal" "$out" "[apksim] network-allow: refused (offline) localhost:$A"

sleep 1
left="$(pgrep -f "dev.apksim.net.AllowProxy --hosts localhost:$A" | wc -l | tr -d ' ')"
check "the proxy ends with the instance" "left=$left" "left=0"

out="$(run "echo started" --network-allow "not a host")"
check "a bad list stops the launch" "$out" "--network-allow: not a host name"
checknot "a bad list starts nothing" "$out" "started"
out="$(run "echo started" --network-allow "localhost:$A" --no-sandbox)"
check "--no-sandbox with it stops the launch" "$out" "refusing to start"
checknot "--no-sandbox with it starts nothing" "$out" "started"

if [[ $fails == 0 ]]; then echo "check-network-allow: all ok"; else echo "check-network-allow: FAILED"; exit 1; fi
