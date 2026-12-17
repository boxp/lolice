#!/usr/bin/env bb
(require '[babashka.process :as proc] '[clj-yaml.core :as yaml])
(let [docs (yaml/parse-string (:out (proc/shell {:out :string} "kustomize build argoproj/langfuse")) :load-all true)
      selected (filter #(.startsWith (get-in % [:metadata :name]) "boxp-1285-public") docs)
      by-kind (group-by :kind selected)
      policy (first (by-kind "NetworkPolicy"))
      config (first (by-kind "ConfigMap"))]
  (assert (= {"ConfigMap" 1 "NetworkPolicy" 1} (frequencies (map :kind selected))))
  (assert (= {:selector "app == 'boxp-1285-public'" :order 1 :types ["Ingress" "Egress"]
              :ingress [{:action "Deny"}] :egress [{:action "Deny"}]} (:spec policy)))
  (assert (= "-1" (get-in policy [:metadata :annotations :argocd.argoproj.io/sync-wave])))
  (assert (= (into {} (for [file ["langfuse-identity.mjs" "langfuse-pod.mjs" "langfuse-public.mjs"
                                  "public-main.mjs" "public-probe.mjs"]]
                        [(keyword file) (slurp (str "argoproj/langfuse/files/" file))]))
             (:data config)))
  (assert (not (:binaryData config))))
(println "OK public rehearsal Job removed")
