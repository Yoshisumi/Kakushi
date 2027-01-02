#!/usr/bin/env bash
set -euo pipefail
[[ $# == 1 || ( $# == 2 && $2 == --kakusu ) ]] && [[ $1 == /* && $1 != / ]] || {
    echo "Usage: bash concord-build/build.sh /absolute/output [--kakusu]" >&2; exit 2;
}
root=$(cd "$(dirname "$0")/.." && pwd -P)
tools=$HOME/kakushi-tools
out=$1
work=$out/work
export TMPDIR=/tmp/opencode/kakushi
mkdir -p "$TMPDIR"
engine=concord
jni=core_jni
flags=()
if [[ ${2:-} == --kakusu ]]; then
    engine=kakusu
    jni=kakusu_jni
    flags=(--kakusu)
fi
exec 9>"$tools/$engine.lock"
flock 9
python3 "$root/concord-build/stage.py" "${flags[@]}" "$work"
# rust-embed otherwise records the local extraction time of dependency assets.
SOURCE_DATE_EPOCH=$(git --no-replace-objects -C "$root/FlClash/concord" show -s --format=%ct HEAD)
[[ $SOURCE_DATE_EPOCH =~ ^[0-9]+$ ]]
export SOURCE_DATE_EPOCH
src=$work/concord
[[ ! -L $work/bin ]]
mkdir -p "$work/bin"
export ANDROID_NDK_HOME=${ANDROID_NDK_HOME:-${ANDROID_HOME:-$tools/sdk}/ndk/29.0.14206865}
export ANDROID_NDK_ROOT=$ANDROID_NDK_HOME
llvm=$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64
bin=$llvm/bin
h=$tools/concord-host/usr
lib=$h/lib/x86_64-linux-gnu
gcc=$h/lib/gcc/x86_64-linux-gnu/14
ln -sfn "$(command -v git)" "$work/bin/git"
export PATH=$work/bin:$tools/rust-1.100.0/bin:$tools/go-1.27.3/bin:$h/bin:$bin:/usr/bin:/bin
export LD_LIBRARY_PATH=$lib LIBCLANG_PATH=$llvm/lib
export CARGO_HOME=$tools/concord-cargo CARGO_TARGET_DIR=${KAKUSHI_CONCORD_TARGET:-$tools/concord-target}
if [[ $engine == kakusu ]]; then
    export CARGO_TARGET_DIR=${KAKUSHI_KAKUSU_TARGET:-$tools/kakusu-target}
    export CARGO_HOME=${KAKUSHI_KAKUSU_CARGO:-$CARGO_HOME}
    [[ $CARGO_TARGET_DIR != "${KAKUSHI_CONCORD_TARGET:-$tools/concord-target}" ]] || exit 2
fi
[[ $CARGO_TARGET_DIR == /* && $CARGO_TARGET_DIR != / ]] || {
    echo 'Expected an absolute Android Cargo target directory' >&2; exit 2;
}
export XDG_CONFIG_HOME=$tools/concord-config XDG_CACHE_HOME=$tools/concord-cache
export GOCACHE=$tools/concord-go-cache GOPATH=$tools/concord-gopath
export GOMODCACHE=$GOPATH/pkg/mod
export GOENV=off GOTOOLCHAIN=local GOAUTH=off
if [[ ${GOPROXY:-} == off ]]; then
    export GONOPROXY=none
else
    export GOPROXY=https://proxy.golang.org
fi
export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0
export CARGO_BUILD_JOBS=${CARGO_BUILD_JOBS:-2} CMAKE_BUILD_PARALLEL_LEVEL=${CMAKE_BUILD_PARALLEL_LEVEL:-2}
export CARGO_PROFILE_RELEASE_LTO=off CARGO_PROFILE_RELEASE_CODEGEN_UNITS=8
export BORING_BSSL_RUST_CPPLIB=c++_static CONCORD_PRODUCT_NAME=Kakushi
unset RUSTFLAGS CARGO_ENCODED_RUSTFLAGS RUSTC_WRAPPER RUSTC_WORKSPACE_WRAPPER
write_if_changed() {
    cat > "$1.next"
    if cmp -s "$1.next" "$1"; then rm -f "$1.next"; else mv "$1.next" "$1"; fi
}
write_if_changed "$work/bin/cc" <<EOF
#!/bin/sh
exec "$bin/clang" -fuse-ld=lld -B"$lib" -B"$gcc" -L"$lib" -L"$gcc" -isystem "$h/include/x86_64-linux-gnu" -isystem "$h/include" "\$@"
EOF
write_if_changed "$work/bin/go" <<EOF
#!/bin/sh
export GOMAXPROCS=2 GOMEMLIMIT=1350MiB
exec "$tools/go-1.27.3/bin/go" "\$@"
EOF
chmod +x "$work/bin/"{cc,go}
export GO=$work/bin/go
rustc -V
rustfmt -V
go version
cmake --version
build() (
    abi=$1 triple=$2 clang=$bin/${3}24-clang dist=$work/dist/$1
    key=${triple//-/_}
    echo "Building $abi"
    toolchain=$work/$abi.cmake
    if [[ $abi == armeabi-v7a || $abi == x86 ]]; then toolchain=$work/$abi-rustfmt.cmake; fi
    write_if_changed "$toolchain" <<EOF
set(ANDROID_ABI "$abi")
set(ANDROID_PLATFORM "android-24")
include("$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake")
EOF
    cc=$work/bin/${clang##*/}
    write_if_changed "$cc" <<EOF
#!/bin/sh
exec "$clang" -Wno-unused-command-line-argument -Wl,-z,max-page-size=16384 "\$@"
EOF
    chmod +x "$cc"
    export "CC_$key=$cc" "CXX_$key=$clang++" "AR_$key=$bin/llvm-ar"
    export "CARGO_TARGET_${key^^}_LINKER=$cc"
    export "CMAKE_TOOLCHAIN_FILE_$key=$toolchain"
    export "BINDGEN_EXTRA_CLANG_ARGS_$key=--sysroot=$llvm/sysroot --target=${3}24"
    cd "$src"
    cargo run --locked --target host-tuple -p xtask -- dist --target "$triple" --out "$dist" --remap "$root=."
    cd "$work/jni"
    export CONCORD_LIB_DIR=$dist
    export RUSTFLAGS="--remap-path-prefix=$HOME=~ --remap-path-prefix=$root=. --remap-path-prefix=$CARGO_HOME=/cargo --remap-path-prefix=$CARGO_TARGET_DIR=/target"
    cargo build --release --locked --target "$triple"
    mkdir -p "$out/lib/$abi"
    cp "$dist/lib$engine.so" "$dist/libconcord_tsnet.so" "$CARGO_TARGET_DIR/$triple/release/lib$jni.so" "$out/lib/$abi/"
    python3 "$root/concord-build/verify.py" "${flags[@]}" "$out/lib/$abi"
)
build arm64-v8a aarch64-linux-android aarch64-linux-android
build armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi
build x86_64 x86_64-linux-android x86_64-linux-android
build x86 i686-linux-android i686-linux-android
