;; BOXP-1078 方式 B1（CD-09）: 日次 Drive バックアップ Job に「本番 PVC を本体に譲れ」を知らせる見張り役。
;; 仕様: Obsidian Projects/codex-drive-backup/spec.md §3-6b（設計の元: early-yield-design-BOXP-1088）。
;;
;; - 秘密は持たない（Drive 認証・restic 鍵・中継パスワードなし）。SA トークンで ns codex-workspace の
;;   pods を List→Watch するだけ（Role は pods get/list/watch のみ）。Watch が切れたら List からやり直す。
;; - GET /watch?ns=&pvc=&node=&self= : 許可リストの ns/pvc だけ（他は 403）。1 行ずつのストリームで
;;   ok → HEARTBEAT_MS ごとに heartbeat → 譲るべきになったら yield:<理由> を送って閉じる。
;;   Pod の一覧を UNSYNCED_MS を超えて同期できていなければ yield:watcher_unsynced。
;; - GET /healthz : 同期できていれば 200、できていなければ 503（Service から外れ、Job は他の副本に繋ぐ）。
;; - ログは op / code と件数だけ（Pod 名・ノード名・トークンは出さない）。
(ns codex-drive-backup-yield-watch
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as srv])
  (:import (java.io BufferedReader InputStreamReader)
           (java.security KeyStore)
           (java.security.cert CertificateFactory)
           (java.time Instant)
           (javax.net.ssl SSLContext TrustManagerFactory)))

(defn env [k default] (or (System/getenv k) default))

(def config
  {:port (parse-long (env "PORT" "8082"))
   :k8s-api (env "K8S_API" "https://kubernetes.default.svc")
   :k8s-token-file (env "K8S_TOKEN_FILE" "/var/run/secrets/kubernetes.io/serviceaccount/token")
   :k8s-ca-file (env "K8S_CA_FILE" "/var/run/secrets/kubernetes.io/serviceaccount/ca.crt")
   ;; CD-09: 対象は現行 1 PVC だけ。
   :watch-ns "codex-workspace"
   :allow #{["codex-workspace" "codex-workspace-home"]}
   :heartbeat-ms (parse-long (env "HEARTBEAT_MS" "5000"))
   :unsynced-ms (parse-long (env "UNSYNCED_MS" "15000"))
   :watch-timeout-s (parse-long (env "WATCH_TIMEOUT_SECONDS" "300"))})

(defn log [m]
  (println (json/generate-string (merge {:ts (str (Instant/now))} (select-keys m [:op :code :reason :pods :subscribers]))))
  (flush))

;; ---------------------------------------------------------------- 判定（§3-6b 判定 1〜4）

