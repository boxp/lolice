;; BOXP-1582: 試験が /tmp に作る物を、試験の終わりに消す。
;; 引数と戻り値は babashka.fs の create-temp-dir / create-temp-file と同じ。
;; 合格・不合格 (System/exit)・例外・SIGTERM のどれで終わっても消す。終了コードは変えない。SIGKILL では消えない。
(ns test-temp
  (:require [babashka.fs :as fs]))

(def ^:private made (atom []))

(defn- clean! []
  (doseq [p @made]
    (try (fs/delete-tree p {:force true})
         (catch Exception e
           (binding [*out* *err*] (println "一時の物を消せない:" (str p) (str e)))))))

(.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable clean!))

(defn- keep! [p] (swap! made conj p) p)

(defn dir
  ([] (dir {}))
  ([opts] (keep! (fs/create-temp-dir opts))))

(defn file
  ([] (file {}))
  ([opts] (keep! (fs/create-temp-file opts))))
