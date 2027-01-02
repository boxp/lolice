# BOXP-1552: Argo CD の CRD を本体と同じ版にし、Git で管理する

仕様は vault `Projects/argocd-upstream-vendor/spec.md`（決まり 6・7）。

## 問題

本体は v3.6.7、CRD は 2024-03-07 に手で入れた物のまま。API サーバーが、CRD に無い項目を黙って落とす。
2026-12-31 に `retry.refresh` を書いた時は Git との差が消えず、`argocd-apps` が毎分 30〜48 回の同期を繰り返した（#2337、#2339 で外した）。

| CRD | 本番の項目 | v3.6.7 | 無い | 消える |
|---|---|---|---|---|
| applications | 1,293 | 1,824 | 531 | 0 |
| appprojects | 76 | 97 | 21 | 0 |
| applicationsets | 6,240 | 10,884 | 4,644 | 0 |

## 形

- `vendor.sh` が `manifests/base` と `manifests/crds` を同じ tag から取る。`argocd` App が両方を入れる。
- CRD は値を変えず、字下げの無い JSON（1 項目 1 行）で置く。元の YAML のままだと PR の差分が約 205 万文字になり、必須レビューの入力上限（1,048,576 文字）を超えて審査が始まらない。`kustomize build` の出力は、元の YAML の時とバイト単位で同じ。
- CRD は server-side apply で入れる（applicationsets の CRD は、ふつうの apply の注記の上限 256KiB を超える）。
- `vendor.sh --check` は、CRD が本体の版と違えば落ちる。`tests/argocd-upstream/crds.bb` は、build に CRD が入っていない・中身が違う・注記が無い時に落ちる。

## 隔離した kind で確かめた事（Kubernetes v1.37.0、Argo CD v3.6.7、本番の古い CRD から開始）

- 本番の Application 46・AppProject 2・ApplicationSet 1 の写しは、入れ替えの前後で 1 文字も変わらない。
- Argo CD 自身の同期で 2 秒で入った。46 個の App は Synced のまま（一時的に差が出たのは `argocd` だけ）。Pod の入れ替え・再起動は 0、CRD の uid も同じ。
- 自己修復: 直すたびに壊す試験で、古い CRD では 40 秒に 94 回。新しい CRD では 88 秒に 6 回で、間隔は 6・18・53 秒と空く。
- `retry.refresh`: 古い CRD では 30 秒に 226 回の同期を繰り返した。新しい CRD では値が残り、親は Synced。

App の中身は無害な ConfigMap に替えた。ESO・cloudflared・UI・通知・ApplicationSet controller は動かしていない。

## 変わる動き

同じ版のまま手で何度も変えられる資源は、直すまでの間隔が 2・6・18・54・162・300 秒と空く（本体の既定。今は記録が落ちるので、すぐ直し続けている）。新しい版を入れると数え直す。

## 反映と戻し方

1. merge すると `argocd` App が自動で入れる。`argocd` と全 App の Synced、CRD の項目を見る。
2. 戻す時は PR を revert する。CRD は新しい版のまま残り、App は Synced のまま。項目は増えるだけなので、ふつうはこれで足りる。
3. CRD も古い物に戻す時は、控えを `kubectl replace` する（手での本番操作）。kind では 46 個の App と写しは変わらなかった。

`retry.refresh` を戻すのは、CRD が本番に入った後の別の PR。先に入れると、同じ連続同期が起きる。

## 本番に入れた結果（2027-01-02、#2374）

- 01:23 UTC に merge、01:30 に `argocd` App が CRD 3 つを入れた。CRD の uid は同じで、`spec` は Git と一致。
- Application 47・AppProject 2・ApplicationSet 1 の設定は、入れ替えの前後で同じ。Argo CD の Pod の入れ替え・再起動は 0。
- 入れた直後の約 1 分、`argocd` が OutOfSync と出た。API サーバーが API の一覧（`/openapi/v2`）を作り直す間、読み込みが時間切れになったため。その後 Synced に戻った。
- merge の後に始まった同期は、`argocd` の 1 回だけ。

## `retry.refresh` を戻す（2 本目の PR）

- `argoproj/codex-workspace/application.yaml` に `retry: {limit: 5, refresh: true}` を書く。更新の門が新しい版に譲った時、古い版での 5 回のやり直し（本番の 2 回で 548 秒と 527 秒）をせず、次のやり直しで最新の版を取る。
- kind の代わりの hook では、新しい版が来てから入るまで 41 秒。本番の門での時間はまだ測っていない。
- merge の後に見る事: 値が本番の App に残る・`argocd-apps` が Synced のまま・同期が繰り返されない。
- 戻し方: この PR を revert する。
