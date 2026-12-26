#!/usr/bin/env bb
;; BOXP-1438（Obsidian Projects/codex-drive-backup/spec.md §5-3a）: 起動時の索引の並列読みを実 Drive で測る 1 回限りの Job。
;; 1. 本番の置き場は一覧だけ（暗号名の件数・重複・長さ）。本人保管の鍵 K は持たない。
;; 2. 新しい boxp1438-bench を作り、使い捨ての鍵で索引を書き、lolice#2204 の読取コードで同時 1・4・8・4 個で読む。
;; 3. 作ったフォルダの ID を根にした設定で中身を消し、空になったフォルダを rmdir する。
;; gd:（Drive 全体を触れる設定）は gd! だけが使い、許した操作のほかは拒む。
;; 名前・ID・鍵・トークン・rclone のエラー文は出さない。IDX-BENCH {json} の行だけ出す。
(ns idx-bench
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn env [k d] (or (System/getenv k) d))
(def prod "boxp1078-codex-longhorn")
(def bench "boxp1438-bench")
(def files-n (parse-long (env "BENCH_FILES" "400")))
(def settle-ms (parse-long (env "BENCH_SETTLE_MS" "3000")))
(def tmp (env "BENCH_TMP" "/work"))
(def rclone-bin (env "RCLONE" "/rbin/rclone"))

(defn out! [ev m] (println (str "IDX-BENCH " (json/generate-string (assoc m :ev ev)))) (flush))
(defn stop! [code & [m]] (throw (ex-info "stop" (assoc m :code code))))
(defn secs [t0] (/ (- (System/currentTimeMillis) t0) 1000.0))

(defn time-ok? [inst] (not (<= 1 (.getHour (.atZone inst java.time.ZoneOffset/UTC)) 6)))

;; --- rclone の呼び出し -------------------------------------------------------------

