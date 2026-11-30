# BOXP-864: lolice Argo CD の意図しない prune を止める削除チェック

現行仕様: Obsidian vault `Projects/argocd-prune-guard/spec.md`（この plan は票ごとの記録で、現行仕様ではない）。

## 目的と範囲

- 親 Application `argocd-apps`（path `argoproj`、`automated.prune: false`）について、PR の前後のレンダリングと本番 Argo CD の追跡実態を照らす削除専用の PR チェックを足す。既存の ArgoCD Diff Check（表示だけ）を補う。
- 本番は読み取りだけ（`argocd app list -o json`、既存の `github-actions` アカウント `role:readonly`）。
- 範囲外: 本番の自動 prune 有効化、実資源の削除、親の設定変更、権限追加、共有資源の変更、ruleset（必須チェック）の変更。

## 変更

1. `scripts/argocd-prune-guard/prune_guard.bb`: 判定（純関数 `judge`）と報告。終了コード 0 合格 / 1 予定外の削除・照合不能・親の設定変更 / 2 接続失敗・結果不明。
2. `tests/argocd-prune-guard/prune-guard-test.bb`: 仕様 4 章の例 E1〜E12 と CLI のテスト。`chainsaw.yaml` の static-policy で毎回走る（status-check に集約、本番には接続しない）。
3. `.github/workflows/argocd-prune-guard.yaml`: HEAD^1 と HEAD（merge commit）で `kustomize build argoproj`、Tailscale → Cloudflare の順で本番を読み、判定を job summary に出す。PR のコミットメッセージ（main..head）の `argocd-prune-allow: <Kind>/<namespace>/<name>` で意図した削除を許可（許可を変える時は新しいコミットを積む）。
4. CLAUDE.md・docs/project-structure.md に記載。

## 検証

- 単体: 15 テスト / 54 assertion（E1〜E12、CLI）。
- 本番読み取り: 現在の main と本番で合格（追跡 45 件・prune 待ち 0）。kube-vip と strata-eval 一式を消す模擬で、許可外 3 件で失敗・kube-vip の連鎖（ClusterRole 等）と kube-system の共有を表示。
- 隔離: kind + Argo CD v3.6.3（本番と同じ版）で、prune:false では定義から消した Application が requiresPruning で残ること、`Prune=confirm` で承認前は消えないこと、承認後に消えた対象がチェックの報告と一致すること（vault `Projects/argocd-prune-guard/isolated-verification.md`）。

## Lean / TLA+

- Lean は使わない: 3 つの集合から結果を出す入力 → 出力の関数で、仕様の例の直接テストで足りる。
- TLA+ は使わない: 判定は 1 回の読み取りで閉じる。判定後の main・本番の変化は再確認条件として扱う。

## 必須化

未適用。必須にするには ruleset 509073 への追加か `status-check` への組み込み（全 PR が本番接続に依存）が要り、Owner 判断。

## 設計変更（停滞レビュー BOXP-867 の反映）

- 「止める条件を挙げる」方式をやめ、「合格できる形を決めてそれ以外は全部止める」方式にした。合格は形 1（prune 対象 0 件）と形 2（許可された削除が全部、本番と PR 前の定義の両方で finalizer が 1 つもない Application）だけ。
- 共通の前提: 本番の親の spec 全体・finalizers・namespace が PR 前の定義と完全一致、同期 revision = base、親の status.resources の全要素に kind/name、API group の衝突なし。
- 連鎖の閉包・共有の判定・Namespace/CRD の列挙できない削除・finalizer 照合・全 Application の走査は判定から外し、止めた時の参考表示（1 段）にした。
- 保証すること/しないこと、P1 の線引きは vault の仕様 1 章冒頭。
- テスト: E32（本番の親の spec の全末端項目を機械的に変える・消す・足す）、E33（finalizer の種類）、E34、E35 を先に書き、旧実装で 45 assertion 失敗を確認してから実装。33 テスト 164 assertion pass。
- 本番の読み取り（main=本番 fa9fb12）: 変更なし合格、reloader の許可つき削除の模擬は合格、kube-vip（resources-finalizer）と calico（pre-delete-finalizer）は照合不能、親の destination.server だけ変えた live は失敗。`kubectl get applications -A` の入力でも reloader は合格（CI と手元で結果が一致）。
