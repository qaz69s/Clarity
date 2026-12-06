#!/system/bin/sh
# proxy.sh — transparent-proxy rules (Concord build).
#   tproxy   : TCP + UDP via iptables TPROXY -> tproxy-port   (mangle + policy route)
#   redirect : TCP via iptables REDIRECT -> redir-port, UDP goes direct (nat)
#   tun      : TCP + UDP marked in mangle, policy route -> default dev <tun>.
#              Concord's tun has no auto-route, so the module does the routing.
#   mixed    : TCP via REDIRECT -> redir-port, UDP marked -> tun
# Usage: proxy.sh up | down | reload | status | check | apps list|save <pkg..>   [--json]
# All chains are prefixed CLARITY_ and fully removed by `down` (idempotent).
# Loop prevention: the core runs with gid $CORE_GID (core.sh) and/or config
# routing-mark; packets carrying either are never touched.

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"
settings_load

PSTATE="$RUN_DIR/proxy.state"
APP_LIST="$DATA_DIR/config/apps.list"
HOTSPOT_IFS="ap+ swlan+ softap+ rndis+ ncm+ bt-pan+ usb+"

V4_RESERVED="0.0.0.0/8 127.0.0.0/8 224.0.0.0/4 240.0.0.0/4 255.255.255.255/32"
V4_LAN="10.0.0.0/8 100.64.0.0/10 169.254.0.0/16 172.16.0.0/12 192.0.0.0/24 192.168.0.0/16"
V6_RESERVED="::/128 ::1/128 fe80::/10 ff00::/8"
V6_LAN="fc00::/7"

JSON=0
for a in "$@"; do [ "$a" = "--json" ] && JSON=1; done

# ---- iptables wrappers (-w when supported) ---------------------------------
# detected lazily: listing a table here took the xtables lock on every call,
# even for read-only `status` / `check`
IPT_W="?"
_ipt_w() { [ "$IPT_W" = "?" ] || return 0; IPT_W=""; { iptables -h 2>&1 | grep -q -- '--wait' || iptables -w 1 -t filter -n -L OUTPUT >/dev/null 2>&1; } && IPT_W="-w 64"; }
ipt4() { _ipt_w; iptables $IPT_W "$@" 2>/dev/null; }
ipt6() { _ipt_w; ip6tables $IPT_W "$@" 2>/dev/null; }

# ---- settings snapshot (ports etc. come from the runtime config) -----------
load_cfg() {
  MODE=$(proxy_mode)
  MARK=$(get FWMARK 0x20)
  TABLE=$(get ROUTE_TABLE 2024)
  GID=$(get CORE_GID "$CORE_GID_DEFAULT")
  V6=$(get PROXY_IPV6 off)
  LAN=$(get BYPASS_LAN on)
  HOTSPOT=$(get PROXY_HOTSPOT off)
  DNSH=$(get DNS_HIJACK on)
  APPM=$(get APP_MODE off)
  V6BLK=$(get IPV6_BLOCK on)
  QUICBLK=$(get QUIC_BLOCK on)
  TP_PORT=$(cfg_tproxy_port)
  RD_PORT=$(cfg_redir_port)
  RMARK=$(cfg_routing_mark)
  DNS_PORT=$(cfg_dns_port)
  [ "$DNSH" = "on" ] && [ -z "$DNS_PORT" ] && DNSH=off_noport
}

# ---- package name -> uids (all users) --------------------------------------
app_uids() {
  [ -s "$APP_LIST" ] || return 0
  _users=$(ls /data/user 2>/dev/null | grep -E '^[0-9]+$')
  [ -n "$_users" ] || _users=0
  while IFS= read -r _pkg || [ -n "$_pkg" ]; do
    _pkg=$(printf '%s' "$_pkg" | tr -d '\r ')
    [ -z "$_pkg" ] && continue
    _aid=$(awk -v p="$_pkg" '$1==p{print $2; exit}' /data/system/packages.list 2>/dev/null)
    [ -n "$_aid" ] || continue
    for _u in $_users; do printf '%s\n' $(( _u * 100000 + _aid % 100000 )); done
  done < "$APP_LIST"
}

