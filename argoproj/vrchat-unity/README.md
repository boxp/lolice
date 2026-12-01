# vrchat-unity（BOXP-865）

VRChat アバター用の Unity 2022.3.22f1 Editor を lolice の中で画面付き（Xvfb + noVNC）で動かす。
計画の正本は Obsidian vault の `Projects/vrchat-avatar-on-lolice/plan.md`。このディレクトリは
段階 1（基盤）と段階 1.5（公開サンプルの空プロジェクトでのビルド試験）までを扱う。

## 構成

| もの | 中身 |
|---|---|
| `deployment.yaml` `unity-editor` | `ghcr.io/boxp/arch/vrchat-unity`（boxp/arch `docker/vrchat-unity`）。Unity 本体・Hub・画面まわりだけで、プロジェクトや認証情報は入っていない。golyat-4 固定、**既定 replicas 0** |
| `pvc.yaml` `vrchat-unity-project`（100Gi, `/work`） | プロジェクト・Library・ビルド成果物。将来 Longhorn 標準 Backup（既存 BackupTarget default）の対象候補。**いまは backup の recurring job を付けていない** |
| `pvc.yaml` `vrchat-unity-home`（20Gi, `/home/unity`） | Unity Hub のサインイン・Unity ライセンス、VRChat SDK のログイン Cookie、EditorPrefs、固定 machine-id。**バックアップ対象にしない** |
| `service.yaml` `novnc`（6080） | 操作できる noVNC。`vrchat-unity.b0xp.io`（本人限定 Access + cloudflared の JWT 検証）からだけ届く |
| `service.yaml` `novnc-view`（6081） | 閲覧専用 noVNC（入力不可）。runner（codex-workspace）の画面確認用 |
| `networkpolicy.yaml` | ingress は上の 2 経路だけ。egress は DNS とクラスタ外の 443 だけ |
| `ops/` | 決まった操作の口。`request-id` を変えたときだけ `run.sh` が 1 回動く |

## 起動と停止

golyat-4 の requests に常時ぶんの空きが無いので、使うときだけ起動する。Argo CD の selfHeal が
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

## 段階 1.5: 空プロジェクトでのビルド試験

> BOXP-865 CD-01: Unity 規約（2026-06-30 版 §17.2）の AI エージェント利用制限に、runner が `request-id` で
> Editor を起動するこの方式が触れないかを Owner が確認するまで、`request-id` は `none` のままにする。

`ops/request-id` を `none` 以外（例 `smoke-20261201-1`）にして replicas 1 で起動すると、`ops/run.sh` が
ライセンスを待ってから次を 1 回行う。

1. `/work/smoke-avatar` に空プロジェクトを作り、VRChat SDK 3.10.1（公式 zip、sha256 固定）を入れる
2. Windows 向けで import・コンパイル（batchmode）
3. Xvfb 上で SDK コントロールパネルを開き、SDK 同梱の公開サンプル Robot Avatar を公式 Builder API の
   `Build` でビルドする（**アップロードはしない**。SDK は改変しない）

結果は `/work/.ops/smoke/<request-id>/`（`result.json` と Editor ログ）に残り、要約が Pod のログに出る。
やり直すときは `request-id` を変える。

## 守ること

- プロジェクト・購入素材・ビルド成果物・認証情報をイメージ・git・vault に入れない。
- VRChat へのログインとアップロードはこの段階では行わない（段階 4 で Owner が行う）。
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
