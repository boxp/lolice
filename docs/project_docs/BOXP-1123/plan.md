# BOXP-1123: Renovate にリリース後 3 日の待機を設定する

## 変更

`renovate.json` の top level に `"minimumReleaseAge": "3 days"` を追加し、下記の例外（案 A）の packageRule を 1 件足す。自動マージ、手動承認、グルーピング、既存の packageRules は変えない。

仕様先行・Lean・TLA+ は使わない（設定 1 行で、判定は Renovate 側にあるため）。

## 影響確認（Renovate 45.12.0、`--platform=local` の lookup のみ）

hosted の Renovate が使っている版は 45.12.0（Renovate PR 本文の debug 情報）。

既定の `minimumReleaseAgeBehaviour=timestamp-required` では、公開日時が取れない更新は保留のままになる。
`internalChecksFilter=strict`（既定）なので branch / PR は作られない。

- docker datasource が公開日時を返すのは Docker Hub だけ。`ghcr.io` / `cgr.dev` / `registry.k8s.io` の更新（digest・tag）は日数が経っても自動では出ない。
  対象例: `ghcr.io/boxp/arch/{codex-workspace,llama-sycl,sdnext-ipex}`、`whisper.cpp`、`aivisspeech-engine`、`minio`、`etcd`、`kubectl`
- pinDigest（`cloudflared`）と digest 更新も同じ判定を受ける。
- Docker Hub でも匿名取得では tag が 1000 件を超える image の日時取得が 403 になり、保留になった。hosted 側で取得できるかは未確認。
- `pin` 更新はこの repo の現状の検出結果には無い。
- GitHub 系 datasource は匿名の rate limit で測れていない。

digest を持つ依存の digest を一時コピー上で古い値に置き換え、`cloudflared` 1 箇所は digest を外して比較した。
待機なしでは全件が更新対象、待機ありでは `ghcr.io` / `cgr.dev` / `registry.k8s.io` の全件が保留になった。

## 例外（本人が案 A を選択）

`matchDatasources: ["docker"]` かつ `ghcr.io/**` / `cgr.dev/**` / `registry.k8s.io/**` だけ `minimumReleaseAge: null`。
日時が取れない更新全般への例外（`timestamp-optional`）は入れない。

BOXP-1125（HashiCorp 配布物の一時停止）は lolice の設定を変えないので競合しない（lolice に該当依存はない）。

### 実測（Renovate 45.12.0、`--platform=local` lookup、全 digest を古い値に置き換えた一時コピー）

- `ghcr.io` 8 件、`cgr.dev` 1 件、`registry.k8s.io` 10 件の更新はすべて保留なし。
- Docker Hub は待機が効く。公開直後の `babashka` patch は保留。
- Docker Hub で日時が取れないもの（匿名実測では `cloudflared`、`rclone`、`python`、`code-server`、`socat` の digest、`clickhouse` の patch）は保留のまま。
  hosted 側で同じになるかは未確認。マージ後に Dependency Dashboard で確認する。

## 反映確認

マージ後に main の `renovate.json` と Dependency Dashboard（issue #2）の保留一覧を確認する。
