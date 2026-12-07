# BOXP-1123: Renovate にリリース後 3 日の待機を設定する

## 変更

`renovate.json` の top level に `"minimumReleaseAge": "3 days"` を追加する。自動マージ、手動承認、グルーピング、packageRules は変えない。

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

## 例外の候補（本 PR には入れない。本人判断）

- A: `ghcr.io/**`, `cgr.dev/**`, `registry.k8s.io/**` の docker だけ `minimumReleaseAge: null`。これらは今までどおり待たずに更新、Docker Hub は 3 日待機（日時が取れないものは保留）。
- B: `minimumReleaseAgeBehaviour: "timestamp-optional"`。日時が取れないものはすべて待たずに通る。匿名の実測では公開当日の `clickhouse` も通った。
- C: 例外なし。上記の更新は Dependency Dashboard から手で作る運用になる。

推奨は A。

## マージ条件

例外の扱いが決まるまで PR は Draft のままにする。マージ後は main の `renovate.json` と Dependency Dashboard（issue #2）の保留一覧を確認する。
