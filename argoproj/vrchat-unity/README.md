# vrchat-unity（BOXP-865）

VRChat アバター用の Unity 2022.3.22f1 Editor を lolice の中で画面付き（Xvfb + noVNC）で動かす。
計画の正本は Obsidian vault の `Projects/vrchat-avatar-on-lolice/plan.md`。このディレクトリは
段階 1（基盤）と段階 1.5（公開サンプルの空プロジェクトでのビルド試験）、段階 2（BOXP-884、実プロジェクトの搬入・取り込み）の前提確認を扱う。

## 構成

| もの | 中身 |
|---|---|
| `deployment.yaml` `unity-editor` | `ghcr.io/boxp/arch/vrchat-unity`（boxp/arch `docker/vrchat-unity`）。Unity 本体・Hub・画面まわりだけで、プロジェクトや認証情報は入っていない。golyat-3 固定・`gpu.intel.com/i915` 1 つ（BOXP-920 CD-11: Hub を VirtualGL 経由で起動し Editor を内蔵 GPU で描く。仕様 vault `Projects/vrchat-avatar-on-lolice/gpu-trial-spec.md` §7）、**既定 replicas 0** |
| `pvc.yaml` `vrchat-unity-project`（100Gi, `/work`） | プロジェクト・Library・ビルド成果物。将来 Longhorn 標準 Backup（既存 BackupTarget default）の対象候補。**いまは backup の recurring job を付けていない** |
| `pvc.yaml` `vrchat-unity-home`（20Gi, `/home/unity`） | Unity Hub のサインイン・Unity ライセンス、VRChat SDK のログイン Cookie、EditorPrefs、固定 machine-id。**バックアップ対象にしない** |
| `service.yaml` `novnc`（6080） | 操作できる noVNC。`vrchat-unity.b0xp.io`（本人限定 Access + cloudflared の JWT 検証）からだけ届く |
| `networkpolicy.yaml` | ingress は上の 2 経路だけ。egress は DNS とクラスタ外の 443 だけ |
| `ops/` | 決まった操作の口。`owner-build-id` を変えると本体コンテナの ops が公式 Unity CLI で Owner のプロジェクトを 1 回ビルドする（`cli-build-id` は旧 init 経路、いまは `none`） |
| `hanei/` | ひとはこの反映の、常設の仕組み（BOXP-1548）。1回限りの許可がある間だけ動く。**まだつないでいない** |

## 起動と停止

golyat-3 の CPU（4 コア）と i915（1 つ）を占めるので、使うときだけ起動する。Argo CD の selfHeal が
git の値に戻すため、`kubectl scale` ではなく **`deployment.yaml` の `replicas` を PR で 1 / 0 に切り替える**。

起動後、`https://vrchat-unity.b0xp.io/vnc.html?autoconnect=1&resize=remote` を開く。
デスクトップの右クリックメニューから Unity Hub と端末を開き直せる。

## Unity ライセンス（Owner の操作）

1. noVNC で Unity Hub にサインインする（Unity のパスワードはクラスタ・vault・git に置かない）。
2. Hub の Preferences → Licenses から Personal ライセンスを取得する。
3. ライセンスは `/home/unity/.local/share/unity3d/`（HOME の PVC）に残る。machine-id とホスト名は
   固定しているので、Pod を作り直しても外れない想定（段階 1 で確かめる）。
   Pod を作り直したときは、init container `machine-id` がライセンスファイルの有無（名前・大きさ・更新時刻だけ）と
   machine-id の sha256 の先頭を termination message に書くので、`pods/log` 権限が無くても次で確かめられる:
   `kubectl -n vrchat-unity get pod -l app=unity-editor -o jsonpath='{.items[0].status.initContainerStatuses[0].state.terminated.message}'`
4. やめるときは Hub からサインアウトしてライセンスを返す。

Editor は `/opt/unity/Editor/Unity`（Hub の「Locate」で指定できる）。

## 段階 1.5: 空プロジェクトでのビルド試験（公式 Unity CLI）

> BOXP-865 CD-03/CD-04: Owner が公式 Unity CLI での試験ビルドを許可（Unity 規約 2026-11-16 版 §26(ii)）。
> Editor を直接起動する旧 `request-id` 経路は使わない（消した）。CLI へのサインイン・規約への同意を代行しない。

