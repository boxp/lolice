#!/usr/bin/env bb
;; BOXP-891 §9.5 (Obsidian Projects/longhorn-gdrive-test/capacity-test-BOXP-891.md):
;; pure parts of the restore Job. Expected values come from the spec examples.
;; Real Longhorn / Drive behaviour is only observable from the Job result.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str])
(load-file "argoproj/longhorn-gdrive-test/scripts/restore-test.clj")
(alias 'rt 'restore-test)
(alias 'ct 'capacity-test)

(defn hashes [n] (mapv #(format "%064x  f%02d.bin" % %) (range 1 (inc n))))
(def h30 (hashes 30))
(def size 33155973120)

(deftest t3
  (testing "size=33155973120: 15810 s -> 1.0 ok; 16000 s -> 0.99 not ok but the hash match is kept"
    (let [a (rt/t3-verdict {:expected h30 :actual h30 :size (str size) :secs 15810.0 :pod-deleted true})
          b (rt/t3-verdict {:expected h30 :actual h30 :size (str size) :secs 16000.0 :pod-deleted true})]
      (is (true? (:ok a)))
      (is (= 1.0 (:blocks_per_sec a)))
      (is (false? (:ok b)))
      (is (= 0.99 (:blocks_per_sec b)))
      (is (true? (:hash_match b)))))
  (testing "the verdict is not rounded up (15840 s is 0.998)"
    (is (false? (:ok (rt/t3-verdict {:expected h30 :actual h30 :size size :secs 15840.0 :pod-deleted true})))))
  (testing "one wrong or missing file, or unknown speed -> not ok"
    (is (false? (:hash_match (rt/t3-verdict {:expected h30 :actual (assoc h30 0 "x") :size size :secs 100.0}))))
    (is (false? (:hash_match (rt/t3-verdict {:expected (hashes 29) :actual (hashes 29) :size size :secs 100.0}))))
    (is (false? (:ok (rt/t3-verdict {:expected h30 :actual h30 :size nil :secs 100.0 :pod-deleted true})))))
  (testing "a verify Pod not confirmed deleted -> not ok, the measurements stay"
    (doseq [d [false nil]]
      (let [v (rt/t3-verdict {:expected h30 :actual h30 :size size :secs 15810.0 :pod-deleted d})]
        (is (false? (:ok v)))
        (is (true? (:hash_match v)))
        (is (= 1.0 (:blocks_per_sec v)))
        (is (false? (:pod_deleted v)))
        (is (= "failed" (:result (rt/run-stages (constantly nil) [[:t3 (constantly v)] [:t5 (constantly {:cluster_ok true})]]))))))))

(deftest t5
  (is (true? (:cluster_ok (rt/t5-verdict {:unavailable 0 :listed? true :stored (str size)}))))
  (is (= 15810 (:est_blocks (rt/t5-verdict {:unavailable 0 :listed? true :stored size}))))
  (testing "time without an observation: 75 s is the most"
    (is (true? (:cluster_ok (rt/t5-verdict {:unavailable 0 :unobserved 75 :listed? true :stored size}))))
    (is (false? (:cluster_ok (rt/t5-verdict {:unavailable 0 :unobserved 75.1 :listed? true :stored size})))))
  (is (false? (:cluster_ok (rt/t5-verdict {:unavailable 1 :listed? true :stored size}))))
  (is (false? (:cluster_ok (rt/t5-verdict {:unavailable 0 :listed? false :stored size}))))
  (is (false? (:cluster_ok (rt/t5-verdict {:unavailable 0 :listed? true :stored nil}))))
  (is (false? (:cluster_ok (rt/t5-verdict {:unavailable 0 :listed? true :stored (* 14999 2097152)})))))

(deftest poll
  (is (true? (rt/poll-off? {:pollInterval "0s"})))
  (is (false? (rt/poll-off? {:pollInterval "10m0s"})))
  (is (false? (rt/poll-off? {})))
  (testing "applying the manifests starts nothing and keeps the periodic sync; the start PR changes both (CD-05)"
    (let [value (fn [f k] (second (re-find (re-pattern (str "(?m)^  " k ": (\\S+)$"))
                                           (slurp (str "argoproj/longhorn-gdrive-test/" f)))))]
      (is (= ["true" "10m0s"]
             [(value "restore-test-job.yaml" "suspend") (value "target/backup-target.yaml" "pollInterval")])))))

(defn pod [n app phase] {:metadata {:name n :labels {:app app}} :status {:phase phase}})
(def allow {:self "restore-1-abc" :relay-label "app=boxp891-rclone-s3" :consent-label "app=longhorn-gdrive-consent" :writer "boxp891-c1-write-1"})
(def standing [(pod "restore-1-abc" "boxp891-capacity-test" "Running")
               (pod "rclone-s3-1" "boxp891-rclone-s3" "Running")
               (pod "consent-1" "longhorn-gdrive-consent" "Running")
               (pod "boxp891-c1-write-1" "boxp891-data" "Running")
               (pod "capacity-1-gqjj7" "boxp891-capacity-test" "Failed")])

(deftest busy
  (is (empty? (rt/busy-pods standing allow)))
  (is (= ["boxp891-b1-write"] (map #(get-in % [:metadata :name]) (rt/busy-pods (conj standing (pod "boxp891-b1-write" "boxp891-data" "Running")) allow))))
  (is (= 1 (count (rt/busy-pods (conj standing (pod "block-compare-1-x" "boxp891-capacity-test" "Pending")) allow))))
  (is (empty? (rt/busy-pods (conj standing (pod "block-compare-1-x" "boxp891-capacity-test" "Succeeded")) allow))))

(deftest stages
  (testing "preflight stops everything; nothing runs"
    (let [ran (atom [])
          r (rt/run-stages #(ct/fail! "busy") [[:t5 #(swap! ran conj :t5)]])]
      (is (= "failed" (:result r)))
      (is (= "busy" (:step r)))
      (is (empty? @ran))))
  (testing "a failed T3 does not lose T5; the Job alone never says ok for T5"
    (let [r (rt/run-stages (constantly nil) [[:t3 (constantly {:ok true})] [:t5 #(ct/fail! "t5_sync" {:http 500})]])]
      (is (= "failed" (:result r)))
      (is (= {:ok false :step "t5_sync" :http 500} (get-in r [:stages :t5])))
      (is (true? (get-in r [:stages :t3 :ok]))))
    (is (= "t5_unconfirmed" (:result (rt/run-stages (constantly nil) [[:t5 (constantly {:cluster_ok true})] [:t3 (constantly {:ok true})]]))))
    (is (= "failed" (:result (rt/run-stages (constantly nil) [[:t5 (constantly {:cluster_ok true})] [:t3 #(throw (Exception. "x"))]]))))))

(deftest rate-limit-lines
  (is (= 2 (rt/http-rate-limit-count "Error 403: x\nHTTP response code 429\npacer: Rate limited, increasing sleep\nError 500")))
  (is (= 0 (rt/http-rate-limit-count nil))))

(deftest t3-relay-log
  (testing "the 403/429 count never changes the T3 result; not read -> unconfirmed, not 0"
    (let [run (fn [relay-pod k8s]
                (with-redefs [rt/restart-relay! (constantly nil)
                              rt/source-hashes! (constantly h30)
                              ct/create-volume! (constantly nil)
                              ct/wait-until (constantly true)
                              ct/secs-since (constantly 15810.0)
                              ct/expose-volume! (constantly nil)
                              rt/verify-hashes! (constantly {:value h30 :pod-deleted true})
                              ct/relay-ready-pod relay-pod
                              ct/k8s k8s]
                  (get-in (rt/run-stages (constantly nil) [[:t3 #(rt/t3! (atom {:b1 {:url "s3://b1" :size (str size)}}))]]) [:stages :t3])))
          throws (fn [& _] (throw (java.io.IOException. "reset")))
          relay (constantly "rclone-s3-1")
          log (fn [status raw] (constantly {:status status :raw raw}))]
      (doseq [[relay-pod k8s expected] [[relay throws "unconfirmed"]
                                        [throws throws "unconfirmed"]
                                        [(constantly nil) throws "unconfirmed"]
                                        [relay (log 500 "x") "unconfirmed"]
                                        [relay (log 200 "Error 403: x") 1]
                                        [relay (log 200 "ok") 0]]]
        (let [r (run relay-pod k8s)]
          (is (true? (:ok r)))
          (is (true? (:hash_match r)))
          (is (= 1.0 (:blocks_per_sec r)))
          (is (= expected (:rate_limit r))))))))

(defn relay-pod [uid ready & [deleting]]
  {:metadata (cond-> {:name (str "rclone-s3-" uid) :uid uid} deleting (assoc :deletionTimestamp "2026-12-03T10:00:00Z"))
   :status {:conditions [{:type "Ready" :status ready}]}})

(deftest t5-needs-the-restore-ended
  (let [posts (atom 0)
        clock (atom 0)
        vol (fn [m] (merge {:name "boxp891-c1-restore"} m))
        run (fn [{:keys [create vols relay]}]
              (reset! posts 0)
              (with-redefs [rt/restart-relay! (or relay (constantly nil))
                            ct/k8s (constantly {:status 200 :body {:items [(relay-pod "new" "True")]}})
                            rt/b1 (constantly {:name "b1" :url "s3://b1" :size (str size)})
                            ct/create-volume! (or create (constantly nil))
                            ct/wait-until (fn [step _ f] (if (= step "t3_restore_timeout") (ct/fail! step) (or (f) (ct/fail! step))))
                            ct/now-ms (fn [] @clock)
                            ct/sleep! (fn [] (swap! clock + 15000))
                            rt/source-hashes! (constantly h30)
                            ct/src-backup-volume (constantly {:name "bv-1" :dataStored (str size)})
                            ct/lh (fn [m path & _]
                                    (cond (= path "/v1/volumes") (vols)
                                          (= m :post) (do (swap! posts inc) {:status 200 :body {:pollInterval "0s" :available true}})
                                          :else {:status 200 :body {:pollInterval "0s" :available true}}))]
                (let [st (atom {:b1 {:name "b1" :url "s3://b1" :size (str size)}})
                      r (rt/run-stages (constantly nil) [[:t3 #(rt/t3! st)] [:t5 #(rt/t5! st)]])]
                  [@posts (get-in r [:stages :t3 :step]) (get-in r [:stages :t5 :step]) (get-in r [:stages :t5 :cluster_ok])])))
        listed (fn [& vs] (constantly {:status 200 :body {:data (vec vs)}}))
        other {:name "boxp891-c1-src" :restoreInitiated true :restoreRequired false}
        refused [0 "t3_restore_timeout" "t5_restore_active" nil]
        synced [1 "t3_restore_timeout" nil true]]
    (testing "a restore that may still read from the relay: no resync"
      (doseq [v [{:state "attached" :robustness "degraded" :restoreInitiated true :restoreRequired true}
                 {:state "detached" :robustness "unknown" :restoreInitiated true :restoreRequired true}
                 {:state "creating" :robustness "unknown" :restoreInitiated false :restoreRequired false}
                 {:state "attached" :robustness "faulted" :restoreInitiated true :restoreRequired true}
                 ;; Longhorn keeps the restore attachment and may salvage it
                 {:state "detached" :robustness "faulted" :restoreInitiated true :restoreRequired true}
                 {:state "detached" :robustness "faulted"}
                 {:state "detached" :robustness "unknown"}]]
        (is (= refused (run {:vols (listed other (vol v))})) (pr-str v))))
    (testing "completed: resync"
      (doseq [v [{:state "detached" :robustness "unknown" :restoreInitiated true :restoreRequired false}
                 {:state "attached" :robustness "healthy" :restoreInitiated true :restoreRequired false}
                 {:state "detached" :robustness "faulted" :restoreInitiated true :restoreRequired false}]]
        (is (= synced (run {:vols (listed other (vol v))})) (pr-str v))))
    (testing "the list cannot be read"
      (is (= refused (run {:vols (constantly {:status 500 :body nil})})))
      (is (= refused (run {:vols (fn [] (throw (java.io.IOException. "reset")))}))))
    (testing "not listed: only fine when the create was never sent"
      (is (= [0 "error" "t5_restore_active" nil]
             (run {:create (fn [& _] (throw (java.io.IOException. "reset"))) :vols (listed other)})))
      (doseq [[http listed-vol expected] [[404 nil [1 "volume_create" nil true]]
                                          [409 nil [1 "volume_create" nil true]]
                                          [429 nil [1 "volume_create" nil true]]
                                          [400 {:state "attached" :restoreInitiated true :restoreRequired true}
                                           [0 "volume_create" "t5_restore_active" nil]]
                                          [500 nil [0 "volume_create" "t5_restore_active" nil]]
                                          [408 nil [0 "volume_create" "t5_restore_active" nil]]]]
        (is (= expected (run {:create (fn [& _] (ct/fail! "volume_create" {:http http}))
                              :vols (apply listed (cond-> [other] listed-vol (conj (vol listed-vol))))}))
            (str http)))
      (is (= [1 "relay_restart" nil true]
             (run {:relay (fn [_] (ct/fail! "relay_restart")) :vols (listed other)}))))))

(deftest t5-needs-the-relay-restarted
  ;; after-ms of the applied delete -> the Pods that are listed
  (let [old (relay-pod "old" "True")
        run (fn [{:keys [pods applies lost list-status start]}]
              (let [clock (atom 0) gone (atom nil) deletes (atom []) posts (atom []) created (atom [])]
                (with-redefs [ct/now-ms (fn [] @clock)
                              ct/sleep! (fn [] (swap! clock + 15000))
                              rt/b1 (constantly {:name "b1" :url "s3://b1" :size (str size)})
                              ct/create-volume! (fn [& _] (swap! created conj @clock) (ct/fail! "volume_create"))
                              rt/source-hashes! (constantly h30)
                              ct/src-backup-volume (constantly {:name "bv-1" :dataStored (str size)})
                              ct/k8s (fn [m path & [body]]
                                       (if (= m :delete)
                                         (do (swap! deletes conj [(last (str/split path #"/")) (get-in body [:preconditions :uid])])
                                             (when (and applies (nil? @gone)) (reset! gone @clock))
                                             (if lost (throw (java.io.IOException. "reset")) {:status 200}))
                                         (if (and list-status @gone)
                                           {:status list-status :body nil}
                                           {:status 200 :body {:items (if @gone (pods (- @clock @gone)) (or start [old]))}})))
                              ct/lh (fn [m path & _]
                                      (cond (= path "/v1/volumes")
                                            {:status 200 :body {:data [{:name "boxp891-c1-restore" :restoreInitiated true :restoreRequired false}]}}
                                            (= m :post) (do (swap! posts conj @clock) {:status 200 :body {:pollInterval "0s" :available true}})
                                            :else {:status 200 :body {:pollInterval "0s" :available true}}))]
                  (let [st (atom {:b1 {:name "b1" :url "s3://b1" :size (str size)}})
                        r (rt/run-stages (constantly nil) [[:t3 #(rt/t3! st)] [:t5 #(rt/t5! st)]])]
                    {:t3 (get-in r [:stages :t3 :step]) :t5 (get-in r [:stages :t5 :step])
                     :posts (count @posts) :at (first @posts) :created @created :deletes @deletes}))))
        ready-after (fn [ms] #(if (< % ms) [(relay-pod "new" "False")] [(relay-pod "new" "True")]))
        own ["rclone-s3-old" "old"]
        refused {:t3 "relay_restart" :t5 "t5_relay_active" :posts 0 :created []}
        result #(select-keys % (keys refused))]
    (testing "the answer of an applied delete was lost: T3 goes on when the new Pod is Ready, the new Pod is never deleted"
      (doseq [lost [true false]]
        (let [r (run {:applies true :lost lost :pods (ready-after 45000)})]
          (is (= [45000] (:created r)))
          (is (= 1 (:posts r)))
          (is (= [own] (:deletes r))))))
    (testing "the new Pod never Ready: no resync"
      (doseq [pods [(ready-after Long/MAX_VALUE) (constantly []) (constantly nil)
                    (constantly [(relay-pod "old" "True" true)])
                    (constantly [(relay-pod "old" "True" true) (relay-pod "new" "True")])
                    (constantly [(relay-pod "new" "True") (relay-pod "new2" "True")])
                    (constantly [(relay-pod nil "True")])]]
        (is (= refused (result (run {:applies true :lost true :pods pods}))))))
    (testing "the Pods cannot be listed"
      (is (= refused (result (run {:applies true :lost true :pods (constantly []) :list-status 500})))))
    (testing "the delete was never applied: asked again with the same uid, no resync"
      (let [r (run {:lost true})]
        (is (= refused (result r)))
        (is (< 1 (count (:deletes r))))
        (is (= #{own} (set (:deletes r))))))
    (testing "Ready only after the T3 limit: resync then"
      (let [r (run {:applies true :pods (ready-after (* 1200 1000))})]
        (is (= ["relay_restart" nil 1] ((juxt :t3 :t5 :posts) r)))
        (is (<= (* 1200 1000) (:at r)))))
    (testing "no Ready relay: nothing is deleted and no resync"
      (is (= (assoc refused :deletes []) (dissoc (run {:start [(relay-pod "new" "False")]}) :at))))))

(deftest source-hashes-belong-to-t3
  (let [run (fn [log]
              (let [clock (atom 0) restarts (atom 0) n (atom -1)]
                (with-redefs [ct/now-ms (fn [] @clock)
                              ct/sleep! (fn [] (swap! clock + 15000))
                              rt/wait-sync-quiet! (constantly nil)
                              rt/b1 (constantly {:name "b1" :state "Completed" :url "s3://b1"})
                              ct/lh-ok! (constantly {:data []})
                              rt/restart-relay! (fn [_] (swap! restarts inc) (ct/fail! "relay_restart"))
                              ct/k8s (fn [_ path & _]
                                       (cond (str/ends-with? path "/log") (log (swap! n inc))
                                             (str/ends-with? path "/pods") {:status 200 :body {:items []}}
                                             :else {:status 404}))]
                  (let [st (atom {})
                        r (rt/run-stages #(rt/preflight! st) [[:t3 #(rt/t3! st)] [:t5 (constantly {:cluster_ok true})]])]
                    [(get-in r [:stages :t3 :step]) @restarts (get-in r [:stages :t5 :cluster_ok])]))))
        text {:status 200 :raw (str "BEGIN-SHA\n" (str/join "\n" h30) "\nEND-SHA\n")}]
    (testing "the log of the writer is gone: T3 fails before the relay is touched, T5 still runs"
      (is (= ["source_hashes" 0 true] (run (constantly {:status 404 :raw "not found"}))))
      (is (= ["source_hashes" 0 true] (run (fn [_] (throw (java.io.IOException. "reset")))))))
    (testing "one failed read is read again"
      (is (= ["relay_restart" 1 true] (run #(if (zero? %) {:status 503 :raw ""} text))))
      (is (= ["relay_restart" 1 true] (run #(if (zero? %) (throw (java.io.IOException. "reset")) text)))))))

(deftest t5-one-failed-read
  ;; target, bv and listed get [synced? n]: n-th read before or after the sync request
  (let [io #(throw (java.io.IOException. "reset"))
        off {:status 200 :body {:pollInterval "0s" :available true}}
        run (fn [{:keys [target bv listed post]}]
              (let [clock (atom 0) posts (atom 0) n (atom {})
                    nth-read (fn [k] (let [k [k (pos? @posts)]] [(second k) (dec (get (swap! n update k (fnil inc 0)) k))]))
                    call (fn [k f dflt] (let [[s i] (nth-read k)] (if f (f s i) dflt)))]
                (with-redefs [ct/now-ms (fn [] @clock)
                              ct/sleep! (fn [] (swap! clock + 15000))
                              rt/wait-restore-ended! (constantly true)
                              rt/wait-relay-settled! (constantly true)
                              rt/b1 (fn [] (call :listed listed {:name "b1"}))
                              ct/src-backup-volume (fn [] (call :bv bv {:name "bv-1" :dataStored (str size)}))
                              ct/lh (fn [m path & _]
                                      (if (= m :post)
                                        (do (swap! posts inc) ((or post (constantly {:status 200 :body {:pollInterval "0s" :available true}}))))
                                        (call :target target off)))]
                  (let [r (get-in (rt/run-stages (constantly nil) [[:t5 #(rt/t5! (atom {:b1 {:name "b1"}}))]]) [:stages :t5])]
                    [@posts (or (:step r) (:cluster_ok r)) (:backup_volume r) (:b1 r) (some? (:requested_at r)) (:unread_polls r)]))))
        ok [1 true "bv-1" "b1" true 0]]
    (is (= ok (run {})))
    (testing "the BackupVolume is read before the sync and kept"
      (is (= ok (run {:bv (fn [synced _] (when-not synced {:name "bv-1" :dataStored (str size)}))})))
      (is (= ok (run {:bv (fn [synced i] (when (and (not synced) (pos? i)) {:name "bv-1" :dataStored (str size)}))})))
      (is (= ok (run {:bv (fn [_ i] (if (zero? i) (io) {:name "bv-1" :dataStored (str size)}))})))
      (is (= [0 "t5_backup_volume" nil nil false nil] (run {:bv (constantly nil)}))))
    (testing "the answer of the sync request was lost: sent once, the report decides"
      (is (= ok (run {:post io})))
      (is (= ok (run {:post (constantly {:status 504})})))
      (is (= [1 "t5_sync" nil nil false nil] (run {:post (constantly {:status 400 :body {}})}))))
    (testing "every answer after the request was sent is judged, also the answer of the request"
      (is (= ok (run {:post (constantly off)})))
      (is (= ok (run {:post (constantly {:status 200 :body nil})})))
      (is (= [1 false "bv-1" "b1" true 0] (run {:post (constantly (assoc-in off [:body :available] false))})))
      (is (= [1 false "bv-1" "b1" true 0] (run {:post (constantly {:status 200 :body {:pollInterval "0s"}})})))
      (is (= [1 "t5_poll" nil nil false nil] (run {:post (constantly (assoc-in off [:body :pollInterval] "10m0s"))})))
      (is (= [1 "t5_poll" nil nil false nil]
             (run {:target (fn [s i] (if (and s (= i 5)) (assoc-in off [:body :pollInterval] "10m0s") off))})))
      (is (= [1 false "bv-1" "b1" true 0]
             (run {:target (fn [s i] (if (and s (= i 40)) (assoc-in off [:body :available] false) off))}))))
    (testing "polls: not read is counted, read and not true is a failure"
      (is (= [1 true "bv-1" "b1" true 1] (run {:target (fn [s i] (if (and s (= i 5)) (io) off))})))
      (is (= [1 true "bv-1" "b1" true 1] (run {:target (fn [s i] (if (and s (= i 5)) {:status 503} off))})))
      (is (= [1 true "bv-1" "b1" true 4] (run {:target (fn [s i] (if (and s (< i 4)) {:status 503} off))})))
      (is (= [1 false "bv-1" "b1" true 5] (run {:target (fn [s i] (if (and s (< i 5)) {:status 503} off))})))
      (is (= [1 false "bv-1" "b1" true 0]
             (run {:target (fn [s i] (if (and s (= i 5)) (assoc-in off [:body :available] false) off))})))
      (is (= [1 "t5_poll" nil nil false nil]
             (run {:target (fn [s _] (if s (assoc-in off [:body :pollInterval] "10m0s") off))}))))
    (testing "the last reads are repeated; never read -> not ok, the names and the time stay"
      ;; 40 polls come before the last read
      (is (= ok (run {:target (fn [s i] (if (and s (= i 40)) {:status 503} off))})))
      (is (= ok (run {:listed (fn [_ i] (when (pos? i) {:name "b1"}))})))
      (is (= ok (run {:listed (fn [_ i] (if (zero? i) (io) {:name "b1"}))})))
      (is (= [1 false "bv-1" "b1" true 0] (run {:target (fn [s i] (if (and s (>= i 40)) {:status 503} off))})))
      (is (= [1 false "bv-1" "b1" true 0] (run {:listed (constantly nil)}))))))

(deftest t5-unobserved-time
  (testing "gaps between observations in the window; over 30 s they count without one poll interval"
    (let [every (fn [ms xs] (map #(* ms %) xs))]
      (is (= 0.0 (rt/unobserved-secs (every 15000 (range 40)) 600000)))
      (is (= 585.0 (rt/unobserved-secs [] 600000)))
      (is (= 585.0 (rt/unobserved-secs [615000] 600000)) "the first answer came after the window")
      (is (= 60.0 (rt/unobserved-secs (every 15000 (remove #{3 4 5 6} (range 40))) 600000)))
      (is (= 120.0 (rt/unobserved-secs (remove #(< 100000 % 225000) (every 15000 (range 40))) 600000))
          "100 s..225 s: from 90 s to 225 s")))
  (testing "through t5!: each read may take long"
    (let [run (fn [reads & [[post-secs post-ok] state]]
                (let [clock (atom 0) posts (atom 0) n (atom -1)]
                  (with-redefs [ct/now-ms (fn [] @clock)
                                ct/sleep! (fn [] (swap! clock + 15000))
                                rt/wait-restore-ended! (constantly true)
                                rt/wait-relay-settled! (constantly true)
                                rt/b1 (constantly {:name "b1"})
                                ct/src-backup-volume (constantly {:name "bv-1" :dataStored (str size)})
                                ct/lh (fn [m _ & _]
                                        (if (= m :post)
                                          (do (swap! posts inc)
                                              (swap! clock + (* 1000 (or post-secs 0)))
                                              (if (false? post-ok)
                                                (throw (java.net.http.HttpTimeoutException. "timeout"))
                                                {:status 200 :body {:pollInterval "0s" :available true}}))
                                          (let [[secs ok] (if (pos? @posts) (get reads (swap! n inc) [0 true]) [0 true])]
                                            (swap! clock + (* 1000 secs))
                                            (if ok
                                              {:status 200 :body {:pollInterval "0s" :available (if state (state @clock) true)}}
                                              (throw (java.net.http.HttpTimeoutException. "timeout"))))))]
                    (let [r (rt/t5! (atom {:b1 {:name "b1"}}))]
                      [(:cluster_ok r) (:unread_polls r) (:unobserved_secs r)]))))]
      (is (= [true 0 0] (run {})))
      (is (= [false 4 585] (run {0 [120 false] 1 [120 false] 2 [120 false] 3 [120 false] 4 [75 true]})))
      (is (= [false 1 135] (run {5 [120 false]})))
      (is (= [true 0 60] (run {5 [60 true]})))
      (is (= [false 0 120] (run {5 [60 true] 9 [60 true]})))
      (testing "the window starts before the request is sent and ends 10 minutes after its answer"
        (is (= [false 0 105] (run {} [120 false])))
        (is (= [false 0 105] (run {} [120 true])))
        (is (= [true 0 45] (run {} [60 true])))
        (is (= [true 0 75] (run {} [90 true])))
        (is (= [false 0 105] (run {5 [60 true]} [60 true])))
        (is (= [false 0 45] (run {} [60 true] #(not= 630000 %))))))))

(deftest sync-quiet-before-restart
  (let [mins (fn [m] (* m 60 1000))
        run (fn [{:keys [target setting]}]
              (let [clock (atom 0) restarted (atom []) st (atom {})]
                (with-redefs [ct/now-ms (fn [] @clock)
                              ct/sleep! (fn [] (swap! clock + 15000))
                              rt/restart-relay! (fn [_] (swap! restarted conj @clock) (ct/fail! "relay_restart"))
                              rt/k8s-items! (fn [& _] (is (empty? @restarted)) [])
                              rt/b1 (constantly {:state "Completed"})
                              rt/source-hashes! (constantly h30)
                              ct/k8s (constantly {:status 404})
                              ct/lh-ok! (constantly {:data []})
                              ct/lh (fn [_ path & _]
                                      (if (str/includes? path "/settings/")
                                        (or setting {:status 200 :body {:value "1"}})
                                        (target @clock)))]
                  (let [r (rt/run-stages #(rt/preflight! st) [[:t3 #(rt/t3! st)]])]
                    [(or (get-in r [:stages :t3 :step]) (:step r)) @restarted]))))
        at (fn [poll avail] {:status 200 :body {:pollInterval poll :available avail}})
        off (at "0s" true)
        refused ["sync_active" []]]
    (testing "30 minutes after the periodic sync stopped, not before"
      (is (= ["relay_restart" [(mins 30)]] (run {:target (constantly off)})))
      (is (= ["relay_restart" [(mins 33)]] (run {:target #(if (< % (mins 3)) (at "10m0s" true) off)}))))
    (testing "one other answer starts the 30 minutes again"
      (doseq [a [#(at "0s" false) #(at "10m0s" true) #(do {:status 500 :body nil}) #(throw (java.io.IOException. "reset"))]]
        (is (= ["relay_restart" [(+ (mins 59) 15000)]] (run {:target #(if (= % (mins 29)) (a) off)})))))
    (testing "never stopped, or the time limit of the commands is not known: no restart"
      (is (= refused (run {:target (constantly (at "10m0s" true))})))
      (is (= refused (run {:target (constantly (at nil true))})))
      (doseq [s [{:status 500 :body nil} {:status 200 :body {:value ""}} {:status 200 :body {:value "0"}}]]
        (is (= refused (run {:target (constantly off) :setting s})) (pr-str s))))
    (testing "the wait follows the setting"
      (is (= ["relay_restart" [(mins 60)]] (run {:target (constantly off) :setting {:status 200 :body {:value "2"}}}))))))

(deftest verify-pod-lost-response
  (let [run (fn [{:keys [post listed-after owner delete-fails get-status]}]
              (let [clock (atom 0) pod (atom nil) deletes (atom []) posts (atom 0) fails (atom (or delete-fails 0))]
                (with-redefs [ct/now-ms (fn [] @clock)
                              ct/sleep! (fn [] (swap! clock + 15000))
                              ct/k8s (fn [m path & [body]]
                                       (cond
                                         (= m :post)
                                         (do (swap! posts inc)
                                             (when (not= listed-after :never)
                                               (reset! pod (cond-> (assoc-in body [:metadata :uid] "u1")
                                                             owner (assoc-in [:metadata :labels :boxp891-owner] owner))))
                                             (post))
                                         (= m :delete)
                                         (do (swap! deletes conj (get-in body [:preconditions :uid]))
                                             (when (pos? @fails) (swap! fails dec) (throw (java.io.IOException. "reset")))
                                             (reset! pod nil)
                                             {:status 200})
                                         (str/ends-with? path "/log") {:status 200 :raw (str "BEGIN-SHA\n" (str/join "\n" h30) "\nEND-SHA\n")}
                                         get-status {:status get-status}
                                         (and @pod (>= @clock (or listed-after 0))) {:status 200 :body @pod}
                                         :else {:status 404}))]
                  [(try (rt/verify-hashes! "boxp891-c1-verify" "boxp891-c1-restore")
                        (catch clojure.lang.ExceptionInfo e (dissoc (ex-data e) :http)))
                   @deletes @posts])))
        lost #(throw (java.io.IOException. "reset"))
        ok {:value h30 :pod-deleted true}
        unknown {:step "t3_verify" :detail "create_unconfirmed"}]
    (testing "created, but the answer was lost: found by our mark, verified and deleted by uid"
      (is (= [ok ["u1"] 1] (run {:post lost})))
      (is (= [ok ["u1"] 1] (run {:post lost :listed-after 30000})))
      (is (= [ok ["u1"] 1] (run {:post (constantly {:status 504})})))
      (is (= [ok ["u1"] 1] (run {:post (constantly {:status 201 :body nil})}))))
    (testing "not ours, not there or not readable: nothing is deleted"
      (is (= [unknown [] 1] (run {:post lost :owner "other"})))
      (is (= [unknown [] 1] (run {:post lost :listed-after :never})))
      (is (= [unknown [] 1] (run {:post lost :get-status 500}))))
    (testing "refused: not created, not looked for"
      (is (= [{:step "t3_verify"} [] 1] (run {:post (constantly {:status 409 :body {}}) :listed-after :never}))))
    (testing "a lost answer of the delete is asked again with the same uid"
      (is (= [ok ["u1" "u1"] 1]
             (run {:post (constantly {:status 201 :body {:metadata {:uid "u1"}}}) :delete-fails 1}))))))

(deftest own-pod
  (let [deleted (atom [])
        run (fn [resp f] (try (rt/with-own-pod {:step "t3_verify" :create! (constantly resp) :find! (constantly nil) :delete! #(swap! deleted conj %)} f)
                              (catch clojure.lang.ExceptionInfo e (ex-data e))))]
    (testing "409 (a finished Pod of the same name) or no uid: nothing is deleted"
      (is (= {:step "t3_verify" :http 409} (run {:status 409 :body {}} (constantly :h))))
      (is (= {:step "t3_verify" :http 201 :detail "create_unconfirmed"} (run {:status 201 :body {}} (constantly :h))))
      (is (empty? @deleted)))
    (testing "our own Pod is deleted by its uid, also after a failure"
      (is (= {:value :h :pod-deleted true} (run {:status 201 :body {:metadata {:uid "u1"}}} (constantly :h))))
      (is (= {:step "t3_verify"} (run {:status 201 :body {:metadata {:uid "u2"}}} (fn [_] (ct/fail! "t3_verify")))))
      (is (= ["u1" "u2"] @deleted))))
  (testing "a delete that is not confirmed is recorded, never swallowed"
    (let [t3 (fn [f] (rt/run-stages (constantly nil)
                                    [[:t3 #(rt/with-own-pod {:step "t3_verify" :create! (constantly {:status 201 :body {:metadata {:uid "u1"}}})
                                                             :delete! (fn [_] (ct/fail! "pod_delete"))} f)]]))]
      (is (= {:value :h :pod-deleted false} (get-in (t3 (constantly :h)) [:stages :t3])))
      (is (= {:ok false :step "t3_verify" :http 500 :detail "pod_delete"}
             (get-in (t3 (fn [_] (ct/fail! "t3_verify" {:http 500}))) [:stages :t3])))
      (is (= {:ok false :step "t3_verify" :detail "pod_delete x"}
             (get-in (t3 (fn [_] (ct/fail! "t3_verify" {:detail "x"}))) [:stages :t3])))))
  (let [p (fn [uid phase] {:status 200 :body {:metadata {:uid uid} :status {:phase phase}}})
        log (constantly (str "BEGIN-SHA\n" (first h30) "\nEND-SHA\n"))]
    (is (= [(first h30)] (rt/pod-hashes (p "u1" "Running") "u1" "t3_verify" log)))
    (is (thrown? Exception (rt/pod-hashes (p "other" "Running") "u1" "t3_verify" log)))
    (is (thrown? Exception (rt/pod-hashes (p "u1" "Failed") "u1" "t3_verify" log)))))

(load-file "argoproj/longhorn-gdrive-test/scripts/restore-test-report.bb")
(alias 'rr 'restore-test-report)

(deftest t5-report
  (let [res {:result "t5_unconfirmed"
             :stages {:t3 {:ok true}
                      :t5 {:cluster_ok true :requested_at "2026-12-03T10:00:00.5Z" :b1 "backup-1" :backup_volume "bv-1"}}}
        tgt (fn [req at] {:spec {:pollInterval "0s" :syncRequestedAt req} :status {:available true :lastSyncedAt at :ownerID "n1"}})
        bv (fn [req at] {:spec {:syncRequestedAt req} :status {:lastSyncedAt at :ownerID "n2"}})
        lines #{["n1" "m1"] ["n2" "m2"] ["n3" "m3"]}
        good (tgt "2026-12-03T10:00:00Z" "2026-12-03T10:00:02Z")
        base {:target good :bv (bv "2026-12-03T10:00:02Z" "2026-12-03T10:00:05Z") :now "2026-12-03T10:22:00Z"
              :backup {:status {:state "Completed"}} :errors [] :nodes #{"n1" "n2" "n3"}
              :before lines :after lines}
        out (fn [m] (let [r (rr/report res (merge base m))] [(:result r) (get-in r [:stages :t5 :sync])]))]
    (is (= ["ok" "confirmed"] (out {})))
    (testing "a later (periodic or other) sync is not the requested one"
      (is (= ["t5_unconfirmed" "unconfirmed"]
             (out {:target (tgt "2026-12-03T10:10:00Z" "2026-12-03T10:10:02Z")
                   :bv (bv "2026-12-03T10:10:02Z" "2026-12-03T10:10:05Z")}))))
    (testing "the chain request -> target -> BackupVolume is broken: not known"
      (doseq [m [{:target (tgt "2026-12-03T10:00:00Z" "2026-12-03T09:59:50Z")}
                 {:bv (bv "2026-12-03T09:50:00Z" "2026-12-03T10:00:05Z")}
                 {:bv (bv "2026-12-03T10:00:02Z" "2026-12-03T10:00:01Z")}
                 {:bv (bv nil "2026-12-03T10:00:05Z")}
                 {:bv nil} {:target nil}
                 {:target (tgt nil "2026-12-03T10:00:02Z")}
                 {:target (assoc-in good [:spec :pollInterval] "10m0s")}
                 {:target (assoc-in good [:spec :pollInterval] nil)}
                 {:now "2026-12-03T10:10:00Z"} {:now nil}
                 {:bv (bv "2026-12-03T10:00:02Z" "2026-12-03T10:21:30Z")} ;; log lines may still be on the way
                 {:target (assoc-in good [:status :available] false)}]]
        (is (= ["t5_unconfirmed" "unconfirmed"] (out m)) (pr-str m))))
    (testing "a sync error is a failure even when a later sync succeeded"
      (is (= ["failed" "error"] (out {:errors ["Failed to list backups from backup target"]}))))
    (testing "the log of the whole window is not shown to have arrived: not known"
      (doseq [m [{:errors nil}
                 {:after #{}} ;; lines before the sync only, then the ingestion stopped
                 {:after #{["n1" "m1"] ["n2" "m2"]}} ;; one node stopped, not an owner
                 {:before #{["n1" "m1"] ["n3" "m3"]}}
                 {:before #{}} {:before nil} {:after nil}
                 {:after #{["n1" "m1"] ["n2" "new"] ["n3" "m3"]}} ;; another Pod after the sync
                 {:nodes nil} {:nodes #{}}
                 {:nodes #{"n1" "n3"}}]] ;; an owner is not one of the known nodes
        (is (= ["t5_unconfirmed" "unconfirmed"] (out m)) (pr-str m))))
    (testing "an error line is a failure even when the log is incomplete"
      (is (= ["failed" "error"] (out {:errors ["timeout"] :after #{}}))))
    (testing "b1 no longer Completed is a failure; unreadable is not known"
      (is (= ["failed" "error"] (out {:backup {:status {:state "Error"}}})))
      (is (= ["failed" "error"] (out {:backup :missing})))
      (is (= ["t5_unconfirmed" "unconfirmed"] (out {:backup nil}))))
    (testing "b1, its BackupVolume or the BackupTarget being deleted is a failure, Completed or not"
      (doseq [k [:backup :bv :target]]
        (is (= ["failed" "error"] (out {k (assoc-in (base k) [:metadata :deletionTimestamp] "2026-12-03T10:00:06Z")})) (name k))))
    (is (= "failed" (:result (rr/report (assoc res :result "failed") base))))
    (is (= "unconfirmed" (get-in (rr/report {:result "failed" :stages {}} base) [:stages :t5 :sync])))
    (is (= {:errors ["2026-12-03T09:59:00.500Z" "2026-12-03T10:22:00Z"]
            :before ["2026-12-02T10:00:00.500Z" "2026-12-03T09:59:00.500Z"]
            :after ["2026-12-03T10:01:05Z" "2026-12-03T10:22:00Z"]}
           (rr/window res base)))
    (is (nil? (rr/window res (assoc base :bv nil))))
    (is (nil? (rr/window res (assoc base :now nil))))
    (testing "a timeout followed by a retry and the BackupVolume sync within the same second"
      (let [t "2026-12-03T10:00:05Z"
            same (assoc base :target (tgt t t) :bv (bv t t))
            at (fn [line-at]
                 (with-redefs [rr/loki (fn [_ {:strs [start end]}]
                                         (if (and (not (neg? (compare line-at start))) (neg? (compare line-at end)))
                                           [{:values [[line-at "timeout"]]}]
                                           []))]
                   (out (assoc same :errors (rr/error-lines (:errors (rr/window res same)) "bv-1")))))]
        (is (= ["failed" "error"] (at "2026-12-03T10:00:05.400Z")))
        (is (= ["ok" "confirmed"] (at "2026-12-03T09:50:00.000Z")))))
    (testing "a manager container restarted in the same Pod writes another log file"
      (let [w (rr/window res base)
            seen (fn [file-of]
                   (with-redefs [rr/loki (fn [_ {:strs [time]}]
                                           (for [[n p] lines]
                                             {:metric (cond-> {:node n :pod p}
                                                        (file-of n time) (assoc :filename (file-of n time)))}))]
                     (out {:before (rr/manager-logs (:before w)) :after (rr/manager-logs (:after w))})))]
        (is (= ["ok" "confirmed"] (seen (fn [n _] (str n "-1.log")))))
        (is (= ["t5_unconfirmed" "unconfirmed"]
               (seen (fn [n t] (if (and (= n "n2") (= t (second (:after w)))) "n2-2.log" (str n "-1.log"))))))
        (is (= ["t5_unconfirmed" "unconfirmed"] (seen (fn [n _] (when (not= n "n3") (str n "-1.log"))))))))
    (testing "a node without lines in the minutes before the sync: any earlier line of the same file will do"
      (let [w (rr/window res base)
            seen (fn [quiet-line-at]
                   (with-redefs [rr/loki (fn [_ {:strs [query time]}]
                                           (let [secs (parse-long (second (re-find #"\[(\d+)s\]" query)))
                                                 from (str (.minusSeconds (java.time.Instant/parse time) secs))]
                                             (for [[n p] lines
                                                   :when (some #(and (neg? (compare from %)) (not (pos? (compare % time))))
                                                               (cond-> ["2026-12-03T10:15:00Z"]
                                                                 (= n "n3") (conj quiet-line-at)
                                                                 (not= n "n3") (conj "2026-12-03T09:55:00Z")))]
                                               {:metric {:node n :filename p}})))]
                     (out {:before (rr/manager-logs (:before w)) :after (rr/manager-logs (:after w))})))]
        (is (= ["ok" "confirmed"] (seen "2026-12-02T19:00:00Z")))
        (is (= ["t5_unconfirmed" "unconfirmed"] (seen "2026-12-02T09:00:00Z")))))))

(deftest names
  (let [n (ct/run-names "c1")]
    (is (= "boxp891-c1-restore" (:restore n)))
    (is (= "boxp891-c1-write-1" (:write-1 n)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
