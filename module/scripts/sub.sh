#!/system/bin/sh
# sub.sh — subscriptions (订阅): each one is a URL that serves a whole config.yaml.
# Several can be saved; one is "in use" and its content is config.yaml. Each has its own
# update interval; the schedule loop refreshes them in the background (no app needed).
# Usage:
#   sub.sh list [--json]                       -> all subscriptions
#   sub.sh add url=<u> [name=<n>] [interval=<h>] [--json]   -> new id (first one becomes in use)
#   sub.sh set <id> [url=..] [name=..] [interval=<hours>] [--json]
#   sub.sh remove <id> [--json]                -> config.yaml untouched
#   sub.sh update <id> [--auto] [--json]       -> download; if in use: merge editor providers, validate, save, restart core
#   sub.sh use <id> [--json]                   -> switch: apply its cached copy (downloads if none)
#   sub.sh ensure | kill | daemon
# Storage: $DATA_DIR/sub/p/<id>/{url,name,interval,last_ok,last_try,last_status,last_msg,info_*,cache.yaml}
#          $DATA_DIR/sub/active (id in use), $DATA_DIR/sub/last.yaml (last applied hosted copy)
# Depends on: lib.sh, config.sh, core.sh.

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"

SUB_DIR="$DATA_DIR/sub"
P_DIR="$SUB_DIR/p"
SUB_PID="$RUN_DIR/sub.pid"
SUB_LOCK="$RUN_DIR/sub.lock"
mkdir -p "$P_DIR" 2>/dev/null
chmod 700 "$SUB_DIR" 2>/dev/null

JSON=0
for a in "$@"; do [ "$a" = "--json" ] && JSON=1; done

PD=""                                   # current profile dir (use_profile)
use_profile() { PD="$P_DIR/$1"; [ -n "$1" ] && [ -d "$PD" ]; }
rd()  { cat "$PD/$1" 2>/dev/null; }
wr()  { printf '%s' "$2" > "$PD/$1" 2>/dev/null; chmod 600 "$PD/$1" 2>/dev/null; }
now() { date +%s; }
num() { case "$1" in ''|*[!0-9]*) printf '%s' "${2:-0}";; *) printf '%s' "$1";; esac; }
active_id() { cat "$SUB_DIR/active" 2>/dev/null; }
ids() { ls -1 "$P_DIR" 2>/dev/null | grep -E '^[0-9]+$' | sort -n; }
out() { # status message [extra json]
  if [ "$JSON" = "1" ]; then printf '{%s,%s%s}\n' "$(jkv status "$1")" "$(jkv message "$2")" "${3:+,$3}"; else echo "$1: $2"; fi
}

# v1 (single hosted config, flat files in sub/) -> profile 1
migrate() {
  [ -f "$SUB_DIR/url" ] || return 0
  mkdir -p "$P_DIR/1"
  for f in url name interval interval_hint last_ok last_try last_status last_msg info_upload info_download info_total info_expire; do
    [ -f "$SUB_DIR/$f" ] && mv -f "$SUB_DIR/$f" "$P_DIR/1/$f"
  done
  printf '1' > "$SUB_DIR/active"
}
migrate

# ---- download --------------------------------------------------------------
# fetch URL OUT HDR -> rc 0 when OUT is non-empty
fetch() {
  _u="$1"; _o="$2"; _h="$3"; _ua="clash.meta"
  rm -f "$_o" "$_h"
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL --connect-timeout 15 -m 90 -A "$_ua" -D "$_h" -o "$_o" "$_u" 2>/dev/null
  else
    _bb=$(find_busybox)
    if [ -n "$_bb" ]; then "$_bb" wget -S -q -T 90 -U "$_ua" -O "$_o" "$_u" 2>"$_h"
    else wget -S -q -T 90 -U "$_ua" -O "$_o" "$_u" 2>"$_h"; fi
  fi
  [ -s "$_o" ]
}

