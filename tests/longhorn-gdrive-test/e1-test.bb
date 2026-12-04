#!/usr/bin/env bb
;; BOXP-983 E1: 16 MiB で中継の引数を ABA 比較する Job（argoproj/longhorn-gdrive-test/compare/scripts/e1.clj）。
;; 期待値は Obsidian Projects/longhorn-gdrive-test/relay-tuning-e1-BOXP-983.md の例から取る（実装からは取らない）。
;; 実クラスタ・Drive は呼ばない。
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[clj-yaml.core :as yaml])
(load-file "argoproj/longhorn-gdrive-test/compare/scripts/e1.clj")
(alias 'c 'compare)
(alias 'e 'e1)

(defn ms [iso] (.toEpochMilli (java.time.Instant/parse iso)))
(defn stop-of [f] (try (f) nil (catch clojure.lang.ExceptionInfo ex (:stop (ex-data ex)))))

(deftest profiles
  (testing "§2 プロファイルの判定の表"
    (is (= "current" (e/relay-profile "rclone serve s3 gd:x --addr :8080 --vfs-cache-mode off --dir-cache-time 30s --log-level DEBUG")))
    (is (= "tuned" (e/relay-profile "rclone serve s3 gd:x --addr :8080 --vfs-cache-mode off --dir-cache-time 24h --drive-chunk-size 32M --log-level DEBUG")))
    (is (= "other" (e/relay-profile "rclone serve s3 gd:x --dir-cache-time 24h --log-level DEBUG")))
    (is (= "other" (e/relay-profile "rclone serve s3 gd:x --dir-cache-time 30s --drive-chunk-size 32M")))
    (is (= "other" (e/relay-profile "")))))

(deftest verdict
  (testing "§3 判定の表"
    (is (= "incomplete" (c/verdict {:a 2.2 :b 3.0})))
    (is (= "unstable" (c/verdict {:a 2.2 :b 3.0 :c 1.5})))
    (is (= "adopt_bc" (c/verdict {:a 2.2 :b 3.0 :c 2.3})))
    (is (= "no_effect" (c/verdict {:a 2.2 :b 2.4 :c 2.3})))
    (is (= "split_b_c" (c/verdict {:a 2.2 :b 2.7 :c 2.3}))))
  (testing "§3 境界: ちょうど 1.3 倍は adopt_bc、ちょうど 1.1 倍は split_b_c"
    (is (= "adopt_bc" (c/verdict {:a 2.0 :b 2.6 :c 2.0})))
    (is (= "split_b_c" (c/verdict {:a 2.0 :b 2.2 :c 2.0})))))

(deftest trials-and-window
  (testing "§1: 3 本とも 16 MiB、a/c は current、b は tuned、名前は boxp926-{a,b,c}"
    (is (= [["a" "boxp926-a" "16777216" "current"] ["b" "boxp926-b" "16777216" "tuned"] ["c" "boxp926-c" "16777216" "current"]]
           (map (juxt :k :vol :block :profile) c/trials))))
  (testing "§4: Pod 作成 02:45〜20:45 UTC だけ開始（計測 3 時間が 23:45 に掛からない）"
    (is (c/schedule-clear? (ms "2026-12-04T02:45:00Z")))
    (is (c/schedule-clear? (ms "2026-12-03T20:45:00Z")))
    (is (not (c/schedule-clear? (ms "2026-12-03T20:46:00Z"))))
    (is (not (c/schedule-clear? (ms "2026-12-04T02:30:00Z"))))))

;; ---------------------------------------------------------------- 要求を模擬した待ち

(def clock (atom 0))
(def world (atom {}))
(defn relay-pod [name profile & [extra]]
  (merge {:metadata {:name name}
          :spec {:containers [{:name "rclone" :command ["sh" "-c"]
                               :args [(if (= "tuned" profile)
                                        "rclone serve s3 gd:x --dir-cache-time 24h --drive-chunk-size 32M"
                                        "rclone serve s3 gd:x --dir-cache-time 30s")]}]}
          :status {:phase "Running" :containerStatuses [{:ready true}]}}
         extra))

