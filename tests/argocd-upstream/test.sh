#!/usr/bin/env bash
# BOXP-1008: Argo CD 本体 manifests の取り込み（vault Projects/argocd-upstream-vendor/spec.md）のテスト。
# 期待値は仕様の「決まり」「例」から決めている（実装の出力を写していない）。
# 偽の upstream（ローカル git repo）を使うのでネットワークは要らない。最後の 2 件だけ本物の repo を見る。
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
VENDOR_SH="$REPO_ROOT/scripts/argocd-upstream/vendor.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

pass=0
fail=0
ok() { echo "ok   - $1"; pass=$((pass + 1)); }
ng() { echo "FAIL - $1"; fail=$((fail + 1)); }

git_q() { git -c user.name=t -c user.email=t@invalid -c init.defaultBranch=main -c advice.detachedHead=false "$@" >/dev/null 2>&1; }

# 偽 upstream: v1.0.0 と v1.1.0 の 2 tag。manifests/base と manifests/crds の外にもファイルを置き、取り込まれないことを見る。
UP="$WORK/upstream"
mkdir -p "$UP/manifests/base/sub" "$UP/manifests/crds" "$UP/manifests/cluster-rbac"
git_q -C "$UP" init
printf 'resources:\n- ./sub\n' > "$UP/manifests/base/kustomization.yaml"
printf 'resources:\n- cm.yaml\n' > "$UP/manifests/base/sub/kustomization.yaml"
printf 'apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: one\ndata:\n  v: "1.0.0"\n' > "$UP/manifests/base/sub/cm.yaml"
printf 'resources:\n- application-crd.yaml\n' > "$UP/manifests/crds/kustomization.yaml"
# 文字列の 1.0・複数行・行頭の空白・null・空の map は、書き方を変える時に壊れやすい値。
printf 'kind: CustomResourceDefinition\nfields: "1.0.0"\nnum: "1.0"\ntext: |\n  a: {\n    b "q"\n\n  c\nnone: null\nsub:\n  empty: {}\n  list:\n  - 1\n  - true\n' > "$UP/manifests/crds/application-crd.yaml"
echo outside > "$UP/manifests/cluster-rbac/x.yaml"
echo readme > "$UP/README.md"
git_q -C "$UP" add -A && git_q -C "$UP" commit -m v1.0.0 && git_q -C "$UP" tag v1.0.0
C100="$(git -C "$UP" rev-parse v1.0.0)"
sed -i 's/1.0.0/1.1.0/' "$UP/manifests/base/sub/cm.yaml" "$UP/manifests/crds/application-crd.yaml"
git_q -C "$UP" commit -am v1.1.0 && git_q -C "$UP" tag v1.1.0
C110="$(git -C "$UP" rev-parse v1.1.0)"
git_q -C "$UP" checkout --detach v1.0.0

# 試験用の lolice 相当（upstream.env と vendor 先だけ）を作る。
new_root() {
  local root="$WORK/root-$1" version="$2"
  mkdir -p "$root/argoproj/argocd"
  printf '# renovate: datasource=github-tags depName=argoproj/argo-cd\nARGO_CD_VERSION=%s\n' "$version" > "$root/argoproj/argocd/upstream.env"
  echo "$root"
}
run_vendor() { # root, args...
  local root="$1"; shift
  REPO_ROOT="$root" ARGO_CD_REPO_URL="file://$UP" "$VENDOR_SH" "$@"
}
VB=argoproj/argocd/vendor/argo-cd

# 例 1: 取り込むと upstream の manifests/base と同一の木・manifests/crds・UPSTREAM（tag と commit）ができ、--check が合格する。
R="$(new_root t1 v1.0.0)"
if run_vendor "$R" >"$WORK/out" 2>&1 \
  && diff -r "$UP/manifests/base" "$R/$VB/manifests/base" >/dev/null \
  && cmp "$UP/manifests/crds/kustomization.yaml" "$R/$VB/manifests/crds/kustomization.yaml" \
  && [ ! -e "$R/$VB/manifests/cluster-rbac" ] && [ ! -e "$R/$VB/README.md" ] \
  && grep -qx "tag: v1.0.0" "$R/$VB/UPSTREAM" && grep -qx "commit: $C100" "$R/$VB/UPSTREAM"; then
  ok "取り込みで manifests/base と manifests/crds だけが置かれ、UPSTREAM に tag と commit が残る"
