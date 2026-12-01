# BOXP-865: VRChat アバター用 Unity Editor を lolice で動かす（段階 1・1.5）

正本の計画は Obsidian vault `Projects/vrchat-avatar-on-lolice/plan.md`（BOXP-866 で具体化）。
今回の承認範囲は **段階 1（基盤）と段階 1.5（公開サンプルの空プロジェクトでの Windows 向けビルド）だけ**。

## 変更（2 リポジトリ）

- boxp/arch
  - `docker/vrchat-unity/`: `unityci/editor:ubuntu-2022.3.22f1-windows-mono-3.2.2`（digest 固定）に
    Xvfb / openbox / x11vnc / noVNC と Unity Hub 3.22.6（Electron 版、公式 deb、sha256 固定）と gnome-keyring を足したイメージ。非 root。
    Hub 4.0.x（GPUI ネイティブ版）は Xvfb + llvmpipe で窓が黒いまま描画されなかったので使わない（ローカル検証）。
    プロジェクト・素材・認証情報は入れない（workflow で COPY/ADD を検査）。
  - `.github/workflows/build-vrchat-unity-image.yml`: `ghcr.io/boxp/arch/vrchat-unity`（main のみ push）。
  - `terraform/cloudflare/b0xp.io/vrchat-unity/`: 専用 tunnel・DNS・本人限定 Access（session 4h）・
    cloudflared の JWT 検証・SSM `vrchat-unity-tunnel-token`。lean-reading を雛形にした。
- boxp/lolice
  - `argoproj/vrchat-unity/`: namespace、PVC 2 本、Deployment `unity-editor`（replicas 0 既定、golyat-4）、
    noVNC Service（操作 6080 / 閲覧専用 6081）、cloudflared、ExternalSecret、Calico NetworkPolicy、
    段階 1.5 用の決まった操作の口（`ops/`）、README。
  - `argoproj/codex-workspace/networkpolicy.yaml`: 閲覧専用 noVNC（6081）への egress だけを追加。

## 判断

- PVC は 2 本に分ける（BOXP-865 TD-01）。`vrchat-unity-project`（/work）はプロジェクト一式で将来の
  Longhorn Backup（既存 BackupTarget default）候補。`vrchat-unity-home`（/home/unity）は Unity / VRChat の
  再利用できる認証状態と machine-id で、バックアップ対象にしない。いまはどちらにも backup job を付けない。
- runner（codex-workspace）の SA は他 namespace の exec / patch を持たないので、権限は足さない。
  replicas と段階 1.5 の試験要求（`ops/request-id`）は git の PR で切り替える。画面確認は閲覧専用 noVNC だけ。
- machine-id は HOME の PVC 上の値を subPath で `/etc/machine-id` に差し込み、hostname も固定する。
- requests は golyat-4 の空き（CPU 約 2.9 / メモリ約 27GiB）に収まる 2 CPU / 8Gi、limits 8 CPU / 16Gi。

## 段階 1.5 の流れ

1. arch の PR を merge → イメージ build・tunnel 作成。
2. lolice の PR でイメージタグを固定して merge（replicas 0 のまま）。
3. replicas 1 の PR → noVNC で Hub が出ることを確認 → Owner に Hub サインインと Personal 取得を依頼。
4. Pod 作り直しでライセンスが残ることを確認。
5. **CD-01（Unity 規約 §17.2 と AI からの自動ビルドの関係）を Owner が確認するまでは行わない。** 確認後に `ops/request-id` を変える PR → 空プロジェクト作成・SDK 3.10.1・Robot Avatar を `Build`（アップロードなし）。
6. 結果を Notes に記録し、replicas 0 に戻して報告。段階 2 以降へは自動で進まない。

## 仕様先行・Lean / TLA+ の判断

インフラ構成（マニフェスト・イメージ・Terraform）と、外部（Unity / VRChat SDK）の応答で決まる試験手順だけで、
小さな状態機械として述べられる規則が無いので、Lean モデルと TLA+ は使わない。検証は kustomize build /
kubectl dry-run / 静的ゲート / ローカルのイメージ build と起動、配備後の実機確認で行う。

## 追記（2026-11-30）Hub の Sign in が「Signing in...」で止まる件

