#!/system/bin/sh
# smart.sh — smart enable/disable by Wi-Fi SSID (section 5.6).
# Standalone guard: only calls core.sh start/stop. Never touches user config.
# Usage:
#   smart.sh daemon                 -> run the monitor loop (launched by service.sh)
#   smart.sh status [--json]        -> current ssid, matched rule, last decision
#   smart.sh set KEY=VAL ...        -> write settings.ini keys
#   smart.sh ssid list|add <name>|remove <name> [--json]
# Depends on: lib.sh, core.sh. SSID read is best-effort; parse failure => keep state.

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"

SSID_LIST="$DATA_DIR/config/ssid.list"
SSID_CACHE="$RUN_DIR/ssid.method"      # cache which SSID method works
mkdir -p "$(dirname "$SSID_LIST")" 2>/dev/null
[ -f "$SSID_LIST" ] || : > "$SSID_LIST"

JSON=0
for a in "$@"; do [ "$a" = "--json" ] && JSON=1; done

# ---- SSID acquisition (try in order; cache the working one) ----------------
SMART_PID="$RUN_DIR/smart.pid"

# Decode C-style byte escapes into raw bytes (UTF-8 SSIDs).
# `iw dev X link` and `wpa_cli status` print every non-ASCII byte as \xNN, so a
# Chinese SSID like 家里5G arrives as "\xe5\xae\xb6\xe9\x87\x8c5G" and was shown
# / matched as garbage. Also handles \\ and \" (wpa_cli). Only octal escapes are
# fed to printf (portable across toybox/mksh/busybox; \x is not), and a literal
# % is doubled so it can't be read as a format directive.
_unescape_ssid() {
  case "$1" in *'\'*) ;; *) printf '%s' "$1"; return ;; esac
  _fmt=$(printf '%s' "$1" | awk 'BEGIN{h="0123456789abcdef"} {
    s=$0; o=""; n=length(s); i=1
    while (i<=n) {
      c=substr(s,i,1)
      if (c=="%") { o=o "%%"; i++; continue }
      if (c=="\\") {
        d=substr(s,i+1,1); hx=tolower(substr(s,i+2,2))
        if ((d=="x"||d=="X") && hx ~ /^[0-9a-f][0-9a-f]$/) {
          o=o sprintf("\\%03o",(index(h,substr(hx,1,1))-1)*16+index(h,substr(hx,2,1))-1); i+=4; continue
        }
        if (d=="\\") { o=o "\\134"; i+=2; continue }
        if (d=="\"") { o=o "\\042"; i+=2; continue }
        o=o "\\134"; i++; continue
      }
      o=o c; i++
    }
    printf "%s", o }' 2>/dev/null)
  if [ -n "$_fmt" ]; then printf "$_fmt" 2>/dev/null; else printf '%s' "$1"; fi
}

_clean_ssid() {
  # strip surrounding quotes, trim; decode \xNN escapes and hex "0x..." to utf-8
  _s="$1"
  _s=$(printf '%s' "$_s" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' -e 's/^"//' -e 's/"$//')
  _s=$(_unescape_ssid "$_s")
  case "$_s" in
    0x*)
      _hex=${_s#0x}
      if printf '%s' "$_hex" | grep -qE '^([0-9A-Fa-f]{2})+$'; then
        # octal escapes are portable across toybox/mksh/busybox printf (\x is not)
        _oct=$(printf '%s' "$_hex" | sed 's/../& /g' | awk '{h="0123456789abcdef"; for(i=1;i<=NF;i++){b=tolower($i); printf "\\%03o", (index(h,substr(b,1,1))-1)*16+index(h,substr(b,2,1))-1}}' 2>/dev/null)
        [ -n "$_oct" ] && _s=$(printf "$_oct" 2>/dev/null)
      fi
      ;;
  esac
  printf '%s' "$_s"
}

# reject placeholders Android prints when not connected / no location permission
_valid_ssid() {
  case "$1" in
    ''|'<unknown ssid>'|'unknown ssid'|'<none>'|'null'|'0x') return 1 ;;
  esac
  return 0
}