# ---- generic helpers -------------------------------------------------------
# bypass CHAIN TABLE IPT FAMILY : RETURN for local/reserved (+LAN) destinations
add_bypass() {
  _c="$1"; _t="$2"; _ipt="$3"; _fam="$4"
  $_ipt -t "$_t" -A "$_c" -m addrtype --dst-type LOCAL -j RETURN
  if [ "$_fam" = 4 ]; then _l="$V4_RESERVED"; [ "$LAN" = "on" ] && _l="$_l $V4_LAN"
  else _l="$V6_RESERVED"; [ "$LAN" = "on" ] && _l="$_l $V6_LAN"; fi
  for _n in $_l; do $_ipt -t "$_t" -A "$_c" -d "$_n" -j RETURN; done
}
# own traffic of the core (gid / routing-mark) -> RETURN
add_self_skip() {
  _c="$1"; _t="$2"; _ipt="$3"
  $_ipt -t "$_t" -A "$_c" -m owner --gid-owner "$GID" -j RETURN
  [ -n "$RMARK" ] && $_ipt -t "$_t" -A "$_c" -m mark --mark "$RMARK" -j RETURN
  return 0
}
# per-app filter: jumps to TARGET for the selected apps (or all but excluded)
add_app_filter() {
  _c="$1"; _t="$2"; _ipt="$3"; _target="$4"
  case "$APPM" in
    blacklist)
      for _uid in $UIDS; do $_ipt -t "$_t" -A "$_c" -m owner --uid-owner "$_uid" -j RETURN; done
      $_ipt -t "$_t" -A "$_c" -j "$_target" ;;
    whitelist)
      for _uid in $UIDS; do $_ipt -t "$_t" -A "$_c" -m owner --uid-owner "$_uid" -j "$_target"; done ;;
    *) $_ipt -t "$_t" -A "$_c" -j "$_target" ;;
  esac
}
new_chain() { $1 -t "$2" -N "$3" 2>/dev/null; $1 -t "$2" -F "$3"; }

# ---- DNS hijack (nat): local + hotspot port 53 -> mihomo dns listen ---------
dns_rules() {
  _ipt="$1"
  [ "$DNSH" = "on" ] || return 0
  new_chain "$_ipt" nat CLARITY_DNS
  $_ipt -t nat -A CLARITY_DNS -p udp -j REDIRECT --to-ports "$DNS_PORT"
  $_ipt -t nat -A CLARITY_DNS -p tcp -j REDIRECT --to-ports "$DNS_PORT"
  new_chain "$_ipt" nat CLARITY_DNS_APP
  add_app_filter CLARITY_DNS_APP nat "$_ipt" CLARITY_DNS
  new_chain "$_ipt" nat CLARITY_DNS_OUT
  add_self_skip CLARITY_DNS_OUT nat "$_ipt"
  $_ipt -t nat -A CLARITY_DNS_OUT -p udp --dport 53 -j CLARITY_DNS_APP
  $_ipt -t nat -A CLARITY_DNS_OUT -p tcp --dport 53 -j CLARITY_DNS_APP
  $_ipt -t nat -I OUTPUT -j CLARITY_DNS_OUT
  if [ "$HOTSPOT" = "on" ]; then
    new_chain "$_ipt" nat CLARITY_DNS_PRE
    for _i in $HOTSPOT_IFS; do
      $_ipt -t nat -A CLARITY_DNS_PRE -i "$_i" -p udp --dport 53 -j CLARITY_DNS
      $_ipt -t nat -A CLARITY_DNS_PRE -i "$_i" -p tcp --dport 53 -j CLARITY_DNS
    done
    $_ipt -t nat -I PREROUTING -j CLARITY_DNS_PRE
  fi
}

