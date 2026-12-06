#!/bin/sh
# BOXP-1078 案H（CD-06）: 本番 Drive バックアップの Drive 側（ns codex-drive-backup）。
# 仕様: Obsidian Projects/codex-drive-backup/spec.md §3-1〜§3-3。
#
# MODE=relay : 事前確認（空き 4 TB 以上・置き場 1.8 TB 以下）-> 準備待ち（$REPO_NAME/config が Drive に
#              出来るまで受付しない）-> rclone serve restic（追記専用・利用者別）。
#              RECHECK_SECS ごとに事前確認し、NG なら serve を止めて同じ exit で終わる（受付しない）。
#              利用者は RCLONE_USER / RCLONE_PASS（環境変数。引数にパスワードを出さない）。
# MODE=setup : 事前確認 -> 本人保管の鍵（RESTIC_PASSWORD）で開く／無ければ init
#              -> PVC 専用鍵（PVC_KEY）で開けなければ本人鍵で key add。backup・forget はしない。
#
# ログは 1 行 JSON（op / code と数値）だけ。鍵・トークン・client シークレット・パスワードは出さない。
set -u

MODE=${MODE:-relay}
REMOTE=${REMOTE:-gd}
FOLDER=${FOLDER:-boxp1078-codex-restic}
REPO_NAME=${REPO_NAME:-codex-workspace}
RCLONE=${RCLONE:-rclone}
MIN_FREE=${MIN_FREE:-4000000000000}
MAX_REPO=${MAX_REPO:-1800000000000}
BWLIMIT=${BWLIMIT:-6M}
CHUNK=${CHUNK:-32M}
ADDR=${ADDR:-:8080}
RECHECK_SECS=${RECHECK_SECS:-21600}
READY_POLL_SECS=${READY_POLL_SECS:-60}
WORK=${TMPDIR:-/tmp}

log() { # op code [extra-json-fields]
  printf '{"ts":"%s","mode":"%s","op":"%s","code":"%s"%s}\n' \
    "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$MODE" "$1" "$2" "${3:+,$3}"
}

# ---------------------------------------------------------------- 事前確認（§3-2）
# 成功で 0。失敗は 20 drive_free_low / 21 repo_over_cap / 22 preflight_failed を返す（ログ済み）。
preflight() {
  if ! about=$("$RCLONE" about "$REMOTE:" --json 2>/dev/null) \
     || ! printf '%s' "$about" | jq -e '.free | numbers' >/dev/null 2>&1; then
    log preflight preflight_failed '"step":"about"'; return 22
  fi
  free=$(printf '%s' "$about" | jq -r '.free')
  if ! printf '%s' "$about" | jq -e --argjson m "$MIN_FREE" '.free >= $m' >/dev/null; then
    log preflight drive_free_low "\"free\":$free"; return 20
  fi
  if ! dirs=$("$RCLONE" lsjson "$REMOTE:" --dirs-only 2>/dev/null); then
    log preflight preflight_failed '"step":"lsjson"'; return 22
  fi
  if printf '%s' "$dirs" | jq -e --arg f "$FOLDER" 'any(.[]; .Name == $f)' >/dev/null 2>&1; then
    if ! size=$("$RCLONE" size "$REMOTE:$FOLDER" --json 2>/dev/null) \
       || ! printf '%s' "$size" | jq -e '.bytes | numbers' >/dev/null 2>&1; then
      log preflight preflight_failed '"step":"size"'; return 22
    fi
    bytes=$(printf '%s' "$size" | jq -r '.bytes')
  else
    bytes=0
  fi
  if ! printf '%s' "$bytes" | jq -e --argjson m "$MAX_REPO" '. <= $m' >/dev/null; then
    log preflight repo_over_cap "\"repo_bytes\":$bytes"; return 21
  fi
  log preflight ok "\"free\":$free,\"repo_bytes\":$bytes"
  return 0
}

