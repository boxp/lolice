# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## プロジェクト概要

loliceは、ArgoCDを使用して個人用オンプレミスKubernetesクラスターを管理するためのGitOpsリポジトリです。様々なアプリケーションとインフラストラクチャコンポーネントのデプロイと管理のためのYAMLマニフェストが含まれています。

## 主要技術

- **Kubernetes**: コンテナオーケストレーションプラットフォーム
- **ArgoCD**: GitOps継続的デプロイメントツール
- **Kustomize**: Kubernetesマニフェスト管理
- **External Secrets Operator**: AWS SSM Parameter Storeからシークレットを同期
- **Calico**: ネットワーキング用コンテナネットワークインターフェース（CNI）
- **Longhorn**: 分散ストレージシステム
- **Prometheus & Grafana**: モニタリングと可視化

## リポジトリ構造

```
/argoproj/          # ArgoCDアプリケーション（全デプロイメント）
  /argocd/          # ArgoCD自体
  /calico/          # ネットワークCNI
  /longhorn/        # 分散ストレージ
  /prometheus-operator/  # モニタリング
  /external-secrets-operator/  # シークレット管理
  # ... その他のアプリケーション

/k8s/               # 基本的なKubernetesセットアップ
/docs/              # ドキュメント
/.github/workflows/ # CI/CDパイプライン
```

## よく使うコマンド

- push の前に commit して `scripts/prepush-check` を実行し、最後に出る要約を PR の本文に貼ってください（BOXP-1379 の試行）。0 だけが合格です（1 は不合格、2 は前提の誤り、3 は判定できない検査あり）。検査を弱めて通さず、合格しても CI を待ってください。

これはYAMLマニフェストを使用したGitOpsリポジトリのため、従来のビルド/テストコマンドはありません。以下は便利なコマンドです：

### Kubernetesマニフェストの検証
```bash
# 特定のマニフェストを検証
kubectl --dry-run=client apply -f <manifest.yaml>

# kustomize出力を検証
kustomize build argoproj/<app-name>/ | kubectl --dry-run=client apply -f -
```

### ArgoCDアプリケーションステータスの確認
```bash
# 全ArgoCDアプリケーションをリスト
kubectl get applications -n argocd

# 特定のアプリケーションステータスを確認
kubectl describe application <app-name> -n argocd
```

### Kustomizeの操作
```bash
# 最終的なマニフェストをビルドして表示
kustomize build argoproj/<app-name>/

# 特定のオーバーレイでビルド
kustomize build argoproj/<app-name>/overlays/<env>/
```

### ADR の検査
```bash
# ADR の構造検査と ADR policy の Rego lint (形式は docs/adr/README.md)
.regomark/check.sh
```

## アーキテクチャとパターン

### GitOpsワークフロー
1. すべての変更はこのリポジトリのYAMLマニフェストに対して行われる
2. ArgoCDがリポジトリの変更を監視
3. 変更が検出されると、ArgoCDが自動的にクラスターに同期
4. GitHub ActionsがPRでdiffチェックを実行し、何が変更されるかを表示

### アプリケーション構造
`/argoproj/`配下の各アプリケーションは通常以下のパターンに従います：
```
<app-name>/
├── application.yaml     # ArgoCDアプリケーション定義
├── base/               # 基本Kubernetesリソース
│   ├── deployment.yaml
│   ├── service.yaml
│   ├── configmap.yaml
│   └── external-secrets.yaml
├── overlays/           # 環境固有のカスタマイズ
└── kustomization.yaml  # Kustomize設定
```

### External Secretsパターン
シークレットはExternal Secrets Operatorを介して管理され、AWS SSMから同期されます：
```yaml
apiVersion: external-secrets.io/v1
kind: ExternalSecret
metadata:
  name: <secret-name>
  namespace: <namespace>
spec:
  refreshInterval: 1h
  secretStoreRef:
    name: parameterstore
    kind: ClusterSecretStore
  target:
    name: <k8s-secret-name>
  data:
  - secretKey: <key-in-secret>
    remoteRef:
      key: <ssm-parameter-name>
```

