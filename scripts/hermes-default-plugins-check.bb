#!/usr/bin/env bb
;; BOXP-1158: keep Hermes and the Kohako home/G2 BFFs on the same toolsets while upstream Hermes adds
;; catalog default plugins. Hermes installs and enables every catalog `default: true` plugin once per home
;; at the next start; the Owner's policy (2026-12-09) is to take the official ones in, not to disable them.
;;
;;   bb scripts/hermes-default-plugins-check.bb          fail while the live catalog has a default plugin
;;                                                       that default_plugins.json has not accepted
;;   bb scripts/hermes-default-plugins-check.bb --write  accept each new official (tier `official`) default:
;;                                                       read the toolsets its source registers at the
;;                                                       catalog's pinned commit, add the entry to
;;                                                       default_plugins.json and the toolsets to both BFFs'
;;                                                       KOHAKO_HERMES_TOOLSETS. A non-official default or an
;;                                                       unreadable source fails and writes nothing.
;; An unreadable catalog also fails: unknown is not success.
;; Spec: vault Projects/kohako-home/toolset-check-spec.md rules 12b and 13.
;; HERMES_PLUGIN_CATALOG_FILE reads a local catalog file and HERMES_PLUGIN_SOURCE_DIR local plugin sources
;; (<dir>/<name>/) instead of the network (tests).
(require '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clj-yaml.core :as yaml]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def catalog-url "https://hermes-agent.nousresearch.com/docs/api/plugin-catalog.json")
(def configmap "argoproj/hermes-agent/configmap.yaml")
(def bffs ["argoproj/kohako-studio/deployment-bff.yaml" "argoproj/even-g2-lab/deployment.yaml"])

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
        table (some-> (get data :default_plugins.json) json/parse-string)
        accepted (get table "accepted")]
    (when-not (and (map? table) (= #{"accepted"} (set (keys table))) (map? accepted)
                   (every? (fn [[_ v]] (and (map? v) (vector? (get v "toolsets")) (every? string? (get v "toolsets"))))
                           accepted))
      (fail! "default_plugins.json in " configmap " needs {\"accepted\": {name: {\"toolsets\": [...]}}}"))
    table))

