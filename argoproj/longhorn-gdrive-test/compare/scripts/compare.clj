;; BOXP-926 TD-07 2 段目: 2 MiB / 16 MiB の比較 Job（CR 版、隔離方式）。
;; 仕様: Obsidian Projects/longhorn-gdrive-test/block-compare-isolation-BOXP-926.md §10.2 と
;;       Projects/longhorn-gdrive-test/block-size-compare-BOXP-926.md §2（データ・判定・停止条件・上限・排他）。
;;
;; SA boxp926-compare/block-compare で Kubernetes API だけを使う（Longhorn 管理 API・同期要求は使わない）。
;; 作れる物は VAP boxp926-compare-guard が boxp926-{a,b,c}・gdrive-test-891 に限る。
;; 結果は終了メッセージの JSON（秘密・応答本文は出さない）。
(ns compare
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.security KeyStore]
           [java.security.cert CertificateFactory]
           [java.time Instant]
           [javax.net.ssl SSLContext TrustManagerFactory]))

;; ---------------------------------------------------------------- 定数

(def target "gdrive-test-891")
(def relay-ns "longhorn-gdrive-test")
(def relay-app "boxp891-rclone-s3")
(def relay-ns-apps "Relay and consent page: not test Pods." #{"boxp891-rclone-s3" "longhorn-gdrive-consent"})
(def own-ns "boxp926-compare")
(def names ["boxp926-a" "boxp926-b" "boxp926-c"])
(def pod-name "boxp926-write")
(def trials [{:k "a" :vol "boxp926-a" :block "2097152"}
             {:k "b" :vol "boxp926-b" :block "16777216"}
             {:k "c" :vol "boxp926-c" :block "2097152"}])
(defn snap-of [vol] (str vol "-snap"))
(defn backup-of [vol] (str vol "-bk"))

(def gib 1073741824)
(def volume-bytes (* 2 gib))
(def trial-secs 3600)
(def result-secs 1800)
(def guard-secs 60)
(def poll-secs 15)
(def rate-limit-stop 20)
(def pod-deadline-secs 28800)              ;; Pod の activeDeadlineSeconds と同じ
(def work-secs (+ (* 5 3600) (* 45 60)))   ;; 計測の打ち切り（Pod 作成から）
(def cleanup-margin-secs 900)              ;; Pod の上限の前に結果を書く余裕
(def quiet-secs 660)                       ;; BackupTarget の自動同期 10 分より長い
(def relay-hold-secs 300)                  ;; 片付けの中継への要求は直近 300 秒に 403/429 が無い時だけ
(def capacity-limit 45000000000)
(def planned-bytes (long (* 3.5 gib)))
(def drive-free-need (* 5 gib))
(def drive-about-max-age-secs 900)
(def drive-about-wait-secs 900)

;; ---------------------------------------------------------------- 純粋関数（仕様の例でテスト）

(defn ->long [x] (cond (number? x) (long x) (str/blank? (str x)) nil :else (parse-long (str x))))

(defn mib-per-sec
  "丸めない値（2 MiB/s の判定はこの値で行う）。"
  [bytes secs]
  (let [b (->long bytes)] (when (and b secs (pos? secs)) (/ (/ b 1048576.0) secs))))

(defn verdict [{:keys [a b c]}]
  (cond (not (and a b c)) "incomplete"
        (> (abs (- a c)) (* 0.3 (max a c))) "unstable"
        (>= b 2.0) "fixed_wait"
        (< b 1.0) "not_solved"
        :else "partial"))

(defn parse-hashes
  "書込 Pod のログの BEGIN-SHA〜END-SHA の行（END が無ければ nil）。"
  [log-text]
  (let [body (->> (str/split-lines (str log-text)) (drop-while #(not= "BEGIN-SHA" (str/trim %))) rest)]
    (when (some #(= "END-SHA" (str/trim %)) body)
      (->> body (take-while #(not= "END-SHA" (str/trim %))) (map str/trim)
           (filter #(re-matches #"[0-9a-f]{64}\s+\S+" %)) sort vec))))

(defn same-data?
  "3 本それぞれの行があり、sha256 が全て同じ。"
  [hashes]
  (let [cols (map #(str/split % #"\s+") hashes)]
    (boolean (and (= 3 (count cols))
                  (= #{"/a/d.bin" "/b/d.bin" "/c/d.bin"} (set (map second cols)))
                  (= 1 (count (set (map first cols))))))))

(defn capacity-ok? [stored] (boolean (and stored (<= (+ stored planned-bytes) capacity-limit))))

(defn bv-target [bv] (or (get-in bv [:spec :backupTargetName]) (get-in bv [:metadata :labels :backup-target])))
(defn bv-volume [bv] (get-in bv [:spec :volumeName]))
(defn own-bv? [bv] (boolean (and ((set names) (bv-volume bv)) (= target (bv-target bv)))))
(defn may-use-relay? [t] (or (str/blank? t) (= target t)))

(defn stored-total
  "gdrive-test-891 の BackupVolume の dataStored 合計。1 つでも読めなければ nil。"
  [bvs]
  (let [xs (map #(->long (get-in % [:status :dataStored])) (filter #(= target (bv-target %)) bvs))]
    (when (every? some? xs) (reduce + 0 xs))))

(defn deleting-bvs
  "中継を使い得る（target が gdrive-test-891・空・不明）BackupVolume のうち削除中の名前。自分の物も含む
  （試行中に自分の物が消えるのも異常）。"
  [bvs]
  (vec (for [bv bvs :when (and (may-use-relay? (bv-target bv)) (get-in bv [:metadata :deletionTimestamp]))]
         (get-in bv [:metadata :name]))))

(defn backup-volume-name [b] (get-in b [:metadata :labels :backup-volume]))
(defn backup-target [b] (or (get-in b [:metadata :labels :backup-target]) (get-in b [:status :backupTargetName])))

(defn foreign-backups
  "#{[volume name state]}: 自分の 3 本以外で中継を使い得る backup。削除が始まった物（deletionTimestamp）は
  state が Completed のままでも \"Deleting\"（Longhorn は BackupVolume が削除中でなくてもリモート削除を中継で行う）。"
  [backups]
  (set (for [b backups :when (and (not ((set names) (backup-volume-name b))) (may-use-relay? (backup-target b)))]
         [(backup-volume-name b) (get-in b [:metadata :name])
          (if (get-in b [:metadata :deletionTimestamp]) "Deleting" (str (get-in b [:status :state])))])))

(defn all-idle? [foreign] (every? #(= "Completed" (peek %)) foreign))

(defn restoring? [vols] (boolean (some #(true? (get-in % [:status :restoreRequired])) vols)))

(defn production? [v] (not (str/starts-with? (str (get-in v [:metadata :name])) "boxp9")))

(defn healthy-production [vols]
  (set (for [v vols :when (and (production? v) (= "healthy" (get-in v [:status :robustness])))] (get-in v [:metadata :name]))))

(defn impacted [healthy-before vols]
  (vec (for [v vols :when (and (healthy-before (get-in v [:metadata :name]))
                               (#{"degraded" "faulted"} (get-in v [:status :robustness])))]
         (get-in v [:metadata :name]))))

(defn active-test-pods
  "longhorn-gdrive-test の中継・同意ページ以外で終わっていない Pod（他の試験）。"
  [pods]
  (vec (for [p pods :when (and (not (relay-ns-apps (get-in p [:metadata :labels :app])))
                               (not (#{"Succeeded" "Failed"} (get-in p [:status :phase]))))]
         (get-in p [:metadata :name]))))

(defn http-rate-limit-count
  "HTTP 403/429 の応答の行だけ（rclone の \"Rate limited\" の行は数えない）。"
  [lines]
  (count (filter #(re-find #"(Error|HTTP response code) (403|429)\b" %) lines)))
(defn server-error-count [lines] (count (filter #(re-find #"(Error|HTTP response code) 5\d\d\b" %) lines)))
(defn retry-count [lines] (count (filter #(str/includes? % "low level retry") lines)))

(defn log-lines
  "書き終わった行だけ（最後の行は書きかけの可能性）。"
  [log-text]
  (let [s (str log-text) i (str/last-index-of s "\n")]
    (if i (str/split-lines (subs s 0 i)) [])))

(defn line-ms [line]
  (try (.toEpochMilli (Instant/parse (first (str/split (str line) #" " 2)))) (catch Exception _ nil)))

(defn relay-advance
  "前回の状態 {:cursor 最後の行 :lines 監視開始からの行} に今のログを足す。
  前回の行が今のログに無ければ nil（再起動・ローテーションで取りこぼした可能性）。"
  [{:keys [cursor] :as prev} lines]
  (let [v (vec lines) i (.lastIndexOf v cursor)]
    (when (<= 0 i)
      (let [new (subvec v (inc i))]
        (-> prev (assoc :cursor (or (peek v) cursor)) (update :lines into new))))))

(defn lines-between [lines from-ms to-ms]
  (filter #(when-let [t (line-ms %)] (<= from-ms t to-ms)) lines))

(defn counts-between
  "試行の start〜end（両端を含む）の行の件数。時刻の読めない行があれば全て nil。"
  [lines from-ms to-ms]
  (let [known? (every? line-ms lines)
        ls (when known? (lines-between lines from-ms to-ms))]
    (if known?
      {:e403_429 (http-rate-limit-count ls) :e5xx (server-error-count ls) :retries (retry-count ls)}
      {:e403_429 nil :e5xx nil :retries nil})))

(defn drive-free
  "最新の DRIVE-ABOUT 行が now-ms から 900 秒以内なら free、それ以外は nil（最新が error なら nil）。"
  [lines now-ms]
  (let [l (last (filter #(str/includes? % " DRIVE-ABOUT ") lines))
        ms (some-> l line-ms)
        free (when (and ms (<= 0 (- now-ms ms) (* 1000 drive-about-max-age-secs)))
               (try (:free (json/parse-string (second (str/split l #" DRIVE-ABOUT " 2)) true))
                    (catch Exception _ nil)))]
    (when (integer? free) free)))

(defn drive-space-ok? [free] (boolean (and (integer? free) (>= free drive-free-need))))

;; 計測の時間帯: 定期処理帯 23:45〜02:45 UTC と計測（Pod 作成〜+5h45m）が重ならない時だけ。
(def day-ms 86400000)
(def quiet-from-ms (* 1000 (+ (* 2 3600) (* 45 60))))
(def quiet-to-ms (* 1000 (+ (* 23 3600) (* 45 60))))
(defn run-allowed?
  "Pod 作成時刻が RUN_NOT_AFTER（UTC の ISO 時刻）以前の時だけ。値が無い・読めない時も不可。"
  [start-ms not-after]
  (boolean (when-let [na (try (.toEpochMilli (Instant/parse (str not-after))) (catch Exception _ nil))]
             (and start-ms (<= start-ms na)))))

(defn run-not-after [] (System/getenv "RUN_NOT_AFTER"))

(defn schedule-clear? [start-ms]
  (boolean (and start-ms (let [t (mod start-ms day-ms)]
                           (and (>= t quiet-from-ms) (<= (+ t (* 1000 work-secs)) quiet-to-ms))))))

(defn backup-state [b] (get-in b [:status :state]))
(defn backup-result
  "Completed で newlyUploadDataSize と size が正で読めた時だけ。"
  [b]
  (when (and (= "Completed" (backup-state b))
             (every? #(some-> (->long (get-in b [:status %])) pos?) [:newlyUploadDataSize :size]))
    b))

(defn own-leftovers
  "一覧（種類 -> items）のうち自分の名前の物。BackupVolume は volume 名と target で見る。"
  [{:keys [volumes snapshots backups backupvolumes pvcs pvs pods]}]
  (let [ns (set names) nm #(get-in % [:metadata :name])]
    (vec (concat (for [x volumes :when (ns (nm x))] (str "volume/" (nm x)))
                 (for [x snapshots :when ((set (map snap-of names)) (nm x))] (str "snapshot/" (nm x)))
                 (for [x backups :when ((set (map backup-of names)) (nm x))] (str "backup/" (nm x)))
                 (for [x backupvolumes :when (own-bv? x)] (str "backupvolume/" (nm x)))
                 (for [x pvcs :when (ns (nm x))] (str "pvc/" (nm x)))
                 (for [x pvs :when (ns (nm x))] (str "pv/" (nm x)))
                 (for [x pods :when (= pod-name (nm x))] (str "pod/" (nm x)))))))

;; ---------------------------------------------------------------- 入出力

(def sa-dir "/var/run/secrets/kubernetes.io/serviceaccount")
(def api "https://kubernetes.default.svc")

(defn now-ms [] (System/currentTimeMillis))
(defn now [] (str (Instant/ofEpochMilli (now-ms))))
(defn log [& xs] (println (str (now) " " (str/join " " xs))) (flush))
(defn sleep-secs! [s] (Thread/sleep (long (* 1000 s))))

(defn stop! [reason & [extra]] (throw (ex-info reason (merge {:stop reason} extra))))

(def client
  (delay
    (let [cf (CertificateFactory/getInstance "X.509")
          certs (with-open [in (io/input-stream (str sa-dir "/ca.crt"))] (doall (.generateCertificates cf in)))
          ks (doto (KeyStore/getInstance (KeyStore/getDefaultType)) (.load nil nil))
          _ (doseq [[i c] (map-indexed vector certs)] (.setCertificateEntry ks (str "ca" i) c))
          tmf (doto (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm)) (.init ks))
          ctx (doto (SSLContext/getInstance "TLS") (.init nil (.getTrustManagers tmf) nil))]
      (http/client {:ssl-context ctx}))))

(defn k8s
  "{:status :raw :body}。通信の失敗は {:status nil}（例外の中身・token は出さない）。各要求の上限 120 秒。"
  [method path & [body]]
  (try
    (let [r (http/request {:client @client :method method :uri (str api path)
                           :headers {"Authorization" (str "Bearer " (str/trim (slurp (str sa-dir "/token"))))
                                     "Content-Type" "application/json" "Accept" "application/json"}
                           :body (when body (json/generate-string body))
                           :timeout 120000 :throw false})]
      {:status (:status r) :raw (:body r) :body (try (json/parse-string (:body r) true) (catch Exception _ nil))})
    (catch Exception e {:status nil :error (.getSimpleName (class e))})))

(def lh "/apis/longhorn.io/v1beta2/namespaces/longhorn-system")
(def own-core (str "/api/v1/namespaces/" own-ns))
(def relay-core (str "/api/v1/namespaces/" relay-ns))

(defn items!
  "一覧の items。読めなければ (stop! <step>_unknown)。"
  [step path]
  (let [r (k8s :get path)]
    (if (and (= 200 (:status r)) (sequential? (get-in r [:body :items])))
      (get-in r [:body :items])
      (stop! (str step "_unknown") {:http (:status r)}))))

(defn items-or-nil [path]
  (let [r (k8s :get path)]
    (when (and (= 200 (:status r)) (sequential? (get-in r [:body :items]))) (get-in r [:body :items]))))

(defn get-obj [path] (let [r (k8s :get path)] (case (:status r) 200 (:body r) 404 :none nil)))

;; ---------------------------------------------------------------- 中継の監視

(def relay (atom nil)) ;; {:pod 名 :cursor 行 :lines 監視開始からの行 :trial-from 行数}

(defn ready-relays []
  (vec (for [p (items! "relay_list" (str relay-core "/pods?labelSelector=app%3D" relay-app))
             :when (and (= "Running" (get-in p [:status :phase]))
                        (every? :ready (get-in p [:status :containerStatuses]))
                        (nil? (get-in p [:metadata :deletionTimestamp])))]
         (get-in p [:metadata :name]))))

(defn read-relay-log [pod]
  (let [r (k8s :get (str relay-core "/pods/" pod "/log?timestamps=true"))]
    (cond (= 404 (:status r)) :gone
          (= 200 (:status r)) (log-lines (:raw r))
          :else nil)))

(defn relay-check!
  "中継ログを 1 要求で読み直し、取りこぼし・403/429 を判定する（読んだ直後に判定）。"
  [stage]
  (let [{:keys [pod] :as st} @relay
        lines (read-relay-log pod)]
    (cond (= :gone lines) (stop! (str stage "_relay_changed"))
          (nil? lines) (stop! (str stage "_relay_unknown"))
          :else (if-let [nx (relay-advance st lines)]
                  (do (reset! relay nx)
                      (when (>= (http-rate-limit-count (drop (:trial-from nx 0) (:lines nx))) rate-limit-stop)
                        (stop! (str stage "_rate_limit"))))
                  (stop! (str stage "_relay_changed"))))))

;; ---------------------------------------------------------------- 停止条件

(def baseline (atom nil)) ;; {:healthy #{...} :foreign #{...}}

(defn guard!
  "停止条件を 1 回確かめる。各要求の後に中継ログを読み直し、当たった時点で止める（遅れは要求 1 つ分）。"
  [stage]
  (relay-check! stage)
  (let [bvs (items! (str stage "_bv") (str lh "/backupvolumes"))]
    (when (seq (deleting-bvs bvs)) (stop! (str stage "_bv_deleting") {:names (deleting-bvs bvs)})))
  (relay-check! stage)
  (let [vols (items! (str stage "_volume") (str lh "/volumes"))]
    (when (seq (impacted (:healthy @baseline) vols)) (stop! (str stage "_production_impact") {:names (impacted (:healthy @baseline) vols)}))
    (when (restoring? vols) (stop! (str stage "_busy") {:why "restore"})))
  (relay-check! stage)
  (let [t (get-obj (str lh "/backuptargets/default"))]
    (cond (nil? t) (stop! (str stage "_production_unknown"))
          (not (true? (get-in t [:status :available]))) (stop! (str stage "_production_impact") {:why "default_unavailable"})))
  (relay-check! stage)
  (when (seq (active-test-pods (items! (str stage "_pods") (str relay-core "/pods"))))
    (stop! (str stage "_busy") {:why "test_pod"}))
  (relay-check! stage)
  (let [fb (foreign-backups (items! (str stage "_backups") (str lh "/backups")))]
    (when (or (not= fb (:foreign @baseline)) (not (all-idle? fb))) (stop! (str stage "_busy") {:why "backup"})))
  (relay-check! stage))

(defn send-check!
  "中継に触れる要求（backup CR の作成）の直前: 最後の 2 要求を中継ログと BackupVolume にする。"
  [stage]
  (guard! stage)
  (let [bvs (items! (str stage "_bv") (str lh "/backupvolumes"))]
    (when (seq (deleting-bvs bvs)) (stop! (str stage "_bv_deleting"))))
  (relay-check! stage))

(defn wait-for!
  "pred が値を返すまで poll-secs ごとに待つ。guard-secs ごとに停止条件を見る。deadline-ms を過ぎたら stop。"
  [stage deadline-ms timeout-reason pred]
  (loop [last-guard (now-ms)]
    (or (pred)
        (do (when (> (now-ms) deadline-ms) (stop! timeout-reason))
            (sleep-secs! poll-secs)
            (if (>= (- (now-ms) last-guard) (* 1000 guard-secs))
              (do (guard! stage) (recur (now-ms)))
              (recur last-guard))))))

;; ---------------------------------------------------------------- 開始前の確認

(defn pod-start-ms []
  (let [p (get-obj (str own-core "/pods/" (System/getenv "HOSTNAME")))]
    (some-> (when (map? p) (get-in p [:metadata :creationTimestamp])) Instant/parse .toEpochMilli)))

(defn preflight! [st]
  (log "preflight")
  (let [start (:pod-start-ms st)]
    (when-not start (stop! "pod_start_unknown"))
    (when-not (run-allowed? start (run-not-after)) (stop! "run_expired"))
    (when-not (schedule-clear? start) (stop! "schedule_window")))
  (let [bvs (items! "bv" (str lh "/backupvolumes"))]
    (when (seq (deleting-bvs bvs)) (stop! "bv_deleting"))
    (let [stored (stored-total bvs)]
      (when-not (capacity-ok? stored) (stop! "capacity_45gb" {:stored stored}))))
  (doseq [t ["default" target]]
    (when-not (true? (get-in (get-obj (str lh "/backuptargets/" t)) [:status :available]))
      (stop! "target_unavailable" {:target t})))
  ;; 中継: Ready がちょうど 1 つで、その中継に 900 秒以内の DRIVE-ABOUT 行（free >= 5 GiB）が出るまで最大 900 秒。
  (let [until (+ (now-ms) (* 1000 drive-about-wait-secs))
        [pod lines free] (loop []
                           (let [rs (ready-relays)
                                 lines (when (= 1 (count rs)) (read-relay-log (first rs)))
                                 free (when (sequential? lines) (drive-free lines (now-ms)))]
                             (cond (and free (not (drive-space-ok? free))) (stop! "drive_space" {:free free})
                                   free [(first rs) lines free]
                                   (> (now-ms) until) (stop! "drive_space")
                                   :else (do (sleep-secs! poll-secs) (recur)))))]
    (when-not (seq lines) (stop! "relay_unknown"))
    (reset! relay {:pod pod :cursor (peek (vec lines)) :lines [] :trial-from 0})
    (let [vols (items! "volume" (str lh "/volumes"))
          backups (items! "backups" (str lh "/backups"))
          fb (foreign-backups backups)]
      (when (restoring? vols) (stop! "busy" {:why "restore"}))
      (when-not (all-idle? fb) (stop! "busy" {:why "backup"}))
      (when (seq (active-test-pods (items! "pods" (str relay-core "/pods")))) (stop! "busy" {:why "test_pod"}))
      (let [left (own-leftovers {:volumes vols :backups backups
                                 :snapshots (items! "snapshots" (str lh "/snapshots"))
                                 :backupvolumes (items! "bv" (str lh "/backupvolumes"))
                                 :pvcs (items! "pvcs" (str own-core "/persistentvolumeclaims"))
                                 :pvs (keep #(let [o (get-obj (str "/api/v1/persistentvolumes/" %))]
                                               (cond (map? o) o (= :none o) nil :else (stop! "pv_unknown")))
                                            names)
                                 :pods (items! "own_pods" (str own-core "/pods"))})]
        (when (seq left) (stop! "leftover" {:names left})))
      (reset! baseline {:healthy (healthy-production vols) :foreign fb})
      (assoc st :drive_free free :relay pod))))

;; ---------------------------------------------------------------- 準備

(defn create! [step path body]
  (let [r (k8s :post path body)]
    (when-not (<= 200 (:status r 0) 299) (stop! step {:http (:status r)}))))

(defn volume-body [{:keys [vol block]}]
  {:apiVersion "longhorn.io/v1beta2" :kind "Volume" :metadata {:name vol :namespace "longhorn-system"}
   :spec {:size (str volume-bytes) :numberOfReplicas 1 :backupTargetName target :backupBlockSize block
          :frontend "blockdev" :accessMode "rwo" :dataEngine "v1"}})

(defn pv-body [vol]
  {:apiVersion "v1" :kind "PersistentVolume" :metadata {:name vol}
   :spec {:capacity {:storage "2Gi"} :accessModes ["ReadWriteOnce"] :volumeMode "Filesystem"
          :persistentVolumeReclaimPolicy "Delete" :storageClassName "longhorn-static"
          :claimRef {:namespace own-ns :name vol}
          :csi {:driver "driver.longhorn.io" :fsType "ext4" :volumeHandle vol
                :volumeAttributes {:numberOfReplicas "1" :staleReplicaTimeout "30"}}}})

(defn pvc-body [vol]
  {:apiVersion "v1" :kind "PersistentVolumeClaim" :metadata {:name vol :namespace own-ns}
   :spec {:accessModes ["ReadWriteOnce"] :storageClassName "longhorn-static" :volumeName vol
          :resources {:requests {:storage "2Gi"}}}})

(def data-script
  (str "set -e; dd if=/dev/urandom of=/a/d.bin bs=1M count=1024 2>/dev/null; "
       "cp /a/d.bin /b/d.bin; cp /a/d.bin /c/d.bin; sync; "
       "echo BEGIN-SHA; sha256sum /a/d.bin /b/d.bin /c/d.bin; echo END-SHA; sleep 86400"))

(defn writer-body []
  {:apiVersion "v1" :kind "Pod"
   :metadata {:name pod-name :namespace own-ns :labels {:app "boxp926-data"}}
   :spec {:restartPolicy "Never" :automountServiceAccountToken false
          :securityContext {:runAsNonRoot true :runAsUser 65532 :runAsGroup 65532 :fsGroup 65532
                            :seccompProfile {:type "RuntimeDefault"}}
          :containers [{:name "data" :image (System/getenv "DATA_IMAGE") :command ["sh" "-c" data-script]
                        :securityContext {:allowPrivilegeEscalation false :readOnlyRootFilesystem true
                                          :capabilities {:drop ["ALL"]}}
                        :resources {:requests {:cpu "10m" :memory "16Mi"} :limits {:memory "64Mi"}}
                        :volumeMounts (for [[d v] (map vector ["/a" "/b" "/c"] names)] {:name v :mountPath d})}]
          :volumes (for [v names] {:name v :persistentVolumeClaim {:claimName v}})}})

(defn setup! [st]
  (log "setup")
  (let [deadline (+ (now-ms) (* 1000 3600))]
    (doseq [t trials]
      (guard! "setup")
      (create! "setup_volume" (str lh "/volumes") (volume-body t)))
    (doseq [{:keys [vol block]} trials]
      (wait-for! "setup" deadline "setup_timeout"
                 #(let [v (get-obj (str lh "/volumes/" vol))]
                    (when (and (map? v) (= "detached" (get-in v [:status :state])))
                      (when (not= block (str (get-in v [:spec :backupBlockSize]))) (stop! "block_size_mismatch"))
                      (when (not= target (get-in v [:spec :backupTargetName])) (stop! "target_mismatch"))
                      true))))
    (doseq [v names] (create! "setup_pv" "/api/v1/persistentvolumes" (pv-body v)))
    (doseq [v names] (create! "setup_pvc" (str own-core "/persistentvolumeclaims") (pvc-body v)))
    (guard! "setup")
    (create! "setup_pod" (str own-core "/pods") (writer-body))
    (let [hashes (wait-for! "setup" deadline "setup_timeout"
                            #(let [p (get-obj (str own-core "/pods/" pod-name))]
                               (when (and (map? p) (#{"Failed" "Succeeded"} (get-in p [:status :phase])))
                                 (stop! "data_pod_failed"))
                               (parse-hashes (:raw (k8s :get (str own-core "/pods/" pod-name "/log"))))))]
      (when-not (same-data? hashes) (stop! "data_mismatch"))
      (assoc st :sha256 (first (str/split (first hashes) #"\s+"))))))

;; ---------------------------------------------------------------- 試行

(defn trial! [st {:keys [k vol]}]
  (let [stage k
        work-end (+ (:pod-start-ms st) (* 1000 work-secs))
        snap-deadline (min work-end (+ (now-ms) (* 1000 900)))]
    (log "trial" k vol)
    (guard! stage)
    (create! (str k "_snapshot") (str lh "/snapshots")
             {:apiVersion "longhorn.io/v1beta2" :kind "Snapshot"
              :metadata {:name (snap-of vol) :namespace "longhorn-system"}
              :spec {:volume vol :createSnapshot true}})
    (wait-for! stage snap-deadline (str k "_snapshot_timeout")
               #(let [s (get-obj (str lh "/snapshots/" (snap-of vol)))]
                  (when (map? s)
                    (when (get-in s [:status :error]) (when (seq (str (get-in s [:status :error]))) (stop! (str k "_snapshot_error"))))
                    (true? (get-in s [:status :readyToUse])))))
    ;; 件数はこの試行の開始から数え直す（監視の行は引き継ぐ）。
    (swap! relay #(assoc % :trial-from (count (:lines %))))
    (send-check! stage)
    (let [t0 (now-ms)
          deadline (min work-end (+ t0 (* 1000 trial-secs)))]
      (when (> t0 work-end) (stop! (str k "_timeout")))
      (create! (str k "_backup") (str lh "/backups")
               {:apiVersion "longhorn.io/v1beta2" :kind "Backup"
                :metadata {:name (backup-of vol) :namespace "longhorn-system"
                           :labels {:backup-volume vol :backup-target target}}
                :spec {:snapshotName (snap-of vol)}})
      (let [read-b #(let [b (get-obj (str lh "/backups/" (backup-of vol)))] (when (map? b) b))
            done-ms (wait-for! stage deadline (str k "_timeout")
                               #(let [b (read-b) s (some-> b backup-state)]
                                  (cond (= "Error" s) (stop! (str k "_error"))
                                        (= "Completed" s) (let [t (now-ms)] (when (<= t deadline) t)))))
            b (wait-for! stage (min work-end (+ done-ms (* 1000 result-secs))) (str k "_result_unknown")
                         #(backup-result (read-b)))
            secs (/ (- done-ms t0) 1000.0)
            newly (->long (get-in b [:status :newlyUploadDataSize]))]
        (guard! stage)
        (assoc-in st [:trials k]
                  (merge {:volume vol :block (:block (first (filter #(= k (:k %)) trials)))
                          :start (str (Instant/ofEpochMilli t0)) :end (str (Instant/ofEpochMilli done-ms))
                          :secs secs :newly newly :size (->long (get-in b [:status :size]))
                          :mib_s (mib-per-sec newly secs)}
                         (counts-between (:lines @relay) t0 done-ms)))))))

;; ---------------------------------------------------------------- 片付け

(defn relay-quiet?
  "片付けで中継に削除が掛かる要求（backup・BackupVolume の削除）を送ってよいか。
  他者の backup が全て Completed・復元なし・中継を使い得る BackupVolume と自分の backup に削除中（deletionTimestamp）
  なし（§10.4: 自分の物も含め、前の削除が中継で終わるまで次を送らない）・中継ログの直近 300 秒に 403/429 なし。"
  [bvs]
  (boolean
   (and (empty? (deleting-bvs bvs))
        (when-let [backups (items-or-nil (str lh "/backups"))]
          (and (all-idle? (foreign-backups backups))
               (not-any? #(and ((set (map backup-of names)) (get-in % [:metadata :name]))
                               (get-in % [:metadata :deletionTimestamp]))
                         backups)))
        (when-let [vols (items-or-nil (str lh "/volumes"))] (not (restoring? vols)))
        (let [pods (try (ready-relays) (catch Exception _ nil))]
          (and (= 1 (count pods))
               (let [lines (read-relay-log (first pods))]
                 (and (sequential? lines)
                      (zero? (http-rate-limit-count
                              (lines-between lines (- (now-ms) (* 1000 relay-hold-secs)) (now-ms))))
                      (every? line-ms (take-last 50 lines)))))))))

(defn list-own
  "自分の物の一覧。どれか 1 種類でも読めなければ nil。"
  []
  (let [ls {:volumes (items-or-nil (str lh "/volumes"))
            :snapshots (items-or-nil (str lh "/snapshots"))
            :backups (items-or-nil (str lh "/backups"))
            :backupvolumes (items-or-nil (str lh "/backupvolumes"))
            :pvcs (items-or-nil (str own-core "/persistentvolumeclaims"))
            :pods (items-or-nil (str own-core "/pods"))}
        pvs (map #(get-obj (str "/api/v1/persistentvolumes/" %)) names)]
    (when (and (every? some? (vals ls)) (every? some? pvs))
      {:lists (assoc ls :pvs (filter map? pvs)) :left (own-leftovers (assoc ls :pvs (filter map? pvs)))})))

(defn delete! [path] (k8s :delete path))

(defn cleanup! [st]
  (log "cleanup")
  (let [end (- (+ (:pod-start-ms st) (* 1000 pod-deadline-secs)) (* 1000 cleanup-margin-secs))]
    (loop [quiet-from nil held 0]
      (let [seen (list-own)
            t (now-ms)]
        (cond
          (and seen (empty? (:left seen)) quiet-from (>= (- t quiet-from) (* 1000 quiet-secs)))
          {:cleanup "ok" :relay_held held}

          (> t end)
          {:cleanup "cleanup_remains" :left (:left seen) :relay_held held}

          :else
          (let [left (set (:left seen))
                bvs (get-in seen [:lists :backupvolumes])
                relay-ok? (when (some #(or (str/starts-with? % "backup/") (str/starts-with? % "backupvolume/")) left)
                            (relay-quiet? bvs))]
            (when (and seen (seq left))
              ;; 中継に削除が掛かる物は中継が落ち着いている時だけ。他は毎回。
              ;; §10.4: 1 回の見直しで最大 1 つ（backup → BackupVolume の順）。削除中が見える間は relay-ok? が偽。
              (when relay-ok?
                (when-let [path (first (concat (for [v names :when (left (str "backup/" (backup-of v)))]
                                                 (str lh "/backups/" (backup-of v)))
                                               (for [bv bvs :when (own-bv? bv)]
                                                 (str lh "/backupvolumes/" (get-in bv [:metadata :name])))))]
                  (delete! path)))
              (when (left (str "pod/" pod-name)) (delete! (str own-core "/pods/" pod-name)))
              (doseq [v names]
                (when (left (str "pvc/" v)) (delete! (str own-core "/persistentvolumeclaims/" v)))
                (when (left (str "pv/" v)) (delete! (str "/api/v1/persistentvolumes/" v)))
                (when (left (str "snapshot/" (snap-of v))) (delete! (str lh "/snapshots/" (snap-of v))))
                (when (left (str "volume/" v)) (delete! (str lh "/volumes/" v)))))
            (sleep-secs! 60)
            (recur (if (and seen (empty? left)) (or quiet-from t) nil)
                   (if (false? relay-ok?) (inc held) held))))))))

;; ---------------------------------------------------------------- 実行

(defn run! []
  (let [st0 {:job "boxp926-compare-1" :pod-start-ms (pod-start-ms)}
        made? (atom false)
        st (atom st0)]
    (try
      (swap! st preflight!)
      (reset! made? true)
      (swap! st setup!)
      (doseq [t trials] (swap! st trial! t))
      (swap! st assoc :stop nil)
      (catch clojure.lang.ExceptionInfo e
        (log "stop" (or (:stop (ex-data e)) "error"))
        (swap! st assoc :stop (or (:stop (ex-data e)) "error") :stop_detail (dissoc (ex-data e) :stop)))
      (catch Exception e
        (log "stop error" (.getSimpleName (class e)))
        (swap! st assoc :stop "error" :stop_detail {:class (.getSimpleName (class e))})))
    (let [speeds (update-vals (:trials @st) :mib_s)
          cleaned (if @made? (cleanup! @st) {:cleanup "nothing_made"})]
      (-> @st
          (dissoc :pod-start-ms)
          (assoc :verdict (verdict speeds))
          (merge cleaned)
          (assoc :result (if (and (nil? (:stop @st)) (= "ok" (:cleanup cleaned))) "ok" "failed"))))))

(defn -main []
  (let [res (run!)
        out (json/generate-string res)]
    (println "RESULT" out)
    (try (spit "/dev/termination-log" (subs out 0 (min 4000 (count out)))) (catch Exception _ nil))
    (System/exit (if (= "ok" (:result res)) 0 1))))

(when (= *file* (System/getProperty "babashka.file")) (-main))
