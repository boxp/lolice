#!/usr/bin/env bb
;; BOXP-1091 案D: pack-s3 adapter (argoproj/longhorn-gdrive-test/pack/pack-s3.clj), one
;; operation at a time. Expected values come from Obsidian
;; Projects/longhorn-gdrive-test/spec.md §7.2 (examples) and, for SigV4, from the AWS
;; documentation examples (not from the implementation). Interleavings and crashes are the
;; TLA+ model's job (pack-s3-tla/); the real Longhorn code path is pack-s3-e2e/.
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(load-file "argoproj/longhorn-gdrive-test/pack/pack-s3.clj")
(alias 'ps 'pack-s3)

(def vol "backupstore/volumes/3f/a1/boxp1091-d1-src/")
(def c1 (apply str (repeat 64 "a")))
(def c2 (apply str (repeat 64 "b")))
(def k1 (str vol "blocks/aa/aa/" c1 ".blk"))
(def k2 (str vol "blocks/bb/bb/" c2 ".blk"))

(deftest key-kinds
  (is (ps/block-key? k1))
  (is (= k1 (ps/block-key vol c1)))
  (is (not (ps/block-key? (str vol "volume.cfg"))))
  (is (not (ps/block-key? (str vol "blocks/aa/aa/short.blk"))))
  (is (ps/cfg-key? (str vol "backups/backup_backup-123.cfg")))
  (is (not (ps/cfg-key? (str vol "volume.cfg"))))
  (is (ps/lock-key? (str vol "locks/lock-abc.lck"))))

(deftest final-cfg
  (testing "§7.2-3: the in-progress cfg (empty CreatedTime) has no gate"
    (is (nil? (ps/final-cfg-blocks (str vol "backups/backup_x.cfg")
                                   (json/generate-string {"Name" "x" "CreatedTime" ""})))))
  (testing "the final cfg names every referenced block (duplicates once)"
    (is (= [k1 k2]
           (ps/final-cfg-blocks (str vol "backups/backup_x.cfg")
                                (json/generate-string {"CreatedTime" "2026-12-06T00:00:00Z"
                                                       "Blocks" [{"Offset" 0 "BlockChecksum" c1}
                                                                 {"Offset" 2097152 "BlockChecksum" c2}
                                                                 {"Offset" 4194304 "BlockChecksum" c1}]}))))))

(deftest rebuild-and-deletes
  (let [seg1 {"seq" 1 "pack" "p1" "add" [[k1 0 10 "s1"] [k2 10 20 "s2"]]}
        seg2 {"seq" 2 "del" [[k1 "p1"]]}
        seg3 {"seq" 3 "pack" "p2" "add" [[k1 0 10 "s1"]]}
        stale-del {"seq" 4 "del" [[k1 "p1"]]}]
    (testing "§7.2-5: segments are applied in seq order (whatever order they are listed in)"
      (is (= {k2 {:pack "p1" :off 10 :len 20 :sha "s2"}} (ps/rebuild [seg2 seg1]))))
    (testing "§7.2-4 example: a delete record of an older pack does not remove the block that moved on"
      (is (= "p2" (get-in (ps/rebuild [seg1 seg2 seg3 stale-del]) [k1 :pack]))))
    (testing "missing blocks for the commit gate"
      (is (= [k1] (ps/missing-blocks (ps/rebuild [seg1 seg2]) [k1 k2]))))))

(deftest boot-cleanup-and-compaction
  (let [index {k1 {:pack "p1" :len 10} k2 {:pack "p2" :len 30}}
        segs [{"seq" 1 "pack" "p1" "add" [[k1 0 10 "s"]]} {"seq" 2 "pack" "p2" "add" [[k2 0 30 "s"]]}
              {"seq" 3 "pack" "p3" "add" [[k1 0 10 "s"]]}]]
    (testing "§7.2-5: a pack without idx and a pack without a live block are removed at boot"
      (is (= ["p3" "p9"] (ps/boot-cleanup ["p1" "p2" "p3" "p9"] segs index))))
    (testing "§7.2-6: live ratio < 50% -> repack; no live block -> remove"
      (is (= {:dead ["p3"] :repack ["p1"]}
             (ps/compaction-plan {"p1" 100 "p2" 40 "p3" 50} index 0.5))))))

(deftest empty-store
  (testing "§7.2-5: idx segments are dropped only when nothing is live and no pack or meta exists"
    (is (ps/empty-store? {} {} {}))
    (is (not (ps/empty-store? {} {"p1" 10} {})))
    (is (not (ps/empty-store? {} {} {"backupstore/volumes/x/volume.cfg" {}})))
    (is (not (ps/empty-store? {k1 {:pack "p1"}} {} {})))))

