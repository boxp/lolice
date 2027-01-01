#!/usr/bin/env bb
;; BOXP-1528（Obsidian Projects/codex-drive-backup/spec.md §7-7b）: 隔離復元した 13 巻の検査の後半。
;; 前半（extract.sh）が取り出した物を、同じ Pod で動く本物の clickhouse・minio・grafana（127.0.0.1 だけ）と、ファイルの読み取りで確かめる。
;; 本番の同じ時刻の数との比較は、担当が手元でする。ここで不合格にするのは、読めない・壊れている・空の時だけ。
;; 出すのは巻の名前・時刻・数だけ。ファイル名・中身・エラーの文は出さない（Pod のログは Loki の閲覧範囲に届く）。
(ns check
  (:require [babashka.fs :as fs] [babashka.http-client :as http] [babashka.process :as p]
            [cheshire.core :as json] [clojure.edn :as edn] [clojure.java.io :as io] [clojure.string :as str]))

(def out (or (System/getenv "VERIFY_OUT") "/extract"))
(defn wait-seconds [] (parse-long (or (System/getenv "READY_SECONDS") "600")))
(defn line [& kvs] (str/join " " (for [[k v] (partition 2 kvs)] (str (name k) "=" v))))
(defn files [dir ext] (filter #(and (fs/regular-file? %) (str/ends-with? (str/lower-case (fs/file-name %)) ext)) (map str (file-seq (io/file dir)))))
(defn tally
  "全部に ok? を当てて、[合否 数の行]。1 個も無ければ empty、1 個でもだめなら bad。"
  [xs ok?]
  (let [bad (count (remove #(try (ok? %) (catch Exception _ false)) xs)) n (count xs)]
    [(cond (zero? n) "empty" (pos? bad) "bad" :else "done") (line :files n :bad bad)]))
(defn ready? [url]
  (loop [n (wait-seconds)]
    (cond (= 200 (try (:status (http/get url {:throw false :timeout 5000})) (catch Exception _ nil))) true
          (pos? n) (do (Thread/sleep 1000) (recur (dec n)))
          :else false)))

;; --- ファイル ---
(defn json-ok? [f] (some? (json/parse-string (slurp f))))
(defn u32 [^bytes b i] (reduce (fn [n k] (+ (* 256 n) (bit-and 255 (aget b (+ i k))))) 0 [3 2 1 0]))
(defn inflated-size [^bytes b from]
  (with-open [in (java.util.zip.InflaterInputStream. (java.io.ByteArrayInputStream. b from (- (alength b) from)))]
    (let [o (java.io.ByteArrayOutputStream.)] (io/copy in o) (.toByteArray o))))
(defn sav-ok?
  "Palworld のセーブの先頭 12 バイト: 展開後の大きさ・圧縮後の大きさ・PlZ か PlM・種類。PlZ（zlib）は最後まで展開して大きさを照らす。
  PlM は展開する道具が無いので、圧縮後の大きさがファイルの大きさと合うかだけを見る。"
  [f]
  (let [b (fs/read-all-bytes f) magic (String. b 8 3 "ISO-8859-1") body (- (alength b) 12)
        [full packed] [(u32 b 0) (u32 b 4)] kind (char (aget b 11))]
    (case [magic kind]
      ["PlZ" \1] (and (= packed body) (= full (alength ^bytes (inflated-size b 12))))
      ["PlZ" \2] (let [once (inflated-size b 12)] (and (= packed (alength ^bytes once)) (= full (alength ^bytes (inflated-size once 0)))))
      ["PlM" \1] (= packed body)
      false)))
(defn ledger-records [f] (count (:records (edn/read-string (slurp f)))))

;; --- clickhouse ---
(def ch-url (or (System/getenv "CH_URL") "http://127.0.0.1:8123"))
(defn ch [sql] (str/trim (:body (http/post (str ch-url "/?user=langfuse") {:body sql :timeout 600000}))))
(defn rows [s] (map #(str/split % #"\t") (remove str/blank? (str/split-lines s))))
(defn clickhouse [snapshot]
  (if-not (ready? (str ch-url "/ping")) ["not_ready" ""]
    (let [tables (rows (ch "SELECT database, name FROM system.tables WHERE engine LIKE '%MergeTree' AND database NOT IN ('system', 'information_schema', 'INFORMATION_SCHEMA') FORMAT TSV"))
          bad (remove (fn [[d t]] (= "1" (ch (format "CHECK TABLE `%s`.`%s` SETTINGS check_query_single_value_result = 1" d t)))) tables)
          n (parse-long (ch "SELECT sum(rows) FROM system.parts WHERE active AND database NOT IN ('system')"))
          broken (parse-long (ch "SELECT count() FROM system.detached_parts WHERE reason LIKE 'broken%'"))
          ;; 控えの 48〜24 時間前。新しい時間帯は、後から届いた記録で本番の数が変わるので使わない。
          hour (* 3600 (quot snapshot 3600)) from (- hour (* 48 3600)) to (- hour (* 24 3600))
          hours (rows (ch (format "SELECT toUnixTimestamp(toStartOfHour(start_time)) AS h, uniqExact(observation_id) FROM default.ai_ops_usage_v1 WHERE start_time >= toDateTime(%d) AND start_time < toDateTime(%d) GROUP BY h ORDER BY h FORMAT TSV" from to)))]
      (doseq [[h c] hours] (println "CH-HOUR" (line :t h :calls c)))
      [(cond (or (empty? tables) (zero? n) (empty? hours)) "empty" (or (seq bad) (pos? broken)) "bad" :else "done")
       (line :tables (count tables) :bad (count bad) :broken_parts broken :rows n :hours (count hours))])))

;; --- minio ---
(def s3-url (or (System/getenv "S3_URL") "http://127.0.0.1:9000"))
(defn s3-curl [& args]
  (apply p/shell {:out :string :err :string :in (or (:in (first args)) "")} "curl" "-sS" "--max-time" "900" "--aws-sigv4" "aws:amz:us-east-1:s3"
         "--user" (str (System/getenv "MINIO_ROOT_USER") ":" (System/getenv "MINIO_ROOT_PASSWORD")) (if (map? (first args)) (rest args) args)))
(defn s3-list
  "一覧の応答。HTTP のエラーと、一覧の形でない・途中で切れた応答は、空の一覧とみなさずに例外にする。"
  [root url]
  (let [xml (:out (s3-curl "--fail" url))]
    (when-not (and (str/includes? xml (str "<" root)) (str/ends-with? (str/trim xml) (str "</" root ">"))) (throw (ex-info "not a listing" {})))
    xml))
(defn tags [xml t] (map second (re-seq (re-pattern (str "<" t ">([^<]*)</" t ">")) xml)))
(defn objects [bucket]
  (loop [token nil acc []]
    (let [xml (s3-list "ListBucketResult" (str s3-url "/" bucket "?list-type=2&encoding-type=url&max-keys=1000" (when token (str "&continuation-token=" (java.net.URLEncoder/encode token "UTF-8")))))
          acc (into acc (map vector (map #(str/replace % "+" "%20") (tags xml "Key")) (map parse-long (tags xml "Size"))))]
      (case (first (tags xml "IsTruncated"))
        "true" (recur (or (first (tags xml "NextContinuationToken")) (throw (ex-info "no token" {}))) acc)
        "false" acc
        (throw (ex-info "no end mark" {}))))))
(defn minio []
  (if-not (ready? (str s3-url "/minio/health/ready")) ["not_ready" ""]
    ;; 全部の物を 1 回ずつ読む。MinIO は読む時に中身を照らし、壊れていれば途中で切るか、エラーを返す。
    (let [results (for [b (tags (s3-list "ListAllMyBucketsResult" s3-url) "Name")
                        part (partition-all 1000 (objects b))
                        :let [cfg (str/join (for [[k _] part] (format "url = \"%s/%s/%s\"\noutput = \"/dev/null\"\n" s3-url b k)))
                              got (map #(mapv parse-long (str/split % #" "))
                                       (str/split-lines (:out (p/shell {:out :string :err :string :continue true :in (str cfg "write-out = \"%{http_code} %{size_download}\\n\"\n")}
                                                                       "curl" "-sS" "--max-time" "900" "--aws-sigv4" "aws:amz:us-east-1:s3" "--user"
                                                                       (str (System/getenv "MINIO_ROOT_USER") ":" (System/getenv "MINIO_ROOT_PASSWORD")) "--config" "-"))))]
                        [[_ size] r] (map vector part (concat got (repeat nil)))]
                    [size (= [200 size] r)])
          bad (count (remove second results))]
      [(cond (empty? results) "empty" (pos? bad) "bad" :else "done")
       (line :objects (count results) :bad bad :bytes (reduce + (map first results)))])))

;; --- grafana ---
(def grafana-url (or (System/getenv "GRAFANA_COPY_URL") "http://127.0.0.1:3000"))
(def grafana-stats {:dashboards "grafana_stat_totals_dashboard" :folders "grafana_stat_totals_folder"
                    :annotations "grafana_stat_totals_annotations" :alert_rules "grafana_stat_totals_alert_rules"})
(defn metric
  "exposition の行から、その指標の値の最大（ラベル違いは今の版だけが 0 でない）。"
  [body m]
  (some->> (str/split-lines body) (keep #(second (re-matches (re-pattern (str m "(?:\\{[^}]*\\})? ([0-9.e+]+)")) %)))
           seq (map #(long (Double/parseDouble %))) (reduce max)))
(defn grafana []
  (if-not (ready? (str grafana-url "/api/health")) ["not_ready" ""]
    ;; 数は起動の少し後に入る。ダッシュボードの数が出るまで待つ。
    (loop [n (wait-seconds)]
      (let [body (:body (http/get (str grafana-url "/metrics")))
            stats (into (sorted-map) (map (fn [[k m]] [k (or (metric body m) 0)])) grafana-stats)]
        (if (and (zero? (:dashboards stats)) (pos? n)) (do (Thread/sleep 1000) (recur (dec n)))
            [(if (pos? (:dashboards stats)) "done" "empty") (apply line (mapcat identity stats))])))))

;; --- まとめ ---
(defn checks
  "巻の名前 → 検査。無い巻は、前半（fsck と使用量）だけで終わり。"
  [snapshot]
  {"studio-data" #(tally (files % ".json") json-ok?)
   "palserver" #(tally (files % ".sav") sav-ok?)
   "palserver-2" #(tally (files % ".sav") sav-ok?)
   "dora-metrics" #(let [n (ledger-records (str % "/ledger.edn"))] [(if (pos? n) "done" "empty") (line :records n)])
   "langfuse-clickhouse" (fn [_] (clickhouse snapshot))
   "langfuse-minio" (fn [_] (minio))
   "grafana" (fn [_] (grafana))})
(defn check-volume [snapshot v]
  (let [[code detail]
        (cond (not (fs/exists? (str out "/" v ".ok"))) ["not_extracted" ""]
              ;; postgres は postgres.sh が先に見て、結果の行を残している
              (= v "langfuse-postgres") (let [f (str out "/" v ".result") m (when (fs/exists? f) (re-find #"code=(\S+)(.*)" (slurp f)))]
                                          (if m [(m 1) (str/trim (m 2))] ["no_result" ""]))
              :else (if-let [f ((checks snapshot) v)]
                      (try (f (str out "/" v)) (catch Exception e ["error" (line :type (.getSimpleName (class e)))]))
                      ["done" ""]))]
    (println (str/trim (str "CHECK " (line :vol v :code code) " " detail)))
    (flush)
    (= "done" code)))
(defn -main []
  (let [vs (str/split (System/getenv "VERIFY_VOLUMES") #"\s+")
        snapshot (.getEpochSecond (java.time.Instant/parse (System/getenv "SNAPSHOT_AT")))
        bad (doall (remove #(check-volume snapshot %) vs))]
    (println "CHECK" (line :vol "all" :code (if (empty? bad) "done" "failed") :volumes (count vs) :failed (count bad)))
    (System/exit (if (empty? bad) 0 1))))
(when (= *file* (System/getProperty "babashka.file")) (-main))