`ops/cli-build-id` を `none` 以外（例 `cli-win64-20261201-1`）にして replicas 1 で起動すると、init container
`cli-build` が `ops/cli-build.sh` を 1 回実行する（Hub・noVNC はその後に起動する）。

1. Hub で取得済みのライセンスが HOME に無ければ何もしない
2. イメージの Editor を CLI に登録（`~/.vrchat-unity/editors/2022.3.22f1` → `/opt/unity` のリンク）
3. `unity projects create` で `/work/.ops/cli-build/<id>/EmptyProject` に空の 3D プロジェクト（Unity Cloud に繋がない）
4. `unity build --target StandaloneWindows64` で `/work/.ops/cli-build/<id>/build-win64/` に Windows 向けビルド

結果は `/work/.ops/cli-build/<id>/`（`summary.txt`・CLI の json・Editor ログ）に残り、要約は次で読める:
`kubectl -n vrchat-unity get pod -l app=unity-editor -o jsonpath={.items[0].status.initContainerStatuses[1].state.terminated.message}`
同じ id では再実行しない。やり直すときは id を変える。
同じ id で Pod が作り直されたときは再実行せず、失敗した回なら原因を読むための要点（ファイル一覧、create の Editor ログ・CLI ログ・Licensing Client ログの末尾。token・cookie などを含む行は出さず、メールアドレス・URL・長い英数字列は伏せる）を要約に足す。

### Owner が作ったプロジェクトのビルド（TD-08 / CD-09）

init container では CLI が自分で D-Bus を起動し、鍵束（Hub のサインイン情報）の解錠ダイアログを待って止まった
（`cli-win64-20261201-3`）。そこで `cli-build-id` は `none` にし、本体コンテナ `unity` の supervisord
`[program:ops]` が呼ぶ `run.sh`（`ops/run.sh`。`ops/owner-build.sh` → `ops/sdk-probe.sh` の順に呼ぶ）でビルドする。本体コンテナはイメージの entrypoint が
起動時に開いた session bus の中で動き、Owner が同じ環境の端末で CLI の `projects create` を通している。
runner は鍵束の解錠・サインインを一切しない。求められたら打ち切りで止まり、その結果を残す。

- `ops/owner-build-id` が `none` 以外で、その id の `summary.txt` に結果が無いときだけ、Pod の起動から約 90 秒後に
  `unity build /work/cli-owner-test.smt83d/EmptyProject --target StandaloneWindows64` を 1 回実行する（上限 45 分）。
- ビルドの前に `ProjectSettings/EditorBuildSettings.asset` の有効なシーンを数え、1 つも無ければ `Assets` 配下のシーン（`*.unity`、最大 20）を登録する（元のファイルは `<id>/EditorBuildSettings.asset.orig` に控える）。2022.3 の CLI の build は従来のデスクトップ用ビルドで EditorBuildSettings のシーンを使い、空だと `'' is an incorrect path for a scene file` で失敗するため（`owner-win64-20261201-1`）。シーンが 1 つも無ければビルドせずに止める。
- 同じ id の試行が始まったのに結果が無いまま Pod が作り直された・止められたときは、`result: interrupted` を書いて再実行しない（原因を確かめずに同じ試行を繰り返さない）。もう一度試すときは id を変える。
- 成果物・ログ・要約は `/work/.ops/owner-build/<id>/`。進み具合は画面の xterm（閲覧専用 noVNC で見える）に出る。
- 要約は次に Pod が起動したとき init container `cli-build` の termination message（`initContainerStatuses[1]`）に出る。
- やり直すときは id を変える（回数の上限は無いが、同じ失敗を根拠なく繰り返さない）。

## 段階 2 の前提確認: VRChat SDK をログイン無しで確かめる（BOXP-884）

空の Unity プロジェクトの Windows ビルド（段階 1.5）は VRChat SDK を含まない。実プロジェクトを搬入する前に、
SDK 固有の前提を **公開されているものだけ** で確かめる。`ops/sdk-probe-id` を `none` 以外にすると、本体コンテナの
ops（`ops/sdk-probe.sh`）が Pod の起動ごとに 1 回だけ次を行う（同じ id は再実行しない。途中で Pod が作り直されたら
`result: interrupted`）。

