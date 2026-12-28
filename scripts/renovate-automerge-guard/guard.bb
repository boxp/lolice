#!/usr/bin/env bb
;; BOXP-1475: 停止を伴う Renovate 更新が、承認なしに merge されないようにする検査。
;; 仕様: Obsidian Projects/renovate-stop-approval/spec.md
;;
;;   guard.bb strict --policy F
;;     自動 merge してはいけないファイルを , 区切りで出す (effective.mjs の --strict 用)
;;   guard.bb config --root DIR --policy F --report R --effective E
;;     分類の台帳・manifest・Renovate の実効設定を照合する
;;   guard.bb pr --policy F --pr P --comments C --changed FILES --head SHA
;;     approval のファイルを変える Renovate PR に、今の head への承認があるかを見る
;; exit: 0 = 合格, 1 = 不合格, 2 = 判定できない (fail-closed)
(ns renovate-automerge-guard
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]))

(defn cannot-judge! [msg] (throw (ex-info msg {:exit 2})))

(defn read-with [parse path what]
  (when-not (and path (fs/exists? path)) (cannot-judge! (str what "が無い: " path)))
  (or (try (parse (slurp (str path)))
           (catch Exception e (cannot-judge! (str what "を読めない: " (ex-message e)))))
      (cannot-judge! (str what "が空: " path))))
