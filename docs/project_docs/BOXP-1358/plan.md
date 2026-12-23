# BOXP-1358: codex-workspace-home PVC 拡張 220Gi → 256Gi

## 目的
作業領域の山の頂点で新規着手 soft guard（16GiB）に達して止まることを避ける。サイズは BOXP-1356 の調査で推奨し、Owner が承認済み（256Gi、対象はこの PVC だけ）。

## 前提条件の実測（2026-12-22 05:30Z 前後）
- 先行作業: BOXP-1357（Drive 調査）と BOXP-1182（Kubernetes 更新）は Done。7 台 Ready / v1.37.4。
- volume `pvc-f81b80fe-...`: attached / healthy、engine の 2 副本とも RW、再構築・purge・拡張の進行なし。
- 復元点: codex-pack の最新 Ready 復帰 12/21 17:52Z の後の日次 `backup-c7bcc391b7d34635`（12/22 02:00:13Z → 02:57:54Z、codex-drive）が Completed。BackupTarget codex-drive は available。
- FS: 232.4GB 中 206.8GB 使用、空き 25.6GB。

| 副本のディスク | 最大 | 予約 | 割当済み → 拡張後 | 割当上限（150%） | 実空き | 最小空き 25% までの余力 |
|---|---|---|---|---|---|---|
| golyat-3 usb-ssd | 915Gi | 0 | 553 → 589Gi | 約 1373Gi | 580Gi | 約 351Gi |
| golyat-4 default-disk | 1848Gi | 554Gi | 416 → 452Gi | 約 1941Gi | 614Gi | 約 152Gi |

- 満杯時の副本を 256 + スナップショット約 50 = 約 306Gi と置くと、現在の実サイズ 205.5Gi から約 100Gi 増える。golyat-4 の余力は約 52Gi 残り、最小空きを割らない（試算）。このディスクは Longhorn 以外とも共用なので、以後の余力は監視が要る。

## 手順
1. `argoproj/codex-workspace/pvc.yaml` だけを 256Gi に変更し、PR → CI / レビュー → merge。
2. merge 直前に healthy 2/2、実空き、復元点、BackupTarget、ほかの復元・Longhorn 作業がないことを再確認する。00:00Z の trim、01:30Z の snapshot 整理、02:00Z の日次とは重ねない。
3. Argo CD の自動同期後、PVC capacity / Longhorn `spec.size` と engine `currentSize` / `df` の一致、2 副本 RW、Pod の稼働を確認する。
4. 拡張後の最初の日次バックアップが Completed になることを確認する。

## 異常時
縮小・再作成はしない（PVC も Longhorn volume も縮小できない）。同期や拡張が失敗したら停止し、状態を記録して Owner に報告する。

## 範囲外
データ・snapshot・Drive・他 PVC の削除、副本の移動、容量ガードの緩和、権限の追加。

Spec-first / Lean / TLA+: 構成値 1 つの変更で新しい状態遷移ルールがないため対象外。
