#!/usr/bin/env bb
;; BOXP-1161: 日次のアラート確認（alert_review.bb）。
;; 期待値は仕様 Obsidian Projects/lolice-incident-recovery/spec.md 12 章の表と例、
;; および Lean モデル（tests/incident/lean/AlertReview.lean）が出した表から書いたもの（実装から写していない）。
;; 一時 vault と fixture だけを使い、本物の vault・Prometheus・クラスタには触れない。
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[clojure.string :as str]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json])

(def root (-> *file* fs/parent fs/parent fs/parent))
(def cli (str (fs/path root "scripts/incident/incident.bb")))
(def review (str (fs/path root "scripts/incident/alert_review.bb")))
(def watch (str (fs/path root "scripts/incident/incident_watch.bb")))

(def board-text
  "---\n\nkanban-plugin: board\n\n---\n\n## Incident Board\n\n- [ ] ルール\n\n\n## Reported\n\n\n\n## Triage\n\n\n\n## Mitigating\n\n\n\n## Monitoring\n\n\n\n## Follow-up\n\n\n\n## Resolved\n\n\n\n%% kanban:settings\n```\n{}\n```\n%%\n")

(defn vault []
  (let [v (fs/create-temp-dir)]
    (fs/create-dirs (fs/path v "Incidents/Tickets"))
    (spit (str (fs/path v "Incidents/Incident Board.md")) board-text)
    (str v)))

(defn ts [s] (.getEpochSecond (java.time.Instant/parse s)))

(defn series
  "start〜end（UTC の ISO 文字列）を 60 秒刻みで発生中とする系列。"
  [labels start end]
  {"metric" (merge {"__name__" "ALERTS" "alertstate" "firing"} labels)
   "values" (vec (for [t (range (ts start) (inc (ts end)) 60)] [t "1"]))})

(defn watchdog [now] (series {"alertname" "Watchdog" "severity" "none"}
                             (str (.minusSeconds (java.time.Instant/parse now) (* 72 3600))) now))

(def healthy {"rule_evaluation_failures" 0 "notification_failures" 0 "alertmanagers" 1})

(defn fixture!
  "fixture のファイルを作る。Watchdog は now までの 72 時間ぶんを自動で足す（:no-watchdog で足さない）。"
  [now alerts & {:keys [health no-watchdog]}]
  (let [f (str (fs/create-temp-file {:suffix ".json"}))]
    (spit f (json/generate-string {"alerts" (concat (when-not no-watchdog [(watchdog now)]) alerts)
                                   "health" (or health healthy)}))
    f))

(defn sh [now & args]
  (apply p/shell {:out :string :err :string :continue true
                  :extra-env {"INCIDENT_NOW" now "ALERT_REVIEW_ENABLED" "true" "INCIDENT_CLI" cli}}
         "bb" args))

(defn run-review
  "run を 1 回。{:exit :state :err}"
  [v dir now fixture & more]
  (let [r (apply sh now review "run" "--vault" v "--state-dir" dir "--fixture" fixture more)
        f (fs/path dir "daily-review.json")]
    {:exit (:exit r) :err (:err r) :out (:out r)
     :state (when (fs/exists? f) (json/parse-string (slurp (str f)) true))}))

(defn tick [v dir now fixture]
  (let [r (sh now review "tick" "--vault" v "--state-dir" dir "--fixture" fixture)]
    {:exit (:exit r) :err (:err r)
     :state (json/parse-string (slurp (str (fs/path dir "daily-review.json"))) true)}))

(defn inc-run [v now & args]
  (apply p/shell {:out :string :err :string :continue true :extra-env {"INCIDENT_NOW" now}} "bb" cli (concat args ["--vault" v])))

