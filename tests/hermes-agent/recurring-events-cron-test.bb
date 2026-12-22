#!/usr/bin/env bb
;; BOXP-1181: 定期イベントの cron の配線と、登録 script の拒否条件。期待値は vault Projects/recurring-events/spec.md 決まり 12・13。
;; 評価器そのものの検査は boxp/arch tests/codex-workspace/recurring-events-assign-test.bb。kubectl は偽物で、本番に接続しない。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def src (str (fs/path root "argoproj/hermes-agent/scripts/recurring-events")))
(def tmp (str (fs/create-temp-dir {:prefix "recurring-cron"})))
(def failures (atom 0))
(defn check [ok msg & [detail]]
  (if ok (println "PASS" msg) (do (swap! failures inc) (println "FAIL" msg (pr-str detail)))))
(defn exe! [name body] (let [f (str (fs/path tmp name))] (spit f body) (fs/set-posix-file-permissions f "rwxr-xr-x") f))

;; 前処理は評価器の gate を呼び、その出力と終了コードをそのまま返す
(let [bin (str (fs/path tmp "fake.bb"))
      _ (spit bin "(println (pr-str *command-line-args*)) (System/exit 3)")
      r (p/sh {:continue true :extra-env {"RECURRING_EVENTS_BIN" bin "RECURRING_EVENTS_GATE_VAULT" "/v" "RECURRING_EVENTS_CACHE" "/c"}}
              "sh" (str src "/recurring_events_gate.sh"))]
  (check (and (= 3 (:exit r)) (= "(\"--vault\" \"/v\" \"gate\" \"--cache\" \"/c\")" (str/trim (:out r)))) "gate wrapper passes through" r))

;; Pod 起動時に /opt/data/scripts へ置かれる
(let [d (slurp (str (fs/path root "argoproj/hermes-agent/deployment.yaml")))
      k (slurp (str (fs/path root "argoproj/hermes-agent/kustomization.yaml")))]
  (check (and (str/includes? d "cp /bootstrap-scripts/recurring-events/recurring_events_gate.sh /opt/data/scripts/recurring_events_gate.sh")
              (str/includes? d "mountPath: /bootstrap-scripts/recurring-events")
              (str/includes? d "name: hermes-agent-recurring-events")
              (str/includes? k "scripts/recurring-events/recurring_events_gate.sh")) "deployment and kustomization ship the gate"))

;; 登録: 旧 job が disabled と確かめられるときだけ kubectl へ進む
(exe! "kubectl" (str "#!/bin/sh\necho \"$*\" >> " tmp "/calls\ncase \"$1\" in get) printf pod;; exec) cat >/dev/null; echo exec-ok;; esac\n"))
(defn register [jobs-text & args]
  (let [f (str (fs/path tmp "jobs.edn"))]
    (fs/delete-if-exists (fs/path tmp "calls"))
    (if jobs-text (spit f jobs-text) (fs/delete-if-exists f))
    (let [r (apply p/sh {:continue true :extra-env {"CODEX_CRON_JOBS" f "PATH" (str tmp ":" (System/getenv "PATH"))}} (str src "/register-job.sh") args)]
      (assoc r :called (fs/exists? (fs/path tmp "calls"))))))
(def on "{:jobs [{:id \"recurring-events-apply\" :enabled true}]}")
(def off "{:jobs [{:id \"recurring-events-apply\" :enabled false}]}")
(doseq [[label text] [["enabled" on] ["absent" "{:jobs []}"] ["no file" nil] ["broken" "{"]] arg [nil "--resume"]]
  (let [r (apply register text (when arg [arg]))]
    (check (and (= 1 (:exit r)) (not (:called r))) (str "old job " label " " (or arg "register") ": refused before kubectl") r)))
(doseq [[text args] [[off []] [off ["--resume"]] [on ["--pause"]] [on ["--dry-run"]]]]
  (let [r (apply register text args)] (check (and (zero? (:exit r)) (:called r)) (str "proceeds " args) r)))
(check (= 64 (:exit (register off "--other"))) "unknown option refused")

;; 静音: 8 時の job は成功も失敗も本人へ配送しない
(let [s (slurp (str src "/register-job.sh"))]
  (check (and (str/includes? s "schedule=\"0 8 * * *\", deliver=\"local\", failure_deliver=\"local\"")
              (str/includes? s "timezone=\"Asia/Tokyo\"")) "08:00 job delivers locally in JST"))

(fs/delete-tree tmp)
(println (if (zero? @failures) "ALL PASS" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
