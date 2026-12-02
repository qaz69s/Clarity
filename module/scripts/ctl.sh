#!/system/bin/sh
# ctl.sh METHOD PATH [JSON_BODY] — core external-controller request (Clash REST API), used by the WebUI
# when the WebView cannot fetch the controller directly. Prints the response body.
# Transports: curl > nc (busybox / toybox, raw HTTP/1.0, any method) > busybox wget (GET only).
# Exit: 0 ok, 3 no controller, 4 no transport, 5 HTTP error (body printed), 6 no response.
DIR=$(cd "$(dirname "$0")" && pwd)
# CTL_ADDR / CTL_SECRET (passed by the WebUI) skip loading lib.sh and reading the config
_m="${1:-GET}"; _p="${2:-/version}"; _b="$3"
_lib=0
_needlib() { [ "$_lib" = 1 ] || { . "$DIR/lib.sh"; _lib=1; }; }
if [ -n "$CTL_ADDR" ]; then _addr=$CTL_ADDR; else _needlib; _addr=$(controller_addr); fi
[ -n "$_addr" ] || { printf '{"message":"no external-controller"}\n'; exit 3; }
case "$_addr" in 0.0.0.0:*|:*|"[::]":*) _addr="127.0.0.1:${_addr##*:}" ;; esac
_host=${_addr%:*}; _port=${_addr##*:}
if [ -n "$CTL_ADDR" ]; then _sec=$CTL_SECRET; else _sec=$(controller_secret); fi

if command -v curl >/dev/null 2>&1; then
  _o=$(curl -s -m 15 -w '\n%{http_code}' -X "$_m" ${_sec:+-H "Authorization: Bearer $_sec"} \
       ${_b:+-H 'Content-Type: application/json' -d "$_b"} "http://$_addr$_p" 2>/dev/null)
  _code=$(printf '%s' "$_o" | tail -n 1)
  printf '%s' "$_o" | sed '$d'
  case "$_code" in 2*) exit 0 ;; 000|"") exit 6 ;; *) exit 5 ;; esac
fi

_nc=""
_needlib; _bb=$(find_busybox)
if [ -n "$_bb" ] && "$_bb" nc --help 2>&1 | grep -qi 'usage'; then _nc="$_bb nc"
elif command -v nc >/dev/null 2>&1; then _nc="nc"
elif command -v toybox >/dev/null 2>&1; then _nc="toybox nc"
fi
if [ -n "$_nc" ]; then
  _len=$(printf '%s' "$_b" | wc -c | tr -d ' ')
  _resp=$( {
    printf '%s %s HTTP/1.0\r\nHost: %s\r\nConnection: close\r\n' "$_m" "$_p" "$_addr"
    [ -n "$_sec" ] && printf 'Authorization: Bearer %s\r\n' "$_sec"
    if [ -n "$_b" ]; then printf 'Content-Type: application/json\r\nContent-Length: %s\r\n\r\n%s' "$_len" "$_b"
    else printf '\r\n'; fi
  } | $_nc -w 15 "$_host" "$_port" 2>/dev/null )
  if [ -n "$_resp" ]; then
    _code=$(printf '%s' "$_resp" | head -n 1 | awk '{print $2}')
    printf '%s' "$_resp" | awk 'b{print;next} /^\r?$/{b=1}'
    case "$_code" in 2*) exit 0 ;; *) exit 5 ;; esac
  fi
fi

if [ "$_m" = GET ] && [ -n "$_bb" ]; then
  "$_bb" wget -q -T 15 -O - ${_sec:+--header "Authorization: Bearer $_sec"} "http://$_addr$_p" && exit 0
  exit 6
fi
printf '{"message":"无法连接控制器（未找到 curl / nc）"}\n'; exit 4
