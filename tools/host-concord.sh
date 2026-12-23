#!/usr/bin/env bash
# Exercise the Android C ABI, the actual JNI callbacks and the Android RPC
# capability set from a Linux JDK. Does not touch the Android library output.
set -euo pipefail
[[ $(uname -sm) == 'Linux x86_64' && $# == 1 && $1 == /* && $1 != / ]] || {
    echo 'Usage: bash tools/host-concord.sh /absolute/host/lib' >&2; exit 2;
}
root=$(cd "$(dirname "$0")/.." && pwd -P)
out=$1
work=${KAKUSHI_CONCORD_WORK:-${out%/*}/concord-work}
[[ $work == /* && $work != / && ! -L $work && ! -e $work/concord/.git ]]
mkdir -p "$out" "$work"
exec 9>"$work/host.lock"
flock 9
export CONCORD_PRODUCT_NAME=Kakushi CARGO_BUILD_JOBS=${CARGO_BUILD_JOBS:-2}
export CARGO_TARGET_DIR=${CARGO_TARGET_DIR:-$work/target}
export CARGO_PROFILE_DEV_DEBUG=0
[[ $CARGO_TARGET_DIR == /* ]]
# Work from the same immutable input and policy as the signed Android build.
python3 "$root/concord-build/stage.py" --host "$work"
(
    cd "$work/concord"
    cargo test --locked -p concord-dns -p concord-group -p concord-engine -p concord-tunnel --lib kakushi_ --no-fail-fast
    cargo build --locked -p concord-android -p concord-desktop
)
cp "$CARGO_TARGET_DIR/debug/"{libconcord.so,concord} "$out/"
export CONCORD_LIB_DIR=$out

# Compile the real glue on Linux. Only the Android log sink and the target
# gating are platform specific. JNI symbol names mirror the APK's build.
(
    cd "$work/host-jni"
    cargo rustc --locked --lib -- -C 'link-arg=-Wl,-rpath,$ORIGIN'
)
cp "$CARGO_TARGET_DIR/debug/libcore_jni.so" "$out/"
"${CC:-cc}" -O2 -Wall -Werror -shared -fPIC -I"${JAVA_HOME:?set JAVA_HOME}/include" \
    -I"$JAVA_HOME/include/linux" "$root/tools/test-packets.c" -o "$out/libtest_packets.so"
timeout 25 "$JAVA_HOME/bin/java" -Xmx96m -XX:ActiveProcessorCount=1 -cp "$root/tools" \
    --source 17 "$root/tools/CallbackLoadCheck.java" "$out/libcore_jni.so"
