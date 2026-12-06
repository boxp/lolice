#!/bin/sh
# Fake rclone for r0-bandwidth-test.bb: "gd:" is the local directory $FAKE_ROOT.
# Only the subcommands r0-bandwidth.sh uses. Folder ID = inode number.
set -eu
map() { case "$1" in gd:*) echo "$FAKE_ROOT/${1#gd:}" ;; *) echo "$1" ;; esac; }
cmd=$1; shift
logf=""; args=""; stat=0; dirs=0
while [ $# -gt 0 ]; do
  case "$1" in
    --log-file) logf=$2; shift ;;
    --transfers|--drive-chunk-size|--retries|--low-level-retries) shift ;;
    --stat) stat=1 ;;
    --dirs-only) dirs=1 ;;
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
    # Same layout as rclone 1.76 --stat: pretty-printed, tab indent, space after colon.
    if [ $stat = 1 ]; then printf '{\n\t"Path": "%s",\n\t"Name": "%s",\n\t"Size": -1,\n\t"IsDir": true,\n\t"ID": "id%s"\n}\n' "$(basename "$d")" "$(basename "$d")" "$(stat -c %i "$d")"; exit 0; fi
    echo "["; first=1
    for x in "$d"/*; do [ -f "$x" ] || continue
      [ $first = 1 ] || echo ","; first=0
      printf '{"Path":"%s","Name":"%s","Size":%s,"IsDir":false,"ID":"f%s"}' "$(basename "$x")" "$(basename "$x")" "$(stat -c %s "$x")" "$(stat -c %i "$x")"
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
      [ "${FAKE_CORRUPT_DOWNLOAD:-}" = 1 ] && printf 'X' | dd of="$dst/r0-1.bin" bs=1 count=1 conv=notrunc 2>/dev/null
      [ "${FAKE_INJECT_FOREIGN:-}" = 1 ] && echo x > "$src/x.txt"
    fi
    exit 0 ;;
  purge) [ "${FAKE_PURGE_NOOP:-}" = 1 ] || rm -rf "$(map "$1")" ;;
  *) echo "fake-rclone: unsupported $cmd" >&2; exit 9 ;;
esac