# pull SSID out of a "...SSID: "name", BSSID..." or "SSID: name, BSSID" line
_ssid_from_line() {
  _l="$1"
  _x=$(printf '%s' "$_l" | sed -nE 's/.*SSID:[[:space:]]*"([^"]*)".*/\1/p' | head -n1)
  [ -z "$_x" ] && _x=$(printf '%s' "$_l" | sed -nE 's/.*SSID:[[:space:]]*([^,]*),.*/\1/p' | head -n1)
  printf '%s' "$_x"
}

# Tri-state SSID readers (same order Nakedcore uses, which is reliable on ColorOS/realme):
#   rc 0 + text  -> connected to that SSID
#   rc 0 + empty -> definitely NOT connected to Wi-Fi
#   rc 1         -> this source can't tell, try the next one
# An authoritative "not connected" must never fall through to dumpsys: its
# mWifiInfo can keep the previous network's SSID after a disconnect.

ssid_via_iw() {         # root: nl80211 link state, fastest and authoritative
  command -v iw >/dev/null 2>&1 || return 1
  _if=$(wifi_iface)
  _o=$(iw dev "$_if" link 2>/dev/null)
  [ -n "$_o" ] || return 1
  case "$_o" in
    *"Not connected"*) return 0 ;;
    *"SSID:"*)
      _s=$(printf '%s\n' "$_o" | sed -n 's/^[[:space:]]*SSID:[[:space:]]*//p' | head -n1 | tr -d '\r')
      _valid_ssid "$_s" && printf '%s' "$_s"
      return 0 ;;
  esac
  return 1
}

ssid_via_cmd() {        # Android 10+
  command -v cmd >/dev/null 2>&1 || return 1
  _o=$(cmd wifi status 2>/dev/null)
  [ -n "$_o" ] || return 1
  # "Wifi is connected to "name"" (A11/12)
  _s=$(printf '%s\n' "$_o" | sed -nE 's/^Wifi is connected to "(.*)"[[:space:]]*$/\1/p' | head -n1)
  # "WifiInfo: SSID: "name", BSSID: ..." (A12+)
  _valid_ssid "$_s" || _s=$(printf '%s\n' "$_o" | sed -nE 's/^WifiInfo: SSID: "([^"]*)".*/\1/p' | head -n1)
  _s=$(printf '%s' "$_s" | tr -d '\r')
  if _valid_ssid "$_s"; then printf '%s' "$_s"; return 0; fi
  # service answered but reported no connection -> authoritative "not connected"
  case "$_o" in *"Wifi is disabled"*|*"Wifi is enabled"*|*"not connected"*) return 0 ;; esac
  return 1
}

ssid_via_dumpsys() {    # last resort only
  # stream + stop at first hit: full "dumpsys wifi" is several MB
  _ln=$(dumpsys wifi 2>/dev/null | grep -m1 -E 'mWifiInfo[[:space:]]+SSID:')
  [ -n "$_ln" ] || return 1
  if printf '%s' "$_ln" | grep -q 'Supplicant state:'; then
    printf '%s' "$_ln" | grep -q 'Supplicant state: COMPLETED' || return 0
  fi
  _s=$(_ssid_from_line "$_ln")
  _valid_ssid "$_s" && printf '%s' "$_s"
  return 0
}

ssid_via_wpa() {
  command -v wpa_cli >/dev/null 2>&1 || return 1
  _o=$(wpa_cli -i "$(wifi_iface)" status 2>/dev/null) || return 1
  printf '%s\n' "$_o" | grep -q '^wpa_state=COMPLETED' || return 0
  _s=$(printf '%s\n' "$_o" | sed -nE 's/^ssid=(.*)$/\1/p' | head -n1)
  _valid_ssid "$_s" && printf '%s' "$_s"
  return 0
}

# first station Wi-Fi interface name (wlan0 on most devices); hotspot ifaces excluded
wifi_iface() {
  _i=$(ip -o link show 2>/dev/null | sed -nE 's/^[0-9]+:[[:space:]]+(wlan[0-9]+)[:@].*/\1/p' | head -n1)
  printf '%s' "${_i:-wlan0}"
}

