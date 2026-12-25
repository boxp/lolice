(ns lolice.sites
  "BOXP-1420: Cloudflare Workers の本番サイトの配信の判定（仕様: Obsidian Projects/lolice-dora-metrics/delivery-spec.md 9 章）。
  入出力を持たない純粋な判定だけを置く。期間の集計は lolice.delivery / lolice.dora をそのまま使う。"
  (:require [clojure.string :as str]
            [lolice.delivery :as dl]
            [lolice.dora :as dora]))

(def sites
  "boxp/arch の本番サイト。:since は Workers へ移った最初の配備の直前（それより前の Pages の実行はログの形が違うので読まない）。"
  {"portfolio" {:worker "boxp-portfolio" :dir "apps/portfolio" :job "deploy-production" :verify "Verify the live site"
                :workflow "deploy-portfolio.yml" :promote "promote-portfolio-production.yml" :since "2026-12-02T01:47:00Z"}
   "hitohako" {:worker "boxp-hitohako" :dir "apps/hitohako" :job "deploy-production" :verify "Verify the live site"
               :workflow "deploy-hitohako.yml" :promote "promote-hitohako-production.yml" :since "2026-12-02T02:00:00Z"}
   "video-rotator" {:worker "boxp-video-rotator" :dir "apps/video-rotator" :job "deploy" :verify "Read back and verify the live production site"
                    :workflow "deploy-video-rotator.yml" :promote "promote-video-rotator-production.yml" :since "2026-12-06T05:15:00Z"}})

;; ---- attempt ごとの結果（仕様 9.1） ----

(def ^:private ship-step "Deploy to Workers Static Assets (production)")
(def ^:private version "([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})")

(defn- line
  "ログの行（時刻の直後から始まる）に合う最後のもの。script の表示は色の制御文字で始まるので合わない。"
  [log re]
  (last (re-seq (re-pattern (str "(?m)^\\uFEFF?(\\d{4}-\\d{2}-\\d{2}T[\\d:.]+Z) " re)) (or log ""))))

