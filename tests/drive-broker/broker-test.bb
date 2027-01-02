#!/usr/bin/env bb
;; BOXP-815: drive-broker の振る舞いテスト。
;; 期待値は Obsidian Projects/google-drive-broker/spec.md（現行仕様）の規則と §3 の例から書いている。
;; 相手は模擬 TokenReview・模擬 Secret・模擬 Google API（1 つの http-kit サーバ）で、実 Google の挙動ではない。
;; broker は別 process で起動し、外から HTTP で叩く（NetworkPolicy による port 8081 の遮断はここでは見られない）。
(require '[clojure.string :as str] '[clojure.java.io :as io] '[cheshire.core :as json]
         '[babashka.process :as p] '[babashka.http-client :as http] '[org.httpkit.server :as srv])
(load-file (str (babashka.fs/normalize (babashka.fs/path *file* "../../lib/temp.bb"))))
(import '(java.net URI URLDecoder))

(def script "argoproj/drive-broker/scripts/broker.clj")
(def tmp (.toFile (test-temp/dir {:prefix "drive-broker-test"})))
(def sa-token-file (doto (io/file tmp "sa-token") (spit "broker-sa-token")))

(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok?
    (println "ok  " label)
    (do (swap! failures inc) (println "FAIL" label (or detail "")))))

;; ---------------------------------------------------------------- mock
(def reqs (atom []))
(def secret (atom nil))            ;; stored Secret object (map) or nil
(def account (atom "owner@example.com"))
(def drive-version (atom "7"))
(def t7 "2026-11-07T00:00:00.000Z")
(def modified (atom t7))       ;; Drive の modifiedTime（spec 2-7: broker の version はこれ）
(def refresh-ok (atom true))
(def secrets-in-google (atom #{})) ;; refresh tokens issued
(def revoked (atom []))
(def patch-bump (atom false))   ;; 真なら中身の PATCH は 300ms かかり、Drive の version を 1 上げる

(defn tick [t] (str (.plusMillis (java.time.Instant/parse t) 1)))
(defn jresp [status body] {:status status :headers {"Content-Type" "application/json"} :body (json/generate-string body)})
(defn parse-form [s] (into {} (for [kv (str/split (or s "") #"&") :when (seq kv) :let [[k v] (str/split kv #"=" 2)]]
                                [(URLDecoder/decode k "UTF-8") (URLDecoder/decode (or v "") "UTF-8")])))

(def tokens {"tok-hermes" "system:serviceaccount:hermes-agent:default"
             "tok-runner" "system:serviceaccount:codex-workspace:codex-workspace"
             "tok-other" "system:serviceaccount:default:default"})

(def file-meta {"id" "F1" "name" "見積メモ" "mimeType" "text/plain" "version" "7" "trashed" false "size" "5"})
(def big-doc-meta {"id" "D2" "name" "大きな文書" "mimeType" "application/vnd.google-apps.document" "version" "1" "trashed" false})
(def huge-doc-meta {"id" "D3" "name" "巨大な文書" "mimeType" "application/vnd.google-apps.document" "version" "1" "trashed" false})
(def native-meta {"P1" {"id" "P1" "name" "発表" "mimeType" "application/vnd.google-apps.presentation" "version" "2" "trashed" false}
                  "S1" {"id" "S1" "name" "家計" "mimeType" "application/vnd.google-apps.spreadsheet" "version" "4" "trashed" false}
                  "G1" {"id" "G1" "name" "図" "mimeType" "application/vnd.google-apps.drawing" "version" "1" "trashed" false}})
(def doc-meta {"id" "D1" "name" "議事録" "mimeType" "application/vnd.google-apps.document" "version" "3" "trashed" false})

(defn handler [req]
  (let [body (some-> (:body req) slurp)
        m (:request-method req) uri (:uri req)
        q (parse-form (:query-string req))
        r {:method m :uri uri :query q :body body :auth (get-in req [:headers "authorization"])}]
    (swap! reqs conj r)
    (cond
      ;; --- k8s
      (and (= m :post) (= uri "/apis/authentication.k8s.io/v1/tokenreviews"))
      (let [spec (get (json/parse-string body) "spec")
            user (get tokens (get spec "token"))]
        (jresp 201 {"status" (if (and user (= ["drive-broker"] (get spec "audiences")))
                               {"authenticated" true "user" {"username" user} "audiences" ["drive-broker"]}
                               {"authenticated" false})}))
      (= uri "/api/v1/namespaces/drive-broker/secrets/drive-broker-state")
      (case m
        :get (if @secret (jresp 200 @secret) (jresp 404 {}))
        :put (do (reset! secret (json/parse-string body)) (jresp 200 @secret)))
      (and (= m :post) (= uri "/api/v1/namespaces/drive-broker/secrets"))
      (do (reset! secret (json/parse-string body)) (jresp 201 @secret))
      ;; --- google oauth
      (= uri "/token")
      (let [f (parse-form body)]
        (case (get f "grant_type")
          "authorization_code" (let [_ (when (= "slow" (get f "code")) (Thread/sleep 800))
                                     rt (str "refresh-" (get f "code"))]
                                 (swap! secrets-in-google conj rt)
                                 (jresp 200 {"access_token" (str "access-" (get f "code")) "expires_in" 3600
                                             "refresh_token" rt
                                             "scope" (if (= "noscope" (get f "code")) "openid" "https://www.googleapis.com/auth/drive")}))
          "refresh_token" (if @refresh-ok
                            (jresp 200 {"access_token" "access-refreshed" "expires_in" 3600})
                            (jresp 400 {"error" "invalid_grant"}))))
      (= uri "/revoke") (do (swap! revoked conj (get (parse-form body) "token")) (jresp 200 {}))
      ;; --- drive
      (= uri "/drive/v3/about") (jresp 200 {"user" {"emailAddress" (if (= "Bearer access-intruder" (get-in req [:headers "authorization"]))
                                                                     "intruder@example.com" @account)}})
      (and (= m :get) (re-matches #"/drive/v3/files/(P1|S1|G1)" uri)) (jresp 200 (get native-meta (subs uri 16)))
      (and (= m :patch) (re-matches #"/upload/drive/v3/files/(D1|P1|S1|G1)" uri)) (jresp 200 {"id" (subs uri 23)})
      (and (= m :get) (= uri "/drive/v3/files")) (jresp 200 {"files" [file-meta] "nextPageToken" "NP"})
      (and (= m :get) (= uri "/drive/v3/files/F1"))
      (if (= "media" (get q "alt")) {:status 200 :body "hello"} (jresp 200 (assoc file-meta "version" @drive-version "modifiedTime" @modified)))
      (and (= m :get) (= uri "/drive/v3/files/D1")) (jresp 200 doc-meta)
      (and (= m :get) (= uri "/drive/v3/files/D1/export")) {:status 200 :body "# 議事録\n"}
      (and (= m :get) (= uri "/drive/v3/files/D2")) (jresp 200 big-doc-meta)
      (and (= m :get) (= uri "/drive/v3/files/D2/export")) {:status 200 :body (apply str (repeat (inc (* 5 1024 1024)) "a"))}
      (and (= m :get) (= uri "/drive/v3/files/D3")) (jresp 200 huge-doc-meta)
      ;; Drive API: export over 10 MB is refused with 403 exportSizeLimitExceeded
      (and (= m :get) (= uri "/drive/v3/files/D3/export")) (jresp 403 {"error" {"code" 403 "errors" [{"reason" "exportSizeLimitExceeded" "domain" "global"}]}})
      (and (= m :get) (= uri "/drive/v3/files/NOPE")) (jresp 404 {"error" {"errors" [{"reason" "notFound"}]}})
      (and (= m :patch) (= uri "/drive/v3/files/G1")) (jresp 200 (merge (get native-meta "G1") (json/parse-string body)))
      (and (= m :patch) (= uri "/drive/v3/files/F1")) (jresp 200 (merge file-meta (json/parse-string body)))
      (and (= m :patch) (= uri "/upload/drive/v3/files/F1"))
      (if @patch-bump
        (do (Thread/sleep 300) (jresp 200 (assoc file-meta "version" (swap! drive-version #(str (inc (parse-long %)))) "modifiedTime" (swap! modified tick))))
        (jresp 200 file-meta))
      (and (= m :post) (= uri "/drive/v3/files")) (jresp 200 (merge {"id" "NEW"} (json/parse-string body)))
      (and (= m :post) (= uri "/upload/drive/v3/files")) (jresp 200 {"id" "NEWU" "name" "x"})
      :else (jresp 599 {"unexpected" uri}))))

(def mock (srv/run-server handler {:port 0 :legacy-return-value? false}))
(def mport (srv/server-port mock))
(def mbase (str "http://127.0.0.1:" mport))

;; ServerSocket 0 は OS が自動で配る番号なので、2 回引くと同じ番号が返ったり、broker が開く前に別の socket へ配られたりして、
;; broker が Address already in use で起動できないことがある。自動で配られない範囲から、API と管理で重ならないように選ぶ。
(defn free-port [base]
  (let [port (+ base (rand-int 5000))]
    (if (try (with-open [_ (java.net.ServerSocket. port)] true) (catch java.net.BindException _ false)) port (recur base))))
(def api-port (free-port 20000))
(def admin-port (free-port 25000))
(def log-file (io/file tmp "broker.log"))

(def proc
  (p/process {:out (str log-file) :err (str log-file)
              :extra-env {"PORT" (str api-port) "ADMIN_PORT" (str admin-port)
                          "GOOGLE_API_BASE" mbase "GOOGLE_TOKEN_URL" (str mbase "/token")
                          "GOOGLE_REVOKE_URL" (str mbase "/revoke")
                          "GOOGLE_AUTH_URL" "https://accounts.example/auth"
                          "K8S_API" mbase "K8S_TOKEN_FILE" (str sa-token-file)
                          "POD_NAMESPACE" "drive-broker" "PENDING_TTL_SECONDS" "2"}}
             "bb" script))

(defn wait-up []
  (loop [i 0]
    (when (> i 150) (println (slurp log-file)) (throw (ex-info "broker did not start" {})))
    (when-not (try (= 200 (:status (http/get (str "http://127.0.0.1:" api-port "/healthz") {:throw false}))) (catch Exception _ false))
      (Thread/sleep 100) (recur (inc i)))))
(wait-up)

(defn api [method path & [{:keys [token body]}]]
  (let [r (http/request {:method method :uri (str "http://127.0.0.1:" api-port path) :throw false
                         :headers (cond-> {"Content-Type" "application/json"} token (assoc "Authorization" (str "Bearer " token)))
                         :body (some-> body json/generate-string)})]
    (assoc r :json (try (json/parse-string (:body r)) (catch Exception _ nil)))))

(defn google-writes [] (filter #(and (#{:patch :post} (:method %)) (str/includes? (:uri %) "/files")) @reqs))

;; ---------------------------------------------------------------- 未連携
(let [r (api :get "/v1/status" {:token "tok-runner"})]
  (check "未連携: status は 200 connected=false" (and (= 200 (:status r)) (false? (get-in r [:json "connected"]))) r))
(let [r (api :get "/v1/files?query=x" {:token "tok-runner"})]
  (check "未連携: 検索は 503 not_connected" (and (= 503 (:status r)) (= "not_connected" (get-in r [:json "error"]))) (:body r)))
(let [r (api :get "/v1/status")]
  (check "トークンなしは 401" (= 401 (:status r))))
(let [r (api :get "/v1/status" {:token "tok-other"})]
  (check "許可外の ServiceAccount は 403" (= 403 (:status r))))
(let [r (api :get "/v1/status" {:token "tok-unknown"})]
  (check "無効なトークンは 401" (= 401 (:status r))))

;; ---------------------------------------------------------------- 管理画面（同意）
(defn admin [method path & [{:keys [form access] :or {access true}}]]
  (http/request {:method method :uri (str "http://127.0.0.1:" admin-port path) :throw false
                 :headers (cond-> {"Content-Type" "application/x-www-form-urlencoded"}
                            access (assoc "Cf-Access-Jwt-Assertion" "jwt"))
                 :body (when form (str/join "&" (for [[k v] form] (str k "=" (java.net.URLEncoder/encode (str v) "UTF-8")))))}))

(check "管理画面: Access の JWT ヘッダがなければ 403" (= 403 (:status (admin :get "/" {:access false}))))
(def csrf (second (re-find #"name=csrf value=([A-Za-z0-9_-]+)" (:body (admin :get "/")))))
(check "管理画面: csrf がない POST は 403" (= 403 (:status (admin :post "/client" {:form {"client" "{}"}}))))
(def client-json (json/generate-string {"installed" {"client_id" "cid" "client_secret" "CLIENT-SECRET-xyz"}}))
(let [r (admin :post "/client" {:form {"csrf" csrf "client" client-json}})]
  (check "client JSON を保存できる" (= 200 (:status r)))
  (check "管理画面に client secret を出さない" (not (str/includes? (:body r) "CLIENT-SECRET-xyz"))))

(defn start-consent []
  (let [b (:body (admin :post "/consent/start" {:form {"csrf" csrf}}))
        url (some-> (re-find #"href=\"([^\"]+)\"" b) second (str/replace "&amp;" "&"))
        qs (parse-form (.getRawQuery (URI. url)))]
    qs))
(defn finish [code st] (admin :post "/consent/finish" {:form {"csrf" csrf "redirect" (str "http://localhost:1/?code=" code "&state=" st)}}))

(let [qs (start-consent)]
  (check "同意 URL の scope は drive だけ" (= "https://www.googleapis.com/auth/drive" (get qs "scope")) qs)
  (check "同意 URL は PKCE S256 と state つき" (and (= "S256" (get qs "code_challenge_method")) (seq (get qs "state"))))
  (check "state が違えば 400 state_mismatch" (= 400 (:status (finish "c0" "wrong"))))
  (Thread/sleep 2500)
  (let [r (finish "c0" (get qs "state"))]
    (check "期限切れの state は 400 state_expired" (and (= 400 (:status r)) (str/includes? (:body r) "期限")) (:status r))))
(let [qs (start-consent)
      r (finish "noscope" (get qs "state"))]
  (check "drive scope がない交換は 400 で捨てて失効させる" (and (= 400 (:status r)) (some #{"refresh-noscope"} @revoked)) [(:status r) @revoked]))
;; §3: 未固定のとき、交換中の同意 A（遅い）の間に別アカウント B の同意を完了しようとしても、固定は A だけ。
(let [qa (start-consent)
      fa (future (finish "slow" (get qa "state")))
      _ (Thread/sleep 200)
      qb (start-consent)
      rb (finish "intruder" (get qb "state"))
      ra @fa
      saved (some-> @secret (get-in ["data" "state"]) (->> (.decode (java.util.Base64/getDecoder))) (String. "UTF-8"))]
  (check "未固定での同時の同意: 先の A が連携し、後の別アカウント B は 409 account_mismatch"
         (and (= 200 (:status ra)) (= 409 (:status rb))) [(:status ra) (:status rb)])
  (check "未固定での同時の同意: Secret は A のまま、B の新トークンは失効"
         (and saved (str/includes? saved "refresh-slow") (not (str/includes? saved "intruder")) (some #{"refresh-intruder"} @revoked))
         [saved @revoked]))
(let [qs (start-consent)
      r (finish "c1" (get qs "state"))]
  (check "初回の同意で連携し、アカウントを固定する" (and (= 200 (:status r)) (str/includes? (:body r) "owner@example.com")) (:status r))
  (check "Secret に保存し、refresh token を持つ"
         (some-> @secret (get-in ["data" "state"]) (->> (.decode (java.util.Base64/getDecoder))) (String. "UTF-8") (str/includes? "refresh-c1"))))
(let [r (api :get "/v1/status" {:token "tok-hermes"})]
  (check "連携済み: status は connected=true で、トークンは返さない"
         (and (true? (get-in r [:json "connected"])) (not (str/includes? (:body r) "refresh-c1"))
              (not (str/includes? (:body r) "access-"))) (:body r))
  (check "連携済み: status は最後の同意時刻 boundAt を返す（spec 2-17）"
         (some? (try (java.time.Instant/parse (str (get-in r [:json "boundAt"]))) (catch Exception _ nil))) (:body r)))

(reset! account "someone-else@example.com")
(let [qs (start-consent)
      r (finish "c2" (get qs "state"))]
  (check "別アカウントの同意は 409 account_mismatch で、新トークンを失効させる"
         (and (= 409 (:status r)) (some #{"refresh-c2"} @revoked)) [(:status r) @revoked])
  (check "別アカウントの同意後も連携は元のまま"
         (str/includes? (String. (.decode (java.util.Base64/getDecoder) (get-in @secret ["data" "state"])) "UTF-8") "refresh-c1")))
(reset! account "owner@example.com")

;; ---------------------------------------------------------------- 連携済みの API
(reset! reqs [])
(let [r (api :get (str "/v1/files?query=" (java.net.URLEncoder/encode "見積" "UTF-8")) {:token "tok-runner"})
      g (last (filter #(= "/drive/v3/files" (:uri %)) @reqs))]
  (check "検索は 200" (= 200 (:status r)) (:body r))
  (check "検索式は fullText contains '見積' and trashed = false"
         (= "fullText contains '見積' and trashed = false" (get-in g [:query "q"])) (get-in g [:query "q"]))
  (check "既定は 20 件" (= "20" (get-in g [:query "pageSize"])))
  (check "Drive には broker の access token で行く（呼び出し元のトークンは渡さない）"
         (= "Bearer access-c1" (:auth g)) (:auth g)))
(api :get "/v1/files?name=a'b&limit=500" {:token "tok-runner"})
(let [g (last (filter #(= "/drive/v3/files" (:uri %)) @reqs))]
  (check "名前の引用符はエスケープされ、上限は 50 件"
         (and (= "name contains 'a\\'b' and trashed = false" (get-in g [:query "q"])) (= "50" (get-in g [:query "pageSize"])))
         (:query g)))

(reset! reqs [])
(let [r (api :patch "/v1/files/F1" {:token "tok-hermes" :body {"name" "新名"}})
      w (google-writes)]
  (check "名前の変更は 200" (= 200 (:status r)) (:body r))
  (check "Google へは名前だけを送る" (and (= 1 (count w)) (= {"name" "新名"} (json/parse-string (:body (first w))))) w))

(reset! reqs [])
(doseq [[label body] [["addParents" {"addParents" "X"}] ["parents" {"parents" ["X"]}] ["trashed" {"trashed" true}]
                      ["permissions" {"permissions" []}] ["writersCanShare" {"writersCanShare" true}]]]
  (let [r (api :patch "/v1/files/F1" {:token "tok-runner" :body body})]
    (check (str "更新に " label " があれば 400 forbidden_field")
           (and (= 400 (:status r)) (= "forbidden_field" (get-in r [:json "error"]))) (:body r))))
(check "禁止項目の更新は Google へ何も送らない" (empty? (filter #(not= "/apis/authentication.k8s.io/v1/tokenreviews" (:uri %)) @reqs)))

(doseq [[m path] [[:delete "/v1/files/F1"] [:post "/v1/files/F1/permissions"] [:post "/v1/files/F1/copy"]
                  [:put "/v1/files/F1"] [:delete "/v1/files/F1/permissions/p"] [:post "/v1/files/F1/trash"]]]
  (check (str (name m) " " path " は 404（道がない）") (= 404 (:status (api m path {:token "tok-runner"})))))

(reset! reqs [])
(let [r (api :get "/v1/files/F1" {:token "tok-runner"})]
  (check "ファイル情報の version は Drive の modifiedTime（spec 2-7）" (= t7 (get-in r [:json "version"])) (:body r)))
(let [r (api :patch "/v1/files/F1" {:token "tok-hermes" :body {"content" "x" "expectedVersion" "2026-11-01T00:00:00.000Z"}})]
  (check "expectedVersion がいまの modifiedTime と違えば 409 version_conflict（version はいまの modifiedTime）"
         (and (= 409 (:status r)) (= "version_conflict" (get-in r [:json "error"])) (= t7 (get-in r [:json "version"]))) (:body r))
  (check "version 不一致では書かない" (empty? (google-writes))))
(let [r (api :patch "/v1/files/F1" {:token "tok-hermes" :body {"content" "x" "expectedVersion" t7}})]
  (check "expectedVersion が一致すれば中身を書く" (and (= 200 (:status r)) (= 1 (count (google-writes)))) (:body r)))
;; §3: Drive の番号だけ進み modifiedTime は同じ（実地: 作成直後に 1→3）なら誤って 409 にしない
(reset! reqs [])
(reset! drive-version "9")
(let [r (api :patch "/v1/files/F1" {:token "tok-hermes" :body {"content" "y" "expectedVersion" t7}})]
  (check "Drive の番号だけ進んでも modifiedTime が同じなら 200（previousVersion=modifiedTime）"
         (and (= 200 (:status r)) (= t7 (get-in r [:json "previousVersion"])) (= 1 (count (google-writes)))) (:body r)))
(reset! drive-version "7")

;; §3: 同じ expectedVersion の同時更新は片方だけ通る（broker 内の鍵）。hermes の書き込みで数える。
(reset! reqs [])
(reset! drive-version "7")
(reset! patch-bump true)
(let [fs (doall (for [i (range 2)] (future (api :patch "/v1/files/F1" {:token "tok-hermes" :body {"content" (str "c" i) "expectedVersion" t7}}))))
      rs (mapv deref fs)
      ok (filter #(= 200 (:status %)) rs)]
  (check "同時の更新は片方だけ 200、もう片方は 409 version_conflict"
         (and (= 1 (count ok)) (= 1 (count (filter #(and (= 409 (:status %)) (= "version_conflict" (get-in % [:json "error"]))) rs))))
         (mapv :status rs))
  (check "成功した方の応答に previousVersion=T7" (= t7 (get-in (first ok) [:json "previousVersion"])) (:body (first ok)))
  (check "同時の更新で Google へ書くのは 1 回" (= 1 (count (google-writes))) (count (google-writes))))
(reset! patch-bump false)
(reset! drive-version "7")
(reset! modified t7)

(let [r (api :post "/v1/files" {:token "tok-runner" :body {"name" "t" "parents" ["X"]}})]
  (check "作成に未知の項目があれば 400" (= 400 (:status r))))
(let [r (api :post "/v1/files" {:token "tok-runner" :body {"name" "t" "convertTo" "spreadsheet"}})]
  (check "convertTo は document だけ" (= 400 (:status r))))

(let [r (api :get "/v1/files/D1/content" {:token "tok-runner"})]
  (check "Google ドキュメントは Markdown で読める"
         (and (= 200 (:status r)) (= "text/markdown" (get-in r [:json "contentType"])) (= "# 議事録\n" (get-in r [:json "content"]))) (:body r)))
(let [r (api :get "/v1/files/D2/content" {:token "tok-runner"})]
  (check "書き出し結果が 5 MiB を超えれば 413 too_large で中身を返さない"
         (and (= 413 (:status r)) (= "too_large" (get-in r [:json "error"])) (nil? (get-in r [:json "content"]))) (:status r)))
(let [r (api :get "/v1/files/D3/content" {:token "tok-runner"})]
  (check "Google が書き出しを exportSizeLimitExceeded で拒否しても 413 too_large"
         (and (= 413 (:status r)) (= "too_large" (get-in r [:json "error"])) (nil? (get-in r [:json "content"]))) (:body r)))
(let [r (api :get "/v1/files/F1/content" {:token "tok-runner"})]
  (check "text/* はそのまま文字列で読める" (= "hello" (get-in r [:json "content"])) (:body r)))
(let [r (api :get "/v1/files/NOPE" {:token "tok-runner"})]
  (check "Google の 404 は 404 google_error と reason だけ"
         (and (= 404 (:status r)) (= "google_error" (get-in r [:json "error"])) (= "notFound" (get-in r [:json "reason"]))) (:body r)))
(check "不正な fileId は 400" (= 400 (:status (api :get "/v1/files/a.b" {:token "tok-runner"}))))

;; §2-15: Google 形式へ中身を書くときは変換表にある形式だけ。表に無ければ Google へ送らず 415。
(defn upload-part-type [id]
  (some->> (filter #(= (str "/upload/drive/v3/files/" id) (:uri %)) @reqs) last :body
           (re-seq #"Content-Type: ([^\r;]+)") second second))
(reset! reqs [])
(let [r (api :patch "/v1/files/P1" {:token "tok-hermes" :body {"content" "見出し"}})]
  (check "スライドへ文字列（text/plain）は 415 unsupported_import で Google へ送らない"
         (and (= 415 (:status r)) (= "unsupported_import" (get-in r [:json "error"])) (empty? (google-writes))) (:body r)))
(let [r (api :patch "/v1/files/P1" {:token "tok-hermes" :body {"contentBase64" "UEsDBA==" "mimeType" "application/vnd.openxmlformats-officedocument.presentationml.presentation"}})]
  (check "スライドへ pptx は pptx として送る"
         (and (= 200 (:status r)) (= "application/vnd.openxmlformats-officedocument.presentationml.presentation" (upload-part-type "P1"))) [(:body r) (upload-part-type "P1")]))
(let [r (api :patch "/v1/files/S1" {:token "tok-hermes" :body {"content" "a,b\n1,2\n"}})]
  (check "スプレッドシートへ文字列は text/csv で送る" (and (= 200 (:status r)) (= "text/csv" (upload-part-type "S1"))) [(:body r) (upload-part-type "S1")]))
(let [r (api :patch "/v1/files/D1" {:token "tok-hermes" :body {"content" "# 新\n"}})]
  (check "Google ドキュメントへ文字列は text/markdown で送る" (and (= 200 (:status r)) (= "text/markdown" (upload-part-type "D1"))) [(:body r) (upload-part-type "D1")]))
(reset! reqs [])
(let [r (api :patch "/v1/files/D1" {:token "tok-hermes" :body {"content" "x" "mimeType" "image/png"}})]
  (check "Google ドキュメントへ表に無い形式（image/png）は 415" (and (= 415 (:status r)) (empty? (google-writes))) (:body r)))
(let [r (api :patch "/v1/files/G1" {:token "tok-hermes" :body {"content" "x"}})]
  (check "表に無い Google 形式（図形描画）へ中身は 415" (and (= 415 (:status r)) (empty? (google-writes))) (:body r)))
(let [r (api :patch "/v1/files/G1" {:token "tok-hermes" :body {"name" "図2"}})]
  (check "表に無い Google 形式でも名前の変更はできる" (= 200 (:status r)) (:body r)))

;; 書き込み上限: runner は直近 10 分で 20 回まで。ここまで runner の書き込み成功は 0 回。
(let [rs (doall (for [i (range 21)] (api :post "/v1/files" {:token "tok-runner" :body {"name" (str "t" i) "folder" true}})))]
  (check "runner の 20 回目までの作成は 200" (every? #(= 200 (:status %)) (take 20 rs)) (map :status rs))
  (check "runner の 21 回目の作成は 429 write_rate_limited" (= 429 (:status (last rs))) (:status (last rs))))
(check "書き込み上限は呼び名ごと（hermes は別に数える）"
       (= 200 (:status (api :post "/v1/files" {:token "tok-hermes" :body {"name" "h" "content" "abc"}}))))

;; refresh 失敗（invalid_grant）は access token が 1 時間 cache されるため、ここでは見ない（実地確認で見る）。

;; ---------------------------------------------------------------- CLI（drive.sh）
(def cli "argoproj/drive-broker/client/drive.sh")
(def cli-token (doto (io/file tmp "caller-token") (spit "tok-runner")))
(def cli-token-hermes (doto (io/file tmp "caller-token-hermes") (spit "tok-hermes")))
(defn run-cli [args & [in tok]]
  (apply p/sh (cond-> {:extra-env {"DRIVE_BROKER_URL" (str "http://127.0.0.1:" api-port) "DRIVE_BROKER_TOKEN_FILE" (str (or tok cli-token))}}
          in (assoc :in in))
        (into ["sh" cli] args)))
(reset! reqs [])
(let [r (run-cli ["search" "--query" "見 積" "--name" "a&b" "--limit" "3"])
      g (last (filter #(= "/drive/v3/files" (:uri %)) @reqs))]
  (check "CLI: search は終了 0 で、空白・記号を含む語をそのまま渡す"
         (and (zero? (:exit r)) (= "fullText contains '見 積' and name contains 'a&b' and trashed = false" (get-in g [:query "q"]))
              (= "3" (get-in g [:query "pageSize"]))) [(:exit r) (:err r) (:query g)]))
(let [r (run-cli ["status"])]
  (check "CLI: status は終了 0" (and (zero? (:exit r)) (str/includes? (:out r) "connected")) r))
(let [r (run-cli ["update" "F1"] "{\"addParents\":\"X\"}")]
  (check "CLI: 拒否（4xx）は終了 4（本文が届き forbidden_field）" (and (= 4 (:exit r)) (str/includes? (:out r) "forbidden_field")) r))
(let [r (run-cli ["create"] "{\"name\":\"cli\",\"content\":\"本文\"}" cli-token-hermes)]
  (check "CLI: create（hermes）は終了 0 で本文が Google へ届く" (and (zero? (:exit r)) (some #(str/includes? (str (:body %)) "本文") @reqs)) r))
(let [r (run-cli ["read" "../x"])]
  (check "CLI: 不正な id は送らずに終了 2" (= 2 (:exit r)) r))
(let [r (p/sh {:extra-env {"DRIVE_BROKER_TOKEN_FILE" "/nonexistent"}} "sh" cli "status")]
  (check "CLI: トークンがない Pod では終了 5" (= 5 (:exit r)) r))

;; ---------------------------------------------------------------- 記録
(p/destroy-tree proc)
(Thread/sleep 300)
(let [log (slurp log-file)]
  (check "監査ログにトークン・client secret を出さない"
         (not-any? #(str/includes? log %) ["refresh-c1" "access-c1" "CLIENT-SECRET-xyz" "tok-runner" "tok-hermes"]))
  (check "監査ログにファイル名・検索語・中身を出さない"
         (not-any? #(str/includes? log %) ["見積" "新名" "議事録" "hello"]))
  (check "監査ログは 1 操作 1 行で呼び名と操作を持つ"
         (some #(and (str/includes? % "\"client\":\"runner\"") (str/includes? % "\"op\":\"search\"")) (str/split-lines log))))

(srv/server-stop! mock)
(println (if (zero? @failures) "ALL OK" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
