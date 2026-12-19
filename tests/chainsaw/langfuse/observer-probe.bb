#!/usr/bin/env bb
(require '[clj-yaml.core :as yaml] '[babashka.process :as proc])
(let [target "argoproj/codex-drive-backup/observer-code.yaml"
      label "boxp-1285-observer-probe"
      ;; Keep the deployed immutable code pinned while the local fixture evolves.
      hash (.digest (java.security.MessageDigest/getInstance "SHA-256") (java.nio.file.Files/readAllBytes (.toPath (java.io.File. target))))
      code (:data (yaml/parse-string (slurp target)))]
  (assert (= "2a7d131a9920705d511542a814d3e8114f580c7e53198a418bf3ef7bfa6ec5ba"
             (apply str (map #(format "%02x" (bit-and % 255)) hash))))
  (let [docs (yaml/parse-string (:out (proc/shell {:out :string} "kustomize build argoproj/codex-drive-backup")) :load-all true)
        items (filter #(= label (get-in % [:metadata :name])) docs)
        pick (fn [kind] (first (filter #(= kind (:kind %)) items)))
        cm (pick "ConfigMap") policy (pick "NetworkPolicy")]
    (assert (= 2 (count items)))
    (assert (nil? (pick "Pod")))
    (assert (and (:immutable cm) (= code (:data cm))))
    (assert (= {:order 1 :selector (str "app == '" label "'") :types ["Ingress" "Egress"]
                :ingress [{:action "Deny"}] :egress [{:action "Deny"}]} (:spec policy)))
    (assert (= "-1" (get-in policy [:metadata :annotations :argocd.argoproj.io/sync-wave])))
    (assert (every? #(= "codex-drive-backup" (get-in % [:metadata :namespace])) items))))
(println "OK observer rehearsal")
