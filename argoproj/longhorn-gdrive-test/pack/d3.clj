#!/usr/bin/env bb
;; BOXP-1102: one-shot test Job boxp1102-d3 (Obsidian Projects/longhorn-gdrive-test/spec.md §7.11).
;; 案D with Drive-side encryption: the unchanged pack-s3.clj runs as the adapter pack-s3-crypt
;; whose PACK_REMOTE is an rclone crypt remote over gd:boxp891-longhorn-test/boxp1102-crypt
;; (BackupTarget gdrive-pack-1102). Synthetic 2 GiB volume: full backup, incremental backup,
;; audit of the raw Drive folder (no plaintext names or bytes, every file is crypt, the wrong
;; key reads nothing), full-loss restart of the adapter, restore of both generations with hash
;; comparison, cleanup and an audit that the raw folder is empty.
;; Reuses the helpers of d1.clj / d2.clj (same directory). Only boxp1102-d3-* volumes/PVs/PVCs/
;; Pods and the crypt adapter Pod (app=boxp1102-pack-crypt) are ever created or deleted.
;; The result JSON (numbers, booleans and step names only) goes to /dev/termination-log.
(ns d3
  (:require [cheshire.core :as json]
            [clojure.string :as str]))

(def dir (or (System/getenv "D3_DIR")
             (some-> *file* java.io.File. .getParentFile .getPath)
             "/app"))
(load-file (str dir "/d2.clj"))

;; ---------------------------------------------------------------- re-targeting d1/d2 (§7.11.1-1/2/4)

(def adapter-app "boxp1102-pack-crypt")
(def raw-remote "gd:boxp891-longhorn-test/boxp1102-crypt")

