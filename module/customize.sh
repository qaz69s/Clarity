#!/system/bin/sh
# customize.sh — install-time setup
# Responsibilities: arch check, release files, permissions, first-run example config.
# Dependencies: Magisk/KernelSU/APatch installer environment (ui_print, $MODPATH, abi check).
# This script does NOT start any process and does NOT touch the network.

SKIPUNZIP=0

DATA_DIR=/data/adb/Clarity

ui_print "- Clarity (Concord) installer"

# ---- 1. Architecture check: arm64-v8a only --------------------------------
case "${ARCH:-$(getprop ro.product.cpu.abi)}" in
  arm64*) ui_print "- Arch: arm64-v8a OK" ;;
  *)
    ui_print "! Unsupported arch: ${ARCH:-unknown} (arm64-v8a required)"
    abort "! Aborting installation"
    ;;
esac

# ---- 2. Kernel capability hints (non-fatal at install time) ---------------
ui_print "- Concord 版：TUN / TPROXY / REDIRECT / 混合，路由与规则均由模块设置"
if grep -q TPROXY /proc/net/ip_tables_targets 2>/dev/null; then
  ui_print "- iptables TPROXY supported"
else
  ui_print "- iptables TPROXY not listed (module may load on demand)"
fi

# ---- 2b. 数据目录从 /data/adb/mihomo-tun 搬到 /data/adb/Clarity ------------
OLD_DATA=/data/adb/mihomo-tun
if [ -d "$OLD_DATA" ] && [ ! -e "$DATA_DIR" ]; then
  ui_print "- Moving data dir: $OLD_DATA -> $DATA_DIR"
  mv "$OLD_DATA" "$DATA_DIR"
  for _f in "$DATA_DIR/settings.ini" "$DATA_DIR/config.yaml"; do
    [ -f "$_f" ] && sed -i "s#$OLD_DATA#$DATA_DIR#g" "$_f"
  done
  rm -f "$DATA_DIR"/logs/mihomo-tun.log* 2>/dev/null
fi

# ---- 2c. 模块 id 从 mihomo-tun 改为 Clarity：旧模块下次重启时由管理器移除 ----
if [ -d /data/adb/modules/mihomo-tun ]; then
  touch /data/adb/modules/mihomo-tun/remove
  ui_print "- Old module mihomo-tun will be removed on reboot"
fi

# ---- 3. Create user data directory (config lives here, module never edits) -
ui_print "- Preparing data dir: $DATA_DIR"
mkdir -p "$DATA_DIR/run" "$DATA_DIR/logs" "$DATA_DIR/backup" "$DATA_DIR/config" 2>/dev/null

# ---- 4. First-run example config (only if user has none) ------------------
if [ ! -f "$DATA_DIR/config.yaml" ]; then
  ui_print "- No config.yaml found, writing a minimal EXAMPLE (edit before use)"
  cp -f "$MODPATH/config.example.yaml" "$DATA_DIR/config.yaml"
else
  ui_print "- Existing config.yaml kept untouched"
fi

# ---- 5. Default settings.ini (module-only settings) -----------------------
if [ ! -f "$DATA_DIR/settings.ini" ]; then
  cp -f "$MODPATH/settings.default.ini" "$DATA_DIR/settings.ini"
  ui_print "- Wrote default settings.ini"
