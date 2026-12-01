# BOXP-873: 寝室の起床前暖房の設定温度を28℃にする

本人依頼（家経由）「朝の暖房は28度にしてほしい」。

## 変更
- `argoproj/hermes-agent/scripts/nature-remo/wakeup.edn` の `:aircon :heat :temp` を "22" → "28" にするだけ。
- 時刻（08:30 開始/09:00 起床）・曜日（毎日）・季節（月方式）・冷房 26℃・風量 auto・風向・Fan 手順・通知・停止の仕組み・cron job は変えない。
- 28 は許可リストの暖房温度（14〜30）に含まれる。

## 進め方
1. 現行仕様 vault `Projects/kohako-nature-remo/wakeup-spec.md` を 28℃ に更新し、変更の例を追加。
2. `tests/hermes-agent/nature-remo-wakeup-test.bb` の配備設定チェックを 28℃ に変え、配備設定の `plan`（送信なし）で冬=暖房28℃・夏=冷房26℃を確認するテストを追加（先に失敗を確認）。
3. wakeup.edn を変更して ALL PASS。
4. PR → CI/レビュー → マージ → ArgoCD 反映後、Pod で `plan`・`status`・`schedule` と jobs.json を読み戻して確認。手動 run・強制実行・`--execute`・job 追加はしない。

Lean / TLA+ は使わない: 設定値 1 つの変更で、状態・順序・並行の規則は変えていないため。
