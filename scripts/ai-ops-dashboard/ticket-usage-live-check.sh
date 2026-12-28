#!/usr/bin/env bash
# 配備済み Grafana 経由で dashboard の全 query を直近 7 日（集計間隔 1 時間、選択はすべて）で実行する。
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
: "${GRAFANA_URL:?GRAFANA_URL is required}" "${GRAFANA_SERVICE_ACCOUNT_TOKEN:?GRAFANA_SERVICE_ACCOUNT_TOKEN is required}"
dashboard=argoproj/prometheus-operator/dashboards/ai-ops-ticket-usage.json
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
dashboard=${DASHBOARD_FILE:-$dashboard}
# token は argv に載せない（curl の --variable で環境変数から展開する）
auth=(--variable %GRAFANA_SERVICE_ACCOUNT_TOKEN --expand-header 'Authorization: Bearer {{GRAFANA_SERVICE_ACCOUNT_TOKEN}}')
prom_uid=$(curl -fsS "${auth[@]}" "$GRAFANA_URL/api/datasources" | jq -r '[.[] | select(.type == "prometheus" and .isDefault)][0].uid')
query() { curl -fsS "${auth[@]}" -H 'Content-Type: application/json' --data-binary @"$1" "$GRAFANA_URL/api/ds/query"; }
ok() { jq -e '(.results | to_entries | length > 0) and all(.results[]; (.error // "") == "" and (.status // 200) < 400)' "$1" >/dev/null || { jq -r '[.results[]?.error // empty] + [.message // empty] | join("; ")' "$1" >&2; exit 1; }; }
# 「すべて」選択時の Grafana と同じく、allValue を書式なしでそのまま埋め込む
ticket_all=$(jq -r '.templating.list[] | select(.name == "ticket") | .allValue' "$dashboard")
jq -c '.panels[] | . as $p | .targets[]? | select(has("rawSql")) | {title: $p.title, sql: .rawSql}' "$dashboard" | while IFS= read -r panel; do
  title=$(jq -r .title <<<"$panel")
  sql=$(jq -r '.sql | gsub("\\$__timeFilter\\(start_time\\)"; "start_time >= now() - INTERVAL 7 DAY") | gsub("\\$__interval_s"; "3600") | gsub(" AND (model|route|provider) IN \\(\\$\\{(model|route|provider):singlequote\\}\\)"; "") | gsub("\\$\\{ticket:singlequote\\}"; $t)' --arg t "$ticket_all" <<<"$panel")
  jq -n --arg sql "$sql" '{queries:[{refId:"A",datasource:{uid:"langfuse-clickhouse",type:"grafana-clickhouse-datasource"},rawSql:$sql,format:1,queryType:"sql",editorType:"sql"}],from:"now-7d",to:"now"}' > "$tmp/request"
  query "$tmp/request" > "$tmp/response"; ok "$tmp/response"
  printf 'ClickHouse %s: %s 行\n' "$title" "$(jq '[.results.A.frames[]?.data.values[0] | length] | add // 0' "$tmp/response")"
  if [[ "$title" == 推定の合計と実測の比較* ]]; then
    jq -r '.results.A.frames[0] | .schema.fields as $f | .data.values as $v | range(0; $v[0]|length) as $i | [$f, $v] | "\(.[1][0][$i])\t推定の合計=\(.[1][1][$i])\t票あり=\(.[1][3][$i])\t票なし=\(.[1][4][$i])"' "$tmp/response"
    jq -e '.results.A.frames[0].data.values as $v | [range(0; $v[0]|length) as $i | ($v[1][$i] - $v[3][$i] - $v[4][$i]) | fabs < 1e-8] | all' "$tmp/response" >/dev/null
    echo '推定の合計 = 票あり + 票なし（差 1e-8 以下）'
  fi
done
jq -c '.panels[] | . as $p | .targets[]? | select(has("expr")) | {title: $p.title, expr: .expr}' "$dashboard" | while IFS= read -r panel; do
  title=$(jq -r .title <<<"$panel")
  jq -n --arg expr "$(jq -r '.expr | gsub("\\$__range"; "7d")' <<<"$panel")" --arg uid "$prom_uid" '{queries:[{refId:"A",datasource:{uid:$uid,type:"prometheus"},expr:$expr,instant:true,range:false}],from:"now-7d",to:"now"}' > "$tmp/request"
  query "$tmp/request" > "$tmp/response"; ok "$tmp/response"
  printf 'Prometheus %s: ' "$title"; jq -r '[.results.A.frames[] | "\(.schema.fields[1].labels.w // "?")=\(.data.values[1][0])"] | join(", ")' "$tmp/response"
