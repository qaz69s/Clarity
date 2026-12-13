#!/system/bin/sh
# override.sh — build the runtime config the core actually runs with (v1.7.1).
# The user's config.yaml is NEVER written. We copy it to run/config.runtime.yaml
# and adjust only the keys the selected proxy mode depends on:
#   tun.enable        tun / mixed -> true ; tproxy / redirect -> false
#   tun.auto-route    forced false in tun / mixed (Concord has none; the module routes)
#   tun.auto-detect-interface forced false in tun / mixed: Concord would bind every outbound
#                     socket to the interface the main table routes to; Android keeps its
#                     routes in per-network tables, so dials fail ("no interface outside TUN")
#                     and nodes time out. Loop prevention is the core gid (iptables), not binding.
#   tun.device        added (TUN_DEVICE, clarity0) in tun / mixed when missing
#   tproxy-port       added (TPROXY_PORT) when tproxy and missing
#   redir-port        added (REDIR_PORT)  when redirect / mixed and missing
#   dns.listen        added (DNS_LISTEN)  when DNS hijack is on and missing
#   dns.enhanced-mode DNS_MODE=fake-ip|redir-host (config = keep yours)
#   sniffer           added when redir-host is used and you have none
#   external-controller added (CONTROLLER, 127.0.0.1:9090) when missing, for the WebUI
#   allow-lan: true   when IPv6 or shared-network proxying needs it
#   profile.store-selected: true  added unless set (keep picked nodes)
#   routing-mark      added only when ROUTING_MARK is set explicitly (empty by default):
#                     on Android an SO_MARK replaces netd's netId mark, so the core's
#                     own connections lose their route. Loop prevention uses the core gid.
#   mitm:             replaced by the MITM page's section (mitm/section.yaml) when it exists;
#                     while it is enabled: sniffer override-destination false, dns fake-ip,
#                     dns.ipv6 false, listen 0.0.0.0:P -> [::]:P
# Existing values in your file win, except tun.enable / tun.auto-route / enhanced-mode / allow-lan.
# Usage: override.sh build [--json] | diff | path

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"
settings_load

SRC=$(cfg_path)
OUT=$(rt_cfg)

JSON=0
for a in "$@"; do [ "$a" = "--json" ] && JSON=1; done

