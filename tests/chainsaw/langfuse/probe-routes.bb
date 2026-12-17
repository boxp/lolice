#!/usr/bin/env bb
;; BOXP-1285 先行同期に限った検査。Pod を追加する段階で別途検査する。
(require '[babashka.process :as proc] '[clj-yaml.core :as yaml] '[clojure.string :as str])
(def src "langfuse")
(def admin "codex-drive-backup")
(def prefix "boxp-1285-probe-")
(def roles {"capture" src "manager" admin "transfer" admin "restore" admin "store" admin})
(def edges [["capture" "manager" 8443] ["manager" "transfer" 8444]
            ["manager" "restore" 8445] ["transfer" "store" 8446]])
(defn peer [role]
  {:namespaceSelector (str "kubernetes.io/metadata.name == '" (roles role) "'")
   :selector (str "app == '" prefix role "'")})
(defn resource [kind role spec]
  {:kind kind :apiVersion (if (= kind "Service") "v1" "projectcalico.org/v3")
   :metadata {:namespace (roles role) :name (str prefix role)} :spec spec})
(defn policy [role]
  (resource "NetworkPolicy" role
    {:selector (:selector (peer role)) :order 10 :types ["Ingress" "Egress"]
     :ingress (concat (for [[a b p] edges :when (= b role)]
                        {:action "Allow" :protocol "TCP" :source (peer a) :destination {:ports [p]}})
                      [{:action "Deny"}])
     :egress (concat (for [[a b p] edges :when (= a role)]
                       {:action "Allow" :protocol "TCP" :destination (assoc (peer b) :ports [p])})
                     [{:action "Deny"}])}))
(defn service [[_ role port]]
  (resource "Service" role {:type "ClusterIP" :selector {:app (str prefix role)}
                            :ports [{:protocol "TCP" :port port :targetPort port}]}))
(defn render [ns-name]
  (yaml/parse-string (:out (proc/shell {:out :string} "kustomize" "build" (str "argoproj/" ns-name)))
                     :load-all true))
(def resources (mapcat render [src admin]))
(defn probe? [doc] (str/starts-with? (get-in doc [:metadata :name]) prefix))
(def actual (filter probe? resources))
(println "既存資源" (count (remove probe? resources)) (hash (vec (remove probe? resources))))
(assert (= 9 (count actual)) (str "試験資源数 " (count actual)))
(doseq [expected (concat (map policy (keys roles)) (map service edges))]
  (assert (some #{expected} actual) (select-keys expected [:kind :metadata])))
(println "OK Calico 5 / ClusterIP 4 / TCP 4経路")
