#!/usr/bin/env bb
;; BOXP-800 のテスト用: 詰まった巡回の代わり。handoff は vault のロックを握ったまま長く寝る。
;; 他の命令は本物の CLI（FAKE_REAL_CLI）に渡す。呼ばれた命令を FAKE_CLI_LOG に 1 行ずつ足す。
(require '[babashka.process :as p] '[babashka.fs :as fs])
(let [[cmd & _] *command-line-args*
      vault (second (drop-while #(not= "--vault" %) *command-line-args*))]
  (spit (System/getenv "FAKE_CLI_LOG") (str cmd "\n") :append true)
  (if (= cmd "handoff")
    (let [ch (java.nio.channels.FileChannel/open
              (fs/path vault "Incidents" ".incident.lock")
              (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE]))]
      (.lock ch)
      (Thread/sleep 60000))
    (System/exit (:exit (apply p/shell {:continue true} "bb" (System/getenv "FAKE_REAL_CLI") *command-line-args*)))))
