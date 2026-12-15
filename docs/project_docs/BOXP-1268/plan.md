# BOXP-1268　forgejo-trial の撤去

本人が試験利用のみで全データと専用ストレージを破棄できると確認済み。GitHub、共有資源、他アプリ、既存バックアップと履歴は対象外。秘密値は取得しない。

## 第1段階　試験サービスと専用ストレージ

2026-12-15 の確認時点で宛先 Namespace を使う Application は forgejo-trial だけで、Synced / Healthy、管理資源は14件。専用 StorageClass の PVC は forgejo-data だけで、Forgejo Pod のみがマウントする。PV の reclaimPolicy は Delete、Longhorn volume は attached / healthy。

親の描画、Application、Prune=false、finalizer、同期設定を維持する。子の自動 prune で Deployment 2、Job 2、Service 1、ConfigMap 2、ExternalSecret 2、PVC 1、StorageClass 1 を撤去する。Pod 終了前に通信制限が外れないよう Namespace と Calico NetworkPolicy 2件を残す。親の prune guard に加え子の差分を照合し、対象が増えた場合は停止する。

同期後に管理資源が上記3件だけになり、Pod、生成 Secret、PVC、PV、Longhorn volume が消えたことを確認する。保護で止まった場合は強制削除せず原因を調べる。

## 後続の PR と確認

1. Namespace 内に専用資源以外がないことを再確認し、CreateNamespace を外して空の描画と allowEmpty で残る子を撤去する。管理資源ゼロと Namespace の消滅を確認する。
2. 空になった Application は親の Prune=false を維持したまま finalizer の定義を整理し、実機にも finalizer がないことを確認する。親による削除前に保護注釈の扱いを確認し、通常の prune guard の形2を満たす別 PR で親の参照と定義を削除する。強制解除は行わない。
3. arch の専用 target に限り destroy plan を確認する。専用 Tunnel と設定、DNS、Access アプリとポリシー、SSM 4件、乱数4件以外が含まれれば停止する。適用確認後に定義を撤去する。再同期後の再作成の有無と他サービスの健全性を確認する。

## 復旧限界

同期でサービスは停止し、PVC 削除で PV と Longhorn volume も削除される。削除前の Git 定義を arch、lolice の順に戻せば環境は再構築できるが、SQLite やリポジトリの内容は戻らない。別途バックアップからの復元可否は不明。既存バックアップは操作しない。

## 第2段階　専用 Namespace と通信制限

#1916 の同期後、11件が Pruned、残りは Namespace と Calico NetworkPolicy 2件。Pod、PVC、ExternalSecret がなく、専用 PV、Longhorn volume、StorageClass が NotFound になったことを確認した。Secret のメタデータで残った regcred は ECR 更新ジョブが各対象 Namespace に作成するローカルコピー。配布元や他の Namespace は変更しない。

子の resources を空にし、親から CreateNamespace を外して allowEmpty を有効にする。親の Prune=false と finalizer は維持する。親子の同期順によっては空の自動同期が一時保留になるため、親の設定反映と子の再照合を確認する。Namespace が消え、子の管理件数がゼロで再作成されないことを確認するまで Application の撤去に進まない。
