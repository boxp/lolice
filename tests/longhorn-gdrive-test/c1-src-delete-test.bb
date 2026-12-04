#!/usr/bin/env bb
;; BOXP-988 TD-01 (Obsidian Projects/longhorn-gdrive-test/codex-workspace-drive-fit-BOXP-988.md §8):
;; delete only the test volume boxp891-c1-src. Expected values come from the spec
;; examples; Kubernetes and Longhorn are mocked (no real cluster).
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str])
(load-file "argoproj/longhorn-gdrive-test/scripts/c1-src-delete.clj")
(alias 'cd 'c1-src-delete)
(alias 'ct 'capacity-test)

(def vol {:name "boxp891-c1-src" :state "detached"
          :kubernetesStatus {:namespace "longhorn-gdrive-test" :pvcName "boxp891-c1-src" :pvName "boxp891-c1-src"
                             :workloadsStatus [{:podName "boxp891-c1-write-1" :podStatus "Succeeded"}]}})

(defn pod [nm phase & [claim deleting?]]
  {:metadata (cond-> {:name nm} deleting? (assoc :deletionTimestamp "2026-12-04T05:00:00Z"))
   :spec {:volumes (if claim [{:name "data" :persistentVolumeClaim {:claimName claim}}] [{:name "tmp" :emptyDir {}}])}
   :status {:phase phase}})

(def normal-pods [(pod "boxp891-c1-write-1" "Succeeded" "boxp891-c1-src")
                  (pod "rclone-s3-7cf9d87fc4-r48hs" "Running")
                  (pod "consent-76bfc4f969-wn6tq" "Running")])

(deftest pure
  (testing "a non-finished Pod using the PVC is a user; finished ones and other Pods are not"
    (is (empty? (cd/pvc-users normal-pods)))
    (is (= 1 (count (cd/pvc-users [(pod "x" "Running" "boxp891-c1-src")]))))
    (is (= 1 (count (cd/pvc-users [(pod "x" "Running" "boxp891-c1-src" true)]))))
    (is (= 1 (count (cd/pvc-users [(pod "x" "Pending" "boxp891-c1-src")]))))
    (is (empty? (cd/pvc-users [(pod "x" "Running" "boxp926-a")]))))
  (testing "volume check"
    (is (nil? (cd/volume-problem vol)))
    (is (= "not_test_volume" (cd/volume-problem (assoc vol :name "codex-workspace-home"))))
    (is (= "not_test_volume" (cd/volume-problem (assoc-in vol [:kubernetesStatus :namespace] "codex-workspace"))))
    (is (= "not_test_volume" (cd/volume-problem (assoc-in vol [:kubernetesStatus :pvcName] "other"))))
    (is (= "not_test_volume" (cd/volume-problem (dissoc vol :kubernetesStatus))))
    (is (= "attached" (cd/volume-problem (assoc vol :state "attached"))))
    (is (= "in_use" (cd/volume-problem (assoc-in vol [:kubernetesStatus :workloadsStatus] [{:podName "p" :podStatus "Running"}]))))))

(defn run-with
  "pods: k8s pod-list response; vols: fn of GET index -> Longhorn response;
   pvcs: fn of GET index -> k8s response; b1: fn of call index -> response."
  [{:keys [pods vols pvcs b1]}]
  (let [clock (atom 0) vi (atom 0) pi (atom 0) bi (atom 0) calls (atom [])]
    (with-redefs [ct/now-ms (fn [] @clock)
                  ct/sleep! (fn [] (swap! clock + 15000))
                  ct/log (fn [& _] nil)
                  ct/k8s (fn [m path & _]
                           (swap! calls conj [:k8s m path])
                           (if (str/includes? path "/persistentvolumeclaims/")
                             (let [r (pvcs @pi)] (swap! pi inc) r)
                             pods))
                  ct/lh (fn [m path & _]
                          (swap! calls conj [:lh m path])
                          (cond
                            (and (= m :get) (str/starts-with? path "/v1/volumes/")) (let [r (vols @vi)] (swap! vi inc) r)
                            (= m :delete) {:status 200 :body {}}
                            (str/includes? path "backupListByVolume") (let [r (b1 @bi)] (swap! bi inc) r)
                            :else {:status 500}))]
      [(cd/run!) @calls])))

