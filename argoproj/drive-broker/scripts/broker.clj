;; BOXP-815: Google Drive broker for Hermes and the Task Board runner.
;; 仕様: Obsidian Projects/google-drive-broker/spec.md（現行仕様）。
;;
;; - API (port 8080): callers authenticate with a Kubernetes ServiceAccount
;;   projected token (audience "drive-broker"), checked by TokenReview.
;;   Only six operations exist: status, search, get, read, create, update
;;   (name/content). There is no route for delete, trash, permissions, copy,
;;   move or publishing.
;;   BOXP-886 adds large transfers in 8 MiB pieces (spec 2-18〜2-22): a resumable upload
;;   of a new file (POST/GET/PUT /v1/uploads) and ranged download (GET /v1/files/ID/media).
;; - Admin (port 8081): reachable only from the k8s cloudflared (Cloudflare
;;   Access). Used by the Owner to paste the OAuth client JSON, start consent
;;   and paste the localhost redirect URL. The first consented account is
;;   pinned.
;; - The Google refresh token, client secret and access tokens never leave this
;;   process except to Google and to the Secret drive-broker-state.
(ns drive-broker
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
  {:port (parse-long (env "PORT" "8080"))
   :admin-port (parse-long (env "ADMIN_PORT" "8081"))
   :google-api (env "GOOGLE_API_BASE" "https://www.googleapis.com")
   :google-token-url (env "GOOGLE_TOKEN_URL" "https://oauth2.googleapis.com/token")
   :google-revoke-url (env "GOOGLE_REVOKE_URL" "https://oauth2.googleapis.com/revoke")
   :google-auth-url (env "GOOGLE_AUTH_URL" "https://accounts.google.com/o/oauth2/v2/auth")
   :k8s-api (env "K8S_API" "https://kubernetes.default.svc")
   :k8s-token-file (env "K8S_TOKEN_FILE" "/var/run/secrets/kubernetes.io/serviceaccount/token")
   :k8s-ca-file (env "K8S_CA_FILE" "/var/run/secrets/kubernetes.io/serviceaccount/ca.crt")
   :namespace (env "POD_NAMESPACE" "drive-broker")
   :state-secret (env "STATE_SECRET" "drive-broker-state")
   :audience (env "TOKEN_AUDIENCE" "drive-broker")
   :require-access-header (not= "false" (env "ADMIN_REQUIRE_ACCESS_HEADER" "true"))
   :write-limit (parse-long (env "WRITE_LIMIT" "20"))
   :write-window-ms (* 1000 (parse-long (env "WRITE_WINDOW_SECONDS" "600")))
   :pending-ttl-ms (* 1000 (parse-long (env "PENDING_TTL_SECONDS" "600")))
   :max-bytes (parse-long (env "MAX_CONTENT_BYTES" (str (* 5 1024 1024))))
   ;; spec 2-18〜2-21 (BOXP-886): large transfers in fixed-size pieces.
   :chunk-bytes (parse-long (env "TRANSFER_CHUNK_BYTES" (str (* 8 1024 1024))))
   :transfer-slots (parse-long (env "TRANSFER_SLOTS" "2"))
   ;; spec 2-18: chunk uploads beyond slots + queue are refused before their body is touched
   :transfer-queue (parse-long (env "TRANSFER_QUEUE" "2"))
   :api-threads (parse-long (env "API_THREADS" "4"))
   :api-queue (parse-long (env "API_QUEUE" "8"))
   :transfer-wait-ms (* 1000 (parse-long (env "TRANSFER_WAIT_SECONDS" "30")))
   :transfer-timeout-ms (* 1000 (parse-long (env "TRANSFER_TIMEOUT_SECONDS" "120")))
   :max-upload-bytes (parse-long (env "MAX_UPLOAD_BYTES" (str (* 50 1024 1024 1024))))
   :quota-reserve-bytes (parse-long (env "QUOTA_RESERVE_BYTES" (str (* 2 1024 1024 1024))))
   :max-active-uploads (parse-long (env "MAX_ACTIVE_UPLOADS" "3"))
   :upload-idle-ms (* 1000 (parse-long (env "UPLOAD_IDLE_SECONDS" "86400")))
   :upload-done-ms (* 1000 (parse-long (env "UPLOAD_DONE_KEEP_SECONDS" "3600")))})

;; Google resumable uploads accept pieces in multiples of 256 KiB (except the last).
(def upload-quantum (* 256 1024))
(when-not (and (pos? (:chunk-bytes config)) (zero? (mod (:chunk-bytes config) upload-quantum)))
  (throw (ex-info "TRANSFER_CHUNK_BYTES must be a positive multiple of 256 KiB" {})))

(def drive-scope "https://www.googleapis.com/auth/drive")
(def redirect-uri "http://localhost:1")

;; spec 2-1: allowed callers (Kubernetes username -> client name)
(def allowed-callers
  {"system:serviceaccount:hermes-agent:default" "hermes"
   "system:serviceaccount:codex-workspace:codex-workspace" "runner"})

;; ---------------------------------------------------------------- utils

