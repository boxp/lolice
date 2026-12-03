#!/usr/bin/env bb
;; BOXP-891 §9.6 (Obsidian Projects/longhorn-gdrive-test/capacity-test-BOXP-891.md):
;; one-shot abort of the 2 MiB restore test (CD-06). Waits until no Pod of the
;; suspended Job restore-1 is left, then deletes only the restore volume
;; boxp891-<run>-restore made from b1 (the Longhorn restore controller keeps the
;; restore running without the Job), and reads back that b1 is still Completed.
;; Nothing else is deleted; b1 is never touched.
;; Shared helpers come from capacity-test.clj (loaded, not changed).
;; The result JSON goes to /dev/termination-log.
(ns restore-abort
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(load-file (str (io/file (.getParent (io/file *file*)) "capacity-test.clj")))
(alias 'ct 'capacity-test)

(def b1-name "backup-3ba3fd6b60ae433a")
(def restore-job "restore-1")
(def wait-secs 900)

;; ---------------------------------------------------------------- pure (tested)

(defn active-pods
  "Pods not finished. A terminating Pod (deletionTimestamp, still Running) counts."
  [pods]
  (remove #(#{"Succeeded" "Failed"} (get-in % [:status :phase])) pods))

(defn test-restore?
  "Only the restore volume of this run made from b1."
  [v]
  (boolean (and (map? v)
                (= (:restore @ct/names) (:name v))
                (str/includes? (str (:fromBackup v)) (str "backup=" b1-name "&")))))

(defn restore-progress [v]
  (some->> (:restoreStatus v) (keep :progress) seq (apply max)))

;; ---------------------------------------------------------------- cluster

(defn poll-until
  "Call f every poll-ms until it returns non-nil, or nil after wait-secs."
  [f]
  (let [deadline (+ (ct/now-ms) (* 1000 wait-secs))]
    (loop []
      (or (f)
          (when (<= (ct/now-ms) deadline)
            (ct/sleep!)
            (recur))))))

(defn restore-job-gone? []
  (let [r (try (ct/k8s :get (ct/ns-path "/pods?labelSelector=job-name%3D" restore-job)) (catch Exception _ nil))]
    (and (= 200 (:status r))
         (sequential? (get-in r [:body :items]))
         (empty? (active-pods (get-in r [:body :items]))))))

(defn read-volume [n]
  (let [r (try (ct/lh :get (str "/v1/volumes/" n)) (catch Exception _ nil))]
    (case (:status r) 200 {:found (:body r)} 404 {:absent true} nil)))

(defn b1-kept? []
  (let [r (ct/lh :post (str "/v1/backupvolumes/" (:src @ct/names) "?action=backupListByVolume") {:name (:src @ct/names)})]
    (boolean (and (= 200 (:status r))
                  (some #(and (= b1-name (:name %)) (= "Completed" (:state %))) (get-in r [:body :data]))))))

(defn run! []
  (let [st (atom {})]
    (try
      (let [n (ct/guard-name! (:restore @ct/names))]
        (ct/log "wait until no Pod of" restore-job)
        (when-not (poll-until #(when (restore-job-gone?) true)) (ct/fail! "restore_job_active"))
        (let [v (or (poll-until #(read-volume n)) (ct/fail! "volume_read"))]
          (if (:absent v)
            (swap! st assoc :restore_volume "absent")
            (let [vol (:found v)]
              (when-not (test-restore? vol) (ct/fail! "not_test_restore"))
              (when-let [p (restore-progress vol)] (swap! st assoc :restore_progress p))
              (ct/log "delete volume" n)
              (try (ct/lh :delete (str "/v1/volumes/" n)) (catch Exception _ nil))
              (when-not (poll-until #(when (:absent (read-volume n)) true)) (ct/fail! "volume_delete"))
              (swap! st assoc :restore_volume "deleted"))))
        (let [kept (try (b1-kept?) (catch Exception _ false))]
          (swap! st assoc :b1_kept kept)
          (when-not kept (ct/fail! "b1_check")))
        (merge {:result "ok" :step "done"} @st))
      (catch clojure.lang.ExceptionInfo e
        (merge @st {:result "failed" :step (or (:step (ex-data e)) "error")}))
      (catch Exception _
        (merge @st {:result "failed" :step "error"})))))

(defn -main []
  (let [res (run!)
        out (json/generate-string res)]
    (ct/log "RESULT" out)
    (try (spit (:result-file ct/config) out) (catch Exception _ nil))
    (System/exit (if (= "ok" (:result res)) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
