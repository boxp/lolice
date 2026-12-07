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

## 段階 2（2026-12-06, run 20261206T162350Z）: 代替経路の実測 Job

- #1770 を merge（da4ba424、テストのみ）。
- 新しい Application `codex-altbuild-probe`（ns `codex-altbuild-probe`）に一回限りの Job を 4 つ置く。仕様は vault spec.md 決まり 11〜17。
  - `b4-dockerd`: `hostUsers: false`・privileged なし・capability は許可リスト内（Pod のユーザー名前空間の中だけで効く）。daemon（overlay2→vfs→iptables なし）→ build → run → run-net → host-dev（入れ子の特権コンテナでノードのディスクが見えないこと）→ 入れ子 k3s（node Ready・Pod Running）。
  - `b4-buildkitd`: root の buildkitd を `hostUsers: false` の中で。
  - `b2-buildkit-rootless`: 設計 B2 そのまま（uid 1000、capability 追加なし、ユーザー名前空間なし）。ノードの `apparmor_restrict_unprivileged_userns=1` は変えない。
  - `b2u-buildkit-rootless`: B2 を `hostUsers: false` の中で。
  - 配置は golyat-3/4（kernel 6.8）、golyat-3 優先。runner の RBAC は増やさない（Role/RoleBinding なし、token なし、ingress 全拒否）。結果は Loki の `ALTBUILD-PROBE` 行で読む。失敗は結果として記録し Job は 0 で終わる（Argo CD を Degraded にしない）。
- 事前確認: 単体テストは実装前に失敗（3 件）、privileged・hostUsers・capability・配置・終了コードの変異で各 1 件失敗、戻すと合格（codex-workspace 全 44 件合格）。スクリプトはローカルの特権 dind で流れを確認（その基準環境では入れ子の特権コンテナから NVMe/SATA が読めて host-dev=fail、つまり現行の特権 dind の危険を再現）。
- 本番確認: Job 4 つが Complete、Loki に各 variant の `step=done`、本体 Pod 不変、runner SA の can-i（exec・pods create・ephemeralcontainers）が no。
- 後片付け: 結果を設計・Notes に記録した後、Application ごと外す PR（`argocd-prune-allow` を付ける）。
- Lean・TLA+: 不使用（外部のカーネル・CRI-O の応答で決まる一回限りの測定で、状態・順序の決まりを持たない）。chainsaw: 不使用（測る対象が本番ノードのカーネル・CRI-O そのもので、使い捨て k3s では代わりにならない。render の静的判定は unittest、RBAC は本番の can-i で確認）。

## 段階 2 の結果と 2 回目（2026-12-06, run 20261206T165623Z）

- #1773 を merge（a72ad646）。本番 1 回目（16:57〜16:58Z）: B4 の非特権 dockerd（hostUsers: false、golyat-3）で daemon（overlay2）・build・run・run-net・host-dev（`devs=none`）が pass、入れ子 k3s だけ fail（kubelet の `kubepods` cgroup が `invalid state`）。B4 root buildkitd・B2 rootless BuildKit（golyat-4、`apparmor_restrict_unprivileged_userns=1` のまま）は build pass。B2u は image の subuid が Pod の 65536 個の外で fail。本体 Pod 不変、runner の can-i は no（pods/log も no なので結果は Loki で読んだ）。
- 2 回目（この PR、仕様 決まり 18〜20）: `-1` の 4 Job を外し（子 Application の prune。親 `argocd-apps` の資源は不変）、次の 2 Job を置く。
  - `altbuild-b4-k3s-2`: 1 回目の b4-dockerd と同じ Pod の形で、入れ子 k3s を `k3s-default` と `k3s-noqos`（`cgroups-per-qos=false`・`enforce-node-allocatable=`）の 2 通り。失敗理由を読むため `cgroup-types`（型が domain でない cgroup）と `docker logs` の fatal 行を出す。run・host-dev の判定はレビュー P2 に合わせて厳しく（終了コードと完全一致、全ブロックデバイス）。
  - `altbuild-b2u-buildkit-rootless-2`: subordinate id を `user:1001:64535` に置き換えるだけ。
- 事前確認: 単体テストは実装前 4 件失敗→合格（全 47 件）。変異 4 種（host-dev を緩める・run の終了コードを無視・nodeName 指定・subgid を元に戻す）で各失敗。ローカルの特権 dind（現行相当）で k3s.sh を流し、run pass・k3s 2 通り pass・host-dev fail（NVMe/SATA と Longhorn ボリュームが読める）を確認。
- 後片付け（次以降）: 結果を記録した後、まず子の中身（Job・Namespace）を外す PR、続いて finalizer なしの Application を親から外す PR（`argocd-prune-allow: Application/argocd/codex-altbuild-probe`）の 2 段で撤去する（Application だけ先に外すと ns と Job が管理外に残るため）。

## 段階 2 の 2 回目の結果と後片付け 1 段目（2026-12-06, run 20261206T171556Z）

- #1774 を merge（80c7db8b）。本番 2 回目（17:17〜17:21Z、golyat-3、2 Job Complete）:
  - b4-k3s: daemon・run（終了コードと完全一致）・host-dev（`devs=none`）pass。入れ子 k3s は既定引数で node fail（`kubepods ... invalid state`）、`cgroups-per-qos=false` で node Ready（約 6 秒）だが Pod は sandbox 作成で runc が cgroup を当てられず Pending。cgroup 木はすべて `domain`。
  - b2u-2: newuidmap は通るが、入れ子の名前空間の内側は 0 と 1〜64535 しか持てず image の 65534 を lchown できず build fail。構造上の制約なので候補から外す（同じ用途は B4 の root buildkitd で満たせる）。
  - 本体 Pod 不変、runner の can-i はすべて no。結果は Loki で読んだ（runner の pods/log は拒否のまま）。
