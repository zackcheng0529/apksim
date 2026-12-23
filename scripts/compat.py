#!/usr/bin/env python3
"""Check one APK against this host without starting apksim or executing app code."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import re
import struct
import sys
import zipfile
import zlib

HERE = Path(__file__).resolve().parent
ABI = "x86_64" if os.uname().machine in ("amd64", "x86_64") else "arm64-v8a"
PAGE = 16384
LEVELS = ("supported", "partial", "likely blocker")


def sibling(name):
    spec = importlib.util.spec_from_file_location(name, HERE / (name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


audit = sibling("subsystem-audit")
so = sibling("so-imports")


def framework_stubs():
    stubs = {}
    for line in (HERE / "compat-stubs.tsv").read_text().splitlines():
        cls, signature = line.split("\t")
        owner = "L" + cls.replace(".", "/") + ";"
        stubs.setdefault(owner, set()).add(signature)
    return stubs


def dex_header(d):
    """Validate a DEX header's tables and return them with its string reader."""
    if d[:4] != b"dex\n" or len(d) < 112 or d[7] or not d[4:7].isdigit():
        raise ValueError("invalid DEX header")
    ns, strings, nt, types, np, protos, _, _, nm, methods = struct.unpack_from("<10I", d, 56)
    for count, offset, stride in ((ns, strings, 4), (nt, types, 4), (np, protos, 12), (nm, methods, 8)):
        if offset + count * stride > len(d):
            raise ValueError("truncated DEX table")

    def string(i):
        if i >= ns:
            raise ValueError("bad DEX string index")
        p, = struct.unpack_from("<I", d, strings + i*4)
        for _ in range(5):
            p += 1
            if d[p-1] < 128:
                return audit.mutf8(d[p:d.index(b"\0", p)])
        raise ValueError("bad DEX string length")

    return ns, strings, nt, types, np, protos, nm, methods, string


def dex_refs(d, stubs, surfaces, defaults):
    """Only the type and method ID tables. Decode prototypes just for potential census hits."""
    ns, strings, nt, types, np, protos, nm, methods, string = dex_header(d)
    names = [string(i) for i, in struct.iter_unpack("<I", d[types:types+nt*4])]
    owners = {}
    for i, name in enumerate(names):
        if name in stubs:
            owners[i] = stubs[name]
        t = name.lstrip("[")
        if not t.startswith(("Landroid/hardware/", "Landroid/bluetooth/", "Landroid/webkit/", "Landroidx/webkit/",
                             "Landroidx/biometric/", "Landroidx/core/hardware/fingerprint/", "Landroidx/camera/",
                             "Landroidx/sqlite/driver/bundled/", "Lcom/google/android/gms/", "Lorg/chromium/net/",
                             "Lio/ktor/client/engine/cio/")):
            continue
        if t.startswith("Lorg/chromium/net/"):
            surfaces.add("cronet")
        elif t.startswith("Lio/ktor/client/engine/cio/"):
            surfaces.add("ktor-cio")
        elif t.startswith("Landroidx/sqlite/driver/bundled/"):
            surfaces.add("bundled-sqlite")
        else:
            for key in RULES.keys() - surfaces:
                if any(kind == "t" and rx.search(t[:-1]) for kind, rx in RULES[key]):
                    surfaces.add(key)

    for owner, proto, idx in struct.iter_unpack("<HHI", d[methods:methods+nm*8]):
        if owner >= nt or proto >= np or idx >= ns:
            raise ValueError("bad DEX method index")
        if owner not in owners:
            continue
        _, result, params = struct.unpack_from("<III", d, protos + proto*12)
        args = ""
        if params:
            count, = struct.unpack_from("<I", d, params)
            if params + 4 + count*2 > len(d):
                raise ValueError("truncated DEX parameter list")
            args = "".join(names[i] for i, in struct.iter_unpack("<H", d[params+4:params+4+count*2]))
        signature = string(idx) + "(" + args + ")" + names[result]
        if signature in owners[owner]:
            defaults.add(names[owner][1:-1].replace("/", ".") + "." + signature)


