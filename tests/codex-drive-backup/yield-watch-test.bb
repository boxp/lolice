#!/usr/bin/env bb
;; BOXP-1078 方式 B1（CD-09）: 見張り役 yield-watch（argoproj/codex-drive-backup/scripts/yield-watch.clj）と
;; そのマニフェストのテスト。期待値は Obsidian Projects/codex-drive-backup/spec.md §3-1・§3-6b
;; （判定 1〜4・受付・許可リスト・同期できていないとき・例 1〜3）から書いている。
;; Kubernetes API はこのテスト内の偽物（List と Watch のストリーム）で、実 API・実クラスタの挙動ではない。
;; 時間は HEARTBEAT_MS・UNSYNCED_MS を縮めて確かめる。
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

;; ---------------------------------------------------------------- 結合（偽の Kubernetes API）
(defn free-port [] (with-open [s (ServerSocket. 0)] (.getLocalPort s)))
(def pods (atom {}))           ;; name -> pod
(def rv (atom 100))
(def watchers (atom #{}))      ;; 開いている Watch の channel
(def lists (atom 0))
(defn ev! [type p]
  (swap! rv inc)
  (if (= type "DELETED") (swap! pods dissoc (get-in p ["metadata" "name"])) (swap! pods assoc (get-in p ["metadata" "name"]) p))
  (doseq [ch @watchers]
    (srv/send! ch (str (json/generate-string {"type" type "object" (assoc-in p ["metadata" "resourceVersion"] (str @rv))}) "\n") false)))
(def auth-seen (atom nil))
(defn api [req]
  (reset! auth-seen (get-in req [:headers "authorization"]))
  (if (= (:uri req) "/api/v1/namespaces/codex-workspace/pods")
    (if (str/includes? (or (:query-string req) "") "watch=")
      (srv/as-channel req {:on-open (fn [ch] (srv/send! ch {:status 200 :headers {"Content-Type" "application/json"}} false)
                                      (swap! watchers conj ch))
                           :on-close (fn [ch _] (swap! watchers disj ch))})
      (do (swap! lists inc)
          {:status 200 :headers {"Content-Type" "application/json"}
           :body (json/generate-string {"kind" "PodList" "metadata" {"resourceVersion" (str @rv)} "items" (vec (vals @pods))})}))
    {:status 403 :body "forbidden"}))
(def api-port (free-port))
(def api-srv (srv/run-server #'api {:port api-port :legacy-return-value? false}))
(def tok (str (fs/create-temp-file {:prefix "yw-token"})))
(spit tok "TOKEN-SECRET-123\n")
(def yw-port (free-port))
(reset! pods {"cw-a" (pod "cw-a" :node "golyat-4") "daily-1" me})
(def proc (p/process ["bb" script] {:extra-env {"PORT" (str yw-port) "K8S_API" (str "http://127.0.0.1:" api-port)
                                                "K8S_TOKEN_FILE" tok "HEARTBEAT_MS" "300" "UNSYNCED_MS" "1500"}
                                    :out :string :err :string}))
(defn wait-until [f ms] (loop [t 0] (cond (f) true (>= t ms) false :else (do (Thread/sleep 50) (recur (+ t 50))))))
(defn get-status [path]
  (try (:status (http/get (str "http://127.0.0.1:" yw-port path) {:throw false :timeout 3000}))
       (catch Exception _ 0)))
(check "起動して List→Watch で同期し /healthz 200" (wait-until #(= 200 (get-status "/healthz")) 15000))
(check "API へは SA トークンで問い合わせる" (= "Bearer TOKEN-SECRET-123" @auth-seen))
(check "Watch を 1 本張っている" (wait-until #(= 1 (count @watchers)) 3000))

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
  (ev! "MODIFIED" (assoc-in (pod "cw-a" :node "golyat-4") ["status" "conditions"] [{"type" "Ready" "status" "False"}]))
  (Thread/sleep 800)
  (check "例 2: 本体の readiness が落ちても yield しない" (not-any? #(and (string? %) (str/starts-with? % "yield:")) (texts s)) (texts s))
  ;; 例 1: 削除開始
  (let [t0 (System/currentTimeMillis)]
    (ev! "MODIFIED" (pod "cw-a" :node "golyat-4" :deleting true))
    (check "例 1: 削除開始の Watch イベントで yield:target_terminating を送る"
           (wait-until #(some #{"yield:target_terminating"} (texts s)) 3000) (texts s))
    (let [[t _] (first (filter #(= "yield:target_terminating" (second %)) @(:lines s)))]
      (check "例 1: heartbeat を待たずにすぐ送る（1 秒未満）" (and t (< (- t t0) 1000)) (and t (- t t0))))
    (check "yield の後で接続を閉じる" (wait-until #(= :closed (last (texts s))) 3000) (texts s))))

(let [s (stream good)]
  (check "削除開始中に新しく繋いだら最初の行が yield:target_terminating" (wait-until #(= "yield:target_terminating" (first (texts s))) 3000) (texts s)))

;; 新しい本体が別ノードに Pending → 古い本体が消える
(ev! "DELETED" (pod "cw-a" :node "golyat-4" :deleting true))
(ev! "ADDED" (pod "cw-b" :phase "Pending"))
(let [s (stream good)]
  (check "新しい本体が未割当（Pending）-> yield:contending_pod" (wait-until #(= "yield:contending_pod" (first (texts s))) 3000) (texts s)))
(ev! "DELETED" (pod "cw-b" :phase "Pending"))
(let [s (stream good)]
  (check "本体が自ノードにない -> yield:target_gone" (wait-until #(= "yield:target_gone" (first (texts s))) 3000) (texts s)))

;; Watch が切れたら List からやり直す
(ev! "ADDED" (pod "cw-c" :node "golyat-4"))
(let [s (stream good) l0 @lists]
  (check "戻った本体で ok" (wait-until #(= "ok" (first (texts s))) 3000) (texts s))
  (doseq [ch @watchers] (srv/close ch))
  (check "Watch が切れたら List からやり直す" (wait-until #(and (> @lists l0) (= 1 (count @watchers))) 5000) [@lists (count @watchers)])
  ;; 切れている間に起きた削除開始（Watch では届かない）も、やり直しの List で拾う
  (doseq [ch @watchers] (srv/close ch))
  (swap! pods assoc "cw-c" (pod "cw-c" :node "golyat-4" :deleting true))
  (check "張り直し中の取りこぼしも List で拾って yield:target_terminating"
         (wait-until #(some #{"yield:target_terminating"} (texts s)) 5000) (texts s)))

;; 同期できない（API が 403 を返し続ける）
(ev! "MODIFIED" (pod "cw-c" :node "golyat-4"))  ;; 張り直した Watch で戻す
(let [s (stream good)]
  (check "（前提）戻った本体で ok" (wait-until #(= "ok" (first (texts s))) 3000) (texts s))
  (alter-var-root #'api (fn [_] (fn [_] {:status 403 :body "no"})))
  (doseq [ch @watchers] (srv/close ch))
  (check "同期できない状態が UNSYNCED_MS を超えたら yield:watcher_unsynced"
         (wait-until #(some #{"yield:watcher_unsynced"} (texts s)) 6000) (texts s))
  (check "同期できない間 /healthz は 503（Service から外れ、他の副本へ）" (= 503 (get-status "/healthz"))))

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
    (check "Role は ns codex-workspace の pods get/list/watch だけ（Secret・書込・削除・サブリソースなし）"
           (and role
                (= [{:apiGroups [""] :resources ["pods"] :verbs ["get" "list" "watch"]}] (:rules role))) role)
    (check "RoleBinding は ns codex-workspace で SA codex-drive-backup/yield-watch だけに付ける"
           (and rb
                (= [{:kind "ServiceAccount" :name "yield-watch" :namespace "codex-drive-backup"}] (:subjects rb))
                (= {:apiGroup "rbac.authorization.k8s.io" :kind "Role" :name "yield-watch-pods"} (:roleRef rb))) rb)
    (check "ClusterRole・ClusterRoleBinding を置かない・RBAC ファイルは Role と RoleBinding だけ"
           (and (not-any? #(#{"ClusterRole" "ClusterRoleBinding" "Role" "RoleBinding"} (:kind %)) ds)
                (= #{"Role" "RoleBinding"} (set (map :kind rds)))))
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

(println)
(if (zero? @failures) (println "ALL OK") (do (println @failures "FAILURE(S)") (System/exit 1)))
