#!/usr/bin/env bb
;; BOXP-1095: one-shot test Job boxp1095-d2 (Obsidian Projects/longhorn-gdrive-test/spec.md §7.10).
;; The largest scale that fits the existing Drive test quota (b1 33.16 GB + this test <= 45 GB):
;; stage A = one 12 GiB volume with ~5.7 GiB of synthetic data (full backup, two scattered
;; incremental generations, full-loss restart of the adapter, full restore, deletion of the
;; oldest generation, restore of the remaining one); stage B = two volumes backed up and
;; restored at the same time. Through the unchanged pack-s3 adapter / BackupTarget
;; gdrive-pack-1091. Reuses the helpers of d1.clj (same directory); only boxp1091-d2-*
;; volumes/PVs/PVCs/Pods and the adapter Pod are ever created or deleted.
;; The result JSON (numbers, booleans and step names only) goes to /dev/termination-log.
(ns d2
  (:require [cheshire.core :as json]
            [clojure.string :as str])
  (:import (java.time ZoneOffset ZonedDateTime)))

(load-file (str (or (System/getenv "D2_DIR")
                    (some-> *file* java.io.File. .getParentFile .getPath)
                    "/app")
                "/d1.clj"))

(def mib (* 1024 1024))
(def gib (* 1024 mib))
(def drive-cap 10000000000)

;; ---------------------------------------------------------------- pure (tested in d2-test.bb)

