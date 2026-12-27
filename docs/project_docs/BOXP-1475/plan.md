# BOXP-1475: 停止を伴う Renovate 更新を、承認なしに merge させない

仕様の正本: Obsidian `Projects/renovate-stop-approval/spec.md`。

- **分類の台帳** `.github/renovate-automerge-policy.yaml`: 更新で止まり得るファイルを approval（本人が時を決める）・manual・auto に分ける。未分類は失敗。
- **設定の検査** job `renovate-automerge-guard`: 固定版の Renovate 本体で、更新の種類ごとの実効 automerge と PR のまとまりを計算し、台帳と照合する。
  approval・manual が自動 merge に戻る変更と、auto が止まる変更の両方で失敗する。
- **PR の検査** job `renovate-stop-approval`: approval のファイルを変える Renovate PR は、今の head への停止の承認があるまで失敗。
  後から自動 merge が有効になっても、必須の `status-check` が通らないので merge されない。
- **設定の穴**: Calico の版を決める `tigera/operator`（`argoproj/calico/values.yaml`）が、chart と違って自動 merge のままだったので手動にする。
- Lean / TLA+: 使わない（入力から合否が決まる関数。順序の入れ替わりは、必須 check が head ごとに付くことで吸収する）。
- 戻し方: この PR を revert する。Haas の automerge false（lolice#2246）は残る。

## 承認が要る Renovate PR を merge する手順

1. 本人の承認（対象と時間帯）を得る。
2. 承認された時間帯に入ってから、PR に `停止承認: <head の 40 桁の SHA>` の 1 行をコメントする。
3. Manifest Validation の失敗した job を再実行し、`status-check` の成功を確かめて手で merge する。head が変わったら 2 からやり直す。