1. `/work/.ops/sdk-probe/<id>/SampleAvatarProject` に、Owner の空プロジェクト（Assets・Packages・ProjectSettings
   だけ）を写し、VRChat 公式 VPM リポジトリの zip（`com.vrchat.base` / `com.vrchat.avatars` 3.10.1、
   `com.vrchat.core.vpm-resolver` 0.1.29。sha256 をスクリプトに固定。実プロジェクトの同梱版と同じ中身）と
   確認用 Editor スクリプト `ops/BoxpSdkProbe.cs` を足す。購入素材・staging・既存プロジェクトは使わない。
2. `unity run`（batch mode）: 初回 import とコンパイル、SDK の型、シェーダーコンパイラプラグイン（Linux 用 `.so`）の
   import 設定、`/work` が noexec でないこと、SDK 同梱の公開サンプル（Robot Avatar PC）のシーンとアバターを確かめる。
   ここで止まったら画面付きの確認はしない。
3. `unity open`（画面付き、Windows ターゲット）: SDK パネルを開き（未ログインのまま）、公開 API の
   `TryGetBuilder<IVRCSdkAvatarBuilderApi>` と `Build(GameObject)`（ビルドだけ）でサンプルを `.vrca` にする。
   `BuildAndUpload`・ログイン・著作権同意は一切呼ばない。その後 `SDK_PROBE_GUI_HOLD`（既定 900 秒）だけ画面を
   残し（閲覧専用 noVNC で確かめる）、Editor を閉じる。

判定（`sdk-probe.sh` の `batch_failures` / `gui_panel_failures` / `build_failures`、試験は
`tests/vrchat-unity/sdk-probe-judge-test.sh`）:

- batch は終了コード 0・`done`・例外行なし・SDK の型がすべて found・サンプルのシーンが開きアクティブなアバターが
  あるときだけ画面付きへ進む。どれかが欠けたら `result: batch probe failed` で止まる。
- 画面付きは `done`・例外行なし・パネルの窓が開いたときだけ合格。そうでなければ `result: failed`。
- `result: ok` は、さらに `TryGetBuilder` が True・`build: ok`・Editor が成果物を確認・`artifact/` に空でない
  `.vrca` があるときだけ。パネルは開いたがビルドの成果物を確かめられないときは `result: panel-only`。

結果は `/work/.ops/sdk-probe/<id>/summary.txt`（成果物は `artifact/`、PVC の外へ出さない）。次に Pod が起動したとき
init container `cli-build` の termination message（`initContainerStatuses[1]`）に要約が出る。

## 段階 2: 実プロジェクトの搬入（BOXP-884）

staging（codex-workspace PVC の原本。読むだけ）を project PVC へ **クラスタ内だけ** で写す。仕様は vault
`Projects/vrchat-avatar-on-lolice/intake-spec.md`、試験は `tests/vrchat-unity/intake-test.sh`。

1. `ops/intake-id` を `none` 以外にすると、本体コンテナの ops（`ops/intake.sh`）が TCP 6090 で接続を 1 本だけ待つ
   （既定 7200 秒。届くのは一時 NetworkPolicy で codex-workspace の Pod からだけ）。
2. runner が `scripts/vrchat-unity/intake-send.sh send <staging のディレクトリ> <unity-editor の Pod IP>` で送る。
   送り手が数えた件数・総バイト数・sha256 一覧のハッシュ（`BOXP-INTAKE-EXPECTED`）を同じ tar に入れる。
3. 受け手が同じ 4 値を数え、すべて一致したときだけ `/work/projects/<name>` に置く。一致しない・余計なものがある・
   置き先が既にあるときは置かない（`/work/.ops/intake/<id>/incoming` に残す）。結果の行は同じ接続で送り手へ返し、
   次の Pod 起動時に init `cli-build` の termination message にも出る。同じ id は再実行しない。
4. 終わったら次の PR で `intake-id` を `none` に戻し、6090 の一時ルール（このディレクトリと codex-workspace の
   `networkpolicy.yaml`）を消す。

## home の Editor 撤去（BOXP-884 TD-03/TD-04、Owner 承認 CD-02・CD-04）

