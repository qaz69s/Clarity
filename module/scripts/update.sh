#!/system/bin/sh
# update.sh — kernel(core)/geodata update with verify-then-swap and rollback.
# Usage: update.sh core [--json] | update.sh geodata [--json]
# Depends on: lib.sh, curl/wget. Download -> verify -> backup -> atomic replace.
# Subscriptions are NOT handled here (the core's proxy-providers owns that).

DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/lib.sh"

JSON=0
for a in "$@"; do [ "$a" = "--json" ] && JSON=1; done
emit() { # STATUS MESSAGE
  if [ "$JSON" = "1" ]; then
    printf '{%s,%s}\n' "$(jkv status "$1")" "$(jkv message "$2")"
  else
    echo "[$1] $2"
  fi
}

TMP="$RUN_DIR/update.tmp"
mkdir -p "$TMP" 2>/dev/null

fetch() { # URL OUTFILE -> rc
  _u="$1"; _o="$2"
  _p=$(get GH_PROXY "")
  case "$_u" in https://github.com/*|https://api.github.com/*) [ -n "$_p" ] && _u="${_p%/}/$_u" ;; esac
  _bb=""
  for c in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
    [ -x "$c" ] && { _bb="$c"; break; }
  done
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL --connect-timeout 15 -m 170 -o "$_o" "$_u"
  elif command -v wget >/dev/null 2>&1; then
    wget -q -T 120 -O "$_o" "$_u"
  elif [ -n "$_bb" ]; then
    "$_bb" wget -q -T 120 -O "$_o" "$_u"
  else
    loge "update: no curl/wget available"; return 1
  fi
}

# Resolve the Concord core download url.
# Order: CORE_URL (direct link) -> latest GitHub release of CORE_REPO with an
# android/linux arm64 executable asset. Upstream concord-net/concord publishes no
# executables yet, so set CORE_REPO to a fork that builds one (see README), or CORE_URL.
resolve_core_url() {
  _url=$(get CORE_URL "")
  if [ -n "$_url" ]; then printf '%s' "$_url"; return 0; fi
  _repo=$(get CORE_REPO "qaz69s/concord")
  _chan=$(get CORE_CHANNEL release)
  _api="https://api.github.com/repos/$_repo/releases/latest"
  [ "$_chan" = "prerelease" ] && _api="https://api.github.com/repos/$_repo/releases"
  _j="$TMP/releases.json"
  fetch "$_api" "$_j" || return 1
  # executable for arm64 android/linux; never the libconcord.so library
  _dl=$(grep -oE '"browser_download_url": *"[^"]+"' "$_j" \
        | cut -d'"' -f4 \
        | grep -iE 'concord[^/]*(android|linux)[^/]*(arm64|aarch64)' \
        | grep -viE '\.so(\.|$)|\.sha256|\.sig|\.asc' \
        | head -n1)
  [ -z "$_dl" ] && return 1
  printf '%s' "$_dl"
}

