#!/usr/bin/env bb
;; BOXP-891 §9 (Obsidian Projects/longhorn-gdrive-test/capacity-test-BOXP-891.md):
;; one-shot capacity test of Longhorn -> rclone serve s3 -> Google Drive with
;; 30GiB of synthetic data. Stages in this order: T1 full backup, T2 incremental
;; backup + delete of the oldest backup, T3 restore after a relay restart,
;; T5 target resync, T4 relay outage during a backup + restore of the next one.
;; Longhorn API (longhorn-backend:9500) + namespaced k8s API only.
;; Only volumes / snapshots / PVs / PVCs / Pods named "boxp891-<run>-..." and the
;; backups of our own src volume on our own target are ever created or deleted
;; (name-guard!). The default BackupTarget, production volumes and other Drive
;; files are never addressed.
;; The result is written as JSON to /dev/termination-log (no hashes, tokens or
;; URL queries), so the runner can read it from the Pod status.
(ns capacity-test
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
   :target (env "BACKUP_TARGET" "gdrive-test-891")
   :relay (env "RELAY_DEPLOYMENT" "rclone-s3")
   :relay-label (env "RELAY_LABEL" "app=boxp891-rclone-s3")
   :data-image (env "DATA_IMAGE" "busybox")
   :run-id (env "RUN_ID" "c1")
   :poll-ms (parse-long (env "POLL_MS" "15000"))
   :retry-ms (parse-long (env "RETRY_MS" "15000"))
   :outage-secs (parse-long (env "OUTAGE_SECS" "300"))
   :result-file (env "RESULT_FILE" "/dev/termination-log")})

(def prefix "boxp891-")
(def gib 1073741824)
(def block-bytes (* 2 1024 1024)) ;; default-backup-block-size = 2 (MiB)
(def volume-bytes (str (* 36 gib)))

;; ---------------------------------------------------------------- pure (tested)

(defn fail! [step & [extra]] (throw (ex-info (str "failed: " step) (merge {:step step} extra))))

