#!/usr/bin/env bb
;; BOXP-1417: 本番の週次レビューと照合（仕様: Obsidian Projects/lolice-dora-metrics/delivery-spec.md 8 章）。
;; 期待値は仕様の例と規則から書いたもので、実装の出力を写していない。
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[clojure.string :as str]
         '[babashka.fs :as fs])

(def root (-> *file* fs/absolutize fs/parent fs/parent fs/parent))
(doseq [f ["dora.clj" "delivery.clj" "production.clj"]]
  (load-file (str (fs/path root "argoproj/codex-workspace/delivery-metrics" f))))
(alias 'pr 'lolice.production)

(def D 86400)
(def T (.getEpochSecond (java.time.Instant/parse "2026-12-27T02:00:00Z")))
(defn iso [t] (str (java.time.Instant/ofEpochSecond t)))
(defn sha [c] (apply str (repeat 40 c)))
(defn sync [app t rev] {:app app :t t :revisions [rev]})

(deftest sync-log
  (testing "仕様 8.2: 成功した全体の同期だけを読む"
    (is (= {:app "x" :t T :revisions [(sha "a")]}
           (pr/parse-sync {:application "x" :time (iso T) :msg (str "Sync operation to " (sha "a") " succeeded")})))
    (is (= [(sha "a") "0.9.3" (sha "a")]
           (:revisions (pr/parse-sync {:application "x" :time (iso T) :msg (str "Sync operation to " (sha "a") ",0.9.3," (sha "a") " succeeded")}))))
    (is (nil? (pr/parse-sync {:application "x" :time (iso T) :msg (str "Partial sync operation to " (sha "a") " succeeded")})))
    (is (nil? (pr/parse-sync {:application "x" :time (iso T) :msg (str "Sync operation to " (sha "a") " failed: boom")})))))

(deftest reference-records
  (let [a (sha "a") b (sha "b")]
    (testing "同じ同期（2 分以内・同じ revision）は 1 件"
      (is (= {:n 1 :log-gaps [] :time-mismatch 0 :ambiguous []}
             (-> (pr/reference [(sync "x" T a)] [(sync "x" (- T 5) a)])
                 (update :syncs count) (update :time-mismatch count) (clojure.set/rename-keys {:syncs :n})))))
    (testing "同じログの行が 2 回返っても 1 件"
      (is (= 1 (count (:syncs (pr/reference [(sync "x" T a) (sync "x" T a)] []))))))
    (testing "履歴にだけある同期は足して、ログの欠けとして数える"
      (let [r (pr/reference [(sync "x" T a)] [(sync "x" T a) (sync "x" (- T 900) b)])]
        (is (= 2 (count (:syncs r)))) (is (= [(sync "x" (- T 900) b)] (:log-gaps r)))))
    (testing "例: 履歴 10:00、ログ 11:00、同じ revision → 時刻の食い違い（2 件に増やさない）"
      (let [r (pr/reference [(sync "x" T a)] [(sync "x" (- T 3600) a)])]
        (is (= 1 (count (:syncs r)))) (is (= [{:app "x" :t T :diff 3600}] (:time-mismatch r))) (is (= [] (:log-gaps r)))))
    (testing "同じ revision の再同期 2 件は、それぞれの相手と組む"
      (let [r (pr/reference [(sync "x" T a) (sync "x" (- T 3600) a)] [(sync "x" (- T 3600) a) (sync "x" T a)])]
        (is (= 2 (count (:syncs r)))) (is (empty? (:time-mismatch r)))))
    (testing "例: 履歴の最古 10:00、ログ 9:00 → 別の再同期と区別できない。捨てずに 2 件"
      (let [r (pr/reference [(sync "x" (- T 3600) a)] [(sync "x" T a)])]
        (is (= 2 (count (:syncs r)))) (is (= [] (:time-mismatch r))) (is (= [(sync "x" T a)] (:ambiguous r)))))
    (testing "離れたログ 1 件に履歴が 2 件 → どちらの相手か決められない"
      (let [r (pr/reference [(sync "x" T a)] [(sync "x" (- T 3600) a) (sync "x" (- T 7200) a)])]
        (is (= 3 (count (:syncs r)))) (is (= 2 (count (:ambiguous r)))) (is (= [] (:time-mismatch r)))))
    (testing "2 回の履歴と片方だけのログ → 残りはログの欠け"
      (let [r (pr/reference [(sync "x" T a)] [(sync "x" (- T 3600) a) (sync "x" T a)])]
        (is (= [(sync "x" (- T 3600) a)] (:log-gaps r))) (is (= [] (:ambiguous r)))))
    (testing "1 日より前の同じ revision のログは相手の候補にしない"
      (let [r (pr/reference [(sync "x" T a) (sync "x" (- T (* 5 D)) a)] [(sync "x" (- T 3600) a)])]
        (is (= 1 (count (:time-mismatch r)))) (is (= [] (:ambiguous r)))))))

