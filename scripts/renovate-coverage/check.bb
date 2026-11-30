#!/usr/bin/env bb
;; BOXP-852: Renovate 監視漏れ検査。
;; repo に固定された依存 (版・commit・digest・checksum) の候補を行単位で拾い、
;; Renovate 自身の抽出結果 (renovate --platform=local --dry-run=extract --report-type=file)
;; と照合する。抽出されていない候補は、例外台帳で理由・代替監視・見直し条件が
;; 明示されていない限り失敗にする。
;;
;; 仕様: Obsidian Projects/renovate-coverage-audit/coverage-gate-spec.md
;; boxp/arch と boxp/lolice に同じ内容で置く (片方を直したらもう片方も直す)。
;;
;; usage: bb check.bb --report REPORT.json [--root DIR] [--exceptions FILE] [--json]
;; exit: 0 = 漏れなし, 1 = 漏れ・台帳エラー, 2 = 入力異常 (fail-closed)
(ns renovate-coverage.check
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]))

;; ---------------------------------------------------------------- 入力

(defn parse-args [args]
  (loop [m {:root "." :exceptions ".github/renovate-coverage-exceptions.yaml"} [a & more] args]
    (case a
      nil m
      "--root" (recur (assoc m :root (first more)) (rest more))
      "--report" (recur (assoc m :report (first more)) (rest more))
      "--exceptions" (recur (assoc m :exceptions (first more)) (rest more))
      "--json" (recur (assoc m :json true) more)
      (throw (ex-info (str "unknown argument: " a) {:exit 2})))))

(defn fail-input! [msg]
  (throw (ex-info msg {:exit 2})))

