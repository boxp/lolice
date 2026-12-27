#!/usr/bin/env bb
;; BOXP-1475: guard.bb の判定。期待値は vault の spec (Projects/renovate-stop-approval/spec.md) の C / P の表から。
;; Renovate 本体の計算は effective_test.bb が見る。実行: bb tests/renovate-automerge-guard/guard_test.bb
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json]
         '[clj-yaml.core :as yaml] '[clojure.string :as str]
         '[clojure.test :refer [deftest is run-tests testing]])

(def repo (str (fs/parent (fs/parent (fs/parent (fs/canonicalize *file*))))))
(def script (str repo "/scripts/renovate-automerge-guard/guard.bb"))
(def root (fs/create-temp-dir {:prefix "automerge-guard-test"}))

(def haas "argoproj/stt/haas.yaml")
(def gateway "argoproj/sd/gateway.yaml")
(defn workload [kind spec] (yaml/generate-string {:apiVersion "apps/v1" :kind kind :metadata {:name "x"} :spec spec}))
(def recreate (workload "Deployment" {:strategy {:type "Recreate"} :template {:spec {:containers [{:name "c"}]}}}))
(defn entry [& paths] {:service "s" :paths (vec paths) :reason "r" :basis "b"})
(def policy {:approval [(entry haas)] :manual [] :auto [(entry gateway)]})
(def files {haas recreate gateway recreate})

(defn up [file automerge] {:file file :dep "python" :manager "kubernetes" :automerge automerge})
(defn branch [type name & ups] {:scenario "normal" :type type :branch name :upgrades ups})
(def good [(branch "digest" "haas" (up haas false)) (branch "minor" "haas" (up haas false))
           (branch "digest" "python" (up gateway true)) (branch "minor" "python" (up gateway true))])
(defn report [files] {:repositories {:local {:packageFiles {:kubernetes (for [f files] {:packageFile f :deps [{:depName "python" :datasource "docker"}]})}}}})

(defn run [& args] (let [r (apply p/sh "bb" script args)] (assoc r :all (str (:out r) (:err r)))))
(defn config [{:keys [policy* files* effective report* raw-policy]}]
  (let [d (str (fs/create-temp-dir {:dir root})) fs* (or files* files)]
    (doseq [[f s] fs*] (fs/create-dirs (fs/parent (str d "/" f))) (spit (str d "/" f) s))
    (spit (str d "/policy.yaml") (or raw-policy (yaml/generate-string (or policy* policy))))
    (spit (str d "/report.json") (json/generate-string (or report* (report (keys fs*)))))
    (spit (str d "/effective.json") (json/generate-string (or effective good)))
    (run "config" "--root" d "--policy" (str d "/policy.yaml") "--report" (str d "/report.json") "--effective" (str d "/effective.json"))))
(defn fails [r & texts]
  (is (= 1 (:exit r)) (:all r))
  (doseq [t texts] (is (str/includes? (:all r) t) (:all r))))

(deftest c1-current (is (zero? (:exit (config {}))) (:all (config {}))))
(deftest c2-incident
  (fails (config {:effective [(branch "minor" "python" (up haas true) (up gateway true))]}) haas "minor"))
(deftest c3-digest-only
  (fails (config {:effective (conj good (branch "digest" "python" (up haas true)))}) haas "digest"))
(deftest c5-mixed-group
  (fails (config {:effective (conj good (branch "digest" "python" (up haas false) (up gateway true)))}) gateway "巻き添え"))
(deftest c11-mixed-types ; 種類が違っても、同じ branch なら 1 つの PR
  (doseq [t ["major" "pin" "pinDigest" "replacement"]]
    (fails (config {:effective (conj good (branch t "all" (up haas false)) (branch "minor" "all" (up gateway true)))}) gateway "巻き添え"))
  (fails (config {:effective (conj good (branch "digest" "all" (up haas false)) (branch "minor" "all" (up gateway true)))}) gateway "巻き添え"))
