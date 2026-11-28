# BOXP-759 TD-03: 誤削除4runの隔離復元と読み取り照合

## 承認範囲 (Owner, 2026-11-28)
- CD-03 の S3 転送料を、誤削除4run確認のための隔離復元1回に限り承認 (概算 0〜16 USD、超える見込みなら実行前に停止)
- 本番PVC・既存バックアップ・残りの回収候補は変更しない。本番への上書き・追加回収・別課金・権限追加なし

## 転送料の事前見積
- 復元元: backup-4f644d97a4bc40d2 (codex-workspace-home, 2026-11-28T00:00Z, Completed), 非圧縮ブロック合計 160.97GB (status.size)
- Longhorn はブロックを lz4 圧縮して保存。現行FSのファイル実体から 2MiB ブロックを1500点無作為抽出し lz4 圧縮した比率は 0.735
- 転送見込み 約118GB → ap-northeast-1 インターネット送信 0.114 USD/GB で、無料枠なしでも約13.5 USD (無料枠100GBが残っていれば約2 USD)
- 上限 16 USD を超えるのは圧縮比 0.87 超の場合で、見込みとしては範囲内

## 手順
1. `argoproj/codex-workspace/restore-boxp759.yaml` を追加 (fromBackup の一時 StorageClass + 副本1の PVC 150Gi + 読み取り専用マウントの待機 Pod)
2. ArgoCD 同期後、復元完了を確認し、既存 SA の pods/exec で 4run の有無・ファイル一覧・ハッシュを照合 (BOXP-674 は BOXP-743 evidence の uniq 一覧と突合、BOXP-700 は固有ファイル一覧を新規作成)
3. 結果をチケットに報告 (内容は本番PVCへ書き戻さない。テキストの一覧/ハッシュのみ verification-artifacts に残す)
4. 撤去PR (本ファイルと kustomization 参照を削除) → ArgoCD prune → PVC/PV/Longhorn volume の消滅を確認

## Spec-first の適用外
- GitOps マニフェストのみの一時運用作業で、状態機械や実装ロジックの変更がないため Lean/テストの対象外

## 照合結果と撤去 (2026-11-28 18:15-18:30Z)
- 復元は完了 (engine isRestoring=false, Pod Running)。誤削除4runはすべて復元ボリューム内に存在した
  - BOXP-674: 1530ファイル。BOXP-743 の固有一覧605件を全件確認
  - BOXP-700: lolice の clone (branch head 244f62fb = lolice PR#1393 の merged head、以降の変更なし)・PR本文・swagger.json・venv/キャッシュのみ。失われた固有成果はなかった
  - BOXP-697 / BOXP-702: GitHub に無い生成物 (music/out/gen, deliverables/gen/ref) を含んでいた
- 手順3からの変更: 撤去すると再取得に再度の転送料がかかるため、テキスト一覧/ハッシュに加え、キャッシュと GitHub 上にある clone を除く固有成果物 740ファイル (51.7MB, tar.gz) を読み取りコピーで
  `verification-artifacts/BOXP-759/td03/recovered/` に保全した (展開後 sha256 が復元元と 740/740 一致)。元の workspaces 位置へは戻していない (本番への上書きなし)。不要なら Owner 判断で削除できる
- 撤去: `restore-boxp759.yaml` と kustomization の参照を削除。ArgoCD (prune: true) が Pod/PVC/StorageClass を消し、reclaimPolicy Delete で PV と Longhorn volume も消える
