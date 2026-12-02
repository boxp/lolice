# BOXP-907: Obsidian Git Mirror の同期間隔を約 1 分に短縮する

## 目的
BOXP-877 の sidecar `obsidian-git-mirror` が vault を `boxp/obsidian-vault` へ反映する間隔を 900 秒から 60 秒にする。

## 変更
- `argoproj/codex-workspace/deployment.yaml` の `OBSIDIAN_GIT_MIRROR_INTERVAL` を `"900"` → `"60"`。
- スクリプト・対象範囲・秘密除外・削除非伝播・競合停止・flock 排他・送信先・権限は変えない。
- 現行仕様（vault `Projects/BOXP-877/spec.md`）の周期記述を更新。

## 事前計測（本番状態のハードリンク複製で dry-run、2026-12-02）
- vault 26,104 ファイル / 2.3G、1 周期 約 8.5 秒（user+sys 約 3.4 秒）。
- 60 秒間隔で実間隔 約 70 秒、CPU 平均 約 5%/core（limit 500m 内）。fetch は 1 分に 1 回、push は変更時のみ。

## 確認（配備後）
1. 実設定の読み戻し（Pod の env が 60）。
2. 無害な変更が次周期で反映される。
3. 無変更時は `idle` で commit が増えない。
4. ログにエラーが無く、周期時間・負荷が問題ない。

## 切り戻し
この PR を revert（900 に戻る）。
