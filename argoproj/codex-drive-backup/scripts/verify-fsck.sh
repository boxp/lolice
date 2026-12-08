#!/bin/sh
# BOXP-1078 spec §5-6c / §5-6c-2（Obsidian Projects/codex-drive-backup/spec.md）段階3b の読取検査。
# Drive の世代から復元した別名 volume（codex-drive-verify-1）のファイルシステムを確かめる。
# 書くのはジャーナルの再生だけ（復元コピーにだけ書く）。不整合は直さずに報告する。
# e2fsck の診断は本番のファイルパスを含み得るため、出力はログに出さず、固定の状態行と集計値、
# problem_log の問題コード別件数（番号・名前なし）と固定文字列での分類だけを出す
# （Pod ログは Loki/Grafana の閲覧範囲に届く。lolice#1797 codex review P0）。
set -u
DEV="${FSCK_DEV:-/dev/codex-drive-verify}"
TMPD="${FSCK_TMP:-/tmp}"
PL="$TMPD/fsck-problems.xml"
OUT="$TMPD/fsck-out.txt"
log() { echo "FSCK $*"; }
cleanup() { rm -f "$PL" "$OUT"; }
trap cleanup EXIT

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
rm -f "$PL" "$OUT"
e2fsck -fn -E "problem_log=$PL" "$DEV" >"$OUT" 2>&1
rc=$?
if [ "$rc" -ne 0 ]; then
  log "code=fsck_errors rc=$rc"
  passes=""; problems=0
  if [ -r "$PL" ]; then
    passes=$(grep -o '<header code="0x0[0-9a-f]0000"' "$PL" | sed 's/.*0x0\([0-9a-f]\)0000"/\1/' | sort -u | paste -sd, -)
    problems=$(grep -c '<problem code="0x[0-9a-f]*"' "$PL")
  fi
  log "diag passes=$passes problems=$problems"
  if [ -r "$PL" ]; then
    grep -o '<problem code="0x[0-9a-f]*"' "$PL" | sed 's/.*code="\(0x[0-9a-f]*\)"/\1/' | sort | uniq -c | head -n 50 |
      while read -r n c; do log "diag code=$c count=$n"; done
  fi
  kinds=""
  add() { if grep -qiE "$2" "$OUT" 2>/dev/null; then kinds="${kinds:+$kinds,}$1"; fi; }
  add aborted 'aborted'
  add nomem "Cannot allocate memory|Memory allocation failed|Can't allocate"
  add io 'Input/output error|short read|Error reading block'
  add unsupported 'unsupported feature|Get a newer version'
  add readonly_skip_journal 'skipping journal recovery'
  add orphan 'orphan'
  log "diag kinds=${kinds:-none}"
  exit 42
fi

dumpe2fs -h "$DEV" 2>/dev/null | awk -F: '
  { gsub(/^[ \t]+/, "", $2) }
  $1 == "Inode count" { ic = $2 } $1 == "Free inodes" { fi = $2 }
  $1 == "Block count" { bc = $2 } $1 == "Free blocks" { fb = $2 }
  $1 == "Block size" { bs = $2 } $1 == "Filesystem state" { st = $2 }
  END { printf "FSCK code=done used_inodes=%d used_bytes=%.0f state=%s\n", ic - fi, (bc - fb) * bs, st }'
