#!/usr/bin/env bb
;; BOXP-926 TD-07 2 段目: CR 版比較 Job（argoproj/longhorn-gdrive-test/compare/scripts/compare.clj）の
;; 純粋部分と、要求を模擬した停止条件・片付けの流れ。期待値は Obsidian
;; Projects/longhorn-gdrive-test/block-compare-isolation-BOXP-926.md §10.2 と
;; block-size-compare-BOXP-926.md §2 の例から取る（実装からは取らない）。実クラスタ・Drive は呼ばない。
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[clj-yaml.core :as yaml])
(load-file "argoproj/longhorn-gdrive-test/compare/scripts/compare.clj")
(alias 'c 'compare)

(def gib 1073741824)
(defn ms [iso] (.toEpochMilli (java.time.Instant/parse iso)))
(defn stop-of [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:stop (ex-data e)))))

(deftest speed-and-verdict
  (testing "§2 MiB/s の例: 1 GiB 1600 秒 -> 0.64、400 秒 -> 2.56、513 秒は丸めず 2 未満"
    (is (= 0.64 (/ (Math/round (* 100 (c/mib-per-sec gib 1600))) 100.0)))
    (is (= 2.56 (c/mib-per-sec gib 400)))
    (is (< (c/mib-per-sec gib 513) 2.0))
    (is (nil? (c/mib-per-sec nil 10)))
    (is (nil? (c/mib-per-sec gib 0))))
  (testing "§2 判定の例"
    (is (= "fixed_wait" (c/verdict {:a 0.64 :b 2.56 :c 0.62})))
    (is (= "unstable" (c/verdict {:a 0.64 :b 2.56 :c 0.40})))
    (is (= "partial" (c/verdict {:a 0.64 :b 1.5 :c 0.62})))
    (is (= "not_solved" (c/verdict {:a 0.64 :b 0.8 :c 0.62})))
    (is (= "partial" (c/verdict {:a 0.64 :b (c/mib-per-sec gib 513) :c 0.62})))
    (is (= "incomplete" (c/verdict {:a 0.64 :b 2.56})))))

(deftest data
  (let [h "a3f1c0ffee00000000000000000000000000000000000000000000000000beef"
        log (str "BEGIN-SHA\n" h "  /a/d.bin\n" h "  /b/d.bin\n" h "  /c/d.bin\nEND-SHA\n")]
    (testing "3 本の sha256 が同じ -> 開始"
      (is (c/same-data? (c/parse-hashes log))))
    (testing "END が出るまでは nil、1 つ違う・欠ける -> 開始しない"
      (is (nil? (c/parse-hashes "BEGIN-SHA\n")))
      (is (not (c/same-data? (c/parse-hashes (str/replace-first log (str h "  /c") (str (str/replace h "a3" "b4") "  /c"))))))
      (is (not (c/same-data? (c/parse-hashes (str "BEGIN-SHA\n" h "  /a/d.bin\n" h "  /b/d.bin\nEND-SHA\n"))))))))

(deftest capacity
  (testing "§2: 既存 33,155,973,120 -> 開始、42,000,000,000 -> 開始しない、読めない -> 開始しない"
    (is (c/capacity-ok? 33155973120))
    (is (not (c/capacity-ok? 42000000000)))
    (is (not (c/capacity-ok? nil))))
  (testing "dataStored の合計は gdrive-test-891 のものだけ。1 つでも読めなければ nil"
    (let [bv (fn [t ds] {:spec {:backupTargetName t :volumeName "v"} :status {:dataStored ds}})]
      (is (= 30 (c/stored-total [(bv "gdrive-test-891" "10") (bv "gdrive-test-891" "20") (bv "default" "999")])))
      (is (nil? (c/stored-total [(bv "gdrive-test-891" "10") (bv "gdrive-test-891" nil)]))))))