(def read-json (partial read-with #(json/parse-string % true)))

;; ---------------------------------------------------------------- 台帳

(def classes [:approval :manual :auto])

(defn load-policy [path]
  (let [p (read-with yaml/parse-string path "台帳")]
    (when-not (map? p) (cannot-judge! "台帳の形が違う"))
    p))

(defn paths-of [policy class] (mapcat :paths (get policy class)))

(defn policy-errors [policy]
  (concat
   (for [k (keys policy) :when (not (some #{k} classes))] (str "台帳: 知らない分類 " (name k)))
   (for [c classes, e (get policy c), k [:service :paths :reason :basis]
         :when (if (= k :paths) (empty? (:paths e)) (str/blank? (str (get e k))))]
     (str "台帳: " (name c) " の「" (:service e) "」に " (name k) " が無い"))
   (for [c [:approval :manual], e (get policy c) :when (:manual_deps e)]
     (str "台帳: manual_deps は auto だけに書ける (" (name c) " の「" (:service e) "」)"))
   (for [[path n] (frequencies (mapcat #(paths-of policy %) classes)) :when (> n 1)]
     (str "台帳: " path " が " n " 回書かれている"))))

;; ---------------------------------------------------------------- 止まり得る workload

(defn docs
  "YAML の全文書。読めなければ nil。"
  [file]
  (try (doall (filter map? (yaml/parse-string (slurp (str file)) :load-all true)))
       (catch Exception _ nil)))

(def workload-kinds #{"Deployment" "StatefulSet" "DaemonSet"})
(def run-to-completion #{"Job" "CronJob"})
(defn recreate? [d] (= "Recreate" (get-in d [:spec :strategy :type])))

(defn stops? [d recreated]
  (let [pod (get-in d [:spec :template :spec])]
    (or (not= "Deployment" (:kind d))
        (recreate? d)
        (contains? recreated (get-in d [:metadata :name]))
        (contains? #{0 "0" "0%"} (get-in d [:spec :strategy :rollingUpdate :maxSurge]))
        (true? (:hostNetwork pod))
        (some :persistentVolumeClaim (:volumes pod))
        (some :hostPort (mapcat :ports (:containers pod))))))

(defn recreated-names
  "同じアプリ (argoproj/<app>/) のどこかで Recreate になっている Deployment の名前。kustomize の patch 用。"
  [root app]
  (->> (fs/glob (fs/path root "argoproj" app) "**.{yaml,yml}")
       (remove #(str/includes? (str %) "/vendor/"))
       (mapcat docs)
       (filter #(and (= "Deployment" (:kind %)) (recreate? %)))
       (map #(get-in % [:metadata :name])) set))

(defn may-stop? [root recreated file]
  (let [ds (docs (fs/path root file))
        workloads (filter #(workload-kinds (:kind %)) ds)]
    (cond
      (seq workloads) (some #(stops? % (recreated (second (str/split file #"/")))) workloads)
      ;; 1 回限り・定期の Job は、動いているサービスを入れ替えない。
      (some #(run-to-completion (:kind %)) ds) false
      ;; Helm・外部の kustomize・版だけのファイル・読めない YAML は、止まらないと言えない。
      :else true)))

;; ---------------------------------------------------------------- 設定の検査

(defn versioned-files
  "Renovate が版か digest を更新するファイル。apiVersion だけのもの、自 repo の main を指す source は除く。"
  [report]
  (let [managers (some-> report :repositories vals first :packageFiles)]
    (when (empty? managers) (cannot-judge! "Renovate の抽出結果が空"))
    (set (for [[_ files] managers, f files, d (:deps f)
               :when (not= "kubernetes-api" (:datasource d))
               :when (not (re-find #"^https://github\.com/boxp/lolice(\.git)?$" (str (:depName d))))]
           (:packageFile f)))))

(defn check-config [{:keys [root policy report effective]}]
  (let [policy (load-policy policy)
        versioned (versioned-files (read-json report "Renovate の抽出結果"))
        branches (read-json effective "Renovate の実効設定")
        upgrades (for [b branches, u (:upgrades b)] (merge u (select-keys b [:scenario :type :branch])))
        by-file (group-by :file upgrades)
        [approval manual auto] (map #(set (paths-of policy %)) classes)
        strict (into approval manual)
        known (into strict auto)
        manual-dep? (set (for [e (:auto policy), f (:paths e), d (:manual_deps e)] [f d]))
        recreated (memoize (partial recreated-names root))
        normal? #(and (= "normal" (:scenario %)) (#{"minor" "patch" "digest"} (:type %)))]
    (when (empty? upgrades) (cannot-judge! "Renovate の実効設定に更新が 1 つも無い"))
    (concat
     (policy-errors policy)
     (when (empty? approval) ["台帳: approval が空"])
     (for [f (sort known) :when (not (fs/exists? (fs/path root f)))]
       (str f ": 台帳にあるファイルが無い。名前を変えたなら台帳と renovate.json の規則を両方直す"))
     (for [f (sort strict) :when (and (fs/exists? (fs/path root f)) (not (versioned f)))]
       (str f ": Renovate が抽出していないので、自動 merge されないことを判定できない"))
     (for [f (sort strict)
           :let [bad (remove #(false? (:automerge %)) (by-file f))]
           :when (seq bad)]
       (str f ": 承認か確認が要るのに自動 merge になる: "
            (str/join "、" (for [[[dep scenario] us] (group-by (juxt :dep :scenario) bad)]
                              (str dep (when-not (= "normal" scenario) (str " (" scenario ")")) " の " (str/join "/" (distinct (map :type us))))))))
     (for [f (sort auto)
           [dep us] (group-by :dep (filter normal? (by-file f)))
           :let [stopped (remove #(true? (:automerge %)) us)]
           :when (and (seq stopped) (not (manual-dep? [f dep])))]
       (str f ": 台帳は auto だが、自動 merge が止まっている: " dep " の " (str/join "/" (distinct (map :type stopped)))
            "。意図した変更なら、台帳の manual_deps に依存を書くか manual に移す"))
     (for [e (:auto policy), dep (:manual_deps e) :when (not-any? #(= dep (:dep %)) (mapcat by-file (:paths e)))]
       (str (str/join ", " (:paths e)) ": 台帳の manual_deps の " dep " が見つからない"))
     ;; 種類が違う更新も、branch が同じなら 1 つの PR になる。承認が要る側は major・pin 等も含める。
     (for [[branch us] (group-by :branch (filter #(or (normal? %) (and (= "normal" (:scenario %)) (approval (:file %)))) upgrades))
           :let [held (filter #(approval (:file %)) us)
                 dragged (filter #(and (not (strict (:file %))) (true? (:automerge %))) us)]
           :when (and (seq held) (seq dragged))]
       (str (str/join ", " (distinct (map :file dragged))) ": 承認が要る " (:file (first held)) " と同じ PR (" branch "、" (str/join "/" (distinct (map :type us)))
            ") にまとまり、巻き添えで自動 merge が止まる。承認が要る方を専用の groupName に分ける"))
     (for [f (sort versioned)
           :when (and (str/starts-with? f "argoproj/") (not (known f)) (may-stop? root recreated f))]
       (str f ": 更新で止まり得るのに未分類。.github/renovate-automerge-policy.yaml の approval / manual / auto のどれかに書く")))))

;; ---------------------------------------------------------------- PR の検査

(defn renovate? [pr]
  (or (= "renovate[bot]" (get-in pr [:user :login]))
      (str/starts-with? (str (get-in pr [:head :ref])) "renovate/")))

(defn approves? [owner sha c]
  (and (= owner (get-in c [:user :login]))
       (= "User" (get-in c [:user :type]))
       (= "OWNER" (:author_association c))
       (some #(= % (str "停止承認: " sha)) (map str/trim (str/split-lines (str (:body c)))))))

(defn check-pr [{:keys [policy pr comments changed head]}]
  (let [policy (load-policy policy)
        pr (read-json pr "PR の情報")
        sha (get-in pr [:head :sha])
        owner (get-in pr [:base :repo :owner :login])
        body (str (:body pr))
        changed (remove str/blank? (str/split-lines (read-with identity changed "変更ファイルの一覧")))
        touched (filter (set (paths-of policy :approval)) changed)]
    (when-not (and (re-matches #"[0-9a-f]{40}" (str sha)) owner (get-in pr [:user :login])) (cannot-judge! "PR の情報が足りない"))
    (when (empty? changed) (cannot-judge! "変更ファイルが 1 つも無い"))
    (cond
      (not (renovate? pr)) (do (println "対象外: Renovate の PR ではない") nil)
      (empty? touched) (do (println "対象外: 停止の承認が要るファイルを変えていない") nil)
      :else
      (let [comments (read-json comments "PR のコメント")]
        (println "停止の承認が要るファイル:" (str/join " " touched))
        (concat
         (when (not= sha head) [(str "head が検査の開始後に変わった (" head " → " sha ")")])
         (when-not (and (contains? pr :auto_merge) (nil? (:auto_merge pr)))
           ["GitHub の自動 merge が有効 (または不明)。無効にしてから job を再実行する"])
         (when (or (not (str/includes? body "**Automerge**: Disabled")) (str/includes? body "**Automerge**: Enabled"))
           ["PR 本文の Automerge が Disabled と読めない。renovate.json の設定を確かめる"])
         (when-not (some #(approves? owner sha %) comments)
           [(str "この head への停止の承認が無い。本人の承認を得て、承認された時間帯に入ってから、" owner
                 " のコメントに次の 1 行を書き、この job を再実行する\n停止承認: " sha)]))))))

;; ---------------------------------------------------------------- 入口

(defn parse-opts [args]
  (when (odd? (count args)) (cannot-judge! "引数の数が違う"))
  (into {} (for [[k v] (partition 2 args)] [(keyword (str/replace k #"^--" "")) v])))

(try
  (let [[cmd & args] *command-line-args*
        opts (parse-opts args)]
    (if (= cmd "strict")
      (let [policy (load-policy (:policy opts))] (println (str/join "," (mapcat #(paths-of policy %) [:approval :manual]))))
      (let [problems (doall (case cmd
                              "config" (check-config opts)
                              "pr" (check-pr opts)
                              (cannot-judge! "使い方: guard.bb strict|config|pr")))]
        (doseq [p problems] (println (str "NG " p)))
        (println (if (seq problems) (str (count problems) " 件の問題") "OK"))
        (System/exit (if (seq problems) 1 0)))))
  (catch Exception e
    (binding [*out* *err*] (println "判定できない:" (ex-message e)))
    (System/exit 2)))
