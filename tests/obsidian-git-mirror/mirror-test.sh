#!/usr/bin/env bash
# BOXP-877: obsidian-git-mirror の例テスト。期待値は仕様
# (Obsidian vault Projects/BOXP-877/spec.md 3 章 E1-E14、7 章 E17-E22) から書いている。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
MIRROR="$ROOT/argoproj/codex-workspace/obsidian-git-mirror/obsidian-git-mirror.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

pass=0
fail=0
ok() { pass=$((pass + 1)); echo "ok   - $1"; }
ng() { fail=$((fail + 1)); echo "FAIL - $1"; }
check() { if eval "$2"; then ok "$1"; else ng "$1"; fi; }

export GIT_AUTHOR_NAME=tester GIT_AUTHOR_EMAIL=t@example.invalid
export GIT_COMMITTER_NAME=tester GIT_COMMITTER_EMAIL=t@example.invalid
export GIT_CONFIG_GLOBAL=/dev/null

# 他者（ooedo 役）の作業 clone で commit して push する。
other_commit() { # path content
  local c="$WORK/other"
  [ -d "$c" ] || git clone -q "$REMOTE" "$c"
  git -C "$c" pull -q --ff-only
  mkdir -p "$(dirname "$c/$1")"
  printf '%s' "$2" >"$c/$1"
  git -C "$c" add -A && git -C "$c" commit -qm "vault backup: other" && git -C "$c" push -q origin HEAD:main
}