# ---- TPROXY (mangle) -------------------------------------------------------
tproxy_rules() {
  _ipt="$1"; _fam="$2"; _ipf="ip"; [ "$_fam" = 6 ] && _ipf="ip -6"
  _lo="127.0.0.1"; [ "$_fam" = 6 ] && _lo="::1"
  $_ipf rule del fwmark "$MARK" table "$TABLE" 2>/dev/null
  $_ipf rule add fwmark "$MARK" table "$TABLE" pref 9000 || return 1
  $_ipf route replace local default dev lo table "$TABLE" || return 1

  # CLARITY_TP: final hop, divert to the core
  new_chain "$_ipt" mangle CLARITY_TP
  if [ "$DNSH" = "on" ]; then
    $_ipt -t mangle -A CLARITY_TP -p udp --dport 53 -j RETURN
    $_ipt -t mangle -A CLARITY_TP -p tcp --dport 53 -j RETURN
  fi
  add_bypass CLARITY_TP mangle "$_ipt" "$_fam"
  $_ipt -t mangle -A CLARITY_TP -p tcp -j TPROXY --on-ip "$_lo" --on-port "$TP_PORT" --tproxy-mark "$MARK" || return 2
  $_ipt -t mangle -A CLARITY_TP -p udp -j TPROXY --on-ip "$_lo" --on-port "$TP_PORT" --tproxy-mark "$MARK" || return 2

  # PREROUTING entry: locally generated packets rerouted to lo, plus hotspot clients
  new_chain "$_ipt" mangle CLARITY_PRE
  $_ipt -t mangle -A CLARITY_PRE -i lo -m mark --mark "$MARK" -j CLARITY_TP
  if [ "$HOTSPOT" = "on" ]; then
    for _i in $HOTSPOT_IFS; do $_ipt -t mangle -A CLARITY_PRE -i "$_i" -j CLARITY_TP; done
  fi
  $_ipt -t mangle -I PREROUTING -j CLARITY_PRE

  # OUTPUT: mark local traffic so the policy route sends it through lo
  new_chain "$_ipt" mangle CLARITY_MARK
  $_ipt -t mangle -A CLARITY_MARK -p tcp -j MARK --set-mark "$MARK"
  $_ipt -t mangle -A CLARITY_MARK -p udp -j MARK --set-mark "$MARK"
  new_chain "$_ipt" mangle CLARITY_OUT
  add_self_skip CLARITY_OUT mangle "$_ipt"
  $_ipt -t mangle -A CLARITY_OUT -o lo -j RETURN
  if [ "$DNSH" = "on" ]; then
    $_ipt -t mangle -A CLARITY_OUT -p udp --dport 53 -j RETURN
    $_ipt -t mangle -A CLARITY_OUT -p tcp --dport 53 -j RETURN
  fi
  add_bypass CLARITY_OUT mangle "$_ipt" "$_fam"
  add_app_filter CLARITY_OUT mangle "$_ipt" CLARITY_MARK
  $_ipt -t mangle -I OUTPUT -j CLARITY_OUT
  return 0
}

# ---- REDIRECT (nat, TCP only) ----------------------------------------------
redirect_rules() {
  _ipt="$1"; _fam="$2"
  new_chain "$_ipt" nat CLARITY_REDIR
  $_ipt -t nat -A CLARITY_REDIR -p tcp -j REDIRECT --to-ports "$RD_PORT" || return 2

  new_chain "$_ipt" nat CLARITY_NAT_OUT
  add_self_skip CLARITY_NAT_OUT nat "$_ipt"
  $_ipt -t nat -A CLARITY_NAT_OUT -o lo -j RETURN
  $_ipt -t nat -A CLARITY_NAT_OUT -p tcp --dport 53 -j RETURN
  add_bypass CLARITY_NAT_OUT nat "$_ipt" "$_fam"
  add_app_filter CLARITY_NAT_OUT nat "$_ipt" CLARITY_REDIR
  $_ipt -t nat -A OUTPUT -j CLARITY_NAT_OUT

  if [ "$HOTSPOT" = "on" ]; then
    new_chain "$_ipt" nat CLARITY_NAT_PRE
    add_bypass CLARITY_NAT_PRE nat "$_ipt" "$_fam"
    for _i in $HOTSPOT_IFS; do $_ipt -t nat -A CLARITY_NAT_PRE -i "$_i" -p tcp -j REDIRECT --to-ports "$RD_PORT"; done
    $_ipt -t nat -A PREROUTING -j CLARITY_NAT_PRE
  fi
  return 0
}

