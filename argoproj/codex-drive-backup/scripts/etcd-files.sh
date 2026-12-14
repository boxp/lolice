#!/bin/sh
# BOXP-1173 spec §6-4d・§6-4d-2（Obsidian Projects/codex-drive-backup/spec.md）: etcd-snapshots の復元確認。
# §6-4e: 2026-12-13 の照合に使った。検査の資源は片付けたが、同じ照合をやり直すとき用にスクリプトとテストは残す。
# 通常ファイルごとに「相対パスの sha256・サイズ・中身の sha256」を出し、最後に件数と全行の digest を出す。
# 復元側（LIST_MODE=debugfs）はブロックデバイスをマウントせず debugfs（読取専用で開く）の ls -p と cat だけで読む。
# 本番側（LIST_MODE=dir）は読取専用で付けたディレクトリを find で読む。どちらも書かない。
# ファイル名は出さない（Pod ログは Loki の閲覧範囲に届く）。出すのは ETCD-FILE / ETCD-FILES の行だけ。
set -u
MODE="${LIST_MODE:-}"
SIDE="${LIST_SIDE:-$MODE}"
DEV="${LIST_DEV:-/dev/codex-drive-verify}"
ROOT="${LIST_ROOT:-/snapshots}"
TMPD="${LIST_TMP:-/tmp}"
W="$TMPD/etcd-files.$$"
log() { echo "ETCD-FILES $*"; }
cleanup() { rm -rf "$W"; }
trap cleanup EXIT

case "$MODE" in
  debugfs) [ -e "$DEV" ] || { log "code=no_source side=$SIDE"; exit 50; } ;;
  dir) [ -d "$ROOT" ] || { log "code=no_source side=$SIDE"; exit 50; } ;;
  *) log "code=no_source side=$SIDE"; exit 50 ;;
esac
mkdir -p "$W" || { log "code=no_source side=$SIDE"; exit 50; }
: > "$W/entries"   # 種別<TAB>相対パス<TAB>サイズ（f=通常ファイル d=ディレクトリ o=その他）

sha_of() { sha256sum | cut -d' ' -f1; }

# --- 一覧 ---------------------------------------------------------------------------------
if [ "$MODE" = debugfs ]; then
  # 幅優先。ディレクトリの相対パス（最上位は空）を 1 行ずつ足していく。
  echo "" > "$W/dirs"
  n=0
  while :; do
    n=$((n + 1))
    [ "$n" -le "$(wc -l < "$W/dirs")" ] || break
    d=$(sed -n "${n}p" "$W/dirs")
    debugfs -R "ls -p /$d" "$DEV" 2>/dev/null > "$W/ls"
    # 読めていれば必ず . の行がある。
    grep -q '^/[0-9]*/[0-9]*/[0-9]*/[0-9]*/\./' "$W/ls" || { log "code=list_failed side=$SIDE"; exit 51; }
    awk -F/ -v d="$d" -v dirs="$W/dirs" '
      NF < 7 { next }
      $6 == "." || $6 == ".." { next }
      d == "" && $6 == "lost+found" { next }
      {
        rel = (d == "" ? $6 : d "/" $6)
        t = substr($3, 1, 2)
        if (t == "04") { print "d\t" rel "\t0"; print rel >> dirs }
        else if (t == "10") print "f\t" rel "\t" $7
        else print "o\t" rel "\t0"
      }' "$W/ls" >> "$W/entries"
  done
else
  ( cd "$ROOT" && find . -mindepth 1 \( -path ./lost+found -prune \) -o -print ) > "$W/find" 2>/dev/null ||
    { log "code=list_failed side=$SIDE"; exit 51; }
  while IFS= read -r p; do
    rel=${p#./}
    if [ -L "$ROOT/$rel" ]; then printf 'o\t%s\t0\n' "$rel"
    elif [ -d "$ROOT/$rel" ]; then printf 'd\t%s\t0\n' "$rel"
    elif [ -f "$ROOT/$rel" ]; then printf 'f\t%s\t%s\n' "$rel" "$(wc -c < "$ROOT/$rel" | tr -d ' ')"
    else printf 'o\t%s\t0\n' "$rel"; fi
  done < "$W/find" >> "$W/entries" 2>/dev/null   # 開けないファイルのシェルのエラー（パス入り）は出さない
fi

# --- 名前の文字（debugfs の引数を安全に組めるものだけ。改行入りの名前は行が割れてここで止まる） ----
bad=$(awk -F'\t' 'NF != 3 || $2 !~ /^[A-Za-z0-9._+=:@,\/-]+$/ { c++ } END { print c + 0 }' "$W/entries")
if [ "$bad" -ne 0 ]; then log "code=unsafe_name side=$SIDE count=$bad"; exit 52; fi

# --- 中身 ---------------------------------------------------------------------------------
: > "$W/lines"
TAB=$(printf '\t')
while IFS="$TAB" read -r t rel size; do
  [ "$t" = f ] || continue
  p=$(printf %s "$rel" | sha_of)
  if [ "$MODE" = debugfs ]; then
    got=$(debugfs -R "cat /$rel" "$DEV" 2>/dev/null | wc -c | tr -d ' ')
    h=$(debugfs -R "cat /$rel" "$DEV" 2>/dev/null | sha_of)
  else
    got=$({ wc -c < "$ROOT/$rel"; } 2>/dev/null | tr -d ' ')
    h=$({ sha_of < "$ROOT/$rel"; } 2>/dev/null)
  fi
  if [ "${got:-x}" != "$size" ] || [ "${#h}" -ne 64 ]; then log "code=read_failed side=$SIDE p=$p"; exit 53; fi
  echo "ETCD-FILE p=$p size=$size sha256=$h" >> "$W/lines"
done < "$W/entries"

LC_ALL=C sort "$W/lines" > "$W/sorted"
cat "$W/sorted"
digest=$(sha_of < "$W/sorted")
awk -F'\t' -v side="$SIDE" -v digest="$digest" '
  $1 == "f" { f++; b += $3 } $1 == "d" { d++ } $1 == "o" { o++ }
  END { printf "ETCD-FILES code=done side=%s files=%d dirs=%d others=%d bytes=%.0f digest=%s\n", side, f, d, o, b, digest }' "$W/entries"
