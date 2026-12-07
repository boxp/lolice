#!/usr/bin/env bb
;; BOXP-1078 案D 本番（Obsidian Projects/codex-drive-backup/spec.md §5-2・§5-3）: アダプタ codex-pack の
;; 起動前に 1 回だけ動く init。
;; 1. Drive の容量を確かめる（空き 4 TB 以上・本番の 2 つの置き場の合計 1.8 TB 以下。不明は不可）。
;; 2. 本人保管の復元鍵 K（drive-backup-restic）から crypt の password / salt を HMAC-SHA256 で導出する。
;; 3. rclone obscure を通した crypt 設定をメモリ上の /conf/rclone.conf にだけ書く。
;; K・導出した鍵・obscure した値は出力しない。最後に CODEX-PACK-INIT {json} を 1 行出す。
(ns codex-pack-init
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [javax.crypto Mac]
           [javax.crypto.spec SecretKeySpec]))

(def labels
  {:password "boxp1078/codex-longhorn/crypt-password/v1"
   :salt "boxp1078/codex-longhorn/crypt-salt/v1"})

(def min-free 4000000000000)
(def max-used 1800000000000)
(def longhorn-folder "boxp1078-codex-longhorn")
(def restic-folder "boxp1078-codex-restic")

(defn hmac-hex
  "HMAC-SHA256(key, msg) の小文字 16 進（openssl dgst -sha256 -hmac key と同じ）。"
  [^String k ^String msg]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac (SecretKeySpec. (.getBytes k "UTF-8") "HmacSHA256"))
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.doFinal mac (.getBytes msg "UTF-8"))))))

(defn derive-keys [k]
  (when (str/blank? k) (throw (ex-info "no key" {:code "no_key"})))
  {:password (hmac-hex k (:password labels))
   :salt (hmac-hex k (:salt labels))})

(defn capacity-verdict
  "free: rclone about の空き（nil=不明）、sizes: 置き場ごとの bytes（nil=不明、0=置き場なし）。"
  [{:keys [free sizes]}]
  (let [used (when (every? number? sizes) (reduce + 0 sizes))]
    (cond
      (not (number? free)) {:ok false :code "about_failed"}
      (nil? used) {:ok false :code "size_failed"}
      (< free min-free) {:ok false :code "free_low" :free free :used used}
      (> used max-used) {:ok false :code "over_cap" :free free :used used}
      :else {:ok true :code "ok" :free free :used used})))

(defn crypt-conf [remote obscured-password obscured-salt]
  (str "[gdc]\n"
       "type = crypt\n"
       "remote = " remote "\n"
       "filename_encryption = standard\n"
       "directory_name_encryption = true\n"
       "password = " obscured-password "\n"
       "password2 = " obscured-salt "\n"))

(defn rclone [& args]
  (apply p/shell {:out :string :err :string :continue true}
         (or (System/getenv "RCLONE") "/rbin/rclone") args))

(defn obscure [s]
  (let [r (p/shell {:in s :out :string :err :string :continue true}
                   (or (System/getenv "RCLONE") "/rbin/rclone") "obscure" "-")]
    (when (zero? (:exit r)) (str/trim (:out r)))))

(defn parse-json [s] (try (json/parse-string s true) (catch Exception _ nil)))

(defn drive-free []
  (let [r (rclone "about" "gd:" "--json")]
    (when (zero? (:exit r)) (let [v (:free (parse-json (:out r)))] (when (number? v) v)))))

(defn folder-bytes
  "置き場が無ければ 0。一覧・size に失敗したら nil（不明）。"
  [folder]
  (let [d (rclone "lsjson" "gd:" "--dirs-only")]
    (when (zero? (:exit d))
      (let [dirs (parse-json (:out d))]
        (when (sequential? dirs)
          (if (some #(= folder (:Name %)) dirs)
            (let [r (rclone "size" (str "gd:" folder) "--json")]
              (when (zero? (:exit r)) (let [v (:bytes (parse-json (:out r)))] (when (number? v) v))))
            0))))))

(defn out! [m] (println (str "CODEX-PACK-INIT " (json/generate-string m))) (flush))

(defn -main []
  (let [cap (capacity-verdict {:free (drive-free)
                               :sizes [(folder-bytes longhorn-folder) (folder-bytes restic-folder)]})]
    (when-not (:ok cap) (out! (assoc cap :step "capacity")) (System/exit 20))
    (let [ks (try (derive-keys (System/getenv "CODEX_PACK_K")) (catch Exception _ nil))]
      (when-not ks (out! {:ok false :step "derive" :code "no_key"}) (System/exit 21))
      (let [op (obscure (:password ks)) os (obscure (:salt ks))]
        (when-not (and op os) (out! {:ok false :step "obscure" :code "obscure_failed"}) (System/exit 22))
        (let [f (io/file (or (System/getenv "CONF_PATH") "/conf/rclone.conf"))]
          (spit f (crypt-conf (str "gd:" longhorn-folder) op os))
          (.setReadable f false false) (.setReadable f true true)
          (out! (assoc cap :step "done")))))))

(when (= *file* (System/getProperty "babashka.file")) (-main))
