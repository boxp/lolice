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

# 第2段階（2026-12-20）

## 第1段階の実測（配備後 24 時間、実通知 20 件、Hermes の会話台帳の数値列）
- キャッシュ外入力/件: 直前 24 時間 46.9k・7 日 49.7k → 44.0k。1 回目が当たったのは 13/20。漏れ・重複 0、遅延 p50 は 61 秒で同じ。
- 当たっても 7,936 トークン（system prompt＋道具）で止まる。skill 本文（11.2 万文字、通知間で同一）がイベント文と 1 つの user メッセージで、GPT-5.6 以降のキャッシュはメッセージの終わりでしか合わないため。

## 変更
- `boxp-prompt-cache` 0.2.0: skill 本文を文字を変えずに 2 つ目の developer メッセージとして送り、イベント文は user メッセージに残す。別スイッチ `BOXP_WEBHOOK_SKILL_AS_DEVELOPER`（`false` で第1段階へ戻る）。
- 最初の定型文の直前で切るので、外から来るイベント文は developer 側へ入らない。
- 公式の `prompt_cache_breakpoint` は、ChatGPT 経路が拒否した報告（openai/codex#51353）があるので使わない。
- `boxp-langfuse-observer`: キャッシュ分を二重に引いていたトークン記録を直す（`prompt_tokens` があればそこから引く）。配備後は Hermes のキャッシュ外入力の表示が増えるが、消費が増えたのではなく正しい値になるだけ。

## 検証
- 仕様の例 12〜18 と数え方の例をテストにし、実装前の失敗を確認。
- 稼働中と同じ v1.0.0 の実コードと実通知 5 件で、先頭 2 メッセージが完全に同じ、文章の連結が元と一致、差分は input・キー・ヘッダだけ。
- 配備後: 実通知で 1 回目のキャッシュ読込、キャッシュ外/件、遅延、漏れ・重複、通知の扱いを比べる。悪ければ第2段階のスイッチだけ戻す。

Lean / TLA+: 使わない（1 要求→1 要求の関数で、状態も順序の決まりも無い）。
