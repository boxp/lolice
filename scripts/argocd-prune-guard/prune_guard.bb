#!/usr/bin/env bb
;; BOXP-864: lolice の親 Application（argocd-apps）の削除チェック（prune guard）。
;; 現行仕様: Obsidian vault Projects/argocd-prune-guard/spec.md
;;
;; PR 前後の親のレンダリング（kustomize build argoproj）と、本番 Argo CD が追跡している実態
;; （argocd app list -o json の読み取り結果）を照らし、merge すると prune 待ちになるもの・既存の prune 待ち・
;; 照合できないもの・連鎖して消えるものを報告する。本番には何も書き込まない。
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

;; 消すと Argo CD の追跡に関係なく中身が全部消える kind（Namespace は中の資源、CRD はその種類の CR）。
;; 本番の追跡からは消えるものを全部は列挙できないので、直接でも連鎖でも削除は照合不能（規則 4 列挙できない削除）。
(def unenumerable-kinds #{"Namespace" "CustomResourceDefinition"})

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

(defn- cascade-finalizer? [a]
  (boolean (some #(str/starts-with? % "resources-finalizer.argocd.argoproj.io")
                 (get-in a [:metadata :finalizers]))))

(defn- resource-entry [r]
  {:key (status-key r) :kind (:kind r) :namespace (or (:namespace r) "")
   :important (important? (:kind r) (:namespace r))})

(defn- resources-known?
  "status.resources の項目があるか（空配列 [] は「資源 0 件」と分かっている、項目なしは不明）。"
  [a] (sequential? (get-in a [:status :resources])))

(defn- namespaces-used-by [a]
  (into (set (keep #(not-empty (:namespace %)) (get-in a [:status :resources])))
        (keep not-empty [(get-in a [:spec :destination :namespace])])))

(defn- find-app [live-apps ns name]
  (first (filter #(= [ns name] (app-id %)) live-apps)))

(defn- cascade-closure
  "規則 7 の連鎖の閉包。連鎖削除で消える Application a の status.resources を消える資源にし、その中の Application が
   finalizer 付きならその先もたどる（何段でも、同じ Application は 1 度だけ）。連鎖で消える Application が本番にない・
   status.resources がない時は、その先が分からないので :unknown に入れる（規則 4 連鎖の閉包、fail-closed）。"
  [a live-apps]
  (loop [queue [a] seen #{(app-id a)} resources [] unknown [] apps #{}]
    (if-let [x (first queue)]
      (let [via (get-in x [:metadata :name])
            rs (get-in x [:status :resources])
            children (for [r rs :when (= "Application" (:kind r))]
                       [r (find-app live-apps (or (not-empty (:namespace r)) "argocd") (:name r))])
            unknown' (into unknown
                           (for [[r c] children
                                 :when (or (nil? c) (not (resources-known? c)))]
                             {:key (status-key r)
                              :reason (str "連鎖で消える Application（via " via "）が"
                                           (if (nil? c) "本番にない" "本番で status.resources を持たない")
                                           "（その先の連鎖が分からない）")}))
            next-apps (for [[_ c] children
                            :when (and c (resources-known? c) (cascade-finalizer? c) (not (seen (app-id c))))]
                        c)]
        (recur (into (vec (rest queue)) next-apps)
               (into seen (map app-id next-apps))
               (into resources (map #(assoc (resource-entry %) :via via) rs))
               unknown'
               (into apps (keep (fn [[_ c]] (when c (app-id c))) children))))
      {:resources (vec (distinct resources)) :unknown (vec (distinct unknown)) :apps apps})))

(defn- describe-target
  [{:keys [kind ns name] :as t} live-apps pruned-app-ids]
  (let [survivors (remove #(pruned-app-ids (app-id %)) live-apps)]
    (case kind
      "Application"
      (if-let [a (find-app live-apps ns name)]
        (let [closure (when (cascade-finalizer? a) (cascade-closure a live-apps))
              survivors (remove #(contains? (:apps closure #{}) (app-id %)) survivors)
              resources (if closure
                          (:resources closure)
                          (mapv #(assoc (resource-entry %) :via name) (get-in a [:status :resources])))
              res-ns (set (keep #(not-empty (:namespace %)) resources))
              shared-ns (set (filter (fn [n] (some #(contains? (namespaces-used-by %) n) survivors)) res-ns))]
          (assoc t
                 :cascade {:mode (if (cascade-finalizer? a) :cascade :orphan) :resources resources}
                 :important true
                 :shared (and (cascade-finalizer? a) (boolean (seq shared-ns)))
                 :shared-namespaces (sort shared-ns)
                 :resources-unknown (not (resources-known? a))
                 :cascade-unknown (:unknown closure [])))
        (assoc t :missing-live true :important true))

      "Namespace"
      (let [resources (vec (for [a live-apps r (get-in a [:status :resources])
                                 :when (= name (:namespace r))]
                             (resource-entry r)))
            dest-apps (filter #(= name (get-in % [:spec :destination :namespace])) live-apps)
            apps (sort (map #(get-in % [:metadata :name]) dest-apps))]
        ;; 欠測は規則 4 の observation-gaps が本番の全 Application について見る（destination に限らない）。
        (assoc t
               :cascade {:mode :namespace :resources resources :apps (vec apps)}
               :important true
               :shared (boolean (some #(contains? (namespaces-used-by %) name) survivors))))

      "AppProject"
      (let [users (sort (for [a live-apps :when (= name (get-in a [:spec :project]))]
                          (get-in a [:metadata :name])))]
        (assoc t
               :cascade {:mode :project :apps (vec users)}
               :important true
               :shared (boolean (some #(= name (get-in % [:spec :project])) survivors))))

      (assoc t :cascade {:mode :none} :important (important? kind ns) :shared false))))

(def known-sync-statuses #{"Synced" "OutOfSync"})

(defn- observation-gaps
  "規則 4 の観測値の欠け（fail-closed）。判定に必要な項目が揃っていると確かめられないものを全部返す。
   列挙した欠け方だけを拾うのではなく、必要項目ごとに「ある・想定内の値」を確かめる。"
  [parent-app parent-key live-apps targets]
  (let [sync (get-in parent-app [:status :sync])
        resources (get-in parent-app [:status :resources])
        needs-all-resources (some #(or (= :namespace (get-in % [:cascade :mode]))
                                       (= :cascade (get-in % [:cascade :mode])))
                                  targets)]
    (concat
     (when-not (known-sync-statuses (:status sync))
       [{:key parent-key :reason (str "親の同期状態が確認できない（status.sync.status=" (pr-str (:status sync)) "）")}])
     (when (str/blank? (:revision sync))
       [{:key parent-key :reason "親の同期 revision（status.sync.revision）がない"}])
     (when-not (sequential? resources)
       [{:key parent-key :reason "親の status.resources がない"}])
     ;; 親に限らず本番の全 Application の status.resources 要素を検証する（使う箇所ごとに拾わない）。
     (for [a live-apps
           :let [[ns name] (app-id a) rs (get-in a [:status :resources])]
           :when (sequential? rs)
           r rs :when (or (not (map? r)) (str/blank? (:kind r)) (str/blank? (:name r)))]
       {:key (if (= a parent-app) parent-key (rkey "Application" ns name))
        :reason (str "status.resources に kind か name のない要素がある: " (pr-str r))})
     (for [a live-apps :when (str/blank? (get-in a [:metadata :name]))]
       {:key "Application/?/?" :reason "本番に metadata.name のない Application がある"})
     (when needs-all-resources
       (for [a live-apps
             :let [[ns name] (app-id a)]
             :when (and (not (str/blank? name)) (not (resources-known? a)))]
         {:key (rkey "Application" ns name)
          :reason "Namespace・連鎖削除の影響判定に使う Application の status.resources がない（どの namespace の資源を持つか分からない）"})))))

(defn- unenumerable-deletions
  "規則 4 の列挙できない削除。prune 対象そのものか、連鎖削除で消える資源に Namespace・CRD があるもの。"
  [targets]
  (concat
   (for [t targets :when (unenumerable-kinds (:kind t))]
     {:key (:key t) :reason (str (:kind t) " を消すと追跡外の中身も消え、消えるものを列挙できない（許可があっても照合不能。段階撤去と個別削除で行う）")})
   (for [t targets
         :when (= :cascade (get-in t [:cascade :mode]))
         :let [ks (sort (keep #(when (unenumerable-kinds (:kind %)) (:key %)) (get-in t [:cascade :resources])))]
         :when (seq ks)]
     {:key (:key t) :reason (str "連鎖削除で " (str/join ", " ks) " が消え、追跡外の中身も消えるため列挙できない（許可があっても照合不能）")})))

(defn- doc-group "描画した文書の API group（apiVersion の / の前。なければ core＝空）。" [doc]
  (let [v (str (:apiVersion doc))] (if (str/includes? v "/") (first (str/split v #"/")) "")))

(defn- group-conflicts
  "規則 4 同一性: 同じ鍵に B・A・L のどこかで 2 つ以上の group が現れたもの。"
  [keyed-groups]
  (for [[k gs] (reduce (fn [m [k g]] (update m k (fnil conj #{}) g)) (sorted-map) keyed-groups)
        :when (< 1 (count gs))]
    {:key k :reason (str "同じ鍵に別の API group の資源がある " (pr-str (sort gs)) "（鍵だけでは削除を見分けられない）")}))

(defn- finalizer-mismatches
  "規則 4 本番の状態と base の対応: prune 対象の Application の連鎖 finalizer の有無が本番と before の定義で違うもの。"
  [targets live-apps before]
  (for [t targets
        :when (= "Application" (:kind t))
        :let [d (first (filter #(and (= "Application" (:kind %))
                                     (= (:name t) (get-in % [:metadata :name]))
                                     (= (:ns t) (or (get-in % [:metadata :namespace]) "argocd")))
                               before))
              a (find-app live-apps (:ns t) (:name t))]
        :when (and d a (not= (cascade-finalizer? d) (cascade-finalizer? a)))]
    {:key (:key t)
     :reason (str "本番の連鎖 finalizer（" (if (cascade-finalizer? a) "あり" "なし") "）が PR 前の定義（"
                  (if (cascade-finalizer? d) "あり" "なし") "）と違う（本番が base に同期していない）")}))

(defn- one-doc "1 文書（map）か文書の並びの先頭。" [x] (if (map? x) x (first x)))

(defn- unknown [reason] {:exit 2 :result :unknown :reason reason :targets [] :mismatch []})

(defn- split-key [k] (let [[kind ns & name] (str/split k #"/" -1)] [kind ns (str/join "/" name)]))

(defn judge
  [{:keys [parent before after live live-error allow-text parent-before parent-after base-sha head-sha]}]
  (let [parent-app (when (sequential? live)
                     (first (filter #(= parent (get-in % [:metadata :name])) live)))]
    (cond
      (not (sequential? live)) (unknown (str "本番 Argo CD を読めない（接続失敗）: " (or live-error "live が無い・形式が違う")))
      (empty? live) (unknown "本番 Argo CD の Application が 0 件（結果不明）")
      (nil? parent-app) (unknown (str "本番に親 Application " parent " がない（結果不明）"))
      (or (nil? before) (nil? after)) (unknown "PR 前後のレンダリングが読めない（結果不明）")
      (or (nil? parent-before) (nil? parent-after)) (unknown "親の定義が読めない（結果不明）")
      :else
      (let [dest-ns (or (get-in parent-app [:spec :destination :namespace]) "argocd")
            status-resources (get-in parent-app [:status :resources])
            L (set (map status-key status-resources))
            P (set (map status-key (filter :requiresPruning status-resources)))
            B (set (map #(doc-key % dest-ns L) before))
            A (set (map #(doc-key % dest-ns L) after))
            allow (parse-allow allow-text)
            sync-status (get-in parent-app [:status :sync :status])
            live-revision (get-in parent-app [:status :sync :revision])
            prune-keys (sort (remove A L))
            pruned-app-ids (set (for [k prune-keys :let [[kind ns name] (split-key k)] :when (= "Application" kind)]
                                  [ns name]))
            live-apps (vec live)
            targets (vec (for [k prune-keys
                               :let [[kind ns name] (split-key k)]]
                           (describe-target {:key k :kind kind :ns ns :name name
                                             :origin (cond (P k) :existing (B k) :this-pr :else :untracked-def)
                                             :allowed (contains? allow k)}
                                            live-apps pruned-app-ids)))
            pb (one-doc parent-before) pa (one-doc parent-after)
            ;; 規則 6: 親の spec 全体（source/sources・destination・project・syncPolicy など）と finalizers。
            policy-changed (or (not= (:spec pb) (:spec pa))
                               (not= (get-in pb [:metadata :finalizers]) (get-in pa [:metadata :finalizers])))
            source-keys [:repoURL :path :targetRevision]
            source-differs (or (some? (get-in parent-app [:spec :sources])) (some? (get-in pb [:spec :sources]))
                               (not= (select-keys (get-in parent-app [:spec :source]) source-keys)
                                     (select-keys (get-in pb [:spec :source]) source-keys)))
            mismatch (vec (concat
                           (when source-differs
                             [{:key (rkey "Application" dest-ns parent)
                               :reason "本番の親の同期対象（spec.source）が PR 前の親の定義と違う"}])
                           (when (not= base-sha live-revision)
                             [{:key (rkey "Application" dest-ns parent)
                               :reason (str "本番の親の同期 revision " (pr-str live-revision) " が base " (pr-str base-sha)
                                            " と違う（本番が base に同期していない。同期後に Re-run する）")}])
                           (observation-gaps parent-app (rkey "Application" dest-ns parent) live-apps targets)
                           (group-conflicts (concat (map (fn [d] [(doc-key d dest-ns L) (doc-group d)]) (concat before after))
                                                    (map (fn [r] [(status-key r) (or (:group r) "")]) status-resources)))
                           (finalizer-mismatches targets live-apps before)
                           (unenumerable-deletions targets)
                           (for [k (sort (remove L B))]
                             {:key k :reason "PR 前の定義にあるが本番が追跡していない"})
                           (for [k (sort (remove B (remove P L)))]
                             {:key k :reason "本番が通常どおり追跡しているが PR 前の定義にない"})
                           (for [t targets :when (:missing-live t)]
                             {:key (:key t) :reason "prune 対象の Application が本番にない（連鎖が分からない）"})
                           (for [t targets u (:cascade-unknown t)] u)
                           (for [t targets :when (:resources-unknown t)]
                             {:key (:key t) :reason "連鎖先の status.resources が本番にない（連鎖が分からない）"})))
            mismatch (vec (distinct mismatch))
            blocked (or (some (complement :allowed) targets) (seq mismatch) policy-changed)]
        {:exit (if blocked 1 0)
         :result (if blocked :block :pass)
         :targets targets
         :mismatch mismatch
         :parent-policy-changed policy-changed
         :unused-allow (vec (sort (remove (set prune-keys) allow)))
         :recheck (and (some? base-sha) (not= base-sha live-revision))
         :stamp {:head-sha head-sha :base-sha base-sha :live-revision live-revision :sync-status sync-status
                 :live-prune (get-in parent-app [:spec :syncPolicy :automated :prune])
                 :tracked-count (count L) :pending-count (count P)
                 :tracked-hash (sha12 (str/join "\n" (sort L)))}}))))

;; ---- 報告 ----
(def origin-label {:this-pr "この PR で消す" :existing "既存の prune 待ち" :untracked-def "定義外の追跡"})
(def mode-label {:cascade "連鎖削除（resources-finalizer あり: 管理資源も全部消える）"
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
      (ln) (ln "### ❌ 親の設定変更") (ln "`argoproj/argocd-apps/application.yaml` の spec（source・destination・syncPolicy など）か finalizers が変わる。同期対象が変わると描画した argoproj と実際の対象がずれ、本番 prune の有効化も別の Owner 判断のため。"))
    (ln) (ln "### prune 対象（本番が追跡していて、merge 後の定義にないもの）: " (count targets) " 件")
    (doseq [t targets]
      (ln "- " (if (:allowed t) "✅ 許可" "❌ 予定外") " `" (:key t) "` — " (origin-label (:origin t)) (marks t))
      (when-let [c (:cascade t)]
        (ln "  - 影響: " (mode-label (:mode c)))
        (when (seq (:apps c)) (ln "  - Application: " (str/join ", " (:apps c))))
        (when (seq (:shared-namespaces t)) (ln "  - 共有 namespace: " (str/join ", " (:shared-namespaces t))))
        (when (seq (:resources c))
          (ln "  - 連鎖先の資源 " (count (:resources c)) " 件（うち重要 " (count (filter :important (:resources c))) " 件）:")
          (doseq [x (sort-by :key (:resources c))]
            (ln "    - `" (:key x) "`" (marks x)
                (when (and (:via x) (not= (:via x) (:name t))) (str "（via " (:via x) "）"))))))
      (when (:resources-unknown t) (ln "  - 連鎖先の status.resources が本番にない（照合不能）"))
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
    (ln "- Namespace・CRD の削除（連鎖で消える場合も）は追跡外の中身も消えるので、許可があっても照合不能で失敗する。中身を先に空にする段階撤去と管理者の個別削除で行う。")
    (ln "- このチェックは必須チェックではない（ruleset 509073 の必須は gitleaks と status-check）。")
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
