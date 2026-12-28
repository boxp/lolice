#!/usr/bin/env bb
;; BOXP-1181: 定期イベントの cron の配線と、登録 script の拒否条件。期待値は vault Projects/recurring-events/spec.md 決まり 12・13・15。
;; 評価器そのものの検査は boxp/arch tests/codex-workspace/recurring-events-assign-test.bb。kubectl は偽物で、本番に接続しない。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json] '[clojure.string :as str])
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

;; 決まり 15: 名前が同じでも前処理が違う job には触らない。登録 script の Python を偽の cron.jobs で動かす。
(def names (map second (re-seq #"(?m)^    \"(定期イベント[^\"]+)\":" (slurp (str src "/register-job.sh")))))
(check (= 2 (count names)) "two job names" names)
(spit (str (fs/path tmp "fake.py"))
      (str "import json, os, sys, types\nos.path.exists = lambda p: True\n"
           "jobs = json.load(open('" tmp "/hermes-jobs.json'))\n"
           "def log(op, i):\n    open('" tmp "/writes', 'a').write(op + ' ' + str(i) + '\\n')\n    return {'id': i, 'name': ''}\n"
           "m = types.ModuleType('cron.jobs')\nm.list_jobs = lambda include_disabled=False: jobs\n"
           "m.create_job = lambda **k: log('create', k['script'])\nm.update_job = lambda i, f: log('update', i)\n"
           "m.pause_job = lambda i, r=None: log('pause', i)\nm.resume_job = lambda i: log('resume', i)\n"
           "sys.modules['cron'] = types.ModuleType('cron')\nsys.modules['cron.jobs'] = m\n"))
(exe! "kubectl" (str "#!/bin/bash\n[ \"$1\" = get ] && { printf pod; exit; }\n"
                     "for a in \"$@\"; do case \"$a\" in MODE=*|OLD=*) export \"$a\";; esac; done\n"
                     "exec python3 -I -c \"$(cat " tmp "/fake.py)\n${@: -1}\"\n"))
(defn with-jobs [jobs & args]
  (fs/delete-if-exists (fs/path tmp "writes"))
  (spit (str (fs/path tmp "hermes-jobs.json")) (json/generate-string jobs))
  (let [r (apply register off args) w (fs/path tmp "writes")]
    (assoc r :writes (if (fs/exists? w) (str/split-lines (slurp (str w))) []))))
(def ours (map-indexed (fn [i n] {:id (str "job" i) :name n :script "recurring_events_gate.sh"}) names))
(doseq [[args expected] [[[] ["update job0" "update job1"]] [["--pause"] ["pause job0" "pause job1"]]
                         [["--resume"] ["resume job0" "resume job1"]] [["--dry-run"] []]]]
  (let [r (apply with-jobs ours args)] (check (and (zero? (:exit r)) (= expected (:writes r))) (str "own jobs " args) r)))
(let [r (with-jobs [])] (check (and (zero? (:exit r)) (= 2 (count (:writes r)))) "creates both when absent" r))
(doseq [bad [0 1] script ["other.sh" nil] args [[] ["--pause"] ["--resume"] ["--dry-run"]]]
  (let [r (apply with-jobs (map-indexed (fn [i j] (if (= i bad) (assoc j :script script) j)) ours) args)]
    (check (and (= 1 (:exit r)) (= [] (:writes r)) (str/includes? (:err r) (str "job" bad)))
           (str "same name, script " (pr-str script) ", job" bad " " args ": refused, nothing changed") r)))

;; 静音: 8 時の job は成功も失敗も本人へ配送しない
(let [s (slurp (str src "/register-job.sh"))]
  (check (and (str/includes? s "schedule=\"0 8 * * *\", deliver=\"local\", failure_deliver=\"local\"")
              (str/includes? s "timezone=\"Asia/Tokyo\"")) "08:00 job delivers locally in JST"))

(fs/delete-tree tmp)
(println (if (zero? @failures) "ALL PASS" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