- 原因: イメージにブラウザが無く、Hub 3.x の Sign in が外部ブラウザを開く `xdg-open https://…` で失敗していた（rc=3）。
- 対処: arch#15941（Firefox ESR を版と sha256 固定で追加し既定ブラウザにする、`unityhub://` を Hub に戻す）。
  このリポジトリではイメージタグを `sha-eff83c6` に上げ、Pod を作り直す（home PVC は残る）。
- Owner には Sign in の再試行だけを案内する（Firefox で Unity ID にログインし「Unity Hub で開く」を許可）。
  Access や認証保護の緩和、資格情報・Cookie・認証 URL の取得はしない。

## 追記（2026-12-01）Pod 作り直し後のライセンス保持の確認

- Owner が Unity Hub のサインインと Personal ライセンス取得を完了（Hub がサインイン済みであることを閲覧専用 noVNC で確認）。
- runner の ServiceAccount は `vrchat-unity` の `pods/log` を読めないので、init container `machine-id` が
  ライセンスファイルの有無（名前・大きさ・更新時刻だけ。中身は出さない）と machine-id の sha256 先頭 12 文字を
  termination message に書くようにする（`kubectl get pod` で読める）。権限は足さない。
- この PR の merge で Pod template が変わり Pod が作り直されるので、それを保持確認の作り直しとして使う。
  確認: termination message に `machine-id: kept` とライセンスファイルが出ること、作り直し後の画面で Hub がサインイン済みのままであること。
- 仕様先行の判断: 観測用の構成変更だけで状態機械として述べる規則が無いため Lean / TLA+ は使わない。
  init container のスクリプトは手元で一時ディレクトリに置き換えて、ライセンス無し／有り／想定外の場所の 3 通りの出力を確認した。

## TD-05: 公式 Unity CLI 1.1.0 を Editor 環境に入れる（Owner 選択 A）

- 範囲: イメージに CLI を入れて配備し、実環境で版と `--help` が出ること、既存 PVC・Hub のサインイン・ライセンスが
  残ることを確かめるまで。runner は CLI のログイン・Editor 操作・ビルド・VRChat 関連の操作をしない（チケットの CD-01 / CD-02）。
  CLI を使うのは Owner 本人（noVNC の端末）。
- arch: `docker/vrchat-unity/Dockerfile` に公式 apt（hub.unity3d.com、suite unstable）の `unity-cli_1.1.0_amd64.deb` を
  sha256 固定（`191c017c…497ec`。Unity の鍵 `A08C A7CD 4D00 6A41 28EC 2850 BE3E 6EA5 34E8 243F` で署名された
  InRelease → Packages の値と一致）で入れる。postinst が足す apt の更新元（`unity-cli.sources`）は消して版を固定する。
  `UNITY_CLI_SKIP_SETUP=1` で AI クライアント向けの自動設定をしない。
- 送信停止: `DO_NOT_TRACK=1`・`UNITY_NO_CLI_INVOKED_TELEMETRY=1`・`UNITY_NO_CRASH_REPORT=1`・`UNITY_NO_UPDATE_CHECK=1`・
  `UGS_CLI_TELEMETRY_DISABLED=1`・`UNITY_NO_AGENT_HINTS=1` をイメージの ENV に入れる（Pod の egress は 443 が開いているため）。
- lolice: イメージのタグ更新（Pod 作り直し）。init container が termination message に `unity-cli: version=… help-rc=…` を書く
  （一時 HOME・送信停止の環境変数つきで `--version` と `--help` だけ実行。home PVC の Hub の設定に CLI のログを書かない）。
  あわせてライセンスの確認パスを実際の置き場所 `~/.config/unity3d/Unity/licenses` に直す。
- 確認（手元、配備中イメージ sha-eff83c6 に同じ層を足したもの、`--network none`・cap-drop ALL・no-new-privileges・uid 1000）:
  init スクリプトが `unity-cli: version=1.1.0 help-rc=0 help-lines=116 has-build=1` を出し、HOME には machine-id と
  ライセンスしか残らない。CLI の無い旧イメージでは `unity-cli: not installed`。
- Lean / TLA+: イメージとマニフェストの変更だけで、状態機械として述べる規則が無いので使わない。

