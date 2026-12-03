# BOXP-924: DORA を Kubernetes 外の配信へ広げ、定期レビューで詰まりを見つける

仕様の正本: Obsidian `Projects/lolice-dora-metrics/delivery-spec.md`（Argo CD 側は同じ場所の `spec.md`、変えない）。

1. `lolice.dora` の判定を再利用し、製品（app）・配信先（target）・段階（stage）ごとの系列 `delivery_dora_*` を出す。既存の `lolice_dora_*` は変えない。
2. 最初の対象は hitohako-gbc の本人限定試遊。配信の正本は boxp/arch の Deploy Hitohako GBC Play の `live: bundle` 行。本番は配信経路なし（unobserved）。
3. 収集は codex-workspace の cron（command、agent なし）が `delivery_metrics.bb collect` を毎時動かし、`ai-ops/delivery.prom` を ai-ops-metrics sidecar が出す。monitoring の収集器に GitHub 認証は足さない。
4. 工程別の時間（`delivery_diag_*`）は DORA と分け、CI の queue / run / 配備待ちを区別する。
5. 週次の `weekly-stale-pr-audit` から `delivery_metrics.bb review` を 1 回動かす。起票はせず、意味のある所見だけ通知する。

権限・課金・監視の通知・Cloudflare Access は変えない。Lean / TLA+ は使わない（入力と出力の関数で、並行する書き手がない）。
