;; BOXP-891: Owner-only consent page for the Longhorn -> rclone -> Google Drive
;; capacity test, dedicated OAuth client version.
;; 仕様: Obsidian Projects/longhorn-gdrive-test/capacity-test-BOXP-891.md §6
;; (差分仕様) と、そこが引き継ぐ Projects/longhorn-gdrive-test/spec.md §2 (BOXP-869)。
;;
;; - Reachable only through Cloudflare Access + cloudflared (Access JWT) +
;;   Calico (k8s cloudflared Pods only). Requests without the Access JWT
;;   header are refused here as well.
;; - §6-1: the Owner registers the dedicated desktop OAuth client (ID + secret)
;;   on this page; it is stored in the Secret rclone-drive-client of this
;;   namespace. Re-registering overwrites it and deletes the saved token.
;; - §6-2: consent with that client, scope drive.file only, PKCE and a single
;;   10-minute pending consent. The Owner pastes the unreachable
;;   http://127.0.0.1:53682/?... URL once; the code is exchanged here.
;; - §6-5: the rclone token JSON is stored in the Secret rclone-drive-token
;;   (key token). No AWS / SSM / Terraform involved. Tokens, codes and the
;;   client secret are never logged or rendered.
;; - §6-3: one files.list (corpora=user) confirms the token can use the Drive
;;   API. Visible files (expected 0 with a dedicated client) do not block
;;   saving; they are logged as existing_visible.
;; - §6-4: never revoke while serving (unsaved tokens are dropped).
;;   MODE=cleanup revokes the saved refresh token at Google (failure is only
;;   recorded) and deletes both Secrets.
(ns longhorn-gdrive-consent
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as srv])
  (:import (java.net URLEncoder URLDecoder URI)
           (java.security KeyStore MessageDigest SecureRandom)
           (java.security.cert CertificateFactory)
           (java.time Instant)
           (java.util Base64)
           (javax.net.ssl SSLContext TrustManagerFactory)))

;; ---------------------------------------------------------------- config

(defn env [k default] (or (System/getenv k) default))

(def config
  {:port (parse-long (env "PORT" "8081"))
   :mode (env "MODE" "serve")
   :google-token-url (env "GOOGLE_TOKEN_URL" "https://oauth2.googleapis.com/token")
   :google-revoke-url (env "GOOGLE_REVOKE_URL" "https://oauth2.googleapis.com/revoke")
   :google-auth-url (env "GOOGLE_AUTH_URL" "https://accounts.google.com/o/oauth2/v2/auth")
   :google-api (env "GOOGLE_API_BASE" "https://www.googleapis.com")
   :k8s-api (env "K8S_API" "https://kubernetes.default.svc")
   :k8s-token-file (env "K8S_TOKEN_FILE" "/var/run/secrets/kubernetes.io/serviceaccount/token")
   :k8s-ca-file (env "K8S_CA_FILE" "/var/run/secrets/kubernetes.io/serviceaccount/ca.crt")
   :namespace (env "POD_NAMESPACE" "longhorn-gdrive-test")
   :client-secret-name "rclone-drive-client"
   :token-secret-name "rclone-drive-token"
   :require-access-header (not= "false" (env "REQUIRE_ACCESS_HEADER" "true"))
   :pending-ttl-ms (* 1000 (parse-long (env "PENDING_TTL_SECONDS" "600")))})

(def drive-file-scope "https://www.googleapis.com/auth/drive.file")
;; Same redirect as `rclone authorize` (lib/oauthutil RedirectURL).
(def redirect-uri "http://127.0.0.1:53682/")
(def client-id-suffix ".apps.googleusercontent.com")

;; ---------------------------------------------------------------- utils

