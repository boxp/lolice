# codex-workspace

## Availability model

`codex-workspace` は `/home/boxp` の RWO PVC と singleton writer の整合性を優先し、`replicas: 1` / `Recreate` を維持します。workspace、Obsidian sync、Task Board draft watcher、Codex cron、Task Board runner、Docker daemon は複製しません。Dashboard は PVC を read-only mount しますが、単独で複製しても runner の可用性は改善しないため同じ Pod に置きます。

Task Board lock には downward API から渡した Pod UID (`CODEX_TASK_BOARD_OWNER_ID`) と runner instance ID を記録します。計画 rollout では runner process 自身の SIGTERM shutdown hook と container の `preStop` が `/home/boxp/.codex-task-board/terminating-owners/` に同じ owner marker を書きます。`Recreate` で旧 Pod が完全に終了した後、別 UID の新 Pod だけが marker と owner / instance の一致する lock を `interrupted` にして再受付します。marker の作成・lock acquire・最終再走査・marker 削除は PVC 上の owner guard で直列化し、削除前に `/home/boxp/.codex-task-board/owners/` の旧 owner state を `:terminated` にするため、待機していた旧 owner が marker 削除直後に lock を作ることもありません。

SIGTERM 時の終了側の動作（BOXP-252）: `task-board-runner` は `tini` を PID 1 にし、bb runner を子として起動します。runner の shutdown hook は marker を書いた後、`setsid` で起動した agent CLI の process group に TERM を送り、`CODEX_TASK_BOARD_SHUTDOWN_AGENT_GRACE_SECONDS`（既定 20 秒、上限 45 秒）だけ待ってから残りを KILL します。進行中の run は終了側が `:interrupted`（reason `planned workspace shutdown`）で記録し、Task Board のレーン・frontmatter・Notes は変更せず、lock も解放しません。lock の回収は上記の次 Pod の marker 経路に任せるため、agent や remote 推論の終了を確認できないまま別 Pod が同じ run を二重に始めることはありません。終了予算は preStop 約 3 秒 + agent 猶予 20 秒 + finalize 5 秒で、開始済みの lifecycle commit（レーン・frontmatter・summary・lock の一連の書き込み）だけは hook 開始から `CODEX_TASK_BOARD_SHUTDOWN_COMMIT_BUDGET_SECONDS`（既定 45 秒、上限 55 秒）まで待ってから抜けるため、いずれも `terminationGracePeriodSeconds: 60` の内側です。lock と一致しなかった他 owner の marker は 1 時間後に `:terminated` にして削除されます。設計正本は Obsidian `Projects/codex-task-board-runner/graceful-shutdown/design.md` です。

旧 image からの初回 rollout、SIGKILL、node 障害など shutdown hook と preStop の両方が実行されない場合は heartbeat を使います。stale timeout は 180 秒、poll は 30 秒なので、最後の heartbeat から通常 210 秒以内に lock を回収します。marker のない fresh lock、owner または instance が一致しない marker、現在の Pod UID が所有する planned-shutdown markerは回収しません。

### Rollout

force delete は使わず、通常の Argo CD sync / image updater による Deployment rollout を使います。

初回導入では、旧 manifest の `CODEX_TASK_BOARD_LOCK_STALE_SECONDS=1800` が runner の default を上書きしないよう、次の順序を必須とします。

