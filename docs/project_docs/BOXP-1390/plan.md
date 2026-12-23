# BOXP-1390: ark-discord-bot の一時停止

## 目的

しばらく利用が無い ark-discord-bot だけを、設定・データ・認証を残したまま再開可能な状態で止める。再開は別の指示で行う。

## 変更

- `argoproj/ark-discord-bot/deployment.yaml` の `spec.replicas` を `1` から `0` にする。
- Bot 専用の ImageUpdater に `forceUpdate: true` を足す。`replicas: 0` だとイメージが Application の `status.summary.images` から消えてタグの追従が止まり、最新 10 件しか残さない ECR から固定中のタグが消えて再開できなくなるため（stable-diffusion と同じ対処）。

- Application、Namespace、ConfigMap、ExternalSecret、RBAC、ECR のイメージは残す。
- ark-server、palserver、palserver-2、他の Bot、Discord の設定・権限、監視ルールは変えない。
- `replicas` を Git に書いたままにするので、手動で 1 に増やしても Argo CD の selfHeal が 0 に戻す。HPA はこの namespace に無い。

## 停止中に使えなくなるもの

| 機能 | 停止中 | 代わりの手段 |
|---|---|---|
| ARK サーバーの状態変化（停止・復旧）の Discord 投稿 | 届かない | Grafana / `kubectl` で `ark-server` を見る |
| `!ark help / status / players / restart` | 応答しない | 再起動は `ark-server` の Deployment を操作する |
| `!pal help / update` | 応答しない | `boxp/palserver` の `check-palworld-update.yml` を GitHub Actions から手動実行する |

- Bot は ARK の状態を監視して投稿するだけで、自動復旧はしない（`!ark restart` の確認ボタンを押した時だけ再起動する）。停止してもサーバーの稼働には影響しない。
- `!pal update` は workflow を起動するだけで、更新の本体は GitHub Actions 側で動く。起動済みの更新は Bot を止めても続く。
- この Bot の Pod 数や死活を見る Prometheus ルールは無いので、停止による誤報は出ない。監視の抑制はしない。

## 再開手順

1. `argoproj/ark-discord-bot/deployment.yaml` の `replicas` を `1` に戻し、BOXP-1390 のコメントを消す PR を作る。
2. merge すると Argo CD が自動で反映する。
3. `kubectl -n ark-discord-bot get deploy,pod` で 1/1 Ready を確認する。
4. Loki の `{namespace="ark-discord-bot"}` に `Connected to Discord as` と `Bot is now ready to receive messages` が出ることを確認する。
5. Discord で `!ark status` に応答することを確認する。

イメージは `.argocd-source-ark-discord-bot.yaml` のタグで起動する。停止中も Image Updater がタグを追従させる。念のため再開前にそのタグが ECR にあるかを確かめ、無ければ再開 PR で現存する最新のタグに書き換える。`forceUpdate` は再開後も残してよい。
