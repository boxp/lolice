(ns lolice.delivery
  "BOXP-924: Kubernetes 外の配信の判定と診断（仕様: Obsidian Projects/lolice-dora-metrics/delivery-spec.md）。
  入出力を持たない純粋な判定だけを置く。DORA の分類・関連づけ・期間集計は lolice.dora をそのまま使う。"
  (:require [clojure.string :as str]
            [lolice.dora :as dora]))

(def window-seconds {"7d" (* 7 dora/day) "28d" (* 28 dora/day)})

;; ---- 配備の実行ログ（仕様 2 の 1〜3） ----

(def ^:private live-line #"(?m)^﻿?(\d{4}-\d{2}-\d{2}T[\d:.]+Z) live: bundle ([0-9a-f]{40}) \(deployment ")

(defn parse-run
  "log は読めた job のログをつないだもの。log-incomplete? は、工程を動かしたのにログが読めない job があること。"
  [{:keys [conclusion log log-incomplete?]}]
  (if (= :missing log)
    {:outcome :log-unavailable}
    (if-let [[_ ts bundle] (re-find live-line log)]
      {:outcome :delivered :bundle bundle :t (.getEpochSecond (java.time.Instant/parse ts))}
      {:outcome (cond log-incomplete? :log-unavailable
                      (re-find #"Uploading\.\.\.|Deployment complete" log) :unverified
                      (re-find #"(?m)^﻿?\S+Z bundle [0-9a-f]{40} is already live" log) :already-live
                      (re-find #"(?m)^﻿?\S+Z the bundle repository has no site yet" log) :no-bundle
                      (= "success" conclusion) :log-unavailable
                      (#{"cancelled" "skipped"} conclusion) :cancelled
                      :else :not-delivered)})))

;; ---- 増分収集の範囲（仕様 2 の 3） ----

(def ^:private rerun-s (* 31 dora/day)) ; 再実行は元の実行の作成から 30 日まで
(def ^:private range-s (* 5 dora/day))

(defn search-from [ledger pending default]
  (if (seq ledger)
    (apply min (- (apply max (map :created ledger)) rerun-s) (map :created pending))
    default))

(defn missing-attempts
  "終わった attempt のうち台帳にないもの（最新の attempt が台帳にあっても、前の attempt を見る）。"
  [ledger r]
  (for [a (range 1 (cond-> (:run_attempt r) (= "completed" (:status r)) inc))
        :when (not (contains? ledger [(:id r) a]))]
    a))

(defn search-ranges [from to]
  (for [a (range from (inc to) range-s)]
    (mapv #(str (java.time.Instant/ofEpochSecond %)) [a (min to (+ a range-s -1))])))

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

(defn- compared-with
  "未読・判定不能 p が比べる相手でありうる記録: p の作成〜終了の間のものと、終了の後の最初のもの。"
  [evs {:keys [created completed]}]
  (let [[during after] (split-with #(<= (:t %) completed) (sort-by :t (filter #(<= created (:t %)) evs)))]
    (concat during (take 1 after))))

(defn windows
  "期間ごとの 5 指標。判定不能・まだ読んでいない実行が期間内にあるか、期間内の記録の比べる相手でありうれば incomplete で値を出さない。"
  [evs runs {:keys [now pending failure-recorded?] :or {failure-recorded? true}}]
  (into {}
        (for [[w s] window-seconds
              :let [in? #(and (> % (- now s)) (<= % now))
                    m (dora/window-metrics evs {:now now :window-s s :lead-measurable? true})]]
          [w (if (or (some #(in? (:completed %)) pending)
                     (some #(in? (:t %)) (mapcat #(compared-with evs %) (concat pending (filter (comp undecided? :outcome) runs))))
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
(defn- ran [r] (remove #(= "skipped" (:conclusion %)) (:jobs r)))
(defn- between
  "a から b までを、どれかの job が動いている :run・待つ job だけある :queue・どの job もない :gap に分ける。"
  [r a b]
  (let [jobs (for [{:keys [created started completed]} (ran r)] [created (max created (or started created)) completed])
        ts (->> (flatten jobs) (filter #(< a % b)) (cons a) (cons b) distinct sort)]
    (reduce (fn [m [x y]]
              (update m (cond (some (fn [[_ s e]] (and (<= s x) (<= y e))) jobs) :run
                              (some (fn [[c s _]] (and (<= c x) (<= y s))) jobs) :queue
                              :else :gap)
                      + (- y x)))
            {:queue 0 :run 0 :gap 0} (partition 2 1 ts))))
(def ^:private order (juxt :completed :created))
(defn- waitless
  "job ごとの、どの job も待たずに始まったときの道筋（仕様 3）。{job {:queue :run :gap}}。:queue は隙間のうちの待ち。
  同じ長さなら queue・gap の少ない方（読んだ順で決めない）。"
  [r js]
  (reduce (fn [m j]
            (let [from (max (:created r) (:created j))
                  prevs (filter #(and (<= (:completed %) (:created j)) (neg? (compare (order %) (order j)))) (keys m))
                  base (max (:created r) (apply max 0 (map :completed prevs)))
                  best (last (sort-by (juxt #(reduce + (vals %)) (comp - :queue) (comp - :gap)) (map m prevs)))]
              (assoc m j (merge-with + best (between r base from)
                                     {:run (secs (max from (or (:started j) from)) (:completed j))}))))
          {} (sort-by order js)))
(defn- path-times
  "ends のうち待ちを除いた道筋が最も長い job まで、実行の作成から until までの queue・run・gap・total。
  queue は、なくせば全体が縮む待ちだけ（全体 − 待ちを除いた道筋）と、隙間のうちの待ち。"
  [r ends js until]
  (let [m (waitless r js)
        p (last (sort-by (juxt #(reduce + (vals %)) (comp - :queue) (comp - :gap)) (map m ends)))
        total (secs (:created r) until)]
    (assoc (update p :queue + (max 0 (- total (reduce + (vals p))))) :total total)))

(defn steps [{:keys [t run published source change-time commit-time]} ci-runs]
  (let [cands (filter #(and published (= "push" (:event %)) (= "success" (:conclusion %)) (= source (:head-sha %))
                            (:publish %) (<= (:started (:publish %)) published (:completed (:publish %))))
                      ci-runs)
        ci (when (= 1 (count cands)) (first cands))
        ends (when ci (filter #(= (:job (:publish ci)) (:name %)) (ran ci)))
        sent (:completed (:publish ci)) ; 配布物の commit の時刻（published）は push の前なので、突き合わせにだけ使う
        p (when (= 1 (count ends))
            (let [end (assoc (first ends) :completed sent)] ; 送る job は送信の終わりまで
              (path-times ci [end] (conj (remove #{(first ends)} (ran ci)) end) sent)))]
    (into {} (filter (comp some? val))
          {:commit_to_merge (secs change-time commit-time)
           :merge_to_ci (when ci (secs commit-time (:created ci)))
           :ci_queue (:queue p)
           :ci_run (:run p)
           :ci_gap (:gap p)
           :deploy_wait (secs sent (:created run))
           :deploy_queue (secs (:created run) (:job-started run))
           :deploy_run (secs (:job-started run) t)})))

;; ---- CI（仕様 3 の後半） ----

(def event-kind {"pull_request" "pr" "push" "main"})
(defn- kind [r] (get event-kind (:event r) "other"))
(defn- in-window [now window-s xs] (filter #(and (:completed %) (> (:completed %) (- now window-s)) (<= (:completed %) now)) xs))
(defn- unread-in [{:keys [now window-s pending]}] (seq (in-window now window-s pending)))

(defn- run-totals
  "成功した実行 1 本の queue・run・gap・total。"
  [r]
  (when-let [js (seq (ran r))]
    (path-times r js js (apply max (map :completed js)))))

(defn- runner-of [r] (let [rs (set (map :runner (ran r)))] (if (= 1 (count rs)) (first rs) "mixed")))

(defn- quantiles [n labels xs]
  (when (seq xs)
    (for [[q l] [[0.5 "0.5"] [0.9 "0.9"]]]
      {:n n :labels (conj labels ["quantile" l]) :v (dora/nearest-rank q xs)})))

(defn- job-s [j] (or (secs (:started j) (:completed j)) 0))
(defn- cancelled-s [rs] (reduce + (for [r rs :when (= "cancelled" (:conclusion r)) j (ran r)] (job-s j))))

(defn ci-rows
  "期間内に未読（:pending）があれば、残りの実行だけの値になるので何も出さない。"
  [runs {:keys [now window-s] :as opts}]
  (let [rs (when-not (unread-in opts) (in-window now window-s runs))
        ok (filter #(= "success" (:conclusion %)) rs)]
    (concat
     (for [[[e c] xs] (sort-by key (group-by (juxt kind :conclusion) rs))]
       {:n "ci_runs" :labels [["event" e] ["conclusion" c]] :v (count xs)})
     (when (seq rs) [{:n "ci_cancelled_seconds" :labels [] :v (cancelled-s rs)}])
     (for [[[e rn] xs] (sort-by key (group-by (juxt kind runner-of) ok))
           p [:queue :run :gap :total]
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

(def ^:private ci-steps #{:merge_to_ci :ci_queue :ci_run :ci_gap :deploy_wait})

(defn step-rows [step-maps {:keys [ci-pending incomplete?]}]
  (for [[k xs] (when-not incomplete? (sort-by key (group-by first (mapcat seq step-maps))))
        :when (not (and (seq ci-pending) (ci-steps k)))
        row (cons {:n "step_deliveries" :labels [["step" (name k)]] :v (count xs)}
                  (quantiles "step_seconds" [["step" (name k)]] (map second xs)))]
    row))

(defn unread-rows [{:keys [ci-pending deploy-pending]} {:keys [now window-s]}]
  (for [[n xs] [["ci_unread_runs" ci-pending] ["deploy_unread_runs" deploy-pending]]]
    {:n n :labels [] :v (count (in-window now window-s xs))}))

(defn deploy-run-rows [runs {:keys [now window-s] :as opts}]
  (for [[[e o] xs] (when-not (unread-in opts) (sort-by key (group-by (juxt :event #(str/replace (name (:outcome %)) "-" "_")) (in-window now window-s runs))))]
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

(defn- ci-groups [ci now]
  (group-by (juxt kind runner-of) (filter #(= "success" (:conclusion %)) (in-window now (* 7 dora/day) ci))))
(defn- deploy-waits [{:keys [ci-pending steps]}] (when (empty? ci-pending) (keep :deploy_wait steps)))

(defn unjudged?
  "key の所見を、観測の不足か未読で判定できない回か（判定できて当てはまらないのとは別）。"
  [in {:keys [now]} key]
  (let [[k e rn] (str/split key #":")]
    (cond
      (= "deploy-wait" k) (< (count (deploy-waits in)) min-n)
      (#{"ci-run" "ci-queue" "ci-gap"} k) (< (count (keep run-totals (get (ci-groups (:ci in) now) [e rn]))) min-n)
      :else false)))

(defn findings [{:keys [ci ci-pending deploy-runs incomplete? age-s] :as in} {:keys [now]}]
  (if-let [why (cond incomplete? "配信の記録に判定不能か未読があり、数字で判断できない"
                     (or (nil? age-s) (> age-s stale-s)) "配信の収集が 3 時間以上止まっている"
                     (seq (in-window now (* 7 dora/day) ci-pending)) "CI の実行に未読があり、残りの実行だけでは判断できない")]
    [{:key "metrics-unreadable" :value 1 :text why}]
    (let [w (* 7 dora/day)
          rs (in-window now w ci)
          dep (in-window now w deploy-runs)
          ended (remove #(#{"cancelled" "skipped"} (:conclusion %)) dep)
          failed (filter #(#{"failure" "timed_out" "startup_failure"} (:conclusion %)) ended)
          waits (deploy-waits in)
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
                    [{:key (str "ci-run:" e ":" rn) :value (p 0.5 :total)
                      :text (str "CI（" e "、" rn "）の実行全体の中央値 " (mins (p 0.5 :total)) "（n=" n "）。queue の中央値 " (mins (p 0.5 :queue))
                                 "、run " (mins (p 0.5 :run)) "。最長の job は " (first slow) " 中央値 " (mins (second slow))
                                 "。待ち行列ではなく実行時間が詰まり")}]))
                (when (>= (p 0.9 :gap) 300)
                  [{:key (str "ci-gap:" e ":" rn) :value (p 0.9 :gap)
                    :text (str "CI（" e "、" rn "）の job がない時間の p90 " (mins (p 0.9 :gap)) "（n=" n "）。job の作成待ちが詰まり（実行でも runner 待ちでもない）")}])
                (when (>= (p 0.9 :queue) 300)
                  [{:key (str "ci-queue:" e ":" rn) :value (p 0.9 :queue)
                    :text (str "CI（" e "、" rn "）の queue の p90 " (mins (p 0.9 :queue)) "（n=" n "）。runner の空き待ちが詰まり")}])))))
         (sort-by key (ci-groups ci now)))
        (when (and (>= (count waits) min-n) (>= (dora/nearest-rank 0.5 waits) 1200))
          [{:key "deploy-wait" :value (dora/nearest-rank 0.5 waits)
            :text (str "配布物の送信から配備の開始までの中央値 " (mins (dora/nearest-rank 0.5 waits)) "（n=" (count waits) "）")}])
        (when (and (>= (count failed) 2) (>= (count failed) (* 0.05 (count ended))))
          [{:key "deploy-failure" :value (count failed)
            :text (str "配備の実行の失敗 " (count failed) " 件 / " (count ended) " 件")}])
        (when (and (>= canc 3600) (>= canc (* 0.2 used)))
          [{:key "ci-cancelled" :value canc
            :text (str "取り消した CI に使った時間 " (mins canc) "（CI の job 時間の " (format "%.0f" (/ (* 100.0 canc) used)) "%）")}]))))))

(defn measures
  "key ごとの今の値と観測数（しきい値を越えていなくても出す。改善の効果の測り直しに使う。仕様 8.7）。読めない回は空。"
  [{:keys [ci ci-pending incomplete? age-s] :as in} {:keys [now]}]
  (if (or incomplete? (nil? age-s) (> age-s stale-s) (seq (in-window now (* 7 dora/day) ci-pending)))
    {}
    (let [waits (deploy-waits in)]
      (into (if (seq waits) {"deploy-wait" {:value (dora/nearest-rank 0.5 waits) :n (count waits)}} {})
            (for [[[e rn] xs] (ci-groups ci now)
                  :let [ts (keep run-totals xs)] :when (seq ts)
                  [k q f] [["ci-run" 0.5 :total] ["ci-queue" 0.9 :queue] ["ci-gap" 0.9 :gap]]]
              [(str k ":" e ":" rn) {:value (dora/nearest-rank q (map f ts)) :n (count ts)}])))))

(defn tracking
  "対応表（tracking.md）の `- <key> → BOXP-N` から、未完の票だけの {key 票} を返す。"
  [text open-ids]
  (into {} (for [[_ k id] (re-seq #"(?m)^- (\S+) → (?:\[\[Tickets/)?(BOXP-\d+)" text) :when (contains? open-ids id)] [k id])))

(defn triage
  "所見を tracked（key が完全に一致する対応中の票がある）/ notify（新しい・1.5 倍以上の悪化・再発）/ known に分ける。
  :state はすぐ残してよい次の state（知らせた値は入れない）、:acked は知らせた後の state。
  unjudged? が真の key は、所見がなくても知らせた値を消さない。"
  [fs state tracked & [unjudged?]]
  (let [items (vec (for [{:keys [key value] :as f} fs
                         :let [t (get tracked key)
                               prev (get state key)]]
                     (cond t (assoc f :disposition :tracked :ticket t)
                           (or (not (:active prev)) (>= value (* 1.5 (:value prev)))) (assoc f :disposition :notify)
                           :else (assoc f :disposition :known))))
        ;; 読めない・判定できないことは、消えたことではない
        keep-keys (if (some #(= "metrics-unreadable" (:key %)) items)
                    (set (keys state))
                    (into (set (filter (or unjudged? (constantly false)) (keys state)))
                          (map :key (remove #(= :tracked (:disposition %)) items))))
        kept (into {} (filter (comp keep-keys key)) state)]
    {:items items
     :state kept
     :acked (into kept (for [{:keys [key value disposition]} items :when (= :notify disposition)]
                         [key {:value value :active true}]))}))

;; ---- PR の必須チェックの完了時間（仕様 7。BOXP-1211。診断で DORA ではない） ----

(def pr-window-seconds {"1d" dora/day "7d" (* 7 dora/day) "28d" (* 28 dora/day)})
(def ^:private pass? #{"success" "skipped" "neutral"})
(def ^:private settle-s 600) ; 同じ push の実行がそろうのを待つ

(defn required-checks
  "ruleset（rules/branches/main）の required_status_checks の context を合わせる。"
  [rules]
  (set (for [r rules :when (= "required_status_checks" (:type r)) c (get-in r [:parameters :required_status_checks])] (:context c))))

(defn pr-ready?
  "その commit の実行がどれも attempt 1 を終え（completed か attempt>1）、最初の実行の作成から 10 分たったか。"
  [runs now]
  (boolean (and (seq runs)
                (every? #(or (= "completed" (:status %)) (> (:attempt %) 1)) runs)
                (<= (+ (apply min (map :created runs)) settle-s) now))))

(defn pr-check
  "runs は commit の実行の attempt 1（{:id :conclusion :jobs}）。必須チェックごとに作成が最も早い job を使う。
  passed だけ道筋の規則（仕様 3）で total・queue・run・gap を出す。"
  [{:keys [start required runs base-main? updated]}]
  (let [owned (for [r runs j (:jobs r)] (assoc j ::run r))
        chosen (for [n (sort required)]
                 (first (sort-by (juxt :created :completed (comp :id ::run)) (filter #(= n (:name %)) owned))))]
    (if (some nil? chosen)
      {:outcome (if (false? base-main?) :excluded :missing) :t (or updated start)}
      (let [t (or (some->> (seq (keep :completed chosen)) (apply max)) updated start)
            outcome (cond (some #(or (= "cancelled" (:conclusion %)) (= "cancelled" (:conclusion (::run %)))) chosen) :cancelled
                          (every? (comp pass? :conclusion) chosen) :passed
                          :else :failed)]
        (if (not= :passed outcome)
          {:outcome outcome :t t}
          (let [ids (set (map (comp :id ::run) chosen))
                ends (map #(dissoc % ::run) chosen)
                r {:created start :jobs (vec (for [x runs :when (ids (:id x)) j (:jobs x)] j))}
                js (distinct (concat (ran r) ends))]
            (merge {:outcome :passed :t t} (select-keys (path-times r ends js t) [:total :queue :run :gap]))))))))

(defn pr-check-rows
  "entries は判定済みの commit（{:repo :actor :outcome :t …}）、unread は未読（{:repo :completed}）、since は repo ごとの収集の始め。
  始めより前を含む期間は出さない。期間内に未読がある repo は未読の件数だけ。"
  [entries {:keys [now window-s unread since]}]
  (for [[repo from] (sort-by key since)
        :when (<= from (- now window-s))
        :let [in? #(and (= repo (:repo %)) (> (:t %) (- now window-s)) (<= (:t %) now))
              u (count (filter #(and (= repo (:repo %)) (> (:completed %) (- now window-s)) (<= (:completed %) now)) unread))
              es (when (zero? u) (filter in? entries))]
        row (concat
             [{:n "pr_check_unread_heads" :labels [["repo" repo]] :v u}]
             (for [[a xs] (when (seq es) (sort-by key (assoc (group-by :actor es) "all" es)))
                   row (concat
                        (for [[o ys] (sort-by key (group-by :outcome xs))]
                          {:n "pr_check_heads" :labels [["repo" repo] ["actor" a] ["outcome" (name o)]] :v (count ys)})
                        (for [p [:total :queue :run :gap]
                              row (quantiles "pr_check_seconds" [["repo" repo] ["actor" a] ["phase" (name p)]]
                                             (keep p (filter #(= :passed (:outcome %)) xs)))]
                          row))]
               row))]
    row))