# ---- TUN (mangle mark + policy route to the core's tun device) -------------
# tun_rules IPT FAMILY "tcp udp"|"udp"
#   rc 1 = ip rule/route failed, 3 = tun device not up
tun_rules() {
  _ipt="$1"; _fam="$2"; _protos="$3"; _ipf="ip"; [ "$_fam" = 6 ] && _ipf="ip -6"
  _dev=$(tun_device)
  [ -n "$_dev" ] || return 3
  # the core creates the device a moment after start
  _n=0; until ip link show "$_dev" >/dev/null 2>&1; do _n=$(( _n + 1 )); [ "$_n" -gt 20 ] && return 3; nap 0.5; done
  ip link set "$_dev" up 2>/dev/null
  if [ "$_fam" = 4 ]; then
    # replies arrive on the tun while the main table points elsewhere: strict rp_filter would drop them
    { echo 0 > "/proc/sys/net/ipv4/conf/$_dev/rp_filter"; } 2>/dev/null
    _rpa=$(cat /proc/sys/net/ipv4/conf/all/rp_filter 2>/dev/null)
    if [ "$_rpa" = 1 ] && { echo 2 > /proc/sys/net/ipv4/conf/all/rp_filter; } 2>/dev/null; then echo "rpf_all=1" >> "$PSTATE"; fi
  fi
  $_ipf rule del fwmark "$MARK" table "$TABLE" 2>/dev/null
  $_ipf rule add fwmark "$MARK" table "$TABLE" pref 9000 || return 1
  $_ipf route replace default dev "$_dev" table "$TABLE" || return 1

  new_chain "$_ipt" mangle CLARITY_TUN_MARK
  for _p in $_protos; do $_ipt -t mangle -A CLARITY_TUN_MARK -p "$_p" -j MARK --set-mark "$MARK"; done

  new_chain "$_ipt" mangle CLARITY_TUN_OUT
  add_self_skip CLARITY_TUN_OUT mangle "$_ipt"
  $_ipt -t mangle -A CLARITY_TUN_OUT -o lo -j RETURN
  $_ipt -t mangle -A CLARITY_TUN_OUT -o "$_dev" -j RETURN
  if [ "$DNSH" = "on" ]; then
    $_ipt -t mangle -A CLARITY_TUN_OUT -p udp --dport 53 -j RETURN
    $_ipt -t mangle -A CLARITY_TUN_OUT -p tcp --dport 53 -j RETURN
  fi
  add_bypass CLARITY_TUN_OUT mangle "$_ipt" "$_fam"
  add_app_filter CLARITY_TUN_OUT mangle "$_ipt" CLARITY_TUN_MARK
  $_ipt -t mangle -I OUTPUT -j CLARITY_TUN_OUT

  if [ "$HOTSPOT" = "on" ]; then
    new_chain "$_ipt" mangle CLARITY_TUN_PRE
    if [ "$DNSH" = "on" ]; then
      $_ipt -t mangle -A CLARITY_TUN_PRE -p udp --dport 53 -j RETURN
      $_ipt -t mangle -A CLARITY_TUN_PRE -p tcp --dport 53 -j RETURN
    fi
    add_bypass CLARITY_TUN_PRE mangle "$_ipt" "$_fam"
    for _i in $HOTSPOT_IFS; do $_ipt -t mangle -A CLARITY_TUN_PRE -i "$_i" -j CLARITY_TUN_MARK; done
    $_ipt -t mangle -I PREROUTING -j CLARITY_TUN_PRE
  fi
  return 0
}

