#!/usr/bin/env bb
;; BOXP-1161: 日次のアラート確認（仕様: Obsidian Projects/lolice-incident-recovery/spec.md 12 章、
;; モデル: tests/incident/lean/AlertReview.lean）。
;; 1 日 1 回、監視アラート（Prometheus の ALERTS）と障害記録を照らし合わせる。
;; するのは「読む」「incident.bb auto-open --source daily を呼ぶ」「状態ファイルと要約ノートを書く」だけ。
;; 復旧操作・本番の変更・権限の追加・ack/recover/confirm/close・アラートの抑制・Task Board の票の操作はしない。
;; LLM は起動しない。読めないことを「アラート無し」と扱わない（失敗として記録し、再試行する）。
;;
;;   bb alert_review.bb tick                 # サイドカーが 60 秒ごとに呼ぶ。予定の時刻を過ぎていれば確認する
;;   bb alert_review.bb run                  # 今すぐ 1 回確認する
;; 共通: --vault DIR --state-dir DIR [--synthetic] [--fixture FILE]
;;   --fixture: Prometheus の代わりに {"alerts": [...], "health": {...}} を読む（テストと訓練用。サイドカーは渡さない）。
;;              --synthetic なしで使うときは --vault と --state-dir の明示が要る。
;;   --synthetic: 記録は Incidents/Synthetic だけ、状態は daily-review-synthetic.json（本番の状態・通知・INC に触れない）。
;; env: ALERT_REVIEW_ENABLED（true のときだけ tick が動く）、ALERT_REVIEW_TIME（09:30）、ALERT_REVIEW_TZ（Asia/Tokyo）、
;;      ALERT_REVIEW_GRAFANA_URL（既定 $GRAFANA_URL、無ければ http://127.0.0.1:13000 = Pod 内の鍵付け替え中継）、
;;      ALERT_REVIEW_PROM_UID（既定は /api/datasources から探す）、INCIDENT_CLI、INCIDENT_NOW（テスト用）
(ns alert-review
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def incident-cli (or (some-> (System/getenv "INCIDENT_CLI") str/trim not-empty)
                      (str (fs/path (fs/parent *file*) "incident.bb"))))
;; 記録の読み方（frontmatter・時刻・解消済みの判定）は CLI と同じ関数を使う（CLI 側は直接実行のときだけ main が動く）。
(load-file incident-cli)

(def step-seconds 60)
(def gap-seconds 600)            ; これを超えて途切れたら別の回
(def ongoing-seconds 180)        ; 最後の点が今からこれ以内なら発生中
(def day-seconds 86400)
(def max-window-seconds (* 72 3600))
(def cover-slack-seconds 1800)   ; 記録の detected が回の終わりからこれ以内なら覆う
(def recur-slack-seconds 600)    ; 復旧操作からこれより後に始まった回は再発
(def persist-slack-seconds 600)
(def repeat-count 3)
(def watchdog-min-ratio 0.95)
(def file-timeout-ms 60000)
(def kind-rank {"repeating" 1 "persistent" 2 "monitoring_gap" 3 "recurred" 4 "new_incident" 5})
(def detector "alert-review")

(defn fail! [& xs] (throw (ex-info (str/join " " xs) {:review-failure true})))

(defn now-inst []
  (or (some-> (System/getenv "INCIDENT_NOW") java.time.Instant/parse)
      (.truncatedTo (java.time.Instant/now) java.time.temporal.ChronoUnit/SECONDS)))

(defn epoch [^java.time.Instant i] (.getEpochSecond i))
(defn iso [sec] (str (java.time.Instant/ofEpochSecond sec)))

;; ---- 12.1 いつ動くか ----

