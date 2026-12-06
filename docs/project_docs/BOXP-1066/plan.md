# BOXP-1066: Longhorn の Drive 検証用 Argo CD Application を安全に片付ける

## 対象（画像で名前を確認できた 3 件のみ）

| Application | 宛先 | 今回の判断 |
| --- | --- | --- |
| longhorn-gdrive-test-compare | boxp926-compare（専用） | 撤去する（下記 2 段） |
| longhorn-gdrive-test | longhorn-gdrive-test | 残す。BOXP-1060（R-0、lolice#1742）の専用名前空間・認証・中継経路で使用中 |
| longhorn-gdrive-test-target | longhorn-system（BackupTarget gdrive-test-891 ほか） | 残す。BOXP-1060 完了・試験片付け後に、BackupTarget 削除が BackupVolume / b1 の復元経路へ与える影響を確認してから判断 |

## compare の撤去前確認（2026-12-06）

- Job 4 件（boxp926-check-1 / boxp926-compare-1 / boxp983-e1-1 / boxp988-e1d-1）は全て Complete。動作中 Pod なし。
- Longhorn に boxp926-* の Volume / Backup / BackupVolume、PV boxp926-* の残りなし。
- 管理資源は名前空間 boxp926-compare 内の資源と、boxp926-* という専用名の ClusterRole/Binding・VAP/Binding・
  longhorn-system / longhorn-gdrive-test 内の Role/RoleBinding（SA boxp926-compare/block-compare 専用）のみ。
  longhorn-system 名前空間そのもの・BackupTarget・BackupVolume・PVC・OAuth・本番 S3 には触れない。
- 未完了チケット・open PR（#1742 を含む）から compare への参照なし。
- Job のログは Loki から取得し、作業端末上の検証証跡置き場（リポジトリ外）に保全済み。

## 手順（GitOps、段階撤去 2 段）

lolice の argocd-prune-guard（必須チェック、仕様 9.1）は、finalizer 付き Application の削除を許可があっても
照合不能で止め、「中身を先に空にする段階撤去」を求める。当初案（finalizer を付けて親から外し cascade 削除）は
このチェックで「保護不足」となり CI が失敗したため、次の 2 段に改めた。

1. PR1（#1746）: compare Application の参照先を空の `compare-retired/`（`resources: []`）に替え、
   `automated.allowEmpty: true` を付ける。finalizer は付けない。親から見ると Application の変更だけ（prune 対象 0 件＝形 1）。
   同期後、子 compare の自動 prune で名前空間 boxp926-compare と boxp926-* の専用資源 24 件が消える。
2. PR2: 子の `status.resources` 0 件・boxp926-* の資源が本番に 0 件を確認してから、
   argoproj/kustomization.yaml から compare-application.yaml を外し、ファイルと `compare-retired/` を削除する。
   コミットメッセージに `argocd-prune-allow: Application/argocd/longhorn-gdrive-test-compare` を書く（finalizer なし＝形 2）。
3. 確認: Application・名前空間 boxp926-compare・boxp926-* のクラスタ資源が無く再作成されないこと、
   longhorn-gdrive-test / -target が Synced のまま、BackupTarget（default / gdrive-test-891）が Available のままであること。

compare/ と isolated-compare/ のマニフェスト・スクリプト・単体テストは CI（chainsaw.yaml）で使われており、
#1742 も chainsaw.yaml を変更中のため、今回は消さずに残す（Application から参照されないだけ）。

## 仕様先行・Lean・TLA+

設定（GitOps マニフェスト）の撤去のみで、状態機械として述べる規則がないため Lean / TLA+ は使わない。

## 段 1 の結果（2026-12-06、#1746 merge 1922396e 反映後）

- Application longhorn-gdrive-test-compare: 参照先 compare-retired、finalizer なし、`status.resources` 0 件、Synced / Healthy。
- 名前空間 boxp926-compare は NotFound。boxp926-* の ClusterRole/Binding・VAP/Binding、longhorn-system / longhorn-gdrive-test 内の Role/RoleBinding も 0 件。
- longhorn-gdrive-test-target は Synced / Healthy、BackupTarget default・gdrive-test-891 とも AVAILABLE=true。
  longhorn-gdrive-test は Degraded だが原因は 2026-12-02 から失敗済みの Job capacity-1（BOXP-1060 側、今回と無関係）。
- 以上で CD-03 の条件を満たしたため段 2（親から外す）へ進む。