done
# BOXP-1314 TD-01: 係数表に無いモデル（gpt-9-nova）を混ぜた合成の行で、実際の ClickHouse が「未推定」（NULL）を返し 0 にしないこと。
sql=$(jq -r '.panels[] | select(.id == 5) | .targets[0].rawSql' "$dashboard" | sed -E 's/ FROM ai_ops_usage_v1 WHERE .* GROUP BY / FROM synthetic GROUP BY /')
sql="WITH synthetic AS (SELECT *, toDateTime64('2026-12-20 00:00:00', 6, 'UTC') AS start_time FROM values('model String, provider String, total_tokens UInt64, trace_id String, ticket String', ('gpt-9-nova', 'codex', 5000000, 't1', 'BOXP-1'), ('gpt-6.3-astra', 'codex', 1000000, 't2', 'BOXP-1'), ('claude-opus-5-5', 'claude', 1000000, 't3', ''))) $sql"
jq -n --arg sql "$sql" '{queries:[{refId:"A",datasource:{uid:"langfuse-clickhouse",type:"grafana-clickhouse-datasource"},rawSql:$sql,format:1,queryType:"sql",editorType:"sql"}],from:"now-1h",to:"now"}' > "$tmp/request"
query "$tmp/request" > "$tmp/response"; ok "$tmp/response"
jq -e '.results.A.frames[0] | (.schema.fields | map(.name)) as $n | [.data.values | transpose[] | [$n, .] | transpose | map({(.[0]): .[1]}) | add] | map({(.["モデル"]): .}) | add
  | .["gpt-9-nova"]["Codex 週枠 推定（%）"] == null and .["gpt-9-nova"]["未推定のモデル"] == "gpt-9-nova" and .["gpt-9-nova"]["未推定のトークン（百万）"] == 5
    and (.["gpt-6.3-astra"]["Codex 週枠 推定（%）"] > 0) and .["gpt-6.3-astra"]["未推定のモデル"] == ""
    and .["claude-opus-5-5"]["Codex 週枠 推定（%）"] == 0' "$tmp/response" >/dev/null
echo '合成の未登録モデル: Codex 週枠の推定は未推定（NULL）、未推定のモデル・トークンに出る。登録済みは推定あり、対象外は 0'
# BOXP-1314 所見: 同じ票に未推定の Codex モデルと Claude があっても、Codex 週枠の推定は 0 ではなく未推定（NULL）。
# 対象外のモデルだけの票は 0（該当なし）、係数ありと未推定が混ざる票は推定あり＋未推定の量。
sql=$(jq -r '.panels[] | select(.id == 3) | .targets[] | select(.refId == "A") | .rawSql' "$dashboard" | sed -E 's/ FROM ai_ops_usage_v1 WHERE .* GROUP BY / FROM synthetic GROUP BY /')
sql="WITH synthetic AS (SELECT *, toDateTime64('2026-12-20 00:00:00', 6, 'UTC') AS start_time FROM values('model String, provider String, total_tokens UInt64, trace_id String, ticket String', ('gpt-9-nova', 'codex', 2000000, 't1', 'BOXP-1'), ('claude-opus-5-5', 'claude', 5000000, 't2', 'BOXP-1'), ('claude-opus-5-5', 'claude', 1000000, 't3', 'BOXP-2'), ('gpt-9-nova', 'codex', 1000000, 't4', 'BOXP-3'), ('gpt-6.2-sol', 'codex', 1000000, 't5', 'BOXP-3'))) $sql"
jq -n --arg sql "$sql" '{queries:[{refId:"A",datasource:{uid:"langfuse-clickhouse",type:"grafana-clickhouse-datasource"},rawSql:$sql,format:1,queryType:"sql",editorType:"sql"}],from:"now-1h",to:"now"}' > "$tmp/request"
query "$tmp/request" > "$tmp/response"; ok "$tmp/response"
jq -e '.results.A.frames[0] | (.schema.fields | map(.name)) as $n | [.data.values | transpose[] | [$n, .] | transpose | map({(.[0]): .[1]}) | add] | map({(.["票"]): .}) | add
  | .["BOXP-1"]["Codex 週枠 推定（%）"] == null and .["BOXP-1"]["Codex 週枠 推定幅（%）"] == null and .["BOXP-1"]["未推定のモデル"] == "gpt-9-nova"
    and (.["BOXP-1"]["Claude 共有週枠 推定（%）"] > 0)
    and .["BOXP-2"]["Codex 週枠 推定（%）"] == 0
    and (.["BOXP-3"]["Codex 週枠 推定（%）"] > 0) and .["BOXP-3"]["未推定のモデル"] == "gpt-9-nova"' "$tmp/response" >/dev/null || { echo '合成の票: 期待と違う' >&2; jq -c '.results.A.frames[0].data.values' "$tmp/response" >&2; exit 1; }
