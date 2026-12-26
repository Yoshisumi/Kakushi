#!/usr/bin/env bash
# Build on Linux x86_64. See README.md for the toolchain and pinned inputs.
set -euo pipefail
umask 022
src=$(cd -- "$(dirname -- "$0")" && pwd)
source "$src/target.sh"
: "${OUT:?absolute output directory}" "${CONCORD:?pinned Concord checkout}"
[[ $OUT == /* && $OUT != / ]]
mkdir -p "$OUT"
export OUT CONCORD
cd "$OUT"
if [[ ! -e zashboard.zip ]]; then
    curl -fsSL --proto '=https' --proto-redir '=https' --retry 3 \
        https://github.com/Zephyruso/zashboard/releases/download/v3.30.0/dist-no-fonts.zip -o zashboard.zip
fi
echo 'ec794e7c4daf4c839ecbc0a1292fdaf7bc7a6e3e4a4ce284db2b32379145c278  zashboard.zip' | sha256sum -c -
if [[ ! -e Zashboard.LICENSE ]]; then
    curl -fsSL --proto '=https' --proto-redir '=https' --retry 3 \
        https://raw.githubusercontent.com/Zephyruso/zashboard/v3.30.0/LICENSE -o Zashboard.LICENSE
fi
echo 'ffc390eec51f16b58506b1a42c99fe0cd9ffea1e3081aab443100fd8c20182d9  Zashboard.LICENSE' | sha256sum -c -
bash "$src/build-core.sh"
cd "$src/manager"
export CGO_ENABLED=0 GOOS=linux
go build -mod=readonly -buildvcs=false -trimpath -ldflags="-s -w -buildid=" -o "$OUT/manager" .
python3 -IB "$src/licenses.py"
bash "$src/package.sh"
cd "$OUT"
for pkg in luci-app-kakushi-0.2.1-r1.apk "luci-app-kakushi_0.2.1-r1_${arch}.ipk"; do
    sha256sum "$pkg" > "$pkg.sha256"
done
