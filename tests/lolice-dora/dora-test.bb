#!/usr/bin/env bb
;; BOXP-762: lolice DORA 指標の判定（仕様: Obsidian Projects/lolice-dora-metrics/spec.md）。
;; 期待値は仕様の例と規則から書いたもので、実装の出力を写していない。
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[babashka.fs :as fs]
         '[clojure.string :as str])

(def root (-> *file* fs/parent fs/parent fs/parent))
(load-file (str (fs/path root "argoproj/prometheus-operator/lolice-dora/dora.clj")))
(alias 'dora 'lolice.dora)

(def H 3600)
(def D 86400)
(def lolice "https://github.com/boxp/lolice")
(def src [{:repo lolice :path "argoproj/x"}])

(defn rec [id t rev & {:keys [uid sources] :or {uid "u1" sources src}}]
  {:uid uid :app "x" :id id :t t :revisions (if (vector? rev) rev [rev]) :sources sources})

(defn fake-git
  "trees: {[rev path] tree}; changes: {[from to] [commit...]}; parents: {rev older-rev} の鎖で祖先を決める。"
  [{:keys [trees changes parents] :or {trees {} changes {} parents {}}}]
  {:tree (fn [rev path] (get trees [rev path]))
   :changes (fn [from to _paths] (get changes [from to] []))
   :ancestor? (fn [a b] (loop [c (get parents b)] (cond (nil? c) false (= c a) true :else (recur (get parents c)))))})

(defn classes [events] (mapv :class events))

(deftest classification-table
  (testing "仕様 1 の例の表"
    (let [git (fake-git {:trees {["A" "argoproj/x"] "t1" ["B" "argoproj/x"] "t1"
                                 ["C" "argoproj/x"] "t2"}})
          ev (dora/analyze [(rec 1 100 "A") (rec 2 200 "A") (rec 3 300 "B") (rec 4 400 "C") (rec 5 500 "X")] git)]
      (is (= [:baseline :resync :no-change :deployment :unknown] (classes ev)))))
  (testing "外部 chart は版が変われば配備、同じ版は resync"
    (let [chart [{:repo "https://charts.longhorn.io/" :chart "longhorn"}]
          ev (dora/analyze [(rec 1 100 "1.2.0" :sources chart) (rec 2 200 "1.3.0" :sources chart)
                            (rec 3 300 "1.3.0" :sources chart)] (fake-git {}))]
      (is (= [:baseline :deployment :resync] (classes ev)))))
  (testing "Helm の ref source は渡す values file だけを比べる（repo 全体を見ない）"
    (let [srcs [{:repo lolice :paths ["argoproj/x/values.yaml"]} {:repo "https://charts.example/" :chart "x"}]
          git (fake-git {:trees {["A" "argoproj/x/values.yaml"] "v1" ["B" "argoproj/x/values.yaml"] "v1"
                                 ["C" "argoproj/x/values.yaml"] "v2"}})
          ev (dora/analyze [(rec 1 100 ["A" "1.0"] :sources srcs) (rec 2 200 ["B" "1.0"] :sources srcs)
                            (rec 3 300 ["C" "1.0"] :sources srcs)] git)]
      (is (= [:baseline :no-change :deployment] (classes ev))))
    (let [srcs [{:repo lolice :paths []} {:repo "https://charts.example/" :chart "x"}]]
      (is (= [:baseline :no-change :deployment]
             (classes (dora/analyze [(rec 1 100 ["A" "1.0"] :sources srcs) (rec 2 200 ["B" "1.0"] :sources srcs)
                                     (rec 3 300 ["C" "2.0"] :sources srcs)] (fake-git {})))))))
  (testing "記録の順は id で決まる（入力の順に依らない）"
    (let [git (fake-git {:trees {["A" "argoproj/x"] "t1" ["B" "argoproj/x"] "t2"}})]
      (is (= [:baseline :deployment] (classes (dora/analyze [(rec 2 200 "B") (rec 1 100 "A")] git)))))))

(deftest gaps-and-recreation
  (let [git (fake-git {:trees {["A" "argoproj/x"] "t1" ["B" "argoproj/x"] "t2" ["C" "argoproj/x"] "t3"}})]
    (testing "id が飛んだら欠けの直後が新しい baseline"
      (is (= [:baseline :deployment :baseline] (classes (dora/analyze [(rec 1 100 "A") (rec 2 200 "B") (rec 5 300 "C")] git)))))
    (testing "uid が変わったら新しい baseline"
      (is (= [:baseline :deployment :baseline]
             (classes (dora/analyze [(rec 1 100 "A") (rec 2 200 "B") (rec 1 300 "C" :uid "u2")] git)))))
    (testing "観測起点は最後の baseline"
      (is (= 300 (dora/origin (dora/analyze [(rec 1 100 "A") (rec 2 200 "B") (rec 5 300 "C")] git)))))))

