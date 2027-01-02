#!/usr/bin/env bash
# BOXP-1008: Argo CD 本体の upstream manifests/base と、同じ版の CRD (manifests/crds、BOXP-1552) を lolice に取り込む（vault Projects/argocd-upstream-vendor/spec.md）。
#
# INC-12 / BOXP-913: repo-server が生成のたびに GitHub から argo-cd を取得し、外向き帯域が落ちると timeout で
# Sync Unknown になった。upstream の manifests/base を argoproj/argocd/vendor/argo-cd/ に改変せず置き、生成時の取得をなくす。
# CRD だけは値を変えずに字下げの無い JSON で置く。元の YAML は約 2MB あり、PR の差分が必須レビューの入力上限（約 105 万文字）を超えて、審査が始まらない。
# 1 項目 1 行なので、版を上げた時の差分は変わった行だけになる。
#
# 使い方:
#   scripts/argocd-upstream/vendor.sh          argoproj/argocd/upstream.env の版で vendor を作り直す
#   scripts/argocd-upstream/vendor.sh --check  取り込み済みの内容が upstream の同じ版と同一か検査する（違えば exit 1）
# 版の更新: upstream.env の ARGO_CD_VERSION を変えて（Renovate PR ならそのブランチで）このスクリプトを実行し commit する。
# 環境変数（テスト用）: REPO_ROOT（既定はこの repo）、ARGO_CD_REPO_URL（既定 https://github.com/argoproj/argo-cd.git）
set -euo pipefail

mode=update
case "${1:-}" in
  "") ;;
  --check) mode=check ;;
  *) echo "usage: $0 [--check]" >&2; exit 2 ;;
esac

REPO_ROOT="${REPO_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
REPO_URL="${ARGO_CD_REPO_URL:-https://github.com/argoproj/argo-cd.git}"
ENV_FILE="$REPO_ROOT/argoproj/argocd/upstream.env"
VENDOR_DIR="$REPO_ROOT/argoproj/argocd/vendor/argo-cd"
# base だけでは CRD が上がらず、API サーバーが新しい項目を黙って落とす (BOXP-1552)。必ず同じ版を一緒に取る。
SUBDIRS=(manifests/base manifests/crds)

[ -f "$ENV_FILE" ] || { echo "版のファイルがありません: $ENV_FILE" >&2; exit 2; }
version="$(sed -n 's/^ARGO_CD_VERSION=//p' "$ENV_FILE")"
if [ "$(grep -c '^ARGO_CD_VERSION=' "$ENV_FILE")" -ne 1 ] || ! [[ "$version" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "ARGO_CD_VERSION は固定 tag (vX.Y.Z) を 1 行だけ書いてください: '$version'" >&2
  exit 2
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# tag の SUBDIRS だけを取る（blob は sparse で必要な分だけ）。
src="$tmp/src"
git -c advice.detachedHead=false clone --quiet --depth=1 --filter=blob:none --sparse --branch "$version" "$REPO_URL" "$src"
git -C "$src" sparse-checkout set --no-cone "${SUBDIRS[@]/#//}"
commit="$(git -C "$src" rev-parse HEAD)"
for subdir in "${SUBDIRS[@]}"; do
  [ -d "$src/$subdir" ] || { echo "$version に $subdir がありません" >&2; exit 1; }
done

# 期待する vendor の木を組み立てる。
expected="$tmp/expected"
for subdir in "${SUBDIRS[@]}"; do
  mkdir -p "$expected/$(dirname "$subdir")"
  cp -a "$src/$subdir" "$expected/$subdir"
done
for crd in "$expected"/manifests/crds/*-crd.yaml; do
  yq -o=json -I1 . "$crd" | sed 's/^ *//' > "$crd.tmp"   # 値の中の改行は \n になるので、行頭の空白は字下げだけ
  mv "$crd.tmp" "$crd"
done
cat > "$expected/UPSTREAM" <<META
# BOXP-1008: scripts/argocd-upstream/vendor.sh が生成する。手で編集しない（lolice 側の変更は argoproj/argocd/overlays/ へ）。
repository: https://github.com/argoproj/argo-cd
paths: ${SUBDIRS[*]}
tag: $version
commit: $commit
META

if [ "$mode" = check ]; then
  if diff -r "$expected" "$VENDOR_DIR"; then
    echo "argocd upstream vendor: $version ($commit) と一致"
  else
    echo "::error::argoproj/argocd/vendor/argo-cd が upstream $version と一致しません。scripts/argocd-upstream/vendor.sh を実行して commit してください" >&2
    exit 1
  fi
else
  rm -rf "$VENDOR_DIR"
  mkdir -p "$(dirname "$VENDOR_DIR")"
  cp -a "$expected" "$VENDOR_DIR"
  echo "argocd upstream vendor: $version ($commit) を $VENDOR_DIR に取り込みました"
fi
