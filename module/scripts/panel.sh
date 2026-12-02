#!/system/bin/sh
# panel.sh — WebUI/dashboard button logic (section 9.1).
# The panel source/dir/addr all come from the USER's config. The module does NOT
# bundle a panel and does NOT edit the config.
# Usage: panel.sh open [--json] | panel.sh update [--json]
# open   -> print the dashboard url
# update -> no-op: Concord has no external-ui

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"

JSON=0
for a in "$@"; do [ "$a" = "--json" ] && JSON=1; done
emit() { # STATUS MESSAGE [URL]
  if [ "$JSON" = "1" ]; then
    printf '{%s,%s,%s}\n' "$(jkv status "$1")" "$(jkv message "$2")" "$(jkv url "${3:-}")"
  else
    echo "[$1] $2"; [ -n "$3" ] && echo "url: $3"
  fi
}

addr=$(controller_addr)
secret=$(controller_secret)

# Concord has no built-in web UI (/ui and /upgrade/ui answer 501): open an online
# dashboard (metacubexd by default, PANEL_URL to change) pointed at the controller.
urlenc() { printf '%s' "$1" | od -An -tx1 | tr -d ' \n' | sed 's/\(..\)/%\1/g'; }
panel_url() {
  [ -n "$addr" ] || return 1
  _h=${addr%:*}; _p=${addr##*:}
  case "$_h" in ''|0.0.0.0|'[::]'|::) _h=127.0.0.1 ;; esac
  # settings.ini strips "#..." as a comment, so PANEL_URL holds only the site
  _base=$(get PANEL_URL "https://metacubex.github.io/metacubexd/")
  _q="hostname=$_h&port=$_p"
  [ -n "$secret" ] && _q="$_q&secret=$(urlenc "$secret")"
  printf '%s#/setup?%s' "${_base%/}/" "$_q"
}

case "$1" in
  open)
    if ! is_running; then emit error "内核未运行"; exit 1; fi
    if [ -z "$addr" ]; then emit error "config.yaml 未配置 external-controller"; exit 1; fi
    emit ok "在线面板（连接 $addr）" "$(panel_url)"
    ;;
  update)
    emit warn "Concord 没有内置面板，使用在线面板，无需更新"
    ;;
  *) echo "usage: panel.sh {open|update} [--json]"; exit 2 ;;
esac
