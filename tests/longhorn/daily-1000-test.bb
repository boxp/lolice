#!/usr/bin/env bb
;; BOXP-1528: 12/29 に退避した 13 巻の日次（10:00 UTC）と、止まっている drama3 の 1 回だけの backup の静的テスト。
;; 期待値は Obsidian Projects/codex-drive-backup/spec.md §7-4b（表・置き場・drama3）から取る。
;; 使い方: bb tests/longhorn/daily-1000-test.bb
(require '[babashka.fs :as fs]
         '[clj-yaml.core :as yaml]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def root (-> *file* io/file .getCanonicalFile .getParentFile .getParentFile .getParentFile))
(defn docs [rel]
  (let [f (io/file root rel)]
    (if (.exists f) (remove nil? (yaml/parse-stream (io/reader f) :load-all true)) [])))

(def failures (atom 0))
(defn check [label ok]
  (println (if ok "ok  " "FAIL") label)
  (when-not ok (swap! failures inc)))

(def target "argoproj/codex-drive-backup/target/")
(def daily-in-target
  {"drive-studio-data" "pvc-2c18da1d-1286-4a8e-ad21-d5a5e9833efb"
   "drive-studio-tts" "pvc-cad21c5b-f44a-41e6-b7a2-3add70976c11"
   "drive-langfuse-clickhouse" "pvc-4724f3ae-1c78-4cd7-806e-f8e1557bded7"
   "drive-langfuse-minio" "pvc-73aa4c95-7b31-4fde-93cb-22703789c09a"
   "drive-langfuse-postgres" "pvc-dba0ceae-dc34-4ff8-924f-fbd2fc24c8f6"
   "drive-lean-reading" "pvc-5e51bbaf-d629-426c-9d9e-3d7aa7d2a7ce"
   "drive-grafana" "pvc-9d4507a5-ad0f-47d4-9317-87b8a0c489f9"
   "drive-dora-metrics" "pvc-719a3b26-76e3-481f-ad2b-4e17ee448f44"
   "drive-vrchat-home" "pvc-691e8d99-f8a0-4051-8411-d42be1cd3efa"
   "drive-vrchat-project" "pvc-32886c16-e1b2-4db1-a6bb-1ded3ff96f23"})
;; この 2 巻の Volume は palserver・palserver-2 の Argo CD アプリが持つ。宛先のほかは今の本番と同じ。
(def daily-in-palserver
  {"drive-palserver" ["argoproj/palserver/" "palserver-saved-claim-v2"
                      {:fromBackup "s3://boxp-longhorn-backup@ap-northeast-1/?backup=backup-cfad6afbebd74a66&volume=pvc-085699a2-44ea-4bdd-baf6-ed37c93963ff"
                       :numberOfReplicas 2 :size "1073741824" :accessMode "rwo" :frontend "blockdev"}]
   "drive-palserver-2" ["argoproj/palserver-2/" "palserver-2-saved-claim"
                        {:numberOfReplicas 2 :size "1073741824" :accessMode "rwo" :frontend "blockdev"}]})
(def drama3 "pvc-501f1d95-11fa-4577-91a7-938438e8dce9")

(defn plain [m] (into {} m))
(defn vname [d] (get-in d [:metadata :name]))
(defn annotation [d k] (get-in d [:metadata :annotations k] ""))
(defn kept-by-argo? [d]
  (= #{"Prune=false" "Delete=false"} (set (str/split (annotation d :argocd.argoproj.io/sync-options) #","))))
(defn listed? [dir file] (contains? (set (:resources (first (docs (str dir "kustomization.yaml"))))) file))
(defn job-label [job] {(keyword (str "recurring-job.longhorn.io/" job)) "enabled"})

;; --- 日次の job ---
(let [jobs (docs "argoproj/longhorn/recurring-jobs-drive-1000.yaml")]
  (check "10:00 の job は、動いている 12 巻に 1 つずつ"
         (= (sort (concat (keys daily-in-target) (keys daily-in-palserver))) (sort (map vname jobs))))
  (check "job の一覧は kustomization に載っている" (listed? "argoproj/longhorn/" "recurring-jobs-drive-1000.yaml"))
  (check "job はどれも longhorn-system の RecurringJob で、Argo の prune/delete で消さない"
         (and (seq jobs) (every? #(and (= ["RecurringJob" "longhorn-system"] [(:kind %) (get-in % [:metadata :namespace])]) (kept-by-argo? %)) jobs)))
  (doseq [j jobs :let [s (:spec j)]]
    (check (str (vname j) " は backup・10:00 UTC・保持 3・同時 1 で、自分のラベルの巻だけを選ぶ")
           (= {:name (vname j) :task "backup" :cron "0 10 * * *" :retain 3 :concurrency 1 :groups [] :labels {} :parameters {}}
              (assoc (plain s) :groups (vec (:groups s)) :labels (plain (:labels s)) :parameters (plain (:parameters s))))))
  (check "job の名前は 02:00・06:00 などの job と重ならない"
         (not-any? (set (map vname (docs "argoproj/longhorn/recurring-jobs.yaml"))) (map vname jobs))))

;; --- 巻の宛先とラベル ---
(let [vols (docs (str target "daily-1000/volumes.yaml"))
      job-of (into {} (map (fn [[j v]] [v j])) daily-in-target)]
  (check "target に置くのは、日次の 10 巻と drama3 だけ" (= (sort (cons drama3 (vals daily-in-target))) (sort (map vname vols))))
  (check "巻の一覧は kustomization に載っている" (listed? target "daily-1000/volumes.yaml"))
  (doseq [v vols]
    (check (str (vname v) " は宛先だけの部分マニフェストで、Argo の prune/delete で消さない")
           (and (= ["longhorn.io/v1beta2" "Volume" "longhorn-system"] [(:apiVersion v) (:kind v) (get-in v [:metadata :namespace])])
                (= {:backupTargetName "codex-drive"} (plain (:spec v)))
                (kept-by-argo? v)))
    (check (str (vname v) " のラベルは " (or (job-of (vname v)) "無し（1 回だけの backup が終わるまで）"))
           (= (if-let [j (job-of (vname v))] (job-label j) {}) (plain (get-in v [:metadata :labels]))))))

(doseq [[job [dir volume spec]] daily-in-palserver
        :let [vols (filter #(= "Volume" (:kind %)) (docs (str dir "volume.yaml")))
              v (first vols)]]
  (check (str volume " は " dir " の Volume に、宛先とラベルだけを足した形")
         (and (= [volume] (map vname vols))
              (= (assoc spec :backupTargetName "codex-drive") (plain (:spec v)))
              (= (job-label job) (plain (get-in v [:metadata :labels])))
              (listed? dir "volume.yaml"))))

(let [names (for [f (fs/glob (fs/file root "argoproj") "**.yaml")
                  :when (re-find #"(?m)^kind: Volume$" (slurp (str f)))
                  d (yaml/parse-stream (io/reader (str f)) :load-all true)
                  :when (= ["longhorn.io/v1beta2" "Volume"] [(:apiVersion d) (:kind d)])]
              (vname d))]
  (check "同じ Volume を 2 か所に書かない（Argo CD のアプリどうしの取り合いを防ぐ）" (and (seq names) (apply distinct? names))))

;; --- drama3 の 1 回だけの backup ---
(let [ds (docs (str target "daily-1000/once-drama3.yaml"))
      b (first ds)]
  (check "drama3 は Backup 1 つだけで、控えは新しく取らない" (= ["Backup"] (map :kind ds)))
  (check "drama3 の Backup は kustomization に載っている" (listed? target "daily-1000/once-drama3.yaml"))
  (check "drama3 は今ある控えから送る" (= (str "boxp1288-pre113-" drama3) (get-in b [:spec :snapshotName])))
  (check "drama3 の Backup は codex-drive へ送る"
         (= {:backup-target "codex-drive" :backup-volume drama3} (plain (get-in b [:metadata :labels]))))
  (check "drama3 の Backup は巻の宛先を変えた後に作る" (= "1" (annotation b :argocd.argoproj.io/sync-wave)))
  (check "drama3 の Backup は差分の形で、block の大きさは巻と同じ 2 MiB"
         (= ["incremental" "2097152"] [(get-in b [:spec :backupMode]) (get-in b [:spec :backupBlockSize])]))
  (check "drama3 の Backup の名前は Longhorn が付ける形と同じ" (some? (re-matches #"backup-[0-9a-f]{16}" (str (vname b)))))
  (check "drama3 の Backup は定期 job の物ではない（保持 3 の整理で消えない）"
         (and (seq (get-in b [:spec :labels])) (not (contains? (plain (get-in b [:spec :labels])) :RecurringJob))))
  (check "drama3 の Backup は Git から外しても消えず、差分にもならない"
         (and (kept-by-argo? b) (= "IgnoreExtraneous" (annotation b :argocd.argoproj.io/compare-options)))))

(println (if (zero? @failures) "all passed" (str @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
