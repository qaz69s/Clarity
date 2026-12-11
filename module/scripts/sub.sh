#!/system/bin/sh
# sub.sh — hosted config (托管配置): pull a full config.yaml from a URL, manually or on a schedule.
# Usage:
#   sub.sh status [--json]                 -> url / name / interval / last update / traffic info
#   sub.sh set url=<u> name=<n> interval=<hours>   (empty url = remove hosting; config.yaml untouched)
#   sub.sh update [--auto]                 -> download, keep node subscriptions added in the editor,
#                                             validate, backup+replace config.yaml, restart core if running
#   sub.sh ensure | kill | daemon          -> schedule loop (only runs when url set and interval > 0)
# Values live in $DATA_DIR/sub/ (one file per key) so URLs with '#' or '&' survive untouched.
# Depends on: lib.sh, config.sh, core.sh.

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"

SUB_DIR="$DATA_DIR/sub"
SUB_PID="$RUN_DIR/sub.pid"
SUB_LOCK="$RUN_DIR/sub.lock"
mkdir -p "$SUB_DIR" 2>/dev/null
chmod 700 "$SUB_DIR" 2>/dev/null

JSON=0
for a in "$@"; do [ "$a" = "--json" ] && JSON=1; done

rd()  { cat "$SUB_DIR/$1" 2>/dev/null; }
wr()  { printf '%s' "$2" > "$SUB_DIR/$1" 2>/dev/null; chmod 600 "$SUB_DIR/$1" 2>/dev/null; }
now() { date +%s; }
num() { case "$1" in ''|*[!0-9]*) printf '%s' "${2:-0}";; *) printf '%s' "$1";; esac; }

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

# ---- update ----------------------------------------------------------------
result() { # status message
  wr last_status "$1"; wr last_msg "$2"
  [ "$JSON" = "1" ] && printf '{%s,%s}\n' "$(jkv status "$1")" "$(jkv message "$2")" || echo "$1: $2"
}

do_update() {
  [ -n "$(rd url)" ] || { result error "未设置托管配置链接"; return 1; }
  # one update at a time (manual tap while the timer fires); stale lock after 5 min
  if ! mkdir "$SUB_LOCK" 2>/dev/null; then
    _age=$(( $(now) - $(date -r "$SUB_LOCK" +%s 2>/dev/null || echo 0) ))
    if [ "$_age" -gt 300 ]; then rm -rf "$SUB_LOCK"; mkdir "$SUB_LOCK" 2>/dev/null || { result busy "正在更新中"; return 1; }
    else result busy "正在更新中"; return 1; fi
  fi
  update_locked "$@"; _rc=$?
  rm -rf "$SUB_LOCK"
  return $_rc
}

update_locked() {
  _auto=0; for a in "$@"; do [ "$a" = "--auto" ] && _auto=1; done
  _url=$(rd url)
  wr last_try "$(now)"
  _t="$RUN_DIR/sub.yaml"; _h="$RUN_DIR/sub.hdr"
  if ! fetch "$_url" "$_t" "$_h"; then
    rm -f "$_t" "$_h"
    logw "sub: download failed"
    result error "下载失败或内容为空，请检查链接 / 网络"; return 1
  fi
  chmod 600 "$_t"
  parse_userinfo "$_h" || { for k in upload download total expire; do rm -f "$SUB_DIR/info_$k"; done; }
  if [ -z "$(rd interval)" ]; then
    _hint=$(parse_interval_hint "$_h"); [ -n "$_hint" ] && wr interval_hint "$_hint"
  fi
  rm -f "$_h"
  tr -d '\r' < "$_t" > "$_t.x" && mv -f "$_t.x" "$_t"
  _cfg=$(cfg_path)
  cp -f "$_t" "$_t.plain"
  merge_local "$_cfg" "$_t"
  # unchanged? nothing to save or restart
  if [ -f "$_cfg" ] && cmp -s "$_t" "$_cfg"; then
    mv -f "$_t.plain" "$SUB_DIR/last.yaml"; chmod 600 "$SUB_DIR/last.yaml"
    rm -f "$_t"; wr last_ok "$(now)"
    result ok "已是最新"; return 0
  fi
  _r=$("$DIR/config.sh" save --file "$_t" 2>&1)
  case "$_r" in
    *'"status":"ok"'*) ;;
    *)
      # merged copy failed to validate -> try the hosted file alone
      if [ -f "$_t.plain" ] && ! cmp -s "$_t.plain" "$_t" 2>/dev/null; then
        logw "sub: merged config invalid, retrying without local providers"
        _r=$("$DIR/config.sh" save --file "$_t.plain" 2>&1)
      fi
      ;;
  esac
  case "$_r" in
    *'"status":"ok"'*) mv -f "$_t.plain" "$SUB_DIR/last.yaml"; chmod 600 "$SUB_DIR/last.yaml"; rm -f "$_t" ;;
    *)
      rm -f "$_t" "$_t.plain"
      _e=$(printf '%s' "$_r" | sed -n 's/.*"error":"\(.*\)".*/\1/p; s/.*"message":"\(.*\)".*/\1/p' | head -n1 | cut -c1-300)
      loge "sub: hosted config rejected: $_e"
      result invalid "配置校验未通过，未替换：${_e:-未知错误}"; return 1
      ;;
  esac
  wr last_ok "$(now)"
  logi "sub: config.yaml updated from hosted url (auto=$_auto)"
  if is_running; then
    "$DIR/core.sh" restart >/dev/null 2>&1
    result ok "已更新并重启内核"
  else
    result ok "已更新，启动内核后生效"
  fi
}

