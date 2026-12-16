#!/bin/sh
# BOXP-1173 spec §6-4f（Obsidian Projects/codex-drive-backup/spec.md）: ark の復元コピーの SavedArks に
# ファイルがあり、最新の更新時刻が世代の時刻以前であることを確かめる。読むだけ。ファイル名は出さない。
set -u
ROOT="${SAVES_ROOT:-/data}"
SNAP="${SNAPSHOT_EPOCH:?}"
log() { echo "ARK-SAVES $*"; }
[ -d "$ROOT" ] || { log "code=no_source"; exit 60; }
# 一覧できないディレクトリや stat の失敗があれば合格にしない（エラー文は名前を含むので捨てる）。
stats=$(find "$ROOT" -path '*/SavedArks/*' -type f -exec stat -c '%Y %s' {} + 2>/dev/null) || { log "code=list_failed"; exit 61; }
[ -n "$stats" ] || { log "code=no_saves"; exit 62; }
echo "$stats" | awk -v snap="$SNAP" '
  { n++; b += $2; if ($1 > m) m = $1 }
  END {
    code = (m > snap) ? "newer_than_snapshot" : "done"
    printf "ARK-SAVES code=%s files=%d bytes=%.0f newest=%d snapshot=%d age=%d\n", code, n, b, m, snap, snap - m
    exit (code == "done") ? 0 : 63
  }'
