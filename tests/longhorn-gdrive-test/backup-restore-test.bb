#!/usr/bin/env bb
;; BOXP-869 spec §4-4 / §4-6: pure parts of the backup/restore test Job.
;; Expected values come from the spec examples, not from the implementation.
;; Real Longhorn / Drive behaviour is only observable from the Job result.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[clj-yaml.core] '[clojure.data.csv])
(load-file "argoproj/longhorn-gdrive-test/scripts/backup-restore.clj")
(alias 'br 'backup-restore)

(def ha (apply str (repeat 64 "a")))
(def hb (apply str (repeat 64 "b")))

(deftest name-guard
  (testing "boxp869-* only (spec §4-4, example: other volume -> failed/name_guard)"
    (is (= "boxp869-src" (br/guard-name! "boxp869-src")))
    (doseq [bad ["pvc-1234" "boxp869" "boxp869-" "langfuse-data" "boxp869-x/../y" "BOXP869-src" nil ""]]
      (is (= "name_guard" (try (br/guard-name! bad) nil (catch clojure.lang.ExceptionInfo e (:step (ex-data e)))))
          (pr-str bad)))))

(deftest parse-hashes
  (testing "sorted list between markers; nil until END-SHA"
    (is (= [(str ha "  a.bin") (str hb "  b.bin")]
           (br/parse-hashes (str "noise\nBEGIN-SHA\n" hb "  b.bin\n" ha "  a.bin\nEND-SHA\n"))))
    (is (nil? (br/parse-hashes (str "BEGIN-SHA\n" ha "  a.bin\n"))))
    (is (nil? (br/parse-hashes "")))
    (is (= [] (br/parse-hashes "BEGIN-SHA\nsha256sum: *.bin: No such file\nEND-SHA")))))

(deftest backup-selection
  (let [bs [{:snapshotName "boxp869-s1" :backupTargetName "default" :state "Completed"}
            {:snapshotName "boxp869-s1" :backupTargetName "gdrive-test" :state "InProgress"}]]
    (testing "only our target"
      (is (= "InProgress" (:state (br/backup-for bs "boxp869-s1" "gdrive-test"))))
      (is (nil? (br/backup-for bs "boxp869-s2" "gdrive-test")))))
  (is (= :pending (br/backup-state nil)))
  (is (= :pending (br/backup-state {:state "InProgress"})))
  (is (= :completed (br/backup-state {:state "Completed"})))
  (is (= :error (br/backup-state {:state "Error"}))))

(deftest incremental
  (testing "2nd newly < 1st newly (spec example: newly >= 1st -> not_incremental)"
    (is (true? (br/incremental? {:newlyUploadDataSize "35651584"} {:newlyUploadDataSize "10485760"})))
    (is (false? (br/incremental? {:newlyUploadDataSize "10485760"} {:newlyUploadDataSize "10485760"})))
    (is (false? (br/incremental? {:newlyUploadDataSize "0"} {:newlyUploadDataSize "0"})))
    (is (false? (br/incremental? {} {:newlyUploadDataSize "1"})))))

(deftest restore-done
  (is (true? (br/restore-done? {:restoreRequired false :state "detached"})))
  (is (false? (br/restore-done? {:restoreRequired true :state "detached"})))
  (is (false? (br/restore-done? {:restoreRequired false :state "attached"})))
  (is (not (br/restore-done? nil))))

(deftest verdict
  (let [w [(str ha "  a.bin") (str hb "  b.bin")]
        b1 {:newlyUploadDataSize "35651584"} b2 {:newlyUploadDataSize "10485760"}]
    (testing "all good -> ok"
      (is (= {:result "ok" :step "done"} (br/verdict {:written w :restored w :b1 b1 :b2 b2}))))
    (testing "different list -> hash_mismatch"
      (is (= "hash_mismatch" (:step (br/verdict {:written w :restored (pop w) :b1 b1 :b2 b2}))))
      (is (= "hash_mismatch" (:step (br/verdict {:written [] :restored [] :b1 b1 :b2 b2})))))
    (testing "not incremental"
      (is (= "not_incremental" (:step (br/verdict {:written w :restored w :b1 b2 :b2 b1})))))))

(deftest summary-has-no-secrets
  (let [w [(str ha "  a.bin")]
        s (br/summary {:result "ok" :step "done" :written w :restored w :relay-restarted? true :at "t"
                       :b1 {:backupMode "incremental" :newlyUploadDataSize "35651584" :size "35651584"
                            :url "s3://boxp869@us-east-1/?backup=backup-x&volume=boxp869-src"}
                       :b2 {:backupMode "incremental" :newlyUploadDataSize "10485760" :size "46137344"}})
        out (cheshire.core/generate-string s)]
    (is (= {:result "ok" :step "done" :files 1 :hash_match true :restore_after_relay_restart true :at "t"
            :backups [{:mode "incremental" :newly 35651584 :size 35651584}
                      {:mode "incremental" :newly 10485760 :size 46137344}]}
           s))
    (is (not (clojure.string/includes? out ha)) "no hash values")
    (is (not (clojure.string/includes? out "backup=")) "no URL query")
    (is (< (count out) 4096) "fits a termination message")))

(defn- es-template [file k]
  (-> (clj-yaml.core/parse-string (slurp file)) :spec :target :template :data (get k)))

(deftest relay-auth-key-is-one-csv-field
  (testing "spec §4-2: rclone reads RCLONE_AUTH_KEY as CSV, so the pair must stay one field"
    (let [tmpl (es-template "argoproj/longhorn-gdrive-test/external-secret-relay.yaml" :RCLONE_AUTH_KEY)
          secret-expr "{{ printf \"boxp869-relay:%s\" .writer | sha256sum }}"
          rendered (str/replace tmpl secret-expr ha)
          fields (first (clojure.data.csv/read-csv rendered))]
      (is (str/includes? tmpl secret-expr) "same secret derivation as the BackupTarget side")
      (is (= secret-expr (es-template "argoproj/longhorn-gdrive-test/target/external-secret.yaml"
                                      :AWS_SECRET_ACCESS_KEY)))
      (is (= [(str "boxp869," ha)] fields) "exactly one auth pair after CSV parsing")
      (is (= "boxp869" (es-template "argoproj/longhorn-gdrive-test/target/external-secret.yaml"
                                    :AWS_ACCESS_KEY_ID))))))

(let [{:keys [fail error]} (run-tests)]
  (if (zero? (+ fail error)) (println "ALL OK") (System/exit 1)))
