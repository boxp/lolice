#!/usr/bin/env bash
# BOXP-871: 削除チェックの対象の判定（vault Projects/argocd-prune-guard/spec.md 7.2）。
# BASE（この実行の main）と MERGED（PR head に BASE を merge した結果）の差分のファイルが
# argoproj/・scripts/argocd-prune-guard/・この workflow のどれかに触れていれば target、触れていなければ skip を出す。
# 判定できない時は何も出さずに 0 以外で終わる（呼び出し側は skip 以外を「照合へ進む／失敗」として扱う）。
# 使い方: scope.sh BASE_SHA MERGED_SHA  （git の作業木の中で実行）
set -euo pipefail
[ "$#" -eq 2 ] || { echo "usage: scope.sh BASE MERGED" >&2; exit 2; }
base="$1"; merged="$2"
git rev-parse --verify --quiet "$base^{commit}" >/dev/null || { echo "not a commit: $base" >&2; exit 2; }
git rev-parse --verify --quiet "$merged^{commit}" >/dev/null || { echo "not a commit: $merged" >&2; exit 2; }
files="$(mktemp)"; trap 'rm -f "$files"' EXIT
# rename は元と先の両方を出す。ファイル名は NUL で区切る（改行を含む名前で行がずれないように）。
git diff --no-renames --name-only -z "$base" "$merged" > "$files"
scope=skip
while IFS= read -r -d '' f; do
  case "$f" in
    argoproj/*|scripts/argocd-prune-guard/*|.github/workflows/argocd-prune-guard.yaml) scope=target; break ;;
  esac
done < "$files"
echo "$scope"