(defn evs [& ts] (vec (for [t ts] {:app "x" :t t :class :deployment})))
(defn cmp
  "events はログの 5 件など、dep/exc は収集器の値。"
  [events dep exc & [m]]
  (pr/compare-app (merge {:app "x" :from (- T (* 7 D)) :to T :events events
                          :collector {:deployments dep :excluded exc :failed 0 :recoveries 0 :origin (- T (* 60 D))}} m)))

(deftest sync-count
  (let [five (apply evs (for [i (range 1 6)] (- T (* i D))))]
    (testing "仕様 8.3 の例"
      (is (nil? (:kind (cmp five 5 0))))
      (is (= {:kind :sync-missing :reference 5 :collector 4} (select-keys (cmp five 4 0) [:kind :reference :collector])))
      (is (= :sync-extra (:kind (cmp (vec (rest five)) 5 0))))
      (let [edge (conj (vec (rest five)) {:app "x" :t (- T 30) :class :deployment})]
        (is (= :edge (:kind (cmp edge 4 0))) "境目の 1 件: 一致と言い切らない")
        (is (nil? (:kind (cmp edge 5 0))))
        (is (= :sync-extra (:kind (cmp edge 6 0))))
        (is (= :sync-missing (:kind (cmp edge 3 0)))))
      (is (= :sync-missing (:kind (cmp (conj five {:app "x" :t (+ T 30) :class :deployment}) 4 0))) "期間の外の境目は減る理由にならない"))
    (testing "収集器に値がない app を 0 件とみなさない"
      (let [none {:collector {:origin nil}}]
        (is (= {:kind :sync-missing :collector nil} (select-keys (cmp five nil nil none) [:kind :collector])))
        (is (= :uncheckable (:kind (cmp [] nil nil none))))))
    (testing "別の再同期と区別できない記録がある app は照合不能"
      (is (= :uncheckable (:kind (cmp five 4 0 {:ambiguous? true})))))
    (testing "期間の始まりの境目も同じ"
      (is (= :edge (:kind (cmp (conj five {:app "x" :t (+ (- T (* 7 D)) 30) :class :deployment}) 5 0)))))
    (testing "数は合うのに配備の数が違う"
      (is (= :deploy-count (:kind (cmp (assoc-in five [0 :class] :no-change) 5 0)))))
    (testing "配備は合うのに失敗の数が違う"
      (is (= :deploy-count (:kind (cmp (assoc-in five [0 :failed?] true) 5 0)))))
    (testing "直前の同期が原資料にない app は配備の数を照合しない"
      (is (= :uncheckable (:kind (cmp (assoc-in five [4 :class] :baseline) 5 0)))))
    (testing "リードタイムの中央値が 10 分以上違う"
      (let [with (mapv #(assoc % :changes [{:sha "s" :time (- (:t %) 1000)}]) five)
            c (fn [p50] (:kind (cmp with 5 0 {:collector {:deployments 5 :excluded 0 :failed 0 :recoveries 0 :lead-p50 p50 :origin (- T (* 60 D))}})))]
        (is (nil? (c 1100))) (is (= :lead-time (c 1600)))))
    (testing "起点が期間内: 起点以後だけを比べる。起点より前の同期があれば欠け"
      (let [o (- T (* 2 D) 600)
            r (cmp five 2 0 {:collector {:deployments 2 :excluded 0 :failed 0 :recoveries 0 :origin o}})]
        (is (= :gap (:kind r)))))
    (testing "作られたばかりの app は欠けにしない"
      (let [o (- T (* 3 D))]
        (is (nil? (:kind (cmp (evs (- T D) (- T (* 2 D)) o) 2 0
                              {:collector {:deployments 2 :excluded 0 :failed 0 :recoveries 0 :origin o}}))))))))

(deftest app-coverage
  (testing "Argo CD に X、収集器に X なし → 漏れ。逆も出す"
    (is (= ["X"] (pr/app-diff #{"X" "Y"} #{"Y"})))
    (is (= ["Z"] (pr/app-diff #{"Y"} #{"Y" "Z"})))
    (is (= [] (pr/app-diff #{"Y"} #{"Y"})))))

(defn inc-record [m]
  (merge {:id "INC-1" :schema "incident/v1" :synthetic "false" :duplicate_of "" :cause "deployment" :cause_app "x"
          :cause_revision "aaaaaaa" :cause_deployed_at (iso (- T D)) :recovery_at (iso (- T 3600)) :detected (iso (- T D))} m))

(deftest path-overlap
  (let [l (fn [p] {:repo "https://github.com/boxp/lolice.git" :path p})]
    (is (= ["root"] (pr/overlaps {"root" [(l "argoproj")] "a" [(l "argoproj/a")] "ab" [(l "argoproj/ab")]})) "a と ab は含まない")
    (is (= [] (pr/overlaps {"a" [(l "argoproj/a")] "b" [(l "argoproj/a")]})) "同じ path は含むとしない")
    (is (= [] (pr/overlaps {"a" [{:repo "https://example.com/x.git" :path "argoproj"}] "b" [(l "argoproj/b")]})) "ほかの repo は見ない")))

(deftest incident-links
  (let [dep {:app "x" :t (- T D) :class :deployment :revisions [(sha "b")] :changes [{:sha (sha "a")}]}
        link (fn [i & [d]] (:link (pr/link-incident i {"x" [(merge dep d)]})))]
    (is (= :linked (link (inc-record {}) {:failed? true :recovery-s (- D 3600)})))
    (testing "復旧の時刻も、手当ての配備と照合する"
      (is (= :linked (link (inc-record {}) {:failed? true :recovery-s (- D 7200)})) "1 時間以内")
      (is (= :recovery-mismatch (link (inc-record {}) {:failed? true :recovery-s 600})))
      (is (= :recovery-mismatch (link (inc-record {}) {:failed? true})) "記録だけが復旧済み")
      (is (= :recovery-mismatch (link (inc-record {:recovery_at ""}) {:failed? true :recovery-s 600})) "収集器だけが復旧済み")
      (is (= :linked (link (inc-record {:recovery_at ""}) {:failed? true})) "どちらもまだ"))
    (is (= :not-counted (link (inc-record {}))) "普通の PR で直した")
    (testing "配備から 7 日より後の復旧は、変更失敗の決まり（7 日以内の手当て）の外"
      (let [old {:cause_deployed_at (iso (- T (* 9 D)))}]
        (is (= :outside-window (link (inc-record (assoc old :recovery_at (iso (- T 3600)))) {:t (- T (* 9 D))})))
        (is (= :not-counted (link (inc-record (assoc old :recovery_at (iso (- T (* 2 D))))) {:t (- T (* 9 D))})) "ちょうど 7 日")
        (is (= :not-counted (link (inc-record (assoc old :recovery_at "")) {:t (- T (* 9 D))})) "復旧がまだ"))
      (is (= ["INC-2"] (map :id (pr/unlinked [{:id "INC-1" :link :linked} {:id "INC-2" :link :not-counted} {:id "INC-3" :link :outside-window}])))
          "値には入れない"))
    (is (= :linked (link (inc-record {:cause_revision (sha "b")}) {:failed? true :recovery-s (- D 3600)})) "配備の revision で書いてもよい")
    (is (= :time-mismatch (link (inc-record {:cause_deployed_at (iso (- T D 7200))}))))
    (is (= :not-found (link (inc-record {:cause_revision "ccccccc"}))))
    (is (= :not-found (link (inc-record {:cause_app "y"}))))
    (is (= :order-error (link (inc-record {:recovery_at (iso (- T (* 2 D)))}))))
    (testing "復旧がまだの記録は順の誤りにしない"
      (is (= :not-counted (link (inc-record {:recovery_at ""})))))
    (testing "停電などは変更失敗ではない。原因が空は未確認。どちらも結び付けない"
      (is (= {:deployment 1 :non-deployment 1 :unconfirmed 2 :total 4}
             (update (dissoc (pr/incidents [(inc-record {}) (inc-record {:cause "non_deployment"}) (inc-record {:cause ""})
                                            (inc-record {:cause_revision ""})
                                            (inc-record {:synthetic "true"}) (inc-record {:duplicate_of "INC-9"})
                                            (inc-record {:schema ""}) (inc-record {:detected (iso (- T (* 40 D)))
                                                                                   :cause_deployed_at (iso (- T (* 40 D)))})]
                                           {:to T :now T}) :links :bad-time)
                     :deployment count))))))

(deftest routes
  (let [wf (fn [p n] {:path (str ".github/workflows/" p) :name n})]
    (testing "配信らしい名前で宣言のない workflow を出す"
      (is (= [["boxp/arch" "deploy-new.yml"]]
             (pr/undeclared "boxp/arch" [(wf "deploy-new.yml" "Deploy New") (wf "deploy-hitohako.yml" "Deploy Hitohako Site") (wf "test.yaml" "test")]))))
    (testing "名前でもファイル名でも拾う"
      (is (= 1 (count (pr/undeclared "boxp/arch" [(wf "x.yml" "Promote something to production")])))))
    (testing "すべての宣言は 3 つの扱いのどれかで、除外には理由がある"
      (is (every? #{:measured :unmeasured :excluded} (map :status (vals pr/routes))))
      (is (every? (comp seq :reason) (filter #(= :excluded (:status %)) (vals pr/routes)))))))

(deftest leads
  (let [d (fn [app t & cs] {:app app :t t :class :deployment :changes cs})
        c (fn [pr t mt & [auto]] {:sha (str pr) :subject (if auto "build: automatic update of x" (str "feat (#" pr ")")) :time t :commit-time mt})
        es [(d "x" T (c 1 (- T 7200) (- T 600)) (c 9 (- T 60) (- T 60) true)) (d "y" T (c 1 (- T 7200) (- T 600))) (d "y" (- T 100) (c 2 (- T 900) (- T 400)))]
        s (pr/lead-summary es)]
    (testing "PR の変更と自動更新を分け、母数は app ごとの変更の数"
      (is (= {:n 3 :p50 7200 :p90 7200} (:pr s)))
      (is (= {:n 1 :p50 60 :p90 60} (:auto s)))
      (is (= 0 (:other s))))
    (testing "遅い変更: 同じ PR は 1 件、長い順、merge の前後に分ける"
      (is (= [[1 7200 6600 600] [2 800 500 300]]
             (map (juxt :pr :lead :commit-to-merge :merge-to-deploy) (:slow s)))))
    (testing "対象 0 件は値を作らない"
      (is (= {:pr nil :auto nil :slow []} (select-keys (pr/lead-summary []) [:pr :auto :slow]))))))

(deftest effects
  (let [e (fn [closed day m] (:verdict (pr/effect {:key "k" :baseline 100 :closed closed} day m)))]
    (is (= :waiting (e "2026-12-26" "2026-12-27" {:value 60 :n 9})))
    (is (= :improved (e "2026-12-27" "2027-01-03" {:value 60 :n 9})))
    (is (= :unchanged (e "2026-12-27" "2027-01-03" {:value 95 :n 9})))
    (is (= :worse (e "2026-12-27" "2027-01-03" {:value 120 :n 9})))
    (is (= :undecided (e "2026-12-27" "2027-01-03" {:value 60 :n 2})))
    (is (= :undecided (e "2026-12-27" "2027-01-03" nil)) "読めない回を改善と書かない")
    (is (= :undecided (e nil "2027-01-03" {:value 60 :n 9})) "完了の日が書かれていない")
    (is (= :improved (e "2026-12-27" "2027-01-03" {:value 0 :n nil})) "audit の 0 件")
    (is (= :expired (e "2026-12-01" "2027-01-03" {:value 60 :n 9})))))

(deftest effect-from-zero
  (let [e (fn [v] (:verdict (pr/effect {:key "k" :baseline 0.0 :closed "2026-12-27"} "2027-01-03" {:value v :n nil})))]
    (is (= :unchanged (e 0))) (is (= :worse (e 2)))))

(deftest totals
  (testing "値のない app を 0 と足さない。指標ごとに欠けた数を出す"
    (let [t (pr/totals [{:deployments 3 :failed 1 :rework 1 :recoveries 1} {:deployments 5 :failed nil :rework nil :recoveries nil} {:deployments nil}])]
      (is (= {:deployments 8 :failed 1 :rework 1 :recoveries 1} (select-keys t [:deployments :failed :rework :recoveries])))
      (is (= {:deployments 1 :failed 2 :rework 2 :recoveries 2} (:missing t)))
      (is (= 3 (:failed-of t)) "分母は失敗の値がある app の配備だけ")))
  (testing "全部ないなら値なし。本当の 0 は 0"
    (is (nil? (:failed (pr/totals [{:deployments 2}]))))
    (is (= [0 0] ((juxt :failed (comp :failed :missing)) (pr/totals [{:deployments 2 :failed 0}])))))
  (testing "失敗の値が欠けた週は、消えた・改善と扱わない"
    (is (true? (pr/unjudged? {:failed 0 :failed-missing 1} "prod-failures")))
    (is (false? (pr/unjudged? {:failed 0 :failed-missing 0} "prod-failures")))
    (is (nil? (get (pr/measures {:audit {} :failed 0 :failed-missing 1}) "prod-failures")))
    (is (= 0 (:value (get (pr/measures {:audit {} :failed 0 :failed-missing 0}) "prod-failures"))))))

(deftest tracking-baseline
  (is (= [{:key "audit:route-unmeasured" :ticket "BOXP-9" :since "2026-12-25" :baseline 7.0}
          {:key "ci-run:pr:self_hosted" :ticket "BOXP-922" :since nil :baseline nil}]
         (pr/tracking-rows "# x\n\n- audit:route-unmeasured → [[Tickets/BOXP-9|BOXP-9]]（起点 2026-12-25 値 7）\n- ci-run:pr:self_hosted → [[Tickets/BOXP-922|BOXP-922]]\n"))))

(deftest findings
  (let [base {:audit {} :audit-n {} :lead {} :failed 0 :deployments 100}
        ks (fn [m] (set (map :key (pr/findings (merge base m)))))]
    (is (= #{} (ks {})))
    (is (= #{"audit:sync-missing"} (ks {:audit {"audit:sync-missing" {:value 2 :text "x"} "audit:gap" {:value 0 :text "y"}}})))
    (is (= #{"prod-lead:merge-to-deploy"} (ks {:lead {:merge-to-deploy {:n 3 :p90 1800} :commit-to-merge {:n 3 :p50 86399}}})))
    (is (= #{} (ks {:lead {:merge-to-deploy {:n 2 :p90 9999}}})) "3 件未満は出さない")
    (is (= #{"prod-lead:commit-to-merge"} (ks {:lead {:commit-to-merge {:n 3 :p50 86400}}})))
    (is (= #{} (ks {:failed 1 :deployments 3})))
    (is (= #{} (ks {:failed 2 :deployments 100})))
    (is (= #{"prod-failures"} (ks {:failed 2 :deployments 40})))
    (testing "読めないときは 1 件だけ。0 件とは書かない"
      (is (= #{"prod-unreadable"} (set (map :key (pr/findings {:unreadable "Loki"}))))))))

(deftest recovery-count
  (let [five (apply evs (for [i (range 1 6)] (- T (* i D))))
        failed (fn [rec] (update five 2 assoc :failed? true :recovery-s rec)) ; 配備は T の 3 日前
        kind (fn [events f n p50] (:kind (cmp events 5 0 {:collector {:deployments 5 :excluded 0 :failed f :recoveries n :recovery-p50 p50 :origin (- T (* 60 D))}})))]
    (testing "仕様 8.3 の例: 復旧の件数と時間"
      (is (nil? (kind (failed 3600) 1 1 3600)))
      (is (= :recovery (kind (failed 3600) 1 0 nil)) "復旧の計上漏れ")
      (is (= :recovery (kind (failed 3600) 1 2 3600)) "復旧の重複")
      (is (= :recovery (kind (failed 3600) 1 1 7200)))
      (is (nil? (kind (failed 3600) 1 1 4100)) "10 分未満の差")
      (is (= :recovery (kind (failed 3600) 1 nil nil)) "原資料に復旧があるのに値なし")
      (is (= :recovery (kind five 0 1 60)) "原資料にない復旧")
      (is (= :outcome-unknown (kind five 0 nil nil)) "原資料に復旧がなくても、値なしを 0 件と一致とみなさない")
      (is (= :outcome-unknown (kind five nil nil nil)) "失敗も値なし")
      (is (= :outcome-unknown (kind five nil 0 nil)) "失敗だけ値なし")
      (is (nil? (kind five 0 0 nil)) "どちらも 0 件"))
    (testing "手当てが T より後の失敗は、T の時点では見えない"
      (let [late (failed (+ (* 3 D) 3600))]
        (is (nil? (kind late 0 0 nil)))
        (is (= :deploy-count (kind late 1 1 (+ (* 3 D) 3600))))))
    (testing "手当てが T の 2 分以内なら言い切れない"
      (is (= :edge (kind (failed (- (* 3 D) 30)) 0 0 nil)))
      (is (nil? (kind (failed (- (* 3 D) 30)) 1 1 (- (* 3 D) 30))))
      (is (= :edge (kind (failed (+ (* 3 D) 30)) 1 1 (+ (* 3 D) 30)))))
    (testing "期間より前の配備は、手当てが T の間際でも数えない"
      (is (= :deploy-count (kind (conj five {:app "x" :t (- T (* 7 D) 3600) :class :deployment :failed? true :recovery-s (+ (* 7 D) 3570)}) 1 0 nil))))))

(deftest incident-window
  (let [f (fn [& ms] (-> (pr/incidents (map inc-record ms) {:to T :now (+ T 3600)}) (update :deployment count) (update :bad-time #(mapv :id %))))]
    (testing "未来の時刻がある記録は 28 日の件数に入れず、別に出す"
      (doseq [k [:cause_deployed_at :detected :recovery_at]]
        (is (= {:total 1 :deployment 1 :non-deployment 0 :unconfirmed 0 :bad-time ["INC-2"]}
               (f {} {:id "INC-2" k (iso (+ T D))})) (str k))))
    (testing "T より後で読み取りより前は次の回に数える"
      (is (= {:total 0 :bad-time []} (select-keys (f {:cause_deployed_at (iso (+ T 600)) :detected (iso (+ T 700)) :recovery_at ""}) [:total :bad-time]))))
    (testing "時刻の読めない記録を黙って捨てない"
      (is (= ["INC-1"] (:bad-time (f {:cause_deployed_at "" :detected "きのう"})))))
    (testing "ほかの時刻が読めても、書いてあって読めない時刻があれば不正。空は「まだない」"
      (doseq [k [:cause_deployed_at :detected :recovery_at]]
        (is (= {:total 0 :bad-time ["INC-1"]} (select-keys (f {k "きのう"}) [:total :bad-time])) (str k))
        (is (= {:total 1 :bad-time []} (select-keys (f {k ""}) [:total :bad-time])) (str k))))
    (testing "合成の記録は見ない"
      (is (= [] (:bad-time (f {:synthetic "true" :detected (iso (+ T D))})))))))

(deftest missing-denominator
  (testing "失敗 2・配備の値なし: 例外にせず、所見も消えた扱いもしない"
    (let [t (pr/totals [{:deployments nil :failed 2}])
          p {:audit {} :lead {} :failed (:failed t) :failed-missing 0 :deployments (:failed-of t)}]
      (is (nil? (:failed-of t)))
      (is (= [] (pr/findings p)))
      (is (true? (pr/unjudged? p "prod-failures")))))
  (testing "一部の app だけ分母がなくても、ほかの app の配備で割らない"
    (is (nil? (:failed-of (pr/totals [{:deployments nil :failed 2} {:deployments 10 :failed 0}]))))))

(deftest unread-overlap
  (testing "仕様 8.3: 含む app のうち、期間内に読むファイルを求められず分類できなかった同期がある app だけ"
    (let [e (fn [t c] {:t t :class c})
          by {"root" [(e (- T 60) :deployment) (e (- T 90) :no-change)] "bad" [(e (- T 60) :unknown)]
              "old" [(e (- T (* 8 D)) :unknown)] "plain" [(e (- T 60) :unknown)]}
          f (fn [weeks] (pr/unread ["root" "bad" "old"] by (- T (* weeks 7 D)) T))]
      (is (= ["bad"] (f 1)) "含まない app（plain）は入れない")
      (is (= ["bad" "old"] (f 2)) "リードタイムから外すのは今週か前週"))))

(deftest median-at-the-edge
  (let [S (- T (* 7 D))
        c (fn [m] {:collector (merge {:excluded 0 :failed 0 :recoveries 0 :origin (- T (* 60 D))} m)})
        dep (fn [t & [m]] (merge {:app "x" :t t :class :deployment} m))
        lead (fn [t s] (dep t {:changes [{:sha "s" :time (- t s)}]}))
        fail (fn [t s] (dep t {:failed? true :recovery-s s}))]
    (testing "仕様 8.3 の例: 復旧は 1 件ずつだが、始まりの 30 秒後と 30 秒前に失敗した配備がある → 入れ替わり得る"
      (let [es [(fail (- S 30) 7200) (fail (+ S 30) 3600)] m {:deployments 1 :failed 1 :recoveries 1}]
        (is (= :edge (:kind (cmp es 1 0 (c (assoc m :recovery-p50 7200))))))
        (is (nil? (:kind (cmp es 1 0 (c (assoc m :recovery-p50 3600))))))
        (is (= :recovery (:kind (cmp es 1 0 (c m)))) "収集器の復旧時間だけが値なし → 境目によらず食い違い")))
    (testing "境目に復旧がなければ、今までどおり食い違い"
      (is (= :recovery (:kind (cmp [(dep (+ S 30)) (fail (- T D) 3600)] 2 0 (c {:deployments 2 :failed 1 :recoveries 1 :recovery-p50 7200}))))
          "境目の配備は失敗していない"))
    (testing "手当てが T の間際の復旧も境目"
      (is (= :edge (:kind (cmp [(fail (- T D) 3600) (fail (- T 7200) 7170)] 2 0 (c {:deployments 2 :failed 2 :recoveries 2 :recovery-p50 9000}))))))
    (testing "リードタイムも、境目に配備がある時だけ境目"
      (let [m {:deployments 1 :lead-p50 9000}]
        (is (= :edge (:kind (cmp [(lead (- S 30) 9000) (lead (+ S 30) 1000)] 1 0 (c m)))))
        (is (= :lead-time (:kind (cmp [(lead (- T D) 1000)] 1 0 (c m)))))))))

(deftest recovery-effect-needs-values
  (testing "仕様 8.7 の 4: 失敗か復旧の値がなく照合できない app がある週は、0 件を改善と書かない"
    (let [prod (fn [missing] {:audit {"audit:recovery" {:value 0 :text ""} "audit:gap" {:value 0 :text ""}} :outcome-missing missing})
          verdict (fn [missing k] (:verdict (pr/effect {:key k :baseline 2 :closed "2026-12-27"} "2027-01-03" (get (pr/measures (prod missing)) k))))]
      (is (= :improved (verdict [] "audit:recovery")))
      (is (= :undecided (verdict ["x"] "audit:recovery")))
      (is (= :improved (verdict ["x"] "audit:gap")) "ほかの照合は変えない")
      (is (true? (pr/unjudged? (prod ["x"]) "audit:recovery")))
      (is (false? (pr/unjudged? (prod []) "audit:recovery")))
      (is (false? (pr/unjudged? (prod ["x"]) "audit:gap")))))
  (testing "ほかの理由で照合不能・食い違いになった app でも、値がないことは分かる"
    (let [five (apply evs (for [i (range 1 6)] (- T (* i D)))) miss #(boolean (:outcome-missing? (cmp five %1 0 %2)))]
      (is (true? (miss 5 {:collector {:deployments 5 :excluded 0 :failed 0 :recoveries nil :origin (- T (* 60 D))}})))
      (is (true? (miss 5 {:ambiguous? true :collector {:deployments 5 :excluded 0 :failed nil :recoveries nil :origin (- T (* 60 D))}})))
      (is (false? (miss 5 nil))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
