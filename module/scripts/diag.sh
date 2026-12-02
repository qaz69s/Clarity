#!/system/bin/sh
# diag.sh — read-only diagnostics collector. Shows, never changes.
# Usage: diag.sh            (print to stdout)
#        diag.sh --export   (write a package, print its path as JSON)
# Depends on: lib.sh; ip/curl only for reading. Sensitive fields are redacted.

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"

redact() {
  # redact secret / subscription urls / passwords in a stream
  sed -E \
    -e 's/(secret:[[:space:]]*).*/\1***REDACTED***/I' \
    -e 's/(password:[[:space:]]*).*/\1***REDACTED***/I' \
    -e 's#(https?://[^[:space:]"]+)#***URL-REDACTED***#g'
}

collect() {
  echo "===== Clarity diagnostics ====="
  echo "time        : $(date '+%Y-%m-%d %H:%M:%S %z')"
  echo "android     : $(getprop ro.build.version.release) / sdk $(getprop ro.build.version.sdk)"
  echo "device      : $(getprop ro.product.model) ($(getprop ro.product.device))"
  echo "selinux     : $(getenforce 2>/dev/null)"
  echo

  echo "----- core -----"
  "$DIR/core.sh" status
  echo

  echo "----- runtime config adjustments (diff vs config.yaml) -----"
  sh "$DIR/override.sh" diff 2>/dev/null | redact | head -n 60
  echo
  echo "----- runtime config (tun/dns summary, redacted) -----"
  _cfg=$(cfg_eff)
  if [ -f "$_cfg" ]; then
    echo "[tun]"
    awk '/^[[:space:]]*tun:/{p=1} p&&/^[^[:space:]#]/&&!/^[[:space:]]*tun:/{p=0} p' "$_cfg" | head -n 20 | redact
    echo "[dns]"
    awk '/^[[:space:]]*dns:/{p=1} p&&/^[^[:space:]#]/&&!/^[[:space:]]*dns:/{p=0} p' "$_cfg" | head -n 20 | redact
  else
    echo "config not found: $_cfg"
  fi
  echo

  echo "----- proxy mode -----"
  "$DIR/proxy.sh" check 2>&1
  "$DIR/proxy.sh" status 2>&1
  echo
  echo "----- self test -----"
  sh "$DIR/selftest.sh" 2>/dev/null | sed 's/},{/},\n{/g'
  echo
  echo "----- iptables (CLARITY, counters) -----"
  for _t in mangle nat filter; do echo "[$_t]"; iptables -t "$_t" -nvx -L 2>/dev/null | awk '/^Chain CLARITY/{p=1} /^Chain /&&!/CLARITY/{p=0} p'; done
  echo "[ip6 filter]"; ip6tables -t filter -nvx -L 2>/dev/null | awk '/^Chain CLARITY/{p=1} /^Chain /&&!/CLARITY/{p=0} p'
  echo "targets: $(cat /proc/net/ip_tables_targets 2>/dev/null | tr '\n' ' ')"
  echo
  echo "----- ip rule -----"
  ip rule 2>/dev/null
  echo
  echo "----- ip route (main) -----"
  ip route 2>/dev/null | head -n 40
  echo
  _dev=$(tun_device)
  echo "----- tun device: ${_dev:-<none in config>} -----"
  [ -n "$_dev" ] && ip -d link show "$_dev" 2>/dev/null
  echo
  echo "----- listening ports -----"
  (ss -lntup 2>/dev/null || netstat -lntup 2>/dev/null) | head -n 40
  echo
  echo "----- log tail -----"
  tail -n 60 "$LOG_FILE" 2>/dev/null | redact
  echo "===== end ====="
}

if [ "$1" = "--export" ]; then
  _out="$LOG_DIR/diag-$(date '+%Y%m%d-%H%M%S').txt"
  collect > "$_out" 2>&1
  chmod 600 "$_out" 2>/dev/null
  printf '{"file":"%s"}\n' "$_out"
else
  collect
fi
