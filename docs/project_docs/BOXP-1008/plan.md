# BOXP-1008: Argo CD 本体の upstream manifests を取り込み、生成時の GitHub 取得をなくす

INC-12（BOXP-1007）の再発防止。仕様: vault `Projects/argocd-upstream-vendor/spec.md`。

## 背景

`argoproj/argocd/kustomization.yaml` が `github.com/argoproj/argo-cd/manifests/base?ref=v3.6.4&timeout=50s` を参照しており、
repo-server は lolice main の毎コミットで `git fetch --depth=1 https://github.com/argoproj/argo-cd v3.6.4` を行う。
外向き帯域が落ちると timeout → 3 連続失敗で生成が止まり、`argocd` App が Sync Unknown になる（BOXP-913 は 27s、INC-12 は 50s でも失敗）。
2026-12-04 04:26Z、手元でも同じ fetch が 50s で timeout することを再現した。

## 方針

1. upstream の `manifests/base`（v3.6.4 / commit 79451a97、70 ファイル・412KB、外部参照なし）を `argoproj/argocd/vendor/argo-cd/manifests/base/` に改変せず取り込む。
   `vendor/argo-cd/UPSTREAM` に tag と commit を記録する。
2. `kustomization.yaml` はリモートではなく `vendor/argo-cd/manifests/base` を参照する。overlays はそのまま。
3. 版の正は `argoproj/argocd/upstream.env`（`ARGO_CD_VERSION=v3.6.4`）。Renovate の custom regex manager（github-tags）で監視し、自動 merge しない。
   ディレクトリ名を `vendor` にしたのは、Renovate の `config:recommended` が `**/vendor/**` を無視するため（取り込んだ upstream の image tag を Renovate が書き換えない）。
4. `scripts/argocd-upstream/vendor.sh` で取り込み、`--check` で upstream との一致を検査。`tests/argocd-upstream/test.sh` で仕様の例（偽 upstream）とネットワークなし build を検査。
   どちらも required の `Manifest Validation / static-policy` で走らせる → Renovate の版だけの PR は落ち、PR ブランチで vendor.sh を実行して commit すれば通る。
5. chainsaw / chainsaw-preflight が kustomization.yaml から読んでいた `ARGOCD_BASE_REF`（隔離 kind 用の cluster-rbac 取得）を upstream.env から読むよう変更。

## 対象外の判断

- argocd-image-updater / prometheus-operator（kube-prometheus）のリモート base: 今回は対象外。
  失敗しても該当 App が Unknown になるだけで、Argo CD 本体（自己管理と全 App の同期の土台）を止めない。kube-prometheus は repo 全体が base で取り込み量が大きく、CRD App と同じ tag で上げる group（BOXP-795）もあるので、別チケットで同じ仕組みを広げるか判断する。
- cluster-rbac（CI の隔離 kind 用）は本番の生成に関係しないので取り込まない。

## 検証

- 取り込み前（リモート取得）と後で `kustomize build argoproj/argocd` の出力がバイト単位で同一。
- `unshare -rn`（ネットワーク名前空間なし）で `kustomize build argoproj/argocd` が通る。取り込み前は `Could not resolve host: github.com` で失敗。
- merge 後、本番 `argocd` App が Synced/Healthy で、差分ゼロで反映されること（強制同期・Replace・削除・権限追加はしない）。

## Lean / TLA+

使わない。状態や順序の規則はなく、版と upstream の木から取り込み済みの木を作る入出力の一致だけなので、直接のテストで足りる。
