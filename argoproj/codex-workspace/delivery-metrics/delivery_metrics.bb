#!/usr/bin/env bb
;; BOXP-924: Kubernetes 外の配信の収集と定期レビュー（仕様: Obsidian Projects/lolice-dora-metrics/delivery-spec.md）。
;;   bb delivery_metrics.bb collect            # 既存の gh / git 認証で読み、台帳と delivery.prom を書く（cron・agent なし）
;;   bb delivery_metrics.bb review [--dry-run] # 台帳から所見を出し、vault に記録する（通知・起票はしない）
;;   bb delivery_metrics.bb review --ack <ack> # notify を知らせた後に、知らせた値を残す
;; GitHub は読むだけ。metrics に出すのは数値と固定の列挙だけで、題名・SHA・branch・ログは出さない。
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def here (fs/parent (fs/absolutize *file*)))
(load-file (str (fs/path here "dora.clj")))
(load-file (str (fs/path here "delivery.clj")))
(alias 'dora 'lolice.dora)
(alias 'dl 'lolice.delivery)

(def product
  {:app "hitohako-gbc" :target "trial-web" :stage "trial" 
   :source-repo "boxp/hitohako-gbc" :ci-workflow "ci.yml" :publish-step "Publish the site bundle"
   :bundle-repo "boxp/hitohako-gbc-play"
   :deploy-repo "boxp/arch" :deploy-workflow "deploy-hitohako-gbc-play.yml"
   ;; 失敗・手当てを記録する決まり（Hotfix-For）が hitohako-gbc にはないので、失敗系の 3 指標は unmeasured
   :failure-recorded? false
   ;; 試遊ページの配備の実行が始まる前の日（これより前の実行はない）
   :since "2026-11-01T00:00:00Z"})

(def home (System/getProperty "user.home"))
(defn env [k d] (or (System/getenv k) d))
(def root (env "DELIVERY_ROOT" (str home "/.codex-task-board/ai-ops/delivery")))
(def prom-file (env "DELIVERY_PROM" (str home "/.codex-task-board/ai-ops/delivery.prom")))
(def vault (env "CODEX_TASK_BOARD_VAULT" (str home "/Documents/obsidian-headless/BOXP")))
(defn now [] (quot (System/currentTimeMillis) 1000))
(defn epoch [s] (some-> s java.time.Instant/parse .getEpochSecond))
(defn file [n] (str (fs/path root n)))
(defn read-edn [n d] (if (fs/exists? (file n)) (edn/read-string (slurp (file n))) d))
(defn atomic! [f s] (fs/create-dirs (fs/parent f)) (let [t (str f ".tmp")] (spit t s) (fs/move t f {:replace-existing true :atomic-move true})))
(defn write-edn! [n v] (atomic! (file n) (pr-str v)))

;; ---- GitHub ----