# ---- leak guards (filter) -------------------------------------------------
# IPv6 not taken over -> reject public IPv6 so apps fall back to IPv4 (which is proxied).
# Dual-stack mobile networks otherwise send most traffic around the proxy.
v6_block_rules() {
  new_chain ipt6 filter CLARITY_V6 || true
  add_self_skip CLARITY_V6 filter ipt6
  ipt6 -t filter -A CLARITY_V6 -o lo -j RETURN
  for _n in $V6_RESERVED $V6_LAN; do ipt6 -t filter -A CLARITY_V6 -d "$_n" -j RETURN; done
  new_chain ipt6 filter CLARITY_V6_REJ
  ipt6 -t filter -A CLARITY_V6_REJ -p tcp -j REJECT --reject-with tcp-reset || ipt6 -t filter -A CLARITY_V6_REJ -p tcp -j REJECT
  ipt6 -t filter -A CLARITY_V6_REJ -j REJECT || ipt6 -t filter -A CLARITY_V6_REJ -j DROP
  add_app_filter CLARITY_V6 filter ipt6 CLARITY_V6_REJ
  ipt6 -t filter -I OUTPUT -j CLARITY_V6
}
# REDIRECT carries TCP only -> reject QUIC (UDP 443) so browsers/apps use TCP
quic_block_rules() {
  _ipt="$1"
  new_chain "$_ipt" filter CLARITY_QUIC
  add_self_skip CLARITY_QUIC filter "$_ipt"
  new_chain "$_ipt" filter CLARITY_QUIC_REJ
  $_ipt -t filter -A CLARITY_QUIC_REJ -p udp --dport 443 -j REJECT || $_ipt -t filter -A CLARITY_QUIC_REJ -p udp --dport 443 -j DROP
  add_app_filter CLARITY_QUIC filter "$_ipt" CLARITY_QUIC_REJ
  $_ipt -t filter -I OUTPUT -j CLARITY_QUIC
}

# ---- teardown --------------------------------------------------------------
del_jumps() { # IPT TABLE BUILTIN CHAIN
  _n=0; while $1 -t "$2" -D "$3" -j "$4" && [ "$_n" -lt 20 ]; do _n=$(( _n + 1 )); done
}
drop_chain() { $1 -t "$2" -F "$3" 2>/dev/null; $1 -t "$2" -X "$3" 2>/dev/null; }

down_family() {
  _ipt="$1"; _ipf="$2"
  del_jumps "$_ipt" mangle PREROUTING CLARITY_PRE
  del_jumps "$_ipt" mangle OUTPUT CLARITY_OUT
  del_jumps "$_ipt" mangle OUTPUT CLARITY_TUN_OUT
  del_jumps "$_ipt" mangle PREROUTING CLARITY_TUN_PRE
  del_jumps "$_ipt" nat OUTPUT CLARITY_NAT_OUT
  del_jumps "$_ipt" nat PREROUTING CLARITY_NAT_PRE
  del_jumps "$_ipt" nat OUTPUT CLARITY_DNS_OUT
  del_jumps "$_ipt" nat PREROUTING CLARITY_DNS_PRE
  del_jumps "$_ipt" filter OUTPUT CLARITY_V6
  del_jumps "$_ipt" filter OUTPUT CLARITY_QUIC
  for _c in CLARITY_V6 CLARITY_V6_REJ CLARITY_QUIC CLARITY_QUIC_REJ; do $_ipt -t filter -F "$_c"; done
  for _c in CLARITY_V6 CLARITY_V6_REJ CLARITY_QUIC CLARITY_QUIC_REJ; do $_ipt -t filter -X "$_c"; done
  # flush every chain first (they reference each other), then delete
  for _c in CLARITY_PRE CLARITY_OUT CLARITY_TP CLARITY_MARK CLARITY_TUN_OUT CLARITY_TUN_PRE CLARITY_TUN_MARK; do $_ipt -t mangle -F "$_c"; done
  for _c in CLARITY_PRE CLARITY_OUT CLARITY_TP CLARITY_MARK CLARITY_TUN_OUT CLARITY_TUN_PRE CLARITY_TUN_MARK; do $_ipt -t mangle -X "$_c"; done
  for _c in CLARITY_NAT_OUT CLARITY_NAT_PRE CLARITY_REDIR CLARITY_DNS_OUT CLARITY_DNS_PRE CLARITY_DNS_APP CLARITY_DNS; do $_ipt -t nat -F "$_c"; done
  for _c in CLARITY_NAT_OUT CLARITY_NAT_PRE CLARITY_REDIR CLARITY_DNS_OUT CLARITY_DNS_PRE CLARITY_DNS_APP CLARITY_DNS; do $_ipt -t nat -X "$_c"; done
  _m=$(sed -n 's/^mark=//p' "$PSTATE" 2>/dev/null); _t=$(sed -n 's/^table=//p' "$PSTATE" 2>/dev/null)
  [ -n "$_m" ] || _m=$(get FWMARK 0x20); [ -n "$_t" ] || _t=$(get ROUTE_TABLE 2024)
  _n=0; while $_ipf rule del fwmark "$_m" table "$_t" 2>/dev/null && [ "$_n" -lt 10 ]; do _n=$(( _n + 1 )); done
  $_ipf route flush table "$_t" 2>/dev/null
}