公式 unity-cli の既定（`$HOME/Unity/Hub/Editor`）に、本人の `projects create` 時に別版 Editor 6000.6.11f1 が入り、
home PVC（20Gi）の約 17GB を使っていた（1 回目 `prune-20261201-1` は 2022.3.22f1 の重複と見込んで refused）。
ops は常に `--editor-path` でイメージの `/opt/unity`（2022.3.22f1）を使う。`ops/home-editor-prune-id` を `none` 以外にすると、
init `cli-build` の先頭（本体コンテナの起動前）で、未使用（リンク・プロセス・ライセンスらしいファイルが無いこと）を
確かめてから `~/Unity/Hub/Editor/6000.6.11f1`（`PRUNE_VERSION`）だけを id ごとに 1 回消す。`/work/cli-owner-test.smt83d` の
EmptyProject はこの版で開けなくなる（Owner 了承済み）（`ops/home-editor-prune.sh`）。キャッシュ・`~/My project`・
ライセンス・`/work` には触れない。結果（回収量・残り・`cd01: met`・ライセンス不変）は termination message の先頭に出る。
以後 Hub GUI で Editor を足すときも `/opt/unity` を使い、home には入れないこと。

## 段階 4 の事前確認: Owner 立ち会いの初回アップロード（BOXP-920）

仕様は vault `Projects/vrchat-avatar-on-lolice/upload-prep-spec.md`、試験は `tests/vrchat-unity/upload-prep-test.sh`。
`ops/upload-prep-id` を `none` 以外にすると、本体コンテナの ops（`ops/upload-prep.sh`）が Pod の起動ごとに 1 回だけ、
**読み取りの確認をして Editor を必ず閉じる**（BOXP-921 停滞レビュー 案 B。引き渡し後に動き続ける処理は置かない）。

1. avatar-build と同じ前提を確かめ、SampleScene.unity の sha256 を `/work/.ops/upload-prep/<id>/` に記録する。
2. Editor を batch mode（`unity run -executeMethod`、Windows ターゲット）で起動して SampleScene を開き、完全一致名 1 体・記述子・PipelineManager・blueprintId `avtr_6b1ce8f3…` を照合する。
3. SDK 公開の `AvatarPerformance.CalculatePerformanceStats`（PC）で総合ランクと Good より悪いカテゴリを記録する（SDK パネルの Builder タブと同じ計算）。
4. SDK 公開の `PerPlatformOverrides.GetPlatformOverrides` で対象の Per-Platform Override の有無を記録する（1 件でもあれば不合格）。
5. シェーダーコンパイラプラグインを今回の Editor 自身が `dlopen` で読み込めて自分の maps に載ったこと、今回の Editor ログに読み込み失敗が無いことを確かめる。
6. **保存せずに Editor を終了**し、今回の Editor（コマンドラインに今回の `-boxpPrepOut` を持つプロセス）が残っていれば閉じる。シーンの sha256 を開始前と比べる。
   変わっていても **戻さない**（`failed:` にして本人に知らせる）。一時パッケージを片付けられなかったときも `failed:` にする。

SDK パネルを開かない。画面付きだと Unity が前回のレイアウトを復元して SDK パネルが開き、保存済みのログインが再開され得るので、batch mode で動かし、
ログインしていない・SDK パネルの窓が無いことを合格の条件にする。ログイン・Build・アップロード・著作権同意・公開設定の変更・シーンの保存はしない。
Editor 側のスクリプトは `-executeMethod` でだけ動くので、本人が開いた Editor では何もしない。
開始時に一時パッケージ `Packages/jp.boxp.ops-probe`・同じプロジェクトの Editor があれば、触れずに `precondition failed` で止まる。
一時パッケージを消すのは、そのプロジェクトを開いている Unity の中だけ（BOXP-920 CD-05）。確認の Editor が終了直前に自分で消し、
途中で Pod が止まった回の残りは、次の起動で片付け専用の batch Editor（`-executeMethod BoxpUploadPrep.Cleanup`）を起動して消させてから `result: interrupted` を書く（シーンは比べて記録するだけ）。
Unity は同じプロジェクトを 2 つ目の Editor で開かないので、片付けと本人の Editor は順序によらず重ならない。シェルは一時パッケージを消さない。
同じプロジェクトの Editor が見えれば片付けの Editor を起動せず（`probe-package=kept-editor-open`）、開けなかったときは `kept-not-removed (...)` と記録し、次の Pod 起動でやり直す。やり直すときは id を変える。
結果は Pod の起動のたびに noVNC の xterm `upload-prep <id>` に出る（終わった後の再起動でも）。

### Owner の手順（noVNC）

