# BOXP-1218: コハコの Hermes 既定モデルを GPT-6.3 Astra へ切り替える（lolice 側）

## 目的（TD-01、本人訂正 2026-12-12）
本番の既定（gpt-6.2-sol）を変えずに検証用会話の別 session で 6.2 Sol と 6.3 Astra を同じ条件・既存サブスクだけで比べ、
会話・ツールの品質と利用枠の消費がおおむね同等以上と根拠をもって言えた時だけ既定を 6.3 Astra へ切り替える、としていた。
→ 2026-12-13 本人の最新承認で、比較の結果を待たず切り替えることになった（下の「merge の条件」）。

## これまで
- arch#16716 / lolice#1871: 検証用会話でモデル別の session を選べる入口（配備済み、一覧外は 400）。
- 比較（2026-12-13）: 会話 39 件×2 モデル、全件 done・失敗 0、6.3 Astra は断られない。品質はおおむね同等以上。
  週枠（Codex 7d、整数 %）は 30 発言ずつでは動かず、A/S 交互の長い実測で判断する。

## この変更（PR）
- `argoproj/hermes-agent/deployment.yaml` の起動時処理 PYMODEL の値だけ: REVISION `BOXP-1218-astra-20261213`、FROM `gpt-6.2-sol`、TO `gpt-6.3-astra`。
  処理（決まり 1〜7）は変えない。本人が後で `/model … --global` で選び直した値は上書きしない。
- 仕様: vault `Projects/kohako-opus-migration/default-model-spec.md`「BOXP-1218: 6.3 Astra への切り替え」（例 13〜17）。
  テストは例から書き、値を替える前に失敗することを確認した。6.1→6.2 の例 1〜12 は同じ処理に旧い値を入れて引き続き確かめる。
- Lean/TLA+: 付けない（印と default の 1 入力 1 出力で、順番・並行に依る決まりが無い）。

## merge の条件（2026-12-13 本人の最新承認で変更）
本人が kohako-home 経由で「週枠比較の結果を待たず切り替える」と承認した（TD-01 更新）。週枠比較の完了・同等性判定は切替条件にしない。
通常の CI・レビュー（runner の gate）を通ったら merge する。枠の同等性は**未確認**のまま配備し、配備後は通常利用で
`ai_subscription_window_used_percent{provider="codex"}` と Langfuse の hermes llm-call を観測する。

## 比較の取得済み結果（打ち切り時点、保全先 /home/boxp/verification-artifacts/BOXP-1218/）
- 品質: 会話 39 件×2 モデル、全件 done・失敗 0。6.3 Astra はおおむね同等以上（side-by-side.md）。検証用会話は tool 不可のため、道具は「断る・できないと言う」扱いまでしか比べていない。
- 週枠の刻み間（1% 上がるまでの発言数）: Astra W0=230・A1=100、Sol S1=170・S2 は 187 発言でも未刻み（打ち切り）。
  検証 session は履歴が伸び続け（Astra 側が長い）、同時刻の他の利用（Hermes の他経路・task-board の Codex）も区間で 2 倍以上違うため、モデル間の倍率は決められない（quota-tick/）。

## 配備後の確認
起動 log `default model gpt-6.2-sol -> gpt-6.3-astra`、Pod の config.yaml の model.default、既定を使う処理（家の会話・通知返信・既定の cron）の実モデル、
明示指定の cron・補助モデル・承認境界が不変であること。退行時は REVISION `BOXP-1218-astra-rollback` で FROM/TO を入れ替えて戻す（例 17）。
