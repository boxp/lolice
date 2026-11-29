#!/bin/sh
# BOXP-797: 起床前の空調予約の入口。Hermes cron（no_agent）は引数なしで呼ぶ → run。詳細は nature_remo_wakeup.clj。
exec bb /opt/data/scripts/nature_remo_wakeup.clj "$@"
