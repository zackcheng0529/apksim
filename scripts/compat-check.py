#!/usr/bin/env python3
"""Check the packaged scan of the test app plus small inputs for individual findings. No runtime needed."""
import io
import json
from pathlib import Path
import runpy
import struct
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
compat = runpy.run_path(str(ROOT / "scripts/compat.py"))


def check_app(report):
    assert report["package"] == "dev.apksim.composeapp" and report["targetSdk"] == 36
    assert report["dexFiles"] and report["hostAbi"] in report["abis"]
    findings = {f["check"]: f for f in report["findings"]}
    for key in ("camera", "biometrics", "ble"):
        assert findings[key]["status"] == "partial", key
    assert "--permissions grant" in findings["permissions"]["message"]
    libs = {lib["name"]: lib for lib in report["libraries"]}
    for name in ("libloaderfixture.so", "libbitmapfixture.so"):
        lib = libs[name]
        assert lib["aligned16k"] and not lib["sharedCodeData16k"], lib
        assert not lib["missingImports"] and not lib["missingDependencies"], lib
    assert not libs["libonloadparent.so"]["missingDependencies"], libs
    assert not libs["libsonameuser.so"]["missingDependencies"], libs
    assert not libs["libsonameuser2.so"]["missingDependencies"], libs
    for key in ("webview", "camera-legacy", "play-services"):
        if key in findings:
            assert findings[key]["status"] == "partial", findings[key]
    # RELRO may share a code page. Ordinary writable data may not.
    for name, conflict in (("4k", False), ("norelro", True)):
        lib = libs["libpagefixture" + name + ".so"]
        assert not lib["aligned16k"] and lib["sharedCodeData16k"] == conflict, lib
    pages = findings["pages"]
    if report["hostOS"] == "darwin":
        assert pages["status"] == "likely blocker" and "--move-shared-data" in pages["message"], pages
    else:
        assert pages["status"] == "supported" and "--move-shared-data" not in pages["message"], pages


def check_dex():
    # Type IDs, one method ID and its prototype. A WebView string alone must not count.
    strings = ["Landroid/graphics/Movie;", "I", "Lorg/chromium/net/CronetEngine;",
               "Lio/ktor/client/engine/cio/CIO;", "Landroidx/sqlite/driver/bundled/BundledSQLiteDriver;",
               "Lcom/google/android/gms/common/GoogleApiAvailability;", "Landroid/webkit/WebView;", "duration"]
    d = bytearray(188)
    d[:8] = b"dex\n039\0"
    struct.pack_into("<10I", d, 56, 8, 112, 6, 144, 1, 168, 0, 0, 1, 180)
    for i, s in enumerate(strings):
        struct.pack_into("<I", d, 112+4*i, len(d))
        d.extend(bytes([len(s)]) + s.encode() + b"\0")
    struct.pack_into("<6I", d, 144, *range(6))
    struct.pack_into("<IIIHHI", d, 168, 1, 1, 0, 0, 0, 7)
    for result in (1, 0):
        struct.pack_into("<I", d, 172, result)
        surfaces, defaults = set(), set()
        compat["dex_refs"](d, compat["framework_stubs"](), surfaces, defaults)
        assert surfaces == {"play-services", "cronet", "ktor-cio", "bundled-sqlite"}, surfaces
        assert defaults == ({"android.graphics.Movie.duration()I"} if result else set()), defaults


def synthetic_dex(classes):
    """A minimal DEX with type IDs and class_defs for [(class descriptor, superclass or None)]."""
    strings = []

    def sid(s):
        if s not in strings:
            strings.append(s)
        return strings.index(s)

    for cls, sup in classes:
        sid(cls)
        if sup:
            sid(sup)
    n = len(strings)
    sid_off, tid_off = 112, 112 + 4 * n
    cd_off = tid_off + 4 * n
    data_off = cd_off + 32 * len(classes)
    data, offsets = bytearray(), []
    for s in strings:
        offsets.append(data_off + len(data))
        b = s.encode()
        data += bytes([len(s)]) + b + b"\0"
    d = bytearray(data_off)
    d[:8] = b"dex\n039\0"
    struct.pack_into("<I", d, 32, data_off + len(data))
    struct.pack_into("<II", d, 36, 112, 0x12345678)
    struct.pack_into("<10I", d, 56, n, sid_off, n, tid_off, 0, 0, 0, 0, 0, 0)
    struct.pack_into("<4I", d, 96, len(classes), cd_off, len(data), data_off)
    struct.pack_into("<%dI" % n, d, sid_off, *offsets)
    struct.pack_into("<%dI" % n, d, tid_off, *range(n))
    for i, (cls, sup) in enumerate(classes):
        super_idx = sid(sup) if sup else 0xffffffff
        struct.pack_into("<8I", d, cd_off + i * 32, sid(cls), 1, super_idx, 0, 0xffffffff, 0, 0, 0)
    return bytes(d) + bytes(data)