1. `https://vrchat-unity.b0xp.io/vnc.html?autoconnect=1&resize=remote` を開き、右下の xterm `upload-prep <id>` に
   `result: checks ok`・ランク・`platform-overrides: none` が出ていることを見る。`failed:` なら進まずに知らせる。`result:` が出るまで Editor を開かない。
   Unity が「another Unity instance is running with this project open」で開けないときは確認・片付けの Editor が動いているので、閉じて `result:` を待ってから開き直す。
2. デスクトップの右クリックメニューから Unity Hub を開き、プロジェクト `vrchat_9-Migrated-Migrated`（Editor 2022.3.22f1）を開く（数分かかる）。
3. `Assets/Scenes/SampleScene` を開き、Hierarchy で `一箱-春浦-2024-05-30-001-PS-FTTemplate(VRChat)` を選ぶ。Inspector に **Per-Platform Overrides** の設定が無く、
   **Pipeline Manager** の Blueprint ID が `avtr_6b1ce8f3` で始まることを見る。
4. `VRChat SDK > Show Control Panel` を自分で開き、ログインする（パスワード・2 段階認証は本人だけ。以前のログインが残っていれば自動で再開されることがある）。
5. 上書き先の照合（SDK 3.10.1 の Builder タブには Blueprint ID の表示欄が無い）: Builder タブの選択欄がこの 1 体で、情報欄の名前・サムネイルが現用のものと一致し、
   **Content Manager** タブに同じ ID のアバターがあること。どれかが一致しない・不明なとき、検証欄・アップロード中に警告・エラー・制限の表示が出たときは、
   アップロードせずに止めて知らせる（判断できない表示も止める側に倒す）。
6. アップロード前に控える（本人の手元に）: Builder タブ情報欄の **Last Updated**・**Version**・**Visibility**（Private/Public）と、
   Content Manager の Avatars の **並び順（上から名前）と数**（Content Manager は更新の新しい順に並ぶが日時は表示しない）。
7. 名前・説明・公開設定・タグ・サムネイルは変えずに Build Type が `Build & Publish Your Avatar Online`、**Platform(s) が Windows だけ**であることを見て
   **`Build & Publish`** を押す（`Multi-Platform Build & Publish` と出ていたら Windows だけに直す）。著作権同意の窓は本人が読んで押す。

更新後の確認（本人が行い、結果を知らせる）:

1. Builder タブ情報欄の **Last Updated** が今回の時刻に変わり、**Version** が控えより 1 増え、**Visibility** が控えと同じこと。
2. Content Manager を再読み込みし、対象 `avtr_6b1ce8f3…` が一番上に来て、ほかのアバターの名前・数・並び順が控えと同じこと。
3. VRChat PC 版でこのアバターに切り替え（必要ならアバター一覧を再読み込み）、鏡で見た目（衣装・髪・顔・シェーダーの欠けやピンク表示が無いこと）と
   動作（表情・ハンドジェスチャー・Expression メニュー・揺れもの・歩き）を確かめ、PC 版のパフォーマンスランク表示も控える。
4. どれかが違う・崩れていれば、アップロードし直さずに知らせる（原本・ほかのアバター・公開設定には触れない）。シーンは保存しない（Don't Save）。
   ログインを残したくなければ SDK パネルでログアウトする。段階 5（Quest/Android）は対象外。

## 守ること

- プロジェクト・購入素材・ビルド成果物・認証情報をイメージ・git・vault に入れない。
- VRChat へのログイン・アップロード・著作権同意は agent・スクリプトが行わない（段階 4 で Owner が noVNC で行う）。
  例外は、本人が1件ごとに承認した新規・非公開の送信だけ（BOXP-1409、BOXP-1436、BOXP-1397）。その時も、ログインと著作権同意の窓は本人だけが操作する。
- SDK を改変しない。非公式のアップローダや規約の迂回をしない。

## 将来のバックアップ（いまは設定しない）

- 対象は `vrchat-unity-project` だけ。`vrchat-unity-home` は対象外。
- 既存 BackupTarget `default`（S3、`argoproj/longhorn`）を使い、プロジェクト PVC にだけ backup の
  recurring job を付ける想定。
- 復元確認: 別名の PVC に復元し、ファイル数・総バイト数・全ファイルの sha256 一覧が元と一致すること、
  復元先でプロジェクトが開けることを確かめる。

## 撤去