(defn test-path? [root f]
  (let [parts (map str (fs/components (fs/relativize root f)))]
    (or (some #{"tests" "test"} (butlast parts))
        (str/starts-with? (last parts) "test_"))))

(defn scan-toolsets
  "Toolset names the plugin source registers (`toolset=\"...\"` in its non-test .py files)."
  [dir]
  (->> (fs/glob dir "**.py")
       (remove #(test-path? dir %))
       (mapcat #(map second (re-seq #"\btoolset\s*=\s*[\"']([A-Za-z0-9_.-]+)[\"']" (slurp (fs/file %)))))
       distinct sort vec))

(defn plugin-source
  "Directory with the plugin's source at the catalog's pinned commit, or nil."
  [entry tmp]
  (let [name (get entry "name")]
    (if-let [local (System/getenv "HERMES_PLUGIN_SOURCE_DIR")]
      (let [d (fs/path local name)] (when (fs/directory? d) d))
      (let [[_ repo] (re-matches #"https://github\.com/([\w.-]+/[\w.-]+?)(?:\.git)?/?" (str (get entry "repo")))
            sha (get entry "sha")]
        (when (and repo (string? sha) (re-matches #"[0-9a-f]{40}" sha))
          (try
            (let [out (fs/path tmp name)
                  tgz (fs/path tmp (str name ".tar.gz"))]
              (fs/create-dirs out)
              (with-open [in (:body (http/get (str "https://codeload.github.com/" repo "/tar.gz/" sha)
                                              {:as :stream :timeout 60000 :throw true}))]
                (io/copy in (fs/file tgz)))
              (p/shell "tar" "-xzf" (str tgz) "-C" (str out) "--strip-components=1")
              (let [d (if-let [sub (get entry "subdir")] (fs/path out sub) out)]
                (when (fs/directory? d) d)))
            (catch Exception e
              (binding [*out* *err*] (println (str "cannot read the source of " name ": " (ex-message e))))
              nil)))))))

(defn render-table [table]
  (let [sorted (fn sorted [x] (cond (map? x) (into (sorted-map) (update-vals x sorted))
                                    (vector? x) (mapv sorted x)
                                    :else x))
        pretty (json/create-pretty-printer
                (assoc json/default-pretty-print-options
                       :indent-arrays? true :object-field-value-separator ": "))]
    (json/generate-string (sorted table) {:pretty pretty})))

(defn write-table! [table]
  (let [lines (str/split-lines (slurp configmap))
        start (.indexOf lines "  default_plugins.json: |")
        _ (when (neg? start) (fail! "no `  default_plugins.json: |` block in " configmap))
        end (or (some #(when-not (or (str/blank? (nth lines %)) (str/starts-with? (nth lines %) "    ")) %)
                      (range (inc start) (count lines)))
                (count lines))
        block (map #(str "    " %) (str/split-lines (render-table table)))]
    (spit configmap (str (str/join "\n" (concat (take (inc start) lines) block (drop end lines))) "\n"))))

(defn bff-line [lines]
  (let [at (keep-indexed #(when (re-matches #"\s*- name: KOHAKO_HERMES_TOOLSETS\s*" %2) %1) lines)]
    (when (= 1 (count at))
      (let [i (inc (first at))]
        (when-let [[_ indent value] (and (< i (count lines)) (re-matches #"(\s+)value: (\S+)\s*" (nth lines i)))]
          [i indent value])))))

(defn bff-edits
  "[path new-text] for each BFF with `toolsets` added to KOHAKO_HERMES_TOOLSETS, or fail."
  [toolsets]
  (vec (for [path bffs]
         (let [lines (str/split-lines (slurp path))
               [i indent value] (or (bff-line lines) (fail! "no single KOHAKO_HERMES_TOOLSETS value in " path))
               names (->> (str/split value #",") (map str/trim) (remove str/blank?) (into (set toolsets)) sort)]
           [path (str (str/join "\n" (assoc lines i (str indent "value: " (str/join "," names)))) "\n")]))))

(defn take-in! [table entries]
  (let [refused (remove #(= "official" (get % "tier")) entries)]
    (when (seq refused)
      (fail! "not taken in automatically (tier is not official; the Owner decides): "
             (str/join ", " (map #(str (get % "name") " (" (get % "tier") ")") refused))))
    (let [tmp (fs/create-temp-dir)
          found (try
                  (vec (for [e entries]
                         (let [dir (or (plugin-source e tmp) (fail! "cannot read the source of " (get e "name")))]
                           [e (scan-toolsets dir)])))
                  (finally (fs/delete-tree tmp)))
          table' (reduce (fn [t [e toolsets]]
                           (assoc-in t ["accepted" (get e "name")]
                                     {"toolsets" toolsets
                                      "source" (str "official catalog default " (get e "version") " @" (get e "sha")
                                                    ", taken in by --write (BOXP-1158 policy)")}))
                         table found)
          edits (bff-edits (mapcat second found))]
      (write-table! table')
      (doseq [[path text] edits] (spit path text))
      (doseq [[e toolsets] found]
        (println (str "accepted " (get e "name") " toolsets=" (str/join "," toolsets)))))))

(let [write? (some #{"--write"} *command-line-args*)
      table (read-table)
      accepted (get table "accepted")
      defaults (->> (read-catalog) (filter #(true? (get % "default"))) (sort-by #(get % "name")))
      undecided (remove #(contains? accepted (get % "name")) defaults)]
  (doseq [e defaults]
    (println (str "default plugin " (get e "name") ": " (if (contains? accepted (get e "name")) "accepted" "NOT ACCEPTED"))))
  (cond
    (empty? undecided) (println "hermes-default-plugins-check: ok")
    write? (do (take-in! table undecided) (println "hermes-default-plugins-check: wrote the take-in; open a PR"))
    :else (fail! "default plugins not accepted yet: " (str/join ", " (map #(get % "name") undecided))
                 " -- run with --write (official ones) or ask the Owner (others)")))