(defn next-run-after
  "今から 1 時間より後で最も近い time（HH:mm、tz）。"
  [^java.time.Instant now time-str tz]
  (let [[_ h m] (or (re-matches #"(\d{1,2}):(\d{2})" (str time-str)) (fail! "ALERT_REVIEW_TIME が読めない:" time-str))
        t (.plusSeconds now 3600)
        z (java.time.ZonedDateTime/ofInstant t (java.time.ZoneId/of tz))
        cand (-> z (.withHour (parse-long h)) (.withMinute (parse-long m)) (.withSecond 0) (.withNano 0))]
    (.toInstant (if (.isAfter (.toInstant cand) t) cand (.plusDays cand 1)))))

(defn quiet-hour?
  "Hermes の受信 script の静音時間（02:00〜09:00 JST）。この間の通知は捨てられるので確認しない。"
  [^java.time.Instant now]
  (let [h (.getHour (java.time.ZonedDateTime/ofInstant now (java.time.ZoneId/of "Asia/Tokyo")))]
    (and (>= h 2) (< h 9))))

(defn schedule-next [now]
  (str (next-run-after now (or (some-> (System/getenv "ALERT_REVIEW_TIME") str/trim not-empty) "09:30")
                       (or (some-> (System/getenv "ALERT_REVIEW_TZ") str/trim not-empty) "Asia/Tokyo"))))

;; ---- 12.3 判定表・12.4 基準（Lean モデルと同じ形。テストが表の全件を流す） ----

(defn decide-key
  "key 1 つの判定。{:file auto-open を呼ぶか :kind 項目の種類（無ければ nil）}"
  [{:keys [outage ongoing uncovered daily-filed recurred persistent repeating]}]
  {:file (boolean (and outage (or ongoing uncovered)))
   :kind (if outage
           (cond daily-filed "new_incident" recurred "recurred")
           (cond persistent "persistent" repeating "repeating"))})

(defn apply-baseline
  "基準（key → 段階）と今回の項目（key → 段階）から、通知する key と次の基準。
  通知するのは基準に無い key か、段階が上がった key だけ。次の基準は今回の項目そのもの。"
  [baseline items]
  {:baseline items
   :attention (vec (for [[k level] items :let [b (get baseline k)] :when (or (nil? b) (> level b))] k))})

;; ---- 12.2 何を読むか ----

(defn grafana-url []
  (str/replace (or (some-> (System/getenv "ALERT_REVIEW_GRAFANA_URL") str/trim not-empty)
                   (some-> (System/getenv "GRAFANA_URL") str/trim not-empty)
                   "http://127.0.0.1:13000")
               #"/+$" ""))

(defn http-json [url params]
  (let [r (try (http/get url {:query-params params :timeout 60000 :throw false})
               (catch Exception e (fail! "読めない:" url (str (.getMessage e)))))]
    (when-not (= 200 (:status r)) (fail! "読めない:" url "status" (:status r)))
    (try (json/parse-string (:body r)) (catch Exception _ (fail! "JSON として読めない:" url)))))

(defn prom-base []
  (let [uid (or (some-> (System/getenv "ALERT_REVIEW_PROM_UID") str/trim not-empty)
                (let [ds (http-json (str (grafana-url) "/api/datasources") {})
                      proms (filter #(= "prometheus" (get % "type")) (when (sequential? ds) ds))]
                  (get (or (first (filter #(= "prometheus" (get % "name")) proms)) (first proms)) "uid")))]
    (when-not (and uid (re-matches #"[A-Za-z0-9_-]{1,64}" uid)) (fail! "Prometheus のデータソースが見つからない"))
    (str (grafana-url) "/api/datasources/proxy/uid/" uid "/api/v1")))

(defn prom-data [base path params want-type]
  (let [r (http-json (str base path) params)]
    (when-not (and (= "success" (get r "status")) (= want-type (get-in r ["data" "resultType"]))
                   (sequential? (get-in r ["data" "result"])))
      (fail! "Prometheus の応答が欠けている:" path))
    (get-in r ["data" "result"])))

(defn scalar-of
  "instant query の結果 1 つ。系列が無ければ nil（= 欠測）。"
  [result]
  (some-> result first (get "value") second str parse-double))

(defn fetch-live [start end]
  (let [base (prom-base) w (str (- end start) "s") q (fn [expr] (scalar-of (prom-data base "/query" {"query" expr "time" (str end)} "vector")))]
    {"alerts" (prom-data base "/query_range" {"query" "ALERTS{alertstate=\"firing\"}" "start" (str start) "end" (str end)
                                               "step" (str step-seconds)} "matrix")
     "health" {"rule_evaluation_failures" (q (str "sum(increase(prometheus_rule_evaluation_failures_total[" w "]))"))
               "notification_failures" (q (str "sum(increase(alertmanager_notifications_failed_total[" w "]))"))
               "alertmanagers" (q "min(prometheus_notifications_alertmanagers_discovered)")}}))

(defn fetch-fixture [file]
  (let [d (try (json/parse-string (slurp file)) (catch Exception e (fail! "fixture が読めない:" (str (.getMessage e)))))]
    (when-not (map? d) (fail! "fixture の形が違う"))
    d))

(defn points
  "系列 1 つの発生している時刻（範囲の中だけ）。形が違えば失敗。"
  [s start end]
  (let [vs (get s "values")]
    (when-not (and (map? (get s "metric")) (sequential? vs)) (fail! "ALERTS の系列の形が違う"))
    (for [[t _] vs :let [t (long (or (when (number? t) t) (fail! "ALERTS の時刻が読めない")))] :when (<= start t end)] t)))

(defn excluded? [m synthetic?]
  (let [n (str (get m "alertname"))]
    (or (not (#{"warning" "critical"} (get m "severity")))
        (#{"Watchdog" "InfoInhibitor"} n)
        (str/starts-with? n "LoliceAlertReview")
        (and (not synthetic?) (= "true" (get m "incident_synthetic"))))))

(defn key-of
  "まとめる単位。機能停止（auto_incident）は incident_key、それ以外は alert/<alertname>/<namespace>。"
  [m]
  (let [n (str (get m "alertname")) ns* (let [x (str (get m "namespace"))] (if (str/blank? x) "-" x))]
    (when-not (re-matches #"[A-Za-z0-9_:]{1,80}" n) (fail! "alertname の形が違う"))
    (if (= "true" (get m "auto_incident"))
      (let [k (str (get m "incident_key")) service (str (get m "incident_service"))]
        (when-not (re-matches #"[A-Za-z0-9_.:/-]{1,80}" k) (fail! "label incident_key の形が違う:" n))
        (when-not (re-matches #"[A-Za-z0-9_.-]{1,60}" service) (fail! "label incident_service の形が違う:" n))
        {:key k :outage true :subject k :namespace ns* :service service :alertname n})
      {:key (str "alert/" n "/" ns*) :outage false :subject n :namespace ns* :alertname n})))

(defn group-alerts
  "系列を key ごとにまとめる。{key {:outage :subject :namespace :service :alertname :severity :ts（昇順）}}"
  [alerts start end synthetic?]
  (when-not (sequential? alerts) (fail! "ALERTS の応答が欠けている"))
  (reduce (fn [acc s]
            (let [m (get s "metric") ts (points s start end)]
              (if (or (excluded? m synthetic?) (empty? ts))
                acc
                (let [{:keys [key] :as info} (key-of m) sev (get m "severity")]
                  (update acc key (fn [g] (-> (merge info g)
                                              (update :severity #(if (or (= % "critical") (= sev "critical")) "critical" "warning"))
                                              (update :ts (fnil into (sorted-set)) ts))))))))
          {} alerts))

(defn episodes
  "発生している時刻（昇順）を回に分ける。10 分を超えて途切れたら別の回。"
  [ts]
  (reduce (fn [eps t]
            (let [{:keys [end]} (peek eps)]
              (if (and end (<= (- t end) gap-seconds))
                (conj (pop eps) (assoc (peek eps) :end t))
                (conj eps {:start t :end t}))))
          [] ts))

;; ---- 記録（vault） ----

(defn records
  "同じ key の incident/v1 の記録（重複として閉じたものは除く）。detected の早い順。読めない置き場は失敗。"
  [vault syn? key]
  (let [{:keys [tickets synthetic]} (paths vault)
        dir (if syn? synthetic tickets) prefix (if syn? "SYN" "INC")]
    (when (and (not syn?) (not (fs/directory? (fs/path vault "Incidents")))) (fail! "vault の Incidents が読めない:" (str vault)))
    (->> (if (fs/directory? dir) (fs/list-dir dir) [])
         (keep (fn [f]
                 (when-let [[_ n] (re-matches (re-pattern (str prefix "-(\\d+)\\.md")) (fs/file-name f))]
                   (let [m (fm-of-file f)]
                     (when (and m (= "incident/v1" (m "schema")) (= key (m "dedupe_key")) (str/blank? (m "duplicate_of")))
                       {:id (str prefix "-" n) :n (parse-long n) :fm m
                        :detected (some-> (parse-time (m "detected")) epoch)
                        :open (not (resolved? m))
                        :impact-resolved (some-> (parse-time (m "impact_resolved")) epoch)
                        :recovery-at (some-> (parse-time (m "recovery_at")) epoch)})))))
         (sort-by (juxt #(or (:detected %) Long/MAX_VALUE) :n))
         vec)))

(defn covered?
  "記録が回を覆う = detected ≤ 回の終わり + 30 分、かつ（未解消、または impact_resolved ≥ 回の始まり）。"
  [recs {:keys [start end]}]
  (boolean (some (fn [{:keys [detected open impact-resolved]}]
                   (and detected (<= detected (+ end cover-slack-seconds))
                        (or open (and impact-resolved (>= impact-resolved start)))))
                 recs)))

(defn auto-open!
  "incident.bb auto-open --source daily。起票・合流・既知は CLI が決める（7.2）。失敗は確認の失敗。"
  [vault syn? {:keys [key service alertname]} eps detected-at ongoing?]
  (let [evidence (str "日次のアラート確認: " alertname " が範囲内に " (count eps) " 回（最初 " (iso (:start (first eps)))
                      "、最後 " (iso (:start (peek eps))) "〜" (if ongoing? "発生中" (iso (:end (peek eps)))) "）")
        args (concat ["bb" incident-cli "auto-open" "--source" "daily" "--writer" "workspace" "--detector" detector
                      "--key" key "--service" service "--severity" "sev2"
                      "--title" (str alertname "（日次のアラート確認で検知）")
                      "--evidence" evidence "--detected-at" (iso detected-at) "--vault" (str vault)]
                     (when syn? ["--synthetic"]))
        r (try (let [proc (p/process args {:out :string :err :string})
                     v (deref proc file-timeout-ms ::timeout)]
                 (if (= v ::timeout) (do (p/destroy-tree proc) {:exit 1 :out "" :err "時間切れ"}) v))
               (catch Exception e {:exit 1 :out "" :err (str (.getMessage e))}))
        out (str/trim (str (:out r)))]
    (when-not (and (zero? (:exit r)) (re-matches #"(created|merged|known) (INC|SYN)-\d+" out))
      (fail! "auto-open が失敗:" key (let [e (str/trim (str (:err r) " " out))] (subs e 0 (min 200 (count e))))))
    out))

;; ---- 確認 1 回 ----

(defn item [g kind extra]
  (merge {:key (:key g) :kind kind :severity (:severity g "warning")
          :level (+ (* 10 (kind-rank kind)) (if (= "critical" (:severity g)) 1 0))
          :subject (:subject g) :namespace (:namespace g "-") :incident ""}
         extra))

(defn review-key
  "key 1 つ（12.3）。機能停止の key は必要なら auto-open を呼んでから、記録の状態で項目を決める。"
  [vault syn? start end g]
  (let [eps (episodes (:ts g))
        last-ep (peek eps)
        ongoing (>= (:end last-ep) (- end ongoing-seconds))
        facts {:episodes (count eps) :ongoing ongoing :first (iso (:start (first eps))) :last (iso (:end last-ep))}]
    (if (:outage g)
      (let [recs (records vault syn? (:key g))
            uncovered (vec (remove #(covered? recs %) eps))
            {:keys [file]} (decide-key {:outage true :ongoing ongoing :uncovered (boolean (seq uncovered))})
            result (when file (auto-open! vault syn? g eps (:start (or (first uncovered) last-ep)) ongoing))
            open (first (filter :open (records vault syn? (:key g))))
            daily-filed (boolean (and open (= detector ((:fm open) "detector")) (= "true" ((:fm open) "auto"))
                                      (:detected open) (>= (:detected open) start)))
            recurred (boolean (and open (:recovery-at open)
                                   (some #(> (:start %) (+ (:recovery-at open) recur-slack-seconds)) eps)))
            {:keys [kind]} (decide-key {:outage true :daily-filed daily-filed :recurred recurred})]
        (when kind (item g kind (assoc facts :incident (:id open) :filed (or result "")))))
      (let [persistent (and ongoing (>= (- (:end last-ep) (:start last-ep)) (- day-seconds persist-slack-seconds)))
            {:keys [kind]} (decide-key {:outage false :ongoing ongoing :persistent persistent
                                        :repeating (>= (count eps) repeat-count)})]
        (when kind (item g kind facts))))))

(defn monitoring-items
  "監視の欠測（12.2）。式の結果が空（nil）のときも欠測。"
  [alerts health start end]
  (when-not (map? health) (fail! "監視の健全性の応答が欠けている"))
  (let [expected (inc (quot (- end start) step-seconds))
        dog (count (into #{} (mapcat #(points % start end)) (filter #(= "Watchdog" (get-in % ["metric" "alertname"])) alerts)))
        num (fn [k] (let [v (get health k)] (when (number? v) (double v))))
        gap (fn [name] (item {:key (str "monitoring/" name) :subject name :namespace "-" :severity "warning"} "monitoring_gap" {}))]
    (cond-> []
      (< dog (* watchdog-min-ratio expected)) (conj (assoc (gap "watchdog") :points dog :expected expected))
      (not (some-> (num "rule_evaluation_failures") zero?)) (conj (gap "rule-evaluation"))
      (not (some-> (num "notification_failures") zero?)) (conj (gap "notification"))
      (not (some-> (num "alertmanagers") (>= 1.0))) (conj (gap "alertmanager")))))

(defn review!
  "確認 1 回の中身。{:items [...] :window_start}。読めない・欠けている・起票できないときは例外（= 失敗）。"
  [vault syn? fixture state now]
  (let [end (epoch now)
        last-ok (some-> (get state "run_at") parse-time epoch)
        start (max (- end max-window-seconds) (min (- end day-seconds) (or last-ok end)))
        data (if fixture (fetch-fixture fixture) (fetch-live start end))
        alerts (get data "alerts")
        groups (group-alerts alerts start end syn?)
        items (vec (concat (keep #(review-key vault syn? start end %) (map val (sort-by key groups)))
                           (monitoring-items alerts (get data "health") start end)))]
    {:items items :window_start (iso start)}))

(defn kind-ja [k]
  ({"new_incident" "未起票の機能停止を起票した" "recurred" "復旧操作の後にまた発生した" "persistent" "24 時間以上続いている"
    "repeating" "繰り返し発生している" "monitoring_gap" "監視の欠測"} k k))

(defn write-note!
  "通知した日だけ、要約を vault に書く（JST の日付。同じ日の 2 回目は追記）。"
  [vault now attention items]
  (let [z (java.time.ZonedDateTime/ofInstant now (java.time.ZoneId/of "Asia/Tokyo"))
        day (.format z (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd"))
        dir (fs/path vault "Incidents/Reviews")
        f (fs/path dir (str "alert-review-" day ".md"))
        line (fn [i] (str "- " (kind-ja (:kind i)) ": `" (:subject i) "`"
                          (when-not (= "-" (:namespace i)) (str "（namespace `" (:namespace i) "`）"))
                          " severity " (:severity i)
                          (when (:episodes i) (str "、範囲内 " (:episodes i) " 回、" (:first i) "〜" (if (:ongoing i) "発生中" (:last i))))
                          (when-not (str/blank? (:incident i)) (str "、記録 [[Incidents/" (if (str/starts-with? (:incident i) "SYN") "Synthetic" "Tickets") "/" (:incident i) "]]"))))
        section (str "## " (.format z (java.time.format.DateTimeFormatter/ofPattern "HH:mm")) " JST の確認\n\n"
                     "### 通知した項目（新規・悪化）\n\n" (str/join "\n" (map line attention)) "\n\n"
                     "### 今回の全項目\n\n" (str/join "\n" (map line items)) "\n")]
    (fs/create-dirs dir)
    (if (fs/exists? f)
      (spit (str f) (str "\n" section) :append true)
      (spit (str f) (str "---\ntype: alert-review\ndate: " day "\nticket: BOXP-1161\n---\n\n# 日次のアラート確認 " day "\n\n"
                         "決まり: [[Projects/lolice-incident-recovery/spec]] 12 章。これは確認の記録で、承認や操作の指示ではない。\n\n" section)))))

(defn state-file [dir syn?] (fs/path dir (if syn? "daily-review-synthetic.json" "daily-review.json")))

(defn read-state [file]
  (let [s (try (json/parse-string (slurp (str file))) (catch Exception _ nil))] (if (map? s) s {})))

(defn write-state! [file state]
  (let [tmp (fs/path (fs/parent file) (str "." (fs/file-name file) ".tmp"))]
    (fs/create-dirs (fs/parent file))
    (spit (str tmp) (json/generate-string state))
    (fs/move tmp file {:replace-existing true :atomic-move true})))

(defn run!
  "確認を 1 回行い、状態を書く。成功なら true。失敗した回は基準・前回の通知内容・最後に成功した時刻を変えない。"
  [{:keys [vault dir syn? fixture]}]
  (let [file (state-file dir syn?) state (read-state file) now (now-inst)]
    (try
      (let [{:keys [items window_start]} (review! vault syn? fixture state now)
            {:keys [baseline attention]} (apply-baseline (let [b (get state "baseline")] (if (map? b) b {}))
                                                         (into {} (map (juxt :key :level)) items))
            attention (vec (filter (comp (set attention) :key) items))]
        (when (and (seq attention) (not syn?)) (write-note! vault now attention items))
        (write-state! file {"next_run_at" (schedule-next now) "ok" true "attempts" 0 "error" "" "last_attempt_at" (str now)
                            "run_at" (str now) "window_start" window_start
                            "items" items "baseline" baseline "attention" attention})
        true)
      (catch Exception e
        (when-not (:review-failure (ex-data e)) (binding [*out* *err*] (println "alert-review:" (str e))))
        (let [attempts (inc (let [a (get state "attempts")] (if (integer? a) a 0)))
              msg (let [m (one-line (or (.getMessage e) (str e)))] (subs m 0 (min 300 (count m))))]
          (binding [*out* *err*] (println "alert-review: 失敗" attempts "回目:" msg))
          (write-state! file (assoc state "ok" false "attempts" attempts "error" msg "last_attempt_at" (str now)
                                    "next_run_at" (str (.plusSeconds now (if (<= attempts 3) 600 3600)))))
          false)))))

(defn tick!
  "予定の時刻で決める（12.1）。状態ファイルが無ければ次の予定を書くだけ。成功 true・失敗 false・何もしなければ nil。
  ファイルはあるのに読めない・予定が読めないときは初回と見なさず、すぐ確認する（当日の確認を黙って飛ばさない）。"
  [{:keys [dir syn?] :as ctx}]
  (when (= "true" (some-> (System/getenv "ALERT_REVIEW_ENABLED") str/trim))
    (let [file (state-file dir syn?) state (read-state file) now (now-inst)
          due (some-> (get state "next_run_at") parse-time)]
      (cond (and (nil? due) (not (fs/exists? file))) (do (write-state! file {"next_run_at" (schedule-next now)}) nil)
            (and due (.isBefore now due)) nil
            (quiet-hour? now) nil
            :else (run! ctx)))))

(defn -main [& cli-args]
  (let [[cmd & args] cli-args
        [_ opts] (parse-args args)
        syn? (boolean (:synthetic opts))
        fixture (:fixture opts)
        _ (when (and fixture (not syn?) (not (and (:vault opts) (:state-dir opts))))
            (die "--fixture を --synthetic なしで使うときは --vault と --state-dir の明示が要る（テスト用）"))
        vault (or (:vault opts) (System/getenv "CODEX_TASK_BOARD_VAULT")
                  (str (fs/path (System/getProperty "user.home") "Documents/obsidian-headless/BOXP")))
        dir (or (:state-dir opts)
                (str (fs/path (or (System/getenv "INCIDENT_WATCH_ROOT") "/home/boxp/.codex-task-board") "incident-watch")))
        ctx {:vault vault :dir dir :syn? syn? :fixture fixture}]
    (case cmd
      "run" (when-not (run! ctx) (System/exit 1))
      "tick" (when (false? (tick! ctx)) (System/exit 1))
      (die "使い方: bb alert_review.bb (tick|run) [--vault DIR] [--state-dir DIR] [--synthetic] [--fixture FILE]"))))

;; 直接実行されたときだけ動く（テストは load-file で関数を読む）。
(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