(defn guard-name!
  "§9.1-4: never address a Longhorn/k8s object outside boxp891-*."
  [n]
  (if (and (string? n) (str/starts-with? n prefix) (re-matches #"[a-z0-9-]{9,63}" n))
    n
    (fail! "name_guard")))

(defn run-names
  "Every object of one run is boxp891-<run>-... (RUN_ID: 1-8 of [a-z0-9])."
  [run-id]
  (when-not (and (string? run-id) (re-matches #"[a-z0-9]{1,8}" run-id)) (fail! "name_guard"))
  (let [p (str prefix run-id "-")]
    (into {} (for [k [:src :restore :restore4 :s1 :s2 :s3 :s4
                      :write-1 :write-2 :write-4 :verify :verify4]]
               [k (guard-name! (str p (name k)))]))))

(defn ->long [x] (cond (number? x) (long x) (str/blank? (str x)) nil :else (parse-long (str x))))

(defn blocks-per-sec
  "§9.2: bytes / 2MiB / seconds, 2 decimals. nil when unknown."
  [bytes secs]
  (let [b (->long bytes)]
    (when (and b secs (pos? secs))
      (/ (Math/round (* 100.0 (/ (/ b (double block-bytes)) secs))) 100.0))))

(defn speed-ok? [bps] (boolean (and bps (>= bps 1.0))))

(defn t2-incremental?
  "§9.2 T2: b2 sent 8..12GiB of new data and less than b1."
  [b1 b2]
  (let [n1 (->long (:newlyUploadDataSize b1)) n2 (->long (:newlyUploadDataSize b2))]
    (boolean (and n1 n2 (< n2 n1) (<= (* 8 gib) n2 (* 12 gib))))))

(defn gc-decreased? [before after]
  (let [b (->long before) a (->long after)]
    (boolean (and b a (< a b)))))

(defn rate-limit-count
  "§9.2: relay log lines that report HTTP 403/429 from Google."
  [log-text]
  (->> (str/split-lines (str log-text))
       (filter #(re-find #"Error 403|Error 429|[Rr]ate ?[Ll]imit|quotaExceeded" %))
       count))

(defn safe-detail
  "Longhorn's error message only, without ?query, only [A-Za-z0-9 _.:,/-<>\"],
  at most 200 chars. nil when empty."
  [msg]
  (let [d (-> (str msg) (str/split #"\?" 2) first (str/replace #"[^A-Za-z0-9 _.:,/<>\"-]" ""))
        d (subs d 0 (min 200 (count d)))]
    (when-not (str/blank? d) d)))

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

(defn backup-for [backups snap target]
  (->> backups (filter #(and (= snap (:snapshotName %)) (= target (:backupTargetName %)))) first))

(defn backup-state [b]
  (cond (nil? b) :pending
        (= "Completed" (:state b)) :completed
        (#{"Error" "Unknown"} (:state b)) :error
        :else :pending))

(defn restore-done? [v]
  (and (map? v) (false? (:restoreRequired v)) (= "detached" (:state v))))

(defn interrupted?
  "§9.2 T4: b3 was listed and had not ended when the relay Pods were gone."
  [b3-at-stop]
  (and (some? b3-at-stop) (= :pending (backup-state b3-at-stop))))

(defn t4-verdict
  "§9.2 T4: b3 still running at relay stop, b3 ended (Error or Completed),
  b4 Completed, restore of b4 matches."
  [{:keys [b3-at-stop b3-state b4-state hash-match]}]
  (let [intr (interrupted? b3-at-stop)]
    {:ok (boolean (and intr (#{:error :completed} b3-state) (= :completed b4-state) hash-match))
     :interrupted intr :b3_at_stop (some-> b3-at-stop :state str)
     :b3 (some-> b3-state name) :b4 (some-> b4-state name) :hash_match (boolean hash-match)}))

(defn t2-ok?
  "§9.2 T2: incremental, speed and dataStored decrease after deleting b1."
  [{:keys [incremental speed-ok gc]}]
  (boolean (and incremental speed-ok gc)))

(def stage-orders
  "§9.2: the writer Pod keeps the volume attached until snapshot and backup end."
  {:t1 [:write :snapshot :backup :delete-writer]
   :t2 [:write :snapshot :backup :delete-writer]
   :t4 [:write :snapshot-b3 :backup-b3 :relay-stop :relay-start :snapshot-b4 :backup-b4 :delete-writer]})

(defn stage-order [k] (get stage-orders k))

(defn run-order!
  "Run the steps of stage k in stage-order, each from step-fns."
  [k step-fns]
  (doseq [s (stage-order k)]
    ((or (get step-fns s) (fail! "stage_order")))))

(defn overall [stages]
  (if (every? #(true? (get-in stages [% :ok])) [:t1 :t2 :t3 :t5 :t4]) "ok" "failed"))

(def start-attempts 5)

(defn start-backup!
  "Call snapshotBackup; when rejected wait and call again, at most `start-attempts`
  calls. Before calling again, if the backup of that snapshot already exists,
  stop calling (never create a second backup of it)."
  [{:keys [call! exists? sleep! step]}]
  (loop [n 1]
    (let [r (call!)]
      (when-not (<= 200 (:status r) 299)
        (if (>= n start-attempts)
          (fail! (str step "_start") {:http (:status r) :detail (safe-detail (get-in r [:body :message]))})
          (do (sleep!)
              (when-not (exists?) (recur (inc n)))))))))

;; ---------------------------------------------------------------- io

(defn now [] (str (Instant/now)))
(defn now-ms [] (System/currentTimeMillis))
(defn secs-since [t0] (/ (- (now-ms) t0) 1000.0))
(defn log [& xs] (println (str (now) " " (str/join " " xs))) (flush))
(defn sleep! [] (Thread/sleep (long (:poll-ms config))))
(def names (delay (run-names (:run-id config))))

(defn wait-until
  "Poll f every poll-ms until it returns truthy, or fail with `step` after `secs`."
  [step secs f]
  (let [deadline (+ (now-ms) (* 1000 secs))]
    (loop []
      (or (f)
          (if (> (now-ms) deadline)
            (fail! step)
            (do (sleep!) (recur)))))))

(defn lh [method path & [body]]
  (let [r (http/request {:method method :uri (str (:longhorn config) path)
                         :headers {"Content-Type" "application/json" "Accept" "application/json"}
                         :body (when body (json/generate-string body))
                         :timeout 120000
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
                         :timeout 120000
                         :throw false})]
    {:status (:status r) :raw (:body r) :body (try (json/parse-string (:body r) true) (catch Exception _ nil))}))

(defn ns-path [& parts] (str "/api/v1/namespaces/" (:namespace config) (apply str parts)))

;; ---------------------------------------------------------------- relay

(defn relay-pods []
  (->> (get-in (k8s :get (ns-path "/pods?labelSelector=" (:relay-label config))) [:body :items])
       (remove #(get-in % [:metadata :deletionTimestamp]))))

(defn relay-ready-pod
  "Name of the one Ready relay Pod, or nil."
  []
  (let [ps (relay-pods)]
    (when (= 1 (count ps))
      (let [p (first ps)]
        (when (some #(and (= "Ready" (:type %)) (= "True" (:status %))) (get-in p [:status :conditions]))
          (get-in p [:metadata :name]))))))

(defn relay-rate-limits
  "{:pod :count} for the current relay Pod (its earlier Pods are not counted)."
  []
  (when-let [pod (relay-ready-pod)]
    {:pod pod :count (rate-limit-count (:raw (k8s :get (ns-path "/pods/" pod "/log"))))}))

(defn rate-limit-delta [before after]
  (cond (nil? after) nil
        (= (:pod before) (:pod after)) (- (:count after) (:count before))
        :else (:count after)))

(defn wait-target! [secs]
  (log "wait backup target" (:target config))
  (wait-until "relay_not_ready" secs
              #(true? (:available (:body (lh :get (str "/v1/backuptargets/" (:target config))))))))

(defn restart-relay!
  "§9.2 T3: delete the relay Pod; the Deployment creates a new one."
  []
  (let [old (or (relay-ready-pod) (fail! "relay_restart"))]
    (log "restart relay" old)
    (k8s :delete (ns-path "/pods/" old))
    (wait-until "relay_restart" 900 #(let [p (relay-ready-pod)] (and p (not= p old))))
    (wait-target! 900)))

(defn scale-relay! [n]
  (let [path (str "/apis/apps/v1/namespaces/" (:namespace config) "/deployments/" (:relay config) "/scale")
        r (k8s :patch path {:spec {:replicas n}} "application/merge-patch+json")]
    (log "scale relay" n)
    (when-not (<= 200 (:status r) 299) (fail! "relay_scale" {:http (:status r)}))))

;; ---------------------------------------------------------------- volumes / pods

(defn wait-volume [n pred step secs]
  (guard-name! n)
  (wait-until step secs #(let [r (lh :get (str "/v1/volumes/" n))] (when (pred (:body r)) (:body r)))))

(defn create-volume! [n extra]
  (guard-name! n)
  (log "create volume" n)
  (lh-ok! "volume_create" :post "/v1/volumes"
          (merge {:name n :size volume-bytes :numberOfReplicas 1 :accessMode "rwo" :frontend "blockdev"
                  :dataEngine "v1" :backupTargetName (:target config)}
                 extra)))

(defn expose-volume! [n]
  (guard-name! n)
  (lh-ok! "pv_create" :post (str "/v1/volumes/" n "?action=pvCreate") {:pvName n :fsType "ext4"})
  (lh-ok! "pvc_create" :post (str "/v1/volumes/" n "?action=pvcCreate") {:namespace (:namespace config) :pvcName n})
  (wait-until "pvc_bind" 600 #(= "Bound" (get-in (k8s :get (ns-path "/persistentvolumeclaims/" n)) [:body :status :phase]))))

(defn data-pod [pod-name pvc script read-only?]
  {:apiVersion "v1" :kind "Pod"
   :metadata {:name (guard-name! pod-name) :labels {:app "boxp891-data"}}
   :spec {:restartPolicy "Never"
          :automountServiceAccountToken false
          :securityContext {:runAsNonRoot true :runAsUser 65532 :runAsGroup 65532 :fsGroup 65532
                            :seccompProfile {:type "RuntimeDefault"}}
          :containers [{:name "data" :image (:data-image config)
                        :command ["sh" "-c" script]
                        :resources {:requests {:cpu "100m" :memory "32Mi"} :limits {:memory "256Mi"}}
                        :securityContext {:allowPrivilegeEscalation false :readOnlyRootFilesystem true
                                          :capabilities {:drop ["ALL"]}}
                        :volumeMounts [{:name "data" :mountPath "/data" :readOnly read-only?}]}]
          :volumes [{:name "data" :persistentVolumeClaim {:claimName (guard-name! pvc) :readOnly read-only?}}]}})

(def hash-cmd "cd /data && echo BEGIN-SHA && sha256sum *.bin && echo END-SHA")
;; the writer Pod holds the volume attached until the stage deletes it (§9.2).
(def hold "; sleep 86400")

;; §9.2: 1GiB x 30 files (f01..f30); T2 overwrites f01..f10 in place (<> opens
;; without truncating); T4 adds g01, g02 (1GiB each).
(def write-1-script
  (str "set -e; for i in $(seq -w 1 30); do head -c " gib " /dev/urandom > /data/f$i.bin; done; sync; " hash-cmd hold))
(def write-2-script
  (str "set -e; for i in $(seq -w 1 10); do head -c " gib " /dev/urandom 1<> /data/f$i.bin; done; sync; " hash-cmd hold))
(def write-4-script
  (str "set -e; for i in 01 02; do head -c " gib " /dev/urandom > /data/g$i.bin; done; sync; " hash-cmd hold))

(defn run-pod-until-hashes! [pod-name pvc script read-only? step]
  (log "pod" pod-name)
  (let [r (k8s :post (ns-path "/pods") (data-pod pod-name pvc script read-only?))]
    (when-not (<= 200 (:status r) 299) (fail! step {:http (:status r)})))
  (wait-until step 7200
              #(let [phase (get-in (k8s :get (ns-path "/pods/" pod-name)) [:body :status :phase])]
                 (when (= "Failed" phase) (fail! step))
                 (parse-hashes (:raw (k8s :get (ns-path "/pods/" pod-name "/log")))))))

(defn delete-pod! [pod-name]
  (guard-name! pod-name)
  (k8s :delete (ns-path "/pods/" pod-name))
  (wait-until "pod_delete" 600 #(= 404 (:status (k8s :get (ns-path "/pods/" pod-name))))))

;; ---------------------------------------------------------------- backups

(defn backups-of-src []
  (let [src (:src @names)
        r (lh :post (str "/v1/backupvolumes/" src "?action=backupListByVolume") {:name src})]
    (get-in r [:body :data])))

(defn src-backup-volume
  "Our backup volume (volumeName = src, our target), or nil."
  []
  (->> (get-in (lh :get "/v1/backupvolumes") [:body :data])
       (filter #(and (= (:src @names) (:volumeName %)) (= (:target config) (:backupTargetName %))))
       first))

(defn snapshot! [snap step]
  (guard-name! snap)
  (let [src (:src @names)]
    (lh-ok! (str step "_snapshot") :post (str "/v1/volumes/" src "?action=snapshotCreate") {:name snap})
    (wait-until (str step "_snapshot_timeout") 600
                #(let [r (lh :post (str "/v1/volumes/" src "?action=snapshotCRGet") {:name snap})]
                   (and (<= 200 (:status r) 299) (true? (:readyToUse (:body r))))))))

(defn start-backup-of! [snap step]
  (let [src (:src @names)]
    (log "backup" snap)
    (start-backup! {:call! #(lh :post (str "/v1/volumes/" src "?action=snapshotBackup") {:name snap})
                    :exists? #(some? (backup-for (backups-of-src) snap (:target config)))
                    :sleep! #(Thread/sleep (long (:retry-ms config)))
                    :step step})))

(defn wait-backup-end
  "Completed backup map, or {:state-kw :error}; fails with <step>_timeout."
  [snap step secs]
  (wait-until (str step "_timeout") secs
              #(let [b (backup-for (backups-of-src) snap (:target config))]
                 (case (backup-state b)
                   :completed b
                   :error (assoc b :error? true)
                   nil))))

(defn timed-backup!
  "backup of an existing snapshot; -> {:backup b :secs s}; fails with <step>_error."
  [snap step secs]
  (let [t0 (now-ms)]
    (start-backup-of! snap step)
    (let [b (wait-backup-end snap step secs)]
      (when (:error? b) (fail! (str step "_error") {:detail (safe-detail (:error b))}))
      {:backup b :secs (secs-since t0)})))

(defn delete-backup! [b]
  ;; name-guard: only a backup of our own src volume on our own target.
  (when-not (and (= (:src @names) (:volumeName b)) (= (:target config) (:backupTargetName b))) (fail! "name_guard"))
  (let [bv (or (src-backup-volume) (fail! "backup_volume_missing"))]
    (log "delete backup" (:name b))
    (lh-ok! "backup_delete" :post (str "/v1/backupvolumes/" (:name bv) "?action=backupDelete") {:name (:name b)})))

(defn data-stored []
  (some-> (src-backup-volume) :dataStored ->long))

(defn timed-restore! [vol b pod hashes-expected step]
  (let [t0 (now-ms)]
    (create-volume! vol {:fromBackup (or (:url b) (fail! (str step "_backup_url")))})
    (wait-volume vol restore-done? (str step "_restore_timeout") 21600)
    (let [secs (secs-since t0)]
      (expose-volume! vol)
      (let [h (run-pod-until-hashes! pod vol (str hash-cmd "; sleep 5") true (str step "_verify"))]
        {:secs secs :hash-match (and (seq hashes-expected) (= hashes-expected h)) :files (count h)}))))

;; ---------------------------------------------------------------- stages

(defn stage-speed [bytes secs]
  (let [bps (blocks-per-sec bytes secs)]
    {:blocks_per_sec bps :secs (Math/round (double secs)) :bytes (->long bytes)}))

(defn t1! [st]
  (let [{:keys [src write-1 s1]} @names
        rl0 (relay-rate-limits)
        r (atom nil)]
    (create-volume! src {})
    (wait-volume src #(= "detached" (:state %)) "volume_create" 600)
    (expose-volume! src)
    (run-order! :t1 {:write #(swap! st assoc :hashes-1 (run-pod-until-hashes! write-1 src write-1-script false "t1_write"))
                     :snapshot #(snapshot! s1 "t1_backup")
                     :backup #(reset! r (timed-backup! s1 "t1_backup" 21600))
                     :delete-writer #(delete-pod! write-1)})
    (let [{:keys [backup secs]} @r
          sp (stage-speed (:newlyUploadDataSize backup) secs)]
      (swap! st assoc :b1 backup)
      (swap! st assoc-in [:stages :t1]
             (assoc sp :ok (speed-ok? (:blocks_per_sec sp)) :files (count (:hashes-1 @st))
                    :rate_limit (rate-limit-delta rl0 (relay-rate-limits)))))))

(defn t2! [st]
  (let [{:keys [src write-2 s2]} @names
        rl0 (relay-rate-limits)
        r (atom nil)]
    (run-order! :t2 {:write #(swap! st assoc :hashes-2 (run-pod-until-hashes! write-2 src write-2-script false "t2_write"))
                     :snapshot #(snapshot! s2 "t2_backup")
                     :backup #(reset! r (timed-backup! s2 "t2_backup" 21600))
                     :delete-writer #(delete-pod! write-2)})
    (let [{:keys [backup secs]} @r
          _ (swap! st assoc :b2 backup)
          inc? (t2-incremental? (:b1 @st) backup)
          before (data-stored)
          _ (delete-backup! (:b1 @st))
          after (try (wait-until "t2_gc" 1800
                                 #(let [d (data-stored)]
                                    (lh :post (str "/v1/backupvolumes/" (:name (src-backup-volume)) "?action=backupVolumeSync") {:syncBackupVolume true})
                                    (when (gc-decreased? before d) d)))
                     (catch clojure.lang.ExceptionInfo _ (data-stored)))
          gc? (gc-decreased? before after)
          sp (stage-speed (:newlyUploadDataSize backup) secs)]
      (swap! st assoc-in [:stages :t2]
             (assoc sp :ok (t2-ok? {:incremental inc? :speed-ok (speed-ok? (:blocks_per_sec sp)) :gc gc?})
                    :incremental inc? :b1_newly (->long (:newlyUploadDataSize (:b1 @st)))
                    :gc gc? :stored_before before :stored_after after
                    :rate_limit (rate-limit-delta rl0 (relay-rate-limits)))))))

(defn t3! [st]
  (let [{:keys [restore verify]} @names]
    (restart-relay!)
    (let [rl0 (relay-rate-limits)
          b2 (:b2 @st)
          {:keys [secs hash-match files]} (timed-restore! restore b2 verify (:hashes-2 @st) "t3")
          sp (stage-speed (:size b2) secs)]
      (delete-pod! verify)
      (swap! st assoc-in [:stages :t3]
             (assoc sp :ok (boolean (and hash-match (speed-ok? (:blocks_per_sec sp))))
                    :hash_match (boolean hash-match) :files files :relay_restarted true
                    :rate_limit (rate-limit-delta rl0 (relay-rate-limits)))))))

(defn t5! [st]
  (let [stored (data-stored)
        t (:target config)]
    (log "sync target" t)
    (lh-ok! "t5_sync" :post (str "/v1/backuptargets/" t "?action=backupTargetSync") {:syncBackupTarget true})
    (let [t0 (now-ms)
          unavailable (atom 0)]
      (while (< (secs-since t0) 600)
        (when-not (true? (:available (:body (lh :get (str "/v1/backuptargets/" t)))))
          (swap! unavailable inc))
        (sleep!))
      (let [listed? (some? (backup-for (backups-of-src) (:s2 @names) t))
            blocks (some-> stored (quot block-bytes))]
        (swap! st assoc-in [:stages :t5]
               {:ok (and (zero? @unavailable) listed?) :unavailable_polls @unavailable
                :b2_listed listed? :est_blocks blocks})))))

(defn t4! [st]
  (let [{:keys [src write-4 s3 s4 restore4 verify4]} @names
        rl0 (relay-rate-limits)
        b3-at-stop (atom nil)
        b3 (atom nil)
        r4 (atom nil)
        b3-now #(backup-for (backups-of-src) s3 (:target config))]
    (run-order!
     :t4
     {:write #(swap! st assoc :hashes-4 (run-pod-until-hashes! write-4 src write-4-script false "t4_write"))
      :snapshot-b3 #(snapshot! s3 "t4_backup3")
      ;; start b3 and stop the relay as soon as b3 is listed.
      :backup-b3 #(do (start-backup-of! s3 "t4_backup3")
                      (wait-until "t4_backup3_start" 600 (fn [] (some? (b3-now)))))
      ;; the state of b3 when no relay Pod (not even a terminating one) is left decides `interrupted`.
      :relay-stop #(do (scale-relay! 0)
                       (wait-until "relay_stop" 600 (fn [] (empty? (get-in (k8s :get (ns-path "/pods?labelSelector=" (:relay-label config))) [:body :items]))))
                       (reset! b3-at-stop (b3-now))
                       (log "b3 at relay stop" (str (:state @b3-at-stop))))
      :relay-start #(do (Thread/sleep (* 1000 (long (:outage-secs config))))
                        (scale-relay! 1)
                        (wait-until "relay_not_ready" 900 relay-ready-pod)
                        (wait-target! 900)
                        (reset! b3 (try (wait-backup-end s3 "t4_backup3" 7200)
                                        (catch clojure.lang.ExceptionInfo _ (fail! "t4_stuck")))))
      :snapshot-b4 #(snapshot! s4 "t4_backup4")
      :backup-b4 #(reset! r4 (try (timed-backup! s4 "t4_backup4" 21600)
                                  (catch clojure.lang.ExceptionInfo e {:failed (:step (ex-data e))})))
      :delete-writer #(delete-pod! write-4)})
    (let [base {:b3-at-stop @b3-at-stop :b3-state (if (:error? @b3) :error :completed)}]
      (if (:failed @r4)
        (swap! st assoc-in [:stages :t4] (assoc (t4-verdict (assoc base :b4-state :error)) :step (:failed @r4)))
        (let [{:keys [secs hash-match files]} (timed-restore! restore4 (:backup @r4) verify4 (:hashes-4 @st) "t4")]
          (delete-pod! verify4)
          (swap! st assoc-in [:stages :t4]
                 (assoc (t4-verdict (assoc base :b4-state :completed :hash-match hash-match))
                        :files files :restore_secs (Math/round (double secs))
                        :b4_newly (->long (:newlyUploadDataSize (:backup @r4)))
                        :rate_limit (rate-limit-delta rl0 (relay-rate-limits)))))))))

(defn summary
  "Only the whitelisted, non-secret fields."
  [{:keys [result step http detail stages at]}]
  (cond-> {:result result :step step :stages (or stages {}) :at at :end (now)}
    http (assoc :http http)
    detail (assoc :detail (safe-detail detail))))

(defn run! []
  (let [st (atom {:at (now) :stages {}})]
    (try
      (wait-target! 1800)
      (doseq [[k f] [[:t1 t1!] [:t2 t2!] [:t3 t3!] [:t5 t5!] [:t4 t4!]]]
        (log "stage" (name k))
        (f st)
        (log "stage" (name k) (json/generate-string (get-in @st [:stages k]))))
      (assoc @st :result (overall (:stages @st)) :step "done")
      (catch clojure.lang.ExceptionInfo e
        (merge @st (select-keys (ex-data e) [:http :detail])
               {:result "failed" :step (or (:step (ex-data e)) "error")}))
      (catch Exception _
        (merge @st {:result "failed" :step "error"})))))

(defn -main []
  (let [res (summary (run!))
        out (json/generate-string res)]
    (log "RESULT" out)
    (try (spit (:result-file config) out) (catch Exception _ nil))
    (System/exit (if (= "ok" (:result res)) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
