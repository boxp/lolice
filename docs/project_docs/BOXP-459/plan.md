# BOXP-459: Kubernetes Dashboard の撤去

上流の開発が終わった Kubernetes Dashboard（chart 7.1.2）を、使われていないことを確かめたうえで撤去する。本人の承認は 2026-12-31（使っていなければ撤去、利用中か不明なら維持）。最終版へ更新する #1949 は merge しない。

## 使われていないことの確認（2026-12-31）

入口は公開 URL（Cloudflare Tunnel）、LAN の 192.168.10.96、NodePort のどれも Kong を通る。

| 確認 | 結果 |
|---|---|
| Tunnel の要求数（`cloudflared_tunnel_total_requests`、記録のある 10-28 以降の全 Pod） | 0 |
| Kong の HTTP アクセス行（Loki、記録のある約 70 日） | 0 |
| Kong がアクセス行を出すか（同じ image とログ設定で 1 回要求） | 出る |
| web・auth・api のログに残る要求 | なし |
| Kong の CRD 11 種の登録数 | すべて 0。Kong を使う Pod・Ingress もほかにない |
| PVC・CronJob・利用者用の ServiceAccount | なし |
| repo 内のほかのサービスからの参照 | なし（`k8s-ecr-token-updater` の除外名は別の旧 namespace `k8s-dashboard`） |

限界: `kubectl port-forward` で web の Pod へ直接つないだ場合は、Kong にも Tunnel にも記録が残らない。Loki と Prometheus の記録より前の利用も分からない。

## 手順

1. **中身を空にする（この PR）**: Application の参照先を空の `retired` に替え、自動 prune で管理資源を消す。
2. 管理資源 0 件、ほかの Application の状態が変わらないことを確かめる。
3. Application を親から外し、`argoproj/kubernetes-dashboard/` と関連する記載を消す（`argocd-prune-allow` 付きの別 PR）。
4. boxp/arch の専用資源（Access・DNS・Tunnel・SSM の token）を `destroy: true` で消し、確認後に定義を消す。plan が専用資源の削除だけであることを merge 前に照合する。

## 残すもの

- namespace `kube-dashboard`: Argo CD の管理資源ではないため、空のまま残る。
- Kong の CRD 11 種: Argo CD の追跡の印がなければ prune されずに残る。登録は 0 件で、害はない。
- 旧 namespace `k8s-dashboard` と旧 ClusterRole / ClusterRoleBinding `kubernetes-dashboard-metrics-scraper`: 今の Application の管理外。
- WARP の経路設定にある 192.168.10.96/32（ほかの経路と同じ共有の設定）。

## 戻し方

1 段目の PR を revert すれば、同じ版が作り直される。保存データはない。arch 側を消した後に戻す時は、Tunnel と token を作り直す。
