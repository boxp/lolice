#!/usr/bin/env bb
;; BOXP-797: 9 時の起床前に寝室のエアコンとシーリングファン（Fan）を季節に合わせて 1 日 1 回動かす予約。
;; 現行仕様: Obsidian vault Projects/kohako-nature-remo/wakeup-spec.md
;;
;; 送信は既存の nature_remo.clj（許可リスト・家電ごとの待ち時間・送信ロック・POST 1 回・再送なし）を
;; 子プロセスで呼ぶだけ。ここでは「いつ・どの順で・1 日 1 回だけ」を決める。
;; run の標準出力は常に空（cron は deliver=local で配送しない＝通知音なし）。結果は last_run.edn に残す。
(ns nature-remo-wakeup
  (:require [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files FileAlreadyExistsException]
           [java.nio.file.attribute FileAttribute]
           [java.time LocalDate LocalTime OffsetDateTime ZonedDateTime ZoneId Instant Duration]
           [java.time.format DateTimeFormatter]))

(def config-path (or (System/getenv "NATURE_REMO_WAKEUP_CONFIG") "/etc/nature-remo/wakeup.edn"))
(def allowlist-path (or (System/getenv "NATURE_REMO_ALLOWLIST") "/etc/nature-remo/allowlist.edn"))
(def cli-path (or (System/getenv "NATURE_REMO_CLI") "/opt/data/scripts/nature_remo.clj"))
(def state-dir (io/file (or (System/getenv "NATURE_REMO_STATE_DIR") "/opt/data/nature-remo") "wakeup"))
(def zone (ZoneId/of "Asia/Tokyo"))
(def stop-file "停止中")
(def day-keys ["mon" "tue" "wed" "thu" "fri" "sat" "sun"])
(def day-names {"mon" "月" "tue" "火" "wed" "水" "thu" "木" "fri" "金" "sat" "土" "sun" "日"})
(def mode-names {"warm" "暖房" "cool" "冷房" "dry" "除湿" "blow" "送風" "auto" "自動"})
(def season-names {:heat "暖房" :cool "冷房"})

(defn die [code & lines]
  (binding [*out* *err*] (doseq [l lines] (println l)))
  (System/exit code))

(defn sfile [& xs] (apply io/file state-dir xs))
(defn read-edn [f] (edn/read-string (slurp f)))

