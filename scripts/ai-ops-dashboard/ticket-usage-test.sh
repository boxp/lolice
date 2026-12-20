#!/usr/bin/env bash
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
dashboard=argoproj/prometheus-operator/dashboards/ai-ops-ticket-usage.json
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
bb scripts/ai-ops-dashboard/ticket-usage.bb
cp "$dashboard" "$tmp/first"
bb scripts/ai-ops-dashboard/ticket-usage.bb
cmp "$tmp/first" "$dashboard"
jq -e '.uid == "ai-ops-ticket-usage" and .timezone == "Asia/Tokyo"' "$dashboard" >/dev/null
jq -e '[.panels[].id] | length == (unique | length)' "$dashboard" >/dev/null
jq -e '[.. | objects | .rawSql? // empty | contains("ai_ops_usage_v1") and contains("$__timeFilter") and (test("\\b(input|output|metadata)\\b") | not)] | length > 0 and all' "$dashboard" >/dev/null
jq -e '[.. | objects | .rawSql? // empty | gsub("'"'"'[^'"'"']*'"'"'|`[^`]*`"; "") | test("[^\\x00-\\x7F]") | not] | length > 0 and all' "$dashboard" >/dev/null
jq -e '[.. | objects | .rawSql? // empty | test("\\bAS (start_time|trace_id|observation_id|trace_name|model|provider|route|ticket|input_tokens|cache_read_tokens|cache_write_tokens|output_tokens|reasoning_tokens|total_tokens|other_tokens|has_usage)\\b"; "i") | not] | length > 0 and all' "$dashboard" >/dev/null
bb -e '(require (quote [clojure.edn :as e]) (quote [cheshire.core :as j]) (quote [clojure.string :as s])) (let [c (e/read-string (slurp "scripts/ai-ops-dashboard/quota-coefficients.edn")) d (j/parse-string (slurp "argoproj/prometheus-operator/dashboards/ai-ops-ticket-usage.json") true) sql (s/join " " (keep :rawSql (mapcat :targets (:panels d)))) text (s/join " " (keep (comp :content :options) (:panels d)))] (doseq [n (mapcat val (mapcat (comp seq :coef) (:windows c)))] (assert (s/includes? sql (str (bigdec n))))) (doseq [w (:windows c)] (assert (s/includes? text (:label w))) (doseq [k [:estimated-at :source]] (assert (s/includes? text (k w))))) (assert (s/includes? text "2026-12-05 22:00")) (assert (s/includes? text "2026-12-19 10:00")) (assert (s/includes? sql "gpt-6.3-astra")))'
jq -e '[.. | objects | .expr? // empty | select(test("(rate|increase)\\([^)]*ai_subscription_window_used_percent"))] | length == 0' "$dashboard" >/dev/null
jq -e '[.panels[].gridPos as $g | range($g.x; $g.x+$g.w) as $x | range($g.y; $g.y+$g.h) as $y | "\($x),\($y)"] | length == (unique | length)' "$dashboard" >/dev/null
jq -e '[.panels[] | select(any(.targets[]?; (.rawSql // "") | contains("$__interval_s"))) | .interval == "$bin"] | length > 0 and all' "$dashboard" >/dev/null
jq -e '[.panels[] | select(.type == "timeseries" and .datasource.type != "prometheus") | .fieldConfig.defaults.custom.stacking.mode == "none"] | length > 0 and all' "$dashboard" >/dev/null
# 下段（アカウント全体の実測）は上の選択に連動しない
jq -e '(.panels | map(select(.type == "row" and (.title | startswith("アカウント全体の実測")))) | .[0].gridPos.y) as $y | [.panels[] | select(.gridPos.y > $y and .type != "text") | .targets[] | (.rawSql // .expr) | test("\\$\\{(ticket|model|route|provider)")] | length > 0 and (any | not)' "$dashboard" >/dev/null
# 見出し・列名・凡例に略語や英語の内部名を出さない
jq -e '[(.panels[].title), (.templating.list[].label), (.. | objects | .rawSql? // empty | [scan("AS `([^`]*)`")[0]] | .[])] | map(select(test("\\b(bin|pt|used%|ticket_label|runs|models|routes|first_JST|last_JST)\\b|_sum\\b"; "i"))) | length == 0' "$dashboard" >/dev/null
if command -v kustomize >/dev/null; then kustomize build argoproj/prometheus-operator >/dev/null; else echo 'kustomize がないため build をスキップ'; fi
# organize は単一フレームにしか効かないため、複数クエリのパネルは先に結合する（題名の対応だけに使う T は結合しない）
jq -e '[.panels[] | select((.targets | length) > 1 and all(.targets[]; .refId != "T")) | .transformations[0].id | IN("joinByField", "merge")] | length > 0 and all' "$dashboard" >/dev/null
jq -e '.panels[] | select(.id == 10) | .transformations[0].options.byField == "w" and (.targets[1].rawSql | contains("AS w,"))' "$dashboard" >/dev/null
# 結合後に ClickHouse 側の列へ付く refId 接尾辞（" B"）を元の名前へ戻す
jq -e '.panels[] | select(.id == 10) | .transformations[1].options.renameByName | has("推定の合計（%） B") and has("推定幅（%） B")' "$dashboard" >/dev/null
# 推移と使用率で同じ週枠は同じ色
jq -e '[.panels[] | select(.id == 6 or .id == 9) | [.fieldConfig.overrides[] | {n: .matcher.options, c: .properties[0].value.fixedColor}]] | .[0] == .[1] and (.[0] | length) >= 3' "$dashboard" >/dev/null
# 重なった棒で週枠が隠れないよう、推定の推移は線で描く。比較表は全列が見えるよう全幅にする
jq -e '.panels[] | select(.id == 6) | .fieldConfig.defaults.custom.drawStyle == "line"' "$dashboard" >/dev/null
jq -e '.panels[] | select(.id == 10) | .gridPos.w == 24' "$dashboard" >/dev/null
# 記録の欠け表の長い見出しが折り返しで切れないよう幅を確保する
jq -e '.panels[] | select(.id == 7) | [.fieldConfig.overrides[] | select(.matcher.options == "未推定のトークン（百万）") | .properties[0].value] == [250]' "$dashboard" >/dev/null
# 票の表示は「票番号 題名」。題名は Prometheus（認証済み Grafana 内）から引き、repo には置かない
jq -e '.templating.list[] | select(.name == "ticket") | .datasource.type == "prometheus" and (.query.query | contains("ai_ops_ticket_title_info")) and .allValue == "'"'"'__all__'"'"'" and (.regex | contains("?<text>") and contains("?<value>")) and .allowCustomValue == true' "$dashboard" >/dev/null
# 「すべて」は選択肢の列挙ではなく絞り込みなし（題名の系列に無い票の利用も落とさない）
jq -e '[.. | objects | .rawSql? // empty | select(contains("${ticket:singlequote}")) | contains("'"'"'__all__'"'"' IN (${ticket:singlequote}) OR")] | length > 0 and all' "$dashboard" >/dev/null
# 票の列を持つ表は、題名の系列を票の列で外部結合して「題名」列を出す（値の対応では行の高さと inspect が票番号のままになるため使わない）
jq -e '[.panels[] | select(any(.fieldConfig.overrides[]?; .matcher.options == "票")) | ([.transformations[].id] == ["renameByRegex", "renameByRegex", "joinByField", "renameByRegex", "filterByValue", "organize"] and .transformations[2].options == {byField: "票", mode: "outerTabular"} and .transformations[4].options.filters[0].fieldName == "実行回数" and any(.targets[]; .refId == "T" and (.expr | contains("ai_ops_ticket_title_info"))) and (.options.sortBy[0].displayName | endswith(" 推定（%）")))] | length == 2 and all' "$dashboard" >/dev/null
jq -e '[.. | objects | select(.id? == "configFromData")] | length == 0' "$dashboard" >/dev/null
# 題名の列は折り返して全文を出し、inspect でも本当の題名を見られる。題名が無い票は「記録なし」と取り違えない表示にする
jq -e '[.panels[] | .fieldConfig.overrides[]? | select(.matcher.options == "題名") | ([.properties[] | {(.id): .value}] | add) | .["custom.wrapText"] == true and .["custom.inspect"] == true and .noValue == "（題名なし）"] | length == 2 and all' "$dashboard" >/dev/null
# BOXP-1314: 係数の無いモデルは 0 % ではなく NULL（未推定）。対象外のモデルだけ 0（該当なし）
jq -e '[.. | objects | .rawSql? // empty | select(contains("multiIf(")) | ([scan("multiIf\\(")] | length) == ([scan("\\), NULL, 0\\) \\* total_tokens")] | length)] | length > 0 and all' "$dashboard" >/dev/null
# 推定の列が空のときは「未推定」と出し、「記録なし」や 0 と取り違えない
jq -e '[.panels[] | select(.id == 3 or .id == 4 or .id == 5) | any(.fieldConfig.overrides[]; .matcher.options == ".*推定(幅)?（%）$" and any(.properties[]; .id == "noValue" and .value == "未推定"))] | length == 3 and all' "$dashboard" >/dev/null
# 票・モデル別の表は未推定のモデルとトークンを同じ行に出す
jq -e '[.panels[] | select(.id == 3 or .id == 4 or .id == 5) | .targets[0].rawSql | contains("AS `未推定のモデル`") and contains("AS `未推定のトークン（百万）`")] | length == 3 and all' "$dashboard" >/dev/null
# 自動検知とモデルの対応状況は下段（選択に連動しない）にあり、収集側の指標を読む
jq -e '(.panels | map(select(.type == "row" and (.title | startswith("アカウント全体の実測")))) | .[0].gridPos.y) as $y | [.panels[] | select(.id == 12 or .id == 13) | .gridPos.y > $y] | length == 2 and all' "$dashboard" >/dev/null
jq -e '[.panels[] | select(.id == 12) | .targets[].expr] | (map(select(contains("ai_quota_estimate_status"))) | length) >= 1 and (map(select(contains("ai_quota_measured_increase_percent"))) | length) == 1' "$dashboard" >/dev/null
jq -e '.panels[] | select(.id == 13) | .targets[0].expr | contains("ai_quota_model_tokens_24h")' "$dashboard" >/dev/null
# BOXP-1314 所見: 係数のある行が無く未推定の行がある集まりは NULL（同じ票の対象外の 0 で未推定を 0 % に見せない）
jq -e '[.. | objects | .rawSql? // empty | select(contains("sum(multiIf(")) | ([scan("if\\(countIf\\(model IN \\([^)]*\\)\\) = 0 AND countIf\\(")] | length) == ([scan("NULL, sum\\(multiIf\\(")] | length) and ([scan("NULL, sum\\(multiIf\\(")] | length) > 0] | length > 0 and all' "$dashboard" >/dev/null
# 欠測（モデル名なし・提供元不明）の件数を記録の欠け表に出す
jq -e '.panels[] | select(.id == 7) | .targets[0].rawSql | contains("AS `モデル名なし・提供元不明の呼び出し`")' "$dashboard" >/dev/null
# 利用可能なモデルの対応状況（TD-01）は下段にあり、収集側の指標を読む
jq -e '(.panels | map(select(.type == "row" and (.title | startswith("アカウント全体の実測")))) | .[0].gridPos.y) as $y | .panels[] | select(.id == 14) | .gridPos.y > $y and (.targets[0].expr | contains("ai_quota_available_model{")) and .fieldConfig.defaults.noValue == "一覧を読めていない（不明）"' "$dashboard" >/dev/null
# BOXP-1314 追補: 比較表の実測は推定のある 3 つの週枠だけ（Gemini などの枠が「記録なし」の行として混ざらない）
jq -e '.panels[] | select(.id == 10) | .targets[0].expr | contains("name=~\"shared_7d|fable_7d|primary\"")' "$dashboard" >/dev/null
# 自動検知の推定の下限・上限が空（未推定のモデルだけの窓）なら「未推定」と出し、0 や「なし」と取り違えない
jq -e '.panels[] | select(.id == 12) | [.fieldConfig.overrides[] | select(.matcher.options == "推定の下限（%）" or .matcher.options == "推定の上限（%）") | any(.properties[]; .id == "noValue" and .value == "未推定")] | length == 2 and all' "$dashboard" >/dev/null
# 欠測（モデル名なし・提供元不明）は未推定・対象外より先に判定する（対象の条件に欠測の除外が入る）
jq -e '[.. | objects | .rawSql? // empty | select(contains("multiIf(")) | ([scan("\\(provider = '"'"'[a-z]+'"'"' AND NOT \\(model = '"'"''"'"' OR")] | length) > 0] | length > 0 and all' "$dashboard" >/dev/null
# 係数表の全モデル名が票別 SQL に入る（経路ごとの対応差を CI で検出する。仕様 5-1）
bb -e '(require (quote [clojure.edn :as e]) (quote [cheshire.core :as j]) (quote [clojure.string :as s])) (let [c (e/read-string (slurp "scripts/ai-ops-dashboard/quota-coefficients.edn")) d (j/parse-string (slurp "argoproj/prometheus-operator/dashboards/ai-ops-ticket-usage.json") true) sql (s/join " " (keep :rawSql (mapcat :targets (:panels d))))] (doseq [m (mapcat (comp keys :coef) (:windows c))] (assert (s/includes? sql (str "model = '"'"'" m "'"'"'")) m)))'
echo 'ticket usage tests passed'
