#!/usr/bin/env bb
;; BOXP-852: scripts/renovate-coverage/lookup.bb の具体例テスト。
;; 期待値は仕様 (Obsidian Projects/renovate-coverage-audit/coverage-gate-spec.md 9 章) から取る。
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json])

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
  (let [dir (fs/create-temp-dir {:prefix "rlookup-test"})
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

;; ---- 配布元 (Galaxy) 停止時の部分集計 (BOXP-1495)。lookup.sh を偽の npx で動かし、実行回数・host rule・終了値を見る ----
(def script-dir (str (fs/parent script)))
(def galaxy-url "https://galaxy.ansible.com/api/v3/plugin/ansible/content/published/collections/index/ansible/posix/")

(defn host-error [& {:keys [url status host-type package]
                     :or {url galaxy-url status 503 host-type "galaxy-collection" package "ansible.posix"}}]
  {:msg "Host error" :level 40 :hostType host-type :packageName package
   :err {:name "HTTPError" :options {:url url} :response {:statusCode status :body "RAW-BODY"}}})

(defn aborted [& problems] {:problems [] :repositories {:local {:problems problems :branches [] :packageFiles {}}}})

(defn galaxy-dep [n]
  {:depName n :packageName n :datasource "galaxy-collection" :currentValue ">=1.0.0" :updates []
   :warnings [{:topic n :message (str "Failed to look up galaxy-collection package " n ": no-result")}]})

(def npm-old {:depName "is-number" :datasource "npm" :currentValue "6.0.0"
              :updates [{:newVersion "7.0.0" :releaseTimestamp "2018-07-04T15:08:58.238Z"}]})

(defn partial-report [galaxy & {:keys [problems] :or {problems []}}]
  {:repositories {:local {:problems problems
                          :packageFiles (cond-> {:npm [{:packageFile "package.json" :deps [npm-old]}]}
                                          galaxy (assoc :ansible-galaxy [{:packageFile "ansible/requirements.yml" :deps galaxy}]))}}})

(def galaxy-3 (mapv galaxy-dep ["community.general" "ansible.posix" "kubernetes.core"]))

(defn run-sh
  "reports: n 回目の renovate が書く report (:crash なら異常終了)。→ {:exit :out :rules [n 回目の RENOVATE_HOST_RULES ..]}"
  [reports & {:keys [ledger args env] :or {args []}}]
  (let [dir (str (fs/create-temp-dir {:prefix "rlookup-sh"}))
        at #(str (fs/path dir %))]
    (try
      (fs/create-dirs (at "repo/scripts"))
      (fs/create-dirs (at "repo/.github"))
      (fs/create-dirs (at "bin"))
      (fs/copy-tree script-dir (at "repo/scripts/renovate-coverage"))
      (spit (at "repo/renovate.json") "{}")
      (when ledger (spit (at "repo/.github/renovate-coverage-exceptions.yaml") ledger))
      (p/shell {:out :string :err :string} "git" "init" "-q" (at "repo"))
      (doseq [[i r] (map-indexed vector reports)]
        (spit (at (str "report-" (inc i))) (if (= :crash r) "crash" (json/generate-string r))))
      (spit (at "bin/npx")
            (str "#!/usr/bin/env bash\nset -eu\nd='" dir "'\n"
                 "echo \"${RENOVATE_HOST_RULES:-}\" >>\"$d/rules\"\n"
                 "src=\"$d/report-$(wc -l <\"$d/rules\" | tr -d ' ')\"\n"
                 "[ \"$(cat \"$src\")\" != crash ] || exit 1\n"
                 "for a in \"$@\"; do case \"$a\" in --report-path=*) cp \"$src\" \"${a#--report-path=}\" ;; esac; done\n"))
      (fs/set-posix-file-permissions (at "bin/npx") "rwxr-xr-x")
      (let [r (apply p/shell {:out :string :err :string :continue true
                              :extra-env (merge {"PATH" (str (at "bin") ":" (System/getenv "PATH"))
                                                 "GITHUB_STEP_SUMMARY" (at "summary")}
                                                env)}
                     (at "repo/scripts/renovate-coverage/lookup.sh") args)]
        {:exit (:exit r) :out (:out r) :all (str (:out r) (:err r))
         :summary (if (fs/exists? (at "summary")) (slurp (at "summary")) "")
         :json (try (json/parse-string (:out r) true) (catch Exception _ nil))
         :rules (vec (.split (slurp (at "rules")) "\n" -1))})
      (finally (fs/delete-tree dir)))))

(defn calls [res] (dec (count (:rules res))))
(def rule [{:matchHost "galaxy.ansible.com" :enabled false}])

;; 例 L10: Galaxy の 503 → 1 回だけ取り直し、残りの結果を出して exit 1
(let [res (run-sh [(aborted (host-error)) (partial-report galaxy-3)] :args ["--json"])
      md (run-sh [(aborted (host-error)) (partial-report galaxy-3)])]
  (check "L10 exit 1" (= [1 1] (map :exit [res md])))
  (check "L10 実行は 2 回" (= 2 (calls res)))
  (check "L10 1 回目は host rule なし、2 回目は Galaxy だけ止める"
         (and (= "" (first (:rules res))) (= rule (json/parse-string (second (:rules res)) true))))
  (check "L10 Galaxy の 3 依存は lookup 失敗" (= #{"community.general" "ansible.posix" "kubernetes.core"}
                                             (set (map :depName (:failures (:json res))))))
  (check "L10 停滞候補は残る" (= ["is-number"] (map :depName (:stale-updates (:json res)))))
  (check "L10 部分集計の情報" (= {:host "galaxy.ansible.com" :status 503 :unavailable 3} (:partial (:json res))))
  (check "L10 表示に部分集計・配布元・応答・不明" (every? #(re-find % (:out md)) [#"部分集計" #"galaxy\.ansible\.com" #"503" #"不明" #"3 依存"]))
  (check "L10 job summary にも出る" (re-find #"部分集計" (:summary md)))
  (check "L10 生の report を出さない" (not (re-find #"RAW-BODY" (:all md)))))

;; 例 L11: Galaxy の依存が全部 known でも成功にしない
(let [res (run-sh [(aborted (host-error)) (partial-report galaxy-3)] :args ["--json"]
                  :ledger "lookup-exceptions:\n  - dep: '.'\n    path: 'ansible/**'\n    reason: r\n    alternative: a\n    review: v\n")]
  (check "L11 known 3・失敗 0" (= [3 0] [(count (:known (:json res))) (count (:failures (:json res)))]))
  (check "L11 それでも exit 1" (= 1 (:exit res))))

;; 例 L12: 1 回目が正常 → 取り直さない
(let [res (run-sh [(partial-report nil)])]
  (check "L12 exit 0・1 回・host rule なし" (and (= 0 (:exit res)) (= ["" ""] (:rules res))))
  (check "L12 部分集計と出さない" (not (re-find #"部分集計" (:out res)))))

;; 例 L13: 条件に合わない障害は取り直さず exit 2
(doseq [[label report] {"別の host" (aborted (host-error :url "https://registry.npmjs.org/foo"))
                        "似た host" (aborted (host-error :url "https://galaxy.ansible.com.example.org/api/"))
                        "http" (aborted (host-error :url "http://galaxy.ansible.com/api/"))
                        "500" (aborted (host-error :status 500))
                        "応答なし" (aborted (update (host-error) :err dissoc :response))
                        "別の hostType" (aborted (host-error :host-type "docker"))
                        "別の host も同時" (aborted (host-error) (host-error :url "https://registry.npmjs.org/foo" :host-type "npm"))
                        "Host error なし" (aborted)}]
  (let [res (run-sh [report (partial-report galaxy-3)])]
    (check (str "L13 " label ": exit 2・1 回") (= [2 1] [(:exit res) (calls res)]))))

;; 例 L14: RENOVATE_HOST_RULES が既にある → 上書きせず exit 2
(let [res (run-sh [(aborted (host-error)) (partial-report galaxy-3)] :env {"RENOVATE_HOST_RULES" "[]"})]
  (check "L14 exit 2・1 回" (= [2 1] [(:exit res) (calls res)])))

;; 例 L15: 取り直した結果が不完全 → exit 2、3 回目は無い
(doseq [[label report] {"再び Host error" (aborted (host-error))
                        "結果はあるが Host error が残る" (partial-report galaxy-3 :problems [(host-error)])
                        "Renovate の異常終了" :crash
                        "Galaxy の依存なし" (partial-report nil)
                        "最初に落ちた依存なし" (partial-report [(galaxy-dep "community.general")])
                        "警告の無い Galaxy の依存" (partial-report (assoc-in galaxy-3 [0 :warnings] []))}]
  (let [res (run-sh [(aborted (host-error)) report (partial-report galaxy-3)])]
    (check (str "L15 " label ": exit 2・2 回") (= [2 2] [(:exit res) (calls res)]))
    (check (str "L15 " label ": summary に書かない") (= "" (:summary res)))))

(println)
(if (zero? @failures)
  (println "all passed")
  (do (println @failures "failure(s)") (System/exit 1)))