(defn- step [job prefix] (first (filter #(str/starts-with? (:name %) prefix) (:steps job))))
(defn- ran? [s] (not (contains? #{nil "skipped"} (:conclusion s))))
(defn- serving [log worker] (second (rest (line log (str "serving version of " worker ": " version)))))
(defn- served-at-100 [log worker] (second (rest (line log (str worker " serves version " version " at 100%")))))

(defn- own-job
  "この attempt で動いた job。前の attempt から引き継いだ job（開始が attempt の開始より前）は動いていない。"
  [job created]
  (when (some-> (:started job) (>= created)) job))

(defn parse-deploy
  "job は本番の job（{:started :completed :conclusion :steps}、なければ nil）、log はその job のログ（読めなければ nil）、created は attempt の開始。"
  [{:keys [worker verify]} {:keys [conclusion created job log]}]
  (let [job (own-job job created)
        ship (step job ship-step)
        checked (step job verify)
        serves (line log "https://\\S+ serves the new build \\(index\\.html sha256 ([0-9a-f]{64})\\)")
        facts {:serving (serving log worker)
               :version (last (line log (str "Current Version ID: " version)))
               :index (last serves)
               :shipped? (= "success" (:conclusion ship))
               :uploaded? (cond (line log ".*Found \\d+ new or modified static assets? to upload") true
                                (line log "No updated asset files to upload") false)}]
    (cond
      (= "success" (:conclusion checked))
      (assoc facts :outcome :delivered :t (if serves (.getEpochSecond (java.time.Instant/parse (second serves))) (:completed checked)))
      (ran? ship)
      (assoc facts :outcome (if (or (line log (str "rolled " worker " back to version " version)) (served-at-100 log worker)) :rolled-back :unverified))
      ;; 工程の名前が変わったのかもしれない
      (and job (not ship) (or (= "success" (:conclusion job)) (:version facts)))
      (assoc facts :outcome :unverified)
      :else
      {:outcome (case conclusion "success" :not-shipped ("cancelled" "skipped") :cancelled :not-delivered)})))

(defn parse-promote
  "手動の確認・差し戻し・Pages への切り戻し。"
  [{:keys [worker]} {:keys [created job log]}]
  (let [job (own-job job created) log (when job log)
        back (step job "Roll back the Worker") to (served-at-100 log worker)]
    {:serving (serving log worker)
     :version to
     :outcome (cond (ran? (step job "Fall back to Pages")) :fallback
                    (and (ran? back) to) :manual-rollback
                    (ran? back) :unverified
                    :else :inspect)}))

;; ---- 記録の並び（仕様 9.1 の後半・9.2） ----

(defn- at [r] (or (:t r) (:completed r)))

(defn resolve-runs
  "判定不能の実行を、次に読めた配信中の版で解く。届いた記録の版がログになければ、同じ版で補う（前に見た版なら補わない）。"
  [runs]
  (loop [[r & more] (sort-by at runs) known #{} out []]
    (if-not r
      out
      (let [nxt (some :serving more)
            manual? (= :manual (:kind r))
            r (cond
                (and (= :unverified (:outcome r)) nxt)
                (cond (= nxt (:version r)) (assoc r :outcome (if manual? :manual-rollback :kept))
                      (not= nxt (:serving r)) r
                      manual? (assoc r :outcome :inspect)
                      (or (:version r) (:shipped? r)) (assoc r :outcome :rolled-back)
                      :else (assoc r :outcome :not-delivered))
                (and (= :delivered (:outcome r)) (nil? (:version r)) nxt (not (known nxt)) (not= nxt (:serving r)))
                (assoc r :version nxt)
                :else r)]
        (recur more (into known (filter some? [(:serving r) (:version r)])) (conj out r))))))

(defn events
  "届いた記録を、直前に配信していた届いた記録と比べて分類する（lolice.dora の event と同じ形）。
  git は {:tree (fn [sha] {:all :src}) か nil、:changes (fn [from to] 変更の一覧) か nil}。"
  [runs {:keys [tree changes]}]
  (loop [[r & more] (resolve-runs runs)
         {:keys [base serving seen sent] :as s} {:base nil :serving nil :seen {} :sent []}
         out []]
    (if-not r
      out
      (case (:outcome r)
        :delivered
        (let [fp (delay (tree (:head-sha r)))
              src (delay [(:src (tree (:head-sha base))) (:src @fp)])
              cls (cond (empty? out) :baseline
                        (or (nil? base) (nil? serving) (not= serving (:serving r))) :unknown
                        (or (:uploaded? r)
                            (and (:index base) (:index r) (not= (:index base) (:index r)))
                            ;; 比べる相手より後に、届かなかった・戻された実行が同じ中身で送ったファイルは、ログに「なし」と出る
                            (some #(and @fp (= (:all @fp) (:all (tree %)))) sent)) :deployment
                        (some nil? @src) :unknown
                        (apply not= @src) :deployment
                        (nil? (:uploaded? r)) :unknown
                        (= (:head-sha base) (:head-sha r)) :resync
                        :else :no-change)
              cs (when (= :deployment cls) (changes (:head-sha base) (:head-sha r)))]
          (recur more
                 {:base r :serving (:version r) :sent [] :seen (assoc seen (:version r) r)}
                 (conj out (cond-> {:uid "site" :id (inc (count out)) :t (at r) :class cls :run r}
                             (= :deployment cls) (assoc :changes cs)
                             (and (= :deployment cls) (nil? cs)) (assoc :changes-unknown? true)))))
        (:rolled-back :kept :unverified)
        (recur more
               (assoc s
                      :sent (cond-> sent (:uploaded? r) (conj (:head-sha r)))
                      ;; 直前の版が記録と違えば、戻った先の中身も分からない
                      :base (when (= serving (:serving r)) base)
                      :serving (case (:outcome r) :rolled-back (:serving r) :kept (:version r) nil))
               out)
        :manual-rollback
        (let [b (get seen (:version r))]
          (recur more
                 (assoc s :base b :serving (:version r)
                        :sent (vec (for [e out :let [x (:run e)] :when (and b (> (at x) (at b)) (:uploaded? x))] (:head-sha x))))
                 out))
        :fallback (recur more (assoc s :base nil :serving nil) out)
        :inspect (recur more (if (or (nil? (:serving r)) (= serving (:serving r))) s (assoc s :base nil :serving (:serving r))) out)
        (recur more s out)))))

;; ---- 期間の値（仕様 9.3） ----

(def run-outcomes [:deployment :redeploy :baseline :failed-before :rolled-back :rollback-failed :cancelled :not-shipped :undecided])
(def ^:private outcome-of
  {:deployment :deployment :no-change :redeploy :resync :redeploy :baseline :baseline :unknown :undecided
   :not-delivered :failed-before :rolled-back :rolled-back :kept :rollback-failed :cancelled :cancelled
   :not-shipped :not-shipped :unverified :undecided})

(defn origin [runs git] (dora/origin (events runs git)))

(defn summary
  "期間ごとの {:dora 5 指標 :runs attempt の結果の内訳 :unread 未読の数 :manual-rollbacks 手動の差し戻し}。
  失敗を記録する決まりが boxp/arch にないので、失敗系の 3 指標は unmeasured。未読があれば内訳を出さない。"
  [runs git {:keys [now pending]}]
  (let [rs (resolve-runs runs)
        evs (events runs git)
        class-of (into {} (for [e evs] [(:run e) (:class e)]))
        dora (dl/windows evs rs {:now now :pending pending :failure-recorded? false})]
    (into {}
          (for [[w s] dl/window-seconds
                :let [in? #(and (> % (- now s)) (<= % now))
                      in (filter (comp in? :completed) rs) ; 内訳は attempt の終了で数える（配備の値は届いた時刻）
                      unread (count (filter (comp in? :completed) pending))
                      deploys (remove #(or (= :manual (:kind %)) (#{:manual-rollback :inspect :fallback} (:outcome %))) in)]]
            [w (cond-> {:dora (get dora w) :unread unread}
                 (zero? unread)
                 (assoc :runs (merge (zipmap run-outcomes (repeat 0))
                                     (frequencies (map #(outcome-of (or (class-of %) (:outcome %))) deploys)))
                        :manual-rollbacks (count (filter #(= :manual-rollback (:outcome %)) in))))]))))

(defn rows
  "サイト 1 つの診断の行。"
  [app {:keys [ok last-success windows]}]
  (let [l [["app" app]]]
    (concat [{:n "site_collect_ok" :labels l :v (if ok 1 0)}]
            (when last-success [{:n "site_last_success_timestamp_seconds" :labels l :v last-success}])
            (for [[w {:keys [runs unread manual-rollbacks]}] (sort-by key windows)
                  :let [l (conj l ["window" w])]
                  row (concat [{:n "site_unread_runs" :labels l :v unread}]
                              (when runs
                                (concat (for [o run-outcomes] {:n "site_runs" :labels (conj l ["outcome" (str/replace (name o) "-" "_")]) :v (get runs o)})
                                        [{:n "site_manual_rollbacks" :labels l :v manual-rollbacks}])))]
              row))))