(defn fake-k8s [reqs]
  (fn [method path & [_]]
    (swap! reqs conj [method path])
    (let [{:keys [pods logs target-ok volumes]} @world]
      (cond
        (str/includes? path "/pods?labelSelector=") {:status 200 :body {:items (pods @clock)}}
        (re-find #"/pods/([^/]+)/log" path) (let [p (second (re-find #"/pods/([^/]+)/log" path))]
                                              (if-let [l (get logs p)] {:status 200 :raw (str (str/join "\n" l) "\n")} {:status 404}))
        (str/ends-with? path "/backuptargets/gdrive-test-891") {:status 200 :body {:status {:available (target-ok @clock)}}}
        (str/ends-with? path "/backuptargets/default") {:status 200 :body {:status {:available true}}}
        (str/ends-with? path "/backupvolumes") {:status 200 :body {:items []}}
        (str/ends-with? path "/volumes") {:status 200 :body {:items (or volumes [{:metadata {:name "pvc-1"} :status {:robustness "healthy"}}])}}
        (str/ends-with? path "longhorn-gdrive-test/pods") {:status 200 :body {:items []}}
        (str/ends-with? path "/backups") {:status 200 :body {:items []}}
        :else {:status 404}))))

(defn run-await [t]
  (let [reqs (atom [])]
    (with-redefs [c/k8s (fake-k8s reqs)
                  c/now-ms (fn [] @clock)
                  c/sleep-secs! (fn [s] (swap! clock + (* 1000 s)))
                  c/log (fn [& _])]
      (let [st {:pod-start-ms (ms "2026-12-04T03:00:00Z")}]
        [(stop-of #(e/await-relay! st t)) reqs]))))

(def t0 (ms "2026-12-04T03:30:00Z"))
(def old-line "2026-12-04T03:20:00Z DRIVE-ABOUT {\"free\":1}")
(def new-line "2026-12-04T03:41:00Z DRIVE-ABOUT {\"free\":1}")

(defn reset-state! []
  (reset! clock t0)
  (reset! c/relay {:pod "rclone-s3-old" :cursor old-line :lines ["x"] :trial-from 1})
  (reset! c/baseline {:healthy #{"pvc-1"} :foreign #{}}))

(deftest await-relay
  (testing "§2 試行 a: 今の中継が current -> 待たずに進み、監視は引き継ぐ"
    (reset-state!)
    (reset! world {:pods (fn [_] [(relay-pod "rclone-s3-old" "current")])
                   :logs {"rclone-s3-old" [old-line]} :target-ok (constantly true)})
    (let [[stop] (run-await {:k "a" :profile "current"})]
      (is (nil? stop))
      (is (= t0 @clock))
      (is (= {:pod "rclone-s3-old" :cursor old-line :lines ["x"] :trial-from 1} @c/relay))))
  (testing "§2 試行 b: 旧中継が消え、10 分後に tuned の新 Pod が Ready・target available -> 新 Pod の最後の行から監視し直す"
    (reset-state!)
    (reset! world {:pods (fn [now] (cond (< now (+ t0 300000)) [(relay-pod "rclone-s3-old" "current")]
                                         (< now (+ t0 600000)) []
                                         :else [(relay-pod "rclone-s3-new" "tuned")]))
                   :logs {"rclone-s3-new" [new-line]}
                   :target-ok (fn [now] (>= now (+ t0 660000)))})
    (let [[stop] (run-await {:k "b" :profile "tuned"})]
      (is (nil? stop))
      (is (<= (+ t0 660000) @clock (+ t0 700000)))
      (is (= {:pod "rclone-s3-new" :cursor new-line :lines [] :trial-from 0} @c/relay))))
  (testing "§2: Ready が 2 つ・プロファイル other・ログが空の間は進まず、90 分で relay_profile_timeout"
    (doseq [pods [[(relay-pod "rclone-s3-new" "tuned") (relay-pod "rclone-s3-x" "tuned")]
                  [(relay-pod "rclone-s3-new" "current")]]]
      (reset-state!)
      (reset! world {:pods (constantly pods) :logs {"rclone-s3-new" [new-line] "rclone-s3-x" [new-line]} :target-ok (constantly true)})
      (let [[stop] (run-await {:k "b" :profile "tuned"})]
        (is (= "b_relay_profile_timeout" stop))
        (is (<= (+ t0 5400000) @clock (+ t0 5430000)))))
    (reset-state!)
    (reset! world {:pods (constantly [(relay-pod "rclone-s3-new" "tuned")]) :logs {"rclone-s3-new" []} :target-ok (constantly true)})
    (is (= "b_relay_profile_timeout" (first (run-await {:k "b" :profile "tuned"})))))
  (testing "§2: 削除中の Pod は数えない"
    (reset-state!)
    (reset! world {:pods (constantly [(relay-pod "rclone-s3-new" "tuned" {:metadata {:name "rclone-s3-new" :deletionTimestamp "t"}})])
                   :logs {"rclone-s3-new" [new-line]} :target-ok (constantly true)})
    (is (= "b_relay_profile_timeout" (first (run-await {:k "b" :profile "tuned"})))))
  (testing "§2: 待つ間は中継の入替で止めず、本番の劣化では止める（60 秒ごと）"
    (reset-state!)
    (reset! world {:pods (constantly []) :logs {} :target-ok (constantly true)
                   :volumes [{:metadata {:name "pvc-1"} :status {:robustness "degraded"}}]})
    (let [[stop] (run-await {:k "c" :profile "current"})]
      (is (= "c_production_impact" stop))
      (is (<= (+ t0 60000) @clock (+ t0 75000)))))
  (testing "§2: 待ちの上限は計測の打ち切り（Pod 作成から 3 時間）より後にならない"
    (reset-state!)
    (reset! clock (ms "2026-12-04T05:30:00Z"))
    (reset! world {:pods (constantly []) :logs {} :target-ok (constantly true)})
    (let [[stop] (run-await {:k "c" :profile "current"})]
      (is (= "c_relay_profile_timeout" stop))
      (is (<= (ms "2026-12-04T06:00:00Z") @clock (ms "2026-12-04T06:00:30Z"))))))

(deftest manifests
  (let [rd (fn [p] (yaml/parse-string (slurp p)))
        dir "argoproj/longhorn-gdrive-test/compare/"
        kz (rd (str dir "kustomization.yaml"))
        job (rd (str dir "e1-job.yaml"))
        ctr (first (get-in job [:spec :template :spec :containers]))
        env (into {} (map (juxt :name :value) (:env ctr)))]
    (testing "§1: Job boxp983-e1-1 は e1.clj を動かし、compare.clj と同じ ConfigMap に入れる"
      (is (some #{"e1-job.yaml"} (:resources kz)))
      (is (= "boxp983-e1-1" (get-in job [:metadata :name])))
      (is (= ["bb" "/app/e1.clj"] (:command ctr)))
      (is (= #{"scripts/compare.clj" "scripts/e1.clj"}
             (set (:files (first (filter #(= "boxp983-e1-script" (:name %)) (:configMapGenerator kz))))))))
    (testing "§4: Pod の上限 5 時間（スクリプトの値と同じ）、TTL なし、再試行なし、RUN_NOT_AFTER は読める時刻"
      (is (= 18000 (get-in job [:spec :template :spec :activeDeadlineSeconds]) c/pod-deadline-secs))
      (is (nil? (get-in job [:spec :ttlSecondsAfterFinished])))
      (is (= 0 (get-in job [:spec :backoffLimit])))
      (is (some? (try (java.time.Instant/parse (get env "RUN_NOT_AFTER")) (catch Exception _ nil)))))
    (testing "比較 Job boxp926-compare-1（wave 1、同じ volume 名）の後の wave 2"
      (is (= "2" (get-in job [:metadata :annotations :argocd.argoproj.io/sync-wave])))
      (is (= "1" (get-in (rd (str dir "compare-job.yaml")) [:metadata :annotations :argocd.argoproj.io/sync-wave]))))
    (testing "隔離: SA block-compare・名前空間 boxp926-compare"
      (is (= "boxp926-compare" (get-in job [:metadata :namespace])))
      (is (= "block-compare" (get-in job [:spec :template :spec :serviceAccountName])))
      (is (= "boxp926-compare" (get-in job [:spec :template :metadata :labels :app])) "NetworkPolicy boxp926-compare-job の対象"))))

;; BOXP-988 E1d（e1d.clj は e1.clj の var を差し替えるので別プロセスで動かす。CI の workflow は変えない）。
(let [{:keys [fail error]} (run-tests)
      e1d (:exit (babashka.process/shell {:continue true} "bb tests/longhorn-gdrive-test/e1d-test.bb"))]
  (System/exit (if (and (zero? (+ fail error)) (zero? e1d)) 0 1)))
