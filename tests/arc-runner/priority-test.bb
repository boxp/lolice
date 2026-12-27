#!/usr/bin/env bb
;; BOXP-1458: CI runner は他の Pod を押し出さない（Obsidian Projects/codex-drive-backup/spec.md §5-3）。
;; 期待値は仕様から。宣言だけを見る（scheduler の動きは PR 本文の実物での比較）。
(require '[babashka.fs :as fs] '[clj-yaml.core :as yaml])

(def failures (atom 0))
(defn check [label ok?]
  (println (if ok? "ok  " "FAIL") label)
  (when-not ok? (swap! failures inc)))

(def classes
  (into {} (for [d (yaml/parse-string (slurp "argoproj/gpu-workload-priority/priorityclass.yaml") :load-all true)]
             [(get-in d [:metadata :name]) d])))
(def ci (get classes "ci-runner"))
(check "ci-runner: 優先度 0（実行中の CI が普通の Pod に押し出されない）" (= 0 (:value ci)))
(check "ci-runner: 押し出す側にならない" (= "Never" (:preemptionPolicy ci)))
(check "ci-runner: 既定にしない" (not (:globalDefault ci)))

(def values (sort (map str (fs/glob "argoproj/actions-runner-controller" "runner-scale-set-*/helm/values.yaml"))))
(check "runner scale set が見つかる" (seq values))
(doseq [f values]
  (check (str f ": ci-runner を使う")
         (= "ci-runner" (get-in (yaml/parse-string (slurp f)) [:template :spec :priorityClassName]))))

(when (pos? @failures) (System/exit 1))
