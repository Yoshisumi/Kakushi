#!/bin/sh
# Sourced after functions.sh and include.sh. Only init starts/stops interception.
# Hotplug and fw4 may repair an existing generation, never start another one.
_kn_dir="$TEMP_DIR/network"
_kn_ip=ip
[ ! -x /usr/libexec/ip-full ] || _kn_ip=/usr/libexec/ip-full

_kn_locked() (
	umask 077
	mkdir -p "$TEMP_DIR" || exit 1
	exec 8>"$TEMP_DIR/network.lock" || exit 1
	flock 8 || exit 1
	"$@" 2>/dev/null
)

_kn_enabled() {
	local core_only proxy_enabled
	config_get_bool core_only config core_only 0
	config_get_bool proxy_enabled proxy enabled 0
	[ "$core_only" = 0 ] && [ "$proxy_enabled" = 1 ]
}

_kn_owner() {
	read -r owner < "$_kn_dir/owner" || return 1
	case "$owner" in ''|*[!0-9a-f]*) return 1;; esac
	[ "${#owner}" = 32 ]
}

_kn_active() {
	[ -f "$HIJACKED_FLAG_PATH" ] && _kn_owner &&
		nft list chain inet kakushi "owner_$owner" >/dev/null
}

_kn_available() {
	local tables
	tables=$(nft list tables) || return 1
	! printf '%s\n' "$tables" | grep -Eq '^table (ip|ip6|inet) (nikki|kakushi)$'
}

_kn_core() {
	ubus call service list '{"name":"kakushi"}' |
		jsonfilter -q -e '@.kakushi.instances.core.pid'
}

# Verify ownership, not just port availability. /proc/<pid>/net is shared
# across the namespace, so intersect the socket inodes with Concord's FDs.
_kn_ready() {
	local pid proc
	pid=$(_kn_core) || return 1
	case "$pid" in ''|*[!0-9]*) return 1;; esac
	proc="/proc/$pid"
	[ -d "$proc/fd" ] || return 1
	if [ "$tun" != - ]; then
		"$_kn_ip" -j link show dev "$tun" |
			jsonfilter -q -e "@[@['flags'][@='UP']]" >/dev/null || return 1
		grep -hs '^iff:' "$proc"/fdinfo/* | awk -v d="$tun" '$2 == d { ok=1 } END { exit !ok }' || return 1
	fi
	ls -l "$proc/fd" | awk -v tcp="$tcp" -v udp="$udp" -v dns="$dns" '
		FILENAME == "-" {
			if ($NF ~ /^socket:\[[0-9]+\]$/) own[substr($NF,9,length($NF)-9)] = 1
			next
		}
		$10 in own {
			split($2,addr,":")
			if (FILENAME ~ /tcp6?$/ && $4 == "0A") t[addr[2]]=1
			if (FILENAME ~ /udp6?$/ && $4 == "07") u[addr[2]]=1
		}
		END {
			d=sprintf("%04X",dns)
			exit ((tcp && !t[sprintf("%04X",tcp)]) || (udp && !u[sprintf("%04X",udp)]) || (dns && !(t[d] && u[d])))
		}' - "$proc"/net/tcp* "$proc"/net/udp* || return 1
	core_pid=$pid
}

_kn_wait() {
	local timeout interval
	config_get timeout proxy tun_timeout 30
	config_get interval proxy tun_interval 1
	case "$timeout:$interval" in *[!0-9:]*|:*|*:) return 1;; esac
	[ "$interval" -gt 0 ] || interval=1
	while ! _kn_ready; do
		[ "$timeout" -gt 0 ] || return 1
		[ "$interval" -le "$timeout" ] || interval=$timeout
		sleep "$interval" || return 1
		timeout=$((timeout - interval))
	done
}

_kn_bypass() {
	local router name id path
	config_get_bool router proxy router_proxy 0
	[ "$router" = 1 ] || return 0
	if [ ! -f /sys/fs/cgroup/net_cls/net_cls.classid ]; then
		# procd places instance core below the service matched by nft.
		grep -qx '0::/services/kakushi/core' "/proc/$core_pid/cgroup"
		return
	fi
	config_get name routing cgroup_name kakushi
	config_get id routing cgroup_id 0x12061206
	[ "$name" = kakushi ] && [ "$((id))" -gt 0 ] || return 1
	path=/sys/fs/cgroup/net_cls/kakushi
	if [ ! -f "$_kn_dir/net_cls" ]; then
		mkdir "$path" || return 1
		touch "$_kn_dir/net_cls" || { rmdir "$path"; return 1; }
	fi
	printf '%s\n' "$id" > "$path/net_cls.classid" &&
		printf '%s\n' "$core_pid" > "$path/cgroup.procs"
}

_kn_bridge() {
	local key flag
	key=net.bridge.bridge-nf-call-iptables
	flag=$BRIDGE_NF_CALL_IPTABLES_FLAG_PATH
	if [ "$1" = 6 ]; then
		key=net.bridge.bridge-nf-call-ip6tables
		flag=$BRIDGE_NF_CALL_IP6TABLES_FLAG_PATH
	fi
	if [ "$2" = off ]; then
		[ "$(sysctl -n "$key")" = 1 ] || return 0
		touch "$flag" && sysctl -q -w "$key=0"
	elif [ -f "$flag" ]; then
		if [ "$(sysctl -n "$key")" = 0 ]; then
			sysctl -q -w "$key=1" || return 1
		fi
		rm -f "$flag"
	fi
}

# Numeric dumps also work when a table has a local alias or no FIB yet.
_kn_free_policy() {
	local routes rules spec v m neg
	routes=$("$_kn_ip" "-$family" -N -o route show table all) || return 1
	rules=$("$_kn_ip" "-$family" -N -o rule show) || return 1
	printf '%s\n' "$routes" | grep -Eq " table $table( |$)" && return 1
	printf '%s\n' "$rules" | grep -Eq "^$pref:| lookup $table( |$)" && return 1
	while read -r spec neg; do
		[ -n "$spec" ] || continue
		v=${spec%/*}
		m=${spec#*/}
		[ "$spec" != "$m" ] || m=0xffffffff
		[ "$((m & mask))" != 0 ] || continue
		[ "$neg" = 0 ] && [ "$(((v ^ mark) & m & mask))" != 0 ] || return 1
	done <<-EOF
	$(printf '%s\n' "$rules" | awk '{for (i=1;i<NF;i++) if ($i=="fwmark") print $(i+1),($2=="not"?1:0)}')
	EOF
	return 0
}

