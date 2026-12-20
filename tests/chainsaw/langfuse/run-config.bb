#!/usr/bin/env bb
;; BOXP-1285: the committed YAML must equal the reviewed plan. Use --write to regenerate.
(require '[clj-yaml.core :as yaml] '[cheshire.core :as json] '[babashka.fs :as fs]
         '[babashka.process :as proc] '[clojure.string :as str])
(def plan (json/parse-string (:out (proc/shell {:out :string} "node" (str (System/getProperty "user.dir") "/scripts/incident/langfuse-manifests.mjs"))) true))
(def header "# BOXP-1285 の一時構成。docs/project_docs/BOXP-1285/run.json から生成する。直接編集しない:\n#   bb tests/chainsaw/langfuse/run-config.bb --write\n")
(def patch-name "boxp-1285-retention.yaml")
(defn path [ns] (str "argoproj/" ns "/boxp-1285.yaml"))
(defn docs [s] (vec (remove nil? (yaml/parse-string s :load-all true))))
(defn emit [items] (str header (str/join "---\n" (map #(yaml/generate-string % :dumper-options {:flow-style :block :split-lines false}) items))))
(defn build [dir] (docs (:out (proc/shell {:out :string} "kustomize" "build" (str dir)))))
(def files ; nil means the file and its kustomization entry must be gone
  (into {(str "argoproj/langfuse/" patch-name) (some-> (:patch plan) vector)}
        (map (fn [[ns items]] [(path (name ns)) (not-empty items)]) (:resources plan))))
(when (= ["--write"] *command-line-args*)
  (doseq [[file items] files]
    (if items (spit file (emit items)) (fs/delete-if-exists file))))
(doseq [[file items] files]
  (if items
    (assert (= items (docs (slurp file))) (str file " is out of date"))
    (assert (not (fs/exists? file)) (str file " must be removed"))))

(defn capture-added? [before after]
  (let [job #(get-in % [:spec :jobTemplate :spec :template :spec])
        main #(first (filter (comp #{"retention"} :name) (:containers (job %))))
        by-name #(into {} (map (juxt :name identity)) %)
        kept? (fn [k] (= (by-name (k (main before))) (select-keys (by-name (k (main after))) (map :name (k (main before))))))]
    (and (= ["retention" "api"] (map :name (:containers (job after))))
         (kept? :env) (kept? :volumeMounts) (= (:command (main before)) (:command (main after)))
         (every? (set (:volumes (job after))) (:volumes (job before)))
         (= (update-in before [:spec :jobTemplate :spec] dissoc :template)
            (update-in after [:spec :jobTemplate :spec] dissoc :template)))))
(defn retention [rendered] (first (filter #(= ["CronJob" "langfuse-retention"] [(:kind %) (get-in % [:metadata :name])]) rendered)))

(doseq [[ns items] (:resources plan) :let [ns (name ns)]]
  (let [rendered (build (str "argoproj/" ns))
        id (juxt :kind #(get-in % [:metadata :namespace]) #(get-in % [:metadata :name]))
        by-id (into {} (map (juxt id identity)) rendered)]
    (doseq [item items]
      (assert (= item (by-id (id item))) (str "kustomize changed " (id item))))
    (doseq [{:keys [kind metadata] :as item} rendered
            :when (and (str/includes? (str (:name metadata)) "1285") (not= "boxp-1285-observer-probe" (:name metadata)))]
      (assert (some #(= (id item) (id %)) items) (str "unplanned " kind " " (:name metadata))))
    (when (= ns "langfuse")
      (assert (= (boolean (:patch plan)) (str/includes? (pr-str (retention rendered)) "1285")) "the hourly audit does not match the plan")
      ;; Build the service capture's patch even while it is not deployed.
      (fs/with-temp-dir [dir {}]
        (fs/copy-tree "argoproj/langfuse" dir {:replace-existing true})
        (let [file (fs/file dir "kustomization.yaml")
              base (yaml/parse-string (slurp file))]
          (spit file (yaml/generate-string (dissoc base :patches)))
          (let [before (retention (build dir))]
            (spit (fs/file dir patch-name) (emit [(:sample plan)]))
            (spit file (yaml/generate-string (assoc base :patches [{:path patch-name}])))
            (assert (capture-added? before (retention (build dir))) "the capture patch replaces part of the hourly audit")))))))
(println "OK BOXP-1285 run configuration")