update_core() {
  # explicit user action (WebUI/CLI/installer) always allowed; CORE_DOWNLOAD only gates auto-download in core.sh
  _url=$(resolve_core_url) || { emit error "找不到 Concord 可执行文件下载地址（官方暂无发布，需在 settings.ini 填 CORE_URL 或 CORE_REPO，或手动放置 bin/concord）"; return 1; }
  logi "update core: $_url"
  _dl="$TMP/concord.dl"; _new="$TMP/concord.new"
  fetch "$_url" "$_dl" || { emit error "download failed"; return 1; }

  # unpack: .tar.gz/.tgz (take the 'concord' member) | .gz | raw binary
  rm -f "$_new"
  case "${_url%%\?*}" in
    *.tar.gz|*.tgz)
      rm -rf "$TMP/x"; mkdir -p "$TMP/x"
      tar -xzf "$_dl" -C "$TMP/x" 2>/dev/null || { emit error "extract failed"; return 1; }
      _f=$(find "$TMP/x" -type f -name concord 2>/dev/null | head -n1)
      [ -n "$_f" ] || { emit error "no 'concord' file inside archive"; return 1; }
      cp -f "$_f" "$_new" ;;
    *)
      if gzip -t "$_dl" >/dev/null 2>&1; then
        gzip -dc "$_dl" > "$_new" 2>/dev/null || { emit error "decompress failed"; return 1; }
      else
        cp -f "$_dl" "$_new"
      fi ;;
  esac
  chmod 0755 "$_new"

  # verify it runs (concord has no -v; `run -h` prints usage)
  if ! core_ok "$_new"; then
    emit error "verify failed: new binary does not run (concord run -h)"; return 1
  fi

  _bin=$(bin_path)
  _dir=$(dirname "$_bin")
  mkdir -p "$_dir" 2>/dev/null

  # backup old (if any)
  if [ -f "$_bin" ]; then
    cp -f "$_bin" "$_bin.bak" 2>/dev/null && logi "update core: backed up old -> $_bin.bak"
  fi

  # atomic replace (same dir)
  if cp -f "$_new" "$_bin.swap" && mv -f "$_bin.swap" "$_bin"; then
    chmod 0755 "$_bin"
    # version label: release tag from the url if present, else the file name
    _ver=$(printf '%s' "$_url" | sed -n 's#.*/download/\([^/]*\)/.*#\1#p')
    [ -z "$_ver" ] && _ver=$(basename "${_url%%\?*}")
    printf '%s\n' "$_ver" > "$_bin.version"
    rm -f "$RUN_DIR/version.cache" "$RUN_DIR/version.full" "$RUN_DIR/validate.cache"
    emit ok "core updated: concord $_ver"
    return 0
  else
    # rollback
    [ -f "$_bin.bak" ] && mv -f "$_bin.bak" "$_bin"
    emit error "replace failed, rolled back"; return 1
  fi
}

update_geodata() {
  # Concord reads Country.mmdb (GEOIP), GeoSite.dat (GEOSITE), ASN.mmdb (IP-ASN)
  # from its home dir; names are case-sensitive. Entries: <remote>:<local>
  _dir=$(core_home); mkdir -p "$_dir" 2>/dev/null
  _base="https://github.com/MetaCubeX/meta-rules-dat/releases/latest/download"
  _ok=1
  for pair in country.mmdb:Country.mmdb geosite.dat:GeoSite.dat GeoLite2-ASN.mmdb:ASN.mmdb; do
    _r=${pair%%:*}; f=${pair#*:}
    _u="$_base/$_r"; _tmp="$TMP/$f"
    if fetch "$_u" "$_tmp"; then
      # minimal sanity: non-empty
      if [ -s "$_tmp" ]; then
        [ -f "$_dir/$f" ] && cp -f "$_dir/$f" "$_dir/$f.bak"
        mv -f "$_tmp" "$_dir/$f" && logi "update geodata: $f ok" || _ok=0
      else
        logw "update geodata: $f empty, skipped"; _ok=0
      fi
    else
      logw "update geodata: $f download failed"; _ok=0
    fi
  done
  [ "$_ok" = "1" ] && emit ok "geodata updated" || emit warn "geodata partially updated (see log)"
}

case "$1" in
  info)
    _b=$(bin_path)
    if core_ok "$_b"; then
      _v=$(core_version_label); [ -z "$_v" ] && _v="concord"
      if [ "$JSON" = "1" ]; then printf '{"installed":true,%s,%s}\n' "$(jkv version "$_v")" "$(jkv path "$_b")"
      else echo "installed: $_v ($_b)"; fi
    else
      if [ "$JSON" = "1" ]; then printf '{"installed":false,%s}\n' "$(jkv path "$_b")"
      else echo "not installed ($_b)"; fi
    fi
    exit 0
    ;;
  core)    update_core ;;
  geodata) update_geodata ;;
  *) echo "usage: update.sh {info|core|geodata} [--json]"; exit 2 ;;
esac

rm -rf "$TMP" 2>/dev/null
