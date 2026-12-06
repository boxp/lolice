#!/usr/bin/env bb
;; BOXP-1078: 本番 Drive バックアップ Job（argoproj/codex-workspace/drive-backup/drive-backup.sh）と
;; そのマニフェストのテスト。期待値は Obsidian Projects/codex-drive-backup/spec.md §3（3-1 置き場所・権限、
;; 3-4 読む側の順序と止まる条件・例、3-6 隔離復元照合・例）から書いている。
;; 案H（CD-06）: 読む側は PVC 専用鍵で中継（rest:）にだけ書き、Drive・rclone・init には触れない。
;; restic は呼び出しを記録するスタブで、実 Drive・実 restic の挙動ではない。時刻は NOW_EPOCH で与える
;; （打ち切りだけは実時間の timeout で確かめる）。並行実行は対象外。
(require '[clojure.string :as str] '[babashka.process :as p] '[babashka.fs :as fs] '[clj-yaml.core :as yaml])

(def script (str (fs/absolutize "argoproj/codex-workspace/drive-backup/drive-backup.sh")))
(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok? (println "ok  " label)
      (do (swap! failures inc) (println "FAIL" label (or detail "")))))

(def day 1796515200) ;; 2026-12-06T00:00:00Z
(defn at [h m] (+ day (* h 3600) (* m 60)))

