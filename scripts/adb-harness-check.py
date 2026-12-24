#!/usr/bin/env python3
"""Checks what a test harness that drives an emulator over adb needs of the adb device (docs/internals/adb.md "A test
harness's emulator"): `--adb emulator:N` takes that port pair and is listed as `emulator-N`; the shell's exit status
reaches adb (`test -e`, `false`, `pidof` of nothing); `printf > FILE.tmp && mv -f`, `stat -c %s` and `rm -f`; a
`screenrecord ... & echo $!` job with its `/proc/PID` (`test -d`, `stat`, `cmdline`), in `ps -A -o pid=`, ended by
`kill -2` with a playable file left; `cmd package has-feature`; `am force-stop` (no `pidof`, no activity, the device
still answering and a recording still running across it, then `am start` brings the app back); `pm clear` (the data
gone, the device back within the time of a launch, the app stopped until started) and `adb install -r` of another
build (the device back on the new APK, the data kept, stopped). The instance runs with --no-network, and on macOS
it must still hold the loopback library and listen on loopback only after each of those relaunches.

  scripts/adb-harness-check.py APK [CONSOLE_PORT]        (Mac or Linux, by hand; adb from PATH, or $ADB)

It starts its own headless instance (a cold launch: only that can be given another build) with its own state folder,
and the adb server if none runs. Exits non-zero with the reason on the first failure.
"""
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ADB = os.environ.get("ADB", "adb")
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 5700
SERIAL = "emulator-%d" % PORT


def fail(why):
    print("FAILED: " + why)
    sys.exit(1)


def adb(*args, timeout=60):
    r = subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, text=True, timeout=timeout)
    return r.returncode, (r.stdout + r.stderr).replace("\r\n", "\n").strip()


def sh(command):
    return adb("shell", command)


def expect(command, rc, out=None):
    got = sh(command)
    if got[0] != rc or (out is not None and got[1] != out):
        fail("`%s` gave status %d and %r, not %d%s" % (command, got[0], got[1], rc, "" if out is None else " and %r" % out))
    return got[1]


def booted(seconds, why):
    """Waits for the device to answer; returns how long it took."""
    t0 = time.time()
    while time.time() - t0 < seconds:
        try:
            if sh("getprop sys.boot_completed") == (0, "1"):
                return time.time() - t0
        except subprocess.TimeoutExpired:
            pass
        time.sleep(0.3)
    fail("%s: %s did not answer within %d s; adb devices: %s" % (why, SERIAL, seconds, subprocess.run(
        [ADB, "devices"], capture_output=True, text=True).stdout))


def top():
    """The resumed activity's line of `dumpsys activity activities`, or ''."""
    m = re.search(r"^\s*mResumedActivity: (.*)$", sh("dumpsys activity activities")[1], re.M)
    return "" if m is None or m.group(1) == "null" else m.group(1)


def started(pkg, seconds=30):
    t0 = time.time()
    while time.time() - t0 < seconds:
        if sh("pidof " + pkg)[0] == 0 and pkg in top():
            return
        time.sleep(0.3)
    fail("%s did not come up: pidof %r, top %r" % (pkg, sh("pidof " + pkg), top()))


def loopback_only(when):
    """macOS, --no-network: the instance still has the library that keeps its listening sockets on loopback, and
    listens nowhere else. A relaunch starts from the instance's own environment, which must not lose either."""
    if sys.platform != "darwin":
        return
    r = subprocess.run(["pgrep", "-f", "apksim.adbConsolePort=%d" % PORT], capture_output=True, text=True)
    pids = r.stdout.split()
    if len(pids) != 1:
        fail("%s: %d processes with console port %d" % (when, len(pids), PORT))
    files = subprocess.run(["lsof", "-nP", "-p", pids[0]], capture_output=True, text=True).stdout
    if "libloopback.dylib" not in files:
        fail(when + ": the instance runs without libloopback.dylib")
    for line in files.split("\n"):
        if "(LISTEN)" in line and not re.search(r"TCP (127\.0\.0\.1|\[::1\]):\d+ \(LISTEN\)", line):
            fail(when + ": listening beyond loopback: " + line)


