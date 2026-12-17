;; Synthetic rehearsal only. Loaded after broker.clj, never registered as a route.
(ns langfuse-drive
  (:require [drive-broker :as b] [cheshire.core :as json])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.util Arrays)))

(defn- check! [ok]
  (when-not ok (throw (ex-info "transfer rejected" {}))))

(defn- response [r]
  (check! (= 200 (:status r)))
  (json/parse-string (:body r) true))

(defn- digest [bs]
  (apply str (map #(format "%02x" (bit-and % 255)) (b/sha256 bs))))

(defn- fetch! [id size width sha]
  (let [out (ByteArrayOutputStream. size)]
    (doseq [a (range 0 size width)]
      (let [z (dec (min size (+ a width)))
            r (b/h-download {:headers {"range" (str "bytes=" a "-" z)}} id)]
        (check! (and (= 206 (:status r))
                     (= (str "bytes " a "-" z "/" size) (get-in r [:headers "Content-Range"]))
                     (= (inc (- z a)) (alength (:body r)))))
        (.write out (:body r))))
    (let [bs (.toByteArray out)]
      (check! (= sha (digest bs)))
      bs)))

(defn- quota-number [v]
  (when (and (string? v) (re-matches #"[0-9]+" v))
    (parse-long v)))

(defn- check-root! []
  (let [root (b/gapi {:path "/drive/v3/files/root"
                      :query {:fields "mimeType,shared,trashed"}
                      :timeout (:transfer-timeout-ms b/config)})
        folder (:body root)]
    (check! (and (= 200 (:status root))
                 (= "application/vnd.google-apps.folder" (:mimeType folder))
                 (false? (:shared folder)) (false? (:trashed folder))))))

(defn- check-quota! [size q]
  (let [limit (quota-number (get-in q [:body :storageQuota :limit]))
        usage (quota-number (get-in q [:body :storageQuota :usage]))
        reserved (b/reserved-bytes)
        margin (:quota-reserve-bytes b/config)]
    (check! (and (= 200 (:status q)) (some? limit) (some? usage)
                 (<= 0 usage limit) (integer? reserved) (<= 0 reserved)
                 (integer? margin) (<= 0 margin)
                 (<= (+' usage reserved margin size) limit)))))

;; Process-local test harness only. Never rebind Vars in the running broker.
;; Check both the preflight response and the broker's own last quota read.
(defn- start! [size request client]
  (let [call b/gapi
        quota {:path "/drive/v3/about" :query {:fields "storageQuota"}}
        checked (fn [req]
                  (if (= (:path req) (:path quota))
                    (let [r (call (assoc req :timeout (:transfer-timeout-ms b/config)))]
                      (check-quota! size r)
                      r)
                    (call req)))]
    (locking b/upload-start-lock
      (check-root!)
      (checked quota)
      (with-redefs [b/gapi checked]
        (response (b/h-upload-start {:body (ByteArrayInputStream. (.getBytes request))} client))))))

(defn store!
  "Only for authenticated manager output. Return a local readback function, never accept a caller-supplied ID."
  [bs]
  (check! (and (bytes? bs) (< 68 (alength bs) (inc (* 64 1024 1024)))
               (Arrays/equals (.getBytes "LFSEAL01") (Arrays/copyOf bs 8))))
  (let [size (alength bs)
        sha (digest bs)
        client "boxp-1285"
        filename "BOXP-1285.bin"
        request (json/generate-string {:name filename :size size :mimeType "application/octet-stream"})
        start (start! size request client)
        uid (:uploadId start)
        width (:chunkBytes start)]
    (check! (and (string? uid) (seq uid) (= 0 (:offset start)) (= size (:size start))
                 (= width (:chunk-bytes b/config)) (pos-int? width)))
    (loop [a 0]
      (let [end (min size (+ a width))
            r (response (b/h-upload-chunk
                         {:headers {"content-range" (str "bytes " a "-" (dec end) "/" size)}
                          :body (ByteArrayInputStream. bs a (- end a))} client uid))]
        (check! (and (= uid (:uploadId r)) (= size (:size r)) (= end (:offset r))
                     (= (= end size) (:complete r))))
        (if (< end size)
          (recur end)
          (let [id (get-in r [:file :id])]
            (check! (and (string? id) (re-matches b/file-id-re id)))
            (let [meta (b/gapi {:path (str "/drive/v3/files/" id)
                                :query {:fields "id,name,size,shared,trashed,sha256Checksum"}
                                :timeout (:transfer-timeout-ms b/config)})
                  expected {:id id :name filename :size (str size) :shared false :trashed false :sha256Checksum sha}]
              (check! (and (= 200 (:status meta)) (= expected (select-keys (:body meta) (keys expected)))))
              (fn [] (fetch! id size width sha)))))))))
