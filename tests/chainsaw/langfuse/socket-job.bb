#!/usr/bin/env bb
(require '[babashka.process :as proc] '[clj-yaml.core :as yaml])
(let [docs (yaml/parse-string (:out (proc/shell {:out :string} "kustomize build argoproj/langfuse")) :load-all true)
      code (filter #(= "boxp-1285-socket-code" (get-in % [:metadata :name])) docs)
      selected (filter #(= "boxp-1285-socket" (get-in % [:metadata :name])) docs)
      by-kind (group-by :kind selected)
      job (first (by-kind "Job"))
      pod (get-in job [:spec :template :spec])
      policy (first (by-kind "NetworkPolicy"))
      marker (first (by-kind "ConfigMap"))
      [api capture] (:containers pod)]
  (proc/shell "bb tests/chainsaw/langfuse/socket-code.bb")
  (assert (= [(assoc-in (yaml/parse-string (slurp "argoproj/langfuse/socket-code.yaml"))
                        [:metadata :namespace] "langfuse")] code))
  (assert (= 4 (count (filter #(.startsWith (get-in % [:metadata :name]) "boxp-1285-socket") docs))))
  (assert (every? #(= "langfuse" (get-in % [:metadata :namespace])) selected))
  (assert (= {"Job" 1 "ConfigMap" 1 "NetworkPolicy" 1} (frequencies (map :kind selected))))
  (assert (= {:selector "app == 'boxp-1285-socket'" :order 1 :types ["Ingress" "Egress"]
              :ingress [{:action "Deny"}] :egress [{:action "Deny"}]} (:spec policy)))
  (assert (= "-1" (get-in policy [:metadata :annotations :argocd.argoproj.io/sync-wave])))
  (assert (= {:api "synthetic-api" :capture "synthetic-capture"} (:data marker)))
  (assert (not (:binaryData marker)))
  (assert (= "boxp-1285-socket" (get-in job [:spec :template :metadata :labels :app])))
  (assert (= [0 360] ((juxt :backoffLimit :activeDeadlineSeconds) (:spec job))))
  (assert (= ["langfuse-observability" false false "Never"] ((juxt :priorityClassName :automountServiceAccountToken :enableServiceLinks :restartPolicy) pod)))
  (assert (= {:runAsNonRoot true :runAsGroup 65532 :fsGroup 65532 :seccompProfile {:type "RuntimeDefault"}} (:securityContext pod)))
  (assert (not-any? #(contains? pod %) [:initContainers :hostNetwork :hostPID :hostIPC :shareProcessNamespace :serviceAccountName]))
  (assert (= [{:matchExpressions [{:key "kubernetes.io/arch" :operator "In" :values ["amd64"]}
                                  {:key "kubernetes.io/hostname" :operator "NotIn" :values ["golyat-4"]}]}]
             (get-in pod [:affinity :nodeAffinity :requiredDuringSchedulingIgnoredDuringExecution :nodeSelectorTerms])))
  (assert (= ["api" "capture"] (mapv :name (:containers pod))))
  (assert (= [{:name "code" :configMap {:name "boxp-1285-socket-code"}}
              {:name "ipc" :emptyDir {:medium "Memory" :sizeLimit "1Mi"}}
              {:name "api-marker" :configMap {:name "boxp-1285-socket" :items [{:key "api" :path "api"}]}}
              {:name "capture-marker" :configMap {:name "boxp-1285-socket" :items [{:key "capture" :path "capture"}]}}] (:volumes pod)))
  (doseq [[c role uid] [[api "api" 65532] [capture "capture" 65531]]]
    (assert (= "docker.io/langfuse/langfuse-worker:4.98.0@sha256:b1bfe08d18ca8e5347e21750228a0440e9178e5436ff25f0b0ac98ce548daf86" (:image c)))
    (assert (= "/tmp" (:workingDir c)))
    (assert (= ["/dev/termination-log" "File"] ((juxt :terminationMessagePath :terminationMessagePolicy) c)))
    (assert (= ["node" "/code/socket-probe.mjs" role] (:command c)))
    (assert (not-any? #(contains? c %) [:args :env :envFrom :lifecycle :volumeDevices]))
    (assert (= {:requests {:cpu "10m" :memory "64Mi"} :limits {:cpu "200m" :memory "256Mi"}} (:resources c)))
    (assert (= {:runAsUser uid :allowPrivilegeEscalation false :readOnlyRootFilesystem true :capabilities {:drop ["ALL"]}} (:securityContext c)))
    (assert (= [{:name "code" :mountPath "/code" :readOnly true}
                (cond-> {:name "ipc" :mountPath "/ipc"} (= role "capture") (assoc :readOnly true))
                {:name (str role "-marker") :mountPath "/marker" :readOnly true}] (:volumeMounts c)))))
(println "OK socket rehearsal")
