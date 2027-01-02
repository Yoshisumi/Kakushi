#!/usr/bin/env python3
"""Prepare pinned sources, or package the client and clean upstream snapshots."""
import argparse
import gzip
import io
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile


ROOT = Path(__file__).resolve().parents[1]
PINS = {
    "FlClash": ("concord-net/FlClash", "dc3f620159197a3bfeb99f6d70185266d314de42"),
    "FlClash/concord": ("concord-net/concord", "1a5fa60285bc2a864a5cd539c55a81f13b31eba0"),
}
# Keep the original trees and commit IDs, but only distribute the Android
# bridge from FlClash and omit Windows-only binaries with separate terms.
JNI = "android/core/jni/"
FL_FILES = ("LICENSE", ".gitattributes", ".gitmodules")
WINTUN = tuple(f"assets/wintun/{arch}/wintun.dll" for arch in ("amd64", "arm64"))
SPARSE = {
    "FlClash": [f"/{path}" for path in (*FL_FILES, JNI, "concord")],
    "FlClash/concord": ["/*", *(f"!/{path}" for path in WINTUN)],
}
PREFIX = "Kakushi-0.9.0-alpha-r1"
FILES = (
    ".gitignore", "LICENSE", "NOTICE.md", "README.md", "README.ru.md", "README.fa.md", "README.ar.md", "ARCHITECTURE.md",
    "settings.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat",
    "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties",
    "app/build.gradle.kts", "app/performance.pro", "native/platform_dns_android.c", "native/route_host.c",
    "profile/go.mod", "profile/go.sum",
    "concord-build/kakusu/LICENSE", "concord-build/kakusu/kakusu-0.1.0-alpha-r1-source.tar.gz",
    "docs/flclash-concord.md", "docs/launcher-preview.png", "docs/shortcuts-preview.png", "docs/dependency-notices.json",
)
TREES = {
    "app/src": {".kt", ".xml"},
    "profile": {".go", ".c", ".sh"},
    "concord-build": {".sh", ".py", ".rs", ".sha256", ".md"},
    "tools": {".c", ".java", ".py", ".sh"},
}


def git(directory, *cmd, object_dir=None, **kwargs):
    env = {
        "PATH": os.environ["PATH"], "GIT_CONFIG_NOSYSTEM": "1",
        "GIT_CONFIG_GLOBAL": os.devnull, "GIT_TERMINAL_PROMPT": "0",
        # update-ref otherwise derives an email by resolving the hostname.
        "GIT_COMMITTER_EMAIL": "source@kakushi.invalid",
        "GIT_COMMITTER_NAME": "Kakushi source restoration",
        "LC_ALL": "C", "GIT_OPTIONAL_LOCKS": "0", "GIT_NO_LAZY_FETCH": "1",
        "GIT_ALLOW_PROTOCOL": "https" if cmd[0] == "fetch" else "",
    }
    if object_dir is not None:
        env["GIT_OBJECT_DIRECTORY"] = object_dir
    return subprocess.run(["git", "--no-replace-objects", "-C", directory, *cmd],
                          check=kwargs.pop("check", True), env=env, **kwargs)


def read(directory, *cmd):
    return git(directory, *cmd, stdout=subprocess.PIPE).stdout


def check(repo, rev, clean=False):
    if (repo.resolve() != repo or read(repo, "rev-parse", "--show-toplevel").strip() != bytes(repo)
            or read(repo, "rev-parse", "HEAD").strip() != rev.encode()):
        raise SystemExit(f"Expected a checkout of {repo.name} at {rev}; no checkout was reset")
    if clean and read(repo, "status", "--porcelain", "--ignored", "--ignore-submodules=all"):
        raise SystemExit(f"Refusing to package a modified {repo.name} checkout")


def check_objects(repo, name):
    """Check the pinned inputs, not unrelated history in a full checkout."""
    required, _, _ = manifest(repo, name)
    objects = git(repo, "cat-file", "--batch-check=%(objectname) %(objecttype)",
                  input=b"".join(oid.encode() + b"\n" for oid in required), stdout=subprocess.PIPE).stdout
    if dict(line.split() for line in objects.decode().splitlines()) != required:
        raise SystemExit(f"Missing build objects in {name}; no checkout was reset")