RULES = {k: audit.RULES_C[k] for k in ("play-services", "webview", "camera", "camera-legacy", "ble", "biometrics")}
NOTES = {
    "cronet": "Native Cronet traffic bypasses network recording and replay.",
    "ktor-cio": "Ktor CIO uses NIO sockets outside the network tap.",
    "bundled-sqlite": "Bundled SQLite bypasses the recorder's framework SQL hooks.",
}


def declared(manifest):
    """What the manifest declares and apksim ignores, as KnownGaps.java words it on the launch's line."""
    pkg = own = None
    shared = False
    counts = {"component": 0, "content provider": 0, "isolatedProcess service": 0}
    names = {"component": [], "content provider": []}

    def text(value):  # a reference as Axml.java prints one
        return f"@0x{value[1]:x}" if isinstance(value, tuple) else str(value or "")

    def full(process):
        return (pkg + process if process.startswith(":") else process)

    def some(l):
        short = [re.sub(r"[^\x21-\x7e]", "?", n) for n in l[:3]]
        return ", ".join(n[:60] + "..." if len(n) > 60 else n for n in short) + (f" and {len(l)-3} more" if len(l) > 3 else "")

    for tag, a in audit.parse_axml(manifest):
        if tag == "manifest" and pkg is None:
            own = pkg = str(a.get("package") or "")
            cap = a.get("sharedUserMaxSdkVersion")
            shared = bool(a.get("sharedUserId")) and (not isinstance(cap, int) or cap >= 37)
        elif tag == "application" and a.get("process"):
            own = full(text(a["process"]))
        elif tag in ("activity", "service", "receiver", "provider") and a.get("enabled") is not False:
            if tag == "service" and a.get("isolatedProcess") is True:
                counts["isolatedProcess service"] += 1
                continue
            process = text(a.get("process"))
            if process and full(process) != own:
                kind = "content provider" if tag == "provider" else "component"
                counts[kind] += 1
                if process not in names[kind]:
                    names[kind].append(process)

    def said(kind, one, many, rest):
        n = counts[kind]
        where = f" with android:process ({some(names[kind])})" if kind in names else ""
        return [f"{n} {kind}{'' if n == 1 else 's'}{where} {one if n == 1 else many} {rest}"] if n else []

    return ", ".join(said("component", "runs", "run", "in the app's one process")
                     + said("content provider", "is", "are", "not created")
                     + said("isolatedProcess service", "runs", "run", "in the app's one process, not isolated")
                     + (["sharedUserId is ignored"] if shared else []))


