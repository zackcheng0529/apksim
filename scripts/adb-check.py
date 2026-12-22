#!/usr/bin/env python3
"""Checks an instance's adb device the way a tool with an on-device server uses it (the Android CLI's `layout` and
`input`): `adb install` of an instrumentation-only APK, `am instrument -w ... &` until status 200, `am broadcast` with
result data, `adb forward` to the server's local socket, requests that read the screen and tap through UiAutomation,
then finish and uninstall. The server is the test app project's `uiserver` module.

  scripts/adb-check.py SERIAL UISERVER_APK [APP_APK]      (SERIAL: localhost:PORT, an instance started with --adb PORT)
  scripts/adb-check.py --log FILE                         (then, that instance's log: what the injected events left there)
  scripts/adb-check.py --update APP_APK UISERVER_APK [SERIAL]      (installs of another build, on SERIAL or instances of its own)

Runs against the test app (phone device): it opens the Home tab, reads it with `uiautomator dump` (to /sdcard and to
/dev/tty, full and --compressed), taps the FAB, then presses and holds it with `input swipe`; then types into
`apksim://edittext` with injected keys; then `pm list features`
and `svc bluetooth disable|enable` on the app's apksim://bluetooth screen; then opens dialogs from `apksim://dialogs` and
checks which windows UiAutomation, `uiautomator dump --windows` and `nodes` report; and opens its `apksim-qa://` links with
`open`, `restart` and `am start` (deep_links). With APP_APK (the APK the instance
runs), `adb install -g` of it grants its runtime permissions, pushed or in an install session, and a plain install does not. Exits non-zero with the reason on the
first failure. adb comes from PATH, or $ADB.

--update: `adb install -r` of another build of the running app (the same content and key, another file) puts that build in
place (issue 1143): Success once it is loaded, on the same connection, with the app's data and permissions, the
instrumentation installed beside it, MY_PACKAGE_REPLACED, a following logcat and an open shell that go on, and `am start` as
Expo and Android Studio send it. Without SERIAL: that on a cold launch, one from a standby (on a Mac) and one with `--adb
emulator`, then on an unsigned build what a device refuses (a downgrade without -d, another signature, -R), the app's own
restart after an update, the launched file left as it was, `--no-relaunch-on-exit`, a build that crashes as it starts
(installed, and the instance ends) and, on a Mac, a restart that fails (the client hears why, and all goes on).
"""
import atexit
import os
import re
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import zipfile
import zlib
import time
import xml.etree.ElementTree as ET

PKG = "dev.apksim.uiserver"
SOCKET = "dev.apksim.uiserver"
APP = "dev.apksim.composeapp"
CAMERA = "android.permission.CAMERA"


ADB = os.environ.get("ADB", "adb")


def adb(serial, *args, check=True):
    r = subprocess.run([ADB, "-s", serial, *args], capture_output=True, text=True, timeout=120)
    out = r.stdout + r.stderr
    if check and r.returncode != 0:
        fail(f"adb {' '.join(args)} exited {r.returncode}: {out.strip()}")
    return out


LOG = None  # an instance's own (--update)


def fail(why):
    print(f"adb check FAILED: {why}", file=sys.stderr)
    if LOG:
        print("the instance's log ends:\n" + "".join(open(LOG).readlines()[-25:]), file=sys.stderr)
    sys.exit(1)


def request(port, line):
    with socket.create_connection(("127.0.0.1", port), timeout=30) as s:
        s.sendall((line + "\n").encode())
        f = s.makefile("r", encoding="utf-8")
        if line == "texts":
            lines = []
            for l in f:
                if l == "\n":
                    break
                lines.append(l.rstrip("\n"))
            return lines
        return f.readline().strip()


def screenrecord(serial):
    """`adb shell screenrecord --time-limit 2 /sdcard/F`: returns after the limit, the file pulls and is not empty."""
    t = time.time()
    out = adb(serial, "shell", "screenrecord", "--time-limit", "2", "--size", "640x360", "/sdcard/adb-check-rec.avi")
    took = time.time() - t
    if out.strip() or not 1.5 < took < 8:
        fail(f"screenrecord printed {out!r} after {took:.1f} s")
    with tempfile.TemporaryDirectory() as d:
        dest = os.path.join(d, "r.avi")
        adb(serial, "pull", "/sdcard/adb-check-rec.avi", dest)
        if os.path.getsize(dest) < 1000:
            fail("screenrecord's file is empty")
    adb(serial, "shell", "rm", "/sdcard/adb-check-rec.avi")
    if "Usage" not in adb(serial, "shell", "screenrecord", check=False):
        fail("screenrecord without a file did not print its usage")


def uiautomator_dump(serial):
    """`uiautomator dump` as scripts use it on a device: the stock XML, parsed, against what `apksim nodes` reports."""
    adb(serial, "shell", "input", "tap", "130", "1690")  # the Home tab
    time.sleep(1)
    out = adb(serial, "shell", "uiautomator", "dump").strip()
    if out != "UI hierchary dumped to: /sdcard/window_dump.xml":
        fail(f"uiautomator dump said {out!r}")
    text = adb(serial, "exec-out", "cat", "/sdcard/window_dump.xml")
    if not text.startswith("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation=\"0\">"):
        fail(f"uiautomator dump's file does not start as the stock tool's: {text[:120]!r}")
    root = ET.fromstring(text)
    nodes = list(root.iter("node"))
    attrs = ["index", "text", "resource-id", "class", "package", "content-desc", "checkable", "checked", "clickable",
             "enabled", "focusable", "focused", "scrollable", "long-clickable", "password", "selected", "bounds"]
    for n in nodes:
        if [k for k in n.attrib if k != "NAF"] != attrs or not re.fullmatch(r"\[-?\d+,-?\d+\]\[-?\d+,-?\d+\]", n.get("bounds")):
            fail(f"a dumped node differs from the stock tool's: {n.attrib}")
    if not any(re.fullmatch(r"FAB clicks: \d+", n.get("text")) for n in nodes):
        fail("uiautomator dump has no 'FAB clicks' text")
    if not any(n.get("resource-id") == "android:id/content" for n in nodes):
        fail("uiautomator dump leaves out views not important for accessibility (android:id/content)")
    # The FAB: Modifier.testTag("fab") under testTagsAsResourceId, its Icon's description "Add".
    fab = [n for n in nodes if n.get("resource-id") == "fab"]
    if not fab or fab[0].get("clickable") != "true":
        fail(f"uiautomator dump has no clickable node with resource-id 'fab': {[n.attrib for n in fab]}")
    if not any(n.get("content-desc") == "Add" for n in fab[0].iter("node")):
        fail("uiautomator dump has no content-desc 'Add' in the FAB")
    # Every element `nodes` lists is in the dump, with the same bounds, except those it marks offscreen (wholly hidden,
    # here under the navigation bar): the stock dumper leaves out nodes not visible to the user.
    bounds = {n.get("bounds") for n in nodes}
    listed = re.findall(r"\[(\d+),(\d+),(\d+),(\d+)\](?! offscreen)", adb(serial, "shell", "apksim", "nodes"))
    missing = [b for b in listed if "[%s,%s][%s,%s]" % b not in bounds]
    if not listed or missing:
        fail(f"uiautomator dump lacks bounds that `nodes` reports: {missing or 'nodes listed nothing'}")
    # To /dev/tty, as `adb exec-out uiautomator dump /dev/tty` is used: the XML, then the line.
    out = adb(serial, "exec-out", "uiautomator", "dump", "--compressed", "/dev/tty")
    xml, _, tail = out.rpartition("UI hierchary dumped to: ")
    if tail.strip() != "/dev/tty":
        fail(f"uiautomator dump /dev/tty ended {out[-80:]!r}")
    compressed_root = ET.fromstring(xml)
    compressed = list(compressed_root.iter("node"))
    if not compressed or len(compressed) >= len(nodes) or any(n.get("class") == "android.widget.LinearLayout" for n in compressed):
        fail(f"uiautomator dump --compressed kept views not important for accessibility ({len(compressed)} of {len(nodes)})")
    # The provider host (AndroidComposeView, the ComposeView's child) is important on a device, so compressed keeps it
    # and every Compose node under it: the same path from the ComposeView down to the FAB as in the full dump.
    def path_to_fab(tree):
        for cv in tree.iter("node"):
            if cv.get("class") == "androidx.compose.ui.platform.ComposeView":
                def down(n, path):
                    if n.get("resource-id") == "fab":
                        return path
                    for c in n:
                        p = down(c, path + [(c.get("index"), c.get("class"), c.get("bounds"))])
                        if p:
                            return p
                    return None
                return down(cv, [])
        return None
    full_path, compressed_path = path_to_fab(root), path_to_fab(compressed_root)
    if not compressed_path or compressed_path != full_path:
        fail(f"uiautomator dump --compressed dropped the AndroidComposeView or Compose nodes above the FAB:"
             f" {compressed_path} against {full_path}")
    adb(serial, "shell", "rm", "/sdcard/window_dump.xml")
    # A file it cannot write (no such folder) is an error the shell goes on from, so a `||` fallback runs.
    out = adb(serial, "shell", "uiautomator dump /sdcard/missing/dump.xml || echo fallback").strip()
    if not out.startswith("ERROR: could not write /sdcard/missing/dump.xml") or not out.endswith("fallback"):
        fail(f"uiautomator dump to a missing folder said {out!r}")


