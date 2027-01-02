#!/usr/bin/env bb
;; BOXP-1552: argoproj/argocd の build に、Argo CD の CRD が正しく入っているかを見る。
;; 使い方: bb crds.bb BUILD.yaml UPSTREAM_CRDS_DIR
;; 期待値は vault Projects/argocd-upstream-vendor/spec.md の決まり 6・7 から。
(ns crds
  (:require [babashka.fs :as fs]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]))

(def wanted #{"applications.argoproj.io" "appprojects.argoproj.io" "applicationsets.argoproj.io"})
;; Prune / Delete: 保険。CRD が消えると Application が全部消える（v3.6.7 は CRD を消さないが、後の版に頼らない）。
;; ServerSideApply: applicationsets の CRD は、ふつうの apply の注記の上限 (256KiB) を超える。
(def options #{"Prune=false" "Delete=false" "ServerSideApply=true"})
(def option-key "argocd.argoproj.io/sync-options")

(defn docs [f] (yaml/parse-string (slurp (str f)) :keywords false :load-all true :code-point-limit 100000000))
(defn crds [files]
  (into {} (for [f files, d (docs f) :when (= "CustomResourceDefinition" (get d "kind"))]
             [(get-in d ["metadata" "name"]) d])))

(let [[build dir] *command-line-args*
      built (crds [build])
      upstream (crds (fs/glob dir "*-crd.yaml"))
      problems (concat
                (when (not= wanted (set (keys upstream))) [(str "upstream の CRD が 3 つでない: " (sort (keys upstream)))])
                (for [n (sort wanted) :when (not (built n))] (str n ": build に無い"))
                (for [n (sort wanted) :when (and (built n) (not= (get-in built [n "spec"]) (get-in upstream [n "spec"])))]
                  (str n ": 中身が upstream と違う"))
                (for [n (sort wanted) :when (built n)
                      :let [have (set (str/split (get-in built [n "metadata" "annotations" option-key] "") #","))]
                      o (sort options) :when (not (have o))]
                  (str n ": " option-key " に " o " が無い")))]
  (doseq [p problems] (println "NG" p))
  (when (seq problems) (System/exit 1))
  (println "ok  3 つの CRD は upstream と同じ"))
