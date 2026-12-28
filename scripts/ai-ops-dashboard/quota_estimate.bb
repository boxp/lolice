#!/usr/bin/env bb
;; BOXP-1314: 週枠消費の推定と実測の照合を ai-ops/quota-estimate.prom へ書き出す（codex-cron の command job が 10 分ごとに動かす）。
;; 仕様: Obsidian Projects/model-usage-attribution/quota-estimate-spec.md
;; - 読むのは Grafana 経由の Langfuse 集計（ai_ops_usage_v1、本文の列は読まない）と Prometheus の使用率だけ。書くのは数値と列挙の label だけ。
;; - 正本は scripts/ai-ops-dashboard/。argoproj/codex-workspace/quota-estimate/ の写しと一致することを CI が確かめる。
;;
;; 使い方:
;;   bb quota_estimate.bb collect                      # 今の窓を計算して書き出す
;;   bb quota_estimate.bb evaluate --end 2026-12-19T02:00:00Z [--span-hours 2] [--coefficients old.edn]
;;                                                     # 過去の窓を計算して表示だけする（遡及の確認用、書き出さない）
;;   bb quota_estimate.bb check [--coefficients FILE] [--catalog model-catalog.edn[:FILE...]]
;;                                                     # 係数表の整合と、catalog の全モデルに実測係数か再評価予約があることを確かめる（CI 用、接続しない）
(ns quota-estimate
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

;; ---- 係数表の展開（仕様 5-3、純粋な関数） ----

(defn resolve-cfg
  "暫定値（基準の実測係数 × 公式の比）と別名を週枠の :coef へ展開し、暫定のモデル名を :provisional-models に持つ。元の表は変えない。"
  [cfg]
  (let [aliases (:aliases cfg)]
    (update cfg :windows
            (partial mapv
                     (fn [w]
                       (let [measured (:coef w)
                             prov (into {} (for [[m {:keys [base ratio]}] (:provisional cfg)
                                                 :let [c (get measured base)] :when (and c (not (contains? measured m)))]
                                             [m (mapv #(* (bigdec (str %1)) (bigdec (str %2))) c ratio)]))
                             coef (merge measured prov)
                             alias-of (fn [ks] (for [[a m] aliases :when (contains? ks m)] a))]
                         (assoc w
                                :coef (into coef (for [[a m] aliases :when (contains? coef m)] [a (coef m)]))
                                :provisional-models (into (set (keys prov)) (alias-of (set (keys prov)))))))))))

(defn- epoch [s] (.getEpochSecond (java.time.Instant/parse s)))
(defn promotion-at
  "提供元と時刻（epoch 秒）に当たる期間限定の倍率の key。始端を含み終端を除く。無ければ nil。"
  [cfg provider t]
  (:key (first (filter #(and (= provider (:provider %)) (<= (epoch (:from %)) t) (< t (epoch (:to %)))) (:promotions cfg)))))
(defn promotion-factors
  "[下限の倍率 上限の倍率]。適用が未確認なら下限だけに掛け、幅で示す。"
  [{:keys [factor applies]}]
  (case applies :confirmed [factor factor] :unverified [factor 1] :not-applied [1 1]))
(defn- factors-of [cfg w promo-key]
  (if-let [p (first (filter #(and (= promo-key (:key %)) (= (:provider w) (:provider %))) (:promotions cfg)))]
    (promotion-factors p) [1 1]))

;; ---- 分類と推定（純粋な関数） ----

(defn classify
  "仕様 2-1/2-2。window に対する model の扱い: :estimated（実測由来）/ :provisional（暫定）/ :unestimated / :na / :missing"
  [window model provider]
  (cond
    (or (str/blank? model) (= model "(モデル未記録)") (not (#{"claude" "codex" "gemini" "その他"} provider))) :missing
    (contains? (:provisional-models window) model) :provisional
    (contains? (:coef window) model) :estimated
    (and (= provider (:provider window))
         (or (nil? (:model-pattern window)) (re-find (re-pattern (:model-pattern window)) model))) :unestimated
    :else :na))

(defn estimate
  "rows: [{:model :provider :tokens :calls :no-usage :promotion}]（:promotion は期間限定の倍率の key か nil）。
  cfg は resolve-cfg 済み。週枠の key ごとに {:low :mid :high :unestimated {model tokens} :provisional {model tokens}}。
  欠測の呼び出し数（モデル名なし・トークン数なし）は返り値の meta の :missing-calls。"
  [cfg rows]
  (let [missing (reduce + 0 (for [r rows] (if (= :missing (classify (first (:windows cfg)) (:model r) (:provider r))) (:calls r 0) (:no-usage r 0))))]
    (with-meta
      (into {} (for [w (:windows cfg)]
                 [(:key w)
                  (reduce (fn [acc {:keys [model provider tokens promotion]}]
                            (let [mtok (/ (double (or tokens 0)) 1e6) state (classify w model provider)]
                              (case state
                                (:estimated :provisional)
                                (let [[l h] (get-in w [:coef model]) [fl fh] (factors-of cfg w promotion)
                                      low (* mtok l fl) high (* mtok h fh)]
                                  (cond-> (-> acc (update :low + low) (update :high + high) (update :mid + (/ (+ low high) 2)) (update :estimated-rows inc))
                                    (and (= state :provisional) (pos? mtok)) (update-in [:provisional model] (fnil + 0) tokens)))
                                :unestimated (if (pos? (or tokens 0)) (update-in acc [:unestimated model] (fnil + 0) tokens) acc)
                                acc)))
                          {:low 0.0 :mid 0.0 :high 0.0 :unestimated {} :provisional {} :estimated-rows 0} rows)]))
      {:missing-calls missing})))

(defn measure
  "仕様 2-5。{:u0 :u1 使用率, :r0 :r1 リセット時刻} → {:status ok :increase d} / reset / missing"
  [{:keys [u0 u1 r0 r1]}]
  (cond
    (some nil? [u0 u1 r0 r1]) {:status "missing"}
    (or (>= (abs (- (double r1) (double r0))) 3600) (< u1 u0)) {:status "reset"}
    :else {:status "ok" :increase (- (double u1) (double u0))}))

(defn judge
  "仕様 2-6。"
  [{:keys [min-gap ratio]} {:keys [low high unestimated provisional]} {:keys [status increase]}]
  (if (not= status "ok")
    {:status status}
    (cond
      (and (>= (- increase high) min-gap) (>= increase (* ratio high)))
      {:status "under" :cause (cond (seq unestimated) "unestimated_model" (seq provisional) "provisional_model" :else "unexplained")}
      (and (>= (- low increase) min-gap) (>= low (* ratio (+ increase 1))))
      {:status "over"}
      :else {:status "ok"})))

(defn evaluate
  "週枠ごとの推定・実測・判定。samples: {[provider name] {:u0 :u1 :r0 :r1}}"
  [cfg rows samples]
  (let [est (estimate cfg rows)]
    (vec (for [w (:windows cfg)
               :let [e (get est (:key w)) pk [(get-in w [:prom :provider]) (get-in w [:prom :name])]
                     m (measure (get samples pk {}))]]
           {:window w :estimate e :measured m :judgement (judge (:judge cfg) e m) :missing-calls (:missing-calls (meta est))}))))

;; ---- 書き出し ----

(def max-models 10)
(defn safe-model [m] (if (and (string? m) (re-matches #"[A-Za-z0-9._-]{1,64}" m)) m "other"))
(defn- lbl [& kvs] (str "{" (str/join "," (for [[k v] (partition 2 kvs)] (str (name k) "=\"" v "\""))) "}"))
(defn- top-models
  "多い順に max-models 件まで。残りと label に使えない名前は other にまとめる。"
  [m]
  (let [sorted (sort-by (comp - val) m)
        [keep rest] (split-at max-models sorted)
        merged (reduce (fn [acc [k v]] (update acc (safe-model k) (fnil + 0) v)) {} keep)]
    (cond-> merged (seq rest) (update "other" (fnil + 0) (reduce + (map val rest))))))
(defn estimate-unknown?
  "仕様 2-3 追補: 窓に係数のある対象モデルの記録が無く、未推定のモデルだけがある → 推定は出さない（0 % と書かない）。"
  [{:keys [estimated-rows unestimated]}]
  (and (zero? (or estimated-rows 0)) (boolean (seq unestimated))))
(defn- n [x] (if (integer? x) (str x) (format "%.4f" (double x))))

(defn coverage-state
  "直近 24 時間の model ごとの状態: どれかの週枠で未推定なら unestimated、暫定なら provisional。"
  [cfg {:keys [model provider]}]
  (let [cs (set (map #(classify % model provider) (:windows cfg)))]
    (cond (cs :missing) "missing" (cs :unestimated) "unestimated" (cs :provisional) "provisional" (cs :estimated) "estimated" :else "untracked")))

;; ---- 利用可能なモデルとの照合（仕様 5-1） ----

(def model-literal #"[\"'](gpt-\d[A-Za-z0-9.-]*|claude-(?:opus|sonnet|haiku|fable)-\d[0-9-]*)[\"']")
(defn scan-available-models
  "runner・委譲の定義の本文から、引用符つきのモデル名を {:model :provider} の一覧で返す（コメント中の名前は引用符が無いので数えない）。"
  [texts]
  (->> texts (mapcat #(re-seq model-literal %)) (map second) distinct sort
       (mapv (fn [m] {:model m :provider (if (str/starts-with? m "gpt-") "codex" "claude")}))))

(def default-available-sources
  "利用可能なモデルを読む場所。QUOTA_AVAILABLE_MODEL_SOURCES（: 区切り、ファイル名に glob 可）で差し替えられる。"
  (str/join ":" ["/opt/codex-workspace/task-board/runner/0*.bb" "/opt/codex-workspace/task-board/delegate.py"
                   "/opt/codex-workspace/model-catalog.edn" "/opt/codex-workspace/novel-model-catalog.edn"]))
(defn- source-text
  "model-catalog は role の現行 :model だけを読む（:previous と :history は今使うモデルではない）。"
  [f]
  (if (str/ends-with? (str f) ".edn")
    (let [ms (keep :model (vals (:roles (edn/read-string (slurp (str f))))))]
      (when (empty? ms) (throw (ex-info "catalog に role が無い" {})))
      (str/join " " (map pr-str ms)))
    (slurp (str f))))
(defn read-available-models
  "{:models 一覧 :unread 読めなかった場所の数}。1 つも読めなければ :models は空（件数 0 = 不明として出す）。"
  [spec]
  (let [texts (for [p (str/split spec #":") :when (seq p)]
                (try (let [fs (filter fs/regular-file? (if (re-find #"[*?]" p) (fs/glob (str (fs/parent p)) (str (fs/file-name p))) [(fs/path p)]))]
                       (when (seq fs) (str/join "\n" (mapv source-text fs))))
                     (catch Exception _ nil)))]
    {:models (scan-available-models (remove nil? texts)) :unread (count (filter nil? texts))}))

(defn coefficient-state
  "利用可能なモデルの係数の対応: どれかの週枠で未推定 → unestimated、推定あり → estimated、どの週枠の対象でもない → untracked。"
  [cfg {:keys [model provider]}]
  (let [cs (set (map #(classify % model provider) (:windows cfg)))]
    (cond (cs :unestimated) "unestimated" (cs :provisional) "provisional" (cs :estimated) "estimated" :else "untracked")))

(defn reserved-keys [cfg] (set (map (juxt :provider :model) (:reevaluate cfg))))
(defn reservation-state
  "仕様 5-3: 実測係数が無い（未推定・暫定）モデルは再評価の予約が要る。"
  [cfg {:keys [model provider] :as a}]
  (cond (contains? (reserved-keys cfg) [provider model]) "reserved"
        (#{"unestimated" "provisional"} (coefficient-state cfg a)) "missing"
        :else "not_needed"))

(defn- family [m] (some->> m (re-find #"^(claude-[a-z]+|gpt)-") second))
(defn table-errors
  "係数表（展開前）の整合。問題の説明の一覧、無ければ []。"
  [cfg]
  (let [measured (set (mapcat (comp keys :coef) (:windows cfg)))
        reserved (reserved-keys cfg)
        blank-keys (fn [m ks] (seq (filter #(let [v (get m %)] (or (nil? v) (and (string? v) (str/blank? v)))) ks)))
        promos (:promotions cfg)
        span (fn [p] [(epoch (:from p)) (epoch (:to p))])
        overlap? (fn [[a b] [c d]] (and (< a d) (< c b)))]
    (vec
     (concat
      (for [w (:windows cfg) [m [l h]] (:coef w) :when (not (and (number? l) (number? h) (<= 0 l h)))] (str m ": 係数の下限・上限が不正（" (:key w) "）"))
      (mapcat (fn [[m {:keys [base ratio] :as p}]]
                (concat
                 (when (contains? measured m) [(str m ": 実測の係数と暫定値の両方がある。実測が入ったら :provisional を消す")])
                 (when-not (contains? measured base) [(str m ": 暫定値の基準 " base " に実測の係数が無い")])
                 (when-not (and (family m) (= (family m) (family base))) [(str m ": 暫定値の基準 " base " が別 family")])
                 (when-not (and (= 2 (count ratio)) (every? number? ratio) (< 0 (first ratio)) (<= (first ratio) (second ratio))) [(str m ": :ratio が不正")])
                 (when-let [ks (blank-keys p [:since :source :reason])] [(str m ": 暫定値に " (vec ks) " が無い")])
                 (when-not (some #(= m (second %)) reserved) [(str m ": 暫定値に再評価の予約が無い")])))
              (:provisional cfg))
      (mapcat (fn [{:keys [factor applies] :as p}]
                (concat
                 (when-let [ks (blank-keys p [:key :provider :from :to :source])] [(str "倍率 " (:key p) ": " (vec ks) " が無い")])
                 (when-not (apply < (span p)) [(str "倍率 " (:key p) ": 期間の終わりが始まりより後でない")])
                 (when-not (and (number? factor) (< 0 factor 1)) [(str "倍率 " (:key p) ": :factor は 0 より大きく 1 より小さい")])
                 (when-not (#{:confirmed :unverified :not-applied} applies) [(str "倍率 " (:key p) ": :applies が不正")])))
              promos)
      (for [[i a] (map-indexed vector promos) b (drop (inc i) promos)
            :when (and (= (:provider a) (:provider b)) (overlap? (span a) (span b)))] (str "倍率 " (:key a) " と " (:key b) " の期間が重なる（二重補正）"))
      (for [w (:windows cfg) p promos
            :when (and (= (:provider w) (:provider p)) (not= :not-applied (:applies p)) (:period w)
                       (overlap? (mapv epoch (:period w)) (span p)) (not (some #{(:key p)} (:promotions-removed w))))]
        (str (:key w) ": 係数を求めた期間が倍率 " (:key p) " と重なる。倍率を除いて求め :promotions-removed に書く（二重補正）"))
      ;; 仕様 5-5: 週枠の他のモデルと違う期間で決めた係数の根拠
      (mapcat (fn [[w m b]]
                (concat
                 (when-not (contains? (:coef w) m) [(str (:key w) "/" m ": 根拠（:coef-basis）があるのに実測の係数が無い")])
                 (when-let [ks (blank-keys b [:period :estimated-at :r2 :source])] [(str (:key w) "/" m ": 係数の根拠に " (vec ks) " が無い")])
                 (for [p promos
                       :when (and (= (:provider w) (:provider p)) (not= :not-applied (:applies p)) (:period b)
                                  (overlap? (mapv epoch (:period b)) (span p)) (not (some #{(:key p)} (:promotions-removed b))))]
                   (str (:key w) "/" m ": 係数を求めた期間が倍率 " (:key p) " と重なる。倍率を除いて求め :promotions-removed に書く（二重補正）"))))
              (for [w (:windows cfg) [m b] (:coef-basis w)] [w m b]))
      (mapcat (fn [{:keys [model tokens-7d days] :as e}]
                (concat
                 (when-let [ks (blank-keys e [:provider :model :reason :owner :ticket])] [(str "再評価 " model ": " (vec ks) " が無い")])
                 (when-not (and (pos-int? tokens-7d) (pos-int? days)) [(str "再評価 " model ": 条件（:tokens-7d・:days）が不正")])
                 (when (contains? measured model) [(str "再評価 " model ": 実測の係数があるのに予約が残っている")])))
              (:reevaluate cfg))
      (for [[k n] (frequencies (map (juxt :provider :model) (:reevaluate cfg))) :when (> n 1)] (str "再評価 " k ": 重複"))
      (for [[a m] (:aliases cfg)
            :when (or (contains? measured a) (not (or (contains? measured m) (contains? (:provisional cfg) m) (some #(= m (second %)) reserved))))]
        (str "別名 " a " → " m ": 正式名が表に無いか、別名自体に係数がある"))))))

(defn catalog-errors [cfg models]
  (let [c (resolve-cfg cfg)]
    (vec (for [{:keys [model provider] :as a} models :when (= "missing" (reservation-state c a))]
           (str provider "/" model ": 実測の係数も再評価の予約も無い。quota-coefficients.edn に足す（仕様 5-3 の標準手順）")))))

;; 状態は Prometheus のコメントとして同じ atomic write に含める。
;; 対象のモデルと条件は係数表の :reevaluate（仕様 5-2・5-3）。
(defn coverage-models [cfg provider state usage]
  ;; 保留を other に混ぜると未調査扱いで通知される。保留分は上位枠の外に出す。
  (if (= state "unestimated")
    (let [held (for [[p m] (reserved-keys cfg) :when (= p provider)] m)]
      (merge (select-keys usage held) (top-models (apply dissoc usage held))))
    (top-models usage)))

(defn reevaluation-step [active? observation]
  (case observation
    :met [true (not active?)]
    :below [false false]
    :unknown [(boolean active?) false]
    (throw (ex-info "invalid reevaluation observation" {:observation observation}))))

(defn reevaluation-observation [cfg [provider model] {:keys [tokens days missing]}]
  (let [entry (first (filter #(= [provider model] [(:provider %) (:model %)]) (:reevaluate cfg)))]
    (cond
      (or (nil? entry) (not (#{"unestimated" "provisional"} (coefficient-state cfg {:provider provider :model model})))) :below
      (pos? (or missing 0)) :unknown
      (and (>= (or tokens 0) (:tokens-7d entry)) (>= (or days 0) (:days entry))) :met
      :else :below)))

(defn read-reevaluation-state [text]
  (into {} (for [[_ p m v] (re-seq #"(?m)^# quota_reevaluation_active (claude|codex) ([A-Za-z0-9.-]+) ([01])$" (or text ""))
                 ] [[p m] (= v "1")])))

(defn reevaluation-result [cfg previous rows up? now]
  (let [entries (for [k (map (juxt :provider :model) (:reevaluate cfg))
                      :let [row (get rows k {:tokens 0 :days 0 :missing 0})
                            observation (if up? (reevaluation-observation cfg k row) :unknown)
                            [active notify] (reevaluation-step (boolean (get previous k)) observation)]]
                  [k {:row row :active active :timestamp (if notify now 0)}])]
    {:up? up? :entries (into {} entries) :state (into {} (map (fn [[k v]] [k (:active v)]) entries))}))

(defn reevaluation-exposition [{:keys [up? entries]}]
  (str (apply str (for [[[p m] {:keys [active]}] entries] (str "# quota_reevaluation_active " p " " m " " (if active 1 0) "\n")))
       "# HELP ai_quota_reevaluation_source_up Weekly reevaluation source availability.\n# TYPE ai_quota_reevaluation_source_up gauge\nai_quota_reevaluation_source_up " (if up? 1 0) "\n"
       (apply str
              (for [[metric field help]
                    [["ai_quota_model_tokens_7d" :tokens "Tokens in the rolling 168-hour window."]
                     ["ai_quota_model_active_dates_7d" :days "Distinct UTC dates with positive usage in the window."]
                     ["ai_quota_model_reevaluation_timestamp_seconds" :timestamp "Time of a new threshold crossing, zero otherwise."]]]
                (str "# HELP " metric " " help "\n# TYPE " metric " gauge\n"
                     (apply str
                            (for [[[p m] {:keys [row timestamp]}] entries
                                  :when (and up? (zero? (:missing row)))]
                              (str metric (lbl :provider p :model m) " "
                                   (if (= field :timestamp) timestamp (get row field)) "\n"))))))))

(defn exposition [{:keys [windows coverage available unread span lag end now cfg]}]
  (let [cfg (or cfg {:windows (mapv :window windows)})
        out (StringBuilder.)
        metric (fn [nm help samples]
                 (.append out (str "# HELP " nm " " help "\n# TYPE " nm " gauge\n"))
                 (doseq [[l v] samples] (.append out (str nm l " " v "\n"))))
        pl (fn [w & more] (apply lbl :provider (get-in w [:window :prom :provider]) :name (get-in w [:window :prom :name]) more))]
    (metric "ai_quota_estimate_percent" "Estimated window usage (percent) from Langfuse tokens x coefficients, bound=low|mid|high. Unestimated models are excluded (see ai_quota_unestimated_tokens); absent when the span has only unestimated target models."
            (for [w windows :when (not (estimate-unknown? (:estimate w))) b [:low :mid :high]] [(pl w :bound (name b)) (n (get-in w [:estimate b]))]))
    (metric "ai_quota_measured_increase_percent" "Measured increase of the window usage over the same span. Absent when the span crosses a reset or a sample is missing."
            (for [w windows :when (= "ok" (get-in w [:measured :status]))] [(pl w) (n (get-in w [:measured :increase]))]))
    (metric "ai_quota_estimate_status" "Judgement per window (quota-estimate/v1-draft): ok, under (measured above estimate), over (estimate above measured), reset, missing. Exactly one is 1."
            (for [w windows s ["ok" "under" "over" "reset" "missing"]] [(pl w :status s) (if (= s (get-in w [:judgement :status])) 1 0)]))
    (metric "ai_quota_estimate_under_cause" "Cause of status=under: unestimated_model (some target model has no coefficient), provisional_model (some coefficient is provisional) or unexplained."
            (for [w windows :let [c (get-in w [:judgement :cause])] :when c] [(pl w :cause c) 1]))
    (metric "ai_quota_unestimated_tokens" "Tokens of target models without a coefficient in the span (not counted in the estimate)."
            (for [w windows [m t] (top-models (get-in w [:estimate :unestimated]))] [(pl w :model m) t]))
    (metric "ai_quota_provisional_tokens" "Tokens in the span estimated with a provisional coefficient (official price ratio, not measured); included in the estimate."
            (for [w windows [m t] (top-models (get-in w [:estimate :provisional]))] [(pl w :model m) t]))
    (metric "ai_quota_missing_calls" "LLM calls in the span without a model name or token usage (not estimated)."
            [["" (or (:missing-calls (first windows)) 0)]])
    (metric "ai_quota_model_tokens_24h" "Tokens per model in the last 24h by coefficient coverage: estimated (measured), provisional, unestimated, missing, untracked."
            (let [by-state (group-by #(coverage-state cfg %) coverage)]
              (for [[state rows] (sort-by key by-state)
                    [prov ms] (sort-by key (group-by :provider rows))
                    [m t] (coverage-models cfg prov state (into {} (for [r ms] [(:model r) (:tokens r 0)])))]
                [(lbl :provider (if (re-matches #"[a-z]{1,20}" (str prov)) prov "other") :model m :state state) t])))
    (let [recorded (set (for [r coverage :when (pos? (or (:tokens r) 0))] (:model r)))]
      (metric "ai_quota_available_model" "Models the Task Board runner can use (quoted model names in the runner and delegation definitions): coefficient=estimated|provisional|unestimated|untracked, recorded=yes|no (Langfuse tokens in the last 24h)."
              (for [{:keys [model provider] :as a} (sort-by (juxt :provider :model) available)]
                [(lbl :provider provider :model (safe-model model) :coefficient (coefficient-state cfg a) :recorded (if (recorded model) "yes" "no")) 1]))
      (metric "ai_quota_available_reservation" "Reevaluation reservation per available model: reserved, missing (no measured coefficient and no reservation), not_needed."
              (for [{:keys [model provider] :as a} (sort-by (juxt :provider :model) available)]
                [(lbl :provider provider :model (safe-model model) :reservation (reservation-state cfg a)) 1]))
      (metric "ai_quota_available_sources_unread" "Places of the model list that could not be read; above 0 the list may be incomplete." [["" (or unread 0)]])
      (metric "ai_quota_available_models" "Number of available models found; 0 means the model list could not be read (coverage unknown)." [["" (count available)]]))
    (metric "ai_quota_reevaluation_reserved" "Models with a registered reevaluation (coefficient table :reevaluate)."
            (for [[p m] (sort (reserved-keys cfg))] [(lbl :provider p :model m) 1]))
    (metric "ai_quota_estimate_span_seconds" "Length of the compared span." [["" span]])
    (metric "ai_quota_estimate_span_end_timestamp_seconds" "End of the compared span (collection time minus the lag)." [["" end]])
    (metric "ai_quota_estimate_lag_seconds" "How far the span ends before the collection time (Task Board records reach Langfuse after the run)." [["" lag]])
    (metric "ai_quota_estimate_source_up" "1 when Langfuse and Prometheus were read; 0 means the statuses above are unknown." [["" 1]])
    (metric "ai_quota_estimate_generated_timestamp_seconds" "When this file was written." [["" now]])
    (str out)))

(defn failure-exposition [now]
  (str "# HELP ai_quota_estimate_source_up 1 when Langfuse and Prometheus were read; 0 means the statuses are unknown.\n# TYPE ai_quota_estimate_source_up gauge\nai_quota_estimate_source_up 0\n"
       "# HELP ai_quota_estimate_generated_timestamp_seconds When this file was written.\n# TYPE ai_quota_estimate_generated_timestamp_seconds gauge\nai_quota_estimate_generated_timestamp_seconds " now "\n"))

;; ---- 読み取り（Grafana 経由、読むだけ） ----

(defn- grafana [method path body]
  (let [url (System/getenv "GRAFANA_URL") token (System/getenv "GRAFANA_SERVICE_ACCOUNT_TOKEN")]
    (when (or (str/blank? url) (str/blank? token)) (throw (ex-info "GRAFANA_URL / GRAFANA_SERVICE_ACCOUNT_TOKEN が無い" {})))
    (let [resp ((if (= method :post) http/post http/get) (str url path)
                {:headers (cond-> {"Authorization" (str "Bearer " token)} body (assoc "Content-Type" "application/json"))
                 :body (some-> body json/generate-string) :timeout 60000 :throw false})]
      (when-not (<= 200 (:status resp) 299) (throw (ex-info (str "Grafana " path " HTTP " (:status resp)) {})))
      (json/parse-string (:body resp) true))))

(defn- iso [epoch] (str (java.time.Instant/ofEpochSecond (long epoch))))
(defn- ch-time [epoch] (str "toDateTime64('" (.format (.withZone (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss") java.time.ZoneOffset/UTC) (java.time.Instant/ofEpochSecond (long epoch))) "', 6, 'UTC')"))

(defn- multi-if [pairs else] (if (seq pairs) (str "multiIf(" (str/join ", " (map (fn [[c v]] (str c ", " v)) pairs)) ", " else ")") else))
(defn canonical-model-sql
  "登録した別名を正式名に寄せる式。"
  [cfg]
  (multi-if (for [[a m] (:aliases cfg)] [(str "model = '" a "'") (str "'" m "'")]) "model"))
(defn promotion-cond [{:keys [from to]}] (str "start_time >= " (ch-time (epoch from)) " AND start_time < " (ch-time (epoch to))))
(defn usage-sql
  "窓のトークン。期間限定の倍率の内と外を分けて数える（境界を跨ぐ窓でも記録の時刻ごとに掛けるため）。"
  [cfg start end]
  (str "SELECT " (canonical-model-sql cfg) " AS m, provider, "
       (multi-if (for [p (:promotions cfg)] [(str "provider = '" (:provider p) "' AND " (promotion-cond p)) (str "'" (:key p) "'")]) "''") " AS promo, "
       "toInt64(sum(total_tokens)) AS tokens, toInt64(count()) AS calls, toInt64(countIf(has_usage = 0)) AS no_usage"
       " FROM ai_ops_usage_v1 WHERE start_time >= " (ch-time start) " AND start_time < " (ch-time end) " GROUP BY m, provider, promo"))

(defn- clickhouse-rows [cfg start end]
  (let [sql (usage-sql cfg start end)
        res (grafana :post "/api/ds/query" {:queries [{:refId "A" :datasource {:uid "langfuse-clickhouse" :type "grafana-clickhouse-datasource"}
                                                        :rawSql sql :format 1 :queryType "sql" :editorType "sql"}]
                                             :from (str (* 1000 (long start))) :to (str (* 1000 (long end)))})
        a (get-in res [:results :A])]
    (when (seq (:error a)) (throw (ex-info "ClickHouse の読み取りに失敗" {})))
    (let [[ms ps prs ts cs nus] (get-in a [:frames 0 :data :values])]
      (vec (map (fn [m p pr t c nu] {:model m :provider p :promotion (not-empty pr) :tokens (long (or t 0)) :calls (long (or c 0)) :no-usage (long (or nu 0))}) ms ps prs ts cs nus)))))

(defn weekly-sql [start end & [cfg]]
  (str "SELECT model, provider, toInt64(sum(total_tokens)) AS tokens, "
       "toInt64(uniqExactIf(toDate(call_time, 'UTC'), total_tokens > 0)) AS days, "
       "toInt64(countIf(has_usage = 0 OR model = '' OR model = '(モデル未記録)')) AS missing FROM "
       "(SELECT trace_id, observation_id, any(" (canonical-model-sql cfg) ") AS model, any(provider) AS provider, "
       "min(start_time) AS call_time, max(total_tokens) AS total_tokens, min(has_usage) AS has_usage "
       "FROM ai_ops_usage_v1 WHERE start_time >= " (ch-time start) " AND start_time < " (ch-time end)
       " GROUP BY trace_id, observation_id) GROUP BY model, provider"))

(defn- weekly-rows [cfg end]
  (let [start (- end (* 168 3600))
        res (grafana :post "/api/ds/query" {:queries [{:refId "A" :datasource {:uid "langfuse-clickhouse" :type "grafana-clickhouse-datasource"}
                                                        :rawSql (weekly-sql start end cfg) :format 1 :queryType "sql" :editorType "sql"}]
                                             :from (str (* 1000 start)) :to (str (* 1000 end))})
        a (get-in res [:results :A])]
    (when (or (nil? a) (seq (:error a))) (throw (ex-info "週次 ClickHouse の読み取りに失敗" {})))
    (let [[ms ps ts ds missing :as values] (get-in a [:frames 0 :data :values])]
      (when (or (not= 1 (count (:frames a))) (not= 5 (count values)) (not-every? vector? values) (not (apply = (map count values))))
        (throw (ex-info "週次 ClickHouse の応答が不正" {})))
      (let [rows (into {} (map (fn [m p t d n] [[p m] {:tokens (long t) :days (long d) :missing (long n)}]) ms ps ts ds missing))
            missing-model (reduce + 0 (for [[[p m] r] rows :when (or (= m "(モデル未記録)") (str/blank? m))] (:missing r)))]
        (into {} (for [k (reserved-keys cfg) :let [row (get rows k {:tokens 0 :days 0 :missing 0})]]
                   [k (update row :missing + missing-model)]))))))

(defn- prom-uid []
  (or (:uid (first (filter #(and (= "prometheus" (:type %)) (:isDefault %)) (grafana :get "/api/datasources" nil))))
      (throw (ex-info "既定の Prometheus が無い" {}))))

(defn- prom-at [uid metric t]
  (let [q (str "max by (provider,name) (" metric "{job=\"codex-workspace-ai-ops-metrics\"})")
        res (grafana :get (str "/api/datasources/proxy/uid/" uid "/api/v1/query?query=" (java.net.URLEncoder/encode q "UTF-8") "&time=" (long t)) nil)]
    (when (not= "success" (:status res)) (throw (ex-info "Prometheus の読み取りに失敗" {})))
    (into {} (for [r (get-in res [:data :result])] [[(get-in r [:metric :provider]) (get-in r [:metric :name])] (parse-double (second (:value r)))]))))

(defn- samples [start end]
  (let [uid (prom-uid)
        u0 (prom-at uid "ai_subscription_window_used_percent" start) u1 (prom-at uid "ai_subscription_window_used_percent" end)
        r0 (prom-at uid "ai_subscription_window_resets_at_seconds" start) r1 (prom-at uid "ai_subscription_window_resets_at_seconds" end)]
    (into {} (for [k (distinct (concat (keys u0) (keys u1)))] [k {:u0 (u0 k) :u1 (u1 k) :r0 (r0 k) :r1 (r1 k)}]))))

(defn- atomic-write! [path content]
  (fs/create-dirs (fs/parent path))
  (let [tmp (fs/create-temp-file {:dir (fs/parent path) :prefix ".quota-estimate-"})]
    (try (spit (str tmp) content)
         (fs/move tmp path {:replace-existing true :atomic-move true})
         (finally (fs/delete-if-exists tmp)))))

(def default-cfg-path (str (fs/path (fs/parent *file*) "quota-coefficients.edn")))
(defn load-raw [path] (edn/read-string (slurp path)))
(defn load-cfg [path] (resolve-cfg (load-raw path)))
(defn merge-rows
  "倍率の内と外に分かれた行を、モデルごとに合算する。"
  [rows]
  (vec (for [[[m p] rs] (group-by (juxt :model :provider) rows)] {:model m :provider p :tokens (reduce + (map :tokens rs))})))

(defn compute [cfg end span]
  (let [start (- end span)
        {:keys [models unread]} (read-available-models (or (System/getenv "QUOTA_AVAILABLE_MODEL_SOURCES") default-available-sources))]
    {:windows (evaluate cfg (clickhouse-rows cfg start end) (samples start end))
     :coverage (merge-rows (clickhouse-rows cfg (- end 86400) end))
     :available models :unread unread
     :span span :end end :cfg cfg}))

(defn collect! []
  (let [cfg (load-cfg (or (System/getenv "QUOTA_COEFFICIENTS_FILE") default-cfg-path))
        out (or (System/getenv "QUOTA_ESTIMATE_METRICS_FILE") "/home/boxp/.codex-task-board/ai-ops/quota-estimate.prom")
        previous (read-reevaluation-state (when (fs/exists? out) (slurp out)))
        now (quot (System/currentTimeMillis) 1000)
        {:keys [span-hours lag-hours]} (:judge cfg)
        lag (* 3600 lag-hours) span (* 3600 span-hours)
        ;; 週次が失敗しても既存の監視は通常どおり収集する。
        weekly (try {:rows (weekly-rows cfg (- now lag)) :up? true}
                    (catch Exception e
                      (binding [*out* *err*] (println "quota-estimate: weekly source down:" (ex-message e)))
                      {:up? false}))
        base (try {:text (exposition (assoc (compute cfg (- now lag) span) :lag lag :now now)) :up? true}
                  (catch Exception e
                    (binding [*out* *err*] (println "quota-estimate: source down:" (ex-message e)))
                    {:text (failure-exposition now) :up? false}))
        ;; 既存側の失敗時は到達状態を保持し、通知を消費しない。
        up? (and (:up? weekly) (:up? base))
        reevaluation (reevaluation-result cfg previous (:rows weekly) up? now)]
    (atomic-write! out (str (:text base) (reevaluation-exposition reevaluation)))
    (println "quota-estimate: wrote" out)
    (when-not (:up? base) (System/exit 1))))

(defn evaluate-cli [args]
  (let [opts (apply hash-map args)
        cfg (load-cfg (get opts "--coefficients" default-cfg-path))
        end (.getEpochSecond (java.time.Instant/parse (get opts "--end")))
        span (long (* 3600 (parse-double (get opts "--span-hours" (str (get-in cfg [:judge :span-hours]))))))
        {:keys [windows]} (compute cfg end span)]
    (println "span" (iso (- end span)) "〜" (iso end))
    (doseq [{:keys [window estimate measured judgement missing-calls]} windows]
      (println (format "%-16s 実測=%s 推定=%.2f〜%.2f（中央 %.2f） 暫定=%s 未推定=%s 判定=%s%s 欠測呼び出し=%d"
                       (:label window) (if (= "ok" (:status measured)) (format "%+.0f" (:increase measured)) (:status measured))
                       (:low estimate) (:high estimate) (:mid estimate)
                       (pr-str (update-vals (:provisional estimate) #(format "%.1fM" (/ % 1e6))))
                       (pr-str (update-vals (:unestimated estimate) #(format "%.1fM" (/ % 1e6))))
                       (:status judgement) (if-let [c (:cause judgement)] (str "/" c) "") missing-calls)))))

(defn check-cli [args]
  (let [opts (apply hash-map args)
        raw (load-raw (get opts "--coefficients" default-cfg-path))
        {:keys [models unread]} (if-let [c (get opts "--catalog")] (read-available-models c) {:models [] :unread 0})
        errors (concat (table-errors raw) (catalog-errors raw models)
                       (when (pos? unread) [(str "catalog を読めない: " unread " 件")]))]
    (doseq [e errors] (binding [*out* *err*] (println "NG:" e)))
    (when (seq errors) (System/exit 1))
    (println "quota-coefficients: OK（catalog のモデル" (count models) "件）")))

(when (= *file* (System/getProperty "babashka.file"))
  (case (first *command-line-args*)
    "collect" (collect!)
    "evaluate" (evaluate-cli (rest *command-line-args*))
    "check" (check-cli (rest *command-line-args*))
    (do (binding [*out* *err*] (println "usage: quota_estimate.bb collect | evaluate --end ISO [--span-hours H] [--coefficients FILE] | check [--catalog FILE]")) (System/exit 2))))
