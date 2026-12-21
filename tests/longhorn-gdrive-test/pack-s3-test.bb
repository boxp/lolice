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

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
