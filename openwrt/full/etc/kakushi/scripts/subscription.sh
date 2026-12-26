#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-only
# Adapted from OpenWrt-nikki nikki/files/nikki.init (2026.12.12),
# Joseph Mory and OpenWrt-nikki contributors.
# Modified for Kakushi / Concord by 吉住あお, 2026-12-23.
# Sourced by /etc/init.d/kakushi after /lib/functions.sh and include.sh.

clear_logs() {
	local limit unit path
	config_load kakushi || return 1
	config_get limit log scheduled_clear_size_limit 1
	config_get unit log scheduled_clear_size_limit_unit MB
	case "$limit" in ''|*[!0-9]*) return 1 ;; esac
	while [ "${limit#0}" != "$limit" ]; do limit=${limit#0}; done
	limit=${limit:-0}
	[ "${#limit}" -le 9 ] || return 1
	case "$unit" in
		B) ;;
		KB) limit=$((limit * 1024)) ;;
		MB) limit=$((limit * 1024 * 1024)) ;;
		GB) limit=$((limit * 1024 * 1024 * 1024)) ;;
		*) return 1 ;;
	esac
	for path in "$APP_LOG_PATH" "$CORE_LOG_PATH"; do
		[ -f "$path" ] && [ ! -L "$path" ] || continue
		if [ "$(wc -c < "$path")" -ge "$limit" ]; then
			: > "$path"
			log "Log" "Cleared ${path##*/} at the scheduled size limit."
		fi
	done
}

# Called by config_foreach inside the isolated update_subscription subshell.
_kakushi_header() {
	local owner name value info content
	config_get owner "$1" subscription
	[ "$owner" = "$target" ] || return 0
	config_get name "$1" name
	config_get value "$1" value
	config_get_bool info "$1" for_info 1
	config_get_bool content "$1" for_content 1
	case "$name" in ''|*[!A-Za-z0-9_-]*) invalid_header=1; return ;; esac
	case "$value" in *[[:cntrl:]]*) invalid_header=1; return ;; esac
	if [ "$info" = 1 ]; then
		printf '%s: %s\n' "$name" "$value" >> "$work/info.headers" || invalid_header=1
	fi
	if [ "$content" = 1 ]; then
		printf '%s: %s\n' "$name" "$value" >> "$work/content.headers" || invalid_header=1
	fi
}

