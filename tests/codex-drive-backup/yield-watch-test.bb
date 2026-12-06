#!/usr/bin/env bb
;; BOXP-1078 方式 B1（CD-09）: 見張り役 yield-watch（argoproj/codex-drive-backup/scripts/yield-watch.clj）と
;; そのマニフェストのテスト。期待値は Obsidian Projects/codex-drive-backup/spec.md §3-1・§3-6b
;; （判定 1〜4・受付・許可リスト・同期できていないとき・例 1〜3）から書いている。
;; Kubernetes API はこのテスト内の偽物（List だけ。応答しない・403 も再現）で、実 API・実クラスタの挙動ではない。
;; 時間は HEARTBEAT_MS・POLL_MS・FRESH_MS・UNSYNCED_MS を縮めて確かめる。
(require '[clojure.string :as str] '[babashka.process :as p] '[babashka.fs :as fs]
         '[clj-yaml.core :as yaml] '[cheshire.core :as json] '[org.httpkit.server :as srv] '[babashka.http-client :as http])
(import '(java.net ServerSocket) '(java.io BufferedReader InputStreamReader))

(def script (str (fs/absolutize "argoproj/codex-drive-backup/scripts/yield-watch.clj")))
(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok? (println "ok  " label)
      (do (swap! failures inc) (println "FAIL" label (or detail "")))))

