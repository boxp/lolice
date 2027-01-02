# PVC の backup が無い・古い時の対応（BOXP-1522）

決まりと、PVC ごとの扱いは Obsidian の `Projects/codex-drive-backup/spec.md` §7。ここは警告を受けた時、PVC を足す時、世代から戻す時の手順だけを書く。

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
| PVC が `sd-data-mirror` | 写しの Job が失敗している。下の「sd-webui-data の写し」 |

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
   - 日次の job とラベルがまだ無い巻は、この時に足す。先に足すと、送っている間だけ巻がつながるので、その日の日次も動いてしまう。足しておけば、アプリが使い始めた日から日次になる。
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

## Drive の世代から戻す

中身を確かめる時も、データを無くした時も、始めは同じ。Drive の世代を別の名前の volume へ戻し、中身を確かめてから使う。

- 本番の巻には上書きしない。アプリを戻した巻に切り替える時は、先に本人に確かめる（切り替えそのものは、まだ試していない）。
- クラスタごと無くした時は、先に `codex-pack` を動かす。鍵は、本人の控えを Secret `drive-backup-restic` に入れ直す（コマンドは spec §6-5a の形で、名前だけ変える）。Drive の client と token は、同意ページで入れ直す。

1. 世代を選ぶ。PVC を消した後でも、日次の世代には PVC の名前が残っている。`-/-` と出るのは、止めているアプリを 1 回だけ backup した世代。

   ```sh
   kubectl -n longhorn-system get backups.longhorn.io -l backup-target=codex-drive -o json | jq -r '
     .items[] | select(.status.state == "Completed")
     | (.status.labels.KubernetesStatus // "{}" | fromjson) as $k
     | ["\($k.namespace // "-")/\($k.pvcName // "-")", .status.snapshotCreatedAt, .status.volumeSize, .status.url] | @tsv' | sort
   ```

2. 始めてよいかを見る。`codex-pack` が 1/1 で、次のコマンドが `true` を返し、進行中の backup が無いこと。戻し終わるまで、`codex-pack` を作り直す変更（`argoproj/codex-drive-backup/` の `target/` 以外）を merge しない。途中で作り直されると、復元は失敗する。

   ```sh
   kubectl -n longhorn-system get backuptargets.longhorn.io codex-drive -o jsonpath='{.status.available}'
   ```

3. `argoproj/codex-drive-backup/target/` に下の volume を足し、`kustomization.yaml` に載せる。名前は `tests/codex-drive-backup/codex-pack-test.bb` の `isolated-restores` にも足す。

   ```yaml
   apiVersion: longhorn.io/v1beta2
   kind: Volume
   metadata:
     name: <元と違う名前>
     namespace: longhorn-system
   spec:
     fromBackup: "<1 の 4 列目>"
     backupTargetName: codex-drive
     size: "<1 の 3 列目>"
     numberOfReplicas: 1
     diskSelector:
       - usb-ssd
     frontend: blockdev
     accessMode: rwo
     dataEngine: v1
   ```

4. 終わるのを待つ。`restoreRequired` が `false`、`reason` が空、`state` が `detached` になれば終わり。速さは 1 秒に 6〜10 MB（12/31 の実測: loki 6.5 GB が 19 分、prometheus 81 GB が 2 時間 13 分）。
   - 何巻を同時に戻しても、合計は 1 秒に約 10 MB で頭打ちになる。時間は「戻す量 × 1.5 ÷ 10 MB/s」で見込む（1/1 の実測: 13 巻、合計 78 GB が 3 時間 14 分。同じ塊を取り直すので、Drive から取った量は 110 GB）。
   - 同時に戻るのは、1 ノードにつき 5 巻まで。残りは `restoreRequired` が `true` のまま順番を待つ。エラーではない。

   ```sh
   kubectl -n longhorn-system get volumes.longhorn.io <名前> -o json | jq '{restoreRequired: .status.restoreRequired, state: .status.state, restore: (.status.conditions[] | select(.type == "Restore") | {status, reason, message})}'
   ```

5. PV と PVC を手で書いて付け、中身を確かめる。`volumeHandle` は戻した volume の名前、`storageClassName` は `longhorn-static`。実例は、ファイルを照らす形が lolice#2368、アプリに読ませて本番の数と比べる形が lolice#2334 と lolice#2343、13 巻（postgres・clickhouse・minio・grafana を含む）を 1 つの Pod で調べる形が lolice#2365。
   - 検査の Pod のログは Loki で見る。Pod が Running になるまで届かないので、init コンテナが動いている間は空に見える。失敗ではない。
6. 確かめ終わったら、足した物を Git から外す。volume も一緒に消える。Drive の世代は残る。

| 巻 | 戻した後に気をつけること |
|---|---|
| `storage-loki-0` | 起動した直後は、控えの前の約 2 時間の行が検索に出ない。`POST /flush` を 1 回呼ぶと出る |
| `sd-data-mirror` | 元の場所へ戻す手順は、下の「元が無くなった時に戻す」 |

