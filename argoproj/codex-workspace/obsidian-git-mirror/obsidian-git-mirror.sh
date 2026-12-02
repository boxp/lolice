#!/usr/bin/env bash
# BOXP-877: Obsidian Headless の vault を非公開 repo boxp/obsidian-vault の main へ定常反映する。
# 仕様: Obsidian vault Projects/BOXP-877/spec.md（現行仕様）。テスト: tests/obsidian-git-mirror/mirror-test.sh
#
#   obsidian-git-mirror.sh once   1 周期だけ実行
#   obsidian-git-mirror.sh loop   OBSIDIAN_GIT_MIRROR_INTERVAL 秒ごとに once
#
# 既定は dry-run（commit/push しない）。OBSIDIAN_GIT_MIRROR_MODE=push のときだけ main へ書く。
# 削除は伝播しない。force push しない。ファイル本文・鍵はログに出さない。
# BOXP-909（spec 7 章）: flock 取得後に中断の残りの git lock を消す。SIGTERM は周期の終わりを待って終了。
# 周期ごとに $STATE/metrics.prom（数値と結果の種類だけ）を置き換え、ai-ops-metrics が配信する。
set -uo pipefail

VAULT="${OBSIDIAN_VAULT_PATH:?OBSIDIAN_VAULT_PATH is required}"
REMOTE="${OBSIDIAN_GIT_MIRROR_REMOTE:-git@github.com:boxp/obsidian-vault.git}"
STATE="${OBSIDIAN_GIT_MIRROR_STATE_DIR:-$HOME/.obsidian-git-mirror}"
MODE="${OBSIDIAN_GIT_MIRROR_MODE:-dry-run}"
SYNC_CONFIG="${OBSIDIAN_GIT_MIRROR_SYNC_CONFIG:-}"
EXTRA_EXCLUDE="${OBSIDIAN_GIT_MIRROR_EXCLUDE:-}"
MAX_BYTES="${OBSIDIAN_GIT_MIRROR_MAX_BYTES:-52428800}"
NOTIFY_CMD="${OBSIDIAN_GIT_MIRROR_NOTIFY_CMD:-}"
INTERVAL="${OBSIDIAN_GIT_MIRROR_INTERVAL:-900}"
# 現行 repo に入っていた種類だけ（BOXP-877 調査で確認）。
ALLOWED_EXT=" md png jpg jpeg webp gif mp4 jfif svg wav pdf base "

export GIT_DIR="$STATE/repo.git"
export GIT_INDEX_FILE="$STATE/index"
export GIT_LITERAL_PATHSPECS=1
export GIT_NO_LAZY_FETCH=1
export GIT_TERMINAL_PROMPT=0

