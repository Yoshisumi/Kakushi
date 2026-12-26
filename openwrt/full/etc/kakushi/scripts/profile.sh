# Adapted 2026-12-23 from OpenWrt-nikki 2f47af5 (GPL-3.0-or-later) for Kakushi.
render_profile() {
	local work="$TEMP_DIR/source.yaml" profile core_only
	config_load kakushi || return 1
	config_get profile config profile
	config_get_bool core_only config core_only 0
	### overwrite
	local overwrite_authentication overwrite_tun_dns_hijack overwrite_fake_ip_filter overwrite_hosts overwrite_dns_nameserver overwrite_dns_nameserver_policy overwrite_sniffer_sniff overwrite_sniffer_force_domain_name overwrite_sniffer_ignore_domain_name
	config_get_bool overwrite_authentication "mixin" "authentication" 0
	config_get_bool overwrite_tun_dns_hijack "mixin" "tun_dns_hijack" 0
	config_get_bool overwrite_fake_ip_filter "mixin" "fake_ip_filter" 0
	config_get_bool overwrite_hosts "mixin" "hosts" 0
	config_get_bool overwrite_dns_nameserver "mixin" "dns_nameserver" 0
	config_get_bool overwrite_dns_nameserver_policy "mixin" "dns_nameserver_policy" 0
	config_get_bool overwrite_sniffer_force_domain_name "mixin" "sniffer_force_domain_name" 0
	config_get_bool overwrite_sniffer_ignore_domain_name "mixin" "sniffer_ignore_domain_name" 0
	config_get_bool overwrite_sniffer_sniff "mixin" "sniffer_sniff" 0
	### mixin file content
	local mixin_file_content
	config_get_bool mixin_file_content "mixin" "mixin_file_content" 0
	## core config
	local redirect_listener_name tproxy_listener_name tun_listener_name
	config_get redirect_listener_name "core" "redirect_listener_name"
	config_get tproxy_listener_name "core" "tproxy_listener_name"
	config_get tun_listener_name "core" "tun_listener_name"
	## proxy config
	local proxy_enabled ipv4_dns_hijack ipv6_dns_hijack tcp_mode udp_mode
	config_get_bool proxy_enabled "proxy" "enabled" 0
	config_get_bool ipv4_dns_hijack "proxy" "ipv4_dns_hijack" 0
	config_get_bool ipv6_dns_hijack "proxy" "ipv6_dns_hijack" 0
	config_get tcp_mode "proxy" "tcp_mode"
	config_get udp_mode "proxy" "udp_mode"
	## log config
	local log_scheduled_clear log_scheduled_clear_cron
	config_get_bool log_scheduled_clear "log" "scheduled_clear" 0
	config_get log_scheduled_clear_cron "log" "scheduled_clear_cron"
	# get profile
	local profile_type; profile_type=$(echo "$profile" | cut -d ':' -f 1)
	local profile_id; profile_id=$(echo "$profile" | cut -d ':' -f 2)
	if [ "$profile_type" = "file" ]; then
		local profile_name; profile_name="$profile_id"
		local profile_file; profile_file="$PROFILES_DIR/$profile_name"
		case "$profile_name" in ""|.*|*/*) return 1;; esac
		if [ ! -f "$profile_file" ]; then
			log "Profile" "File not found."
			log "App" "Exit."
			return 1
		fi
		[ ! -L "$profile_file" ] && cp -f "$profile_file" "$work" || return 1
	elif [ "$profile_type" = "subscription" ]; then
		local subscription_section; subscription_section="$profile_id"
		local subscription_prefer
		case "$subscription_section" in ""|*[!A-Za-z0-9_]*) return 1;; esac
		config_get subscription_prefer "$subscription_section" "prefer" "remote"
		local subscription_file; subscription_file="$SUBSCRIPTIONS_DIR/$subscription_section.yaml"
		if [ "$subscription_prefer" = "remote" ] || [ ! -f "$subscription_file" ]; then
			update_subscription "$subscription_section" || [ -s "$subscription_file" ] || return 1
		fi
		if [ ! -f "$subscription_file" ]; then
			log "Profile" "Subscription file not found."
			log "App" "Exit."
			return 1
		fi
		[ ! -L "$subscription_file" ] && cp -f "$subscription_file" "$work" || return 1
	else
		log "Profile" "No profile/subscription selected."
		log "App" "Exit."
		return 1
	fi
	# mixin
	if [ "$core_only" = 0 ]; then
		log "Mixin" "Mixin config."
		if [ "$overwrite_authentication" = 1 ]; then
			yq -M -i 'del(.authentication)' "$work" || return 1
		fi
		if [ "$overwrite_tun_dns_hijack" = 1 ]; then
			yq -M -i 'del(.tun.dns-hijack)' "$work" || return 1
		fi
		if [ "$overwrite_fake_ip_filter" = 1 ]; then
			yq -M -i 'del(.dns.fake-ip-filter)' "$work" || return 1
		fi
		if [ "$overwrite_hosts" = 1 ]; then
			yq -M -i 'del(.hosts)' "$work" || return 1
		fi
		if [ "$overwrite_dns_nameserver" = 1 ]; then
			yq -M -i 'del(.dns.default-nameserver) | del(.dns.proxy-server-nameserver) | del(.dns.direct-nameserver) | del(.dns.nameserver) | del(.dns.fallback) ' "$work" || return 1
		fi
		if [ "$overwrite_dns_nameserver_policy" = 1 ]; then
			yq -M -i 'del(.dns.nameserver-policy)' "$work" || return 1
		fi
		if [ "$overwrite_sniffer_force_domain_name" = 1 ]; then
			yq -M -i 'del(.sniffer.force-domain)' "$work" || return 1
		fi
		if [ "$overwrite_sniffer_ignore_domain_name" = 1 ]; then
			yq -M -i 'del(.sniffer.skip-domain)' "$work" || return 1
		fi
		if [ "$overwrite_sniffer_sniff" = 1 ]; then
			yq -M -i 'del(.sniffer.sniff)' "$work" || return 1
		fi
		if [ "$mixin_file_content" = 0 ]; then
			ucode -S "$MIXIN_UC" > "$TEMP_DIR/mixin.json" && yq -M -i eval-all '... comments="" | . as $item ireduce ({}; . * $item ) | .proxies = .kakushi-proxies + .proxies | del(.kakushi-proxies) | .proxy-groups = .kakushi-proxy-groups + .proxy-groups | del(.kakushi-proxy-groups) | .rules = .kakushi-rules + .rules | del(.kakushi-rules) | explode(.)' "$work" "$TEMP_DIR/mixin.json" || return 1
		elif [ "$mixin_file_content" = 1 ]; then
			ucode -S "$MIXIN_UC" > "$TEMP_DIR/mixin.json" && yq -M -i eval-all '... comments="" | . as $item ireduce ({}; . * $item ) | .proxies = .kakushi-proxies + .proxies | del(.kakushi-proxies) | .proxy-groups = .kakushi-proxy-groups + .proxy-groups | del(.kakushi-proxy-groups) | .rules = .kakushi-rules + .rules | del(.kakushi-rules) | explode(.)' "$work" "$MIXIN_FILE_PATH" "$TEMP_DIR/mixin.json" || return 1
		fi
		if [ "$proxy_enabled" = 1 ]; then
			if yq -M -e 'has("tun")' "$work" > /dev/null 2>&1; then
				yq -M -i '(.tun) |= (.auto-route = false | .auto-redirect = false | .auto-detect-interface = false | .disable-icmp-forwarding = true)' "$work" || return 1
			fi
			if yq -M -e 'has("listeners")' "$work" > /dev/null 2>&1; then
				yq -M -i '(.listeners[] | select(.type == "tun")) |= (.auto-route = false | .auto-redirect = false | .auto-detect-interface = false | .disable-icmp-forwarding = true)' "$work" || return 1
			fi
		fi
	fi
	# check profile
	if [ "$core_only" = 0 ] && [ "$proxy_enabled" = 1 ]; then
		log "Profile" "Checking..."
		if [ "$ipv4_dns_hijack" = 1 ] || [ "$ipv6_dns_hijack" = 1 ]; then
			if yq -M -e '(has("dns") and (.dns | .enable) and (.dns | has("listen"))) | not' "$work" > /dev/null 2>&1; then
				log "Profile" "Check failed."
				log "Profile" "DNS should be enabled and listen should be defined."
				log "App" "Exit."
				return 1
			fi
		fi
		if [ "$tcp_mode" = "redirect" ]; then
			if yq -M -e "(has(\"redir-port\") or (has(\"listeners\") and .listeners | any_c(.name == \"$redirect_listener_name\" and .type == \"redir\"))) | not" "$work" > /dev/null 2>&1; then
				log "Profile" "Check failed."
				log "Profile" "Redirect Port/Listener should be defined."
				log "App" "Exit."
				return 1
			fi
		fi
		if [ "$tcp_mode" = "tproxy" ] || [ "$udp_mode" = "tproxy" ]; then
			if yq -M -e "(has(\"tproxy-port\") or (has(\"listeners\") and .listeners | any_c(.name == \"$tproxy_listener_name\" and .type == \"tproxy\"))) | not" "$work" > /dev/null 2>&1; then
				log "Profile" "Check failed."
				log "Profile" "TPROXY Port/Listener should be defined."
				log "App" "Exit."
				return 1
			fi
		fi
		if [ "$tcp_mode" = "tun" ] || [ "$udp_mode" = "tun" ]; then
			if yq -M -e "(has(\"tun\") and (.tun | .enable) and (.tun | has(\"device\"))) or (has(\"listeners\") and .listeners | any_c(.name == \"$tun_listener_name\" and .type == \"tun\" and has(\"device\")))) | not" "$work" > /dev/null 2>&1; then
				log "Profile" "Check failed."
				log "Profile" "TUN should be defined."
				log "App" "Exit."
				return 1
			fi
		fi
		log "Profile" "Check passed."
	fi
	# Test the unconverted, merged source on request. Irrespective of this
	# option, the converter checks the final bytes for dropped listeners.
	if [ "$(uci -q get kakushi.config.test_profile)" = 1 ]; then
		"$PROG" -t -c "$work" >/dev/null 2>&1 || {
			log Profile 'Merged source test failed.'
			return 1
		}
	fi
	"$MANAGER" convert-runtime "$work" "$RUN_DIR/candidate.yaml"
}
