#!/usr/bin/env python3
"""Flutter apps, with the APK's own engine: testapks/flutter-fixture, one case per feature, one line per case.

Usage: flutter-check.py [APK] [--port N] [--launcher PATH] [--out DIR] [--only CASE,...] [--skip CASE,...] [--list]
                        [-- APKSIM_OPTION...]
  APK         default work/flutter-fixture/flutter-fixture-arm64-v8a-release.apk (testapks/flutter-fixture/build.sh)
  --launcher  the apksim to run (default this checkout's)
  --out       where the log and the pictures go (default work/flutter-check)

It launches the APK headless and opens each route with its deep link (`open flutterfixture://app/ROUTE`), then holds
together what three witnesses say: the app's own "fixture ROUTE KEY=VALUE" lines, the pixels of `shot`, and `nodes`
(the semantics tree Flutter's AccessibilityBridge publishes). Every route's first check is its band, a strip in the
route's own colour across the top, so "ran" and "drew" fail apart. Taps go where the app says a widget is ("fixture
spot NAME=X,Y"), so a missing accessibility tree fails only the cases about it. An app that dies fails the case it
died in and is launched again for the next. Exit 0 when every case passes, 1 otherwise."""
import argparse, json, os, re, shutil, signal, socket, ssl, struct, subprocess, sys, tempfile, threading, time, zipfile, zlib
from array import array
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LINK = "flutterfixture://app/"
argv, extra = (sys.argv[1:sys.argv.index("--")], sys.argv[sys.argv.index("--") + 1:]) if "--" in sys.argv else (sys.argv[1:], [])
ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
ap.add_argument("apk", nargs="?", default=str(ROOT / "work/flutter-fixture/flutter-fixture-arm64-v8a-release.apk"))
ap.add_argument("--port", type=int, default=7640)
ap.add_argument("--launcher", default=str(ROOT / "apksim"))
ap.add_argument("--out", default=str(ROOT / "work/flutter-check"))
ap.add_argument("--only", default="")
ap.add_argument("--skip", default="")
ap.add_argument("--list", action="store_true")
args = ap.parse_args(argv)
out = Path(args.out).resolve()
# The instance writes its pictures here: its sandbox lets it write its own state folder and the temp folder, not --out.
shots = Path(tempfile.mkdtemp(prefix="flutter-check-")).resolve()

# The routes' names and band colours, from the app's own table.
SOURCE = (ROOT / "testapks/flutter-fixture/lib/main.dart").read_text()
BANDS = {n: int(c, 16) for n, c in re.findall(r"name: '(\w+)', band: const Color\(0xFF([0-9A-F]{6})\)", SOURCE)}
BANDS["home"] = int(re.search(r"homeBand = Color\(0xFF([0-9A-F]{6})\)", SOURCE).group(1), 16)


class Failed(Exception):
    pass


