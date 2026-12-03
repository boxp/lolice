#!/usr/bin/env bb
;; BOXP-926 (Obsidian Projects/longhorn-gdrive-test/block-size-compare-BOXP-926.md §2):
;; pure parts of the block size comparison Job. Expected values come from the
;; spec examples. Real Longhorn / Drive behaviour is only observable from the Job.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[clj-yaml.core :as yaml] '[clojure.java.shell :as shell])
(load-file "argoproj/longhorn-gdrive-test/scripts/block-compare.clj")
(alias 'bc 'block-compare)
(alias 'ct 'capacity-test)
;; The Job Pod name (HOSTNAME) is not set on CI runners: fix it for every test.
(alter-var-root (var bc/owner) (constantly (constantly "job-pod")))
(defn reset-seen! [] (when-let [v (resolve (quote block-compare/relay-seen))] (reset! @v {})))

(def gib 1073741824)

(deftest speed
  (testing "§2: 1GiB in 1600 s -> 0.64; in 400 s -> 2.56"
    (is (= 0.64 (bc/mib-per-sec gib 1600)))
    (is (= 2.56 (bc/mib-per-sec (str gib) 400)))
    (testing "not rounded up to the 2 MiB/s limit: 513 s is 1.996"
      (is (< 1.996 (bc/mib-per-sec gib 513) 1.9962))
      (is (= "partial" (bc/verdict {:a 0.64 :b (bc/mib-per-sec gib 513) :c 0.62}))))
    (is (nil? (bc/mib-per-sec nil 400)))
    (is (nil? (bc/mib-per-sec gib 0)))))

(deftest verdicts
  (is (= "fixed_wait" (bc/verdict {:a 0.64 :b 2.56 :c 0.62})))
  (is (= "fixed_wait" (bc/verdict {:a 0.64 :b 2.0 :c 0.62})))
  (is (= "partial" (bc/verdict {:a 0.64 :b 1.99 :c 0.62})))
  (is (= "partial" (bc/verdict {:a 0.64 :b 1.0 :c 0.62})))
  (is (= "not_solved" (bc/verdict {:a 0.64 :b 0.99 :c 0.62})))
  (testing "a and c differ by 37.5% -> no conclusion"
    (is (= "unstable" (bc/verdict {:a 0.64 :b 2.56 :c 0.40}))))
  (is (= "incomplete" (bc/verdict {:a 0.64 :b 2.56 :c nil}))))

(deftest data
  (let [h (apply str (repeat 64 "a")) x (apply str (repeat 64 "b"))]
    (is (true? (bc/same-data? [(str h "  a/f.bin") (str h "  b/f.bin") (str h "  c/f.bin")])))
    (is (false? (bc/same-data? [(str h "  a/f.bin") (str x "  b/f.bin") (str h "  c/f.bin")])))
    (is (false? (bc/same-data? [(str h "  a/f.bin") (str h "  b/f.bin")])))
    (is (false? (bc/same-data? [(str h "  a/f.bin") (str h "  a/f.bin") (str h "  c/f.bin")])))
    (is (false? (bc/same-data? nil)))))

(deftest placements
  (is (= ["golyat-1" "d1"] (bc/placement {:replicas [{:hostId "golyat-1" :diskID "d1"}]})))
  (is (nil? (bc/placement {:replicas [{:hostId "" :diskID ""}]})))
  (is (nil? (bc/placement {:replicas []})))
  (is (true? (bc/same-placement? [["n" "d"] ["n" "d"] ["n" "d"]])))
  (is (false? (bc/same-placement? [["n" "d"] ["n" "e"] ["n" "d"]])))
  (is (false? (bc/same-placement? [nil nil nil])))
  (is (false? (bc/same-placement? []))))

(deftest capacity
  (testing "§2 examples"
    (is (true? (bc/capacity-ok? 33155973120)))
    (is (false? (bc/capacity-ok? 42000000000)))
    (is (false? (bc/capacity-ok? nil))))
  (is (= 30 (bc/stored-total [{:backupTargetName "t" :dataStored "30"} {:backupTargetName "default" :dataStored "9"}] "t")))
  (is (= 0 (bc/stored-total [] "t")))
  (is (nil? (bc/stored-total [{:backupTargetName "t" :dataStored ""}] "t")))
  (is (nil? (bc/stored-total nil "t"))))

(deftest own-objects-only
  (testing "BOXP-891 resources, production and the default target are never selected"
    (is (= ["boxp891-b1-a" "boxp891-b1-c"]
           (bc/own-volumes [{:name "boxp891-b1-a"} {:name "boxp891-c1-src"} {:name "pvc-1"} {:name "boxp891-b1-c"} {:name "boxp891-b1-d"}])))
    (is (= ["boxp891-b1-b-11"]
           (bc/own-backup-volumes [{:name "boxp891-b1-b-11" :volumeName "boxp891-b1-b" :backupTargetName "gdrive-test-891"}
                                   {:name "boxp891-c1-src-27d8c37d" :volumeName "boxp891-c1-src" :backupTargetName "gdrive-test-891"}
                                   {:name "boxp891-b1-b-22" :volumeName "boxp891-b1-b" :backupTargetName "default"}]
                                  "gdrive-test-891")))))