do_down() {
  down_family ipt4 "ip"
  down_family ipt6 "ip -6"
  grep -q '^rpf_all=1' "$PSTATE" 2>/dev/null && { echo 1 > /proc/sys/net/ipv4/conf/all/rp_filter; } 2>/dev/null
  rm -f "$PSTATE"
}

# ---- pre-checks (shared with core.sh preflight and the WebUI) --------------
# prints a human message and returns 1 when the mode cannot work with this config
check_mode() {
  ensure_rt
  load_cfg
  case "$MODE" in
    tun|mixed)
      if [ "$MODE" = mixed ]; then [ -n "$RD_PORT" ] || { echo "混合模式需要在 config.yaml 中设置 redir-port"; return 1; }; fi
      tun_enabled || { echo "TUN 模式需要在 config.yaml 中设置 tun.enable: true（或开启「按模式调整配置」）"; return 1; }
      [ "$(yaml_nested tun auto-route)" = "true" ] && { echo "Concord 的 TUN 不支持 auto-route，请在 config.yaml 中设为 false，路由由模块设置"; return 1; }
      [ -n "$(tun_device)" ] || { echo "TUN 模式需要在 config.yaml 中设置 tun.device（或开启「按模式调整配置」）"; return 1; } ;;
    tproxy)
      [ -n "$TP_PORT" ] || { echo "TPROXY 模式需要在 config.yaml 中设置 tproxy-port"; return 1; }
      tun_enabled && { echo "config.yaml 仍启用了 tun，与 TPROXY 会重复接管流量，请将 tun.enable 设为 false"; return 1; } ;;
    redirect)
      [ -n "$RD_PORT" ] || { echo "REDIRECT 模式需要在 config.yaml 中设置 redir-port"; return 1; }
      tun_enabled && { echo "config.yaml 仍启用了 tun，与 REDIRECT 会重复接管流量，请将 tun.enable 设为 false"; return 1; } ;;
  esac
  if mode_needs_ipt; then
    _lan=$(yaml_get "allow-lan")
    if [ "$_lan" != "true" ] && [ "$MODE" != "tun" ]; then
      [ "$V6" = "on" ] && { echo "代理 IPv6 需要在 config.yaml 中设置 allow-lan: true，使入站端口同时监听 IPv6"; return 1; }
      [ "$HOTSPOT" = "on" ] && [ "$MODE" != "tproxy" ] && { echo "接管热点流量需要在 config.yaml 中设置 allow-lan: true"; return 1; }
    fi
    command -v iptables >/dev/null 2>&1 || { echo "系统缺少 iptables，无法使用该模式"; return 1; }
    if [ -z "$(find_busybox)" ] && [ -z "$RMARK" ]; then
      echo "未找到 busybox，且 config.yaml 未设置 routing-mark，无法区分内核自身流量（会形成回环）"; return 1
    fi
  fi
  return 0
}

