# BOXP-1450 長期保持 段階2 実施計画（Prometheus 90日・PVC 200Gi）

正本: Obsidian `Projects/prometheus-loki-long-retention/README.md`「段階1 1か月実測（BOXP-695）」の段階2推奨。Owner 承認済み（BOXP-695 通知への回答「選択: 1」= 条件付きで 90 日保持へ）。

## 範囲

- PVC `monitoring/prometheus-k8s-db-prometheus-k8s-0` を 120Gi → 200Gi に拡張する（縮小はできない）。
- 拡張を確認した後に、`retention: 90d`・`retentionSize: 160GB`・volumeClaimTemplate 200Gi に変更する。
- 対象外: Loki、prune、副本の移動、メモリ上限（4GiB のまま）、Longhorn 全体設定。

## 手順（PR 単位）

1. PVC の拡張だけ（`argoproj/prometheus-operator/prometheus-k8s-db-pvc.yaml`）。反映後に PVC・ファイルシステム・Longhorn volume の 200Gi と副本 2 つ healthy を確認する。
2. 保持設定と volumeClaimTemplate（`overlays/prometheus.yaml`）。storage の変更で operator が StatefulSet を作り直し Pod が 1 回再起動するため、オンライン拡張と重ねない。

各 PR の merge 直前に下の安全条件を測り直す。

## 安全条件と 2026-12-27 06:21 UTC の実測

余裕 = 実空き − ディスク容量の 25%（Longhorn が新規配置を止める線）。90 日化で増える量は副本 1 つあたり約 46GB。

| 条件 | 実測 | 判定 |
| --- | --- | --- |
| 副本 2 つが healthy、bulk ディスク上 | golyat-1 USB SSD + golyat-4、healthy | 可 |
| 副本を置くディスクが増分後も余裕を保つ | golyat-1 USB SSD 349 → 約 303GB、golyat-4 205 → 約 159GB | 可 |
| 直近 35 日の日次最小値でも増分後に余裕が残る | golyat-1 USB SSD 198 → 約 152GB、golyat-4 124 → 約 78GB | 可 |
| 片方の node が落ちても再構築先がある | golyat-3 USB SSD の余裕 399GB（90 日分は約 125GB） | 可 |
| 割り当て上限（150%）に収まる（副本ごとに +86GB） | 残り golyat-1 USB SSD 915GB、golyat-4 1,556GB、golyat-3 USB SSD 960GB | 可 |
| RSS 3GiB 以下、OOM・再起動なし | 7 日ピーク 1.96GiB、0 回 | 可 |

既知の弱点（この変更とは独立）: codex-workspace-home（実サイズ 260GB）は golyat-1 / golyat-3 の一方が落ちると、再構築先の golyat-4 の余裕に収まらない。段階2はこの不足を約 46GB 広げる。

## 確認

- PVC 拡張後: PVC / `kubelet_volume_stats_capacity_bytes` / Longhorn volume size が 200Gi、volume healthy、収集継続、Argo CD Synced/Healthy。
- 保持変更後: `prometheus_tsdb_retention_limit_seconds=7776000`、`prometheus_tsdb_retention_limit_bytes=171798691840`、メモリ上限 4Gi、過去データが残っていること、収集とルール評価の継続。
- 初回の圧縮: 失敗 0、RSS 3GiB 以下、OOM 0。
- 継続観測: 使用量の増加、最古データの日数（約 30 日後に 90 日で頭打ち）、162 時間ブロックの圧縮。

## 中止・相談の条件

RSS 3GiB 超、OOM、容量不足、副本の不健全が出たら次へ進まず Owner に相談する。PVC は縮小できないため、戻す場合は保持設定だけを 60d / 100GB に戻す。

## 実施記録

- 2026-12-27 06:36 UTC: 直前の再測定（副本 2 つ healthy、余裕 golyat-1 USB SSD 349GB・golyat-4 201GB・golyat-3 USB SSD 398GB、RSS 7 日ピーク 1.96GiB、OOM 0）で条件を満たし、手順 1（#2225）を merge。06:39 UTC に PVC と Longhorn volume が 200Gi、副本 2 つ healthy、Pod の再起動なし。
- 手順 2（保持設定）はこの後の PR で行う。
