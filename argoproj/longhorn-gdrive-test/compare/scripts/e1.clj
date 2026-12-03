;; BOXP-983 E1: 16 MiB で中継の引数を ABA 比較する（a: current -> b: tuned -> c: current）。
;; 仕様: Obsidian Projects/longhorn-gdrive-test/relay-tuning-e1-BOXP-983.md。
;;
;; BOXP-926 の比較 Job（compare.clj、同じディレクトリ）をそのまま読み込み、E1 の差分だけを入れる:
;;   - 3 本とも 16 MiB（volume 名は VAP が許す boxp926-{a,b,c} のまま）
;;   - 各試行の前に、中継の rclone の引数が期待のプロファイルになるまで待つ（入替は relay.yaml の PR）
;;   - 判定は speedup-next-BOXP-891 §5.1、計測 3 時間・Pod 上限 5 時間
;; 隔離（SA・RBAC・VAP・NetworkPolicy）と停止条件・片付けは compare.clj のまま。中継には読取だけ。
(ns e1
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(load-file (str (.getParent (io/file *file*)) "/compare.clj"))

(def job-name "boxp983-e1-1")
(def block-16m "16777216")
(def switch-wait-secs 5400)

(alter-var-root #'compare/trials
                (constantly [{:k "a" :vol "boxp926-a" :block block-16m :profile "current"}
                             {:k "b" :vol "boxp926-b" :block block-16m :profile "tuned"}
                             {:k "c" :vol "boxp926-c" :block block-16m :profile "current"}]))
(alter-var-root #'compare/work-secs (constantly (* 3 3600)))
(alter-var-root #'compare/pod-deadline-secs (constantly (* 5 3600)))

(alter-var-root
 #'compare/verdict
 (constantly
  (fn [{:keys [a b c]}]
    (cond (not (and a b c)) "incomplete"
          (> (abs (- a c)) (* 0.3 (max a c))) "unstable"
          (>= b (* 1.3 (/ (+ a c) 2))) "adopt_bc"
          (< b (* 1.1 (/ (+ a c) 2))) "no_effect"
          :else "split_b_c"))))

;; ---------------------------------------------------------------- 中継のプロファイル

(defn- flag [s name]
  (second (re-find (re-pattern (str "(?:^|\\s)" name "\\s+(\\S+)")) s)))

(defn relay-profile
  "rclone コンテナの command＋args（空白でつないだ文字列）-> current / tuned / other。"
  [s]
  (let [dct (flag (str s) "--dir-cache-time")
        chunk (flag (str s) "--drive-chunk-size")]
    (cond (and (= "30s" dct) (nil? chunk)) "current"
          (and (= "24h" dct) (= "32M" chunk)) "tuned"
          :else "other")))

(defn pod-profile [p]
  (let [ctr (first (filter #(= "rclone" (:name %)) (get-in p [:spec :containers])))]
    (relay-profile (str/join " " (concat (:command ctr) (:args ctr))))))

(defn- ready? [p]
  (and (= "Running" (get-in p [:status :phase]))
       (seq (get-in p [:status :containerStatuses]))
       (every? :ready (get-in p [:status :containerStatuses]))
       (nil? (get-in p [:metadata :deletionTimestamp]))))

(defn matching-relay
  "Ready の中継がちょうど 1 つ・プロファイル一致・gdrive-test-891 available・ログに時刻つきの行あり -> [Pod 名 行]。"
  [profile]
  (let [ps (compare/items-or-nil (str compare/relay-core "/pods?labelSelector=app%3D" compare/relay-app))
        ready (filter ready? ps)]
    (when (and (= 1 (count ready)) (= profile (pod-profile (first ready))))
      (let [pod (get-in (first ready) [:metadata :name])
            t (compare/get-obj (str compare/lh "/backuptargets/" compare/target))]
        (when (and (map? t) (true? (get-in t [:status :available])))
          (let [lines (compare/read-relay-log pod)]
            (when (and (sequential? lines) (some compare/line-ms lines)) [pod lines])))))))

(defn base-guard!
  "中継ログ以外の停止条件（待つ間は中継が入れ替わるので、取りこぼしでは止めない）。"
  [stage]
  (with-redefs [compare/relay-check! (fn [_] nil)] (compare/guard! stage)))

(defn await-relay!
  "試行 k の前に、中継が profile になるまで待つ。上限は 90 分か計測の打ち切りの早い方。"
  [st {:keys [k profile]}]
  (compare/log "E1-WAIT" k profile)
  (let [work-end (+ (:pod-start-ms st) (* 1000 compare/work-secs))
        deadline (min work-end (+ (compare/now-ms) (* 1000 switch-wait-secs)))]
    (loop [last-guard (compare/now-ms)]
      (if-let [[pod lines] (matching-relay profile)]
        (do (when (not= pod (:pod @compare/relay))
              (compare/log "E1-RELAY" k pod)
              (reset! compare/relay {:pod pod :cursor (peek (vec lines)) :lines [] :trial-from 0}))
            st)
        (do (when (> (compare/now-ms) deadline) (compare/stop! (str k "_relay_profile_timeout")))
            (compare/sleep-secs! compare/poll-secs)
            (if (>= (- (compare/now-ms) last-guard) (* 1000 compare/guard-secs))
              (do (base-guard! k) (recur (compare/now-ms)))
              (recur last-guard)))))))

(let [orig compare/trial!]
  (alter-var-root
   #'compare/trial!
   (constantly
    (fn [st {:keys [k profile] :as t}]
      (let [st (orig (await-relay! st t) t)]
        (-> st
            (assoc-in [:trials k :profile] profile)
            (assoc-in [:trials k :relay] (:pod @compare/relay))))))))

(let [orig compare/run!]
  (alter-var-root #'compare/run! (constantly (fn [] (assoc (orig) :job job-name)))))

(when (= *file* (System/getProperty "babashka.file")) (compare/-main))
