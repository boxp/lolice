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
        start (response (b/h-upload-start {:body (ByteArrayInputStream. (.getBytes request))} client))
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
