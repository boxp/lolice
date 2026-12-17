#!/usr/bin/env bb
(require '[babashka.process :as p] '[clj-yaml.core :as yaml] '[clojure.string :as str])
(def id "boxp-1285-projection")
(def docs (->> (yaml/parse-string (:out (p/shell {:out :string} "kustomize build argoproj/codex-drive-backup")) :load-all true)
               (filter #(str/starts-with? (get-in % [:metadata :name]) id))))
(assert (= 3 (count docs)))
(assert (every? #(= {:name id :namespace "codex-drive-backup"} (select-keys (:metadata %) [:name :namespace])) docs))
(def by-kind (into {} (map (juxt :kind identity) docs)))
(assert (= {:ticket "BOXP-1285" :public "projection-v1"} (:data (by-kind "ConfigMap"))))
(assert (true? (:immutable (by-kind "ConfigMap"))))
(assert (nil? (:binaryData (by-kind "ConfigMap"))))
(assert (= {:order 1 :selector "app == 'boxp-1285-projection'" :types ["Ingress" "Egress"]
            :ingress [{:action "Deny"}] :egress [{:action "Deny"}]}
           (:spec (by-kind "NetworkPolicy"))))
(def pod (by-kind "Pod"))
(assert (= "-1" (get-in (by-kind "NetworkPolicy") [:metadata :annotations :argocd.argoproj.io/sync-wave])))
(assert (= "1" (get-in pod [:metadata :annotations :argocd.argoproj.io/sync-wave])))
(assert (= {:app id} (get-in pod [:metadata :labels])))
(def script (nth (-> pod :spec :containers first :command) 4))
(assert (string? script))
(assert (= {:automountServiceAccountToken false :enableServiceLinks false :restartPolicy "Never"
            :activeDeadlineSeconds 2760
            :securityContext {:runAsNonRoot true :runAsUser 65532 :runAsGroup 65532 :seccompProfile {:type "RuntimeDefault"}}
            :volumes [{:name "input" :configMap {:name id}}]
            :containers [{:name "observer"
                          :image "docker.io/library/python:3.15-slim@sha256:b70a7fb3e60ceaf202ec9643be7d05cfddd334840ec58c54cda64242d743e41d"
                          :command ["python3" "-I" "-B" "-c" script]
                          :securityContext {:allowPrivilegeEscalation false :readOnlyRootFilesystem true :capabilities {:drop ["ALL"]}}
                          :volumeMounts [{:name "input" :mountPath "/input" :readOnly true}]
                          :resources {:requests {:cpu "5m" :memory "16Mi"} :limits {:cpu "50m" :memory "48Mi"}}}]}
           (:spec pod)))
;; Exercise the rendered command with an atomic symlink change and a virtual clock.
(p/shell {:in script} "python3 -I -B tests/chainsaw/langfuse/projection.py")
