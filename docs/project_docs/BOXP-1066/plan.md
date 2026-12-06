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
- Job のログは Loki から `/home/boxp/verification-artifacts/BOXP-1066/compare-before-removal/` に保全済み。

## 手順（GitOps、2 段）

Application に `resources-finalizer.argocd.argoproj.io` が無く、親 argocd-apps から外すだけでは
管理資源が孤児として残るため、2 段に分ける。

1. PR1: compare-application.yaml に finalizer を付ける。argocd-apps の同期で cluster の Application に付いたことを確認する。
2. PR2: argoproj/kustomization.yaml から compare-application.yaml を外し、ファイルを削除する。
   argocd-apps の prune で Application が削除され、finalizer により管理資源が cascade 削除される。
3. 確認: Application・名前空間 boxp926-compare・boxp926-* のクラスタ資源が無く再作成されないこと、
   longhorn-gdrive-test / -target が Synced のまま、BackupTarget（default / gdrive-test-891）が Available のままであること。

compare/ と isolated-compare/ のマニフェスト・スクリプト・単体テストは CI（chainsaw.yaml）で使われており、
#1742 も chainsaw.yaml を変更中のため、今回は消さずに残す（Application から参照されないだけ）。

## 仕様先行・Lean・TLA+

設定（GitOps マニフェスト）の撤去のみで、状態機械として述べる規則がないため Lean / TLA+ は使わない。
