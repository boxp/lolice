#!/usr/bin/env bb
;; BOXP-1314: 週枠消費の推定・未推定・乖離の判定。期待値は仕様（Obsidian Projects/model-usage-attribution/quota-estimate-spec.md）
;; の規則と例から書いた（実装の出力は写していない）。実 Grafana・実 Prometheus は呼ばない。
(require '[clj-yaml.core :as yaml])
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.edn :as edn] '[clojure.string :as str])
(load-file "scripts/ai-ops-dashboard/quota_estimate.bb")
(alias 'qe 'quota-estimate)

(def cfg (edn/read-string (slurp "scripts/ai-ops-dashboard/quota-coefficients.edn")))
(defn w [k] (first (filter #(= k (:key %)) (:windows cfg))))
(defn approx= [a b] (< (abs (- a b)) 1e-9))

(deftest classify-by-window-target
  (testing "仕様 2-1/2-2: 対象で係数あり=推定、対象で係数なし=未推定、対象外=該当なし、モデル名なし=欠測"
    (is (= :estimated (qe/classify (w "codex") "gpt-6.3-astra" "codex")))
    (is (= :unestimated (qe/classify (w "codex") "gpt-9-nova" "codex")) "未登録の Codex モデルは 0 ではなく未推定")
    (is (= :na (qe/classify (w "codex") "claude-opus-5-5" "claude")))
    (is (= :unestimated (qe/classify (w "shared") "claude-haiku-5-5" "claude")) "Haiku は共有週枠を減らすが係数なし")
    (is (= :na (qe/classify (w "fable") "claude-haiku-5-5" "claude")) "Fable 専用週枠は Fable 以外を対象にしない")
    (is (= :estimated (qe/classify (w "fable") "claude-opus-5-5" "claude")) "係数表にあれば型に関係なく対象")
    (is (= :unestimated (qe/classify (w "fable") "claude-fable-6-0" "claude")) "改名・新版の Fable は未推定")
    (is (= :missing (qe/classify (w "codex") "(モデル未記録)" "(不明)")))))

(def rows-1219
  ;; 12/19 00:00-02:00 UTC の Langfuse の集計（百万トークン単位の値を仕様の例に合わせて丸めたもの）
  [{:model "gpt-6.3-astra" :provider "codex" :tokens 63140000 :calls 46 :no-usage 0}
   {:model "gpt-6.1-terra" :provider "codex" :tokens 3940000 :calls 17 :no-usage 0}
   {:model "gpt-6.1-sol" :provider "codex" :tokens 1020000 :calls 1 :no-usage 0}])

(deftest estimate-ranges
  (let [e (get (qe/estimate cfg rows-1219) "codex")]
    (is (approx= (:low e) (+ (* 63.14 0.115) (* 4.96 0.15))))
    (is (approx= (:high e) (+ (* 63.14 0.135) (* 4.96 0.31))))
    (is (approx= (:mid e) (/ (+ (:low e) (:high e)) 2)))
    (is (empty? (:unestimated e))))
  (testing "未登録モデルを混ぜると、未推定の量に出て推定には入らない（0 % 扱いの回帰試験）"
    (let [e (get (qe/estimate cfg (conj rows-1219 {:model "gpt-9-nova" :provider "codex" :tokens 5000000 :calls 3 :no-usage 0})) "codex")]
      (is (= {"gpt-9-nova" 5000000} (:unestimated e)))
      (is (approx= (:high e) (+ (* 63.14 0.135) (* 4.96 0.31))))))
  (testing "欠測は件数で数え、推定にも未推定にも入れない"
    (let [r (qe/estimate cfg [{:model "(モデル未記録)" :provider "(不明)" :tokens 0 :calls 4 :no-usage 4}])]
      (is (= 4 (:missing-calls (meta r))))
      (is (every? #(empty? (:unestimated (val %))) r))
      (is (every? #(zero? (:high (val %))) r)))))

(deftest measure-rules
  (testing "仕様 2-5"
    (is (= {:status "ok" :increase 9.0} (qe/measure {:u0 67.0 :u1 76.0 :r0 1.0e9 :r1 1.0e9})))
    (is (= "reset" (:status (qe/measure {:u0 67.0 :u1 76.0 :r0 1.0e9 :r1 (+ 1.0e9 3600)}))) "リセット時刻が 1 時間以上違う")
    (is (= "ok" (:status (qe/measure {:u0 67.0 :u1 76.0 :r0 1.0e9 :r1 (+ 1.0e9 3599)}))))
    (is (= "reset" (:status (qe/measure {:u0 43.0 :u1 2.0 :r0 1.0e9 :r1 1.0e9}))) "使用率が下がった")
    (is (= "missing" (:status (qe/measure {:u0 nil :u1 76.0 :r0 1.0e9 :r1 1.0e9}))))
    (is (= "missing" (:status (qe/measure {:u0 67.0 :u1 76.0 :r0 nil :r1 1.0e9}))))))

(def jc (:judge cfg))
(deftest judge-examples
  (testing "仕様 3 章の表"
    (is (= {:status "under" :cause "unestimated_model"} (qe/judge jc {:low 0.3 :high 0.4 :unestimated {"gpt-6.3-astra" 63000000}} {:status "ok" :increase 9.0})))
    (is (= {:status "ok"} (qe/judge jc {:low 8.0 :high 10.1 :unestimated {}} {:status "ok" :increase 9.0})))
    (is (= {:status "ok"} (qe/judge jc {:low 16.7 :high 19.7 :unestimated {}} {:status "ok" :increase 23.0})))
    (is (= {:status "over"} (qe/judge jc {:low 5.0 :high 6.0 :unestimated {}} {:status "ok" :increase 0.0})))
    (is (= {:status "reset"} (qe/judge jc {:low 5.0 :high 6.0 :unestimated {}} {:status "reset"})))
    (is (= {:status "missing"} (qe/judge jc {:low 5.0 :high 6.0 :unestimated {}} {:status "missing"})))
    (is (= {:status "under" :cause "unexplained"} (qe/judge jc {:low 0.5 :high 1.0 :unestimated {}} {:status "ok" :increase 4.0})))
    (is (= {:status "ok"} (qe/judge jc {:low 0.0 :high 0.1 :unestimated {}} {:status "ok" :increase 2.0}))))
  (testing "境界: 差がちょうど 3 pt・比がちょうど 1.5 倍は under"
    (is (= "under" (:status (qe/judge jc {:low 5.0 :high 6.0 :unestimated {}} {:status "ok" :increase 9.0}))))
    (is (= "ok" (:status (qe/judge jc {:low 5.0 :high 6.1 :unestimated {}} {:status "ok" :increase 9.0})))))
  (testing "over の境界: 推定下限 - 実測 >= 3 かつ 推定下限 >= 1.5 × (実測 + 1)"
    (is (= "over" (:status (qe/judge jc {:low 4.5 :high 5.0 :unestimated {}} {:status "ok" :increase 1.0})) ) "4.5-1=3.5, 4.5>=3.0")
    (is (= "ok" (:status (qe/judge jc {:low 7.4 :high 8.0 :unestimated {}} {:status "ok" :increase 4.0}))) "7.4 < 1.5×5=7.5")))

(deftest exposition-format
  (let [result (qe/evaluate cfg (conj rows-1219 {:model "gpt-9-nova" :provider "codex" :tokens 5000000 :calls 3 :no-usage 0})
                            {["codex" "primary"] {:u0 67.0 :u1 76.0 :r0 1.0e9 :r1 1.0e9}})
        text (qe/exposition {:windows result :coverage [{:model "gpt-9-nova" :provider "codex" :tokens 5000000}] :span 21600 :lag 3600 :end 1797652800 :now 1797656400})]
    (testing "窓の状態は 1 つだけ 1 で、label は使用率の系列と同じ provider/name"
      (is (str/includes? text "ai_quota_estimate_status{provider=\"codex\",name=\"primary\",status=\"ok\"} 1"))
      (is (= 1 (count (re-seq #"ai_quota_estimate_status\{provider=\"codex\",name=\"primary\",status=\"[a-z]+\"\} 1" text)))))
    (testing "実測が無い週枠（claude の値を渡していない）は missing で、推定の増分を 0 と書かない"
      (is (str/includes? text "ai_quota_estimate_status{provider=\"claude\",name=\"shared_7d\",status=\"missing\"} 1"))
      (is (not (str/includes? text "ai_quota_measured_increase_percent{provider=\"claude\""))))
    (testing "未推定のトークンをモデルごとに出す"
      (is (str/includes? text "ai_quota_unestimated_tokens{provider=\"codex\",name=\"primary\",model=\"gpt-9-nova\"} 5000000"))
      (is (str/includes? text "ai_quota_model_tokens_24h{provider=\"codex\",model=\"gpt-9-nova\",state=\"unestimated\"} 5000000")))
    (is (str/includes? text "ai_quota_estimate_source_up 1"))
    (is (str/includes? text "ai_quota_estimate_generated_timestamp_seconds 1797656400")))
  (testing "読み取りに失敗したときは状態を出さず source_up=0（異常なしと取り違えない）"
    (let [text (qe/failure-exposition 1797656400)]
      (is (str/includes? text "ai_quota_estimate_source_up 0"))
      (is (not (str/includes? text "ai_quota_estimate_status"))))))

(deftest label-safety
  (testing "model の label 値は英数字と . _ - だけ。それ以外・多すぎる分は other にまとめる"
    (is (= "other" (qe/safe-model "bad\"name")))
    (is (= "gpt-6.3-astra" (qe/safe-model "gpt-6.3-astra")))
    (let [many (for [i (range 15)] {:model (str "gpt-x-" i) :provider "codex" :tokens (* (inc i) 1000) :calls 1 :no-usage 0})
          text (qe/exposition {:windows (qe/evaluate cfg many {}) :coverage many :span 21600 :lag 3600 :end 0 :now 0})]
      (is (<= (count (re-seq #"ai_quota_unestimated_tokens\{" text)) 11))
      (is (str/includes? text "model=\"other\"")))))


(deftest registered-models-2026-12-19
  (testing "仕様 5-1 の例: Sol/Terra 群として回帰に入れた gpt-6.2-sol は推定あり。係数未確定の Luna・Sonnet は未推定"
    (is (= :estimated (qe/classify (w "codex") "gpt-6.2-sol" "codex")))
    (is (= (get-in (w "codex") [:coef "gpt-6.1-sol"]) (get-in (w "codex") [:coef "gpt-6.2-sol"])))
    (is (= :unestimated (qe/classify (w "codex") "gpt-5.6-luna" "codex")))
    (is (= :unestimated (qe/classify (w "shared") "claude-sonnet-5-5" "claude")))))

(deftest available-models-scan
  (testing "仕様 5-1: 引用符つきのモデル名だけを拾い、コメント中の戻し先は数えない"
    (let [texts [";; codex-astra routes to gpt-6.3-astra (rollback target gpt-6-astra)\n{\"codex\" \"gpt-6.1-terra\" \"codex-astra\" \"gpt-6.3-astra\"}\n{\"claude-opus\" \"claude-opus-5-5\"}"
                 "CODING_SOL_MODEL = 'gpt-6.2-sol'\nDEFAULT = 'gpt-9-nova'"]]
      (is (= #{{:model "gpt-6.1-terra" :provider "codex"} {:model "gpt-6.3-astra" :provider "codex"}
               {:model "claude-opus-5-5" :provider "claude"} {:model "gpt-6.2-sol" :provider "codex"}
               {:model "gpt-9-nova" :provider "codex"}}
             (set (qe/scan-available-models texts))))))
  (testing "未登録モデル（gpt-9-nova、記録なし）を混ぜた照合: 係数の有無と記録の有無を別に出す"
    (let [available [{:model "gpt-6.3-astra" :provider "codex"} {:model "gpt-9-nova" :provider "codex"}
                     {:model "claude-sonnet-5-5" :provider "claude"} {:model "claude-opus-5-5" :provider "claude"}]
          coverage [{:model "gpt-6.3-astra" :provider "codex" :tokens 1000} {:model "claude-sonnet-5-5" :provider "claude" :tokens 5}]
          text (qe/exposition {:windows (qe/evaluate cfg [] {}) :coverage coverage :available available :span 21600 :lag 3600 :end 0 :now 0})]
      (is (str/includes? text "ai_quota_available_model{provider=\"codex\",model=\"gpt-6.3-astra\",coefficient=\"estimated\",recorded=\"yes\"} 1"))
      (is (str/includes? text "ai_quota_available_model{provider=\"codex\",model=\"gpt-9-nova\",coefficient=\"unestimated\",recorded=\"no\"} 1"))
      (is (str/includes? text "ai_quota_available_model{provider=\"claude\",model=\"claude-sonnet-5-5\",coefficient=\"unestimated\",recorded=\"yes\"} 1") "共有週枠で係数なし")
      (is (str/includes? text "ai_quota_available_model{provider=\"claude\",model=\"claude-opus-5-5\",coefficient=\"estimated\",recorded=\"no\"} 1"))
      (is (str/includes? text "ai_quota_available_models 4"))))
  (testing "一覧を読めないときは件数 0（不明）で、モデルの行は出さない"
    (let [text (qe/exposition {:windows (qe/evaluate cfg [] {}) :coverage [] :available [] :span 21600 :lag 3600 :end 0 :now 0})]
      (is (str/includes? text "ai_quota_available_models 0"))
      (is (not (re-find #"ai_quota_available_model\{" text))))))

(deftest unestimated-only-window
  (testing "仕様 2-3 追補: 窓に係数のある対象モデルが無く未推定だけ → 推定の下限・上限を出さない（0 % と書かない）。判定は推定 0 で under / unestimated_model"
    (let [rows [{:model "gpt-9-nova" :provider "codex" :tokens 20000000 :calls 5 :no-usage 0}
                {:model "claude-opus-5-5" :provider "claude" :tokens 1000000 :calls 1 :no-usage 0}]
          result (qe/evaluate cfg rows {["codex" "primary"] {:u0 60.0 :u1 66.0 :r0 1.0e9 :r1 1.0e9}})
          text (qe/exposition {:windows result :coverage rows :available [] :span 21600 :lag 3600 :end 0 :now 0})]
      (is (not (str/includes? text "ai_quota_estimate_percent{provider=\"codex\",name=\"primary\"")))
      (is (str/includes? text "ai_quota_estimate_percent{provider=\"claude\",name=\"shared_7d\",bound=\"low\"}") "Claude 共有週枠は推定あり")
      (is (str/includes? text "ai_quota_unestimated_tokens{provider=\"codex\",name=\"primary\",model=\"gpt-9-nova\"} 20000000"))
      (is (str/includes? text "ai_quota_estimate_status{provider=\"codex\",name=\"primary\",status=\"under\"} 1"))
      (is (str/includes? text "ai_quota_estimate_under_cause{provider=\"codex\",name=\"primary\",cause=\"unestimated_model\"} 1"))))
  (testing "対象のモデルの記録が何も無い窓は推定 0（該当なし、正しい値）"
    (let [text (qe/exposition {:windows (qe/evaluate cfg [{:model "claude-opus-5-5" :provider "claude" :tokens 1000000 :calls 1 :no-usage 0}] {}) :coverage [] :available [] :span 21600 :lag 3600 :end 0 :now 0})]
      (is (str/includes? text "ai_quota_estimate_percent{provider=\"codex\",name=\"primary\",bound=\"high\"} 0.0000")))))

(deftest missing-before-unestimated
  (testing "仕様 2-3 追補: モデル名なしで提供元 codex・モデル名ありで提供元不明は欠測。未推定に入れない"
    (let [r (qe/estimate cfg [{:model "" :provider "codex" :tokens 3000000 :calls 2 :no-usage 0}
                              {:model "gpt-9-nova" :provider "(不明)" :tokens 1000000 :calls 1 :no-usage 0}])]
      (is (= 3 (:missing-calls (meta r))))
      (is (every? #(empty? (:unestimated (val %))) r)))))

;; BOXP-1319: 全モデルの棚卸し（仕様 5-2 の表）。期待値は仕様の表から書いた。
(deftest inventory-2026-12-19
  (testing "仕様 5-2: Fable は直近 2 週の回帰で更新、Opus・Codex は据え置き"
    (is (= [0.16 0.19] (get-in (w "shared") [:coef "claude-fable-5-2"])))
    (is (= [0.16 0.19] (get-in (w "shared") [:coef "claude-fable-5-1"])) "同じ群は同じ係数")
    (is (= [0.28 0.33] (get-in (w "fable") [:coef "claude-fable-5-2"])))
    (is (= [0.28 0.33] (get-in (w "fable") [:coef "claude-fable-5-1"])))
    (is (= [0.020 0.023] (get-in (w "shared") [:coef "claude-opus-5-5"])))
    (is (= [0.0 0.003] (get-in (w "fable") [:coef "claude-opus-5-5"])))
    (is (= [0.115 0.135] (get-in (w "codex") [:coef "gpt-6.3-astra"])))
    (is (= [0.15 0.31] (get-in (w "codex") [:coef "gpt-6.2-sol"]))))
  (testing "仕様 5-2: 寄与が誤差未満のモデルは係数を入れず未推定のまま（対象外の 0 にしない）"
    (is (= :unestimated (qe/classify (w "shared") "claude-haiku-5-5" "claude")))
    (is (= :unestimated (qe/classify (w "shared") "claude-sonnet-5-5" "claude")))
    (is (= :unestimated (qe/classify (w "codex") "gpt-5.6-luna" "codex")))
    (is (= :unestimated (qe/classify (w "codex") "gpt-6.[REDACTED:pinned]-sol" "codex")) "伏せ字で名前が欠けた記録も 0 にしない"))
  (testing "仕様 5-2: 共有週枠の Fable 100 万トークンは 0.16〜0.19 %"
    (let [e (get (qe/estimate cfg [{:model "claude-fable-5-2" :provider "claude" :tokens 1000000 :calls 1 :no-usage 0}]) "shared")]
      (is (approx= (:low e) 0.16))
      (is (approx= (:high e) 0.19)))))

(deftest held-model-never-becomes-other
  (let [usage (into {"claude-sonnet-5-5" 1000000}
                    (for [i (range 10)] [(str "claude-new-" i) 2000000]))]
    (is (= usage (qe/coverage-models "claude" "unestimated" usage)))))

(deftest reevaluation-rules
  (doseq [[active obs expected] [[false :met [true true]] [true :met [true false]]
                                  [true :unknown [true false]] [false :unknown [false false]]
                                  [true :below [false false]] [false :below [false false]]]]
    (is (= expected (qe/reevaluation-step active obs))))
  (let [sonnet ["claude" "claude-sonnet-5-5"] luna ["codex" "gpt-5.6-luna"]]
    (is (= :below (qe/reevaluation-observation cfg sonnet {:tokens 100000000 :days 1 :missing 0})))
    (is (= :met (qe/reevaluation-observation cfg sonnet {:tokens 100000000 :days 2 :missing 0})))
    (is (= :below (qe/reevaluation-observation cfg luna {:tokens 19999999 :days 1 :missing 0})))
    (is (= :met (qe/reevaluation-observation cfg luna {:tokens 20000000 :days 1 :missing 0})))
    (is (= :unknown (qe/reevaluation-observation cfg luna {:tokens 0 :days 0 :missing 1})))
    (is (= :below (qe/reevaluation-observation cfg luna {:tokens 0 :days 0 :missing 0})))
    (is (= :below (qe/reevaluation-observation (assoc-in cfg [:windows 2 :coef "gpt-5.6-luna"] [1 1]) luna {:tokens 20000000 :days 1 :missing 0})))))

(deftest reevaluation-output-and-state
  (let [key1 ["codex" "gpt-5.6-luna"]
        rows {key1 {:tokens 20000000 :days 1 :missing 0}}
        first-run (qe/reevaluation-result cfg {} rows true 1234)
        text (qe/reevaluation-exposition first-run)
        next-run (qe/reevaluation-result cfg (qe/read-reevaluation-state text) rows true 2345)
        down (qe/reevaluation-result cfg (qe/read-reevaluation-state text) nil false 3456)]
    (is (str/includes? text "ai_quota_model_tokens_7d{provider=\"codex\",model=\"gpt-5.6-luna\"} 20000000"))
    (is (str/includes? text "ai_quota_model_reevaluation_timestamp_seconds{provider=\"codex\",model=\"gpt-5.6-luna\"} 1234"))
    (is (= 3 (count (re-seq #"(?m)^ai_quota_model_tokens_7d\{" text))))
    (is (str/includes? (qe/reevaluation-exposition next-run) "model=\"gpt-5.6-luna\"} 0"))
    (is (true? (get-in down [:state key1])))
    (is (str/includes? (qe/reevaluation-exposition down) "ai_quota_reevaluation_source_up 0"))))

(deftest weekly-query-and-recovery
  (let [sql (qe/weekly-sql 0 604800)]
    (is (str/includes? sql "GROUP BY trace_id, observation_id"))
    (is (str/includes? sql "start_time >= toDateTime64('1970-01-01 00:00:00'"))
    (is (str/includes? sql "start_time < toDateTime64('1970-01-08 00:00:00'"))
    (is (str/includes? sql "uniqExactIf(toDate(call_time, 'UTC'), total_tokens > 0)")))
  (let [k ["claude" "claude-haiku-5-5"] rows {k {:tokens 100000000 :days 2 :missing 0}}
        initial (qe/reevaluation-result cfg {} rows true 100)
        active (:state initial)
        outage (qe/reevaluation-result cfg active nil false 200)
        unknown (qe/reevaluation-result cfg (:state outage) {k {:tokens 0 :days 0 :missing 1}} true 300)
        still (qe/reevaluation-result cfg (:state unknown) rows true 400)
        cleared (qe/reevaluation-result cfg (:state still) {} true 500)
        again (qe/reevaluation-result cfg (:state cleared) rows true 600)]
    (is (= 100 (get-in initial [:entries k :timestamp])))
    (is (= 0 (get-in still [:entries k :timestamp])))
    (is (true? (get-in unknown [:state k])))
    (is (false? (get-in cleared [:state k])))
    (is (= 600 (get-in again [:entries k :timestamp])))))

;; Lean の全6遷移から両初期状態の深さ6までを再生する。
(deftest replay-reevaluation
  (let [table (map edn/read-string (str/split-lines (slurp "tests/quota-estimate/steps.edn")))]
    (is (= 6 (count table)))
    (letfn [(walk [a depth]
              (when (pos? depth)
                (doseq [[before obs after send] table :when (= a before)]
                  (let [actual (qe/reevaluation-step a obs)]
                    (is (= [after send] actual))
                    (walk (first actual) (dec depth))))))]
      (doseq [a [false true]] (walk a 6)))))

(deftest incomplete-data
  (let [k ["claude" "claude-sonnet-5-5"]]
    (doseq [result [(qe/reevaluation-result cfg {k true} nil false 1)
                    (qe/reevaluation-result cfg {k true} {k {:missing 1}} true 1)]]
      (is (not (str/includes? (qe/reevaluation-exposition result)
                              "ai_quota_model_tokens_7d{provider=\"claude\",model=\"claude-sonnet-5-5\"} 0")))))
  (is (not (str/includes? (qe/weekly-sql 0 604800) "any(start_time) AS start_time"))))

(deftest reevaluation-route
  (let [secret (yaml/parse-string (slurp "argoproj/prometheus-operator/external-secret-alertmanager.yaml"))
        am (yaml/parse-string (get-in secret [:spec :target :template :data :alertmanager.yaml]))
        routes (get-in am [:route :routes])
        find-route (fn [matcher] (first (filter #(= matcher (first (:matchers %))) routes)))
        event (find-route "alertname = \"AiOpsQuotaModelReevaluation\"")
        general (find-route "notify_hermes = \"true\"")]
    (is (= "HermesNoResolved" (:receiver event)))
    (is (not (:continue event)))
    (is (= ["alertname" "provider" "model" "reached_at"] (:group_by event)))
    (is (< (.indexOf routes event) (.indexOf routes general)))
    (is (= "6h" (:repeat_interval general)))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (zero? (+ fail error)) 0 1)))