(deftest drive-space
  (let [now (ms "2026-12-03T12:00:00Z")
        line (fn [t body] (str t " DRIVE-ABOUT " body))]
    (testing "§2 の例: free 4.5 TB・2 分前 -> 開始、1 GiB -> 止める、5 GiB ちょうど -> 開始"
      (is (c/drive-space-ok? (c/drive-free [(line "2026-12-03T11:58:00Z" "{\"total\":1,\"used\":1,\"free\":4500000000000}")] now)))
      (is (not (c/drive-space-ok? (c/drive-free [(line "2026-12-03T11:58:00Z" (str "{\"free\":" gib "}"))] now))))
      (is (c/drive-space-ok? (c/drive-free [(line "2026-12-03T11:58:00Z" (str "{\"free\":" (* 5 gib) "}"))] now))))
    (testing "16 分前・最新が error・free 無し・負 -> 開始しない"
      (is (nil? (c/drive-free [(line "2026-12-03T11:44:00Z" "{\"free\":4500000000000}")] now)))
      (is (nil? (c/drive-free [(line "2026-12-03T11:57:00Z" "{\"free\":4500000000000}") (line "2026-12-03T11:58:00Z" "error")] now)))
      (is (nil? (c/drive-free [(line "2026-12-03T11:58:00Z" "{\"total\":1}")] now)))
      (is (not (c/drive-space-ok? (c/drive-free [(line "2026-12-03T11:58:00Z" "{\"free\":-10}")] now)))))))

(deftest schedule
  (testing "§2 計測の時間帯の例"
    (is (c/schedule-clear? (ms "2026-12-03T05:40:00Z")))
    (is (c/schedule-clear? (ms "2026-12-03T18:00:00Z")))
    (is (not (c/schedule-clear? (ms "2026-12-03T18:01:00Z"))))
    (is (not (c/schedule-clear? (ms "2026-12-03T02:44:00Z"))))
    (is (c/schedule-clear? (ms "2026-12-03T02:45:00Z")))
    (is (not (c/schedule-clear? (ms "2026-12-03T23:50:00Z"))))
    (is (not (c/schedule-clear? nil)))))

