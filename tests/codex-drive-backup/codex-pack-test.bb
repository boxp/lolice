#!/usr/bin/env bb
;; BOXP-1078 案D 本番（Obsidian Projects/codex-drive-backup/spec.md §5）のテスト。
;; 期待値は仕様 §5-2〜§5-4 の例と、鍵の導出は openssl（実装と別の実装）から求める。
;; rclone は応答を返すスタブで、実 Drive・実 Longhorn の挙動ではない（本番の初回で確かめる）。
(require '[clojure.string :as str] '[babashka.process :as p] '[babashka.fs :as fs] '[clj-yaml.core :as yaml] '[cheshire.core :as json])

(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok? (println "ok  " label)
      (do (swap! failures inc) (println "FAIL" label (or detail "")))))

(def init-path "argoproj/codex-drive-backup/pack/codex-pack-init.clj")
(def init-ns-loaded?
  (try (load-file init-path) true (catch Exception e (println "load failed:" (ex-message e)) false)))
(defn f [sym] (when init-ns-loaded? (ns-resolve 'codex-pack-init sym)))

;; --- §5-3: アダプタは試験版と同じバイト列 ---------------------------------------
(let [a (fs/file "argoproj/codex-drive-backup/pack/pack-s3.clj")
      b (fs/file "argoproj/longhorn-gdrive-test/pack/pack-s3.clj")]
  (check "pack-s3.clj is a byte-identical copy of the tested adapter"
         (and (fs/exists? a) (= (seq (fs/read-all-bytes a)) (seq (fs/read-all-bytes b))))))

;; --- §5-2: 鍵の導出 ----------------------------------------------------------------
(defn openssl-hmac [k msg]
  (-> (p/shell {:in msg :out :string} "openssl" "dgst" "-sha256" "-hmac" k "-r") :out (str/split #" ") first))

(when-let [derive (f 'derive-keys)]
  (let [ex (derive "example-restic-key")]
    (check "spec example password"
           (= (:password ex) "0ba7524defff4151bd968962c0ce17620c3d32ffe643bed1fbbfd42a2584457a"))
    (check "spec example salt"
           (= (:salt ex) "16dc568d55dba3a3adb4e82706064d52228ea57fe5707c7ae80bb131ad2a79d5")))
  (doseq [k ["Abc123xyz" "k" (apply str (repeat 48 "Z9")) "日本語の鍵"]]
    (let [d (derive k)]
      (check (str "password = openssl HMAC for key len " (count k))
             (= (:password d) (openssl-hmac k "boxp1078/codex-longhorn/crypt-password/v1")))
      (check (str "salt = openssl HMAC for key len " (count k))
             (= (:salt d) (openssl-hmac k "boxp1078/codex-longhorn/crypt-salt/v1")))
      (check "password and salt differ and differ from K"
             (and (not= (:password d) (:salt d)) (not= (:password d) k)))))
  (check "blank K is refused"
         (try (derive "") false (catch Exception _ true)))
  (check "nil K is refused"
         (try (derive nil) false (catch Exception _ true))))
(check "derive-keys exists" (some? (f 'derive-keys)))

;; --- §5-3: 容量の判定（例の表） ---------------------------------------------------
(when-let [v (f 'capacity-verdict)]
  (doseq [[label in code] [["first boot, no folder" {:free 4860000000000 :sizes [0 81600000000]} "ok"]
                           ["free 3.9 TB" {:free 3900000000000 :sizes [0 81600000000]} "free_low"]
                           ["free exactly 4 TB" {:free 4000000000000 :sizes [0 0]} "ok"]
                           ["total 1.81 TB" {:free 4500000000000 :sizes [1728400000000 81600000000]} "over_cap"]
                           ["total exactly 1.8 TB" {:free 4500000000000 :sizes [1718400000000 81600000000]} "ok"]
                           ["about failed" {:free nil :sizes [0 0]} "about_failed"]
                           ["size unknown" {:free 4500000000000 :sizes [nil 0]} "size_failed"]]]
    (let [r (v in)]
      (check (str "capacity: " label " -> " code)
             (and (= code (:code r)) (= (= code "ok") (:ok r))) r))))
(check "capacity-verdict exists" (some? (f 'capacity-verdict)))

;; --- §5-2: crypt 設定の形（BOXP-1102 で試した形と同じ） ------------------------------
(when-let [c (f 'crypt-conf)]
  (check "crypt conf"
         (= (c "gd:boxp1078-codex-longhorn" "OP" "OS")
            "[gdc]\ntype = crypt\nremote = gd:boxp1078-codex-longhorn\nfilename_encryption = standard\ndirectory_name_encryption = true\npassword = OP\npassword2 = OS\n")))

;; --- init 全体（スタブ rclone） ------------------------------------------------------
(def stub
  "#!/bin/sh
case \"$1\" in
  about) [ \"${STUB_ABOUT_RC:-0}\" = 0 ] || exit 1; echo \"{\\\"total\\\":5000000000000,\\\"free\\\":${STUB_FREE:-4860000000000}}\" ;;
  lsjson) echo \"${STUB_DIRS:-[]}\" ;;
  size) case \"$2\" in *restic) echo '{\"count\":10,\"bytes\":81600000000}' ;; *) echo \"{\\\"count\\\":1,\\\"bytes\\\":${STUB_LH:-0}}\" ;; esac ;;
  obscure) read -r x; echo \"OBS-$(printf %s \"$x\" | cut -c1-8)\" ;;
  *) exit 9 ;;
esac
")
(defn run-init [env]
  (let [d (str (fs/create-temp-dir))
        r (str d "/rclone") conf (str d "/rclone.conf")]
    (spit r stub) (fs/set-posix-file-permissions r "rwxr-xr-x")
    (let [res (p/shell {:out :string :err :string :continue true
                        :extra-env (merge {"RCLONE" r "CONF_PATH" conf} env)}
                       "bb" init-path)]
      (assoc res :conf (when (fs/exists? conf) (slurp conf))))))

(let [r (run-init {"CODEX_PACK_K" "example-restic-key"
                   "STUB_DIRS" "[{\"Name\":\"boxp1078-codex-restic\"}]"})]
  (check "init ok: exit 0" (zero? (:exit r)) (:out r))
  (check "init ok: conf written with obscured derived keys"
         (and (:conf r) (str/includes? (:conf r) "password = OBS-0ba7524d")
              (str/includes? (:conf r) "password2 = OBS-16dc568d")
              (str/includes? (:conf r) "remote = gd:boxp1078-codex-longhorn")))
  (check "init ok: K and derived keys are not printed"
         (not-any? #(str/includes? (str (:out r) (:err r)) %)
                   ["example-restic-key" "0ba7524def" "16dc568d55"]))
  (check "init ok: CODEX-PACK-INIT done line"
         (str/includes? (:out r) "\"step\":\"done\"")))
(let [r (run-init {"CODEX_PACK_K" "k" "STUB_FREE" "3900000000000"})]
  (check "init free_low: exit 20, no conf" (and (= 20 (:exit r)) (nil? (:conf r)) (str/includes? (:out r) "free_low"))))
(let [r (run-init {"CODEX_PACK_K" "k" "STUB_ABOUT_RC" "1"})]
  (check "init about failed: exit 20" (and (= 20 (:exit r)) (str/includes? (:out r) "about_failed"))))
(let [r (run-init {"CODEX_PACK_K" "k" "STUB_LH" "1800000000000"
                   "STUB_DIRS" "[{\"Name\":\"boxp1078-codex-longhorn\"},{\"Name\":\"boxp1078-codex-restic\"}]"})]
  (check "init over_cap: exit 20" (and (= 20 (:exit r)) (str/includes? (:out r) "over_cap"))))
(let [r (run-init {"CODEX_PACK_K" ""})]
  (check "init without K: exit 21, no conf" (and (= 21 (:exit r)) (nil? (:conf r)))))

;; --- マニフェスト（§5-2〜§5-4） -------------------------------------------------------
(defn build [dir] (->> (p/shell {:out :string} "kustomize" "build" dir) :out
                       (#(str/split % #"\n---\n")) (map yaml/parse-string) (remove nil?)))
(def docs (build "argoproj/codex-drive-backup"))
(def tdocs (build "argoproj/codex-drive-backup/target"))
(defn doc-of [ds kind name] (first (filter #(and (= kind (:kind %)) (= name (get-in % [:metadata :name]))) ds)))

(let [d (doc-of docs "Deployment" "codex-pack")
      spec (get-in d [:spec :template :spec])
      init (first (filter #(= "codex-pack-init" (:name %)) (:initContainers spec)))
      adapter (first (filter #(= "adapter" (:name %)) (:containers spec)))
      secret-refs (fn [c] (set (keep #(get-in % [:valueFrom :secretKeyRef :name]) (:env c))))
      envv (fn [c k] (:value (first (filter #(= k (:name %)) (:env c)))))]
  (check "deployment exists" (some? d))
  (check "no SA token" (false? (:automountServiceAccountToken spec)))
  (check "not on the codex-workspace node"
         (let [t (first (get-in spec [:affinity :podAntiAffinity :requiredDuringSchedulingIgnoredDuringExecution]))]
           (and (= "kubernetes.io/hostname" (:topologyKey t)) (= ["codex-workspace"] (:namespaces t))
                (= {:app "codex-workspace"} (get-in t [:labelSelector :matchLabels])))))
  ;; spec §5-3 本体に譲る決まり: 必須 anti-affinity が本体の再配置を妨げないよう本体より低い優先度で、追い出す側にならない
  (check "yields to codex-workspace (drive-backup-low)" (= "drive-backup-low" (:priorityClassName spec)))
  (check "K only in init" (and (contains? (secret-refs init) "drive-backup-restic")
                               (not (contains? (secret-refs adapter) "drive-backup-restic"))))
  (check "adapter secrets are Drive auth + S3 key only"
         (= #{"drive-backup-client" "drive-backup-token" "codex-pack-s3-key"} (secret-refs adapter)))
  (check "adapter writes through crypt" (= "gdc:" (envv adapter "PACK_REMOTE")))
  (check "bucket/access key codex" (= ["codex" "codex"] [(envv adapter "PACK_BUCKET") (envv adapter "PACK_ACCESS_KEY")]))
  (check "rclone log rotates" (and (= "64M" (envv adapter "RCLONE_LOG_FILE_MAX_SIZE")) (= "1" (envv adapter "RCLONE_LOG_FILE_MAX_BACKUPS"))))
  (check "drive.file, no trash" (and (= "drive.file" (envv adapter "RCLONE_CONFIG_GD_SCOPE")) (= "false" (envv adapter "RCLONE_CONFIG_GD_USE_TRASH"))))
  (check "conf is memory-only"
         (= "Memory" (get-in (first (filter #(= "conf" (:name %)) (:volumes spec))) [:emptyDir :medium])))
  (check "runs the copied pack-s3.clj" (= ["bb" "/app/pack-s3.clj"] (:command adapter))))

(let [np (doc-of docs "NetworkPolicy" "codex-pack")]
  (check "ingress only from longhorn-system:8080"
         (= [{:action "Allow" :protocol "TCP"
              :source {:namespaceSelector "kubernetes.io/metadata.name == 'longhorn-system'"}
              :destination {:ports [8080]}}]
            (get-in np [:spec :ingress]))))

(let [role (doc-of docs "Role" "codex-pack-key-reader")
      rb (doc-of docs "RoleBinding" "codex-pack-key-reader")]
  (check "key reader role: get on codex-pack-s3-key only"
         (= [{:apiGroups [""] :resources ["secrets"] :resourceNames ["codex-pack-s3-key"] :verbs ["get"]}]
            (:rules role)))
  (check "key reader bound to longhorn-system SA"
         (= [{:kind "ServiceAccount" :name "codex-pack-key-reader" :namespace "longhorn-system"}] (:subjects rb))))
(check "consent role unchanged (3 secrets)"
       (= ["drive-backup-client" "drive-backup-token" "drive-backup-restic"]
          (:resourceNames (first (:rules (doc-of docs "Role" "consent-secrets"))))))
(check "S3 key generated once (refreshInterval 0)"
       (= "0" (str (get-in (doc-of docs "ExternalSecret" "codex-pack-s3-key") [:spec :refreshInterval]))))

(let [bt (doc-of tdocs "BackupTarget" "codex-drive")
      es (doc-of tdocs "ExternalSecret" "codex-drive-backup-secret")]
  (check "backup target codex-drive" (= "s3://codex@us-east-1/" (get-in bt [:spec :backupTargetURL])))
  (check "backup target credential" (= "codex-drive-backup-secret" (get-in bt [:spec :credentialSecret])))
  (check "credential endpoint is codex-pack"
         (= "http://codex-pack.codex-drive-backup.svc.cluster.local:8080"
            (get-in es [:spec :target :template :data :AWS_ENDPOINTS])))
  (check "target objects are all in longhorn-system"
         (every? #(= "longhorn-system" (get-in % [:metadata :namespace])) tdocs))
  ;; §5-5: 段階2 の部分マニフェストを入れるときは Prune=false・Delete=false と backupTargetName だけ。
  (doseq [v (filter #(= "pvc-f81b80fe-11e7-4539-b36a-dbe28416f524" (get-in % [:metadata :name]))
                   (filter #(= "Volume" (:kind %)) tdocs))]
    (check "volume patch: Prune=false,Delete=false"
           (= "Prune=false,Delete=false" (get-in v [:metadata :annotations :argocd.argoproj.io/sync-options])))
    (check "volume patch: only spec.backupTargetName"
           (= [:backupTargetName] (keys (:spec v))))))
;; §5-5 段階2: 本番 volume（codex-workspace-home）1 つだけを codex-drive へ向ける。
(let [vs (filter #(and (= "Volume" (:kind %))
                       (= "Prune=false,Delete=false" (get-in % [:metadata :annotations :argocd.argoproj.io/sync-options])))
                 tdocs)
      v (first vs)]
  (check "stage2: exactly one Volume patch" (= 1 (count vs)))
  (check "stage2: the codex-workspace-home volume"
         (= "pvc-f81b80fe-11e7-4539-b36a-dbe28416f524" (get-in v [:metadata :name])))
  (check "stage2: apiVersion longhorn.io/v1beta2" (= "longhorn.io/v1beta2" (:apiVersion v)))
  (check "stage2: backupTargetName codex-drive" (= "codex-drive" (get-in v [:spec :backupTargetName])))
  (check "stage2: no labels or other metadata"
         (= #{:name :namespace :annotations} (set (keys (:metadata v))))))
;; §5-6 段階3a: Drive の世代 backup-52a79304306e4ab5 を別名 volume へ復元（本番 volume には触れない）。
(let [vs (filter #(= "Volume" (:kind %)) tdocs)
      v (doc-of tdocs "Volume" "codex-drive-verify-1")
      sp (:spec v)]
  (check "stage3a: only the production patch, codex-drive-verify-1, the 3d clone and the 3e restore"
         (= #{"pvc-f81b80fe-11e7-4539-b36a-dbe28416f524" "codex-drive-verify-1" "codex-diag-clone-1" "codex-drive-verify-2"}
            (set (map #(get-in % [:metadata :name]) vs))))
  (check "stage3a: restores the 12/8 codex-drive generation of codex-workspace-home"
         (= "s3://codex@us-east-1/?backup=backup-52a79304306e4ab5&volume=pvc-f81b80fe-11e7-4539-b36a-dbe28416f524"
            (:fromBackup sp)))
  (check "stage3a: from the codex-drive target" (= "codex-drive" (:backupTargetName sp)))
  (check "stage3a: size equals the backup volumeSize" (= "236223201280" (str (:size sp))))
  (check "stage3a: one replica" (= 1 (:numberOfReplicas sp)))
  (check "stage3a: usb-ssd only (not the bulk disk of the codex-workspace node)" (= ["usb-ssd"] (:diskSelector sp)))
  (check "stage3a: blockdev / rwo / v1"
         (= ["blockdev" "rwo" "v1"] [(:frontend sp) (:accessMode sp) (:dataEngine sp)]))
  (check "stage3a: no Prune=false (3c removes it by prune)"
         (nil? (get-in v [:metadata :annotations :argocd.argoproj.io/sync-options])))
  (check "stage3a: in longhorn-system" (= "longhorn-system" (get-in v [:metadata :namespace]))))
;; §5-6d 段階3d-1: 本番 volume の新しいスナップショットから複製（CD-17）。本番 volume には書かない。
(let [v (doc-of tdocs "Volume" "codex-diag-clone-1")
      sp (:spec v)]
  (check "stage3d: clone Volume exists" (some? v))
  (check "stage3d: clones codex-workspace-home by volume (Longhorn takes a new snapshot at start)"
         (= "vol://pvc-f81b80fe-11e7-4539-b36a-dbe28416f524" (:dataSource sp)))
  (check "stage3d: full-copy clone" (= "full-copy" (:cloneMode sp)))
  (check "stage3d: not a restore" (and (nil? (:fromBackup sp)) (nil? (:backupTargetName sp))))
  (check "stage3d: size equals the production volume" (= "236223201280" (str (:size sp))))
  (check "stage3d: one replica" (= 1 (:numberOfReplicas sp)))
  (check "stage3d: usb-ssd only" (= ["usb-ssd"] (:diskSelector sp)))
  (check "stage3d: blockdev / rwo / v1"
         (= ["blockdev" "rwo" "v1"] [(:frontend sp) (:accessMode sp) (:dataEngine sp)]))
  (check "stage3d: no recurring jobs on the clone (no trim, no backup)"
         (empty? (filter #(str/starts-with? (name %) "recurring-job") (keys (get-in v [:metadata :labels])))))
  (check "stage3d: no Prune=false"
         (nil? (get-in v [:metadata :annotations :argocd.argoproj.io/sync-options])))
  (check "stage3d: in longhorn-system" (= "longhorn-system" (get-in v [:metadata :namespace]))))
(check "stage3d: no Snapshot CR is managed (Longhorn creates the clone snapshot itself)"
       (empty? (filter #(= "Snapshot" (:kind %)) tdocs)))
;; §5-6e 段階3e-1: trim と重ならなかった 12/9 の Drive 世代を別名 volume へ復元（CD-18）。本番 volume には触れない。
(let [v (doc-of tdocs "Volume" "codex-drive-verify-2")
      sp (:spec v)]
  (check "stage3e: restore Volume exists" (some? v))
  (check "stage3e: restores the 12/9 codex-drive generation of codex-workspace-home"
         (= "s3://codex@us-east-1/?backup=backup-72d6994209bf47a4&volume=pvc-f81b80fe-11e7-4539-b36a-dbe28416f524"
            (:fromBackup sp)))
  (check "stage3e: from the codex-drive target" (= "codex-drive" (:backupTargetName sp)))
  (check "stage3e: not a clone" (nil? (:dataSource sp)))
  (check "stage3e: size equals the backup volumeSize" (= "236223201280" (str (:size sp))))
  (check "stage3e: one replica" (= 1 (:numberOfReplicas sp)))
  (check "stage3e: usb-ssd only" (= ["usb-ssd"] (:diskSelector sp)))
  (check "stage3e: blockdev / rwo / v1"
         (= ["blockdev" "rwo" "v1"] [(:frontend sp) (:accessMode sp) (:dataEngine sp)]))
  (check "stage3e: no recurring jobs on the restore"
         (empty? (filter #(str/starts-with? (name %) "recurring-job") (keys (get-in v [:metadata :labels])))))
  (check "stage3e: no Prune=false"
         (nil? (get-in v [:metadata :annotations :argocd.argoproj.io/sync-options])))
  (check "stage3e: in longhorn-system" (= "longhorn-system" (get-in v [:metadata :namespace]))))
;; CD-16: 既存の検証 volume は残す（3e で消さない）。
(check "stage3e: existing verify-1 and diag-clone-1 are kept"
       (and (doc-of tdocs "Volume" "codex-drive-verify-1") (doc-of tdocs "Volume" "codex-diag-clone-1")))
(check "default BackupTarget is not in this app" (nil? (doc-of tdocs "BackupTarget" "default")))


;; --- §5-6c 段階3b: 読取検査 Job（静的 PV/PVC・e2fsck） ---------------------------------
(let [pv (doc-of docs "PersistentVolume" "codex-drive-verify-1")
      pvc (doc-of docs "PersistentVolumeClaim" "codex-drive-verify-1")
      job (doc-of docs "Job" "codex-drive-verify-1-fsck-2")
      np (doc-of docs "NetworkPolicy" "codex-drive-verify-1-fsck")
      ps (get-in job [:spec :template :spec])
      c (first (:containers ps))]
  (check "stage3b: PV is a Longhorn CSI handle of the 3a volume"
         (and (= "driver.longhorn.io" (get-in pv [:spec :csi :driver]))
              (= "codex-drive-verify-1" (get-in pv [:spec :csi :volumeHandle]))))
  (check "stage3b: PV Block / RWO / Retain / longhorn-static / size of the generation"
         (and (= "Block" (get-in pv [:spec :volumeMode])) (= ["ReadWriteOnce"] (get-in pv [:spec :accessModes]))
              (= "Retain" (get-in pv [:spec :persistentVolumeReclaimPolicy]))
              (= "longhorn-static" (get-in pv [:spec :storageClassName]))
              (= "236223201280" (str (get-in pv [:spec :capacity :storage])))))
  (check "stage3b: PV bound only to the verify PVC"
         (= {:namespace "codex-drive-backup" :name "codex-drive-verify-1"}
            (select-keys (get-in pv [:spec :claimRef]) [:namespace :name])))
  (check "stage3b: PVC names the PV, Block, RWO"
         (and (= "codex-drive-verify-1" (get-in pvc [:spec :volumeName])) (= "Block" (get-in pvc [:spec :volumeMode]))
              (= "longhorn-static" (get-in pvc [:spec :storageClassName]))
              (= "codex-drive-backup" (get-in pvc [:metadata :namespace]))))
  (check "stage3b: one-shot job" (and job (= 0 (get-in job [:spec :backoffLimit])) (= "Never" (:restartPolicy ps))))
  (check "stage3b: no SA token / no secrets / no envFrom"
         (and (false? (:automountServiceAccountToken ps)) (nil? (:envFrom c))
              (not-any? :secret (:volumes ps)) (not-any? :valueFrom (:env c))))
  (check "stage3b: instance-manager image pinned by digest (e2fsprogs already on every node)"
         (= "docker.io/longhornio/longhorn-instance-manager:v1.12.2@sha256:3ca065d7fd50bb163d1e9d0133dd7d72688e188f95b8c5c991e66dc746fde6bf" (:image c)))
  (check "stage3b: block device from the PVC"
         (and (= [{:name "verify" :devicePath "/dev/codex-drive-verify"}] (:volumeDevices c))
              (some #(= "codex-drive-verify-1" (get-in % [:persistentVolumeClaim :claimName])) (:volumes ps))))
  (check "stage3b: not privileged, drop ALL, read-only root"
         (let [sc (:securityContext c)]
           (and (not (:privileged sc)) (false? (:allowPrivilegeEscalation sc))
                (= ["ALL"] (get-in sc [:capabilities :drop])) (true? (:readOnlyRootFilesystem sc)))))
  (check "stage3b: low priority (never evicts codex-workspace)" (= "drive-backup-low" (:priorityClassName ps)))
  (check "stage3b: prefers a node without codex-workspace"
         (seq (get-in ps [:affinity :podAntiAffinity :preferredDuringSchedulingIgnoredDuringExecution])))
  (check "stage3b: NetworkPolicy denies all ingress and egress for the job"
         (and np (= "app == 'codex-drive-verify-1-fsck'" (get-in np [:spec :selector]))
              (= ["Ingress" "Egress"] (get-in np [:spec :types]))
              (empty? (get-in np [:spec :ingress])) (empty? (get-in np [:spec :egress]))))
  (check "stage3b: job runs verify-fsck.sh from the ConfigMap"
         (str/includes? (str/join " " (concat (:command c) (:args c))) "verify-fsck.sh")))

;; §5-6d-2 段階3d-2: 本番 volume の複製を §5-6c と同じ形で読取検査（CD-17）。期待値は仕様 §5-6d-2。
(def im-1122 "docker.io/longhornio/longhorn-instance-manager:v1.12.2@sha256:3ca065d7fd50bb163d1e9d0133dd7d72688e188f95b8c5c991e66dc746fde6bf")
(let [pv (doc-of docs "PersistentVolume" "codex-diag-clone-1")
      pvc (doc-of docs "PersistentVolumeClaim" "codex-diag-clone-1")
      job (doc-of docs "Job" "codex-diag-clone-1-fsck")
      np (doc-of docs "NetworkPolicy" "codex-diag-clone-1-fsck")
      ps (get-in job [:spec :template :spec])
      c (first (:containers ps))]
  (check "stage3d-2: PV is a Longhorn CSI handle of the clone volume"
         (and (= "driver.longhorn.io" (get-in pv [:spec :csi :driver]))
              (= "codex-diag-clone-1" (get-in pv [:spec :csi :volumeHandle]))))
  (check "stage3d-2: PV Block / RWO / Retain / longhorn-static / production size"
         (and (= "Block" (get-in pv [:spec :volumeMode])) (= ["ReadWriteOnce"] (get-in pv [:spec :accessModes]))
              (= "Retain" (get-in pv [:spec :persistentVolumeReclaimPolicy]))
              (= "longhorn-static" (get-in pv [:spec :storageClassName]))
              (= "236223201280" (str (get-in pv [:spec :capacity :storage])))))
  (check "stage3d-2: PV bound only to the clone PVC"
         (= {:namespace "codex-drive-backup" :name "codex-diag-clone-1"}
            (select-keys (get-in pv [:spec :claimRef]) [:namespace :name])))
  (check "stage3d-2: PVC names the PV, Block, longhorn-static, in codex-drive-backup"
         (and (= "codex-diag-clone-1" (get-in pvc [:spec :volumeName])) (= "Block" (get-in pvc [:spec :volumeMode]))
              (= "longhorn-static" (get-in pvc [:spec :storageClassName]))
              (= "codex-drive-backup" (get-in pvc [:metadata :namespace]))))
  (check "stage3d-2: one-shot job" (and job (= 0 (get-in job [:spec :backoffLimit])) (= "Never" (:restartPolicy ps))))
  (check "stage3d-2: no SA token / no secrets / no env"
         (and (false? (:automountServiceAccountToken ps)) (nil? (:envFrom c)) (nil? (:env c))
              (not-any? :secret (:volumes ps))))
  (check "stage3d-2: same instance-manager image as the first fsck-2 run (same e2fsck version)"
         (= im-1122 (:image c)))
  (check "stage3d-2: block device from the clone PVC only"
         (and (= [{:name "verify" :devicePath "/dev/codex-drive-verify"}] (:volumeDevices c))
              (= #{"codex-diag-clone-1"} (set (keep #(get-in % [:persistentVolumeClaim :claimName]) (:volumes ps))))))
  (check "stage3d-2: not privileged, drop ALL, read-only root"
         (let [sc (:securityContext c)]
           (and (not (:privileged sc)) (false? (:allowPrivilegeEscalation sc))
                (= ["ALL"] (get-in sc [:capabilities :drop])) (true? (:readOnlyRootFilesystem sc)))))
  (check "stage3d-2: low priority, prefers a node without codex-workspace"
         (and (= "drive-backup-low" (:priorityClassName ps))
              (seq (get-in ps [:affinity :podAntiAffinity :preferredDuringSchedulingIgnoredDuringExecution]))))
  (check "stage3d-2: NetworkPolicy denies all ingress and egress"
         (and np (= "app == 'codex-diag-clone-1-fsck'" (get-in np [:spec :selector]))
              (= "codex-diag-clone-1-fsck" (get-in job [:spec :template :metadata :labels :app]))
              (= ["Ingress" "Egress"] (get-in np [:spec :types]))
              (empty? (get-in np [:spec :ingress])) (empty? (get-in np [:spec :egress]))))
  (check "stage3d-2: runs the same verify-fsck.sh from the same ConfigMap as fsck-2"
         (let [j2 (doc-of docs "Job" "codex-drive-verify-1-fsck-2")
               cm (fn [j] (some #(get-in % [:configMap :name]) (get-in j [:spec :template :spec :volumes])))]
           (and (str/includes? (str/join " " (:command c)) "verify-fsck.sh") (some? (cm job)) (= (cm j2) (cm job))))))
;; §5-6d-2: 完了済みの 1 回限りの Job はテンプレートを変えられない。Renovate は触らない。
(let [rv (json/parse-string (slurp "renovate.json") true)
      off (set (mapcat :matchFileNames (filter #(false? (:enabled %)) (:packageRules rv))))]
  (doseq [fname ["argoproj/codex-drive-backup/verify-1-fsck.yaml" "argoproj/codex-drive-backup/diag-clone-1-fsck.yaml"
                 "argoproj/codex-drive-backup/job-repo-setup-1.yaml" "argoproj/codex-workspace/drive-backup/job-run-1.yaml"
                 "argoproj/codex-workspace/drive-backup/job-verify-1.yaml"]]
    (check (str "renovate does not update one-shot job " fname) (contains? off fname))))

;; §5-6e-2 段階3e-2: 12/9 Drive 世代の復元 volume を §5-6d-2 と同じ形で読取検査（CD-18）。期待値は仕様 §5-6e-2。
(let [pv (doc-of docs "PersistentVolume" "codex-drive-verify-2")
      pvc (doc-of docs "PersistentVolumeClaim" "codex-drive-verify-2")
      job (doc-of docs "Job" "codex-drive-verify-2-fsck")
      np (doc-of docs "NetworkPolicy" "codex-drive-verify-2-fsck")
      ps (get-in job [:spec :template :spec])
      c (first (:containers ps))]
  (check "stage3e-2: PV is a Longhorn CSI handle of the restore volume"
         (and (= "driver.longhorn.io" (get-in pv [:spec :csi :driver]))
              (= "codex-drive-verify-2" (get-in pv [:spec :csi :volumeHandle]))))
  (check "stage3e-2: PV Block / RWO / Retain / longhorn-static / production size"
         (and (= "Block" (get-in pv [:spec :volumeMode])) (= ["ReadWriteOnce"] (get-in pv [:spec :accessModes]))
              (= "Retain" (get-in pv [:spec :persistentVolumeReclaimPolicy]))
              (= "longhorn-static" (get-in pv [:spec :storageClassName]))
              (= "236223201280" (str (get-in pv [:spec :capacity :storage])))))
  (check "stage3e-2: PV bound only to the verify-2 PVC"
         (= {:namespace "codex-drive-backup" :name "codex-drive-verify-2"}
            (select-keys (get-in pv [:spec :claimRef]) [:namespace :name])))
  (check "stage3e-2: PVC names the PV, Block, longhorn-static, in codex-drive-backup"
         (and (= "codex-drive-verify-2" (get-in pvc [:spec :volumeName])) (= "Block" (get-in pvc [:spec :volumeMode]))
              (= "longhorn-static" (get-in pvc [:spec :storageClassName]))
              (= "codex-drive-backup" (get-in pvc [:metadata :namespace]))))
  (check "stage3e-2: one-shot job" (and job (= 0 (get-in job [:spec :backoffLimit])) (= "Never" (:restartPolicy ps))))
  (check "stage3e-2: no SA token / no secrets / no env"
         (and job (false? (:automountServiceAccountToken ps)) (nil? (:envFrom c)) (nil? (:env c))
              (not-any? :secret (:volumes ps))))
  (check "stage3e-2: same instance-manager image as fsck-2 (same e2fsck version)" (= im-1122 (:image c)))
  (check "stage3e-2: block device from the verify-2 PVC only"
         (and (= [{:name "verify" :devicePath "/dev/codex-drive-verify"}] (:volumeDevices c))
              (= #{"codex-drive-verify-2"} (set (keep #(get-in % [:persistentVolumeClaim :claimName]) (:volumes ps))))))
  (check "stage3e-2: not privileged, drop ALL, read-only root"
         (let [sc (:securityContext c)]
           (and job (not (:privileged sc)) (false? (:allowPrivilegeEscalation sc))
                (= ["ALL"] (get-in sc [:capabilities :drop])) (true? (:readOnlyRootFilesystem sc)))))
  (check "stage3e-2: low priority, prefers a node without codex-workspace"
         (and (= "drive-backup-low" (:priorityClassName ps))
              (seq (get-in ps [:affinity :podAntiAffinity :preferredDuringSchedulingIgnoredDuringExecution]))))
  (check "stage3e-2: NetworkPolicy denies all ingress and egress"
         (and np (= "app == 'codex-drive-verify-2-fsck'" (get-in np [:spec :selector]))
              (= "codex-drive-verify-2-fsck" (get-in job [:spec :template :metadata :labels :app]))
              (= ["Ingress" "Egress"] (get-in np [:spec :types]))
              (empty? (get-in np [:spec :ingress])) (empty? (get-in np [:spec :egress]))))
  (check "stage3e-2: runs the same verify-fsck.sh from the same ConfigMap as fsck-2"
         (let [j2 (doc-of docs "Job" "codex-drive-verify-1-fsck-2")
               cm (fn [j] (some #(get-in % [:configMap :name]) (get-in j [:spec :template :spec :volumes])))]
           (and (str/includes? (str/join " " (:command c)) "verify-fsck.sh") (some? (cm job)) (= (cm j2) (cm job))))))
(let [rv (json/parse-string (slurp "renovate.json") true)
      off (set (mapcat :matchFileNames (filter #(false? (:enabled %)) (:packageRules rv))))]
  (check "renovate does not update one-shot job verify-2-fsck.yaml"
         (contains? off "argoproj/codex-drive-backup/verify-2-fsck.yaml")))

;; verify-fsck.sh の分岐（スタブ e2fsck/dumpe2fs、期待値は §5-6c の表）
(def fsck-path "argoproj/codex-drive-backup/scripts/verify-fsck.sh")
(defn run-fsck [env dev?]
  (let [d (str (fs/create-temp-dir)) dev (str d "/dev")]
    (when dev? (spit dev ""))
    (spit (str d "/e2fsck") "#!/bin/sh\necho \"$@\" >> \"$LOG\"\necho \"File /home/runner/SECRET-out (inode #12) has 2 multiply-claimed block(s)\"\necho \"File /home/runner/SECRET-err (inode #13) shared\" >&2\nfor a in \"$@\"; do case \"$a\" in problem_log=*) [ -n \"${PLXML:-}\" ] && printf \"%s\" \"$PLXML\" > \"${a#problem_log=}\";; esac; done\n[ -n \"${EXTRA:-}\" ] && echo \"$EXTRA\" >&2\ncase \"$*\" in *journal_only*) exit ${RC_J:-0};; *-fn*) exit ${RC_N:-0};; esac\nexit 99\n")
    (spit (str d "/dumpe2fs") "#!/bin/sh\nprintf 'Filesystem volume name:   SECRET-vol\\nLast mounted on:          /SECRET-mnt\\nFilesystem state:         clean\\nInode count:              16384\\nBlock count:              65536\\nFree blocks:              56022\\nFree inodes:              16372\\nBlock size:               4096\\n'\n")
    (doseq [x ["e2fsck" "dumpe2fs"]] (fs/set-posix-file-permissions (str d "/" x) "rwxr-xr-x"))
    (if-not (fs/exists? fsck-path)
      {:exit -1 :out "" :log ""}
      (let [r (p/shell {:out :string :err :string :continue true
                        :extra-env (merge {"PATH" (str d ":" (System/getenv "PATH")) "FSCK_DEV" dev "FSCK_TMP" d "LOG" (str d "/log")} env)}
                       "sh" fsck-path)]
        (assoc r :dir d :log (if (fs/exists? (str d "/log")) (slurp (str d "/log")) ""))))))
(let [r (run-fsck {} true)]
  (check "fsck clean -> done exit 0 with used counts"
         (and (zero? (:exit r)) (str/includes? (:out r) "code=done")
              (str/includes? (:out r) "used_inodes=12") (str/includes? (:out r) (str "used_bytes=" (* 4096 9514)))) (:out r))
  (check "fsck: journal replay first, then -fn (no repair)"
         (let [ls (str/split-lines (:log r))]
           (and (= 2 (count ls)) (str/includes? (first ls) "journal_only") (str/includes? (second ls) "-fn")))))
(let [r (run-fsck {"RC_J" "1"} true)]
  (check "fsck journal replayed (rc 1) -> done" (and (zero? (:exit r)) (str/includes? (:out r) "code=done"))))
(let [r (run-fsck {"RC_J" "8"} true)]
  (check "fsck not ext4 -> journal_failed exit 41" (and (= 41 (:exit r)) (str/includes? (:out r) "code=journal_failed"))))
(let [r (run-fsck {"RC_N" "4"} true)]
  (check "fsck inconsistency -> fsck_errors rc=4 exit 42"
         (and (= 42 (:exit r)) (str/includes? (:out r) "code=fsck_errors") (str/includes? (:out r) "rc=4"))))
(doseq [[env dev?] [[{} true] [{"RC_J" "1"} true] [{"RC_J" "8"} true] [{"RC_N" "4"} true]]]
  (let [r (run-fsck env dev?)]
    (check (str "fsck logs no e2fsck/dumpe2fs raw output (no paths) " env)
           (and (>= (:exit r) 0) (not (str/includes? (str (:out r) (:err r)) "SECRET"))
                (every? #(str/starts-with? % "FSCK ") (remove str/blank? (str/split-lines (str (:out r) (:err r))))))
           (str (:out r) (:err r)))))
(let [r (run-fsck {} false)]
  (check "fsck no device -> no_device exit 40" (and (= 40 (:exit r)) (str/includes? (:out r) "code=no_device"))))


;; §5-6c-2 診断版: problem_log から問題コード別件数・到達パス、固定の分類だけを出す（期待値は仕様の例）
(def pl-a (str "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<problem_log time=\"1\">\n<invocation prog=\"e2fsck\" arg1=\"-fn\"/>\n<filesystem dev=\"/dev/x\" uuid=\"u\"/>\n"
               "<header code=\"0x010000\"/>\n<header code=\"0x020000\"/>\n<header code=\"0x030000\"/>\n<header code=\"0x040000\"/>\n"
               "<problem code=\"0x040002\" answer=\"0\" ino=\"14\"/>\n<header code=\"0x050000\"/>\n"
               "<problem code=\"0x050003\" answer=\"0\" blk=\"4388\"/>\n<problem code=\"0x05000f\" answer=\"0\" blk=\"10\" blk2=\"56019\" group=\"0\"/>\n</problem_log>\n"))
(def pl-b (str "<?xml version=\"1.0\"?>\n<problem_log time=\"1\">\n<header code=\"0x010000\"/>\n"
               "<problem code=\"0x01002c\" answer=\"0\" ino=\"99\"/>\n<problem code=\"0x01002c\" answer=\"0\" ino=\"98\"/>\n</problem_log>\n"))
(let [r (run-fsck {"RC_N" "4" "PLXML" pl-a} true)]
  (check "diag: -fn run writes a problem_log"
         (str/includes? (:log r) "problem_log=") (:log r))
  (check "diag: example 1 passes/problems/codes/kinds"
         (and (= 42 (:exit r)) (str/includes? (:out r) "code=fsck_errors rc=4")
              (str/includes? (:out r) "FSCK diag passes=1,2,3,4,5 problems=3")
              (str/includes? (:out r) "FSCK diag code=0x040002 count=1")
              (str/includes? (:out r) "FSCK diag code=0x050003 count=1")
              (str/includes? (:out r) "FSCK diag code=0x05000f count=1")
              (str/includes? (:out r) "FSCK diag kinds=none"))
         (:out r))
  (check "diag: no inode/block numbers in log" (not (re-find #"ino|blk|4388|56019" (:out r))) (:out r)))
(let [r (run-fsck {"RC_N" "12" "PLXML" pl-b "EXTRA" "Error reading block 123 (Input/output error) while getting next inode from scan.  e2fsck: aborted /home/SECRET-x"} true)]
  (check "diag: example 2 aborted in pass 1 with io"
         (and (= 42 (:exit r)) (str/includes? (:out r) "rc=12")
              (str/includes? (:out r) "FSCK diag passes=1 problems=2")
              (str/includes? (:out r) "FSCK diag code=0x01002c count=2")
              (str/includes? (:out r) "FSCK diag kinds=aborted,io"))
         (:out r)))
(let [r (run-fsck {"RC_N" "4" "PLXML" pl-b "EXTRA" "Clearing orphaned inode 5 (uid=0, gid=0, mode=0100644, size=0) /home/SECRET-o"} true)]
  (check "diag: example 3 orphan kind" (str/includes? (:out r) "FSCK diag kinds=orphan") (:out r)))
(let [r (run-fsck {"RC_N" "8" "EXTRA" "e2fsck: Cannot allocate memory while x"} true)]
  (check "diag: no problem_log -> empty passes, problems=0, kinds from output"
         (and (= 42 (:exit r)) (str/includes? (:out r) "FSCK diag passes= problems=0")
              (str/includes? (:out r) "FSCK diag kinds=nomem"))
         (:out r)))
(let [r (run-fsck {"PLXML" pl-a} true)]
  (check "diag: done -> no diag lines" (and (zero? (:exit r)) (not (str/includes? (:out r) "diag"))) (:out r)))
(doseq [env [{"RC_N" "4" "PLXML" pl-a} {"RC_N" "12" "PLXML" pl-b "EXTRA" "e2fsck: aborted /home/SECRET-y"} {"RC_N" "8"}]]
  (let [r (run-fsck env true)]
    (check (str "diag: only FSCK lines, no SECRET/paths " (get env "RC_N"))
           (and (not (str/includes? (str (:out r) (:err r)) "SECRET")) (not (str/includes? (str (:out r) (:err r)) "/home"))
                (every? #(str/starts-with? % "FSCK ") (remove str/blank? (str/split-lines (str (:out r) (:err r))))))
           (str (:out r) (:err r)))))
(let [r (run-fsck {"RC_N" "4" "PLXML" pl-a "EXTRA" "x"} true)]
  (check "diag: temp output files removed after run"
         (and (:dir r) (empty? (filter #(re-find #"fsck-(out|problems)" (str %)) (fs/list-dir (:dir r)))))
         (str (seq (some-> (:dir r) fs/list-dir)))))
(println (if (zero? @failures) "ALL OK" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