(defn now-ms [] (System/currentTimeMillis))
(defn b64 [^bytes bs] (.encodeToString (Base64/getEncoder) bs))
(defn unb64 [^String s] (.decode (Base64/getDecoder) s))
(defn b64url [^bytes bs] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))
(defn sha256 [^bytes bs] (.digest (MessageDigest/getInstance "SHA-256") bs))
(defn random-token [n] (let [bs (byte-array n)] (.nextBytes (SecureRandom.) bs) (b64url bs)))
(defn enc [s] (URLEncoder/encode (str s) "UTF-8"))
(defn dec* [s] (URLDecoder/decode (str s) "UTF-8"))
(defn form-encode [m] (str/join "&" (for [[k v] m :when (some? v)] (str (enc (name k)) "=" (enc v)))))
(defn parse-query [s]
  (into {} (for [kv (str/split (or s "") #"&") :when (seq kv)
                 :let [[k v] (str/split kv #"=" 2)]]
             [(dec* k) (dec* (or v ""))])))

(defn audit [m]
  ;; spec 2-14: no content, names, queries or tokens.
  (println (json/generate-string (merge {:ts (str (Instant/now))} m)))
  (flush))

(defn json-resp [status body]
  {:status status :headers {"Content-Type" "application/json; charset=utf-8"}
   :body (json/generate-string body)})

(defn err [status code & [extra]] (json-resp status (merge {:error code} extra)))

(defn mask-email [s]
  (when s
    (let [[u d] (str/split s #"@" 2)]
      (str (subs u 0 (min 2 (count u))) "***@" d))))

;; ---------------------------------------------------------------- k8s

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

(defn k8s-token [] (str/trim (slurp (:k8s-token-file config))))

(defn k8s [method path & [body]]
  (let [resp (http/request {:method method :uri (str (:k8s-api config) path)
                            :client @k8s-client :throw false
                            :headers (cond-> {"Authorization" (str "Bearer " (k8s-token))
                                              "Accept" "application/json"}
                                       body (assoc "Content-Type" "application/json"))
                            :body (some-> body json/generate-string)})]
    {:status (:status resp)
     :body (try (json/parse-string (:body resp)) (catch Exception _ nil))}))

(def review-cache (atom {}))

(defn token-review
  "Returns the Kubernetes username for a valid token with our audience, else nil."
  [token]
  (let [k (b64 (sha256 (.getBytes ^String token "UTF-8")))
        hit (get @review-cache k)]
    (if (and hit (> (:until hit) (now-ms)))
      (:user hit)
      (let [{:keys [status body]} (k8s :post "/apis/authentication.k8s.io/v1/tokenreviews"
                                       {"apiVersion" "authentication.k8s.io/v1" "kind" "TokenReview"
                                        "spec" {"token" token "audiences" [(:audience config)]}})
            st (get body "status")
            user (when (and (<= 200 status 299) (true? (get st "authenticated"))
                            (some #{(:audience config)} (get st "audiences")))
                   (get-in st ["user" "username"]))]
        (when user
          (swap! review-cache (fn [m] (-> (into {} (filter (fn [[_ v]] (> (:until v) (now-ms)))) m)
                                          (assoc k {:user user :until (+ (now-ms) 60000)})))))
        user))))

;; ---------------------------------------------------------------- state (Secret)

(def state (atom nil))        ;; {:client {...} :refresh-token s :account s :scopes [..] :bound-at s}
(def next-client (atom nil))  ;; client JSON pasted while already bound (used by the next consent)
(def pending (atom nil))      ;; {:state s :verifier s :created ms :client {...}}
(def access (atom nil))       ;; {:token s :expires ms}
(def refresh-failed (atom false))

(def secret-path (delay (str "/api/v1/namespaces/" (:namespace config) "/secrets/" (:state-secret config))))

(defn load-state! []
  (let [{:keys [status body]} (k8s :get @secret-path)]
    (cond
      (= 200 status) (reset! state (some-> (get-in body ["data" "state"]) unb64 (String. "UTF-8")
                                           (json/parse-string true)))
      (= 404 status) (reset! state nil)
      :else (throw (ex-info "cannot read state secret" {:status status})))))

(defn save-state! [st]
  (let [data {"state" (b64 (.getBytes (json/generate-string st) "UTF-8"))}
        {:keys [status body]} (k8s :get @secret-path)
        resp (cond
               (= 200 status)
               (k8s :put @secret-path (assoc body "data" data))
               (= 404 status)
               (k8s :post (str "/api/v1/namespaces/" (:namespace config) "/secrets")
                    {"apiVersion" "v1" "kind" "Secret" "type" "Opaque"
                     "metadata" {"name" (:state-secret config) "namespace" (:namespace config)}
                     "data" data})
               :else {:status status})]
    (when-not (<= 200 (:status resp) 299)
      (throw (ex-info "cannot write state secret" {:status (:status resp)})))
    (reset! state st)))

;; ---------------------------------------------------------------- google

(defn google-form [url params]
  (let [resp (http/post url {:throw false
                             :headers {"Content-Type" "application/x-www-form-urlencoded"}
                             :body (form-encode params)})]
    {:status (:status resp)
     :body (try (json/parse-string (:body resp) true) (catch Exception _ {}))}))

(def token-lock (Object.))
(defn access-token! []
  (locking token-lock
  (let [a @access]
    (if (and a (> (:expires a) (+ (now-ms) 60000)))
      (:token a)
      (let [{:keys [client refresh-token]} @state
            {:keys [status body]} (google-form (:google-token-url config)
                                               {:grant_type "refresh_token"
                                                :client_id (:client_id client)
                                                :client_secret (:client_secret client)
                                                :refresh_token refresh-token})]
        (if (and (= 200 status) (:access_token body))
          (do (reset! refresh-failed false)
              (reset! access {:token (:access_token body)
                              :expires (+ (now-ms) (* 1000 (or (:expires_in body) 3600)))})
              (:access_token body))
          (do (reset! refresh-failed true)
              (reset! access nil)
              nil)))))))

;; resumable uploads answer 308 (Resume Incomplete) without Location: never follow it.
(def no-redirect-client (delay (http/client {:follow-redirects :never})))

(defn connected? [](boolean (and (:refresh-token @state) (:client @state))))

(def error-body-limit (* 64 1024))

(defn read-bounded
  "Reads at most limit bytes from in and closes it. Returns [bytes over?]; over? is true when the
  stream had more (the rest is never read: closing aborts the connection, spec 2-21)."
  [^java.io.InputStream in limit]
  (with-open [in in]
    (let [bs (.readNBytes in (int (inc limit)))]
      (if (> (alength bs) limit)
        [(java.util.Arrays/copyOf bs (int limit)) true]
        [bs false]))))

(defn gapi
  "Calls the Drive API. opts: :method :path :query :json :body :content-type :as-bytes
  and for large transfers (BOXP-886) :url (absolute, the resumable session) :headers :timeout
  :max-bytes (stream the body and read at most this much of a 2xx body, 64 KiB of an error body;
  :over-limit true when Google sent more, spec 2-21)."
  [{:keys [method path query json body content-type as-bytes url headers timeout max-bytes]}]
  (if-let [tok (access-token!)]
    (let [resp (http/request (cond-> {:method (or method :get)
                                      :uri (or url (str (:google-api config) path (when (seq query) (str "?" (form-encode query)))))
                                      :throw false
                                      :as (cond max-bytes :stream as-bytes :bytes :else :string)
                                      :headers (cond-> (merge {"Authorization" (str "Bearer " tok)} headers)
                                                 json (assoc "Content-Type" "application/json; charset=utf-8")
                                                 content-type (assoc "Content-Type" content-type))
                                      :body (cond json (json/generate-string json) :else body)}
                               url (assoc :client @no-redirect-client)
                               timeout (assoc :timeout timeout)))]
      (let [ok? (<= 200 (:status resp) 299)
            [raw over?] (if max-bytes (read-bounded (:body resp) (if ok? max-bytes error-body-limit)) [(:body resp) false])
            resp (assoc resp :body raw)]
      {:status (:status resp) :headers (:headers resp) :raw (:body resp) :over-limit over?
       :body (when (or (not as-bytes) (not ok?))
               ;; error bodies are JSON even for byte downloads (spec 2-6, 2-10 need the reason)
               (try (json/parse-string (if (bytes? (:body resp)) (String. ^bytes (:body resp) "UTF-8") (:body resp)) true)
                    (catch Exception _ nil)))}))
    {:status 503 :not-connected true}))

(defn google-error-resp [{:keys [status body not-connected]}]
  (if not-connected
    (err 503 "not_connected" {:reason "refresh_failed"})
    ;; spec 2-10: same status family, only Google's reason
    (err (if (<= 400 status 599) status 502) "google_error"
         {:status status
          :reason (or (get-in body [:error :errors 0 :reason]) (get-in body [:error :status]))})))

(def file-fields "id,name,mimeType,modifiedTime,size,parents,webViewLink,trashed,md5Checksum,sha256Checksum")

;; spec 2-7: the version we hand out (and compare expectedVersion with) is Drive's
;; modifiedTime. Drive's own version number also moves on server-side processing
;; unrelated to content (seen: 1 -> 3 right after create), which made a create-then-update
;; with the returned version fail with a false 409.
(defn pub [m] (if (map? m) (-> m (dissoc :version) (cond-> (:modifiedTime m) (assoc :version (:modifiedTime m)))) m))

;; ---------------------------------------------------------------- policy (pure)

(def file-id-re #"[A-Za-z0-9_-]{1,200}")

(defn q-literal [s] (str "'" (-> (str s) (str/replace "\\" "\\\\") (str/replace "'" "\\'")) "'"))

(defn build-query
  "spec 2-5: AND of the given filters plus trashed = false."
  [{:strs [query name parentId mimeType q]}]
  (str/join " and "
            (concat
             (when (seq q) [(str "(" q ")")])
             (when (seq query) [(str "fullText contains " (q-literal query))])
             (when (seq name) [(str "name contains " (q-literal name))])
             (when (seq parentId) [(str (q-literal parentId) " in parents")])
             (when (seq mimeType) [(str "mimeType = " (q-literal mimeType))])
             ["trashed = false"])))

(def update-keys #{"name" "content" "contentBase64" "mimeType" "expectedVersion"})
(def create-keys #{"name" "parentId" "mimeType" "content" "contentBase64" "convertTo" "folder"})

(defn forbidden-keys [body allowed] (sort (remove allowed (keys body))))

(defn write-allowed?
  "spec 2-8: pure check over timestamps. Returns [allowed? new-timestamps]."
  [stamps now limit window]
  (let [recent (filterv #(> % (- now window)) stamps)]
    (if (< (count recent) limit) [true (conj recent now)] [false recent])))

(def writes (atom {}))

(defn take-write-slot! [client]
  (let [res (atom nil)]
    (swap! writes (fn [m]
                    (let [[ok stamps] (write-allowed? (get m client []) (now-ms)
                                                      (:write-limit config) (:write-window-ms config))]
                      (reset! res ok)
                      (assoc m client stamps))))
    @res))

;; spec 2-6 / 2-15: Google 形式ごとの変換表。Drive が対応する形式（about.exportFormats /
;; importFormats）のうち broker が使うものだけを並べ、表に無い組み合わせは Google へ送らずに断る。
(def native-formats
  {"application/vnd.google-apps.document"
   {:export "text/markdown"
    :import ["text/markdown" "text/plain" "text/html"
             "application/vnd.openxmlformats-officedocument.wordprocessingml.document"]}
   "application/vnd.google-apps.spreadsheet"
   {:export "text/csv"
    :import ["text/csv" "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"]}
   "application/vnd.google-apps.presentation"
   ;; Drive はスライドへの text/plain 取り込みに対応しない。pptx だけ（既定なし）。
   {:export "text/plain"
    :import-only-explicit true
    :import ["application/vnd.openxmlformats-officedocument.presentationml.presentation"]}})

(defn export-type [mime] (get-in native-formats [mime :export]))

(defn import-type
  "spec 2-15: 既存の Google 形式ファイルへ中身を書くときの media type。表に無ければ nil。"
  [file-mime requested]
  (let [{:keys [import import-only-explicit]} (get native-formats file-mime)]
    (cond
      requested (some #{requested} import)
      import-only-explicit nil
      :else (first import))))

(defn textual? [mime]
  (boolean (and mime (or (str/starts-with? mime "text/")
                         (#{"application/json" "application/xml" "application/x-yaml"} mime)))))

(defn content-bytes
  "Returns [bytes nil] or [nil error-response]."
  [{:strs [content contentBase64]}]
  (cond
    (and content contentBase64) [nil (err 400 "content_and_contentBase64")]
    (string? content) [(.getBytes ^String content "UTF-8") nil]
    (string? contentBase64) (try [(unb64 contentBase64) nil]
                                 (catch Exception _ [nil (err 400 "invalid_base64")]))
    (some? content) [nil (err 400 "invalid_content")]
    :else [nil nil]))

(defn multipart [meta ^bytes data mime]
  (let [boundary (str "drive-broker-" (random-token 12))
        out (java.io.ByteArrayOutputStream.)
        w (fn [^String s] (.write out (.getBytes s "UTF-8")))]
    (w (str "--" boundary "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n"))
    (w (json/generate-string meta))
    (w (str "\r\n--" boundary "\r\nContent-Type: " mime "\r\n\r\n"))
    (.write out data)
    (w (str "\r\n--" boundary "--\r\n"))
    [(.toByteArray out) (str "multipart/related; boundary=" boundary)]))

;; ---------------------------------------------------------------- API handlers

(defn read-json-body [req]
  (try
    (let [b (some-> (:body req) slurp)]
      (if (str/blank? b) {} (let [v (json/parse-string b)] (if (map? v) v ::bad))))
    (catch Exception _ ::bad)))

(defn h-status [_ _]
  (json-resp 200 (cond-> {:connected (and (connected?) (not @refresh-failed))
                          :account (mask-email (:account @state))
                          :scopes (:scopes @state)}
                   (and (connected?) (:bound-at @state)) (assoc :boundAt (:bound-at @state))
                   (and (connected?) @refresh-failed) (assoc :reason "refresh_failed"))))

(defn h-search [req _]
  (let [params (parse-query (:query-string req))
        size (min 50 (max 1 (or (some-> (get params "limit") parse-long) 20)))
        r (gapi {:path "/drive/v3/files"
                 :query (cond-> {:q (build-query params) :pageSize size
                                 :fields (str "nextPageToken,files(" file-fields ")")
                                 :orderBy "modifiedTime desc"}
                          (seq (get params "pageToken")) (assoc :pageToken (get params "pageToken")))})]
    (if (= 200 (:status r))
      (json-resp 200 {:files (mapv pub (get-in r [:body :files])) :nextPageToken (get-in r [:body :nextPageToken])})
      (google-error-resp r))))

(defn get-meta [id]
  (let [r (gapi {:path (str "/drive/v3/files/" id) :query {:fields file-fields}})]
    (if (= 200 (:status r)) (update r :body pub) r)))

(defn h-get [_ id]
  (let [r (get-meta id)]
    (if (= 200 (:status r)) (json-resp 200 (:body r)) (google-error-resp r))))

(defn h-read [_ id]
  (let [m (get-meta id)]
    (if (not= 200 (:status m))
      (google-error-resp m)
      (let [{:keys [mimeType size] :as meta} (:body m)]
        (cond
          (= mimeType "application/vnd.google-apps.folder") (err 400 "is_folder")
          (export-type mimeType)
          (let [et (export-type mimeType)
                r (gapi {:path (str "/drive/v3/files/" id "/export") :query {:mimeType et} :as-bytes true})]
            (cond
              ;; spec 2-6: Google refuses exports over 10 MB; report it as our too_large
              (= "exportSizeLimitExceeded" (get-in r [:body :error :errors 0 :reason]))
              (err 413 "too_large" {:maxBytes (:max-bytes config)})
              (not= 200 (:status r)) (google-error-resp r)
              ;; spec 2-6: the 5 MiB limit applies to the exported result too
              (> (alength ^bytes (:raw r)) (:max-bytes config)) (err 413 "too_large" {:maxBytes (:max-bytes config)})
              :else (json-resp 200 {:file meta :contentType et :content (String. ^bytes (:raw r) "UTF-8")})))
          (str/starts-with? (str mimeType) "application/vnd.google-apps.") (err 415 "unsupported_export")
          (> (or (some-> size parse-long) 0) (:max-bytes config)) (err 413 "too_large" {:maxBytes (:max-bytes config)})
          :else
          (let [r (gapi {:path (str "/drive/v3/files/" id) :query {:alt "media"} :as-bytes true})
                ^bytes bs (:raw r)]
            (cond
              (not= 200 (:status r)) (google-error-resp r)
              (> (alength bs) (:max-bytes config)) (err 413 "too_large" {:maxBytes (:max-bytes config)})
              (textual? mimeType) (json-resp 200 {:file meta :contentType mimeType :content (String. bs "UTF-8")})
              :else (json-resp 200 {:file meta :contentType mimeType :contentBase64 (b64 bs)}))))))))

(defn h-create [req client]
  (let [body (read-json-body req)]
    (if (= ::bad body)
      (err 400 "invalid_json")
      (let [bad (forbidden-keys body create-keys)
            [data cerr] (content-bytes body)
            {:strs [name parentId mimeType convertTo folder]} body]
        (cond
          (seq bad) (err 400 "forbidden_field" {:fields bad})
          cerr cerr
          (not (and (string? name) (seq (str/trim name)))) (err 400 "name_required")
          (and parentId (not (re-matches file-id-re (str parentId)))) (err 400 "invalid_parent")
          (and convertTo (not= "document" convertTo)) (err 400 "unsupported_convert")
          (and folder (or data convertTo)) (err 400 "folder_has_no_content")
          (and data (> (alength ^bytes data) (:max-bytes config))) (err 413 "too_large")
          (not (take-write-slot! client)) (err 429 "write_rate_limited")
          :else
          (let [meta (cond-> {:name name}
                       parentId (assoc :parents [parentId])
                       folder (assoc :mimeType "application/vnd.google-apps.folder")
                       (= "document" convertTo) (assoc :mimeType "application/vnd.google-apps.document")
                       (and mimeType (not folder) (not convertTo)) (assoc :mimeType mimeType))
                media-type (cond (= "document" convertTo) "text/markdown"
                                 mimeType mimeType
                                 :else "text/plain")
                r (if data
                    (let [[bs ct] (multipart meta data media-type)]
                      (gapi {:method :post :path "/upload/drive/v3/files"
                             :query {:uploadType "multipart" :fields file-fields}
                             :body bs :content-type ct}))
                    (gapi {:method :post :path "/drive/v3/files" :query {:fields file-fields} :json meta}))]
            (if (= 200 (:status r)) (json-resp 200 (pub (:body r))) (google-error-resp r))))))))

;; spec 2-7: one lock per fileId spans the version check and the PATCH, so two
;; broker callers (hermes / runner) cannot both pass the same expectedVersion.
;; Drive v3 has no conditional write, so an edit made outside the broker between
;; the check and the PATCH is not detected (spec 2-7 states this limit).
;; spec 2-12 / 2-16: 連携状態（client・保留中の同意・Secret）を変える管理操作と、access token の
;; 更新は、それぞれ 1 つの鍵で直列にする（確かめてから書く処理を割り込ませない）。
(def file-locks (atom {}))
(defn file-lock [id] (get (swap! file-locks update id #(or % (Object.))) id))

(defn h-update [req client id]
  (let [body (read-json-body req)]
    (if (= ::bad body)
      (err 400 "invalid_json")
      (let [bad (forbidden-keys body update-keys)
            [data cerr] (content-bytes body)
            {:strs [name mimeType expectedVersion]} body]
        (cond
          (seq bad) (err 400 "forbidden_field" {:fields bad})
          cerr cerr
          (and (nil? data) (nil? name)) (err 400 "nothing_to_update")
          (and (some? name) (not (and (string? name) (seq (str/trim name))))) (err 400 "invalid_name")
          (and data (> (alength ^bytes data) (:max-bytes config))) (err 413 "too_large")
          :else
          (locking (file-lock id)
           (let [m (get-meta id)]
            (cond
              (not= 200 (:status m)) (google-error-resp m)
              (true? (get-in m [:body :trashed])) (err 409 "trashed")
              (and expectedVersion (not= (str expectedVersion) (str (get-in m [:body :version]))))
              (err 409 "version_conflict" {:version (get-in m [:body :version])})
              (and data (= "application/vnd.google-apps.folder" (get-in m [:body :mimeType]))) (err 400 "is_folder")
              (and data (str/starts-with? (str (get-in m [:body :mimeType])) "application/vnd.google-apps.")
                   (nil? (import-type (get-in m [:body :mimeType]) mimeType)))
              (err 415 "unsupported_import" {:accepted (get-in native-formats [(get-in m [:body :mimeType]) :import] [])})
              (not (take-write-slot! client)) (err 429 "write_rate_limited")
              :else
              (let [fmime (get-in m [:body :mimeType])
                    media-type (cond (str/starts-with? (str fmime) "application/vnd.google-apps.") (import-type fmime mimeType)
                                     mimeType mimeType
                                     :else fmime)
                    meta (cond-> {} name (assoc :name name))
                    r (if data
                        (let [[bs ct] (multipart meta data media-type)]
                          (gapi {:method :patch :path (str "/upload/drive/v3/files/" id)
                                 :query {:uploadType "multipart" :fields file-fields}
                                 :body bs :content-type ct}))
                        (gapi {:method :patch :path (str "/drive/v3/files/" id)
                               :query {:fields file-fields} :json meta}))]
                (if (= 200 (:status r))
                  (json-resp 200 (assoc (pub (:body r)) :previousVersion (get-in m [:body :version])))
                  (google-error-resp r)))))))))))

;; ---------------------------------------------------------------- large transfers (spec 2-18〜2-21, BOXP-886)
;;
;; Upload: Google resumable upload relayed piece by piece. The session URL Google returns is
;; itself a credential for that upload, so it stays in this map only (not in responses, logs
;; or the Secret). A broker restart forgets it; the caller starts over (Drive shows nothing
;; until the last piece is accepted).
;; Download: one Range request per call, at most chunk-bytes.

(def uploads (atom {}))  ;; uploadId -> {:client :session :size :offset (nil = unknown) :touched :lock :done :done-at}
(def upload-id-re #"[A-Za-z0-9_-]{16,64}")
(def transfer-slots (java.util.concurrent.Semaphore. (int (:transfer-slots config)) true))

(defmacro with-transfer-slot
  "spec 2-18: at most TRANSFER_SLOTS piece requests at once; wait up to TRANSFER_WAIT_SECONDS."
  [& body]
  `(if (.tryAcquire transfer-slots (long (:transfer-wait-ms config)) java.util.concurrent.TimeUnit/MILLISECONDS)
     (try ~@body (finally (.release transfer-slots)))
     (err 429 "transfer_busy")))

(defn prune-uploads! []
  (let [now (now-ms)]
    (swap! uploads (fn [m] (into {} (remove (fn [[_ u]] (if (:done u)
                                                         (> (- now (:done-at u)) (:upload-done-ms config))
                                                         (> (- now (:touched u)) (:upload-idle-ms config))))
                                            m))))))

(defn get-upload [client uid]
  (prune-uploads!)
  (let [u (get @uploads uid)] (when (= client (:client u)) u)))

(def upload-keys #{"name" "parentId" "mimeType" "size" "clientKey"})
(def client-key-re #"[0-9a-f]{32}")
;; spec 2-19: the quota check and the registration of a new upload happen under one lock,
;; so that two starts cannot both count the same free space.
(def upload-start-lock (Object.))

(defn parse-long* [v] (cond (integer? v) (long v) (string? v) (parse-long v) :else nil))

(defn reserved-bytes
  "spec 2-19: sizes of unfinished uploads (all callers). Drive counts them in usage only when complete."
  []
  (prune-uploads!)
  (reduce + 0 (keep #(when-not (:done %) (:size %)) (vals @uploads))))

(defn find-finished-upload
  "spec 2-19: a non-trashed file carrying appProperties.driveBrokerUpload = key and the same size,
  i.e. an earlier upload with this clientKey whose completion record was lost (broker restart).
  Returns the public file map, nil when there is none, or [:failed resp]."
  [key size]
  (let [r (gapi {:path "/drive/v3/files"
                 :query {:q (str "appProperties has { key='driveBrokerUpload' and value='" key "' } and trashed=false")
                         :pageSize 10 :fields (str "files(" file-fields ")")}})]
    (if (not= 200 (:status r))
      [:failed r]
      (some #(when (= size (parse-long* (:size %))) (pub %)) (get-in r [:body :files])))))

(declare upload-view)

(defn known-upload
  "spec 2-19: an upload this caller already started with this clientKey and size (its start answer
  was lost and the caller retried). Returns [uid record] or nil."
  [client key size]
  (when key
    (prune-uploads!)
    (some (fn [[uid u]] (when (and (= client (:client u)) (= key (:client-key u)) (= size (:size u))) [uid u])) @uploads)))

(defn h-upload-start [req client]
  (let [body (read-json-body req)]
    (if (= ::bad body)
      (err 400 "invalid_json")
      (let [bad (forbidden-keys body upload-keys)
            {:strs [name parentId mimeType size clientKey]} body]
        (cond
          (seq bad) (err 400 "forbidden_field" {:fields bad})
          (not (and (string? name) (seq (str/trim name)))) (err 400 "name_required")
          (and parentId (not (re-matches file-id-re (str parentId)))) (err 400 "invalid_parent")
          (not (and (integer? size) (pos? size))) (err 400 "invalid_size")
          (> size (:max-upload-bytes config)) (err 413 "too_large" {:maxBytes (:max-upload-bytes config)})
          (and (some? mimeType) (not (and (string? mimeType) (re-matches #"[\w.+-]+/[\w.+-]+" mimeType)))) (err 400 "invalid_mime")
          (and mimeType (str/starts-with? mimeType "application/vnd.google-apps.")) (err 400 "unsupported_mime")
          (and (some? clientKey) (not (and (string? clientKey) (re-matches client-key-re clientKey)))) (err 400 "invalid_client_key")
          :else
          (let [known (known-upload client clientKey size)
                found (when (and clientKey (not known)) (find-finished-upload clientKey size))]
            (cond
              ;; start answer lost, same key retried: the same upload, no new slot / quota / write
              known (json-resp 200 (upload-view (first known) (second known)))
              (vector? found) (google-error-resp (second found))
              (map? found)
              ;; already uploaded with this clientKey: hand back that file, start nothing (no write slot, no quota)
              (json-resp 200 {:uploadId "" :size size :offset size :complete true :chunkBytes (:chunk-bytes config) :file found})
              :else
              (locking upload-start-lock
                (if-let [[kuid ku] (known-upload client clientKey size)]
                  (json-resp 200 (upload-view kuid ku))
                (let [active (count (filter #(and (= client (:client %)) (not (:done %))) (do (prune-uploads!) (vals @uploads))))
                      q (when (< active (:max-active-uploads config)) (gapi {:path "/drive/v3/about" :query {:fields "storageQuota"}}))
                      limit (parse-long* (get-in q [:body :storageQuota :limit]))
                      usage (or (parse-long* (get-in q [:body :storageQuota :usage])) 0)
                      reserved (reserved-bytes)]
                  (cond
                    (nil? q) (err 429 "too_many_uploads")
                    (not= 200 (:status q)) (google-error-resp q)
                    (and limit (< (- limit usage reserved size) (:quota-reserve-bytes config)))
                    (err 507 "insufficient_storage" {:freeBytes (max 0 (- limit usage reserved)) :reserveBytes (:quota-reserve-bytes config)})
                    (not (take-write-slot! client)) (err 429 "write_rate_limited")
                    :else
                    (let [mime (or mimeType "application/octet-stream")
                          r (gapi {:method :post :path "/upload/drive/v3/files"
                                   :query {:uploadType "resumable" :fields file-fields}
                                   :headers {"X-Upload-Content-Length" (str size) "X-Upload-Content-Type" mime}
                                   :json (cond-> {:name name :mimeType mime}
                                           parentId (assoc :parents [parentId])
                                           clientKey (assoc :appProperties {:driveBrokerUpload clientKey}))
                                   :timeout (:transfer-timeout-ms config)})
                          loc (get-in r [:headers "location"])]
                      (cond
                        (not= 200 (:status r)) (google-error-resp r)
                        (not (and (string? loc) (str/starts-with? loc (str (:google-api config) "/")))) (err 502 "upstream_failed")
                        :else
                        (let [uid (random-token 24)]
                          (swap! uploads assoc uid {:client client :session loc :size size :offset 0 :client-key clientKey
                                                    :touched (now-ms) :lock (Object.)})
                          (json-resp 200 {:uploadId uid :size size :offset 0 :chunkBytes (:chunk-bytes config)})))))))))))))))

(defn upload-view [uid u]
  (cond-> {:uploadId uid :size (:size u) :offset (if (:done u) (:size u) (:offset u)) :complete (boolean (:done u))
           :chunkBytes (:chunk-bytes config)}
    (:done u) (assoc :file (:done u))))

(defn apply-google-answer!
  "Records Google's answer for upload uid (spec 2-20) and returns the updated record, or
  [:expired] / [:failed resp]."
  [uid u r]
  (let [st (:status r)]
    (cond
      (= 308 st)
      (let [rg (get-in r [:headers "range"])
            end (some-> (re-matches #"bytes=0-(\d+)" (str rg)) second parse-long)
            off (if end (inc end) 0)
            u' (assoc u :offset off :touched (now-ms))]
        (swap! uploads assoc uid u') u')
      (#{200 201} st)
      (let [f (pub (try (json/parse-string (if (bytes? (:raw r)) (String. ^bytes (:raw r) "UTF-8") (str (:raw r))) true)
                        (catch Exception _ nil)))
            u' (assoc u :done (or f {}) :done-at (now-ms) :offset (:size u) :session nil)]
        (swap! uploads assoc uid u') u')
      (#{404 410} st) (do (swap! uploads dissoc uid) [:expired])
      :else (do (swap! uploads assoc uid (assoc u :offset nil :touched (now-ms))) [:failed r]))))

(defn session-call [u extra]
  (try (gapi (merge {:method :put :url (:session u) :as-bytes true :timeout (:transfer-timeout-ms config)} extra))
       (catch Exception e
         (binding [*out* *err*] (println "upload relay failed:" (.getName (class e))))
         {:status 0})))

(defn failure-resp [r]
  (if (or (zero? (:status r)) (nil? (:body r)) (:not-connected r))
    (if (:not-connected r) (google-error-resp r) (err 502 "upstream_failed"))
    (google-error-resp r)))

(defn resolve-offset!
  "When the offset is unknown, ask Google how much it has (Content-Range: bytes */T)."
  [uid u]
  (if (or (:done u) (some? (:offset u)))
    u
    (apply-google-answer! uid u (session-call u {:headers {"Content-Range" (str "bytes */" (:size u))} :body (byte-array 0)}))))

(defn upload-result-resp [uid res]
  (cond
    (map? res) (json-resp 200 (upload-view uid res))
    (= :expired (first res)) (err 410 "upload_expired")
    :else (failure-resp (second res))))

(defn h-upload-status [_ client uid]
  (if-let [u (get-upload client uid)]
    (locking (:lock u)
      (let [u (get @uploads uid)]
        (cond
          (nil? u) (err 404 "no_such_upload")
          (:done u) (json-resp 200 (upload-view uid u))
          :else (upload-result-resp uid (apply-google-answer! uid u (session-call u {:headers {"Content-Range" (str "bytes */" (:size u))}
                                                                                     :body (byte-array 0)}))))))
    (err 404 "no_such_upload")))

(defn h-upload-chunk [req client uid]
  (if-let [u0 (get-upload client uid)]
    (let [[_ a b t] (re-matches #"bytes (\d+)-(\d+)/(\d+)" (str (get-in req [:headers "content-range"])))
          [a b t] (map #(some-> % parse-long) [a b t])
          len (when (and a b) (inc (- b a)))]
      (cond
        (not (and a b t (= t (:size u0)) (<= a b) (< b t) (<= len (:chunk-bytes config))
                  (or (= b (dec t)) (zero? (mod len upload-quantum)))))
        (err 400 "invalid_range")
        :else
        ;; spec 2-18: the body is copied out only after a transfer slot is held
        (with-transfer-slot
          (locking (:lock u0)
            (let [^bytes data (if-let [in (:body req)] (.readAllBytes ^java.io.InputStream in) (byte-array 0))
                  u (when (= len (alength data)) (some->> (get @uploads uid) (resolve-offset! uid)))]
              (cond
                (not= len (alength data)) (err 400 "invalid_range")
                (nil? u) (err 404 "no_such_upload")
                (vector? u) (upload-result-resp uid u)
                (not= a (:offset u)) (err 409 "offset_mismatch" (upload-view uid u))
                :else
                (upload-result-resp uid (apply-google-answer! uid u (session-call u {:headers {"Content-Range" (str "bytes " a "-" b "/" t)}
                                                                                       :body data})))))))))
    (err 404 "no_such_upload")))

(defn h-download [req id]
  (let [rg (get-in req [:headers "range"])
        [_ a b] (some->> rg (re-matches #"bytes=(\d+)-(\d*)"))
        a (some-> a parse-long)
        b (when (seq b) (parse-long b))]
    (cond
      (nil? rg) (err 400 "range_required")
      (or (nil? a) (and b (< b a))) (err 400 "invalid_range")
      :else
      (let [end (min (or b Long/MAX_VALUE) (+ a (:chunk-bytes config) -1))]
        (with-transfer-slot
          (let [r (try (gapi {:path (str "/drive/v3/files/" id) :query {:alt "media"} :as-bytes true
                              :max-bytes (:chunk-bytes config)
                              :headers {"Range" (str "bytes=" a "-" end)} :timeout (:transfer-timeout-ms config)})
                       (catch Exception _ {:status 0}))
                ^bytes bs (:raw r)]
            (cond
              ;; spec 2-21: Google sent more than one piece (Range ignored): stop reading, never buffer it all
              (:over-limit r) (err 502 "upstream_failed")
              (= 206 (:status r))
              {:status 206 :headers {"Content-Type" "application/octet-stream"
                                     "Content-Range" (get-in r [:headers "content-range"])}
               :body bs}
              ;; Google sent the whole body (small file): only usable when it fits in one piece from 0
              (and (= 200 (:status r)) (zero? a) (<= (alength bs) (:chunk-bytes config)))
              {:status 206 :headers {"Content-Type" "application/octet-stream"
                                     "Content-Range" (str "bytes 0-" (dec (alength bs)) "/" (alength bs))}
               :body bs}
              (= 416 (:status r)) (err 416 "range_not_satisfiable")
              (= 200 (:status r)) (err 502 "upstream_failed")
              :else (failure-resp r))))))))

(defn route-api [req]
  (let [m (:request-method req) uri (:uri req)
        id (second (re-matches #"/v1/files/([^/]+)(?:/content|/media)?" uri))
        uid (second (re-matches #"/v1/uploads/([^/]+)" uri))]
    (cond
      (and (= m :post) (= uri "/v1/uploads")) [:upload-start h-upload-start]
      (and uid (not (re-matches upload-id-re uid))) [:bad-upload nil]
      (and (= m :get) uid) [:upload-status (fn [r c] (h-upload-status r c uid))]
      (and (= m :put) uid) [:upload-chunk (fn [r c] (h-upload-chunk r c uid))]
      (and (= m :get) (= uri "/v1/status")) [:status h-status]
      (and (= m :get) (= uri "/v1/files")) [:search h-search]
      (and (= m :post) (= uri "/v1/files")) [:create h-create]
      (and id (not (re-matches file-id-re id))) [:bad-id nil]
      (and (= m :get) id (str/ends-with? uri "/content")) [:read (fn [r _] (h-read r id))]
      (and (= m :get) id (str/ends-with? uri "/media")) [:download (fn [r _] (h-download r id))]
      (and (= m :get) id) [:get (fn [r _] (h-get r id))]
      (and (= m :patch) id (not (re-find #"/(content|media)$" uri))) [:update (fn [r c] (h-update r c id))]
      :else nil)))

;; spec 2-18: upload chunks in progress or waiting for a slot. Counted before anything else (before
;; the token review), so that requests over TRANSFER_SLOTS + TRANSFER_QUEUE are answered at once and
;; their bodies are dropped instead of piling up behind the slots.
(def chunk-admitted (java.util.concurrent.atomic.AtomicInteger. 0))

(declare api-handler*)

(defn api-handler [req]
  (if (and (= :put (:request-method req)) (str/starts-with? (str (:uri req)) "/v1/uploads/"))
    (if (> (.incrementAndGet chunk-admitted) (+ (:transfer-slots config) (:transfer-queue config)))
      (do (.decrementAndGet chunk-admitted)
          (let [resp (err 429 "transfer_busy")]
            (audit {:client "-" :op "upload-chunk" :status 429})
            resp))
      (try (api-handler* req) (finally (.decrementAndGet chunk-admitted))))
    (api-handler* req)))

(defn api-handler* [req]
  (if (and (= :get (:request-method req)) (= "/healthz" (:uri req)))
    {:status 200 :body "ok"}
    (let [auth (get-in req [:headers "authorization"])
          token (some->> auth (re-matches #"(?i)Bearer\s+(\S+)") second)
          user (when token (try (token-review token) (catch Exception _ nil)))
          client (get allowed-callers user)
          [op f] (route-api req)
          id (second (re-matches #"/v1/files/([^/]+).*" (:uri req)))
          resp (cond
                 (nil? token) (err 401 "unauthenticated")
                 (nil? user) (err 401 "invalid_token")
                 (nil? client) (err 403 "caller_not_allowed")
                 (nil? op) (err 404 "no_such_operation")
                 (= op :bad-id) (err 400 "invalid_file_id")
                 (= op :bad-upload) (err 404 "no_such_upload")
                 (and (not= op :status) (not (connected?))) (err 503 "not_connected")
                 :else (try (f req client)
                            (catch Exception e
                              (binding [*out* *err*] (println "handler error:" (.getMessage e)))
                              (err 500 "internal_error"))))]
      (audit {:client (or client "-") :op (or op "-") :fileId (when (and id (re-matches file-id-re id)) id)
              :upload (some-> (re-matches #"/v1/uploads/([A-Za-z0-9_-]{8}).*" (:uri req)) second)
              :status (:status resp)
              :bytes (if (bytes? (:body resp)) (alength ^bytes (:body resp)) (count (str (:body resp))))
              :inBytes (when (= op :upload-chunk) (some-> (get-in req [:headers "content-length"]) parse-long))})
      resp)))

;; ---------------------------------------------------------------- consent (admin)

(defn valid-client [m]
  (let [c (:installed m)]
    (when (and (map? c) (string? (:client_id c)) (string? (:client_secret c)))
      (select-keys c [:client_id :client_secret]))))

(defn set-client! [text]
  (let [parsed (try (json/parse-string text true) (catch Exception _ nil))
        c (when (map? parsed) (valid-client parsed))]
    (cond
      (nil? c) [:error "invalid_client_json"]
      (connected?) (do (reset! next-client c) [:ok "next"])
      :else (do (save-state! (assoc (or @state {}) :client c)) [:ok "saved"]))))

(defn start-consent! []
  (if-let [c (or @next-client (:client @state))]
    (let [st (random-token 24) verifier (random-token 48)
          challenge (b64url (sha256 (.getBytes ^String verifier "US-ASCII")))]
      (reset! pending {:state st :verifier verifier :created (now-ms) :client c})
      [:ok (str (:google-auth-url config) "?"
                (form-encode {:client_id (:client_id c) :redirect_uri redirect-uri
                              :response_type "code" :scope drive-scope
                              :access_type "offline" :prompt "consent"
                              :state st :code_challenge challenge :code_challenge_method "S256"}))])
    [:error "client_not_set"]))

(defn revoke! [token]
  (when token (try (google-form (:google-revoke-url config) {:token token}) (catch Exception _ nil))))

(defn finish-consent!
  "spec 2-12. Returns [:ok account] or [:error code]."
  [redirect-url]
  (let [params (try (parse-query (.getRawQuery (URI. (str/trim (str redirect-url))))) (catch Exception _ nil))
        p @pending]
    (cond
      (nil? params) [:error "invalid_redirect_url"]
      (get params "error") [:error "consent_denied"]
      (nil? p) [:error "no_pending_consent"]
      (not= (get params "state") (:state p)) [:error "state_mismatch"]
      (> (- (now-ms) (:created p)) (:pending-ttl-ms config)) (do (reset! pending nil) [:error "state_expired"])
      :else
      (let [_ (reset! pending nil)
            c (:client p)
            {:keys [status body]} (google-form (:google-token-url config)
                                               {:grant_type "authorization_code" :code (get params "code")
                                                :code_verifier (:verifier p) :redirect_uri redirect-uri
                                                :client_id (:client_id c) :client_secret (:client_secret c)})
            scopes (set (str/split (str (:scope body)) #"\s+"))]
        (cond
          (not (and (= 200 status) (:refresh_token body))) (do (revoke! (:access_token body)) [:error "exchange_failed"])
          (not (scopes drive-scope)) (do (revoke! (:refresh_token body)) [:error "drive_scope_missing"])
          :else
          (let [about (http/get (str (:google-api config) "/drive/v3/about?fields=" (enc "user(emailAddress)"))
                                {:throw false :headers {"Authorization" (str "Bearer " (:access_token body))}})
                email (try (get-in (json/parse-string (:body about) true) [:user :emailAddress]) (catch Exception _ nil))
                pinned (:account @state)]
            (cond
              (nil? email) (do (revoke! (:refresh_token body)) [:error "account_unknown"])
              (and pinned (not= pinned email)) (do (revoke! (:refresh_token body)) [:error "account_mismatch"])
              :else
              (do (save-state! {:client c :refresh-token (:refresh_token body) :account email
                                :scopes (sort scopes) :bound-at (str (Instant/now))})
                  (reset! next-client nil)
                  (reset! refresh-failed false)
                  (reset! access {:token (:access_token body)
                                  :expires (+ (now-ms) (* 1000 (or (:expires_in body) 3600)))})
                  [:ok email]))))))))

;; ---------------------------------------------------------------- admin UI

(def csrf (random-token 24))

(defn h [s] (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;") (str/replace "\"" "&quot;")))

(defn page [& [msg auth-url status]]
  (let [st @state]
    {:status (or status 200) :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-store"
                           "Referrer-Policy" "no-referrer" "X-Frame-Options" "DENY"}
     :body (str "<!doctype html><html lang=ja><meta charset=utf-8><meta name=viewport content='width=device-width'>"
                "<title>drive-broker</title><body style='font-family:sans-serif;max-width:46em;margin:1em auto;padding:0 1em'>"
                "<h1>Google Drive 連携（drive-broker）</h1>"
                (when msg (str "<p style='padding:.5em;background:#eef'>" (h msg) "</p>"))
                "<ul><li>client: " (if (or (:client st) @next-client) "設定済み" "未設定") (when @next-client "（次の同意で使う client あり）")
                "<li>連携: " (if (connected?) (str "済み（" (h (:account st)) "、" (h (:bound-at st)) "）") "まだ")
                (when (and (connected?) @refresh-failed) "（更新失敗: 再同意が必要）")
                "<li>権限: マイドライブ全体の参照・作成・更新（scope drive）。削除・共有・公開の機能はこの broker にありません。<li>継続運用: Google の OAuth 同意画面の公開ステータスが「テスト中」だと連携は 7 日で切れます。「本番環境」にしてから、ここで同じアカウントで 1 回だけ再同意してください（再同意が済むまで今の連携はそのまま使えます）。</ul>"
                "<h2>1. OAuth client（Desktop app）の JSON を貼る</h2>"
                "<form method=post action=/client><input type=hidden name=csrf value=" csrf ">"
                "<textarea name=client rows=4 style='width:100%' autocomplete=off></textarea><button>保存</button></form>"
                "<h2>2. 同意 URL を作る</h2><form method=post action=/consent/start><input type=hidden name=csrf value=" csrf "><button>同意 URL を作る</button></form>"
                (when auth-url (str "<p><a href=\"" (h auth-url) "\" target=_blank rel=noreferrer>Google の同意画面を開く</a>（10 分有効）</p>"))
                "<h2>3. 同意後に表示された http://localhost:1/... の URL を貼る</h2>"
                "<form method=post action=/consent/finish><input type=hidden name=csrf value=" csrf ">"
                "<input name=redirect style='width:100%' autocomplete=off><button>連携する</button></form>"
                "</body></html>")}))

;; spec 2-12 / §3: 別アカウントは 409、それ以外の拒否は 400。
(defn admin-error-status [code] (if (= "account_mismatch" code) 409 400))

(def admin-messages
  {"saved" "client を保存しました。次に同意 URL を作ってください。"
   "next" "連携済みのため、client は次の同意のときに使います。"
   "invalid_client_json" "client JSON が読めません（Desktop app の client の JSON を貼ってください）。"
   "client_not_set" "先に client JSON を保存してください。"
   "invalid_redirect_url" "URL が読めません。"
   "consent_denied" "同意が拒否されました。"
   "no_pending_consent" "同意 URL を作り直してください。"
   "state_mismatch" "この URL は今の同意のものではありません。同意 URL を作り直してください。"
   "state_expired" "同意 URL の期限（10 分）が切れました。作り直してください。"
   "exchange_failed" "Google との交換に失敗しました。同意 URL を作り直してください。"
   "drive_scope_missing" "Drive の権限が許可されていません。同意画面で Drive にチェックを入れてください。"
   "account_unknown" "アカウントを確認できませんでした。"
   "account_mismatch" "連携済みのアカウントと違うアカウントです。連携は変えていません。"})

(def admin-lock (Object.))

(defn admin-handler* [req]
  (let [m (:request-method req) uri (:uri req)
        form (when (= m :post) (parse-query (some-> (:body req) slurp)))
        result
        (cond
          (and (= m :get) (= uri "/healthz")) {:status 200 :body "ok"}
          (and (:require-access-header config) (str/blank? (get-in req [:headers "cf-access-jwt-assertion"])))
          {:status 403 :body "forbidden"}
          (and (= m :get) (= uri "/")) (page)
          (not= m :post) {:status 404 :body "not found"}
          (not= csrf (get form "csrf")) {:status 403 :body "csrf"}
          (= uri "/client") (let [[k code] (set-client! (get form "client"))]
                              (page (admin-messages code) nil (when (= k :error) (admin-error-status code))))
          (= uri "/consent/start") (let [[k v] (start-consent!)]
                                     (if (= k :ok) (page "同意 URL を作りました。" v) (page (admin-messages v) nil (admin-error-status v))))
          (= uri "/consent/finish") (let [[k v] (finish-consent! (get form "redirect"))]
                                      (if (= k :ok) (page (str "連携しました: " v)) (page (admin-messages v) nil (admin-error-status v))))
          :else {:status 404 :body "not found"})]
    (when (= m :post)
      (audit {:client "admin" :op (str "admin" uri) :status (:status result)}))
    result))

(defn admin-handler
  "spec 2-16: 管理画面の要求は 1 件ずつ処理する（同意の完了どうしが同時に『未固定』と判断しない）。"
  [req]
  (locking admin-lock (admin-handler* req)))

;; ---------------------------------------------------------------- main

(defn -main []
  (load-state!)
  (srv/run-server #'api-handler {:port (:port config) :thread (:api-threads config) :queue-size (:api-queue config)
                                  :max-body (max (* 8 1024 1024) (+ (:chunk-bytes config) (* 1024 1024)))})
  (srv/run-server #'admin-handler {:port (:admin-port config) :max-body (* 64 1024)})
  (println (json/generate-string {:ts (str (Instant/now)) :msg "drive-broker started"
                                  :connected (connected?) :apiPort (:port config) :adminPort (:admin-port config)}))
  (flush)
  @(promise))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
