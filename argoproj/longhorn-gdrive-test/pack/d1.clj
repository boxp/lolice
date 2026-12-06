#!/usr/bin/env bb
;; BOXP-1091 案D: one-shot isolated test boxp1091-d1 (Obsidian Projects/longhorn-gdrive-test/spec.md §7.3).
;; Longhorn's own snapshot + incremental backup of a synthetic 2 GiB volume, through the
;; pack-s3 adapter (BackupTarget gdrive-pack-1091) to Drive: transfer, interruption and
;; resume, full-loss restart of the adapter, full restore, deletion of the oldest generation
;; with compaction, restore of the remaining generations, cleanup.
;; Longhorn API (longhorn-backend:9500) + namespaced k8s API only (SA capacity-test).
;; Only boxp1091-* volumes/PVs/PVCs/Pods on gdrive-pack-1091, and the adapter Pod
;; (app=boxp1091-pack-s3), are ever created or deleted (name-guard!).
;; The result JSON (numbers and booleans only) goes to /dev/termination-log.
(ns d1
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.security KeyStore)
           (java.security.cert CertificateFactory)
           (java.time Instant ZoneOffset ZonedDateTime)
           (javax.net.ssl SSLContext TrustManagerFactory)))

(defn env [k default] (or (System/getenv k) default))

(def config
  {:longhorn (env "LONGHORN_API" "http://longhorn-backend.longhorn-system:9500")
   :k8s (env "K8S_API" "https://kubernetes.default.svc")
   :sa-dir (env "SA_DIR" "/var/run/secrets/kubernetes.io/serviceaccount")
   :namespace (env "NAMESPACE" "longhorn-gdrive-test")
   :target (env "BACKUP_TARGET" "gdrive-pack-1091")
   :adapter-label (env "ADAPTER_LABEL" "app=boxp1091-pack-s3")
   :data-image (env "DATA_IMAGE" "busybox")
   :run-id (env "RUN_ID" "d1")
   :poll-ms (parse-long (env "POLL_MS" "5000"))
   :retry-ms (parse-long (env "RETRY_MS" "15000"))
   :result-file (env "RESULT_FILE" "/dev/termination-log")})

(def prefix "boxp1091-")
(def mib (* 1024 1024))
(def pack-bytes (* 64 mib))

;; ---------------------------------------------------------------- pure (tested in d1-test.bb)

(defn fail! [step & [extra]] (throw (ex-info (str "failed: " step) (merge {:step step} extra))))

