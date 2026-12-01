#!/bin/bash
# BOXP-880: Forgejo 試用環境の実測（ダミーの private repo だけを使う）。
# 1 回目: private repo 作成 → clone → commit → branch push → PR 作成。
# 2 回目以降（再起動後）: 同じ repo・commit・PR が残っていることを確かめる。
# 結果は最後の 1 行 `SMOKE_RESULT ...` に出し、Pod の終了メッセージ（/dev/termination-log）にも書く。
# SMOKE_EXPECT_PHASE / SMOKE_EXPECT_CREATED_BY を渡すと、それと違えば失敗にする（再起動後の残存確認用）。
set -euo pipefail

BASE="${FORGEJO_URL:-http://forgejo.forgejo-trial.svc.cluster.local:3000}"
OWNER=boxp
REPO=trial-dummy
BRANCH=trial-pr
PR_TITLE="BOXP-880 trial PR"
RUN_LABEL="${SMOKE_RUN_LABEL:-manual}"
AUTH_HEADER="Authorization: Basic $(printf '%s:%s' "$OWNER" "$ADMIN_PASSWORD" | base64 | tr -d '\n')"
export TMPDIR=/tmp
WORK="$(mktemp -d /tmp/smoke.XXXXXX)"
export GIT_TERMINAL_PROMPT=0
export GIT_CONFIG_NOSYSTEM=1
export HOME="$WORK/home"
mkdir -p "$HOME"
git config --global user.name "boxp (BOXP-880 smoke)"
git config --global user.email "boxp@forgejo-trial.b0xp.io"
git config --global init.defaultBranch main
git config --global "http.$BASE/.extraHeader" "$AUTH_HEADER"

log() { echo "[smoke] $*"; }
result() { echo "$1"; printf '%s\n' "$1" > /dev/termination-log 2>/dev/null || true; }
fail() { echo "[smoke] FAIL: $*"; result "SMOKE_RESULT fail run=$RUN_LABEL reason=\"$*\""; exit 1; }
api() { curl -sS -H "$AUTH_HEADER" -H 'Content-Type: application/json' "$@"; }
status_of() { curl -sS -o /dev/null -w '%{http_code}' "$@"; }

for _ in $(seq 1 60); do
  if curl -sf "$BASE/api/healthz" >/dev/null; then break; fi
  sleep 5
done
version="$(curl -sf -H "$AUTH_HEADER" "$BASE/api/v1/version")" || fail "forgejo not reachable"
log "version: $version"

# 本人以外（未ログイン）からは見えないこと。
anon_repo="$(status_of "$BASE/api/v1/repos/$OWNER/$REPO")"
anon_explore="$(status_of "$BASE/explore/repos")"
anon_signup="$(curl -sS "$BASE/user/sign_up" | grep -c 'Registration is disabled' || true)"
log "anonymous: repo api=$anon_repo explore=$anon_explore signup_disabled_marker=$anon_signup"
case "$anon_repo" in 401|403|404) ;; *) fail "anonymous repo api returned $anon_repo";; esac
case "$anon_explore" in 302|303|401|403) ;; *) fail "anonymous explore returned $anon_explore";; esac

phase=verify
repo_status="$(status_of -H "$AUTH_HEADER" "$BASE/api/v1/repos/$OWNER/$REPO")"
if [ "$repo_status" = 404 ]; then
  phase=create
  log "creating private repo $OWNER/$REPO"
  api -f -X POST "$BASE/api/v1/user/repos" \
    -d "{\"name\":\"$REPO\",\"private\":true,\"auto_init\":true,\"default_branch\":\"main\",\"description\":\"BOXP-880 dummy repo (trial data only)\"}" >/dev/null \
    || fail "create repo"
  git clone -q "$BASE/$OWNER/$REPO.git" "$WORK/clone1" || fail "clone after create"
  cd "$WORK/clone1"
  git checkout -q -b "$BRANCH"
  printf 'BOXP-880 trial marker\ncreated-by-run: %s\n' "$RUN_LABEL" > trial.txt
  git add trial.txt
  git commit -q -m "BOXP-880: dummy commit for trial"
  git push -q origin "$BRANCH" || fail "push branch"
  api -f -X POST "$BASE/api/v1/repos/$OWNER/$REPO/pulls" \
    -d "{\"head\":\"$BRANCH\",\"base\":\"main\",\"title\":\"$PR_TITLE\",\"body\":\"BOXP-880 smoke test PR (dummy)\"}" >/dev/null \
    || fail "create PR"
  cd /
elif [ "$repo_status" != 200 ]; then
  fail "repo lookup returned $repo_status"
fi

# どちらの回でも: 残っているものを確かめる。
repo_json="$(api -f "$BASE/api/v1/repos/$OWNER/$REPO")" || fail "get repo"
echo "$repo_json" | grep -q '"private":true' || fail "repo is not private"
pulls="$(api -f "$BASE/api/v1/repos/$OWNER/$REPO/pulls?state=open")" || fail "list pulls"
echo "$pulls" | grep -q "\"title\":\"$PR_TITLE\"" || fail "PR not found"
pr_number="$(echo "$pulls" | grep -o '"number":[0-9]*' | head -n1 | cut -d: -f2)"
git clone -q "$BASE/$OWNER/$REPO.git" "$WORK/clone2" || fail "clone for verify"
cd "$WORK/clone2"
git fetch -q origin "$BRANCH" || fail "fetch branch"
marker="$(git show "origin/$BRANCH:trial.txt" | sed -n 's/^created-by-run: //p')"
[ -n "$marker" ] || fail "marker file missing"
head_sha="$(git rev-parse "origin/$BRANCH")"
log "repo private, PR #$pr_number open, branch $BRANCH head $head_sha created-by-run=$marker"
if [ -n "${SMOKE_EXPECT_PHASE:-}" ] && [ "$phase" != "$SMOKE_EXPECT_PHASE" ]; then
  fail "phase $phase, expected $SMOKE_EXPECT_PHASE"
fi
if [ -n "${SMOKE_EXPECT_CREATED_BY:-}" ] && [ "$marker" != "$SMOKE_EXPECT_CREATED_BY" ]; then
  fail "created_by $marker, expected $SMOKE_EXPECT_CREATED_BY"
fi
result "SMOKE_RESULT ok run=$RUN_LABEL phase=$phase pr=$pr_number head=$head_sha created_by=$marker anon_repo=$anon_repo anon_explore=$anon_explore"
