#!/usr/bin/env bb
;; BOXP-864: lolice の親 Application（argocd-apps）の削除チェック（prune guard）。
;; 現行仕様: Obsidian vault Projects/argocd-prune-guard/spec.md
;;
;; PR 前後の親のレンダリング（kustomize build argoproj）と、本番 Argo CD が追跡している実態
;; （argocd app list -o json の読み取り結果）を照らし、merge すると prune 待ちになるもの・既存の prune 待ち・
;; 照合できないものを報告する。本番には何も書き込まない。
;; 合格は「合格できる形」だけ（BOXP-867）: 形 1 prune 対象 0 件 / 形 2 許可された finalizer なしの Application だけ /
;; 形 3 許可された既存の prune 待ちで、本番で finalizer なし・管理資源 0・削除中でない Application（BOXP-890）。
;; 親が prune:true の時は、finalizer なしの Application 以外に Argo CD 側の保護 Prune=false が要る（規則 11, BOXP-890）。finalizer は定義と本番の両方で見る。
;; それ以外は全部止める。連鎖先・共有は止めた時の参考表示で、判定には使わない。
;;
;; 使い方:
;;   bb prune_guard.bb --parent argocd-apps --before before.yaml --after after.yaml \
;;      --live live.json [--live-error TEXT] [--allow-file commit-messages.txt] \
;;      --parent-before parent-before.yaml --parent-after parent-after.yaml \
;;      [--base-sha SHA] [--head-sha SHA]
;; 終了コード: 0 合格 / 1 予定外の削除・照合不能・親の設定変更 / 2 接続失敗・結果不明
(ns prune-guard
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]))

(def cluster-scoped-kinds
  #{"Namespace" "CustomResourceDefinition" "ClusterRole" "ClusterRoleBinding" "PersistentVolume"
    "StorageClass" "PriorityClass" "ValidatingWebhookConfiguration" "MutatingWebhookConfiguration"
    "APIService" "IngressClass" "RuntimeClass" "CSIDriver" "ClusterIssuer"})