# stdout: SSID, or empty when not on Wi-Fi.  rc 1: no source could tell (caller must not act)
get_ssid() {
  for _m in iw cmd dumpsys wpa; do
    if _r=$(ssid_via_$_m); then
      printf '%s' "$_m" > "$SSID_CACHE" 2>/dev/null
      [ -n "$_r" ] && _clean_ssid "$_r"
      return 0
    fi
  done
  return 1
}

# network class: wifi | cellular | none  (best effort)
# $1 = ssid already resolved (non-empty => definitely on Wi-Fi)
# Android's own "default network" policy rule (prio ~22000):
#   "from all fwmark 0x0/0xffff iif lo lookup wlan0"
# names the interface the system actually uses right now. Reliable and cheap.
default_iface() {
  ip rule show 2>/dev/null | sed -nE 's/.*from all fwmark 0x0\/0xffff iif lo lookup ([^ ]+).*/\1/p' | head -n1
}
iface_class() {
  case "$1" in
    wlan[0-9]*) printf 'wifi' ;;
    rmnet*|ccmni*|seth*|pdp*|v4-rmnet*|r_rmnet*|rmnet_data*) printf 'cellular' ;;
    *) return 1 ;;
  esac
}

net_class() {
  [ -n "$1" ] && { printf 'wifi'; return; }
  _di=$(default_iface)
  if [ -n "$_di" ] && iface_class "$_di"; then return; fi
  _addrs=$(ip -o addr show 2>/dev/null)
  # station Wi-Fi with an address (wlanN only; swlan/ap/softap = hotspot, ignored)
  if printf '%s\n' "$_addrs" | grep -E '^[0-9]+:[[:space:]]+wlan[0-9]+[[:space:]]' | grep -qE ' inet |inet6 .* scope global'; then
    printf 'wifi'; return
  fi
  # mobile data ifaces (Qualcomm rmnet*, MTK ccmni*, Unisoc seth*/pdp*), v4 or global v6
  if printf '%s\n' "$_addrs" | grep -E '^[0-9]+:[[:space:]]+(rmnet|ccmni|seth|pdp|v4-rmnet|r_rmnet)' | grep -qE ' inet |inet6 .* scope global'; then
    printf 'cellular'; return
  fi
  printf 'none'
}

# fills _ssid/_net. Cheap interface check first; the (slow) SSID lookup only runs
# when a station Wi-Fi interface actually has an address (or nothing else is up).
detect_net() {
  _ssid=""
  if ! _ssid=$(get_ssid); then _ssid=""; _net=unknown; return; fi
  if [ -n "$_ssid" ]; then _net=wifi; return; fi
  _net=$(net_class "")
  # Wi-Fi sources all say "not connected": a leftover wlan address must not count as Wi-Fi
  if [ "$_net" = "wifi" ]; then
    _di=$(default_iface)
    case "$_di" in wlan*) _net=wifi ;; "") _net=none ;; *) _net=$(iface_class "$_di" || echo none) ;; esac
  fi
}

# ---- matching --------------------------------------------------------------
# returns 0 if ssid matches list (supports exact, prefix*, *suffix, * wildcard)
ssid_in_list() {
  _ssid="$1"
  [ -s "$SSID_LIST" ] || return 1
  while IFS= read -r pat || [ -n "$pat" ]; do
    pat=$(printf '%s' "$pat" | tr -d '\r')
    [ -z "$pat" ] && continue
    # trim surrounding quotes allowed in list
    pat=$(printf '%s' "$pat" | sed -e 's/^"//' -e 's/"$//')
    pat=$(_unescape_ssid "$pat")
    case "$pat" in
      '*') return 0 ;;
      *'*')
        _p=${pat%\*}
        case "$_ssid" in "$_p"*) return 0 ;; esac ;;
      '*'*)
        _p=${pat#\*}
        case "$_ssid" in *"$_p") return 0 ;; esac ;;
      *)
        [ "$_ssid" = "$pat" ] && return 0 ;;
    esac
  done < "$SSID_LIST"
  return 1
}