(defn now-ms [] (System/currentTimeMillis))
(defn b64url [^bytes bs] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))
(defn b64 [^String s] (.encodeToString (Base64/getEncoder) (.getBytes s "UTF-8")))
(defn unb64 [^String s] (String. (.decode (Base64/getDecoder) s) "UTF-8"))
(defn sha256 [^bytes bs] (.digest (MessageDigest/getInstance "SHA-256") bs))
(defn random-token [n] (let [bs (byte-array n)] (.nextBytes (SecureRandom.) bs) (b64url bs)))
(defn enc [s] (URLEncoder/encode (str s) "UTF-8"))
(defn form-encode [m] (str/join "&" (for [[k v] m :when (some? v)] (str (enc (name k)) "=" (enc v)))))
(defn parse-query [s]
  (into {} (for [kv (str/split (or s "") #"&") :when (seq kv)
                 :let [[k v] (str/split kv #"=" 2)]]
             [(URLDecoder/decode k "UTF-8") (URLDecoder/decode (or v "") "UTF-8")])))

(defn log [m]
  ;; spec 2-7/2-9: only op / status / code / reason, never tokens, codes, client secrets, file ids or query strings.
  (println (json/generate-string (merge {:ts (str (Instant/now))} (select-keys m [:op :status :code :reason :revoke]))))
  (flush))

;; ---------------------------------------------------------------- k8s Secrets (§6-5)

(def k8s-client
  (delay
    (let [ca (io/file (:k8s-ca-file config))]
      (if (and (str/starts-with? (:k8s-api config) "https://") (.exists ca))
        (let [cert (with-open [in (io/input-stream ca)]
                     (.generateCertificate (CertificateFactory/getInstance "X.509") in))
              ks (doto (KeyStore/getInstance (KeyStore/getDefaultType)) (.load nil nil) (.setCertificateEntry "ca" cert))
              tmf (doto (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm)) (.init ks))
              ctx (doto (SSLContext/getInstance "TLS") (.init nil (.getTrustManagers tmf) nil))]
          (http/client {:ssl-context ctx}))
        (http/client {})))))

(defn k8s [method path & [body]]
  (try
    (let [resp (http/request {:method method :uri (str (:k8s-api config) path)
                              :client @k8s-client :throw false :timeout 15000
                              :headers (cond-> {"Authorization" (str "Bearer " (str/trim (slurp (:k8s-token-file config))))
                                                "Accept" "application/json"}
                                         body (assoc "Content-Type" "application/json"))
                              :body (some-> body json/generate-string)})]
      {:status (:status resp)
       :body (try (json/parse-string (:body resp)) (catch Exception _ nil))})
    (catch Exception _ {:status 0})))

(defn secrets-path [] (str "/api/v1/namespaces/" (:namespace config) "/secrets"))
(defn secret-path [name] (str (secrets-path) "/" name))

(defn read-secret
  "{:found? true :data {k plain} :saved-at s} / {:found? false} / {:error true}."
  [name]
  (let [{:keys [status body]} (k8s :get (secret-path name))]
    (case status
      200 {:found? true
           :data (into {} (for [[k v] (get body "data")] [k (try (unb64 v) (catch Exception _ ""))]))
           :saved-at (get-in body ["metadata" "annotations" "longhorn-gdrive-test/saved-at"])}
      404 {:found? false}
      {:error true})))

(defn write-secret!
  "Create or replace the Secret `name` with string data `m`. Returns true on success."
  [name m]
  (let [obj {"apiVersion" "v1" "kind" "Secret" "type" "Opaque"
             "metadata" {"name" name "namespace" (:namespace config)
                         "labels" {"app.kubernetes.io/part-of" "longhorn-gdrive-test"}
                         "annotations" {"longhorn-gdrive-test/saved-at" (str (Instant/now))}}
             "data" (into {} (for [[k v] m] [k (b64 v)]))}
        put (k8s :put (secret-path name) obj)]
    (cond
      (<= 200 (:status put) 299) true
      (= 404 (:status put)) (<= 200 (:status (k8s :post (secrets-path) obj)) 299)
      :else false)))

(defn delete-secret!
  ":deleted / :not-found / :failed"
  [name]
  (let [{:keys [status]} (k8s :delete (secret-path name))]
    (cond (<= 200 status 299) :deleted (= 404 status) :not-found :else :failed)))

(defn registered-client
  "{:client_id :client_secret} when registered, nil when not, :error when unreadable."
  []
  (let [r (read-secret (:client-secret-name config))]
    (cond
      (:error r) :error
      (not (:found? r)) nil
      :else (let [{:strs [client_id client_secret]} (:data r)]
              (when (and (seq client_id) (seq client_secret))
                {:client_id client_id :client_secret client_secret :saved-at (:saved-at r)})))))

(defn client-label
  "§6-1: last 12 characters of the identifying part (before .apps.googleusercontent.com)."
  [id]
  (let [core (str/replace (str id) client-id-suffix "")]
    (str "…" (subs core (max 0 (- (count core) 12))))))

;; ---------------------------------------------------------------- google

(defn google-form [url params]
  (try
    (let [resp (http/post url {:throw false :timeout 30000
                               :headers {"Content-Type" "application/x-www-form-urlencoded"}
                               :body (form-encode params)})]
      {:status (:status resp)
       :body (try (json/parse-string (:body resp) true) (catch Exception _ {}))})
    (catch Exception _ {:status 0 :body {}})))

(defn drive-file-only?
  "spec 2-5: drive.file granted, and no other Drive scope (drive, drive.readonly, ...)."
  [scope-str]
  (let [scopes (set (remove str/blank? (str/split (str scope-str) #"\s+")))
        drive-like (filter #(str/starts-with? % "https://www.googleapis.com/auth/drive") scopes)]
    (and (contains? scopes drive-file-scope) (= [drive-file-scope] (vec drive-like)))))

(defn account-email [access-token]
  (try
    (let [r (http/get (str (:google-api config) "/drive/v3/about?fields=" (enc "user(emailAddress)"))
                      {:throw false :timeout 15000 :headers {"Authorization" (str "Bearer " access-token)}})]
      (when (= 200 (:status r)) (get-in (json/parse-string (:body r) true) [:user :emailAddress])))
    (catch Exception _ nil)))

(defn google-reason
  "spec 2-9 (TD-03): Google error identifier (error.errors[0].reason, else
  error.status), only when it is letters/_ and at most 40 chars."
  [raw-body]
  (let [b (try (json/parse-string (str raw-body) true) (catch Exception _ nil))
        r (when (map? b) (or (get-in b [:error :errors 0 :reason]) (get-in b [:error :status])))]
    (when (and (string? r) (re-matches #"[A-Za-z_]{1,40}" r)) r)))

(def rate-limit-reasons #{"rateLimitExceeded" "userRateLimitExceeded"})

(defn list-visible
  "spec 2-9: one files.list call (corpora=user, pageSize 1). {:count n} or
  {:fail reason :transient? bool} (reason has no secret)."
  [access-token]
  (try
    (let [r (http/get (str (:google-api config) "/drive/v3/files?"
                           (form-encode {:pageSize 1 :fields "files(id)" :corpora "user"
                                         :includeItemsFromAllDrives true :supportsAllDrives true}))
                      {:throw false :timeout 10000 :headers {"Authorization" (str "Bearer " access-token)}})
          st (:status r)]
      (if (not= 200 st)
        (let [gr (google-reason (:body r))]
          {:fail (str "http_" st (when gr (str ":" gr)))
           :transient? (boolean (or (= 429 st) (<= 500 st 599) (and (= 403 st) (rate-limit-reasons gr))))})
        (let [body (try (json/parse-string (:body r) true) (catch Exception _ nil))
              files (when (map? body) (:files body))]
          (cond
            (not (map? body)) {:fail "bad_body"}
            (and (some? files) (not (sequential? files))) {:fail "bad_body"}
            :else {:count (count files)}))))
    (catch Exception _ {:fail "error" :transient? true})))

(def list-attempts 4)
(def retry-base-ms (parse-long (env "RETRY_BASE_MS" "1000")))

(defn drive-check
  "spec 2-9 / §6-3: :none or :visible (both allow saving), or [:failed reason].
  Retried up to 4 times only on transient failures (429 / 5xx / network / 403 rate limit)."
  [access-token]
  (loop [i 1]
    (let [res (list-visible access-token)]
      (cond
        (and (:fail res) (:transient? res) (< i list-attempts))
        (do (log {:op "files_list" :status "retry" :reason (str "user:" (:fail res))})
            (Thread/sleep (* retry-base-ms (bit-shift-left 1 (dec i))))
            (recur (inc i)))
        (:fail res) [:failed (str "user:" (:fail res))]
        (pos? (:count res)) :visible
        :else :none))))

;; ---------------------------------------------------------------- client registration (§6-1)

(def pending (atom nil)) ;; {:state :verifier :created :client_id}
(def last-save (atom nil)) ;; {:at :account :existing-visible?} of this process

(defn register-client!
  "§6-1. Returns [:ok] or [:error code]."
  [id secret]
  (let [id (str/trim (str id)) secret (str/trim (str secret))]
    (cond
      (not (and (str/ends-with? id client-id-suffix) (re-matches #"[A-Za-z0-9.\-]{1,200}" id)
                (> (count id) (count client-id-suffix))))
      [:error "invalid_client_id"]
      (or (str/blank? secret) (> (count secret) 200) (re-find #"\s" secret))
      [:error "invalid_client_secret"]
      (not (write-secret! (:client-secret-name config) {"client_id" id "client_secret" secret}))
      [:error "secret_failed"]
      :else
      (do
        ;; The saved token and any pending consent belong to the previous client.
        (reset! pending nil)
        (reset! last-save nil)
        (if (= :failed (delete-secret! (:token-secret-name config)))
          [:error "token_delete_failed"]
          [:ok])))))

;; ---------------------------------------------------------------- consent (§6-2)

(defn start-consent!
  "Returns [:ok url] or [:error code]."
  []
  (let [c (registered-client)]
    (cond
      (= :error c) [:error "secret_unreadable"]
      (nil? c) [:error "client_not_registered"]
      :else
      (let [st (random-token 24) verifier (random-token 48)
            challenge (b64url (sha256 (.getBytes ^String verifier "US-ASCII")))]
        (reset! pending {:state st :verifier verifier :created (now-ms) :client_id (:client_id c)})
        [:ok (str (:google-auth-url config) "?"
                  (form-encode {:client_id (:client_id c) :redirect_uri redirect-uri
                                :response_type "code" :scope drive-file-scope
                                :access_type "offline" :prompt "consent"
                                :state st :code_challenge challenge :code_challenge_method "S256"}))]))))

(defn rclone-token-json [body]
  ;; rclone stores golang.org/x/oauth2 Token as JSON.
  (json/generate-string {:access_token (:access_token body)
                         :token_type (or (:token_type body) "Bearer")
                         :refresh_token (:refresh_token body)
                         :expiry (str (.plusSeconds (Instant/now) (long (or (:expires_in body) 3600))))}))

(defn finish-consent!
  "Returns [:ok {:at :account :existing-visible?}] or [:error code] /
  [:error code reason] (reason has no secret)."
  [redirect-url]
  (let [params (try (some-> (URI. (str/trim (str redirect-url))) .getRawQuery parse-query) (catch Exception _ nil))]
    (if (or (nil? params) (and (nil? (get params "code")) (nil? (get params "error"))))
      [:error "invalid_redirect_url"]
      (let [p @pending]
        (reset! pending nil)
        (cond
          (nil? p) [:error "no_pending_consent"]
          (get params "error") [:error "consent_denied"]
          (not= (get params "state") (:state p)) [:error "state_mismatch"]
          (> (- (now-ms) (:created p)) (:pending-ttl-ms config)) [:error "state_expired"]
          :else
          (let [c (registered-client)]
            (if (or (not (map? c)) (not= (:client_id c) (:client_id p)))
              [:error "client_changed"]
              (let [{:keys [status body]} (google-form (:google-token-url config)
                                                       {:grant_type "authorization_code" :code (get params "code")
                                                        :code_verifier (:verifier p) :redirect_uri redirect-uri
                                                        :client_id (:client_id c) :client_secret (:client_secret c)})]
                (cond
                  (not (and (= 200 status) (:refresh_token body))) [:error "exchange_failed"]
                  (not (drive-file-only? (:scope body))) [:error "scope_not_drive_file"]
                  :else
                  (let [v (drive-check (:access_token body))]
                    (cond
                      (vector? v) [:error "drive_check_failed" (second v)]
                      (not (write-secret! (:token-secret-name config) {"token" (rclone-token-json body)}))
                      [:error "secret_failed"]
                      :else
                      (let [saved {:at (str (Instant/now)) :account (account-email (:access_token body))
                                   :existing-visible? (= :visible v)}]
                        (reset! last-save saved)
                        [:ok saved]))))))))))))

;; ---------------------------------------------------------------- page

(def csrf (random-token 24))

(defn h [s] (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;") (str/replace "\"" "&quot;")))

(def messages
  {"client_saved" "client を登録しました。続けて「Google の同意画面を開く」から同意してください。"
   "invalid_client_id" "client ID の形式が違います（….apps.googleusercontent.com で終わるデスクトップ アプリの ID を入れてください）。保存していません。"
   "invalid_client_secret" "client のシークレットが空か、形式が違います。保存していません。"
   "client_not_registered" "client が登録されていません。先に 0. で client ID とシークレットを登録してください。"
   "secret_unreadable" "保存先（Kubernetes Secret）を読めませんでした。少し待ってからやり直してください。"
   "token_delete_failed" "client は登録しましたが、前の client のトークンを消せませんでした。もう一度登録してください。"
   "client_changed" "同意の途中で client が変わりました。最初からやり直してください。"
   "invalid_redirect_url" "URL が読めません。同意後のアドレスバーの URL（http://127.0.0.1:53682/?state=...）をそのまま貼ってください。"
   "no_pending_consent" "同意を始めていないか、すでに使われた URL です。「Google の同意画面を開く」からやり直してください。"
   "consent_denied" "同意が拒否されました。保存していません。"
   "state_mismatch" "この URL は今の同意のものではありません。最初からやり直してください。"
   "state_expired" "同意の期限（10 分）が切れました。最初からやり直してください。"
   "exchange_failed" "Google との交換に失敗しました（client ID・シークレットの誤りも考えられます）。保存していません。"
   "scope_not_drive_file" "drive.file 以外の Drive 権限が含まれていたため、保存していません。"
   "secret_failed" "Kubernetes Secret への保存に失敗しました。保存していません。"
   "drive_check_failed" "この許可で Google Drive を使えることを確認できなかったため、保存していません。最初からやり直してください。"})

(defn page [& [{:keys [msg reason status ok]}]]
  (let [c (registered-client)
        t (read-secret (:token-secret-name config))
        ls @last-save]
    {:status (or status 200)
     :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-store"
               "Referrer-Policy" "no-referrer" "X-Frame-Options" "DENY"
               "Content-Security-Policy" "default-src 'none'; style-src 'unsafe-inline'; form-action 'self' https://accounts.google.com"}
     :body (str "<!doctype html><html lang=ja><meta charset=utf-8><meta name=viewport content='width=device-width'>"
                "<title>Longhorn Drive 容量試験の同意</title><body style='font-family:sans-serif;max-width:46em;margin:1em auto;padding:0 1em'>"
                "<h1>Longhorn → Google Drive 容量試験（BOXP-891）の同意</h1>"
                (when ok (str "<p style='padding:.5em;background:#efe'>保存しました（" (h (:at ok))
                              (when (:account ok) (str "、" (h (:account ok)))) "）。このページは閉じてかまいません。"
                              (when (:existing-visible? ok) "<br>この許可で既存ファイルが見えました（専用 client では 0 件の想定）。保存はしましたが、試験の前に原因を確かめます。")
                              "</p>"))
                (when msg (str "<p style='padding:.5em;background:#eef'>" (h (messages msg msg))
                               (when reason (str "（理由コード: " (h reason) "）")) "</p>"))
                "<ul><li>client: "
                (cond (= :error c) "状態を確認できません"
                      (map? c) (str "登録済み（" (h (client-label (:client_id c))) (when (:saved-at c) (str "、" (h (:saved-at c)))) "）")
                      :else "未登録")
                "<li>トークン: "
                (cond (:error t) "状態を確認できません"
                      (:found? t) (str "保存済み" (when (:saved-at t) (str "（" (h (:saved-at t)) "）")))
                      :else "未保存")
                (when ls (str "<li>このページで最後に保存: " (h (:at ls)) (when (:account ls) (str "、" (h (:account ls))))))
                "<li>保存先: namespace <code>" (h (:namespace config)) "</code> の Kubernetes Secret（<code>rclone-drive-client</code>・<code>rclone-drive-token</code>）"
                "<li>権限: Google Drive の <b>drive.file</b> だけ（この client で作ったファイルだけ見える）。"
                "<li>client シークレットとトークンはこの画面にもログにも出ません。</ul>"
                "<h2>0. 専用 client を登録する</h2>"
                "<p>Google Cloud（Personal mode プロジェクト）で作った種類「デスクトップ アプリ」の client ID とシークレットを入れてください。入れ直すと前のトークンは消えます。</p>"
                "<form method=post action=/client><input type=hidden name=csrf value=" csrf ">"
                "<label>client ID <input name=client_id style='width:100%' autocomplete=off></label><br>"
                "<label>client シークレット <input name=client_secret type=password style='width:100%' autocomplete=off></label><br>"
                "<button>client を登録する</button></form>"
                "<h2>1. Google の同意画面を開く</h2>"
                "<form method=post action=/consent/start target=_blank><input type=hidden name=csrf value=" csrf ">"
                "<button>Google の同意画面を開く</button></form>"
                "<p>バックアップ先の Google アカウントで、Drive の一部（このアプリで作成したファイル）へのアクセスを許可してください。</p>"
                "<h2>2. 同意後に開けない画面の URL を貼る</h2>"
                "<p>同意すると <code>http://127.0.0.1:53682/?state=...</code> が「接続できません」になります。そのアドレスバーの URL をここに貼ってください（10 分以内・1 回限り）。</p>"
                "<form method=post action=/consent/finish><input type=hidden name=csrf value=" csrf ">"
                "<input name=redirect style='width:100%' autocomplete=off><button>保存する</button></form>"
                "</body></html>")}))

(def lock (Object.))

(defn handler* [req]
  (let [m (:request-method req) uri (:uri req)
        form (when (= m :post) (parse-query (some-> (:body req) slurp)))]
    (cond
      (and (:require-access-header config) (str/blank? (get-in req [:headers "cf-access-jwt-assertion"])))
      {:status 403 :body "forbidden"}
      (and (= m :get) (= uri "/")) (page)
      (not= m :post) {:status 404 :body "not found"}
      (not= csrf (get form "csrf")) {:status 403 :body "csrf"}
      (= uri "/client") (let [[k code] (register-client! (get form "client_id") (get form "client_secret"))]
                          (if (= k :ok)
                            (do (log {:op "client/register" :status 200 :code "client_saved"})
                                (page {:msg "client_saved"}))
                            (do (log {:op "client/register" :status 400 :code code})
                                (page {:msg code :status 400}))))
      (= uri "/consent/start") (let [[k v] (start-consent!)]
                                 (if (= k :ok)
                                   (do (log {:op "consent/start" :status 303})
                                       {:status 303 :headers {"Location" v "Cache-Control" "no-store" "Referrer-Policy" "no-referrer"}})
                                   (do (log {:op "consent/start" :status 400 :code v})
                                       (page {:msg v :status 400}))))
      (= uri "/consent/finish") (let [[k v reason] (finish-consent! (get form "redirect"))]
                                  (if (= k :ok)
                                    (do (log (cond-> {:op "consent/finish" :status 200 :code "saved"}
                                               (:existing-visible? v) (assoc :reason "existing_visible")))
                                        (page {:ok v}))
                                    (do (log (cond-> {:op "consent/finish" :status 400 :code v} reason (assoc :reason reason)))
                                        (page {:msg v :reason reason :status 400}))))
      :else {:status 404 :body "not found"})))

(defn handler
  "spec 2-1: /healthz is answered outside the lock; everything else one at a time."
  [req]
  (if (and (= :get (:request-method req)) (= "/healthz" (:uri req)))
    {:status 200 :body "ok"}
    (locking lock (handler* req))))

;; ---------------------------------------------------------------- cleanup (§6-4)

(defn cleanup!
  "§6-4: revoke the saved refresh token at Google (a failure is only recorded),
  then delete the token and client Secrets."
  []
  (let [t (read-secret (:token-secret-name config))
        refresh (when (:found? t)
                  (try (:refresh_token (json/parse-string (get-in t [:data "token"]) true)) (catch Exception _ nil)))
        revoke (cond
                 (:error t) "unreadable"
                 (str/blank? refresh) "skipped"
                 (= 200 (:status (google-form (:google-revoke-url config) {:token refresh}))) "revoked"
                 :else "revoke_failed")
        results [(delete-secret! (:token-secret-name config)) (delete-secret! (:client-secret-name config))]
        [code exit] (cond
                      (some #{:failed} results) ["delete_failed" 1]
                      (some #{:deleted} results) ["deleted" 0]
                      :else ["not_found" 0])]
    (log {:op "cleanup/delete" :status (if (zero? exit) 200 500) :code code :revoke revoke})
    (when-let [rf (System/getenv "RESULT_FILE")]
      (try (spit rf (json/generate-string {:op "cleanup/delete" :code code :revoke revoke})) (catch Exception _ nil)))
    exit))

;; ---------------------------------------------------------------- main

(defn -main []
  (if (= "cleanup" (:mode config))
    (System/exit (cleanup!))
    (do
      (srv/run-server #'handler {:port (:port config) :max-body (* 64 1024)})
      (log {:op "started" :status 200})
      @(promise))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