(def important-kinds
  #{"Namespace" "CustomResourceDefinition" "PersistentVolumeClaim" "PersistentVolume" "AppProject" "Application"})

(defn rkey [kind ns name] (str kind "/" (or ns "") "/" name))

(defn status-key [r] (rkey (:kind r) (:namespace r) (:name r)))

(defn important? [kind ns]
  (boolean (or (important-kinds kind) (str/blank? ns) (cluster-scoped-kinds kind))))

;; ---- 読み込み ----
(defn parse-yaml-docs [s]
  (->> (yaml/parse-string s :load-all true :keywords true)
       (remove nil?)
       vec))

(defn parse-live [s]
  (let [v (json/parse-string s true)]
    (cond (sequential? v) (vec v)
          (sequential? (:items v)) (vec (:items v))
          :else nil)))

(defn parse-allow [text]
  (->> (re-seq #"(?m)^[\s>*-]*`?argocd-prune-allow:\s*([^\s`]+)`?\s*$" (or text ""))
       (map second)
       set))

(defn sha12 [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 12)))

;; ---- 判定 ----
(defn- doc-key
  "レンダリング結果の 1 文書の鍵。namespace を書いていない資源は cluster 単位の既知の kind なら空、
   そうでなければ親の destination namespace。本番がもう一方の鍵で追跡していればそちらに合わせる。"
  [doc dest-ns live-keys]
  (let [kind (:kind doc) name (get-in doc [:metadata :name]) ns (get-in doc [:metadata :namespace])]
    (cond
      (some? ns) (rkey kind ns name)
      (cluster-scoped-kinds kind) (rkey kind "" name)
      (contains? live-keys (rkey kind "" name)) (rkey kind "" name)
      :else (rkey kind dest-ns name))))

(defn- app-id [a] [(get-in a [:metadata :namespace]) (get-in a [:metadata :name])])

(defn- find-app [live-apps ns name]
  (first (filter #(= [ns name] (app-id %)) live-apps)))

(defn- resource-entry [r]
  {:key (status-key r) :kind (:kind r) :namespace (or (:namespace r) "")
   :important (important? (:kind r) (:namespace r))})

;; ---- 参考表示（判定には使わない。止めた時に影響を読むための情報） ----
(defn- tracked-keys [a] (set (keep #(when (map? %) (status-key %)) (get-in a [:status :resources]))))

(defn- namespaces-used-by [a]
  (into (set (keep #(when (map? %) (not-empty (:namespace %))) (get-in a [:status :resources])))
        (keep not-empty [(get-in a [:spec :destination :namespace])])))

(defn- describe-target
  "prune 対象 1 件の参考表示。連鎖先は 1 段だけ（その Application の status.resources）。
   共有: 消えない他の Application が同じ鍵の資源（cluster 単位も）か同じ namespace を使う。"
  [{:keys [kind ns name] :as t} live-apps pruned-app-ids]
  (let [survivors (remove #(pruned-app-ids (app-id %)) live-apps)
        survivor-keys (reduce into #{} (map tracked-keys survivors))
        survivor-ns (reduce into #{} (map namespaces-used-by survivors))]
    (case kind
      "Application"
      (if-let [a (find-app live-apps ns name)]
        (let [fins (vec (get-in a [:metadata :finalizers]))
              resources (mapv (fn [r] (let [e (resource-entry r)]
                                        (assoc e :shared (boolean (or (survivor-keys (:key e))
                                                                      (survivor-ns (not-empty (:namespace e))))))))
                              (filter map? (get-in a [:status :resources])))]
          (assoc t
                 :finalizers fins
                 :cascade {:mode (cond (some #(str/starts-with? % "resources-finalizer.argocd.argoproj.io") fins) :cascade
                                       (seq fins) :finalizer
                                       :else :orphan)
                           :resources resources}
                 :important true
                 :shared (boolean (some :shared resources))))
        (assoc t :missing-live true :important true))

      "Namespace"
      (let [resources (vec (for [a live-apps r (get-in a [:status :resources])
                                 :when (and (map? r) (= name (:namespace r)))]
                             (resource-entry r)))
            apps (sort (for [a live-apps :when (= name (get-in a [:spec :destination :namespace]))]
                         (get-in a [:metadata :name])))]
        (assoc t
               :cascade {:mode :namespace :resources resources :apps (vec apps)}
               :important true
               :shared (contains? survivor-ns name)))

      "AppProject"
      (let [users (sort (for [a live-apps :when (= name (get-in a [:spec :project]))]
                          (get-in a [:metadata :name])))]
        (assoc t
               :cascade {:mode :project :apps (vec users)}
               :important true
               :shared (boolean (some #(= name (get-in % [:spec :project])) survivors))))

      (assoc t :cascade {:mode :none} :important (important? kind ns)
             :shared (contains? survivor-keys (:key t))))))

;; ---- 判定 ----
(def known-sync-statuses #{"Synced" "OutOfSync"})

(defn- doc-group "描画した文書の API group（apiVersion の / の前。なければ core＝空）。" [doc]
  (let [v (str (:apiVersion doc))] (if (str/includes? v "/") (first (str/split v #"/")) "")))

(defn- group-conflicts
  "同一性: 同じ鍵に B・A・L のどこかで 2 つ以上の group が現れたもの。"
  [keyed-groups]
  (for [[k gs] (reduce (fn [m [k g]] (update m k (fnil conj #{}) g)) (sorted-map) keyed-groups)
        :when (< 1 (count gs))]
    {:key k :reason (str "同じ鍵に別の API group の資源がある " (pr-str (sort gs)) "（鍵だけでは削除を見分けられない）")}))

(defn- one-doc "1 文書（map）か文書の並びの先頭。" [x] (if (map? x) x (first x)))

(defn- premise-gaps
  "共通の前提（規則 4）。本番の親が PR 前の親の定義と完全一致し、同期の観測値が揃っていること。
   比べる項目を挙げるのではなく、spec 全体・finalizers・namespace をそのまま比べる（fail-closed）。"
  [parent-app pb parent-key base-sha]
  (let [sync (get-in parent-app [:status :sync])
        resources (get-in parent-app [:status :resources])]
    (concat
     (when (not= (:spec parent-app) (:spec pb))
       [{:key parent-key :reason "本番の親の spec が PR 前の親の定義と完全一致しない（同期対象・同期先・方針のどれかが違う）"}])
     (when (not= (seq (get-in parent-app [:metadata :finalizers])) (seq (get-in pb [:metadata :finalizers])))
       [{:key parent-key :reason "本番の親の metadata.finalizers が PR 前の親の定義と違う"}])
     (when (not= (get-in parent-app [:metadata :namespace]) (get-in pb [:metadata :namespace]))
       [{:key parent-key :reason "本番の親の metadata.namespace が PR 前の親の定義と違う"}])
     (when-not (known-sync-statuses (:status sync))
       [{:key parent-key :reason (str "親の同期状態が確認できない（status.sync.status=" (pr-str (:status sync)) "）")}])
     (when (or (str/blank? (:revision sync)) (not= base-sha (:revision sync)))
       [{:key parent-key :reason (str "本番の親の同期 revision " (pr-str (:revision sync)) " が base " (pr-str base-sha)
                                      " と違う（本番が base に同期していない。同期後に Re-run する）")}])
     (when-not (sequential? resources)
       [{:key parent-key :reason "親の status.resources がない"}])
     (for [r (when (sequential? resources) resources)
           :when (or (not (map? r)) (str/blank? (:kind r)) (str/blank? (:name r)))]
       {:key parent-key :reason (str "親の status.resources に kind か name のない要素がある: " (pr-str r))}))))

(defn- shape-2-gap
  "形 2（規則 3）: 許可された prune 対象は、本番と PR 前の定義の両方にあり、どちらにも finalizer が 1 つもない Application（group argoproj.io）だけ合格できる。
   それ以外は許可があっても照合不能（手動の段階撤去・個別削除の経路）。nil なら形 2 を満たす。"
  [t live-group before-def live-app]
  (cond
    (and (nil? before-def) (= :existing (:origin t)) (= "Application" (:kind t)) (= "argoproj.io" live-group) (some? live-app))
    ;; 形 3（BOXP-890, 規則 3 の追加）: PR 前の定義にない既存の prune 待ちは、本番で finalizer なし・削除中でない・管理資源 0 の時だけ。
    (cond
      (seq (get-in live-app [:metadata :finalizers]))
      (str "本番の Application に finalizer " (pr-str (get-in live-app [:metadata :finalizers])) " がある（形 3 でない）")
      (some? (get-in live-app [:metadata :deletionTimestamp]))
      "本番の Application が削除中（形 3 でない）"
      (seq (get-in live-app [:status :resources]))
      (str "PR 前の定義にない既存の prune 待ちで、本番の管理資源が " (count (get-in live-app [:status :resources])) " 件ある（形 3 は管理資源 0 件だけ）")
      :else nil)
    (not= "Application" (:kind t))
    (str (:kind t) " の削除はこのチェックで合格させない（合格できるのは finalizer のない Application だけ。段階撤去と個別削除で行う）")
    (not= "argoproj.io" live-group)
    (str "Application の API group が argoproj.io でない（" (pr-str live-group) "）")
    (nil? live-app)
    "prune 対象の Application が本番にない（消えた時に何が起きるか分からない）"
    (seq (get-in live-app [:metadata :finalizers]))
    (str "本番の Application に finalizer " (pr-str (get-in live-app [:metadata :finalizers]))
         " がある（削除で管理資源やフックが動くため、許可があっても合格させない）")
    (nil? before-def)
    "PR 前の定義にこの Application がない（既存の prune 待ちなど。finalizer なしを定義で確かめられない）"
    (seq (get-in before-def [:metadata :finalizers]))
    (str "PR 前の定義の Application に finalizer " (pr-str (get-in before-def [:metadata :finalizers])) " がある")))

(def sync-options-key :argocd.argoproj.io/sync-options)

(defn- prune-disabled? "本番で Argo CD が prune しない注釈（sync-options をカンマで分けた中に Prune=false）。" [doc]
  (let [v (get-in doc [:metadata :annotations sync-options-key])]
    (boolean (and (string? v) (some #(= "Prune=false" (str/trim %)) (str/split v #","))))))

(defn- orphan-app? "finalizer が 1 つもない Application（自動 prune で消えてよい形）。" [doc]
  (and (= "Application" (:kind doc)) (empty? (get-in doc [:metadata :finalizers]))))

(defn- protection-gaps
  "規則 11（BOXP-890）: 親の after が prune:true なら、finalizer なしの Application 以外は Prune=false が要る。
   finalizer は定義と本番の両方を見る（Argo CD は pre/post-delete フックのある Application に実行時に finalizer を付け、定義には出ない。段 1b）。"
  [after pa dest-ns L live-apps]
  (when (true? (get-in pa [:spec :syncPolicy :automated :prune]))
    (for [d after
          :let [live-doc (when (= "Application" (:kind d))
                           (find-app live-apps (or (get-in d [:metadata :namespace]) dest-ns) (get-in d [:metadata :name])))]
          :when (and (map? d)
                     (not (and (orphan-app? d) (empty? (get-in live-doc [:metadata :finalizers]))))
                     (not (prune-disabled? d)))]
      {:key (doc-key d dest-ns L)
       :reason "保護不足: 親が prune:true なのに argocd.argoproj.io/sync-options に Prune=false がない（finalizer なしの Application 以外は必須）"})))

(defn- without-prune-value "規則 6 の例外: automated.prune の値（true/false）だけの違いは見ない。" [spec]
  (if (boolean? (get-in spec [:syncPolicy :automated :prune]))
    (assoc-in spec [:syncPolicy :automated :prune] ::prune-value)
    spec))

(defn- unknown [reason] {:exit 2 :result :unknown :reason reason :targets [] :mismatch []})

(defn- split-key [k] (let [[kind ns & name] (str/split k #"/" -1)] [kind ns (str/join "/" name)]))

(defn judge
  [{:keys [parent before after live live-error allow-text parent-before parent-after base-sha head-sha]}]
  (let [parents (when (sequential? live) (filter #(= parent (get-in % [:metadata :name])) live))
        parent-app (first parents)]
    (cond
      (not (sequential? live)) (unknown (str "本番 Argo CD を読めない（接続失敗）: " (or live-error "live が無い・形式が違う")))
      (empty? live) (unknown "本番 Argo CD の Application が 0 件（結果不明）")
      (nil? parent-app) (unknown (str "本番に親 Application " parent " がない（結果不明）"))
      (< 1 (count parents)) (unknown (str "本番に親 Application " parent " が複数ある（結果不明）"))
      (or (nil? before) (nil? after)) (unknown "PR 前後のレンダリングが読めない（結果不明）")
      (or (nil? (one-doc parent-before)) (nil? (one-doc parent-after))) (unknown "親の定義が読めない（結果不明）")
      :else
      (let [pb (one-doc parent-before) pa (one-doc parent-after)
            dest-ns (or (get-in pb [:spec :destination :namespace]) "argocd")
            parent-key (rkey "Application" (or (get-in pb [:metadata :namespace]) dest-ns) parent)
            status-resources (filter map? (let [r (get-in parent-app [:status :resources])] (when (sequential? r) r)))
            L (set (map status-key status-resources))
            P (set (map status-key (filter :requiresPruning status-resources)))
            live-groups (reduce (fn [m r] (update m (status-key r) (fnil conj #{}) (or (:group r) ""))) {} status-resources)
            B (set (map #(doc-key % dest-ns L) before))
            A (set (map #(doc-key % dest-ns L) after))
            allow (parse-allow allow-text)
            live-revision (get-in parent-app [:status :sync :revision])
            prune-keys (sort (remove A L))
            pruned-app-ids (set (for [k prune-keys :let [[kind ns name] (split-key k)] :when (= "Application" kind)]
                                  [ns name]))
            live-apps (vec live)
            before-def (fn [ns name] (first (filter #(and (= "Application" (:kind %))
                                                          (= name (get-in % [:metadata :name]))
                                                          (= ns (or (get-in % [:metadata :namespace]) dest-ns)))
                                                    before)))
            targets (vec (for [k prune-keys
                               :let [[kind ns name] (split-key k)]]
                           (describe-target {:key k :kind kind :ns ns :name name
                                             :origin (cond (P k) :existing (B k) :this-pr :else :untracked-def)
                                             :allowed (contains? allow k)}
                                            live-apps pruned-app-ids)))
            ;; 規則 6: 親の spec 全体と finalizers が PR の前後で変わる。
            policy-changed (or (not= (without-prune-value (:spec pb)) (without-prune-value (:spec pa)))
                               (not= (get-in pb [:metadata :finalizers]) (get-in pa [:metadata :finalizers])))
            mismatch (vec (distinct
                           (concat
                            (premise-gaps parent-app pb parent-key base-sha)
                            (protection-gaps after pa dest-ns L live-apps)
                            (group-conflicts (concat (map (fn [d] [(doc-key d dest-ns L) (doc-group d)]) (concat before after))
                                                     (map (fn [r] [(status-key r) (or (:group r) "")]) status-resources)))
                            (for [k (sort (remove L B))]
                              {:key k :reason "PR 前の定義にあるが本番が追跡していない"})
                            (for [k (sort (remove B (remove P L)))]
                              {:key k :reason "本番が通常どおり追跡しているが PR 前の定義にない"})
                            (for [t targets
                                  :when (:allowed t)
                                  :let [gap (shape-2-gap t (first (get live-groups (:key t)))
                                                         (before-def (:ns t) (:name t))
                                                         (find-app live-apps (:ns t) (:name t)))]
                                  :when gap]
                              {:key (:key t) :reason (str "許可があっても照合不能: " gap)}))))
            blocked (or (some (complement :allowed) targets) (seq mismatch) policy-changed)]
        {:exit (if blocked 1 0)
         :result (if blocked :block :pass)
         :targets targets
         :mismatch mismatch
         :parent-policy-changed policy-changed
         :unused-allow (vec (sort (remove (set prune-keys) allow)))
         :recheck (and (some? base-sha) (not= base-sha live-revision))
         :stamp {:head-sha head-sha :base-sha base-sha :live-revision live-revision
                 :sync-status (get-in parent-app [:status :sync :status])
                 :live-prune (get-in parent-app [:spec :syncPolicy :automated :prune])
                 :tracked-count (count L) :pending-count (count P)
                 :tracked-hash (sha12 (str/join "\n" (sort L)))}}))))

;; ---- 報告 ----
(def origin-label {:this-pr "この PR で消す" :existing "既存の prune 待ち" :untracked-def "定義外の追跡"})
(def mode-label {:cascade "連鎖削除（resources-finalizer あり: 管理資源も消える。下の一覧は 1 段だけで、その先は含まない）"
                 :finalizer "finalizer あり（削除時に何が動くかこのチェックでは分からない）"
                 :orphan "非連鎖（Application だけ消え、管理資源は残って管理外になる）"
                 :namespace "Namespace ごと中身が消える"
                 :project "この AppProject を使う Application が壊れる"
                 :none "単体"})

(defn- marks [x] (str (when (:important x) " 【重要】") (when (:shared x) " 【共有】")))

(defn report [{:keys [result reason targets mismatch parent-policy-changed unused-allow recheck stamp]}]
  (let [out (StringBuilder.)
        ln (fn [& xs] (.append out (str (apply str xs) "\n")))]
    (ln "## ArgoCD 削除チェック（prune guard, BOXP-864）")
    (ln)
    (ln "**結果: " (case result :pass "✅ 合格" :block "❌ 失敗（マージしない）" :unknown "❌ 接続失敗・結果不明（マージしない）") "**")
    (when reason (ln) (ln "- 理由: " reason))
    (when stamp
      (ln)
      (ln "- 判定の前提: head `" (:head-sha stamp) "` / base `" (:base-sha stamp) "` / 本番の親の同期 revision `"
          (:live-revision stamp) "`（" (:sync-status stamp) "）/ 本番の親の追跡 " (:tracked-count stamp)
          " 件（うち prune 待ち " (:pending-count stamp) " 件, hash " (:tracked-hash stamp) "）")
      (ln "- 本番の親の automated.prune: `" (pr-str (:live-prune stamp)) "`"
          (if (true? (:live-prune stamp)) "（**merge 後の同期で実際に消える**）" "（merge しても消えず、prune 待ちとして残る）"))
      (when recheck
        (ln "- ⚠️ 要再確認: base と本番の同期 revision が違う（照合不能で失敗）。親の同期が終わってから再実行する。")))
    (when parent-policy-changed
      (ln) (ln "### ❌ 親の設定変更") (ln "`argoproj/argocd-apps/application.yaml` の spec（source・destination・syncPolicy など）か finalizers が変わる。同期対象が変わると描画した argoproj と実際の対象がずれるため。`syncPolicy.automated.prune` の値（true/false）だけの変更は例外（規則 6, BOXP-890）。"))
    (ln) (ln "### prune 対象（本番が追跡していて、merge 後の定義にないもの）: " (count targets) " 件")
    (doseq [t targets]
      (ln "- " (if (:allowed t) "✅ 許可" "❌ 予定外") " `" (:key t) "` — " (origin-label (:origin t)) (marks t))
      (when-let [c (:cascade t)]
        (ln "  - 影響: " (mode-label (:mode c)))
        (when (seq (:apps c)) (ln "  - Application: " (str/join ", " (:apps c))))
        (when (seq (:finalizers t)) (ln "  - 本番の finalizer: " (str/join ", " (:finalizers t))))
        (when (seq (:resources c))
          (ln "  - 追跡している資源（参考） " (count (:resources c)) " 件（うち重要 " (count (filter :important (:resources c))) " 件）:")
          (doseq [x (sort-by :key (:resources c))]
            (ln "    - `" (:key x) "`" (marks x)))))
      (when (:missing-live t) (ln "  - 本番に Application がない（照合不能）")))
    (when (seq mismatch)
      (ln) (ln "### ❌ 照合不能: " (count mismatch) " 件")
      (doseq [m mismatch] (ln "- `" (:key m) "` — " (:reason m))))
    (when (seq unused-allow)
      (ln) (ln "### ⚠️ 使われない許可")
      (doseq [k unused-allow] (ln "- `" k "`")))
    (ln)
    (ln "<details><summary>許可の書き方・再確認の条件</summary>")
    (ln)
    (ln "- 意図した削除は PR のコミットメッセージに 1 行ずつ `argocd-prune-allow: <Kind>/<namespace>/<name>` と書く（cluster 単位は `Namespace//name`。PR 本文は読まない）。許可を変える時は新しいコミット（`git commit --allow-empty` でよい）を積む。")
    (ln "- main が進んだ・親が別 revision に同期した・本番の追跡が変わった時は自動では再実行されない。merge 前に Re-run する。")
    (ln "- 合格できるのは、削除なし、または許可された削除が全部「本番で finalizer が 1 つもない Application」（PR 前の定義にあり定義でも finalizer なし＝形 2、または既存の prune 待ちで管理資源 0・削除中でない＝形 3）の時だけ。finalizer 付きの Application・Namespace・CRD・AppProject・その他の資源の削除は許可があっても照合不能で失敗する。中身を先に空にする段階撤去と管理者の個別削除で行う。")
    (ln "- 親が prune:true の時は、finalizer なしの Application 以外の全資源に `argocd.argoproj.io/sync-options: Prune=false` が要る（Argo CD 側の保護。規則 11。finalizer は定義と本番の両方で見る＝Argo CD が付けるフック finalizer も含む）。
- 連鎖先・共有の表示は止めた時の参考で、完全さは保証しない。")
    (ln "- このチェックは main の ruleset 509073 の必須チェック（BOXP-871）。失敗している間は merge できない。")
    (ln)
    (ln "</details>")
    (str out)))

;; ---- CLI ----
(defn- parse-args [args]
  (loop [m {} [a b & more :as xs] args]
    (if (empty? xs) m
        (recur (assoc m (keyword (str/replace a #"^--" "")) b) more))))

(defn- read-file [path parse]
  (when (and path (fs/exists? path))
    (try (parse (slurp path)) (catch Exception _ nil))))

(defn -main [& args]
  (let [o (parse-args args)
        live (read-file (:live o) parse-live)
        live-error (or (:live-error o) (when-not (and (:live o) (fs/exists? (:live o))) "live のファイルがない"))
        r (judge {:parent (or (:parent o) "argocd-apps")
                  :before (read-file (:before o) parse-yaml-docs)
                  :after (read-file (:after o) parse-yaml-docs)
                  :live live :live-error live-error
                  :allow-text (when-let [f (:allow-file o)] (when (fs/exists? f) (slurp f)))
                  :parent-before (read-file (:parent-before o) parse-yaml-docs)
                  :parent-after (read-file (:parent-after o) parse-yaml-docs)
                  :base-sha (:base-sha o) :head-sha (:head-sha o)})]
    (println (report r))
    (System/exit (:exit r))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