`argoproj/kustomization.yaml` から `vrchat-unity/application.yaml` を外す。PVC は Prune=false なので
残る。消すときは中身を確かめたうえで手で消す。

## Editor.log の 1 回読み（BOXP-920 TD-05・TD-06・TD-08、一時・撤去済み）

Job `editor-log-read-20261203-1`・`editor-log-read-20261204-1`・`editor-log-read-20261204-2`（Editor.log 1 ファイルだけを readOnly で要約し終了メッセージに出す）をそれぞれ 1 回だけ動かし、
結果を票 BOXP-920 に記録したうえで Job・NetworkPolicy・ConfigMap を git から外した（Argo の prune で消える）。再び読む場合は新しい名前で新しい PR を出す。

## 一回限りの処理の受け口（BOXP-1409）

ConfigMap `vrchat-unity-oneshot` がある間だけ、ops の最後に中の `run.sh` が動く。普段は無く、受け口は空のまま何もしない。
名前に hash を付けないので、中身を直しても外しても Pod は作り直されない（反映は1分ほど）。

BOXP-1409 では、本人が承認した「おかえりの一室」1件の新規・非公開の送信にだけ使い、2026-12-25 に送信を確かめて外した（中身は lolice #2167）。
Deployment の受け口は、外すと Pod が作り直されるので空のまま残す。次に使うときも、中身ごとに本人の承認が要る。

## ひとはこの訓練着の検査と、新しい1体の送信（`hitohako/`、BOXP-1530、一時）

1回限りの作業。本人が BOXP-1530 で反映を承認した後にだけ反映する（反映すると `unity-editor` の Pod が1回作り直され、組み立てが始まる）。7着目の訓練着 v3（`hitohako/sets.tsv`。ぐるぐる目と頬の赤み入り）を、本人の VRChat へ、**非公開の新しいアバターとして1体だけ**足す。いまある7体は更新も削除もしない。
仕様は vault `Projects/hitohako-3d/vrchat-upload-spec.md` の12節（順番と片付けは3〜6節と11節）。上の受け口で `hitohako/run.sh` が動き、次の段を流す。

1. `build`: 編集用のプロジェクトに `Assets/HitohakoKunren3` を置き、新しい場面 `Assets/Scenes/HitohakoKunren3.unity` に組み立てて、顔の追従と左の肩のちびコハコを付ける。
   検査・試しの書き出し・見た目の撮影（表紙を含む）まで行い、送らない。編集中は揺れが動かないので、表紙を撮る写しの三つ編みだけは、VRChat で揺れが落ち着いた時の向きにする（場面と送る物は変えない）。不合格なら、置いた物を外して終わる。
   足した表情（ぐるぐる目・頬の赤み）は、形と入切（はじめは切）が書き出した物に無ければ不合格。追従の動きと「合図の顔で自動」の試しは、違っても結果に書くだけで続けるので、担当が見て、違えば番を出さない。
   済んだ後は、一式も検査の道具（`HitohakoStage.cs`）も前と同じなら作り直さない。どちらかを変えて `id` を新しくすると、頼まなくても組み立て直す（もう送った時と、本人の手が入った時は除く）。
2. `upload`: 担当が 1 の結果を見て頼んだ時だけ、Unity を開く。確かめ（場面と一式が、1 で検査した時の控えと同じかも見る）と試しの書き出し（通信なし。止まったら3回まで試す）が済んだ後に、案内の窓（`HitohakoAddGuide.cs`）が出る。
   **本人が公式 SDK の画面で Build & Publish と、権利の確認の OK を押す。** どちらも、道具は押さない。Build & Publish を押せるのは、送る内容（名前・private・表紙・Windows だけ）が決めた物と同じで、本人の番の間だけ。Save Changes は、前からのアバターの表紙と名前を書き換えられるので、ずっと押せない。
   SDK は、書き出しまでの間に止まると、その時に場面に書いてある ID のアバターを VRChat から消す。道具（`HitohakoAdd.cs`）は、前からあるアバターの ID を場面へ書かず、いま予約した ID から変わらないように見張る。
3. `verify`: 送信の成否が分からない時（「送信中」の印があって、結果が無い）は、2 の代わりに、VRChat を読むだけ。番は出さない。増えていないと言い切れたら印を外し、次に頼まれた時から、また番を出せる。
   VRChat の読み取りが遅れても2体目を作らないように、書き出せた時（中身を送る前の、最後に止められる所）に印（`started`）を残し、書けなければ送らない。その後は、Unity を開き直した後でも「増えていない」と決めない。増えていないと決めた（中身を送る前に止まった）回の ID も、番の前に読み直し、空の予約が残っていたら、番を出さずに印を戻す（また読むだけになる）。

