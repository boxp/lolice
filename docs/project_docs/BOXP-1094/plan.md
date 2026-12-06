# BOXP-1094 計画: codex-workspace の最小権限化の継続と、ビルド・検証の代替経路の確認

前提: 設計 BOXP-1087（vault `Projects/codex-workspace-least-privilege/design-BOXP-1087.md`）と、BOXP-1089 で本番に入れた一時コンテナ制限・hermes-agent の PSA baseline。現行仕様は vault `Projects/codex-workspace-least-privilege/spec.md`。

## 対象外（本人承認の範囲外）

- 代替が未検証の権限剥奪、本番の特権 Docker（dind）の撤去
- 制御面（kube-apiserver の監査ログなど）やノード全体（sysctl など）に及ぶ変更
- BOXP-1092（local-llm）・BOXP-1093（arch の runner）と同じ経路への変更

## 段階

1. **案 A1（この PR）**: prepull DaemonSet を runner の権限が無い ns `codex-workspace-prepull`（PSA restricted）へ移す。
   - 同じ Argo CD Application に残し sync-wave `-1` を保つ（BOXP-1030 の再起動短縮を壊さない）。新 Namespace は wave `-2`。
   - kustomize の `namespace:` を `NamespaceTransformer`（`unsetOnly: true`）に置き換え、明示した namespace だけ上書きしない。render の差分は「Namespace 追加・DaemonSet の namespace・seccomp RuntimeDefault」の 3 点だけ。
   - 本体 Deployment は変えないので本体 Pod は再起動しない（実行中の run を止めない）。
   - 検証: 仕様の例から作った unittest（render）と chainsaw（実 API server: PSA restricted・runner SA の can-i / debug / exec 拒否）。実装前に失敗、実装後に合格を使い捨て k3s v1.37.2 で確認。
   - 本番確認: 新 ns の DaemonSet が amd64 全ノードで Ready、旧 ns の DaemonSet が prune、本体 Pod の UID 不変、runner SA で新 ns の exec/debug が拒否。
   - 復旧: revert → Argo CD が元に戻す。
2. **代替経路の実測（次の PR）**: 別の隔離 ns に Job を置き、ユーザー名前空間（`hostUsers: false`）の非特権 dockerd と rootless BuildKit で `docker build`・`docker run`・入れ子 k3s がどこまで動くかを golyat-3/4 で測る。結果は Loki で読む（runner の RBAC は増やさない）。ノードの sysctl が要る経路は測定対象から外し、要るという事実だけ記録する。
3. **影響の小さい縮小の続き（候補）**: Docker の TCP 待受を unix ソケットにして届くコンテナを workspace・runner に限る（B1）、非特権コンテナへの seccomp RuntimeDefault（F2）。本体 Pod の再起動を伴うので、実行中 run の少ない時に 1 回でまとめて反映する。
4. 残る判断（本人）: 監査ログ（F1）、特権 dind を自律 run から外すか（B6）、hermes-agent への exec（E1）。

Lean・TLA+: 不使用（render と RBAC・PSA の 1 要求ごとの判定で、状態・順序は Argo CD の sync-wave に任せる）。

## 追補（2026-12-06, run 20261206T160422Z）

- #1769 を merge（4747d8b2）。本番で新 ns の DS 4/4 Ready・旧 ns の DS prune・本体 Pod UID 不変・runner の exec/debug が RBAC で拒否を確認。
- レビュー P2 4 件に追従: chainsaw の can-i を `--subresource` で照会し、exec/debug の拒否は runner SA の RBAC 拒否文言でのみ合格。単体テストは seccomp を RuntimeDefault のみ許可し、runner の User 名・所属 Group へのバインドも読み取り専用判定の対象にする。