_kn_route() {
	"$_kn_ip" "-$family" route "$1" "$kind" default dev "$device" table "$table" proto 242 metric 17893
}

_kn_rule() {
	"$_kn_ip" "-$family" rule "$1" pref "$pref" fwmark "$mark/$mask" table "$table" protocol 242
}

_kn_policy() {
	local family mode kind device table pref mark mask file
	family=$1
	mode=$2
	file="$_kn_dir/$mode.$family"
	if [ "$mode" = tun ]; then
		kind=unicast
		device=$tun
		config_get table routing tun_route_table 81
		config_get pref routing tun_rule_pref 1025
		config_get mark routing tun_fw_mark 0x81
		config_get mask routing tun_fw_mask 0xFF
	else
		kind=local
		device=lo
		config_get table routing tproxy_route_table 80
		config_get pref routing tproxy_rule_pref 1024
		config_get mark routing tproxy_fw_mark 0x80
		config_get mask routing tproxy_fw_mask 0xFF
	fi
	printf '%s\n' "$table $pref" | grep -Eq '^[1-9][0-9]* [1-9][0-9]*$' || return 1
	case "$table" in 253|254|255) return 1;; esac
	[ "$((mark))" -gt 0 ] && [ "$((mark & mask))" = "$((mark))" ] || return 1
	_kn_free_policy || return 1
	[ "$mode" != tproxy ] || _kn_bridge "$family" off || return 1
	# Snapshot the exact selectors; UCI may already have changed at stop.
	printf '%s\n' "$kind $device $table $pref $mark $mask" > "$file" || return 1
	_kn_route add || return 1
	touch "$file.route" || { _kn_route del; return 1; }
	_kn_rule add || return 1
	touch "$file.rule" || { _kn_rule del; return 1; }
}

_kn_unpolicy() {
	local family kind device table pref mark mask file rows
	family=$1
	file="$_kn_dir/$2.$family"
	[ -f "$file" ] || return 0
	read -r kind device table pref mark mask < "$file" || return 1
	if [ -f "$file.rule" ]; then
		if ! _kn_rule del; then
			rows=$("$_kn_ip" "-$family" -N -o rule show pref "$pref" protocol 242) || return 1
			[ -z "$rows" ] || return 1
		fi
		rm -f "$file.rule" || return 1
	fi
	if [ -f "$file.route" ]; then
		if ! _kn_route del; then
			# Removing a TUN automatically removes its routes.
			rows=$("$_kn_ip" "-$family" -N -o route show table all proto 242) || return 1
			printf '%s\n' "$rows" | grep -Eq " table $table( |$)" && return 1
		fi
		rm -f "$file.route" || return 1
	fi
	rm -f "$file"
}

# fw4 owns the base chains. Only replace our tagged rules, in a single batch.
_kn_fw_add() {
	cat <<-EOF
	insert rule inet fw4 input iifname "$tun" counter accept comment "kakushi:$owner"
	insert rule inet fw4 forward iifname "$tun" counter accept comment "kakushi:$owner"
	insert rule inet fw4 forward oifname "$tun" counter accept comment "kakushi:$owner"
	EOF
}

