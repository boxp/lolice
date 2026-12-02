# BOXP-913: Argo CD の Sync Status Unknown の調査・復旧と全 Application の検知

## 原因（2026-12-02 の事例）

- `argocd` Application の conditions は `ComparisonError`: kustomize リモートベース `github.com/argoproj/argo-cd/manifests/base?ref=v3.6.4` の `git fetch --depth=1` が kustomize 既定の 27 秒で打ち切られた。
- repo-server のログ（Loki）で 10:38・10:39・10:41Z に 27.1 秒の失敗が 3 連続。repo-server は 3 連続失敗で生成を一時停止（既定 60 分）し、`Manifest generation error (cached)` を返し続けて Sync Unknown・自動同期スキップになった。契機は 10:33Z の lolice main への別コミット（再生成が必要になった）。
- 同じ 27 秒の失敗は 12/01 17:18Z・12/02 02:44Z にも単発で起きている（次の reconcile で回復）。手元の同じ fetch は 55s / 8s / 6s とばらつく（GitHub 側の一時的な遅さ）。
- `status.summary.isAppOfApps` の警告は今回の失敗と無関係（conditions とログに現れない）。
- Prometheus には `argocd_*` が 1 本も無かった（argocd-metrics の ServiceMonitor が無い）。

## 変更

1. `argoproj/argocd/kustomization.yaml`: リモートベースに `timeout=50s`（controller / argocd-server → repo-server の既定 60 秒以内）。レンダリング結果は変更前と同一。Renovate の kustomize manager は query string を解析するので `ref` の更新は続く。
2. `argoproj/prometheus-operator/argocd-servicemonitor.yaml`: `argocd/argocd-metrics` を 30 秒で scrape。`argocd_app_(info|condition|sync_total)` だけ保存。
3. `argoproj/prometheus-operator/argocd-sync-status-rules.yaml`: `ArgoCDApplicationSyncUnknown`（Application ごと、15 分継続、`keep_firing_for: 5m`）と `ArgoCDSyncStatusMetricsMissing`（scrape 失敗・系列なしが 10 分）。warning + `notify_hermes`。
4. promtool テスト（仕様の例 E1〜E6 から期待値を作成、実装前に失敗を確認）。

## 仕様・検証方針

- 仕様: vault `Projects/argocd-sync-status-monitoring/spec.md`（状態遷移図と例 E1〜E6）。
- Lean / TLA+ は使わない: 判定は Prometheus の `for` / `keep_firing_for` の組み合わせだけで、独自の状態機械や並行実行の規則を持たないため。promtool の rule test で例を直接確かめる。
- 配備後: Prometheus の target・`argocd_app_info` の取り込み・ルール読込を readback。通知は本番 Alertmanager への明示テストアラート（`drill="true"`・アプリ名つき）で Hermes への発報と解除を確認する。
- `argocd` 自身の変更は argocd Application の自己同期で入る。Unknown の間は自動同期が止まるため、repo-server の一時停止（60 分）明けの回復を待ってから merge する。強制同期・hard refresh の権限追加・手動 apply による迂回はしない。