(defn d2-names [run-id]
  (when-not (and (string? run-id) (re-matches #"[a-z0-9]{1,8}" run-id)) (d1/fail! "name_guard"))
  (let [p (str d1/prefix run-id "-")]
    (into {} (for [k [:a :ra3 :ra2 :wa1 :wa2 :wa3 :va3 :va2 :pb1 :pb2 :rb1 :rb2 :wb1 :wb2 :vb1 :vb2]]
               [k (d1/guard-name! (str p (name k)))]))))

(defn start-allowed?
  "§7.10.1-2: start only 03:45-18:45 UTC (a 5 h deadline then ends before 23:45)."
  [hhmm]
  (<= 345 hhmm 1845))

(defn over-cap? "§7.10.1-3" [stats] (> (or (:pack_bytes stats) 0) drive-cap))

(defn scatter-offsets
  "§7.10.1-5: [file MiB-offset] for r0..r4 at MiB (20j + shift), j = 0..49."
  [shift]
  (vec (for [f (range 5) j (range 50)] [f (+ (* 20 j) shift)])))

(defn scatter-script [shift]
  (str/join "; " (for [[f off] (scatter-offsets shift)]
                   (str "dd if=/dev/urandom of=/data/r" f ".bin bs=4096 seek=" (* off 256)
                        " count=1 conv=notrunc 2>/dev/null"))))

(defn log-append-bytes
  "Bytes `seq from to` prints (decimal digits + newline per line)."
  [from to]
  (reduce + 0 (for [d (range 1 19)
                    :let [lo (max from (long (Math/pow 10 (dec d)))) hi (min to (dec (long (Math/pow 10 d))))]
                    :when (<= lo hi)]
                (* (inc (- hi lo)) (inc d)))))

(defn a2-changed [] (+ (* 250 4096) (* 256 mib) (log-append-bytes 30000001 31000000)))
(defn a3-changed [] (+ (* 250 4096) (* 128 mib)))

(defn amp [newly changed]
  (when (and (number? newly) (number? changed) (pos? changed))
    (/ (Math/round (* 100.0 (/ (double newly) changed))) 100.0)))

(defn overall "§7.10.1-7" [{:keys [a-ok b-ok]}]
  (cond (and a-ok b-ok) "ok" a-ok "partial" :else "failed"))

(defn summary [st]
  (let [{:keys [result step b_step at a b drive cleanup http detail]} st]
    (cond-> {:result result :step step :at at :end (str (java.time.Instant/now))
             :a a :b b :drive drive :cleanup (or cleanup "kept")}
      b_step (assoc :b_step b_step)
      http (assoc :http http)
      detail (assoc :detail (d1/safe-detail detail)))))

;; ---------------------------------------------------------------- io

(def names (delay (d2-names (:run-id d1/config))))
(def created (atom {:pods #{} :volumes #{}}))
(def log d1/log)

(defn hhmm-now [] (let [t (ZonedDateTime/now ZoneOffset/UTC)] (+ (* 100 (.getHour t)) (.getMinute t))))

(defn stats! [st]
  (let [s (d1/adapter-stats)]
    (d1/drive-acc! st s)
    (when s
      (swap! st update :drive (fn [d] (merge-with max d {:pack_bytes_max (or (:pack_bytes s) 0)}))))
    s))

(defn create-volume! [n size-bytes extra]
  (d1/guard-name! n)
  (log "create volume" n)
  (swap! created update :volumes conj n)
  (d1/lh-ok! "volume_create" :post "/v1/volumes"
             (merge {:name n :size (str size-bytes) :numberOfReplicas 1 :accessMode "rwo" :frontend "blockdev"
                     :dataEngine "v1" :backupTargetName (:target d1/config)} extra)))

(defn run-pod! [pod pvc script read-only? step]
  (swap! created update :pods conj pod)
  (d1/run-pod-until-hashes! pod pvc script read-only? step))

(defn delete-pod! [pod]
  (d1/delete-pod! pod)
  (swap! created update :pods disj pod))

(defn delete-volume! [n]
  (d1/delete-volume! n)
  (swap! created update :volumes disj n))

(defn backups-of [vol]
  (get-in (d1/lh :post (str "/v1/backupvolumes/" vol "?action=backupListByVolume") {:name vol}) [:body :data]))

(defn backup-of [vol snap]
  (->> (backups-of vol) (filter #(and (= snap (:snapshotName %)) (= (:target d1/config) (:backupTargetName %)))) first))

(defn backup-volume-of [vol]
  (->> (get-in (d1/lh :get "/v1/backupvolumes") [:body :data])
       (filter #(and (= vol (:volumeName %)) (= (:target d1/config) (:backupTargetName %))))
       first))

(defn snapshot! [vol snap step]
  (d1/guard-name! vol)
  (d1/lh-ok! (str step "_snapshot") :post (str "/v1/volumes/" vol "?action=snapshotCreate") {:name snap})
  (d1/wait-until (str step "_snapshot_timeout") 600
                 #(let [r (d1/lh :post (str "/v1/volumes/" vol "?action=snapshotCRGet") {:name snap})]
                    (and (<= 200 (:status r) 299) (true? (:readyToUse (:body r)))))))

(defn start-backup! [vol snap step]
  (log "backup" vol snap)
  (loop [n 1]
    (let [r (d1/lh :post (str "/v1/volumes/" vol "?action=snapshotBackup") {:name snap})]
      (when-not (<= 200 (:status r) 299)
        (if (>= n 5)
          (d1/fail! (str step "_start") {:http (:status r) :detail (d1/safe-detail (get-in r [:body :message]))})
          (do (Thread/sleep (long (:retry-ms d1/config)))
              (when-not (backup-of vol snap) (recur (inc n)))))))))

(defn wait-backups!
  "Wait for every [vol snap step t0] to complete; §7.10.1-3 cap check on each poll."
  [st jobs secs]
  (let [done (atom {})]
    (d1/wait-until (str (nth (first jobs) 2) "_timeout") secs
                   (fn []
                     (when (over-cap? (stats! st)) (d1/fail! "drive_cap"))
                     (doseq [[vol snap step t0] jobs :when (not (contains? @done step))]
                       (let [b (backup-of vol snap)]
                         (case (d1/backup-state b)
                           :completed (swap! done assoc step {:backup b :secs (d1/secs-since t0)})
                           :error (d1/fail! (str step "_error") {:detail (d1/safe-detail (:error b))})
                           nil)))
                     (when (= (count jobs) (count @done)) @done)))))

(defn backup-row [name {:keys [backup secs]} changed]
  (let [newly (d1/->long (:newlyUploadDataSize backup))]
    (cond-> {:name name :newly newly :size (d1/->long (:size backup))
             :secs (Math/round (double secs)) :mibps (d1/mibps newly secs)}
      changed (assoc :amp (amp newly changed)))))

(defn timed-backup! [st vol snap step]
  (snapshot! vol snap step)
  (let [t0 (d1/now-ms)]
    (start-backup! vol snap step)
    (get (wait-backups! st [[vol snap step t0]] 10800) step)))

(defn delete-backup! [vol b]
  (when-not (and (= vol (:volumeName b)) (= (:target d1/config) (:backupTargetName b))) (d1/fail! "name_guard"))
  (let [bv (or (backup-volume-of vol) (d1/fail! "backup_volume_missing"))]
    (log "delete backup" (:name b))
    (d1/lh-ok! "backup_delete" :post (str "/v1/backupvolumes/" (:name bv) "?action=backupDelete") {:name (:name b)})
    (d1/wait-until "backup_delete_timeout" 1800 #(not-any? (fn [x] (= (:name b) (:name x))) (backups-of vol)))))

(defn delete-backup-volume! [vol]
  (when-let [bv (backup-volume-of vol)]
    (when-not (and (str/starts-with? (str (:name bv)) d1/prefix) (= (:target d1/config) (:backupTargetName bv)))
      (d1/fail! "name_guard"))
    (log "delete backup volume" (:name bv))
    (d1/lh :delete (str "/v1/backupvolumes/" (:name bv)))
    (d1/wait-until "backup_volume_delete" 1800 #(nil? (backup-volume-of vol)))))

(defn restore-start! [vol size b gen]
  (create-volume! vol size
                  {:fromBackup (or (:url b) (d1/fail! (str "restore_" gen "_url")))}))

(defn verify-restore! [vol pod expected gen secs data-bytes]
  (d1/expose-volume! vol)
  (let [h (run-pod! pod vol (str d1/hash-cmd "; sleep 5") true (str "restore_" gen "_verify"))
        ok (and (seq expected) (= expected h))]
    (delete-pod! pod)
    (when-not ok (d1/fail! (str "hash_mismatch_" gen)))
    {:gen gen :secs (Math/round (double secs)) :mibps (d1/mibps data-bytes secs) :files (count h) :hash_match true}))

(defn timed-restore! [vol size b pod expected gen data-bytes]
  (let [t0 (d1/now-ms)]
    (restore-start! vol size b gen)
    (d1/wait-volume vol d1/restore-done? (str "restore_" gen "_timeout") 10800)
    (verify-restore! vol pod expected gen (d1/secs-since t0) data-bytes)))

;; ---------------------------------------------------------------- data (§7.10.1-5/6)

(def keep-hash (str "sync; " d1/hash-cmd d1/hold))

(def write-a1
  (str "set -e; for f in 0 1 2 3 4; do head -c " gib " /dev/urandom > /data/r$f.bin; done; "
       "seq 1 30000000 > /data/log.txt; mkdir -p /data/small; i=0; "
       "while [ $i -lt 10000 ]; do head -c 8192 /dev/urandom > /data/small/f$i; i=$((i+1)); done; " keep-hash))

(def write-a2
  (str "set -e; " (scatter-script 1) "; head -c " (* 256 mib) " /dev/urandom > /data/d.bin; "
       "i=0; while [ $i -lt 2000 ]; do rm -f /data/small/f$i; i=$((i+1)); done; "
       "seq 30000001 31000000 >> /data/log.txt; " keep-hash))

(def write-a3
  (str "set -e; " (scatter-script 11) "; head -c " (* 128 mib) " /dev/urandom > /data/e.bin; " keep-hash))

(def write-b
  (str "set -e; for f in 0 1; do head -c " gib " /dev/urandom > /data/r$f.bin; done; " keep-hash))

;; data size of A at generation n (for restore MiB/s)
(def a1-bytes (+ (* 5 gib) (log-append-bytes 1 30000000) (* 10000 8192)))
(def a2-bytes (+ a1-bytes (* 256 mib) (- (* 2000 8192)) (log-append-bytes 30000001 31000000)))
(def a3-bytes (+ a2-bytes (* 128 mib)))

;; ---------------------------------------------------------------- stages

(defn stage-a! [st]
  (let [{:keys [a ra3 ra2 wa1 wa2 wa3 va3 va2]} @names
        row! (fn [r] (swap! st update-in [:a :backups] (fnil conj []) r))]
    (create-volume! a (* 12 gib) {})
    (d1/wait-volume a #(= "detached" (:state %)) "a_volume_create" 600)
    (d1/expose-volume! a)
    ;; §7.10.1-8: the writer pod keeps the volume attached (hold) until its backup is done;
    ;; once the CSI user is gone Longhorn detaches it and snapshotCreate is refused.
    (let [h1 (run-pod! wa1 a write-a1 false "a_write_1")
          b1 (timed-backup! st a (str a "-s1") "ba1")
          _ (delete-pod! wa1)
          _ (row! (backup-row "ba1" b1 nil))
          h2 (run-pod! wa2 a write-a2 false "a_write_2")
          b2 (timed-backup! st a (str a "-s2") "ba2")
          _ (delete-pod! wa2)
          _ (row! (backup-row "ba2" b2 (a2-changed)))
          h3 (run-pod! wa3 a write-a3 false "a_write_3")
          b3 (timed-backup! st a (str a "-s3") "ba3")
          _ (delete-pod! wa3)
          _ (row! (backup-row "ba3" b3 (a3-changed)))]
      (Thread/sleep 20000)
      ;; A4 full-loss restart
      (let [before (stats! st)
            {:keys [boot]} (d1/kill-adapter! "a_rebuild_restart")
            ok (and (= (:packs before) (:packs boot)) (= (:live_blocks before) (:blocks boot)))]
        (swap! st assoc-in [:a :rebuild] {:ok ok :secs (:secs boot) :packs (:packs boot) :blocks (:blocks boot)})
        (when-not ok (d1/fail! "rebuild_mismatch")))
      ;; A5 full restore
      (swap! st update-in [:a :restores] (fnil conj []) (timed-restore! ra3 (* 12 gib) (:backup b3) va3 h3 "ra3" a3-bytes))
      (delete-volume! ra3)
      ;; A6 delete the oldest generation
      (let [before (stats! st)
            pod (d1/ready-adapter)
            n-compact (count (filter #(= "compact" (:ev %)) (:events (d1/adapter-log pod))))]
        (delete-backup! a (:backup b1))
        (let [c (try (d1/wait-until "compact_timeout" 900
                                    #(let [evs (filter (fn [e] (= "compact" (:ev e))) (:events (d1/adapter-log pod)))]
                                       (when (> (count evs) n-compact) (last evs))))
                     (catch clojure.lang.ExceptionInfo _ nil))
              after (stats! st)]
          (swap! st assoc-in [:a :gc] {:packs_before (:packs before) :packs_after (:packs after)
                                      :bytes_before (:pack_bytes before) :bytes_after (:pack_bytes after)
                                      :live_bytes_after (:live_block_bytes after) :compacted (some? c)})))
      ;; A7 remaining generation
      (swap! st update-in [:a :restores] conj (timed-restore! ra2 (* 12 gib) (:backup b2) va2 h2 "ra2" a2-bytes))
      (delete-volume! ra2)
      ;; A8 cleanup of stage A
      (delete-volume! a)
      (delete-backup-volume! a)
      (d1/wait-until "cleanup_a" 1800 #(let [s (stats! st)] (and (zero? (:live_blocks s)) (zero? (:packs s)))))
      (swap! st assoc :a-ok true))))

(defn stage-b! [st]
  (let [{:keys [pb1 pb2 rb1 rb2 wb1 wb2 vb1 vb2]} @names
        vols [[pb1 wb1 rb1 vb1 "bb1" "rb1"] [pb2 wb2 rb2 vb2 "bb2" "rb2"]]]
    (doseq [[v] vols]
      (create-volume! v (* 4 gib) {}))
    (doseq [[v] vols]
      (d1/wait-volume v #(= "detached" (:state %)) "b_volume_create" 600)
      (d1/expose-volume! v))
    ;; §7.10.1-8: both writer pods hold their volumes until both backups are done.
    (let [hs (vec (for [[v w] vols] (run-pod! w v write-b false "b_write")))
          _ (doseq [[v] vols] (snapshot! v (str v "-s1") "b"))
          t0 (d1/now-ms)
          jobs (vec (for [[v _ _ _ step] vols]
                      (let [t (d1/now-ms)] (start-backup! v (str v "-s1") step) [v (str v "-s1") step t])))
          done (wait-backups! st jobs 10800)
          _ (doseq [[_ w] vols] (delete-pod! w))
          wall (d1/secs-since t0)
          rows (vec (for [[_ _ _ _ step] vols] (backup-row step (get done step) nil)))
          total (reduce + 0 (keep :newly rows))]
      (swap! st assoc :b {:backups rows :wall_secs (Math/round wall) :agg_mibps (d1/mibps total wall)})
      ;; concurrent restore
      (let [t1 (d1/now-ms)]
        (doseq [[_ _ r _ step] vols]
          (restore-start! r (* 4 gib) (:backup (get done step)) (str "b_" step)))
        (doseq [[_ _ r] vols]
          (d1/wait-volume r d1/restore-done? "b_restore_timeout" 10800))
        (let [rwall (d1/secs-since t1)
              rs (vec (for [[[_ _ r vp _ gen] h] (map vector vols hs)]
                        (let [res (verify-restore! r vp h gen rwall (* 2 gib))]
                          (delete-volume! r)
                          res)))]
          (swap! st update :b assoc :restore_wall_secs (Math/round rwall) :restores rs)))
      (doseq [[v] vols] (delete-volume! v) (delete-backup-volume! v))
      (swap! st assoc :b-ok true))))

(defn cleanup! [st]
  (doseq [p (:pods @created)] (try (delete-pod! p) (catch Exception _ nil)))
  (doseq [v (:volumes @created)] (try (delete-volume! v) (catch Exception _ nil)))
  (doseq [k [:a :pb1 :pb2]] (try (delete-backup-volume! (get @names k)) (catch Exception _ nil)))
  (try
    (d1/wait-until "cleanup" 1800 #(let [s (stats! st)] (and s (zero? (:live_blocks s)) (zero? (:packs s)))))
    (Thread/sleep 30000)
    (let [{:keys [boot]} (d1/kill-adapter! "cleanup_restart")]
      (swap! st assoc :cleanup (if (and (zero? (:packs boot)) (zero? (:blocks boot)) (zero? (:meta boot))
                                        (empty? (:pods @created)) (empty? (:volumes @created)))
                                 "ok" "ng")))
    (catch Exception _ (swap! st assoc :cleanup "ng"))))

(defn err! [st e]
  (swap! st merge (select-keys (ex-data e) [:http :detail]) {:step (or (:step (ex-data e)) "error")}))

(defn -main []
  (let [st (atom {:at (str (java.time.Instant/now)) :step "start"})]
    (if-not (start-allowed? (hhmm-now))
      (swap! st assoc :result "skipped" :step "window")
      (do
        (try
          (d1/wait-until "target_not_ready" 900
                         #(true? (:available (:body (d1/lh :get (str "/v1/backuptargets/" (:target d1/config)))))))
          (let [pod (d1/wait-adapter! "adapter_not_ready" nil)
                boot (d1/last-event (d1/adapter-log pod) "boot")]
            (when-not (and (zero? (or (:packs boot) -1)) (zero? (or (:meta boot) -1)))
              (swap! st assoc :cleanup "kept")
              (d1/fail! "store_not_empty")))
          (stage-a! st)
          (try (stage-b! st)
               (catch Exception e (swap! st assoc :b_step (or (:step (ex-data e)) "error"))))
          (swap! st assoc :step "done")
          (catch Exception e (err! st e)))
        (when-not (= "kept" (:cleanup @st)) (cleanup! st))
        (swap! st assoc :result (overall @st))))
    (let [out (json/generate-string (summary @st))]
      (log (str "D2-RESULT " out))
      (try (spit (:result-file d1/config) out) (catch Exception _ nil))
      (System/exit (if (#{"ok" "partial"} (:result @st)) 0 1)))))

(when (= *file* (System/getProperty "babashka.file")) (-main))
