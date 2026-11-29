# BOXP-795: descheduler 間隔の Git/実機ずれと OutOfSync のままの app を解消する

INC-5 D2（descheduler を */30 に）と INC-1 の片付けの残り。

## 調査結果（2026-11-29、読み取りのみ）

codex-workspace の SA は Application の patch/delete 権限を持たないため、是正は Git（argocd-apps の自動同期）経由で行う。

| app | 差分 | 原因 | 対応 |
| --- | --- | --- | --- |
| descheduler | CronJob schedule: 実機 `*/2`、Git `*/30` | 自動同期なし。最後の同期は 2024-10-27 で、それ以降の Git の差は #761 の schedule とコメントだけ | `automated: {prune: false, selfHeal: false}` を足して Git の変更を自動で反映する |
| prometheus-operator-crd | CRD 10 件: 実機 0.92.0、Git(kube-prometheus main) 0.94.1 | upstream の `main` を追っていて、upstream が進むたびに OutOfSync になる。operator は kube-prometheus v0.19.0（= v0.94.1）で、CRD の方が古い | `targetRevision: v0.19.0` に固定し、自動同期（prune なし）。renovate の argocd manager に対象として足し、kustomize remote と同じ group で上げる。served/storage version は 10 件とも変わらない（v1 / v1alpha1） |
| reloader | Application/argocd/reloader | 3 つ目の source（`argoproj/reloader`）にこの Application 自身が入り、tracking-id が argocd-apps のものになっている | prometheus-operator(-crd) と同じく tracking-id の ignoreDifferences を足す |
| longhorn | 4 件が requiresPruning | Git から外したが実機に残っている: chart 1.9.1 の `Service/longhorn-conversion-webhook`（endpoint なし、CRD conversion・webhook のどちらからも参照なし）、BOXP-692 で外した副本移動 Job 用の `ServiceAccount/Role/RoleBinding prometheus-replica-move`（Job は完了済み） | 削除になるので Owner 判断に分ける。Argo CD でこの 4 件だけを選んで prune 同期する（app 全体の prune は有効にしない） |
| （orphan）`ark-survival-ascended/ark-survival-ascended` Application | status が空 | `argoproj/ark-survival-ascended/kustomization.yaml` の `namespace: ark-survival-ascended` が `application.yaml` の namespace を書き換え、argocd/ark-survival-ascended app（prune:true）がこれを管理中（Synced）。controller はこの namespace を見ていない | 削除は Owner 判断に分ける（下記） |

### orphan Application を Git だけで消さない理由

`resources-finalizer.argocd.argoproj.io` が付いている。`kustomization.yaml` から `application.yaml` を外すと、親 app の自動 prune がこれを削除するが、application controller はこの namespace を見ないため finalizer は外れず Terminating のまま残る。その状態から抜けるには finalizer の強制除去が要る（承認範囲外）。仮に controller が処理した場合でも、tracking-id が本物の app と同じなので連鎖削除の対象が ARK のリソースと重なるおそれがある。

Owner に提案する手順: (1) 権限のある人が orphan CR の finalizer を外してから削除する（controller が見ていない CR なので連鎖削除は起きない）。(2) 続けて `kustomization.yaml` から `application.yaml` を外す PR を出す（argocd/ark-survival-ascended の Application は argocd-apps が管理しているので影響しない）。

## 確認すること（マージ後）

- `kubectl -n kube-system get cronjob descheduler -o jsonpath='{.spec.schedule}'` が `*/30 * * * *`
- descheduler / prometheus-operator-crd / reloader が Synced・Healthy
- CRD 10 件の `operator.prometheus.io/version` が 0.94.1
- 同期を繰り返していない（operationState と history が増え続けない）

仕様先行・Lean は適用しない: 設定（Argo CD の Application と renovate の設定）だけの変更で、状態機械として書ける規則がないため。

## 追補（#1479 マージ後の実機確認、2026-11-29）

- descheduler: 00:33:38 に自動同期 1 回、CronJob `*/30 * * * *`、Synced/Healthy。
- prometheus-operator-crd: 00:34:14 に v0.19.0 で自動同期 1 回、CRD 10 件 0.94.1、Synced/Healthy。
- reloader: tracking-id を無視しても `Application/reloader` が OutOfSync のまま。実機の Application には 2024 年の reloader 自身の同期で付いた `app.kubernetes.io/instance: reloader` label が `argocd-controller` 所有で残っている。ServerSideApply を使う reloader では、Git にないこの label が削除扱いの差分になると見て、ignoreDifferences に足す（ServerSideApply を使わない prometheus-operator-crd、label の無い prometheus-operator は Synced）。label は Argo CD の追跡（annotation 方式）には使っていない。
