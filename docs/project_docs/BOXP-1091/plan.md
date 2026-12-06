# BOXP-1091: 案D（Longhorn の差分 backup を Drive 向けパックに束ねる）の隔離検証

現行仕様: Obsidian `Projects/longhorn-gdrive-test/spec.md` §7（この plan は票ごとの記録で、現行仕様ではない）。
発端: `Projects/longhorn-gdrive-test/codex-workspace-gdrive-speedup-rethink-BOXP-1059.md` の案D。

## 目的

Longhorn 標準の snapshot と差分 backup（Longhorn 自身が volume を読む）を使い、backup 用の PVC 複製も本番 PVC を別 Job が掴むことも無く、Drive への転送・完全復元・中断後の再開・複数世代の保全が成り立つかを、合成データと既存の隔離検証枠だけで確かめる。

## 方式

- 試験専用 BackupTarget `gdrive-pack-1091` → S3 アダプタ `pack-s3`（ns `longhorn-gdrive-test`）→ `rclone rcd`（同じ Pod、127.0.0.1）→ Drive `gd:boxp891-longhorn-test/boxp1091-pack`。
- アダプタは 2 MiB ブロックを 64 MiB パック＋idx へ束ね、メタ（cfg・lock）はそのまま置く。完成版 backup cfg はブロックが全部 Drive で確定してからしか書かない（コミットの関門）。再起動時は Drive の idx だけから索引を作り直す。世代削除後は生きた割合 50% 未満のパックを詰め直す。
- 権限の追加なし: 試験 Job は既存 SA `capacity-test`・既存 NetworkPolicy、アダプタは既存の Drive 認証と S3 鍵、BackupTarget の資格情報は既存 SecretStore から。

## 段階

1. **この PR（1 段目）**: アダプタ（Deployment・Service・NetworkPolicy）と BackupTarget を配備。merge 後、アダプタが Drive の空フォルダで boot し、BackupTarget が available になることを読み取りで確かめる。試験 Job `pack/job.yaml` はまだ kustomization に入れない。
2. **2 段目（別 PR）**: 試験 Job `boxp1091-d1` を足す（日次帯 23:45〜03:45 UTC の外、本番 S3 backup・codex-drive-backup の Job が走っていないことを確かめてから merge）。
3. 結果を spec §7.9 と票に記録。片付け（試験資源・Drive フォルダ）は Job の最後と後続 PR。

## 検証

- `tests/longhorn-gdrive-test/pack-s3-test.bb`: 1 操作ずつ（キー判定・索引の作り直し・消した記録・boot の片付け・圧縮の選び方・一覧・SigV4 は AWS 文書の例・関門）。
- `tests/longhorn-gdrive-test/d1-test.bb`: 試験 Job の純関数（名前の制限・時間帯・再開判定・判定）。
- `tests/longhorn-gdrive-test/pack-s3-tla/`: TLA+（R1〜R3、パックの並行上げ・関門・消した記録の後書き・圧縮・停止と復帰の割り込み）。手動実行。
- `tests/longhorn-gdrive-test/pack-s3-e2e/`: 本物の Longhorn backupstore（e14d5880 = longhorn-engine v1.12.2）の S3 ドライバでアダプタへ full→中断（kill）→再開→差分 2 世代→状態全損→復元→世代削除・圧縮→残り世代の復元→全削除を流す。手動（docker）。2026-12-06 PASS、最後に保存先 0 ファイル。

## 守ること

- 本番 PVC・本番 S3・Longhorn 全体設定・既存中継 `rclone-s3`・`gdrive-test-891`・`b1`・codex-drive-backup は変えない。
- Drive の試験データは `b1` と合わせて 45 GB 以内（本試験の見込み 約 1.1 GB）。

## 2 段目（試験 Job boxp1091-d1 の有効化）

- 1 段目 #1766 merge 後、pack-s3 の boot/ready（PACK-EVENT、http403/429/5xx=0）と BackupTarget `gdrive-pack-1091` available=true を確認済み（2026-12-06 15:44 UTC）。
- 本 PR は `pack/job.yaml` を kustomization に足すだけ。merge は CD-01 に従い 23:45〜03:45 UTC の外で、本番 S3 backup の InProgress と codex-drive-backup Job 実行が無いことを kubectl で確かめてから行う。
- 変更は設定 1 行のみで新しい振る舞いは無いため、Lean/TLA+ の追加はしない（TLA+ は 1 段目 PackS3.tla で中断・再開・世代削除を検査済み）。
