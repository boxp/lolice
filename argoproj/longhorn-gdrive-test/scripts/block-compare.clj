#!/usr/bin/env bb
;; BOXP-926 (Obsidian Projects/longhorn-gdrive-test/block-size-compare-BOXP-926.md §2):
;; first backup of the same synthetic 1GiB with backupBlockSize 2MiB -> 16MiB ->
;; 2MiB through the existing relay and BackupTarget gdrive-test-891.
;; Shared helpers come from capacity-test.clj (loaded, not changed: changing it
;; would change the finished Job capacity-1).
;; Only the exact names in `volumes` / `pod-name` are created, and only what this
;; run made is deleted: a volume only after our create was answered 2xx (`made`)
;; or, when the create got no answer, after its owner was checked (`unanswered`),
;; the Pod only by its owner annotation and uid, backups only of `made` volumes on
;; our own target. The relay itself is not
;; changed by this Job; it only reads the free space the relay logs (DRIVE-ABOUT).
;; The result JSON goes to /dev/termination-log (no hashes, tokens, queries).
(ns block-compare
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.time Instant)))

(load-file (str (io/file (.getParent (io/file *file*)) "capacity-test.clj")))
(alias 'ct 'capacity-test)

(def volumes ["boxp891-b1-a" "boxp891-b1-b" "boxp891-b1-c"])
(def pod-name "boxp891-b1-write")
(def trials [{:k "a" :vol "boxp891-b1-a" :snap "boxp891-b1-a-s1" :block "2097152"}
             {:k "b" :vol "boxp891-b1-b" :snap "boxp891-b1-b-s1" :block "16777216"}
             {:k "c" :vol "boxp891-b1-c" :snap "boxp891-b1-c-s1" :block "2097152"}])
(def volume-bytes (str (* 2 ct/gib)))
(def trial-secs 3600)
(def guard-secs 60)
(def metadata-secs 1800)
(def rate-limit-stop 20)
;; §2 time budget, from the creation of our Pod. job-secs = activeDeadlineSeconds of the
;; Pod (counted from its start, so never earlier than the creation).
(def job-secs 28800)
(def cleanup-reserve-secs 8100)
(def work-secs (- job-secs cleanup-reserve-secs))
(def cleanup-end-margin-secs 900) ;; also for requests that hang until their 120 s timeout
(def phase-secs {:pod 600 :volume 900 :settle 5400})
(def quiet-secs 660) ;; > the BackupTarget's poll interval (10 min)
(def cleanup-phase-secs "Longest cleanup." (reduce + (vals phase-secs)))
(def capacity-limit 45000000000)
(def planned-bytes (long (* 3.5 ct/gib)))
;; §2: the real free space of the Drive, read by the relay (rclone about) every 300 s.
(def drive-free-need (* 5 ct/gib))
(def drive-about-max-age-secs 900)
(def drive-about-wait-secs "Longest wait for a usable DRIVE-ABOUT line." 900)

;; ---------------------------------------------------------------- pure (tested)

(defn mib-per-sec
  "Not rounded: the 2 MiB/s decision uses this value as it is."
  [bytes secs]
  (let [b (ct/->long bytes)]
    (when (and b secs (pos? secs))
      (/ (/ b 1048576.0) secs))))

(defn verdict [{:keys [a b c]}]
  (cond (not (and a b c)) "incomplete"
        (> (abs (- a c)) (* 0.3 (max a c))) "unstable"
        (>= b 2.0) "fixed_wait"
        (< b 1.0) "not_solved"
        :else "partial"))

