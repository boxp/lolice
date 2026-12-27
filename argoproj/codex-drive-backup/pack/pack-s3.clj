;; BOXP-1091 案D: S3 adapter that packs Longhorn backup blocks into large Drive files.
;; Spec: Obsidian Projects/longhorn-gdrive-test/spec.md §7.2 (rules 1-8), TLA+ model
;; tests/longhorn-gdrive-test/pack-s3-tla (R1-R3), unit tests tests/longhorn-gdrive-test/pack-s3-test.bb.
;;
;; Longhorn (backupstore v1.12.2 S3 driver) sees a plain path-style S3 bucket. Blocks
;; (backupstore/volumes/../blocks/../<sha256>.blk) are appended to a local open pack and
;; uploaded as one Drive file per 64 MiB; everything else (volume.cfg, backup_*.cfg, locks)
;; is written through to Drive as one file. Drive is reached only through a local
;; `rclone rcd` (127.0.0.1, same Pod), so the OAuth token never leaves rclone.
;;
;; Nothing here prints a key, token or signature: the log lines are PACK-STATS / PACK-EVENT
;; with counts, bytes and seconds only.
(ns pack-s3
  (:require [babashka.http-client :as http]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as srv])
  (:import [java.io File RandomAccessFile]
           [java.security MessageDigest]
           [java.time Instant ZoneOffset ZonedDateTime]
           [java.time.format DateTimeFormatter]
           [java.util.concurrent Executors Semaphore TimeUnit]
           [javax.crypto Mac]
           [javax.crypto.spec SecretKeySpec]))

;; ---------------------------------------------------------------------------
;; config

(defn env [k default] (let [v (System/getenv k)] (if (str/blank? v) default v)))
(defn env-long [k default] (parse-long (env k (str default))))

(def config
  {:port (env-long "PACK_PORT" 8080)
   :bucket (env "PACK_BUCKET" "boxp1091")
   :access-key (env "PACK_ACCESS_KEY" "boxp1091")
   :region (env "PACK_REGION" "us-east-1")
   :remote (env "PACK_REMOTE" "gd:boxp891-longhorn-test/boxp1091-pack")
   :rc (env "PACK_RC_URL" "http://127.0.0.1:5572")
   :work (env "PACK_WORK" "/work")
   :pack-size (env-long "PACK_SIZE" (* 64 1024 1024))
   :idle-ms (env-long "PACK_IDLE_MS" 15000)
   :uploads (env-long "PACK_UPLOADS" 3)
   :max-sealed (env-long "PACK_MAX_SEALED" 4)
   :cache-packs (env-long "PACK_CACHE_PACKS" 6)
   :compact-idle-ms (env-long "PACK_COMPACT_IDLE_MS" 30000)
   :compact-ratio (parse-double (env "PACK_COMPACT_RATIO" "0.5"))
   :del-flush-n (env-long "PACK_DEL_FLUSH_N" 500)
   :del-flush-ms (env-long "PACK_DEL_FLUSH_MS" 5000)
   :retry-ms [5000 10000 20000]
   :stats-ms (env-long "PACK_STATS_MS" 30000)
   :boot-readers (env-long "PACK_BOOT_READERS" 4)
   :rclone-log (env "PACK_RCLONE_LOG" "/work/rclone.log")})

;; ---------------------------------------------------------------------------
;; pure helpers (tested in pack-s3-test.bb)