do_up() {
  do_down
  ensure_rt
  load_cfg
  mode_needs_ipt || return 0
  _msg=$(check_mode) || { loge "proxy: $_msg"; echo "$_msg"; return 1; }
  [ "$DNSH" = "off_noport" ] && logw "proxy: DNS_HIJACK on but dns.listen not set in config.yaml -> DNS not hijacked"
  UIDS=$(app_uids | tr '\n' ' ')
  [ "$APPM" = "whitelist" ] && [ -z "$UIDS" ] && logw "proxy: whitelist mode with no resolvable apps -> nothing will be proxied"

  printf 'mode=%s\nmark=%s\ntable=%s\n' "$MODE" "$MARK" "$TABLE" > "$PSTATE"
  _fams=4; [ "$V6" = "on" ] && _fams="4 6"
  for _f in $_fams; do
    _ipt=ipt4; [ "$_f" = 6 ] && _ipt=ipt6
    case "$MODE" in
      tproxy)
        tproxy_rules "$_ipt" "$_f"; _rc=$?
        if [ "$_rc" != 0 ]; then
          do_down
          [ "$_rc" = 2 ] && _e="内核不支持 iptables TPROXY（xt_TPROXY），请改用 REDIRECT 模式" || _e="策略路由设置失败（ip rule / ip route）"
          [ "$_f" = 6 ] && _e="IPv6: $_e，可关闭「代理 IPv6」后重试"
          loge "proxy: $_e"; echo "$_e"; return 1
        fi ;;
      redirect|mixed)
        if ! redirect_rules "$_ipt" "$_f"; then
          do_down
          _e="REDIRECT 规则写入失败（iptables nat）"
          [ "$_f" = 6 ] && _e="IPv6: 内核不支持 ip6tables nat REDIRECT，可关闭「代理 IPv6」后重试"
          loge "proxy: $_e"; echo "$_e"; return 1
        fi ;;
    esac
    case "$MODE" in
      tun|mixed)
        _pr="tcp udp"; [ "$MODE" = mixed ] && _pr="udp"
        _tdev=$(tun_device)
        tun_rules "$_ipt" "$_f" "$_pr"; _rc=$?
        if [ "$_rc" != 0 ]; then
          do_down
          if [ "$_rc" = 3 ]; then
            _e="TUN 网卡 ${_tdev:-clarity0} 未出现，内核可能未能创建 TUN"
            # surface concord's own reason (e.g. "Start TUN listening error: ...")
            _why=$(tail -n 400 "$LOG_FILE" 2>/dev/null | grep -iE 'tun' | grep -v 'proxy: ' | grep -iE 'error|fail|denied|unavailable|not permitted|unsupported' | tail -n 1 | sed 's/^[^]]*\] //' | cut -c1-200)
            [ -n "$_why" ] && _e="$_e：$_why" || _e="$_e（查看日志）"
          else _e="策略路由设置失败（ip rule / ip route → TUN）"; fi
          [ "$_f" = 6 ] && _e="IPv6: $_e，可关闭「代理 IPv6」后重试"
          loge "proxy: $_e"; echo "$_e"; return 1
        fi ;;
    esac
    # IPv6 DNS is only hijacked when the core's dns.listen accepts IPv6 ([::]:port / :port)
    if [ "$_f" = 4 ]; then dns_rules "$_ipt"
    else case "$(yaml_nested dns listen)" in '['*|':'*) dns_rules "$_ipt" ;; esac; fi
  done
  if [ "$V6" != "on" ] && [ "$V6BLK" = "on" ]; then
    v6_block_rules || logw "proxy: IPv6 block rules failed"
  fi
  if [ "$MODE" = "redirect" ] && [ "$QUICBLK" = "on" ]; then
    for _f in $_fams; do _ipt=ipt4; [ "$_f" = 6 ] && _ipt=ipt6; quic_block_rules "$_ipt" || logw "proxy: QUIC block rules failed"; done
  fi
  logi "proxy: $MODE rules applied (ipv6=$V6 lan_bypass=$LAN hotspot=$HOTSPOT dns=$DNSH apps=$APPM)"
  return 0
}

is_up() { [ -f "$PSTATE" ] || return 1; ipt4 -t mangle -n -L CLARITY_OUT >/dev/null 2>&1 || ipt4 -t mangle -n -L CLARITY_TUN_OUT >/dev/null 2>&1 || ipt4 -t nat -n -L CLARITY_NAT_OUT >/dev/null 2>&1; }

