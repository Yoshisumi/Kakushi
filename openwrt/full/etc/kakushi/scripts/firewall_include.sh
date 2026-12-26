#!/bin/sh
(
	. "$IPKG_INSTROOT/etc/kakushi/scripts/include.sh"
	[ -f "$HIJACKED_FLAG_PATH" ] || exit 0
	. "$SH_DIR/network.sh"
	_kn_locked _kn_fw_reload
)
