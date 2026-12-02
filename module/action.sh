#!/system/bin/sh
# action.sh — manager action button: toggle start/stop and print a status summary.
# Depends on: lib.sh, core.sh. Pure text output (also surfaced in WebUI view 5).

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

# panel address (9.1)
_ctrl=$(controller_addr)
if [ -n "$_ctrl" ]; then
  echo
  echo "--- Panel ---"
  echo "Controller: http://$_ctrl  (Concord has no built-in /ui)"
  "$DIR/panel.sh" open 2>/dev/null | sed -n 's/^url: /Online panel: /p'
  echo "(update panel via WebUI or: scripts/panel.sh update)"
fi

# smart state (5.6)
if [ "$(get SMART off)" = "on" ] && [ -f "$SMART_STATE" ]; then
  echo
  echo "--- Smart ---"
  cat "$SMART_STATE"
fi
