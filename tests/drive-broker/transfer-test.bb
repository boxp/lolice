#!/usr/bin/env bb
;; BOXP-886: drive-broker の大容量転送（再開可能アップロード・区間ダウンロード）と drive.sh upload/download のテスト。
;; 期待値は Obsidian Projects/google-drive-broker/spec.md §2-18〜2-22・§3・§4.1 から書いている。
;; 相手は模擬 TokenReview・模擬 Secret・模擬 Google（resumable upload の受け口と Range 付きの alt=media）で、
;; 実 Google の挙動ではない。区間の大きさは試験用に 512 KiB（256 KiB の 2 倍）にしている。
(require '[clojure.string :as str] '[clojure.java.io :as io] '[cheshire.core :as json]
         '[babashka.process :as p] '[babashka.http-client :as http] '[org.httpkit.server :as srv])
(load-file (str (babashka.fs/normalize (babashka.fs/path *file* "../../lib/temp.bb"))))
(import '(java.security MessageDigest) '(java.util Base64 Arrays))

(def script "argoproj/drive-broker/scripts/broker.clj")
(def cli "argoproj/drive-broker/client/drive.sh")
(def tmp (.toFile (test-temp/dir {:prefix "drive-broker-transfer"})))
(def sa-token-file (doto (io/file tmp "sa-token") (spit "broker-sa-token")))

(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok?
    (println "ok  " label)
    (do (swap! failures inc) (println "FAIL" label (or detail "")))))

