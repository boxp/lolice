# BOXP-1423: external-secrets の保存データを v1 へ移行してから 3.0.0 へ上げる

## 背景

ESO 3.0.0 は `external-secrets.io/v1beta1` を CRD から削除する。本番の 4 CRD
（ExternalSecret / ClusterExternalSecret / SecretStore / ClusterSecretStore）は
`status.storedVersions` に v1beta1 が残っているため、そのままでは API server が 3.0.0 の CRD を拒否する。
書き直しをせずに `storedVersions` だけ直すと、v1beta1 のまま残った物が読めなくなり、その種類の一覧全体が失敗する。

## 手順

1. **移行（この PR、2.15.0 のまま）**: `StorageVersionMigration` を 4 CRD 分置く。Kubernetes 1.37 で GA の
   組込みコントローラが全件へ空の patch を当て、成功した時だけ `storedVersions` を `["v1"]` にする。
2. **確認**: 4 件とも `Succeeded=True`、4 CRD とも `storedVersions=["v1"]`、ExternalSecret が全件 Ready、
   対象 Secret の作成時刻と、生成型 Secret の resourceVersion が移行前と同じ。
3. **更新（#2149）**: chart を 3.0.0 へ。preflight の版と SHA-256、テストの固定値も同じ PR で上げる。
4. **確認**: Argo CD が Synced / Healthy、3 Deployment が 3.0.0、2 と同じ比較、各アプリの同期。

1 と 3 は必ず別の PR にし、2 が済むまで 3 を merge しない。

## 権限の差分

| 対象 | 変化 |
|---|---|
| 移行 | 新しい ServiceAccount・Role・binding は無し（kube-controller-manager の既定の権限で動く） |
| ESO controller | `namespaces` の `update` が無くなる（`patch` は残る） |
| `external-secrets-edit`（edit / admin へ集約） | Store と generator への書込みが無くなる。本番に edit / admin / この role への binding は無い |
| `external-secrets-platform-admin`（新規） | どこにも紐付かず、集約もされない |
| `external-secrets-view` | `stssessiontokens` の読取りが増える |

## 秘密を失わないための確認

- 最も怖いのは、`refreshInterval: 0` や `CreatedOnce` で作った鍵（langfuse、hermes-agent、bastion など）の作り直し。
  再生成の判定（`shouldRefresh`、`isSecretValid`、`GetResourceVersion`）は 2.15.0 と 3.0.0 で同じ。
- 移行の patch は空なので spec・annotation・generation は変わらず、再生成の条件にならない。
- CRD・ExternalSecret・Secret は削除しない。CRD の作り直しは所有する Secret の削除につながるため行わない。

## managedFields に残る v1beta1

保存形式の移行では `managedFields` の `apiVersion` は書き換わらない。本番では ExternalSecret 8 件に v1beta1 の記録が
残り、3.0.0 の CRD ではその物への server-side apply だけが `request to convert CR to an invalid group/version` で
失敗する（kind 1.37.0 で再現。client-side apply、replace、status の更新は成功）。

- `k8s/external-secret`: アプリが server-side apply を使うため、この資源だけ `ServerSideApply=false` にする（#2149）。
- `longhorn-system/external-secret`: アプリの `Replace=true` が優先され、PUT で反映されるため変更しない。
- 上の 2 アプリは server-side apply を使うため、比較も既定で server-side diff になり、3.0.0 の反映後に `ComparisonError` で
  Sync Unknown になった。比較方式はアプリ単位でしか選べないので、両方に `ServerSideDiff=false` を付ける
  （loki・calico・langfuse・kohako-studio と同じ対処）。longhorn は自動同期と `Replace=true` を使うため、事前に描画した
  83 件と本番の実体を比べ、値の差が無い（切替えで同期が走らない）ことを確かめた。
- 残り 6 件（argocd 2、ark-discord-bot、boxp-home、k8s-ecr-token-updater、kube-dashboard）: client-side apply のため変更しない。
  これらのアプリを server-side apply に切り替える時は、先に古い記録を消す必要がある。

## 復旧策

- 移行が `Failed`: `storedVersions` は変わらず、2.15.0 のまま動き続ける。原因を直し、別名の
  `StorageVersionMigration` を足して再実行する。`storedVersions` を手で書き換えない。
- 3.0.0 で不具合: #2149 を revert して 2.15.0 に戻す。2.15.0 の CRD も v1 が保存形式なので、データの戻しは要らない。

## 予行（隔離した kind、Kubernetes 1.37.0）

- v1beta1 で保存した状態を作り、移行前は 3.0.0 の CRD が拒否されることを確認。
- 移行後は etcd の全件が v1、4 CRD とも `storedVersions=["v1"]`。
- 生成型を含む Secret の UID・resourceVersion・内容のハッシュは移行の前後で同じ。
- 予行では 4 件のうち 1 件の完了に約 80 秒かかった（コントローラの cache 待ちの再試行）。

## 形式検証

Lean / TLA+ は対象外。自前の状態遷移は無く、Kubernetes の組込み機能を宣言するだけのため、予行と本番の実測で確かめる。
