# BOXP-869: Longhorn → rclone → Google Drive 隔離試験（計画）

仕様: Obsidian `Projects/longhorn-gdrive-test/spec.md`（現行仕様）

## 段階 1（今回）: 本人限定の drive.file 同意ページ

- arch: `terraform/cloudflare/b0xp.io/k8s/longhorn_gdrive_test.tf`（Access: Owner email + GitHub IdP、DNS、tunnel ingress は Access JWT 必須）と `terraform/aws/longhorn/gdrive_test.tf`（IAM user `longhorn-gdrive-test-token-writer`: SSM `/lolice/longhorn-gdrive-test/rclone-drive-token` 1 つの Put/Get/Delete だけ。鍵は SSM `/lolice/longhorn-gdrive-test/writer-*`）。
- lolice: `argoproj/longhorn-gdrive-test/`（同意ページ Deployment、ClusterIP Service、Calico で k8s cloudflared だけ受信、ExternalSecret で書き込み鍵）。
- 同意: rclone 既定 client・scope drive.file・PKCE。Owner は同意後の開けない `http://127.0.0.1:53682/?...` の URL をページに 1 回貼るだけ。サーバー側で交換し、drive.file 以外の Drive 権限が含まれていないことを確認して rclone 形式の token JSON を SSM SecureString に保存。トークンは画面・ログに出さない。 保存前に、そのトークンで見える Drive ファイルが 0 件であることを確かめる（rclone の共有 client では以前 rclone が作ったファイルも drive.file に入るため。1 件でもあれば保存せず、既存の rclone 許可を切らないよう取り消しもしない）。
- 配備順: arch merge/apply → lolice merge（ExternalSecret が鍵を読めるようになってから Pod が起動）。

## 段階 2（同意後）: 隔離バックアップ・復元試験

- 保存の確認: ExternalSecret `rclone-relay` が SSM のトークンを写せた（Ready）かで判断。値は誰も読まない。
- rclone serve s3（`rclone-s3`、ClusterIP、longhorn-system からだけ受信、Drive は試験フォルダ `boxp869-longhorn-test` だけ）。S3 鍵は writer 秘密鍵の sha256 派生を両 namespace の ExternalSecret が別々に計算。
- 試験用 BackupTarget `gdrive-test`（別 Application `longhorn-gdrive-test-target`、既定 `default` は不変更）。
- 1 回限りの Job `backup-restore-3`（1 は中継の RCLONE_AUTH_KEY の CSV 引用漏れで relay_not_ready、2 は snapshot の CR ができる前に backup を呼び webhook に拒否され backup_1_start。3 は snapshot の readyToUse を待ち、backup 開始を最大 5 回呼び直し、名前を `boxp869-r3-*` にする）: Longhorn API で `boxp869-*` だけを作成 → 合成データ 32MiB → 初回バックアップ → 8MiB 追記 → 差分バックアップ → 中継再起動 → 2 回目のバックアップから新 volume/PVC へ復元 → sha256 一覧一致・差分送信量 < 初回を判定し、結果 JSON を Pod の終了メッセージに出す。

## 段階 3: 後片付け

- `MODE=cleanup` の Job で SSM パラメータだけ削除（Google での取り消しはしない）。
- Job `cleanup-2`（2026-12-01 成功）: Drive のゴミ箱の試験ファイル 53 件を完全削除 → Longhorn の boxp869 資源・gdrive-test の backup volume を削除・リモート空を確認 → SSM トークン削除。
- lolice 段 2a（#1572、2026-12-01 反映）: 2 つの子 Application の中身を空（allowEmpty、CreateNamespace なし）にして prune で試験一式と BackupTarget `gdrive-test` を消した。段 2b: 定義・tests・CI step を消す（argocd-prune-allow）。残る Application 2 つ（管理資源 0 件・finalizer なし）は Owner が個別に削除。
- arch: 段 2a の反映後に IAM user・DNS・Access を削除。本番の保存先は切り替えない。

## 検証方針

- Lean / TLA+ は使わない: 待ち状態 1 枠で、各遷移は外部（Google・SSM）の応答で決まる単純な入出力のため、仕様 §2 の表を `tests/longhorn-gdrive-test/consent-test.bb`（模擬 Google・模擬 SSM、SigV4 は AWS 文書の既知の署名）で直接確かめる。実並行は扱わない（1 件ずつロック）。
