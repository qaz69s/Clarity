#!/system/bin/sh
# service.sh — boot entry (late_start service). ALL startup logic lives here, with timeouts.
# Depends on: lib.sh, core.sh. Waits for boot_completed, then starts via core.sh.

DIR="$(cd "$(dirname "$0")/scripts" 2>/dev/null && pwd)"
[ -d "$DIR" ] || DIR="$(cd "$(dirname "$0")" && pwd)/scripts"
. "$DIR/lib.sh"

logi "service: boot entry"

# MITM page: trust its CA again once the system is up (no-op unless trusted; background, bounded)
[ -f "$DATA_DIR/mitm/trust.on" ] && ( sh "$DIR/mitm.sh" boot >/dev/null 2>&1 & )

# --- anti-brick: detect previous incomplete boot -----------------------------
# boot.mark exists means last boot set it but never cleared it => incomplete.
FAILS_FILE="$RUN_DIR/boot.fails"
if [ -f "$BOOT_MARK" ]; then
  _f=$(cat "$FAILS_FILE" 2>/dev/null || echo 0)
  _f=$(( _f + 1 ))
  printf '%s' "$_f" > "$FAILS_FILE"
  logw "service: previous boot did not complete cleanly (count=$_f)"
  if [ "$_f" -ge 2 ]; then
    loge "service: 2 consecutive incomplete boots -> self-disable to prevent bootloop"
    : > "$DISABLE_FILE"
    set_state disabled
    rm -f "$BOOT_MARK"
    exit 0
  fi
else
  printf '0' > "$FAILS_FILE"
fi

# hard disable?
if [ -f "$DISABLE_FILE" ]; then
  logi "service: disabled (disable file), exiting"
  set_state disabled
  exit 0
fi
# ENABLE=0 only turns off auto-start; it is not a "disabled" state
if [ "$(get ENABLE 1)" = "0" ]; then
  logi "service: auto-start off, exiting"
  set_state stopped
  # the smart daemon is independent of auto-start
  [ "$(get SMART off)" = "on" ] && "$DIR/smart.sh" ensure >/dev/null 2>&1
  # hosted-config schedule is independent of auto-start too
  "$DIR/sub.sh" ensure >/dev/null 2>&1
  exit 0
fi

# --- wait for boot_completed, with overall timeout ---------------------------
: > "$BOOT_MARK"                       # set mark; cleared only after we finish
_wait=0
while [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ]; do
  sleep 2; _wait=$(( _wait + 2 ))
  [ "$_wait" -ge 120 ] && { logw "service: boot_completed wait timeout"; break; }
done

_delay=$(get BOOT_DELAY 10)
logi "service: boot_completed, extra delay ${_delay}s"
sleep "$_delay"

# --- start core (bounded: core.sh has its own readiness timeout) -------------
logi "service: invoking core.sh start"
"$DIR/core.sh" start
_rc=$?
logi "service: core.sh start rc=$_rc"

# --- smart daemon (optional) -------------------------------------------------
if [ "$(get SMART off)" = "on" ]; then
  logi "service: launching smart daemon"
  "$DIR/smart.sh" ensure >/dev/null 2>&1
fi

# --- hosted config schedule (only runs when a hosted url + interval are set) ---
"$DIR/sub.sh" ensure >/dev/null 2>&1

# --- boot finished cleanly: clear mark & fail counter ------------------------
rm -f "$BOOT_MARK"
printf '0' > "$FAILS_FILE"
logi "service: boot sequence complete"
exit 0
