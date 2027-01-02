#!/usr/bin/env bb
;; BOXP-1078: 本番 Drive バックアップ同意ページ（argoproj/codex-drive-backup/scripts/consent.clj）の振る舞いテスト。
;; 期待値は Obsidian Projects/codex-drive-backup/spec.md §2（client 登録・同意は BOXP-891 §6 と同じ規則、
;; §2-4 復元鍵、§2-5 片付け）の規則と例から書いている。BOXP-891 の consent-test.bb を土台に、名前と
;; 復元鍵の検査を足した。
;; 相手は模擬 Google（token / revoke / files / about）と模擬 Kubernetes API（Secret の get/create/update/delete）を
;; 1 つの http-kit サーバで返すもので、実 Google・実 Kubernetes の挙動ではない。並行実行は対象外。
(require '[clojure.string :as str] '[cheshire.core :as json]
         '[babashka.process :as p] '[babashka.http-client :as http] '[org.httpkit.server :as srv] '[babashka.fs :as fs])
(load-file (str (fs/normalize (fs/path *file* "../../lib/temp.bb"))))
(import '(java.net URI URLDecoder URLEncoder) '(java.security MessageDigest) '(java.util Base64))

(def script "argoproj/codex-drive-backup/scripts/consent.clj")
(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok? (println "ok  " label)
      (do (swap! failures inc) (println "FAIL" label (or detail "")))))

(def ns-name "codex-drive-backup")
(def client-id "706050550888-abcdefghijklmnop0123456789xyz.apps.googleusercontent.com")
(def client-secret "GOCSPX-CLIENT-SECRET-XYZ")
(def client-id-2 "706050550888-zzzzsecondclient9876543210.apps.googleusercontent.com")
(def client-secret-2 "GOCSPX-SECOND-SECRET-QRS")

