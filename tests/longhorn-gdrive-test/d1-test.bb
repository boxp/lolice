#!/usr/bin/env bb
;; BOXP-1091 案D: pure parts of the one-shot test Job boxp1091-d1
;; (argoproj/longhorn-gdrive-test/pack/d1.clj). Expected values from Obsidian
;; Projects/longhorn-gdrive-test/spec.md §7.1/§7.3 (not from the implementation).
;; Real Longhorn / Drive behaviour is only seen in the Job result.
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[clojure.string :as str])

(load-file "argoproj/longhorn-gdrive-test/pack/d1.clj")
(alias 'd 'd1)

(def mib (* 1024 1024))

(deftest name-guard
  (testing "§7.1-5: only boxp1091-* names"
    (is (= "boxp1091-d1-src" (:src (d/run-names "d1"))))
    (is (thrown? clojure.lang.ExceptionInfo (d/guard-name! "boxp891-c1-src")))
    (is (thrown? clojure.lang.ExceptionInfo (d/guard-name! "pvc-f81b80fe-11e7-4539-b36a-dbe28416f524")))
    (is (thrown? clojure.lang.ExceptionInfo (d/run-names "D1!")))))

(deftest window
  (testing "§7.1-6: 23:45-03:45 UTC is refused"
    (is (d/in-window? 2345)) (is (d/in-window? 0)) (is (d/in-window? 344))
    (is (not (d/in-window? 345))) (is (not (d/in-window? 2344))) (is (not (d/in-window? 1500)))))

(deftest adapter-pod
  (testing "§7.1-5: only the adapter Pod may be deleted"
    (is (d/adapter-pod? {:metadata {:name "pack-s3-6b7c9-abcde" :labels {:app "boxp1091-pack-s3"}}}))
    (is (not (d/adapter-pod? {:metadata {:name "rclone-s3-7cf9d87fc4-9nc27" :labels {:app "boxp1091-pack-s3"}}})))
    (is (not (d/adapter-pod? {:metadata {:name "pack-s3-x" :labels {:app "boxp891-rclone-s3"}}})))))

(deftest pack-lines
  (let [p (d/parse-pack-lines (str "PACK-EVENT {\"ev\":\"boot\",\"packs\":3,\"block_bytes\":100}\n"
                                   "noise\nPACK-STATS {\"packs\":3}\nPACK-STATS {\"packs\":4}\n"
                                   "PACK-EVENT {\"ev\":\"ready\"}\n"))]
    (is (= {:packs 4} (:stats p)))
    (is (= 3 (:packs (d/last-event p "boot"))))
    (is (nil? (d/last-event p "compact")))))

(deftest resume
  (testing "§7.3-4: durable > 0 and newly <= live - durable + 64 MiB"
    (is (d/resumed? {:durable (* 128 mib) :newly (* 600 mib) :live (* 700 mib)}))
    (is (d/resumed? {:durable (* 128 mib) :newly (* 636 mib) :live (* 700 mib)}))
    (is (not (d/resumed? {:durable (* 128 mib) :newly (* 700 mib) :live (* 700 mib)})))
    (is (not (d/resumed? {:durable 0 :newly 0 :live (* 700 mib)})))
    (is (not (d/resumed? {:durable nil :newly 0 :live 1})))))

(deftest hashes
  (is (= ["aaaa000000000000000000000000000000000000000000000000000000000000  ./r.bin"]
         (d/parse-hashes (str "x\nBEGIN-SHA\naaaa000000000000000000000000000000000000000000000000000000000000  ./r.bin\nEND-SHA\n"))))
  (is (nil? (d/parse-hashes "BEGIN-SHA\n"))))

(deftest verdict
  (testing "§7.3 判定"
    (let [ok {:backups-ok true :resumed true :restores [{:hash_match true} {:hash_match true} {:hash_match true}]}]
      (is (= "ok" (d/overall ok)))
      (is (= "failed" (d/overall (assoc ok :resumed false))))
      (is (= "failed" (d/overall (update ok :restores pop))))
      (is (= "failed" (d/overall (assoc ok :backups-ok nil)))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