(def KiB 1024)
(def chunk (* 512 KiB))
(defn hex [^bytes bs] (apply str (map #(format "%02x" (bit-and % 0xff)) bs)))
(defn digest [alg ^bytes bs] (hex (.digest (MessageDigest/getInstance alg) bs)))
(defn rand-bytes [n seed] (let [bs (byte-array n)] (.nextBytes (java.util.Random. seed) bs) bs))

;; ---------------------------------------------------------------- mock Google / k8s
;; B2: Range を無視して 200 で大きな全体を少しずつ流す（64 KiB ずつ 10 ms おき、合計 24 MiB）。
;; broker が読むのをやめて接続を閉じると送信が止まるので、送れた量で broker が読んだ量の上限を見る。
(def b2-sent (atom 0))
(def b2-total (* 24 1024 1024))
(defn b2-media [req]
  (srv/as-channel req
    {:on-open (fn [ch]
                (future
                  (let [piece (byte-array (* 64 1024))]
                    (srv/send! ch {:status 200 :headers {"Content-Type" "application/octet-stream"}} false)
                    (loop []
                      (when (and (< @b2-sent b2-total) (srv/send! ch piece false))
                        (swap! b2-sent + (alength piece)) (Thread/sleep 10) (recur)))
                    (srv/close ch))))}))
(def reqs (atom []))
(def quota (atom {"limit" (str (* 100 1024 1024 1024)) "usage" (str (* 10 1024 1024 1024))}))
(def sessions (atom {}))      ;; sid -> {:size n :data ByteArrayOutputStream :meta m :done file :mime s}
(def next-sid (atom 0))
(def chunk-mode (atom nil))   ;; nil | :partial（区間の先頭 256 KiB だけ受け取る）| :hang（受け取ってから応答を遅らせる）| :fail（500）| :slow
(def expired (atom #{}))
(def bad-sha (atom false))
(def blob (rand-bytes (+ (* 3 chunk) 12345) 7))   ;; B1: 1.5 MiB + 12345 bytes
(def blob-modified (atom "2026-12-01T00:00:00.000Z"))
(def media-fail-after (atom nil)) ;; 区間取得を N 回成功した後は 500
(def media-count (atom 0))

(def state-json (json/generate-string {"client" {"client_id" "cid" "client_secret" "CLIENT-SECRET-xyz"}
                                       "refresh-token" "refresh-r1" "account" "owner@example.com"
                                       "scopes" ["https://www.googleapis.com/auth/drive"] "bound-at" "2026-12-01T00:00:00Z"}))
(def secret (atom {"data" {"state" (.encodeToString (Base64/getEncoder) (.getBytes ^String state-json "UTF-8"))}}))
(def tokens {"tok-hermes" "system:serviceaccount:hermes-agent:default"
             "tok-runner" "system:serviceaccount:codex-workspace:codex-workspace"})

(defn jresp [status body & [headers]] {:status status :headers (merge {"Content-Type" "application/json"} headers) :body (json/generate-string body)})
(defn parse-q [s] (into {} (for [kv (str/split (or s "") #"&") :when (seq kv) :let [[k v] (str/split kv #"=" 2)]]
                             [(java.net.URLDecoder/decode k "UTF-8") (java.net.URLDecoder/decode (or v "") "UTF-8")])))

(defn session-file [sid]
  (let [{:keys [^java.io.ByteArrayOutputStream data meta mime]} (get @sessions sid)
        bs (.toByteArray data)]
    {"id" (str "UP" sid) "name" (get meta "name") "mimeType" (or mime "application/octet-stream")
     "size" (str (alength bs)) "parents" (get meta "parents") "modifiedTime" "2026-12-01T01:00:00.000Z"
     "md5Checksum" (digest "MD5" bs) "sha256Checksum" (if @bad-sha (apply str (repeat 64 "0")) (digest "SHA-256" bs))}))

(defn range-hdr [n] (when (pos? n) {"Range" (str "bytes=0-" (dec n))}))

(defn session-put [req sid]
  (let [s (get @sessions sid)
        ^java.io.ByteArrayOutputStream data (:data s)
        cr (get-in req [:headers "content-range"])
        body (if-let [b (:body req)] (.readAllBytes ^java.io.InputStream b) (byte-array 0))
        have (.size data)]
    (cond
      (or (nil? s) (@expired sid)) (jresp 404 {"error" {"errors" [{"reason" "notFound"}]}})
      (:done s) (jresp 200 (:done s))
      (re-matches #"bytes \*/(\d+)" (str cr)) {:status 308 :headers (range-hdr have) :body ""}
      :else
      (let [[_ a b t] (re-matches #"bytes (\d+)-(\d+)/(\d+)" (str cr))
            a (parse-long a) t (parse-long t)]
        (cond
          (not= t (:size s)) (jresp 400 {"error" "size"})
          (not= a have) (jresp 400 {"error" "mock: wrong start"})
          (= :fail @chunk-mode) (jresp 500 {"error" {"errors" [{"reason" "backendError"}]}})
          :else
          (let [take-n (if (= :partial @chunk-mode) (min (alength body) (* 256 KiB)) (alength body))]
            (.write data body 0 take-n)
            (when (= :hang @chunk-mode) (Thread/sleep 3000))
            (when (= :slow @chunk-mode) (Thread/sleep 1500))
            (if (= (.size data) (:size s))
              (let [f (session-file sid)] (swap! sessions assoc-in [sid :done] f) (jresp 200 f))
              {:status 308 :headers (range-hdr (.size data)) :body ""})))))))

(defn media [req]
  (let [rg (get-in req [:headers "range"])
        [_ a b] (re-matches #"bytes=(\d+)-(\d+)" (str rg))
        n (alength ^bytes blob)]
    (swap! media-count inc)
    (cond
      (and @media-fail-after (> @media-count @media-fail-after)) (jresp 500 {"error" {"errors" [{"reason" "backendError"}]}})
      (nil? a) {:status 200 :body blob}
      (>= (parse-long a) n) (jresp 416 {"error" {"errors" [{"reason" "requestedRangeNotSatisfiable"}]}})
      :else (let [a (parse-long a) b (min (dec n) (parse-long b))]
              {:status 206 :headers {"Content-Range" (str "bytes " a "-" b "/" n) "Content-Type" "application/octet-stream"}
               :body (Arrays/copyOfRange ^bytes blob (int a) (int (inc b)))}))))

(defn handler [req]
  (let [m (:request-method req) uri (:uri req) q (parse-q (:query-string req))]
    (swap! reqs conj {:method m :uri uri :query q :headers (:headers req)})
    (cond
      (and (= m :post) (= uri "/apis/authentication.k8s.io/v1/tokenreviews"))
      (let [spec (get (json/parse-string (slurp (:body req))) "spec") user (get tokens (get spec "token"))]
        (jresp 201 {"status" (if user {"authenticated" true "user" {"username" user} "audiences" ["drive-broker"]} {"authenticated" false})}))
      (= uri "/api/v1/namespaces/drive-broker/secrets/drive-broker-state") (jresp 200 @secret)
      (= uri "/token") (jresp 200 {"access_token" "access-refreshed" "expires_in" 3600})
      (= uri "/drive/v3/about") (jresp 200 {"storageQuota" @quota})
      (and (= m :post) (= uri "/upload/drive/v3/files") (= "resumable" (get q "uploadType")))
      (let [sid (str (swap! next-sid inc))
            meta (json/parse-string (slurp (:body req)))]
        (swap! sessions assoc sid {:size (parse-long (get-in req [:headers "x-upload-content-length"]))
                                   :data (java.io.ByteArrayOutputStream.) :meta meta
                                   :mime (get-in req [:headers "x-upload-content-type"])})
        {:status 200 :headers {"Location" (str "http://127.0.0.1:" (:server-port req) "/upload/drive/v3/files?uploadType=resumable&upload_id=SESSION-SECRET-" sid)} :body ""})
      (and (= m :put) (= uri "/upload/drive/v3/files") (str/starts-with? (str (get q "upload_id")) "SESSION-SECRET-"))
      (session-put req (subs (get q "upload_id") 15))
      (and (= m :get) (= uri "/drive/v3/files"))
      (let [k (second (re-find #"appProperties has \{ key='driveBrokerUpload' and value='([0-9a-f]+)' \}" (str (get q "q"))))]
        (jresp 200 {"files" (vec (for [[sid sv] @sessions :when (and k (:done sv) (= k (get-in sv [:meta "appProperties" "driveBrokerUpload"])))]
                                    (session-file sid)))}))
      (and (= m :get) (re-matches #"/drive/v3/files/UP\d+" uri) (contains? @sessions (subs uri 18)))
      (jresp 200 (session-file (subs uri 18)))
      (and (= m :get) (= uri "/drive/v3/files/B1") (= "media" (get q "alt"))) (media req)
      (and (= m :get) (= uri "/drive/v3/files/B2") (= "media" (get q "alt"))) (b2-media req)
      (and (= m :get) (= uri "/drive/v3/files/B3") (= "media" (get q "alt")))
      {:status 206 :headers {"Content-Range" (str "bytes 0-" (dec (* 2 chunk)) "/" (* 4 chunk))} :body (byte-array (* 2 chunk))}
      (and (= m :get) (= uri "/drive/v3/files/B1"))
      (jresp 200 {"id" "B1" "name" "動画.mp4" "mimeType" "video/mp4" "size" (str (alength ^bytes blob))
                  "modifiedTime" @blob-modified "md5Checksum" (digest "MD5" blob)
                  "sha256Checksum" (if @bad-sha (apply str (repeat 64 "0")) (digest "SHA-256" blob))})
      (and (= m :get) (= uri "/drive/v3/files/D1") (= "media" (get q "alt")))
      (jresp 403 {"error" {"errors" [{"reason" "fileNotDownloadable"}]}})
      :else (jresp 599 {"unexpected" uri}))))

(def mock (srv/run-server handler {:port 0 :legacy-return-value? false :max-body (* 64 1024 1024)}))
(def mbase (str "http://127.0.0.1:" (srv/server-port mock)))

;; ServerSocket 0 は OS が自動で配る番号なので、2 回引くと同じ番号が返ったり、broker が開く前に別の socket へ配られたりして、
;; broker が Address already in use で起動できないことがある。自動で配られない範囲から、API と管理で重ならないように選ぶ。
(defn free-port [base]
  (let [port (+ base (rand-int 5000))]
    (if (try (with-open [_ (java.net.ServerSocket. port)] true) (catch java.net.BindException _ false)) port (recur base))))
(def api-port (free-port 20000))
(def log-file (io/file tmp "broker.log"))
(defn start-broker []
  (let [pr (p/process {:out (str log-file) :err (str log-file)
                       :extra-env {"PORT" (str api-port) "ADMIN_PORT" (str (free-port 25000))
                                   "GOOGLE_API_BASE" mbase "GOOGLE_TOKEN_URL" (str mbase "/token")
                                   "GOOGLE_REVOKE_URL" (str mbase "/revoke") "K8S_API" mbase
                                   "K8S_TOKEN_FILE" (str sa-token-file) "POD_NAMESPACE" "drive-broker"
                                   "TRANSFER_CHUNK_BYTES" (str chunk) "TRANSFER_SLOTS" "1" "TRANSFER_QUEUE" "1" "TRANSFER_WAIT_SECONDS" "1"
                                   "TRANSFER_TIMEOUT_SECONDS" "2" "MAX_UPLOAD_BYTES" (str (* 100 1024 1024))
                                   "QUOTA_RESERVE_BYTES" (str (* 2 1024 1024 1024))}}
                      "bb" script)]
    (loop [i 0]
      (when (> i 150) (println (slurp log-file)) (throw (ex-info "broker did not start" {})))
      (when-not (try (= 200 (:status (http/get (str "http://127.0.0.1:" api-port "/healthz") {:throw false}))) (catch Exception _ false))
        (Thread/sleep 100) (recur (inc i))))
    pr))
(def proc (atom (start-broker)))

(defn api [method path & [{:keys [token json body headers as]}]]
  (let [r (http/request {:method method :uri (str "http://127.0.0.1:" api-port path) :throw false
                         :as (or as :string)
                         :headers (cond-> (merge {} headers)
                                    json (assoc "Content-Type" "application/json")
                                    token (assoc "Authorization" (str "Bearer " token)))
                         :body (cond json (json/generate-string json) :else body)})]
    (assoc r :json (when (string? (:body r)) (try (json/parse-string (:body r)) (catch Exception _ nil))))))

(defn start-upload [tok m] (api :post "/v1/uploads" {:token tok :json m}))
(defn put-chunk [tok uid ^bytes all a b]
  (api :put (str "/v1/uploads/" uid) {:token tok :headers {"Content-Range" (str "bytes " a "-" b "/" (alength all))}
                                      :body (Arrays/copyOfRange all (int a) (int (inc b)))}))
(defn google-session-puts [] (filter #(and (= :put (:method %)) (= "/upload/drive/v3/files" (:uri %))) @reqs))
(defn google-starts [] (filter #(and (= :post (:method %)) (= "/upload/drive/v3/files" (:uri %))) @reqs))

;; ---------------------------------------------------------------- §2-19 開始
(reset! reqs [])
(let [r (start-upload "tok-runner" {"name" "x" "size" 10 "parents" ["P"]})]
  (check "開始: 未知の項目（parents）は 400 forbidden_field" (and (= 400 (:status r)) (= "forbidden_field" (get-in r [:json "error"]))) (:body r)))
(let [r (start-upload "tok-runner" {"name" "x" "size" 10 "mimeType" "application/vnd.google-apps.document"})]
  (check "開始: Google 形式の mimeType は 400 unsupported_mime" (and (= 400 (:status r)) (= "unsupported_mime" (get-in r [:json "error"]))) (:body r)))
(doseq [sz [0 -1 "10" 1.5 nil]]
  (let [r (start-upload "tok-runner" (cond-> {"name" "x"} (some? sz) (assoc "size" sz)))]
    (check (str "開始: size " (pr-str sz) " は 400 invalid_size") (and (= 400 (:status r)) (= "invalid_size" (get-in r [:json "error"]))) (:body r))))
(let [r (start-upload "tok-runner" {"size" 10})]
  (check "開始: name が無ければ 400 name_required" (and (= 400 (:status r)) (= "name_required" (get-in r [:json "error"]))) (:body r)))
(let [r (start-upload "tok-runner" {"name" "x" "size" (inc (* 100 1024 1024))})]
  (check "開始: MAX_UPLOAD_BYTES を超えれば 413 too_large" (and (= 413 (:status r)) (= "too_large" (get-in r [:json "error"]))) (:body r)))
(check "開始: 拒否した要求では Google のアップロードを始めない" (empty? (google-starts)))
(reset! quota {"limit" (str (* 15 1024 1024 1024)) "usage" (str (* 11 1024 1024 1024))})
(let [r (start-upload "tok-runner" {"name" "x" "size" (* 50 1024 1024)})]
  ;; 空き 4 GiB − 50 MiB は 2 GiB を下回らないので通る
  (check "開始: 空きから大きさを引いても 2 GiB 残れば通る" (= 200 (:status r)) (:body r)))
(reset! quota {"limit" (str (* 15 1024 1024 1024)) "usage" (str (- (* 13 1024 1024 1024) (* 10 1024 1024)))})
(reset! reqs [])
(let [r (start-upload "tok-runner" {"name" "x" "size" (* 50 1024 1024)})]
  (check "開始: 空き − 大きさ < 2 GiB なら 507 insufficient_storage（freeBytes つき）"
         (and (= 507 (:status r)) (= "insufficient_storage" (get-in r [:json "error"])) (number? (get-in r [:json "freeBytes"]))) (:body r))
  (check "開始: 容量不足では Google のアップロードを始めない" (empty? (google-starts))))
(reset! quota {"usage" (str (* 10 1024 1024 1024))})   ;; limit なし = 無制限
(def all1 (rand-bytes (+ (* 2 chunk) 1000) 1))   ;; 3 区間（最後は 1000 bytes）
(reset! reqs [])
(def r1 (start-upload "tok-runner" {"name" "大きな動画.mp4" "parentId" "P1" "mimeType" "video/mp4" "size" (alength ^bytes all1)}))
(def u1 (get-in r1 [:json "uploadId"]))
(check "開始: 200 で uploadId・offset 0・chunkBytes を返す"
       (and (= 200 (:status r1)) (string? u1) (= 0 (get-in r1 [:json "offset"])) (= chunk (get-in r1 [:json "chunkBytes"]))
            (= (alength ^bytes all1) (get-in r1 [:json "size"]))) (:body r1))
(check "開始: 応答に Google の送り先 URL を出さない" (not (str/includes? (str (:body r1)) "SESSION-SECRET")) (:body r1))
(let [g (first (google-starts))]
  (check "開始: Google へは resumable で大きさ・MIME・名前・親を送る"
         (and g (= "resumable" (get-in g [:query "uploadType"])) (= (str (alength ^bytes all1)) (get-in g [:headers "x-upload-content-length"]))
              (= "video/mp4" (get-in g [:headers "x-upload-content-type"])))
         g))

;; ---------------------------------------------------------------- §2-20 区間
(reset! reqs [])
(let [r (put-chunk "tok-runner" u1 all1 chunk (dec (* 2 chunk)))]
  (check "区間: offset と違う開始位置は 409 offset_mismatch（offset つき）で送らない"
         (and (= 409 (:status r)) (= "offset_mismatch" (get-in r [:json "error"])) (= 0 (get-in r [:json "offset"])) (empty? (google-session-puts))) (:body r)))
(let [r (put-chunk "tok-runner" u1 all1 0 999)]
  (check "区間: 最後でないのに 256 KiB の倍数でなければ 400 invalid_range" (and (= 400 (:status r)) (= "invalid_range" (get-in r [:json "error"]))) (:body r)))
(let [r (api :put (str "/v1/uploads/" u1) {:token "tok-runner" :headers {"Content-Range" (str "bytes 0-" (dec chunk) "/" (alength ^bytes all1))}
                                           :body (byte-array 10)})]
  (check "区間: 本文の長さが範囲と違えば 400 invalid_range" (and (= 400 (:status r)) (= "invalid_range" (get-in r [:json "error"]))) (:body r)))
(let [r (api :put (str "/v1/uploads/" u1) {:token "tok-runner" :headers {"Content-Range" (str "bytes 0-" (dec chunk) "/999")}
                                           :body (Arrays/copyOfRange ^bytes all1 0 (int chunk))})]
  (check "区間: 全体の大きさが開始時と違えば 400 invalid_range" (and (= 400 (:status r)) (= "invalid_range" (get-in r [:json "error"]))) (:body r)))
(let [r (put-chunk "tok-runner" u1 all1 0 (dec (* 2 chunk)))]
  (check "区間: chunkBytes を超える区間は 400 invalid_range" (and (= 400 (:status r)) (= "invalid_range" (get-in r [:json "error"]))) (:body r)))
(let [r (api :put (str "/v1/uploads/" u1) {:token "tok-runner" :body (byte-array 10)})]
  (check "区間: Content-Range が無ければ 400 invalid_range" (= 400 (:status r)) (:body r)))
(check "区間: 形の違う区間は Google へ送らない" (empty? (google-session-puts)))
(let [r (put-chunk "tok-hermes" u1 all1 0 (dec chunk))]
  (check "区間: 別の呼び名（hermes）からは 404 no_such_upload" (and (= 404 (:status r)) (= "no_such_upload" (get-in r [:json "error"]))) (:body r)))
(let [r (api :get (str "/v1/uploads/" u1) {:token "tok-hermes"})]
  (check "状態確認: 別の呼び名からは 404 no_such_upload" (= 404 (:status r)) (:body r)))
(let [r (put-chunk "tok-runner" u1 all1 0 (dec chunk))]
  (check "区間: 一致する区間は Google の 308 の Range で offset が進む"
         (and (= 200 (:status r)) (= chunk (get-in r [:json "offset"])) (false? (get-in r [:json "complete"]))) (:body r)))
(reset! reqs [])
(let [r (put-chunk "tok-runner" u1 all1 0 (dec chunk))]
  (check "区間: 同じ区間の再送は 409 offset_mismatch で Google へ送らない"
         (and (= 409 (:status r)) (= chunk (get-in r [:json "offset"])) (empty? (google-session-puts))) (:body r)))
;; Google が一部だけ受け取る
(reset! chunk-mode :partial)
(let [r (put-chunk "tok-runner" u1 all1 chunk (dec (* 2 chunk)))]
  (check "区間: Google が一部（256 KiB）だけ受け取れば offset はその分だけ進む"
         (and (= 200 (:status r)) (= (+ chunk (* 256 KiB)) (get-in r [:json "offset"]))) (:body r)))
(reset! chunk-mode nil)
;; 通信失敗（Google は受け取ったが応答が時間切れ）→ 502、次の状態確認で Google に聞いて offset を確定
(reset! chunk-mode :hang)
(let [r (put-chunk "tok-runner" u1 all1 (+ chunk (* 256 KiB)) (dec (* 2 chunk)))]
  (check "区間: Google の応答が時間切れなら 502 upstream_failed" (and (= 502 (:status r)) (= "upstream_failed" (get-in r [:json "error"]))) (:body r)))
(reset! chunk-mode nil)
(Thread/sleep 1500)
(reset! reqs [])
(let [r (api :get (str "/v1/uploads/" u1) {:token "tok-runner"})
      probe (first (google-session-puts))]
  (check "状態確認: 位置不明なら Google に問い合わせて offset を確定する（受け取り済みの 2 区間分）"
         (and (= 200 (:status r)) (= (* 2 chunk) (get-in r [:json "offset"])) (false? (get-in r [:json "complete"]))) (:body r))
  (check "状態確認: 問い合わせは Content-Range bytes */T" (= (str "bytes */" (alength ^bytes all1)) (get-in probe [:headers "content-range"])) probe))
;; 同じアップロードへ同じ区間を同時に 2 つ → 片方だけ
(reset! reqs [])
(let [fs (doall (for [_ (range 2)] (future (put-chunk "tok-runner" u1 all1 (* 2 chunk) (dec (alength ^bytes all1))))))
      rs (mapv deref fs)
      done (filter #(and (= 200 (:status %)) (true? (get-in % [:json "complete"]))) rs)]
  (check "区間: 同じ最後の区間が同時に 2 つ来ても完了は 1 つ、もう片方は 409 offset_mismatch"
         (and (= 1 (count done)) (= 1 (count (filter #(= 409 (:status %)) rs)))) (mapv :status rs))
  (check "区間: 同時の 2 区間で Google へ送るのは 1 回" (= 1 (count (google-session-puts))) (count (google-session-puts)))
  (let [f (get-in (first done) [:json "file"])]
    (check "完了: file に size・sha256Checksum・md5Checksum があり、中身が一致"
           (and (= (str (alength ^bytes all1)) (get f "size")) (= (digest "SHA-256" all1) (get f "sha256Checksum"))
                (= (digest "MD5" all1) (get f "md5Checksum")) (= "大きな動画.mp4" (get f "name"))) f)))
(let [r (api :get (str "/v1/uploads/" u1) {:token "tok-runner"})]
  (check "完了後の状態確認は complete=true と同じ file を返す（最後の応答の取り落とし対策）"
         (and (= 200 (:status r)) (true? (get-in r [:json "complete"])) (= (digest "SHA-256" all1) (get-in r [:json "file" "sha256Checksum"]))) (:body r)))

;; Google 側で失効
(def all2 (rand-bytes (* 2 chunk) 2))
(def u2 (get-in (start-upload "tok-runner" {"name" "y" "size" (alength ^bytes all2)}) [:json "uploadId"]))
(swap! expired conj (str @next-sid))
(let [r (put-chunk "tok-runner" u2 all2 0 (dec chunk))]
  (check "区間: Google が 404 なら 410 upload_expired" (and (= 410 (:status r)) (= "upload_expired" (get-in r [:json "error"]))) (:body r)))
(let [r (api :get (str "/v1/uploads/" u2) {:token "tok-runner"})]
  (check "失効後は記録を消し 404 no_such_upload" (= 404 (:status r)) (:body r)))

;; 未完了は呼び名ごとに 3 件まで（ここまで runner の未完了: 開始だけの 1 件（50 MiB）。完了・失効は数えない）
(let [rs (doall (for [i (range 3)] (start-upload "tok-runner" {"name" (str "z" i) "size" 10})))]
  (check "未完了のアップロードは 3 件まで、4 件目は 429 too_many_uploads"
         (and (every? #(= 200 (:status %)) (take 2 rs)) (= 429 (:status (last rs))) (= "too_many_uploads" (get-in (last rs) [:json "error"])))
         (mapv :status rs)))
(check "未完了の上限は呼び名ごと（hermes は別）" (= 200 (:status (start-upload "tok-hermes" {"name" "h" "size" 10}))))

;; §2-18 同時の区間は TRANSFER_SLOTS（試験では 1）まで。空きを 1 秒待っても無ければ 429 transfer_busy
(def all3 (rand-bytes (* 2 chunk) 3))
(def u3 (get-in (start-upload "tok-hermes" {"name" "s" "size" (alength ^bytes all3)}) [:json "uploadId"]))
(reset! chunk-mode :slow)
(let [f (future (put-chunk "tok-hermes" u3 all3 0 (dec chunk)))
      _ (Thread/sleep 300)
      r2 (api :get "/v1/files/B1/media" {:token "tok-runner" :headers {"Range" "bytes=0-"} :as :bytes})]
  (check "空きが無い区間の要求は 429 transfer_busy" (= 429 (:status r2)) (:status r2))
  (check "先の区間は終わる" (= 200 (:status @f)) (:body @f)))
;; §2-18 メモリの上限（レビュー指摘 3 回目）: 区間送信の処理中＋待ちが TRANSFER_SLOTS + TRANSFER_QUEUE（試験では 1 + 1）を
;; 超えたら、本文を読まず・待たず・認証より前にすぐ 429 transfer_busy
(let [f1 (future (put-chunk "tok-hermes" u3 all3 chunk (dec (* 2 chunk))))
      _ (Thread/sleep 300)
      f2 (future (put-chunk "tok-hermes" u3 all3 chunk (dec (* 2 chunk))))
      _ (Thread/sleep 300)
      t0 (System/currentTimeMillis)
      r3 (put-chunk "tok-hermes" "zzzzzzzzzzzzzzzzzzzzzz" all3 0 (dec chunk))
      dt (- (System/currentTimeMillis) t0)]
  (check "処理中 1・待ち 1 のところへの区間送信は待たずにすぐ 429 transfer_busy"
         (and (= 429 (:status r3)) (= "transfer_busy" (get-in r3 [:json "error"])) (< dt 700)) [(:status r3) (:body r3) dt])
  @f1 @f2)
(let [r (put-chunk "tok-hermes" "zzzzzzzzzzzzzzzzzzzzzz" all3 0 (dec chunk))]
  (check "空いた後の区間送信は受け付けの数え上げが戻っている（404 no_such_upload まで進む）" (= 404 (:status r)) [(:status r) (:body r)]))
(reset! chunk-mode nil)

;; §2-19 clientKey（BOXP-886 レビュー指摘: 完了の記録を失っても同じファイルを 2 つ作らない）
(doseq [k ["ABC" "0123456789abcdef0123456789ABCDEF" 12]]
  (let [r (start-upload "tok-hermes" {"name" "k" "size" 10 "clientKey" k})]
    (check (str "開始: clientKey " (pr-str k) " は 400 invalid_client_key") (and (= 400 (:status r)) (= "invalid_client_key" (get-in r [:json "error"]))) (:body r))))
(def ck "0123456789abcdef0123456789abcdef")
(def all6 (rand-bytes 1000 6))
(reset! reqs [])
(def u6 (get-in (start-upload "tok-hermes" {"name" "k.bin" "size" 1000 "clientKey" ck}) [:json "uploadId"]))
(check "開始: clientKey は作るファイルの appProperties.driveBrokerUpload に入れて Google へ送る"
       (and (= 1 (count (google-starts))) (some #(= ck (get-in (val %) [:meta "appProperties" "driveBrokerUpload"])) @sessions))
       (count (google-starts)))
(let [r (put-chunk "tok-hermes" u6 all6 0 999)
      f6 (get-in r [:json "file"])]
  (check "clientKey つき: 完了する" (= true (get-in r [:json "complete"])) (:body r))
  (reset! reqs [])
  (let [r2 (start-upload "tok-hermes" {"name" "k.bin" "size" 1000 "clientKey" ck})]
    (check "開始: 同じ clientKey・同じ大きさの完了済みファイルがあれば 200 complete=true でそのファイルを返す"
           (and (= 200 (:status r2)) (= true (get-in r2 [:json "complete"])) (= (get f6 "id") (get-in r2 [:json "file" "id"]))
                (= 1000 (get-in r2 [:json "offset"])))
           (:body r2))
    (check "開始: その場合 Google のアップロードを新しく始めない" (empty? (google-starts)) (count (google-starts))))
  (let [r3 (start-upload "tok-hermes" {"name" "k.bin" "size" 999 "clientKey" ck})]
    (check "開始: 同じ clientKey でも大きさが違えば新しく始める" (and (= 200 (:status r3)) (not= true (get-in r3 [:json "complete"]))) (:body r3))))
;; ---------------------------------------------------------------- §2-21 ダウンロード
(let [r (api :get "/v1/files/B1/media" {:token "tok-runner"})]
  (check "ダウンロード: Range が無ければ 400 range_required" (and (= 400 (:status r)) (= "range_required" (get-in r [:json "error"]))) (:body r)))
(let [r (api :get "/v1/files/B1/media" {:token "tok-runner" :headers {"Range" "bytes=10-5"}})]
  (check "ダウンロード: 終わりが始めより前なら 400 invalid_range" (and (= 400 (:status r)) (= "invalid_range" (get-in r [:json "error"]))) (:body r)))
(let [r (api :get "/v1/files/B1/media" {:token "tok-runner" :headers {"Range" "bytes=0-"} :as :bytes})
      n (alength ^bytes blob)]
  (check "ダウンロード: bytes=0- は chunkBytes に切り詰めて 206"
         (and (= 206 (:status r)) (= (str "bytes 0-" (dec chunk) "/" n) (get-in r [:headers "content-range"]))
              (Arrays/equals ^bytes (:body r) (Arrays/copyOfRange ^bytes blob 0 (int chunk))))
         [(:status r) (:headers r)]))
(reset! reqs [])
(let [n (alength ^bytes blob)
      r (api :get "/v1/files/B1/media" {:token "tok-runner" :headers {"Range" (str "bytes=" (* 3 chunk) "-" (* 10 chunk))} :as :bytes})
      g (last (filter #(= "/drive/v3/files/B1" (:uri %)) @reqs))]
  (check "ダウンロード: 最後の区間はファイルの終わりまで（206、Content-Range の終わり = 大きさ − 1）"
         (and (= 206 (:status r)) (= (str "bytes " (* 3 chunk) "-" (dec n) "/" n) (get-in r [:headers "content-range"]))
              (Arrays/equals ^bytes (:body r) (Arrays/copyOfRange ^bytes blob (int (* 3 chunk)) (int n))))
         [(:status r) (:headers r)])
  (check "ダウンロード: Google へは chunkBytes に切り詰めた Range で頼む"
         (= (str "bytes=" (* 3 chunk) "-" (dec (* 4 chunk))) (get-in g [:headers "range"])) (:headers g)))
(let [r (api :get "/v1/files/B1/media" {:token "tok-runner" :headers {"Range" (str "bytes=" (alength ^bytes blob) "-")}})]
  (check "ダウンロード: 始めが大きさ以上なら 416 range_not_satisfiable" (and (= 416 (:status r)) (= "range_not_satisfiable" (get-in r [:json "error"]))) (:body r)))
(reset! b2-sent 0)
(let [t0 (System/currentTimeMillis)
      r (api :get "/v1/files/B2/media" {:token "tok-runner" :headers {"Range" "bytes=0-"}})
      dt (- (System/currentTimeMillis) t0)]
  (Thread/sleep 300)
  (check "ダウンロード: Google が Range を無視して 200 で大きな全体を返したら 502 upstream_failed"
         (and (= 502 (:status r)) (= "upstream_failed" (get-in r [:json "error"]))) [(:status r) (:body r)])
  (check "ダウンロード: その時は chunkBytes を少し超えた所で読むのをやめて接続を閉じる（全体を読まない）"
         (and (< @b2-sent (* 4 chunk)) (< dt 1500)) {:sent @b2-sent :ms dt}))
(let [r (api :get "/v1/files/B3/media" {:token "tok-runner" :headers {"Range" "bytes=0-"}})]
  (check "ダウンロード: Google の 206 の本文が chunkBytes を超えたら 502 upstream_failed"
         (and (= 502 (:status r)) (= "upstream_failed" (get-in r [:json "error"]))) [(:status r) (:body r)]))
(let [r (api :get "/v1/files/D1/media" {:token "tok-runner" :headers {"Range" "bytes=0-"}})]
  (check "ダウンロード: Google 形式は Google の拒否を google_error で返す"
         (and (= 403 (:status r)) (= "google_error" (get-in r [:json "error"])) (= "fileNotDownloadable" (get-in r [:json "reason"]))) (:body r)))
(let [r (api :get "/v1/files/B1" {:token "tok-runner"})]
  (check "get: ファイル情報に sha256Checksum・md5Checksum を含む"
         (and (= (digest "SHA-256" blob) (get-in r [:json "sha256Checksum"])) (= (digest "MD5" blob) (get-in r [:json "md5Checksum"]))) (:body r)))

;; ---------------------------------------------------------------- §2-22 CLI
;; ここまでで runner の未完了が上限（3 件）なので、broker を再起動して空にしてから始める（再起動で消えることは最後に確かめる）。
(p/destroy-tree @proc) (Thread/sleep 300)
(reset! proc (start-broker))
;; §2-19 予約: 未完了のアップロードの大きさは容量の空きから先に引く（空き 2 GiB + 150 MiB、1 件目 100 MiB は通り、2 件目 100 MiB は 507）
(reset! quota {"limit" (str (* 15 1024 1024 1024)) "usage" (str (- (* 13 1024 1024 1024) (* 150 1024 1024)))})
(let [a (start-upload "tok-hermes" {"name" "r1" "size" (* 100 1024 1024)})
      b (start-upload "tok-runner" {"name" "r2" "size" (* 100 1024 1024)})]
  (check "開始: 1 件目は空き − 大きさ ≥ 2 GiB で通る" (= 200 (:status a)) (:body a))
  (check "開始: 2 件目は未完了の 1 件目を予約として引き 507 insufficient_storage（呼び名が違っても）"
         (and (= 507 (:status b)) (= "insufficient_storage" (get-in b [:json "error"]))) (:body b)))
(reset! quota {"usage" (str (* 10 1024 1024 1024))})
;; §2-19 開始の応答が届かず同じ clientKey で再試行（レビュー指摘 2 回目）: 同じ uploadId を返し、未完了を増やさない
(def ck2 "fedcba9876543210fedcba9876543210")
(def all8 (rand-bytes (+ chunk 100) 8))
(reset! reqs [])
(def r8 (start-upload "tok-hermes" {"name" "retry.bin" "size" (alength ^bytes all8) "clientKey" ck2}))
(def u8 (get-in r8 [:json "uploadId"]))
(let [rs (doall (repeatedly 3 #(start-upload "tok-hermes" {"name" "retry.bin" "size" (alength ^bytes all8) "clientKey" ck2})))]
  (check "開始の再試行: 同じ呼び名・clientKey・大きさなら 200 で同じ uploadId と offset 0 を返す"
         (and (= 200 (:status r8)) (every? #(and (= 200 (:status %)) (= u8 (get-in % [:json "uploadId"])) (= 0 (get-in % [:json "offset"]))) rs))
         (mapv :body rs))
  (check "開始の再試行: Google のアップロードは 1 回しか始めない" (= 1 (count (google-starts))) (count (google-starts))))
;; hermes の未完了: r1・u8 の 2 件 + もう 1 件で上限
(check "開始の再試行: 上限の 3 件目を埋める" (= 200 (:status (start-upload "tok-hermes" {"name" "fill" "size" 10}))))
(let [r (start-upload "tok-hermes" {"name" "retry.bin" "size" (alength ^bytes all8) "clientKey" ck2})]
  (check "開始の再試行: 上限に達していても同じ clientKey なら 429 にせず同じ uploadId"
         (and (= 200 (:status r)) (= u8 (get-in r [:json "uploadId"]))) (:body r)))
(let [r (start-upload "tok-hermes" {"name" "other" "size" 10 "clientKey" "11111111111111111111111111111111"})]
  (check "開始の再試行: 別の clientKey は上限どおり 429 too_many_uploads" (= 429 (:status r)) (:body r)))
(let [r (start-upload "tok-runner" {"name" "retry.bin" "size" (alength ^bytes all8) "clientKey" ck2})]
  (check "開始の再試行: 別の呼び名は同じ clientKey でも他人の uploadId を受け取らない"
         (and (= 200 (:status r)) (not= u8 (get-in r [:json "uploadId"]))) (:body r)))
(put-chunk "tok-hermes" u8 all8 0 (dec chunk))
(let [r (start-upload "tok-hermes" {"name" "retry.bin" "size" (alength ^bytes all8) "clientKey" ck2})]
  (check "開始の再試行: 途中まで送った後なら同じ uploadId と進んだ offset を返す"
         (and (= 200 (:status r)) (= u8 (get-in r [:json "uploadId"])) (= chunk (get-in r [:json "offset"]))) (:body r)))
(def cli-token (doto (io/file tmp "caller-token") (spit "tok-runner")))
(def state-dir (io/file tmp "state"))
(defn run-cli [args]
  (apply p/sh {:extra-env {"DRIVE_BROKER_URL" (str "http://127.0.0.1:" api-port) "DRIVE_BROKER_TOKEN_FILE" (str cli-token)
                           "DRIVE_STATE_DIR" (str state-dir) "DRIVE_RETRY_MAX" "1" "DRIVE_RETRY_BASE_SECONDS" "0"}}
         (into ["sh" cli] args)))
(defn chunk-starts [] (->> (google-session-puts) (map #(get-in % [:headers "content-range"])) (keep #(some-> (re-matches #"bytes (\d+)-\d+/\d+" (str %)) second parse-long))))

;; upload: 3 区間目で Google が失敗 → 終了 5、再実行で続きから
(def up-src (io/file tmp "src.bin"))
(def all4 (rand-bytes (+ (* 3 chunk) 777) 4))
(with-open [o (io/output-stream up-src)] (.write o ^bytes all4))
(reset! reqs [])
(def fail-watch (future (loop [] (if (>= (count (google-session-puts)) 2) (reset! chunk-mode :fail) (do (Thread/sleep 5) (recur))))))
(let [r (run-cli ["upload" (str up-src) "--parent" "P1" "--name" "テスト.bin"])]
  (future-cancel fail-watch)
  (check "CLI upload: 途中で Google が失敗し続ければ終了 5 で「再実行で続きから」と表示"
         (and (= 5 (:exit r)) (str/includes? (:err r) "再実行")) [(:exit r) (:err r)])
  (check "CLI upload: 状態ファイルを mode 600 で残す"
         (let [fs (filter #(.isFile ^java.io.File %) (file-seq state-dir))]
           (and (seq fs) (every? #(= "rw-------" (java.nio.file.attribute.PosixFilePermissions/toString
                                                   (java.nio.file.Files/getPosixFilePermissions (.toPath ^java.io.File %) (make-array java.nio.file.LinkOption 0)))) fs)))
         (mapv str (file-seq state-dir))))
(reset! chunk-mode nil)
(let [before (count (google-starts))
      _ (reset! reqs [])
      r (run-cli ["upload" (str up-src) "--parent" "P1" "--name" "テスト.bin"])
      starts (chunk-starts)]
  (check "CLI upload: 再実行は同じアップロードを続ける（新しく始めない）" (empty? (google-starts)) before)
  (check "CLI upload: 再実行は 0 から送り直さない" (and (seq starts) (not (some zero? starts))) starts)
  (check "CLI upload: 完了し sha256 が一致して終了 0" (and (zero? (:exit r)) (str/includes? (:out r) (digest "SHA-256" all4))) [(:exit r) (:err r) (:out r)])
  (check "CLI upload: 完了後は状態ファイルを消す" (empty? (filter #(.isFile ^java.io.File %) (file-seq state-dir))) (mapv str (file-seq state-dir))))
(let [sid (str @next-sid)
      data (some-> ^java.io.ByteArrayOutputStream (get-in @sessions [sid :data]) .toByteArray)]
  (check "CLI upload: Drive 側の中身は手元と同じ 1 ファイル" (and data (Arrays/equals ^bytes data ^bytes all4))))
;; broker 再起動でアップロードが消えた → 最初から
(def up-src2 (io/file tmp "src2.bin"))
(def all5 (rand-bytes (+ (* 2 chunk) 5) 5))
(with-open [o (io/output-stream up-src2)] (.write o ^bytes all5))
(reset! reqs [])
(def fail-watch2 (future (loop [] (if (>= (count (google-session-puts)) 1) (reset! chunk-mode :fail) (do (Thread/sleep 5) (recur))))))
(run-cli ["upload" (str up-src2)])
(future-cancel fail-watch2)
(reset! chunk-mode nil)
(p/destroy-tree @proc) (Thread/sleep 300)
(reset! proc (start-broker))
(reset! reqs [])
(let [r (run-cli ["upload" (str up-src2)])]
  (check "CLI upload: broker 再起動でアップロードが消えていれば新しく始めて完了（終了 0）"
         (and (zero? (:exit r)) (= 1 (count (google-starts))) (= 0 (first (chunk-starts)))) [(:exit r) (:err r) (chunk-starts)]))
;; 最後の区間を Google が受け取った直後に broker が再起動 → 再実行で 2 つ目のファイルを作らない（レビュー指摘）
(def up-src7 (io/file tmp "src7.bin"))
(def all7 (rand-bytes 4000 7))
(with-open [o (io/output-stream up-src7)] (.write o ^bytes all7))
(reset! chunk-mode :hang)   ;; Google は受け取ってから 3 秒黙る → broker は 2 秒で時間切れ 502
(let [r (run-cli ["upload" (str up-src7) "--name" "last.bin"])]
  (check "CLI upload: 最後の区間の応答が無ければ終了 5" (= 5 (:exit r)) [(:exit r) (:err r)]))
(Thread/sleep 1500)
(reset! chunk-mode nil)
(p/destroy-tree @proc) (Thread/sleep 300)
(reset! proc (start-broker))
(reset! reqs [])
(let [r (run-cli ["upload" (str up-src7) "--name" "last.bin"])]
  (check "CLI upload: 再起動後の再実行は Google のアップロードを新しく始めず、完了済みのファイルで sha256 照合して終了 0"
         (and (zero? (:exit r)) (empty? (google-starts)) (str/includes? (:out r) (digest "SHA-256" all7)))
         [(:exit r) (:err r) (:out r) (count (google-starts))])
  (check "CLI upload: Drive の last.bin は 1 つだけ"
         (= 1 (count (filter #(= "last.bin" (get-in (val %) [:meta "name"])) @sessions)))))
;; Drive の照合値が違う → 終了 6
(reset! bad-sha true)
(let [r (run-cli ["upload" (str up-src2) "--name" "again.bin"])]
  (check "CLI upload: Drive の sha256 が手元と違えば終了 6 hash_mismatch" (and (= 6 (:exit r)) (str/includes? (str (:err r) (:out r)) "hash_mismatch")) [(:exit r) (:err r)])
  (check "CLI upload: 照合が一致しなければ状態ファイルを残す（再実行で新しいファイルを作らない）"
         (seq (filter #(.isFile ^java.io.File %) (file-seq state-dir))) (mapv str (file-seq state-dir))))
(reset! bad-sha false)
;; 照合が終わる前に止まった後の再実行（レビュー指摘 2 回目）: 同じ clientKey で完了済みのファイルを照合し直す
(reset! reqs [])
(let [r (run-cli ["upload" (str up-src2) "--name" "again.bin"])]
  (check "CLI upload: 照合前に止まった後の再実行は Google のアップロードを新しく始めず照合し直して終了 0"
         (and (zero? (:exit r)) (empty? (google-starts)) (str/includes? (:out r) (digest "SHA-256" all5)))
         [(:exit r) (:err r) (count (google-starts))])
  (check "CLI upload: Drive の again.bin は 1 つだけ"
         (= 1 (count (filter #(= "again.bin" (get-in (val %) [:meta "name"])) @sessions))))
  (check "CLI upload: 照合が一致したら状態ファイルを消す" (empty? (filter #(.isFile ^java.io.File %) (file-seq state-dir))) (mapv str (file-seq state-dir))))

;; download
(def out (io/file tmp "out.mp4"))
(reset! media-count 0)
(reset! media-fail-after 2)
(let [r (run-cli ["download" "B1" (str out)])]
  (check "CLI download: 途中で失敗し続ければ終了 5、OUT は作らず作業ディレクトリの data を残す"
         (and (= 5 (:exit r)) (not (.exists out)) (= (* 2 chunk) (.length (io/file (str out ".drive-download") "data")))
              (not (.exists (io/file (str out ".part")))))
         [(:exit r) (:err r) (.length (io/file (str out ".drive-download") "data"))]))
(reset! media-fail-after nil)
(reset! reqs [])
(let [r (run-cli ["download" "B1" (str out)])
      first-range (get-in (first (filter #(and (= "/drive/v3/files/B1" (:uri %)) (= "media" (get-in % [:query "alt"]))) @reqs)) [:headers "range"])]
  (check "CLI download: 再実行は作業ディレクトリの data の大きさから続ける" (str/starts-with? (str first-range) (str "bytes=" (* 2 chunk) "-")) first-range)
  (check "CLI download: 完了・sha256 一致で終了 0、OUT が元と同じ、作業ディレクトリは片付く"
         (and (zero? (:exit r)) (.exists out) (Arrays/equals ^bytes (java.nio.file.Files/readAllBytes (.toPath out)) ^bytes blob)
              (not (.exists (io/file (str out ".drive-download")))))
         [(:exit r) (:err r)]))
(let [r (run-cli ["download" "B1" (str out)])]
  (check "CLI download: OUT が既にあれば上書きせず終了 2" (= 2 (:exit r)) [(:exit r) (:err r)]))
;; 版が変わった → 最初から
(def out2 (io/file tmp "out2.mp4"))
(reset! media-count 0)
(reset! media-fail-after 1)
(run-cli ["download" "B1" (str out2)])
(reset! media-fail-after nil)
(reset! blob-modified "2026-12-01T02:00:00.000Z")
(reset! reqs [])
(let [r (run-cli ["download" "B1" (str out2)])
      first-range (get-in (first (filter #(and (= "/drive/v3/files/B1" (:uri %)) (= "media" (get-in % [:query "alt"]))) @reqs)) [:headers "range"])]
  (check "CLI download: 版が変わっていれば data を空にして 0 から" (str/starts-with? (str first-range) "bytes=0-") first-range)
  (check "CLI download: 版が変わった後も最後まで取って終了 0" (zero? (:exit r)) [(:exit r) (:err r)]))
;; 照合の不一致 → 終了 6、作業ディレクトリだけを消す（利用者の OUT.part は残す）
(def out3 (io/file tmp "out3.mp4"))
(spit (io/file (str out3 ".part")) "利用者の out3.part")
(reset! bad-sha true)
(let [r (run-cli ["download" "B1" (str out3)])]
  (check "CLI download: sha256 が違えば終了 6、OUT も作業ディレクトリも残さない"
         (and (= 6 (:exit r)) (not (.exists out3)) (not (.exists (io/file (str out3 ".drive-download"))))) [(:exit r) (:err r)])
  (check "CLI download: 照合の不一致でも利用者の OUT.part は消さない" (= "利用者の out3.part" (slurp (io/file (str out3 ".part"))))))
(reset! bad-sha false)

;; 所有の根拠は mkdir で自分が作った作業ディレクトリ（レビュー指摘 P0 2 回）: OUT.part* などは名前が近くても触らない
(defn wd [o] (io/file (str o ".drive-download")))
(defn slurp? [f] (when (.isFile (io/file f)) (slurp f)))
(def out5 (io/file tmp "mine.mp4"))
(spit (io/file (str out5 ".part")) "利用者の大事なファイル")
(spit (io/file (str out5 ".part.info")) "drive.sh-download fileId=B1 version=x size=1\n")
(spit (io/file (str out5 ".part.meta")) "利用者の meta")
(let [r (run-cli ["download" "B1" (str out5)])]
  (check "CLI download: 利用者の OUT.part・.part.info・.part.meta があっても触らずに取得して終了 0"
         (and (zero? (:exit r)) (.exists out5) (Arrays/equals ^bytes (java.nio.file.Files/readAllBytes (.toPath out5)) ^bytes blob)
              (= "利用者の大事なファイル" (slurp? (io/file (str out5 ".part"))))
              (= "drive.sh-download fileId=B1 version=x size=1\n" (slurp? (io/file (str out5 ".part.info"))))
              (= "利用者の meta" (slurp? (io/file (str out5 ".part.meta")))))
         [(:exit r) (:err r)]))
;; 作業ディレクトリの名前に利用者のファイル
(def out6 (io/file tmp "f6.mp4"))
(spit (wd out6) "利用者のファイル")
(let [r (run-cli ["download" "B1" (str out6)])]
  (check "CLI download: OUT.drive-download が利用者のファイルなら終了 2 で触らない"
         (and (= 2 (:exit r)) (= "利用者のファイル" (slurp? (wd out6))) (not (.exists out6))) [(:exit r) (:err r)]))
;; info の無いディレクトリ（利用者のもの、または mkdir 直後に止まったもの）
(def out7 (io/file tmp "f7.mp4"))
(.mkdirs (wd out7))
(spit (io/file (wd out7) "data") "利用者の data")
(let [r (run-cli ["download" "B1" (str out7)])]
  (check "CLI download: info の無い OUT.drive-download なら終了 2 で中身を触らない"
         (and (= 2 (:exit r)) (= "利用者の data" (slurp? (io/file (wd out7) "data")))) [(:exit r) (:err r)]))
;; 別の FILE_ID の info
(def out8 (io/file tmp "f8.mp4"))
(.mkdirs (wd out8))
(spit (io/file (wd out8) "info") "drive.sh-download fileId=ZZ version=v size=3\n")
(spit (io/file (wd out8) "data") "別の取得の途中")
(let [r (run-cli ["download" "B1" (str out8)])]
  (check "CLI download: 別の FILE_ID の作業ディレクトリなら終了 2 で触らない"
         (and (= 2 (:exit r)) (= "別の取得の途中" (slurp? (io/file (wd out8) "data")))) [(:exit r) (:err r)]))
;; シンボリックリンク
(def out9 (io/file tmp "f9.mp4"))
(def target9 (doto (io/file tmp "target9") (.mkdirs)))
(spit (io/file target9 "info") "drive.sh-download fileId=B1 version=v size=3\n")
(spit (io/file target9 "data") "リンク先の利用者データ")
(java.nio.file.Files/createSymbolicLink (.toPath (wd out9)) (.toPath target9) (make-array java.nio.file.attribute.FileAttribute 0))
(let [r (run-cli ["download" "B1" (str out9)])]
  (check "CLI download: OUT.drive-download がシンボリックリンクなら終了 2 でリンク先を触らない"
         (and (= 2 (:exit r)) (= "リンク先の利用者データ" (slurp? (io/file target9 "data")))) [(:exit r) (:err r)]))
;; 作業ディレクトリの中身がハードリンクに置き換わっている（レビュー指摘 P0 3 回目）: リンク先を切り詰め・追記しない
(defn interrupted-wd! [o]
  (reset! media-count 0) (reset! media-fail-after 1)
  (run-cli ["download" "B1" (str o)])
  (reset! media-fail-after nil)
  (wd o))
(defn hardlink-in! [dir nm content]
  (let [user (io/file tmp (str (.getName ^java.io.File dir) "-" nm "-user"))
        f (io/file dir nm)]
    (spit user content)
    (.delete f)
    (java.nio.file.Files/createLink (.toPath f) (.toPath user))
    user))
(let [d (interrupted-wd! (io/file tmp "h1.mp4"))
      user (hardlink-in! d "data" "利用者の既存ファイル h1")]
  (reset! blob-modified "2026-12-01T03:00:00.000Z")
  (let [r (run-cli ["download" "B1" (str (io/file tmp "h1.mp4"))])]
    (check "CLI download: 版が変わり data が既存ファイルへのハードリンクなら終了 2 でリンク先を空にしない"
           (and (= 2 (:exit r)) (= "利用者の既存ファイル h1" (slurp user))) [(:exit r) (:err r) (count (slurp user))])))
(let [d (interrupted-wd! (io/file tmp "h2.mp4"))
      user (hardlink-in! d "data" "利用者の既存ファイル h2")]
  (let [r (run-cli ["download" "B1" (str (io/file tmp "h2.mp4"))])]
    (check "CLI download: 版が同じで data がハードリンクなら終了 2 でリンク先に追記しない"
           (and (= 2 (:exit r)) (= "利用者の既存ファイル h2" (slurp user))) [(:exit r) (:err r) (count (slurp user))])))
(let [d (interrupted-wd! (io/file tmp "h3.mp4"))
      user (hardlink-in! d "meta" "利用者の既存ファイル h3")]
  (let [r (run-cli ["download" "B1" (str (io/file tmp "h3.mp4"))])]
    (check "CLI download: 作業ディレクトリに meta を置かず、そこにある meta（利用者のファイル）は書き換えない"
           (and (= "利用者の既存ファイル h3" (slurp user)) (not (.exists (io/file (str (io/file tmp "h3.mp4") ".drive-download") "info")))
                (= 0 (:exit r))) [(:exit r) (:err r) (count (slurp user))])))
;; data が別の普通のファイル（リンク数 1）に置き換わっている（レビュー指摘 P0 4 回目）: 消さない・切り詰めない・追記しない
(defn replace-in! [dir nm content]
  (let [user (io/file tmp (str (.getName ^java.io.File dir) "-" nm "-moved"))
        f (io/file dir nm)]
    (spit user content)
    (.delete f)
    (java.nio.file.Files/move (.toPath user) (.toPath f) (make-array java.nio.file.CopyOption 0))
    f))
(let [d (interrupted-wd! (io/file tmp "m1.mp4"))
      f (replace-in! d "data" "利用者の別ファイル m1")]
  (reset! blob-modified "2026-12-01T05:00:00.000Z")
  (let [r (run-cli ["download" "B1" (str (io/file tmp "m1.mp4"))])]
    (check "CLI download: 版が変わり data が別の普通のファイルに置き換わっていれば終了 2 で消さない"
           (and (= 2 (:exit r)) (= "利用者の別ファイル m1" (slurp? f))) [(:exit r) (:err r)])))
(let [d (interrupted-wd! (io/file tmp "m2.mp4"))
      f (replace-in! d "data" "利用者の別ファイル m2")]
  (let [r (run-cli ["download" "B1" (str (io/file tmp "m2.mp4"))])]
    (check "CLI download: 版が同じで data が別の普通のファイルに置き換わっていれば終了 2 で追記しない"
           (and (= 2 (:exit r)) (= "利用者の別ファイル m2" (slurp? f))) [(:exit r) (:err r)])))
(let [d (interrupted-wd! (io/file tmp "m3.mp4"))]
  (let [r (run-cli ["download" "B1" (str (io/file tmp "m3.mp4"))])]
    (check "CLI download: 置き換えが無ければ中断後の再実行は続きから完了する"
           (and (= 0 (:exit r)) (.exists (io/file tmp "m3.mp4")) (not (.exists d))) [(:exit r) (:err r)])))
(let [d (interrupted-wd! (io/file tmp "h4.mp4"))
      line (slurp (io/file d "info"))
      user (hardlink-in! d "info" line)]
  (reset! blob-modified "2026-12-01T04:00:00.000Z")
  (let [r (run-cli ["download" "B1" (str (io/file tmp "h4.mp4"))])]
    (check "CLI download: info がハードリンクなら終了 2 でリンク先を書き換えない"
           (and (= 2 (:exit r)) (= line (slurp user))) [(:exit r) (:err r) (count (slurp user))])))
;; ---------------------------------------------------------------- broker 再起動 / 記録
(let [r (api :get (str "/v1/uploads/" u3) {:token "tok-hermes"})]
  (check "broker 再起動の後、前のアップロードは 404 no_such_upload" (and (= 404 (:status r)) (= "no_such_upload" (get-in r [:json "error"]))) (:body r)))
(p/destroy-tree @proc)
(Thread/sleep 300)
(let [log (slurp log-file)]
  (check "監査ログに Google の送り先 URL・トークンを出さない"
         (not-any? #(str/includes? log %) ["SESSION-SECRET" "refresh-r1" "access-refreshed" "tok-runner" "CLIENT-SECRET-xyz"]))
  (check "監査ログにファイル名を出さない" (not-any? #(str/includes? log %) ["大きな動画" "テスト.bin" "動画.mp4"]))
  (check "監査ログに区間の転送を 1 行ずつ残す（upload-chunk / download）"
         (and (some #(str/includes? % "\"op\":\"upload-chunk\"") (str/split-lines log))
              (some #(and (str/includes? % "\"op\":\"download\"") (str/includes? % (str "\"bytes\":" chunk))) (str/split-lines log)))))

(srv/server-stop! mock)
(println (if (zero? @failures) "ALL OK" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
