(ns lolice.production
  "BOXP-1417: lolice 本番の週次レビューと照合（仕様: Obsidian Projects/lolice-dora-metrics/delivery-spec.md 8 章）。
  入出力を持たない純粋な判定だけを置く。配備の分類・関連づけは lolice.dora をそのまま使う。"
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [lolice.dora :as dora]))

(def edge-s 120)            ; 期間の境目・時刻の一致とみなす幅
(def week (* 7 dora/day))
(def stale-s 10800)
(def min-n 3)

(defn epoch [s] (when-not (str/blank? s) (try (.getEpochSecond (java.time.Instant/parse s)) (catch Exception _ nil))))

;; ---- 独立した原資料（仕様 8.2） ----

(defn parse-sync
  "Argo CD controller のログ 1 行 → 全体の同期の成功。Partial・失敗は nil（Argo CD の履歴に残らない）。"
  [{:keys [application time msg]}]
  (when-let [[_ revs] (re-find #"^Sync operation to (\S+) succeeded$" (or msg ""))]
    (when-let [t (epoch time)]
      {:app application :t t :revisions (str/split revs #",")})))

(defn- pair
  "同じ app・revision の履歴 hs をログ ls に組む。near 秒以内で最も近い未使用のものを使う。"
  [ls hs near]
  (reduce (fn [{:keys [free] :as acc} h]
            (let [best (first (sort-by #(abs (- (:t %) (:t h))) free))]
              (if (and best (<= (abs (- (:t best) (:t h))) near))
                (-> acc (update :pairs conj [best h]) (assoc :free (disj free best)))
                (update acc :rest conj h))))
          {:free (set ls) :pairs [] :rest []} hs))

(defn reference
  "ログと Argo CD の履歴（直近 10 件）を合わせた同期の一覧。履歴にだけあるものは足して :log-gaps に出し、
  同じ revision で 2 分より離れた組は、1 対 1 で、ログの時刻が履歴の範囲にあるときだけ :time-mismatch に出す（1 件のまま）。
  それ以外は別の再同期と区別できないので、履歴の記録を捨てずに足して :ambiguous にも出す。"
  [logs history]
  (let [k (juxt :app :revisions) hist (group-by k history) logs (distinct logs) by (group-by k logs)
        oldest (update-vals (group-by :app history) #(apply min (map :t %)))
        close? (fn [a b] (<= (abs (- (:t a) (:t b))) dora/day))]
    (reduce (fn [acc [key hs]]
              (let [{:keys [free] left :rest} (pair (by key) hs edge-s)
                    near (filter (fn [l] (some #(close? l %) left)) free)
                    l (first near) h (first left)]
                (if (and (= 1 (count near) (count left)) (>= (:t l) (- (oldest (:app l)) edge-s)))
                  (update acc :time-mismatch conj {:app (:app l) :t (:t l) :diff (- (:t l) (:t h))})
                  (-> acc
                      (update :syncs into left)
                      (update :log-gaps into left)
                      (update :ambiguous into (filter (fn [h] (some #(close? % h) near)) left))))))
            {:syncs (vec logs) :log-gaps [] :time-mismatch [] :ambiguous []} hist)))

(defn records
  "同期の一覧 → lolice.dora の台帳の形（app ごとに時刻順の連番）。sources は app ごとの今の source。"
  [syncs sources]
  (for [[app xs] (group-by :app syncs) [i x] (map-indexed vector (sort-by :t xs))]
    (assoc x :uid app :id (inc i) :sources (get sources app))))

;; ---- app ごとの照合（仕様 8.3） ----

(defn- p50 [xs] (dora/nearest-rank 0.5 xs))
(defn- change-leads [d] (for [c (:changes d) :when (:time c)] (max 0 (- (:t d) (:time c)))))

(defn compare-app
  "原資料の同期 events（分類済み）と収集器の値を 1 app 分比べる。食い違いがなければ :kind nil。
  境目の同期はどちらに入ってもよいので、収集器の値は「境目を除いた件数〜境目をすべて入れた件数」の範囲と比べる。
  範囲の中で件数が違えば :edge（一致とも漏れとも言い切れない）。件数が同じでも境目の配備・復旧は入れ替わり得るので、
  その時の中央値の違いも :edge。失敗か復旧の値がなければ :outcome-unknown（:outcome-missing? はほかの判定でも出す）。
  失敗は手当ての配備で初めて分かるので、手当てが to より後の失敗・復旧は数えない（to の間際の手当ては境目）。"
  [{:keys [app from to events collector ambiguous?]}]
  (let [{:keys [deployments excluded failed lead-p50 origin recoveries recovery-p50]} collector
        moved? (and origin (> origin from))
        start (if moved? origin from)
        near? (fn [e] (some #(<= (abs (- (:t e) %)) edge-s) [start to]))
        in (filter #(and (> (:t %) start) (<= (:t %) to)) events)
        value? (or deployments excluded)
        got (when value? (+ (or deployments 0) (or excluded 0)))
        n (count in)
        fixed-t #(some->> (:recovery-s %) (+ (:t %)))
        ;; 境目か、手当てが to の間際（失敗・復旧にだけ効く）
        loose? #(or (near? %) (some-> (fixed-t %) (- to) abs (<= edge-s)))
        ;; 収集器の値 x が範囲より少なければ -1、多ければ 1
        ;; 期間の内と外の境目にあり得る同期も含む
        around (concat in (remove (set in) (filter near? events)))
        side (fn [pred x & [loose]]
               (let [loose (or loose near?)
                     lo (count (filter pred (remove loose in)))
                     hi (+ lo (count (filter pred (filter loose around))))]
                 (cond (< x lo) -1 (> x hi) 1 :else 0)))
        deployment? #(= :deployment (:class %))
        ;; 時刻 at までに失敗と分かった配備・復旧した配備
        failed-by (fn [at] #(and (deployment? %) (:failed? %) (<= (or (fixed-t %) at) at)))
        recovered-by (fn [at] #(and ((failed-by at) %) (:recovery-s %)))
        failed-n (count (filter (failed-by to) in))
        recs (keep :recovery-s (filter (recovered-by to) in))
        deps (filter deployment? in)
        lead (p50 (mapcat change-leads deps))
        off? (fn [a b] (and a b (>= (abs (- a b)) 600)))
        same-recs? (and (seq recs) (= (count recs) recoveries))
        rec-off? (and same-recs? (off? (p50 recs) recovery-p50))
        rec-edge? (some #(and (loose? %) ((recovered-by (+ to edge-s)) %)) around)
        lead-off? (and (= (count deps) deployments) (off? lead lead-p50))
        lead-edge? (some #(and (near? %) (deployment? %)) around)
        r {:app app :outcome-missing? (boolean (and value? (or (nil? failed) (nil? recoveries)))) :reference n :collector got :deploys-reference (count deps) :deploys-collector deployments
           :recoveries-reference (count recs) :recovery-reference (p50 recs) :recoveries-collector recoveries :recovery-collector recovery-p50}
        ;; 直前の同期が原資料にない（:baseline）・git で読めない記録があると、配備の数は比べられない
        uncheckable? (or (some (comp #{:baseline :unknown} :class) in) (some :changes-unknown? deps))]
    (assoc r :kind
           (cond (and moved? (some #(< (:t %) (- start edge-s)) events)) :gap
                 ambiguous? :uncheckable
                 (not value?) (if (pos? n) :sync-missing :uncheckable)
                 (neg? (side any? got)) :sync-missing
                 (pos? (side any? got)) :sync-extra
                 uncheckable? :uncheckable
                 (or (not (zero? (side deployment? (or deployments 0))))
                     (and failed (not (zero? (side (failed-by (+ to edge-s)) failed loose?))))) :deploy-count
                 (or (not (zero? (side (recovered-by (+ to edge-s)) (or recoveries 0) loose?)))
                     (and same-recs? (nil? recovery-p50))
                     (and rec-off? (not rec-edge?))) :recovery
                 (and lead-off? (not lead-edge?)) :lead-time
                 ;; 値なしを 0 件と一致とみなさない
                 (or (nil? failed) (nil? recoveries)) :outcome-unknown
                 (or rec-off? lead-off? (not= n got) (not= (count deps) (or deployments 0))
                     (not= failed failed-n)
                     (not= (count recs) recoveries)) :edge))))

(defn app-diff [argo collector]
  (vec (sort (set/union (set/difference argo collector) (set/difference collector argo)))))

(defn overlaps
  "lolice の source の path が、ほかの app の path を含む app。"
  [sources]
  (vec (sort (for [[a ss] sources
                   :let [others (dora/other-paths sources a)]
                   :when (some (fn [s] (and (dora/lolice-source? s) (:path s) (some #(dora/contains-path? (:path s) %) others))) ss)]
               a))))

(defn unread
  "nested（overlaps の app）のうち、(from, to] に読むファイルを求められず分類できなかった同期がある app（spec.md 1.1 の 4）。"
  [nested by-app from to]
  (vec (filter (fn [a] (some #(and (= :unknown (:class %)) (> (:t %) from) (<= (:t %) to)) (get by-app a))) nested)))

;; ---- 失敗と復旧（仕様 8.4） ----

(defn link-incident [i deps-by-app]
  (let [rev (:cause_revision i) at (epoch (:cause_deployed_at i)) back (epoch (:recovery_at i))
        hit? #(or (some (fn [r] (str/starts-with? (str r) rev)) (:revisions %))
                  (some (fn [c] (str/starts-with? (str (:sha c)) rev)) (:changes %)))
        ds (filter hit? (get deps-by-app (:cause_app i)))
        d (when (seq ds) (apply min-key #(abs (- (:t %) at)) ds))
        fixed (when (:recovery-s d) (+ (:t d) (:recovery-s d)))] ; 手当ての配備の時刻
    {:id (:id i) :app (:cause_app i)
     :link (cond (and back (< back at)) :order-error
                 (nil? d) :not-found
                 (> (abs (- (:t d) at)) 3600) :time-mismatch
                 (and (:failed? d) (if (and back fixed) (> (abs (- back fixed)) 3600) (or back fixed))) :recovery-mismatch
                 (:failed? d) :linked
                 (and back (> (- back (:t d)) dora/rework-window)) :outside-window
                 :else :not-counted)}))

(defn unlinked
  "audit:failure-link の値に数える結び付き。outside-window は決まりどおり変更失敗に入らないので数えない（表には出す）。"
  [links]
  (remove (comp #{:linked :outside-window} :link) links))

(defn incidents
  "(to−28 日, to] の障害記録（合成・重複・旧形式を除く）を、配備起因（確認済み）・配備起因でない・原因未確認に分ける。
  now より未来の時刻がある記録と時刻の読めない記録は、どれにも入れず :bad-time に出す。"
  [recs {:keys [to now]}]
  (let [at #(or (epoch (:cause_deployed_at %)) (epoch (:detected %)))
        ;; 空は「まだない」。書いてあって読めない時刻は、ほかの時刻が読めても不正
        bad? (fn [r] (or (nil? (at r))
                         (some #(when-not (str/blank? (% r)) (let [t (epoch (% r))] (or (nil? t) (> t now))))
                               [:cause_deployed_at :detected :recovery_at])))
        real (filter #(and (= "incident/v1" (:schema %)) (not= "true" (:synthetic %)) (str/blank? (:duplicate_of %))) recs)
        in (filter #(and (not (bad? %)) (< (- to (* 28 dora/day)) (at %)) (<= (at %) to)) real)
        kind #(cond (= "non_deployment" (:cause %)) :non-deployment
                    (and (= "deployment" (:cause %)) (not (str/blank? (:cause_app %))) (not (str/blank? (:cause_revision %)))
                         (epoch (:cause_deployed_at %))) :deployment
                    :else :unconfirmed)
        g (group-by kind in)]
    {:total (count in) :bad-time (vec (filter bad? real)) :deployment (vec (:deployment g))
     :non-deployment (count (:non-deployment g)) :unconfirmed (count (:unconfirmed g))}))

;; ---- Kubernetes 外の経路（仕様 8.5） ----

(def routes
  "boxp/arch・boxp/lolice の配信らしい workflow の宣言。"
  (into {["boxp/lolice" "chainsaw-preflight.yaml"] {:status :excluded :label "Kubernetes の更新の事前検査" :reason "検査だけで、配信しない"}}
        (for [[f status label reason]
              [["deploy-hitohako-gbc-play.yml" :measured "hitohako-gbc 試遊"]
               ["deploy-hitohako.yml" :measured "hitohako サイト"]
               ["promote-hitohako-production.yml" :measured "hitohako の確認・差し戻し"]
               ["deploy-portfolio.yml" :measured "portfolio サイト"]
               ["promote-portfolio-production.yml" :measured "portfolio の確認・差し戻し"]
               ["deploy-video-rotator.yml" :measured "video-rotator"]
               ["promote-video-rotator-production.yml" :measured "video-rotator の確認・差し戻し"]
               ["deploy-moltworker.yml" :unmeasured "moltworker"]
               ["deploy-lolice-architecture.yml" :unmeasured "lolice-architecture"]
               ["deploy-lolice-lineage.yml" :unmeasured "lolice-lineage"]
               ["apply.yaml" :unmeasured "terraform apply"]
               ["apply-ansible.yml" :unmeasured "ansible apply"]
               ["upgrade-k8s.yml" :unmeasured "Kubernetes の更新"]
               ["deploy-blog-stage.yml" :excluded "blog stage" "本番ではない（stage）"]
               ["deploy-portfolio-stage.yml" :excluded "portfolio stage" "本番ではない（stage）"]
               ["deploy-video-rotator-dev.yml" :excluded "video-rotator dev" "本番ではない（dev）"]
               ["release-module.yaml" :excluded "terraform module" "部品の版の公開で、本番へ届くのは terraform apply"]]]
          [["boxp/arch" f] (cond-> {:status status :label label} reason (assoc :reason reason))])))

(defn undeclared
  "配信らしい名前なのに宣言のない workflow（呼び出される側の wc- と test は除く）。"
  [repo workflows]
  (vec (sort (for [{:keys [path name]} workflows
                   :let [f (last (str/split path #"/"))]
                   :when (and (not (re-find #"^(wc-|test)" f))
                              (re-find #"(?i)\b(deploy|apply|promote|release|rollback|upgrade)\b" (str name " " (str/replace f #"[-_.]" " ")))
                              (not (contains? routes [repo f])))]
               [repo f]))))

;; ---- リードタイム（仕様 8.6） ----

(defn totals
  "app ごとの値の合計。値のない app を 0 として足さず、指標ごとの数を :missing に出す。全部なければ nil。
  :failed-of は失敗の値がある app の配備の合計（変更失敗の分母）。そのどれかに配備の値がなければ nil。"
  [ms]
  (let [ks [:deployments :failed :rework :recoveries]
        sum (fn [k ms] (when-let [xs (seq (keep k ms))] (reduce + xs)))]
    (assoc (into {} (for [k ks] [k (sum k ms)]))
           :missing (into {} (for [k ks] [k (count (remove k ms))]))
           :failed-of (let [fs (filter :failed ms)] (when (every? :deployments fs) (sum :deployments fs))))))

(defn- quant [xs] (when (seq xs) {:n (count xs) :p50 (dora/nearest-rank 0.5 xs) :p90 (dora/nearest-rank 0.9 xs)}))

(defn lead-summary [events]
  (let [rows (for [e events :when (= :deployment (:class e)) c (:changes e) :when (:time c)
                   :let [m (:commit-time c)]]
               {:app (:app e) :lead (max 0 (- (:t e) (:time c)))
                :pr (some->> (re-find #"\(#(\d+)\)\s*$" (or (:subject c) "")) second parse-long)
                :auto? (str/starts-with? (or (:subject c) "") "build: automatic update of")
                :commit-to-merge (when m (max 0 (- m (:time c)))) :merge-to-deploy (when m (max 0 (- (:t e) m)))})
        prs (filter #(and (:pr %) (not (:auto? %))) rows)]
    {:other (count (remove #(or (:pr %) (:auto? %)) rows)) :pr (quant (map :lead prs)) :auto (quant (map :lead (filter :auto? rows)))
     :commit-to-merge (quant (keep :commit-to-merge prs)) :merge-to-deploy (quant (keep :merge-to-deploy prs))
     :slow (->> (group-by :pr prs) vals (map #(apply max-key :lead %)) (sort-by (juxt (comp - :lead) :pr)) (take 5) vec)}))

;; ---- 所見（仕様 8.3・8.6） ----

(defn- dur [s] (if (>= s 7200) (format "%.1f 時間" (/ (double s) 3600)) (format "%.1f 分" (/ (double s) 60))))

(defn measures
  "key ごとの今の値（しきい値を越えていなくても出す。効果の測り直しに使う）。"
  [{:keys [audit lead failed failed-missing outcome-missing]}]
  (let [m2d (:merge-to-deploy lead) c2m (:commit-to-merge lead)]
    (cond-> (update-vals audit #(select-keys % [:value]))
      ;; 値がなく照合できない app があれば、0 件でも食い違いなしとは言えない
      (seq outcome-missing) (dissoc "audit:recovery")
      m2d (assoc "prod-lead:merge-to-deploy" {:value (:p90 m2d) :n (:n m2d)})
      c2m (assoc "prod-lead:commit-to-merge" {:value (:p50 c2m) :n (:n c2m)})
      (and failed (zero? (or failed-missing 0))) (assoc "prod-failures" {:value failed}))))

(defn findings [{:keys [unreadable audit lead failed deployments]}]
  (if unreadable
    [{:key "prod-unreadable" :value 1 :text (str "本番の値と照合の原資料が読めず、判断できない（" unreadable "）")}]
    (let [m2d (:merge-to-deploy lead) c2m (:commit-to-merge lead)]
      (vec (concat
            (for [[k {:keys [value text]}] (sort-by key audit) :when (pos? value)] {:key k :value value :text text})
            (when (and m2d (>= (:n m2d) min-n) (>= (:p90 m2d) 1800))
              [{:key "prod-lead:merge-to-deploy" :value (:p90 m2d)
                :text (str "PR の変更の merge から本番配備までの p90 " (dur (:p90 m2d)) "（中央値 " (some-> (:p50 m2d) dur) "、n=" (:n m2d) "）")}])
            (when (and c2m (>= (:n c2m) min-n) (>= (:p50 c2m) 86400))
              [{:key "prod-lead:commit-to-merge" :value (:p50 c2m)
                :text (str "最初の commit から merge までの中央値 " (dur (:p50 c2m)) "（n=" (:n c2m) "）")}])
            (when (and failed deployments (>= failed 2) (>= failed (* 0.05 deployments)))
              [{:key "prod-failures" :value failed :text (str "変更失敗 " failed " 件 / 配備 " deployments " 件")}]))))))

(defn production-key? [k] (boolean (re-find #"^(prod-|audit:)" k)))

(defn unjudged?
  "読めない回、リードタイムの観測が 3 件未満の回、失敗・復旧の値か分母が欠けた回は、その key を「消えた」と扱わない。"
  [{:keys [unreadable lead failed failed-missing outcome-missing] :as prod} k]
  (boolean (or unreadable
               (case k
                 "prod-lead:merge-to-deploy" (< (get-in lead [:merge-to-deploy :n] 0) min-n)
                 ;; 分母がないと 5% を判定できない（2 件未満なら分母によらず所見にならない）
                 "prod-failures" (or (nil? failed) (pos? (or failed-missing 0)) (and (>= failed 2) (nil? (:deployments prod))))
                 "prod-lead:commit-to-merge" (< (get-in lead [:commit-to-merge :n] 0) min-n)
                 "audit:recovery" (boolean (seq outcome-missing))
                 false))))

;; ---- 改善と翌週以降の効果（仕様 8.7） ----

(defn tracking-rows [text]
  (vec (for [[_ k id since v] (re-seq #"(?m)^- (\S+) → (?:\[\[Tickets/)?(BOXP-\d+)[^（\n]*(?:（起点 (\d{4}-\d{2}-\d{2}) 値 ([\d.]+)）)?" text)]
         {:key k :ticket id :since since :baseline (some-> v parse-double)})))

(defn effect
  "完了した票の key を測り直す。measure は {:value :n}（:n がないものは件数そのもの）か、読めない回は nil。"
  [{:keys [baseline closed] :as row} day measure]
  (let [d #(java.time.LocalDate/parse %)
        days (when-not (str/blank? closed) (.between java.time.temporal.ChronoUnit/DAYS (d closed) (d day)))
        {:keys [value n]} measure]
    (assoc row :value value :n n
           :verdict (cond (nil? days) :undecided
                          (< days 7) :waiting
                          (> days 28) :expired
                          (or (nil? value) (nil? baseline) (and n (< n min-n))) :undecided
                          (== value baseline) :unchanged
                          (<= value (* 0.8 baseline)) :improved
                          (>= value (* 1.2 baseline)) :worse
                          :else :unchanged))))
