;; BOXP-988 E1d: 2 MiB で中継の一覧キャッシュ（--dir-cache-time）だけを ABA 比較する
;; （a: current -> b: dircache -> c: current）。
;; 仕様: Obsidian Projects/longhorn-gdrive-test/codex-workspace-drive-fit-BOXP-988.md §5。
;;
;; E1（e1.clj、同じディレクトリ）をそのまま読み込み、E1d の差分だけを入れる:
;;   - 3 本とも 2 MiB（codex-workspace-home の volume は 2 MiB 固定で 16 MiB に変えられないため）
;;   - 中継のプロファイル current / dircache（--drive-chunk-size は 2 MiB では効かないので変えない）
;;   - 判定は §5.2（日次 12 時間に 1.41 倍、初回 48 時間に 1.95 倍）。速度表の鍵は文字列でも読む
;;   - 計測 4 時間・Pod 上限 5 時間
;; 隔離・待ち・停止条件・片付けは e1.clj / compare.clj のまま。
(ns e1d
  (:require [clojure.java.io :as io]))

(load-file (str (.getParent (io/file *file*)) "/e1.clj"))

(def job-name "boxp988-e1d-1")
(def block-2m "2097152")

(alter-var-root #'e1/job-name (constantly job-name))

(alter-var-root #'compare/trials
                (constantly [{:k "a" :vol "boxp926-a" :block block-2m :profile "current"}
                             {:k "b" :vol "boxp926-b" :block block-2m :profile "dircache"}
                             {:k "c" :vol "boxp926-c" :block block-2m :profile "current"}]))
(alter-var-root #'compare/work-secs (constantly (* 4 3600)))
(alter-var-root #'compare/pod-deadline-secs (constantly (* 5 3600)))

(defn- speed [m k] (or (get m k) (get m (keyword k))))

(alter-var-root
 #'compare/verdict
 (constantly
  (fn [m]
    (let [a (speed m "a") b (speed m "b") c (speed m "c")]
      (if-not (and a b c)
        "incomplete"
        (let [r (/ b (/ (+ a c) 2))]
          (cond (> (abs (- a c)) (* 0.3 (max a c))) "unstable"
                (>= r 1.95) "fits_initial"
                (>= r 1.41) "fits_daily"
                (>= r 1.1) "partial"
                :else "no_effect")))))))

(alter-var-root
 #'e1/relay-profile
 (constantly
  (fn [s]
    (let [flag (fn [n] (second (re-find (re-pattern (str "(?:^|\\s)" n "\\s+(\\S+)")) (str s))))
          dct (flag "--dir-cache-time")
          chunk (flag "--drive-chunk-size")]
      (cond (and (= "30s" dct) (nil? chunk)) "current"
            (and (= "24h" dct) (nil? chunk)) "dircache"
            :else "other")))))

(when (= *file* (System/getProperty "babashka.file")) (compare/-main))
