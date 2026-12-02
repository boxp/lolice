#!/usr/bin/env bb
;; BOXP-891 §9.5 (Obsidian Projects/longhorn-gdrive-test/capacity-test-BOXP-891.md):
;; one-shot T5 (target resync) and T3 (restore after a relay restart) on the
;; completed backup b1 left by Job capacity-1. No new data is written to Drive and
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
  "§9.5 T3: every file matches and at least 1.0 blocks/s (not rounded up)."
  [{:keys [expected actual size secs]}]
  (let [b (ct/->long size)
        raw (when (and b secs (pos? secs)) (/ b (double ct/block-bytes) secs))
        match (and (source-hashes-ok? expected) (= expected actual))]
    {:ok (boolean (and match raw (>= raw 1.0)))
     :hash_match (boolean match)
     :files (count actual)
     :blocks_per_sec (ct/blocks-per-sec size secs)
     :secs (when secs (Math/round (double secs)))
     :bytes b}))

(defn t5-verdict [{:keys [unavailable listed? stored]}]
  (let [blocks (some-> (ct/->long stored) (quot ct/block-bytes))]
    {:ok (boolean (and (zero? unavailable) listed? blocks (>= blocks min-blocks)))
     :unavailable_polls unavailable :b1_listed (boolean listed?) :est_blocks blocks}))

(defn overall [stages]
  (if (every? #(true? (get-in stages [% :ok])) [:t5 :t3]) "ok" "failed"))

(defn http-rate-limit-count
  "Relay log lines of an HTTP 403/429 answer (not the pacer's own lines)."
  [log-text]
  (->> (str/split-lines (str log-text))
       (filter #(re-find #"(Error|HTTP response code) (403|429)\b" %))
       count))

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

(defn source-hashes []
  (ct/parse-hashes (:raw (ct/k8s :get (ct/ns-path "/pods/" (:write-1 @ct/names) "/log")))))

(defn preflight! [st]
  (ct/log "preflight")
  (let [pods (k8s-items! "pod_list" (ct/ns-path "/pods"))
        busy (busy-pods pods {:self (System/getenv "HOSTNAME") :relay-label (:relay-label ct/config)
                              :consent-label (ct/env "CONSENT_LABEL" "app=longhorn-gdrive-consent")
                              :writer (:write-1 @ct/names)})]
    (when (seq busy) (ct/fail! "busy" {:detail (str/join " " (map #(get-in % [:metadata :name]) busy))})))
  (when-not (= :completed (ct/backup-state (b1))) (ct/fail! "b1_not_ready"))
  (let [vols (:data (ct/lh-ok! "volume_list" :get "/v1/volumes"))]
    (when-not (sequential? vols) (ct/fail! "volume_list"))
    (when (some #(= (:restore @ct/names) (:name %)) vols) (ct/fail! "restore_exists")))
  (let [h (source-hashes)]
    (when-not (source-hashes-ok? h) (ct/fail! "source_hashes"))
    (swap! st assoc :hashes h)))

(defn t5! []
  (let [t (:target ct/config)
        stored (ct/data-stored)]
    (ct/log "sync target" t)
    (ct/lh-ok! "t5_sync" :post (str "/v1/backuptargets/" t "?action=backupTargetSync") {:syncBackupTarget true})
    (let [t0 (ct/now-ms)
          unavailable (atom 0)]
      (while (< (ct/secs-since t0) t5-secs)
        (when-not (true? (:available (:body (ct/lh :get (str "/v1/backuptargets/" t)))))
          (swap! unavailable inc))
        (ct/sleep!))
      (t5-verdict {:unavailable @unavailable :listed? (some? (b1)) :stored stored}))))

(defn relay-rate-limits
  "HTTP 403/429 lines in the log of the one Ready relay Pod, or nil."
  []
  (when-let [pod (ct/relay-ready-pod)]
    (let [r (ct/k8s :get (ct/ns-path "/pods/" pod "/log"))]
      (when (= 200 (:status r)) (http-rate-limit-count (:raw r))))))

(defn t3! [st]
  (let [{:keys [restore verify]} @ct/names
        _ (ct/restart-relay!)
        b (b1)
        url (or (:url b) (ct/fail! "t3_backup_url"))
        t0 (ct/now-ms)]
    (ct/create-volume! restore {:fromBackup url})
    (ct/wait-until "t3_restore_timeout" restore-secs
                   (quiet #(ct/restore-done? (:body (ct/lh :get (str "/v1/volumes/" (ct/guard-name! restore)))))))
    (let [secs (ct/secs-since t0)]
      (swap! st assoc :restore-secs (Math/round (double secs)))
      (ct/expose-volume! restore)
      (let [h (try (ct/run-pod-until-hashes! verify restore (str ct/hash-cmd "; sleep 5") true "t3_verify")
                   (finally (try (ct/delete-pod! verify) (catch Exception _ nil))))]
        (assoc (t3-verdict {:expected (:hashes @st) :actual h :size (:size b) :secs secs})
               :relay_restarted true :rate_limit (relay-rate-limits))))))

(defn -main []
  (let [st (atom {})
        at (ct/now)
        r (run-stages #(preflight! st) [[:t5 t5!] [:t3 #(t3! st)]])
        res (into {:at at :end (ct/now)} (filter (comp some? val) (assoc r :restore_secs (:restore-secs @st))))
        out (json/generate-string res)]
    (ct/log "RESULT" out)
    (try (spit (:result-file ct/config) out) (catch Exception _ nil))
    (System/exit (if (= "ok" (:result res)) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