class Picture:
    """A `shot`: its pixels as 0xRRGGBB."""

    def __init__(self, path):
        d = Path(path).read_bytes()
        pos, idat = 8, b""
        while pos < len(d):
            n = struct.unpack(">I", d[pos:pos + 4])[0]
            t, body = d[pos + 4:pos + 8], d[pos + 8:pos + 8 + n]
            if t == b"IHDR":
                self.w, self.h, depth, ctype = struct.unpack(">IIBB", body[:10])
                assert depth == 8 and ctype in (2, 6), (depth, ctype)
            if t == b"IDAT":
                idat += body
            pos += 12 + n
        bpp = 4 if ctype == 6 else 3
        raw, stride, i = zlib.decompress(idat), self.w * bpp, 0
        prev, self.rows, self.all = bytearray(stride), [], Counter()
        for _ in range(self.h):
            flt, line = raw[i], bytearray(raw[i + 1:i + 1 + stride]); i += 1 + stride
            if flt == 1:
                for k in range(bpp, stride): line[k] = (line[k] + line[k - bpp]) & 255
            elif flt == 2:
                for k in range(stride): line[k] = (line[k] + prev[k]) & 255
            elif flt == 3:
                for k in range(stride): line[k] = (line[k] + ((line[k - bpp] if k >= bpp else 0) + prev[k]) // 2) & 255
            elif flt == 4:
                for k in range(stride):
                    a, c = (line[k - bpp], prev[k - bpp]) if k >= bpp else (0, 0)
                    b = prev[k]; p = a + b - c
                    pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                    line[k] = (line[k] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 255
            prev = line
            row = array("I", [0]) * self.w
            r, g, b = line[0::bpp], line[1::bpp], line[2::bpp]
            packed = bytearray(self.w * 4)
            packed[0::4], packed[1::4], packed[2::4] = b, g, r  # little-endian 0x00RRGGBB
            row = array("I", bytes(packed))
            self.rows.append(row); self.all.update(row)

    @staticmethod
    def near(a, b, by):
        return all(abs((a >> s & 255) - (b >> s & 255)) <= by for s in (0, 8, 16))

    def count(self, colour, by=2):
        return sum(n for c, n in self.all.items() if self.near(c, colour, by))

    def box(self, colour, by=2):
        """Left, top, right, bottom of a colour's pixels."""
        want = {c for c in self.all if self.near(c, colour, by)}
        xs, ys = [], []
        for y, row in enumerate(self.rows):
            if not want.isdisjoint(row):
                hit = [x for x, c in enumerate(row) if c in want]
                xs += (hit[0], hit[-1]); ys.append(y)
        return (min(xs), ys[0], max(xs), ys[-1]) if ys else None


class App:
    def __init__(self):
        self.proc = self.sock = None
        self.launches, self.transitions, self.late = 0, [], 0.0

    def alive(self):
        return self.proc is not None and self.proc.poll() is None

    def start(self, *options):
        self.quit()
        self.launches += 1
        self.log = out / f"launch-{self.launches}.log"
        t0 = time.time()
        # A cold launch, with android.util.Log in the log too: Kotlin's half of the app says "fixture-kt ..." there.
        with open(self.log, "wb") as f:
            self.proc = subprocess.Popen(
                [args.launcher, "--headless", "--no-network", "--control", str(args.port), *options, *extra, args.apk],
                stdin=subprocess.DEVNULL, stdout=f, stderr=subprocess.STDOUT, env=os.environ | {"APKSIM_STANDBY": "0", "APKSIM_LOGCAT": "1", "APKSIM_NO_DEFAULTS": "1", "APKSIM_DEVICE_PROFILE": ""}, start_new_session=True)
        self.mark = 0
        self.wait(r"fixture app firstFrame=rasterized", 60, "the first frame")
        self.first = time.time() - t0
        for _ in range(100):
            try:
                self.sock = socket.create_connection(("127.0.0.1", args.port), timeout=70); break
            except OSError:
                time.sleep(0.1)
        else:
            raise Failed(f"no control port {args.port}")
        self.io = self.sock.makefile("rw", encoding="utf-8")

    def text(self, since=0):
        return self.log.read_bytes()[since:].decode("utf-8", "replace")

    def why(self):
        """The log's own account of an end, for a failure's line."""
        lines = [l for l in self.text().splitlines() if re.search(r"fixture-kt .*failed|\[apksim\] (crash|exit|native crash|error)|FATAL|panicked|refus|UnsatisfiedLink", l)]
        return " | ".join(l[:240] for l in lines[:3]) or "nothing in the log says why"

    def wait(self, pattern, seconds=5, what=None):
        """The first match in the log after the mark, which moves behind it."""
        end = time.time() + seconds
        while True:
            dead = not self.alive()
            t = self.text(self.mark)
            m = re.search(pattern, t)
            if m and "\n" in t[m.end():]:
                self.mark += len(t[:m.end()].encode("utf-8", "replace"))
                return m
            if dead:
                raise Failed(f"the app ended (status {self.proc.returncode}) before {what or pattern}: {self.why()}")
            if time.time() > end:
                raise Failed(f"no {what or 'line ' + pattern} in {seconds:g} s")
            time.sleep(0.03)

    def value(self, route, key, seconds=5):
        return self.wait(rf"fixture {route} {re.escape(key)}=(.*)", seconds, f"'{route} {key}'").group(1).strip()

    def cmd(self, c, ok=True):
        try:
            self.io.write(c + "\n"); self.io.flush()
            answer = self.io.readline().strip()
        except OSError as e:
            why = self.why()
            self.quit()  # after a timeout the connection is of no more use: the next case has a launch of its own
            raise Failed(f"'{c.split()[0]}' got no answer ({e}): {why}")
        if not answer:  # the connection ended: so does the app, a moment later
            for _ in range(100):
                if not self.alive():
                    break
                time.sleep(0.05)
            else:
                return answer  # an empty answer, from an app that lives
            raise Failed(f"the app ended at '{c.split()[0]}': {self.why()}")
        if ok and answer.startswith("error"):
            raise Failed(f"'{c}' answered {answer[:200]}")
        return answer

    def shot(self, name):
        path = out / f"picture-{name}.png"
        path.unlink(missing_ok=True)
        self.cmd(f"shot {shots}/shot.png")
        shutil.move(shots / "shot.png", path)
        return Picture(path)

    def here(self):
        """Forget what the log said so far."""
        self.mark = self.log.stat().st_size

    def open(self, route, name=None):
        """Opens a route by its deep link, and checks that it ran and that its band is drawn. The picture."""
        self.here()
        self.cmd(f"open {LINK}{route}")
        route = route.split("?")[0]
        self.wait(rf"fixture app shown=/{route}\b", 5, f"route {route} pushed by its deep link")
        self.opened = self.mark
        self.settled(route)
        return self.band(route, name or route)

    def settled(self, route=""):
        """Waits for the end of a page's transition (450 ms by Flutter's clock), then for that frame to reach the screen."""
        try:
            m = self.wait(rf"fixture app settled=/?{route} (\d+)ms", 6, "end of the page's transition")
        except Failed as e:
            if self.alive():
                self.shot("stuck")
                raise Failed(f"{e} (picture-stuck.png)")
            raise
        self.transitions.append(int(m.group(1)))
        time.sleep(0.15)

    def band(self, route, name):
        """The picture that shows the route's band; the screen may be behind the app (a shader being compiled), for 5 s."""
        t0 = time.time()
        while True:
            p = self.shot(name)
            n = p.count(BANDS[route])
            if n >= p.w * 40:  # 24 dp at density 2 is 48 rows
                self.late = max(self.late, time.time() - t0)
                return p
            if time.time() - t0 > 5:
                raise Failed(f"the {route} band is not drawn in 5 s: {n} px of #{BANDS[route]:06x} in picture-{name}.png, most is #{p.all.most_common(1)[0][0]:06x}")
            time.sleep(0.05)

    def spot(self, name):
        """Where the app last said the widget is."""
        m = re.findall(rf"fixture spot {re.escape(name)}=(\d+),(\d+)", self.text())
        if not m:
            raise Failed(f"the app never said where '{name}' is")
        return m[-1]

    def tap(self, name):
        self.here()
        x, y = self.spot(name)
        self.cmd(f"tap {x} {y}")

    def quit(self):
        if self.alive():
            try:
                if self.sock:
                    self.io.write("quit\n"); self.io.flush()
                self.proc.wait(10 if self.sock else 0.1)
            except (OSError, subprocess.TimeoutExpired):
                os.killpg(self.proc.pid, signal.SIGTERM)  # its own process group: this launch and nothing else
                try:
                    self.proc.wait(10)
                except subprocess.TimeoutExpired:
                    os.killpg(self.proc.pid, signal.SIGKILL); self.proc.wait()
        if self.sock:
            self.sock.close()
        self.proc = self.sock = None


app = App()
CASES = {}


def case(f):
    CASES[f.__name__] = f
    return f


def want(got, expected, what):
    if got != expected:
        raise Failed(f"{what} is {got!r}, not {expected!r}")


def between(n, low, high, what):
    if not low <= n <= high:
        raise Failed(f"{what}: {n}, not {low} to {high}")


def steps(route, expected, seconds=15):
    """Every KEY=VALUE a route prints up to "done", against the table; all the wrong ones are named."""
    app.mark = app.opened
    end = app.wait(rf"fixture {route} done=true", seconds, f"the end of {route}'s steps")
    said = dict(re.findall(rf"fixture {route} (\S+)=(.*)", app.text(app.opened)))
    bad = [f"{k} {said.get(k, 'never said')!r} (want {v!r})" for k, v in expected.items() if said.get(k, "").strip() != v]
    if bad:
        raise Failed("; ".join(bad))
    return f"{len(expected)} steps"


@case
def launch():
    """The first screen, from a cold start with no standby."""
    p = app.band("home", "launch")
    show = re.findall(r"fixture app display=(.*)", app.text())
    return f"first Flutter frame {app.first:.1f} s after the command (no standby), {show[-1] if show else '?'}, {p.w}x{p.h}"


@case
def touch():
    """A tap on the first screen's list goes to the route, and Back returns."""
    app.tap("home.counter")
    app.wait(r"fixture app shown=/counter", 5, "the route a tap opens")
    app.settled("counter")
    app.band("counter", "touch")
    app.here(); app.cmd("back")
    app.wait(r"fixture app back=/\s", 5, "the pop Back asks for")
    app.settled()
    app.band("home", "touch-back")
    return "tapped, drawn, back"


@case
def counter():
    app.open("counter")
    for n in (1, 2, 3):
        app.tap("add")
        want(app.value("counter", "count"), str(n), "the count")
    end = time.time() + 5  # the screen may be behind the app's own count
    while (n := app.shot("counter-3").count(0xFF00AA)) < 19000 and time.time() < end:
        time.sleep(0.1)
    between(n, 19000, 19300, "px of three squares")
    return "3 taps counted and drawn"


@case
def list():  # noqa: A001 (the case's name)
    first = app.open("list")
    if min(first.count(0xE0F2F1), first.count(0xFFF3E0)) < first.w * first.h // 5:
        raise Failed("the rows' two colours do not each cover a fifth of the picture")
    app.here()
    app.cmd("swipe 400 1400 400 500 250")
    frames = app.value("list", "frames", 8)
    offset = int(app.value("list", "offset"))
    if offset < 450:
        raise Failed(f"a 450 dp swipe scrolled to {offset}")
    p = app.shot("list-after")
    app.here()
    app.cmd("swipe 400 500 400 1500 250")
    back = int(app.value("list", "offset", 8))
    if back >= offset:
        raise Failed(f"swiping down went from {offset} to {back}")
    if p.rows[900:1500] == first.rows[900:1500]:
        raise Failed("the picture did not change")
    return f"scrolled to {offset} dp, back to {back}; {frames}"


@case
def pace():
    """A frame per vsync at 120 Hz, by the engine's own frame times: an animation, then a drag of the list."""
    app.open("animation", "pace")
    app.here()
    said = [app.value("animation", "frames", 5) for _ in range(3)]
    app.open("list", "pace-list")
    app.here()
    app.cmd("swipe 400 1500 400 300 1000")
    said.append(app.value("list", "frames", 10))
    medians = [int(re.search(r"median (\d+)us", s).group(1)) for s in said]
    line = f"animation: {said[1]}; scrolling: {said[3]}"
    if min(medians[1:3]) > 9000 or medians[3] > 9000:
        raise Failed(line)
    return line


@case
def smooth_start():
    """No frame's Dart or raster half over 100 ms, the first time a page is shown included (Impeller compiles a
    pipeline when it first meets one)."""
    slow = [tuple(map(int, m)) for m in re.findall(r"fixture app slowFrame=(\d+) build (\d+)ms raster (\d+)ms", app.text())]
    took = app.transitions or [0]
    line = f"{len(slow)} frames over 100 ms since the launch; page transitions took {min(took)} to {max(took)} ms (450 by their clock)"
    if slow:
        raise Failed(line + "; the worst: " + ", ".join(f"frame {n} build {b} raster {r}" for n, b, r in sorted(slow, key=lambda s: -max(s[1:]))[:4]))
    return line


@case
def vsync_clock():
    """The vsync's time is on the engine's clock: Android's frame times and System.nanoTime are both CLOCK_MONOTONIC."""
    app.open("animation", "vsync_clock")
    ages = [int(m) for m in re.findall(r"fixture app vsyncOverhead=(-?\d+)ms", app.text())]
    if not ages or not -20 <= sorted(ages)[len(ages) // 2] <= 100:
        raise Failed(f"Dart began on a frame {sorted(ages)[len(ages) // 2] if ages else '?'} ms after its vsync, by the engine's clock")
    return f"Dart begins on a frame {sorted(ages)[len(ages) // 2]} ms after its vsync"


@case
def animation():
    app.open("animation")
    a = app.shot("animation-1"); time.sleep(0.3); b = app.shot("animation-2")
    between(a.count(0xFF6600), 25000, 26000, "px of the square")
    if a.box(0xFF6600) == b.box(0xFF6600):
        raise Failed("the square stands still")
    return f"the square went from {a.box(0xFF6600)[:2]} to {b.box(0xFF6600)[:2]}"


@case
def dialog():
    app.open("dialog")
    app.tap("openDialog")
    app.wait(r"fixture app shown=", 5, "the dialog")
    app.settled("null")
    p = app.shot("dialog-open")
    if p.count(0x00C853) < 80000:
        raise Failed(f"the dialog's green is {p.count(0x00C853)} px")
    if p.count(BANDS["dialog"]) > 1000:
        raise Failed("no scrim over the page behind the dialog")
    app.tap("yes")
    want(app.value("dialog", "dialogAnswer"), "yes", "the dialog's answer")
    app.settled("dialog")
    app.tap("openSheet")
    app.wait(r"fixture app shown=", 5, "the bottom sheet")
    app.settled("null")
    between(app.shot("sheet-open").count(0xAA00FF), 79000, 81000, "px of the sheet's box")
    app.here(); app.cmd("back")
    want(app.value("dialog", "sheetAnswer"), "null", "the sheet's answer to Back")
    return "dialog answered yes, sheet closed by Back"


class Typist:
    """Types into the text route's fields and compares what the app says each holds; every difference is named."""

    def __init__(self):
        self.bad = []

    def focus(self, field):
        app.tap(field)
        app.wait(rf"fixture text focus={field}", 3, f"focus of {field}")
        # Said 300 ms after a focus: the field before may still be about to.
        if app.wait(rf"fixture text accepting={field} (true|false)", 3, f"isAcceptingText in {field}").group(1) != "true":
            self.bad.append(f"isAcceptingText is false in {field}")

    def typed(self, field, command, expected):
        app.here()
        for c in command.split("; "):
            app.cmd(c)
        self.holds(field, command, expected)

    def holds(self, field, command, expected):
        end, got = time.time() + 2.5, None
        while time.time() < end:
            m = re.findall(rf"fixture text {field}=(.*)", app.text(app.mark))
            got = m[-1].strip() if m else got
            if got == expected:
                return
            time.sleep(0.05)
        self.bad.append(f"{field} after '{command}' holds {got or 'what it held'}, not {expected}")

    def done(self, what):
        if self.bad:
            raise Failed("; ".join(self.bad))
        return what


@case
def text():
    """Typing as `type` and `key` send it: letters, Enter and Backspace as keys, "ö" and "漢" as committed text."""
    app.open("text")
    t = Typist()
    t.focus("plain")
    t.typed("plain", "type ö漢", '"ö漢"')
    t.typed("plain", "type hello w", '"ö漢hello w"')
    t.typed("plain", "key DEL 2", '"ö漢hello"')
    t.focus("password"); t.typed("password", "type s3cret", '"s3cret"')
    t.focus("lines"); t.typed("lines", "type one", '"one"'); t.typed("lines", "key ENTER", '"one\\n"'); t.typed("lines", "type two", '"one\\ntwo"')
    t.focus("number"); t.typed("number", "type 12ab34", '"1234"')
    app.shot("text-typed")
    return t.done("plain, password, multi-line and digits-only fields")


@case
def text_editing():
    """The caret, the selection and Enter by keys; letters no key types (é, an emoji's two halves) in their place among
    typed ones, whether in one `type` or right after a key: the engine asks Dart about a key before its field gets it."""
    app.open("text", "text_editing")
    t = Typist()
    t.focus("plain")
    t.typed("plain", "type héllo wörld 😀 漢!", '"héllo wörld 😀 漢!"')
    t.typed("plain", "key DEL 3; type ß", '"héllo wörld 😀ß"')
    # Only the first waits for the key before it: with 200 ms for each this took 4 s.
    t.typed("plain", "key DEL; type " + "😀" * 20, '"héllo wörld 😀' + "😀" * 20 + '"')
    t.typed("plain", "key DEL 20; type ß", '"héllo wörld 😀ß"')
    t.typed("plain", "key DEL 3", '"héllo wörld"')
    t.typed("plain", "key DPAD_LEFT 5 shift; type W", '"héllo W"')
    t.typed("plain", "key DPAD_LEFT 2; type _", '"héllo_ W"')
    t.typed("plain", "key MOVE_HOME; key FORWARD_DEL", '"éllo_ W"')
    t.typed("plain", "key A ctrl; type all", '"all"')
    t.typed("plain", "key A ctrl; type ünï", '"ünï"')
    app.here(); app.cmd("key ENTER")
    want(app.value("text", "submitted", 3), "plain", "the field Enter submits")
    t.focus("lines")
    t.typed("lines", "type a b; key ENTER; type é; key DPAD_UP; type z", '"az b\\né"')
    t.focus("password"); t.typed("password", "type Zé9!", '"Zé9!"')
    app.shot("text-edited")
    return t.done("caret, selection, delete, submit, accents and an emoji among keys")


@case
def text_recorded():
    """The flight recorder leaves out what is typed into a password field, which only its input type tells here."""
    app.cmd("rec on input")
    app.open("text", "text_recorded")
    t = Typist()
    t.focus("plain"); t.typed("plain", "type qwz", '"qwz"')
    t.focus("password"); t.typed("password", "type jvké", '"jvké"')
    # Sent at once, as a script does: the focus moves only when Dart has answered the Tab (two: the fixture's Focus around a field takes one).
    t.focus("plain"); t.typed("password", "key TAB 2; type jvkxyj", '"jvkéjvkxyj"')
    # A tap moves it as late.
    x, y = app.spot("password")
    t.focus("plain"); t.typed("password", f"tap {x} {y}; type mnbk", '"jvkéjvkxyjmnbk"')
    app.cmd("rec save 60 " + str(shots / "typed.apkrec"))
    end = time.time() + 10
    while not zipfile.is_zipfile(shots / "typed.apkrec"):  # a worker writes it
        if time.time() > end:
            raise Failed(f"no recording in 10 s: {app.cmd('rec status')}")
        time.sleep(0.05)
    app.cmd("rec off")
    with zipfile.ZipFile(shots / "typed.apkrec") as z:
        events = [json.loads(line) for line in z.read("input.jsonl").decode().splitlines()]
    chars = "".join(chr(int(e["v"])) for e in events if e.get("ev") == "char" and not e.get("redacted"))
    left_out = sum(1 for e in events if e.get("ev") == "char" and e.get("redacted"))
    if not chars.endswith("qwz") or left_out < 14:
        t.bad.append(f"the recording ends with the characters {chars[-8:]!r} and left out {left_out}, not 'qwz' and 14")
    # On a busy Mac Dart took 70 ms to move the focus, and the first letter was in the recording.
    for what, ev in (("Tab", "key"), ("tap", "up")):
        last = max(i for i, e in enumerate(events) if e.get("ev") == ev)
        waited = events[last + 1]["w"] - events[last]["w"]
        if waited < 90:
            t.bad.append(f"the first letter went out {waited} ms after the {what}, not 100")
    return t.done("3 characters recorded, 14 of a password left out, 6 of them right after the Tab to its field, 4 after a tap")


@case
def text_replayed():
    """`apksim replay` of a `type` with letters no key types: in their order, as when it was recorded."""
    app.start("--rec", "all", "--rec-checkpoint", "0")
    end = time.time() + 20
    while not (said := app.cmd("rec checkpoint now", ok=False)).startswith("checkpoint #"):
        if time.time() > end:
            raise Failed(f"no checkpoint: {said}")
        time.sleep(0.3)
    app.open("text", "text_replayed")
    t = Typist()
    # Dart often answers a key before the next event: enough of them that some would be late.
    text = "aébécédéféhéjékélémé" * 6
    t.focus("plain"); t.typed("plain", "type " + text, f'"{text}"')
    bundle = out / "typed-all.apkrec"
    bundle.unlink(missing_ok=True)
    app.cmd("rec save 60 " + str(bundle))
    end = time.time() + 15
    while not zipfile.is_zipfile(bundle):  # a worker writes it
        if time.time() > end:
            raise Failed(f"no recording in 15 s: {app.cmd('rec status')}")
        time.sleep(0.1)
    app.quit()
    done = subprocess.run([args.launcher, "replay", "--headless", "--out", str(out / "replayed"), "--compare", "none", str(bundle)],
                          stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=90, env=os.environ | {"APKSIM_STANDBY": "0", "APKSIM_LOGCAT": "1", "APKSIM_NO_DEFAULTS": "1", "APKSIM_DEVICE_PROFILE": ""})
    (out / "replayed.log").write_text(done.stdout + done.stderr)
    held = re.findall(r"fixture text plain=(.*)", done.stdout + done.stderr)
    want(held[-1].strip() if held else None, f'"{text}"', f"the field after the replay (exit {done.returncode}, {out}/replayed.log)")
    return "letters and accents in order"


@case
def text_pasted():
    """Cmd+V in the window: text with letters no key types, and Tabs in it, arrives in order (scripts/jdi/Paste.java stands in for the window)."""
    debug = args.port + 1
    app.start("--debug", str(debug))
    app.open("text", "text_pasted")
    t = Typist()
    t.focus("plain")
    for text, field, expected in (("héllo wörld", "plain", '"héllo wörld"'), ("!\t\ts3crét", "password", '"s3crét"')):
        app.here()
        subprocess.run(["java", str(ROOT / "scripts/jdi/Paste.java"), str(debug), text], check=True, timeout=60)
        t.holds(field, f"Cmd+V of {text!r}", expected)
    app.quit()
    return t.done("accents among letters, and a Tab to the password field")


@case
def channels():
    app.open("channels")
    return steps("channels", {
        "echo": "same", "types": "ArrayList Boolean Double HashMap Integer Long String byte[] double[] int[] null",
        "error": "E42 on purpose {why: a test}", "missing": "MissingPluginException", "background": "off the main thread",
        "reverse": "dart heard ping(7)", "events": "0,1,2,3,4"})


def native_view(route, colour):
    app.open(route)
    app.mark = app.opened
    app.wait(rf"fixture {route} created=", 5, "the platform view's creation")
    time.sleep(0.5)
    p = app.shot(route)
    between(p.count(colour), 155000, 170000, "px of the TextView's background")
    between(p.count(0x311B92), 9900, 10100, "px of Flutter's square over it")
    app.tap(route)
    want(app.wait(rf"fixture-kt {route} taps=(\d+)", 5, "the TextView's click").group(1), "1", "taps")
    time.sleep(0.4)
    q = app.shot(route + "-tapped")
    if p.rows == q.rows:
        raise Failed("the TextView's new text is not drawn")
    return "a TextView drawn under Flutter's square, clicked, redrawn"


@case
def platformview():
    return native_view("platformview", 0xB388FF)


@case
def hybridview():
    return native_view("hybridview", 0xFF80AB)


@case
def webview():
    """A WebView as the webview_flutter package shows one, with a page of the app's own (no network). Needs a browser
    engine (docs/internals/web-engine.md): without one the case says so and passes nothing."""
    if not (os.environ.get("APKSIM_WEB_ENGINE") or (ROOT / "work/runtime/web-engine").exists()):
        raise Failed("no browser engine: set APKSIM_WEB_ENGINE or install work/runtime/web-engine")
    app.open("webview")
    app.mark = app.opened
    app.wait(r"fixture webview created=", 5, "the platform view's creation")
    want(app.wait(r"fixture-kt webview finished=(.*)", 15, "the client's onPageFinished").group(1).strip(), "Fixture page", "the page's title")

    def nodes(text, seconds=5):
        end = time.time() + seconds
        while True:
            n = app.cmd("nodes")
            if text in n or time.time() > end:
                return n
            time.sleep(0.2)
    n = nodes('text="Web heading" role="heading 1"')
    for part in ('text="Web heading" role="heading 1"', 'text="Web button" role="Button"', 'hint="Web field" role="EditText"',
                 'password-field', 'text="Web box" role="CheckBox"', 'desc="Flutter above the page"'):
        if part not in n:
            raise Failed(f"nodes lacks {part}: {n[:600]}")
    app.here(); app.cmd("tap-text Web button")
    want(app.wait(r"fixture-kt webview said=(.*)", 5, "the page's call into the app").group(1).strip(), "button", "said")
    app.here(); app.cmd("tap-text Web field"); time.sleep(0.5); app.cmd("type hi")
    app.wait(r"fixture-kt webview said=typed hi\b", 5, "typing into the page's field")
    app.here(); app.cmd("tap-text Web box")
    app.wait(r"fixture-kt webview said=box true", 5, "the checkbox")
    app.here(); app.cmd("tap-text Web link")
    want(app.wait(r"fixture-kt webview asked=(.*)", 5, "shouldOverrideUrlLoading").group(1).strip(), "https://fixture.invalid/taken", "asked")
    n = nodes('text="hi"')
    if 'text="hi" hint="Web field"' not in n or 'text="clicked"' not in n or "Web heading" not in n:
        raise Failed(f"after the taps: {n[:600]}")
    p = app.shot("webview")
    drawn = p.count(0xFFE082, 4)
    return "content, a call into the app, typing, a checkbox and a link the app took" + (
        "; the page is drawn" if drawn > 200000 else f"; NOT DRAWN ({drawn} px of the page's background)")


def external_texture(kind):
    app.open(f"texture?kind={kind}", f"texture-{kind}")
    app.mark = app.opened
    said = app.value("texture", "open")
    if not said.startswith(kind + " "):
        raise Failed(f"open {said}")
    app.wait(r"fixture-kt texture frames=30\b", 5, "Kotlin's 30th picture")
    a = app.shot(f"texture-{kind}"); time.sleep(0.3); b = app.shot(f"texture-{kind}-2")
    left, right = 0x00BFA5, 0xFF4081
    for c, side in ((left, "left"), (right, "right")):
        between(a.count(c, 4), 110000, 121000, f"px of the {side} half")
    if a.box(left, 4)[0] > a.box(right, 4)[0]:
        raise Failed("the picture is mirrored")
    if a.rows == b.rows:
        raise Failed("the bar stands still")
    return "both halves in place, the bar moves"


@case
def texture_surfacetexture():
    return external_texture("surfacetexture")


@case
def texture_producer():
    return external_texture("producer")


@case
def semantics():
    """The tree as an app on a device without a screen reader is asked for it: nothing switched on first. Flutter builds
    it only while accessibility is on, which the first query of it turns on, and what only watches does not."""
    app.start()
    app.cmd("settle 1000"); app.shot("semantics-before"); app.cmd("viewtree")
    if "semantics=true" in app.text():
        raise Failed("accessibility was turned on before anything asked for the tree")
    first = app.cmd("nodes")
    if "home" not in first or "accessibility=on" not in app.cmd("screenreader status"):
        raise Failed(f"the first query answered {first[:200]!r}")
    app.open("semantics")
    named_nodes()
    found = json.loads(app.cmd("ui find desc=Press me"))
    want(found["count"], 1, "ui find's count of the button")
    if not app.cmd("wait until desc=A checkbox timeout=3000").startswith("ok"):
        raise Failed("wait until does not see the checkbox")
    x, y = app.spot("press")
    at = json.loads(app.cmd(f"ui at {x} {y}"))
    want((at["node"]["type"], at["node"].get("semantics", {}).get("desc"), at["id"]),
         ("virtual", "Press me", found["nodes"][0]["id"]), "what ui at finds on the button")
    want(json.loads(app.cmd(f"ui node {at['id']}")).get("bounds"), found["nodes"][0]["bounds"], "ui node's bounds")
    # A box's tap asks for the opposite of what was last built, so the first tap (named_nodes) has to be in the tree
    # before the second one: until then a stale tree says what the second tap is about to make true.
    first = checkbox_becomes("On")
    before = json.loads(app.cmd("ui rev"))["rev"]
    app.here(); app.cmd("tap-text A checkbox")
    want(app.value("semantics", "checked"), "false", "the checkbox after a second tap")
    second = checkbox_becomes("Off", f" since={before}")
    letters_in_both()
    return (f"labels, a button and a checkbox by name; ui find, at, node and tree; wait until; "
            f"taps in the tree after {first * 1000:.0f} and {second * 1000:.0f} ms, letters in ui tree with nodes")


def letters_in_both():
    """A letter `nodes` already has is in the next `ui tree` too: Flutter tells of it after the frame that drew it, so
    the revision has to move without a frame."""
    app.open("text"); app.tap("plain"); app.wait(r"fixture text focus=plain", 3, "focus of plain")
    typed, behind = "", []
    for letter in "qwertzuiop":
        app.cmd("ui tree"); app.cmd(f"type {letter}"); typed += letter
        end = time.time() + 3
        while True:
            app.cmd("ui tree")
            if typed in app.cmd("nodes"):
                break
            if time.time() > end:
                raise Failed(f"nodes never had '{typed}' typed into the field")
        if typed not in app.cmd("ui tree"):
            behind.append(letter)
    want(behind, [], "the letters nodes has and ui tree has not")


def checkbox_becomes(state, since="", seconds=5):
    """How long `ui tree` took to say the checkbox is `state`."""
    start = time.time()
    while True:
        said = [n["semantics"].get("toggle") for n in ui_nodes(json.loads(app.cmd(f"ui tree{since}")))
                if n.get("semantics", {}).get("desc") == "A checkbox"]
        if said == [state]:
            return time.time() - start
        if time.time() - start > seconds:
            raise Failed(f"the checkbox in ui tree{since} is {said} {seconds} s after the app said {state}")
        time.sleep(0.02)


def ui_nodes(t):
    todo, out = [*t.get("windows", [])], []
    while todo:
        n = todo.pop()
        out.append(n); todo += n.get("children", [])
    return out


def named_nodes():
    """`nodes` has the page's labels, and taps by them arrive."""
    nodes = app.cmd("nodes")
    missing = [w for w in ("A heading", "A picture of nothing", "Press me", "A checkbox", "50 percent") if w not in nodes]
    if missing:
        raise Failed(f"nodes lacks {missing}: {nodes[:200]}")
    if "Hidden from readers" in nodes:
        raise Failed("nodes has what ExcludeSemantics hides")
    app.here()
    answer = app.cmd("tap-text Press me")
    want(app.value("semantics", "pressed"), "Press me", f"the button ({answer})")
    app.cmd("tap-text A checkbox")
    want(app.value("semantics", "checked"), "true", "the checkbox")


@case
def semantics_screenreader():
    """The same with `screenreader on`, when AccessibilityManager reports a screen reader too."""
    app.start()
    app.cmd("screenreader on")
    app.wait(r"fixture app semantics=true", 5, "semantics asked for")
    app.open("semantics")
    named_nodes()
    said = app.cmd("screenreader first")
    app.cmd("screenreader off")
    app.wait(r"fixture app semantics=false", 5, "semantics off again: no query turned it on")
    return f"labels, a button and a checkbox by name; the reader says {said[:60]}"


@case
def images():
    app.open("images")
    app.mark = app.opened
    app.wait(r"fixture images done", 8, "the end of the decoding")
    said = dict(re.findall(r"fixture images (\S+)=(.*)", app.text(app.opened)))
    quad = (0xDC2828, 0x28B43C, 0x2846DC, 0xF0C81E)
    for name, size, colours, by in (("quad.png", "64x64 frames 1", quad, 0), ("quad.jpg", "64x64 frames 1", quad, 6),
                                    ("quad.webp", "64x64 frames 1", quad, 0), ("blink.gif", "32x32 frames 2", (0xFF00FF,) * 4, 0)):
        got = said.get(name, "").strip()
        m = re.fullmatch(re.escape(size) + r" (\w{6}) (\w{6}) (\w{6}) (\w{6})", got)
        if not m or not all(Picture.near(int(g, 16), c, by) for g, c in zip(m.groups(), colours)):
            raise Failed(f"{name} decoded as {got!r}")
    p = app.shot("images")
    for c in quad:
        between(p.count(c, 6), 29500, 30500, f"px of #{c:06x} in the three pictures")
    seen = set()
    for i in range(12):
        q = app.shot("images-gif")
        seen |= {c for c in (0xFF00FF, 0x00FFFF) if 39000 <= q.count(c) <= 41000}
        if len(seen) == 2:
            break
        time.sleep(0.03 + 0.05 * (i % 5))  # uneven: an even step can keep pace with the 400 ms loop
    want(len(seen), 2, "the GIF's frames seen")
    return "PNG, JPEG, WebP; a GIF that turns"


@case
def fonts():
    """A font from the assets, whose letters are blocks of known size (a letter's outer columns may be blended)."""
    p = app.open("images", "fonts")
    between(p.count(0x004D40), 34400, 35200, "px of three full blocks and a half")
    return "AAAB is 3.5 blocks"


@case
def glyphs():
    """The system's fonts: Latin, CJK, Arabic, emoji, and the icon font."""
    app.open("glyphs")
    app.mark = app.opened
    app.wait(r"fixture glyphs done", 8, "the end of the measuring")
    said = dict(re.findall(r"fixture glyphs (\S+)=(.*)", app.text(app.opened)))
    bad = []
    for name in ("latin", "cjk", "arabic", "emoji", "icon"):
        got = re.findall(r"ink (\d+) coloured (\d+) hash (\d+)", said.get(name, ""))
        if not got or any(int(ink) < 20 for ink, _, _ in got):
            bad.append(f"{name}: no ink ({said.get(name)})")
        elif len(got) > 1 and len({h for _, _, h in got}) != len(got):
            bad.append(f"{name}: two characters alike ({said.get(name)})")
        elif name == "emoji" and any(int(c) < 50 for _, c, _ in got):
            bad.append(f"emoji without colour ({said.get(name)})")
    if bad:
        raise Failed("; ".join(bad))
    return "Latin, CJK, Arabic, colour emoji, icons"


@case
def shader():
    app.open("shader")
    app.mark = app.opened
    want(app.value("shader", "loaded"), "true", "the program")
    p = app.shot("shader")
    for row in range(4):
        for col in range(4):
            c = col * 80 << 16 | row * 80 << 8 | 200
            between(p.count(c), 9800, 10200, f"px of cell {col},{row} (#{c:06x})")
    a, b = p.box(200), p.box(240 << 16 | 240 << 8 | 200)
    if not (a[0] < b[0] and a[1] < b[1]):
        raise Failed("the cells are turned over")
    return "16 cells of the right colour, size and place"


@case
def lifecycle():
    app.open("lifecycle")
    app.here(); app.cmd("home")
    app.wait(r"fixture lifecycle state=inactive[\s\S]*state=hidden[\s\S]*state=paused", 5, "inactive, hidden, paused after home")
    app.cmd("resume")
    app.wait(r"fixture lifecycle state=hidden[\s\S]*state=inactive[\s\S]*state=resumed", 5, "hidden, inactive, resumed after resume")
    time.sleep(0.6)
    app.band("lifecycle", "lifecycle-resumed")
    return "paused by home, resumed and drawn again"


@case
def engines_end():
    """A thread of native code runs its thread_local destructors as it ends, so an engine's threads take what they own
    with them. Each `am force-stop` and start makes a new engine: forty left 80 timers behind where 64 fit, and the
    next engine aborted ("Check failed: timer_fd_.is_valid()")."""
    for i in range(40):
        app.here()
        app.cmd("stop-app")
        app.cmd("restart")
        app.wait(r"fixture app firstFrame=rasterized", 20, f"the first frame of engine {i + 2}")
    return "40 engines, one after another"


@case
def files():
    app.open("files")
    return steps("files", {
        "dir": "ok", "write": '"one\\ntwo\\n"', "sync": "100000", "random": "9 20", "stream": "1000", "stat": "file 8 now",
        "rename": "moved.txt,stream,sync", "link": "true 8", "delete": "true", "missing": "PathNotFoundException 2", "temp": "true",
        "platform": "android cpus true en_US"}, 20)


@case
def file_watch():
    """Directory.watch, which is inotify."""
    app.open("files", "file_watch")
    return steps("files", {"watch": "FileSystemCreateEvent watched"}, 20)


@case
def file_watch_each():
    """What each change is told as: made, written to (IN_CLOSE_WRITE), moved with both names, deleted."""
    app.open("files", "file_watch_each")
    return steps("files", {"watch-each": "Create each, Modify each, Modify each, Move each>moved, Delete moved"}, 25)


class HttpsServer:
    """An HTTPS server on this Mac's loopback, with a certificate for 127.0.0.1 from a CA nobody else trusts. The files
    are made by the openssl command for this run alone."""

    def __enter__(self):
        self.dir = Path(tempfile.mkdtemp(prefix="flutter-check-tls-"))
        ca, key, csr, leaf = (self.dir / n for n in ("ca.pem", "key.pem", "leaf.csr", "leaf.pem"))
        (self.dir / "ca.cnf").write_text("[req]\ndistinguished_name=n\nprompt=no\nx509_extensions=v\n[n]\nCN=flutter-check test CA\n"
                                         "[v]\nbasicConstraints=critical,CA:TRUE\nkeyUsage=critical,keyCertSign,cRLSign\nsubjectKeyIdentifier=hash\n")
        (self.dir / "leaf.ext").write_text("basicConstraints=CA:FALSE\nsubjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth\n")
        for line in (f"req -x509 -newkey rsa:2048 -nodes -days 2 -config {self.dir}/ca.cnf -keyout {self.dir}/cakey.pem -out {ca}",
                     f"req -new -newkey rsa:2048 -nodes -subj /CN=127.0.0.1 -keyout {key} -out {csr}",
                     f"x509 -req -in {csr} -CA {ca} -CAkey {self.dir}/cakey.pem -CAcreateserial -days 2 -extfile {self.dir}/leaf.ext -out {leaf}"):
            subprocess.run(["openssl", *line.split()], check=True, capture_output=True)
        self.ca = ca
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(leaf, key)
        self.listener = socket.create_server(("127.0.0.1", 0))
        self.url = f"https://127.0.0.1:{self.listener.getsockname()[1]}/hello"

        def serve():
            while True:
                try:
                    c, _ = self.listener.accept()
                except OSError:
                    return
                try:
                    c.settimeout(10)
                    with context.wrap_socket(c, server_side=True) as t:
                        t.recv(4096)
                        t.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello")
                except OSError:
                    pass  # a client that does not trust it hangs up
        threading.Thread(target=serve, daemon=True).start()
        return self

    def __exit__(self, *_):
        self.listener.close()
        shutil.rmtree(self.dir, ignore_errors=True)


@case
def https_untrusted():
    """dart:io's TLS finds the system's roots, and refuses a server none of them vouches for."""
    with HttpsServer() as server:
        app.open(f"https?url={server.url}", "https_untrusted")
        steps("https", {"roots": "ok"}, 20)
        got = re.findall(r"fixture https get=(.*)", app.text(app.opened))[-1]
        if "CERTIFICATE_VERIFY_FAILED" not in got:
            raise Failed(f"the request ended with {got!r}, not CERTIFICATE_VERIFY_FAILED")
    return "the roots are there, a stranger's certificate is refused"


@case
def https():
    """The same request with the server's CA given to --network-trust. A launch of its own."""
    with HttpsServer() as server:
        app.start("--network-trust", str(server.ca))
        time.sleep(1)
        app.open(f"https?url={server.url}", "https")
        steps("https", {"roots": "ok", "get": "200 hello"}, 20)
        app.quit()
    return "200 from a server only --network-trust vouches for"


@case
def isolate():
    app.open("isolate")
    return steps("isolate", {"primes": "25997", "timers": "ok", "ports": "2,4,6 exited", "error": "on purpose"}, 30)


@case
def metrics():
    app.open("metrics")
    app.mark = app.opened

    def after(command, *words):
        if command:
            app.here(); app.cmd(command)
        end, got = time.time() + 5, "nothing"
        while time.time() < end:
            m = re.findall(r"fixture metrics now=(.*)", app.text(app.mark if command else app.opened))
            got = m[-1] if m else got
            if all(re.search(rf"(^| ){w}( |$)", got) for w in words):
                return got
            time.sleep(0.05)
        raise Failed(f"after '{command or 'open'}' the metrics are '{got}', without {' '.join(words)}")

    start = after("", "size=411x891", "dpr=2.0", "text=10.0", "light", "keyboard=0")
    try:
        after("rotate landscape", "size=891x411")
        time.sleep(0.6)
        p = app.shot("metrics-landscape")
        if p.w < p.h or p.count(BANDS["metrics"]) < p.w * 40:
            raise Failed(f"landscape is drawn {p.w}x{p.h} with {p.count(BANDS['metrics'])} px of the band")
        after("rotate portrait", "size=411x891")
        after("fontscale 1.3", "text=13.0")
        after("appearance dark", "dark")
        after("locale fr-FR", ".*fr_FR")
    finally:
        if app.alive():
            for c in ("rotate portrait", "fontscale 1.0", "appearance light", "locale en-US"):
                app.cmd(c, ok=False)
    return f"rotation, font scale, dark mode, locale; at the start {start}"


@case
def keyboard_insets():
    """The soft keyboard's height reaches Flutter's viewInsets when a field takes focus, and goes when it hides."""
    app.open("metrics", "keyboard_insets")
    app.cmd("keyboard soft on")
    try:
        app.tap("keyboard")
        shown = app.wait(r"fixture metrics now=.* keyboard=([1-9]\d*) ", 4, "keyboard inset after a field took focus").group(1)
        app.here(); app.cmd("keyboard hide")
        app.wait(r"fixture metrics now=.* keyboard=0 ", 4, "end of the keyboard inset after 'keyboard hide'")
    finally:
        if app.alive():
            app.cmd("keyboard soft off", ok=False)
    return f"{shown} dp, then 0"


@case
def clipboard():
    app.open("clipboard")
    app.tap("copy")
    app.value("clipboard", "copied")
    got = app.cmd("clipboard")
    if "copied by Flutter: é 漢" not in got:
        raise Failed(f"after Copy the clipboard is {got!r}")
    app.cmd("clipboard set from outside")
    app.tap("paste")
    want(app.value("clipboard", "pasted"), 'true "from outside"', "what Paste got")
    return "copied out, pasted in"


@case
def deep_link_start():
    """The activity started afresh by a deep link: a second engine in the process, its first route the link's."""
    app.here()
    app.cmd(f"restart {LINK}counter")
    app.wait(r"fixture app initialRoute=.*counter", 10, "a start at the link")
    app.wait(r"fixture app firstFrame=rasterized", 10, "the new engine's first frame")
    time.sleep(0.7)
    app.band("counter", "deep_link_start")
    return "a new engine starts at /counter"


@case
def pace_large():
    """A frame per vsync in a tablet's 2560x1600 too: reading a frame back once took 3.5 ms for each million pixels, which
    left 70 frames a second there. A launch of its own."""
    app.start("--device", "tablet")
    app.open("animation", "pace_large")
    app.here()
    said = [app.value("animation", "frames", 5) for _ in range(3)]
    app.quit()
    medians = [int(re.search(r"median (\d+)us", s).group(1)) for s in said]
    if min(medians[1:]) > 9000:
        raise Failed(said[1] + "; " + said[2])
    return said[2]


@case
def shader_cache():
    """Metal finds a shader it compiled in an earlier launch: the GLES library writes a shader's Metal source in another
    order at each launch, and Metal's cache goes by the text, so a launch once compiled every shader again (1.5 s for
    260 of them). The first text of each is kept in cache/metal-sources and used again. Three launches of their own."""
    store = Path(os.environ.get("APKSIM_HOME") or ROOT / "work") / "cache" / "metal-sources"
    kept, took = [], []
    for _ in range(3):
        app.start()
        took.append(app.first)
        app.quit()
        kept.append(set(os.listdir(store)) if store.is_dir() else set())
    new = kept[2] - kept[1]
    line = f"{len(kept[2])} sources kept, {len(new)} new in the third launch; first frames after {', '.join(f'{t:.1f}' for t in took)} s"
    if not kept[2] or len(new) * 10 > len(kept[2]):
        raise Failed(line)
    return line


@case
def texture_mode():
    """RenderMode.texture: the same app in a TextureView. A launch of its own."""
    app.start("--activity", ".TextureModeActivity")
    time.sleep(1)
    app.band("home", "texture_mode")
    app.tap("home.animation")
    app.wait(r"fixture app shown=/animation", 5, "the route a tap opens")
    app.settled("animation")
    a = app.band("animation", "texture_mode-1"); b = app.shot("texture_mode-2")
    if a.box(0xFF6600) == b.box(0xFF6600):
        raise Failed("the animation stands still")
    app.quit()
    return "drawn, tapped, animated"


@case
def engine_log():
    """What the engine complained about in any launch of this run (an app's own Dart errors are other cases')."""
    if not any(out.glob("launch-*.log")):
        app.start(); time.sleep(3)
    lines = [l.strip() for f in sorted(out.glob("launch-*.log")) for l in f.read_text("utf-8", "replace").splitlines()]
    kinds = Counter(re.sub(r"0x[0-9a-f]+|\d{3,}", "N", l)[:260] for l in lines if re.search(r"\[(ERROR|FATAL):", l) and "dart_vm_initializer" not in l)
    if kinds:
        raise Failed("; ".join(f"{n} times: {l}" for l, n in kinds.most_common(4)))
    return next((l for l in lines if "rendering backend" in l), "no 'rendering backend' line")[-70:]


def main():
    if args.list:
        for n, f in CASES.items():
            print(f"{n:24}{(f.__doc__ or '').strip().splitlines()[0] if f.__doc__ else ''}")
        return 0
    only, skip = ([w for w in a.split(",") if w] for a in (args.only, args.skip))
    unknown = [w for w in only + skip if w not in CASES]
    if unknown:
        sys.exit(f"flutter-check.py: no case {', '.join(unknown)} (--list has them)")
    if not Path(args.apk).is_file():
        sys.exit(f"flutter-check.py: no {args.apk}: build it with testapks/flutter-fixture/build.sh release")
    out.mkdir(parents=True, exist_ok=True)
    for old in (*out.glob("launch-*.log"), *out.glob("picture-*.png")):
        old.unlink()
    failed, never = [], 0
    names = [n for n in CASES if (not only or n in only) and n not in skip]
    for name in names:
        try:
            if not app.alive() and name not in ("texture_mode", "https", "engine_log"):
                app.start()
                time.sleep(1)
            print(f"ok    {name}: {CASES[name]()}", flush=True)
            never = 0
        except Exception as e:  # noqa: BLE001 (one case's surprise is that case's failure)
            failed.append(name)
            print(f"FAIL  {name}: {e if isinstance(e, Failed) else repr(e)}", flush=True)
            if app.sock is None and name != "engine_log":  # it never drew
                app.quit()
                never += 1
                if never == 2:
                    print("two launches without a first frame: the rest not run", flush=True)
                    failed += names[names.index(name) + 1:]
                    break
            elif app.alive():
                try:  # whatever is open (a dialog, a stuck page) stays out of the next case
                    app.cmd("restart", ok=False)
                    time.sleep(1.5)
                except Failed as gone:
                    print(f"      then: {gone}", flush=True)
    app.quit()
    print(f"{len(names) - len(failed)} of {len(names)} cases passed" + (f"; failed: {', '.join(failed)}" if failed else "") + f" (logs and pictures in {out})")
    return 1 if failed else 0


if __name__ == "__main__":
    for s in (signal.SIGTERM, signal.SIGHUP):  # the instance has a session of its own: end it below
        signal.signal(s, lambda *_: sys.exit(1))
    try:
        sys.exit(main())
    finally:
        app.quit()
        shutil.rmtree(shots, ignore_errors=True)
