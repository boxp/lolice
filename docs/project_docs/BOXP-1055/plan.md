# BOXP-1055: VRChat Unity の試験用 PVC 2 件と Argo CD Application を撤去する

## 対象

- 消す: 名前空間 `vrchat-unity-gpu-trial` の PVC `gpu-trial-home`（10Gi）・`gpu-trial-project`（20Gi）、Argo CD Application `vrchat-unity-gpu-trial`
- 対象外: 本番 Application `vrchat-unity`、本番 PVC `vrchat-unity-home`・`vrchat-unity-project`、`intel-gpu-plugin-golyat-3-trial`（本番が使う GPU プラグイン）、共有資源、ライセンス・アカウント、他の名前空間
- 名前空間 `vrchat-unity-gpu-trial` 自体は票の対象に挙がっていないので消さない（段2後は空のまま管理外で残る。扱いは Owner に報告）

## 作業前の確認（2026-12-05）

- PVC 2 つは Bound、全名前空間の Pod の volumes に `gpu-trial-*` を参照するものなし（利用中でない）
- PV の reclaimPolicy は Delete（PVC 削除で Longhorn ボリュームも消える＝本人承認済みの撤去）
- 消えるデータ（戻せない・バックアップなし）を承認範囲と照合: `gpu-trial-home` は試験 Hub の認証状態・ライセンスファイル・machine-id（クラスタ外へ出さない方針の認証情報で、残すより消すほうが安全）、`gpu-trial-project` は公開サンプル（VRChat 公式 VPM の SDK）だけの試験プロジェクトと Library。本番・他で必要な固有データはなく、GPU 描画の結果は本番へ移済み（BOXP-920 CD-11）。データごとの消去は本人が BOXP-1055 で明示承認した撤去そのもの
- ライセンス・アカウントの操作は本撤去の対象外（PVC の消去とは独立）
- マージ条件: codex review はバックアップなしの不可逆削除を P0 として挙げた。Owner はバックアップなしでデータごと消すこと・復元できなくなることを受容し、撤去を承認した（BOXP-1055 の承認条件）。通常 CI と必須レビューは維持する
- Application `vrchat-unity-gpu-trial` は finalizer なし・`automated.prune: true`・管理資源は Namespace と PVC 2 つだけ
- 本番 PVC は名前空間 `vrchat-unity` で Application `vrchat-unity` の管理（別物）

## 手順

Application に finalizer がないため、Application を先に消すと PVC は消えずに孤立する。そこで 2 段に分ける。

1. 段1（この PR）: 子の kustomization から `pvc.yaml` を外す。子 Application の prune で PVC 2 つだけが消える。親 `argocd-apps` の描画は変わらないので prune guard の削除対象は 0 件。
   - 確認: 試験 PVC 2 つと PV の不在、子 Application が Synced、本番 PVC 2 つ Bound・本番 Unity Running
2. 段2（別 PR）: `argoproj/vrchat-unity-gpu-trial/` と親 `argoproj/kustomization.yaml` の行を外す。finalizer なし Application なので prune guard の形 2（コミットに `argocd-prune-allow: Application/argocd/vrchat-unity-gpu-trial`）。
   - 確認: Application の不在、本番 Application `vrchat-unity` Synced/Healthy、本番 PVC 2 つ Bound・本番 Unity Running

## 安全に撤去できない場合

PVC が Terminating のまま（pvc-protection 等）など止まった場合は、強制削除・finalizer の迂回をせず理由を報告する。

## 仕様駆動について

GitOps の設定（マニフェストの削除）だけで、状態遷移のルールを新たに持たないため Lean・TLA+・新規テストは不要。prune guard（CI 必須チェック）が照合するのは親 `argocd-apps` の描画だけで、子 Application の PVC 2 件は判定に含まれない。段1の削除範囲は PR の Argo CD 差分（子 Application の差分に PVC 2 件だけが出る）と実環境の追跡情報（Application の管理資源が Namespace と PVC 2 件だけ）で確かめ、反映後に実環境で確認する。

## 段1の結果（2026-12-05）

- #1735 を main `88b5ca8` でマージ。子 Application `vrchat-unity-gpu-trial` が `88b5ca8` で Synced/Healthy・同期 Succeeded
- 試験 PVC `gpu-trial-home`・`gpu-trial-project`、対応する PV と Longhorn ボリュームの不在を確認（名前空間 `vrchat-unity-gpu-trial` は Pod・PVC なしで残存）
- 本番 PVC `vrchat-unity-home`・`vrchat-unity-project` は Bound、本番 Unity（`unity-editor`・`vrchat-unity-cloudflared`）は Running、Application `vrchat-unity` は Synced/Healthy
- 子 Application の finalizer は引き続きなし（段2で外しても管理資源は連鎖削除されない）

## 段2（この PR）

- `argoproj/vrchat-unity-gpu-trial/`（application.yaml・namespace.yaml・kustomization.yaml・README.md）と親 `argoproj/kustomization.yaml` の 1 行を削除
- 親 `argocd-apps` の prune 対象は Application `argocd/vrchat-unity-gpu-trial` の 1 件だけ（finalizer なし＝prune guard の形 2、コミットに `argocd-prune-allow` を記載）
- 名前空間 `vrchat-unity-gpu-trial` は票の対象外なので消さず、管理外の空の名前空間として残る
