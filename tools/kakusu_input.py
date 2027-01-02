"""Verified Android input for the second core; never take local edits from Kakusu/."""
from pathlib import Path
from functools import cache
import hashlib
import io
import re
import tarfile

BASE = Path(__file__).resolve().parents[1] / "concord-build/kakusu"
PREFIX = "kakusu-0.1.0-alpha-r1-source"
DIGEST = "4a77f8f0ace3c1c68a864bec283214e412ae204c9416428b0ab4b2edd3ae4e8e"


@cache
def files():
    archive = (BASE / (PREFIX + ".tar.gz")).read_bytes()
    if hashlib.sha256(archive).hexdigest() != DIGEST:
        raise SystemExit("Unexpected Kakusu source archive")
    result = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r:gz") as tar:
        for item in tar:
            if item.isdir():
                continue
            root, sep, name = item.name.partition("/")
            if (not item.isfile() or root != PREFIX or not sep or not name.isascii()
                    or set(name.split("/")) & {"", ".", "..", ".git"} or name in result):
                raise SystemExit("Unexpected Kakusu source entry")
            result[name] = (tar.extractfile(item).read(), item.mode & 0o755)
    for notice in ("LICENSE", "THIRD_PARTY_NOTICES.md"):
        if result[notice][0] != (BASE / notice).read_bytes():
            raise SystemExit("Kakusu notices do not match the verified source")
    return result


def snapshot(dest):
    for name, (data, mode) in files().items():
        path = dest / name
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("xb") as out:
            out.write(data)
        path.chmod(mode)


def isolate(src, jni, patch):
    # Give the JNI library its own DT_NEEDED, class and C exports. Preflight
    # uses dlsym on the chosen local handle and never initializes either JNI.
    patch(src / "bins/android/Cargo.toml", 'name = "concord"', 'name = "kakusu"', 'name = "kakusu"')
    patch(jni / "Cargo.toml", "[lib]", '[lib]\nname = "kakusu_jni"', 'name = "kakusu_jni"')
    patch(jni / "src/concord.rs", '#[link(name = "concord")]', '#[link(name = "kakusu")]',
          '#[link(name = "kakusu")]')
    for location, count in (("bins/android", 2), ("crates/ffi", 6)):
        path = src / location / "src/abi.rs"
        text, found = re.subn(r'#\[unsafe\(no_mangle\)\]\n(pub (?:unsafe )?extern "C" fn concord_(\w+)\()',
                              r'#[unsafe(export_name = "kakusu_\2")]\n\1', path.read_text())
        if found != count:
            raise SystemExit("Review Kakusu C exports")
        path.write_text(text)
    path = jni / "src/concord.rs"
    text, count = re.subn(r'    pub fn concord_(\w+)\(', r'    #[link_name = "kakusu_\1"]\n\g<0>',
                          path.read_text())
    if count != 6:
        raise SystemExit("Review Kakusu JNI imports")
    path.write_text(text)
    glue = jni / "src/glue.rs"
    glue.write_text(glue.read_text().replace("kakushi.ConcordNative", "kakushi.KakusuNative"))