;; ---------------------------------------------------------------- 判定（§3-6b 判定 1〜4）
(def loaded? (fs/exists? script))
(check "yield-watch.clj がある" loaded?)
(when loaded? (load-file script))
(def decide (when loaded? (resolve 'codex-drive-backup-yield-watch/decide)))

(defn pod [name & {:keys [node deleting phase claim app] :or {phase "Running" claim "codex-workspace-home" app "codex-workspace"}}]
  {"metadata" (cond-> {"name" name "uid" (str "uid-" name) "labels" {"app" app}}
                deleting (assoc "deletionTimestamp" "2026-12-07T06:30:00Z"))
   "spec" (cond-> {"volumes" [{"name" "home" "persistentVolumeClaim" {"claimName" claim}}
                              {"name" "tmp" "emptyDir" {}}]}
            node (assoc "nodeName" node))
   "status" {"phase" phase}})
(def q {:pvc "codex-workspace-home" :node "golyat-4" :self "daily-1"})
(def me (pod "daily-1" :node "golyat-4" :app "codex-drive-backup-job"))
(when decide
  (check "判定4: 同じノードで本体が動いている -> 続行（nil）" (nil? (decide [(pod "cw-a" :node "golyat-4") me] q)))
  (check "判定4: 同じノードの本体が Ready=False・再起動中でも（deletionTimestamp なし）続行"
         (nil? (decide [(assoc-in (pod "cw-a" :node "golyat-4") ["status" "conditions"] [{"type" "Ready" "status" "False"}]) me] q)))
  (check "判定1: 本体に deletionTimestamp -> target_terminating"
         (= "target_terminating" (decide [(pod "cw-a" :node "golyat-4" :deleting true) me] q)))
  (check "判定1 が判定2 より先（削除開始の本体＋別ノードの新しい本体）-> target_terminating"
         (= "target_terminating" (decide [(pod "cw-a" :node "golyat-4" :deleting true) (pod "cw-b" :node "golyat-3")] q)))
  (check "判定2: 別ノードに同じ PVC の Pod -> contending_pod"
         (= "contending_pod" (decide [(pod "cw-a" :node "golyat-4") (pod "cw-b" :node "golyat-3")] q)))
  (check "判定2: 未割当（Pending・nodeName なし）の Pod -> contending_pod"
         (= "contending_pod" (decide [(pod "cw-a" :node "golyat-4") (pod "cw-b" :phase "Pending")] q)))
  (check "判定3: 自ノードに本体がない -> target_gone" (= "target_gone" (decide [me] q)))
  (check "判定3: 本体が Succeeded/Failed だけ -> target_gone"
         (= "target_gone" (decide [(pod "cw-a" :node "golyat-4" :phase "Failed") me] q)))
  (check "対象外: 自分自身の削除開始は判定に入れない"
         (nil? (decide [(pod "cw-a" :node "golyat-4") (pod "daily-1" :node "golyat-4" :app "codex-drive-backup-job" :deleting true)] q)))
  (check "対象外: 他のバックアップ Job（app=codex-drive-backup-job）が別ノードにいても競合としない"
         (nil? (decide [(pod "cw-a" :node "golyat-4") (pod "run-1" :node "golyat-3" :app "codex-drive-backup-job")] q)))
  (check "対象外: 別の PVC の Pod の削除開始では止めない"
         (nil? (decide [(pod "cw-a" :node "golyat-4") (pod "x" :node "golyat-3" :claim "other" :deleting true :app "other")] q))))

;; ---------------------------------------------------------------- 起動前の決まり 第3版: ゲート解除の判定（§3-6b 解除の判定 1〜4、CD-11）
(def gate "drive-backup.lolice.io/main-started")
(def ungate-blocker (when loaded? (resolve 'codex-drive-backup-yield-watch/ungate-blocker)))
(def gated-pods (when loaded? (resolve 'codex-drive-backup-yield-watch/gated-pods)))
(check "ungate-blocker・gated-pods がある" (and ungate-blocker gated-pods))
(defn main-pod [name & {:keys [node deleting phase app inits done exit] :or {phase "Running" app "codex-workspace" inits 2 done 2 exit 0 node "golyat-4"}}]
  (-> (pod name :node node :deleting deleting :phase phase :app app)
      (assoc-in ["spec" "initContainers"] (vec (for [i (range inits)] {"name" (str "init-" i)})))
      (assoc-in ["status" "initContainerStatuses"]
                (vec (for [i (range done)] {"name" (str "init-" i) "state" {"terminated" {"exitCode" exit}}})))))
(defn gated-pod [name & {:keys [gates app node deleting rv] :or {gates [gate] app "codex-drive-backup-job" rv "77"}}]
  (cond-> (pod name :phase "Pending" :app app :deleting deleting :node node)
    true (assoc-in ["metadata" "resourceVersion"] rv)
    (seq gates) (assoc-in ["spec" "schedulingGates"] (mapv (fn [g] {"name" g}) gates))))
(when (and ungate-blocker gated-pods)
  (let [g (gated-pod "daily-2")]
    (check "解除: 本体が同じノードで Running・init 全完了 -> 外してよい（nil）" (nil? (ungate-blocker [(main-pod "cw-a") g])))
    (check "解除 2: 本体がない -> no_target" (= "no_target" (ungate-blocker [g])))
    (check "解除 2: 終わった本体（Failed）しかない -> no_target" (= "no_target" (ungate-blocker [(main-pod "cw-a" :phase "Failed") g])))
    (check "解除 2: 作り直しの途中で 2 つ -> multiple_targets"
           (= "multiple_targets" (ungate-blocker [(main-pod "cw-a") (main-pod "cw-b" :node "golyat-1") g])))
    (check "解除 3: 対象の app が codex-workspace でない -> target_unlabeled"
           (= "target_unlabeled" (ungate-blocker [(main-pod "cw-a" :app "other") g])))
    (check "解除 3: 削除開始 -> target_terminating" (= "target_terminating" (ungate-blocker [(main-pod "cw-a" :deleting true) g])))
    (check "解除 3: nodeName なし -> target_unscheduled"
           (= "target_unscheduled" (ungate-blocker [(update (main-pod "cw-a") "spec" dissoc "nodeName") g])))
    (check "解除 3: Pending（取得中）-> target_not_running" (= "target_not_running" (ungate-blocker [(main-pod "cw-a" :phase "Pending" :done 0) g])))
    (check "解除 3: init が途中（2 個中 1 個）-> target_init_incomplete"
           (= "target_init_incomplete" (ungate-blocker [(main-pod "cw-a" :done 1) g])))
    (check "解除 3: init が非 0 で終わった -> target_init_incomplete"
           (= "target_init_incomplete" (ungate-blocker [(main-pod "cw-a" :exit 1) g])))
    (check "解除 3: init が running のまま -> target_init_incomplete"
           (= "target_init_incomplete"
              (ungate-blocker [(assoc-in (main-pod "cw-a") ["status" "initContainerStatuses" 1 "state"] {"running" {}}) g])))
    (check "対象外: 他の日次 Job Pod（ゲート付き）は本体として数えない" (nil? (ungate-blocker [(main-pod "cw-a") g (gated-pod "daily-3")])))
    (check "解除 1: ゲート付きの日次 Pod だけを選ぶ"
           (= ["daily-2"] (mapv #(get-in % ["metadata" "name"])
                                (gated-pods [g (gated-pod "x" :app "other") (gated-pod "y" :gates ["other/gate"])
                                             (gated-pod "z" :deleting true) (gated-pod "w" :node "golyat-4") (main-pod "cw-a")]))))))

;; ---------------------------------------------------------------- 結合（偽の Kubernetes API。List だけ）
;; §3-6b 鮮度の決まり: 期限付き List を POLL_MS ごと。最後の成功 List から FRESH_MS 以内のときだけ
;; ok / heartbeat / /healthz 200。UNSYNCED_MS を超えたら yield:watcher_unsynced。Watch は張らない。
(defn free-port [] (with-open [s (ServerSocket. 0)] (.getLocalPort s)))
(def pods (atom {}))           ;; name -> pod
(def lists (atom 0))
(def watch-reqs (atom 0))
(def api-mode (atom :ok))      ;; :ok | :hang（応答ヘッダも返さず接続を開いたまま） | :forbidden
(def hung (atom #{}))
(defn put! [p] (swap! pods assoc (get-in p ["metadata" "name"]) p))
(defn del! [n] (swap! pods dissoc n))
(def auth-seen (atom nil))
(def patches (atom []))        ;; [{:name :ctype :body}]
(def pods-uri-re #"/api/v1/namespaces/codex-workspace/pods/([a-z0-9.-]+)")
(defn api [req]
  (reset! auth-seen (get-in req [:headers "authorization"]))
  (cond
    (and (= :patch (:request-method req)) (re-matches pods-uri-re (:uri req)))
    (let [n (second (re-matches pods-uri-re (:uri req)))
          body (json/parse-string (slurp (:body req)))]
      (swap! patches conj {:name n :ctype (get-in req [:headers "content-type"]) :body body})
      (swap! pods update n #(-> % (update "spec" dissoc "schedulingGates") (assoc-in ["metadata" "resourceVersion"] "78")))
      {:status 200 :headers {"Content-Type" "application/json"} :body (json/generate-string (get @pods n))})
    (not= (:uri req) "/api/v1/namespaces/codex-workspace/pods") {:status 403 :body "forbidden"}
    (str/includes? (or (:query-string req) "") "watch=") (do (swap! watch-reqs inc) {:status 400 :body "no watch here"})
    (= :hang @api-mode) (srv/as-channel req {:on-open (fn [ch] (swap! hung conj ch))})
    (= :forbidden @api-mode) {:status 403 :body "no"}
    :else (do (swap! lists inc)
              {:status 200 :headers {"Content-Type" "application/json"}
               :body (json/generate-string {"kind" "PodList" "metadata" {"resourceVersion" "1"} "items" (vec (vals @pods))})})))
(def api-port (free-port))
(def api-srv (srv/run-server #'api {:port api-port :legacy-return-value? false}))
(def tok (str (fs/create-temp-file {:prefix "yw-token"})))
(spit tok "TOKEN-SECRET-123\n")
(def rfile (str (fs/create-temp-file {:prefix "yw-restic"})))
(spit rfile "RESTIC-BINARY-BYTES\n")
(def yw-port (free-port))
(reset! pods {"cw-a" (pod "cw-a" :node "golyat-4") "daily-1" me})
(def proc (p/process ["bb" script] {:extra-env {"PORT" (str yw-port) "K8S_API" (str "http://127.0.0.1:" api-port)
                                                "K8S_TOKEN_FILE" tok "RESTIC_FILE" rfile "HEARTBEAT_MS" "300" "POLL_MS" "200"
                                                "LIST_TIMEOUT_MS" "500" "FRESH_MS" "800" "UNSYNCED_MS" "2500"}
                                    :out :string :err :string}))
(defn wait-until [f ms] (loop [t 0] (cond (f) true (>= t ms) false :else (do (Thread/sleep 50) (recur (+ t 50))))))
(defn get-status [path]
  (try (:status (http/get (str "http://127.0.0.1:" yw-port path) {:throw false :timeout 3000}))
       (catch Exception _ 0)))
(check "起動して List で同期し /healthz 200" (wait-until #(= 200 (get-status "/healthz")) 15000))
(check "API へは SA トークンで問い合わせる" (= "Bearer TOKEN-SECRET-123" @auth-seen))
(let [l0 @lists]
  (Thread/sleep 1000)
  (check "List を POLL_MS ごとに取り直す（1 秒で 3 回以上）" (>= (- @lists l0) 3) (- @lists l0)))
(check "Watch は張らない" (zero? @watch-reqs) @watch-reqs)
;; §3-6b 起動前の決まり: restic 本体は yield-watch が配る（日次 Pod のイメージは本体と同じ curl。照合は Job 側の固定 sha256）
(let [r (try (http/get (str "http://127.0.0.1:" yw-port "/restic") {:throw false :timeout 3000}) (catch Exception e {:status 0 :body (str e)}))]
  (check "GET /restic -> 200・RESTIC_FILE の中身そのまま" (and (= 200 (:status r)) (= "RESTIC-BINARY-BYTES\n" (:body r))) (:status r)))
(check "GET /restic/x など他の道は 404" (= 404 (get-status "/restic/x")))

(defn stream [qs]
  ;; 1 行ずつ [ミリ秒 行] を貯める。
  (let [lines (atom [])
        r (http/get (str "http://127.0.0.1:" yw-port "/watch?" qs) {:throw false :as :stream})
        code (:status r)]
    {:code code :lines lines
     :reader (when (= 200 code)
               (future (try (with-open [rd (BufferedReader. (InputStreamReader. ^java.io.InputStream (:body r)))]
                              (loop [] (when-let [l (.readLine rd)] (swap! lines conj [(System/currentTimeMillis) l]) (recur))))
                            (catch Exception _ nil))
                       (swap! lines conj [(System/currentTimeMillis) :closed])))}))
(defn texts [s] (mapv second @(:lines s)))
;; 偽 API を書き換えた後、次の List が 2 回終わるまで待つ（見張りの一覧は最大 POLL_MS 遅れる。§3-6b）
(defn settle [] (let [l0 @lists] (wait-until #(>= (- @lists l0) 2) 3000)))
(defn yields [s] (filter #(and (string? %) (str/starts-with? % "yield:")) (texts s)))
(def good "ns=codex-workspace&pvc=codex-workspace-home&node=golyat-4&self=daily-1")

(let [s (stream "ns=codex-workspace&pvc=other&node=golyat-4&self=daily-1")]
  (check "受付: 許可リストにない pvc -> 403" (= 403 (:code s)) (:code s)))
(let [s (stream "ns=hermes-agent&pvc=codex-workspace-home&node=golyat-4&self=daily-1")]
  (check "受付: 許可リストにない ns -> 403" (= 403 (:code s)) (:code s)))
(let [s (stream "ns=codex-workspace&pvc=codex-workspace-home&self=daily-1")]
  (check "受付: node がない -> 400" (= 400 (:code s)) (:code s)))

(let [s (stream good)]
  (check "受付: 本体が同じノードで動いている -> 200・最初の行 ok" (and (= 200 (:code s)) (wait-until #(= "ok" (first (texts s))) 3000)) (texts s))
  (check "heartbeat が続く" (wait-until #(<= 3 (count (filter #{"heartbeat"} (texts s)))) 3000) (texts s))
  ;; 例 2: Ready=False でも止めない
  (put! (assoc-in (pod "cw-a" :node "golyat-4") ["status" "conditions"] [{"type" "Ready" "status" "False"}]))
  (Thread/sleep 800)
  (check "例 2: 本体の readiness が落ちても yield しない" (empty? (yields s)) (texts s))
  ;; 例 1: 削除開始
  (let [t0 (System/currentTimeMillis)]
    (put! (pod "cw-a" :node "golyat-4" :deleting true))
    (check "例 1: 削除開始を次の List で拾って yield:target_terminating を送る"
           (wait-until #(some #{"yield:target_terminating"} (texts s)) 3000) (texts s))
    (let [[t _] (first (filter #(= "yield:target_terminating" (second %)) @(:lines s)))]
      (check "例 1: heartbeat を待たずに List 1〜2 回分（1 秒未満）で送る" (and t (< (- t t0) 1000)) (and t (- t t0))))
    (check "yield の後で接続を閉じる" (wait-until #(= :closed (last (texts s))) 3000) (texts s))))

(let [s (stream good)]
  (check "削除開始中に新しく繋いだら最初の行が yield:target_terminating" (wait-until #(= "yield:target_terminating" (first (texts s))) 3000) (texts s)))

;; 新しい本体が別ノードに Pending → 古い本体が消える
(del! "cw-a")
(put! (pod "cw-b" :phase "Pending"))
(settle)
(let [s (stream good)]
  (check "新しい本体が未割当（Pending）-> yield:contending_pod" (wait-until #(= "yield:contending_pod" (first (texts s))) 3000) (texts s)))
(del! "cw-b")
(settle)
(let [s (stream good)]
  (check "本体が自ノードにない -> yield:target_gone" (wait-until #(= "yield:target_gone" (first (texts s))) 3000) (texts s)))

;; §3-6b 起動前の決まり 第3版（CD-11）: ゲート付きの日次 Pod は本体が同じノードで init を終えてから外す
(put! (main-pod "cw-d" :done 1))
(put! (gated-pod "daily-2"))
(settle)
(Thread/sleep 600)
(check "第3版: 本体の init が途中の間はゲートを外さない（patch なし）" (empty? @patches) @patches)
(put! (main-pod "cw-d"))
(check "第3版: 本体の init が全部終わったら次の List でゲートを外す" (wait-until #(seq @patches) 3000))
(let [{:keys [name ctype body]} (first @patches)]
  (check "第3版: patch は対象の日次 Pod へ JSON Patch で" (and (= "daily-2" name) (str/starts-with? (str ctype) "application/json-patch+json")) [name ctype])
  (check "第3版: List 時の resourceVersion とゲートを test してから schedulingGates を remove するだけ"
         (= [{"op" "test" "path" "/metadata/resourceVersion" "value" "77"}
             {"op" "test" "path" "/spec/schedulingGates" "value" [{"name" gate}]}
             {"op" "remove" "path" "/spec/schedulingGates"}] body) body))
(Thread/sleep 800)
(check "第3版: 外した Pod を再び patch しない" (= 1 (count @patches)) (count @patches))
(del! "cw-d") (del! "daily-2")
(settle)

;; 例 5: API が応答しないまま接続を開いている（無通信）。別経路で本体が削除開始しても、古い一覧で heartbeat を続けない。
(put! (pod "cw-c" :node "golyat-4"))
(settle)
(let [s (stream good)]
  (check "（前提）戻った本体で ok" (wait-until #(= "ok" (first (texts s))) 3000) (texts s))
  (reset! api-mode :hang)
  (put! (pod "cw-c" :node "golyat-4" :deleting true))   ;; 見張りからは見えない
  (let [t0 (System/currentTimeMillis)
        n0 (count (texts s))]
    (Thread/sleep 1500)
    (let [after (subvec (texts s) n0)
          ;; FRESH_MS（0.8 秒）＋ HEARTBEAT_MS（0.3 秒）より後に届いた heartbeat
          late (filter (fn [[t l]] (and (= l "heartbeat") (> (- t t0) 1200))) @(:lines s))]
      (check "例 5: List が止まると FRESH_MS の後は heartbeat を送らない" (empty? late) after))
    (check "例 5: 鮮度がない間 /healthz は 503（Service から外れる）" (= 503 (get-status "/healthz")))
    (check "例 5: 鮮度がない副本に新しく繋いでも ok を返さない"
           (let [s2 (stream good)] (Thread/sleep 600) (not-any? #{"ok" "heartbeat"} (texts s2))))
    (check "例 5: UNSYNCED_MS を超えたら yield:watcher_unsynced"
           (wait-until #(some #{"yield:watcher_unsynced"} (texts s)) 5000) (texts s))
    (let [[t _] (first (filter #(= "yield:watcher_unsynced" (second %)) @(:lines s)))]
      (check "例 5: 最後の成功 List から UNSYNCED_MS＋1 秒以内" (and t (< (- t t0) 3500)) (and t (- t t0))))))
(doseq [ch @hung] (srv/close ch))

;; 応答が戻れば同期し直す（止まった List に引きずられない）
(reset! api-mode :ok)
(put! (pod "cw-c" :node "golyat-4"))
(check "API が戻れば /healthz 200 に戻る" (wait-until #(= 200 (get-status "/healthz")) 5000))
(let [s (stream good)]
  (check "戻ったあと ok" (wait-until #(= "ok" (first (texts s))) 3000) (texts s))
  (reset! api-mode :forbidden)
  (check "List が 403 を返し続けたら yield:watcher_unsynced"
         (wait-until #(some #{"yield:watcher_unsynced"} (texts s)) 6000) (texts s))
  (check "同期できない間 /healthz は 503" (= 503 (get-status "/healthz"))))

(p/destroy-tree proc)
(let [r (deref proc 5000 nil) logs (str (:out r) (:err r))]
  (check "ログにトークン・Pod 名・ノード名を出さない"
         (not-any? #(str/includes? logs %) ["TOKEN-SECRET-123" "cw-a" "cw-c" "daily-1" "golyat-4"]) logs))
(srv/server-stop! api-srv)

;; ---------------------------------------------------------------- マニフェスト（§3-1・§3-6b、CD-09）
(defn docs [f] (vec (remove nil? (yaml/parse-string (slurp f) :load-all true))))
;; Role・RoleBinding は ns codex-workspace に置くため codex-workspace アプリ側（kustomize の namespace で書き換わらないように）。
(def mfile "argoproj/codex-drive-backup/yield-watch.yaml")
(def rfile "argoproj/codex-workspace/drive-backup/yield-watch-rbac.yaml")
(check "マニフェスト yield-watch.yaml がある" (fs/exists? mfile))
(when (and (fs/exists? mfile) (fs/exists? rfile))
  (let [ds (docs mfile)
        by (fn [k n] (first (filter #(and (= k (:kind %)) (= n (get-in % [:metadata :name]))) ds)))
        sa (by "ServiceAccount" "yield-watch")
        rds (docs rfile)
        rby (fn [k n] (first (filter #(and (= k (:kind %)) (= n (get-in % [:metadata :name]))) rds)))
        role (rby "Role" "yield-watch-pods")
        rb (rby "RoleBinding" "yield-watch-pods")
        dep (by "Deployment" "yield-watch")
        svc (by "Service" "yield-watch")
        np (by "NetworkPolicy" "codex-drive-backup-yield-watch")
        ps (get-in dep [:spec :template :spec])
        c (first (:containers ps))]
    (check "SA yield-watch（ns codex-drive-backup）" (and sa (nil? (get-in sa [:metadata :namespace]))))
    (check "Role は ns codex-workspace の pods get/list/watch と patch だけ（CD-11。Secret・update・削除・作成・サブリソースなし）"
           (and role
                (= [{:apiGroups [""] :resources ["pods"] :verbs ["get" "list" "watch"]}
                    {:apiGroups [""] :resources ["pods"] :verbs ["patch"]}] (:rules role))) role)
    ;; §3-6b 第3版 権限（CD-11）: VAP で yield-watch の pods 系要求をゲート解除だけに絞る（fail-closed）。
    (let [vap (rby "ValidatingAdmissionPolicy" "codex-drive-backup-ungate-guard")
          vb (rby "ValidatingAdmissionPolicyBinding" "codex-drive-backup-ungate-guard")
          rr (get-in vap [:spec :matchConstraints :resourceRules])]
      (check "VAP codex-drive-backup-ungate-guard: failurePolicy Fail・yield-watch SA だけを評価"
             (and vap (= "Fail" (get-in vap [:spec :failurePolicy]))
                  (some #(str/includes? (:expression %) "system:serviceaccount:codex-drive-backup:yield-watch")
                        (get-in vap [:spec :matchConditions]))) vap)
      (check "VAP: pods とそのサブリソースの全操作・全 ns に効く（通す側を列挙し、それ以外は拒否）"
             (and (= 1 (count rr)) (= #{"pods" "pods/*"} (set (:resources (first rr))))
                  (= ["*"] (:operations (first rr))) (nil? (get-in vap [:spec :matchConstraints :namespaceSelector]))) rr)
      (check "VAP Binding: Deny" (and vb (= ["Deny"] (get-in vb [:spec :validationActions]))
                                      (= "codex-drive-backup-ungate-guard" (get-in vb [:spec :policyName]))) vb)
      ;; lolice#1762 9f96416 の P0: Argo CD は同じ wave だと RoleBinding を VAP より先に適用する。
      ;; patch を与える Role・RoleBinding は VAP と Binding より後の wave に置く（初回反映中に絞られない patch を持たない）。
      (let [wave (fn [d] (some-> (get-in d [:metadata :annotations (keyword "argocd.argoproj.io/sync-wave")]) parse-long))]
        (check "sync-wave: VAP と Binding は Role・RoleBinding より前（VAP -2・Role/RoleBinding 1）"
               (and (= -2 (wave vap)) (= -2 (wave vb)) (= 1 (wave role)) (= 1 (wave rb)))
               (map wave [vap vb role rb])))
      (check "VAP: 他の利用者の managedFields を変える要求を拒否する式がある（lolice#1762 9f96416 の P0）"
             (let [ex (str/join "\n" (map #(str (:expression %)) (get-in vap [:spec :validations])))]
               (and (str/includes? ex "variables.oldMF") (str/includes? ex "exists_one")
                    (str/includes? ex "'f:schedulingGates' in e.fieldsV1['f:spec']"))))
      (check "VAP の検査式にゲート名と日次ラベルがある"
             (let [ex (str/join "\n" (map #(str (:expression %)) (concat (get-in vap [:spec :validations]) (get-in vap [:spec :variables]))))]
               (and (str/includes? ex gate) (str/includes? ex "codex-drive-backup-job")))))
    (check "RoleBinding は ns codex-workspace で SA codex-drive-backup/yield-watch だけに付ける"
           (and rb
                (= [{:kind "ServiceAccount" :name "yield-watch" :namespace "codex-drive-backup"}] (:subjects rb))
                (= {:apiGroup "rbac.authorization.k8s.io" :kind "Role" :name "yield-watch-pods"} (:roleRef rb))) rb)
    (check "ClusterRole・ClusterRoleBinding を置かない・RBAC ファイルは Role と RoleBinding だけ"
           (and (not-any? #(#{"ClusterRole" "ClusterRoleBinding" "Role" "RoleBinding"} (:kind %)) ds)
                (= #{"Role" "RoleBinding" "ValidatingAdmissionPolicy" "ValidatingAdmissionPolicyBinding"} (set (map :kind rds)))))
    (check "RBAC は codex-workspace アプリの kustomization（namespace codex-workspace）に載っている"
           (str/includes? (slurp "argoproj/codex-workspace/kustomization.yaml") "- drive-backup/yield-watch-rbac.yaml"))
    (check "Deployment: 2 副本・SA yield-watch・優先度 drive-backup-low"
           (and (= 2 (get-in dep [:spec :replicas])) (= "yield-watch" (:serviceAccountName ps))
                (= "drive-backup-low" (:priorityClassName ps))))
    (check "Deployment: codex-workspace 本体と同じノードに載らない（必須）"
           (some #(and (= ["codex-workspace"] (:namespaces %)) (= {:app "codex-workspace"} (get-in % [:labelSelector :matchLabels])))
                 (get-in ps [:affinity :podAntiAffinity :requiredDuringSchedulingIgnoredDuringExecution])) (:affinity ps))
    (check "Deployment: 秘密を持たない（Secret の volume・env・envFrom なし）"
           (and (not-any? :secret (:volumes ps)) (not (:envFrom c))
                (not-any? #(get-in % [:valueFrom :secretKeyRef]) (:env c))) ps)
    (check "Deployment: babashka 1.13.230（consent と同じ digest）・非 root・readOnlyRootFilesystem・権限昇格なし"
           (and (str/starts-with? (:image c) "docker.io/babashka/babashka:1.13.230@sha256:bfeda7fe38b9477902df6eba47205334bd039d97dfa260b0c025a4fbf00db9ec")
                (true? (get-in ps [:securityContext :runAsNonRoot]))
                (true? (get-in c [:securityContext :readOnlyRootFilesystem]))
                (false? (get-in c [:securityContext :allowPrivilegeEscalation]))))
    (let [ic (first (:initContainers ps))
          vol (first (filter #(= "restic-bin" (:name %)) (:volumes ps)))
          envm (into {} (map (juxt :name :value) (:env c)))]
      (check "Deployment: init コンテナが restic 0.20.0（日次・中継と同じ digest）から restic を emptyDir restic-bin へ取り出す"
             (and ic (= "docker.io/restic/restic:0.20.0@sha256:93999df80d4ac6cb148e82d2ef1fe6a81996f17ff535e772723538211b31555a" (:image ic))
                  (str/includes? (str/join " " (:command ic)) "/usr/bin/restic")
                  (some #(= "restic-bin" (:name %)) (:volumeMounts ic))
                  (:emptyDir vol) (nil? (:envFrom ic)) (empty? (:env ic))
                  (true? (get-in ic [:securityContext :readOnlyRootFilesystem]))
                  (false? (get-in ic [:securityContext :allowPrivilegeEscalation]))) ic)
      (check "Deployment: 本体コンテナは restic-bin を読取専用で持ち RESTIC_FILE で配る"
             (and (some #(and (= "restic-bin" (:name %)) (true? (:readOnly %))
                              (str/starts-with? (get envm "RESTIC_FILE" "") (str (:mountPath %) "/"))) (:volumeMounts c))) c))
    (check "Deployment: readiness は /healthz（同期できていない副本は Service から外れる）"
           (= "/healthz" (get-in c [:readinessProbe :httpGet :path])))
    (check "Service yield-watch: 8082" (= 8082 (:port (first (get-in svc [:spec :ports])))))
    (check "Calico: 受信は ns codex-workspace の見張りラベル付き Job から 8082 だけ"
           (and np (= [{:action "Allow" :protocol "TCP"
                        :source {:namespaceSelector "kubernetes.io/metadata.name == 'codex-workspace'"
                                 :selector "app == 'codex-drive-backup-job' && drive-backup.lolice.io/yield == 'watch'"}
                        :destination {:ports [8082]}}]
                      (get-in np [:spec :ingress]))) np)
    (check "Calico: 送信は kube-dns と Kubernetes API（10.96.0.1:443・制御面 6443）だけ（公開網なし）"
           (let [eg (get-in np [:spec :egress])]
             (and (= 4 (count eg))
                  (not-any? #(some #{"0.0.0.0/0"} (get-in % [:destination :nets])) eg)
                  (some #(= ["10.96.0.1/32"] (get-in % [:destination :nets])) eg)
                  (some #(= [6443] (get-in % [:destination :ports])) eg))) np))
  (let [k (slurp "argoproj/codex-drive-backup/kustomization.yaml")]
    (check "kustomization に yield-watch.yaml とスクリプトの ConfigMap が載っている"
           (and (str/includes? k "- yield-watch.yaml") (str/includes? k "scripts/yield-watch.clj")))))

(check "§3-6b 第3版: heartbeat の既定間隔は 1 秒（Job の STALE 3 秒より十分短い）"
       (str/includes? (slurp "argoproj/codex-drive-backup/scripts/yield-watch.clj") "(env \"HEARTBEAT_MS\" \"1000\")"))
(println)
(if (zero? @failures) (println "ALL OK") (do (println @failures "FAILURE(S)") (System/exit 1)))
