#!/bin/sh
# BOXP-1078 案H（CD-06）: codex-workspace 本番ホームを restic で暗号化し、ns codex-drive-backup の
# 追記専用中継（rest:）越しに本人の Google Drive へバックアップする読む側（S3 日次と並行の追加経路）。
# 仕様: Obsidian Projects/codex-drive-backup/spec.md §3-4・§3-6。
# この Pod が持つのは PVC 専用鍵（RESTIC_PASSWORD）と中継の利用者パスワード（RESTIC_REST_PASSWORD）だけ。
# Drive 認証・本人保管の鍵は持たず、rclone も使わない。init もしない（準備 Job が本人鍵で行う）。
#
# MODE=backup : 時間帯確認 -> PVC 専用鍵で開けるまで待つ -> backup（23:00 UTC 打ち切り）
#   PRESENCE_HOST があれば本体（Ready な codex-workspace）が DNS で見えるかを確かめ、
#   見えなければ RWO の本番 PVC を本体に譲って exit 32（開始前・リポジトリ待ち・送信直前・送信中。§3-6b）
# MODE=verify : 時間帯確認 -> restic check（2%）-> 照合サブツリーを emptyDir へ restore --verify -> 本番と sha256 照合
#
# ログは 1 行 JSON（op / code と件数・バイト数）だけ。鍵・パスワード・ファイル名は出さない。
set -u

MODE=${MODE:-backup}
DATA=${DATA:-/data}
WINDOW_START_H=${WINDOW_START_H:-5}
WINDOW_END_H=${WINDOW_END_H:-21}
DEADLINE_H=${DEADLINE_H:-23}
WAIT_TRIES=${WAIT_TRIES:-30}
WAIT_SECS=${WAIT_SECS:-60}
PRESENCE_HOST=${PRESENCE_HOST:-}
PRESENCE_SECS=${PRESENCE_SECS:-10}
PRESENCE_MISSES=${PRESENCE_MISSES:-3}
SUBTREE=${SUBTREE:-Documents/obsidian-headless/BOXP/Projects}
RESTORE_DIR=${RESTORE_DIR:-/restore}
WORK=${TMPDIR:-/tmp}
HOST_TAG=codex-workspace

log() { # op code [extra-json-fields]
  printf '{"ts":"%s","mode":"%s","op":"%s","code":"%s"%s}\n' \
    "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$MODE" "$1" "$2" "${3:+,$3}"
}

restic_() { restic "$@"; }

# 低優先度で動かす（ionice が無い・効かない環境では省く）
LOWPRIO="nice -n 19"
if command -v ionice >/dev/null 2>&1 && ionice -c3 true >/dev/null 2>&1; then
  LOWPRIO="$LOWPRIO ionice -c3"
fi

# ---------------------------------------------------------------- 時間帯（§3-4）
now=${NOW_EPOCH:-$(date -u +%s)}
hour=$(( (now % 86400) / 3600 ))
if [ "$hour" -lt "$WINDOW_START_H" ] || [ "$hour" -ge "$WINDOW_END_H" ]; then
  log start outside_window "\"hour\":$hour"
  exit 10
fi
remain=$(( now - now % 86400 + DEADLINE_H * 3600 - now ))
log start started "\"hour\":$hour,\"remain_s\":$remain"
if [ -z "${RESTIC_REPOSITORY:-}" ]; then
  log repo repo_unavailable '"reason":"no_repository"'; exit 23
fi

# ---------------------------------------------------------------- verify（§3-6）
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

