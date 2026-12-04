#!/usr/bin/env bb
;; BOXP-988 TD-01 §8.1 (Obsidian Projects/longhorn-gdrive-test/codex-workspace-drive-fit-BOXP-988.md):
;; after the volume is gone, delete the finished write Pod that keeps PVC boxp891-c1-src
;; (pvc-protection). Expected values come from the spec examples; Kubernetes and
;; Longhorn are mocked (no real cluster).
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str])
(load-file "argoproj/longhorn-gdrive-test/scripts/c1-src-release.clj")
(alias 'cr 'c1-src-release)
(alias 'ct 'capacity-test)

(defn pod [nm phase & [claim]]
  {:metadata {:name nm}
   :spec {:volumes (if claim [{:name "data" :persistentVolumeClaim {:claimName claim}}] [{:name "tmp" :emptyDir {}}])}
   :status {:phase phase}})

(def write-1 (pod "boxp891-c1-write-1" "Succeeded" "boxp891-c1-src"))
(def others [(pod "rclone-s3-7cf9d87fc4-r48hs" "Running") (pod "c1-src-delete-2-abcde" "Running")])

(deftest pure
  (testing "finished Pods using the PVC"
    (is (= ["boxp891-c1-write-1"] (map #(get-in % [:metadata :name]) (cr/finished-users (conj others write-1)))))
    (is (empty? (cr/finished-users others)))
    (is (empty? (cr/finished-users [(pod "x" "Running" "boxp891-c1-src")]))))
  (testing "pod problem"
    (is (nil? (cr/pod-problem (conj others write-1))))
    (is (nil? (cr/pod-problem others)))
    (is (= "in_use" (cr/pod-problem (conj others write-1 (pod "y" "Running" "boxp891-c1-src")))))
    (is (= "unexpected_pod" (cr/pod-problem (conj others (pod "x" "Succeeded" "boxp891-c1-src")))))))

(defn run-with
  "pods: k8s pod-list response; vol: Longhorn GET response; pvcs: fn of GET index -> k8s response;
   b1: fn of call index -> response."
  [{:keys [pods vol pvcs b1]}]
  (let [clock (atom 0) pi (atom 0) bi (atom 0) calls (atom [])]
    (with-redefs [ct/now-ms (fn [] @clock)
                  ct/sleep! (fn [] (swap! clock + 15000))
                  ct/log (fn [& _] nil)
                  ct/k8s (fn [m path & _]
                           (swap! calls conj [:k8s m path])
                           (cond
                             (= m :delete) {:status 200 :body {}}
                             (str/includes? path "/persistentvolumeclaims/") (let [r (pvcs @pi)] (swap! pi inc) r)
                             :else pods))
                  ct/lh (fn [m path & _]
                          (swap! calls conj [:lh m path])
                          (cond
                            (and (= m :get) (str/starts-with? path "/v1/volumes/")) vol
                            (str/includes? path "backupListByVolume") (let [r (b1 @bi)] (swap! bi inc) r)
                            :else {:status 500}))]
      [(cr/run!) @calls])))

(def b1-ok (constantly {:status 200 :body {:data [{:name "backup-3ba3fd6b60ae433a" :state "Completed"}]}}))
(def gone (constantly {:status 404}))
(def v404 {:status 404})
(defn deletes [calls] (filter #(= :delete (second %)) calls))
(defn pods [& ps] {:status 200 :body {:items (vec ps)}})

(deftest flow
  (testing "spec example: write-1 Succeeded, volume 404, PVC 404 after the Pod delete, b1 Completed -> ok, 1 delete"
    (let [[r calls] (run-with {:pods (apply pods write-1 others) :vol v404
                               :pvcs (fn [i] (if (zero? i) {:status 200 :body {}} {:status 404})) :b1 b1-ok})]
      (is (= {:result "ok" :step "done" :pods_deleted 1 :pvc "absent" :b1_kept true} r))
      (is (= [[:k8s :delete "/api/v1/namespaces/longhorn-gdrive-test/pods/boxp891-c1-write-1"]] (vec (deletes calls))))))
  (testing "write-1 already gone, PVC 404 -> ok, 0 deletes"
    (let [[r calls] (run-with {:pods (apply pods others) :vol v404 :pvcs gone :b1 b1-ok})]
      (is (= {:result "ok" :step "done" :pods_deleted 0 :pvc "absent" :b1_kept true} r))
      (is (empty? (deletes calls)))))
  (testing "a Running Pod uses the PVC -> in_use, no delete"
    (let [[r calls] (run-with {:pods (apply pods write-1 (pod "y" "Running" "boxp891-c1-src") others) :vol v404 :pvcs gone :b1 b1-ok})]
      (is (= ["failed" "in_use"] [(:result r) (:step r)]))
      (is (empty? (deletes calls)))))
  (testing "another finished Pod x uses the PVC -> unexpected_pod, no delete"
    (let [[r calls] (run-with {:pods (apply pods write-1 (pod "x" "Succeeded" "boxp891-c1-src") others) :vol v404 :pvcs gone :b1 b1-ok})]
      (is (= ["failed" "unexpected_pod"] [(:result r) (:step r)]))
      (is (empty? (deletes calls)))))
  (testing "the Pod list cannot be read -> pods_read, no delete"
    (let [[r calls] (run-with {:pods {:status 403 :body nil} :vol v404 :pvcs gone :b1 b1-ok})]
      (is (= "pods_read" (:step r)))
      (is (empty? (deletes calls)))))
  (testing "volume still 200 -> volume_present, no delete"
    (let [[r calls] (run-with {:pods (apply pods write-1 others) :vol {:status 200 :body {:name "boxp891-c1-src"}} :pvcs gone :b1 b1-ok})]
      (is (= ["failed" "volume_present"] [(:result r) (:step r)]))
      (is (empty? (deletes calls)))))
  (testing "volume unreadable -> volume_present, no delete"
    (let [[r calls] (run-with {:pods (apply pods write-1 others) :vol {:status 500} :pvcs gone :b1 b1-ok})]
      (is (= "volume_present" (:step r)))
      (is (empty? (deletes calls)))))
  (testing "PVC still there after 15 minutes -> pvc_left"
    (let [[r _] (run-with {:pods (apply pods write-1 others) :vol v404 :pvcs (constantly {:status 200 :body {}}) :b1 b1-ok})]
      (is (= ["failed" "pvc_left" 1] [(:result r) (:step r) (:pods_deleted r)]))))
  (testing "b1 not Completed at the end -> b1_check with b1_kept false, never backupDelete"
    (let [[r calls] (run-with {:pods (apply pods write-1 others) :vol v404 :pvcs gone :b1 (constantly {:status 200 :body {:data []}})})]
      (is (= ["failed" "b1_check" false] [(:result r) (:step r) (:b1_kept r)]))
      (is (every? #(not (str/includes? (nth % 2) "backupDelete")) calls)))))

(deftest manifests
  (let [y (slurp "argoproj/longhorn-gdrive-test/c1-src-delete-job.yaml")
        k (slurp "argoproj/longhorn-gdrive-test/kustomization.yaml")]
    (testing "Job 2 with the existing SA and test label, no new RBAC, Job 1 kept as is"
      (is (str/includes? y "name: c1-src-delete-1"))
      (is (str/includes? y "name: c1-src-delete-2"))
      (is (str/includes? y "c1-src-release.clj"))
      (is (str/includes? y "longhorn-gdrive-c1-src-release-script"))
      (is (not (str/includes? y "kind: Role")))
      (is (str/includes? k "name: longhorn-gdrive-c1-src-release-script"))
      (is (str/includes? k "scripts/c1-src-release.clj")))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