(def t0 (* 1000 D))

(defn chain-git
  "rev 列 [A B C ...] が順に main に積まれ、それぞれ tree が違う lolice の repo。"
  [revs changes]
  (fake-git {:trees (into {} (map-indexed (fn [i r] [[r "argoproj/x"] (str "t" i)]) revs))
             :parents (into {} (map vector (rest revs) revs))
             :changes changes}))

(deftest revert-example
  (testing "仕様 3.2 の例: d1 を d2 が revert、d3 は正常"
    (let [git (chain-git ["A" "B" "C" "D"]
                         {["A" "B"] [{:sha "b1" :subject "feat: x (#10)" :body "" :time (- (+ t0 (* 10 H)) 600)}]
                          ["B" "C"] [{:sha "c1" :subject "Revert \"feat: x (#10)\" (#11)" :body "Reverts boxp/lolice#10" :time (+ t0 (* 10 H) 900)}]
                          ["C" "D"] [{:sha "d1" :subject "feat: y (#12)" :body "" :time (+ t0 (* 11 H))}]})
          ev (dora/analyze [(rec 1 t0 "A") (rec 2 (+ t0 (* 10 H)) "B") (rec 3 (+ t0 (* 10 H) 1800) "C")
                            (rec 4 (+ t0 (* 12 H)) "D")] git)
          m (dora/window-metrics ev {:now (+ t0 D) :window-s (* 7 D) :lead-measurable? true})]
      (is (= 3 (:deployments m)))
      (is (= 1 (:failed m)))
      (is (= (/ 1.0 3) (:change-fail-ratio m)))
      (is (= {:revert 1 :hotfix 0 :rollback 0} (:rework m)))
      (is (= (/ 1.0 3) (:rework-ratio m)))
      (is (= {:n 1 :p50 1800} (:recovery m)))
      (is (= :partial (:coverage m)) "起点 t0 から 1 日しか観測していない")
      (is (= 1.0 (:observed-days m))))))

(deftest hotfix-and-sha-revert
  (let [git (chain-git ["A" "B" "C" "E"]
                       {["A" "B"] [{:sha "1111111aaaa" :subject "feat: x" :body "" :time t0}]
                        ["B" "C"] [{:sha "2222222bbbb" :subject "fix: x" :body "直す\n\nHotfix-For: 1111111" :time (+ t0 H)}]
                        ["C" "E"] [{:sha "3333333cccc" :subject "Revert \"fix: x\"" :body "This reverts commit 2222222bbbb." :time (+ t0 (* 2 H))}]})
        ev (dora/analyze [(rec 1 (- t0 100) "A") (rec 2 (+ t0 100) "B") (rec 3 (+ t0 H 100) "C") (rec 4 (+ t0 (* 3 H)) "E")] git)
        m (dora/window-metrics ev {:now (+ t0 (* 10 D)) :window-s (* 28 D) :lead-measurable? true})]
    (testing "hotfix trailer と sha の revert を関連づける"
      (is (= {:revert 1 :hotfix 1 :rollback 0} (:rework m)))
      (is (= 2 (:failed m)) "B（hotfix された）と C（revert された）")
      (is (= {:n 2 :p50 (- (+ t0 H 100) (+ t0 100))} (:recovery m)) "nearest-rank 中央値は短い方 3600"))))


;; 仕様 3.2 の 3b（BOXP-1443）: image の自動更新は Hotfix-For を書けないので、PR で書いた宣言を同じ意味に扱う。
(deftest declared-remediation
  (let [A "aaaaaaa1" B "bbbbbbb2"
        run (fn [decls fixed-t]
              (let [git (assoc (chain-git ["A" "B" "C"]
                                          {["A" "B"] [{:sha A :subject "build: automatic update of x" :body "" :time t0}]
                                           ["B" "C"] [{:sha B :subject "build: automatic update of x" :body "" :time (+ t0 H)}]})
                               :remediations decls)
                    ev (dora/analyze [(rec 1 (- t0 100) "A") (rec 2 t0 "B") (rec 3 fixed-t "C")] git)
                    m (dora/window-metrics ev {:now (+ t0 (* 10 D)) :window-s (* 28 D) :lead-measurable? true})]
                [(:failed m) (:hotfix (:rework m)) (:recovery m)]))
        decl {:app "x" :failed "aaaaaaa" :fixed "bbbbbbb" :incident "INC-1" :reason "r"}]
    (is (= [1 1 {:n 1 :p50 (* 9 H)}] (run [decl] (+ t0 (* 9 H)))) "宣言あり → 失敗 1・hotfix 1・復旧 9 時間")
    (is (= [0 0 {:n 0}] (run nil (+ t0 (* 9 H)))) "宣言なし → 見えない")
    (is (= [0 0 {:n 0}] (run [(assoc decl :app "y")] (+ t0 (* 9 H)))) "ほかの app の宣言は効かない")
    (is (= [0 0 {:n 0}] (run [(assoc decl :fixed "ccccccc")] (+ t0 (* 9 H)))) "直した commit が配備にない")
    (is (= [0 1 {:n 0}] (run [decl] (+ t0 (* 8 D)))) "8 日後の直し → 失敗にしない（手直しには数える）")))