(def pods-ok {:status 200 :body {:items normal-pods}})
(def b1-ok (constantly {:status 200 :body {:data [{:name "backup-3ba3fd6b60ae433a" :state "Completed"}]}}))
(def gone (constantly {:status 404}))
(defn deletes [calls] (filter #(= :delete (second %)) calls))

(deftest flow
  (testing "spec example: detached, write-1 Succeeded, b1 Completed -> delete; 404 on 2nd read; PVC 404 -> ok"
    (let [[r calls] (run-with {:pods pods-ok
                               :vols (fn [i] (if (< i 1) {:status 200 :body vol} {:status 404}))
                               :pvcs gone :b1 b1-ok})]
      (is (= {:result "ok" :step "done" :volume "deleted" :pvc "absent" :b1_kept true} r))
      (is (= [[:lh :delete "/v1/volumes/boxp891-c1-src"]] (vec (deletes calls))))))
  (testing "a Running Pod uses the PVC -> in_use, no delete"
    (let [[r calls] (run-with {:pods {:status 200 :body {:items (conj normal-pods (pod "y" "Running" "boxp891-c1-src"))}}
                               :vols (constantly {:status 200 :body vol}) :pvcs gone :b1 b1-ok})]
      (is (= ["failed" "in_use"] [(:result r) (:step r)]))
      (is (empty? (deletes calls)))))
  (testing "the Pod list cannot be read -> pods_read, no delete"
    (let [[r calls] (run-with {:pods {:status 403 :body nil} :vols (constantly {:status 200 :body vol}) :pvcs gone :b1 b1-ok})]
      (is (= "pods_read" (:step r)))
      (is (empty? (deletes calls)))))
  (testing "volume attached -> attached, no delete"
    (let [[r calls] (run-with {:pods pods-ok :vols (constantly {:status 200 :body (assoc vol :state "attached")}) :pvcs gone :b1 b1-ok})]
      (is (= "attached" (:step r)))
      (is (empty? (deletes calls)))))
  (testing "already gone -> absent, no delete"
    (let [[r calls] (run-with {:pods pods-ok :vols gone :pvcs gone :b1 b1-ok})]
      (is (= {:result "ok" :step "done" :volume "absent" :pvc "absent" :b1_kept true} r))
      (is (empty? (deletes calls)))))
  (testing "b1 Error before delete -> b1_check, no delete, no backupDelete"
    (let [[r calls] (run-with {:pods pods-ok :vols (constantly {:status 200 :body vol}) :pvcs gone
                               :b1 (constantly {:status 200 :body {:data [{:name "backup-3ba3fd6b60ae433a" :state "Error"}]}})})]
      (is (= ["failed" "b1_check"] [(:result r) (:step r)]))
      (is (empty? (deletes calls)))
      (is (every? #(not (str/includes? (nth % 2) "backupDelete")) calls))))
  (testing "volume unreadable for 15 minutes -> volume_read, no delete"
    (let [[r calls] (run-with {:pods pods-ok :vols (constantly {:status 500}) :pvcs gone :b1 b1-ok})]
      (is (= "volume_read" (:step r)))
      (is (empty? (deletes calls)))))
  (testing "still there 15 minutes after delete -> volume_delete"
    (let [[r calls] (run-with {:pods pods-ok :vols (constantly {:status 200 :body vol}) :pvcs gone :b1 b1-ok})]
      (is (= "volume_delete" (:step r)))
      (is (= 1 (count (deletes calls))))))
  (testing "PVC still there after 15 minutes -> pvc_left"
    (let [[r _] (run-with {:pods pods-ok :vols (fn [i] (if (< i 1) {:status 200 :body vol} {:status 404}))
                           :pvcs (constantly {:status 200 :body {}}) :b1 b1-ok})]
      (is (= ["failed" "pvc_left" "deleted"] [(:result r) (:step r) (:volume r)]))))
  (testing "b1 gone after delete -> b1_check with b1_kept false"
    (let [[r _] (run-with {:pods pods-ok :vols (fn [i] (if (< i 1) {:status 200 :body vol} {:status 404}))
                           :pvcs gone
                           :b1 (fn [i] (if (zero? i) (b1-ok) {:status 200 :body {:data []}}))})]
      (is (= ["failed" "b1_check" false] [(:result r) (:step r) (:b1_kept r)])))))

(deftest manifests
  (let [y (slurp "argoproj/longhorn-gdrive-test/c1-src-delete-job.yaml")
        k (slurp "argoproj/longhorn-gdrive-test/kustomization.yaml")]
    (testing "one-shot Job with the existing SA and test label, no new RBAC"
      (is (str/includes? y "name: c1-src-delete-1"))
      (is (str/includes? y "serviceAccountName: capacity-test"))
      (is (str/includes? y "app: boxp891-capacity-test"))
      (is (str/includes? y "backoffLimit: 0"))
      (is (not (str/includes? y "kind: Role")))
      (is (str/includes? k "c1-src-delete-job.yaml"))
      (is (str/includes? k "scripts/c1-src-delete.clj")))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
