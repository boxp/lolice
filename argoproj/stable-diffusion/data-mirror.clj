#!/usr/bin/env bb
;; BOXP-1522（Obsidian Projects/codex-drive-backup/spec.md §7-6b）: ComfyUI と SD.Next のデータ（PVC sd-webui-data、
;; golyat-4 のディスクの上）のうち取り直せない物を、Longhorn の PVC sd-data-mirror へ写す。
;; その PVC を Longhorn の日次 drive-sd-data が暗号化 Drive へ backup する。元は読むだけ。
;;
;;   bb data-mirror.clj mirror <元> <写し先>   写して、HOLD_UNTIL まで待つ（巻を付けたままにするため）
;;   bb data-mirror.clj verify <写し先>        一覧と中身を照らす（隔離復元の確認にも使う）
;;
;; 写し先の中:
;;   data/              写した物（元と同じ相対パス）
;;   manifest.tsv       写した物の一覧。全部終わった時にだけ在る
;;   manifest.prev.tsv  写している間だけ在る、前回の一覧
;;   not-copied.tsv     写さなかった大きいモデルの一覧
;; 一覧の列: 種類(f/l/d) sha256 大きさ 更新時刻(ms) 権限 uid gid パス リンク先。パスのタブ・改行・\ は \t \n \\ と書く。
;;
;; ログは Loki に残るので、ファイルの名前は出さない（数と、失敗した時の置き場 2 段目までだけ）。
(ns data-mirror
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io IOException OutputStream]
           [java.nio.file Files LinkOption NoSuchFileException StandardCopyOption]
           [java.nio.file.attribute FileTime]
           [java.security DigestInputStream MessageDigest]
           [java.time Instant LocalDate LocalTime ZoneOffset]))

(def big-limit (* 100 1024 1024))
(def spare-bytes (* 1024 1024 1024))
(def model-dirs ["models/" "comfyui/models/"])
(def lora-dirs ["models/Lora/" "comfyui/models/loras/"])