(deftest read-remediations
  (let [ok {:app "x" :failed "aaaaaaa" :fixed "bbbbbbb" :incident "INC-1" :reason "r"}
        read* (fn [ls body] (dora/read-remediations (fn [cmd & _] (case cmd "ls-tree" ls "cat-file" body))))
        ls "100644 blob 0123456789abcdef0123456789abcdef01234567\tdocs/dora/remediations.edn\n"]
    (is (= [ok] (read* ls (pr-str [ok]))))
    (is (= [] (read* "" nil)) "ファイルがない → 宣言なし")
    (testing "読めない・形が違う → 宣言なしにせず失敗"
      (is (thrown? Exception (read* nil nil)))
      (is (thrown? Exception (read* ls nil)))
      (doseq [bad ["" "[{" "{}" (pr-str [(dissoc ok :reason)]) (pr-str [(assoc ok :reason " ")]) (pr-str [(assoc ok :failed "abc")])
                   (pr-str [(assoc ok :fixed "zzzzzzz")]) (pr-str [(assoc ok :incident "BOXP-1")]) (pr-str [(assoc ok :x 1)])]]
        (is (thrown? Exception (read* ls bad)) bad)))
    (testing "repo にある宣言の形が正しい（壊れたまま main に入ると収集が止まる）"
      (is (vector? (dora/parse-remediations (slurp (str (fs/path root dora/remediations-path)))))))))

(deftest rollback
  (testing "古い commit へ戻した同期は rollback。間の配備が失敗"
    (let [git (chain-git ["A" "B" "C"] {["A" "B"] [{:sha "b" :subject "x" :body "" :time t0}]
                                        ["B" "C"] [{:sha "c" :subject "y" :body "" :time t0}]})
          ev (dora/analyze [(rec 1 t0 "A") (rec 2 (+ t0 H) "B") (rec 3 (+ t0 (* 2 H)) "C") (rec 4 (+ t0 (* 3 H)) "A")] git)
          m (dora/window-metrics ev {:now (+ t0 (* 8 D)) :window-s (* 28 D) :lead-measurable? true})]
      (is (= [:baseline :deployment :deployment :deployment] (classes ev)))
      (is (= {:revert 0 :hotfix 0 :rollback 1} (:rework m)))
      (is (= 2 (:failed m)) "B と C が戻された")))
  (testing "同じ tree に戻る新しい commit（replicas 0⇔1）は rollback ではない"
    (let [git (fake-git {:trees {["A" "argoproj/x"] "t0" ["B" "argoproj/x"] "t1" ["C" "argoproj/x"] "t0"}
                         :parents {"B" "A" "C" "B"}
                         :changes {["A" "B"] [{:sha "b" :subject "replicas 0 (#1)" :body "" :time t0}]
                                   ["B" "C"] [{:sha "c" :subject "replicas 1 (#2)" :body "" :time t0}]}})
          ev (dora/analyze [(rec 1 t0 "A") (rec 2 (+ t0 H) "B") (rec 3 (+ t0 (* 2 H)) "C")] git)
          m (dora/window-metrics ev {:now (+ t0 D) :window-s (* 7 D) :lead-measurable? true})]
      (is (= 0 (:failed m)))
      (is (= {:revert 0 :hotfix 0 :rollback 0} (:rework m))))))