(def stub-restic
  "#!/bin/sh
echo \"restic $*\" >> \"$STUB_LOG\"
for a in \"$@\"; do
  case \"$a\" in
    cat)
      n=$(cat \"$STUB_LOG.cat\" 2>/dev/null || echo 0); n=$((n + 1)); echo \"$n\" > \"$STUB_LOG.cat\"
      [ \"$n\" -le \"${STUB_CAT_FAIL_N:-0}\" ] && exit 10
      exit ${STUB_CAT_RC:-0} ;;
    init) exit ${STUB_INIT_RC:-0} ;;
    check) exit ${STUB_CHECK_RC:-0} ;;
    forget) exit 0 ;;
    backup)
      echo '{\"message_type\":\"status\",\"percent_done\":0.5}'
      echo '{\"message_type\":\"error\",\"error\":{\"message\":\"permission denied\"},\"during\":\"archival\",\"item\":\"/data/very-private-name\"}'
      [ -n \"${STUB_BACKUP_SLEEP:-}\" ] && sleep \"$STUB_BACKUP_SLEEP\"
      echo '{\"message_type\":\"summary\",\"files_new\":3,\"files_changed\":1,\"files_unmodified\":2,\"data_added\":1234,\"total_files_processed\":6,\"total_bytes_processed\":5678,\"snapshot_id\":\"abcd\"}'
      exit ${STUB_BACKUP_RC:-0} ;;
    restore)
      t=''; prev=''
      for b in \"$@\"; do [ \"$prev\" = --target ] && t=\"$b\"; prev=\"$b\"; done
      [ -n \"${STUB_SNAPSHOT:-}\" ] && mkdir -p \"$t\" && cp -a \"$STUB_SNAPSHOT/.\" \"$t/\"
      exit ${STUB_RESTORE_RC:-0} ;;
  esac
done
exit 0
")

(def stub-rclone
  "#!/bin/sh
echo \"rclone $*\" >> \"$STUB_LOG\"
case \"$1\" in
  about) [ \"${STUB_ABOUT_RC:-0}\" = 0 ] || exit \"$STUB_ABOUT_RC\"; echo \"${STUB_ABOUT:-{\\\"total\\\":5000000000000,\\\"used\\\":480000000000,\\\"free\\\":4520000000000\\}}\" ;;
  lsjson) if [ -n \"${STUB_FOLDER:-}\" ]; then echo '[{\"Name\":\"boxp1078-codex-restic\",\"IsDir\":true}]'; else echo '[{\"Name\":\"other\",\"IsDir\":true}]'; fi ;;
  size) [ \"${STUB_SIZE_RC:-0}\" = 0 ] || exit \"$STUB_SIZE_RC\"; echo \"{\\\"count\\\":10,\\\"bytes\\\":${STUB_SIZE:-1000}}\" ;;
esac
")

(defn setup []
  (let [d (fs/create-temp-dir {:prefix "drive-backup-test"})
        bin (fs/path d "bin")]
    (fs/create-dirs bin)
    (spit (str (fs/path bin "restic")) stub-restic)
    (spit (str (fs/path bin "rclone")) stub-rclone)
    (doseq [f ["restic" "rclone"]] (fs/set-posix-file-permissions (fs/path bin f) "rwxr-xr-x"))
    (fs/create-dirs (fs/path d "data"))
    (fs/create-dirs (fs/path d "tmp"))
    {:dir (str d) :bin (str bin) :log (str (fs/path d "calls.log"))}))

(defn run [{:keys [dir bin log]} env]
  (let [r (p/shell {:out :string :err :string :continue true
                    :extra-env (merge {"PATH" (str bin ":" (System/getenv "PATH"))
                                       "STUB_LOG" log
                                       "DATA" (str dir "/data")
                                       "TMPDIR" (str dir "/tmp")
                                       "RESTORE_DIR" (str dir "/restore")
                                       "RCLONE" (str bin "/rclone")
                                       "RESTIC_PASSWORD" "PW-SECRET-123"
                                       "RCLONE_CONFIG_GD_TOKEN" "{\"refresh_token\":\"TOKEN-SECRET-456\"}"
                                       "RCLONE_CONFIG_GD_CLIENT_SECRET" "CLIENT-SECRET-789"}
                                      env)}
                   "sh" script)]
    (assoc r :calls (if (fs/exists? log) (str/split-lines (slurp log)) []))))

(defn calls-of [r prog] (filter #(str/starts-with? % (str prog " ")) (:calls r)))
(defn restic-sub? [r sub] (some #(re-find (re-pattern (str "\\s" sub "(\\s|$)")) %) (calls-of r "restic")))
(defn logged? [r code] (str/includes? (:out r) (str "\"code\":\"" code "\"")))
(defn no-secret? [r]
  (let [all (str (:out r) (:err r))]
    (not-any? #(str/includes? all %) ["PW-SECRET-123" "TOKEN-SECRET-456" "CLIENT-SECRET-789" "very-private-name"])))

(def repo "rest:http://relay.codex-drive-backup.svc.cluster.local:8080/codex-workspace/")
(defn run-b [e env] (run e (merge {"RESTIC_REPOSITORY" repo "RESTIC_REST_USERNAME" "codex-workspace"
                                   "RESTIC_REST_PASSWORD" "RELAY-SECRET-999" "WAIT_TRIES" "3" "WAIT_SECS" "0"} env)))
(defn no-secret-b? [r] (and (no-secret? r) (not (str/includes? (str (:out r) (:err r)) "RELAY-SECRET-999"))))

;; ---------------------------------------------------------------- §3-4 時間帯
(let [e (setup) r (run e {"NOW_EPOCH" (str (at 22 0))})]
  (check "22:00 UTC 起動 -> exit 10 outside_window" (= 10 (:exit r)) r)
  (check "22:00 UTC 起動 -> restic を呼ばない（中継未接触）" (empty? (:calls r)) (:calls r))
  (check "22:00 UTC 起動 -> outside_window をログ" (logged? r "outside_window")))
(let [e (setup) r (run e {"NOW_EPOCH" (str (at 4 59))})]
  (check "04:59 UTC 起動 -> exit 10（S3 日次の時間帯）" (= 10 (:exit r)) r))
(let [e (setup) r (run e {"NOW_EPOCH" (str (at 21 0))})]
  (check "21:00 UTC 起動 -> exit 10（開始は 20:59 まで）" (= 10 (:exit r)) r))
(let [e (setup) r (run-b e {"NOW_EPOCH" (str (at 5 0))})]
  (check "05:00 UTC 起動 -> 進む（exit 0）" (= 0 (:exit r)) r))

;; ---------------------------------------------------------------- §3-4 リポジトリ待ち・backup（案H: rclone・init なし）
(let [e (setup) r (run-b e {"NOW_EPOCH" (str (at 7 0))})
      rs (vec (calls-of r "restic"))
      cat-i (first (keep-indexed #(when (re-find #"\scat config" %2) %1) rs))
      backup-i (first (keep-indexed #(when (re-find #"\sbackup(\s|$)" %2) %1) rs))
      backup (when backup-i (rs backup-i))]
  (check "読む側: exit 0" (= 0 (:exit r)) r)
  (check "読む側: rclone を一切呼ばない（Drive 認証を持たない）" (empty? (calls-of r "rclone")) (:calls r))
  (check "読む側: init を呼ばない（本人鍵で読めないリポジトリを作らない）" (not (restic-sub? r "init")) rs)
  (check "読む側: cat config で開けることを確かめてから backup" (and cat-i backup-i (< cat-i backup-i)) rs)
  (check "読む側: rclone バックエンドを使わない（-o rclone.* なし）" (not-any? #(str/includes? % "rclone") rs) rs)
  (check "backup: 対象 DATA・--one-file-system・--exclude-caches・--host codex-workspace"
         (and backup (str/includes? backup "--one-file-system") (str/includes? backup "--exclude-caches")
              (str/includes? backup "--host codex-workspace") (str/ends-with? (str/trim backup) "/data")) backup)
  (check "backup: .cache を除外" (and backup (re-find #"--exclude \S*/data/\.cache" backup)) backup)
  (check "読む側: forget/prune を呼ばない" (not (restic-sub? r "forget")) rs)
  (check "summary の件数だけ記録" (and (logged? r "done") (str/includes? (:out r) "\"data_added\":1234")) (:out r))
  (check "ログに鍵・中継パスワード・ファイル名が出ない" (no-secret-b? r) (str (:out r) (:err r))))
(let [e (setup) r (run-b e {"NOW_EPOCH" (str (at 7 0)) "STUB_CAT_FAIL_N" "2"})]
  (check "準備前（2 回開けない）-> 待って 3 回目で backup・exit 0"
         (and (= 0 (:exit r)) (= 3 (count (filter #(re-find #"\scat config" %) (calls-of r "restic"))))
              (restic-sub? r "backup")) (:calls r)))
(let [e (setup) r (run-b e {"NOW_EPOCH" (str (at 7 0)) "STUB_CAT_RC" "10"})]
  (check "待っても開けない -> exit 23 repo_unavailable・init/backup なし"
         (and (= 23 (:exit r)) (logged? r "repo_unavailable")
              (not (restic-sub? r "init")) (not (restic-sub? r "backup"))
              (= 3 (count (filter #(re-find #"\scat config" %) (calls-of r "restic"))))) r))
(let [e (setup) r (run-b e {"NOW_EPOCH" (str (at 7 0)) "RESTIC_REPOSITORY" ""})]
  (check "リポジトリ未設定 -> exit 23・restic なし" (and (= 23 (:exit r)) (empty? (:calls r))) r))
(let [e (setup) r (run-b e {"NOW_EPOCH" (str (at 7 0)) "STUB_BACKUP_RC" "3"})]
  (check "restic exit 3 -> exit 0 partial・読めない件数 1" (and (= 0 (:exit r)) (logged? r "partial")
                                                         (str/includes? (:out r) "\"errors\":1")) r)
  (check "partial でもファイル名を出さない" (no-secret-b? r)))
(let [e (setup) r (run-b e {"NOW_EPOCH" (str (at 7 0)) "STUB_BACKUP_RC" "1"})]
  (check "restic exit 1（中継の追い出し等）-> exit 31 backup_failed" (and (= 31 (:exit r)) (logged? r "backup_failed")) r))
;; 打ち切り: 20:59:58 開始・打ち切り 21:00（DEADLINE_H=21 で短縮）・backup が 10 秒かかる -> exit 30
(let [e (setup) t0 (System/currentTimeMillis)
      r (run-b e {"NOW_EPOCH" (str (+ (at 20 59) 58)) "DEADLINE_H" "21" "STUB_BACKUP_SLEEP" "10"})]
  (check "打ち切り時刻到達 -> exit 30 deadline" (and (= 30 (:exit r)) (logged? r "deadline")) r)
  (check "打ち切りは時刻どおり（10 秒待たない）" (< (- (System/currentTimeMillis) t0) 8000)))

;; ---------------------------------------------------------------- §3-6b 本体に譲る（PRESENCE_HOST）
;; getent スタブ: STUB_PRESENCE の空白区切り列を呼び出しごとに 1 つ読む（1=引ける・0=引けない、尽きたら最後の値）。
(def stub-getent
  "#!/bin/sh
echo \"getent $*\" >> \"$STUB_LOG\"
n=$(cat \"$STUB_LOG.getent\" 2>/dev/null || echo 0); n=$((n + 1)); echo \"$n\" > \"$STUB_LOG.getent\"
set -- ${STUB_PRESENCE:-1}
v=1; i=0
for x in \"$@\"; do i=$((i + 1)); v=$x; [ \"$i\" -ge \"$n\" ] && break; done
[ \"$v\" = 1 ] && { echo '10.0.0.5 codex-workspace-presence'; exit 0; }
exit 2
")
(defn setup-p []
  (let [e (setup)]
    (spit (str (fs/path (:bin e) "getent")) stub-getent)
    (fs/set-posix-file-permissions (fs/path (:bin e) "getent") "rwxr-xr-x")
    e))
(def presence "codex-workspace-presence.codex-workspace.svc.cluster.local")
(let [e (setup-p) r (run-b e {"NOW_EPOCH" (str (at 6 0)) "PRESENCE_HOST" presence "STUB_PRESENCE" "0"})]
  (check "譲る: 開始時に本体が見えない -> exit 32 yielded（not_present）" (and (= 32 (:exit r)) (logged? r "yielded")
                                                                       (str/includes? (:out r) "not_present")) r)
  (check "譲る: 開始時に見えなければ restic を呼ばない" (empty? (calls-of r "restic")) (:calls r))
  (check "譲る: getent hosts で PRESENCE_HOST を引く" (some #(= (str "getent hosts " presence) %) (calls-of r "getent")) (:calls r)))
(let [e (setup-p) t0 (System/currentTimeMillis)
      r (run-b e {"NOW_EPOCH" (str (at 6 0)) "PRESENCE_HOST" presence "PRESENCE_SECS" "1" "PRESENCE_MISSES" "3"
                  "STUB_PRESENCE" "1 1 0 0 0" "STUB_BACKUP_SLEEP" "30"})]
  (check "譲る: 送信中に 3 回続けて見えない -> restic を止め exit 32 backup yielded" (and (= 32 (:exit r)) (str/includes? (:out r) "\"op\":\"backup\",\"code\":\"yielded\"")) r)
  (check "譲る: 送信の終わり（30 秒）を待たずに止める" (< (- (System/currentTimeMillis) t0) 15000))
  (check "譲る: done を記録しない" (not (logged? r "done")) (:out r))
  (check "譲る: ログに鍵・ファイル名が出ない" (no-secret-b? r) (str (:out r) (:err r))))
(let [e (setup-p)
      r (run-b e {"NOW_EPOCH" (str (at 6 0)) "PRESENCE_HOST" presence "PRESENCE_SECS" "1" "PRESENCE_MISSES" "3"
                  "STUB_PRESENCE" "1 1 0 0 1 0 0 1" "STUB_BACKUP_SLEEP" "7"})]
  (check "譲る: 不在が 3 回続かなければ止めない（間に 1 回見えれば数え直す）-> exit 0 done"
         (and (= 0 (:exit r)) (logged? r "done") (not (logged? r "yielded"))) r))
;; lolice#1762 再レビュー P0: リポジトリ待ちの間も見張る・送信直前にもう一度確かめる・既定間隔 10 秒
(let [e (setup-p) t0 (System/currentTimeMillis)
      r (run-b e {"NOW_EPOCH" (str (at 6 0)) "PRESENCE_HOST" presence "PRESENCE_SECS" "1" "PRESENCE_MISSES" "3"
                  "STUB_CAT_RC" "10" "WAIT_TRIES" "100" "WAIT_SECS" "1" "STUB_PRESENCE" "1 0 0 0"})]
  (check "譲る: リポジトリ待ちの間に 3 回続けて見えない -> exit 32 yield yielded（phase repo_wait）"
         (and (= 32 (:exit r)) (str/includes? (:out r) "\"op\":\"yield\",\"code\":\"yielded\"")
              (str/includes? (:out r) "repo_wait")) r)
  (check "譲る: 待ちの途中で止める（100 回待ち切らない）" (< (- (System/currentTimeMillis) t0) 15000))
  (check "譲る: 待ち中に譲れば backup を呼ばない・repo_unavailable を記録しない"
         (and (not (restic-sub? r "backup")) (not (logged? r "repo_unavailable"))) r))
(let [e (setup-p) t0 (System/currentTimeMillis)
      r (run-b e {"NOW_EPOCH" (str (at 6 0)) "PRESENCE_HOST" presence "PRESENCE_SECS" "100"
                  "STUB_PRESENCE" "1 0"})]
  (check "譲る: リポジトリが開けた直後の確認で見えない -> backup を始めず exit 32"
         (and (= 32 (:exit r)) (logged? r "yielded") (logged? r "ready") (not (restic-sub? r "backup"))) r)
  (check "譲る: 見張りの待機（100 秒）が終了を遅らせない" (< (- (System/currentTimeMillis) t0) 10000)))
(check "譲る: 見張りの既定間隔は 10 秒・3 回（約 30 秒で譲る）"
       (and (str/includes? (slurp script) "PRESENCE_SECS=${PRESENCE_SECS:-10}")
            (str/includes? (slurp script) "PRESENCE_MISSES=${PRESENCE_MISSES:-3}")))
(let [e (setup-p) r (run-b e {"NOW_EPOCH" (str (at 6 0)) "STUB_PRESENCE" "0"})]
  (check "譲る: PRESENCE_HOST が空（run-1・verify-1）なら確認しない -> exit 0・getent なし"
         (and (= 0 (:exit r)) (empty? (calls-of r "getent"))) r))

;; ---------------------------------------------------------------- §3-6 照合
(defn verify-setup [mutate]
  (let [e (setup)
        live (fs/path (:dir e) "data" "Documents/obsidian-headless/BOXP/Projects")
        snap-root (fs/path (:dir e) "snap")
        snap (fs/path snap-root "data" "Documents/obsidian-headless/BOXP/Projects")]
    (fs/create-dirs live) (fs/create-dirs snap)
    (doseq [[n body] [["a.md" "alpha"] ["b.md" "bravo"] ["c.md" "charlie"]]]
      (spit (str (fs/path live n)) body)
      (fs/copy (fs/path live n) (fs/path snap n) {:copy-attributes true}))
    ;; 照合サブツリー外（本番側にだけある）
    (spit (str (fs/path (:dir e) "data" "outside.txt")) "x")
    (mutate {:live live :snap snap})
    (assoc e :snap-root (str snap-root)
           :rewrite-snap? true)))
(defn verify [e env]
  (run-b e (merge {"MODE" "verify" "NOW_EPOCH" (str (at 7 0)) "DATA" (str (:dir e) "/data")
                 "STUB_SNAPSHOT" (:snap-root e)} env)))

(let [e (verify-setup (fn [_])) r (verify e {})]
  (check "照合: 全件一致 -> exit 0" (= 0 (:exit r)) r)
  (check "照合: check --read-data-subset=2% を呼ぶ"
         (some #(and (re-find #"\scheck(\s|$)" %) (str/includes? % "--read-data-subset=2%")) (calls-of r "restic")) (:calls r))
  (check "照合: restore は --verify・照合サブツリーだけ・復元先は RESTORE_DIR"
         (some #(and (re-find #"\srestore(\s|$)" %) (str/includes? % "--verify")
                     (str/includes? % "/data/Documents/obsidian-headless/BOXP/Projects")
                     (str/includes? % (str (:dir e) "/restore"))) (calls-of r "restic")) (:calls r))
  (check "照合: 件数を記録（restored 3, compared 3, matched 3）"
         (every? #(str/includes? (:out r) %) ["\"restored\":3" "\"compared\":3" "\"matched\":3"]) (:out r))
  (check "照合: backup・init・forget を呼ばない（書込なし）"
         (not-any? #(restic-sub? r %) ["backup" "init" "forget"]) (:calls r))
  (check "照合: 本番データを変えない" (= "alpha" (slurp (str (fs/path (:dir e) "data/Documents/obsidian-headless/BOXP/Projects/a.md"))))))
(let [e (verify-setup (fn [{:keys [snap]}]
                        ;; 同じサイズ・同じ mtime で中身だけ違う（壊れた復元）
                        (let [f (fs/path snap "b.md") mt (fs/last-modified-time f)]
                          (spit (str f) "BRAVO") (fs/set-last-modified-time f mt))))
      r (verify e {})]
  (check "照合: 1 件不一致 -> exit 40 verify_failed" (and (= 40 (:exit r)) (logged? r "verify_failed")) r)
  (check "照合: 不一致でもファイル名を出さない" (not (str/includes? (str (:out r) (:err r)) "b.md")) (:out r)))
(let [e (verify-setup (fn [{:keys [live]}]
                        ;; 本番側だけ更新された（mtime が変わった）ファイルは比較しない
                        (let [f (fs/path live "c.md")]
                          (spit (str f) "charlie-updated")
                          (fs/set-last-modified-time f (java.nio.file.attribute.FileTime/fromMillis (+ (System/currentTimeMillis) 60000))))))
      r (verify e {})]
  (check "照合: 本番側で変化したファイルは比較せず成功（compared 2, changed 1）"
         (and (= 0 (:exit r)) (str/includes? (:out r) "\"compared\":2") (str/includes? (:out r) "\"changed\":1")) r))
(let [e (verify-setup (fn [_])) r (verify e {"STUB_CHECK_RC" "1"})]
  (check "照合: restic check 失敗 -> exit 40" (= 40 (:exit r)) r))
(let [e (verify-setup (fn [_])) r (verify e {"STUB_RESTORE_RC" "1"})]
  (check "照合: restore 失敗 -> exit 40" (= 40 (:exit r)) r))
(let [e (verify-setup (fn [{:keys [snap]}] (doseq [f (fs/list-dir snap)] (fs/delete f))))
      r (verify e {})]
  (check "照合: 復元 0 件 -> exit 40" (= 40 (:exit r)) r))
(let [e (verify-setup (fn [_])) r (verify e {"NOW_EPOCH" (str (at 23 0))})]
  (check "照合も時間帯外は exit 10・Drive 未接触" (and (= 10 (:exit r)) (empty? (:calls r))) r))

;; ---------------------------------------------------------------- §3-1 マニフェスト（読む側）
(defn docs [f] (vec (remove nil? (yaml/parse-string (slurp f) :load-all true))))
(def job-docs (docs "argoproj/codex-workspace/drive-backup/job-run-1.yaml"))
(def job (first (filter #(= "Job" (:kind %)) job-docs)))
(def pod (get-in job [:spec :template :spec]))
(def main (first (filter #(= "backup" (:name %)) (:containers pod))))
(def env-of (into {} (map (juxt :name identity) (:env main))))
(check "Job: SA トークンを持たない" (false? (:automountServiceAccountToken pod)))
(check "Job: 本番 PVC は readOnly"
       (some #(and (= "codex-workspace-home" (get-in % [:persistentVolumeClaim :claimName]))
                   (true? (get-in % [:persistentVolumeClaim :readOnly]))) (:volumes pod)))
(check "Job: /data のマウントも readOnly"
       (some #(and (= "/data" (:mountPath %)) (true? (:readOnly %))) (:volumeMounts main)))
(check "Job: codex-workspace Pod と同じノード（podAffinity required・hostname）"
       (let [t (first (get-in pod [:affinity :podAffinity :requiredDuringSchedulingIgnoredDuringExecution]))]
         (and (= "kubernetes.io/hostname" (:topologyKey t))
              (= "codex-workspace" (get-in t [:labelSelector :matchLabels :app])))))
(check "Job: uid 1000・readOnlyRootFilesystem・権限昇格なし"
       (and (= 1000 (get-in pod [:securityContext :runAsUser]))
            (true? (get-in main [:securityContext :readOnlyRootFilesystem]))
            (false? (get-in main [:securityContext :allowPrivilegeEscalation]))))
(check "Job: 画像は digest 固定" (every? #(str/includes? (:image %) "@sha256:") (concat (:containers pod) (:initContainers pod))))
(check "Job: rclone を持ち込まない（initContainer なし・RCLONE_ 環境変数なし）"
       (and (empty? (:initContainers pod)) (not-any? #(str/starts-with? (:name %) "RCLONE") (:env main))))
(check "Job: 再試行しない（backoffLimit 0）" (= 0 (get-in job [:spec :backoffLimit])))
(check "Job: MODE=backup・リポジトリは中継の /codex-workspace/・利用者 codex-workspace"
       (and (= "backup" (get-in env-of ["MODE" :value])) (= repo (get-in env-of ["RESTIC_REPOSITORY" :value]))
            (= "codex-workspace" (get-in env-of ["RESTIC_REST_USERNAME" :value]))))
(check "Job: Secret は codex-drive-backup-env だけ" (= ["codex-drive-backup-env"] (mapv #(get-in % [:secretRef :name]) (:envFrom main))))
(def np (first (filter #(= "NetworkPolicy" (:kind %)) job-docs)))
(check "通信: 受信なし・公開網/Kubernetes API へ出さない（0.0.0.0/0・10.96.0.1・6443 なし）"
       (let [s (pr-str np)] (and (not-any? #(str/includes? s %) ["0.0.0.0/0" "10.96.0.1" "6443"])
                                 (empty? (get-in np [:spec :ingress])))))
(check "通信: 中継（ns codex-drive-backup・app=codex-drive-backup-relay）の 8080 へ出られる"
       (some #(and (= ["8080"] (map str (get-in % [:destination :ports])))
                   (str/includes? (str (get-in % [:destination :namespaceSelector])) "codex-drive-backup")
                   (str/includes? (str (get-in % [:destination :selector])) "codex-drive-backup-relay"))
             (get-in np [:spec :egress])))
(def es-docs (docs "argoproj/codex-workspace/drive-backup/secrets.yaml"))
(def es (first (filter #(= "ExternalSecret" (:kind %)) es-docs)))
(check "写す Secret: PVC 専用鍵と中継の利用者パスワードの 2 つだけ（Drive 認証・本人保管鍵は写さない）"
       (= #{["RESTIC_PASSWORD" "codex-workspace-repo-key"] ["RESTIC_REST_PASSWORD" "relay-user-codex-workspace"]}
          (set (map (juxt :secretKey #(get-in % [:remoteRef :key])) (get-in es [:spec :data]))))
       (get-in es [:spec :data]))
(check "写す Secret: Drive 認証・本人保管鍵（drive-backup-client/token/restic）を参照しない" (not (re-find #"drive-backup-(client|token|restic)" (pr-str es-docs))))
(def rbac (docs "argoproj/codex-drive-backup/rbac.yaml"))
(def reader-role (first (filter #(and (= "Role" (:kind %)) (= "codex-drive-backup-reader" (get-in % [:metadata :name]))) rbac)))
(check "読取 Role: PVC 専用鍵と利用者パスワードの get だけ"
       (= [{:apiGroups [""] :resources ["secrets"]
            :resourceNames ["codex-workspace-repo-key" "relay-user-codex-workspace"] :verbs ["get"]}]
          (:rules reader-role)) (:rules reader-role))
(def reader-binding (first (filter #(and (= "RoleBinding" (:kind %)) (= "codex-drive-backup-reader" (get-in % [:metadata :name]))) rbac)))
(check "読取 RoleBinding: ns codex-workspace の SA codex-drive-backup-reader だけ"
       (= [{:kind "ServiceAccount" :name "codex-drive-backup-reader" :namespace "codex-workspace"}] (:subjects reader-binding)))


;; ---------------------------------------------------------------- §3-6 隔離復元照合 Job（段階 2）
(def vfile "argoproj/codex-workspace/drive-backup/job-verify-1.yaml")
(check "照合 Job: マニフェストがある" (fs/exists? vfile))
(when (fs/exists? vfile)
  (let [vjob (first (filter #(= "Job" (:kind %)) (docs vfile)))
        vpod (get-in vjob [:spec :template :spec])
        vmain (first (:containers vpod))
        venv (into {} (map (juxt :name identity) (:env vmain)))
        mounts (into {} (map (juxt :mountPath identity) (:volumeMounts vmain)))
        vols (into {} (map (juxt :name identity) (:volumes vpod)))
        restore-vol (get vols (:name (get mounts "/restore")))]
    (check "照合 Job: MODE=verify・中継の /codex-workspace/・利用者 codex-workspace"
           (and (= "verify" (get-in venv ["MODE" :value])) (= repo (get-in venv ["RESTIC_REPOSITORY" :value]))
                (= "codex-workspace" (get-in venv ["RESTIC_REST_USERNAME" :value]))))
    (check "照合 Job: 本番 PVC は readOnly（PVC・マウントとも）"
           (and (some #(and (= "codex-workspace-home" (get-in % [:persistentVolumeClaim :claimName]))
                            (true? (get-in % [:persistentVolumeClaim :readOnly]))) (:volumes vpod))
                (true? (:readOnly (get mounts "/data")))))
    (check "照合 Job: 復元先 /restore は emptyDir（容量上限つき）で本番 PVC ではない"
           (and restore-vol (:emptyDir restore-vol) (get-in restore-vol [:emptyDir :sizeLimit])
                (nil? (:persistentVolumeClaim restore-vol))))
    (check "照合 Job: Secret は codex-drive-backup-env だけ・SA トークンなし・rclone なし"
           (and (= ["codex-drive-backup-env"] (mapv #(get-in % [:secretRef :name]) (:envFrom vmain)))
                (false? (:automountServiceAccountToken vpod)) (empty? (:initContainers vpod))))
    (check "照合 Job: 中継だけへ通信する NetworkPolicy の対象（app=codex-drive-backup-job）"
           (= "codex-drive-backup-job" (get-in vjob [:spec :template :metadata :labels :app])))
    (check "照合 Job: 同じノード（podAffinity）・uid 1000・readOnlyRootFilesystem・digest 固定・backoffLimit 0・期限あり"
           (and (= (get-in pod [:affinity]) (get-in vpod [:affinity]))
                (= 1000 (get-in vpod [:securityContext :runAsUser]))
                (true? (get-in vmain [:securityContext :readOnlyRootFilesystem]))
                (str/includes? (:image vmain) "@sha256:")
                (= 0 (get-in vjob [:spec :backoffLimit]))
                (pos-int? (get-in vjob [:spec :activeDeadlineSeconds]))))
    (check "照合 Job: kustomization に載っている"
           (str/includes? (slurp "argoproj/codex-workspace/kustomization.yaml") "drive-backup/job-verify-1.yaml"))))


;; ---------------------------------------------------------------- §3-6b 日次 CronJob（段階 3）
(def cfile "argoproj/codex-workspace/drive-backup/cronjob-daily.yaml")
(check "日次: マニフェストがある" (fs/exists? cfile))
(when (fs/exists? cfile)
  (let [cj (first (filter #(= "CronJob" (:kind %)) (docs cfile)))
        cjs (:spec cj)
        jt (get-in cjs [:jobTemplate :spec])]
    (check "日次: 名前 codex-drive-backup-daily" (= "codex-drive-backup-daily" (get-in cj [:metadata :name])))
    (check "日次: 06:00 UTC（schedule 0 6 * * *・timeZone Etc/UTC）"
           (and (= "0 6 * * *" (:schedule cjs)) (= "Etc/UTC" (:timeZone cjs))))
    (check "日次: 重ねない（Forbid）・07:00 を過ぎたら飛ばす（startingDeadlineSeconds 3600）"
           (and (= "Forbid" (:concurrencyPolicy cjs)) (= 3600 (:startingDeadlineSeconds cjs))))
    (check "日次: 動かす（suspend false）・履歴 成功 3・失敗 3"
           (and (false? (:suspend cjs)) (= 3 (:successfulJobsHistoryLimit cjs)) (= 3 (:failedJobsHistoryLimit cjs))))
    (check "日次: Job は初回 run-1 と同じ（backoffLimit・期限・Pod テンプレート。差は PRESENCE_HOST の env とスクリプトの ConfigMap 名だけ）"
           (and (= (get-in job [:spec :backoffLimit]) (:backoffLimit jt))
                (= (get-in job [:spec :activeDeadlineSeconds]) (:activeDeadlineSeconds jt))
                (= (get-in job [:spec :template])
                   (-> (:template jt)
                       (update-in [:spec :containers] vec)
                       (update-in [:spec :containers 0 :env] (fn [env] (vec (remove #(= "PRESENCE_HOST" (:name %)) env))))
                       (update-in [:spec :volumes] (fn [vs] (mapv #(if (= "script" (:name %))
                                                                     (assoc-in % [:configMap :name] "codex-drive-backup-script") %) vs))))))
           (:template jt))
    (check "日次: 現行スクリプト（ConfigMap codex-drive-backup-script-daily）を使う"
           (some #(= "codex-drive-backup-script-daily" (get-in % [:configMap :name])) (get-in jt [:template :spec :volumes])))
    (let [k (slurp "argoproj/codex-workspace/kustomization.yaml")
          frozen "argoproj/codex-workspace/drive-backup/frozen-run1-verify1/drive-backup.sh"
          deployed (:out (p/shell {:out :string :err :string :continue true}
                                  "git" "show" "c5184965:argoproj/codex-workspace/drive-backup/drive-backup.sh"))]
      (check "完了済み run-1・verify-1 の ConfigMap は投入時の版に固定（Job の Pod テンプレートは変更不可のため）"
             (and (fs/exists? frozen) (seq deployed) (= deployed (slurp frozen))
                  (str/includes? k "- name: codex-drive-backup-script\n    files:\n      - drive-backup/frozen-run1-verify1/drive-backup.sh")
                  (str/includes? k "- name: codex-drive-backup-script-daily\n    files:\n      - drive-backup/drive-backup.sh"))))
    (check "日次: 本体に譲る（env PRESENCE_HOST=codex-workspace-presence の FQDN）"
           (some #(and (= "PRESENCE_HOST" (:name %)) (= presence (:value %)))
                 (:env (first (get-in jt [:template :spec :containers])))))
    (let [svc (first (filter #(and (= "Service" (:kind %)) (= "codex-workspace-presence" (get-in % [:metadata :name])))
                             (docs cfile)))]
      (check "日次: headless Service codex-workspace-presence（clusterIP None・selector app=codex-workspace・Ready のみ）"
             (and svc (= "None" (get-in svc [:spec :clusterIP]))
                  (= {:app "codex-workspace"} (get-in svc [:spec :selector]))
                  (not (get-in svc [:spec :publishNotReadyAddresses])))
             svc))
    (check "日次: kustomization に載っている（run-1・verify-1 も残す）"
           (let [k (slurp "argoproj/codex-workspace/kustomization.yaml")]
             (every? #(str/includes? k %) ["drive-backup/cronjob-daily.yaml" "drive-backup/job-run-1.yaml" "drive-backup/job-verify-1.yaml"])))))

(println)
(if (zero? @failures) (println "ALL OK") (do (println @failures "FAILURE(S)") (System/exit 1)))
