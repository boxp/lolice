#!/usr/bin/env bb
;; BOXP-1528: 退避した 13 巻の隔離復元（手順 1）の静的テスト。期待値は Obsidian Projects/codex-drive-backup/spec.md §7-7b の表と §7-4b の表から取る。
;; 復元の volume を片付ける時に、このファイルも外す。
;; 使い方: bb tests/longhorn/restore-1528-test.bb
(require '[clj-yaml.core :as yaml] '[clojure.java.io :as io] '[clojure.string :as str])
(def root (-> *file* io/file .getCanonicalFile .getParentFile .getParentFile .getParentFile))
(defn docs [rel] (remove nil? (yaml/parse-stream (io/reader (io/file root rel)) :load-all true)))
(def failures (atom 0))
(defn check [label ok] (println (if ok "ok  " "FAIL") label) (when-not ok (swap! failures inc)))

;; 名前 → [元の volume、GiB]
(def expected
  {"studio-data" ["pvc-2c18da1d-1286-4a8e-ad21-d5a5e9833efb" 1] "studio-tts" ["pvc-cad21c5b-f44a-41e6-b7a2-3add70976c11" 2]
   "studio-drama3" ["pvc-501f1d95-11fa-4577-91a7-938438e8dce9" 30] "langfuse-clickhouse" ["pvc-4724f3ae-1c78-4cd7-806e-f8e1557bded7" 20]
   "langfuse-minio" ["pvc-73aa4c95-7b31-4fde-93cb-22703789c09a" 10] "langfuse-postgres" ["pvc-dba0ceae-dc34-4ff8-924f-fbd2fc24c8f6" 5]
   "lean-reading" ["pvc-5e51bbaf-d629-426c-9d9e-3d7aa7d2a7ce" 20] "grafana" ["pvc-9d4507a5-ad0f-47d4-9317-87b8a0c489f9" 10]
   "dora-metrics" ["pvc-719a3b26-76e3-481f-ad2b-4e17ee448f44" 2] "palserver" ["palserver-saved-claim-v2" 1]
   "palserver-2" ["palserver-2-saved-claim" 1] "vrchat-home" ["pvc-691e8d99-f8a0-4051-8411-d42be1cd3efa" 20]
   "vrchat-project" ["pvc-32886c16-e1b2-4db1-a6bb-1ded3ff96f23" 100]})
(let [target "argoproj/codex-drive-backup/target/" file "daily-1000/restore-1528.yaml"
      vols (docs (str target file)) short #(str/replace (get-in % [:metadata :name]) "-drive-verify-1528" "")]
  (check "13 巻を、別名の volume へ 1 つずつ戻す" (= (sort (map #(str % "-drive-verify-1528") (keys expected))) (sort (map #(get-in % [:metadata :name]) vols))))
  (check "kustomization に載っている" (contains? (set (:resources (first (docs (str target "kustomization.yaml"))))) file))
  (doseq [v vols :let [[src gib] (expected (short v)) s (:spec v)]]
    (check (str (short v) ": 元の巻の Drive の世代から、同じ大きさで、副本 1・usb-ssd に戻す")
           (and (= ["longhorn.io/v1beta2" "Volume" "longhorn-system"] [(:apiVersion v) (:kind v) (get-in v [:metadata :namespace])])
                (= {:backupTargetName "codex-drive" :size (str (* gib 1073741824)) :numberOfReplicas 1 :diskSelector ["usb-ssd"] :frontend "blockdev" :accessMode "rwo" :dataEngine "v1"}
                   (update (into {} (dissoc s :fromBackup)) :diskSelector vec))
                (some? (re-matches (re-pattern (str "s3://codex@us-east-1/\\?backup=backup-[0-9a-f]{16}&volume=" (java.util.regex.Pattern/quote (str src)))) (str (:fromBackup s))))))
    (check (str (short v) ": 定期 job を付けず、外せば Argo CD が消す") (and (nil? (get-in v [:metadata :labels])) (nil? (get-in v [:metadata :annotations])))))
  (check "drama3 は 1 回だけの backup の世代から戻す"
         (str/includes? (str (get-in (first (filter #(= "studio-drama3" (short %)) vols)) [:spec :fromBackup])) "backup=backup-1528d32026122901&"))
  ;; 元の巻の名前は必ず違うので、URL 全体ではなく世代の名前だけで比べる
  (check "世代はどれも別の物" (and (seq vols) (apply distinct? (map #(second (re-find #"backup=([^&]+)" (str (get-in % [:spec :fromBackup])))) vols)))))
(println (if (zero? @failures) "all passed" (str @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
