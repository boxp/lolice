#!/usr/bin/env bb
;; BOXP-891 §9.5 (Obsidian Projects/longhorn-gdrive-test/capacity-test-BOXP-891.md):
;; one-shot T3 (restore after a relay restart) and T5 (target resync) on the
;; completed backup b1 left by Job capacity-1. T5 is only confirmed afterwards by
;; restore-test-report.bb: the Longhorn API does not tell whether a sync ended. No new data is written to Drive and
;; no backup or volume is deleted; the only new objects are boxp891-<run>-restore
;; and the Pod boxp891-<run>-verify (deleted at the end).
;; Shared helpers come from capacity-test.clj (loaded, not changed: changing it
;; would change the finished Job capacity-1).
;; The result JSON goes to /dev/termination-log (no hashes, tokens, queries).
(ns restore-test
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(load-file (str (io/file (.getParent (io/file *file*)) "capacity-test.clj")))
(alias 'ct 'capacity-test)

(def files-expected 30)
(def restore-secs (* 16 3600))
(def min-blocks 15000)
(def t5-secs 600)
(def max-unread 4) ;; polls, about 1 minute of the 10
(def max-unobserved-secs 75)

;; ---------------------------------------------------------------- pure (tested)

(defn busy-pods
  "Pods that are neither finished nor one of the Pods that always run here."
  [pods {:keys [self relay-label consent-label writer]}]
  (remove (fn [p]
            (let [n (get-in p [:metadata :name])
                  app (str "app=" (get-in p [:metadata :labels :app]))]
              (or (= n self) (= n writer) (= app relay-label) (= app consent-label)
                  (#{"Succeeded" "Failed"} (get-in p [:status :phase])))))
        pods))

(defn source-hashes-ok? [h] (= files-expected (count h)))

(defn t3-verdict
  "§9.5 T3: every file matches, at least 1.0 blocks/s (not rounded up) and the
  verify Pod is confirmed deleted."
  [{:keys [expected actual size secs pod-deleted]}]
  (let [b (ct/->long size)
        raw (when (and b secs (pos? secs)) (/ b (double ct/block-bytes) secs))
        match (and (source-hashes-ok? expected) (= expected actual))]
    {:ok (boolean (and match raw (>= raw 1.0) (true? pod-deleted)))
     :hash_match (boolean match)
     :pod_deleted (true? pod-deleted)
     :files (count actual)
     :blocks_per_sec (ct/blocks-per-sec size secs)
     :secs (when secs (Math/round (double secs)))
     :bytes b}))

(defn poll-off? [target] (= "0s" (:pollInterval target)))

(defn sync-quiet-secs
  "How long the periodic sync must have been off before no sync it asked for can
  still run: 30 backup store commands (§9.5), each stopped by Longhorn after
  backup-execution-timeout minutes. nil when that setting is not known."
  [setting]
  (let [m (ct/->long setting)]
    (when (and m (pos? m)) (* 30 60 m))))

(defn create-refused?
  "The answer says the volume was not created (Longhorn v1.12.2 gives no 4xx after a
  create). No answer, 408 and 5xx do not tell."
  [status]
  (boolean (and status (<= 400 status 499) (not= 408 status))))

(defn restore-ended?
  "§9.5 T5: no restore can still read through the relay. Only a completed
  restore counts: while restoreRequired is true Longhorn keeps the attachment and may
  resume, also from faulted and detached. `vols` is the Longhorn
  volume list; a missing volume is only fine when its create was never sent or refused."
  [vols n create-sent?]
  (and (sequential? vols)
       (if-let [v (first (filter #(= n (:name %)) vols))]
         (and (true? (:restoreInitiated v)) (false? (:restoreRequired v)))
         (not create-sent?))))

(defn relay-settled?
  "§9.5: the relay is up and the restart is over: exactly one Pod is listed (also
  counting those being deleted), Ready and not the one whose delete was asked for."
  [pods old-uid]
  (boolean
   (and (sequential? pods) (= 1 (count pods))
        (let [{:keys [uid deletionTimestamp]} (:metadata (first pods))]
          (and (string? uid) (not= uid old-uid) (nil? deletionTimestamp)
               (some #(and (= "Ready" (:type %)) (= "True" (:status %)))
                     (get-in (first pods) [:status :conditions])))))))

(defn unobserved-secs
  "§9.5 T5: seconds of the window [0, end] (ms, 0 = right before the sync request is
  sent) without an observation. `seen` are the ms at which an answer was received;
  those after the window do not count. A gap over two poll intervals counts without
  the one interval that is normal."
  [seen end]
  (let [ts (concat [0] (filter #(<= 0 % end) seen) [end])]
    (/ (->> (map - (rest ts) ts)
            (filter #(> % 30000))
            (map #(- % 15000))
            (reduce + 0))
       1000.0)))

(defn t5-verdict
  "§9.5 T5, the part seen in the cluster. It never means the sync itself ended:
  :sync stays \"unconfirmed\" until restore-test-report.bb."
  [{:keys [unavailable unread unobserved listed? stored] :or {unread 0 unobserved 0}}]
  (let [blocks (some-> (ct/->long stored) (quot ct/block-bytes))]
    {:cluster_ok (boolean (and (zero? unavailable) (<= unread max-unread)
                              (<= unobserved max-unobserved-secs) listed? blocks (>= blocks min-blocks)))
     :sync "unconfirmed"
     :unavailable_polls unavailable :unread_polls unread
     :unobserved_secs (Math/round (double unobserved)) :b1_listed (boolean listed?) :est_blocks blocks}))

(defn overall [stages]
  (if (and (true? (get-in stages [:t3 :ok])) (true? (get-in stages [:t5 :cluster_ok])))
    "t5_unconfirmed"
    "failed"))

(defn http-rate-limit-count
  "Relay log lines of an HTTP 403/429 answer (not the pacer's own lines)."
  [log-text]
  (->> (str/split-lines (str log-text))
       (filter #(re-find #"(Error|HTTP response code) (403|429)\b" %))
       count))

(defn with-own-pod
  "Create a Pod, run (f uid) and delete exactly that Pod (by uid). When the answer of
  the create is lost, (find!) gives the uid of the Pod this call created, or nil.
  Nothing is deleted when the Pod was not created by this call.
  -> {:value (f uid) :pod-deleted true|false}; when f fails its own step is kept
  and pod_delete is added to the detail if the delete was not confirmed."
  [{:keys [create! find! delete! step]} f]
  (let [{:keys [status] :as r} (try (create!) (catch Exception _ nil))
        _ (when (and status (<= 300 status 499)) (ct/fail! step {:http status}))
        answered (when (and status (<= 200 status 299)) (get-in r [:body :metadata :uid]))
        uid (or answered (find!))]
    (when-not (string? uid)
      (ct/fail! step (cond-> {:detail "create_unconfirmed"} status (assoc :http status))))
    (let [deleted? (fn [] (try (delete! uid) true (catch Exception _ false)))
          v (try (f uid)
                 (catch Throwable e
                   (when (deleted?) (throw e))
                   (let [d (ex-data e)]
                     (ct/fail! (or (:step d) "error")
                               (assoc d :step (or (:step d) "error")
                                      :detail (str/join " " (remove nil? ["pod_delete" (:detail d)])))))))]
      {:value v :pod-deleted (deleted?)})))

(defn pod-hashes
  "Hashes of our verify Pod, nil = not yet; fails when it failed or the name
  now belongs to another Pod."
  [pod uid step read-log]
  (when (and (= 200 (:status pod)) (not= uid (get-in pod [:body :metadata :uid]))) (ct/fail! step))
  (when (= "Failed" (get-in pod [:body :status :phase])) (ct/fail! step))
  (ct/parse-hashes (read-log)))

(defn run-stages
  "preflight, then each [k f]; a failed stage is recorded and does not stop the next."
  [preflight stages]
  (let [attempt (fn [f] (try {:ok-run true :value (f)}
                             (catch clojure.lang.ExceptionInfo e
                               {:step (or (:step (ex-data e)) "error") :http (:http (ex-data e))
                                :detail (ct/safe-detail (:detail (ex-data e)))})
                             (catch Exception _ {:step "error"})))
        p (attempt preflight)]
    (if-not (:ok-run p)
      {:result "failed" :step (:step p) :http (:http p) :detail (:detail p) :stages {}}
      (let [rs (reduce (fn [m [k f]]
                         (let [r (attempt f)]
                           (assoc m k (if (:ok-run r)
                                        (:value r)
                                        (into {:ok false} (filter (comp some? val) (dissoc r :ok-run)))))))
                       {} stages)]
        {:result (overall rs) :step "done" :stages rs}))))

;; ---------------------------------------------------------------- io

(defn quiet
  "f for long polls: a dropped connection counts as 'not yet' (ex-info still fails)."
  [f]
  (fn [] (try (f) (catch clojure.lang.ExceptionInfo e (throw e)) (catch Exception _ nil))))

(defn b1 [] (ct/backup-for (ct/backups-of-src) (:s1 @ct/names) (:target ct/config)))

(defn k8s-items! [step path]
  (let [r (ct/k8s :get path)
        items (get-in r [:body :items])]
    (if (and (= 200 (:status r)) (sequential? items)) items (ct/fail! step {:http (:status r)}))))

(defn read-again
  "(f), read again for up to 2 minutes until it gives a value; nil when it never did (§9.5:
  one failed read must not lose the result of a stage)."
  [f]
  (try (ct/wait-until "read" 120 (quiet f))
       (catch clojure.lang.ExceptionInfo _ nil)))

(defn source-hashes!
  "Hashes the writer Pod logged; only T3 needs them."
  []
  (or (read-again #(let [h (ct/parse-hashes (:raw (ct/k8s :get (ct/ns-path "/pods/" (:write-1 @ct/names) "/log"))))]
                     (when (source-hashes-ok? h) h)))
      (ct/fail! "source_hashes")))

(defn target!
  "The test BackupTarget, nil when it could not be read."
  []
  (let [r (ct/lh :get (str "/v1/backuptargets/" (:target ct/config)))]
    (when (= 200 (:status r)) (:body r))))

(defn wait-sync-quiet!
  "§9.5: the relay is only restarted when no sync can use it (CD-04). Argo CD
  applies the Job and the BackupTarget separately, and Longhorn does not tell when
  a sync ended: the periodic sync must be seen off for long enough."
  []
  (let [step "sync_active"
        need (ct/wait-until step 600
                            (quiet #(let [r (ct/lh :get "/v1/settings/backup-execution-timeout")]
                                      (when (= 200 (:status r)) (sync-quiet-secs (get-in r [:body :value]))))))
        since (atom nil)]
    (ct/log "wait until no sync of" (:target ct/config) "can run:" need "s")
    (ct/wait-until step (+ need 3600)
                   #(let [t (try (target!) (catch Exception _ nil))]
                      (if (and (poll-off? t) (true? (:available t)))
                        (>= (ct/secs-since (swap! since (fn [s] (or s (ct/now-ms))))) need)
                        (reset! since nil))))))

(defn preflight!
  "Checks of what can be seen in the cluster. They do not replace CD-05: the Job was
  started only after CD-05 was lifted (§9.5)."
  [st]
  (wait-sync-quiet!) ;; first: the checks below are done right before the restart
  (ct/log "preflight")
  (let [pods (k8s-items! "pod_list" (ct/ns-path "/pods"))
        busy (busy-pods pods {:self (System/getenv "HOSTNAME") :relay-label (:relay-label ct/config)
                              :consent-label (ct/env "CONSENT_LABEL" "app=longhorn-gdrive-consent")
                              :writer (:write-1 @ct/names)})]
    (when (seq busy) (ct/fail! "busy" {:detail (str/join " " (map #(get-in % [:metadata :name]) busy))})))
  (let [b (b1)]
    (when-not (= :completed (ct/backup-state b)) (ct/fail! "b1_not_ready"))
    (swap! st assoc :b1 b))
  (let [vols (:data (ct/lh-ok! "volume_list" :get "/v1/volumes"))]
    (when-not (sequential? vols) (ct/fail! "volume_list"))
    (when (some #(= (:restore @ct/names) (:name %)) vols) (ct/fail! "restore_exists")))
  (when-not (= 404 (:status (ct/k8s :get (ct/ns-path "/pods/" (:verify @ct/names))))) (ct/fail! "verify_exists")))

(defn relay-pods
  "All relay Pods, nil when they could not be listed."
  []
  (let [r (ct/k8s :get (ct/ns-path "/pods?labelSelector=" (:relay-label ct/config)))]
    (when (= 200 (:status r)) (get-in r [:body :items]))))

(defn restart-relay!
  "§9.5 T3: delete exactly the running relay Pod (by uid, also when an answer is
  lost) and wait for the new one. The uid is kept before the delete is sent."
  [st]
  (let [pods (relay-pods)
        {:keys [name uid]} (:metadata (first pods))]
    (when-not (relay-settled? pods nil) (ct/fail! "relay_restart"))
    (swap! st assoc :relay-old uid)
    (ct/log "restart relay" name)
    (ct/wait-until "relay_restart" 900
                   (quiet #(let [ps (relay-pods)
                                 old (first (filter (fn [p] (= uid (get-in p [:metadata :uid]))) ps))]
                             (when (and old (nil? (get-in old [:metadata :deletionTimestamp])))
                               (ct/k8s :delete (ct/ns-path "/pods/" name)
                                       {:apiVersion "v1" :kind "DeleteOptions" :preconditions {:uid uid}}))
                             (relay-settled? ps uid))))
    (ct/wait-until "relay_not_ready" 900 (quiet #(true? (:available (target!)))))))

(defn wait-relay-settled!
  "Also after a failed T3: the relay may still be restarting (CD-04)."
  [st]
  (ct/wait-until "t5_relay_active" 600 (quiet #(relay-settled? (relay-pods) (:relay-old @st)))))

(defn wait-restore-ended!
  "Also after a T3 timeout: Longhorn goes on restoring through the relay (CD-04)."
  [st]
  (ct/wait-until "t5_restore_active" 600
                 (quiet #(let [r (ct/lh :get "/v1/volumes")]
                           (and (= 200 (:status r))
                                (restore-ended? (get-in r [:body :data]) (:restore @ct/names) (:restore-sent @st)))))))

(defn t5! [st]
  (let [t (:target ct/config)
        ;; Argo CD turns the periodic sync off; until then it could be taken for ours.
        _ (ct/wait-until "t5_poll" 900 (quiet #(poll-off? (target!))))
        ;; kept: the report needs the name, so it must not depend on a read after the sync
        bv (ct/wait-until "t5_backup_volume" 600
                          (quiet #(let [v (ct/src-backup-volume)]
                                    (when (and (string? (:name v)) (ct/->long (:dataStored v))) v))))
        _ (wait-restore-ended! st)
        _ (wait-relay-settled! st)
        t0 (ct/now-ms) ;; before the request: the wait for its answer is not observed
        requested (ct/now)
        ;; every BackupTarget received after the request was sent: all are judged alike
        answers (atom [])
        observe! (fn [target] (when target (swap! answers conj target)) target)]
    (ct/log "sync target" t)
    ;; no answer or a 5xx: it may have arrived, the report tells (never sent twice)
    (let [{:keys [status body]} (try (ct/lh :post (str "/v1/backuptargets/" t "?action=backupTargetSync") {:syncBackupTarget true})
                                     (catch Exception _ nil))]
      (when (and status (<= 300 status 499)) (ct/fail! "t5_sync" {:http status}))
      ;; the answer is the BackupTarget itself
      (when (and status (<= 200 status 299)) (observe! body)))
    (let [answered (ct/now-ms)
          unread (atom 0)
          seen-at (atom [])]
      (while (< (ct/secs-since answered) t5-secs)
        (let [seen (try (observe! (target!)) (catch Exception _ nil))]
          (if (nil? seen)
            (swap! unread inc)
            (swap! seen-at conj (- (ct/now-ms) t0))))
        (ct/sleep!))
      (let [end (observe! (read-again target!))
            _ (when-not (every? poll-off? @answers) (ct/fail! "t5_poll"))
            unavailable (count (remove #(true? (:available %)) @answers))]
        (assoc (t5-verdict {:unavailable unavailable :unread @unread :unobserved (unobserved-secs @seen-at (+ (- answered t0) (* 1000 t5-secs)))
                            :listed? (and (some? end) (some? (read-again b1)))
                            :stored (:dataStored bv)})
               :requested_at requested :b1 (:name (:b1 @st)) :backup_volume (:name bv))))))

(defn verify-hashes! [verify restore]
  (let [path (ct/ns-path "/pods/" (ct/guard-name! verify))
        step "t3_verify"
        owner (str (random-uuid))
        spec (assoc-in (ct/data-pod verify restore (str ct/hash-cmd "; sleep 5") true)
                       [:metadata :labels :boxp891-owner] owner)]
    (ct/log "pod" verify)
    (with-own-pod
      {:step step
       :create! #(ct/k8s :post (ct/ns-path "/pods") spec)
       ;; the answer was lost: the Pod is ours when it has the mark of this process
       :find! (fn []
                (try (ct/wait-until step 120
                                    (quiet #(let [m (get-in (ct/k8s :get path) [:body :metadata])]
                                              (when (= owner (get-in m [:labels :boxp891-owner])) (:uid m)))))
                     (catch clojure.lang.ExceptionInfo _ nil)))
       :delete! (fn [uid]
                  (ct/wait-until "pod_delete" 600
                                 (quiet #(let [_ (ct/k8s :delete path {:apiVersion "v1" :kind "DeleteOptions" :preconditions {:uid uid}})
                                               r (ct/k8s :get path)]
                                           (or (= 404 (:status r))
                                               (and (= 200 (:status r)) (not= uid (get-in r [:body :metadata :uid]))))))))}
      (fn [uid]
        (ct/wait-until step 7200
                       (quiet #(pod-hashes (ct/k8s :get path) uid step
                                           (fn [] (:raw (ct/k8s :get (str path "/log")))))))))))

(defn relay-rate-limits
  "HTTP 403/429 lines in the log of the one Ready relay Pod, or \"unconfirmed\"
  when the log could not be read. Only a note: it never fails the stage."
  []
  (or (try (when-let [pod (ct/relay-ready-pod)]
             (let [r (ct/k8s :get (ct/ns-path "/pods/" pod "/log"))]
               (when (= 200 (:status r)) (http-rate-limit-count (:raw r)))))
           (catch Exception _ nil))
      "unconfirmed"))

(defn t3! [st]
  (let [{:keys [restore verify]} @ct/names
        hashes (source-hashes!)
        _ (restart-relay! st)
        b (:b1 @st)
        url (or (:url b) (ct/fail! "t3_backup_url"))
        t0 (ct/now-ms)]
    (swap! st assoc :restore-sent true)
    (try (ct/create-volume! restore {:fromBackup url})
         (catch clojure.lang.ExceptionInfo e
           (when (create-refused? (:http (ex-data e))) (swap! st assoc :restore-sent false))
           (throw e)))
    (ct/wait-until "t3_restore_timeout" restore-secs
                   (quiet #(ct/restore-done? (:body (ct/lh :get (str "/v1/volumes/" (ct/guard-name! restore)))))))
    (let [secs (ct/secs-since t0)]
      (swap! st assoc :restore-secs (Math/round (double secs)))
      (ct/expose-volume! restore)
      (let [{:keys [value pod-deleted]} (verify-hashes! verify restore)]
        (assoc (t3-verdict {:expected hashes :actual value :size (:size b) :secs secs :pod-deleted pod-deleted})
               :relay_restarted true :rate_limit (relay-rate-limits))))))

(defn -main []
  (let [st (atom {})
        at (ct/now)
        r (run-stages #(preflight! st) [[:t3 #(t3! st)] [:t5 #(t5! st)]])
        res (into {:at at :end (ct/now)} (filter (comp some? val) (assoc r :restore_secs (:restore-secs @st))))
        out (json/generate-string res)]
    (ct/log "RESULT" out)
    (try (spit (:result-file ct/config) out) (catch Exception _ nil))
    (System/exit (if (= "t5_unconfirmed" (:result res)) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
