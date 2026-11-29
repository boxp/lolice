#!/usr/bin/env bash
# BOXP-798: argoproj/hermes-agent/plugins/kohako-hikae は公開の boxp/kohako-hikae の版の写し。
#   verify      写しが SOURCE.json の版と同じかを確かめる（CI）。
#               (a) 写しの sha256 が SOURCE.json と同じ
#               (b) 公開のリポジトリのその commit の 3 ファイルと byte が同じ
#               (c) tag がその commit を指している
#               公開のリポジトリを読めない時も不合格。
#   sync vX.Y.Z その版の 3 ファイルと SOURCE.json を写す（版を上げる PR で使う。本体を手で直さない）。
# 環境変数: KOHAKO_HIKAE_DIR（写しの場所）、KOHAKO_HIKAE_SOURCE_URL（テストが手元の git を読ませる時だけ）。
set -euo pipefail

REPOSITORY="boxp/kohako-hikae"
FILES=(plugin.yaml __init__.py core.py)
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIR="${KOHAKO_HIKAE_DIR:-$ROOT/argoproj/hermes-agent/plugins/kohako-hikae}"
URL="${KOHAKO_HIKAE_SOURCE_URL:-https://github.com/$REPOSITORY.git}"
SOURCE="$DIR/SOURCE.json"
TAG_RE='^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'

die() { echo "kohako-hikae-source: $*" >&2; exit 1; }
digest() { sha256sum "$1" | cut -d' ' -f1; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# tag の指す commit の 3 ファイルを $WORK/files に取り出し、commit を FETCHED に入れる。
fetch_tag() {
  local tag="$1" name version
  [[ "$tag" =~ $TAG_RE ]] || die "tag は vX.Y.Z の形だけ: $tag"
  git init -q "$WORK/repo"
  GIT_TERMINAL_PROMPT=0 git -C "$WORK/repo" fetch -q --depth 1 --no-tags "$URL" "refs/tags/$tag:refs/tags/$tag" 2>"$WORK/fetch.err" \
    || die "公開のリポジトリの tag $tag を読めない（$URL）: $(tr '\n' ' ' <"$WORK/fetch.err")"
  FETCHED="$(git -C "$WORK/repo" rev-parse --verify -q "refs/tags/$tag^{commit}")" || die "tag $tag が commit を指していない"
  mkdir -p "$WORK/files"
  for name in "${FILES[@]}"; do
    git -C "$WORK/repo" cat-file blob "$FETCHED:$name" >"$WORK/files/$name" 2>/dev/null \
      || die "(b) 公開のリポジトリの $tag に $name が無い"
  done
  version="$(sed -n 's/^version:[[:space:]]*"\{0,1\}\([^"[:space:]]*\)"\{0,1\}[[:space:]]*$/\1/p' "$WORK/files/plugin.yaml")"
  [[ "v$version" == "$tag" ]] || die "tag $tag と plugin.yaml の version（$version）が食い違う"
}

verify() {
  local name tag commit
  [[ -f "$SOURCE" ]] || die "SOURCE.json が無い: $SOURCE"
  jq -e --arg repo "$REPOSITORY" --arg tag_re "$TAG_RE" '
    type == "object"
    and (keys == ["commit", "repository", "sha256", "tag"])
    and .repository == $repo
    and (.tag | type == "string" and test($tag_re))
    and (.commit | type == "string" and test("^[0-9a-f]{40}$"))
    and (.sha256 | type == "object" and (keys == ["__init__.py", "core.py", "plugin.yaml"])
         and all(.[]; type == "string" and test("^[0-9a-f]{64}$")))
  ' "$SOURCE" >/dev/null 2>&1 \
    || die "SOURCE.json の形が違う（repository は $REPOSITORY、tag は vX.Y.Z、commit は 40 字、sha256 は 3 ファイルだけ）"
  tag="$(jq -r .tag "$SOURCE")"
  commit="$(jq -r .commit "$SOURCE")"
  for name in "${FILES[@]}"; do
    [[ -f "$DIR/$name" ]] || die "(a) 写しに $name が無い"
    [[ "$(digest "$DIR/$name")" == "$(jq -r --arg n "$name" '.sha256[$n]' "$SOURCE")" ]] \
      || die "(a) $name の sha256 が SOURCE.json と違う（写しを手で直さない。版を上げる時は sync を使う）"
  done
  fetch_tag "$tag"
  [[ "$FETCHED" == "$commit" ]] || die "(c) tag $tag は $FETCHED を指していて、SOURCE.json の commit $commit と違う"
  for name in "${FILES[@]}"; do
    cmp -s "$DIR/$name" "$WORK/files/$name" || die "(b) $name が公開のリポジトリの $tag（$commit）と違う"
  done
  echo "kohako-hikae-source: 写しは $REPOSITORY $tag（$commit）と同じ"
}

sync() {
  local tag="$1" name
  fetch_tag "$tag"
  jq -n --arg repo "$REPOSITORY" --arg tag "$tag" --arg commit "$FETCHED" \
    --arg plugin "$(digest "$WORK/files/plugin.yaml")" --arg init "$(digest "$WORK/files/__init__.py")" \
    --arg core "$(digest "$WORK/files/core.py")" \
    '{repository: $repo, tag: $tag, commit: $commit, sha256: {"plugin.yaml": $plugin, "__init__.py": $init, "core.py": $core}}' \
    >"$WORK/SOURCE.json"
  mkdir -p "$DIR"
  for name in "${FILES[@]}"; do
    install -m 644 "$WORK/files/$name" "$DIR/$name"
  done
  install -m 644 "$WORK/SOURCE.json" "$SOURCE"
  echo "kohako-hikae-source: $REPOSITORY $tag（$FETCHED）を写した"
}

case "${1:-}" in
  verify) [[ $# -eq 1 ]] || die "使い方: verify"; verify ;;
  sync) [[ $# -eq 2 ]] || die "使い方: sync vX.Y.Z"; sync "$2" ;;
  *) die "使い方: verify | sync vX.Y.Z" ;;
esac
