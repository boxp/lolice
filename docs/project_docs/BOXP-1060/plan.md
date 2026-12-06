# BOXP-1060 R-0: Google Drive 上り・下り帯域の隔離計測

- 承認範囲: Obsidian `Projects/longhorn-gdrive-test/codex-workspace-gdrive-speedup-rethink-BOXP-1059.md` §5.1 の R-0 だけ（R-1・本番並走/切替・除外/分離はしない）。
- 仕様: Obsidian `Projects/longhorn-gdrive-test/spec.md` §6。
- 方式: `longhorn-gdrive-test` に一回限りの Job `boxp1060-r0-1`（rclone 1.76.0、既存 Secret `rclone-drive-client`/`rclone-drive-token`、drive.file、SA token・新 RBAC なし、送信は DNS と公開 443 だけ）。
  1. 日次帯 23:45〜02:45 UTC なら何もしない。
  2. `gd:boxp891-longhorn-test/boxp1060-r0-1` が既にあれば何もしない。
  3. 乱数 128 MiB × 8 を生成・sha256 を控える → フォルダ作成（ID 控え）→ 上り（`--transfers 4 --drive-chunk-size 64M --drive-use-trash=false`）→ 一覧照合 → 下り → sha256 照合。
  4. ID と名前を照合してから purge、消えたこと・兄弟フォルダ不変を確認。ローカルも空を確認。
  5. 結果 JSON（上り/下り MiB/s、403/429/5xx/再試行件数、削除秒、照合数、判定 r1_go/r1_verify/stop_drive）を終了メッセージへ。
- 事前確認（エージェント）: gdrive-test-891 上の Longhorn backup は b1 の 33.16 GB だけ → +1.07 GB で約 34.2 GB < 45 GB。merge は日次帯の外かつ本番 S3 バックアップ完了後。
- Lean / TLA+: 使わない（1 本の Job が直列に進むだけ。並行・再試行なし）。
