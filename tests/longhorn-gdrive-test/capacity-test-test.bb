#!/usr/bin/env bb
;; BOXP-891 §9 (Obsidian Projects/longhorn-gdrive-test/capacity-test-BOXP-891.md):
;; pure parts of the capacity test Job and the relay log filter.
;; Expected values come from the spec examples, not from the implementation.
;; Real Longhorn / Drive behaviour is only observable from the Job result.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str]
         '[babashka.process :as p])
(load-file "argoproj/longhorn-gdrive-test/scripts/capacity-test.clj")
(alias 'ct 'capacity-test)

(def gib 1073741824)
(defn step-of [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:step (ex-data e)))))

(deftest name-guard
  (testing "boxp891-* only (§9.1-4)"
    (is (= "boxp891-c1-src" (ct/guard-name! "boxp891-c1-src")))
    (doseq [bad ["pvc-1234" "boxp869-r3-src" "boxp891" "boxp891-" "boxp891-x/../y" "BOXP891-src" nil ""]]
      (is (= "name_guard" (step-of #(ct/guard-name! bad))) (pr-str bad))))
  (testing "run names are all boxp891-<run>-..."
    (let [n (ct/run-names "c1")]
      (is (every? #(str/starts-with? % "boxp891-c1-") (vals n)))
      (is (= "boxp891-c1-src" (:src n))))
    (is (= "name_guard" (step-of #(ct/run-names "C1!"))))))

(deftest blocks-per-sec
  (testing "§9.2 examples: 30GiB in 3600 s -> 4.27; in 18000 s -> 0.85"
    (is (= 4.27 (ct/blocks-per-sec (* 30 gib) 3600)))
    (is (= 0.85 (ct/blocks-per-sec (* 30 gib) 18000))))
  (testing "unknown when bytes or seconds are missing"
    (is (nil? (ct/blocks-per-sec nil 10)))
    (is (nil? (ct/blocks-per-sec (* 30 gib) 0)))))

(deftest speed-ok
  (is (true? (ct/speed-ok? 4.27)))
  (is (true? (ct/speed-ok? 1.0)))
  (is (false? (ct/speed-ok? 0.85)))
  (is (false? (ct/speed-ok? nil))))

(deftest incremental
  (testing "§9.2 T2: b2 newly within 8..12GiB and below b1 newly"
    (is (true? (ct/t2-incremental? {:newlyUploadDataSize (str (* 30 gib))} {:newlyUploadDataSize (str (* 10 gib))})))
    (is (false? (ct/t2-incremental? {:newlyUploadDataSize (str (* 30 gib))} {:newlyUploadDataSize (str (* 30 gib))})))
    (is (false? (ct/t2-incremental? {:newlyUploadDataSize (str (* 30 gib))} {:newlyUploadDataSize (str (* 2 gib))})))
    (is (false? (ct/t2-incremental? {:newlyUploadDataSize (str (* 30 gib))} {:newlyUploadDataSize (str (* 13 gib))})))
    (is (false? (ct/t2-incremental? nil {:newlyUploadDataSize (str (* 10 gib))})))))

(deftest gc
  (testing "§9.2 T2: dataStored decreased after deleting b1"
    (is (true? (ct/gc-decreased? (* 40 gib) (* 30 gib))))
    (is (false? (ct/gc-decreased? (* 40 gib) (* 40 gib))))
    (is (false? (ct/gc-decreased? nil (* 30 gib))))))

(deftest rate-limit-lines
  (testing "§9.2: count 403/429 (rate limit) lines of the relay log"
    (is (= 2 (ct/rate-limit-count
              (str "2026/12/02 03:00:00 DEBUG : pacer: low level retry 1/10 (error googleapi: Error 403: User Rate Limit Exceeded., userRateLimitExceeded)\n"
                   "2026/12/02 03:00:01 DEBUG : pacer: low level retry 1/10 (error googleapi: Error 429: Too many requests)\n"
                   "2026/12/02 03:00:02 NOTICE: serving\n"))))
    (is (= 0 (ct/rate-limit-count "")))
    (is (= 0 (ct/rate-limit-count nil)))))

(deftest hashes
  (let [ha (apply str (repeat 64 "a")) hb (apply str (repeat 64 "b"))]
    (is (= [(str ha "  f01.bin") (str hb "  f02.bin")]
           (ct/parse-hashes (str "x\nBEGIN-SHA\n" hb "  f02.bin\n" ha "  f01.bin\nEND-SHA\n"))))
    (is (nil? (ct/parse-hashes (str "BEGIN-SHA\n" ha "  f01.bin\n"))))))

(deftest backup-states
  (is (= :pending (ct/backup-state nil)))
  (is (= :completed (ct/backup-state {:state "Completed"})))
  (is (= :error (ct/backup-state {:state "Error"})))
  (is (= :pending (ct/backup-state {:state "InProgress"}))))

(deftest t4-verdict
  (testing "§9.2 T4: b4 Completed and restored hashes match; b3 must have ended"
    (is (true? (:ok (ct/t4-verdict {:b3-state :error :b4-state :completed :hash-match true}))))
    (is (true? (:ok (ct/t4-verdict {:b3-state :completed :b4-state :completed :hash-match true}))))
    (is (false? (:ok (ct/t4-verdict {:b3-state :error :b4-state :completed :hash-match false}))))
    (is (false? (:ok (ct/t4-verdict {:b3-state :error :b4-state :error :hash-match true}))))))

(deftest overall
  (testing "ok only when every stage is ok"
    (is (= "ok" (ct/overall {:t1 {:ok true} :t2 {:ok true} :t3 {:ok true} :t5 {:ok true} :t4 {:ok true}})))
    (is (= "failed" (ct/overall {:t1 {:ok false} :t2 {:ok true} :t3 {:ok true} :t5 {:ok true} :t4 {:ok true}})))
    (is (= "failed" (ct/overall {:t1 {:ok true}})))))

(deftest safe-detail
  (is (= "failed to put object" (ct/safe-detail "failed to put object?X-Amz-Signature=abc")))
  (is (nil? (ct/safe-detail ""))))

(deftest relay-log-filter
  (testing "§9.1-1: only pacer / 403 / 429 / NOTICE / ERROR lines; secret-looking lines are dropped"
    (let [in (str "2026/12/02 DEBUG : Setting token=\"{\\\"access_token\\\":\\\"ya29.x\\\"}\" for \"gd\" from environment variable RCLONE_CONFIG_GD_TOKEN\n"
                  "2026/12/02 DEBUG : rclone: Version \"v1.76.0\" starting with parameters [\"rclone\" \"serve\" \"s3\"]\n"
                  "2026/12/02 DEBUG : pacer: low level retry 1/10 (error googleapi: Error 403: User Rate Limit Exceeded., userRateLimitExceeded)\n"
                  "2026/12/02 DEBUG : pacer: Rate limited, increasing sleep to 1.5s\n"
                  "2026/12/02 ERROR : blocks/ab/cd: Failed to remove: googleapi: Error 403: appNotAuthorizedToChild\n"
                  "2026/12/02 NOTICE: S3 server listening on [::]:8080\n"
                  "2026/12/02 DEBUG : client_secret=abc pacer: low level retry\n"
                  "2026/12/02 DEBUG : refresh_token pacer: Error 429\n"
                  "2026/12/02 DEBUG : Authorization: Bearer xyz ERROR : \n"
                  "2026/12/02 DEBUG : PUT /boxp891/backupstore/volumes/x/blocks/ab.blk\n")
          out (:out (p/shell {:in in :out :string} "awk" "-f" "argoproj/longhorn-gdrive-test/scripts/relay-log-filter.awk"))
          lines (str/split-lines out)]
      (is (= 4 (count lines)) out)
      (is (some #(str/includes? % "userRateLimitExceeded") lines))
      (is (some #(str/includes? % "Rate limited") lines))
      (is (some #(str/includes? % "appNotAuthorizedToChild") lines))
      (is (some #(str/includes? % "S3 server listening") lines))
      (doseq [bad ["access_token" "client_secret" "refresh_token" "Bearer" "starting with parameters" "blocks/ab.blk"]]
        (is (not (str/includes? out bad)) bad)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