(deftest trial-order
  (is (= ["2097152" "16777216" "2097152"] (map :block bc/trials)))
  (is (= bc/volumes (map :vol bc/trials)))
  (is (= ["/data/a" "/data/b" "/data/c"]
         (map :mountPath (get-in (bc/writer-pod) [:spec :containers 0 :volumeMounts]))))
  (is (= bc/volumes (map #(get-in % [:persistentVolumeClaim :claimName]) (get-in (bc/writer-pod) [:spec :volumes])))))

(deftest stops
  (let [ok {:rate-limit 0 :default-available true :impacted [] :relay-changed false :others []}]
    (is (nil? (bc/stop-reason ok)))
    (is (nil? (bc/stop-reason (assoc ok :rate-limit 19))))
    (is (= "rate_limit" (bc/stop-reason (assoc ok :rate-limit 20))))
    (is (= "production_impact" (bc/stop-reason (assoc ok :default-available false))))
    (is (= "production_impact" (bc/stop-reason (assoc ok :impacted [{:name "pvc-1"}]))))
    (is (= "relay_changed" (bc/stop-reason (assoc ok :relay-changed true :rate-limit nil))))
    (is (= "busy" (bc/stop-reason (assoc ok :others [{}]))))
    (is (= "busy" (bc/stop-reason (assoc ok :foreign true)))))
  (testing "only production volumes that were healthy at start count"
    (let [h (bc/healthy-production [{:name "pvc-1" :robustness "healthy"} {:name "pvc-2" :robustness "degraded"} {:name "boxp891-c1-src" :robustness "healthy"}])]
      (is (= #{"pvc-1"} h))
      (is (= ["pvc-1"] (map :name (bc/impacted h [{:name "pvc-1" :robustness "degraded"} {:name "pvc-2" :robustness "degraded"}]))))))
  (is (= ["x"] (map #(get-in % [:metadata :name])
                    (bc/active-test-pods [{:metadata {:name "capacity-1-z"} :status {:phase "Failed"}}
                                          {:metadata {:name "self"} :status {:phase "Running"}}
                                          {:metadata {:name "x"} :status {:phase "Running"}}] "self"))))
  (testing "only HTTP 403/429 answers count, not the pacer's own lines"
    (is (= 0 (bc/http-rate-limit-count (apply str (repeat 20 "DEBUG : pacer: Rate limited, increasing sleep to 2s\n")))))
    (is (= 0 (bc/http-rate-limit-count "pacer: low level retry 1/10 (error googleapi: Error 503: x)\n")))
    (is (= 3 (bc/http-rate-limit-count (str "pacer: low level retry 1/10 (error googleapi: Error 403: Rate Limit Exceeded, rateLimitExceeded)\n"
                                            "pacer: low level retry 2/10 (error googleapi: Error 429: x)\n"
                                            "pacer: low level retry 3/10 (error googleapi: got HTTP response code 429 with body: x)\n")))))
  (is (= 1 (bc/server-error-count "pacer: googleapi: Error 503: x\npacer: Error 403: y\n")))
  (testing "retries include those without an HTTP status"
    (is (= 3 (bc/retry-count (str "DEBUG : pacer: low level retry 1/10 (error googleapi: Error 403: x)\n"
                                  "DEBUG : pacer: low level retry 1/10 (error Post \"https://x/\": read: connection reset by peer)\n"
                                  "DEBUG : pacer: low level retry 2/10 (error unexpected EOF)\n"
                                  "DEBUG : pacer: Rate limited, increasing sleep to 2s\n"
                                  "DEBUG : pacer: Reducing sleep to 1s\n"))))))

(deftest relay-identity
  (testing "the relay is its Pod and its container: a restart in the same Pod is a change"
    (let [pod (fn [id] {:metadata {:name "r"} :status {:containerStatuses [{:containerID id}]}})]
      (is (= ["r" "cri-o://1"] (bc/relay-id (pod "cri-o://1"))))
      (is (not= (bc/relay-id (pod "cri-o://1")) (bc/relay-id (pod "cri-o://2"))))
      (is (nil? (bc/relay-id (pod nil))))
      (is (nil? (bc/relay-id nil)))))
  (let [line (fn [n s] (str "2026-12-02T21:00:" n ".000000001Z " s))
        e (fn [n] (line n "DEBUG : pacer: low level retry 1/10 (error googleapi: Error 403: x)"))
        l0 (line "00" "NOTICE: Starting s3 server")
        obs (fn [& ls] {:id ["r" "1"] :lines (vec ls)})
        s0 (bc/relay-start (obs (e "0a") l0))]
    (testing "lines before the start do not count; later ones add up over several looks"
      (is (= [0 []] ((juxt :rl :events) s0)))
      (let [s1 (bc/relay-next s0 (obs (e "0a") l0 (e "01")))
            s2 (bc/relay-next s1 (obs l0 (e "01") (e "02") (e "03")))]
        (is (= [1 [(e "01")]] ((juxt :rl :events) s1)))
        (is (= 3 (:rl s2)))
        (testing "§2: a trial's counts are the lines from its start to its end, both included"
          (let [at (fn [s] (.toEpochMilli (java.time.Instant/parse s)))
                n (fn [from to] (:retries (bc/counts-between (:events s2) (at from) (at to))))]
            (is (= {:e403_429 2 :e5xx 0 :retries 2}
                   (bc/counts-between (:events s2) (at "2026-12-02T21:00:02Z") (at "2026-12-02T21:00:03Z"))))
            (is (= 0 (n "2026-12-02T21:00:04Z" "2026-12-02T21:00:59Z")))
            (is (= 1 (n "2026-12-02T21:00:01Z" "2026-12-02T21:00:01Z")))
            (testing "a line without a readable time: not known"
              (is (= {:e403_429 nil :e5xx nil :retries nil}
                     (bc/counts-between (conj (:events s2) "x low level retry 1/10") 0 1))))))
        (is (= 3 (:rl (bc/relay-next s2 (obs l0 (e "01") (e "02") (e "03"))))))))
    (testing "0 at start, 19 on the way, rotated to 1 new line: not known, never 1"
      (let [s (bc/relay-next s0 (apply obs l0 (map #(e (str % "x")) (range 19))))]
        (is (= 19 (:rl s)))
        (is (nil? (bc/relay-next s (obs (e "59")))))
        (is (nil? (bc/relay-next s (obs))))))
    (testing "another container, no Ready relay, or an empty log at the start"
      (is (nil? (bc/relay-next s0 {:id ["r" "2"] :lines [l0]})))
      (is (nil? (bc/relay-next s0 nil)))
      (is (nil? (bc/relay-start nil)))
      (is (nil? (bc/relay-start (obs)))))
    (testing "a line still being written is left for the next look"
      (is (= ["a" "b"] (bc/log-lines "a\nb\nc")))
      (is (= [] (bc/log-lines "c")))))
  (testing "restarted while the log was read: no counts"
    (let [ids (atom [["r" "1"] ["r" "2"]])]
      (with-redefs [bc/relay-now (fn [] (let [i (first @ids)] (swap! ids rest) i))
                    ct/k8s (fn [& _] {:status 200 :raw ""})]
        (is (nil? (bc/relay-log)))))))

(deftest exclusive-use
  (let [now (fn [backups]
              (with-redefs [bc/all-volumes (constantly [{:name "pvc-new"} {:name "pvc-1"} {:name "boxp891-b1-a"}])
                            bc/all-backup-volumes (constantly [{:volumeName "pvc-1"} {:volumeName "boxp891-c1-src"}])
                            ct/lh-ok! (fn [_ _ path & _] {:data (get backups (second (re-find #"backupvolumes/([^?]+)" path)) [])})]
                (bc/foreign-now)))
        done (now {"boxp891-c1-src" [{:name "b0" :state "Completed"}]})]
    (testing "a running first backup has no BackupVolume yet: every volume is asked"
      (is (= #{["pvc-new" "b1" "InProgress"]} (now {"pvc-new" [{:name "b1" :state "InProgress"}]}))))
    (testing "only Completed is idle"
      (is (true? (bc/all-idle? done)))
      (is (true? (bc/all-idle? (now {}))))
      (doseq [s ["InProgress" "Pending" "Deleting" "Error" "Unknown" "SomethingNew" "" nil]]
        (is (false? (bc/all-idle? (now {"boxp891-c1-src" [{:name "b0" :state s}]}))) (str s))))
    (testing "§2: only the target of the relay counts; production S3 starting or ending a backup does not"
      (doseq [s ["InProgress" "Completed" "Deleting" "Error"]]
        (is (= done (now {"boxp891-c1-src" [{:name "b0" :state "Completed"}]
                          "pvc-1" [{:name "p1" :state s :backupTargetName "default"}]}))))
      (testing "a target that is not known may be the relay's"
        (doseq [t [nil "" "gdrive-test-891"]]
          (is (= #{["pvc-1" "p1" "InProgress"]}
                 (now {"pvc-1" [{:name "p1" :state "InProgress" :backupTargetName t}]}))))))
    (testing "our own running backup is not foreign"
      (is (= #{} (now {"boxp891-b1-a" [{:name "x" :state "InProgress"}]}))))
    (testing "during the run: same backups, all Completed, no restore"
      (is (false? (bc/foreign-activity? done done [{:restoreRequired false}])))
      (is (true? (bc/foreign-activity? done (now {}) [])))
      (is (true? (bc/foreign-activity? done (now {"boxp891-c1-src" [{:name "b0" :state "Deleting"}]}) [])))
      (is (true? (bc/foreign-activity? done done [{:restoreRequired true}]))))))

(deftest backups-without-a-backup-volume
  (testing "found by volume and target, whatever the state"
    (with-redefs [ct/lh-ok! (fn [_ _ path & _]
                              {:data (if (str/includes? path "boxp891-b1-b?")
                                       [{:name "backup-1" :state "Error" :backupTargetName "gdrive-test-891" :volumeName "boxp891-b1-b"}
                                        {:name "backup-2" :state "" :backupTargetName "default" :volumeName "boxp891-b1-b"}]
                                       [])})]
      (is (= [["boxp891-b1-b" "backup-1"]] (bc/own-backups bc/volumes)))))
  (testing "a list that cannot be read is not empty"
    (with-redefs [ct/lh-ok! (fn [& _] {})]
      (is (= "backup_list" (:step (bc/attempt #(bc/own-backups bc/volumes))))))))

(deftest completed-needs-sizes
  (let [b {:state "Completed" :newlyUploadDataSize "10" :size "20"}]
    (is (= b (bc/backup-result b)))
    (doseq [x [(assoc b :newlyUploadDataSize "") (dissoc b :newlyUploadDataSize) (assoc b :newlyUploadDataSize "0")
               (assoc b :size "") (assoc b :state "InProgress") nil]]
      (is (nil? (bc/backup-result x))))))

(deftest finished-trial-is-checked
  (let [full {:name "bk" :state "Completed" :size (str gib) :newlyUploadDataSize (str gib)}
        empty-b (assoc full :size "" :newlyUploadDataSize "")
        run (fn [rl bs]
              (let [st (atom {:healthy #{} :foreign #{} :relay {:id ["r" "1"] :cursor "0 NOTICE: start" :rl 0 :events []}}) looks (atom 0) backups (atom bs) stamp (delay (java.time.Instant/now))
                    l0 "0 NOTICE: start"]
                (with-redefs [bc/deleting-bvs (constantly []) bc/relay-log (fn [] {:id ["r" "1"]
                                                   :lines (into [l0] (when (and (pos? (swap! looks inc)) (realized? stamp)) ; after the start request left (stamp is taken when it is sent)
                                                                       (map #(str @stamp " low level retry " % "/10 (error googleapi: Error 403: x)") (range rl))))})
                              bc/available? (constantly true) bc/all-volumes (constantly []) bc/all-backup-volumes (constantly [])
                              bc/other-test-pods (constantly []) bc/metadata-secs 1 ct/sleep! (fn [] (Thread/sleep 2))
                              ct/snapshot! (fn [& _]) ct/lh (fn [& _] @stamp {:status 200 :body {:data []}}) ct/backups-of-src (constantly [])
                              ct/backup-for (fn [& _] (let [b (first @backups)] (when (next @backups) (swap! backups next)) b))]
                  (assoc (bc/attempt #(bc/trial! st (first bc/trials))) :trial (get-in @st [:trials "a"])))))]
    (testing "completed, but 20 lines of 403/429 since the last check: stopped, not recorded"
      (is (= {:step "a_rate_limit" :trial nil} (run 20 [full]))))
    (testing "completed below the limit: recorded with the checked count"
      (let [r (run 19 [full])]
        (is (= "done" (:step r)))
        (is (= {:e403_429 19 :retries 19 :blocks 512 :snap "boxp891-b1-a-s1" :block "2097152"}
               (select-keys (:trial r) [:e403_429 :retries :blocks :snap :block])))))
    (testing "completed without sizes: waits for them, and is never recorded without"
      (is (= gib (get-in (run 0 [empty-b empty-b full]) [:trial :newly])))
      (is (= {:step "a_result_unknown" :trial nil} (run 0 [empty-b]))))))

(defn start-run
  "Trial a on a simulated clock. Returns [start requests, seconds, result]."
  [{:keys [snapshot! start backups listing done-at bvs relay-log] :or {snapshot! (fn [_]) start (fn [_ _] 200) listing 200}}]
  (let [t (atom 0) up (atom true) calls (atom 0) st (atom {:healthy #{} :foreign #{} :relay {:id ["r" "1"] :cursor "0 start" :rl 0 :events []}})
        full {:name "bk" :state "Completed" :size (str gib) :newlyUploadDataSize (str gib)
              :snapshotName "boxp891-b1-a-s1" :backupTargetName "gdrive-test-891"}
        env {:t t :up up}]
    (with-redefs [bc/deleting-bvs (if bvs #(bvs env) (constantly [])) ct/now-ms (fn [] @t) ct/sleep! (fn [] (swap! t + 5000)) bc/pause! (fn [ms] (swap! t + ms))
                  bc/relay-log (if relay-log #(relay-log env) (fn [] {:id ["r" "1"] :lines ["0 start"]}))
                  bc/available? (fn [_] @up) bc/all-volumes (constantly []) bc/all-backup-volumes (constantly [])
                  bc/other-test-pods (constantly [])
                  ct/snapshot! (fn [& _] (snapshot! env))
                  ct/backups-of-src (fn [] (if backups (backups env) (if (and done-at (>= @t (* 1000 done-at))) [full] [])))
                  ct/lh (fn [_ path & _]
                          (if (str/includes? path "snapshotBackup")
                            {:status (start env (swap! calls inc))}
                            {:status listing :body {:data []}}))]
      (let [r (bc/attempt #(bc/trial! st (first bc/trials)))]
        [@calls (get-in @st [:trials "a" :secs]) (:step r)]))))

(deftest start-is-checked-and-timed
  (testing "a stop condition that appears while the snapshot is made: no start request"
    (is (= [0 nil "a_production_impact"] (start-run {:snapshot! #(reset! (:up %) false) :done-at 100}))))
  (testing "it appears between a rejected start and the next one: no second request"
    (is (= [1 nil "a_production_impact"] (start-run {:start (fn [e _] (reset! (:up e) false) 500) :done-at 100}))))
  (testing "cannot read whether it already started: no second request"
    (is (= 1 (first (start-run {:start (fn [_ _] 500) :listing 503 :done-at 100})))))
  (testing "60 min from the first request, retries of the request included"
    (is (= [1 3600 "done"] (start-run {:done-at 3600})))
    (is (= [1 nil "a_timeout"] (start-run {:done-at 3605})))
    (is (= [2 3600 "done"] (start-run {:start (fn [_ n] (if (= n 1) 500 200)) :done-at 3600})))
    (is (= [2 nil "a_timeout"] (start-run {:start (fn [_ n] (if (= n 1) 500 200)) :done-at 3605}))))
  (testing "the time the snapshot took is not part of it"
    (is (= [1 3500 "done"] (start-run {:snapshot! #(swap! (:t %) + 500000) :done-at 4000}))))
  (testing "a slow answer that arrives after the limit is not accepted"
    (is (= [1 nil "a_timeout"]
           (start-run {:backups (fn [{:keys [t]}] (swap! t + 3601000)
                                  [{:name "bk" :state "Completed" :size "1" :newlyUploadDataSize "1"
                                    :snapshotName "boxp891-b1-a-s1" :backupTargetName "gdrive-test-891"}])}))))
  (testing "a start request that hangs past the limit"
    (is (= [1 nil "a_timeout"] (start-run {:start (fn [{:keys [t]} _] (swap! t + 3601000) 500) :done-at 0})))))

(defn retry-lines
  "n lines of a 403 in the relay's log, at the simulated time."
  [{:keys [t lines]} n]
  (swap! lines into (for [i (range n)]
                      (str (java.time.Instant/ofEpochMilli @t) " low level retry " (count @lines) "-" i " (error googleapi: Error 403: x)"))))

(defn whole-run
  "Setup and the 3 trials on a simulated clock, through the Job's own waits. `event`
  [env where] is called when the writer Pod is made (:write), the data is there (:written),
  a transfer starts (its volume) and a trial ends (\"a\" \"b\" \"c\"). The write takes 1800 s, each transfer 600 s."
  [event]
  (let [t (atom 0) id (atom ["r" "1"]) robust (atom "healthy") lines (atom ["0 start"])
        env {:t t :id id :robust robust :lines lines}
        writer (atom nil) written (atom false) starts (atom []) started (atom {}) ended (atom #{})
        h (apply str (repeat 64 "a"))
        st (atom {:healthy #{"pvc-1"} :foreign #{} :relay (bc/relay-start {:id ["r" "1"] :lines @lines})})
        blocks (into {} (map (juxt :vol :block) bc/trials))]
    (with-redefs [ct/now-ms (fn [] @t) ct/sleep! (fn [] (swap! t + 15000)) bc/pause! (fn [ms] (swap! t + ms))
                  bc/relay-log (fn [] {:id @id :lines @lines})
                  bc/available? (constantly true) bc/all-backup-volumes (constantly []) bc/other-test-pods (constantly [])
                  bc/all-volumes (fn [] [{:name "pvc-1" :robustness @robust}])
                  ct/create-volume! (fn [& _]) bc/expose! (fn [& _]) ct/snapshot! (fn [& _] (swap! t + 1000))
                  ct/wait-volume (fn [n & _] {:backupBlockSize (blocks n) :replicas [{:hostId "n" :diskID "d"}]})
                  ct/k8s (fn [m path & _]
                           (cond (str/starts-with? path "/apis/longhorn.io/") {:status 200 :body {:items []}}
                                 (= :post m) (do (reset! writer @t) (event env :write) {:status 201})
                                 (and (str/ends-with? path "/log") (>= (- @t @writer) 1800000))
                                 (do (when-not @written (reset! written true) (event env :written))
                                     {:raw (str "BEGIN-SHA\n" (str/join "\n" (for [k ["a" "b" "c"]] (str h "  " k "/f.bin"))) "\nEND-SHA\n")})
                                 :else {:status 200 :body {:status {:phase "Running"}}}))
                  ct/lh (fn [_ path & _]
                          (if (str/includes? path "snapshotBackup")
                            (let [vol (second (re-find #"volumes/([^?]+)" path))]
                              (swap! starts conj vol) (swap! started assoc vol @t) (event env vol) {:status 200})
                            {:status 200 :body {:data []}}))
                  ct/backups-of-src (fn []
                                      (let [vol (:src @ct/names) s (@started vol)]
                                        (when (and s (>= (- @t s) 600000))
                                          [{:name "bk" :state "Completed" :size (str gib) :newlyUploadDataSize (str gib)
                                            :snapshotName (str vol "-s1") :backupTargetName "gdrive-test-891"}])))]
      (add-watch st :end (fn [_ _ _ n]
                           (doseq [k (keys (:trials n)) :when (not (@ended k))]
                             (swap! ended conj k) (event env k))))
      (let [r (bc/attempt #(bc/work! st))]
        {:step (:step r) :starts (count @starts) :trials (:trials @st) :after-write (some->> @writer (- @t))}))))

(deftest watched-all-the-time
  (testing "nothing happens: 3 trials"
    (let [r (whole-run (fn [& _]))]
      (is (= ["done" 3 ["a" "b" "c"]] [(:step r) (:starts r) (sort (keys (:trials r)))]))))
  (testing "production degrades just after the write began: stopped at the next look, no transfer"
    (let [r (whole-run (fn [e w] (when (= :write w) (reset! (:robust e) "degraded"))))]
      (is (= ["setup_production_impact" 0] [(:step r) (:starts r)]))
      (is (<= (:after-write r) 75000))))
  (testing "the relay restarts during the write"
    (let [r (whole-run (fn [e w] (when (= :write w) (reset! (:id e) ["r" "2"]))))]
      (is (= ["setup_relay_changed" 0] [(:step r) (:starts r)]))))
  (testing "production degrades as the data is ready"
    (is (= ["setup_production_impact" 0]
           ((juxt :step :starts) (whole-run (fn [e w] (when (= :written w) (reset! (:robust e) "degraded"))))))))
  (testing "the relay restarts between two trials: the next one does not start"
    (is (= ["b_relay_changed" 1] ((juxt :step :starts) (whole-run (fn [e w] (when (= "a" w) (reset! (:id e) ["r" "2"])))))))
    (is (= ["c_relay_changed" 2] ((juxt :step :starts) (whole-run (fn [e w] (when (= "b" w) (reset! (:id e) ["r" "2"]))))))))
  (testing "its log was replaced between two trials"
    (is (= "b_relay_changed" (:step (whole-run (fn [e w] (when (= "a" w) (reset! (:lines e) ["9 start"]))))))))
  (testing "counts are per trial: 19 lines before a and 19 before b do not add up"
    (let [errs #(retry-lines % 19)
          r (whole-run (fn [e w] (when (#{:written "a"} w) (errs e))))]
      (is (= "done" (:step r)))
      (testing "but those before the start request of b are not of b's transfer"
        (is (= [0 0 0] (map #(get-in r [:trials % :e403_429]) ["a" "b" "c"]))))))
  (testing "lines during a transfer are of that trial"
    (let [r (whole-run (fn [e w] (when (= "boxp891-b1-b" w) (retry-lines e 5))))]
      (is (= "done" (:step r)))
      (is (= [0 5 0] (map #(get-in r [:trials % :e403_429]) ["a" "b" "c"])))
      (is (= [0 5 0] (map #(get-in r [:trials % :retries]) ["a" "b" "c"])))))
  (testing "20 before the start request still stop it"
    (is (= ["b_rate_limit" 1] ((juxt :step :starts) (whole-run (fn [e w] (when (= "a" w) (retry-lines e 20)))))))))

(deftest cleanup-rule
  (let [calls (atom [])
        fs (fn [pre work] {:preflight pre :work work :cleanup #(do (swap! calls conj :cleanup) {:ok true})})
        boom #(throw (ex-info "x" {:step "a_timeout"}))]
    (testing "preflight stop: nothing exists, no cleanup"
      (is (= {:step "a_timeout"} (bc/run-steps (fs boom (fn [])))))
      (is (= [] @calls)))
    (testing "work failed: cleanup runs and the step is kept"
      (is (= {:step "a_timeout" :cleanup {:ok true}} (bc/run-steps (fs (fn []) boom))))
      (is (= [:cleanup] @calls)))
    (testing "work ok"
      (is (= {:step "done" :cleanup {:ok true}} (bc/run-steps (fs (fn []) (fn []))))))
    (testing "the Job cannot see that Drive was listed: never ok by itself"
      (is (= "drive_unconfirmed" (:result (bc/summary {} {:step "done" :cleanup {:ok true}}))))
      (is (= "failed" (:result (bc/summary {} {:step "done" :cleanup {:ok false}}))))
      (is (= "failed" (:result (bc/summary {} {:step "a_timeout" :cleanup {:ok true}})))))))

(deftest time-budget
  (testing "§2: 8 h of the Pod = 5 h 45 min of work + 2 h 15 min kept for the cleanup"
    (is (= 28800 (+ bc/work-secs bc/cleanup-reserve-secs)))
    (testing "the limit counts from the Pod's start, never from an earlier Job start"
      (let [job (yaml/parse-string (slurp "argoproj/longhorn-gdrive-test/block-compare-job.yaml"))]
        (is (nil? (get-in job [:spec :activeDeadlineSeconds])))
        (is (= bc/job-secs (get-in job [:spec :template :spec :activeDeadlineSeconds])))
        (is (= 0 (get-in job [:spec :backoffLimit])))))
    (is (< bc/cleanup-phase-secs (- bc/cleanup-reserve-secs bc/cleanup-end-margin-secs)))
    (is (< 600 bc/quiet-secs)))
  (testing "the start is the creation of our own Pod; not readable = nothing is created"
    (is (= 1796245261000 (bc/pod-start-ms {:metadata {:creationTimestamp "2026-12-02T21:01:01Z"}})))
    (is (nil? (bc/pod-start-ms nil)))
    (is (nil? (bc/pod-start-ms {:metadata {}}))))
  (testing "past the limit no request leaves any more, whatever step is waiting"
    (let [calls (atom 0) t (atom 0) limit (* 1000 bc/work-secs)]
      (with-redefs [ct/now-ms (fn [] @t) ct/lh (fn [& _] (swap! calls inc) {:status 200 :body {}}) ct/k8s (fn [& _] (swap! calls inc) {:status 200})
                    ct/sleep! (fn [] (swap! t + 60000))]
        (is (= {:step "work_deadline"}
               (bc/attempt #(bc/with-work-deadline 0 (fn [] (ct/wait-until "never" 999999 (fn [] (ct/lh :get "/x") nil)))))))
        (is (<= (quot limit 60000) @calls (inc (quot limit 60000))))
        (reset! calls 0)
        (is (= {:step "work_deadline"} (bc/attempt #(bc/with-work-deadline 0 (fn [] (ct/k8s :get "/x"))))))
        (is (= 0 @calls))
        (testing "the cleanup afterwards is not cut"
          (is (= 200 (:status (ct/lh :get "/x")))))))))

(defn fake-cluster
  "A cluster of our 3 volumes, 3 backup volumes and Pod. `fail?` [method path n-th]
  -> true: that request gets 503. Returns [state cleanup-result]."
  [fail? & [late made pods unanswered pv unsent quiet]] ;; late: [seconds k name]: that object appears only then; made: volumes this run created (default all); pods: test Job Pods listed; unanswered: creates without an answer; pv: volume -> second its pvName is recorded (nil: never) for volumes whose pvCreate was sent
  (let [s (atom {:t 0 :pod true :vols (set (remove #(and late (= :vols (second late)) (= % (last late)) (contains? unanswered %)) bc/volumes)) :bvs (if late #{} (set (map #(str % "-11") bc/volumes))) :bks #{} :n {}})
        tick (fn [ms] (let [[at k nm] late t0 (:t @s)]
                        (swap! s update :t + ms)
                        (when (and late (<= t0 (* 1000 at)) (> (:t @s) (* 1000 at))) (swap! s update k conj nm))))
        answer (fn [method path & [body]]
                 (swap! s update-in [:n [method path]] (fnil inc 0))
                 (swap! s update-in [:first [method path]] #(or % (:t @s)))
                 (let [nm (last (str/split path #"/"))]
                   (if (fail? method path (get-in @s [:n [method path]]))
                     {:status 503}
                     (case method
                       :delete (do (swap! s (fn [x] (cond (str/includes? path "/pods/") (assoc x :pod false)
                                                          (str/includes? path "/backupvolumes/") (update x :bvs disj nm)
                                                          :else (update x :vols disj nm))))
                                   {:status 200 :body {}})
                       :post (let [vol (second (re-find #"backupvolumes/([^?]+)" path))]
                               (cond (str/ends-with? path "backupListByVolume")
                                     {:status 200 :body {:data (for [[v n] (:bks @s) :when (= v vol)]
                                                                 {:name n :volumeName v :state "Error" :backupTargetName "gdrive-test-891"})}}
                                     (str/ends-with? path "backupDelete")
                                     (do (swap! s update :bks disj [vol (:name body)]) {:status 200 :body {}})
                                     :else {:status 200 :body {}}))
                       (cond (str/includes? path "/pods?") {:status 200 :body {:items (or pods [])}}
                             (str/includes? path "/pods/") (if (:pod @s) {:status 200 :body {:metadata {:uid "w1" :annotations {(keyword "boxp926-owner") "job-pod"}}}} {:status 404})
                             (str/includes? path "/persistentvolumeclaims/") {:status (if ((:vols @s) nm) 200 404)}
                             (str/includes? path "/backupvolumes")
                             {:status 200 :body {:data (for [n (:bvs @s)] {:name n :volumeName (subs n 0 12) :backupTargetName "gdrive-test-891"})}}
                             :else {:status 200 :body {:data (for [n (:vols @s)]
                                                              (let [at (get pv n)]
                                                                (cond-> {:name n}
                                                                  (and at (>= (:t @s) (* 1000 at))) (assoc :kubernetesStatus {:pvName n}))))}})))))]
    (reset! bc/made (or made (set bc/volumes)))
    (reset! bc/unanswered (or unanswered #{})) (reset! bc/absent-since {})
    (reset! bc/pv-sent (set (keys pv))) (reset! bc/pv-held #{}) (reset! bc/backup-sent (not unsent))
    (with-redefs [bc/owner (constantly "job-pod") ct/now-ms (fn [] (:t @s)) bc/pause! tick
                  bc/relay-quiet? (fn [] (if quiet (quiet (:t @s)) true))
                  ct/lh (fn [m p & [b]] (answer m p b)) ct/k8s (fn [m p & _] (answer m p))]
      [s (bc/cleanup! 0)])))

(deftest cleanup-goes-on
  (let [gone? (fn [s] (= [false #{} #{} #{}] ((juxt :pod :vols :bvs :bks) @s)))]
    (testing "no error"
      (let [[s r] (fake-cluster (constantly false))]
        (is (:ok r)) (is (string? (:deleted_at r))) (is (gone? s))))
    (testing "any single request answered 503 once (delete, list, sync): all is still removed"
      (let [[s0 _] (fake-cluster (constantly false))]
        (doseq [req (keys (:n @s0))]
          (let [[s r] (fake-cluster (fn [m p n] (and (= [m p] req) (= 1 n))))]
            (is (:ok r) (str req)) (is (gone? s) (str req))))))
    (testing "one object that never goes: everything else is removed, the phase is reported"
      (doseq [[path step left] [["/v1/volumes/boxp891-b1-a" "cleanup_volume" [false #{"boxp891-b1-a"} #{}]]
                                ["/v1/backupvolumes/boxp891-b1-b-11" "cleanup_backup_volume" [false #{} #{"boxp891-b1-b-11"}]]
                                ["/pods/boxp891-b1-write" "cleanup_pod" [true #{} #{}]]]]
        (let [[s r] (fake-cluster (fn [m p _] (and (= :delete m) (str/ends-with? p path))))]
          (is (= {:ok false :step step} r))
          (is (= left ((juxt :pod :vols :bvs) @s))))))
    (testing "objects that appear late are deleted and the quiet time starts again"
      (doseq [[at k nm] [[95 :bvs "boxp891-b1-b-11"] [650 :bvs "boxp891-b1-c-11"] [300 :vols "boxp891-b1-a"]
                          [1 :bks ["boxp891-b1-a" "backup-1"]] [400 :bks ["boxp891-b1-c" "backup-2"]]]]
        (let [[s r] (fake-cluster (constantly false) [at k nm])]
          (is (:ok r) (str nm)) (is (gone? s) (str nm))
          (is (<= (* 1000 (+ at bc/quiet-secs)) (:t @s)) (str nm)))))
    (testing "the sync request or the list never answers: not ok"
      (is (= {:ok false :step "cleanup_sync"}
             (second (fake-cluster (fn [m p _] (str/ends-with? p "backupTargetSync"))))))
      (is (= {:ok false :step "cleanup_backup"}
             (second (fake-cluster (fn [m p _] (str/ends-with? p "backupListByVolume"))))))
      (testing "a backup without a backup volume that never goes"
        (let [[s r] (fake-cluster (fn [m p _] (str/ends-with? p "backupDelete")) [400 :bks ["boxp891-b1-c" "backup-2"]])]
          (is (= {:ok false :step "cleanup_backup"} r))
          (is (= [false #{} #{}] ((juxt :pod :vols :bvs) @s)))))
      (is (= {:ok false :step "cleanup_backup_volume"}
             (second (fake-cluster (fn [m p _] (and (= :get m) (= p "/v1/backupvolumes"))))))))
    (testing "a list that cannot be read is never taken as empty"
      (let [[_ r] (fake-cluster (fn [m p _] (and (= :get m) (= p "/v1/volumes"))))]
        (is (= {:ok false :step "cleanup_volume"} r))))
    (testing "everything fails: it ends before the Job is killed"
      (let [[s r] (fake-cluster (constantly true))]
        (is (false? (:ok r)))
        (is (< (:t @s) (* 1000 (- bc/job-secs bc/work-secs))))))))

(deftest cleanup-is-cut-at-its-end
  (testing "§2: the last round starts at 27898 s and every request takes 119 s: no request leaves after 27900 s"
    (doseq [step [1 7 60 119]]
      (let [end (* 1000 (- bc/job-secs bc/cleanup-end-margin-secs))
            t (atom (- end 2000 (* 1000 step)))
            late (atom 0)
            slow (fn [& _] (when (>= @t end) (swap! late inc)) (swap! t + 119000) {:status 503})]
        (reset! bc/made (set bc/volumes))
        (with-redefs [ct/now-ms (fn [] @t) bc/pause! (fn [ms] (assert (<= 0 ms)) (swap! t + ms))
                      ct/lh slow ct/k8s slow]
          (is (false? (:ok (bc/cleanup! 0))))
          (is (= 0 @late))
          (is (<= @t 28100000)))))
    (testing "only the settle rounds: something is left to delete just before the end"
      (let [end 27900000 t (atom (- end 61000)) late (atom 0)
            slow (fn [& _] (when (>= @t end) (swap! late inc)) (swap! t + 119000) {:status 503})
            quick-pod (fn [] [(fn [] (ct/k8s :delete "/p"))])]
        (with-redefs [ct/now-ms (fn [] @t) bc/pause! (fn [ms] (swap! t + ms)) ct/lh slow ct/k8s slow]
          (is (false? (:ok (bc/with-deadline end "cleanup_deadline" (fn [] (bc/settle! end quick-pod (fn [] []))))))))
        (is (= 0 @late))
        (is (<= @t 28100000))))))

(deftest only-what-this-run-made
  (testing "§2: b and c were made by another run after our preflight (409 on our create): only a and its backup volume are deleted"
    (let [deletes (atom [])
          [s r] (with-redefs [ct/lh (let [lh ct/lh] (fn [m p & a] (when (= :delete m) (swap! deletes conj p)) (apply lh m p a)))]
                  (fake-cluster (constantly false) nil #{"boxp891-b1-a"}))]
      (is (:ok r))
      (is (= [#{"boxp891-b1-b" "boxp891-b1-c"} #{"boxp891-b1-b-11" "boxp891-b1-c-11"}] ((juxt :vols :bvs) @s)))
      (is (not-any? #(re-find #"b1-[bc]" %) @deletes))))
  (testing "setup: a create that was not answered 2xx does not make the volume ours"
    (reset! bc/made #{})
    (with-redefs [bc/start-phase! (fn [& _]) bc/guard! (fn [& _])
                  ct/create-volume! (fn [v _] (when (= v "boxp891-b1-b") (ct/fail! "volume_create" {:http 409})))
                  ct/wait-volume (fn [& _] {:state "detached" :backupBlockSize "2097152"})]
      (is (= "volume_create" (:step (bc/attempt #(bc/setup! (atom {})))))))
    (is (= #{"boxp891-b1-a"} @bc/made))))

(deftest unanswered-create
  (testing "§2: a create without an answer (timeout, 503) is remembered, a 409 is not"
    (doseq [[thrown expect] [[(ex-info "t" {:step "volume_create" :http 503}) #{"boxp891-b1-b"}]
                             [(java.net.http.HttpTimeoutException. "timeout") #{"boxp891-b1-b"}]
                             [(ex-info "t" {:step "volume_create" :http 409}) #{}]]]
      (reset! bc/made #{}) (reset! bc/unanswered #{})
      (with-redefs [bc/start-phase! (fn [& _]) bc/guard! (fn [& _])
                    ct/create-volume! (fn [v _] (when (= v "boxp891-b1-b") (throw thrown)))
                    ct/wait-volume (fn [& _] {:state "detached" :backupBlockSize "2097152"})]
        (is (= "volume_create" (:step (bc/attempt #(bc/setup! (atom {})))))))
      (is (= #{"boxp891-b1-a"} @bc/made))
      (is (= expect @bc/unanswered) (str thrown))))
  (let [deletes (fn [s] (set (filter #(re-find #"b1-b" %) (keep (fn [[[m p] _]] (when (= :delete m) p)) (:n @s)))))
        other {:metadata {:name "block-compare-1-zz" :creationTimestamp "1970-01-01T00:00:10Z"} :status {:phase "Succeeded"}}
        older {:metadata {:name "capacity-1-x" :creationTimestamp "1969-12-31T00:00:00Z"} :status {:phase "Failed"}}]
    (testing "the volume was made after all and no other test Pod since ours: ours, deleted with its backup volume"
      (let [[s r] (fake-cluster (constantly false) nil #{"boxp891-b1-a"} [older] #{"boxp891-b1-b"})]
        (is (:ok r))
        (is (= #{"boxp891-b1-c"} (:vols @s)))
        (is (contains? (deletes s) "/v1/volumes/boxp891-b1-b"))
        (is (= #{"boxp891-b1-c-11"} (:bvs @s)))))
    (testing "the volume is not there for quiet-secs: nothing is sent to it, then it is out of the question"
      (let [[s r] (with-redefs [] (fake-cluster (constantly false) nil #{"boxp891-b1-a"} [] #{"boxp891-b1-x"}))]
        (is (:ok r))
        (is (<= (* 1000 2 bc/quiet-secs) (:t @s)) "absent for quiet-secs, then quiet for quiet-secs")
        (is (empty? (filter #(re-find #"b1-x" %) (map (comp second first) (:n @s)))) "no DELETE to x")))
    (testing "§2: not in the first list, there in a later one: still ours, deleted"
      (doseq [at [1 95 300 600]]
        (let [[s r] (fake-cluster (constantly false) [at :vols "boxp891-b1-b"] #{"boxp891-b1-a"} [] #{"boxp891-b1-b"})]
          (is (:ok r) (str at))
          (is (not (contains? (:vols @s) "boxp891-b1-b")) (str at))
          (is (contains? (deletes s) "/v1/volumes/boxp891-b1-b") (str at)))))
    (testing "a list that fails in between starts the absent time again"
      (let [[s r] (fake-cluster (fn [m p n] (and (= :get m) (= p "/v1/volumes") (= 30 n))) nil #{"boxp891-b1-a"} [] #{"boxp891-b1-x"})]
        (is (:ok r))
        (is (empty? (filter #(re-find #"b1-x" %) (map (comp second first) (:n @s)))))))
    (testing "another test Pod was made after ours: not ours, never deleted"
      (let [[s r] (fake-cluster (constantly false) nil #{"boxp891-b1-a"} [other] #{"boxp891-b1-b"})]
        (is (:ok r))
        (is (empty? (deletes s)))
        (is (contains? (:vols @s) "boxp891-b1-b"))))
    (testing "the volume list cannot be read: not ok, never taken as gone"
      (let [[_ r] (fake-cluster (fn [m p _] (and (= :get m) (= p "/v1/volumes"))) nil #{} [] #{"boxp891-b1-b"})]
        (is (= {:ok false :step "cleanup_volume"} r))))))

(deftest pv-recorded-before-volume-delete
  (testing "§2: the volume is deleted only after Longhorn recorded its PV"
    (let [first-delete (fn [s v] (get-in @s [:first [:delete (str "/v1/volumes/" v)]]))
          [s r] (fake-cluster (constantly false) nil nil nil nil {"boxp891-b1-a" 40 "boxp891-b1-c" 400})]
      (is (:ok r))
      (is (= #{} (:vols @s)))
      (is (<= 40000 (first-delete s "boxp891-b1-a")) "a: not before its PV was recorded")
      (is (< (first-delete s "boxp891-b1-a") 60000) "a: at the next look after it was recorded")
      (is (= 0 (first-delete s "boxp891-b1-b")) "b: pvCreate never sent, deleted at once")
      (is (<= 400000 (first-delete s "boxp891-b1-c") 460000) "c: recorded late (400 s), deleted at the next look after it")))
  (testing "a volume list that cannot be read: no delete for a volume whose pvCreate was sent, until its record is seen"
    (let [[s _] (fake-cluster (fn [m p n] (and (= :get m) (= p "/v1/volumes") (<= n 3))) nil nil nil nil {"boxp891-b1-a" 0})]
      (is (pos? (get-in @s [:first [:delete "/v1/volumes/boxp891-b1-a"]])))))
  (testing "setup! marks a volume before its pvCreate is sent (an answer may be lost)"
    (reset! bc/made #{}) (reset! bc/unanswered #{}) (reset! bc/pv-sent #{})
    (with-redefs [bc/start-phase! (fn [& _]) bc/guard! (fn [& _])
                  ct/create-volume! (fn [& _])
                  ct/wait-volume (fn [v & _] {:state "detached" :backupBlockSize (:block (first (filter #(= v (:vol %)) bc/trials)))
                                              :replicas [{:hostId "n1" :diskID "d1"}]})
                  bc/placement (constantly {:node "n1" :disk "d1"})
                  ct/lh (fn [_ p & _] (if (and (str/includes? p "boxp891-b1-b") (str/includes? p "pvCreate")) (throw (java.net.http.HttpTimeoutException. "timeout")) {:status 200 :body {}}))
                  ct/k8s (fn [& _] {:status 200 :body {:status {:phase "Bound"}}})]
      (bc/attempt #(bc/setup! (atom {}))))
    (is (= #{"boxp891-b1-a" "boxp891-b1-b"} @bc/pv-sent))))

(load-file "argoproj/longhorn-gdrive-test/scripts/block-compare-report.bb")
(alias 'br 'block-compare-report)

(defn engine-line [vol snap bs blocks new]
  (str "[" vol "-r-922f2095] time=\"2026-12-02T17:29:58Z\" level=info msg=\"Created snapshot changed blocks: "
       blocks " mappings, " blocks " blocks and " new " new blocks\" func=backupstore.performBackup backup_block_size=" bs
       " event=backup object=snapshot pkg=backupstore reason=complete snapshot=" snap))

(deftest new-blocks
  (let [t (fn [k bs mib] {:block bs :snap (str "boxp891-b1-" k "-s1") :secs 1600 :mib_s mib :newly 1 :e403_429 0 :e5xx 0})
        res {:result "ok" :verdict "fixed_wait"
             :trials {:a (t "a" "2097152" 0.64) :b (t "b" "16777216" 2.56) :c (t "c" "2097152" 0.62)}}
        lines [(engine-line "boxp891-c1-src" "boxp891-c1-s1" 2097152 15810 15388)
               (engine-line "boxp891-b1-a" "boxp891-b1-a-s1" 2097152 530 515)
               (engine-line "boxp891-b1-b" "boxp891-b1-b-s1" 16777216 70 66)
               (engine-line "boxp891-b1-c" "boxp891-b1-c-s1" 2097152 530 516)]]
    (testing "the engine's count of each trial, not size / block size"
      (is (= [515 66 516] (map #(get-in (br/report res lines) [:trials % :new_blocks]) [:a :b :c])))
      (is (= "fixed_wait" (:verdict (br/report res lines)))))
    (testing "missing, duplicated or with another block size: not known, no conclusion"
      (doseq [ls [(vec (butlast lines)) (conj lines (last lines))
                  (assoc lines 3 (engine-line "boxp891-b1-c" "boxp891-b1-c-s1" 16777216 70 66))]]
        (is (nil? (get-in (br/report res ls) [:trials :c :new_blocks])))
        (is (= "incomplete" (:verdict (br/report res ls))))))
    (testing "a stopped run keeps its trials and stays incomplete"
      (is (= "incomplete" (:verdict (br/report (assoc (update res :trials dissoc :c) :verdict "incomplete") lines)))))))

(deftest drive-cleanup-confirmation
  (let [res {:result "drive_unconfirmed" :cleanup {:ok true :deleted_at "2026-12-02T22:00:00Z"}}
        tgt (fn [at avail] {:status {:available avail :lastSyncedAt at}})
        bv (fn [t v] {:spec {:backupTargetName t :volumeName v}})
        other {:items [(bv "gdrive-test-891" "boxp891-c1-src") (bv "default" "pvc-1")]}
        left {:items [(bv "gdrive-test-891" "boxp891-b1-b")]}
        late "2026-12-02T22:01:01Z"]
    (testing "a completed listing that began over 60 s after the deletion, and nothing of ours in it"
      (is (= "clean" (br/drive-check res (tgt late true) other)))
      (is (= "remains" (br/drive-check res (tgt late true) left))))
    (testing "the listing failed (lastSyncedAt stays), is too early, or is not readable: not known"
      (doseq [[t b] [[(tgt "2026-12-02T22:00:30Z" true) other]
                     [(tgt "2026-12-02T21:59:00Z" true) other]
                     [(tgt late false) other] [(tgt nil true) other] [nil other] [(tgt late true) nil]]]
        (is (= "unconfirmed" (br/drive-check res t b)))))
    (testing "a cleanup that failed in the cluster has no deletion time"
      (is (= "unconfirmed" (br/drive-check {:cleanup {:ok false :step "cleanup_volume"}} (tgt late true) other))))
    (testing "result ok needs both"
      (is (= "ok" (:result (br/with-drive res "clean"))))
      (is (= "failed" (:result (br/with-drive res "remains"))))
      (is (= "drive_unconfirmed" (:result (br/with-drive res "unconfirmed"))))
      (is (= "failed" (:result (br/with-drive (assoc res :result "failed") "clean")))))))

(deftest cluster-cleanup-confirmation
  (let [item (fn [n & [m]] (merge {:metadata {:name n}} m))
        foreign [(item "boxp891-c1-src" {:spec {:claimRef {:name "boxp891-c1-src"}}}) (item "pvc-1")
                 (item "backup-3ba3fd6b60ae433a" {:status {:volumeName "boxp891-c1-src"}})]
        lists (fn [m] (merge (zipmap br/cluster-kinds (repeat {:items foreign})) m))]
    (testing "others only"
      (is (= ["clean" []] (br/cluster-check (lists {})))))
    (testing "every kind counts, also while it is being deleted"
      (is (some #{["persistentvolumes"]} br/cluster-kinds))
      (doseq [k br/cluster-kinds]
        (is (= "remains" (first (br/cluster-check (lists {k {:items [(item "boxp891-b1-a" {:metadata {:name "boxp891-b1-a" :deletionTimestamp "x"}})]}})))))))
    (testing "objects with a random name are ours by their volume"
      (doseq [m [{:spec {:volume "boxp891-b1-a"}} {:spec {:volumeName "boxp891-b1-b"}} {:status {:volumeName "boxp891-b1-c"}}
                 {:spec {:source {:persistentVolumeName "boxp891-b1-a"}}} {:spec {:claimRef {:name "boxp891-b1-a"}}}]]
        (is (= "remains" (first (br/cluster-check (lists {(first br/cluster-kinds) {:items [(item "random-1" m)]}})))))))
    (testing "a backup stopped before its BackupVolume existed: random name, empty status"
      (doseq [m [{:metadata {:name "backup-1" :labels {:backup-volume "boxp891-b1-a"}}}
                 {:spec {:snapshotName "boxp891-b1-c-s1"} :status {:state "Error" :volumeName ""}}]]
        (is (= ["remains" 1] (update (br/cluster-check (lists {["backups.longhorn.io" "-n" "longhorn-system"] {:items [(item "backup-1" m)]}})) 1 count)))))
    (testing "one kind that cannot be read: not known"
      (doseq [k br/cluster-kinds]
        (is (= "unconfirmed" (first (br/cluster-check (lists {k nil})))))))
    (testing "result ok only when clean"
      (is (= "ok" (:result (br/with-cluster {:result "ok"} ["clean" []]))))
      (is (= "failed" (:result (br/with-cluster {:result "ok"} ["remains" ["x"]]))))
      (is (= "drive_unconfirmed" (:result (br/with-cluster {:result "drive_unconfirmed"} ["clean" []]))))
      (is (= "cluster_unconfirmed" (:result (br/with-cluster {:result "ok"} ["unconfirmed" []]))))
      (is (= "failed" (:result (br/with-cluster {:result "failed"} ["unconfirmed" []])))))))

(deftest whole-backup-volume-deletion
  (let [res {:at "2026-12-02T21:00:00Z" :foreign_bvs ["boxp891-c1-src-27d8c37d"]}
        bv (fn [m] {:metadata (merge {:name "boxp891-c1-src-27d8c37d" :creationTimestamp "2026-12-02T04:03:55Z"} m)
                    :spec {:backupTargetName "gdrive-test-891" :volumeName "boxp891-c1-src"}})
        deleting (bv {:deletionTimestamp "2026-12-02T20:59:00Z"})]
    (testing "after the Job: still there, not deleting, not made again"
      (is (true? (br/exclusive? res {:items [(bv {})]})))
      (is (true? (br/exclusive? (assoc res :foreign_bvs []) {:items []})))
      (doseq [items [[deleting] [] [(bv {:creationTimestamp "2026-12-02T21:30:00Z"})]]]
        (is (false? (br/exclusive? res {:items items}))))
      (is (false? (br/exclusive? res nil)))
      (is (false? (br/exclusive? (dissoc res :foreign_bvs) {:items [(bv {})]}))))
    (testing "not exclusive: no conclusion and not ok"
      (is (= {:exclusive false :verdict "incomplete" :result "failed"}
             (br/with-exclusive {:verdict "fixed_wait" :result "ok"} false)))
      (is (= {:exclusive true :verdict "fixed_wait" :result "ok"}
             (br/with-exclusive {:verdict "fixed_wait" :result "ok"} true))))
    (testing "before the start: nothing on the target is being deleted, both lists readable"
      (is (true? (br/ready-before? {:items [(bv {})]} {:items [(bv {})]})))
      (is (false? (br/ready-before? {:items [deleting]} {:items []})))
      (is (false? (br/ready-before? {:items []} {:items [{:metadata {:deletionTimestamp "x"}}]})))
      (is (true? (br/ready-before? {:items []} {:items [{:metadata {:deletionTimestamp "x" :labels {:backup-target "default"}}}]})))
      (is (false? (br/ready-before? {:items []} {:items [{:metadata {:deletionTimestamp "x" :labels {:backup-target "gdrive-test-891"}}}]})))
      (is (false? (br/ready-before? nil {:items []})))
      (is (false? (br/ready-before? {:items []} nil)))))
  (is (= ["boxp891-c1-src-27"]
         (bc/foreign-backup-volumes [{:name "boxp891-c1-src-27" :volumeName "boxp891-c1-src" :backupTargetName "t"}
                                     {:name "pvc-1-x" :volumeName "pvc-1" :backupTargetName "default"}
                                     {:name "boxp891-b1-a-1" :volumeName "boxp891-b1-a" :backupTargetName "t"}] "t")))
  (is (= ["x"] (:foreign_bvs (bc/summary {:foreign_bvs ["x"]} {:step "done" :cleanup {:ok true}})))))

(deftest engine-log-errors-hide-the-token
  ;; spec §2: a failed Loki read leaves new_blocks unknown (verdict incomplete)
  ;; and prints only the status, never the request (it carries the token).
  (let [status (atom 503)
        body (atom "{}")
        stop (org.httpkit.server/run-server (fn [_] {:status @status :body @body}) {:port 0 :legacy-return-value? false})
        port (org.httpkit.server/server-port stop)
        secret "dummy-secret-token-926"
        res {:at "1" :end "2" :verdict "fixed_wait"
             :trials {:a {:snap "s" :block 2097152} :b {:snap "s" :block 16777216} :c {:snap "s" :block 2097152}}}
        run (fn [url]
              (let [err (java.io.StringWriter.) out (java.io.StringWriter.)
                    v (binding [*err* err *out* out]
                        (with-redefs [br/env {"GRAFANA_URL" url "LOKI_UID" "u" "GRAFANA_SERVICE_ACCOUNT_TOKEN" secret}]
                          (try (br/engine-lines res) (catch Throwable t (str "thrown " t (ex-data t))))))]
                [v (str err out)]))]
    (try
      (testing "HTTP 503: no lines, the status is printed, the token is not"
        (let [[v printed] (run (str "http://127.0.0.1:" port))]
          (is (nil? v))
          (is (str/includes? printed "503"))
          (is (not (str/includes? printed secret)))
          (is (= "incomplete" (:verdict (br/report res v))))))
      (testing "connection refused: no lines, no token"
        (let [[v printed] (run "http://127.0.0.1:1")]
          (is (nil? v))
          (is (not (str/includes? (str v printed) secret)))))
      (testing "HTTP 200 with a body that is not JSON: no lines, no token"
        (reset! status 200) (reset! body "<html>")
        (let [[v printed] (run (str "http://127.0.0.1:" port))]
          (is (nil? v))
          (is (not (str/includes? (str v printed) secret)))))
      (testing "HTTP 200: the lines are returned"
        (reset! body "{\"data\":{\"result\":[{\"values\":[[\"1\",\"line-x\"]]}]}}")
        (let [[v _] (run (str "http://127.0.0.1:" port))]
          (is (= ["line-x"] v))))
      (finally (org.httpkit.server/server-stop! stop)))))


(defn about-line [ms json] (str (java.time.Instant/ofEpochMilli ms) " DRIVE-ABOUT " json))

(deftest drive-real-free-space
  (let [now 1800000000000 min 60000 tb 4500000000000
        ok (fn [free] (str "{\"total\":" (+ free 100) ",\"used\":100,\"free\":" free "}"))]
    (testing "§2 examples: the newest DRIVE-ABOUT line, at most 900 s old, free >= 5 GiB"
      (is (bc/drive-space-ok? (bc/drive-free [(about-line (- now (* 2 min)) (ok tb))] now)))
      (is (not (bc/drive-space-ok? (bc/drive-free [(about-line (- now (* 2 min)) (ok gib))] now))))
      (is (bc/drive-space-ok? (bc/drive-free [(about-line (- now (* 2 min)) (ok (* 5 gib)))] now)))
      (is (not (bc/drive-space-ok? (bc/drive-free [(about-line (- now (* 2 min)) (ok (dec (* 5 gib))))] now)))))
    (testing "too old, error after a good one, no free (no limit known), none at all"
      (is (nil? (bc/drive-free [(about-line (- now (* 16 min)) (ok tb))] now)))
      (is (= tb (bc/drive-free [(about-line (- now (* 15 min)) (ok tb))] now)))
      (is (nil? (bc/drive-free [(about-line (- now (* 7 min)) (ok tb)) (about-line (- now min) "error")] now)))
      (is (nil? (bc/drive-free [(about-line (- now min) "{\"total\":1,\"used\":1}")] now)))
      (is (nil? (bc/drive-free ["2026-12-03T00:00:00Z NOTICE: start"] now)))
      (is (nil? (bc/drive-free [] now)))
      (is (not (bc/drive-space-ok? nil))))
    (testing "the relay's other lines do not count it, and it does not count as a retry / 403 / 5xx"
      (let [l (about-line (- now min) (ok tb))]
        (is (not (bc/counted-line? l)))))))

(defn preflight-run
  "Preflight against a quiet cluster. `lines-at` gives the relay's log at a time;
  `pod` the GET answer for boxp891-b1-write. Returns [step drive_free relay? made waited-ms]."
  [lines-at & [pod bvs-at]]
  (let [t0 1800000000000 now (atom t0) made (atom 0) st (atom {})]
    (with-redefs [ct/now-ms (fn [] @now)
                  bc/deleting-bvs (fn [] (if bvs-at (bvs-at (- @now t0)) []))
                  ct/sleep! (fn [] (swap! now + 5000))
                  ct/k8s (fn [m p & _] (when (not= :get m) (swap! made inc))
                           (if (str/ends-with? p "/pods/boxp891-b1-write")
                             (or pod {:status 404})
                             {:status 200 :body {:metadata {:creationTimestamp "2027-01-15T08:00:00Z"} :items []}}))
                  ct/lh (fn [m & _] (when (not= :get m) (swap! made inc)) {:status 200 :body {:data []}})
                  bc/available? (constantly true) bc/all-volumes (constantly []) bc/all-backup-volumes (constantly [])
                  bc/own-backups (constantly []) bc/other-test-pods (constantly []) bc/foreign-now (constantly #{})
                  bc/relay-log (fn [] (when-let [ls (lines-at (- @now t0) @now)] {:id ["r" "1"] :lines ls}))]
      [(:step (bc/attempt #(bc/preflight! st))) (:drive_free @st) (some? (:relay @st)) @made (- @now t0)])))

(deftest preflight-checks-drive-space
  (let [good (fn [free] (fn [_ now] [(about-line (- now 60000) (str "{\"total\":" (+ free 1) ",\"used\":1,\"free\":" free "}"))]))]
    (testing "1 GiB free: drive_space at once, nothing made, no relay position taken"
      (is (= ["drive_space" gib false 0 0] (preflight-run (good gib)))))
    (testing "4.5 TB free: preflight passes at once and keeps the relay"
      (is (= ["done" 4500000000000 true 0 0] (preflight-run (good 4500000000000)))))
    (testing "§2: just after the relay started there is no line yet: wait; a line after 2 min -> start"
      (let [[step free relay? made waited] (preflight-run (fn [dt now] (if (< dt 120000) ["2026-12-03T00:00:00Z NOTICE: start"] ((good 4500000000000) dt now))))]
        (is (= ["done" 4500000000000 true 0] [step free relay? made]))
        (is (<= 120000 waited 130000))))
    (testing "§2: no line in 900 s (about.get hangs): drive_space, nothing made"
      (let [[step free relay? made waited] (preflight-run (constantly ["2026-12-03T00:00:00Z NOTICE: start"]))]
        (is (= ["drive_space" nil false 0] [step free relay? made]))
        (is (<= 900000 waited 910000))))
    (testing "the newest line is error: wait for a good one"
      (is (= "done" (first (preflight-run (fn [dt now] (if (< dt 60000) [(about-line now "error")] ((good 4500000000000) dt now))))))))))

(deftest relay-serves-before-about
  (testing "§2: about runs in the background; serve is not behind a Drive about.get"
    (let [d (some #(when (= "Deployment" (:kind %)) %) (yaml/parse-string (slurp "argoproj/longhorn-gdrive-test/relay.yaml") :load-all true))
          sh (first (:args (first (get-in d [:spec :template :spec :containers]))))
          lines (map str/trim (str/split-lines sh))
          serve (first (keep-indexed #(when (str/starts-with? %2 "rclone serve s3") %1) lines))]
      (is (some? serve))
      (is (not-any? #(= "about" %) (take serve lines)))
      (is (some #(re-matches #"\(about; while sleep 300; do about; done\) &" %) (take serve lines))))))

(defn relay-about-line
  "Runs the relay's about() from relay.yaml with rclone replaced by one that prints `json`."
  [json]
  (let [d (some #(when (= "Deployment" (:kind %)) %) (yaml/parse-string (slurp "argoproj/longhorn-gdrive-test/relay.yaml") :load-all true))
        sh (first (:args (first (get-in d [:spec :template :spec :containers]))))
        body (->> (str/split-lines sh)
                  (drop-while #(not (str/starts-with? (str/trim %) "about() {")))
                  (take-while #(not= "}" (str/trim %))))
        script (str "rclone() { printf '%s' \"$RELAY_ABOUT_JSON\"; }\n" (str/join "\n" body) "\n}\nabout\n")]
    (is (seq body))
    (str/trim (:out (shell/sh "sh" "-c" script :env {"RELAY_ABOUT_JSON" json "PATH" (System/getenv "PATH")})))))

(deftest relay-about-over-quota
  (testing "§2: over the quota rclone gives a negative free; the relay logs the numbers and the Job stops at once"
    (let [over "{\"total\":100,\"used\":110,\"free\":-10}"]
      (is (= (str "DRIVE-ABOUT " over) (relay-about-line over)))
      (is (= ["drive_space" -10 false 0 0] (preflight-run (fn [_ now] [(about-line (- now 60000) over)]))))))
  (testing "a usual answer is logged on one line; anything else is error (no other text reaches the log)"
    (is (= "DRIVE-ABOUT {\"total\":9,\"used\":1,\"free\":8}" (relay-about-line "{ \"total\": 9,\n \"used\": 1,\n \"free\": 8 }")))
    (doseq [bad ["" "{\"free\":\"x\"}" "{\"free\":--1}" "{\"free\":1-2}" "{\"free\":-}" "{\"token\":\"abc\"}" "oops"]]
      (is (= "DRIVE-ABOUT error" (relay-about-line bad)) bad))))

(def owner-ann (keyword "boxp926-owner"))

(deftest pod-owner
  (testing "§2: a Pod of the same name left before the start: leftover, nothing made"
    (let [r (preflight-run (fn [_ now] [(about-line now "{\"total\":9,\"used\":1,\"free\":9000000000000}")]) {:status 200 :body {:metadata {:uid "x"}}})]
      (is (= ["leftover" 0] [(first r) (nth r 3)]))))
  (testing "the writer Pod carries our Pod name"
    (with-redefs [bc/owner (constantly "block-compare-1-abc")]
      (is (= "block-compare-1-abc" (get-in (bc/writer-pod) [:metadata :annotations owner-ann])))))
  (let [run (fn [pod]
              (let [deletes (atom [])]
                (with-redefs [bc/owner (constantly "job-pod")
                              ct/k8s (fn [m p & [b]] (if (= :delete m) (do (swap! deletes conj [p b]) {:status 200}) pod))]
                  (doseq [a (bc/delete-pod)] (a))
                  [@deletes (bc/pod-gone?)])))]
    (testing "ours: deleted with its uid as precondition"
      (let [[ds gone?] (run {:status 200 :body {:metadata {:uid "u1" :annotations {owner-ann "job-pod"}}}})]
        (is (= [["/api/v1/namespaces/longhorn-gdrive-test/pods/boxp891-b1-write" {:apiVersion "v1" :kind "DeleteOptions" :preconditions {:uid "u1"}}]]
               (map (fn [[p b]] [(str/replace p #"namespaces/[^/]+" "namespaces/longhorn-gdrive-test") b]) ds)))
        (is (false? gone?))))
    (testing "someone else's Pod of the same name (HTTP 409 on our create): never deleted, not ours to wait for"
      (doseq [pod [{:status 200 :body {:metadata {:uid "u2"}}}
                   {:status 200 :body {:metadata {:uid "u2" :annotations {owner-ann "other-job"}}}}]]
        (is (= [[] true] (run pod)))))
    (testing "gone, or not readable"
      (is (= [[] true] (run {:status 404})))
      (is (= [[] false] (run {:status 503}))))))

(deftest deployed-with-the-relay
  (testing "§2: no later sync wave (a failed Job of wave 0 would hold it back); the Job waits for the new relay itself"
    (let [job (yaml/parse-string (slurp "argoproj/longhorn-gdrive-test/block-compare-job.yaml"))]
      (is (nil? (get-in job [:metadata :annotations (keyword "argocd.argoproj.io/sync-wave")])))))
  (testing "no Ready relay yet (Recreate rollout): wait, then start on the new one"
    (let [[step _ relay? made waited] (preflight-run (fn [dt now] (when (>= dt 120000) [(about-line (- now 60000) "{\"total\":9,\"used\":1,\"free\":4500000000000}")])))]
      (is (= ["done" true 0] [step relay? made]))
      (is (<= 120000 waited 130000)))))


(deftest schedule-window
  (testing "§2 計測の時間帯: the Pod is made 02:45..18:00 UTC, else schedule_window"
    (let [at #(.toEpochMilli (java.time.Instant/parse (str "2026-12-03T" % "Z")))]
      (is (true? (bc/schedule-clear? (at "05:40:00"))))
      (is (true? (bc/schedule-clear? (at "18:00:00"))))
      (is (false? (bc/schedule-clear? (at "18:01:00"))))
      (is (false? (bc/schedule-clear? (at "02:44:00"))))
      (is (true? (bc/schedule-clear? (at "02:45:00"))))
      (is (false? (bc/schedule-clear? (at "23:50:00"))))
      (is (false? (bc/schedule-clear? (at "00:30:00"))))
      (is (false? (bc/schedule-clear? nil)))))
  (testing "preflight stops before anything is read or made"
    (let [st (atom {}) calls (atom 0)]
      (with-redefs [ct/k8s (fn [m p & _] (swap! calls inc)
                             (if (str/ends-with? p "/pods/boxp891-b1-write")
                               {:status 404}
                               {:status 200 :body {:metadata {:creationTimestamp "2027-01-15T19:00:00Z"}}}))
                    ct/lh (fn [& _] (swap! calls inc) {:status 200 :body {:data []}})
                    bc/available? (fn [_] (swap! calls inc) true)]
        (is (= "schedule_window" (:step (bc/attempt #(bc/preflight! st)))))
        (is (= 1 @calls))))))


(deftest stop-as-soon-as-known
  ;; §2 停止条件: each condition stops the run as soon as it is known, before the
  ;; slower looks after it (relay → production → other test Pods → other backups).
  (let [t (atom 0) called (atom [])
        slow (fn [k v] (fn [& _] (swap! called conj k) (swap! t + 119000) v))
        lines ["2026-12-03T00:00:00Z start"]
        err (vec (for [i (range 20)] (str "2026-12-03T00:01:00Z low level retry " i " (error googleapi: Error 429: x)")))
        run (fn [log-lines vols default?]
              (reset! t 0) (reset! called [])
              (let [st (atom {:phase "b" :healthy #{"pvc-1"} :foreign #{}
                              :relay (bc/relay-start {:id ["r" "1"] :lines lines})})]
                (with-redefs [ct/now-ms (fn [] @t)
                              bc/relay-log (fn [] (swap! called conj :relay) {:id ["r" "1"] :lines log-lines})
                              bc/deleting-bvs (fn [] (swap! called conj :bv) [])
                              bc/all-volumes (slow :volumes vols)
                              bc/available? (slow :target default?)
                              bc/other-test-pods (slow :pods [])
                              bc/foreign-now (slow :foreign #{})]
                  (let [r (bc/attempt #(bc/guard! st))]
                    {:step (:step r) :called @called :secs (/ @t 1000)}))))]
    (testing "20 x 403/429 in the relay log: stopped before any slow look"
      (let [r (run (into lines err) [{:name "pvc-1" :robustness "healthy"}] true)]
        (is (= "b_rate_limit" (:step r)))
        (is (= [:relay] (:called r)))
        (is (= 0 (:secs r)))))
    (testing "the relay changed: stopped before any slow look"
      (let [r (run ["other"] [{:name "pvc-1" :robustness "healthy"}] true)]
        (is (= ["b_relay_changed" [:relay]] [(:step r) (:called r)]))))
    (testing "production degraded: other test Pods and other backups are not waited for"
      (let [r (run lines [{:name "pvc-1" :robustness "degraded"}] true)]
        (is (= "b_production_impact" (:step r)))
        (is (not-any? #{:pods :foreign} (:called r)))))
    (testing "nothing wrong: every look is made, the relay goes on"
      (let [r (run lines [{:name "pvc-1" :robustness "healthy"}] true)]
        (is (= "done" (:step r)))
        (is (= #{:relay :bv :volumes :target :pods :foreign} (set (:called r))))))))

(deftest backup-volume-deletion-seen-by-the-job
  ;; §2 Job 自身が CR を見る (CD-01): get/list of backupvolumes.longhorn.io only.
  (let [bv (fn [n t & [del]] {:metadata (cond-> {:name n :labels {:backup-target t}} del (assoc :deletionTimestamp del))
                              :spec {:backupTargetName t}})
        listed (fn [r] (with-redefs [ct/k8s (fn [m p & _] (is (= :get m))
                                               (is (= "/apis/longhorn.io/v1beta2/namespaces/longhorn-system/backupvolumes" p))
                                               r)]
                         (bc/deleting-bvs)))]
    (testing "nothing on the relay being deleted: []"
      (is (= [] (listed {:status 200 :body {:items [(bv "boxp891-c1-src-27d8c37d" "gdrive-test-891") (bv "pvc-1-x" "default")]}}))))
    (testing "ours being deleted: its name"
      (is (= ["boxp891-c1-src-27d8c37d"]
             (listed {:status 200 :body {:items [(bv "boxp891-c1-src-27d8c37d" "gdrive-test-891" "2026-12-03T07:00:00Z")]}}))))
    (testing "another target being deleted: not ours"
      (is (= [] (listed {:status 200 :body {:items [(bv "pvc-1-x" "default" "2026-12-03T07:00:00Z")]}}))))
    (testing "target empty / unknown: may be on the relay"
      (is (= ["x"] (listed {:status 200 :body {:items [{:metadata {:name "x" :deletionTimestamp "t"}}]}}))))
    (testing "not readable: :unknown"
      (doseq [r [{:status 403 :body {}} {:status 200 :body {}} {:status 200 :body {:items nil}} nil]]
        (is (= :unknown (listed r)))))
    (testing "no connection: :unknown"
      (with-redefs [ct/k8s (fn [& _] (throw (java.net.ConnectException. "refused")))]
        (is (= :unknown (bc/deleting-bvs))))))
  (testing "preflight: deleting -> bv_deleting at once, nothing made, no relay taken"
    (let [[step _ relay? made waited] (preflight-run (constantly []) nil (constantly ["boxp891-c1-src-27d8c37d"]))]
      (is (= ["bv_deleting" false 0 0] [step relay? made waited]))))
  (testing "preflight: not readable (Role not synced yet) -> wait; readable after 2 min -> goes on"
    (let [good (fn [_ now] [(about-line (- now 60000) "{\"total\":9,\"used\":1,\"free\":4500000000000}")])
          [step _ relay? made waited] (preflight-run good nil (fn [dt] (if (< dt 120000) :unknown [])))]
      (is (= ["done" true 0] [step relay? made]))
      (is (<= 120000 waited 130000))))
  (testing "preflight: never readable -> bv_unknown after 900 s, nothing made"
    (let [[step _ relay? made waited] (preflight-run (constantly []) nil (constantly :unknown))]
      (is (= ["bv_unknown" false 0] [step relay? made]))
      (is (<= 900000 waited 910000))))
  (testing "preflight: readable after 2 min but being deleted -> bv_deleting"
    (is (= "bv_deleting" (first (preflight-run (constantly []) nil (fn [dt] (if (< dt 120000) :unknown ["x"])))))))
  (testing "while running: a deletion begins during trial b -> b_bv_deleting, c never starts"
    (let [bvs (atom [])
          r (with-redefs [bc/deleting-bvs (fn [] @bvs)]
              (whole-run (fn [_ w] (when (= "boxp891-b1-b" w) (reset! bvs ["boxp891-c1-src-27d8c37d"])))))]
      (is (= ["b_bv_deleting" 2] ((juxt :step :starts) r)))
      (is (= ["a"] (sort (keys (:trials r)))))))
  (testing "while running: the list becomes unreadable -> stop, no waiting"
    (let [bvs (atom [])
          r (with-redefs [bc/deleting-bvs (fn [] @bvs)]
              (whole-run (fn [_ w] (when (= "a" w) (reset! bvs :unknown)))))]
      (is (= ["b_bv_unknown" 1] ((juxt :step :starts) r)))))
  (testing "while running: a deletion during the data write -> setup_bv_deleting, no transfer"
    (let [bvs (atom [])
          r (with-redefs [bc/deleting-bvs (fn [] @bvs)]
              (whole-run (fn [_ w] (when (= :write w) (reset! bvs ["x"])))))]
      (is (= ["setup_bv_deleting" 0] ((juxt :step :starts) r)))))
  (testing "RBAC: only get/list of backupvolumes.longhorn.io in longhorn-system, for the Job's own ServiceAccount block-compare (CD-01)"
    (let [docs (yaml/parse-string (slurp "argoproj/longhorn-gdrive-test/target/block-compare-rbac.yaml") :load-all true)
          role (some #(when (= "Role" (:kind %)) %) docs)
          rb (some #(when (= "RoleBinding" (:kind %)) %) docs)]
      (is (= 2 (count docs)))
      (is (= [{:apiGroups ["longhorn.io"] :resources ["backupvolumes"] :verbs ["get" "list"]}] (:rules role)))
      (is (= {:apiGroup "rbac.authorization.k8s.io" :kind "Role" :name (get-in role [:metadata :name])} (:roleRef rb)))
      (is (= [{:kind "ServiceAccount" :name "block-compare" :namespace "longhorn-gdrive-test"}] (:subjects rb)))
      (is (some #{"block-compare-rbac.yaml"} (:resources (yaml/parse-string (slurp "argoproj/longhorn-gdrive-test/target/kustomization.yaml")))))))
  (testing "the Job runs as block-compare, not as capacity-test (the capacity Job gets nothing new)"
    (let [job (yaml/parse-string (slurp "argoproj/longhorn-gdrive-test/block-compare-job.yaml"))
          docs (yaml/parse-string (slurp "argoproj/longhorn-gdrive-test/block-compare-sa.yaml") :load-all true)
          by (fn [k] (some #(when (= k (:kind %)) %) docs))
          cap (yaml/parse-string (slurp "argoproj/longhorn-gdrive-test/capacity-test-job.yaml") :load-all true)
          cap-rules (set (:rules (some #(when (= "Role" (:kind %)) %) cap)))]
      (is (= "block-compare" (get-in job [:spec :template :spec :serviceAccountName])))
      (is (= 3 (count docs)))
      (is (= "block-compare" (get-in (by "ServiceAccount") [:metadata :name])))
      (is (false? (:automountServiceAccountToken (by "ServiceAccount"))))
      ;; what the Job uses of the capacity Job's Role, nothing more (no deployments/scale);
      ;; delete only its own write Pod by name, so it cannot delete BOXP-891's Pods or the relay
      (is (= [{:apiGroups [""] :resources ["pods"] :verbs ["create" "get" "list"]}
              {:apiGroups [""] :resources ["pods"] :resourceNames ["boxp891-b1-write"] :verbs ["delete"]}
              {:apiGroups [""] :resources ["pods/log"] :verbs ["get"]}
              {:apiGroups [""] :resources ["persistentvolumeclaims"] :verbs ["get" "list"]}]
             (:rules (by "Role"))))
      (is (= "boxp891-b1-write" (second (re-find #"\(def pod-name \"([^\"]+)\"\)" (slurp "argoproj/longhorn-gdrive-test/scripts/block-compare.clj")))))
      (is (not-any? #(and (some #{"delete"} (:verbs %)) (nil? (:resourceNames %))) (:rules (by "Role"))))
      (is (every? (fn [r] (some #(and (= (:apiGroups r) (:apiGroups %)) (= (:resources r) (:resources %))
                                      (every? (set (:verbs %)) (:verbs r))) cap-rules))
                  (:rules (by "Role"))))
      (is (= [{:kind "ServiceAccount" :name "block-compare"}] (:subjects (by "RoleBinding"))))
      (is (= (get-in (by "Role") [:metadata :name]) (get-in (by "RoleBinding") [:roleRef :name])))
      (is (some #{"block-compare-sa.yaml"} (:resources (yaml/parse-string (slurp "argoproj/longhorn-gdrive-test/kustomization.yaml"))))))))

(deftest sync-only-after-a-backup-was-sent
  ;; §2 同期は backup を送った時だけ
  (let [syncs (fn [s] (count (filter #(str/ends-with? (second %) "backupTargetSync") (keys (:n @s)))))]
    (testing "no backup start request was ever sent (setup_bv_deleting): no sync to the relay, cleanup ok"
      (let [[s r] (fake-cluster (constantly false) nil nil nil nil nil true)]
        (is (:ok r))
        (is (= 0 (syncs s)))
        (is (= [false #{}] ((juxt :pod :vols) @s)))))
    (testing "a start request was sent: synced as before"
      (let [[s r] (fake-cluster (constantly false))]
        (is (:ok r)) (is (pos? (syncs s)))))
    (testing "the Job marks it: a setup that stops sends nothing and leaves it false"
      (reset! bc/backup-sent false)
      (let [bvs (atom [])
            r (with-redefs [bc/deleting-bvs (fn [] @bvs)]
                (whole-run (fn [_ w] (when (= :write w) (reset! bvs ["x"])))))]
        (is (= "setup_bv_deleting" (:step r)))
        (is (false? @bc/backup-sent))))
    (testing "the Job marks it: once a start request leaves, it is true"
      (reset! bc/backup-sent false)
      (whole-run (fn [& _]))
      (is (true? @bc/backup-sent)))))

(deftest effects-recorded-where-they-happen
  ;; §2 PV の記録を待ってから volume を消す / 送った記録は送った時に付ける / BackupVolume (c) 送る直前
  (testing "a PV never recorded: the volume is never deleted (time is no proof), cleanup not ok"
    (let [[s r] (fake-cluster (constantly false) nil nil nil nil {"boxp891-b1-c" nil})]
      (is (= {:ok false :step "cleanup_pv_unrecorded"} r))
      (is (nil? (get-in @s [:first [:delete "/v1/volumes/boxp891-b1-c"]])) "no delete ever sent to c")
      (is (= #{"boxp891-b1-c"} (:vols @s)))))
  (testing "setup!: a pvCreate answered 4xx made no PV: not waited for"
    (reset! bc/made #{}) (reset! bc/unanswered #{}) (reset! bc/pv-sent #{})
    (with-redefs [bc/start-phase! (fn [& _]) bc/guard! (fn [& _])
                  ct/create-volume! (fn [& _])
                  ct/wait-volume (fn [v & _] {:state "detached" :backupBlockSize (:block (first (filter #(= v (:vol %)) bc/trials)))
                                              :replicas [{:hostId "n1" :diskID "d1"}]})
                  bc/placement (constantly {:node "n1" :disk "d1"})
                  ct/lh (fn [_ p & _] {:status (if (and (str/includes? p "boxp891-b1-b") (str/includes? p "pvCreate")) 400 200) :body {}})
                  ct/k8s (fn [& _] {:status 200 :body {:status {:phase "Bound"}}})]
      (is (= "pv_create" (:step (bc/attempt #(bc/setup! (atom {})))))))
    (is (= #{"boxp891-b1-a"} @bc/pv-sent)))
  (testing "a start request refused by the work deadline before it left: not sent"
    (reset! bc/backup-sent false)
    (let [sent (atom 0)]
      (with-redefs [ct/now-ms (constantly 1000) ct/lh (fn [& _] (swap! sent inc) {:status 200}) bc/deleting-bvs (constantly [])]
        (is (= "work_deadline" (:step (bc/attempt #(bc/with-deadline 0 "work_deadline" (fn [] (bc/start-trial-backup! (first bc/trials) (fn []) (fn [] (bc/bv-clear! "a")))))))))
        (is (= 0 @sent)) (is (false? @bc/backup-sent)))))
  (testing "a start request that left without an answer: sent"
    (reset! bc/backup-sent false)
    (with-redefs [ct/now-ms (constantly 0) ct/lh (fn [& _] (throw (java.net.http.HttpTimeoutException. "timeout"))) bc/deleting-bvs (constantly [])]
      (bc/attempt #(bc/with-deadline 1000 "work_deadline" (fn [] (bc/start-trial-backup! (first bc/trials) (fn []) (fn [] (bc/bv-clear! "a"))))))
      (is (true? @bc/backup-sent))))
  (testing "BackupVolume deletion begins after the stop check, during 240 s of slower looks (start-phase and the check before the request saw none): no start request"
    (let [n (atom 0)]
      (is (= [0 nil "a_bv_deleting"]
             (start-run {:bvs (fn [{:keys [t]}] (case (swap! n inc) 1 [] 2 (do (swap! t + 240000) []) ["boxp891-c1-src-27d8c37d"])) :done-at 1000})))))
  (testing "the list cannot be read right before the request: no start request"
    (let [n (atom 0)]
      (is (= [0 nil "a_bv_unknown"]
             (start-run {:bvs (fn [_] (if (<= (swap! n inc) 2) [] :unknown)) :done-at 1000}))))))

(deftest effects-checked-and-timed-at-the-request
  ;; §2 送った記録は送った時に付ける (pvCreate) / (c) 計時は送る直前 / 中継の異常・他者の削除が続く間は同期しない
  (testing "a pvCreate refused by the work deadline before it left: not sent, not waited for"
    (reset! bc/pv-sent #{})
    (let [sent (atom 0)]
      (with-redefs [ct/now-ms (constantly 1000) ct/lh (fn [& _] (swap! sent inc) {:status 200 :body {}})]
        (is (= "work_deadline" (:step (bc/attempt #(bc/with-deadline 0 "work_deadline" (fn [] (bc/expose! "boxp891-b1-a"))))))))
      (is (= 0 @sent)) (is (= #{} @bc/pv-sent))))
  (testing "a pvCreate that left without an answer: sent (waited for)"
    (reset! bc/pv-sent #{})
    (with-redefs [ct/now-ms (constantly 0) ct/lh (fn [& _] (throw (java.net.http.HttpTimeoutException. "timeout")))]
      (bc/attempt #(bc/with-deadline 1000 "work_deadline" (fn [] (bc/expose! "boxp891-b1-a")))))
    (is (= #{"boxp891-b1-a"} @bc/pv-sent)))
  (testing "the last BackupVolume look before the first request takes 240 s: the trial starts after it"
    (let [n (atom 0)]
      (is (= [1 760 "done"]
             (start-run {:bvs (fn [{:keys [t]}] (when (= 3 (swap! n inc)) (swap! t + 240000)) []) :done-at 1000})))))
  (testing "the last look before a repeated request passes the 60 min: no second request"
    (let [n (atom 0)]
      (is (= [1 nil "a_timeout"]
             (start-run {:start (fn [_ _] 500)
                         :bvs (fn [{:keys [t]}] (when (= 5 (swap! n inc)) (swap! t + 3601000)) [])
                         :done-at 100})))))
  (testing "sync-clear?: only a ready relay without recent 403/429 and no BackupVolume deletion"
    (let [now 1000000 at (fn [ms s] (str (java.time.Instant/ofEpochMilli ms) " " s))
          ok {:id ["r" "1"] :lines [(at 600000 "Error 403: rate") (at 900000 "serving")]}]
      (is (true? (bc/sync-clear? ok [] #{} now)) "403 older than 300 s")
      (is (false? (bc/sync-clear? (update ok :lines conj (at 750000 "Error 429: x")) [] #{} now)) "429 within 300 s")
      (is (false? (bc/sync-clear? (update ok :lines conj "no time Error 403: x") [] #{} now)) "time not known")
      (is (false? (bc/sync-clear? nil [] #{} now)) "no ready relay / log not read")
      (is (false? (bc/sync-clear? ok ["x"] #{} now)) "BackupVolume being deleted")
      (is (false? (bc/sync-clear? ok :unknown #{} now)) "deletion not known")
      (is (false? (bc/sync-clear? ok nil #{} now)) "the look failed")))
  (let [syncs (fn [s] (get-in @s [:n [:post "/v1/backuptargets/gdrive-test-891?action=backupTargetSync"]] 0))]
    (testing "the relay keeps answering 403 during the cleanup: no sync, not ok"
      (let [[s r] (fake-cluster (constantly false) nil nil nil nil nil nil (constantly false))]
        (is (= 0 (syncs s)))
        (is (= {:ok false :step "cleanup_sync"} r))
        (is (= [false #{}] ((juxt :pod :vols) @s)))))
    (testing "the anomaly ends after 5 min: syncs from then on, ok"
      (let [[s r] (fake-cluster (constantly false) nil nil nil nil nil nil #(>= % 300000))]
        (is (pos? (syncs s)))
        (is (:ok r))
        (is (<= 300000 (get-in @s [:first [:post "/v1/backuptargets/gdrive-test-891?action=backupTargetSync"]])))))))

(deftest every-relay-request-passes-the-same-look
  ;; §2 (c) 中継ログも読み直す / 中継に触れる片付けの要求はすべて同じ見直しを通す
  (let [rl (fn [n] (vec (cons "0 start" (for [i (range n)] (str "1 Error 429: rate " i)))))]
    (testing "403/429 reach 20 during the slower looks after the trial's first check: no start request"
      (let [n (atom 0)]
        (is (= [0 nil "a_rate_limit"]
               (start-run {:relay-log (fn [_] {:id ["r" "1"] :lines (rl (if (<= (swap! n inc) 2) 0 20))}) :done-at 100})))))
    (testing "the relay restarts right before the request: no start request"
      (let [n (atom 0)]
        (is (= [0 nil "a_relay_changed"]
               (start-run {:relay-log (fn [_] {:id ["r" (if (<= (swap! n inc) 2) "1" "2")] :lines ["0 start"]}) :done-at 100})))))
    (testing "19 lines right before the request: sent"
      (let [n (atom 0)]
        (is (= [1 100 "done"]
               (start-run {:relay-log (fn [_] {:id ["r" "1"] :lines (rl (if (<= (swap! n inc) 2) 0 19))}) :done-at 100}))))))
  (let [sent (fn [s pred] (count (filter #(pred (first %) (second %)) (keys (:n @s)))))
        bv-del (fn [m p] (and (= :delete m) (str/includes? p "/v1/backupvolumes/")))
        bk-del (fn [m p] (str/ends-with? p "backupDelete"))]
    (testing "the relay keeps answering 403 in the cleanup: no BackupVolume delete, no backupDelete; Pod and volumes go"
      (let [[s r] (fake-cluster (constantly false) [1 :bks ["boxp891-b1-a" "backup-1"]] nil nil nil nil nil (constantly false))]
        (is (= 0 (sent s bv-del))) (is (= 0 (sent s bk-del)))
        (is (= {:ok false :step "cleanup_sync"} r))
        (is (= [false #{}] ((juxt :pod :vols) @s)))))
    (testing "the anomaly ends after 5 min: deletes are sent from then on, ok"
      (let [[s r] (fake-cluster (constantly false) nil nil nil nil nil nil #(>= % 300000))]
        (is (:ok r))
        (is (every? #(<= 300000 (get-in @s [:first %])) (filter #(apply bv-del %) (keys (:n @s)))))
        (is (pos? (sent s bv-del)))))))


(deftest relay-looked-at-between-slow-requests
  ;; §2 停止条件: the relay log is read again before every slower look of guard! and
  ;; between the backup lists of each volume, so a stop waits at most one request.
  (let [t (atom 0) lists (atom 0)
        lines ["2026-12-03T00:00:00Z start"]
        err (vec (for [i (range 20)] (str "2026-12-03T00:01:00Z low level retry " i " (error googleapi: Error 429: x)")))
        st (atom {:phase "b" :healthy #{"pvc-1"} :foreign #{}
                  :relay (bc/relay-start {:id ["r" "1"] :lines lines})})]
    (with-redefs [ct/now-ms (fn [] @t)
                  bc/target (constantly "gdrive-test-891")
                  bc/relay-log (fn [] {:id ["r" "1"] :lines (if (pos? @lists) (into lines err) lines)})
                  bc/deleting-bvs (constantly [])
                  bc/all-volumes (constantly [{:name "pvc-1" :robustness "healthy"} {:name "pvc-2" :robustness "healthy"} {:name "pvc-3" :robustness "healthy"}])
                  bc/all-backup-volumes (constantly [])
                  bc/available? (constantly true)
                  bc/other-test-pods (constantly [])
                  bc/volume-backups (fn [v] (swap! lists inc) (swap! t + 119000) [])]
      (let [r (bc/attempt #(bc/guard! st))]
        (testing "429 reach 20 during the first of three 119 s backup lists: stopped after it"
          (is (= "b_rate_limit" (:step r)))
          (is (= 1 @lists))
          (is (<= (/ @t 1000) 119)))))))

(deftest cleanup-waits-for-others-backups
  ;; §2 中継に触れる片付けの要求はすべて同じ見直しを通す: also no backup of another
  ;; on the relay is running (the same look as b_busy); not known = not quiet.
  (let [ok {:id ["r" "1"] :lines ["2026-12-03T00:00:00Z start"]}
        quiet (fn [foreign] (with-redefs [bc/relay-log (constantly ok) bc/deleting-bvs (constantly [])
                                          bc/foreign-now (fn [& _] (if (= :fail foreign) (throw (ex-info "x" {})) foreign))
                                          bc/all-volumes (constantly [{:name "pvc-1"}])
                                          ct/now-ms (constantly 0)]
                              (bc/relay-quiet?)))]
    (is (false? (quiet #{["pvc-9" "backup-9" "InProgress"]})) "another's backup InProgress: no sync")
    (is (false? (quiet #{["pvc-9" "backup-9" ""]})) "state not known")
    (is (false? (quiet :fail)) "the look failed")
    (is (true? (quiet #{["pvc-9" "backup-9" "Completed"]})) "only Completed: quiet")
    (is (true? (quiet #{})) "none")))

(deftest every-request-of-a-look-is-followed-by-the-relay-log
  ;; §2 見直しの中のどの要求の後でも読み直す: the volume list and BackupVolume list of
  ;; the look at other backups are requests too.
  (let [t (atom 0) on (atom nil) called (atom [])
        lines ["2026-12-03T00:00:00Z start"]
        err (vec (for [i (range 20)] (str "2026-12-03T00:01:00Z low level retry " i " (error googleapi: Error 429: x)")))
        vol-calls (atom 0)
        st (atom {:phase "b" :healthy #{"pvc-1"} :foreign #{}
                  :relay (bc/relay-start {:id ["r" "1"] :lines lines})})]
    (with-redefs [ct/now-ms (fn [] @t)
                  bc/target (constantly "gdrive-test-891")
                  bc/relay-log (fn [] {:id ["r" "1"] :lines (if @on (into lines err) lines)})
                  bc/deleting-bvs (constantly [])
                  bc/all-volumes (fn [] (swap! called conj :volumes)
                                   ;; the second volume list is the first request of the look at other backups
                                   (when (= 2 (swap! vol-calls inc)) (reset! on @t) (swap! t + 119000))
                                   [{:name "pvc-1" :robustness "healthy"}])
                  bc/all-backup-volumes (fn [] (swap! called conj :bvs) (swap! t + 119000) [])
                  bc/available? (constantly true)
                  bc/other-test-pods (constantly [])
                  bc/volume-backups (fn [_] (swap! called conj :backups) (swap! t + 119000) [])]
      (let [r (bc/attempt #(bc/guard! st))]
        (testing "429 reach 20 during the first volume list of the look at other backups: stopped right after it"
          (is (= "b_rate_limit" (:step r)))
          (is (not-any? #{:bvs :backups} @called))
          (is (<= (/ (- @t @on) 1000) 119)))))))

(deftest cleanup-look-has-the-shape-of-the-stop-look
  ;; §2 片付けの見直しも停止確認と同じ形にする
  (let [lines ["2026-12-03T00:00:00Z start"]
        e429 "2026-12-03T00:00:30Z low level retry (error googleapi: Error 429: x)"
        quiet (fn [{:keys [rl-during bv-during restore]}]
                (let [lists (atom 0) backups (atom 0)]
                  (with-redefs [ct/now-ms (constantly 60000)
                                bc/target (constantly "gdrive-test-891")
                                bc/relay-log (fn [] {:id ["r" "1"] :lines (if (and rl-during (pos? @lists)) (conj lines e429) lines)})
                                bc/deleting-bvs (fn [] (if (and bv-during (pos? @lists)) ["boxp891-c1-src-x"] []))
                                bc/all-volumes (constantly [{:name "pvc-1"} {:name "pvc-2" :restoreRequired (boolean restore)} {:name "pvc-3"}])
                                bc/all-backup-volumes (constantly [])
                                bc/volume-backups (fn [v] (swap! lists inc) (swap! backups inc) [{:name (str "b-" v) :state "Completed" :backupTargetName "gdrive-test-891"}])]
                    [(bc/relay-quiet?) @backups])))]
    (testing "a 429 during the backup lists: not sent, the rest of the lists not asked"
      (let [[q n] (quiet {:rl-during true})]
        (is (false? q)) (is (= 1 n))))
    (testing "another's BackupVolume deletion begins during the backup lists: not sent"
      (is (false? (first (quiet {:bv-during true})))))
    (testing "a restore is running, every backup Completed: not sent (the same as busy)"
      (is (false? (first (quiet {:restore true})))))
    (testing "nothing: sent"
      (is (= [true 3] (quiet {}))))))

(deftest stop-known-in-the-middle-of-a-look
  ;; §2 見直しの途中でも分かった時点で止める (ii): each backup list is judged as it is read.
  (let [t (atom 0)
        run (fn [first-list vols]
              (reset! t 0)
              (let [lists (atom 0)
                    st (atom {:phase "b" :healthy #{"pvc-1"} :foreign #{["pvc-1" "b0" "Completed"]}
                              :relay (bc/relay-start {:id ["r" "1"] :lines ["2026-12-03T00:00:00Z start"]})})]
                (with-redefs [ct/now-ms (fn [] @t)
                              bc/target (constantly "gdrive-test-891")
                              bc/relay-log (fn [] {:id ["r" "1"] :lines ["2026-12-03T00:00:00Z start"]})
                              bc/deleting-bvs (constantly [])
                              bc/all-volumes (constantly vols)
                              bc/all-backup-volumes (constantly [])
                              bc/available? (constantly true)
                              bc/other-test-pods (constantly [])
                              bc/volume-backups (fn [v] (swap! t + 119000)
                                                  (if (= 1 (swap! lists inc)) first-list
                                                      (when (= "pvc-1" v) [{:volumeName "pvc-1" :name "b0" :state "Completed" :backupTargetName "gdrive-test-891"}])))]
                  (let [r (bc/attempt #(bc/guard! st))]
                    {:step (:step r) :lists @lists :secs (/ @t 1000)}))))
        vols (fn [& r] (vec (for [[i rr] (map vector [1 2 3] (concat r (repeat false)))] {:name (str "pvc-" i) :robustness "healthy" :restoreRequired rr})))]
    (testing "the first of three lists shows another's backup InProgress: busy right after it"
      (is (= {:step "b_busy" :lists 1 :secs 119}
             (run [{:volumeName "pvc-1" :name "b0" :state "Completed" :backupTargetName "gdrive-test-891"}
                   {:volumeName "pvc-1" :name "x" :state "InProgress" :backupTargetName "gdrive-test-891"}] (vols)))))
    (testing "a backup that was not there before appears (Completed): busy right after it"
      (is (= {:step "b_busy" :lists 1 :secs 119}
             (run [{:volumeName "pvc-1" :name "b0" :state "Completed" :backupTargetName "gdrive-test-891"}
                   {:volumeName "pvc-1" :name "new" :state "Completed" :backupTargetName "gdrive-test-891"}] (vols)))))
    (testing "a restore in the volume list: busy before any backup list"
      (is (= {:step "b_busy" :lists 0 :secs 0}
             (run [] (vols false true)))))
    (testing "a backup that went away is only known at the end: all three lists"
      (is (= {:step "b_busy" :lists 3 :secs 357} (run [] (vols)))))
    (testing "nothing wrong: all three lists, done"
      (is (= {:step "done" :lists 3 :secs 357}
             (run [{:volumeName "pvc-1" :name "b0" :state "Completed" :backupTargetName "gdrive-test-891"}] (vols)))))))

(deftest relay-log-judged-before-the-relay-is-asked-again
  ;; §2 見直しの途中でも分かった時点で止める (i): the log is judged before the Pod list
  ;; and Pod detail that make sure the relay is still the same one.
  (let [t (atom 0) asks (atom 0)
        start "2026-12-03T00:00:00Z start"
        err (vec (for [i (range 20)] (str "2026-12-03T00:01:00Z low level retry " i " (error googleapi: Error 429: x)")))
        look (fn [f]
               (reset! t 0) (reset! asks 0)
               (with-redefs [ct/now-ms (fn [] @t)
                             ;; every identification after the first is two slow requests
                             bc/relay-now (fn [] (when (> (swap! asks inc) 1) (swap! t + 238000)) ["r" "1"])
                             ct/k8s (fn [& _] {:status 200 :raw (str/join "\n" (concat [start] err ["partial"]))})
                             bc/deleting-bvs (constantly [])
                             bc/target (constantly "gdrive-test-891")]
                 (let [r (f)] {:r r :asks @asks :secs (/ @t 1000)})))]
    (testing "guard!: 20 x 429 in the log just read: rate_limit with no second identification"
      (let [st (atom {:phase "b" :healthy #{} :foreign #{} :relay (bc/relay-start {:id ["r" "1"] :lines [start]})})
            {:keys [r asks secs]} (look #(bc/attempt (fn [] (bc/guard! st))))]
        ;; the relay is known: its log first, no identification at all (§2 (iii))
        (is (= ["b_rate_limit" 0 0] [(:step r) asks secs]))))
    (testing "the look right before a start request: the same"
      (let [st (atom {:relay (bc/relay-start {:id ["r" "1"] :lines [start]})})
            {:keys [r asks secs]} (look #(bc/attempt (fn [] (bc/relay-clear! st "a"))))]
        (is (= ["a_rate_limit" 0 0] [(:step r) asks secs]))))
    (testing "the cleanup look, the relay of the work known: not quiet, no identification"
      (let [{:keys [r asks secs]} (look #(bc/relay-quiet?))]
        (is (= [false 0 0] [r asks secs]))))
    (testing "the cleanup look, no relay known yet: not quiet, no second identification"
      (reset-seen!)
      (let [{:keys [r asks secs]} (look #(bc/relay-quiet?))]
        (is (= [false 1 0] [r asks secs]))))))

(deftest relay-log-read-first-with-the-known-relay
  ;; §2 見直しの途中でも分かった時点で止める (iii): with the relay already known, its
  ;; log is the first request of a re-read (no Pod list / Pod detail before it), and
  ;; the look right before a start request ends with the log alone.
  (let [t (atom 0) on (atom nil) asks (atom 0)
        start "2026-12-03T00:00:00Z start"
        err (vec (for [i (range 20)] (str "2026-12-03T00:01:00Z low level retry " i " (error googleapi: Error 429: x)")))
        log (fn [] {:status 200 :raw (str/join "\n" (concat [start] (when @on err) ["partial"]))})]
    (testing "guard!: 429 reach 20 during a 119 s backup list, the identification is 238 s: stopped 119 s after"
      (reset! t 0) (reset! on nil) (reset! asks 0)
      (let [lists (atom 0)
            st (atom {:phase "b" :healthy #{"pvc-1"} :foreign #{}
                      :relay (bc/relay-start {:id ["r" "1"] :lines [start]})})]
        (with-redefs [ct/now-ms (fn [] @t)
                      bc/relay-now (fn [] (swap! asks inc) (swap! t + 238000) ["r" "1"])
                      ct/k8s (fn [& _] (log))
                      bc/target (constantly "gdrive-test-891")
                      bc/deleting-bvs (constantly [])
                      bc/all-volumes (constantly [{:name "pvc-1" :robustness "healthy"} {:name "pvc-2" :robustness "healthy"}])
                      bc/all-backup-volumes (constantly [])
                      bc/available? (constantly true)
                      bc/other-test-pods (constantly [])
                      bc/volume-backups (fn [_] (when (= 1 (swap! lists inc)) (reset! on @t)) (swap! t + 119000) [])]
          (let [r (bc/attempt #(bc/guard! st))]
            (is (= "b_rate_limit" (:step r)))
            (is (= 1 @lists))
            (is (= 119 (/ (- @t @on) 1000)))))))
    (testing "relay-clear!: 429 reach 20 during the BackupVolume list after the identification: no start"
      (reset! t 0) (reset! on nil) (reset! asks 0)
      (let [st (atom {:relay (bc/relay-start {:id ["r" "1"] :lines [start]})})]
        (with-redefs [ct/now-ms (fn [] @t)
                      bc/relay-now (fn [] (swap! asks inc) ["r" "1"])
                      ct/k8s (fn [& _] (log))
                      bc/deleting-bvs (fn [] (reset! on true) [])]
          (is (= "a_rate_limit" (:step (bc/attempt #(bc/relay-clear! st "a"))))))))
    (testing "relay-clear!: the relay is known: no identification at all (§2 中継が分かった後はログだけ)"
      (reset! t 0) (reset! on nil) (reset! asks 0)
      (let [st (atom {:relay (bc/relay-start {:id ["r" "1"] :lines [start]})})]
        (with-redefs [ct/now-ms (fn [] @t)
                      bc/relay-now (fn [] (swap! asks inc) ["r" "1"])
                      ct/k8s (fn [& _] (log))
                      bc/deleting-bvs (constantly [])]
          (is (= "done" (:step (bc/attempt #(bc/relay-clear! st "a")))))
          (is (= 0 @asks)))))
    (testing "relay-clear!: the known relay Pod is gone (404) at the last log: relay_changed"
      (let [n (atom 0)
            st (atom {:relay (bc/relay-start {:id ["r" "1"] :lines [start]})})]
        (with-redefs [bc/relay-now (constantly ["r" "1"])
                      ct/k8s (fn [& _] (if (<= (swap! n inc) 1) {:status 200 :raw (str start "\n")} {:status 404}))
                      bc/deleting-bvs (constantly [])]
          (is (= "a_relay_changed" (:step (bc/attempt #(bc/relay-clear! st "a"))))))))
    (testing "relay-clear!: nothing: no stop, the cursor moves on"
      (let [st (atom {:relay (bc/relay-start {:id ["r" "1"] :lines [start]})})]
        (with-redefs [bc/relay-now (constantly ["r" "1"])
                      ct/k8s (fn [& _] {:status 200 :raw (str start "\n2026-12-03T00:02:00Z ok\n")})
                      bc/deleting-bvs (constantly [])]
          (is (= "done" (:step (bc/attempt #(bc/relay-clear! st "a")))))
          (is (= "2026-12-03T00:02:00Z ok" (get-in @st [:relay :cursor]))))))))

(clojure.test/use-fixtures :each
  (fn [f] (when-let [v (resolve 'block-compare/relay-seen)] (reset! @v {})) (f)))

(deftest relay-log-only-once-known
  ;; §2 中継が分かった後はログだけで読み直す: no Pod list / Pod detail after a log
  ;; read, so 20 lines that arrive right after a read wait for one request only.
  (let [t (atom 0) reads (atom 0) asks (atom 0) on (atom nil)
        start "2026-12-03T00:00:00Z start"
        err (vec (for [i (range 20)] (str "2026-12-03T00:01:00Z low level retry " i " (error googleapi: Error 429: x)")))
        k8s (fn [& _] (let [r {:status 200 :raw (str/join "\n" (concat [start] (when @on err) ["partial"]))}]
                        ;; 20 lines reach the log right after the first read
                        (when (= 1 (swap! reads inc)) (reset! on @t))
                        r))
        run (fn [f]
              (reset! t 0) (reset! reads 0) (reset! asks 0) (reset! on nil)
              (with-redefs [ct/now-ms (fn [] @t)
                            bc/relay-now (fn [] (swap! asks inc) (swap! t + 119000) ["r" "1"])
                            ct/k8s k8s
                            bc/target (constantly "gdrive-test-891")
                            bc/deleting-bvs (fn [] (swap! t + 119000) [])
                            bc/all-volumes (constantly [{:name "pvc-1" :robustness "healthy"}])
                            bc/all-backup-volumes (constantly [])
                            bc/available? (constantly true)
                            bc/other-test-pods (constantly [])
                            bc/volume-backups (constantly [])]
                (let [r (f)] [(:step r) @asks (/ (- @t @on) 1000)])))]
    (testing "guard!: right after the first log read: stopped after the BackupVolume list (119 s), no identification"
      (let [st (atom {:phase "b" :healthy #{"pvc-1"} :foreign #{} :relay (bc/relay-start {:id ["r" "1"] :lines [start]})})]
        (is (= ["b_rate_limit" 0 119] (run #(bc/attempt (fn [] (bc/guard! st))))))))
    (testing "relay-clear!: the same, no start request"
      (let [st (atom {:relay (bc/relay-start {:id ["r" "1"] :lines [start]})})]
        (is (= ["a_rate_limit" 0 119] (run #(bc/attempt (fn [] (bc/relay-clear! st "a"))))))))))

(deftest rate-limit-remembered-over-a-relay-restart
  ;; §2 中継が再起動しても 403/429 の履歴を引き継ぐ
  (let [ms (fn [s] (.toEpochMilli (java.time.Instant/parse s)))
        t0 (ms "2026-12-03T10:00:00Z")
        old-log (str/join "\n" (concat ["2026-12-03T09:59:00Z start"]
                                       (for [i (range 20)] (str "2026-12-03T10:00:00Z low level retry " i " (error googleapi: Error 429: x)"))
                                       [""]))
        quiet (fn [now log ids]
                (with-redefs [ct/now-ms (constantly now)
                              ct/k8s (fn [& _] log)
                              bc/relay-now (fn [] ids)
                              bc/target (constantly "gdrive-test-891")
                              bc/foreign-now (fn [& _] #{})
                              bc/all-volumes (constantly [{:name "pvc-1"}])
                              bc/deleting-bvs (constantly [])]
                  (bc/relay-quiet?)))
        seen! (fn [] (with-redefs [ct/now-ms (constantly t0) ct/k8s (fn [& _] {:status 200 :raw old-log})]
                       (bc/read-log ["r" "1"])))]
    (testing "a 429 stop, then the relay restarts in the same Pod (its new log is empty of 429)"
      (seen!)
      (let [new-log {:status 200 :raw "2026-12-03T10:00:40Z start\n"}]
        (is (false? (quiet (+ t0 60000) new-log ["r" "2"])) "1 min after: not sent")
        (is (false? (quiet (+ t0 300000) new-log ["r" "2"])) "5 min after the 429, but < 5 min after the restart was seen")
        (is (true? (quiet (+ t0 400000) new-log ["r" "2"])) "5 min after the restart was seen: sent")))
    (testing "the relay Pod is replaced (old one 404)"
      (reset-seen!)
      (seen!)
      (is (false? (quiet (+ t0 60000) {:status 404} ["r2" "9"])) "gone: not sent")
      (is (false? (quiet (+ t0 200000) {:status 200 :raw "2026-12-03T10:03:00Z start\n"} ["r2" "9"])) "a new relay, < 5 min after: not sent")
      (is (true? (quiet (+ t0 400000) {:status 200 :raw "2026-12-03T10:03:00Z start\n"} ["r2" "9"])) "later: sent"))
    (testing "no restart, no 429: sent"
      (reset-seen!)
      (let [log {:status 200 :raw "2026-12-03T09:59:00Z start\n"}]
        (is (true? (quiet t0 log ["r" "1"])))
        (is (true? (quiet (+ t0 1000) log ["r" "1"])))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
