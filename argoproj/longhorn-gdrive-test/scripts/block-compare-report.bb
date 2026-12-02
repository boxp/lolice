#!/usr/bin/env bb
;; BOXP-926 (Obsidian Projects/longhorn-gdrive-test/block-size-compare-BOXP-926.md §2):
;; run by hand after the Job block-compare-1, outside the cluster (not in the
;; ConfigMap). Adds the number of new blocks the backup engine logged for each
;; trial. The Longhorn API does not carry it and the Job may not read the
;; engine's log; Loki keeps the line after the backups are deleted.
;; It also confirms the cleanup on Drive: the BackupTarget's lastSyncedAt (moved
;; only by a listing that succeeded, read with kubectl, read only) must be later
;; than the deletion, and none of our backup volumes may be listed after it.
;; Run it at least 11 minutes (poll interval 10m) after the Job.
;; The API does not show a whole BackupVolume being deleted, so it also checks
;; that the others' backup volumes seen at the start are still there.
;;   bb block-compare-report.bb --before   (right before the merge: exit 0 only when
;;                                          no backup volume or backup is being deleted)
;;   bb block-compare-report.bb RESULT.json   (GRAFANA_URL, GRAFANA_SERVICE_ACCOUNT_TOKEN,
;;                                             LOKI_UID = uid of the Grafana Loki datasource)
(ns block-compare-report
  (:require [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import (java.time Duration Instant)))

(defn new-blocks
  "New block count of the one engine line of this trial, or nil (none, several,
  or another block size)."
  [k {:keys [snap block]} lines]
  (let [own (filter #(and (str/includes? % (str "[boxp891-b1-" (name k) "-r-"))
                          (re-find (re-pattern (str "snapshot=" (java.util.regex.Pattern/quote (str snap)) "(\\s|$)")) %))
                    lines)
        line (when (= 1 (count own)) (first own))]
    (when (and line (= (str block) (second (re-find #"backup_block_size=(\d+)" line))))
      (some-> (re-find #"blocks and (\d+) new blocks" line) second parse-long))))

(defn report [res lines]
  (let [trials (into {} (for [[k t] (:trials res)] [k (assoc t :new_blocks (new-blocks k t lines))]))]
    (assoc res :trials trials
           :verdict (if (and (= 3 (count trials)) (every? :new_blocks (vals trials)))
                      (:verdict res)
                      "incomplete"))))

(defn engine-lines [{:keys [at end]}]
  (let [r (http/get (str (System/getenv "GRAFANA_URL") "/api/datasources/proxy/uid/" (System/getenv "LOKI_UID") "/loki/api/v1/query_range")
                    {:headers {"Authorization" (str "Bearer " (System/getenv "GRAFANA_SERVICE_ACCOUNT_TOKEN"))}
                     :query-params {"query" "{namespace=\"longhorn-system\"} |= \"new blocks\" |= \"boxp891-b1-\""
                                    "start" at "end" end "limit" "100"}})]
    (for [s (get-in (json/parse-string (:body r) true) [:data :result]) [_ line] (:values s)] line)))

(def target-name "gdrive-test-891")
(def own-volumes #{"boxp891-b1-a" "boxp891-b1-b" "boxp891-b1-c"})

(defn drive-check
  "target: BackupTarget, read first; bvs: BackupVolumeList, read after it."
  [res target bvs]
  (let [deleted (get-in res [:cleanup :deleted_at])
        synced (get-in target [:status :lastSyncedAt])
        confirmed (and deleted synced (true? (get-in target [:status :available]))
                       (sequential? (:items bvs))
                       ;; 60 s for clocks and the relay's 30 s directory cache
                       (pos? (compare (Instant/parse synced)
                                      (.plus (Instant/parse deleted) (Duration/ofSeconds 60)))))]
    (cond (not confirmed) "unconfirmed"
          (some #(and (= target-name (get-in % [:spec :backupTargetName]))
                      (own-volumes (get-in % [:spec :volumeName])))
                (:items bvs)) "remains"
          :else "clean")))

(defn with-drive [res drive]
  (assoc res :drive drive
         :result (cond (or (= "failed" (:result res)) (= "remains" drive)) "failed"
                       (= "clean" drive) "ok"
                       :else "drive_unconfirmed")))

(defn exclusive?
  "No whole-BackupVolume deletion of others overlapped the run: every one seen at
  the start is still there, older than the run and not being deleted (a
  deletionTimestamp is never taken back)."
  [{:keys [at foreign_bvs]} bvs]
  (boolean
   (and at (sequential? foreign_bvs) (sequential? (:items bvs))
        (every? (fn [n]
                  (let [{:keys [creationTimestamp deletionTimestamp]}
                        (:metadata (first (filter #(= n (get-in % [:metadata :name])) (:items bvs))))]
                    (and creationTimestamp (nil? deletionTimestamp)
                         (neg? (compare (Instant/parse creationTimestamp) (Instant/parse at))))))
                foreign_bvs))))

(defn with-exclusive [res ok?]
  (cond-> (assoc res :exclusive ok?)
    (not ok?) (assoc :verdict "incomplete" :result "failed")))

(defn ready-before? [bvs backups]
  (boolean (every? #(and (sequential? (:items %))
                         (not-any? (fn [i] (get-in i [:metadata :deletionTimestamp])) (:items %)))
                   [bvs backups])))

(defn kubectl-json [& args]
  (let [r (apply p/shell {:out :string :continue true} "kubectl" "get" "-n" "longhorn-system" "-o" "json" args)]
    (when (zero? (:exit r)) (json/parse-string (:out r) true))))

(when (= *file* (System/getProperty "babashka.file"))
  (if (= "--before" (first *command-line-args*))
    (let [ok (ready-before? (kubectl-json "backupvolumes.longhorn.io") (kubectl-json "backups.longhorn.io"))]
      (println (if ok "ready" "not ready: a deletion is running or the lists are not readable"))
      (System/exit (if ok 0 1)))
    (let [res (json/parse-string (slurp (first *command-line-args*)) true)
          target (kubectl-json "backuptargets.longhorn.io" target-name)
          bvs (kubectl-json "backupvolumes.longhorn.io")
          out (-> (report res (engine-lines res))
                  (with-drive (drive-check res target bvs))
                  (with-exclusive (exclusive? res bvs)))]
      (println (json/generate-string out {:pretty true}))
      (System/exit (if (and (= "ok" (:result out)) (not= "incomplete" (:verdict out))) 0 1)))))
