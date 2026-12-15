#!/usr/bin/env bb
;; BOXP-852: 週次 lookup 検査 (定期棚卸しの機械的な部分)。
;; renovate --platform=local --dry-run=lookup --report-type=file の report から
;; lookup 失敗 (依存の warnings、または updates が無い = Updates undefined) と更新停滞を拾う。lookup 失敗は例外台帳の
;; lookup-exceptions に理由・代替監視・見直し条件が無い限り失敗にする。停滞は報告のみ。
;;
;; 仕様: Obsidian Projects/renovate-coverage-audit/coverage-gate-spec.md 9 章
;; boxp/arch と boxp/lolice に同じ内容で置く (片方を直したらもう片方も直す)。
;;
;; usage: bb lookup.bb --report REPORT.json [--exceptions FILE] [--config RENOVATE_CONFIG] [--stale-days 30] [--now ISO] [--json]
;; exit: 0 = lookup 失敗なし (known は可), 1 = lookup 失敗・台帳エラー, 2 = 入力異常 (fail-closed)
(ns renovate-coverage.lookup
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]))

(load-file (str (fs/path (fs/parent *file*) "check.bb")))
(alias 'check 'renovate-coverage.check)

(defn parse-args [args]
  (loop [m {:exceptions ".github/renovate-coverage-exceptions.yaml" :stale-days 30} [a & more] args]
    (case a
      nil m
      "--report" (recur (assoc m :report (first more)) (rest more))
      "--exceptions" (recur (assoc m :exceptions (first more)) (rest more))
      "--config" (recur (assoc m :config (first more)) (rest more))
      "--stale-days" (recur (assoc m :stale-days (parse-long (first more))) (rest more))
      "--now" (recur (assoc m :now (first more)) (rest more))
      "--json" (recur (assoc m :json true) more)
      (throw (ex-info (str "unknown argument: " a) {:exit 2})))))

(def required-keys [:dep :path :reason :alternative :review])

(defn load-lookup-exceptions [path]
  (if-not (and path (fs/exists? path))
    {:entries [] :errors []}
    (let [y (try (yaml/parse-string (slurp path))
                 (catch Exception e (throw (ex-info (str "exceptions file unreadable: " (ex-message e)) {:exit 2}))))
          es (vec (map-indexed (fn [i e] (assoc (into {} e) :index i)) (:lookup-exceptions y)))
          errors (concat
                  (for [e es k required-keys :when (str/blank? (some-> (get e k) str))]
                    (str "lookup-exceptions #" (:index e) ": missing " (name k)))
                  (for [e es :let [d (:dep e)] :when (not (str/blank? (str d)))
                        :let [err (try (re-pattern d) nil (catch Exception ex (ex-message ex)))] :when err]
                    (str "lookup-exceptions #" (:index e) ": invalid dep regex: " err)))]
      {:entries (mapv #(cond-> % (not (str/blank? (str (:dep %))))
                         (assoc :re (try (re-pattern (:dep %)) (catch Exception _ nil))))
                      es)
       :errors (vec errors)})))

(defn deps-of [report-path]
  (for [[file deps] (check/load-report report-path) d deps] (assoc d :packageFile file)))

(defn release-instant [u]
  (when-let [ts (:releaseTimestamp u)]
    (try (java.time.Instant/parse (str ts))
         (catch Exception _
           (try (.toInstant (java.time.OffsetDateTime/parse (str ts))) (catch Exception _ nil))))))

