#!/usr/bin/env bb
;; BOXP-852: scripts/renovate-coverage/lookup.bb の具体例テスト。
;; 期待値は仕様 (Obsidian Projects/renovate-coverage-audit/coverage-gate-spec.md 9 章) から取る。
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json])
(load-file (str (fs/normalize (fs/path *file* "../../lib/temp.bb"))))

(def script (str (fs/normalize (fs/path (fs/parent *file*) ".." ".." "scripts" "renovate-coverage" "lookup.bb"))))

(def failures (atom 0))
(defmacro check [label expr]
  `(let [v# (try ~expr (catch Exception e# (println "  error:" (ex-message e#)) false))]
     (if v#
       (println "ok  " ~label)
       (do (swap! failures inc) (println "FAIL" ~label)))))

(def now (java.time.Instant/parse "2026-11-30T00:00:00Z"))
(defn days-ago [n] (str (.minus now (java.time.Duration/ofDays n))))

(defn run-lookup
  "deps: [{..dep..}] (packageFile は k8s/a.yaml)。ledger: 例外台帳 YAML 文字列 or nil。report false なら report を置かない。config: Renovate 設定の文字列。"
  [deps ledger & {:keys [report config] :or {report true config "{}"}}]
  (let [dir (test-temp/dir {:prefix "rlookup-test"})
        rp (str (fs/path dir "report.json"))
        lp (str (fs/path dir "exceptions.yaml"))
        cp (str (fs/path dir "renovate.json5"))]
    (spit cp config)
    (when report
      (spit rp (json/generate-string
                {:repositories {:local {:packageFiles {:kubernetes [{:packageFile "k8s/a.yaml" :deps deps}]}}}})))
    (when ledger (spit lp ledger))
    (let [r (p/shell {:out :string :err :string :continue true}
                     "bb" script "--report" rp "--exceptions" lp "--config" cp "--now" (str now) "--json")
          parsed (try (json/parse-string (:out r) true) (catch Exception _ nil))]
      (assoc parsed :exit (:exit r) :raw (:out r) :stderr (:err r)))))

(def failing-dep
  {:depName "foo" :datasource "docker" :currentValue "1.0.0"
   :warnings [{:topic "foo" :message "Failed to look up docker package foo: no-result"}]})

(def ledger-foo
  "lookup-exceptions:\n  - dep: '^foo$'\n    path: 'k8s/**'\n    reason: r\n    alternative: a\n    review: v\n")

;; 例 L1: warnings あり・台帳なし → lookup-failure で exit 1
(let [res (run-lookup [failing-dep] nil)]
  (check "L1 exit 1" (= 1 (:exit res)))
  (check "L1 lookup-failure" (= ["foo"] (map :depName (:failures res)))))

;; 例 L2: 台帳 (4 欄) に当たる → known で exit 0
(let [res (run-lookup [failing-dep] ledger-foo)]
  (check "L2 exit 0" (= 0 (:exit res)))
  (check "L2 known" (= ["foo"] (map :depName (:known res))))
  (check "L2 failure なし" (empty? (:failures res))))

;; 例 L3: review の無い項目 → 台帳エラーで exit 1
(let [res (run-lookup [failing-dep] "lookup-exceptions:\n  - dep: '^foo$'\n    path: 'k8s/**'\n    reason: r\n    alternative: a\n")]
  (check "L3 exit 1" (= 1 (:exit res)))
  (check "L3 review 欠け" (some #(re-find #"missing review" %) (:errors res))))

;; 例 L4: どの lookup 失敗にも当たらない項目 → stale で exit 1
(let [res (run-lookup [{:depName "bar" :datasource "docker" :currentValue "1.0.0"}] ledger-foo)]
  (check "L4 exit 1" (= 1 (:exit res)))
  (check "L4 stale" (some #(re-find #"stale lookup-exceptions" %) (:errors res))))

;; 例 L5: 60 日前の更新 → 停滞候補 (報告のみ, exit 0)。10 日前・null は候補にしない
(let [res (run-lookup [{:depName "old" :currentValue "1.0.0" :updates [{:newVersion "2.0.0" :releaseTimestamp (days-ago 60)}]}
                       {:depName "new" :currentValue "1.0.0" :updates [{:newVersion "1.1.0" :releaseTimestamp (days-ago 10)}]}
                       {:depName "nots" :currentValue "1.0.0" :updates [{:newDigest "sha256:x" :releaseTimestamp nil}]}
                       {:depName "skip" :currentValue "1.0.0" :skipReason "disabled"
                        :updates [{:newVersion "2.0.0" :releaseTimestamp (days-ago 90)}]}]
                      nil)]
  (check "L5 exit 0" (= 0 (:exit res)))
  (check "L5 停滞候補は old だけ" (= ["old"] (map :depName (:stale-updates res))))
  (check "L5 pending は 3 依存 (skip を除く)" (= 3 (:pending res))))

;; 例 L6: report が無い → exit 2
(let [res (run-lookup [] nil :report false)]
  (check "L6 exit 2" (= 2 (:exit res))))


;; 例 L7: warnings は無いが updates の無い依存 (Updates undefined) → lookup-failure (codex review P1)
(let [res (run-lookup [{:depName "undef" :datasource "docker" :currentValue "1.0.0"}
                       {:depName "none" :datasource "docker" :currentValue "1.0.0" :updates []}
                       {:depName "skipped" :currentValue "1.0.0" :skipReason "unsupported-datasource"}]
                      nil)]
  (check "L7 exit 1" (= 1 (:exit res)))
  (check "L7 undef だけ失敗" (= ["undef"] (map :depName (:failures res))))
  (check "L7 理由 updates undefined" (re-find #"updates undefined" (str (:message (first (:failures res)))))))

;; 例 L8: 3 日待機で保留中 (pendingChecks) の更新に公開時刻が無い → 待っても解けないので一覧に出す (報告のみ, exit 0)
(let [res (run-lookup [{:depName "norelease" :datasource "git-refs" :currentValue "main"
                        :updates [{:updateType "digest" :newDigest "abc" :pendingChecks true}]}
                       {:depName "aging" :currentValue "1.0.0"
                        :updates [{:newVersion "1.1.0" :pendingChecks true :releaseTimestamp (days-ago 1)}]}
                       {:depName "free" :currentValue "1.0.0" :updates [{:newDigest "sha256:x" :releaseTimestamp nil}]}
                       {:depName "skip" :currentValue "1.0.0" :skipReason "disabled"
                        :updates [{:newVersion "2.0.0" :pendingChecks true}]}]
                      nil)]
  (check "L8 exit 0" (= 0 (:exit res)))
  (check "L8 公開時刻なしの保留は norelease だけ" (= ["norelease"] (map :depName (:unageable res))))
  (check "L8 新しい値" (= ["abc"] (:newVersions (first (:unageable res))))))
;; 例 L9: matchPackageNames に depName を書くと packageName (URL) に当たらず規則が黙って無効になる → 失敗
(let [dep {:depName "o/r" :packageName "https://github.com/o/r" :datasource "git-refs" :currentValue "main" :updates []}
      cfg #(str "{\n  // comment\n  packageRules: [\n    { matchPackageNames: [\n        \"" % "\",\n      ], automerge: false },\n  ],\n}\n")
      bad (run-lookup [dep] nil :config (cfg "o/r"))
      json-bad (run-lookup [dep] nil :config "{\"packageRules\":[{\"matchPackageNames\":[\"o/r\"]}]}")
      good (run-lookup [dep] nil :config (cfg "https://github.com/o/r"))
      both (run-lookup [dep {:depName "o/r" :packageName "o/r" :currentValue "1.0.0" :updates []}] nil :config (cfg "o/r"))]
  (check "L9 depName 指定は exit 1" (= 1 (:exit bad)))
  (check "L9 取り違えた名前と packageName" (= [{:name "o/r" :packageNames ["https://github.com/o/r"]}] (:dead-rule-names bad)))
  (check "L9 JSON の設定でも exit 1" (= 1 (:exit json-bad)))
  (check "L9 packageName 指定は exit 0" (and (= 0 (:exit good)) (= [] (:dead-rule-names good))))
  (check "L9 packageName が一致する依存もあれば対象外" (= 0 (:exit both))))
(println)
(if (zero? @failures)
  (println "all passed")
  (do (println @failures "failure(s)") (System/exit 1)))
