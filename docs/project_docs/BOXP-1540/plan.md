# BOXP-1540: AWS の費用の取得を週 2 回にし、更新の途絶と費用の増加を知らせる

決まりと例の正本: Obsidian `Projects/aws-ai-agent-cost-readonly-role/README.md` の「取得の間隔と警告の決まり」。
背景: Cost Explorer は 1 リクエストごとに課金される。取得を毎日から月・木 23:00 UTC の週 2 回に減らす（boxp/arch 側）。

## このリポジトリで変えること

| 対象 | 変更 |
|---|---|
| `argoproj/prometheus-operator/aws-cost-rules.yaml` | 更新の途絶を 36 時間（info、記録だけ）から 5 日（warning、通知あり）へ。`AwsCostIncreased` を 2 種（サービスごと、月末予測）追加 |
| `argoproj/prometheus-operator/external-secret-alertmanager.yaml` | `component="aws-cost"` の warning を Hermes（家・Telegram）へも送る経路。メールは今までの warning の経路のまま |
| `argoproj/prometheus-operator/README.md` | 値の読み方（週 2 回、5 日、手元の月末予測、警告） |

配信（`aws-cost/server.py`）は変えない。月末予測の上下の幅がなくなっても、今のコードはその系列を出さないだけで動く。

## しきい値（仮）

- サービスごと: 直近 7 日の平均日額が、その前の 7 日より 30 日分で 1 USD 以上、かつ 2 割以上高い。税は除く。
- 月末予測: 先月の合計より 2 USD 以上、かつ 2 割以上高い。1 週間ごとの比較では見えない、ゆっくりした増加のため。
- 更新の途絶: 最後の取得から 5 日。取得の間隔は 3 日か 4 日なので、1 回の失敗で知らせる。

本番の過去の値で同じ式を評価し、実際に増えた時期だけで鳴ることを確かめた。金額はこの公開リポジトリに書かない。

## 反映の順番

1. arch の週 2 回化。
2. BOXP-1535 の手元の月末予測が、定期取得で本番に出たことを確かめる。
3. この変更と、使わなくなった権限 `ce:GetCostForecast` の削除（arch）をマージする。2 より先にこの変更を入れると、二重計上された古い予測で `month_forecast` が誤って鳴る。権限は、前の取得方法へ戻すときに要るので 2 まで残す。

戻し方: この変更を revert する。取得や保存の形は変えていない。

## Lean・TLA+

使わない。警告の条件は取得済みの値から毎回計算し直すもので、自前の状態や順番に依る決まりがない。仕様の例を promtool のテストにした。
