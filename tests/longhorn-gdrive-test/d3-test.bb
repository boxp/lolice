#!/usr/bin/env bb
;; BOXP-1102: pure parts of the one-shot test Job boxp1102-d3
;; (argoproj/longhorn-gdrive-test/pack/d3.clj). Expected values from Obsidian
;; Projects/longhorn-gdrive-test/spec.md §7.11 (not from the implementation).
;; Real Longhorn / Drive / rclone crypt behaviour is only seen in the Job result.
;; Run from the repository root: bb tests/longhorn-gdrive-test/d3-test.bb
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(load-file "argoproj/longhorn-gdrive-test/pack/d3.clj")
(alias 'd 'd3)
(alias 'd1 'd1)
(alias 'd2 'd2)

(deftest names
  (testing "§7.11.1-4: boxp1102-d3-* only, and the d1 name guard now means boxp1102-"
    (let [n (d/d3-names "d3")]
      (is (= "boxp1102-d3-src" (:src n)))
      (is (= "boxp1102-d3-r1" (:r1 n)))
      (is (= "boxp1102-d3-r2" (:r2 n)))
      (is (= "boxp1102-d3-au1" (:au1 n)))
      (is (every? #(re-matches #"boxp1102-d3-[a-z0-9-]+" %) (vals n))))
    (is (= "boxp1102-d3-src" (d1/guard-name! "boxp1102-d3-src")))
    (is (thrown? clojure.lang.ExceptionInfo (d1/guard-name! "boxp1091-d2-a")))
    (is (thrown? clojure.lang.ExceptionInfo (d1/guard-name! "pvc-f81b80fe")))
    (is (thrown? clojure.lang.ExceptionInfo (d/d3-names "D3!")))))

(deftest adapter-pod
  (testing "§7.11.1-4: only the crypt adapter Pod (label and name), never pack-s3"
    (is (d1/adapter-pod? {:metadata {:name "pack-s3-crypt-6d9f-abc" :labels {:app "boxp1102-pack-crypt"}}}))
    (is (not (d1/adapter-pod? {:metadata {:name "pack-s3-ffb84dc77-pmt2q" :labels {:app "boxp1091-pack-s3"}}})))
    (is (not (d1/adapter-pod? {:metadata {:name "pack-s3-ffb84dc77-pmt2q" :labels {:app "boxp1102-pack-crypt"}}})))
    (is (not (d1/adapter-pod? {:metadata {:name "pack-s3-crypt-6d9f-abc" :labels {:app "boxp1091-pack-s3"}}})))))

(deftest window-and-cap
  (testing "§7.11.1-3: start only 03:45-18:45 UTC"
    (is (d2/start-allowed? 345)) (is (d2/start-allowed? 1845))
    (is (not (d2/start-allowed? 344))) (is (not (d2/start-allowed? 1846))) (is (not (d2/start-allowed? 2350))))
  (testing "§7.11.1-2: more than 3,000,000,000 B of packs stops the test"
    (is (d2/over-cap? {:pack_bytes 3000000001}))
    (is (not (d2/over-cap? {:pack_bytes 3000000000})))
    (is (not (d2/over-cap? {:pack_bytes 1100000000})))))

(def full-ok {:mode "full" :raw_files 44 :plain_names 0 :magic_ok 44 :raw_marker_hits 0 :plain_marker_hits 31
              :dec_files 44 :dec_packs 17 :dec_idx 19 :dec_meta 8 :wrong_files 0 :raw_bytes 980000000 :dec_bytes 979000000 :err ""})
(def empty-ok {:mode "empty" :raw_files 0 :plain_names 0 :magic_ok 0 :raw_marker_hits 0 :plain_marker_hits 0
               :dec_files 0 :dec_packs 0 :dec_idx 0 :dec_meta 0 :wrong_files 0 :raw_bytes 0 :dec_bytes 0 :err ""})

(deftest audit-judgement
  (testing "§7.11.2 例: ciphertext only after B2"
    (is (d/audit-ok? "full" full-ok)))
  (testing "plaintext pack names visible"
    (is (not (d/audit-ok? "full" (assoc full-ok :plain_names 17 :magic_ok 27)))))
  (testing "one non-crypt file mixed in"
    (is (not (d/audit-ok? "full" (assoc full-ok :magic_ok 43 :dec_files 43)))))
  (testing "names readable with the wrong key"
    (is (not (d/audit-ok? "full" (assoc full-ok :wrong_files 3)))))
  (testing "a marker word in the raw bytes"
    (is (not (d/audit-ok? "full" (assoc full-ok :raw_marker_hits 1)))))
  (testing "positive control missing (markers not seen even after decryption)"
    (is (not (d/audit-ok? "full" (assoc full-ok :plain_marker_hits 0)))))
  (testing "nothing on Drive is not a full pass"
    (is (not (d/audit-ok? "full" empty-ok)))
    (is (not (d/audit-ok? "full" (assoc full-ok :dec_packs 0)))))
  (testing "rclone failure"
    (is (not (d/audit-ok? "full" (assoc full-ok :err "list_raw"))))
    (is (not (d/audit-ok? "empty" (assoc empty-ok :err "list_raw")))))
  (testing "after cleanup: only empty folders left"
    (is (d/audit-ok? "empty" empty-ok)))
  (testing "after cleanup: one pack left"
    (is (not (d/audit-ok? "empty" (assoc empty-ok :raw_files 1 :magic_ok 1 :dec_files 1 :dec_packs 1)))))
  (testing "no audit line"
    (is (not (d/audit-ok? "full" nil)))))

(deftest audit-line
  (testing "D3-AUDIT line is read from the log; other lines ignored"
    (is (= full-ok (d/parse-audit (str "noise\nD3-AUDIT " (json/generate-string full-ok) "\n")))))
  (testing "no line -> nil"
    (is (nil? (d/parse-audit "rclone: error\n")))))

(deftest audit-pod-shape
  (let [p (d/audit-pod "boxp1102-d3-au1" "full")
        spec (:spec p)
        c (first (:containers spec))
        env (into {} (map (juxt :name identity) (:env c)))]
    (testing "§7.11.1-1: label app=boxp1102-audit (its own NetworkPolicy), never retried, no SA token"
      (is (= "boxp1102-d3-au1" (get-in p [:metadata :name])))
      (is (= "boxp1102-audit" (get-in p [:metadata :labels :app])))
      (is (= "Never" (:restartPolicy spec)))
      (is (false? (:automountServiceAccountToken spec))))
    (testing "secrets only by reference (no value in the Pod spec)"
      (is (= {:name "rclone-drive-token" :key "token"} (get-in env ["RCLONE_CONFIG_GD_TOKEN" :valueFrom :secretKeyRef])))
      (is (= {:name "boxp1102-crypt-key" :key "password"} (get-in env ["CRYPT_PASSWORD" :valueFrom :secretKeyRef])))
      (is (= {:name "boxp1102-crypt-salt" :key "password"} (get-in env ["CRYPT_SALT" :valueFrom :secretKeyRef])))
      (is (every? #(or (:valueFrom %) (not (re-find #"(?i)secret|token|password" (str (:name %))))) (:env c))))
    (testing "reads only the boxp1102-crypt folder, in the given mode"
      (is (= "gd:boxp891-longhorn-test/boxp1102-crypt" (get-in env ["D3_RAW" :value])))
      (is (= "full" (last (:command c))))
      (is (= "empty" (last (get-in (d/audit-pod "boxp1102-d3-au2" "empty") [:spec :containers 0 :command])))))
    (testing "hardened like the adapter"
      (is (true? (get-in spec [:securityContext :runAsNonRoot])))
      (is (= ["ALL"] (get-in c [:securityContext :capabilities :drop])))
      (is (true? (get-in c [:securityContext :readOnlyRootFilesystem])))
      (is (seq (:hostAliases spec))))
    (testing "name guard"
      (is (thrown? clojure.lang.ExceptionInfo (d/audit-pod "pack-s3-x" "full")))
      (is (thrown? clojure.lang.ExceptionInfo (d/audit-pod "boxp1102-d3-au1" "rm -rf")))))
  (testing "the audit script never echoes the key variables"
    (is (not (re-find #"echo[^\n|]*\$(CRYPT_|RCLONE_CONFIG_G)" d/audit-script)))))

(def row {:name "b1" :newly 812000000 :size 1010000000 :secs 210 :mibps 3.69})

(deftest judgement
  (let [good {:backups [row (assoc row :name "b2")] :audit {:full full-ok :empty empty-ok}
              :rebuild {:ok true} :restores [{:gen "r1" :hash_match true} {:gen "r2" :hash_match true}]
              :cleanup "ok"}]
    (testing "§7.11.1-6: everything holds -> ok"
      (is (= "ok" (d/overall good))))
    (testing "any part missing -> failed"
      (is (= "failed" (d/overall (update good :backups pop))))
      (is (= "failed" (d/overall (assoc-in good [:audit :full :plain_names] 3))))
      (is (= "failed" (d/overall (assoc-in good [:audit :empty :raw_files] 1))))
      (is (= "failed" (d/overall (update good :audit dissoc :empty))))
      (is (= "failed" (d/overall (assoc good :rebuild {:ok false}))))
      (is (= "failed" (d/overall (assoc good :restores [{:gen "r1" :hash_match true}]))))
      (is (= "failed" (d/overall (assoc good :cleanup "ng")))))))

(deftest result-size
  (testing "§7.11.1-7: the result fits the 4,096 B termination message, numbers/booleans/step names only"
    (let [st {:result "ok" :step "done" :at "2026-12-07T03:50:00Z"
              :backups [row (assoc row :name "b2")]
              :audit {:full full-ok :empty empty-ok}
              :rebuild {:ok true :secs 31.2 :packs 17 :blocks 533}
              :restores [{:gen "r1" :secs 180 :mibps 5.1 :files 1001 :hash_match true}
                         {:gen "r2" :secs 175 :mibps 5.3 :files 703 :hash_match true}]
              :drive {:pack_bytes_max 1050000000 :packs_max 17 :files_max 44 :http403 0 :http429 0 :http5xx 0 :retries 0}
              :cleanup "ok" :detail "https://x/?token=abc"}
          s (json/generate-string (d/summary st))]
      (is (< (count (.getBytes s "UTF-8")) 4096))
      (is (not (str/includes? s "token=abc")))
      (is (= "kept" (:cleanup (d/summary (dissoc st :cleanup))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
