#!/system/bin/sh
# action.sh — manager action button: toggle start/stop and print a status summary.
# Depends on: lib.sh, core.sh. Pure text output (also shown in the Clarity App).

DIR="$(cd "$(dirname "$0")/scripts" 2>/dev/null && pwd)"
[ -d "$DIR" ] || DIR="$(cd "$(dirname "$0")" && pwd)/scripts"
. "$DIR/lib.sh"

echo "=== Clarity · Concord (TUN / TPROXY / REDIRECT / 混合) ==="

if is_running; then
  echo "> Currently RUNNING — stopping..."
  "$DIR/core.sh" stop
  echo "> Stopped."
else
  # manual start overrides smart pause until next network change
  if [ "$(get_state)" = "paused_by_smart" ]; then
    echo "> (was paused by smart) manual start overrides until next Wi-Fi change"
    set_state stopped
  fi
  echo "> Currently STOPPED — starting..."
  "$DIR/core.sh" start --force --manual
  if is_running; then echo "> Started."; else echo "> Start FAILED (see log)."; fi
fi

echo
echo "--- Status ---"
"$DIR/core.sh" status

# v2.2.0：面板入口随旧 WebUI 一起移除，控制器地址仍打印出来方便排查
_ctrl=$(controller_addr)
[ -n "$_ctrl" ] && { echo; echo "Controller: http://$_ctrl"; }

# smart state (5.6)
if [ "$(get SMART off)" = "on" ] && [ -f "$SMART_STATE" ]; then
  echo
  echo "--- Smart ---"
  cat "$SMART_STATE"
fi