def layout(d, abi):
    """Mirror elfloader.c code_page_conflict. RELRO data becomes read-only after relocation."""
    if d[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<H", d, 18)[0] != (183 if abi == "arm64-v8a" else 62):
        raise ValueError("ELF header does not match ABI")
    offset, = struct.unpack_from("<Q", d, 32)
    size, count = struct.unpack_from("<HH", d, 54)
    if size != 56 or offset + size*count > len(d):
        raise ValueError("bad program headers")
    loads = []
    lo = hi = 0
    aligned = True
    for i in range(count):
        tag, flags, off, addr, _, length, mem, align = struct.unpack_from("<II6Q", d, offset+i*size)
        if tag == 0x6474e552:
            lo, hi = addr, addr + mem
        if tag == 1:
            if off + length > len(d) or length > mem:
                raise ValueError("bad load segment")
            aligned &= align >= PAGE and (off - addr) % PAGE == 0
            loads.append((flags, addr, addr + mem))
    if not loads:
        raise ValueError("no load segments")
    for flags, start, end in loads:
        if flags & 1:
            for f, left, right in loads:
                if f & 2:
                    a, b = max(left, start // PAGE * PAGE), min(right, (end+PAGE-1) // PAGE * PAGE)
                    if a < b and (a < lo or b > hi):
                        return aligned, True
    return aligned, False


def native(z, entries, abi, add):
    selected = [e for e in entries if e.filename.split("/")[1] == abi]
    if not selected:
        if entries:
            add(2, "abi", f"No {abi} libraries. Use a universal APK or include the matching ABI split.")
        else:
            add(0, "abi", "No packaged native libraries.")
        return []
    add(0, "abi", f"{len(selected)} libraries for {abi}.")
    packed = HERE / "compat-loader.json"
    tables = json.loads(packed.read_text()) if packed.exists() else so.loader_tables(sys.platform == "darwin")
    available = set(tables["system"]) | {e.filename.split("/")[-1] for e in selected}
    libs, rows = {}, []
    for entry in selected:
        name = entry.filename.split("/")[-1]
        row = {"name": name}
        rows.append(row)
        try:
            d = z.read(entry)
            row["aligned16k"], row["sharedCodeData16k"] = layout(d, abi)
            libs[name] = so.parse(d)
            sn = so.soname(d)
            if sn:
                available.add(sn)
        except (ValueError, IndexError, KeyError, TypeError, struct.error) as exc:
            row["error"] = str(exc)
            add(2, "elf", f"{name}: unreadable ELF ({exc})")
            continue
        if name == "libflutter.so" and "libEGL.so" in libs[name][0]:
            if "eglInitialize" in tables["symbols"][abi]:
                add(1, "flutter", "Flutter's engine draws with native EGL, which needs a GLES library: ANGLE, from the Android SDK's emulator or APKSIM_GLES_DIR.")
            else:
                add(2, "flutter", "The loader refuses Flutter's native EGL renderer here.")
    missing = so.missing(libs, set(tables["symbols"][abi]))
    for row in rows:
        if "error" in row:
            continue
        name = row["name"]
        row["missingDependencies"] = deps = sorted(set(libs[name][0]) - available)
        if deps:
            add(2, "dependencies", f"{name} cannot load without {', '.join(deps)} for {abi}. Check the ABI split.")
        row["missingImports"] = symbols = missing.get(name, [])
        if symbols:
            add(1, "imports", f"{name}: calls to {len(symbols)} unresolved imports may fail, including {', '.join(symbols[:4])}.")
    conflicts = [row["name"] for row in rows if row.get("sharedCodeData16k")]
    if sys.platform != "darwin" and any(row.get("aligned16k") is False or row.get("sharedCodeData16k") for row in rows):
        add(0, "pages", "The Mac 16 KB code/data restriction does not apply on Linux.")
    elif conflicts:
        add(2, "pages", f"{', '.join(conflicts)}: code and writable data share a 16 KB page. "
            "Rebuild for 16 KB. The experimental --move-shared-data option may help.")
    elif any(row.get("aligned16k") is False for row in rows):
        add(1, "pages", "Under 16 KB alignment, but no writable data shares a 16 KB code page.")
    elif all("error" not in row for row in rows):
        add(0, "pages", "All load segments are 16 KB aligned.")
    if not missing and len(libs) == len(rows):
        add(0, "imports", "No unresolved strong imports found.")
    return rows


NATIVE_ACTIVITY = "Landroid/app/NativeActivity;"
NO_INDEX = 0xFFFFFFFF


def dex_superclasses(files):
    """{class descriptor: superclass descriptor or None} from each DEX file's class_defs."""
    parents = {}
    for d in files:
        _, _, nt, types, _, _, _, _, string = dex_header(d)
        count, offset = struct.unpack_from("<2I", d, 96)
        if offset + count * 32 > len(d):
            raise ValueError("truncated DEX table")
        names = [string(i) for i, in struct.iter_unpack("<I", d[types:types+nt*4])]
        for i in range(count):
            class_idx, _, super_idx = struct.unpack_from("<3I", d, offset + i * 32)
            if class_idx >= nt or (super_idx != NO_INDEX and super_idx >= nt):
                raise ValueError("bad DEX class index")
            parents.setdefault(names[class_idx], None if super_idx == NO_INDEX else names[super_idx])
    return parents


def activity_descriptor(name, package):
    """The DEX descriptor of a manifest android:name, relative names resolved against the package."""
    if not isinstance(name, str) or not name:
        return None
    if name.startswith("."):
        name = package + name
    elif "." not in name:
        name = package + "." + name
    return "L" + name.replace(".", "/") + ";"


def is_native_activity(descriptor, superclasses):
    """Whether a class is NativeActivity or inherits from it, through the DEX class_defs."""
    seen = set()
    while descriptor and descriptor not in seen:
        if descriptor == NATIVE_ACTIVITY:
            return True
        seen.add(descriptor)
        descriptor = superclasses.get(descriptor)
    return False


def launcher_components(events):
    """{start index: has MAIN/LAUNCHER filter} for <activity>/<activity-alias> events from parse_axml(ends=True)."""
    flags = {}
    stack = []  # [tag, intent MAIN, intent LAUNCHER, component start index or None]
    for i, (tag, attrs) in enumerate(events):
        if attrs is None:  # an end tag: its component's subtree is over, which a following tag cannot join
            if not stack:
                continue
            name, main, launcher, component = stack.pop()
            if name == "intent-filter" and main and launcher:
                for parent in reversed(stack):
                    if parent[0] in ("activity", "activity-alias"):
                        flags[parent[3]] = True
                        break
            elif name in ("activity", "activity-alias"):
                flags.setdefault(component, False)
            continue
        stack.append([tag, False, False, i if tag in ("activity", "activity-alias") else None])
        if tag == "action" and attrs.get("name") == "android.intent.action.MAIN":
            for parent in reversed(stack):
                if parent[0] == "intent-filter":
                    parent[1] = True
                    break
        elif tag == "category" and attrs.get("name") == "android.intent.category.LAUNCHER":
            for parent in reversed(stack):
                if parent[0] == "intent-filter":
                    parent[2] = True
                    break
    return flags


def native_activities(tags, superclasses, package):
    """Enabled <activity> and <activity-alias> entries targeting NativeActivity, as (name, is_launcher)."""
    flags = launcher_components(tags)
    found = []
    application_enabled = True
    for i, (tag, attrs) in enumerate(tags):
        if attrs is None:
            continue
        if tag == "application" and attrs.get("enabled") is False:
            application_enabled = False
            continue
        # A resource-valued android:enabled is not resolved and counts as enabled (only literal false disables).
        if not application_enabled or attrs.get("enabled") is False:
            continue
        name = attrs.get("name")
        target = attrs.get("targetActivity") if tag == "activity-alias" else name
        if tag in ("activity", "activity-alias") and is_native_activity(activity_descriptor(target, package), superclasses):
            found.append((name, flags.get(i, False)))
    return found


def scan(path, abi=ABI):
    findings = []

    def add(level, key, message):
        findings.append(dict(status=LEVELS[level], check=key, message=message))

    if Path(path).is_dir():
        raise ValueError("compat scans one APK, not a folder of splits")
    with zipfile.ZipFile(path) as z:
        files = z.infolist()
        if len(files) != len(set(z.namelist())):
            raise ValueError("duplicate ZIP entries")
        if "AndroidManifest.xml" not in z.namelist():
            raise ValueError("compat scans one APK with AndroidManifest.xml, not a split archive")
        manifest = z.read("AndroidManifest.xml")
        info = audit.manifest_info(manifest)
        if not isinstance(info["package"], str) or not info["package"]:
            raise ValueError("missing manifest package")
        tags = list(audit.parse_axml(manifest, ends=True))
        # Android's DEX order is classes.dex, classes2.dex, ...; a class's first definition wins across them.
        dex = sorted((e for e in files if re.fullmatch(r"classes[0-9]*\.dex", e.filename)),
                     key=lambda e: int(e.filename[len("classes"):-len(".dex")] or "1"))
        dex_data = [z.read(e) for e in dex]
        for tag, attrs in tags:
            if attrs is None:
                continue
            if ((tag == "manifest" and attrs.get("split")) or tag == "uses-split" or
                    (tag in ("manifest", "application") and (attrs.get("isSplitRequired") or attrs.get("requiredSplitTypes"))) or
                    (tag == "meta-data" and attrs.get("name") == "com.android.vending.splits.required" and attrs.get("value"))):
                add(2, "splits", "Split package. Launch the complete .apks archive or folder of APKs.")
                break
        activities = native_activities(tags, dex_superclasses(dex_data), info["package"])
        if activities:
            add(
                2 if any(launcher for _, launcher in activities) else 1,
                "native-activity",
                "An activity that is, or extends, android.app.NativeActivity cannot start: "
                "loadNativeCode/getDlError are unshadowed, so its native library cannot load.",
            )
        ignored = declared(manifest)
        if ignored:
            add(1, "manifest", f"apksim ignores what the manifest declares: {ignored}.")
        minimum = info["minSdk"]
        if isinstance(minimum, int) and minimum > 37:
            add(2, "sdk", f"Requires API {minimum}. apksim runs API 37.")
        surfaces, defaults = set(), set()
        stubs = framework_stubs()
        for d in dex_data:
            dex_refs(d, stubs, surfaces, defaults)
        if dex:
            add(0, "dex", f"Read type and method tables in {len(dex)} DEX files.")
        else:
            add(1, "dex", "No classes*.dex. Check whether this is a resource or ABI split.")
        for key, rules in RULES.items():
            for kind, rx in rules:
                if ((kind == "p" and any(rx.search(p) for p in info["permissions"])) or
                        (kind == "u" and any(rx.search(f) for f, _ in info["features"]))):
                    surfaces.add(key)
        libraries = [e for e in files if re.fullmatch(r"lib/[^/]+/[^/]+\.so", e.filename)]
        abis = sorted({e.filename.split("/")[1] for e in libraries})
        rows = native(z, libraries, abi, add)
        if any("libsqliteJni.so" == row["name"] for row in rows):
            surfaces.add("bundled-sqlite")
        if any(row["name"].startswith("libcronet") for row in rows):
            surfaces.add("cronet")
        for key in sorted(surfaces):
            if key in NOTES:
                add(1, key, NOTES[key])
            else:
                # Type IDs include unused library code and helper classes. They cannot establish
                # that a screen needs a missing service.
                _, options, note = audit.STATUS[key]
                add(1, key, note + (f" ({options})" if options else ""))
        if surfaces & {"ble", "biometrics", "camera"}:
            add(1, "permissions", "Use --permissions grant to start with runtime permissions granted.")
        if defaults:
            add(1, "framework", f"{len(defaults)} framework native references return defaults, including {sorted(defaults)[0]}.")
        findings.sort(key=lambda f: (-LEVELS.index(f["status"]), f["check"]))
        return dict(package=info["package"], minSdk=minimum, targetSdk=info["targetSdk"], dexFiles=len(dex),
                    hostOS=sys.platform, hostAbi=abi, abis=abis, libraries=rows, frameworkDefaults=sorted(defaults), findings=findings)


def printable(value):
    # Manifest values, entry names and symbol names may contain terminal controls.
    return "".join(c if c.isprintable() else "?" for c in value)


def main():
    p = argparse.ArgumentParser(prog="apksim compat", description=__doc__)
    p.add_argument("--json", action="store_true", help="include per-library results and all missing symbols")
    p.add_argument("apk")
    args = p.parse_args()
    try:
        result = scan(args.apk)
    except (OSError, ValueError, IndexError, KeyError, struct.error, zipfile.BadZipFile, zlib.error, RuntimeError) as exc:
        p.error(printable(str(exc)))
    if args.json:
        print(json.dumps(result, sort_keys=True))
    else:
        sdk = f"min API {result['minSdk'] or '?'} / target {result['targetSdk'] or '?'}"
        abis = ", ".join(result["abis"]) or "no native code"
        print(printable(f"{result['package']}  {sdk}  host {ABI}  APK {abis}"))
        for f in result["findings"]:
            print(f"  {f['status']:14} {f['check']}: {printable(f['message'])}")
        print("Static references include unused dependencies. Run the app to verify.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
