#!/usr/bin/env bb
;; BOXP-1158: fail while the upstream Hermes plugin catalog marks a plugin `default: true` that the
;; managed table (configmap hermes-agent-config, default_plugins.json) has not decided. Hermes installs
;; and enables such a plugin once per home at the next start, so an undecided one can add toolsets the
;; Kohako BFFs do not expect (2026-12-08: hermes-mobile-app-connector -> mobile_device).
;; An unreadable catalog also fails: unknown is not success.
;; Spec: vault Projects/kohako-home/toolset-check-spec.md rule 12b.
;; HERMES_PLUGIN_CATALOG_FILE reads a local file instead of the live catalog (tests).
(require '[babashka.http-client :as http]
         '[cheshire.core :as json]
         '[clj-yaml.core :as yaml])

(def catalog-url "https://hermes-agent.nousresearch.com/docs/api/plugin-catalog.json")
(def configmap "argoproj/hermes-agent/configmap.yaml")

(defn fail! [& msg]
  (binding [*out* *err*] (println (apply str "hermes-default-plugins-check: " msg)))
  (System/exit 1))

(defn read-catalog []
  (let [file (System/getenv "HERMES_PLUGIN_CATALOG_FILE")
        body (try
               (if file
                 (slurp file)
                 (:body (http/get catalog-url {:timeout 30000 :throw true})))
               (catch Exception e (fail! "cannot read the plugin catalog: " (ex-message e))))
        doc (try (json/parse-string body) (catch Exception _ nil))
        entries (when (map? doc) (get doc "entries"))]
    (when-not (and (sequential? entries) (seq entries) (every? map? entries))
      (fail! "the plugin catalog has no readable entries list"))
    entries))

(defn read-table []
  (let [data (-> (slurp configmap) yaml/parse-string :data)
        table (some-> (get data :default_plugins.json) json/parse-string)]
    (when-not (and (map? (get table "disabled")) (map? (get table "accepted")))
      (fail! "default_plugins.json in " configmap " needs disabled and accepted maps"))
    table))

(let [table (read-table)
      decided (into (set (keys (get table "disabled"))) (keys (get table "accepted")))
      both (filter (set (keys (get table "accepted"))) (keys (get table "disabled")))
      defaults (->> (read-catalog) (filter #(true? (get % "default"))) (map #(get % "name")) sort)
      undecided (remove decided defaults)]
  (when (seq both)
    (fail! "both disabled and accepted: " (str/join ", " both)))
  (doseq [n defaults]
    (println (str "default plugin " n ": " (if (decided n) (if (contains? (get table "disabled") n) "disabled" "accepted") "UNDECIDED"))))
  (when (seq undecided)
    (fail! "undecided default plugins: " (str/join ", " undecided)
           " -- add each to default_plugins.json (disabled, or accepted with the Owner's approval)"))
  (println "hermes-default-plugins-check: ok"))
