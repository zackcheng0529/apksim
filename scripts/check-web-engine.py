#!/usr/bin/env python3
"""android.webkit.WebView with a browser engine (docs/internals/web-engine.md), in the test app's apksim://web screen.

Usage: check-web-engine.py [--port N]
Needs the engine (APKSIM_WEB_ENGINE=DIR, or work/runtime/web-engine): without one it says so and exits 0.

Pages come from a server of its own on loopback. One launch for what a page does (content for a test tool, taps, typing,
the app's JavaScript interface, navigation callbacks, history, cookies and storage, and their clearing), one under
--network-allow (a listed address loads; an unlisted one and an https one are refused by the proxy), and one with the
browser told of no proxy (the sandbox refuses what the browser tries by itself). macOS only for the last two."""
import argparse, functools, http.server, os, platform, re, socket, subprocess, sys, tempfile, threading, time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ap = argparse.ArgumentParser()
ap.add_argument("--port", type=int, default=7466)
args = ap.parse_args()
APK = ROOT / "testapks/composeapp/app/build/outputs/apk/debug/app-debug.apk"
if not (os.environ.get("APKSIM_WEB_ENGINE") or (ROOT / "work/runtime/web-engine").exists()):
    print("check-web-engine: no browser engine (APKSIM_WEB_ENGINE or work/runtime/web-engine), skipped")
    sys.exit(0)

PAGES = {
    "index.html": """<!doctype html><html><head><title>First page</title>
<meta name="viewport" content="width=device-width, initial-scale=1"></head><body><h1>Dashboard</h1>
<button aria-label="Account menu for Tester" onclick="Host.postMessage('button')">Menu</button>
<input id="code" placeholder="Enter your code"><input type="password" placeholder="Secret">
<label><input type="checkbox" onchange="Host.postMessage('box ' + this.checked)"> Remember me</label>
<a href="second.html">Go to second</a> <a href="second.html#taken">Taken link</a>
<script>
const before = 'cookie[' + document.cookie + '] stored[' + localStorage.getItem('k') + ']';
document.cookie = 'seen=yes; max-age=3600'; localStorage.setItem('k', 'v');
Host.postMessage('before ' + before);
document.getElementById('code').addEventListener('input', e => Host.postMessage('typed ' + e.target.value));
</script></body></html>""",
    "second.html": "<!doctype html><title>Second</title><h1>Second page</h1><a href='index.html'>Back home</a>",
}


