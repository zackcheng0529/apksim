#!/usr/bin/env python3
"""Lists what an APK's arm64 .so files import that they do not provide themselves."""
import collections, json, re, struct, sys, zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def body(text, name):
    """The body of the C function NAME (its closing brace is at the start of a line), or None."""
    m = re.search(r"^(?!typedef)[^\n;=]*\b%s\([^;{)]*\)\s*\{(.*?)^\}" % re.escape(name), text, re.S | re.M)
    return m[1] if m else None


ENTRY = re.compile(r'(?:\bE\(|\{)\s*"([A-Za-z_0-9]+)"\s*,')


TARGETS = {"__APPLE__", "__linux__", "__x86_64__", "__aarch64__"}


def compiled(text, defined):
    """TEXT without what conditionals on the host and the architecture (TARGETS, with `defined`, !, && and ||) leave out;
    other conditionals stay as they are."""
    def value(condition):
        names = set(re.findall(r"\w+", condition)) - {"defined"}
        if not names or not names <= TARGETS or not re.fullmatch(r"[\w\s()!&|]*", condition):
            return None
        python = re.sub(r"\w+", lambda n: "" if n[0] == "defined" else str(n[0] in defined), condition)
        return eval(python.replace("||", " or ").replace("&&", " and ").replace("!", " not ").strip())

    out, stack = [], []  # an entry: whether its lines are kept, and whether a branch of it was; None: not read
    for line in text.splitlines():
        m = re.match(r"#\s*(ifdef|ifndef|if|elif|else|endif)\b([^/]*)", line)
        if not m:
            if all(entry is None or entry[0] for entry in stack):
                out.append(line)
        elif m[1].startswith("if"):
            v = value(m[2])
            stack.append(None if v is None else [v != (m[1] == "ifndef")] * 2)
        elif m[1] == "endif":
            stack.pop()
        elif stack[-1] is not None:
            keep = not stack[-1][1] and (m[1] == "else" or bool(value(m[2])))
            stack[-1] = [keep, stack[-1][1] or keep]
    return "\n".join(out)


def shim_symbols(mac, arch="arm64"):
    """The names the loader's shim answers for the target OS. Read by following bionic_lookup to the *_lookup functions
    it asks and the tables they walk, so that a name (or a table, or a lookup) added there needs no change here."""
    root = ROOT / ("native/bionic.c" if mac else "native/linux/bionic_linux.c")
    defined = {"__APPLE__", "__aarch64__"} if mac else {"__linux__", "__x86_64__" if arch == "x86_64" else "__aarch64__"}
    sources = {f: compiled(f.read_text(), defined) for f in [root, *sorted((ROOT / "native").glob("*.c"))]}
    names, todo, seen = set(), ["bionic_lookup"], set()
    while todo:
        fn = todo.pop()
        seen.add(fn)
        text, code = next(((t, b) for t in sources.values() for b in [body(t, fn)] if b is not None), (None, None))
        if code is None:
            raise ValueError("cannot find %s in native/" % fn)
        # The census describes default launches. The opt-in macOS AAudio shim returns NULL otherwise.
        todo += [n for n in re.findall(r"\b(\w+_lookup)\(name\)", code)
                 if n != "aaudio_lookup" and n not in seen and n not in todo]
        found = set(re.findall(r'!strcmp\(name, "([^"]+)"\)', code))
        # A lookup may take a family by its prefix and walk a table of the rest of the names (`name + N`).
        prefix = re.search(r'strncmp\(name, "([^"]+)", (\d+)\)', code)
        prefix = prefix[1] if prefix and re.search(r"\bname \+ %s\b" % prefix[2], code) else ""
        for table in re.findall(r"sizeof\s*\(?(\w+)\)?\s*/\s*sizeof", code):
            m = re.search(r"\b%s\[[^\]]*\]\s*=\s*\{(.*?)^\s*\};" % table, code, re.S | re.M) \
                or re.search(r"\b%s\[[^\]]*\]\s*=\s*\{(.*?)^\s*\};" % table, text, re.S | re.M)
            found |= {prefix + n for n in ENTRY.findall(m[1])} if m else set()
        if not found and not (set(re.findall(r"\b(\w+_lookup)\(name\)", code)) - {fn}):
            raise ValueError("%s: no names found in native/" % fn)
        names |= found
    return names | gles_names() if mac else names


def gles_names():
    """The NDK's GL and EGL names a GLES library answers through native/nativegl.c on a Mac (missing_stub's stubs, without a
    table): all but those its `lacking` has. Without such a library on the machine they are missing imports."""
    lacking = re.search(r"\blacking\[\] = \{(.*?)^\};", (ROOT / "native/nativegl.c").read_text(), re.S | re.M)
    census = (ROOT / "scripts/native-census.tsv").read_text()
    return set(re.findall(r"^(e?gl[A-Z]\w*)\t", census, re.M)) - set(re.findall(r'"(\w+)"', lacking[1]))


ABIS = {"arm64-v8a": "arm64", "x86_64": "x86_64"}


def answered(mac, arch="arm64"):
    """The names an import is bound to anything for: the shim's, and those scripts/native-census.tsv says to take from the
    host (native.md "The native census"). Whatever else the host exports is a missing import. The same on any machine."""
    names = shim_symbols(mac, arch)
    for line in (ROOT / "scripts/native-census.tsv").read_text().splitlines():
        if not line.startswith("#"):
            symbol, _, on_mac, on_linux = line.split("\t")[:4]
            arm64, _, x86_64 = on_linux.partition("/")
            if (on_mac if mac else x86_64 or arm64 if arch == "x86_64" else arm64) == "host-same":
                names.add(symbol)
    return names


