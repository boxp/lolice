#!/usr/bin/env bb
;; BOXP-785: runner 側の自動起票の入口（仕様: Obsidian Projects/lolice-incident-recovery/spec.md 7.1・7.3・7.4）。
;; codex-workspace Pod のサイドカーとして動き、Task Board runner の新規着手ガード（disk-guard の hard 段階）と
;; 同じ条件を測る。条件が続いたら incident.bb auto-open を呼ぶだけで、復旧操作・確認・記録を閉じることはしない。
;; 空きがガード以上でも、runner が空き容量のために通常の開始を待たせている（start-guard.json の waiting が空でない）なら
;; 同じ機能停止と見なす（BOXP-1439、仕様 13.2）。待つ票の無い警告（soft 段階だけ）では起票しない。LLM は起動しない。
;;
;;   bb incident_watch.bb loop                 # INTERVAL 秒ごとに once
;;   bb incident_watch.bb once [--free-bytes N|unknown] [--free-inode-percent P|unknown] [--synthetic]
;; 共通: --vault DIR --state-dir DIR --start-guard FILE（既定 INCIDENT_WATCH_ROOT/start-guard.json。訓練では渡したときだけ読む）
;; env: INCIDENT_WATCH_ROOT（測る場所）、INCIDENT_WATCH_MIN_FREE_BYTES（既定 8589934592 = runner の
;;      CODEX_TASK_BOARD_MIN_FREE_BYTES）、INCIDENT_WATCH_MIN_FREE_INODE_PERCENT（3）、INCIDENT_WATCH_SUSTAIN（5 回）、
;;      INCIDENT_WATCH_REFILE_SECONDS（600）、INCIDENT_WATCH_INTERVAL_SECONDS（60）、INCIDENT_CLI、
;;      INCIDENT_HANDOFF_ENABLED（true で測定のたびに incident.bb handoff を起動する。終わるのは待たず、
;;      前の巡回が動いている間は重ねない。BOXP-800、仕様 11 章）、INCIDENT_HANDOFF_TIMEOUT_MS（180000。超えたら止める）、
;;      INCIDENT_HANDOFF_YIELD_MS（20000。起票が要るとき、動いている巡回をここまで待ち、終わらなければ止めてから起票する）、
;;      ALERT_REVIEW_ENABLED（true で測定のたびに alert_review.bb tick を起動する。日次のアラート確認、BOXP-1161、仕様 12 章。
;;      終わるのは待たず、前の確認が動いている間は重ねない）、ALERT_REVIEW_CLI、ALERT_REVIEW_TIMEOUT_MS（300000。超えたら止める）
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
(def handoff-yield-ms (env-long "INCIDENT_HANDOFF_YIELD_MS" 20000))
(def review-timeout-ms (env-long "ALERT_REVIEW_TIMEOUT_MS" 300000))
(def start-guard-max-age 300) ; 秒。runner は開始判定のたび（約 60 秒ごと）に書く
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

