# BOXP-1274　Manifest Validation の段階移行

今回の PR で並走を開始し、観測後に対象ごとに移行または切戻しの PR を出す。起点は main への反映時刻。期限だけで旧検査を削除しない。

|対象|今回の変更|判定|
|---|---|---|
|Grafana|同じ render と既存の判定関数で datasource と mute を Docker でも実行。DB を保持して再起動まで確認|14日間。片方でも不一致なら直ちに Docker 側を中止。両方の一致実績を確認してから kind 側を置換。移行後に本番 Grafana の起動失敗があれば戻す|
|起動条件|静的テスト一覧をローカル action へ分離。workflow の単体テストだけの変更も通常の全件実行から除外。実行用スクリプトと workflow 自体は従来どおり|14日間。detect ログの BOXP-1274 と変更一覧を照合し、省略対象のある PR を記録。従来 workflow 本体に書いていた一覧の変更は旧条件相当として区別。後続修正・障害と突合し、見逃し1件で戻す|
|Studio|対象 PR で render-check.sh を static-policy からも実行|7日間の一致実績を確認してから kind 側を置換。不一致や比較不足なら残す|
|Hermes|マスクと本文・委譲の期待値を同期単体テストへ移動|実 ConfigMap、権限、Pod セキュリティ、鍵なしから後入れ、再起動なしの送信と sink 停止時の継続は kind 必須のまま|

## 判定の記録

- 2026-12-22 Studio: 7日間（12/15 15:33:57 UTC から）の並走 12 試行がすべて成功一致、不一致 0。実 CI に負例が無いため、同じ変異 5 種（Service の選択、PVC の方式、build 不能、ServiceAccount、通信許可の port）を旧経路（chainsaw v0.2.15 --no-cluster）と新経路へ与え、5 種とも両方が同じ箇所で失敗し、変異なしは両方成功した。検査本体は `tests/kohako-studio/` へ移し、kind 側の suite を撤去した。起動する変更範囲は移行前と同じ。戻す時はこの変更を revert する。
- 2026-12-29 Grafana: 14日間（12/15 15:33:57 UTC から）の並走 142 試行で datasource・mute の両方が成功一致、不一致 0。kind が準備段階で失敗して旧検査が走らなかった試行は数えていない。実 CI に負例が無いため、同じ変異 8 種（datasource 3、mute 5）を使い捨ての kind と Docker へ与え、8 種とも両方が同じ理由で失敗し、変異なしは両方成功した。検査本体は `tests/prometheus-operator/` へ移し、kind 側の 2 suite と kubectl を使う部分を撤去した。起動する変更範囲は移行前と同じ。移行後に本番 Grafana の起動失敗があれば、この変更を revert する。
- 2026-12-29 起動条件: 14日間、旧条件なら走った PR を後続の修正・障害と照合し、省略による見逃し 0。絞り込みを確定し、detect の記録用の表示を外した。以後に見逃しが見つかれば revert する。

## 観測方法

導入 PR で両経路の起動と必須チェックを確認する。以後は Task Board の Waiting で定期確認し、7日・14日の判断を別々に行う。PR 番号、head SHA、run ID と attempt を揃え、Actions の jobs とログから旧 chainsaw の各テスト、新しい Docker の各 matrix、Studio render trial（移行後は Studio render check）の結果を記録する。並走は終わったため、この節は判定に使った方法の記録。別 suite の失敗、準備失敗、未実行、中断は一致に数えない。失敗は双方のログから原因と検出対象を記録する。

実行時間は開始から完了、追加待ちは対象検査群の完了と他の必須前段 job の最終完了との差の正の部分。static-policy 内の時間は step と job を分け、重複加算しない。status-check 成功後2分以内の merge 件数も併記し、実際の merge 待ちへの影響を区別する。旧条件での仮想所要時間は実測に含めない。移行後も status-check の集約、失敗・取消の伝播、Renovate の検査を確認する。
