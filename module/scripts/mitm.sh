#!/system/bin/sh
# mitm.sh — backing for the app's MITM page (HTTPS decryption by the concord core).
# The app builds everything (CA, the `mitm:` section, module / script files) and hands the
# files over; this script only places them, rebuilds the runtime config and handles trust.
# Usage:
#   mitm.sh status --json          -> {"home","ca","section","boot","name"}
#   mitm.sh put <src> <rel>        -> copy an app file to <core_home>/mitm/<rel> (0600)
#   mitm.sh rm <rel>               -> delete <core_home>/mitm/<rel> (file or dir)
#   mitm.sh section <src>|--off    -> install / remove the generated `mitm:` section
#   mitm.sh state <src>            -> save the page's state (mitm/state.json)
#   mitm.sh apply [--json]         -> rebuild the runtime config, restart the core when it runs
#   mitm.sh trust <ca.pem> <hash>  -> trust the CA system-wide now and after every boot
#   mitm.sh untrust                -> stop trusting it
#   mitm.sh boot                   -> service.sh: re-apply trust once the system is up
#   mitm.sh export                 -> copy ca.crt to /sdcard/Download/Clarity_MITM_CA.crt
#   mitm.sh hits [n]               -> the last n [MITM] lines of the log
# The user's config.yaml is never written: override.sh merges section.yaml into run/config.runtime.yaml.

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"

M_DIR="$DATA_DIR/mitm"
SECTION="$M_DIR/section.yaml"
CERT_DIR="$DATA_DIR/cacerts"           # system CAs + ours, bind-mounted over the system stores
SYS=/system/etc/security/cacerts
APEX=/apex/com.android.conscrypt/cacerts
mkdir -p "$M_DIR" 2>/dev/null; chmod 700 "$M_DIR" 2>/dev/null

JSON=0
for a in "$@"; do [ "$a" = "--json" ] && JSON=1; done

