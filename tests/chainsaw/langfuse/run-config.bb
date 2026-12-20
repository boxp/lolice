#!/usr/bin/env bb
;; BOXP-1285: the committed YAML must equal the reviewed plan. Use --write to regenerate.
(require '[clj-yaml.core :as yaml] '[cheshire.core :as json] '[babashka.process :as proc] '[clojure.string :as str])
(def plan (json/parse-string (:out (proc/shell {:out :string} "node" (str (System/getProperty "user.dir") "/scripts/incident/langfuse-manifests.mjs"))) true))
(def header "# BOXP-1285 の一時構成。docs/project_docs/BOXP-1285/run.json から生成する。直接編集しない:\n#   bb tests/chainsaw/langfuse/run-config.bb --write\n")
(defn path [ns] (str "argoproj/" ns "/boxp-1285.yaml"))
(defn docs [s] (vec (remove nil? (yaml/parse-string s :load-all true))))
(when (= ["--write"] *command-line-args*)
  (doseq [[ns items] plan]
    (spit (path (name ns))
          (str header (str/join "---\n" (map #(yaml/generate-string % :dumper-options {:flow-style :block :split-lines false}) items))))))
(doseq [[ns items] plan :let [ns (name ns)]]
  (assert (= items (docs (slurp (path ns)))) (str (path ns) " is out of date"))
  (let [rendered (docs (:out (proc/shell {:out :string} (str "kustomize build argoproj/" ns))))
        id (juxt :kind #(get-in % [:metadata :namespace]) #(get-in % [:metadata :name]))
        by-id (into {} (map (juxt id identity)) rendered)]
    (doseq [item items]
      (assert (= item (by-id (id item))) (str "kustomize changed " (id item))))
    (doseq [{:keys [kind metadata] :as item} rendered
            :when (and (str/includes? (str (:name metadata)) "1285") (not= "boxp-1285-observer-probe" (:name metadata)))]
      (assert (some #(= (id item) (id %)) items) (str "unplanned " kind " " (:name metadata))))))
(println "OK BOXP-1285 run configuration")
