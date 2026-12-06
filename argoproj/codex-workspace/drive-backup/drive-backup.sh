#!/bin/sh
# BOXP-1078: codex-workspace 本番ホームを restic + rclone で本人の Google Drive（drive.file）へ
# バックアップする（本番 S3 日次と並行の追加経路）。仕様: Obsidian Projects/codex-drive-backup/spec.md §3。
#
# MODE=backup : 時間帯確認 -> 容量確認（空き 4 TB 以上・本経路 1.8 TB 以下）-> init（無ければ）-> backup
# MODE=verify : 時間帯確認 -> restic check（2%）-> 照合サブツリーを emptyDir へ restore --verify -> 本番と sha256 照合
#
# ログは 1 行 JSON（op / code と件数・バイト数）だけ。鍵・トークン・client シークレット・ファイル名は出さない。
set -u

MODE=${MODE:-backup}
DATA=${DATA:-/data}
REMOTE=${REMOTE:-gd}
FOLDER=${FOLDER:-boxp1078-codex-restic}
RCLONE=${RCLONE:-rclone}
MIN_FREE=${MIN_FREE:-4000000000000}
MAX_REPO=${MAX_REPO:-1800000000000}
BWLIMIT=${BWLIMIT:-6M}
CHUNK=${CHUNK:-32M}
WINDOW_START_H=${WINDOW_START_H:-5}
WINDOW_END_H=${WINDOW_END_H:-21}
DEADLINE_H=${DEADLINE_H:-23}
SUBTREE=${SUBTREE:-Documents/obsidian-headless/BOXP/Projects}
RESTORE_DIR=${RESTORE_DIR:-/restore}
WORK=${TMPDIR:-/tmp}
HOST_TAG=codex-workspace

export RESTIC_REPOSITORY="rclone:$REMOTE:$FOLDER"
RESTIC_OPTS="-r $RESTIC_REPOSITORY -o rclone.program=$RCLONE"
RCLONE_ARGS="serve restic --stdio --bwlimit $BWLIMIT --drive-chunk-size $CHUNK"

log() { # op code [extra-json-fields]
  printf '{"ts":"%s","mode":"%s","op":"%s","code":"%s"%s}\n' \
    "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$MODE" "$1" "$2" "${3:+,$3}"
}

restic_() { restic $RESTIC_OPTS -o "rclone.args=$RCLONE_ARGS" "$@"; }

# 低優先度で動かす（ionice が無い・効かない環境では省く）
LOWPRIO="nice -n 19"
if command -v ionice >/dev/null 2>&1 && ionice -c3 true >/dev/null 2>&1; then
  LOWPRIO="$LOWPRIO ionice -c3"
fi

# ---------------------------------------------------------------- 時間帯（§3-2）
now=${NOW_EPOCH:-$(date -u +%s)}
hour=$(( (now % 86400) / 3600 ))
if [ "$hour" -lt "$WINDOW_START_H" ] || [ "$hour" -ge "$WINDOW_END_H" ]; then
  log start outside_window "\"hour\":$hour"
  exit 10
fi
remain=$(( now - now % 86400 + DEADLINE_H * 3600 - now ))
log start started "\"hour\":$hour,\"remain_s\":$remain"

# ---------------------------------------------------------------- verify（§3-5）
if [ "$MODE" = verify ]; then
  if ! restic_ check --read-data-subset=2% >/dev/null 2>&1; then
    log check verify_failed; exit 40
  fi
  log check ok
  rm -rf "$RESTORE_DIR/data"
  if ! restic_ restore latest --host "$HOST_TAG" --include "/data/$SUBTREE" \
        --target "$RESTORE_DIR" --verify >/dev/null 2>&1; then
    log restore verify_failed; exit 40
  fi
  base="$RESTORE_DIR/data/$SUBTREE"
  list="$WORK/restored.list"
  if [ -d "$base" ]; then (cd "$base" && find . -type f) > "$list"; else : > "$list"; fi
  restored=0; compared=0; matched=0; changed=0; mismatch=0
  while IFS= read -r rel; do
    restored=$((restored + 1))
    live="$DATA/$SUBTREE/${rel#./}"
    got="$base/${rel#./}"
    [ -f "$live" ] || { changed=$((changed + 1)); continue; }
    if [ "$(stat -c '%s %Y' "$live")" != "$(stat -c '%s %Y' "$got")" ]; then
      changed=$((changed + 1)); continue
    fi
    compared=$((compared + 1))
    a=$(sha256sum < "$live" | cut -d' ' -f1)
    b=$(sha256sum < "$got" | cut -d' ' -f1)
    if [ "$a" = "$b" ]; then matched=$((matched + 1)); else mismatch=$((mismatch + 1)); fi
  done < "$list"
  counts="\"restored\":$restored,\"compared\":$compared,\"matched\":$matched,\"changed\":$changed,\"mismatch\":$mismatch"
  if [ "$restored" -lt 1 ] || [ "$compared" -lt 1 ] || [ "$mismatch" -ne 0 ]; then
    log compare verify_failed "$counts"; exit 40
  fi
  log compare done "$counts"
  exit 0