(deftest exclusivity
  (let [b (fn [vol t st] {:metadata {:name (str "backup-" vol) :labels (cond-> {:backup-volume vol} t (assoc :backup-target t))}
                          :status {:state st}})]
    (testing "§2: 自分以外の gdrive-test-891・target 不明の backup だけを見る。Completed だけが空き"
      (let [fb (c/foreign-backups [(b "boxp891-c1-src" "gdrive-test-891" "Completed") (b "pvc-1" "default" "InProgress")
                                   (b "boxp926-a" "gdrive-test-891" "InProgress")])]
        (is (= #{["boxp891-c1-src" "backup-boxp891-c1-src" "Completed"]} fb))
        (is (c/all-idle? fb)))
      (doseq [st ["Deleting" "InProgress" "Error" "" "Unknown"]]
        (is (not (c/all-idle? (c/foreign-backups [(b "boxp891-c1-src" "gdrive-test-891" st)]))) st))
      (is (not (c/all-idle? (c/foreign-backups [(b "x" nil "InProgress")])))))
    (testing "BackupVolume の削除中: 中継を使い得る物（target 空含む）。default は対象外"
      (let [bv (fn [n t del] {:metadata (cond-> {:name n} del (assoc :deletionTimestamp "2026-12-03T00:00:00Z"))
                              :spec {:backupTargetName t :volumeName n}})]
        (is (= ["boxp891-c1-src-27d8c37d"] (c/deleting-bvs [(bv "boxp891-c1-src-27d8c37d" "gdrive-test-891" true)])))
        (is (= ["x"] (c/deleting-bvs [(bv "x" nil true)])))
        (is (empty? (c/deleting-bvs [(bv "pvc-1-abc" "default" true) (bv "boxp891-c1-src-27d8c37d" "gdrive-test-891" false)])))))
    (testing "復元中・他の試験 Pod"
      (is (c/restoring? [{:status {:restoreRequired true}}]))
      (is (= ["capacity-2-x"] (c/active-test-pods [{:metadata {:name "rclone-s3-1" :labels {:app "boxp891-rclone-s3"}} :status {:phase "Running"}}
                                                   {:metadata {:name "consent-1" :labels {:app "longhorn-gdrive-consent"}} :status {:phase "Running"}}
                                                   {:metadata {:name "capacity-1-x" :labels {:app "boxp891-capacity-test"}} :status {:phase "Failed"}}
                                                   {:metadata {:name "capacity-2-x" :labels {:app "boxp891-capacity-test"}} :status {:phase "Running"}}]))))
    (testing "本番 volume: 開始時 healthy だった物が degraded/faulted"
      (let [v (fn [n r] {:metadata {:name n} :status {:robustness r}})
            h (c/healthy-production [(v "pvc-1" "healthy") (v "pvc-2" "degraded") (v "boxp926-a" "healthy")])]
        (is (= #{"pvc-1"} h))
        (is (= ["pvc-1"] (c/impacted h [(v "pvc-1" "degraded") (v "pvc-2" "faulted")])))))))

(deftest relay-log
  (let [l1 "2026-12-03T12:00:00Z a" l2 "2026-12-03T12:01:00Z ERROR : Error 403: rate"
        l3 "2026-12-03T12:02:00Z pacer: low level retry 1/10: Error 429" l4 "2026-12-03T12:03:00Z HTTP response code 503"]
    (testing "前回の行より後だけを足す。前回の行が無い（再起動・ローテーション）-> nil"
      (is (= [l2 l3] (:lines (c/relay-advance {:cursor l1 :lines []} [l1 l2 l3]))))
      (is (nil? (c/relay-advance {:cursor l1 :lines []} [l2 l3]))))
    (testing "403/429 は HTTP 応答の行だけ。Rate limited の行は数えない"
      (is (= 2 (c/http-rate-limit-count [l2 l3 "2026-12-03T12:04:00Z pacer: Rate limited, increasing sleep"]))))
    (testing "§2 集計の範囲: start〜end の行だけ（end ちょうどは数える）。時刻の読めない行があれば nil"
      (is (= {:e403_429 1 :e5xx 0 :retries 1} (c/counts-between [l1 l2 l3 l4] (ms "2026-12-03T12:01:30Z") (ms "2026-12-03T12:02:00Z"))))
      (is (= {:e403_429 nil :e5xx nil :retries nil} (c/counts-between [l1 "garbage"] 0 Long/MAX_VALUE))))
    (testing "書きかけの最後の行は使わない"
      (is (= [l1] (c/log-lines (str l1 "\n" "2026-12-03T12:0")))))))

(deftest results-and-leftovers
  (testing "§2 試行の確定: Completed でもサイズが読めるまでは確定しない"
    (is (nil? (c/backup-result {:status {:state "Completed"}})))
    (is (some? (c/backup-result {:status {:state "Completed" :newlyUploadDataSize "1073741824" :size "1073741824"}})))
    (is (nil? (c/backup-result {:status {:state "InProgress" :newlyUploadDataSize "1" :size "1"}}))))
  (testing "自分の物: 固定名と、volume 名・gdrive-test-891 の BackupVolume だけ"
    (let [m (fn [n] {:metadata {:name n}})]
      (is (= ["volume/boxp926-a" "snapshot/boxp926-a-snap" "backup/boxp926-b-bk" "backupvolume/boxp926-a-1234" "pvc/boxp926-c" "pv/boxp926-a" "pod/boxp926-write"]
             (c/own-leftovers {:volumes [(m "boxp926-a") (m "boxp891-c1-src") (m "pvc-1")]
                               :snapshots [(m "boxp926-a-snap") (m "boxp891-c1-src-s1")]
                               :backups [(m "boxp926-b-bk") (m "backup-123")]
                               :backupvolumes [{:metadata {:name "boxp926-a-1234"} :spec {:volumeName "boxp926-a" :backupTargetName "gdrive-test-891"}}
                                               {:metadata {:name "boxp926-a-9999"} :spec {:volumeName "boxp926-a" :backupTargetName "default"}}
                                               {:metadata {:name "boxp891-c1-src-27d8c37d"} :spec {:volumeName "boxp891-c1-src" :backupTargetName "gdrive-test-891"}}]
                               :pvcs [(m "boxp926-c")] :pvs [(m "boxp926-a")] :pods [(m "boxp926-write") (m "boxp926-compare-1-x")]}))))))

;; ---------------------------------------------------------------- 要求を模擬した流れ

(def lines-now (atom []))
(defn fake-k8s
  "path -> 応答。reqs に要求を記録する。"
  [reqs world]
  (fn [method path & [_]]
    (swap! reqs conj [method path])
    (let [r (world method path)] (or r {:status 404}))))

(defn base-world [extra]
  (fn [method path]
    (or (extra method path)
        (cond
          (str/includes? path "/pods/rclone-s3-1/log") {:status 200 :raw (str (str/join "\n" @lines-now) "\n")}
          (str/ends-with? path "/backupvolumes") {:status 200 :body {:items []}}
          (str/ends-with? path "/volumes") {:status 200 :body {:items [{:metadata {:name "pvc-1"} :status {:robustness "healthy"}}]}}
          (str/ends-with? path "/backuptargets/default") {:status 200 :body {:status {:available true}}}
          (str/ends-with? path "longhorn-gdrive-test/pods") {:status 200 :body {:items []}}
          (str/ends-with? path "/backups") {:status 200 :body {:items []}}))))

(deftest guard-stops-at-the-first-hit
  (testing "§2 確認の順序: 中継ログに 403/429 が 20 行 -> ログを読んだ直後に rate_limit、他の照会 0 回"
    (let [reqs (atom [])]
      (reset! lines-now (into ["2026-12-03T12:00:00Z start"] (repeat 20 "2026-12-03T12:01:00Z Error 429")))
      (reset! c/relay {:pod "rclone-s3-1" :cursor "2026-12-03T12:00:00Z start" :lines [] :trial-from 0})
      (reset! c/baseline {:healthy #{"pvc-1"} :foreign #{}})
      (with-redefs [c/k8s (fake-k8s reqs (base-world (constantly nil)))]
        (is (= "a_rate_limit" (stop-of #(c/guard! "a")))))
      (is (= 1 (count @reqs)))))
  (testing "中継が再起動して前回の行が無い -> relay_changed、Pod が消えた -> relay_changed"
    (let [reqs (atom [])]
      (reset! lines-now ["2026-12-03T13:00:00Z new container"])
      (reset! c/relay {:pod "rclone-s3-1" :cursor "2026-12-03T12:00:00Z start" :lines [] :trial-from 0})
      (with-redefs [c/k8s (fake-k8s reqs (base-world (constantly nil)))]
        (is (= "b_relay_changed" (stop-of #(c/guard! "b")))))
      (reset! c/relay {:pod "rclone-s3-gone" :cursor "x" :lines [] :trial-from 0})
      (with-redefs [c/k8s (fake-k8s reqs (base-world (constantly nil)))]
        (is (= "b_relay_changed" (stop-of #(c/guard! "b")))))))
  (testing "要求の間に 403/429 が 20 行に達した -> その次の読み直しで止まり、後の照会はしない"
    (let [reqs (atom [])
          start "2026-12-03T12:00:00Z start"]
      (reset! lines-now [start])
      (reset! c/relay {:pod "rclone-s3-1" :cursor start :lines [] :trial-from 0})
      (reset! c/baseline {:healthy #{"pvc-1"} :foreign #{}})
      (with-redefs [c/k8s (fake-k8s reqs (base-world
                                          (fn [_ path]
                                            (when (str/ends-with? path "/backupvolumes")
                                              (reset! lines-now (into [start] (repeat 20 "2026-12-03T12:01:00Z Error 403")))
                                              {:status 200 :body {:items []}}))))]
        (is (= "a_rate_limit" (stop-of #(c/guard! "a")))))
      (is (= 3 (count @reqs)) "ログ -> BackupVolume -> ログ で止まる")))
  (testing "件数は試行の開始から: a で 19 行、b で 1 行 -> 止めない"
    (let [start "2026-12-03T12:00:00Z start"]
      (reset! lines-now (into [start] (repeat 19 "2026-12-03T12:01:00Z Error 429")))
      (reset! c/relay {:pod "rclone-s3-1" :cursor start :lines [] :trial-from 0})
      (reset! c/baseline {:healthy #{"pvc-1"} :foreign #{}})
      (with-redefs [c/k8s (fake-k8s (atom []) (base-world (constantly nil)))]
        (is (nil? (stop-of #(c/guard! "a"))))
        (swap! c/relay #(assoc % :trial-from (count (:lines %))))
        (swap! lines-now conj "2026-12-03T12:05:00Z Error 429")
        (is (nil? (stop-of #(c/guard! "b")))))))
  (testing "他の停止条件: BackupVolume 削除中・本番の劣化・default 利用不可・他の試験 Pod・他者の backup の変化・読めない"
    (let [start "2026-12-03T12:00:00Z start"
          run (fn [extra]
                (reset! lines-now [start])
                (reset! c/relay {:pod "rclone-s3-1" :cursor start :lines [] :trial-from 0})
                (reset! c/baseline {:healthy #{"pvc-1"} :foreign #{}})
                (with-redefs [c/k8s (fake-k8s (atom []) (base-world extra))] (stop-of #(c/guard! "a"))))]
      (is (= "a_bv_deleting" (run (fn [_ p] (when (str/ends-with? p "/backupvolumes")
                                               {:status 200 :body {:items [{:metadata {:name "boxp891-c1-src-27d8c37d" :deletionTimestamp "t"}
                                                                            :spec {:backupTargetName "gdrive-test-891"}}]}})))))
      (is (= "a_production_impact" (run (fn [_ p] (when (str/ends-with? p "/volumes")
                                                     {:status 200 :body {:items [{:metadata {:name "pvc-1"} :status {:robustness "degraded"}}]}})))))
      (is (= "a_production_impact" (run (fn [_ p] (when (str/ends-with? p "/backuptargets/default") {:status 200 :body {:status {:available false}}})))))
      (is (= "a_busy" (run (fn [_ p] (when (str/ends-with? p "longhorn-gdrive-test/pods")
                                       {:status 200 :body {:items [{:metadata {:name "capacity-2" :labels {:app "boxp891-capacity-test"}} :status {:phase "Running"}}]}})))))
      (is (= "a_busy" (run (fn [_ p] (when (str/ends-with? p "/backups")
                                       {:status 200 :body {:items [{:metadata {:name "backup-x" :labels {:backup-volume "boxp891-c1-src" :backup-target "gdrive-test-891"}}
                                                                    :status {:state "Completed"}}]}})))))
      (is (= "a_busy" (run (fn [_ p] (when (str/ends-with? p "/volumes")
                                       {:status 200 :body {:items [{:metadata {:name "pvc-1"} :status {:robustness "healthy" :restoreRequired true}}]}})))))
      (is (= "a_bv_unknown" (run (fn [_ p] (when (str/ends-with? p "/backupvolumes") {:status 503})))))
      (is (= "a_relay_unknown" (run (fn [_ p] (when (str/includes? p "/log") {:status 500})))))
      (is (nil? (run (constantly nil)))))))

(deftest send-check-reads-log-last
  (testing "§2 送る直前: 最後の 2 要求は BackupVolume と中継ログ"
    (let [reqs (atom []) start "2026-12-03T12:00:00Z start"]
      (reset! lines-now [start])
      (reset! c/relay {:pod "rclone-s3-1" :cursor start :lines [] :trial-from 0})
      (reset! c/baseline {:healthy #{"pvc-1"} :foreign #{}})
      (with-redefs [c/k8s (fake-k8s reqs (base-world (constantly nil)))]
        (is (nil? (stop-of #(c/send-check! "a")))))
      (is (str/ends-with? (second (last (butlast @reqs))) "/backupvolumes"))
      (is (str/includes? (second (last @reqs)) "/log")))))

(deftest cleanup-flow
  (let [clock (atom (ms "2026-12-03T12:00:00Z"))
        st {:pod-start-ms (ms "2026-12-03T06:00:00Z")}]
    (testing "§10.2 片付け: 自分の物が見えれば消し、何も見えない状態が 11 分続いたら ok"
      (let [left (atom #{"boxp926-a"}) reqs (atom [])]
        (reset! clock (ms "2026-12-03T12:00:00Z"))
        (with-redefs [c/now-ms (fn [] @clock)
                      c/sleep-secs! (fn [s] (swap! clock + (* 1000 s)))
                      c/relay-quiet? (constantly true)
                      c/k8s (fn [method path & _]
                              (swap! reqs conj [method path])
                              (cond (= :delete method) (do (swap! left disj "boxp926-a") {:status 200})
                                    (str/ends-with? path "/volumes")
                                    {:status 200 :body {:items (for [n @left] {:metadata {:name n}})}}
                                    (str/includes? path "/persistentvolumes/") {:status 404}
                                    :else {:status 200 :body {:items []}}))]
          (let [r (c/cleanup! st)]
            (is (= "ok" (:cleanup r)))
            (is (some #(= [:delete "/apis/longhorn.io/v1beta2/namespaces/longhorn-system/volumes/boxp926-a"] %) @reqs))
            (is (>= (- @clock (ms "2026-12-03T12:01:00Z")) (* 660 1000)))))))
    (testing "一覧が 1 種類でも読めない間は ok にしない（期限で cleanup_remains）"
      (reset! clock (ms "2026-12-03T13:00:00Z"))
      (with-redefs [c/now-ms (fn [] @clock)
                    c/sleep-secs! (fn [s] (swap! clock + (* 1000 s)))
                    c/k8s (fn [_ path & _] (if (str/ends-with? path "/backups") {:status 503} {:status 200 :body {:items []}}))]
        (is (= "cleanup_remains" (:cleanup (c/cleanup! st))))))
    (testing "中継が落ち着かない間は backup・BackupVolume を消さず（Pod・volume は消す）、数える"
      (reset! clock (ms "2026-12-03T13:00:00Z"))
      (let [reqs (atom [])]
        (with-redefs [c/now-ms (fn [] @clock)
                      c/sleep-secs! (fn [s] (swap! clock + (* 1000 s)))
                      c/relay-quiet? (constantly false)
                      c/k8s (fn [method path & _]
                              (swap! reqs conj [method path])
                              (cond (= :delete method) {:status 200}
                                    (str/ends-with? path "/backups") {:status 200 :body {:items [{:metadata {:name "boxp926-a-bk"}}]}}
                                    (str/includes? path "/persistentvolumes/") {:status 404}
                                    :else {:status 200 :body {:items []}}))]
          (let [r (c/cleanup! st)]
            (is (= "cleanup_remains" (:cleanup r)))
            (is (pos? (:relay_held r)))
            (is (not-any? #(and (= :delete (first %)) (str/includes? (second %) "/backups/")) @reqs))))))))



(deftest relay-deletes-one-at-a-time
  ;; §10.4: 中継への削除は、自分の物を含め削除中（deletionTimestamp）が見える間は送らず、1 回の見直しで最大 1 つ。
  (let [clock (atom (ms "2026-12-03T12:00:00Z"))
        st {:pod-start-ms (ms "2026-12-03T06:00:00Z")}
        bv (fn [n vol & [ts]] {:metadata (cond-> {:name n} ts (assoc :deletionTimestamp ts))
                               :spec {:volumeName vol :backupTargetName "gdrive-test-891"}})
        relay-del? (fn [[m p]] (and (= :delete m) (or (str/includes? p "/backups/") (str/includes? p "/backupvolumes/"))))
        run (fn [world]
              (let [reqs (atom [])]
                (reset! clock (ms "2026-12-03T12:00:00Z"))
                (with-redefs [c/now-ms (fn [] @clock)
                              c/sleep-secs! (fn [s] (swap! clock + (* 1000 s)) (world :tick nil))
                              c/ready-relays (constantly ["rclone-s3-1"])
                              c/read-relay-log (constantly [])
                              c/k8s (fn [method path & _]
                                      (swap! reqs conj [method path])
                                      (or (world method path)
                                          (cond (= :delete method) {:status 200}
                                                (str/includes? path "/persistentvolumes/") {:status 404}
                                                :else {:status 200 :body {:items []}})))]
                  (assoc (c/cleanup! st) :reqs @reqs))))]
    (testing "自分の BackupVolume A が削除中、B が未削除 -> A が消えるまで B の DELETE を送らない"
      (let [ticks (atom 0)
            r (run (fn [m p]
                     (cond (= :tick m) (do (swap! ticks inc) nil)
                           (and (= :get m) (str/ends-with? p "/backupvolumes"))
                           {:status 200 :body {:items (if (< @ticks 3)
                                                        [(bv "boxp926-a-1" "boxp926-a" "t") (bv "boxp926-b-1" "boxp926-b")]
                                                        [])}})))
            dels (filter relay-del? (:reqs r))]
        (is (empty? dels) "A 削除中の 3 回の見直しでは B を送らず、その後 B は一覧から消えている")
        (is (pos? (:relay_held r)))))
    (testing "A が消えた後の見直しで B を送る"
      (let [ticks (atom 0) gone (atom #{})
            r (run (fn [m p]
                     (cond (= :tick m) (do (swap! ticks inc) nil)
                           (= :delete m) (do (swap! gone conj p) {:status 200})
                           (and (= :get m) (str/ends-with? p "/backupvolumes"))
                           {:status 200 :body {:items (cond-> []
                                                        (< @ticks 2) (conj (bv "boxp926-a-1" "boxp926-a" "t"))
                                                        (empty? @gone) (conj (bv "boxp926-b-1" "boxp926-b")))}})))
            dels (filter relay-del? (:reqs r))]
        (is (= 1 (count dels)))
        (is (str/ends-with? (second (first dels)) "/backupvolumes/boxp926-b-1"))
        (is (= "ok" (:cleanup r)))))
    (testing "自分の backup a・b・c -> 1 回目は a だけ、a が削除中の間は b を送らない"
      (let [ticks (atom 0) deleting (atom {})
            r (run (fn [m p]
                     (cond (= :tick m) (do (swap! ticks inc) nil)
                           (and (= :delete m) (str/includes? p "/backups/"))
                           (do (swap! deleting assoc (last (str/split p #"/")) @ticks) {:status 200})
                           (and (= :get m) (str/ends-with? p "/backups"))
                           {:status 200 :body {:items (for [n ["boxp926-a-bk" "boxp926-b-bk" "boxp926-c-bk"]
                                                            :let [t0 (@deleting n)]
                                                            :when (or (nil? t0) (< (- @ticks t0) 2))]
                                                        {:metadata (cond-> {:name n :labels {:backup-volume (str/replace n "-bk" "") :backup-target "gdrive-test-891"}}
                                                                     t0 (assoc :deletionTimestamp "t"))
                                                         :status {:state "Completed"}})}})))
            dels (vec (filter relay-del? (:reqs r)))]
        (is (= ["boxp926-a-bk" "boxp926-b-bk" "boxp926-c-bk"] (mapv #(last (str/split (second %) #"/")) dels)))
        (is (= 3 (count (distinct (map #(last (str/split (second %) #"/")) dels)))) "同じ物を 2 度送らない")
        (is (= "ok" (:cleanup r)))))))

(deftest deleting-backup-is-busy
  (testing "§10.3: 削除が始まった他者の Backup は Completed のままでも使用中"
    (let [b {:metadata {:name "backup-891" :deletionTimestamp "2026-12-03T11:00:00Z"
                        :labels {:backup-volume "boxp891-c1-src" :backup-target "gdrive-test-891"}}
             :status {:state "Completed"}}]
      (is (not (c/all-idle? (c/foreign-backups [b]))))
      (is (c/all-idle? (c/foreign-backups [(update b :metadata dissoc :deletionTimestamp)])))
      (is (not (c/all-idle? (c/foreign-backups [(update b :metadata update :labels dissoc :backup-target)])))))))

(deftest run-not-after
  (testing "§10.3: RUN_NOT_AFTER より後・無い・読めない時は開始しない"
    (is (c/run-allowed? (ms "2026-12-05T05:00:00Z") "2026-12-06T17:30:00Z"))
    (is (not (c/run-allowed? (ms "2026-12-07T05:00:00Z") "2026-12-06T17:30:00Z")))
    (is (not (c/run-allowed? (ms "2026-12-05T05:00:00Z") nil)))
    (is (not (c/run-allowed? (ms "2026-12-05T05:00:00Z") "")))
    (is (not (c/run-allowed? (ms "2026-12-05T05:00:00Z") "tomorrow")))
    (is (not (c/run-allowed? nil "2026-12-06T17:30:00Z"))))
  (testing "開始前確認は時刻切れなら最初に止まり、何も要求しない"
    (let [reqs (atom [])]
      (with-redefs [c/k8s (fn [& a] (swap! reqs conj a) {:status 503})
                    c/sleep-secs! (fn [_] (throw (ex-info "slept" {})))
                    c/run-not-after (constantly "2026-12-06T17:30:00Z")]
        (is (= "run_expired" (stop-of #(c/preflight! {:pod-start-ms (ms "2026-12-07T05:00:00Z")}))))
        (is (empty? @reqs))))))

(deftest manifests-do-not-start-on-their-own
  (let [rd (fn [p] (yaml/parse-string (slurp p)))
        dir "argoproj/longhorn-gdrive-test/compare/"
        kz (rd (str dir "kustomization.yaml"))
        job (rd (str dir "compare-job.yaml"))
        check (rd (str dir "check-job.yaml"))]
    (testing "§10.3: 比較 Job は確認 Job（12:07 UTC result=ok）の後に配備する"
      (is (some #{"compare-job.yaml"} (:resources kz)))
      (is (some #{"check-job.yaml"} (:resources kz))))
    (testing "比較 Job は確認 Job（wave 0）の後の wave 1"
      (is (= "1" (get-in job [:metadata :annotations :argocd.argoproj.io/sync-wave]))))
    (testing "終わった Job を TTL で消して作り直させない"
      (is (nil? (get-in job [:spec :ttlSecondsAfterFinished])))
      (is (nil? (get-in check [:spec :ttlSecondsAfterFinished]))))
    (testing "比較 Job は RUN_NOT_AFTER を持ち、読める時刻"
      (let [v (some #(when (= "RUN_NOT_AFTER" (:name %)) (:value %))
                    (:env (first (get-in job [:spec :template :spec :containers]))))]
        (is (some? v))
        (is (some? (try (java.time.Instant/parse v) (catch Exception _ nil))))))))
(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
