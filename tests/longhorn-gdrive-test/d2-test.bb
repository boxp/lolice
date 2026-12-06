#!/usr/bin/env bb
;; BOXP-1095: pure parts of the one-shot test Job boxp1095-d2
;; (argoproj/longhorn-gdrive-test/pack/d2.clj). Expected values from Obsidian
;; Projects/longhorn-gdrive-test/spec.md §7.10 (not from the implementation).
;; Real Longhorn / Drive behaviour is only seen in the Job result.
;; Run from the repository root: bb tests/longhorn-gdrive-test/d2-test.bb
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[cheshire.core :as json])

(System/setProperty "d2.no-main" "true")
(load-file "argoproj/longhorn-gdrive-test/pack/d2.clj")
(alias 'd 'd2)

(def mib (* 1024 1024))

(deftest names
  (testing "§7.10.1-1: boxp1091-d2-* only"
    (let [n (d/d2-names "d2")]
      (is (= "boxp1091-d2-a" (:a n)))
      (is (= "boxp1091-d2-pb2" (:pb2 n)))
      (is (every? #(re-matches #"boxp1091-d2-[a-z0-9-]+" %) (vals n))))))

(deftest window
  (testing "§7.10.1-2: start only 03:45-18:45 UTC"
    (is (d/start-allowed? 345)) (is (d/start-allowed? 350)) (is (d/start-allowed? 1845))
    (is (not (d/start-allowed? 1900))) (is (not (d/start-allowed? 1846)))
    (is (not (d/start-allowed? 344))) (is (not (d/start-allowed? 0))) (is (not (d/start-allowed? 2350)))))

(deftest drive-cap
  (testing "§7.10.1-3: more than 10,000,000,000 B on Drive stops the test"
    (is (d/over-cap? {:pack_bytes 10200000000}))
    (is (not (d/over-cap? {:pack_bytes 10000000000})))
    (is (not (d/over-cap? {:pack_bytes 8000000000})))
    (is (not (d/over-cap? nil)))))

(deftest scatter
  (testing "§7.10.1-5: 250 places, every two >= 2 MiB apart, A2 and A3 never share a 2 MiB block"
    (let [a2 (d/scatter-offsets 1) a3 (d/scatter-offsets 11)
          blocks (fn [xs] (set (map (fn [[f off]] [f (quot off 2)]) xs)))]
      (is (= 250 (count a2) (count a3)))
      (is (= [[0 1] [0 21]] (take 2 a2)))
      (is (= [4 981] (last a2)))
      (is (every? (fn [[f off]] (and (<= 0 f 4) (< off 1023))) (concat a2 a3)))
      (is (= 250 (count (blocks a2))))
      (is (= 250 (count (blocks a3))))
      (is (empty? (clojure.set/intersection (blocks a2) (blocks a3))))))
  (testing "the shell writes 4 KiB at each place (busybox dd seek in 4 KiB units)"
    (let [s (d/scatter-script 1)]
      (is (re-find #"of=/data/r0\.bin bs=4096 seek=256 count=1 conv=notrunc" s))
      (is (re-find #"of=/data/r4\.bin bs=4096 seek=251136 count=1 conv=notrunc" s)))))

(deftest amplification
  (testing "§7.10.1-5: newly / changed"
    (is (= 2.0 (d/amp (* 2 mib) mib)))
    (is (nil? (d/amp nil mib)))
    (is (nil? (d/amp mib 0))))
  (testing "changed bytes of A2 and A3"
    (is (= (+ (* 250 4096) (* 256 mib) (d/log-append-bytes 30000001 31000000)) (d/a2-changed)))
    (is (= (+ (* 250 4096) (* 128 mib)) (d/a3-changed)))
    (is (= (* 9 1000000) (d/log-append-bytes 30000001 31000000)))))

(deftest overall
  (testing "§7.10.1-7"
    (is (= "ok" (d/overall {:a-ok true :b-ok true})))
    (is (= "partial" (d/overall {:a-ok true :b-ok false})))
    (is (= "failed" (d/overall {:a-ok false :b-ok false})))
    (is (= "failed" (d/overall {:a-ok false :b-ok true})))))

(deftest result-size
  (testing "§7.10.1-9: the result fits the 4096 B termination message"
    (let [bk (fn [n] {:name n :newly 6400000000 :size 6400000000 :secs 12345 :mibps 123.45 :amp 123.45})
          rs (fn [g] {:gen g :secs 12345 :mibps 123.45 :vol_mibps 123.45 :files 10003 :hash_match true})
          st {:result "partial" :step "done" :b_step "b_restore_timeout" :at "2026-12-06T16:00:00.000000Z"
              :a {:backups [(bk "ba1") (bk "ba2") (bk "ba3")]
                  :rebuild {:ok true :secs 123.4 :packs 999 :blocks 99999}
                  :restores [(rs "ra3") (rs "ra2")]
                  :gc {:packs_before 999 :packs_after 999 :bytes_before 9999999999 :bytes_after 9999999999
                       :live_bytes_after 9999999999 :compacted true}}
              :b {:backups [(bk "bb1") (bk "bb2")] :wall_secs 12345 :agg_mibps 123.45
                  :restore_wall_secs 12345 :restores [(rs "rb1") (rs "rb2")]}
              :drive {:pack_bytes_max 9999999999 :packs_max 999 :files_max 9999 :http403 999 :http429 999
                      :http5xx 999 :retries 9999}
              :cleanup "ng" :http 503 :detail (apply str (repeat 300 "x"))}
          out (json/generate-string (d/summary st))]
      (is (< (count (.getBytes out "UTF-8")) 4096))
      (is (= "partial" (get (json/parse-string out) "result"))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
