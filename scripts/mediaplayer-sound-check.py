#!/usr/bin/env python3
"""The framework MediaPlayer is heard (Mac): while the test app's `apksim://mediaplayer?src=NAME` plays a sound, `audiowatch`
on the instance's control port must give PCM that is not silence, for about the sound's length, and none for a player
that was released. Before, MediaPlayer kept time and played nothing: a chime or a beep was never heard, nor in a tab.

  scripts/mediaplayer-sound-check.py PORT [NAME...]      (an instance of the test app started with --control PORT)
"""
import base64, socket, struct, sys, time

port = int(sys.argv[1])
names = sys.argv[2:] or ["mp3.mp3", "aac-lc.m4a"]


def conn():
    s = socket.create_connection(("127.0.0.1", port), timeout=30)
    return s, s.makefile("rw", newline="\n")


def command(line):
    s, f = conn()
    with s:
        f.write(line + "\n"); f.flush()
        return f.readline().strip()


w, wf = conn()
wf.write("audiowatch\n"); wf.flush()
assert wf.readline().strip() == "ok audiowatch"
w.settimeout(0.5)


def drain(seconds):
    """(seconds of sound, its peak sample) of the chunks that arrive in `seconds`."""
    end, buf, heard, peak = time.time() + seconds, b"", 0.0, 0
    while time.time() < end:
        try:
            d = w.recv(1 << 16)
        except socket.timeout:
            continue
        if not d:
            break
        buf += d
        *lines, buf = buf.split(b"\n")
        for l in lines:
            if not l.startswith(b"u "):
                continue
            f = l.decode().split(" ")
            rate, ch, data = int(f[3]), int(f[4]), base64.b64decode(f[5])
            samples = struct.unpack("<%dh" % (len(data) // 2), data[:len(data) // 2 * 2])
            if any(samples):
                heard += len(samples) / ch / rate
                peak = max(peak, max(abs(v) for v in samples))
    return heard, peak


bad = []
for name in names:
    drain(0.5)
    r = command("open apksim://mediaplayer?src=" + name)
    heard, peak = drain(4)
    said = command("nodes")
    if "completed after" not in said or " error " in said:
        bad.append(f"{name}: the player did not complete: {said[:300]}")
    elif heard < 0.5 or peak < 500:
        bad.append(f"{name}: heard {heard:.2f} s of sound, peak {peak} (open: {r})")
    else:
        print(f"ok: {name}: {heard:.2f} s of sound, peak {peak}")
    command("back")
    time.sleep(0.5)
    after, _ = drain(1.5)
    if after > 0.3:
        bad.append(f"{name}: {after:.2f} s of sound after its screen was closed")
for b in bad:
    print("FAIL:", b, file=sys.stderr)
sys.exit(1 if bad else 0)
