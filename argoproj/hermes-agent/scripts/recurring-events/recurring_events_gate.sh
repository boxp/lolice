#!/bin/sh
# BOXP-1181: 定期イベントの cron の前処理。候補も未報告の異常も無ければ {"wakeAgent": false} で終わり、LLM を起動しない。
# 正本: vault Projects/recurring-events/spec.md 決まり 12。評価器は Hermes image に入っている（boxp/arch docker/hermes-agent/recurring-events）。
exec bb "${RECURRING_EVENTS_BIN:-/opt/boxp/hermes-agent/recurring-events/recurring_events.bb}" \
  --vault "${RECURRING_EVENTS_GATE_VAULT:-/home/boxp/Documents/obsidian-headless/BOXP}" \
  gate --cache "${RECURRING_EVENTS_CACHE:-/opt/data/cache/recurring-events}"
