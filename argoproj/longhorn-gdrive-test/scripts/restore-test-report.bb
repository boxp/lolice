#!/usr/bin/env bb
;; BOXP-891 §9.5 (Obsidian Projects/longhorn-gdrive-test/capacity-test-BOXP-891.md):
;; run by hand after the Job restore-1 (11 minutes or more), outside the cluster
;; (not in the ConfigMap). Confirms T5: a BackupTarget can stay available=true
;; with the old list although listing the backups failed, and the Longhorn API
;; does not show when a sync ended. lastSyncedAt is the start time of a sync whose
;; listing succeeded (Longhorn v1.12.2), so the requested sync is identified by
;; the chain in requested-sync? (the periodic sync of the test target is off); a
;; failed or timed-out sync is an error line of longhorn-manager.
;; Reads only (kubectl get, Loki through Grafana).
;;   bb restore-test-report.bb RESULT.json   (GRAFANA_URL, GRAFANA_SERVICE_ACCOUNT_TOKEN,
;;                                            LOKI_UID = uid of the Grafana Loki datasource)
(ns restore-test-report
  (:require [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import (java.time Duration Instant)))

(def target-name "gdrive-test-891")
(def margin (Duration/ofSeconds 60)) ;; clocks of the nodes, delay of the log lines
(def settle (Duration/ofMinutes 11)) ;; a timer still running at 10 minutes would have replaced the request
(def reach (Duration/ofHours 24)) ;; a line before the sync only shows that the log file was there, it need not be close

;; ---------------------------------------------------------------- pure (tested)

(defn synced-at [o] (some-> (get-in o [:status :lastSyncedAt]) Instant/parse))
(defn sync-request-at [o] (some-> (get-in o [:spec :syncRequestedAt]) Instant/parse))
(defn requested-at [res] (some-> (get-in res [:stages :t5 :requested_at]) Instant/parse))

(defn window
  "Parts of the manager log to look at, or nil when a time is not known. :errors runs to
  the end of the observation: lastSyncedAt is cut to the second, so a timeout and the
  retry that succeeded can share it. :before and :after enclose the sync."
  [res {:keys [target bv now]}]
  (let [r (requested-at res)
        ends (map synced-at [target bv])]
    (when (and r now (every? some? ends))
      (let [start (.minus r margin)]
        {:errors [(str start) now]
         :before [(str (.minus r reach)) (str start)]
         :after [(str (.plus (last (sort ends)) margin)) now]}))))

(defn requested-sync?
  "The last sync of target and bv is the one the Job asked for at R: request near
  R -> started by the target -> handed to bv -> started by bv."
  [res {:keys [target bv now]}]
  (let [r (requested-at res)
        n (some-> now Instant/parse)
        [req started handed done] [(sync-request-at target) (synced-at target) (sync-request-at bv) (synced-at bv)]]
    (boolean
     (and r n req started handed done
          (= "0s" (get-in target [:spec :pollInterval]))
          (not (.isBefore n (.plus r settle)))
          (not (.isBefore n (.plus done margin)))
          (not (pos? (compare (.abs (Duration/between r req)) margin)))
          (not (.isBefore started req))
          (= started handed)
          (not (.isBefore done handed))))))

(defn observed?
  "The lines of every manager of the window have arrived: on each node one log file
  (one container, a restart writes another) has lines both before and after the sync
  (the lines of a file arrive in order). No error line
  says nothing without this."
  [{:keys [target bv nodes before after]}]
  (let [both (filter (set after) before)]
    (boolean
     (and (seq nodes)
          (every? #(contains? (set nodes) (get-in % [:status :ownerID])) [target bv])
          (every? (set (map first both)) nodes)))))

(defn sync-state
  "backup: b1's Backup, :missing, or nil (unreadable). errors: error lines of the
  window, nil when unreadable. nodes: all Longhorn nodes. before, after: [node log file] of
  the managers with lines in that part of the window. The last three nil when unreadable."
  [res {:keys [target bv backup errors] :as seen}]
  (let [r (requested-at res)]
    (cond (nil? r) "unconfirmed"
          (or (seq errors) (= :missing backup)
              ;; Longhorn deletes the CR of a backup that is not in the target; until then it stays Completed
              (some #(get-in % [:metadata :deletionTimestamp]) [target bv backup])
              (and (map? backup) (not= "Completed" (get-in backup [:status :state])))) "error"
          (and (requested-sync? res seen)
               (true? (get-in target [:status :available]))
               (map? backup) (some? errors)
               (observed? seen)) "confirmed"
          :else "unconfirmed")))

(defn report [res seen]
  (let [s (sync-state res seen)]
    (-> res
        (assoc-in [:stages :t5 :sync] s)
        (assoc-in [:stages :t5 :ok] (and (= "confirmed" s) (true? (get-in res [:stages :t5 :cluster_ok]))))
        (assoc :result (cond (or (not= "t5_unconfirmed" (:result res)) (= "error" s)) "failed"
                             (= "confirmed" s) "ok"
                             :else "t5_unconfirmed")))))

;; ---------------------------------------------------------------- io

(defn kubectl-json [& args]
  (let [r (apply p/shell {:out :string :continue true} "kubectl" "get" "-n" "longhorn-system" "-o" "json" args)]
    (when (zero? (:exit r)) (json/parse-string (:out r) true))))

(defn loki
  "data.result of a query, or nil when it could not be read."
  [path params]
  (try
    (let [r (http/get (str (System/getenv "GRAFANA_URL") "/api/datasources/proxy/uid/" (System/getenv "LOKI_UID") "/loki/api/v1/" path)
                      {:headers {"Authorization" (str "Bearer " (System/getenv "GRAFANA_SERVICE_ACCOUNT_TOKEN"))}
                       :query-params params})
          b (json/parse-string (:body r) true)]
      (when (= "success" (:status b)) (get-in b [:data :result])))
    (catch Exception _ nil)))

(def manager "{namespace=\"longhorn-system\",container=\"longhorn-manager\"}")

(defn error-lines [[start end] bv-name]
  (some->> (loki "query_range" {"query" (str manager " |= \"level=error\" |~ \"" target-name "|" bv-name "\"")
                                "start" start "end" end "limit" "100"})
           (mapcat :values)
           (mapv second)))

(defn manager-logs
  "#{[node filename]} with manager lines in (start, end], nil when unreadable or empty.
  filename (label of Loki) has the container ID."
  [[start end]]
  (let [secs (.getSeconds (Duration/between (Instant/parse start) (Instant/parse end)))]
    (when (pos? secs)
      (some->> (loki "query" {"query" (str "sum by (node,filename) (count_over_time(" manager "[" secs "s]))") "time" end})
               (map (juxt (comp :node :metric) (comp :filename :metric)))
               (filter #(every? some? %))
               set))))

(defn -main [file]
  (let [res (json/parse-string (slurp file) true)
        {:keys [b1 backup_volume]} (get-in res [:stages :t5])
        target (kubectl-json "backuptargets.longhorn.io" target-name)
        bv (when backup_volume (kubectl-json "backupvolumes.longhorn.io" backup_volume))
        backups (:items (kubectl-json "backups.longhorn.io"))
        nodes (some->> (kubectl-json "nodes.longhorn.io") :items (map #(get-in % [:metadata :name])) set)
        now (str (Instant/now))
        w (window res {:target target :bv bv :now now})
        before (when w (manager-logs (:before w)))
        after (when w (manager-logs (:after w)))
        ;; last: a line that arrived after this query must not vouch for it
        errors (when w (error-lines (:errors w) backup_volume))
        seen {:target target :bv bv :now now
              :backup (when (and b1 (sequential? backups))
                        (or (first (filter #(= b1 (get-in % [:metadata :name])) backups)) :missing))
              :errors errors :nodes nodes :before before :after after}
        out (report res seen)]
    (println (json/generate-string (assoc out :t5_window w :t5_errors (some-> errors count) :t5_log_observed (observed? seen)) {:pretty true}))
    (System/exit (if (= "ok" (:result out)) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main (first *command-line-args*)))