(def block-re #"^(backupstore/volumes/[0-9a-f]{2}/[0-9a-f]{2}/[^/]+/)blocks/[0-9a-f]{2}/[0-9a-f]{2}/([0-9a-f]{64})\.blk$")
(def cfg-re #"^(backupstore/volumes/[0-9a-f]{2}/[0-9a-f]{2}/[^/]+/)backups/backup_[^/]+\.cfg$")
(def lock-re #"^backupstore/volumes/[0-9a-f]{2}/[0-9a-f]{2}/[^/]+/locks/[^/]+\.lck$")

(defn block-key? [k] (boolean (re-matches block-re k)))
(defn cfg-key? [k] (boolean (re-matches cfg-re k)))
(defn lock-key? [k] (boolean (re-matches lock-re k)))

(defn block-key
  "S3 key of a block of the volume whose directory is vol-prefix (…/<volume>/)."
  [vol-prefix checksum]
  (str vol-prefix "blocks/" (subs checksum 0 2) "/" (subs checksum 2 4) "/" checksum ".blk"))

(defn final-cfg-blocks
  "§7.2-3: for a backup cfg body, nil when it is the in-progress cfg (empty CreatedTime),
  else the S3 keys of every block it references."
  [key body-str]
  (let [[_ vol-prefix] (re-matches cfg-re key)
        cfg (json/parse-string body-str)]
    (when (and vol-prefix (not (str/blank? (get cfg "CreatedTime"))))
      (->> (get cfg "Blocks")
           (keep #(get % "BlockChecksum"))
           (map #(block-key vol-prefix %))
           distinct
           vec))))

(defn missing-blocks [durable keys] (vec (remove #(contains? durable %) keys)))

(defn seg-name [seq-no] (format "%010d.json" seq-no))
(defn seg-seq [name] (some-> (re-matches #"^(\d{10})\.json$" name) second parse-long))

(defn apply-seg
  "Apply one idx segment to an index {key {:pack :off :len :sha}} (§7.2-2/4).
  A delete record only removes a key whose current pack is the recorded one."
  [index {:strs [pack add del]}]
  (as-> index ix
    (reduce (fn [m [k off len sha]] (assoc m k {:pack pack :off off :len len :sha sha})) ix add)
    (reduce (fn [m [k p]] (if (= p (get-in m [k :pack])) (dissoc m k) m)) ix del)))

(defn rebuild
  "§7.2-5: index from the idx segments, in seq order."
  [segs]
  (reduce apply-seg {} (sort-by #(get % "seq") segs)))

(defn block-index
  "§7.2-9: the durable index in key order, so that LIST reads only the range of its prefix.
  assoc/merge/dissoc keep the order; build :durable only with this."
  [index]
  (into (sorted-map) index))

(defn live-bytes-by-pack [index]
  (reduce (fn [m {:keys [pack len]}] (update m pack (fnil + 0) len)) {} (vals index)))

(defn boot-cleanup
  "§7.2-5: packs on Drive that no add segment names, or that hold no live block."
  [pack-ids segs index]
  (let [added (set (keep #(get % "pack") (filter #(seq (get % "add")) segs)))
        live (set (keys (live-bytes-by-pack index)))]
    (vec (sort (remove #(and (added %) (live %)) pack-ids)))))

(defn empty-store?
  "§7.2-5: nothing live, no pack and no meta: the idx segments carry no information."
  [index packs meta]
  (and (empty? index) (empty? packs) (empty? meta)))

(defn compaction-plan
  "§7.2-6: {:dead [packs with no live block] :repack [packs whose live ratio < ratio]}."
  [pack-sizes index ratio]
  (let [live (live-bytes-by-pack index)]
    {:dead (vec (sort (remove #(pos? (get live % 0)) (keys pack-sizes))))
     :repack (vec (sort (filter (fn [p] (let [l (get live p 0) s (get pack-sizes p 0)]
                                          (and (pos? l) (pos? s) (< (/ (double l) s) ratio))))
                                (keys pack-sizes))))}))

(defn list-objects
  "ListObjectsV2 over objects {key {:size :t :etag}} (§7.2): Contents and CommonPrefixes."
  [objects prefix delimiter]
  (let [ks (sort (filter #(str/starts-with? % prefix) (keys objects)))
        split (fn [k] (when-not (str/blank? delimiter)
                        (let [rest-k (subs k (count prefix)) i (str/index-of rest-k delimiter)]
                          (when i (str prefix (subs rest-k 0 (+ i (count delimiter))))))))]
    (reduce (fn [acc k]
              (if-let [p (split k)]
                (update acc :prefixes conj p)
                (update acc :contents conj (assoc (objects k) :key k))))
            {:contents [] :prefixes (sorted-set)} ks)))

(defn xml-escape [s]
  (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")))

(def iso-fmt (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"))
(defn iso-time [^long ms] (.format iso-fmt (ZonedDateTime/ofInstant (Instant/ofEpochMilli ms) ZoneOffset/UTC)))
(defn http-time [^long ms] (.format DateTimeFormatter/RFC_1123_DATE_TIME (ZonedDateTime/ofInstant (Instant/ofEpochMilli ms) ZoneOffset/UTC)))

(defn list-xml [bucket prefix delimiter {:keys [contents prefixes]}]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
       "<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
       "<Name>" (xml-escape bucket) "</Name><Prefix>" (xml-escape prefix) "</Prefix>"
       (when-not (str/blank? delimiter) (str "<Delimiter>" (xml-escape delimiter) "</Delimiter>"))
       "<KeyCount>" (+ (count contents) (count prefixes)) "</KeyCount><MaxKeys>1000000</MaxKeys>"
       "<IsTruncated>false</IsTruncated>"
       (apply str (for [{:keys [key size t etag]} contents]
                    (str "<Contents><Key>" (xml-escape key) "</Key><LastModified>" (iso-time t)
                         "</LastModified><ETag>&quot;" etag "&quot;</ETag><Size>" size
                         "</Size><StorageClass>STANDARD</StorageClass></Contents>")))
       (apply str (for [p prefixes] (str "<CommonPrefixes><Prefix>" (xml-escape p) "</Prefix></CommonPrefixes>")))
       "</ListBucketResult>"))

(defn error-xml [code message]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Error><Code>" code "</Code><Message>"
       (xml-escape message) "</Message></Error>"))

;; --- SigV4 (AWS4-HMAC-SHA256, header auth only) ---

(defn hex [^bytes bs] (apply str (map #(format "%02x" (bit-and % 0xff)) bs)))
(defn sha256-bytes [^bytes bs] (.digest (MessageDigest/getInstance "SHA-256") bs))
(defn sha256-hex [x] (hex (sha256-bytes (if (string? x) (.getBytes ^String x "UTF-8") x))))
(defn hmac [^bytes k ^String s]
  (let [m (Mac/getInstance "HmacSHA256")]
    (.init m (SecretKeySpec. k "HmacSHA256"))
    (.doFinal m (.getBytes s "UTF-8"))))

(defn uri-encode
  "AWS SigV4 encoding: unreserved characters as is, everything else %XX (upper case).
  slash? keeps '/' (used for the path)."
  [s slash?]
  (apply str (for [b (.getBytes (str s) "UTF-8")
                   :let [c (char (bit-and b 0xff))]]
               (if (or (re-matches #"[A-Za-z0-9\-_.~]" (str c)) (and slash? (= c \/)))
                 (str c)
                 (format "%%%02X" (bit-and b 0xff))))))

(defn url-decode [s] (java.net.URLDecoder/decode (str/replace (str s) "+" "%2B") "UTF-8"))

(defn parse-query [qs]
  (if (str/blank? qs)
    []
    (for [part (str/split qs #"&") :when (not= part "")]
      (let [[k v] (str/split part #"=" 2)] [(url-decode k) (url-decode (or v ""))]))))

(defn canonical-query [qs]
  (->> (parse-query qs)
       (map (fn [[k v]] [(uri-encode k false) (uri-encode v false)]))
       (sort)
       (map (fn [[k v]] (str k "=" v)))
       (str/join "&")))

(defn parse-auth [h]
  (when-let [[_ cred signed sig] (re-matches #"AWS4-HMAC-SHA256\s+Credential=([^,\s]+),\s*SignedHeaders=([^,\s]+),\s*Signature=([0-9a-f]{64})" (str h))]
    (let [[akid date region service term] (str/split cred #"/")]
      {:akid akid :date date :region region :service service :term term
       :signed (str/split signed #";") :signature sig})))

(defn canonical-request [{:keys [method path query headers signed payload-hash]}]
  (str (str/upper-case method) "\n"
       (uri-encode (url-decode path) true) "\n"
       (canonical-query query) "\n"
       (apply str (for [h signed] (str h ":" (str/replace (str/trim (str (get headers h ""))) #"\s+" " ") "\n")))
       "\n" (str/join ";" signed) "\n" payload-hash))

(defn signature [secret {:keys [date region service]} amz-date creq]
  (let [scope (str date "/" region "/" service "/aws4_request")
        sts (str "AWS4-HMAC-SHA256\n" amz-date "\n" scope "\n" (sha256-hex creq))
        k (-> (.getBytes (str "AWS4" secret) "UTF-8")
              (hmac date) (hmac region) (hmac service) (hmac "aws4_request"))]
    (hex (hmac k sts))))

(def amz-fmt (DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'"))

(defn verify-auth
  "nil when the request is signed with our key, else an error keyword (§7.2)."
  [{:keys [access-key secret region]} {:keys [method path query headers]} now-ms]
  (let [a (parse-auth (get headers "authorization"))
        amz-date (get headers "x-amz-date")
        ph (get headers "x-amz-content-sha256")]
    (cond
      (nil? a) :no-auth
      (not= (:akid a) access-key) :bad-key
      (or (not= (:region a) region) (not= (:service a) "s3") (not= (:term a) "aws4_request")) :bad-scope
      (not (some #{"host"} (:signed a))) :bad-signed-headers
      (str/blank? ph) :no-payload-hash
      (nil? amz-date) :no-date
      (not= (subs amz-date 0 8) (:date a)) :bad-date
      (> (Math/abs (- now-ms (.toEpochMilli (.toInstant (ZonedDateTime/parse amz-date (.withZone amz-fmt ZoneOffset/UTC))))))
         (* 15 60 1000)) :skew
      :else (let [creq (canonical-request {:method method :path path :query query :headers headers
                                           :signed (:signed a) :payload-hash ph})]
              (when-not (MessageDigest/isEqual (.getBytes ^String (signature secret a amz-date creq) "UTF-8")
                                               (.getBytes ^String (:signature a) "UTF-8"))
                :bad-signature)))))

(defn payload-ok?
  "The body matches x-amz-content-sha256 (a hex hash) or the request says UNSIGNED-PAYLOAD."
  [headers ^bytes body]
  (let [ph (get headers "x-amz-content-sha256")]
    (cond (= ph "UNSIGNED-PAYLOAD") true
          (re-matches #"[0-9a-f]{64}" (str ph)) (= ph (sha256-hex (or body (byte-array 0))))
          :else false)))

(defn parse-path
  "Path-style S3: /<bucket>[/<key>] -> {:bucket :key}."
  [path]
  (let [p (url-decode (str/replace-first (str path) #"^/" ""))
        [b k] (str/split p #"/" 2)]
    {:bucket b :key (if (str/blank? k) nil k)}))

(defn stats-line [stats] (str "PACK-STATS " (json/generate-string (into (sorted-map) stats))))

(def rclone-patterns
  {:http403 #"Error 403" :http429 #"Error 429" :http5xx #"Error 5\d\d" :retries #"low level retry"})

(defn count-rclone-lines [text]
  (into {} (for [[k re] rclone-patterns] [k (count (re-seq re text))])))

;; ---------------------------------------------------------------------------
;; state
;;
;; :durable {key loc}  blocks whose pack and idx are on Drive (live, not deleted)
;; :pending {key loc}  blocks in the open pack or a pack being uploaded (loc :pack = local pack id)
;; :open    {:id :file :size :n}  the open pack (nil when none)
;; :uploading {pack-id {:file :size}}
;; :packs   {pack-id size}  packs on Drive
;; :meta    {key {:bytes :t :etag}}
;; :pdel    [[key pack]]  deletes not yet in an idx segment
;; loc = {:pack :off :len :sha :t}

(defonce state (atom nil))
(defonce stats (atom {}))
(defn stat! [k n] (swap! stats update k (fnil + 0) n))
(defn now-ms [] (System/currentTimeMillis))
(defn log-line [s] (println s) (flush))
(defn event! [ev m] (log-line (str "PACK-EVENT " (json/generate-string (into (sorted-map) (assoc m :ev ev :t (iso-time (now-ms))))))))

(defn rand-hex [n] (apply str (repeatedly n #(rand-nth "0123456789abcdef"))))

;; ---------------------------------------------------------------------------
;; rclone rc

(defn rc! [op body]
  (let [r (http/post (str (:rc config) "/" op)
                     {:headers {"Content-Type" "application/json"}
                      :body (json/generate-string body) :throw false
                      :timeout (* 30 60 1000)})]
    (if (= 200 (:status r))
      (json/parse-string (:body r))
      (throw (ex-info "rc failed" {:op op :status (:status r)
                                   :not-found (= 404 (:status r))})))))

(defn with-retry [what f]
  (loop [waits (:retry-ms config)]
    (let [r (try {:ok (f)} (catch Exception e {:err e}))]
      (cond (contains? r :ok) (:ok r)
            (:not-found (ex-data (:err r))) (throw (:err r))
            (empty? waits) (do (stat! :drive_failures 1) (throw (:err r)))
            :else (do (stat! :drive_retries 1)
                      (log-line (str "PACK-WARN " what " retry"))
                      (Thread/sleep (long (first waits))) (recur (rest waits)))))))

(defn remote-fs [] (:remote config))
(defn put-file! [^File f remote-path]
  (with-retry "put" #(rc! "operations/copyfile" {:srcFs (.getParent f) :srcRemote (.getName f)
                                                  :dstFs (remote-fs) :dstRemote remote-path}))
  (stat! :drive_files_written 1))
(defn get-file! [remote-path ^File dst]
  (with-retry "get" #(rc! "operations/copyfile" {:srcFs (remote-fs) :srcRemote remote-path
                                                  :dstFs (.getParent dst) :dstRemote (.getName dst)})))
(defn delete-file! [remote-path]
  (try (with-retry "delete" #(rc! "operations/deletefile" {:fs (remote-fs) :remote remote-path}))
       (stat! :drive_files_deleted 1)
       (catch Exception e (when-not (:not-found (ex-data e)) (throw e)))))
(defn list-files [dir]
  (try (get (rc! "operations/list" {:fs (remote-fs) :remote dir :opt {:recurse true :filesOnly true}}) "list")
       (catch Exception e (if (:not-found (ex-data e)) [] (throw e)))))

;; ---------------------------------------------------------------------------
;; local files

(defn work-file ^File [& parts] (let [f (apply io/file (:work config) parts)] (io/make-parents f) f))

(defn read-range ^bytes [^File f off len]
  (with-open [raf (RandomAccessFile. f "r")]
    (let [buf (byte-array len)]
      (.seek raf (long off)) (.readFully raf buf) buf)))

(defn write-sync!
  "Write bs at off (the recorded end of the pack: a failed partial write is overwritten by
  the next one) and force it to disk."
  [^File f off ^bytes bs]
  (with-open [raf (RandomAccessFile. f "rw")]
    (.seek raf (long off)) (.write raf bs) (.setLength raf (+ (long off) (alength bs)))
    (.force (.getChannel raf) true)))

;; ---------------------------------------------------------------------------
;; gate: S3 requests take 1 permit, compaction takes all (§7.2-6)

(def gate-permits 1000)
(defonce gate (Semaphore. gate-permits true))
(defmacro with-request [& body] `(do (.acquire gate) (try ~@body (finally (.release gate)))))

;; ---------------------------------------------------------------------------
;; packs: open -> uploading -> durable (§7.2-1/2)

(defonce uploader (atom nil))
(defonce sealed-slots (atom nil))
(defonce last-block-put (atom 0))

(defn next-seq! [] (:seq (swap! state update :seq inc)))

(defn write-segment! [seg]
  (let [n (next-seq!)
        f (work-file "seg" (seg-name n))]
    (spit f (json/generate-string (assoc seg "v" 1 "seq" n)))
    (try (put-file! f (str "idx/" (seg-name n)))
         (stat! :idx_segments 1)
         (finally (.delete f)))
    n))

(declare cache-put!)

(defn upload-pack!
  "Upload one sealed pack, then its idx; then its blocks are durable. On failure the blocks
  are dropped (Longhorn's next backup sends them again; the commit gate rejects meanwhile)."
  [pack-id]
  (let [{:keys [^File file size]} (get-in @state [:uploading pack-id])
        t0 (now-ms)]
    (try
      (put-file! file (str "packs/" pack-id ".pack"))
      (let [entries (->> (:pending @state)
                         (filter (fn [[_ loc]] (= pack-id (:pack loc))))
                         (map (fn [[k {:keys [off len sha]}]] [k off len sha]))
                         (sort-by second) vec)]
        (write-segment! {"pack" pack-id "size" size "add" entries})
        (swap! state (fn [s]
                       (let [moved (into {} (for [[k loc] (:pending s) :when (= pack-id (:pack loc))] [k loc]))]
                         (-> s
                             (update :durable merge moved)
                             (update :pending #(apply dissoc % (keys moved)))
                             (assoc-in [:packs pack-id] size)
                             (update :uploading dissoc pack-id)))))
        (stat! :packs_uploaded 1) (stat! :pack_bytes_uploaded size)
        (stat! :pack_upload_ms (- (now-ms) t0))
        (cache-put! pack-id file))
      (catch Exception _
        (stat! :packs_dropped 1)
        (log-line "PACK-WARN pack dropped")
        (try (delete-file! (str "packs/" pack-id ".pack")) (catch Exception _ nil))
        (swap! state (fn [s]
                       (-> s
                           (update :pending #(into {} (remove (fn [[_ loc]] (= pack-id (:pack loc)))) %))
                           (update :uploading dissoc pack-id))))
        (.delete file))
      (finally (.release ^Semaphore @sealed-slots)))))

(defn seal!
  "Close the open pack (if any) and queue it for upload. Blocks while max-sealed packs wait."
  []
  (let [sealed (atom nil)]
    (locking state
      (when-let [{:keys [id file size]} (:open @state)]
        (.acquire ^Semaphore @sealed-slots)
        (swap! state #(-> % (assoc :open nil) (assoc-in [:uploading id] {:file file :size size})))
        (reset! sealed id)))
    (when-let [id @sealed]
      (.submit @uploader ^Runnable (fn [] (upload-pack! id))))
    @sealed))

(defn put-block! [key ^bytes body]
  (let [sha (sha256-hex body)
        full? (atom false)]
    (locking state
      (when-not (:open @state)
        (let [id (str (format "%010d" (now-ms)) "-" (rand-hex 8))]
          (swap! state assoc :open {:id id :file (work-file "spool" (str id ".pack")) :size 0 :n 0})))
      (let [{:keys [id file size]} (:open @state)]
        (write-sync! file size body)
        (swap! state #(-> %
                          (assoc-in [:pending key] {:pack id :off size :len (alength body) :sha sha :t (now-ms)})
                          (update :open assoc :size (+ size (alength body)))
                          (update-in [:open :n] inc)))
        (reset! full? (>= (+ size (alength body)) (:pack-size config)))))
    (reset! last-block-put (now-ms))
    (stat! :blocks_put 1) (stat! :block_bytes_put (alength body))
    (when @full? (seal!))
    sha))

(defn flush-all!
  "Seal the open pack and wait until nothing is uploading (§7.2-3)."
  []
  (seal!)
  (loop []
    (when (seq (:uploading @state))
      (Thread/sleep 200) (recur))))

;; ---------------------------------------------------------------------------
;; deletes (§7.2-4)

(defn persist-deletes! []
  (let [batch (locking state
                (let [b (:pdel @state)] (swap! state assoc :pdel []) b))]
    (when (seq batch)
      (try (write-segment! {"del" batch})
           (catch Exception e
             (swap! state update :pdel #(into (vec batch) %))
             (throw e))))))

(defn delete-block! [key]
  (locking state
    (swap! state (fn [s]
                   (let [d (get-in s [:durable key])]
                     (-> s
                         (update :durable dissoc key)
                         (update :pending dissoc key)
                         (cond-> d (update :pdel conj [key (:pack d)]))))))
    (swap! state assoc :last-del (now-ms)))
  (stat! :blocks_deleted 1))

;; ---------------------------------------------------------------------------
;; reads: whole-pack cache (§7.2-7)

(defonce cache (atom {:order [] :downloads {}}))

(defn cache-file ^File [pack-id] (work-file "cache" (str pack-id ".pack")))

(defn cache-put! [pack-id ^File src]
  (let [dst (cache-file pack-id)]
    (.renameTo src dst)
    (let [evict (atom [])]
      (swap! cache (fn [c]
                     (let [order (conj (vec (remove #{pack-id} (:order c))) pack-id)
                           n (- (count order) (:cache-packs config))]
                       (reset! evict (take (max 0 n) order))
                       (assoc c :order (vec (drop (max 0 n) order))))))
      (doseq [p @evict] (.delete (cache-file p))))))

(defn ensure-cached! ^File [pack-id]
  (let [f (cache-file pack-id)]
    (if (and (.exists f) (some #{pack-id} (:order @cache)))
      f
      (let [p (promise)
            winner (atom false)]
        (swap! cache (fn [c] (if (get-in c [:downloads pack-id])
                               c
                               (do (reset! winner true) (assoc-in c [:downloads pack-id] p)))))
        (let [mine (get-in @cache [:downloads pack-id])]
          (when @winner
            (try
              (let [tmp (work-file "dl" (str pack-id ".pack"))
                    t0 (now-ms)]
                (get-file! (str "packs/" pack-id ".pack") tmp)
                (stat! :pack_fetches 1) (stat! :pack_fetch_bytes (.length tmp))
                (stat! :pack_fetch_ms (- (now-ms) t0))
                (cache-put! pack-id tmp)
                (deliver p :ok))
              (catch Exception e (deliver p e))
              (finally (swap! cache update :downloads dissoc pack-id))))
          (let [r @mine]
            (if (instance? Exception r) (throw r) (cache-file pack-id))))))))

(defn read-block ^bytes [key]
  (let [s @state]
    (if-let [loc (get-in s [:pending key])]
      (let [f (or (get-in s [:open :file]) nil)
            f (if (= (:pack loc) (get-in s [:open :id])) f (get-in s [:uploading (:pack loc) :file]))
            f (or f (cache-file (:pack loc)))]
        (read-range f (:off loc) (:len loc)))
      (when-let [loc (get-in s [:durable key])]
        (let [bs (read-range (ensure-cached! (:pack loc)) (:off loc) (:len loc))]
          (when-not (= (:sha loc) (sha256-hex bs))
            (stat! :read_corrupt 1)
            (throw (ex-info "corrupt block" {:corrupt true})))
          bs)))))

;; ---------------------------------------------------------------------------
;; meta (§7.2-3: write-through)

(defn put-meta! [key ^bytes body]
  (let [i (str/last-index-of key "/")
        dir (str "meta/" (subs key 0 (max 0 i)))
        fname (subs key (inc i))
        tmp (work-file "up" (rand-hex 12) fname)]
    (io/copy body tmp)
    (try
      (with-retry "meta" #(let [r (http/post (str (:rc config) "/operations/uploadfile")
                                             {:query-params {"fs" (remote-fs) "remote" dir}
                                              :multipart [{:name "file0" :content tmp :file-name fname}]
                                              :throw false :timeout (* 10 60 1000)})]
                            (when-not (= 200 (:status r))
                              (throw (ex-info "uploadfile failed" {:status (:status r)})))))
      (stat! :drive_files_written 1) (stat! :meta_puts 1)
      (finally (.delete tmp) (.delete (.getParentFile tmp))))
    (swap! state assoc-in [:meta key] {:bytes body :t (now-ms) :etag (subs (sha256-hex body) 0 32)})))

(defn delete-meta! [key]
  (delete-file! (str "meta/" key))
  (stat! :meta_deletes 1)
  (swap! state update :meta dissoc key))

;; ---------------------------------------------------------------------------
;; S3 handler

(defn resp [status body & [headers]]
  {:status status :headers (merge {"Content-Type" "application/xml"} headers) :body body})
(defn s3-error [status code msg] (resp status (error-xml code msg)))

(defn object-info [key]
  (let [s @state]
    (if-let [m (get-in s [:meta key])]
      {:size (alength ^bytes (:bytes m)) :t (:t m) :etag (:etag m)}
      (when-let [loc (or (get-in s [:pending key]) (get-in s [:durable key]))]
        {:size (:len loc) :t (:t loc) :etag (subs (:sha loc) 0 32)}))))

(defn block-object [loc] {:size (:len loc) :t (:t loc) :etag (subs (:sha loc) 0 32)})

(defn under? [prefix [k _]] (str/starts-with? k prefix))

(defn after-prefix
  "The smallest string above every string that starts with p (nil when there is none this simple)."
  [p]
  (let [i (dec (count p)) c (int (.charAt ^String p i))]
    (when (< c 0xffff) (str (subs p 0 i) (char (inc c))))))

(defn range-under
  "The entries of the sorted index under prefix. Of the keys that share one common prefix
  only the first is returned: LIST answers with the common prefix alone."
  [index prefix delimiter]
  (loop [from prefix acc []]
    (let [[head more]
          (loop [kvs (subseq index >= from) acc acc]
            (let [kv (first kvs)]
              (if-not (and kv (under? prefix kv))
                [acc nil]
                (let [k (key kv)
                      i (when-not (str/blank? delimiter) (str/index-of k delimiter (count prefix)))
                      nxt (when i (after-prefix (subs k 0 (+ i (count delimiter)))))]
                  (if nxt [(conj acc kv) nxt] (recur (rest kvs) (conj acc kv)))))))]
      (if more (recur more head) head))))

(defn objects-under
  "§7.2-9: the objects of state s that LIST with prefix and delimiter needs, {key {:size :t :etag}}.
  Only a range of the (sorted) durable index is read; pending blocks and meta are few."
  [s prefix delimiter]
  (let [in? (fn [kv] (under? prefix kv))
        blocks (fn [kvs] (map (fn [[k loc]] [k (block-object loc)]) kvs))]
    (-> {}
        (into (blocks (range-under (:durable s) prefix delimiter)))
        (into (blocks (filter in? (:pending s))))
        (into (map (fn [[k m]] [k {:size (alength ^bytes (:bytes m)) :t (:t m) :etag (:etag m)}])
                   (filter in? (:meta s)))))))

(defn object-headers [{:keys [size t etag]}]
  {"Content-Length" (str size) "Last-Modified" (http-time t) "ETag" (str "\"" etag "\"")
   "Content-Type" "application/octet-stream"})

(defn handle-put [key ^bytes body]
  (cond
    (block-key? key) (let [sha (put-block! key body)] (resp 200 "" {"ETag" (str "\"" (subs sha 0 32) "\"")}))
    (cfg-key? key)
    (let [blocks (try (final-cfg-blocks key (String. body "UTF-8")) (catch Exception _ ::bad))]
      (cond
        (= blocks ::bad) (s3-error 400 "MalformedCfg" "backup cfg is not JSON")
        (nil? blocks) (do (put-meta! key body) (resp 200 ""))
        :else (do (flush-all!)
                  (let [missing (missing-blocks (:durable @state) blocks)]
                    (if (seq missing)
                      (do (stat! :commits_rejected 1)
                          (event! "commit" {:ok false :blocks (count blocks) :missing (count missing)})
                          (s3-error 500 "InternalError" (str (count missing) " blocks are not durable")))
                      (do (put-meta! key body)
                          (stat! :commits_ok 1)
                          (event! "commit" {:ok true :blocks (count blocks) :packs (count (:packs @state))})
                          (resp 200 "")))))))
    :else (do (put-meta! key body) (resp 200 ""))))

(defn handle [req]
  (let [{:keys [request-method uri query-string headers]} req
        method (str/upper-case (name request-method))
        body (when-let [b (:body req)] (with-open [in ^java.io.InputStream b] (.readAllBytes in)))
        auth (verify-auth {:access-key (:access-key config) :secret (:secret config) :region (:region config)}
                          {:method method :path uri :query query-string :headers headers}
                          (now-ms))
        {:keys [bucket key]} (parse-path uri)
        q (into {} (parse-query query-string))]
    (swap! state assoc :last-req (now-ms))
    (cond
      auth (do (stat! :auth_denied 1) (s3-error 403 "SignatureDoesNotMatch" "request is not signed with the expected key"))
      (not (payload-ok? headers body)) (s3-error 400 "XAmzContentSHA256Mismatch" "payload hash mismatch")
      (not= bucket (:bucket config)) (s3-error 404 "NoSuchBucket" "unknown bucket")
      (and (nil? key) (= method "GET") (= "2" (get q "list-type")))
      (let [prefix (get q "prefix" "") delim (get q "delimiter" "")]
        (stat! :lists 1)
        (resp 200 (list-xml bucket prefix delim (list-objects (objects-under @state prefix delim) prefix delim))))
      (and (nil? key) (= method "HEAD")) (resp 200 "")
      (nil? key) (s3-error 501 "NotImplemented" "bucket operation not supported")
      (seq (dissoc q "x-id")) (s3-error 501 "NotImplemented" "sub-resource not supported")
      (= method "HEAD") (if-let [i (object-info key)]
                          (do (stat! :heads_hit 1) {:status 200 :headers (object-headers i)})
                          (do (stat! :heads_miss 1) {:status 404}))
      (= method "GET") (if-let [i (object-info key)]
                         (let [bs (if-let [m (get-in @state [:meta key])] (:bytes m) (read-block key))]
                           (if bs
                             (do (stat! :gets 1) {:status 200 :headers (object-headers i) :body (java.io.ByteArrayInputStream. bs)})
                             (s3-error 404 "NoSuchKey" "no such key")))
                         (s3-error 404 "NoSuchKey" "no such key"))
      (= method "PUT") (if (get headers "x-amz-copy-source")
                         (s3-error 501 "NotImplemented" "copy not supported")
                         (handle-put key (or body (byte-array 0))))
      (= method "DELETE") (do (cond (block-key? key) (delete-block! key)
                                    (get-in @state [:meta key]) (delete-meta! key))
                              {:status 204})
      :else (s3-error 501 "NotImplemented" "method not supported"))))

(defn handler [req]
  (with-request
    (try (handle req)
         (catch Exception e
           (stat! :errors 1)
           (log-line (str "PACK-WARN request failed " (.getSimpleName (class e)) " " (ex-message e) " " (pr-str (select-keys (ex-data e) [:op :status]))))
           (s3-error 500 "InternalError" "adapter error")))))

;; ---------------------------------------------------------------------------
;; boot (§7.2-5)

(declare scan-rclone-log!)

(defn drive-errors [] (merge {:http403 0 :http429 0 :http5xx 0} (select-keys @stats [:http403 :http429 :http5xx])))

(defn boot-stop! [why m] (throw (ex-info "boot stopped" (assoc m :why why))))

(defn check-idx-names!
  "§7.2-5 (1)(2): every file in idx/ is <10 digits>.json, once."
  [files]
  (when-let [bad (seq (remove #(re-matches #"idx/\d{10}\.json" (get % "Path")) files))]
    (boot-stop! "name" {:files (count bad)}))
  (when-not (or (empty? files) (apply distinct? (map #(get % "Path") files)))
    (boot-stop! "duplicate" {:files (- (count files) (count (set (map #(get % "Path") files))))})))

(defn read-idx!
  "§7.2-5 (3)-(6): one idx segment, only when it is what the listing says."
  [f]
  (let [n (seg-seq (get f "Name"))
        tmp (work-file "boot" (get f "Name"))]
    (try
      (try (get-file! (get f "Path") tmp)
           (catch Exception _ (boot-stop! "download" {:idx n})))
      (when-not (= (get f "Size") (.length tmp))
        (boot-stop! "size" {:idx n :listed (get f "Size") :read (.length tmp)}))
      (let [seg (try (json/parse-string (slurp tmp)) (catch Exception _ nil))]
        (when-not (map? seg) (boot-stop! "json" {:idx n}))
        (when-not (= n (get seg "seq")) (boot-stop! "seq" {:idx n}))
        seg)
      (finally (.delete tmp)))))

(defn read-all-idx!
  "§7.2-5: every idx segment, read by :boot-readers threads. Throws unless all of them were
  read and checked; after the first failure no further download starts. Reads only."
  [files]
  (let [readers (:boot-readers config)
        _ (when-not (and (integer? readers) (pos? readers)) (boot-stop! "readers" {}))
        _ (check-idx-names! files)
        t0 (now-ms) total (count files)
        todo (atom (seq files))
        segs (atom []) failed (atom nil)
        work (fn []
               (try
                 (loop []
                   (when-let [f (when-not @failed (ffirst (swap-vals! todo next)))]
                     (let [seg (read-idx! f)] (swap! segs conj seg))
                     (recur)))
                 (catch Throwable e (compare-and-set! failed nil e))))
        pool (Executors/newFixedThreadPool (int readers))]
    (dotimes [_ readers] (.submit pool ^Runnable work))
    (.shutdown pool)
    (while (not (.awaitTermination pool (long (:stats-ms config)) TimeUnit/MILLISECONDS))
      (scan-rclone-log!)
      (event! "boot-progress" (merge (drive-errors) {:done (count @segs) :total total :secs (/ (- (now-ms) t0) 1000.0)})))
    (when-let [e @failed] (throw e))
    (when-not (= total (count @segs)) (boot-stop! "count" {:listed total :read (count @segs)}))
    @segs))

(defn boot-idx! [files]
  (try (read-all-idx! files)
       (catch Throwable e
         (scan-rclone-log!)
         (event! "boot-failed" (merge (drive-errors) {:why "error"} (ex-data e)))
         (throw e))))

(defn boot! []
  (let [t0 (now-ms)
        files (list-files "")
        t-list (now-ms)
        by-dir (group-by #(first (str/split (get % "Path") #"/" 2)) files)
        seg-files (get by-dir "idx")
        ;; Everything below may delete: it runs only when every listed idx was read and checked.
        segs (boot-idx! seg-files)
        t-idx (now-ms)
        max-seq (reduce max 0 (map #(get % "seq") segs))
        index (rebuild segs)
        pack-files (into {} (for [f (get by-dir "packs")
                                  :let [[_ id] (re-matches #"^packs/(.+)\.pack$" (get f "Path"))] :when id]
                              [id (get f "Size")]))
        index (into {} (filter (fn [[_ loc]] (contains? pack-files (:pack loc))) index))
        doomed (boot-cleanup (keys pack-files) segs index)
        meta (into {} (for [f (get by-dir "meta")]
                        (let [tmp (work-file "boot" (rand-hex 12))
                              k (subs (get f "Path") (count "meta/"))]
                          (get-file! (get f "Path") tmp)
                          (let [bs (java.nio.file.Files/readAllBytes (.toPath tmp))]
                            (.delete tmp)
                            [k {:bytes bs :etag (subs (sha256-hex bs) 0 32)
                                :t (.toEpochMilli (Instant/parse (get f "ModTime")))}]))))
        t-ms (fn [ix] (block-index (for [[k loc] ix] [k (assoc loc :t t0)])))]
    (doseq [p doomed] (delete-file! (str "packs/" p ".pack")))
    ;; §7.2-5: an empty store (no live block, no pack, no meta) keeps no idx either, so a
    ;; fully deleted test leaves nothing on Drive. The idx carry no information then.
    (when (empty-store? index (apply dissoc pack-files doomed) meta)
      (doseq [f seg-files] (delete-file! (get f "Path"))))
    (reset! state {:durable (t-ms index) :pending {} :open nil :uploading {}
                   :packs (apply dissoc pack-files doomed) :meta meta :pdel []
                   :seq max-seq :last-req (now-ms) :last-del 0})
    (scan-rclone-log!)
    (event! "boot" (merge (drive-errors)
                          {:packs (count (:packs @state)) :blocks (count index)
                           :block_bytes (reduce + 0 (map :len (vals index)))
                           :pack_bytes (reduce + 0 (vals (:packs @state)))
                           :meta (count meta) :segments (count segs) :removed_packs (count doomed)
                           :removed_pack_bytes (reduce + 0 (map pack-files doomed))
                           :seq_gaps (- max-seq (count segs)) :readers (:boot-readers config)
                           :list_secs (/ (- t-list t0) 1000.0) :idx_secs (/ (- t-idx t-list) 1000.0)
                           :secs (/ (- (now-ms) t0) 1000.0)}))))

;; ---------------------------------------------------------------------------
;; compaction (§7.2-6)

(defn compact! []
  (let [{:keys [dead repack]} (compaction-plan (:packs @state) (:durable @state) (:compact-ratio config))
        ;; Process one old pack per exclusive section, including dead packs.
        repack (when (empty? dead) (take 1 repack))
        dead (take 1 dead)
        before {:packs (count (:packs @state)) :pack_bytes (reduce + 0 (vals (:packs @state)))}]
    (when (or (seq dead) (seq repack))
      (persist-deletes!)
      (doseq [p repack]
        (let [src (ensure-cached! p)
              moved (->> (:durable @state) (filter (fn [[_ loc]] (= p (:pack loc)))) (sort-by (comp :off val)))
              id (str (format "%010d" (now-ms)) "-" (rand-hex 8))
              out (work-file "spool" (str id ".pack"))
              entries (loop [[[k loc] & more] moved off 0 acc []]
                        (if-not k
                          acc
                          (let [bs (read-range src (:off loc) (:len loc))]
                            (when-not (= (:sha loc) (sha256-hex bs)) (throw (ex-info "corrupt during compaction" {})))
                            (write-sync! out off bs)
                            (recur more (+ off (:len loc)) (conj acc [k off (:len loc) (:sha loc)])))))]
          (put-file! out (str "packs/" id ".pack"))
          (write-segment! {"pack" id "size" (.length out) "add" entries})
          (swap! state (fn [s]
                         (-> s
                             (update :durable merge (into {} (for [[k off len sha] entries]
                                                               [k (assoc (get-in s [:durable k]) :pack id :off off :len len :sha sha)])))
                             (assoc-in [:packs id] (.length out)))))
          (cache-put! id out)
          (delete-file! (str "packs/" p ".pack"))
          (swap! state update :packs dissoc p)
          (stat! :packs_repacked 1) (stat! :repacked_bytes (reduce + 0 (map #(nth % 2) entries)))))
      (doseq [p dead]
        (delete-file! (str "packs/" p ".pack"))
        (swap! state update :packs dissoc p)
        (stat! :packs_removed 1))
      (event! "compact" {:packs_before (:packs before) :packs_after (count (:packs @state))
                         :bytes_before (:pack_bytes before) :bytes_after (reduce + 0 (vals (:packs @state)))
                         :repacked (count repack) :removed (count dead)}))))

;; Longhorn engine v1.12.2 backupstore/lock.go: renew every 60s, expire
;; after 150s by FileTime. Only ignore the exact Go json.Marshal(FileLock)
;; wire format after 10 minutes. Unknown formats and timestamps block.
(def lock-grace-ms (* 10 60 1000))
(defn stale-valid-lock? [key {:keys [bytes t]} now]
  (and (integer? t) (pos? t) (< t (- now lock-grace-ms))
       (bytes? bytes)
       (when-let [[_ name] (re-matches #"\{\"Name\":\"(lock-[0-9a-f]{16})\",\"Type\":[12],\"Acquired\":(?:true|false)\}"
                                      (String. ^bytes bytes "UTF-8"))]
         (str/ends-with? key (str "/locks/" name ".lck")))))

(defn compaction-due? []
  (let [s @state now (now-ms)]
    (and (> (- now (:last-req s 0)) (:compact-idle-ms config))
         (nil? (:open s)) (empty? (:uploading s))
         (every? (fn [[k v]] (or (not (lock-key? k)) (stale-valid-lock? k v now))) (:meta s))
         (let [{:keys [dead repack]} (compaction-plan (:packs s) (:durable s) (:compact-ratio config))]
           (boolean (or (seq dead) (seq repack)))))))

;; ---------------------------------------------------------------------------
;; background loop

(defonce rclone-log-offset (atom 0))

(defn scan-rclone-log! []
  (let [f (io/file (:rclone-log config))]
    (when (.exists f)
      (let [len (.length f)]
        (when (< len @rclone-log-offset) (reset! rclone-log-offset 0))
        (when (> len @rclone-log-offset)
          (let [bs (read-range f @rclone-log-offset (int (min (- len @rclone-log-offset) (* 64 1024 1024))))]
            (swap! rclone-log-offset + (alength bs))
            (doseq [[k n] (count-rclone-lines (String. bs "UTF-8"))] (stat! k n))))
        (when (> (.length f) (* 64 1024 1024))
          (with-open [raf (RandomAccessFile. f "rw")] (.setLength raf 0))
          (reset! rclone-log-offset 0))))))

(defn snapshot-stats []
  (let [s @state]
    (merge @stats
           {:live_blocks (count (:durable s)) :live_block_bytes (reduce + 0 (map :len (vals (:durable s))))
            :pending_blocks (count (:pending s)) :packs (count (:packs s))
            :pack_bytes (reduce + 0 (vals (:packs s))) :meta (count (:meta s))
            :uploading (count (:uploading s)) :pdel (count (:pdel s))})))

(defn tick! [last-stats]
  (let [s @state]
    (when (and (:open s) (> (- (now-ms) @last-block-put) (:idle-ms config))) (seal!))
    (when (and (seq (:pdel s))
               (or (>= (count (:pdel s)) (:del-flush-n config))
                   (> (- (now-ms) (:last-del s 0)) (:del-flush-ms config))))
      (try (persist-deletes!) (catch Exception _ (log-line "PACK-WARN delete flush failed"))))
    (when (compaction-due?)
      (.acquire gate gate-permits)
      (try (when (compaction-due?) (compact!))
           (catch Exception _ (stat! :compaction_failures 1) (log-line "PACK-WARN compaction failed"))
           (finally (.release gate gate-permits))))
    (scan-rclone-log!)
    (let [cur (snapshot-stats)]
      (if (or (not= cur (:stats @last-stats)) (> (- (now-ms) (:t @last-stats 0)) (* 10 (:stats-ms config))))
        (when (> (- (now-ms) (:t @last-stats 0)) (min (:stats-ms config) 5000))
          (log-line (stats-line cur)) (reset! last-stats {:stats cur :t (now-ms)}))
        nil))))

;; ---------------------------------------------------------------------------
;; main

(defn wait-rc! []
  (loop [n 0]
    (let [ok (try (= 200 (:status (http/post (str (:rc config) "/rc/noop") {:body "{}" :headers {"Content-Type" "application/json"} :throw false})))
                  (catch Exception _ false))]
      (cond ok true
            (> n 120) (throw (ex-info "rclone rcd not ready" {}))
            :else (do (Thread/sleep 500) (recur (inc n)))))))

(defn start! [secret]
  (alter-var-root #'config assoc :secret secret)
  (doseq [d ["spool" "cache" "dl" "seg" "boot" "up"]]
    (let [dir (io/file (:work config) d)]
      (doseq [f (reverse (file-seq dir)) :when (not= f dir)] (.delete f))
      (.mkdirs dir)))
  (reset! uploader (Executors/newFixedThreadPool (int (:uploads config))))
  (reset! sealed-slots (Semaphore. (int (:max-sealed config)) true))
  (reset! stats {})
  (wait-rc!)
  (boot!)
  (let [stop (srv/run-server #'handler {:port (:port config) :thread 8 :max-body (* 64 1024 1024)})
        last-stats (atom {})
        bg (Executors/newSingleThreadScheduledExecutor)]
    (.scheduleWithFixedDelay bg ^Runnable (fn [] (try (tick! last-stats) (catch Throwable _ (log-line "PACK-WARN tick failed"))))
                             1000 1000 TimeUnit/MILLISECONDS)
    (event! "ready" {:port (:port config)})
    {:stop stop :bg bg}))

(defn -main []
  (let [secret (System/getenv "PACK_SECRET")]
    (when (str/blank? secret) (log-line "PACK-EVENT {\"ev\":\"fatal\",\"why\":\"no secret\"}") (System/exit 2))
    ;; rclone rcd runs beside us; if it dies the container restarts (§7.2-5).
    (let [rc (when-let [bin (System/getenv "PACK_RCLONE_BIN")]
               (proc/process [bin "rcd" "--rc-addr" "127.0.0.1:5572" "--rc-no-auth"
                              "--log-file" (:rclone-log config) "--log-level" "DEBUG"]
                             {:out :discard :err :discard}))]
      (start! secret)
      (if rc
        (do @rc (log-line "PACK-EVENT {\"ev\":\"fatal\",\"why\":\"rclone exited\"}") (System/exit 3))
        @(promise)))))

(when (= *file* (System/getProperty "babashka.file")) (-main))