def axml_manifest(activities, application_enabled=True, aliases=(), queries_launcher=False):
    """A tiny binary manifest for com.example with activities [(name, enabled, launcher)],
    aliases [(name, target, enabled, launcher)], and optionally a <queries><intent> MAIN/LAUNCHER after the app."""
    strings = ["manifest", "package", "application", "enabled", "activity", "name",
               "intent-filter", "action", "category", "android",
               "http://schemas.android.com/apk/res/android", "com.example",
               "android.intent.action.MAIN", "android.intent.category.LAUNCHER",
               "activity-alias", "targetActivity", "queries", "intent"]
    for name, _, _ in activities:
        if name not in strings:
            strings.append(name)
    for name, target, _, _ in aliases:
        for s in (name, target):
            if s not in strings:
                strings.append(s)

    def start(name, attrs):
        body = b"".join(struct.pack("<iiiHBBi", ns, an, raw, 8, 0, vtype, data)
                        for ns, an, raw, vtype, data in attrs)
        return (struct.pack("<HHIII", 0x0102, 16, 36 + len(body), 0, 0xffffffff)
                + struct.pack("<iiHHHHHH", -1, strings.index(name), 20, 20, len(attrs), 0, 0, 0) + body)

    def end(name):
        return struct.pack("<HHIIIii", 0x0103, 16, 24, 0, 0, -1, strings.index(name))

    def launcher_filter():
        return (start("intent-filter", [])
                + start("action", [(9, 5, 12, 0x03, 12)]) + end("action")
                + start("category", [(9, 5, 13, 0x03, 13)]) + end("category")
                + end("intent-filter"))

    body = start("manifest", [(-1, 1, 11, 0x03, 11)])
    body += start("application", [] if application_enabled else [(-1, 3, -1, 0x12, 0)])
    for name, enabled, launcher in activities:
        ni = strings.index(name)
        attrs = [(9, 5, ni, 0x03, ni)]
        if not enabled:
            attrs.append((-1, 3, -1, 0x12, 0))
        body += start("activity", attrs)
        if launcher:
            body += launcher_filter()
        body += end("activity")
    for name, target, enabled, launcher in aliases:
        ni, ti = strings.index(name), strings.index(target)
        attrs = [(9, 5, ni, 0x03, ni), (9, 15, ti, 0x03, ti)]
        if not enabled:
            attrs.append((-1, 3, -1, 0x12, 0))
        body += start("activity-alias", attrs)
        if launcher:
            body += launcher_filter()
        body += end("activity-alias")
    body += end("application")
    if queries_launcher:
        body += start("queries", [])
        body += start("intent", [])
        body += start("action", [(9, 5, 12, 0x03, 12)]) + end("action")
        body += start("category", [(9, 5, 13, 0x03, 13)]) + end("category")
        body += end("intent") + end("queries")
    body += end("manifest")

    data, offsets = bytearray(), []
    for s in strings:
        offsets.append(len(data))
        b = s.encode()
        assert len(s) < 128 and len(b) < 128
        data += bytes([len(s), len(b)]) + b + b"\0"
    while len(data) % 4:
        data.append(0)
    strings_off = 28 + 4 * len(strings)
    pool = (struct.pack("<HHIIIIII", 0x0001, 28, strings_off + len(data), len(strings), 0, 0x100, strings_off, 0)
            + struct.pack("<%dI" % len(strings), *offsets) + bytes(data))
    resids = [0] * len(strings)
    resids[3], resids[5] = 0x0101000e, 0x01010003
    resids[15] = 0x01010202  # android:targetActivity
    resmap = struct.pack("<HHI", 0x0180, 8, 8 + 4 * len(resids)) + struct.pack("<%dI" % len(resids), *resids)
    return struct.pack("<HHI", 0x0003, 8, 8 + len(pool) + len(resmap) + len(body)) + pool + resmap + body


