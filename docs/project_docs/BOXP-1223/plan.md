# BOXP-1223: Longhorn の旧 Drive 試験環境を本番バックアップに触れず撤去する

本人承認（kohako-home 経由）: BOXP-1066 で保全していた旧 Drive 試験専用の Application
`longhorn-gdrive-test` と `longhorn-gdrive-test-target`、およびその専用資源を撤去する。
本番 Drive バックアップ（BOXP-1078: `codex-drive-backup` / BackupTarget `codex-drive`）は独立経路で、変更しない。

## 現状（2026-12-13 調査）

- `longhorn-gdrive-test` は Sync=Unknown / Degraded。完了済み Job `boxp1095-d2` の server-side diff が
  不変フィールドで失敗している（ComparisonError）。これが ArgoCDApplicationSyncUnknown の原因。
- 本番 `codex-drive-backup` は名前空間・SecretStore（remoteNamespace=codex-drive-backup）・OAuth・復元鍵とも独立。
  Git 上の参照はコメントと、`tests/codex-drive-backup/codex-pack-test.bb` の pack-s3.clj バイト一致比較だけ。
- 試験側の BackupVolume は `boxp891-c1-src-27d8c37d`（b1 = Backup `backup-3ba3fd6b60ae433a`、Completed）だけ。
  `gdrive-pack-1091` / `gdrive-pack-1102` には BackupVolume がない。boxp* の Volume/PV/PVC は残っていない。

## Longhorn v1.12.2 の削除時の挙動（ソース確認）

- BackupTarget に DeletionTimestamp が付くと `cleanUpAllBackupRelatedResources` が配下の BackupVolume に
  `longhorn.io/delete-custom-resource-only` ラベルを付けて CR だけを消す。
- Backup CR は ownerReference（BackupVolume）で GC される。backup_controller は BackupTarget が削除中・不在
  なら `isBackupTargetAvailable=false` でリモート削除をしない。
- 削除の webhook が拒むのは default BackupTarget と DR ボリュームがある場合だけ（どちらも該当なし）。
- よって Drive 上の b1 の実体（`gd:boxp891-longhorn-test/boxp891`）は消えない。名前空間側の中継が先に消えても
  BackupTarget が available でなくなるだけで、同じくリモートは消さない。

## 手順（BOXP-1066 compare と同じ段階撤去）

1. PR1: 両 Application の参照先を空の kustomization（`retired/`、`target-retired/`）に替え、`allowEmpty: true`。
   `CreateNamespace=true` は外す（残すと空の名前空間を作り直す）。finalizer は付けない。
   子の自動 prune で名前空間 `longhorn-gdrive-test` と試験専用 BackupTarget 3 件・認証資源を消す。
2. 反映後に読み戻す: 両 Application の status.resources 0 件・Synced、名前空間不在、試験 BackupTarget 3 件と
   BackupVolume/Backup CR の消滅、default / codex-drive の BackupTarget が AVAILABLE、本番 Backup の健全性。
3. PR2: 親 kustomization から 2 つの Application を外し（`argocd-prune-allow`、形 2）、空ディレクトリを消す。
   Application 不在・再作成なしを確認する。

## 撤去で失われるもの・b1 の再構成情報

- 消える: 試験 OAuth の Secret `rclone-drive-client` / `rclone-drive-token`（Git 非管理）、中継鍵
  `rclone-relay-key`、BOXP-1102 試験暗号鍵 `boxp1102-crypt-key/salt`、b1 の BackupVolume/Backup CR。
- 残る: Drive 上の b1 実体、BOXP-1091/1102 の合成試験データ（Drive 上）、マニフェスト・スクリプト（Git）。
- b1 を復元するには: 同じ試験 OAuth クライアント（drive.file はそのクライアントが作ったファイルしか見えない）で
  再同意し、`rclone serve s3 gd:boxp891-longhorn-test`（bucket `boxp891`）の中継を立て、
  BackupTarget `s3://boxp891@us-east-1/` を作り直す。Longhorn が同期で BackupVolume/Backup CR を取り込み直す。
  BOXP-1102 の暗号化試験データは鍵が消えるので復元できない（合成データで本番影響なし）。

## 範囲外

- `codex-drive-backup` / `codex-drive`、本番 OAuth・復元鍵、本番 Drive / S3 世代、共有資源は変更しない。
- arch の Cloudflare Access / DNS / tunnel ingress（`longhorn_gdrive_test.tf`、共有の `tunnel.tf`）は本票では触らない。
- テストが読むマニフェスト・スクリプト（`argoproj/longhorn-gdrive-test/` 配下、`tests/longhorn-gdrive-test/`）は残す。
- 強制同期・finalizer の強制除去・権限追加はしない。

## 仕様駆動について

設定（GitOps マニフェスト）の撤去だけで、新しい振る舞いや状態機械の規則を足さないため、Lean / TLA+ /
新規テストは作らない。検証は prune-guard を含む既存 CI と、反映後の本番読み戻しで行う。

## PR1（#1877）反映後の読み戻し（2026-12-13 02:03 UTC）

- 両 Application: finalizer なし、status.resources 0 件、Synced / Healthy（revision 903232e9）。
- 名前空間 `longhorn-gdrive-test`: 不在。
- 試験 BackupTarget 3 件、BackupVolume `boxp891-c1-src-27d8c37d`、Backup CR `backup-3ba3fd6b60ae433a`: 消滅。
  longhorn-manager のログ（Loki、01:50–02:05 UTC）は BackupTarget の finalizer 処理と BackupVolume の更新競合の
  再試行だけで、b1 のリモート削除を示す行はない。
- `default` / `codex-drive` の BackupTarget: AVAILABLE=true。
- CD-01 の条件を満たしたので PR2（親から外す）へ進む。

## PR2

- 親 `argoproj/kustomization.yaml` から 2 行を外し、`application.yaml` / `target-application.yaml` /
  `retired/` / `target-retired/` を消す。親の prune 対象は finalizer なしの Application 2 件だけ（形 2）。
- テストが読む他のマニフェスト・スクリプトは残す（範囲外参照）。
