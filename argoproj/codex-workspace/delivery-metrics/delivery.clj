(ns lolice.delivery
  "BOXP-924: Kubernetes 外の配信の判定と診断（仕様: Obsidian Projects/lolice-dora-metrics/delivery-spec.md）。
  入出力を持たない純粋な判定だけを置く。DORA の分類・関連づけ・期間集計は lolice.dora をそのまま使う。"
  (:require [clojure.string :as str]
            [lolice.dora :as dora]))

(def window-seconds {"7d" (* 7 dora/day) "28d" (* 28 dora/day)})

;; ---- 配備の実行ログ（仕様 2 の 1〜3） ----

(def ^:private live-line #"(?m)^﻿?(\d{4}-\d{2}-\d{2}T[\d:.]+Z) live: bundle ([0-9a-f]{40}) \(deployment ")

(defn parse-run [{:keys [conclusion log]}]
  (if (= :missing log)
    {:outcome :log-unavailable}
    (if-let [[_ ts bundle] (re-find live-line log)]
      {:outcome :delivered :bundle bundle :t (.getEpochSecond (java.time.Instant/parse ts))}
      {:outcome (cond (re-find #"Uploading\.\.\.|Deployment complete" log) :unverified
                      (re-find #"(?m)^﻿?\S+Z bundle [0-9a-f]{40} is already live" log) :already-live
                      (= "success" conclusion) :no-bundle
                      :else :not-delivered)})))

;; ---- DORA（仕様 2 の 4・5） ----

(def ^:private undecided? #{:unverified :log-unavailable})

(defn- at [r] (or (:t r) (:completed r)))

(defn events
  "届いた記録と判定不能を時刻順の同期記録に直し、lolice.dora で分類・関連づける。"
  [runs {:keys [fingerprint source changes ancestor?]}]
  (let [recs (->> runs
                  (filter #(or (= :delivered (:outcome %)) (undecided? (:outcome %))))
                  (sort-by at)
                  (drop-while #(not= :delivered (:outcome %)))
                  (map-indexed (fn [i r] {:uid "delivery" :id (inc i) :t (at r) :run r
                                          :revisions [(if (= :delivered (:outcome r)) (:bundle r) (str "undecided:" (:id r)))]
                                          :sources [{:tracked true :path ""}]})))]
    (dora/analyze recs {:tree (fn [rev _] (get fingerprint rev))
                        :changes (fn [from to _] (let [f (get source from) t (get source to)] (when (and f t) (changes f t))))
                        ;; 同じ配布元 commit は「古い方へ戻した」ではない
                        :ancestor? (fn [a b] (let [sa (get source a) sb (get source b)]
                                               (cond (not (and sa sb)) nil (= sa sb) false :else (ancestor? sa sb))))})))

(defn windows
  "期間ごとの 5 指標。判定不能・まだ読んでいない実行が期間内にあれば incomplete で値を出さない。"
  [evs runs {:keys [now pending failure-recorded?] :or {failure-recorded? true}}]
  (into {}
        (for [[w s] window-seconds
              :let [in? #(and (> % (- now s)) (<= % now))
                    m (dora/window-metrics evs {:now now :window-s s :lead-measurable? true})]]
          [w (if (or (some in? pending)
                     (some #(and (undecided? (:outcome %)) (in? (at %))) runs)
                     (some #(and (= :unknown (:class %)) (in? (:t %))) evs))
               {:coverage :incomplete :observed-days (:observed-days m)
                :status (zipmap dora/metric-keys (repeat :incomplete))}
               (if (or failure-recorded? (nil? (dora/origin evs)))
                 m
                 (-> (dissoc m :failed :change-fail-ratio :rework :rework-ratio :recovery)
                     (update :status merge {:change-fail-rate :unmeasured :recovery-time :unmeasured :rework-rate :unmeasured}))))])))

;; ---- 工程別の時間（仕様 3） ----

(defn- secs [a b] (when (and a b) (max 0 (- b a))))
(defn- queue-s [jobs] (reduce + (keep #(secs (:created %) (:started %)) jobs)))
(defn- ran [r] (remove #(= "skipped" (:conclusion %)) (:jobs r)))

(defn steps [{:keys [t run published source change-time commit-time]} ci-runs]
  (let [ci (first (filter #(and (= "push" (:event %)) (= source (:head-sha %)) published
                                (<= (:created %) published)
                                (some->> (seq (ran %)) (map :completed) (apply max) (<= published)))
                          ci-runs))
        q (when ci (queue-s (ran ci)))]
    (into {} (filter (comp some? val))
          {:commit_to_merge (secs change-time commit-time)
           :merge_to_ci (when ci (secs commit-time (:created ci)))
           :ci_queue q
           :ci_run (when ci (max 0 (- (secs (:created ci) published) q)))
           :deploy_wait (secs published (:created run))
           :deploy_queue (secs (:created run) (:job-started run))
           :deploy_run (secs (:job-started run) t)})))

;; ---- CI（仕様 3 の後半） ----

(def event-kind {"pull_request" "pr" "push" "main"})
(defn- kind [r] (get event-kind (:event r) "other"))
(defn- in-window [now window-s xs] (filter #(and (:completed %) (> (:completed %) (- now window-s)) (<= (:completed %) now)) xs))

(defn- run-totals
  "成功した実行 1 本の queue・run・total。"
  [r]
  (when-let [js (seq (ran r))]
    (let [total (secs (:created r) (apply max (map :completed js))) q (min total (queue-s js))]
      {:queue q :run (- total q) :total total})))

(defn- runner-of [r] (let [rs (set (map :runner (ran r)))] (if (= 1 (count rs)) (first rs) "mixed")))

(defn- quantiles [n labels xs]
  (when (seq xs)
    (for [[q l] [[0.5 "0.5"] [0.9 "0.9"]]]
      {:n n :labels (conj labels ["quantile" l]) :v (dora/nearest-rank q xs)})))

(defn- job-s [j] (or (secs (:started j) (:completed j)) 0))
(defn- cancelled-s [rs] (reduce + (for [r rs :when (= "cancelled" (:conclusion r)) j (ran r)] (job-s j))))

(defn ci-rows [runs {:keys [now window-s]}]
  (let [rs (in-window now window-s runs)
        ok (filter #(= "success" (:conclusion %)) rs)]
    (concat
     (for [[[e c] xs] (sort-by key (group-by (juxt kind :conclusion) rs))]
       {:n "ci_runs" :labels [["event" e] ["conclusion" c]] :v (count xs)})
     (when (seq rs) [{:n "ci_cancelled_seconds" :labels [] :v (cancelled-s rs)}])
     (for [[[e rn] xs] (sort-by key (group-by (juxt kind runner-of) ok))
           p [:queue :run :total]
           row (quantiles "ci_run_seconds" [["event" e] ["runner" rn] ["phase" (name p)]] (keep #(get (run-totals %) p) xs))]
       row)
     (for [[[e jn rn] xs] (sort-by key (group-by (juxt first #(:name (second %)) #(:runner (second %)))
                                                 (for [r rs j (ran r)] [(kind r) j])))
           :let [l [["ci_job" jn] ["event" e] ["runner" rn]] js (map second xs)]
           row (concat
                (quantiles "ci_job_seconds" (conj l ["phase" "queue"]) (keep #(secs (:created %) (:started %)) js))
                (quantiles "ci_job_seconds" (conj l ["phase" "run"])
                           (keep #(when (= "success" (:conclusion %)) (secs (:started %) (:completed %))) js)))]
       row))))

(defn step-rows [step-maps]
  (for [[k xs] (sort-by key (group-by first (mapcat seq step-maps)))
        row (cons {:n "step_deliveries" :labels [["step" (name k)]] :v (count xs)}
                  (quantiles "step_seconds" [["step" (name k)]] (map second xs)))]
    row))

(defn deploy-run-rows [runs {:keys [now window-s]}]
  (for [[[e o] xs] (sort-by key (group-by (juxt :event #(str/replace (name (:outcome %)) "-" "_")) (in-window now window-s runs)))]
    {:n "deploy_runs" :labels [["trigger" e] ["outcome" o]] :v (count xs)}))

;; ---- 出力 ----

(defn- esc [v] (-> (str v) (str/replace "\\" "\\\\") (str/replace "\n" "\\n") (str/replace "\"" "\\\"")))

(defn render-rows [rows]
  (str/join
   (for [n (distinct (map :n rows)) :let [full (str "delivery_diag_" n)]]
     (str "# TYPE " full " gauge\n"
          (str/join (for [{:keys [labels v]} (filter #(= n (:n %)) rows)]
                      (str full (when (seq labels) (str "{" (str/join "," (for [[k x] labels] (str k "=\"" (esc x) "\""))) "}"))
                           " " (if (integer? v) v (double v)) "\n")))))))

;; ---- 定期レビュー（仕様 5） ----

(def min-n 3)
(def stale-s 10800)
(defn- mins [s] (format "%.1f 分" (/ (double s) 60)))

(defn findings [{:keys [ci deploy-runs steps incomplete? age-s]} {:keys [now]}]
  (if (or incomplete? (nil? age-s) (> age-s stale-s))
    [{:key "metrics-unreadable" :value 1 :words ["DORA" "配信"]
      :text (if incomplete? "配信の記録に判定不能か未読があり、数字で判断できない" "配信の収集が 3 時間以上止まっている")}]
    (let [w (* 7 dora/day)
          rs (in-window now w ci)
          dep (in-window now w deploy-runs)
          failed (filter #(not= "success" (:conclusion %)) dep)
          waits (keep :deploy_wait steps)
          used (reduce + (for [r rs j (ran r)] (job-s j)))
          canc (cancelled-s rs)]
      (vec
       (concat
        (mapcat
         (fn [[[e rn] xs]]
           (let [ts (keep run-totals xs) n (count ts)
                 p (fn [q k] (dora/nearest-rank q (map k ts)))]
             (when (>= n min-n)
               (concat
                (let [slow (->> xs (mapcat ran) (filter #(= "success" (:conclusion %))) (group-by :name)
                                (map (fn [[k js]] [k (dora/nearest-rank 0.5 (map job-s js))])) (sort-by (comp - second)) first)]
                  (when (and (>= (p 0.5 :total) 1800) (>= (p 0.5 :run) (* 0.8 (p 0.5 :total))))
                    [{:key (str "ci-run:" e ":" rn) :value (p 0.5 :total) :words ["CI"]
                      :text (str "CI（" e "、" rn "）の実行全体の中央値 " (mins (p 0.5 :total)) "（n=" n "）。queue の中央値 " (mins (p 0.5 :queue))
                                 "、run " (mins (p 0.5 :run)) "。最長の job は " (first slow) " 中央値 " (mins (second slow))
                                 "。待ち行列ではなく実行時間が詰まり")}]))
                (when (>= (p 0.9 :queue) 300)
                  [{:key (str "ci-queue:" e ":" rn) :value (p 0.9 :queue) :words ["CI" "runner"]
                    :text (str "CI（" e "、" rn "）の queue の p90 " (mins (p 0.9 :queue)) "（n=" n "）。runner の空き待ちが詰まり")}])))))
         (sort-by key (group-by (juxt kind runner-of) (filter #(= "success" (:conclusion %)) rs))))
        (when (and (>= (count waits) min-n) (>= (dora/nearest-rank 0.5 waits) 1200))
          [{:key "deploy-wait" :value (dora/nearest-rank 0.5 waits) :words ["配備" "配信"]
            :text (str "配布物の送信から配備の開始までの中央値 " (mins (dora/nearest-rank 0.5 waits)) "（n=" (count waits) "）")}])
        (when (and (>= (count failed) 2) (>= (count failed) (* 0.05 (count dep))))
          [{:key "deploy-failure" :value (count failed) :words ["配備" "配信"]
            :text (str "配備の実行の失敗 " (count failed) " 件 / " (count dep) " 件")}])
        (when (and (>= canc 3600) (>= canc (* 0.2 used)))
          [{:key "ci-cancelled" :value canc :words ["CI"]
            :text (str "取り消した CI に使った時間 " (mins canc) "（CI の job 時間の " (format "%.0f" (/ (* 100.0 canc) used)) "%）")}]))))))

(defn triage
  "所見を tracked（対応中の票がある）/ notify（新しい・1.5 倍以上の悪化・再発）/ known に分け、次の state を返す。"
  [fs state open-tickets]
  (let [items (vec (for [{:keys [key value words] :as f} fs
                         :let [t (first (filter (fn [t] (some #(str/includes? (:title t) %) words)) open-tickets))
                               prev (get state key)]]
                     (cond t (assoc f :disposition :tracked :ticket (:id t))
                           (or (not (:active prev)) (>= value (* 1.5 (:value prev)))) (assoc f :disposition :notify)
                           :else (assoc f :disposition :known))))
        keep-keys (set (map :key (filter #(= :known (:disposition %)) items)))]
    {:items items
     :state (into {} (concat (for [[k v] state :when (keep-keys k)] [k v])
                             (for [{:keys [key value disposition]} items :when (= :notify disposition)]
                               [key {:value value :active true}])))}))
