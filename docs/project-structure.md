# loliceプロジェクト ディレクトリ構造

## 概要
loliceプロジェクトは、オンプレミスのKubernetesクラスタを管理するためのリポジトリです。

## ディレクトリ構造

```
/workspace/lolice/
├── .cursor/                 # Cursor IDE 設定 (開発環境依存)
│   └── rules/
│       └── common.mdc
├── .github/                 # GitHub関連の設定ファイル
│   ├── dependabot.yml       # Dependabotの設定ファイル
│   └── workflows/           # GitHub Actions ワークフロー
│       ├── argocd-diff.yaml # ArgoCD diff（情報用）
│       ├── argocd-prune-guard.yaml # 親 argocd-apps の削除チェック（BOXP-864、必須ではない）
│       ├── chainsaw.yaml    # Manifest Validation（static-policy / chainsaw / status-check）
│       └── gitleaks.yaml
├── .gitignore               # Gitの除外ファイル設定
├── LICENSE                  # ライセンスファイル
├── README.md                # プロジェクトの概要説明
├── argoproj/                # ArgoCD関連のマニフェストディレクトリ
│   ├── argocd/              # ArgoCDのマニフェスト
│   ├── argocd-image-updater/ # ArgoCD Image Updaterのマニフェスト
│   ├── calico/              # Calicoネットワークプラグインのマニフェスト
│   ├── descheduler/         # Kubernetesのdeschedulerマニフェスト
│   ├── external-secrets-operator/ # External Secrets Operatorのマニフェスト
│   ├── k8s/                 # Kubernetes関連のマニフェスト
│   ├── k8s-ecr-token-updater/ # AWS ECRトークン更新用のマニフェスト
│   ├── kubernetes-dashboard/ # Kubernetes Dashboardのマニフェスト
│   ├── local-volume-provisioner/ # ローカルボリュームプロビジョナーのマニフェスト
│   ├── longhorn/            # Longhornストレージのマニフェスト
│   ├── palserver/           # PALサーバーのマニフェスト
│   ├── prometheus-operator/ # Prometheus Operatorのマニフェスト
│   ├── prometheus-operator-crd/ # Prometheus Operator CRDのマニフェスト
│   └── reloader/            # Reloaderのマニフェスト
├── cluster.jpg              # クラスタの構成図
├── docs/                    # ドキュメントディレクトリ
│   ├── project-spec.md      # プロジェクト仕様書
│   ├── project-structure.md # プロジェクト構造の説明（本ファイル）
│   └── project_docs/        # プロジェクト関連ドキュメント
│       └── add-k8s-manifest-validate-action/
├── k8s/                     # Kubernetesマニフェストディレクトリ
│   └── calico/              # Calicoネットワークプラグインの設定
│       └── README.md
├── policy/                  # conftest (Rego) policy。PRの静的ゲートで使う
│   ├── kubernetes/          # render済みマニフェスト・Application向け（image固定、chart固定版）
│   └── kustomize/           # kustomization.yaml向け（remote resourceの?ref固定）
├── scripts/
│   └── static-manifest-check.sh # kustomize render + conftest を手元/CIで実行
├── tests/
│   ├── chainsaw/            # kind統合テスト（component別）
│   └── workflows/           # workflowのunit test（python unittest）
└── renovate.json            # Renovateボットの設定ファイル
```

## 各ディレクトリの説明

### .github/
GitHub Actions ワークフロー (`workflows/`) や Dependabot (`dependabot.yml`) の設定ファイルを含むディレクトリです。

### argoproj/
ArgoCDを使用したGitOpsのためのマニフェストファイルが格納されています。各サブディレクトリには、ArgoCD自身、Calico、Prometheusなど、異なるアプリケーションやサービスのマニフェストファイルが含まれています。

### docs/
プロジェクトに関するドキュメントが格納されています。プロジェクト構造 (`project-structure.md`)、プロジェクト仕様 (`project-spec.md`)、その他のドキュメント (`project_docs/`) が含まれています。

### k8s/
Kubernetesクラスタの基本設定に関するマニフェストファイルが格納されています。現在はCalicoネットワークプラグインの設定が含まれています。

### policy/
conftest で評価する Rego policy です。`scripts/static-manifest-check.sh` が app-of-apps から Application の source path を列挙し、kustomize で render した結果と `kustomization.yaml` に対して適用します。各 policy には `*_test.rego`（`conftest verify`）を置きます。Renovate の自動 merge（minor/patch）はこの静的ゲートと `status-check` の通過が前提です（BOXP-266）。

## 主要ファイル

### README.md
プロジェクトの概要を説明するファイルです。オンプレミスのKubernetesクラスタについて簡単な説明があります。

### cluster.jpg
実際のクラスタ構成を視覚的に示す画像ファイルです。

### renovate.json
依存関係の自動更新を行うRenovateボットの設定ファイルです。

### LICENSE
プロジェクトのライセンス情報を記載したファイルです。
<!-- BOXP-871 fixture -->
