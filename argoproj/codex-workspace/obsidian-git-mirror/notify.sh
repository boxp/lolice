#!/usr/bin/env bash
# BOXP-877: obsidian-git-mirror が競合で止まったときの通知。既存の障害記録 CLI（BOXP-785）で
# 同じ key の未解消の記録に 1 件へまとめて起票し、Task Board の対応票へつなぐ。
# 引数 $1 は件数・commit id・状態ファイルの場所だけ（本文は含めない）。
set -euo pipefail
exec bb /app/incident.bb auto-open \
  --source runner \
  --detector obsidian-git-mirror \
  --key obsidian-git-mirror-conflict \
  --service obsidian-vault-backup \
  --title "boxp/obsidian-vault への定常反映が競合で停止" \
  --evidence "$1"