(defn fm [v id]
  (let [dir (if (str/starts-with? id "SYN-") "Incidents/Synthetic" "Incidents/Tickets")
        [_ head] (str/split (slurp (str (fs/path v dir (str id ".md")))) #"(?m)^---\s*$" 3)]
    (into {} (for [l (str/split-lines head) :let [[_ k val] (re-matches #"([a-z_]+):\s?(.*)" l)] :when k]
               [k (if (str/starts-with? val "\"") (json/parse-string val) val)]))))

(defn ids [v sub] (sort (map #(str/replace (fs/file-name %) #"\.md$" "") (fs/glob (fs/path v "Incidents" sub) "*-*.md"))))
(defn kinds [state k] (mapv (juxt :key :kind) (get state k)))

(def okey "codex-task-board-runner/down")
(def outage {"alertname" "CodexTaskBoardRunnerDown" "severity" "warning" "namespace" "codex-workspace"
             "auto_incident" "true" "incident_key" okey "incident_service" "codex-task-board-runner"})

;; 仕様の例は JST。12/10 09:30 JST = 2026-12-10T00:30:00Z。
(def now-930 "2026-12-10T00:30:00Z")

;; ---- 12.1 いつ動くか ----

(deftest schedule
  (let [v (vault) dir (str (fs/create-temp-dir)) fx (fixture! now-930 [])]
    (testing "例: 12/9 16:00 JST に初めて配備 → next_run_at は 12/10 09:30 JST。確認はしない"
      (let [{:keys [state exit]} (tick v dir "2026-12-09T07:00:00Z" fx)]
        (is (zero? exit))
        (is (= "2026-12-10T00:30:00Z" (:next_run_at state)))
        (is (nil? (:run_at state)))))
    (testing "予定の時刻より前 → 何もしない"
      (let [{:keys [state]} (tick v dir "2026-12-10T00:29:00Z" fx)]
        (is (nil? (:run_at state)))
        (is (= "2026-12-10T00:30:00Z" (:next_run_at state)))))
    (testing "例: Pod が止まっていて 11:00 JST に戻る → 追い付きで確認。次は 12/11 09:30 JST"
      (let [now "2026-12-10T02:00:00Z"
            {:keys [state]} (tick v dir now (fixture! now []))]
        (is (= now (:run_at state)))
        (is (true? (:ok state)))
        (is (= "2026-12-11T00:30:00Z" (:next_run_at state)))))))

(deftest quiet-hours
  (let [v (vault) dir (str (fs/create-temp-dir))]
    (tick v dir "2026-12-08T07:00:00Z" (fixture! "2026-12-08T07:00:00Z" []))   ; next = 12/9 09:30 JST
    (testing "例: 12/10 03:00 JST に戻り 12/9 09:30 の予定が残っている → 静音時間なので待つ"
      (let [now "2026-12-09T18:00:00Z" {:keys [state]} (tick v dir now (fixture! now []))]
        (is (nil? (:run_at state)))
        (is (= "2026-12-09T00:30:00Z" (:next_run_at state)))))
    (testing "08:59 JST もまだ待つ"
      (let [now "2026-12-09T23:59:00Z" {:keys [state]} (tick v dir now (fixture! now []))]
        (is (nil? (:run_at state)))))
    (testing "09:00 JST に確認する。直後の 09:30 にはもう一度動かさず、次は翌日の 09:30"
      (let [now "2026-12-10T00:00:00Z" {:keys [state]} (tick v dir now (fixture! now []))]
        (is (= now (:run_at state)))
        (is (= "2026-12-11T00:30:00Z" (:next_run_at state)))))))

(deftest broken-state-is-not-first-run
  (testing "状態ファイルはあるのに読めない・予定が読めない → 初回と見なさず確認する（当日の確認を黙って飛ばさない）"
    (doseq [text ["{not json" "[1]" "{}" "{\"next_run_at\":\"あした\"}"]]
      (let [v (vault) dir (str (fs/create-temp-dir)) now "2026-12-10T03:00:00Z"]
        (spit (str (fs/path dir "daily-review.json")) text)
        (let [{:keys [state]} (tick v dir now (fixture! now []))]
          (is (= now (:run_at state)) text)
          (is (true? (:ok state)) text)
          (is (= "2026-12-11T00:30:00Z" (:next_run_at state)) text)))))
  (testing "読めない状態で確認も失敗 → 失敗として残り、10 分後に再試行（翌日まで黙らない）"
    (let [v (vault) dir (str (fs/create-temp-dir)) now "2026-12-10T03:00:00Z"]
      (spit (str (fs/path dir "daily-review.json")) "{not json")
      (let [{:keys [state exit]} (tick v dir now "/nonexistent/fixture.json")]
        (is (not (zero? exit)))
        (is (false? (:ok state)))
        (is (= "2026-12-10T03:10:00Z" (:next_run_at state))))))
  (testing "静音時間は読めない状態でも待つ（ファイルは変えない）"
    (let [v (vault) dir (str (fs/create-temp-dir)) now "2026-12-09T18:00:00Z" f (str (fs/path dir "daily-review.json"))]
      (spit f "{not json")
      (sh now review "tick" "--vault" v "--state-dir" dir "--fixture" (fixture! now []))
      (is (= "{not json" (slurp f))))))

(deftest disabled
  (let [v (vault) dir (str (fs/create-temp-dir))
        r (p/shell {:out :string :err :string :continue true
                    :extra-env {"INCIDENT_NOW" now-930 "ALERT_REVIEW_ENABLED" "false" "INCIDENT_CLI" cli}}
                   "bb" review "tick" "--vault" v "--state-dir" dir "--fixture" (fixture! now-930 []))]
    (is (zero? (:exit r)))
    (is (not (fs/exists? (fs/path dir "daily-review.json"))) "ALERT_REVIEW_ENABLED が true でなければ何も書かない")))

(deftest failure-keeps-baseline-and-retries
  (let [v (vault) dir (str (fs/create-temp-dir))
        job {"alertname" "KubeJobFailed" "severity" "warning" "namespace" "x"}
        d1 "2026-12-10T00:30:00Z"
        s1 (:state (run-review v dir d1 (fixture! d1 [(series job "2026-12-08T00:00:00Z" d1)])))
        missing "/nonexistent/fixture.json"]
    (is (= [["alert/KubeJobFailed/x" "persistent"]] (kinds s1 :attention)))
    (testing "読めない → 失敗。基準・前回の通知内容・最後に成功した時刻は変えない。10 分後に再試行"
      (let [now "2026-12-11T00:30:00Z" {:keys [state exit]} (run-review v dir now missing)]
        (is (not (zero? exit)))
        (is (false? (:ok state)))
        (is (= 1 (:attempts state)))
        (is (= "2026-12-11T00:40:00Z" (:next_run_at state)))
        (is (= d1 (:run_at state)))
        (is (= (:baseline s1) (:baseline state)))
        (is (= (:attention s1) (:attention state)))
        (is (not (str/blank? (:error state))))))
    (testing "3 回目までは 10 分後、4 回目からは 1 時間後"
      (is (= "2026-12-11T00:50:00Z" (:next_run_at (:state (run-review v dir "2026-12-11T00:40:00Z" missing)))))
      (is (= "2026-12-11T01:00:00Z" (:next_run_at (:state (run-review v dir "2026-12-11T00:50:00Z" missing)))))
      (let [s (:state (run-review v dir "2026-12-11T01:00:00Z" missing))]
        (is (= 4 (:attempts s)))
        (is (= "2026-12-11T02:00:00Z" (:next_run_at s)))))
    (testing "成功 → 基準を更新、次の 09:30。続いているだけの項目は通知しない（失敗をはさんでも同じ）"
      (let [now "2026-12-11T02:00:00Z"
            s (:state (run-review v dir now (fixture! now [(series job "2026-12-08T00:00:00Z" now)])))]
        (is (true? (:ok s)))
        (is (= 0 (:attempts s)))
        (is (= "2026-12-12T00:30:00Z" (:next_run_at s)))
        (is (= [["alert/KubeJobFailed/x" "persistent"]] (kinds s :items)))
        (is (= [] (kinds s :attention)))))))

(deftest health-missing-is-failure-not-normal
  (testing "応答が欠けている（health が無い）→ 失敗として扱い、アラート無しとは扱わない"
    (let [v (vault) dir (str (fs/create-temp-dir)) f (str (fs/create-temp-file {:suffix ".json"}))]
      (spit f (json/generate-string {"alerts" "broken"}))
      (let [{:keys [state exit]} (run-review v dir now-930 f)]
        (is (not (zero? exit)))
        (is (false? (:ok state)))))))

;; ---- 12.3 判定 ----

(deftest quiet-day
  (testing "例: 何も項目が無い日 → 状態を更新するだけ。通知なし、要約ノートなし、起票なし"
    (let [v (vault) dir (str (fs/create-temp-dir))
          fx (fixture! now-930 [(series {"alertname" "CPUThrottlingHigh" "severity" "info" "namespace" "monitoring"} "2026-12-08T00:00:00Z" now-930)
                                (series {"alertname" "InfoInhibitor" "severity" "none" "namespace" "monitoring"} "2026-12-08T00:00:00Z" now-930)
                                ;; 短い 1 回の warning、発生から 24 時間未満の critical は即時の通知に任せる
                                (series {"alertname" "KubePodCrashLooping" "severity" "warning" "namespace" "a"} "2026-12-09T10:00:00Z" "2026-12-09T10:20:00Z")
                                (series {"alertname" "NodeDown" "severity" "critical"} "2026-12-09T20:00:00Z" now-930)
                                ;; 訓練のアラートと、この確認自身のアラートは対象外
                                (series (assoc outage "incident_synthetic" "true" "alertname" "LoliceIncidentDrill") "2026-12-09T10:00:00Z" "2026-12-09T11:00:00Z")
                                (series {"alertname" "LoliceAlertReviewAttention" "severity" "warning"} "2026-12-08T00:00:00Z" now-930)])
          {:keys [state exit]} (run-review v dir now-930 fx)]
      (is (zero? exit))
      (is (true? (:ok state)))
      (is (= [] (:items state)))
      (is (= [] (:attention state)))
      (is (= [] (ids v "Tickets")))
      (is (not (fs/exists? (fs/path v "Incidents/Reviews")))))))

(deftest unfiled-outage-is-filed-once
  (let [v (vault) dir (str (fs/create-temp-dir))
        ;; 例: 02:00〜02:40 JST に機能停止、記録が無い
        ep (series outage "2026-12-09T17:00:00Z" "2026-12-09T17:40:00Z")
        {:keys [state exit err]} (run-review v dir now-930 (fixture! now-930 [ep]))]
    (testing "09:30 に INC を起票（detected は回の始まり、detected_by: daily）→ new_incident を通知"
      (is (zero? exit) err)
      (is (= ["INC-2"] (ids v "Tickets")))
      (let [m (fm v "INC-2")]
        (is (= "2026-12-09T17:00:00Z" (m "detected")))
        (is (= "daily" (m "detected_by")))
        (is (= "alert-review" (m "detector")))
        (is (= "true" (m "auto")))
        (is (= okey (m "dedupe_key")))
        (is (= "codex-task-board-runner" (m "service")))
        (is (= "reported" (m "status"))))
      (is (= [[okey "new_incident"]] (kinds state :attention)))
      (is (= "INC-2" (:incident (first (:attention state)))))
      (is (str/includes? (slurp (str (fs/path v "Incidents/Reviews/alert-review-2026-12-10.md"))) "INC-2")))
    (testing "状態を書く前に止まった場合（状態なしでやり直す）も、起票は増えず通知は落ちない"
      (let [dir2 (str (fs/create-temp-dir))
            s (:state (run-review v dir2 "2026-12-10T00:40:00Z" (fixture! "2026-12-10T00:40:00Z" [ep])))]
        (is (= ["INC-2"] (ids v "Tickets")))
        (is (= [[okey "new_incident"]] (kinds s :attention)))))
    (testing "同じ日にもう一度確認しても、起票も通知も増えない"
      (let [s (:state (run-review v dir "2026-12-10T01:00:00Z" (fixture! "2026-12-10T01:00:00Z" [ep])))]
        (is (= ["INC-2"] (ids v "Tickets")))
        (is (= [] (kinds s :attention)))))
    (testing "翌日（回は範囲の外、記録は未解消のまま）→ 何もしない"
      (let [now "2026-12-11T00:30:00Z" s (:state (run-review v dir now (fixture! now [])))]
        (is (= ["INC-2"] (ids v "Tickets")))
        (is (= [] (:items s)))
        (is (= [] (:attention s)))))))

(deftest already-filed-by-immediate-path
  (let [v (vault) dir (str (fs/create-temp-dir))
        ep (series outage "2026-12-09T17:00:00Z" now-930)]
    ;; 例: 同じ障害を Hermes が 02:15 JST に起票済み（未解消）
    (inc-run v "2026-12-09T17:15:00Z" "auto-open" "--source" "hermes" "--writer" "hermes" "--detector" "CodexTaskBoardRunnerDown"
             "--key" okey "--service" "codex-task-board-runner" "--title" "runner down" "--evidence" "e")
    (testing "auto-open は合流。項目なし、通知なし（二重に起票・通知しない）"
      (let [{:keys [state exit err]} (run-review v dir now-930 (fixture! now-930 [ep]))]
        (is (zero? exit) err)
        (is (= ["INC-1"] (ids v "Tickets")))
        (is (= "daily,hermes" ((fm v "INC-1") "detected_by")))
        (is (= [] (:items state)))
        (is (= [] (:attention state)))
        (is (not (fs/exists? (fs/path v "Incidents/Reviews"))))))
    (testing "翌日も続いている → 既知。記録に何も書かない"
      (let [before (slurp (str (fs/path v "Incidents/Tickets/INC-1.md")))
            now "2026-12-11T00:30:00Z"
            s (:state (run-review v dir now (fixture! now [(series outage "2026-12-09T17:00:00Z" now)])))]
        (is (= before (slurp (str (fs/path v "Incidents/Tickets/INC-1.md")))))
        (is (= [] (:attention s)))))))

(deftest recurred-after-recovery
  (let [v (vault) dir (str (fs/create-temp-dir))]
    ;; 例: INC に 03:00 JST の復旧操作があり、05:00 JST に同じアラートがまた出た
    (inc-run v "2026-12-09T17:00:00Z" "auto-open" "--source" "hermes" "--writer" "hermes" "--detector" "CodexTaskBoardRunnerDown"
             "--key" okey "--service" "codex-task-board-runner" "--title" "runner down" "--evidence" "e")
    (inc-run v "2026-12-09T18:00:00Z" "recover" "INC-1" "--action" "restart" "--evidence" "再起動した")
    (let [fx (fixture! now-930 [(series outage "2026-12-09T17:00:00Z" "2026-12-09T17:50:00Z")
                                (series outage "2026-12-09T20:00:00Z" "2026-12-09T20:30:00Z")])
          before (slurp (str (fs/path v "Incidents/Tickets/INC-1.md")))
          {:keys [state exit err]} (run-review v dir now-930 fx)]
      (is (zero? exit) err)
      (testing "起票しない（未解消の記録が 1 件ある）。記録は書き換えない。recurred を通知"
        (is (= ["INC-1"] (ids v "Tickets")))
        (is (= before (slurp (str (fs/path v "Incidents/Tickets/INC-1.md")))))
        (is (= [[okey "recurred"]] (kinds state :attention)))
        (is (= "INC-1" (:incident (first (:attention state)))))))))

(deftest resolved-then-new-outage
  (let [v (vault) dir (str (fs/create-temp-dir))]
    (inc-run v "2026-12-09T17:10:00Z" "auto-open" "--source" "hermes" "--writer" "hermes" "--detector" "CodexTaskBoardRunnerDown"
             "--key" okey "--service" "codex-task-board-runner" "--title" "runner down" "--evidence" "e")
    (inc-run v "2026-12-09T19:00:00Z" "confirm" "INC-1" "--evidence" "戻った")   ; 04:00 JST に解消を確認
    (testing "全部の回が記録に覆われていて発生中でない → 何もしない"
      (let [{:keys [state]} (run-review v dir now-930 (fixture! now-930 [(series outage "2026-12-09T17:00:00Z" "2026-12-09T17:40:00Z")]))]
        (is (= ["INC-1"] (ids v "Tickets")))
        (is (= [] (:items state)))))
    (testing "例: 解消の確認の後 05:00 JST にまた出て記録が無い → 新しい記録を起票"
      (let [dir2 (str (fs/create-temp-dir))
            {:keys [state]} (run-review v dir2 now-930 (fixture! now-930 [(series outage "2026-12-09T17:00:00Z" "2026-12-09T17:40:00Z")
                                                                           (series outage "2026-12-09T20:00:00Z" "2026-12-09T20:30:00Z")]))]
        (is (= ["INC-1" "INC-2"] (ids v "Tickets")))
        (is (= "2026-12-09T20:00:00Z" ((fm v "INC-2") "detected")))
        (is (= [[okey "new_incident"]] (kinds state :attention)))))))

(deftest bad-outage-labels-fail-closed
  (testing "機能停止のアラートの label が不正 → 起票できないので失敗（平常とは扱わない）"
    (let [v (vault) dir (str (fs/create-temp-dir))
          {:keys [state exit]} (run-review v dir now-930 (fixture! now-930 [(series (assoc outage "incident_service" "a b") "2026-12-09T17:00:00Z" "2026-12-09T17:40:00Z")]))]
      (is (not (zero? exit)))
      (is (false? (:ok state)))
      (is (= [] (ids v "Tickets"))))))

(deftest persistent-and-worsening
  (let [v (vault) dir (str (fs/create-temp-dir))
        job {"alertname" "KubeJobFailed" "severity" "warning" "namespace" "longhorn-system"}
        k "alert/KubeJobFailed/longhorn-system"
        day (fn [now sev] (:state (run-review v dir now (fixture! now [(series (assoc job "severity" sev) "2026-12-07T00:00:00Z" now)]))))]
    (testing "例: KubeJobFailed（warning）が 3 日続く → 1 日目に persistent を 1 回、2・3 日目は通知なし。起票しない"
      (let [s1 (day "2026-12-10T00:30:00Z" "warning")]
        (is (= [[k "persistent"]] (kinds s1 :attention)))
        (is (= "KubeJobFailed" (:subject (first (:attention s1)))))
        (is (= "longhorn-system" (:namespace (first (:attention s1)))))
        (is (= 20 (:level (first (:attention s1))))))
      (is (= [] (kinds (day "2026-12-11T00:30:00Z" "warning") :attention)))
      (is (= [] (kinds (day "2026-12-12T00:30:00Z" "warning") :attention)))
      (is (= [] (ids v "Tickets"))))
    (testing "4 日目に critical → 悪化で通知"
      (let [s (day "2026-12-13T00:30:00Z" "critical")]
        (is (= [[k "persistent"]] (kinds s :attention)))
        (is (= 21 (:level (first (:attention s)))))))
    (testing "消えて、また出たら新規"
      (let [now "2026-12-14T00:30:00Z"]
        (is (= [] (:items (:state (run-review v dir now (fixture! now [])))))))
      (is (= [[k "persistent"]] (kinds (day "2026-12-15T00:30:00Z" "warning") :attention))))))

(deftest repeating-then-persistent
  (let [v (vault) dir (str (fs/create-temp-dir))
        a {"alertname" "KubePodCrashLooping" "severity" "warning" "namespace" "a"}
        k "alert/KubePodCrashLooping/a"
        d1 "2026-12-10T00:30:00Z"
        s1 (:state (run-review v dir d1 (fixture! d1 [(series a "2026-12-09T03:00:00Z" "2026-12-09T03:20:00Z")
                                                       (series a "2026-12-09T08:00:00Z" "2026-12-09T08:20:00Z")
                                                       (series a "2026-12-09T08:25:00Z" "2026-12-09T08:30:00Z") ; 10 分以内の途切れは同じ回
                                                       (series a "2026-12-09T15:00:00Z" "2026-12-09T15:20:00Z")])))]
    (testing "範囲内に 3 回 → repeating（10 分以内の途切れは別の回に数えない）"
      (is (= [[k "repeating"]] (kinds s1 :attention)))
      (is (= 3 (:episodes (first (:items s1))))))
    (testing "2 回だけなら項目なし"
      (let [dir2 (str (fs/create-temp-dir))
            s (:state (run-review v dir2 d1 (fixture! d1 [(series a "2026-12-09T03:00:00Z" "2026-12-09T03:20:00Z")
                                                          (series a "2026-12-09T08:00:00Z" "2026-12-09T08:20:00Z")])))]
        (is (= [] (:items s)))))
    (testing "例: 前日 repeating だった key が今日 persistent → 通知。逆は通知しない"
      (let [d2 "2026-12-11T00:30:00Z"
            s2 (:state (run-review v dir d2 (fixture! d2 [(series a "2026-12-09T15:00:00Z" d2)])))
            d3 "2026-12-12T00:30:00Z"
            s3 (:state (run-review v dir d3 (fixture! d3 [(series a "2026-12-11T03:00:00Z" "2026-12-11T03:20:00Z")
                                                           (series a "2026-12-11T08:00:00Z" "2026-12-11T08:20:00Z")
                                                           (series a "2026-12-11T15:00:00Z" "2026-12-11T15:20:00Z")])))]
        (is (= [[k "persistent"]] (kinds s2 :attention)))
        (is (= [[k "repeating"]] (kinds s3 :items)))
        (is (= [] (kinds s3 :attention)))))))

(deftest monitoring-gaps
  (let [v (vault)]
    (testing "Watchdog の点が範囲の 95% 未満 → monitoring/watchdog"
      (let [dir (str (fs/create-temp-dir))
            fx (fixture! now-930 [(series {"alertname" "Watchdog" "severity" "none"} "2026-12-09T12:00:00Z" now-930)] :no-watchdog true)
            s (:state (run-review v dir now-930 fx))]
        (is (true? (:ok s)))
        (is (= [["monitoring/watchdog" "monitoring_gap"]] (kinds s :attention)))))
    (testing "評価の失敗・送信の失敗・Alertmanager 未発見"
      (let [dir (str (fs/create-temp-dir))
            s (:state (run-review v dir now-930 (fixture! now-930 [] :health {"rule_evaluation_failures" 2 "notification_failures" 1 "alertmanagers" 0})))]
        (is (= #{["monitoring/rule-evaluation" "monitoring_gap"] ["monitoring/notification" "monitoring_gap"] ["monitoring/alertmanager" "monitoring_gap"]}
               (set (kinds s :attention))))))
    (testing "式の結果が空（指標が無い）のときも欠測"
      (let [dir (str (fs/create-temp-dir))
            s (:state (run-review v dir now-930 (fixture! now-930 [] :health {"rule_evaluation_failures" nil "notification_failures" 0 "alertmanagers" nil})))]
        (is (= #{["monitoring/rule-evaluation" "monitoring_gap"] ["monitoring/alertmanager" "monitoring_gap"]}
               (set (kinds s :attention))))))
    (testing "欠測が続く翌日は通知しない"
      (let [dir (str (fs/create-temp-dir))
            h {"rule_evaluation_failures" 2 "notification_failures" 0 "alertmanagers" 1}]
        (run-review v dir now-930 (fixture! now-930 [] :health h))
        (is (= [] (kinds (:state (run-review v dir "2026-12-11T00:30:00Z" (fixture! "2026-12-11T00:30:00Z" [] :health h))) :attention)))))
    (is (= [] (ids v "Tickets")) "監視の欠測では起票しない")))

;; ---- 12.6 訓練 ----

(deftest synthetic-drill
  (let [v (vault) dir (str (fs/create-temp-dir))
        fx (fixture! now-930 [(series outage "2026-12-09T17:00:00Z" "2026-12-09T17:40:00Z")])]
    (testing "--synthetic は Incidents/Synthetic と daily-review-synthetic.json だけを書く"
      (let [r (sh now-930 review "run" "--synthetic" "--vault" v "--state-dir" dir "--fixture" fx)
            s (json/parse-string (slurp (str (fs/path dir "daily-review-synthetic.json"))) true)]
        (is (zero? (:exit r)) (:err r))
        (is (= ["SYN-2"] (ids v "Synthetic")))
        (is (= [] (ids v "Tickets")))
        (is (not (fs/exists? (fs/path dir "daily-review.json"))))
        (is (not (fs/exists? (fs/path v "Incidents/Reviews"))))
        (is (= [[okey "new_incident"]] (kinds s :attention)))
        (is (= "SYN-2" (:incident (first (:attention s)))))))
    (testing "合成例でも、発生中で起票済みなら合流して通知なし"
      (let [v2 (vault) dir2 (str (fs/create-temp-dir))
            fx (fixture! now-930 [(series outage "2026-12-09T17:00:00Z" now-930)])]
        (inc-run v2 "2026-12-09T17:15:00Z" "auto-open" "--synthetic" "--source" "runner" "--detector" "incident-watch"
                 "--key" okey "--service" "codex-task-board-runner" "--title" "t" "--evidence" "e")
        (sh now-930 review "run" "--synthetic" "--vault" v2 "--state-dir" dir2 "--fixture" fx)
        (is (= ["SYN-2"] (ids v2 "Synthetic")))
        (is (= "daily,runner" ((fm v2 "SYN-2") "detected_by")))
        (is (= [] (:attention (json/parse-string (slurp (str (fs/path dir2 "daily-review-synthetic.json"))) true))))))
    (testing "--fixture を --synthetic なしで使うときは --vault と --state-dir の明示が要る"
      (let [r (sh now-930 review "run" "--fixture" fx "--state-dir" dir)]
        (is (not (zero? (:exit r))))
        (is (= [] (ids v "Tickets")))))))

;; ---- 7.2: 入口 daily ----

(deftest daily-source
  (let [v (vault)
        auto (fn [src] (inc-run v "2026-12-10T00:30:00Z" "auto-open" "--source" src "--detector" "alert-review"
                                "--key" okey "--service" "s" "--title" "t" "--evidence" "e"))]
    (is (= "created INC-2" (str/trim (:out (auto "daily")))))
    (is (= "known INC-2" (str/trim (:out (auto "daily")))))
    (is (not (zero? (:exit (auto "weekly")))))))

;; ---- サイドカーからの起動 ----

(deftest watch-starts-tick
  (let [v (vault) dir (str (fs/create-temp-dir)) marker (str (fs/path dir "ticked"))
        fake (str (fs/path dir "fake-review.bb"))
        once (fn [enabled]
               (p/shell {:out :string :err :string :continue true
                         :extra-env {"INCIDENT_NOW" now-930 "INCIDENT_CLI" cli "ALERT_REVIEW_CLI" fake "ALERT_REVIEW_ENABLED" enabled}}
                        "bb" watch "once" "--free-bytes" "50000000000" "--free-inode-percent" "50" "--vault" v "--state-dir" dir))]
    (spit fake (str "(spit " (pr-str marker) " (pr-str *command-line-args*))"))
    (testing "ALERT_REVIEW_ENABLED が true でなければ起動しない"
      (is (zero? (:exit (once "false"))))
      (is (not (fs/exists? marker))))
    (testing "true なら測定のたびに tick を起動する（vault と状態の置き場を渡す。fixture は渡さない）"
      (is (zero? (:exit (once "true"))))
      (is (fs/exists? marker))
      (let [args (read-string (slurp marker))]
        (is (= "tick" (first args)))
        (is (= v (second (drop-while #(not= "--vault" %) args))))
        (is (= dir (second (drop-while #(not= "--state-dir" %) args))))
        (is (not (some #{"--fixture" "--synthetic"} args)))))))

;; ---- Lean モデルの表との照合（12.7） ----

(deftest lean-table
  (load-file review)
  (let [decide-key (resolve 'alert-review/decide-key) apply-baseline (resolve 'alert-review/apply-baseline)
        lines (str/split-lines (slurp (str (fs/path root "tests/incident/alert-review-steps.txt"))))
        kv (fn [s] (into {} (map #(vec (str/split % #"=" 2)) (str/split s #";"))))
        pair (fn [s] (mapv parse-long (str/split s #",")))
        base (fn [[a b]] (cond-> {} (pos? a) (assoc "k0" a) (pos? b) (assoc "k1" b)))]
    (is (= 218 (count lines)))
    (doseq [l lines :let [[tag a b c] (str/split l #"\|")]]
      (case tag
        "decide" (let [i (kv a) o (kv b) t? #(= "1" (i %))
                       r (decide-key {:outage (t? "o") :ongoing (t? "on") :uncovered (t? "unc") :daily-filed (t? "df")
                                      :recurred (t? "rec") :persistent (t? "per") :repeating (t? "rep")})]
                   (is (= [(= "1" (o "file")) (when-not (= "-" (o "kind")) (o "kind"))] [(boolean (:file r)) (:kind r)]) l))
        "step" (let [b0 (base (pair (subs a 2))) want (kv c)]
                 (if (= b "fail")
                   (is (= [(subs a 2) "0,0"] [(want "b") (want "n")]) l)   ; 失敗は実装では基準に触れない（別テスト）
                   (let [items (base (pair (subs b 3)))
                         r (apply-baseline b0 items)
                         n (set (:attention r))]
                     (is (= (base (pair (want "b"))) (:baseline r)) l)
                     (is (= (want "n") (str (if (n "k0") 1 0) "," (if (n "k1") 1 0))) l))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
