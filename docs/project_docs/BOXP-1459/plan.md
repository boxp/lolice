# BOXP-1459: Hermes 補助判定のモデル別メトリクス

1. **常設の計測と可視化（この PR）**: observer が `post_auxiliary_call` と smart 承認の hook から、本文も ID もない記録を作る。
   ai-ops-metrics が `ai_aux_*` を出し、`/d/hermes-aux-models/` で現行モデル・Clef 2・Jev を同じ項目で見る。
2. **候補の実測経路の確認**: 鍵の用意（本人の判断）後、無害な固定例 3 件で Clef 2・Jev の記録から画面までを確かめる。
   鍵は専用 namespace `argoproj/aux-eval` の中継 Pod（候補ごとに 1 つ、63 件まで）だけが持つ。Workspace の SA はそこへ exec できない。
   Clef 2 のトークンは arch で発行し 2027-01-10 に失効。Jev の鍵は本人が SSM に登録済みで、`jev.yaml` を載せた。測定後に撤去する。
3. **比較**: 2 が両候補で済んでから、同じ正解付き合成例で判定だけを比べる。コマンドは実行しない。承認・拒否・cron の経路は変えない。
4. **片付け**: 比較の実測が済んだら、中継・ExternalSecret・namespace を消す（1 段目: `argoproj/aux-eval` を空にして prune、
   2 段目: 消滅を確かめてからディレクトリと Application を削除）。1 段目の後に arch で Clef 2 のトークンと SSM を消す。Jev の鍵と SSM は本人が消す。
   計測・画面・評価の道具は残す。道具から Clef 2 と Jev への実送信はできなくする。

決まりの正本は vault `Projects/hermes-aux-model-metrics/spec.md`。Lean・TLA+ は使わない（並行した要求ではモデルの割り当てを諦める決まりで、
順序に頼る性質がないため。例 10〜12 を直接テストする）。

結果（2026-12-27）: 比較は済み、どちらの候補も採用しない。1 段目の反映で namespace `aux-eval` の消滅を、arch の apply で Clef 2 のトークンと SSM の
`2 destroyed` を確かめたので、2 段目で `argoproj/aux-eval` を消した。
