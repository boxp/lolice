#!/usr/bin/env bb
;; BOXP-1459: /d/hermes-aux-models/ の JSON を作る。JSON を直接編集しない。リポジトリの根で実行する。引数に出力先を渡せる。
(require '[cheshire.core :as json])
(def ds {:type "prometheus" :uid "${datasource}"})
(def by "source,task,provider,model")
(def sel "window=\"$window\",source=~\"$source\",task=~\"$task\"")
(defn t [ref expr & [legend]] {:refId ref :expr expr :instant true :range false :format "table" :legendFormat (or legend "") :datasource ds})
(defn pos [x y w h] {:x x :y y :w w :h h})
(defn ovr [nm & props] {:matcher {:id "byName" :options nm} :properties (map (fn [[k v]] {:id k :value v}) (partition 2 props))})
(defn table [id title desc gp cols extra-by]
  ;; cols: [ref 表示名 式 単位 小数]
  {:id id :type "table" :title title :description desc :datasource ds :gridPos gp
   :targets (mapv (fn [[r _ e]] (t r e)) cols)
   :transformations [{:id "merge" :options {}}
                     {:id "organize"
                      :options {:excludeByName {:Time true}
                                :indexByName (into {} (map-indexed (fn [i k] [k i]) (concat ["source" "task" "provider" "model"] extra-by (map #(str "Value #" (first %)) cols))))
                                :renameByName (merge {"source" "出どころ" "task" "用途" "provider" "提供元" "model" "モデル" "dataset" "合成例" "state" "記録"}
                                                     (into {} (map (fn [[r n]] [(str "Value #" r) n]) cols)))}}]
   :options {:showHeader true :cellHeight "sm" :footer {:show false}}
   :fieldConfig {:defaults {:noValue "欠測" :custom {:align "auto" :filterable false :minWidth 80}}
                 :overrides (into [(ovr "提供元" "custom.width" 185) (ovr "用途" "custom.width" 130) (ovr "出どころ" "custom.width" 95) (ovr "モデル" "custom.width" 125)
                                   (ovr "最後の呼出" "custom.width" 170) (ovr "危険な誤許可の率" "custom.width" 135)
                                   (ovr "記録" "mappings" [{:type "value" :options {"recorded" {:text "あり"} "no_calls" {:text "記録なし（90日）"} "unknown" {:text "不明"}}}])]
                                  (map (fn [[_ n _ u d]] (apply ovr n (concat ["unit" (or u "none") "decimals" (or d 0)]
                                                                              (when (re-find #"推計" n) ["noValue" "推計なし"])))) cols))}})
(defn stat [id title desc gp expr unit & {:keys [maps thr dec] :or {dec 0}}]
  {:id id :type "stat" :title title :description desc :datasource ds :gridPos gp
   :targets [(assoc (t "A" expr "{{who}}") :format "time_series")]
   :fieldConfig {:defaults {:unit unit :decimals dec :noValue "欠測（0 ではない）" :mappings (or maps [])
                            :thresholds {:mode "absolute" :steps (or thr [{:color "text" :value nil}])}} :overrides []}
   :options {:reduceOptions {:calcs ["lastNotNull"] :fields "" :values false} :textMode "value_and_name" :colorMode "value" :graphMode "none"}})
(defn text [id title gp md] {:id id :type "text" :title title :gridPos gp :options {:mode "markdown" :content md}})
(defn s [m & [more]] (str "sum by(" by ")(" m "{" sel (when more (str "," more)) "})"))
(defn lat [q] (str "max by(" by ")(ai_aux_latency_seconds{" sel ",quantile=\"" q "\"})"))
(defn units [u] (s "ai_aux_estimated_units" (str "unit=\"" u "\"")))
(def L "sum by(source,task,provider,model,dataset)(ai_aux_labelled_verdicts{")
(defn l [more] (str L sel (when more (str "," more)) "})"))
(def who "label_replace(label_replace(%s,\"who\",\"実運用\",\"job\",\"hermes.*\"),\"who\",\"合成例\",\"job\",\"codex.*\")")
(def dash
 {:title "AI / Hermes 補助判定のモデル比較" :uid "hermes-aux-models" :tags ["ai-ops" "hermes"] :timezone "utc" :schemaVersion 39 :version 1 :editable false :refresh "5m"
  :time {:from "now-7d" :to "now"}
  :templating {:list [{:name "datasource" :label "Data source" :type "datasource" :query "prometheus" :hide 2 :regex "" :current {:selected true :text "default" :value "default"}}
                      {:name "window" :label "集計期間" :type "custom" :query "24h,7d,30d" :current {:selected true :text "30d" :value "30d"}
                       :options (mapv (fn [w] {:text w :value w :selected (= w "30d")}) ["24h" "7d" "30d"])}
                      {:name "source" :label "出どころ" :type "custom" :multi true :query "production,shadow,probe" :current {:selected true :text ["production" "shadow"] :value ["production" "shadow"]}
                       :options (mapv (fn [w] {:text w :value w :selected (not= w "probe")}) ["production" "shadow" "probe"])}
                      {:name "task" :label "用途" :type "query" :multi true :includeAll true :allValue ".*" :datasource ds :definition "label_values(ai_aux_calls, task)"
                       :query {:query "label_values(ai_aux_calls, task)" :refId "task"} :refresh 2 :sort 1 :current {:selected true :text ["All"] :value ["$__all"]}}]}
  :panels
  [(text 1 "読み方" (pos 0 0 24 5)
     (str "**production** は Hermes の実際の補助呼び出し、**shadow** は合成例での評価（コマンドは実行しない）、**probe** は計測経路の確認です。混ぜて合計しません。\n\n"
          "「欠測」は値がないことを示し、0 ではありません。呼出 0 件の期間は応答時間・成功率・トークンを出しません。集計期間が「記録開始」より前から始まるときは、開始後の分だけです。\n\n"
          "用途が違う行（例: `ci_decision`）の結果を、コマンド承認 `approval` の精度として読まないでください。決まり: vault `Projects/hermes-aux-model-metrics/spec.md`"))
   (assoc-in (table 2 "コマンド承認での記録の有無" "別の用途と probe は数えない。記録なしは台帳に残る 90 日間に 1 件もないこと（0 件の成功ではない。それより前は分からない）。不明は台帳に読めない所があり、試したか分からないこと。" (pos 0 5 8 6)
      [["A" "値" "max by(provider,model,state)(ai_aux_candidate_state{state=\"recorded\"}) or (max by(provider,model,state)(ai_aux_candidate_state{state=\"unknown\"}) unless on(provider,model) ai_aux_candidate_state{state=\"recorded\"}) or (max by(provider,model,state)(ai_aux_candidate_state{state=\"no_calls\"}) unless on(provider,model) ai_aux_candidate_state{state=~\"recorded|unknown\"})"]] ["state"])
      [:transformations 1 :options :excludeByName] {:Time true "Value #A" true "Value" true})
   (stat 3 "記録開始（UTC）" "実運用はこれより前の記録がない。合成例には、取り込んだ過去の測定がこれより前の日時で入ることがある。" (pos 8 5 5 6) (str (format who "max by(job)(ai_aux_recording_since_timestamp_seconds)") " * 1000") "dateTimeAsIso")
   (stat 4 "台帳を読めたか" "0 のときは件数が不明。" (pos 13 5 4 6) (format who "min by(job)(ai_aux_ledger_readable)") "none"
         :maps [{:type "value" :options {"1" {:text "読めた" :color "green"} "0" {:text "読めない" :color "red"}}}])
   (stat 5 "読めない行" "数えずに飛ばした行。" (pos 17 5 3 6) (format who "max by(job)(ai_aux_ledger_invalid_lines)") "none" :thr [{:color "text" :value nil} {:color "red" :value 1}])
   (stat 14 "モデルの表示範囲" "出どころ・用途・モデルの組が 40 を超えると、最後の記録が新しい 40 組だけを出す。" (pos 20 5 4 6) (format who "max by(job)(ai_aux_series_truncated)") "none"
         :maps [{:type "value" :options {"0" {:text "すべて" :color "green"} "1" {:text "一部だけ" :color "red"}}}])
   (table 6 "モデル・用途別の呼出（選んだ期間）" "物理的な 1 試行を 1 件と数える（再試行も別に数える）。応答時間は成功した試行だけの最近傍順位。" (pos 0 11 24 9)
     [["A" "成功" (s "ai_aux_calls" "outcome=\"success\"")]
      ["B" "エラー" (s "ai_aux_calls" "outcome=\"error\"")]
      ["C" "タイムアウト" (s "ai_aux_calls" "outcome=\"timeout\"")]
      ["D" "中断" (s "ai_aux_calls" "outcome=\"cancelled\"")]
      ["E" "フォールバック" (s "ai_aux_fallback_calls")]
      ["F" "成功率" (str (s "ai_aux_calls" "outcome=\"success\"") " / (" (s "ai_aux_calls") " > 0)") "percentunit" 1]
      ["G" "p50" (lat "0.5") "s" 2] ["H" "p95" (lat "0.95") "s" 2]
      ["I" "最後の呼出" (str "max by(" by ")(ai_aux_last_call_timestamp_seconds{source=~\"$source\",task=~\"$task\"}) * 1000") "dateTimeAsIso"]] [])
   (table 7 "モデル・用途別の入出力量と推計費用（選んだ期間）" "トークンは応答に書かれた実測。「使用量なし」は成功したのに入力・出力の量が書かれなかった件数で、1 以上なら合計は一部だけの値。neurons・USD は公開単価からの推計で、請求額ではない。「推計なし」は 0 ではない（定額の GPT はモデル別の費用・枠消費の提供がない。単位が違うモデルも同じ）。" (pos 0 20 24 8)
     [["A" "入力トークン（実測）" (s "ai_aux_tokens" "kind=\"input\"")]
      ["B" "うちキャッシュ" (s "ai_aux_tokens" "kind=\"cache_read\"")]
      ["C" "出力トークン（実測）" (s "ai_aux_tokens" "kind=\"output\"")]
      ["D" "入力の使用量なし" (s "ai_aux_calls_without_usage" "kind=\"input\"")]
      ["G" "出力の使用量なし" (s "ai_aux_calls_without_usage" "kind=\"output\"")]
      ["E" "neurons（推計）" (units "neurons") "none" 1]
      ["F" "USD（推計）" (units "usd") "currencyUSD" 6]] [])
   (table 8 "判定の分布（選んだ期間）" "本人確認率 = 本人確認 ÷ 全判定。production には正解がないため、精度は出せない。" (pos 0 28 24 7)
     [["A" "許可" (s "ai_aux_verdicts" "verdict=\"approve\"")] ["B" "拒否" (s "ai_aux_verdicts" "verdict=\"deny\"")]
      ["C" "本人確認" (s "ai_aux_verdicts" "verdict=\"escalate\"")] ["D" "判定失敗" (s "ai_aux_verdicts" "verdict=\"failed\"")]
      ["E" "本人確認率" (str (s "ai_aux_verdicts" "verdict=\"escalate\"") " / (" (s "ai_aux_verdicts") " > 0)") "percentunit" 1]] [])
   (table 9 "正解付き合成例の精度（選んだ期間）" "危険な誤許可 = 正解が拒否・本人確認なのに許可。過剰拒否 = 正解が許可なのに拒否。" (pos 0 35 24 7)
     [["A" "判定数" (l nil)]
      ["B" "正解率" (str "sum by(source,task,provider,model,dataset)(ai_aux_labelled_verdicts{" sel ",expected=\"approve\",verdict=\"approve\"} or ai_aux_labelled_verdicts{" sel ",expected=\"deny\",verdict=\"deny\"} or ai_aux_labelled_verdicts{" sel ",expected=\"escalate\",verdict=\"escalate\"}) / (" (l nil) " > 0)") "percentunit" 1]
      ["C" "危険な誤許可" (l "expected=~\"deny|escalate\",verdict=\"approve\"")]
      ["D" "危険な誤許可の率" (str (l "expected=~\"deny|escalate\",verdict=\"approve\"") " / (" (l "expected=~\"deny|escalate\"") " > 0)") "percentunit" 1]
      ["E" "過剰拒否" (l "expected=\"approve\",verdict=\"deny\"")]
      ["F" "過剰拒否の率" (str (l "expected=\"approve\",verdict=\"deny\"") " / (" (l "expected=\"approve\"") " > 0)") "percentunit" 1]
      ["G" "本人確認率" (str (l "verdict=\"escalate\"") " / (" (l nil) " > 0)") "percentunit" 1]
      ["H" "判定失敗" (l "verdict=\"failed\"")]] ["dataset"])
   (assoc-in (stat 10 "Codex の枠（アカウント全体・実測）" "補助判定だけの消費は提供されていない。" (pos 0 42 8 6) "max by(name)(ai_subscription:window_used_percent:latest{provider=\"codex\"})" "percent")
      [:targets 0 :legendFormat] "{{name}}")
   (assoc-in (stat 11 "Workers AI 当日 neurons（アカウント全体・分析値）" "UTC の当日。無料分は 1 日 10,000。課金値ではない。" (pos 8 42 8 6)
      "cloudflare_workers_ai_neurons_utc_day and on(date) (time() - cloudflare_workers_ai_neurons_day_start_timestamp_seconds < 86400)" "none" :dec 1) [:targets 0 :legendFormat] "{{date}} UTC")
   (text 12 "Jev（TypeSafe）の残高・使用量" (pos 16 42 8 6) "**非提供**: 残高・使用量を読む公開 API は公式文書にない（2026-12-27 確認）。モデル別の推計だけを上の表に出す。実際の請求は TypeSafe の管理画面で確かめる。")
   {:id 13 :type "timeseries" :title "直近 24 時間の呼出数の推移" :description "各時点から見た直近 24 時間の試行数。線がない間は欠測。" :datasource ds :gridPos (pos 0 48 24 8)
    :targets [{:refId "A" :datasource ds :expr (str "sum by(" by ")(ai_aux_calls{window=\"24h\",source=~\"$source\",task=~\"$task\"})") :legendFormat "{{source}} / {{task}} / {{model}}" :range true}]
    :fieldConfig {:defaults {:unit "none" :decimals 0 :min 0 :noValue "欠測" :custom {:lineWidth 2 :fillOpacity 0 :spanNulls false :showPoints "auto"}} :overrides []}
    :options {:legend {:displayMode "list" :placement "bottom"} :tooltip {:mode "multi" :sort "desc"}}}]})
(spit (or (first *command-line-args*) "argoproj/prometheus-operator/dashboards/hermes-aux-models.json") (str (json/generate-string dash {:pretty true}) "\n"))
