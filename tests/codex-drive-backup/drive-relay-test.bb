#!/usr/bin/env bb
;; BOXP-1078 案H（CD-06）: ns codex-drive-backup の中継（MODE=relay）とリポジトリ準備（MODE=setup）の
;; スクリプト argoproj/codex-drive-backup/scripts/drive-relay.sh と、そのマニフェストのテスト。
;; 期待値は Obsidian Projects/codex-drive-backup/spec.md §3-1〜§3-3（置き場と鍵・中継の状態遷移と例・
;; 準備 Job の状態遷移と例）から書いている。restic / rclone は呼び出しを記録するスタブで、実 Drive・
;; 実 restic の挙動ではない。並行実行・実際の追い出しは対象外（ローカルの実 restic/rclone 試験と本番初回で確かめる）。
(require '[clojure.string :as str] '[babashka.process :as p] '[babashka.fs :as fs] '[clj-yaml.core :as yaml])
(load-file (str (fs/normalize (fs/path *file* "../../lib/temp.bb"))))

(def script (str (fs/absolutize "argoproj/codex-drive-backup/scripts/drive-relay.sh")))
(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok? (println "ok  " label)
      (do (swap! failures inc) (println "FAIL" label (or detail "")))))

(def owner "PW-OWNER-123")
(def pvc "PW-PVC-456")

