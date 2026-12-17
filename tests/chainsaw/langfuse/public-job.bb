#!/usr/bin/env bb
(require '[babashka.process :as proc] '[clj-yaml.core :as yaml])
(let [docs (yaml/parse-string (:out (proc/shell {:out :string} "kustomize build argoproj/langfuse")) :load-all true)]
  (assert (seq docs))
  (assert (not-any? #(.startsWith (get-in % [:metadata :name]) "boxp-1285-public") docs)))
(println "OK public rehearsal resources removed")
