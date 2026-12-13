#!/system/bin/sh
# core.sh — lifecycle: start / stop / restart / status [--json]
# Responsibility: run the Concord core with the USER's config untouched; wait for readiness.
# Depends on: lib.sh, concord binary, iptables. External cmds carry timeouts.

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"
# status/start are short-lived: read settings.ini once
case "$1" in status|start|stop|restart|traffic) settings_load ;; esac

START_TS_FILE="$RUN_DIR/start.ts"
LAST_ERR="$RUN_DIR/last_error"
fail() { loge "$1"; printf '%s' "${2:-$1}" > "$LAST_ERR" 2>/dev/null; }

# ---- preflight ------------------------------------------------------------
preflight() {
  # binary
  _bin=$(bin_path)
  if [ ! -x "$_bin" ]; then
    # try runtime download if enabled
    if [ "$(get CORE_DOWNLOAD on)" = "on" ]; then
      logi "preflight: binary missing, attempting runtime download"
      "$DIR/update.sh" core --json >/dev/null 2>&1
    fi
  fi
  _bin=$(bin_path)
  if [ ! -x "$_bin" ]; then
    fail "preflight: concord binary not executable at $_bin" "未安装 Concord 内核，请放置 bin/concord 或在概览页下载"
    return 1
  fi
  # config present
  _cfg=$(cfg_path)
  if [ ! -f "$_cfg" ]; then
    fail "preflight: config not found at $_cfg" "未找到配置文件 $_cfg"
    return 1
  fi
  # runtime copy with the mode-specific adjustments (user file untouched)
  if ! sh "$DIR/override.sh" build; then
    fail "preflight: cannot build runtime config" "无法生成运行配置，请检查 config.yaml 格式"
    return 1
  fi
  # proxy mode vs. config consistency (ports, tun.enable, loop protection)
  if ! _pm=$("$DIR/proxy.sh" check); then
    fail "preflight: mode $(proxy_mode): $_pm" "$_pm"
    return 1
  fi
  # TUN device node (tun / mixed)
  if mode_needs_tun && [ ! -c /dev/net/tun ]; then
    fail "preflight: /dev/net/tun missing (kernel CONFIG_TUN?)" "内核缺少 /dev/net/tun，无法使用 TUN，请切换到 TPROXY 或 REDIRECT 模式"
    return 1
  fi
  # Concord home (geodata / providers / its own copy of the profile)
  _h=$(core_home)
  if [ ! -d "$_h" ]; then
    mkdir -p "$_h" 2>/dev/null; chmod 700 "$_h" 2>/dev/null
    # first run: reuse geodata and provider caches from the old mihomo work dir
    _w=$(work_dir)
    for _f in Country.mmdb country.mmdb geoip.metadb ASN.mmdb GeoSite.dat geosite.dat; do
      [ -f "$_w/$_f" ] || continue
      case "$_f" in country.mmdb) _t=Country.mmdb ;; geosite.dat) _t=GeoSite.dat ;; *) _t=$_f ;; esac
      [ -f "$_h/$_t" ] || cp -f "$_w/$_f" "$_h/$_t" 2>/dev/null
    done
    for _d in providers ruleset rules; do
      [ -d "$_w/$_d" ] && [ ! -d "$_h/$_d" ] && cp -rf "$_w/$_d" "$_h/$_d" 2>/dev/null
    done
    logi "preflight: created core home $_h"
  fi
  # no duplicate process
  if is_running; then
    logw "preflight: already running (pid $(running_pid))"
    return 2
  fi
  return 0
}

# ---- config validation (concord -t -c), never mutate user config ----------
# exit 0 + {"warnings":[...]} when it loads; exit 1 + {"error":"..."} when not
validate() {
  _bin=$(bin_path); _cfg=$(cfg_eff)
  "$_bin" -t -c "$_cfg" > "$RUN_DIR/validate.last" 2>&1
}

