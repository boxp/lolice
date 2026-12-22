#!/usr/bin/env bb
;; BOXP-1149: 監視 cron 410f33d091fc の登録票照合（仕様: Obsidian Projects/task-board-monitor-reconcile/spec.md）。
;;
;;   bb /opt/data/scripts/supervision_reconcile.bb collect          照合して JSON を出す（vault・runbook は読むだけ）
;;   bb /opt/data/scripts/supervision_reconcile.bb ack --run RUN [--keep BOXP-1,BOXP-2]
;;                                                                  その回に読めた票を確認済みにする（RUN 不一致は拒否）
;;   bb /opt/data/scripts/supervision_reconcile.bb runbook [--ids BOXP-1,BOXP-2]
;;                                                                  runbook の手順・常設方針と指定票の登録行だけを出す（何も書かない）
;;   bb /opt/data/scripts/supervision_reconcile.bb status           状態の要約（何も書かない）
;;
;; 比較の基準は最後に ack した指紋（confirmed）。collect が途中で止まった回・ack されなかった回の変化は、
;; 次の collect にもう一度（retry として）出る。書くのは状態置き場（SUPERVISION_RECONCILE_STATE）だけ。
;; 終了コード: 0 = 完了（読めない票があっても 0）、1 = runbook・盤が読めない、2 = ack の拒否、3 = 実行中、64 = 使い方の誤り。
(ns supervision-reconcile
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files StandardCopyOption FileAlreadyExistsException]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]
           [java.time Instant Duration]))

(def ^:dynamic *env* nil) ; テストだけが差し替える（環境変数より優先）
(defn env [k default] (or (not-empty (get *env* k)) (not-empty (System/getenv k)) default))
(defn vault [] (env "SUPERVISION_RECONCILE_VAULT" "/home/boxp/Documents/obsidian-headless/BOXP"))
(defn runbook [] (env "SUPERVISION_RECONCILE_RUNBOOK" "/opt/data/kohako-task-supervision.md"))
(defn state-dir [] (env "SUPERVISION_RECONCILE_STATE" "/opt/data/cache/supervision-reconcile"))
(defn job-id [] (env "SUPERVISION_RECONCILE_JOB" "410f33d091fc"))
(defn now [] (str (Instant/now)))

(def lock-stale (Duration/ofMinutes 30))
(def tail-lines 12)
(def line-max 300)

;; ---- 読み取り -------------------------------------------------------------