(deftest revert-outside-7-days
  (testing "7 日より前の配備の revert は rework だけ数え、失敗と復旧は出さない"
    (let [git (chain-git ["A" "B" "C"]
                         {["A" "B"] [{:sha "b" :subject "feat (#10)" :body "" :time t0}]
                          ["B" "C"] [{:sha "c" :subject "Revert \"feat (#10)\" (#11)" :body "" :time t0}]})
          ev (dora/analyze [(rec 1 t0 "A") (rec 2 (+ t0 H) "B") (rec 3 (+ t0 (* 9 D)) "C")] git)
          m (dora/window-metrics ev {:now (+ t0 (* 10 D)) :window-s (* 28 D) :lead-measurable? true})]
      (is (= {:revert 1 :hotfix 0 :rollback 0} (:rework m)))
      (is (= 0 (:failed m)))
      (is (= {:n 0} (:recovery m)))
      (is (= :no-target (get-in m [:status :recovery-time]))))))

(deftest lead-time
  (testing "変更ごとの deployedAt − 変更の時刻。中央値・90 パーセンタイルは nearest-rank、負は 0"
    (let [deploy (+ t0 (* 10 H))
          git (chain-git ["A" "B"] {["A" "B"] (vec (for [h [1 2 3 4 11]] {:sha (str "s" h) :subject "c" :body "" :time (- deploy (* h H))}))})
          ev (dora/analyze [(rec 1 t0 "A") (rec 2 deploy "B")] git)
          m (dora/window-metrics ev {:now (+ t0 (* 5 D)) :window-s (* 28 D) :lead-measurable? true})]
      (is (= {:n 5 :p50 (* 3 H) :p90 (* 11 H)} (:lead m)))))
  (testing "PR の変更時刻は PR の commit のうち最も早い author 時刻。なければ commit の時刻"
    (is (= 50 (dora/change-time {:subject "feat (#7)" :author-time 100} {7 50})))
    (is (= 100 (dora/change-time {:subject "feat (#7)" :author-time 100} {})))
    (is (= 100 (dora/change-time {:subject "build: automatic update of x" :author-time 100} {7 50}))))
  (testing "負のリードタイムは 0"
    (let [git (chain-git ["A" "B"] {["A" "B"] [{:sha "s" :subject "c" :body "" :time (+ t0 (* 2 H))}]})
          m (dora/window-metrics (dora/analyze [(rec 1 t0 "A") (rec 2 (+ t0 H) "B")] git)
                                 {:now (+ t0 D) :window-s (* 7 D) :lead-measurable? true})]
      (is (= {:n 1 :p50 0 :p90 0} (:lead m))))))

