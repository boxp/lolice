#!/usr/bin/env bb
;; BOXP-869 spec §4-4: one-shot isolated backup/restore test.
;; Longhorn API (longhorn-backend:9500) + namespaced k8s API only.
;; Only volumes / snapshots / PVs / PVCs whose names start with "boxp869-" are
;; ever created or touched (name-guard!). The default BackupTarget, production
;; volumes and existing Drive files are never addressed.
;; The result is written as JSON to /dev/termination-log (no hashes, tokens or
;; URL queries), so the runner can read it from the Pod status.
(ns backup-restore
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.security KeyStore)
           (java.security.cert CertificateFactory)
           (javax.net.ssl SSLContext TrustManagerFactory)
           (java.time Instant)))

(defn env [k default] (or (System/getenv k) default))

(def config
  {:longhorn (env "LONGHORN_API" "http://longhorn-backend.longhorn-system:9500")
   :k8s (env "K8S_API" "https://kubernetes.default.svc")
   :sa-dir (env "SA_DIR" "/var/run/secrets/kubernetes.io/serviceaccount")
   :namespace (env "NAMESPACE" "longhorn-gdrive-test")
   :target (env "BACKUP_TARGET" "gdrive-test")
   :relay (env "RELAY_DEPLOYMENT" "rclone-s3")
   :data-image (env "DATA_IMAGE" "busybox")
   :run-id (env "RUN_ID" "r3")
   :poll-ms (parse-long (env "POLL_MS" "5000"))
   :retry-ms (parse-long (env "RETRY_MS" "15000"))
   :result-file (env "RESULT_FILE" "/dev/termination-log")
   :mode (env "MODE" "test")
   :sync-check-ms (parse-long (env "SYNC_CHECK_MS" "30000"))
   :sync-wait-secs (parse-long (env "SYNC_WAIT_SECS" "600"))})

(def prefix "boxp869-")
(def size-bytes "1073741824")

;; ---------------------------------------------------------------- pure (tested)

(defn fail! [step & [extra]] (throw (ex-info (str "failed: " step) (merge {:step step} extra))))