## 追記（2026-12-01）段階 1.5 を公式 Unity CLI の経路に置き換える（TD-06）

- Owner が公式 Unity CLI での空プロジェクトの Windows 向け試験ビルドを 1 回許可（チケット CD-03）。Unity 規約
  2026-11-16 版 §26(ii) の「本人が動かすエージェントは Unity CLI を通じて認可される」に従う（CD-04）。
  Editor を直接 `-batchmode` で起動していた旧 `request-id` 経路（`ops/run.sh`・`SmokeBuild.cs`）は使わないので消す。
- 新しい口: `ops/cli-build-id` を `none` 以外にすると ConfigMap の hash が変わり Pod が作り直され、init container
  `cli-build` が `ops/cli-build.sh` を 1 回実行する。
  1. Owner が Hub で取得したライセンスが HOME に無ければ何もしない（結果も残さない）。CLI へのサインイン・規約への同意はしない。
  2. CLI は `<版>/Editor/Unity` の形でないと Editor と認めないので、HOME の PVC に `/opt/unity` へのリンクを置いて
     `unity editors add` する。
  3. `unity projects create EmptyProject --template com.unity.template.3d --no-cloud` で `/work/.ops/cli-build/<id>/` に空プロジェクト。
  4. `unity build --target StandaloneWindows64 --output …/build-win64/EmptyProject.exe`（2022.3 は build profile が無いので CLI の従来のデスクトップ用ビルド）。
  5. 成否・CLI の error code・Editor ログのライセンス行・成果物の大きさと sha256 先頭・所要時間・cgroup の memory.peak を
     `summary.txt` と termination message（4KB 未満）に書く。アカウント名・トークン・ライセンスの中身は出さない。
- 同じ id では再実行しない（`summary.txt` の `result:` で判定）。失敗しても exit 0 で Pod は起動を続ける。
- 手元（同じイメージ、`--network none`、未ライセンス）で、ライセンス無しで何もしないこと、偽のライセンスファイルで
  CLI が Editor を起動しライセンス確認で止まり `failed at create` を書くこと、再実行しないこと、`none` で何もしないことを確認した。
- 仕様先行・Lean / TLA+: 外部（Unity CLI / Editor）の応答で決まる 1 回きりの試験手順で、述べられる状態機械の規則が
  「id ごとに 1 回」だけなので Lean・TLA+ は使わない。手元の実行で確かめる。

## 段階 1.5: CLI 試験の追加 1 回のための Pod ログ読み取り（CD-07、Owner 選択 B）

- 2 回目（`cli-win64-20261201-2`）は `projects create` が Editor を起動しないまま 30 分で打ち切られた。termination message
  だけでは create 中の CLI の待ち（auth broker への問い合わせの後に止まる）までしか分からず、手元では再現しない。
- `codex-workspace` の SA は `pods/log` の get を持たない（`kubectl auth can-i get pods --subresource=log -n vrchat-unity` = no。
  `can-i get pods/log` は subresource として解釈されず yes になるので使わない）。
- 手順:
  1. この PR: `argoproj/vrchat-unity/rbac-codex-workspace-podlog.yaml` に `pods/log` の get だけの Role と RoleBinding
     （対象は `codex-workspace/codex-workspace` の SA、vrchat-unity namespace 内だけ）を足す。exec・attach・Secret・他 namespace は含めない。
  2. merge 後、`can-i --subresource=log` が yes になり、実際に `kubectl logs -c cli-build` が読めることを確認する。
  3. 次の PR で `cli-build-id` を変えて CLI 試験を追加 1 回だけ行い、ログを見ながら止まる箇所または成果物・時間・メモリを記録する。
  4. 結果を記録したら Role と RoleBinding を消す PR を出し、Argo の prune で撤去されたこと（`can-i` = no、Role 無し）を確認する。
- 仕様先行・Lean / TLA+: RBAC の設定だけで述べられる状態機械の規則が無いため使わない。`can-i` と実際の読み取りで確かめる。

## 段階 1.5: CLI 試験の追加 1 回（CD-07、`cli-win64-20261201-3`）

- #1547 の merge 後、`kubectl auth can-i get pods --subresource=log -n vrchat-unity` = yes、`kubectl logs -c cli-build` が実際に読めることを確認した
  （同じ SA で exec・Secret・他 namespace の pods/log は no のまま）。
