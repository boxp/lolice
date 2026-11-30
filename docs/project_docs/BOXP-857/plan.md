# BOXP-857: Hermes の自動配備と定期ジョブの重なりによる中断を防ぐ

背景: BOXP-854 の調査（2026-11-30 18:00 JST の夕方まとめ中断）。image-updater → Argo CD 自動同期で Pod が
`Recreate` され、終了猶予 30 秒・Hermes の `cron_drain_timeout` 既定 30 秒のため実行中の cron が SIGKILL された。

## 実際の定期枠と所要時間（2026-11 の executions.db、JST）

- 毎時 :00（入荷確認 0-1,9-23 時）、18:00 ×2、10:00、13:00、8:30、23:30、15 分毎（約 1 秒）
- 180 分間隔の Task Board 監視は毎回約 3 分ずれ、任意の時刻に走る
- 完了実績の最大所要: 朝レポート 370 秒、監視 319 秒、夕方まとめ 176 秒。開始は枠の約 50 秒後

## 選んだ最小策

停止時に実行中の cron を待つ時間を延ばす（時刻に依存せず全 job に効く）。

- hermes-agent コンテナ env: `HERMES_CRON_DRAIN_TIMEOUT=420`, `HERMES_RESTART_DRAIN_TIMEOUT=370`
  - Hermes v0.23.4 は cron の待ちを `min(cron_drain_timeout, restart_drain_timeout + 60 - 10)` に制限するため両方必要
  - config.yaml は PVC 上で bootstrap が書き換えないため env で指定（env が優先）
- Pod `terminationGracePeriodSeconds: 600`（watchdog 430 + cron ticker 待ち 65 + housekeeping 35 + 余裕）
- 停止処理中は scheduler が新しい cron を開始しない。仕事が無ければ即停止

不採用: Argo CD sync window（180 分間隔 job を外しきれず、配備も遅らせる）。

## 確認

- unit test `tests/hermes-agent/test_shutdown_drain.py`（期待値は仕様ノートから）
- 反映後: Pod の env / grace、次の自然な配備で `Shutdown drain: N in-flight cron job(s)` ログと executions.db に interrupted が出ないこと
- 緊急経路: `kubectl delete pod --grace-period=0 --force` は従来どおり

## 戻し方

この PR を revert（既定の 30 / 0 / 30 秒に戻る）。
