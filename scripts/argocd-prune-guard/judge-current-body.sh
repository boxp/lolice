#!/usr/bin/env bash
# BOXP-864: 削除チェックの判定を「判定の間に PR 本文が変わらなかった」と確かめた結果だけ出す（仕様 規則 10 / E26）。
# 本文を読む → 判定 → もう一度本文を読み、違えば最新の本文で判定し直す。3 回続けて変われば結果不明 (exit 2)。
# 使い方: GITHUB_REPOSITORY=owner/repo PR_NUMBER=N judge-current-body.sh WORKDIR <prune_guard.bb の引数（--allow-file 以外）...>
# 出力: 標準出力に報告。終了コードは prune_guard.bb と同じ（本文を読めない・安定しない時は 2）。
set -uo pipefail
work="$1"; shift
mkdir -p "$work"
guard="$(cd "$(dirname "$0")" && pwd)/prune_guard.bb"

read_body() {
  gh api "repos/$GITHUB_REPOSITORY/pulls/$PR_NUMBER" --jq '.body // ""' > "$1"
}

if ! read_body "$work/body-judged.txt"; then
  echo "::error::PR 本文を読めない（結果不明）" >&2
  exit 2
fi
for attempt in 1 2 3; do
  bb "$guard" "$@" --allow-file "$work/body-judged.txt" > "$work/report.md"
  rc=$?
  if ! read_body "$work/body-after.txt"; then
    echo "::error::判定後に PR 本文を読み直せない（結果不明）" >&2
    exit 2
  fi
  if cmp -s "$work/body-judged.txt" "$work/body-after.txt"; then
    cat "$work/report.md"
    exit "$rc"
  fi
  echo "::notice::判定の間に PR 本文が変わったので最新の本文で判定し直す（${attempt} 回目）" >&2
  mv "$work/body-after.txt" "$work/body-judged.txt"
done
echo "::error::判定の間に PR 本文が 3 回続けて変わった（結果不明）" >&2
exit 2
