#!/system/bin/sh
# selftest.sh — one-tap check of why transparent proxying may not work (v1.7.4).
# Output: JSON array of {"k":name,"lv":"ok|warn|fail|info","v":detail}
# Read-only: never changes rules or settings.

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"
settings_load

ipt() { iptables "$@" 2>/dev/null; }
ipt6q() { ip6tables "$@" 2>/dev/null; }

_first=1
item() { # name level detail
  [ "$_first" = 1 ] && printf '[' || printf ','
  _first=0
  printf '{%s,%s,%s}' "$(jkv k "$1")" "$(jkv lv "$2")" "$(jkv v "$3")"
}

# listening? proto(tcp|udp) port
listening() {
  _hex=$(printf '%04X' "$2")
  for _f in /proc/net/$1 /proc/net/${1}6; do
    [ -r "$_f" ] || continue
    if [ "$1" = tcp ]; then awk -v p=":$_hex" 'NR>1 && substr($2, length($2)-4)==p && $4=="0A"{f=1} END{exit !f}' "$_f" && return 0
    else awk -v p=":$_hex" 'NR>1 && substr($2, length($2)-4)==p{f=1} END{exit !f}' "$_f" && return 0; fi
  done
  return 1
}
# packets that went through a chain's terminal rules (first column of -nvx)
pkts() { # ipt-cmd table chain match
  $1 -t "$2" -nvxL "$3" 2>/dev/null | awk -v m="$4" 'NR>2 && $0 ~ m {s+=$1} END{print s+0}'
}

MODE=$(proxy_mode)
TP=$(cfg_tproxy_port); RD=$(cfg_redir_port); DP=$(cfg_dns_port); RM=$(cfg_routing_mark)
MARK=$(get FWMARK 0x20); TABLE=$(get ROUTE_TABLE 2024); GID=$(get CORE_GID "$CORE_GID_DEFAULT")
V6=$(get PROXY_IPV6 off); V6BLK=$(get IPV6_BLOCK on); DNSH=$(get DNS_HIJACK on)

item "代理模式" info "$MODE"

# 1. core
_pid=$(running_pid 2>/dev/null)
if [ -n "$_pid" ]; then item "内核进程" ok "运行中 (pid $_pid)"
else item "内核进程" fail "未运行，请先启动内核"; fi

# 2. config check
_c=$(sh "$DIR/proxy.sh" check 2>/dev/null); _rc=$?
[ "$_rc" = 0 ] && item "模式条件" ok "满足" || item "模式条件" fail "$_c"

# 3. core identity (loop prevention)
_g=""; [ -n "$_pid" ] && _g=$(awk '/^Gid:/{print $2}' "/proc/$_pid/status" 2>/dev/null)
if [ "$_g" = "$GID" ]; then item "防回环" ok "内核以 GID $GID 运行"
elif [ -n "$RM" ]; then item "防回环" warn "内核 GID ${_g:-?}，仅依靠 routing-mark $RM"
else item "防回环" fail "内核 GID ${_g:-?} 且未设置 routing-mark，内核流量会被再次拦截"; fi
[ -n "$RM" ] && item "routing-mark" warn "已设置 $RM。Android 上它会覆盖系统网络标记，内核出站可能无路由；无法代理时请从 config.yaml 删除"
if false; then :
else item "防回环" fail "内核 GID ${_g:-?} 且未设置 routing-mark，内核流量会被再次拦截"; fi

# 4. inbound port
case "$MODE" in
  tproxy)
    if listening tcp "$TP"; then item "tproxy-port" ok ":$TP 已监听"; else item "tproxy-port" fail ":${TP:-?} 未监听，内核未开启 TPROXY 入站"; fi
    listening udp "$TP" || item "tproxy-port (UDP)" warn ":$TP 未监听 UDP" ;;
  tun|mixed)
    _dev=$(tun_device)
    if [ -n "$_dev" ] && ip link show "$_dev" >/dev/null 2>&1; then item "TUN 网卡" ok "$_dev 已创建"
    else item "TUN 网卡" fail "${_dev:-tun} 不存在，内核未能创建 TUN"; fi
    if [ "$MODE" = mixed ]; then
      if listening tcp "$RD"; then item "redir-port" ok ":$RD 已监听"; else item "redir-port" fail ":${RD:-?} 未监听，内核未开启 REDIRECT 入站"; fi
    fi ;;
  redirect)
    if listening tcp "$RD"; then item "redir-port" ok ":$RD 已监听"; else item "redir-port" fail ":${RD:-?} 未监听，内核未开启 REDIRECT 入站"; fi ;;
