#!/system/bin/sh
# lib.sh — shared helpers: logging, settings read, json output, locks.
# Depends on: toybox/busybox base commands only. No bashisms.
# Sourced by every other script. Idempotent.

MODDIR_DEFAULT=/data/adb/modules/Clarity
DATA_DIR=/data/adb/Clarity

SETTINGS="$DATA_DIR/settings.ini"
RUN_DIR="$DATA_DIR/run"
LOG_DIR="$DATA_DIR/logs"
LOG_FILE="$LOG_DIR/module.log"
PID_FILE="$RUN_DIR/core.pid"
STATE_FILE="$RUN_DIR/state"          # stopped | running | paused_by_smart | disabled
BOOT_MARK="$RUN_DIR/boot.mark"       # anti-brick: "last boot started but not completed"
LOCK_FILE="$RUN_DIR/core.lock"
SMART_STATE="$RUN_DIR/smart.state"   # last decision + ssid + reason
DISABLE_FILE="$DATA_DIR/disable"     # user hard-disable (also module root disable file)

mkdir -p "$RUN_DIR" "$LOG_DIR" 2>/dev/null

# ---- settings -------------------------------------------------------------
# get KEY [default]  -> prints value from settings.ini (KEY=VALUE), trims inline comment
# settings_load: read settings.ini once into shell vars (one awk) for short-lived
# scripts; long-running daemons don't call it and keep reading the file each time.
_S_LOADED=0
settings_load() {
  _S_LOADED=0
  [ -f "$SETTINGS" ] || { _S_LOADED=1; return 0; }
  eval "$(awk '
    /^[[:space:]]*[A-Z_][A-Z0-9_]*=/ {
      k=$0; sub(/^[[:space:]]*/,"",k); v=k; sub(/=.*/,"",k); sub(/^[^=]*=/,"",v)
      sub(/[[:space:]]*#.*$/,"",v); sub(/^[[:space:]]+/,"",v); sub(/[[:space:]]+$/,"",v)
      if (seen[k]++) next
      gsub(/\047/,"\047\\\047\047",v); printf "_S_%s=\047%s\047\n", k, v
    }' "$SETTINGS" 2>/dev/null)"
  _S_LOADED=1
}
get() {
  _k="$1"; _d="$2"
  if [ "$_S_LOADED" = 1 ]; then
    eval "_v=\${_S_$_k-}"
    [ -z "$_v" ] && _v="$_d"
    printf '%s' "$_v"; return
  fi
  [ -f "$SETTINGS" ] || { printf '%s' "$_d"; return; }
  _v=$(grep -E "^[[:space:]]*$_k=" "$SETTINGS" 2>/dev/null | head -n1 | cut -d= -f2-)
  # strip trailing inline comment and surrounding whitespace
  _v=$(printf '%s' "$_v" | sed -e 's/[[:space:]]*#.*$//' -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//')
  [ -z "$_v" ] && _v="$_d"
  printf '%s' "$_v"
}

# ---- paths resolved from settings ----------------------------------------
cfg_path()  { get CONFIG_PATH "$DATA_DIR/config.yaml"; }
# runtime copy the core runs with (override.sh); readers prefer it when present
rt_cfg()    { printf '%s' "$RUN_DIR/config.runtime.yaml"; }
# rebuild the runtime copy when config.yaml or settings.ini changed since it was made
ensure_rt() {
  _rt="$RUN_DIR/config.runtime.yaml"; _src=$(cfg_path)
  _ov="${DIR:-$MODDIR_DEFAULT/scripts}/override.sh"
  if [ ! -f "$_rt" ] || [ "$_src" -nt "$_rt" ] || [ "$SETTINGS" -nt "$_rt" ] || [ "$_ov" -nt "$_rt" ] || [ "$DATA_DIR/mitm/section.yaml" -nt "$_rt" ]; then
    sh "$_ov" build >/dev/null 2>&1
  fi
}
cfg_eff()   { if [ -f "$RUN_DIR/config.runtime.yaml" ]; then printf '%s' "$RUN_DIR/config.runtime.yaml"; else cfg_path; fi; }
work_dir()  { get WORK_DIR "$DATA_DIR"; }
# Concord's home (-d): it COPIES the -c profile to <home>/config.yaml and owns that
# file, so it must never be the directory holding the user's config.yaml.
# Geodata, provider caches and fake-ip cache live here. Default: $DATA_DIR/core
core_home() {
  _h=$(get CORE_HOME "$DATA_DIR/core")
  # safety: never let the core overwrite the user's own config.yaml
  if [ "$_h/config.yaml" = "$(cfg_path)" ] || [ "${_h%/}" = "$DATA_DIR" ]; then _h="$DATA_DIR/core"; fi
  printf '%s' "$_h"
}
bin_path() {
  [ -n "$BIN_PATH_OVERRIDE" ] && { printf '%s' "$BIN_PATH_OVERRIDE"; return; }
  _b=$(get BIN_PATH "")
  if [ -n "$_b" ]; then printf '%s' "$_b"; return; fi
  # module dir may vary by root solution; fall back to known default
  if [ -x "$MODDIR/bin/concord" ]; then printf '%s' "$MODDIR/bin/concord"; return; fi
  printf '%s' "$MODDIR_DEFAULT/bin/concord"
}
# Concord has no -v: a binary is usable when `concord run -h` prints its usage
core_ok() { # [BIN]
  _cb="${1:-$(bin_path)}"
  [ -x "$_cb" ] || return 1
  "$_cb" run -h 2>&1 | grep -q 'concord run'
}
# version label saved by update.sh next to the binary
core_version_label() { head -n1 "$(bin_path).version" 2>/dev/null; }

# ---- logging --------------------------------------------------------------
# log LEVEL MESSAGE...
log() {
  _lvl="$1"; shift
  _ts=$(date '+%Y-%m-%d %H:%M:%S')
  printf '%s [%s] %s\n' "$_ts" "$_lvl" "$*" >> "$LOG_FILE" 2>/dev/null
}
logi() { log INFO  "$@"; }
logw() { log WARN  "$@"; }
loge() { log ERROR "$@"; }

# ---- log rotation ---------------------------------------------------------
rotate_logs() {
  _max_kb=$(get LOG_MAX_SIZE_KB 2048)
  _keep=$(get LOG_KEEP 3)
  [ -f "$LOG_FILE" ] || return 0
  _sz=$(( $(wc -c < "$LOG_FILE" 2>/dev/null || echo 0) / 1024 ))
  [ "$_sz" -lt "$_max_kb" ] && return 0
  _i="$_keep"
  while [ "$_i" -gt 1 ]; do
    _p=$(( _i - 1 ))
    [ -f "$LOG_FILE.$_p" ] && mv -f "$LOG_FILE.$_p" "$LOG_FILE.$_i"
    _i="$_p"
  done
  mv -f "$LOG_FILE" "$LOG_FILE.1"
  : > "$LOG_FILE"
}

# ---- sub-second sleep (toybox/busybox accept fractions; fall back to 1s) ----
nap() { sleep "$1" 2>/dev/null || sleep 1; }

# ---- state ----------------------------------------------------------------
set_state() { printf '%s' "$1" > "$STATE_FILE" 2>/dev/null; }
get_state() { [ -f "$STATE_FILE" ] && cat "$STATE_FILE" 2>/dev/null || printf 'stopped'; }

# ---- process ---------------------------------------------------------------
running_pid() {
  [ -f "$PID_FILE" ] || return 1
  _pid=$(cat "$PID_FILE" 2>/dev/null)
  [ -n "$_pid" ] || return 1
  if [ -d "/proc/$_pid" ]; then printf '%s' "$_pid"; return 0; fi
  return 1
}
is_running() { running_pid >/dev/null 2>&1; }

# ---- locking: mkdir lock holding the owner pid; stale locks are reclaimed ----
# No file descriptors are used, so child processes (concord, watchdog) can never inherit it.
LOCK_DIR="$RUN_DIR/core.lock.d"
acquire_lock() {
  _n=0
  while [ "$_n" -lt 10 ]; do
    if mkdir "$LOCK_DIR" 2>/dev/null; then printf '%s' "$$" > "$LOCK_DIR/pid"; return 0; fi
    _op=$(cat "$LOCK_DIR/pid" 2>/dev/null)
    # owner dead (or no pid recorded) -> reclaim
    if [ -z "$_op" ] || [ ! -d "/proc/$_op" ]; then rm -rf "$LOCK_DIR"; continue; fi
    sleep 1; _n=$(( _n + 1 ))
  done
  return 1
}
release_lock() {
  _op=$(cat "$LOCK_DIR/pid" 2>/dev/null)
  [ "$_op" = "$$" ] && rm -rf "$LOCK_DIR"
}

# ---- json helpers (minimal, string values escaped for quotes/backslash) ---
_NL='
'
_TAB=$(printf '\011'); _CR=$(printf '\015'); _ESC=$(printf '\033')
json_esc() {
  # fast path: nothing to escape -> no fork
  case "$1" in
    *[\\\"]*|*"$_NL"*|*"$_TAB"*|*"$_CR"*|*"$_ESC"*) ;;
    *) printf '%s' "$1"; return ;;
  esac
  printf '%s' "$1" | awk 'BEGIN{ORS=""} {gsub(/\033\[[0-9;]*m/,""); gsub(/\r/,""); gsub(/\\/,"\\\\"); gsub(/"/,"\\\""); gsub(/\t/,"\\t"); if (NR>1) printf "\\n"; print}'
}
# jkv KEY VALUE  -> "key":"value"
jkv() { printf '"%s":"' "$1"; json_esc "$2"; printf '"'; }
# jkv_raw KEY RAWJSON -> "key":raw  (for numbers/booleans/objects)
jkv_raw() { printf '"%s":%s' "$1" "$2"; }

# ---- config field reader (flat top-level scalar from yaml, best-effort) ---
# yaml_get KEY  -> value of a top-level "key: value" line (no nesting)
# top-level scalar only (an indented "secret:" inside a provider must not match)
yaml_get() {
  _f=$(cfg_eff)
  [ -f "$_f" ] || return 1
  grep -E "^$1:" "$_f" 2>/dev/null | head -n1 \
    | sed -e "s/^$1:[[:space:]]*//" -e 's/[[:space:]]*#.*$//' \
          -e 's/^"//' -e 's/"$//' -e "s/^'//" -e "s/'$//" \
          -e 's/[[:space:]]*$//'
}

# tun enabled? reads tun: \n enable: true (two-line nested, best-effort)
tun_enabled() {
  _f=$(cfg_eff)
  [ -f "$_f" ] || return 1
  awk '
    /^[[:space:]]*tun:[[:space:]]*$/ {intun=1; next}
    intun && /^[^[:space:]]/ {intun=0}
    intun && /^[[:space:]]+enable:[[:space:]]*true/ {print "1"; exit}
  ' "$_f" 2>/dev/null | grep -q 1
}

# tun device name from the runtime config (tun.device); override.sh adds
# TUN_DEVICE when the config has none
tun_device() {
  _f=$(cfg_eff)
  [ -f "$_f" ] || return 1
  awk '
    /^[[:space:]]*tun:[[:space:]]*$/ {intun=1; next}
    intun && /^[^[:space:]]/ {intun=0}
    intun && /^[[:space:]]+device:[[:space:]]*/ {
      sub(/^[[:space:]]+device:[[:space:]]*/,""); sub(/[[:space:]]*#.*$/,"");
      gsub(/"/,""); print; exit
    }
  ' "$_f" 2>/dev/null
}

# nested scalar: yaml_nested SECTION KEY  (one level, e.g. dns listen)
yaml_nested() {
  _f=$(cfg_eff)
  [ -f "$_f" ] || return 1
  awk -v sec="$1" -v key="$2" '
    $0 ~ "^" sec ":[[:space:]]*$" {ins=1; next}
    ins && /^[^[:space:]#]/ {ins=0}
    ins && $0 ~ "^[[:space:]]+" key ":" {
      sub("^[[:space:]]+" key ":[[:space:]]*",""); sub(/[[:space:]]+#.*$/,"");
      gsub(/["\047]/,""); sub(/[[:space:]]*$/,""); print; exit
    }
  ' "$_f" 2>/dev/null
}


# ---- proxy mode helpers ---------------------------------------------------
# tun | tproxy | redirect | mixed
# Concord's tun has no auto-route, so every mode is driven by the module's own
# iptables + policy routing:
#   tun   : TCP+UDP marked -> ip rule -> default dev <tun>   (auto-route: false)
#   mixed : TCP via REDIRECT, UDP marked -> tun
proxy_mode() {
  _m=$(get PROXY_MODE tproxy)
  case "$_m" in tun|tproxy|redirect|mixed) printf '%s' "$_m" ;; *) printf 'tproxy' ;; esac
}
mode_needs_tun()  { case "$(proxy_mode)" in tun|mixed) return 0 ;; esac; return 1; }
mode_needs_ipt()  { return 0; }
cfg_tproxy_port() { _p=$(yaml_get "tproxy-port"); printf '%s' "$_p" | grep -E '^[0-9]+$'; }
cfg_redir_port()  { _p=$(yaml_get "redir-port");  printf '%s' "$_p" | grep -E '^[0-9]+$'; }
cfg_routing_mark(){ _p=$(yaml_get "routing-mark"); printf '%s' "$_p" | grep -E '^(0x[0-9A-Fa-f]+|[0-9]+)$'; }
cfg_dns_port() {
  _l=$(yaml_nested dns listen)
  [ -n "$_l" ] || return 1
  printf '%s' "${_l##*:}" | grep -E '^[0-9]+$'
}

# busybox (Magisk / KernelSU / APatch), needed to run the core under a dedicated gid
find_busybox() {
  for _c in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
    [ -x "$_c" ] && { printf '%s' "$_c"; return 0; }
  done
  command -v busybox 2>/dev/null
}
CORE_GID_DEFAULT=3005   # AID_NET_ADMIN: rules skip packets from this gid (the core itself)

# external-controller host:port (top-level)
controller_addr() { yaml_get "external-controller"; }
controller_secret() { yaml_get "secret"; }

# ---- MODDIR resolution (works across root solutions) ----------------------
if [ -z "$MODDIR" ]; then
  if [ -n "$MODPATH" ]; then MODDIR="$MODPATH"
  elif [ -d "$MODDIR_DEFAULT" ]; then MODDIR="$MODDIR_DEFAULT"
  else MODDIR="$(cd "$(dirname "$0")/.." 2>/dev/null && pwd)"
  fi
fi
export MODDIR DATA_DIR
