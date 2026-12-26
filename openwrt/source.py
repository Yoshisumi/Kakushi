#!/usr/bin/env python3
"""Use Kakushi's pinned, filtered Concord Git pack without Android inputs."""
import argparse
import os
from pathlib import Path
import sys

project = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(project / "tools"))
import sources

pin = "FlClash/concord"
sources.PINS = {pin: sources.PINS[pin]}
sources.PREFIX = "Kakushi-OpenWrt-0.2.2-r1"
sources.FILES = (
    "LICENSE", "tools/sources.py", "tools/dependency-notices.py", "docs/dependency-notices.json",
    *("openwrt/" + path for path in """
        README.md NOTICE.md Nikki.LICENSE source.py licenses.py build.sh build-core.sh package.sh target.sh
        manager/go.mod manager/go.sum packaging/README.md packaging/keep
        packaging/start packaging/stop packaging/removed root/etc/config/kakushi
        root/etc/init.d/kakushi root/usr/share/luci/menu.d/luci-app-kakushi.json
        root/usr/share/rpcd/acl.d/luci-app-kakushi.json
        root/www/luci-static/resources/view/kakushi.js tests/router.py tests/ui.js tests/full-ui.js tests/devices-ui.js tests/full-router.py tests/core-smoke.py tests/AndroidPeer.java
    """.split()),
)
sources.TREES = {"openwrt/manager": {".go"}, "openwrt/po": {".po"},
                 "openwrt/panel-notices": {".txt"},
                 "openwrt/full": {"", ".ut", ".uc", ".js", ".sh", ".json", ".nft", ".yaml", ".kakushi"}}

parser = argparse.ArgumentParser(description=__doc__)
mode = parser.add_mutually_exclusive_group()
mode.add_argument("--archive", type=Path)
mode.add_argument("--snapshot", type=Path)
args = parser.parse_args()
if args.snapshot:
    checkout = Path(os.environ.get("CONCORD", project / pin)).resolve()
    if checkout.parts[-2:] != ("FlClash", "concord"):
        sys.exit("Expected CONCORD to end in /FlClash/concord")
    sources.ROOT = checkout.parents[1]
    sources.snapshot(pin, args.snapshot.resolve())
elif args.archive:
    for path in (project / "openwrt/full").rglob("*"):
        if path.is_file() and path.suffix not in sources.TREES["openwrt/full"]:
            sys.exit(f"Unlisted package input: {path}")
    sources.archive(args.archive.resolve())
else:
    (project / "FlClash").mkdir(exist_ok=True)
    sources.prepare()