# ---- schedule loop ---------------------------------------------------------
daemon_pid() {
  _p=$(cat "$SUB_PID" 2>/dev/null)
  [ -n "$_p" ] && [ -d "/proc/$_p" ] || return 1
  tr '\0' ' ' < "/proc/$_p/cmdline" 2>/dev/null | grep -q 'sub.sh daemon' || return 1
  printf '%s' "$_p"
}
daemon_running() { daemon_pid >/dev/null 2>&1; }
wanted() { [ -n "$(rd url)" ] && [ "$(num "$(rd interval)" 0)" -gt 0 ]; }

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
  sleep 60   # let the network come up after boot before the first check
  while wanted; do
    _iv=$(( $(num "$(rd interval)" 0) * 3600 ))
    _last=$(num "$(rd last_ok)" 0)
    _try=$(num "$(rd last_try)" 0)
    _n=$(now)
    # due: interval since the last success; after a failure wait at least 30 min before retrying
    if [ $(( _n - _last )) -ge "$_iv" ] && [ $(( _n - _try )) -ge 1800 ]; then
      do_update --auto >/dev/null 2>&1
    fi
    sleep 300
  done
  logi "sub: schedule loop exit (no url / interval 0)"
  rm -f "$SUB_PID"
}

# ---- status / set ----------------------------------------------------------
do_status() {
  _iv=$(rd interval); _ivh=$(rd interval_hint)
  if [ "$JSON" = "1" ]; then
    printf '{%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s}\n' \
      "$(jkv url "$(rd url)")" "$(jkv name "$(rd name)")" \
      "$(jkv_raw interval "$(num "$_iv" -1)")" "$(jkv_raw interval_hint "$(num "$_ivh" 0)")" \
      "$(jkv_raw last_ok "$(num "$(rd last_ok)" 0)")" "$(jkv_raw last_try "$(num "$(rd last_try)" 0)")" \
      "$(jkv last_status "$(rd last_status)")" "$(jkv last_msg "$(rd last_msg)")" \
      "$(jkv_raw upload "$(num "$(rd info_upload)" 0)")" "$(jkv_raw download "$(num "$(rd info_download)" 0)")" \
      "$(jkv_raw total "$(num "$(rd info_total)" 0)")" "$(jkv_raw expire "$(num "$(rd info_expire)" 0)")" \
      "$(jkv_raw scheduled "$(daemon_running && echo true || echo false)")"
  else
    echo "url=$(rd url)"; echo "name=$(rd name)"; echo "interval=$_iv"
    echo "last_ok=$(rd last_ok) last_try=$(rd last_try) status=$(rd last_status) msg=$(rd last_msg)"
    echo "scheduled=$(daemon_running && echo yes || echo no)"
  fi
}

do_set() {
  shift
  for kv in "$@"; do
    case "$kv" in
      url=*)
        _v="${kv#url=}"
        case "$_v" in ''|http://*|https://*) ;; *) printf '{%s,%s}\n' "$(jkv status error)" "$(jkv message "无效链接")"; return 1;; esac
        if [ "$_v" != "$(rd url)" ]; then
          for k in last_ok last_try last_status last_msg info_upload info_download info_total info_expire interval_hint last.yaml; do rm -f "$SUB_DIR/$k"; done
        fi
        if [ -z "$_v" ]; then rm -f "$SUB_DIR/url"; else wr url "$_v"; fi ;;
      name=*)     wr name "${kv#name=}" ;;
      interval=*) _v=$(num "${kv#interval=}" 0); [ "$_v" -gt 720 ] && _v=720; wr interval "$_v" ;;
    esac
  done
  ensure_daemon
  printf '{%s}\n' "$(jkv status ok)"
}

case "$1" in
  status) do_status ;;
  set)    do_set "$@" ;;
  update) shift; do_update "$@" ;;
  ensure) ensure_daemon && printf '{%s}\n' "$(jkv status ok)" || printf '{%s}\n' "$(jkv status error)" ;;
  kill)   kill_daemon; printf '{%s}\n' "$(jkv status ok)" ;;
  daemon) run_daemon ;;
  *) echo "usage: sub.sh {status|set k=v...|update [--auto]|ensure|kill|daemon} [--json]"; exit 2 ;;
esac
