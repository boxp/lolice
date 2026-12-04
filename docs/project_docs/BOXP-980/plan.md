# BOXP-980: cloudflared サイドカーをアプリと別の Deployment へ分離する

仕様（現行）: Obsidian vault `Projects/lolice-cloudflared-separation/spec.md`

## 棚卸し（2026-12-03、稼働中 Pod と GitOps 定義の両方）

| 対象 | 状態 | tunnel origin（arch） | 方針 |
| --- | --- | --- | --- |
| bastion (`Deployment/bastion`) | sshd ＋ cloudflared sidecar | `ssh://localhost:2222` | 分離する（本計画） |
| hermes-agent (`Deployment/hermes-agent`) | 5 コンテナ ＋ cloudflared sidecar | `http://127.0.0.1:9119`（dashboard、loopback 専用） | Owner 判断待ち（下記） |
| その他 15 件（argocd, k8s, monitoring, even-g2-lab ほか） | 単独 Deployment 済み | Service 宛て | 変更なし |

Helm 生成物・initContainers に cloudflared はない。2026-12-03 17:49〜17:50 UTC に cloudflared 2026.12.0 の Renovate 更新（#1653）で bastion と hermes-agent の Pod が作り直されていることを確認（問題の実例）。

## 方針

- 既存トンネル（ID・token・ホスト名・ingress origin・Access）は変えない。arch の変更なし。
- bastion: 別 Deployment `bastion-cloudflared`（cloudflared ＋ 127.0.0.1:2222 で待つ TCP 転送役 `alpine/socat` → 内部 Service `bastion:2222`）。NetworkPolicy で sshd 2222 へは cloudflared Pod からだけ許す。
- 段階1（この PR）: 別 Deployment・Service・NetworkPolicy を追加し、既存 sidecar と同じトンネルの connector として並走。新経路で SSH を確かめる。
- 段階2（次の PR）: bastion の sidecar を削除（bastion Pod の作り直しはこの 1 回）。policy の例外も消す。使用中の SSH/ansible 実行がないことを確かめてから。
- 以後の cloudflared 更新は `bastion-cloudflared` だけが作り直される。配備後に Pod UID・再起動数・テンプレートの不変を確認する。
- 再発防止: conftest policy `policy/kubernetes/cloudflared_separation.rego` が cloudflared とアプリの同居を CI で拒否（転送役と移行待ち例外を除く）。
- hermes-agent: dashboard は loopback 専用で、Hermes は非 loopback bind で sign-in gate を有効にする（auth provider が必要。BOXP-313 で gateway 停止の実例）。分けるには (a) Hermes 側 auth provider の追加（新しい認証情報）か (b) アプリ Pod 内で loopback を Pod 外へ転送（loopback 前提の信頼境界の変更）が要り、どちらも認証境界の判断なので Owner に返す。

## 検証

- conftest verify（spec の例から作ったテスト。実装前に 5 件失敗を確認）／ static-manifest-check
- 転送役の引数を同じ image・非 root・read-only で docker 上で疎通確認
- 配備後: 新 Pod Ready、cloudflared の connector 登録、新経路での SSH 接続、bastion Pod UID 不変（段階1）

Lean / TLA+: 使わない。1 つのマニフェストに対する単純な判定で、順序・並行の規則がなく、直接のテストで足りるため。

## 段階1 配備結果（2026-12-03）

- #1658 を merge（19987fad）。18:21 UTC に `bastion-cloudflared` が Ready、同じトンネル設定（`bastion.b0xp.io` → `ssh://localhost:2222`）で HA 接続 4 本を登録。
- bastion Pod は UID `44329a4d-90c5-4791-bcf3-29fa87998ffd`・再起動 0 のまま（段階1で作り直されていない）。

## 段階2（この PR）

- bastion の cloudflared sidecar を削除（bastion Pod の作り直しはこの 1 回）。bastion の NetworkPolicy から同一 Pod 用の許可と 7844 を外す（443 は GitHub 鍵取得で残す）。
- policy の bastion 例外を削除し、テストを「同居は不可」へ反転（変更前の policy で 1 件失敗を確認）。
- 転送役の停止順: `terminationGracePeriodSeconds: 60` と転送役の preStop `sleep 40` で、cloudflared の猶予（既定 30s）中に転送役が先に止まらないようにする（レビュー所見）。
- merge 条件: 新 connector 経由の SSH 成功を sshd ログの接続元で確かめる（旧 sidecar 経由は `::1`、新経路は `bastion-cloudflared` Pod の IP）。merge 直前に使用中の SSH/ansible 実行がないこと（直近の `Accepted` と `Disconnected` の対応）を確かめる。
