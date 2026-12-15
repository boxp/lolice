# BOXP-1156: 必須レビューの安全判定停止をモデル別に数えて通知する（INC-14 AI-2）

仕様（正本）: vault `Projects/codex-review-refusal-monitoring/spec.md`

## 方針

1. 仕様 note に指標名・label（model/result/window のみ）・アラート条件・例・モデル切替の観察と戻しの基準を先に書く。
2. テストを先に書き、実装前に失敗することを確かめる。
   - `tests/workflows/test_ai_ops_metrics_review_refusal.py`（仕様の例 1〜11）
   - `argoproj/prometheus-operator/tests/codex-review-refusal-rules.test.yaml`（promtool。発火・5 分の for・10 分の keep_firing_for・Pod の重なり・観測不能・比の記録規則）
3. 実装
   - `argoproj/codex-workspace/ai-ops-metrics/server.py` に `review_refusal_metrics`（runner の `codex-review-*-usage.jsonl` を 60 秒ごとに走査。直近 8 日に更新のあった票・run だけ）
   - `argoproj/prometheus-operator/codex-review-refusal-rules.yaml`（`CodexReviewProviderRefusalSpread`・`CodexReviewRefusalObservationUnavailable`・比の記録規則）
4. 配備後、Grafana 経由で Prometheus から `codex_review_attempts` などが読めることを確かめる（本番で失敗は起こさない）。

## 依存

- 入力の `model`・`review_failure_code` は BOXP-1155（AI-1、boxp/arch の runner）が足す。項目名は BOXP-1155 の Conditions に取り決めとして登録した。AI-1 の配備前は `model="unknown"`・失敗は `other_failure`。

## Lean / TLA+

使わない。窓の中の行を列挙値で分けて別々の PR を数える純粋な関数と、Prometheus の閾値 1 つで、時系列の振る舞いは promtool の規則テストで確かめる。

## 追補: #1803 のレビュー P2 2 件の修正

- 読む範囲の票・run ディレクトリや usage ファイルを読めなかったとき（走査中に消えたものを除く）は `codex_review_usage_scan_ok 0` にする。一部の数え漏れを 0 件と読まないため。
- `other` は上限超過のまとめ先として予約し、入力の `model="other"` は `invalid` にする。
- 仕様 note の例 12〜14 を先に追加し、テストが実装前に失敗することを確認してから直した。Lean/TLA+ は不要（入出力が決まる計数関数で、直接テストで足りる）。

## 追補 2: #1804 のレビュー P2 1 件の修正

- 票ディレクトリの run 一覧を作るとき、run ごとの状態確認を run 単位の例外処理に移す。1 つの run が走査中に消えても（または読めなくても）同じ票のほかの run を読み飛ばさない。消えただけなら `scan_ok 1`、読めなければ `scan_ok 0`。
- 仕様 note の例 15 を先に追加し、テストが実装前に失敗することを確認してから直した。Lean/TLA+ は不要（同上）。
