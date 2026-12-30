# PVC の backup が無い・古い時の対応（BOXP-1522）

決まりと、PVC ごとの扱いは Obsidian の `Projects/codex-drive-backup/spec.md` §7。ここは警告を受けた時と、PVC を足す時の手順だけを書く。

## 決まり（要点）

- PVC はどれも、24 時間ごとに暗号化した Google Drive（BackupTarget `codex-drive`）へ backup する。保持は 3 世代。
- 対象にしない PVC は、例外として理由と期限を書く。期限を過ぎた例外は効かなくなり、警告が出る。

## PvcBackupMissing

最後の backup から（一度も無ければ PVC を作ってから）30 時間を超えた。警告文の PVC について、どれに当たるかを見る。

```sh
# PVC → PV → Longhorn の volume（手で作った PV では名前が違う）
PV=$(kubectl -n <namespace> get pvc <pvc> -o jsonpath='{.spec.volumeName}')
VOL=$(kubectl get pv "$PV" -o jsonpath='{.spec.csi.volumeHandle}')
# 宛先・日次のラベル・状態・最後の backup
kubectl -n longhorn-system get volumes.longhorn.io "$VOL" -o json | jq '{target: .spec.backupTargetName, labels: (.metadata.labels // {} | with_entries(select(.key | test("recurring-job")))), state: .status.state, lastBackupAt: .status.lastBackupAt}'
# その volume の backup
kubectl -n longhorn-system get backups.longhorn.io -l backup-volume="$VOL"
```

| 見えたもの | すること |
|---|---|
| `recurring-job.longhorn.io/` の backup 用ラベルが無い | 日次の付け忘れ。下の「PVC を日次に入れる」 |
| ラベルはあるが `state` が `detached` | アプリが止まっている。日次は attached の巻だけに動く。下の「アプリを止めている間」 |
| ラベルも attached もそろっている | 日次が動いていない。`CodexDrivePackUnavailable` が出ていないか、BackupTarget `codex-drive` が available か、`longhorn-system` の CronJob（job と同じ名前）の結果を見る |
| `VOL` が空 | Longhorn の巻ではない。この経路では backup できない。例外を書き、本人に扱いを確かめる |

やってはいけないこと: 既存の backup を消す、アプリを止める・再起動する。どれもこの警告の対応には要らない。

## PvcBackupMetricsAbsent

判定に使う値が消えていて、backup の無い PVC があっても気付けない。`LonghornMetricsAbsent` が一緒に出ていないか、kube-state-metrics が動いているか、Longhorn か kube-state-metrics の更新で値の名前が変わっていないかを見る。

## PVC を日次に入れる

始める前に、巻の中に残してある控えを見る。日次と 00:00 UTC の trim で、前からの控えは消える。残したい控えがあれば、先に本人に確かめる。

```sh
kubectl -n longhorn-system get snapshots.longhorn.io -o json | jq -r --arg v "$VOL" '.items[] | select(.spec.volume == $v) | .metadata.name'
```

1. `argoproj/longhorn/recurring-jobs.yaml` に RecurringJob を 1 つ足す（巻ごとに 1 つ。`drive-loki` などと同じ形）。`tests/longhorn/recurring-schedule-test.bb` の一覧にも足す。
   - 12/29 に退避した 13 巻（BOXP-1528）は 10:00 UTC で、`recurring-jobs-drive-1000.yaml` と `tests/longhorn/daily-1000-test.bb` に分けてある。
2. 1 が反映されてから、`argoproj/codex-drive-backup/target/` に volume の部分マニフェストを足す（`backupTargetName: codex-drive` と、job の名前のラベル）。
   - Volume を別の Argo CD アプリが持っている巻（palserver の 2 巻）は、そのアプリの `volume.yaml` に書き足す。同じ Volume を 2 つのアプリに入れない。
   - merge は 03:45〜22:00 UTC。進行中の backup が無い時だけ。
3. 初回の backup が Completed になったら、`pvc-backup-coverage-rules.yaml` に例外があれば消す。

日次をやめて戻す時は、ラベルを外し、`backupTargetName` を `default` と書く。行を消すと空の宛先になり、Longhorn が受け付けない。

volume を作り直すと名前が変わり、部分マニフェストは古い名前を指したままになる。その時は `PvcBackupMissing` が出るので、2 をやり直す。

## アプリを止めている間

日次は動かない（Longhorn の設定 `allow-recurring-job-while-volume-detached` は false のまま）。最後の日次から止めるまでの変更は、どこにも backup されていない。

1. 止めた後の状態を 1 回だけ backup する。`argoproj/codex-drive-backup/target/` に `once-<名前>.yaml` を足し、下の形で Snapshot と Backup を 1 つずつ書く。`tests/longhorn/one-time-backup-test.bb` の一覧にも足す。
   - Longhorn が巻を一時的に node へつなぎ、控えを取り、前回の世代との差を送り、終わると切り離す。アプリは起動しない。
   - merge の条件は、日次を足す時と同じ（03:45〜22:00 UTC、進行中の backup が無い、`codex-pack` が 1/1）。巻の宛先が先に `codex-drive` になっていること。
   - 今ある控えの後に書込みが無ければ（Engine の `volume-head` の大きさが 0）、Snapshot は置かない。その控えの名前を Backup の `snapshotName` に書く。
2. Backup が Completed になり、巻が `detached` に戻ったら、ファイルを Git から外す（世代と控えは残る）。
3. `pvc-backup-coverage-rules.yaml` に `reason: stopped` の例外を足す。ark の例と同じく、Pod が PVC を使い始めたら効かなくなる書き方にする。

```yaml
apiVersion: longhorn.io/v1beta2
kind: Snapshot
metadata:
  name: <控えの名前>
  namespace: longhorn-system
  annotations:
    argocd.argoproj.io/sync-wave: "0"
    argocd.argoproj.io/sync-options: Prune=false,Delete=false
    argocd.argoproj.io/compare-options: IgnoreExtraneous
spec:
  volume: <volume の名前>
  createSnapshot: true
---
apiVersion: longhorn.io/v1beta2
kind: Backup
metadata:
  name: backup-<0-9a-f の 16 文字>
  namespace: longhorn-system
  labels:
    backup-target: codex-drive
    backup-volume: <volume の名前>
  annotations:
    argocd.argoproj.io/sync-wave: "1"
    argocd.argoproj.io/sync-options: Prune=false,Delete=false
    argocd.argoproj.io/compare-options: IgnoreExtraneous
spec:
  snapshotName: <控えの名前>
  backupMode: incremental
  backupBlockSize: "2097152"  # 巻の spec.backupBlockSize と同じ値
  labels:
    purpose: <何のための backup か>
```

## 例外を書く・消す

`argoproj/prometheus-operator/pvc-backup-coverage-rules.yaml` の `pvc_backup:exemption:until_seconds` に 1 件足す。値は期限の UNIX 秒（`date -u -d 2027-01-14 +%s`）。

| reason | 使う時 |
|---|---|
| `first-backup-pending` | 日次は付けた。初回の backup を待っている |
| `owner-decision` | 本人の判断を待っている |
| `no-drive-route` | この経路では backup できない |
| `stopped` | アプリを止めていて、止めた後の状態は backup 済み |

`tests/pvc-backup-coverage-rules.test.yaml` に例外の一覧と期限の検査がある。例外を変えたら、一緒に直す。例外に入れても、backup が Error になった時の警告（`CodexDriveVolumeBackupError`）は止まらない。
