#!/usr/bin/env bb
;; BOXP-1171: Longhorn の定期ジョブ時刻の入れ替えを確かめる静的テスト。
;; 期待値はチケット（trim 09:00 JST = 00:00 UTC、日次 backup 11:00 JST = 02:00 UTC）と、
;; 変更前の本番 RecurringJob（2026-12-09 kubectl get で確認した retain / concurrency / groups）から取る。
;; 使い方: bb tests/longhorn/recurring-schedule-test.bb
(require '[clj-yaml.core :as yaml]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def root (-> *file* io/file .getCanonicalFile .getParentFile .getParentFile .getParentFile))
(defn docs [rel]
  (->> (yaml/parse-stream (io/reader (io/file root rel)) :load-all true)
       (remove nil?)))

(def failures (atom 0))
(defn check [label ok]
  (println (if ok "ok  " "FAIL") label)
  (when-not ok (swap! failures inc)))

(def jobs (->> (docs "argoproj/longhorn/recurring-jobs.yaml")
               (filter #(= "RecurringJob" (:kind %)))
               (map (juxt (comp :name :metadata) identity))
               (into {})))

;; 変更前の本番値（cron 以外は変えない）。
(def backups {"c-08g9xo" [5 1] "c-23g44s" [30 1] "c-6f1lrg" [3 1]
              "c-m5t8nb" [10 3] "c-qli558" [5 1] "c-sony3u" [3 1]
              "c-u66405" [3 1] "c-wn61bh" [3 1] "c-xru6q2" [5 1]})

(check "filesystem-trim は 00:00 UTC" (= "0 0 * * *" (get-in jobs ["filesystem-trim" :spec :cron])))
(check "filesystem-trim の対象は default グループのまま"
       (= ["default"] (vec (get-in jobs ["filesystem-trim" :spec :groups]))))
(check "snapshot-cleanup は 01:30 UTC のまま" (= "30 1 * * *" (get-in jobs ["snapshot-cleanup" :spec :cron])))

(doseq [[n [retain conc]] backups
        :let [s (get-in jobs [n :spec])]]
  (check (str n " がある") (some? s))
  (check (str n " は backup・02:00 UTC") (and (= "backup" (:task s)) (= "0 2 * * *" (:cron s))))
  (check (str n " の retain/concurrency は変更前と同じ") (and (= retain (:retain s)) (= conc (:concurrency s))))
  (check (str n " の groups/labels/parameters は空のまま")
         (and (= [] (vec (:groups s))) (= {} (:labels s)) (= {} (:parameters s)) (= n (:name s))))
  (check (str n " は Argo の prune/delete で消さない")
         (let [o (get-in jobs [n :metadata :annotations :argocd.argoproj.io/sync-options] "")]
           (and (str/includes? o "Prune=false") (str/includes? o "Delete=false")))))

(check "backup の RecurringJob は 9 件だけ"
       (= (set (keys backups)) (set (keep (fn [[k v]] (when (= "backup" (get-in v [:spec :task])) k)) jobs))))

(let [cj (->> (docs "argoproj/longhorn/filesystem-trim-label-sync.yaml")
              (filter #(= "CronJob" (:kind %))) first)]
  (check "label-sync は trim の 10 分前（23:50 UTC）" (= "50 23 * * *" (get-in cj [:spec :schedule])))
  (check "label-sync は UTC" (= "Etc/UTC" (get-in cj [:spec :timeZone]))))

(when (pos? @failures)
  (println @failures "FAIL")
  (System/exit 1))
(println "ALL OK")
