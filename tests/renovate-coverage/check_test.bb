#!/usr/bin/env bb
;; BOXP-852: scripts/renovate-coverage/check.bb の具体例テスト。
;; 期待値は仕様 (Obsidian Projects/renovate-coverage-audit/coverage-gate-spec.md 6 章) から取る。
;; Renovate の report は実抽出と同じ形 (repositories.local.packageFiles.<manager>[].deps[]) の小さな fixture。
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])
(load-file (str (fs/normalize (fs/path *file* "../../lib/temp.bb"))))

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
  (let [dir (test-temp/dir {:prefix "rcov-test"})]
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

;; 例 25: covered な FOO_VERSION の次行に無関係な BAR_SHA256 → 持ち主が無く uncovered (codex review P1)
(let [sha (apply str (repeat 64 "e"))
      dir (make-repo {"docker/x/Dockerfile" (str "FROM scratch\nARG FOO_VERSION=1.2.3\nARG BAR_SHA256=" sha "\n")}
                     {:regex [(regex-dep "docker/x/Dockerfile" "ARG FOO_VERSION=1.2.3" "1.2.3" "foo")]}
                     nil)
      res (run-check dir)
      st (statuses res)]
  (check "例25 exit 1" (= 1 (:exit res)))
  (check "例25 FOO は covered" (contains? st ["docker/x/Dockerfile" 2 "covered"]))
  (check "例25 無関係な BAR_SHA256 は uncovered" (contains? st ["docker/x/Dockerfile" 3 "uncovered"])))

;; 例 26: 接頭辞が同じ版 (XTERM_ADDON_FIT_VERSION) が uncovered なら、隣の covered な XTERM_VERSION があっても checksum は uncovered
(let [sha (apply str (repeat 128 "f"))
      dir (make-repo {"docker/x/Dockerfile" (str "FROM scratch\nARG XTERM_VERSION=5.5.0\nARG XTERM_ADDON_FIT_VERSION=0.10.0\n"
                                                 "ARG XTERM_ADDON_FIT_SHA512=" sha "\n")}
                     {:regex [(regex-dep "docker/x/Dockerfile" "ARG XTERM_VERSION=5.5.0" "5.5.0" "@xterm/xterm")]}
                     nil)
      res (run-check dir)
      st (statuses res)]
  (check "例26 exit 1" (= 1 (:exit res)))
  (check "例26 XTERM_ADDON_FIT_VERSION は uncovered" (contains? st ["docker/x/Dockerfile" 3 "uncovered"]))
  (check "例26 XTERM_ADDON_FIT_SHA512 も uncovered" (contains? st ["docker/x/Dockerfile" 4 "uncovered"])))

;; 例 27: 名前を持たない url の次行の checksum は持ち主が無く uncovered
(let [sha (apply str (repeat 64 "a"))
      url "https://github.com/x/y/releases/download/v1.2.3/y.tgz"
      dir (make-repo {"scripts/i.sh" (str "#!/bin/bash\ncurl -fsSL " url " -o y.tgz\nZ_SHA256=" sha "\n")}
                     {:regex [{:packageFile "scripts/i.sh"
                               :deps [{:depName "x/y" :currentValue "1.2.3" :datasource "github-releases"
                                       :replaceString "releases/download/v1.2.3/y.tgz"}]}]}
                     nil)
      res (run-check dir)
      st (statuses res)]
  (check "例27 exit 1" (= 1 (:exit res)))
  (check "例27 url は covered" (contains? st ["scripts/i.sh" 2 "covered"]))
  (check "例27 checksum は uncovered" (contains? st ["scripts/i.sh" 3 "uncovered"])))

(def crio-block
  (str "- role: k\n  vars:\n    crio_version: >-\n      {{\n        {\n"
       "          'shanghai-1': '1.37.4',\n          'shanghai-2': '1.37.4',\n          'shanghai-3': '1.37.4'\n"
       "        }[node_name]\n      }}\n    other: x\n"))

;; 例 28: crio_version: >- の複数行ブロック、custom manager なし → 3 行とも uncovered
(let [dir (make-repo {"ansible/playbooks/cp.yml" crio-block}
                     {:regex [{:packageFile "ansible/playbooks/cp.yml" :deps []}]}
                     nil)
      res (run-check dir)
      st (statuses res)]
  (check "例28 exit 1" (= 1 (:exit res)))
  (check "例28 3 行とも uncovered" (every? #(contains? st ["ansible/playbooks/cp.yml" % "uncovered"]) [6 7 8]))
  (check "例28 ブロックの外は候補にしない" (= 3 (count (:results res)))))

;; 例 29: 同じブロックを recursive の regex manager が抽出 (replaceString '1.37.4') → covered
(let [dir (make-repo {"ansible/playbooks/cp.yml" crio-block}
                     {:regex [{:packageFile "ansible/playbooks/cp.yml"
                               :deps (vec (repeat 3 {:depName "cri-o/cri-o" :currentValue "1.37.4"
                                                     :datasource "github-releases" :replaceString "'1.37.4'"}))}]}
                     nil)
      res (run-check dir)
      st (statuses res)]
  (check "例29 exit 0" (= 0 (:exit res)))
  (check "例29 3 行とも covered" (every? #(contains? st ["ansible/playbooks/cp.yml" % "covered"]) [6 7 8])))

;; 例 30: 1 行に同じ値の FOO_VERSION=1.2.3 BAR_VERSION=1.2.3、FOO だけ抽出 → BAR は uncovered (codex review P1)
(let [dir (make-repo {"scripts/e.sh" "export FOO_VERSION=1.2.3 BAR_VERSION=1.2.3\n"}
                     {:regex [(regex-dep "scripts/e.sh" "FOO_VERSION=1.2.3" "1.2.3" "foo")]}
                     nil)
      res (run-check dir)
      r (set (map (juxt :key :status) (:results res)))]
  (check "例30 exit 1" (= 1 (:exit res)))
  (check "例30 候補は 2 つ" (= 2 (count (:results res))))
  (check "例30 FOO は covered" (contains? r ["FOO_VERSION" "covered"]))
  (check "例30 BAR は uncovered" (contains? r ["BAR_VERSION" "uncovered"])))

;; 例 31: 複数行の replaceString が行全体を含む依存 1 件と、その行の同じ値の固定 2 つ → 先だけ covered
(let [dir (make-repo {"scripts/e.sh" "# renovate: datasource=npm depName=foo\nexport FOO_VERSION=1.2.3 BAR_VERSION=1.2.3\n"}
                     {:regex [(regex-dep "scripts/e.sh"
                                         "# renovate: datasource=npm depName=foo\nexport FOO_VERSION=1.2.3 BAR_VERSION=1.2.3"
                                         "1.2.3" "foo")]}
                     nil)
      res (run-check dir)
      r (set (map (juxt :key :status) (:results res)))]
  (check "例31 exit 1" (= 1 (:exit res)))
  (check "例31 FOO は covered" (contains? r ["FOO_VERSION" "covered"]))
  (check "例31 BAR は uncovered" (contains? r ["BAR_VERSION" "uncovered"])))

;; 例 32: 同じ箇所を別規則で二重に拾わない (ARG の値と FROM は別行、同じ行の url と kv は位置が違えば別候補)
(let [dir (make-repo {"scripts/i.sh" "JAR_VERSION=1.2.3 JAR_URL=https://x.example/r/v1.2.3/a.jar\n"}
                     {:regex [{:packageFile "scripts/i.sh"
                               :deps [{:depName "a" :currentValue "1.2.3" :datasource "npm"
                                       :replaceString "JAR_VERSION=1.2.3"}]}]}
                     nil)
      res (run-check dir)
      r (set (map (juxt :kind :status) (:results res)))]
  (check "例32 exit 1" (= 1 (:exit res)))
  (check "例32 pin は covered" (contains? r ["pin" "covered"]))
  (check "例32 同じ値でも別の箇所の url は uncovered" (contains? r ["url" "uncovered"])))


;; 例 33: 拡張子の許可リストに無い JSON (CI スクリプトが読む) に固定を足す → uncovered (codex review P1、§2 fail-closed)
(let [dir (make-repo {"ci/tools.json" "{\n  \"fooVersion\": \"1.2.3\"\n}\n"}
                     {:regex [{:packageFile "other.txt" :deps []}]}
                     nil)
      res (run-check dir)]
  (check "例33 exit 1" (= 1 (:exit res)))
  (check "例33 JSON の fooVersion が uncovered" (contains? (statuses res) ["ci/tools.json" 2 "uncovered"])))

;; 例 34: 拡張子の無いスクリプトの固定 → uncovered
(let [dir (make-repo {"scripts/install" "#!/bin/sh\nFOO_VERSION=1.2.3\n"}
                     {:regex [{:packageFile "other.txt" :deps []}]}
                     nil)
      res (run-check dir)]
  (check "例34 exit 1" (= 1 (:exit res)))
  (check "例34 uncovered" (contains? (statuses res) ["scripts/install" 2 "uncovered"])))

;; 例 35: Renovate 設定自身は候補にしない
(let [dir (make-repo {"renovate.json5" "{\n  currentValueTemplate: \"1.2.3\",\n  fooVersion: \"1.2.3\",\n}\n"
                      ".github/renovate.json" "{\"fooVersion\": \"1.2.3\"}\n"}
                     {:regex [{:packageFile "other.txt" :deps []}]}
                     nil)
      res (run-check dir)]
  (check "例35 exit 0" (= 0 (:exit res)))
  (check "例35 候補なし" (empty? (:results res))))

;; 例 36: tag と commit を組で抽出する依存 1 件 (currentValue + currentDigest) → 2 行とも covered (仕様 §4 版の枠と digest の枠)
(let [dir (make-repo {"p/SOURCE.json" "{\n  \"tag\": \"v0.1.0\",\n  \"commit\": \"d69c62f3f3c76ec7786febf72fe90e19d266d0e4\"\n}\n"}
                     {:regex [{:packageFile "p/SOURCE.json"
                               :deps [{:depName "boxp/x" :currentValue "v0.1.0" :currentDigest "d69c62f3f3c76ec7786febf72fe90e19d266d0e4" :datasource "github-tags"
                                       :replaceString "\"tag\": \"v0.1.0\",\n  \"commit\": \"d69c62f3f3c76ec7786febf72fe90e19d266d0e4\""}]}]}
                     nil)
      res (run-check dir)]
  (check "例36 exit 0" (= 0 (:exit res)))
  (check "例36 tag covered" (contains? (statuses res) ["p/SOURCE.json" 2 "covered"]))
  (check "例36 commit covered" (contains? (statuses res) ["p/SOURCE.json" 3 "covered"])))

;; 例 37: 同じ依存 1 件 (currentDigest のみ一致) と、別の行の同じ commit → 先だけ covered
(let [dir (make-repo {"p/a.txt" "FOO_COMMIT=d69c62f3f3c76ec7786febf72fe90e19d266d0e4\nBAR_COMMIT=d69c62f3f3c76ec7786febf72fe90e19d266d0e4\n"}
                     {:regex [{:packageFile "p/a.txt"
                               :deps [{:depName "foo" :currentValue "main" :currentDigest "d69c62f3f3c76ec7786febf72fe90e19d266d0e4" :datasource "git-refs"}]}]}
                     nil)
      res (run-check dir)]
  (check "例37 exit 1" (= 1 (:exit res)))
  (check "例37 先は covered" (contains? (statuses res) ["p/a.txt" 1 "covered"]))
  (check "例37 後は uncovered" (contains? (statuses res) ["p/a.txt" 2 "uncovered"])))
(println)
;; 例: 2,000 字を超える 1 行 (圧縮された JSON) の中の未監視の固定 → 行の長さで除外せず uncovered で失敗
;; (2026-12-02 codex review P1: 長い行を検査から外していた)
(let [filler (apply str (repeat 3000 "x"))
      dir (make-repo {"config/min.json" (str "{\"pad\":\"" filler "\",\"fooVersion\":\"1.2.3\"}\n")
                      "Dockerfile" "FROM scratch\n"}
                     {:dockerfile [{:packageFile "Dockerfile" :deps []}]}
                     nil)
      res (run-check dir)]
  (check "長い行 exit 1" (= 1 (:exit res)))
  (check "長い行の fooVersion が uncovered" (contains? (statuses res) ["config/min.json" 1 "uncovered"])))

(if (zero? @failures)
  (println "all passed")
  (do (println @failures "failure(s)") (System/exit 1)))
