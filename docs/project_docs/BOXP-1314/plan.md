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

## 追補（2 回目の run、レビュー所見と TD-01）

- 係数表に gpt-6.2-sol が漏れていた（回帰では Sol/Terra 群に含めていた、14 日で 691M トークン）→ 同じ係数を追加。利用可能モデルとの照合で検出。
- 票別の推定: 係数のある対象行が無く未推定の行がある集まりは NULL（同じ票の Claude の 0 で Codex の未推定を 0 % に見せない）。
- 記録の欠け表に「モデル名なし・提供元不明の呼び出し」を追加。
- TD-01: runner・委譲の定義から利用可能モデルを読み、係数（推定あり/未推定/観測なし）と直近 24 時間の記録有無を `ai_quota_available_model` で出し、画面「利用可能なモデルの対応状況」に表示。使われていない未推定モデルは通知しない（週枠を減らさない）。
- Lean・TLA+ は使わない（入力 → 出力の関数、状態の引き継ぎ・交錯なし）。

## 追補（反映後の実画面確認から）

- 比較表・使用率の推移に Gemini の枠が名前なし（「記録なし」・NaN）の行として混ざっていた → 実測の系列を推定のある 3 週枠に絞る。
- 自動検知で、係数のある対象モデルが窓に無く未推定だけのとき推定 0 % と出ていた → 推定を出さず画面は「未推定」（判定は推定 0 で under / unestimated_model）。
- 票別 SQL でモデル名なしの Codex 行が未推定に数えられていた → 欠測を未推定・対象外より先に判定（収集の classify と同じ順）。
- 経路ごとの対応差は CI（係数表からの生成と再生成差分・写しの一致・全モデル名が SQL にあること）で検出する。