(defn rule-package-names
  "Renovate 設定 (JSON5 / JSON) の matchPackageNames に書かれた名前 (パターンを除く)。"
  [config]
  (let [path (or config (first (filter fs/exists? ["renovate.json5" "renovate.json"])))]
    (when-not (and path (fs/exists? path))
      (throw (ex-info (str "renovate config not found: " config) {:exit 2})))
    (->> (re-seq #"(?s)\bmatchPackageNames[\"']?\s*:\s*\[(.*?)\]" (slurp (str path)))
         (mapcat #(map second (re-seq #"[\"']([^\"'\n]+)[\"']" (second %))))
         (remove #(re-find #"^[!/]|\*" %))
         distinct)))

(defn dead-rule-names
  "matchPackageNames は packageName と照合する。depName を書いていて当たらない名前 (仕様 §9)。"
  [config deps]
  (let [pkg #(or (:packageName %) (:depName %))
        pkgs (set (map pkg deps))
        by-dep (group-by :depName deps)]
    (vec (for [n (rule-package-names config)
               :when (and (not (pkgs n)) (seq (by-dep n)))]
           {:name n :packageNames (vec (distinct (map pkg (by-dep n))))}))))

(defn run [{:keys [report exceptions config stale-days now]}]
  (let [deps (deps-of report)
        now (if now (java.time.Instant/parse now) (java.time.Instant/now))
        limit (.minus now (java.time.Duration/ofDays stale-days))
        {:keys [entries errors]} (load-lookup-exceptions exceptions)
        ;; lookup 失敗 = skipReason 無しで warnings あり、または updates が無い (Updates undefined) (仕様 §9)
        warned (for [d deps :when (or (seq (:warnings d)) (and (not (:skipReason d)) (nil? (:updates d))))]
                 (let [e (first (filter #(and (:re %) (re-find (:re %) (str (:depName d)))
                                              (check/glob-match? (str (:path %)) (:packageFile d)))
                                        entries))]
                   (cond-> {:packageFile (:packageFile d) :manager (:manager d) :depName (:depName d)
                            :currentValue (:currentValue d)
                            :message (if (seq (:warnings d))
                                       (str/join "; " (distinct (map :message (:warnings d))))
                                       "updates undefined (lookup produced no updates field)")}
                     e (assoc :exception (:index e)))))
        used (set (keep :exception warned))
        stale (for [e entries :when (and (:re e) (not (used (:index e))))]
                (str "stale lookup-exceptions #" (:index e) " (" (:dep e) " / " (:path e) "): matches no lookup failure; remove it"))
        pending (filter #(and (not (:skipReason %)) (seq (:updates %))) deps)
        stale-updates (for [d pending
                            :let [olds (filter #(some-> (release-instant %) (.isBefore limit)) (:updates d))]
                            :when (seq olds)]
                        {:packageFile (:packageFile d) :manager (:manager d) :depName (:depName d)
                         :currentValue (:currentValue d)
                         :newVersions (vec (distinct (keep :newVersion olds)))
                         :oldestRelease (str (first (sort (keep release-instant olds))))})
        ;; 公開時刻の無い更新は minimumReleaseAge の保留が何日待っても解けない (仕様 §9)。停滞候補は時刻で見るので拾えない
        unageable (for [d pending
                        :let [us (filter #(and (:pendingChecks %) (nil? (release-instant %))) (:updates d))]
                        :when (seq us)]
                    {:packageFile (:packageFile d) :manager (:manager d) :depName (:depName d)
                     :datasource (:datasource d) :currentValue (:currentValue d)
                     :newVersions (vec (distinct (keep #(or (:newVersion %) (:newDigest %)) us)))})
        dead-names (dead-rule-names config deps)
        failures (vec (remove :exception warned))
        errors (vec (concat errors stale))]
    {:failures failures
     :known (vec (filter :exception warned))
     :errors errors
     :pending (count pending)
     :stale-days stale-days
     :stale-updates (vec stale-updates)
     :unageable (vec unageable)
     :dead-rule-names dead-names
     :exit (if (or (seq failures) (seq errors) (seq dead-names)) 1 0)}))

(defn markdown [{:keys [failures known errors pending stale-days stale-updates unageable dead-rule-names]}]
  (str/join
   "\n"
   (concat
    ["## Renovate weekly lookup check" ""
     (format "- lookup 失敗 (未登録): %d / known (lookup-exceptions): %d / 台帳エラー: %d"
             (count failures) (count known) (count errors))
     (format "- 更新待ち依存: %d / うち %d 日より古い更新を持つ停滞候補: %d (報告のみ)" pending stale-days (count stale-updates))
     (format "- 公開時刻なしの保留 (minimumReleaseAge が解けず PR も承認候補も出ない): %d (報告のみ)" (count unageable))
     ""]
    (when (seq failures) (concat ["### lookup 失敗"] (for [f failures] (format "- `%s` %s: %s" (:packageFile f) (:depName f) (:message f))) [""]))
    (when (seq errors) (concat ["### 台帳エラー"] (for [e errors] (str "- " e)) [""]))
    (when (seq dead-rule-names)
      (concat ["### 規則名の取り違え (matchPackageNames は depName でなく packageName と照合する)"]
              (for [n dead-rule-names] (format "- `%s` → `%s` と書く" (:name n) (str/join "`, `" (:packageNames n)))) [""]))
    (when (seq known) (concat ["### known"] (for [f known] (format "- `%s` %s (#%d): %s" (:packageFile f) (:depName f) (:exception f) (:message f))) [""]))
    (when (seq stale-updates)
      (concat ["### 停滞候補"] (for [s stale-updates] (format "- `%s` %s %s → %s (%s)" (:packageFile s) (:depName s)
                                                        (:currentValue s) (str/join ", " (:newVersions s)) (:oldestRelease s))) [""]))
    (when (seq unageable)
      (concat ["### 公開時刻なしの保留"] (for [u unageable] (format "- `%s` %s (%s) %s → %s" (:packageFile u) (:depName u) (:datasource u)
                                                                (:currentValue u) (str/join ", " (:newVersions u)))) [""])))))

(defn -main [& args]
  (let [opts (try (parse-args args) (catch Exception e (binding [*out* *err*] (println (ex-message e))) (System/exit 2)))]
    (try
      (let [res (run opts)]
        (if (:json opts)
          (println (json/generate-string res))
          (println (markdown res)))
        (System/exit (:exit res)))
      (catch clojure.lang.ExceptionInfo e
        (if (= 2 (:exit (ex-data e)))
          (do (binding [*out* *err*] (println "input error:" (ex-message e)))
              (System/exit 2))
          (throw e))))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