(defn guard-name!
  "spec §4-4: never address a Longhorn/k8s object outside boxp869-*."
  [n]
  (if (and (string? n) (str/starts-with? n prefix) (re-matches #"[a-z0-9-]{9,63}" n))
    n
    (fail! "name_guard")))

(defn run-names
  "spec §4-4: every object of one run is boxp869-<run>-... (RUN_ID: 1-8 of [a-z0-9]),
  so leftovers of an earlier run never collide."
  [run-id]
  (when-not (and (string? run-id) (re-matches #"[a-z0-9]{1,8}" run-id)) (fail! "name_guard"))
  (let [p (str prefix run-id "-")]
    (into {} (for [[k suffix] {:src "src" :s1 "s1" :s2 "s2" :restore "restore"
                              :write-1 "write-1" :write-2 "write-2" :verify "verify"}]
               [k (guard-name! (str p suffix))]))))

(defn snapshot-ready?
  "spec §4-4-3: the snapshot CR exists and is readyToUse (webhook can see it)."
  [snap]
  (true? (:readyToUse snap)))

(defn safe-detail
  "spec §4-4: Longhorn's error message only, without ?query, only [A-Za-z0-9 _.:,/-<>\"],
  at most 200 chars. nil when empty."
  [msg]
  (let [d (-> (str msg) (str/split #"\?" 2) first (str/replace #"[^A-Za-z0-9 _.:,/<>\"-]" ""))
        d (subs d 0 (min 200 (count d)))]
    (when-not (str/blank? d) d)))

(def start-attempts 5)

(defn start-backup!
  "spec §4-4-3: call snapshotBackup; when rejected wait and call again, at most
  `start-attempts` calls. Before calling again, if the backup of that snapshot
  already exists, stop calling (never create a second backup of it).
  Fails with <step>_start + http + detail."
  [{:keys [call! exists? sleep! step]}]
  (loop [n 1]
    (let [r (call!)]
      (when-not (<= 200 (:status r) 299)
        (if (>= n start-attempts)
          (fail! (str step "_start") {:http (:status r) :detail (safe-detail (get-in r [:body :message]))})
          (do (sleep!)
              (when-not (exists?) (recur (inc n)))))))))

(defn parse-hashes
  "Lines between BEGIN-SHA / END-SHA of a data Pod log -> sorted vector of
  \"<sha256>  <file>\" (nil when the END marker is not there yet)."
  [log-text]
  (let [lines (str/split-lines (str log-text))
        body (->> lines (drop-while #(not= "BEGIN-SHA" (str/trim %))) rest)]
    (when (some #(= "END-SHA" (str/trim %)) body)
      (->> body
           (take-while #(not= "END-SHA" (str/trim %)))
           (map str/trim)
           (filter #(re-matches #"[0-9a-f]{64}\s+\S+" %))
           (map #(str/replace % #"\s+" "  "))
           sort
           vec))))

(defn ->long [x] (cond (number? x) (long x) (str/blank? (str x)) nil :else (parse-long (str x))))

(defn backup-for
  "The backup of snapshot `snap` on our target among Longhorn API backups."
  [backups snap target]
  (->> backups
       (filter #(and (= snap (:snapshotName %)) (= target (:backupTargetName %))))
       first))

(defn backup-state
  "Completed / Error / pending for one backup map (nil = not created yet)."
  [b]
  (cond (nil? b) :pending
        (= "Completed" (:state b)) :completed
        (#{"Error" "Unknown"} (:state b)) :error
        :else :pending))

(defn incremental?
  "spec §4-4-8: the 2nd backup sent less new data than the 1st."
  [b1 b2]
  (let [n1 (->long (:newlyUploadDataSize b1)) n2 (->long (:newlyUploadDataSize b2))]
    (boolean (and n1 n2 (pos? n1) (< n2 n1)))))

(defn restore-done?
  [v]
  (and (map? v) (false? (:restoreRequired v)) (= "detached" (:state v))))

(defn verdict
  "spec §4-4-8 / §4-6. -> {:result :step}"
  [{:keys [written restored b1 b2]}]
  (cond
    (or (empty? written) (not= written restored)) {:result "failed" :step "hash_mismatch"}
    (not (incremental? b1 b2)) {:result "failed" :step "not_incremental"}
    :else {:result "ok" :step "done"}))

(defn summary
  "Only the whitelisted, non-secret fields (spec §4-4)."
  [{:keys [result step http detail b1 b2 written restored relay-restarted? at]}]
  (cond-> {:result result
   :step step
   :backups (vec (for [b [b1 b2] :when b]
                   {:mode (:backupMode b) :newly (->long (:newlyUploadDataSize b)) :size (->long (:size b))}))
   :files (count written)
   :hash_match (boolean (and (seq written) (= written restored)))
   :restore_after_relay_restart (boolean relay-restarted?)
   :at at}
    http (assoc :http http)
    detail (assoc :detail (safe-detail detail))))

;; ---------------------------------------------------------------- io

(defn now [] (str (Instant/now)))
(defn log [& xs] (println (str (now) " " (str/join " " xs))) (flush))
(defn sleep! [] (Thread/sleep (long (:poll-ms config))))
(def names (delay (run-names (:run-id config))))

(defn wait-until
  "Poll f every poll-ms until it returns truthy, or fail with `step` after `secs`."
  [step secs f]
  (let [deadline (+ (System/currentTimeMillis) (* 1000 secs))]
    (loop []
      (or (f)
          (if (> (System/currentTimeMillis) deadline)
            (fail! step)
            (do (sleep!) (recur)))))))

(defn lh [method path & [body]]
  (let [r (http/request {:method method :uri (str (:longhorn config) path)
                         :headers {"Content-Type" "application/json" "Accept" "application/json"}
                         :body (when body (json/generate-string body))
                         :throw false})]
    {:status (:status r) :body (try (json/parse-string (:body r) true) (catch Exception _ nil))}))

(defn lh-ok! [step method path & [body]]
  (let [r (lh method path body)]
    (if (<= 200 (:status r) 299) (:body r) (fail! step {:http (:status r) :detail (safe-detail (get-in r [:body :message]))}))))

(def k8s-client
  (delay
    (let [cf (CertificateFactory/getInstance "X.509")
          certs (with-open [in (io/input-stream (str (:sa-dir config) "/ca.crt"))] (doall (.generateCertificates cf in)))
          ks (doto (KeyStore/getInstance (KeyStore/getDefaultType)) (.load nil nil))
          _ (doseq [[i c] (map-indexed vector certs)] (.setCertificateEntry ks (str "ca" i) c))
          tmf (doto (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm)) (.init ks))
          ctx (doto (SSLContext/getInstance "TLS") (.init nil (.getTrustManagers tmf) nil))]
      (http/client {:ssl-context ctx}))))

(defn k8s [method path & [body content-type]]
  (let [r (http/request {:client @k8s-client :method method :uri (str (:k8s config) path)
                         :headers {"Authorization" (str "Bearer " (str/trim (slurp (str (:sa-dir config) "/token"))))
                                   "Content-Type" (or content-type "application/json")
                                   "Accept" "application/json"}
                         :body (when body (json/generate-string body))
                         :throw false})]
    {:status (:status r) :raw (:body r) :body (try (json/parse-string (:body r) true) (catch Exception _ nil))}))

(defn ns-path [& parts] (str "/api/v1/namespaces/" (:namespace config) (apply str parts)))

;; ---------------------------------------------------------------- cleanup (spec §4-5-1, pure)

(defn cleanup-backup-volumes
  "Backup volumes of the test target only. A gdrive-test backup volume outside
  boxp869-* is a name_guard failure (nothing is deleted). default is never selected."
  [bvs target]
  (->> bvs
       (filter #(= target (:backupTargetName %)))
       (mapv #(guard-name! (:name %)))
       sort vec))

(defn cleanup-volumes [vols]
  (->> vols (map :name) (filter #(and (string? %) (str/starts-with? % prefix) (re-matches #"[a-z0-9-]{9,63}" %)))
       sort vec))

(defn cleanup-pods [pods]
  (->> pods
       (filter #(= "boxp869-data" (get-in % [:metadata :labels :app])))
       (map #(get-in % [:metadata :name]))
       (filter #(and (string? %) (str/starts-with? % prefix)))
       sort vec))

(defn pod-list-items
  "Spec §4-5-1 step 1: only a 200 response whose items is an array is a pod list.
  Anything else (403/500/unparsable) is failed/pod_list, never an empty list."
  [resp]
  (let [items (get-in resp [:body :items])]
    (if (and (= 200 (:status resp)) (sequential? items))
      (vec items)
      (fail! "pod_list" {:http (:status resp)}))))

(defn remote-empty? [bvs target] (not-any? #(= target (:backupTargetName %)) bvs))

(defn- inst [s] (try (java.time.Instant/parse s) (catch Exception _ nil)))

(defn sync-done?
  "Spec §4-5-1 step 4 (c): the BackupTarget CR shows a sync request newer than
  `prev` (spec.syncRequestedAt read before our request) that Longhorn finished
  (status.lastSyncedAt >= spec.syncRequestedAt; v1.12.2 only advances it after the
  remote listing and BackupVolume CR reconcile succeeded) and the target is
  available. Only Longhorn-side timestamps are compared."
  [bt prev]
  (let [req (inst (get-in bt [:spec :syncRequestedAt]))
        synced (inst (get-in bt [:status :lastSyncedAt]))
        p (when prev (inst prev))]
    (boolean (and req synced
                  (or (nil? prev) (and p (.isAfter req p)))
                  (not (.isBefore synced req))
                  (true? (get-in bt [:status :available]))))))

(defn cleanup-summary [st]
  {:result (:result st) :step (:step st)
   :pods (count (:pods st)) :backup_volumes (count (:backup-volumes st)) :volumes (count (:volumes st))
   :remote_empty (true? (:remote-empty? st))})

;; ---------------------------------------------------------------- steps

(defn wait-target! []
  (log "wait backup target" (:target config))
  (wait-until "relay_not_ready" 900
              #(let [r (lh :get (str "/v1/backuptargets/" (:target config)))]
                 (true? (get-in r [:body :available])))))

(defn wait-volume [n pred step secs]
  (guard-name! n)
  (wait-until step secs #(let [r (lh :get (str "/v1/volumes/" n))] (when (pred (:body r)) (:body r)))))

(defn create-volume! [n extra]
  (guard-name! n)
  (log "create volume" n)
  (lh-ok! "volume_create" :post "/v1/volumes"
          (merge {:name n :size size-bytes :numberOfReplicas 1 :accessMode "rwo" :frontend "blockdev"
                  :dataEngine "v1" :backupTargetName (:target config)}
                 extra)))

(defn expose-volume! [n]
  (guard-name! n)
  (lh-ok! "pv_create" :post (str "/v1/volumes/" n "?action=pvCreate") {:pvName n :fsType "ext4"})
  (lh-ok! "pvc_create" :post (str "/v1/volumes/" n "?action=pvcCreate") {:namespace (:namespace config) :pvcName n})
  (wait-until "pvc_bind" 300 #(= "Bound" (get-in (k8s :get (ns-path "/persistentvolumeclaims/" n)) [:body :status :phase]))))

(defn data-pod [pod-name pvc script read-only?]
  {:apiVersion "v1" :kind "Pod"
   :metadata {:name (guard-name! pod-name) :labels {:app "boxp869-data"}}
   :spec {:restartPolicy "Never"
          :automountServiceAccountToken false
          :securityContext {:runAsNonRoot true :runAsUser 65532 :runAsGroup 65532 :fsGroup 65532
                            :seccompProfile {:type "RuntimeDefault"}}
          :containers [{:name "data" :image (:data-image config)
                        :command ["sh" "-c" script]
                        :resources {:requests {:cpu "10m" :memory "16Mi"} :limits {:memory "64Mi"}}
                        :securityContext {:allowPrivilegeEscalation false :readOnlyRootFilesystem true
                                          :capabilities {:drop ["ALL"]}}
                        :volumeMounts [{:name "data" :mountPath "/data" :readOnly read-only?}]}]
          :volumes [{:name "data" :persistentVolumeClaim {:claimName (guard-name! pvc) :readOnly read-only?}}]}})

(def hash-cmd "cd /data && echo BEGIN-SHA && sha256sum *.bin && echo END-SHA")

(defn write-script [file mib]
  (str "set -e; head -c " (* mib 1024 1024) " /dev/urandom > /data/" file "; sync; " hash-cmd "; sleep 3600"))

(defn run-pod-until-hashes! [pod-name pvc script read-only? step]
  (log "pod" pod-name)
  (let [r (k8s :post (ns-path "/pods") (data-pod pod-name pvc script read-only?))]
    (when-not (<= 200 (:status r) 299) (fail! step {:http (:status r)})))
  (wait-until step 900
              #(let [phase (get-in (k8s :get (ns-path "/pods/" pod-name)) [:body :status :phase])]
                 (when (= "Failed" phase) (fail! step))
                 (parse-hashes (:raw (k8s :get (ns-path "/pods/" pod-name "/log")))))))

(defn delete-pod! [pod-name]
  (guard-name! pod-name)
  (k8s :delete (ns-path "/pods/" pod-name))
  (wait-until "pod_delete" 300 #(= 404 (:status (k8s :get (ns-path "/pods/" pod-name))))))

(defn backups-of-src []
  (let [src (:src @names)
        r (lh :post (str "/v1/backupvolumes/" src "?action=backupListByVolume") {:name src})]
    (get-in r [:body :data])))

(defn snapshot-and-backup! [snap step snap-step]
  (guard-name! snap)
  (log "snapshot+backup" snap)
  (let [src (:src @names)
        vol-action (fn [action body] (lh :post (str "/v1/volumes/" src "?action=" action) body))]
    (lh-ok! (str step "_snapshot") :post (str "/v1/volumes/" src "?action=snapshotCreate") {:name snap})
    (wait-until (str snap-step "_timeout") 300
                #(let [r (vol-action "snapshotCRGet" {:name snap})]
                   (and (<= 200 (:status r) 299) (snapshot-ready? (:body r)))))
    (start-backup! {:call! #(vol-action "snapshotBackup" {:name snap})
                    :exists? #(some? (backup-for (backups-of-src) snap (:target config)))
                    :sleep! #(Thread/sleep (long (:retry-ms config)))
                    :step step}))
  (wait-until (str step "_timeout") 1800
              #(let [b (backup-for (backups-of-src) snap (:target config))]
                 (case (backup-state b)
                   :completed b
                   :error (fail! (str step "_error"))
                   nil))))

(defn restart-relay! []
  (let [path (str "/apis/apps/v1/namespaces/" (:namespace config) "/deployments/" (:relay config))
        before (get-in (k8s :get path) [:body :metadata :generation])
        r (k8s :patch path {:spec {:template {:metadata {:annotations {:boxp869/restartedAt (now)}}}}}
               "application/strategic-merge-patch+json")]
    (log "restart relay")
    (when-not (<= 200 (:status r) 299) (fail! "relay_restart" {:http (:status r)}))
    (wait-until "relay_restart" 600
                #(let [d (:body (k8s :get path)) s (:status d)]
                   (and (> (get-in d [:metadata :generation] 0) (or before 0))
                        (>= (:observedGeneration s 0) (get-in d [:metadata :generation] 0))
                        (= 1 (:updatedReplicas s)) (= 1 (:readyReplicas s)) (= 1 (:replicas s)))))
    (wait-target!)
    true))

(defn run! []
  (let [state (atom {:at (now)})]
    (try
      (wait-target!)
      (let [{:keys [src restore write-1 write-2 verify s1 s2]} @names]
      (create-volume! src {})
      (wait-volume src #(= "detached" (:state %)) "volume_create" 300)
      (expose-volume! src)
      (run-pod-until-hashes! write-1 src (write-script "a.bin" 32) false "write_1")
      (swap! state assoc :b1 (snapshot-and-backup! s1 "backup_1" "snapshot_1"))
      (delete-pod! write-1)
      (let [h (run-pod-until-hashes! write-2 src (write-script "b.bin" 8) false "write_2")]
        (swap! state assoc :written h))
      (swap! state assoc :b2 (snapshot-and-backup! s2 "backup_2" "snapshot_2"))
      (delete-pod! write-2)
      (swap! state assoc :relay-restarted? (restart-relay!))
      (create-volume! restore {:fromBackup (or (:url (:b2 @state)) (fail! "backup_url"))})
      (wait-volume restore restore-done? "restore_timeout" 1800)
      (expose-volume! restore)
      (swap! state assoc :restored
             (run-pod-until-hashes! verify restore (str hash-cmd "; sleep 5") true "verify"))
      (merge @state (verdict @state)))
      (catch clojure.lang.ExceptionInfo e
        (merge @state (select-keys (ex-data e) [:http :detail])
               {:result "failed" :step (or (:step (ex-data e)) "error")}))
      (catch Exception _
        (merge @state {:result "failed" :step "error"})))))

;; ---------------------------------------------------------------- cleanup steps (spec §4-5-1)

(defn lh-list [step path] (:data (lh-ok! step :get path)))

(defn- target-cr [target]
  (try (let [r (k8s :get (str "/apis/longhorn.io/v1beta2/namespaces/longhorn-system/backuptargets/" target))]
         (when (= 200 (:status r)) (:body r)))
       (catch Exception _ nil)))

(defn confirmed-empty!
  "Spec §4-5-1 step 4: (a) read spec.syncRequestedAt, (b) request a sync, (c) wait
  until that sync finished (sync-done?), (d) only then require no gdrive-test
  backup volume."
  [target]
  ;; P must come from a readable CR (a 403/unreadable CR is not "no request yet").
  (let [prev (get-in (wait-until "target_sync_timeout" (:sync-wait-secs config) #(target-cr target))
                     [:spec :syncRequestedAt])]
    (lh-ok! "target_sync" :post (str "/v1/backuptargets/" target "?action=backupTargetSync") {:syncBackupTarget true})
    (wait-until "target_sync_timeout" (:sync-wait-secs config) #(sync-done? (target-cr target) prev))
    (when-not (remote-empty? (lh-list "backup_volume_list" "/v1/backupvolumes") target)
      (fail! "remote_not_empty"))))

(defn cleanup-run! []
  (let [st (atom {})
        target (:target config)]
    (try
      (let [pods (cleanup-pods (pod-list-items (k8s :get (ns-path "/pods?labelSelector=app%3Dboxp869-data"))))]
        (doseq [p pods] (log "delete pod" p) (delete-pod! p))
        (swap! st assoc :pods pods))
      (let [bvs (cleanup-backup-volumes (lh-list "backup_volume_list" "/v1/backupvolumes") target)]
        (doseq [b bvs]
          (log "delete backup volume" b)
          (lh-ok! "backup_volume_delete" :delete (str "/v1/backupvolumes/" (guard-name! b))))
        (wait-until "backup_volume_delete" 900
                    #(let [r (lh :get "/v1/backupvolumes")]
                       (and (= 200 (:status r))
                            (not-any? (set bvs) (map :name (get-in r [:body :data]))))))
        (swap! st assoc :backup-volumes bvs))
      (let [vols (cleanup-volumes (lh-list "volume_list" "/v1/volumes"))]
        (doseq [v vols]
          (log "delete volume" v)
          (lh-ok! "volume_delete" :delete (str "/v1/volumes/" (guard-name! v))))
        (wait-until "volume_delete" 300
                    #(every? (fn [v] (and (= 404 (:status (lh :get (str "/v1/volumes/" v))))
                                          (= 404 (:status (k8s :get (ns-path "/persistentvolumeclaims/" v))))))
                             vols))
        (swap! st assoc :volumes vols))
      (confirmed-empty! target)
      (dotimes [_ 6]
        (Thread/sleep (long (:sync-check-ms config)))
        (when-not (true? (:available (lh-ok! "target_sync" :get (str "/v1/backuptargets/" target))))
          (fail! "target_unavailable"))
        (when-not (remote-empty? (lh-list "backup_volume_list" "/v1/backupvolumes") target)
          (fail! "remote_not_empty")))
      (confirmed-empty! target)
      (swap! st assoc :remote-empty? true)
      (merge @st {:result "ok" :step "done"})
      (catch clojure.lang.ExceptionInfo e
        (merge @st {:result "failed" :step (or (:step (ex-data e)) "error")}
               (when (= "remote_not_empty" (:step (ex-data e))) {:remote-empty? false})))
      (catch Exception _ (merge @st {:result "failed" :step "error"})))))

(defn -main []
  (let [res (if (= "cleanup" (:mode config)) (cleanup-summary (cleanup-run!)) (summary (run!)))
        out (json/generate-string res)]
    (log "RESULT" out)
    (try (spit (:result-file config) out) (catch Exception _ nil))
    (System/exit (if (= "ok" (:result res)) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
