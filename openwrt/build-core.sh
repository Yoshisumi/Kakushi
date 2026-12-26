#!/usr/bin/env bash
# Run with the OpenWrt x86/64 SDK and Rust 1.100.0 (including the musl stdlib).
set -euo pipefail
: "${SDK:?OpenWrt SDK}" "${OUT:?absolute build directory}" "${CONCORD:?Concord checkout}"
[[ "$OUT" == /* && "$OUT" != / && "$SDK" == /* && "$CONCORD" == /* ]]
src=$(cd -- "$(dirname -- "$0")" && pwd)
rev=1a5fa60285bc2a864a5cd539c55a81f13b31eba0
[[ $(git -C "$CONCORD" rev-parse HEAD) == "$rev" ]]
mkdir -p "$OUT"
cd "$OUT"
if [[ ! -e ca.pem ]]; then
    curl -fsSL --proto '=https' --retry 3 https://curl.se/ca/cacert-2026-09-25.pem -o ca.pem
fi
echo 'a41b5d356aea97a529fe27e0f7316d2f9d946d75927476cf9cf1b90637d00505  ca.pem' | sha256sum -c -
temp=$(mktemp -d "$OUT/source.XXXXXX")
trap 'rm -rf -- "$temp"' EXIT
python3 -IB "$src/source.py" --snapshot "$temp"
cp ca.pem "$temp/assets/ca-certificates.crt"
# Change the proxy session timer, not tun.udp-timeout. Only the disposable
# OpenWrt source snapshot is patched; Android and the upstream tree stay clean.
python3 -IB - "$temp/crates/tunnel/src/runtime.rs" <<'PY'
from pathlib import Path
import sys
p = Path(sys.argv[1])
text = p.read_text()
old = 'pub const DEFAULT_UDP_TIMEOUT: Duration = Duration::from_secs(60);'
if text.count(old) != 1:
    sys.exit('Unexpected Concord UDP timer; review OpenWrt adaptation')
p.write_text(text.replace(old, '// Kakushi OpenWrt 2026-12-23: retain idle UDP mappings for five minutes.\n' + old.replace('(60)', '(300)')))
PY
if [[ -d core-300 ]]; then
    diff -qr --no-dereference core-300 "$temp"
else
    mv "$temp" core-300
fi
export STAGING_DIR="$SDK/staging_dir"
tc=("$STAGING_DIR"/toolchain-x86_64*musl*)
prefix="$tc/bin/x86_64-openwrt-linux-musl"
export CC_x86_64_unknown_linux_musl="$prefix-gcc" CXX_x86_64_unknown_linux_musl="$prefix-g++"
export AR_x86_64_unknown_linux_musl="$prefix-ar" RANLIB_x86_64_unknown_linux_musl="$prefix-ranlib"
export CARGO_TARGET_X86_64_UNKNOWN_LINUX_MUSL_LINKER="$prefix-gcc"
export CARGO_TARGET_X86_64_UNKNOWN_LINUX_MUSL_RUSTFLAGS="-C target-feature=+crt-static --remap-path-prefix=$OUT=."
export PATH="$tc/bin:$PATH"
export BINDGEN_EXTRA_CLANG_ARGS_x86_64_unknown_linux_musl="--target=x86_64-unknown-linux-musl --sysroot=$tc -isystem $tc/include"
export CFLAGS_x86_64_unknown_linux_musl=-DNDEBUG CXXFLAGS_x86_64_unknown_linux_musl=-DNDEBUG
# Only build the target SSL libraries. Google Benchmark's configure probes
# link standalone C++ executables without Rust's bundled static unwinder.
export CMAKE_TOOLCHAIN_FILE_x86_64_unknown_linux_musl="$OUT/openwrt.cmake"
cat > "$CMAKE_TOOLCHAIN_FILE_x86_64_unknown_linux_musl" <<EOF
set(CMAKE_SYSTEM_NAME Linux)
set(CMAKE_SYSTEM_PROCESSOR x86_64)
set(CMAKE_C_COMPILER "$prefix-gcc")
set(CMAKE_CXX_COMPILER "$prefix-g++")
set(CMAKE_ASM_COMPILER "$prefix-gcc")
set(BUILD_TESTING OFF CACHE BOOL "Build only target libraries" FORCE)
EOF
export CARGO_PROFILE_RELEASE_LTO=off CARGO_PROFILE_RELEASE_CODEGEN_UNITS=8
export CARGO_TARGET_DIR="$OUT/target" SOURCE_DATE_EPOCH=1797328438
# No dlopen of the optional Go/Tailscale sidecar in a static musl executable.
export GO=/bin/false
cd core-300
cargo build --release --locked --target x86_64-unknown-linux-musl -p concord-desktop
bin="$CARGO_TARGET_DIR/x86_64-unknown-linux-musl/release/concord"
file "$bin"
if readelf -lWd "$bin" | grep -E 'INTERP|NEEDED'; then exit 1; fi
install -m 755 "$bin" "$OUT/concord"
