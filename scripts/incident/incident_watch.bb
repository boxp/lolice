#!/usr/bin/env bb
;; BOXP-785: runner 側の自動起票の入口（仕様: Obsidian Projects/lolice-incident-recovery/spec.md 7.1・7.3・7.4）。
;; codex-workspace Pod のサイドカーとして動き、Task Board runner の新規着手ガード（disk-guard の hard 段階）と
;; 同じ条件を測る。条件が続いたら incident.bb auto-open を呼ぶだけで、復旧操作・確認・記録を閉じることはしない。
;; 警告（soft 段階など）では起票しない。LLM は起動しない。
;;
;;   bb incident_watch.bb loop                 # INTERVAL 秒ごとに once
;;   bb incident_watch.bb once [--free-bytes N|unknown] [--free-inode-percent P|unknown] [--synthetic]
;; 共通: --vault DIR --state-dir DIR
;; env: INCIDENT_WATCH_ROOT（測る場所）、INCIDENT_WATCH_MIN_FREE_BYTES（既定 8589934592 = runner の
;;      CODEX_TASK_BOARD_MIN_FREE_BYTES）、INCIDENT_WATCH_MIN_FREE_INODE_PERCENT（3）、INCIDENT_WATCH_SUSTAIN（5 回）、
;;      INCIDENT_WATCH_REFILE_SECONDS（600）、INCIDENT_WATCH_INTERVAL_SECONDS（60）、INCIDENT_CLI、
;;      INCIDENT_HANDOFF_ENABLED（true で測定のたびに incident.bb handoff を呼ぶ。BOXP-800、仕様 11 章）
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(defn env-long [k default]
  (or (some-> (System/getenv k) str/trim parse-long) default))

(def min-free-bytes (env-long "INCIDENT_WATCH_MIN_FREE_BYTES" 8589934592))
(def min-free-inode (env-long "INCIDENT_WATCH_MIN_FREE_INODE_PERCENT" 3))
(def sustain (env-long "INCIDENT_WATCH_SUSTAIN" 5))
(def refile-seconds (env-long "INCIDENT_WATCH_REFILE_SECONDS" 600))
(def interval-seconds (env-long "INCIDENT_WATCH_INTERVAL_SECONDS" 60))
(def file-timeout-ms (env-long "INCIDENT_WATCH_FILE_TIMEOUT_MS" 60000))
(def handoff-timeout-ms (env-long "INCIDENT_HANDOFF_TIMEOUT_MS" 180000))
(def dedupe-key "codex-task-board-runner/new-work-blocked")

(defn now [] (or (some-> (System/getenv "INCIDENT_NOW") java.time.Instant/parse)
                 (.truncatedTo (java.time.Instant/now) java.time.temporal.ChronoUnit/SECONDS)))

(defn parse-args [args]
  (loop [[a & more :as xs] args opts {}]
    (cond (empty? xs) opts
          (= a "--synthetic") (recur more (assoc opts :synthetic true))
          (and (str/starts-with? a "--") (seq more)) (recur (rest more) (assoc opts (keyword (subs a 2)) (first more)))
          :else (recur more opts))))

