#!/usr/bin/env bb
;; BOXP-1539（Obsidian Projects/codex-drive-backup/spec.md §7-7c）: 控えの前の台帳と、戻した側の台帳（どちらも home-manifest.c）を
;; inode ごとに突き合わせる。判定は仕様の「台帳との照合」の表。ログに出すのは数・inode の番号・決まった語だけ。
;; 使い方: bb home-compare.clj <控えの前の台帳> <戻した側の台帳> <控えの前の台帳の sha256>
(require '[babashka.fs :as fs])
(import '[java.nio ByteBuffer] '[java.util Arrays])

(def min-same 0.9) ; 「同じ」が台帳のこの割合に届かなければ、証拠が足りない（件数と量の両方）
(def max-bad-lines 100)

(defn finish [code & more]
  (println (apply str "HOME-MAN code=" code more))
  (System/exit (if (= code "done") 0 1)))

(defn sha256 [bs] (apply str (map #(format "%02x" %) (.digest (java.security.MessageDigest/getInstance "SHA-256") bs))))

(defn load-manifest
  "形が合わなければ nil。"
  [f]
  (when (fs/regular-file? f)
    (let [bs (fs/read-all-bytes f)]
      (when (and (>= (alength bs) 64) (Arrays/equals bs 0 8 (.getBytes "HOMEMAN1") 0 8))
        (let [b (ByteBuffer/wrap bs)]
          ;; 記録の後ろに SQLite の一覧が続く（home-sqlite.py が使う）
          (when (<= 0 (.getLong b 8) (dec (quot (alength bs) 64))) {:bs bs :b b :n (.getLong b 8) :made (.getLong b 16)}))))))

(let [[ledger-file restored-file ledger-sha] *command-line-args*
      ledger (load-manifest ledger-file)]
  (when-not (and ledger (= ledger-sha (sha256 (:bs ledger)))) (finish "manifest" " side=ledger"))
  (let [restored (or (load-manifest restored-file) (finish "manifest" " side=restored"))
        ^ByteBuffer lb (:b ledger) ^ByteBuffer rb (:b restored) lbs (:bs ledger) rbs (:bs restored)
        ln (:n ledger) rn (:n restored)
        kind (fn [^ByteBuffer b o] (case (bit-and 0xf000 (.getInt b (+ o 32))) 0x8000 "file" 0x4000 "dir" 0xa000 "link" "other"))
        counts (atom {}) bad (atom 0)
        add! (fn [k what n] (swap! counts update-in [k what] (fnil + 0) n))
        report! (fn [why b o]
                  (when (<= (swap! bad inc) max-bad-lines)
                    (println (str "HOME-BAD why=" why " kind=" (kind b o) " ino=" (.getLong ^ByteBuffer b o) " size=" (.getLong ^ByteBuffer b (+ o 8))))))]
    (println (str "HOME-MAN made=" (java.time.Instant/ofEpochMilli (quot (:made ledger) 1000000)) " ledger=" ln " restored=" rn))
    (loop [i 0 j 0]
      (when (or (< i ln) (< j rn))
        (let [lo (int (* 64 (inc i))) ro (int (* 64 (inc j)))
              li (if (< i ln) (.getLong lb lo) Long/MAX_VALUE)
              ri (if (< j rn) (.getLong rb ro) Long/MAX_VALUE)
              in-ledger (<= li ri) in-restored (<= ri li)
              b (if in-ledger lb rb) o (if in-ledger lo ro) k (kind b o)
              flagged? (fn [^ByteBuffer m p] (not (zero? (.getInt m (+ p 44)))))]
          (when in-ledger
            (add! k :ledger 1)
            (add! k :ledger-bytes (.getLong lb (+ lo 8))))
          (cond
            ;; 戻した側は動かない木なので、印は全部「読めなかった」。
            (and in-restored (flagged? rb ro)) (do (add! k :unreadable 1) (report! "unreadable" rb ro))
            (not in-restored) (add! k :gone 1)
            (not in-ledger) (add! k :added 1)
            (flagged? lb lo) (add! k :marked 1)
            (not (Arrays/equals lbs (+ lo 8) (+ lo 44) rbs (+ ro 8) (+ ro 44))) (add! k :changed 1)
            (Arrays/equals lbs (+ lo 48) (+ lo 64) rbs (+ ro 48) (+ ro 64)) (do (add! k :same 1) (add! k :same-bytes (.getLong lb (+ lo 8))))
            :else (do (add! k :broken 1) (report! "broken" lb lo)))
          (recur (if in-ledger (inc i) i) (if in-restored (inc j) j)))))
    (let [c @counts
          at (fn [k what] (get-in c [k what] 0))
          total (fn [what] (reduce + (map #(at % what) (keys c))))
          share (fn [part all] (if (pos? all) (double (/ part all)) 0.0))
          by-count (share (total :same) (total :ledger))
          by-bytes (share (at "file" :same-bytes) (at "file" :ledger-bytes))]
      (doseq [k ["file" "dir" "link" "other"]]
        (println (apply str "HOME-MAN kind=" k
                        (concat (for [w [:ledger :same :broken :unreadable :changed :gone :added :marked]] (str " " (name w) "=" (at k w)))
                                (when (= k "file") [" ledger_bytes=" (at k :ledger-bytes) " same_bytes=" (at k :same-bytes)])))))
      (finish (cond (pos? (total :broken)) "broken"
                    (pos? (total :unreadable)) "unreadable"
                    (or (< by-count min-same) (< by-bytes min-same)) "few"
                    :else "done")
              (format " same_pct=%.2f same_bytes_pct=%.2f" (* 100 by-count) (* 100 by-bytes))))))
