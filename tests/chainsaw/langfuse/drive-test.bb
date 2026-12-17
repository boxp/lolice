;; Run with only loopback available. No broker server, state or OAuth.
(load-file "argoproj/drive-broker/scripts/broker.clj")
(load-file "scripts/incident/langfuse-drive.clj")
(require '[drive-broker :as b] '[langfuse-drive :as d] '[cheshire.core :as json])
(def width 262144)
(def pipe? (= ["--pipe"] (vec *command-line-args*)))
(def data (if pipe? (.readNBytes System/in 262164) (byte-array (+ width 19))))
(assert (= 262163 (alength data)))
(when-not pipe?
  (.nextBytes (java.util.Random. 1) data)
  (System/arraycopy (.getBytes "LFSEAL01") 0 data 0 8))
(def file {:name "BOXP-1285.bin" :id "fixture_1" :size "262163" :trashed false :shared false
           :sha256Checksum (apply str (map #(format "%02x" (bit-and % 255)) (b/sha256 data)))})
(def session (str (:google-api b/config) "/synthetic"))
(doseq [fault (if pipe? [:ok] [:ok :redirect :offset :lost :id :shared :missing :hash :range :corrupt :raw])]
  (reset! b/writes {})
  (reset! b/uploads {})
  (let [calls (atom [])
        remote (java.io.ByteArrayOutputStream.)
        mock (fn [{:keys [method path url json headers body query]}]
               (swap! calls conj [method path url])
               (cond
                 (= path "/drive/v3/about") {:status 200 :body {:storageQuota {:limit "9000000000" :usage "1"}}}
                 (= path "/upload/drive/v3/files")
                 (do (assert (= :post method))
                     (assert (= {:name "BOXP-1285.bin" :mimeType "application/octet-stream"} json))
                     {:status (if (= fault :redirect) 307 200) :headers {"location" session}})
                 (= url session)
                 (do (assert (= :put method))
                     (.write remote body)
                     (case (.size remote)
                       262144 {:status 308 :headers {"range" (if (= fault :offset) "bytes=0-0" "bytes=0-262143")}}
                       262163 (if (= fault :lost) {:status 0}
                                  {:status 200 :raw (json/generate-string file)})))
                 (= path "/drive/v3/files/fixture_1")
                 (if (= "media" (:alt query))
                   (let [[a z] (case (get headers "Range") "bytes=0-262143" [0 262143] "bytes=262144-262162" [262144 262162])
                         piece (java.util.Arrays/copyOfRange (.toByteArray remote) a (inc z))]
                     (when (= fault :corrupt) (aset-byte piece 0 (byte 0)))
                     {:status 206 :raw piece :headers {"content-range" (if (= fault :range) "bad" (str "bytes " a "-" z "/262163"))}})
                   (do (assert (re-find #"shared" (:fields query)))
                       {:status 200 :body (case fault :id (assoc file :id "other") :shared (assoc file :shared true)
                                                :missing (dissoc file :shared) :hash (assoc file :sha256Checksum "bad") file)}))
                 :else (throw (ex-info "unexpected route" {}))))
        result (with-redefs [b/gapi mock b/config (assoc b/config :chunk-bytes width)]
                 (try
                   (let [readback (d/store! (if (= fault :raw) (byte-array 100) data))]
                     (let [received (readback)]
                       (when pipe? (.write System/out received))
                       (java.util.Arrays/equals data received)))
                   (catch Exception _ false)))]
    (assert (= result (= fault :ok)) (str fault))
    (assert (= (count @calls) (case fault :raw 0 :redirect 2 :offset 3 :lost 4 :range 6 (:corrupt :ok) 7 5)) (str fault @calls))
    (when-not pipe? (println "ok" fault))))
