#!/usr/bin/env bb
;; BOXP-926 (Obsidian Projects/longhorn-gdrive-test/block-size-compare-BOXP-926.md §2):
;; pure parts of the block size comparison Job. Expected values come from the
;; spec examples. Real Longhorn / Drive behaviour is only observable from the Job.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str])
(load-file "argoproj/longhorn-gdrive-test/scripts/block-compare.clj")
(alias 'bc 'block-compare)

(def gib 1073741824)

(deftest speed
  (testing "§2: 1GiB in 1600 s -> 0.64; in 400 s -> 2.56"
    (is (= 0.64 (bc/mib-per-sec gib 1600)))
    (is (= 2.56 (bc/mib-per-sec (str gib) 400)))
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
    (is (= "busy" (bc/stop-reason (assoc ok :others [{}])))))
  (testing "only production volumes that were healthy at start count"
    (let [h (bc/healthy-production [{:name "pvc-1" :robustness "healthy"} {:name "pvc-2" :robustness "degraded"} {:name "boxp891-c1-src" :robustness "healthy"}])]
      (is (= #{"pvc-1"} h))
      (is (= ["pvc-1"] (map :name (bc/impacted h [{:name "pvc-1" :robustness "degraded"} {:name "pvc-2" :robustness "degraded"}]))))))
  (is (= ["x"] (map #(get-in % [:metadata :name])
                    (bc/active-test-pods [{:metadata {:name "capacity-1-z"} :status {:phase "Failed"}}
                                          {:metadata {:name "self"} :status {:phase "Running"}}
                                          {:metadata {:name "x"} :status {:phase "Running"}}] "self"))))
  (is (true? (bc/backup-busy? {:state "InProgress"})))
  (is (false? (bc/backup-busy? {:state "Completed"})))
  (is (= 1 (bc/server-error-count "pacer: googleapi: Error 503: x\npacer: Error 403: y\n"))))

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
    (testing "result is ok only with a finished cleanup"
      (is (= "ok" (:result (bc/summary {} {:step "done" :cleanup {:ok true}}))))
      (is (= "failed" (:result (bc/summary {} {:step "done" :cleanup {:ok false}}))))
      (is (= "failed" (:result (bc/summary {} {:step "a_timeout" :cleanup {:ok true}})))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
