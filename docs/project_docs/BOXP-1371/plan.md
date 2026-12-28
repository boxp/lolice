# BOXP-1371 Opus・Sonnet 5.6 の週枠換算と、モデル更新時の係数確認・再評価予約

現行仕様: Obsidian `Projects/model-usage-attribution/quota-estimate-spec.md` 5-3。

1. 係数表 `scripts/ai-ops-dashboard/quota-coefficients.edn` を、実測由来（`:coef`）・暫定（`:provisional`）・期間限定の倍率（`:promotions`）・伏せ字の別名（`:aliases`）・再評価の予約（`:reevaluate`）に分ける。収集・画面・通知は同じ表と同じ展開関数を使う。
2. Opus 5.6 は Opus 5.5 と公式単価が全種別同額なので、同じ係数を暫定で使う。Sonnet 5.6 は同じ family に実測係数が無く、別 family の価格比は週枠の実測と合わない（Fable/Opus は価格で約 3 倍、実測で約 8 倍）ため未推定のまま再評価を予約する。
3. 2026 年末の 2 倍（2026-12-21T19:00Z〜2027-01-04T00:00Z）は記録の時刻ごとに掛け、終端で自動的に戻る。適用は実測で未確認なので下限だけに掛ける。係数を求めた期間と重なるときは CI で止める。
4. 使えるモデルの一覧（model-catalog.edn を含む）にあり、実測係数も予約も無いモデルは、使われる前に `AiOpsQuotaModelUnreserved` で知らせる。arch の CI でも catalog の変更時に同じ検査をする（lolice → arch の順に merge）。
5. 反映後に実際の指標・画面・ルールを確かめる。切り戻しはこの変更の revert（収集の状態ファイルは旧版でも読める）。
6. 実測が 2 日以上たまったら再評価し、実測係数を入れて暫定を消す。
7. 2026-12-25 の再評価（仕様 5-5）: 年末倍率は適用を確認したので `:confirmed`、Opus 5.6 は倍率を除いた実測由来の係数へ替え、暫定と予約を外す。他のモデルと期間が違うため根拠を `:coef-basis` に持たせ、二重補正を CI で検査する。倍率終了（2027-01-04T00:00Z）後の実測で通常係数を確かめる。
