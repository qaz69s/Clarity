#!/system/bin/sh
# FlClash root Wi-Fi watcher.
#
# Runs as root and moves itself out of the app's cgroup, so killing the app (a ColorOS
# recents swipe is a force-stop, low memory, a crash) never takes the watcher down. It
# stops FlClash on an excluded Wi-Fi and starts it again once that Wi-Fi is gone, by
# waking the app's own receiver, so the app itself does not need to be alive.
#
# usage: ssidd.sh <package> [boot]
P="$1"
MODE="$2"
[ -n "$P" ] || exit 1
D=/data/adb/flclash/$P
LIST=$D/ssids
LOG=$D/ssidd.log
PIDF=$D/ssidd.pid
FIFO=$D/ssidd.fifo
RECV=$P/com.follow.clash.RootSsidReceiver
QUICK=$P/com.follow.clash.QuickActionActivity
POLL=15
LEAVE_CONFIRM=3

mkdir -p "$D"
for c in /sys/fs/cgroup/cgroup.procs /acct/cgroup.procs /dev/cpuctl/cgroup.procs; do
  { echo $$ > "$c"; } 2>/dev/null
done

old=$(cat "$PIDF" 2>/dev/null)
if [ -n "$old" ] && [ "$old" != "$$" ] && grep -q ssidd "/proc/$old/cmdline" 2>/dev/null; then
  exit 0
fi
echo $$ > "$PIDF"

log() {
  echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"
  size=$(wc -c < "$LOG" 2>/dev/null)
  if [ "${size:-0}" -gt 131072 ]; then
    tail -n 300 "$LOG" > "$LOG.1" && mv "$LOG.1" "$LOG"
  fi
}

# The SSID as root: no location permission, no app process needed.
cur_ssid() {
  s=$(cmd wifi status 2>/dev/null)
  case "$s" in
    *'connected to "'*)
      s=${s#*connected to \"}
      echo "${s%%\"*}"
      return
      ;;
    *'not connected'*|*'isabled'*)
      return
      ;;
  esac
  dumpsys wifi 2>/dev/null | grep -m 4 'mWifiInfo SSID' | grep COMPLETED | head -n 1 |
    sed -n 's/.*SSID: "\{0,1\}\([^",]*\)"\{0,1\}, BSSID.*/\1/p'
}

is_home() {
  [ -n "$1" ] && [ -f "$LIST" ] && grep -Fxq -e "$1" "$LIST"
}

vpn_up() {
  dumpsys activity services "$P" 2>/dev/null | grep -qE 'service\.(Vpn|Proxy)Service'
}

app_alive() {
  pidof "$P" >/dev/null 2>&1
}

# The allowlists let a background (even force-stopped) app start its foreground service.
wake() {
  cmd deviceidle whitelist +"$P" >/dev/null 2>&1
  cmd deviceidle tempwhitelist -d 60000 "$P" >/dev/null 2>&1
  am broadcast -f 0x10000020 -n "$RECV" -a "com.follow.clash.action.ROOT_SSID_$1" >/dev/null 2>&1
}

do_start() {
  log "start: $1"
  wake START
  i=0
  while [ $i -lt 5 ]; do
    sleep 3
    if vpn_up; then
      log "running"
      WANT=1
      return 0
    fi
    i=$((i + 1))
    if [ $i -eq 2 ] || [ $i -eq 4 ]; then
      am start -n "$QUICK" -a "$P.action.START" >/dev/null 2>&1
    else
      wake START
    fi
  done
  log "start failed"
  return 1
}

do_stop() {
  log "stop: $1"
  WANT=0
  # A dead app has no VPN to stop; do not wake it just to say no.
  if vpn_up || app_alive; then
    wake STOP
  fi
}

cleanup() {
  [ -n "$MON" ] && kill "$MON" 2>/dev/null
  pkill -f "ip -o monitor link address" 2>/dev/null
  [ "$(cat "$PIDF" 2>/dev/null)" = "$$" ] && rm -f "$PIDF"
  rm -f "$FIFO" "$D/state"
  exit 0
}
trap cleanup TERM INT HUP

# Network events wake the loop at once; the poll is only a safety net.
rm -f "$FIFO"
if mkfifo "$FIFO" 2>/dev/null; then
  exec 3<>"$FIFO"
  (
    ip -o monitor link address 2>/dev/null | while read -r line; do
      case "$line" in
        *wlan*|*wifi*|*swlan*) echo w >&3 ;;
      esac
    done
  ) &
  MON=$!
else
  exec 3<>/dev/null
fi

STATE=""
WANT=0
BOOT=0
[ "$MODE" = boot ] && BOOT=1
vpn_up && WANT=1
RN=0
RT=$(date +%s)
log "watcher up, pid $$, mode ${MODE:-normal}"

while :; do
  if [ -n "$STATE" ]; then
    read -r -t $POLL -u3 _ 2>/dev/null || sleep 0
    # Coalesce a burst of events into one check.
    while read -r -t 1 -u3 _ 2>/dev/null; do :; done
  fi
  [ -f "$LIST" ] || { log "no excluded Wi-Fi left, exit"; break; }
  [ -d "/data/data/$P" ] || { log "package gone, exit"; break; }

  S=$(cur_ssid)
  if is_home "$S"; then NOW=home; else NOW=away; fi

  if [ "$NOW" != "$STATE" ]; then
    if [ "$NOW" = away ] && [ "$STATE" = home ]; then
      # A Wi-Fi blip or a roam must not start the proxy: confirm the leave.
      sleep $LEAVE_CONFIRM
      if is_home "$(cur_ssid)"; then
        continue
      fi
    fi
    PREV=$STATE
    STATE=$NOW
    echo "$NOW" > "$D/state"
    log "wifi '${S:-none}' -> $NOW"
    if [ "$NOW" = home ]; then
      do_stop "on excluded Wi-Fi '$S'"
    elif [ -n "$PREV" ] || [ $BOOT = 1 ]; then
      do_start "left excluded Wi-Fi"
    fi
    BOOT=0
    continue
  fi

  if [ "$STATE" = away ]; then
    if vpn_up; then
      WANT=1
    elif [ $WANT = 1 ]; then
      if app_alive; then
        # The app is alive and the proxy is off: the user stopped it. Respect that.
        WANT=0
        log "stopped by user"
      else
        now=$(date +%s)
        if [ $((now - RT)) -gt 300 ]; then RN=0; RT=$now; fi
        RN=$((RN + 1))
        if [ $RN -le 3 ]; then
          do_start "app was killed away from home"
        fi
      fi
    fi
  fi
done
cleanup
