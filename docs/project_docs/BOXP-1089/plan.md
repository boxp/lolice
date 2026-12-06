# BOXP-1089 計画: codex-workspace の最小権限化（復旧経路の確認と低影響な変更）

方針: BOXP-1087 の設計（vault `Projects/codex-workspace-least-privilege/design-BOXP-1087.md`）の段階 0・1 のうち、
現行の利用を変えずに互換性を確かめられるものだけを入れる。現行仕様は vault `Projects/codex-workspace-least-privilege/spec.md`。

## 今回やること

1. 復旧経路の確認（読取のみ）: bastion（Cloudflare Access → sshd → Ansible）と Argo CD の自動同期が codex-workspace に依存しないこと。
2. 案 A3: runner SA が ns codex-workspace / hermes-agent に足す一時コンテナを baseline 相当に限る ValidatingAdmissionPolicy。
3. 案 A4: ns hermes-agent に PSA `enforce=baseline`（稼働中 Pod と本番 render が baseline に合うことを確認済み）。
4. テスト: chainsaw（kind v1.37）で一時コンテナの許可・拒否の表と、hermes-agent の本番 Pod 定義の受理・特権 Pod の拒否を確認。期待値は spec の表から取る。

## 今回やらないこと

Docker（dind）の廃止・unix ソケット化、workspace の特権、RBAC の削除（exec・ephemeralcontainers は残す）、
prepull DaemonSet の namespace 移動、制御面の設定（監査ログ）、seccomp、egress。

## 検証と復旧

- 反映後: `kubectl get vap,vapbinding`、ns hermes-agent のラベル、hermes-agent Pod の健全性、
  runner から `kubectl debug --profile=sysadmin` が拒否され `--profile=restricted`・`--profile=baseline` が通り、`--profile` 省略（kubectl 1.37 の既定 general）が拒否されること。
- 復旧: PR の revert（Argo CD が戻す）。緊急時は管理者が VAP binding を削除・PSA ラベルを外す（bastion 経由）。

## Lean / TLA+

使わない。規則は 1 回の admission 要求に対する入出力で、状態も順序も持たないため、実 API server へのテストで直接確かめる。