(deftest statuses
  (let [git (chain-git ["A" "B"] {["A" "B"] [{:sha "s" :subject "c" :body "" :time t0}]})]
    (testing "観測起点が期間より前で配備 0 件なら頻度は本当の 0、他は no_target"
      (let [m (dora/window-metrics (dora/analyze [(rec 1 t0 "A")] git)
                                   {:now (+ t0 (* 30 D)) :window-s (* 7 D) :lead-measurable? true})]
        (is (= :full (:coverage m)))
        (is (= 0 (:deployments m)))
        (is (= 0.0 (:per-day m)))
        (is (= {:deployment-frequency :measured :lead-time :no-target :change-fail-rate :no-target
                :recovery-time :no-target :rework-rate :no-target} (:status m)))
        (is (nil? (:change-fail-ratio m)) "対象 0 件の割合は 0 ではなく出さない")))
    (testing "記録がなければ unobserved で値を出さない"
      (let [m (dora/window-metrics [] {:now t0 :window-s (* 7 D) :lead-measurable? true})]
        (is (= :unobserved (:coverage m)))
        (is (nil? (:deployments m)))
        (is (every? #{:unobserved} (vals (:status m))))))
    (testing "期間の途中から観測した配備ありの app は partial"
      (let [m (dora/window-metrics (dora/analyze [(rec 1 t0 "A") (rec 2 (+ t0 H) "B")] git)
                                   {:now (+ t0 (* 2 D)) :window-s (* 7 D) :lead-measurable? true})]
        (is (= :partial (get-in m [:status :deployment-frequency])))
        (is (= :partial (get-in m [:status :lead-time])))
        (is (= 0.5 (:per-day m)))))
    (testing "lolice の source がない app のリードタイムは unmeasured"
      (let [m (dora/window-metrics (dora/analyze [(rec 1 t0 "A") (rec 2 (+ t0 H) "B")] git)
                                   {:now (+ t0 (* 5 D)) :window-s (* 28 D) :lead-measurable? false})]
        (is (= :unmeasured (get-in m [:status :lead-time])))
        (is (nil? (:lead m)))))
    (testing "除外した同期を理由別に数える（観測範囲内）"
      (let [git2 (fake-git {:trees {["A" "argoproj/x"] "t1" ["B" "argoproj/x"] "t1"}})
            m (dora/window-metrics (dora/analyze [(rec 1 t0 "A") (rec 2 (+ t0 H) "A") (rec 3 (+ t0 (* 2 H)) "B") (rec 4 (+ t0 (* 3 H)) "Z")] git2)
                                   {:now (+ t0 D) :window-s (* 7 D) :lead-measurable? true})]
        (is (= {:resync 1 :no-change 1 :unknown 1} (:excluded m)))
        (is (= 0 (:deployments m)))))))

(deftest no-link-across-baseline
  (testing "仕様 2: 観測起点（baseline）より前の配備は、後の手当ての相手にしない（Application 再作成・履歴欠落）"
    (let [git (chain-git ["A" "B" "C"]
                         {["A" "B"] [{:sha "b1" :subject "feat: x (#10)" :body "" :time t0}]
                          ["B" "C"] [{:sha "c1" :subject "Revert \"feat: x (#10)\" (#11)" :body "Reverts boxp/lolice#10" :time (+ t0 (* 3 H))}]})
          ev (dora/analyze [(rec 1 t0 "A") (rec 2 (+ t0 H) "B")
                            (rec 1 (+ t0 (* 2 H)) "B" :uid "u2") (rec 2 (+ t0 (* 4 H)) "C" :uid "u2")] git)]
      (is (= [:baseline :deployment :baseline :deployment] (classes ev)))
      (is (not-any? :failed? ev) "u1 の B は u2 の revert と関連づけない")
      (is (= :revert (:rework (last ev))) "revert 自体は手直しとして残る"))))

(deftest changes-unknown
  (testing "仕様 3.1 の 5: source の 1 つでも git log が失敗したら、変更一覧は空でなく不明（部分的な一覧で計測済みにしない）"
    (let [srcs [{:repo lolice :path "argoproj/x"} {:repo lolice :path "argoproj/y"}]
          git (assoc (fake-git {:trees {["A" "argoproj/x"] "t1" ["B" "argoproj/x"] "t2"
                                        ["A" "argoproj/y"] "u1" ["B" "argoproj/y"] "u2"}})
                     :changes (fn [from to [p]]
                                (when (= p "argoproj/x")
                                  (vec (for [h [1 2 3]] {:sha (str "s" h) :subject "c" :body "" :time (- t0 (* h H))})))))
          ev (dora/analyze [(rec 1 (- t0 D) ["A" "A"] :sources srcs) (rec 2 t0 ["B" "B"] :sources srcs)] git)
          d (last ev)
          m (dora/window-metrics ev {:now (+ t0 D) :window-s (* 7 D) :lead-measurable? true})]
      (is (= :deployment (:class d)) "配備としては数える")
      (is (nil? (:changes d)) "部分的な 3 commit を変更一覧にしない")
      (is (= 1 (:deployments m)))
      (is (= 1 (:changes-unknown m)))
      (is (nil? (:lead m)))
      (is (nil? (:change-fail-ratio m)))
      (is (nil? (:rework-ratio m)))
      (is (= {:deployment-frequency :partial :lead-time :incomplete :change-fail-rate :incomplete
              :recovery-time :incomplete :rework-rate :incomplete} (:status m)))
      (is (re-find #"(?m)^lolice_dora_changes_unknown_deployments\{app=\"x\",window=\"7d\"\} 1$"
                   (dora/render {:now 1 :last-success 1 :ok true :records 2 :hotfix-since 0
                                 :apps [{:app "x" :source-kind "lolice_git" :origin 0 :windows {"7d" m}}]})))))
  (testing "取得できた配備しかなければ incomplete にしない（空の一覧 = 本当に変更 commit なし）"
    (let [git (fake-git {:trees {["A" "argoproj/x"] "t1" ["B" "argoproj/x"] "t2"}})
          m (dora/window-metrics (dora/analyze [(rec 1 (- t0 D) "A") (rec 2 t0 "B")] git)
                                 {:now (+ t0 D) :window-s (* 7 D) :lead-measurable? true})]
      (is (= 0 (:changes-unknown m)))
      (is (= :partial (get-in m [:status :change-fail-rate]))))))

(deftest ancestor-unknown
  (testing "仕様 3.1 の 5: rollback の判定で git が祖先関係を答えられない（nil）なら、rollback でないとせず不明にする"
    (let [git (assoc (fake-git {:trees {["A" "argoproj/x"] "t1" ["B" "argoproj/x"] "t2"}})
                     :ancestor? (fn [_ _] nil))
          ev (dora/analyze [(rec 1 (- t0 D) "A") (rec 2 t0 "B")] git)
          m (dora/window-metrics ev {:now (+ t0 D) :window-s (* 7 D) :lead-measurable? true})]
      (is (= :deployment (:class (last ev))))
      (is (= 1 (:changes-unknown m)))
      (is (= :incomplete (get-in m [:status :change-fail-rate])))
      (is (= :incomplete (get-in m [:status :rework-rate]))))))

(deftest exposition
  (testing "対象 0 件の割合の行は出さず、状態の行は出す"
    (let [txt (dora/render {:now 1000 :last-success 1000 :ok true :records 1 :hotfix-since 900
                            :apps [{:app "x" :source-kind "lolice_git" :origin 100
                                    :windows {"7d" (dora/window-metrics [] {:now 1000 :window-s (* 7 D) :lead-measurable? true})}}]})]
      (is (re-find #"(?m)^lolice_dora_metric_status\{app=\"x\",window=\"7d\",metric=\"change_fail_rate\",status=\"unobserved\"\} 1$" txt))
      (is (not (re-find #"lolice_dora_change_fail_ratio\{" txt)))
      (is (re-find #"(?m)^lolice_dora_collector_last_run_ok 1$" txt)))))

(deftest ref-source-without-values-file
  (testing "仕様 3.1 の 6: values file を渡さない ref source は lolice の変更を持たない（repo 全体の git log をしない）"
    (let [asked (atom [])
          srcs [{:repo lolice :paths []} {:repo "https://charts.example/" :chart "x"}]
          git {:tree (fn [_ _] "t") :ancestor? (fn [_ _] false)
               :changes (fn [from to paths] (swap! asked conj paths)
                          [{:sha "s1" :subject "unrelated" :body "" :time 50}])}
          ev (dora/analyze [(rec 1 100 ["A" "1.0"] :sources srcs) (rec 2 200 ["B" "2.0"] :sources srcs)] git)
          d (second ev)]
      (is (= :deployment (:class d)))
      (is (= [] (:changes d)))
      (is (not (:changes-unknown? d)))
      (is (not-any? empty? @asked)))))

;; 仕様 1 の 3b・1.1: path がほかの app を含む app は、kustomization が読むファイルだけを比べる。

(defn fake-repo
  "commits: [[rev {path content}] ...]（古い順、その時点の全ファイル。content が [:link s] なら symlink）。
  変更は、内容が変わった path を触れた commit として、渡された path（ディレクトリも可）で絞る。"
  [commits]
  (let [by (into {} commits) order (mapv first commits)
        dirs (fn [p] (rest (take-while seq (iterate #(if-let [i (str/last-index-of % "/")] (subs % 0 i) "") p))))
        files (fn [rev] (when-let [t (by rev)]
                          (merge (into {} (for [p (keys t) d (dirs p)] [d {:type "tree" :mode "040000" :sha d}]))
                                 (into {} (for [[p c] t] [p {:type "blob" :mode (if (vector? c) "120000" "100644") :sha (str "blob:" (if (vector? c) (second c) c))}])))))
        blob (fn [sha] (subs sha 5))
        idx #(.indexOf ^java.util.List order %)]
    {:tree (fn [rev path] (when-let [t (by rev)] (or (not-empty (into (sorted-map) (filter #(str/starts-with? (key %) (str path "/")) t))) :absent)))
     :read-files (fn [rev path app] (dora/read-files {:files files :blob blob} rev path app))
     :changes (fn [from to paths]
                (vec (for [i (range (inc (idx from)) (inc (idx to)))
                           :let [a (by (order (dec i))) b (by (order i))
                                 touched (filter #(not= (get a %) (get b %)) (distinct (concat (keys a) (keys b))))]
                           :when (some (fn [f] (some #(or (= f %) (str/starts-with? f (str % "/"))) paths)) touched)]
                       {:sha (order i) :subject (order i) :body "" :time 0})))
     :ancestor? (fn [a b] (<= (idx a) (idx b)))}))

(def root-files
  {"argoproj/kustomization.yaml" "resources:\n- x/application.yaml\n"
   "argoproj/x/application.yaml" "a1" "argoproj/x/kustomization.yaml" "resources: [deployment.yaml]" "argoproj/x/deployment.yaml" "d1"
   "argoproj/y/application.yaml" "y1"})
(def backup-files
  {"argoproj/b/kustomization.yaml" "namespace: b\nresources:\n  - relay.yaml\nconfigMapGenerator:\n  - name: s\n    files:\n      - scripts/consent.clj\n"
   "argoproj/b/relay.yaml" "r1" "argoproj/b/scripts/consent.clj" "c1" "argoproj/b/scripts/verify-fsck.sh" "v1"
   "argoproj/b/target/volume-x.yaml" "t1"})

(defn run-app
  "app の path を nested として、commits を 1 つずつ同期した分類と変更。"
  [app path others commits]
  (let [ev (dora/analyze (map-indexed (fn [i [rev]] {:uid "u" :app app :id (inc i) :t (* 100 (inc i)) :revisions [rev] :sources [{:repo lolice :path path}]}) commits)
                         (fake-repo commits) others)]
    (mapv (juxt :class #(when (:changes %) (mapv :sha (:changes %)))) (rest ev))))
(defn root-app [& steps] (run-app "argocd-apps" "argoproj" ["argoproj/x"] (map-indexed (fn [i f] [(str "R" i) f]) (reductions merge root-files steps))))
(defn backup-app [& steps] (run-app "b" "argoproj/b" ["argoproj/b/target"] (map-indexed (fn [i f] [(str "R" i) f]) (reductions merge backup-files steps))))

(deftest nested-target
  (is (dora/contains-path? "argoproj" "argoproj/x"))
  (is (dora/contains-path? "argoproj/" "argoproj/x/"))
  (is (not (dora/contains-path? "argoproj/x" "argoproj/x/")) "同じ path")
  (is (not (dora/contains-path? "argoproj/a" "argoproj/ab")) "名前の前半だけが同じ")
  (is (= #{"argoproj/x" "argoproj/b"}
         (set (dora/other-paths {"me" [{:repo lolice :path "argoproj"}] "x" [{:repo lolice :path "argoproj/x"}] "b" [{:repo lolice :path "argoproj/b"}]
                                 "ext" [{:repo "https://example.com/r.git" :path "argoproj/z"}] "ref" [{:repo lolice :paths ["argoproj/v.yaml"]}]} "me")))
      "自分とほかの repo は見ない"))

(deftest nested-examples
  (testing "仕様 1.1 の表（argocd-apps）"
    (is (= [[:no-change nil]] (root-app {"argoproj/x/deployment.yaml" "d2"})))
    (is (= [[:deployment ["R1"]]] (root-app {"argoproj/x/application.yaml" "a2"})))
    (is (= [[:deployment ["R1"]]] (root-app {"argoproj/kustomization.yaml" "resources:\n- x/application.yaml\n- y/application.yaml\n"})))
    (is (= [[:unknown nil]] (root-app {"argoproj/kustomization.yaml" "resources:\n- x/application.yaml\nhelmCharts: []\n"}))))
  (testing "仕様 1.1 の表（codex-drive-backup）"
    (is (= [[:no-change nil]] (backup-app {"argoproj/b/target/volume-x.yaml" "t2"})))
    (is (= [[:deployment ["R1"]]] (backup-app {"argoproj/b/scripts/consent.clj" "c2"})))
    (is (= [[:no-change nil]] (backup-app {"argoproj/b/scripts/verify-fsck.sh" "v2"})))
    (is (= [[:deployment ["R1"]]] (backup-app {"argoproj/b/.argocd-source-b.yaml" "kustomize: 1"})) "無しから作る")
    (is (= [[:no-change nil]] (backup-app {"argoproj/b/.argocd-source-c.yaml" "1"})) "別の app の名前"))
  (testing "ほかの app を含まない app は、今までどおり tree で比べる"
    (is (= [[:deployment ["R1"]]] (run-app "b" "argoproj/b" ["argoproj/bb"] [["R0" backup-files] ["R1" (assoc backup-files "argoproj/b/scripts/verify-fsck.sh" "v2")]])))))

(deftest nested-changes
  (let [step (fn [& ms] (reductions merge root-files ms))
        sync-ends (fn [files] (let [cs (map-indexed (fn [i f] [(str "R" i) f]) files) l (last cs)]
                                (mapv :sha (:changes (last (dora/analyze [{:uid "u" :app "argocd-apps" :id 1 :t 1 :revisions ["R0"] :sources [{:repo lolice :path "argoproj"}]}
                                                                          {:uid "u" :app "argocd-apps" :id 2 :t 2 :revisions [(first l)] :sources [{:repo lolice :path "argoproj"}]}]
                                                                         (fake-repo cs) ["argoproj/x"]))))))]
    (testing "仕様 3.1 の 1 の例: 1 回の同期に 2 commit → application.yaml の commit だけ"
      (is (= ["R2"] (sync-ends (step {"argoproj/x/deployment.yaml" "d2"} {"argoproj/x/application.yaml" "a2"})))))
    (testing "app の削除は、前の側で読んでいたファイルを消した commit も入る"
      (let [out (assoc root-files "argoproj/kustomization.yaml" "resources: []")]
        (is (= ["R1" "R2"] (sync-ends [root-files out (dissoc out "argoproj/x/application.yaml")])))))
    (testing "path の作成・削除は 3a と同じ"
      (is (= [[:deployment ["R1"]] [:deployment ["R2"]] [:no-change nil]]
             (run-app "argocd-apps" "argoproj" ["argoproj/x"] [["R0" {"README" "r"}] ["R1" root-files] ["R2" {"README" "r"}] ["R3" {"README" "s"}]]))))))

(deftest files-read-by-kustomization
  (let [
        rf (fn [files & [path]] ((:read-files (fake-repo [["R" files]])) "R" (or path "p") "a"))
        ks (fn [files] (let [r (rf files)] (if (map? r) (set (keys r)) r)))
        k "p/kustomization.yaml"]
    (testing "ディレクトリの中・path の外・各種の指し方をたどる"
      (is (= #{k "p/base/kustomization.yml" "p/base/d.yaml" "o/x.yaml" "p/c/Kustomization" "p/t.yaml" "p/p1.yaml" "p/p2.yaml" "p/p3.yaml" "p/f1" "p/f2" "p/e1" "p/e2" "p/.argocd-source.yaml"}
             (ks {k (str "resources: [base, ../o/x.yaml]\ncomponents: [./c/]\ntransformers: [t.yaml]\npatches: [{path: p1.yaml}, {patch: 'x: 1', target: {kind: A}}]\n"
                         "patchesJson6902: [{path: p2.yaml, target: {kind: A}}]\npatchesStrategicMerge:\n- p3.yaml\n- |\n  kind: A\n  x: 1\n"
                         "configMapGenerator: [{name: c, files: [key=f1], literals: [a=b]}]\nsecretGenerator: [{name: s, files: [f2], envs: [e1], env: e2}]\nimages: []\nlabels: []\nreplicas: []\n")
                  "p/base/kustomization.yml" "resources: [d.yaml]" "p/base/d.yaml" "d" "p/base/unused" "u" "o/x.yaml" "x" "p/c/Kustomization" "kind: Component"
                  "p/t.yaml" "" "p/p1.yaml" "" "p/p2.yaml" "" "p/p3.yaml" "" "p/f1" "" "p/f2" "" "p/e1" "" "p/e2" "" "p/.argocd-source.yaml" "" "p/unused.yaml" ""}))))
    (testing "URL はファイルとして扱わない"
      (is (= #{k} (ks {k "resources: ['https://example.com/a.yaml', 'github.com/o/r//d?ref=v1', 'git@github.com:o/r.git']"}))))
    (testing "revision がない・path がない"
      (is (nil? ((:read-files (fake-repo [["R" {k ""}]])) "X" "p" "a")))
      (is (= :absent (rf {k "resources: []"} "q"))))
    (testing "求められないものは unknown（nil）"
      (doseq [[why files] {"kustomization がない" {"p/a.yaml" "a"}
                           "2 つある" {k "resources: []" "p/kustomization.yml" "resources: []"}
                           "YAML でない" {k "a: [b"}
                           "中身が空" {k ""}
                           "知らないキー" {k "resources: []\ncrds: [a.yaml]" "p/a.yaml" "a"}
                           "generator の知らないキー" {k "configMapGenerator: [{name: a, fromDir: d}]"}
                           "指す先がない" {k "resources: [a.yaml]"}
                           "一覧でない" {k "resources: a.yaml" "p/a.yaml" "a"}
                           "文字でない参照" {k "resources: [{a: 1}]"}
                           "指すディレクトリに kustomization がない" {k "resources: [d]" "p/d/a.yaml" "a"}
                           "repo の外" {k "resources: [../../a.yaml]" "a.yaml" "a"}
                           "symlink" {k "resources: [a.yaml]" "p/a.yaml" [:link "b.yaml"] "p/b.yaml" "b"}
                           "kustomization が symlink" {k [:link "x"]}
                           "参照の輪" {k "resources: [d]" "p/d/kustomization.yaml" "resources: [..]"}
                           "files がディレクトリ" {k "configMapGenerator: [{name: a, files: [d]}]" "p/d/a" "a"}}]
        (is (nil? (rf files)) why)))
    (testing "中身を読めない（取得の失敗）→ unknown"
      (is (nil? (dora/read-files {:files (constantly {"p" {:type "tree"} k {:type "blob" :mode "100644" :sha "s"}}) :blob (constantly nil)} "R" "p" "a"))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