# decide target: "start" | "stop" | "keep"
decide() {
  _ssid="$1"; _net="$2"
  _mode=$(get SMART_MODE stop_on_match)
  if [ "$_net" = "unknown" ]; then printf 'keep'; return; fi   # fail-safe: can't tell -> do nothing
  if [ "$_net" = "none" ]; then
    printf '%s' "$(get SMART_ON_NO_NET keep)"; return
  fi
  if [ "$_net" = "cellular" ]; then
    printf '%s' "$(get SMART_ON_CELLULAR start)"; return
  fi
  # wifi
  if [ -z "$_ssid" ]; then
    # unknown ssid on wifi -> keep current, never mis-toggle
    printf 'keep'; return
  fi
  if ssid_in_list "$_ssid"; then
    [ "$_mode" = "stop_on_match" ] && printf 'stop' || printf 'start'
  else
    [ "$_mode" = "stop_on_match" ] && printf 'start' || printf 'stop'
  fi
}

write_smart_state() { # DECISION SSID REASON
  {
    echo "ssid=$2"
    echo "decision=$1"
    echo "reason=$3"
    echo "at=$(date '+%Y-%m-%d %H:%M:%S')"
  } > "$SMART_STATE"
}

apply_decision() { # DECISION SSID NET
  _dec="$1"; _ssid="$2"; _net="$3"
  # priority: disable file > manual (handled by "only act on change") > smart
  if [ -f "$DISABLE_FILE" ]; then
    write_smart_state "keep" "$_ssid" "disable 文件存在，不动作"; return
  fi
  case "$_dec" in
    start)
      if ! is_running; then
        _wasp=0; [ "$(get_state)" = "paused_by_smart" ] && { _wasp=1; set_state stopped; }  # lift our own pause
        logi "smart: ssid='$_ssid' net=$_net -> start"
        if "$DIR/core.sh" start --force >/dev/null 2>&1 && is_running; then
          write_smart_state start "$_ssid" "按规则启动"
        else
          # keep our pause mark so the daemon keeps retrying
          [ "$_wasp" = "1" ] && ! is_running && set_state paused_by_smart
          write_smart_state start "$_ssid" "按规则启动失败，见日志"
        fi
      else
        [ "$(get_state)" = "paused_by_smart" ] && set_state running
        write_smart_state start "$_ssid" "已在运行"
      fi
      ;;
    stop)
      if is_running; then
        logi "smart: ssid='$_ssid' net=$_net -> pause"
        "$DIR/core.sh" stop
        set_state paused_by_smart
        write_smart_state stop "$_ssid" "按规则暂停"
      else
        set_state paused_by_smart
        write_smart_state stop "$_ssid" "已停止，标记为智能暂停"
      fi
      ;;
    keep|*)
      write_smart_state keep "$_ssid" "保持现状" ;;
  esac
}

# ---- daemon singleton helpers ---------------------------------------------
daemon_pid() {
  _p=$(cat "$SMART_PID" 2>/dev/null)
  [ -n "$_p" ] && [ -d "/proc/$_p" ] || return 1
  # make sure the pid really is our daemon (pid reuse after reboot)
  tr '\0' ' ' < "/proc/$_p/cmdline" 2>/dev/null | grep -q 'smart.sh daemon' || return 1
  printf '%s' "$_p"
}
daemon_running() { daemon_pid >/dev/null 2>&1; }

ensure_daemon() {
  if [ "$(get SMART off)" != "on" ]; then return 0; fi
  daemon_running && return 0
  setsid nohup sh "$DIR/smart.sh" daemon >/dev/null 2>&1 < /dev/null &
  _n=0; while [ "$_n" -lt 10 ]; do nap 0.1; daemon_running && return 0; _n=$(( _n + 1 )); done
  daemon_running
}

