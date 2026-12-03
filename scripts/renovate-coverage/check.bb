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

(def default-exclude-re
  #"(^|/)(docs/|node_modules/|testdata/|fixtures/)|\.md$|\.lock$|(^|/)(package-lock\.json|aqua-checksums\.json|\.terraform\.lock\.hcl)$|^(\.github/|\.gitlab/)?\.?renovate(rc)?\.json5?$|^\.renovaterc$")

(defn base-files
  "検査対象 = 追跡ファイルすべて − 既定の除外 − 例外台帳自身 (仕様 §2、拡張子の許可リストを持たない fail-closed)。
  バイナリは scan で読まない。"
  [root exceptions-path]
  (let [out (:out (p/shell {:dir root :out :string} "git" "ls-files"))
        exc-rel (when exceptions-path
                  (str (fs/relativize (fs/absolutize root) (fs/absolutize exceptions-path))))]
    (->> (str/split-lines out)
         (remove str/blank?)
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

(defn re-matches-at
  "re の全一致。→ [{:g [group0 group1 ..] :at [start0 start1 ..]}]"
  [re s]
  (let [m (re-matcher re s)]
    (loop [acc []]
      (if (.find m)
        (let [n (inc (.groupCount m))]
          (recur (conj acc {:g (mapv #(.group m (int %)) (range n))
                            :at (mapv #(.start m (int %)) (range n))})))
        acc))))

(defn at
  "候補に値の行内の位置 [start end) を付ける。"
  [cand start]
  (assoc cand :start start :end (+ start (count (:value cand)))))

(defn kv-candidates [line]
  (for [{[_ k v] :g [_ _ vs] :at} (re-matches-at kv-re line)
        :let [lk (str/lower-case k)]
        :when (not (str/includes? lk "apiversion"))
        :let [cand (cond
                     (and (re-find checksum-suffix-re k) (re-matches #"[0-9a-fA-F]{40,}" v))
                     {:kind "checksum" :key k :value v :base (key-base k checksum-suffix-re)}
                     (and (re-find pin-suffix-re k) (re-matches full-value-re v))
                     {:kind "pin" :key k :value v :base (key-base k pin-suffix-re)})]
        :when cand]
    (at cand vs)))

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
  (for [re [#"^\s*FROM\s+(?:--platform=\S+\s+)?(\S+)" #"^\s*-?\s*image:\s*[\"']?([^\s\"']+)"]
        {[_ ref] :g [_ rs] :at} (take 1 (re-matches-at re line))
        :let [c (parse-image-ref ref)]
        :when c]
    ;; tag / digest は参照の末尾
    (at c (- (+ rs (count ref)) (count (:value c))))))

(def url-key-re
  #"(?:^|[\s,{(])(?:export\s+|ARG\s+|ENV\s+)?[\"']?([A-Za-z_][A-Za-z0-9_.-]*)[\"']?\s*[:=]\s*[\"']?https?://")
(def url-suffix-re #"(?i)(url|uri)$")

(defn url-base
  "JAR_URL=https://… → JAR。名前を持たない url (curl https://…) や名前が url だけなら nil。"
  [line]
  (when-let [[_ k] (re-find url-key-re line)]
    (let [b (key-base k url-suffix-re)]
      (when-not (str/blank? b) b))))

(defn url-candidates [line]
  (let [base (url-base line)]
    (for [{[url] :g [us] :at} (re-matches-at #"https?://[^\s\"'<>)`]+" line)
          :when (not (re-find #"\$|\{\{|%" url))
          :let [path (str/replace url #"^https?://[^/]+" "")
                m (first (re-matches-at #"(?:/|-|_|@)(v?\d+\.\d+(?:\.\d+)*(?:-[0-9A-Za-z.]+)?)(?=[/._-]|$)" path))]
          :when m]
      (at (cond-> {:kind "url" :key url :value (get-in m [:g 1])} base (assoc :base base))
          (+ us (- (count url) (count path)) (get-in m [:at 1]))))))

(defn action-candidates [line]
  (for [{[_ action ref] :g [_ _ rs] :at} (re-matches-at #"\buses:\s*[\"']?([^\s@\"']+)@([^\s\"'#]+)" line)
        :when (not (or (str/starts-with? action "./") (str/starts-with? action "docker://")))]
    (at {:kind "action" :key action :value ref} rs)))

(defn overlap? [a b]
  (and (< (:start a) (:end b)) (< (:start b) (:end a))))

(defn dedupe-by-position
  "同じ箇所 (値の位置が重なる) を別規則で二重に拾った候補だけを 1 つにまとめる。
  同じ値でも位置が違えば別の固定として残す (仕様 §3)。"
  [cands]
  (reduce (fn [acc c] (if (some #(overlap? % c) acc) acc (conj acc c))) [] cands))

(defn line-candidates [line]
  (dedupe-by-position (concat (kv-candidates line) (image-candidates line) (url-candidates line) (action-candidates line))))

;; ---------------------------------------------------------------- 判定

(defn norm [v]
  (some-> v str str/trim (str/replace #"^sha256:" "") (str/replace #"^v(?=\d)" "")))

(def harmless-skip #{"github-token-required"})

(defn index-all [s sub]
  (loop [from 0 acc []]
    (let [i (str/index-of s sub from)]
      (if (nil? i) acc (recur (inc i) (conj acc i))))))

(defn line-hit
  "replaceString を持つ依存と候補の関係 (仕様 §4.2(a))。
  :span  = replaceString のある行が候補の行の中に現れ、その範囲が候補の値の位置を含む。
  :whole = 候補の行全体が replaceString の 1 行に含まれ (複数行の一致)、候補の値が replaceString にある。
  nil    = どちらでもない (同じ行・同じ値の別の固定を巻き込まない)。"
  [{:keys [text value start end]} dep]
  (let [rs (str (:replaceString dep))
        t (str/trim text)
        rs-lines (->> (str/split-lines rs)
                      (map str/trim) (remove str/blank?)
                      (remove #(str/starts-with? % "#")))]
    (cond
      (some (fn [l] (some #(and (<= % start) (<= end (+ % (count l)))) (index-all text l))) rs-lines) :span
      (and (str/includes? rs (str value)) (some #(str/includes? % t) rs-lines)) :whole)))

(defn value-hit?
  "replaceString を持たない依存: 値が一致する。"
  [value dep]
  (let [nv (norm value)]
    (boolean (some #(= nv (norm %)) (keep dep [:currentValue :currentDigest :lockedVersion :currentVersion])))))

(defn slot
  "候補が依存のどの枠を使うか (仕様 §4): 値が currentDigest と一致すれば :digest、それ以外は :value。"
  [value dep]
  (if (and (:currentDigest dep) (= (norm value) (norm (:currentDigest dep)))) :digest :value))

(defn classify
  "claimed: 既に候補を covered にした [依存の id 枠] の集合。→ [結果 claimed']"
  [deps-by-file exceptions claimed {:keys [file text value] :as cand}]
  (let [exc (first (filter #(and (glob-match? (str (:path %)) file) (:re %) (re-find (:re %) text)) exceptions))
        deps (map-indexed (fn [i d] (assoc d ::id [file i])) (get deps-by-file file))
        rs-deps (filter :replaceString deps)
        ;; 1 依存が covered にできる候補は版の枠と digest の枠にそれぞれ 1 つだけ (claimed)。同じ行・同じ値の別の固定を巻き込まない
        free? #(not (claimed [(::id %) (slot value %)]))
        span-hits (filter #(and (free? %) (= :span (line-hit cand %))) rs-deps)
        whole-hits (filter #(and (free? %) (= :whole (line-hit cand %))) rs-deps)
        val-hits (filter #(and (not (:replaceString %)) (free? %) (value-hit? value %)) deps)
        hits (concat span-hits whole-hits val-hits)
        usable? #(not (and (:skipReason %) (not (harmless-skip (:skipReason %)))))
        good (first (filter usable? hits))
        claim (fn [d] (if d (conj claimed [(::id d) (slot value d)]) claimed))]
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

(defn owner-prefix?
  "持ち主の接頭辞 owner が checksum の接頭辞 cb の先頭部分 (同じか、続きが _)。"
  [owner cb]
  (and (not (str/blank? owner))
       (or (= owner cb) (str/starts-with? cb (str owner "_")))))

(defn checksum-owners
  "checksum 候補 r の持ち主 (仕様 §4.3)。(a) 同じファイルで接頭辞が同じ pin、
  (b) 無ければ前後 3 行以内で接頭辞が先頭部分になる url・pin のうち接頭辞の最も長いもの。"
  [same-file r]
  (let [cb (:base r)
        same (filter #(and (= "pin" (:kind %)) (= cb (:base %))) same-file)
        near (filter #(and (#{"url" "pin"} (:kind %))
                           (<= (abs (- (:line %) (:line r))) 3)
                           (owner-prefix? (:base %) cb))
                     same-file)]
    (if (seq same)
      same
      (when (seq near)
        (let [longest (apply max (map (comp count :base) near))]
          (filter #(= longest (count (:base %))) near))))))

(defn resolve-checksums
  "uncovered な checksum 候補は、持ち主がすべて covered/excepted なら checksum-companion。"
  [results]
  (let [ok? #(#{"covered" "excepted"} (:status %))
        by-file (group-by :file results)]
    (mapv (fn [r]
            (let [owners (when (and (= "checksum" (:kind r)) (= "uncovered" (:status r)))
                           (checksum-owners (by-file (:file r)) r))]
              (if (and (seq owners) (every? ok? owners))
                (assoc r :status "checksum-companion"
                       :detail (str "owner " (str/join ", " (map #(str (:file %) ":" (:line %)) owners)) " is monitored"))
                r)))
          results)))

(def comment-line-re #"^\s*(#|//|;)")

(defn strip-trailing-comment
  "行の途中の ` # ` 以降 (shell / YAML / HCL のコメント) を落とす。"
  [text]
  (str/replace text #"\s#(\s.*)?$" ""))

(def block-start-re
  #"^(\s*)(?:-\s+)?[\"']?([A-Za-z_][A-Za-z0-9_.-]*)[\"']?\s*:\s*[>|][-+0-9]*\s*$")
(def quoted-value-re (re-pattern (str "[\"'](" value-re-str ")[\"']")))

(defn indent-of [text] (count (re-find #"^\s*" text)))

(defn block-candidates
  "YAML の複数行の値 (KEY: >- / KEY: |) で KEY が pin の名前規則に当たるとき、KEY より深い
  後続行の引用符付きの版らしい値を pin 候補にする (仕様 §3 block)。→ {行 index [候補 ..]}"
  [lines]
  (loop [i 0 cur nil acc {}]
    (if (>= i (count lines))
      acc
      (let [text (nth lines i)]
        (if (and cur (or (str/blank? text) (> (indent-of text) (:indent cur))))
          (recur (inc i) cur
                 (if (or (str/blank? text) (re-find comment-line-re text))
                   acc
                   (assoc acc i (vec (for [{[_ v] :g [_ vs] :at} (re-matches-at quoted-value-re (strip-trailing-comment text))]
                                       (at {:kind "pin" :key (:key cur) :value v
                                            :base (key-base (:key cur) pin-suffix-re)} vs))))))
          (let [[_ ind k] (re-find block-start-re text)]
            (recur (inc i)
                   (when (and k (re-find pin-suffix-re k)
                              (not (str/includes? (str/lower-case k) "apiversion")))
                     {:indent (count ind) :key k})
                   acc)))))))


(defn scan [root files]
  (for [rel files
        :let [content (try (slurp (str (fs/path root rel))) (catch Exception _ nil))]
        :when (and content (not (str/includes? (subs content 0 (min 8000 (count content))) "\u0000")))
        :let [lines (str/split-lines content)
              blocks (if (re-find #"\.ya?ml$" rel) (block-candidates lines) {})]
        [i text] (map-indexed vector lines)
        :when (and (< (count text) 2000) (not (re-find comment-line-re text)))
        c (dedupe-by-position (concat (line-candidates (strip-trailing-comment text)) (get blocks i)))]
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
    {:results (mapv #(dissoc % :base :start :end) results)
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