(def registry-line
  ;; `- 802 …` `- 662/658 …` `- BOXP-123 …`。番号の直後は空白・区切り記号・行末だけ（`- 2026-11-07 …` `- 11:40 …` を除く）。
  #"^- (?:BOXP-)?(\d{1,5})((?:/(?:BOXP-)?\d{1,5})*)(?=[\s、・：（(]|$)")

(defn registry-ids
  "runbook の `## 明示登録` 節の登録票（BOXP-N、番号順、重複なし）。節が無ければ nil。"
  [text]
  (let [lines (str/split-lines text)
        body (->> lines
                  (drop-while #(not (re-matches #"^## 明示登録\s*$" %)))
                  seq)]
    (when body
      (->> (rest body)
           (take-while #(not (str/starts-with? % "## ")))
           (mapcat (fn [line]
                     (when-let [[_ a more] (re-find registry-line line)]
                       (cons a (map second (re-seq #"/(?:BOXP-)?(\d{1,5})" more))))))
           (map #(Long/parseLong %))
           distinct
           sort
           (map #(str "BOXP-" %))
           vec))))

(defn board-lanes
  "盤の票 → カードのあるレーンの一覧（盤の順）。"
  [text]
  (loop [[line & more] (str/split-lines text) lane nil acc {}]
    (if (nil? line)
      acc
      (let [lane (if (str/starts-with? line "## ") (str/trim (subs line 3)) lane)
            id (second (re-find #"\[\[Tickets/(BOXP-\d+)\|" line))]
        (recur more lane (if id (update acc id (fnil conj []) lane) acc))))))

(defn sha256 [^bytes bs]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") bs)]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn read-ticket
  "{:fp 指紋 :lanes … :tail …} か、読めなければ {:error 理由}。"
  [id lanes]
  (let [f (io/file (vault) "Tickets" (str id ".md"))]
    (try
      (if-not (.isFile f)
        {:error "missing"}
        (let [bs (Files/readAllBytes (.toPath f))
              text (String. bs "UTF-8")]
          {:fp (sha256 (.getBytes (str (str/join "," lanes) "\n" text) "UTF-8"))
           :lanes lanes
           :tail (->> (str/split-lines text)
                      (take-last tail-lines)
                      (mapv #(if (> (count %) line-max) (str (subs % 0 line-max) "…") %)))}))
      (catch Exception e {:error (str "unreadable: " (.getSimpleName (class e)))}))))

;; ---- 状態 -----------------------------------------------------------------

(defn state-file [name] (io/file (state-dir) name))

(defn read-json [name]
  (let [f (state-file name)]
    (when (.isFile f) (json/parse-string (slurp f)))))

(defn write-json! [name data]
  (let [dir (io/file (state-dir))
        _ (.mkdirs dir)
        tmp (Files/createTempFile (.toPath dir) (str name ".") ".tmp" (make-array FileAttribute 0))]
    (spit (.toFile tmp) (json/generate-string data {:pretty true}))
    (Files/move tmp (.toPath (state-file name))
                (into-array [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))))

(defn delete-state! [name] (io/delete-file (state-file name) true))

(defn with-lock [f]
  (.mkdirs (io/file (state-dir)))
  (let [lock (.toPath (state-file "lock"))
        take! #(try (Files/createFile lock (make-array FileAttribute 0)) true
                    (catch FileAlreadyExistsException _ false))]
    (if (or (take!)
            (let [age (Duration/between (.toInstant (Files/getLastModifiedTime lock (make-array java.nio.file.LinkOption 0)))
                                        (Instant/now))]
              (and (pos? (compare age lock-stale))
                   (do (Files/deleteIfExists lock) (take!)))))
      (try (f) (finally (Files/deleteIfExists lock)))
      {:exit 3 :out {"status" "busy" "message" "another collect/ack is running"}})))

(defn notice-at? [k] (or (= k 2) (and (>= k 10) (zero? (mod (- k 2) 8)))))

(defn previous-delivery
  "前回 collect 以後のこの cron の配送の写し（重複通知を避ける材料）。"
  [since]
  (let [dir (io/file (vault) "Projects" "cron-deliveries" "delivered-copies")
        prefix (str "cron-" (job-id) "-")
        since-i (Instant/parse since)
        floor (.toEpochMilli (.minus since-i (Duration/ofMinutes 1)))]
    (->> (or (.listFiles dir) [])
         (filter #(and (str/starts-with? (.getName ^java.io.File %) prefix)
                       (>= (.lastModified ^java.io.File %) floor)))
         (keep #(try (json/parse-string (slurp %)) (catch Exception _ nil)))
         (filter #(when-let [t (get % "sent_at")]
                    (try (not (neg? (compare (Instant/parse (str/replace t #"\+00:00$" "Z")) since-i)))
                         (catch Exception _ false))))
         (sort-by #(get % "sent_at"))
         (mapv (fn [d] {"sent_at" (get d "sent_at")
                        "failure" (boolean (get d "failure"))
                        "text" (let [t (str (get d "text"))] (if (> (count t) 400) (str (subs t 0 400) "…") t))})))))

;; ---- collect / ack ---------------------------------------------------------

(defn new-run-id [] (str (str/replace (subs (now) 0 19) #"[-:]" "") "Z-" (format "%06x" (rand-int 0xffffff))))

(defn collect []
  (let [st (or (read-json "state.json") {})
        prev (read-json "pending.json")
        streak (cond-> (get st "streak" 0) prev inc)
        run (new-run-id)
        at (now)
        prev-delivery (when prev (try (previous-delivery (get prev "collected_at")) (catch Exception _ nil)))
        rb (try (slurp (runbook)) (catch Exception _ nil))
        ids (some-> rb registry-ids)
        board (try (board-lanes (slurp (io/file (vault) "Boards" "Task Board.md"))) (catch Exception _ nil))]
    (if (or (nil? ids) (nil? board))
      (do (write-json! "state.json" (assoc st "streak" streak))
          (write-json! "pending.json" {"run" run "collected_at" at "failed" true "read" {}})
          {:exit 1
           :out {"run" run "status" "failed"
                 "reason" (cond (nil? rb) "runbook unreadable" (nil? ids) "runbook has no 明示登録 section" :else "board unreadable")
                 "streak" streak "unverified_notice" (notice-at? streak)
                 "last_full_confirm_at" (get st "last_full_confirm_at")
                 "previous_run_unacked" (some? prev) "previous_delivery" prev-delivery
                 "next" "do not ack this run; report the unverified range only when unverified_notice is true"}})
      (let [baseline (not (get st "based"))
            confirmed (get st "confirmed" {})
            reads (into (sorted-map) (map (fn [id] [id (read-ticket id (get board id []))]) ids))
            step (fn [[attempts since changed unreadable] [id r]]
                   (cond
                     (:error r)
                     [attempts (if baseline since (update since id #(or % at))) changed (conj unreadable {"id" id "error" (:error r)})]
                     baseline
                     [attempts since changed unreadable]
                     (not= (get confirmed id) (:fp r))
                     (let [n (inc (get attempts id 0))
                           s (get since id at)]
                       [(assoc attempts id n) (assoc since id s)
                        (conj changed {"id" id "lanes" (:lanes r) "new" (not (contains? confirmed id))
                                       "retry" (> n 1) "attempts" n "since" s "tail" (:tail r)})
                        unreadable])
                     :else
                     [(dissoc attempts id) (dissoc since id) changed unreadable]))
            [attempts since changed unreadable] (reduce step [(select-keys (get st "attempts" {}) ids)
                                                             (select-keys (get st "since" {}) ids) [] []] reads)
            unverified-ids (vec (concat (map #(get % "id") changed) (map #(get % "id") unreadable)))
            status (if (seq unreadable) "partial" "complete")]
        (write-json! "state.json" (assoc st "streak" streak "attempts" attempts "since" since))
        (write-json! "pending.json" {"run" run "collected_at" at
                                     "read" (into (sorted-map) (map (fn [[id r]] [id (:fp r)]) reads))})
        {:exit 0
         :out {"run" run "status" status "baseline" baseline "registry_count" (count ids)
               "changed" (if baseline [] changed) "unreadable" unreadable
               "unverified" {"count" (if baseline 0 (count unverified-ids))
                             "ids" (if baseline [] unverified-ids)
                             "since" (when-not baseline (first (sort (keep #(get since %) unverified-ids))))
                             "last_full_confirm_at" (get st "last_full_confirm_at")}
               "unverified_notice" (notice-at? streak) "streak" streak
               "previous_run_unacked" (some? prev) "previous_delivery" prev-delivery
               "next" (str "after handling, run: bb /opt/data/scripts/supervision_reconcile.bb ack --run " run
                           " (add --keep BOXP-N,... for tickets left for the next run)")}}))))

(defn ack [run kept]
  (let [st (or (read-json "state.json") {})
        p (read-json "pending.json")]
    (cond
      (or (nil? p) (not= run (get p "run")))
      {:exit 2 :out {"status" "refused" "reason" (if p "run does not match the latest collect" "no pending collect")
                     "pending_run" (get p "run")}}
      (get p "failed")
      {:exit 2 :out {"status" "refused" "reason" "the latest collect failed; nothing to confirm" "pending_run" run}}
      :else
      (let [read (get p "read")
            kept (set kept)
            ids (set (keys read))
            ok (into {} (filter (fn [[id fp]] (and fp (not (kept id)))) read))
            unreadable (sort (keep identity (map (fn [[id fp]] (when-not fp id)) read)))
            confirmed (merge (select-keys (get st "confirmed" {}) ids) ok)
            streak (if (seq unreadable) (inc (get st "streak" 0)) 0)
            st' (cond-> (assoc st "based" true "confirmed" confirmed "streak" streak
                               "attempts" (apply dissoc (select-keys (get st "attempts" {}) ids) (keys ok))
                               "since" (apply dissoc (select-keys (get st "since" {}) ids) (keys ok)))
                  (and (empty? unreadable) (empty? kept)) (assoc "last_full_confirm_at" (get p "collected_at")))]
        (write-json! "state.json" st')
        (delete-state! "pending.json")
        {:exit 0 :out {"status" "acked" "run" run "confirmed" (count ok) "kept" (vec (sort (filter ids kept)))
                       "unreadable" (vec unreadable) "streak" streak}}))))

(defn status []
  (let [st (or (read-json "state.json") {}) p (read-json "pending.json")]
    {:exit 0 :out {"based" (boolean (get st "based")) "confirmed_count" (count (get st "confirmed"))
                   "streak" (get st "streak" 0) "last_full_confirm_at" (get st "last_full_confirm_at")
                   "pending_run" (get p "run") "pending_failed" (boolean (get p "failed"))
                   "unconfirmed_since" (get st "since" {})}}))

;; ---- runbook（規則 11、BOXP-1317）-------------------------------------------

(def ticket-chars 4000)
(def total-chars 30000)
(def head-chars 80)
(def standing-line #"常設|Owner方針|登録されていないticket")

(defn line-ids
  "登録節の 1 行 → {:registered 登録行の番号 :ids その行が触れる番号}（どちらも \"BOXP-N\" の集合）。"
  [line]
  (let [boxp #(str "BOXP-" %)
        registered (when-let [[_ a more] (re-find registry-line line)]
                     (map boxp (cons a (map second (re-seq #"/(?:BOXP-)?(\d{1,5})" more)))))
        old-form (some->> line (re-find #"^- (BOXP-\d{1,5}):") second) ; 照合（registry-ids）は拾わない古い形
        loose (some->> line (re-find #"^- (\d{1,5})(?![\d:-])") second boxp)]
    {:registered (cond-> (set registered) old-form (conj old-form))
     :ids (into (set registered) (concat (when loose [loose]) (re-seq #"BOXP-\d{1,5}(?!\d)" line)))}))

(defn standing?
  "どの票の行でもない常設方針か（箇条書きでない文、または方針の語を含む票番号なしの箇条書き）。"
  [line registered]
  (boolean (and (empty? registered)
                (or (not (str/starts-with? line "- "))
                    (and (not (re-find #"^- \d" line)) (re-find standing-line line))))))

(defn split-runbook
  "{:rules 登録節の外の文 :entries [{:n 行番号 :line :ids :registered :standing}]}。登録節が無ければ nil。
  字下げの行は、上の行から票（:ids）と常設方針（:standing）を引き継ぐ。"
  [text]
  (let [numbered (map vector (rest (range)) (str/split-lines text))
        [before [heading & more]] (split-with #(not (re-matches #"^## 明示登録\s*$" (second %))) numbered)
        [section after] (split-with #(not (str/starts-with? (second %) "## ")) more)]
    (when heading
      {:rules (str/join "\n" (map second (concat before after)))
       :entries (->> (remove (comp str/blank? second) section)
                     (reductions (fn [parent [n line]]
                                   (let [{:keys [ids registered]} (line-ids line)]
                                     (if (re-find #"^\s" line)
                                       {:n n :line line :registered #{} :ids (into ids (:ids parent)) :standing (boolean (:standing parent))}
                                       {:n n :line line :registered registered :ids ids :standing (standing? line registered)})))
                                 nil)
                     rest
                     vec)})))

(defn unlinked? [entry] (and (empty? (:ids entry)) (not (:standing entry))))

(defn about?
  "行が票 id のものか。どの票にも結び付かない行は、裸の番号（例 `447は継続`）でも当てる。"
  [id entry]
  (or (contains? (:ids entry) id)
      (and (unlinked? entry)
           (some? (re-find (re-pattern (str "(?<![0-9A-Za-z-])" (subs id 5) "(?![0-9A-Za-z-])")) (:line entry))))))

(defn take-chars
  "合計が limit 以内の先頭の行（先頭の 1 行は長くても出す）。"
  [limit lines]
  (let [sums (reductions + (map count lines))]
    (vec (map first (take-while (fn [[_ i sum]] (or (zero? i) (<= sum limit))) (map vector lines (range) sums))))))

(defn runbook-part [ids]
  (if-let [{:keys [rules entries]} (some-> (try (slurp (runbook)) (catch Exception _ nil)) split-runbook)]
    (let [ids (distinct ids)
          ticket (fn [id]
                   (let [lines (mapv :line (filter #(about? id %) entries))
                         shown (if (= 1 (count ids)) lines (take-chars ticket-chars lines))]
                     {"registered" (boolean (some #((:registered %) id) entries))
                      "lines" shown "omitted_lines" (- (count lines) (count shown))}))
          [tickets not-shown] (loop [[id & more :as left] ids used 0 acc (array-map)]
                                (if-not id
                                  [acc []]
                                  (let [t (ticket id) used (+ used (reduce + (map count (get t "lines"))))]
                                    (if (and (seq acc) (> used total-chars))
                                      [acc (vec left)]
                                      (recur more used (assoc acc id t))))))]
      {:exit 0 :out {"status" "ok" "rules" rules
                     "standing" (mapv :line (filter :standing entries))
                     "unlinked" (mapv (fn [{:keys [n line]}] {"line" n "head" (subs line 0 (min head-chars (count line)))})
                                      (filter unlinked? entries))
                     "tickets" tickets "not_shown" not-shown}})
    {:exit 1 :out {"status" "failed" "reason" "runbook unreadable or has no 明示登録 section"}}))

(defn run-cmd
  "引数 → {:exit n :out data}。"
  [args]
  (let [[cmd & more] args
        opts (apply hash-map (if (even? (count more)) more []))]
    (case cmd
      "collect" (if (seq more) {:exit 64 :out {"status" "usage" "message" "collect takes no arguments"}} (with-lock collect))
      "ack" (let [run (get opts "--run")
                  keep (some-> (get opts "--keep") (str/split #","))]
              (if (or (str/blank? run) (odd? (count more)) (seq (dissoc opts "--run" "--keep"))
                      (some #(not (re-matches #"BOXP-\d+" %)) keep))
                {:exit 64 :out {"status" "usage" "message" "ack --run RUN [--keep BOXP-1,BOXP-2]"}}
                (with-lock #(ack run keep))))
      "status" (status)
      "runbook" (let [ids (some-> (get opts "--ids") (str/split #","))]
                  (if (or (odd? (count more)) (seq (dissoc opts "--ids")) (some #(not (re-matches #"BOXP-\d{1,5}" %)) ids))
                    {:exit 64 :out {"status" "usage" "message" "runbook [--ids BOXP-1,BOXP-2]"}}
                    (runbook-part ids)))
      {:exit 64 :out {"status" "usage" "message" "collect | ack --run RUN [--keep BOXP-N,...] | status | runbook [--ids BOXP-N,...]"}})))

(defn -main [& args]
  (let [{:keys [exit out]} (try (run-cmd args)
                                (catch Exception e {:exit 1 :out {"status" "error" "message" (.getMessage e)}}))]
    (println (json/generate-string out))
    (System/exit exit)))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