kill_daemon() {
  _p=$(daemon_pid) && kill "$_p" 2>/dev/null
  # stragglers (older versions started without a pid file)
  pkill -f "$DIR/smart.sh daemon" 2>/dev/null
  rm -f "$SMART_PID"
}

# smart switched off: lift our own pause so the core runs normally again
release_pause() {
  if [ "$(get_state)" = "paused_by_smart" ]; then
    set_state stopped
    logi "smart: disabled -> lifting smart pause, starting core"
    "$DIR/core.sh" start --force >/dev/null 2>&1
  fi
  rm -f "$SMART_STATE"
}

# ---- daemon loop -----------------------------------------------------------
# Single process, polling only. (The old `ip monitor` subshell ran a second copy
# of the state machine with its own variables, so both copies fired start/stop
# concurrently, and the core's own route changes re-triggered it.)
daemon() {
  if daemon_running && [ "$(daemon_pid)" != "$$" ]; then exit 0; fi
  printf '%s' "$$" > "$SMART_PID"
  trap 'rm -f "$SMART_PID"; exit 0' INT TERM
  logi "smart: daemon start pid=$$ (mode=$(get SMART_MODE stop_on_match))"

  _pending=""; _pending_since=0; _last_key=""; _burst=0; _tick=0
  _fails=0; _next_try=0

  while :; do
    if [ "$(get SMART off)" != "on" ]; then
      logi "smart: disabled, daemon exit"
      break
    fi
    # another daemon took over (e.g. pid file rewritten) -> step down
    [ "$(cat "$SMART_PID" 2>/dev/null)" = "$$" ] || { logw "smart: pid file changed, exit"; exit 0; }

    # cheap 1s check: default-network rule + Wi-Fi/mobile addresses. Full detection runs
    # when it changes, then 3 more times 1s apart (SSID/addresses settle after the link
    # event), and every 10s as a safety net.
    _fp=$(default_iface)" "$(ip -o addr show 2>/dev/null | grep -E '^[0-9]+:[[:space:]]+(wlan[0-9]+|rmnet|ccmni|seth|pdp|v4-rmnet|r_rmnet)' | awk '{print $2,$4}' | tr '\n' ' ')
    _tick=$(( _tick + 1 ))
    if [ "$_fp" != "${_last_fp-x}" ]; then _last_fp="$_fp"; _burst=4; fi
    if [ "$_burst" -gt 0 ] || [ "$_tick" -ge 10 ] || [ -z "$_pending" ]; then
      [ "$_burst" -gt 0 ] && _burst=$(( _burst - 1 ))
      _tick=0
      detect_net
    fi
    _dec=$(decide "$_ssid" "$_net")
    _key="$_net|$_ssid|$_dec"
    _now=$(date '+%s')
    _debounce=$(get SMART_DEBOUNCE 3)

    # debounce: the network (net+ssid) must be stable for >= debounce seconds
    if [ "$_key" != "$_pending" ]; then
      _pending="$_key"; _pending_since="$_now"
    elif [ "$(( _now - _pending_since ))" -ge "$_debounce" ]; then
      if [ "$_key" != "$_last_key" ]; then
        # network / rule outcome changed: act (a manual start/stop holds until the next change)
        _last_key="$_key"; _fails=0; _next_try=0
        if [ "$_dec" != "keep" ]; then
          apply_decision "$_dec" "$_ssid" "$_net"
        else
          write_smart_state keep "$_ssid" "网络=$_net 保持现状"
        fi
      elif [ "$_dec" = "start" ] && [ "$(get_state)" = "paused_by_smart" ] && ! is_running \
           && [ ! -f "$DISABLE_FILE" ] && [ "$_now" -ge "$_next_try" ]; then
        # we paused it and should be running now, but the start didn't take (failed,
        # lock busy, ...): keep retrying with backoff 5/15/30/60/120s instead of giving up
        logw "smart: still paused while rule says start -> retry"
        apply_decision start "$_ssid" "$_net"
        if is_running; then _fails=0; _next_try=0; else
          _fails=$(( _fails + 1 ))
          case "$_fails" in 1) _d=5;; 2) _d=15;; 3) _d=30;; 4) _d=60;; *) _d=120;; esac
          _next_try=$(( _now + _d ))
          write_smart_state start "$_ssid" "启动失败，${_d}s 后重试（第${_fails}次）"
        fi
      fi
    fi
    sleep 1
  done
  rm -f "$SMART_PID"
}

