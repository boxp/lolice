#!/usr/bin/env bb
;; BOXP-785: Hermes 側の自動起票の入口（Alertmanager 受信 script）。
;; 期待値は vault の仕様 Projects/lolice-incident-recovery/spec.md 7.1〜7.3 の表と例から書いたもの。
;; 一時 vault と repo の CLI だけを使い、本物の vault・Alertmanager・Hermes には触れない。
(require '[clojure.string :as str] '[clojure.java.io :as io] '[cheshire.core :as json] '[babashka.process :as p]
         '[babashka.fs :as fs] '[clojure.test :refer [deftest is testing run-tests]])
(load-file (str (fs/normalize (fs/path *file* "../../lib/temp.bb"))))

(def cm (slurp "argoproj/hermes-agent/configmap.yaml"))
(defn extract [key] (->> (str/split-lines cm) (drop-while #(not= % (str "  " key ": |"))) rest (take-while #(or (str/starts-with? % "    ") (str/blank? %))) (map #(if (str/starts-with? % "    ") (subs % 4) %)) (str/join "\n")))
(def relay (str (fs/path (test-temp/dir) "relay.clj")))
(spit relay (extract "alertmanager_relay.clj"))
(def cli (str (fs/absolutize "scripts/incident/incident.bb")))

(def day "2026-11-28T03:00:00Z")    ; 12:00 JST
(def night "2026-11-28T18:00:00Z")  ; 03:00 JST（静音時間）
(def key "codex-task-board-runner/new-work-blocked")

(defn vault []
  (let [v (test-temp/dir)]
    (fs/create-dirs (fs/path v "Incidents/Tickets"))
    (doseq [n (range 1 6)] (spit (str (fs/path v "Incidents/Tickets" (str "INC-" n ".md"))) (str "---\nid: INC-" n "\ntype: incident\nstatus: resolved\n---\n")))
    (str v)))

(defn alert [& {:keys [status labels annotations] :or {status "firing"}}]
  {"status" status
   "labels" (merge {"alertname" "CodexTaskBoardNewWorkBlocked" "severity" "warning" "notify_hermes" "true"
                    "auto_incident" "true" "incident_key" key "incident_service" "codex-task-board-runner"} labels)
   "annotations" (merge {"summary" "Task Board runner が新規依頼を開始しない（空き容量がガード未満）"} annotations)
   "startsAt" "2026-11-28T02:50:00Z" "endsAt" "2026-11-28T03:50:00Z" "fingerprint" "c2a94d76aaaaaaaa"})

(defn send! [v now alerts & {:keys [env]}]
  (let [r (p/shell {:in (json/generate-string {"version" "4" "status" "firing" "alerts" (vec alerts)})
                    :out :string :err :string :continue true
                    :extra-env (merge {"INCIDENT_CLI" cli "INCIDENT_VAULT" v "ALERT_RELAY_NOW" now "INCIDENT_NOW" now} env)}
                   "bb" relay)
        out (str/trim (:out r))]
    {:exit (:exit r) :silent? (= out "[SILENT]") :message (when (str/starts-with? out "{") (get (json/parse-string out) "message"))}))

(defn record [v id] (let [f (fs/path v (if (str/starts-with? id "SYN-") "Incidents/Synthetic" "Incidents/Tickets") (str id ".md"))]
                      (when (fs/exists? f) (slurp (str f)))))
(defn records [v] (sort (for [d ["Incidents/Tickets" "Incidents/Synthetic"] :when (fs/exists? (fs/path v d))
                              f (fs/list-dir (fs/path v d)) :when (str/includes? (slurp (str f)) "incident/v1")]
                          (str/replace (fs/file-name f) ".md" ""))))

(deftest outage-alert-files-once
  (let [v (vault)]
    (testing "機能停止のアラート → Hermes 側は奇数の番号で起票し、通知に出す"
      (let [r (send! v day [(alert)])]
        (is (str/includes? (:message r) "障害記録: INC-7 を起票"))
        (is (str/includes? (:message r) "CodexTaskBoardNewWorkBlocked") "通知そのものは従来どおり"))
      (let [t (record v "INC-7")]
        (is (str/includes? t (str "dedupe_key: " key)))
        (is (str/includes? t "detected_by: hermes"))
        (is (str/includes? t "detector: CodexTaskBoardNewWorkBlocked"))
        (is (str/includes? t "detected: 2026-11-28T02:50:00Z") "検知時刻はアラートの発生時刻")
        (is (str/includes? t "cause: unknown") "原因（DORA の分類）は自動で決めない")
        (is (str/includes? t "auto: true"))))
    (testing "同じアラートの再送 → 記録は増えない"
      (is (str/includes? (:message (send! v day [(alert)])) "障害記録: INC-7（記録済み）"))
      (is (= ["INC-7"] (records v))))
    (testing "解除の通知では記録を閉じない（確認は人）"
      (send! v day [(alert :status "resolved") (alert :labels {"alertname" "Other" "auto_incident" "false" "severity" "critical"})])
      (is (= ["INC-7"] (records v)))
      (is (str/includes? (record v "INC-7") "impact_resolved: \n")))))

(deftest warnings-do-not-file
  (let [v (vault)]
    (testing "容量の警告（auto_incident なし）は通知するが起票しない"
      (let [r (send! v day [(alert :labels {"alertname" "LonghornDiskUsageHigh" "auto_incident" nil})])]
        (is (some? (:message r)))
        (is (not (str/includes? (:message r) "障害記録"))))
      (send! v day [(alert :labels {"auto_incident" "yes"})])
      (send! v day [(alert :status "resolved")])
      (is (= [] (records v))))))

(deftest merges-into-runner-record
  (let [v (vault)]
    (p/shell {:out :string :extra-env {"INCIDENT_NOW" "2026-11-28T02:45:00Z"}} "bb" cli "auto-open" "--source" "runner" "--detector" "incident-watch"
             "--key" key "--service" "codex-task-board-runner" "--title" "t" "--evidence" "e" "--vault" v)
    (is (str/includes? (:message (send! v day [(alert)])) "障害記録: INC-6 に合流"))
    (is (= ["INC-6"] (records v)))
    (is (str/includes? (record v "INC-6") "detected_by: hermes,runner"))))

(deftest filing-failure-is-reported
  (let [v (vault)]
    (testing "label の形が違う → 起票せず、失敗を通知に出す"
      (doseq [labels [{"incident_key" "a b\"c"} {"incident_key" nil} {"incident_service" "x y"}]]
        (let [r (send! v day [(alert :labels labels)])]
          (is (str/includes? (:message r) "⚠ 障害記録の自動起票に失敗") (pr-str labels))
          (is (str/includes? (:message r) "CodexTaskBoardNewWorkBlocked"))))
      (is (= [] (records v))))
    (testing "CLI が失敗 → 失敗を通知に出す。通知そのものは止めない"
      (let [r (send! v day [(alert)] :env {"INCIDENT_CLI" "/nonexistent/incident.bb"})]
        (is (zero? (:exit r)))
        (is (str/includes? (:message r) "⚠ 障害記録の自動起票に失敗"))))
    (testing "CLI が返ってこない → 時間切れで失敗として出す"
      (let [slow (str (fs/path (test-temp/dir) "slow.bb"))]
        (spit slow "(Thread/sleep 30000)")
        (let [r (send! v day [(alert)] :env {"INCIDENT_CLI" slow "INCIDENT_TIMEOUT_MS" "1500"})]
          (is (str/includes? (:message r) "時間切れ")))))
    (testing "表示は 5 件までだが、起票の失敗は省略されない"
      (let [r (send! v day (concat (for [i (range 6)] (alert :labels {"alertname" (str "Other" i) "auto_incident" nil}))
                                   [(alert :labels {"incident_key" "bad key"})]))]
        (is (str/includes? (:message r) "⚠ 障害記録の自動起票に失敗: label incident_key"))))))

(deftest quiet-hours
  (let [v (vault)]
    (testing "静音時間（warning）: 通知は出さないが起票はする"
      (is (:silent? (send! v night [(alert)])))
      (is (= ["INC-7"] (records v))))
    (testing "静音時間でも起票に失敗したら通知する"
      (let [r (send! v night [(alert :labels {"incident_key" "bad key"})])]
        (is (not (:silent? r)))
        (is (str/includes? (:message r) "⚠ 障害記録の自動起票に失敗"))))))

(deftest synthetic-drill-goes-to-synthetic
  (let [v (vault)]
    (is (str/includes? (:message (send! v day [(alert :labels {"alertname" "LoliceIncidentDrill" "incident_synthetic" "true" "severity" "info"})]))
                       "障害記録: SYN-1 を起票"))
    (is (= ["SYN-1"] (records v)) "本番の記録（Tickets）と Board には書かない")))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (zero? (+ fail error)) 0 1)))
