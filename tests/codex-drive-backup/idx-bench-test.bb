#!/usr/bin/env bb
;; BOXP-1438 計測 Job のテスト。期待値は Obsidian Projects/codex-drive-backup/spec.md §5-3a の例から。
;; 前半は純関数、後半は台本どおりに答える偽の rclone（実 Drive ではない）。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json] '[clojure.string :as str])
(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok? (println "ok  " label) (do (swap! failures inc) (println "FAIL" label (or detail "")))))

(def script "argoproj/codex-drive-backup/bench/idx-bench.clj")
(load-file script)
(alias 'b 'idx-bench)

;; --- gd: で許す操作 ---
(doseq [a [["lsjson" "gd:"] ["lsjson" "gd:boxp1078-codex-longhorn"]
           ["lsjson" "gd:boxp1078-codex-longhorn/0123456789abcdefghijklmnop"]
           ["mkdir" "gd:boxp1438-bench"] ["rmdir" "gd:boxp1438-bench"]]]
  (check (str "allowed: " a) (b/gd-allowed? a)))
(doseq [a [["purge" "gd:boxp1438-bench"] ["purge" "gd:boxp1078-codex-longhorn"] ["rmdir" "gd:boxp1078-codex-longhorn"]
           ["rmdir" "gd:"] ["delete" "gd:"] ["mkdir" "gd:x"] ["lsjson" "gd:boxp1078-codex-restic"]
           ["lsjson" "gd:boxp1078-codex-longhorn/a/b"] ["lsjson" "gd:boxp1078-codex-longhorn/.."]
           ["lsjson" "-R" "gd:"] ["lsjson" "gd:" "-R"] ["rmdir" "gd:boxp1438-bench" "gd:"] ["copy" "/seg" "gd:boxp1438-bench"]
           ["rcat" "gd:boxp1078-codex-longhorn/x"] []]]
  (check (str "refused: " a) (not (b/gd-allowed? a)))
  (check (str "gd! throws: " a) (= "refused" (try (b/gd! a) (catch Exception e (:code (ex-data e)))))))

;; --- 01:00〜06:59 UTC は始めない ---
(doseq [[t ok] [["2026-12-26T00:59:59Z" true] ["2026-12-26T01:00:00Z" false] ["2026-12-26T06:59:59Z" false]
                ["2026-12-26T07:00:00Z" true] ["2026-12-26T15:00:00Z" true]]]
  (check (str "start at " t " -> " ok) (= ok (b/time-ok? (java.time.Instant/parse t)))))

;; --- 本番の一覧の数え方 ---
(let [n26 #(format "%026d" %) fs* (fn [names] (map (fn [n] {:Name n :Size 100 :IsDir false}) names))
      clean (fs* (map n26 (range 5)))]
  (check "clean" (= {:files 5 :dirs 0 :dup 0 :other_len 0 :bytes 500} (b/idx-summary clean)))
  (check "one duplicate" (= 1 (:dup (b/idx-summary (concat clean (fs* [(n26 0)]))))))
  (check "one 52-char name" (= 1 (:other_len (b/idx-summary (concat clean (fs* [(apply str (repeat 52 "a"))]))))))
  (check "folder inside idx" (= 1 (:dirs (b/idx-summary (concat clean [{:Name "d" :Size -1 :IsDir true}]))))))

;; --- 全体（偽の rclone） ---
(def stub "#!/bin/bash
echo \"$* gd=${RCLONE_CONFIG_GD_TYPE:-none} root=${RCLONE_CONFIG_GDB_ROOT_FOLDER_ID:-none}\" >> $STUB/calls
n26=0123456789abcdefghijklmnop
case \"$1 $2\" in
  'lsjson gd:') i=$(cat $STUB/i 2>/dev/null || echo 0); echo $((i+1)) > $STUB/i; cat $STUB/root$i 2>/dev/null || exit 1 ;;
  'lsjson gd:boxp1078-codex-longhorn') echo '[{\"Name\":\"dirA\",\"ID\":\"a\",\"IsDir\":true,\"Size\":-1}]' ;;
  'lsjson gd:boxp1078-codex-longhorn/dirA') echo \"[{\\\"Name\\\":\\\"$n26\\\",\\\"ID\\\":\\\"x\\\",\\\"IsDir\\\":false,\\\"Size\\\":100}]\" ;;
  'mkdir gd:boxp1438-bench'|'rmdir gd:boxp1438-bench'|'purge gdb:data') exit 0 ;;
  'obscure -') cat >/dev/null; echo OBS ;;
  *) exit 9 ;;
