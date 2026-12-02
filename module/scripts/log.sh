#!/system/bin/sh
# log.sh — incremental log reader for the WebUI.
# Usage: log.sh tail [--since <byte-offset>] [--json] [--level all|module|core|warn]
# Returns new lines plus the next offset so the UI can poll incrementally.

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"

JSON=0; SINCE=0; LEVEL=all
shift_done=0
# parse (first arg is the subcommand)
cmd="$1"; shift 2>/dev/null
while [ $# -gt 0 ]; do
  case "$1" in
    --since) SINCE="$2"; shift 2;;
    --json)  JSON=1; shift;;
    --level) LEVEL="$2"; shift 2;;
    *) shift;;
  esac
done

# module lines: "YYYY-MM-DD HH:MM:SS [LEVEL] ..." ; everything else is core (concord) output
MOD_RE='^[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9:]{8} \[(INFO|WARN|ERROR)\]'
filter() {
  case "$LEVEL" in
    warn)   grep -E '\[(WARN|ERROR)\]|level=(warning|error|fatal)';;
    core)   grep -vE "$MOD_RE";;
    module) grep -E "$MOD_RE";;
    *)      cat;;
  esac
}

case "$cmd" in
  tail)
    [ -f "$LOG_FILE" ] || { [ "$JSON" = "1" ] && printf '{"offset":0,"lines":[]}\n' || true; exit 0; }
    _size=$(wc -c < "$LOG_FILE" 2>/dev/null || echo 0)
    case "$SINCE" in ''|*[!0-9]*) SINCE=0;; esac
    # if file shrank (rotation), reset
    [ "$SINCE" -gt "$_size" ] && SINCE=0
    # first load: only the last 64 KB (the old `dd bs=1` read byte-by-byte and took seconds)
    [ "$SINCE" = 0 ] && [ "$_size" -gt 65536 ] && SINCE=$(( _size - 65536 ))
    # read exactly [SINCE, _size): bytes appended meanwhile are picked up next poll
    _new=$(tail -c +$(( SINCE + 1 )) "$LOG_FILE" 2>/dev/null | head -c $(( _size - SINCE )))
    if [ "$JSON" = "1" ]; then
      printf '{"offset":%s,"lines":[' "$_size"
      _first=1
      printf '%s\n' "$_new" | filter | while IFS= read -r line; do [ -z "$line" ] && continue
        [ "$_first" = "1" ] || printf ','
        printf '"%s"' "$(json_esc "$line")"
        _first=0
      done
      printf ']}\n'
    else
      printf '%s' "$_new" | filter
    fi
    ;;
  clear)
    : > "$LOG_FILE" 2>/dev/null
    [ "$JSON" = "1" ] && printf '{"status":"ok"}\n' || echo cleared
    ;;
  *) echo "usage: log.sh {tail [--since N] [--level all|module|core|warn] [--json] | clear}"; exit 2 ;;
esac
