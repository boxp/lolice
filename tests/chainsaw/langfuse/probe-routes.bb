#!/usr/bin/env bb
;; 予行撤去後の静的検査。実クラスタのprune結果は別途照合する。
(require '[babashka.process :as proc] '[clojure.string :as str])
(doseq [ns-name ["langfuse" "codex-drive-backup"]]
  (let [render (:out (proc/shell {:out :string} "kustomize" "build" (str "argoproj/" ns-name)))]
    (assert (not (str/blank? render)) (str ns-name " のrenderが空"))
    (assert (not (str/includes? render "boxp-1285-probe-"))
            (str ns-name " に予行用の資源または参照が残存"))))
(println "OK 両namespaceのrenderに予行用の資源・参照なし")