1. [boxp/lolice PR #723](https://github.com/boxp/lolice/pull/723) を先に merge / Argo CD sync し、現行 arch image のまま Deployment を rollout します。終了する旧 Pod は新しい preStop をまだ持たないため、この1回目は marker なしの fallback になります。
2. rollout 完了後、実 Pod の stale 180 秒 / poll 30 秒を確認し、旧 lock がある場合も最後の heartbeat から約 210 秒以内に受付が再開することを確認します。
3. 上記を確認してから [boxp/arch PR #11010](https://github.com/boxp/arch/pull/11010) を merge し、image updater の rollout を許可します。この2回目に終了する Pod は preStop を持ちますが、旧 runner の `prepare-shutdown` は失敗します。それでも先に適用済みの timeout で約 210 秒以内に復旧します。
4. 新 image の起動後は SIGTERM hook と preStop が有効になり、以後の計画 rollout では owner / instance が一致する lock を即時回収します。

手順 2 が完了するまで arch PR を merge しません。arch を先に rollout すると、既存 manifest の 1,800 秒設定により初回復旧が5分を超えるためです。

```sh
NS=codex-workspace
DEPLOY=codex-workspace

kubectl -n "${NS}" get deploy "${DEPLOY}" \
  -o jsonpath='replicas={.spec.replicas} strategy={.spec.strategy.type}{"\n"}'
OLD_POD=$(kubectl -n "${NS}" get pod -l app=codex-workspace -o jsonpath='{.items[0].metadata.name}')
OLD_UID=$(kubectl -n "${NS}" get pod "${OLD_POD}" -o jsonpath='{.metadata.uid}')
STARTED_AT=$(date -u +%FT%TZ)

# Git merge / Argo CD sync または image updater の更新後
kubectl -n "${NS}" rollout status deploy/"${DEPLOY}" --timeout=5m
kubectl -n "${NS}" get pod -l app=codex-workspace \
  -o custom-columns='NAME:.metadata.name,UID:.metadata.uid,READY:.status.containerStatuses[*].ready,START:.status.startTime'
NEW_POD=$(kubectl -n "${NS}" get pod -l app=codex-workspace -o jsonpath='{.items[0].metadata.name}')
kubectl -n "${NS}" exec "${NEW_POD}" -c task-board-runner -- sh -c \
  'printf "stale=%s poll=%s\n" "$CODEX_TASK_BOARD_LOCK_STALE_SECONDS" "$CODEX_TASK_BOARD_POLL_SECONDS"'
kubectl -n "${NS}" logs "${NEW_POD}" -c task-board-runner --since-time="${STARTED_AT}" --timestamps
```

2 回目以降の計画 rollout では、実行中 run があった場合に次の log と ticket Notes を確認します。

```text
closing lock from planned owner shutdown: BOXP-N owner=<OLD_UID>
Codex run <run-id> was marked interrupted after planned workspace shutdown of owner <OLD_UID>.
```

初回 rollout で旧 lock に owner metadata がない場合は `closing stale lock` が 180 秒後に出るのが fallback の期待動作です。受付再開時間は新 Pod の `processing BOXP-N` log から計測し、停止開始から 5 分未満であること、同じ ticket の lock / run が同時に 2 個存在しないことを記録します。

### Rollback

`boxp/arch` の runner image とこの manifest は対になるため、rollback は active lock がない maintenance window で両 PR の revert を一体として適用します。image updater / Argo CD sync を調整し、旧 runner image と旧 manifest の desired revision を同じ変更単位で反映してください。旧 image だけを先行 rollout すると新 manifest の `prepare-shutdown` hook が失敗するため、単独 image downgrade は行いません。両 repository の適用を調整できない場合は downgrade せず forward fix を優先します。既存 lock の追加 EDN key は旧 runner から無視されます。

rollback 前後で `replicas: 1` / `Recreate` と RWO PVC は変更しません。適用直前に active lock がないことを再確認し、rollback 後は上記 rollout 手順と同じ観点で Pod Ready、runner log、active lock を確認します。

### Lock diagnosis and safe recovery

```sh
NS=codex-workspace
POD=$(kubectl -n "${NS}" get pod -l app=codex-workspace -o jsonpath='{.items[0].metadata.name}')
POD_UID=$(kubectl -n "${NS}" get pod "${POD}" -o jsonpath='{.metadata.uid}')

kubectl -n "${NS}" exec "${POD}" -c task-board-runner -- \
  find /home/boxp/.codex-task-board/locks -maxdepth 1 -type f -print
kubectl -n "${NS}" exec "${POD}" -c task-board-runner -- \
  find /home/boxp/.codex-task-board/terminating-owners -maxdepth 1 -type f -print
kubectl -n "${NS}" exec "${POD}" -c task-board-runner -- \
  find /home/boxp/.codex-task-board/owners -maxdepth 1 -type f -print
kubectl -n "${NS}" logs "${POD}" -c task-board-runner --since=10m --timestamps
```

lock の `:owner-id`、`:owner-instance-id`、`:heartbeat-at` と現在の `POD_UID` を比較します。current Pod UID の fresh lock は active とみなし、削除しません。別 owner の marker が lock と完全一致する場合、または heartbeat が 180 秒を超えた場合は loop の次 tick が自動回収します。marker 回収後に残る旧 owner state の `:status :terminated` は lock 再作成を防ぐ正常な tombstone です。自動回収されない場合は、まず非受付の recovery command を実行します。

```sh
kubectl -n "${NS}" exec "${POD}" -c task-board-runner -- \
  /opt/codex-workspace/task-board/task_board_runner.bb recover
```

lock の手動削除は、Deployment が 1 replica、旧 owner UID の Pod が存在しない、heartbeat が stale、`recover` が error になったことをすべて確認した場合の最終手段です。削除前に lock と run directory を退避し、対応 run の `summary.edn` を `interrupted` として残し、ticket Notes に理由を追記します。Task Board lane を source of truth とし、frontmatter や card status を古い run state から巻き戻しません。

### Node placement (BOXP-816)

`codex-workspace` Pod は golyat-4（16 コア）を優先して配置します。4 コアの golyat-1 に載っていた期間だけ、runner の負荷でノードの CPU が足りなくなり飽和警告が出ていたためです（BOXP-810）。

- 優先であり固定ではありません。`preferredDuringSchedulingIgnoredDuringExecution`（weight 100）だけを使い、`requiredDuringScheduling…`・`nodeName`・ホスト名の `nodeSelector` は置きません。
- 必須の条件は従来どおり `kubernetes.io/arch: amd64` だけです。golyat-4 が停止中・cordon 中・空き不足のときは、スケジューラがほかの amd64 ノード（golyat-1〜3）へ配置します。
- 動作中の Pod は動かしません。配置を選び直すのは Pod が作り直されるとき（image 更新・設定変更・ノード障害）だけです。退避先から golyat-4 へ自動では戻りません。
- 優先は点数の加算です。ほかの採点（空きリソースなど）の差が大きいと golyat-4 以外が選ばれることがあります。配置先は `kubectl -n codex-workspace get pod -o wide` で確認します。
- home PVC は Longhorn の RWO（`dataLocality: disabled`）で、どのノードからも接続できます。ストレージの配置はこの設定で変わりません。

例:

| 状況 | 配置先 |
| --- | --- |
| golyat-4 が Ready で空きがある | golyat-4 |
| golyat-4 が NotReady / cordon 中 | ほかの amd64 ノード |
| golyat-4 の CPU・メモリ request の空きが足りない | ほかの amd64 ノード |
| 退避先で動作中に golyat-4 が復帰 | そのまま（次の Pod 作り直しで選び直す） |

### 再起動の短縮（BOXP-1030）

仕様は vault `Projects/codex-workspace-restart/spec.md`。測り方は「旧 runner の `prepared shutdown` ログ → 新 runner の最初の `started N new ticket(s)` ログ」で、Pod の Ready だけでは復帰完了としません。

- **イメージの事前取得**: `image-prepull-daemonset.yaml`（ns `codex-workspace-prepull`、sync-wave `-2`）が amd64 全ノードへ新イメージを取得し終えてから、Argo CD は次の「更新の門」（wave `-1`）へ進み、門が開いた後に wave 0 の Deployment を更新します。旧 Pod は取得の間も作業を続けます。Deployment の tag 付きイメージを足す・変えるときは prepull 側も同じ文字列にします（`tests/codex-workspace/test_restart_path.py` が検査）。
- **停止**: 全コンテナが SIGTERM で数秒以内に終わること。PID 1 の python / bash は既定で SIGTERM を無視するので、新しい sidecar にも終了処理（`signal.signal` / `trap ... TERM`）か `tini` を付けます。
- **pull policy**: codex-workspace イメージは sha 固定 tag で配備されるため `IfNotPresent`。
- **既知の限界**: amd64 ノードのどれかが NotReady のまま、または新イメージが取得できないと、sync は wave -2 で待ち続けます（旧 Pod は動いたまま、新版の反映だけが遅れる）。`kubectl -n codex-workspace-prepull get ds codex-workspace-image-prepull` と Argo CD の sync 状態で確認し、ノード復旧か Argo CD で該当 sync を terminate して原因を直します。golyat-4 に空きがなく別ノードへ移る場合の Longhorn detach 待ち（約30秒）は残ります。

### 更新の門（BOXP-1547）

ふだんの更新は、動いている Task Board の作業（run）の切れ目に入ります。仕様は vault `Projects/codex-workspace-restart/spec.md`（R7〜R17）。

- **しくみ**: `rollout-gate.yaml` の Job `codex-workspace-rollout-gate`（Sync hook、wave `-1`）が終わるまで、Argo CD は Deployment を更新しません。待つ間、旧 Pod は動き続け、新しい run も始まります。Argo CD の画面には `waiting for completion of hook batch/Job/codex-workspace-rollout-gate` と出ます。異常ではありません。
- **開く時**: task-board-runner が 30 秒ごとに決めます。

| 門が立ってから | 開く条件 |
| --- | --- |
| 1 時間まで | 動いている run が 0 本 |
| 1〜3 時間 | 1 本以下 |
| 3〜4 時間 | 2 本以下 |
| 4 時間 | 何本動いていても開く |
| いつでも | Pod の替わらない変更、手で始めた sync、急ぎの依頼は、待たずに開く |

- **runner がいない時**: 5 分の間 runner から「待って」が届かなければ、門は自分で開きます。壊れた runner の直しは止まりません。
- **新しい版が来た時**: 待っている古い版は入れず、新しい版の取得からやり直します。Argo CD は先に古い版で 5 回やり直し（門はその度に譲る）、その後に最新の版で始めるので、取得が始まるまで 9 分ほどかかります（本番の 2 回で 548 秒と 527 秒）。この間、画面には `Retrying attempt #1` や sync の失敗が出ますが、異常ではありません。待ち時間は数え直しません。待っている変更が後の commit で取り消された時も、入れずにやり直します。
- **状態を見る**（runner の Pod の中）: `bb /opt/codex-workspace/task-board/task_board_runner.bb rollout-gate-status`。外からは `kubectl -n codex-workspace logs job/codex-workspace-rollout-gate`。
- **急いで入れる**: Pod の中なら `bb /opt/codex-workspace/task-board/task_board_runner.bb rollout-gate-open --by 名前 --reason 理由`（その後 60 分の間に立つ門も、待たずに開きます。画像ができる前に打っても効きます）。外からは `kubectl -n codex-workspace exec job/codex-workspace-rollout-gate -- sh -c 'echo urgent > /gate/open'`。動いている run は切れ、新しい Pod で最初に再開します。
- **手で延ばす**: runner を止めずに `kubectl -n codex-workspace exec job/codex-workspace-rollout-gate -- touch /gate/hold` で 5 分延びます。runner が門を開けると決めた時は止められません。
- **門をやめる**: `kustomization.yaml` から `rollout-gate.yaml` を外して merge します。待っている門が残っていれば、上のどちらかで開けます。
- **限界**: 門が待つ間は、同じ Application のほかの変更と自動修復（selfHeal）も待ちます。ノード障害や退避で Pod が消える時は、門を通りません。

### Remaining single points of failure

- 単一 `codex-workspace` Pod、RWO home PVC、配置 node
- Kubernetes control plane / Longhorn、Obsidian remote、GitHub / agent API
- Pod 再作成中の SSH / Even Terminal 切断と、agent session の非 live-migration
- SIGKILL / node 障害など shutdown hook と preStop の両方が実行されない場合の 180 秒 heartbeat fallback

## Novel Board runner

`novel-board-runner` sidecar（BOXP-246）は `Boards/Novel Board.md` を読み、`assignee::localllm`（lolice の `local-llm` / llama-server `gemma4-26b`）や `claude-*` / `codex*` が割り当てられたカードだけを起動します。image の entrypoint が `CODEX_WORKSPACE_ROLE=novel-board-runner` で `/opt/codex-workspace/novel-board/novel_board_runner.bb loop` を起動し、runner を含まない image では idle するため、sidecar の追加と image 更新はどちらの順でも安全です。

- state: `/home/boxp/.novel-board/`（0700。`work/NOVEL-N/` の原稿・挿絵、`runs/`、`locks/`、`published/`）。Task Board runner とは別 root で lock を共有しません。
- lock / heartbeat / planned shutdown は Task Board runner と同じ方式です（`CODEX_NOVEL_BOARD_OWNER_ID` = Pod UID、stale 180 秒、poll 30 秒、`preStop` で `prepare-shutdown`）。
- SIGTERM 時も Task Board runner と同じです（BOXP-252）: entrypoint が `tini -- novel_board_runner.bb loop` を起動し、hook が cloud agent の process group を TERM → `CODEX_NOVEL_BOARD_SHUTDOWN_AGENT_GRACE_SECONDS`（既定 20 秒）→ KILL、localllm の stream は閉じて `work/NOVEL-N/manuscript.partial.md` に部分出力を残します。部分出力は `manuscript.md` に昇格せず、lane / assignee / lock は次 Pod の marker 回収に任せます。llama-server 側の生成は停止を確認できないため終了側は再要求しません。
- local-llm は `--parallel 1` のため runner も localllm カードを同時に1件しか走らせません。llama-server は `codex-workspace` の NetworkPolicy で既に egress 許可済みです（`networkpolicy.yaml`）。
- 挿絵は home PVC 上の `~/.claude/skills/generate-image/generate-image.bb`（Codex 組込み image_gen）で runner が生成します。Gemini API キーは BOXP-718 で撤去済みです。
- 確認: `kubectl -n codex-workspace logs deploy/codex-workspace -c novel-board-runner --tail=50`。起動時に `novel-board runner started, ... localllm=http://llama-server.local-llm.svc.cluster.local:8080/v1 model=gemma4-26b` が出ます。
- rollback: この sidecar を deployment から削除するだけで停止します（`.novel-board` のデータは残す）。image の巻き戻しは不要です。

## Task Board Dashboard

codex-workspace Pod に同居する読み取り専用 Dashboard です。Task Board runner が PVC 上へ出力する `/home/boxp/.codex-task-board` を読み、agent run とログを PC-98 風 UI で表示します。

## Data sources

- `/home/boxp/.codex-task-board/runs/{ticket}/{run}/summary.edn`
- `/home/boxp/.codex-task-board/runs/{ticket}/{run}/events.jsonl`
- `/home/boxp/.codex-task-board/runs/{ticket}/{run}/stderr.log`
- `/home/boxp/.codex-task-board/runs/{ticket}/{run}/last-message.md`
- `/home/boxp/.codex-task-board/locks/{ticket}.edn`

実行中判定は lock file の存在を優先します。ログファイルがない run は missing として表示します。

## Local check

ローカル確認では `server.py` の ConfigMap 内容を一時ファイルへ展開し、次の環境変数で起動します。

```sh
TASK_BOARD_ROOT=/home/boxp/.codex-task-board PORT=8080 python3 /tmp/server.py
```

Kubernetes 上では `codex-task-board-dashboard` ClusterIP Service の port 8080 として公開され、Cloudflare Access GitHub login の背後で `https://codex-task-board.b0xp.io` から参照する想定です。既存の `codex-workspace` LoadBalancer Service には Dashboard port を載せません。

確認観点:

- `kubectl kustomize argoproj/codex-workspace` で manifest を生成できること。
- 空の `runs/` では `/api/runs` が空配列を返すこと。
- 完了済み run fixture では `summary.edn` から ticket / run id / agent / lane / status を表示できること。`agent` がない旧runは `-` と表示すること。
- 欠損ログでは log API が `missing: true` を返し、UI が missing 表示へフォールバックできること。
- lock file がある run fixture では status が `running` になり、`events.jsonl` / `stderr.log` / `last-message.md` を offset 付きで読めること。

## Read-only boundary

Dashboard サイドカーは `/home/boxp` PVC を `readOnly: true` で mount します。HTTP API は `GET` のみを受け付け、Task Board card、ticket file、run directory、lock file を変更しません。

## Kohako G2 Board projection (BOXP-329)

Dashboard サイドカーは別 port `8090`（Service `codex-task-board-kohako`）で、Kohako G2 BFF 向けの読み取り専用 projection だけを返します。

- `GET /api/kohako/board`（schema `kohako-board/v1`）と `GET /healthz` のみ。他の path は 404、GET 以外は 405。既存 `:8080` の runs / log API はこの port から見えません。
- 入力は vault（`KOHAKO_VAULT_ROOT`、既定 `/home/boxp/Documents/obsidian-headless/BOXP`）の `Boards/Task Board.md` と `Tickets/BOXP-N.md`。ID は `BOXP-数字` だけ、ファイルは 512KB まで読みます。
- 返すのは In Progress → Blocked → Ready → Waiting → Done（48 時間以内に更新）の最大 60 件（BOXP-912 で 30 → 60。家の休憩姿の人形のため Waiting まで届くように）と、id・title・lane・status・担当（カード / 票）と不一致 flag・priority・更新時刻・最新 Notes の時刻 / source・進捗 / 阻害 / 要判断の 80 字抜粋・読取エラーだけです。抜粋は URL の path / query、メール、`token` / `key` / `secret` / `password` の値、32 字以上の英数字列を `…` に置き換えます。阻害・要判断はキーワードによる推定です。
- NetworkPolicy で `8090` への ingress は `even-g2-lab` の `app == 'even-g2-main'`（Kohako BFF sidecar）だけに許可します。
- 試験: `python3 -B -m unittest tests/workflows/test_kohako_board_projection.py`（yq v4 が必要）。
- コードは ConfigMap の `kohako_board.py` / `server.py` なので、反映は Pod の次の再起動（image 自動更新など）時です。

## Runner Kubernetes debug access

`task-board-runner` は `system:serviceaccount:codex-workspace:codex-workspace` の projected token と `codex-workspace-kubeconfig` を使って Kubernetes API に接続します。既存の cluster-wide 権限は read-only で、debug 用の write/connect 権限は `codex-workspace` と `hermes-agent` namespace の `Role/codex-workspace-debug` に限定しています。

許可する subresource:

- `pods/exec create`: `kubectl exec` で許可 namespace 内の Pod に診断コマンドを実行する。
- `pods/log get`: exec/debug 前後のログ確認に使う。
- `pods/ephemeralcontainers patch/update`: `kubectl debug` で許可 namespace 内の Pod に ephemeral debug container を追加する。
- `pods/attach create`: `kubectl debug -it` で追加した ephemeral container に接続する。

一時コンテナの中身の制限（BOXP-1089、`ephemeral-container-guard.yaml`）:

- runner の SA が足す一時コンテナは Pod Security Standards の baseline 相当に限る（ValidatingAdmissionPolicy `codex-workspace-ephemeral-guard`）。`--profile=sysadmin`（privileged）、`general`（SYS_PTRACE）、`netadmin`（NET_ADMIN）や、許可リスト外の capability・seccomp/AppArmor の Unconfined・SELinux の user/role 指定は拒否される。`--profile=restricted`・`--profile=baseline`（・`legacy`）は使える。**runner は `--profile=baseline` を明示すること**: 本番イメージの kubectl 1.37 は `--profile` 省略時に `general`（SYS_PTRACE）を選ぶため、省略すると拒否される（hermes-agent では PSA baseline でも拒否）。strace など ptrace が要る調査は runner では行わず、本人が行う。
- 理由: ns `codex-workspace` は特権の workspace/docker コンテナのため PSA privileged のままで、BOXP-1094 以前は prepull DaemonSet（amd64 全ノード）も同じ ns にいた。制限が無いと runner は特権の一時コンテナで全ワーカーのノード root に届く。
- prepull DaemonSet（amd64 全ノード）は BOXP-1094 で ns `codex-workspace-prepull`（PSA `restricted`、runner の Role/RoleBinding なし）へ移した（設計の案 A1）。runner は読取（get/list/watch）だけで、exec・一時コンテナ・Pod 作成はできない。kustomization の namespace は `namespace-transformer.yaml`（`unsetOnly: true`）で入れ、明示した namespace を上書きしない。CI: `tests/codex-workspace/test_prepull_isolation.py`、`tests/chainsaw/codex-workspace/prepull-isolation/`。
- Docker（BOXP-1094、設計の案 B1・F2）: dockerd は TCP で待ち受けず、unix ソケット `/run/docker-socket/docker.sock`（emptyDir `docker-socket`、グループ gid 1000）だけ。ソケットを mount するのは `docker`・`workspace`・`task-board-runner` だけで、`DOCKER_HOST=unix:///run/docker-socket/docker.sock`（ssh の利用者は workspace の entrypoint が引き継ぐ）。Pod の seccomp は `RuntimeDefault`、特権の `workspace`・`docker` は `Unconfined` を明示（挙動は従来どおり）。特権でない `task-board-runner` だけは BOXP-1093（本人選択 A）で `Unconfined`（localllm-coder の閉じ込めが user namespace を使うため。uid 1000・capability 全 drop・権限昇格なしは維持）。あるコンテナが RuntimeDefault で動かない時は、そのコンテナだけ `seccompProfile: Unconfined` を付ける。RuntimeDefault の下では特権でないコンテナ（runner など）でユーザー名前空間を作れない（`unshare -Ur` 不可）。runner は例外的に Unconfined なので作れる。CI: `tests/codex-workspace/test_docker_socket_seccomp.py`。
- 本人（管理者）や Argo CD の要求は対象外。ns `hermes-agent` は PSA `enforce=baseline` なので、そちらは誰でも特権の一時コンテナを足せない。
- 仕様: vault `Projects/codex-workspace-least-privilege/spec.md`。CI: `tests/chainsaw/codex-workspace/ephemeral-guard/`。

許可しない subresource/verb:

- `pods create/update/delete`: `kubectl debug --copy-to` や任意 Pod 作成は許可しない。
- `secrets get/list/watch`: Secret の直接参照は許可しない。

RBAC では Pod label selector を強制できないため、対象 Pod の境界は `codex-workspace` / `hermes-agent` namespace と ServiceAccount によって管理します。これらの namespace には debug 対象外の workload を同居させない運用にします。対象コンテナに mount 済み、または env として注入済みの Secret、ServiceAccount token、PVC、到達可能なクラスタ内 network resource は `exec` / `debug` から参照できます。`hermes-agent` Pod の `cloudflared` sidecar には tunnel token が注入されているため、`hermes-agent` namespace の exec 権限はその token 露出リスクを含むものとして扱います。

確認コマンド:

```sh
SA=system:serviceaccount:codex-workspace:codex-workspace

kubectl auth can-i create pods --subresource=exec -n codex-workspace --as="${SA}"
kubectl auth can-i get pods --subresource=log -n codex-workspace --as="${SA}"
kubectl auth can-i patch pods --subresource=ephemeralcontainers -n codex-workspace --as="${SA}"
kubectl auth can-i update pods --subresource=ephemeralcontainers -n codex-workspace --as="${SA}"
kubectl auth can-i create pods --subresource=attach -n codex-workspace --as="${SA}"
kubectl auth can-i create pods --subresource=exec -n hermes-agent --as="${SA}"
kubectl auth can-i get pods --subresource=log -n hermes-agent --as="${SA}"
kubectl auth can-i patch pods --subresource=ephemeralcontainers -n hermes-agent --as="${SA}"
kubectl auth can-i update pods --subresource=ephemeralcontainers -n hermes-agent --as="${SA}"
kubectl auth can-i create pods --subresource=attach -n hermes-agent --as="${SA}"
kubectl auth can-i create pods -n codex-workspace --as="${SA}"
kubectl auth can-i create pods -n hermes-agent --as="${SA}"
kubectl auth can-i get secrets -n codex-workspace --as="${SA}"
kubectl auth can-i get secrets -n hermes-agent --as="${SA}"
kubectl auth can-i create pods --subresource=exec -n default --as="${SA}"
kubectl auth can-i patch pods --subresource=ephemeralcontainers -n default --as="${SA}"
```

`pods/exec` の形で書くと「exec という名前の Pod」と読まれて `no` になるので、`--subresource` で書きます。
期待値は `codex-workspace` と `hermes-agent` namespace の `pods/exec`、`pods/log`、`pods/ephemeralcontainers`、`pods/attach` が `yes`、Pod 作成、Secret 参照、その他 namespace の exec/debug/attach が `no` です。

`can-i` は RBAC だけを見るので、一時コンテナの中身の制限（上記 VAP）は `kubectl debug --as="${SA}" --profile=sysadmin ...` が `codex-workspace-ephemeral-guard` で拒否されることで確かめます。

実操作確認:

```sh
POD=$(kubectl -n codex-workspace get pod -l app=codex-workspace -o jsonpath='{.items[0].metadata.name}')
kubectl -n codex-workspace exec "${POD}" -c workspace -- id
kubectl -n codex-workspace debug "${POD}" -it --image=docker.io/library/busybox:1.37 --target=workspace --profile=baseline -- /bin/sh
HERMES_POD=$(kubectl -n hermes-agent get pod -l app=hermes-agent -o jsonpath='{.items[0].metadata.name}')
kubectl -n hermes-agent exec "${HERMES_POD}" -c hermes-agent -- id
kubectl -n hermes-agent debug "${HERMES_POD}" -it --image=docker.io/library/busybox:1.37 --target=hermes-agent --profile=baseline -- /bin/sh
kubectl -n default exec deploy/some-target-outside-debug-scope -- id
```

監査は kube-apiserver audit log で（BOXP-1087 の調査時点で apiserver に audit のフラグが無く、記録は取れていない見込み） `user.username=system:serviceaccount:codex-workspace:codex-workspace` と `objectRef.subresource` (`exec`, `attach`, `log`, `ephemeralcontainers`) を確認します。Task Board 側の `/home/boxp/.codex-task-board/runs/{ticket}/{run}/events.jsonl`、`stderr.log`、`last-message.md` と突き合わせると、ticket/run 単位で誰がどの runner からどの Pod に操作したかを追えます。ただし audit log が無い現状では API 側の記録が無く、共有 ServiceAccount の操作を run に帰属できないため、確認できるのは run 側（events.jsonl など）に記録された操作だけです。

### Dashboard ConfigMap

`task-board-dashboard` sidecar は `/app`（`dashboard-configmap.yaml`）を process 起動時にだけ読み込みます。ConfigMap volume は Pod 内で更新されますが、実行中の process には反映されません（BOXP-329 の Kohako Board projection `:8090` はこのため未稼働のままでした）。

`dashboard-configmap.yaml` の `server.py` / `kohako_board.py` などを変更するときは、同じ PR で `deployment.yaml` の Pod template annotation `codex-workspace.boxp.tk/dashboard-config-revision` を更新し、上記の通常 Argo CD sync による計画 rollout で反映します。進行中の Task Board run は planned shutdown として `interrupted` 記録され、新 Pod が即時に再受付します。

### BOXP-463: Gemini API 前払い残高

`/home/boxp/.codex-task-board/ai-ops/gemini-prepaid/` の `baseline.json` は `{"schema":"gemini-prepaid-baseline/v1","amount":12.34,"currency":"USD","observed_at":"2026-11-07T18:40:00Z","source":"ai_studio_ui_owner"}` 形式。Owner が AI Studio の Billing タブで残高を確認し、agent がファイルを書き換える。購入・付与・失効の後にも再確認して更新する。`usage.jsonl` は呼び出しごとに `{"ts":"2026-11-07T19:00:00Z","client":"studio","model":"gemini","estimated_cost":0.13,"currency":"USD","basis":"estimate"}` のような JSON 行を記録する（basis は estimate または actual）。 基準を設定したら利用が無くても空の `usage.jsonl` を作成すること。`usage.jsonl` が無い・読めない場合は利用額不明として state `usage_ledger_missing` になり、推計残額は出さない（利用 0 とは扱わない）。さらに利用記録元（BOXP-441 の Kohako Studio 等）が基準時刻以前から全 Gemini 呼出しを `usage.jsonl` に記録していることを `coverage.json`（`{"schema":"gemini-prepaid-coverage/v1","clients":["kohako_studio"],"recording_since":"2026-11-07T19:00:00Z"}`、UTC）で宣言するまでは state `usage_coverage_unconfirmed` とし推計残額は出さない。`recording_since` が基準の `observed_at` より後なら未確認のまま。記録処理を接続していない client がある間は coverage.json を作らない。

Google の実残高は公式 API がなく自動取得不能。基準値からこの環境で基準後に記録された利用額を差し引いた値は推計であり、他 client・project、課金遅延、購入・付与、12か月後の失効、価格改定は反映されない。未取得をゼロや十分な残高と解釈しない。推奨アラート（未配備）は推計残額 5 USD 未満、基準が7日超、推計状態が ok 以外、sidecar 不在。

### BOXP-803: Grafana 読み取りキーの置き場所

Grafana の読み取りキー（Secret `codex-workspace-grafana`、Viewer）は、エージェントが動くコンテナ（`workspace`・`codex-cron-scheduler`・`task-board-runner`）の環境に置きません。環境変数にあると、エージェントの子プロセスが全部それを受け継ぎ、`env` などの診断出力から会話の文脈や run 記録に入るためです（BOXP-786 で発生）。

- キーを持つのは `grafana-auth-proxy`（Envoy、`127.0.0.1:13000`）と、記録を外へ出す前の伏せ字に使う `task-board-langfuse-exporter` だけ。
- エージェントのコンテナは `GRAFANA_URL=http://127.0.0.1:13000` へ送り、`grafana-auth-proxy` が `Authorization` を本物のキーに置き換えます。`GRAFANA_SERVICE_ACCOUNT_TOKEN` は秘密でない固定値 `injected-by-grafana-auth-proxy` です（既存の利用側が空を「使えない」と判定するため名前だけ残す）。既存の `curl -H "Authorization: Bearer $GRAFANA_SERVICE_ACCOUNT_TOKEN" "$GRAFANA_URL/..."` はそのまま動きます。
- Grafana MCP は Pod 内の `grafana-mcp`（`http://127.0.0.1:13001/mcp`、書き込み無効、Hermes と同じ版）で、キーは持たず `grafana-auth-proxy` 経由で読みます。Codex は `~/.codex/config.toml` の `[mcp_servers.grafana]` を `url = "http://127.0.0.1:13001/mcp"` にします（Pod の外のイメージを `docker run` する旧設定は、キーを受け取れないので使えません）。
- 読める範囲は変わりません（キーの権限と NetworkPolicy は同じ）。防ぐのは「うっかり混入」で、Kubernetes の権限で Secret を読むような意図した取得は別の境界（RBAC）です。
- これらのコンテナにキーを戻す変更、`shareProcessNamespace`、Envoy の admin / access log の追加は `tests/codex-workspace/test_grafana_auth_proxy.py` が落とします。決まりは vault の `Projects/codex-workspace-grafana-credential/spec.md`。

反映後の確認（値は出さない）:

```sh
# エージェントのコンテナ: 固定値であること（長さ 30）と、proxy 経由で読めること
printenv GRAFANA_SERVICE_ACCOUNT_TOKEN | wc -c
curl -s -o /dev/null -w '%{http_code}\n' "$GRAFANA_URL/api/datasources"
```