home() { printf '%s/mitm' "$(core_home)"; }
safe_rel() { case "$1" in ''|/*|*..*) return 1;; esac; return 0; }
ok() { if [ "$JSON" = 1 ]; then printf '{%s,%s}\n' "$(jkv status ok)" "$(jkv message "$1")"; else echo "ok: $1"; fi; }
bad() { if [ "$JSON" = 1 ]; then printf '{%s,%s}\n' "$(jkv status error)" "$(jkv message "$1")"; else echo "error: $1" >&2; fi; exit 1; }

# run "$@" inside the mount namespace of pid $1
nse() {
  _p=$1; shift
  if command -v nsenter >/dev/null 2>&1; then nsenter --mount="/proc/$_p/ns/mnt" -- "$@"
  else _bb=$(find_busybox); [ -n "$_bb" ] && "$_bb" nsenter --mount="/proc/$_p/ns/mnt" -- "$@"; fi
}

bound_here() { grep -q "Clarity/cacerts" /proc/self/mountinfo 2>/dev/null; }

# CERT_DIR = the stock CAs (rebuilt when nothing is bound yet, so OS updates are picked up) + ours
build_certs() {
  if ! bound_here || [ ! -f "$M_DIR/cacerts.ok" ]; then
    if bound_here; then return 1; fi
    rm -rf "$CERT_DIR"; mkdir -p "$CERT_DIR" || return 1
    if [ -d "$APEX" ]; then cp -f "$APEX"/* "$CERT_DIR"/ 2>/dev/null
    else cp -f "$SYS"/* "$CERT_DIR"/ 2>/dev/null; fi
    ls "$CERT_DIR" | grep -q . || { rm -rf "$CERT_DIR"; return 1; }
    : > "$M_DIR/cacerts.ok"
  fi
  _old=$(cat "$M_DIR/trust.name" 2>/dev/null)
  [ -n "$_old" ] && rm -f "$CERT_DIR/$_old"
  rm -f "$M_DIR/trust.name"
  if [ -f "$M_DIR/trust.on" ] && [ -s "$M_DIR/ca.pem" ]; then
    _h=$(cat "$M_DIR/trust.hash" 2>/dev/null)
    case "$_h" in [0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]) ;; *) return 1;; esac
    _i=0
    while [ -f "$CERT_DIR/$_h.$_i" ] && [ "$_i" -lt 9 ]; do _i=$((_i + 1)); done
    cp -f "$M_DIR/ca.pem" "$CERT_DIR/$_h.$_i" && printf '%s' "$_h.$_i" > "$M_DIR/trust.name"
  fi
  chown -R 0:0 "$CERT_DIR" 2>/dev/null
  chmod 755 "$CERT_DIR"; chmod 644 "$CERT_DIR"/* 2>/dev/null
  chcon -R u:object_r:system_file:s0 "$CERT_DIR" 2>/dev/null
  return 0
}

# bind CERT_DIR over the system stores in every mount namespace that does not have it yet
# (init, zygotes and every running app; apps started later inherit it from zygote)
bind_all() {
  [ -d "$CERT_DIR" ] || return 1
  _seen=" "; _n=0
  for _d in /proc/[0-9]*; do
    _p=${_d#/proc/}
    _ns=$(readlink "$_d/ns/mnt" 2>/dev/null) || continue
    case "$_seen" in *" $_ns "*) continue;; esac
    _seen="$_seen$_ns "
    grep -q "Clarity/cacerts" "$_d/mountinfo" 2>/dev/null && continue
    nse "$_p" /system/bin/sh -c "[ -d $APEX ] && mount --bind $CERT_DIR $APEX; [ -d $SYS ] && mount --bind $CERT_DIR $SYS" >/dev/null 2>&1 && _n=$((_n + 1))
  done
  logi "mitm: CA store bound in $_n namespaces"
  return 0
}

case "$1" in
  status)
    _h=$(home)
    _ca=false; [ -s "$_h/ca.crt" ] && [ -s "$_h/ca.key" ] && _ca=true
    _sec=false; [ -s "$SECTION" ] && _sec=true
    _boot=false; [ -f "$M_DIR/trust.on" ] && _boot=true
    printf '{%s,%s,%s,%s,%s}\n' "$(jkv home "$_h")" "$(jkv_raw ca $_ca)" "$(jkv_raw section $_sec)" "$(jkv_raw boot $_boot)" "$(jkv name "$(cat "$M_DIR/trust.name" 2>/dev/null)")"
    ;;
  put)
    safe_rel "$3" || bad "bad path"
    [ -f "$2" ] || bad "no source"
    _t="$(home)/$3"
    mkdir -p "$(dirname "$_t")" && cp -f "$2" "$_t.tmp" && mv -f "$_t.tmp" "$_t" && chmod 600 "$_t" || bad "write failed"
    ok "$3"
    ;;
  rm)
    safe_rel "$2" || bad "bad path"
    rm -rf "$(home)/$2"; ok "$2"
    ;;
  section)
    if [ "$2" = "--off" ]; then rm -f "$SECTION"; ok "off"
    else
      [ -f "$2" ] || bad "no source"
      cp -f "$2" "$SECTION.tmp" && mv -f "$SECTION.tmp" "$SECTION" && chmod 600 "$SECTION" || bad "write failed"
      ok "saved"
    fi
    ;;
  state)
    [ -f "$2" ] || bad "no source"
    cp -f "$2" "$M_DIR/state.json.tmp" && mv -f "$M_DIR/state.json.tmp" "$M_DIR/state.json" && chmod 600 "$M_DIR/state.json" || bad "write failed"
    ok "saved"
    ;;
  export)
    _h=$(home); [ -s "$_h/ca.crt" ] || bad "还没有证书"
    _d=/sdcard/Download; mkdir -p "$_d" 2>/dev/null
    cp -f "$_h/ca.crt" "$_d/Clarity_MITM_CA.crt" && chmod 644 "$_d/Clarity_MITM_CA.crt" || bad "导出失败"
    ok "$_d/Clarity_MITM_CA.crt"
    ;;
  apply)
    sh "$DIR/override.sh" build >/dev/null 2>&1 || bad "运行配置生成失败"
    if is_running; then
      sh "$DIR/core.sh" restart >/dev/null 2>&1
      is_running && ok "已重启内核" || bad "内核重启失败，请查看日志"
    else ok "已保存，下次启动生效"; fi
    ;;
  trust)
    [ -s "$2" ] || bad "no certificate"
    cp -f "$2" "$M_DIR/ca.pem" && chmod 644 "$M_DIR/ca.pem"
    printf '%s' "$3" > "$M_DIR/trust.hash"
    : > "$M_DIR/trust.on"
    build_certs || bad "无法准备系统证书目录"
    bind_all
    ok "$(cat "$M_DIR/trust.name" 2>/dev/null)"
    ;;
  untrust)
    rm -f "$M_DIR/trust.on"
    [ -d "$CERT_DIR" ] && build_certs
    rm -f "$M_DIR/ca.pem" "$M_DIR/trust.hash"
    ok "off"
    ;;
  boot)
    [ -f "$M_DIR/trust.on" ] || exit 0
    _w=0
    while [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ] && [ "$_w" -lt 180 ]; do sleep 2; _w=$((_w + 2)); done
    rm -f "$M_DIR/cacerts.ok"            # fresh boot: rebuild from the stock store
    build_certs && bind_all
    ;;
  hits)
    _n=$2; case "$_n" in ''|*[!0-9]*) _n=200;; esac
    [ -f "$LOG_FILE" ] && grep -a '\[MITM\]' "$LOG_FILE" 2>/dev/null | tail -n "$_n"
    exit 0
    ;;
  *) echo "usage: mitm.sh {status|put|rm|section|state|export|apply|trust|untrust|boot|hits}"; exit 2 ;;
esac
