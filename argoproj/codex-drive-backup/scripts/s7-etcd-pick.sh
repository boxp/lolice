#!/bin/sh
# BOXP-1173 spec §6-4f（Obsidian Projects/codex-drive-backup/spec.md）: etcd の復元コピーから更新時刻が最も新しい *.db を 1 個、
# 作業場所の latest.db へ写す（次のコンテナが etcdutl snapshot status で読む）。ファイル名は出さない。
set -u
ROOT="${SNAPSHOTS_ROOT:-/data}"
WORK="${WORK:-/work}"
log() { echo "ETCD-PICK $*"; }
list=$(find "$ROOT" -type f -name '*.db' -exec stat -c '%Y %n' {} + 2>/dev/null) || { log "code=list_failed"; exit 70; }
[ -n "$list" ] || { log "code=no_snapshot"; exit 71; }
newest=$(echo "$list" | sort -rn | head -n 1)
cp "${newest#* }" "$WORK/latest.db" 2>/dev/null || { log "code=copy_failed"; exit 72; }
size=$(stat -c %s "$WORK/latest.db")
# etcdutl snapshot status は途中で切れたファイルも通し得るので、snapshot save が末尾 32 バイトに付ける本体の sha256 も照合する。
[ $((size % 512)) -eq 32 ] || { log "code=no_hash bytes=$size"; exit 73; }
want=$(tail -c 32 "$WORK/latest.db" | od -An -v -tx1 | tr -d " \n")
got=$(head -c $((size - 32)) "$WORK/latest.db" | sha256sum | cut -d" " -f1)
[ "$want" = "$got" ] || { log "code=hash_mismatch bytes=$size"; exit 74; }
log "code=done candidates=$(echo "$list" | wc -l | tr -d " ") bytes=$size mtime=${newest%% *} hash=ok"