echo '合成の票: 未推定の Codex と Claude が混ざる票の Codex 週枠は未推定（NULL）、Claude だけの票は 0、係数あり＋未推定の票は推定あり'
# BOXP-1314 追補: 欠測（モデル名なしで提供元 codex、モデル名ありで提供元不明）は未推定に入れない。Codex 週枠の推定も未推定（NULL）にしない
sql=$(jq -r '.panels[] | select(.id == 3) | .targets[] | select(.refId == "A") | .rawSql' "$dashboard" | sed -E 's/ FROM ai_ops_usage_v1 WHERE .* GROUP BY / FROM synthetic GROUP BY /')
sql="WITH synthetic AS (SELECT *, toDateTime64('2026-12-20 00:00:00', 6, 'UTC') AS start_time FROM values('model String, provider String, total_tokens UInt64, trace_id String, ticket String', ('', 'codex', 3000000, 't1', 'BOXP-1'), ('gpt-6.3-astra', 'codex', 1000000, 't2', 'BOXP-1'), ('gpt-9-nova', '(不明)', 1000000, 't3', 'BOXP-2'))) $sql"
jq -n --arg sql "$sql" '{queries:[{refId:"A",datasource:{uid:"langfuse-clickhouse",type:"grafana-clickhouse-datasource"},rawSql:$sql,format:1,queryType:"sql",editorType:"sql"}],from:"now-1h",to:"now"}' > "$tmp/request"
query "$tmp/request" > "$tmp/response"; ok "$tmp/response"
jq -e '.results.A.frames[0] | (.schema.fields | map(.name)) as $n | [.data.values | transpose[] | [$n, .] | transpose | map({(.[0]): .[1]}) | add] | map({(.["票"]): .}) | add
  | .["BOXP-1"]["未推定のモデル"] == "" and .["BOXP-1"]["未推定のトークン（百万）"] == 0 and (.["BOXP-1"]["Codex 週枠 推定（%）"] > 0)
    and .["BOXP-2"]["未推定のモデル"] == "" and .["BOXP-2"]["Codex 週枠 推定（%）"] == 0' "$tmp/response" >/dev/null || { echo '合成の欠測: 期待と違う' >&2; jq -c '.results.A.frames[0].data.values' "$tmp/response" >&2; exit 1; }
echo '合成の欠測: モデル名なし・提供元不明の行は未推定に入らず、Codex 週枠の推定を NULL にしない'
# BOXP-1371: Opus 5.6 は実測由来（仕様 5-5）で「暫定のモデル」に出ない。適用を確認した倍率は期間内の記録の下限・上限に掛かり、始端の直前と終端ちょうどは通常に戻る。
sql=$(jq -r '.panels[] | select(.id == 3) | .targets[] | select(.refId == "A") | .rawSql' "$dashboard" | sed -E 's/ FROM ai_ops_usage_v1 WHERE .* GROUP BY / FROM synthetic GROUP BY /')
sql="WITH synthetic AS (SELECT * EXCEPT ts, toDateTime64(ts, 6, 'UTC') AS start_time FROM values('model String, provider String, total_tokens UInt64, trace_id String, ticket String, ts String', ('claude-opus-5-5', 'claude', 100000000, 't1', 'BEFORE', '2026-12-21 18:59:59'), ('claude-opus-5-5', 'claude', 100000000, 't2', 'START', '2026-12-21 19:00:00'), ('claude-opus-5-5', 'claude', 100000000, 't3', 'LAST', '2027-01-03 23:59:59'), ('claude-opus-5-5', 'claude', 100000000, 't4', 'END', '2027-01-04 00:00:00'), ('claude-opus-5-6', 'claude', 100000000, 't5', 'OPUS56', '2027-01-04 00:00:00'), ('claude-sonnet-5-6', 'claude', 100000000, 't6', 'SONNET', '2027-01-04 00:00:00'))) $sql"
jq -n --arg sql "$sql" '{queries:[{refId:"A",datasource:{uid:"langfuse-clickhouse",type:"grafana-clickhouse-datasource"},rawSql:$sql,format:1,queryType:"sql",editorType:"sql"}],from:"now-1h",to:"now"}' > "$tmp/request"
query "$tmp/request" > "$tmp/response"; ok "$tmp/response"
jq -e '.results.A.frames[0] | (.schema.fields | map(.name)) as $n | [.data.values | transpose[] | [$n, .] | transpose | map({(.[0]): .[1]}) | add] | map({(.["票"]): .}) | add
  | def near($lo; $hi): .["Claude 共有週枠 推定幅（%）"] | split("〜") | map(tonumber) | (.[0] - $lo | fabs < 0.02) and (.[1] - $hi | fabs < 0.02);
  (.BEFORE | near(2; 2.3)) and (.START | near(1; 1.15)) and (.LAST | near(1; 1.15)) and (.END | near(2; 2.3)) and (.OPUS56 | near(3.5; 4.9))
    and .OPUS56["暫定のモデル"] == "" and .OPUS56["暫定のトークン（百万）"] == 0 and .END["暫定のモデル"] == ""
    and (.START["Claude 共有週枠 推定（%）"] - 1.075 | fabs < 1e-9)
    and .SONNET["Claude 共有週枠 推定（%）"] == null and .SONNET["未推定のモデル"] == "claude-sonnet-5-6"' "$tmp/response" >/dev/null || { echo '合成の実測・倍率: 期待と違う' >&2; jq -c '.results.A.frames[0].data.values' "$tmp/response" >&2; exit 1; }
echo '合成の実測・倍率: 期間の境界で下限・上限とも半分になり終端で戻る。Opus 5.6 は実測由来、Sonnet 5.6 は未推定（NULL）'
