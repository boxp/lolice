#!/usr/bin/env bb
;; BOXP-988 TD-01 (Obsidian Projects/longhorn-gdrive-test/codex-workspace-drive-fit-BOXP-988.md §8):
;; one-shot delete of the test volume boxp891-c1-src only. Checks that no
;; unfinished Pod uses its PVC, that it is the detached test volume of this
;; namespace and that b1 is Completed; then deletes it through the Longhorn API
;; (Longhorn v1.12.2 also deletes its PV and PVC) and reads back that the volume
;; and PVC are gone and b1 is still Completed. b1 is never touched.
;; Shared helpers come from capacity-test.clj (loaded, not changed).
;; The result JSON goes to /dev/termination-log.
(ns c1-src-delete
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]))

(load-file (str (io/file (.getParent (io/file *file*)) "capacity-test.clj")))
(alias 'ct 'capacity-test)

(def vol-name "boxp891-c1-src")
(def b1-name "backup-3ba3fd6b60ae433a")
(def wait-secs 900)
(def finished #{"Succeeded" "Failed"})

;; ---------------------------------------------------------------- pure (tested)

(defn pvc-users
  "Unfinished Pods (a terminating Running Pod counts) that mount the PVC."
  [pods]
  (filter (fn [p]
            (and (not (finished (get-in p [:status :phase])))
                 (some #(= vol-name (get-in % [:persistentVolumeClaim :claimName])) (get-in p [:spec :volumes]))))
          pods))

(defn volume-problem
  "nil when v is the detached test volume of this namespace with no running workload."
  [v]
  (let [ks (:kubernetesStatus v)]
    (cond
      (not (and (= vol-name (:name v))
                (= (:namespace ct/config) (:namespace ks))
                (= vol-name (:pvcName ks)))) "not_test_volume"
      (not= "detached" (:state v)) "attached"
      (some #(not (finished (:podStatus %))) (:workloadsStatus ks)) "in_use")))

;; ---------------------------------------------------------------- cluster

(defn poll-until [f]
  (let [deadline (+ (ct/now-ms) (* 1000 wait-secs))]
    (loop []
      (or (f)
          (when (<= (ct/now-ms) deadline)
            (ct/sleep!)
            (recur))))))

(defn read-volume []
  (let [r (try (ct/lh :get (str "/v1/volumes/" vol-name)) (catch Exception _ nil))]
    (case (:status r) 200 {:found (:body r)} 404 {:absent true} nil)))

(defn pvc-absent? []
  (= 404 (:status (try (ct/k8s :get (ct/ns-path "/persistentvolumeclaims/" vol-name)) (catch Exception _ nil)))))

(defn b1-completed? []
  (let [r (try (ct/lh :post (str "/v1/backupvolumes/" vol-name "?action=backupListByVolume") {:name vol-name})
               (catch Exception _ nil))]
    (boolean (and (= 200 (:status r))
                  (some #(and (= b1-name (:name %)) (= "Completed" (:state %))) (get-in r [:body :data]))))))

(defn run! []
  (let [st (atom {})]
    (try
      (ct/guard-name! vol-name)
      (let [r (try (ct/k8s :get (ct/ns-path "/pods")) (catch Exception _ nil))
            items (get-in r [:body :items])]
        (when-not (and (= 200 (:status r)) (sequential? items)) (ct/fail! "pods_read"))
        (when (seq (pvc-users items)) (ct/fail! "in_use")))
      (let [v (or (poll-until read-volume) (ct/fail! "volume_read"))]
        (if (:absent v)
          (swap! st assoc :volume "absent")
          (do
            (when-let [p (volume-problem (:found v))] (ct/fail! p))
            (when-not (b1-completed?) (swap! st assoc :b1_kept false) (ct/fail! "b1_check"))
            (ct/log "delete volume" vol-name)
            (try (ct/lh :delete (str "/v1/volumes/" vol-name)) (catch Exception _ nil))
            (when-not (poll-until #(when (:absent (read-volume)) true)) (ct/fail! "volume_delete"))
            (swap! st assoc :volume "deleted"))))
      (when-not (poll-until #(when (pvc-absent?) true)) (ct/fail! "pvc_left"))
      (swap! st assoc :pvc "absent")
      (let [kept (b1-completed?)]
        (swap! st assoc :b1_kept kept)
        (when-not kept (ct/fail! "b1_check")))
      (merge {:result "ok" :step "done"} @st)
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