Cloudflare トンネルの token（SSM の名前が `-tunnel-token` で終わるもの）を読む ExternalSecret だけは `refreshInterval: 10m` にします（10 分以下かを CI が検査）。arch でその token を変える前に、対象を `1m` に戻して同期を確かめ、新しい token での接続を確認したら `10m` へ戻してください。手順は vault `Projects/lolice-cloudflared-separation/spec.md` の「token を変える手順」（BOXP-1538）。

### ネットワークポリシー
Pod間通信を制限するNetworkPolicyリソースを通じてセキュリティが強化されています。新しいサービスを追加する際は常にネットワークポリシーを考慮してください。

## CI/CDパイプライン

リポジトリはCI/CDにGitHub Actionsを使用：
- **chainsaw.yaml（Manifest Validation）**: 全PRで実行。`static-policy`（kustomize render + `policy/` のRego）と `static-tests`（`.github/actions/static-tests`）は常に並列で走り、`chainsaw`（kind統合）は `tests/chainsaw/<component>` を持つcomponentの変更時だけ走る。`status-check` jobが結果を集約し、mainのruleset（509073）のrequired status checkになっている（gitleaks と argocd-prune-guard も必須）。新しいjobを足したら `status-check.needs` にも足すこと
- **argocd-diff.yaml**: `/argoproj/`に影響するPRで実行され、ArgoCD diffを表示（情報用、必須チェックではない）
- **argocd-prune-guard.yaml**（BOXP-864）: 親 `argocd-apps` の PR 前後の `kustomize build argoproj` と本番 Argo CD の追跡（読み取りのみ）を照らし、予定外の削除・既存の prune 待ち・照合不能・接続失敗で失敗する。意図した削除は PR のコミットメッセージに `argocd-prune-allow: <Kind>/<namespace>/<name>` と書く（PR 本文は読まない）（合格できるのは削除なしか、許可された finalizer なしの Application の削除だけ。それ以外は許可があっても失敗）。全 PR で走り、main の ruleset 509073 の必須チェック（BOXP-871）。argoproj/・scripts/argocd-prune-guard/・この workflow に触れない PR は本番に接続せず合格を報告する（判定は main 側の `scripts/argocd-prune-guard/scope.sh`）。仕様は vault `Projects/argocd-prune-guard/spec.md`
- ArgoCDへの安全なAPIアクセスにCloudflare Accessを使用
- diff出力を自動的にPRにコメント
- 手元で静的ゲートを再現: `scripts/static-manifest-check.sh`（kustomize / yq / conftest が必要）
- Renovate: minor/patchは自動merge（`renovate.json`）。GitHubのauto-mergeがrequired status check通過後にmergeする。major、external-secrets、Haas（`even-g2-lab/deployment-kohako-stt-haas.yaml`、更新のたびに音声認識が数分止まる）は手動
- Argo CD 本体（`argoproj/argocd`）の upstream manifests/base と CRD（manifests/crds）は `argoproj/argocd/vendor/argo-cd/` に取り込み済み（BOXP-1008・BOXP-1552、生成時に GitHub を取得しない）。版は `argoproj/argocd/upstream.env` が正。Renovate の版更新 PR は自動 merge せず、PR ブランチで `scripts/argocd-upstream/vendor.sh` を実行して commit する。vendor/ は手で編集せず、lolice 側の変更は `overlays/` に書く

## 重要なガイドライン

1. **常にKustomizeを使用** - 環境間の差異を管理するため
2. **シークレットを直接コミットしない** - 代わりにExternal Secretsを使用
3. **マニフェストの妥当性をテスト** - コミット前にkubectl dry-runを使用
4. **既存のパターンに従う** - 参考として類似のアプリケーションを確認
5. **ドキュメントを更新** - 新しいアプリケーション追加時は`/docs/`を更新
6. **ネットワークポリシーを考慮** - 新しいサービス追加時

## archプロジェクトとの関係

loliceプロジェクトはarchプロジェクトと連携して動作します：
- **arch**: Terraformを介してクラウドインフラ（AWSリソース、IAM、ネットワーキング）を管理
- **lolice**: GitOpsを介してオンプレミスKubernetesアプリケーションを管理
- archで定義された外部リソース（SSMのCloudflareトンネルトークンなど）はloliceのExternalSecretsで参照される

## 必読ドキュメント

変更を行う前に、必ず以下を読んでください：
- `/docs/project-spec.md` - 詳細なプロジェクト仕様
- `/docs/project-structure.md` - ディレクトリ構造の説明