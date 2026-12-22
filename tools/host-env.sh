#!/usr/bin/env bash
# Optional Linux test environment for a minimal Debian 13 host without gcc
# or g++. Source in a subshell after concord-build/prepare.py [host-tests].
set -eu
tools=$HOME/kakushi-tools
host=$tools/concord-host/usr
dev=$tools/concord-host-tests/usr
llvm=${ANDROID_NDK_HOME:-${ANDROID_HOME:-$tools/sdk}/ndk/29.0.14206865}/toolchains/llvm/prebuilt/linux-x86_64
[[ -x $llvm/bin/clang && -f $dev/include/c++/14/regex && -f $host/include/stdio.h ]] || {
    echo 'Prepare the NDK and the host and host-tests tool sets first.' >&2; return 1;
}
hostbin=$tools/concord-host-tests/bin
mkdir -p "$hostbin"
ln -sfn "$(command -v git)" "$hostbin/git"
for tool in ar ranlib; do ln -sfn "$llvm/bin/llvm-$tool" "$hostbin/$tool"; done
cat > "$hostbin/cc" <<'SH'
#!/bin/sh
set -eu
tools=$HOME/kakushi-tools
llvm=${ANDROID_NDK_HOME:-${ANDROID_HOME:-$tools/sdk}/ndk/29.0.14206865}/toolchains/llvm/prebuilt/linux-x86_64
host=$tools/concord-host/usr
lib=$host/lib/x86_64-linux-gnu
gcc=$host/lib/gcc/x86_64-linux-gnu/14
dev=$tools/concord-host-tests/usr
compiler=clang
set -- -isystem "$host/include/x86_64-linux-gnu" -isystem "$host/include" "$@"
case "$0" in *++|*cxx)
    compiler=clang++
    # C++ wrappers use include_next; putting libc first breaks <regex>.
    set -- -nostdinc++ -isystem "$dev/include/c++/14" -isystem "$dev/include/x86_64-linux-gnu/c++/14" -isystem "$dev/include/c++/14/backward" "$@"
esac
exec "$llvm/bin/$compiler" -Wno-unused-command-line-argument -fuse-ld=lld -B"$lib" -B"$gcc" -L"$lib" -L"$gcc" -L"$dev/lib/gcc/x86_64-linux-gnu/14" "$@"
SH
chmod 700 "$hostbin/cc"
ln -sfn cc "$hostbin/c++"
export PATH=$hostbin:$tools/rust-1.100.0/bin:$tools/go-1.27.3/bin:$host/bin:$llvm/bin:/usr/bin:/bin
export CC=$hostbin/cc CXX=$hostbin/c++ AR=$llvm/bin/llvm-ar RANLIB=$llvm/bin/llvm-ranlib
export LIBCLANG_PATH=$llvm/lib LD_LIBRARY_PATH=$host/lib/x86_64-linux-gnu
export BINDGEN_EXTRA_CLANG_ARGS="-isystem $host/include/x86_64-linux-gnu -isystem $host/include"
export CARGO_HOME=$tools/concord-cargo CARGO_TARGET_DIR=${CARGO_TARGET_DIR:-$tools/concord-host-target}
export CARGO_BUILD_JOBS=${CARGO_BUILD_JOBS:-1} CMAKE_BUILD_PARALLEL_LEVEL=${CMAKE_BUILD_PARALLEL_LEVEL:-1}
export GOENV=off GOTOOLCHAIN=local GOAUTH=off GOCACHE=$tools/concord-go-cache GOPATH=$tools/concord-gopath
export GOMODCACHE=$GOPATH/pkg/mod
export GOMAXPROCS=${GOMAXPROCS:-1} GOMEMLIMIT=${GOMEMLIMIT:-850MiB}
export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0
