#!/usr/bin/env bb
(require '[babashka.process :as proc] '[clojure.string :as str])
(let [render (:out (proc/shell {:out :string} "kustomize build argoproj/codex-drive-backup"))]
  (assert (not (str/blank? render)))
  (assert (not (str/includes? render "boxp-1285-observer-probe")) "観測予行の資源または参照が残存"))
(println "OK observer rehearsal removed")
