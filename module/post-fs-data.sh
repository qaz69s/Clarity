#!/system/bin/sh
# post-fs-data.sh — runs EARLY. Must NOT start processes or touch the network.
# Only clears stale runtime markers from a previous session.

DATA_DIR=/data/adb/Clarity
# 旧数据目录：安装时已搬到 /data/adb/Clarity；旧模块在重启前可能又建了空壳，清掉
[ -d /data/adb/mihomo-tun ] && [ -d "$DATA_DIR" ] && rm -rf /data/adb/mihomo-tun
RUN_DIR="$DATA_DIR/run"
mkdir -p "$RUN_DIR" 2>/dev/null

# Remove stale pid/lock so a fresh boot starts cleanly. Do NOT remove disable/state.
rm -f "$RUN_DIR/core.pid" "$RUN_DIR/mihomo.pid" "$RUN_DIR/core.lock" 2>/dev/null
rmdir "$RUN_DIR/core.lock.d" 2>/dev/null
rm -rf "$RUN_DIR/core.lock.d" "$RUN_DIR/smart.pid" "$RUN_DIR/proxy.state" "$RUN_DIR/last_error" 2>/dev/null

# A smart pause from the previous session must not survive a reboot: otherwise
# service.sh's plain start is skipped forever when smart is off / undecided.
if [ "$(cat "$RUN_DIR/state" 2>/dev/null)" = "paused_by_smart" ]; then
  printf 'stopped' > "$RUN_DIR/state"
fi

# Note: boot.mark is intentionally left for service.sh to evaluate anti-brick.
exit 0
