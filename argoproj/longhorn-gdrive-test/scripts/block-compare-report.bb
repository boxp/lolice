#!/usr/bin/env bb
;; BOXP-926 (Obsidian Projects/longhorn-gdrive-test/block-size-compare-BOXP-926.md §2):
;; run by hand after the Job block-compare-1, outside the cluster (not in the
;; ConfigMap). Adds the number of new blocks the backup engine logged for each
;; trial. The Longhorn API does not carry it and the Job may not read the
;; engine's log; Loki keeps the line after the backups are deleted.
;; It also confirms the cleanup on Drive: the BackupTarget's lastSyncedAt (moved
;; only by a listing that succeeded, read with kubectl, read only) must be later
;; than the deletion, and none of our backup volumes may be listed after it.
;; And that nothing of ours is left in the cluster (kubectl, read only), PVs included:
;; the Job may not read PVs.
;; Run it at least 11 minutes (poll interval 10m) after the Job.
;; The API does not show a whole BackupVolume being deleted, so it also checks
;; that the others' backup volumes seen at the start are still there.
;;   bb block-compare-report.bb --before   (right before the merge: exit 0 only when
;;                                          no backup volume or backup of the target is being deleted)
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

(defn env [k] (System/getenv k))

(defn engine-lines
  "Engine lines from Loki, or nil when they cannot be read (then new_blocks stay
  unknown and the verdict is incomplete). The request carries the token, so on
  failure only the HTTP status or the exception class is printed, never the
  request or the exception itself."
  [{:keys [at end]}]
  (try
    (let [r (http/get (str (env "GRAFANA_URL") "/api/datasources/proxy/uid/" (env "LOKI_UID") "/loki/api/v1/query_range")
                      {:headers {"Authorization" (str "Bearer " (env "GRAFANA_SERVICE_ACCOUNT_TOKEN"))}
                       :query-params {"query" "{namespace=\"longhorn-system\"} |= \"new blocks\" |= \"boxp891-b1-\""
                                      "start" at "end" end "limit" "100"}
                       :throw false})]
      (if (= 200 (:status r))
        (vec (for [s (get-in (json/parse-string (:body r) true) [:data :result]) [_ line] (:values s)] line))
        (binding [*out* *err*] (println "engine log not read: HTTP" (:status r)) nil)))
    (catch Exception e
      (binding [*out* *err*] (println "engine log not read:" (.getName (class e))) nil))))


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

(def cluster-kinds
  "kubectl get arguments: every kind a volume of ours has objects of. Longhorn
  does not wait for the PV before its Volume is gone."
  (into [["persistentvolumes"]
         ["volumeattachments.storage.k8s.io"]
         ["persistentvolumeclaims" "-n" "longhorn-gdrive-test"]
         ["pods" "-n" "longhorn-gdrive-test"]]
        (for [k ["volumes" "engines" "replicas" "snapshots" "backups" "backupvolumes" "volumeattachments"]]
          [(str k ".longhorn.io") "-n" "longhorn-system"])))

(defn own-item? [{:keys [metadata spec status]}]
  (or (str/starts-with? (str (:name metadata)) "boxp891-b1-")
      ;; a backup without a BackupVolume: random name, empty status
      (str/starts-with? (str (:snapshotName spec)) "boxp891-b1-")
      (some own-volumes [(get-in metadata [:labels :backup-volume])
                         (:volume spec) (:volumeName spec) (:volumeName status)
                         (get-in spec [:source :persistentVolumeName]) (get-in spec [:claimRef :name])])))

(defn cluster-check
  "lists: kind -> kubectl list (nil when not readable). [state names-left]"
  [lists]
  (let [left (vec (for [k cluster-kinds, i (get-in lists [k :items]) :when (own-item? i)]
                    (str (first k) "/" (get-in i [:metadata :name]))))]
    [(cond (seq left) "remains"
           (every? #(sequential? (get-in lists [% :items])) cluster-kinds) "clean"
           :else "unconfirmed")
     left]))

(defn with-cluster [res [state left]]
  (assoc res :cluster state :cluster_left left
         :result (cond (= "remains" state) "failed"
                       (and (= "unconfirmed" state) (= "ok" (:result res))) "cluster_unconfirmed"
                       :else (:result res))))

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

(defn on-relay?
  "Not known to be on another target."
  [{:keys [metadata spec]}]
  (let [t (or (:backupTargetName spec) (get-in metadata [:labels :backup-target]))]
    (or (str/blank? t) (= target-name t))))

(defn ready-before? [bvs backups]
  (boolean (every? #(and (sequential? (:items %))
                         (not-any? (fn [i] (and (on-relay? i) (get-in i [:metadata :deletionTimestamp]))) (:items %)))
                   [bvs backups])))

(defn kubectl-json [& args]
  (let [r (apply p/shell {:out :string :continue true} "kubectl" "get" "-o" "json" args)]
    (when (zero? (:exit r)) (json/parse-string (:out r) true))))

(when (= *file* (System/getProperty "babashka.file"))
  (if (= "--before" (first *command-line-args*))
    (let [ok (ready-before? (kubectl-json "backupvolumes.longhorn.io" "-n" "longhorn-system")
                            (kubectl-json "backups.longhorn.io" "-n" "longhorn-system"))]
      (println (if ok "ready" "not ready: a deletion is running or the lists are not readable"))
      (System/exit (if ok 0 1)))
    (let [res (json/parse-string (slurp (first *command-line-args*)) true)
          target (kubectl-json "backuptargets.longhorn.io" target-name "-n" "longhorn-system")
          bvs (kubectl-json "backupvolumes.longhorn.io" "-n" "longhorn-system")
          lists (into {} (for [k cluster-kinds] [k (apply kubectl-json k)]))
          out (-> (report res (engine-lines res))
                  (with-drive (drive-check res target bvs))
                  (with-cluster (cluster-check lists))
                  (with-exclusive (exclusive? res bvs)))]
      (println (json/generate-string out {:pretty true}))
      (System/exit (if (and (= "ok" (:result out)) (not= "incomplete" (:verdict out))) 0 1)))))
