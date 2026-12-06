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
      [ -n \"${STUB_IGNORE_TERM:-}\" ] && trap '' TERM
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

;; ---------------------------------------------------------------- §3-6b 本体に譲る（方式 B1、YIELD_URL）
;; wget スタブ: 接続ごとに STUB_YW の「|」区切りの 1 区画を再生する（尽きたら最後の区画）。
;; 区画内は空白区切りで ok / hb（heartbeat）/ y:<理由>（yield 行）/ s<N>（N 秒待つ）/ hang（長く待つ）。
;; 区画を出し切ると接続を閉じる（wget 終了）。-O のファイルへ 1 行ずつ追記する（実物の BusyBox wget -O と同じく届いた分から書く）。
(def stub-wget
  "#!/bin/sh
out=''; url=''
while [ $# -gt 0 ]; do case \"$1\" in -O) out=\"$2\"; shift 2 ;; -*) shift ;; *) url=\"$1\"; shift ;; esac; done
echo \"wget $url\" >> \"$STUB_LOG\"
case \"$url\" in */restic)
  [ -n \"${STUB_RESTIC_HANG:-}\" ] && sleep 1000
  cat \"$STUB_RESTIC_SRC\" > \"$out\" 2>/dev/null || exit 1
  exit 0 ;;
esac
n=$(cat \"$STUB_LOG.wget\" 2>/dev/null || echo 0); n=$((n + 1)); echo \"$n\" > \"$STUB_LOG.wget\"
seg=$(printf '%s' \"${STUB_YW:-ok hang}\" | awk -v n=\"$n\" -F'|' '{ i = (n <= NF) ? n : NF; print $i }')
: > \"$out\"
for t in $seg; do
  case \"$t\" in
    ok) echo ok >> \"$out\" ;;
    hb) echo heartbeat >> \"$out\" ;;
    y:*) echo \"yield:${t#y:}\" >> \"$out\" ;;
    s*) sleep \"${t#s}\" ;;
    hang) sleep 1000 ;;
  esac
done
exit 0
")
(defn setup-y []
  (let [e (setup)]
    (spit (str (fs/path (:bin e) "wget")) stub-wget)
    (fs/set-posix-file-permissions (fs/path (:bin e) "wget") "rwxr-xr-x")
    e))
(def yurl "http://yield-watch.codex-drive-backup.svc.cluster.local:8082/watch")
(defn run-y [e env]
  (run-b e (merge {"YIELD_URL" yurl "MY_NODE" "golyat-4" "MY_POD" "codex-drive-backup-daily-x-abc"
                   "YIELD_POLL_SECS" "1" "YIELD_GRACE_SECS" "2" "YIELD_CONNECT_SECS" "4"
                   "YIELD_STALE_SECS" "4" "YIELD_RETRIES" "2"} env)))
(defn yield-line? [r op reason] (and (str/includes? (:out r) (str "\"op\":\"" op "\",\"code\":\"yielded\""))
                                     (str/includes? (:out r) (str "\"reason\":\"" reason "\""))))
(defn procs-left? [d] ;; テスト用ディレクトリを参照するプロセス（restic スタブ・wget スタブ・sleep）が残っていないか
  (Thread/sleep 300)
  (let [o (:out (p/shell {:out :string :continue true} "ps" "-eo" "args"))]
    (some #(str/includes? % d) (str/split-lines o))))

(let [e (setup-y) r (run-y e {"NOW_EPOCH" (str (at 6 0)) "STUB_YW" "ok hb s1 hb s1 hb"})]
  (check "B1: 見張りが ok を返し続ければ送信まで進み exit 0 done" (and (= 0 (:exit r)) (logged? r "done") (not (logged? r "yielded"))) r)
  (check "B1: 見張りへの問い合わせは ns・pvc・自ノード・自 Pod を付ける"
         (some #(= (str "wget " yurl "?ns=codex-workspace&pvc=codex-workspace-home&node=golyat-4&self=codex-drive-backup-daily-x-abc") %)
               (calls-of r "wget")) (:calls r))
  (check "B1: 終了後に wget・sleep を残さない" (not (procs-left? (:dir e)))))
(let [e (setup-y) r (run-y e {"NOW_EPOCH" (str (at 6 0)) "STUB_YW" "y:target_terminating"})]
  (check "B1: 開始時に yield -> restic を呼ばず exit 32 yield yielded（reason target_terminating, phase start）"
         (and (= 32 (:exit r)) (yield-line? r "yield" "target_terminating") (str/includes? (:out r) "\"phase\":\"start\"")
              (empty? (calls-of r "restic"))) r))
(let [e (setup-y) t0 (System/currentTimeMillis) r (run-y e {"NOW_EPOCH" (str (at 6 0)) "STUB_YW" "hang"})]
  (check "B1: 開始時に ok が来ない（YIELD_CONNECT_SECS）-> restic を呼ばず exit 32 watcher_unreachable"
         (and (= 32 (:exit r)) (yield-line? r "yield" "watcher_unreachable") (empty? (calls-of r "restic"))) r)
  (check "B1: 開始時の待ちは YIELD_CONNECT_SECS で打ち切る" (< (- (System/currentTimeMillis) t0) 10000))
  (check "B1: 見張り不能で止めても wget を残さない" (not (procs-left? (:dir e)))))
(let [e (setup-y) t0 (System/currentTimeMillis)
      r (run-y e {"NOW_EPOCH" (str (at 6 0)) "STUB_YW" "ok s2 y:target_terminating" "STUB_BACKUP_SLEEP" "30"})]
  (check "B1: 送信中に yield -> restic を止め exit 32 backup yielded（reason target_terminating）"
         (and (= 32 (:exit r)) (yield-line? r "backup" "target_terminating") (not (logged? r "done"))) r)
  (check "B1: 送信の終わり（30 秒）を待たずに止める（数秒）" (< (- (System/currentTimeMillis) t0) 10000))
  (check "B1: 止めた後に restic・wget・sleep を残さない" (not (procs-left? (:dir e))))
  (check "B1: ログに鍵・ファイル名が出ない" (no-secret-b? r) (str (:out r) (:err r))))
(let [e (setup-y) t0 (System/currentTimeMillis)
      r (run-y e {"NOW_EPOCH" (str (at 6 0)) "STUB_YW" "ok s2 y:contending_pod" "STUB_BACKUP_SLEEP" "30"
                  "STUB_IGNORE_TERM" "1" "YIELD_GRACE_SECS" "2"})]
  (check "B1: TERM で終わらない restic は YIELD_GRACE_SECS 後に KILL して exit 32"
         (and (= 32 (:exit r)) (yield-line? r "backup" "contending_pod")) r)
  (check "B1: KILL まで含めて数秒（2 秒＋確認間隔）" (< (- (System/currentTimeMillis) t0) 12000))
  (check "B1: KILL 後に restic を残さない" (not (procs-left? (:dir e)))))
(let [e (setup-y) t0 (System/currentTimeMillis)
      r (run-y e {"NOW_EPOCH" (str (at 6 0)) "STUB_CAT_RC" "10" "WAIT_TRIES" "100" "WAIT_SECS" "1"
                  "STUB_YW" "ok s2 y:target_gone"})]
  (check "B1: リポジトリ待ちの間に yield -> exit 32 yield yielded（phase repo_wait）・backup を呼ばない"
         (and (= 32 (:exit r)) (yield-line? r "yield" "target_gone") (str/includes? (:out r) "repo_wait")
              (not (restic-sub? r "backup")) (not (logged? r "repo_unavailable"))) r)
  (check "B1: 待ちの途中で止める（100 回待ち切らない）" (< (- (System/currentTimeMillis) t0) 12000)))
(let [e (setup-y) r (run-y e {"NOW_EPOCH" (str (at 6 0)) "STUB_YW" "ok s1|ok hb s1 hb s1 hb s1 hb" "STUB_BACKUP_SLEEP" "4"})]
  (check "B1: ストリームが切れても張り直して ok なら続ける -> exit 0 done"
         (and (= 0 (:exit r)) (logged? r "done") (>= (count (calls-of r "wget")) 2)) r))
(let [e (setup-y) t0 (System/currentTimeMillis)
      r (run-y e {"NOW_EPOCH" (str (at 6 0)) "STUB_YW" "ok s1|hang" "STUB_BACKUP_SLEEP" "60"})]
  (check "B1: 張り直しても ok が来ない（YIELD_RETRIES 回）-> restic を止め exit 32 backup yielded watcher_unreachable"
         (and (= 32 (:exit r)) (yield-line? r "backup" "watcher_unreachable")) r)
  (check "B1: 見張り不能で止めるまで有限（STALE 4 秒×2＋α）" (< (- (System/currentTimeMillis) t0) 25000))
  (check "B1: 見張り不能で止めた後に何も残さない" (not (procs-left? (:dir e)))))
(let [e (setup-y) t0 (System/currentTimeMillis)
      r (run-y e {"NOW_EPOCH" (str (at 6 0)) "STUB_YW" "ok hang" "STUB_BACKUP_SLEEP" "60"})]
  (check "B1: 接続は生きているが行が来ない（STALE）も見張り不能として数える -> exit 32"
         (and (= 32 (:exit r)) (yield-line? r "backup" "watcher_unreachable")) r)
  (check "B1: STALE 検出も有限時間" (< (- (System/currentTimeMillis) t0) 25000)))
(let [e (setup-y)
      pr (p/process {:out :string :err :string
                     :extra-env {"PATH" (str (:bin e) ":" (System/getenv "PATH")) "STUB_LOG" (:log e)
                                 "DATA" (str (:dir e) "/data") "TMPDIR" (str (:dir e) "/tmp")
                                 "RESTIC_REPOSITORY" repo "RESTIC_PASSWORD" "PW-SECRET-123" "RESTIC_REST_PASSWORD" "RELAY-SECRET-999" "WAIT_TRIES" "3" "WAIT_SECS" "0"
                                 "NOW_EPOCH" (str (at 6 0)) "YIELD_URL" yurl "MY_NODE" "golyat-4" "MY_POD" "p"
                                 "YIELD_POLL_SECS" "1" "YIELD_GRACE_SECS" "2" "YIELD_CONNECT_SECS" "4" "YIELD_STALE_SECS" "4"
                                 "STUB_YW" "ok hb s1 hb s1 hb s1 hb s1 hb s1 hb s1 hb s1 hb s1 hb" "STUB_BACKUP_SLEEP" "60"}}
                    "sh" script)
      _ (Thread/sleep 3500)
      t0 (System/currentTimeMillis)
      _ (p/shell {:continue true} "kill" "-TERM" (str (.pid (:proc pr))))
      r @pr]
  (check "B1: Job 自身が TERM を受けた（drain・削除）-> restic を止め exit 32 backup yielded（job_terminated）"
         (and (= 32 (:exit r)) (yield-line? r "backup" "job_terminated")) r)
  (check "B1: 自分への TERM から数秒で終わる（Pod の grace 10 秒以内）" (< (- (System/currentTimeMillis) t0) 8000))
  (check "B1: TERM で止めた後に何も残さない" (not (procs-left? (:dir e)))))
(let [e (setup-y) r (run-b e {"NOW_EPOCH" (str (at 6 0)) "STUB_YW" "y:target_terminating"})]
  (check "B1: YIELD_URL が空（run-1・verify-1）なら見張らない -> exit 0・wget なし"
         (and (= 0 (:exit r)) (empty? (calls-of r "wget"))) r))
(check "B1: 既定値 GRACE 6 秒・CONNECT 5 秒・STALE 3 秒・RETRIES 1・POLL 1 秒（§3-6b 第3版）・対象 codex-workspace/codex-workspace-home"
       (every? #(str/includes? (slurp script) %)
               ["YIELD_GRACE_SECS=${YIELD_GRACE_SECS:-6}" "YIELD_CONNECT_SECS=${YIELD_CONNECT_SECS:-5}"
                "YIELD_STALE_SECS=${YIELD_STALE_SECS:-3}" "YIELD_RETRIES=${YIELD_RETRIES:-1}" "YIELD_POLL_SECS=${YIELD_POLL_SECS:-1}"
                "TARGET_NS=${TARGET_NS:-codex-workspace}" "TARGET_PVC=${TARGET_PVC:-codex-workspace-home}"]))
(check "B1: DNS 見張り（PRESENCE_HOST・getent）は持たない" (not (str/includes? (slurp script) "PRESENCE_HOST")))
;; §3-6b 第3版 例 8: 既定値のまま（STALE/RETRIES を上書きしない）、ok・heartbeat の後に見張りへの通信だけが止まる
(let [e (setup-y) t0 (System/currentTimeMillis)
      r (run-b e {"NOW_EPOCH" (str (at 6 0)) "YIELD_URL" yurl "MY_NODE" "golyat-4" "MY_POD" "codex-drive-backup-daily-x-abc"
                  "STUB_YW" "ok hb s1 hb hang" "STUB_BACKUP_SLEEP" "60"})
      dt (- (System/currentTimeMillis) t0)]
  (check "例 8: 既定値で ok 後に見張りが黙る -> 張り直さず exit 32 backup yielded watcher_unreachable"
         (and (= 32 (:exit r)) (yield-line? r "backup" "watcher_unreachable") (= 1 (count (calls-of r "wget")))) r)
  (check "例 8: 既定値で黙ってから譲り終えるまで数秒（STALE 3 秒＋grace 内、全体 12 秒未満。第2版は約 31 秒）" (< dt 12000) dt)
  (check "例 8: 止めた後に何も残さない" (not (procs-left? (:dir e)))))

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


;; ---------------------------------------------------------------- §3-6b 起動前の決まり: restic 本体の取得（RESTIC_URL）
;; wget スタブは URL が /restic で終わるとき STUB_RESTIC_SRC の中身を -O へ書く（STUB_RESTIC_HANG で止まる）。
;; PATH に restic を置かず、取得した $TMPDIR の restic が使われることを確かめる。
(defn setup-f []
  (let [e (setup-y)
        src (str (fs/path (:dir e) "restic.src"))]
    (fs/move (fs/path (:bin e) "restic") src)
    (assoc e :src src
           :sha (str/trim (first (str/split (:out (p/shell {:out :string} "sha256sum" src)) #" "))))))
(defn run-f [e env]
  (run-y e (merge {"RESTIC_URL" "http://yield-watch.codex-drive-backup.svc.cluster.local:8082/restic"
                   "RESTIC_SHA256" (:sha e) "STUB_RESTIC_SRC" (:src e) "STUB_YW" "ok hb s1 hb s1 hb s1 hb"} env)))
(let [e (setup-f) r (run-f e {"NOW_EPOCH" (str (at 6 0))})]
  (check "取得: 見張りの ok の後に /restic を取り、sha256 一致で使って exit 0 done"
         (and (= 0 (:exit r)) (logged? r "done") (restic-sub? r "backup")
              (some #(str/ends-with? % "/restic") (calls-of r "wget"))) r)
  (check "取得: /restic の取得は /watch の後"
         (let [ws (vec (calls-of r "wget"))]
           (and (str/includes? (first ws) "/watch?") (some #(str/ends-with? % "/restic") (rest ws)))) (:calls r))
  (check "取得: ok をログに出す（sha 一致）" (str/includes? (:out r) "\"op\":\"fetch\",\"code\":\"ok\"") (:out r)))
(let [e (setup-f) r (run-f e {"NOW_EPOCH" (str (at 6 0)) "RESTIC_SHA256" (apply str (repeat 64 "0"))})]
  (check "取得: sha256 不一致 -> restic を呼ばず exit 25 restic_unverified"
         (and (= 25 (:exit r)) (logged? r "restic_unverified") (empty? (calls-of r "restic"))) r)
  (check "取得: 不一致で終わっても wget・sleep を残さない" (not (procs-left? (:dir e)))))
(let [e (setup-f) r (run-f e {"NOW_EPOCH" (str (at 6 0)) "STUB_RESTIC_SRC" (str (:dir e) "/nothing")})]
  (check "取得: 取れない -> restic を呼ばず exit 25" (and (= 25 (:exit r)) (empty? (calls-of r "restic"))) r))
(let [e (setup-f) t0 (System/currentTimeMillis)
      r (run-f e {"NOW_EPOCH" (str (at 6 0)) "STUB_RESTIC_HANG" "1" "STUB_YW" "ok hb s1 y:target_terminating"})]
  (check "取得: 取得中に yield -> 取得を止め restic を呼ばず exit 32（phase fetch）"
         (and (= 32 (:exit r)) (yield-line? r "yield" "target_terminating") (str/includes? (:out r) "\"phase\":\"fetch\"")
              (empty? (calls-of r "restic"))) r)
  (check "取得: 取得中の yield から 10 秒以内に終わる" (< (- (System/currentTimeMillis) t0) 12000))
  (check "取得: 止めた後に wget・sleep を残さない" (not (procs-left? (:dir e)))))
(let [e (setup-f) r (run-f e {"NOW_EPOCH" (str (at 6 0)) "RESTIC_PASSWORD" ""})]
  (check "起動前の決まり: PVC 専用鍵が無い（Secret 未作成）-> 見張りにも中継にも触れず exit 23 no_credentials"
         (and (= 23 (:exit r)) (str/includes? (:out r) "no_credentials") (empty? (:calls r))) r))
(let [e (setup-f) r (run-f e {"NOW_EPOCH" (str (at 6 0)) "RESTIC_REST_PASSWORD" ""})]
  (check "起動前の決まり: 中継パスワードが無い -> exit 23 no_credentials"
         (and (= 23 (:exit r)) (str/includes? (:out r) "no_credentials") (empty? (:calls r))) r))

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
    (let [tspec (get-in jt [:template :spec])
          c0 (first (:containers tspec))
          envm (into {} (map (juxt :name identity) (:env c0)))
          added #{"YIELD_URL" "MY_NODE" "MY_POD" "RESTIC_URL" "RESTIC_SHA256"}]
      (check "日次: Job は初回 run-1 と同じ（backoffLimit・期限・Pod テンプレート。差は §3-6b の見張り用 env・優先度・grace・ラベルとスクリプトの ConfigMap 名だけ）"
             (and (= (get-in job [:spec :backoffLimit]) (:backoffLimit jt))
                  (= (get-in job [:spec :activeDeadlineSeconds]) (:activeDeadlineSeconds jt))
                  (= (get-in job [:spec :template])
                     (-> (:template jt)
                         (update-in [:metadata :labels] dissoc :drive-backup.lolice.io/yield)
                         (update :spec dissoc :priorityClassName :terminationGracePeriodSeconds :schedulingGates)
                         (update-in [:spec :containers] vec)
                         (update-in [:spec :containers 0] dissoc :imagePullPolicy)
                         (update-in [:spec :containers 0] assoc :image (:image (first (get-in job [:spec :template :spec :containers]))))
                         (update-in [:spec :containers 0 :envFrom] (fn [ef] (mapv #(update % :secretRef dissoc :optional) ef)))
                         (update-in [:spec :containers 0 :env] (fn [env] (vec (remove #(added (:name %)) env))))
                         (update-in [:spec :volumes] (fn [vs] (mapv #(if (= "script" (:name %))
                                                                       (-> % (assoc-in [:configMap :name] "codex-drive-backup-script") (update :configMap dissoc :optional)) %) vs))))))
             (:template jt))
      (check "日次: 見張り先 YIELD_URL は yield-watch の /watch（ns codex-drive-backup・8082）"
             (= yurl (get-in envm ["YIELD_URL" :value])) (get envm "YIELD_URL"))
      (check "日次: MY_NODE=spec.nodeName・MY_POD=metadata.name（Downward API）"
             (and (= "spec.nodeName" (get-in envm ["MY_NODE" :valueFrom :fieldRef :fieldPath]))
                  (= "metadata.name" (get-in envm ["MY_POD" :valueFrom :fieldRef :fieldPath]))))
      (check "日次: priorityClassName drive-backup-low・terminationGracePeriodSeconds 10"
             (and (= "drive-backup-low" (:priorityClassName tspec)) (= 10 (:terminationGracePeriodSeconds tspec))))
      (check "日次 第3版（CD-11）: Pod はゲート drive-backup.lolice.io/main-started だけを持って作られる（本体の起動後に yield-watch が外す）"
             (= [{:name "drive-backup.lolice.io/main-started"}] (:schedulingGates tspec)) (:schedulingGates tspec))
      (check "日次: SA トークンなし（API に触れない）" (false? (:automountServiceAccountToken tspec)))
      (check "日次: ラベル drive-backup.lolice.io/yield=watch（8082 への送信許可の対象）"
             (= "watch" (get-in jt [:template :metadata :labels :drive-backup.lolice.io/yield]))))
    (check "日次: DNS 見張り用の headless Service codex-workspace-presence は置かない"
           (not-any? #(= "codex-workspace-presence" (get-in % [:metadata :name])) (docs cfile)))
    (let [np (first (filter #(= "NetworkPolicy" (:kind %)) (docs cfile)))
          eg (get-in np [:spec :egress])]
      (check "日次: Calico で見張りラベルの Job から yield-watch の 8082 へだけ送信を足す（受信なし）"
             (and np (= "codex-workspace" (get-in np [:metadata :namespace]))
                  (= "app == 'codex-drive-backup-job' && drive-backup.lolice.io/yield == 'watch'" (get-in np [:spec :selector]))
                  (= ["Egress"] (get-in np [:spec :types]))
                  (= 1 (count eg))
                  (= "app == 'codex-drive-backup-yield-watch'" (get-in (first eg) [:destination :selector]))
                  (= "kubernetes.io/metadata.name == 'codex-drive-backup'" (get-in (first eg) [:destination :namespaceSelector]))
                  (= [8082] (get-in (first eg) [:destination :ports])))
             np))
    ;; §3-6b 起動前の決まり（第2版）: 起動前に頼るものは「必ずノードにある」か「optional」だけ。
    (let [dep (first (filter #(= "Deployment" (:kind %)) (docs "argoproj/codex-workspace/deployment.yaml")))
          first-init (first (get-in dep [:spec :template :spec :initContainers]))
          ts (get-in cjs [:jobTemplate :spec :template :spec])
          dc (first (:containers ts))
          envm (into {} (map (juxt :name :value) (:env dc)))]
      (check "起動前: 日次のイメージは本体 Deployment の最初の init コンテナと同じ文字列（本体がノードで起動を始めた時点で取得済み）"
             (and first-init (= (:image first-init) (:image dc))) [(:image first-init) (:image dc)])
      (check "起動前: imagePullPolicy IfNotPresent" (= "IfNotPresent" (:imagePullPolicy dc)) (:imagePullPolicy dc))
      (check "起動前: init コンテナ・サイドカーを持たない（コンテナは 1 つ）"
             (and (empty? (:initContainers ts)) (= 1 (count (:containers ts)))))
      (check "起動前: Secret（envFrom）は optional（無くても起動して no_credentials で終わる）"
             (and (seq (:envFrom dc)) (every? #(true? (get-in % [:secretRef :optional])) (:envFrom dc))) (:envFrom dc))
      (check "起動前: env に secretKeyRef・configMapKeyRef を使わない"
             (not-any? #(or (get-in % [:valueFrom :secretKeyRef]) (get-in % [:valueFrom :configMapKeyRef])) (:env dc)))
      (check "起動前: PVC・emptyDir 以外のボリューム（ConfigMap・Secret・projected）は optional"
             (every? #(or (:persistentVolumeClaim %) (:emptyDir %)
                          (true? (get-in % [:configMap :optional])) (true? (get-in % [:secret :optional])))
                     (:volumes ts)) (:volumes ts))
      (check "restic 本体は yield-watch の /restic から取り、固定 sha256（restic 0.20.0 の /usr/bin/restic）で照合する"
             (and (= "http://yield-watch.codex-drive-backup.svc.cluster.local:8082/restic" (get envm "RESTIC_URL"))
                  (= "c109579d3a1a4d26094bef5400ac5645fceb1043414c05f51b8fb48272001c72" (get envm "RESTIC_SHA256"))) envm))
    (check "第1版の常駐 DaemonSet drive-backup-image-hold は置かない"
           (and (not (fs/exists? "argoproj/codex-drive-backup/image-hold.yaml"))
                (not (str/includes? (slurp "argoproj/codex-drive-backup/kustomization.yaml") "image-hold"))))
    (check "スクリプトは jq を使わない（curl イメージに無い）"
           (not (re-find #"(^|[\s|(])jq(\s|$)" (slurp script))))
    (check "日次: kustomization に載っている（run-1・verify-1 も残す）"
           (let [k (slurp "argoproj/codex-workspace/kustomization.yaml")]
             (every? #(str/includes? k %) ["drive-backup/cronjob-daily.yaml" "drive-backup/job-run-1.yaml" "drive-backup/job-verify-1.yaml"])))))

(println)
(if (zero? @failures) (println "ALL OK") (do (println @failures "FAILURE(S)") (System/exit 1)))