(alter-var-root #'d1/prefix (constantly "boxp1102-"))
(alter-var-root #'d1/config assoc
                :target (or (System/getenv "BACKUP_TARGET") "gdrive-pack-1102")
                :adapter-label (str "app=" adapter-app)
                :run-id (or (System/getenv "RUN_ID") "d3"))
(alter-var-root #'d1/adapter-pod?
                (constantly (fn [p] (and (str/starts-with? (str (get-in p [:metadata :name])) "pack-s3-crypt-")
                                         (= adapter-app (get-in p [:metadata :labels :app]))))))
(alter-var-root #'d2/drive-cap (constantly 3000000000))

(def mib (* 1024 1024))
(def gib (* 1024 mib))

;; ---------------------------------------------------------------- pure (tested in d3-test.bb)

(defn d3-names [run-id]
  (when-not (and (string? run-id) (re-matches #"[a-z0-9]{1,8}" run-id)) (d1/fail! "name_guard"))
  (let [p (str d1/prefix run-id "-")]
    (into {} (for [k [:src :r1 :r2 :w1 :w2 :v1 :v2 :au1 :au2]]
               [k (d1/guard-name! (str p (name k)))]))))

(defn audit-ok?
  "§7.11.2: full = ciphertext only, readable with the key and not without it; empty = nothing left."
  [mode a]
  (let [n #(get a % -1)]
    (boolean
     (and (map? a) (= "" (str (:err a)))
          (case mode
            "full" (and (pos? (n :raw_files)) (zero? (n :plain_names)) (= (n :magic_ok) (n :raw_files))
                        (zero? (n :raw_marker_hits)) (pos? (n :plain_marker_hits))
                        (= (n :dec_files) (n :raw_files)) (pos? (n :dec_packs)) (pos? (n :dec_idx))
                        (pos? (n :dec_meta)) (zero? (n :wrong_files)))
            "empty" (and (zero? (n :raw_files)) (zero? (n :plain_names)) (zero? (n :raw_marker_hits))
                         (zero? (n :wrong_files)))
            false)))))

(defn parse-audit [log-text]
  (some->> (str/split-lines (str log-text))
           (filter #(str/starts-with? % "D3-AUDIT "))
           last
           (#(try (json/parse-string (subs % 9) true) (catch Exception _ nil)))))

;; §7.11.2. Runs in the rclone image (busybox sh). The keys are only in the environment and
;; are passed to `rclone obscure` on stdin; nothing but counts is printed.
(def audit-script
  "set -u
mode=$1; raw=$D3_RAW; err=''
export HOME=/tmp RCLONE_CONFIG=/tmp/rclone.conf
fail() { [ -z \"$err\" ] && err=$1; }
ob() { printf %s \"$1\" | rclone obscure -; }
cnt() { v=$(grep -c -E \"$1\" \"$2\" 2>/dev/null); echo \"${v:-0}\"; }
for r in GDC GDW; do
  export RCLONE_CONFIG_${r}_TYPE=crypt RCLONE_CONFIG_${r}_REMOTE=\"$raw\" \\
    RCLONE_CONFIG_${r}_FILENAME_ENCRYPTION=standard RCLONE_CONFIG_${r}_DIRECTORY_NAME_ENCRYPTION=true
done
RCLONE_CONFIG_GDC_PASSWORD=$(ob \"$CRYPT_PASSWORD\") || fail obscure
RCLONE_CONFIG_GDC_PASSWORD2=$(ob \"$CRYPT_SALT\") || fail obscure
RCLONE_CONFIG_GDW_PASSWORD=$(ob \"wrong-$CRYPT_PASSWORD\") || fail obscure
RCLONE_CONFIG_GDW_PASSWORD2=$RCLONE_CONFIG_GDC_PASSWORD2
export RCLONE_CONFIG_GDC_PASSWORD RCLONE_CONFIG_GDC_PASSWORD2 RCLONE_CONFIG_GDW_PASSWORD RCLONE_CONFIG_GDW_PASSWORD2
# exit 3 = the folder does not exist (nothing there)
lsf() { rclone lsf -R --files-only \"$1\" > \"$2\" 2>/dev/null; rc=$?; [ $rc -eq 3 ] && : > \"$2\" && rc=0; return $rc; }
bytes() { v=$(rclone size --json \"$1\" 2>/dev/null | sed -n 's/.*\"bytes\":\\([0-9]*\\).*/\\1/p'); echo \"${v:-0}\"; }
words='^(backupstore|BlockChecksum|CreatedTime)$'
hits() { tr -c 'A-Za-z' '\\n' | grep -c -E \"$words\"; }
lsf \"$raw\" /tmp/raw.txt || fail list_raw
raw_files=$(wc -l < /tmp/raw.txt | tr -d ' ')
plain_names=$(cnt '(^|/)(packs|idx|meta|backupstore|volumes|blocks|locks)(/|$)|[.](pack|json|cfg|blk|lck)$|boxp1102|boxp1091' /tmp/raw.txt)
magic_ok=0
while IFS= read -r f; do
  h=$(rclone cat --count 8 \"$raw/$f\" < /dev/null 2>/dev/null | head -c 6)
  [ \"$h\" = RCLONE ] && magic_ok=$((magic_ok + 1))
done < /tmp/raw.txt
raw_marker_hits=0
if [ \"$raw_files\" -gt 0 ]; then
  raw_marker_hits=$( (rclone cat \"$raw\" 2>/dev/null; echo $? > /tmp/rc.cat) | hits)
  [ \"$(cat /tmp/rc.cat)\" = 0 ] || fail cat_raw
fi
plain_marker_hits=0
if [ \"$mode\" = full ]; then
  plain_marker_hits=$( (rclone cat gdc:idx 2>/dev/null; rclone cat gdc:meta 2>/dev/null) | hits)
fi
lsf gdc: /tmp/dec.txt || fail list_dec
dec_files=$(wc -l < /tmp/dec.txt | tr -d ' ')
dec_packs=$(cnt '^packs/.*[.]pack$' /tmp/dec.txt)
dec_idx=$(cnt '^idx/.*[.]json$' /tmp/dec.txt)
dec_meta=$(cnt '^meta/' /tmp/dec.txt)
lsf gdw: /tmp/wrong.txt || fail list_wrong
wrong_files=$(wc -l < /tmp/wrong.txt | tr -d ' ')
raw_bytes=$(bytes \"$raw\"); dec_bytes=$(bytes gdc:)
printf 'D3-AUDIT {\"mode\":\"%s\",\"raw_files\":%d,\"plain_names\":%d,\"magic_ok\":%d,\"raw_marker_hits\":%d,\"plain_marker_hits\":%d,\"dec_files\":%d,\"dec_packs\":%d,\"dec_idx\":%d,\"dec_meta\":%d,\"wrong_files\":%d,\"raw_bytes\":%d,\"dec_bytes\":%d,\"err\":\"%s\"}\\n' \\
  \"$mode\" \"$raw_files\" \"$plain_names\" \"$magic_ok\" \"$raw_marker_hits\" \"$plain_marker_hits\" \"$dec_files\" \"$dec_packs\" \"$dec_idx\" \"$dec_meta\" \"$wrong_files\" \"$raw_bytes\" \"$dec_bytes\" \"$err\"
")

(def audit-image
  (or (System/getenv "AUDIT_IMAGE")
      "docker.io/rclone/rclone:1.76.0@sha256:7cbeec24a44f206067597c0368be4de90ae19a64d5113c7d1938bd737a81e466"))

(defn- secret-env [n secret key] {:name n :valueFrom {:secretKeyRef {:name secret :key key}}})

(defn audit-pod [pod-name mode]
  (when-not (#{"full" "empty"} mode) (d1/fail! "name_guard"))
  {:apiVersion "v1" :kind "Pod"
   :metadata {:name (d1/guard-name! pod-name) :labels {:app "boxp1102-audit"}}
   :spec {:restartPolicy "Never" :automountServiceAccountToken false :enableServiceLinks false
          ;; Same as the adapter: the Pod CIDR overlaps Google public IPs.
          :hostAliases [{:ip "172.217.221.95" :hostnames ["oauth2.googleapis.com"]}
                        {:ip "172.217.112.4" :hostnames ["oauth2.googleapis.com"]}
                        {:ip "172.217.119.4" :hostnames ["oauth2.googleapis.com"]}]
          :securityContext {:runAsNonRoot true :runAsUser 65532 :runAsGroup 65532
                            :seccompProfile {:type "RuntimeDefault"}}
          :containers [{:name "audit" :image audit-image
                        :command ["sh" "-c" audit-script "audit" mode]
                        :env [{:name "D3_RAW" :value raw-remote}
                              {:name "RCLONE_CONFIG_GD_TYPE" :value "drive"}
                              {:name "RCLONE_CONFIG_GD_SCOPE" :value "drive.file"}
                              (secret-env "RCLONE_CONFIG_GD_CLIENT_ID" "rclone-drive-client" "client_id")
                              (secret-env "RCLONE_CONFIG_GD_CLIENT_SECRET" "rclone-drive-client" "client_secret")
                              (secret-env "RCLONE_CONFIG_GD_TOKEN" "rclone-drive-token" "token")
                              (secret-env "CRYPT_PASSWORD" "boxp1102-crypt-key" "password")
                              (secret-env "CRYPT_SALT" "boxp1102-crypt-salt" "password")]
                        :resources {:requests {:cpu "50m" :memory "64Mi"} :limits {:memory "256Mi"}}
                        :securityContext {:allowPrivilegeEscalation false :readOnlyRootFilesystem true
                                          :capabilities {:drop ["ALL"]}}
                        :volumeMounts [{:name "tmp" :mountPath "/tmp"}]}]
          :volumes [{:name "tmp" :emptyDir {:medium "Memory" :sizeLimit "16Mi"}}]}})

(defn overall "§7.11.1-6" [{:keys [backups audit rebuild restores cleanup]}]
  (if (and (= 2 (count backups))
           (audit-ok? "full" (:full audit)) (audit-ok? "empty" (:empty audit))
           (true? (:ok rebuild))
           (= #{"r1" "r2"} (set (map :gen (filter :hash_match restores))))
           (= "ok" cleanup))
    "ok" "failed"))

(defn summary [st]
  (let [{:keys [result step at backups audit rebuild restores drive cleanup http detail]} st]
    (cond-> {:result result :step step :at at :end (str (java.time.Instant/now))
             :backups (vec backups) :audit audit :rebuild rebuild :restores (vec restores)
             :drive drive :cleanup (or cleanup "kept")}
      http (assoc :http http)
      detail (assoc :detail (d1/safe-detail detail)))))

;; ---------------------------------------------------------------- io

(def names (delay (d3-names (:run-id d1/config))))
(def log d1/log)

(defn run-audit! [st pod-name mode]
  (log "audit" mode)
  (swap! d2/created update :pods conj pod-name)
  (let [r (d1/k8s :post (d1/ns-path "/pods") (audit-pod pod-name mode))]
    (when-not (<= 200 (:status r) 299) (d1/fail! (str "audit_" mode "_create") {:http (:status r)})))
  (let [a (d1/wait-until (str "audit_" mode "_timeout") 3600
                         #(let [phase (get-in (d1/k8s :get (d1/ns-path "/pods/" pod-name)) [:body :status :phase])]
                            (when (#{"Succeeded" "Failed"} phase)
                              (or (parse-audit (:raw (d1/k8s :get (d1/ns-path "/pods/" pod-name "/log"))))
                                  {:err "no_line"}))))]
    (d2/delete-pod! pod-name)
    (swap! st assoc-in [:audit (keyword mode)] a)
    a))

;; data size at generation n (for restore MiB/s): d1's generations 1 and 2.
(def g1-bytes (+ (* 640 mib) (d2/log-append-bytes 1 20000000) (* 1000 8192)))
(def g2-bytes (+ g1-bytes (* 48 mib) (- (* 300 8192)) (d2/log-append-bytes 20000001 21000000)))

(defn run! [st]
  (let [{:keys [src r1 r2 w1 w2 v1 v2 au1]} @names
        row! (fn [n b] (swap! st update :backups (fnil conj []) (d2/backup-row n b nil)))]
    (d2/create-volume! src (* 2 gib) {})
    (d1/wait-volume src #(= "detached" (:state %)) "volume_create" 600)
    (d1/expose-volume! src)
    ;; writer pods hold the volume until their backup is done (§7.10.1-5, same order).
    (let [h1 (d2/run-pod! w1 src d1/write-1-script false "write_1")
          b1 (d2/timed-backup! st src (str src "-s1") "b1")
          _ (d2/delete-pod! w1)
          _ (row! "b1" b1)
          h2 (d2/run-pod! w2 src d1/write-2-script false "write_2")
          b2 (d2/timed-backup! st src (str src "-s2") "b2")
          _ (d2/delete-pod! w2)
          _ (row! "b2" b2)]
      (Thread/sleep 20000)
      ;; §7.11.1-5-5 audit while both generations are on Drive
      (when-not (audit-ok? "full" (run-audit! st au1 "full")) (d1/fail! "audit_plaintext"))
      ;; §7.11.1-5-6 full-loss restart: new Pod, empty work dir, crypt config rebuilt from the key
      (let [before (d2/stats! st)
            {:keys [boot]} (d1/kill-adapter! "rebuild_restart")
            ok (and (= (:packs before) (:packs boot)) (= (:live_blocks before) (:blocks boot)))]
        (swap! st assoc :rebuild {:ok ok :secs (:secs boot) :packs (:packs boot) :blocks (:blocks boot)})
        (when-not ok (d1/fail! "rebuild_mismatch")))
      ;; §7.11.1-5-7 restore both generations through the rebuilt adapter
      (swap! st update :restores (fnil conj []) (d2/timed-restore! r1 (* 2 gib) (:backup b1) v1 h1 "r1" g1-bytes))
      (d2/delete-volume! r1)
      (swap! st update :restores (fnil conj []) (d2/timed-restore! r2 (* 2 gib) (:backup b2) v2 h2 "r2" g2-bytes))
      (d2/delete-volume! r2))))

(defn cleanup! [st]
  (let [{:keys [src au2]} @names]
    (doseq [p (:pods @d2/created)] (try (d2/delete-pod! p) (catch Exception _ nil)))
    (doseq [v (:volumes @d2/created)] (try (d2/delete-volume! v) (catch Exception _ nil)))
    (try (d2/delete-backup-volume! src) (catch Exception _ nil))
    (try
      (d1/wait-until "cleanup" 1800 #(let [s (d2/stats! st)] (and s (zero? (:live_blocks s)) (zero? (:packs s)))))
      (Thread/sleep 30000)
      (let [{:keys [boot]} (d1/kill-adapter! "cleanup_restart")
            adapter-empty (and (zero? (:packs boot)) (zero? (:blocks boot)) (zero? (:meta boot)))
            a (run-audit! st au2 "empty")]
        (swap! st assoc :cleanup (if (and adapter-empty (audit-ok? "empty" a)
                                          (empty? (:pods @d2/created)) (empty? (:volumes @d2/created)))
                                   "ok" "ng")))
      (catch Exception _ (swap! st assoc :cleanup "ng")))))

(defn -main []
  (let [st (atom {:at (str (java.time.Instant/now)) :step "start" :backups [] :restores []})]
    (if-not (d2/start-allowed? (d2/hhmm-now))
      (swap! st assoc :result "skipped" :step "window")
      (do
        (try
          (d1/wait-until "target_not_ready" 900
                         #(true? (:available (:body (d1/lh :get (str "/v1/backuptargets/" (:target d1/config)))))))
          (let [pod (d1/wait-adapter! "adapter_not_ready" nil)
                boot (d1/last-event (d1/adapter-log pod) "boot")]
            (when-not (and (zero? (or (:packs boot) -1)) (zero? (or (:meta boot) -1)))
              (swap! st assoc :cleanup "kept")
              (d1/fail! "store_not_empty")))
          (run! st)
          (swap! st assoc :step "done")
          (catch Exception e (d2/err! st e)))
        (when-not (= "kept" (:cleanup @st)) (cleanup! st))
        (swap! st assoc :result (overall @st))))
    (let [out (json/generate-string (summary @st))]
      (log (str "D3-RESULT " out))
      (try (spit (:result-file d1/config) out) (catch Exception _ nil))
      (System/exit (if (= "ok" (:result @st)) 0 1)))))

(when (= *file* (System/getProperty "babashka.file")) (-main))