(defn list-only?
  "写さず、一覧にだけ残す「大きいモデル」か。"
  ([entry] (list-only? big-limit entry))
  ([limit {:keys [path type size]}]
   (let [in? (fn [dirs] (some #(str/starts-with? path %) dirs))]
     (and (= "f" type) (>= size limit) (in? model-dirs) (not (in? lora-dirs))))))

(defn fail! [reason & [more]] (throw (ex-info (name reason) (merge {:reason reason} more))))

;; --- 元と写し先を読む ---
(def no-follow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn stat
  "パスの種類・大きさ・時刻・権限。無ければ nil。在るのに見られない時は例外（無い物と間違えて飛ばさないため）。"
  [path]
  (try
    (let [a (Files/readAttributes (fs/path path) "unix:mode,uid,gid,size,lastModifiedTime,isRegularFile,isDirectory,isSymbolicLink" no-follow)
          type (cond (get a "isRegularFile") "f" (get a "isSymbolicLink") "l" (get a "isDirectory") "d" :else "o")]
      {:type type
       :size (if (= "f" type) (get a "size") 0)
       :mtime (.toMillis ^FileTime (get a "lastModifiedTime"))
       :mode (bit-and (get a "mode") 07777)
       :uid (get a "uid") :gid (get a "gid")
       :target (when (= "l" type) (str (fs/read-link path)))})
    (catch NoSuchFileException _ nil)))

(defn scan
  "dir の下の全部。親が子より先に来る。"
  [dir]
  (let [found (atom [])
        rel #(str (fs/relativize dir %))
        add (fn [path] (when-let [s (stat path)] (swap! found conj (assoc s :path (rel path)))) :continue)]
    (when (fs/directory? dir)
      (fs/walk-file-tree dir {:pre-visit-dir (fn [d _] (if (= "" (rel d)) :continue (add d)))
                              :visit-file (fn [f _] (add f))
                              :visit-file-failed (fn [f e] (if (instance? NoSuchFileException e) :continue (fail! :io {:path (rel f) :cause (class e)})))}))
    (vec (sort-by :path @found))))

(defn same-file? [a b]
  (and (some? a) (some? b) (= (select-keys a [:type :size :mtime]) (select-keys b [:type :size :mtime]))))

(defn sha256
  "src の sha256。out があれば、読みながら同じ中身をそこへ書く。"
  ([src] (sha256 src (OutputStream/nullOutputStream)))
  ([src out]
   (let [md (MessageDigest/getInstance "SHA-256")]
     (with-open [in (DigestInputStream. (io/input-stream (fs/file src)) md)]
       (io/copy in out :buffer-size (* 1024 1024)))
     (apply str (map #(format "%02x" %) (.digest md))))))

;; --- 一覧 ---
(defn escape [s] (str/escape s {\\ "\\\\" \tab "\\t" \newline "\\n"}))
(defn unescape [s] (str/replace s #"\\(.)" #(get {"t" "\t" "n" "\n"} (second %) (second %))))

(defn ->line [{:keys [type sha size mtime mode uid gid path target]}]
  (str/join "\t" [type (or sha "-") size mtime (format "%o" mode) uid gid (escape path) (escape (or target ""))]))

(defn read-rows
  "一覧をパス → 行の map にする。無ければ nil。"
  [file]
  (when (fs/exists? file)
    (into {} (for [line (str/split-lines (slurp (fs/file file))) :when (seq line)
                   :let [[type sha size mtime mode uid gid path target] (str/split line #"\t" -1)
                         path (unescape path)]]
               [path {:type type :sha sha :size (parse-long size) :mtime (parse-long mtime) :mode (Integer/parseInt mode 8)
                      :uid (parse-long uid) :gid (parse-long gid) :path path :target (when (= "l" type) (unescape target))}]))))

;; --- 写す ---
(defn mirror!
  "src を dst へ写し、数えた結果を返す。続けられない時は ex-info（:reason）を投げる。
  :min-files は、前回の半分未満に減っていても写してよいファイルの数（nil なら許さない）。
  :before-step は写し先を変える直前、:before-read は 1 個の状態を見てから読み始めるまでの間に呼ぶ（どちらもテスト用）。"
  [{:keys [src dst min-files usable before-step before-read big-bytes]
    :or {before-step (fn [_]) before-read (fn [_]) big-bytes big-limit}}]
  (let [usable (or usable #(.getUsableSpace (fs/file dst)))
        data (fs/path dst "data") tmp (fs/path dst "tmp") part (fs/path tmp "part")
        manifest (fs/path dst "manifest.tsv") prev-manifest (fs/path dst "manifest.prev.tsv") listing (fs/path dst "not-copied.tsv")
        at (fn [root e] (fs/path root (:path e)))
        total (fn [k rows] (reduce + 0 (map k rows)))
        sync! #(p/shell "sync" "-f" (str dst))
        move! (fn [from to]
                (before-step :move)
                (Files/move from to (into-array StandardCopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING])))
        remove! (fn [path] (when (stat path) (before-step :remove) (fs/delete-tree path {:force true})))
        write-rows! (fn [file rows] (spit (fs/file part) (str/join (map #(str (->line %) "\n") rows))) (move! part file))
        entries (remove #(= "o" (:type %)) (scan src))
        {listed true wanted false} (group-by #(boolean (list-only? big-bytes %)) entries)
        files (filter #(= "f" (:type %)) wanted)
        prev (or (read-rows manifest) (read-rows prev-manifest))
        prev-files (count (filter #(= "f" (:type %)) (vals prev)))
        prev-listed (read-rows listing)
        have (into {} (map (juxt :path identity)) (scan data))
        to-copy (remove #(same-file? % (have (:path %))) files)]
    ;; 写す前に止まる条件。ここまでは写し先に何も書いていない。
    (when (empty? files) (fail! :source-empty))
    (when (and (< (* 2 (count files)) prev-files) (not (and min-files (>= (count files) min-files))))
      (fail! :source-shrunk {:files (count files) :previous prev-files}))
    (let [need (+ spare-bytes (total :size to-copy)) free (usable)]
      (when (< free need) (fail! :no-space {:need need :usable free})))

    ;; 一覧を先に外す。これが戻るまでの写しは「途中」。
    (when (fs/exists? manifest) (move! manifest prev-manifest))
    (remove! tmp)
    (fs/create-dirs tmp)
    (fs/create-dirs data)
    ;; 元から消えた物と、種類が変わった物を消す（同じ名前の置き場を空けるため、写すより先）。
    (let [want (into {} (map (juxt :path :type)) wanted)]
      (doseq [{:keys [path type]} (vals have) :when (not= type (want path))] (remove! (fs/path data path))))
    (doseq [d wanted :when (and (= "d" (:type d)) (not (fs/exists? (at data d))))] (before-step :dir) (fs/create-dirs (at data d)))

    (let [unstable (atom 0)
          copy-once! (fn [e]
                       (let [from (at src e) before (stat from)]
                         (before-read (:path e))
                         (let [sha (with-open [out (io/output-stream (fs/file part))] (sha256 from out))]
                           (Files/setAttribute part "unix:mode" (int (:mode before)) no-follow)
                           (Files/setLastModifiedTime part (FileTime/fromMillis (:mtime before)))
                           ;; 大きさは、読めた分（追記されている最中だと before と違う）。
                           [(assoc before :path (:path e) :sha sha :size (fs/size part)) (same-file? before (stat from))])))
          copy! (fn [e]
                  (let [[row stable?] (copy-once! e)
                        [row stable?] (if stable? [row true] (copy-once! e))]
                    ;; 2 回目も変わった物は、読めた分を写す。動き続けるログや DB が 1 つあるだけで全部の backup を止めないため
                    ;; （ほかの巻の控えも、書きかけのファイルをそのまま含む）。数は unstable に出す。
                    (when-not stable? (swap! unstable inc))
                    (move! part (at data e))
                    row))
          sha-of (fn [known e path] (let [k (get known (:path e))] (if (same-file? k e) (:sha k) (sha256 path))))
          ;; 見つけた後で消えた（またはファイルでなくなった）物は、無かった物として扱う。読めない・書けないは失敗。
          row! (fn [f e]
                 (try (f e)
                      (catch IOException x
                        (if (= (:type e) (:type (stat (at src e))))
                          (fail! :io {:path (:path e) :cause (class x)})
                          (do (remove! (at data e)) nil)))))
          rows (into [] (keep (partial row! (fn [e]
                                              (case (:type e)
                                                "d" e
                                                "l" (do (when-not (= (:target e) (:target (have (:path e))))
                                                          (remove! (at data e))
                                                          (before-step :link)
                                                          (fs/create-sym-link (at data e) (:target e)))
                                                        e)
                                                "f" (if (same-file? e (have (:path e)))
                                                      (assoc e :sha (sha-of prev e (at data e)))
                                                      (copy! e))))))
                     wanted)
          listed-rows (into [] (keep (partial row! (fn [e] (before-read (:path e)) (assoc e :sha (sha-of prev-listed e (at src e)))))) listed)]
      (write-rows! listing listed-rows)
      (sync!)
      (write-rows! manifest rows)
      (remove! prev-manifest)
      (sync!)
      {:files (count (filter #(= "f" (:type %)) rows)) :bytes (total :size rows)
       :copied (count to-copy) :copied-bytes (total :size to-copy) :kept (- (count files) (count to-copy))
       :listed (count listed-rows) :listed-bytes (total :size listed-rows) :unstable @unstable})))

(defn verify
  "dst の一覧と data/ の中身を照らす。:bad は中身・大きさ・リンク先が違う数、:missing は無い数、:extra は一覧に無い数。"
  [dst]
  (let [data (fs/path dst "data")
        rows (or (read-rows (fs/path dst "manifest.tsv")) (fail! :no-manifest))
        have (into {} (map (juxt :path identity)) (scan data))
        judge (fn [{:keys [path type] :as row}]
                (let [h (have path)]
                  (cond (nil? h) :missing
                        (not= [type (:size row) (:target row)] [(:type h) (:size h) (:target h)]) :bad
                        (and (= "f" type) (not= (:sha row) (sha256 (fs/path data path)))) :bad
                        :else :ok)))]
    (merge {:ok 0 :bad 0 :missing 0} (frequencies (map judge (vals rows)))
           {:extra (count (remove rows (keys have)))
            :files (count (filter #(= "f" (:type %)) (vals rows))) :bytes (reduce + 0 (map :size (vals rows)))})))

;; --- コマンド ---
(defn today-at [hhmm] (.toInstant (.atTime (LocalDate/now ZoneOffset/UTC) (LocalTime/parse hhmm)) ZoneOffset/UTC))
(defn line [& kvs] (println (str/join " " (for [[k v] (partition 2 kvs)] (str k "=" v)))) (flush))
(defn counts [m & ks] (mapcat (fn [k] [(str/replace (name k) "-" "_") (get m k)]) ks))

(defn until-ms [^Instant t] (max 0 (- (.toEpochMilli t) (System/currentTimeMillis))))

(defn stop-at!
  "done が来ないまま deadline になったら、何の途中でも、その場で失敗として終わる。
  終われば巻が外れるので、08:30 の backup に途中の写しが入らない。"
  [deadline done]
  (future (when (= :late (deref done (until-ms deadline) :late))
            (line "MIRROR state" "failed" "reason" "too-late")
            (System/exit 1))))

(defn mirror-and-hold! [src dst]
  (let [started (System/currentTimeMillis)
        deadline (today-at (System/getenv "COPY_UNTIL"))
        hold (today-at (System/getenv "HOLD_UNTIL"))
        done (promise)
        _ (when-not (.isBefore (Instant/now) deadline) (fail! :too-late))
        _ (stop-at! deadline done)
        r (mirror! {:src src :dst dst
                    :min-files (some-> (System/getenv "ALLOW_FILES_DOWN_TO") parse-long)})]
    (deliver done true)
    (apply line "MIRROR state" "done"
           (concat (counts r :files :bytes :copied :copied-bytes :kept :listed :listed-bytes :unstable)
                   ["seconds" (quot (- (System/currentTimeMillis) started) 1000)]))
    (Thread/sleep (until-ms hold))
    (line "MIRROR state" "released")))

(defn verify! [dst]
  (let [r (verify dst) ok? (every? zero? ((juxt :bad :missing :extra) r))]
    (apply line "VERIFY state" (if ok? "ok" "ng") (counts r :files :bytes :ok :bad :missing :extra))
    (if ok? 0 1)))

(defn -main [mode & args]
  (try
    (case mode
      "mirror" (apply mirror-and-hold! args)
      "verify" (let [code (apply verify! args)] (when (pos? code) (System/exit code))))
    (catch Exception e
      ;; 例外の文にはファイルの名前が入り得るので出さない。
      (let [{:keys [reason path cause] :as d} (ex-data e)]
        (apply line (str (str/upper-case mode) " state") "failed" "reason" (name (or reason :unexpected))
               (concat (when path ["dir" (str/join "/" (take 2 (butlast (str/split path #"/"))))])
                       (when-let [c (or cause (when-not reason (class e)))] ["cause" (.getSimpleName ^Class c)])
                       (mapcat (fn [k] (when (k d) [(name k) (k d)])) [:files :previous :need :usable])))
        (System/exit 1)))))

(when (= *file* (System/getProperty "babashka.file")) (apply -main *command-line-args*))
