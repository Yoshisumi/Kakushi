#!/usr/bin/env python3
"""Collect the musl dependency tree, using the project's reviewed license supplements."""
from pathlib import Path
import json
import os
import runpy
import shutil
import subprocess
import tomllib
import zipfile


project = Path(__file__).resolve().parents[1]
out = Path(os.environ["OUT"]).resolve()
core = out / "core-pin"
dest = out / "licenses"
dest.mkdir(exist_ok=True)
inventory = runpy.run_path(str(project / "tools/dependency-notices.py"))["Inventory"]()
seed = json.loads((project / "docs/dependency-notices.json").read_text())
registry = Path(os.environ.get("CARGO_HOME", Path.home() / ".cargo")) / "registry/src"
locked = {(p["name"], p["version"]): p for p in tomllib.loads((core / "Cargo.lock").read_text())["package"]}
lines = subprocess.check_output([
    "cargo", "tree", "--locked", "--target", os.environ.get("KAKUSHI_RUST_TARGET", "x86_64-unknown-linux-musl"),
    "--prefix", "none", "-p", "concord-desktop", "-e", "normal,no-proc-macro", "--format", "{p}",
], cwd=core, text=True)
for name, version in sorted({tuple(line.split()[:2]) for line in lines.splitlines()}):
    version = version.removeprefix("v")
    pkg = locked[name, version]
    if name.startswith("concord-") and "source" not in pkg:
        continue
    if "checksum" in pkg:
        src, = registry.glob(f"index.crates.io-*/{name}-{version}")
    else:
        src = core / "vendor" / name
    meta = tomllib.loads((src / "Cargo.toml").read_text())["package"]
    if meta["name"] != name or meta["version"] != version:
        raise RuntimeError(name)
    row = inventory.add("rust", name, version, source="registry" if "checksum" in pkg else "vendor",
                        declared=meta.get("license"), checksum=pkg.get("checksum"))
    inventory.scan(row, src)
    for crate, license_path in [("boring-sys", "deps/boringssl/LICENSE"), ("rquickjs-sys", "quickjs/LICENSE")]:
        if name == crate:
            inventory.put(row, license_path, (src / license_path).read_bytes())
    if not row["files"] and f"{name} {version}" not in seed["supplements"]:
        print("Missing license:", name, version, meta.get("license"))
catalog = inventory.catalog(seed)
(dest / "rust-dependencies.json").write_text(json.dumps(catalog, ensure_ascii=False, indent=2, sort_keys=True) + "\n")
print("Rust dependencies:", len(catalog["entries"]))
manager = project / "openwrt/manager"
goroot = Path(subprocess.check_output(["go", "env", "GOROOT"], cwd=manager, text=True).strip())
yaml = Path(subprocess.check_output(["go", "list", "-mod=readonly", "-f", "{{.Dir}}", "gopkg.in/yaml.v3"],
                                    cwd=manager, text=True).strip())
qr = Path(subprocess.check_output(["go", "list", "-mod=readonly", "-f", "{{.Dir}}", "github.com/skip2/go-qrcode"],
                                  cwd=manager, text=True).strip())
for path, filename in [
    (qr / "LICENSE", "go-qrcode.LICENSE"),
    (project / "openwrt/Nikki.LICENSE", "Nikki.LICENSE"),
    (project / "LICENSE", "Kakushi.LICENSE"), (core / "LICENSE", "Concord.LICENSE"),
    (core / "THIRD_PARTY_NOTICES.md", "Concord.NOTICES.md"), (goroot / "LICENSE", "Go.LICENSE"),
    (goroot / "PATENTS", "Go.PATENTS"), (yaml / "LICENSE", "yaml.LICENSE"), (yaml / "NOTICE", "yaml.NOTICE"),
    (project / "openwrt/NOTICE.md", "NOTICE.md"), (out / "Zashboard.LICENSE", "Zashboard.LICENSE")
]:
    shutil.copyfile(path, dest / filename)
panel = dest / "panel"
panel.mkdir(exist_ok=True)
for path in (project / "openwrt/panel-notices").glob("*.txt"):
    shutil.copyfile(path, panel / path.name)
with zipfile.ZipFile(out / "zashboard.zip") as bundle:
    (panel / "THIRD_PARTY_NOTICES.md").write_bytes(bundle.read("dist/THIRD_PARTY_NOTICES.md"))
