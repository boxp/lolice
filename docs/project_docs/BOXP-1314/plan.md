# BOXP-1314: 票別 Codex 消費の Astra 対応と、実測・推定の乖離の検知

仕様（現行）: Obsidian `Projects/model-usage-attribution/quota-estimate-spec.md`

## 原因
- `ai_ops_usage_v1`（Langfuse）には `gpt-6.3-astra` が記録されているが、`quota-coefficients.edn` の Codex 係数が sol/terra だけで、票別 SQL の `multiIf(..., 0)` により Astra が 0 % 扱いだった。
- 遡及: 12/19 00:00〜02:00 UTC（JST 09〜11 時）は実測 +9 pt に対し旧推定 0.36〜0.40 pt。BOXP-1285 の 12/17 13:30〜12/18 00:35 UTC は実測 +22 pt に対し旧推定 0.95〜1.04 pt。

## 変更
1. 係数: Codex 週枠を 12/12 06:00〜12/19 01:00 UTC の回帰（3/6/12h 区間・2 期間、リセット跨ぎ除外、Astra と Sol/Terra の 2 変数）で引き直し。Astra 0.115〜0.135、Sol/Terra 0.15〜0.31 %/百万トークン。週枠ごとに対象のモデル（提供元・型）・期間・出典を持たせる。
2. 画面: 対象で係数の無いモデルは NULL（「未推定」）にし 0 % にしない。表に「未推定のモデル」「未推定のトークン」。下段に自動検知の表とモデルの対応状況の表。
3. 収集: `quota_estimate.bb collect`（codex-cron の command job、10 分ごと、flock）が Grafana 経由で読むだけで、6h・1h 遅れの窓の推定・実測・判定（ok/under/over/reset/missing）・未推定のトークンを `ai-ops/quota-estimate.prom` へ。ai-ops-metrics exporter が配信。
4. 通知: `AiOpsQuotaEstimateDivergence` / `AiOpsQuotaModelUnestimated` / `AiOpsQuotaEstimateStale`（info、`notify_hermes="true"` の既存経路、for・keep_firing_for・Alertmanager の再送 6h で連発を防ぐ）。
5. TD-01: 係数表に無いモデルを混ぜた回帰試験（bb の単体試験・promtool・実 ClickHouse の合成行）と、導入時の確認手順（仕様 5 章）。

## 確認
- `bb tests/quota-estimate/quota-estimate-test.bb`、`scripts/ai-ops-dashboard/ticket-usage-test.sh`、promtool、`tests/workflows/test_ai_ops_metrics_quota_estimate.py`、`ticket-usage-live-check.sh`（実 Grafana）。
- 反映後: codex-cron に job を登録し、Prometheus の値・Grafana 実画面・検知と復旧（旧係数での遡及の判定、収集停止の検知）を確認。

Lean は使わない（窓ごとの入力→判定の関数で状態を引き継がない）。TLA+ も使わない（収集は flock で 1 つ、出力は置き換え、続いた時間と再送は Prometheus / Alertmanager）。