(defn read-start-guard
  "runner が書いた開始抑止の状態（仕様 13.1）。{:state :blocked（待つ票あり）／:clear（なし）／:unknown :waiting :stage}。
  無い・読めない・5 分より古い・runner が判定できなかった回は :unknown（停止とも正常とも見なさない）。"
  [file at]
  (let [g (try (json/parse-string (slurp (str file)) true) (catch Exception _ nil))
        age (try (- (.getEpochSecond at) (.getEpochSecond (java.time.Instant/parse (:heartbeat g)))) (catch Exception _ nil))
        waiting (:waiting g)]
    (if (and (true? (:decided g)) age (<= -60 age start-guard-max-age) (sequential? waiting))
      {:state (if (seq waiting) :blocked :clear) :waiting (filter #(re-matches #"[A-Z]+-\d+" (str %)) waiting) :stage (:stage g)}
      {:state :unknown})))

(defn gib [n] (format "%.1f" (/ (double n) 1073741824.0)))

(defn file!
  "auto-open を呼ぶ。{:ok? :result :error}"
  [vault {:keys [free-bytes free-inode-percent start-guard] :as m} consecutive synthetic?]
  (let [cli (or (System/getenv "INCIDENT_CLI") (str (fs/path (fs/parent *file*) "incident.bb")))
        evidence (str (if (low? m) "ガード未満" "開始待ち") ": 空き " (if free-bytes (str (gib free-bytes) "GiB") "不明") "（新規着手ガード " (gib min-free-bytes) "GiB）、"
                      "空き inode " (if free-inode-percent (str free-inode-percent "%") "不明") "（ガード " min-free-inode "%）が "
                      consecutive " 回連続。"
                      (if (= :blocked (:state start-guard))
                        (str "runner が空き容量のため " (count (:waiting start-guard)) " 件の開始を待たせている（段階 " (:stage start-guard) "、"
                             (str/join "・" (take 10 (:waiting start-guard))) "）")
                        "runner は通常の新規依頼を開始しない"))
        args (concat ["bb" cli "auto-open" "--source" "runner" "--writer" "workspace" "--detector" "incident-watch"
                      "--key" dedupe-key "--service" "codex-task-board-runner" "--severity" "sev2"
                      "--title" "Task Board runner が新規依頼を開始しない（codex-workspace の空き容量不足）"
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
        guard (get-in m [:start-guard :state])
        ;; BOXP-1439（仕様 13.2）: 停止 = ガード未満か、開始を待つ票がある。0 に戻すのは、両方測れてガード以上で、待つ票も無いとき。
        stopped? (or (low? m) (= :blocked guard))
        clear? (and known? (not stopped?) (= :clear guard))
        consecutive (cond stopped? (inc (:consecutive state 0)) clear? 0 :else (:consecutive state 0))
        blocked? (>= consecutive sustain)
        since-file (when-let [t (:last_file_at state)] (- (.getEpochSecond at) (.getEpochSecond (java.time.Instant/parse t))))
        file? (and blocked? stopped?
                   (or (not (:blocked state)) (false? (:last_file_ok state)) (nil? since-file) (>= since-file refile-seconds)))
        unfiled? (and (not blocked?) (false? (:last_file_ok state)))]
    [(cond-> (assoc state :consecutive consecutive :blocked blocked? :measurement_ok known? :start_guard_ok (not= :unknown guard)
                    :free_bytes (:free-bytes m) :free_inode_percent (:free-inode-percent m) :heartbeat (str at))
       unfiled? (assoc :last_file_ok nil :last_unfiled_at (str at)))
     file?]))

(defonce handoff-run (atom nil)) ; 動いている巡回 {:proc :started（nanoTime）}。1 つだけ。

(defn handoff-log [& xs] (binding [*out* *err*] (apply println "incident-handoff:" xs)))

(defn handoff-reap!
  "動いている巡回の片付け。終わっていれば結果を見て空にし、時間切れなら止めて空にする。まだ動いていれば true。"
  []
  (when-let [{:keys [proc started]} @handoff-run]
    (cond (not (p/alive? proc))
          (do (reset! handoff-run nil)
              (let [r (try @proc (catch Exception e {:exit 1 :err (str (.getMessage e))}))]
                (when-not (zero? (:exit r)) (handoff-log (str/trim (str (:err r) " " (:out r))))))
              false)
          (>= (- (System/nanoTime) started) (* 1000000 handoff-timeout-ms))
          (do (p/destroy-tree proc) (reset! handoff-run nil) (handoff-log "時間切れ") false)
          :else true)))

(defn handoff-start!
  "BOXP-800（仕様 11 章）: 未完了の記録を Task Board の対応票に結び付ける巡回を起動する（終わるのを待たない）。
  INCIDENT_HANDOFF_ENABLED=true のときだけ。前の巡回がまだ動いていれば起動しない（重ねない）。
  測定と起票は巡回を待たない（仕様 11.2 の 8）。成否は CLI が handoff.json に書く。"
  [vault dir]
  (when (and (= "true" (some-> (System/getenv "INCIDENT_HANDOFF_ENABLED") str/trim))
             (not (handoff-reap!)))
    (let [cli (or (System/getenv "INCIDENT_CLI") (str (fs/path (fs/parent *file*) "incident.bb")))]
      (try (reset! handoff-run {:proc (p/process ["bb" cli "handoff" "--vault" vault "--state-dir" dir] {:out :string :err :string})
                                :started (System/nanoTime)})
           (catch Exception e (handoff-log (.getMessage e)))))))

(defn handoff-wait!
  "動いている巡回が終わるのを ms まで待つ。終わらなければ止める（why を記録に残す）。"
  [ms why]
  (when-let [{:keys [proc]} @handoff-run]
    (when (= ::timeout (deref proc ms ::timeout))
      (p/destroy-tree proc)
      (reset! handoff-run nil)
      (handoff-log why))
    (handoff-reap!)))

;; BOXP-1161（仕様 12 章）: 日次のアラート確認。予定の時刻かどうかは alert_review.bb tick が状態ファイルで決める。
;; ここでは起動するだけ（待たない・重ねない・時間切れで止める）。成否は tick が daily-review.json に書く。
(defonce review-run (atom nil)) ; 動いている確認 {:proc :started（nanoTime）}。1 つだけ。

(defn review-reap!
  "動いている確認の片付け。終わっていれば空にし、時間切れなら止めて空にする。まだ動いていれば true。"
  []
  (when-let [{:keys [proc started]} @review-run]
    (cond (not (p/alive? proc))
          (do (reset! review-run nil)
              (let [r (try @proc (catch Exception e {:exit 1 :err (str (.getMessage e))}))]
                (when-not (zero? (:exit r)) (binding [*out* *err*] (println "alert-review:" (str/trim (str (:err r) " " (:out r)))))))
              false)
          (>= (- (System/nanoTime) started) (* 1000000 review-timeout-ms))
          (do (p/destroy-tree proc) (reset! review-run nil) (binding [*out* *err*] (println "alert-review: 時間切れ")) false)
          :else true)))

(defn review-start! [vault dir]
  (when (and (= "true" (some-> (System/getenv "ALERT_REVIEW_ENABLED") str/trim))
             (not (review-reap!)))
    (let [cli (or (System/getenv "ALERT_REVIEW_CLI") (str (fs/path (fs/parent *file*) "alert_review.bb")))]
      (try (reset! review-run {:proc (p/process ["bb" cli "tick" "--vault" vault "--state-dir" dir] {:out :string :err :string})
                               :started (System/nanoTime)})
           (catch Exception e (binding [*out* *err*] (println "alert-review:" (.getMessage e))))))))

(defn review-wait!
  "動いている確認が終わるのを ms まで待つ。終わらなければ止める。"
  [ms]
  (when-let [{:keys [proc]} @review-run]
    (when (= ::timeout (deref proc ms ::timeout))
      (p/destroy-tree proc))
    (review-reap!)))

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
        guard-file (or (:start-guard opts) (when-not (:synthetic opts) (str (fs/path root "start-guard.json"))))
        m (assoc m :start-guard (if guard-file (read-start-guard guard-file at) {:state :clear}))
        [state file?] (step state m at)
        ;; 起票は巡回より先。巡回は起票と同じ vault のロックを握るので、少し待っても終わらなければ止めてから起票する
        ;; （巡回は 票 → 記録 の順に書くので、途中で止めても次の巡回がやり直せる。仕様 11.2 の 5・8）。
        _ (when file? (handoff-wait! handoff-yield-ms "起票を先にするため止めた"))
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
    (when-not (:synthetic opts) (handoff-start! vault (str dir)) (review-start! vault (str dir)))
    state))

(let [[cmd & args] *command-line-args* opts (parse-args args)]
  (case cmd
    "once" (let [s (once! opts)]
             ;; 1 回だけの実行は巡回が終わるまで待つ（loop は待たない）。
             (handoff-wait! handoff-timeout-ms "時間切れ")
             (review-wait! review-timeout-ms)
             (println (json/generate-string s)))
    "loop" (loop []
             (try (let [s (once! opts)]
                    (when (or (:blocked s) (pos? (:consecutive s 0)) (false? (:measurement_ok s)) (false? (:start_guard_ok s)))
                      (println (json/generate-string s))))
                  (catch Throwable e (binding [*out* *err*] (println "incident-watch:" (.getMessage e)))))
             (Thread/sleep (* 1000 interval-seconds))
             (recur))
    (do (binding [*out* *err*] (println "使い方: bb incident_watch.bb (loop|once) ...")) (System/exit 1))))
