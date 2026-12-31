#!/bin/sh
# BOXP-1539（Obsidian Projects/codex-drive-backup/spec.md §7-7c）手順 4: 隔離復元した codex-workspace-home の中身を調べる。
# 台帳との照合 → SQLite → Git → 票 の順。通らない物があっても最後まで動かし、最後の 1 行でまとめる。
# SQLite は開くと書き込むことがあるので、台帳との照合を必ず先にする。
# ログに出すのは「HOME-」で始まる行だけ（数・決まった語・場所の sha256）。
set -u
: "${HOME_ROOT:?}" "${LEDGER:?}" "${LEDGER_SHA256:?}"
WORK="${WORK:-/work}" SCRIPTS="${SCRIPTS:-/scripts}"
ng=""
step() { echo "HOME-CHECK step=$1 at=$(date -u +%FT%TZ)"; }
fail() { ng="${ng:+$ng,}$1"; }

step scan
# 戻した側は動かない木なので HOT_SEC=0。読めない物が 1 つでもあれば 0 以外で終わる。
{
  gcc -O2 -pthread -o "$WORK/home-manifest" "$SCRIPTS/home-manifest.c" /usr/lib/x86_64-linux-gnu/libcrypto.so.3 &&
    HOT_SEC=0 "$WORK/home-manifest" "$HOME_ROOT" "$WORK/restored.man" - \
      "${THREADS:-16}" "${RATE_MB:-55}" "${RATE_IOPS:-3000}"
  echo "$?" > "$WORK/scan.rc"
} 2>/dev/null | sed -u 's/^/HOME-SCAN /'
[ "$(cat "$WORK/scan.rc")" = 0 ] || fail scan

step ledger
bb "$SCRIPTS/home-compare.clj" "$LEDGER" "$WORK/restored.man" "$LEDGER_SHA256" 2>/dev/null || fail ledger

step sqlite
python3 -I "$SCRIPTS/home-sqlite.py" "$HOME_ROOT" "$WORK/restored.man" "$LEDGER" 2>/dev/null || fail sqlite

step git
bb "$SCRIPTS/home-use.clj" repos "$HOME_ROOT" 2>/dev/null || fail git

step tickets
bb "$SCRIPTS/home-use.clj" tickets "$HOME_ROOT" 2>/dev/null || fail tickets

if [ -z "$ng" ]; then
  echo "HOME-CHECK code=done ng="
else
  echo "HOME-CHECK code=ng ng=$ng"
  exit 1
fi
