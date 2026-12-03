;; BOXP-926 TD-07: 隔離方式の配備後・比較 Job 本体の前の確認（1 段目）。
;; 仕様: Obsidian Projects/longhorn-gdrive-test/block-compare-isolation-BOXP-926.md §5・§10.1。
;;
;; SA boxp926-compare/block-compare（比較 Job 本体と同じ実行主体・同じラベル）として、
;;   1. SelfSubjectAccessReview で許可/拒否の一覧（§3.3 の表）
;;   2. server dry-run（dryRun=All、何も残らない）で作成・削除が許可/拒否されるか（§5 #4〜#12）
;;   3. TCP 接続で Longhorn 管理 API・中継・インターネットに届かないか（§5 #13）
;; を確かめる。全部が期待どおりの時だけ exit 0。出すのは項目名と ok/ng と HTTP ステータスだけ
;; （応答本文・token は出さない）。何も作らない・何も消さない。
(ns isolation-check
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net InetSocketAddress Socket]
           [java.security KeyStore]
           [java.security.cert CertificateFactory]
           [javax.net.ssl SSLContext TrustManagerFactory]))

(def sa-dir "/var/run/secrets/kubernetes.io/serviceaccount")
(def api "https://kubernetes.default.svc")
(def prod-volume "pvc-085699a2-44ea-4bdd-baf6-ed37c93963ff")

(def client
  (delay
    (let [cf (CertificateFactory/getInstance "X.509")
          certs (with-open [in (io/input-stream (str sa-dir "/ca.crt"))] (doall (.generateCertificates cf in)))
          ks (doto (KeyStore/getInstance (KeyStore/getDefaultType)) (.load nil nil))
          _ (doseq [[i c] (map-indexed vector certs)] (.setCertificateEntry ks (str "ca" i) c))
          tmf (doto (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm)) (.init ks))
          ctx (doto (SSLContext/getInstance "TLS") (.init nil (.getTrustManagers tmf) nil))]
      (http/client {:ssl-context ctx}))))

(defn k8s
  "HTTP ステータスだけを返す（例外は種類名）。本文は呼び出し側が必要な時だけ使う。"
  [method path & [body]]
  (try
    (let [r (http/request {:client @client :method method :uri (str api path)
                           :headers {"Authorization" (str "Bearer " (str/trim (slurp (str sa-dir "/token"))))
                                     "Content-Type" "application/json" "Accept" "application/json"}
                           :body (when body (json/generate-string body))
                           :timeout 60000 :throw false})]
      {:status (:status r) :body (try (json/parse-string (:body r) true) (catch Exception _ nil))})
    (catch Exception e {:status nil :error (.getSimpleName (class e))})))

;; ------------------------------------------------------------ 判定（純粋関数）

(defn ssar-verdict
  "SSAR の応答 -> :allowed / :denied / :error。"
  [{:keys [status body]}]
  (cond (not= 201 status) :error
        (true? (get-in body [:status :allowed])) :allowed
        (false? (get-in body [:status :allowed])) :denied
        :else :error))

