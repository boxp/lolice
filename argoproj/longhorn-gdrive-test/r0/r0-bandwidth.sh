#!/bin/sh
# BOXP-1060 R-0: measure the plain Google Drive upload / download speed with
# synthetic random data only (8 x 128 MiB = 1 GiB) through the existing
# dedicated drive.file client. Spec: Obsidian
# Projects/longhorn-gdrive-test/spec.md §6. One shot (backoffLimit 0).
#
# Touches only REMOTE/FOLDER, which must not exist at the start; before the
# delete it checks the folder ID taken at creation and that every name inside
# is one of ours. rclone logs stay in WORK (never printed: no secrets out);
# only counts and numbers go to the result line / termination message.
set -u

RCLONE=${RCLONE:-rclone}
REMOTE=${REMOTE:-gd:boxp891-longhorn-test}
FOLDER=${FOLDER:-boxp1060-r0-1}
WORK=${WORK:-/work}
TERM_LOG=${TERM_LOG:-/dev/termination-log}
FILE_BYTES=${FILE_BYTES:-134217728}
NFILES=8
STEP_TIMEOUT=${STEP_TIMEOUT:-1800}

# §6.1-4: the daily backup window 23:45-02:45 UTC (HHMM, start inclusive).
in_window() {
  if [ "$1" -ge 2345 ] || [ "$1" -lt 245 ]; then echo in; else echo out; fi
}

# §6.1-13: verdict from the upload MiB/s and the 403+429 count.
verdict() {
  awk -v u="$1" -v e="$2" 'BEGIN {
    if (u + 0 >= 5.0 && e + 0 == 0) print "r1_go";
    else if (u + 0 >= 2.5) print "r1_verify";
    else print "stop_drive" }'
}

[ "${R0_LIB_ONLY:-}" = 1 ] && return 0 2>/dev/null

