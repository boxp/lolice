#!/usr/bin/env bb
;; BOXP-852: scripts/renovate-coverage/check.bb の具体例テスト。
;; 期待値は仕様 (Obsidian Projects/renovate-coverage-audit/coverage-gate-spec.md 6 章) から取る。
;; Renovate の report は実抽出と同じ形 (repositories.local.packageFiles.<manager>[].deps[]) の小さな fixture。
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def script (str (fs/normalize (fs/path (fs/parent *file*) ".." ".." "scripts" "renovate-coverage" "check.bb"))))

(def failures (atom 0))
(defmacro check [label expr]
  `(let [v# (try ~expr (catch Exception e# (println "  error:" (ex-message e#)) false))]
     (if v#
       (println "ok  " ~label)
       (do (swap! failures inc) (println "FAIL" ~label)))))

(defn git! [dir & args]
  (apply p/shell {:dir (str dir) :out :string :err :string} "git" args))

(defn make-repo
  "files: {path content}. report-files: {manager [{:packageFile .. :deps [..]}]}"
  [files report-files exceptions]
  (let [dir (fs/create-temp-dir {:prefix "rcov-test"})]
    (git! dir "init" "-q")
    (doseq [[path content] files]
      (let [f (fs/path dir path)]
        (fs/create-dirs (fs/parent f))
        (spit (str f) content)))
    (when exceptions
      (fs/create-dirs (fs/path dir ".github"))
      (spit (str (fs/path dir ".github" "renovate-coverage-exceptions.yaml")) exceptions))
    (git! dir "add" "-A")
    (when report-files
      (spit (str (fs/path dir "report.json"))
            (json/generate-string {:problems [] :repositories {:local {:packageFiles report-files}}})))
    dir))

(defn run-check [dir]
  (let [r (p/shell {:dir (str dir) :out :string :err :string :continue true}
                   "bb" script "--root" (str dir) "--report" (str (fs/path dir "report.json"))
                   "--exceptions" (str (fs/path dir ".github" "renovate-coverage-exceptions.yaml"))
                   "--json")
        parsed (try (json/parse-string (:out r) true) (catch Exception _ nil))]
    (assoc parsed :exit (:exit r) :stderr (:err r) :raw (:out r))))

(defn statuses [res]
  (set (map (juxt :file :line :status) (:results res))))

(def regex-dep
  (fn [file replace value dep]
    {:packageFile file
     :deps [{:depName dep :currentValue value :datasource "npm" :replaceString replace}]}))

;; 例 1: ARG FOO_VERSION を足し custom manager なし → uncovered で失敗
(let [dir (make-repo {"docker/x/Dockerfile" "FROM scratch\nARG FOO_VERSION=1.2.3\n"}
                     {:dockerfile [{:packageFile "docker/x/Dockerfile" :deps []}]}
                     nil)
      res (run-check dir)]
  (check "例1 uncovered → exit 1" (= 1 (:exit res)))
  (check "例1 FOO_VERSION 行が uncovered" (contains? (statuses res) ["docker/x/Dockerfile" 2 "uncovered"])))

;; 例 2: 対応する regex custom manager の抽出あり → covered で成功
(let [dir (make-repo {"docker/x/Dockerfile" "FROM scratch\nARG FOO_VERSION=1.2.3\n"}
                     {:regex [(regex-dep "docker/x/Dockerfile" "ARG FOO_VERSION=1.2.3" "1.2.3" "foo")]}
                     nil)
      res (run-check dir)]
  (check "例2 covered → exit 0" (= 0 (:exit res)))
  (check "例2 FOO_VERSION 行が covered" (contains? (statuses res) ["docker/x/Dockerfile" 2 "covered"])))

;; 例 3: 版が covered な FOO_SHA256 → checksum-companion で成功
(let [sha (apply str (repeat 64 "a"))
      dir (make-repo {"docker/x/Dockerfile" (str "FROM scratch\nARG FOO_VERSION=1.2.3\nARG FOO_SHA256=" sha "\n")}
                     {:regex [(regex-dep "docker/x/Dockerfile" "ARG FOO_VERSION=1.2.3" "1.2.3" "foo")]}
                     nil)
      res (run-check dir)]
  (check "例3 exit 0" (= 0 (:exit res)))
  (check "例3 FOO_SHA256 は checksum-companion" (contains? (statuses res) ["docker/x/Dockerfile" 3 "checksum-companion"])))

;; 例 4: FOO_SHA256 だけ (版の候補なし) → uncovered で失敗
(let [sha (apply str (repeat 64 "b"))
      dir (make-repo {"docker/x/Dockerfile" (str "FROM scratch\nARG FOO_SHA256=" sha "\n")}
                     {:dockerfile [{:packageFile "docker/x/Dockerfile" :deps []}]}
                     nil)
      res (run-check dir)]
  (check "例4 exit 1" (= 1 (:exit res)))
  (check "例4 FOO_SHA256 は uncovered" (contains? (statuses res) ["docker/x/Dockerfile" 2 "uncovered"])))

;; 例 5: 例外台帳の reason が空 → 台帳エラーで失敗
(let [dir (make-repo {"docker/x/Dockerfile" "FROM scratch\nARG FOO_VERSION=1.2.3\n"}
                     {:dockerfile [{:packageFile "docker/x/Dockerfile" :deps []}]}
                     (str "exceptions:\n"
                          "  - path: docker/x/Dockerfile\n"
                          "    match: 'ARG FOO_VERSION='\n"
                          "    reason: ''\n"
                          "    alternative: 手動\n"
                          "    review: 次の更新時\n"))
      res (run-check dir)]
  (check "例5 exit 1" (= 1 (:exit res)))
  (check "例5 台帳エラーを報告" (some #(str/includes? % "reason") (:errors res))))

;; 例 5b: 必須欄が揃った例外 → excepted で成功
(let [dir (make-repo {"docker/x/Dockerfile" "FROM scratch\nARG FOO_VERSION=1.2.3\n"}
                     {:dockerfile [{:packageFile "docker/x/Dockerfile" :deps []}]}
                     (str "exceptions:\n"
                          "  - path: docker/x/*\n"
                          "    match: 'ARG FOO_VERSION='\n"
                          "    reason: GPU 実機検証が要る\n"
                          "    alternative: 定期棚卸しで上流を確認\n"
                          "    review: 次の GPU 更新票\n"))
      res (run-check dir)]
  (check "例5b exit 0" (= 0 (:exit res)))
  (check "例5b excepted" (contains? (statuses res) ["docker/x/Dockerfile" 2 "excepted"])))

;; 例 6: どの行にも当たらない例外 → stale-exception で失敗
(let [dir (make-repo {"docker/x/Dockerfile" "FROM scratch\n"}
                     {:dockerfile [{:packageFile "docker/x/Dockerfile" :deps []}]}
                     (str "exceptions:\n"
                          "  - path: docker/x/Dockerfile\n"
                          "    match: 'ARG GONE_VERSION='\n"
                          "    reason: r\n"
                          "    alternative: a\n"
                          "    review: v\n"))
      res (run-check dir)]
  (check "例6 exit 1" (= 1 (:exit res)))
  (check "例6 stale-exception を報告" (some #(str/includes? % "stale") (:errors res))))

;; 例 7: report が無い → exit 2 (fail-closed)
(let [dir (make-repo {"docker/x/Dockerfile" "FROM scratch\nARG FOO_VERSION=1.2.3\n"} nil nil)
      res (run-check dir)]
  (check "例7 report 無し → exit 2" (= 2 (:exit res))))

;; 例 7b: packageFiles が空 → exit 2
(let [dir (make-repo {"docker/x/Dockerfile" "FROM scratch\n"} {} nil)
      res (run-check dir)]
  (check "例7b packageFiles 空 → exit 2" (= 2 (:exit res))))

;; 例 8: ローカル reusable workflow は候補にしない / 外部 action は action 候補
(let [dir (make-repo {".github/workflows/a.yaml"
                      (str "jobs:\n  a:\n    uses: ./.github/workflows/x.yaml\n"
                           "  b:\n    steps:\n      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n")}
                     {:github-actions [{:packageFile ".github/workflows/a.yaml"
                                        :deps [{:depName "actions/checkout" :currentValue "v7.0.1"
                                                :currentDigest "3d3c42e5aac5ba805825da76410c181273ba90b1"
                                                :replaceString "actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1"}]}]}
                     nil)
      res (run-check dir)
      st (statuses res)]
  (check "例8 exit 0" (= 0 (:exit res)))
  (check "例8 ローカル uses は候補なし" (not-any? #(= 3 (second %)) st))
  (check "例8 外部 action は covered" (contains? st [".github/workflows/a.yaml" 6 "covered"])))

;; 例 9: skipReason (github-token-required 以外) → detected-skipped で失敗
(let [dir (make-repo {"k8s/a.yaml" "spec:\n  image: docker.io/foo/bar:1.2.3\n"}
                     {:kubernetes [{:packageFile "k8s/a.yaml"
                                    :deps [{:depName "docker.io/foo/bar" :currentValue "1.2.3"
                                            :replaceString "docker.io/foo/bar:1.2.3" :skipReason "ignored"}]}]}
                     nil)
      res (run-check dir)]
  (check "例9 exit 1" (= 1 (:exit res)))
  (check "例9 detected-skipped" (contains? (statuses res) ["k8s/a.yaml" 2 "detected-skipped"])))

;; 例 9b: github-token-required は local 実行の都合なので covered 扱い
(let [dir (make-repo {"ansible/p.yml" "vars:\n  kube_vip_version: \"v1.2.0\"\n"}
                     {:regex [{:packageFile "ansible/p.yml"
                               :deps [{:depName "kube-vip/kube-vip" :currentValue "v1.2.0"
                                       :replaceString "kube_vip_version: \"v1.2.0\"" :skipReason "github-token-required"}]}]}
                     nil)
      res (run-check dir)]
  (check "例9b exit 0" (= 0 (:exit res)))
  (check "例9b covered" (contains? (statuses res) ["ansible/p.yml" 2 "covered"])))

;; 例 10: 版でない値 (latest / main / ${VAR} / apiVersion) は候補にしない
(let [dir (make-repo {"k8s/b.yaml" (str "apiVersion: apps/v1\n"
                                         "image: foo/bar:latest\n"
                                         "targetRevision: main\n"
                                         "FOO_VERSION: ${BAR}\n")}
                     {:kubernetes [{:packageFile "k8s/b.yaml" :deps []}]}
                     nil)
      res (run-check dir)]
  (check "例10 exit 0" (= 0 (:exit res)))
  (check "例10 候補なし" (empty? (:results res))))

;; 例 11: URL に埋め込まれた版 (変数なし) → uncovered、変数入りは候補にしない
(let [dir (make-repo {"scripts/i.sh" (str "curl -fsSL https://github.com/x/y/releases/download/v1.4.0/y.tgz\n"
                                          "curl -fsSL https://github.com/x/y/releases/download/v${V}/y.tgz\n")}
                     {:regex [{:packageFile "other" :deps []}]}
                     nil)
      res (run-check dir)
      st (statuses res)]
  (check "例11 exit 1" (= 1 (:exit res)))
  (check "例11 版入り URL は uncovered" (contains? st ["scripts/i.sh" 1 "uncovered"]))
  (check "例11 変数入り URL は候補なし" (not-any? #(= 2 (second %)) st)))

;; 例 12: 40 桁の commit 固定 (PSTACK_COMMIT 型) と、それを追う git-refs の抽出
(let [c "4d5593ed7f5d978ab643800443aad3d8c131d289"
      dir (make-repo {"docker/w/Dockerfile" (str "FROM scratch\nARG PSTACK_COMMIT=" c "\n")}
                     {:regex [{:packageFile "docker/w/Dockerfile"
                               :deps [{:depName "cursor/plugins" :currentValue "main" :currentDigest c
                                       :datasource "git-refs" :replaceString (str "ARG PSTACK_COMMIT=" c)}]}]}
                     nil)
      res (run-check dir)]
  (check "例12 exit 0" (= 0 (:exit res)))
  (check "例12 commit 固定が covered" (contains? (statuses res) ["docker/w/Dockerfile" 2 "covered"])))

;; 例 13: 除外ファイル (*.md, docs/**) は候補にしない
(let [dir (make-repo {"README.md" "ARG FOO_VERSION=1.2.3\n"
                      "docs/a.yaml" "FOO_VERSION: 1.2.3\n"
                      "docker/x/Dockerfile" "FROM scratch\n"}
                     {:dockerfile [{:packageFile "docker/x/Dockerfile" :deps []}]}
                     nil)
      res (run-check dir)]
  (check "例13 exit 0" (= 0 (:exit res)))
  (check "例13 候補なし" (empty? (:results res))))

;; 例 14: 行全体がコメントの URL・版は候補にしない
(let [dir (make-repo {"terraform/a/.tflint.hcl" (str "# https://github.com/terraform-linters/tflint-ruleset-aws/blob/v0.6.0/docs/x.md\n"
                                                     "  # - uses: actions/cache@5a3ec84eff668545956fd18022155c47e93e2684\n"
                                                     "// FOO_VERSION=1.2.3\n")}
                     {:tflint-plugin [{:packageFile "terraform/a/.tflint.hcl" :deps []}]}
                     nil)
      res (run-check dir)]
  (check "例14 exit 0" (= 0 (:exit res)))
  (check "例14 候補なし" (empty? (:results res))))

;; 例 15: covered な URL の次行の JAR_SHA256 → checksum-companion
(let [sha (apply str (repeat 64 "c"))
      url "https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar"
      dir (make-repo {"tests/t/run-tlc.sh" (str "#!/bin/bash\nJAR_URL=\"" url "\"\nJAR_SHA256=\"" sha "\"\n")}
                     {:regex [{:packageFile "tests/t/run-tlc.sh"
                               :deps [{:depName "tlaplus/tlaplus" :currentValue "1.7.4" :datasource "github-releases"
                                       :replaceString "releases/download/v1.7.4/tla2tools.jar"}]}]}
                     nil)
      res (run-check dir)
      st (statuses res)]
  (check "例15 exit 0" (= 0 (:exit res)))
  (check "例15 URL は covered" (contains? st ["tests/t/run-tlc.sh" 2 "covered"]))
  (check "例15 JAR_SHA256 は checksum-companion" (contains? st ["tests/t/run-tlc.sh" 3 "checksum-companion"])))

;; 例 16: workflow の BABASHKA_VERSION で custom manager なし → uncovered
(let [dir (make-repo {".github/workflows/t.yml" "jobs:\n  t:\n    env:\n      BABASHKA_VERSION: 1.12.218\n"}
                     {:github-actions [{:packageFile ".github/workflows/t.yml" :deps []}]}
                     nil)
      res (run-check dir)]
  (check "例16 exit 1" (= 1 (:exit res)))
  (check "例16 uncovered" (contains? (statuses res) [".github/workflows/t.yml" 4 "uncovered"])))

;; 例 17: 行の途中の ` # ` 以降は候補にしない (前半の固定は候補のまま)
(let [dir (make-repo {"docker/x/Dockerfile" "FROM scratch\nARG FOO_VERSION=1.2.3 # see https://example.com/v9.9.9/notes\n"}
                     {:regex [(regex-dep "docker/x/Dockerfile" "ARG FOO_VERSION=1.2.3" "1.2.3" "foo")]}
                     nil)
      res (run-check dir)]
  (check "例17 exit 0" (= 0 (:exit res)))
  (check "例17 候補は FOO_VERSION の 1 件" (= [["docker/x/Dockerfile" 2 "covered"]] (vec (statuses res)))))

;; 例 18: exclude-paths に review が無い → 台帳エラー
(let [dir (make-repo {"ansible/roles/r/molecule/d/verify.yml" "image: registry.k8s.io/kube-apiserver:v1.36.1\n"
                      "docker/x/Dockerfile" "FROM scratch\n"}
                     {:dockerfile [{:packageFile "docker/x/Dockerfile" :deps []}]}
                     (str "exclude-paths:\n"
                          "  - path: ansible/roles/*/molecule/**\n"
                          "    reason: molecule の試験シナリオ値\n"
                          "    alternative: 本番の版は playbooks で監視\n"))
      res (run-check dir)]
  (check "例18 exit 1" (= 1 (:exit res)))
  (check "例18 review 欠けを報告" (some #(str/includes? % "review") (:errors res))))

;; 例 19: 4 欄ある exclude-paths の下は候補にしない
(let [dir (make-repo {"ansible/roles/r/molecule/d/verify.yml" "image: registry.k8s.io/kube-apiserver:v1.36.1\n"
                      "docker/x/Dockerfile" "FROM scratch\n"}
                     {:dockerfile [{:packageFile "docker/x/Dockerfile" :deps []}]}
                     (str "exclude-paths:\n"
                          "  - path: ansible/roles/*/molecule/**\n"
                          "    reason: molecule の試験シナリオ値\n"
                          "    alternative: 本番の版は playbooks で監視\n"
                          "    review: molecule が本番版と揃う必要が出たとき\n"))
      res (run-check dir)]
  (check "例19 exit 0" (= 0 (:exit res)))
  (check "例19 候補なし" (empty? (:results res))))

;; 例 20: exclude-paths の path がどの追跡ファイルにも当たらない → stale-exception
(let [dir (make-repo {"docker/x/Dockerfile" "FROM scratch\n"}
                     {:dockerfile [{:packageFile "docker/x/Dockerfile" :deps []}]}
                     (str "exclude-paths:\n"
                          "  - path: gone/**\n"
                          "    reason: r\n"
                          "    alternative: a\n"
                          "    review: v\n"))
      res (run-check dir)]
  (check "例20 exit 1" (= 1 (:exit res)))
  (check "例20 stale を報告" (some #(str/includes? % "stale") (:errors res))))

;; 例 21: covered な pin の次行の別名 checksum → checksum-companion、4 行以上離れた別名は uncovered
(let [sha (apply str (repeat 64 "d"))
      dir (make-repo {".github/workflows/c.yaml" (str "run: |\n  PROM_OPERATOR_VERSION=0.94.1\n  PROM_OPERATOR_CRD_SHA256=" sha "\n"
                                                    "  a\n  b\n  c\n  BAR_SHA256=" sha "\n")}
                     {:regex [(regex-dep ".github/workflows/c.yaml" "PROM_OPERATOR_VERSION=0.94.1" "0.94.1" "prometheus-operator/prometheus-operator")]}
                     nil)
      res (run-check dir)
      st (statuses res)]
  (check "例21 exit 1" (= 1 (:exit res)))
  (check "例21 次行の別名 checksum は companion" (contains? st [".github/workflows/c.yaml" 3 "checksum-companion"]))
  (check "例21 離れた別名 checksum は uncovered" (contains? st [".github/workflows/c.yaml" 7 "uncovered"])))

;; 例 22: 同じ値の別の固定 (BAR) は、FOO の replaceString 付き抽出では covered にならない
(let [dir (make-repo {"docker/x/Dockerfile" "FROM scratch\nARG FOO_VERSION=1.2.3\nARG BAR_VERSION=1.2.3\n"}
                     {:regex [(regex-dep "docker/x/Dockerfile" "ARG FOO_VERSION=1.2.3" "1.2.3" "foo")]}
                     nil)
      res (run-check dir)
      st (statuses res)]
  (check "例22 exit 1" (= 1 (:exit res)))
  (check "例22 FOO は covered" (contains? st ["docker/x/Dockerfile" 2 "covered"]))
  (check "例22 BAR は uncovered" (contains? st ["docker/x/Dockerfile" 3 "uncovered"])))

;; 例 23: replaceString 無しの依存 1 件は候補 1 つだけを covered にする
(let [dir (make-repo {"k8s/c.yaml" "a:\n  image: docker.io/foo/bar:1.2.3\nb:\n  image: docker.io/foo/baz:1.2.3\n"}
                     {:kubernetes [{:packageFile "k8s/c.yaml"
                                    :deps [{:depName "docker.io/foo/bar" :currentValue "1.2.3" :datasource "docker"}]}]}
                     nil)
      res (run-check dir)
      st (statuses res)]
  (check "例23 exit 1" (= 1 (:exit res)))
  (check "例23 先の行は covered" (contains? st ["k8s/c.yaml" 2 "covered"]))
  (check "例23 後の行は uncovered" (contains? st ["k8s/c.yaml" 4 "uncovered"])))

;; 例 24: 同じ行の別の固定は、片方の replaceString で covered にならない
(let [dir (make-repo {"scripts/e.sh" "export FOO_VERSION=1.2.3 BAR_VERSION=2.3.4\n"}
                     {:regex [(regex-dep "scripts/e.sh" "FOO_VERSION=1.2.3" "1.2.3" "foo")]}
                     nil)
      res (run-check dir)
      r (set (map (juxt :value :status) (:results res)))]
  (check "例24 exit 1" (= 1 (:exit res)))
  (check "例24 FOO は covered" (contains? r ["1.2.3" "covered"]))
  (check "例24 BAR は uncovered" (contains? r ["2.3.4" "uncovered"])))

(println)
(if (zero? @failures)
  (println "all passed")
  (do (println @failures "failure(s)") (System/exit 1)))
