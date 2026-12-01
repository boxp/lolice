#!/bin/sh
# BOXP-869 spec §4-5-1 (cleanup-2): permanently delete the Drive items that the relay
# already moved to the trash, only under the test bucket. Google refuses to trash a
# folder that still has trashed children (403 appNotAuthorizedToChild) under drive.file,
# which blocked Longhorn's backup volume deletion in cleanup-1.
# Never purges, never empties the whole trash, never touches anything outside ROOT.
# Prints only counts (no file names, IDs or tokens) as the termination message.
set -u
ROOT=gd:boxp869-longhorn-test/boxp869
OUT="${RESULT_FILE:-/dev/termination-log}"
B=null A=null R=null

fail() {
  printf '{"result":"failed","step":"%s","trashed_before":%s,"trashed_after":%s,"rmdirs_ok":%s}\n' \
    "$1" "$B" "$A" "$R" | tee "$OUT"
  exit 1
}

# Number of trashed files under ROOT (recursive). Folders are traversed, not counted.
count_trashed() {
  list=$(rclone lsf -R --files-only --drive-trashed-only "$ROOT") || return 1
  printf '%s\n' "$list" | grep -c . || true
}

B=$(count_trashed) || { B=null; fail count_before; }
rclone delete --drive-trashed-only --drive-use-trash=false "$ROOT" || fail delete
# Empty (also trashed) folders, deepest first. Folders that still hold files are left
# for Longhorn; a failure here is recorded only.
if rclone rmdirs --leave-root --drive-trashed-only --drive-use-trash=false "$ROOT/backupstore/volumes"; then
  R=true
else
  R=false
fi
A=$(count_trashed) || { A=null; fail count_after; }
[ "$A" -eq 0 ] || fail trash_remaining
printf '{"result":"ok","trashed_before":%s,"trashed_after":%s,"rmdirs_ok":%s}\n' "$B" "$A" "$R" | tee "$OUT"