- 依頼の言葉は `build`（`3 build kunren` でも同じ）と `upload`。一式と計画が届いた最初の1回は、頼まなくても `build` を流す。
- 計画は台帳（`vrchat-series.json`）から作る。新しい1体（ID は無い）と、変えない7体（ID といまの名前）が入る。7体がそろっていない・重なっている・新しい1体と同じ名前がある計画は受け取らない。
- どの段も前後で控えと比べ、前からあったファイルが変わっていたら戻す。第18・21・23・26版も、6着の全部の版もその中に入る。増えてよいのは `Assets/HitohakoKunren3` と、その場面だけ。
- 書き出しが失敗すると、SDK と NDMF の一時の物（`Assets/prefab-id-v1_avtr_…`・`Packages/nadena.dev.ndmf/__Generated`）が残る。段の間に増えた分は外し、前からあった物は残す。前の回が残した分は、始まる時と依頼を流す時に、その回の結果の記録（`added.txt`・`after.txt`）と大きさも時刻も同じで、こちらの Unity が終わる前にできた物だけを外す。外している間に本人が Unity を開いたら、元へ戻す（同じ場所に新しい物ができていて戻せない物は `backup.kept/` に残す）。
- 本人の Unity が開いている間は何もせず、閉じて2分たつまで待つ。始める前の控えを取る間や、こちらの Unity が立ち上がる前に本人が先に開いた時も、譲って待つ。
- 本人が Unity を使い始めた後は、控えから戻さない（本人の直しを消さないため）。こちらの Unity が閉じた後に書かれたファイルも、本人の物として戻さない。置いた物を外す時も、本人に譲った時と本人の手が入っていた時は、消さずに移す。戻さなかった控えと移した物は `.ops/hitohako-kunren/backup.kept/` に残り、外した後も消えない。
- 一式は公開しない素材、計画はアバターの ID が入るので git に置かず、sha256（`kit.txt`・`plans.txt`）だけを決める。一時 Job `hitohako-relay` が codex-workspace から受け取る:
  `curl --noproxy '*' -T kit.tgz http://<Pod の IP>/kit`、計画は `/plans`、依頼は `/plan` へ、様子は `/state`、結果は `/out/<名前>`。
  この Job に Unity は入っておらず、受け渡しのフォルダーしか見えず、外へは何も出ない（BOXP-1397 CD-07 が止めている一時 Unity Job とは別の物）。
- 様子は Loki の `hitohako[<id>]:` の行と、デスクトップ右下の窓に出る。始めてから3日で、もう何も流さなくなる（本人の番を待っている間は閉じない）。ただし、Unity が固まって、道具が1分ごとに書く印（`alive`）が3時間書き直されない時は、止めて片付ける。Unity ごと落ちた時と、固まって止めた時は、道具が結びの文を書けないので、`run.sh` が送信の印を見て結果の行を書く（成否が分からなければ「要確認」）。
- 試験: `tests/vrchat-unity/hitohako-run-test.sh`・`hitohako-relay-test.sh`・`hitohako-add-test.sh`（SDK 3.10.1 の、Build & Publish を押してから送り終えるまでのコードを取り出し、道具と台本をつないで、番に起きる事の並びを流す。Unity は起動しない）・`hitohako-stage-test.sh`（検査の台本の、Unity に触らない決まり: 検査の件数・性能の段階・入切・自動の秒）。

片付け: `kustomization.yaml` の `- hitohako` と `hitohako/`・上の4つの試験を外す（Pod は作り直さない）。`run.sh` は外されたのを見て、控えを消して終わる。本人が押した後なら、終わるのを待つ。
`Assets/HitohakoKunren3` と、新しい ID が入った場面は残る。訓練着の次の版からは、足さずに、この1体の中身を `scripts/vrchat-unity/hitohako-update/` の道具で入れ替える。

## 一式の直接配置（`drop/`、BOXP-1409）

公開しない一式1つを、codex-workspace から project の PVC の専用フォルダーへ、クラスタの中だけで1回置く。`unity-editor` の Pod は作り直さない。
普段は `drop/` を `kustomization.yaml` に入れない（クラスタには何も無い）。本番への反映なので、使うたびに本人の承認が要る。

