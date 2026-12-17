#!/usr/bin/env bb
(require '[babashka.process :as p] '[clj-yaml.core :as yaml] '[clojure.string :as str])
(def id "boxp-1285-projection")
(def docs (->> (yaml/parse-string (:out (p/shell {:out :string} "kustomize build argoproj/codex-drive-backup")) :load-all true)
               (filter #(str/starts-with? (get-in % [:metadata :name]) id))))
(assert (= 2 (count docs)))
(assert (every? #(= {:name id :namespace "codex-drive-backup"} (select-keys (:metadata %) [:name :namespace])) docs))
(def by-kind (into {} (map (juxt :kind identity) docs)))
(assert (= {:ticket "BOXP-1285" :public "projection-v1"} (:data (by-kind "ConfigMap"))))
(assert (true? (:immutable (by-kind "ConfigMap"))))
(assert (nil? (:binaryData (by-kind "ConfigMap"))))
(assert (= {:order 1 :selector "app == 'boxp-1285-projection'" :types ["Ingress" "Egress"]
            :ingress [{:action "Deny"}] :egress [{:action "Deny"}]}
           (:spec (by-kind "NetworkPolicy"))))
(assert (= "-1" (get-in (by-kind "NetworkPolicy") [:metadata :annotations :argocd.argoproj.io/sync-wave])))
(println "OK projection observer removed, immutable ConfigMap and deny policy retained")