# ---------------------------------------------------------------- 本体に譲る（§3-6b）
# RWO の本番 PVC を掴んだまま本体の作り直し（別ノード）を妨げないため、本体が DNS で見えなければ始めない。
# 始めた後もリポジトリ待ち・送信中を見張り、送信直前にもう一度確かめる。
present() { [ -z "$PRESENCE_HOST" ] || getent hosts "$PRESENCE_HOST" >/dev/null 2>&1; }
yielded="$WORK/yielded"
rm -f "$yielded"
wpid=''
# 見張り: 対象 pid が動いている間 PRESENCE_SECS ごとに引き、PRESENCE_MISSES 回続けて見えなければ
# 対象を TERM で止めて $yielded を作る。出力は捨てる（止めた後の sleep が標準出力を握ったまま残らないように）。
watch_start() {
  wpid=''
  [ -n "$PRESENCE_HOST" ] || return 0
  ( miss=0
    while kill -0 "$1" 2>/dev/null; do
      sleep "$PRESENCE_SECS"
      if present; then miss=0; else miss=$((miss + 1)); fi
      if [ "$miss" -ge "$PRESENCE_MISSES" ]; then
        : > "$yielded"; kill -TERM "$1" 2>/dev/null; break
      fi
    done ) >/dev/null 2>&1 &
  wpid=$!
}
watch_stop() {
  if [ -n "$wpid" ]; then kill "$wpid" 2>/dev/null; wait "$wpid" 2>/dev/null; fi
  wpid=''
}
if ! present; then
  log yield yielded '"reason":"not_present","phase":"start"'; exit 32
fi

# ---------------------------------------------------------------- リポジトリ待ち（§3-4）
# 準備 Job（本人鍵で init・PVC 専用鍵を追加）が済むまで待つ。自分では init しない。待つ間も本体を見張る。
( i=1
  while :; do
    if restic_ cat config >/dev/null 2>&1; then log repo ready "\"tries\":$i"; exit 0; fi
    if [ "$i" -ge "$WAIT_TRIES" ]; then log repo repo_unavailable "\"tries\":$i"; exit 23; fi
    i=$((i + 1))
    sleep "$WAIT_SECS" >/dev/null 2>&1
  done ) &
rpid=$!
watch_start "$rpid"
wait "$rpid"
rrc=$?
watch_stop
if [ -f "$yielded" ]; then
  rm -f "$yielded"; log yield yielded '"reason":"not_present","phase":"repo_wait"'; exit 32
fi
[ "$rrc" -eq 0 ] || exit 23
# 待ちの最後の見張りから間が空くため、送信を始める直前にもう一度確かめる。
if ! present; then
  log yield yielded '"reason":"not_present","phase":"before_backup"'; exit 32
fi

# ---------------------------------------------------------------- backup
out="$WORK/backup.jsonl"
t0=$(date -u +%s)
# shellcheck disable=SC2086
timeout "$remain" $LOWPRIO restic backup --json \
  --host "$HOST_TAG" --tag boxp1078 --one-file-system --exclude-caches \
  --exclude "$DATA/.cache" "$DATA" > "$out" 2>/dev/null &
bpid=$!
# 送信中も見張り、本体が PRESENCE_MISSES 回続けて見えなければ restic を止めて PVC を譲る。
watch_start "$bpid"
wait "$bpid"
rc=$?
watch_stop
elapsed=$(( $(date -u +%s) - t0 ))
errors=$(grep -c '"message_type":"error"' "$out" 2>/dev/null)
summary=$(grep '"message_type":"summary"' "$out" 2>/dev/null | tail -n 1 \
  | jq -c '{files_new, files_changed, files_unmodified, data_added, total_files_processed, total_bytes_processed}' 2>/dev/null \
  | sed 's/^{//; s/}$//')
fields="\"rc\":$rc,\"elapsed_s\":$elapsed,\"errors\":${errors:-0}${summary:+,$summary}"
rm -f "$out"

if [ -f "$yielded" ]; then
  rm -f "$yielded"; log backup yielded "$fields"; exit 32
fi
case "$rc" in
  0) log backup done "$fields"; exit 0 ;;
  3) log backup done "$fields"; log backup partial "\"errors\":${errors:-0}"; exit 0 ;;
esac
if [ "$elapsed" -ge "$remain" ]; then
  log backup deadline "$fields"; exit 30
fi
log backup backup_failed "$fields"; exit 31
