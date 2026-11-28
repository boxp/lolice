# BOXP-785: lolice の障害対応を自動起票から復旧・再発防止まで整備する

仕様（現行）: Obsidian `Projects/lolice-incident-recovery/spec.md` 7〜10 章。運用手順: `Incidents/Runbooks/incident-auto-filing-and-followup.md`。土台は BOXP-769（障害記録と DORA の復旧時間）。

## 方針

1. 入口は 2 つで、どちらも同じ CLI（`scripts/incident/incident.bb auto-open`）を呼ぶ。LLM は起動しない。
   - runner 側: codex-workspace Pod のサイドカー `incident-watch`（`incident_watch.bb`）。runner の新規着手ガード（空き 8GiB 未満 / 空き inode 3% 未満）と同じ条件が 5 回続いたら起票。
   - Hermes 側: 既存の Alertmanager → Hermes 受信 script（`alertmanager_relay.clj`）。label `auto_incident="true"` の発生中アラートで起票。runner が止まっていても動く。
2. 重複防止: 同じ `dedupe_key` の未解消の記録に合流。二つの vault（Obsidian Sync でつながる別 PVC）が同期前に別々に起票した場合は、次の検知で早い方へ決定的にまとめる。番号は workspace が偶数、Hermes が奇数。
3. 容量の警告（soft 段階・使用率アラート）には `auto_incident` を付けず、起票しない。
4. 起票の失敗: Hermes は通知文に失敗を出す。サイドカーは状態ファイル → `lolice_incident_watch_*` → `LoliceIncidentAutoFileFailing`。入口によらず「機能停止のアラートが出ているのに未解消の記録が無い」を `LoliceIncidentMissingForOutage` で突合。
5. 起票後: `ack` → `recover` → `confirm` → `postmortem` → `action add/done/verify/drop` → `close` を CLI に足し、止まっている段階を `lolice_incident_followup_*` と催促のアラートで出す。
6. 訓練: 期限つきのファイル → `lolice_incident_drill_active` → `LoliceIncidentDrill`（info、合成事例）で、本番の障害を起こさずに Hermes 側の経路を通す。

## やらないこと

障害を理由にした無人の本番操作（削除・拡張・再起動）、解消の確認や `close` の自動化、本番障害の注入、新しい権限・課金・外部送信先、既存アラートの抑制、DORA の分類（原因 = 配備か）の自動決定。

## 検証

- 仕様の例から書いたテスト: `tests/incident/incident-auto-test.bb`（二つの一時 vault と模擬同期で操作の並びを長さ 3 まで列挙）、`tests/hermes-agent/alertmanager-relay-incident-test.bb`、`tests/workflows/test_ai_ops_metrics_incidents.py`、`argoproj/prometheus-operator/tests/lolice-incident-rules.test.yaml`。
- Lean は適用しない（1 件にまとまるかは外部の同期の仕方に依るため。仕様 10 章）。
- 配備後、仕様 7.5 の訓練で 起票 → 合流 → 初動 → 復旧確認 → ポストモーテム → 再発防止 → 完了 を合成事例で通す。

## 注意

codex-workspace（サイドカー追加・server.py）と hermes-agent（受信 script・CLI 配布）の変更は、それぞれ Pod の再作成を伴う。配備用の CLI の写し（`argoproj/*/incident/`）は kustomize が app の外を読めないためで、CI が正本との一致を確かめる。
