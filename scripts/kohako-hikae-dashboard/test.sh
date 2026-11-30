#!/usr/bin/env bash
# BOXP-853: kohako-hikae ダッシュボードの生成と不変条件（本文・会話 ID に触れない、欠測とゼロを分ける）を確かめる。
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
d=argoproj/prometheus-operator/dashboards/kohako-hikae.json
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
cp "$d" "$tmp/before.json"
bb scripts/kohako-hikae-dashboard/generate.bb > /dev/null
cmp "$tmp/before.json" "$d"   # 生成物が手で編集されていない
jq -e '.uid == "kohako-hikae" and .timezone == "Asia/Tokyo" and (.tags | index("ai-ops"))' "$d" > /dev/null
jq -e '[.. | objects | select(has("id") and (.id | type == "number")) | .id] | length == (unique | length)' "$d" > /dev/null
jq -e '[.panels[] | .gridPos as $g | range($g.x; $g.x + $g.w) as $x | range($g.y; $g.y + $g.h) as $y | "\($x),\($y)"] | length == (unique | length)' "$d" > /dev/null
# 欠測は 0 と見分ける: 値の panel はすべて noValue を持ち、時系列は欠測を線でつながない
jq -e '[.panels[] | select(.type == "stat" or .type == "timeseries" or .type == "state-timeline") | .fieldConfig.defaults.noValue | test("欠測")] | all' "$d" > /dev/null
jq -e '[.panels[] | select(.type == "timeseries") | .fieldConfig.defaults.custom.spanNulls == false] | all' "$d" > /dev/null
# hikae の系列は observer の job からだけ読む
jq -e '[.. | objects | .expr? // empty | select(test("kohako_hikae_")) | test("job=\\\"hermes-agent-ai-ops-metrics\\\"")] | all' "$d" > /dev/null
# 会話・セッション・trace の ID や本文につながるラベル・データソースを使わない
# 説明文（description / text panel）は「置いていない」ことの説明に名前を出すので対象外にし、
# 問い合わせ・凡例・リンク・データソースだけを見る。`! pipeline` は set -e で止まらないので if で落とす。
if jq -r '.. | objects | (.expr?, .rawSql?, .query?, .legendFormat?, .url?, .datasource?.type?, .datasource?.uid?) // empty | strings' "$d" \
    | grep -Eiq 'conversation_id|session_id|trace_id|langfuse|clickhouse'; then
  echo 'dashboard queries/links must not touch conversation/session/trace IDs or Langfuse/ClickHouse' >&2; exit 1
fi
if jq -e '[.. | objects | select(has("rawSql"))] | length > 0' "$d" > /dev/null; then
  echo 'dashboard must not use rawSql' >&2; exit 1