;; ---------------------------------------------------------------- mock
(def token-scope (atom "https://www.googleapis.com/auth/drive.file"))
(def k8s-fail (atom false))     ;; Secret の書き込み（POST/PUT）を 500 にする
(def secrets (atom {}))         ;; name -> {"key" "plain value"}
(def secret-writes (atom 0))
(def k8s-auth (atom #{}))
(def default-corpus {:files [] :fail false :script []})
(def corpus (atom default-corpus))
(def files-queries (atom []))
(def revoked (atom []))
(def revoke-status (atom 200))
(def challenges (atom {}))      ;; code -> code_challenge
(def token-clients (atom []))   ;; [client_id client_secret] seen at /token
(def n (atom 0))
(def issued (atom []))
(defn issue! [] (let [i (swap! n inc)] {:access (str "AT-SECRET-" i) :refresh (str "RT-SECRET-" i)}))

(defn jresp [status body] {:status status :headers {"Content-Type" "application/json"} :body (json/generate-string body)})
(defn parse-form [s] (into {} (for [kv (str/split (or s "") #"&") :when (seq kv) :let [[k v] (str/split kv #"=" 2)]]
                                [(URLDecoder/decode k "UTF-8") (URLDecoder/decode (or v "") "UTF-8")])))
(defn s256 [v] (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String v "US-ASCII"))))
(defn unb64 [s] (String. (.decode (Base64/getDecoder) ^String s) "UTF-8"))
(defn b64 [s] (.encodeToString (Base64/getEncoder) (.getBytes ^String s "UTF-8")))
(defn secret-plain [obj]
  (merge (into {} (for [[k v] (get obj "data")] [k (unb64 v)])) (get obj "stringData")))
(defn secret-obj [name m]
  {"apiVersion" "v1" "kind" "Secret" "metadata" {"name" name "namespace" ns-name "resourceVersion" "1"
                                                  "annotations" (get-in @secrets [:meta name] {})}
   "type" "Opaque" "data" (into {} (for [[k v] m] [k (b64 v)]))})

(def secrets-prefix (str "/api/v1/namespaces/" ns-name "/secrets"))

(defn k8s-handler [req uri body]
  (swap! k8s-auth conj (get-in req [:headers "authorization"]))
  (let [m (:request-method req)
        name (when (str/starts-with? uri (str secrets-prefix "/")) (subs uri (inc (count secrets-prefix))))
        obj (when (seq body) (json/parse-string body))]
    (cond
      (and (= m :post) (= uri secrets-prefix))
      (cond @k8s-fail (jresp 500 {:kind "Status" :code 500})
            (contains? @secrets (get-in obj ["metadata" "name"])) (jresp 409 {:kind "Status" :code 409})
            :else (let [nm (get-in obj ["metadata" "name"])]
                    (swap! secret-writes inc)
                    (swap! secrets assoc nm (secret-plain obj))
                    (swap! secrets assoc-in [:meta nm] (get-in obj ["metadata" "annotations"] {}))
                    (jresp 201 (secret-obj nm (get @secrets nm)))))
      (nil? name) (jresp 404 {:kind "Status" :code 404})
      (= m :get) (if-let [s (get @secrets name)] (jresp 200 (secret-obj name s)) (jresp 404 {:kind "Status" :code 404}))
      (= m :put) (cond @k8s-fail (jresp 500 {:kind "Status" :code 500})
                       (not (contains? @secrets name)) (jresp 404 {:kind "Status" :code 404})
                       :else (do (swap! secret-writes inc)
                                 (swap! secrets assoc name (secret-plain obj))
                                 (swap! secrets assoc-in [:meta name] (get-in obj ["metadata" "annotations"] {}))
                                 (jresp 200 (secret-obj name (get @secrets name)))))
      (= m :delete) (if (contains? @secrets name)
                      (do (swap! secrets dissoc name) (jresp 200 {:kind "Status" :status "Success"}))
                      (jresp 404 {:kind "Status" :code 404}))
      :else (jresp 405 {}))))

(defn handler [req]
  (let [body (some-> (:body req) slurp) uri (:uri req)]
    (cond
      (str/starts-with? uri "/api/v1/") (k8s-handler req uri body)
      (= uri "/token")
      (let [f (parse-form body)]
        (swap! token-clients conj [(get f "client_id") (get f "client_secret")])
        (if (and (= "authorization_code" (get f "grant_type"))
                 (= "http://127.0.0.1:53682/" (get f "redirect_uri"))
                 (= [client-id client-secret] [(get f "client_id") (get f "client_secret")])
                 (= (get @challenges (get f "code")) (s256 (str (get f "code_verifier")))))
          (let [t (issue!)] (swap! issued conj t)
            (jresp 200 {:access_token (:access t) :refresh_token (:refresh t) :expires_in 3599
                        :token_type "Bearer" :scope @token-scope}))
          (jresp 400 {:error "invalid_client"})))
      (= uri "/revoke") (do (swap! revoked conj (get (parse-form body) "token")) (jresp @revoke-status {}))
      (= uri "/drive/v3/files")
      (do (swap! files-queries conj [(get-in req [:headers "authorization"]) (parse-form (:query-string req))])
          (let [c @corpus]
            (cond
              (seq (:script c)) (let [[st b] (first (:script c))]
                                  (swap! corpus update :script (comp vec rest))
                                  (jresp st b))
              (:fail c) (jresp 500 {:error "backendError"})
              :else (jresp 200 {:files (vec (take 1 (:files c)))}))))
      (= uri "/drive/v3/about") (jresp 200 {:user {:emailAddress "owner@example.com"}})
      :else {:status 404})))

(def mock (srv/run-server #'handler {:port 0 :legacy-return-value? false}))
(def base-mock (str "http://127.0.0.1:" (srv/server-port mock)))
(def app-port 18978)
(def app-url (str "http://127.0.0.1:" app-port))
(def token-file (str (test-temp/file {:prefix "boxp1078-satoken"})))
(spit token-file "K8S-SA-TOKEN\n")

(def env {"PORT" (str app-port) "PENDING_TTL_SECONDS" "2" "RETRY_BASE_MS" "5"
          "GOOGLE_TOKEN_URL" (str base-mock "/token") "GOOGLE_REVOKE_URL" (str base-mock "/revoke")
          "GOOGLE_AUTH_URL" "https://accounts.example/auth" "GOOGLE_API_BASE" base-mock
          "K8S_API" base-mock "K8S_TOKEN_FILE" token-file "K8S_CA_FILE" "/nonexistent" "POD_NAMESPACE" ns-name})

(def proc (p/process ["bb" script] {:extra-env env :out :string :err :string}))
(loop [i 0] (when (and (< i 100) (not (try (= 200 (:status (http/get (str app-url "/healthz") {:throw false}))) (catch Exception _ false))))
              (Thread/sleep 100) (recur (inc i))))
(.addShutdownHook (Runtime/getRuntime) (Thread. (fn [] (p/destroy proc))))

(def no-redirect (http/client {:follow-redirects :never}))
(def access {"Cf-Access-Jwt-Assertion" "jwt"})
(defn get-page [] (http/get (str app-url "/") {:throw false :headers access}))
(def csrf (second (re-find #"name=csrf value=([A-Za-z0-9_-]+)" (str (:body (get-page))))))
(defn post [path form]
  (http/post (str app-url path) {:throw false :client no-redirect
                                 :headers (merge access {"Content-Type" "application/x-www-form-urlencoded"})
                                 :body (str/join "&" (for [[k v] form] (str k "=" (URLEncoder/encode (str v) "UTF-8"))))}))
(defn register! [id secret] (post "/client" {"csrf" csrf "client_id" id "client_secret" secret}))
(defn start! []
  (let [r (post "/consent/start" {"csrf" csrf})
        loc (get-in r [:headers "location"])
        q (when loc (parse-form (.getRawQuery (URI. loc))))]
    {:resp r :q q}))
(defn redirect-url [q code]
  (swap! challenges assoc code (get q "code_challenge"))
  (str "http://127.0.0.1:53682/?state=" (get q "state") "&code=" code "&scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fdrive.file"))
(defn finish! [url] (post "/consent/finish" {"csrf" csrf "redirect" url}))
(defn token-json [] (some-> (get-in @secrets ["drive-backup-token" "token"]) (json/parse-string true)))

;; ---------------------------------------------------------------- 2-1 / 2-8（BOXP-869 から引き継ぎ）
(check "2-1 Access ヘッダなし GET / は 403" (= 403 (:status (http/get (str app-url "/") {:throw false}))))
(check "2-1 /healthz はヘッダなしで 200" (= 200 (:status (http/get (str app-url "/healthz") {:throw false}))))
(check "2-8 csrf 不一致は 403" (= 403 (:status (post "/client" {"csrf" "bad" "client_id" client-id "client_secret" client-secret}))))
(check "§6-1 初期表示は client 未登録・トークン未保存"
       (let [b (:body (get-page))] (and (str/includes? b "client: 未登録") (str/includes? b "トークン: 未保存"))) (:body (get-page)))

;; ---------------------------------------------------------------- §6-1 client の登録
(let [{:keys [resp]} (start!)]
  (check "§6-1 例: client 未登録のまま同意開始は 400 client_not_registered（Google へ行かない）"
         (and (= 400 (:status resp)) (nil? (get-in resp [:headers "location"]))
              (str/includes? (:body resp) "client が登録されていません")) (:status resp)))
(let [r (register! "123-not-a-google-client.example.com" client-secret)]
  (check "§6-1 例: ID が .apps.googleusercontent.com で終わらなければ 400 invalid_client_id・Secret は変わらない"
         (and (= 400 (:status r)) (str/includes? (:body r) "client ID の形式") (nil? (get @secrets "drive-backup-client"))) (:status r)))
(let [r (register! client-id "   ")]
  (check "§6-1 例: シークレットが空なら 400 invalid_client_secret・Secret は変わらない"
         (and (= 400 (:status r)) (str/includes? (:body r) "シークレットが空") (nil? (get @secrets "drive-backup-client"))) (:status r)))
(let [r (register! (str "  " client-id " ") (str client-secret "\n"))
      page (:body (get-page))]
  (check "§6-1 正しい client は Secret drive-backup-client に client_id / client_secret で保存（前後の空白は除く）"
         (and (= 200 (:status r)) (= {"client_id" client-id "client_secret" client-secret} (get @secrets "drive-backup-client")))
         [(:status r) (get @secrets "drive-backup-client")])
  (check "§6-1 画面は「登録済み」と client ID の識別部分の末尾 12 文字だけを出し、シークレットは出さない"
         (and (str/includes? page "client: 登録済み") (str/includes? page "…123456789xyz")
              (not (str/includes? page client-id)) (not (str/includes? page "GOCSPX")) (not (str/includes? (:body r) "GOCSPX")))
         page)
  (check "§6-5 Kubernetes API は ServiceAccount のトークンで呼ぶ" (= #{"Bearer K8S-SA-TOKEN"} @k8s-auth) @k8s-auth))

;; ---------------------------------------------------------------- §6-2 同意（登録済み client で）
(let [{:keys [resp q]} (start!)]
  (check "2-2 開始は 303 で Google 同意画面へ" (and (= 303 (:status resp)) (str/starts-with? (str (get-in resp [:headers "location"])) "https://accounts.example/auth?")) (:status resp))
  (check "§6-2 scope は drive.file だけ・登録済み client・戻り先 127.0.0.1:53682・PKCE S256・offline"
         (and (= "https://www.googleapis.com/auth/drive.file" (get q "scope"))
              (= client-id (get q "client_id"))
              (= "http://127.0.0.1:53682/" (get q "redirect_uri"))
              (= "S256" (get q "code_challenge_method")) (seq (get q "code_challenge"))
              (= "offline" (get q "access_type")) (seq (get q "state"))) q)
  (let [r (finish! "not a url")]
    (check "2-4 読めない URL は 400 invalid_redirect_url" (and (= 400 (:status r)) (str/includes? (:body r) "URL が読めません"))))
  (let [url (redirect-url q "CODE-OK")
        r (finish! url)
        body (:body r)
        stored (token-json)]
    (check "§6-2 正しい URL で保存し「保存しました」" (and (= 200 (:status r)) (str/includes? body "保存しました")) (:status r))
    (check "§6-2 トークン交換は登録済み client の ID とシークレットで行う" (= [client-id client-secret] (last @token-clients)) (last @token-clients))
    (check "§6-5 Secret drive-backup-token の token キーは rclone 形式の token JSON"
           (and (= "RT-SECRET-1" (:refresh_token stored)) (= "AT-SECRET-1" (:access_token stored))
                (= "Bearer" (:token_type stored)) (re-find #"^\d{4}-\d\d-\d\dT" (str (:expiry stored)))) stored)
    (check "2-7 画面にトークン・コード・client シークレットを出さない" (not (re-find #"RT-SECRET|AT-SECRET|CODE-OK|GOCSPX" body)))
    (check "2-7 画面にアカウントと保存状態を出す" (and (str/includes? body "owner@example.com") (str/includes? (:body (get-page)) "トークン: 保存済み")))
    (check "§6-3 見えるファイル 0 件なら既存ファイルの注記は出さない" (not (str/includes? body "既存ファイル")))
    (let [before @secret-writes r2 (finish! url)]
      (check "例: 同じ URL の二度目は 400 no_pending_consent、Secret 変わらず"
             (and (= 400 (:status r2)) (str/includes? (:body r2) "すでに使われた URL") (= before @secret-writes))))))

;; 2-5 scope 違い
(reset! token-scope "https://www.googleapis.com/auth/drive.file https://www.googleapis.com/auth/drive")
(let [{:keys [q]} (start!) before @secret-writes r (finish! (redirect-url q "CODE-WIDE"))]
  (check "2-5/§6-4 drive を含むと 400 scope_not_drive_file・保存なし・revoke しない"
         (and (= 400 (:status r)) (str/includes? (:body r) "drive.file 以外") (= before @secret-writes) (empty? @revoked)) @revoked))
(reset! token-scope "https://www.googleapis.com/auth/drive.file https://www.googleapis.com/auth/gmail.readonly")
(let [{:keys [q]} (start!) before @secret-writes r (finish! (redirect-url q "CODE-GMAIL"))]
  (check "2-5 例: drive.file＋gmail.readonly（Drive 以外の権限）でも 400 scope_not_drive_file・保存なし"
         (and (= 400 (:status r)) (str/includes? (:body r) "drive.file 以外") (= before @secret-writes)) (:status r)))
(reset! token-scope "https://www.googleapis.com/auth/drive.file")

;; 2-4 state 違い / 期限切れ / 拒否
(let [{q1 :q} (start!) {q2 :q} (start!) r (finish! (redirect-url q1 "CODE-OLD"))]
  (check "2-4 新しい開始で前の待ちは捨てる（前の state は 400 state_mismatch）" (and (= 400 (:status r)) (str/includes? (:body r) "今の同意のものではありません")))
  (check "2-4 どの結果でも待ちは消える" (str/includes? (:body (finish! (redirect-url q2 "CODE-AFTER"))) "すでに使われた URL")))
(let [{:keys [q]} (start!) r (finish! (str "http://127.0.0.1:53682/?state=" (get q "state") "&error=access_denied"))]
  (check "例: error=access_denied は 400 consent_denied" (and (= 400 (:status r)) (str/includes? (:body r) "同意が拒否されました"))))
(let [{:keys [q]} (start!)] (Thread/sleep 2300)
  (check "例: 期限後は 400 state_expired" (str/includes? (:body (finish! (redirect-url q "CODE-LATE"))) "期限")))

;; §6-3 既存ファイルが見える（保存は止めない）/ 確認失敗（保存しない）
(reset! corpus (merge default-corpus {:files [{:id "old-file-id"}]}))
(let [{:keys [q]} (start!) r (finish! (redirect-url q "CODE-VISIBLE"))]
  (check "§6-3 1 件以上見えても保存し、画面に注記・ログに existing_visible（ファイル ID は出さない）"
         (and (= 200 (:status r)) (str/includes? (:body r) "既存ファイルが見え") (not (str/includes? (:body r) "old-file-id"))) (:status r)))
(reset! corpus (merge default-corpus {:fail true}))
(let [{:keys [q]} (start!) before @secret-writes r (finish! (redirect-url q "CODE-CHECKFAIL"))]
  (check "2-9 確認が 4 回とも 500 なら 400 drive_check_failed（理由 user:http_500）・保存なし・revoke しない"
         (and (= 400 (:status r)) (str/includes? (:body r) "user:http_500") (= before @secret-writes) (empty? @revoked)) (:status r)))
(reset! corpus (merge default-corpus {:script [[429 {:error {:code 429}}]]}))
(let [{:keys [q]} (start!) r (finish! (redirect-url q "CODE-429"))]
  (check "TD-03 429 を 1 回返したあと 200 なら呼び直して保存する" (= 200 (:status r)) (:status r)))
(reset! corpus default-corpus)

;; §6-5 Secret 書き込み失敗
(def token-before-fail (token-json))
(reset! k8s-fail true)
(let [{:keys [q]} (start!) r (finish! (redirect-url q "CODE-K8SFAIL"))]
  (check "§6-5 Secret 書き込み失敗は 400 secret_failed・revoke しない"
         (and (= 400 (:status r)) (str/includes? (:body r) "Secret への保存に失敗") (empty? @revoked)) (:status r)))
(check "§6-5 失敗した保存は残らない（前のトークンのまま）" (= token-before-fail (token-json)))
(let [r (register! client-id-2 client-secret-2)]
  (check "§6-1 client の保存失敗は 400 secret_failed・client は前のまま"
         (and (= 400 (:status r)) (= client-id (get-in @secrets ["drive-backup-client" "client_id"])) (some? (token-json))) (:status r)))
(reset! k8s-fail false)

;; §6-1 例: client を入れ直す → 上書きし、前の client のトークンと待ちを消す
(let [{:keys [q]} (start!)
      r (register! client-id-2 client-secret-2)]
  (check "§6-1 例: client を入れ直すと上書き・保存済みトークンを消す"
         (and (= 200 (:status r)) (= {"client_id" client-id-2 "client_secret" client-secret-2} (get @secrets "drive-backup-client"))
              (nil? (get @secrets "drive-backup-token")) (str/includes? (:body (get-page)) "トークン: 未保存"))
         [(:status r) (keys @secrets)])
  (check "§6-1 入れ直す前に始めた同意の待ちも消える" (str/includes? (:body (finish! (redirect-url q "CODE-STALE"))) "すでに使われた URL")))
(let [{:keys [q]} (start!)]
  (check "§6-2 入れ直した後の同意は新しい client ID で始まる" (= client-id-2 (get q "client_id")) (get q "client_id")))
;; ---------------------------------------------------------------- §2-4 復元鍵（restic）
(def shown-keys (atom []))
(defn key-secret [] (get-in @secrets ["drive-backup-restic" "password"]))
(defn key-confirmed-at [] (get-in @secrets [:meta "drive-backup-restic" "codex-drive-backup/confirmed-at"]))
(defn fp [k] (subs (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String k "UTF-8")))) 0 8))
(defn gen-key! [] (let [r (post "/key/generate" {"csrf" csrf})
                        k (second (re-find #"id=restic-key>([A-Za-z0-9_-]+)<" (str (:body r))))]
                    (when k (swap! shown-keys conj k))
                    (assoc r :key k)))
(defn confirm-key! [k] (post "/key/confirm" {"csrf" csrf "key" k}))

(check "2-8 鍵の作成も csrf 不一致は 403" (= 403 (:status (post "/key/generate" {"csrf" "bad"}))))
(check "§2-4 初期は「鍵: 未作成」" (str/includes? (:body (get-page)) "鍵: 未作成"))
(let [r (confirm-key! "anything")]
  (check "§2-4 未作成で確認すると 400 key_not_generated・Secret は作らない"
         (and (= 400 (:status r)) (str/includes? (:body r) "まだ作られていません") (nil? (key-secret))) (:status r)))
(reset! k8s-fail true)
(let [r (gen-key!)]
  (check "§2-4 鍵の保存に失敗したら 400 secret_failed・鍵は画面に出さない"
         (and (= 400 (:status r)) (nil? (:key r)) (nil? (key-secret))) (:status r)))
(reset! k8s-fail false)
(let [r1 (gen-key!) k1 (:key r1) page (:body (get-page))]
  (check "§2-4 作ると 32 バイト乱数の base64url（43 文字）を Secret drive-backup-restic の password に保存し、その応答にだけ全文を出す"
         (and (= 200 (:status r1)) (= 43 (count k1)) (= k1 (key-secret))) [(:status r1) (count k1)])
  (check "§2-4 作った応答と状態欄に指紋（sha256 先頭 8 桁）を出す"
         (and (str/includes? (:body r1) (fp k1)) (str/includes? page (str "鍵: 作成済み・未確認（指紋 " (fp k1)))) page)
  (check "§2-4 以後の画面には鍵の全文を出さない" (not (str/includes? page k1)))
  (check "§2-4 作っただけでは確認済みにならない" (nil? (key-confirmed-at)))
  (let [r2 (gen-key!) k2 (:key r2)]
    (check "§2-4 未確認なら作り直せる（新しい鍵で上書き）" (and (= 200 (:status r2)) (not= k1 k2) (= k2 (key-secret))) (:status r2))
    (let [wrong (str (subs k2 0 42) (if (= \A (last k2)) "B" "A"))
          r3 (confirm-key! wrong)]
      (check "§2-4 例: 1 文字違いは 400 key_mismatch・未確認のまま"
             (and (= 400 (:status r3)) (str/includes? (:body r3) "一致しません") (nil? (key-confirmed-at))) (:status r3)))
    (let [r4 (confirm-key! k1)]
      (check "§2-4 上書き前の鍵では確認できない" (and (= 400 (:status r4)) (nil? (key-confirmed-at))) (:status r4)))
    (let [r5 (confirm-key! (str "  " k2 "\n"))
          page (:body (get-page))]
      (check "§2-4 全文一致（前後の空白は除く）で確認済み" (and (= 200 (:status r5)) (some? (key-confirmed-at))) (:status r5))
      (check "§2-4 状態欄は「確認済み」と指紋" (str/includes? page (str "鍵: 確認済み（指紋 " (fp k2))) page)
      (check "§2-4 確認の応答にも鍵の全文を出さない" (not (str/includes? (:body r5) k2))))
    (let [at (key-confirmed-at) r6 (gen-key!)]
      (check "§2-4 例: 確認済みで「作る」は 400 key_locked・鍵も確認も変わらない"
             (and (= 400 (:status r6)) (str/includes? (:body r6) "作り直せません") (nil? (:key r6))
                  (= k2 (key-secret)) (= at (key-confirmed-at))) (:status r6))
      (let [r7 (confirm-key! "not-the-key")]
        (check "§2-4 確認済みで不一致を貼っても確認済みのまま" (and (= 400 (:status r7)) (= at (key-confirmed-at)) (= k2 (key-secret))) (:status r7))))
    ;; 準備欄: client-id-2 に入れ直した後なのでトークンはない。
    (check "§2-4 トークンが無ければ準備欄は「まだ」でトークンを挙げる"
           (let [b (:body (get-page))] (and (str/includes? b "バックアップの準備: まだ") (str/includes? b "トークン") (not (str/includes? b "そろいました")))))
    (register! client-id client-secret)
    (check "§2-4 client を入れ直しても確認済みの鍵は残る" (and (= k2 (key-secret)) (some? (key-confirmed-at))))
    (let [{:keys [q]} (start!) r (finish! (redirect-url q "CODE-READY"))
          b (:body (get-page))]
      (check "§2-4 トークン保存済み かつ 鍵確認済みで「バックアップの準備: そろいました」"
             (and (= 200 (:status r)) (str/includes? b "バックアップの準備: そろいました") (= k2 (key-secret))) b))))

;; §2-4 トークン Secret の中身が不正なら「そろいました」にしない
(let [good (get @secrets "drive-backup-token")]
  (doseq [[label bad] [["空" ""] ["不正 JSON" "{not json"] ["refresh_token なし" (json/generate-string {:access_token "AT-SECRET-Z"})]]]
    (swap! secrets assoc "drive-backup-token" {"token" bad})
    (let [b (:body (get-page))]
      (check (str "§2-4 例: トークン Secret の token が" label "なら準備欄は「まだ」でトークンを挙げ、トークン欄は「中身が不正」")
             (and (str/includes? b "バックアップの準備: まだ") (not (str/includes? b "そろいました")) (str/includes? b "トークン: 中身が不正")) b)))
  (swap! secrets assoc "drive-backup-token" good)
  (check "§2-4 正しいトークンに戻すと「そろいました」" (str/includes? (:body (get-page)) "バックアップの準備: そろいました")))

;; 2-1 Access 確認は本文の解析より先
(let [raw (fn [hdrs] (http/post (str app-url "/client") {:throw false :client no-redirect :headers (merge {"Content-Type" "application/x-www-form-urlencoded"} hdrs) :body "csrf=%zz&client_id=%"}))]
  (check "2-1 例: ヘッダ無しの壊れた本文の POST は 403" (= 403 (:status (raw {}))))
  (check "2-1 例: ヘッダ有りで解析できない本文の POST は 400" (= 400 (:status (raw access)))))

(check "§6-4 serve の経路では Google の revoke を一度も呼ばない" (empty? @revoked) @revoked)

(p/destroy proc)
(let [{:keys [out err]} @proc logs (str out err)]
  (check "2-7 ログにトークン・コード・client シークレット・SA トークンを出さない"
         (not (re-find #"RT-SECRET|AT-SECRET|CODE-|GOCSPX|K8S-SA-TOKEN|state=" logs)) logs)
  (check "§6-3 既存ファイルが見えた保存はログに existing_visible" (str/includes? logs "existing_visible") logs)
  (check "§2-4 ログに復元鍵を出さない" (and (seq @shown-keys) (not-any? #(str/includes? logs %) @shown-keys))))

;; ---------------------------------------------------------------- §6-4 片付け（MODE=cleanup）
(defn cleanup! [rf] @(p/process ["bb" script] {:extra-env (assoc env "MODE" "cleanup" "RESULT_FILE" rf) :out :string :err :string}))
(let [rf (str (test-temp/file {:prefix "boxp1078-result"}))]
  (reset! secrets {"drive-backup-client" {"client_id" client-id "client_secret" client-secret}
                   "drive-backup-token" {"token" (json/generate-string {:access_token "AT-SECRET-X" :refresh_token "RT-SECRET-X"})}
                   "drive-backup-restic" {"password" "RESTIC-KEY-SECRET"}})
  (reset! revoked [])
  (let [c (cleanup! rf) out (json/parse-string (slurp rf) true)]
    (check "§2-5 片付けは refresh token を Google で revoke し、token と client の Secret を消し、復元鍵 drive-backup-restic は残す（exit 0）"
           (and (zero? (:exit c)) (= ["RT-SECRET-X"] @revoked) (= ["drive-backup-restic"] (keys (dissoc @secrets :meta)))) [(:exit c) @revoked (keys @secrets)])
    (check "§6-4 終了メッセージは {op, code=deleted, revoke=revoked}（秘密なし）"
           (= {:op "cleanup/delete" :code "deleted" :revoke "revoked"} out) out)
    (check "§6-4 片付けのログ・終了メッセージに秘密を出さない" (not (re-find #"RT-SECRET|AT-SECRET|RESTIC-KEY|GOCSPX|K8S-SA-TOKEN" (str (:out c) (:err c) (slurp rf)))))))
(let [rf (str (test-temp/file {:prefix "boxp1078-result"}))]
  (reset! secrets {"drive-backup-client" {"client_id" client-id "client_secret" client-secret}
                   "drive-backup-token" {"token" (json/generate-string {:access_token "AT-SECRET-Y" :refresh_token "RT-SECRET-Y"})}})
  (reset! revoke-status 400)
  (let [c (cleanup! rf) out (json/parse-string (slurp rf) true)]
    (check "§6-4 revoke が失敗しても片付けは止めず Secret を消し、revoke_failed を記録する"
           (and (zero? (:exit c)) (empty? (dissoc @secrets :meta)) (= {:op "cleanup/delete" :code "deleted" :revoke "revoke_failed"} out)) out))
  (reset! revoke-status 200))
(let [rf (str (test-temp/file {:prefix "boxp1078-result"}))]
  (reset! revoked [])
  (let [c (cleanup! rf) out (json/parse-string (slurp rf) true)]
    (check "§6-4 Secret が無ければ revoke せず not_found（exit 0）"
           (and (zero? (:exit c)) (empty? @revoked) (= {:op "cleanup/delete" :code "not_found" :revoke "skipped"} out)) out)))

(srv/server-stop! mock)
(println (if (zero? @failures) "ALL OK" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