- この PR: `cli-build-id` を `cli-win64-20261201-3` に変え、CLI 試験を 1 回だけ行う。変更は観察のためだけ:
  - create・build の間、30 秒ごとに進み具合（メモリ、Editor.log の大きさ、動いているプロセスの名前・状態・待ち箇所、
    CLI ログの新しい行、CLI の外向き通信の宛先ホスト・状態）を標準出力に出す。出す内容は既存の `redact` を通す。
  - CLI に `--verbose --log-proxy` を付ける。`--log-proxy` の記録は終わったら HOME から消す。
- ビルドの手順（CLI の `projects create` → `build --target StandaloneWindows64`）・時間上限・1 回きりの判定は変えない。
- 結果（止まる箇所、または成果物・時間・メモリ）を記録したら、Role/RoleBinding を消す PR を出して撤去を確認する。
- 仕様先行・Lean / TLA+: 外部（Unity CLI / Editor）の応答で決まる観察用の出力追加で、述べられる状態規則が無いので使わない。

## 段階 1.5: CLI 試験の結果と Pod ログ読み取り権限の撤去（CD-07）

- 追加 1 回（`cli-win64-20261201-3`、2026-12-01 06:41:50Z 開始）のログで、`projects create` 中に CLI が D-Bus を自動起動
  （`dbus-launch`）→ `gnome-keyring-daemon` → 鍵束の解錠ダイアログ `gcr-prompter` が Xvfb 上に出たまま待つことが分かった。
  CLI 未ログインのまま、Editor は起動していない（Editor.log 0 bytes、メモリ約 114MB）。init container には鍵束を解錠する
  人も手順も無いので止まる。手元（Hub の鍵束が無い HOME）で再現しなかった理由もこれで説明できる。
- 鍵束にはサインイン済みの本人の資格情報が入っているため、runner が解錠して CLI に読ませる変更は行わない（CD-04 の代理認証の禁止）。
  次の進め方は Owner 判断とする。
- この PR: 試験のために足した `rbac-codex-workspace-podlog.yaml`（`pods/log` の get だけの Role/RoleBinding）を消し、
  Argo の prune で撤去されたこと（`kubectl auth can-i get pods --subresource=log -n vrchat-unity` = no、Role 無し）を確かめる。
  Pod は作り直されない（ConfigMap・Deployment は変えない）。
- 仕様先行・Lean / TLA+: RBAC の撤去だけで述べられる状態規則が無いため使わない。`can-i` と Role の有無で確かめる。

## 段階 1.5: Owner が作った空プロジェクトの自動ビルド（TD-08 / CD-09）

- Owner が noVNC の端末で公式 CLI の `projects create` を解錠ダイアログ無しで通し、`/work/cli-owner-test.smt83d/EmptyProject`
  ができた（2026-12-01 08:28 UTC 報告）。違いは、端末が本体コンテナの session bus（entrypoint が起動時に keyring を開いたもの）の
  中で動くこと。init container は自分で D-Bus を起動したため鍵束が閉じたままだった。
- この PR: 本体コンテナの supervisord `[program:ops]`（イメージに既にある口）が呼ぶ `run.sh` に `ops/owner-build.sh` を置き、
  `owner-build-id` ごとに 1 回 `unity build ... --target StandaloneWindows64` を実行する。`cli-build-id` は `none` にし、
  init `cli-build` は前回の owner-build の要約を termination message に出すだけにする。
- runner は鍵束の解錠・サインイン・権限追加をしない。解錠やサインインを求められて止まったら、その結果を Owner に報告する。
- 手元（同じイメージ sha-fb49929、uid 1000、cap-drop ALL、偽ライセンス）で、ops から CLI が Editor を起動し
  ライセンス確認で止まる（解錠ダイアログ無し）こと、要約・画面の xterm・同じ id での再実行なしを確認した。
- 仕様先行・Lean / TLA+: 外部（Unity CLI / Editor）の応答で決まる運用スクリプトで、述べられる状態規則は
  「id ごとに結果が無ければ 1 回」だけなので、手元の実行で確かめ Lean / TLA+ は使わない。
