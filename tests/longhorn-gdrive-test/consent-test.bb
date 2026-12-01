#!/usr/bin/env bb
;; BOXP-869: 同意ページ（argoproj/longhorn-gdrive-test/scripts/consent.clj）の振る舞いテスト。
;; 期待値は Obsidian Projects/longhorn-gdrive-test/spec.md（現行仕様）§2 の規則と例の表から書いている。
;; 相手は模擬 Google（token / revoke / about）と模擬 SSM（1 つの http-kit サーバ）で、実 Google・実 AWS の挙動ではない。
;; 署名（SigV4）は AWS 文書の例（IAM ListUsers, 2015-08-30）の既知の署名と比べる。
(require '[clojure.string :as str] '[cheshire.core :as json]
         '[babashka.process :as p] '[babashka.http-client :as http] '[org.httpkit.server :as srv])
(import '(java.net URI URLDecoder) '(java.security MessageDigest) '(java.util Base64))

(def script "argoproj/longhorn-gdrive-test/scripts/consent.clj")
(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok? (println "ok  " label)
      (do (swap! failures inc) (println "FAIL" label (or detail "")))))

;; ---------------------------------------------------------------- SigV4 known vector
(load-file script)
(let [auth (longhorn-gdrive-consent/sigv4-headers
            {:method "GET" :path "/" :query "Action=ListUsers&Version=2010-05-08"
             :headers {"content-type" "application/x-www-form-urlencoded; charset=utf-8"
                       "host" "iam.amazonaws.com" "x-amz-date" "20150830T123600Z"}
             :payload "" :access-key "AKIDEXAMPLE" :secret-key "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"
             :region "us-east-1" :service "iam" :amz-date "20150830T123600Z"})]
  (check "SigV4: AWS 文書の例と同じ署名"
         (str/ends-with? auth "Signature=5d672d79c15b13162d9279b0855cfba6789a8edb4c82c400e06b5924a6f2b5d7") auth))
(check "rclone の既定 client secret を復号できる（難読化文字列のままではない）"
       (let [s (longhorn-gdrive-consent/reveal longhorn-gdrive-consent/rclone-obscured-secret)]
         (and (seq s) (not= s longhorn-gdrive-consent/rclone-obscured-secret) (re-matches #"[\x21-\x7e]+" s))))

;; ---------------------------------------------------------------- mock
(def token-scope (atom "https://www.googleapis.com/auth/drive.file"))
(def ssm-fail (atom false))
;; 2-9: corpora ごとの模擬応答。:files 見えるファイル / :fail 500 / :incomplete / :next / :omit-files（files キーなし）
;; :incomplete-times n は最初の n 回だけ files=[]・incompleteSearch=true を返す（呼び直しの確認用）
;; :script は先に順に返す [status body] の列（TD-03: 403 利用枠超過などの呼び直し確認用）
(def default-corpus {:files [] :fail false :incomplete false :next nil :omit-files false :incomplete-times 0 :script []})
(def corpus (atom {"user" default-corpus "allDrives" default-corpus}))
(defn set-corpus! [c m] (swap! corpus assoc c (merge default-corpus m)))
(defn reset-corpus! [] (reset! corpus {"user" default-corpus "allDrives" default-corpus}))
(def files-delay-ms (atom 0)) ;; 2-1: files.list の応答を遅らせる（保存処理中の /healthz 確認用）
(def files-queries (atom []))
(def param (atom nil))       ;; {:value :version}
(def puts (atom 0))
(def revoked (atom []))
(def challenges (atom {}))   ;; code -> expected verifier check
(def ssm-auth (atom []))
(def n (atom 0))
(defn issue! [] (let [i (swap! n inc)] {:access (str "AT-SECRET-" i) :refresh (str "RT-SECRET-" i)}))
(def issued (atom []))

(defn jresp [status body & [ctype]] {:status status :headers {"Content-Type" (or ctype "application/json")} :body (json/generate-string body)})
(defn parse-form [s] (into {} (for [kv (str/split (or s "") #"&") :when (seq kv) :let [[k v] (str/split kv #"=" 2)]]
                                [(URLDecoder/decode k "UTF-8") (URLDecoder/decode (or v "") "UTF-8")])))
(defn s256 [v] (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String v "US-ASCII"))))

(defn handler [req]
  (let [body (some-> (:body req) slurp) uri (:uri req)]
    (cond
      (= uri "/token")
      (let [f (parse-form body)]
        (if (and (= "authorization_code" (get f "grant_type"))
                 (= "http://127.0.0.1:53682/" (get f "redirect_uri"))
                 (= "202264815644.apps.googleusercontent.com" (get f "client_id"))
                 (seq (get f "client_secret"))
                 (= (get @challenges (get f "code")) (s256 (str (get f "code_verifier")))))
          (let [t (issue!)] (swap! issued conj t)
            (jresp 200 {:access_token (:access t) :refresh_token (:refresh t) :expires_in 3599
                        :token_type "Bearer" :scope @token-scope}))
          (jresp 400 {:error "invalid_grant"})))
      (= uri "/revoke") (do (swap! revoked conj (get (parse-form body) "token")) (jresp 200 {}))
      (= uri "/drive/v3/files")
      (do (when (pos? @files-delay-ms) (Thread/sleep @files-delay-ms))
          (swap! files-queries conj [(get-in req [:headers "authorization"]) (parse-form (:query-string req))])
          (let [qs (parse-form (:query-string req)) cn (get qs "corpora" "user") c (get @corpus cn default-corpus)]
            (cond
              (seq (:script c)) (let [[st b] (first (:script c))]
                                  (swap! corpus update-in [cn :script] (comp vec rest))
                                  (jresp st b))
              (pos? (:incomplete-times c)) (do (swap! corpus update-in [cn :incomplete-times] dec)
                                               (jresp 200 {:files [] :incompleteSearch true}))
              (:fail c) (jresp 500 {:error "backendError"})
              :else
                (jresp 200 (cond-> {:incompleteSearch (:incomplete c)}
                             (not (:omit-files c)) (assoc :files (vec (take (Integer/parseInt (get qs "pageSize" "100")) (:files c))))
                             (:next c) (assoc :nextPageToken (:next c)))))))
      (= uri "/drive/v3/about") (jresp 200 {:user {:emailAddress "owner@example.com"}})
      (= uri "/") ;; SSM
      (let [target (get-in req [:headers "x-amz-target"]) b (json/parse-string body true)
            ctype "application/x-amz-json-1.1"]
        (swap! ssm-auth conj (get-in req [:headers "authorization"]))
        (case target
          "AmazonSSM.PutParameter"
          (if @ssm-fail (jresp 400 {:__type "AccessDeniedException"} ctype)
              (do (swap! puts inc)
                  (if (and (= "SecureString" (:Type b)) (true? (:Overwrite b))
                           (= "/lolice/longhorn-gdrive-test/rclone-drive-token" (:Name b)))
                    (do (swap! param (fn [p] {:value (:Value b) :version (inc (or (:version p) 0))}))
                        (jresp 200 {:Version (:version @param) :Tier "Standard"} ctype))
                    (jresp 400 {:__type "ValidationException"} ctype))))
          "AmazonSSM.GetParameter"
          (if-let [p @param]
            (jresp 200 {:Parameter {:Name (:Name b) :Version (:version p) :LastModifiedDate 1.7648E9
                                    :Value (if (:WithDecryption b) (:value p) "ENCRYPTED")}} ctype)
            (jresp 400 {:__type "ParameterNotFound"} ctype))
          "AmazonSSM.DeleteParameter" (do (reset! param nil) (jresp 200 {} ctype))
          (jresp 400 {:__type "UnknownOperationException"} ctype)))
      :else {:status 404})))

(def mock (srv/run-server #'handler {:port 0 :legacy-return-value? false}))
(def mport (srv/server-port mock))
(def base-mock (str "http://127.0.0.1:" mport))
(def app-port 18869)
(def app-url (str "http://127.0.0.1:" app-port))

(def env {"PORT" (str app-port) "PENDING_TTL_SECONDS" "2" "RETRY_BASE_MS" "5"
          "GOOGLE_TOKEN_URL" (str base-mock "/token") "GOOGLE_REVOKE_URL" (str base-mock "/revoke")
          "GOOGLE_AUTH_URL" "https://accounts.example/auth" "GOOGLE_API_BASE" base-mock
          "SSM_ENDPOINT" base-mock "AWS_ACCESS_KEY_ID" "AKIATESTWRITER" "AWS_SECRET_ACCESS_KEY" "aws-secret-xyz"})

(def proc (p/process ["bb" script] {:extra-env env :out :string :err :string}))
(loop [i 0] (when (and (< i 100) (not (try (= 200 (:status (http/get (str app-url "/healthz") {:throw false}))) (catch Exception _ false))))
              (Thread/sleep 100) (recur (inc i))))

(.addShutdownHook (Runtime/getRuntime) (Thread. (fn [] (p/destroy proc))))
(def no-redirect (http/client {:follow-redirects :never}))
(def access {"Cf-Access-Jwt-Assertion" "jwt"})
(defn get-page [] (http/get (str app-url "/") {:throw false :headers access}))
(def csrf (second (re-find #"name=csrf value=([A-Za-z0-9_-]+)" (:body (get-page)))))
(defn post [path form & [hdrs]]
  (http/post (str app-url path) {:throw false :client no-redirect :headers (merge access {"Content-Type" "application/x-www-form-urlencoded"} hdrs)
                                 :body (str/join "&" (for [[k v] form] (str k "=" (java.net.URLEncoder/encode (str v) "UTF-8"))))}))

(defn start! []
  (let [r (post "/consent/start" {"csrf" csrf})
        loc (get-in r [:headers "location"])
        q (parse-form (.getRawQuery (URI. loc)))]
    {:resp r :q q}))
(defn redirect-url [q code & [extra]]
  (swap! challenges assoc code (get q "code_challenge"))
  (str "http://127.0.0.1:53682/?state=" (get q "state") "&code=" code "&scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fdrive.file" extra))
(defn finish! [url] (post "/consent/finish" {"csrf" csrf "redirect" url}))

;; 2-1
(check "2-1 Access ヘッダなし GET / は 403" (= 403 (:status (http/get (str app-url "/") {:throw false}))))
(check "2-1 /healthz はヘッダなしで 200" (= 200 (:status (http/get (str app-url "/healthz") {:throw false}))))
(check "初期表示は未保存" (str/includes? (:body (get-page)) "未保存"))
;; 2-8
(check "2-8 csrf 不一致は 403" (= 403 (:status (post "/consent/start" {"csrf" "bad"}))))

;; 2-2 / 2-3 / 2-6 正常
(let [{:keys [resp q]} (start!)]
  (check "2-2 開始は 303 で Google 同意画面へ" (and (= 303 (:status resp)) (str/starts-with? (get-in resp [:headers "location"]) "https://accounts.example/auth?")))
  (check "2-2 scope は drive.file だけ・rclone client・戻り先 127.0.0.1:53682・PKCE S256・offline"
         (and (= "https://www.googleapis.com/auth/drive.file" (get q "scope"))
              (= "202264815644.apps.googleusercontent.com" (get q "client_id"))
              (= "http://127.0.0.1:53682/" (get q "redirect_uri"))
              (= "S256" (get q "code_challenge_method")) (seq (get q "code_challenge"))
              (= "offline" (get q "access_type")) (seq (get q "state"))) q)
  ;; 2-4: 読めない URL は待ちを残す
  (let [r (finish! "not a url")]
    (check "2-4 読めない URL は 400 invalid_redirect_url" (and (= 400 (:status r)) (str/includes? (:body r) "URL が読めません"))))
  (let [url (redirect-url q "CODE-OK")
        r (finish! url)
        body (:body r)
        stored (some-> @param :value (json/parse-string true))]
    (check "2-6 正しい URL で保存し「保存しました（version 1」" (and (= 200 (:status r)) (str/includes? body "保存しました（version 1")) (:status r))
    (check "2-6 SSM の値は rclone 形式の token JSON"
           (and (= "RT-SECRET-1" (:refresh_token stored)) (= "AT-SECRET-1" (:access_token stored))
                (= "Bearer" (:token_type stored)) (re-find #"^\d{4}-\d\d-\d\dT" (str (:expiry stored)))) stored)
    (check "2-7 画面にトークン・コードを出さない" (not (re-find #"RT-SECRET|AT-SECRET|CODE-OK" body)))
    (check "2-7 画面にアカウントと保存状態を出す" (and (str/includes? body "owner@example.com") (str/includes? (:body (get-page)) "保存済み（version 1")))
    (check "SSM 呼び出しは SigV4 で署名されている"
           (every? #(and (str/starts-with? (str %) "AWS4-HMAC-SHA256 Credential=AKIATESTWRITER/") (str/includes? % "/ap-northeast-1/ssm/aws4_request")) @ssm-auth))
    ;; 例: 同じ URL をもう一度
    (let [before @puts r2 (finish! url)]
      (check "例: 同じ URL の二度目は 400 no_pending_consent、SSM 変わらず"
             (and (= 400 (:status r2)) (str/includes? (:body r2) "すでに使われた URL") (= before @puts))))))

;; 2-5 scope 違い
(reset! token-scope "https://www.googleapis.com/auth/drive.file https://www.googleapis.com/auth/drive")
(let [{:keys [q]} (start!) before @puts r (finish! (redirect-url q "CODE-WIDE"))]
  (check "2-5/2-10 drive を含むと 400 scope_not_drive_file・取り消さない・保存なし"
         (and (= 400 (:status r)) (str/includes? (:body r) "drive.file 以外") (= before @puts)
              (empty? @revoked) (not (str/includes? (:body r) "取り消して保存"))) @revoked))
(reset! token-scope "https://www.googleapis.com/auth/drive.file")

;; 2-4 state 違い / 前の待ちを捨てる
(let [{q1 :q} (start!) {q2 :q} (start!) r (finish! (redirect-url q1 "CODE-OLD"))]
  (check "2-4 新しい開始で前の待ちは捨てる（前の state は 400 state_mismatch）"
         (and (= 400 (:status r)) (str/includes? (:body r) "今の同意のものではありません")))
  (let [r2 (finish! (redirect-url q2 "CODE-AFTER"))]
    (check "2-4 どの結果でも待ちは消える（state 違いの後は no_pending_consent）" (str/includes? (:body r2) "すでに使われた URL"))))

;; 例: access_denied
(let [{:keys [q]} (start!) r (finish! (str "http://127.0.0.1:53682/?state=" (get q "state") "&error=access_denied"))]
  (check "例: error=access_denied は 400 consent_denied" (and (= 400 (:status r)) (str/includes? (:body r) "同意が拒否されました"))))

;; 例: 期限切れ（テストでは TTL 2 秒）
(let [{:keys [q]} (start!)] (Thread/sleep 2300)
  (let [r (finish! (redirect-url q "CODE-LATE"))]
    (check "例: 期限後は 400 state_expired" (and (= 400 (:status r)) (str/includes? (:body r) "期限")))))


;; 2-9 既存ファイルが見える許可は保存しない（共有 rclone client 対策）。期待値は spec §2-9 の規則と例の表から。
(defn try-consent [code]
  (let [{:keys [q]} (start!) before @puts rv (count @revoked) n0 (count @files-queries)
        r (finish! (redirect-url q code))]
    {:r r :saved? (> @puts before) :revoked? (> (count @revoked) rv)
     :queries (drop n0 @files-queries)}))
(defn failed-check? [{:keys [r saved? revoked?]} reason]
  (and (= 400 (:status r)) (str/includes? (:body r) "確認できなかった") (not saved?) (not revoked?)
       (str/includes? (:body r) reason)))

(set-corpus! "user" {:files [{:id "old-rclone-file"}]})
(let [{:keys [r saved? revoked? queries]} (try-consent "CODE-SEES-OLD")]
  (check "2-9 user で既存ファイルが 1 件でも見えれば 400 existing_files_visible・保存なし・取り消さない"
         (and (= 400 (:status r)) (str/includes? (:body r) "既存の Drive ファイル") (not saved?) (not revoked?)) (:status r))
  (check "2-9 ファイル ID を画面に出さない" (not (str/includes? (:body r) "old-rclone-file")))
  (let [[auth qs] (first queries)]
    (check "2-9 主判定はそのトークンで corpora=user・共有ドライブ込み・ゴミ箱込み"
           (and (= (str "Bearer " (:access (last @issued))) auth) (= "user" (get qs "corpora"))
                (= "true" (get qs "includeItemsFromAllDrives")) (= "true" (get qs "supportsAllDrives"))
                (not (str/includes? (str (get qs "q")) "trashed"))) qs)))
(reset-corpus!)
(set-corpus! "allDrives" {:files [{:id "shared-drive-file"}]})
(let [{:keys [r saved? queries]} (try-consent "CODE-SEES-ALLDRIVES")]
  (check "2-9 user は完全な 0 件でも allDrives で 1 件見えれば 400 existing_files_visible・保存なし"
         (and (= 400 (:status r)) (str/includes? (:body r) "既存の Drive ファイル") (not saved?)) (:status r))
  (check "2-9 追加確認は corpora=allDrives・共有ドライブ込み"
         (some (fn [[_ qs]] (and (= "allDrives" (get qs "corpora")) (= "true" (get qs "includeItemsFromAllDrives")))) queries) queries))
(reset-corpus!)
(set-corpus! "user" {:fail true})
(let [res (try-consent "CODE-CHECKFAIL")]
  (check "2-9 user の確認が 500 なら 400 visibility_check_failed（理由 user:http_500）・保存なし・取り消さない"
         (failed-check? res "user:http_500") (:status (:r res))))
(reset-corpus!)
(set-corpus! "user" {:incomplete true})
(let [res (try-consent "CODE-INCOMPLETE")]
  (check "2-9 user で files=[] でも incompleteSearch=true なら 400 visibility_check_failed（理由 user:incomplete）"
         (failed-check? res "user:incomplete") (:status (:r res))))
(reset-corpus!)
(set-corpus! "user" {:next "NEXT"})
(let [res (try-consent "CODE-NEXTPAGE")]
  (check "2-9 user で files=[] でも nextPageToken があれば 400 visibility_check_failed（理由 user:next_page）"
         (failed-check? res "user:next_page") (:status (:r res))))
(reset-corpus!)
(set-corpus! "user" {:incomplete nil})
(let [res (try-consent "CODE-NOFLAG")]
  (check "2-9 user で incompleteSearch が明示的な false でなければ 400 visibility_check_failed"
         (failed-check? res "user:incomplete") (:status (:r res))))
(reset-corpus!)
(set-corpus! "allDrives" {:incomplete true})
(let [res (try-consent "CODE-ALLDRIVES-INCOMPLETE")]
  (check "2-9 user が完全な 0 件でも、allDrives が 4 回とも incompleteSearch=true の空なら保存しない（理由 allDrives:incomplete）"
         (failed-check? res "allDrives:incomplete") (:status (:r res)))
  (check "2-9 allDrives は最大 4 回まで呼び直す（TD-03 で 3→4）"
         (= 4 (count (filter (fn [[_ qs]] (= "allDrives" (get qs "corpora"))) (:queries res)))) (:queries res)))
(reset-corpus!)
(set-corpus! "allDrives" {:fail true})
(let [res (try-consent "CODE-ALLDRIVES-FAIL")]
  (check "2-9 user が完全な 0 件でも、allDrives の呼び出しが 4 回とも 500 なら保存しない（理由 allDrives:http_500）"
         (failed-check? res "allDrives:http_500") (:status (:r res))))
(reset-corpus!)
(set-corpus! "allDrives" {:next "NEXT"})
(let [res (try-consent "CODE-ALLDRIVES-NEXT")]
  (check "2-9 allDrives が空なのに nextPageToken ありなら保存しない（理由 allDrives:next_page）"
         (failed-check? res "allDrives:next_page") (:status (:r res))))
(reset-corpus!)
(set-corpus! "allDrives" {:incomplete-times 1})
(let [{:keys [r saved? revoked?]} (try-consent "CODE-ALLDRIVES-RETRY")]
  (check "2-9 allDrives が 1 回目だけ不完全で 2 回目に完全な 0 件なら保存する"
         (and (= 200 (:status r)) (str/includes? (:body r) "保存しました") saved? (not revoked?)) (:status r)))
(reset-corpus!)
(defn gerr [st reason] [st {:error {:code st :message "Quota exceeded for quota metric of service drive.googleapis.com for consumer project_number:123456" :errors [{:reason reason :domain "usageLimits"}]}}])
(defn user-calls [qs] (count (filter (fn [[_ q]] (= "user" (get q "corpora"))) qs)))
(set-corpus! "user" {:script [(gerr 403 "rateLimitExceeded")]})
(let [{:keys [r saved? queries]} (try-consent "CODE-USER-RATELIMIT-ONCE")]
  (check "TD-03 user が 1 回目 403 rateLimitExceeded・2 回目で完全な 0 件なら呼び直して保存する"
         (and (= 200 (:status r)) saved? (= 2 (user-calls queries))) [(:status r) (user-calls queries)]))
(reset-corpus!)
(set-corpus! "user" {:script (vec (repeat 4 (gerr 403 "userRateLimitExceeded")))})
(let [res (try-consent "CODE-USER-RATELIMIT-ALL")]
  (check "TD-03 user が 4 回とも 403 userRateLimitExceeded なら保存せず理由 user:http_403:userRateLimitExceeded"
         (failed-check? res "user:http_403:userRateLimitExceeded") (:status (:r res)))
  (check "TD-03 user の利用枠超過は最大 4 回まで呼ぶ" (= 4 (user-calls (:queries res))) (user-calls (:queries res)))
  (check "TD-03 Google のメッセージ本文（プロジェクト番号など）は画面に出さない"
         (not (re-find #"Quota exceeded|123456|usageLimits" (:body (:r res))))))
(reset-corpus!)
(set-corpus! "user" {:script [(gerr 403 "insufficientPermissions") (gerr 403 "insufficientPermissions")]})
(let [res (try-consent "CODE-USER-403-PERM")]
  (check "TD-03 利用枠以外の 403 は呼び直さず 1 回で保存しない（理由 user:http_403:insufficientPermissions）"
         (and (failed-check? res "user:http_403:insufficientPermissions") (= 1 (user-calls (:queries res))))
         [(:status (:r res)) (user-calls (:queries res))]))
(reset-corpus!)
(set-corpus! "user" {:script [(gerr 403 "<script>x</script> very long reason text here")]})
(let [res (try-consent "CODE-USER-403-ODD")]
  (check "TD-03 理由名が英字と _ の 40 文字以内でなければ理由コードは user:http_403 だけ"
         (and (failed-check? res "user:http_403") (not (str/includes? (:body (:r res)) "user:http_403:"))
              (not (str/includes? (:body (:r res)) "very long"))) (:status (:r res))))
(reset-corpus!)
(set-corpus! "user" {:script [[429 {:error {:code 429}}]]})
(let [{:keys [r saved? queries]} (try-consent "CODE-USER-429")]
  (check "TD-03 user が 429 を 1 回返したあと完全な 0 件なら呼び直して保存する"
         (and (= 200 (:status r)) saved? (= 2 (user-calls queries))) [(:status r) (user-calls queries)]))
(reset-corpus!)
(set-corpus! "user" {:incomplete true})
(let [res (try-consent "CODE-USER-INCOMPLETE-NORETRY")]
  (check "TD-03 user の不完全検索は呼び直さない（1 回）" (= 1 (user-calls (:queries res))) (user-calls (:queries res))))
(reset-corpus!)
(set-corpus! "user" {:omit-files true})
(let [{:keys [r saved?]} (try-consent "CODE-OMITFILES")]
  (check "2-9 user で files キーが無く incompleteSearch=false なら 0 件として保存する"
         (and (= 200 (:status r)) saved?) (:status r)))
(reset-corpus!)

;; 2-1 /healthz は保存処理用のロックの外（保存処理が長引いても liveness が即応答する）
(reset! files-delay-ms 3000)
(let [{:keys [q]} (start!)
      fut (future (finish! (redirect-url q "CODE-SLOW-HEALTHZ")))
      _ (Thread/sleep 500)
      t0 (System/currentTimeMillis)
      hz (try (http/get (str app-url "/healthz") {:throw false :timeout 1000}) (catch Exception e {:status (str "exception " (.getSimpleName (class e)))}))
      dt (- (System/currentTimeMillis) t0)
      r @fut]
  (check "2-1 保存処理が Drive の確認で長引いている間も /healthz は 1 秒以内に 200" (and (= 200 (:status hz)) (< dt 1000)) [(:status hz) dt])
  (check "2-1 遅い保存処理そのものは最後まで終わって保存する" (and (= 200 (:status r)) (str/includes? (:body r) "保存しました")) (:status r)))
(reset! files-delay-ms 0)
(reset-corpus!)

;; 2-6 SSM 失敗
(def version-before-ssm-fail (:version @param))
(reset! ssm-fail true)
(let [{:keys [q]} (start!) r (finish! (redirect-url q "CODE-SSMFAIL"))]
  (check "2-6/2-10 SSM 失敗は 400 ssm_failed・取り消さない"
         (and (= 400 (:status r)) (str/includes? (:body r) "SSM への保存に失敗") (empty? @revoked)
              (not (str/includes? (:body r) "取り消しました"))) @revoked))
(reset! ssm-fail false)
(check "SSM の version は失敗前のまま（失敗した保存は残らない）" (= version-before-ssm-fail (:version @param)))

(p/destroy proc)
(let [{:keys [out err]} @proc logs (str out err)]
  (check "2-7 ログにトークン・コード・AWS 鍵を出さない" (not (re-find #"RT-SECRET|AT-SECRET|CODE-|aws-secret-xyz|state=" logs)) logs))

;; cleanup
(let [c @(p/process ["bb" script] {:extra-env (assoc env "MODE" "cleanup") :out :string :err :string})]
  (check "cleanup/2-10: Google の取り消しは呼ばず、パラメータだけ消す（exit 0）"
         (and (zero? (:exit c)) (empty? @revoked) (nil? @param)) (str (:exit c) (:out c) (:err c) @revoked))
  (check "cleanup: ログにトークンを出さない" (not (re-find #"RT-SECRET|AT-SECRET" (str (:out c) (:err c))))))
(let [c @(p/process ["bb" script] {:extra-env (assoc env "MODE" "cleanup") :out :string :err :string})]
  (check "cleanup: パラメータが無ければ何もせず exit 0" (zero? (:exit c))))

(check "2-10 どの経路でも Google の revoke を一度も呼ばない" (empty? @revoked) @revoked)
(srv/server-stop! mock)
(println (if (zero? @failures) "ALL OK" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