def manifest(repo, name):
    rev = PINS[name][1]
    required = {rev: "commit", read(repo, "rev-parse", rev + "^{tree}").decode().strip(): "tree"}
    files, omitted = {}, set()
    for entry in read(repo, "ls-tree", "-rtz", rev).decode("ascii").split("\0")[:-1]:
        meta, path = entry.split("\t", 1)
        mode, kind, oid = meta.split()
        if set(path.split("/")) & {"", ".", "..", ".git"}:
            raise SystemExit(f"Unexpected path in {name}: {path!r}")
        if kind == "tree":
            required[oid] = kind
        elif kind == "commit":
            if name != "FlClash" or not (path == "concord" and oid == PINS["FlClash/concord"][1]
                                          or path == "plugins/prism_ui"):
                raise SystemExit(f"Unexpected gitlink in {name}: {entry!r}")
        elif ((name == "FlClash" and path not in FL_FILES and not path.startswith(JNI))
              or (name == "FlClash/concord" and path in WINTUN)):
            omitted.add(oid)
        elif kind == "blob" and mode in ("100644", "100755"):
            required[oid] = kind
            files[path] = (oid, mode)
        else:
            raise SystemExit(f"Unexpected tree entry in {name}: {entry!r}")
    return required, files, omitted - required.keys()


def snapshot(name, dest):
    """Materialize only the pinned build inputs, without checkout/export filters."""
    repo = ROOT / name
    check(repo, PINS[name][1])
    if (dest.resolve() != dest or not dest.is_dir() or any(dest.iterdir())
            or any(ROOT / path in (dest, *dest.parents) for path in PINS)):
        raise SystemExit("Expected an empty build directory outside the upstream checkouts")
    _, files, _ = manifest(repo, name)
    prefix = JNI if name == "FlClash" else ""
    entries = [(oid.encode(), mode, dest / path[len(prefix):])
               for path, (oid, mode) in files.items() if path.startswith(prefix)]
    blobs = io.BytesIO(git(repo, "cat-file", "--batch", stdout=subprocess.PIPE,
                           input=b"".join(oid + b"\n" for oid, _, _ in entries)).stdout)
    for oid, mode, path in entries:
        actual, kind, size = blobs.readline().split()
        data = blobs.read(int(size))
        if (actual != oid or kind != b"blob" or len(data) != int(size)
                or blobs.read(1) != b"\n"):
            raise SystemExit(f"Invalid Git blob for {path}")
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("xb") as stream:
            stream.write(data)
        path.chmod(0o755 if mode == "100755" else 0o644)


def packaged_inputs():
    """There are no patched Go modules. Expect exactly the pinned Git packs."""
    upstream = ROOT / "upstream"
    if not upstream.exists() and not upstream.is_symlink():
        return False
    if (upstream.resolve() != upstream or not upstream.is_dir()
            or {f.name for f in upstream.iterdir()} != {Path(name).name + ".pack" for name in PINS}):
        raise SystemExit("Unexpected upstream inputs; unpack the matching source distribution in a fresh directory")
    return True


def restore_pack(repo, name, pack):
    """Restore into a fresh repository. No remotes, fallback fetch or user configuration."""
    rev = PINS[name][1]
    if pack.resolve() != pack or not pack.is_file():
        raise SystemExit(f"Missing or invalid packaged input: {pack.name}")
    with pack.open("rb") as stream:
        git(repo, "index-pack", "--stdin", "--fsck-objects", stdin=stream, stdout=subprocess.DEVNULL)
    (repo / ".git/shallow").write_text(rev + "\n")
    required, _, omitted = manifest(repo, name)
    objects = read(repo, "cat-file", "--batch-all-objects", "--batch-check=%(objectname) %(objecttype)")
    if dict(line.split() for line in objects.decode().splitlines()) != required:
        raise SystemExit(f"Unexpected or missing objects in {pack.name}")
    if name in SPARSE:
        patterns = "".join(line + "\n" for line in SPARSE[name])
        git(repo, "sparse-checkout", "set", "--no-cone", "--stdin", input=patterns.encode())
    git(repo, "update-ref", "--no-deref", "HEAD", rev)
    git(repo, "read-tree", "--reset", "-u", rev)
    # A normal fsck reports the intentionally omitted blobs in sparse packs.
    # Accept exactly that set, never missing build inputs or other errors.
    fsck = git(repo, "fsck", "--full", "--no-progress", "--no-reflogs", "--no-dangling",
               check=False, capture_output=True)
    if (fsck.returncode != (2 if omitted else 0) or fsck.stderr
            or sorted(fsck.stdout.decode().splitlines()) != sorted("missing blob " + oid for oid in omitted)):
        raise SystemExit(f"Unexpected integrity check result for {pack.name}")


