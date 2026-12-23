#!/usr/bin/env python3
"""Sign a disposable package-release staging tree, optionally submit it to Apple."""
import argparse
import json
import plistlib
import subprocess
import tempfile
import time
import zipfile
from pathlib import Path


def run(*args):
    subprocess.run(args, check=True)


def check_tickets(binaries):
    # Allow for ticket propagation after acceptance. Share one retry budget
    # across the tree and never resubmit or repeat successful checks.
    deadline = time.monotonic() + 600
    for path in binaries:
        delay = 10
        while True:
            try:
                run("codesign", "--verify", "-R=notarized", "--check-notarization", path)
                break
            except subprocess.CalledProcessError:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise
                print(f"Retrying ticket lookup for {path.name}", flush=True)
                time.sleep(min(delay, remaining))
                delay = min(delay * 2, 60)
    print(f"Verified notarization for {len(binaries)} binaries")


def submit(archive, credentials):
    result = subprocess.run([
        "xcrun", "notarytool", "submit", archive, *credentials, "--wait", "--output-format", "json"],
        stdout=subprocess.PIPE, text=True)
    print(result.stdout, flush=True)
    try:
        response = json.loads(result.stdout)
    except json.JSONDecodeError:
        result.check_returncode()
        raise
    if response.get("status") != "Accepted":
        if response.get("id"):
            run("xcrun", "notarytool", "log", response["id"], *credentials)
        raise SystemExit("Apple did not accept the submission")
    result.check_returncode()


def is_macho(header):
    if header[:4] == bytes.fromhex("cffaedfe"):
        return True
    # Universal binaries and Java classes share CAFEBABE. The next word is
    # the architecture count in a fat header and the class version in Java.
    return (header[:4] in (bytes.fromhex("cafebabe"), bytes.fromhex("cafebabf"))
            and 0 < int.from_bytes(header[4:8], "big") <= 20)


# The launcher preloads device paths and loopback. HotSpot and the ELF loader
# generate executable code. The GLES library is the Android SDK emulator's ANGLE,
# which Google signs: with library validation on, dyld refuses a library of
# another team, so no Flutter app started and --gles on drew nothing (issue 1207).
# Keep these exceptions off the other executables.
JAVA_ENTITLEMENTS = {
    "com.apple.security.cs.allow-dyld-environment-variables": True,
    "com.apple.security.cs.allow-jit": True,
    "com.apple.security.cs.allow-unsigned-executable-memory": True,
    "com.apple.security.cs.disable-library-validation": True,
}


def check_entitlements(java):
    """The signed java says each exception itself: codesign leaves out what it could not read."""
    shown = subprocess.run(("codesign", "-d", "--entitlements", "-", "--xml", java),
                           check=True, capture_output=True).stdout
    have = plistlib.loads(shown) if shown.strip() else {}
    missing = sorted(k for k, v in JAVA_ENTITLEMENTS.items() if have.get(k) is not v)
    if missing:
        raise RuntimeError(f"{java.name} is signed without {', '.join(missing)}")


def prepare_tree(root, identity, tmp, keychain=None):
    entitlements = tmp / "java.plist"
    entitlements.write_bytes(plistlib.dumps(JAVA_ENTITLEMENTS))
    java = root / "work/jre/bin/java"

    binaries = []

    def process(path):
        options = ["--entitlements", entitlements] if path == java else []
        if keychain:
            options.extend(["--keychain", keychain])
        if identity:
            run("codesign", "--force", "--options", "runtime", "--sign", identity,
                "--timestamp", *options, path)
        run("codesign", "--verify", "--strict", "--all-architectures", path)
        run("codesign", "-v", "-R=anchor apple generic and certificate leaf[field.1.2.840.113635.100.6.1.13] exists", path)
        if identity and path == java:
            check_entitlements(path)
        binaries.append(path)

    # These two unsigned jars also contain Mach-O code. sqlite4java's
    # Intel-only library cannot run on Apple Silicon. Conscrypt extracts its
    # library at runtime, so sign the actual bytes it will load.
    lib = root / "work/runtime/lib"
    conscrypt, = lib.glob("conscrypt-openjdk-uber-*.jar")
    shadows, = lib.glob("shadows-framework-*.jar")
    sqlite = "sqlite4java/osx/libsqlite4java.dylib"
    with zipfile.ZipFile(shadows) as jar:
        if sqlite in jar.namelist():
            if not identity:
                raise RuntimeError("unexpected Intel sqlite4java library")
            run("zip", "-qd", shadows, sqlite)
    entry = "META-INF/native/libconscrypt_openjdk_jni-osx-aarch_64.dylib"
    with zipfile.ZipFile(conscrypt) as jar:
        native = Path(jar.extract(entry, tmp))
    process(native)
    if identity:
        subprocess.run(["zip", "-q", conscrypt, entry], cwd=tmp, check=True)
    with zipfile.ZipFile(conscrypt) as jar:
        if jar.read(entry) != native.read_bytes():
            raise RuntimeError("signed Conscrypt library missing")

    for path in sorted(root.rglob("*")):
        if path.is_symlink() or not path.is_file():
            continue
        with path.open("rb") as stream:
            header = stream.read(8)
        if is_macho(header):
            process(path)
    return binaries


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", type=Path)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--identity", help="Developer ID Application identity hash")
    mode.add_argument("--already-signed", action="store_true", help="check existing signatures without re-signing")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--profile", help="submit to Apple with this notarytool keychain profile")
    action.add_argument("--check-notarization", action="store_true", help="verify tickets without submitting")
    parser.add_argument("--keychain", help="keychain containing the signing identity and notarytool profile")
    args = parser.parse_args()
    if args.keychain and not args.profile:
        parser.error("--keychain requires --profile")
    root = args.stage.resolve()
    if not (root / "work/release").is_file() or not (root / "work/jre/bin/java").is_file():
        parser.error("expected an unpacked Mac release")
    if args.check_notarization and args.identity:
        parser.error("--check-notarization requires --already-signed")
    if args.identity in ("", "-") or args.profile == "":
        parser.error("expected Developer ID identity and nonempty profile when specified")
    with tempfile.TemporaryDirectory() as directory:
        tmp = Path(directory)
        binaries = prepare_tree(root, args.identity, tmp, args.keychain)
        if args.profile:
            archive = tmp / "apksim.zip"
            run("ditto", "-c", "-k", "--keepParent", root, archive)
            credentials = ["--keychain-profile", args.profile]
            if args.keychain:
                credentials.extend(["--keychain", args.keychain])
            submit(archive, credentials)
        if args.profile or args.check_notarization:
            check_tickets(binaries)


if __name__ == "__main__":
    main()
