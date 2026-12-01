;; BOXP-869: Owner-only consent page for the Longhorn -> rclone -> Google Drive
;; isolation test. 仕様: Obsidian Projects/longhorn-gdrive-test/spec.md（現行仕様）。
;;
;; - Reachable only through Cloudflare Access + cloudflared (Access JWT) +
;;   Calico (k8s cloudflared Pods only). Requests without the Access JWT
;;   header are refused here as well.
;; - Uses rclone's default OAuth client with scope drive.file only, PKCE and a
;;   single 10-minute pending consent. The Owner pastes the unreachable
;;   http://127.0.0.1:53682/?... URL once; the code is exchanged here.
;; - The resulting rclone token JSON is written to one SSM SecureString. Tokens,
;;   codes, the client secret and the AWS keys are never logged or rendered.
;; - rclone's shared client means drive.file also covers files that rclone
;;   created earlier for the same Google account. Before saving, the token must
;;   see zero files in a complete corpora=user search, plus no hit in
;;   corpora=allDrives (spec 2-9); otherwise it is discarded
;;   and not saved.
;; - Nothing is ever revoked at Google (spec 2-10): a revoke removes the whole
;;   grant of the account to the shared rclone client, which would also stop
;;   the Owner's other rclone use. Unsaved tokens are just dropped.
;; - MODE=cleanup: delete the parameter only (no revoke, spec 2-10).
(ns longhorn-gdrive-consent
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str]
            [org.httpkit.server :as srv])
  (:import (java.net URLEncoder URLDecoder URI)
           (java.security MessageDigest SecureRandom)
           (java.time Instant ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.util Base64)
           (javax.crypto Cipher Mac)
           (javax.crypto.spec IvParameterSpec SecretKeySpec)))

;; ---------------------------------------------------------------- config

(defn env [k default] (or (System/getenv k) default))

(def config
  {:port (parse-long (env "PORT" "8081"))
   :mode (env "MODE" "serve")
   :google-token-url (env "GOOGLE_TOKEN_URL" "https://oauth2.googleapis.com/token")
   :google-auth-url (env "GOOGLE_AUTH_URL" "https://accounts.google.com/o/oauth2/v2/auth")
   :google-api (env "GOOGLE_API_BASE" "https://www.googleapis.com")
   :region (env "AWS_REGION" "ap-northeast-1")
   :ssm-endpoint (env "SSM_ENDPOINT" "https://ssm.ap-northeast-1.amazonaws.com")
   :param-name (env "PARAM_NAME" "/lolice/longhorn-gdrive-test/rclone-drive-token")
   :require-access-header (not= "false" (env "REQUIRE_ACCESS_HEADER" "true"))
   :pending-ttl-ms (* 1000 (parse-long (env "PENDING_TTL_SECONDS" "600")))})

(def drive-file-scope "https://www.googleapis.com/auth/drive.file")
;; Same redirect as `rclone authorize` (lib/oauthutil RedirectURL).
(def redirect-uri "http://127.0.0.1:53682/")

;; ---------------------------------------------------------------- utils

