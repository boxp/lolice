#!/usr/bin/env bb
;; BOXP-1420: 本番サイト（portfolio・hitohako・video-rotator）の判定（仕様: Obsidian Projects/lolice-dora-metrics/delivery-spec.md 9 章）。
;; 期待値は仕様の表と例から書いたもので、実装の出力を写していない。ログは実際の実行の行を短くしたもの。
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[clojure.string :as str]
         '[babashka.fs :as fs])

(def root (-> *file* fs/absolutize fs/parent fs/parent fs/parent))
(ns dm)
(clojure.core/load-file (clojure.core/str user/root "/argoproj/codex-workspace/delivery-metrics/delivery_metrics.bb"))
(ns user)
(alias 'st 'lolice.sites)
(alias 'dl 'lolice.delivery)
(alias 'pr 'lolice.production)

(defn ts [s] (.getEpochSecond (java.time.Instant/parse s)))
(def D 86400)
(def site (get st/sites "hitohako"))
(def W "boxp-hitohako")
(defn v [c] (str/join "-" (map #(apply str (repeat % c)) [8 4 4 4 12])))
(defn sha [c] (apply str (repeat 64 c)))
(def ship "Deploy to Workers Static Assets (production)")
(def verify "Verify the live site and roll back on mismatch")
(defn lines [& ls] (str/join (for [l ls] (str "2026-12-23T06:14:10.1234567Z " l "\n"))))
(defn found [n] (str "🌀 Found " n " new or modified static asset" (when (not= 1 n) "s") " to upload. Proceeding with upload..."))
(def none "No updated asset files to upload. Proceeding with deployment...")
(defn serving [x] (str "serving version of " W ": " x))
(defn current [x] (str "Current Version ID: " x))
(defn serves [h] (str "https://hitohako.b0xp.io/ serves the new build (index.html sha256 " h ")"))
(defn job [d vf & [m]]
  (merge {:started 1000 :completed 2000 :conclusion (if (= "success" vf) "success" "failure")
          :steps [{:name "Set up job" :conclusion "success" :completed 1001} {:name ship :conclusion d :completed 1500}
                  {:name verify :conclusion vf :completed 1600}]} m))
(defn parse [m] (st/parse-deploy site (merge {:conclusion "success" :created 900 :job (job "success" "success")} m)))

(deftest attempt-outcome
  (testing "届いた: 版・直前の版・中身・送信の有無を読む。時刻は確認の行"
    (is (= {:outcome :delivered :t (ts "2026-12-23T06:14:10Z") :serving (v "a") :version (v "b") :index (sha "1") :uploaded? false}
           (select-keys (parse {:log (lines (serving (v "a")) none (current (v "b")) (serves (sha "1")))}) [:outcome :t :serving :version :index :uploaded?])))
    (is (true? (:uploaded? (parse {:log (lines (serving (v "a")) (found 7) (current (v "b")) (serves (sha "1")))}))))
    (is (true? (:uploaded? (parse {:log (lines (serving (v "a")) (found 1) (current (v "b")) (serves (sha "1")))}))) "1 枚は単数形"))
  (testing "ログが版の行で切れても、工程の success で届いたと読む。時刻は工程の終了"
    (is (= [:delivered 1600 nil false] ((juxt :outcome :t :index :uploaded?) (parse {:log (lines (serving (v "a")) none (current (v "b")))})))))
  (testing "script の表示（色つきの行）を結果と読まない"
    (let [echo "\u001b[36;1m    scripts/workers-site.sh rollback \"$W\" || echo \"rolled boxp-hitohako back to version \" >&2\u001b[0m"]
      (is (= :unverified (:outcome (parse {:conclusion "failure" :job (job "success" "failure") :log (lines (serving (v "a")) (current (v "b")) echo)}))))))
  (testing "本番へ出す工程が動いていない"
    (let [o (fn [c j] (:outcome (parse {:conclusion c :job j :log ""})))
          skipped {:started 1000 :completed 1000 :conclusion "skipped" :steps []}]
      (is (= :not-delivered (o "failure" skipped)) "stage で止まった")
      (is (= :not-delivered (o "failure" (job "skipped" "skipped"))) "本番の build で止まった")
      (is (= :cancelled (o "cancelled" (job "skipped" "skipped"))))
      (is (= :cancelled (o "cancelled" nil)))
      (is (= :cancelled (o "cancelled" {:started nil :completed nil :conclusion "cancelled" :steps []})) "始まる前の取り消しは開始時刻がない")
      (is (= :not-shipped (o "success" skipped)))
      (is (= :not-shipped (o "success" (job "success" "success" {:started 800}))) "前の attempt から引き継いだ job")))
  (testing "名前の工程が見つからない success は、届いたとも届いていないとも書かない"
    (is (= :unverified (:outcome (parse {:job {:started 1000 :completed 2000 :conclusion "success" :steps [{:name "Ship it" :conclusion "success"}]} :log ""}))))
    (is (= :unverified (:outcome (parse {:job (update (job "success" "success") :steps pop) :log ""})))))
  (testing "本番へ出した後の失敗"
    (let [o (fn [d & ls] (:outcome (parse {:conclusion "failure" :job (job d (if (= "success" d) "failure" "skipped")) :log (apply lines (serving (v "a")) ls)})))]
      (is (= :rolled-back (o "success" (current (v "b")) (str "rolled " W " back to version " (v "a")))))
      (is (= :rolled-back (o "success" (current (v "b")) (str W " serves version " (v "a") " at 100%"))))
      (is (= :unverified (o "success" (current (v "b")) (str "rollback to " (v "a") " FAILED; run promote rollback by hand"))))
      (is (= :unverified (o "failure")) "出す工程の失敗だけでは、出たかどうか分からない")
      (is (= :unverified (o "cancelled"))))))

(deftest manual-operations
  (let [p (fn [steps & ls] (st/parse-promote site {:conclusion "success" :created 0 :job {:started 1 :completed 9 :steps steps} :log (apply lines (serving (v "b")) ls)}))
        s (fn [n c] {:name n :conclusion c :completed 5})]
    (is (= [:inspect (v "b")] ((juxt :outcome :serving) (p [(s "Roll back the Worker" "skipped") (s "Fall back to Pages" "skipped")]))))
    (is (= [:manual-rollback (v "a")] ((juxt :outcome :version) (p [(s "Roll back the Worker" "success")] (str W " serves version " (v "a") " at 100%")))))
    (is (= :unverified (:outcome (p [(s "Roll back the Worker" "failure")]))))
    (is (= :fallback (:outcome (p [(s "Roll back the Worker" "skipped") (s "Fall back to Pages" "success")]))))
    (is (= :fallback (:outcome (p [(s "Fall back to Pages" "failure")]))) "route の一部だけ消えたかもしれない")))

;; ---- 記録の並び ----

(defn rec [id t outcome head & [m]]
  (merge {:id id :attempt 1 :created (- t 60) :completed t :t t :outcome outcome :head-sha head :conclusion "success"} m))
(defn dlv [id t head from to idx up] (rec id t :delivered head {:serving from :version to :index idx :uploaded? up}))
;; commit ごとの {:all 全部の中身 :src package*.json を除いた中身}
(def trees {"c1" {:all "a1" :src "s1"} "c2" {:all "a2" :src "s1"} "c3" {:all "a3" :src "s3"} "c1b" {:all "a1" :src "s1"}})
(def git {:tree trees :changes (fn [a b] (if (= a b) [] [{:sha b :subject (str "x " a ".." b) :time 0}]))})
(defn evs [& rs] (st/events rs git))
(defn classes [& rs] (mapv :class (apply evs rs)))
(def base (dlv 1 100 "c1" nil "A" "i1" true))

(deftest content-change
  (is (= [:baseline :no-change] (classes base (dlv 2 200 "c2" "A" "B" "i1" false))) "依存の更新だけ")
  (is (= [:baseline :deployment] (classes base (dlv 2 200 "c2" "A" "B" "i2" true))) "@ffmpeg の更新")
  (is (= [:baseline :deployment] (classes base (dlv 2 200 "c2" "A" "B" "i2" false))) "以前送ったファイルでも index が違う")
  (let [[_ e] (evs base (dlv 2 200 "c1" "A" "B" "i1" true))]
    (is (= [:deployment []] ((juxt :class :changes) e)) "commit は同じで secret の図を送った"))
  (is (= [:baseline :resync] (classes base (dlv 2 200 "c1" "A" "B" "i1" false))))
  (is (= [:baseline :deployment] (classes base (dlv 2 200 "c3" "A" "B" "i1" false))) "画像を 1 枚消した")
  (is (= [:baseline :unknown] (classes base (dlv 2 200 "c9" "A" "B" "i1" false))) "commit の中身が読めない")
  (testing "切れたログ"
    (is (= [:baseline :no-change] (classes base (dlv 2 200 "c2" "A" "B" nil false))))
    (is (= [:baseline :unknown] (classes base (dlv 2 200 "c2" "A" "B" "i1" nil))) "送信の有無が分からない")
    (is (= [:baseline :no-change :no-change] (classes base (dlv 2 200 "c2" "A" nil "i1" false) (dlv 3 300 "c1b" "B" "C" "i1" false))) "版は次の serving で補う")
    (is (= [:baseline :no-change :unknown] (classes base (dlv 2 200 "c2" "A" nil "i1" false) (dlv 3 300 "c1b" "A" "C" "i1" false))) "前に見た版では補わない"))
  (testing "記録の外で配信が変わった。その次は比べられる"
    (is (= [:baseline :unknown :no-change] (classes base (dlv 2 200 "c2" "Z" "B" "i1" false) (dlv 3 300 "c1" "B" "C" "i1" false))))
    (is (= [:baseline :unknown] (classes base (dlv 2 200 "c2" nil "B" "i1" false))) "配信中の版が読めない")))

(defn outcomes [& rs] (mapv :outcome (st/resolve-runs rs)))
(deftest failed-after-shipping
  (let [bad (rec 2 200 :unverified "c2" {:serving "A" :version "B" :shipped? true :uploaded? false})]
    (testing "差し戻しの失敗は次の実行の serving version で決まる"
      (is (= [:delivered :unverified] (outcomes base bad)))
      (is (= [:delivered :kept :delivered] (outcomes base bad (dlv 3 300 "c2" "B" "C" "i1" false))))
      (is (= [:delivered :rolled-back :delivered] (outcomes base bad (dlv 3 300 "c2" "A" "C" "i1" false))))
      (is (= [:delivered :unverified :delivered] (outcomes base bad (dlv 3 300 "c2" "Z" "C" "i1" false))))
      (is (= [:delivered :kept :inspect] (outcomes base bad (rec 3 300 :inspect nil {:serving "B"}))) "手動の確認でも決まる"))
    (testing "出す工程が失敗し版の行もなく、直前の版のまま → 届く前の失敗"
      (is (= [:delivered :not-delivered :delivered]
             (outcomes base (rec 2 200 :unverified "c2" {:serving "A"}) (dlv 3 300 "c2" "A" "C" "i1" false)))))
    (testing "次の記録は、失敗の前に届いた記録と比べる"
      (is (= [:baseline :no-change] (classes base bad (dlv 3 300 "c2" "B" "C" "i1" false))))
      (is (= [:baseline :deployment] (classes base bad (dlv 3 300 "c2" "B" "C" "i2" false)))))
    (testing "失敗した実行が同じ中身で送ったファイルは、次のログに出ない"
      (let [sent (assoc bad :outcome :rolled-back :uploaded? true)]
        (is (= [:baseline :deployment] (classes base sent (dlv 3 300 "c2" "A" "C" "i1" false))))
        (is (= [:baseline :no-change] (classes base sent (dlv 3 300 "c1b" "A" "C" "i1" false))) "戻す commit なら、配信中の中身と同じ")))
    (testing "どちらの版でもなければ、次の届いた記録も判定不能"
      (is (= [:baseline :unknown] (classes base bad (dlv 3 300 "c2" "Z" "C" "i1" false)))))))

(deftest manual-rollback
  (let [b (dlv 2 200 "c3" "A" "B" "i1" true) back (fn [x] (rec 3 300 :manual-rollback nil {:serving "B" :version x}))]
    (testing "戻した版の記録と比べる"
      (is (= [:baseline :deployment :deployment] (classes base b (back "A") (dlv 4 400 "c3" "A" "C" "i1" false))) "同じ変更を出し直した")
      (is (= [:baseline :deployment :no-change] (classes base b (back "A") (dlv 4 400 "c2" "A" "C" "i1" false))) "戻した中身のまま"))
    (is (= [:baseline :deployment :unknown] (classes base b (back "Q") (dlv 4 400 "c3" "Q" "C" "i1" false))) "記録にない版")
    (is (= [:baseline :deployment :unknown] (classes base b (rec 3 300 :fallback nil {:serving "B"}) (dlv 4 400 "c3" "B" "C" "i1" false))) "Pages への切り戻し")))

(def now (* 100 D))
(defn sum [rs & [pending]] (st/summary rs git {:now now :pending (or pending [])}))
(deftest site-values
  (let [old (assoc base :t (* 30 D) :completed (* 30 D) :created (* 30 D))
        at #(- now (* % D))
        rs [old (dlv 2 (at 6) "c2" "A" "B" "i1" false) (dlv 3 (at 5) "c3" "B" "C" "i2" true)
            (rec 4 (at 4) :not-delivered "c3") (rec 5 (at 3) :cancelled "c3")
            (rec 6 (at 2) :unverified "c3" {:serving "C" :version "X" :shipped? true}) (dlv 7 (at 1) "c3" "X" "Y" "i2" false)
            (rec 8 (at 0.5) :manual-rollback nil {:serving "Y" :version "C"})]
        w (get (sum rs) "7d")]
    (testing "配備と実行の内訳。合計は attempt の数で、手動の操作は入れない"
      (is (= 1 (get-in w [:dora :deployments])))
      (is (= {:deployment 1 :redeploy 2 :baseline 0 :failed-before 1 :rolled-back 0 :rollback-failed 1 :cancelled 1 :not-shipped 0 :undecided 0} (:runs w)))
      (is (= 6 (reduce + (vals (:runs w)))))
      (is (= 1 (:manual-rollbacks w))))
    (testing "失敗系は unmeasured で値なし（0 と書かない）"
      (is (= [:unmeasured :unmeasured :unmeasured] (map (get-in w [:dora :status]) [:change-fail-rate :recovery-time :rework-rate])))
      (is (every? nil? (map (:dora w) [:failed :change-fail-ratio :rework :recovery]))))
    (testing "解けない判定不能・未読があれば値を出さない"
      (let [w (get (sum (conj rs (rec 9 (at 0.1) :unverified "c3" {:serving "C" :version "Q" :shipped? true}))) "7d")]
        (is (= :incomplete (get-in w [:dora :status :deployment-frequency])))
        (is (nil? (get-in w [:dora :deployments])))
        (is (= 1 (get-in w [:runs :undecided]))))
      (let [w (get (sum rs [{:created (at 1.5) :completed (at 1.4)}]) "7d")]
        (is (= [:incomplete nil 1] [(get-in w [:dora :status :deployment-frequency]) (:runs w) (:unread w)]))))))

;; ---- 収集と表示 ----

(deftest routes-measured
  (is (= #{:measured} (set (for [[_ s] st/sites f [(:workflow s) (:promote s)]] (:status (get pr/routes ["boxp/arch" f])))))))

(deftest read-retries-cut-log
  (let [ended (ts "2026-12-02T09:26:00Z")
        r {:id 1 :run_attempt 1 :conclusion "success" :event "push" :head_sha "c1" :created_at "2026-12-02T09:23:53Z" :updated_at "2026-12-02T09:26:00Z"}
        go (fn [at log] (with-redefs [dm/now (constantly at)
                                      dm/raw-jobs (fn [& _] [{:id 7 :name "deploy" :steps [{:name "stage"}]}
                                                             {:id 8 :name "deploy-production" :conclusion "success" :started_at "2026-12-02T09:24:55Z" :completed_at "2026-12-02T09:25:40Z"
                                                              :steps [{:name ship :conclusion "success" :completed_at "2026-12-02T09:25:33Z"} {:name verify :conclusion "success" :completed_at "2026-12-02T09:25:35Z"}]}])
                                      dm/gh-bytes (fn [p & _] (is (str/includes? p "/jobs/8/logs") "本番の job だけ") (if (string? log) (.getBytes ^String log "UTF-8") log))]
                          (try (:outcome (dm/read-site-deploy site r)) (catch clojure.lang.ExceptionInfo _ :unread))))
        cut (lines (serving (v "a")) none (current (v "b")))]
    (is (= :unread (go (+ ended 3600) cut)))
    (is (= :delivered (go (+ ended 21601) cut)))
    (is (= :delivered (go (+ ended 60) (str cut (lines (serves (sha "1")))))))
    (is (= :unread (go (+ ended 60) "")))
    (is (= :delivered (go (+ ended 21601) :gone)) "ログが期限切れでも工程の結果は読める")))

(deftest read-retries-empty-steps
  (let [r {:id 1 :run_attempt 1 :event "push" :head_sha "c1" :created_at "2026-12-02T09:23:53Z" :updated_at "2026-12-02T09:26:00Z"}
        go (fn [read job-name run-c job-c]
             (with-redefs [dm/now (constantly (+ (ts "2026-12-02T09:26:00Z") 60))
                           dm/raw-jobs (fn [& _] [{:id 8 :name job-name :conclusion job-c :started_at "2026-12-02T09:24:55Z" :completed_at "2026-12-02T09:25:40Z" :steps []}])
                           dm/gh-bytes (fn [& _] (throw (Exception. "ログは読まない")))]
               (try (:outcome (read site (assoc r :conclusion run-c))) (catch clojure.lang.ExceptionInfo _ :unread))))]
    (testing "動いた job の工程がまだ返らなければ、判定不能と決めずに未読にする"
      (is (= :unread (go dm/read-site-deploy "deploy-production" "success" "success")))
      (is (= :unread (go dm/read-site-deploy "deploy-production" "failure" "failure")))
      (is (= :unread (go dm/read-site-promote "operate" "success" "success"))))
    (testing "動かなかった job の工程は空が正しい"
      (is (= :not-delivered (go dm/read-site-deploy "deploy-production" "failure" "skipped")))
      (is (= :cancelled (go dm/read-site-deploy "deploy-production" "cancelled" "cancelled"))))))

(deftest never-reads-before-workers
  (testing "台帳ができた後に 31 日さかのぼっても、Workers へ移る前と PR の実行は読まない"
    (fs/with-temp-dir [tmp {}]
      (let [t (ts "2026-12-20T00:00:00Z") asked (atom [])
            run (fn [id at event] {:id id :run_attempt 1 :status "completed" :conclusion "success" :event event :head_sha "c1" :created_at at :updated_at at})]
        (with-redefs [dm/root (str tmp) dm/now (constantly t)
                      dm/gh (fn [path] (swap! asked conj path)
                              {:total_count 2 :workflow_runs (if (str/includes? path "/deploy-hitohako.yml/")
                                                               [(run 1 "2026-12-02T02:00:37Z" "push") (run 2 "2026-12-03T00:00:00Z" "pull_request")] [])})
                      dm/read-site-deploy (fn [_ r] (merge (dm/attempt-base r) {:outcome :delivered :t (ts (:created_at r)) :version "A" :index "i" :uploaded? true}))
                      dm/site-git (fn [& _] (assoc git :save! (fn [])))]
          (dotimes [_ 2] (dm/collect-site t "hitohako" site)))
        (is (= [[1 1]] (keys (clojure.edn/read-string (slurp (str tmp "/site-hitohako-runs.edn"))))))
        (is (= 4 (count @asked)))
        (is (every? #(str/includes? % "created=2026-12-02T02:00:00Z..") @asked))
        (is (every? #(str/includes? % "&branch=main") @asked))))))

(deftest failure-is-isolated
  (fs/with-temp-dir [tmp {}]
    (let [tmp (str tmp) t now
          good {:last-success (- t 3600) :origin (* 30 D) :windows (sum [(assoc base :t (* 30 D) :completed (* 30 D))])}]
      (with-redefs [dm/root tmp dm/collect-site (fn [_ n _] (if (= n "hitohako") (throw (ex-info "502" {})) (assoc good :last-success t)))]
        (dm/write-edn! "sites.edn" {"hitohako" good})
        (let [res (binding [*err* (java.io.StringWriter.)] (dm/collect-sites t))
              text (dm/exposition {:t t :events [] :steps [] :ci [] :windows (dl/windows [] [] {:now t :pending []}) :deploy-runs [] :pending [] :ci-pending [] :last-success t :sites res})]
          (is (= {"portfolio" true "hitohako" false "video-rotator" true} (update-vals res :ok)))
          (is (= (- t 3600) (get-in res ["hitohako" :last-success])) "失敗したサイトは前回の値")
          (is (str/includes? text "delivery_diag_site_collect_ok{app=\"hitohako\"} 0"))
          (is (str/includes? text "delivery_diag_site_collect_ok{app=\"portfolio\"} 1"))
          (is (str/includes? text "delivery_dora_deployments{app=\"portfolio\",target=\"portfolio\",stage=\"production\",window=\"7d\"} 0"))
          (is (str/includes? text "metric=\"change_fail_rate\",status=\"unmeasured\""))
          (is (not (re-find #"delivery_dora_(failed_deployments|change_fail_ratio|rework_deployments|recoveries)\{app=\"(portfolio|hitohako|video-rotator)\"" text)))
          (is (= 1 (count (re-seq #"# TYPE delivery_dora_deployments " text))) "同じ名前の TYPE は 1 回だけ")
          (is (str/includes? text "delivery_dora_app_info{app=\"hitohako-gbc\",target=\"trial-web\",stage=\"trial\"") "試遊の行はそのまま"))))))

(deftest weekly-section
  (let [w {:dora {:status {:deployment-frequency :measured} :deployments 1 :lead {:n 2 :p50 3600 :p90 7200}}
           :runs {:deployment 1 :redeploy 9 :baseline 0 :failed-before 1 :rolled-back 0 :rollback-failed 0 :cancelled 0 :not-shipped 0 :undecided 0} :unread 0 :manual-rollbacks 0}
        s {:last-success now :windows {"7d" w} :prev w}
        all (into {} (for [n (keys st/sites)] [n s]))
        rep (dm/sites-report all now)]
    (is (str/includes? rep "| portfolio | 1 | 1 | 1.0 時間 / 2.0 時間（n=2） |"))
    (is (str/includes? rep "| portfolio | 11 | 1 | 9 | 1 | 0 | 0 | 0 | 0 |"))
    (is (str/includes? rep "未計測") "失敗系を 0 と書かない")
    (is (= [] (dm/sites-findings all now)))
    (testing "読めないサイトは 0 と書かず、所見に出す"
      (let [bad (-> all (dissoc "hitohako") (assoc-in ["portfolio" :last-success] (- now 10801))
                    (assoc-in ["video-rotator" :windows "7d" :dora] {:status {:deployment-frequency :incomplete}}))
            rep (dm/sites-report bad now)]
        (is (= [["sites-unreadable" 3]] (map (juxt :key :value) (dm/sites-findings bad now))))
        (is (= 2 (count (re-seq #"読めない（0 ではない）" rep))))
        (is (str/includes? rep "| video-rotator | 値なし"))))))

(deftest runs-counted-by-completion
  (testing "内訳は attempt の終了で期間を決め、配備の値は届いた時刻で決める（確認と終了が期間の境をまたぐとき）"
    (let [edge (- now (* 7 D))
          rs [(assoc base :t (* 30 D) :completed (* 30 D) :created (* 30 D))
              (assoc (dlv 2 (- edge 30) "c3" "A" "B" "i2" true) :completed (+ edge 30))]
          w (get (sum rs) "7d")]
      (is (= 0 (get-in w [:dora :deployments])))
      (is (= [1 1] [(reduce + (vals (:runs w))) (get-in w [:runs :deployment])])))))

(deftest inherited-manual-job
  (testing "別の job だけの再実行に引き継がれた operate は、その attempt では動いていない"
    (let [r {:id 1 :conclusion "success" :event "workflow_dispatch" :head_sha "c1" :created_at "2026-12-10T00:00:00Z"}
          go (fn [m] (with-redefs [dm/now (constantly (ts "2026-12-10T03:00:00Z"))
                                   dm/raw-jobs (fn [& _] [{:id 8 :name "operate" :conclusion "success" :started_at "2026-12-10T00:00:10Z" :completed_at "2026-12-10T00:01:00Z"
                                                           :steps [{:name "Roll back the Worker" :conclusion "success" :completed_at "2026-12-10T00:00:50Z"}]}])
                                   dm/gh-bytes (fn [& _] (.getBytes ^String (lines (serving (v "b")) (str W " serves version " (v "a") " at 100%")) "UTF-8"))]
                       (select-keys (dm/read-site-promote site (merge r m)) [:outcome :serving :version])))]
      (is (= {:outcome :manual-rollback :serving (v "b") :version (v "a")}
             (go {:run_attempt 1 :run_started_at "2026-12-10T00:00:00Z" :updated_at "2026-12-10T00:01:05Z"})))
      (is (= {:outcome :inspect :serving nil :version nil}
             (go {:run_attempt 2 :run_started_at "2026-12-10T02:00:00Z" :updated_at "2026-12-10T02:01:05Z"}))))))

(deftest broken-sites-file
  (testing "sites.edn が壊れていても、週次レビューは止まらず読めないサイトとして扱う"
    (fs/with-temp-dir [tmp {}]
      (with-redefs [dm/root (str tmp)]
        (doseq [s ["{\"portfolio\" {:last-success" "garbage" ""]]
          (spit (str tmp "/sites.edn") s)
          (let [sites (binding [*err* (java.io.StringWriter.)] (dm/read-sites))]
            (is (= [["sites-unreadable" 3]] (map (juxt :key :value) (dm/sites-findings sites now))))
            (is (= 3 (count (re-seq #"読めない（0 ではない）" (dm/sites-report sites now)))))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