def covered_windows(serial, port):
    """Windows a dialog covers are not reported, as on a device (issue 97): to UiAutomation.getWindows (the server's
    `texts`), `uiautomator dump --windows` and `apksim nodes`; a FLAG_NOT_TOUCH_MODAL dialog leaves the activity in.
    A centred dialog's nodes report its place on the screen, so a tap at them lands."""
    def dialog(which, title):
        adb(serial, "shell", f"am start -W -a android.intent.action.VIEW -d 'apksim://dialogs?open={which}'")
        deadline = time.time() + 10
        while time.time() < deadline:
            texts = request(port, "texts")
            if title in texts:
                return texts
            time.sleep(0.3)
        fail(f"the {which} dialog did not open: {texts}")

    def app_windows():
        adb(serial, "shell", "uiautomator", "dump", "--windows", "/sdcard/windows.xml")
        root = ET.fromstring(adb(serial, "shell", "cat", "/sdcard/windows.xml"))
        return [w for w in root.iter("window") if w.get("type") == "TYPE_APPLICATION"]

    def bounds(text):
        r = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", text)
        return tuple(int(v) for v in r.groups())

    def centred_dialog(win):
        """The centred dialog's nodes are where it is on the screen, and a tap at one's centre reaches it."""
        left, top, right, bottom = bounds(win.get("bounds"))
        if left == 0 or top == 0:
            fail(f"the modal dialog is not centred: {win.get('bounds')}")
        adb(serial, "shell", "uiautomator", "dump", "/sdcard/window_dump.xml")
        root = ET.fromstring(adb(serial, "shell", "cat", "/sdcard/window_dump.xml"))
        count = [n for n in root.iter("node") if n.get("text") == "Count"]
        if not count:
            fail("uiautomator dump has no Count button in the dialog")
        l, t, r, b = bounds(count[0].get("bounds"))
        if not (left <= l and r <= right and top <= t and b <= bottom):
            fail(f"the dialog's Count button [{l},{t}][{r},{b}] is outside the dialog {win.get('bounds')}")
        if f"[{l},{t},{r},{b}] clickable text=\"Count\"" not in adb(serial, "shell", "apksim", "nodes"):
            fail("`nodes` and uiautomator dump disagree on the Count button's bounds")
        if request(port, f"tap {(l + r) // 2} {(t + b) // 2}") != "ok":
            fail("tap was not answered")
        deadline = time.time() + 5
        while "dialog taps: 1" not in (texts := request(port, "texts")):
            if time.time() > deadline:
                fail(f"a tap at the Count button's bounds did not reach it: {texts}")
            time.sleep(0.2)

    def close():
        adb(serial, "shell", "input", "keyevent", "BACK")  # the dialog
        adb(serial, "shell", "input", "keyevent", "BACK")  # the activity under it
        time.sleep(0.5)

    behind = "Behind the dialogs"
    for which, title in (("full", "Full-screen dialog open"), ("modal", "Small modal dialog open")):
        texts = dialog(which, title)
        if behind in texts:
            fail(f"UiAutomation reported the activity under the {which} dialog: {texts}")
        wins = app_windows()
        if len(wins) != 1 or not any(n.get("text") == title for n in wins[0].iter("node")):
            fail(f"uiautomator dump --windows under the {which} dialog: {[(w.get('title'), w.get('bounds')) for w in wins]}")
        if behind in adb(serial, "shell", "apksim", "nodes"):
            fail(f"`nodes` listed the activity under the {which} dialog")
        if behind not in adb(serial, "shell", "apksim", "nodes", "all"):
            fail(f"`nodes all` left out the activity under the {which} dialog")
        if which == "modal":
            centred_dialog(wins[0])
        close()
    texts = dialog("nonmodal", "Small non-modal dialog open")
    if behind not in texts:
        fail(f"UiAutomation left out the activity under a non-modal dialog: {texts}")
    wins = app_windows()
    if len(wins) != 2:
        fail(f"uiautomator dump --windows under a non-modal dialog: {[(w.get('title'), w.get('bounds')) for w in wins]}")
    close()


def logcat_formats(serial):
    """`logcat -v long -v epoch` as Android Studio's Logcat window reads it (its header regex, from its
    LogcatHeaderParser), and `logcat -B`: logger_entry v4 records as AOSP liblog reads them (issue 880)."""
    # stdout alone: an adb notice on stderr (a daemon starting) is not a log entry
    text = subprocess.run([ADB, "-s", serial, "shell", "logcat", "-d", "-v", "long", "-v", "epoch"], capture_output=True,
                          text=True, timeout=60).stdout
    # ASCII digits only: Studio's header regex is [0-9]-based in effect (it parses them with toInt/toLong)
    header = re.compile(r"^\[ +[0-9]+\.[0-9]{3} +[0-9]+: *[0-9]+ +[VDIWEAF]/.*? +]$", re.ASCII)
    entries = text.split("\n\n")
    heads = [e.lstrip("\n").split("\n", 1)[0] for e in entries if e.strip()]
    if not heads or any(not header.match(h) for h in heads):
        fail("logcat -v long -v epoch: a header Android Studio would not read: "
             + next((h for h in heads if not header.match(h)), "(none)"))
    data = subprocess.run([ADB, "-s", serial, "exec-out", "logcat", "-d", "-B"], capture_output=True, timeout=60).stdout
    off = n = 0
    while off < len(data):
        if off + 28 > len(data):
            fail(f"logcat -B: {len(data) - off} bytes left after {n} records, less than a header")
        ln, hs = struct.unpack_from("<HH", data, off)
        pid, tid, sec, nsec, lid, uid = struct.unpack_from("<iIIIII", data, off + 4)
        payload = data[off + hs:off + hs + ln]
        if hs != 28 or ln > 4068 or len(payload) != ln or payload[-1:] != b"\0" or not 2 <= payload[0] <= 7 \
                or b"\0" not in payload[1:-1] or nsec >= 10**9 or lid != 0 or abs(sec - time.time()) > 86400:
            fail(f"logcat -B: record {n} at byte {off} is not a logger_entry v4: {data[off:off + 48]!r}")
        off += hs + ln
        n += 1
    if n < len(heads):  # more when the app logged between the two reads
        fail(f"logcat -B gave {n} records, logcat -v long {len(heads)} entries before it")
    print(f"ok: logcat -v long -v epoch ({len(heads)} headers Android Studio reads) and -B ({n} records)")
    logcat_known_lines(serial)


def records(data):
    """logger_entry v4 records in data, as (pid, tid, sec, nsec, uid, priority, tag, message bytes)."""
    out, off = [], 0
    while off + 28 <= len(data):
        ln, hs = struct.unpack_from("<HH", data, off)
        pid, tid, sec, nsec, lid, uid = struct.unpack_from("<iIIIII", data, off + 4)
        payload = data[off + hs:off + hs + ln]
        if hs != 28 or len(payload) != ln or ln > 4068 or payload[-1:] != b"\0":
            fail(f"logcat -B: a bad record at byte {off}: {data[off:off + 48]!r}")
        tag, msg = payload[1:-1].split(b"\0", 1)
        out.append((pid, tid, sec, nsec, uid, payload[0], tag.decode(), msg))
        off += hs + ln
    return out


