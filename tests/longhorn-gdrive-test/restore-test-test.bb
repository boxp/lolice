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
    (let [a (rt/t3-verdict {:expected h30 :actual h30 :size (str size) :secs 15810.0})
          b (rt/t3-verdict {:expected h30 :actual h30 :size (str size) :secs 16000.0})]
      (is (true? (:ok a)))
      (is (= 1.0 (:blocks_per_sec a)))
      (is (false? (:ok b)))
      (is (= 0.99 (:blocks_per_sec b)))
      (is (true? (:hash_match b)))))
  (testing "the verdict is not rounded up (15840 s is 0.998)"
    (is (false? (:ok (rt/t3-verdict {:expected h30 :actual h30 :size size :secs 15840.0})))))
  (testing "one wrong or missing file, or unknown speed -> not ok"
    (is (false? (:hash_match (rt/t3-verdict {:expected h30 :actual (assoc h30 0 "x") :size size :secs 100.0}))))
    (is (false? (:hash_match (rt/t3-verdict {:expected (hashes 29) :actual (hashes 29) :size size :secs 100.0}))))
    (is (false? (:ok (rt/t3-verdict {:expected h30 :actual h30 :size nil :secs 100.0}))))))

(deftest t5
  (is (true? (:cluster_ok (rt/t5-verdict {:unavailable 0 :listed? true :stored (str size)}))))
  (is (= 15810 (:est_blocks (rt/t5-verdict {:unavailable 0 :listed? true :stored size}))))
  (is (false? (:cluster_ok (rt/t5-verdict {:unavailable 1 :listed? true :stored size}))))
  (is (false? (:cluster_ok (rt/t5-verdict {:unavailable 0 :listed? false :stored size}))))
  (is (false? (:cluster_ok (rt/t5-verdict {:unavailable 0 :listed? true :stored nil}))))
  (is (false? (:cluster_ok (rt/t5-verdict {:unavailable 0 :listed? true :stored (* 14999 2097152)})))))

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

(deftest own-pod
  (let [deleted (atom [])
        run (fn [resp f] (try (rt/with-own-pod {:step "t3_verify" :create! (constantly resp) :delete! #(swap! deleted conj %)} f)
                              (catch clojure.lang.ExceptionInfo e (ex-data e))))]
    (testing "409 (a finished Pod of the same name) or no uid: nothing is deleted"
      (is (= {:step "t3_verify" :http 409} (run {:status 409 :body {}} (constantly :h))))
      (run {:status 201 :body {}} (constantly :h))
      (is (empty? @deleted)))
    (testing "our own Pod is deleted by its uid, also after a failure"
      (is (= :h (run {:status 201 :body {:metadata {:uid "u1"}}} (constantly :h))))
      (run {:status 201 :body {:metadata {:uid "u2"}}} (fn [_] (ct/fail! "t3_verify")))
      (is (= ["u1" "u2"] @deleted))))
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
        o (fn [at node] {:status {:available true :lastSyncedAt at :ownerID node}})
        base {:target (o "2026-12-03T10:20:00Z" "n1") :bv (o "2026-12-03T10:20:03Z" "n2")
              :backup {:status {:state "Completed"}} :errors [] :nodes #{"n1" "n2" "n3"}}
        out (fn [m] (let [r (rr/report res (merge base m))] [(:result r) (get-in r [:stages :t5 :sync])]))]
    (is (= ["ok" "confirmed"] (out {})))
    (testing "listing not finished after the request (available stays true): not known"
      (is (= ["t5_unconfirmed" "unconfirmed"] (out {:target (o "2026-12-03T10:00:30Z" "n1")})))
      (is (= ["t5_unconfirmed" "unconfirmed"] (out {:bv (o "2026-12-03T10:00:30Z" "n2")})))
      (is (= ["t5_unconfirmed" "unconfirmed"] (out {:bv nil})))
      (is (= ["t5_unconfirmed" "unconfirmed"] (out {:target (assoc-in (o "2026-12-03T10:20:00Z" "n1") [:status :available] false)}))))
    (testing "a sync error is a failure even when a later sync succeeded"
      (is (= ["failed" "error"] (out {:errors ["Failed to list backups from backup target"]}))))
    (testing "Loki unreadable or without lines of an owner node: not known"
      (is (= ["t5_unconfirmed" "unconfirmed"] (out {:errors nil})))
      (is (= ["t5_unconfirmed" "unconfirmed"] (out {:nodes #{"n1"}}))))
    (testing "b1 no longer Completed is a failure; unreadable is not known"
      (is (= ["failed" "error"] (out {:backup {:status {:state "Error"}}})))
      (is (= ["failed" "error"] (out {:backup :missing})))
      (is (= ["t5_unconfirmed" "unconfirmed"] (out {:backup nil}))))
    (is (= "failed" (:result (rr/report (assoc res :result "failed") base))))
    (is (= "unconfirmed" (get-in (rr/report {:result "failed" :stages {}} base) [:stages :t5 :sync])))
    (is (= ["2026-12-03T09:59:00.500Z" "2026-12-03T10:20:03Z"] (rr/window res base)))
    (is (nil? (rr/window res (assoc base :bv nil))))))

(deftest names
  (let [n (ct/run-names "c1")]
    (is (= "boxp891-c1-restore" (:restore n)))
    (is (= "boxp891-c1-write-1" (:write-1 n)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