## sd-webui-data の写し（sd-data-mirror）

`stable-diffusion/sd-webui-data`（ComfyUI と SD.Next のデータ）は golyat-4 のディスクの上のフォルダで、Longhorn の巻ではない。そこで、取り直せない物を毎日 PVC `sd-data-mirror` へ写し、そちらを backup する。写さないのは大きいモデルだけ（spec §7-6b）。

- 07:30 UTC: CronJob `sd-data-mirror` が写す。
- 08:30 UTC: 日次 `drive-sd-data` が backup する。写しに失敗した日は巻が外れるので、backup も動かない。

`KubeJobFailed`（Job の名前が `sd-data-mirror-` で始まる）か、`sd-data-mirror` の `PvcBackupMissing` が出たら、ログの `reason` を見る。失敗した Job は 1 日で消える。その後は Loki で見る。

```sh
kubectl -n stable-diffusion logs -l app=sd-data-mirror --prefix --tail=20
# Loki: {namespace="stable-diffusion", pod=~"sd-data-mirror-.*"} |= "MIRROR"
```

| `reason` | 意味 | すること |
|---|---|---|
| `too-late` | 08:25 UTC までに終わらなかった | 1 日だけなら待つ。次の日は、写し終えた物を飛ばして続きから始まる。2 日続いたら、増えた量と golyat-4 の混み具合を見る |
| `no-space` | 写し先の空きが足りない（`need` が要る量、`usable` が空き。写した後に 1 GiB 残す） | `argoproj/stable-diffusion/data-mirror.yaml` の PVC を大きくする。`tests/stable-diffusion/data-mirror-test.bb` の値も直す |
| `source-shrunk` | 元のファイルが、前回の半分より少ない（`files` が今回、`previous` が前回） | 消したのが意図どおりかを本人に確かめる。意図どおりなら、同じファイルの CronJob の `env` に `ALLOW_FILES_DOWN_TO`（値は今回の数）を足す。1 回成功したら外す |
| `source-empty` | 元が空 | ディスクの入れ替えや mount の失敗を疑い、golyat-4 の `/mnt/ssd` を見る。写しと世代は、そのまま残っている |
| `io` | 読めない・書けない（`dir` が置き場、`cause` が種類） | golyat-4 のディスクのエラーと、写し先の volume の状態（`degraded`・`faulted`）を見る |
| `unexpected` | 上のどれでもない | `cause` を見て、`data-mirror.clj` を直す |

### 元が無くなった時に戻す

1. Drive の世代を、別名の volume へ戻す（上の「Drive の世代から戻す」）。PVC `sd-data-mirror` が無事なら、それを使ってよい。
2. その巻を付けた Pod で `bb data-mirror.clj verify <巻の場所>` を動かし、`VERIFY state=ok` を確かめる。`reason=no-manifest` なら写しの途中の世代なので、1 つ前の世代を使う。
3. 空の置き場へ戻す。root と、`CHOWN`・`FOWNER`・`DAC_OVERRIDE` の権限が要る。写しのファイルの持ち主は root なので、一覧を見て元の持ち主と権限に付け直す。

   ```sh
   FROM=/mirror TO=/restore  # 戻した巻と、空の置き場
   cp -a "$FROM/data/." "$TO/"
   bb -e '
   (load-file "/app/data-mirror.clj")
   (let [[from to] *command-line-args*
         sh babashka.process/shell]
     (doseq [{:keys [type mode uid gid path]} (vals (data-mirror/read-rows (str from "/manifest.tsv")))
             :let [f (str to "/" path)]]
       (sh "chown" "-h" (str uid ":" gid) "--" f)
       (when-not (= "l" type) (sh "chmod" (format "%o" mode) "--" f))))' "$FROM" "$TO"
   ```

4. 大きいモデルは写していない。`not-copied.tsv` に名前・大きさ・sha256 があるので、配布元から取り直し、`sha256sum` で照らす。

## 例外を書く・消す

`argoproj/prometheus-operator/pvc-backup-coverage-rules.yaml` の `pvc_backup:exemption:until_seconds` に 1 件足す。値は期限の UNIX 秒（`date -u -d 2027-01-14 +%s`）。

| reason | 使う時 |
|---|---|
| `first-backup-pending` | 日次は付けた。初回の backup を待っている |
| `owner-decision` | 本人の判断を待っている |
| `no-drive-route` | この経路では backup できない |
| `stopped` | アプリを止めていて、止めた後の状態は backup 済み |
| `mirrored` | 中身を別の PVC へ毎日写し、そちらを backup している。写し先の PVC が無くなると効かない |

`tests/pvc-backup-coverage-rules.test.yaml` に例外の一覧と期限の検査がある。例外を変えたら、一緒に直す。例外に入れても、backup が Error になった時の警告（`CodexDriveVolumeBackupError`）は止まらない。
