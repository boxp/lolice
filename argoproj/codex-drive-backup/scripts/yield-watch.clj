;; BOXP-1078 方式 B1（CD-09）: 日次 Drive バックアップ Job に「本番 PVC を本体に譲れ」を知らせる見張り役。
;; 仕様: Obsidian Projects/codex-drive-backup/spec.md §3-6b（設計の元: early-yield-design-BOXP-1088）。
;;
;; - 秘密は持たない（Drive 認証・restic 鍵・中継パスワードなし）。SA トークンで ns codex-workspace の
;;   pods を期限付き List で POLL_MS ごとに取り直すだけ（Role は pods get/list/watch のみ）。Watch は使わない
;;   （無通信で止まった Watch に古い一覧を信じ続けさせないため。lolice#1762 e82c524 の P0）。
;; - 鮮度: 最後の成功 List から FRESH_MS 以内のときだけ ok / heartbeat / /healthz 200 を出す（heartbeat は直近の API 読取の証拠）。
;; - GET /watch?ns=&pvc=&node=&self= : 許可リストの ns/pvc だけ（他は 403）。1 行ずつのストリームで
;;   ok → HEARTBEAT_MS ごとに heartbeat → 譲るべきになったら yield:<理由> を送って閉じる。
;;   鮮度がない間は何も送らず、最後の成功 List から UNSYNCED_MS を超えたら yield:watcher_unsynced。
;; - GET /healthz : 鮮度があれば 200、なければ 503（Service から外れ、Job は他の副本に繋ぐ）。
;; - 起動前の決まり 第3版（CD-11）: ゲート drive-backup.lolice.io/main-started 付きの日次 Pod は、鮮度のある List で
;;   本体が同じノードで init を終えて動いていると分かったときだけ、JSON Patch でゲートだけを外す
;;   （patch でできることは VAP codex-drive-backup-ungate-guard がゲート解除だけに絞る）。
;; - ログは op / code と件数だけ（Pod 名・ノード名・トークンは出さない）。
(ns codex-drive-backup-yield-watch
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as srv])
  (:import (java.security KeyStore)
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
   :restic-file (env "RESTIC_FILE" "/restic-bin/restic")
   :heartbeat-ms (parse-long (env "HEARTBEAT_MS" "1000"))
   :poll-ms (parse-long (env "POLL_MS" "1000"))
   :list-timeout-ms (parse-long (env "LIST_TIMEOUT_MS" "2000"))
   :fresh-ms (parse-long (env "FRESH_MS" "3000"))
   :unsynced-ms (parse-long (env "UNSYNCED_MS" "15000"))})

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

;; ---------------------------------------------------------------- ゲート解除（§3-6b 起動前の決まり 第3版、CD-11）

(def gate "drive-backup.lolice.io/main-started")
(def daily-app "codex-drive-backup-job")
(def main-pvc "codex-workspace-home")

(defn- app-of [p] (get-in p ["metadata" "labels" "app"]))