json_bool() { [ "$1" = "1" ] && printf 'true' || printf 'false'; }
state_val() { sed -n "s/^$1=//p" "$SMART_STATE" 2>/dev/null | head -n1; }

# ---- one-time migration: SSIDs saved by <=1.6.1 as \xNN escapes -> real UTF-8 ----
migrate_ssid_list() {
  grep -q '\\[xX][0-9A-Fa-f][0-9A-Fa-f]' "$SSID_LIST" 2>/dev/null || return 0
  : > "$SSID_LIST.tmp"
  while IFS= read -r _l || [ -n "$_l" ]; do
    _l=$(printf '%s' "$_l" | tr -d '\r'); [ -z "$_l" ] && continue
    _l=$(_unescape_ssid "$_l")
    grep -qxF -- "$_l" "$SSID_LIST.tmp" 2>/dev/null || printf '%s\n' "$_l" >> "$SSID_LIST.tmp"
  done < "$SSID_LIST"
  mv -f "$SSID_LIST.tmp" "$SSID_LIST"
  logi "smart: ssid.list migrated (escaped bytes decoded to UTF-8)"
}
migrate_ssid_list

# ---- subcommands -----------------------------------------------------------
case "$1" in
  daemon) daemon ;;
  ensure) ensure_daemon && printf '{%s}\n' "$(jkv status ok)" || printf '{%s}\n' "$(jkv status error)" ;;
  kill)   kill_daemon; printf '{%s}\n' "$(jkv status ok)" ;;

  diag)
    echo "default rule iface : $(default_iface)"
    echo "net_class          : $(net_class "")"
    echo "--- ip rule (default network) ---"; ip rule show 2>/dev/null | grep -E 'iif lo lookup' | head -n5
    echo "--- addresses ---"; ip -o addr show 2>/dev/null | grep -E '^[0-9]+:[[:space:]]+(wlan|rmnet|ccmni|seth|pdp|v4-)' | awk '{print $2,$3,$4,$NF}'
    echo "--- iw link ---"; iw dev "$(wifi_iface)" link 2>&1 | head -n 4
    echo "--- cmd wifi status ---"; cmd wifi status 2>&1 | head -n 8
    echo "--- dumpsys mWifiInfo ---"; dumpsys wifi 2>/dev/null | grep -m1 -E 'mWifiInfo[[:space:]]+SSID:' | cut -c1-300
    echo "--- detected ---"; detect_net; echo "net=$_net ssid=$_ssid decision=$(decide "$_ssid" "$_net")"
    echo "daemon running: $(daemon_running && echo yes || echo no)"
    echo "--- smart.state ---"; cat "$SMART_STATE" 2>/dev/null
    ;;

  status)
    _live=0; for a in "$@"; do [ "$a" = "--live" ] && _live=1; done
    _en=$(get SMART off)
    if [ "$_live" = "0" ] && [ "$_en" != "on" ]; then
      [ "$JSON" = "1" ] && printf '{%s}\n' "$(jkv enabled off)" || echo "smart: off"
      exit 0
    fi
    detect_net
    _dec=$(decide "$_ssid" "$_net")
    _in=0; [ -n "$_ssid" ] && ssid_in_list "$_ssid" && _in=1
    _dr=0; daemon_running && _dr=1
    if [ "$JSON" = "1" ]; then
      printf '{%s,%s,%s,%s,%s,%s,%s,%s,%s,%s}\n' \
        "$(jkv ssid "${_ssid:-}")" \
        "$(jkv net "$_net")" \
        "$(jkv mode "$(get SMART_MODE stop_on_match)")" \
        "$(jkv would "$_dec")" \
        "$(jkv enabled "$_en")" \
        "$(jkv_raw in_list "$(json_bool $_in)")" \
        "$(jkv_raw daemon "$(json_bool $_dr)")" \
        "$(jkv last "$(state_val decision)")" \
        "$(jkv reason "$(state_val reason)")" \
        "$(jkv at "$(state_val at)")"
    else
      echo "smart: enabled=$_en mode=$(get SMART_MODE stop_on_match) daemon=$_dr"
      echo "  ssid    : ${_ssid:-<unknown>}"
      echo "  net     : $_net"
      echo "  in list : $_in"
      echo "  decision: $_dec"
      [ -f "$SMART_STATE" ] && { echo "  --- last ---"; cat "$SMART_STATE"; }
    fi
    ;;

  set)
    shift
    _smart_changed=""
    for kv in "$@"; do
      _k=${kv%%=*}; _v=${kv#*=}
      [ "$_k" = "$kv" ] && continue
      [ "$_k" = "--json" ] && continue
      # keys are A-Z_ only; values may not contain newline or '#'
      printf '%s' "$_k" | grep -qE '^[A-Z_][A-Z0-9_]*$' || continue
      _v=$(printf '%s' "$_v" | tr -d '\n\r#')
      if grep -qE "^[[:space:]]*$_k=" "$SETTINGS" 2>/dev/null; then
        _tmp="$SETTINGS.tmp"
        awk -v k="$_k" -v v="$_v" 'BEGIN{re="^[ \t]*" k "="} $0 ~ re {print k "=" v; next} {print}' "$SETTINGS" > "$_tmp" \
          && cat "$_tmp" > "$SETTINGS" && rm -f "$_tmp"
      else
        printf '%s=%s\n' "$_k" "$_v" >> "$SETTINGS"
      fi
      [ "$_k" = "SMART" ] && _smart_changed="$_v"
    done
    # SMART toggled: start/stop the daemon right away (no reboot needed)
    case "$_smart_changed" in
      on)  ensure_daemon ;;
      off) kill_daemon; release_pause ;;
    esac
    printf '{%s}\n' "$(jkv status ok)"
    ;;

  ssid)
    case "$2" in
      list)
        if [ "$JSON" = "1" ]; then
          printf '['; _f=1
          while IFS= read -r l || [ -n "$l" ]; do [ -z "$l" ] && continue
            [ "$_f" = 1 ] || printf ','; printf '"%s"' "$(json_esc "$l")"; _f=0
          done < "$SSID_LIST"; printf ']\n'
        else cat "$SSID_LIST"; fi ;;
      add)
        _name="$3"
        [ "$_name" = "--json" ] && _name=""
        [ -z "$_name" ] && _name=$(get_ssid)   # "add current wifi"
        if [ -n "$_name" ]; then
          # make sure the file ends with a newline before appending
          [ -s "$SSID_LIST" ] && [ "$(tail -c1 "$SSID_LIST" | od -An -c | tr -d ' ')" != '\n' ] && echo >> "$SSID_LIST"
          grep -qxF -- "$_name" "$SSID_LIST" 2>/dev/null || printf '%s\n' "$_name" >> "$SSID_LIST"
          printf '{%s,%s}\n' "$(jkv status ok)" "$(jkv added "$_name")"
        else
          printf '{%s,%s}\n' "$(jkv status error)" "$(jkv message "未连接 Wi-Fi 或无法读取 SSID")"
        fi ;;
      remove)
        _name="$3"
        grep -vxF -- "$_name" "$SSID_LIST" > "$SSID_LIST.tmp" 2>/dev/null
        mv -f "$SSID_LIST.tmp" "$SSID_LIST"     # grep exits 1 when list becomes empty: still replace
        printf '{%s,%s}\n' "$(jkv status ok)" "$(jkv removed "$_name")" ;;
      *) echo "usage: smart.sh ssid {list|add [name]|remove <name>}"; exit 2 ;;
    esac ;;

  *) echo "usage: smart.sh {daemon|ensure|kill|status [--live]|set K=V...|ssid ...} [--json]"; exit 2 ;;
esac
