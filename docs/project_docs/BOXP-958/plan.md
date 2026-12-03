# BOXP-958: Argo CD 向け Tailscale proxy を Renovate の通常管理に追加する

## 目的

`lolice-argocd` (argocd-server の Tailscale expose) の proxy image
`argoproj/tailscale-operator/helm/values.yaml` の `proxyConfig.image.tag` (BOXP-259 で v1.104.2 に固定) を
Renovate の更新対象にする。

## 方針

- `renovate.json` に custom regex manager を 1 つ追加する。対象は values.yaml だけ。
  values 側の `# renovate: datasource=docker depName=tailscale/tailscale` コメントの直後の `tag:` を抽出する。
- versioning は `regex:^v(?<major>\d+)\.(?<minor>\d+)\.(?<patch>\d+)$`。
  Docker Hub の `tailscale/tailscale` には `unstable-v1.105.x` / `latest` / `stable` / `v1.106` もあるので、
  `vX.Y.Z` の安定版だけを候補にする。
- 自動 merge は既存の一般ルール (`automerge: true` / `major.automerge: false`) をそのまま使い、新しい packageRule は足さない。
  Operator Helm chart の `automerge: false` (argocd manager / tailscale-operator) は変えない。
- `latest` には戻さない (固定 tag を Renovate が上げる)。
- #1509 (BOXP-852, open) の `docker.io/tailscale/k8s-operator` 用 regex `\n  image:\n    tag:` は現在の main では
  proxy の tag に当たり depName を誤る。values にコメント行を挟むのでその regex には当たらなくなり、重複抽出は起きない。

## 検証

- `renovate-config-validator --strict renovate.json`
- Renovate 45 の `--platform=local --dry-run=lookup --enabled-managers=custom.regex` で
  `tailscale/tailscale` が抽出され、更新候補が非 major で出ること。
- merge 後: Renovate の更新 PR が作られ自動 merge されること (または候補なしの根拠)。
  反映されたら `ts-argocd-server-*` の image と tailnet の `lolice-argocd` 到達性 (argocd-diff の Tailscale 経路) を確認する。

## Lean / TLA+

設定のみの変更で、状態や順序の規則が無いため使わない。Renovate の実抽出・lookup で確かめる。
