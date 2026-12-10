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

## merge の条件

03:45〜22:00 UTC、かつ対象巻の backup に InProgress が無いことを kubectl で確かめてから。
