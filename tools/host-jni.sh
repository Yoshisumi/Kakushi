#!/usr/bin/env bash
# Sourced by HOST_JNI=1 bash profile/build.sh "$PWD/app/build/host/lib".
# Build the same byte-array JNI with a JDK and a Linux host C compiler.
set -euo pipefail
[[ $PWD == "$root/profile" && -f bridge.go && -d $work && -d $out ]]
[[ $(uname -sm) == 'Linux x86_64' ]]
export CGO_CFLAGS="-I${JAVA_HOME:?set JAVA_HOME}/include -I$JAVA_HOME/include/linux"
if ! command -v "${CC:-cc}" >/dev/null; then
    h=$HOME/kakushi-tools/concord-host/usr
    bin=${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/29.0.14206865}/toolchains/llvm/prebuilt/linux-x86_64/bin
    lib=$h/lib/x86_64-linux-gnu
    gcc=$h/lib/gcc/x86_64-linux-gnu/14
    export PATH=$bin:$PATH CC=$work/host-cc AR=$bin/llvm-ar
    cat > "$CC" <<EOF
#!/bin/sh
exec "$bin/clang" -Wno-unused-command-line-argument -fuse-ld=lld -B"$lib" -B"$gcc" -L"$lib" -L"$gcc" -isystem "$h/include/x86_64-linux-gnu" -isystem "$h/include" "\$@"
EOF
    chmod 700 "$CC"
fi
export GOOS=linux GOARCH=amd64 CGO_ENABLED=1 GOMAXPROCS=${GOMAXPROCS:-2}
go build -mod=readonly -buildvcs=false -p 2 -buildmode=c-shared -tags hostjni \
    -ldflags="-s -w" -trimpath -o "$work/libprofile.so" .
mv "$work/libprofile.so" "$out/"