_kn_fw_clear() {
	local chain rules tables
	tables=$(nft list tables) || return 1
	printf '%s\n' "$tables" | grep -qx 'table inet fw4' || return 0
	for chain in input forward; do
		rules=$(nft -a list chain inet fw4 "$chain") || return 1
		printf '%s\n' "$rules" | awk -v chain="$chain" -v tag="\"kakushi:$owner\"" '
			/ # handle [0-9]+$/ && $(NF-3)==tag && $(NF-4)=="comment" {
				print "delete rule inet fw4",chain,"handle",$NF
			}' || return 1
	done
}

_kn_fw_reload() {
	local owner tun
	_kn_active && read -r tun < "$_kn_dir/device" && [ "$tun" != - ] || return 0
	_kn_fw_clear > "$_kn_dir/fw.nft" &&
		_kn_fw_add >> "$_kn_dir/fw.nft" && nft -f "$_kn_dir/fw.nft"
}

_kn_cleanup() {
	local owner family dummy index path pid tables handle tun
	rm -f "$HIJACKED_FLAG_PATH" || return 1
	[ -d "$_kn_dir" ] || return 0
	_kn_owner || return 1
	if [ -f "$_kn_dir/installed" ]; then
		tables=$(nft list tables) || return 1
		if printf '%s\n' "$tables" | grep -qx 'table inet kakushi'; then
			# Only the single-table dump reliably includes the table handle.
			handle=$(nft -a list table inet kakushi | awk '
				NR == 1 && $1=="table" && $2=="inet" && $3=="kakushi" &&
				$(NF-2)=="#" && $(NF-1)=="handle" && $NF~/^[0-9]+$/ {print $NF}')
			[ -n "$handle" ] || return 1
			nft list chain inet kakushi "owner_$owner" >/dev/null || return 1
			nft delete table inet handle "$handle" || return 1
		fi
		read -r tun < "$_kn_dir/device" || return 1
		if [ "$tun" != - ]; then
			_kn_fw_clear > "$_kn_dir/fw.nft" && nft -f "$_kn_dir/fw.nft" || return 1
		fi
		rm -f "$_kn_dir/installed" || return 1
	fi
	if [ -f "$_kn_dir/dummy" ]; then
		read -r dummy index < "$_kn_dir/dummy" || return 1
		if [ "$(cat "/sys/class/net/$dummy/ifindex")" = "$index" ]; then
			"$_kn_ip" link del dev "$dummy" type dummy || return 1
		fi
		rm -f "$_kn_dir/dummy" || return 1
	fi
	for family in 6 4; do
		_kn_unpolicy "$family" tun && _kn_unpolicy "$family" tproxy &&
			_kn_bridge "$family" restore || return 1
	done
	if [ -f "$_kn_dir/net_cls" ]; then
		path=/sys/fs/cgroup/net_cls/kakushi
		if [ -d "$path" ]; then
			pid=$(_kn_core)
			if [ -n "$pid" ] && grep -qx "$pid" "$path/cgroup.procs"; then
				printf '%s\n' "$pid" > /sys/fs/cgroup/net_cls/cgroup.procs || return 1
			fi
			rmdir "$path" || return 1
		fi
		rm -f "$_kn_dir/net_cls" || return 1
	fi
	rm -f "$_kn_dir/owner" "$_kn_dir/device" "$_kn_dir/listeners" "$_kn_dir/fw.nft" "$_kn_dir/apply.nft" "$_kn_dir/routing.sum" "$_kn_dir/refresh.nft"
	rmdir "$_kn_dir"
}

_kn_apply() {
	local owner tcp_mode udp_mode ipv4 ipv6 family tun tcp udp dns core_pid fake6 dummy index batch
	_kn_owner || return 1
	config_get tcp_mode proxy tcp_mode
	config_get udp_mode proxy udp_mode
	config_get_bool ipv4 proxy ipv4_proxy 0
	config_get_bool ipv6 proxy ipv6_proxy 0
	batch="$_kn_dir/apply.nft"
	stage=render
	utpl -S "$HIJACK_UT" > "$batch" || return 1
	awk '$1=="#" && $2=="device" {print $3}' "$batch" > "$_kn_dir/device" || return 1
	awk '$1=="#" && $2=="listeners" {print $3,$4,$5}' "$batch" > "$_kn_dir/listeners" || return 1
	fake6=$(awk '$1=="#" && $2=="fake6" {print $3}' "$batch") || return 1
	read -r tun < "$_kn_dir/device" && read -r tcp udp dns < "$_kn_dir/listeners" || return 1
	printf '\nadd chain inet kakushi owner_%s\n' "$owner" >> "$batch" || return 1
	[ "$tun" = - ] || _kn_fw_add >> "$batch" || return 1
	stage=readiness
	_kn_wait || return 1
	stage=cgroup
	_kn_bypass || return 1
	stage=policy
	for family in 4 6; do
		if [ "$family" = 4 ]; then [ "$ipv4" = 1 ] || continue
		else [ "$ipv6" = 1 ] || continue; fi
		if [ "$tcp_mode" = tproxy ] || [ "$udp_mode" = tproxy ]; then
			_kn_policy "$family" tproxy || return 1
		fi
		[ "$tun" = - ] || _kn_policy "$family" tun || return 1
	done
	if [ "$fake6" != - ]; then
		stage=fake-ip6
		config_get dummy routing dummy_device kakushi-dummy
		printf '%s\n' "$dummy" | grep -Eq '^[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,14}$' || return 1
		"$_kn_ip" link add name "$dummy" type dummy || return 1
		index=$(cat "/sys/class/net/$dummy/ifindex") &&
			printf '%s\n' "$dummy $index" > "$_kn_dir/dummy" ||
			{ "$_kn_ip" link del dev "$dummy" type dummy; return 1; }
		"$_kn_ip" link set dev "$dummy" up &&
			"$_kn_ip" -6 route add "$fake6" dev "$dummy" || return 1
	fi
	stage=nftables
	uci -q show kakushi.routing | sha256sum > "$_kn_dir/routing.sum" || return 1
	_kn_available && [ "$(_kn_core)" = "$core_pid" ] || return 1
	touch "$_kn_dir/installed" || return 1
	nft -f "$batch" || { rm -f "$_kn_dir/installed"; return 1; }
	nft list chain inet kakushi "owner_$owner" >/dev/null || return 1
	# Keep our private rendered batch until cleanup: a profile-only reload
	# compares it to the new program before deciding to replace the rules.
	touch "$HIJACKED_FLAG_PATH"
}

_kn_start() {
	local stage owner
	config_load kakushi || return 1
	_kn_enabled || { _kn_cleanup; return; }
	_kn_active && return 0
	_kn_cleanup || return 1
	if ! _kn_available; then
		log Proxy 'Conflicting transparent proxy table. Interception skipped.'
		return 1
	fi
	mkdir "$_kn_dir" || return 1
	tr -d '-' < /proc/sys/kernel/random/uuid > "$_kn_dir/owner" || return 1
	if ! _kn_apply; then
		log Proxy "Network setup failed: $stage."
		_kn_cleanup || log Proxy 'Network cleanup incomplete. Retry stop.'
		return 1
	fi
	log Proxy 'Interception enabled.'
}

_kn_repair() {
	local owner tun tcp udp dns core_pid family kind device table pref mark mask file routes
	_kn_active && [ "$owner" = "$1" ] || return 0
	read -r tun < "$_kn_dir/device" && [ "$tun" = "$2" ] || return 0
	config_load kakushi && _kn_enabled || return 0
	read -r tcp udp dns < "$_kn_dir/listeners" || return 1
	_kn_wait && _kn_bypass || return 1
	for family in 4 6; do
		file="$_kn_dir/tun.$family"
		[ -f "$file.route" ] || continue
		read -r kind device table pref mark mask < "$file" || return 1
		routes=$("$_kn_ip" "-$family" -N -o route show table all) || return 1
		if printf '%s\n' "$routes" | grep -Eq " table $table( |$)"; then
			printf '%s\n' "$routes" | grep -F "default dev $device table $table proto 242 " |
				grep -Eq ' metric 17893( |$)' || return 1
		else
			_kn_route add || return 1
		fi
	done
}

network_start() { _kn_locked _kn_start; }
network_stop() { _kn_locked _kn_cleanup; }

# A profile-only PUT must not tear down active policy routes. Rebuild only
# when changed UCI settings or listeners change the effective nft program.
_kn_refresh() {
	local owner tun
	config_load kakushi || return 1
	_kn_enabled || { _kn_cleanup; return; }
	_kn_active || { _kn_start; return; }
	read -r tun < "$_kn_dir/device" || return 1
	utpl -S "$HIJACK_UT" > "$_kn_dir/refresh.nft" || return 1
	printf '\nadd chain inet kakushi owner_%s\n' "$owner" >> "$_kn_dir/refresh.nft"
	[ "$tun" = - ] || _kn_fw_add >> "$_kn_dir/refresh.nft" || return 1
	if cmp -s "$_kn_dir/refresh.nft" "$_kn_dir/apply.nft" &&
		uci -q show kakushi.routing | sha256sum | cmp -s - "$_kn_dir/routing.sum"; then
		_kn_repair "$owner" "$tun"
	else
		_kn_cleanup && _kn_start
	fi
}
network_refresh() { _kn_locked _kn_refresh; }
