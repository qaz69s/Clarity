#!/system/bin/sh
# icon.sh URL — download a proxy-group icon and print it base64-encoded on one line.
# Used by the WebUI when the WebView itself cannot load the image. Exit 1 on failure.
DIR=$(cd "$(dirname "$0")" && pwd)
_u="$1"
case "$_u" in http://*|https://*) ;; *) exit 1 ;; esac
_t="${TMPDIR:-/data/local/tmp}/clarity_icon.$$"
_ok=1
if command -v curl >/dev/null 2>&1; then
  curl -sfL -m 10 --max-filesize 262144 -o "$_t" "$_u" 2>/dev/null && _ok=0
fi
if [ "$_ok" != 0 ]; then
  . "$DIR/lib.sh"
  _bb=$(find_busybox)
  [ -n "$_bb" ] && "$_bb" wget -q -T 10 -O "$_t" "$_u" 2>/dev/null && _ok=0
fi
if [ "$_ok" = 0 ] && [ -s "$_t" ]; then
  _sz=$(wc -c < "$_t" | tr -d ' ')
  if [ "$_sz" -le 262144 ]; then
    if base64 -w 0 "$_t" 2>/dev/null; then :; else base64 "$_t" | tr -d '\n'; fi
    rm -f "$_t"; exit 0
  fi
fi
rm -f "$_t"; exit 1
