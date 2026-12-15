#!/usr/bin/env bb
;; BOXP-924: Kubernetes 外の配信の収集と定期レビュー（仕様: Obsidian Projects/lolice-dora-metrics/delivery-spec.md）。
;;   bb delivery_metrics.bb collect            # 既存の gh / git 認証で読み、台帳と delivery.prom を書く（cron・agent なし）
;;   bb delivery_metrics.bb review [--dry-run] # 最後の収集の結果から所見を出し、vault に記録する（通知・起票はしない）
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
  "404 は :missing、410（期限切れ）は :gone。ほかの失敗は投げる（次の収集で読み直す）。"
  [path & flags]
  (let [r @(p/process (concat ["timeout" "120" "gh" "api" path] flags) {:out :bytes :err :string})]
    (cond (zero? (:exit r)) (:out r)
          (re-find #"HTTP 404" (:err r)) :missing
          (re-find #"HTTP 410" (:err r)) :gone
          :else (throw (ex-info "gh api failed" {:err (str/trim (:err r))})))))

(defn gh [path]
  (let [b (gh-bytes path)]
    (if (keyword? b) (throw (ex-info "gh api not found" {})) (json/parse-string (String. ^bytes b "UTF-8") true))))

(defn list-runs [repo workflow [from to]]
  (loop [page 1 acc []]
    (let [{:keys [total_count workflow_runs]} (gh (str "repos/" repo "/actions/workflows/" workflow "/runs?per_page=100&page=" page "&created=" from ".." to))
          acc (into acc workflow_runs)]
      (cond (> total_count 1000) (throw (ex-info "too many runs in one range" {:from from :to to :total total_count}))
            (< (count workflow_runs) 100) acc
            :else (recur (inc page) acc)))))

(defn raw-jobs [repo id a] (:jobs (gh (str "repos/" repo "/actions/runs/" id "/attempts/" a "/jobs?per_page=100"))))

(defn ->jobs [js]
  (vec (for [j js]
         {:name (:name j) :created (epoch (:created_at j)) :started (epoch (:started_at j)) :completed (epoch (:completed_at j))
          :conclusion (:conclusion j)
          :runner (if (some #(str/starts-with? % "arc-") (:labels j)) "self_hosted" "github")})))

(defn attempt-base [r]
  {:id (:id r) :attempt (:run_attempt r) :event (:event r) :head-sha (:head_sha r) :conclusion (:conclusion r)
   :created (epoch (if (= 1 (:run_attempt r)) (:created_at r) (:run_started_at r))) :completed (epoch (:updated_at r))})

(defn retry-later!
  "まだそろわないものは台帳に固定せず未読にする。終了から 31 日（どの期間にも入らない）を過ぎたら、あるもので固定する。"
  [r why]
  (when (<= (- (now) (epoch (:updated_at r))) (* 31 dora/day))
    (throw (ex-info why {}))))

(defn read-deploy [r]
  (let [repo (:deploy-repo product)
        js (raw-jobs repo (:id r) (:run_attempt r))
        ;; 実行全体の ZIP は job のログが抜けることがあるので、job ごとに取る。
        ;; 端末には出さず読むだけなので、ログの中の制御文字を許す
        logs (vec (for [j js :when (seq (:steps j))
                        :let [b (gh-bytes (str "repos/" repo "/actions/jobs/" (:id j) "/logs") "--allow-escape-sequences")]]
                    (cond (= :gone b) :gone
                          (= :missing b) ""
                          :else (String. ^bytes b "UTF-8"))))
        blank? #(and (string? %) (str/blank? %))
        o (dl/parse-run {:conclusion (:conclusion r) :log (str/join "\n" (filter string? logs))
                         :log-incomplete? (boolean (some #(or (= :gone %) (blank? %)) logs))})
        missing? (or (some blank? logs) (and (= "success" (:conclusion r)) (empty? logs)))]
    (when (and missing? (not= :delivered (:outcome o)))
      (retry-later! r "job log not available yet"))
    (cond-> (merge (attempt-base r) o)
      (= :delivered (:outcome o)) (assoc :job-started (:started (first (->jobs js)))))))

(defn publish-step
  "配布物を送る工程が成功していれば、その開始と終了。"
  [js]
  (first (for [j js st (:steps j) :when (and (str/starts-with? (:name st) (:publish-step product)) (= "success" (:conclusion st)))]
           {:job (:name j) :started (epoch (:started_at st)) :completed (epoch (:completed_at st))})))

(defn read-ci [r]
  (let [all (raw-jobs (:source-repo product) (:id r) (:run_attempt r))
        js (filter :completed_at all)
        pub (publish-step js)]
    (when (or (not= (count js) (count all)) (and (= "success" (:conclusion r)) (empty? js)))
      (retry-later! r "job list not complete yet"))
    (cond-> (assoc (attempt-base r) :jobs (->jobs js)) pub (assoc :publish pub))))

(defn sync-runs!
  "台帳 n に、終わった実行を attempt ごとに足す（書き換えない）。1 回の失敗で止めず、残りは次に読む。
  返り値は台帳と、読めなかった終了済みの実行の作成・終了時刻。"
  [n repo workflow read-fn]
  (let [ledger (read-edn n {})
        pend (read-edn (str "pending-" n) [])
        runs (->> (dl/search-ranges (dl/search-from (vals ledger) pend (epoch (:since product))) (now))
                  (mapcat #(list-runs repo workflow %))
                  doall)
        todo (sort-by :created_at (filter #(seq (dl/missing-attempts ledger %)) runs))
        unread (fn [r e]
                 (binding [*out* *err*] (println "read failed:" (:id r) (ex-message e)))
                 [:unread {:created (epoch (:created_at r)) :completed (epoch (:updated_at r))}])
        ;; attempt の情報も取れないときは、その実行の最新の更新時刻を終了の上限として未読にする
        read1 (fn [[r n]]
                (try (let [a (if (= n (:run_attempt r)) r (gh (str "repos/" repo "/actions/runs/" (:id r) "/attempts/" n)))]
                       (try [:ok [(:id a) (:run_attempt a)] (read-fn a)] (catch Exception e (unread a e))))
                     (catch Exception e (unread r e))))
        old-pend pend
        ;; 古い順に小分けで保存するので、途中で止まっても次は続きから読める
        [ledger pend]
        (reduce (fn [[l pd] batch]
                  (let [res (doall (pmap read1 (for [r batch n (dl/missing-attempts l r)] [r n])))
                        l (into l (for [[k id v] res :when (= :ok k)] [id v]))
                        pd (into pd (for [[k c] res :when (= :unread k)] c))]
                    (write-edn! n l)
                    (write-edn! (str "pending-" n) (into (vec old-pend) pd)) ; 途中で止まっても前の未読を失わない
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
  [t deploy-runs pending ci bundles sg]
  (let [evs (dl/events deploy-runs {:fingerprint (update-vals bundles :fingerprint) :source (update-vals bundles :source)
                                    :changes (:changes sg) :ancestor? (:ancestor? sg)})
        step-of (fn [e] (let [b (get bundles (first (:revisions e)))]
                          (assoc (dl/steps (merge {:t (:t e) :run (:run e) :published (:published b) :source (:source b)}
                                                  ((:commit sg) (:source b)))
                                           ci)
                                 ::t (:t e))))
        steps (mapv step-of (filter #(= :deployment (:class %)) evs))]
    {:events evs :steps steps :ci ci :windows (dl/windows evs deploy-runs {:now t :pending pending :failure-recorded? (:failure-recorded? product)})}))

(defn steps-in [steps t s] (for [x steps :when (< (- t s) (::t x) (inc t))] (dissoc x ::t)))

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

;; ---- PR の必須チェックの完了時間（仕様 7。BOXP-1211。診断で DORA ではない） ----
;; 既存の配信の収集とは別の台帳（pr-checks.edn / pr-state.edn）。失敗しても既存の行・review-input.edn は変えない。

(def pr-repos ["boxp/arch" "boxp/lolice"])
(def pr-max-reads 150)       ; 1 回の収集で読む jobs の上限（共有の REST 枠を守る）。repo ごとに等分する
(def pr-min-remaining 1000)  ; REST の残りがこれ未満ならその回は読まない
(def pr-backfill-s (* (parse-long (env "DELIVERY_PR_BACKFILL_DAYS" "7")) dora/day)) ; 初回はこれだけさかのぼる
(def pr-stuck-s (* 3 dora/day))

(defn rate-remaining [] (get-in (gh "rate_limit") [:resources :core :remaining]))

(defn list-pr-runs
  "[from to]（epoch 秒、両端を含む）の PR 実行。GitHub の一覧は 1 つの絞り込みで 1000 件までなので、
  超えたら区間を半分に分けて読み直す。60 秒以下でも超えたら失敗（欠けたまま成功にしない）。"
  [repo [from to]]
  (let [iso #(str (java.time.Instant/ofEpochSecond %))]
    (loop [page 1 acc []]
      (let [{:keys [total_count workflow_runs]} (gh (str "repos/" repo "/actions/runs?event=pull_request&per_page=100&page=" page "&created=" (iso from) ".." (iso to)))
            acc (into acc workflow_runs)]
        (cond (> total_count 1000)
              (if (<= (- to from) 60)
                (throw (ex-info "too many PR runs in one range" {:repo repo :from (iso from) :to (iso to) :total total_count}))
                (let [mid (+ from (quot (- to from) 2))]
                  (into (list-pr-runs repo [from mid]) (list-pr-runs repo [(inc mid) to]))))
              (< (count workflow_runs) 100) acc
              :else (recur (inc page) acc))))))

(defn day-ranges [from to]
  (for [a (range from (inc to) dora/day)] [a (min to (+ a dora/day -1))]))

(defn ->pr-run [r]
  {:id (:id r) :sha (:head_sha r) :path (:path r) :status (:status r) :attempt (:run_attempt r) :conclusion (:conclusion r)
   :created (epoch (:created_at r)) :updated (epoch (:updated_at r)) :actor (get-in r [:actor :login])})

(defn- first-run [runs] (first (sort-by (juxt :created :id) runs)))

(defn read-pr-head
  "commit 1 つの必須チェックを判定する。必須 job を含んだことがある workflow（wf）だけ jobs を読み、
  見つからなければ残りの実行も読み、それでもなければ main 向けの PR かを見る。返り値は [台帳の値 必須を含んだ workflow]。"
  [repo sha runs required wf budget]
  (let [call! (fn [f] (swap! budget dec) (f))
        live (remove #(= "skipped" (:conclusion %)) runs)
        read (fn [rs] (vec (for [r rs]
                             {:id (:id r) :path (:path r)
                              :conclusion (if (= 1 (:attempt r)) (:conclusion r)
                                              (:conclusion (call! #(gh (str "repos/" repo "/actions/runs/" (:id r) "/attempts/1")))))
                              :jobs (->jobs (call! #(raw-jobs repo (:id r) 1)))})))
        has? (fn [got] (every? (set (for [r got j (:jobs r)] (:name j))) required))
        first-pass (if (seq wf) (filter (comp wf :path) live) live)
        got (read first-pass)
        got (if (has? got) got (into got (read (remove (set first-pass) live))))
        base-main? (when-not (has? got)
                     (boolean (some #(= "main" (get-in % [:base :ref])) (call! #(gh (str "repos/" repo "/commits/" sha "/pulls"))))))
        actor (:actor (first-run runs))]
    [(merge (dl/pr-check {:start (apply min (map :created runs)) :required required :runs got
                          :base-main? base-main? :updated (apply max (map :updated runs))})
            {:repo repo :actor (if (str/ends-with? (str actor) "[bot]") "bot" "user")})
     (set (for [r got :when (some (comp required :name) (:jobs r))] (:path r)))]))

(defn sync-pr-repo!
  "repo の PR の head commit を判定して台帳に足す。返り値は {:entries 判定済み :unread 未読}。"
  [repo {:keys [budget]}]
  (let [t (now)
        state (read-edn "pr-state.edn" {})
        st (get state repo {})
        since (or (:since st) (- t pr-backfill-s))
        required (dl/required-checks (gh (str "repos/" repo "/rules/branches/main")))
        _ (when (empty? required) (throw (ex-info "no required checks" {:repo repo})))
        ledger (read-edn "pr-checks.edn" {})
        from (max since (apply min (- (or (:listed-until st) since) 7200) (map :created (vals (:open st)))))
        listed (->> (day-ranges from t) (mapcat #(list-pr-runs repo %)) (map ->pr-run)
                    (reduce #(assoc %1 (:id %2) %2) {}) vals)
        heads (merge (update-vals (:unread st) :runs) (group-by :sha listed))
        heads (into {} (remove #(contains? ledger [repo (key %)])) heads)
        {ready true waiting false} (group-by #(dl/pr-ready? (val %) t) heads)
        {stuck true open false} (group-by #(< (:created (first-run (val %))) (- t pr-stuck-s)) waiting)
        low? (< (or (rate-remaining) 0) pr-min-remaining)
        wf (atom (:wf st #{}))
        res (doall
             (for [[sha runs] (sort-by #(- (:created (first-run (val %)))) ready)]
               (if (or low? (<= @budget 0))
                 [:unread sha runs]
                 (try (let [[e learned] (read-pr-head repo sha runs required @wf budget)]
                        (swap! wf into learned)
                        [:ok sha e])
                      (catch Exception e
                        (binding [*out* *err*] (println "pr read failed:" repo (ex-message e)))
                        [:unread sha runs])))))
        ledger (into ledger (concat
                             (for [[k sha e] res :when (= :ok k)] [[repo sha] e])
                             ;; 3 日たっても実行が終わらない commit は欠測
                             (for [[sha runs] stuck] [[repo sha] {:repo repo :outcome :missing :t (apply max (map :updated runs))
                                                                  :actor (if (str/ends-with? (str (:actor (first-run runs))) "[bot]") "bot" "user")}])))
        unread (into {} (for [[k sha runs] res :when (= :unread k)] [sha {:runs runs :completed (apply max (map :updated runs))}]))]
    (write-edn! "pr-checks.edn" ledger)
    (write-edn! "pr-state.edn" (assoc state repo {:since since :listed-until t :wf @wf :unread unread
                                                  :open (into {} (for [[sha runs] open] [sha {:created (:created (first-run runs))}]))}))
    {:entries (vec (for [[[r _] e] ledger :when (= r repo)] e))
     :unread (vec (for [[_ u] unread] (assoc (dissoc u :runs) :repo repo)))}))

(defn pr-exposition
  "PR の行。収集に失敗しても台帳の値を出し、collect_ok を 0 にする（例外は外に出さない）。"
  [t]
  (try
    (let [ok (every? true? (doall (for [repo pr-repos]
                                    (try (sync-pr-repo! repo {:budget (atom (quot pr-max-reads (count pr-repos)))}) true
                                         (catch Exception e (binding [*out* *err*] (println "pr collect failed:" repo (ex-message e))) false)))))
          _ (when ok (write-edn! "pr-meta.edn" {:last-success t}))
          state (read-edn "pr-state.edn" {})
          entries (vals (read-edn "pr-checks.edn" {}))
          unread (for [[repo st] state [_ u] (:unread st)] {:repo repo :completed (:completed u)})
          since (into {} (for [repo pr-repos :let [s (get-in state [repo :since])] :when s] [repo s]))
          last-success (:last-success (read-edn "pr-meta.edn" {}))]
      (dl/render-rows
       (concat [{:n "pr_check_collect_ok" :labels [] :v (if ok 1 0)}]
               (when last-success [{:n "pr_check_last_success_timestamp_seconds" :labels [] :v last-success}])
               (for [[w s] (sort-by val dl/pr-window-seconds)
                     row (dl/pr-check-rows entries {:now t :window-s s :unread unread :since since})]
                 (update row :labels #(into [["window" w]] %))))))
    (catch Exception e
      (binding [*out* *err*] (println "pr exposition failed:" (ex-message e)))
      (dl/render-rows [{:n "pr_check_collect_ok" :labels [] :v 0}]))))

(defn collect! []
  (let [t (now)
        [deploy-runs pending] (sync-runs! "deploy-runs.edn" (:deploy-repo product) (:deploy-workflow product) read-deploy)
        [ci ci-pending] (sync-runs! "ci-runs.edn" (:source-repo product) (:ci-workflow product) read-ci)
        bundles (load-bundles deploy-runs (mirror! (:bundle-repo product) false))
        sg (source-git (mirror! (:source-repo product) true))
        r (analyze t deploy-runs pending ci bundles sg)
        recent (fn [xs] (vec (filter #(> (:completed %) (- t (* 7 dora/day))) xs)))]
    (atomic! prom-file (str (exposition (assoc r :t t :deploy-runs deploy-runs :pending pending :ci-pending ci-pending :last-success t))
                          (pr-exposition t)))
    ;; review が読むのはこの 1 ファイルだけ（台帳は収集の途中で先に進む）。出力を保存できた収集の結果だけを公開する
    (write-edn! "review-input.edn" {:last-success t :steps (:steps r) :windows (:windows r) :ci-pending ci-pending
                                    :ci (recent ci) :deploy-runs (recent deploy-runs)})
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
        {:keys [steps windows ci ci-pending deploy-runs last-success]} (read-edn "review-input.edn" {})
        in {:ci ci :ci-pending ci-pending :deploy-runs deploy-runs
            :steps (when last-success (steps-in steps last-success (* 7 dora/day))) :incomplete? (or (nil? windows) (= :incomplete (get-in windows ["7d" :coverage])))
            :age-s (some->> last-success (- t))}
        res (dl/triage (dl/findings in {:now last-success}) (if (fs/exists? sf) (edn/read-string (slurp sf)) {}) (tracked)
                       #(dl/unjudged? in {:now last-success} %))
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
