#!/usr/bin/env bb
;; BOXP-891 §9.6 (Obsidian Projects/longhorn-gdrive-test/capacity-test-BOXP-891.md):
;; abort of the 2 MiB restore test (CD-06). Expected values come from the spec
;; examples; Kubernetes and Longhorn are mocked (no real cluster).
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str])
(load-file "argoproj/longhorn-gdrive-test/scripts/restore-abort.clj")
(alias 'ra 'restore-abort)
(alias 'ct 'capacity-test)

(def b1-url "s3://boxp891@us-east-1/?backup=backup-3ba3fd6b60ae433a&volume=boxp891-c1-src")
(def vol {:name "boxp891-c1-restore" :fromBackup b1-url :restoreRequired true
          :restoreStatus [{:progress 44 :isRestoring true}]})
(defn pod [phase & [deleting?]]
  {:metadata (cond-> {:name "restore-1-g9pwt"} deleting? (assoc :deletionTimestamp "2026-12-03T18:30:00Z"))
   :status {:phase phase}})

(deftest pure
  (testing "a terminating Pod (Running with deletionTimestamp) still counts; finished ones do not"
    (is (= 1 (count (ra/active-pods [(pod "Running" true)]))))
    (is (= 1 (count (ra/active-pods [(pod "Pending")]))))
    (is (= 0 (count (ra/active-pods [(pod "Succeeded") (pod "Failed")]))))
    (is (= 0 (count (ra/active-pods [])))))
  (testing "only the restore volume made from b1 is the target"
    (is (true? (ra/test-restore? vol)))
    (is (false? (ra/test-restore? (assoc vol :fromBackup "s3://boxp891@us-east-1/?backup=backup-xyz&volume=boxp891-c1-src"))))
    (is (false? (ra/test-restore? (assoc vol :fromBackup ""))))
    (is (false? (ra/test-restore? (dissoc vol :fromBackup))))
    (is (false? (ra/test-restore? (assoc vol :name "boxp891-c1-src")))))
  (testing "restore progress is the largest reported value, nil when unknown"
    (is (= 44 (ra/restore-progress vol)))
    (is (= 60 (ra/restore-progress {:restoreStatus [{:progress 44} {:progress 60}]})))
    (is (nil? (ra/restore-progress {})))))

(defn run-with
  "Mocked run. pods: fn of poll index -> k8s response; vols: fn of GET index -> Longhorn response;
   b1: backupListByVolume response. Returns [result calls]."
  [{:keys [pods vols b1]}]
  (let [clock (atom 0) pod-i (atom 0) vol-i (atom 0) calls (atom [])]
    (with-redefs [ct/now-ms (fn [] @clock)
                  ct/sleep! (fn [] (swap! clock + 15000))
                  ct/log (fn [& _] nil)
                  ct/k8s (fn [m path & _]
                           (swap! calls conj [:k8s m path])
                           (let [r (pods @pod-i)] (swap! pod-i inc) r))
                  ct/lh (fn [m path & _]
                          (swap! calls conj [:lh m path])
                          (cond
                            (and (= m :get) (str/starts-with? path "/v1/volumes/"))
                            (let [r (vols @vol-i)] (swap! vol-i inc) r)
                            (= m :delete) {:status 200 :body {}}
                            (str/includes? path "backupListByVolume") b1
                            :else {:status 500}))]
      [(ra/run!) @calls])))

