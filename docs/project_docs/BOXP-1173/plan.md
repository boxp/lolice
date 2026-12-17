# BOXP-1173: Longhorn の残る 3 巻を既存の暗号化 Google Drive バックアップへ移す（案A）

仕様の正本: Obsidian `Projects/codex-drive-backup/spec.md` §6（設計の元は `Projects/longhorn-gdrive-test/all-volumes-drive-migration-BOXP-1145.md`）。

## 方針

- 対象は S3（BackupTarget `default`）へ日次バックアップしている 3 巻だけ。稼働中の `codex-drive`（アダプタ `codex-pack`、既存の暗号鍵と Drive 保存先）を共用する。
- 変えるのは各巻の `spec.backupTargetName` 1 項目（ServerSideApply の部分マニフェスト、`Prune=false,Delete=false`）。1 巻 1 PR。
- 順番: ark-server-data-claim → etcd-snapshots → hermes-agent-data。
- 各巻で「trim と重ならない日次 2 回成功 ＋ 隔離復元と fsck ＋ codex-workspace の日次に退行なし」を確かめてから次へ。
- 不合格なら次へ進まず、その巻の値を `default` に戻して S3 日次の復帰を確かめる。
- etcd・hermes の前に E1（鍵の入れ直し手順と実証）、etcd の前に E2（etcd の別経路の確認）。

## 変えないもの

アダプタ・鍵と導出規則・Drive の保存先・BackupTarget（`codex-drive`・`default`・試験用）・RecurringJob（時刻・保持数）・StorageClass・S3 の世代とバケットと資格情報・codex-workspace-home の設定・バックアップの無い 17 巻。

## PR の刻み

1. ark の切替（この PR）
2. ark の隔離復元 → 読取検査 → 片付け
3. etcd-snapshots の切替 → 復元確認
4. hermes-agent-data の切替 → 復元確認

## etcd の検証用資源の片付け（2026-12-14、2 段）

- 前提: etcd-snapshots は Drive確定（仕様 §6-8 12/14）。
- 段 1（この PR）: 隔離復元 Volume `etcd-drive-verify-1`、静的 PV/PVC、Job `etcd-drive-verify-1-check`、NetworkPolicy、検査 ConfigMap、本番側 Job `etcd-snapshots-list-1` と NetworkPolicy・ConfigMap を Git から外す（Argo CD の prune で消える）。`etcd-list/` は空の kustomization にし、Application `codex-drive-backup-etcd-list` は残す。`etcd-files.sh` は `scripts/` へ移してテストと一緒に残す。
- 段 2（この PR、2026-12-14）: 段 1 の反映後に Application `codex-drive-backup-etcd-list` の管理資源が 0 件・ns etcd-snapshots に Job/NetworkPolicy/検査 ConfigMap が無いのを kubectl で確かめたうえで、Application と `etcd-list/` を外す（`argocd-prune-allow: Application/argocd/codex-drive-backup-etcd-list`）。
- 触らない: 本番の etcd volume と部分マニフェスト、Deployment `etcd-snapshot-store`・PVC、Drive と S3 の世代、復元鍵、アダプタ `codex-pack`（生成マニフェストの Deployment は main と同一）。
- Lean・TLA+ は使わない（ファイルを外すだけ。順序は prune-guard と merge 条件で守る）。

## merge の条件

03:45〜22:00 UTC、かつ対象巻の backup に InProgress が無いことを kubectl で確かめてから。

## E1: 鍵の入れ直し手順と検査 Job（2026-12-10 追記）

仕様の正本は Obsidian `Projects/codex-drive-backup/spec.md` §6-5a。

- 本人の操作は 2 つだけ: 控えの K を別名の Secret `drive-backup-restic-e1`（ns `codex-drive-backup`）に入れる／結果のあとで消す。K の値は担当に渡らない。
- 検査 Job `codex-drive-e1-check-1` は、その Secret だけから §5-2 の規則で鍵を導出し、Drive 上の Longhorn の置き場を読むだけで確かめる（名前の復号 → codex と ark の `volume.cfg` → 索引とブロック 1 個の sha256）。クラスタ内の `drive-backup-restic` もアダプタも使わない。
- merge は本人が Secret を作ったと知らせてから、03:45〜22:00 UTC、ark の初回 Drive 日次（12/11 02:00 UTC）のあと。
- Lean・TLA+ は使わない（1 回きりの読むだけの入出力。スタブ rclone の直接テストと、実 rclone crypt をローカルのディレクトリに向けた確認）。

## 2 巻目 etcd-snapshots の切替（2026-12-12）

- 前提: ark は Drive確定（12/11・12/12 の日次、12/11 世代の隔離復元と fsck）。E1 合格（lolice#1825 の検査 Job、`code=done`）。
- E2（Longhorn と別経路の etcd の写し）は未確認のまま。2026-12-12 の本人判断で切替の条件にしない（合格とは扱わない）。
- 変更: `target/volume-etcd-snapshots.yaml`（`spec.backupTargetName: codex-drive` だけ）と、警告 `CodexDriveVolumeBackupError` の対象に etcd の volume を追加。
- 切戻しの基準: S3 の 12/12 世代 `backup-0d9fafd25e5d4c07`。
- 復元確認: 隔離 volume `etcd-drive-verify-1` の fsck ＋ ファイル一覧と sha256 を本番 PVC と比較（仕様 §6-4d）。

