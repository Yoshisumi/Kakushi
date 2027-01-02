"""Honor dns.fake-ip-disable-mapping in the staged Concord resolver."""
from pathlib import Path
import sys


HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE.parent / "tools"))
from sources import PINS, read
import kakusu_input as fork

source = (HERE.parent / "FlClash/concord").resolve()
revision = PINS["FlClash/concord"][1]
stage = Path(sys.argv[1]).absolute()
if (stage.resolve() != stage or stage.is_relative_to(source)
        or (stage / ".git").exists() or (stage / ".git").is_symlink()):
    raise SystemExit("expected a staged Concord source tree, not a checkout")
changes = {}


def patch(relative, edits):
    dest = stage / relative
    if dest.resolve() != dest or not dest.is_file() or dest.stat().st_nlink != 1:
        raise SystemExit(f"unsafe source path: {relative}")
    original = (fork.files()[relative][0] if "--kakusu" in sys.argv else
                read(source, "cat-file", "blob", f"{revision}:{relative}"))
    text = original.decode()
    for old, new in edits:
        if text.count(old) != 1:
            raise SystemExit(f"review the fake IP mapping adaptation of {relative}: {old!r}")
        text = text.replace(old, new)
    current = dest.read_bytes()
    if current != text.encode():
        if current != original:
            raise SystemExit(f"unexpected staged source: {relative}")
        changes[dest] = text


def after(anchor, addition):
    return anchor, anchor + "\n" + addition


patch("crates/config/src/keys.rs", [
    after('    "fake-ip-ttl",', '    "fake-ip-disable-mapping",'),
    after('        "fake-ip-ttl": 1,', '        "fake-ip-disable-mapping": false,'),
])
patch("crates/config/src/dns.rs", [
    after("    pub fake_ip_ttl: u32,", "    pub fake_ip_disable_mapping: bool,"),
    after('            fake_ip_ttl: f.loose("fake-ip-ttl", default_number(&defaults, "fake-ip-ttl"))?,',
          '            fake_ip_disable_mapping: f.boolean("fake-ip-disable-mapping")?,'),
])
patch("crates/config/tests/tiers.rs", [
    after('    ("dns.fake-ip-ttl", "dns: {fake-ip-ttl: 5}"),', """    (
        "dns.fake-ip-disable-mapping",
        "dns: {fake-ip-disable-mapping: true}",
    ),"""),
])

# The tunnel also gates fake IP reverse lookups on mapping_enabled(). Preserve
# the mode and both pools, skipping only the optional real-address cache.
patch("crates/dns/src/build.rs", [
    after("            enhancer.pool6 = v6.map(|r| pool(r, old6)).transpose()?;", """            if config.fake_ip_disable_mapping {
                return Ok(enhancer);
            }"""),
])
tests = (HERE / "fake-tests.rs").read_text(encoding="ascii")
patch("crates/dns/src/tests/hardening.rs", [
    after("use crate::plain::exchange_datagram;\n", tests.rstrip()),
])

for dest, text in changes.items():
    dest.write_text(text)
