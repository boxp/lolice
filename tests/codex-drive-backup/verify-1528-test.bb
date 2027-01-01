#!/usr/bin/env bb
;; BOXP-1528: 退避した 13 巻の隔離復元の検査（手順 2）のテスト。期待値は Obsidian Projects/codex-drive-backup/spec.md §7-7b の表と例から取る。
;; 検査の資源を片付ける時に、このファイルも外す。
;; 使い方: bb tests/codex-drive-backup/verify-1528-test.bb   （e2fsprogs があれば、本物の ext4 でも確かめる。CI にはある）
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clj-yaml.core :as yaml] '[clojure.java.io :as io] '[clojure.string :as str] '[org.httpkit.server :as srv])
(def root (-> *file* io/file .getCanonicalFile .getParentFile .getParentFile .getParentFile))
(def app (str root "/argoproj/codex-drive-backup/"))
(def failures (atom 0))
(defn check [label ok] (println (if ok "ok  " "FAIL") label) (when-not ok (swap! failures inc)))
(defn docs [f] (remove nil? (yaml/parse-stream (io/reader f) :load-all true)))

;; --- マニフェスト ---
(def gib {"studio-data" 1 "studio-tts" 2 "studio-drama3" 30 "langfuse-clickhouse" 20 "langfuse-minio" 10 "langfuse-postgres" 5 "lean-reading" 20
          "grafana" 10 "dora-metrics" 2 "palserver" 1 "palserver-2" 1 "vrchat-home" 20 "vrchat-project" 100})