esac
if [ "$DNSH" = on ]; then
  if [ -z "$DP" ]; then item "DNS 监听" warn "未设置 dns.listen，DNS 未劫持"
  elif listening udp "$DP"; then item "DNS 监听" ok ":$DP 已监听"
  else item "DNS 监听" fail ":$DP 未监听，53 端口查询被重定向到无人监听的端口，会导致无法解析"; fi
fi

# 5. rules
case "$MODE" in
  tproxy)
    if ipt -t mangle -nL CLARITY_OUT >/dev/null; then item "iptables 规则" ok "mangle 规则已写入"; else item "iptables 规则" fail "未写入，请查看日志"; fi
    if ip rule 2>/dev/null | grep -qi "fwmark $MARK.*lookup $TABLE"; then item "策略路由" ok "fwmark $MARK → 表 $TABLE"
    else item "策略路由" fail "ip rule 缺失（fwmark $MARK → 表 $TABLE）"; fi
    ip route show table "$TABLE" 2>/dev/null | grep -q "local" && item "本地路由" ok "表 $TABLE 存在 local default" || item "本地路由" fail "表 $TABLE 缺少 local default"
    _m=$(pkts ipt mangle CLARITY_MARK MARK); _t=$(pkts ipt mangle CLARITY_TP TPROXY)
    if [ "$_t" -gt 0 ]; then item "流量命中" ok "已标记 $_m 个包，送入内核 $_t 个包"
    elif [ "$_m" -gt 0 ]; then item "流量命中" fail "已标记 $_m 个包，但没有包进入 TPROXY（策略路由未生效或被系统规则拦截）"
    else item "流量命中" warn "尚无流量经过规则，请打开网页后重试"; fi ;;
  tun|mixed)
    if ipt -t mangle -nL CLARITY_TUN_OUT >/dev/null; then item "iptables 规则" ok "mangle 标记规则已写入"; else item "iptables 规则" fail "未写入，请查看日志"; fi
    if ip rule 2>/dev/null | grep -qi "fwmark $MARK.*lookup $TABLE"; then item "策略路由" ok "fwmark $MARK → 表 $TABLE"
    else item "策略路由" fail "ip rule 缺失（fwmark $MARK → 表 $TABLE）"; fi
    _dev=$(tun_device)
    ip route show table "$TABLE" 2>/dev/null | grep -q "dev $_dev" && item "TUN 路由" ok "表 $TABLE default → $_dev" || item "TUN 路由" fail "表 $TABLE 缺少 default dev $_dev"
    _m=$(pkts ipt mangle CLARITY_TUN_MARK MARK)
    [ "$_m" -gt 0 ] && item "流量命中" ok "已标记 $_m 个包送入 TUN" || item "流量命中" warn "尚无流量经过规则，请打开网页后重试"
    if [ "$MODE" = mixed ]; then
      _r=$(pkts ipt nat CLARITY_REDIR REDIRECT)
      [ "$_r" -gt 0 ] && item "TCP 重定向" ok "已重定向 $_r 个连接" || item "TCP 重定向" warn "尚无 TCP 连接经过规则"
    fi ;;
  redirect)
    if ipt -t nat -nL CLARITY_NAT_OUT >/dev/null; then item "iptables 规则" ok "nat 规则已写入"; else item "iptables 规则" fail "未写入，请查看日志"; fi
    _r=$(pkts ipt nat CLARITY_REDIR REDIRECT)
    [ "$_r" -gt 0 ] && item "流量命中" ok "已重定向 $_r 个连接" || item "流量命中" warn "尚无连接经过规则，请打开网页后重试" ;;
esac

# 6. IPv6 bypass
if [ "$V6" != on ]; then
  _g6=$(ip -6 addr show scope global 2>/dev/null | grep -c 'inet6')
  if [ "$_g6" -gt 0 ]; then
    if [ "$V6BLK" = on ] && ipt6q -t filter -nL CLARITY_V6 >/dev/null; then item "IPv6" ok "网络有 IPv6，已阻止其绕过代理"
    else item "IPv6" fail "网络有 IPv6 但未接管也未阻止，应用会直接走 IPv6 绕过代理"; fi
  else item "IPv6" ok "当前网络无公网 IPv6"; fi
fi

# 7. private DNS (DoT bypasses port-53 hijack)
_pd=$(settings get global private_dns_mode 2>/dev/null)
case "$_pd" in
  hostname) item "私人 DNS" warn "已指定私人 DNS（$(settings get global private_dns_specifier 2>/dev/null)），系统 DNS 不经过劫持，fake-ip 不生效" ;;
  opportunistic) item "私人 DNS" info "自动模式；若域名分流异常，可在系统设置中关闭" ;;
esac
printf ']\n'
