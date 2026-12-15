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

## 第3段階　空の Application の finalizer を外す

#1917 のマージ後、親子とも 53330cc3 で Synced / Healthy。子の管理資源は 3 件から 0 件になり、Namespace は Pruned、API でも NotFound になった。削除後の 60 秒間の watch で再作成はなく、専用 Calico ポリシーも残っていない。

親の参照と `Prune=false`、子の空の描画と同期設定を維持し、対象 Application の `resources-finalizer.argocd.argoproj.io` だけを Git 定義から外す。prune guard の規則 11 は実機の finalizer も見るため、保護注釈はこの段階で外せない。同期後に実機の finalizer が 0 件になり、保護注釈が残ることを確かめる。残った finalizer を強制解除しない。

実機と定義の両方で finalizer がなくなったら、別 PR でこの Application の `Prune=false` だけを外して同期を確認する。実機に注釈が残る間は親が prune しない。次の削除 PR で親の参照と定義を外し、コミットメッセージに `argocd-prune-allow: Application/argocd/forgejo-trial` を明記する。各 PR のマージ前に管理資源 0 件、削除処理中でないこと、Namespace 不在を照合し、相違や確認不能があれば停止する。削除後は Application と Namespace が再作成されないことを確認する。

## 第4段階　空の Application の保護注釈を外す

#1918 の反映後、親子とも fba59b88 で Synced / Healthy。実機の forgejo-trial に finalizer と削除時刻はなく、管理資源は 0 件、Namespace は NotFound。対象に残る `Prune=false` を外す。親の参照は残すため、この段階で Application は削除されない。

同期後に注釈と finalizer の両方がなく、管理資源が引き続き 0 件であることを確認する。想定と違う場合は削除を止め、必要ならこの変更を戻して保護注釈を復旧する。

## 第5段階　空の Application を撤去する

第4段階の同期後、マージ前に実機の forgejo-trial の保護注釈と finalizer がなく、削除処理中でなく、管理資源が 0 件、Namespace が不在であることを再確認する。相違や確認不能があれば停止する。

親の参照、Application 定義、空の kustomization を削除する。親の prune guard の形2として、PR のコミットメッセージに `argocd-prune-allow: Application/argocd/forgejo-trial` を記載し、最新の main と本番の照合を含む CI の合格を確認する。同期後に Application と Namespace が不在で再作成されないことを確認する。