def check_native_activity():
    dex = synthetic_dex([
        ("Lcom/example/Main;", "Lcom/example/Base;"),
        ("Lcom/example/Base;", "Landroid/app/NativeActivity;"),
        ("Lcom/example/Other;", "Ljava/lang/Object;"),
    ])
    parents = compat["dex_superclasses"]([dex])
    assert parents == {
        "Lcom/example/Main;": "Lcom/example/Base;",
        "Lcom/example/Base;": "Landroid/app/NativeActivity;",
        "Lcom/example/Other;": "Ljava/lang/Object;",
    }, parents
    assert compat["is_native_activity"]("Lcom/example/Main;", parents)
    assert compat["is_native_activity"]("Landroid/app/NativeActivity;", {})
    assert not compat["is_native_activity"]("Lcom/example/Other;", parents)
    assert compat["dex_superclasses"]([synthetic_dex([("Lcom/example/Root;", None)])]) == {
        "Lcom/example/Root;": None}
    cycle = synthetic_dex([("Lcom/example/A;", "Lcom/example/B;"), ("Lcom/example/B;", "Lcom/example/A;")])
    assert not compat["is_native_activity"]("Lcom/example/A;", compat["dex_superclasses"]([cycle]))
    def events(*args, **kwargs):
        return list(compat["audit"].parse_axml(axml_manifest(*args, **kwargs), ends=True))

    assert compat["native_activities"](events([("android.app.NativeActivity", True, True)]), {}, "com.example") == [
        ("android.app.NativeActivity", True)]
    assert compat["native_activities"](events([(".Main", True, True)]), parents, "com.example") == [(".Main", True)]
    assert not compat["native_activities"](events([("android.app.NativeActivity", True, True)],
                                                  application_enabled=False), {}, "com.example")
    assert not compat["native_activities"]([
        ("activity-alias", {"name": "android.app.NativeActivity"}),
    ], {}, "com.example")
    assert compat["native_activities"](events(
        [("android.app.NativeActivity", True, False)],
        aliases=[(".Alias", "android.app.NativeActivity", True, True)]), {}, "com.example") == [
        ("android.app.NativeActivity", False), (".Alias", True)]
    assert not compat["native_activities"](events(
        [], aliases=[(".Alias", "android.app.NativeActivity", False, True)]), {}, "com.example")
    assert compat["native_activities"](events(
        [("android.app.NativeActivity", True, False)], queries_launcher=True), {}, "com.example") == [
        ("android.app.NativeActivity", False)]
    boundary_tags = [
        ("activity", {"name": "android.app.NativeActivity"}),
        ("meta-data", {"name": "x"}), ("meta-data", None), ("activity", None),
        ("action", {"name": "android.intent.action.MAIN"}),
        ("category", {"name": "android.intent.category.LAUNCHER"}),
    ]
    assert compat["native_activities"](boundary_tags, {}, "com.example") == [("android.app.NativeActivity", False)]
    assert compat["native_activities"]([
        ("activity", {"name": "android.app.NativeActivity", "enabled": ("@ref", 0x7F010001)}),
    ], {}, "com.example") == [("android.app.NativeActivity", False)]

    parsed = list(compat["audit"].parse_axml(axml_manifest(
        [(".Main", True, True)],
        aliases=[(".Alias", "android.app.NativeActivity", True, True)], queries_launcher=True)))
    assert ("activity", {"name": ".Main"}) in parsed, parsed
    assert ("activity-alias", {"name": ".Alias", "targetActivity": "android.app.NativeActivity"}) in parsed, parsed
    assert ("action", {"name": "android.intent.action.MAIN"}) in parsed, parsed
    with tempfile.TemporaryDirectory() as tmp:
        apk = Path(tmp) / "nativeactivity.apk"
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("AndroidManifest.xml", axml_manifest([("android.app.NativeActivity", True, True)]))
        report = compat["scan"](apk)
        found = [f for f in report["findings"] if f["check"] == "native-activity"]
        assert len(found) == 1 and found[0]["status"] == "likely blocker", found
        # The first class definition in Android's numeric DEX order wins, not the first in ZIP order.
        native_main = synthetic_dex([("Lcom/example/Main;", "Landroid/app/NativeActivity;")])
        object_main = synthetic_dex([("Lcom/example/Main;", "Ljava/lang/Object;")])
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("classes2.dex", object_main)
            z.writestr("classes.dex", native_main)
            z.writestr("AndroidManifest.xml", axml_manifest([(".Main", True, True)]))
        report = compat["scan"](apk)
        found = [f for f in report["findings"] if f["check"] == "native-activity"]
        assert len(found) == 1 and found[0]["status"] == "likely blocker", found
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("AndroidManifest.xml", axml_manifest([(".Main", True, True)]))
            z.writestr("classes.dex", object_main)
            z.writestr("classes2.dex", native_main)
        report = compat["scan"](apk)
        assert not [f for f in report["findings"] if f["check"] == "native-activity"], report["findings"]
        # A launcher alias targeting NativeActivity starts it, even when the target activity has no launcher filter
        # or is disabled.
        for target_enabled in (True, False):
            with zipfile.ZipFile(apk, "w") as z:
                z.writestr("AndroidManifest.xml", axml_manifest(
                    [("android.app.NativeActivity", target_enabled, False)],
                    aliases=[(".Alias", "android.app.NativeActivity", True, True)]))
            report = compat["scan"](apk)
            found = [f for f in report["findings"] if f["check"] == "native-activity"]
            assert len(found) == 1 and found[0]["status"] == "likely blocker", found
        # A subclass declared with a relative name, whose superclass chain spans two DEX files.
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("AndroidManifest.xml", axml_manifest([(".Main", True, True)]))
            z.writestr("classes.dex", synthetic_dex([("Lcom/example/Main;", "Lcom/example/Base;")]))
            z.writestr("classes2.dex", synthetic_dex([("Lcom/example/Base;", "Landroid/app/NativeActivity;")]))
        report = compat["scan"](apk)
        found = [f for f in report["findings"] if f["check"] == "native-activity"]
        assert len(found) == 1 and found[0]["status"] == "likely blocker", found
        # A non-launcher NativeActivity is partial; a disabled one is ignored.
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("AndroidManifest.xml", axml_manifest([("android.app.NativeActivity", True, False)]))
        report = compat["scan"](apk)
        found = [f for f in report["findings"] if f["check"] == "native-activity"]
        assert len(found) == 1 and found[0]["status"] == "partial", found
        # <queries><intent> after the application does not make a non-launcher NativeActivity a launcher.
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("AndroidManifest.xml", axml_manifest(
                [("android.app.NativeActivity", True, False)], queries_launcher=True))
        report = compat["scan"](apk)
        found = [f for f in report["findings"] if f["check"] == "native-activity"]
        assert len(found) == 1 and found[0]["status"] == "partial", found
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("AndroidManifest.xml", axml_manifest([("android.app.NativeActivity", False, True)]))
        report = compat["scan"](apk)
        assert not [f for f in report["findings"] if f["check"] == "native-activity"], report["findings"]


