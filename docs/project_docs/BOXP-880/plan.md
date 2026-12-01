# BOXP-880: GitHub の代替候補として Forgejo を非公開で試運転する

## 目的

GitHub をやめる場合の候補として Forgejo を本人が触って判断できるよう、lolice で既存環境と分離した小規模の試用環境を起動する。
今回は「稼働する試用環境」まで。既存 GitHub repo・CI・GitOps の移行や切替、実データ・既存資格情報の持ち込み、公開・利用者拡大・追加課金はしない。

## 構成

| 層 | 置き場 | 内容 |
| --- | --- | --- |
| 入口 | boxp/arch `terraform/cloudflare/b0xp.io/forgejo-trial` | Cloudflare Tunnel + DNS `forgejo-trial.b0xp.io` + Access（include=Owner email AND require=GitHub IdP。hitohako-stage と同じ本人限定方式） |
| 新規生成の値 | 同上 `secrets.tf` → AWS SSM | 初期管理者パスワード・SECRET_KEY・INTERNAL_TOKEN（試用専用に新規生成。既存資格情報は使わない） |
| 本体 | boxp/lolice `argoproj/forgejo-trial` | 専用 namespace `forgejo-trial`、Forgejo 17.0.2 rootless、SQLite、Longhorn PVC 2Gi、cloudflared、Calico NetworkPolicy |
| 実測 | 同上 `job-smoke.yaml` + `smoke/smoke.sh` | ダミーの private repo `boxp/trial-dummy` で clone・commit・push・PR 作成、再起動後の残存確認 |

Forgejo 側の設定: 新規登録無効・閲覧もサインイン必須・repo は常に private・SSH 無効・OFFLINE_MODE・mail/OpenID/Actions/federation 無効・
NetworkPolicy で入口は同じ namespace の cloudflared と検証 Job のみ、Forgejo からの外向き通信なし。

## 手順

1. arch PR（Access/Tunnel/SSM）をマージし tfaction で apply。
2. lolice PR（本体）をマージし Argo CD で同期。検証 Job `forgejo-smoke-1` のログで `SMOKE_RESULT ok ... phase=create` を確認。
3. 未ログインで `https://forgejo-trial.b0xp.io/` が Access のログインへ転送されることを確認。
4. 再起動の実測: Deployment の pod template の注釈を変える PR で Forgejo を作り直し、同時に `forgejo-smoke-2`（sync-wave 1、Forgejo が Healthy になってから実行）で
   `phase=verify` かつ `created_by=run-1` の同じ commit・PR が残っていることを確認。
   agent は pods/log を読めないため、smoke-2 は期待値（phase=verify・created_by=run-1）と違えば失敗し、結果行を Pod の終了メッセージにも書く。
   Job が Complete で終了メッセージが `SMOKE_RESULT ok ... phase=verify ... created_by=run-1` なら残存確認とする。
5. 本人用 URL とログイン案内、残る GitHub 依存と未検証点を BOXP-880 の Notes に書く。

## 本人の使い方（ログイン案内）

- URL: https://forgejo-trial.b0xp.io/ （Cloudflare Access → GitHub でログイン、Owner の email のみ通る）
- Forgejo のユーザー: `boxp`（管理者）。パスワードは `aws ssm get-parameter --with-decryption --name forgejo-trial-admin-password --query Parameter.Value --output text`
- 手元から git over HTTPS（Access 越し）: `cloudflared access login https://forgejo-trial.b0xp.io` の後、
  `git -c http.extraHeader="cf-access-token: $(cloudflared access token -app=https://forgejo-trial.b0xp.io)" clone https://forgejo-trial.b0xp.io/boxp/trial-dummy.git`
  （Forgejo のユーザー名・パスワードまたはアクセストークンを別に聞かれる）

## 片付け

1. lolice: `argoproj/forgejo-trial/` と `argoproj/kustomization.yaml` の 1 行を消す PR → 親 Application の prune で `forgejo-trial` Application が消え、
   その `resources-finalizer.argocd.argoproj.io` により配下の namespace・Deployment・PVC・StorageClass が連鎖削除される。
   PVC は既定 `longhorn`（reclaimPolicy: Retain）ではなく専用の `forgejo-trial-longhorn`（reclaimPolicy: Delete）を使うため、PV と Longhorn volume（試用データ）も消える。
   確認: `kubectl get ns forgejo-trial`・`kubectl get pv | grep forgejo-trial` が空、Longhorn UI に該当 volume が無いこと。
   lolice の ArgoCD Prune Guard は削除を許可するコミットメッセージを要求する（vault `Projects/argocd-prune-guard/spec.md`）。
2. arch: `terraform/cloudflare/b0xp.io/forgejo-trial/tfaction.yaml` に destroy を指定して apply（Tunnel・DNS・Access・SSM を削除）した後、ディレクトリを消す。

## 仕様・モデルの扱い

設定と配備だけで、順序や状態の規則を持つ新しい振る舞いが無いため Lean / TLA+ は使わない。
期待結果（未ログインで見えない・private・PR が残る）はこの計画とチケットの受入条件から決め、検証 Job で実測する。