## 3 巻目 hermes-agent-data の切替（2026-12-14）

- 前提: etcd-snapshots は Drive確定（12/13・12/14 の日次、12/13 世代の隔離復元・fsck・全 28 ファイルの sha256 が本番と一致）。E1 合格。E2 は未確認のまま（本人判断で条件にしない）。
- 変更: `target/volume-hermes-agent-data.yaml`（`spec.backupTargetName: codex-drive` だけ）と、警告 `CodexDriveVolumeBackupError` の対象に hermes の volume を追加。
- 切戻しの基準: S3 の 12/14 世代 `backup-6a1fe28cf66a48f7`。
- 復元確認: 隔離 volume `hermes-drive-verify-1` の fsck ＋ 使用 inode 数・使用量の比較（稼働中の巻なのでファイル単位では比べない。仕様 §6-4e）。
- Lean・TLA+ は使わない（ark・etcd と同じ形の部分マニフェストと規則の対象追加）。

## hermes の検証用資源の片付け（2026-12-16、仕様 §6-4e-3）

- hermes-agent-data は Drive確定（12/15・12/16 の日次、12/15 世代の隔離復元・fsck clean・使用 inode 数と使用量が本番と合う）。これで 3 巻とも合格。
- 外すもの: Volume `hermes-drive-verify-1`、静的 PV/PVC、fsck Job、NetworkPolicy、検査 ConfigMap、renovate.json の除外 1 行。
- 残すもの: 本番 4 巻の部分マニフェスト（宛先 `codex-drive`）、BackupTarget、Drive と S3 の世代、復元鍵、アダプタ、警告規則、`scripts/verify-fsck.sh` とテスト。
- 未確認のまま: E2（Longhorn と別経路の etcd の写し）、hermes の SQLite `PRAGMA integrity_check`（未実施）。

## 計画書 §7 の残りの追加確認（2026-12-16、仕様 §6-4f）

- 受入条件は計画書 §7 の検査への合格だが、ark のセーブの更新時刻、etcd の `etcdutl snapshot status`、hermes の SQLite `integrity_check` が未実施だった。片付けた復元 volume をもう一度、12/16 の Drive 世代から別名で作って確かめる。
- PR 1: 隔離復元 volume 3 つ（`target/s7-verify-volumes.yaml`）。PR 2: 検査 Job 3 つ（復元完了後に merge）。合格後に片付け PR。
- 本番の volume・PVC・宛先・アダプタは変えない。Lean・TLA+ は使わない（1 回限りの読むだけの検査）。

### 追加の診断（2026-12-16、仕様 §6-4f-2）

- 1 回目の結果: ark は合格。etcd は終了コード 0 だがログが Loki に届かず `totalKey` を読めていない。hermes は `backups/pre-v0.22.5-20261026T080624Z/state.db`（10/26 の更新前の退避コピー。稼働中の DB ではない）が `integrity_check` で `ng`。
- 追加する 1 回限りの Job: 復元側でその 1 個の sha256 と指摘の種類別の数、本番側（PVC は読取専用）で同じファイルの sha256、etcd の読み直し。sha256 が同じなら復元は正しく、`ng` は元のファイルの状態。違えば hermes を不合格として `default` に戻す。
- Lean・TLA+ は使わない（1 回限りの読むだけの検査）。

### 残りの診断（2026-12-16、仕様 §6-4f-3）

- 本番側の照合 Job は ns hermes-agent の PodSecurity（baseline）に `DAC_READ_SEARCH` を拒まれて動かなかった。権限を足さず、ファイルの持ち主 uid 1000 で読む `hermes-backup-db-hash-2` に替える。namespace の設定は変えない。
- 復元コピーの稼働中 DB（`state.db`）も `integrity_check` が ng だったので、同じスクリプトで種類分けする Job を足す。
- どちらも読むだけの 1 回限り。結果を記録したら検証用の資源と一緒に外す。Lean・TLA+ は使わない。

### 追加確認の資源の片付け（2026-12-16、仕様 §6-4g）

- 10/26 の退避コピーは本番と復元側の sha256 が一致（復元は正しく、`ng` は本番の元ファイルの状態）。
- merge の前提: 復元した `state.db` の種類分けの結果を仕様 §6-8 に書いた後。`messages_fts_trigram` 以外の指摘があれば merge せず、復元コピーを残して調べる。
- 外すもの: 隔離復元 volume 3 つ、静的 PV/PVC 3 組、検査・診断の Job 6 つ、NetworkPolicy、スクリプトの ConfigMap 2 つ、ns hermes-agent の照合 Job と NetworkPolicy、renovate.json の除外 4 行。
- 残すもの: 本番 4 巻の部分マニフェスト（宛先 `codex-drive`）、BackupTarget、Drive と S3 の世代、復元鍵、アダプタ、警告規則、`scripts/s7-*` と動作テスト、hermes の PVC と中の DB。
- Lean・TLA+ は使わない（ファイルを外すだけ）。