1. `drop/job.yaml` の Job の名前・`subPath`（既にあるフォルダーだけ）・`DROP_NAME`・`DROP_BYTES`・`DROP_SHA256` を書き換え、`kustomization.yaml` の resources に `- drop` を足す PR を出す。
2. Pod が待ち始めたら、codex-workspace から `curl --noproxy '*' -T <一式> http://<Pod の IP>/` で送る。`ok` 以外なら置かれていない。
3. 次の PR で `- drop` の1行を外す（Job・通信規則・ConfigMap は Argo CD が消す）。

大きさと sha256 が同じ物だけを置く。受取済みなら受けず、同じ名前の別の物は上書きしない。Job に見えるのは subPath の中だけで、出る通信は全部止まる。
試験は `tests/vrchat-unity/kit-drop-test.sh`。

## ひとはこの反映（常設、`hanei/`、BOXP-1548）

ひとはこの、いまある非公開の体の中身を、**同じアバター ID のまま**入れ替える時の仕組み。反映のたびに仕組みを置いて外す代わりに、置いたままにして、**1回限りの許可**（`hanei/kyoka.json`）がある間だけ動かす。担当の手順は `scripts/vrchat-unity/hanei/README.md`、決まりは vault `Projects/hitohako-3d/vrchat-standing-reflection-spec.md`（送り方は `vrchat-update-spec.md`）。

**いまは、まだ本番につないでいない**（`kustomization.yaml` から参照していないので、クラスタには何も無い）。訓練着の一回限りの仕組み（BOXP-1530、#2314）が使い終わって外れてから、別の PR でつなぐ。

- ふだんの許可は `{"permit": "none"}`。この間は、本人の Unity を開かず、プロジェクトのファイルにも触らない。受け取りの口も、口へ通す通信の規則も無い。
- 許可は、本人が対象と版を決めた承認（票の `## Conditions` の、いま有効な【承認】）から、道具 `kyoka.bb` が作る。期限は72時間まで。終わると、PVC の `/work/.ops/hanei/used/<番号>` に使い終わりの印が付き、git を戻しても Pod を作り直しても、二度と動かない。この置き場は公開なので、許可にアバターの ID と本人の言葉は書けない。
- 許可を入れても替えても、`unity-editor` の Pod は作り直されない。許可の PR は、口（一時 Job `hanei-uke`。Unity は入っていない。その回の受け渡しのフォルダーしか見えず、外へは何も出ない）を一緒に足す。口は、回が終わるか期限を過ぎると自分で終わる。
- 1回の流れ: まるごとの控えを1回 → **Unity を1回開いて**全部の着を順に組み立てて検査（だめだった着だけ、1着ずつもう1回）→ 担当が絵を見る → 変わった分だけ控えを足す → Unity を1回開いて、本人の番 → 片付け。
- **体ごとに、本人が公式 SDK の画面で Build & Publish と、権利の確認の OK を押す。** この仕組みも道具も、どちらも押さない。1つの計画で送るのは1回だけで、送信の成否が分からない体がある間は、サーバーを読むだけになる。
- 前からあったファイルは、段が終わるたびに控えと同じに戻す。本人の Unity が開いている間は待ち、本人が後から直した物は戻さない（始める前の中身は `/work/.ops/hanei/backup.kept/` に残す。残すのは、本物と違う物だけ）。回を終える時は、送らなかった着と、送信が成立していなかった着を外し、送った着と場面は残す。送信の成否が分からないまま終わった着は、同じ計画の次の回が、確かめてから片付ける。
- 台本を直しても、始まっている回は、始めた時の台本を使い続ける。直した台本に替えるのは、許可の `try` を上げた時だけ（`kyoka.bb nobasu`）。
- 様子は Loki の `hanei:`・`hanei[<許可の番号>]:`・`hanei-uke:` の行と、デスクトップ右下の窓に出る。

止め方: 許可の期限を今にする（`kyoka.bb tomeru` の PR。Pod は作り直さない）。始まっていた回は、送っている体が終わるのを待ってから片付けて終わる。口は1日残り、結果を受け取れる。
試験: `tests/vrchat-unity/hanei-*`（一覧は `scripts/vrchat-unity/hanei/README.md`）。
