# BOXP-1521: StatefulSet がスケール・削除で PVC を消す設定の見直し

## 背景

2026-12-30 04:52 UTC、BOXP-1288 の作業で loki の StatefulSet を 0 へスケールし、`storage-loki-0` と Longhorn volume が消えて過去ログ (最大 90 日分) を失った。backup は無かった。

## 調べた結果 (2026-12-30 05:10 UTC、実機は読み取りだけ)

| StatefulSet | whenScaled | whenDeleted | 出どころ | 意図した設定か |
|---|---|---|---|---|
| monitoring/loki | Delete | Delete | loki chart 7.8.0 の `singleBinary.persistence` の既定値 | いいえ。values で指定しておらず、chart の既定を引き継いだだけ。chart の注記は「取り直せる前提で運用を楽にする」で、filesystem 保存 (PVC が唯一の保存先) には合わない |
| langfuse/langfuse-clickhouse・minio・postgres | Retain | Delete | BOXP-428 の初版 (#1051) で明示 | 明示されているので意図した値。理由の記録は無い (BOXP-428 の「短期保持・backup 対象外・Delete reclaim」の方針に合わせたと読める)。0 へのスケールでは消えないが、StatefulSet の作り直しでも消える |

- 票の Summary は 4 つとも同じ設定としているが、langfuse の 3 つは 0 へスケールしても PVC は消えない。消えるのは StatefulSet 自体を消した時。
- 4 つの PVC はどれも `ownerReferences` が StatefulSet を指している (`whenDeleted: Delete` の印)。
- `storage-loki-0` は 05:05:02Z に Argo CD が Git の定義から 100Gi で作り直した (空)。
- ほかの StatefulSet (prometheus-k8s、alertmanager-main、argocd-application-controller) は Retain / Retain。

## 変更

1. loki: `argoproj/loki/helm/values.yaml` の `singleBinary.persistence` に `whenScaled: Retain` / `whenDeleted: Retain`。chart の render の差分はこの 2 行だけで、Pod template は変わらない (再起動しない)。
2. langfuse: 3 つの StatefulSet の `whenDeleted` を `Retain` に。この項目は作成後も変更でき、Pod template は変わらない (再起動しない)。
3. 再発防止: `policy/kubernetes/statefulset_pvc_retention.rego` (repo 内の manifest)、`tests/loki/pvc-retention-test.sh` (chart の values)。
4. 手順: `docs/statefulset-maintenance.md`。

反映後に変わること: StatefulSet controller が PVC の `ownerReferences` を外す。langfuse の Application や StatefulSet を消しても PVC は残るので、片付ける時は PVC を手で消す。

仕様先行の順序: 設定と文書の変更で、状態と順序を持つ新しい振る舞いは無いので Lean・TLA+ は使わない。policy と values の検査は、決まり (両方 Retain) から期待値を書き、変更前の manifest で失敗することを先に見た。

## 反映後の確認 (読み取りだけ)

- 4 つの StatefulSet が Retain / Retain。
- 4 つの PVC の `ownerReferences` が空、PVC の volume 名と AGE が変わっていない、Pod が再起動していない。

## loki の volume を定期 backup に入れる案 (本人の承認が要る。この PR には入れない)

現状:

- Longhorn の日次 backup (02:00 UTC) の対象は 4 volume だけ (codex-workspace-home、hermes-agent-data、etcd-snapshots、ark-server-data-claim。宛先は暗号化 Drive の `codex-drive`、保持 3)。loki・prometheus・langfuse などは対象外。
- loki の使用量は消える前の 60 日で 2.6〜3.4 GB (Prometheus の `kubelet_volume_stats_used_bytes`)。増え方は 1 日 0.07 GB ほど。

| 案 | 内容 | backup 先の増加 (見積り) | 良い点 | 悪い点 |
|---|---|---|---|---|
| A (おすすめ) | loki 用の日次 backup job (保持 3) を足し、Git 管理の PVC にラベルを付ける。宛先は既存 4 volume と同じ `codex-drive` | 4〜6 GB (本体 約 3 GB + 3 世代の差分。compactor が chunk を書き換えるので差分は取込量より大きくなりうる) | 誤操作・volume 故障のどちらでも前日まで戻せる。容量は小さい | backup 先の容量が増える。復元手順の確認が要る |
| B | 宛先を S3 (`default`) にする | 同上 | Drive の枠を使わない | S3 の料金が増える。暗号化 Drive ではない宛先にログを置くことになる |
| C | backup しない | 0 | 何も増えない | Retain でスケール・削除の事故は防げるが、PVC の手での削除や volume 故障では戻せない |

A・B とも PVC のラベルで指定する (PVC が作り直されても Git から付き直る)。見積りは実測ではないので、入れるなら最初の 1 週間で backup 先の実サイズを確かめる。
