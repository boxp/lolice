#!/usr/bin/env bash
# BOXP-1475: 停止の承認が要るファイルを変える Renovate PR に、今の head への承認があるかを調べる。
# job の再実行で通せるように、PR の状態は event の中身ではなく API から毎回読む (読むだけ)。
# 要: gh (GH_TOKEN)、bb、PR の merge commit を親つきで checkout してあること。
# usage: pr-check.sh OWNER/REPO PR_NUMBER HEAD_SHA
# exit: 0 = 合格・対象外、1 = 不合格、2 = 判定できない (fail-closed)
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(git -C "$here" rev-parse --show-toplevel)"
repo="$1" number="$2" head="$3"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cannot_judge() { echo "判定できない: $1" >&2; exit 2; }

cd "$root"
git rev-parse -q --verify 'HEAD^2' >/dev/null || cannot_judge "HEAD が PR の merge commit ではない"
# 名前を変えた時は、元の名前も変更に数える。
git diff --name-only --no-renames 'HEAD^1' HEAD >"$tmp/changed.txt"
gh api "repos/$repo/pulls/$number" >"$tmp/pr.json" || cannot_judge "PR を読めない"
gh api --paginate --slurp "repos/$repo/issues/$number/comments?per_page=100" >"$tmp/pages.json" || cannot_judge "コメントを読めない"
jq 'add // []' "$tmp/pages.json" >"$tmp/comments.json" || cannot_judge "コメントを読めない"

bb "$here/guard.bb" pr --policy .github/renovate-automerge-policy.yaml --pr "$tmp/pr.json" \
  --comments "$tmp/comments.json" --changed "$tmp/changed.txt" --head "$head"