(def no-pods (constantly {:status 200 :body {:items []}}))
(def b1-ok {:status 200 :body {:data [{:name "backup-3ba3fd6b60ae433a" :state "Completed"}]}})
(defn deletes [calls] (count (filter #(= :delete (second %)) calls)))
(defn vol-gets [calls] (count (filter #(and (= [:lh :get] (subvec % 0 2)) (str/starts-with? (nth % 2) "/v1/volumes/")) calls)))

(deftest flow
  (testing "spec example: Pod terminating -> wait; then delete; 404 on the 3rd read; b1 Completed -> ok"
    (let [[r calls] (run-with {:pods (fn [i] {:status 200 :body {:items (if (< i 2) [(pod "Running" true)] [])}})
                               :vols (fn [i] (if (< i 2) {:status 200 :body vol} {:status 404}))
                               :b1 b1-ok})]
      (is (= {:result "ok" :step "done" :restore_volume "deleted" :restore_progress 44 :b1_kept true} r))
      (is (= 1 (deletes calls)))
      (is (= "/v1/volumes/boxp891-c1-restore" (nth (first (filter #(= :delete (second %)) calls)) 2)))))
  (testing "already gone -> absent, no delete"
    (let [[r calls] (run-with {:pods no-pods :vols (constantly {:status 404}) :b1 b1-ok})]
      (is (= {:result "ok" :step "done" :restore_volume "absent" :b1_kept true} r))
      (is (= 0 (deletes calls)))))
  (testing "fromBackup of another backup -> not_test_restore, no delete"
    (let [[r calls] (run-with {:pods no-pods
                               :vols (constantly {:status 200 :body (assoc vol :fromBackup "s3://boxp891@us-east-1/?backup=backup-xyz&volume=boxp891-c1-src")})
                               :b1 b1-ok})]
      (is (= ["failed" "not_test_restore"] [(:result r) (:step r)]))
      (is (= 0 (deletes calls)))))
  (testing "restore-1 Pod still there after 15 minutes -> restore_job_active, the volume is not even read"
    (let [[r calls] (run-with {:pods (constantly {:status 200 :body {:items [(pod "Running")]}})
                               :vols (constantly {:status 200 :body vol}) :b1 b1-ok})]
      (is (= ["failed" "restore_job_active"] [(:result r) (:step r)]))
      (is (= 0 (deletes calls)))
      (is (= 0 (vol-gets calls)))))
  (testing "the Pod list cannot be read -> not taken as empty"
    (let [[r calls] (run-with {:pods (constantly {:status 403 :body nil}) :vols (constantly {:status 404}) :b1 b1-ok})]
      (is (= "restore_job_active" (:step r)))
      (is (= 0 (vol-gets calls)))))
  (testing "the volume cannot be read (500) for 15 minutes -> volume_read, no delete"
    (let [[r calls] (run-with {:pods no-pods :vols (constantly {:status 500}) :b1 b1-ok})]
      (is (= "volume_read" (:step r)))
      (is (= 0 (deletes calls)))))
  (testing "still there 15 minutes after the delete -> volume_delete"
    (let [[r _] (run-with {:pods no-pods :vols (constantly {:status 200 :body vol}) :b1 b1-ok})]
      (is (= ["failed" "volume_delete"] [(:result r) (:step r)]))))
  (testing "b1 not Completed or unreadable -> b1_check (b1 itself is never deleted)"
    (doseq [b [{:status 200 :body {:data [{:name "backup-3ba3fd6b60ae433a" :state "Error"}]}}
               {:status 200 :body {:data []}}
               {:status 500}]]
      (let [[r calls] (run-with {:pods no-pods :vols (constantly {:status 404}) :b1 b}) ]
        (is (= ["failed" "b1_check" false] [(:result r) (:step r) (:b1_kept r)]))
        (is (every? #(not (str/includes? (nth % 2) "backupDelete")) calls))))))

(deftest manifests
  (let [value (fn [f k] (second (re-find (re-pattern (str "(?m)^  " k ": (\\S+)$"))
                                         (slurp (str "argoproj/longhorn-gdrive-test/" f)))))]
    (testing "CD-06: restore-1 stays suspended and the periodic sync is back to 10m0s"
      (is (= ["true" "10m0s"]
             [(value "restore-test-job.yaml" "suspend") (value "target/backup-target.yaml" "pollInterval")])))
    (testing "the abort Job is deployed with the existing SA and test label, run once"
      (let [y (slurp "argoproj/longhorn-gdrive-test/restore-abort-job.yaml")]
        (is (str/includes? y "name: restore-abort-1"))
        (is (str/includes? y "serviceAccountName: capacity-test"))
        (is (str/includes? y "app: boxp891-capacity-test"))
        (is (str/includes? y "backoffLimit: 0"))
        (is (str/includes? (slurp "argoproj/longhorn-gdrive-test/kustomization.yaml") "restore-abort-job.yaml"))))))

;; BOXP-988 TD-01: 検証専用 volume boxp891-c1-src の削除 Job（模擬 Kubernetes・模擬 Longhorn）。
;; 別プロセスで動かす（CI の workflow は変えない。e1-test.bb → e1d-test.bb と同じ形）。
(let [{:keys [fail error]} (run-tests)
      c1 (:exit (babashka.process/shell {:continue true} "bb tests/longhorn-gdrive-test/c1-src-delete-test.bb"))
      c1r (:exit (babashka.process/shell {:continue true} "bb tests/longhorn-gdrive-test/c1-src-release-test.bb"))]
  (System/exit (if (and (zero? (+ fail error)) (zero? c1) (zero? c1r)) 0 1)))