esac
")
(def prod {:Name "boxp1078-codex-longhorn" :ID "P" :IsDir true :Size -1})
(defn bench [id] {:Name "boxp1438-bench" :ID id :IsDir true :Size -1})
(defn run [roots & [env]]
  (let [d (str (fs/create-temp-dir)) r (str d "/rclone")]
    (spit r stub) (fs/set-posix-file-permissions r "rwxr-xr-x")
    (doseq [[i x] (map-indexed vector roots) :when x] (spit (str d "/root" i) (json/generate-string x)))
    (let [o (p/shell {:out :string :err :string :continue true
                      :extra-env (merge {"STUB" d "RCLONE" r "BENCH_TMP" d "BENCH_PACK" "argoproj/codex-drive-backup/bench/pack-s3-2204.clj"
                                         "BENCH_NOW" "2026-12-26T15:00:00Z" "BENCH_SETTLE_MS" "1" "BENCH_FILES" "3"
                                         "RCLONE_CONFIG_GD_TYPE" "drive" "RCLONE_CONFIG_GD_TOKEN" "SECRET-TOKEN"} env)}
                     "bb" script)
          calls (try (str/split-lines (slurp (str d "/calls"))) (catch Exception _ []))]
      (fs/delete-tree d)
      {:exit (:exit o) :out (:out o) :all (str (:out o) (:err o)) :calls calls})))
(defn has? [r re] (boolean (some #(re-find re %) (:calls r))))
(def writes #"^(mkdir|rmdir|purge|copy|rcd)")

(let [r (run [[prod (bench "OLD")]])]
  (check "existing bench folder: stop, nothing written or deleted"
         (and (pos? (:exit r)) (str/includes? (:out r) "\"exists\"") (not (has? r writes))) r))
(let [r (run [[prod {:Name "boxp1438-bench" :ID "F" :IsDir false :Size 1}]])]
  (check "existing bench file: stop" (and (pos? (:exit r)) (str/includes? (:out r) "\"exists\"") (not (has? r writes))) r))
(let [r (run [nil])]
  (check "root listing failed: stop" (and (pos? (:exit r)) (not (has? r writes))) r))
(let [r (run [[prod] [prod (bench "A") (bench "B")]])]
  (check "two folders after mkdir: stop, no write, no delete"
         (and (pos? (:exit r)) (str/includes? (:out r) "\"not_unique\"") (not (has? r #"^(rmdir|purge|copy|rcd)"))) r))
(let [r (run (concat [[prod]] (repeat 20 [prod])))]
  (check "never listed after mkdir: stop, no write, no delete"
         (and (pos? (:exit r)) (str/includes? (:out r) "\"not_seen\"") (not (has? r #"^(rmdir|purge|copy|rcd)"))) r))
(let [r (run [[prod]] {"BENCH_NOW" "2026-12-26T02:00:00Z"})]
  (check "daily window: stop before any call" (and (pos? (:exit r)) (empty? (:calls r))) r))
;; 書込（copy）が失敗する台本: 中身は ID を根にした設定で消し、空のフォルダを消す
(let [r (run [[prod] [prod (bench "NEW")] [prod (bench "NEW")] [prod]])]
  (check "failure in the middle: cleaned up, not ok"
         (and (pos? (:exit r)) (has? r #"^purge gdb:data .*root=NEW") (has? r #"^rmdir gd:boxp1438-bench")
              (str/includes? (:out r) "\"cleanup\":\"ok\"")) r)
  (check "gdb: calls never carry the gd: config"
         (every? #(str/includes? % "gd=none root=NEW") (filter #(re-find #" (gdb|gdbc):" %) (:calls r))) r)
  (check "gd: calls are the allowed ones only"
         (every? #(b/gd-allowed? (vec (take 2 (str/split % #" ")))) (filter #(re-find #" gd:" %) (:calls r))) r)
  (check "production listing reported" (str/includes? (:out r) "\"files\":1") r)
  (check "no token in the output" (not (str/includes? (:all r) "SECRET-TOKEN")) r))
(let [r (run [[prod] [prod (bench "NEW")] [prod (bench "OTHER")]])]
  (check "folder id changed before cleanup: folder kept"
         (and (pos? (:exit r)) (not (has? r #"^rmdir")) (str/includes? (:out r) "\"cleanup\":\"failed\"")) r))

(println (if (zero? @failures) "all passed" (str @failures " failed")))
(System/exit (min 1 @failures))
