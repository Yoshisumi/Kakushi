"""Verify a single ABI directory with NDK llvm-readelf."""
import argparse
from functools import cache
import os
from pathlib import Path
import re
import subprocess

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("folder", type=Path)
mode = parser.add_mutually_exclusive_group()
mode.add_argument("--kakusu", action="store_true")
mode.add_argument("--with-profile", action="store_true", help="also verify the profile adapter and AndroidX path library")
mode.add_argument("--profile-only", action="store_true", help="verify only libprofile.so in the ABI directory")
args = parser.parse_args()
folder = args.folder
machine, triple = {
    "arm64-v8a": (183, "aarch64-linux-android"),
    "armeabi-v7a": (40, "arm-linux-androideabi"),
    "x86_64": (62, "x86_64-linux-android"),
    "x86": (3, "i686-linux-android"),
}[folder.name]
ndk = os.environ.get("ANDROID_NDK_HOME") or Path(os.environ["ANDROID_HOME"]) / "ndk/29.0.14206865"
llvm = Path(ndk) / "toolchains/llvm/prebuilt/linux-x86_64"
api = llvm / "sysroot/usr/lib" / triple / "24"


def read(file, *flags):
    return subprocess.check_output([llvm / "bin/llvm-readelf", "-W", *flags, file], text=True)


@cache
def symbols(file):
    defined, required = set(), set()
    for line in read(file, "--dyn-syms").splitlines():
        cols = line.split()
        if len(cols) < 8 or cols[4] not in ("GLOBAL", "WEAK"):
            continue
        name = cols[7]
        if cols[6] != "UND":
            # foo@@VER is the default definition for both foo and foo@VER.
            # A non-default foo@VER only satisfies that exact version.
            if cols[5] in ("DEFAULT", "PROTECTED"):
                defined.add(name.replace("@@", "@"))
                if "@@" in name:
                    defined.add(name.partition("@")[0])
        elif cols[4] != "WEAK":
            required.add((int(cols[0].rstrip(":")), name))
    return defined, required


def version_providers(file):
    # Several DSOs use LIBC. Match .gnu.version indices to .gnu.version_r
    # so a same-named export in a different DT_NEEDED library cannot mask it.
    indices, providers = {}, {}
    for line in read(file, "-V").splitlines():
        row = re.match(r"\s*([0-9a-f]+):\s+(.*)", line)
        if row:
            for i, index in enumerate(re.findall(r"([0-9a-f]+)h?\s*\(", row[2]), int(row[1], 16)):
                indices[i] = int(index, 16)
        elif dep := re.search(r"\bFile: (\S+)\s+Cnt:", line):
            library = dep[1]
        elif ver := re.search(r"\bName: (\S+)\s+Flags: .*Version: (\d+)", line):
            providers[int(ver[2])] = (library, ver[1])
    return {i: providers[index] for i, index in indices.items() if index in providers}


def check(condition, message):
    if not condition:
        raise SystemExit(f"{file}: {message}")


libraries = ["libconcord.so", "libconcord_tsnet.so", "libcore_jni.so"]
if args.profile_only:
    libraries = ["libprofile.so"]
elif args.kakusu:
    libraries = ["libkakusu.so", "libkakusu_jni.so", "libconcord_tsnet.so"]
elif args.with_profile:
    libraries.extend(("libkakusu.so", "libkakusu_jni.so"))
    libraries.append("libprofile.so")
    libraries.append("libroute.so")
    if (folder / "libandroidx.graphics.path.so").is_file():
        libraries.append("libandroidx.graphics.path.so")
    check_extra = {p.name for p in folder.glob("*.so")} - set(libraries)
    if check_extra:
        raise SystemExit(f"{folder}: unexpected libraries: {sorted(check_extra)}")