else ng "取り込み (t1)"; cat "$WORK/out"; fi
if run_vendor "$R" --check >"$WORK/out" 2>&1; then ok "取り込み直後の --check は合格"; else ng "--check 合格 (t1)"; cat "$WORK/out"; fi
# BOXP-1552: CRD は値を変えず、字下げの無い JSON（1 項目 1 行）で置く。
C=manifests/crds/application-crd.yaml
if bb -e '(let [[a b] (map #(yaml/parse-string (slurp %)) *command-line-args*)] (System/exit (if (and (= a b) (:text a)) 0 1)))' "$UP/$C" "$R/$VB/$C" \
  && ! grep -qE '^ ' "$R/$VB/$C" && grep -qx '"num": "1.0",' "$R/$VB/$C"; then
  ok "CRD は upstream と同じ値のまま、字下げの無い JSON で置かれる"
else ng "CRD の書き方 (t1)"; fi

# 例 2: upstream.env だけ上げた（Renovate PR 相当）→ --check 失敗。vendor.sh で作り直すと合格。
sed -i 's/^ARGO_CD_VERSION=.*/ARGO_CD_VERSION=v1.1.0/' "$R/argoproj/argocd/upstream.env"
if run_vendor "$R" --check >/dev/null 2>&1; then ng "版だけ上げた状態で --check が合格してしまう"; else ok "版だけ上げた状態の --check は失敗"; fi
if run_vendor "$R" >/dev/null 2>&1 && run_vendor "$R" --check >/dev/null 2>&1 \
  && grep -q '1.1.0' "$R/$VB/manifests/base/sub/cm.yaml" && grep -q '1.1.0' "$R/$VB/manifests/crds/application-crd.yaml" && grep -qx "commit: $C110" "$R/$VB/UPSTREAM"; then
  ok "作り直すと新しい版になり --check 合格"
else ng "作り直し (t2)"; fi

# 例 3: vendor の改変・追加・欠落はどれも --check 失敗。
# BOXP-1552: 本体だけ上げて CRD が古い版のまま（old-crd）、CRD が無い（no-crds）も失敗する。
for mutation in modify add remove upstream-meta old-crd no-crds; do
  R="$(new_root "t3-$mutation" v1.0.0)"
  run_vendor "$R" >/dev/null 2>&1 || true
  case "$mutation" in
    modify) echo "  extra: x" >> "$R/$VB/manifests/base/sub/cm.yaml" ;;
    add) echo "kind: ConfigMap" > "$R/$VB/manifests/base/extra.yaml" ;;
    remove) rm "$R/$VB/manifests/base/sub/cm.yaml" ;;
    old-crd) sed -i 's/1.0.0/0.9.0/' "$R/$VB/manifests/crds/application-crd.yaml" ;;
    no-crds) rm -r "$R/$VB/manifests/crds" ;;
    upstream-meta) sed -i 's/^commit: .*/commit: 0000000000000000000000000000000000000000/' "$R/$VB/UPSTREAM" ;;
  esac
  if run_vendor "$R" --check >/dev/null 2>&1; then ng "$mutation で --check が合格してしまう"; else ok "$mutation は --check 失敗"; fi
done

# 例 3b: 作り直すと upstream にないファイルは消える。
R="$(new_root t3b v1.0.0)"
run_vendor "$R" >/dev/null 2>&1 || true
echo "kind: ConfigMap" > "$R/$VB/manifests/base/extra.yaml"
if run_vendor "$R" >/dev/null 2>&1 && [ ! -e "$R/$VB/manifests/base/extra.yaml" ]; then ok "作り直しで upstream にないファイルは消える"; else ng "作り直しで余計なファイルが残る"; fi

