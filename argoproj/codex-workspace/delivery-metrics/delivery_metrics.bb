#!/usr/bin/env bb
;; BOXP-924: Kubernetes 外の配信の収集と定期レビュー（仕様: Obsidian Projects/lolice-dora-metrics/delivery-spec.md）。
;;   bb delivery_metrics.bb collect            # 既存の gh / git 認証で読み、台帳と delivery.prom を書く（cron・agent なし）
;;   bb delivery_metrics.bb production         # 本番の前週比と原資料との照合（読むだけ）を production.edn に書く。review の直前に動かす
;;   bb delivery_metrics.bb review [--dry-run] # 最後の収集の結果から所見を出し、vault に記録する（通知・起票はしない）
;;   bb delivery_metrics.bb review --ack <ack> # notify を知らせた後に、知らせた値を残す
;; review は production.edn から本番の節と改善の効果も同じ記録に足す（仕様 8。BOXP-1417）。
;; 本番サイト（portfolio・hitohako・video-rotator）の配信は collect が sites.edn に書き、review が別の節に出す（仕様 9。BOXP-1420）。
;; GitHub は読むだけ。metrics に出すのは数値と固定の列挙だけで、題名・SHA・branch・ログは出さない。
(require '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def here (fs/parent (fs/absolutize *file*)))
(load-file (str (fs/path here "dora.clj")))
(load-file (str (fs/path here "delivery.clj")))
(load-file (str (fs/path here "production.clj")))
(load-file (str (fs/path here "sites.clj")))
(alias 'dora 'lolice.dora)
(alias 'dl 'lolice.delivery)
(alias 'pr 'lolice.production)
(alias 'st 'lolice.sites)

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

(defn list-runs [repo workflow [from to] & [query]]
  (loop [page 1 acc []]
    (let [{:keys [total_count workflow_runs]} (gh (str "repos/" repo "/actions/workflows/" workflow "/runs?per_page=100&page=" page "&created=" from ".." to query))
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
  [n repo workflow read-fn & [{:keys [since list ranges] :or {list list-runs ranges dl/search-ranges}}]]
  (let [ledger (read-edn n {})
        pend (read-edn (str "pending-" n) [])
        runs (->> (ranges (dl/search-from (vals ledger) pend (epoch (or since (:since product)))) (now))
                  (mapcat #(list repo workflow %))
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

(defn exposition [{:keys [t events steps ci windows deploy-runs pending ci-pending last-success sites]}]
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
                       :apps (into [{:app app :labels tl :source-kind "deploy_log" :origin (dora/origin events) :windows windows}
                              {:app app :labels [["app" app] ["target" "production"] ["stage" "production"]] :source-kind "no_delivery_path"
                               :origin nil :windows (dl/windows [] [] {:now t :pending []})}]
                                   ;; 本番サイト（仕様 9）。一度も読めていないサイトは値を出さない
                                   (for [[site {:keys [origin windows]}] (sort-by key sites) :when windows]
                                     {:app site :labels [["app" site] ["target" site] ["stage" "production"]] :source-kind "deploy_log"
                                      :origin origin :windows (update-vals windows :dora)}))})
         (dl/render-rows (concat rows (mapcat (fn [[site r]] (st/rows site r)) (sort-by key sites)))))))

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

(defn- remember
  "問い合わせの答えを覚える。取れたもの（nil でない）だけを used に残し、取れなかったものは次に問い直す。"
  [old used]
  (fn [k f]
    (fn [& a]
      (let [key (into [k] a) hit (get @used key (get old key)) v (if (some? hit) hit (apply f a))]
        (when (some? v) (swap! used assoc key v))
        v))))

;; ---- 本番サイト（仕様 9。BOXP-1420） ----
;; 台帳（site-<サイト>-*.edn）も結果（sites.edn）も別。失敗しても試遊の行・review-input.edn は変えない。

(def site-repo "boxp/arch")
(def cut-log-s 21600) ; 確認まで済んだのに行が欠けたログを読み直す時間

(defn- job-log [id]
  (let [b (gh-bytes (str "repos/" site-repo "/actions/jobs/" id "/logs") "--allow-escape-sequences")]
    (cond (= :gone b) nil (= :missing b) "" :else (String. ^bytes b "UTF-8"))))

(defn- read-site-job
  "本番の job 1 つとそのログ。まだそろわなければ未読にする。"
  [r job-name]
  (let [j (first (filter #(= job-name (:name %)) (raw-jobs site-repo (:id r) (:run_attempt r))))
        log (when (seq (:steps j)) (job-log (:id j)))]
    (when (or (and (string? log) (str/blank? log)) (and (nil? j) (= "success" (:conclusion r)))
              ;; 動いた job に工程がないのは、まだそろっていない答え
              (and j (empty? (:steps j)) (not (#{"skipped" "cancelled"} (:conclusion j)))))
      (retry-later! r "job or its log not available yet"))
    {:log log
     :job (when j {:started (epoch (:started_at j)) :completed (epoch (:completed_at j)) :conclusion (:conclusion j)
                   :steps (vec (for [s (:steps j)] {:name (:name s) :conclusion (:conclusion s) :completed (epoch (:completed_at s))}))})}))

(defn read-site-deploy [site r]
  (let [{:keys [log] :as in} (read-site-job r (:job site))
        base (attempt-base r)
        o (st/parse-deploy site (merge in (select-keys base [:conclusion :created])))]
    (when (and log (= :delivered (:outcome o)) (not (and (:version o) (:index o))) (< (- (now) (:completed base)) cut-log-s))
      (throw (ex-info "job log is cut" {})))
    (merge base o)))

(defn read-site-promote [site r]
  (let [base (attempt-base r)]
    (assoc (merge base (st/parse-promote site (assoc (read-site-job r "operate") :created (:created base)))) :kind :manual)))

(defn list-site-runs
  "main の実行だけ（PR の実行は本番へ出さない）。"
  [repo workflow range]
  (remove #(= "pull_request" (:event %)) (list-runs repo workflow range "&branch=main")))

(defn site-git
  "GitHub API で読むサイトの中身と変更。commit は変わらないので、読めた答えを site-<サイト>-git.edn に残す（:save! は使ったものだけ）。"
  [app dir]
  (let [f (str "site-" app "-git.edn") used (atom {})
        memo (remember (read-edn f {}) used)
        pages (fn [path] (loop [n 1 acc []] (let [xs (gh (str path "&per_page=100&page=" n)) acc (into acc xs)] (if (< (count xs) 100) acc (recur (inc n) acc)))))
        tree (memo :tree (fn [sha]
                           (let [b (gh-bytes (str "repos/" site-repo "/git/trees/" sha ":" (str/replace dir "/" "%2F") "?recursive=1"))
                                 {:keys [tree truncated]} (when-not (keyword? b) (json/parse-string (String. ^bytes b "UTF-8") true))
                                 h (fn [xs] (sha256 (str/join "\n" (sort (for [x xs :when (= "blob" (:type x))] (str (:mode x) " " (:path x) " " (:sha x)))))))]
                             (when (and (seq tree) (not truncated))
                               {:all (h tree) :src (h (remove #(#{"package.json" "package-lock.json"} (:path %)) tree))}))))
        pr-first (memo :pr (fn [n] (some->> (pages (str "repos/" site-repo "/pulls/" n "/commits?")) (keep #(epoch (get-in % [:commit :author :date]))) seq (apply min))))
        between (fn [from to] (loop [n 1 acc #{}]
                                (let [{:keys [commits total_commits]} (gh (str "repos/" site-repo "/compare/" from "..." to "?per_page=100&page=" n))
                                      acc (into acc (map :sha) commits)]
                                  (if (or (empty? commits) (>= (* 100 n) total_commits)) acc (recur (inc n) acc)))))]
    {:tree tree
     :changes (memo :changes
                    (fn [from to]
                      (let [in (if (= from to) #{} (between from to))]
                        (loop [n 1 acc []]
                          (let [xs (when (seq in) (gh (str "repos/" site-repo "/commits?sha=" to "&path=" dir "&per_page=100&page=" n)))
                                hit (filter (comp in :sha) xs)
                                acc (into acc hit)]
                            (if (and (seq hit) (= 100 (count xs)))
                              (recur (inc n) acc)
                              (vec (for [c acc :let [[subject body] (str/split (get-in c [:commit :message]) #"\n" 2)
                                                     p (some->> (re-find #"\(#(\d+)\)\s*$" subject) second parse-long)
                                                     m {:sha (:sha c) :subject subject :body (or body "") :author-time (epoch (get-in c [:commit :author :date]))}]]
                                     (assoc m :time (dora/change-time m (if p {p (pr-first p)} {})))))))))))
     :save! #(write-edn! f @used)}))

(defn collect-site [t app site]
  (let [since (epoch (:since site))
        ;; 台帳ができた後も、再実行を見つけるため 31 日さかのぼる。起点より前（Pages）は読まない
        one-range (fn [from to] [(mapv #(str (java.time.Instant/ofEpochSecond %)) [(max since from) to])])
        sync (fn [k workflow read-fn] (sync-runs! (str "site-" app "-" k ".edn") site-repo workflow read-fn
                                                  {:since (:since site) :list list-site-runs :ranges one-range}))
        [deploys p1] (sync "runs" (:workflow site) #(read-site-deploy site %))
        [manual p2] (sync "promote" (:promote site) #(read-site-promote site %))
        runs (concat deploys manual) pending (concat p1 p2)
        git (site-git app (:dir site))
        sum (fn [at] (st/summary runs git {:now at :pending pending}))
        r {:last-success t :origin (st/origin runs git) :windows (sum t) :prev (get (sum (- t pr/week)) "7d")}]
    ((:save! git))
    r))

(defn read-sites
  "collect が書いたサイトの結果。ファイルが壊れていても、サイトが読めないだけで週次レビューは止めない。"
  []
  (try (let [s (read-edn "sites.edn" {})] (if (map? s) s {}))
       (catch Exception e (binding [*out* *err*] (println "sites.edn unreadable:" (ex-message e))) {})))

(defn collect-sites
  "サイトごとの結果。失敗したサイトは前回の値のまま :ok false（例外は外に出さない）。"
  [t]
  (let [old (read-sites)]
    (into {} (pmap (fn [[app site]]
                     [app (try (assoc (collect-site t app site) :ok true)
                               (catch Exception e
                                 (binding [*out* *err*] (println "site collect failed:" app (ex-message e)))
                                 (assoc (get old app) :ok false)))])
                   st/sites))))

(defn collect! []
  (let [t (now)
        [deploy-runs pending] (sync-runs! "deploy-runs.edn" (:deploy-repo product) (:deploy-workflow product) read-deploy)
        [ci ci-pending] (sync-runs! "ci-runs.edn" (:source-repo product) (:ci-workflow product) read-ci)
        bundles (load-bundles deploy-runs (mirror! (:bundle-repo product) false))
        sg (source-git (mirror! (:source-repo product) true))
        r (analyze t deploy-runs pending ci bundles sg)
        sites (collect-sites t)
        recent (fn [xs] (vec (filter #(> (:completed %) (- t (* 7 dora/day))) xs)))]
    (atomic! prom-file (str (exposition (assoc r :t t :deploy-runs deploy-runs :pending pending :ci-pending ci-pending :last-success t :sites sites))
                          (pr-exposition t)))
    ;; review が読むのはこの 1 ファイルだけ（台帳は収集の途中で先に進む）。出力を保存できた収集の結果だけを公開する
    (write-edn! "review-input.edn" {:last-success t :steps (:steps r) :windows (:windows r) :ci-pending ci-pending
                                    :ci (recent ci) :deploy-runs (recent deploy-runs)})
    (write-edn! "sites.edn" sites)
    (println "collect ok: deploy runs" (count deploy-runs) "unread" (count pending) "ci unread" (count ci-pending)
             "delivered events" (frequencies (map :class (:events r)))
             "sites ok" (count (filter :ok (vals sites))) "/" (count sites))))

(defn mark-failed! []
  (when (fs/exists? prom-file)
    (atomic! prom-file (str/replace (slurp prom-file) "delivery_dora_collector_last_run_ok 1" "delivery_dora_collector_last_run_ok 0"))))

;; ---- 本番の週次レビューと照合（仕様 8。BOXP-1417） ----

(defn grafana [uid path params]
  (let [r (http/get (str (env "GRAFANA_URL" "http://127.0.0.1:13000") "/api/datasources/proxy/uid/" uid path)
                    {:headers {"Authorization" (str "Bearer " (System/getenv "GRAFANA_SERVICE_ACCOUNT_TOKEN"))}
                     :query-params params :timeout 60000})]
    (json/parse-string (:body r) true)))

(def prom-uid (env "DELIVERY_PROM_UID" "P1809F7CD0C75ACF3"))
(def loki-uid (env "DELIVERY_LOKI_UID" "P8E80F9AEF21F6940"))
(def loki-limit 5000)

(defn prod-metrics
  "時刻 t に見えていた収集器と Argo CD の値。{:last-success :argo-apps :apps {app {window 値}}}"
  [t]
  (let [rows (for [r (get-in (grafana prom-uid "/api/v1/query" {:query "{__name__=~\"lolice_dora_.*|argocd_app_info\"}" :time (str t)}) [:data :result])]
               (assoc (:metric r) :v (parse-double (second (:value r)))))
        of (fn [n] (filter #(= n (:__name__ %)) rows))
        w (fn [n win & [pred]] (into {} (for [r (of (str "lolice_dora_" n)) :when (and (= win (:window r)) ((or pred any?) r))] [(:app r) (:v r)])))
        window (fn [win]
                 (let [dep (w "deployments" win) failed (w "failed_deployments" win) p50 (w "lead_time_seconds" win #(= "0.5" (:quantile %)))
                       rec-n (w "recoveries" win) rec (w "recovery_time_seconds" win)
                       sums (fn [n] (update-vals (group-by :app (filter #(= win (:window %)) (of (str "lolice_dora_" n)))) #(long (reduce + (map :v %)))))
                       exc (sums "syncs_excluded") rework (sums "rework_deployments")]
                   (into {} (for [r (of "lolice_dora_app_info") :let [a (:app r)]]
                              [a {:deployments (some-> (dep a) long) :excluded (exc a) :failed (some-> (failed a) long) :lead-p50 (p50 a)
                                  :rework (rework a) :recoveries (some-> (rec-n a) long) :recovery-p50 (rec a)}]))))
        origin (into {} (for [r (of "lolice_dora_observation_start_timestamp_seconds")] [(:app r) (long (:v r))]))]
    {:last-success (some-> (first (of "lolice_dora_collector_last_success_timestamp_seconds")) :v long)
     :argo-apps (set (map :name (of "argocd_app_info")))
     :windows (into {} (for [win ["7d" "28d"]] [win (into {} (for [[a m] (window win)] [a (assoc m :origin (origin a))]))]))}))

(defn sync-logs
  "(from, to] の Argo CD controller のログ。1 週ずつ読み、上限に達した区間は半分に分けて読み直す（欠けたまま照合しない）。"
  [from to]
  (let [q "{namespace=\"argocd\",container=\"argocd-application-controller\"} |= \"OperationCompleted\" |= \"ync operation to\" |= \"succeeded\""
        read1 (fn read1 [a b]
                (let [lines (for [s (get-in (grafana loki-uid "/loki/api/v1/query_range" {:query q :start (str a) :end (str b) :limit (str loki-limit)}) [:data :result])
                                  [_ l] (:values s)]
                              l)]
                  (cond (< (count lines) loki-limit) (vec (keep #(pr/parse-sync (json/parse-string % true)) lines))
                        (<= (- b a) 60) (throw (ex-info "too many sync log lines" {}))
                        :else (let [m (+ a (quot (- b a) 2))] (into (read1 a m) (read1 m b))))))]
    (vec (apply concat (pmap (fn [a] (read1 a (min to (+ a pr/week)))) (range from to pr/week))))))

(defn cached-sync-logs
  "ログは過ぎた分が変わらないので prod-syncs.edn に残し、前回の終わりの 1 時間前から先だけ読む（1 回で 35 日を読むと Loki が重い）。"
  [from to]
  (let [{:keys [since until syncs]} (read-edn "prod-syncs.edn" nil)
        ok? (and until (<= since from) (<= from until to))
        a (if ok? (- until 3600) from)
        all (vec (distinct (concat (when ok? (filter #(and (>= (:t %) from) (< (:t %) a)) syncs)) (sync-logs a to))))]
    (write-edn! "prod-syncs.edn" {:since from :until to :syncs all})
    all))

(defn argo-apps []
  (:items (json/parse-string (:out (p/shell {:out :string :err :string :timeout 60000} "kubectl" "get" "applications.argoproj.io" "-n" "argocd" "-o" "json")) true)))

(defn app-sources
  "app の source。Helm の ref source には、ほかの source が渡す $ref/ の values file を付ける（収集器と同じ決まり）。"
  [a]
  (let [ss (or (seq (get-in a [:spec :sources])) [(get-in a [:spec :source])])]
    (vec (for [s ss]
           (cond-> {:repo (:repoURL s)}
             (:path s) (assoc :path (:path s))
             (and (:ref s) (not (:path s)))
             (assoc :paths (vec (for [o ss f (get-in o [:helm :valueFiles]) :let [pre (str "$" (:ref s) "/")] :when (str/starts-with? f pre)]
                                  (subs f (count pre))))))))))

(defn app-history [a]
  (for [h (get-in a [:status :history]) :let [t (epoch (:deployedAt h))] :when t]
    {:app (get-in a [:metadata :name]) :t t :revisions (vec (or (seq (:revisions h)) [(:revision h)]))}))

(defn prod-git
  "git の問い合わせ。取れた結果（commit は変わらないので後でも同じ）だけを prod-git.edn に残す。取れなかったもの（nil）は次に問い直す。
  :save! は今回使ったものだけを書く。"
  [d]
  (let [used (atom {})
        memo (remember (read-edn "prod-git.edn" {}) used)
        tree (memo :tree (fn [rev path]
                           (let [spec (if (str/blank? path) (str rev "^{tree}") (str rev ":" (str/replace path #"/+$" "")))]
                             (or (some-> (git-ok d "rev-parse" "--verify" "-q" spec) str/trim)
                                 (when (git-ok d "cat-file" "-e" (str rev "^{commit}")) :absent)))))
        pr-earliest (memo :pr (fn [n sha]
                                (when-let [mb (git-ok d "merge-base" (str sha "^") (str "refs/pull/" n "/head"))]
                                  (some->> (git-ok d "log" "--format=%at" (str (str/trim mb) ".." "refs/pull/" n "/head"))
                                           str/split-lines (remove str/blank?) (map parse-long) seq (apply min)))))
        ;; mirror は中身なしなので、kustomization の中身は初回だけ git が GitHub から取る。結果は :read-files に残るので中身は残さない
        blob ((remember {} (atom {})) :blob (fn [sha] (git-ok d "cat-file" "blob" sha)))]
    {:tree tree
     ;; spec.md 1.1 の規則を変えたら key の番号も変える（古い規則の結果を使わないため）
     :read-files (memo :read-files-1 (fn [rev path app]
                                       (dora/read-files {:files #(some-> (git-ok d "ls-tree" "-r" "-t" "-z" "--full-tree" %) dora/parse-ls-tree) :blob blob}
                                                        rev path app)))
     :ancestor? (memo :ancestor (fn [a b] (case (int (:exit (git* d "merge-base" "--is-ancestor" a b))) 0 true 1 false nil)))
     :changes (memo :changes
                    (fn [from to paths]
                      (when-let [out (apply git-ok d "log" "--format=%H%x1f%at%x1f%ct%x1f%s%x1f%b%x1e" (str from ".." to) "--" (map #(if (str/blank? %) "." %) paths))]
                        (vec (for [chunk (str/split out #"\x1e") :let [chunk (str/triml chunk)] :when (not (str/blank? chunk))
                                   :let [[sha at ct subject body] (str/split chunk #"\x1f" 5)
                                         n (some->> (re-find #"\(#(\d+)\)\s*$" subject) second parse-long)
                                         c {:sha sha :subject subject :body (or body "") :author-time (parse-long at) :commit-time (parse-long ct)}]]
                               (assoc c :time (dora/change-time c (if n {n (pr-earliest n sha)} {}))))))))
     :save! #(write-edn! "prod-git.edn" @used)}))

(defn read-incidents []
  (vec (for [f (fs/glob (fs/path vault "Incidents" "Tickets") "INC-*.md")
             :let [[_ fm] (re-find #"(?s)\A---\n(.*?)\n---" (slurp (str f)))]
             :when fm]
         (into {} (for [[_ k v] (re-seq #"(?m)^([a-z_]+):[ \t]*(.*)$" fm)] [(keyword k) (str/trim (str/replace v #"^\"|\"$" ""))])))))

(defn route-runs
  "宣言した経路の、今週と前週に成功した main の実行の数（空振りを含むので配備の数ではない）。"
  [t]
  (let [iso #(str (java.time.Instant/ofEpochSecond %))
        n (fn [repo f from to] (:total_count (gh (str "repos/" repo "/actions/workflows/" f "/runs?branch=main&status=success&per_page=1&created=" (iso (inc from)) ".." (iso to)))))]
    (->> pr/routes
         (sort-by (comp :label val))
         (filter #(= :unmeasured (:status (val %))))
         (pmap (fn [[[repo f] r]] (assoc r :file f :now (n repo f (- t pr/week) t) :prev (n repo f (- t (* 2 pr/week)) (- t pr/week)))))
         doall vec)))

(defn workflows [repo]
  (loop [page 1 acc []]
    (let [{:keys [total_count workflows]} (gh (str "repos/" repo "/actions/workflows?per_page=100&page=" page))
          acc (into acc (filter #(= "active" (:state %)) workflows))]
      (if (< (* 100 page) total_count) (recur (inc page) acc) acc))))

(defn production-facts
  "原資料をまとめて読む。どれかが読めなければ投げる（review が prod-unreadable にする）。"
  [t]
  (let [step (fn [n f] (future (try (let [s (System/currentTimeMillis) v (f)]
                                      (binding [*out* *err*] (println "read" n (- (System/currentTimeMillis) s) "ms"))
                                      v)
                                    (catch Exception e
                                          (binding [*out* *err*] (println "production read failed:" n (ex-message e)))
                                          (throw (ex-info n {:step n}))))))
        now* (step "Prometheus" #(prod-metrics t)) prev* (step "Prometheus" #(prod-metrics (- t pr/week)))
        logs* (step "Argo CD のログ" #(cached-sync-logs (- t (* 35 dora/day)) t))
        argo* (step "Argo CD の履歴" argo-apps)
        dir* (step "lolice の git" #(mirror! "boxp/lolice" true))
        runs* (step "GitHub Actions" #(route-runs t))
        undeclared* (step "GitHub Actions" #(doall (mapcat (fn [r] (pr/undeclared r (workflows r))) ["boxp/arch" "boxp/lolice"])))
        argo @argo*]
    {:t t :now @now* :prev @prev* :logs @logs* :history (mapcat app-history argo)
     :sources (into {} (for [a argo] [(get-in a [:metadata :name]) (app-sources a)]))
     :git (assoc (prod-git @dir*) :remediations (dora/read-remediations (partial git-ok @dir*))) :incidents (read-incidents) :routes @runs* :undeclared @undeclared*}))

(defn week-row [{:keys [windows]} events to]
  (let [ms (vals (get windows "7d"))]
    (assoc
     (pr/totals ms)
     :apps (count ms) :active-apps (count (filter #(pos? (or (:deployments %) 0)) ms))
     :recovery (keep :recovery-p50 ms)
     :lead (pr/lead-summary (filter #(and (> (:t %) (- to pr/week)) (<= (:t %) to)) events)))))

(defn fmt-h [s] (if s (format "%.1f 時間" (/ (double s) 3600)) "値なし"))

(defn names [xs] (let [xs (distinct xs)] (str (str/join "、" (take 6 xs)) (when (> (count xs) 6) (str " ほか " (- (count xs) 6) " 件")))))

(defn production
  "原資料 → 前週比・照合・遅い変更。入出力なし（git の読み取りだけ引数の関数）。"
  [{:keys [t now prev logs history sources git incidents routes undeclared]}]
  (let [to (:last-success now) prev-to (:last-success prev)]
    (when (or (nil? to) (> (- t to) pr/stale-s)) (throw (ex-info "本番の収集器が止まっている" {})))
    (when-not prev-to (throw (ex-info "前週の本番の値がない" {})))
    (let [{:keys [syncs log-gaps time-mismatch ambiguous]} (pr/reference logs history)
          by-app (->> (pr/records syncs sources) (group-by :app)
                      (pmap (fn [[a rs]] [a (dora/analyze rs git (dora/other-paths sources a))])) (into {}))
          known (set (keys (get-in now [:windows "7d"])))
          nested (pr/overlaps sources)
          unread (pr/unread nested by-app (- to pr/week) to)
          lead-out (pr/unread nested by-app (- prev-to pr/week) to)
          events (mapcat val (apply dissoc (select-keys by-app known) lead-out))
          in-week? #(and (> (:t %) (- to pr/week)) (<= (:t %) to))
          unclear (filter in-week? ambiguous)
          cmp (for [[a c] (sort-by key (get-in now [:windows "7d"]))]
                (pr/compare-app {:app a :from (- to pr/week) :to to :events (get by-app a []) :collector c :ambiguous? (some #(= a (:app %)) unclear)}))
          kinds (group-by :kind cmp)
          inc (pr/incidents incidents {:to to :now t})
          links (mapv #(pr/link-incident % by-app) (:deployment inc))
          unlinked (pr/unlinked links)
          missing (pr/app-diff (:argo-apps now) known)
          times (filter in-week? time-mismatch)
          live (filter #(pos? (:now %)) routes)
          app-check (fn [k label] (let [xs (get kinds k)]
                                    {:value (count xs)
                                     :text (str label ": " (names (for [x xs] (str (:app x) "（原資料 " (:reference x) " / 収集器 " (or (:collector x) "値なし") "、配備 " (:deploys-reference x) " / " (or (:deploys-collector x) "値なし") "）"))))}))]
      {:to to :now (week-row now events to) :prev (week-row prev events prev-to)
       :log-gaps (count (filter in-week? log-gaps)) :nested nested :lead-out lead-out :outcome-missing (map :app (filter :outcome-missing? cmp)) :uncheckable (map :app (:uncheckable kinds)) :edge (map :app (:edge kinds)) :checked (count cmp)
       :reference (reduce + (map :reference cmp)) :collector (reduce + (keep :collector cmp))
       :incidents (assoc inc :links links) :routes routes
       :audit {"audit:app-missing" {:value (count missing) :text (str "Argo CD と収集器の片方にしかない app: " (names missing))}
               "audit:sync-missing" (app-check :sync-missing "収集器の同期記録が原資料より少ない（計上漏れ）")
               "audit:sync-extra" (app-check :sync-extra "収集器の同期記録が原資料より多い（重複か原資料の欠け）")
               "audit:deploy-count" (app-check :deploy-count "配備か失敗の数が違う")
               "audit:recovery" (let [xs (:recovery kinds) v (fn [n s] (if n (str n " 件" (when s (str " " (fmt-h s)))) "値なし"))]
                                  {:value (count xs)
                                   :text (str "復旧の件数か時間が違う: "
                                              (names (for [x xs] (str (:app x) "（原資料 " (v (:recoveries-reference x) (:recovery-reference x))
                                                                      " / 収集器 " (v (:recoveries-collector x) (:recovery-collector x)) "）"))))})
               "audit:incident-time" {:value (count (:bad-time inc))
                                      :text (str "時刻が未来か読めない障害記録（件数に入れていない）: " (names (map :id (:bad-time inc))))}
               "audit:lead-time" (app-check :lead-time "リードタイムの中央値が 10 分以上違う")
               "audit:gap" (app-check :gap "観測の起点が期間内に進んだ（欠測）")
               "audit:path-overlap" {:value (count unread) :text (str "path がほかの app を含み、読むファイルを求められない同期がある app: " (names unread))}
               "audit:time" {:value (+ (count times) (count unclear))
                             :text (str "Argo CD の履歴とログの時刻が 2 分より離れている: " (names (map :app times))
                                        (when (seq unclear) (str " / 別の再同期と区別できない: " (names (map :app unclear)))))}
               "audit:failure-link" {:value (count unlinked)
                                     :text (str "配備起因の障害記録と収集器の失敗が結び付かない: " (names (map #(str (:id %) "=" (name (:link %))) unlinked)))}
               "audit:route-undeclared" {:value (count undeclared) :text (str "宣言のない配信らしい workflow: " (names (map #(str/join ":" %) undeclared)))}
               "audit:route-unmeasured" {:value (count live) :text (str "計測のない本番の配信経路が今週動いた: " (names (map #(str (:label %) " " (:now %) " 回") live)))}}})))

(defn collect-production!
  "本番の前週比と照合の結果を production.edn 1 ファイルへ置き換えて書く。読めない回も、読めないことを書く（前の値を今の値に見せない）。"
  []
  (let [t (now)
        r (try (let [f (production-facts t) r (production f)]
                 ((:save! (:git f)))
                 (assoc r :lead (get-in r [:now :lead]) :failed (get-in r [:now :failed]) :failed-missing (get-in r [:now :missing :failed])
                        :deployments (get-in r [:now :failed-of]) :all-deployments (get-in r [:now :deployments])))
               (catch Exception e
                 (let [c (if (instance? java.util.concurrent.ExecutionException e) (ex-cause e) e)]
                   (binding [*out* *err*] (println "production failed:" (ex-message c)))
                   {:unreadable (if (instance? clojure.lang.ExceptionInfo c) (ex-message c) "集計の失敗")})))]
    (write-edn! "production.edn" (assoc r :at t))
    (if-let [u (:unreadable r)]
      (do (println "production unreadable:" u) (System/exit 1))
      (println "production ok: deployments" (:all-deployments r) "reference syncs" (:reference r) "collector syncs" (:collector r)
               "mismatches" (into (sorted-map) (for [[k {:keys [value]}] (:audit r) :when (pos? value)] [k value]))))))

(defn read-production [t]
  (let [{:keys [at] :as r} (read-edn "production.edn" nil)]
    (cond (nil? at) {:unreadable "本番の読み取りの結果がない"}
          (> (- t at) pr/stale-s) {:unreadable "本番の読み取りの結果が 3 時間より古い"}
          :else r)))

(defn ticket-field [id k]
  (let [f (fs/path vault "Tickets" (str id ".md"))]
    (when (fs/exists? f) (not-empty (second (re-find (re-pattern (str "(?m)^" k ":[ \\t]*(\\S*)")) (slurp (str f))))))))

(defn effects [day measures]
  (let [f (fs/path vault "Projects" "lolice-dora-metrics" "tracking.md")]
    (->> (when (fs/exists? f) (pr/tracking-rows (slurp (str f))))
         (filter #(= "done" (ticket-field (:ticket %) "status")))
         (map #(pr/effect (assoc % :closed (ticket-field (:ticket %) "closed")) day (get measures (:key %))))
         (remove #(= :expired (:verdict %))) vec)))

;; ---- レビュー ----

(defn open-ticket? [id]
  (let [f (fs/path vault "Tickets" (str id ".md"))
        status (when (fs/exists? f) (second (re-find #"(?m)^status:[ \t]*(\S+)" (slurp (str f)))))]
    (boolean (and status (not (#{"done" "archived" "cancelled"} status))))))

(defn tracked []
  (let [f (fs/path vault "Projects" "lolice-dora-metrics" "tracking.md")
        text (if (fs/exists? f) (slurp (str f)) "")]
    (dl/tracking text (set (filter open-ticket? (re-seq #"BOXP-\d+" text))))))

(defn- fmt-q [q] (if q (str (fmt-h (:p50 q)) " / " (fmt-h (:p90 q)) "（n=" (:n q) "）") "対象なし"))

(def link-ja {:linked "一致" :not-counted "配備は特定、収集器では失敗に数えていない（復旧時刻も照合できない）" :time-mismatch "時刻が 1 時間より離れている"
              :outside-window "復旧が配備の 7 日より後なので、決まりどおり変更失敗に数えない（食い違いに入れない）"
              :recovery-mismatch "失敗は一致、復旧の時刻が 1 時間より離れているか片方にしかない"
              :not-found "原因の revision が lolice の配備にない" :order-error "復旧が原因の配備より前"})
(def verdict-ja {:improved "改善" :worse "悪化" :unchanged "変化なし" :undecided "判定できない" :waiting "観測待ち（完了から 7 日未満）"})

(defn production-report [{:keys [unreadable now prev audit checked reference collector log-gaps nested lead-out uncheckable edge outcome-missing incidents routes]}]
  (str "## 本番（lolice / Argo CD）\n\n"
       (if unreadable
         (str "読めないため値なし（0 ではない）: " unreadable "\n\n")
         (let [row (fn [l f] (str "| " l " | " (f now) " | " (f prev) " |\n"))
               lead (fn [k] #(fmt-q (get-in % [:lead k])))
               part (fn [m k] (let [n (get-in m [:missing k] 0)] (when (pos? n) (str "（値なし " n " app を除く）"))))
               total (fn [k] #(if (nil? (k %)) "値なし" (str (k %) (part % k))))]
           (str "| 項目 | 今週 | 前週 |\n|---|---|---|\n"
                (row "配備数" (total :deployments))
                (row "配備のあった app / 全 app" #(str (:active-apps %) " / " (:apps %) (part % :deployments)))
                (row "リードタイム 中央値 / p90: PR の変更" (lead :pr))
                (row "うち commit → merge" (lead :commit-to-merge))
                (row "うち merge → 配備" (lead :merge-to-deploy))
                (row "リードタイム 中央値 / p90: image の自動更新" (lead :auto))
                (row "PR 番号のない変更（分位点に入れない）" #(get-in % [:lead :other] 0))
                (row "変更失敗 / 配備（revert・rollback・Hotfix-For・手当ての宣言で見えたものだけ）" #(if (nil? (:failed %)) "値なし" (str (:failed %) " / " (or (:failed-of %) "値なし") (part % :failed))))
                (row "失敗配備からの復旧（app ごとの中央値）" #(cond (nil? (:recoveries %)) "値なし"
                                                                 (seq (:recovery %)) (str (str/join "、" (map fmt-h (:recovery %))) "（n=" (:recoveries %) "）" (part % :recoveries))
                                                                 :else (str "対象なし" (part % :recoveries))))
                (row "手直しの配備" (total :rework))
                (when (seq nested) (str "\npath がほかの app を含む app: " (names nested) "。2026-12-25 から kustomization が読むファイルの変更だけを数える（それより前に記録された収集器の値は、下の app の変更も含む）。\n"))
                (when (seq lead-out) (str "\nリードタイムと遅い変更から外した app（読むファイルを求められない同期がある）: " (names lead-out) "。\n"))
                "\n### 遅い変更（PR、今週）\n\n"
                (if-let [slow (seq (get-in now [:lead :slow]))]
                  (str "| PR | app | 全体 | commit → merge | merge → 配備 |\n|---|---|---|---|---|\n"
                       (str/join (for [s slow] (str "| lolice#" (:pr s) " | " (:app s) " | " (fmt-h (:lead s)) " | " (fmt-h (:commit-to-merge s)) " | " (fmt-h (:merge-to-deploy s)) " |\n"))))
                  "対象なし。\n")
                "\n### 原資料との照合\n\n"
                "同期記録: 原資料 " reference " 件 / 収集器 " collector " 件（" checked " app）。原資料のうち、ログになく Argo CD の履歴で補った同期 " log-gaps " 件。"
                (if (seq uncheckable) (str "配備の数を照合できない app: " (names uncheckable) "。") "")
                (if (seq edge) (str "期間の境目の同期のため、一致と言い切れない app: " (names edge) "。") "")
                (if (seq outcome-missing) (str "失敗か復旧の値がなく、照合できない app（0 件ではない）: " (names outcome-missing) "。") "") "\n\n"
                "| 照合 | 食い違い | 内容 |\n|---|---|---|\n"
                (str/join (for [[k {:keys [value text]}] (sort-by key audit)] (str "| " k " | " value " | " (if (pos? value) text "なし") " |\n")))
                "\n障害記録（直近 28 日 " (:total incidents) " 件）: 配備起因（確認済み） " (count (:deployment incidents)) "、配備起因ではない " (:non-deployment incidents)
                "、原因未確認 " (:unconfirmed incidents) "。変更失敗の数には足していない。\n"
                (when (seq (:links incidents))
                  (str "\n| 記録 | app | 結び付き |\n|---|---|---|\n"
                       (str/join (for [l (:links incidents)] (str "| " (:id l) " | " (:app l) " | " (link-ja (:link l)) " |\n")))))
                "\n## Kubernetes 外の本番配信（未計測。成功した workflow の実行の数で、配備の数ではない）\n\n"
                "| 経路 | 今週 | 前週 |\n|---|---|---|\n"
                (str/join (for [r routes :when (pos? (+ (:now r) (:prev r)))] (str "| " (:label r) " | " (:now r) " | " (:prev r) " |\n")))
                "\n")))))

(defn effects-report [rows]
  (str "\n## 改善の効果（完了した票の key を測り直す）\n\n"
       (if (seq rows)
         (str "| key | 票 | 起点 | 今 | 判定 |\n|---|---|---|---|---|\n"
              (str/join (for [{:keys [key ticket since baseline value n verdict]} rows]
                          (str "| " key " | [[Tickets/" ticket "]] | " (if baseline (str baseline "（" since "）") "記録なし") " | "
                               (if value (str (double value) (when n (str "（n=" n "）"))) "値なし") " | " (verdict-ja verdict) " |\n"))))
         "対象なし。\n")))

(defn- site-unreadable? [s t] (let [at (:last-success s)] (or (nil? at) (> (- t at) dl/stale-s))))

(defn sites-findings [sites t]
  (let [bad (for [app (sort (keys st/sites)) :let [s (get sites app)]
                  :when (or (site-unreadable? s t) (= :incomplete (get-in s [:windows "7d" :dora :status :deployment-frequency])))]
              app)]
    (if (seq bad)
      [{:key "sites-unreadable" :value (count bad) :text (str "本番サイトの配信が読めないか判定不能で、数字で判断できない: " (str/join "、" bad))}]
      [])))

(defn sites-report [sites t]
  (let [apps (sort (keys st/sites))
        n #(get-in % [:dora :deployments] "値なし")
        lead #(if (:deployments (:dora %)) (fmt-q (get-in % [:dora :lead])) "値なし")
        runs (for [app apps :let [s (get sites app) r (get-in s [:windows "7d" :runs])] :when (and r (not (site-unreadable? s t)))] [app r])
        manual (reduce + (keep #(get-in sites [% :windows "7d" :manual-rollbacks]) (map first runs)))]
    (str "## Kubernetes 外の本番配信（計測済み。サイトごと）\n\n"
         "| サイト | 配備 今週 | 前週 | リードタイム 中央値 / p90 今週 | 前週 |\n|---|---|---|---|---|\n"
         (str/join (for [app apps :let [s (get sites app) w (get-in s [:windows "7d"]) p (:prev s)]]
                     (if (site-unreadable? s t)
                       (str "| " app " | 読めない（0 ではない） | - | - | - |\n")
                       (str "| " app " | " (n w) " | " (n p) " | " (lead w) " | " (lead p) " |\n"))))
         "\n配備は、配信中の中身が変わったものだけ。変更失敗率・復旧時間・手直し率は未計測（boxp/arch に失敗を記録する決まりがなく、見えていない。0 ではない）。\n"
         "\n今週に終わった実行（attempt ごと）の内訳:\n\n"
         "| サイト | 実行 | 配備 | 同じ中身の出し直し | 届く前の失敗 | 配備後の失敗（差し戻し成功） | 同（差し戻し失敗） | その他（起点・取り消し・出していない） | 判定不能 |\n|---|---|---|---|---|---|---|---|---|\n"
         (str/join (for [[app r] runs]
                     (str "| " app " | " (reduce + (vals r)) " | "
                          (str/join " | " [(:deployment r) (:redeploy r) (:failed-before r) (:rolled-back r) (:rollback-failed r) (+ (:baseline r) (:cancelled r) (:not-shipped r)) (:undecided r)]) " |\n")))
         (when (pos? manual) (str "\n手動の差し戻し " manual " 件（配備にも失敗にも数えていない）。\n"))
         "\n")))

(defn report [day {:keys [items]} windows prod effs & [sites t]]
  (let [w (get windows "7d") w28 (get windows "28d")
        dora (fn [l m] (str "| " l " | " (name (get-in m [:status :deployment-frequency])) " | " (:deployments m "値なし") " | "
                            (fmt-h (get-in m [:lead :p50])) " | " (or (:failed m) (name (get-in m [:status :change-fail-rate]))) " | " (if-let [o (:observed-days m)] (format "%.1f" o) "-") " |\n"))]
    (str "# 配信の定期レビュー " day "\n\n仕様: [[Projects/lolice-dora-metrics/delivery-spec]]（本番は 8 章）。本番・Kubernetes 外・試遊の数字は足さない。\n\n"
         (production-report prod)
         (sites-report sites t)
         "## DORA（試遊）\n\n対象: " (:app product) " / " (:target product) "（試遊。この製品に本番の配信経路はなく unobserved）。\n\n"
         (if (nil? windows)
           "収集の結果がなく値なし（0 ではない）。\n"
           (str "| 期間 | 状態 | 配信 | リードタイム中央値 | 失敗した配信 | 観測日数 |\n|---|---|---|---|---|---|\n"
                (dora "7d" w) (dora "28d" w28)))
         "\n## 所見（直近 7 日。本番の照合・詰まりと、試遊の工程の診断）\n\n"
         (if (seq items)
           (str "| key | 扱い | 根拠 |\n|---|---|---|\n"
                (str/join (for [{:keys [key disposition ticket text]} items]
                            (str "| " key " | " (name disposition) (when ticket (str "（[[Tickets/" ticket "]]）")) " | " text " |\n")))
                "\n扱い: tracked=tracking.md に同じ key の未完の票がある（知らせない） / notify=新しい・悪化・再発 / known=前回から変わらない。notify の所見は週次の agent が既存の票を探し、なければ担当つきで起票する（仕様 8.7）。起票したら [[Projects/lolice-dora-metrics/tracking]] に key と起点の値を書く。\n")
           "所見なし。\n")
         (effects-report effs))))

(defn review! [dry?]
  (let [t (now) day (str (.toLocalDate (.atZone (java.time.Instant/ofEpochSecond t) (java.time.ZoneId/of "Asia/Tokyo"))))
        dir (str (fs/path vault "Projects" "lolice-dora-metrics" "reviews")) sf (str (fs/path dir "state.edn"))
        {:keys [steps windows ci ci-pending deploy-runs last-success]} (read-edn "review-input.edn" {})
        in {:ci ci :ci-pending ci-pending :deploy-runs deploy-runs
            :steps (when last-success (steps-in steps last-success (* 7 dora/day))) :incomplete? (or (nil? windows) (= :incomplete (get-in windows ["7d" :coverage])))
            :age-s (some->> last-success (- t))}
        prod (read-production t)
        sites (read-sites)
        effs (effects day (merge (dl/measures in {:now last-success}) (when-not (:unreadable prod) (pr/measures prod))))
        res (dl/triage (concat (pr/findings prod) (sites-findings sites t) (dl/findings in {:now last-success})) (if (fs/exists? sf) (edn/read-string (slurp sf)) {}) (tracked)
                       #(if (pr/production-key? %) (pr/unjudged? prod %) (dl/unjudged? in {:now last-success} %)))
        acked (pr-str (into (sorted-map) (:acked res)))
        ack (when (some #(= :notify (:disposition %)) (:items res)) (str day "-" (subs (sha256 acked) 0 12)))
        f (str (fs/path dir (str day ".md")))]
    (when-not dry?
      (atomic! f (report day res windows prod effs sites t))
      (atomic! sf (pr-str (:state res)))
      ;; 知らせた値は、知らせた後の --ack で残す（途中で止まったら次も notify）
      (atomic! (str (fs/path dir "pending-ack.edn")) (pr-str {:ack ack :state acked})))
    (when dry? (binding [*out* *err*] (println (report day res windows prod effs sites t))))
    (println (json/generate-string {:day day :report (when-not dry? f) :dry_run dry? :ack (when-not dry? ack)
                                    :notify (for [i (:items res) :when (= :notify (:disposition i))] (select-keys i [:key :value :text]))
                                    :items (map #(select-keys % [:key :value :disposition :ticket :text]) (:items res))
                                    :effects effs}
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
    "production" (do (collect-production!) (shutdown-agents))
    "review" (if (= "--ack" (second *command-line-args*))
               (ack! (nth *command-line-args* 2 nil))
               (review! (= "--dry-run" (second *command-line-args*))))
    (do (println "usage: delivery_metrics.bb <collect|production|review [--dry-run | --ack <ack>]>") (System/exit 2))))