(defn measure
  "runner の disk-guard-measure と同じ測り方: 空きバイトは usable space、空き inode は df -Pi。測れなければ nil。"
  [root]
  (let [bytes (try (let [f (java.io.File. (str root))] (when (pos? (.getTotalSpace f)) (.getUsableSpace f)))
                   (catch Exception _ nil))
        df (try (p/shell {:out :string :err :string :continue true} "df" "-Pi" (str root)) (catch Exception _ nil))
        fields (when (and df (zero? (:exit df))) (str/split (str/trim (last (str/split-lines (:out df)))) #"\s+"))
        inode (try (when (>= (count fields) 6)
                     (- 100 (parse-long (str/replace (nth fields (- (count fields) 2)) "%" ""))))
                   (catch Exception _ nil))]
    {:free-bytes bytes :free-inode-percent inode}))

(defn override [v] (when-not (or (nil? v) (= v "unknown")) (parse-long v)))

(defn low?
  "runner の disk-low? と同じ: どちらかがガード未満。"
  [{:keys [free-bytes free-inode-percent]}]
  (boolean (or (and (some? free-bytes) (< free-bytes min-free-bytes))
               (and (some? free-inode-percent) (< free-inode-percent min-free-inode)))))

(defn gib [n] (format "%.1f" (/ (double n) 1073741824.0)))

(defn file!
  "auto-open を呼ぶ。{:ok? :result :error}"
  [vault {:keys [free-bytes free-inode-percent]} consecutive synthetic?]
  (let [cli (or (System/getenv "INCIDENT_CLI") (str (fs/path (fs/parent *file*) "incident.bb")))
        evidence (str "空き " (if free-bytes (str (gib free-bytes) "GiB") "不明") "（新規着手ガード " (gib min-free-bytes) "GiB）、"
                      "空き inode " (if free-inode-percent (str free-inode-percent "%") "不明") "（ガード " min-free-inode "%）が "
                      consecutive " 回連続。runner は通常の新規依頼を開始しない")
        args (concat ["bb" cli "auto-open" "--source" "runner" "--writer" "workspace" "--detector" "incident-watch"
                      "--key" dedupe-key "--service" "codex-task-board-runner" "--severity" "sev2"
                      "--title" "Task Board runner が新規依頼を開始しない（codex-workspace の空き容量がガード未満）"
                      "--evidence" evidence "--vault" vault]
                     (when synthetic? ["--synthetic"]))
        r (try (let [proc (p/process args {:out :string :err :string})
                     v (deref proc file-timeout-ms ::timeout)]
                 (if (= v ::timeout) (do (p/destroy-tree proc) {:exit 1 :out "" :err "時間切れ"}) v))
               (catch Exception e {:exit 1 :out "" :err (str (.getMessage e))}))
        out (str/trim (str (:out r)))]
    (if (and (zero? (:exit r)) (re-matches #"(created|merged|known) (INC|SYN)-\d+" out))
      {:ok? true :result out}
      {:ok? false :error (let [e (str/trim (str (:err r) " " out))] (subs e 0 (min 300 (count e))))})))

(defn step
  "状態 1 つ分（仕様 7.4）。判定できないときは連続回数を変えず measurement_ok を false にする。
  起票に失敗したまま空きが戻ったら（仕様 7.3）last_file_ok を空にし、その時刻を last_unfiled_at に書く。"
  [state m at]
  (let [;; 判定できる = ガード未満が 1 つでも測れた（止まっている）か、両方測れた（止まっていない）。
        ;; 片方しか測れずその値がガード以上のときは、測れない方が不足しているかもしれないので判定しない。
        known? (or (low? m) (and (some? (:free-bytes m)) (some? (:free-inode-percent m))))
        consecutive (cond (not known?) (:consecutive state 0) (low? m) (inc (:consecutive state 0)) :else 0)
        blocked? (>= consecutive sustain)
        since-file (when-let [t (:last_file_at state)] (- (.getEpochSecond at) (.getEpochSecond (java.time.Instant/parse t))))
        file? (and blocked? known?
                   (or (not (:blocked state)) (false? (:last_file_ok state)) (nil? since-file) (>= since-file refile-seconds)))
        unfiled? (and (not blocked?) (false? (:last_file_ok state)))]
    [(cond-> (assoc state :consecutive consecutive :blocked blocked? :measurement_ok known?
                    :free_bytes (:free-bytes m) :free_inode_percent (:free-inode-percent m) :heartbeat (str at))
       unfiled? (assoc :last_file_ok nil :last_unfiled_at (str at)))
     file?]))

(defn handoff!
  "BOXP-800（仕様 11 章）: 未完了の記録を Task Board の対応票に結び付ける巡回を 1 回呼ぶ。
  INCIDENT_HANDOFF_ENABLED=true のときだけ。失敗しても起票（上の測定）は止めない。成否は CLI が handoff.json に書く。"
  [vault dir]
  (when (= "true" (some-> (System/getenv "INCIDENT_HANDOFF_ENABLED") str/trim))
    (let [cli (or (System/getenv "INCIDENT_CLI") (str (fs/path (fs/parent *file*) "incident.bb")))]
      (try (let [proc (p/process ["bb" cli "handoff" "--vault" vault "--state-dir" dir] {:out :string :err :string})
                 r (deref proc handoff-timeout-ms ::timeout)]
             (cond (= r ::timeout) (do (p/destroy-tree proc) (binding [*out* *err*] (println "incident-handoff: 時間切れ")))
                   (not (zero? (:exit r))) (binding [*out* *err*]
                                             (println "incident-handoff:" (str/trim (str (:err r) " " (:out r)))))))
           (catch Exception e (binding [*out* *err*] (println "incident-handoff:" (.getMessage e))))))))

(defn once! [opts]
  (let [vault (or (:vault opts) (System/getenv "CODEX_TASK_BOARD_VAULT")
                  (str (fs/path (System/getProperty "user.home") "Documents/obsidian-headless/BOXP")))
        root (or (System/getenv "INCIDENT_WATCH_ROOT") "/home/boxp/.codex-task-board")
        dir (or (:state-dir opts) (str (fs/path root "incident-watch")))
        file (fs/path dir (if (:synthetic opts) "status-synthetic.json" "status.json"))
        state (or (try (json/parse-string (slurp (str file)) true) (catch Exception _ nil)) {})
        m (if (or (contains? opts :free-bytes) (contains? opts :free-inode-percent))
            {:free-bytes (override (:free-bytes opts)) :free-inode-percent (override (:free-inode-percent opts))}
            (measure root))
        at (now)
        [state file?] (step state m at)
        state (if file?
                (let [{:keys [ok? result error]} (file! vault m (:consecutive state) (:synthetic opts))]
                  (cond-> (assoc state :last_file_at (str at) :last_file_ok ok?)
                    ok? (assoc :last_result result :last_error "")
                    (not ok?) (assoc :last_error error)))
                state)
        tmp (fs/path dir (str "." (fs/file-name file) ".tmp"))]
    (fs/create-dirs dir)
    (spit (str tmp) (json/generate-string state))
    (fs/move tmp file {:replace-existing true :atomic-move true})
    (when-not (:synthetic opts) (handoff! vault (str dir)))
    state))

(let [[cmd & args] *command-line-args* opts (parse-args args)]
  (case cmd
    "once" (println (json/generate-string (once! opts)))
    "loop" (loop []
             (try (let [s (once! opts)]
                    (when (or (:blocked s) (pos? (:consecutive s 0)) (false? (:measurement_ok s)))
                      (println (json/generate-string s))))
                  (catch Throwable e (binding [*out* *err*] (println "incident-watch:" (.getMessage e)))))
             (Thread/sleep (* 1000 interval-seconds))
             (recur))
    (do (binding [*out* *err*] (println "使い方: bb incident_watch.bb (loop|once) ...")) (System/exit 1))))
