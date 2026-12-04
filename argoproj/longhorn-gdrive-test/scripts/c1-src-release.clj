#!/usr/bin/env bb
;; BOXP-988 TD-01 §8.1 (Obsidian Projects/longhorn-gdrive-test/codex-workspace-drive-fit-BOXP-988.md):
;; c1-src-delete-1 deleted volume boxp891-c1-src, but PVC boxp891-c1-src stays
;; Terminating: kubernetes.io/pvc-protection still counts the finished write Pod
;; boxp891-c1-write-1. Once the volume is gone, delete that finished Pod only, then
;; read back that the PVC is gone and b1 is still Completed. b1 is never touched.
;; Helpers come from c1-src-delete.clj / capacity-test.clj (loaded, not changed).
(ns c1-src-release
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]))

(load-file (str (io/file (.getParent (io/file *file*)) "c1-src-delete.clj")))
(alias 'ct 'capacity-test)
(alias 'cd 'c1-src-delete)

(def allowed-pods #{"boxp891-c1-write-1"})

;; ---------------------------------------------------------------- pure (tested)

(defn finished-users
  "Finished (Succeeded/Failed) Pods that mount the PVC."
  [pods]
  (filter (fn [p]
            (and (cd/finished (get-in p [:status :phase]))
                 (some #(= cd/vol-name (get-in % [:persistentVolumeClaim :claimName])) (get-in p [:spec :volumes]))))
          pods))

(defn pod-problem
  "nil when only the allowed finished Pods use the PVC."
  [pods]
  (cond
    (seq (cd/pvc-users pods)) "in_use"
    (some #(not (allowed-pods (get-in % [:metadata :name]))) (finished-users pods)) "unexpected_pod"))

;; ---------------------------------------------------------------- cluster

(defn run! []
  (let [st (atom {})]
    (try
      (ct/guard-name! cd/vol-name)
      (let [r (try (ct/k8s :get (ct/ns-path "/pods")) (catch Exception _ nil))
            items (get-in r [:body :items])]
        (when-not (and (= 200 (:status r)) (sequential? items)) (ct/fail! "pods_read"))
        (when-let [p (pod-problem items)] (ct/fail! p))
        (when-not (:absent (cd/read-volume)) (ct/fail! "volume_present"))
        (let [targets (map #(get-in % [:metadata :name]) (finished-users items))]
          (doseq [n targets]
            (ct/guard-name! n)
            (ct/log "delete finished pod" n)
            (try (ct/k8s :delete (ct/ns-path "/pods/" n)) (catch Exception _ nil)))
          (swap! st assoc :pods_deleted (count targets))))
      (when-not (cd/poll-until #(when (cd/pvc-absent?) true)) (ct/fail! "pvc_left"))
      (swap! st assoc :pvc "absent")
      (let [kept (cd/b1-completed?)]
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
