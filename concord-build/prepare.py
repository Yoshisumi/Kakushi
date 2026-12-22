"""Extract verified upstream tools locally without running installers."""
import concurrent.futures as cf
import hashlib
from pathlib import Path
import subprocess as sp
import tomllib
import lzma
import shutil

root = Path.home() / "kakushi-tools"
cache = root / "concord-dist"
cache.mkdir(parents=True, exist_ok=True)


def download(url, sha, name):
    dest = cache / name
    if not dest.exists() or hashlib.sha256(dest.read_bytes()).hexdigest() != sha:
        sp.run(["curl", "-fsSL", "--proto", "=https", "--retry", "3", url, "-o", dest], check=True)
    if hashlib.sha256(dest.read_bytes()).hexdigest() != sha:
        raise ValueError(name)
    return dest


def rust(fmt_only=False):
    manifest = download("https://static.rust-lang.org/dist/channel-rust-1.100.0.toml",
                        "3051e859570f64a8c5acb9d09e87425db52c7d97287c67e8f6d57d7d34ef9258", "rust.toml")
    pkg = tomllib.loads(manifest.read_text())["pkg"]
    host = "x86_64-unknown-linux-gnu"
    prefix = root / "rust-1.100.0"
    prefix.mkdir(exist_ok=True)

    def extract(item):
        name, target = item
        data = pkg[name]["target"][target]
        url = data["xz_url"]
        archive = download(url, data["xz_hash"], url.split("/")[-1])
        component = f"{name}-{target}" if name == "rust-std" else name
        with lzma.open(archive) as src, sp.Popen(
                ["tar", "xf", "-", "-C", prefix, "--strip-components=2",
                 archive.name.removesuffix(".tar.xz") + "/" + component], stdin=sp.PIPE) as proc:
            shutil.copyfileobj(src, proc.stdin)
            proc.stdin.close()
            if proc.wait():
                raise RuntimeError(archive)
        print(component, flush=True)

    with cf.ThreadPoolExecutor(2) as pool:
        extract(("rustfmt-preview", host))
        if fmt_only:
            return
        list(pool.map(extract, [("cargo", host), ("rustc", host)] + [
            ("rust-std", t) for t in [host, "aarch64-linux-android", "armv7-linux-androideabi",
                                       "x86_64-linux-android", "i686-linux-android"]]))


def go():
    name = "go1.27.3.linux-amd64.tar.gz"
    archive = download("https://go.dev/dl/" + name,
                       "65efbc80fdc1fa2cd2631cad5b481777a68e8725f34e89f50fc6ac714e379b40", name)
    prefix = root / "go-1.27.3"
    prefix.mkdir(exist_ok=True)
    sp.run(["tar", "xf", archive, "-C", prefix, "--strip-components=1"], check=True)


def host():
    records = Path(__file__).with_name("trixie.sha256").read_text()
    prefix = root / "concord-host"
    prefix.mkdir(exist_ok=True)

    def deb(line):
        sha, path = line.split()
        return download("https://deb.debian.org/debian/" + path, sha, Path(path).name)

    with cf.ThreadPoolExecutor(3) as pool:
        for archive in pool.map(deb, records.splitlines()):
            sp.run(["dpkg-deb", "-x", archive, prefix], check=True)
    lib = prefix / "usr/lib/x86_64-linux-gnu"
    script = lib / "libc.so"
    script.write_text(script.read_text().replace("/usr/lib/x86_64-linux-gnu/libc_nonshared.a",
                                                 str(lib / "libc_nonshared.a")))


def host_tests():
    # Only a native Linux BoringSSL build needs C++ host headers. Keep these
    # out of the Android toolchain and of its clang header search path.
    name = "libstdc++-14-dev_14.2.0-19_amd64.deb"
    archive = download("https://deb.debian.org/debian/pool/main/g/gcc-14/" + name,
                       "4b962fac5f1af0bd8b1b3f97e0f47b9d8e9a79e88802143f00ebfbd78ad87a7b", name)
    sp.run(["dpkg-deb", "-x", archive, root / "concord-host-tests"], check=True)


if __name__ == "__main__":
    import sys
    if sys.argv[1:] == ["rustfmt"]:
        rust(True)
        sys.exit()
    tasks = {"rust": rust, "go": go, "host": host}
    for key in sys.argv[1:] or tasks:
        (host_tests if key == "host-tests" else tasks[key])()