log() { printf '%s obsidian-git-mirror: %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*"; }

# 結果の種類（metrics.prom の last_result に全部出す）
RESULTS="idle pushed dry-run error push-rejected conflict stopped"

# metrics.prom を置き換える（spec 7 章 規則 12）。$1=result, $2=epoch 秒
write_metrics() {
  local result="$1" now="$2" failures=0 success=0 r v
  [ -s "$STATE/failures" ] && failures="$(cat "$STATE/failures")"
  [ -s "$STATE/last_success" ] && success="$(cat "$STATE/last_success")"
  [[ "$failures" =~ ^[0-9]+$ ]] || failures=0
  [[ "$success" =~ ^[0-9]+$ ]] || success=0
  case "$result" in
    idle|pushed|dry-run) failures=0; success="$now" ;;
    error|push-rejected) failures=$((failures + 1)) ;;
  esac
  echo "$failures" >"$STATE/failures"
  echo "$success" >"$STATE/last_success"
  {
    echo '# HELP obsidian_git_mirror_last_cycle_timestamp_seconds Unix time the last mirror cycle wrote its result.'
    echo '# TYPE obsidian_git_mirror_last_cycle_timestamp_seconds gauge'
    echo "obsidian_git_mirror_last_cycle_timestamp_seconds $now"
    echo '# HELP obsidian_git_mirror_last_success_timestamp_seconds Unix time of the last successful cycle (idle, pushed or dry-run); 0 if never.'
    echo '# TYPE obsidian_git_mirror_last_success_timestamp_seconds gauge'
    echo "obsidian_git_mirror_last_success_timestamp_seconds $success"
    echo '# HELP obsidian_git_mirror_consecutive_failures Consecutive failed cycles (error or push-rejected); reset by a success.'
    echo '# TYPE obsidian_git_mirror_consecutive_failures gauge'
    echo "obsidian_git_mirror_consecutive_failures $failures"
    echo '# HELP obsidian_git_mirror_last_result 1 for the result of the last cycle, 0 for the others.'
    echo '# TYPE obsidian_git_mirror_last_result gauge'
    for r in $RESULTS; do
      v=0; [ "$r" = "$result" ] && v=1
      echo "obsidian_git_mirror_last_result{result=\"$r\"} $v"
    done
  } >"$STATE/metrics.prom.tmp" && mv "$STATE/metrics.prom.tmp" "$STATE/metrics.prom"
}

# status.json に結果を書く。$1=result, 残りは key=value（数値または文字列）
write_status() {
  local result="$1"; shift
  local now; now="$(date -u +%s)"
  local args=(--arg result "$result" --arg mode "$MODE" --arg at "$(date -u -d "@$now" +%Y-%m-%dT%H:%M:%SZ)")
  local filter='{result:$result, mode:$mode, at:$at}'
  local kv k v
  for kv in "$@"; do
    k="${kv%%=*}"; v="${kv#*=}"
    if [[ "$v" =~ ^[0-9]+$ ]]; then args+=(--argjson "$k" "$v"); else args+=(--arg "$k" "$v"); fi
    filter="$filter + {$k:\$$k}"
  done
  jq -n "${args[@]}" "$filter" >"$STATE/status.json.tmp" && mv "$STATE/status.json.tmp" "$STATE/status.json"
  write_metrics "$result" "$now" || log "metrics write failed"
  log "result=$result mode=$MODE $*"
}

IGNORE=()
load_ignore() {
  IGNORE=()
  if [ -n "$SYNC_CONFIG" ]; then
    [ -r "$SYNC_CONFIG" ] || return 1
    jq -e 'type == "object"' "$SYNC_CONFIG" >/dev/null 2>&1 || return 1
    while IFS= read -r f; do [ -n "$f" ] && IGNORE+=("${f%/}"); done < <(jq -r '(.ignoreFolders // []) | map(select(type == "string")) | .[]' "$SYNC_CONFIG")
  fi
  local IFS=':'
  for f in $EXTRA_EXCLUDE; do [ -n "$f" ] && IGNORE+=("${f%/}"); done
  return 0
}

# パス規則（存在・大きさ以外）: 隠し要素なし、除外フォルダ外、許可拡張子
path_ok() {
  local p="$1" f base ext
  case "/$p" in */.*) return 1 ;; esac
  for f in "${IGNORE[@]}"; do
    [ "$p" = "$f" ] && return 1
    case "$p" in "$f"/*) return 1 ;; esac
  done
  base="${p##*/}"
  case "$base" in *.*) ;; *) return 1 ;; esac
  ext="${base##*.}"; ext="${ext,,}"
  case "$ALLOWED_EXT" in *" $ext "*) return 0 ;; esac
  return 1
}

# vault 上で対象になる実ファイルか（通常ファイル・symlink でない・上限以下）
file_ok() {
  local abs="$VAULT/$1"
  [ -f "$abs" ] && [ ! -L "$abs" ] || return 1
  [ "$(stat -c %s "$abs")" -le "$MAX_BYTES" ]
}