;; ---- 設定の検査（仕様 2）----
(defn parse-hhmm [s]
  (when (and (string? s) (re-matches #"\d{2}:\d{2}" s))
    (try (LocalTime/parse s) (catch Exception _ nil))))

(defn config-errors [cfg allow]
  (let [cooldown (long (or (:cooldown-seconds allow) 60))
        fan (:fan cfg) ac (:aircon cfg) season (:season cfg)
        fan-signals (get-in allow [:appliances (:appliance fan) :signals])]
    (remove nil?
            [(when-not (map? cfg) "設定が map ではない")
             (when-not (boolean? (:enabled cfg)) ":enabled は true/false")
             (when-not (parse-hhmm (:wake-time cfg)) ":wake-time は HH:MM")
             (when-not (and (int? (:lead-minutes cfg)) (< 0 (:lead-minutes cfg) 180)) ":lead-minutes は 1〜179 の整数")
             (when-let [w (parse-hhmm (:wake-time cfg))]
               (when (and (int? (:lead-minutes cfg)) (< (+ (* 60 (.getHour w)) (.getMinute w)) (:lead-minutes cfg)))
                 "開始時刻が前の日になる（日付をまたぐ予約は扱わない）"))
             (when-not (and (sequential? (:days cfg)) (seq (:days cfg)) (every? (set day-keys) (:days cfg)))
               (str ":days は " (str/join "/" day-keys) " から"))
             (case (:by season)
               "month" (let [h (set (:heat season)) c (set (:cool season))]
                         (cond (not (every? #(and (int? %) (<= 1 % 12)) (concat h c))) ":season の月は 1〜12"
                               (seq (filter h c)) ":season の暖房と冷房の月が重なっている"))
               "room-temp" (when-not (and (number? (:heat-below season)) (number? (:cool-above season))
                                          (< (:heat-below season) (:cool-above season))
                                          (int? (:max-age-minutes season)) (pos? (:max-age-minutes season)))
                             ":season room-temp は :heat-below < :cool-above と :max-age-minutes")
               ":season :by は month か room-temp")
             (when-not (and (string? (:appliance ac)) (map? (:heat ac)) (map? (:cool ac))) ":aircon の :appliance / :heat / :cool がない")
             (when-not (and (string? (:appliance fan)) (every? #(string? (get fan %)) [:off :heat-on :cool-on]))
               ":fan の :appliance / :off / :heat-on / :cool-on がない")
             (when-not (and (int? (:fan-on-delay-seconds cfg)) (> (:fan-on-delay-seconds cfg) cooldown))
               (str ":fan-on-delay-seconds は許可リストの待ち時間 " cooldown " 秒より長くする"))
             (when (some #(:toggle (get fan-signals (get fan %))) [:off :heat-on :cool-on])
               "Fan にトグル信号は使わない（今の状態で結果が逆になる）")])))

(defn load-config []
  (let [cfg (try (read-edn config-path) (catch Exception e {::error (str "設定が読めない: " (.getName (class e)))}))
        allow (try (read-edn allowlist-path) (catch Exception _ {}))]
    (if (::error cfg)
      [cfg [(::error cfg)] allow]
      [cfg (vec (config-errors cfg allow)) allow])))

;; ---- 時刻 ----
(defn now-zoned [opts]
  (if-let [s (:now opts)]
    (.atZoneSameInstant (OffsetDateTime/parse s) zone)
    (ZonedDateTime/now zone)))
(defn start-time [cfg] (.minusMinutes (parse-hhmm (:wake-time cfg)) (:lead-minutes cfg)))
(defn day-key [^LocalDate d] (nth day-keys (dec (.getValue (.getDayOfWeek d)))))
(defn fmt-hm [^LocalTime t] (.format t (DateTimeFormatter/ofPattern "HH:mm")))

;; ---- 子プロセス（nature_remo.clj）----
(defn cli! [& args]
  (let [r (apply p/shell {:out :string :err :string :continue true} "bb" cli-path args)]
    {:exit (:exit r) :out (str/trim (str (:out r) (:err r)))}))

(defn room-temp! [cfg]
  ;; 「名前 (id=..):」の行のあとに「  室温 16.0℃ (2026-...Z 測定)」が続く（nature_remo.clj sensors）
  (let [{:keys [exit out]} (cli! "sensors")
        want (get-in cfg [:season :sensor-device])]
    (when (zero? exit)
      (loop [[l & more] (str/split-lines out) dev nil]
        (cond
          (nil? l) nil
          (re-find #"^\S.*\(id=" l) (recur more (str/trim (first (str/split l #" \(id="))))
          :else (if-let [[_ v at] (re-find #"室温 (-?[0-9.]+)℃ \((\S+) 測定\)" l)]
                  (if (or (nil? want) (= want dev))
                    {:val (Double/parseDouble v) :at at}
                    (recur more dev))
                  (recur more dev)))))))

(defn decide-season [cfg ^ZonedDateTime now]
  (let [s (:season cfg)]
    (case (:by s)
      "month" (let [m (.getMonthValue now)]
                (cond (some #{m} (:heat s)) {:season :heat}
                      (some #{m} (:cool s)) {:season :cool}
                      :else {:skip "季節対象外"}))
      "room-temp" (let [rt (room-temp! cfg)
                        age (when rt (try (.toMinutes (Duration/between (Instant/parse (:at rt)) (.toInstant now)))
                                          (catch Exception _ nil)))]
                    (cond (or (nil? rt) (nil? age) (> age (:max-age-minutes s)) (< age -10)) {:skip "室温不明" :room rt}
                          (< (:val rt) (:heat-below s)) {:season :heat :room rt}
                          (> (:val rt) (:cool-above s)) {:season :cool :room rt}
                          :else {:skip "季節対象外" :room rt})))))

;; ---- 手順（仕様 3 の 1〜4）----
(defn steps [cfg season]
  (let [ac (:aircon cfg) fan (:fan cfg) st (get ac season)]
    [{:step "エアコン" :desc (str "エアコン 電源" (:power st "on") " " (get mode-names (:mode st) (:mode st))
                                (when (:temp st) (str " " (:temp st) "℃")) (when (:vol st) (str " 風量" (:vol st)))
                                (when (:dir st) (str " 風向" (:dir st))))
      :args (concat ["aircon" "--appliance" (:appliance ac)]
                    (mapcat (fn [k] (when-let [v (get st k)] [(str "--" (name k)) (str v)])) [:power :mode :temp :vol :dir]))}
     {:step "Fan off" :desc "Fan off" :args ["send" "--appliance" (:appliance fan) "--signal" (:off fan)]}
     {:step "待つ" :wait (:fan-on-delay-seconds cfg) :desc (str (:fan-on-delay-seconds cfg) "秒")}
     {:step "Fan on" :desc (str "Fan " ({:heat "暖房用on" :cool "冷房用on"} season))
      :args ["send" "--appliance" (:appliance fan) "--signal" (get fan ({:heat :heat-on :cool :cool-on} season))]}]))

(defn run-steps! [cfg season execute?]
  (loop [[s & more] (steps cfg season) done []]
    (cond
      (nil? s) {:ok true :steps done}
      (:wait s) (do (when execute? (Thread/sleep (* 1000 (long (:wait s))))) (recur more done))
      :else (let [r (apply cli! (concat (:args s) (when execute? ["--execute"])))
                  rec {:step (:step s) :exit (:exit r) :out (:out r)}
                  done (conj done rec)]
              (if (zero? (:exit r))
                (recur more done)
                ;; 失敗（拒否・結果不明）したらそこで止める。残りは送らない・再送しない。
                (if execute? {:ok false :steps done} (recur more done)))))))

;; ---- 状態 ----
(defn write-last! [m]
  (.mkdirs state-dir)
  (spit (sfile "last_run.edn") (pr-str m)))

(defn paused? [^LocalDate d]
  (let [f (sfile "pause.edn")]
    (when (.exists f)
      (let [u (try (:until (read-edn f)) (catch Exception _ ::bad))]
        (or (nil? u) (= u ::bad)
            (not (.isBefore (LocalDate/parse u) d)))))))

(defn create-marker! [date]
  (let [f (sfile "runs" (str date ".edn"))]
    (.mkdirs (.getParentFile f))
    (try (Files/createFile (.toPath f) (make-array FileAttribute 0)) true
         (catch FileAlreadyExistsException _ false))))

;; ---- 命令 ----
(defn parse-opts [args]
  (loop [m {} [a & more :as xs] args]
    (cond
      (empty? xs) m
      (= a "--dry-run") (recur (assoc m :dry-run true) more)
      (and (str/starts-with? a "--") (seq more)) (recur (assoc m (keyword (subs a 2)) (first more)) (rest more))
      :else (die 2 (str "使い方: 不明な引数 " a)))))

(defn cmd-run [args]
  (let [opts (parse-opts args)
        now (now-zoned opts)
        date (str (.toLocalDate now))
        base {:date date :at (str (.toOffsetDateTime now))}
        finish (fn [code m] (write-last! (merge base m)) (System/exit code))
        [cfg errs] (load-config)]
    (when (seq errs) (finish 1 {:result "config-error" :reason (str/join " / " errs)}))
    (let [d (.toLocalDate now) t (.toLocalTime now)
          start (start-time cfg) wake (parse-hhmm (:wake-time cfg))
          skip (fn [reason & [extra]] (finish 0 (merge {:result "skip" :reason reason} extra)))]
      (when (.exists (sfile stop-file)) (skip "停止中"))
      (when (paused? d) (skip "休止中"))
      (when-not (some #{(day-key d)} (:days cfg)) (skip "対象外の曜日"))
      (when (or (.isBefore t start) (not (.isBefore t wake))) (skip "時間外"))
      (let [{:keys [season room] :as decision} (decide-season cfg now)
            extra (when room {:room room})]
        (when (:skip decision) (skip (:skip decision) extra))
        (let [execute? (and (:enabled cfg) (not (:dry-run opts)))]
          ;; 送る前に全手順を確認用で照合する（id・値の誤りで途中まで送って止まらないように）。
          (when execute?
            (let [pre (:steps (run-steps! cfg season false))]
              (when-not (every? #(zero? (:exit %)) pre)
                (finish 1 (merge {:result "config-error" :reason "許可リストの照合で拒否（何も送らない）" :season (name season) :steps pre} extra)))))
          (when (and execute? (not (create-marker! date))) (skip "今日は実行済み" extra))
          (let [{:keys [ok steps]} (run-steps! cfg season execute?)
                result (cond (not execute?) "dry-run" ok "done" :else "stopped")
                m (merge {:result result :season (name season) :steps steps} extra)]
            (when execute? (spit (sfile "runs" (str date ".edn")) (pr-str (merge base m))))
            (finish (if (every? #(zero? (:exit %)) steps) 0 1) m)))))))

(defn cmd-plan [args]
  (let [opts (parse-opts args)
        [cfg errs] (load-config)
        _ (when (seq errs) (die 1 (str "設定エラー: " (str/join " / " errs))))
        d (if (:date opts) (try (LocalDate/parse (:date opts)) (catch Exception _ (die 2 "使い方: --date YYYY-MM-DD")))
              (.toLocalDate (ZonedDateTime/now zone)))
        head (str d "(" (day-names (day-key d)) ") " (fmt-hm (start-time cfg)) "〜" (fmt-hm (parse-hhmm (:wake-time cfg))) " ")
        line (fn [season] (str (season-names season) ": " (str/join " → " (map :desc (steps cfg season)))))]
    (println (str "設定: " (if (:enabled cfg) "有効" "無効（:enabled false、確認用の表示だけで送らない）")))
    (cond
      (not (some #{(day-key d)} (:days cfg))) (println (str head "何もしない（対象外の曜日）"))
      (= "room-temp" (get-in cfg [:season :by]))
      (let [s (:season cfg)]
        (println (str head "当日の室温で決める（" (:heat-below s) "℃ 未満 / " (:cool-above s) "℃ 超、間は何もしない）"))
        (println (str "  " (line :heat))) (println (str "  " (line :cool))))
      :else (let [{:keys [season]} (decide-season cfg (.atStartOfDay d zone))]
              (println (str head (if season (line season) "何もしない（季節対象外）")))))
    (when (.exists (sfile stop-file)) (println "停止ファイルあり: 予約は動かない"))
    (when (paused? d) (println "休止中: この日は動かない"))))

(defn cmd-status [_]
  (let [[cfg errs] (load-config)]
    (if (seq errs)
      (println (str "設定エラー: " (str/join " / " errs)))
      (println (str "設定: " (if (:enabled cfg) "有効" "無効（:enabled false）")
                    " / 開始 " (fmt-hm (start-time cfg)) " 起床 " (:wake-time cfg)
                    " / 曜日 " (str/join "" (map day-names (:days cfg)))
                    " / 季節 " (get-in cfg [:season :by]))))
    (println (str "停止ファイル: " (if (.exists (sfile stop-file)) "あり（止まっている）" "なし")))
    (let [f (sfile "pause.edn")]
      (println (str "休止: " (if (.exists f) (if-let [u (:until (try (read-edn f) (catch Exception _ nil)))] (str u " まで") "resume まで") "なし"))))
    (let [f (sfile "last_run.edn")]
      (println (str "直近: " (if (.exists f)
                               (let [m (read-edn f)] (str (:date m) " " (:result m) (when (:reason m) (str " " (:reason m)))
                                                          (when (:season m) (str " " (:season m)))
                                                          (when (:steps m) (str " 手順の終了コード " (mapv :exit (:steps m))))))
                               "まだない"))))))

(defn cmd-pause [args]
  (let [{:keys [until]} (parse-opts args)]
    (when (and until (not (and (re-matches #"\d{4}-\d{2}-\d{2}" until) (try (LocalDate/parse until) (catch Exception _ nil)))))
      (die 2 "使い方: pause [--until YYYY-MM-DD]"))
    (.mkdirs state-dir)
    (spit (sfile "pause.edn") (pr-str {:until until}))
    (println (str "休止: " (or until "解除（resume）まで") (when until " まで") "。予約は送らない。"))))

(defn cmd-resume [_]
  (io/delete-file (sfile "pause.edn") true)
  (println (str "休止を解除。" (when (.exists (sfile stop-file)) "ただし停止ファイル「停止中」があるので、まだ動かない。"))))

;; register-job.sh 用: 「有効か 分 時 * * *」を 1 行で出す（設定エラーなら終了1）。
(defn cmd-schedule [_]
  (let [[cfg errs] (load-config)]
    (when (seq errs) (die 1 (str "設定エラー: " (str/join " / " errs))))
    (let [t (start-time cfg)]
      (println (str (if (:enabled cfg) "enabled" "disabled") " " (.getMinute t) " " (.getHour t) " * * *")))))

(def usage
  "使い方: nature_remo_wakeup.sh <run|plan|status|pause|resume> ...
  run [--dry-run] [--now ISO8601]   cron の入口（標準出力は空、結果は last_run.edn）
  plan [--date YYYY-MM-DD]          その日に何が起きるか（送信なし）
  status                            有効/無効・休止・直近の結果
  pause [--until YYYY-MM-DD]        休止（期限なしは resume まで）
  resume                            休止の解除")

(let [[cmd & args] *command-line-args*]
  (case (or cmd "run")
    "run" (cmd-run args)
    "plan" (cmd-plan args)
    "status" (cmd-status args)
    "pause" (cmd-pause args)
    "resume" (cmd-resume args)
    "schedule" (cmd-schedule args)
    (die 2 usage)))