for name in libraries:
    file = folder / name
    with file.open("rb") as stream:
        header = stream.read(20)
    elf_class = 2 if machine in (183, 62) else 1
    check(header[:6] == b"\x7fELF" + bytes([elf_class, 1]) and header[16:18] == b"\x03\x00"
          and int.from_bytes(header[18:20], "little") == machine, "wrong ELF type or architecture")
    ph = read(file, "-l", "-d")
    loads = [int(s.split()[-1], 0) for s in ph.splitlines() if s.strip().startswith("LOAD ")]
    check(loads and min(loads) >= 16384, f"LOAD alignment {loads}")
    deps = re.findall(r"\(NEEDED\).*?\[([^]]+)\]", ph)
    check("TEXTREL" not in ph and "RUNPATH" not in ph and "RPATH" not in ph, "unsafe dynamic flags")
    exports, imports = symbols(file)
    available = {}
    for dep in deps:
        check(re.fullmatch(r"lib\w+\.so", dep), dep)
        path = (folder if dep in ("libconcord.so", "libkakusu.so") else api) / dep
        check(path.is_file(), f"missing API 24 dependency {dep}")
        available[dep] = symbols(path)[0]
    providers = version_providers(file)
    for index, symbol in sorted(imports):
        if "@" in symbol:
            provider, version = providers.get(index, (None, None))
            check(version == symbol.partition("@")[2] and symbol in available.get(provider, ()),
                  f"unresolved API 24 symbol: {symbol} from {provider}")
        else:
            check(any(symbol in names for names in available.values()), f"unresolved API 24 symbol: {symbol}")
    if name == "libandroidx.graphics.path.so":
        check("JNI_OnLoad" in exports, "missing AndroidX JNI_OnLoad")
    if name in ("libconcord.so", "libkakusu.so"):
        check("kakushi_check_profile" in exports, "missing offline profile validator")
        prefix = name[3:-3]
        check(all(prefix + "_" + method in exports for method in
                  ("start", "open_callback", "send", "close", "adopt_fd", "set_platform_host")),
              "incorrect C ABI")
        other = "kakusu" if prefix == "concord" else "concord"
        check(other + "_start" not in exports, "cross-engine ABI collision")
    if name == "libroute.so":
        expected = {"Java_app_yoshisumi_kakushi_RouteHost_" + s for s in ("listen", "serve", "classifier")}
        check({s for s in exports if s.startswith("Java_")} == expected, "routing JNI exports")
    if name in ("libcore_jni.so", "libkakusu_jni.so"):
        engine = "Kakusu" if name == "libkakusu_jni.so" else "Concord"
        check(set(deps) & {"libconcord.so", "libkakusu.so"} == {"lib" + engine.lower() + ".so"}
              and "JNI_OnLoad" in exports, "JNI linkage")
        methods = "openSession sendFrame closeSession setPlatformHost adoptFd".split()
        expected = {"Java_app_yoshisumi_kakushi_" + engine + "Native_" + s for s in methods}
        actual = {s for s in exports if s.startswith("Java_")}
        check(actual == expected, sorted(actual ^ expected))
        data = file.read_bytes()
        for callback in (b"FrameReceiver", b"PlatformHost"):
            check(b"app.yoshisumi.kakushi." + callback + b"\0" in data, callback)
    if name == "libconcord_tsnet.so":
        # crates/tsnet/src/lib.rs::bind_with resolves these at runtime, so
        # they don't appear in DT_NEEDED. Only cts_runtime_bytes is optional.
        required = {
            "cts_abi_version", "cts_rx_ring_layout", "cts_start", "cts_rx_ring_acquire",
            "cts_rx_ring_release", "cts_rx_space", "cts_send", "cts_query_dns", "cts_control",
            "cts_serve_peerapi", "cts_link_changed", "cts_stop", "cts_conn_ready",
        }
        check(required <= exports, f"missing tsnet exports: {sorted(required - exports)}")
    if name == "libprofile.so":
        bridges = {s for s in exports if s.startswith("Java_")}
        check(bridges == {"Java_app_yoshisumi_kakushi_ProfileBridge_call"}, "unexpected profile JNI exports")
        data = file.read_bytes()
        check(b"github.com/metacubex/mihomo" not in data.lower(), "unexpected proxy dependency")
        check(all(s in data for s in (b"kakushi_check_profile\0", b"libconcord.so\0", b"libkakusu.so\0")),
              "missing Android profile check binding")
    print(folder.name, name, file.stat().st_size, "align", min(loads), "needed", *deps)