notify() {
  [ -n "$NOTIFY_CMD" ] || return 0
  "$NOTIFY_CMD" "$1" >/dev/null 2>&1 || log "notify failed"
}

conflict_stop() { # $1=reason, $2=paths file
  {
    echo "reason: $1"
    echo "base: $B"
    echo "origin_main: $T"
    [ -s "$2" ] && cat "$2"
  } >"$STATE/conflict"
  local n=0
  [ -s "$2" ] && n="$(wc -l <"$2" | tr -d ' ')"
  write_status conflict reason="$1" paths="$n" base="$B" origin_main="$T"
  [ -s "$2" ] && sed 's/^/  conflict: /' "$2"
  notify "obsidian-git-mirror stopped: $1 ($n paths) base=$B origin_main=$T; see $STATE/conflict"
}

once() {
  mkdir -p "$STATE"
  exec 9>"$STATE/lock"
  if ! flock -n 9; then log "another run holds the lock"; return 0; fi
  # flock を取れた = この状態の git を動かしているプロセスは他に無い。残っている lock は
  # 前の周期が途中で殺された残り（BOXP-909）なので消す。vault・origin には触れない。
  local stale
  stale="$( { [ -f "$GIT_INDEX_FILE.lock" ] && rm -f "$GIT_INDEX_FILE.lock" && echo x
             [ -d "$GIT_DIR" ] && find "$GIT_DIR" -type f -name '*.lock' -print -delete; } 2>/dev/null | wc -l | tr -d ' ')"
  [ "$stale" -gt 0 ] && log "removed stale git lock files: $stale"

  if [ -f "$STATE/conflict" ]; then
    write_status stopped reason="conflict marker present"
    return 0
  fi
  if ! load_ignore; then
    write_status error reason="sync config unreadable"
    return 1
  fi
  if [ ! -d "$GIT_DIR" ]; then
    git clone -q --bare --filter=blob:none "$REMOTE" "$GIT_DIR" || { write_status error reason="clone failed"; rm -rf "$GIT_DIR"; return 1; }
  fi
  # 自動 gc を裏に回すと lock の fd を持ったまま残るので、前面で走らせる。
  git config gc.autoDetach false
  git config maintenance.autoDetach false
  git fetch -q origin "+refs/heads/main:refs/remotes/origin/main" || { write_status error reason="fetch failed"; return 1; }
  T="$(git rev-parse refs/remotes/origin/main)"
  if [ -s "$STATE/base" ]; then B="$(cat "$STATE/base")"; else B="$T"; echo "$T" >"$STATE/base"; fi

  local tmp="$STATE/tmp"; rm -rf "$tmp"; mkdir -p "$tmp"
  if [ "$T" != "$B" ]; then
    if ! git merge-base --is-ancestor "$B" "$T" 2>/dev/null; then
      : >"$tmp/conflicts"
      conflict_stop "base is not an ancestor of origin/main" "$tmp/conflicts"
      return 0
    fi
    : >"$tmp/conflicts"
    local p th vh
    while IFS= read -r -d '' p; do
      path_ok "$p" || continue
      th="$(git rev-parse -q --verify "$T:$p" 2>/dev/null || true)"
      if file_ok "$p"; then vh="$(git hash-object --no-filters "$VAULT/$p")"; else vh=""; fi
      [ "$vh" = "$th" ] && continue        # vault が外部更新に追いついている（双方に無い＝外部の削除を vault も反映済み）
      # ここに来るのは: 内容が違う / T で消えたのに vault にある / T で追加・変更されたのに vault に無い。
      # 最後の場合も B を進めると、後で vault に古い内容が戻ったとき外部の更新を上書きするので止める。
      printf '%s\n' "$p" >>"$tmp/conflicts"
    done < <(git diff -z --name-only --no-renames "$B" "$T")
    if [ -s "$tmp/conflicts" ]; then
      conflict_stop "origin/main changed by another writer and differs from vault" "$tmp/conflicts"
      return 0
    fi
    B="$T"; echo "$T" >"$STATE/base"
  fi

  # 対象ファイルの一覧（隠しフォルダは find で刈る）
  : >"$tmp/list"
  local skipped=0 size rel
  while IFS=$'\t' read -r -d '' size rel; do
    path_ok "$rel" || continue
    if [ "$size" -gt "$MAX_BYTES" ]; then
      log "skip oversize: $rel"; skipped=$((skipped + 1)); continue
    fi
    printf '%s\0' "$rel" >>"$tmp/list"
  done < <(find "$VAULT" -mindepth 1 -name '.*' -prune -o -type f -printf '%s\t%P\0')

  if [ -f "$GIT_INDEX_FILE" ]; then git --work-tree="$VAULT" read-tree --reset "$T" || git read-tree "$T"; else git read-tree "$T"; fi || {
    write_status error reason="read-tree failed"; return 1; }
  if [ -s "$tmp/list" ]; then
    git --work-tree="$VAULT" add --pathspec-from-file="$tmp/list" --pathspec-file-nul || {
      write_status error reason="add failed"; return 1; }
  fi
  local tree changed
  tree="$(git write-tree --missing-ok)" || { write_status error reason="write-tree failed"; return 1; }
  if [ "$tree" = "$(git rev-parse "$T^{tree}")" ]; then
    write_status idle base="$B" skipped_oversize="$skipped"
    return 0
  fi
  changed="$(git diff-index --cached --name-only "$T" | wc -l | tr -d ' ')"
  if [ "$MODE" != push ]; then
    write_status dry-run changed="$changed" base="$B" skipped_oversize="$skipped"
    return 0
  fi
  local msg C
  msg="vault backup: $(TZ=Asia/Tokyo date '+%Y-%m-%d %H:%M:%S') (headless)"
  C="$(GIT_AUTHOR_NAME='obsidian-git-mirror (codex-workspace)' GIT_AUTHOR_EMAIL='obsidian-git-mirror@codex-workspace.invalid' \
       GIT_COMMITTER_NAME='obsidian-git-mirror (codex-workspace)' GIT_COMMITTER_EMAIL='obsidian-git-mirror@codex-workspace.invalid' \
       git commit-tree "$tree" -p "$T" -m "$msg")" || { write_status error reason="commit failed"; return 1; }
  # blobless clone なので thin pack にしない（remote 側の旧 blob を差分の基底に使おうとして、
  # 手元に無い blob を要求し push が失敗する）。新しい blob と tree だけを送る。
  if git push -q --no-thin origin "$C:refs/heads/main"; then
    git update-ref refs/remotes/origin/main "$C"
    echo "$C" >"$STATE/base"
    write_status pushed commit="$C" changed="$changed" skipped_oversize="$skipped"
  else
    write_status push-rejected changed="$changed" base="$B"
  fi
  rm -rf "$tmp"
  return 0
}

case "${1:-once}" in
  once) once ;;
  loop)
    # SIGTERM/SIGINT: 周期の途中なら終わるまで待ち、待機中なら直ちに終わる（spec 7 章 規則 11）。
    stop=0; sp=""
    trap 'stop=1; [ -n "$sp" ] && kill "$sp" 2>/dev/null' TERM INT
    while [ "$stop" = 0 ]; do
      ( trap - TERM INT; once ) &
      cp=$!
      while :; do
        wait "$cp"; rc=$?
        kill -0 "$cp" 2>/dev/null || break
      done
      [ "$rc" = 0 ] || log "cycle failed"
      [ "$stop" = 0 ] || break
      sleep "$INTERVAL" &
      sp=$!
      wait "$sp" 2>/dev/null
      sp=""
    done
    log "stopping on signal"
    exit 0
    ;;
  *) echo "usage: $0 once|loop" >&2; exit 2 ;;
esac