# cached validation: re-run concord -t only when the USER's config, the binary
# or the DNS override changes. A mode switch only rewrites tun.enable / ports,
# so it no longer costs a full `concord -t` (which loads geodata, seconds).
_vkey() {
  printf '%s-%s-%s-%s-%s' "$(md5sum "$(cfg_path)" 2>/dev/null | cut -d' ' -f1)" "$(stat -c %Y "$(bin_path)" 2>/dev/null)" \
    "$(get CONFIG_OVERRIDE on)" "$(get DNS_MODE config)" "$(md5sum "$DATA_DIR/mitm/section.yaml" 2>/dev/null | cut -c1-8)"
}
# status only: read the last result, never run concord -t -> true|false|null
validate_peek() {
  _c="$RUN_DIR/validate.cache"
  [ -f "$_c" ] || { printf 'null'; return; }
  if [ "$(head -n1 "$_c")" != "$(_vkey)" ]; then printf 'null'; return; fi
  [ "$(sed -n 2p "$_c")" = "1" ] && printf 'true' || printf 'false'
}
validate_cached() {
  _cfg=$(cfg_eff); _b=$(bin_path); _c="$RUN_DIR/validate.cache"
  [ -x "$_b" ] || return 1
  _key=$(_vkey)
  if [ -f "$_c" ] && [ "$(head -n1 "$_c")" = "$_key" ]; then
    [ "$(sed -n 2p "$_c")" = "1" ]; return
  fi
  if validate >/dev/null 2>&1; then _r=1; else _r=0; fi
  printf '%s\n%s\n' "$_key" "$_r" > "$_c"
  [ "$_r" = "1" ]
}

