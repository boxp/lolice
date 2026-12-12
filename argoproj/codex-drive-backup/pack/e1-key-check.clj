#!/usr/bin/env bb
;; BOXP-1173 E1（Obsidian Projects/codex-drive-backup/spec.md §6-5a）: 本人が入れ直した復元鍵 K
;; （Secret drive-backup-restic-e1）だけから、Drive 上の Longhorn の置き場を復号して読めることを 1 回確かめる。
;; クラスタ内に残っている K（drive-backup-restic）もアダプタ codex-pack も使わない。
;; Drive へは読むだけ（rclone lsjson / cat）。K・導出した鍵・obscure した値は出力しない。
;; 最後に E1-KEY-CHECK {json} を 1 行出す。
(ns e1-key-check
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.security MessageDigest]))

;; 鍵の導出と crypt 設定はアダプタの init と同じコードを使う（§5-2 の規則を二重に持たない）。
(load-file (str (.getParent (io/file *file*)) "/codex-pack-init.clj"))

(def derive-keys codex-pack-init/derive-keys)
(def obscure codex-pack-init/obscure)
(def crypt-conf codex-pack-init/crypt-conf)
(def longhorn-folder codex-pack-init/longhorn-folder)

;; 日次の世代整理は削除だけの索引を続けて書くので、新しい方から多めに見る（1 つ読むのは小さな JSON 1 個）。
(def max-idx-tries 50)

(defn conf-path [] (or (System/getenv "CONF_PATH") "/conf/rclone.conf"))
(defn rclone-bin [] (or (System/getenv "RCLONE") "/rbin/rclone"))

(defn out! [m] (println (str "E1-KEY-CHECK " (json/generate-string m))) (flush))
(defn fail! [exit m] (out! (assoc m :ok false)) (System/exit exit))

(defn parse-json [s] (try (json/parse-string s) (catch Exception _ nil)))

(defn ls
  "dir の下のファイルの相対パス。失敗は nil。"
  [dir]
  (let [r (p/shell {:out :string :err :string :continue true}
                   (rclone-bin) "lsjson" (str "gdc:" dir) "-R" "--files-only" "--config" (conf-path))
        v (when (zero? (:exit r)) (parse-json (:out r)))]
    (when (sequential? v) (vec (keep #(get % "Path") v)))))

(defn cat-bytes
  "ファイル（off・len があればその範囲）の中身。失敗は nil。"
  ^bytes [path & [off len]]
  (let [args (cond-> [(rclone-bin) "cat" (str "gdc:" path)]
               len (into ["--offset" (str off) "--count" (str len)])
               true (into ["--config" (conf-path)]))
        r (apply p/shell {:out :bytes :err :string :continue true} args)]
    (when (zero? (:exit r)) (:out r))))

(defn sha256-hex [^bytes bs]
  (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest (MessageDigest/getInstance "SHA-256") bs))))

(defn volume-cfg
  "meta の一覧から volume の volume.cfg のパス（meta/ から）を探す。"
  [paths volume]
  (first (filter #(re-matches (re-pattern (str "backupstore/volumes/[^/]+/[^/]+/"
                                               (java.util.regex.Pattern/quote volume) "/volume\\.cfg"))
                              %)
                 paths)))

(defn seg-seq [path] (some-> (re-matches #"^(\d{10})\.json$" path) second parse-long))

(defn first-block
  "新しい索引から順に max-idx-tries 個まで見て、add があり、その pack が現存する（packs にある）最初の索引の
  先頭ブロック {:pack :off :len :sha}。compaction で消えた pack を指す古い add は飛ばす。"
  [idx-paths packs]
  (some (fn [path]
          (let [seg (some-> (cat-bytes (str "idx/" path)) (String. "UTF-8") parse-json)
                [_ off len sha] (first (get seg "add"))
                pack (get seg "pack")]
            (when (and (string? pack) (contains? packs (str pack ".pack")) (integer? off) (integer? len) (pos? len) (string? sha))
              {:pack pack :off off :len len :sha sha})))
        (take max-idx-tries (sort-by seg-seq > (filter seg-seq idx-paths)))))

(defn -main []
  (let [k (str/trim (or (System/getenv "E1_K") ""))
        volumes (vec (remove str/blank? (map str/trim (str/split (or (System/getenv "E1_VOLUMES") "") #","))))
        ks (try (derive-keys k) (catch Exception _ nil))]
    (when-not ks (fail! 21 {:code "no_key"}))
    (let [op (obscure (:password ks)) os (obscure (:salt ks))]
      (when-not (and op os) (fail! 22 {:code "obscure_failed"}))
      (let [f (io/file (conf-path))]
        (spit f (crypt-conf (str "gd:" longhorn-folder) op os))
        (.setReadable f false false) (.setReadable f true true)))
    ;; 1. meta の一覧を復号できる
    (let [meta (ls "meta")]
      (when (empty? meta) (fail! 30 {:code "meta_unreadable"}))
      ;; 2. volume ごとの volume.cfg
      (when (empty? volumes) (fail! 31 {:code "cfg_missing" :volume nil}))
      (doseq [v volumes]
        (let [path (volume-cfg meta v)]
          (when-not path (fail! 31 {:code "cfg_missing" :volume v}))
          (let [cfg (some-> (cat-bytes (str "meta/" path)) (String. "UTF-8") parse-json)]
            (when-not (map? cfg) (fail! 31 {:code "cfg_missing" :volume v}))
            (when-not (= v (get cfg "Name")) (fail! 31 {:code "cfg_mismatch" :volume v})))))
      ;; 3. 索引とブロック 1 個
      (let [idx (filter seg-seq (or (ls "idx") []))
            blk (when (seq idx) (first-block idx (set (or (ls "packs") []))))]
        (when-not blk (fail! 32 {:code "idx_unreadable" :idx_segments (count idx)}))
        (let [bs (cat-bytes (str "packs/" (:pack blk) ".pack") (:off blk) (:len blk))]
          (when-not bs (fail! 33 {:code "block_unreadable"}))
          (when-not (and (= (:len blk) (alength bs)) (= (:sha blk) (sha256-hex bs)))
            (fail! 33 {:code "block_mismatch"})))
        (out! {:ok true :code "done" :volumes (count volumes) :cfg_ok (count volumes)
               :idx_segments (count idx) :block_sha_ok true})))))

(when (= *file* (System/getProperty "babashka.file")) (-main))
