#!/usr/bin/env bash
set -euo pipefail
[[ $# == 1 && $1 == /* && $1 != / ]]
root=$(cd "$(dirname "$0")/.." && pwd -P)
out=$1
ndk=${ANDROID_NDK_HOME:-${ANDROID_HOME:?set ANDROID_HOME}/ndk/29.0.14206865}
bin=$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
build() {
    mkdir -p "$out/$1"
    "$bin/${2}24-clang" -std=gnu11 -O2 -Wall -Wextra -Werror -shared -fPIC -fvisibility=hidden \
        -fstack-protector-strong -D_FORTIFY_SOURCE=2 -Wl,-soname,libroute.so,-z,max-page-size=16384,-z,relro,-z,now,-z,defs \
        "$root/native/route_host.c" -o "$out/$1/libroute.so"
}
build arm64-v8a aarch64-linux-android
build armeabi-v7a armv7a-linux-androideabi
build x86_64 x86_64-linux-android
build x86 i686-linux-android
