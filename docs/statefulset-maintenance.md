# StatefulSet を止める・作り直す時の注意

保存先 (PVC) を持つ StatefulSet を保守で止める前に読む。2026-12-30 に loki を 0 へスケールして過去ログ (最大 90 日分) を失った (BOXP-1288、BOXP-1521)。

## 何が起きたか

- `monitoring/loki` の StatefulSet は `persistentVolumeClaimRetentionPolicy` が `whenScaled: Delete` / `whenDeleted: Delete` だった (loki chart の `singleBinary.persistence` の既定値。object storage から取り直せる構成を前提にした値)。
- この設定では、replicas を減らすと減った Pod の PVC を StatefulSet controller が消す。0 へスケールすると `storage-loki-0` が消える。
- StorageClass `longhorn` / `langfuse-longhorn` は `reclaimPolicy: Delete` なので、PVC が消えると Longhorn volume も消える。
- loki の volume は Longhorn backup の対象外だったので戻せなかった。

## 決まり

- `volumeClaimTemplates` を持つ StatefulSet は `whenScaled`・`whenDeleted` とも `Retain` にする (省略時の Kubernetes の既定も `Retain`)。
- 検査: `policy/kubernetes/statefulset_pvc_retention.rego` (この repo の manifest。`scripts/static-manifest-check.sh` が実行)、`tests/loki/pvc-retention-test.sh` (helm chart の values)。
- helm chart から作る StatefulSet は chart の既定値が `Delete` のことがある。chart を足す・上げる時は render して確かめる。

## 止める前に確かめること

読み取りだけで確かめられる。1 つでも合わなければ止めない。

1. 実機の設定が `Retain` / `Retain` か。Git が正しくても、反映前の実機は古い設定のことがある。

   ```sh
   kubectl get sts -A -o custom-columns='NS:.metadata.namespace,NAME:.metadata.name,SCALED:.spec.persistentVolumeClaimRetentionPolicy.whenScaled,DELETED:.spec.persistentVolumeClaimRetentionPolicy.whenDeleted,VCT:.spec.volumeClaimTemplates[*].metadata.name'
   ```

2. PVC に StatefulSet や Pod を指す `ownerReferences` が残っていないか。残っていると、持ち主が消えた時に garbage collector が PVC を消す。`Retain` / `Retain` へ変えると StatefulSet controller が外す。

   ```sh
   kubectl get pvc -n <namespace> -o custom-columns='NAME:.metadata.name,OWNER:.metadata.ownerReferences[*].kind'
   ```

3. 消えると困るデータなら、Longhorn の backup か snapshot があるか。無ければ先に取るか、消えてもよいかを本人に確かめる。backup 対象は `recurring-job.longhorn.io/<job 名>` ラベルの付いた volume だけで、`default` グループは trim と snapshot の掃除しかしない。

## 止め方

- 設定が `Retain` / `Retain` なら `kubectl scale sts <name> --replicas=0` で PVC は残る。戻す時は元の replicas へ戻す。
- Argo CD の自動同期が `selfHeal: true` の Application (langfuse など) は、手で変えた replicas をすぐ戻す。止めておく必要がある時は Git で replicas を変える。
- Pod の再起動だけでよければ `kubectl rollout restart sts/<name> -n <namespace>` を使う。スケールは要らない。
- StatefulSet を作り直す時 (変更できない項目の変更など) は、PVC を残すなら `kubectl delete sts <name> --cascade=orphan` を使い、`whenDeleted: Retain` も確かめる。

## PVC を消す時

`Retain` にしたので、StatefulSet や Application を消しても PVC と volume は残る。要らなくなったら、中身が不要なことを確かめてから PVC を手で消す (`reclaimPolicy: Delete` なので volume も消える)。

## Argo CD が PVC を作り直す場合

`monitoring/storage-loki-0` は Git (`argoproj/loki/resources/storage-loki-0-pvc.yaml`) でも管理している。PVC が消えると Argo CD が同じ名前の空の PVC を作り直し、loki は空の volume で起動する。エラーにならないので、消えたことに気付きにくい。止めた後は PVC の `AGE` と volume 名が変わっていないことを確かめる。