(defn gd-allowed? [args]
  (let [[op path] args]
    (boolean
     (and (= 2 (count args))
          (or (and (= op "lsjson")
                   (or (= path "gd:") (= path (str "gd:" prod))
                       (re-matches (re-pattern (str "gd:" prod "/[0-9a-zA-Z]+")) path)))
              (and (#{"mkdir" "rmdir"} op) (= path (str "gd:" bench))))))))

(defn run-rclone [child-env timeout-ms args & [in]]
  (let [pr (p/process (into [rclone-bin] args) {:env child-env :in (or in "") :out :string :err :string})
        r (deref pr timeout-ms nil)]
    (when-not r (p/destroy-tree pr) (stop! "timeout" {:op (first args)}))
    (when-not (zero? (:exit r)) (stop! "rclone_failed" {:op (first args) :exit (:exit r)}))
    (:out r)))

(defn gd! [args]
  (when-not (gd-allowed? args) (stop! "refused"))
  (run-rclone (into {} (System/getenv)) (* 15 60 1000) args))

(defn gd-list [path]
  (let [out (gd! ["lsjson" path])
        v (try (json/parse-string out true) (catch Exception _ nil))]
    (when-not (sequential? v) (stop! "list_unreadable"))
    v))

(defn bench-env
  "作ったフォルダの ID を根にした gdb: と、使い捨ての鍵の gdbc: だけの環境。gd: の設定は渡さない。"
  [folder-id]
  (let [e (into {} (System/getenv))
        gd "RCLONE_CONFIG_GD_"]
    (when (str/blank? folder-id) (stop! "no_folder_id"))
    (merge (into {} (remove (fn [[k _]] (str/starts-with? k gd)) e))
           (into {} (for [[k v] e :when (str/starts-with? k gd)] [(str "RCLONE_CONFIG_GDB_" (subs k (count gd))) v]))
           {"RCLONE_CONFIG_GDB_ROOT_FOLDER_ID" folder-id})))

(defn with-crypt [benv]
  (let [r (java.security.SecureRandom.)
        obs (fn [] (let [b (byte-array 32)]
                     (.nextBytes r b)
                     (str/trim (run-rclone benv 60000 ["obscure" "-"] (apply str (map #(format "%02x" (bit-and % 0xff)) b))))))
        k "RCLONE_CONFIG_GDBC_"]
    (assoc benv (str k "TYPE") "crypt" (str k "REMOTE") "gdb:data" (str k "FILENAME_ENCRYPTION") "standard"
           (str k "DIRECTORY_NAME_ENCRYPTION") "true" (str k "PASSWORD") (obs) (str k "PASSWORD2") (obs))))

;; --- 本番の一覧 --------------------------------------------------------------------

(defn idx-summary [entries]
  (let [fs (remove :IsDir entries) names (map :Name fs)]
    {:files (count fs) :dirs (count (filter :IsDir entries))
     :dup (- (count names) (count (set names)))
     :other_len (count (remove #(= 26 (count %)) names))
     :bytes (reduce + 0 (map :Size fs))}))

(defn prod-check!
  "本番の直下のフォルダを 1 つずつ一覧し、フォルダごとの数だけ出す。どれが idx かは 26 文字の名前の数で分かる。"
  [root]
  (when-not (= 1 (count (filter #(= prod (:Name %)) root))) (stop! "prod_folder"))
  (let [top (gd-list (str "gd:" prod))]
    {:top_dup (- (count top) (count (set (map :Name top))))
     :top_files (count (remove :IsDir top))
     :folders (vec (for [d (filter :IsDir top)]
                     (let [t0 (System/currentTimeMillis)]
                       (assoc (idx-summary (gd-list (str "gd:" prod "/" (:Name d)))) :list_secs (secs t0)))))}))

;; --- 試験フォルダ --------------------------------------------------------------------

(defn bench-entries [] (filter #(= bench (:Name %)) (gd-list "gd:")))

(defn create-bench! []
  (gd! ["mkdir" (str "gd:" bench)])
  (loop [n 0]
    (Thread/sleep settle-ms)
    (let [es (bench-entries)]
      (cond (> (count es) 1) (stop! "not_unique")
            (= 1 (count es)) (if (and (:IsDir (first es)) (not (str/blank? (:ID (first es)))))
                               (:ID (first es)) (stop! "not_seen"))
            (>= n 9) (stop! "not_seen")
            :else (recur (inc n))))))

(defn cleanup! [benv folder-id]
  (try
    (let [purged (try (run-rclone benv (* 10 60 1000) ["purge" "gdb:data"]) true (catch Exception _ false))
          es (bench-entries)]
      (when-not (= [folder-id] (map :ID es)) (stop! "id_changed"))
      ;; rmdir は中身があると失敗する。purge が「data が無い」で失敗しただけなら、ここで通る。
      (gd! ["rmdir" (str "gd:" bench)])
      (Thread/sleep settle-ms)
      (when (seq (bench-entries)) (stop! "still_listed"))
      (out! "cleanup" {:cleanup "ok" :purged purged})
      true)
    (catch Exception e (out! "cleanup" {:cleanup "failed" :code (:code (ex-data e) "error")}) false)))

;; --- 計測 --------------------------------------------------------------------------

(defn hex64 [^java.util.Random r]
  (let [b (byte-array 32)] (.nextBytes r b) (apply str (map #(format "%02x" (bit-and % 0xff)) b))))

(defn make-seg
  "本番の索引 1 個（平均 約 6.7 KB）に近い大きさの、中身に意味の無い索引。"
  [r n]
  (let [pack (format "%013d-%08d" n n)]
    {"v" 1 "seq" n "pack" pack "size" 67108864
     "add" (vec (for [i (range 28)]
                  (let [s (hex64 r)]
                    [(str "backupstore/volumes/00/00/bench/blocks/" (subs s 0 2) "/" (subs s 2 4) "/" s ".blk") (* i 1000) 1000 s])))}))

(defn write-local! [dir]
  (let [r (java.util.Random. 1438)]
    (doseq [n (range 1 (inc files-n))]
      (let [f (io/file dir (format "%010d.json" n))]
        (io/make-parents f) (spit f (json/generate-string (make-seg r n)))))))

(defn round! [cenv readers expected]
  (let [v #(var-get (ns-resolve 'pack-s3 %))
        log (io/file tmp "rclone.log")
        _ (.delete log)
        rcd (p/process [rclone-bin "rcd" "--rc-addr" "127.0.0.1:5572" "--rc-no-auth" "--log-file" (str log) "--log-level" "DEBUG"]
                       {:env cenv :out :discard :err :discard})]
    (try
      (alter-var-root (ns-resolve 'pack-s3 'config) assoc :remote "gdbc:" :work tmp :rclone-log (str log) :boot-readers readers)
      (reset! (v 'stats) {}) (reset! (v 'rclone-log-offset) 0)
      ((v 'wait-rc!))
      (let [t0 (System/currentTimeMillis)
            files ((v 'list-files) "")
            list-secs (secs t0)
            t1 (System/currentTimeMillis)
            segs ((v 'read-all-idx!) (filter #(str/starts-with? (get % "Path") "idx/") files))
            s (secs t1)]
        ((v 'scan-rclone-log!))
        (let [st @(v 'stats)
              m {:readers readers :files (count segs) :list_secs list-secs :secs s
                 :min_for_17417 (/ (* 17417 (/ s (max 1 (count segs)))) 60.0)
                 :http403 (:http403 st 0) :http429 (:http429 st 0) :http5xx (:http5xx st 0) :retries (:drive_retries st 0)
                 :low_level_retries (:retries st 0)
                 :same (= expected (sort-by #(get % "seq") segs))}]
          (out! "round" m) m))
      (finally (p/destroy-tree rcd) (deref rcd 10000 nil)))))

(defn measure! [benv]
  (let [cenv (with-crypt benv)
        dir (io/file tmp "seg-src" "idx")]
    (load-file (env "BENCH_PACK" "/app/pack-s3-2204.clj"))
    (write-local! dir)
    (let [t0 (System/currentTimeMillis)]
      (run-rclone cenv (* 20 60 1000) ["copy" (str (.getParentFile dir)) "gdbc:" "--transfers" "4"])
      (out! "written" {:files files-n :bytes (reduce + (map #(.length %) (.listFiles dir))) :secs (secs t0)}))
    (let [expected (mapv #(json/parse-string (slurp %)) (sort (.listFiles dir)))
          rounds (mapv #(round! cenv % expected) [1 4 8 4])]
      (every? :same rounds))))

(defn main! []
  (when-not (time-ok? (java.time.Instant/parse (env "BENCH_NOW" (str (java.time.Instant/now))))) (stop! "time_window"))
  (let [root (gd-list "gd:")]
    (when (some #(= bench (:Name %)) root) (stop! "exists"))
    (out! "production" (prod-check! root))
    (let [id (create-bench!)
          benv (bench-env id)
          ok (try (measure! benv)
                  (catch Exception e (out! "failed" (merge {:code "error"} (select-keys (ex-data e) [:code :op :exit :why]))) false))
          clean (cleanup! benv id)]
      (and ok clean))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [ok (try (main!) (catch Exception e
                          (out! "stopped" (merge {:code "error"} (select-keys (ex-data e) [:code :op :exit]))) false))]
    (out! "done" {:ok (boolean ok)})
    (shutdown-agents)
    (System/exit (if ok 0 1))))
