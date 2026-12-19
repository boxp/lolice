# BOXP-1317: Task Board 通知の Codex キャッシュ共有（plan）

## 目的
Hermes の Task Board 通知（Webhook）1 件ごとに約 3.7 万トークンがキャッシュ外になる消費を、現行モデル・通知の中身・頻度・即時性を変えずに減らす。

## 原因（調査結果）
- Hermes v1.0.0 は Codex の `prompt_cache_key` と `session_id` / `x-client-request-id` ヘッダを物理セッション ID から作る。Webhook は配信ごとに新しいセッションなので、system prompt・道具・skill 本文が同一でも毎回別バケットになり、1 回目の呼び出しが全量キャッシュ外になる。
- 実測（7 日、Langfuse の本文なし view）: 通知 180 ターンの 1 回目がキャッシュに当たった割合 0%（前の通知から 5 分以内が 17%、30 分以内が 62% あるのに）。

## 変更
- 新しい plugin `boxp-prompt-cache`（Hermes 公式の `llm_request` middleware）。platform=webhook かつ provider=openai-codex の要求だけ、上の 3 値を「system prompt（Codex 経路では input 先頭の developer メッセージ）と道具定義のハッシュ」に置き換える。本文・会話記録・Hermes のセッション ID・配信・重複判定は変えない。失敗時は要求を変えない。
- スイッチ `BOXP_WEBHOOK_SHARED_PROMPT_CACHE`（gateway コンテナの環境変数、ちょうど `true` で動作）。戻すときは `false` にする PR。
- bootstrap で plugin を配置・有効化（既存 plugin と同じ手順）。

## 検証
- 仕様（vault `Projects/hermes-webhook-prompt-cache/spec.md`）の例 1〜11 をテストに（実装前に失敗を確認）。
- 上流 v1.0.0 の実コード（Codex 経路の要求生成→middleware 連鎖→送信前検査）で、2 件の通知が同じキー・ヘッダになり、家の会話は不変、差分はキーとヘッダだけであることを確認。
- 配備後: 実通知で 1 回目のキャッシュ当たり・キャッシュ外入力/件・件数・遅延・漏れ/重複を基準と比較（`measure/` のスクリプト）。改悪時はスイッチを false。

## 範囲外
cron（3 時間ごとで保持時間を超える見込み、次の段階で不要処理を調べる）、家の会話、skill 本文の短縮、モデル・圧縮設定の変更。

## Lean / TLA+
使わない。1 要求→1 要求の関数で状態・順序の決まりが無い。並行する通知が同じキーを使っても中身と会話記録は別のまま。
