#!/usr/bin/env bb
;; BOXP-864: 削除チェック（prune guard）の判定テスト。
;; 期待値は vault の現行仕様 Projects/argocd-prune-guard/spec.md 4 章の例 E1〜E31 から取る（実装から写さない）。
;; 実行: bb tests/argocd-prune-guard/prune-guard-test.bb
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json])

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
                  "old-x" (live-app (app "old-x" :ns "old-x" :finalizer true)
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
    (is (= 0 (:exit r)))
    (is (= #{"Application/argocd/app-a"} (target-keys r)))
    (is (:allowed t))
    (is (= :this-pr (:origin t)))
    (is (= :cascade (get-in t [:cascade :mode])))
    (is (= #{"Deployment/team-a/web" "PersistentVolumeClaim/team-a/data"}
           (set (map :key (get-in t [:cascade :resources])))))
    (is (:important (first (filter #(= "PersistentVolumeClaim/team-a/data" (:key %))
                                   (get-in t [:cascade :resources])))))))

(deftest e3-existing-pending
  (let [live (live-world :parent-resources (conj parent-tracked
                                                 (res "Application" "argocd" "old-x" :group "argoproj.io" :prune true)))
        r (run :live live)
        t (target r "Application/argocd/old-x")]
    (is (= 1 (:exit r)))
    (is (= :existing (:origin t)))
    (is (not (:allowed t)))
    (testing "E3' 許可すれば合格"
      (let [r2 (run :live live :allow "argocd-prune-allow: Application/argocd/old-x")]
        (is (= 0 (:exit r2)))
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

(deftest e9-parent-policy-change
  (let [r (run :parent-after (assoc-in parent-def [:spec :syncPolicy :automated :prune] true))]
    (is (= 1 (:exit r)))
    (is (:parent-policy-changed r))))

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
  (let [allow "argocd-prune-allow: Application/argocd/app-a"
        r (run :after without-a :allow allow :live (without-status-resources (live-world) "app-a"))]
    (is (= 1 (:exit r)))
    (is (some #(= "Application/argocd/app-a" (:key %)) (:mismatch r))))
  (testing "空配列なら連鎖 0 件で合格"
    (let [live (mapv #(if (= "app-a" (get-in % [:metadata :name])) (assoc-in % [:status :resources] []) %) (live-world))
          r (run :after without-a :allow "argocd-prune-allow: Application/argocd/app-a" :live live)]
      (is (= 0 (:exit r)))
      (is (empty? (get-in (target r "Application/argocd/app-a") [:cascade :resources]))))))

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

(deftest e21-namespace-other-destination-app-resources-missing
  (let [after (remove #(= "Namespace" (:kind %)) base-defs)
        allow "argocd-prune-allow: Namespace//shared"
        r (run :after after :allow allow :live (without-status-resources (live-world) "app-a"))]
    (is (= 1 (:exit r)))
    (is (some #(= "Application/argocd/app-a" (:key %)) (:mismatch r))))
  (testing "app-a が [] でも列挙できない削除で失敗"
    (let [live (mapv #(if (= "app-a" (get-in % [:metadata :name])) (assoc-in % [:status :resources] []) %) (live-world))
          r (run :after (remove #(= "Namespace" (:kind %)) base-defs) :allow "argocd-prune-allow: Namespace//shared" :live live)]
      (is (= 1 (:exit r)))
      (is (some #(= "Namespace//shared" (:key %)) (:mismatch r))))))

(deftest e22-survivor-resources-missing
  (let [r (run :after without-a :allow "argocd-prune-allow: Application/argocd/app-a"
               :live (without-status-resources (live-world) "app-b"))]
    (is (= 1 (:exit r)))
    (is (some #(= "Application/argocd/app-b" (:key %)) (:mismatch r))))
  (testing "非連鎖の削除なら合格"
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
    (is (some #(= "Application/argocd/app-a" (:key %)) (:mismatch r)))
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
  (let [dir (str (fs/create-temp-dir))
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

;; E27/E28: 連鎖は何段でもたどる（閉包）。
(def app-g-live (live-app (app "app-g" :ns "team-g" :finalizer true) [(res "ConfigMap" "team-g" "g-conf")]))

(defn world-with-g [& {:keys [g g-finalizer] :or {g app-g-live g-finalizer true}}]
  (let [live (with-app (live-world) "app-a"
               #(update-in % [:status :resources] conj (res "Application" "argocd" "app-g" :group "argoproj.io")))
        g (cond-> g (and g (not g-finalizer)) (update :metadata dissoc :finalizers))]
    (cond-> live g (conj g))))

(def allow-a "argocd-prune-allow: Application/argocd/app-a")

(deftest e27-recursive-cascade
  (let [r (run :after without-a :allow allow-a :live (world-with-g))
        t (target r "Application/argocd/app-a")
        ks (set (map :key (get-in t [:cascade :resources])))]
    (is (= 0 (:exit r)))
    (is (ks "Application/argocd/app-g"))
    (is (ks "ConfigMap/team-g/g-conf"))
    (is (re-find #"`ConfigMap/team-g/g-conf`.*app-g" (pg/report r))))
  (testing "孫段の Namespace は列挙できない削除で失敗"
    (let [g (update-in app-g-live [:status :resources] conj (res "Namespace" "" "team-g"))
          r (run :after without-a :allow allow-a :live (world-with-g :g g))]
      (is (= 1 (:exit r)))
      (is (some #(re-find #"Namespace//team-g" (:reason %)) (:mismatch r)))))
  (testing "app-g が finalizer なしなら g-conf は消える資源に入らず、Namespace を追跡していても合格"
    (let [g (update-in app-g-live [:status :resources] conj (res "Namespace" "" "team-g"))
          r (run :after without-a :allow allow-a :live (world-with-g :g g :g-finalizer false))
          ks (set (map :key (get-in (target r "Application/argocd/app-a") [:cascade :resources])))]
      (is (= 0 (:exit r)))
      (is (ks "Application/argocd/app-g"))
      (is (not (ks "ConfigMap/team-g/g-conf"))))))

(deftest e28-recursive-cascade-unknown
  (testing "本番に app-g がない"
    (let [r (run :after without-a :allow allow-a :live (world-with-g :g nil))]
      (is (= 1 (:exit r)))
      (is (some #(= "Application/argocd/app-g" (:key %)) (:mismatch r)))))
  (testing "app-g に status.resources の項目がない"
    (let [r (run :after without-a :allow allow-a
                 :live (world-with-g :g (update app-g-live :status dissoc :resources)))]
      (is (= 1 (:exit r)))
      (is (some #(= "Application/argocd/app-g" (:key %)) (:mismatch r))))))

;; E29: どの Application の status.resources 要素も kind/name を検証する。
(deftest e29-any-app-resource-entry-missing-kind-or-name
  (testing "連鎖先 app-g の要素に kind がない"
    (let [g (update-in app-g-live [:status :resources] conj {:group "" :namespace "team-g" :name "mystery"})
          r (run :after without-a :allow allow-a :live (world-with-g :g g))]
      (is (= 1 (:exit r)))
      (is (seq (:mismatch r)))))
  (testing "連鎖先 app-g の要素に name がない"
    (let [g (update-in app-g-live [:status :resources] conj {:group "" :kind "Secret" :namespace "team-g"})
          r (run :after without-a :allow allow-a :live (world-with-g :g g))]
      (is (= 1 (:exit r)))))
  (testing "消さない app-c の要素に name がない（削除なし）"
    (let [r (run :live (with-app (live-world) "app-c"
                         #(update-in % [:status :resources] conj {:kind "Service" :namespace "shared"})))]
      (is (= 1 (:exit r)))
      (is (some #(= "Application/argocd/app-c" (:key %)) (:mismatch r))))))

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

(deftest cli-end-to-end
  (testing "CLI はファイルを読み、報告を書き、exit code を返す"
    (let [dir (str (fs/create-temp-dir))
          yaml (fn [docs] (apply str (map #(str "---\n" (json/generate-string %) "\n") docs)))
          w (fn [n s] (spit (str dir "/" n) s) (str dir "/" n))
          args ["--parent" "argocd-apps"
                "--before" (w "before.yaml" (yaml base-defs))
                "--after" (w "after.yaml" (yaml without-a))
                "--live" (w "live.json" (json/generate-string (live-world)))
                "--parent-before" (w "pb.yaml" (yaml [parent-def]))
                "--parent-after" (w "pa.yaml" (yaml [parent-def]))
                "--base-sha" "base111" "--head-sha" "head222"]
          script (str root "/scripts/argocd-prune-guard/prune_guard.bb")
          r1 (apply p/shell {:out :string :continue true} "bb" script args)
          r2 (apply p/shell {:out :string :continue true} "bb" script
                    (concat args ["--allow-file" (w "body.txt" "argocd-prune-allow: Application/argocd/app-a\n")]))
          r3 (apply p/shell {:out :string :continue true} "bb" script
                    (assoc (vec args) 5 (str dir "/missing.json")))]
      (is (= 1 (:exit r1)))
      (is (re-find #"Application/argocd/app-a" (:out r1)))
      (is (= 0 (:exit r2)))
      (is (= 2 (:exit r3))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
