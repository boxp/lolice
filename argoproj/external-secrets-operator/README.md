# argoproj/external-secrets-operator

## apply aws access token

```
kubectl create secret generic awssm-secret \
  -n external-secrets \
  --from-literal=access-key=***** \
  --from-literal=secret-access-key='******'
```

## add application

```
argocd app create external-secrets-operator --repo https://github.com/boxp/lolice --path argoproj/external-secrets-operator --dest-server https://kubernetes.default.svc --dest-namespace external-secrets
```

## 保存形式の移行

`manifests/storage-version-migration.yaml` は v1beta1 の保存データを v1 へ書き直すためのもの（BOXP-1423）。
1 回だけ動き、完了後は何もしない。理由と復旧策は [plan.md](../../docs/project_docs/BOXP-1423/plan.md)。