- 後片付け 1 段目（この PR、仕様 決まり 21）: 子 Application の中身（Namespace・NetworkPolicy・ConfigMap・Job・スクリプト）をすべて外し、render を 0 件にする。Argo CD の prune で ns ごと消える。親 `argocd-apps` の Application は残すので prune-guard の許可は不要。
- 2 段目（次）: Application を親から外す（コミットに `argocd-prune-allow: Application/argocd/codex-altbuild-probe`）。
- 残る判断（本人）: 自律 run に入れ子 k3s を残すか。残すなら、B4 では Pod の段が動かないので、別の隔離（専用ノード・VM 等、ノード全体に及ぶ変更）を検討する必要がある。残さないなら B4（build・run）＋ B6 で特権 dind を外せる見込み。いずれも本番の特権 Docker 撤去で、この票の範囲外。
- Lean・TLA+: 不使用（設定の削除のみで状態・順序の決まりを持たない）。テストは unittest（実装前 2 失敗→合格、変異 2 種で各失敗）。
- レビュー P1 対応（run 20261206T173118Z）: 対象 0 件の自動同期は `automated.allowEmpty` が無いと Argo CD に拒否され ns が残るため、子 Application に `allowEmpty: true` を追加（仕様 決まり 21 に追記）。テストは実装前 1 失敗→合格（codex-workspace 全 37 件）。

## 段階 2 の後片付け 2 段目（2026-12-06, run 20261206T173918Z）

- #1775 を merge（9dd70b9c、17:39Z）。Argo CD の prune で ns `codex-altbuild-probe` が消え、Application の管理資源が 0 件になるのを本番で確認してから、この PR を merge する。
- この PR（仕様 決まり 22）: Application `codex-altbuild-probe`（finalizer なし）を親 `argocd-apps` から外し、`argoproj/codex-altbuild-probe` を消す。コミットに `argocd-prune-allow: Application/argocd/codex-altbuild-probe`。
- テスト: unittest（実装前 2 失敗→合格、codex-workspace 全 37 件）。Lean・TLA+ は不使用（設定の削除のみで状態・順序の決まりを持たない）。
- 本番確認（merge 後）: Application が無い、ns が無い、本体 Pod 不変。

## 段階 3 B1・F2（2026-12-07, run 20261207T010856Z、本人承認 CD-02）

- 本人が「時間帯の指定なしで反映してよい」と承認（CD-02、CD-01 は取消）。入れ子 k3s の廃止・特権 Docker 撤去・F1/E1 は含まない。
- この PR（仕様 決まり 23〜28）:
  - B1: dockerd の待受を `unix:///run/docker-socket/docker.sock`（`--group=1000`）だけにし、TCP `127.0.0.1:2375` をやめる。ソケットの emptyDir は `docker`・`workspace`・`task-board-runner` だけに mount。`DOCKER_HOST` を unix ソケットに。同じ Pod の他の 14 コンテナと 3 init は Docker に届かなくなる。
  - F2: Pod の `seccompProfile: RuntimeDefault`。特権の `workspace`・`docker` はコンテナ側で `Unconfined` を明示（Kubernetes では特権コンテナは元々 Unconfined なので挙動は不変、入れ子 k3s・`docker run --privileged` も不変）。
- 事前確認: unittest は実装前 5 失敗→合格（codex-workspace 全 43 件）。手元の dind で同じ引数の dockerd を起こし、uid 1000・既定 seccomp（`Seccomp: 2`）のクライアントで build・run・ポート公開が通り、uid 2000 は permission denied、TCP の待受なしを確認。runner イメージ（sha-3fb2588）の bb・git・node・claude・codex・kubectl・gh・python3・pi・kustomize が既定 seccomp・uid 1000 で起動（すべて終了コード 0）。ユーザー名前空間の作成（`unshare -Ur`）は拒否されるが、runner・codex は OS サンドボックスを使っていないので影響なし（仕様 決まり 29）。
- 反映手順（安全な区切り）: ゲート通過後、merge をその run の最後の操作にして run を終える（Argo CD の同期で本体 Pod が 1 回再起動し、runner の prepare-shutdown が中断を記録する。再起動は image 更新で日常的に起きている経路）。
- 反映後の確認（次の run）: 新 Pod の全コンテナ Ready・runner が ticket を拾う、runner で `docker build`・`docker run`・`Seccomp: 2`、workspace（ssh 相当）で `docker version`、`127.0.0.1:2375` が接続拒否、prepull DS 不変。
- 復旧: revert を main に入れる（runner が動かなければ本人が GitHub で revert PR を merge）。特定コンテナだけ壊れたらそのコンテナだけ `Unconfined`。
- Lean・TLA+: 不使用（Pod 定義の静的な性質で、状態・順序の決まりを持たない。再起動の順序は Argo CD と kubelet、runner の中断・再開は既存の仕組み）。chainsaw: 不使用（seccomp の効き目は本番ノードの CRI-O が決めるので、使い捨て k3s の結果は代わりにならない。静的な性質は unittest、効き目は本番の `/proc/self/status` で確かめる）。
