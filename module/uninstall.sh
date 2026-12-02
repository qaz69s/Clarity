#!/system/bin/sh
# uninstall.sh — stop process; keep user data by default (ask-style: leave data dir).
# Runs when the module is removed.

DIR=/data/adb/modules/mihomo-tun/scripts
[ -d "$DIR" ] || DIR=/data/adb/mihomo-tun/scripts
[ -f "$DIR/smart.sh" ] && "$DIR/smart.sh" kill >/dev/null 2>&1
if [ -f "$DIR/core.sh" ]; then
  "$DIR/core.sh" stop 2>/dev/null
fi
# make sure no transparent-proxy rule survives the module
[ -f "$DIR/proxy.sh" ] && "$DIR/proxy.sh" down >/dev/null 2>&1

# Do NOT delete /data/adb/mihomo-tun (config, logs, backups, settings).
# The user can remove it manually if desired:
#   rm -rf /data/adb/mihomo-tun
exit 0