def loader_tables(mac):
    """Match is_system_lib: every other DT_NEEDED name must come from the APK."""
    source = (ROOT / "native/elfloader.c").read_text()
    table = re.search(r"static int is_system_lib\([^)]*\)\s*\{\s*static const char \*sys\[\] = \{([^}]+)\}", source)
    if not table or not re.fullmatch(r'(?:\s*"[^"]+",)+\s*NULL', table[1]):
        raise ValueError("cannot read is_system_lib in native/elfloader.c")
    return {"system": re.findall(r'"([^"]+)"', table[1]), "symbols": {abi: sorted(answered(mac, arch)) for abi, arch in ABIS.items()}}


def missing(libs, names):
    """Strong imports neither another library of the APK nor the loader (NAMES: answered()) resolves, assuming that all of
    the APK's matching libraries are loaded."""
    provided = {s for _, _, defined, _ in libs.values() for s in defined}
    imports = {lib: set(und) - weak for lib, (_, und, _, weak) in libs.items()}
    absent = set().union(*imports.values()) - provided - names
    return {lib: sorted(symbols & absent) for lib, symbols in sorted(imports.items()) if symbols & absent}


def _dynamic(d):
    if d[:6] != b'\x7fELF\x02\x01':
        raise ValueError("expected a little-endian ELF64 library")
    phoff = struct.unpack_from('<Q', d, 32)[0]; phes, phn = struct.unpack_from('<HH', d, 54)
    segs = []; dyn = None
    for i in range(phn):
        t, fl, off, va, pa, fs, ms, al = struct.unpack_from('<IIQQQQQQ', d, phoff + i * phes)
        if t == 1: segs.append((va, off, fs))
        if t == 2: dyn = (off, fs)
    if not dyn or not segs:
        raise ValueError("missing dynamic or load segment")
    v2o = lambda v: next((v - va + o for va, o, f in segs if va <= v < va + f), None)
    tags = {}; needed = []
    for i in range(dyn[1] // 16):
        tag, val = struct.unpack_from('<qQ', d, dyn[0] + i * 16)
        if tag == 0: break  # DT_NULL also terminates the loader's dependency walk.
        if tag == 1: needed.append(val)
        else: tags[tag] = val
    strtab = v2o(tags[5])
    if strtab is None:
        raise ValueError("invalid string table")
    name = lambda o: d[strtab + o: d.index(b'\0', strtab + o)].decode('latin1')
    return tags, needed, v2o, name


def soname(d):
    """The library's DT_SONAME, or None when it has none."""
    tags, _, _, name = _dynamic(d)
    return name(tags[14]) if 14 in tags and name(tags[14]) else None


def parse(d):
    tags, needed, v2o, name = _dynamic(d)
    symtab = v2o(tags[6])
    # Symbol count from the relocations' max symbol index plus the hash table.
    n = 0
    if 4 in tags: n = struct.unpack_from('<I', d, v2o(tags[4]) + 4)[0]
    else:
        if 0x6ffffef5 in tags:
            h = v2o(tags[0x6ffffef5]); nb, so, bs, _ = struct.unpack_from('<IIII', d, h)
            buckets = h + 16 + bs * 8; last = max(struct.unpack_from('<%dI' % nb, d, buckets))
            if last:
                chain = buckets + nb * 4
                while not struct.unpack_from('<I', d, chain + (last - so) * 4)[0] & 1: last += 1
                n = last + 1
            else: n = so
        else: raise ValueError("no DT_HASH or DT_GNU_HASH: the symbol count is unknown")
    if symtab is None or n > (len(d) - symtab) // 24:
        raise ValueError("invalid symbol table")
    und = []; defd = []; weak = set()
    for i in range(1, n):
        nm, info, oth, shndx, val, sz = struct.unpack_from('<IBBHQQ', d, symtab + i * 24)
        (und if shndx == 0 else defd).append(name(nm))
        if shndx == 0 and info >> 4 == 2: weak.add(name(nm))  # weak: the loader leaves it null when nothing provides it
    return [name(x) for x in needed], und, defd, weak


def main():
    # A release and the image have no native/ sources. Freeze the target loader tables.
    if sys.argv[1:] in (["--loader-tables", "mac"], ["--loader-tables", "linux"]):
        print(json.dumps(loader_tables(sys.argv[2] == "mac")))
        return
    for apk in sys.argv[1:]:
        print('==', apk.split('/')[-1])
        z = zipfile.ZipFile(apk)
        libs = {}
        available = set()
        for e in z.namelist():
            if e.startswith('lib/arm64-v8a/') and e.endswith('.so'):
                try:
                    data = z.read(e)
                    name = e.split('/')[-1]
                    libs[name] = parse(data)
                    available.add(name)
                    sn = soname(data)
                    if sn: available.add(sn)
                except Exception as ex: print('  UNREADABLE', e, ex)
        provided = set(s for v in libs.values() for s in v[2])
        allimp = collections.Counter()
        for k, (need, und, defd, weak) in sorted(libs.items()):
            ext = [u for u in und if u not in provided]
            print(f'  {k}: needs {[x for x in need if x not in available]} imports {len(und)}, unresolved in APK {len(ext)}')
            allimp.update(ext)
        print('  total distinct external symbols:', len(allimp))
        print('  ', ' '.join(sorted(allimp)))


if __name__ == '__main__':
    main()
