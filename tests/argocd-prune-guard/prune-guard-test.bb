#!/usr/bin/env bb
;; BOXP-864: 削除チェック（prune guard）の判定テスト。
;; 期待値は vault の現行仕様 Projects/argocd-prune-guard/spec.md 4 章の例 E1〜E36 から取る（実装から写さない）。
;; 合格は形 1（prune 対象 0 件）と形 2（許可された finalizer なしの Application だけ）に限る（BOXP-867）。
;; 実行: bb tests/argocd-prune-guard/prune-guard-test.bb
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json])
(load-file (str (fs/normalize (fs/path *file* "../../lib/temp.bb"))))

(def root (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(load-file (str root "/scripts/argocd-prune-guard/prune_guard.bb"))
(alias 'pg 'prune-guard)

;; ---- 前提の世界（4 章の前提） ----
(defn app [name & {:keys [ns finalizer project] :or {project "default"}}]
  (cond-> {:apiVersion "argoproj.io/v1alpha1" :kind "Application"
           :metadata {:name name :namespace "argocd"}
           :spec {:project project :destination {:namespace ns}}}
    finalizer (assoc-in [:metadata :finalizers] ["resources-finalizer.argocd.argoproj.io"])))

(defn nsdoc [name] {:apiVersion "v1" :kind "Namespace" :metadata {:name name}})

(defn res [kind ns name & {:keys [prune group]}]
  (cond-> {:group (or group "") :version "v1" :kind kind :namespace ns :name name :status "Synced"}
    prune (assoc :requiresPruning true :status "OutOfSync")))

(def base-defs [(app "app-a" :ns "team-a" :finalizer true)
                (app "app-b" :ns "shared")
                (app "app-c" :ns "shared")
                (nsdoc "shared")])

(def parent-tracked [(res "Application" "argocd" "app-a" :group "argoproj.io")
                     (res "Application" "argocd" "app-b" :group "argoproj.io")
                     (res "Application" "argocd" "app-c" :group "argoproj.io")
                     (res "Namespace" "" "shared")])

(def parent-def {:apiVersion "argoproj.io/v1alpha1" :kind "Application"
                 :metadata {:name "argocd-apps" :namespace "argocd"}
                 :spec {:source {:repoURL "https://github.com/boxp/lolice.git" :path "argoproj" :targetRevision "main"}
                        :destination {:namespace "argocd"}
                        :syncPolicy {:automated {:prune false :selfHeal true}
                                     :syncOptions ["CreateNamespace=false"]}}})

(defn live-app [doc resources & {:keys [revision sync] :or {revision "base111" sync "Synced"}}]
  (assoc doc :status {:sync {:status sync :revision revision} :resources resources}))

(defn live-world [& {:keys [parent-resources drop-apps revision sync]
                     :or {parent-resources parent-tracked revision "base111" sync "Synced"}}]
  (let [children {"app-a" (live-app (app "app-a" :ns "team-a" :finalizer true)
                                    [(res "Deployment" "team-a" "web" :group "apps")
                                     (res "PersistentVolumeClaim" "team-a" "data")])
                  "app-b" (live-app (app "app-b" :ns "shared") [(res "ConfigMap" "shared" "b-conf")])
                  "app-c" (live-app (app "app-c" :ns "shared") [(res "Service" "shared" "c-svc")])
                  "old-x" (live-app (app "old-x" :ns "old-x")
                                    [(res "ConfigMap" "old-x" "x-conf")])}]
    (into [(live-app parent-def parent-resources :revision revision :sync sync)]
          (vals (apply dissoc children drop-apps)))))

(defn run [& {:keys [before after live live-error allow parent-before parent-after base-sha]
              :or {before base-defs after base-defs live (live-world)
                   parent-before parent-def parent-after parent-def base-sha "base111"}}]
  (pg/judge {:parent "argocd-apps" :before before :after after :live live :live-error live-error
             :allow-text (or allow "") :parent-before parent-before :parent-after parent-after
             :base-sha base-sha :head-sha "head222"}))

(defn target [r k] (first (filter #(= k (:key %)) (:targets r))))
(defn target-keys [r] (set (map :key (:targets r))))

(def without-a (remove #(= "app-a" (get-in % [:metadata :name])) base-defs))

(deftest e1-no-deletion
  (let [r (run)]
    (is (= 0 (:exit r)))
    (is (empty? (:targets r)))
    (is (empty? (:mismatch r)))))

(deftest e2-allowed-deletion-with-cascade
  (let [r (run :after without-a :allow "説明\nargocd-prune-allow: Application/argocd/app-a\n")
        t (target r "Application/argocd/app-a")]
    (testing "finalizer 付き（連鎖削除）は許可があっても照合不能で失敗（形 2 でない）"
      (is (= 1 (:exit r)))
      (is (:allowed t))
      (is (some #(= "Application/argocd/app-a" (:key %)) (:mismatch r))))
    (testing "止めた時の参考表示に連鎖先を出す"
      (is (= #{"Application/argocd/app-a"} (target-keys r)))
      (is (= :this-pr (:origin t)))
      (is (= :cascade (get-in t [:cascade :mode])))
      (is (= #{"Deployment/team-a/web" "PersistentVolumeClaim/team-a/data"}
             (set (map :key (get-in t [:cascade :resources])))))
      (is (:important (first (filter #(= "PersistentVolumeClaim/team-a/data" (:key %))
                                     (get-in t [:cascade :resources]))))))))

(deftest e3-existing-pending
  (let [live (live-world :parent-resources (conj parent-tracked
                                                 (res "Application" "argocd" "old-x" :group "argoproj.io" :prune true)))
        r (run :live live)
        t (target r "Application/argocd/old-x")]
    (is (= 1 (:exit r)))
    (is (= :existing (:origin t)))
    (is (not (:allowed t)))
    (testing "E3' 許可しても PR 前の定義にないので失敗（E36）"
      (let [r2 (run :live live :allow "argocd-prune-allow: Application/argocd/old-x")]
        (is (= 1 (:exit r2)))
        (is (:allowed (target r2 "Application/argocd/old-x")))))))

(deftest e4-unallowed-mixed-in
  (let [after (remove #(#{"app-a" "app-b"} (get-in % [:metadata :name])) base-defs)
        r (run :after after :allow "argocd-prune-allow: Application/argocd/app-a")]
    (is (= 1 (:exit r)))
    (is (= #{"Application/argocd/app-a" "Application/argocd/app-b"} (target-keys r)))
    (is (:allowed (target r "Application/argocd/app-a")))
    (is (not (:allowed (target r "Application/argocd/app-b"))))
    (is (= ["Application/argocd/app-b"] (mapv :key (remove :allowed (:targets r)))))))

(deftest e5-namespace-cascade-shared
  (let [after (remove #(= "Namespace" (:kind %)) base-defs)
        r (run :after after :allow "argocd-prune-allow: Namespace//shared")
        t (target r "Namespace//shared")]
    (is (= 1 (:exit r)))
    (is (:allowed t))
    (is (some #(= "Namespace//shared" (:key %)) (:mismatch r)))
    (is (= :namespace (get-in t [:cascade :mode])))
    (is (= #{"ConfigMap/shared/b-conf" "Service/shared/c-svc"}
           (set (map :key (get-in t [:cascade :resources])))))
    (is (= #{"app-b" "app-c"} (set (get-in t [:cascade :apps]))))
    (is (:important t))
    (is (:shared t))))

(deftest e6-non-cascade
  (let [after (remove #(= "app-b" (get-in % [:metadata :name])) base-defs)
        r (run :after after :allow "argocd-prune-allow: Application/argocd/app-b")
        t (target r "Application/argocd/app-b")]
    (is (= 0 (:exit r)))
    (is (= :orphan (get-in t [:cascade :mode])))
    (is (= #{"ConfigMap/shared/b-conf"} (set (map :key (get-in t [:cascade :resources])))))))

(deftest e7-connection-failure-or-unknown
  (doseq [[label opts] [["live なし（接続失敗）" {:live nil :live-error "dial tcp: timeout"}]
                        ["live が空" {:live []}]
                        ["親がない" {:live (rest (live-world))}]
                        ["before が読めない" {:before nil}]]]
    (testing label
      (let [r (apply run (mapcat identity opts))]
        (is (= 2 (:exit r)))
        (is (= :unknown (:result r)))))))

(deftest e8-not-tracked-by-live
  (let [before (conj (vec base-defs) (app "app-d" :ns "team-d"))
        r (run :before before :after before)]
    (is (= 1 (:exit r)))
    (is (some #(= "Application/argocd/app-d" (:key %)) (:mismatch r)))))

(deftest e8b-tracked-but-not-defined
  (let [live (live-world :parent-resources (conj parent-tracked (res "Application" "argocd" "old-x" :group "argoproj.io")))
        r (run :live live)]
    (is (= 1 (:exit r)))
    (is (some #(= "Application/argocd/old-x" (:key %)) (:mismatch r)))))

(deftest e8c-parent-unknown-sync
  (is (= 1 (:exit (run :live (live-world :sync "Unknown"))))))

;; E9（BOXP-890 で改定）: prune の値だけの変更は親の設定変更ではない（E40）が、after に保護がなければ保護不足で失敗（規則 11）。
(deftest e9-parent-policy-change
  (let [r (run :parent-after (assoc-in parent-def [:spec :syncPolicy :automated :prune] true))]
    (is (= 1 (:exit r)))
    (is (not (:parent-policy-changed r)))
    (is (some #(re-find #"保護不足" (:reason %)) (:mismatch r)))))

(deftest e17-parent-source-change
  (testing "path を変える"
    (let [r (run :parent-after (assoc-in parent-def [:spec :source :path] "argoproj-other"))]
      (is (= 1 (:exit r)))
      (is (:parent-policy-changed r))))
  (testing "repoURL を変える"
    (let [r (run :parent-after (assoc-in parent-def [:spec :source :repoURL] "https://github.com/boxp/other.git"))]
      (is (= 1 (:exit r)))
      (is (:parent-policy-changed r)))))

(deftest e18-live-parent-source-differs
  (let [live (mapv #(if (= "argocd-apps" (get-in % [:metadata :name])) (assoc-in % [:spec :source :path] "other") %)
                   (live-world))
        r (run :live live)]
    (is (= 1 (:exit r)))
    (is (some #(= "Application/argocd/argocd-apps" (:key %)) (:mismatch r)))))

(deftest e10-unused-allow
  (let [r (run :allow "argocd-prune-allow: Application/argocd/app-c")]
    (is (= 0 (:exit r)))
    (is (= ["Application/argocd/app-c"] (:unused-allow r)))))

(deftest e11-allowed-but-app-missing-live
  (let [r (run :after without-a :allow "argocd-prune-allow: Application/argocd/app-a"
               :live (live-world :drop-apps ["app-a"]))]
    (is (= 1 (:exit r)))
    (is (some #(= "Application/argocd/app-a" (:key %)) (:mismatch r)))))

(deftest e12-revision-differs
  (let [r (run :base-sha "newer999")]
    (is (= 1 (:exit r)))
    (is (seq (:mismatch r)))
    (is (:recheck r))))

(defn without-status-resources [live app-name]
  (mapv #(if (= app-name (get-in % [:metadata :name])) (update % :status dissoc :resources) %) live))

(deftest e13-cascade-resources-missing
  (testing "finalizer 付きは status.resources が [] でも失敗"
    (let [live (mapv #(if (= "app-a" (get-in % [:metadata :name])) (assoc-in % [:status :resources] []) %) (live-world))
          r (run :after without-a :allow "argocd-prune-allow: Application/argocd/app-a" :live live)]
      (is (= 1 (:exit r)))))
  (testing "finalizer なしの app-b は status.resources の項目がなくても合格（消えるのは Application だけ）"
    (let [r (run :after (remove #(= "app-b" (get-in % [:metadata :name])) base-defs)
                 :allow "argocd-prune-allow: Application/argocd/app-b"
                 :live (without-status-resources (live-world) "app-b"))]
      (is (= 0 (:exit r))))))

(deftest e14-namespace-app-resources-missing
  (let [after (remove #(= "Namespace" (:kind %)) base-defs)
        r (run :after after :allow "argocd-prune-allow: Namespace//shared"
               :live (without-status-resources (live-world) "app-b"))]
    (is (= 1 (:exit r)))
    (is (seq (:mismatch r)))))

(deftest e15-report-lists-every-cascade-resource
  (let [out (pg/report (run :after without-a :allow "argocd-prune-allow: Application/argocd/app-a"))]
    (is (re-find #"`Deployment/team-a/web`" out))
    (is (re-find #"`PersistentVolumeClaim/team-a/data`[^\n]*【重要】" out))))

(defn with-parent [live f]
  (mapv #(if (= "argocd-apps" (get-in % [:metadata :name])) (f %) %) live))

(deftest e20-parent-sync-observation-missing
  (doseq [[label f] [["sync.status がない" #(update-in % [:status :sync] dissoc :status)]
                     ["sync.status が想定外" #(assoc-in % [:status :sync :status] "Progressing")]
                     ["sync.revision がない" #(update-in % [:status :sync] dissoc :revision)]]]
    (testing label
      (let [r (run :live (with-parent (live-world) f))]
        (is (= 1 (:exit r)))
        (is (some #(= "Application/argocd/argocd-apps" (:key %)) (:mismatch r)))))))

(deftest e22-survivor-resources-irrelevant
  (testing "非連鎖の削除なら、消えない app-c の status.resources の欠けに関係なく合格"
    (let [r (run :after (remove #(= "app-b" (get-in % [:metadata :name])) base-defs)
                 :allow "argocd-prune-allow: Application/argocd/app-b"
                 :live (without-status-resources (live-world) "app-c"))]
      (is (= 0 (:exit r))))))

(deftest e23-parent-resource-entry-missing-name
  (let [r (run :live (with-parent (live-world) #(update-in % [:status :resources] conj {:kind "ConfigMap" :namespace "argocd"})))]
    (is (= 1 (:exit r)))
    (is (seq (:mismatch r)))))

(defn with-app [live app-name f]
  (mapv #(if (= app-name (get-in % [:metadata :name])) (f %) %) live))

(deftest e24-cascade-deletes-namespace
  (let [live (with-app (live-world) "app-a" #(update-in % [:status :resources] conj (res "Namespace" "" "team-a")))
        r (run :after without-a :allow "argocd-prune-allow: Application/argocd/app-a" :live live)
        t (target r "Application/argocd/app-a")]
    (is (= 1 (:exit r)))
    (is (some #(= "Namespace//team-a" (:key %)) (get-in t [:cascade :resources])))
    (is (re-find #"`Namespace//team-a`" (pg/report r))))
  (testing "非連鎖の Application が Namespace を追跡していても合格"
    (let [live (with-app (live-world) "app-b" #(update-in % [:status :resources] conj (res "Namespace" "" "shared-b")))
          r (run :after (remove #(= "app-b" (get-in % [:metadata :name])) base-defs)
                 :allow "argocd-prune-allow: Application/argocd/app-b" :live live)]
      (is (= 0 (:exit r))))))

(deftest e25-crd-deletion
  (let [crd {:apiVersion "apiextensions.k8s.io/v1" :kind "CustomResourceDefinition" :metadata {:name "widgets.example.com"}}
        live (live-world :parent-resources (conj parent-tracked (res "CustomResourceDefinition" "" "widgets.example.com" :group "apiextensions.k8s.io")))
        r (run :before (conj (vec base-defs) crd) :live live
               :allow "argocd-prune-allow: CustomResourceDefinition//widgets.example.com")]
    (is (= 1 (:exit r)))
    (is (:allowed (target r "CustomResourceDefinition//widgets.example.com")))
    (is (some #(= "CustomResourceDefinition//widgets.example.com" (:key %)) (:mismatch r)))))

;; E26: 許可は PR 本文ではなく main..head のコミットメッセージから読む（合成 git で確かめる）。
(defn git! [dir & args]
  (let [r (apply p/shell {:dir dir :out :string :err :string :continue true
                          :extra-env {"GIT_AUTHOR_NAME" "t" "GIT_AUTHOR_EMAIL" "t@invalid"
                                      "GIT_COMMITTER_NAME" "t" "GIT_COMMITTER_EMAIL" "t@invalid"}}
                 "git" args)]
    (when-not (zero? (:exit r)) (throw (ex-info "git failed" r)))
    (str/trim (:out r))))

(defn commit-allow [dir base head]
  (let [r (p/shell {:dir dir :out :string :err :string :continue true}
                   "bash" (str root "/scripts/argocd-prune-guard/commit-allow.sh") base head)]
    (when-not (zero? (:exit r)) (throw (ex-info "commit-allow failed" r)))
    (:out r)))

(deftest e26-allow-from-pr-commits
  (let [dir (str (test-temp/dir))
        _ (git! dir "init" "-q" "-b" "main")
        _ (git! dir "commit" "-q" "--allow-empty" "-m" "init")
        _ (git! dir "checkout" "-q" "-b" "pr")
        c1 (do (git! dir "commit" "-q" "--allow-empty" "-m" "feat: app-a を消す") (git! dir "rev-parse" "HEAD"))
        c2 (do (git! dir "commit" "-q" "--allow-empty" "-m" "allow\n\nargocd-prune-allow: Application/argocd/app-a")
               (git! dir "rev-parse" "HEAD"))
        _ (git! dir "checkout" "-q" "main")
        m (do (git! dir "commit" "-q" "--allow-empty" "-m" "other\n\nargocd-prune-allow: Application/argocd/app-b")
              (git! dir "rev-parse" "HEAD"))
        allow-c2 (commit-allow dir m c2)
        allow-c1 (commit-allow dir m c1)
        b-defs (remove #(#{"app-a" "app-b"} (get-in % [:metadata :name])) base-defs)]
    (testing "M..c2 の許可だけを使い、main 側の許可は使わない"
      (is (= #{"Application/argocd/app-a"} (pg/parse-allow allow-c2)))
      (let [r (run :after b-defs :allow allow-c2)]
        (is (= 1 (:exit r)))
        (is (:allowed (target r "Application/argocd/app-a")))
        (is (not (:allowed (target r "Application/argocd/app-b"))))))
    (testing "許可行のない c1 だけの head では app-a も許可されない"
      (is (empty? (pg/parse-allow allow-c1)))
      (is (= 1 (:exit (run :after without-a :allow allow-c1)))))
    (testing "PR の枝に main を merge しても main の許可は入らない"
      (git! dir "checkout" "-q" "pr")
      (git! dir "merge" "-q" "--no-edit" m)
      (is (= #{"Application/argocd/app-a"} (pg/parse-allow (commit-allow dir m (git! dir "rev-parse" "HEAD"))))))))

;; E27: 連鎖削除の合格経路はない（何段先でも）。
(def app-g-live (live-app (app "app-g" :ns "team-g" :finalizer true) [(res "ConfigMap" "team-g" "g-conf")]))

(def allow-a "argocd-prune-allow: Application/argocd/app-a")

(deftest e27-nested-cascade-blocked
  (let [live (conj (with-app (live-world) "app-a"
                     #(update-in % [:status :resources] conj (res "Application" "argocd" "app-g" :group "argoproj.io")))
                   app-g-live)
        r (run :after without-a :allow allow-a :live live)]
    (is (= 1 (:exit r)))
    (is (some #(= "Application/argocd/app-g" (:key %)) (get-in (target r "Application/argocd/app-a") [:cascade :resources])))))

;; E30: 資源の同一性に API group を含める。
(defn deploy-doc [api] {:apiVersion api :kind "Deployment" :metadata {:name "web" :namespace "team-a"}})

(deftest e30-api-group-identity
  (testing "同じ鍵の apps と extensions の 2 つがあり、apps の方だけ消す"
    (let [before (conj base-defs (deploy-doc "apps/v1") (deploy-doc "extensions/v1beta1"))
          after (conj base-defs (deploy-doc "extensions/v1beta1"))
          live (with-app (live-world) "argocd-apps"
                 #(update-in % [:status :resources] conj
                             (res "Deployment" "team-a" "web" :group "apps")
                             (res "Deployment" "team-a" "web" :group "extensions")))
          r (run :before before :after after :live live)]
      (is (= 1 (:exit r)))
      (is (some #(= "Deployment/team-a/web" (:key %)) (:mismatch r)))))
  (testing "本番は apps、定義は extensions"
    (let [defs (conj base-defs (deploy-doc "extensions/v1beta1"))
          live (with-app (live-world) "argocd-apps"
                 #(update-in % [:status :resources] conj (res "Deployment" "team-a" "web" :group "apps")))
          r (run :before defs :after defs :live live)]
      (is (= 1 (:exit r)))
      (is (some #(= "Deployment/team-a/web" (:key %)) (:mismatch r)))))
  (testing "group が一致すれば合格"
    (let [defs (conj base-defs (deploy-doc "apps/v1"))
          live (with-app (live-world) "argocd-apps"
                 #(update-in % [:status :resources] conj (res "Deployment" "team-a" "web" :group "apps")))]
      (is (= 0 (:exit (run :before defs :after defs :live live)))))))

;; E31: 本番の finalizer が before の定義と違う（本番が base に未同期）。
(deftest e31-live-finalizer-differs-from-base
  (let [live (with-app (live-world) "app-a" #(update % :metadata dissoc :finalizers))
        r (run :after without-a :allow allow-a :live live)]
    (is (= 1 (:exit r)))
    (is (some #(= "Application/argocd/app-a" (:key %)) (:mismatch r)))))

;; E32: 本番の親の spec・finalizers・namespace は PR 前の定義と完全一致が前提。全部の末端の項目を機械的に変える。
(defn leaf-paths [m prefix]
  (mapcat (fn [[k v]] (if (and (map? v) (seq v)) (leaf-paths v (conj prefix k)) [(conj prefix k)])) m))

(defn map-paths [m prefix]
  (cons prefix (mapcat (fn [[k v]] (when (map? v) (map-paths v (conj prefix k)))) m)))

(defn dissoc-in* [m path]
  (if (= 1 (count path)) (dissoc m (first path)) (update-in m (butlast path) dissoc (last path))))

(deftest e32-live-parent-must-equal-definition
  (let [mutations (concat
                   (for [p (leaf-paths (:spec parent-def) [:spec])]
                     [(str "変える " p) #(assoc-in % p "mutated")])
                   (for [p (leaf-paths (:spec parent-def) [:spec])]
                     [(str "消す " p) #(dissoc-in* % p)])
                   (for [p (map-paths (:spec parent-def) [:spec])]
                     [(str "足す " p) #(assoc-in % (conj p :extraField) "x")])
                   [["finalizers を足す" #(assoc-in % [:metadata :finalizers] ["resources-finalizer.argocd.argoproj.io"])]
                    ["namespace を変える" #(assoc-in % [:metadata :namespace] "other")]
                    ["sources を足す" #(assoc-in % [:spec :sources] [{:repoURL "x" :path "y"}])]])]
    (is (< 15 (count mutations)))
    (doseq [[label f] mutations]
      (testing label
        (let [r (run :live (with-parent (live-world) f))]
          (is (= 1 (:exit r)))
          (is (some #(= "Application/argocd/argocd-apps" (:key %)) (:mismatch r)))))))
  (testing "一致していれば合格（E1）"
    (is (= 0 (:exit (run))))))

;; E33: 形 2 は本番の finalizer が 1 つもない時だけ（名前を問わない）。
(deftest e33-finalizer-kinds
  (let [after (remove #(= "app-b" (get-in % [:metadata :name])) base-defs)
        allow "argocd-prune-allow: Application/argocd/app-b"]
    (doseq [[label fs expected] [["なし" nil 0]
                                 ["空配列" [] 0]
                                 ["resources-finalizer" ["resources-finalizer.argocd.argoproj.io"] 1]
                                 ["resources-finalizer/background" ["resources-finalizer.argocd.argoproj.io/background"] 1]
                                 ["pre-delete-finalizer" ["pre-delete-finalizer.argocd.argoproj.io"] 1]
                                 ["post-delete-finalizer" ["post-delete-finalizer.argocd.argoproj.io"] 1]
                                 ["知らない文字列" ["example.com/whatever"] 1]]]
      (testing label
        (let [live (with-app (live-world) "app-b" #(if (nil? fs) (update % :metadata dissoc :finalizers)
                                                      (assoc-in % [:metadata :finalizers] fs)))
              r (run :after after :allow allow :live live)]
          (is (= expected (:exit r))))))))

;; E34: 許可があっても Application 以外（AppProject・ConfigMap など）は形 2 でないので失敗。
(deftest e34-non-application-allowed-blocked
  (let [proj {:apiVersion "argoproj.io/v1alpha1" :kind "AppProject" :metadata {:name "proj-z" :namespace "argocd"}}
        cm {:apiVersion "v1" :kind "ConfigMap" :metadata {:name "cm-z" :namespace "argocd"}}]
    (doseq [[label doc k grp] [["AppProject" proj "AppProject/argocd/proj-z" "argoproj.io"]
                               ["ConfigMap" cm "ConfigMap/argocd/cm-z" ""]]]
      (testing label
        (let [live (live-world :parent-resources (conj parent-tracked (res (:kind doc) "argocd" (get-in doc [:metadata :name]) :group grp)))
              r (run :before (conj (vec base-defs) doc) :live live :allow (str "argocd-prune-allow: " k))]
          (is (= 1 (:exit r)))
          (is (:allowed (target r k)))
          (is (some #(= k (:key %)) (:mismatch r))))))))

;; E35: 止めた時の参考表示で、消える Application の資源を別の Application も追跡していれば（cluster 単位も）共有印を付ける。
(deftest e35-shared-cluster-scoped-display
  (let [cr (res "ClusterRole" "" "shared-role" :group "rbac.authorization.k8s.io")
        live (-> (live-world)
                 (with-app "app-a" #(update-in % [:status :resources] conj cr))
                 (with-app "app-c" #(update-in % [:status :resources] conj cr)))
        r (run :after without-a :allow allow-a :live live)
        x (first (filter #(= "ClusterRole//shared-role" (:key %)) (get-in (target r "Application/argocd/app-a") [:cascade :resources])))]
    (is (= 1 (:exit r)))
    (is (:shared x))
    (is (re-find #"`ClusterRole//shared-role`[^\n]*【共有】" (pg/report r)))))


;; E36: 既存の prune 待ちで PR 前の定義にない Application は、finalizer なし・許可ありでも形 2 でないので失敗。
(deftest e36-existing-pending-not-in-definition
  (let [k "Application/argocd/old-x"
        live (live-world :parent-resources (conj parent-tracked (res "Application" "argocd" "old-x" :group "argoproj.io" :prune true)))
        r (run :live live :allow (str "argocd-prune-allow: " k))]
    (is (= :existing (:origin (target r k))))
    (is (:allowed (target r k)))
    (is (= 1 (:exit r)))
    (is (some #(= k (:key %)) (:mismatch r)))))

(deftest cli-end-to-end
  (testing "CLI はファイルを読み、報告を書き、exit code を返す"
    (let [dir (str (test-temp/dir))
          yaml (fn [docs] (apply str (map #(str "---\n" (json/generate-string %) "\n") docs)))
          w (fn [n s] (spit (str dir "/" n) s) (str dir "/" n))
          args ["--parent" "argocd-apps"
                "--before" (w "before.yaml" (yaml base-defs))
                "--after" (w "after.yaml" (yaml (remove #(= "app-b" (get-in % [:metadata :name])) base-defs)))
                "--live" (w "live.json" (json/generate-string (live-world)))
                "--parent-before" (w "pb.yaml" (yaml [parent-def]))
                "--parent-after" (w "pa.yaml" (yaml [parent-def]))
                "--base-sha" "base111" "--head-sha" "head222"]
          script (str root "/scripts/argocd-prune-guard/prune_guard.bb")
          r1 (apply p/shell {:out :string :continue true} "bb" script args)
          r2 (apply p/shell {:out :string :continue true} "bb" script
                    (concat args ["--allow-file" (w "body.txt" "argocd-prune-allow: Application/argocd/app-b\n")]))
          r3 (apply p/shell {:out :string :continue true} "bb" script
                    (assoc (vec args) 5 (str dir "/missing.json")))]
      (is (= 1 (:exit r1)))
      (is (re-find #"Application/argocd/app-b" (:out r1)))
      (is (= 0 (:exit r2)))
      (is (= 2 (:exit r3))))))


;; ---- BOXP-890: 9 章（形 3・親の prune の値だけの変更・規則 11 保護）。期待値は spec 9.5 E37〜E45 から取る ----
(def ann-key :argocd.argoproj.io/sync-options)
(defn protect [doc v] (assoc-in doc [:metadata :annotations ann-key] v))
(def parent-def-on (assoc-in parent-def [:spec :syncPolicy :automated :prune] true))
(defn protected-defs
  "規則 11 を満たす after: finalizer なしの Application 以外に Prune=false。"
  [defs]
  (mapv #(if (and (= "Application" (:kind %)) (empty? (get-in % [:metadata :finalizers]))) % (protect % "Prune=false")) defs))
(defn old-y [& {:keys [finalizer deleting resources]}]
  (cond-> (live-app (app "old-y" :ns "old-y" :finalizer finalizer) resources)
    (nil? resources) (update :status dissoc :resources)
    deleting (assoc-in [:metadata :deletionTimestamp] "2026-12-01T00:00:00Z")))
(defn live-with-old-y [y & opts]
  (conj (apply live-world :parent-resources (conj parent-tracked (res "Application" "argocd" "old-y" :group "argoproj.io" :prune true)) opts) y))
(def allow-y "argocd-prune-allow: Application/argocd/old-y\n")

(deftest e37-shape-3-existing-pending-empty-app
  (testing "status.resources なし"
    (let [r (run :live (live-with-old-y (old-y)) :allow allow-y)]
      (is (= 0 (:exit r)))
      (is (= :existing (:origin (target r "Application/argocd/old-y"))))))
  (testing "status.resources が []"
    (is (= 0 (:exit (run :live (live-with-old-y (old-y :resources [])) :allow allow-y))))))

(deftest e38-shape-3-gaps
  (doseq [[label live allow] [["finalizer あり" (live-with-old-y (old-y :finalizer true)) allow-y]
                              ["削除中" (live-with-old-y (old-y :deleting true)) allow-y]
                              ["管理資源 1 件" (live-with-old-y (old-y :resources [(res "ConfigMap" "old-y" "y")])) allow-y]
                              ["許可なし" (live-with-old-y (old-y)) ""]]]
    (testing label (is (= 1 (:exit (run :live live :allow allow)))))))

(deftest e39-shape-3-and-shape-2-mixed
  (let [after (remove #(= "app-b" (get-in % [:metadata :name])) base-defs)
        r (run :after after :live (live-with-old-y (old-y))
               :allow (str allow-y "argocd-prune-allow: Application/argocd/app-b\n"))]
    (is (= 0 (:exit r)))
    (is (= #{"Application/argocd/old-y" "Application/argocd/app-b"} (target-keys r)))))

(deftest e40-parent-prune-value-only
  (testing "false→true"
    (let [r (run :after (protected-defs base-defs) :parent-after parent-def-on)]
      (is (= 0 (:exit r)))
      (is (not (:parent-policy-changed r)))))
  (testing "true→false"
    (let [live (assoc-in (vec (live-world)) [0 :spec] (:spec parent-def-on))
          r (run :live live :parent-before parent-def-on :parent-after parent-def
                 :before (protected-defs base-defs) :after (protected-defs base-defs))]
      (is (= 0 (:exit r)))
      (is (not (:parent-policy-changed r))))))

(deftest e41-parent-prune-and-other-change
  (doseq [pa [(assoc-in parent-def-on [:spec :syncPolicy :automated :selfHeal] false)
              (assoc-in parent-def-on [:spec :syncPolicy :syncOptions] ["CreateNamespace=false" "PruneLast=true"])
              (assoc-in parent-def-on [:spec :syncPolicy :automated :prune] "true")]]
    (let [r (run :after (protected-defs base-defs) :parent-after pa)]
      (is (= 1 (:exit r)))
      (is (:parent-policy-changed r)))))

(deftest e42-protection-missing
  (let [ok (protected-defs base-defs)
        idx {"app-a" 0 "shared" 3}]
    (doseq [[nm i] idx
            [label f] [["注釈なし" #(update % :metadata dissoc :annotations)]
                       ["Prune=confirm だけ" #(protect % "Prune=confirm")]
                       ["別の値" #(protect % "ServerSideApply=true")]]]
      (testing (str nm " " label)
        (is (= 1 (:exit (run :after (update ok i f) :parent-after parent-def-on))))))
    (testing "カンマで並べた中にあれば満たす"
      (is (= 0 (:exit (run :after (assoc-in ok [0 :metadata :annotations ann-key] "ServerSideApply=true,Prune=false")
                           :parent-after parent-def-on)))))
    (testing "AppProject と親自身（本番の親は resources-finalizer 付き）"
      ;; 描画された親の文書だけ finalizer 付きにする（parent-before/after のファイルと本番の親は従来の前提のまま）。
      (let [rendered-on (assoc-in parent-def-on [:metadata :finalizers] ["resources-finalizer.argocd.argoproj.io"])
            rendered-off (assoc-in parent-def [:metadata :finalizers] ["resources-finalizer.argocd.argoproj.io"])
            proj {:apiVersion "argoproj.io/v1alpha1" :kind "AppProject" :metadata {:name "proj-z" :namespace "argocd"}}
            live (live-world :parent-resources (conj parent-tracked (res "AppProject" "argocd" "proj-z" :group "argoproj.io")
                                                     (res "Application" "argocd" "argocd-apps" :group "argoproj.io")))
            before (conj base-defs proj rendered-off)]
        (is (= 1 (:exit (run :live live :before before :after (conj ok proj (protect rendered-on "Prune=false"))
                             :parent-after parent-def-on))))
        (is (= 1 (:exit (run :live live :before before :after (conj ok (protect proj "Prune=false") rendered-on)
                             :parent-after parent-def-on))))
        (is (= 0 (:exit (run :live live :before before
                             :after (conj ok (protect proj "Prune=false") (protect rendered-on "Prune=false"))
                             :parent-after parent-def-on))))))))

(deftest e43-orphan-app-needs-no-protection
  (let [after (protected-defs base-defs)]
    (is (nil? (get-in (nth after 1) [:metadata :annotations])))
    (is (= 0 (:exit (run :after after :parent-after parent-def-on))))))

(deftest e44-prune-false-no-protection-required
  (is (= 0 (:exit (run :after base-defs :parent-after parent-def)))))

(deftest e45-live-prune-true-report
  (let [live (assoc-in (vec (live-world)) [0 :spec] (:spec parent-def-on))
        after (protected-defs (remove #(= "app-b" (get-in % [:metadata :name])) base-defs))
        r (run :live live :parent-before parent-def-on :parent-after parent-def-on
               :before (protected-defs base-defs) :after after
               :allow "argocd-prune-allow: Application/argocd/app-b")]
    (is (= 0 (:exit r)))
    (is (re-find #"実際に消える" (pg/report r)))))

;; ---- BOXP-890 段 1b: 規則 11 は本番の finalizer（Argo CD が付けるフック finalizer）も見る。期待値は spec 9.5 E46〜E48 ----
(defn hooked-world
  "定義に finalizer のない hooked が、本番では fin を持つ。"
  [fin]
  (conj (live-world :parent-resources (conj parent-tracked (res "Application" "argocd" "hooked" :group "argoproj.io")))
        (assoc-in (live-app (app "hooked" :ns "hooked") [(res "Job" "hooked" "uninstall" :group "batch")])
                  [:metadata :finalizers] fin)))
(def hooked-defs (conj base-defs (app "hooked" :ns "hooked")))

(deftest e46-live-pre-delete-finalizer-needs-protection
  (let [live (hooked-world ["pre-delete-finalizer.argocd.argoproj.io" "pre-delete-finalizer.argocd.argoproj.io/cleanup"])
        ok (protected-defs hooked-defs)]
    (is (nil? (get-in (peek ok) [:metadata :annotations])) "定義だけでは保護対象に見えない前提")
    (let [r (run :live live :before hooked-defs :after ok :parent-after parent-def-on)]
      (is (= 1 (:exit r)))
      (is (some #(and (= "Application/argocd/hooked" (:key %)) (re-find #"保護不足" (:reason %))) (:mismatch r))))
    (is (= 0 (:exit (run :live live :before hooked-defs :after (conj (pop ok) (protect (peek ok) "Prune=false"))
                         :parent-after parent-def-on))))))

(deftest e47-live-post-delete-finalizer-needs-protection
  (let [live (hooked-world ["post-delete-finalizer.argocd.argoproj.io" "post-delete-finalizer.argocd.argoproj.io/cleanup"])]
    (is (= 1 (:exit (run :live live :before hooked-defs :after (protected-defs hooked-defs) :parent-after parent-def-on))))))

(deftest e48-live-finalizer-prune-false-parent
  (let [live (hooked-world ["pre-delete-finalizer.argocd.argoproj.io"])]
    (is (= 0 (:exit (run :live live :before hooked-defs :after hooked-defs :parent-after parent-def))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
