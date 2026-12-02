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
  (is (true? (:ok (rt/t5-verdict {:unavailable 0 :listed? true :stored (str size)}))))
  (is (= 15810 (:est_blocks (rt/t5-verdict {:unavailable 0 :listed? true :stored size}))))
  (is (false? (:ok (rt/t5-verdict {:unavailable 1 :listed? true :stored size}))))
  (is (false? (:ok (rt/t5-verdict {:unavailable 0 :listed? false :stored size}))))
  (is (false? (:ok (rt/t5-verdict {:unavailable 0 :listed? true :stored nil}))))
  (is (false? (:ok (rt/t5-verdict {:unavailable 0 :listed? true :stored (* 14999 2097152)})))))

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
  (testing "a failed T5 does not lose T3; result is ok only when both are"
    (let [r (rt/run-stages (constantly nil) [[:t5 #(ct/fail! "t5_sync" {:http 500})] [:t3 (constantly {:ok true})]])]
      (is (= "failed" (:result r)))
      (is (= {:ok false :step "t5_sync" :http 500} (get-in r [:stages :t5])))
      (is (true? (get-in r [:stages :t3 :ok]))))
    (is (= "ok" (:result (rt/run-stages (constantly nil) [[:t5 (constantly {:ok true})] [:t3 (constantly {:ok true})]]))))
    (is (= "failed" (:result (rt/run-stages (constantly nil) [[:t5 (constantly {:ok true})] [:t3 #(throw (Exception. "x"))]]))))))

(deftest rate-limit-lines
  (is (= 2 (rt/http-rate-limit-count "Error 403: x\nHTTP response code 429\npacer: Rate limited, increasing sleep\nError 500")))
  (is (= 0 (rt/http-rate-limit-count nil))))

(deftest names
  (let [n (ct/run-names "c1")]
    (is (= "boxp891-c1-restore" (:restore n)))
    (is (= "boxp891-c1-write-1" (:write-1 n)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
