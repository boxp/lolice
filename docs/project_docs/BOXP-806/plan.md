# BOXP-806: codex-workspace-home PVC 緊急拡張 170Gi → 220Gi

## 目的
BOXP-781 の 24h 観測窓（〜2026-11-29T17:03Z）の途中で空きが新規着手 soft guard（16GiB）に達して runner が止まるのを防ぐ（Owner 明示承認、上限目安 220Gi）。

## 実測（2026-11-29 03:00Z 前後）
- FS: 168G 中 147G 使用、空き 21G。BOXP-781 記録では 23:47Z 28.01GB → 03:00Z 約 21GB（約 2GB/h）。窓終了まで約 14h → 同じ速さなら約 28GB 必要で、現状のままだと soft guard を割る。
- Longhorn volume `pvc-f81b80fe-...`: attached / healthy、replica 2/2 running（golyat-3 usb-ssd `/var/lib/longhorn-usb`、golyat-4 default-disk `/var/lib/longhorn/`）、engine/manager v1.12.2。
- golyat-3 usb-ssd: max 915Gi / reserved 0 / scheduled 500Gi / available 686Gi。+50Gi 後 scheduled 550Gi ≤ 上限 (915-0)×150% = 1372Gi。最低余力 25%（229Gi）に対し available 686Gi。
- golyat-4 default-disk: max 1848Gi / reserved 554Gi / scheduled 436Gi / available 774Gi。+50Gi 後 486Gi ≤ (1848-554)×150% = 1941Gi。最低余力 462Gi に対し 774Gi。
- 再構築余力: 220Gi 副本を丸ごと再構築しても両ディスクの available が最低余力を割らない。
- StorageClass `codex-workspace-longhorn`: allowVolumeExpansion=true。Longhorn v1.12.2 はオンライン拡張対応（BOXP-759 で 150→170Gi をオンライン実施済み）。
- 復元点: backup-eb347a32e59d478b（2026-11-29T02:23Z, Completed）ほか。
- 実行経路: ArgoCD app `codex-workspace`（automated prune/selfHeal）。手元に PVC patch 権限はなく GitOps のみ。

## サイズ選定
上限 220Gi（+50Gi）を採用。窓終了まで 2GB/h でも約 45GB の余裕が残り、物理ディスク・スケジューリング・再構築余力のいずれも十分なため、上限内で最大の余裕を取るのが最も安全。

## 手順
1. `argoproj/codex-workspace/pvc.yaml` を 220Gi に変更し PR → CI/レビュー → merge。
2. ArgoCD 同期後、PVC capacity / Longhorn volume size / `df /home/boxp` が 220Gi 相当になることを確認。
3. 2 副本 healthy、物理ディスク余力、runner の tick と新規着手、既存 run の継続を確認。
4. BOXP-781 の Notes に拡張時刻と前後値を記録（観測窓・criteria-trial.edn は再設定しない）。

## 範囲外
データ・snapshot・他 PVC の削除、副本移動・削減、容量ガード緩和、権限追加、観測の延長・再設定。

Spec-first/Lean: 構成値の変更のみで状態遷移ルールを伴わないため対象外。