(defn gated-pods
  "解除の判定 1: ゲートを持つ日次 Pod（削除開始なし・ノード未割当）。"
  [pods]
  (filter (fn [p]
            (and (= daily-app (app-of p))
                 (some #(= gate (get % "name")) (get-in p ["spec" "schedulingGates"]))
                 (not (get-in p ["metadata" "deletionTimestamp"]))
                 (str/blank? (get-in p ["spec" "nodeName"]))))
          pods))

(defn- init-done? [p]
  (let [n (count (get-in p ["spec" "initContainers"]))
        ss (get-in p ["status" "initContainerStatuses"])]
    (and (= n (count ss))
         (every? #(= 0 (get-in % ["state" "terminated" "exitCode"])) ss))))

(defn ungate-blocker
  "解除の判定 2〜3。外してよければ nil、まだなら理由の文字列。"
  [pods]
  (let [targets (filter (fn [p]
                          (and (contains? (claims p) main-pvc)
                               (not= daily-app (app-of p))
                               (not (#{"Succeeded" "Failed"} (get-in p ["status" "phase"])))))
                        pods)
        t (first targets)]
    (cond
      (empty? targets) "no_target"
      (next targets) "multiple_targets"
      (not= "codex-workspace" (app-of t)) "target_unlabeled"
      (get-in t ["metadata" "deletionTimestamp"]) "target_terminating"
      (str/blank? (get-in t ["spec" "nodeName"])) "target_unscheduled"
      (not= "Running" (get-in t ["status" "phase"])) "target_not_running"
      (not (init-done? t)) "target_init_incomplete"
      :else nil)))

(defn ungate-patch
  "List 時の resourceVersion とゲートを test してから schedulingGates を外すだけの JSON Patch。"
  [p]
  [{"op" "test" "path" "/metadata/resourceVersion" "value" (get-in p ["metadata" "resourceVersion"])}
   {"op" "test" "path" "/spec/schedulingGates" "value" [{"name" gate}]}
   {"op" "remove" "path" "/spec/schedulingGates"}])

;; ---------------------------------------------------------------- 状態（§3-6b 鮮度の決まり）

;; :pods name->pod（最後に成功した List の中身）, :listed-at その List が成功した時刻（ms。nil は一度もない）
(def started-at (System/currentTimeMillis))
(def state (atom {:pods {} :listed-at nil}))
(def subscribers (atom {})) ;; channel -> {:q q :sent-ok? bool}

(defn fresh?
  "最後の成功 List から FRESH_MS 以内か。ok・heartbeat・/healthz 200 はこのときだけ出す。"
  ([] (fresh? (System/currentTimeMillis)))
  ([now] (let [t (:listed-at @state)] (boolean (and t (<= (- now t) (:fresh-ms config)))))))

(defn status-for [q]
  (let [now (System/currentTimeMillis)
        {:keys [pods listed-at]} @state]
    (cond
      (fresh? now) (or (some->> (decide (vals pods) q) (str "yield:")) "ok")
      ;; 同期していない間は何も送らない。最後の成功（無ければ起動）から UNSYNCED_MS を超えたら譲らせる。
      (>= (- now (or listed-at started-at)) (:unsynced-ms config)) "yield:watcher_unsynced"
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

;; ---------------------------------------------------------------- Kubernetes API（期限付き List だけ）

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

(defn pods-path [] (str "/api/v1/namespaces/" (:watch-ns config) "/pods"))

(defn list-pods
  "1 回の List。成功なら name->pod、失敗なら例外。"
  []
  (let [r (http/request {:method :get :uri (str (:k8s-api config) (pods-path)) :client @client :throw false
                         :timeout (:list-timeout-ms config)
                         :headers {"Authorization" (str "Bearer " (str/trim (slurp (:k8s-token-file config))))
                                   "Accept" "application/json"}})]
    (when-not (= 200 (:status r)) (throw (ex-info "list failed" {:status (:status r)})))
    (into {} (map (juxt #(get-in % ["metadata" "name"]) identity) (get (json/parse-string (:body r)) "items")))))

(defn patch-pod!
  "1 回の JSON Patch（期限付き）。HTTP の状態コードを返す。"
  [pod-name body]
  (:status (http/request {:method :patch :uri (str (:k8s-api config) (pods-path) "/" pod-name) :client @client :throw false
                          :timeout (:list-timeout-ms config)
                          :headers {"Authorization" (str "Bearer " (str/trim (slurp (:k8s-token-file config))))
                                    "Content-Type" "application/json-patch+json"
                                    "Accept" "application/json"}
                          :body (json/generate-string body)})))

(def last-ungate-wait (atom nil))

(defn ungate-once!
  "鮮度のある一覧でだけ判定する。ゲートは本体が同じノードで init を終えて動いているときだけ外す。
   ゲートの形がゲート 1 つだけでない日次 Pod には触らない（VAP の test と同じ条件）。"
  []
  (when (fresh?)
    (let [pods (vals (:pods @state))
          gs (filter #(= [{"name" gate}] (get-in % ["spec" "schedulingGates"])) (gated-pods pods))]
      (when (seq gs)
        (if-let [why (ungate-blocker pods)]
          (when (not= why @last-ungate-wait)
            (reset! last-ungate-wait why)
            (log {:op "ungate" :code "wait" :reason why}))
          (do (reset! last-ungate-wait nil)
              (doseq [p gs]
                (let [st (try (patch-pod! (get-in p ["metadata" "name"]) (ungate-patch p))
                              (catch Exception _ 0))]
                  (log {:op "ungate" :code (if (= 200 st) "released" "error") :reason (str st)})))))))))

(defn poll-once!
  "期限付きで List を 1 回。LIST_TIMEOUT_MS で応答（本文まで）が揃わなければ捨てて割り込む
   （止まった接続に引きずられない。JDK HttpClient の send は割り込みで取り消され、要求の :timeout もヘッダ待ちを打ち切る）。
   成功した時だけ :listed-at を List を始めた時刻にする（古い結果で鮮度を作らない）。"
  []
  (let [t0 (System/currentTimeMillis)
        f (future (list-pods))
        r (deref f (:list-timeout-ms config) ::timeout)]
    (if (= ::timeout r)
      (do (future-cancel f) (log {:op "list" :code "timeout"}))
      (swap! state (fn [s] (if (and (:listed-at s) (< t0 (:listed-at s))) s (assoc s :pods r :listed-at t0)))))))

(defn poll-loop []
  (let [was (atom nil)]
    (loop []
      (try (poll-once!)
           (catch Exception e
             (let [e (or (.getCause e) e)]
               (log {:op "list" :code "error" :reason (or (some-> (ex-data e) :status str) "exception")}))))
      (let [now-fresh (fresh?)]
        (when (not= now-fresh @was)
          (reset! was now-fresh)
          (log {:op "sync" :code (if now-fresh "fresh" "stale") :pods (count (:pods @state))})))
      (try (notify! false) (catch Exception _ nil))
      (try (ungate-once!) (catch Exception _ nil))
      (Thread/sleep (:poll-ms config))
      (recur))))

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
    "/healthz" (if (fresh?) {:status 200 :body "ok\n"} {:status 503 :body "stale\n"})
    ;; §3-6b 起動前の決まり: restic 本体を配る（日次 Pod が固定 sha256 で照合してから使う）。
    "/restic" (let [f (java.io.File. ^String (:restic-file config))]
                (if (.isFile f)
                  {:status 200 :headers {"Content-Type" "application/octet-stream" "Cache-Control" "no-store"} :body f}
                  {:status 404 :body "not found\n"}))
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
  (poll-loop))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