# ---------------------------------------------------------------- relay（§3-2）
if [ "$MODE" = relay ]; then
  if [ -z "${RCLONE_USER:-}" ] || [ -z "${RCLONE_PASS:-}" ]; then
    log start config_missing; exit 26
  fi
  preflight; rc=$?
  [ "$rc" -eq 0 ] || exit "$rc"
  # 準備待ち（§3-2）: 追記専用でも新規リポジトリの作成は通るので、準備 Job が本人鍵で init した
  # config（追記専用では上書きできない）が Drive に出来るまでポートを開けない。
  noted=0
  while :; do
    if files=$("$RCLONE" lsjson "$REMOTE:$FOLDER/$REPO_NAME" --files-only 2>/dev/null) \
       && printf '%s' "$files" | jq -e 'any(.[]; .Name == "config" and (.IsDir | not))' >/dev/null 2>&1; then
      log repo ready; break
    fi
    [ "$noted" -eq 1 ] || { log repo not_ready; noted=1; }
    sleep "$READY_POLL_SECS"
  done
  "$RCLONE" serve restic "$REMOTE:$FOLDER" --addr "$ADDR" --append-only --private-repos \
    --bwlimit "$BWLIMIT" --drive-chunk-size "$CHUNK" --log-level NOTICE &
  serve=$!
  trap 'kill "$serve" 2>/dev/null; wait "$serve" 2>/dev/null; exit 0' TERM INT
  log serve started
  elapsed=0
  while :; do
    sleep 1
    if ! kill -0 "$serve" 2>/dev/null; then
      wait "$serve"; src=$?
      log serve serve_exited "\"rc\":$src"; exit 32
    fi
    elapsed=$((elapsed + 1))
    if [ "$elapsed" -ge "$RECHECK_SECS" ]; then
      elapsed=0
      preflight; rc=$?
      if [ "$rc" -ne 0 ]; then
        kill "$serve" 2>/dev/null; wait "$serve" 2>/dev/null
        log serve stopped "\"rc\":$rc"; exit "$rc"
      fi
    fi
  done
fi

# ---------------------------------------------------------------- setup（§3-3）
if [ "$MODE" != setup ]; then
  log start unknown_mode; exit 2
fi
if [ -z "${RESTIC_PASSWORD:-}" ] || [ -z "${PVC_KEY:-}" ] || [ "$PVC_KEY" = "$RESTIC_PASSWORD" ]; then
  log start config_missing; exit 26
fi
preflight; rc=$?
[ "$rc" -eq 0 ] || exit "$rc"

REPO="rclone:$REMOTE:$FOLDER/$REPO_NAME"
RCLONE_ARGS="serve restic --stdio --bwlimit $BWLIMIT --drive-chunk-size $CHUNK"
restic_() { restic --no-cache -r "$REPO" -o "rclone.program=$RCLONE" -o "rclone.args=$RCLONE_ARGS" "$@"; }

# 本人保管の鍵で開く（restic: 10 = リポジトリ無し）
restic_ cat config >/dev/null 2>&1; orc=$?
case "$orc" in
  0) log repo exists ;;
  10)
    if ! restic_ init >/dev/null 2>&1; then log repo init_failed; exit 24; fi
    log repo initialized ;;
  *) log repo repo_unreadable "\"rc\":$orc"; exit 23 ;;
esac

# PVC 専用鍵で開けるか（restic: 12 = 鍵が合わない）
RESTIC_PASSWORD="$PVC_KEY" restic_ cat config >/dev/null 2>&1; prc=$?
case "$prc" in
  0) log key key_present; exit 0 ;;
  12) ;;
  *) log key repo_unreadable "\"rc\":$prc"; exit 23 ;;
esac
umask 077
kf="$WORK/pvc-key.$$"
printf '%s' "$PVC_KEY" > "$kf"
restic_ key add --new-password-file "$kf" --user "$REPO_NAME" --host pvc >/dev/null 2>&1; krc=$?
rm -f "$kf"
if [ "$krc" -ne 0 ]; then log key key_add_failed "\"rc\":$krc"; exit 25; fi
log key key_added
exit 0