(defn guard-name!
  "§7.1-5: never address an object outside boxp1091-*."
  [n]
  (if (and (string? n) (str/starts-with? n prefix) (re-matches #"[a-z0-9-]{10,63}" n)) n (fail! "name_guard")))

(defn run-names [run-id]
  (when-not (and (string? run-id) (re-matches #"[a-z0-9]{1,8}" run-id)) (fail! "name_guard"))
  (let [p (str prefix run-id "-")]
    (into {} (for [k [:src :r3 :r2 :r3b :s1 :s1b :s2 :s3 :w1 :w2 :w3 :v3 :v2 :v3b]]
               [k (guard-name! (str p (name k)))]))))

(defn in-window?
  "§7.1-6: 23:45-03:45 UTC is the daily backup window (no start)."
  [hhmm]
  (or (>= hhmm 2345) (< hhmm 345)))

(defn adapter-pod? [p]
  (and (str/starts-with? (str (get-in p [:metadata :name])) "pack-s3-")
       (= "boxp1091-pack-s3" (get-in p [:metadata :labels :app]))))

(defn parse-pack-lines
  "PACK-STATS / PACK-EVENT lines of an adapter Pod log -> {:stats last-stats :events [..]}."
  [log-text]
  (reduce (fn [acc line]
            (cond
              (str/starts-with? line "PACK-STATS ")
              (assoc acc :stats (try (json/parse-string (subs line 11) true) (catch Exception _ (:stats acc))))
              (str/starts-with? line "PACK-EVENT ")
              (update acc :events conj (try (json/parse-string (subs line 11) true) (catch Exception _ {})))
              :else acc))
          {:stats nil :events []}
          (str/split-lines (str log-text))))

(defn last-event [parsed ev] (last (filter #(= ev (:ev %)) (:events parsed))))

(defn resumed?
  "§7.3-4: something was durable before the interruption, and the next backup sent at most
  what was not durable (+ one pack)."
  [{:keys [durable newly live]}]
  (boolean (and (number? durable) (pos? durable) (number? newly) (number? live)
                (<= newly (+ (- live durable) pack-bytes)))))

(defn mibps [bytes secs] (when (and bytes secs (pos? secs)) (/ (Math/round (* 100.0 (/ (/ bytes mib) secs))) 100.0)))

(defn overall
  "§7.3 判定: transfer, full restore, resume, generations kept."
  [{:keys [backups-ok resumed restores]}]
  (if (and backups-ok resumed (seq restores) (every? :hash_match restores) (= 3 (count restores))) "ok" "failed"))

(defn safe-detail [msg]
  (let [d (-> (str msg) (str/split #"\?" 2) first (str/replace #"[^A-Za-z0-9 _.:,/<>\"-]" ""))
        d (subs d 0 (min 200 (count d)))]
    (when-not (str/blank? d) d)))

(defn parse-hashes
  "Lines between BEGIN-SHA / END-SHA -> sorted vector (nil until END-SHA)."
  [log-text]
  (let [body (->> (str/split-lines (str log-text)) (drop-while #(not= "BEGIN-SHA" (str/trim %))) rest)]
    (when (some #(= "END-SHA" (str/trim %)) body)
      (->> body (take-while #(not= "END-SHA" (str/trim %))) (map str/trim)
           (filter #(re-matches #"[0-9a-f]{64}\s+\S+" %)) (map #(str/replace % #"\s+" "  ")) sort vec))))

(defn backup-state [b]
  (cond (nil? b) :pending
        (= "Completed" (:state b)) :completed
        (#{"Error" "Unknown"} (:state b)) :error
        :else :pending))

(defn ->long [x] (cond (number? x) (long x) (str/blank? (str x)) nil :else (parse-long (str x))))

;; ---------------------------------------------------------------- io

(defn now [] (str (Instant/now)))
(defn now-ms [] (System/currentTimeMillis))
(defn secs-since [t0] (/ (- (now-ms) t0) 1000.0))
(defn log [& xs] (println (str (now) " " (str/join " " xs))) (flush))
(def names (delay (run-names (:run-id config))))

(defn wait-until [step secs f]
  (let [deadline (+ (now-ms) (* 1000 secs))]
    (loop []
      (or (f) (if (> (now-ms) deadline) (fail! step) (do (Thread/sleep (long (:poll-ms config))) (recur)))))))

(defn lh [method path & [body]]
  (let [r (http/request {:method method :uri (str (:longhorn config) path)
                         :headers {"Content-Type" "application/json" "Accept" "application/json"}
                         :body (when body (json/generate-string body)) :timeout 120000 :throw false})]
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

(defn k8s [method path & [body]]
  (let [r (http/request {:client @k8s-client :method method :uri (str (:k8s config) path)
                         :headers {"Authorization" (str "Bearer " (str/trim (slurp (str (:sa-dir config) "/token"))))
                                   "Content-Type" "application/json" "Accept" "application/json"}
                         :body (when body (json/generate-string body)) :timeout 120000 :throw false})]
    {:status (:status r) :raw (:body r) :body (try (json/parse-string (:body r) true) (catch Exception _ nil))}))

(defn ns-path [& parts] (str "/api/v1/namespaces/" (:namespace config) (apply str parts)))

;; ---------------------------------------------------------------- adapter

(defn adapter-pods []
  (let [r (k8s :get (ns-path "/pods?labelSelector=" (:adapter-label config)))]
    (when-not (= 200 (:status r)) (fail! "adapter_list" {:http (:status r)}))
    (->> (get-in r [:body :items]) (filter adapter-pod?) (remove #(get-in % [:metadata :deletionTimestamp])))))

(defn ready-adapter []
  (let [ps (adapter-pods)]
    (when (= 1 (count ps))
      (let [p (first ps)]
        (when (some #(and (= "Ready" (:type %)) (= "True" (:status %))) (get-in p [:status :conditions]))
          (get-in p [:metadata :name]))))))

(defn adapter-log [pod] (parse-pack-lines (:raw (k8s :get (ns-path "/pods/" pod "/log?container=adapter")))))

(defn wait-adapter! [step not-pod]
  (wait-until step 900 #(let [p (ready-adapter)]
                          (when (and p (not= p not-pod) (last-event (adapter-log p) "boot")) p))))

(defn kill-adapter!
  "§7.3-4/7: delete the adapter Pod; the Deployment makes a new one that rebuilds from Drive."
  [step]
  (let [pod (or (ready-adapter) (fail! step))
        before (adapter-log pod)]
    (log "delete adapter pod" pod)
    (k8s :delete (ns-path "/pods/" pod))
    (let [new-pod (wait-adapter! step pod)]
      {:before before :pod new-pod :boot (last-event (adapter-log new-pod) "boot")})))

(defn adapter-stats [] (:stats (adapter-log (or (ready-adapter) (fail! "adapter_missing")))))

(defn drive-acc! [st stats]
  (when stats
    (swap! st update :drive
           (fn [d] (merge-with max (or d {})
                               {:packs_max (or (:packs stats) 0)
                                :files_max (+ (or (:packs stats) 0) (or (:idx_segments stats) 0) (or (:meta stats) 0))
                                :http403 (or (:http403 stats) 0) :http429 (or (:http429 stats) 0)
                                :http5xx (or (:http5xx stats) 0) :retries (or (:retries stats) 0)})))))

;; ---------------------------------------------------------------- volumes / pods

(defn create-volume! [n extra]
  (guard-name! n)
  (log "create volume" n)
  (lh-ok! "volume_create" :post "/v1/volumes"
          (merge {:name n :size (str (* 2 1024 mib)) :numberOfReplicas 1 :accessMode "rwo" :frontend "blockdev"
                  :dataEngine "v1" :backupTargetName (:target config)} extra)))

(defn wait-volume [n pred step secs]
  (guard-name! n)
  (wait-until step secs #(let [r (lh :get (str "/v1/volumes/" n))] (when (pred (:body r)) (:body r)))))

(defn expose-volume! [n]
  (guard-name! n)
  (lh-ok! "pv_create" :post (str "/v1/volumes/" n "?action=pvCreate") {:pvName n :fsType "ext4"})
  (lh-ok! "pvc_create" :post (str "/v1/volumes/" n "?action=pvcCreate") {:namespace (:namespace config) :pvcName n})
  (wait-until "pvc_bind" 600 #(= "Bound" (get-in (k8s :get (ns-path "/persistentvolumeclaims/" n)) [:body :status :phase]))))

(defn delete-volume! [n]
  (guard-name! n)
  (let [v (:body (lh :get (str "/v1/volumes/" n)))]
    (when (and (:name v) (not= (:target config) (:backupTargetName v))) (fail! "name_guard")))
  (lh :delete (str "/v1/volumes/" n))
  (wait-until "volume_delete" 600 #(= 404 (:status (lh :get (str "/v1/volumes/" n))))))

(defn data-pod [pod-name pvc script read-only?]
  {:apiVersion "v1" :kind "Pod"
   :metadata {:name (guard-name! pod-name) :labels {:app "boxp891-data"}}
   :spec {:restartPolicy "Never" :automountServiceAccountToken false
          :securityContext {:runAsNonRoot true :runAsUser 65532 :runAsGroup 65532 :fsGroup 65532
                            :seccompProfile {:type "RuntimeDefault"}}
          :containers [{:name "data" :image (:data-image config) :command ["sh" "-c" script]
                        :resources {:requests {:cpu "100m" :memory "32Mi"} :limits {:memory "256Mi"}}
                        :securityContext {:allowPrivilegeEscalation false :readOnlyRootFilesystem true
                                          :capabilities {:drop ["ALL"]}}
                        :volumeMounts [{:name "data" :mountPath "/data" :readOnly read-only?}]}]
          :volumes [{:name "data" :persistentVolumeClaim {:claimName (guard-name! pvc) :readOnly read-only?}}]}})

(def hash-cmd
  "cd /data && echo BEGIN-SHA && find . -path ./lost+found -prune -o -type f -print | sort | xargs sha256sum && echo END-SHA")
(def hold "; sleep 86400")

;; §7.3-3/5/6: generation 1, 2, 3.
(def write-1-script
  (str "set -e; head -c " (* 640 mib) " /dev/urandom > /data/r.bin; seq 1 20000000 > /data/log.txt; "
       "mkdir -p /data/small; i=0; while [ $i -lt 1000 ]; do head -c 8192 /dev/urandom > /data/small/f$i; i=$((i+1)); done; "
       "sync; " hash-cmd hold))
(def write-2-script
  (str "set -e; dd if=/dev/urandom of=/data/r.bin bs=1048576 seek=128 count=64 conv=notrunc 2>/dev/null; "
       "head -c " (* 48 mib) " /dev/urandom > /data/b.bin; i=0; while [ $i -lt 300 ]; do rm -f /data/small/f$i; i=$((i+1)); done; "
       "seq 20000001 21000000 >> /data/log.txt; sync; " hash-cmd hold))
(def write-3-script
  (str "set -e; dd if=/dev/urandom of=/data/r.bin bs=1048576 seek=384 count=64 conv=notrunc 2>/dev/null; "
       "head -c " (* 24 mib) " /dev/urandom > /data/c.bin; sync; " hash-cmd hold))

(defn run-pod-until-hashes! [pod-name pvc script read-only? step]
  (log "pod" pod-name)
  (let [r (k8s :post (ns-path "/pods") (data-pod pod-name pvc script read-only?))]
    (when-not (<= 200 (:status r) 299) (fail! step {:http (:status r)})))
  (wait-until step 3600
              #(let [phase (get-in (k8s :get (ns-path "/pods/" pod-name)) [:body :status :phase])]
                 (when (= "Failed" phase) (fail! step))
                 (parse-hashes (:raw (k8s :get (ns-path "/pods/" pod-name "/log")))))))

(defn delete-pod! [pod-name]
  (guard-name! pod-name)
  (k8s :delete (ns-path "/pods/" pod-name))
  (wait-until "pod_delete" 600 #(= 404 (:status (k8s :get (ns-path "/pods/" pod-name))))))

;; ---------------------------------------------------------------- backups

(defn backups-of-src []
  (let [src (:src @names)]
    (get-in (lh :post (str "/v1/backupvolumes/" src "?action=backupListByVolume") {:name src}) [:body :data])))

(defn backup-of [snap]
  (->> (backups-of-src) (filter #(and (= snap (:snapshotName %)) (= (:target config) (:backupTargetName %)))) first))

(defn src-backup-volume []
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

(defn start-backup! [snap step]
  (let [src (:src @names)]
    (log "backup" snap)
    (loop [n 1]
      (let [r (lh :post (str "/v1/volumes/" src "?action=snapshotBackup") {:name snap})]
        (when-not (<= 200 (:status r) 299)
          (if (>= n 5)
            (fail! (str step "_start") {:http (:status r) :detail (safe-detail (get-in r [:body :message]))})
            (do (Thread/sleep (long (:retry-ms config)))
                (when-not (backup-of snap) (recur (inc n))))))))))

(defn wait-backup-end [snap step secs]
  (wait-until (str step "_timeout") secs
              #(let [b (backup-of snap)]
                 (case (backup-state b) :completed b :error (assoc b :error? true) nil))))

(defn timed-backup! [snap step]
  (let [t0 (now-ms)]
    (start-backup! snap step)
    (let [b (wait-backup-end snap step 7200)
          secs (secs-since t0)]
      (when (:error? b) (fail! (str step "_error") {:detail (safe-detail (:error b))}))
      {:backup b :secs secs :newly (->long (:newlyUploadDataSize b))})))

(defn delete-backup! [b]
  (when-not (and (= (:src @names) (:volumeName b)) (= (:target config) (:backupTargetName b))) (fail! "name_guard"))
  (let [bv (or (src-backup-volume) (fail! "backup_volume_missing"))]
    (log "delete backup" (:name b))
    (lh-ok! "backup_delete" :post (str "/v1/backupvolumes/" (:name bv) "?action=backupDelete") {:name (:name b)})
    (wait-until "backup_delete_timeout" 1800 #(not-any? (fn [x] (= (:name b) (:name x))) (backups-of-src)))))

(defn restore-done? [v] (and (map? v) (false? (:restoreRequired v)) (= "detached" (:state v))))

(defn timed-restore! [vol b pod expected gen]
  (let [t0 (now-ms)]
    (create-volume! vol {:fromBackup (or (:url b) (fail! (str "restore_" gen "_url")))})
    (wait-volume vol restore-done? (str "restore_" gen "_timeout") 7200)
    (let [secs (secs-since t0)]
      (expose-volume! vol)
      (let [h (run-pod-until-hashes! pod vol (str hash-cmd "; sleep 5") true (str "restore_" gen "_verify"))
            ok (and (seq expected) (= expected h))]
        (delete-pod! pod)
        (when-not ok (fail! (str "hash_mismatch_" gen)))
        {:gen gen :secs (Math/round (double secs)) :hash_match true :files (count h)}))))

;; ---------------------------------------------------------------- flow (§7.3)

(defn hhmm-now [] (let [t (ZonedDateTime/now ZoneOffset/UTC)] (+ (* 100 (.getHour t)) (.getMinute t))))

(defn write-gen! [pod script step]
  (run-pod-until-hashes! pod (:src @names) script false step))

(defn run! [st]
  (let [{:keys [src r3 r2 r3b s1 s1b s2 s3 w1 w2 w3 v3 v2 v3b]} @names]
    (when (in-window? (hhmm-now)) (swap! st assoc :result "skipped") (fail! "window"))
    ;; 1. preconditions
    (wait-until "target_not_ready" 900 #(true? (:available (:body (lh :get (str "/v1/backuptargets/" (:target config)))))))
    (let [pod (wait-adapter! "adapter_not_ready" nil)
          boot (last-event (adapter-log pod) "boot")]
      (when-not (and (zero? (or (:packs boot) -1)) (zero? (or (:meta boot) -1))) (fail! "store_not_empty")))
    ;; 2.
    (create-volume! src {})
    (wait-volume src #(= "detached" (:state %)) "volume_create" 600)
    (expose-volume! src)
    ;; 3. generation 1
    (let [h1 (write-gen! w1 write-1-script "write_1")
          _ (snapshot! s1 "g1a")
          ;; 4. interruption: when >= 2 packs are durable and the backup is still running
          t0 (now-ms)
          _ (start-backup! s1 "g1a")
          at-kill (wait-until "interrupt_missed" 3600
                              #(let [b (backup-of s1)]
                                 (when (#{:completed :error} (backup-state b)) (fail! "interrupt_missed"))
                                 (let [s (adapter-stats)]
                                   (when (>= (or (:packs_uploaded s) 0) 2) {:stats s :progress (:progress b)}))))
          {:keys [boot]} (kill-adapter! "interrupt_restart")
          _ (drive-acc! st (:stats at-kill))
          g1a (wait-backup-end s1 "g1a" 3600)
          _ (when-not (:error? g1a) (fail! "interrupt_not_effective"))
          _ (swap! st assoc :interrupt {:progress (->long (:progress at-kill))
                                        :durable_packs (:packs boot) :durable_bytes (:block_bytes boot)
                                        :secs_before (Math/round (secs-since t0))})
          _ (snapshot! s1b "g1")
          b1 (timed-backup! s1b "g1")
          live (do (Thread/sleep 15000) (:live_block_bytes (adapter-stats))) ; PACK-STATS lags <= 5 s
          resumed (resumed? {:durable (:block_bytes boot) :newly (:newly b1) :live live})]
      (swap! st assoc :resumed resumed :live_after_g1 live)
      (swap! st update :backups conj {:name "g1" :newly (:newly b1) :secs (Math/round (double (:secs b1))) :mibps (mibps (:newly b1) (:secs b1))})
      (when-not resumed (fail! "not_resumed"))
      (delete-backup! g1a)
      (delete-pod! w1)
      ;; 5./6. generations 2 and 3
      (let [h2 (write-gen! w2 write-2-script "write_2")
            _ (snapshot! s2 "g2")
            b2 (timed-backup! s2 "g2")
            _ (delete-pod! w2)
            h3 (write-gen! w3 write-3-script "write_3")
            _ (snapshot! s3 "g3")
            b3 (timed-backup! s3 "g3")
            _ (delete-pod! w3)]
        (doseq [[n b] [["g2" b2] ["g3" b3]]]
          (swap! st update :backups conj {:name n :newly (:newly b) :secs (Math/round (double (:secs b))) :mibps (mibps (:newly b) (:secs b))}))
        (swap! st assoc :backups-ok true)
        (Thread/sleep 20000)
        ;; 7. full-loss restart of the adapter
        (let [before (adapter-stats)
              _ (drive-acc! st before)
              {:keys [boot]} (kill-adapter! "rebuild_restart")
              ok (and (= (:packs before) (:packs boot)) (= (:live_blocks before) (:blocks boot)))]
          (swap! st assoc :rebuild_ok ok)
          (when-not ok (fail! "rebuild_mismatch")))
        ;; 8. full restore of the newest generation
        (swap! st update :restores conj (timed-restore! r3 (:backup b3) v3 h3 "r3"))
        (delete-volume! r3)
        ;; 9. delete the oldest generation; GC + compaction
        (let [before (adapter-stats)
              pod (ready-adapter)
              n-compact (count (filter #(= "compact" (:ev %)) (:events (adapter-log pod))))]
          (delete-backup! (:backup b1))
          ;; §7.3-9: compaction runs only when some pack falls below 50% live; when none does
          ;; within 10 minutes the GC result is recorded without it (compacted=false).
          (let [c (try (wait-until "compact_timeout" 600
                                   #(let [evs (filter (fn [e] (= "compact" (:ev e))) (:events (adapter-log pod)))]
                                      (when (> (count evs) n-compact) (last evs))))
                       (catch clojure.lang.ExceptionInfo _ nil))
                after (adapter-stats)]
            (swap! st assoc :gc {:packs_before (:packs before) :packs_after (:packs after)
                                 :bytes_before (:pack_bytes before) :bytes_after (:pack_bytes after)
                                 :live_bytes_after (:live_block_bytes after) :compacted (some? c)})))
        ;; 10. remaining generations
        (swap! st update :restores conj (timed-restore! r2 (:backup b2) v2 h2 "r2"))
        (delete-volume! r2)
        (swap! st update :restores conj (timed-restore! r3b (:backup b3) v3b h3 "r3b"))
        (delete-volume! r3b)
        ;; 11. cleanup
        (drive-acc! st (adapter-stats))
        (delete-volume! src)
        (let [bv (or (src-backup-volume) (fail! "backup_volume_missing"))]
          (when-not (and (str/starts-with? (str (:name bv)) prefix) (= (:target config) (:backupTargetName bv))) (fail! "name_guard"))
          (lh :delete (str "/v1/backupvolumes/" (:name bv)))
          (wait-until "backup_volume_delete" 1800 #(nil? (src-backup-volume))))
        (Thread/sleep 60000)
        (let [{:keys [boot]} (kill-adapter! "cleanup_restart")]
          (swap! st assoc :cleanup (if (and (zero? (:packs boot)) (zero? (:blocks boot)) (zero? (:meta boot))) "ok" "ng:not_empty"))
          (when-not (= "ok" (:cleanup @st)) (fail! "cleanup")))
        h1))))

(defn summary [st]
  (let [{:keys [result step http detail backups interrupt resumed rebuild_ok restores gc drive cleanup at]} st]
    (cond-> {:result result :step step :at at :end (now)
             :backups (vec backups) :interrupt interrupt :resumed (boolean resumed) :rebuild_ok (boolean rebuild_ok)
             :restores (vec (map #(assoc % :mibps (mibps (* 2048 mib) (:secs %))) restores))
             :gc gc :drive drive :cleanup (or cleanup "kept")}
      http (assoc :http http)
      detail (assoc :detail (safe-detail detail)))))

(defn -main []
  (let [st (atom {:at (now) :backups [] :restores []})
        res (try (run! st)
                 (swap! st assoc :result (overall @st) :step "done")
                 (catch clojure.lang.ExceptionInfo e
                   (swap! st merge (select-keys (ex-data e) [:http :detail])
                          {:result (if (= "skipped" (:result @st)) "skipped" "failed") :step (or (:step (ex-data e)) "error")}))
                 (catch Exception _ (swap! st merge {:result "failed" :step "error"})))
        out (json/generate-string (summary @st))]
    (log (str "D1-RESULT " out))
    (try (spit (:result-file config) out) (catch Exception _ nil))
    (System/exit (if (= "ok" (:result @st)) 0 1))))

(when (= *file* (System/getProperty "babashka.file")) (-main))
