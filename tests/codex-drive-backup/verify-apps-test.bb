#!/usr/bin/env bb
;; BOXP-1522（Obsidian Projects/codex-drive-backup/spec.md §7-7）: 隔離復元した 4 巻の検査のテスト。
;; 期待値は仕様の表と、このテストで作った木の大きさから求める。前半は本物の ext4（mke2fs・debugfs が在るときだけ）、
;; 後半は wget の代わりのスタブで確かめる。本物のアプリを起動する予行は docker で行い、PR に記録した。
(require '[clojure.string :as str] '[babashka.process :as p] '[babashka.fs :as fs] '[clj-yaml.core :as yaml] '[cheshire.core :as json])
(load-file (str (fs/normalize (fs/path *file* "../../lib/temp.bb"))))
(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok? (println "ok  " label) (do (swap! failures inc) (println "FAIL" label (or detail "")))))
(def app "argoproj/codex-drive-backup")
(defn sh [script env] (p/shell {:out :string :err :string :continue true :extra-env env} "sh" (str app "/scripts/" script)))
(defn kv [l] (into {} (map (fn [[_ k v]] [(keyword k) v])) (re-seq #"([a-z0-9_]+)=(\S+)" l)))
(defn rows [r prefix] (map kv (filter #(str/starts-with? % (str prefix " ")) (str/split-lines (:out r)))))

;; --- 前半: 取り出し ----------------------------------------------------------------------
(def H 3600000)
(defn block [ulid min hours size]
  {(str "prometheus-db/" ulid "/meta.json")
   (str "{\n\t\"ulid\": \"" ulid "\",\n\t\"minTime\": " min ",\n\t\"maxTime\": " (+ min (* hours H))
        ",\n\t\"stats\": {\n\t\t\"numSamples\": " (* 7 size) ",\n\t\t\"numSeries\": 3,\n\t\t\"numChunks\": 5\n\t},\n\t\"compaction\": {\n\t\t\"level\": 1\n\t},\n\t\"version\": 1\n}\n")
   (str "prometheus-db/" ulid "/index") (apply str (repeat size "i"))
   (str "prometheus-db/" ulid "/tombstones") "123456789"
   (str "prometheus-db/" ulid "/chunks/000001") (apply str (repeat (* 2 size) "c"))})
(def big "01MAV4T8J6PB7FCZ876NEMFWHP") (def old2h "01MB2E7ZBNG0SMS3XTWQE63P8X") (def new2h "01MB2N3PKDDR86Q1PY2A3EGHFF")
(def trees
  {"alertmanager" {"alertmanager-db/nflog" "n1" "alertmanager-db/silences" ""}
   "grok-videos" {"videos/a.mp4" "hello" "claims/a" ""}
   "loki" {"chunks/fake/secret-name" "x" "wal/00000000" "w"}
   "prometheus" (merge (block big 1000000000 162 50) (block old2h 1000000000000 2 20) (block new2h (+ 1000000000000 (* 2 H)) 2 30)
                       {"prometheus-db/wal/00000001" "w" "prometheus-db/chunks_head/000002" "h" "prometheus-db/lock" ""})})
(defn extract [trees & [damage]]
  (let [d (str (test-temp/dir)) out (str d "/out")]
    (fs/create-dirs out)
    (doseq [[v files] trees :let [root (str d "/" v)]]
      (doseq [[rel content] files] (fs/create-dirs (fs/parent (str root "/" rel))) (spit (str root "/" rel) content))
      (p/shell {:out :string :err :string} "mke2fs" "-q" "-t" "ext4" "-d" root (str d "/dev-" v) "32M"))
    (when damage (damage d))
    (assoc (sh "verify-apps-extract.sh" {"VERIFY_DEVS" (str d "/dev") "VERIFY_OUT" out "VERIFY_SCRIPTS" (str app "/scripts") "VERIFY_TMP" d}) :dir out)))
(defn oks [r] (set (for [v (keys trees) :when (fs/exists? (str (:dir r) "/" v ".ok"))] v)))
(if-not (and (fs/which "mke2fs") (fs/which "debugfs"))
  (println "skip extract on real ext4 (mke2fs/debugfs not on PATH)")
  (do
    (let [r (extract trees)
          bytes-of (fn [ulid] (reduce + (map (comp count val) (filter #(str/includes? (key %) ulid) (trees "prometheus")))))
          b (into {} (map (juxt :ulid identity)) (rows r "PROM-BLOCK"))]
      (check "extract: exit 0 and all four volumes pass" (and (= 0 (:exit r)) (= (set (keys trees)) (oks r))) (:out r))
      (check "extract: fsck of every volume is clean" (= 4 (count (filter #(= "clean" (:state %)) (rows r "FSCK")))))
      (check "extract: every block is listed with its meta.json numbers and real file sizes"
             (and (= #{big old2h new2h} (set (keys b)))
                  (every? (fn [[u size]] (= [(str (* 7 size)) "3" "5" (str (bytes-of u))] ((juxt :samples :series :chunks :bytes) (b u)))) {big 50 old2h 20 new2h 30}))
             (str b))
      (check "extract: totals and the newest 2 h block"
             (= ["3" (str (reduce + (map bytes-of [big old2h new2h]))) new2h] ((juxt :blocks :bytes :newest) (first (rows r "PROM-BLOCKS")))))
      (check "extract: only the newest 2 h block, the WAL and the head chunks are taken out"
             (= #{new2h "wal" "chunks_head"} (set (map fs/file-name (fs/list-dir (str (:dir r) "/prometheus"))))))
      (check "extract: contents are unchanged" (= ["x" "n1" (get-in trees ["prometheus" (str "prometheus-db/" new2h "/index")])]
                                                 [(slurp (str (:dir r) "/loki/chunks/fake/secret-name")) (slurp (str (:dir r) "/alertmanager/alertmanager-db/nflog"))
                                                  (slurp (str (:dir r) "/prometheus/" new2h "/index"))]))
      (check "extract: no file name or content in the output" (not-any? #(str/includes? (:out r) %) ["secret-name" "hello" "a.mp4"])))
    (let [r (extract trees (fn [d] (p/shell {:out :string :err :string} "dd" "if=/dev/urandom" (str "of=" d "/dev-loki") "bs=1024" "seek=1" "count=400" "conv=notrunc")))]
      (check "extract: a broken filesystem fails only that volume" (= #{"alertmanager" "grok-videos" "prometheus"} (oks r)) (:out r)))
    (let [r (extract (update trees "prometheus" dissoc (str "prometheus-db/" big "/index")))]
      (check "extract: a block without index fails prometheus" (= #{"alertmanager" "grok-videos" "loki"} (oks r)))
      (check "extract: and says which block" (= big (:block (first (filter #(= "bad_block" (:code %)) (rows r "EXTRACT")))))))
    (let [r (extract (assoc trees "prometheus" (block big 1000000000 162 50)))]
      (check "extract: no 2 h block fails prometheus" (some #(= "no_block" (:code %)) (rows r "EXTRACT"))))))

;; --- 後半: 問い合わせ --------------------------------------------------------------------
;; スタブ: 引数の最後の URL を記録し、STUB の対応表（正規表現 → 応答）で答える。無ければ失敗。
(defn ask [answers & [{:keys [missing env nflog]}]]
  (let [d (str (test-temp/dir)) out (str d "/out")]
    (fs/create-dirs (str out "/alertmanager/alertmanager-db"))
    (spit (str out "/alertmanager/alertmanager-db/nflog") (or nflog "nn"))
    (spit (str out "/prometheus.block-max") "1798610400000\n")
    (doseq [v ["alertmanager" "grok-videos" "loki" "prometheus"] :when (not= v missing)] (spit (str out "/" v ".ok") ""))
    (spit (str d "/log") "")
    (spit (str d "/answers") (str/join (map (fn [[re body]] (str re "\t" body "\n")) answers)))
    (spit (str d "/wget") "#!/bin/bash\nurl=${!#}\necho \"$url\" >> \"$STUB/log\"\nwhile IFS=$'\\t' read -r re body; do [[ $url =~ $re ]] && { printf '%s\\n' \"$body\"; exit 0; }; done < \"$STUB/answers\"\nexit 1\n")
    (fs/set-posix-file-permissions (str d "/wget") "rwxr-xr-x")
    (let [r (sh "verify-apps-check.sh" (merge {"PATH" (str d ":" (System/getenv "PATH")) "STUB" d "VERIFY_OUT" out "READY_SECONDS" "1"
                                               "SNAPSHOT_EPOCH" "1798624810" "LOKI_FROM_EPOCH" "1798614000" "LOKI_PAST_EPOCHS" "1792670400 1798545600"} env))] ; 控え 10:00:10、丸 1 時間は 07:00 から。過去ログは 10/22 と 12/29 の 12:00 まで
      (assoc r :log (slurp (str d "/log"))))))
(defn vec1 [n] (str "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[{\"metric\":{},\"value\":[1798614000.5,\"" n "\"]}]}}"))
(def none "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[]}}")
;; spec §7-7: 1 つの up に 2 つの収集が書く job は、WAL の 2 つの数から除く。
(def one-writer "job!~%22apiserver%7Ckube-scheduler%7Ckube-controller-manager%22")
(def good [["9093/-/ready$" "OK"] ["9093/metrics$" "alertmanager_silences{state=\"active\"} 2"] ["3100/ready$" "ready"] ["3100/.*time=1798614000$" (vec1 11)]
           ["3100/.*time=1792670400$" (vec1 86366)] ["3100/.*time=1798545600$" (vec1 69637)]
           ["3100/.*time=" (vec1 22)] ["9090/-/ready$" "ok"] ["9090/.*query=sum\\(count_over_time\\(up%5B2h%5D\\)\\)&time=1798610399.999$" (vec1 49109)]
           [(str "9090/.*query=sum\\(count_over_time\\(up%7B" one-writer "%7D%5B13800s%5D\\)\\)&time=1798624200$") (vec1 31350)]
           [(str "9090/.*query=count\\(%7B__name__%3D~%22.%2B%22%2C" one-writer "%7D\\)&time=1798624200$") (vec1 176804)]
           ["3100/metrics$" "loki_ingester_wal_recovered_entries_total 1.234567e+06"]])
(defn codes [r] (into {} (map (juxt :vol :code)) (rows r "CHECK")))
(let [r (ask good)]
  (check "check: all good -> exit 0" (and (= 0 (:exit r)) (= #{"done"} (set (vals (codes r))))) (:out r))
  (check "check: hourly counts from 07:00 up to the last full hour at least 5 minutes before the snapshot"
         (= [["2026-12-30T07:00:00Z" "11"] ["2026-12-30T08:00:00Z" "22"] ["2026-12-30T09:00:00Z" "22"]] (take 3 (map (juxt :t :lines) (rows r "LOKI-HOUR")))) (:out r))
  (check "check: then the restored old logs, one hour of each sampled day"
         (= [["2026-10-22T12:00:00Z" "86366"] ["2026-12-29T12:00:00Z" "69637"]] (drop 3 (map (juxt :t :lines) (rows r "LOKI-HOUR")))) (:out r))
  (check "check: the loki line says how many hours of each kind" (= ["3" "2"] ((juxt :hours :past) (first (filter #(= "loki" (:vol %)) (rows r "CHECK"))))) (:out r))
  (check "check: block count is asked 1 ms before its end; the WAL count covers the block end to a 10 minute mark before the snapshot, without the jobs that have two writers"
         (= [["block" "1798610399.999" nil "49109"] ["wal" "1798624200" "13800" "31350"]] (map (juxt :part :t :seconds :samples) (rows r "PROM-UP"))) (:out r))
  (check "check: all series alive at that mark are counted" (= [["1798624200" "176804"]] (map (juxt :t :series) (rows r "PROM-SERIES"))) (:out r))
  (check "check: the loki line says how many lines came back from the WAL" (= "1234567" (:wal_lines (first (filter #(= "loki" (:vol %)) (rows r "CHECK"))))) (:out r))
  (check "check: silences are counted from the metric" (= "2" (:silences (first (filter #(= "alertmanager" (:vol %)) (rows r "CHECK"))))) (:out r))
  (check "check: only the apps in the same pod are asked" (every? #(str/starts-with? % "http://127.0.0.1:") (str/split-lines (:log r))) (:log r)))
(let [r (ask (remove #(= "9093/-/ready$" (first %)) good))]
  (check "check: an app that does not start -> not_ready, the others go on, exit 1"
         (and (= 1 (:exit r)) (= {"alertmanager" "not_ready" "loki" "done" "prometheus" "done" "grok-videos" "done" "all" "failed"} (codes r))) (:out r)))
(let [r (ask (map (fn [[re b]] [re (if (= re "3100/.*time=") none b)]) good))]
  (check "check: an hour without any line -> empty_hours, exit 1" (and (= 1 (:exit r)) (= "empty_hours" ((codes r) "loki"))) (:out r)))
(let [r (ask (map (fn [[re b]] [re (if (= re "3100/.*time=1792670400$") none b)]) good))]
  (check "check: an old day without any line -> empty_hours, exit 1" (and (= 1 (:exit r)) (= "empty_hours" ((codes r) "loki"))) (:out r)))
(doseq [[what re] [["WAL up" #"13800s"] ["series" #"__name__"] ["block up" #"2h"]]]
  (let [r (ask (map (fn [[k b]] [k (if (re-find re k) none b)]) good))]
    (check (str "check: no " what " at all -> empty_result, exit 1") (and (= 1 (:exit r)) (= "empty_result" ((codes r) "prometheus"))) (:out r))))
(let [r (ask good {:env {"LOKI_PAST_EPOCHS" ""}})]
  (check "check: refuses to run without the days of the old logs" (and (not= 0 (:exit r)) (= "" (:log r))) (:out r)))
(let [r (ask good {:missing "prometheus"})]
  (check "check: a volume that failed the first half -> not_extracted, exit 1" (and (= 1 (:exit r)) (= "not_extracted" ((codes r) "prometheus"))) (:out r)))
(let [r (ask good {:nflog ""})]
  (check "check: an empty nflog -> empty_nflog, exit 1" (and (= 1 (:exit r)) (= "empty_nflog" ((codes r) "alertmanager"))) (:out r)))
(let [r (ask (map (fn [[re b]] [re (if (= re "9093/metrics$") "alertmanager_silences{state=\"active\"} 0" b)]) good))]
  (check "check: no silence at all is fine (production has none most of the time)" (= 0 (:exit r)) (:out r)))
(let [r (ask good {:env {"SNAPSHOT_EPOCH" ""}})]
  (check "check: refuses to run without the snapshot time, before asking anything" (and (not= 0 (:exit r)) (= "" (:log r)))))

;; --- マニフェストの形（検査の間だけ） -------------------------------------------------------
(when (fs/exists? (str app "/verify-1522-check.yaml"))
  (let [docs (->> (p/shell {:out :string} "kustomize" "build" app) :out (#(str/split % #"\n---\n")) (map yaml/parse-string))
        one (fn [k n] (first (filter #(and (= k (:kind %)) (= n (get-in % [:metadata :name]))) docs)))
        gib {"alertmanager" 1 "grok-videos" 5 "loki" 100 "prometheus" 200}
        job (one "Job" "drive-verify-1522-2") ps (get-in job [:spec :template :spec])
        cs (concat (:initContainers ps) (:containers ps))
        np (one "NetworkPolicy" "drive-verify-1522")
        off (set (mapcat :matchFileNames (filter #(false? (:enabled %)) (:packageRules (json/parse-string (slurp "renovate.json") true)))))]
    (doseq [[v g] gib :let [n (str v "-drive-verify-1") pv (one "PersistentVolume" n) pvc (one "PersistentVolumeClaim" n) b (str (* g 1073741824))]]
      (check (str "manifest: " v " binds only the restored volume as Block, Retain, with its size")
             (= [n "Block" "Retain" b "codex-drive-backup" n "Block" n b]
                [(get-in pv [:spec :csi :volumeHandle]) (get-in pv [:spec :volumeMode]) (get-in pv [:spec :persistentVolumeReclaimPolicy]) (str (get-in pv [:spec :capacity :storage]))
                 (get-in pv [:spec :claimRef :namespace]) (get-in pv [:spec :claimRef :name]) (get-in pvc [:spec :volumeMode]) (get-in pvc [:spec :volumeName]) (str (get-in pvc [:spec :resources :requests :storage]))])))
    (check "manifest: the Job uses only those four claims" (= (set (map #(str % "-drive-verify-1") (keys gib))) (set (keep #(get-in % [:persistentVolumeClaim :claimName]) (:volumes ps)))))
    (check "manifest: extract sees the four devices where the script looks" (= (set (map #(vector % (str "/dev/verify-" %)) (keys gib))) (set (map (juxt :name :devicePath) (:volumeDevices (first cs))))))
    (check "manifest: only extract has block devices" (every? #(empty? (:volumeDevices %)) (rest cs)))
    (check "manifest: one shot, no SA token, no secrets" (and (= 0 (get-in job [:spec :backoffLimit])) (= "Never" (:restartPolicy ps)) (false? (:automountServiceAccountToken ps))
                                                             (empty? (filter :secret (:volumes ps))) (every? #(and (empty? (:envFrom %)) (empty? (filter :valueFrom (:env %)))) cs)))
    (check "manifest: every container drops all capabilities with a read-only root"
           (every? #(let [s (:securityContext %)] (and (false? (:privileged s)) (false? (:allowPrivilegeEscalation s)) (true? (:readOnlyRootFilesystem s)) (= ["ALL"] (get-in s [:capabilities :drop])) (nil? (get-in s [:capabilities :add])))) cs))
    (check "manifest: images are pinned by digest" (every? #(re-find #"@sha256:[0-9a-f]{64}$" (:image %)) cs))
    (check "manifest: the three apps are sidecars started after extract" (= [["extract" nil] ["alertmanager" "Always"] ["loki" "Always"] ["prometheus" "Always"]] (map (juxt :name :restartPolicy) (:initContainers ps))))
    (check "manifest: the apps listen on 127.0.0.1 only" (and (some #{"--web.listen-address=127.0.0.1:9093"} (:args (nth cs 1))) (some #{"--web.listen-address=127.0.0.1:9090"} (:args (nth cs 3)))
                                                             (= ["127.0.0.1" "127.0.0.1"] ((juxt :http_listen_address :grpc_listen_address) (:server (yaml/parse-string (slurp (str app "/verify-1522/loki.yml"))))))))
    ;; spec §7-7: 控えの時にまだ chunk へ書き出していなかった行も数える。既定(2 時間 41 分)だと、それより前の時間帯では WAL の分を見に行かない。
    (check "manifest: loki looks at the lines from the WAL for any time range" (= -1 (get-in (yaml/parse-string (slurp (str app "/verify-1522/loki.yml"))) [:ingester :query_store_max_look_back_period])))
    (check "manifest: NetworkPolicy denies all traffic of the Job pod" (= ["app == 'drive-verify-1522'" ["Ingress" "Egress"] nil nil "drive-verify-1522"]
                                                                          [(get-in np [:spec :selector]) (get-in np [:spec :types]) (get-in np [:spec :ingress]) (get-in np [:spec :egress]) (get-in job [:spec :template :metadata :labels :app])]))
    (check "manifest: no production volume is named" (not (re-find #"pvc-[0-9a-f]{8}-" (slurp (str app "/verify-1522-check.yaml")))))
    (check "manifest: the snapshot time is filled in" (re-matches #"\d{10}" (str (:value (first (filter #(= "SNAPSHOT_EPOCH" (:name %)) (:env (last cs))))))))
    ;; spec §7-7 の表: 抜き取る 9 日の 11:00 台（12:00 までの 1 時間）
    (check "manifest: the sampled days of the old logs are the nine of the spec"
           (= (map #(str % "T12:00:00Z") ["2026-10-13" "2026-10-22" "2026-11-05" "2026-11-13" "2026-11-30" "2026-12-10" "2026-12-20" "2026-12-25" "2026-12-29"])
              (map #(str (java.time.Instant/ofEpochSecond (parse-long %))) (str/split (str (:value (first (filter #(= "LOKI_PAST_EPOCHS" (:name %)) (:env (last cs)))))) #" "))))
    (check "manifest: renovate leaves the one-shot Job alone" (contains? off (str app "/verify-1522-check.yaml")))))
(println (if (zero? @failures) "ALL OK" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