(def copies (into {} (map (fn [[n g]] [(str n "-drive-verify-1528") (str (* g 1073741824))])) gib))
(let [all (docs (str app "verify-1528/check.yaml")) of (fn [k] (filter #(= k (:kind %)) all)) nm #(get-in % [:metadata :name])
      job (first (of "Job")) pod (get-in job [:spec :template :spec]) cs (concat (:initContainers pod) (:containers pod))
      claims (keep #(get-in % [:persistentVolumeClaim :claimName]) (:volumes pod)) env (fn [c k] (:value (first (filter #(= k (:name %)) (:env c)))))
      dev (:volumeDevices (first (:initContainers pod)))]
  (check "PV と PVC は、復元した 13 巻の分だけ。元と同じ大きさの Block"
         (and (= copies (into {} (map (juxt nm #(get-in % [:spec :capacity :storage]))) (of "PersistentVolume")))
              (= copies (into {} (map (juxt nm #(get-in % [:spec :resources :requests :storage]))) (of "PersistentVolumeClaim")))
              (every? #(= "Block" (get-in % [:spec :volumeMode])) (concat (of "PersistentVolume") (of "PersistentVolumeClaim")))
              (every? #(= (nm %) (get-in % [:spec :csi :volumeHandle]) (get-in % [:spec :claimRef :name])) (of "PersistentVolume"))
              (every? #(= (nm %) (get-in % [:spec :volumeName])) (of "PersistentVolumeClaim"))))
  (check "PV を外しても Longhorn の volume は消えない（消すのは復元の PR の Volume を外した時）"
         (every? #(= "Retain" (get-in % [:spec :persistentVolumeReclaimPolicy])) (of "PersistentVolume")))
  (check "Job は 1 つ。付けるのは復元した 13 巻だけ" (and (= 1 (count (of "Job"))) (= (sort (keys copies)) (sort claims))))
  (check "Job は 1 回だけ動き、2 時間で打ち切る" (= [0 7200 "Never"] [(get-in (first (of "Job")) [:spec :backoffLimit]) (get-in (first (of "Job")) [:spec :activeDeadlineSeconds]) (:restartPolicy pod)]))
  (check "検査する名前と、巻を付ける場所がそろっている"
         (and (= (sort (keys gib)) (sort (str/split (str (env (first cs) "VERIFY_VOLUMES")) #" ")) (sort (str/split (str (env (last cs) "VERIFY_VOLUMES")) #" ")))
              (= (set (map #(str "/dev/verify-" %) (keys gib))) (set (map :devicePath dev)))
              (every? (fn [{:keys [name devicePath]}] (= (str (subs devicePath (count "/dev/verify-")) "-drive-verify-1528")
                                                         (some #(when (= name (:name %)) (get-in % [:persistentVolumeClaim :claimName])) (:volumes pod)))) dev)))
  (check "API の権限・秘密・ホストの機能を使わない"
         (and (false? (:automountServiceAccountToken pod)) (nil? (:serviceAccountName pod)) (not (some #{:hostNetwork :hostPID :hostIPC} (keys pod)))
              (every? #(some #{:persistentVolumeClaim :configMap :emptyDir} (keys %)) (:volumes pod))
              (not-any? :envFrom cs) (not-any? :valueFrom (mapcat :env cs))))
  (check "どのコンテナも権限なし・読取専用ルート。postgres だけ uid 999"
         (every? #(= {:runAsUser (if (= "postgres" (:name %)) 999 0) :privileged false :allowPrivilegeEscalation false :readOnlyRootFilesystem true :capabilities {:drop ["ALL"]}}
                     (update-in (into {} (dissoc (:securityContext %) :runAsGroup)) [:capabilities :drop] vec)) cs))
  (check "巻を直に読むのは取り出しのコンテナだけ" (= ["extract"] (map :name (filter :volumeDevices cs))))
  (check "postgres（uid 999）が書くのは、取り出しのコンテナが先に開けた /extract だけ"
         (= [["extract" "/extract"]] (map (juxt :name :mountPath) (remove :readOnly (:volumeMounts (first (filter #(= "postgres" (:name %)) cs)))))))
  (check "イメージは全部 digest で固定し、メモリの上限がある" (every? #(and (re-find #"@sha256:[0-9a-f]{64}$" (:image %)) (get-in % [:resources :limits :memory])) cs))
  (check "通信は出入りとも全部止める"
         (= [{:selector "app == 'drive-verify-1528'" :types ["Ingress" "Egress"]}] (map #(update (into {} (:spec %)) :types vec) (of "NetworkPolicy"))))
  (check "NetworkPolicy の相手は、この Pod" (= "drive-verify-1528" (get-in job [:spec :template :metadata :labels :app])))
  (let [k (first (docs (str app "kustomization.yaml"))) cm (first (filter #(= "codex-drive-verify-1528" (:name %)) (:configMapGenerator k)))]
    (check "kustomization に載り、スクリプトと設定が全部 ConfigMap に入る"
           (and (contains? (set (:resources k)) "verify-1528/check.yaml")
                (= (sort (cons "scripts/verify-fsck.sh" (map #(str "verify-1528/" (fs/file-name %)) (remove #(str/ends-with? (str %) "check.yaml") (fs/list-dir (str app "verify-1528"))))))
                   (sort (:files cm))))))
  (check "Renovate は 1 回限りの Job の版を変えない" (str/includes? (slurp (str root "/renovate.json")) "argoproj/codex-drive-backup/verify-1528/check.yaml")))

;; --- 後半（check.bb）の判定 ---
(load-file (str app "verify-1528/check.bb"))
(def tmp (str (fs/create-temp-dir)))
(defn write [rel ^bytes b] (let [f (str tmp "/" rel)] (fs/create-dirs (fs/parent f)) (with-open [o (io/output-stream f)] (.write o b)) f))
(defn u32 [n] (byte-array (map #(unchecked-byte (bit-shift-right n (* 8 %))) (range 4))))
(defn zlib [^bytes b] (let [o (java.io.ByteArrayOutputStream.)] (with-open [z (java.util.zip.DeflaterOutputStream. o)] (.write z b)) (.toByteArray o)))
(defn sav [full packed tag ^bytes body] (byte-array (mapcat seq [(u32 full) (u32 packed) (.getBytes ^String tag) body])))
(let [ok? (requiring-resolve 'check/sav-ok?) raw (.getBytes (str/join (repeat 500 "Pal"))) z (zlib raw) zz (zlib z) n (count raw)
      try-ok (fn [b] (try (boolean (ok? (write "x.sav" b))) (catch Exception _ false)))]
  (check "セーブ: 大きさの合う PlZ（1 回・2 回）と PlM は合格"
         (= [true true true] (map try-ok [(sav n (count z) "PlZ1" z) (sav n (count z) "PlZ2" zz) (sav 90000 40 "PlM1" (byte-array 40))])))
  (check "セーブ: 途中で切れた・中身が違う・印が違う・空は不合格"
         (every? false? (map try-ok [(sav n (count z) "PlZ1" (byte-array (drop-last 5 z))) (sav (inc n) (count z) "PlZ1" z) (sav 90000 40 "PlM1" (byte-array 39)) (sav n (count z) "XXX1" z) (byte-array 0)]))))
(let [tally (requiring-resolve 'check/tally) json-ok? (requiring-resolve 'check/json-ok?) files (requiring-resolve 'check/files)]
  (write "good/a.json" (.getBytes "{\"a\": [1, 2]}")) (write "good/日 本.JSON" (.getBytes "[]")) (write "good/memo.txt" (.getBytes "{"))
  (write "bad/a.json" (.getBytes "{}")) (write "bad/b.json" (.getBytes "{\"a\": [1,")) (write "bad/c.json" (.getBytes "")) (fs/create-dirs (str tmp "/none"))
  (check "JSON: 全部読めれば合格。途中で切れた物と空の物は数える。1 個も無ければ合格にしない"
         (= [["done" "files=2 bad=0"] ["bad" "files=3 bad=2"] ["empty" "files=0 bad=0"]] (map #(tally (files (str tmp "/" %) ".json") json-ok?) ["good" "bad" "none"]))))
(check "台帳: 記録の数を数える" (= 2 ((requiring-resolve 'check/ledger-records) (write "ledger.edn" (.getBytes "{:records {[\"u\" 1] {:at #inst \"2026-12-30T00:00:00Z\"} [\"u\" 2] {}}}")))))
(check "grafana: 版ごとに並ぶ行から、数のある方を取る"
       (= [58 0 nil] (map #((requiring-resolve 'check/metric) "# HELP x\ngrafana_stat_totals_dashboard 58\ngrafana_stat_totals_data_keys{active=\"true\"} 0\n" %)
                          ["grafana_stat_totals_dashboard" "grafana_stat_totals_data_keys" "grafana_stat_totals_folder"])))
(let [run (fn [vols] (let [r (p/shell {:out :string :err :string :continue true :extra-env {"VERIFY_OUT" (str tmp "/out") "VERIFY_VOLUMES" vols "SNAPSHOT_AT" "2027-01-01T10:00:05Z"}} "bb" (str app "verify-1528/check.bb"))]
                       [(:exit r) (str/split-lines (str/trim (:out r)))]))]
  (doseq [v ["lean-reading" "dora-metrics" "langfuse-postgres"]] (write (str "out/" v ".ok") (byte-array 0)))
  (write "out/dora-metrics/ledger.edn" (.getBytes "{:records {1 1}}"))
  (write "out/langfuse-postgres.result" (.getBytes "CHECK vol=langfuse-postgres code=dump_failed tables=1\n"))
  (check "共通だけの巻は前半が通れば合格。前半が不合格の巻があっても、残りは続ける"
         (= [1 ["CHECK vol=grafana code=not_extracted" "CHECK vol=lean-reading code=done" "CHECK vol=dora-metrics code=done records=1"
                "CHECK vol=langfuse-postgres code=dump_failed tables=1" "CHECK vol=all code=failed volumes=4 failed=2"]]
            (run "grafana lean-reading dora-metrics langfuse-postgres")))
  (check "全部通れば 0 で終わる" (= [0 "CHECK vol=all code=done volumes=2 failed=0"] (update (run "lean-reading dora-metrics") 1 last))))

;; MinIO の代わり。3 個の物を 2 ページで返す。answer で、応答をわざと崩す。
(defn fake-s3 [answer]
  (let [obj {"a%2F1" "xx" "b" "yyy" "c" ""}
        page (fn [ks more] (str "<?xml version=\"1.0\"?><ListBucketResult><IsTruncated>" (boolean more) "</IsTruncated>" (str/join (for [k ks] (str "<Contents><Key>" k "</Key><Size>" (count (obj k)) "</Size></Contents>")))
                                (when (string? more) (str "<NextContinuationToken>" more "</NextContinuationToken>")) "</ListBucketResult>"))]
    (srv/run-server (fn [{:keys [uri query-string]}]
                      (let [q (str query-string) at (cond (= uri "/minio/health/ready") :ready (= uri "/") :buckets (str/includes? q "continuation-token=t%3D") :page2 (str/includes? q "list-type=2") :page1 :else :get)]
                        (or (answer at page)
                            {:status 200 :body (case at :ready "" :buckets "<ListAllMyBucketsResult><Buckets><Bucket><Name>langfuse</Name></Bucket></Buckets></ListAllMyBucketsResult>"
                                                     :page1 (page ["a%2F1" "b"] "t=") :page2 (page ["c"] false) :get (obj (str/replace (subs uri (count "/langfuse/")) "/" "%2F")))})))
                    {:port 0 :ip "127.0.0.1"})))
(let [out (str tmp "/s3") code (fn [answer]
                                 (let [stop (fake-s3 answer) port (:local-port (meta stop))]
                                   (try (let [r (p/shell {:out :string :err :string :continue true :extra-env {"VERIFY_OUT" out "VERIFY_VOLUMES" "langfuse-minio" "SNAPSHOT_AT" "2027-01-01T10:00:05Z" "READY_SECONDS" "5"
                                                                                                             "S3_URL" (str "http://127.0.0.1:" port) "MINIO_ROOT_USER" "u" "MINIO_ROOT_PASSWORD" "p"}} "bb" (str app "verify-1528/check.bb"))]
                                          (second (re-find #"vol=langfuse-minio (code=.*)" (:out r)))) (finally (stop)))))
      err {:status 503 :body "<Error><Code>SlowDown</Code></Error>"}]
  (write "s3/langfuse-minio.ok" (byte-array 0))
  (check "MinIO: 2 ページの一覧を全部読む" (= "code=done objects=3 bad=0 bytes=5" (code (constantly nil))))
  (check "MinIO: 入れ物の一覧・1 ページ目・2 ページ目のどれかが取れなければ、読めた分があっても不合格"
         (every? #(str/starts-with? (str %) "code=error") (for [at [:buckets :page1 :page2]] (code (fn [a _] (when (= a at) err))))))
  (check "MinIO: 続きの印が無い・続きがあるか分からない・途中で切れた・一覧の形でない応答は不合格"
         (every? #(str/starts-with? (str %) "code=error")
                 (for [f [(fn [page] (page ["b"] true)) (fn [page] (str/replace (page ["b"] false) #"<IsTruncated>.*</IsTruncated>" ""))
                          (fn [page] (let [s (page ["b"] false)] (subs s 0 (- (count s) 30)))) (constantly "<html/>")]]
                   (code (fn [a page] (when (= a :page1) {:status 200 :body (f page)}))))))
  (check "MinIO: 1 個でも、読めない物・大きさの違う物があれば不合格"
         (= ["code=bad objects=3 bad=3 bytes=5" "code=bad objects=3 bad=3 bytes=5"] [(code (fn [a _] (when (= a :get) err))) (code (fn [a _] (when (= a :get) {:status 200 :body "zzzzz"})))])))

;; --- 前半（extract.sh）。本物の ext4 で ---
(if-not (every? fs/which ["mke2fs" "debugfs" "dumpe2fs" "e2fsck" "python3"])
  (println "skip  e2fsprogs が無いので、取り出しの確かめは飛ばす（CI にはある）")
  (let [src #(str tmp "/src/" %) img #(str tmp "/dev-" %) out (str tmp "/ex")]
    (write "src/dora-metrics/ledger.edn" (.getBytes "{:records {}}")) (write "src/dora-metrics/lolice.git/HEAD" (.getBytes "x"))
    (write "src/studio-data/c/秘密 1.json" (.getBytes "{}")) (write "src/lean-reading/a" (.getBytes "a")) (write "src/vrchat-home/a" (.getBytes "a"))
    (fs/create-dirs (src "grafana")) (fs/create-dirs (src "palserver"))
    (p/shell "python3" "-I" "-c" "import sqlite3,sys; c=sqlite3.connect(sys.argv[1]); c.execute('create table t(a)'); c.executemany('insert into t values(?)', [('x'*500,)]*2000); c.commit()" (src "grafana/grafana.db"))
    (fs/copy-tree (src "grafana") (src "palserver") {:replace-existing true}) ; 壊す前の写しとしても使う
    (doseq [v ["dora-metrics" "studio-data" "lean-reading" "vrchat-home" "grafana"]] (p/shell {:out :string :err :string} "mke2fs" "-q" "-F" "-t" "ext4" "-d" (src v) (img v) "64M"))
    (let [run (fn [vols] (fs/create-dirs out) (str/split-lines (:out (p/shell {:out :string :err :string :continue true :extra-env {"VERIFY_DEVS" (str tmp "/dev") "VERIFY_OUT" out "VERIFY_SCRIPTS" (str tmp "/scripts") "VERIFY_TMP" tmp "VERIFY_VOLUMES" vols}} "sh" (str app "verify-1528/extract.sh")))))
          _ (do (fs/create-dirs (str tmp "/scripts")) (fs/copy (str app "scripts/verify-fsck.sh") (str tmp "/scripts/verify-fsck.sh")))
          break (fn [f at n] (with-open [r (java.io.RandomAccessFile. ^String f "rw")] (.seek r at) (.write r (byte-array (repeatedly n #(unchecked-byte (rand-int 256)))))))]
      (let [ls (run "dora-metrics studio-data lean-reading grafana")]
        (check "取り出し: 4 巻とも通り、要る物だけを出す"
               (and (= 4 (count (filter #(re-find #"^EXTRACT vol=\S+ code=done" %) ls)))
                    (= ["ledger.edn"] (map fs/file-name (fs/list-dir (str out "/dora-metrics")))) (fs/exists? (str out "/studio-data/c/秘密 1.json"))
                    (fs/exists? (str out "/grafana/grafana.db")) (not (fs/exists? (str out "/lean-reading"))) (fs/exists? (str out "/lean-reading.ok"))))
        (check "取り出し: ログに名前と中身を出さない" (not-any? #(re-find #"秘密|json|ledger|grafana\.db" %) ls))
        (check "使っている inode と量は、fsck の値と同じ"
               (= (map #(rest (re-find #"used_inodes=(\d+) used_bytes=(\d+)" %)) (filter #(str/starts-with? % "FSCK code=done") ls))
                  (map #(rest (re-find #"inodes=(\d+) bytes=(\d+) size=67108864" %)) (filter #(str/starts-with? % "EXT4 ") ls)))))
      ;; 消したのにまだ開いていたファイルがある控え: 名前が無く、superblock の「片付け待ち」の列につながった inode
      (fs/create-dirs (src "studio-tts")) (write "src/studio-tts/held" (byte-array 5000000 (byte 7))) (write "src/studio-tts/a" (.getBytes "a"))
      (p/shell {:out :string :err :string} "mke2fs" "-q" "-F" "-t" "ext4" "-d" (src "studio-tts") (img "studio-tts") "64M")
      (let [usage (fn [ls] (rest (re-find #"inodes=(\d+) bytes=(\d+)" (str (first (filter #(str/starts-with? % "EXT4 ") ls))))))
            dbg (fn [cmd] (:out (p/shell {:out :string :err :string} "debugfs" "-w" "-R" cmd (img "studio-tts"))))
            ino (second (re-find #"Inode: (\d+)" (dbg "stat /held"))) whole (usage (run "studio-tts"))]
        (doseq [c ["unlink /held" (str "set_inode_field <" ino "> links_count 0") (str "set_inode_field <" ino "> dtime 0") (str "set_super_value last_orphan " ino)]] (dbg c))
        (let [ls (run "studio-tts")]
          (check "消したのにまだ開いていたファイルも、使っている inode と量に数える。検査は通る"
                 (and (= whole (usage ls)) (some #(= "EXTRACT vol=studio-tts code=done" %) ls)))
          (check "（試験の前提）その inode は、検査の後には片付いている" (str/includes? (dbg (str "testi <" ino ">")) "not in use"))))
      ;; 動いている巻の控えと同じ形: 新しい数はジャーナルにだけ在り、元の場所は古い。bitmap だけは先に書かれている（だから debugfs では開けない）
      (let [sh (fn [& args] (:out (apply p/shell {:out :string :err :string} args)))
            old (img "vrchat-project") new (img "studio-drama3")
            _ (do (p/shell {:out :string :err :string} "mke2fs" "-q" "-F" "-t" "ext4" "-b" "4096" "-d" (src "lean-reading") old "64M") (fs/copy old new)
                  (write "added" (byte-array 5000000 (byte 9))) (sh "debugfs" "-w" "-R" (str "write " tmp "/added added") new))
            bs 4096 bitmap (parse-long (second (re-find #"Inode bitmap at (\d+)" (sh "dumpe2fs" old))))
            block (fn [f n] (with-open [r (java.io.RandomAccessFile. ^String f "r")] (let [b (byte-array bs)] (.seek r (* n bs)) (.readFully r b) b)))
            ;; 0 番は superblock（本番でも古いまま）。ファイルの中身は元の場所へ、管理情報はジャーナルへ書かれる
            differ (remove #(java.util.Arrays/equals ^bytes (block old %) ^bytes (block new %)) (range 1 (quot 67108864 bs)))
            put (fn [n] (with-open [r (java.io.RandomAccessFile. ^String old "rw")] (.seek r (* n bs)) (.write r ^bytes (block new n))))
            {data true meta false} (group-by (fn [n] (every? #(= 9 %) (block new n))) differ)]
        (run! put data)
        (write "jcmd" (.getBytes (str "jo\n" (str/join (for [n meta] (do (write (str "blk" n) (block new n)) (str "jw -b " n " " tmp "/blk" n "\n")))) "jc\n")))
        (sh "debugfs" "-w" "-f" (str tmp "/jcmd") old)
        (put bitmap)
        (let [stale (re-find #"needs_recovery" (sh "dumpe2fs" "-h" old)) ls (run "studio-drama3 vrchat-project")
              usage (into {} (map (fn [[_ v i b]] [v [i b]])) (keep #(re-find #"^EXT4 vol=(\S+) inodes=(\d+) bytes=(\d+)" %) ls))]
          (check "（試験の前提）新しい数は、流す前のジャーナルにだけ在る" (and stale (seq data) (some #{bitmap} meta)))
          (check "ジャーナルにだけ在る変更も、使っている inode と量に数える。検査は通る"
                 (and (usage "studio-drama3") (= (usage "studio-drama3") (usage "vrchat-project")) (= 2 (count (filter #(re-find #"^EXTRACT vol=\S+ code=done" %) ls)))))))
      (let [table (some->> (:out (p/shell {:out :string :err :string} "dumpe2fs" (img "vrchat-home"))) (re-find #"Inode table at (\d+)") second parse-long)
            bs (some->> (:out (p/shell {:out :string :err :string} "dumpe2fs" "-h" (img "vrchat-home"))) (re-find #"Block size:\s+(\d+)") second parse-long)]
        (break (img "vrchat-home") (* table bs) 8192))
      (fs/copy (img "vrchat-home") (img "langfuse-clickhouse"))
      (let [ls (run "langfuse-clickhouse")]
        (check "取り出しが不合格でも、clickhouse の置き場は在る。印は残さない"
               (and (some #(= "EXTRACT vol=langfuse-clickhouse code=fsck_failed" %) ls) (fs/directory? (str out "/langfuse-clickhouse")) (not (fs/exists? (str out "/langfuse-clickhouse.ok")))))
        (check "uid 999 の postgres も書けるように、取り出し先を開ける" (= "rwxrwxrwt" (str/trim (:out (p/shell {:out :string} "sh" "-c" "ls -ld \"$1\" | cut -c2-10" "sh" out))))))
      (break (src "grafana/grafana.db") 409600 8192) (p/shell {:out :string :err :string} "mke2fs" "-q" "-F" "-t" "ext4" "-d" (src "grafana") (img "grafana") "64M")
      (let [ls (run "vrchat-home grafana lean-reading") code #(second (re-find #"code=(\S+)" (last (filter (fn [l] (str/starts-with? l (str "EXTRACT vol=" % " code="))) ls))))]
        (check "壊れたファイルシステムと、壊れた DB は不合格。残りは続ける"
               (= ["fsck_failed" "sqlite_ng" "done" false false true]
                  (concat (map code ["vrchat-home" "grafana" "lean-reading"]) (map #(fs/exists? (str out "/" % ".ok")) ["vrchat-home" "grafana" "lean-reading"]))))))))
(fs/delete-tree tmp)
(println (if (zero? @failures) "all passed" (str @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