def main():
    if len(sys.argv) < 2:
        fail("usage: adb-harness-check.py APK [CONSOLE_PORT]")
    apk = os.path.abspath(sys.argv[1])
    work = tempfile.mkdtemp(prefix="adb-harness-check-")
    log = open(os.path.join(work, "log"), "w")
    env = dict(os.environ, APKSIM_STANDBY="0", APKSIM_HOME=os.path.join(work, "home"))
    proc = subprocess.Popen([os.path.join(ROOT, "apksim"), "--headless", "--no-network", "--adb", "emulator:%d" % PORT, apk],
                            stdout=log, stderr=subprocess.STDOUT, env=env)
    try:
        subprocess.run([ADB, "start-server"], capture_output=True)
        booted(120, "launch")
        text = open(log.name).read()
        if "(emulator-%d:" % PORT not in text:
            fail("no `adb device on ... (emulator-%d` line: %s" % (PORT, text[-800:]))
        pkg = expect("pm list packages -3", 0).split("\n")[0].replace("package:", "")
        started(pkg)
        loopback_only("at launch")

        # The shell's exit status, and the file commands a harness keeps its state with.
        expect("true", 0)
        expect("false", 1)
        expect("test -e /sdcard/harness-none", 1, "")
        expect("test -d /sdcard", 0, "")
        expect("pidof no.such.app || echo NONE", 0, "NONE")
        expect("printf %s '{\"a\":1}' > '/sdcard/h.json.tmp' && mv -f '/sdcard/h.json.tmp' '/sdcard/h.json'", 0, "")
        expect("cat /sdcard/h.json", 0, '{"a":1}')
        expect("stat -c %s /sdcard/h.json", 0, "7")
        expect("test -e /sdcard/h.json.tmp", 1)
        expect("rm -f /sdcard/h.json", 0)
        expect("test -e /sdcard/h.json", 1)
        expect("cmd package has-feature android.hardware.touchscreen", 0, "true")
        expect("cmd package has-feature android.software.leanback", 1, "false")
        print("ok: exit status, test, printf, mv, stat, has-feature")

        # A recording as a background job, across a force-stop.
        job = expect("screenrecord --bit-rate 8000000 '/sdcard/h.mp4' >/dev/null 2>&1 & echo $!", 0)
        if not job.isdigit():
            fail("`screenrecord ... & echo $!` printed %r" % job)
        expect("test -d /proc/" + job, 0)
        stat = expect("cat /proc/%s/stat" % job, 0).split()
        if stat[0] != job or stat[1] != "(screenrecord)" or len(stat) < 22 or not stat[21].isdigit():
            fail("/proc/%s/stat reads %r" % (job, stat))
        r = subprocess.run([ADB, "-s", SERIAL, "shell", "cat /proc/%s/cmdline" % job], capture_output=True)
        argv = r.stdout.rstrip(b"\0").split(b"\0")
        if argv[0] != b"screenrecord" or argv[-1] != b"/sdcard/h.mp4":
            fail("/proc/%s/cmdline reads %r" % (job, r.stdout))
        if job not in expect("ps -A -o pid=", 0).split():
            fail("`ps -A -o pid=` lacks the job")

        expect("am force-stop " + pkg, 0, "")
        expect("pidof " + pkg, 1, "")
        if top():
            fail("an activity is still resumed after force-stop: " + top())
        expect("test -d /proc/" + job, 0)
        if proc.poll() is not None:
            fail("the instance ended at force-stop")
        time.sleep(4)  # longer than an instance lingers once its last activity has finished
        expect("getprop sys.boot_completed", 0, "1")
        launcher = expect("cmd package resolve-activity --brief " + pkg, 0).split("\n")[-1]
        expect("am start -W -n " + launcher, 0)
        started(pkg)
        time.sleep(1)
        expect("kill -2 " + job, 0)
        t0 = time.time()
        while sh("test -d /proc/" + job)[0] == 0:
            if time.time() - t0 > 10:
                fail("the recording did not end at kill -2")
            time.sleep(0.2)
        size = expect("stat -c %s /sdcard/h.mp4", 0)
        if not size.isdigit() or int(size) < 1000:
            fail("the recording is %s bytes" % size)
        # Where an H.264 encoder opens (every Mac), a file asked for as .mp4 is one, as screenrecord's is: the
        # Motion-JPEG fallback is some 100 KB a frame, 30 times a second.
        movie = os.path.join(tempfile.mkdtemp(), "h.mp4")
        adb("pull", "/sdcard/h.mp4", movie)
        with open(movie, "rb") as f:
            head = f.read(12)
        shutil.rmtree(os.path.dirname(movie))
        if sys.platform == "darwin" and head[4:8] != b"ftyp":
            fail("the recording asked for as .mp4 starts with %r" % head)
        expect("kill -2 " + job, 1)
        expect("rm -f /sdcard/h.mp4", 0)
        print("ok: a recording job, force-stop and start (%s bytes recorded)" % size)

        # pm clear: the data goes, the device comes back, the app is stopped.
        expect("run-as %s touch files/harness-marker" % pkg, 0)
        expect("run-as %s ls files/harness-marker" % pkg, 0)
        expect("printf %s kept > /sdcard/h-kept.txt", 0)
        expect("pm clear " + pkg, 0, "Success")
        time.sleep(1.5)
        took = booted(60, "pm clear")
        expect("pidof " + pkg, 1, "")
        if sh("run-as %s ls files/harness-marker" % pkg)[0] == 0:
            fail("the app's file is still there after pm clear")
        expect("cat /sdcard/h-kept.txt", 0, "kept")
        expect("monkey -p %s -c android.intent.category.LAUNCHER 1" % pkg, 0)
        started(pkg)
        loopback_only("after pm clear")
        print("ok: pm clear (the device answered again %.1f s later)" % (took + 1.5))

        # A test's "clear, then open", two commands with nothing between them: the start is not made on the data that
        # is about to go (the relaunch would end it at once); the launch that empties the data makes it.
        expect("run-as %s touch files/harness-marker" % pkg, 0)
        expect("pm clear " + pkg, 0, "Success")
        expect("am start -n " + launcher, 0)
        time.sleep(1.5)
        booted(60, "pm clear and a start")
        started(pkg)
        if sh("run-as %s ls files/harness-marker" % pkg)[0] == 0:
            fail("the app's file is still there after pm clear and a start")
        print("ok: pm clear with a start right behind it: the app is open, on empty data")

        # What a tool sends right behind that start is answered whole: the relaunch comes between two commands, not
        # part-way through one (0.4 s is longer than the relaunch used to wait after a start).
        expect("pm clear " + pkg, 0, "Success")
        expect("am start -n " + launcher, 0)
        expect("sleep 0.4; echo whole", 0, "whole")
        time.sleep(1.5)
        booted(60, "pm clear, a start and a command")
        started(pkg)
        print("ok: pm clear, a start and a command behind it: the command was answered before the relaunch")

        # Another build over the running one: the same APK with a comment in its zip.
        expect("run-as %s touch files/harness-marker" % pkg, 0)
        other = os.path.join(work, "other.apk")
        shutil.copy(apk, other)
        with zipfile.ZipFile(other, "a") as z:
            z.comment = b"another build"
        before = expect("pm path " + pkg, 0)
        rc, out = adb("install", "-r", other, timeout=120)
        if rc != 0 or "Success" not in out:
            fail("adb install -r of another build: " + out)
        time.sleep(1.5)
        took = booted(60, "install -r")
        after = expect("pm path " + pkg, 0)
        if after == before:
            fail("pm path is still " + before)
        expect("pidof " + pkg, 1, "")
        expect("am start -W -n " + launcher, 0)
        started(pkg)
        expect("run-as %s ls files/harness-marker" % pkg, 0)
        loopback_only("after install -r")
        print("ok: install -r of another build (the device answered again %.1f s later)" % (took + 1.5))

        rc, out = subprocess.run([ADB, "-s", SERIAL, "emu", "kill"], capture_output=True, text=True).returncode, ""
        deadline = time.time() + 20
        while time.time() < deadline and proc.poll() is None:
            # (after a relaunch through the launcher the instance may be another process: the port says)
            if sh("true")[0] != 0:
                break
            time.sleep(0.3)
        else:
            if proc.poll() is None:
                fail("adb emu kill did not end the instance")
        print("adb harness check passed")
    finally:
        try:
            subprocess.run([ADB, "-s", SERIAL, "emu", "kill"], capture_output=True, timeout=10)
        except Exception:
            pass
        if proc.poll() is None:
            proc.terminate()
        log.close()
        if sys.exc_info()[0] is None:
            shutil.rmtree(work, ignore_errors=True)
        else:
            print("log: " + log.name)


if __name__ == "__main__":
    main()
