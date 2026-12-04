# BOXP-1030: codex-workspace の再起動から作業再開までを短縮する

## 測定定義

旧 runner の `prepared shutdown for owner ...` → 新 runner の最初の `started N new ticket(s)`（Loki、task-board-runner）。内訳は kube-state-metrics（`kube_pod_deletion_timestamp` / `kube_pod_created` / `kube_pod_status_ready_time`）、kubelet イベント（attach・pull）、containerStatuses の `startedAt`。

## 基準（2026-12-04 10:23 の配備、合計 15分14秒）

| 工程 | 時間 | 原因 |
| --- | --- | --- |
| 旧 Pod 停止 | 60秒 | runner 自体は7秒で停止。ai-ops-metrics / task-board-dashboard（python PID 1）と obsidian-task-board-draft（bash PID 1）が SIGTERM を無視し grace 満了の SIGKILL 待ち（cadvisor `container_last_seen` で2回とも同じ3コンテナ） |
| volume attach | 29秒 | golyat-4 の CPU request 96% で golyat-3 へ移動、Longhorn detach 待ち |
| 他イメージの pull 待ち | 9分58秒 | 同ノードで vrchat-unity 9.3GB を取得中、kubelet の直列 pull |
| 本体イメージ pull | 3分1秒 | 3.9GB、移動先ノードにキャッシュなし |
| sidecar 順次起動 | 約1分 | `Always` の照会 約1.2秒×12、dind の pull |
| runner 起動→初 run | 7秒 | |

直近4日 53 回の Pod 作成→Ready: p50 42秒 / p90 222秒 / 最大 1149秒（キャッシュあり 30〜45秒、新イメージ 175〜260秒、外れ値は pull 競合）。

## 変更

1. sync-wave -1 の prepull DaemonSet（amd64 全ノード、maxUnavailable 100%）で、旧 Pod 停止前に新イメージを取得。
2. SIGTERM を無視していた3コンテナに終了処理。
3. codex-workspace イメージのコンテナを `IfNotPresent`。

対象外: ストレージ移行・バックアップ方式変更、runner の中断・再開ロジック（変更なし）。

## 確認

- 試験: `tests/codex-workspace/test_restart_path.py`（仕様 R1〜R6、変更前に全件失敗を確認）。
- 試験 R5a: draft watcher は TERM 時に実行中の import を完了させてから終わる（変更前に失敗を確認）。
- 配備後: 同じ定義で全体と内訳を再測定し、中断 run の `interrupted` 記録・lock 引き継ぎ・二重 run なしを Loki とチケット Notes で確認。
  - 再開時刻は `started N new ticket(s)` の集計ログではなく、新 Pod で最初に実際に開始した run（チケット Notes の `started from` 記録）の時刻を使う。
  - 停止区間は削除要求時刻とコンテナの最終終了時刻で測る（`kube_pod_deletion_timestamp` は猶予期限なので停止完了として使わない）。
  - マージ直後の初回配備で止まるのは対策前の旧 Pod なので、停止短縮（R5）の判定は対策済み Pod が止まる次の配備で行う。計測ごとに止まった側 Pod の template revision を記録する。