_kakushi_fetch() {
	local url="$1" kind="$2" output="$3" code redirects origin result hops=0
	case "$url" in
		https://*) redirects='=https' ;;
		http://*) redirects='=http,https' ;;
		*) return 1 ;;
	esac
	set --
	if [ -s "$work/$kind.headers" ]; then
		# Never send custom headers to a different origin. curl resolves
		# relative Location values for us in redirect_url.
		origin="${url#*://}"
		origin="${origin%%[/?#]*}"
		case "$origin" in ''|*@*|*[[:space:]]*) return 1;; esac
		origin="${url%%://*}://$origin"
		set -- --header "@$work/$kind.headers"
	else
		set -- --location --max-redirs 5 --proto-redir "$redirects"
	fi
	while :; do
		case "$url$user_agent" in *[[:cntrl:]]*|*'"'*|*'\'*) return 1 ;; esac
		result=$(
			printf 'url = "%s"\nuser-agent = "%s"\n' "$url" "$user_agent" |
				curl -q --config - --silent --fail --globoff --proto '=http,https' \
					--max-time 120 --connect-timeout 15 --retry 3 --retry-max-time 120 \
					--max-filesize 16777216 "$@" --dump-header "$work/$kind.response" \
					--output "$output" --write-out '%{http_code} %{redirect_url}' 2>/dev/null
		) || return 1
		code="${result%% *}"
		case "$code" in
			2??) return 0 ;;
			301|302|303|307|308)
				[ -n "$origin" ] && [ "$hops" -lt 5 ] || return 1
				url="${result#* }"
				case "$url" in "$origin"/*) ;; *) return 1;; esac
				hops=$((hops + 1)) ;;
			*) return 1 ;;
		esac
	done
}

# Only take decimal counters from the final HTTP response. Leading zeroes
# would be treated as octal in ash. Keep the sum inside signed 64-bit range.
_kakushi_info() {
	local field value expire upload download total used avaliable
	awk '
		/^HTTP\// { line = "" }
		tolower($0) ~ /^subscription-userinfo:/ { line = tolower($0) }
		END {
			sub(/^[^:]*:/, "", line)
			gsub(/[[:space:]]/, "", line)
			n = split(line, parts, ";")
			for (i = 1; i <= n; i++) {
				if (parts[i] !~ /^(expire|upload|download|total)=[0-9]+$/) continue
				split(parts[i], pair, "=")
				sub(/^0+/, "", pair[2])
				if (length(pair[2]) <= 18)
					print pair[1], (pair[2] == "" ? "0" : pair[2])
			}
		}' "$1" > "$work/info" || return 1
	[ -s "$work/info" ] || return 1
	while read -r field value; do
		case "$field" in
			expire) expire=$(date -d "@$value" '+%Y-%m-%d %H:%M:%S' 2>/dev/null) ;;
			upload) upload=$value ;;
			download) download=$value ;;
			total) total=$value ;;
		esac
	done < "$work/info"
	if [ -n "$upload" ] && [ -n "$download" ]; then
		used=$((upload + download))
		# Preserve the spelling of Nikki's existing UCI field.
		[ -z "$total" ] || avaliable=$((total - used))
	fi
	for field in expire upload download total used avaliable; do
		uci_remove kakushi "$target" "$field" >/dev/null 2>&1 || :
	done
	[ -z "$expire" ] || uci_set kakushi "$target" expire "$expire"
	[ -z "$upload" ] || uci_set kakushi "$target" upload "$(format_filesize "$upload")"
	[ -z "$download" ] || uci_set kakushi "$target" download "$(format_filesize "$download")"
	[ -z "$total" ] || uci_set kakushi "$target" total "$(format_filesize "$total")"
	[ -z "$used" ] || uci_set kakushi "$target" used "$(format_filesize "$used")"
	[ -z "$avaliable" ] || uci_set kakushi "$target" avaliable "$(format_filesize "$avaliable")"
	return 0
}

update_subscription() (
	set +x
	umask 077
	local target="$1" kind info_url url user_agent work stage invalid_header=0
	case "$target" in ''|*[!A-Za-z0-9_]*) return 1 ;; esac
	prepare_files
	config_load kakushi || return 1
	config_get kind "$target" TYPE
	if [ "$kind" != subscription ]; then
		log "Profile" "Subscription section not found."
		return 1
	fi
	config_get info_url "$target" info_url
	config_get url "$target" url
	config_get user_agent "$target" user_agent clash
	work=$(mktemp -d "$TEMP_DIR/subscription.XXXXXX") || return 1
	stage=''
	trap 'rm -rf "$work"; [ -z "$stage" ] || rm -f "$stage"' EXIT
	trap 'exit 1' HUP INT TERM
	config_foreach _kakushi_header subscription_header
	log "Profile" "Updating subscription."
	if [ "$invalid_header" = 0 ] && [ -n "$info_url" ]; then
		_kakushi_fetch "$info_url" info /dev/null || rm -f "$work/info.response"
	fi
	# Validate in RAM; create a private same-filesystem copy only for rename.
	if [ "$invalid_header" = 0 ] &&
		_kakushi_fetch "$url" content "$work/profile.yaml" &&
		yq -M -p yaml -o yaml -e 'has("proxies") or has("proxy-providers")' "$work/profile.yaml" >/dev/null 2>&1 &&
		mkdir -p "$SUBSCRIPTIONS_DIR" &&
		stage=$(mktemp "$SUBSCRIPTIONS_DIR/.update.XXXXXX") &&
		cat "$work/profile.yaml" > "$stage" &&
		[ ! -d "$SUBSCRIPTIONS_DIR/$target.yaml" ] &&
		mv -f "$stage" "$SUBSCRIPTIONS_DIR/$target.yaml"; then
		stage=''
		if [ ! -s "$work/info.response" ] || ! _kakushi_info "$work/info.response"; then
			_kakushi_info "$work/content.response" || :
		fi
		uci_set kakushi "$target" update "$(date '+%Y-%m-%d %H:%M:%S')" &&
			uci_set kakushi "$target" success 1 && uci_commit kakushi || return 1
		log "Profile" "Subscription update successful."
		return 0
	fi
	log "Profile" "Subscription update failed. Check URL, headers and YAML."
	uci_set kakushi "$target" success 0 && uci_commit kakushi
	return 1
)
