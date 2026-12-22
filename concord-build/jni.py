"""Adapt the pinned Android callback bridge identically on Linux and Android."""
from pathlib import Path
import sys


sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
from sources import PINS, read

upstream = Path(__file__).resolve().parents[1] / "FlClash"
stage = Path(sys.argv[1]).resolve()
revision = PINS["FlClash"][1]
dest = stage / "src/glue.rs"
if (upstream.resolve() in dest.parents or (stage / ".git").exists()
        or dest.resolve() != dest or not dest.is_file() or dest.stat().st_nlink != 1):
    raise SystemExit("expected a staged JNI crate")

source = read(upstream, "cat-file", "blob", f"{revision}:android/core/jni/src/glue.rs").decode()
source = source.replace("com.follow.clash.core.mobile.Mobile", "app.yoshisumi.kakushi.ConcordNative")
source = source.replace("com.follow.clash.core.", "app.yoshisumi.kakushi.")

# A JNI_ERR lets the VM unload this library. Return it only before starting
# Concord's process-lifetime threads, never while they may call into the glue.
for before, after in [
    ("""    let _ = catch_unwind(|| {
        let vm = unsafe { JavaVM::from_raw(vm) };""",
     """    let cached = catch_unwind(|| {
        let vm = unsafe { JavaVM::from_raw(vm) };"""),
    ("let cached = vm.attach_current_thread(|env| {", "vm.attach_current_thread(|env| {"),
    ("""        });
        if let Err(err) = cached {
            logcat::error(&format!("JNI_OnLoad: {err}"));
        }""",
     """        })
    });
    if !matches!(cached, Ok(Ok(()))) {
        logcat::error("JNI callback interface unavailable");
        return jni::sys::JNI_ERR;
    }
    let _ = catch_unwind(|| {"""),
]:
    if source.count(before) != 1:
        raise SystemExit("review the JNI_OnLoad adaptation")
    source = source.replace(before, after)
if dest.read_text() != source:
    dest.write_text(source)
