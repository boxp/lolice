;; Run with only loopback available. No broker server, state or OAuth.
(load-file "argoproj/drive-broker/scripts/broker.clj")
(load-file "scripts/incident/langfuse-drive.clj")
(require '[drive-broker :as b] '[langfuse-drive :as d] '[cheshire.core :as json])
(def pipe? (= ["--pipe"] (vec *command-line-args*)))
(def width 262144)
(def data (if pipe? (.readNBytes System/in (inc (* 64 1024 1024))) (byte-array (+ width 19))))
(assert (<= 69 (alength data) (* 64 1024 1024)))
(when-not pipe?
  (.nextBytes (java.util.Random. 1) data)
  (System/arraycopy (.getBytes "LFSEAL01") 0 data 0 8))
(def file {:name "BOXP-1285.bin" :id "fixture_1" :size (str (alength data)) :trashed false :shared false
           :sha256Checksum (apply str (map #(format "%02x" (bit-and % 255)) (b/sha256 data)))})
(def session (str (:google-api b/config) "/synthetic"))
(doseq [fault (if pipe? [:ok] [:ok :redirect :offset :lost :id :shared :missing :hash :range :corrupt :raw :root-shared-missing :root-shared :root-trashed-missing :root-trashed :root-type :root-status :quota-limit-missing :quota-usage-missing :quota-invalid :quota-negative :quota-overused :quota-short :quota-reserved :quota-exact])]
  (reset! b/writes {})
  (reset! b/uploads (if (= fault :quota-reserved) {"reserved" {:size 1000 :touched (b/now-ms)}} {}))
  (let [calls (atom [])
        remote (java.io.ByteArrayOutputStream.)
        stored (delay (.toByteArray remote))
        mock (fn [{:keys [method path url json headers body query]}]
               (swap! calls conj [method path url])
               (cond
                 (= path "/drive/v3/files/root")
                 {:status (if (= fault :root-status) 500 200)
                  :body (case fault
                          :root-shared-missing {:mimeType "application/vnd.google-apps.folder" :trashed false}
                          :root-shared {:mimeType "application/vnd.google-apps.folder" :trashed false :shared true}
                          :root-trashed-missing {:mimeType "application/vnd.google-apps.folder" :shared false}
                          :root-trashed {:mimeType "application/vnd.google-apps.folder" :trashed true :shared false}
                          :root-type {:mimeType "application/octet-stream" :trashed false :shared false}
                          {:mimeType "application/vnd.google-apps.folder" :trashed false :shared false})}
                 (= path "/drive/v3/about")
                 {:status 200 :body {:storageQuota
                   (case fault
                     :quota-limit-missing {:usage "1"}
                     :quota-usage-missing {:limit "9000000000"}
                     :quota-invalid {:limit "no" :usage "1"}
                     :quota-negative {:limit "9000000000" :usage "-1"}
                     :quota-overused {:limit "1" :usage "2"}
                     :quota-short {:limit (str (+ (:quota-reserve-bytes b/config) (alength data))) :usage "1"}
                     :quota-reserved {:limit (str (+ (:quota-reserve-bytes b/config) (alength data) 1)) :usage "1"}
                     :quota-exact {:limit (str (+ (:quota-reserve-bytes b/config) (alength data) 1)) :usage "1"}
                     {:limit "9000000000" :usage "1"})}}
                 (= path "/upload/drive/v3/files")
                 (do (assert (= :post method))
                     (assert (= {:name "BOXP-1285.bin" :mimeType "application/octet-stream"} json))
                     {:status (if (= fault :redirect) 307 200) :headers {"location" session}})
                 (= url session)
                 (do (assert (= :put method))
                     (.write remote body)
                     (if (< (.size remote) (alength data))
                       {:status 308 :headers {"range" (if (= fault :offset) "bytes=0-0" (str "bytes=0-" (dec (.size remote))))}}
                       (if (= fault :lost) {:status 0} {:status 200 :raw (json/generate-string file)})))
                 (= path "/drive/v3/files/fixture_1")
                 (if (= "media" (:alt query))
                   (let [[_ a z] (re-matches #"bytes=(\d+)-(\d+)" (get headers "Range"))
                         a (parse-long a) z (parse-long z)
                         piece (java.util.Arrays/copyOfRange @stored a (inc z))]
                     (when (= fault :corrupt) (aset-byte piece 0 (byte 0)))
                     {:status 206 :raw piece :headers {"content-range" (if (= fault :range) "bad" (str "bytes " a "-" z "/" (alength data)))}})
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
    (assert (= result (contains? #{:ok :quota-exact} fault)) (str fault))
    (when (and (not pipe?) (contains? #{:raw :redirect :offset :lost :id :shared :missing :hash :range :corrupt :ok} fault))
      (assert (= (count @calls)
                 (case fault :raw 0 :redirect 4 :offset 5 :lost 6 :range 8 (:corrupt :ok) 9 7))
              (str fault @calls)))
    (when (or (= fault :raw) (re-find #"^(root|quota)-" (name fault)))
      (assert (= (if (= fault :quota-exact) 1 0)
                 (count (filter #(= [:post "/upload/drive/v3/files" nil] %) @calls))) (str fault @calls)))
    (when-not pipe? (println "ok" fault))))