(defn now-ms [] (System/currentTimeMillis))
(defn b64url [^bytes bs] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))
(defn sha256 [^bytes bs] (.digest (MessageDigest/getInstance "SHA-256") bs))
(defn hex [^bytes bs] (apply str (map #(format "%02x" (bit-and % 0xff)) bs)))
(defn random-token [n] (let [bs (byte-array n)] (.nextBytes (SecureRandom.) bs) (b64url bs)))
(defn enc [s] (URLEncoder/encode (str s) "UTF-8"))
(defn form-encode [m] (str/join "&" (for [[k v] m :when (some? v)] (str (enc (name k)) "=" (enc v)))))
(defn parse-query [s]
  (into {} (for [kv (str/split (or s "") #"&") :when (seq kv)
                 :let [[k v] (str/split kv #"=" 2)]]
             [(URLDecoder/decode k "UTF-8") (URLDecoder/decode (or v "") "UTF-8")])))

(defn log [m]
  ;; spec 2-7/2-9: only op / status / code / reason, never tokens, codes, file ids or query strings.
  (println (json/generate-string (merge {:ts (str (Instant/now))} (select-keys m [:op :status :code :version :reason]))))
  (flush))

;; ---------------------------------------------------------------- rclone client

;; rclone's default Google Drive client (backend/drive/drive.go). The secret is
;; stored "obscured" there; reveal it the same way rclone does
;; (fs/config/obscure: AES-256-CTR with a fixed key, IV = first 16 bytes).
(def rclone-client-id "202264815644.apps.googleusercontent.com")
(def rclone-obscured-secret "eX8GpZTVx3vxMWVkuuBdDWmAUE6rGhTwVrvG9GhllYccSdj2-mvHVg")
(def rclone-crypt-key
  (byte-array (map unchecked-byte
                   [0x9c 0x93 0x5b 0x48 0x73 0x0a 0x55 0x4d 0x6b 0xfd 0x7c 0x63 0xc8 0x86 0xa9 0x2b
                    0xd3 0x90 0x19 0x8e 0xb8 0x12 0x8a 0xfb 0xf4 0xde 0x16 0x2b 0x8b 0x95 0xf6 0x38])))

(defn reveal [s]
  (let [bs (.decode (Base64/getUrlDecoder) ^String s)
        iv (java.util.Arrays/copyOfRange bs 0 16)
        ct (java.util.Arrays/copyOfRange bs 16 (alength bs))
        c (doto (Cipher/getInstance "AES/CTR/NoPadding")
            (.init Cipher/DECRYPT_MODE (SecretKeySpec. rclone-crypt-key "AES") (IvParameterSpec. iv)))]
    (String. (.doFinal c ct) "UTF-8")))

(def client (delay {:client_id rclone-client-id :client_secret (reveal rclone-obscured-secret)}))

;; ---------------------------------------------------------------- AWS SigV4 + SSM

(defn hmac [^bytes k ^String s]
  (let [m (Mac/getInstance "HmacSHA256")]
    (.init m (SecretKeySpec. k "HmacSHA256"))
    (.doFinal m (.getBytes s "UTF-8"))))

(def amz-date-fmt (.withZone (DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'") ZoneOffset/UTC))

(defn sigv4-headers
  "Signs a request (AWS Signature Version 4). `headers` must include host and
  every header to be signed (lower-case names). Returns the Authorization value."
  [{:keys [method path query headers payload access-key secret-key region service amz-date]}]
  (let [date (subs amz-date 0 8)
        names (sort (keys headers))
        canonical-headers (apply str (for [n names] (str n ":" (str/trim (get headers n)) "\n")))
        signed (str/join ";" names)
        canonical (str/join "\n" [method path (or query "") canonical-headers signed
                                  (hex (sha256 (.getBytes (str payload) "UTF-8")))])
        scope (str date "/" region "/" service "/aws4_request")
        to-sign (str/join "\n" ["AWS4-HMAC-SHA256" amz-date scope (hex (sha256 (.getBytes canonical "UTF-8")))])
        k (-> (.getBytes (str "AWS4" secret-key) "UTF-8")
              (hmac date) (hmac region) (hmac service) (hmac "aws4_request"))]
    (str "AWS4-HMAC-SHA256 Credential=" access-key "/" scope
         ", SignedHeaders=" signed ", Signature=" (hex (hmac k to-sign)))))

(defn ssm! [target body]
  (let [uri (URI. (:ssm-endpoint config))
        host (str (.getHost uri) (when (pos? (.getPort uri)) (str ":" (.getPort uri))))
        payload (json/generate-string body)
        amz-date (.format amz-date-fmt (Instant/now))
        headers {"content-type" "application/x-amz-json-1.1" "host" host
                 "x-amz-date" amz-date "x-amz-target" (str "AmazonSSM." target)}
        auth (sigv4-headers {:method "POST" :path "/" :query "" :headers headers :payload payload
                             :access-key (System/getenv "AWS_ACCESS_KEY_ID")
                             :secret-key (System/getenv "AWS_SECRET_ACCESS_KEY")
                             :region (:region config) :service "ssm" :amz-date amz-date})
        resp (http/post (str (:ssm-endpoint config) "/")
                        {:throw false :timeout 20000
                         :headers (-> headers (dissoc "host") (assoc "authorization" auth))
                         :body payload})]
    {:status (:status resp)
     :body (try (json/parse-string (:body resp) true) (catch Exception _ {}))}))

(defn param-status
  "Metadata only (WithDecryption=false): {:saved? :version :at} or {:error}."
  []
  (let [{:keys [status body]} (try (ssm! "GetParameter" {:Name (:param-name config) :WithDecryption false})
                                   (catch Exception _ {:status 0}))]
    (cond
      (= 200 status) {:saved? true :version (get-in body [:Parameter :Version])
                      :at (some-> (get-in body [:Parameter :LastModifiedDate]) double long (Instant/ofEpochSecond) str)}
      (and (= 400 status) (str/includes? (str (:__type body)) "ParameterNotFound")) {:saved? false}
      :else {:error true})))

;; ---------------------------------------------------------------- google

(defn google-form [url params]
  (let [resp (http/post url {:throw false :timeout 30000
                             :headers {"Content-Type" "application/x-www-form-urlencoded"}
                             :body (form-encode params)})]
    {:status (:status resp)
     :body (try (json/parse-string (:body resp) true) (catch Exception _ {}))}))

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
  "spec 2-9 (TD-03): Google error identifier from a non-200 body
  (error.errors[0].reason, else error.status), only when it is letters/_ and at
  most 40 chars. Messages, project numbers etc. are never returned."
  [raw-body]
  (let [b (try (json/parse-string (str raw-body) true) (catch Exception _ nil))
        r (when (map? b) (or (get-in b [:error :errors 0 :reason]) (get-in b [:error :status])))]
    (when (and (string? r) (re-matches #"[A-Za-z_]{1,40}" r)) r)))

(def rate-limit-reasons #{"rateLimitExceeded" "userRateLimitExceeded"})

(defn list-visible
  "spec 2-9: one files.list call in `corpora` (shared drives and trash
  included, pageSize 1). Returns {:count n} for a usable answer or
  {:fail reason :transient? bool} (reason has no secret: incomplete /
  next_page / http_<status>[:<google reason>] / bad_body / error). An empty
  answer counts as 0 only when Drive says the search was complete
  (incompleteSearch is exactly false) and there is no further page."
  [access-token corpora]
  (try
    (let [r (http/get (str (:google-api config) "/drive/v3/files?"
                           (form-encode {:pageSize 1 :fields "files(id),incompleteSearch,nextPageToken" :corpora corpora
                                         :includeItemsFromAllDrives true :supportsAllDrives true}))
                      {:throw false :timeout 10000 :headers {"Authorization" (str "Bearer " access-token)}})
          st (:status r)]
      (if (not= 200 st)
        (let [gr (google-reason (:body r))]
          {:fail (str "http_" st (when gr (str ":" gr)))
           :transient? (boolean (or (= 429 st) (<= 500 st 599) (and (= 403 st) (rate-limit-reasons gr))))})
        (let [body (try (json/parse-string (:body r) true) (catch Exception _ nil))
              {:keys [files incompleteSearch nextPageToken]} (when (map? body) body)]
          (cond
            (not (map? body)) {:fail "bad_body"}
            (and (some? files) (not (sequential? files))) {:fail "bad_body"}
            (seq files) {:count (count files)}
            (not (false? incompleteSearch)) {:fail "incomplete"}
            (not (str/blank? nextPageToken)) {:fail "next_page"}
            :else {:count 0}))))
    (catch Exception _ {:fail "error" :transient? true})))

(def list-attempts 4)
(def retry-base-ms (parse-long (env "RETRY_BASE_MS" "1000")))

(defn list-with-retry
  "spec 2-9 (TD-03): call list-visible up to list-attempts times, waiting
  retry-base-ms * 2^(n-1) between calls, while (retry? result) holds."
  [access-token corpora retry?]
  (loop [i 1]
    (let [res (list-visible access-token corpora)]
      (if (and (:fail res) (retry? res) (< i list-attempts))
        (do (log {:op "files_list" :status "retry" :reason (str corpora ":" (:fail res))})
            (Thread/sleep (* retry-base-ms (bit-shift-left 1 (dec i))))
            (recur (inc i)))
        res))))

(defn visibility
  "spec 2-9: :none (complete search, nothing visible), :visible, or
  [:failed reason]. Both corpora=user and corpora=allDrives (wider: every shared
  drive the user is a member of) must be complete empty searches; any hit
  blocks. user is retried only on transient failures (429 / 5xx / network /
  403 rate limit); allDrives on any failure. If either never gives a usable
  answer, saving is refused (cannot confirm). drives.list needs a broader
  scope than drive.file, so per-drive searches are not an option (CD-01)."
  [access-token]
  (let [u (list-with-retry access-token "user" :transient?)]
    (cond
      (:fail u) [:failed (str "user:" (:fail u))]
      (pos? (:count u)) :visible
      :else (let [a (list-with-retry access-token "allDrives" (constantly true))]
              (cond
                (:fail a) [:failed (str "allDrives:" (:fail a))]
                (pos? (:count a)) :visible
                :else :none)))))

;; ---------------------------------------------------------------- consent

(def pending (atom nil)) ;; {:state :verifier :created}
(def last-save (atom nil)) ;; {:version :at :account} of this process

(defn start-consent! []
  (let [st (random-token 24) verifier (random-token 48)
        challenge (b64url (sha256 (.getBytes ^String verifier "US-ASCII")))]
    (reset! pending {:state st :verifier verifier :created (now-ms)})
    (str (:google-auth-url config) "?"
         (form-encode {:client_id (:client_id @client) :redirect_uri redirect-uri
                       :response_type "code" :scope drive-file-scope
                       :access_type "offline" :prompt "consent"
                       :state st :code_challenge challenge :code_challenge_method "S256"}))))

(defn rclone-token-json [body]
  ;; rclone stores golang.org/x/oauth2 Token as JSON.
  (json/generate-string {:access_token (:access_token body)
                         :token_type (or (:token_type body) "Bearer")
                         :refresh_token (:refresh_token body)
                         :expiry (str (.plusSeconds (Instant/now) (long (or (:expires_in body) 3600))))}))

(defn finish-consent!
  "spec 2-4..2-6, 2-9. Returns [:ok {:version :account}] or [:error code]
  ([:error code reason] for visibility_check_failed, reason has no secret)."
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
          (let [{:keys [status body]} (try (google-form (:google-token-url config)
                                                        {:grant_type "authorization_code" :code (get params "code")
                                                         :code_verifier (:verifier p) :redirect_uri redirect-uri
                                                         :client_id (:client_id @client)
                                                         :client_secret (:client_secret @client)})
                                           (catch Exception _ {:status 0 :body {}}))]
            (cond
              (not (and (= 200 status) (:refresh_token body)))
              [:error "exchange_failed"]

              (not (drive-file-only? (:scope body)))
              [:error "scope_not_drive_file"]

              :else
              (let [v (visibility (:access_token body))]
                (cond
                  ;; never revoked: spec 2-10 (shared rclone client).
                  (vector? v) [:error "visibility_check_failed" (second v)]
                  (= :visible v) [:error "existing_files_visible"]
                  :else
              (let [{s :status b :body} (try (ssm! "PutParameter" {:Name (:param-name config) :Type "SecureString"
                                                                    :Overwrite true :Value (rclone-token-json body)})
                                             (catch Exception _ {:status 0}))]
                (if (= 200 s)
                  (let [saved {:version (:Version b) :at (str (Instant/now)) :account (account-email (:access_token body))}]
                    (reset! last-save saved)
                    [:ok saved])
                  [:error "ssm_failed"])))))))))))

;; ---------------------------------------------------------------- page

(def csrf (random-token 24))

(defn h [s] (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;") (str/replace "\"" "&quot;")))

(def messages
  {"started" "Google の同意画面を新しいタブで開きました。同意後に表示される http://127.0.0.1:53682/... の URL を下の欄に貼ってください。"
   "invalid_redirect_url" "URL が読めません。同意後のアドレスバーの URL（http://127.0.0.1:53682/?state=...）をそのまま貼ってください。"
   "no_pending_consent" "同意を始めていないか、すでに使われた URL です。「Google の同意画面を開く」からやり直してください。"
   "consent_denied" "同意が拒否されました。保存していません。"
   "state_mismatch" "この URL は今の同意のものではありません。最初からやり直してください。"
   "state_expired" "同意の期限（10 分）が切れました。最初からやり直してください。"
   "exchange_failed" "Google との交換に失敗しました。保存していません。最初からやり直してください。"
   "scope_not_drive_file" "drive.file 以外の Drive 権限が含まれていたため、保存していません（既存の rclone 利用を壊さないよう Google 側の許可は取り消していません）。"
   "ssm_failed" "SSM への保存に失敗しました。受け取った許可は保存せず捨てました。"
   "existing_files_visible" "この許可では既存の Drive ファイル（以前 rclone で作ったもの等）が見えるため、試験専用にならず保存していません。既存の rclone 利用を壊さないよう Google 側の許可は取り消していません。"
   "visibility_check_failed" "既存ファイルが見えないこと（Drive 全体を探し終えたこと）を確認できなかったため、保存していません。最初からやり直してください。"})

(defn page [& [{:keys [msg reason status ok]}]]
  (let [ps (param-status)
        ls @last-save]
    {:status (or status 200)
     :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-store"
               "Referrer-Policy" "no-referrer" "X-Frame-Options" "DENY"
               "Content-Security-Policy" "default-src 'none'; style-src 'unsafe-inline'; form-action 'self' https://accounts.google.com"}
     :body (str "<!doctype html><html lang=ja><meta charset=utf-8><meta name=viewport content='width=device-width'>"
                "<title>Longhorn Drive 試験の同意</title><body style='font-family:sans-serif;max-width:46em;margin:1em auto;padding:0 1em'>"
                "<h1>Longhorn → Google Drive 試験（BOXP-869）の同意</h1>"
                (when ok (str "<p style='padding:.5em;background:#efe'>保存しました（version " (h (:version ok))
                              "、" (h (:at ok)) (when (:account ok) (str "、" (h (:account ok)))) "）。このページは閉じてかまいません。</p>"))
                (when msg (str "<p style='padding:.5em;background:#eef'>" (h (messages msg msg))
                               (when reason (str "（理由コード: " (h reason) "）")) "</p>"))
                "<ul><li>保存先: SSM SecureString <code>" (h (:param-name config)) "</code> — "
                (cond (:error ps) "状態を確認できません"
                      (:saved? ps) (str "保存済み（version " (h (:version ps)) "、" (h (:at ps)) "）")
                      :else "未保存")
                (when ls (str "<li>このページで最後に保存: version " (h (:version ls)) "、" (h (:at ls))
                              (when (:account ls) (str "、" (h (:account ls))))))
                "<li>権限: Google Drive の <b>drive.file</b> だけ（rclone が作ったファイルだけ見える）。保存前に、この許可で見えるファイルが 0 件であることを確かめます（1 件でもあれば保存しません）。"
                "<li>トークンはこの画面にもログにも出ません。</ul>"
                "<h2>1. Google の同意画面を開く</h2>"
                "<form method=post action=/consent/start target=_blank><input type=hidden name=csrf value=" csrf ">"
                "<button>Google の同意画面を開く</button></form>"
                "<p>個人の Google アカウントで「rclone」に Drive の一部（このアプリで作成したファイル）へのアクセスを許可してください。</p>"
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
      (and (= m :get) (= uri "/healthz")) {:status 200 :body "ok"}
      (and (:require-access-header config) (str/blank? (get-in req [:headers "cf-access-jwt-assertion"])))
      {:status 403 :body "forbidden"}
      (and (= m :get) (= uri "/")) (page)
      (not= m :post) {:status 404 :body "not found"}
      (not= csrf (get form "csrf")) {:status 403 :body "csrf"}
      (= uri "/consent/start") (let [url (start-consent!)]
                                 (log {:op "consent/start" :status 303})
                                 {:status 303 :headers {"Location" url "Cache-Control" "no-store" "Referrer-Policy" "no-referrer"}})
      (= uri "/consent/finish") (let [[k v reason] (finish-consent! (get form "redirect"))]
                                  (if (= k :ok)
                                    (do (log {:op "consent/finish" :status 200 :code "saved" :version (:version v)})
                                        (page {:ok v}))
                                    (do (log (cond-> {:op "consent/finish" :status 400 :code v} reason (assoc :reason reason)))
                                        (page {:msg v :reason reason :status 400}))))
      :else {:status 404 :body "not found"})))

(defn handler
  "spec 2-1: /healthz is answered outside the lock, so a consent request that is
  slow because of 2-9 retries never makes the liveness probe wait (and restart
  the Pod mid-save). Everything else is handled one at a time."
  [req]
  (if (and (= :get (:request-method req)) (= "/healthz" (:uri req)))
    {:status 200 :body "ok"}
    (locking lock (handler* req))))

;; ---------------------------------------------------------------- cleanup

(defn cleanup!
  "spec §2-10/§4: delete the parameter only. Never revoke at Google (that would
  remove the account's whole grant to the shared rclone client)."
  []
  (let [{:keys [status body]} (try (ssm! "DeleteParameter" {:Name (:param-name config)})
                                   (catch Exception _ {:status 0}))]
    (cond
      (= 200 status) (do (log {:op "cleanup/delete" :status 200 :code "deleted"}) 0)
      (and (= 400 status) (str/includes? (str (:__type body)) "ParameterNotFound"))
      (do (log {:op "cleanup/delete" :status 200 :code "not_found"}) 0)
      :else (do (log {:op "cleanup/delete" :status status :code "ssm_failed"}) 1))))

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