fi
# Loki は bootstrap の記録（切替の記録）だけ。Hermes 本体のログは出さない
jq -e '[.. | objects | select(.datasource.type? == "loki" and has("expr")) | .expr | startswith("{namespace=\"hermes-agent\", container=\"bootstrap-config\"}")] | (length > 0 and all)' "$d" > /dev/null
# 上部のリンクは時間を引き継ぎ、ダッシュボード内のパスだけ（外部・Explore に出ない）
jq -e '[.links[] | .keepTime == true and (.url | startswith("/d/"))] | (length >= 3 and all)' "$d" > /dev/null
# Grafana 側でアラートを定義しない
jq -e '[.. | objects | select(has("alert"))] | length == 0' "$d" > /dev/null
# 期間内の件数（increase）は、窓の始めから終わりまで observer が動き counter が来ていた時だけ出す。
# min_over_time は sample の無い区間を見ないので、書いた時刻（generated_timestamp）で始めと終わりを確かめる（O3）。
g='ai_ops_hermes_metrics_generated_timestamp_seconds{job="hermes-agent-ai-ops-metrics"}'
jq -r '.. | objects | .expr? // empty' "$d" | grep -E 'increase\((kohako_hikae_[a-z_]+_total|ai_ops_hermes_[a-z_]+_(total|bucket))' > "$tmp/inc.txt" || true
[ "$(grep -c 'increase(kohako_hikae_' "$tmp/inc.txt")" -ge 6 ] || { echo 'expected the hikae increase() queries' >&2; exit 1; }
# Hermes のターン・所要時間・API の誤りも同じ observer が書くので、止まった窓は 0 ではなく欠測（O3）
[ "$(grep -c 'increase(ai_ops_hermes_' "$tmp/inc.txt")" -ge 6 ] || { echo 'expected the Hermes increase() queries' >&2; exit 1; }
while IFS= read -r e; do
  c=$(printf '%s\n' "$e" | grep -oE '(kohako_hikae_[a-z_]+_total|ai_ops_hermes_[a-z_]+_(total|bucket))' | head -1)
  # 窓の途中で止まって再開すると、止まっていた間の分が再開の時刻にまとめて出て、異常の時刻を誤らせる。
  # だから窓の中の毎分で集計が 3 分以内に書かれていて（古いファイル）、毎分 sample がある（scrape の空白）ことも確かめる（O3 (e)）。
  for need in "time() - max($g) <= 180" "min(min_over_time($g[" "time() - max(timestamp($c{job=\"hermes-agent-ai-ops-metrics\"})) <= 180" \
      "max_over_time((time() - max($g))[" "count_over_time((max($g))["; do
    case "$e" in *"$need"*) ;; *) echo "increase of $c must be guarded by: $need" >&2; exit 1 ;; esac
  done
  case "$c" in kohako_hikae_compactions_total|kohako_hikae_injections_total)
    # observer が再起動した窓は、停止中の削除と処理が合計で相殺されうるので欠測（O4）
    case "$e" in *'max(kohako_hikae_counted_since_timestamp_seconds{job="hermes-agent-ai-ops-metrics"}) <= time() - '*) ;;
      *) echo "$c must be guarded by counted_since <= window start" >&2; exit 1 ;; esac ;;
  esac
  case "$c" in kohako_hikae_log_lines_total|kohako_hikae_ready_total)
    case "$e" in *'min(min_over_time(kohako_hikae_log_read_ok{job="hermes-agent-ai-ops-metrics"}['*'])) == 1'*) ;;
      *) echo "log-derived $c must be guarded by min_over_time(kohako_hikae_log_read_ok[window]) == 1" >&2; exit 1 ;; esac ;;
  esac
done < "$tmp/inc.txt"
# observer が止まり古い metrics.prom が scrape され続けても、hikae の状態を正常のまま出さない。
# observer の系列（hikae と Hermes のターン・所要時間など）を読む式はすべて、集計が 3 分以内に書かれた時だけ値を出す
# （それ以外は欠測、O3）。集計の経過秒そのもの（generated_timestamp・file_age）だけは止まったことを見せるので除く。
while IFS= read -r e; do
  case "$e" in *"time() - max($g) <= 180"*) ;; *) echo "observer query must be guarded by freshness: $e" >&2; exit 1 ;; esac
done < <(jq -r '.. | objects | .expr? // empty' "$d" | grep -E 'kohako_hikae_|ai_ops_hermes_(turn|api)')
# 「数えられたか」の帯は、集計そのものの更新を 赤 / 緑 で出す（古いファイルは赤）
jq -e --arg g "$g" '[.panels[] | select(.type == "state-timeline") | .targets[].expr | select(. == "(time() - max(\($g))) <= bool 180")] | length == 1' "$d" > /dev/null \
  || { echo 'state timeline must show metrics freshness as a 0/1 row' >&2; exit 1; }
# 系列名は observer が出す名前と一致する（打ち間違いで常に欠測になるのを防ぐ）
obs=argoproj/hermes-agent/plugins/boxp-ai-ops-observer/__init__.py
for m in $(jq -r '.. | objects | .expr? // empty' "$d" | grep -oE '(kohako_hikae|ai_ops_hermes)_[a-z_]+' | sed -E 's/_(bucket|sum|count)$//' | sort -u); do
  grep -q "$m" "$obs" || { echo "metric $m is not exported by the observer" >&2; exit 1; }
done
if command -v promtool > /dev/null; then
  jq -r '.. | objects | select(.datasource.type? != "loki") | .expr? // empty' "$d" | sed -e 's/\$__range_s/86400/g' -e 's/\$__interval_ms/300000/g' -e 's/\$__[a-z]*/5m/g' | while read -r e; do
    printf 'groups: [{name: t, rules: [{record: t, expr: %s}]}]\n' "$(jq -Rn --arg e "$e" '$e')" > "$tmp/r.yaml"
    promtool check rules "$tmp/r.yaml" > /dev/null
  done
fi
echo 'kohako-hikae dashboard tests passed'