(deftest c12-one-type-stopped
  (let [stopped (conj (filterv #(not= ["digest" "python"] ((juxt :type :branch) %)) good) (branch "digest" "python" (up gateway false)))]
    (fails (config {:effective stopped}) gateway "python" "digest" "止まっている")
    (testing "意図した依存だけ外せる"
      (is (zero? (:exit (config {:effective stopped :policy* (assoc-in policy [:auto 0 :manual_deps] ["python"])}))))
      (fails (config {:effective stopped :policy* (assoc-in policy [:auto 0 :manual_deps] ["other"])}) gateway "other"))
    (testing "承認が要る側では使えない"
      (fails (config {:policy* (assoc-in policy [:approval 0 :manual_deps] ["python"])}) "manual_deps"))))
(deftest c6-renamed
  (fails (config {:files* {"argoproj/stt/new.yaml" recreate gateway recreate}
                  :effective [(branch "digest" "python" (up "argoproj/stt/new.yaml" true) (up gateway true))]})
         haas "argoproj/stt/new.yaml"))
(deftest c7-unclassified
  (doseq [[label s] {"Recreate" recreate
                     "StatefulSet" (workload "StatefulSet" {:template {:spec {}}})
                     "DaemonSet" (workload "DaemonSet" {:template {:spec {}}})
                     "PVC" (workload "Deployment" {:template {:spec {:volumes [{:persistentVolumeClaim {:claimName "a"}}]}}})
                     "hostPort" (workload "Deployment" {:template {:spec {:containers [{:ports [{:hostPort 1}]}]}}})
                     "hostNetwork" (workload "Deployment" {:template {:spec {:hostNetwork true}}})
                     "maxSurge" (workload "Deployment" {:strategy {:rollingUpdate {:maxSurge 0}} :template {:spec {}}})
                     "2 つ目の文書" (str (workload "Deployment" {:template {:spec {}}}) "\n---\n" recreate)
                     "YAML として読めない" "a: [\n"}]
    (testing label
      (fails (config {:files* (assoc files "argoproj/new/d.yaml" s)}) "argoproj/new/d.yaml" "未分類"))))
(deftest c7-manifest-without-kind
  (doseq [f ["argoproj/new/application.yaml" "argoproj/new/values.yaml" "argoproj/new/kustomization.yaml" "argoproj/new/x.env"]]
    (let [m (if (str/ends-with? f "application.yaml") :argocd :helm-values)]
      (fails (config {:files* (assoc files f "kind: Application\n")
                      :report* (assoc-in (report [haas gateway]) [:repositories :local :packageFiles m]
                                         [{:packageFile f :deps [{:depName "chart" :datasource "docker"}]}])})
             f "未分類"))))
(deftest c7-recreate-by-patch
  (fails (config {:files* (assoc files "argoproj/new/base.yaml" (workload "Deployment" {:template {:spec {}}}) "argoproj/new/overlays/p.yaml" recreate)
                  :report* (report [haas gateway "argoproj/new/base.yaml"])})
         "argoproj/new/base.yaml" "未分類"))
(deftest c7-not-stopping
  (doseq [s [(workload "Deployment" {:replicas 1 :template {:spec {}}}) (workload "CronJob" {}) (workload "Job" {})]]
    (is (zero? (:exit (config {:files* (assoc files "argoproj/new/d.yaml" s)}))))))
(deftest c7-no-image ; apiVersion だけのファイルは対象外
  (is (zero? (:exit (config {:files* (assoc files "argoproj/new/d.yaml" recreate)
                             :report* (assoc-in (report [haas gateway]) [:repositories :local :packageFiles :x]
                                                [{:packageFile "argoproj/new/d.yaml" :deps [{:depName "Deployment" :datasource "kubernetes-api"}]}])})))))
(deftest c8-auto-stopped
  (fails (config {:effective (mapv (fn [b] (update b :upgrades (partial map #(assoc % :automerge false)))) good)}) gateway "止まっている"))
(deftest c9-vulnerability
  (fails (config {:effective (conj good (assoc (branch "minor" "v" (up haas true)) :scenario "vulnerability"))}) haas "vulnerability"))
(deftest unknown-automerge
  (doseq [v [nil "false"]]
    (fails (config {:effective (conj good (branch "digest" "x" (up haas v)))}) haas)))
(deftest not-extracted ; 承認が要るファイルを Renovate が見ていなければ、判定できない
  (fails (config {:report* (report [gateway])}) haas "判定できない"))
(deftest disabled-is-safe ; enabled: false は更新が出ない
  (is (zero? (:exit (config {:effective (filterv #(= "python" (:branch %)) good)})))))
(deftest policy-errors
  (fails (config {:policy* (update policy :auto conj (entry haas))}) "2 回")
  (fails (config {:policy* (assoc-in policy [:approval 0 :reason] "")}) "reason")
  (fails (config {:policy* (assoc policy :approval [])}) haas "approval"))
(deftest c10-unreadable
  (is (= 2 (:exit (config {:raw-policy "a: ["}))))
  (is (= 2 (:exit (config {:effective []}))))
  (is (= 2 (:exit (config {:report* {:repositories {}}}))))
  (is (= 2 (:exit (run "config" "--root" (str root) "--policy" "/nonexistent"))))
  (is (= 2 (:exit (run "unknown")))))

;; ---------------------------------------------------------------- PR
(def sha (apply str (repeat 40 "a")))
(def disabled "🚦 **Automerge**: Disabled by config. Please merge this manually once you are satisfied.")
(def enabled "🚦 **Automerge**: Enabled.")
(def pr {:number 1 :user {:login "renovate[bot]"} :head {:ref "renovate/python" :sha sha} :base {:repo {:owner {:login "boxp"}}}
         :auto_merge nil :body disabled})
(defn comment* [body & {:as m}] (merge {:body body :user {:login "boxp" :type "User"} :author_association "OWNER"} m))
(def approved [(comment* "確認しました") (comment* (str "本人の承認あり\n停止承認: " sha "\n"))])
(defn gate [{:keys [pr* comments changed event-sha]}]
  (let [d (str (fs/create-temp-dir {:dir root}))]
    (spit (str d "/policy.yaml") (yaml/generate-string policy))
    (spit (str d "/pr.json") (if (string? pr*) pr* (json/generate-string (or pr* pr))))
    (spit (str d "/comments.json") (json/generate-string (or comments [])))
    (spit (str d "/changed.txt") (str/join "\n" (or changed [haas])))
    (run "pr" "--policy" (str d "/policy.yaml") "--pr" (str d "/pr.json") "--comments" (str d "/comments.json")
         "--changed" (str d "/changed.txt") "--head" (or event-sha sha))))
(defn passes [r] (is (zero? (:exit r)) (:all r)))

(deftest p1-no-approval (fails (gate {}) sha "停止承認"))
(deftest p2-approved (passes (gate {:comments approved})))
(deftest p3-head-moved
  (let [new (apply str (repeat 40 "b"))]
    (fails (gate {:pr* (assoc-in pr [:head :sha] new) :event-sha new :comments approved}))
    (fails (gate {:pr* (assoc-in pr [:head :sha] new) :comments approved}) "head")))
(deftest p4-auto-merge-on
  (fails (gate {:pr* (assoc pr :auto_merge {:merge_method "squash"}) :comments approved}) "自動 merge")
  (fails (gate {:pr* (dissoc pr :auto_merge) :comments approved})))
(deftest p5-body
  (doseq [b [enabled "" nil "本文が変わった" (str disabled "\n" enabled)]]
    (fails (gate {:pr* (assoc pr :body b) :comments approved}) "Automerge")))
(deftest p6-not-owner
  (doseq [c [{:user {:login "renovate[bot]" :type "Bot"}} {:author_association "CONTRIBUTOR"} {:user {:login "other" :type "User"}}]]
    (fails (gate {:comments [(merge (second approved) c)]})))
  (testing "短い sha・引用・文中は印にしない"
    (doseq [b [(str "停止承認: " (subs sha 0 12)) (str "> 停止承認: " sha) (str "例: 停止承認: " sha)]]
      (fails (gate {:comments [(comment* b)]})))))
(deftest p7-other-files (passes (gate {:changed [gateway]})))
(deftest p7-mixed (fails (gate {:changed [gateway haas]})))
(deftest p8-not-renovate
  (passes (gate {:pr* (-> pr (assoc-in [:user :login] "boxp") (assoc-in [:head :ref] "fix"))}))
  (testing "作者か branch のどちらかが Renovate なら対象"
    (fails (gate {:pr* (assoc-in pr [:user :login] "boxp")}))
    (fails (gate {:pr* (assoc-in pr [:head :ref] "fix")}))))
(deftest p9-unreadable
  (is (= 2 (:exit (gate {:pr* "{"}))))
  (is (= 2 (:exit (gate {:pr* "{\"message\":\"Not Found\"}"}))))
  (is (= 2 (:exit (gate {:changed []})))))

(let [{:keys [fail error]} (run-tests)] (fs/delete-tree root) (System/exit (if (zero? (+ fail error)) 0 1)))