(defn load-report
  "Renovate report → {packageFile [dep ...]}。読めない・空なら入力異常。"
  [path]
  (when-not (and path (fs/exists? path))
    (fail-input! (str "Renovate report not found: " path)))
  (let [r (try (json/parse-string (slurp path) true)
               (catch Exception e (fail-input! (str "Renovate report unreadable: " (ex-message e)))))
        managers (some-> r :repositories vals first :packageFiles)]
    (when (empty? managers)
      (fail-input! "Renovate report has no packageFiles (extraction failed?)"))
    (reduce (fn [acc [manager pfs]]
              (reduce (fn [acc pf]
                        (update acc (:packageFile pf) (fnil into [])
                                (map #(assoc % :manager (name manager)) (:deps pf))))
                      acc pfs))
            {} managers)))

(defn glob-match? [glob rel]
  (let [m (.getPathMatcher (java.nio.file.FileSystems/getDefault) (str "glob:" glob))]
    (.matches m (java.nio.file.Paths/get rel (make-array String 0)))))

(def required-exception-keys [:path :match :reason :alternative :review])

(defn load-exceptions
  "→ {:exceptions [..] :exclude-paths [..] :errors [..]}。ファイルが無ければ空。"
  [path]
  (if-not (and path (fs/exists? path))
    {:exceptions [] :exclude-paths [] :errors []}
    (let [y (try (yaml/parse-string (slurp path))
                 (catch Exception e (fail-input! (str "exceptions file unreadable: " (ex-message e)))))
          excs (vec (map-indexed (fn [i e] (assoc (into {} e) :index i)) (:exceptions y)))
          excl (vec (map #(into {} %) (:exclude-paths y)))
          errors (concat
                  (for [e excs
                        k required-exception-keys
                        :when (str/blank? (some-> (get e k) str))]
                    (str "exception #" (:index e) ": missing " (name k)))
                  (for [e excs
                        :let [m (:match e)]
                        :when (not (str/blank? (str m)))
                        :let [err (try (re-pattern m) nil (catch Exception ex (ex-message ex)))]
                        :when err]
                    (str "exception #" (:index e) ": invalid match regex: " err))
                  (for [[i x] (map-indexed vector excl)
                        k [:path :reason :alternative :review]
                        :when (str/blank? (some-> (get x k) str))]
                    (str "exclude-paths #" i ": missing " (name k))))]
      {:exceptions (mapv #(cond-> % (not (str/blank? (str (:match %))))
                            (assoc :re (try (re-pattern (:match %)) (catch Exception _ nil))))
                         excs)
       :exclude-paths excl
       :errors (vec errors)})))

;; ---------------------------------------------------------------- 対象ファイル

(def include-re
  #"(^|/)(Dockerfile[^/]*|[^/]+\.dockerfile|[^/]+\.ya?ml|[^/]*\.env|[^/]+\.sh|[^/]+\.bash|[^/]+\.bb|[^/]+\.tf|[^/]+\.hcl|[^/]+\.toml|\.tool-versions|[^/]+\.cfg)$")

(def default-exclude-re
  #"(^|/)(docs/|node_modules/|testdata/|fixtures/)|\.md$|\.lock$|(^|/)(package-lock\.json|aqua-checksums\.json|\.terraform\.lock\.hcl)$")

(defn base-files [root exceptions-path]
  (let [out (:out (p/shell {:dir root :out :string} "git" "ls-files"))
        exc-rel (when exceptions-path
                  (str (fs/relativize (fs/absolutize root) (fs/absolutize exceptions-path))))]
    (->> (str/split-lines out)
         (remove str/blank?)
         (filter #(re-find include-re %))
         (remove #(re-find default-exclude-re %))
         (remove #(= % exc-rel))
         sort)))

(defn excluded? [exclude-paths rel]
  (some #(glob-match? (str (:path %)) rel) exclude-paths))

;; ---------------------------------------------------------------- 候補

(def value-re-str
  "(?:sha256:[0-9a-f]{64}|[0-9a-f]{40}|v?\\d+(?:\\.\\d+)+(?:[-+~][0-9A-Za-z][0-9A-Za-z.+~_-]*)?)")

(def kv-re
  (re-pattern
   (str "(?:^|[\\s,{(\"'-])(?:export\\s+|ARG\\s+|ENV\\s+)?[\"']?([A-Za-z_][A-Za-z0-9_.-]*)[\"']?\\s*[:=]\\s*[\"']?"
        "(" value-re-str "|[0-9a-fA-F]{40,})"
        "(?=$|[\\s,}\"'#;)\\]])")))

(def pin-suffix-re #"(?i)(version|ver|ref|commit|sha|digest|tag|revision|release)$")
(def checksum-suffix-re #"(?i)(sha1|sha256|sha384|sha512|checksum|hash|integrity)$")
(def full-value-re (re-pattern (str "^" value-re-str "$")))

(defn key-base
  "XTERM_SHA512 → XTERM、XTERM_VERSION → XTERM (比較用に大文字・区切り除去)。"
  [k suffix-re]
  (-> k (str/replace suffix-re "") (str/replace #"[_.-]+$" "") str/upper-case))

(defn kv-candidates [line]
  (for [[_ k v] (re-seq kv-re line)
        :let [lk (str/lower-case k)]
        :when (not (str/includes? lk "apiversion"))
        :let [cand (cond
                     (and (re-find checksum-suffix-re k) (re-matches #"[0-9a-fA-F]{40,}" v))
                     {:kind "checksum" :key k :value v :base (key-base k checksum-suffix-re)}
                     (and (re-find pin-suffix-re k) (re-matches full-value-re v))
                     {:kind "pin" :key k :value v :base (key-base k pin-suffix-re)})]
        :when cand]
    cand))

(defn parse-image-ref [ref]
  (when-not (or (str/includes? ref "$") (str/includes? ref "{{"))
    (let [[name digest] (str/split ref #"@" 2)
          slash (str/last-index-of name "/")
          colon (str/last-index-of name ":")
          tag (when (and colon (or (nil? slash) (> colon slash))) (subs name (inc colon)))]
      (cond
        (and digest (re-matches #"sha256:[0-9a-f]{64}" digest)) {:kind "image" :key ref :value digest}
        (and tag (re-matches full-value-re tag)) {:kind "image" :key ref :value tag}))))

(defn image-candidates [line]
  (keep parse-image-ref
        (concat
         (when-let [[_ ref] (re-find #"^\s*FROM\s+(?:--platform=\S+\s+)?(\S+)" line)] [ref])
         (when-let [[_ ref] (re-find #"^\s*-?\s*image:\s*[\"']?([^\s\"']+)" line)] [ref]))))

(defn url-candidates [line]
  (for [url (re-seq #"https?://[^\s\"'<>)`]+" line)
        :when (not (re-find #"\$|\{\{|%" url))
        :let [path (str/replace url #"^https?://[^/]+" "")
              m (re-find #"(?:/|-|_|@)(v?\d+\.\d+(?:\.\d+)*(?:-[0-9A-Za-z.]+)?)(?=[/._-]|$)" path)]
        :when m]
    {:kind "url" :key url :value (second m)}))

(defn action-candidates [line]
  (for [[_ action ref] (re-seq #"\buses:\s*[\"']?([^\s@\"']+)@([^\s\"'#]+)" line)
        :when (not (or (str/starts-with? action "./") (str/starts-with? action "docker://")))]
    {:kind "action" :key action :value ref}))

(defn line-candidates [line]
  (->> (concat (kv-candidates line) (image-candidates line) (url-candidates line) (action-candidates line))
       (reduce (fn [acc c] (if (some #(= (:value %) (:value c)) acc) acc (conj acc c))) [])))

;; ---------------------------------------------------------------- 判定

(defn norm [v]
  (some-> v str str/trim (str/replace #"^sha256:" "") (str/replace #"^v(?=\d)" "")))

(def harmless-skip #{"github-token-required"})

(defn line-hit?
  "replaceString を持つ依存: その行が候補の行に含まれる (または逆) うえで、候補の値が
  replaceString の中にある (同じ行の別の固定を巻き込まない)。"
  [text value dep]
  (let [t (str/trim text)
        rs-lines (->> (str/split-lines (str (:replaceString dep)))
                      (map str/trim) (remove str/blank?)
                      (remove #(str/starts-with? % "#")))]
    (boolean (and (str/includes? (str (:replaceString dep)) (str value))
                  (some #(or (str/includes? t %) (str/includes? % t)) rs-lines)))))

(defn value-hit?
  "replaceString を持たない依存: 値が一致する。"
  [value dep]
  (let [nv (norm value)]
    (boolean (some #(= nv (norm %)) (keep dep [:currentValue :currentDigest :lockedVersion :currentVersion])))))

(defn classify
  "claimed: 既に候補を covered にした replaceString 無し依存の id 集合。→ [結果 claimed']"
  [deps-by-file exceptions claimed {:keys [file text value] :as cand}]
  (let [exc (first (filter #(and (glob-match? (str (:path %)) file) (:re %) (re-find (:re %) text)) exceptions))
        deps (map-indexed (fn [i d] (assoc d ::id [file i])) (get deps-by-file file))
        rs-hits (filter #(and (:replaceString %) (line-hit? text value %)) deps)
        val-hits (filter #(and (not (:replaceString %)) (not (claimed (::id %))) (value-hit? value %)) deps)
        hits (concat rs-hits val-hits)
        usable? #(not (and (:skipReason %) (not (harmless-skip (:skipReason %)))))
        good (first (filter usable? hits))
        claim (fn [d] (if (and d (not (:replaceString d))) (conj claimed (::id d)) claimed))]
    (cond
      exc [(assoc cand :status "excepted" :exception (:index exc) :detail (:reason exc)) claimed]
      good [(assoc cand :status "covered" :detail (str (:manager good) " " (:depName good))) (claim good)]
      (seq hits) [(assoc cand :status "detected-skipped"
                         :detail (str (:manager (first hits)) " " (:depName (first hits))
                                      " skipReason=" (:skipReason (first hits))))
                  (claim (first hits))]
      :else [(assoc cand :status "uncovered") claimed])))

(defn classify-all [deps-by-file exceptions cands]
  (first (reduce (fn [[acc claimed] c]
                   (let [[r claimed'] (classify deps-by-file exceptions claimed c)]
                     [(conj acc r) claimed']))
                 [[] #{}] cands)))

(defn resolve-checksums
  "checksum 候補は、同じファイルの同じ接頭辞の版 (pin) か、前後 3 行以内の url・pin が
  covered/excepted なら checksum-companion。"
  [results]
  (let [ok? #(#{"covered" "excepted"} (:status %))
        ok-bases (set (for [r results :when (and (= "pin" (:kind r)) (ok? r))]
                        [(:file r) (:base r)]))
        ok-urls (group-by :file (filter #(and (#{"url" "pin"} (:kind %)) (ok? %)) results))
        near-url? (fn [r] (some #(<= (abs (- (:line %) (:line r))) 3) (get ok-urls (:file r))))]
    (mapv (fn [r]
            (if (and (= "checksum" (:kind r)) (= "uncovered" (:status r))
                     (or (ok-bases [(:file r) (:base r)]) (near-url? r)))
              (assoc r :status "checksum-companion" :detail (str "version " (:base r) " is monitored"))
              r))
          results)))

(def comment-line-re #"^\s*(#|//|;)")

(defn strip-trailing-comment
  "行の途中の ` # ` 以降 (shell / YAML / HCL のコメント) を落とす。"
  [text]
  (str/replace text #"\s#(\s.*)?$" ""))

(defn scan [root files]
  (for [rel files
        :let [content (try (slurp (str (fs/path root rel))) (catch Exception _ nil))]
        :when (and content (not (str/includes? (subs content 0 (min 8000 (count content))) "\u0000")))
        [i text] (map-indexed vector (str/split-lines content))
        :when (and (< (count text) 2000) (not (re-find comment-line-re text)))
        c (line-candidates (strip-trailing-comment text))]
    (assoc c :file rel :line (inc i) :text text)))

(def failing #{"uncovered" "detected-skipped"})

(defn run [{:keys [root report exceptions]}]
  (let [deps (load-report report)
        {excs :exceptions excl :exclude-paths errs :errors} (load-exceptions exceptions)
        all-files (base-files root exceptions)
        files (remove #(excluded? excl %) all-files)
        stale-excl (for [[i x] (map-indexed vector excl)
                         :when (not-any? #(glob-match? (str (:path x)) %) all-files)]
                     (str "stale exclude-paths #" i " (" (:path x) "): matches no file; remove it"))
        results (->> (scan root files)
                     (classify-all deps excs)
                     resolve-checksums)
        used (set (keep :exception results))
        stale (for [e excs :when (and (:re e) (not (used (:index e))))]
                (str "stale exception #" (:index e) " (" (:path e) " / " (:match e) "): matches no candidate; remove it"))
        errors (vec (concat errs stale stale-excl))
        bad (filter #(failing (:status %)) results)]
    {:results (mapv #(dissoc % :base) results)
     :errors errors
     :summary (frequencies (map :status results))
     :exit (if (or (seq bad) (seq errors)) 1 0)}))

(defn print-text [{:keys [results errors summary exit]}]
  (doseq [r (sort-by (juxt :status :file :line) results)
          :when (not= "covered" (:status r))]
    (println (format "%-18s %s:%d [%s] %s%s" (:status r) (:file r) (:line r) (:kind r) (:value r)
                     (if (:detail r) (str "  — " (:detail r)) ""))))
  (doseq [e errors] (println "ERROR" e))
  (println "summary:" (pr-str summary))
  (when (= 1 exit)
    (println)
    (println "Renovate が抽出していない固定依存があります。renovate.json5/renovate.json に")
    (println "custom manager 等を足して Renovate に追わせるか、意図的に追わないなら")
    (println ".github/renovate-coverage-exceptions.yaml に reason / alternative / review を書いてください。")))

(defn -main [& args]
  (let [opts (try (parse-args args) (catch Exception e (binding [*out* *err*] (println (ex-message e))) (System/exit 2)))]
    (try
      (let [res (run opts)]
        (if (:json opts)
          (println (json/generate-string res))
          (print-text res))
        (System/exit (:exit res)))
      (catch clojure.lang.ExceptionInfo e
        (if (= 2 (:exit (ex-data e)))
          (do (binding [*out* *err*] (println "input error:" (ex-message e)))
              (when (:json opts) (println (json/generate-string {:results [] :errors [(ex-message e)] :exit 2})))
              (System/exit 2))
          (throw e))))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