def serve(folder):
    class Quiet(http.server.SimpleHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def end_headers(self):
            self.send_header("Cache-Control", "no-store")
            super().end_headers()
    handler = functools.partial(Quiet, directory=folder)
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server.server_address[1]


fails = 0


def check(what, ok, detail=""):
    global fails
    print(("ok    " if ok else "FAIL  ") + what + ("" if ok or not detail else f": {detail[:400]}"))
    fails += not ok


class Instance:
    def __init__(self, *options):
        self.log = Path(tempfile.mkstemp(prefix="check-web-engine-", suffix=".log")[1])
        self.proc = subprocess.Popen([str(ROOT / "apksim"), "--headless", "--control", str(args.port), *options, str(APK)],
                                     stdin=subprocess.DEVNULL, stdout=open(self.log, "wb"), stderr=subprocess.STDOUT,
                                     env=os.environ | {"APKSIM_STANDBY": "0", "APKSIM_LOGCAT": "1"}, start_new_session=True)
        for _ in range(300):
            try:
                self.io = socket.create_connection(("127.0.0.1", args.port), timeout=60).makefile("rw", encoding="utf-8"); break
            except OSError:
                time.sleep(0.1)
        else:
            raise SystemExit(f"check-web-engine: no control port; log {self.log}")
        self.mark = 0

    def cmd(self, c):
        self.io.write(c + "\n"); self.io.flush()
        return self.io.readline().strip()

    def text(self):
        return self.log.read_text(errors="replace")

    def wait(self, pattern, seconds=15):
        """The first match in the log after the last one found, or None."""
        end = time.time() + seconds
        while True:
            m = re.search(pattern, self.text()[self.mark:])
            if m:
                self.mark += m.end()
                return m
            if time.time() > end or self.proc.poll() is not None:
                return None
            time.sleep(0.05)

    def nodes(self, part, seconds=6):
        end = time.time() + seconds
        while True:
            n = self.cmd("nodes")
            if part in n or time.time() > end:
                return n
            time.sleep(0.2)

    def quit(self):
        try:
            self.cmd("quit"); self.proc.wait(15)
        except Exception:
            self.proc.kill()


folder = tempfile.mkdtemp(prefix="check-web-engine-www-")
for name, text in PAGES.items():
    Path(folder, name).write_text(text)
A, B = serve(folder), serve(folder)
home = f"http://127.0.0.1:{A}/index.html"

# ---- what a page does
i = Instance("--fresh")
i.cmd(f"open apksim://web?url={home}")
check("the client hears the page start and finish", bool(i.wait(rf"webpage: started {re.escape(home)}")) and bool(i.wait(r"webpage: finished \S+index.html cookie=\S* back=false")), i.text()[-400:])
i.mark = 0
check("a fresh profile: no cookie, nothing stored", bool(i.wait(r"webpage: message before cookie\[\] stored\[null\]")))
n = i.nodes('text="Dashboard" role="heading 1"')
for part in ('text="Dashboard" role="heading 1"', 'text="Account menu for Tester" role="Button"', 'hint="Enter your code" role="EditText"',
             'password-field', 'text="Remember me" role="CheckBox"', 'text="Go to second"'):
    check(f"the page's content for a test tool: {part}", part in n, n)
i.cmd("tap-text Account menu for Tester")
check("a tap reaches the page, and the page the app's JavaScript interface", bool(i.wait(r"webpage: message button")))
i.cmd("tap-text Enter your code"); time.sleep(0.5); i.cmd("type hi")
check("typing reaches the focused field", bool(i.wait(r"webpage: message typed hi")))
i.cmd("tap-text Remember me")
check("a checkbox", bool(i.wait(r"webpage: message box true")))
i.cmd("tap-text Go to second")
check("a link: the client is asked, lets it, and the next page finishes with history behind it",
      bool(i.wait(r"webpage: let \S+second.html")) and bool(i.wait(r"webpage: finished \S+second.html cookie=seen=yes back=true")), i.text()[-400:])
check("the second page's content", 'text="Second page" role="heading 1"' in i.nodes("Second page"))
i.cmd("back")
check("back: the first page again, with its cookie and storage",
      bool(i.wait(r"webpage: going back")) and bool(i.wait(r"webpage: message before cookie\[seen=yes\] stored\[v\]")), i.text()[-400:])
i.nodes("Taken link"); i.cmd("tap-text Taken link")
took = bool(i.wait(r"webpage: took \S+second.html#taken"))
time.sleep(1)
check("a link the client takes is not followed", took and "Dashboard" in i.cmd("nodes"))
i.cmd(f"open apksim://web?eval=document.title%2B1&url={home}")
check("evaluateJavascript answers", bool(i.wait(r'webpage: evaluated "First page1"')), i.text()[-300:])
i.cmd(f"open apksim://web?clear=1&url={home}")
check("CookieManager.removeAllCookies and WebStorage.deleteAllData empty the profile",
      bool(i.wait(r"webpage: cleared")) and bool(i.wait(r"webpage: message before cookie\[\] stored\[null\]")), i.text()[-400:])
i.cmd("open apksim://web?url=file:///etc/hosts")
check("a file: address is refused", bool(i.wait(r"webpage: error -?\d+ main=true file:///etc/hosts")), i.text()[-300:])
i.quit()

if platform.system() == "Darwin":
    # ---- the allow-list holds for a page
    i = Instance("--network-allow", f"127.0.0.1:{A}")
    i.cmd(f"open apksim://web?url={home}")
    check("allow-list: a listed address loads", bool(i.wait(r"webpage: finished \S+index.html")) and f"network-allow: allowed 127.0.0.1:{A}" in i.text(), i.text()[-400:])
    check("allow-list: the browser runs through the proxy", "through the allow-list proxy" in i.text())
    i.cmd(f"open apksim://web?url=http://127.0.0.1:{B}/index.html")
    check("allow-list: an unlisted address is refused by the proxy",
          bool(i.wait(rf"network-allow: refused 127.0.0.1:{B}")) and "message before" not in i.text()[i.mark:], i.text()[-400:])
    i.cmd("open apksim://web?url=https://unlisted.invalid/")
    check("allow-list: an unlisted https host is refused, and the client hears an error",
          bool(i.wait(r"webpage: error -?\d+ main=true https://unlisted.invalid/")) and "network-allow: refused unlisted.invalid:443" in i.text(), i.text()[-400:])
    i.quit()
    # ---- and it is the sandbox that holds it: a browser that asks no proxy gets nowhere
    i = Instance("--network-allow", f"127.0.0.1:{A}", "--jvm", "-Dapksim.web.direct=true")
    t0 = time.time()
    i.cmd("open apksim://web?url=http://192.0.2.1/")  # TEST-NET-1: nobody's address; without the sandbox a connect waits
    got = i.wait(r"webpage: error -?\d+ main=true http://192.0.2.1/", 20)
    check("sandbox: the browser's own connection beyond loopback is refused at once", bool(got) and time.time() - t0 < 10, i.text()[-400:])
    i.quit()

print("check-web-engine: all ok" if not fails else f"check-web-engine: FAILED ({fails})")
sys.exit(1 if fails else 0)