else
  # upgrade: keep user values, append keys introduced by this version
  _added=0
  grep -E '^[A-Z_]+=' "$MODPATH/settings.default.ini" | while IFS= read -r _l; do
    _k=${_l%%=*}
    grep -qE "^[[:space:]]*$_k=" "$DATA_DIR/settings.ini" || printf '%s\n' "$_l" >> "$DATA_DIR/settings.ini"
  done
  # v1.7.5 migration: v1.7.2-v1.7.4 shipped ROUTING_MARK=6666, which broke the core's
  # outbound routing in TPROXY / REDIRECT modes. Clear it only if it is still that default.
  if grep -qE '^ROUTING_MARK=6666([[:space:]]|$)' "$DATA_DIR/settings.ini"; then
    sed -i 's/^ROUTING_MARK=6666.*/ROUTING_MARK=/' "$DATA_DIR/settings.ini"
    ui_print "- Cleared ROUTING_MARK=6666 (caused no-proxy in TPROXY/REDIRECT)"
  fi
  # v2.0.0 (Concord)
  # the mihomo help text of BIN_PATH no longer applies; a path to bin/mihomo would break start
  if grep -qE '^BIN_PATH=.*mihomo' "$DATA_DIR/settings.ini"; then
    sed -i -E 's#^BIN_PATH=.*#BIN_PATH=#' "$DATA_DIR/settings.ini"
    ui_print "- BIN_PATH pointed at mihomo; cleared (now bin/concord)"
  fi
  # 仓库搬到 qaz69s/Clarity：旧默认的内核来源改过来（用户自己填的别的仓库不动）
  if grep -qE '^CORE_REPO=qaz69s/concord([[:space:]]|$)' "$DATA_DIR/settings.ini"; then
    sed -i -E 's#^CORE_REPO=qaz69s/concord#CORE_REPO=qaz69s/Clarity#' "$DATA_DIR/settings.ini"
    ui_print "- CORE_REPO: qaz69s/concord -> qaz69s/Clarity"
  fi
  ui_print "- Existing settings.ini kept (new options merged)"
fi

# ---- 6. Permissions -------------------------------------------------------
# Scripts executable
set_perm_recursive "$MODPATH/scripts" 0 0 0755 0755
set_perm_recursive "$MODPATH/webroot" 0 0 0755 0644
set_perm "$MODPATH/service.sh"   0 0 0755
set_perm "$MODPATH/action.sh"    0 0 0755
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
[ -f "$DATA_DIR/config/apps.list" ] || : > "$DATA_DIR/config/apps.list"

# concord binary: CI bundles the latest upstream build into bin/. Fallback: keep a previously installed one.
# (An old bin/mihomo is NOT carried over: this build runs Concord.)
_OLD=/data/adb/modules/Clarity/bin
[ -f "$_OLD/concord" ] || _OLD=/data/adb/modules/mihomo-tun/bin
if [ -f "$MODPATH/bin/concord" ]; then
  set_perm "$MODPATH/bin/concord" 0 0 0755
elif [ -f "$_OLD/concord" ]; then
  mkdir -p "$MODPATH/bin"
  cp -f "$_OLD/concord" "$MODPATH/bin/concord" 2>/dev/null
  [ -f "$_OLD/concord.version" ] && cp -f "$_OLD/concord.version" "$MODPATH/bin/concord.version"
  set_perm "$MODPATH/bin/concord" 0 0 0755
  ui_print "- Kept previously installed Concord core"
else
  ui_print "- 未内置 Concord 内核（官方暂无 Android 可执行文件）"
  ui_print "  放到 $MODPATH/bin/concord，或在 settings.ini 填 CORE_URL / CORE_REPO"
  ui_print "  再到 Clarity App 里点「下载内核」，或运行:"
  ui_print "  sh /data/adb/modules/Clarity/scripts/update.sh core"
fi
# old mihomo caches would mislabel the version / validation
rm -f "$DATA_DIR/run/version.cache" "$DATA_DIR/run/version.full" "$DATA_DIR/run/validate.cache" 2>/dev/null
mkdir -p "$DATA_DIR/core" 2>/dev/null

# Data dir: config 600, dir 700 (privacy)
chmod 700 "$DATA_DIR"
[ -f "$DATA_DIR/config.yaml" ] && chmod 600 "$DATA_DIR/config.yaml"
[ -f "$DATA_DIR/settings.ini" ] && chmod 600 "$DATA_DIR/settings.ini"

ui_print "- Install done. Reboot or use the action button to start."
ui_print "- Edit $DATA_DIR/config.yaml (proxies / rules / dns). 运行副本会按模式调整 tun（auto-route 始终关闭）。"
