#!/usr/bin/env bash
# Build OpenWrt opkg and APKv3 packages from one staged filesystem per ABI.
set -euo pipefail
export LC_ALL=C
umask 022

: "${OUT:?absolute directory containing concord, manager, zashboard.zip and licenses/}"
[[ $OUT == /* && $OUT != / && -d $OUT ]] || { echo "Invalid OUT" >&2; exit 1; }
src=$(cd -- "$(dirname -- "$0")" && pwd)
name=luci-app-kakushi
version=0.2.2-r1
source "$src/target.sh"
package=$name-$version.apk
ipk=${name}_${version}_${arch}.ipk
depends='luci-base rpcd rpcd-mod-ucode procd uci ca-bundle ip-full nftables-json kmod-nft-fib kmod-nft-tproxy kmod-nft-socket kmod-inet-diag kmod-tun kmod-dummy firewall4 curl yq'
description='Kakushi for OpenWrt: LuCI interface and Concord LAN proxy manager'
maintainer='Yoshisumi Ao'
license=GPL-3.0-only
apk=${APK:-apk}
export SOURCE_DATE_EPOCH=${SOURCE_DATE_EPOCH:-1797328438}
[[ $SOURCE_DATE_EPOCH =~ ^[0-9]+$ ]] || { echo "Invalid SOURCE_DATE_EPOCH" >&2; exit 1; }

for file in concord manager zashboard.zip; do
    [[ -f $OUT/$file && -s $OUT/$file ]] || { echo "Missing or empty: $file" >&2; exit 1; }
done
case "$cpu" in
    x86_64) machine='Advanced Micro Devices X86-64' ;;
    aarch64) machine=AArch64 ;;
    arm) machine=ARM ;;
esac
for file in concord manager; do
    header=$(readelf -h "$OUT/$file")
    [[ $(awk -F ': *' '/Machine:/ {print $2}' <<<"$header") == "$machine" ]] ||
        { echo "$file: wrong machine for $arch" >&2; exit 1; }
    if [[ $cpu == arm && $file == concord && $header != *hard-float* ]]; then
        echo "Expected ARM hard-float Concord" >&2; exit 1
    fi
done
licenses=$OUT/licenses
[[ -d $licenses && -n $(find "$licenses" -type f -print -quit) ]] ||
    { echo "Missing or empty: licenses/" >&2; exit 1; }
[[ -z $(find "$licenses" ! -type d ! -type f -print -quit) ]] ||
    { echo "licenses/ must contain only regular files and directories" >&2; exit 1; }
for notice in {Nikki,Kakushi,Concord,Go,yaml,Zashboard,go-qrcode}.LICENSE Go.PATENTS yaml.NOTICE \
    NOTICE.md Concord.NOTICES.md rust-dependencies.json panel/THIRD_PARTY_NOTICES.md \
    panel/{SOURCES,three.LICENSE,vue.LICENSE,echarts.LICENSE,echarts.NOTICE}.txt; do
    [[ -s $licenses/$notice ]] || { echo "Missing notice: $notice" >&2; exit 1; }
done

work=$(mktemp -d "$OUT/.package.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
root=$work/root
scripts=$src/packaging
conf=/etc/config/kakushi
share=$root/usr/share/kakushi
mkdir -p "$root/usr/lib/lua/luci/i18n" "$share/licenses"
cp -R "$src/full/." "$root/"
install -m 0644 "$src/full/etc/config/kakushi" "$share/defaults"
for po in "$src"/po/*.po; do
    lang=$(basename "$po" .po | tr 'A-Z_' 'a-z-')
    case "$lang" in zh-hans) lang=zh-cn;; zh-hant) lang=zh-tw;; esac
    po2lmo "$po" "$root/usr/lib/lua/luci/i18n/kakushi.$lang.lmo"
done
cp -R "$licenses/." "$share/licenses/"
install -m 0644 "$OUT/zashboard.zip" "$share/"
install -Dm 0755 "$OUT/manager" "$root/usr/libexec/kakushi/manager"
install -m 0755 "$OUT/concord" "$root/usr/libexec/kakushi/"

# Keep manager-owned data in sysupgrade backups, outside both package payloads.
install -Dm 0644 "$scripts/keep" "$root/lib/upgrade/keep.d/$name"
find "$root" -type d -exec chmod 0755 {} +
find "$root" -type f -exec chmod 0644 {} +
chmod 0755 "$root/etc/init.d/"{kakushi,kakushi-pair} "$root/usr/libexec/kakushi/"{concord,manager}
chmod 0755 "$root/etc/kakushi/scripts/"*.sh "$root/etc/hotplug.d/net/90-kakushi"
chmod 0700 "$root/etc/kakushi"
chmod 0600 "$root/etc/config/kakushi" "$root/etc/kakushi/mixin.yaml"

# OpenWrt 24.10 scripts/ipkg-build uses three gzip-compressed GNU tar archives.
# Build the data member before adding apk-specific files under /lib/apk.
archive() {
    local dir=$1
    shift
    tar --format=gnu --numeric-owner --owner=0 --group=0 --sort=name \
        --mtime="@$SOURCE_DATE_EPOCH" -C "$dir" -cf - "$@" | gzip -n
}
control=$work/control
mkdir "$control"
archive "$root" . > "$work/data.tar.gz"
size=$(gzip -dc "$work/data.tar.gz" | wc -c)
cat > "$control/control" <<EOF
Package: $name
Version: $version
Depends: ${depends// /, }
SourceName: $name
License: $license
Section: luci
SourceDateEpoch: $SOURCE_DATE_EPOCH
Maintainer: $maintainer
Architecture: $arch
Installed-Size: $size
Description: $description
EOF
printf '%s\n' "$conf" /etc/kakushi/mixin.yaml > "$control/conffiles"
install -m 0755 "$scripts/start" "$control/postinst"
install -m 0755 "$scripts/stop" "$control/prerm"
install -m 0755 "$scripts/removed" "$control/postrm"
archive "$control" . > "$work/control.tar.gz"
printf '2.0\n' > "$work/debian-binary"
archive "$work" ./debian-binary ./data.tar.gz ./control.tar.gz > "$work/$ipk"

# OpenWrt 25.12 include/package-pack.mk generates these APK metadata files.
meta=$root/lib/apk/packages/$name
mkdir -p "$root/lib/apk/packages"
(cd "$root" && find . -type f,l -printf '/%P\n' | sort) > "$work/list"
mv "$work/list" "$meta.list"
printf '%s\n' "$conf" /etc/kakushi/mixin.yaml /etc/kakushi/ > "$meta.conffiles"
hash=$(sha256sum < "$root$conf")
printf '%s %s\n' "$conf" "${hash%% *}" > "$meta.conffiles_static"
hash=$(sha256sum < "$root/etc/kakushi/mixin.yaml")
printf '%s %s\n' /etc/kakushi/mixin.yaml "${hash%% *}" >> "$meta.conffiles_static"

find "$root" -exec touch -h -d "@$SOURCE_DATE_EPOCH" {} +

# Static apk ignores fakeroot's LD_PRELOAD. Map the builder to root for mkpkg
# only, so the archive never gives the build account ownership on the router.
prefix=()
if (( EUID != 0 )); then
    prefix=(unshare -Urnm)
fi
"${prefix[@]}" "$apk" mkpkg \
    --info "name:$name" --info "version:$version" --info "arch:$arch" \
    --info "description:$description" --info "origin:$name" \
    --info "maintainer:$maintainer" --info "license:$license" --info "depends:$depends" \
    --script "post-install:$scripts/start" \
    --script "pre-upgrade:$scripts/stop" --script "post-upgrade:$scripts/start" \
    --script "pre-deinstall:$scripts/stop" --script "post-deinstall:$scripts/removed" \
    --files "$root" --output "$work/$package"
"$apk" --allow-untrusted verify "$work/$package"
mv -fT "$work/$package" "$OUT/$package"
mv -fT "$work/$ipk" "$OUT/$ipk"
printf '%s\n' "$OUT/$package" "$OUT/$ipk"