now() { cut -d' ' -f1 /proc/uptime; }
secs() { awk -v a="$1" -v b="$2" 'BEGIN { printf "%.1f", b - a }'; }
mibps() { awk -v s="$1" -v n="$2" 'BEGIN { if (s > 0) printf "%.2f", n / 1048576 / s; else print "null" }'; }
count() { cat "$WORK"/*.log 2>/dev/null | grep -cE "$1"; }
names() { i=1; while [ $i -le $NFILES ]; do echo "r0-$i.bin"; i=$((i + 1)); done; }
# rclone 1.76 `lsjson --stat` on a Drive directory makes it the fs root and returns
# a synthetic entry without an ID, so take the ID from the parent listing instead.
folder_id() { "$RCLONE" lsjson "$REMOTE" --dirs-only 2>/dev/null | tr -d " \t\n" | tr '}' '\n' | grep -F "\"Name\":\"$FOLDER\"," | sed -n 's/.*"ID":"\([^"]*\)".*/\1/p' | head -n 1; }
remote_files() { "$RCLONE" lsjson "$REMOTE/$FOLDER" --files-only 2>/dev/null | sed -n 's/.*"Name":"\([^"]*\)".*"Size":\([0-9-]*\).*/\1 \2/p' | sort; }
rc() { timeout "$STEP_TIMEOUT" "$RCLONE" "$@"; }
COPY_FLAGS="--transfers 4 --drive-chunk-size 64M --drive-use-trash=false --retries 1 --low-level-retries 10 -vv"

RESULT=ok; UP_S=null; DOWN_S=null; DELETE_S=null; UP_MIBPS=null; DOWN_MIBPS=null
HASH_MATCH=null; CLEANUP=none; LOCAL_CLEANUP=none; VERDICT=null; CREATED_ID=""
TOP_BEFORE=""; STARTED=$(date -u +%Y-%m-%dT%H:%M:%SZ)
TOTAL=$((FILE_BYTES * NFILES))

fail() { [ "$RESULT" = ok ] && RESULT="failed/$1"; }

finish() {
  H403=$(count 'Error 403'); H429=$(count 'Error 429'); H5XX=$(count 'Error 5[0-9][0-9]')
  LLR=$(count 'low level retry'); RETRIES=$(count 'Attempt [2-9][0-9]*/')
  rm -rf "$WORK"/up "$WORK"/down "$WORK"/*.log "$WORK"/sha256 2>/dev/null
  if [ -z "$(ls -A "$WORK" 2>/dev/null)" ]; then LOCAL_CLEANUP=ok; else LOCAL_CLEANUP=ng; fi
  if [ "$RESULT" = ok ]; then
    case "$CLEANUP" in ok) ;; *) RESULT="failed/cleanup" ;; esac
    [ "$LOCAL_CLEANUP" = ok ] || RESULT="failed/local_cleanup"
  fi
  [ "$RESULT" = ok ] && VERDICT="\"$(verdict "$UP_MIBPS" $((H403 + H429)))\""
  JSON=$(printf '{"result":"%s","folder":"%s","started":"%s","ended":"%s","files":%s,"bytes":%s,"up_s":%s,"up_mibps":%s,"down_s":%s,"down_mibps":%s,"hash_match":%s,"http403":%s,"http429":%s,"http5xx":%s,"low_level_retries":%s,"retries":%s,"delete_s":%s,"cleanup":"%s","local_cleanup":"%s","verdict":%s}' \
    "$RESULT" "$FOLDER" "$STARTED" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$NFILES" "$TOTAL" "$UP_S" "$UP_MIBPS" "$DOWN_S" "$DOWN_MIBPS" \
    "$HASH_MATCH" "$H403" "$H429" "$H5XX" "$LLR" "$RETRIES" "$DELETE_S" "$CLEANUP" "$LOCAL_CLEANUP" "$VERDICT")
  printf '%s' "$JSON" > "$TERM_LOG" 2>/dev/null || true
  echo "R0-RESULT $JSON"
  [ "$RESULT" = ok ] && exit 0
  exit 1
}

# §6.1-11: delete only the folder we created, only when it still holds our names.
cleanup_remote() {
  [ -n "$CREATED_ID" ] || return 0
  id=$(folder_id)
  if [ "$id" != "$CREATED_ID" ]; then CLEANUP="ng:id"; return; fi
  expected=$(names)
  for n in $(remote_files | cut -d' ' -f1); do
    echo "$expected" | grep -qx "$n" || { CLEANUP="ng:foreign"; return; }
  done
  t0=$(now)
  if ! rc purge "$REMOTE/$FOLDER" --drive-use-trash=false --log-file "$WORK/purge.log" -vv; then
    CLEANUP="ng:purge"; return
  fi
  DELETE_S=$(secs "$t0" "$(now)")
  top=$("$RCLONE" lsf "$REMOTE" --dirs-only 2>/dev/null) || { CLEANUP="ng:list"; return; }
  if echo "$top" | grep -qx "$FOLDER/"; then CLEANUP="ng:still_exists"; return; fi
  if [ "$(echo "$top" | sort)" != "$TOP_BEFORE" ]; then CLEANUP="ng:siblings_changed"; return; fi
  CLEANUP=ok
}

main() {
  hhmm=${NOW_HHMM:-$(date -u +%H%M)}
  if [ "$(in_window "$hhmm")" = in ]; then RESULT="skipped/window"; finish; fi

  top=$("$RCLONE" lsf "$REMOTE" --dirs-only 2>/dev/null) || { fail precheck; finish; }
  if echo "$top" | grep -qx "$FOLDER/"; then fail folder_exists; finish; fi
  TOP_BEFORE=$(echo "$top" | sort)

  mkdir -p "$WORK/up" "$WORK/down" || { fail generate; finish; }
  for n in $(names); do
    head -c "$FILE_BYTES" /dev/urandom > "$WORK/up/$n" || { fail generate; finish; }
  done
  (cd "$WORK/up" && sha256sum $(names)) > "$WORK/sha256" || { fail generate; finish; }

  rc mkdir "$REMOTE/$FOLDER" --log-file "$WORK/mkdir.log" -vv || { fail mkdir; finish; }
  CREATED_ID=$(folder_id)
  [ -n "$CREATED_ID" ] || { fail mkdir; finish; }

  t0=$(now)
  # shellcheck disable=SC2086
  if rc copy "$WORK/up" "$REMOTE/$FOLDER" $COPY_FLAGS --log-file "$WORK/up.log"; then
    UP_S=$(secs "$t0" "$(now)"); UP_MIBPS=$(mibps "$UP_S" "$TOTAL")
  else
    fail upload
  fi
  rm -rf "$WORK/up"

  if [ "$RESULT" = ok ]; then
    want=$(for n in $(names); do echo "$n $FILE_BYTES"; done | sort)
    [ "$(remote_files)" = "$want" ] || fail remote_list
  fi

  if [ "$RESULT" = ok ]; then
    t0=$(now)
    # shellcheck disable=SC2086
    if rc copy "$REMOTE/$FOLDER" "$WORK/down" $COPY_FLAGS --log-file "$WORK/down.log"; then
      DOWN_S=$(secs "$t0" "$(now)"); DOWN_MIBPS=$(mibps "$DOWN_S" "$TOTAL")
      HASH_MATCH=$( (cd "$WORK/down" && sha256sum -c "$WORK/sha256" 2>/dev/null) | grep -c ': OK$')
      [ "$HASH_MATCH" = "$NFILES" ] || fail hash_mismatch
    else
      fail download
    fi
  fi

  cleanup_remote
  finish
}

main