# ---- start ----------------------------------------------------------------
# flags: --force  = override a smart pause (manual / smart daemon)
#        --manual = explicit user action: also clears a self-disable (watchdog/anti-brick)
do_start() {
  _force=0; _manual=0
  for _a in "$@"; do
    case "$_a" in --force) _force=1;; --manual) _force=1; _manual=1;; esac
  done

  acquire_lock || { logw "start: another instance holds the lock"; return 1; }
  trap 'release_lock' EXIT INT TERM

  rotate_logs

  # smart pause state must not be overridden by a plain start (boot / watchdog)
  if [ "$_force" != "1" ] && [ "$(get_state)" = "paused_by_smart" ]; then
    logi "start: skipped, paused_by_smart"
    return 0
  fi

  # a user pressing "start" means "I want it running": lift the self-disable
  if [ "$_manual" = "1" ] && [ -f "$DISABLE_FILE" ]; then
    logi "start: manual start -> removing disable file"
    rm -f "$DISABLE_FILE" "$RUN_DIR/boot.fails" 2>/dev/null
  fi

  # ENABLE only controls auto-start at boot (service.sh); it never blocks a start here
  if [ -f "$DISABLE_FILE" ]; then
    logi "start: disabled (disable file present)"
    set_state disabled
    return 1
  fi

  preflight
  _pf=$?
  [ "$_pf" = "2" ] && return 0            # already running
  [ "$_pf" != "0" ] && { loge "start: preflight failed"; return 1; }

  # concord -t loads geodata/providers and takes seconds: only re-run it when
  # config.yaml or the binary changed since the last successful check
  logi "start: validating config"
  if ! validate_cached; then
    validate >/dev/null 2>&1   # refresh validate.last with the error text for the log/UI
    fail "start: config validation FAILED — not starting, user config untouched" "运行配置校验未通过：$(sed -n 's/.*"error"[[:space:]]*:[[:space:]]*"\(.*\)".*/\1/p' "$RUN_DIR/validate.last" 2>/dev/null | head -n1 | cut -c1-160)"
    return 1
  fi

  _bin=$(bin_path); _dir=$(core_home); _cfg=$(rt_cfg)
  _mode=$(proxy_mode)
  logi "start: launching concord (run -d $_dir -c $_cfg, mode=$_mode)"

  # iptables modes: run the core under a dedicated gid so the rules can skip its own traffic
  _wrap=""
  if mode_needs_ipt; then
    _bb=$(find_busybox); _gid=$(get CORE_GID "$CORE_GID_DEFAULT")
    if [ -n "$_bb" ]; then
      if "$_bb" setuidgid "0:$_gid" true 2>/dev/null; then _wrap="$_bb setuidgid 0:$_gid"
      elif "$_bb" setuidgid root:net_admin true 2>/dev/null; then _wrap="$_bb setuidgid root:net_admin"
      fi
    fi
    [ -z "$_wrap" ] && logw "start: cannot set core gid; relying on routing-mark from config.yaml"
  fi

  # background launch, detached, output to log
  rm -f "$LAST_ERR"
  setsid nohup $_wrap "$_bin" run -d "$_dir" -c "$_cfg" >> "$LOG_FILE" 2>&1 < /dev/null &
  _pid=$!
  nap 0.3
  if [ ! -d "/proc/$_pid" ]; then fail "start: concord exited immediately, see log above" "内核启动后立即退出，请查看日志"; return 1; fi
  printf '%s' "$_pid" > "$PID_FILE"
  date '+%s' > "$START_TS_FILE"

  # OOM protection (best effort)
  _oom=$(get OOM_ADJ "")
  if [ -n "$_oom" ] && [ -w "/proc/$_pid/oom_score_adj" ]; then
    printf '%s' "$_oom" > "/proc/$_pid/oom_score_adj" 2>/dev/null
  fi

  # readiness wait
  if wait_ready "$_pid"; then
    # transparent-proxy rules for tproxy / redirect
    if mode_needs_ipt; then
      if ! _pe=$("$DIR/proxy.sh" up); then
        fail "start: proxy rules failed: $_pe" "${_pe:-代理规则写入失败}"
        kill -TERM "$_pid" 2>/dev/null; nap 0.5; kill -KILL "$_pid" 2>/dev/null
        rm -f "$PID_FILE"; return 1
      fi
    fi
    set_state running
    logi "start: ready (pid $_pid)"
    # launch watchdog if enabled
    # (not when the watchdog itself restarted us: killing it would reset its counter)
    if { [ "$(get WATCHDOG on)" = "on" ] || mode_needs_ipt; } && [ -z "$MIHOMO_FROM_WATCHDOG" ]; then
      pkill -f "$DIR/watchdog.sh" 2>/dev/null
      setsid nohup sh "$DIR/watchdog.sh" >/dev/null 2>&1 < /dev/null &
    fi
    return 0
  else
    fail "start: readiness timeout/failed" "内核未能在超时时间内就绪，请查看日志"
    # don't leave a half-started core behind
    if [ -d "/proc/$_pid" ]; then kill -TERM "$_pid" 2>/dev/null; nap 0.5; kill -KILL "$_pid" 2>/dev/null; fi
    rm -f "$PID_FILE"
    return 1
  fi
}

# ---- readiness ------------------------------------------------------------
# process alive; if controller configured, poll it.
wait_ready() {
  _pid="$1"
  _timeout=$(get READY_TIMEOUT 30)
  _addr=$(controller_addr)
  _secret=$(controller_secret)
  _dev=$(tun_device)
  _t=0; _timeout=$(( _timeout * 4 ))
  while [ "$_t" -lt "$_timeout" ]; do
    if [ ! -d "/proc/$_pid" ]; then
      loge "wait_ready: process exited early"
      return 1
    fi
    _ok=1
    # controller probe
    if [ -n "$_addr" ]; then
      if ! probe_controller "$_addr" "$_secret"; then _ok=0; fi
    fi
    [ "$_ok" = "1" ] && return 0
    nap 0.25
    _t=$(( _t + 1 ))
  done
  # if no probes were applicable, process-alive is enough
  [ -d "/proc/$_pid" ] && return 0
  return 1
}

