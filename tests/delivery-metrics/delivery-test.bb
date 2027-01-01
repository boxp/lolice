#!/usr/bin/env bb
;; BOXP-924: Kubernetes 外の配信の判定（仕様: Obsidian Projects/lolice-dora-metrics/delivery-spec.md）。
;; 期待値は仕様の例と規則から書いたもので、実装の出力を写していない。
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[clojure.string :as str]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json])

(def root (-> *file* fs/absolutize fs/parent fs/parent fs/parent))
(load-file (str (fs/path root "argoproj/codex-workspace/delivery-metrics/dora.clj")))
(load-file (str (fs/path root "argoproj/codex-workspace/delivery-metrics/delivery.clj")))
(alias 'dora 'lolice.dora)
(alias 'dl 'lolice.delivery)
(ns dm)
(clojure.core/load-file (clojure.core/str user/root "/argoproj/codex-workspace/delivery-metrics/delivery_metrics.bb"))
(ns user)
;; 本番サイト（BOXP-1420）は sites-test.bb で確かめる。ここでは GitHub を読まず、読めて所見のない結果に固定する
(defn quiet-sites [at] (into {} (for [app (keys @(resolve 'lolice.sites/sites))] [app {:ok true :last-success at :windows (update-vals (dl/windows [] [] {:now at :pending []}) (fn [w] {:dora w :unread 0}))}])))
(alter-var-root (var dm/collect-sites) (constantly (fn [_] (quiet-sites (quot (System/currentTimeMillis) 1000)))))

(def D 86400)
(def A (apply str (repeat 40 "a")))
(def B (apply str (repeat 40 "b")))
(def B2 (apply str (repeat 40 "c")))
(defn line [s] (str "2026-12-02T13:46:10.1477816Z " s "\n"))

(deftest run-outcome
  (testing "仕様 2 の 1〜3: live の行だけが届いた記録"
    (is (= {:outcome :delivered :bundle A :t (.getEpochSecond (java.time.Instant/parse "2026-12-02T13:46:10Z"))}
           (dl/parse-run {:conclusion "success" :log (str (line "Uploading... (1/2)") (line (str "live: bundle " A " (deployment 1-2)")))})))
    (is (= :already-live (:outcome (dl/parse-run {:conclusion "success" :log (line (str "bundle " A " is already live; nothing to deploy"))}))))
    (is (= :not-delivered (:outcome (dl/parse-run {:conclusion "failure" :log (line "npm error code EIDLETIMEOUT")}))))
    (is (= :unverified (:outcome (dl/parse-run {:conclusion "failure" :log (line "Uploading... (96/109)")}))))
    (is (= :log-unavailable (:outcome (dl/parse-run {:conclusion "success" :log :missing}))))
    (is (= :no-bundle (:outcome (dl/parse-run {:conclusion "success" :log (line (str "the bundle repository has no site yet (rev " A ")"))}))))
    (testing "取り消し・skip は失敗ではない"
      (is (= [:cancelled :cancelled :not-delivered :not-delivered]
             (map #(:outcome (dl/parse-run {:conclusion % :log (line "npm ci")})) ["cancelled" "skipped" "failure" "timed_out"])))
      (is (= :unverified (:outcome (dl/parse-run {:conclusion "cancelled" :log (line "Uploading... (96/109)")})))))
    (testing "成功でも決まった行がなければ判定不能"
      (is (= :log-unavailable (:outcome (dl/parse-run {:conclusion "success" :log ""}))))
      (is (= :log-unavailable (:outcome (dl/parse-run {:conclusion "success" :log (line "something else")}))))))
  (testing "行の途中に似た文字があっても届いた記録にしない（script の表示など）"
    (is (not= :delivered (:outcome (dl/parse-run {:conclusion "success" :log (line (str "echo \"live: bundle " A " (deployment x)\""))}))))))

(defn run [id t outcome & [bundle]]
  {:id id :created t :completed (+ t 60) :conclusion (if (= outcome :not-delivered) "failure" "success")
   :event "schedule" :outcome outcome :bundle bundle :t (when bundle (+ t 60))})

(def fns {:fingerprint {A "f1" B "f2" B2 "f3"}
          :source {A "sa" B "sb" B2 "sb"}
          :changes (fn [_ _] [{:sha "sb" :subject "x (#1)" :body "" :time (* 30 D)}])
          :ancestor? (fn [a b] (if (= a b) true (= [a b] ["sa" "sb"])))})
(defn classes [runs & [f]] (mapv :class (dl/events runs (merge fns f))))

(deftest classification
  (is (= [:baseline :deployment] (classes [(run 1 100 :delivered A) (run 2 200 :already-live) (run 3 300 :not-delivered) (run 4 400 :delivered B)])))
  (is (= [:baseline :resync] (classes [(run 1 100 :delivered A) (run 2 200 :delivered A)])))
  (is (= [:baseline :no-change] (classes [(run 1 100 :delivered A) (run 2 200 :delivered B)] {:fingerprint {A "f" B "f"}})))
  (testing "判定不能の実行と、その次は比べられない"
    (is (= [:baseline :unknown :unknown] (classes [(run 1 100 :delivered A) (run 2 200 :unverified) (run 3 300 :delivered B)]))))
  (testing "同じ配布元 commit の違う配布物は rollback ではない"
    (let [ev (dl/events [(run 1 100 :delivered B) (run 2 200 :delivered B2)] fns)]
      (is (= :deployment (:class (last ev))))
      (is (nil? (:rework (last ev))))))
  (testing "古い配布元へ戻したら rollback（失敗と手当て）"
    (let [ev (dl/events [(run 1 100 :delivered A) (run 2 200 :delivered B) (run 3 800 :delivered A)] fns)]
      (is (= :rollback (:rework (last ev))))
      (is (:failed? (second ev)))
      (is (= 600 (:recovery-s (second ev)))))))

(def now (* 100 D))
(deftest windows
  (let [ok [(run 1 (* 30 D) :delivered A) (run 2 (- now D) :delivered B)]
        m (fn [runs pending] (dl/windows (dl/events runs fns) runs {:now now :pending pending}))]
    (testing "観測起点が期間より前で読み落としがなければ計測済み"
      (is (= 1 (get-in (m ok []) ["7d" :deployments])))
      (is (= :measured (get-in (m ok []) ["7d" :status :deployment-frequency]))))
    (testing "判定不能が期間内にあると 5 指標とも incomplete で値を出さない（0 にしない）"
      (let [w (get (m (conj ok (run 3 (- now 100) :unverified)) []) "7d")]
        (is (= #{:incomplete} (set (vals (:status w)))))
        (is (nil? (:deployments w)))
        (is (nil? (:lead w)))))
    (testing "まだ読んでいない実行も同じ。期間の外なら影響しない"
      (is (= #{:incomplete} (set (vals (:status (get (m ok [{:created (- now 20) :completed (- now 10)}]) "7d"))))))
      (let [w (m [(run 1 (* 30 D) :delivered A) (run 2 (- now (* 9 D)) :delivered B)] [{:created (- now (* 10 D)) :completed (- now (* 10 D))}])]
        (is (= :measured (get-in w ["7d" :status :deployment-frequency])))
        (is (= 0 (get-in w ["7d" :deployments])))
        (is (= #{:incomplete} (set (vals (:status (get w "28d"))))))))
    (testing "期間の前の未読も、期間内の記録の比べる相手でありうるなら incomplete"
      (let [st (fn [runs p] (get-in (m runs [p]) ["7d" :status :deployment-frequency]))
            at (fn [d] {:created (- now (* d D)) :completed (- now (* d D) -60)})]
        (is (= :incomplete (st ok (at 8))))
        (is (= :incomplete (st [(run 1 (* 30 D) :delivered A) (run 2 (- now D) :delivered A)] (at 8))))
        (is (= :incomplete (st [(run 1 (- now D) :delivered A)] (at 8))) "起点も")
        (is (= :measured (st [(run 1 (* 30 D) :delivered A) (run 2 (- now (* 7.5 D)) :delivered B) (run 3 (- now D) :delivered A)] (at 8))))
        (is (= :measured (st [(run 1 (* 30 D) :delivered A)] (at 8))))))
    (testing "期間の前の判定不能（台帳に固定済み）も、起点の比べる相手でありうるなら incomplete"
      (doseq [o [:unverified :log-unavailable]]
        (let [w #(get (m % []) "7d") u (run 1 (- now (* 8 D)) o)]
          (is (= #{:incomplete} (set (vals (:status (w [u (run 2 (- now D) :delivered B)]))))))
          (is (nil? (:deployments (w [u (run 2 (- now D) :delivered B)]))))
          (is (= [:measured 1] ((juxt #(get-in % [:status :deployment-frequency]) :deployments)
                                (w [u (run 2 (- now (* 7.5 D)) :delivered A) (run 3 (- now D) :delivered B)])))))))
    (testing "終了が上限の未読: 作成〜終了の間の記録も比べられない"
      (is (= :incomplete (get-in (m [(run 1 (* 30 D) :delivered A) (run 2 (- now (* 2 D)) :delivered B)]
                                    [{:created (- now (* 8 D)) :completed (- now 10)}]) ["7d" :status :deployment-frequency]))))
    (testing "配信経路なしは unobserved で値なし"
      (let [w (get (dl/windows [] [] {:now now :pending []}) "28d")]
        (is (= #{:unobserved} (set (vals (:status w)))))
        (is (nil? (:deployments w)))))))

(deftest failure-recording
  (let [runs [(run 1 (* 30 D) :delivered A) (run 2 (- now D) :delivered B)]
        w (get (dl/windows (dl/events runs fns) runs {:now now :pending [] :failure-recorded? false}) "7d")]
    (testing "失敗を記録する決まりがない製品は 3 指標が unmeasured で値なし。頻度とリードタイムは出す"
      (is (= [:measured :measured :unmeasured :unmeasured :unmeasured]
             (map (:status w) [:deployment-frequency :lead-time :change-fail-rate :recovery-time :rework-rate])))
      (is (every? nil? (map w [:failed :change-fail-ratio :rework :rework-ratio :recovery])))
      (is (= 1 (:deployments w))))))

(deftest pipeline-steps
  (let [ci {:id 9 :event "push" :head-sha "sb" :created 1010 :conclusion "success" :publish {:job "test" :started 1980 :completed 1995}
            :jobs [{:name "action" :created 1010 :started 1020 :completed 1500 :conclusion "success" :runner "self_hosted"}
                   {:name "test" :created 1501 :started 1511 :completed 2000 :conclusion "success" :runner "self_hosted"}]}
        d {:t 4000 :run {:created 3500 :job-started 3520} :published 1990 :source "sb" :change-time 400 :commit-time 1000}]
    (testing "仕様 3 の表"
      (is (= {:commit_to_merge 600 :merge_to_ci 10 :ci_queue 20 :ci_run 964 :ci_gap 1 :deploy_wait 1505 :deploy_queue 20 :deploy_run 480}
             (dl/steps d [ci]))))
    (testing "同じ SHA に失敗した実行があっても、順序によらず送った実行に帰属する"
      (let [bad (-> ci (assoc :id 8 :conclusion "failure") (assoc-in [:jobs 0 :started] 1500))]
        (is (= 20 (:ci_queue (dl/steps d [ci bad])) (:ci_queue (dl/steps d [bad ci]))))
        (is (nil? (:ci_queue (dl/steps d [bad]))))))
    (testing "送る工程がない・送信時刻がその外・候補が 2 件なら出さない"
      (doseq [cs [[(dissoc ci :publish)] [(assoc ci :publish {:job "test" :started 1991 :completed 1995})] [ci (assoc ci :id 7)]]]
        (is (= {:commit_to_merge 600 :deploy_queue 20 :deploy_run 480} (dl/steps d cs)))))
    (testing "送信の終わりは送る工程の終了（配布物の commit から push まで 20 分かかっても配備待ちにしない）"
      (let [slow (-> ci (assoc :publish {:job "test" :started 1980 :completed 3190}) (assoc-in [:jobs 1 :completed] 3200))]
        (is (= [60 2159] ((juxt :deploy_wait :ci_run) (dl/steps (assoc d :published 1990 :run {:created 3250 :job-started 3260}) [slow]))))))
    (testing "並列の job があっても、送った job の道筋だけを数える"
      (let [par (assoc ci :jobs [{:name "action" :created 1010 :started 1800 :completed 2100 :conclusion "success" :runner "self_hosted"}
                                 {:name "test" :created 1010 :started 1040 :completed 2000 :conclusion "success" :runner "self_hosted"}])]
        (is (= [30 955] ((juxt :ci_queue :ci_run) (dl/steps d [par]) )))))
    (testing "取れない step は出さない"
      (is (= {:commit_to_merge 600 :deploy_queue 20 :deploy_run 480} (dl/steps d [])))
      (is (= {:commit_to_merge 600} (dl/steps (update d :run dissoc :job-started) []))))))

(deftest incremental-search
  (let [iso #(str (java.time.Instant/ofEpochSecond %))]
    (testing "台帳が空なら決めた日から。あれば最後の時刻の 31 日前から（30 日以内の元の実行の再実行を拾う）"
      (is (= 500 (dl/search-from [] [] 500)))
      (is (= (- now (* 31 D)) (dl/search-from [{:created (- now (* 2 D))} {:created now}] [] 500)))
      (is (= (- now (* 40 D)) (dl/search-from [{:created now}] [{:created (- now (* 40 D)) :completed (- now D)}] 500))))
    (testing "5 日ずつに切り、切れ目なく・重なりなく今まで"
      (let [rs (dl/search-ranges (- now (* 31 D)) now)]
        (is (= 7 (count rs)))
        (is (= (iso (- now (* 31 D))) (ffirst rs)))
        (is (= (iso now) (second (last rs))))
        (is (every? (fn [[[_ b] [a _]]] (= 1 (- (.getEpochSecond (java.time.Instant/parse a)) (.getEpochSecond (java.time.Instant/parse b))))) (partition 2 1 rs)))))
    (testing "古い実行の再実行が未読なら、終了時刻で期間内と判断する"
      (let [runs [(run 1 (* 30 D) :delivered A) (run 2 (- now D) :delivered B)]
            w (dl/windows (dl/events runs fns) runs {:now now :pending [{:created (- now (* 9 D)) :completed (- now 10)}]})]
        (is (= #{:incomplete} (set (vals (:status (get w "7d"))))))))))

(defn job [q r & {:as o}] (merge {:name "action" :created 0 :started q :completed (+ q r) :conclusion "success" :runner "self_hosted"} o))
(defn ci-run [id event jobs & {:as o}]
  (merge {:id id :event event :created (- now 5000) :completed (- now 100) :conclusion "success"
          :jobs (mapv #(-> % (update :created + (- now 5000)) (update :started + (- now 5000)) (update :completed + (- now 5000))) jobs)} o))

(deftest critical-path
  (testing "仕様 3 の例: 並列の待ちを二重に数えない"
    (doseq [[js q r g t] [[[[0 5 10] [0 5 10]] 5 5 0 10]
                          [[[0 1 10] [10 12 20]] 3 17 0 20]
                          [[[0 0 40] [0 30 35]] 0 40 0 40]
                          [[[0 0 30] [0 30 35]] 5 30 0 35]
                          [[[0 0 10] [0 5 10]] 0 10 0 10]
                          [[[0 0 10] [0 5 11]] 1 10 0 11]
                          [[[0 0 10] [0 5 10] [10 10 20]] 0 20 0 20]
                          [[[0 0 10] [0 5 11] [11 11 20]] 1 19 0 20]
                          [[[20 21 25]] 1 4 20 25]
                          [[[0 1 10] [15 16 20]] 2 13 5 20]
                          [[[0 0 15] [10 10 25]] 0 25 0 25]
                          [[[0 4 15] [10 10 25]] 4 21 0 25]
                          [[[2 4 15] [10 10 25]] 2 21 2 25]]
            js [js (reverse js)]] ; job を読んだ順によらない
      (let [x (ci-run 1 "push" (for [[c s e] js] (job (* 60 s) (* 60 (- e s)) :created (* 60 c))))
            rows (dl/ci-rows [x] {:now now :window-s (* 7 D)})]
        (is (= (map #(* 60 %) [q r g t])
               (for [p ["queue" "run" "gap" "total"]]
                 (some #(when (and (= "ci_run_seconds" (:n %)) (some #{["phase" p]} (:labels %))) (:v %)) rows))))))))

(deftest unread-suppresses-diagnostics
  (let [ci [(ci-run 1 "push" [(job 10 100)])]
        opts {:now now :window-s (* 7 D)}
        in [{:created (- now (* 9 D)) :completed (- now 10)}]
        out [{:created (- now (* 9 D)) :completed (- now (* 8 D))}]
        names #(set (map :n %))]
    (testing "期間内に CI の未読があれば、件数・取り消し・分位点を出さない。期間外なら出す"
      (is (empty? (dl/ci-rows ci (assoc opts :pending in))))
      (is (contains? (names (dl/ci-rows ci (assoc opts :pending out))) "ci_cancelled_seconds")))
    (testing "配備の未読も同じ"
      (is (empty? (dl/deploy-run-rows [(run 1 (- now 500) :already-live)] (assoc opts :pending in))))
      (is (= 1 (count (dl/deploy-run-rows [(run 1 (- now 500) :already-live)] (assoc opts :pending out))))))
    (testing "未読の件数は 0 も出す"
      (is (= [1 0] (map :v (dl/unread-rows {:ci-pending in :deploy-pending out} opts)))))
    (testing "CI の未読があれば CI 由来の工程を出さない。incomplete なら工程を全部出さない"
      (let [s [{:merge_to_ci 1 :ci_queue 2 :ci_run 3 :ci_gap 3 :deploy_wait 4 :deploy_run 5}]
            step-names (fn [o] (set (map #(second (first (:labels %))) (dl/step-rows s o))))]
        (is (= #{"merge_to_ci" "ci_queue" "ci_run" "ci_gap" "deploy_wait" "deploy_run"} (step-names {})))
        (is (= #{"deploy_run"} (step-names {:ci-pending out})))
        (is (= #{} (step-names {:incomplete? true})))))))

(deftest ci-separation
  (let [rows (dl/ci-rows [(ci-run 1 "pull_request" [(job 10 2000)]) (ci-run 2 "push" [(job 300 1000)])
                          (ci-run 3 "pull_request" [(job 10 600 :conclusion "cancelled")] :conclusion "cancelled")] {:now now :window-s (* 7 D)})
        v (fn [m] (:v (first (filter #(= m (select-keys (into {} (:labels %)) (keys m))) rows))))
        get* (fn [n ls] (some #(when (and (= n (:n %)) (= ls (select-keys (into {} (:labels %)) (keys ls)))) (:v %)) rows))]
    (testing "queue と run を event・runner で分け、混ぜない"
      (is (= 10 (get* "ci_job_seconds" {"ci_job" "action" "event" "pr" "phase" "queue" "runner" "self_hosted" "quantile" "0.5"})))
      (is (= 2000 (get* "ci_job_seconds" {"ci_job" "action" "event" "pr" "phase" "run" "quantile" "0.5"})))
      (is (= 300 (get* "ci_job_seconds" {"ci_job" "action" "event" "main" "phase" "queue" "quantile" "0.5"}))))
    (testing "実行全体 = queue + run"
      (is (= 2010 (get* "ci_run_seconds" {"event" "pr" "phase" "total" "quantile" "0.5"})))
      (is (= 2000 (get* "ci_run_seconds" {"event" "pr" "phase" "run" "quantile" "0.5"}))))
    (testing "取り消しは別に数え、run の時間に混ぜない"
      (is (= 1 (get* "ci_runs" {"event" "pr" "conclusion" "cancelled"})))
      (is (= 600 (get* "ci_cancelled_seconds" {}))))
    (testing "対象 0 件は出さない"
      (is (nil? (get* "ci_run_seconds" {"event" "other"}))))))

(defn base [& {:as o}]
  (merge {:ci (for [i (range 3)] (ci-run i "push" [(job 10 2400)])) :deploy-runs [] :steps [] :incomplete? false :age-s 60} o))
(defn ks [f] (set (map :key f)))

;; 本番の節（仕様 8）は production.edn だけを読む。所見のない本番の結果を置いて、試遊の所見だけを見る
(def quiet-week {:deployments 0 :apps 3 :active-apps 0 :unobserved 0 :failed 0 :rework 0 :recoveries 0 :recovery [] :lead {}})
(defn production-edn [m]
  (pr-str (merge {:now quiet-week :prev quiet-week :lead {} :failed 0 :deployments 0 :reference 0 :collector 0 :checked 3 :log-gaps 0 :uncheckable []
                  :routes [] :incidents {:total 0 :deployment [] :non-deployment 0 :unconfirmed 0} :audit {}} m)))
(defn quiet-production! [root at]
  (spit (str root "/production.edn") (production-edn {:at at}))
  (spit (str root "/sites.edn") (pr-str (quiet-sites at))))

(deftest review-findings
  (testing "CI の実行が長い（queue は短い）"
    (is (= #{"ci-run:main:self_hosted"} (ks (dl/findings (base) {:now now})))))
  (testing "速い runner が多くても、遅い runner の詰まりを隠さない"
    (is (= #{"ci-run:main:self_hosted"}
           (ks (dl/findings (base :ci (concat (:ci (base)) (for [i (range 20 40)] (ci-run i "push" [(job 3 300 :runner "github")])))) {:now now})))))
  (testing "失敗 2 件でも 5% 未満なら出さない"
    (is (= #{} (ks (dl/findings (base :ci [] :deploy-runs (concat [(run 1 (- now 500) :not-delivered) (run 2 (- now 200) :not-delivered)]
                                                                   (for [i (range 3 60)] (run i (- now 900) :already-live)))) {:now now})))))
  (testing "取り消した配備は失敗に数えず、割合の分母にも入れない"
    (let [c (fn [i] (assoc (run i (- now 900) :cancelled) :conclusion "cancelled"))
          go #(dl/findings (base :ci [] :deploy-runs %) {:now now})]
      (is (= [] (go [(c 1) (c 2)])))
      (is (= ["配備の実行の失敗 2 件 / 2 件"]
             (map :text (go (into [(run 1 (- now 500) :not-delivered) (run 2 (- now 200) :not-delivered)] (map c (range 3 63)))))))
      (is (= #{"deploy-failure"} (ks (go [(assoc (run 1 (- now 500) :not-delivered) :conclusion "timed_out") (run 2 (- now 200) :not-delivered)]))))))
  (testing "3 件未満では出さない"
    (is (= #{} (ks (dl/findings (base :ci (take 2 (:ci (base)))) {:now now})))))
  (testing "queue が長いのは別の所見"
    (is (= #{"ci-queue:main:self_hosted"} (ks (dl/findings (base :ci (for [i (range 3)] (ci-run i "push" [(job 600 1000)]))) {:now now})))))
  (testing "待ちをなくしても全体が縮まない並列の job は、順によらず queue の所見にしない"
    (doseq [js [[(job 0 600) (job 300 300)] [(job 300 300) (job 0 600)] [(job 0 600) (job 300 301)]]]
      (is (= #{} (ks (dl/findings (base :ci (for [i (range 3)] (ci-run i "push" js))) {:now now}))))))
  (testing "job がない時間は実行の詰まりにしない"
    (is (= #{"ci-gap:main:self_hosted"} (ks (dl/findings (base :ci (for [i (range 3)] (ci-run i "push" [(job 1260 1500 :created 1200)]))) {:now now})))))
  (testing "CI の未読があれば配備待ちを判断しない（期間外の未読でも）"
    (is (not (contains? (ks (dl/findings (base :steps (repeat 3 {:deploy_wait 1200}) :ci-pending [{:created 0 :completed 1}]) {:now now})) "deploy-wait"))))
  (testing "配備待ち・配備の失敗・取り消し"
    (is (contains? (ks (dl/findings (base :steps (repeat 3 {:deploy_wait 1200})) {:now now})) "deploy-wait"))
    (is (not (contains? (ks (dl/findings (base :steps (repeat 3 {:deploy_wait 1199})) {:now now})) "deploy-wait")))
    (is (contains? (ks (dl/findings (base :deploy-runs [(run 1 (- now 500) :not-delivered) (run 2 (- now 200) :not-delivered)]) {:now now})) "deploy-failure"))
    (is (contains? (ks (dl/findings (base :ci (concat (:ci (base)) (for [i (range 10 13)] (ci-run i "pull_request" [(job 1 1500 :conclusion "cancelled")] :conclusion "cancelled")))) {:now now})) "ci-cancelled")))
  (testing "読めないときは 1 件の所見にし、ほかの数字で判断しない"
    (is (= #{"metrics-unreadable"} (ks (dl/findings (base :incomplete? true) {:now now}))))
    (is (= #{"metrics-unreadable"} (ks (dl/findings (base :age-s 10801) {:now now}))))
    (testing "CI の未読が直近 7 日にあれば、残りの実行だけで判断しない"
      (is (= #{"metrics-unreadable"} (ks (dl/findings (base :ci-pending [{:created (- now (* 8 D)) :completed (- now 100)}]) {:now now}))))
      (is (= #{"ci-run:main:self_hosted"} (ks (dl/findings (base :ci-pending [{:created (- now (* 8 D)) :completed (- now (* 8 D))}]) {:now now})))))))

(deftest review-triage
  (let [f [{:key "ci-run:main:self_hosted" :value 2400}]
        t (fn [fs state tickets] (dl/triage fs state tickets))]
    (testing "対応中の票があれば知らせない"
      (is (= [:tracked "BOXP-922"] ((juxt :disposition :ticket) (first (:items (t f {} {"ci-run:main:self_hosted" "BOXP-922"})))))))
    (testing "票の範囲が key と一致しなければ対応中にしない（別の runner・別の工程）"
      (doseq [k ["ci-queue:main:self_hosted" "ci-run:main:github" "ci-cancelled"]]
        (is (= :notify (:disposition (first (:items (t [{:key k :value 1}] {} {"ci-run:main:self_hosted" "BOXP-922"}))))))))
    (testing "対応表は完全一致の行だけを読み、完了した票は外す"
      (is (= {"ci-run:main:self_hosted" "BOXP-922" "deploy-wait" "BOXP-5"}
             (dl/tracking "本文 ci-cancelled → BOXP-922\n- ci-run:main:self_hosted → [[Tickets/BOXP-922|BOXP-922]]\n- deploy-wait → BOXP-5\n- ci-cancelled → BOXP-1\n" #{"BOXP-922" "BOXP-5"}))))
    (testing "読めない週は、知らせた値を消さない"
      (let [r1 (t f {} {}) un (t [{:key "metrics-unreadable" :value 1}] (:acked r1) {}) back (t f (:acked un) {})]
        (is (= :known (:disposition (first (:items back)))))))
    (testing "新しい → notify、同じ値で 2 回目 → known、1.5 倍 → notify"
      (let [r1 (t f {} {})
            r2 (t f (:acked r1) {})
            r3 (t [(assoc (first f) :value 3600)] (:acked r2) {})]
        (is (= [:notify :known :notify] (map #(:disposition (first (:items %))) [r1 r2 r3])))))
    (testing "消えて戻ったら notify"
      (let [r1 (t f {} {}) gone (t [] (:acked r1) {}) back (t f (:acked gone) {})]
        (is (= :notify (:disposition (first (:items back)))))))
    (testing "その所見だけ判定できない回は、知らせた値を消さない。判定できて当てはまらなければ消える"
      (let [slow (repeat 3 {:deploy_wait 1200})
            go (fn [state & o] (let [in (apply base :ci [] o)]
                                 (dl/triage (dl/findings in {:now now}) state {} #(dl/unjudged? in {:now now} %))))
            s (:acked (go {} :steps slow))
            back (fn [r] (map (juxt :key :disposition) (:items (go (:state r) :steps slow))))]
        (is (= [["deploy-wait" :known]] (back (go s :steps slow :ci-pending [{:created 0 :completed 1}]))))
        (is (= [["deploy-wait" :known]] (back (go s :steps (take 2 slow)))))
        (is (= [["deploy-wait" :notify]] (back (go s :steps (repeat 3 {:deploy_wait 60})))))))
    (testing "CI の所見も、観測が 3 件未満なら消さない"
      (let [go (fn [state ci] (let [in (base :ci ci)] (dl/triage (dl/findings in {:now now}) state {} #(dl/unjudged? in {:now now} %))))
            ci (:ci (base)) s (:acked (go {} ci))
            d (fn [r] (map :disposition (:items (go (:state r) ci))))]
        (is (= [:known] (d (go s (take 2 ci)))))
        (is (= [:known] (d (go s []))))
        (is (= [:notify] (d (go s (for [i (range 3)] (ci-run i "push" [(job 10 60)]))))))))
    (testing "票が終わっても残っていれば 1 回知らせる"
      (let [r1 (t f {} {"ci-run:main:self_hosted" "BOXP-922"}) r2 (t f (:acked r1) {})]
        (is (= :notify (:disposition (first (:items r2)))))))))

(deftest review-notify-until-acked
  (let [f (fn [k v] {:key k :value v}) d #(into {} (map (juxt :key :disposition) (:items %)))]
    (testing "ack するまで notify のまま"
      (is (= {"a" :notify} (d (dl/triage [(f "a" 10)] (:state (dl/triage [(f "a" 10)] {} {})) {})))))
    (testing "悪化の notify も ack するまで残る（前に知らせた値は消さない）"
      (let [s10 (:acked (dl/triage [(f "a" 10)] {} {})) r (dl/triage [(f "a" 15)] s10 {})]
        (is (= s10 (:state r)))
        (is (= {"a" :notify} (d (dl/triage [(f "a" 15)] (:state r) {}))))
        (is (= {"a" :known} (d (dl/triage [(f "a" 15)] (:acked r) {}))))))
    (testing "消えたことはその場で残る"
      (let [s (:acked (dl/triage [(f "x" 10)] {} {})) r (dl/triage [(f "y" 1)] s {})]
        (is (= {"x" :notify "y" :notify} (d (dl/triage [(f "x" 10) (f "y" 1)] (:state r) {}))))))))

(deftest review-command
  (let [tmp (str (fs/create-temp-dir)) script (str (fs/path root "argoproj/codex-workspace/delivery-metrics/delivery_metrics.bb"))
        go (fn [& args] (let [r @(p/process (concat ["bb" script "review"] args)
                                            {:out :string :err :string :extra-env {"DELIVERY_ROOT" (str tmp "/d") "DELIVERY_PROM" (str tmp "/d.prom") "CODEX_TASK_BOARD_VAULT" (str tmp "/v")}})]
                          (assoc r :json (when (and (zero? (:exit r)) (str/starts-with? (:out r) "{")) (json/parse-string (:out r) true)))))
        keys* #(map :key (:notify (:json %)))]
    (try
      (fs/create-dirs (str tmp "/d"))
      (quiet-production! (str tmp "/d") (quot (System/currentTimeMillis) 1000))
      (testing "初回の収集が失敗して結果がなくても、読めない所見を記録と出力に出す"
        (let [r1 (go) r2 (go)]
          (is (= ["metrics-unreadable"] (keys* r1)) (:err r1))
          (is (str/includes? (slurp (:report (:json r1))) "metrics-unreadable"))
          (testing "ack の前の再実行は同じ notify" (is (= (keys* r1) (keys* r2))))
          (testing "dry-run は何も残さない" (is (= ["metrics-unreadable"] (keys* (go "--dry-run")))))
          (testing "違う ack は残さない" (is (not= 0 (:exit (go "--ack" "bogus")))) (is (= (keys* r1) (keys* (go)))))
          (testing "ack の後は known"
            (is (= 0 (:exit (go "--ack" (:ack (:json r2))))))
            (is (= [[] nil] ((juxt keys* #(:ack (:json %))) (go)))))))
      (finally (fs/delete-tree tmp)))))

(deftest production-from-facts
  ;; app x: 8 日前 r0（比べる相手）、2 日前 r1、1 日前 r2。どれも中身が違う → 今週の配備 2 件
  (let [t (* 100 D) r (fn [i] (apply str (repeat 40 (str i))))
        s (fn [d i] {:app "x" :t (- t (* d D)) :revisions [(r i)]})
        src [{:repo "https://github.com/boxp/lolice.git" :path "argoproj/x"}]
        c {:deployments 2 :excluded 0 :failed 0 :rework 0 :recoveries 0 :origin (* 10 D) :lead-p50 600.0}
        facts {:t t :now {:last-success t :argo-apps #{"x"} :windows {"7d" {"x" c}}}
               :prev {:last-success (- t (* 7 D)) :windows {"7d" {"x" (assoc c :deployments 1)}}}
               :logs [(s 8 0) (s 2 1) (s 1 2)] :history [(s 1 2)] :sources {"x" src} :incidents [] :routes [] :undeclared []
               :git {:tree (fn [rev _] rev) :ancestor? (constantly false)
                     :changes (fn [_ to _] (let [at (if (= to (r 1)) (- t (* 2 D)) (- t D))] [{:sha to :subject "feat: x (#7)" :body "" :time (- at 600) :commit-time (- at 60)}]))}}
        off (fn [f] (into {} (for [[k {:keys [value]}] (:audit (dm/production f)) :when (pos? value)] [k value])))]
    (testing "食い違いがなければすべて 0。前週比・リードタイムが出る"
      (let [p (dm/production facts)]
        (is (= {} (off facts)))
        (is (= [2 1] [(get-in p [:now :deployments]) (get-in p [:prev :deployments])]))
        (is (= {:n 2 :p50 600 :p90 600} (get-in p [:now :lead :pr])))
        (is (str/includes? (dm/production-report p) "| 配備数 | 2 | 1 |"))))
    (testing "値のない app がある週は、指標ごとに欠けを出し、全部なければ値なし（0 と書かない）"
      (let [p (fn [m] (dm/production-report (dm/production (update-in facts [:now :windows "7d" "x"] merge m))))
            some-missing (dm/production-report (dm/production (assoc-in facts [:now :windows "7d" "y"] {:deployments 4 :excluded 0 :failed nil :rework nil :recoveries nil :origin (* 10 D)})))
            none (p {:failed nil :rework nil :recoveries nil})]
        (is (str/includes? some-missing "見えたものだけ） | 0 / 2（値なし 1 app を除く） | 0 / 1 |"))
        (is (str/includes? some-missing "| 手直しの配備 | 0（値なし 1 app を除く） | 0 |"))
        (is (str/includes? some-missing "照合できない app（0 件ではない）: y。") "同期の数も食い違う app（y）でも、失敗・復旧の値がないことは名前で出す")
        (is (str/includes? none "照合できない app（0 件ではない）: x。"))
        (is (str/includes? none "見えたものだけ） | 値なし | 0 / 1 |"))
        (is (str/includes? none "| 手直しの配備 | 値なし | 0 |"))
        (is (not (str/includes? none "\\n")) "改行が文字のまま出ない")
        (is (str/includes? none "中央値） | 値なし | 対象なし |"))))
    (testing "別の再同期と区別できない記録は audit:time に出し、件数は照合不能にする"
      (let [f (assoc facts :history [{:app "x" :t (- t D -3600) :revisions [(r 2)]}])]
        (is (= {"audit:time" 1} (off f)))
        (is (= ["x"] (:uncheckable (dm/production f))))))
    (testing "誤りを 1 つ入れると、その key だけが出る"
      (is (= {"audit:sync-missing" 1} (off (assoc-in facts [:now :windows "7d" "x" :deployments] 1))))
      (is (= {"audit:sync-extra" 1} (off (assoc-in facts [:now :windows "7d" "x" :deployments] 3))))
      (is (= {"audit:app-missing" 1} (off (update-in facts [:now :argo-apps] conj "y"))))
      (is (= {"audit:time" 1} (off (assoc facts :history [(update (s 1 2) :t - 3600)]))))
      (is (= {"audit:route-undeclared" 1} (off (assoc facts :undeclared [["boxp/arch" "deploy-new.yml"]])))))
    (testing "止まった収集器の値では判断しない"
      (is (thrown? clojure.lang.ExceptionInfo (dm/production (assoc-in facts [:now :last-success] (- t 10900))))))))

(deftest prod-git-rereads-blob
  (testing "中身の取得に 1 回失敗しても、同じ収集の中で回復すれば読み直す。取れた中身は覚える"
    (let [answers (atom [nil "resources: []"]) calls (atom 0)]
      (with-redefs [dm/read-edn (fn [_ d] d)
                    dm/git-ok (fn [& _] (swap! calls inc) (let [[a] @answers] (swap! answers #(vec (rest %))) a))
                    lolice.dora/read-files (fn [{:keys [blob]} & _] (blob "b1"))]
        (let [read (:read-files (dm/prod-git "x"))]
          (is (nil? (read "r1" "p" "a")))
          (is (= "resources: []" (read "r1" "p" "a")))
          (is (= "resources: []" (read "r2" "p" "a")) "同じ中身は問い直さない")
          (is (= 2 @calls)))))))

(deftest review-production-section
  (let [tmp (str (fs/create-temp-dir)) script (str (fs/path root "argoproj/codex-workspace/delivery-metrics/delivery_metrics.bb"))
        t (quot (System/currentTimeMillis) 1000)
        today (str (.toLocalDate (.atZone (java.time.Instant/ofEpochSecond t) (java.time.ZoneId/of "Asia/Tokyo"))))
        ago #(str (.minusDays (java.time.LocalDate/parse today) %))
        go (fn [& args] (let [r @(p/process (concat ["bb" script "review"] args)
                                            {:out :string :err :string :extra-env {"DELIVERY_ROOT" (str tmp "/d") "DELIVERY_PROM" (str tmp "/d.prom") "CODEX_TASK_BOARD_VAULT" (str tmp "/v")}})]
                          (assoc r :json (when (str/starts-with? (:out r) "{") (json/parse-string (:out r) true)))))
        prod! (fn [m] (spit (str tmp "/d/production.edn")
                            (production-edn (merge {:at t :now (assoc quiet-week :deployments 10) :prev (assoc quiet-week :deployments 7)
                                                    :audit {"audit:sync-missing" {:value 1 :text "x"}}} m))))
        ks (fn [r] (set (map (juxt :key :disposition) (:items (:json r)))))
        body (fn [r] (slurp (:report (:json r))))]
    (try
      (fs/create-dirs (str tmp "/d")) (fs/create-dirs (str tmp "/v/Tickets")) (fs/create-dirs (str tmp "/v/Projects/lolice-dora-metrics"))
      (spit (str tmp "/d/review-input.edn") (pr-str {:last-success t :steps [] :windows (dl/windows [] [] {:now t :pending []}) :ci [] :deploy-runs [] :ci-pending []}))
      (spit (str tmp "/d/sites.edn") (pr-str (quiet-sites t)))
      (testing "照合の食い違いは notify、前週比は同じ記録の本番の節に出る"
        (prod! {})
        (let [r (go)]
          (is (= #{["audit:sync-missing" "notify"]} (ks r)) (:err r))
          (is (str/includes? (body r) "| 配備数 | 10 | 7 |"))
          (is (= 0 (:exit (go "--ack" (:ack (:json r))))))))
      (testing "読めない回: 値を 0 と書かず、知らせた所見も消さない"
        (doseq [f [#(prod! {:unreadable "Loki"}) #(prod! {:at (- t 10900)}) #(fs/delete (str tmp "/d/production.edn"))]]
          (f)
          (let [r (go)]
            (is (= #{["prod-unreadable" "notify"]} (ks r)))
            (is (str/includes? (body r) "値なし（0 ではない）"))
            (is (not (str/includes? (body r) "| 配備数 |")))))
        (prod! {})
        (is (= #{["audit:sync-missing" "known"]} (ks (go)))))
      (testing "対応中の票があれば tracked、完了して 7 日後に測り直す"
        (spit (str tmp "/v/Projects/lolice-dora-metrics/tracking.md") (str "- audit:sync-missing → [[Tickets/BOXP-9|BOXP-9]]（起点 " (ago 14) " 値 5）\n"))
        (spit (str tmp "/v/Tickets/BOXP-9.md") "---\nstatus: in-progress\nclosed:\n---\n")
        (is (= #{["audit:sync-missing" "tracked"]} (ks (go))))
        (spit (str tmp "/v/Tickets/BOXP-9.md") (str "---\nstatus: done\nclosed: " (ago 7) "\n---\n"))
        (is (= ["improved"] (map :verdict (:effects (:json (go))))) "5 → 1")
        (prod! {:unreadable "Loki"})
        (is (= ["undecided"] (map :verdict (:effects (:json (go))))) "読めない回を改善と書かない"))
      (finally (fs/delete-tree tmp)))))

(deftest review-keeps-acked-value-when-unjudged
  (let [tmp (str (fs/create-temp-dir)) script (str (fs/path root "argoproj/codex-workspace/delivery-metrics/delivery_metrics.bb"))
        t (quot (System/currentTimeMillis) 1000)
        go (fn [& args] @(p/process (concat ["bb" script "review"] args)
                                    {:out :string :err :string :extra-env {"DELIVERY_ROOT" (str tmp "/d") "DELIVERY_PROM" (str tmp "/d.prom") "CODEX_TASK_BOARD_VAULT" (str tmp "/v")}}))
        review (fn [ci-pending]
                 (spit (str tmp "/d/review-input.edn") (pr-str {:last-success t :steps (repeat 3 {:deploy_wait 1200 :user/t (- t 100)})
                                                                :windows (dl/windows [] [] {:now t :pending []}) :ci [] :deploy-runs [] :ci-pending ci-pending}))
                 (json/parse-string (:out (go)) true))]
    (try
      (fs/create-dirs (str tmp "/d"))
      (quiet-production! (str tmp "/d") t)
      (let [r (review [])]
        (is (= ["deploy-wait"] (map :key (:notify r))))
        (is (= 0 (:exit (go "--ack" (:ack r))))))
      (is (= [] (:items (review [{:created 0 :completed 1}]))))
      (is (= [["deploy-wait" "known"]] (map (juxt :key :disposition) (:items (review [])))))
      (finally (fs/delete-tree tmp)))))

(deftest review-reads-one-collection
  (let [tmp (str (fs/create-temp-dir)) script (str (fs/path root "argoproj/codex-workspace/delivery-metrics/delivery_metrics.bb"))
        t (quot (System/currentTimeMillis) 1000)
        slow (for [i (range 3)] {:id i :attempt 1 :event "push" :conclusion "success" :created (- t 5000) :completed (- t 2600)
                                 :jobs [{:name "action" :created (- t 5000) :started (- t 4990) :completed (- t 2600) :conclusion "success" :runner "self_hosted"}]})
        collect (fn [ci ci-pending at]
                  (with-redefs [dm/root (str tmp "/d") dm/prom-file (str tmp "/d.prom") dm/now (constantly at)
                                dm/sync-runs! (fn [n & _] (if (= n "ci-runs.edn") [ci ci-pending] [[(run 1 (- at 100) :delivered A)] []]))
                                dm/mirror! (constantly "x") dm/load-bundles (constantly {}) dm/source-git (constantly {})
                                dm/pr-exposition (constantly "")]
                    (with-out-str (dm/collect!))))
        review (fn [] (let [r @(p/process ["bb" script "review" "--dry-run"]
                                          {:out :string :err :string :extra-env {"DELIVERY_ROOT" (str tmp "/d") "DELIVERY_PROM" (str tmp "/d.prom") "CODEX_TASK_BOARD_VAULT" (str tmp "/v")}})]
                        (set (map :key (:items (json/parse-string (:out r) true))))))]
    (try
      (fs/create-dirs (str tmp "/d"))
      (quiet-production! (str tmp "/d") t)
      (testing "収集が終わった結果を読む"
        (collect slow [] t)
        (is (= #{"ci-run:main:self_hosted"} (review))))
      (testing "収集の途中で台帳が先に進んでも、前の収集の結果だけで判断する"
        (collect [] [] t)
        (spit (str tmp "/d/ci-runs.edn") (pr-str (into {} (map (juxt (juxt :id :attempt) identity)) slow)))
        (is (= #{} (review))))
      (testing "収集が終われば、新しい未読で読めないと判断する"
        (collect slow [{:created (- t 5000) :completed (- t 100)}] t)
        (is (= #{"metrics-unreadable"} (review))))
      (testing "metrics の出力に失敗した収集の結果は使わない"
        (collect [] [] t)
        (is (thrown? Exception (with-redefs [dm/exposition (fn [& _] (throw (ex-info "read-only" {})))] (collect slow [] t))))
        (is (= #{} (review))))
      (testing "止まった収集は古いと判断する"
        (collect slow [] (- t 10900))
        (is (= #{"metrics-unreadable"} (review))))
      (finally (fs/delete-tree tmp)))))

(defn gh-run [attempt status]
  {:id 7 :run_attempt attempt :status status :conclusion "success" :event "push" :head_sha "s"
   :created_at "2026-12-01T00:00:00Z" :run_started_at "2026-12-01T00:00:00Z" :updated_at "2026-12-01T01:00:00Z"})

(deftest attempts-are-read-one-by-one
  (let [tmp (str (fs/create-temp-dir)) meta-ok (atom true)
        go (fn [latest bad]
             (with-redefs [dm/root tmp
                           dm/list-runs (fn [& _] [latest])
                           dm/now (fn [] (.getEpochSecond (java.time.Instant/parse "2026-12-01T02:00:00Z")))
                           dm/gh (fn [path] (if @meta-ok (gh-run (parse-long (second (re-find #"attempts/(\d+)$" path))) "completed") (throw (ex-info "502" {}))))]
               (binding [*err* (java.io.StringWriter.)]
                 (let [[l p] (dm/sync-runs! "x.edn" "r" "w" (fn [a] (if (bad (:run_attempt a)) (throw (ex-info "502" {})) (dm/attempt-base a))))]
                   [(set (map :attempt l)) (count p)]))))]
    (try
      (with-redefs [dm/product (assoc dm/product :since "2026-11-30T00:00:00Z")
                    dl/search-ranges (fn [& _] [[:a :b]])]
        (testing "attempt 1 が未読で attempt 2 を保存しても、attempt 1 は未読のまま"
          (is (= [#{2} 1] (go (gh-run 2 "completed") #{1})))
          (is (= [#{2} 1] (go (gh-run 2 "completed") #{1}))))
        (testing "attempt 3 が進行中でも、終わった attempt 1 の未読は消えない"
          (is (= [#{2} 1] (go (gh-run 3 "in_progress") #{1}))))
        (testing "attempt の情報が取れなくても未読として残す"
          (reset! meta-ok false)
          (is (= [#{2} 1] (go (gh-run 2 "completed") #{})))
          (reset! meta-ok true))
        (testing "次に読めたら台帳に入り、未読が消える"
          (is (= [#{1 2} 0] (go (gh-run 2 "completed") #{})))))
      (finally (fs/delete-tree tmp)))))

(deftest deploy-log-per-job
  (let [live (line (str "live: bundle " A " (deployment 1-2)"))
        ended (.getEpochSecond (java.time.Instant/parse "2026-12-01T01:00:00Z"))
        go (fn [conclusion jobs logs & [at]]
             (with-redefs [dm/now (constantly (or at (+ ended 60)))
                           dm/raw-jobs (fn [& _] (for [[id steps] jobs] {:id id :name "deploy" :conclusion conclusion :steps steps :labels [] :started_at "2026-12-01T00:00:10Z" :completed_at "2026-12-01T01:00:00Z"}))
                           dm/gh-bytes (fn [path & _] (let [l (get logs (parse-long (second (re-find #"jobs/(\d+)/logs$" path))) :missing)] (if (string? l) (.getBytes ^String l "UTF-8") l)))]
               (try (:outcome (dm/read-deploy (assoc (gh-run 1 "completed") :conclusion conclusion)))
                    (catch clojure.lang.ExceptionInfo _ :unread))))
        st [{:name "x" :conclusion "success"}]]
    (is (= :delivered (go "success" {1 st} {1 live})))
    (testing "工程を動かした job のログが空・404、成功したのに job やログがないなら未読のまま（次に読み直す）"
      (doseq [at [nil (+ ended (* 31 D))]]
        (is (= [:unread :unread :unread :unread :unread :unread]
               [(go "success" {1 st} {1 ""} at) (go "failure" {1 st} {1 ""} at) (go "failure" {1 st} {} at)
                (go "failure" {1 st 2 st} {1 (line "npm error")} at) (go "success" {} {} at) (go "success" {1 []} {} at)])))
      (is (= :delivered (go "success" {1 st} {1 live}))))
    (testing "終了から 31 日を過ぎても取れない・期限切れ（410）なら判定不能に固定する"
      (is (= :log-unavailable (go "success" {1 st} {1 ""} (+ ended (* 31 D) 1))))
      (is (= :log-unavailable (go "success" {1 []} {} (+ ended (* 31 D) 1))))
      (is (= :log-unavailable (go "failure" {1 st} {1 :gone}))))
    (testing "ログがそろっていて決まった行がなければ、読み直さず判定不能"
      (is (= :log-unavailable (go "success" {1 st} {1 (line "something else")}))))
    (testing "読めた job に live の行があれば届いた"
      (is (= :delivered (go "success" {1 st 2 st} {1 live}))))
    (testing "工程を動かしていない job にはログを求めない"
      (is (= :cancelled (go "cancelled" {1 []} {}))))))

(deftest ci-jobs-must-be-complete
  (let [ended (.getEpochSecond (java.time.Instant/parse "2026-12-01T01:00:00Z"))
        j {:name "test" :conclusion "success" :labels [] :created_at "2026-12-01T00:00:00Z" :started_at "2026-12-01T00:00:10Z"}
        ;; 31 日の決まりがあるので、時計はいつも止める（本物の時計のままだと、試験の日付から 31 日で落ちる。BOXP-1536）
        go (fn [at] (for [js [[] [j] [(assoc j :completed_at "2026-12-01T01:00:00Z")]]]
                      (with-redefs [dm/now (constantly at) dm/raw-jobs (constantly js)]
                        (try (count (:jobs (dm/read-ci (gh-run 1 "completed")))) (catch clojure.lang.ExceptionInfo _ :unread)))))]
    (testing "成功したのに job がない・終了時刻のない job があるなら、31 日までは未読"
      (is (= [:unread :unread 1] (go (+ ended 60)) (go (+ ended (* 31 D))))))
    (testing "終了から 31 日を過ぎたら、あるもので固定する"
      (is (= [0 0 1] (go (+ ended (* 31 D) 1)))))))

(deftest exposition-has-no-private-text
  (let [text (dl/render-rows [{:n "ci_runs" :labels [["app" "hitohako-gbc"] ["event" "pr"]] :v 3}])]
    (is (str/includes? text "# TYPE delivery_diag_ci_runs gauge\ndelivery_diag_ci_runs{app=\"hitohako-gbc\",event=\"pr\"} 3\n"))))

;; ---- BOXP-1211: PR の必須チェックの完了時間（仕様 7） ----

(def M 60)
(defn pj
  "job: 名前・作成・開始・終了（分）・結果"
  [n c s e & [concl]] {:name n :created (* c M) :started (* s M) :completed (* e M) :conclusion (or concl "success")})

(deftest pr-required-checks
  (testing "仕様 7 の 1: ruleset の required_status_checks を合わせる"
    (is (= #{"gitleaks" "status-check" "argocd-prune-guard"}
           (dl/required-checks [{:type "deletion"}
                                {:type "required_status_checks" :parameters {:required_status_checks [{:context "gitleaks"} {:context "status-check"}]}}
                                {:type "required_status_checks" :parameters {:required_status_checks [{:context "status-check"} {:context "argocd-prune-guard"}]}}])))
    (is (= #{} (dl/required-checks [{:type "pull_request"}])))))

(deftest pr-check-outcome
  (let [req #{"gitleaks" "status-check"}
        gl {:id 1 :conclusion "success" :jobs [(pj "gitleaks" 0 1 2)]}
        cs {:id 2 :conclusion "success" :jobs [(pj "detect" 0 0 1) (pj "chainsaw" 1 6 10) (pj "status-check" 10 10 11)]}]
    (testing "仕様 7 の 4 の例: total 11・queue 5・run 6・gap 0"
      (is (= {:outcome :passed :t (* 11 M) :total (* 11 M) :queue (* 5 M) :run (* 6 M) :gap 0}
             (dl/pr-check {:start 0 :required req :runs [gl cs] :base-main? true}))))
    (testing "必須 job が skipped だけでも合格で、skipped になった時刻が完了"
      (is (= {:outcome :passed :t (* 3 M) :total (* 3 M) :queue 0 :run (* 3 M) :gap 0}
             (dl/pr-check {:start 0 :required #{"status-check"}
                           :runs [{:id 1 :conclusion "success" :jobs [(pj "test" 0 0 3) (pj "status-check" 3 3 3 "skipped")]}]}))))
    (testing "neutral も合格"
      (is (= :passed (:outcome (dl/pr-check {:start 0 :required #{"gitleaks"} :runs [(assoc-in gl [:jobs 0 :conclusion] "neutral")]})))))
    (testing "取り消しは失敗より先（次の push で取り消され、status-check が failure でも cancelled）"
      (is (= :cancelled (:outcome (dl/pr-check {:start 0 :required req :runs [gl (-> cs (assoc :conclusion "cancelled") (assoc-in [:jobs 2 :conclusion] "failure"))]}))))
      (is (= :cancelled (:outcome (dl/pr-check {:start 0 :required req :runs [gl (assoc-in cs [:jobs 2 :conclusion] "cancelled")]})))))
    (testing "ほかは failed で、時間を出さない"
      (doseq [c ["failure" "timed_out" "action_required" "startup_failure"]]
        (is (= {:outcome :failed :t (* 11 M)} (dl/pr-check {:start 0 :required req :runs [gl (assoc-in cs [:jobs 2 :conclusion] c)]})))))
    (testing "後から来た実行（edited など）の同じ名前の job は使わない"
      (is (= :passed (:outcome (dl/pr-check {:start 0 :required req :runs [gl cs {:id 3 :conclusion "failure" :jobs [(pj "gitleaks" 30 30 31 "failure")]}]})))))
    (testing "必須チェックがない: main 向けの PR なら missing、そうでなければ excluded。時刻は実行の最後"
      (is (= {:outcome :missing :t (* 2 M)} (dl/pr-check {:start 0 :required req :runs [gl] :base-main? true :updated (* 2 M)})))
      (is (= {:outcome :excluded :t (* 2 M)} (dl/pr-check {:start 0 :required req :runs [gl] :base-main? false :updated (* 2 M)}))))
    (testing "必須 job を含む実行の job だけで分ける（別の workflow の job は道筋に入れない）"
      (is (= {:outcome :passed :t (* 10 M) :total (* 10 M) :queue (* 9 M) :run M :gap 0}
             (dl/pr-check {:start 0 :required #{"status-check"}
                           :runs [{:id 1 :conclusion "success" :jobs [(pj "lint" 0 0 9)]}
                                  {:id 2 :conclusion "success" :jobs [(pj "status-check" 0 9 10)]}]}))))))

(deftest pr-check-readiness
  (let [now (* 100 M) r {:status "completed" :attempt 1 :created (* 80 M)}]
    (testing "仕様 7 の 3: 実行が attempt 1 を終え、最初の実行から 10 分たってから判定"
      (is (dl/pr-ready? [r (assoc r :created (* 85 M))] now))
      (is (not (dl/pr-ready? [r (assoc r :status "in_progress")] now)))
      (is (dl/pr-ready? [r (assoc r :status "in_progress" :attempt 2)] now))
      (is (not (dl/pr-ready? [(assoc r :created (* 95 M))] now))))))

(deftest pr-check-rows
  (let [now (* 30 D)
        e (fn [o t & [total actor]] (cond-> {:repo "boxp/lolice" :actor (or actor "user") :outcome o :t t}
                                      total (assoc :total total :queue 0 :run total :gap 0)))
        rows (fn [es & [o]] (set (map (juxt :n :labels :v) (dl/pr-check-rows es (merge {:now now :window-s (* 7 D) :unread [] :since {"boxp/lolice" 0}} o)))))
        es [(e :passed (- now 10) (* 10 M)) (e :passed (- now 20) (* 20 M) "bot") (e :passed (- now 30) (* 30 M))
            (e :cancelled (- now 40)) (e :cancelled (- now 50)) (e :missing (- now 60)) (e :passed (- now (* 8 D)) (* 99 M))]
        r (rows es)]
    (testing "仕様 7 の 6 の例: 件数は結果別、時間は passed だけ（期間外は入れない）"
      (is (contains? r ["pr_check_heads" [["repo" "boxp/lolice"] ["actor" "all"] ["outcome" "passed"]] 3]))
      (is (contains? r ["pr_check_heads" [["repo" "boxp/lolice"] ["actor" "all"] ["outcome" "cancelled"]] 2]))
      (is (contains? r ["pr_check_heads" [["repo" "boxp/lolice"] ["actor" "all"] ["outcome" "missing"]] 1]))
      (is (contains? r ["pr_check_seconds" [["repo" "boxp/lolice"] ["actor" "all"] ["phase" "total"] ["quantile" "0.5"]] (* 20 M)]))
      (is (contains? r ["pr_check_seconds" [["repo" "boxp/lolice"] ["actor" "all"] ["phase" "total"] ["quantile" "0.9"]] (* 30 M)]))
      (is (contains? r ["pr_check_heads" [["repo" "boxp/lolice"] ["actor" "bot"] ["outcome" "passed"]] 1]))
      (is (contains? r ["pr_check_heads" [["repo" "boxp/lolice"] ["actor" "user"] ["outcome" "passed"]] 2]))
      (is (contains? r ["pr_check_unread_heads" [["repo" "boxp/lolice"]] 0])))
    (testing "passed 0 件なら時間は出さない（0 秒にしない）"
      (let [r (rows [(e :cancelled (- now 40)) (e :cancelled (- now 50))])]
        (is (contains? r ["pr_check_heads" [["repo" "boxp/lolice"] ["actor" "all"] ["outcome" "cancelled"]] 2]))
        (is (not-any? #(= "pr_check_seconds" (first %)) r))))
    (testing "仕様 7 の 5: 期間内に未読があれば件数・時間を出さず、未読の件数だけ"
      (is (= #{["pr_check_unread_heads" [["repo" "boxp/lolice"]] 1]}
             (rows es {:unread [{:repo "boxp/lolice" :completed (- now 5)}]})))
      (is (contains? (rows es {:unread [{:repo "boxp/lolice" :completed (- now (* 8 D))}]})
                     ["pr_check_heads" [["repo" "boxp/lolice"] ["actor" "all"] ["outcome" "passed"]] 3])))
    (testing "仕様 7 の 6: 収集を始める前を含む期間は出さない"
      (is (= #{} (rows es {:since {"boxp/lolice" (- now D)}}))))
    (testing "対象の repo は記録 0 件でも未読 0 を出す"
      (is (= #{["pr_check_unread_heads" [["repo" "boxp/arch"]] 0]} (rows [] {:since {"boxp/arch" 0}}))))))

(defn pr-run [id sha path created & [o]]
  (merge {:id id :head_sha sha :path path :status "completed" :conclusion "success" :run_attempt 1
          :created_at created :updated_at created :actor {:login "boxp"}} o))

(deftest pr-collect
  (let [tmp (str (fs/create-temp-dir))
        t (.getEpochSecond (java.time.Instant/parse "2026-12-12T12:00:00Z"))
        calls (atom [])
        jobs {1 [{:name "gitleaks" :conclusion "success" :created_at "2026-12-12T10:00:00Z" :started_at "2026-12-12T10:00:10Z" :completed_at "2026-12-12T10:01:00Z"}]
              2 [{:name "lint" :conclusion "success" :created_at "2026-12-12T10:00:00Z" :started_at "2026-12-12T10:00:10Z" :completed_at "2026-12-12T10:05:00Z"}]
              3 [{:name "gitleaks" :conclusion "success" :created_at "2026-12-12T11:00:00Z" :started_at "2026-12-12T11:00:10Z" :completed_at "2026-12-12T11:01:00Z"}]
              4 [{:name "lint" :conclusion "success" :created_at "2026-12-12T11:00:00Z" :started_at "2026-12-12T11:00:10Z" :completed_at "2026-12-12T11:05:00Z"}]
              5 [{:name "lint" :conclusion "success" :created_at "2026-12-12T11:00:00Z" :started_at "2026-12-12T11:00:10Z" :completed_at "2026-12-12T11:05:00Z"}]}
        runs [(pr-run 1 "s1" "gl.yml" "2026-12-12T10:00:00Z") (pr-run 2 "s1" "lint.yml" "2026-12-12T10:00:00Z")
              (pr-run 3 "s2" "gl.yml" "2026-12-12T11:00:00Z" {:actor {:login "renovate[bot]"}}) (pr-run 4 "s2" "lint.yml" "2026-12-12T11:00:00Z" {:actor {:login "renovate[bot]"}})
              (pr-run 5 "s3" "lint.yml" "2026-12-12T10:30:00Z")
              (pr-run 6 "s4" "gl.yml" "2026-12-12T11:55:00Z" {:status "in_progress"})]
        go (fn [budget & [{:keys [base remaining] :or {base "main" remaining 5000}}]]
             (reset! calls [])
             (with-redefs [dm/root tmp
                           dm/now (constantly t)
                           dm/list-pr-runs (fn [& _] runs)
                           dm/rate-remaining (constantly remaining)
                           dm/raw-jobs (fn [_ id _] (swap! calls conj id) (get jobs id))
                           dm/gh (fn [path] (cond (str/includes? path "/rules/") [{:type "required_status_checks" :parameters {:required_status_checks [{:context "gitleaks"}]}}]
                                                  (str/includes? path "/pulls") (do (swap! calls conj :pulls) [{:base {:ref base}}])
                                                  :else (throw (ex-info "unexpected" {:path path}))))]
               (binding [*err* (java.io.StringWriter.)]
                 (dm/sync-pr-repo! "boxp/lolice" {:budget (atom budget)}))))]
    (try
      (testing "読み上限で読まなかった commit は未読、進行中は数えない"
        (let [{:keys [entries unread]} (go 1)]
          (is (= 1 (count entries)))
          (is (= 2 (count unread)))))
      (testing "残りを読む。必須 job を含んだ workflow だけ jobs を読み、見つからない commit だけ残りも読む"
        (let [{:keys [entries unread]} (go 10)]
          (is (= 0 (count unread)))
          (is (= {"user" :passed "bot" :passed} (into {} (for [e entries :when (= :passed (:outcome e))] [(:actor e) (:outcome e)]))))
          (is (= [:missing] (map :outcome (filter #(= :missing (:outcome %)) entries))))
          (is (not (some #{4} @calls)) "s2 の lint.yml は読まない")
          (is (some #{5} @calls) "s3 は必須がないので残りも読む")
          (is (some #{:pulls} @calls))))
      (testing "判定済みの commit は読み直さない"
        (go 10)
        (is (= [] @calls)))
      (finally (fs/delete-tree tmp)))
    (let [tmp (str (fs/create-temp-dir))]
      (try
        (testing "REST の残りが 1000 未満なら読まず、全部未読"
          (with-redefs [dm/root tmp dm/now (constantly t) dm/list-pr-runs (fn [& _] runs) dm/rate-remaining (constantly 999)
                        dm/raw-jobs (fn [& _] (throw (ex-info "should not read" {})))
                        dm/gh (fn [_] [{:type "required_status_checks" :parameters {:required_status_checks [{:context "gitleaks"}]}}])]
            (is (= 3 (count (:unread (dm/sync-pr-repo! "boxp/lolice" {:budget (atom 150)})))))))
        (finally (fs/delete-tree tmp))))))

(deftest pr-collect-failure-keeps-existing
  (testing "仕様 7 の 8: PR の収集が失敗しても、PR の行は collect_ok 0 で出し、ほかは止めない"
    (let [tmp (str (fs/create-temp-dir))]
      (try
        (with-redefs [dm/root tmp dm/now (constantly (* 40 D))
                      dm/sync-pr-repo! (fn [& _] (throw (ex-info "rate limited" {})))]
          (binding [*err* (java.io.StringWriter.)]
            (let [text (dm/pr-exposition (* 40 D))]
              (is (str/includes? text "delivery_diag_pr_check_collect_ok 0\n")))))
        (finally (fs/delete-tree tmp))))))

(deftest pr-budget-per-repo
  (testing "仕様 7 の 7: 読み上限 150 は repo ごとに 75 ずつ（先の repo が使い切っても後の repo は読める）"
    (let [tmp (str (fs/create-temp-dir)) seen (atom [])]
      (try
        (with-redefs [dm/root tmp dm/now (constantly (* 40 D))
                      dm/sync-pr-repo! (fn [repo {:keys [budget]}] (swap! seen conj [repo @budget]) (reset! budget 0) {:entries [] :unread []})]
          (dm/pr-exposition (* 40 D))
          (is (= [["boxp/arch" 75] ["boxp/lolice" 75]] @seen)))
        (finally (fs/delete-tree tmp))))))

(defn fake-run-list
  "GitHub の一覧のまね: created=from..to（両端を含む）で絞り、total_count は全件、返すのは 1000 件まで。"
  [times calls]
  (fn [path]
    (let [[_ a b] (re-find #"created=([^&.]+)\.\.([^&]+)" path)
          page (parse-long (second (re-find #"&page=(\d+)" path)))
          [a b] (map #(.getEpochSecond (java.time.Instant/parse %)) [a b])
          hit (vec (filter #(<= a (second %) b) times))]
      (swap! calls conj [a b page])
      {:total_count (count hit)
       :workflow_runs (if (> page 10) [] (vec (for [[id s] (take 100 (drop (* 100 (dec page)) (take 1000 hit)))]
                                              {:id id :created_at (str (java.time.Instant/ofEpochSecond s))})))})))

(deftest pr-run-list-splits-over-1000
  (let [d0 (.getEpochSecond (java.time.Instant/parse "2026-12-11T00:00:00Z"))]
    (testing "仕様 7: 1 区切りが 1000 件を超えたら半分に分けて読み直し、全件を欠けずに読む"
      ;; 1 日 1500 件。前半 12 時間に 1100 件あるので、前半はさらに分ける
      (let [times (vec (map-indexed (fn [i s] [i s])
                                    (concat (for [i (range 1100)] (+ d0 (* i 30)))
                                            (for [i (range 400)] (+ d0 (* 13 3600) (* i 60))))))
            calls (atom [])]
        (with-redefs [dm/gh (fake-run-list times calls)]
          (let [got (dm/list-pr-runs "boxp/arch" [d0 (+ d0 dora/day -1)])]
            (is (= 1500 (count got)))
            (is (= (set (map first times)) (set (map :id got))))
            (is (some (fn [[a b]] (and (= a d0) (< (- b a) (* 12 3600)))) @calls) "前半はさらに分けて読んだ")))))
    (testing "60 秒以下の区切りでも 1000 件を超えたら失敗（欠けたまま成功にしない）"
      (let [times (vec (for [i (range 1001)] [i (+ d0 100)]))]
        (with-redefs [dm/gh (fake-run-list times (atom []))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"too many PR runs"
                                (dm/list-pr-runs "boxp/arch" [d0 (+ d0 dora/day -1)]))))))
    (testing "1000 件以下なら区切らない"
      (let [times (vec (for [i (range 250)] [i (+ d0 (* i 60))])) calls (atom [])]
        (with-redefs [dm/gh (fake-run-list times calls)]
          (is (= 250 (count (dm/list-pr-runs "boxp/lolice" [d0 (+ d0 dora/day -1)]))))
          (is (= #{[d0 (+ d0 dora/day -1)]} (set (map (comp vec butlast) @calls)))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