setup() {
  rm -rf "$WORK"/*
  REMOTE="$WORK/remote.git"
  git init -q --bare -b main "$REMOTE"
  git -C "$REMOTE" config uploadpack.allowFilter true
  local seed="$WORK/seed"
  git init -q -b main "$seed"
  mkdir -p "$seed/.obsidian"
  echo old >"$seed/old.md"
  echo n0 >"$seed/n.md"
  echo '{}' >"$seed/.obsidian/x.json"
  git -C "$seed" add -A && git -C "$seed" commit -qm init && git -C "$seed" push -q "$REMOTE" main
  rm -rf "$seed"
  VAULT="$WORK/vault"
  mkdir -p "$VAULT"
  echo n0 >"$VAULT/n.md"
  SYNC_CONFIG="$WORK/ob-config.json"
  printf '%s' '{"ignoreFolders":["Projects/kohako-home/verify"],"encryptionSalt":"secret-salt"}' >"$SYNC_CONFIG"
  export OBSIDIAN_VAULT_PATH="$VAULT"
  export OBSIDIAN_GIT_MIRROR_REMOTE="file://$REMOTE"
  export OBSIDIAN_GIT_MIRROR_STATE_DIR="$WORK/state"
  export OBSIDIAN_GIT_MIRROR_SYNC_CONFIG="$SYNC_CONFIG"
  export OBSIDIAN_GIT_MIRROR_MODE=push
  export OBSIDIAN_GIT_MIRROR_MAX_BYTES=1000
  export OBSIDIAN_GIT_MIRROR_NOTIFY_CMD="$WORK/notify.sh"
  printf '#!/bin/sh\necho "$*" >>"%s"\n' "$WORK/notified" >"$WORK/notify.sh"
  chmod +x "$WORK/notify.sh"
}

run() { "$MIRROR" once >"$WORK/out.log" 2>&1 || true; [ -n "${DEBUG:-}" ] && cat "$WORK/out.log" >&2; return 0; }
main_sha() { git -C "$REMOTE" rev-parse main; }
main_has() { git -C "$REMOTE" cat-file -e "main:$1" 2>/dev/null; }
main_blob() { git -C "$REMOTE" show "main:$1"; }
status() { jq -r .result "$OBSIDIAN_GIT_MIRROR_STATE_DIR/status.json"; }
notified() { [ -f "$WORK/notified" ] && wc -l <"$WORK/notified" | tr -d ' ' || echo 0; }

# E1 / E2 / E9 / E10
setup
mkdir -p "$VAULT/img" "$VAULT/.obsidian" "$VAULT/Projects/kohako-home/verify" "$VAULT/.task-board-locks"
echo a >"$VAULT/a.md"
printf 'PNG' >"$VAULT/img/x.PNG"
echo '{}' >"$VAULT/.obsidian/app.json"
echo log >"$VAULT/run.log"
echo 'TOKEN=x' >"$VAULT/x.env"
echo v >"$VAULT/Projects/kohako-home/verify/a.md"
echo l >"$VAULT/.task-board-locks/l.md"
head -c 2000 /dev/zero >"$VAULT/big.mp4"
ln -s a.md "$VAULT/link.md"
run
check "E1 a.md と img/x.PNG が main に入る" 'main_has a.md && main_has img/x.PNG'
check "E1 .obsidian/.log/.env/隠しフォルダは入らない" '! main_has .obsidian/app.json && ! main_has run.log && ! main_has x.env && ! main_has .task-board-locks/l.md'
check "E1 symlink は入らない" '! main_has link.md'
check "E2 repo だけの old.md と .obsidian/x.json は残る" 'main_has old.md && main_has .obsidian/x.json'
check "E9 ignoreFolders 配下は入らない" '! main_has Projects/kohako-home/verify/a.md'
check "E10 上限超えは入らずパスが記録される" '! main_has big.mp4 && grep -q "big.mp4" "$WORK/out.log"'
check "E1 状態 pushed、B=main" '[ "$(status)" = pushed ] && [ "$(cat "$OBSIDIAN_GIT_MIRROR_STATE_DIR/base")" = "$(main_sha)" ]'
check "E1 commit メッセージと作者" 'git -C "$REMOTE" log -1 --format=%s%n%an main | grep -q "^vault backup: .* (headless)$" && git -C "$REMOTE" log -1 --format=%an main | grep -q "^obsidian-git-mirror (codex-workspace)$"'
check "E1 親は元の main（履歴を保つ）" '[ "$(git -C "$REMOTE" rev-list --count main)" = 2 ]'
check "ログに本文・秘密が出ない" '! grep -q -e "TOKEN=x" -e "secret-salt" "$WORK/out.log"'

# E4
before="$(main_sha)"
run
check "E4 変更なしなら commit しない" '[ "$(main_sha)" = "$before" ] && [ "$(status)" = idle ]'

# E3
export OBSIDIAN_GIT_MIRROR_MODE=dry-run
echo b >"$VAULT/b.md"
run
check "E3 dry-run は main を変えない" '[ "$(main_sha)" = "$before" ] && [ "$(status)" = dry-run ] && ! main_has b.md'
check "E3 dry-run は件数を記録" '[ "$(jq -r .changed "$OBSIDIAN_GIT_MIRROR_STATE_DIR/status.json")" -ge 1 ]'
export OBSIDIAN_GIT_MIRROR_MODE=push

# E7
other_commit .obsidian/y.json '{"a":1}'
run
check "E7 対象外だけの外部更新は競合にならず push" '[ "$(status)" = pushed ] && main_has b.md && main_has .obsidian/y.json'

# E6
other_commit n.md X
printf 'X' >"$VAULT/n.md"
echo c >"$VAULT/c.md"
run
check "E6 vault が外部更新に追いついていれば push" '[ "$(status)" = pushed ] && main_has c.md && [ "$(main_blob n.md)" = X ]'

# E5
other_commit n.md X2
printf 'Y' >"$VAULT/n.md"
echo d >"$VAULT/d.md"
before="$(main_sha)"
run
check "E5 内容が食い違えば push しない" '[ "$(main_sha)" = "$before" ] && [ "$(status)" = conflict ] && ! main_has d.md'
check "E5 停止の印と通知 1 回" '[ -f "$OBSIDIAN_GIT_MIRROR_STATE_DIR/conflict" ] && [ "$(notified)" = 1 ] && grep -q "n.md" "$OBSIDIAN_GIT_MIRROR_STATE_DIR/conflict"'
run
check "E5 印がある間は何もしない（通知も重ねない）" '[ "$(main_sha)" = "$before" ] && [ "$(status)" = stopped ] && [ "$(notified)" = 1 ]'

# E12
printf 'X2' >"$VAULT/n.md"
rm "$OBSIDIAN_GIT_MIRROR_STATE_DIR/conflict"
run
check "E12 印を消して vault が追いついていれば再開" '[ "$(status)" = pushed ] && main_has d.md && [ "$(main_blob n.md)" = X2 ]'

# T で消えたが vault にある → 競合
other_c="$WORK/other"
git -C "$other_c" pull -q --ff-only && git -C "$other_c" rm -q d.md && git -C "$other_c" commit -qm del && git -C "$other_c" push -q origin HEAD:main
before="$(main_sha)"
run
check "E5' 外部で消えたのに vault にあれば競合" '[ "$(status)" = conflict ] && [ "$(main_sha)" = "$before" ]'
rm -f "$OBSIDIAN_GIT_MIRROR_STATE_DIR/conflict"
rm "$VAULT/d.md"
run
check "E2' vault でも消えていれば競合にならない（削除は伝播しないが外部の削除は保つ）" '[ "$(status)" = idle ] && ! main_has d.md'

# E8
git -C "$other_c" fetch -q && git -C "$other_c" reset -q --hard HEAD~3 && git -C "$other_c" push -q -f origin HEAD:main
echo e >"$VAULT/e.md"
before="$(main_sha)"
run
check "E8 B が祖先でなければ競合・停止" '[ "$(status)" = conflict ] && [ "$(main_sha)" = "$before" ]'

# E11
setup
echo a >"$VAULT/a.md"
rm "$SYNC_CONFIG"
before="$(main_sha)"
run
check "E11 同期設定が読めなければ何もしない" '[ "$(status)" = error ] && [ "$(main_sha)" = "$before" ]'

# E13: 外部で追加・変更されたのに vault に無い → 競合・B を進めない
setup
run
other_commit m.md NEW
echo z >"$VAULT/z.md"
before="$(main_sha)"
run
check "E13 外部で追加されたのに vault に無ければ競合・停止" '[ "$(status)" = conflict ] && [ "$(main_sha)" = "$before" ] && grep -q "m.md" "$OBSIDIAN_GIT_MIRROR_STATE_DIR/conflict"'
printf OLD >"$VAULT/m.md"
rm -f "$OBSIDIAN_GIT_MIRROR_STATE_DIR/conflict"
run
check "E13 後で vault に古い内容が現れても外部の更新を上書きしない" '[ "$(status)" = conflict ] && [ "$(main_blob m.md)" = NEW ]'

# 再起動後の継続: 状態を消さずに再実行すると B から続ける
setup
echo a >"$VAULT/a.md"
run
first="$(main_sha)"
echo b >"$VAULT/b.md"
run
check "再実行は同じ状態から続ける（親は前回 commit）" '[ "$(git -C "$REMOTE" rev-parse main^)" = "$first" ] && [ "$(status)" = pushed ]'

# E14 blobless clone のまま、repo に既にあるパスの変更を push できる（欠けた旧 blob を要求しない）
setup
for i in $(seq 1 40); do echo "line $i of the note n"; done >"$VAULT/n.md"
run
check "E14 既存パスの変更を push できる" '[ "$(status)" = pushed ] && main_blob n.md | grep -q "line 40 of the note n"'
check "E14 repo は壊れない" 'git -C "$REMOTE" fsck --connectivity-only >/dev/null 2>&1'

# vault の中に .git を作らない
check "vault に .git を作らない" '[ ! -e "$VAULT/.git" ]'


# ---- BOXP-909: 中断からの自己回復と観測（spec 7 章 E17-E22）----
metric() { # name [result]
  local f="$OBSIDIAN_GIT_MIRROR_STATE_DIR/metrics.prom"
  if [ -n "${2:-}" ]; then awk -v k="$1{result=\"$2\"}" '$1==k{print $2}' "$f"; else awk -v k="$1" '$1==k{print $2}' "$f"; fi
}

# E17 前回の中断で残った lock を消してから進む
setup
run
mkdir -p "$OBSIDIAN_GIT_MIRROR_STATE_DIR/repo.git/refs/remotes/origin"
printf 'half-written' >"$OBSIDIAN_GIT_MIRROR_STATE_DIR/index.lock"
printf 'half-written' >"$OBSIDIAN_GIT_MIRROR_STATE_DIR/repo.git/refs/remotes/origin/main.lock"
echo r >"$VAULT/r.md"
run
check "E17 残った index.lock と refs の lock が消える" '[ ! -e "$OBSIDIAN_GIT_MIRROR_STATE_DIR/index.lock" ] && [ ! -e "$OBSIDIAN_GIT_MIRROR_STATE_DIR/repo.git/refs/remotes/origin/main.lock" ]'
check "E17 その周期で pushed、連続失敗 0" '[ "$(status)" = pushed ] && main_has r.md && [ "$(metric obsidian_git_mirror_consecutive_failures)" = 0 ]'

# E18 flock を他が持っている間は消さない・書かない
printf 'held' >"$OBSIDIAN_GIT_MIRROR_STATE_DIR/index.lock"
cp "$OBSIDIAN_GIT_MIRROR_STATE_DIR/status.json" "$WORK/status.before"
flock "$OBSIDIAN_GIT_MIRROR_STATE_DIR/lock" -c "\"$MIRROR\" once >\"$WORK/out.log\" 2>&1 || true"
check "E18 lock 保持中は index.lock を消さず状態も書かない" '[ -e "$OBSIDIAN_GIT_MIRROR_STATE_DIR/index.lock" ] && cmp -s "$WORK/status.before" "$OBSIDIAN_GIT_MIRROR_STATE_DIR/status.json"'
rm -f "$OBSIDIAN_GIT_MIRROR_STATE_DIR/index.lock"

# E19 変更なしは成功
run
check "E19 idle で連続失敗 0・last_result idle=1・pushed=0" '[ "$(status)" = idle ] && [ "$(metric obsidian_git_mirror_consecutive_failures)" = 0 ] && [ "$(metric obsidian_git_mirror_last_result idle)" = 1 ] && [ "$(metric obsidian_git_mirror_last_result pushed)" = 0 ]'
check "E19 成功時刻 = 周期の時刻（>0）" 's=$(metric obsidian_git_mirror_last_success_timestamp_seconds); c=$(metric obsidian_git_mirror_last_cycle_timestamp_seconds); [ "$s" -gt 0 ] && [ "$s" = "$c" ]'
check "metrics.prom にパス・本文が出ない" '[ -s "$OBSIDIAN_GIT_MIRROR_STATE_DIR/metrics.prom" ] && ! grep -q -e "r.md" -e "secret-salt" "$OBSIDIAN_GIT_MIRROR_STATE_DIR/metrics.prom"'

# E20 失敗の連続と回復
succ="$(metric obsidian_git_mirror_last_success_timestamp_seconds)"
mv "$SYNC_CONFIG" "$SYNC_CONFIG.off"
sleep 1
run; f1="$(metric obsidian_git_mirror_consecutive_failures)"
run; f2="$(metric obsidian_git_mirror_consecutive_failures)"
run; f3="$(metric obsidian_git_mirror_consecutive_failures)"
check "E20 失敗で 1,2,3 と増える" '[ "$f1$f2$f3" = 123 ] && [ "$(metric obsidian_git_mirror_last_result error)" = 1 ]'
check "E20 失敗中は成功時刻が進まない" '[ "$(metric obsidian_git_mirror_last_success_timestamp_seconds)" = "$succ" ]'
mv "$SYNC_CONFIG.off" "$SYNC_CONFIG"
run
check "E20 直った周期で 0 に戻り成功時刻が進む" '[ "$(metric obsidian_git_mirror_consecutive_failures)" = 0 ] && [ "$(metric obsidian_git_mirror_last_success_timestamp_seconds)" -gt "$succ" ]'

# E21 競合停止は失敗に数えず、成功時刻も進めない
mv "$SYNC_CONFIG" "$SYNC_CONFIG.off"; run; mv "$SYNC_CONFIG.off" "$SYNC_CONFIG"   # 失敗 1
succ="$(metric obsidian_git_mirror_last_success_timestamp_seconds)"
echo manual >"$OBSIDIAN_GIT_MIRROR_STATE_DIR/conflict"
sleep 1
run
check "E21 stopped は連続失敗を据え置き、成功時刻を進めない" '[ "$(status)" = stopped ] && [ "$(metric obsidian_git_mirror_consecutive_failures)" = 1 ] && [ "$(metric obsidian_git_mirror_last_success_timestamp_seconds)" = "$succ" ] && [ "$(metric obsidian_git_mirror_last_result stopped)" = 1 ]'
rm -f "$OBSIDIAN_GIT_MIRROR_STATE_DIR/conflict"

# E22 待機中の SIGTERM で直ちに終わる
OBSIDIAN_GIT_MIRROR_INTERVAL=300 "$MIRROR" loop >"$WORK/loop.log" 2>&1 &
lp=$!
for _ in $(seq 1 100); do grep -q "result=" "$WORK/loop.log" && break; sleep 0.1; done
sleep 0.3
kill -TERM "$lp"
rc=0
for _ in $(seq 1 50); do kill -0 "$lp" 2>/dev/null || break; sleep 0.1; done
if kill -0 "$lp" 2>/dev/null; then kill -KILL "$lp"; rc=killed; else wait "$lp" || rc=$?; fi
check "E22 待機中の SIGTERM で 5 秒以内に終了コード 0" '[ "$rc" = 0 ]'
echo "pass=$pass fail=$fail"
[ "$fail" -eq 0 ]
