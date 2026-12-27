# BOXP-1459: Hermes 補助判定のモデル別メトリクス

1. **常設の計測と可視化（この PR）**: observer が `post_auxiliary_call` と smart 承認の hook から、本文も ID もない記録を作る。
   ai-ops-metrics が `ai_aux_*` を出し、`/d/hermes-aux-models/` で現行モデル・Clef 2・Jev を同じ項目で見る。
2. **候補の実測経路の確認**: 鍵の用意（本人の判断）後、無害な固定例 3 件で Clef 2・Jev の記録から画面までを確かめる。
   鍵は専用 namespace `argoproj/aux-eval` の中継 Pod（候補ごとに 1 つ、63 件まで）だけが持つ。Workspace の SA はそこへ exec できない。
   Clef 2 のトークンは arch で発行し 2027-01-10 に失効。Jev の鍵は本人が SSM に登録し、そのあとで `jev.yaml` を載せる。測定後に撤去する。
3. **比較**: 2 が両候補で済んでから、同じ正解付き合成例で判定だけを比べる。コマンドは実行しない。承認・拒否・cron の経路は変えない。

決まりの正本は vault `Projects/hermes-aux-model-metrics/spec.md`。Lean・TLA+ は使わない（並行した要求ではモデルの割り当てを諦める決まりで、
順序に頼る性質がないため。例 10〜12 を直接テストする）。
