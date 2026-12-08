#!/bin/sh
# BOXP-1078 spec §5-6c（Obsidian Projects/codex-drive-backup/spec.md）段階3b の読取検査。
# Drive の世代から復元した別名 volume（codex-drive-verify-1）のファイルシステムを確かめる。
# 書くのはジャーナルの再生だけ（復元コピーにだけ書く）。不整合は直さずに報告する。
# e2fsck の診断は本番のファイルパスを含み得るため、出力は捨てて固定の状態行と集計値だけをログに出す
# （Pod ログは Loki/Grafana の閲覧範囲に届く。lolice#1797 codex review P0）。
set -u
DEV="${FSCK_DEV:-/dev/codex-drive-verify}"
log() { echo "FSCK $*"; }

if [ ! -e "$DEV" ]; then
  log "code=no_device dev=$DEV"; exit 40
fi

log "step=journal_replay"
e2fsck -E journal_only -p "$DEV" >/dev/null 2>&1
rc=$?
if [ "$rc" -ne 0 ] && [ "$rc" -ne 1 ]; then
  log "code=journal_failed rc=$rc"; exit 41
fi

log "step=check journal_rc=$rc"
e2fsck -fn "$DEV" >/dev/null 2>&1
rc=$?
if [ "$rc" -ne 0 ]; then
  log "code=fsck_errors rc=$rc"; exit 42
fi

dumpe2fs -h "$DEV" 2>/dev/null | awk -F: '
  { gsub(/^[ \t]+/, "", $2) }
  $1 == "Inode count" { ic = $2 } $1 == "Free inodes" { fi = $2 }
  $1 == "Block count" { bc = $2 } $1 == "Free blocks" { fb = $2 }
  $1 == "Block size" { bs = $2 } $1 == "Filesystem state" { st = $2 }
  END { printf "FSCK code=done used_inodes=%d used_bytes=%.0f state=%s\n", ic - fi, (bc - fb) * bs, st }'