(defn- claims [pod]
  (set (keep #(get-in % ["persistentVolumeClaim" "claimName"]) (get-in pod ["spec" "volumes"]))))

(defn decide
  "pods: ns 内の Pod（API の JSON）。q: {:pvc :node :self}。続行なら nil、譲るなら理由の文字列。"
  [pods {:keys [pvc node self]}]
  (let [targets (filter (fn [p]
                          (and (contains? (claims p) pvc)
                               (not= self (get-in p ["metadata" "name"]))
                               (not= "codex-drive-backup-job" (get-in p ["metadata" "labels" "app"]))
                               (not (#{"Succeeded" "Failed"} (get-in p ["status" "phase"])))))
                        pods)]
    (cond
      (some #(get-in % ["metadata" "deletionTimestamp"]) targets) "target_terminating"
      (some #(not= node (get-in % ["spec" "nodeName"])) targets) "contending_pod"
      (empty? targets) "target_gone"
      :else nil)))

;; ---------------------------------------------------------------- 状態

;; :pods name->pod, :synced? 今の一覧が API と同期しているか, :since 同期が切れた時刻（ms）
(def state (atom {:pods {} :synced? false :since (System/currentTimeMillis)}))
(def subscribers (atom {})) ;; channel -> {:q q :sent-ok? bool}

(defn status-for [q]
  (let [{:keys [pods synced? since]} @state]
    (cond
      synced? (or (some->> (decide (vals pods) q) (str "yield:")) "ok")
      (>= (- (System/currentTimeMillis) since) (:unsynced-ms config)) "yield:watcher_unsynced"
      :else nil)))

(defn notify!
  "全購読者を評価する。heartbeat? のときは続行の購読者に heartbeat も送る。"
  [heartbeat?]
  (locking subscribers
  (doseq [[ch {:keys [q sent-ok?]}] @subscribers]
    (let [s (status-for q)]
      (cond
        (nil? s) nil
        (str/starts-with? s "yield:")
        (do (swap! subscribers dissoc ch)
            (srv/send! ch (str s "\n") false)
            (srv/close ch)
            (log {:op "yield" :code "sent" :reason (subs s 6)}))
        (not sent-ok?) (do (swap! subscribers assoc-in [ch :sent-ok?] true) (srv/send! ch "ok\n" false))
        heartbeat? (srv/send! ch "heartbeat\n" false))))))

;; ---------------------------------------------------------------- Kubernetes API（List → Watch）

(def ssl-context
  (delay
    (let [ca (io/file (:k8s-ca-file config))]
      (when (and (str/starts-with? (:k8s-api config) "https://") (.exists ca))
        (let [cert (with-open [in (io/input-stream ca)]
                     (.generateCertificate (CertificateFactory/getInstance "X.509") in))
              ks (doto (KeyStore/getInstance (KeyStore/getDefaultType)) (.load nil nil) (.setCertificateEntry "ca" cert))
              tmf (doto (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm)) (.init ks))]
          (doto (SSLContext/getInstance "TLS") (.init nil (.getTrustManagers tmf) nil)))))))
(def client (delay (if @ssl-context (http/client {:ssl-context @ssl-context}) (http/client {}))))

(defn- req [path opts]
  (http/request (merge {:method :get :uri (str (:k8s-api config) path) :client @client :throw false
                        :headers {"Authorization" (str "Bearer " (str/trim (slurp (:k8s-token-file config))))
                                  "Accept" "application/json"}}
                       opts)))

(defn pods-path [] (str "/api/v1/namespaces/" (:watch-ns config) "/pods"))

(defn unsync! []
  (swap! state (fn [s] (if (:synced? s) (assoc s :synced? false :since (System/currentTimeMillis)) s))))

(defn list! []
  (let [r (req (pods-path) {:timeout 15000})]
    (when-not (= 200 (:status r)) (throw (ex-info "list failed" {:status (:status r)})))
    (let [b (json/parse-string (:body r))
          pods (into {} (map (juxt #(get-in % ["metadata" "name"]) identity) (get b "items")))]
      (swap! state assoc :pods pods :synced? true)
      (log {:op "list" :code "ok" :pods (count pods)})
      (get-in b ["metadata" "resourceVersion"]))))

(defn watch! [rv]
  (let [r (req (str (pods-path) "?watch=1&allowWatchBookmarks=true&resourceVersion=" rv
                    "&timeoutSeconds=" (:watch-timeout-s config))
               {:as :stream})]
    (when-not (= 200 (:status r)) (throw (ex-info "watch failed" {:status (:status r)})))
    (with-open [rd (BufferedReader. (InputStreamReader. ^java.io.InputStream (:body r)))]
      (loop []
        (when-let [line (.readLine rd)]
          (let [{:strs [type object]} (json/parse-string line)
                name (get-in object ["metadata" "name"])]
            (case type
              ("ADDED" "MODIFIED") (do (swap! state assoc-in [:pods name] object) (notify! false) (recur))
              "DELETED" (do (swap! state update :pods dissoc name) (notify! false) (recur))
              "BOOKMARK" (recur)
              ;; ERROR（410 Gone など）: List からやり直す
              nil)))))))

(defn sync-loop []
  (loop []
    (try
      (let [rv (list!)]
        (notify! false)
        (watch! rv))
      (catch Exception e
        (log {:op "sync" :code "error" :reason (or (some-> (ex-data e) :status str) "exception")})
        (Thread/sleep 1000)))
    (unsync!)
    (notify! false)
    (recur)))

(defn heartbeat-loop []
  (loop []
    (Thread/sleep (:heartbeat-ms config))
    (try (notify! true) (catch Exception _ nil))
    (recur)))

;; ---------------------------------------------------------------- HTTP

(defn- params [qs]
  (into {} (for [kv (str/split (or qs "") #"&")
                 :let [[k v] (str/split kv #"=" 2)]
                 :when (and k v)]
             [k (java.net.URLDecoder/decode v "UTF-8")])))

(def ^:private name-re #"[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?")

(defn handler [req]
  (case (:uri req)
    "/healthz" {:status (if (:synced? @state) 200 503) :body "ok\n"}
    "/watch"
    (let [{:strs [ns pvc node self]} (params (:query-string req))]
      (cond
        (not (every? #(and % (re-matches name-re %)) [ns pvc node self])) {:status 400 :body "bad request\n"}
        (not (contains? (:allow config) [ns pvc])) {:status 403 :body "forbidden\n"}
        :else
        (srv/as-channel req
          {:on-open (fn [ch]
                      (srv/send! ch {:status 200 :headers {"Content-Type" "text/plain" "Cache-Control" "no-store"}} false)
                      (swap! subscribers assoc ch {:q {:pvc pvc :node node :self self} :sent-ok? false})
                      (log {:op "watch" :code "subscribed" :subscribers (count @subscribers)})
                      (notify! false))
           :on-close (fn [ch _] (swap! subscribers dissoc ch))})))
    {:status 404 :body "not found\n"}))

(defn -main []
  (srv/run-server #'handler {:port (:port config)})
  (log {:op "start" :code "listening"})
  (future (heartbeat-loop))
  (sync-loop))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
