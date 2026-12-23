#!/usr/bin/env python3
"""Runs CI's fast, image-free checks in parallel across CPU cores.

Usage: run-quick-checks.py [-j N]
Each check is self-contained (ephemeral ports, temp dirs). Prints one timing line per check
in list order, prints full output for any failure, and exits 1 if any check fails.
"""
import argparse, concurrent.futures, os, subprocess, sys, time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEBUG_APK = "testapks/composeapp/app/build/outputs/apk/debug/app-debug.apk"
MINIFIED_APK = "testapks/composeapp/app/build/outputs/apk/minified/app-minified.apk"

# Ordered roughly slowest-first so the parallel pool finishes with minimal tail latency.
CHECKS = [
    ("Test-run CPU gate self-test", [sys.executable, "scripts/test-cpu-gate.py", "--self-test"]),
    ("throughput.py check", [sys.executable, "scripts/throughput-check.py"]),
    ("Every image check has a CI leg", ["scripts/ci-leg.sh", "--check"]),
    ("What a change makes CI run", ["scripts/ci-changes-check.sh"]),
    ("Self-hosted runner hook check", [sys.executable, "scripts/runner-hook-check.py"]),
    ("Test suites file check", [sys.executable, "scripts/suites-check.py"]),
    ("network tap check", ["scripts/check-net-tap.sh"]),
    ("h2 check", ["scripts/check-h2-tunnel.sh"]),
    ("Heap trim check", ["scripts/check-heap-trim.sh"]),
    ("device inspector check", ["scripts/check-device-proxy.sh", f"{DEBUG_APK}=yes"]),
    ("device inspector check, overlapping runs", ["scripts/check-proxy-watchdogs.sh"]),
    ("apksim avd", ["scripts/check-avd.sh"]),
    ("Subsystem audit", [sys.executable, "scripts/subsystem-audit-check.py"]),
    ("Known gaps", [sys.executable, "scripts/known-gaps-check.py", "--static"]),
    ("journey.py check", [sys.executable, "scripts/journey-start-check.py"]),
    ("Corpus selftest", ["bash", "-c", f"{sys.executable} scripts/corpus.py --selftest && {sys.executable} scripts/corpus-run.py --selftest"]),
    ("tab relay check", ["scripts/check-tab-relay.sh"]),
    ("network fetch check", ["scripts/check-net-fetch.sh"]),
    ("Translator check", ["scripts/check-translator.sh"]),
    ("Stub census check", ["scripts/stub-census.sh"]),
    ("Mapped resource tables check", ["scripts/check-mapped-resources.sh", DEBUG_APK]),
    ("Affected-test CI planner check", [sys.executable, "scripts/affected-ci-check.py"]),
    ("Class cache key check", [sys.executable, "scripts/class-cache-key-check.py"]),
    ("Library fixture check", ["scripts/library-fixture-check.sh"]),
    ("JVM client check", ["scripts/client-check.sh", "--no-launch"]),
    ("Call-site check", ["scripts/check-call-sites.sh"]),
    ("Compat-table check", ["scripts/check-compat-table.sh"]),
    ("Class-cache siblings check", ["scripts/check-class-cache-siblings.sh"]),
    ("Class-cache hints check", ["scripts/check-class-cache-hints.sh"]),
    # In CI the minified leg checks the APK's profile (scripts/ci-smoke.sh): these do not wait for the minified build.
    ("Baseline profile check", ["scripts/check-baseline-profile.sh"] + [MINIFIED_APK] * os.path.isfile(os.path.join(ROOT, MINIFIED_APK))),
    ("Upload digest check", ["scripts/check-upload-digest.sh"]),
    ("Media probe check", ["scripts/check-media-probe.sh"]),
    ("Download credentials check", ["scripts/check-download-auth.sh"]),
    ("Ranged APK entry reuse check", ["scripts/check-range-reuse.sh"]),
    ("Asset listing check", ["scripts/check-asset-list.sh"]),
    ("Mapped ZIP and class path check", ["scripts/check-mapped-zip.sh"]),
    ("journey check", ["scripts/check-journey.sh"]),
    ("relaunch.sh check", ["scripts/check-relaunch.sh"]),
    ("instrument runners check", ["scripts/check-instrument-runners.sh"]),
    ("Launch selection check", ["scripts/launch-priority-check.sh"]),
    ("serve pacing check", ["scripts/check-pacer.sh"]),
    ("Maestro driver adapter check", ["scripts/check-maestro-driver.sh"]),
    ("GitHub issue claims", ["node", "--test", "scripts/issue-claims-check.mjs"]),
    ("Browser frame playout under simulated jitter", ["node", "scripts/playout-check.cjs"]),
    ("serve adaptive bitrate check", ["scripts/check-bitrate.sh"]),
    ("control channel gate check", ["scripts/check-control-auth.sh"]),
    ("control clients do not echo typed text", [sys.executable, "scripts/control-echo-check.py"]),
    ("AndroidKeyStore entry API check", ["scripts/check-simkeystore.sh"]),
    ("virtual audio output check", ["scripts/check-virtual-out.sh"]),
    ("Opus packet check", ["scripts/check-opus-tap.sh"]),
    ("crash report check", ["scripts/check-crash.sh"]),
    ("forward link check", ["scripts/check-forward-link.sh"]),
    ("serve ttl check", ["scripts/check-ttl.sh"]),
    ("inspector rule patterns", ["scripts/check-inspector-rules.sh"]),
    ("network host allow list", ["scripts/check-host-allow.sh"]),
    ("device cat check", ["scripts/check-device-cat.sh"]),
    ("replay match check", ["scripts/check-replay-match.sh"]),
    ("recording passwords check", ["scripts/check-secrets.sh"]),
    ("Pinned releases (apksim use)", ["scripts/check-use.sh"]),
    ("Sockets bound under --no-network are on loopback", ["scripts/check-loopback-bind.sh"]),
    ("State folders of an installed release", ["scripts/check-state-folders.sh"]),
    ("GNU tools first in PATH", ["scripts/check-gnu-tools.sh"]),
    ("Exit statuses of training", ["scripts/check-train-status.sh"]),
    ("Saved launch options", ["scripts/check-launch-config.sh"]),
    ("visual-diff.py check", [sys.executable, "scripts/visual-diff-check.py"]),
    ("ci-fetch-artifact.py check", [sys.executable, "scripts/ci-fetch-artifact.py", "--self-test"]),
    ("replay-adb.py check", [sys.executable, "scripts/replay-adb-check.py"]),
    ("crawl.py replay check", [sys.executable, "scripts/crawl-replay-check.py"]),
    ("crawl-select.py and --diff-seed check", [sys.executable, "scripts/crawl-select-check.py"]),
    ("crawl.py --diff-seed gone screens", [sys.executable, "scripts/crawl-diff-seed-check.py"]),
    ("crawl.py data comparison", [sys.executable, "scripts/crawl-data-check.py"]),
    ("crawl.py screen ids", [sys.executable, "scripts/crawl-ids-check.py"]),
    ("crawl.py --freeze-network recording", [sys.executable, "scripts/crawl-freeze-check.py"]),
    ("droidsim engine, without the Android CLI", [sys.executable, "scripts/droidsim-engine-check.py", "--offline", DEBUG_APK]),
    ("Claude Code hooks", [sys.executable, "scripts/check-claude-hooks.py"]),
    ("Scripts the image and the release ship", [sys.executable, "scripts/check-shipped-scripts.py"]),
    ("Launch options", [sys.executable, "scripts/check-launch-options.py"]),
    ("multiapp nodes parsers", ["scripts/multiapp-check.sh", "--parse-check"]),
    ("Native census", [sys.executable, "scripts/native-census.py"]),
    ("Bundle index", [sys.executable, "scripts/bundle-index-check.py"]),
    ("Coverage of changed lines", [sys.executable, "scripts/coverage-diff-check.py"]),
    ("Device profile converter", [sys.executable, "scripts/device-profile-json-check.py", "--converter-only"]),
    ("Release promotion", [sys.executable, "scripts/promote-release-check.py"]),
    ("serve-audio-check self-test", [sys.executable, "scripts/serve-audio-check.py", "--self-test"]),
    ("Approval of outside pull requests", [sys.executable, "scripts/outside-approval.py", "--self-test"]),
]


def run_one(item):
    name, cmd = item
    t0 = time.monotonic()
    env = dict(os.environ, APKSIM_STANDBY="0")
    r = subprocess.run(cmd, cwd=ROOT, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    return name, r.returncode, time.monotonic() - t0, r.stdout


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("-j", type=int, default=min(4, os.cpu_count() or 4))
    a = ap.parse_args()
    t_start = time.monotonic()
    failed = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, a.j)) as ex:
        for name, rc, secs, out in ex.map(run_one, CHECKS):
            status = "ok  " if rc == 0 else f"FAIL ({rc})"
            print(f"{status:10s} {secs:5.1f}s  {name}", flush=True)
            if rc != 0:
                failed.append((name, rc, out))
    total = time.monotonic() - t_start
    print(f"\n{len(CHECKS) - len(failed)}/{len(CHECKS)} quick checks passed in {total:.1f}s ({a.j} workers)", flush=True)
    for name, rc, out in failed:
        print(f"\n=== FAIL: {name} (exit {rc}) ===\n{out[-4000:]}", file=sys.stderr)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
