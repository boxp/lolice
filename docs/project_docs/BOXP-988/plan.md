# BOXP-988: codex-workspace の Google Drive バックアップ適性検証と条件付き切替

詳細: Obsidian `Projects/longhorn-gdrive-test/codex-workspace-drive-fit-BOXP-988.md`

## 判断（2026-12-04）

- codex-workspace-home（220 GiB、日次 22〜40 GB）の volume は backupBlockSize 2 MiB。Longhorn v1.12.2 は既存 volume のブロックサイズ変更を拒否する（validator.go Update）。
- 2 MiB の Drive 実測（30 GiB、0.628 MiB/s）では初回約 93 時間・日次 9〜17 時間で、移行計画の基準（初回 48h・日次 12h）を満たさない → **本番切替はせず S3 を維持**。
- 16 MiB で使うには新 volume への移し替えが要り、本票の範囲（保存先の切替）を越える → 本人判断。

## この PR（隔離した追加高速化）

1. E1d Job `boxp988-e1d-1`: 2 MiB・合成 1 GiB で中継の `--dir-cache-time` だけを ABA（current → dircache → current）比較。E1 の基盤・停止条件・片付けを流用し、新しい ConfigMap で既存 Job に触れない。
2. 試行 a の後に relay.yaml を dircache（24h）にする PR、試行 b の後に戻す PR を別に出す。
3. 判定: r = b / ((a+c)/2)。1.95 倍以上 fits_initial、1.41 倍以上 fits_daily、1.1 倍以上 partial、未満 no_effect。

Lean / TLA+: 使わない（外部応答で決まる逐次 Job。新しい規則は判定とプロファイルの純粋関数だけでテストで直接確認）。