(defn same-data?
  "Three parse-hashes lines, one per volume, with one sha256."
  [hashes]
  (let [cols (map #(str/split % #"\s+") hashes)]
    (boolean (and (= 3 (count cols))
                  (= 3 (count (set (map second cols))))
                  (= 1 (count (set (map first cols))))))))

(defn placement
  "[node disk] of the single replica, or nil."
  [volume]
  (let [rs (:replicas volume)
        {:keys [hostId diskID]} (first rs)]
    (when (and (= 1 (count rs)) (not (str/blank? hostId)) (not (str/blank? diskID)))
      [hostId diskID])))

(defn same-placement? [ps] (boolean (and (seq ps) (every? some? ps) (apply = ps))))

(defn capacity-ok? [stored]
  (boolean (and stored (<= (+ stored planned-bytes) capacity-limit))))

(defn stored-total
  "Sum of dataStored of the backup volumes on our target; nil when unreadable."
  [bvs target]
  (when (sequential? bvs)
    (let [xs (map #(ct/->long (:dataStored %)) (filter #(= target (:backupTargetName %)) bvs))]
      (when (every? some? xs) (reduce + 0 xs)))))

(defn own-backup-volumes [bvs target]
  (->> bvs
       (filter #(and (= target (:backupTargetName %)) ((set volumes) (:volumeName %))))
       (map #(ct/guard-name! (:name %)))))

(defn foreign-backup-volumes
  "Names of the others' backup volumes on our target. The API does not tell when
  one is being deleted: block-compare-report.bb checks these afterwards."
  [bvs target]
  (vec (for [b bvs :when (and (= target (:backupTargetName b)) (not ((set volumes) (:volumeName b))))]
         (:name b))))

(defn pod-start-ms [pod]
  (some-> (get-in pod [:metadata :creationTimestamp]) Instant/parse .toEpochMilli))

;; §2 計測の時間帯: the recurring jobs (00:00 backup, 01:30 snapshot-cleanup, 01:50
;; trim label sync, 02:00 trim, UTC) run within 23:45..02:45 UTC. The measuring part
;; (Pod creation .. +work-secs) must not reach into it: start 02:45..18:00 UTC only.
(def day-ms 86400000)
(def quiet-from-ms (* 1000 (+ (* 2 3600) (* 45 60))))
(def quiet-to-ms (* 1000 (+ (* 23 3600) (* 45 60))))
(defn schedule-clear? [start-ms]
  (boolean (and start-ms
                (let [t (mod start-ms day-ms)]
                  (and (>= t quiet-from-ms) (<= (+ t (* 1000 work-secs)) quiet-to-ms))))))

(defn own-volumes [vols] (filter (set volumes) (map :name vols)))

(defn production? [n] (not (str/starts-with? (str n) ct/prefix)))

(defn healthy-production [vols]
  (set (map :name (filter #(and (production? (:name %)) (= "healthy" (:robustness %))) vols))))

(defn impacted [healthy-before vols]
  (filter #(and (healthy-before (:name %)) (#{"degraded" "faulted"} (:robustness %))) vols))

(defn http-rate-limit-count
  "Relay log lines of an HTTP 403/429 answer. The pacer's own \"Rate limited,
  increasing sleep\" lines (also written for 5xx) are not HTTP errors."
  [log-text]
  (->> (str/split-lines (str log-text))
       (filter #(re-find #"(Error|HTTP response code) (403|429)\b" %))
       count))

(defn server-error-count [log-text]
  (->> (str/split-lines (str log-text))
       (filter #(re-find #"(Error|HTTP response code) 5\d\d\b" %))
       count))

(defn retry-count
  "Every pacer retry, with or without an HTTP status."
  [log-text]
  (->> (str/split-lines (str log-text))
       (filter #(str/includes? % "low level retry"))
       count))

(defn counted-line? [line]
  (some #(pos? (% line)) [http-rate-limit-count server-error-count retry-count]))

(defn relay-id
  "[pod container] of a relay Pod, or nil. A restart in the same Pod changes it."
  [pod]
  (let [id (get-in pod [:status :containerStatuses 0 :containerID])]
    (when-not (str/blank? id) [(get-in pod [:metadata :name]) id])))

(defn log-lines
  "Finished lines only: the last one may still be written."
  [log-text]
  (let [s (str log-text) i (str/last-index-of s "\n")]
    (if i (str/split-lines (subs s 0 i)) [])))

(defn relay-start
  "Where counting starts: the last line of the log, zero counts. nil without any
  line (nothing to continue from)."
  [{:keys [id lines]}]
  (when (and id (seq lines)) {:id id :cursor (last lines) :rl 0 :events []}))

(defn relay-next
  "Adds the lines after the cursor: :rl for the stop condition, :events (the lines
  that count) for the result. nil (= the relay changed) when
  the container is another one or the cursor line is not in the log any more
  (rotated or replaced): lines may have been missed, so nothing is known."
  [{:keys [id cursor] :as prev} {now-id :id :keys [lines]}]
  (let [i (if (= id now-id) (.lastIndexOf (vec lines) cursor) -1)]
    (when (and id (<= 0 i))
      (let [text (str/join "\n" (drop (inc i) lines))]
        (-> prev
            (assoc :cursor (last lines))
            (update :rl + (http-rate-limit-count text))
            (update :events into (filter counted-line? (drop (inc i) lines))))))))

(defn line-ms
  "Time the kubelet put before a log line, or nil."
  [line]
  (try (.toEpochMilli (Instant/parse (first (str/split line #" " 2))))
       (catch Exception _ nil)))

(defn counts-between
  "Counts of the event lines from from-ms to to-ms, both included; nil counts when
  the time of any line is not known."
  [events from-ms to-ms]
  (let [known? (every? line-ms events)
        text (str/join "\n" (when known? (filter #(<= from-ms (line-ms %) to-ms) events)))]
    (update-vals {:e403_429 http-rate-limit-count :e5xx server-error-count :retries retry-count}
                 #(when known? (% text)))))

(defn drive-free
  "Free bytes of the Drive from the newest DRIVE-ABOUT line of the relay, when it
  is not older than drive-about-max-age-secs at now-ms; else nil. The newest line
  wins: an error after an older good line is not known."
  [lines now-ms]
  (let [l (last (filter #(str/includes? % " DRIVE-ABOUT ") lines))
        ms (some-> l line-ms)
        free (when (and ms (<= 0 (- now-ms ms) (* 1000 drive-about-max-age-secs)))
               (try (:free (json/parse-string (second (str/split l #" DRIVE-ABOUT " 2)) true))
                    (catch Exception _ nil)))]
    (when (integer? free) free)))

(defn drive-space-ok? [free] (boolean (and (integer? free) (>= free drive-free-need))))

(defn active-test-pods
  "Other test Job Pods that are not finished."
  [pods self]
  (remove #(or (= self (get-in % [:metadata :name]))
               (#{"Succeeded" "Failed"} (get-in % [:status :phase])))
          pods))

(defn foreign-backups
  "#{[volume name state]} of every backup that is not of our three volumes and may
  use the relay: on our target, or on one that is not known."
  [backups target]
  (set (for [b backups :when (and (not ((set volumes) (:volumeName b)))
                                  (or (str/blank? (:backupTargetName b)) (= target (:backupTargetName b))))]
         [(:volumeName b) (:name b) (str (:state b))])))

(defn all-idle?
  "Only Completed is idle. Every other state (Deleting, Error which Longhorn
  retries, one not known here, none) may be using the relay."
  [foreign]
  (every? #(= "Completed" (peek %)) foreign))

(defn foreign-activity?
  "Anything but ours changed since preflight (also a backup that went away: the
  deletion of a whole BackupVolume has no state of its own), or a restore runs."
  [foreign-before foreign-now vols]
  (boolean (or (not= foreign-before foreign-now)
               (not (all-idle? foreign-now))
               (some #(true? (:restoreRequired %)) vols))))

(defn backup-result
  "The backup when its sizes are known, else nil: Longhorn sets Completed before
  it has read them from the target."
  [b]
  (when (and (= :completed (ct/backup-state b))
             (every? #(some-> (ct/->long (% b)) pos?) [:newlyUploadDataSize :size]))
    b))

(defn stop-reason
  "§2 stop conditions 1-4, or nil. bv: deleting-bvs (:unknown, or names being deleted)."
  [{:keys [rate-limit default-available impacted relay-changed others foreign bv]}]
  (cond relay-changed "relay_changed"
        (and rate-limit (>= rate-limit rate-limit-stop)) "rate_limit"
        (= :unknown bv) "bv_unknown"
        (seq bv) "bv_deleting"
        (or (not default-available) (seq impacted)) "production_impact"
        (or foreign (seq others)) "busy"))

;; ---------------------------------------------------------------- io

(defn lh-list! [step path]
  (let [d (:data (ct/lh-ok! step :get path))]
    (if (sequential? d) d (ct/fail! step))))

(defn k8s-list! [step path]
  (let [r (ct/k8s :get path)
        items (get-in r [:body :items])]
    (if (and (= 200 (:status r)) (sequential? items)) items (ct/fail! step {:http (:status r)}))))

(defn all-volumes [] (lh-list! "volume_list" "/v1/volumes"))
(defn all-backup-volumes [] (lh-list! "backup_volume_list" "/v1/backupvolumes"))
(defn target [] (:target ct/config))
(defn available? [t] (true? (:available (ct/lh-ok! "target_get" :get (str "/v1/backuptargets/" t)))))

(def bv-path "Only get/list of these are granted (CD-01)." "/apis/longhorn.io/v1beta2/namespaces/longhorn-system/backupvolumes")

(defn deleting-bvs
  "§2 Job 自身が CR を見る: names of the BackupVolumes that may be on the relay
  (target ours, empty or unknown) and carry a deletionTimestamp; :unknown when the
  list cannot be read. The Longhorn API does not show a deletion."
  []
  (let [r (try (ct/k8s :get bv-path)
                 ;; a stop of ours (e.g. work_deadline) stays a stop; a broken connection is unknown
                 (catch clojure.lang.ExceptionInfo e (if (:step (ex-data e)) (throw e) nil))
                 (catch Exception _ nil))
        items (get-in r [:body :items])]
    (if (and (= 200 (:status r)) (sequential? items))
      (vec (for [{:keys [metadata spec]} items
                 :let [t (or (:backupTargetName spec) (get-in metadata [:labels :backup-target]))]
                 :when (and (or (str/blank? t) (= (target) t)) (:deletionTimestamp metadata))]
             (:name metadata)))
      :unknown)))

(defn volume-backups
  "Backups of volume v, also while v has no BackupVolume."
  [v]
  (let [d (:data (ct/lh-ok! "backup_list" :post (str "/v1/backupvolumes/" v "?action=backupListByVolume") {:name v}))]
    (when-not (sequential? d) (ct/fail! "backup_list"))
    ;; listed under v, so it is of v whatever the backup itself says
    (map #(assoc % :volumeName v) d)))

(def made
  "Volumes this run created: their create request was answered 2xx. Another run
  may make one of the same names after our preflight (our create gets 409); a
  create that was not answered is not known to be ours: see `unanswered`."
  (atom #{}))

(def unanswered
  "Volumes whose create got no answer (timeout, broken connection, 5xx): Longhorn
  may have made them. The cleanup decides their owner (resolve-unanswered!)."
  (atom #{}))

(def pv-sent
  "Volumes whose pvCreate was sent (answered or not): Longhorn deletes their PV with the
  volume only after it recorded kubernetesStatus.pvName (§2 PV の記録を待ってから volume を消す)."
  (atom #{}))

(def backup-sent
  "A backup start request (snapshotBackup) of this run left, answered or not. Only then
  can anything of ours be on the shared relay, and only then does the cleanup sync it
  (§2 同期は backup を送った時だけ)."
  (atom false))

(defn left!
  "Make the request f; call mark! when it left: answered or not (timeout, broken
  connection), but not when it was refused before leaving (:unsent, the deadline).
  §2 送った記録は送った時に付ける, for every request whose effect is recorded."
  [mark! f]
  (try (let [r (f)] (mark!) r)
       (catch clojure.lang.ExceptionInfo e
         (when-not (:unsent (ex-data e)) (mark!))
         (throw e))
       (catch Exception e (mark!) (throw e))))

(defn expose!
  "PV and PVC of v (as ct/expose-volume!). The pvCreate is recorded in pv-sent only
  when it left; answered 4xx: Longhorn made no PV, nothing to wait for (§2)."
  [v]
  (ct/guard-name! v)
  (try (left! #(swap! pv-sent conj v)
              #(ct/lh-ok! "pv_create" :post (str "/v1/volumes/" v "?action=pvCreate") {:pvName v :fsType "ext4"}))
       (catch clojure.lang.ExceptionInfo e
         (let [{:keys [step http]} (ex-data e)]
           (when (and (= "pv_create" step) http (<= 400 http 499)) (swap! pv-sent disj v)))
         (throw e)))
  (ct/lh-ok! "pvc_create" :post (str "/v1/volumes/" v "?action=pvcCreate") {:namespace (:namespace ct/config) :pvcName v})
  (ct/wait-until "pvc_bind" 600 #(= "Bound" (get-in (ct/k8s :get (ct/ns-path "/persistentvolumeclaims/" v)) [:body :status :phase]))))

(def pv-held
  "Volumes kept back at the last look: their pvCreate was sent and Longhorn has not
  recorded the PV yet." (atom #{}))

(defn pv-ready
  "Of vs, the volumes a delete may be sent to now: no pvCreate was sent, or Longhorn
  recorded the PV (the PV name is the volume name). Time is no proof that no PV was
  made: a volume whose record is never seen is never deleted (§2). A list that cannot
  be read records nothing."
  [vs]
  (let [listed (into {} (for [v (try (all-volumes) (catch Exception _ []))] [(:name v) v]))
        ready? (fn [v] (or (not (@pv-sent v)) (= v (get-in (listed v) [:kubernetesStatus :pvName]))))
        [ok held] ((juxt filter remove) ready? vs)]
    (reset! pv-held (set (filter listed held)))
    ok))

(def absent-since
  "Unanswered volume -> when the lists began to show it not there (§2: dropped only
  after quiet-secs of such lists; a list that fails starts it again)."
  (atom {}))

(defn no-answer?
  "The create may have been done: no HTTP answer, or a 5xx. A 4xx (409) was answered."
  [e]
  (let [h (:http (ex-data e))]
    (or (not (instance? clojure.lang.ExceptionInfo e)) (nil? h) (<= 500 h))))

(defn own-backups
  "[volume name] of every backup of volumes vs on our
  target. A first backup that was stopped early has no BackupVolume, only a random name."
  [vs]
  (vec (for [v vs, b (volume-backups v) :when (= (target) (:backupTargetName b))]
         [v (:name b)])))

(defn other-test-pods []
  (active-test-pods (k8s-list! "pod_list" (ct/ns-path "/pods?labelSelector=app%3Dboxp891-capacity-test"))
                    (System/getenv "HOSTNAME")))

(defn relay-now
  "relay-id of the one Ready relay Pod, or nil."
  []
  (when-let [pod (ct/relay-ready-pod)]
    (relay-id (:body (ct/k8s :get (ct/ns-path "/pods/" pod))))))

(def ^:dynamic *on-log*
  "Called with {:id :lines} right after the relay log is read, before the relay is
  asked again whether it is the same one (two requests). A stop known from the log
  (lines missed, 403/429) throws there (§2 見直しの途中でも分かった時点で止める (i))."
  nil)

(def ^:dynamic *known*
  "relay-id already known to the caller: its log is read first, with no Pod list or
  Pod detail before it (§2 見直しの途中でも (iii))."
  nil)

(def relay-seen
  "§2 中継が再起動しても 403/429 の履歴を引き継ぐ: of every relay log the Job read,
  {:id :cursor :rl-ms}: the relay read last, its last line, and the newest 403/429
  (a line without a time, or a relay change = lines maybe missed, counts at the
  time it was read)."
  (atom {}))

(defn seen-next
  "relay-seen after reading lines (nil: the Pod was gone) of id at now-ms."
  [{:keys [cursor rl-ms] prev :id} id lines now-ms]
  (let [changed (and prev (or (nil? lines) (not= prev id)
                              (and cursor (neg? (.indexOf (vec lines) cursor)))))
        rl (keep #(when (pos? (http-rate-limit-count %)) (or (line-ms %) now-ms)) lines)
        ms (let [xs (concat (keep identity [rl-ms]) rl (when changed [now-ms]))] (when (seq xs) (reduce max xs)))]
    (cond-> {:id (when lines id) :cursor (last lines)}
      (some? ms) (assoc :rl-ms ms))))

(defn history-clear?
  "No 403/429 (nor a relay change) remembered within sync-hold-secs before now-ms."
  [{:keys [rl-ms]} now-ms hold-secs]
  (or (nil? rl-ms) (< rl-ms (- now-ms (* 1000 hold-secs)))))

(defn read-log
  "{:id :lines} of the Pod of id: one request. nil when that Pod is gone (404)."
  [id]
  (let [r (ct/k8s :get (ct/ns-path "/pods/" (first id) "/log?timestamps=true"))]
    (cond (= 404 (:status r)) (do (swap! relay-seen seen-next id nil (ct/now-ms)) nil)
          (not= 200 (:status r)) (ct/fail! "relay_log" {:http (:status r)})
          :else (let [lines (log-lines (:raw r))]
                  (swap! relay-seen seen-next id lines (ct/now-ms))
                  {:id id :lines lines}))))

(defn relay-log
  "{:id :lines} of the one Ready relay; nil when there is none or it restarted
  while its log was read. With *known* the log is the only request (§2 中継が分かった
  後はログだけで読み直す): a gone Pod reads nil, a restart shows as the cursor line
  missing. Without it the relay is found (Pod list, detail) and asked again after."
  []
  (when-let [id (or *known* (relay-now))]
    (when-let [l (read-log id)]
      (when *on-log* (*on-log* l))
      (when (or *known* (= id (relay-now))) l))))

(defn last-log
  "The log of the known relay alone: one request, the last before a relay request."
  [id]
  (binding [*known* id] (relay-log)))

(defn judged-log
  "relay-log, judged by judge right after the log was read; known: the relay-id
  already known (nil: asked first)."
  ([judge] (judged-log judge nil))
  ([judge known] (binding [*on-log* judge *known* known] (relay-log))))


(defn foreign-now
  "Of every volume and every backup volume: the first backup of a volume runs
  before its BackupVolume exists. between (the relay log read again) runs after
  every request of this look: the volume list, the BackupVolume list and each
  backup list (§2 見直しの中のどの要求の後でも読み直す), so a stop waits for one
  request, not for all."
  ([] (foreign-now (fn [])))
  ([between] (foreign-now between (fn [_])))
  ([between seen]
   ;; seen gets what was read so far after every backup list (no request): a stop
   ;; known from it does not wait for the other volumes (§2 見直しの途中でも (ii))
   (let [after (fn [x] (between) x)
         vs (after (doall (map :name (all-volumes))))
         bvs (after (doall (map :volumeName (all-backup-volumes))))
         t (target)]
     (foreign-backups
      (reduce (fn [acc v]
                (let [acc (into acc (volume-backups v))]
                  (seen (foreign-backups acc t))
                  (between)
                  acc))
              [] (distinct (concat vs bvs)))
      t))))

(defn foreign-seen-activity?
  "Of a part of the look: a backup not Completed, or one that was not there before.
  One that went away is only known from the whole look (foreign-activity?)."
  [foreign-before part]
  (boolean (or (not (all-idle? part)) (not-every? (set foreign-before) part))))

(defn with-deadline
  "Run f; from end-ms on no Longhorn / Kubernetes request leaves any more (fails
  with `step`), in whatever step."
  [end-ms step f]
  (let [lh ct/lh k8s ct/k8s
        bounded (fn [request]
                  (fn [& args]
                    ;; refused here = never left (:unsent): nothing was sent (§2 送った記録は送った時に付ける)
                    (when (>= (ct/now-ms) end-ms) (ct/fail! step {:unsent true}))
                    (apply request args)))]
    (with-redefs [ct/lh (bounded lh) ct/k8s (bounded k8s)]
      (f))))

(defn with-work-deadline
  "The rest of the Job's time belongs to the cleanup."
  [start-ms f]
  (with-deadline (+ start-ms (* 1000 work-secs)) "work_deadline" f))

(def owner-key "Annotation of the writer Pod: the Job Pod that made it." "boxp926-owner")
(defn owner [] (System/getenv "HOSTNAME"))
(defn writer-pod-path [] (ct/ns-path "/pods/" (ct/guard-name! pod-name)))

(defn own-pod
  "The writer Pod's uid when the Pod of that name is ours (our annotation), :none
  when there is none or it is someone else's, nil when not known."
  [r]
  (let [md (get-in r [:body :metadata])]
    (cond (= 404 (:status r)) :none
          (not= 200 (:status r)) nil
          (and (some? (owner)) (= (owner) (get-in md [:annotations (keyword owner-key)]))) (or (:uid md) nil)
          :else :none)))

(defn pod-gone? [] (= :none (own-pod (ct/k8s :get (writer-pod-path)))))

(defn delete-pod
  "Only our own Pod, and only the one we read (uid precondition)."
  []
  [#(let [u (own-pod (ct/k8s :get (writer-pod-path)))]
      (when (string? u)
        (ct/k8s :delete (writer-pod-path) {:apiVersion "v1" :kind "DeleteOptions" :preconditions {:uid u}})))])

(defn preflight! [st]
  (ct/log "preflight")
  (swap! st assoc :start-ms (or (pod-start-ms (:body (ct/k8s :get (ct/ns-path "/pods/" (System/getenv "HOSTNAME")))))
                                (ct/fail! "pod_start_unknown")))
  (when-not (schedule-clear? (:start-ms @st)) (ct/fail! "schedule_window"))
  ;; the Role is synced by another Application: wait for it to be readable (§2)
  (let [bv (ct/wait-until "bv_unknown" drive-about-wait-secs #(let [b (deleting-bvs)] (when-not (= :unknown b) b)))]
    (when (seq bv) (ct/fail! "bv_deleting" {:names bv})))
  (when-not (and (available? (target)) (available? "default")) (ct/fail! "target_unavailable"))
  (let [vols (all-volumes)
        bvs (all-backup-volumes)
        stored (stored-total bvs (target))]
    (when (or (seq (own-volumes vols)) (seq (own-backup-volumes bvs (target))) (seq (own-backups volumes))) (ct/fail! "leftover"))
    ;; a Pod of our name that is not ours is never touched: none may exist before
    (when-not (= 404 (:status (ct/k8s :get (writer-pod-path)))) (ct/fail! "leftover"))
    (when (some #(true? (:restoreRequired %)) vols) (ct/fail! "restore_running"))
    (swap! st assoc :stored_before stored :foreign_bvs (foreign-backup-volumes bvs (target))
           :healthy (healthy-production vols))
    (when-not (capacity-ok? stored) (ct/fail! "capacity_45gb")))
  (when (seq (other-test-pods)) (ct/fail! "busy"))
  (let [f (foreign-now (fn []) #(when-not (all-idle? %) (ct/fail! "backup_running")))]
    (when-not (all-idle? f) (ct/fail! "backup_running"))
    (swap! st assoc :foreign f))
  ;; taken once: the same relay for the setup and all trials; its log also has the
  ;; real free space of the Drive (§2), checked before anything is made
  ;; about runs beside the relay's serve: its line may come later (up to 900 s)
  (let [[l free] (ct/wait-until "drive_space" drive-about-wait-secs
                                ;; deployed with the relay: while it is rolled out (Recreate) there
                                ;; is no Ready one, and the old one has no fresh line: wait
                                #(let [l (relay-log)
                                       free (when l (drive-free (:lines l) (ct/now-ms)))]
                                   (when (some? free)
                                     (when-not (drive-space-ok? free)
                                       (swap! st assoc :drive_free free)
                                       (ct/fail! "drive_space" {:free free}))
                                     [l free])))]
    (swap! st assoc :drive_free free)
    (swap! st assoc :relay (or (relay-start l) (ct/fail! "relay_not_ready")))))

(def data-script
  (str "set -e; head -c " ct/gib " /dev/urandom > /data/a/f.bin; cp /data/a/f.bin /data/b/f.bin; cp /data/a/f.bin /data/c/f.bin; sync; "
       "cd /data && echo BEGIN-SHA && sha256sum a/f.bin b/f.bin c/f.bin && echo END-SHA; sleep 86400"))

(defn writer-pod []
  (-> (ct/data-pod pod-name (first volumes) data-script false)
      (assoc-in [:metadata :annotations] {(keyword owner-key) (or (owner) (ct/fail! "pod_start_unknown"))})
      (assoc-in [:spec :containers 0 :volumeMounts]
                (vec (for [{:keys [k]} trials] {:name k :mountPath (str "/data/" k)})))
      (assoc-in [:spec :volumes]
                (vec (for [{:keys [k vol]} trials]
                       {:name k :persistentVolumeClaim {:claimName (ct/guard-name! vol)}})))))

(defn guard!
  "Fails on a stop condition, named after the current phase; moves the one relay
  position on and returns its counts. Each condition stops as soon as it is known,
  before the slower looks after it: relay (its log only) -> BackupVolume deletion (one list) -> production -> other
  test Pods -> other backups (one request per volume). The relay log is read again
  after every one of those requests (§2 中継ログは要求ごとに読み直す): a stop waits
  for one request at most."
  [st]
  (let [stop! (fn [m] (when-let [why (stop-reason (merge {:default-available true} m))]
                        (ct/fail! (str (:phase @st) "_" why))))
        relay! (fn [] (let [l (relay-next (:relay @st)
                                          (judged-log #(let [n (relay-next (:relay @st) %)]
                                                         (stop! {:relay-changed (nil? n) :rate-limit (:rl n)}))
                                                      ;; known: its log first (§2 見直しの途中でも (iii))
                                                      (:id (:relay @st))))]
                        (stop! {:relay-changed (nil? l) :rate-limit (:rl l)})
                        (swap! st assoc :relay l)
                        l))
        _ (relay!)
        _ (stop! {:bv (deleting-bvs)})
        _ (relay!)
        vols (all-volumes)
        _ (stop! {:impacted (impacted (:healthy @st) vols)
                  :foreign (boolean (some #(true? (:restoreRequired %)) vols))})
        _ (relay!)
        _ (stop! {:default-available (available? "default")})
        _ (relay!)
        _ (stop! {:others (other-test-pods)})
        _ (relay!)
        foreign (foreign-now relay! #(stop! {:foreign (foreign-seen-activity? (:foreign @st) %)}))]
    (stop! {:foreign (foreign-activity? (:foreign @st) foreign vols)})
    (swap! st assoc :guarded-ms (ct/now-ms))
    (:relay @st)))

(defn start-phase!
  "The stop condition's count starts at zero; the relay and the place in its log stay the same."
  [st phase]
  (swap! st #(-> % (assoc :phase phase) (update :relay assoc :rl 0 :events [])))
  (guard! st))

(defn with-watch
  "Every wait of f, in whatever step, looks at the stop conditions each guard-secs."
  [st f]
  (let [sleep! ct/sleep!]
    (with-redefs [ct/sleep! (fn []
                              (sleep!)
                              (when (>= (- (ct/now-ms) (:guarded-ms @st)) (* 1000 guard-secs))
                                (guard! st)))]
      (f))))

(defn setup! [st]
  (start-phase! st "setup")
  (doseq [{:keys [vol block]} trials]
    (try (ct/create-volume! vol {:size volume-bytes :backupBlockSize block})
         (catch Exception e
           (when (no-answer? e) (swap! unanswered conj vol))
           (if (instance? clojure.lang.ExceptionInfo e) (throw e) (ct/fail! "volume_create"))))
    (swap! made conj vol)
    (let [v (ct/wait-volume vol #(= "detached" (:state %)) "volume_create" 600)]
      (when-not (= block (str (:backupBlockSize v))) (ct/fail! "block_size_mismatch"))))
  (let [ps (mapv #(placement (ct/wait-volume % placement "placement_unknown" 300)) volumes)]
    (swap! st assoc :placement ps)
    (when-not (same-placement? ps) (ct/fail! "placement_mismatch")))
  (doseq [v volumes] (expose! v))
  (guard! st)
  (let [r (ct/k8s :post (ct/ns-path "/pods") (writer-pod))]
    (when-not (<= 200 (:status r) 299) (ct/fail! "data_write" {:http (:status r)})))
  (let [h (ct/wait-until "data_write" 3600
                         #(let [phase (get-in (ct/k8s :get (ct/ns-path "/pods/" pod-name)) [:body :status :phase])]
                            (when (= "Failed" phase) (ct/fail! "data_write"))
                            (ct/parse-hashes (:raw (ct/k8s :get (ct/ns-path "/pods/" pod-name "/log"))))))]
    (when-not (same-data? h) (ct/fail! "data_mismatch")))
  (guard! st))

(defn pause! [ms] (Thread/sleep (long ms)))

(defn wait-by
  "Poll f until it returns truthy, or fail with `step`. A value that arrives after
  deadline-ms is not accepted. Returns [value ms-of-its-arrival]."
  [step deadline-ms f]
  (loop []
    (let [v (f) at (ct/now-ms)]
      (cond (> at deadline-ms) (ct/fail! step)
            v [v at]
            :else (do (ct/sleep!) (recur))))))

(defn bv-clear!
  "Right before a request to the relay: no BackupVolume on it is being deleted, or stop."
  [k]
  (let [b (deleting-bvs)]
    (cond (= :unknown b) (ct/fail! (str k "_bv_unknown"))
          (seq b) (ct/fail! (str k "_bv_deleting") {:names b}))))

(defn relay-clear!
  "Right before a request to the relay: its log read again (403/429 since the trial
  began below rate-limit-stop, the same relay, no line missed), then no BackupVolume
  on it being deleted, then its log alone once more as the last request before the
  start request (no identification after it: a restart shows as the cursor line
  missing, a gone Pod as relay_changed); or stop. The one look every relay request
  of the work passes (§2 (c), 見直しの途中でも (iii))."
  [st k]
  (let [judge (fn [l] (cond (nil? l) (ct/fail! (str k "_relay_changed"))
                            (>= (:rl l) rate-limit-stop) (ct/fail! (str k "_rate_limit"))))
        step! (fn [l] (let [n (relay-next (:relay @st) l)] (judge n) (swap! st assoc :relay n)))
        id (:id (:relay @st))]
    (step! (judged-log #(judge (relay-next (:relay @st) %)) id))
    (bv-clear! k)
    (step! (last-log id))))

(defn sent!
  "Make the request f and record that a backup start request left (left!)."
  [f]
  (left! #(reset! backup-sent true) f))

(defn start-trial-backup!
  "Every start request, also a repeated one, leaves only after the stop conditions
  were looked at, and within trial-secs of the first one. Returns its ms."
  [{:keys [k vol snap]} check! last-look!]
  (let [t0 (atom nil)]
    (ct/start-backup!
     {:call! (fn []
               (check!)
               ;; §2 (c): the last look (relay log, BackupVolume) before a request to the relay
               (last-look!)
               ;; timed after every look, right before the request (§2 (c))
               (let [now (ct/now-ms)
                     path (str "/v1/volumes/" (ct/guard-name! vol) "?action=snapshotBackup")]
                 (when (> now (+ (or @t0 now) (* 1000 trial-secs))) (ct/fail! (str k "_timeout")))
                 (swap! t0 #(or % now))
                 (ct/log "backup" snap)
                 (sent! #(ct/lh :post path {:name snap}))))
      ;; not readable = not known = no second request
      :exists? #(some? (ct/backup-for (volume-backups vol) snap (target)))
      :sleep! #(pause! (:retry-ms ct/config))
      :step k})
    @t0))

(defn trial! [st {:keys [k vol snap block] :as trial}]
  (with-redefs [ct/names (delay {:src vol})]
    (let [_ (start-phase! st k)
          _ (ct/snapshot! snap k)
          check! #(guard! st)
          poll (fn [done]
                 (let [b (ct/backup-for (ct/backups-of-src) snap (target))
                       s (ct/backup-state b)]
                   (cond (= :error s) (ct/fail! (str k "_error") {:detail (ct/safe-detail (:error b))})
                         (done b) b)))
          t0 (start-trial-backup! trial check! #(relay-clear! st k))
          ;; the transfer ends here, not when the sizes are read
          [_ t1] (wait-by (str k "_timeout") (+ t0 (* 1000 trial-secs)) (fn [] (poll #(= :completed (ct/backup-state %)))))
          secs (/ (- t1 t0) 1000.0)
          _ (check!)
          [b _] (wait-by (str k "_result_unknown") (+ t1 (* 1000 metadata-secs)) (fn [] (poll backup-result)))
          ;; A finished trial is accepted only after the same stop check.
          l (check!)]
      (swap! st assoc-in [:trials k]
             (merge
              {:block block :snap snap :start (str (Instant/ofEpochMilli t0)) :end (str (Instant/ofEpochMilli t1))
               :secs (Math/round (double secs)) :backup (:name b)
               ;; The engine's new block count is not in the Longhorn API (and this Job
               ;; may not read its log): block-compare-report.bb adds it from Loki.
               :blocks (quot (ct/->long (:size b)) (parse-long block))
               :newly (ct/->long (:newlyUploadDataSize b)) :size (ct/->long (:size b))
               :mib_s (mib-per-sec (:newlyUploadDataSize b) secs)}
              (counts-between (:events l) t0 t1)))
      (ct/log "trial" k (json/generate-string (get-in @st [:trials k]))))))

;; ---------------------------------------------------------------- cleanup

(defn attempted
  "Value of f, or nil when it threw: one failed request never ends the cleanup."
  [f]
  (try (f) (catch Exception e (ct/log "cleanup retry" (or (:step (ex-data e)) "error")) nil)))

(defn pause-until!
  "Pause ms, but not past end-ms."
  [end-ms ms]
  (pause! (max 0 (min ms (- end-ms (ct/now-ms))))))

(defn repeat-until
  "Run every action (each on its own) and then look at done?, every 15 s, until
  done? was seen true -> true, or nil at the end of the phase or of the cleanup."
  [secs end-ms actions done?]
  (let [until (min end-ms (+ (ct/now-ms) (* 1000 secs)))]
    (loop []
      (doseq [a (attempted actions) :while (< (ct/now-ms) end-ms)] (attempted a))
      (cond (and (< (ct/now-ms) end-ms) (attempted done?)) true
            (>= (ct/now-ms) until) nil
            :else (do (pause-until! end-ms 15000) (recur))))))

(def sync-hold-secs 300)

(defn sync-clear?
  "§2 中継の異常・他者の削除が続く間は同期しない: relay = relay-log (nil: no one
  Ready relay or not read), bv = deleting-bvs (nil: the look failed). True only for a
  relay whose log has no 403/429 line in the last sync-hold-secs (a line without a
  time counts as recent), no BackupVolume on it being deleted and, of foreign =
  foreign-now (nil: the look failed), no backup of another that is not Completed
  (the same look as b_busy)."
  [relay bv foreign now-ms]
  (boolean
   (and relay (vector? bv) (empty? bv) (set? foreign) (all-idle? foreign)
        (not-any? #(and (pos? (http-rate-limit-count %))
                        (let [ms (line-ms %)] (or (nil? ms) (>= ms (- now-ms (* 1000 sync-hold-secs))))))
                  (:lines relay)))))

(defn relay-quiet?
  "Looked at again before every cleanup request to the relay, in the shape of the
  stop look (§2 片付けの見直しも停止確認と同じ形にする): other backups (slow; the
  relay log read again after each request, a bad one ends the look) -> restore of
  any volume (busy) -> BackupVolume deletion -> the relay log alone last. Once the
  relay is known its log is the first request of every re-read and the last request
  before the cleanup request (§2 見直しの途中でも (iii)). Decided on what was read
  right before the request; any failed read = not quiet."
  []
  (try
    (let [known (atom (:id @relay-seen)) ;; the relay of the work: its log first
          hold! #(throw (ex-info "hold" {}))
          clear? #(and (sync-clear? % [] #{} (ct/now-ms))
                       (history-clear? @relay-seen (ct/now-ms) sync-hold-secs))
          calm! (fn [] (let [l (judged-log #(when-not (clear? %) (hold!)) @known)]
                         (when-not (clear? l) (hold!))
                         (reset! known (:id l))
                         l))
          _ (calm!)
          foreign (foreign-now calm! #(when-not (all-idle? %) (hold!)))
          _ (when-not (all-idle? foreign) (hold!))
          restoring (some #(true? (:restoreRequired %)) (all-volumes))
          _ (calm!)
          _ (when restoring (hold!))
          bv (deleting-bvs)]
      (let [l (last-log @known)]
        (and (sync-clear? l bv foreign (ct/now-ms))
             (history-clear? @relay-seen (ct/now-ms) sync-hold-secs))))
    (catch Exception _ false)))

(defn via-relay
  "A cleanup request that makes the relay touch Drive (sync, BackupVolume delete,
  backupDelete) leaves only when relay-quiet? right before it (§2 中継に触れる片付けの
  要求はすべて同じ見直しを通す). Pod and volume deletes do not touch the relay."
  [f]
  (fn [] (if (relay-quiet?) (f) (ct/log "cleanup hold relay"))))

(defn sync-target! []
  (ct/lh-ok! "cleanup_sync" :post (str "/v1/backuptargets/" (target) "?action=backupTargetSync")
             {:syncBackupTarget true})
  true)

(defn pvcs-gone? []
  (every? #(= 404 (:status (ct/k8s :get (ct/ns-path "/persistentvolumeclaims/" %)))) @made))

(defn volumes-gone? [] (and (empty? @unanswered) (not-any? @made (map :name (all-volumes))) (pvcs-gone?)))

(defn test-pods-since
  "Other test Job Pods that are running, or were made at or after start-ms."
  [start-ms]
  (remove #(or (= (System/getenv "HOSTNAME") (get-in % [:metadata :name]))
               (and (#{"Succeeded" "Failed"} (get-in % [:status :phase]))
                    (some-> (pod-start-ms %) (< start-ms))))
          (k8s-list! "pod_list" (ct/ns-path "/pods?labelSelector=app%3Dboxp891-capacity-test"))))

(defn resolve-unanswered!
  "§2 Volume の持ち主: a volume of an unanswered create is ours when it is there and
  no other test Pod was made since ours (preflight saw no such name, and the names are
  reserved for this Job); it is gone from the question when lists that could be read
  showed it not there for quiet-secs (a create may show late), or when
  another test Pod may have made it (then never deleted). A list that cannot be read
  leaves it open."
  [start-ms]
  (when (seq @unanswered)
    (let [[there others] (try [(set (map :name (all-volumes))) (seq (test-pods-since start-ms))]
                              (catch Exception e (reset! absent-since {}) (throw e)))
          now (ct/now-ms)]
      (doseq [v @unanswered]
        (cond (there v) (do (when-not others (swap! made conj v))
                            (swap! unanswered disj v))
              others (swap! unanswered disj v)
              :else (let [since (get (swap! absent-since update v #(or % now)) v)]
                      (when (>= (- now since) (* 1000 quiet-secs))
                        (swap! unanswered disj v))))))))
(defn own-bvs []
  (->> (all-backup-volumes)
       (filter #(and (= (target) (:backupTargetName %)) (@made (:volumeName %))))
       (map #(ct/guard-name! (:name %)))))

(defn left-over
  "One look: the first of ours that is left or could not be asked about, or nil."
  [synced]
  (cond (not (attempted pod-gone?)) "cleanup_pod"
        (not (attempted volumes-gone?)) (if (seq @pv-held) "cleanup_pv_unrecorded" "cleanup_volume")
        (not synced) "cleanup_sync"
        (not (attempted #(empty? (own-bvs)))) "cleanup_backup_volume"
        (not (attempted #(empty? (own-backups (sort @made))))) "cleanup_backup"))

(defn delete-backups
  "Of our volumes without a BackupVolume; the others go with theirs."
  []
  (let [has-bv (set (map :volumeName (filter #(= (target) (:backupTargetName %)) (all-backup-volumes))))]
    (for [[v n] (own-backups (sort @made)) :when (not (has-bv v))]
      (via-relay #(ct/lh :post (str "/v1/backupvolumes/" (ct/guard-name! v) "?action=backupDelete") {:name n})))))

(defn settle!
  "Sync, wait, look and delete again whatever is left, until every look of
  quiet-secs found nothing. Also what a late sync brings back is deleted."
  [end-ms delete-pod delete-volumes]
  (let [until (min end-ms (+ (ct/now-ms) (* 1000 (:settle phase-secs))))]
    (loop [quiet-from nil]
      (let [synced (if @backup-sent (attempted (via-relay sync-target!)) true)
            _ (pause-until! end-ms 60000)
            left (left-over synced)
            now (ct/now-ms)
            quiet-from (when-not left (or quiet-from now))]
        (cond (and quiet-from (<= now end-ms) (>= (- now quiet-from) (* 1000 quiet-secs))) {:ok true :deleted_at (ct/now)}
              (>= now until) {:ok false :step (or left "cleanup_not_settled")}
              :else (do (when left
                          (doseq [a (concat (delete-pod) (delete-volumes)
                                            (attempted #(for [bv (own-bvs)] (via-relay (fn [] (ct/lh :delete (str "/v1/backupvolumes/" bv))))))
                                            (attempted delete-backups))
                                  :while (< (ct/now-ms) end-ms)]
                            (attempted a)))
                        (recur quiet-from)))))))

(defn cleanup!
  "Every phase runs whatever the earlier ones did. Only requests that were
  answered count as gone, and none leaves after end-ms: the result is written before
  the Pod's limit. The Longhorn API only requests a listing of Drive and does
  not tell when it ended, and the PVs are not readable here:
  block-compare-report.bb confirms Drive and the cluster."
  [start-ms]
  (ct/log "cleanup")
  (let [end-ms (+ start-ms (* 1000 (- job-secs cleanup-end-margin-secs)))
        delete-volumes (fn []
                         (attempted #(resolve-unanswered! start-ms))
                         (for [v (pv-ready (sort @made))] #(ct/lh :delete (str "/v1/volumes/" (ct/guard-name! v)))))]
    (with-deadline end-ms "cleanup_deadline"
      (fn []
        (repeat-until (:pod phase-secs) end-ms delete-pod pod-gone?)
        (repeat-until (:volume phase-secs) end-ms delete-volumes volumes-gone?)
        (settle! end-ms delete-pod delete-volumes)))))

(defn work! [st]
  (with-watch st (fn [] (setup! st) (doseq [t trials] (trial! st t)))))

(defn attempt
  "Run f; {:step \"done\"} or the failing step."
  [f]
  (try (f) {:step "done"}
       (catch clojure.lang.ExceptionInfo e
         (merge {:step (or (:step (ex-data e)) "error")} (select-keys (ex-data e) [:http :detail])))
       (catch Exception _ {:step "error"})))

(defn run-steps
  "preflight -> work -> cleanup. Cleanup always runs once work was started, and
  never when preflight stopped (nothing of ours exists then)."
  [{:keys [preflight work cleanup]}]
  (let [p (attempt preflight)]
    (if (not= "done" (:step p))
      p
      (let [w (attempt work)]
        (assoc w :cleanup (cleanup))))))

(defn summary [st r]
  (let [m (into {} (for [k ["a" "b" "c"]] [(keyword k) (get-in st [:trials k :mib_s])]))]
    (cond-> {:result (if (and (= "done" (:step r)) (:ok (:cleanup r))) "drive_unconfirmed" "failed")
             :step (:step r) :verdict (verdict m) :trials (:trials st) :placement (:placement st)
             :stored_before (:stored_before st) :drive_free (:drive_free st) :foreign_bvs (:foreign_bvs st) :cleanup (:cleanup r) :at (:at st) :end (ct/now)}
      (:http r) (assoc :http (:http r))
      (:detail r) (assoc :detail (ct/safe-detail (:detail r))))))

(defn -main []
  (let [st (atom {:at (ct/now) :trials {}})
        r (run-steps {:preflight #(preflight! st)
                      :work #(with-work-deadline (:start-ms @st) (fn [] (work! st)))
                      :cleanup #(cleanup! (:start-ms @st))})
        res (summary @st r)
        out (json/generate-string res)]
    (ct/log "RESULT" out)
    (try (spit (:result-file ct/config) out) (catch Exception _ nil))
    (System/exit (if (= "failed" (:result res)) 1 0))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
