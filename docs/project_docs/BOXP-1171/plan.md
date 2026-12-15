# BOXP-1171: Longhorn の filesystem-trim と日次バックアップの開始時刻を入れ替える

## 目的
本人依頼。trim を 09:00 JST（00:00 UTC）、日次 backup を 11:00 JST（02:00 UTC）へ単純に入れ替える。条件分岐や新規オーケストレーションは足さない。

## 変更前の本番（2026-12-09 16:3x UTC に kubectl get で確認）
| 種類 | 名前 | cron (UTC) | 管理 | 備考 |
|---|---|---|---|---|
| backup | c-08g9xo / c-23g44s / c-6f1lrg / c-m5t8nb / c-qli558 / c-sony3u / c-u66405 / c-wn61bh / c-xru6q2 | 0 0 * * * | UI 作成（Git 外） | retain 3〜30、groups 空、12/9 実績 00:00〜00:28 |
| snapshot-cleanup | snapshot-cleanup | 30 1 * * * | Git | 据え置き |
| CronJob | filesystem-trim-label-sync | 50 1 * * * | Git | trim の 10 分前 |
| filesystem-trim | filesystem-trim | 0 2 * * * | Git | default グループ、12/9 実績 02:00〜02:05 |

## 変更
- `filesystem-trim` の cron を `0 0 * * *` に（対象・方式・Setting は不変）。
- backup 9 件を現行 spec のまま `recurring-jobs.yaml` へ取り込み、cron だけ `0 2 * * *` に。
  retain / concurrency / groups / labels / parameters / 名前は変えない（保存先はボリュームの backupTargetName で決まり不変）。
  `Prune=false,Delete=false` を付け、Argo から消えないようにする（RecurringJob 削除はボリュームの紐付けラベルを外すため）。
- `filesystem-trim-label-sync` を `50 23 * * *`（trim の 10 分前）に。
- snapshot-cleanup（01:30 UTC）は時刻依存が無いので据え置き。
- 静的テスト `tests/longhorn/recurring-schedule-test.bb`（期待値はチケットと変更前の本番値から）。

## 移行日の二重・欠落
- 02:30〜23:40 UTC に反映: 当日は backup 00:00・trim 02:00 で済み、翌日から trim 00:00・backup 02:00。二重・欠落なし。
- 00:00〜02:xx UTC に反映すると backup が二重（世代が 1 つ早く押し出される）、trim が欠落するので避ける。
- merge は 02:30〜23:40 UTC かつ backup に InProgress が無いことを kubectl で確認してから（BOXP-1078 CD-15 の 03:45〜22:00 UTC も守る）。

## 競合
- BOXP-1078 の隔離復元 codex-drive-verify-2（定期ジョブなし、副本 1）は対象外のまま。復元中でも RecurringJob の時刻変更は影響しない。
- 世代保持: backup が 2 時間遅くなるだけなので、既存世代（例: 12/9 Drive 世代）の押し出しは遅くなる方向で早まらない。

## 確認
- merge 後: Argo Synced、RecurringJob と Longhorn の CronJob の schedule、label-sync の schedule。
- 初回: 23:50 label-sync → 00:00 trim（完了時刻）→ 02:00 backup 9 件（成功・重複なし・codex-workspace-home は増分・転送量を 12/9 と比較）。

## 仕様・モデル
構成値（cron）の変更のみで、状態遷移の規則を新たに持たないため Lean / TLA+ は使わない。テストはチケットと変更前の本番値から期待値を取る静的検査のみ。