build() {
  [ -f "$SRC" ] || { loge "override: config not found at $SRC"; return 1; }
  if [ "$(get CONFIG_OVERRIDE on)" != "on" ]; then
    cp -f "$SRC" "$OUT.tmp" && mv -f "$OUT.tmp" "$OUT"; chmod 600 "$OUT" 2>/dev/null
    inject_mitm
    return 0
  fi
  _mode=$(proxy_mode)
  _tun=""; _tp=""; _rp=""; _dl=""; _dm=""; _lan=""; _sn=""; _rm=""
  case "$_mode" in
    tun)      _tun=true ;;
    mixed)    _tun=true;  _rp=$(get REDIR_PORT 7892) ;;
    tproxy)   _tun=false; _tp=$(get TPROXY_PORT 7893) ;;
    redirect) _tun=false; _rp=$(get REDIR_PORT 7892) ;;
  esac
  if mode_needs_ipt; then
    [ "$(get DNS_HIJACK on)" = "on" ] && _dl=$(get DNS_LISTEN 0.0.0.0:1053)
    { [ "$(get PROXY_IPV6 off)" = "on" ] || [ "$(get PROXY_HOTSPOT off)" = "on" ]; } && _lan=true
    _rm=$(get ROUTING_MARK "")     # v1.7.5: no default (6666 broke the core's outbound routing on Android)
  fi
  case "$(get DNS_MODE config)" in
    fake-ip)    _dm=fake-ip ;;
    redir-host) _dm=redir-host; _sn=1 ;;
  esac

  _ctl=$(get CONTROLLER 127.0.0.1:9090)
  _td=$(get TUN_DEVICE clarity0)
  awk -v TD="$_td" -v CTL="$_ctl" -v RM="$_rm" -v TUN="$_tun" -v TP="$_tp" -v RP="$_rp" -v DL="$_dl" -v DM="$_dm" -v LAN="$_lan" -v SN="$_sn" '
    function trim(s){ sub(/^[[:space:]]+/,"",s); sub(/[[:space:]]+$/,"",s); return s }
    function ind(s){ match(s,/^[ ]*/); return RLENGTH }
    # pass 1: child indent of each top-level section, which top-level keys exist
    FNR==NR {
      if ($0 ~ /^[A-Za-z0-9_-]+:/) { k=$0; sub(/:.*/,"",k); cur=k; has[k]=1
        v=$0; sub(/^[^:]*:/,"",v); sub(/[[:space:]]#.*$/,"",v); v=trim(v); if (v ~ /^\{/) flow[k]=1; next }
      if (cur!="" && $0 ~ /^[ ]+[^ #]/ && !(cur in cind)) cind[cur]=ind($0)
      if (cur!="" && $0 ~ /^[ ]+[^ #]/ && ind($0)==cind[cur]) { c=trim($0); sub(/:.*/,"",c); child[cur SUBSEP c]=1 }
      next
    }
    # pass 2: rewrite
    FNR==1 { sec="" }
    /^[A-Za-z0-9_-]+:/ {
      k=$0; sub(/:.*/,"",k); sec=k
      if (k=="allow-lan" && LAN!="") { print "allow-lan: true"; next }
      print
      if (flow[k]) { sec=""; next }
      pi = (k in cind) ? cind[k] : 2; pad=sprintf("%" pi "s","")
      if (k=="tun" && TUN!="") print pad "enable: " TUN
      if (k=="tun" && TUN=="true") {
        print pad "auto-route: false"
        print pad "auto-detect-interface: false"
        if (!child["tun" SUBSEP "device"]) print pad "device: " TD
      }
      if (k=="profile" && !child["profile" SUBSEP "store-selected"]) print pad "store-selected: true"
      if (k=="dns") {
        if (DM!="") print pad "enhanced-mode: " DM
        if (DL!="" && !child["dns" SUBSEP "listen"]) print pad "listen: " DL
      }
      next
    }
    sec!="" && /^[ ]+[^ #]/ && ind($0)==cind[sec] {
      c=trim($0); sub(/:.*/,"",c)
      if (sec=="tun" && c=="enable" && TUN!="") next
      if (sec=="tun" && (c=="auto-route" || c=="auto-redirect" || c=="auto-detect-interface") && TUN=="true") next
      if (sec=="dns" && c=="enhanced-mode" && DM!="") next
    }
    { print }
    END {
      if (!has["tun"] && TUN=="true") {
        print ""; print "# --- added by Clarity (tun without auto-route; routes are set by the module) ---"
        print "tun:"; print "  enable: true"; print "  device: " TD; print "  auto-route: false"; print "  auto-detect-interface: false"
      }
      if (TP!="" && !has["tproxy-port"]) print "tproxy-port: " TP
      if (RP!="" && !has["redir-port"]) print "redir-port: " RP
      if (RM!="" && !has["routing-mark"]) print "routing-mark: " RM
      if (LAN!="" && !has["allow-lan"]) print "allow-lan: true"
      # v1.8.0: the WebUI (节点/连接/订阅) talks to the controller; loopback only
      if (CTL!="" && !has["external-controller"]) print "external-controller: " CTL
      # remember the picked node of each select group across restarts (Concord default: off)
      if (!has["profile"]) { print ""; print "profile:"; print "  store-selected: true" }
      if (!has["dns"] && (DL!="" || DM!="")) {
        print ""; print "# --- added by Clarity (dns) ---"
        print "dns:"; print "  enable: true"
        if (DL!="") print "  listen: " DL
        print "  enhanced-mode: " (DM!="" ? DM : "fake-ip")
        print "  fake-ip-range: 198.18.0.1/16"
        print "  nameserver:"; print "    - 223.5.5.5"; print "    - 119.29.29.29"
      }
      if (SN!="" && !has["sniffer"]) {
        print ""; print "# --- added by Clarity (redir-host needs domain sniffing) ---"
        print "sniffer:"; print "  enable: true"; print "  force-dns-mapping: true"; print "  parse-pure-ip: true"
        print "  sniff:"; print "    HTTP:"; print "      ports: [80, 8080-8880]"
        print "    TLS:"; print "      ports: [443, 8443]"; print "    QUIC:"; print "      ports: [443, 8443]"
      }
      for (k in flow) if ((k=="tun" || k=="dns") && flow[k]) print "# Clarity: section " k " uses flow style {...}; not adjusted" > "/dev/stderr"
    }
  ' "$SRC" "$SRC" > "$OUT.tmp" 2> "$RUN_DIR/override.warn" || { rm -f "$OUT.tmp"; return 1; }
  [ -s "$RUN_DIR/override.warn" ] && logw "override: $(cat "$RUN_DIR/override.warn")"
  mv -f "$OUT.tmp" "$OUT"; chmod 600 "$OUT" 2>/dev/null
  inject_mitm
  return 0
}

# MITM page: replace any top-level `mitm:` block with the section the app generated
inject_mitm() {
  _sec="$DATA_DIR/mitm/section.yaml"
  [ -s "$_sec" ] || return 0
  if awk '/^[A-Za-z0-9_-]+:/ { skip = ($0 ~ /^mitm:/) } !skip' "$OUT" > "$OUT.m"; then
    printf '\n# --- added by Clarity (MITM page) ---\n' >> "$OUT.m"
    cat "$_sec" >> "$OUT.m"
    mv -f "$OUT.m" "$OUT"; chmod 600 "$OUT" 2>/dev/null
  else rm -f "$OUT.m"; fi
  # 开着解密时：
  #  - sniffer override-destination 关掉（否则解密后的转发丢域名，dial <nil>:80 "no IP found for"）
  #  - DNS 切 fake-ip：每个连接都带域名，不会拿到被污染/IPv6 的真实地址（FlClash 同做法）
  #  - dns.ipv6 false：节点只有 IPv4 时不给 App 返回 IPv6
  #  - listen 0.0.0.0:P -> [::]:P：IPv6 的 DNS 也劫持进核心，fake-ip 才对所有 App 生效
  if grep -q '^  enable: true' "$_sec"; then
    sed -i -E 's/^([[:space:]]*override-destination:[[:space:]]*)true/\1false/' "$OUT"
    mitm_dns
  fi
}

mitm_dns() {
  awk '
    function fin() {
      if (!indns || done) return
      if (!hm) print "  enhanced-mode: fake-ip"
      if (!hr) print "  fake-ip-range: 198.18.0.1/16"
      if (!h6) print "  ipv6: false"
      done = 1
    }
    /^[A-Za-z0-9_-]+:/ {
      fin()
      indns = ($0 ~ /^dns:[[:space:]]*(#.*)?$/)
      print; next
    }
    indns && /^  enhanced-mode:/ { print "  enhanced-mode: fake-ip"; hm = 1; next }
    indns && /^  fake-ip-range:/ { hr = 1 }
    indns && /^  ipv6:/          { print "  ipv6: false"; h6 = 1; next }
    indns && /^  listen:/ {
      v = $0; sub(/^  listen:[[:space:]]*/, "", v); sub(/[[:space:]]+#.*$/, "", v); sub(/[[:space:]]+$/, "", v); gsub(/["\047]/, "", v)
      if (v ~ /^0\.0\.0\.0:[0-9]+$/) { sub(/^0\.0\.0\.0/, "", v); print "  listen: \"[::]" v "\""; next }
    }
    { print }
    END { fin() }
  ' "$OUT" > "$OUT.d" && mv -f "$OUT.d" "$OUT" && chmod 600 "$OUT" 2>/dev/null
}

case "$1" in
  build)
    if build; then [ "$JSON" = 1 ] && printf '{%s}\n' "$(jkv status ok)"; exit 0
    else [ "$JSON" = 1 ] && printf '{%s}\n' "$(jkv status error)"; exit 1; fi ;;
  diff)
    build >/dev/null 2>&1
    diff -u "$SRC" "$OUT" 2>/dev/null || true ;;
  path) printf '%s\n' "$OUT" ;;
  *) echo "usage: override.sh {build|diff|path} [--json]"; exit 2 ;;
esac
