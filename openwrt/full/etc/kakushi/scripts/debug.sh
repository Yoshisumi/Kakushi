#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-only
# Adapted from OpenWrt-nikki nikki/files/scripts/debug.sh (2026.12.12),
# Joseph Mory and OpenWrt-nikki contributors.
# Modified for Kakushi / Concord by 吉住あお, 2026-12-23.

set +x
. "$IPKG_INSTROOT/etc/kakushi/scripts/include.sh"

# Collect only fixed fields and counts. Configuration, command lines, raw
# firewall rules, addresses, logs and panel URLs must never enter debug.log.
present() {
	if [ -f "$1" ]; then echo yes; else echo no; fi
}

echo '# Kakushi Debug Info'
echo '## System'
uname -srm
echo '## Application'
if command -v opkg >/dev/null; then
	opkg list-installed luci-app-kakushi | awk '$1 == "luci-app-kakushi" {print $1, $3}'
elif command -v apk >/dev/null; then
	apk list -I luci-app-kakushi | awk '/^luci-app-kakushi-/ {print $1}'
fi
echo 'Concord 1a5fa60'
echo '## Service'
pid=$(cat "$PID_FILE_PATH" 2>/dev/null)
case "$pid" in
	''|*[!0-9]*|0*) running=no ;;
	*) if [ -d "/proc/$pid" ]; then running=yes; else running=no; fi ;;
esac
echo "Running: $running"
echo "Paused: $(present "$TEMP_DIR/paused")"
echo "Hijack flag: $(present "$HIJACKED_FLAG_PATH")"
echo "Startup profile present: $(present "$RUN_PROFILE_PATH")"
echo "Dashboard file present: $(present "$TEMP_DIR/dashboard")"
echo '## Routing'
for family in 4 6; do
	count=$(ip "-$family" rule list 2>/dev/null | wc -l)
	echo "IPv$family rules: $count"
	for mode in tproxy tun; do
		table=$(uci -q get "kakushi.routing.${mode}_route_table")
		case "$table" in ''|*[!0-9]*) continue ;; esac
		count=$(ip "-$family" route list table "$table" 2>/dev/null | wc -l)
		echo "IPv$family $mode routes: $count"
	done
done
if nft list table inet kakushi >/dev/null 2>&1; then
	echo 'Kakushi nftables table: present'
else
	echo 'Kakushi nftables table: unavailable'
fi