def prepare(fetch=False):
    """Do not rewrite an existing checkout, even if it is at the wrong commit."""
    packaged = packaged_inputs()
    for name, (url, rev) in PINS.items():
        dest = ROOT / name
        if dest.resolve() != dest:
            raise SystemExit(f"Unexpected link: {name}")
        existing = dest.exists() and not (dest.is_dir() and not any(dest.iterdir()))
        if existing:
            check(dest, rev)
            check_objects(dest, name)
        # A previously restored working tree says nothing about the pack
        # being distributed. Revalidate that pack in isolation on repeat runs.
        if not existing or packaged:
            pack = ROOT / "upstream" / (dest.name + ".pack")
            with tempfile.TemporaryDirectory(prefix=".kakushi-", dir=None if existing else dest.parent) as tmp:
                tmp = Path(tmp)
                git(tmp, "init", "-q", "--template=", "--initial-branch=source")
                if packaged:
                    restore_pack(tmp, name, pack)
                elif fetch:
                    git(tmp, "fetch", "--quiet", "--no-tags", "--depth=1",
                        f"https://github.com/{url}.git", rev)
                    manifest(tmp, name)
                    git(tmp, "fsck", "--no-reflogs", "--no-dangling", rev)
                    git(tmp, "checkout", "-q", "--detach", rev)
                else:
                    raise SystemExit(f"No packaged input for {name}; use --fetch in a project checkout")
                check(tmp, rev, clean=True)
                if not existing:
                    tmp.rename(dest)  # A gitlink can already have an empty directory.
        print(f"{name} {rev}")


def archive(output, *, executables=("gradlew",)):
    # Allowlist sources. Never copy the signing store, an existing .git folder,
    # local configuration, Gradle intermediates, or working files from upstream.
    paths = [ROOT / f for f in FILES]
    for tree, extensions in TREES.items():
        for path in sorted((ROOT / tree).rglob("*")):
            if path.is_symlink():
                raise SystemExit(f"Unexpected source link: {path}")
            if path.is_file() and path.suffix in extensions:
                paths.append(path)
    for name, (_, rev) in PINS.items():
        check(ROOT / name, rev, clean=True)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".archive-", dir=output.parent) as tmp:
        tmp = Path(tmp)
        # pack-objects prioritizes tagged tips even for a sorted list of IDs.
        # Use the checkout's object store without its refs or pack settings.
        packer = tmp / "packer"
        packer.mkdir()
        git(packer, "init", "--bare", "--template=", "-q")
        packed = tmp / "source.tar.gz"
        with (packed.open("xb") as raw,
              gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0, compresslevel=5) as stream,
              tarfile.open(fileobj=stream, mode="w") as tar):
            def add(path, name):
                if path.resolve() != path or not path.is_file() or not name.isascii():
                    raise SystemExit(f"Not a regular source file: {name}")
                info = tarfile.TarInfo(f"{PREFIX}/{name}")
                info.mode = 0o755 if name in executables or name.endswith(".sh") else 0o644
                info.size = path.stat().st_size
                with path.open("rb") as data:
                    tar.addfile(info, data)

            for path in paths:
                add(path, str(path.relative_to(ROOT)))
            # Pack exactly the objects selected by the build manifest. Never
            # copy a local Git directory, its hooks, history or remotes.
            for name in PINS:
                repo = ROOT / name
                required, _, _ = manifest(repo, name)
                objects = "".join(oid + "\n" for oid in sorted(required)).encode()
                store = read(repo, "rev-parse", "--path-format=absolute", "--git-path", "objects").removesuffix(b"\n")
                pack = tmp / (repo.name + ".pack")
                with pack.open("wb") as data:
                    git(packer, "pack-objects", "--stdout", "--no-reuse-object", "--threads=1",
                        object_dir=store, input=objects, stdout=data)
                add(pack, f"upstream/{pack.name}")
        # No partially written artifact and no replacement of an existing file.
        os.link(packed, output)
    print(f"{output}: {output.stat().st_size / 2**20:.2f} MiB")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--archive", type=Path, metavar="NEW.tar.gz",
                        help="pack pristine checkouts and Android sources after a build")
    action.add_argument("--check-archive-inputs", action="store_true",
                        help="check the clean pinned Concord and FlClash snapshots offline")
    action.add_argument("--fetch", action="store_true",
                        help="allow fetching missing checkouts over HTTPS when no upstream/ is present")
    args = parser.parse_args()
    # Unlike the two upstream Git snapshots the fork is part of the
    # application source itself. Verify it before packing or fetching.
    import runpy
    fork = runpy.run_path(str(ROOT / "tools/kakusu_input.py"))
    print("Kakusu 0.1.0-alpha-r1:", len(fork["files"]()), "verified files")
    if args.check_archive_inputs:
        if packaged_inputs():
            prepare()
        for name, (_, rev) in PINS.items():
            check(ROOT / name, rev, clean=True)
            check_objects(ROOT / name, name)
        print("Clean Concord and FlClash snapshots verified")
    elif args.archive:
        archive(args.archive.absolute())
    else:
        prepare(args.fetch)