def check_imports():
    symbols = {"eglInitialize", "glBindBuffer", "slCreateEngine", "SL_IID_PLAY", "__unknown_bionic"}
    libs = {"client": ([], symbols | {"optional", "provided", "shim", "glGetString"}, [], {"optional"}),
            "other": ([], [], ["provided"], set())}
    assert compat["so"].missing(libs, {"shim", "glGetString"}) == {"client": sorted(symbols)}
    # What the host exports is no answer: only the shim's names and the census's host-same ones are.
    mac, linux = compat["so"].answered(True), compat["so"].answered(False)
    assert {"malloc", "strtold", "sqrt"} <= mac & linux and "sqrtl" in linux - mac, (len(mac), len(linux))
    assert not {"setitimer", "JVM_Halt"} & (mac | linux)
    # The Mac's native EGL and windows (native/nativegl.c); Linux has neither.
    assert {"ANativeWindow_fromSurface", "eglInitialize", "glBindBuffer"} <= mac - linux


def check_inputs(apk, tmp, launcher):
    def run(*args):
        return subprocess.run([launcher, "compat", *args], capture_output=True, text=True, cwd=tmp)

    bundle = ROOT / "testapks/split-fixture/split-fixture.apks"
    for multiple in (bundle, tmp):
        result = run(multiple)
        assert result.returncode == 2 and "compat scans one APK" in result.stderr, result
    with zipfile.ZipFile(bundle) as archive:
        split = archive.read("splits/feature-master.apk")
    path = tmp / "test split.apk"
    path.write_bytes(split)
    result = run(path)
    assert result.returncode == 0 and "complete .apks" in result.stdout, result
    with zipfile.ZipFile(io.BytesIO(split)) as z:
        manifest = z.read("AndroidManifest.xml")
    abi = compat["ABI"]
    with zipfile.ZipFile(apk) as z:
        data = z.read(f"lib/{abi}/libbitmapfixture.so")
        parent = z.read(f"lib/{abi}/libonloadparent.so")
        child = z.read(f"lib/{abi}/libonloadchild.so")
        soname_user = z.read(f"lib/{abi}/libsonameuser.so")
        soname_dep = z.read(f"lib/{abi}/libsonamedep.so")
    # The dependency is packaged, but only for a different ABI.
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("AndroidManifest.xml", manifest)
        z.writestr(f"lib/{abi}/libonloadparent.so", parent)
        z.writestr("lib/armeabi-v7a/libonloadchild.so", child)
    result = run("--json", path)
    assert result.returncode == 0, result
    report = json.loads(result.stdout)
    assert report["libraries"][0]["missingDependencies"] == ["libonloadchild.so"], report
    assert any(f["check"] == "dependencies" and f["status"] == "likely blocker" for f in report["findings"]), report
    # Versioned DT_NEEDED satisfied by DT_SONAME of a packaged .so for the matching ABI, but not another ABI.
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("AndroidManifest.xml", manifest)
        z.writestr(f"lib/{abi}/libsonameuser.so", soname_user)
        z.writestr(f"lib/{abi}/libsonamedep.so", soname_dep)
    result = run("--json", path)
    assert result.returncode == 0, result
    report = json.loads(result.stdout)
    assert not [lib for lib in report["libraries"] if lib["missingDependencies"]], report
    assert not [f for f in report["findings"] if f["check"] == "dependencies"], report
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("AndroidManifest.xml", manifest)
        z.writestr(f"lib/{abi}/libsonameuser.so", soname_user)
        z.writestr("lib/armeabi-v7a/libsonamedep.so", soname_dep)
    result = run("--json", path)
    assert result.returncode == 0, result
    report = json.loads(result.stdout)
    assert report["libraries"][0]["missingDependencies"] == ["libsonamedep.so.1"], report
    assert any(f["check"] == "dependencies" and f["status"] == "likely blocker" for f in report["findings"]), report
    # Change one known shim import in a copy of the fixture to a name the loader cannot supply.
    old = b"AndroidBitmap_getInfo"
    new = b"AndroidBitmap_unknown"
    assert len(old) == len(new) and old in data
    for target in (abi, "armeabi-v7a"):
        with zipfile.ZipFile(path, "w") as z:
            z.writestr("AndroidManifest.xml", manifest)
            z.writestr(f"lib/{target}/libfixture.so", data.replace(old, new))
        result = run("--json", path)
        assert result.returncode == 0, result
        report = json.loads(result.stdout)
        if target == abi:
            assert report["libraries"][0]["missingImports"] == [new.decode()], report
            assert not report["libraries"][0]["missingDependencies"], report
            assert any(f["check"] == "imports" and f["status"] == "partial" for f in report["findings"]), report
        else:
            assert not report["libraries"] and any(f["check"] == "abi" and f["status"] == "likely blocker"
                                                   for f in report["findings"]), report
    # minSdk 37 is supported on Android 17 (API 37); minSdk 38 is a likely blocker.
    with zipfile.ZipFile(apk) as z:
        app_manifest = z.read("AndroidManifest.xml")
    min26 = struct.pack("<HBBi", 8, 0, 0x10, 26)
    pos = app_manifest.find(min26)
    assert pos >= 0 and app_manifest.find(min26, pos + 1) < 0, "expected unique minSdk=26 in test app manifest"
    for sdk, blocked in ((37, False), (38, True)):
        patched = app_manifest[:pos] + struct.pack("<HBBi", 8, 0, 0x10, sdk) + app_manifest[pos + len(min26):]
        with zipfile.ZipFile(path, "w") as z:
            z.writestr("AndroidManifest.xml", patched)
        result = run("--json", path)
        assert result.returncode == 0, result
        report = json.loads(result.stdout)
        assert report["minSdk"] == sdk, report
        sdk_findings = [f for f in report["findings"] if f["check"] == "sdk"]
        if blocked:
            assert len(sdk_findings) == 1 and sdk_findings[0]["status"] == "likely blocker" and "apksim runs API 37" in sdk_findings[0]["message"], sdk_findings
        else:
            assert not sdk_findings, sdk_findings
    path.write_bytes(b"not a zip")
    result = run("--json", path)
    assert result.returncode == 2 and not result.stdout and "Traceback" not in result.stderr, result


if __name__ == "__main__":
    apk = Path(sys.argv[1]).resolve()
    check_app(json.loads(Path(sys.argv[2]).read_text()) if len(sys.argv) > 2 else compat["scan"](apk))
    check_dex()
    check_native_activity()
    check_imports()
    with tempfile.TemporaryDirectory() as tmp:
        check_inputs(apk, Path(tmp), Path(sys.argv[3]).absolute() if len(sys.argv) > 3 else ROOT / "apksim")
    print("compat-check: ok")