probe_controller() {
  _addr="$1"; _secret="$2"
  # addr like 127.0.0.1:9090 ; build url
  _url="http://$_addr/version"
  if command -v curl >/dev/null 2>&1; then
    if [ -n "$_secret" ]; then
      curl -s -m 1 -H "Authorization: Bearer $_secret" "$_url" >/dev/null 2>&1
    else
      curl -s -m 1 "$_url" >/dev/null 2>&1
    fi
  elif command -v wget >/dev/null 2>&1; then
    wget -q -T 2 -O /dev/null "$_url" 2>/dev/null
  else
    return 0   # no probe tool => don't block readiness on it
  fi
}

# ---- stop -----------------------------------------------------------------
do_stop() {
  acquire_lock || logw "stop: lock busy, continuing"
  # stop watchdog first
  pkill -f "$DIR/watchdog.sh" 2>/dev/null
  # remove iptables rules BEFORE the core goes away, so traffic is never black-holed
  "$DIR/proxy.sh" down >/dev/null 2>&1
  _pid=$(running_pid)
  if [ -n "$_pid" ]; then
    logi "stop: SIGTERM pid $_pid"
    kill -TERM "$_pid" 2>/dev/null
    _t=0   # 0.1s steps, up to 5s for concord to shut down
    while [ "$_t" -lt 50 ] && [ -d "/proc/$_pid" ]; do nap 0.1; _t=$(( _t + 1 )); done
    if [ -d "/proc/$_pid" ]; then
      logw "stop: SIGKILL pid $_pid"
      kill -KILL "$_pid" 2>/dev/null
      nap 0.2
    fi
  else
    logi "stop: no running process"
  fi
  rm -f "$PID_FILE" 2>/dev/null

  # confirm tun device gone (best effort; do NOT delete user routes/rules)
  _dev=$(tun_device)
  if [ -n "$_dev" ] && ip link show "$_dev" >/dev/null 2>&1; then
    logw "stop: TUN device '$_dev' still present; Concord did not remove it; module routes are already cleared"
  fi
  [ "$(get_state)" != "paused_by_smart" ] && set_state stopped
  release_lock
  return 0
}

do_restart() { do_stop; release_lock; do_start --force; }

# ---- status ---------------------------------------------------------------
uptime_secs() {
  [ -f "$START_TS_FILE" ] || { printf '0'; return; }
  _s=$(cat "$START_TS_FILE" 2>/dev/null); _n=$(date '+%s')
  printf '%s' "$(( _n - _s ))"
}

core_version() {
  _b=$(bin_path); [ -x "$_b" ] || { printf 'not installed'; return; }
  _vc="$RUN_DIR/version.cache"; _k=$(stat -c %Y "$_b" 2>/dev/null)
  if [ -f "$_vc" ] && [ "$(head -n1 "$_vc")" = "$_k" ]; then sed -n 2p "$_vc"; return; fi
  # concord has no -v: label saved by update.sh, else the running controller's /version
  _v=$(core_version_label)
  if [ -z "$_v" ] && is_running && [ -n "$(controller_addr)" ] && command -v curl >/dev/null 2>&1; then
    _s=$(controller_secret)
    _j=$(curl -s -m 1 ${_s:+-H "Authorization: Bearer $_s"} "http://$(controller_addr)/version" 2>/dev/null)
    _v=$(printf '%s' "$_j" | sed -n 's/.*"version"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
  fi
  [ -z "$_v" ] && { printf 'concord'; return; }
  printf '%s\n%s\n' "$_k" "$_v" > "$_vc"; printf '%s' "$_v"
}

do_status_json() {
  ensure_rt
  _run=false; _pid=""; _up=0
  _rss=0
  if is_running; then _run=true; _pid=$(running_pid); _up=$(uptime_secs)
    # resident memory of the core, kB (/proc is one read)
    _rss=$(awk '/^VmRSS:/{print $2; exit}' "/proc/$_pid/status" 2>/dev/null)
    case "$_rss" in ''|*[!0-9]*) _rss=0 ;; esac
  fi
  _state=$(get_state)
  _ver=$(core_version)
  _dev=$(tun_device); _tun=false
  [ -n "$_dev" ] && ip link show "$_dev" >/dev/null 2>&1 && _tun=true
  _ctrl=$(controller_addr)
  # validation result from cache only (concord -t runs at start / on save)
  _val=$(validate_peek)

  printf '{'
  printf '%s,' "$(jkv_raw running "$_run")"
  printf '%s,' "$(jkv_raw pid "${_pid:-0}")"
  printf '%s,' "$(jkv_raw uptime "$_up")"
  printf '%s,' "$(jkv_raw rss "$_rss")"
  printf '%s,' "$(jkv state "$_state")"
  printf '%s,' "$(jkv version "$_ver")"
  printf '%s,' "$(jkv_raw tun "$_tun")"
  printf '%s,' "$(jkv controller "$_ctrl")"
  printf '%s,' "$(jkv_raw config_valid "$_val")"
  _rules=false; [ -f "$RUN_DIR/proxy.state" ] && _rules=true
  printf '%s,' "$(jkv mode "$(proxy_mode)")"
  printf '%s,' "$(jkv_raw rules "$_rules")"
  printf '%s,' "$(jkv secret "$(controller_secret)")"
  printf '%s'  "$(jkv last_error "$(cat "$LAST_ERR" 2>/dev/null)")"
  printf '}\n'
}