fi

# ---------------------------------------------------------------- 容量（§3-2）
if ! about=$("$RCLONE" about "$REMOTE:" --json 2>/dev/null) \
   || ! printf '%s' "$about" | jq -e '.free | numbers' >/dev/null 2>&1; then
  log preflight preflight_failed '"step":"about"'; exit 22
fi
free=$(printf '%s' "$about" | jq -r '.free')
if ! printf '%s' "$about" | jq -e --argjson m "$MIN_FREE" '.free >= $m' >/dev/null; then
  log preflight drive_free_low "\"free\":$free"; exit 20
fi
if ! dirs=$("$RCLONE" lsjson "$REMOTE:" --dirs-only 2>/dev/null); then
  log preflight preflight_failed '"step":"lsjson"'; exit 22
fi
if printf '%s' "$dirs" | jq -e --arg f "$FOLDER" 'any(.[]; .Name == $f)' >/dev/null 2>&1; then
  exists=1
  if ! size=$("$RCLONE" size "$REMOTE:$FOLDER" --json 2>/dev/null) \
     || ! printf '%s' "$size" | jq -e '.bytes | numbers' >/dev/null 2>&1; then
    log preflight preflight_failed '"step":"size"'; exit 22
  fi
  bytes=$(printf '%s' "$size" | jq -r '.bytes')
else
  exists=0; bytes=0
fi
if ! printf '%s' "$bytes" | jq -e --argjson m "$MAX_REPO" '. <= $m' >/dev/null; then
  log preflight repo_over_cap "\"repo_bytes\":$bytes"; exit 21
fi
log preflight ok "\"free\":$free,\"repo_bytes\":$bytes,\"repo_exists\":$exists"

# ---------------------------------------------------------------- リポジトリ
if [ "$exists" = 1 ]; then
  if ! restic_ cat config >/dev/null 2>&1; then
    log repo repo_unreadable; exit 23
  fi
else
  if ! restic_ init >/dev/null 2>&1; then
    log repo init_failed; exit 24
  fi
  log repo initialized
fi

# ---------------------------------------------------------------- backup
out="$WORK/backup.jsonl"
t0=$(date -u +%s)
# shellcheck disable=SC2086
timeout "$remain" $LOWPRIO restic $RESTIC_OPTS -o "rclone.args=$RCLONE_ARGS" backup --json \
  --host "$HOST_TAG" --tag boxp1078 --one-file-system --exclude-caches \
  --exclude "$DATA/.cache" "$DATA" > "$out" 2>/dev/null
rc=$?
elapsed=$(( $(date -u +%s) - t0 ))
errors=$(grep -c '"message_type":"error"' "$out" 2>/dev/null)
summary=$(grep '"message_type":"summary"' "$out" 2>/dev/null | tail -n 1 \
  | jq -c '{files_new, files_changed, files_unmodified, data_added, total_files_processed, total_bytes_processed}' 2>/dev/null \
  | sed 's/^{//; s/}$//')
fields="\"rc\":$rc,\"elapsed_s\":$elapsed,\"errors\":${errors:-0}${summary:+,$summary}"
rm -f "$out"

case "$rc" in
  0) log backup done "$fields"; exit 0 ;;
  3) log backup done "$fields"; log backup partial "\"errors\":${errors:-0}"; exit 0 ;;
esac
if [ "$elapsed" -ge "$remain" ]; then
  log backup deadline "$fields"; exit 30
fi
log backup backup_failed "$fields"; exit 31
