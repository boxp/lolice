#!/usr/bin/env bb
;; BOXP-1173 E1（Obsidian Projects/codex-drive-backup/spec.md §6-5a）のテスト。
;; 期待値は仕様 §6-5a の表・例と、§5-2 の鍵の例（openssl で求めた値）から。実装からは写さない。
;; rclone はスタブ（設定の password が正しい鍵のときだけ中身を返す）。実 Drive・実 crypt の挙動ではない
;; （本番の実行が最初の実測）。
(require '[clojure.string :as str] '[babashka.process :as p] '[babashka.fs :as fs] '[clj-yaml.core :as yaml] '[cheshire.core :as json])

(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok? (println "ok  " label)
      (do (swap! failures inc) (println "FAIL" label (or detail "")))))

(def script "argoproj/codex-drive-backup/pack/e1-key-check.clj")
(def k-good "example-restic-key")
;; §5-2 の例: password は 0ba7524d…、salt は 16dc568d…（スタブの obscure は先頭 8 桁に OBS- を付ける）。
(def good-obs "OBS-0ba7524d")

(def stub
  "#!/bin/sh
cmd=$1; shift
echo \"$cmd\" >> \"$STUB_LOG\"
case \"$cmd\" in
  obscure) read -r x; echo \"OBS-$(printf %s \"$x\" | cut -c1-8)\"; exit 0 ;;
  lsjson|cat) ;;
  *) exit 9 ;;
esac
target=$1; shift
off=0; cnt=; conf=
while [ $# -gt 0 ]; do
  case \"$1\" in
    --offset) off=$2; shift ;;
    --count) cnt=$2; shift ;;
    --config) conf=$2; shift ;;
  esac
  shift
