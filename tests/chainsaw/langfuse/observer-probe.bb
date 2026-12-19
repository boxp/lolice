#!/usr/bin/env bb
(require '[clj-yaml.core :as yaml] '[babashka.process :as proc] '[clojure.string :as str])
(let [paths (into (sorted-map)
                  (for [[dir names] [["argoproj/langfuse/files" ["langfuse-identity" "langfuse-pod" "retention"]]
                                     ["scripts/incident" (map #(str "langfuse-" %)
                                       ["addresses" "audited" "bundle" "channel" "direct" "events" "expiry"
                                        "handoff" "issuer" "local" "manager-server" "manager" "minio-probe"
                                        "oauth" "once" "peers" "quiescent" "receiver" "restic" "roles" "routes"
                                        "scoped" "seal" "store" "supervisor" "witness"])]
                                     ["tests/chainsaw/langfuse" ["drive-http" "mock-roundtrip" "pod-audit" "pod-fixture"
                                        "pod-observer" "pod-restore" "sts-local" "synthetic-audit" "synthetic-capture"]]]
                        n names :let [k (str n ".mjs")]]
                    [k (str dir "/" k)]))
      label "boxp-1285-observer-probe"
      code (into {} (for [[k path] paths] [(keyword k) (slurp path)]))]
  ;; The running observer uses an immutable ConfigMap from #2034.
  (assert (empty? *command-line-args*) "Do not regenerate the live observer")
  (let [docs (yaml/parse-string (:out (proc/shell {:out :string} "kustomize build argoproj/codex-drive-backup")) :load-all true)
        items (filter #(= label (get-in % [:metadata :name])) docs)
        pick (fn [kind] (first (filter #(= kind (:kind %)) items)))
        resource (pick "Pod") cm (pick "ConfigMap") policy (pick "NetworkPolicy")
        pod (:spec resource)
        [init restic] (:initContainers pod) main (first (:containers pod))]
    (assert (= 3 (count items)))
    (let [pinned {:langfuse-peers.mjs "44c13bf7ce8097d347d8f7c61e5d18323a4aaca57e94d5ba27daa3a4b2994aac"
                  :langfuse-channel.mjs "300fc3730a1725635061786548e0760c7472ba82bd5a661ac37c99258e592961"}]
      (assert (:immutable cm))
      (doseq [[k sha] pinned]
        (assert (= sha (first (str/split (:out (proc/shell {:in (get-in cm [:data k]) :out :string}
                                                          "sha256sum")) #"\s+")))))
      (assert (= (apply dissoc code (keys pinned)) (apply dissoc (:data cm) (keys pinned)))))
    (assert (= {:order 1 :selector (str "app == '" label "'") :types ["Ingress" "Egress"]
                :ingress [{:action "Deny"}] :egress [{:action "Deny"}]} (:spec policy)))
    (assert (= "-1" (get-in policy [:metadata :annotations :argocd.argoproj.io/sync-wave])))
    (assert (= label (get-in resource [:metadata :labels :app])))
    (assert (= 180000 (get-in resource [:spec :activeDeadlineSeconds])))
    (assert (= [false false "Never" 1 2] [(:automountServiceAccountToken pod) (:enableServiceLinks pod)
                                         (:restartPolicy pod) (count (:containers pod)) (count (:initContainers pod))]))
    (assert (= [{:name "code" :configMap {:name label :items (mapv (fn [[k v]] {:key k :path v}) paths)}}
                {:name "tools" :emptyDir {:medium "Memory" :sizeLimit "192Mi"}}
                {:name "work" :emptyDir {:medium "Memory" :sizeLimit "512Mi"}}] (:volumes pod)))
    (assert (every? #(= "codex-drive-backup" (get-in % [:metadata :namespace])) items))
    (assert (= {:runAsNonRoot true :runAsUser 65532 :runAsGroup 65532 :fsGroup 65532
                :seccompProfile {:type "RuntimeDefault"}} (:securityContext pod)))
    (assert (not-any? #(contains? pod %) [:hostNetwork :hostPID :hostIPC :shareProcessNamespace :serviceAccountName]))
    (assert (= "cgr.dev/chainguard/minio:latest@sha256:a9e0dbb756a51d4fdbf529f1b8918ef497578517cb964d9a1c57ab7978dacd4a" (:image init)))
    (assert (= "docker.io/langfuse/langfuse-worker:4.99.0@sha256:04f55e1f702e55c7eef32fe8a1652448114cf7961964a0ac7f392f6ac1d0a3db" (:image main)))
    (assert (= ["/dev/termination-log" "File"] [(:terminationMessagePath main) (:terminationMessagePolicy main)]))
    (assert (= ["node" "/code/tests/chainsaw/langfuse/pod-observer.mjs"] (:command main)))
    (assert (= ["/usr/bin/cp" "/usr/bin/minio" "/tools/minio"] (:command init)))
    (assert (= [{:name "tools" :mountPath "/tools"}] (:volumeMounts init)))
    (assert (= [{:name "code" :mountPath "/code" :readOnly true}
                {:name "tools" :mountPath "/tools" :readOnly true}
                {:name "work" :mountPath "/work"}] (:volumeMounts main)))
    (assert (= "docker.io/restic/restic:0.20.0@sha256:93999df80d4ac6cb148e82d2ef1fe6a81996f17ff535e772723538211b31555a" (:image restic)))
    (assert (= ["/bin/cp" "/usr/bin/restic" "/tools/restic"] (:command restic)))
    (assert (= (:volumeMounts init) (:volumeMounts restic)))
    (doseq [c [init restic main]]
      (assert (not-any? #(contains? c %) [:env :envFrom :args :lifecycle]))
      (assert (= {:allowPrivilegeEscalation false :readOnlyRootFilesystem true :capabilities {:drop ["ALL"]}}
                 (:securityContext c))))))
(println "OK observer rehearsal")
