#!/usr/bin/env bash
set -euo pipefail
[[ $# == 1 && $1 == /* && $1 != / ]] || { echo 'Usage: bash profile/build.sh /absolute/output' >&2; exit 2; }
root=$(cd "$(dirname "$0")/.." && pwd -P)
out=$1
[[ $(realpath -m "$out") == "$out" && "$out/" != "$root/FlClash/"* && "$out/" != "$root/profile/"* ]]
mkdir -p "$out"
work=$(mktemp -d "${out%/*}/profile.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
cd "$root/profile"
export GOWORK=off GOENV=off GOTOOLCHAIN=local
if [[ ${TEST_NATIVE:-0} == 1 ]]; then
    go test -mod=readonly -buildvcs=false ./...
    exit
fi
export CGO_ENABLED=1
if [[ ${HOST_JNI:-0} == 1 ]]; then
    source "$root/tools/host-jni.sh"
    exit
fi
ndk=${ANDROID_NDK_HOME:-${ANDROID_HOME:?set ANDROID_HOME}/ndk/29.0.14206865}
llvm=$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
[[ -x "$llvm/clang" ]] || { echo 'Missing Android NDK r29' >&2; exit 1; }
export GOOS=android GOARM=7
build() {
    echo "Compiling offline profile adapter ($1)"
    [[ ! -L "$out/$1" ]]
    mkdir -p "$out/$1"
    GOARCH=$2 CC="$llvm/${3}24-clang" go build -mod=readonly -buildvcs=false -p "${GO_PARALLEL:-3}" \
        -buildmode=c-shared -trimpath -o "$work/libprofile.so" \
        -ldflags="-s -w -buildid= -extldflags=-Wl,-z,max-page-size=16384" .
    mv "$work/libprofile.so" "$out/$1/"
    python3 "$root/concord-build/verify.py" "$out/$1" --profile-only
}
build arm64-v8a arm64 aarch64-linux-android
build armeabi-v7a arm armv7a-linux-androideabi
build x86_64 amd64 x86_64-linux-android
build x86 386 i686-linux-android