# 例 4: 固定 tag 以外は取得前に失敗し、vendor を作らない。
for bad in main v3.6 3.6.4 v3.7.0-rc1 '' 'v1.0.0;rm'; do
  R="$(new_root "t4-$(echo "$bad" | tr -c 'a-z0-9' _)" "$bad")"
  if run_vendor "$R" >/dev/null 2>&1 || [ -e "$R/$VB" ]; then ng "版 '$bad' を受け付けてしまう"; else ok "版 '$bad' は拒否"; fi
done

# 例 5: upstream にない tag は失敗。
R="$(new_root t5 v9.9.9)"
if run_vendor "$R" >/dev/null 2>&1; then ng "存在しない tag で成功してしまう"; else ok "存在しない tag は失敗"; fi

# 本物の repo: argoproj/argocd はリモート resource を持たず、ネットワークを切っても build が通る（決まり 3）。
if grep -nE '^\s*-\s*(https?://)?(github\.com|git@|ssh://)' "$REPO_ROOT/argoproj/argocd/kustomization.yaml"; then
  ng "argoproj/argocd/kustomization.yaml にリモート resource がある"
else ok "argoproj/argocd/kustomization.yaml にリモート resource がない"; fi
no_net() {
  if unshare -rn true 2>/dev/null; then unshare -rn "$@"
  elif sudo -n unshare -n true 2>/dev/null; then sudo -n unshare -n "$@"
  else echo "ネットワークを切る手段 (unshare) がない" >&2; return 2; fi
}
if no_net "$(command -v kustomize)" build "$REPO_ROOT/argoproj/argocd" > "$WORK/offline.yaml" 2>"$WORK/offline.err" && [ -s "$WORK/offline.yaml" ]; then
  ok "ネットワークなしで kustomize build argoproj/argocd が通る"
else ng "ネットワークなしの build"; cat "$WORK/offline.err"; fi

# BOXP-1552: 本体の build に 3 つの CRD が upstream と同じ中身で入り、CRD を消さない・大きい CRD を入れられる注記が付く（決まり 6・7）。
# 壊した写し（CRD を外す・注記を外す・1 つだけ古い）でも同じ検査を流し、落ちることを見る。
CRD_CHECK="$REPO_ROOT/tests/argocd-upstream/crds.bb"
if kustomize build "$REPO_ROOT/argoproj/argocd" > "$WORK/build.yaml" && bb "$CRD_CHECK" "$WORK/build.yaml" "$REPO_ROOT/$VB/manifests/crds" > "$WORK/out" 2>&1; then
  ok "build に 3 つの CRD が upstream のまま入り、消さない注記が付く"
else ng "build の CRD"; cat "$WORK/out"; fi
# 見つけたら 0。4 通りは互いに独立なので並べて流す。
finds_broken() {
  local broken="$1" d="$WORK/broken-$1"
  cp -a "$REPO_ROOT/argoproj/argocd" "$d"
  case "$broken" in
    no-crds) sed -i '\#^- vendor/argo-cd/manifests/crds$#d' "$d/kustomization.yaml" ;;
    no-prune-guard) sed -i 's/Prune=false,//' "$d/kustomization.yaml" ;;
    no-ssa) sed -i 's/,ServerSideApply=true//' "$d/kustomization.yaml" ;;
    old-crd) sed -i '0,/autoHealAttemptsCount/s//oldName/' "$d/vendor/argo-cd/manifests/crds/application-crd.yaml" ;;
  esac
  ! diff -rq "$REPO_ROOT/argoproj/argocd" "$d" >/dev/null || return 1
  kustomize build "$d" > "$d.yaml" 2>/dev/null || return 1
  ! bb "$CRD_CHECK" "$d.yaml" "$REPO_ROOT/$VB/manifests/crds" > "$d.out" 2>&1 && grep -q '^NG' "$d.out"
}
declare -A pids
for broken in no-crds no-prune-guard no-ssa old-crd; do finds_broken "$broken" & pids[$broken]=$!; done
for broken in no-crds no-prune-guard no-ssa old-crd; do
  if wait "${pids[$broken]}"; then ok "$broken は落ちる"; else ng "$broken を見つけられない"; fi
done

echo "pass=$pass fail=$fail"
[ "$fail" -eq 0 ]