# subscription-userinfo: upload=1; download=2; total=3; expire=4
parse_userinfo() {
  _l=$(tr -d '\r' < "$1" 2>/dev/null | grep -i 'subscription-userinfo' | tail -n1 | sed 's/^[^:]*:[[:space:]]*//')
  [ -n "$_l" ] || return 1
  for k in upload download total expire; do
    _v=$(printf '%s' "$_l" | tr ';' '\n' | sed 's/^[[:space:]]*//' | grep -i "^$k=" | head -n1 | cut -d= -f2 | tr -cd '0-9')
    wr "info_$k" "${_v:-0}"
  done
  return 0
}

# profile-update-interval: <hours>  (used only when the user never set an interval)
parse_interval_hint() {
  tr -d '\r' < "$1" 2>/dev/null | grep -i 'profile-update-interval' | tail -n1 | sed 's/^[^:]*:[[:space:]]*//' | tr -cd '0-9'
}

# ---- keep the editor's own node subscriptions --------------------------------
# provider_names FILE -> names under top-level proxy-providers:
provider_names() {
  awk '
    /^proxy-providers:[[:space:]]*(#.*)?$/ { inb=1; ind=-1; next }
    inb && /^[^[:space:]#]/ { inb=0 }
    inb && /^[[:space:]]*(#.*)?$/ { next }
    inb {
      match($0, /^[[:space:]]*/); i=RLENGTH
      if (ind < 0) ind=i
      if (i == ind) { n=$0; sub(/^[[:space:]]*/,"",n); sub(/:[[:space:]]*(#.*)?$/,"",n); gsub(/^["\047]|["\047]$/,"",n); print n }
    }' "$1" 2>/dev/null
}

# provider_block FILE NAME -> that entry, re-indented to 2 spaces
provider_block() {
  awk -v want="$2" '
    /^proxy-providers:[[:space:]]*(#.*)?$/ { inb=1; ind=-1; next }
    inb && /^[^[:space:]#]/ { inb=0; on=0 }
    !inb { next }
    /^[[:space:]]*(#.*)?$/ { if (on) print ""; next }
    {
      match($0, /^[[:space:]]*/); i=RLENGTH
      if (ind < 0) ind=i
      if (i == ind) { n=$0; sub(/^[[:space:]]*/,"",n); sub(/:[[:space:]]*(#.*)?$/,"",n); gsub(/^["\047]|["\047]$/,"",n); on=(n==want) }
      if (on) print "  " substr($0, ind+1)
    }' "$1" 2>/dev/null | sed -e :a -e '/^\n*$/{$d;N;ba' -e '}'
}

# merge_local OLD NEW -> node subscriptions the user added in the editor (in OLD, but not in the
# previous hosted copy $SUB_DIR/last.yaml) are carried into NEW's proxy-providers section.
# No previous hosted copy (first update) -> nothing is carried over.
merge_local() {
  _old="$1"; _new="$2"
  [ -f "$_old" ] && [ -f "$SUB_DIR/last.yaml" ] || return 0
  _have=$(provider_names "$_new")
  _prev=$(provider_names "$SUB_DIR/last.yaml")
  _blk="$RUN_DIR/sub.merge"; : > "$_blk"
  _added=""
  provider_names "$_old" > "$_blk.names"
  while IFS= read -r n; do
    [ -n "$n" ] || continue
    printf '%s\n' "$_have" | grep -qxF "$n" && continue
    printf '%s\n' "$_prev" | grep -qxF "$n" && continue
    provider_block "$_old" "$n" >> "$_blk"
    _added="$_added $n"
  done < "$_blk.names"
  rm -f "$_blk.names"
  [ -s "$_blk" ] || { rm -f "$_blk"; return 0; }
  if grep -qE '^proxy-providers:[[:space:]]*(#.*)?$' "$_new"; then
    # insert right after the section header, at 2-space indent (matches entries indented 2)
    _ind=$(awk '/^proxy-providers:[[:space:]]*(#.*)?$/{f=1;next} f&&/^[[:space:]]+[^[:space:]#]/{match($0,/^[[:space:]]*/);print RLENGTH;exit} f&&/^[^[:space:]#]/{exit}' "$_new")
    _ind=$(num "$_ind" 2); [ "$_ind" -lt 2 ] && _ind=2
    _pad=$(printf '%*s' "$(( _ind - 2 ))" '')
    awk -v blk="$_blk" -v pad="$_pad" '
      { print }
      !done && /^proxy-providers:[[:space:]]*(#.*)?$/ { while ((getline l < blk) > 0) print (l=="" ? "" : pad l); done=1 }' "$_new" > "$_new.m" && mv -f "$_new.m" "$_new"
  elif grep -qE '^proxy-providers:' "$_new"; then
    logw "sub: hosted config uses inline proxy-providers; local providers not merged:$_added"
    rm -f "$_blk"; return 0
  else
    { printf '\nproxy-providers:\n'; cat "$_blk"; } >> "$_new"
  fi
  rm -f "$_blk"
  logi "sub: kept local providers:$_added"
}

# ---- apply / update ----------------------------------------------------------
result() { # status message  (also recorded on the profile)
  wr last_status "$1"; wr last_msg "$2"; out "$1" "$2"
}

lock() {
  if ! mkdir "$SUB_LOCK" 2>/dev/null; then
    _age=$(( $(now) - $(date -r "$SUB_LOCK" +%s 2>/dev/null || echo 0) ))
    [ "$_age" -gt 300 ] || return 1
    rm -rf "$SUB_LOCK"; mkdir "$SUB_LOCK" 2>/dev/null || return 1
  fi
  return 0
}
unlock() { rm -rf "$SUB_LOCK"; }

# apply_cache -> $PD/cache.yaml becomes config.yaml (editor providers kept); restart core if changed
apply_cache() {
  _t="$RUN_DIR/sub.yaml"
  cp -f "$PD/cache.yaml" "$_t" && chmod 600 "$_t"
  _cfg=$(cfg_path)
  merge_local "$_cfg" "$_t"
  if [ -f "$_cfg" ] && cmp -s "$_t" "$_cfg"; then
    cp -f "$PD/cache.yaml" "$SUB_DIR/last.yaml"; chmod 600 "$SUB_DIR/last.yaml"
    rm -f "$_t"; APPLY_MSG="已是最新"; return 0
  fi
  _r=$("$DIR/config.sh" save --file "$_t" 2>&1)
  case "$_r" in
    *'"status":"ok"'*) ;;
    *) # merged copy invalid -> hosted copy alone
      if ! cmp -s "$PD/cache.yaml" "$_cfg" 2>/dev/null; then
        cp -f "$PD/cache.yaml" "$_t"
        _r=$("$DIR/config.sh" save --file "$_t" 2>&1)
      fi ;;
  esac
  rm -f "$_t"
  case "$_r" in
    *'"status":"ok"'*) ;;
    *)
      _e=$(printf '%s' "$_r" | sed -n 's/.*"error":"\(.*\)".*/\1/p; s/.*"message":"\(.*\)".*/\1/p' | head -n1 | cut -c1-300)
      loge "sub: config rejected: $_e"
      APPLY_MSG="配置校验未通过：${_e:-未知错误}"; return 1 ;;
  esac
  cp -f "$PD/cache.yaml" "$SUB_DIR/last.yaml"; chmod 600 "$SUB_DIR/last.yaml"
  if is_running; then "$DIR/core.sh" restart >/dev/null 2>&1; APPLY_MSG="已更新并重启内核"
  else APPLY_MSG="已更新，启动内核后生效"; fi
  return 0
}

# update_one ID [--auto]   (caller holds the lock)
update_one() {
  use_profile "$1" || { out error "订阅不存在"; return 1; }
  _url=$(rd url)
  [ -n "$_url" ] || { result error "未设置订阅链接"; return 1; }
  wr last_try "$(now)"
  _t="$PD/dl.yaml"; _h="$PD/dl.hdr"
  if ! fetch "$_url" "$_t" "$_h"; then
    rm -f "$_t" "$_h"; logw "sub[$1]: download failed"
    result error "下载失败，请检查链接或网络"; return 1
  fi
  parse_userinfo "$_h" || { for k in upload download total expire; do rm -f "$PD/info_$k"; done; }
  _hint=$(parse_interval_hint "$_h"); [ -n "$_hint" ] && wr interval_hint "$_hint"
  rm -f "$_h"
  tr -d '\r' < "$_t" > "$_t.x" && mv -f "$_t.x" "$_t"
  _old=""; [ -f "$PD/cache.yaml" ] && _old=1
  mv -f "$_t" "$PD/cache.yaml"; chmod 600 "$PD/cache.yaml"
  if [ "$(active_id)" != "$1" ]; then
    wr last_ok "$(now)"; result ok "已更新"; return 0
  fi
  if apply_cache; then wr last_ok "$(now)"; result ok "$APPLY_MSG"; logi "sub[$1]: applied"
  else result invalid "$APPLY_MSG"; return 1; fi
}

do_update() {
  _id="$2"; shift; [ $# -gt 0 ] && shift
  lock || { out busy "正在更新中"; return 1; }
  update_one "$_id" "$@"; _rc=$?
  unlock; return $_rc
}

do_use() {
  _id="$2"
  use_profile "$_id" || { out error "订阅不存在"; return 1; }
  lock || { out busy "正在更新中"; return 1; }
  _prev=$(active_id)
  printf '%s' "$_id" > "$SUB_DIR/active"
  if [ -s "$PD/cache.yaml" ]; then
    if apply_cache; then out ok "已切换到 $(rd name)"; _rc=0
    else printf '%s' "$_prev" > "$SUB_DIR/active"; out invalid "$APPLY_MSG"; _rc=1; fi
  else
    update_one "$_id"; _rc=$?
    [ "$_rc" = 0 ] || printf '%s' "$_prev" > "$SUB_DIR/active"
  fi
  unlock; return $_rc
}

# ---- schedule loop ---------------------------------------------------------
daemon_pid() {
  _p=$(cat "$SUB_PID" 2>/dev/null)
  [ -n "$_p" ] && [ -d "/proc/$_p" ] || return 1
  tr '\0' ' ' < "/proc/$_p/cmdline" 2>/dev/null | grep -q 'sub.sh daemon' || return 1
  printf '%s' "$_p"
}
daemon_running() { daemon_pid >/dev/null 2>&1; }
wanted() {
  for i in $(ids); do use_profile "$i"; [ -n "$(rd url)" ] && [ "$(num "$(rd interval)" 0)" -gt 0 ] && return 0; done
  return 1
}
ensure_daemon() {
  if ! wanted; then kill_daemon; return 0; fi
  daemon_running && return 0
  setsid nohup sh "$DIR/sub.sh" daemon >/dev/null 2>&1 < /dev/null &
  _n=0; while [ "$_n" -lt 10 ]; do nap 0.1; daemon_running && return 0; _n=$(( _n + 1 )); done
  daemon_running
}
kill_daemon() {
  _p=$(daemon_pid) && kill "$_p" 2>/dev/null
  pkill -f "$DIR/sub.sh daemon" 2>/dev/null
  rm -f "$SUB_PID"
}
run_daemon() {
  JSON=0
  echo $$ > "$SUB_PID"
  logi "sub: schedule loop started"
  sleep 60   # let the network come up after boot
  while wanted; do
    for i in $(ids); do
      use_profile "$i" || continue
      _iv=$(( $(num "$(rd interval)" 0) * 3600 ))
      [ "$_iv" -gt 0 ] && [ -n "$(rd url)" ] || continue
      _n=$(now)
      # due since the last success; after a failure wait 30 min before retrying
      if [ $(( _n - $(num "$(rd last_ok)" 0) )) -ge "$_iv" ] && [ $(( _n - $(num "$(rd last_try)" 0) )) -ge 1800 ]; then
        lock && { update_one "$i" --auto >/dev/null 2>&1; unlock; }
      fi
    done
    sleep 300
  done
  logi "sub: schedule loop exit (nothing scheduled)"
  rm -f "$SUB_PID"
}

# ---- list / add / set / remove ------------------------------------------------
item_json() { # id
  use_profile "$1"
  printf '{%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s}' \
    "$(jkv id "$1")" "$(jkv url "$(rd url)")" "$(jkv name "$(rd name)")" \
    "$(jkv_raw interval "$(num "$(rd interval)" 0)")" "$(jkv_raw interval_hint "$(num "$(rd interval_hint)" 0)")" \
    "$(jkv_raw last_ok "$(num "$(rd last_ok)" 0)")" "$(jkv_raw last_try "$(num "$(rd last_try)" 0)")" \
    "$(jkv last_status "$(rd last_status)")" "$(jkv last_msg "$(rd last_msg)")" \
    "$(jkv_raw upload "$(num "$(rd info_upload)" 0)")" "$(jkv_raw download "$(num "$(rd info_download)" 0)")" \
    "$(jkv_raw total "$(num "$(rd info_total)" 0)")" "$(jkv_raw expire "$(num "$(rd info_expire)" 0)")" \
    "$(jkv_raw active "$([ "$(active_id)" = "$1" ] && echo true || echo false)")" \
    "$(jkv_raw cached "$([ -s "$PD/cache.yaml" ] && echo true || echo false)")"
}
do_list() {
  if [ "$JSON" = "1" ]; then
    printf '['; _f=1
    for i in $(ids); do [ "$_f" = 1 ] || printf ','; item_json "$i"; _f=0; done
    printf ']\n'
  else
    for i in $(ids); do use_profile "$i"; echo "$i$([ "$(active_id)" = "$i" ] && echo '*') $(rd name) $(rd url) every=$(rd interval)h last=$(rd last_status)"; done
  fi
}

# apply_kv k=v... onto $PD
apply_kv() {
  for kv in "$@"; do
    case "$kv" in
      url=*)
        _v="${kv#url=}"
        case "$_v" in http://*|https://*) ;; *) out error "无效链接"; return 1;; esac
        if [ "$_v" != "$(rd url)" ]; then
          for k in last_ok last_try last_status last_msg info_upload info_download info_total info_expire interval_hint cache.yaml; do rm -f "$PD/$k"; done
        fi
        wr url "$_v" ;;
      name=*)     wr name "${kv#name=}" ;;
      interval=*) _v=$(num "${kv#interval=}" 0); [ "$_v" -gt 720 ] && _v=720; wr interval "$_v" ;;
    esac
  done
  return 0
}

do_add() {
  shift
  _n=$(( $(ids | tail -n1 | grep -E '^[0-9]+$' || echo 0) + 1 ))
  PD="$P_DIR/$_n"; mkdir -p "$PD"; chmod 700 "$PD"
  wr interval 24
  if ! apply_kv "$@"; then rm -rf "$PD"; return 1; fi
  if [ -z "$(rd url)" ]; then rm -rf "$PD"; out error "无效链接"; return 1; fi
  [ -n "$(rd name)" ] || wr name "订阅 $_n"
  [ -n "$(active_id)" ] && use_profile "$(active_id)" || printf '%s' "$_n" > "$SUB_DIR/active"
  _new="$_n"
  ensure_daemon
  out ok "已添加" "$(jkv id "$_new")"
}

do_set() {
  _id="$2"; shift; [ $# -gt 0 ] && shift
  use_profile "$_id" || { out error "订阅不存在"; return 1; }
  apply_kv "$@" || return 1
  ensure_daemon
  out ok "已保存"
}

do_remove() {
  _id="$2"
  use_profile "$_id" || { out error "订阅不存在"; return 1; }
  rm -rf "$PD"
  [ "$(active_id)" = "$_id" ] && rm -f "$SUB_DIR/active" "$SUB_DIR/last.yaml"
  ensure_daemon
  out ok "已删除"
}

case "$1" in
  list)   do_list ;;
  add)    do_add "$@" ;;
  set)    do_set "$@" ;;
  remove) do_remove "$@" ;;
  update) do_update "$@" ;;
  use)    do_use "$@" ;;
  ensure) ensure_daemon && out ok "" || out error "" ;;
  kill)   kill_daemon; out ok "" ;;
  daemon) run_daemon ;;
  *) echo "usage: sub.sh {list|add k=v..|set <id> k=v..|remove <id>|update <id> [--auto]|use <id>|ensure|kill|daemon} [--json]"; exit 2 ;;
esac
