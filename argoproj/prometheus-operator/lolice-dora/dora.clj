(ns lolice.dora
  "BOXP-762: lolice 本番配備の DORA 5 指標（仕様: Obsidian Projects/lolice-dora-metrics/spec.md）。
  入出力を持たない純粋な判定だけを置く。git の問い合わせは引数の関数で受け取る:
    {:tree      (fn [rev path] tree-sha / :absent（revision はあるが path が無い）/ nil（revision が無い）)
     :changes   (fn [from to paths] [{:sha :subject :body :time} ...])  ; :time は仕様 3.1 の変更時刻
     :ancestor? (fn [a b] bool)                                       ; a が b の祖先か
     :read-files (fn [rev path app] {path sha} / :absent / nil)       ; 下の read-files（仕様 1.1 の対象の app だけに使う）
     :remediations [{:app :failed :fixed ...}]}                       ; 手当ての宣言（仕様 3.2 の 3b。なくてもよい）"
  (:require [clj-yaml.core :as yaml]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def day 86400)
(def rework-window (* 7 day))

(defn lolice-source?
  "git の tree と変更を比べる source か。lolice のほか、収集器が :tracked を付けた source も比べる（BOXP-924）。"
  [{:keys [repo tracked]}]
  (boolean (or tracked (and repo (re-find #"github\.com[/:]boxp/lolice(\.git)?/?$" repo)))))

(defn source-paths
  "lolice source の比べる path。収集器が :paths（Helm の ref source なら $ref/ の valueFiles）を入れる。
  無ければ :path、それも無ければ repo 全体。"
  [src]
  (or (:paths src) [(or (:path src) "")]))

;; ---- path がほかの app を含む app の「読むファイル」（仕様 1.1。BOXP-1419） ----

(defn- norm-path
  "dir から見た f を repo の根からの path にする。根より上・絶対 path は nil。"
  [dir f]
  (when-not (str/starts-with? f "/")
    (some->> (reduce (fn [acc x] (case x ("" ".") acc ".." (if (seq acc) (pop acc) (reduced nil)) (conj acc x)))
                     [] (str/split (str dir "/" f) #"/"))
             (str/join "/"))))

(defn contains-path?
  "path a が path b を真に含むか（同じ path・名前の前半だけが同じ path は含まない）。"
  [a b]
  (let [a (norm-path "" (or a "")) b (norm-path "" (or b ""))]
    (boolean (and a b (not= a b) (or (= a "") (str/starts-with? b (str a "/")))))))

(defn other-paths
  "今の app → source の一覧から、app 以外の lolice の path。"
  [sources app]
  (distinct (for [[a ss] sources :when (not= a app) s ss :when (and (lolice-source? s) (:path s))] (:path s))))

(def ^:private kustomization-names ["kustomization.yaml" "kustomization.yml" "Kustomization"])
(def ^:private fileless-keys
  "ファイルを指さないと分かっているキー。ここにも refs にもないキーは unknown にする。"
  #{"apiVersion" "kind" "metadata" "namespace" "namePrefix" "nameSuffix" "images" "labels" "commonLabels"
    "commonAnnotations" "generatorOptions" "replicas" "buildMetadata" "sortOptions"})
(def ^:private remote-ref #"^(?:git::)?(?:[a-z+]+://|git@|(?:www\.)?github\.com[/:])")

(defn- unknown! [why] (throw (ex-info why {::unknown true})))
(defn- known-keys! [m ks] (when-not (and (map? m) (every? ks (keys m))) (unknown! "unsupported key")))
(defn- items [v] (cond (nil? v) [] (sequential? v) v :else (unknown! "not a list")))

(defn- refs
  "kustomization の中身 → [{:ref 指す先 :dir? ディレクトリを指してよいか}]。その場に書いた patch は除く。"
  [k]
  (known-keys! k (into fileless-keys ["resources" "components" "transformers" "patches" "patchesJson6902" "patchesStrategicMerge"
                                      "configMapGenerator" "secretGenerator"]))
  (let [inline? #(and (string? %) (or (str/includes? % "\n") (str/starts-with? (str/triml %) "{")))
        out (concat
             (for [n ["resources" "components"] r (items (k n))] {:ref r :dir? true})
             (for [r (items (k "transformers")) :when (not (inline? r))] {:ref r :dir? true})
             (for [r (items (k "patchesStrategicMerge")) :when (not (inline? r))] {:ref r})
             (for [n ["patches" "patchesJson6902"] x (items (k n))
                   :let [_ (known-keys! x #{"path" "patch" "target" "options"})] :when (contains? x "path")]
               {:ref (x "path")})
             (for [n ["configMapGenerator" "secretGenerator"] g (items (k n))
                   :let [_ (known-keys! g #{"name" "namespace" "behavior" "type" "options" "literals" "files" "envs" "env"})]
                   r (concat (for [f (items (g "files"))] (if (string? f) (last (str/split f #"=" 2)) f))
                             (items (g "envs")) (when (contains? g "env") [(g "env")]))]
               {:ref r}))]
    (doseq [{r :ref} out] (when-not (and (string? r) (not (str/blank? r))) (unknown! "not a path")))
    out))

(defn parse-ls-tree
  "`git ls-tree -r -t -z --full-tree <rev>` の出力 → read-files の :files の形。"
  [out]
  (into {} (for [l (str/split out #"\x00") :when (seq l)
                 :let [[meta path] (str/split l #"\t" 2) [mode type sha] (str/split meta #" ")]]
             [path {:type type :mode mode :sha sha}])))

(defn read-files
  "revision rev で app の path の kustomization が読むファイル → {path blob-sha}。path が無ければ :absent、求められなければ nil。
    :files (fn [rev] {path {:type \"blob\"/\"tree\" :mode :sha}}（ディレクトリも含む repo 全体）/ nil（revision が無い）)
    :blob  (fn [sha] 中身 / nil（読めない）)"
  [{:keys [files blob]} rev path app]
  (when-let [ls (files rev)]
    (let [root (or (norm-path "" path) "")
          at (fn [dir n] (if (= "" dir) n (str dir "/" n)))
          plain! (fn [p] (let [{:keys [type mode sha]} (ls p)]
                           (when-not (and (= "blob" type) (not= "120000" mode)) (unknown! "not a regular file"))
                           [p sha]))
          walk (fn walk [dir seen]
                 (when (seen dir) (unknown! "cycle"))
                 (let [ks (filter ls (map #(at dir %) kustomization-names))
                       _ (when-not (= 1 (count ks)) (unknown! "no single kustomization"))
                       [_ sha :as self] (plain! (first ks))
                       k (yaml/parse-string (or (blob sha) (unknown! "unreadable")) :keywords false)]
                   (into [self]
                         (mapcat (fn [{:keys [ref dir?]}]
                                   (let [p (norm-path dir ref) e (when p (ls p))]
                                     (cond (and dir? p (or (= "" p) (= "tree" (:type e)))) (walk p (conj seen dir))
                                           e [(plain! p)]
                                           (re-find remote-ref ref) []
                                           :else (unknown! "missing file")))))
                         (refs k))))]
      (if-not (or (= "" root) (= "tree" (:type (ls root))))
        :absent
        ;; YAML の誤りも、対応していない書き方も、数えずに unknown にする（仕様 1.1 の 4）
        (try (into (into {} (walk root #{}))
                   (for [n [".argocd-source.yaml" (str ".argocd-source-" app ".yaml")] :when (ls (at root n))] (plain! (at root n))))
             (catch Exception _ nil))))))

(defn- nested? [others src] (and (:path src) (some #(contains-path? (:path src) %) others)))

(defn- source-state [{:keys [git app others]} rev src]
  (cond (not (lolice-source? src)) rev
        (nested? others src) [(or ((:read-files git) rev (:path src) app) ::unknown)]
        :else (mapv #(or ((:tree git) rev %) ::unknown) (source-paths src))))

(defn- change-paths
  "変更を調べる path。1.1 の対象は、前後どちらかの revision で読むファイル（仕様 3.1 の 1）。"
  [{:keys [git app others]} from to src]
  (if (nested? others src)
    (->> [from to] (map #((:read-files git) % (:path src) app)) (filter map?) (mapcat keys) distinct sort vec)
    (source-paths src)))

(defn- state
  "source が無い・revision と数が合わない記録は、何と比べるか分からないので unknown（仕様 1 の 4・6）。"
  [ctx {:keys [revisions sources]}]
  (if (and (seq sources) (= (count revisions) (count sources)))
    (mapv (partial source-state ctx) revisions sources)
    [::unknown]))

(defn- lolice-rev [{:keys [revisions sources]}]
  (some (fn [[r s]] (when (lolice-source? s) r)) (map vector revisions sources)))

(defn- changes
  "配備の変更一覧。lolice source のどれか 1 つでも git log が取れない（nil）なら nil = 不明（仕様 3.1 の 5）。
  空の一覧（本当に commit なし）と取れなかったことを分ける。"
  [ctx p e]
  (let [per (for [[from to s] (map vector (:revisions p) (:revisions e) (:sources e))
                  :let [ps (when (lolice-source? s) (change-paths ctx from to s))]
                  ;; 比べる path が 0 個（values file を渡さない ref source）は lolice の変更なし（仕様 3.1 の 6）
                  :when (seq ps)]
              ((:changes (:git ctx)) from to ps))]
    (when (every? some? per)
      (reduce (fn [acc c] (if (some #(= (:sha %) (:sha c)) acc) acc (conj acc c))) [] (apply concat per)))))

(defn- classify-segment [ctx recs]
  (loop [[e & more] (sort-by :id recs) p nil out []]
    (if-not e
      out
      (let [cls (cond
                  (or (nil? p) (not= (:id e) (inc (:id p)))) :baseline
                  (= (:revisions e) (:revisions p)) :resync
                  :else (let [se (state ctx e) sp (state ctx p)]
                          (cond (some #{::unknown} (flatten (concat se sp))) :unknown
                                (= se sp) :no-change
                                :else :deployment)))
            ev (cond-> (assoc e :class cls :prev p)
                 (= cls :deployment) (as-> ev (let [cs (changes ctx p e)]
                                      (if (nil? cs) (assoc ev :changes nil :changes-unknown? true) (assoc ev :changes cs)))))]
        (recur more e (conj out ev))))))

(def ^:private pr-suffix #"\(#(\d+)\)\s*$")

(defn- pr-of [subject] (some-> (re-find pr-suffix (or subject "")) second parse-long))

(defn- targets
  "仕様 3.2 の 2・3: commit から revert / hotfix の対象（{:sha s} か {:pr n}）を拾う。"
  [{:keys [subject body]}]
  (let [subject (or subject "") body (or body "")
        reverts (concat
                 (when-let [[_ inner] (re-find #"^Revert \"(.*)\"" subject)]
                   (when-let [n (pr-of inner)] [{:pr n}]))
                 (for [[_ s] (re-seq #"This reverts commit ([0-9a-f]{7,40})" body)] {:sha s})
                 (for [[_ n] (re-seq #"Reverts [\w.-]+/[\w.-]+#(\d+)" body)] {:pr (parse-long n)}))
        hotfixes (concat
                  (for [[_ n] (re-seq #"(?m)^Hotfix-For:\s*#(\d+)\s*$" body)] {:pr (parse-long n)})
                  (for [[_ s] (re-seq #"(?m)^Hotfix-For:\s*([0-9a-f]{7,40})\s*$" body)] {:sha s}))]
    {:revert (distinct reverts) :hotfix (distinct hotfixes)}))

(defn- contains-target? [d {:keys [sha pr]}]
  (some (fn [c] (if sha (str/starts-with? (or (:sha c) "") sha) (= pr (pr-of (:subject c)))))
        (:changes d)))

(def remediations-path "docs/dora/remediations.edn")

(defn parse-remediations
  "手当ての宣言（仕様 3.2 の 3b）。形が違えば投げる（宣言なしとして数えない）。"
  [text]
  (let [ds (edn/read-string text)
        sha? #(and (string? %) (re-matches #"[0-9a-f]{7,40}" %))
        text? #(and (string? %) (not (str/blank? %)))]
    (when-not (and (vector? ds)
                   (every? #(and (map? %) (= #{:app :failed :fixed :incident :reason} (set (keys %)))
                                 (text? (:app %)) (sha? (:failed %)) (sha? (:fixed %)) (text? (:reason %))
                                 (string? (:incident %)) (re-matches #"INC-\d+" (:incident %)))
                           ds))
      (throw (ex-info "invalid remediations" {})))
    ds))

(defn read-remediations
  "lolice の main にある宣言を読む。git-out は git の引数 → 出力、失敗なら nil。ファイルがなければ []、読めなければ投げる。"
  [git-out]
  (let [ls (git-out "ls-tree" "refs/heads/main" "--" remediations-path)]
    (cond (nil? ls) (throw (ex-info "remediations unreadable" {}))
          (str/blank? ls) []
          :else (parse-remediations (or (git-out "cat-file" "blob" (second (re-find #"blob ([0-9a-f]+)" ls)))
                                        (throw (ex-info "remediations unreadable" {})))))))

(defn- link
  "deployment ごとに手当て（rework）を判定し、手当てされた配備に :failed? と :recovery-s を付ける。"
  [git events]
  (let [v (vec events)
        idx-of-deps (filterv #(= :deployment (:class (v %))) (range (count v)))]
    (reduce
     (fn [v i]
       (let [e (v i)
             ;; 仕様 2: 直前の baseline（観測起点）より前の配備は相手にしない。
             ;; baseline は履歴の欠落・Application 再作成の境目で、その前後は続いていると言えない。
             since (or (last (filter #(= :baseline (:class (v %))) (range i))) -1)
             earlier (filter #(and (< since % i)
                                   (= :deployment (:class (v %)))
                                   (>= (:t (v %)) (- (:t e) rework-window)))
                             idx-of-deps)
             {:keys [revert hotfix]} (->> (:changes e) (map targets)
                                          (apply merge-with concat {:revert [] :hotfix []}))
             declared (for [d (:remediations git)
                            :when (and (= (:app d) (:app e)) (contains-target? e {:sha (:fixed d)}))]
                        {:sha (:failed d)})
             hotfix (concat hotfix declared)
             find-f (fn [ts] (filter (fn [j] (some #(contains-target? (v j) %) ts)) earlier))
             erev (lolice-rev e) prev-rev (some-> (:prev e) lolice-rev)
             ;; 祖先関係を git が答えられない（nil）ときは「rollback でない」とせず不明にする（仕様 3.1 の 5）
             rb (when (and erev prev-rev (not= erev prev-rev)) ((:ancestor? git) erev prev-rev))
             rollback? (true? rb)
             newer (when rollback?
                     (for [j earlier :let [r (lolice-rev (v j))]
                           :when (and r (not= r erev))]
                       [j ((:ancestor? git) r erev)]))
             unknown? (or (and erev prev-rev (not= erev prev-rev) (nil? rb)) (some (comp nil? second) newer))
             fs (distinct (concat (find-f revert) (find-f hotfix)
                                  (for [[j a] newer :when (false? a)] j)))
             kind (cond (seq revert) :revert (seq hotfix) :hotfix rollback? :rollback)
             v (cond-> v unknown? (assoc-in [i :changes-unknown?] true))]
         (if-not kind
           v
           (reduce (fn [v j]
                     (update v j (fn [f] (cond-> (assoc f :failed? true)
                                           (nil? (:recovery-s f)) (assoc :recovery-s (- (:t e) (:t f)))))))
                   (assoc-in v [i :rework] kind)
                   fs))))
     v idx-of-deps)))

(defn analyze
  "1 app の台帳記録（uid ごとに id が続く）を分類し、手当てを関連づけた event 列を返す。
  others は今のほかの app の lolice の path（other-paths）。path がこれを含む app は、読むファイルで比べる（仕様 1 の 3b）。"
  [records git & [others]]
  (->> (group-by :uid records)
       vals
       (sort-by #(apply min (map :t %)))
       (mapcat #(classify-segment {:git git :app (:app (first %)) :others others} %))
       (link git)
       (mapv #(dissoc % :prev))))

(defn origin
  "観測起点 = 最後の baseline の deployedAt（仕様 2）。"
  [events]
  (:t (last (filter #(= :baseline (:class %)) events))))

(defn nearest-rank [q xs]
  (let [s (vec (sort xs)) n (count s)]
    (when (pos? n) (s (dec (max 1 (long (Math/ceil (* q n)))))))))

(defn change-time
  "仕様 3.1: `(#N)` の commit は PR の最初の author 時刻、ほかは commit の author 時刻。"
  [{:keys [subject author-time]} pr-earliest]
  (or (some->> (pr-of subject) (get pr-earliest)) author-time))

(def metric-keys [:deployment-frequency :lead-time :change-fail-rate :recovery-time :rework-rate])

(defn window-metrics [events {:keys [now window-s lead-measurable?]}]
  (let [o (origin events)]
    (if (nil? o)
      {:coverage :unobserved :status (zipmap metric-keys (repeat :unobserved))}
      (let [ws (- now window-s)
            start (max o ws)
            coverage (if (<= o ws) :full :partial)
            base (if (= coverage :full) :measured :partial)
            observed-days (/ (double (- now start)) day)
            in-window (filter #(and (> (:t %) start) (<= (:t %) now)) events)
            deps (filter #(= :deployment (:class %)) in-window)
            n (count deps)
            ;; 仕様 3.1 の 5: 変更一覧が不明の配備があると、変更・手当て由来の 4 指標は出さない
            unknown-n (count (filter :changes-unknown? deps))
            inc? (pos? unknown-n)
            lts (when (and lead-measurable? (not inc?))
                  (for [d deps c (:changes d) :when (:time c)] (max 0 (- (:t d) (:time c)))))
            lead (when (seq lts) {:n (count lts) :p50 (nearest-rank 0.5 lts) :p90 (nearest-rank 0.9 lts)})
            failed (count (filter :failed? deps))
            rework (merge {:revert 0 :hotfix 0 :rollback 0} (frequencies (keep :rework deps)))
            recs (keep :recovery-s (filter :failed? deps))
            recovery (if (seq recs) {:n (count recs) :p50 (nearest-rank 0.5 recs)} {:n 0})
            ratio (fn [x] (when (and (pos? n) (not inc?)) (/ (double x) n)))]
        {:coverage coverage
         :observed-days observed-days
         :deployments n
         :changes-unknown unknown-n
         :per-day (when (pos? observed-days) (/ (double n) observed-days))
         :excluded (merge {:resync 0 :no-change 0 :unknown 0}
                          (frequencies (keep #(#{:resync :no-change :unknown} (:class %)) in-window)))
         :lead lead
         :failed (when-not inc? failed)
         :change-fail-ratio (ratio failed)
         :rework (when-not inc? rework)
         :rework-ratio (ratio (reduce + (vals rework)))
         :recovery (when-not inc? recovery)
         :status {:deployment-frequency base
                  :lead-time (cond (not lead-measurable?) :unmeasured
                                   (zero? n) :no-target
                                   inc? :incomplete
                                   (nil? lead) :unmeasured
                                   :else base)
                  :change-fail-rate (cond (zero? n) :no-target inc? :incomplete :else base)
                  :recovery-time (cond inc? :incomplete (zero? (:n recovery)) :no-target :else base)
                  :rework-rate (cond (zero? n) :no-target inc? :incomplete :else base)}}))))

;; ---- Prometheus exposition ----

(defn- snake [k] (str/replace (name k) "-" "_"))

(defn- esc [v] (-> (str v) (str/replace "\\" "\\\\") (str/replace "\n" "\\n") (str/replace "\"" "\\\"")))

(def ^:private help
  {"collector_last_success_timestamp_seconds" "Unix time of the last collector cycle that finished without error."
   "collector_last_run_ok" "1 when the last collector cycle finished without error."
   "ledger_records" "Argo CD sync records kept in the collector ledger."
   "hotfix_record_since_timestamp_seconds" "Hotfix-For trailers are only recorded from this time on."
   "app_info" "Argo CD Application tracked as a service (source_kind: lolice_git, external, mixed)."
   "observation_start_timestamp_seconds" "Observation origin of the service (latest baseline sync record)."
   "observed_days" "Days of the window that were actually observed."
   "deployments" "Production deployments (changed successful syncs) in the window."
   "deployments_per_day" "Production deployments per observed day."
   "changes_unknown_deployments" "Deployments in the window whose change list or rollback ancestry could not be read from git (makes change-based metrics incomplete)."
   "syncs_excluded" "Sync records not counted as deployments, by reason."
   "lead_time_seconds" "Change lead time (commit to production deployment), nearest-rank quantile."
   "lead_time_changes" "Changes behind the lead time quantiles."
   "failed_deployments" "Deployments that needed a rollback, revert or hotfix within 7 days."
   "change_fail_ratio" "Failed deployments / deployments (absent when there is no deployment)."
   "rework_deployments" "Unplanned remediation deployments (rollback, revert, hotfix)."
   "rework_ratio" "Rework deployments / deployments (absent when there is no deployment)."
   "recovery_time_seconds" "Failed deployment recovery time, nearest-rank median."
   "recoveries" "Failed deployments with a linked remediation deployment."
   "metric_status" "Status of each DORA metric (measured, partial, no_target, incomplete, unmeasured, unobserved)."})

(defn render
  ":prefix と app ごとの :labels を渡すと、Argo CD 以外の配信の系列も同じ形で出す（BOXP-924）。既定は lolice_dora_ と app。"
  [{:keys [now last-success ok records hotfix-since apps prefix] :or {prefix "lolice_dora_"}}]
  (let [rows (transient [])
        add! (fn [n labels v] (when (and (number? v) (not (Double/isNaN (double v))))
                                (conj! rows [n labels v])))]
    (add! "collector_last_success_timestamp_seconds" nil last-success)
    (add! "collector_last_run_ok" nil (if ok 1 0))
    (add! "ledger_records" nil records)
    (add! "hotfix_record_since_timestamp_seconds" nil hotfix-since)
    (doseq [{:keys [app source-kind origin windows labels]} apps
            :let [base (or labels [["app" app]])]]
      (add! "app_info" (conj base ["source_kind" source-kind]) 1)
      (add! "observation_start_timestamp_seconds" base origin)
      (doseq [[w m] (sort-by key windows)
              :let [l (conj base ["window" w])]]
        (doseq [k metric-keys]
          (add! "metric_status" (conj l ["metric" (snake k)] ["status" (snake (get-in m [:status k]))]) 1))
        (add! "observed_days" l (:observed-days m))
        (add! "deployments" l (:deployments m))
        (add! "deployments_per_day" l (:per-day m))
        (add! "changes_unknown_deployments" l (:changes-unknown m))
        (doseq [[r c] (sort-by key (:excluded m))] (add! "syncs_excluded" (conj l ["reason" (snake r)]) c))
        (when-let [{:keys [n p50 p90]} (:lead m)]
          (add! "lead_time_seconds" (conj l ["quantile" "0.5"]) p50)
          (add! "lead_time_seconds" (conj l ["quantile" "0.9"]) p90)
          (add! "lead_time_changes" l n))
        (add! "failed_deployments" l (:failed m))
        (add! "change_fail_ratio" l (:change-fail-ratio m))
        (doseq [[r c] (sort-by key (:rework m))] (add! "rework_deployments" (conj l ["kind" (snake r)]) c))
        (add! "rework_ratio" l (:rework-ratio m))
        (when-let [{:keys [n p50]} (:recovery m)]
          (add! "recoveries" l n)
          (add! "recovery_time_seconds" (conj l ["quantile" "0.5"]) p50))))
    (let [rows (persistent! rows)
          order (distinct (map first rows))
          by (group-by first rows)]
      (str (str/join
            (for [n order :let [full (str prefix n)]]
              (str "# HELP " full " " (help n) "\n# TYPE " full " gauge\n"
                   (str/join (for [[_ labels v] (by n)]
                               (str full (when (seq labels)
                                           (str "{" (str/join "," (for [[k x] labels] (str k "=\"" (esc x) "\""))) "}"))
                                    " " (if (integer? v) v (double v)) "\n"))))))))))