(defn gh-bytes
  "404 / 410 は :missing。ほかの失敗は投げる（次の収集で読み直す）。"
  [path]
  (let [r @(p/process ["timeout" "120" "gh" "api" path] {:out :bytes :err :string})]
    (cond (zero? (:exit r)) (:out r)
          (re-find #"HTTP (404|410)" (:err r)) :missing
          :else (throw (ex-info "gh api failed" {:err (str/trim (:err r))})))))

(defn gh [path]
  (let [b (gh-bytes path)]
    (if (= :missing b) (throw (ex-info "gh api not found" {})) (json/parse-string (String. ^bytes b "UTF-8") true))))

(defn list-runs [repo workflow [from to]]
  (loop [page 1 acc []]
    (let [{:keys [total_count workflow_runs]} (gh (str "repos/" repo "/actions/workflows/" workflow "/runs?per_page=100&page=" page "&created=" from ".." to))
          acc (into acc workflow_runs)]
      (cond (> total_count 1000) (throw (ex-info "too many runs in one range" {:from from :to to :total total_count}))
            (< (count workflow_runs) 100) acc
            :else (recur (inc page) acc)))))

(defn unzip-text [b]
  (with-open [z (java.util.zip.ZipInputStream. (java.io.ByteArrayInputStream. b))]
    (loop [out ""]
      (if-let [e (.getNextEntry z)]
        (let [top? (and (not (str/includes? (.getName e) "/")) (str/ends-with? (.getName e) ".txt"))]
          (recur (if top? (str out (slurp (java.io.InputStreamReader. (java.io.ByteArrayInputStream. (.readAllBytes z)) "UTF-8"))) out)))
        out))))

(defn attempts [repo r]
  (for [a (range 1 (inc (:run_attempt r)))]
    (if (= a (:run_attempt r)) r (gh (str "repos/" repo "/actions/runs/" (:id r) "/attempts/" a)))))

(defn raw-jobs [repo id a] (:jobs (gh (str "repos/" repo "/actions/runs/" id "/attempts/" a "/jobs?per_page=100"))))

(defn ->jobs [js]
  (vec (for [j js]
         {:name (:name j) :created (epoch (:created_at j)) :started (epoch (:started_at j)) :completed (epoch (:completed_at j))
          :conclusion (:conclusion j)
          :runner (if (some #(str/starts-with? % "arc-") (:labels j)) "self_hosted" "github")})))

(defn attempt-base [r]
  {:id (:id r) :attempt (:run_attempt r) :event (:event r) :head-sha (:head_sha r) :conclusion (:conclusion r)
   :created (epoch (if (= 1 (:run_attempt r)) (:created_at r) (:run_started_at r))) :completed (epoch (:updated_at r))})

(defn read-deploy [r]
  (let [repo (:deploy-repo product)
        b (gh-bytes (str "repos/" repo "/actions/runs/" (:id r) "/attempts/" (:run_attempt r) "/logs"))
        o (dl/parse-run {:conclusion (:conclusion r) :log (if (= :missing b) :missing (unzip-text b))})]
    (cond-> (merge (attempt-base r) o)
      (= :delivered (:outcome o)) (assoc :job-started (:started (first (->jobs (raw-jobs repo (:id r) (:run_attempt r)))))))))

(defn publish-step
  "配布物を送る工程が成功していれば、その開始と終了。"
  [js]
  (first (for [j js st (:steps j) :when (and (str/starts-with? (:name st) (:publish-step product)) (= "success" (:conclusion st)))]
           {:job (:name j) :started (epoch (:started_at st)) :completed (epoch (:completed_at st))})))

(defn read-ci [r]
  (let [js (raw-jobs (:source-repo product) (:id r) (:run_attempt r)) pub (publish-step js)]
    (cond-> (assoc (attempt-base r) :jobs (->jobs js)) pub (assoc :publish pub))))

(defn sync-runs!
  "台帳 n に、終わった実行を attempt ごとに足す（書き換えない）。1 回の失敗で止めず、残りは次に読む。
  返り値は台帳と、読めなかった終了済みの実行の作成・終了時刻。"
  [n repo workflow read-fn]
  (let [ledger (read-edn n {})
        pend (read-edn (str "pending-" n) [])
        runs (->> (dl/search-ranges (dl/search-from (vals ledger) pend (epoch (:since product))) (now))
                  (mapcat #(list-runs repo workflow %))
                  (filter #(= "completed" (:status %)))
                  doall)
        todo (sort-by :created_at (for [r runs :when (not (contains? ledger [(:id r) (:run_attempt r)]))] r))
        read1 (fn [a] (try [:ok [(:id a) (:run_attempt a)] (read-fn a)]
                           (catch Exception e
                             (binding [*out* *err*] (println "read failed:" (:id a) (ex-message e)))
                             [:unread {:created (epoch (:created_at a)) :completed (epoch (:updated_at a))}])))
        ;; 古い順に小分けで保存するので、途中で止まっても次は続きから読める
        [ledger pend]
        (reduce (fn [[l pd] batch]
                  (let [res (doall (pmap read1 (remove #(contains? l [(:id %) (:run_attempt %)]) (mapcat #(attempts repo %) batch))))
                        l (into l (for [[k id v] res :when (= :ok k)] [id v]))
                        pd (into pd (for [[k c] res :when (= :unread k)] c))]
                    (write-edn! n l)
                    (write-edn! (str "pending-" n) (vec pd))
                    [l pd]))
                [ledger []] (partition-all 20 todo))]
    (write-edn! (str "pending-" n) (vec pend))
    [(vals ledger) pend]))

;; ---- git の写し ----

(defn git* [dir & args] (apply p/shell {:out :string :err :string :continue true} "git" "-C" dir args))
(defn git-ok [dir & args] (let [r (apply git* dir args)] (when (zero? (:exit r)) (:out r))))

(defn mirror! [repo blobless?]
  (let [d (file (str (last (str/split repo #"/")) ".git"))
        f (when blobless? ["--filter=blob:none"])]
    (when-not (fs/exists? (fs/path d "HEAD"))
      (fs/delete-tree d)
      (apply p/shell {:out :string :err :string} (concat ["git" "clone" "--quiet" "--bare"] f [(str "git@github.com:" repo ".git") d])))
    (when-not (apply git-ok d (concat ["fetch" "--quiet" "--prune"] f ["origin" "+refs/heads/main:refs/heads/main" "+refs/pull/*/head:refs/pull/*/head"]))
      (throw (ex-info "git fetch failed" {:repo repo})))
    d))

(defn sha256 [^String s]
  (apply str (map #(format "%02x" %) (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(defn bundle-info
  "配布物の commit → 配布元 commit・送信時刻・版の刻印を除いた中身の指紋（読めなければ nil）。"
  [d sha]
  (when-let [v (git-ok d "show" (str sha ":version.json"))]
    (let [src (:commit (json/parse-string v true))
          ls (git-ok d "ls-tree" "-r" sha)
          parts (when (and ls (re-matches #"[0-9a-f]{40}" (str src)))
                  (for [l (str/split-lines ls)
                        :let [[meta path] (str/split l #"\t" 2) blob (last (str/split meta #" "))]]
                    (if (re-find #"\.html$|(^|/)version\.json$" path)
                      (when-let [c (git-ok d "cat-file" "blob" blob)]
                        (str path " " (sha256 (-> c (str/replace src "SRC")
                                                  (cond-> (str/ends-with? path "version.json")
                                                    (str/replace #"\"commit_date\": \"[^\"]*\"" ""))))))
                      (str path " " blob))))]
      (when (and (seq parts) (every? some? parts))
        {:source src :fingerprint (sha256 (str/join "\n" parts)) :published (parse-long (str/trim (git-ok d "log" "-1" "--format=%ct" sha)))}))))

(defn source-git [d]
  (let [pr-earliest (memoize (fn [n sha]
                               (when-let [mb (git-ok d "merge-base" (str sha "^") (str "refs/pull/" n "/head"))]
                                 (some->> (git-ok d "log" "--format=%at" (str (str/trim mb) ".." "refs/pull/" n "/head"))
                                          str/split-lines (remove str/blank?) (map parse-long) seq (apply min)))))
        parse (fn [out]
                (vec (for [chunk (str/split out #"\x1e") :let [chunk (str/triml chunk)] :when (not (str/blank? chunk))
                           :let [[sha at subject body] (str/split chunk #"\x1f" 4)
                                 n (some->> (re-find #"\(#(\d+)\)\s*$" subject) second parse-long)
                                 c {:sha sha :subject subject :body (or body "") :author-time (parse-long at)}]]
                       (assoc c :time (dora/change-time c (if n {n (pr-earliest n sha)} {}))))))
        log (fn [& args] (some-> (apply git-ok d "log" "--format=%H%x1f%at%x1f%s%x1f%b%x1e" args) parse))]
    {:changes (fn [from to] (log (str from ".." to)))
     :ancestor? (fn [a b] (case (int (:exit (git* d "merge-base" "--is-ancestor" a b))) 0 true 1 false nil))
     :commit (fn [sha] (when-let [c (first (log "-1" sha))]
                         {:change-time (:time c) :commit-time (some-> (git-ok d "log" "-1" "--format=%ct" sha) str/trim parse-long)}))}))

;; ---- 集計 ----

(defn analyze
  "台帳と git の写しから、配信の event・期間の指標・工程の時間を出す。"
  [t deploy-runs pending bundles sg]
  (let [evs (dl/events deploy-runs {:fingerprint (update-vals bundles :fingerprint) :source (update-vals bundles :source)
                                    :changes (:changes sg) :ancestor? (:ancestor? sg)})
        ci (vals (read-edn "ci-runs.edn" {}))
        step-of (fn [e] (let [b (get bundles (first (:revisions e)))]
                          (assoc (dl/steps (merge {:t (:t e) :run (:run e) :published (:published b) :source (:source b)}
                                                  ((:commit sg) (:source b)))
                                           ci)
                                 ::t (:t e))))
        steps (mapv step-of (filter #(= :deployment (:class %)) evs))]
    {:events evs :steps steps :ci ci :windows (dl/windows evs deploy-runs {:now t :pending pending :failure-recorded? (:failure-recorded? product)})}))

(defn steps-in [steps t s] (for [x steps :when (> (::t x) (- t s))] (dissoc x ::t)))

(defn load-bundles [deploy-runs d]
  (into {} (for [b (distinct (keep :bundle deploy-runs)) :let [i (bundle-info d b)] :when i] [b i])))

(defn exposition [{:keys [t events steps ci windows deploy-runs pending ci-pending last-success]}]
  (let [{:keys [app target stage]} product
        tl [["app" app] ["target" target] ["stage" stage]]
        rows (for [[w s] (sort dl/window-seconds)
                   row (concat (map #(update % :labels (fn [l] (into [["app" app] ["window" w]] l))) (concat (dl/ci-rows ci {:now t :window-s s :pending ci-pending})
                                       (dl/unread-rows {:ci-pending ci-pending :deploy-pending pending} {:now t :window-s s})))
                               (map #(update % :labels (fn [l] (into (conj tl ["window" w]) l)))
                                    (concat (dl/step-rows (steps-in steps t s) {:ci-pending ci-pending :incomplete? (= :incomplete (get-in windows [w :coverage]))})
                                            (dl/deploy-run-rows deploy-runs {:now t :window-s s :pending pending}))))]
               row)]
    (str (dora/render {:prefix "delivery_dora_" :ok true :last-success last-success :records (count deploy-runs)
                       :apps [{:app app :labels tl :source-kind "deploy_log" :origin (dora/origin events) :windows windows}
                              {:app app :labels [["app" app] ["target" "production"] ["stage" "production"]] :source-kind "no_delivery_path"
                               :origin nil :windows (dl/windows [] [] {:now t :pending []})}]})
         (dl/render-rows rows))))

(defn collect! []
  (let [t (now)
        [deploy-runs pending] (sync-runs! "deploy-runs.edn" (:deploy-repo product) (:deploy-workflow product) read-deploy)
        [_ ci-pending] (sync-runs! "ci-runs.edn" (:source-repo product) (:ci-workflow product) read-ci)
        bundles (load-bundles deploy-runs (mirror! (:bundle-repo product) false))
        sg (source-git (mirror! (:source-repo product) true))
        r (analyze t deploy-runs pending bundles sg)]
    (write-edn! "state.edn" {:last-success t})
    (write-edn! "review-input.edn" {:steps (:steps r) :windows (:windows r) :ci-pending ci-pending})
    (atomic! prom-file (exposition (assoc r :t t :deploy-runs deploy-runs :pending pending :ci-pending ci-pending :last-success t)))
    (println "collect ok: deploy runs" (count deploy-runs) "unread" (count pending) "ci unread" (count ci-pending)
             "delivered events" (frequencies (map :class (:events r))))))

(defn mark-failed! []
  (when (fs/exists? prom-file)
    (atomic! prom-file (str/replace (slurp prom-file) "delivery_dora_collector_last_run_ok 1" "delivery_dora_collector_last_run_ok 0"))))

;; ---- レビュー ----

(defn open-ticket? [id]
  (let [f (fs/path vault "Tickets" (str id ".md"))
        status (when (fs/exists? f) (second (re-find #"(?m)^status:[ \t]*(\S+)" (slurp (str f)))))]
    (boolean (and status (not (#{"done" "archived" "cancelled"} status))))))

(defn tracked []
  (let [f (fs/path vault "Projects" "lolice-dora-metrics" "tracking.md")
        text (if (fs/exists? f) (slurp (str f)) "")]
    (dl/tracking text (set (filter open-ticket? (re-seq #"BOXP-\d+" text))))))

(defn fmt-h [s] (if s (format "%.1f 時間" (/ (double s) 3600)) "値なし"))

(defn report [day {:keys [items]} windows]
  (let [w (get windows "7d") w28 (get windows "28d")
        dora (fn [l m] (str "| " l " | " (name (get-in m [:status :deployment-frequency])) " | " (:deployments m "値なし") " | "
                            (fmt-h (get-in m [:lead :p50])) " | " (or (:failed m) (name (get-in m [:status :change-fail-rate]))) " | " (if-let [o (:observed-days m)] (format "%.1f" o) "-") " |\n"))]
    (str "# 配信の定期レビュー " day "\n\n対象: " (:app product) " / " (:target product) "（試遊。本番の配信経路はなく unobserved）。仕様: [[Projects/lolice-dora-metrics/delivery-spec]]\n\n"
         "## DORA（試遊）\n\n"
         (if (nil? windows)
           "収集の結果がなく値なし（0 ではない）。\n"
           (str "| 期間 | 状態 | 配信 | リードタイム中央値 | 失敗した配信 | 観測日数 |\n|---|---|---|---|---|---|\n"
                (dora "7d" w) (dora "28d" w28)))
         "\n## 詰まりの所見（直近 7 日・工程の診断。DORA ではない）\n\n"
         (if (seq items)
           (str "| key | 扱い | 根拠 |\n|---|---|---|\n"
                (str/join (for [{:keys [key disposition ticket text]} items]
                            (str "| " key " | " (name disposition) (when ticket (str "（[[Tickets/" ticket "]]）")) " | " text " |\n")))
                "\n扱い: tracked=tracking.md に同じ key の未完の票がある（知らせない） / notify=新しい・悪化・再発 / known=前回から変わらない。起票はしない（notify の所見が改善候補。起票したら [[Projects/lolice-dora-metrics/tracking]] に key を書く）。\n")
           "所見なし。\n"))))

(defn review! [dry?]
  (let [t (now) day (str (.toLocalDate (.atZone (java.time.Instant/ofEpochSecond t) (java.time.ZoneId/of "Asia/Tokyo"))))
        dir (str (fs/path vault "Projects" "lolice-dora-metrics" "reviews")) sf (str (fs/path dir "state.edn"))
        {:keys [steps windows ci-pending]} (read-edn "review-input.edn" {})
        in {:ci (vals (read-edn "ci-runs.edn" {})) :ci-pending ci-pending :deploy-runs (vals (read-edn "deploy-runs.edn" {}))
            :steps (steps-in steps t (* 7 dora/day)) :incomplete? (or (nil? windows) (= :incomplete (get-in windows ["7d" :coverage])))
            :age-s (some->> (:last-success (read-edn "state.edn" {})) (- t))}
        res (dl/triage (dl/findings in {:now t}) (if (fs/exists? sf) (edn/read-string (slurp sf)) {}) (tracked))
        acked (pr-str (into (sorted-map) (:acked res)))
        ack (when (some #(= :notify (:disposition %)) (:items res)) (str day "-" (subs (sha256 acked) 0 12)))
        f (str (fs/path dir (str day ".md")))]
    (when-not dry?
      (atomic! f (report day res windows))
      (atomic! sf (pr-str (:state res)))
      ;; 知らせた値は、知らせた後の --ack で残す（途中で止まったら次も notify）
      (atomic! (str (fs/path dir "pending-ack.edn")) (pr-str {:ack ack :state acked})))
    (println (json/generate-string {:day day :report (when-not dry? f) :dry_run dry? :ack (when-not dry? ack)
                                    :notify (for [i (:items res) :when (= :notify (:disposition i))] (select-keys i [:key :text]))
                                    :items (map #(select-keys % [:key :disposition :ticket :text]) (:items res))}
                                   {:pretty true}))))

(defn ack! [id]
  (let [dir (fs/path vault "Projects" "lolice-dora-metrics" "reviews") f (fs/path dir "pending-ack.edn")
        {:keys [ack state]} (when (fs/exists? f) (edn/read-string (slurp (str f))))]
    (when-not (and ack (= ack id))
      (binding [*out* *err*] (println "ack does not match the last review; nothing saved"))
      (System/exit 1))
    (atomic! (str (fs/path dir "state.edn")) state)
    (println "ack ok")))

(when (= *file* (System/getProperty "babashka.file"))
  (case (first *command-line-args*)
    "collect" (try (collect!) (catch Exception e (mark-failed!) (binding [*out* *err*] (println "collect failed:" (ex-message e) (pr-str (ex-data e)))) (System/exit 1)))
    "review" (if (= "--ack" (second *command-line-args*))
               (ack! (nth *command-line-args* 2 nil))
               (review! (= "--dry-run" (second *command-line-args*))))
    (do (println "usage: delivery_metrics.bb <collect|review [--dry-run | --ack <ack>]>") (System/exit 2))))
