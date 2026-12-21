;; From repo root: lean --run tests/longhorn-gdrive-test/pack-s3-lean/Compaction.lean | bb tests/longhorn-gdrive-test/pack-s3-lean/replay.bb
(load-file "argoproj/longhorn-gdrive-test/pack/pack-s3.clj")
(alias 'ps 'pack-s3)
(def traces (vec (line-seq (java.io.BufferedReader. *in*))))
(assert (= 256 (count (distinct traces))))
(with-redefs [ps/delete-file! (fn [_]) ps/event! (fn [& _])
              ps/scan-rclone-log! (fn []) ps/snapshot-stats (constantly {})
              ps/now-ms (constantly 2000000)]
  (doseq [trace traces]
    (assert (re-matches #"(?:[01][01][012]){4}" trace))
    (reset! ps/state {:packs {"a" 1 "b" 1} :durable {} :pdel []})
    (doseq [[waiting blocked expected] (partition 3 trace)]
      (swap! ps/state assoc :meta (if (= blocked \1)
                                    {"backupstore/volumes/aa/bb/v/locks/unknown.lck" {}}
                                    {}))
      ;; One scheduling slot for a request or a background tick.
      (if (= waiting \1)
        (ps/with-request (ps/object-info "absent"))
        (ps/tick! (atom {:t 2000000 :stats {}})))
      (assert (= (str expected) (str (count (:packs @ps/state)))) trace))))
(println "256 traces x 4 steps matched")
