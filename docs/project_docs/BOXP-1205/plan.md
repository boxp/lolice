# BOXP-1205: INC-16 再発防止 — 家の会話で Hermes 圧縮の再掲ずれ警告を検知して通知

仕様: Obsidian BOXP vault `Projects/kohako-home/compression-anchor-alert-spec.md`（current）

## 背景

- INC-16: Hermes（上流 v1.0.0、無改造）が家の会話を文脈圧縮した直後、「進行中の依頼」の再掲に本人の依頼ではない行が入り、別の依頼向けの返答が本人に返った。
- そのとき Hermes は `WARNING agent.conversation_compression_reply_anchor: ... (session=kohako-web-…)` を出していたが、誰も見ていなかった。
- Loki の 30 日分で 7 回（11-16、11-28 ×2、12-04、12-11、12-12 ×2）、すべて家の会話 session。Langfuse で本文が読めた 4 回はすべて返答が直前の依頼からずれていた（残り 3 回は本文が withheld で未確認）。

## 方針

BOXP-799（KohakoHermesToolsetsWarning）と同じ経路を使う。

1. Loki ruler（`argoproj/loki/resources/rules-configmap.yaml`）にアラート `KohakoHermesCompressionReplyAnchor` を足す。
   - `{namespace="hermes-agent", container="hermes-agent"}` の reply_anchor 警告のうち session が `kohako-web-` で始まる行。
   - session 名の先頭で `conversation`（home / evenai / telop / reply / drill）に分け、直近 15 分に 1 行以上で発火。
   - ラベル・注記に session 名・会話本文を載せない。drill（訓練）は件名に【訓練】。
2. Alertmanager（`argoproj/prometheus-operator/external-secret-alertmanager.yaml`）に `component="kohako-reply-anchor"` の経路を足し、
   Hermes（家と Telegram、LLM なし）へ解除なしで送る（`HermesNoResolved`）。`continue: true` でメールの Warning にも届く。
3. 自動で会話を切り替える・再送するなどの処置は入れない。

## 確認

- `tests/loki-rules/kohako-reply-anchor-test.bb`（CI: `.github/workflows/loki-rules-test.yaml`）:
  本番と同じ Loki 3.4.2 を docker で起動し、仕様の具体例の行を push して、ruler の発火・種類・15 分の窓・対象外の行・注記の中身を確かめる。
  Alertmanager 0.34.1 の `amtool config routes test` で経路（HermesNoResolved + Warning）と既存経路が変わらないことを確かめる。
  実装前に失敗（ルール・経路なし）、実装後に全件成功を確認済み。
- 本番 Loki（Grafana 経由・読み取り）で同じ式を 30 日分に流し、実際の 7 回がすべて `home` で検出され、ほかは 0 件。
- 配備後の訓練: 一時 Job `argoproj/hermes-agent/job-boxp-1205-reply-anchor-drill.yaml` が 5 分後に訓練の行（session `kohako-web-drill-1205`）を 1 行出す。
  期待: `KohakoHermesCompressionReplyAnchor{conversation="drill"}` が発火 → Hermes（家・Telegram）に【訓練】の通知 1 通・メール 1 通、15 分後に消える（解除通知は Hermes に出ない）。確認後に次の PR で Job を消す。

## Lean / TLA+

- Lean は適用しない: ログ 1 行 → 種類の入力→出力の分類と、窓つき件数のしきい値だけで、どの順序でも成り立つべき状態機械の規則がない。
- TLA+ も使わない: 並行・再試行の規則がなく、まとめ・重複抑止は Alertmanager の既存の仕組みに任せる。

## 既知の限界

- Hermes の通知整形は静音時間（02:00–09:00 JST）に critical 以外を出さないので、その時間の警告はメールだけ届く。
- 上流が警告の文言・書式を変えると検知できない。Loki・Alloy の欠測中も検知できない。

## 訓練の結果（2026-12-12）

- #1862 を merge（2cee1c82）。Loki ruler が KohakoHermesCompressionReplyAnchor を読み込み（health=ok）。
- 14:42:33Z 訓練行 → 14:42:50Z 発火 {conversation=drill}、Alertmanager の receivers=[HermesNoResolved, Warning] → 14:43:20Z Hermes が家の受信箱へ【訓練】通知を配送（webhook 成功 1・失敗 0）。session 名・会話本文は通知に含まれない。
- 確認が済んだので訓練 Job を削除する（本 PR）。
