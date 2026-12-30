#!/bin/sh
# Fake rclone for r0-bandwidth-test.bb: "gd:" is the local directory $FAKE_ROOT.
# Only the subcommands r0-bandwidth.sh uses. Folder ID = inode number.
set -eu
map() { case "$1" in gd:*) echo "$FAKE_ROOT/${1#gd:}" ;; *) echo "$1" ;; esac; }
cmd=$1; shift
logf=""; args=""; stat=0; dirs=0; files=0
while [ $# -gt 0 ]; do
  case "$1" in
    --log-file) logf=$2; shift ;;
    --transfers|--drive-chunk-size|--retries|--low-level-retries) shift ;;
    --stat) stat=1 ;;
    --dirs-only) dirs=1 ;;
    --files-only) files=1 ;;
    --*) : ;;
    -*) : ;;
    *) args="$args $1" ;;
  esac
  shift
done
set -- $args
case "$cmd" in
  lsf)
    d=$(map "$1"); [ -d "$d" ] || exit 3
    for x in "$d"/*; do [ -e "$x" ] || continue; if [ -d "$x" ]; then echo "$(basename "$x")/"; elif [ $dirs = 0 ]; then basename "$x"; fi; done ;;
  mkdir) mkdir -p "$(map "$1")" ;;
  lsjson)
    d=$(map "$1"); [ -e "$d" ] || exit 3
    # rclone 1.76 --stat on a Drive directory: the directory is the command's fs root,
    # so it comes back as a synthetic entry WITHOUT an ID (pretty-printed, tab indent).
    if [ $stat = 1 ]; then printf '{\n\t"Path": "",\n\t"Name": "",\n\t"Size": -1,\n\t"IsDir": true\n}\n'; exit 0; fi
    # Listing: one compact object per line, directories and files carry an ID.
    echo "["; first=1
    for x in "$d"/*; do [ -e "$x" ] || continue
      if [ -d "$x" ]; then [ $files = 0 ] || continue; sz=-1; isdir=true; else [ $dirs = 0 ] || continue; sz=$(stat -c %s "$x"); isdir=false; fi
      [ $first = 1 ] || echo ","; first=0
      printf '{"Path":"%s","Name":"%s","Size":%s,"MimeType":"x","ModTime":"2026-12-06T00:00:00Z","IsDir":%s,"ID":"id%s"}' "$(basename "$x")" "$(basename "$x")" "$sz" "$isdir" "$(stat -c %i "$x")"
    done
    echo; echo "]" ;;
  copy)
    src=$(map "$1"); dst=$(map "$2"); mkdir -p "$dst"
    [ -z "$logf" ] || printf '%b' "${FAKE_LOG:-}" >> "$logf"
    case "$1" in gd:*) dir=down ;; *) dir=up ;; esac
    n=0
    for x in "$src"/*; do [ -f "$x" ] || continue
      cp "$x" "$dst/"; n=$((n+1))
      if [ $dir = up ] && [ "${FAKE_FAIL_UPLOAD:-}" = 1 ]; then exit 1; fi
    done
    if [ $dir = down ]; then
      [ "${FAKE_FAIL_DOWNLOAD:-}" = 1 ] && exit 1
      if [ "${FAKE_CORRUPT_DOWNLOAD:-}" = 1 ]; then
        # The real file is random, so its first byte can already be X: always write a different one.
        b=X; [ "$(head -c 1 "$dst/r0-1.bin")" != X ] || b=Y
        printf '%s' "$b" | dd of="$dst/r0-1.bin" bs=1 count=1 conv=notrunc 2>/dev/null
      fi
      [ "${FAKE_INJECT_FOREIGN:-}" = 1 ] && echo x > "$src/x.txt"
    fi
    exit 0 ;;
  purge) [ "${FAKE_PURGE_NOOP:-}" = 1 ] || rm -rf "$(map "$1")" ;;
  *) echo "fake-rclone: unsupported $cmd" >&2; exit 9 ;;
esac