case "$1" in
  up)
    _o=$(do_up); _rc=$?
    if [ "$JSON" = 1 ]; then
      [ "$_rc" = 0 ] && printf '{%s}\n' "$(jkv status ok)" || printf '{%s,%s}\n' "$(jkv status error)" "$(jkv message "$_o")"
    else [ -n "$_o" ] && echo "$_o"; fi
    exit "$_rc" ;;
  down)
    do_down; logi "proxy: rules removed"
    [ "$JSON" = 1 ] && printf '{%s}\n' "$(jkv status ok)"
    exit 0 ;;
  check)
    _o=$(check_mode); _rc=$?
    if [ "$JSON" = 1 ]; then printf '{%s,%s,%s}\n' "$(jkv mode "$(proxy_mode)")" "$(jkv_raw ok "$([ "$_rc" = 0 ] && echo true || echo false)")" "$(jkv message "$_o")"
    else echo "${_o:-ok}"; fi
    exit "$_rc" ;;
  ui)
    # status + check in one run for the WebUI (check runs in a subshell, so load here too)
    _o=$(check_mode); _rc=$?
    load_cfg
    _up=false; is_up && _up=true
    printf '{%s,%s,%s,%s,%s,%s,%s,%s}\n' "$(jkv mode "$MODE")" "$(jkv_raw active "$_up")" \
      "$(jkv tproxy_port "$TP_PORT")" "$(jkv redir_port "$RD_PORT")" "$(jkv dns_port "$DNS_PORT")" "$(jkv routing_mark "$RMARK")" \
      "$(jkv_raw ok "$([ "$_rc" = 0 ] && echo true || echo false)")" "$(jkv message "$_o")"
    exit 0 ;;
  status)
    load_cfg
    _up=false; is_up && _up=true
    if [ "$JSON" = 1 ]; then
      printf '{%s,%s,%s,%s,%s,%s}\n' "$(jkv mode "$MODE")" "$(jkv_raw active "$_up")" \
        "$(jkv tproxy_port "$TP_PORT")" "$(jkv redir_port "$RD_PORT")" "$(jkv dns_port "$DNS_PORT")" "$(jkv routing_mark "$RMARK")"
    else
      echo "mode=$MODE active=$_up tproxy-port=$TP_PORT redir-port=$RD_PORT dns=$DNS_PORT routing-mark=$RMARK"
      for _t in mangle nat; do echo "--- $_t ---"; ipt4 -t "$_t" -S 2>/dev/null | grep CLARITY; done
      ip rule 2>/dev/null | grep -i "lookup $TABLE"
      ip route show table "$TABLE" 2>/dev/null
    fi ;;
  reload)
    # re-apply after a rule setting changed (no-op unless the core runs in an iptables mode)
    if is_running && mode_needs_ipt; then _o=$(do_up); _rc=$?; else _o=""; _rc=0; fi
    if [ "$JSON" = 1 ]; then
      [ "$_rc" = 0 ] && printf '{%s}\n' "$(jkv status ok)" || printf '{%s,%s}\n' "$(jkv status error)" "$(jkv message "$_o")"
    fi
    exit "$_rc" ;;
  selftest)
    sh "$DIR/selftest.sh" ;;
  apps)
    mkdir -p "$(dirname "$APP_LIST")" 2>/dev/null; [ -f "$APP_LIST" ] || : > "$APP_LIST"
    case "$2" in
      list)
        # third-party apps + anything already selected; {"pkg":..,"sel":bool}
        _all=$( { pm list packages -3 2>/dev/null | sed -n 's/^package://p'; cat "$APP_LIST"; } | tr -d '\r' | grep -v '^$' | sort -u)
        printf '['; _f=1
        for _p in $_all; do
          _s=false; grep -qxF -- "$_p" "$APP_LIST" && _s=true
          [ "$_f" = 1 ] || printf ','; _f=0
          printf '{%s,%s}' "$(jkv pkg "$_p")" "$(jkv_raw sel "$_s")"
        done
        printf ']\n' ;;
      save)
        shift 2
        : > "$APP_LIST.tmp"
        for _p in "$@"; do
          [ "$_p" = "--json" ] && continue
          printf '%s' "$_p" | grep -qE '^[A-Za-z0-9_.]+$' && printf '%s\n' "$_p" >> "$APP_LIST.tmp"
        done
        mv -f "$APP_LIST.tmp" "$APP_LIST"
        printf '{%s,%s}\n' "$(jkv status ok)" "$(jkv_raw count "$(grep -c . "$APP_LIST")")" ;;
      *) echo "usage: proxy.sh apps {list|save <pkg>...}"; exit 2 ;;
    esac ;;
  *) echo "usage: proxy.sh {up|down|reload|status|check|apps} [--json]"; exit 2 ;;
esac
