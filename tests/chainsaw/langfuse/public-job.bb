#!/usr/bin/env bb
(require '[babashka.process :as proc] '[clj-yaml.core :as yaml])
(let [docs (yaml/parse-string (:out (proc/shell {:out :string} "kustomize build argoproj/langfuse")) :load-all true)
      selected (filter #(.startsWith (get-in % [:metadata :name]) "boxp-1285-public") docs)
      by-kind (group-by :kind selected)
      policy (first (by-kind "NetworkPolicy"))
      config (first (by-kind "ConfigMap"))]
  ;; Job の prune と Pod の消失を確認するまでは先行拒否と同一のコードを残す。
  (assert (= {"ConfigMap" 1 "NetworkPolicy" 1} (frequencies (map :kind selected))))
  (assert (= "boxp-1285-public" (get-in policy [:metadata :name])))
  (assert (= {:selector "app == 'boxp-1285-public'" :order 1 :types ["Ingress" "Egress"]
              :ingress [{:action "Deny"}] :egress [{:action "Deny"}]} (:spec policy)))
  (assert (= "-1" (get-in policy [:metadata :annotations :argocd.argoproj.io/sync-wave])))
  (assert (= "boxp-1285-public-456dmkk65b" (get-in config [:metadata :name])))
  (assert (= (set (keys (:data config)))
             #{:langfuse-identity.mjs :langfuse-pod.mjs :langfuse-public.mjs :public-main.mjs :public-probe.mjs})))
(println "OK public Job removed, policy and code retained")
