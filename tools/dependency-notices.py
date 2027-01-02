#!/usr/bin/env python3
"""Cross-check the offline notice catalog after building an APK and its lint model."""
import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
import tomllib
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

TOOLS = Path.home() / "kakushi-tools"
BUILD = Path("app/build")
WORK = BUILD / "concord/work"
ABIS = {"arm64-v8a": "aarch64-linux-android", "armeabi-v7a": "armv7-linux-androideabi",
        "x86": "i686-linux-android", "x86_64": "x86_64-linux-android"}
GOARCH = {"arm64-v8a": "arm64", "armeabi-v7a": "arm", "x86": "386", "x86_64": "amd64"}
NOTICE = re.compile(r"(?:licen[cs]es?|copying|notice|copyright|authors|third[_-]party[_-](?:licenses|notices))(?:[._-].*)?", re.I)
CATALOG = Path("docs/dependency-notices.json")
APACHE = "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"


def check(ok, message):
    if not ok:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def manifest(p):
    return tomllib.loads(p.read_text(encoding="utf8"))


class Inventory:
    def __init__(self):
        self.rows = {}
        self.blobs = {}
        self.goenv = dict(os.environ, GOENV="off", GOFLAGS="", GOTOOLCHAIN="local", GOWORK="off",
                          GOAUTH="off", GOPROXY="off", GONOPROXY="none", GOSUMDB="off")

    def add(self, kind, name, version, **metadata):
        key = (kind, name, version, metadata.get("source", ""))
        if key not in self.rows:
            self.rows[key] = dict(files={}, **metadata)
        return self.rows[key]

    def put(self, row, name, data):
        if not data.strip() and name != "third_party_licenses.txt":
            return
        check(b"\0" not in data and len(data) < 8000000, name)
        sha = digest(data)
        self.blobs[sha] = data
        check(row["files"].setdefault(name, sha) == sha, name)

    def scan(self, row, root):
        if row["files"] or not root.is_dir():
            return
        for p in sorted(root.iterdir()):
            if p.is_symlink() or not NOTICE.fullmatch(p.name):
                continue
            if p.is_file():
                self.put(row, p.name, p.read_bytes())
            elif p.name.lower() in ("licenses", "licences"):
                for f in sorted(p.glob("*")):
                    if not f.is_symlink() and f.is_file():
                        self.put(row, f.relative_to(root).as_posix(), f.read_bytes())

    def profile_modules(self, abi, sdk):
        # Only packages imported by the Android conversion library count.
        # go.mod also lists modules used solely by tests and tooling.
        env = dict(self.goenv, GOOS="android", GOARCH=GOARCH[abi], CGO_ENABLED="1", GOROOT=str(sdk))
        if abi == "armeabi-v7a":
            env["GOARM"] = "7"
        fmt = ("{{with .Module}}{{if not .Main}}{{.Path}}\t{{.Version}}\t{{.Dir}}\t"
               "{{if .Replace}}replacement{{else}}module{{end}}{{end}}{{end}}")
        lines = subprocess.check_output([sdk / "bin/go", "list", "-mod=readonly", "-deps", "-f", fmt, "."],
                                        env=env, cwd="profile", text=True)
        modules = {}
        for line in lines.splitlines():
            if not line.strip():
                continue
            name, version, folder, source = line.split("\t")
            check(source == "module" and Path(folder).is_absolute(), "unreviewed profile module: " + name)
            modules[name, version] = Path(folder)
        return modules

    def go(self, data, abi, lib, tmp):
        so = tmp / "input.so"
        so.write_bytes(data)
        text = subprocess.check_output([TOOLS / "go-1.27.3/bin/go", "version", "-m", so],
            env=dict(HOME=str(tmp), TMPDIR=str(tmp), GOENV="off", GOTOOLCHAIN="local",
                     GOPROXY="off", GOWORK="off", GOSUMDB="off"), text=True)
        ts = lib.endswith("tsnet.so")
        version = text.splitlines()[0].split()[-1]
        if ts:
            sdk = TOOLS / "go-1.27.3"
        else:
            check(version == "go1.26.12", "unexpected profile SDK: " + version)
            sdk = Path(subprocess.check_output([shutil.which("go") or TOOLS / "go/bin/go", "env", "GOROOT"],
                                               env=self.goenv, text=True).strip())
        check(version == (sdk / "VERSION").read_text().splitlines()[0], version)
        self.scan(self.add("toolchain", "Go", version), sdk)
        cache = TOOLS / "concord-gopath/pkg/mod"
        deps = []
        for line in text.splitlines():
            parts = line.split()
            if parts[:1] == ["dep"]:
                deps.append([parts[1:3], None])
            if parts[:1] == ["=>"]:
                deps[-1][1] = parts[1:3]
        check(deps, lib)
        if not ts:
            modules = self.profile_modules(abi, sdk)
            check(all(not replacement for _, replacement in deps)
                  and set(modules) == {tuple(dep) for dep, _ in deps},
                  "profile package graph differs from " + lib)
            for (name, version), root in modules.items():
                self.scan(self.add("go", name, version, source="module"), root)
            return
        for original, replacement in deps:
            name, version = replacement or original
            location = None
            if replacement and version == "(devel)":
                check(name == "../../../vendor/tailscale" and original[0] == "github.com/metacubex/tailscale", name)
                location = WORK / "concord/vendor/tailscale"
                name, version = original
            check(re.fullmatch(r"[a-zA-Z0-9._~/-]+", name) and not set(name.split("/")) & {"", ".", ".."}
                  and re.fullmatch(r"v[\w.+-]+", version), name)
            escaped = re.sub("[A-Z]", lambda m: "!" + m[0].lower(), name + "@" + version)
            source = replacement[0] if replacement else "module"
            row = self.add("go", name, version, source=source)
            if replacement:
                row["replacement"] = {"requested": original, "target": replacement}
            root = location or cache / escaped
            self.scan(row, root)
            if name == "github.com/metacubex/chacha":
                for path in ("chachapoly1305/LICENSE", "poly1305/LICENSE"):
                    self.put(row, path, (root / path).read_bytes())

    def rust(self, abi, target, apk, engine):
        base = Path(os.environ.get(f"KAKUSHI_{engine.upper()}_TARGET") or TOOLS / (engine + "-target"))
        cargo = TOOLS / "concord-cargo"
        if engine == "kakusu":
            cargo = Path(os.environ.get("KAKUSHI_KAKUSU_CARGO") or cargo)
        work = BUILD / engine / "work"
        release = base / target / "release"

        def fingerprints(folder):
            result = {}
            for path in folder.glob("build/*/*/fingerprint/lib-*.json"):
                key = int.from_bytes(bytes.fromhex(path.with_suffix("").read_text().strip()), "little")
                check(key not in result, "ambiguous Cargo fingerprint")
                result[key] = path
            return result

        host = fingerprints(base / "release")
        graph = fingerprints(release)
        jni = "core_jni" if engine == "concord" else "kakusu_jni"
        for lib, crate in ((engine, "concord"), (jni, "jni")):
            file = f"lib{lib}.so"
            evidence = f"lib/{abi}/{file}"
            check(apk.read(evidence) == (release / file).read_bytes(), "stale Cargo target: " + evidence)
            locked = manifest(work / crate / "Cargo.lock")["package"]
            packages = {(p["name"], p["version"]): p for p in locked}
            todo = [h for h, f in graph.items() if f.stem == "lib-" + lib]
            if len(todo) > 1:
                # Different build roots can leave several graphs in one cache.
                todo = [h for h in todo if (graph[h].parents[1] / "out" / file).is_file()
                        and (graph[h].parents[1] / "out" / file).samefile(release / file)]
            check(len(todo) == 1, "missing or ambiguous Cargo root: " + lib)
            seen = set()
            while todo:
                key = todo.pop()
                if key in seen:
                    continue
                seen.add(key)
                f = graph[key]
                for _, alias, _, child in json.loads(f.read_bytes())["deps"]:
                    if child in graph:
                        todo.append(child)
                    elif child not in host and alias not in ("build_script_main", "build_script_build"):
                        raise ValueError("unresolved Cargo edge: " + alias)
                name = f.parents[2].name
                if name.startswith("concord-") or name == "core-jni":
                    continue
                depfile, = (f.parents[1] / "out").glob("*.d")
                source = depfile.read_text()
                match = re.search(r"/registry/src/(index\.crates\.io-[a-f0-9]+)/(" + re.escape(name) + r"-[\w.+-]+)/", source)
                if match:
                    root = cargo / "registry/src" / match[1] / match[2]
                else:
                    check(" vendor/" + name + "/" in source or "/vendor/" + name + "/" in source, name)
                    root = work / "concord/vendor" / name
                pkg = manifest(root / "Cargo.toml")["package"]
                check(pkg["name"] == name, name)
                lock = packages[name, pkg["version"]]
                check(bool(match) == ("checksum" in lock), name)
                row = self.add("rust", name, pkg["version"], source="registry" if match else "vendor",
                               declared=pkg.get("license"), checksum=lock.get("checksum"))
                self.scan(row, root)
                if name == "boring-sys":
                    path = "deps/boringssl/LICENSE"
                    self.put(row, path, (root / path).read_bytes())
                if name == "rquickjs-sys":
                    path = "quickjs/LICENSE"
                    self.put(row, path, (root / path).read_bytes())

    def android(self, variant):
        folder = "lint_report_lint_model" if variant == "debug" else "lint_vital_report_lint_model"
        xml, = (BUILD / "intermediates" / folder / variant).glob(f"*/{variant}-artifact-dependencies.xml")
        package = ET.parse(xml).find("package")
        check(package is not None and len(package), "missing package graph")
        cache = Path(os.environ.get("GRADLE_USER_HOME") or Path.home() / ".gradle") / "caches/modules-2/files-2.1"
        for node in package:
            coord, ext = node.attrib["name"].split("@")
            group, name, version = coord.split(":")
            check(ext in ("jar", "aar") and all(re.fullmatch(r"[\w][\w.+-]*", x) for x in (group,name,version)), coord)
            root = cache / group / name / version
            artifact, = root.glob("*/*." + ext)
            pom, = root.glob("*/*.pom")
            doc = ET.parse(pom)
            if doc.find("{*}licenses/{*}license") is None:
                parent = doc.find("{*}parent")
                fields = [parent.findtext("{*}" + k) for k in ("groupId", "artifactId", "version")]
                check(all(re.fullmatch(r"[\w][\w.+-]*", p) for p in fields), coord)
                parent_pom, = cache.joinpath(*fields).glob("*/*.pom")
                doc = ET.parse(parent_pom)
            declared = [{k: item.findtext("{*}" + k) for k in ("name", "url")}
                        for item in doc.findall("{*}licenses/{*}license")]
            row = self.add("android", group + ":" + name, version, declared=declared)
            with zipfile.ZipFile(artifact) as z:
                for path in z.namelist():
                    if not path.endswith("/") and NOTICE.fullmatch(path.split("/")[-1]):
                        self.put(row, path, z.read(path))

    def android_files(self, files):
        # AAR indexes count UTF-8 bytes. Preserve each named notice, folding
        # repeated texts within an AAR without losing the attribution labels.
        if "third_party_licenses.json" in files:
            index = json.loads(self.blobs[files.pop("third_party_licenses.json")])
            raw = self.blobs[files.pop("third_party_licenses.txt")]
            end = 0
            grouped = {}
            for name, info in sorted(index.items(), key=lambda item: item[1]["start"]):
                start = info["start"]
                check(raw[end:start].decode().strip() == name + ":", "unexpected AAR notice header")
                end = start + info["length"]
                check(start < end <= len(raw), "invalid AAR notice range")
                data = raw[start:end]
                sha = digest(data)
                self.blobs[sha] = data
                grouped.setdefault(sha, []).append(name)
            check(end == len(raw), "unindexed AAR notices")
            for sha, names in grouped.items():
                files[" · ".join(names)] = sha

    def catalog(self, previous):
        entries, texts, supplements = [], {}, {}
        for key, row in sorted(self.rows.items()):
            kind, name, version, source = key
            tag = f"{name} {version}"
            title = {"android": "Android", "go": "Go", "toolchain": "SDK", "rust": "Rust"}[kind] + " · " + tag
            files = row["files"].copy()
            declaration = row.get("declared", "")
            if kind == "android":
                check(declaration, "missing Android terms: " + tag)
                if not any(f.endswith("LICENSE.txt") for f in files) and all(
                        (x["url"] or "").endswith("/licenses/LICENSE-2.0.txt") for x in declaration):
                    files["Apache License 2.0"] = APACHE
                declaration = "\n".join(x["name"] + "\n" + x["url"] for x in declaration)
                self.android_files(files)
            elif kind == "rust" and not files:
                # Some published crates omit the workspace license. Use only
                # reviewed, pinned upstream texts carried inside the catalog.
                extra = previous["supplements"].get(tag)
                check(extra and extra["declared"] == declaration and extra["crate"] == row["checksum"],
                      "review missing upstream text: " + tag)
                supplements[tag] = extra
                for url, sha in extra["files"].items():
                    data = previous["texts"][sha].encode("utf8")
                    check(url.startswith("https://") and digest(data) == sha, "bad supplement: " + tag)
                    self.blobs[sha] = data
                    files[url] = sha
                if extra.get("note"):
                    declaration += "\n" + extra["note"]
            if source in ("vendor", "../../../vendor/tailscale"):
                title += " (Concord)"
            if kind == "go" and "replacement" in row:
                declaration = " → ".join(" ".join(row["replacement"][k]) for k in ("requested", "target"))
            check(files, "no notice files: " + tag)
            for sha in files.values():
                data = self.blobs[sha]
                check(data.strip() and digest(data) == sha, tag)
                texts[sha] = data.decode("utf8")
            entries.append(dict(title=title, declaration=declaration, files=files))
        check(len({r["title"] for r in entries}) == len(entries), "duplicate catalog entries")
        return dict(schema=1, entries=entries, texts=texts, supplements=supplements)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--variant", choices=("debug", "performance"), default="performance")
    parser.add_argument("--seed", type=Path, default=CATALOG, help="reviewed supplemental texts")
    parser.add_argument("--output", type=Path, help="write a new catalog instead of comparing")
    args = parser.parse_args()
    inv = Inventory()
    path = BUILD / f"outputs/apk/{args.variant}/app-{args.variant}.apk"
    with zipfile.ZipFile(path) as apk, tempfile.TemporaryDirectory() as tmp:
        for abi, target in ABIS.items():
            for engine in ("concord", "kakusu"):
                inv.rust(abi, target, apk, engine)
            for name in ("profile", "concord_tsnet"):
                lib = f"lib/{abi}/lib{name}.so"
                inv.go(apk.read(lib), abi, lib, Path(tmp))
    inv.android(args.variant)
    catalog = inv.catalog(json.loads(args.seed.read_bytes()))
    data = (json.dumps(catalog, sort_keys=True, ensure_ascii=False, indent=2) + "\n").encode()
    if args.output:
        with args.output.open("xb") as stream:
            stream.write(data)
    else:
        check(CATALOG.read_bytes() == data, "notice catalog changed; compare a new --output file")
    print(args.variant, len(catalog["entries"]), "entries;", len(catalog["texts"]), "unique texts")


if __name__ == "__main__":
    main()
