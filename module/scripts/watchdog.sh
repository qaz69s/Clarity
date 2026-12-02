#!/system/bin/sh
# watchdog.sh — keep concord alive; auto-disable on repeated failure to avoid bootloop.
# Depends on: lib.sh, core.sh. Respects paused_by_smart and manual stop (does not pull up).

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"

# with iptables modes the watchdog also guards the network: if the core dies,
# the rules must go, otherwise all traffic is black-holed. So it runs even when
# auto-restart is off; WATCHDOG=off then only means "don't restart".
[ "$(get WATCHDOG on)" != "on" ] && ! mode_needs_ipt && exit 0

# core.sh must not kill/relaunch us when we restart it (that would reset the counter)
MIHOMO_FROM_WATCHDOG=1
export MIHOMO_FROM_WATCHDOG

# local controller probe (defined BEFORE the loop so it actually exists when called)
probe_controller_wd() {
  _addr="$1"; _secret="$2"
  _url="http://$_addr/version"
  command -v curl >/dev/null 2>&1 || return 0
  if [ -n "$_secret" ]; then
    curl -s -m 2 -o /dev/null -H "Authorization: Bearer $_secret" "$_url" 2>/dev/null
  else
    curl -s -m 2 -o /dev/null "$_url" 2>/dev/null
  fi
}

MAX=$(get WATCHDOG_MAX_RESTART 3)
WIN=600                         # 10-minute window
restarts=0
window_start=$(date '+%s')
ctrl_warned=0

logi "watchdog: started (max $MAX / ${WIN}s)"

while :; do
  sleep 6

  # core gone but transparent-proxy rules still installed -> remove them first
  if ! is_running && [ -f "$RUN_DIR/proxy.state" ]; then
    logw "watchdog: core not running, removing proxy rules to restore connectivity"
    "$DIR/proxy.sh" down >/dev/null 2>&1
  fi

  # watchdog switched off at runtime
  if [ "$(get WATCHDOG on)" != "on" ]; then
    mode_needs_ipt && continue
    logi "watchdog: disabled in settings, exit"; exit 0
  fi

  # hard disable via disable file -> stop and exit
  if [ -f "$DISABLE_FILE" ]; then
    logi "watchdog: disable file detected -> stopping and exiting"
    "$DIR/core.sh" stop
    exit 0
  fi

  _state=$(get_state)
  # respect smart pause / manual stop — do not resurrect
  case "$_state" in paused_by_smart|stopped|disabled) continue ;; esac

  # reset window
  _now=$(date '+%s')
  if [ "$(( _now - window_start ))" -ge "$WIN" ]; then
    window_start="$_now"; restarts=0
  fi

  if is_running; then
    _addr=$(controller_addr)
    if [ -n "$_addr" ]; then
      if ! probe_controller_wd "$_addr" "$(controller_secret)"; then
        [ "$ctrl_warned" = "0" ] && logw "watchdog: controller unreachable while process alive — leaving as-is"
        ctrl_warned=1
      else
        ctrl_warned=0
      fi
    fi
    continue
  fi

  restarts=$(( restarts + 1 ))
  logw "watchdog: concord down, restart attempt $restarts/$MAX"
  if [ "$restarts" -gt "$MAX" ]; then
    loge "watchdog: exceeded $MAX restarts in window -> self-disable to break the loop"
    : > "$DISABLE_FILE"
    set_state disabled
    exit 0
  fi
  "$DIR/core.sh" start
done