done
bad=0
grep -q \"^password = $STUB_GOOD\\$\" \"$conf\" 2>/dev/null || bad=1
grep -q '^password2 = OBS-16dc568d$' \"$conf\" 2>/dev/null || bad=1
path=${target#gdc:}
if [ \"$cmd\" = lsjson ]; then
  [ \"${STUB_LS_RC:-0}\" = 0 ] || exit 1
  [ $bad = 0 ] || { echo '[]'; exit 0; }
  [ -d \"$STUB_ROOT/$path\" ] || exit 3
  (cd \"$STUB_ROOT/$path\" && find . -type f | sed 's|^\\./||' | sort | awk 'BEGIN{printf \"[\"} {printf \"%s{\\\"Path\\\":\\\"%s\\\"}\", (NR>1?\",\":\"\"), $0} END{print \"]\"}')
else
  [ $bad = 0 ] || exit 1
  f=\"$STUB_ROOT/$path\"
  [ -f \"$f\" ] || exit 3
  if [ -n \"$cnt\" ]; then tail -c +$((off + 1)) \"$f\" | head -c \"$cnt\"; else cat \"$f\"; fi
fi
")

(defn sha256-hex [^String s]
  (-> (p/shell {:in s :out :string} "sha256sum") :out (str/split #" ") first))

(def vol-a "pvc-aaaaaaaa-0000-0000-0000-000000000001")
(def vol-b "pvc-bbbbbbbb-0000-0000-0000-000000000002")
(defn cfg-path [root v] (str root "/meta/backupstore/volumes/aa/bb/" v "/volume.cfg"))

(defn fixture
  "Drive 上の置き場（復号後の見え方）を作る。opts で壊す。"
  [{:keys [skip-vol-b cfg-name-b no-idx sha idx-only-del block gone-pack-newest only-gone]}]
  (let [root (str (fs/create-temp-dir))
        pack-bytes "0123456789ABCDEF"
        blk (subs pack-bytes 2 7)]
    (doseq [[v nm] [[vol-a vol-a] [vol-b (or cfg-name-b vol-b)]]
            :when (not (and skip-vol-b (= v vol-b)))]
      (fs/create-dirs (fs/parent (cfg-path root v)))
      (spit (cfg-path root v) (json/generate-string {"Name" nm "Size" "1"})))
    (fs/create-dirs (str root "/meta/backupstore/volumes/aa/bb/" vol-a "/backups"))
    (spit (str root "/meta/backupstore/volumes/aa/bb/" vol-a "/backups/backup_x.cfg") "{}")
    (fs/create-dirs (str root "/packs"))
    (spit (str root "/packs/p1.pack") (or block pack-bytes))
    (when-not no-idx
      (fs/create-dirs (str root "/idx"))
      (spit (str root "/idx/0000000001.json")
            (json/generate-string {"v" 1 "seq" 1 "pack" "p0" "size" 16
                                   "add" [["backupstore/volumes/aa/bb/x/blocks/00/00/old.blk" 0 4 "00"]]}))
      (spit (str root "/idx/0000000002.json")
            (json/generate-string
             (if idx-only-del
               {"v" 1 "seq" 2 "del" ["k"]}
               {"v" 1 "seq" 2 "pack" "p1" "size" 16
                "add" [["backupstore/volumes/aa/bb/x/blocks/ab/cd/x.blk" 2 5 (or sha (sha256-hex blk))]
                       ["backupstore/volumes/aa/bb/x/blocks/ab/cd/y.blk" 7 5 "ffff"]]})))
      ;; 新しい方に add の無い索引（削除だけ）が挟まっても、次に新しい add つきを使う。
      (when-not idx-only-del
        (spit (str root "/idx/0000000003.json") (json/generate-string {"v" 1 "seq" 3 "del" ["k"]})))
      ;; compaction で消えた pack を指す add が新しい方に残っていても、pack が現存する索引まで下がる。
      (when (or gone-pack-newest only-gone)
        (spit (str root "/idx/0000000004.json")
              (json/generate-string {"v" 1 "seq" 4 "pack" "p9" "size" 16 "add" [["k9" 0 4 "00"]]})))
      (when only-gone (fs/delete (str root "/packs/p1.pack")) (spit (str root "/packs/other.pack") "x")))
    root))

(defn run [{:keys [k volumes fx env] :or {k k-good volumes (str vol-a "," vol-b)}}]
  (let [d (str (fs/create-temp-dir))
        r (str d "/rclone") conf (str d "/rclone.conf") log (str d "/log")
        root (fixture (or fx {}))]
    (spit r stub) (fs/set-posix-file-permissions r "rwxr-xr-x") (spit log "")
    (let [res (p/shell {:out :string :err :string :continue true
                        :extra-env (merge {"RCLONE" r "CONF_PATH" conf "E1_K" k "E1_VOLUMES" volumes
                                           "STUB_ROOT" root "STUB_LOG" log "STUB_GOOD" good-obs}
                                          env)}
                       "bb" script)
          line (some #(when (str/starts-with? % "E1-KEY-CHECK ") %) (str/split-lines (:out res)))]
      (assoc res :conf (when (fs/exists? conf) (slurp conf))
             :cmds (set (remove str/blank? (str/split-lines (slurp log))))
             :lines (remove str/blank? (str/split-lines (:out res)))
             :json (when line (json/parse-string (subs line (count "E1-KEY-CHECK ")) true))))))

(defn expect [label r exit code]
  (check (str label ": exit " exit " code " code)
         (and (= exit (:exit r)) (= code (get-in r [:json :code])))
         (str "exit=" (:exit r) " out=" (:out r) " err=" (:err r))))

(if-not (fs/exists? script)
  (check "e1-key-check.clj exists" false)
  (do
    ;; 例 1 行目: 正しい K
    (let [r (run {})]
      (expect "good key" r 0 "done")
      (check "good key: ok, 2 volumes, 2 cfg, block sha ok"
             (= {:ok true :volumes 2 :cfg_ok 2 :block_sha_ok true}
                (select-keys (:json r) [:ok :volumes :cfg_ok :block_sha_ok])) (:out r))
      (check "good key: idx_segments counts the idx files" (= 3 (get-in r [:json :idx_segments])) (:out r))
      (check "good key: output is the single E1-KEY-CHECK line" (= 1 (count (:lines r))) (:out r))
      (check "good key: only read operations (lsjson, cat) and the local obscure"
             (= #{"obscure" "lsjson" "cat"} (:cmds r)) (:cmds r))
      (check "good key: K, derived keys and obscured values are not printed"
             (not-any? #(str/includes? (str (:out r) (:err r)) %)
                       [k-good "0ba7524def" "16dc568d55" "OBS-"]))
      (check "good key: conf has the same crypt shape as the adapter (§5-2)"
             (= (:conf r)
                (str "[gdc]\ntype = crypt\nremote = gd:boxp1078-codex-longhorn\nfilename_encryption = standard\n"
                     "directory_name_encryption = true\npassword = OBS-0ba7524d\npassword2 = OBS-16dc568d\n"))
             (:conf r)))
    ;; 例 3 行目: 末尾の改行・空白は落とす
    (expect "trailing newline" (run {:k (str k-good "\n")}) 0 "done")
    (expect "trailing CRLF and space" (run {:k (str k-good " \r\n")}) 0 "done")
    ;; 例 2 行目: 1 文字違う K
    (let [r (run {:k "example-restic-kez"})]
      (expect "wrong key" r 30 "meta_unreadable")
      (check "wrong key: ok=false" (false? (get-in r [:json :ok])))
      (check "wrong key: no cat was attempted" (not (contains? (:cmds r) "cat")) (:cmds r)))
    (expect "listing fails" (run {:env {"STUB_LS_RC" "1"}}) 30 "meta_unreadable")
    ;; 空の K
    (let [r (run {:k ""})]
      (expect "empty key" r 21 "no_key")
      (check "empty key: Drive is not called" (empty? (:cmds r)) (:cmds r)))
    (let [r (run {:k " \n"})] (expect "blank key" r 21 "no_key"))
    ;; 例 4 行目: 指定した volume の volume.cfg がまだ無い
    (let [r (run {:fx {:skip-vol-b true}})]
      (expect "cfg missing" r 31 "cfg_missing")
      (check "cfg missing: names the volume" (= vol-b (get-in r [:json :volume])) (:out r)))
    (let [r (run {:fx {:cfg-name-b "pvc-other"}})]
      (expect "cfg name mismatch" r 31 "cfg_mismatch")
      (check "cfg mismatch: names the volume" (= vol-b (get-in r [:json :volume])) (:out r)))
    ;; 指定した volume が 1 つだけならそれだけを確かめる
    (let [r (run {:volumes vol-a :fx {:skip-vol-b true}})]
      (expect "one volume" r 0 "done")
      (check "one volume: volumes=1" (= 1 (get-in r [:json :volumes]))))
    (expect "no volumes given" (run {:volumes ""}) 31 "cfg_missing")
    ;; 索引
    (expect "no idx" (run {:fx {:no-idx true}}) 32 "idx_unreadable")
    (expect "add segments only without a block" (run {:fx {:idx-only-del true}}) 32 "idx_unreadable")
    (let [r (run {:fx {:gone-pack-newest true}})]
      (expect "newest add points to a compacted (gone) pack: falls back to a live pack" r 0 "done")
      (check "gone pack: idx_segments=4" (= 4 (get-in r [:json :idx_segments])) (:out r)))
    (expect "every recent add points to a gone pack" (run {:fx {:only-gone true}}) 32 "idx_unreadable")
    ;; ブロック
    (expect "block sha mismatch" (run {:fx {:sha (apply str (repeat 64 "0"))}}) 33 "block_mismatch")
    (expect "pack shorter than the block range" (run {:fx {:block "01"}}) 33 "block_mismatch")))

;; --- マニフェスト（§6-5a） -----------------------------------------------------------
(defn build [dir] (->> (p/shell {:out :string} "kustomize" "build" dir) :out
                       (#(str/split % #"\n---\n")) (map yaml/parse-string) (remove nil?)))
(def docs (build "argoproj/codex-drive-backup"))
(defn doc-of [kind name] (first (filter #(and (= kind (:kind %)) (= name (get-in % [:metadata :name]))) docs)))

(let [job (doc-of "Job" "codex-drive-e1-check-1")
      pod (get-in job [:spec :template :spec])
      cs (concat (:initContainers pod) (:containers pod))
      c (first (filter #(= "e1-check" (:name %)) (:containers pod)))
      env (into {} (map (juxt :name identity) (:env c)))
      secret-refs (set (concat (keep #(get-in % [:valueFrom :secretKeyRef :name]) (mapcat :env cs))
                               (keep #(get-in % [:secret :secretName]) (:volumes pod))
                               (keep #(get-in % [:secretRef :name]) (mapcat :envFrom cs))))]
  (check "job: exists in ns codex-drive-backup" (= "codex-drive-backup" (get-in job [:metadata :namespace])))
  (check "job: one shot (backoffLimit 0, restartPolicy Never, deadline set)"
         (and (= 0 (get-in job [:spec :backoffLimit])) (= "Never" (:restartPolicy pod))
              (pos? (or (get-in job [:spec :activeDeadlineSeconds]) 0))))
  (check "job: K comes only from drive-backup-restic-e1 (key password)"
         (= {:name "drive-backup-restic-e1" :key "password"} (get-in env ["E1_K" :valueFrom :secretKeyRef])))
  (check "job: the in-cluster K Secret drive-backup-restic is not referenced; only Drive auth and the re-entered K"
         (= #{"drive-backup-restic-e1" "drive-backup-client" "drive-backup-token"} secret-refs) secret-refs)
  (check "job: no Secret is optional (a missing Secret must not run a check with an empty key)"
         (not-any? #(true? (get-in % [:valueFrom :secretKeyRef :optional])) (mapcat :env cs)))
  (check "job: volumes are codex-workspace-home and ark (§6-1)"
         (= "pvc-f81b80fe-11e7-4539-b36a-dbe28416f524,pvc-e1d6175b-c3d9-40db-8947-d08e07e6aa43"
            (get-in env ["E1_VOLUMES" :value])))
  (check "job: drive.file scope, same as the adapter" (= "drive.file" (get-in env ["RCLONE_CONFIG_GD_SCOPE" :value])))
  (check "job: no service account token" (false? (:automountServiceAccountToken pod)))
  (check "job: not on the codex-workspace node (same placement as the adapter)"
         (= [{:topologyKey "kubernetes.io/hostname" :namespaces ["codex-workspace"]
              :labelSelector {:matchLabels {:app "codex-workspace"}}}]
            (get-in pod [:affinity :podAntiAffinity :requiredDuringSchedulingIgnoredDuringExecution])))
  (check "job: every container is non-root, read-only root, no capabilities"
         (and (seq cs) (true? (get-in pod [:securityContext :runAsNonRoot]))
              (every? #(and (true? (get-in % [:securityContext :readOnlyRootFilesystem]))
                            (false? (get-in % [:securityContext :allowPrivilegeEscalation]))
                            (= ["ALL"] (get-in % [:securityContext :capabilities :drop]))) cs)))
  (check "job: crypt conf lives in memory" (some #(and (= "conf" (:name %)) (= "Memory" (get-in % [:emptyDir :medium]))) (:volumes pod)))
  (check "job: no PVC, no hostPath" (not-any? #(or (:persistentVolumeClaim %) (:hostPath %)) (:volumes pod)))
  (check "job: images are pinned by digest" (every? #(re-find #"@sha256:[0-9a-f]{64}$" (:image %)) cs))
  (let [np (doc-of "NetworkPolicy" "codex-drive-e1-check")
        label (get-in job [:spec :template :metadata :labels :app])]
    (check "netpol: selects the job pod only" (and (some? label) (= (str "app == '" label "'") (get-in np [:spec :selector]))))
    (check "netpol: label is not shared with the adapter, relay, setup or consent"
           (not (contains? #{"codex-pack" "relay" "codex-drive-backup-setup" "codex-drive-backup-consent"} label)))
    (check "netpol: no ingress, egress only DNS and public 443"
           (and (= ["Ingress" "Egress"] (get-in np [:spec :types])) (nil? (get-in np [:spec :ingress]))
                (= [[53] [53] [443]] (mapv #(get-in % [:destination :ports]) (get-in np [:spec :egress])))
                (= ["10.0.0.0/8" "172.16.0.0/12" "192.168.0.0/16" "192.178.0.0/16"]
                   (get-in (last (get-in np [:spec :egress])) [:destination :notNets]))))))
;; アダプタを巻き添えで再起動しない: 検査のスクリプトは別の ConfigMap に入れ、codex-pack-script の中身は変えない。
(let [cm (first (filter #(and (= "ConfigMap" (:kind %)) (str/starts-with? (get-in % [:metadata :name]) "codex-pack-script")) docs))
      e1 (first (filter #(and (= "ConfigMap" (:kind %)) (str/starts-with? (get-in % [:metadata :name]) "codex-drive-e1-check-script")) docs))]
  (check "adapter ConfigMap still holds exactly the adapter and its init"
         (= #{:pack-s3.clj :codex-pack-init.clj} (set (keys (:data cm)))) (keys (:data cm)))
  (check "e1 ConfigMap holds the check and the shared derivation code"
         (= #{:e1-key-check.clj :codex-pack-init.clj} (set (keys (:data e1)))) (keys (:data e1))))
(let [rv (json/parse-string (slurp "renovate.json") true)
      off (set (mapcat :matchFileNames (filter #(false? (:enabled %)) (:packageRules rv))))]
  (check "renovate does not update the one-shot job"
         (contains? off "argoproj/codex-drive-backup/job-e1-check-1.yaml")))

(println (if (zero? @failures) "ALL OK" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