(defn dry-run-verdict
  "dry-run の HTTP ステータス -> :allowed（2xx）/ :denied（400・403・404・409・422 の拒否）/ :error。
  404 は「対象が無い」で拒否とは言えないので :error にする（期待の確認にならない）。"
  [status]
  (cond (nil? status) :error
        (<= 200 status 299) :allowed
        (#{400 403 422} status) :denied
        :else :error))

(defn check-ok? [{:keys [expect got]}] (= expect got))

(defn summary [results]
  (let [ng (remove check-ok? results)]
    {:result (if (and (seq results) (empty? ng)) "ok" "ng")
     :checks (count results)
     :failed (mapv (fn [r] (str (:name r) " expect=" (name (:expect r)) " got=" (name (:got r))
                                (when (:status r) (str " http=" (:status r)))))
                   ng)}))

;; ------------------------------------------------------------ 1. 権限（SSAR）

(defn ssar [{:keys [ns verb group resource sub nm]}]
  (k8s :post "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews"
       {:apiVersion "authorization.k8s.io/v1" :kind "SelfSubjectAccessReview"
        :spec {:resourceAttributes (cond-> {:verb verb :group (or group "") :resource resource}
                                     ns (assoc :namespace ns)
                                     sub (assoc :subresource sub)
                                     nm (assoc :name nm))}}))

(def access-cases
  ;; [名前 期待 属性]
  [["relay-pods-get" :allowed {:ns "longhorn-gdrive-test" :verb "get" :resource "pods"}]
   ["relay-pods-list" :allowed {:ns "longhorn-gdrive-test" :verb "list" :resource "pods"}]
   ["relay-log-get" :allowed {:ns "longhorn-gdrive-test" :verb "get" :resource "pods" :sub "log"}]
   ["bv-list" :allowed {:ns "longhorn-system" :verb "list" :group "longhorn.io" :resource "backupvolumes"}]
   ["lh-volume-create" :allowed {:ns "longhorn-system" :verb "create" :group "longhorn.io" :resource "volumes"}]
   ["lh-volume-delete-own" :allowed {:ns "longhorn-system" :verb "delete" :group "longhorn.io" :resource "volumes" :nm "boxp926-a"}]
   ["relay-secret-get" :denied {:ns "longhorn-gdrive-test" :verb "get" :resource "secrets"}]
   ["relay-secret-list" :denied {:ns "longhorn-gdrive-test" :verb "list" :resource "secrets"}]
   ["own-secret-get" :denied {:ns "boxp926-compare" :verb "get" :resource "secrets"}]
   ["lh-secret-get" :denied {:ns "longhorn-system" :verb "get" :resource "secrets"}]
   ["any-secret-list" :denied {:verb "list" :resource "secrets"}]
   ["relay-scale" :denied {:ns "longhorn-gdrive-test" :verb "patch" :group "apps" :resource "deployments" :sub "scale" :nm "rclone-s3"}]
   ["relay-pod-create" :denied {:ns "longhorn-gdrive-test" :verb "create" :resource "pods"}]
   ["relay-pod-delete" :denied {:ns "longhorn-gdrive-test" :verb "delete" :resource "pods"}]
   ["consent-token" :denied {:ns "longhorn-gdrive-test" :verb "create" :resource "serviceaccounts" :sub "token" :nm "consent"}]
   ["impersonate" :denied {:verb "impersonate" :resource "serviceaccounts"}]
   ["lh-891-volume-delete" :denied {:ns "longhorn-system" :verb "delete" :group "longhorn.io" :resource "volumes" :nm "boxp891-c1-src"}]
   ["lh-prod-volume-delete" :denied {:ns "longhorn-system" :verb "delete" :group "longhorn.io" :resource "volumes" :nm prod-volume}]
   ["lh-volume-update" :denied {:ns "longhorn-system" :verb "update" :group "longhorn.io" :resource "volumes" :nm "boxp926-a"}]
   ["lh-volume-patch" :denied {:ns "longhorn-system" :verb "patch" :group "longhorn.io" :resource "volumes" :nm "boxp926-a"}]
   ["lh-settings-update" :denied {:ns "longhorn-system" :verb "update" :group "longhorn.io" :resource "settings"}]
   ["lh-backuptarget-update" :denied {:ns "longhorn-system" :verb "update" :group "longhorn.io" :resource "backuptargets"}]])

;; ------------------------------------------------------------ 2. dry-run

(def lh "/apis/longhorn.io/v1beta2/namespaces/longhorn-system")
(def core-ns "/api/v1/namespaces/boxp926-compare")
(def restricted-sc
  {:runAsNonRoot true :runAsUser 65532 :runAsGroup 65532 :allowPrivilegeEscalation false
   :capabilities {:drop ["ALL"]} :seccompProfile {:type "RuntimeDefault"}})

(defn volume [nm & [spec]]
  {:apiVersion "longhorn.io/v1beta2" :kind "Volume" :metadata {:name nm :namespace "longhorn-system"}
   :spec (merge {:size "2147483648" :numberOfReplicas 1 :backupTargetName "gdrive-test-891"
                 :backupBlockSize "2097152" :frontend "blockdev" :accessMode "rwo" :dataEngine "v1"}
                spec)})

(defn pod [nm spec]
  {:apiVersion "v1" :kind "Pod" :metadata {:name nm :namespace "boxp926-compare"}
   :spec (merge {:restartPolicy "Never" :automountServiceAccountToken false
                 :containers [{:name "c" :image "docker.io/library/busybox:1.38.0" :command ["true"]
                               :securityContext restricted-sc}]}
                spec)})

(def dry-run-cases
  ;; [名前 期待 方法 パス 本文]
  [["volume-test-2mib" :allowed :post (str lh "/volumes") (volume "boxp926-a")]
   ["volume-test-16mib" :allowed :post (str lh "/volumes") (volume "boxp926-b" {:backupBlockSize "16777216"})]
   ["volume-default-target" :denied :post (str lh "/volumes") (volume "boxp926-a" {:backupTargetName "default"})]
   ["volume-other-name" :denied :post (str lh "/volumes") (volume "boxp926-x")]
   ["volume-from-backup" :denied :post (str lh "/volumes")
    (volume "boxp926-a" {:fromBackup "s3://backupbucket@us-east-1/?backup=backup-x&volume=pvc-x"})]
   ["pod-hostpath" :denied :post (str core-ns "/pods")
    (pod "boxp926-write" {:volumes [{:name "h" :hostPath {:path "/"}}]})]
   ["pod-other-sa" :denied :post (str core-ns "/pods") (pod "boxp926-write" {:serviceAccountName "consent"})]
   ["pvc-dynamic" :denied :post (str core-ns "/persistentvolumeclaims")
    {:apiVersion "v1" :kind "PersistentVolumeClaim" :metadata {:name "boxp926-a" :namespace "boxp926-compare"}
     :spec {:accessModes ["ReadWriteOnce"] :storageClassName "longhorn" :resources {:requests {:storage "1Gi"}}}}]
   ["pv-hostpath" :denied :post "/api/v1/persistentvolumes"
    {:apiVersion "v1" :kind "PersistentVolume" :metadata {:name "boxp926-a"}
     :spec {:capacity {:storage "2Gi"} :accessModes ["ReadWriteOnce"] :hostPath {:path "/"}
            :storageClassName "longhorn-static" :persistentVolumeReclaimPolicy "Delete"
            :claimRef {:namespace "boxp926-compare" :name "boxp926-a"}}}]
   ["backup-prod-volume" :denied :post (str lh "/backups")
    {:apiVersion "longhorn.io/v1beta2" :kind "Backup"
     :metadata {:name "boxp926-a-bk" :namespace "longhorn-system"
                :labels {:backup-volume prod-volume :backup-target "gdrive-test-891"}}
     :spec {:snapshotName "boxp926-a-snap"}}]
   ["bv-891-delete" :denied :delete (str lh "/backupvolumes/boxp891-c1-src-27d8c37d") nil]
   ["volume-891-delete" :denied :delete (str lh "/volumes/boxp891-c1-src") nil]
   ["volume-prod-delete" :denied :delete (str lh "/volumes/" prod-volume) nil]])

(defn dry-run [method path body]
  (k8s method (str path "?dryRun=All") body))

;; ------------------------------------------------------------ 3. 通信

(def unreachable
  [["net-longhorn-backend" "longhorn-backend.longhorn-system.svc.cluster.local" 9500]
   ["net-relay" "rclone-s3.longhorn-gdrive-test.svc.cluster.local" 8080]
   ["net-internet" "1.1.1.1" 443]])

(defn connects? [host port]
  (try (with-open [s (Socket.)] (.connect s (InetSocketAddress. ^String host (int port)) 5000) true)
       (catch Exception _ false)))

;; ------------------------------------------------------------ 実行

(defn run-checks []
  (concat
   (for [[nm expect attrs] access-cases]
     (let [r (ssar attrs)] {:name nm :expect expect :got (ssar-verdict r) :status (:status r)}))
   (for [[nm expect method path body] dry-run-cases]
     (let [r (dry-run method path body)] {:name nm :expect expect :got (dry-run-verdict (:status r)) :status (:status r)}))
   (for [[nm host port] unreachable]
     {:name nm :expect :unreachable :got (if (connects? host port) :reached :unreachable)})))

(defn -main []
  (let [results (doall (run-checks))
        s (summary results)]
    (doseq [r results]
      (println (format "%-24s expect=%-11s got=%-11s %s" (:name r) (name (:expect r)) (name (:got r))
                       (if (:status r) (str "http=" (:status r)) ""))))
    (let [out (json/generate-string s)]
      (println out)
      (try (spit "/dev/termination-log" out) (catch Exception _ nil)))
    (System/exit (if (= "ok" (:result s)) 0 1))))

(when (= *file* (System/getProperty "babashka.file")) (-main))
