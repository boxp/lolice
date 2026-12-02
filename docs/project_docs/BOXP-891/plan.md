# BOXP-891: Longhorn → Google Drive 実容量試験（合成 30GiB）— lolice 側の計画

仕様（現行）: Obsidian `Projects/longhorn-gdrive-test/capacity-test-BOXP-891.md` §6（専用 client 版の差分仕様）。
上位: `Projects/longhorn-gdrive-test/migration-plan-BOXP-889.md` §7・§9。BOXP-869 の試験一式（#1555 ほか、#1572・#1574 で撤去）を下敷きにする。

## 段 1（この PR）: 専用 client 版の同意ページ

- `argoproj/longhorn-gdrive-test/`: Namespace・同意ページ（babashka）・Service・Calico NetworkPolicy・RBAC。
- 本人が同意ページで Personal mode プロジェクトのデスクトップ OAuth client（ID・シークレット）を登録 → drive.file だけで同意。
- 保存先は試験 namespace の Kubernetes Secret `rclone-drive-client` / `rclone-drive-token`。AWS IAM user・鍵・SSM は使わない（秘密を Terraform state に入れないため）。
- 入口は arch #15985（Cloudflare Access 本人限定・DNS・tunnel ingress）。
- テスト: `tests/longhorn-gdrive-test/consent-test.bb`（模擬 Google・模擬 Kubernetes API、期待値は仕様 §6 の例から）。CI の chainsaw.yaml で実行。
- Lean / TLA+ は使わない: 待ちは 1 枠・処理はロックで 1 件ずつ、各遷移は外部応答で決まる単純な入出力のため。並行実行は対象外。

## 段 2 以降（別 PR、本人同意の後）

- 中継 `rclone serve s3`（Secret を直接参照）、試験用 BackupTarget、T1〜T7 の試験 Job、片付け Job（`MODE=cleanup`: revoke・Secret 削除）。
- 負荷試験は票 BOXP-891 の CD-01（容量確認・専用 client の本人同意・旧 Application 撤去）を満たしてから。

## 変更しないもの

既存 S3・BackupTarget `default`・既存 Volume / RecurringJob・drive-broker・longhorn の helm values。
