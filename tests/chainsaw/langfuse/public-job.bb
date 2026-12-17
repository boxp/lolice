#!/usr/bin/env bb
(require '[babashka.process :as proc] '[clj-yaml.core :as yaml])
(let [docs (yaml/parse-string (:out (proc/shell {:out :string} "kustomize build argoproj/langfuse")) :load-all true)
      selected (filter #(.startsWith (get-in % [:metadata :name]) "boxp-1285-public") docs)
      by-kind (group-by :kind selected)
      job (first (by-kind "Job"))
      pod (get-in job [:spec :template :spec])
      policy (first (by-kind "NetworkPolicy"))
      config (first (by-kind "ConfigMap"))
      [main helper] (:containers pod)]
  (assert (= {"Job" 1 "ConfigMap" 1 "NetworkPolicy" 1} (frequencies (map :kind selected))))
  (assert (= {:selector "app == 'boxp-1285-public'" :order 1 :types ["Ingress" "Egress"]
              :ingress [{:action "Deny"}] :egress [{:action "Deny"}]} (:spec policy)))
  (assert (= "-1" (get-in policy [:metadata :annotations :argocd.argoproj.io/sync-wave])))
  (assert (= "boxp-1285-public" (get-in job [:spec :template :metadata :labels :app])))
  (assert (= [0 360] ((juxt :backoffLimit :activeDeadlineSeconds) (:spec job))))
  (assert (= [false false "Never"] ((juxt :automountServiceAccountToken :enableServiceLinks :restartPolicy) pod)))
  (assert (= ["retention" "boxp-1285-public"] (mapv :name (:containers pod))))
  (assert (= [{:name "code" :configMap {:name (get-in config [:metadata :name])}}
              {:name "input" :emptyDir {:medium "Memory" :sizeLimit "1Mi"}}] (:volumes pod)))
  (assert (= "/tmp/termination" (:terminationMessagePath helper)))
  (assert (= "/tmp" (:workingDir helper)))
  (assert (= "File" (:terminationMessagePolicy helper)))
  (assert (= {:runAsNonRoot true :runAsUser 65532 :runAsGroup 65532 :fsGroup 65532
              :seccompProfile {:type "RuntimeDefault"}} (:securityContext pod)))
  (assert (not-any? #(contains? pod %) [:initContainers :hostNetwork :hostPID :hostIPC :serviceAccountName]))
  (assert (= [{:matchExpressions [{:key "kubernetes.io/arch" :operator "In" :values ["amd64"]}
                                  {:key "kubernetes.io/hostname" :operator "NotIn" :values ["golyat-4"]}]}]
             (get-in pod [:affinity :nodeAffinity :requiredDuringSchedulingIgnoredDuringExecution :nodeSelectorTerms])))
  (assert (= ["/bin/sh" "-ec" "ulimit -c 0 && exec node /code/public-probe.mjs"] (:command main)))
  (assert (= ["node" "/code/langfuse-public.mjs"] (:command helper)))
  (assert (= (into {} (for [file ["langfuse-identity.mjs" "langfuse-pod.mjs" "langfuse-public.mjs"
                                  "public-main.mjs" "public-probe.mjs"]]
                        [(keyword file) (slurp (str "argoproj/langfuse/files/" file))]))
             (:data config)))
  (assert (not (:binaryData config)))
  (doseq [c [main helper]]
    (assert (= [{:name "ROLE" :value "capture"} {:name "POD_UID" :valueFrom {:fieldRef {:fieldPath "metadata.uid"}}}] (:env c)))
    (assert (not (:envFrom c)))
    (assert (= (:image main) (:image c)))
    (assert (= "docker.io/langfuse/langfuse-worker:4.98.0@sha256:b1bfe08d18ca8e5347e21750228a0440e9178e5436ff25f0b0ac98ce548daf86" (:image c)))
    (assert (= "/tmp" (:workingDir c)))
    (assert (not-any? #(contains? c %) [:args :lifecycle :volumeDevices]))
    (assert (= {:requests {:cpu "10m" :memory "64Mi"} :limits {:cpu "200m" :memory "256Mi"}} (:resources c)))
    (assert (= [{:name "code" :mountPath "/code" :readOnly true}
                (cond-> {:name "input" :mountPath "/tmp/input"} (= c helper) (assoc :readOnly true))]
               (:volumeMounts c)))
    (assert (= {:allowPrivilegeEscalation false :readOnlyRootFilesystem true :capabilities {:drop ["ALL"]}} (:securityContext c)))))
(println "OK public rehearsal")