def logcat_known_lines(serial):
    """Lines written with `log -t TAG`, read back: streamed through `shell:` (text and -B), a message cut on a UTF-8
    boundary, -T at a line's own time (epoch and date forms), threadtime,uid, the zone modifiers, and every number
    in ASCII under a locale with other digits (ar-EG)."""
    run = lambda *a: subprocess.run([ADB, "-s", serial, *a], capture_output=True, timeout=60).stdout
    # streaming through shell: (no -d): the line arrives while logcat runs, in text and in binary
    for args, want in ((["-v", "threadtime"], b"I LcStream: streamed\n"), (["-B"], b"LcStream\0streamed\0")):
        proc = subprocess.Popen([ADB, "-s", serial, "shell", "logcat", "-T", "1", *args, "-s", "LcStream"],
                                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        got = bytearray()
        timer = threading.Timer(20, proc.kill)
        timer.start()
        try:
            time.sleep(1.5)
            adb(serial, "shell", "log", "-t", "LcStream", "streamed")
            while want not in got:
                b = proc.stdout.read1(65536)
                if not b:
                    break
                got += b
        finally:
            timer.cancel()
            proc.kill()
            proc.wait()
        if want not in got:
            fail(f"logcat {' '.join(args)} through shell: did not stream the line: {bytes(got[-300:])!r}")
        if args == ["-B"]:
            recs = records(bytes(got[:got.index(want) + len(want)]))
            if not recs or recs[-1][6] != "LcStream" or recs[-1][7] != b"streamed" or recs[-1][5] != 4:
                fail(f"logcat -B through shell: {recs[-1:]!r}")

    # a message longer than a payload: cut at 4068 bytes, not inside a character. adb takes no command over 4 KB, so
    # a one-letter tag (4064 bytes of room) and 4071 bytes, whose byte 4064 is inside an e-acute (cut to 4063)
    long_msg = "x" + "\u00e9" * 2035
    adb(serial, "shell", "log", "-t", "T", long_msg)
    recs = [r for r in records(run("exec-out", "logcat", "-d", "-B", "-s", "T")) if r[6] == "T"]
    if not recs:
        fail("logcat -B: the long line is missing")
    msg = recs[-1][7]
    try:
        text = msg.decode("utf-8")
    except UnicodeDecodeError:
        fail(f"logcat -B: the long message was cut inside a character: ...{msg[-4:]!r}")
    payload = 1 + 1 + 1 + len(msg) + 1
    if payload != 4067 or not long_msg.startswith(text):
        fail(f"logcat -B: the long message's payload is {payload} bytes, {len(text)} characters")

    # -T TIME at a line's own time: that line and later ones, none before (epoch and date forms, inclusive)
    adb(serial, "shell", "log", "-t", "LcTime", "before")
    time.sleep(0.05)
    adb(serial, "shell", "log", "-t", "LcTime", "after")
    out = run("shell", "logcat", "-d", "-v", "epoch,nsec", "-s", "LcTime").decode()
    m = re.search(r"^ *([0-9]+\.[0-9]{9}) .*: after$", out, re.M | re.A)
    if not m:
        fail(f"logcat -v epoch,nsec: no 'after' line: {out!r}")
    for since in (m.group(1),):
        got = run("shell", "logcat", "-d", "-v", "brief", "-T", since, "-s", "LcTime").decode()
        if "after" not in got or "before" in got:
            fail(f"logcat -T {since}: {got!r}")
    out = run("shell", "logcat", "-d", "-v", "time,year", "-s", "LcTime").decode()
    m = re.search(r"^([0-9]{4}-[0-9]{2}-[0-9]{2} [0-9:]{8}\.[0-9]{3}) .*: after$", out, re.M | re.A)
    if not m:
        fail(f"logcat -v time,year: no 'after' line: {out!r}")
    got = run("shell", "logcat", "-d", "-v", "brief", "-T", f"'{m.group(1)}'", "-s", "LcTime").decode()
    if "after" not in got or "before" in got:
        fail(f"logcat -T '{m.group(1)}': {got!r}")

    # threadtime,uid: the uid (its name when as short as u0_a1) and the pid in columns of their own, as logprint
    adb(serial, "shell", "log", "-t", "LcUid", "uid line")
    out = run("shell", "logcat", "-d", "-v", "threadtime,uid", "-s", "LcUid").decode()
    if not re.search(r"^[0-9]{2}-[0-9]{2} [0-9:]{8}\.[0-9]{3} +(u[0-9]+_a[0-9]|[0-9]+) +[0-9]+ +[0-9]+ I LcUid   : uid line$",
                     out, re.M | re.A):
        fail(f"logcat -v threadtime,uid: {out!r}")
    out = run("shell", "logcat", "-d", "-v", "time,uid", "-s", "LcUid").decode()
    if not re.search(r"I/LcUid   \( *(u[0-9]+_a[0-9]|[0-9]+): *[0-9]+\): uid line$", out, re.M | re.A):
        fail(f"logcat -v time,uid: {out!r}")

    # zone: the offset after the time (each zone toggles it); a zone's name: the time there, the offset on
    out = run("shell", "logcat", "-d", "-v", "epoch", "-s", "LcUid").decode()
    secs = int(re.search(r"^ *([0-9]+)\.[0-9]{3} ", out, re.M | re.A).group(1))
    out = run("shell", "logcat", "-d", "-v", "time,year,UTC", "-s", "LcUid").decode()
    utc = time.strftime("%Y-%m-%d %H:%M:%S", time.gmtime(secs))
    if not re.search(r"^" + re.escape(utc) + r"\.[0-9]{3} \+0000 I/LcUid", out, re.M | re.A):
        fail(f"logcat -v time,year,UTC: want {utc} +0000: {out!r}")
    out = run("shell", "logcat", "-d", "-v", "time,zone", "-s", "LcUid").decode()
    if not re.search(r"^[0-9-]{5} [0-9:]{8}\.[0-9]{3} [+-][0-9]{4} I/LcUid", out, re.M | re.A):
        fail(f"logcat -v time,zone: no offset: {out!r}")
    out = run("shell", "logcat", "-d", "-v", "time,zone,zone", "-s", "LcUid").decode()
    if not re.search(r"^[0-9-]{5} [0-9:]{8}\.[0-9]{3} I/LcUid", out, re.M | re.A):
        fail(f"logcat -v time,zone,zone: an offset: {out!r}")

    # a locale with its own digits: logcat's numbers stay ASCII (tools parse them)
    before = adb(serial, "shell", "apksim", "locale").strip()
    adb(serial, "shell", "apksim", "locale", "ar-EG")
    try:
        time.sleep(1)
        adb(serial, "shell", "log", "-t", "LcLocale", "digits")
        checks = {
            ("-v", "long", "-v", "epoch"): r"^\[ +[0-9]+\.[0-9]{3} +[0-9]+: *[0-9]+ I/LcLocale +]$",
            ("-v", "threadtime"): r"^[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3} +[0-9]+ +[0-9]+ I LcLocale: digits$",
            (): r"^[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3} +[0-9]+ +[0-9]+ I LcLocale: digits$",
            ("-v", "time,year,zone,usec,uid"): r"^[0-9]{4}-[0-9-]{5} [0-9:]{8}\.[0-9]{6} [+-][0-9]{4} I/LcLocale\( *\w+: *[0-9]+\): digits$",
        }
        for args, pattern in checks.items():
            out = run("shell", "logcat", "-d", *args, "-s", "LcLocale").decode()
            if not re.search(pattern, out, re.M | re.A):
                fail(f"logcat {' '.join(args)} under ar-EG: not ASCII digits: {out!r}")
    finally:
        adb(serial, "shell", "apksim", "locale", before or "en-US")
    print("ok: logcat streams through shell (text, -B), cuts a long line on a UTF-8 boundary, -T TIME, threadtime,uid, "
          "zone and UTC, ASCII digits under ar-EG")


def activity_flags(serial):
    """Starts whose flags finish activities, as a device's activity manager does; they stayed stopped in the stack, their
    windows up. NEW_TASK | CLEAR_TASK (issue 892: an app restarting itself) finishes the whole task; CLEAR_TOP on a
    standard activity finishes it and those above it, and makes it again; a no-history activity finishes once an opaque
    one covers it. Each step starts from MainActivity alone."""
    pkg = "dev.apksim.composeapp"

    def start(cls, *flags):
        adb(serial, "shell", "am", "start", "-W", "-n", f"{pkg}/.{cls}", *flags)

    def expect(want, why):
        stack = adb(serial, "shell", "apksim", "stack").strip()
        if stack != "; ".join(f"{pkg}.{a}" for a in want):
            fail(f"{why}: {stack[:300]!r}")

    start("SecondActivity")
    for _ in range(2):
        start("MainActivity", "--activity-new-task", "--activity-clear-task")
    expect(["MainActivity=resumed"], "a clear-task start left the task's earlier activities")
    start("SecondActivity")
    start("MainActivity", "--activity-clear-top")
    expect(["MainActivity=resumed"], "a clear-top start of a standard activity left the ones above it")
    start("SecondActivity", "--activity-no-history")
    start("MainActivity")  # (not SecondActivity again: am start of the top activity only brings it to the front)
    expect(["MainActivity=resumed", "MainActivity=stopped"], "a no-history activity stayed once another covered it")
    start("SecondActivity", "--activity-no-history")
    start("FloatingActivity")  # see-through: the one below stays, paused
    expect(["FloatingActivity=resumed", "SecondActivity=paused", "MainActivity=stopped", "MainActivity=stopped"],
           "a no-history activity finished under a see-through one")
    # The steps after this one expect MainActivity alone, as the launch left it.
    start("MainActivity", "--activity-new-task", "--activity-clear-task")
    expect(["MainActivity=resumed"], "a clear-task start left the task's earlier activities")


def deep_links(serial):
    """VIEW links by what their filter takes (issues 1046 and 1058): `open`, `restart`, `am start -d`, and that with
    `-p PACKAGE` agree on a filter with DEFAULT alone and one with BROWSABLE too, and all refuse an unmatched host. A
    browser's intent (`-c BROWSABLE`) still needs the BROWSABLE filter. Ends with MainActivity alone, as it began."""
    view = "am start -W -a android.intent.action.VIEW"
    alias, second = f"{APP}.QaLinks", f"{APP}.SecondActivity"

    def alone():
        adb(serial, "shell", "am", "start", "-W", "-n", f"{APP}/.MainActivity", "--activity-new-task", "--activity-clear-task")
        stack = adb(serial, "shell", "apksim", "stack").strip()
        if stack != f"{APP}.MainActivity=resumed":
            fail(f"deep links: the stack before a link: {stack[:300]!r}")

    ways = {
        "open": (lambda u: f"apksim open {u}", f"opening in {alias}"),
        "restart": (lambda u: f"apksim restart {u}", f"ok, {second}"),
        "am start": (lambda u: f"{view} -d {u}", f"Activity: {alias}\n"),
        "am start -p": (lambda u: f"{view} -d {u} -p {APP}", f"Activity: {APP}/{alias}\n"),
        "am start -c BROWSABLE": (lambda u: f"{view} -c android.intent.category.BROWSABLE -d {u} -p {APP}", f"Activity: {APP}/{alias}\n"),
        "am start -p another package": (lambda u: f"{view} -d {u} -p com.example.other", None),
    }
    plain = {"open", "restart", "am start", "am start -p"}
    # The host, and the ways that reach it.
    for link, reached in (("home", plain), ("item/123", plain), ("late", plain), ("web", plain | {"am start -c BROWSABLE"}),
                          ("nope", set()), ("nodefault", set())):
        for way, (command, opened) in ways.items():
            if link == "nodefault" and way == "am start -p":
                continue  # (its resolution does not ask for DEFAULT, as a device's does: not what this checks)
            alone()
            out = adb(serial, "shell", command(f"apksim-qa://{link}"), check=False)
            stack = adb(serial, "shell", "apksim", "stack").strip()
            if way in reached:
                if opened not in out or not stack.startswith(f"{second}=resumed"):
                    fail(f"{way} of apksim-qa://{link} did not open it: {out[:300]!r}, stack {stack[:200]!r}")
            elif not re.search("no activity in |unable to resolve", out) or stack != f"{APP}.MainActivity=resumed":
                fail(f"{way} of apksim-qa://{link}, which no filter takes, was not refused: {out[:300]!r}, stack {stack[:200]!r}")
    alone()


def dumpsys(serial):
    """`dumpsys activity activities|top`, `window windows`, `package`, `alarm`, `jobscheduler` and `notification`, in the
    formats tools grep: ActivityRecord and Window lines, Package [..] with versionName, Alarm and JOB and
    NotificationRecord entries from what the app scheduled and posted."""
    pkg = "dev.apksim.composeapp"
    adb(serial, "shell", "am", "start", "-W", "-a", "android.intent.action.VIEW", "-d", "apksim://notify?kind=ongoing")
    adb(serial, "shell", "am", "start", "-W", "-a", "android.intent.action.VIEW", "-d", "apksim://bluetooth")
    time.sleep(1)
    out = adb(serial, "shell", "dumpsys", "activity", "activities")
    if "ACTIVITY MANAGER ACTIVITIES" not in out or not re.search(r"Hist\s+#0: ActivityRecord\{\w+ u0 " + pkg + r"/\S+ t\d+\}", out):
        fail(f"dumpsys activity activities lacks the stack's ActivityRecords: {out[:400]!r}")
    m = re.search(r"mResumedActivity: ActivityRecord\{\w+ u0 " + pkg + r"/(\S+) t\d+\}", out)
    if not m or "BluetoothActivity" not in m.group(1) or "state=RESUMED" not in out:
        fail(f"dumpsys activity activities: resumed activity is not the Bluetooth screen: {out[:600]!r}")
    top = adb(serial, "shell", "dumpsys", "activity", "top")
    if not re.search(r"^TASK " + pkg + r" id=\d+", top, re.M) or not re.search(r"^  ACTIVITY " + pkg + "/", top, re.M):
        fail(f"dumpsys activity top is not TASK/ACTIVITY lines: {top[:300]!r}")
    out = adb(serial, "shell", "dumpsys", "window", "windows")
    if not re.search(r"Window #0 Window\{\w+ u0 " + pkg + r"/\S+\}:", out) or not re.search(r"mFrame=\[0,0\]\[\d+,\d+\]", out) \
            or not re.search(r"mCurrentFocus=Window\{\w+ u0 " + pkg, out):
        fail(f"dumpsys window windows lacks the app's window: {out[:600]!r}")
    out = adb(serial, "shell", "dumpsys", "package", pkg)
    if f"Package [{pkg}]" not in out or not re.search(r"versionName=\S+", out) or not re.search(r"versionCode=\d+ minSdk=\d+ targetSdk=\d+", out) \
            or "android.permission.INTERNET" not in out:
        fail(f"dumpsys package {pkg} lacks the package's record: {out[:600]!r}")
    if "Unable to find package: no.such.pkg" not in adb(serial, "shell", "dumpsys", "package", "no.such.pkg"):
        fail("dumpsys package of an unknown package did not say so")
    # The Settings tab's Background button schedules job 7 (1 s latency) and an alarm (1.5 s): dump both in the same
    # shell command as the tap, before either fires.
    adb(serial, "shell", "am", "start", "-W", "-n", pkg + "/.MainActivity")
    # `am start -W` returns once the activity is resumed and has drawn (a tap right after it was once lost to a slow first
    # composition in CI, leaving the Home tab): the stack's top says so, and the tap is retried until the Settings tab
    # ("Preferences") shows.
    deadline = time.time() + 5
    while not (stack := adb(serial, "shell", "apksim", "stack").strip()).startswith(pkg + ".MainActivity=resumed") \
            and time.time() < deadline:
        time.sleep(0.2)
    if not stack.startswith(pkg + ".MainActivity=resumed"):
        fail(f"am start -W returned before MainActivity was resumed: {stack[:300]!r}")
    for attempt in range(3):
        adb(serial, "shell", "input", "tap", "550", "1690")
        time.sleep(1)
        if 'text="Preferences"' in adb(serial, "shell", "apksim", "nodes"):
            break
    for _ in range(3):
        adb(serial, "shell", "input", "swipe", "400", "1500", "400", "300")
    time.sleep(0.5)
    nodes = adb(serial, "shell", "apksim", "nodes")
    m = re.search(r"\[(\d+),(\d+),(\d+),(\d+)\] text=\"Background\"", nodes)
    if not m:
        # What was on the screen instead says which step went wrong (another activity in front, the tab not switched,
        # the list scrolled somewhere else).
        fail(f"the Settings tab has no Background button; activity: {adb(serial, 'shell', 'apksim', 'activity').strip()!r}; "
             f"nodes: {nodes[:1500]!r}")
    x, y = (int(m.group(1)) + int(m.group(3))) // 2, (int(m.group(2)) + int(m.group(4))) // 2
    out = adb(serial, "shell", f"input tap {x} {y}; dumpsys alarm; dumpsys jobscheduler")
    if "Current Alarm Manager state:" not in out or not re.search(r"Pending alarm batches: [1-9]", out) \
            or not re.search(r"ELAPSED_REALTIME #0: Alarm\{\w+ type 3 origWhen \d+ whenElapsed \d+ package " + pkg + r"\}", out):
        fail(f"dumpsys alarm lacks the alarm the app set: {out[:600]!r}")
    if "Current JobScheduler state:" not in out or not re.search(r"JOB #u0a\d+/7: \w+ " + pkg + r"/\S*TripSyncJob", out) \
            or "Minimum latency: 1000ms" not in out:
        fail(f"dumpsys jobscheduler lacks the job the app scheduled: {out[:900]!r}")
    out = adb(serial, "shell", "dumpsys", "notification")
    rec = re.search(r"NotificationRecord\(0x\w+: pkg=" + pkg + r" user=UserHandle\{0\} id=\d+ tag=\S+ importance=\d+ key=0\|" + pkg + r"\|", out)
    if "Current Notification Manager state:" not in out or not rec or "android.title=" not in out:
        fail(f"dumpsys notification lacks the posted notification's record: {out[:800]!r}")
    if "Can't find service: nope" not in adb(serial, "shell", "dumpsys", "nope"):
        fail("dumpsys of an unknown service did not say so")


def wait_texts(port, want, seconds=10):
    """The screen's texts once every one of `want` is among them; fails after `seconds`."""
    deadline = time.time() + seconds
    while True:
        texts = request(port, "texts")
        if all(w in texts for w in want):
            return texts
        if time.time() > deadline:
            fail(f"wanted {want} on screen: {texts}")
        time.sleep(0.3)


def typed_keys(serial, port):
    """Keys injected through UiAutomation reach a focused text field, by either overload of injectInputEvent, as Maestro
    types (issue 1129): letters, digits, shift by either of its bits, symbols on the number pad, a digit there with Num Lock,
    a letter with Caps Lock, then backspace."""
    shift, shift_left, caps_lock, num_lock = 1, 0x40, 0x100000, 0x200000
    keys = [(48, shift), (37, 0), (16, 0), (62, 0), (8, shift_left), (69, shift_left), (77, 0), (157, 0), (162, 0), (55, 0), (149, num_lock), (29, caps_lock)]
    for overload in ("", " 3"):
        adb(serial, "shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", "apksim://edittext")
        wait_texts(port, ["Type here"])
        for code, meta in keys:
            if request(port, f"key {code} {meta}{overload}") != "true":
                fail(f"injecting key {code} was not answered true")
        wait_texts(port, ["Ti9 !_@+(,5A"])
        for _ in range(5):
            request(port, f"key 67 0{overload}")
        wait_texts(port, ["Ti9 !_@"])
        if request(port, f"key 9999 0{overload}") != "false":
            fail("injecting a key code that does not exist was not refused")
        adb(serial, "shell", "input", "keyevent", "BACK")
        time.sleep(1)


def undelivered(port):
    """Motion events that are not one finger's touch are answered false (log_check: each for its own reason)."""
    for action, fingers in ((7, 1), (8, 1), (11, 1), (5, 2)):  # hover, scroll, a mouse button, and last a second finger
        if request(port, f"motion {action} {fingers}") != "false":
            fail(f"injecting motion action {action} with {fingers} finger(s) was not refused")


def log_check(path):
    """typed_keys and undelivered in the instance's log. What was typed is not to be read there, a key at a time or by its
    modifiers (a password comes the same way), other keys are; and hover does not take the place of a dropped finger."""
    text = open(path, encoding="utf-8", errors="replace").read()
    keys = re.findall(r"^\[apksim\] control [\d:]+ (key .*)$", text, re.M)
    if keys.count("key (1 characters)") < 24:
        fail(f"--log {path}: the injected keys' lines are not there (typed_keys sends 24): {sorted(set(keys))}")
    if "key DEL" not in keys:
        fail(f"--log {path}: a key that types nothing (DEL) is not shown by its name: {sorted(set(keys))}")
    told = [k for k in keys if re.match(r"key (\w|SPACE|MINUS|AT|NUMPAD_\w+|COMMA)\b(?!.*(ctrl|meta))", k)]
    if told:
        fail(f"--log {path}: typed keys can be read: {told}")
    for why in ("a second finger", "hover", "scroll", "a mouse button"):
        if len(re.findall(rf"injectInputEvent: not delivered \({why}", text)) != 1:
            fail(f"--log {path}: not told once as not delivered: {why}")
    print("adb check, the log: injected keys by their length, and why each undelivered event was dropped")


def bluetooth(serial, port):
    """`pm list features` lists the device's (Bluetooth among them), and `svc bluetooth` switches the adapter, which
    the test app's apksim://bluetooth screen shows with the ACTION_STATE_CHANGED broadcasts it received."""
    features = adb(serial, "shell", "pm", "list", "features").split()
    for f in ("android.hardware.bluetooth", "android.hardware.bluetooth_le", "android.hardware.touchscreen"):
        if f"feature:{f}" not in features:
            fail(f"pm list features lacks {f}: {features}")
    adb(serial, "shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", "apksim://bluetooth")
    wait_texts(port, ["bluetooth: on, scanner yes", "broadcasts: none", "features: bluetooth yes, ble yes"])
    adb(serial, "shell", "svc", "bluetooth", "disable")
    wait_texts(port, ["bluetooth: off, scanner yes", "broadcasts: TURNING_OFF OFF"])
    if adb(serial, "shell", "settings", "get", "global", "bluetooth_on").strip() != "0":
        fail("bluetooth_on is not 0 after svc bluetooth disable")
    adb(serial, "shell", "svc", "bluetooth", "enable")
    wait_texts(port, ["bluetooth: on, scanner yes", "broadcasts: TURNING_OFF OFF TURNING_ON ON"])
    adb(serial, "shell", "input", "keyevent", "BACK")
    time.sleep(1)
    # The app turns it off itself (BluetoothAdapter.disable): the same broadcasts, and a device switch (the features
    # applied again) leaves it off; `bluetooth toggle` reads the adapter, so it turns it on.
    adb(serial, "shell", "pm", "grant", APP, "android.permission.BLUETOOTH_CONNECT")  # disable() asks for it
    adb(serial, "shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", "apksim://bluetooth?disable=1")
    wait_texts(port, ["bluetooth: off, scanner yes", "broadcasts: TURNING_OFF OFF"])
    for d in ("tablet", "phone"):
        adb(serial, "shell", "apksim", "device", d)
        time.sleep(1.5)
    state = adb(serial, "shell", "apksim", "bluetooth").strip()
    if not state.startswith("off"):
        fail(f"a device switch turned Bluetooth back on after the app disabled it: {state}")
    if adb(serial, "shell", "settings", "get", "global", "bluetooth_on").strip() != "0":
        fail("bluetooth_on is not 0 after the app disabled Bluetooth")
    adb(serial, "shell", "apksim", "bluetooth", "toggle")
    state = adb(serial, "shell", "apksim", "bluetooth").strip()
    if not state.startswith("on"):
        fail(f"bluetooth toggle after the app disabled it: {state}")
    adb(serial, "shell", "input", "keyevent", "BACK")
    time.sleep(1)


def granting_install(serial, apk):
    """`adb install -g` of the running app: every runtime permission it asks for is granted, whichever way it is sent."""
    def granted():
        out = adb(serial, "shell", "dumpsys", "package", APP)
        return {m[0] for m in re.findall(r"(\S+): granted=(true|false)", out) if m[1] == "true"}

    want = {CAMERA, "android.permission.ACCESS_FINE_LOCATION", "android.permission.POST_NOTIFICATIONS"}
    size, remote = os.path.getsize(apk), "/data/local/tmp/app.apk"
    held = granted() & want  # an earlier check's on this instance (ble-check.py): taken back here, granted again below
    for p in held:
        adb(serial, "shell", "pm", "revoke", APP, p)
    before = granted()
    adb(serial, "push", apk, remote)
    sent = {
        "install -r": lambda: adb(serial, "install", "-r", apk),
        "install -r -g": lambda: adb(serial, "install", "-r", "-g", apk),
        "pm install -g": lambda: adb(serial, "shell", "pm", "install", "-r", "-g", remote),
    }
    for how, run in sent.items():
        out = run()
        if "Success" not in out:
            fail(f"{how} of the running app: {out.strip()}")
        got = granted() - before
        if not (want <= got if "-g" in how else not got) or "android.permission.WRITE_SECURE_SETTINGS" in got:
            fail(f"{how} granted {sorted(got)}")
        for p in got:
            adb(serial, "shell", "pm", "revoke", APP, p)
    created = adb(serial, "shell", "pm", "install-create", "-r", "-g")
    sid = re.search(r"\[(\d+)\]", created)
    if not sid:
        fail(f"pm install-create: {created.strip()}")
    adb(serial, "shell", "pm", "install-write", "-S", str(size), sid[1], "base", remote)
    out = adb(serial, "shell", "pm", "install-commit", sid[1])
    got = granted() - before
    if "Success" not in out or not want <= got:
        fail(f"an install session made with -g: {out.strip()}, granted {sorted(got)}")
    for p in got:
        adb(serial, "shell", "pm", "revoke", APP, p)
    for p in held:
        adb(serial, "shell", "pm", "grant", APP, p)
    adb(serial, "shell", "rm", remote, check=False)


def end_record(data):
    """(offset, central directory's offset) of an APK's end record."""
    at = data.rindex(b"PK\5\6")
    return at, struct.unpack_from("<I", data, at + 16)[0]


def rebuilt(apk, out, tag):
    """APK with TAG in its signing block: another file with the same content, which its v2/v3 signature still covers."""
    data = open(apk, "rb").read()
    end, cd = end_record(data)
    if data[cd - 16:cd] != b"APK Sig Block 42":
        fail(f"{apk} has no v2 signature")
    size = struct.unpack_from("<Q", data, cd - 24)[0]
    pair = struct.pack("<QI", 4 + len(tag), 0x41504B53) + tag
    block = struct.pack("<Q", size + len(pair)) + pair + data[cd - size:cd - 24]
    block += struct.pack("<Q", size + len(pair)) + b"APK Sig Block 42"
    tail = bytearray(data[cd:])
    struct.pack_into("<I", tail, end - cd + 16, cd + len(pair))
    with open(out, "wb") as f:
        f.write(data[:cd - size - 8] + block + tail)
    return out


def other_certificate(apk, out):
    """APK with another name in its signing certificate: the same length and the same entries."""
    data = open(apk, "rb").read()
    _, cd = end_record(data)
    block = cd - struct.unpack_from("<Q", data, cd - 24)[0]
    changed = data[block:cd].replace(b"Android Debug", b"Android Other")
    if changed == data[block:cd]:
        fail(f"{apk} is not signed with a debug key")
    with open(out, "wb") as f:
        f.write(data[:block] + changed + data[cd:])
    return out


def unsigned(apk, out, version, crashes=False):
    """APK without its signature, with VERSION as its versionCode: a new manifest after the last entry. One that CRASHES
    names an Application class it does not have."""
    data = open(apk, "rb").read()
    end, cd = end_record(data)
    entries = bytearray(data[cd:end])
    if data[cd - 16:cd] == b"APK Sig Block 42":
        cd -= struct.unpack_from("<Q", data, cd - 24)[0] + 8
    with zipfile.ZipFile(apk) as z:
        xml = bytearray(z.read("AndroidManifest.xml"))
    at, ids, done = 8, [], False
    while not done:
        kind, _, size = struct.unpack_from("<HHI", xml, at)
        if kind == 0x0180:
            ids = struct.unpack_from(f"<{(size - 8) // 4}I", xml, at + 8)
        elif kind == 0x0102:  # the manifest element: its versionCode's value
            start, step, count = struct.unpack_from("<HHH", xml, at + 24)
            for a in range(at + 16 + start, at + 16 + start + step * count, step):
                name = struct.unpack_from("<I", xml, a + 4)[0]
                if name < len(ids) and ids[name] == 0x0101021B:
                    struct.pack_into("<I", xml, a + 16, version)
                    done = True
            if not done:
                fail(f"{apk}'s manifest has no versionCode")
        at += size
    before = bytes(xml)
    if crashes:
        for coding in ("utf-8", "utf-16-le"):
            xml = xml.replace(f"{APP}.ComposeApp".encode(coding), f"{APP}.ComposeApq".encode(coding))
        if xml == before:
            fail(f"{apk}'s manifest names no {APP}.ComposeApp")
    name = b"AndroidManifest.xml"
    p = 0
    while entries[p + 46:p + 46 + struct.unpack_from("<H", entries, p + 28)[0]] != name:
        p += 46 + sum(struct.unpack_from("<HHH", entries, p + 28))
    crc = zlib.crc32(xml)
    struct.pack_into("<H", entries, p + 10, 0)
    struct.pack_into("<III", entries, p + 16, crc, len(xml), len(xml))
    struct.pack_into("<I", entries, p + 42, cd)
    local = struct.pack("<IHHHHHIIIHH", 0x04034B50, 20, 0, 0, 0, 0x21, crc, len(xml), len(xml), len(name), 0) + name + xml
    tail = bytearray(data[end:])
    struct.pack_into("<I", tail, 16, cd + len(local))
    with open(out, "wb") as f:
        f.write(data[:cd] + local + entries + tail)
    return out


def streamed(serial, apk):
    """The install as Android Studio and Gradle stream it: the APK, then pm's answer, on one connection to the adb server."""
    with socket.create_connection(("127.0.0.1", int(os.environ.get("ANDROID_ADB_SERVER_PORT", 5037))), timeout=120) as s:
        for service in (f"host:transport:{serial}", f"exec:cmd package install -r -t -S {os.path.getsize(apk)}"):
            s.sendall(f"{len(service):04x}{service}".encode())
            if (answer := s.recv(4, socket.MSG_WAITALL)) != b"OKAY":
                fail(f"{service}: {answer!r}")
        with open(apk, "rb") as f:
            s.sendfile(f)
        return s.makefile("rb").read().decode()


def update(serial, apk, uiserver):
    """`adb install` of another build of the running app, each way tools send it (issue 1143)."""
    def path():
        return adb(serial, "shell", "pm", "path", APP).strip()

    def started(why, *args):
        adb(serial, "shell", "am", "start", *args)
        top = adb(serial, "shell", "apksim", "activity")
        if "MainActivity" not in top:
            fail(f"am start as {why} sends it, after the update: {top.strip()}")

    def camera():
        return re.search(rf"{re.escape(CAMERA)}: granted=(\w+)", adb(serial, "shell", "dumpsys", "package", APP))[1] == "true"

    kept = f"/data/data/{APP}/files/adb-check-update"
    adb(serial, "shell", f"echo kept > {kept}")
    adb(serial, "shell", "pm", "grant", APP, CAMERA)
    adb(serial, "install", "-r", uiserver)

    def follow(*args):
        p = subprocess.Popen([ADB, "-s", serial, *args], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        lines = []
        threading.Thread(target=lambda: lines.extend(iter(p.stdout.readline, "")), daemon=True).start()
        return p, lines

    def heard(what, lines, text, count=1):
        deadline = time.time() + 10
        while sum(text in l for l in lines) < count:
            if time.time() > deadline:
                fail(f"{what} from before the updates did not go on: {lines[-5:]}")
            time.sleep(0.1)

    log, lines = follow("logcat", "-T", "1", "-v", "tag")
    file = "/data/local/tmp/adb-check.log"
    to_file, _ = follow("shell", f"logcat -v tag > {file}")
    shell, answers = follow("shell")
    adb(serial, "shell", "log", "-t", "adbcheck", "before the updates")
    print("cd /sdcard\necho before", file=shell.stdin, flush=True)
    heard("a shell", answers, "before")
    heard("logcat", lines, "before the updates")
    seen = {path()}

    def first_installed():
        return re.search(r"firstInstallTime=(.*)", adb(serial, "shell", "dumpsys", "package", APP))[1].strip()

    since = first_installed()

    def installed(how, out):
        now = path()
        if "Success" not in out or "Failure" in out or now in seen:
            fail(f"{how} of another build: {out.strip()}; pm path {now}")
        seen.add(now)
        if adb(serial, "shell", "cat", kept).strip() != "kept" or not camera():
            fail(f"{how} lost the app's data or its camera permission")
        if first_installed() != since:
            fail(f"{how} changed firstInstallTime from {since} to {first_installed()}")
        if PKG not in adb(serial, "shell", "pm", "list", "instrumentation"):
            fail(f"{how} lost the instrumentation installed beside the app")
        heard("logcat", lines, "got android.intent.action.MY_PACKAGE_REPLACED", len(seen) - 1)

    with tempfile.TemporaryDirectory() as d:
        new = rebuilt(apk, os.path.join(d, "new.apk"), b"1")
        installed("adb install -r", adb(serial, "install", "-r", new))
        started("Expo", "-f", "0x20000000", "-n", f"{APP}/.MainActivity")
        started("Android Studio", "-n", f"{APP}/{APP}.MainActivity", "-a", "android.intent.action.MAIN", "-c",
                "android.intent.category.LAUNCHER", "--splashscreen-show-icon")
        now = path()
        if "Success" not in adb(serial, "install", "-r", new) or path() != now:
            fail("the build that runs, installed again, did not stay")
        # As adb streams it (`cmd package install -S`), and a command line that goes on after it.
        new = rebuilt(apk, os.path.join(d, "new2.apk"), b"22")
        installed("a streamed install", streamed(serial, new))
        new = rebuilt(apk, os.path.join(d, "new3.apk"), b"333")
        adb(serial, "push", new, "/data/local/tmp/new.apk")
        adb(serial, "shell", "pm", "revoke", APP, CAMERA)
        sid = re.search(r"\[(\d+)\]", adb(serial, "shell", "cmd", "package", "install-create", "-r", "-g"))[1]
        adb(serial, "shell", "pm", "install-write", sid, "base", "/data/local/tmp/new.apk")
        out = adb(serial, "shell", f"pm install-commit {sid} && ls /data/local/tmp && echo went on")
        installed("a session made with -g", out)
        if "new.apk" not in out or "went on" not in out:
            fail(f"the command line did not go on after the install: {out.strip()}")
        adb(serial, "shell", "rm", "/data/local/tmp/new.apk")
        now = path()
        out = adb(serial, "install", "-r", unsigned(apk, os.path.join(d, "unsigned.apk"), 1), check=False)
        if "INSTALL_PARSE_FAILED_NO_CERTIFICATES" not in out or path() != now:
            fail(f"an unsigned build over a signed one: {out.strip()}")
    adb(serial, "shell", "log", "-t", "adbcheck", "after the updates")
    heard("logcat", lines, "after the updates")
    print("pwd", file=shell.stdin, flush=True)
    heard("a shell", answers, "/sdcard")
    logged = []
    deadline = time.time() + 10
    while not any("after the updates" in l for l in logged) and time.time() < deadline:
        logged = adb(serial, "shell", "cat", file).splitlines()
    for text in ("before the updates", "after the updates"):
        if not any(text in l for l in logged):
            fail(f"the file a logcat writes to has nothing from {text}: {logged[-5:]}")
    for p in (log, to_file, shell):
        p.kill()
        p.wait()
    adb(serial, "shell", "rm", kept, file)
    adb(serial, "uninstall", PKG)


def own_instances(apk, uiserver):
    """`--update`: the update on instances of its own, then what a device refuses."""
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

    def free_port():
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            return s.getsockname()[1]

    def launch(d, target, *options, standby=False, env=(), tries=5):
        """(process, control port, serial) of an instance that is up: cold, or from a standby."""
        global LOG
        control = free_port()
        log = LOG = os.path.join(d, "log")
        with open(log, "w") as f:
            p = subprocess.Popen([os.path.join(root, "apksim"), "--headless", "--fresh", "--control", str(control), *options, target],
                                 stdout=f, stderr=f, env=dict(os.environ, **({"APKSIM_STANDBY": "0"} if not standby else {}), **dict(env)))
        atexit.register(lambda: p.poll() is None and p.terminate())  # a check that failed leaves none
        deadline = time.time() + 60
        while "first-frame" not in (text := open(log).read()):
            if p.poll() is not None or time.time() > deadline:
                fail(f"{' '.join(options)} did not start: {text[-2000:]}")
            time.sleep(0.1)
        warm = "] handoff" in text
        m = re.search(r"adb device on localhost:(\d+)(?: \((emulator-\d+))?", text)
        serial = m[2] or f"localhost:{m[1]}"
        if not m[2]:
            subprocess.run([ADB, "connect", serial], capture_output=True, timeout=30)
        adb(serial, "wait-for-device")
        if standby and not warm:  # one is ready some seconds after a launch's first frame
            if tries == 0:
                fail(f"no standby took the launch: {text[-2000:]}")
            time.sleep(4)
            quit(p, control, serial)
            time.sleep(3)
            return launch(d, target, *options, standby=True, tries=tries - 1)
        return p, control, serial

    def quit(p, control, serial):
        subprocess.run([sys.executable, os.path.join(root, "scripts", "drive.py"), str(control), "quit"], capture_output=True, timeout=30)
        if p.wait(timeout=30) != 0:
            fail(f"the updated instance ended with {p.returncode}")
        subprocess.run([ADB, "disconnect", serial], capture_output=True, timeout=30)

    with tempfile.TemporaryDirectory() as d:
        for what, options, standby in (("a cold launch", ("--adb", "auto"), False),
                                       ("a launch from a standby", ("--adb", "auto"), True),
                                       ("--adb emulator", ("--adb", "emulator"), False)):
            if standby and sys.platform != "darwin":
                continue
            seed = "adb-check-seed"
            p, control, serial = launch(d, apk, *options, "--data-file", f"files/{seed}=text:launch", standby=standby)
            if what == "a cold launch":
                out = adb(serial, "install", "-r", other_certificate(apk, os.path.join(d, "other.apk")), check=False)
                if "Success" in out or "Failure" not in out:
                    fail(f"the same build with another certificate: {out.strip()}")
            adb(serial, "shell", f"echo the app wrote this > /data/data/{APP}/files/{seed}")
            update(serial, apk, uiserver)
            if "the app" not in adb(serial, "shell", "cat", f"/data/data/{APP}/files/{seed}"):
                fail("an update wrote --data-file again")
            quit(p, control, serial)
            print(f"ok   {what}: updated four ways")
        five = unsigned(apk, os.path.join(d, "five.apk"), 5)
        before = open(five, "rb").read()
        p, control, serial = launch(d, five, "--adb", "auto")

        def refused(why, how, *args):
            now = adb(serial, "shell", "pm", "path", APP)
            out = adb(serial, "install", *args, check=False)
            if why not in out or adb(serial, "shell", "pm", "path", APP) != now:
                fail(f"{how}: {out.strip()}")

        def version(want, how, *args):
            out = adb(serial, "install", *args, check=False)
            got = re.search(r"versionCode=(\d+)", adb(serial, "shell", "dumpsys", "package", APP))[1]
            if "Success" not in out or got != want:
                fail(f"{how}: {out.strip()}, version {got}")

        six = unsigned(apk, os.path.join(d, "six.apk"), 6)
        four = unsigned(apk, os.path.join(d, "four.apk"), 4)
        refused("INSTALL_FAILED_UPDATE_INCOMPATIBLE", "a build signed with another key", "-r", apk)
        refused("INSTALL_FAILED_VERSION_DOWNGRADE", "a downgrade", "-r", four)
        refused("INSTALL_FAILED_ALREADY_EXISTS", "-R", "-R", six)
        version("6", "a newer version", "-r", six)
        version("4", "a downgrade with -d", "-r", "-d", four)
        # The app restarts its own process: the build adb installed is the one that comes back, at the same port.
        now, up = adb(serial, "shell", "pm", "path", APP), adb(serial, "shell", "apksim", "stats")
        folder = os.path.dirname(now.strip().removeprefix("package:"))
        os.utime(folder, (1, 1))
        adb(serial, "shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", "'apksim://exit?kind=restart'", check=False)
        deadline = time.time() + 30
        while adb(serial, "shell", "pm", "path", APP, check=False) != now or "launching it again" not in open(os.path.join(d, "log")).read():
            if time.time() > deadline:
                fail(f"the updated app did not come back from restarting itself (was {up.strip()})")
            time.sleep(0.2)
        if os.stat(folder).st_mtime < time.time() - 60:
            fail("a cache sweep could take the build's folder while the app restarts itself")
        if open(five, "rb").read() != before:
            fail("the launched file changed")
        quit(p, control, serial)
        p, control, serial = launch(d, five, "--adb", "auto", "--no-relaunch-on-exit")
        version("5", "the launched file, launched again and installed over itself", "-r", five)
        refused("--no-relaunch-on-exit", "an update with --no-relaunch-on-exit", "-r", six)
        quit(p, control, serial)
        print("ok   an unsigned build: a newer one, a downgrade with -d, and what a device refuses")
        # As on a device: installed, then its process dies as it starts. Here that is the device's end, as for any crash.
        p, control, serial = launch(d, five, "--adb", "auto")
        out = adb(serial, "install", "-r", unsigned(apk, os.path.join(d, "crashes.apk"), 7, crashes=True), check=False)
        if "Success" not in out or p.wait(timeout=30) != 10:
            fail(f"a build that crashes as it starts: {out.strip()}, exit {p.poll()}")
        print("ok   a build that crashes as it starts is installed, and the instance ends with 10")
        if sys.platform != "darwin":
            return
        # A restart that fails: a JDK that is gone meanwhile (a clone of it, which takes no space).
        with open(os.path.join(root, "work", "jdk.path")) as f:
            jdk = os.path.join(root, f.readline().strip())
        own = os.path.join(d, "jdk")
        subprocess.run(["/bin/cp", "-Rc", os.path.realpath(jdk), own], check=True)
        java = os.path.join(own, "bin", "java")
        p, control, serial = launch(d, five, "--adb", "auto", env={"APKSIM_JAVA": java})
        shell = subprocess.Popen([ADB, "-s", serial, "shell"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        adb(serial, "push", six, "/data/local/tmp/six.apk")
        os.rename(java, java + ".gone")
        now = adb(serial, "shell", "pm", "path", APP)
        out = adb(serial, "shell", "pm install -r /data/local/tmp/six.apk; ls /data/local/tmp; pm path " + APP, check=False)
        if "could not restart" not in out or "six.apk\n" not in out or now.strip() not in out:
            fail(f"an update whose restart fails: {out.strip()}")
        out = adb(serial, "shell", "pm install -r /data/local/tmp/six.apk > /data/local/tmp/out; cat /data/local/tmp/out", check=False)
        if not out.startswith("Failure") or "Success" in out:
            fail(f"the same, into a file: {out!r}")
        os.rename(java + ".gone", java)
        version("6", "the same update, once it can restart", "-r", six)
        out = shell.communicate("echo still here\nexit\n", timeout=30)[0]
        if "\nstill here" not in out:
            fail(f"a shell from before both: {out}")
        quit(p, control, serial)
        print("ok   an update whose restart fails: the client hears why, and the instance goes on")


def main():
    if sys.argv[1:2] == ["--log"] and len(sys.argv) == 3:
        return log_check(sys.argv[2])
    if len(sys.argv) in (4, 5) and sys.argv[1] == "--update":
        if len(sys.argv) == 4:
            own_instances(*sys.argv[2:])
        else:
            serial = sys.argv[4]
            subprocess.run([ADB, "connect", serial], capture_output=True, timeout=30)
            adb(serial, "wait-for-device")
            update(serial, *sys.argv[2:4])
        print("adb update check passed")
        return
    if len(sys.argv) not in (3, 4):
        print(__doc__, file=sys.stderr)
        sys.exit(2)
    serial, apk = sys.argv[1], sys.argv[2]
    subprocess.run([ADB, "connect", serial], capture_output=True, timeout=30)
    adb(serial, "wait-for-device")
    uiautomator_dump(serial)
    screenrecord(serial)
    logcat_formats(serial)
    activity_flags(serial)
    deep_links(serial)

    out = adb(serial, "install", "-t", "-g", apk)
    if "Success" not in out:
        fail(f"adb install: {out.strip()}")
    if f"instrumentation:{PKG}/{PKG}.UiServer" not in adb(serial, "shell", "pm", "list", "instrumentation"):
        fail("pm list instrumentation does not list the server")

    # Started as the Android CLI starts its server: in the background, read until it reports it is listening.
    proc = subprocess.Popen([ADB, "-s", serial, "shell", f"am instrument -w {PKG}/.UiServer &"],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    # readline() blocks, so a server that never reports (or never prints a whole line) is ended by a timer.
    timer = threading.Timer(60, proc.kill)
    timer.start()
    seen = ""
    while True:
        line = proc.stdout.readline()
        if not line:
            break
        seen += line
        if "INSTRUMENTATION_STATUS_CODE: 200" in line:
            break
    timer.cancel()
    # The client goes away, as the CLI's does (the server keeps running); reaped either way.
    proc.kill()
    proc.wait(timeout=10)
    proc.stdout.close()
    if "INSTRUMENTATION_STATUS_CODE: 200" not in seen:
        fail(f"am instrument never reported status 200: {seen.strip()}")

    info = adb(serial, "shell", "am", "broadcast", "-a", f"{PKG}.GET_INFO")
    if f'data="version=uiserver-1 socket={SOCKET}"' not in info:
        fail(f"am broadcast did not return the server's info: {info.strip()}")

    port = int(adb(serial, "forward", "tcp:0", f"localabstract:{SOCKET}").strip())
    try:
        adb(serial, "shell", "input", "tap", "130", "1690")  # the Home tab
        time.sleep(1)
        texts = request(port, "texts")
        before = [int(m.group(1)) for t in texts if (m := re.fullmatch(r"FAB clicks: (\d+)", t))]
        if not before:
            fail(f"the server did not read the app's screen: {texts}")
        want = f"FAB clicks: {before[0] + 1}"
        if request(port, "tap 733 1533") != "ok":  # the FAB (phone device, see AGENTS.md)
            fail("tap was not answered")
        deadline = time.time() + 10
        while time.time() < deadline:
            texts = request(port, "texts")
            if want in texts:
                break
            time.sleep(0.3)
        else:
            fail(f"the tap through UiAutomation did not reach the app (wanted {want!r}): {texts}")
        # A press and hold, as `input swipe X Y X Y MS` holds on a device: it returns once the finger has lifted after
        # MS, so the FAB's click (on release) shows straight away. It used to return at once and lift much later.
        want = f"FAB clicks: {before[0] + 2}"
        t0 = time.time()
        adb(serial, "shell", "input", "swipe", "733", "1533", "733", "1533", "1500")
        took = time.time() - t0
        if took < 1.5:
            fail(f"input swipe with a 1500 ms hold returned after {took:.2f} s")
        deadline = time.time() + 5
        while time.time() < deadline:
            texts = request(port, "texts")
            if want in texts:
                break
            time.sleep(0.1)
        else:
            fail(f"the hold had not lifted 5 s after input swipe returned (wanted {want!r}): {texts}")
        typed_keys(serial, port)
        undelivered(port)
        bluetooth(serial, port)
        dumpsys(serial)
        covered_windows(serial, port)
        if request(port, "finish") != "ok":
            fail("finish was not answered")
    finally:
        adb(serial, "forward", "--remove", f"tcp:{port}", check=False)

    time.sleep(1)
    if "Success" not in adb(serial, "uninstall", PKG, check=False):
        fail("adb uninstall failed")
    if len(sys.argv) == 4:
        granting_install(serial, sys.argv[3])
    print("adb check passed: uiautomator dump, install, am instrument, am broadcast, forward to a local socket,"
          " UiAutomation read, tap and typed keys, input swipe hold, clear-task, no-history and clear-top starts, deep links, pm list features, svc bluetooth, dumpsys, windows covered by dialogs")


if __name__ == "__main__":
    main()