# traffic totals + connection count from the controller (fallback for the WebUI)
do_traffic() {
  _addr=$(controller_addr); _sec=$(controller_secret)
  [ -n "$_addr" ] && is_running || { printf '{}\n'; return; }
  _u="http://$_addr/connections"; _o=""
  if command -v curl >/dev/null 2>&1; then
    _o=$(curl -s -m 2 ${_sec:+-H "Authorization: Bearer $_sec"} "$_u" 2>/dev/null)
  else
    _bb=$(find_busybox)
    [ -n "$_bb" ] && _o=$("$_bb" wget -q -T 2 -O - ${_sec:+--header "Authorization: Bearer $_sec"} "$_u" 2>/dev/null)
  fi
  [ -n "$_o" ] || { printf '{}\n'; return; }
  _d=$(printf '%s' "$_o" | sed -nE 's/.*"downloadTotal":([0-9]+).*/\1/p' | head -n1)
  _up=$(printf '%s' "$_o" | sed -nE 's/.*"uploadTotal":([0-9]+).*/\1/p' | head -n1)
  _c=$(printf '%s' "$_o" | grep -o '"chains"' | wc -l)
  printf '{"down":%s,"up":%s,"conns":%s}\n' "${_d:-0}" "${_up:-0}" "${_c:-0}"
}

do_status_text() {
  echo "Clarity (Concord) status"
  echo "  state     : $(get_state)"
  if is_running; then
    echo "  running   : yes (pid $(running_pid))"
    echo "  uptime    : $(uptime_secs)s"
  else
    echo "  running   : no"
  fi
  echo "  version   : $(core_version)"
  echo "  mode      : $(proxy_mode)$([ -f "$RUN_DIR/proxy.state" ] && echo ' (rules active)')"
  echo "  controller: $(controller_addr)"
  if validate_cached; then echo "  config    : valid"; else echo "  config    : INVALID"; fi
  echo "  --- recent log ---"
  tail -n 8 "$LOG_FILE" 2>/dev/null
}

# ---- dispatch -------------------------------------------------------------
JSON=0
for a in "$@"; do [ "$a" = "--json" ] && JSON=1; done

case "$1" in
  start)   shift; do_start "$@" ;;
  stop)    do_stop ;;
  restart) do_restart ;;
  status)
    if [ "$JSON" = "1" ]; then do_status_json; else do_status_text; fi
    ;;
  traffic) do_traffic ;;
  *) echo "usage: core.sh {start|stop|restart|status [--json]}"; exit 2 ;;
esac