;; cat config: 本人鍵なら STUB_OWNER_CAT_RC、PVC 専用鍵なら STUB_PVC_CAT_RC（restic: 10=リポジトリ無し・12=鍵違い）
(def stub-restic
  "#!/bin/sh
echo \"restic $*\" >> \"$STUB_LOG\"
for a in \"$@\"; do
  case \"$a\" in
    cat)
      if [ \"$RESTIC_PASSWORD\" = PW-OWNER-123 ]; then
        if [ -f \"$STUB_LOG.inited\" ]; then exit 0; fi
        exit ${STUB_OWNER_CAT_RC:-0}
      fi
      if [ -f \"$STUB_LOG.keyadded\" ]; then exit 0; fi
      exit ${STUB_PVC_CAT_RC:-12} ;;
    init) [ \"$RESTIC_PASSWORD\" = PW-OWNER-123 ] && [ \"${STUB_INIT_RC:-0}\" = 0 ] && touch \"$STUB_LOG.inited\"; exit ${STUB_INIT_RC:-0} ;;
    key)
      prev=''; for b in \"$@\"; do [ \"$prev\" = --new-password-file ] && cp \"$b\" \"$STUB_LOG.newkey\"; prev=\"$b\"; done
      [ \"${STUB_KEYADD_RC:-0}\" = 0 ] && touch \"$STUB_LOG.keyadded\"
      echo \"owner=$RESTIC_PASSWORD\" >> \"$STUB_LOG.keyenv\"
      exit ${STUB_KEYADD_RC:-0} ;;
  esac
done
exit 0
")

(def stub-rclone
  "#!/bin/sh
echo \"rclone $*\" >> \"$STUB_LOG\"
case \"$1\" in
  about)
    n=$(cat \"$STUB_LOG.about\" 2>/dev/null || echo 0); n=$((n + 1)); echo \"$n\" > \"$STUB_LOG.about\"
    [ \"${STUB_ABOUT_RC:-0}\" = 0 ] || exit \"$STUB_ABOUT_RC\"
    if [ -n \"${STUB_ABOUT_LOW_FROM:-}\" ] && [ \"$n\" -ge \"$STUB_ABOUT_LOW_FROM\" ]; then
      echo '{\"total\":5000000000000,\"used\":1100000000000,\"free\":3900000000000}'
    else
      echo \"${STUB_ABOUT:-{\\\"total\\\":5000000000000,\\\"used\\\":480000000000,\\\"free\\\":4520000000000\\}}\"
    fi ;;
  lsjson)
    case \"$2\" in
      *boxp1078-codex-restic/codex-workspace*)
        n=$(cat \"$STUB_LOG.repo\" 2>/dev/null || echo 0); n=$((n + 1)); echo \"$n\" > \"$STUB_LOG.repo\"
        [ \"${STUB_REPO_LSJSON_RC:-0}\" = 0 ] || exit \"$STUB_REPO_LSJSON_RC\"
        if [ \"$n\" -ge \"${STUB_REPO_READY_FROM:-1}\" ]; then
          echo '[{\"Name\":\"config\",\"IsDir\":false}]'
        else
          echo '[]'
        fi ;;
      *) if [ -n \"${STUB_FOLDER:-}\" ]; then echo '[{\"Name\":\"boxp1078-codex-restic\",\"IsDir\":true}]'; else echo '[{\"Name\":\"other\",\"IsDir\":true}]'; fi ;;
    esac ;;
  size) [ \"${STUB_SIZE_RC:-0}\" = 0 ] || exit \"$STUB_SIZE_RC\"; echo \"{\\\"count\\\":10,\\\"bytes\\\":${STUB_SIZE:-1000}}\" ;;
  serve)
    echo \"serve-env user=$RCLONE_USER pass_set=${RCLONE_PASS:+1}\" >> \"$STUB_LOG\"
    echo $$ > \"$STUB_LOG.servepid\"
    [ -n \"${STUB_SERVE_EXIT:-}\" ] && exit \"$STUB_SERVE_EXIT\"
    exec sleep 30 ;;
esac
")

(defn setup []
  (let [d (test-temp/dir {:prefix "drive-relay-test"})
        bin (fs/path d "bin")]
    (fs/create-dirs bin)
    (spit (str (fs/path bin "restic")) stub-restic)
    (spit (str (fs/path bin "rclone")) stub-rclone)
    (doseq [f ["restic" "rclone"]] (fs/set-posix-file-permissions (fs/path bin f) "rwxr-xr-x"))
    (fs/create-dirs (fs/path d "tmp"))
    {:dir (str d) :bin (str bin) :log (str (fs/path d "calls.log"))}))

(defn run [{:keys [dir bin log]} env]
  (let [r (p/shell {:out :string :err :string :continue true
                    :extra-env (merge {"PATH" (str bin ":" (System/getenv "PATH"))
                                       "STUB_LOG" log
                                       "TMPDIR" (str dir "/tmp")
                                       "RCLONE" (str bin "/rclone")
                                       "RESTIC_PASSWORD" owner
                                       "PVC_KEY" pvc
                                       "RCLONE_USER" "codex-workspace"
                                       "RCLONE_PASS" "RELAY-SECRET-999"
                                       "RCLONE_CONFIG_GD_TOKEN" "{\"refresh_token\":\"TOKEN-SECRET-456\"}"
                                       "RCLONE_CONFIG_GD_CLIENT_SECRET" "CLIENT-SECRET-789"
                                       "RECHECK_SECS" "3600"}
                                      env)}
                   "sh" script)]
    (assoc r :calls (if (fs/exists? log) (str/split-lines (slurp log)) []))))

(defn calls-of [r prog] (filter #(str/starts-with? % (str prog " ")) (:calls r)))
(defn restic-sub? [r sub] (some #(re-find (re-pattern (str "\\s" sub "(\\s|$)")) %) (calls-of r "restic")))
(defn logged? [r code] (str/includes? (:out r) (str "\"code\":\"" code "\"")))
(defn no-secret? [r]
  (let [all (str (:out r) (:err r) (str/join "\n" (:calls r)))]
    (not-any? #(str/includes? all %) [owner pvc "TOKEN-SECRET-456" "CLIENT-SECRET-789" "RELAY-SECRET-999"])))

;; ================================================================ §3-3 リポジトリ準備（MODE=setup）
(defn setup-run [e env] (run e (merge {"MODE" "setup"} env)))

;; 事前確認（§3-2 と同じ関数）
(let [e (setup) r (setup-run e {"STUB_ABOUT" "{\"total\":5000000000000,\"used\":1100000000000,\"free\":3900000000000}"})]
  (check "準備: Drive 空き 3.9 TB -> exit 20 drive_free_low・restic なし"
         (and (= 20 (:exit r)) (logged? r "drive_free_low") (empty? (calls-of r "restic"))) r))
(let [e (setup) r (setup-run e {"STUB_ABOUT" "{\"total\":5000000000000,\"used\":1000000000000,\"free\":4000000000000}"})]
  (check "準備: Drive 空き ちょうど 4 TB -> 進む" (= 0 (:exit r)) r))
(let [e (setup) r (setup-run e {"STUB_ABOUT_RC" "1"})]
  (check "準備: about 失敗 -> exit 22 preflight_failed・restic なし"
         (and (= 22 (:exit r)) (logged? r "preflight_failed") (empty? (calls-of r "restic"))) r))
(let [e (setup) r (setup-run e {"STUB_ABOUT" "{\"total\":5000000000000}"})]
  (check "準備: about に free が無い -> exit 22" (= 22 (:exit r)) r))
(let [e (setup) r (setup-run e {"STUB_FOLDER" "1" "STUB_SIZE" "1900000000000"})]
  (check "準備: 置き場 1.9 TB -> exit 21 repo_over_cap・restic なし"
         (and (= 21 (:exit r)) (logged? r "repo_over_cap") (empty? (calls-of r "restic"))) r))
(let [e (setup) r (setup-run e {"STUB_FOLDER" "1" "STUB_SIZE_RC" "1"})]
  (check "準備: size 失敗 -> exit 22・restic なし" (and (= 22 (:exit r)) (empty? (calls-of r "restic"))) r))
(let [e (setup) r (setup-run e {})]
  (check "準備: フォルダ無し -> size を呼ばない（0 扱い）" (empty? (filter #(str/starts-with? % "rclone size") (:calls r))) (:calls r)))

;; 初回: リポジトリ無し -> 本人鍵で init -> PVC 専用鍵を追加
(let [e (setup) r (setup-run e {"STUB_OWNER_CAT_RC" "10"})
      rs (vec (calls-of r "restic"))
      init-i (first (keep-indexed #(when (re-find #"\sinit(\s|$)" %2) %1) rs))
      key-i (first (keep-indexed #(when (re-find #"\skey add(\s|$)" %2) %1) rs))]
  (check "準備: 初回 -> exit 0" (= 0 (:exit r)) r)
  (check "準備: 初回 -> init のあと key add" (and init-i key-i (< init-i key-i)) rs)
  (check "準備: init は本人鍵で行う" (fs/exists? (str (:log e) ".inited")) rs)
  (check "準備: key add は本人鍵で開いて行う" (= (str "owner=" owner) (str/trim (slurp (str (:log e) ".keyenv")))))
  (check "準備: 追加する鍵は PVC 専用鍵（ファイル経由）" (= pvc (str/trim (slurp (str (:log e) ".newkey")))))
  (check "準備: 鍵ファイルを残さない" (empty? (fs/list-dir (fs/path (:dir e) "tmp"))) (map str (fs/list-dir (fs/path (:dir e) "tmp"))))
  (check "準備: key add に --user codex-workspace" (some #(str/includes? % "--user codex-workspace") (filter #(re-find #"\skey add" %) rs)) rs)
  (check "準備: リポジトリは rclone:gd:boxp1078-codex-restic/codex-workspace・bwlimit 6M・chunk 32M"
         (every? #(and (str/includes? % "rclone:gd:boxp1078-codex-restic/codex-workspace")
                       (str/includes? % "--bwlimit 6M") (str/includes? % "--drive-chunk-size 32M")) rs) rs)
  (check "準備: backup・forget を呼ばない" (not-any? #(restic-sub? r %) ["backup" "forget" "prune"]) rs)
  (check "準備: init・key_added をログ" (and (logged? r "initialized") (logged? r "key_added")) (:out r))
  (check "準備: ログ・引数に鍵・トークン・client シークレット・中継パスワードが出ない" (no-secret? r) (:out r)))
;; 2 回目: リポジトリあり・PVC 専用鍵で開ける -> 何もしない
(let [e (setup) r (setup-run e {"STUB_OWNER_CAT_RC" "0" "STUB_PVC_CAT_RC" "0"})]
  (check "準備: 2 回目（同じ鍵）-> key_present・exit 0・init/key add なし"
         (and (= 0 (:exit r)) (logged? r "key_present") (not (restic-sub? r "init")) (not (restic-sub? r "key"))) r))
;; リポジトリはあるが PVC 専用鍵では開けない -> 追加のみ（init しない）
(let [e (setup) r (setup-run e {"STUB_OWNER_CAT_RC" "0" "STUB_PVC_CAT_RC" "12"})]
  (check "準備: 既存リポジトリ・PVC 鍵が未登録 -> init せず key add・exit 0"
         (and (= 0 (:exit r)) (not (restic-sub? r "init")) (restic-sub? r "key")) r))
(let [e (setup) r (setup-run e {"STUB_OWNER_CAT_RC" "12"})]
  (check "準備: あるが本人鍵で開けない -> exit 23 repo_unreadable・init/key add なし"
         (and (= 23 (:exit r)) (logged? r "repo_unreadable") (not (restic-sub? r "init")) (not (restic-sub? r "key"))) r))
(let [e (setup) r (setup-run e {"STUB_OWNER_CAT_RC" "1"})]
  (check "準備: 本人鍵の cat がその他の失敗 -> exit 23・init しない"
         (and (= 23 (:exit r)) (not (restic-sub? r "init"))) r))
(let [e (setup) r (setup-run e {"STUB_OWNER_CAT_RC" "10" "STUB_INIT_RC" "1"})]
  (check "準備: init 失敗 -> exit 24 init_failed・key add なし"
         (and (= 24 (:exit r)) (logged? r "init_failed") (not (restic-sub? r "key"))) r))
(let [e (setup) r (setup-run e {"STUB_OWNER_CAT_RC" "0" "STUB_PVC_CAT_RC" "12" "STUB_KEYADD_RC" "1"})]
  (check "準備: key add 失敗 -> exit 25 key_add_failed・鍵ファイルを残さない"
         (and (= 25 (:exit r)) (logged? r "key_add_failed") (empty? (fs/list-dir (fs/path (:dir e) "tmp")))) r))
(let [e (setup) r (setup-run e {"STUB_OWNER_CAT_RC" "0" "STUB_PVC_CAT_RC" "1"})]
  (check "準備: PVC 鍵の cat がその他の失敗 -> exit 23・key add しない"
         (and (= 23 (:exit r)) (not (restic-sub? r "key"))) r))
(let [e (setup) r (setup-run e {"PVC_KEY" ""})]
  (check "準備: PVC 専用鍵が空 -> exit 26 config_missing・Drive 未接触" (and (= 26 (:exit r)) (empty? (:calls r))) r))
(let [e (setup) r (setup-run e {"PVC_KEY" owner})]
  (check "準備: PVC 専用鍵が本人鍵と同じ -> exit 26（別の鍵であること）" (and (= 26 (:exit r)) (empty? (:calls r))) r))

;; ================================================================ §3-2 中継（MODE=relay）
(defn relay-run [e env] (run e (merge {"MODE" "relay"} env)))
(let [e (setup) r (relay-run e {"STUB_ABOUT" "{\"total\":5000000000000,\"used\":1100000000000,\"free\":3900000000000}"})]
  (check "中継: 空き 3.9 TB -> exit 20・serve を起動しない"
         (and (= 20 (:exit r)) (logged? r "drive_free_low") (empty? (filter #(str/starts-with? % "rclone serve") (:calls r)))) r))
(let [e (setup) r (relay-run e {"STUB_FOLDER" "1" "STUB_SIZE" "1810000000000"})]
  (check "中継: 置き場 1.81 TB -> exit 21・serve を起動しない"
         (and (= 21 (:exit r)) (empty? (filter #(str/starts-with? % "rclone serve") (:calls r)))) r))
(let [e (setup) r (relay-run e {"RCLONE_PASS" ""})]
  (check "中継: 利用者パスワードが空 -> exit 26・Drive 未接触" (and (= 26 (:exit r)) (empty? (:calls r))) r))
(let [e (setup) r (relay-run e {"STUB_SERVE_EXIT" "1"})
      serve (first (filter #(str/starts-with? % "rclone serve") (:calls r)))]
  (check "中継: serve が落ちる -> exit 32 serve_exited" (and (= 32 (:exit r)) (logged? r "serve_exited")) r)
  (check "中継: serve restic・追記専用・利用者別・置き場 gd:boxp1078-codex-restic・:8080"
         (and serve (str/includes? serve "serve restic gd:boxp1078-codex-restic")
              (str/includes? serve "--append-only") (str/includes? serve "--private-repos")
              (str/includes? serve "--addr :8080")) serve)
  (check "中継: 帯域 6M・chunk 32M を中継で掛ける"
         (and serve (str/includes? serve "--bwlimit 6M") (str/includes? serve "--drive-chunk-size 32M")) serve)
  (check "中継: 利用者は環境変数で渡す（引数にパスワードを出さない）"
         (some #(= "serve-env user=codex-workspace pass_set=1" %) (:calls r)) (:calls r))
  (check "中継: ログ・引数に秘密が出ない" (no-secret? r)))
;; 準備待ち（lolice#1757 review P0）: codex-workspace/config が Drive に無い間は受付しない
(defn serve-calls [r] (filter #(str/starts-with? % "rclone serve") (:calls r)))
(defn repo-lsjson? [c] (and (str/starts-with? c "rclone lsjson") (str/includes? c "boxp1078-codex-restic/codex-workspace")))
(let [e (setup) r (relay-run e {"STUB_REPO_READY_FROM" "3" "READY_POLL_SECS" "1" "STUB_SERVE_EXIT" "1"})
      cs (vec (:calls r))
      serve-i (first (keep-indexed #(when (str/starts-with? %2 "rclone serve") %1) cs))
      repo-is (keep-indexed #(when (repo-lsjson? %2) %1) cs)]
  (check "中継: config が 3 回目の確認で出来る -> その後で serve（それまで受付しない）"
         (and serve-i (= 3 (count repo-is)) (every? #(< % serve-i) repo-is)) cs)
  (check "中継: not_ready は 1 回だけ・ready をログ"
         (and (= 1 (count (re-seq #"\"code\":\"not_ready\"" (:out r)))) (logged? r "ready")) (:out r)))
(defn relay-run-for [e env secs]
  (let [r (p/shell {:out :string :err :string :continue true
                    :extra-env (merge {"PATH" (str (:bin e) ":" (System/getenv "PATH")) "STUB_LOG" (:log e)
                                       "TMPDIR" (str (:dir e) "/tmp") "RCLONE" (str (:bin e) "/rclone")
                                       "RCLONE_USER" "codex-workspace" "RCLONE_PASS" "RELAY-SECRET-999"
                                       "MODE" "relay" "READY_POLL_SECS" "1"} env)}
                   "timeout" (str secs) "sh" script)]
    (assoc r :calls (if (fs/exists? (:log e)) (str/split-lines (slurp (:log e))) []))))
(let [e (setup) r (relay-run-for e {"STUB_REPO_READY_FROM" "999"} 4)]
  (check "中継: 準備 Job 前（config 無し）は serve を起動しない（受付しない）"
         (and (empty? (serve-calls r)) (logged? r "not_ready") (>= (count (filter repo-lsjson? (:calls r))) 2)) r))
(let [e (setup) r (relay-run-for e {"STUB_REPO_LSJSON_RC" "3"} 3)]
  (check "中継: 置き場の一覧が失敗 -> 受付しないまま待つ" (and (empty? (serve-calls r)) (logged? r "not_ready")) r))
(let [e (setup) r (relay-run-for e {"STUB_REPO_READY_FROM" "999" "STUB_ABOUT" "{\"total\":5000000000000,\"used\":1100000000000,\"free\":3900000000000}"} 3)]
  (check "中継: 事前確認 NG なら準備待ちに入らない（exit 20）" (and (= 20 (:exit r)) (empty? (filter repo-lsjson? (:calls r)))) r))

;; 受付中の再確認: 2 回目の about で空き不足 -> serve を止めて exit 20
(let [e (setup) t0 (System/currentTimeMillis)
      r (relay-run e {"RECHECK_SECS" "1" "STUB_ABOUT_LOW_FROM" "2"})
      pid (str/trim (slurp (str (:log e) ".servepid")))
      alive? (zero? (:exit (p/shell {:continue true :out :string :err :string} "kill" "-0" pid)))]
  (check "中継: 受付中の再確認で空き不足 -> exit 20" (and (= 20 (:exit r)) (logged? r "drive_free_low")) r)
  (check "中継: 再確認 NG で serve を止める（30 秒待たない・プロセスが残らない）"
         (and (< (- (System/currentTimeMillis) t0) 15000) (not alive?)) {:pid pid :alive alive?}))

;; ================================================================ §3-1 マニフェスト（ns codex-drive-backup）
(defn docs [f] (vec (remove nil? (yaml/parse-string (slurp f) :load-all true))))
(def relay-docs (docs "argoproj/codex-drive-backup/relay.yaml"))
(defn by-kind [ds k] (first (filter #(= k (:kind %)) ds)))
(def deploy (by-kind relay-docs "Deployment"))
(def rpod (get-in deploy [:spec :template :spec]))
(def setup-docs (docs "argoproj/codex-drive-backup/job-repo-setup-1.yaml"))
(def sjob (by-kind setup-docs "Job"))
(def spod (get-in sjob [:spec :template :spec]))
(defn anti-codex? [pod]
  (some #(and (= "kubernetes.io/hostname" (:topologyKey %))
              (= "codex-workspace" (get-in % [:labelSelector :matchLabels :app]))
              (= ["codex-workspace"] (:namespaces %)))
        (get-in pod [:affinity :podAntiAffinity :requiredDuringSchedulingIgnoredDuringExecution])))
(defn secret-names [pod]
  (set (for [c (:containers pod) e (:env c) :let [n (get-in e [:valueFrom :secretKeyRef :name])] :when n] n)))
(doseq [[label pod] [["中継" rpod] ["準備 Job" spod]]]
  (check (str label ": codex-workspace 本体と同じノードに載らない（必須 podAntiAffinity・ns 指定）") (anti-codex? pod))
  (check (str label ": 優先度 drive-backup-low") (= "drive-backup-low" (:priorityClassName pod)))
  (check (str label ": SA トークンを持たない") (false? (:automountServiceAccountToken pod)))
  (check (str label ": amd64 ワーカー") (= "amd64" (get-in pod [:nodeSelector :kubernetes.io/arch])))
  (check (str label ": 非 root・readOnlyRootFilesystem・権限昇格なし")
         (and (true? (get-in pod [:securityContext :runAsNonRoot]))
              (every? #(and (true? (get-in % [:securityContext :readOnlyRootFilesystem]))
                            (false? (get-in % [:securityContext :allowPrivilegeEscalation])))
                      (concat (:containers pod) (:initContainers pod)))))
  (check (str label ": 画像は digest 固定") (every? #(str/includes? (:image %) "@sha256:") (concat (:containers pod) (:initContainers pod))))
  (check (str label ": PVC をマウントしない") (not-any? :persistentVolumeClaim (:volumes pod))))
(check "中継: Drive 認証と利用者パスワードだけ（本人保管鍵・PVC 専用鍵を持たない）"
       (= #{"drive-backup-client" "drive-backup-token" "relay-user-codex-workspace"} (secret-names rpod)) (secret-names rpod))
(check "準備 Job: Drive 認証・本人保管鍵・PVC 専用鍵（利用者パスワードは持たない）"
       (= #{"drive-backup-client" "drive-backup-token" "drive-backup-restic" "codex-workspace-repo-key"} (secret-names spod)) (secret-names spod))
(check "中継: 1 つ（replicas 1・Recreate）" (and (= 1 (get-in deploy [:spec :replicas])) (= "Recreate" (get-in deploy [:spec :strategy :type]))))
(check "準備 Job: 再試行しない（backoffLimit 0）・MODE=setup"
       (and (= 0 (get-in sjob [:spec :backoffLimit]))
            (some #(and (= "MODE" (:name %)) (= "setup" (:value %))) (:env (first (:containers spod))))))
(def pc (by-kind relay-docs "PriorityClass"))
(check "優先度クラス: drive-backup-low は −100・他を追い出さない"
       (and (= "drive-backup-low" (get-in pc [:metadata :name])) (= -100 (:value pc)) (= "Never" (:preemptionPolicy pc))
            (not (:globalDefault pc))))
(def rnp (first (filter #(and (= "NetworkPolicy" (:kind %)) (str/includes? (get-in % [:spec :selector]) "relay")) relay-docs)))
(check "中継の通信: 受信は ns codex-workspace の app=codex-drive-backup-job からの 8080 だけ"
       (let [in (get-in rnp [:spec :ingress])]
         (and (= 1 (count in))
              (str/includes? (str (get-in (first in) [:source :namespaceSelector])) "codex-workspace")
              (= "app == 'codex-drive-backup-job'" (get-in (first in) [:source :selector]))
              (= ["8080"] (map str (get-in (first in) [:destination :ports]))))) (get-in rnp [:spec :ingress]))
(check "中継の通信: Kubernetes API へ出さない" (let [s (pr-str rnp)] (not-any? #(str/includes? s %) ["10.96.0.1" "6443"])))
(def gen (docs "argoproj/codex-drive-backup/generated-keys.yaml"))
(check "生成: PVC 専用鍵と利用者パスワードを 1 回だけ作る（refreshInterval 0）"
       (= #{"codex-workspace-repo-key" "relay-user-codex-workspace" "codex-pack-s3-key"} ; spec §5-2 で案D の S3 互換署名鍵を追加
          (set (map #(get-in % [:spec :target :name])
                    (filter #(and (= "ExternalSecret" (:kind %)) (= "0" (str (get-in % [:spec :refreshInterval])))) gen)))))
(def rbac (docs "argoproj/codex-drive-backup/rbac.yaml"))
(def consent-role (first (filter #(and (= "Role" (:kind %)) (= "consent-secrets" (get-in % [:metadata :name]))) rbac)))
(check "同意ページ（consent）: 既存 3 Secret の get/update/delete はそのまま（lolice#1757 review P0）"
       (some #(and (= #{"drive-backup-client" "drive-backup-token" "drive-backup-restic"} (set (:resourceNames %)))
                   (= #{"get" "update" "delete"} (set (:verbs %)))) (:rules consent-role)) (:rules consent-role))
(check "同意ページ（consent）: PVC 専用鍵・中継パスワードへの権限を持たない"
       (not-any? #(some #{"codex-workspace-repo-key" "relay-user-codex-workspace"} (:resourceNames %)) (:rules consent-role))
       (:rules consent-role))
(def kz (yaml/parse-string (slurp "argoproj/codex-drive-backup/kustomization.yaml")))
(check "kustomization: 中継・準備 Job・生成を含む"
       (every? (set (:resources kz)) ["relay.yaml" "job-repo-setup-1.yaml" "generated-keys.yaml"]) (:resources kz))

(println)
(if (zero? @failures) (println "ALL OK") (do (println @failures "FAILURE(S)") (System/exit 1)))
