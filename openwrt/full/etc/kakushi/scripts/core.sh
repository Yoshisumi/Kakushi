#!/bin/sh
# Keep the exec PID visible to procd. Only fixed diagnostic categories reach
# LuCI; raw output may contain subscription URLs, credentials or a full rule.
umask 077
. /etc/kakushi/scripts/include.sh
pipe="$TEMP_DIR/log.$$"
mkfifo "$pipe" || exit 1
awk -v destlog="$CORE_LOG_PATH" '
  /ERROR|WARN|[Ee]rror|[Ww]arn|[Ff]ailed/ {
    kind="core"
    if ($0 ~ /DNS|dns|resolve/) kind="DNS"
    else if ($0 ~ /TUN|tun device/) kind="TUN"
    else if ($0 ~ /[Ll]isten|[Bb]ind/) kind="listener"
    else if ($0 ~ /[Pp]rovider/) kind="provider"
    else if ($0 ~ /[Gg]eo/) kind="geo data"
    condition="warning"
    if ($0 ~ /timed out|timeout/) condition="timeout"
    else if ($0 ~ /refused/) condition="refused"
    else if ($0 ~ /already in use/) condition="address in use"
    else if ($0 ~ /unreachable/) condition="unreachable"
    else if ($0 ~ /[Ff]ailed|ERROR/) condition="failed"
    print strftime("[%Y-%m-%d %H:%M:%S]"),kind,condition >>destlog
    close(destlog)
  }' <"$pipe" &
exec >"$pipe" 2>&1
rm -f "$pipe"
exec /usr/libexec/kakushi/concord run -d "$RUN_DIR" -c "$RUN_PROFILE_PATH"