(deftest listing
  (let [objs {(str vol "volume.cfg") {:size 1 :t 0 :etag "e"}
              k1 {:size 10 :t 0 :etag "e"} k2 {:size 20 :t 0 :etag "e"}
              (str vol "backups/backup_x.cfg") {:size 2 :t 0 :etag "e"}}]
    (testing "delimiter / gives directories as common prefixes"
      (let [r (ps/list-objects objs vol "/")]
        (is (= [(str vol "volume.cfg")] (map :key (:contents r))))
        (is (= #{(str vol "backups/") (str vol "blocks/")} (set (:prefixes r))))))
    (testing "empty delimiter lists everything under the prefix (Longhorn's DeleteObjects)"
      (is (= 2 (count (:contents (ps/list-objects objs (str vol "blocks/") ""))))))
    (testing "the XML carries keys and prefixes"
      (let [x (ps/list-xml "boxp1091" vol "/" (ps/list-objects objs vol "/"))]
        (is (str/includes? x "<Key>backupstore/volumes/3f/a1/boxp1091-d1-src/volume.cfg</Key>"))
        (is (str/includes? x "<Prefix>backupstore/volumes/3f/a1/boxp1091-d1-src/blocks/</Prefix>"))
        (is (str/includes? x "<IsTruncated>false</IsTruncated>"))))))

;; AWS SigV4 documentation, "Signature Calculations for the Authorization Header":
;; example GET Object and GET Bucket (List Objects).
(def aws-secret "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY")
(def empty-sha "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
(def doc-now 1369353600000) ; 2013-05-24T00:00:00Z

(defn doc-req [path query extra sig signed]
  {:method "GET" :path path :query query
   :headers (merge {"host" "examplebucket.s3.amazonaws.com" "x-amz-date" "20130524T000000Z"
                    "x-amz-content-sha256" empty-sha
                    "authorization" (str "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request,SignedHeaders=" signed ",Signature=" sig)}
                   extra)})

(def doc-key {:access-key "AKIAIOSFODNN7EXAMPLE" :secret aws-secret :region "us-east-1"})

(deftest sigv4
  (testing "AWS example: GET /test.txt with Range"
    (is (nil? (ps/verify-auth doc-key (doc-req "/test.txt" nil {"range" "bytes=0-9"}
                                               "f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41"
                                               "host;range;x-amz-content-sha256;x-amz-date")
                              doc-now))))
  (testing "AWS example: GET /?max-keys=2&prefix=J (query canonicalisation)"
    (is (nil? (ps/verify-auth doc-key (doc-req "/" "max-keys=2&prefix=J" {}
                                               "34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7"
                                               "host;x-amz-content-sha256;x-amz-date")
                              doc-now))))
  (testing "§7.2 example: wrong signature / wrong key / old date -> refused"
    (let [r (doc-req "/test.txt" nil {"range" "bytes=0-9"} (apply str (repeat 64 "0"))
                     "host;range;x-amz-content-sha256;x-amz-date")]
      (is (= :bad-signature (ps/verify-auth doc-key r doc-now)))
      (is (= :bad-key (ps/verify-auth (assoc doc-key :access-key "boxp1091") r doc-now)))
      (is (= :skew (ps/verify-auth doc-key r (+ doc-now (* 16 60 1000)))))
      (is (= :no-auth (ps/verify-auth doc-key (update r :headers dissoc "authorization") doc-now)))))
  (testing "payload hash"
    (is (ps/payload-ok? {"x-amz-content-sha256" empty-sha} (byte-array 0)))
    (is (not (ps/payload-ok? {"x-amz-content-sha256" empty-sha} (.getBytes "x"))))
    (is (ps/payload-ok? {"x-amz-content-sha256" "UNSIGNED-PAYLOAD"} (.getBytes "x")))
    (is (not (ps/payload-ok? {"x-amz-content-sha256" "STREAMING-AWS4-HMAC-SHA256-PAYLOAD"} (.getBytes "x"))))))

(deftest commit-gate
  (let [written (atom [])
        cfg-key (str vol "backups/backup_x.cfg")
        final (.getBytes (json/generate-string {"CreatedTime" "2026-12-06T00:00:00Z"
                                                "Blocks" [{"Offset" 0 "BlockChecksum" c1}
                                                          {"Offset" 2097152 "BlockChecksum" c2}]}))
        in-progress (.getBytes (json/generate-string {"Name" "x" "CreatedTime" ""}))]
    (with-redefs [ps/flush-all! (fn [] nil)
                  ps/put-meta! (fn [k _] (swap! written conj k))
                  ps/event! (fn [& _] nil)]
      (testing "§7.2 example: a final cfg with a block that is not durable -> 500, not written"
        (reset! ps/state {:durable {k1 {:pack "p1"}} :meta {}})
        (is (= 500 (:status (ps/handle-put cfg-key final))))
        (is (= [] @written)))
      (testing "all blocks durable -> written, 200"
        (reset! ps/state {:durable {k1 {:pack "p1"} k2 {:pack "p2"}} :meta {}})
        (is (= 200 (:status (ps/handle-put cfg-key final))))
        (is (= [cfg-key] @written)))
      (testing "a pending (not durable) block does not pass the gate"
        (reset! written [])
        (reset! ps/state {:durable {k1 {:pack "p1"}} :pending {k2 {:pack "open"}} :meta {}})
        (is (= 500 (:status (ps/handle-put cfg-key final)))))
      (testing "the in-progress cfg is written without the gate"
        (reset! written [])
        (reset! ps/state {:durable {} :meta {}})
        (is (= 200 (:status (ps/handle-put cfg-key in-progress))))
        (is (= [cfg-key] @written))))))

(deftest rclone-log-counts
  (is (= {:http403 1 :http429 2 :http5xx 1 :retries 3}
         (ps/count-rclone-lines (str "pacer: low level retry 1/10 (error googleapi: Error 429: x)\n"
                                     "pacer: low level retry 2/10 (error googleapi: Error 429: x)\n"
                                     "pacer: low level retry 1/10 (error googleapi: Error 403: rateLimitExceeded)\n"
                                     "googleapi: Error 503: backend\n")))))

(deftest manifests
  (let [docs (->> (str/split (slurp "argoproj/longhorn-gdrive-test/pack/deployment.yaml") #"(?m)^---\s*$")
                  (map clj-yaml.core/parse-string) (remove nil?))
        by-kind (group-by :kind docs)]
    (testing "§7.1-2: the adapter has no ServiceAccount token and only the Drive/S3-key Secrets"
      (let [spec (get-in (first (by-kind "Deployment")) [:spec :template :spec])]
        (is (false? (:automountServiceAccountToken spec)))
        (is (= #{"rclone-drive-client" "rclone-drive-token" "rclone-relay-key"}
               (set (for [c (:containers spec) e (:env c) :let [n (get-in e [:valueFrom :secretKeyRef :name])] :when n] n))))
        (is (some #(= "gd:boxp891-longhorn-test/boxp1091-pack" (:value %))
                  (mapcat :env (:containers spec))))))
    (testing "§7.1-2: receive only from longhorn-system on 8080; send only DNS and public 443"
      (let [np (first (by-kind "NetworkPolicy"))]
        (is (= [8080] (vec (get-in (first (get-in np [:spec :ingress])) [:destination :ports]))))
        (is (= "kubernetes.io/metadata.name == 'longhorn-system'"
               (get-in (first (get-in np [:spec :ingress])) [:source :namespaceSelector])))
        (is (= 1 (count (:ingress (:spec np)))))
        (is (every? #(contains? #{[53] [443]} (get-in % [:destination :ports])) (:egress (:spec np))))))))

(deftest compaction-lock-rules
  (let [key (str vol "locks/lock-0123456789abcdef.lck")
        body (fn [m] (.getBytes (json/generate-string m) "UTF-8"))
        valid {"Name" "lock-0123456789abcdef" "Type" 2 "Acquired" false}
        now 2000000
        base {:packs {"p" 100} :durable {} :pending {} :open nil :uploading {} :last-req 0}]
    (with-redefs [ps/now-ms (constantly now)]
      (doseq [[m t expected] [[valid (- now 601000) true]
                              [(assoc valid "Type" 1 "Acquired" true) (- now 600001) true]
                              [valid 0 false]
                              [valid -1 false]
                              [valid (- now 600000) false]
                              [valid (+ now 1) false]
                              [valid nil false]
                              [(assoc valid "Name" "wrong") (- now 601000) false]
                              [(assoc valid "Type" 3) (- now 601000) false]
                              [(assoc valid "Acquired" "false") (- now 601000) false]]]
        (reset! ps/state (assoc base :meta {key {:bytes (body m) :t t}}))
        (is (= expected (ps/compaction-due?)) (str m " at " t)))
      (reset! ps/state (assoc base :meta {key {:bytes (body valid) :t (- now 601000)}
                                         (str vol "other/locks/ignored") {}}))
      (is (ps/compaction-due?))
      (swap! ps/state assoc-in [:meta (str "backupstore/volumes/aa/bb/other/locks/lock-0123456789abcdef.lck")]
             {:bytes (body valid) :t (- now 1000)})
      (is (false? (ps/compaction-due?)))
      (doseq [bad [(str (json/generate-string valid) "junk")
                   (str "{\"Type\":0," (subs (json/generate-string valid) 1))
                   (json/generate-string (assoc valid "Unknown" true))]]
        (reset! ps/state (assoc base :meta {key {:bytes (.getBytes bad) :t 1}}))
        (is (false? (ps/compaction-due?))))
      (doseq [guard [{:last-req (- now 30000)} {:open {}} {:uploading {"p" {}}}]]
        (reset! ps/state (merge base guard))
        (is (not (ps/compaction-due?))))
      (reset! ps/state (assoc base :meta {key {:bytes (.getBytes "not json") :t (- now 601000)}}))
      (is (false? (ps/compaction-due?))))))

(deftest compaction-only-one-candidate
  (let [deleted (atom [])]
    (reset! ps/state {:packs {"a" 100 "b" 100} :durable {k1 {:pack "b" :len 1}} :pdel []})
    (with-redefs [ps/persist-deletes! (fn [] nil)
                  ps/delete-file! #(swap! deleted conj %)
                  ps/event! (fn [& _])]
      (ps/compact!)
      (is (= ["packs/a.pack"] @deleted))
      (is (= {"b" 100} (:packs @ps/state))))))

(deftest compaction-preserves-referenced-block
  (let [root (java.nio.file.Files/createTempDirectory
               (.toPath (clojure.java.io/file (or (System/getenv "RUN_WORKSPACE") (System/getProperty "java.io.tmpdir"))))
               "pack-replay-" (make-array java.nio.file.attribute.FileAttribute 0))
        dir (.toFile root) src (clojure.java.io/file dir "old.pack")
        content (.getBytes "referenced-block" "UTF-8")
        sha (ps/sha256-hex content) events (atom []) segments (atom [])
        files (atom {"old" src})]
    (try
      (clojure.java.io/copy content src)
      (reset! ps/state {:packs {"old" 100} :durable {k1 {:pack "old" :off 0 :len (alength content) :sha sha}}
                        :pdel [[k2 "old"]]})
      (with-redefs [ps/work-file (fn [& parts] (let [f (apply clojure.java.io/file dir parts)]
                                                  (clojure.java.io/make-parents f) f))
                    ps/ensure-cached! #(get @files %)
                    ps/put-file! (fn [_ _] (swap! events conj :pack))
                    ps/write-segment! (fn [segment] (swap! events conj (if (get segment "del") :delete-index :index))
                                        (swap! segments conj segment))
                    ps/cache-put! (fn [id f] (swap! files assoc id f))
                    ps/delete-file! (fn [_] (swap! events conj :old-delete))
                    ps/event! (fn [& _])]
        (ps/compact!)
        (is (= [:delete-index :pack :index :old-delete] @events))
        (is (= (seq content) (seq (ps/read-block k1))))
        (let [replayed (ps/rebuild (map-indexed #(assoc %2 "seq" (inc %1))
                                                (concat [{"pack" "old" "add" [[k1 0 (alength content) sha]]}]
                                                        @segments)))]
          (is (= (get-in @ps/state [:durable k1 :pack]) (get-in replayed [k1 :pack])))))
      (finally (doseq [f (reverse (file-seq dir))] (.delete f))))))

(deftest updated-lock-stops-after-precheck
  (let [key (str vol "locks/lock-0123456789abcdef.lck")
        bs (.getBytes (json/generate-string {"Name" "lock-0123456789abcdef" "Type" 1 "Acquired" true}))
        now 2000000 calls (atom 0) compacted (atom 0) due ps/compaction-due?]
    (reset! ps/state {:packs {"p" 100} :durable {} :pending {} :open nil :uploading {}
                      :last-req 0 :pdel [] :meta {key {:bytes bs :t (- now 601000)}}})
    (with-redefs [ps/now-ms (constantly now)
                  ps/compaction-due? (fn [] (let [result (due)]
                                              (when (= 1 (swap! calls inc))
                                                (swap! ps/state assoc-in [:meta key :t] now))
                                              result))
                  ps/compact! #(swap! compacted inc)
                  ps/scan-rclone-log! (fn []) ps/snapshot-stats (fn [] {})]
      (ps/tick! (atom {:t now :stats {}}))
      (is (= 2 @calls))
      (is (zero? @compacted)))))

(deftest exclusive-rechecks-and-releases
  (let [calls (atom 0) compacted (atom 0)
        sem (java.util.concurrent.Semaphore. ps/gate-permits true)]
    (reset! ps/state {:open nil :pdel []})
    (with-redefs [ps/gate sem
                  ps/compaction-due? #(= 1 (swap! calls inc))
                  ps/compact! #(swap! compacted inc)
                  ps/scan-rclone-log! (fn [])
                  ps/snapshot-stats (fn [] {})]
      (ps/tick! (atom {:t (System/currentTimeMillis) :stats {}}))
      (is (= 2 @calls))
      (is (zero? @compacted))
      (is (= ps/gate-permits (.availablePermits sem))))
    (with-redefs [ps/gate sem ps/compaction-due? (constantly true)
                  ps/compact! #(throw (ex-info "failure" {}))
                  ps/scan-rclone-log! (fn []) ps/snapshot-stats (fn [] {})]
      (ps/tick! (atom {:t (System/currentTimeMillis) :stats {}}))
      (is (= ps/gate-permits (.availablePermits sem))))))

(deftest fair-request-before-next-compaction
  (let [order (atom []) entered (promise) proceed (promise)
        tick #(ps/tick! (atom {:t (ps/now-ms) :stats {}}))]
    (is (.isFair ps/gate))
    (reset! ps/state {:packs {"a" 100 "b" 100} :durable {} :pdel []})
    (with-redefs [ps/delete-file! (fn [_]
                                    (swap! order conj :compact)
                                    (deliver entered true)
                                    (deref proceed 5000 false))
                  ps/event! (fn [& _]) ps/scan-rclone-log! (fn [])
                  ps/snapshot-stats (constantly {})]
      (let [background (future (tick) (tick))]
        (is (true? (deref entered 2000 false)))
        (let [request (future (ps/with-request (swap! order conj :request)))]
          (try
            (loop [n 1000]
              (when (and (pos? n) (not (.hasQueuedThreads ps/gate)))
                (Thread/sleep 1) (recur (dec n))))
            (is (.hasQueuedThreads ps/gate))
            (finally (deliver proceed true)))
          (is (not= :timeout (deref request 3000 :timeout)))
          (is (not= :timeout (deref background 3000 :timeout)))
          (is (= [:compact :request :compact] @order)))))))

;; ---------------------------------------------------------------------------
;; §7.2-9 (BOXP-1361): LIST reads only the prefix range; the answer must not change.

(defn legacy-all-objects
  "The object map as LIST built it before BOXP-1361 (lolice c47a0803), kept as the reference."
  [s]
  (let [blocks (merge (:durable s) (:pending s))]
    (merge (into {} (for [[k loc] blocks] [k {:size (:len loc) :t (:t loc) :etag (subs (:sha loc) 0 32)}]))
           (into {} (for [[k m] (:meta s)] [k {:size (alength ^bytes (:bytes m)) :t (:t m) :etag (:etag m)}])))))

(defn legacy-list [s prefix delim]
  (ps/list-xml "boxp1091" prefix delim (ps/list-objects (legacy-all-objects s) prefix delim)))

(defn http-list
  "The body the S3 handler returns for ListObjectsV2 (signature check aside)."
  [prefix delim]
  (with-redefs [ps/verify-auth (constantly nil) ps/payload-ok? (constantly true)]
    (let [r (ps/handle {:request-method :get :uri "/boxp1091" :headers {}
                        :query-string (str "list-type=2&prefix=" (ps/uri-encode prefix true)
                                           "&delimiter=" (ps/uri-encode delim true))})]
      (is (= 200 (:status r)))
      (:body r))))

(defn loc [pack n] {:pack pack :off 0 :len n :sha (ps/sha256-hex (str n)) :t (* 1000 n)})
(defn block-of [v h] (str v "blocks/" (subs h 0 2) "/" (subs h 2 4) "/" h ".blk"))

(deftest listing-example
  (testing "§7.2-9 example: durable and pending blocks both give common prefixes"
    (let [h #(str % (apply str (repeat 60 "0")))
          b (str vol "blocks/")]
      (reset! ps/state {:durable (ps/block-index {(block-of vol (h "aaaa")) (loc "p" 1) (block-of vol (h "abab")) (loc "p" 2)})
                        :pending {(block-of vol (h "abcd")) (loc "q" 3)} :meta {}})
      (let [x (http-list (str b "ab/") "/")]
        (is (= [(str b "ab/ab/") (str b "ab/cd/")]
               (map second (re-seq #"<CommonPrefixes><Prefix>([^<]+)</Prefix>" x))))
        (is (str/includes? x "<KeyCount>2</KeyCount>")))
      (is (str/includes? (http-list (str b "ff/") "/") "<KeyCount>0</KeyCount>"))
      (is (str/includes? (http-list "" "") "<KeyCount>3</KeyCount>")))))

(deftest listing-same-bytes-as-before
  (let [rnd (java.util.Random. 1361)
        pick #(nth % (.nextInt rnd (count %)))
        ;; vol-1 / vol-10 / vol-1.: neighbours in key order whose names share a prefix
        vols ["backupstore/volumes/3f/a1/vol-1/" "backupstore/volumes/3f/a1/vol-10/"
              "backupstore/volumes/3f/a1/vol-1./" "backupstore/volumes/40/00/v&<x>/"]
        ;; few directories, so ranges have neighbours; 0/f and 9/a are the edges
        hashes (vec (for [a ["00" "0f" "9f" "a0" "ff"] b ["00" "9a" "ff"] _ (range 3)]
                      (str a b (apply str (repeatedly 60 #(pick "0123456789abcdef"))))))
        keys (vec (for [v vols h hashes] (block-of v h)))
        odd ["b\uffffc" "b\uffffd" "b\uffff" "c/" "c//" "c0"]
        metas (vec (concat (mapcat (fn [v] [(str v "volume.cfg") (str v "backups/backup_a.cfg")
                                            (str v "locks/lock-0123456789abcdef.lck") (str v "blocks/00/note")]) vols)
                           ["\uffffz" "a" "b\uffffc" "b\uffffd" "backupstore/volumes/3f/\ud83d\ude00/x" "backupstore/volumes/3f/\uff5e/x"
                            (first keys)]))
        random-map (fn [ks p f] (into {} (for [k ks :when (< (.nextDouble rnd) p)] [k (f)])))
        prefixes (distinct (concat ["" "b" "c" "c/" "backupstore/volumes/" "backupstore/volumes/3f/" "zzz" "\uffff" "backupstore/volumes/3f/\ud83d\ude00"]
                                   vols (map #(subs % 0 (dec (count %))) vols)
                                   (map #(str % "blocks/") vols)
                                   (mapcat (fn [v] (for [a ["00" "0f" "a0" "ff" "77"]] (str v "blocks/" a "/"))) vols)
                                   (mapcat (fn [v] (for [a ["00" "ff"] b ["00" "9a" "ff"]] (str v "blocks/" a "/" b "/"))) vols)
                                   (take 6 keys) (map #(str % "x") (take 3 keys))))
        compared (atom 0)]
    (doseq [round (range 12)]
      (let [density (pick [0.0 0.1 0.5 1.0])
            s {:durable (random-map (concat keys odd) density #(loc "p" (inc (.nextInt rnd 5000))))
               :pending (random-map keys (/ density 4) #(loc "q" (inc (.nextInt rnd 5000))))
               :meta (random-map metas 0.7 #(let [n (.nextInt rnd 50)] {:bytes (byte-array n) :t (* 7 n) :etag (str "e" n)}))}]
        (reset! ps/state (update s :durable ps/block-index))
        (doseq [p prefixes d ["" "/" "ff" "\uffff"]]
          (swap! compared inc)
          (let [expected (legacy-list s p d)]
            (when-not (= expected (http-list p d))
              (is false (str "round " round " prefix " (pr-str p) " delimiter " (pr-str d))))))))
    (is (< 2000 @compared))))

(deftest listing-stays-same-through-operations
  (testing "§7.2-9: PUT, pack upload (ok and failed), DELETE, compaction and boot keep the index in key order"
    (let [dir (.toFile (java.nio.file.Files/createTempDirectory "pack-list-" (make-array java.nio.file.attribute.FileAttribute 0)))
          remote (atom {}) fail? (atom false)
          read-all #(java.nio.file.Files/readAllBytes (.toPath ^java.io.File %))
          key-at #(block-of vol (ps/sha256-hex (str "block" %)))
          check (fn [step n]
                  (is (sorted? (:durable @ps/state)) step)
                  (is (= n (count (:durable @ps/state))) step)
                  (doseq [p ["" vol (str vol "blocks/") (subs (key-at 1) 0 (+ (count vol) 10)) (key-at 1)] d ["" "/"]]
                    (is (= (legacy-list @ps/state p d) (http-list p d)) (str step " " p " " d))))
          upload! (fn [] (.acquire ^java.util.concurrent.Semaphore @ps/sealed-slots)
                    (let [{:keys [id file size]} (:open @ps/state)]
                      (swap! ps/state #(-> % (assoc :open nil) (assoc-in [:uploading id] {:file file :size size})))
                      (ps/upload-pack! id)))]
      (try
        (with-redefs [ps/work-file (fn [& parts] (let [f (apply clojure.java.io/file dir parts)] (clojure.java.io/make-parents f) f))
                      ps/put-file! (fn [f path] (if @fail? (throw (ex-info "drive" {})) (swap! remote assoc path (read-all f))))
                      ps/get-file! (fn [path dst] (clojure.java.io/copy (get @remote path) dst))
                      ps/delete-file! (fn [path] (swap! remote dissoc path))
                      ps/list-files (fn [_] (for [[p bs] @remote]
                                              {"Path" p "Name" (last (str/split p #"/")) "Size" (alength ^bytes bs) "ModTime" "2026-12-24T00:00:00Z"}))
                      ps/event! (fn [& _]) ps/log-line (fn [& _])]
          (reset! ps/sealed-slots (java.util.concurrent.Semaphore. 4 true))
          (reset! ps/cache {:order [] :downloads {}})
          (ps/boot!)
          (check "empty boot" 0)
          (doseq [i (range 20)] (ps/put-block! (key-at i) (.getBytes (str "block" i))))
          (check "pending" 0)
          (upload!)
          (check "uploaded" 20)
          (reset! fail? true)
          (ps/put-block! (key-at 99) (.getBytes "block99"))
          (upload!)
          (check "failed upload" 20)
          (reset! fail? false)
          (doseq [i (range 15)] (ps/delete-block! (key-at i)))
          (check "deleted" 5)
          (let [before (http-list "" "")]
            (ps/compact!)
            (check "compacted" 5)
            (is (= before (http-list "" "")) "compaction does not show in LIST"))
          (ps/boot!)
          (check "boot from Drive" 5)
          (is (= (sort (map key-at (range 15 20))) (keys (:durable @ps/state)))))
        (finally (doseq [f (reverse (file-seq dir))] (.delete f)))))))

(deftest listing-reads-only-the-range
  (testing "§7.2-9: a leaf LIST does not visit the other blocks"
    (let [visited (atom 0)
          n 5000
          ks (for [i (range n)] (block-of vol (ps/sha256-hex (str i))))
          under? ps/under?
          target (first ks)
          leaf (subs target 0 (+ (count vol) (count "blocks/aa/bb/")))]
      (reset! ps/state {:durable (ps/block-index (zipmap ks (repeat (loc "p" 1)))) :pending {} :meta {}})
      (with-redefs [ps/under? (fn [prefix kv] (swap! visited inc) (under? prefix kv))]
        (is (str/includes? (http-list leaf "/") target)))
      (is (<= 1 @visited 10))
      (testing "and a LIST with a delimiter visits each common prefix once"
        (reset! visited 0)
        (with-redefs [ps/under? (fn [prefix kv] (swap! visited inc) (under? prefix kv))]
          (is (= (legacy-list @ps/state vol "/") (http-list vol "/"))))
        (is (<= 1 @visited 10))))))

;; BOXP-1438 (spec.md §7.2-5 "索引の並列読み"): parallel idx reads at boot.

(defn seg-json [n m] (.getBytes ^String (json/generate-string (assoc m "v" 1 "seq" n)) "UTF-8"))
(defn boot-block [n] (block-of vol (ps/sha256-hex (str "boot" n))))

(def boot-store
  "40 idx: packs p1..p30 of 3 blocks, then deletes and moves that only give the right answer in
  seq order. Boot removes the packs with no live block (p1: deleted; p3 = blocks 9-11 and
  p4 = blocks 12-14: all moved to q2..q7) and the one with no idx (orphan)."
  (let [add (fn [n] {"pack" (str "p" n) "size" 30
                     "add" (vec (for [j (range 3)] [(boot-block (+ (* 3 n) j)) (* 10 j) 10 (ps/sha256-hex (str n "-" j))]))})
        moved (fn [n k] {"pack" (str "q" n) "size" 10 "add" [[(boot-block k) 0 10 (ps/sha256-hex (str "q" n))]]})
        segs (concat (map add (range 1 31))
                     [{"del" (vec (for [j (range 3)] [(boot-block (+ 3 j)) "p1"]))}
                      {"del" [[(boot-block 6) "p2"]]}
                      (moved 1 6)
                      {"del" [[(boot-block 6) "p2"]]}]
                     (for [i (range 2 8)] (moved i (+ 7 i))))]
    (into {"packs/orphan.pack" (byte-array 7)
           (str "meta/" vol "volume.cfg") (.getBytes "{}")}
          (concat (map-indexed (fn [i s] [(str "idx/" (ps/seg-name (inc i))) (seg-json (inc i) s)]) segs)
                  (for [p (concat (map #(str "p" %) (range 1 31)) (map #(str "q" %) (range 1 8)))]
                    [(str "packs/" p ".pack") (byte-array 30)])))))

(defn run-boot
  "boot! against an in-memory Drive. opts: :readers, :listing (fn [files] files), :get (fn [path bytes]
  bytes or throws). Returns what boot did."
  [store {:keys [readers listing get] :or {readers 4 listing identity get (fn [_ bs] bs)}}]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "pack-boot-" (make-array java.nio.file.attribute.FileAttribute 0)))
        deleted (atom []) written (atom []) events (atom []) started (atom []) now (atom 0) peak (atom 0)]
    (try
      (with-redefs [ps/config (assoc ps/config :boot-readers readers :retry-ms [])
                    ps/work-file (fn [& parts] (let [f (apply clojure.java.io/file dir parts)] (clojure.java.io/make-parents f) f))
                    ps/put-file! (fn [_ path] (swap! written conj path))
                    ps/get-file! (fn [path dst]
                                   (when (str/starts-with? path "idx/")
                                     (swap! started conj path)
                                     (swap! peak max (swap! now inc)))
                                   (try (Thread/sleep (long (rand-int 4)))
                                        (clojure.java.io/copy (get path (store path)) dst)
                                        (finally (when (str/starts-with? path "idx/") (swap! now dec)))))
                    ps/delete-file! (fn [path] (swap! deleted conj path))
                    ps/list-files (fn [_] (listing (shuffle (for [[p bs] store]
                                                              {"Path" p "Name" (last (str/split p #"/")) "Size" (alength ^bytes bs)
                                                               "ModTime" "2026-12-24T00:00:00Z"}))))
                    ps/event! (fn [ev m] (swap! events conj (assoc m :ev ev)))
                    ps/log-line (fn [& _])]
        (reset! ps/state nil)
        (let [err (try (ps/boot!) nil (catch Exception e e))]
          {:err err :deleted (sort @deleted) :written @written :events @events :started (count @started) :peak @peak
           :files-left (count (filter #(.isFile ^java.io.File %) (file-seq dir)))
           :state (some-> @ps/state (select-keys [:durable :packs :seq :meta])
                          (update :durable update-vals #(dissoc % :t))
                          (update :meta update-vals #(dissoc % :bytes)))}))
      (finally (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))))))

(defn event-of [r ev] (first (filter #(= ev (:ev %)) (:events r))))

(deftest boot-parallel-equals-serial
  (testing "§7.2-5: 1, 4 and 8 readers give the same index and the same cleanup"
    (let [serial (run-boot boot-store {:readers 1})]
      (is (nil? (:err serial)))
      (is (= 1 (:peak serial)))
      (is (= ["packs/orphan.pack" "packs/p1.pack" "packs/p3.pack" "packs/p4.pack"] (:deleted serial)))
      ;; 30 packs x 3 blocks - 3 deleted with p1; block 6 deleted, then written again as q1.
      (is (= 87 (count (get-in serial [:state :durable]))))
      (is (= "q1" (get-in serial [:state :durable (boot-block 6) :pack])))
      (is (= 40 (get-in serial [:state :seq])))
      (doseq [n [4 8] _ (range 3)]
        (let [r (run-boot boot-store {:readers n})]
          (is (nil? (:err r)))
          (is (<= 2 (:peak r) n))
          (is (= (:state serial) (:state r)))
          (is (= (:deleted serial) (:deleted r)))
          (is (zero? (:files-left r)))
          (is (= {:segments 40 :seq_gaps 0 :readers n} (select-keys (event-of r "boot") [:segments :seq_gaps :readers])))))))
  (testing "a hole in the numbers is reported, not refused"
    (let [r (run-boot (dissoc boot-store "idx/0000000034.json") {})]
      (is (nil? (:err r)))
      (is (= 1 (:seq_gaps (event-of r "boot")))))))

(deftest boot-stops-without-deleting
  (let [bad "idx/0000000017.json"
        on-bad (fn [f] {:get (fn [path bs] (if (= path bad) (f bs) bs))})
        same-size (fn [^bytes bs ^String s] (let [b (.getBytes s "UTF-8")] (java.util.Arrays/copyOf b (alength bs))))
        cases {"download fails" [:download (on-bad (fn [_] (throw (ex-info "drive" {}))))]
               "gone after the list" [:download (on-bad (fn [_] (throw (ex-info "rc failed" {:not-found true}))))]
               "cut short" [:size (on-bad (fn [bs] (java.util.Arrays/copyOf ^bytes bs 40)))]
               "empty" [:size (on-bad (fn [_] (byte-array 0)))]
               "not JSON" [:json (on-bad (fn [bs] (same-size bs "{{{{")))]
               "not an object" [:json (on-bad (fn [bs] (.getBytes (apply str "1" (repeat (dec (alength ^bytes bs)) " ")))))]
               "another idx under this name" [:seq (on-bad (fn [_] (boot-store "idx/0000000018.json")))]
               "unknown name in idx" [:name {:listing #(conj % {"Path" "idx/17.json" "Name" "17.json" "Size" 3})}]
               "same name twice" [:duplicate {:listing #(conj % (first (filter (fn [f] (= bad (f "Path"))) %)))}]}]
    (doseq [[what [why opts]] cases n [1 4 8]]
      (testing (str what ", " n " readers")
        (let [r (run-boot boot-store (assoc opts :readers n))]
          (is (some? (:err r)))
          (is (= [] (:deleted r)))
          (is (= [] (:written r)))
          (is (nil? (:state r)) "no state: 8080 is opened only after boot! returns")
          (is (nil? (event-of r "boot")))
          (is (= (name why) (:why (event-of r "boot-failed"))))
          (is (zero? (:files-left r)))))))
  (testing "after the first failure no further download starts"
    (let [r (run-boot boot-store {:readers 4 :get (fn [path bs] (if (str/starts-with? path "idx/") (throw (ex-info "drive" {})) bs))})]
      (is (some? (:err r)))
      (is (<= (:started r) 8)))))

(deftest boot-readers-setting
  (doseq [n [0 -1 nil]]
    (is (some? (:err (run-boot boot-store {:readers n}))) (str "readers " (pr-str n)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
