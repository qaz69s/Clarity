#!/system/bin/sh
# ui.sh — one round-trip per WebUI action (v1.7.2).
# Every ksu.exec costs a su spawn; the mode page used to need 4-6 of them in a
# row (and a restart in between), which made switching feel stuck.
#   ui.sh mode                          -> {"settings":{..},"core":{..},"proxy":{..}}
#   ui.sh set K=V... [--apply reload|restart]  -> write settings, apply, then same JSON
#   ui.sh switch MODE                   -> set PROXY_MODE, restart if running, same JSON

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"

settings_json() {
  [ -f "$SETTINGS" ] || { printf '{}'; return; }
  awk '
    BEGIN { printf "{"; n=0 }
    /^[[:space:]]*[A-Z_][A-Z0-9_]*=/ {
      k=$0; sub(/^[[:space:]]*/,"",k); v=k; sub(/=.*/,"",k); sub(/^[^=]*=/,"",v)
      sub(/[[:space:]]*#.*$/,"",v); sub(/^[[:space:]]+/,"",v); sub(/[[:space:]]+$/,"",v)
      if (seen[k]++) next
      gsub(/\\/,"\\\\",v); gsub(/"/,"\\\"",v)
      printf "%s\"%s\":\"%s\"", (n++ ? "," : ""), k, v
    }
    END { printf "}" }' "$SETTINGS"
}

page() {
  _core=$(sh "$DIR/core.sh" status --json 2>/dev/null | tail -n1)
  _px=$(sh "$DIR/proxy.sh" ui 2>/dev/null | tail -n1)
  _apps=0; [ -f "$DATA_DIR/config/apps.list" ] && _apps=$(grep -c . "$DATA_DIR/config/apps.list" 2>/dev/null)
  printf '{"settings":%s,"core":%s,"proxy":%s,"apps_count":%s' "$(settings_json)" "${_core:-null}" "${_px:-null}" "${_apps:-0}"
  [ -n "$UI_MSG" ] && printf ',%s' "$(jkv apply_error "$UI_MSG")"
  printf '}\n'
}

running() { sh "$DIR/core.sh" status --json 2>/dev/null | grep -q '"running":true'; }

apply() {
  case "$1" in
    restart)
      running || return 0
      sh "$DIR/core.sh" restart >/dev/null 2>&1 || UI_MSG=$(cat "$RUN_DIR/last_error" 2>/dev/null)
      [ -n "$UI_MSG" ] || UI_MSG=""
      ;;
    reload)
      _r=$(sh "$DIR/proxy.sh" reload --json 2>/dev/null)
      case "$_r" in *'"error"'*) UI_MSG=$(printf '%s' "$_r" | sed -n 's/.*"message":"\(.*\)".*/\1/p') ;; esac
      ;;
  esac
}

UI_MSG=""
case "$1" in
  mode) page ;;
  set)
    shift; _ap=""; _kv=""
    while [ $# -gt 0 ]; do
      case "$1" in
        --apply) _ap="$2"; shift ;;
        *=*) _kv="$_kv '$(printf '%s' "$1" | sed "s/'/'\\\\''/g")'" ;;
      esac
      shift
    done
    [ -n "$_kv" ] && eval "sh \"\$DIR/smart.sh\" set $_kv" >/dev/null 2>&1
    apply "$_ap"
    page ;;
  switch)
    case "$2" in tun|tproxy|redirect|mixed) ;; *) printf '{%s}\n' "$(jkv apply_error "unknown mode")"; exit 2 ;; esac
    sh "$DIR/smart.sh" set "PROXY_MODE=$2" >/dev/null 2>&1
    # a failing check is reported through proxy.ok/message; the core keeps running as it was
    sh "$DIR/proxy.sh" check >/dev/null 2>&1 && apply restart
    page ;;
  *) echo "usage: ui.sh {mode|set K=V.. [--apply reload|restart]|switch MODE}"; exit 2 ;;
esac
