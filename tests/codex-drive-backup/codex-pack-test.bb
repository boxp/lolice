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
;; spec §7-4b（BOXP-1528）: 12/29 に退避した巻（target/daily-1000/）は tests/longhorn/daily-1000-test.bb が見る。ここでは除く。
(def daily-1000 (set (for [f (fs/glob "argoproj/codex-drive-backup/target/daily-1000" "*.yaml")
                           d (yaml/parse-stream (clojure.java.io/reader (str f)) :load-all true)]
                       [(:kind d) (get-in d [:metadata :name])])))
(def tdocs (remove #(daily-1000 [(:kind %) (get-in % [:metadata :name])]) (build "argoproj/codex-drive-backup/target")))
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
  (check "boot reads the idx with 4 readers (BOXP-1438)" (= "4" (envv adapter "PACK_BOOT_READERS")))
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
;; §5-5 段階2: 本番 volume（codex-workspace-home）を codex-drive へ向ける。
(let [vs (filter #(and (= "Volume" (:kind %))
                       (= "pvc-f81b80fe-11e7-4539-b36a-dbe28416f524" (get-in % [:metadata :name])))
                 tdocs)
      v (first vs)]
  (check "stage2: exactly one codex-workspace-home Volume patch" (= 1 (count vs)))
  (check "stage2: apiVersion longhorn.io/v1beta2" (= "longhorn.io/v1beta2" (:apiVersion v)))
  (check "stage2: backupTargetName codex-drive" (= "codex-drive" (get-in v [:spec :backupTargetName])))
  (check "stage2: no labels or other metadata"
         (= #{:name :namespace :annotations} (set (keys (:metadata v))))))
;; §5-6f 段階3c（CD-19）: 検証用の 3 巻は Git から外し prune で消す。本番 volume の部分マニフェストだけが残る。
;; §6（BOXP-1173 案A）: 残り 3 巻は ark → etcd-snapshots → hermes の順に 1 巻 1 PR で codex-drive へ向ける。
;; 期待値は仕様 §6-1 の表（volume 名）と §6-2 の順番。`switched` は今 Drive へ向けてよい巻（戻すときは値を default にしファイルは残す）。
(def rest-volumes
  [["ark-server-data-claim" "pvc-e1d6175b-c3d9-40db-8947-d08e07e6aa43"]
   ["etcd-snapshots" "pvc-948d20d3-2c85-4fb2-92c1-a058fe44912c"]
   ["hermes-agent-data" "pvc-6178bf56-e149-46d5-8c34-277953d78167"]])
(def switched #{"ark-server-data-claim" "etcd-snapshots" "hermes-agent-data"})
;; §7-3（BOXP-1522）: 06:00 UTC の日次の 4 巻（alertmanager・grok の videos・loki・prometheus）。
;; どの job がどの巻に付くかは tests/longhorn/recurring-schedule-test.bb が見る。
(def daily-0600 #{"pvc-287649f1-0bea-4cbd-beee-5a4b5c03a403" "pvc-b6b7623f-29ec-4032-b388-117b22bbcb24"
                  "pvc-f5d1cdab-ff5e-4a2f-aed3-6b994605542d" "pvc-385be0a8-13a4-4f2e-b788-40200163f332"})
;; §6-4 の隔離復元 volume（別名・本番 PVC に結び付けない）は部分マニフェストの決まりの外。期待値は §6-4a。
;; §6-4c: ark の隔離復元は合格を記録して片付けた。次（etcd）の隔離復元を足すときにここへ名前を入れる。
;; §6-4e: etcd の隔離復元も合格を記録して片付けた。次（hermes）の隔離復元を足すときにここへ名前を入れる。
;; §6-4e-3: hermes の隔離復元も合格を記録して片付けた。次に隔離復元を足すときはここへ名前を入れる。
;; §6-4g: 追加確認（§6-4f）の隔離復元 3 つも結果を記録して片付けた。
;; §6-4h: 案B反映前の ark 世代の隔離復元も合格を記録して片付けた。
;; §6-4i（BOXP-1438）: 索引を並列で読むアダプタの反映後に行った etcd の 12/27 世代の隔離復元も合格を記録して片付けた。
;; §7-7（BOXP-1522）: 06:00 の日次の 4 巻の隔離復元も合格を記録して片付けた。
(def isolated-restores #{"codex-drive-verify-1539"})
;; 復元が済んで検査の資源（PV/PVC・Job・ConfigMap）を足したもの。手順 1 の間は空。
(def checked-restores #{"codex-drive-verify-1539"})
(let [all-vs (filter #(= "Volume" (:kind %)) tdocs)
      vs (remove #(isolated-restores (get-in % [:metadata :name])) all-vs)
      by-name (into {} (map (juxt #(get-in % [:metadata :name]) identity) vs))
      present (filterv #(contains? by-name (second %)) rest-volumes)]
  (check "s6/s7-3: Volume objects are the codex volume, the switched ones and the four 06:00 ones only"
         (= (into (conj daily-0600 "pvc-f81b80fe-11e7-4539-b36a-dbe28416f524") (map second (filter #(switched (first %)) rest-volumes)))
            (set (keys by-name)))
         (keys by-name))
  (check "s6: one manifest per volume (no duplicates)" (= (count vs) (count by-name)))
  (check "s6-4: besides the patches, the only Volumes are the isolated restores of the spec"
         (= isolated-restores (set (map #(get-in % [:metadata :name]) (filter #(isolated-restores (get-in % [:metadata :name])) all-vs))))
         (map #(get-in % [:metadata :name]) all-vs))
  (check "s6: order ark -> etcd -> hermes (a later volume is never present without the earlier ones)"
         (= present (vec (take (count present) rest-volumes))))
  (doseq [[pvc vol] rest-volumes :when (switched pvc)]
    (let [v (by-name vol)]
      (check (str "s6: " pvc " patch exists") (some? v))
      (check (str "s6: " pvc " apiVersion longhorn.io/v1beta2") (= "longhorn.io/v1beta2" (:apiVersion v)))
      (check (str "s6: " pvc " in longhorn-system") (= "longhorn-system" (get-in v [:metadata :namespace])))
      (check (str "s6: " pvc " Prune=false,Delete=false")
             (= "Prune=false,Delete=false" (get-in v [:metadata :annotations :argocd.argoproj.io/sync-options])))
      (check (str "s6: " pvc " only spec.backupTargetName") (= [:backupTargetName] (keys (:spec v))))
      (check (str "s6: " pvc " target is codex-drive or default (revert keeps the file)")
             (contains? #{"codex-drive" "default"} (get-in v [:spec :backupTargetName])))
      (check (str "s6: " pvc " no labels or other metadata")
             (= #{:name :namespace :annotations} (set (keys (:metadata v)))))
      (check (str "s6: " pvc " manifest file")
             (fs/exists? (str "argoproj/codex-drive-backup/target/volume-" pvc ".yaml")))))
  (check "s6: every Volume in the target app is a partial patch (Prune=false,Delete=false, only backupTargetName)"
         (every? #(and (= "Prune=false,Delete=false" (get-in % [:metadata :annotations :argocd.argoproj.io/sync-options]))
                       (= [:backupTargetName] (keys (:spec %)))) vs))
  ;; §6-1 変えないもの: 新しい BackupTarget は作らない。StorageClass・RecurringJob はこの Application に無い。
  (check "s6: the only BackupTarget is codex-drive"
         (= ["codex-drive"] (mapv #(get-in % [:metadata :name]) (filter #(= "BackupTarget" (:kind %)) tdocs))))
  (check "s6: no StorageClass/RecurringJob/Setting in the target app"
         (empty? (filter #(#{"StorageClass" "RecurringJob" "Setting"} (:kind %)) tdocs)))
  (doseq [n ["codex-drive-verify-1" "codex-diag-clone-1" "codex-drive-verify-2"]]
    (check (str "stage3c: verification volume removed " n) (nil? (doc-of tdocs "Volume" n)))))
;; §6-4e-3: hermes は Drive確定（§6-8 12/16）。隔離復元 volume は Git から外し prune で消す。本番の hermes の部分マニフェストは残る。
(check "s6-4e-3: isolated restore volume removed hermes-drive-verify-1" (nil? (doc-of tdocs "Volume" "hermes-drive-verify-1")))
;; §6-4g: 追加確認の隔離復元 volume も外す。
(doseq [n ["ark-drive-verify-3" "etcd-drive-verify-2" "hermes-drive-verify-2"]]
  (check (str "s6-4g: isolated restore volume removed " n) (nil? (doc-of tdocs "Volume" n))))
(check "s6-4g/s6-4h: the only Volumes restoring from a backup are the current isolated restores"
       (= isolated-restores (set (map #(get-in % [:metadata :name]) (filter #(and (= "Volume" (:kind %)) (get-in % [:spec :fromBackup])) tdocs)))))
(check "s6-4e-3: file removed target/hermes-verify-1-volume.yaml"
       (not (fs/exists? "argoproj/codex-drive-backup/target/hermes-verify-1-volume.yaml")))
(check "s6-4e-3: the production hermes patch is kept (still only backupTargetName codex-drive)"
       (= {:backupTargetName "codex-drive"} (:spec (doc-of tdocs "Volume" "pvc-6178bf56-e149-46d5-8c34-277953d78167"))))
;; §6-4c: ark は Drive確定（§6-8 12/12）。隔離復元 volume は Git から外し prune で消す。本番の ark の部分マニフェストは残る。
;; §6-4e: etcd は Drive確定（§6-8 12/14）。隔離復元 volume は Git から外し prune で消す。本番の etcd の部分マニフェストは残る。
(check "s6-4e: isolated restore volume removed etcd-drive-verify-1" (nil? (doc-of tdocs "Volume" "etcd-drive-verify-1")))
(check "s6-4e: file removed target/etcd-verify-1-volume.yaml"
       (not (fs/exists? "argoproj/codex-drive-backup/target/etcd-verify-1-volume.yaml")))
(check "s6-4e: the production etcd patch is kept (still only backupTargetName codex-drive)"
       (= {:backupTargetName "codex-drive"} (:spec (doc-of tdocs "Volume" "pvc-948d20d3-2c85-4fb2-92c1-a058fe44912c"))))
(doseq [n ["ark-drive-verify-1" "ark-drive-verify-2"]]
  (check (str "s6-4c: isolated restore volume removed " n) (nil? (doc-of tdocs "Volume" n))))
(doseq [f ["argoproj/codex-drive-backup/target/ark-verify-1-volume.yaml" "argoproj/codex-drive-backup/target/ark-verify-2-volume.yaml"]]
  (check (str "s6-4c: file removed " f) (not (fs/exists? f))))
(check "s6-4c: the production ark patch is kept (still only backupTargetName codex-drive)"
       (= {:backupTargetName "codex-drive"} (:spec (doc-of tdocs "Volume" "pvc-e1d6175b-c3d9-40db-8947-d08e07e6aa43"))))
(check "s6-4c: the codex-workspace-home patch is kept"
       (= {:backupTargetName "codex-drive"} (:spec (doc-of tdocs "Volume" "pvc-f81b80fe-11e7-4539-b36a-dbe28416f524"))))
(check "stage3c: BackupTarget codex-drive is kept" (some? (doc-of tdocs "BackupTarget" "codex-drive")))
;; §7-6: 止まっている巻の 1 回だけの backup（once-*.yaml）だけは Snapshot を持つ。形は tests/longhorn/one-time-backup-test.bb が見る。
(check "stage3c/s7-6: the only Snapshot CRs are those of the one-time backups (once-*.yaml)"
       (= (set (mapcat #(re-seq #"(?m)(?<=^kind: Snapshot\nmetadata:\n  name: )\S+" (slurp (str %))) (fs/glob "argoproj/codex-drive-backup/target" "once-*.yaml")))
          (set (map #(get-in % [:metadata :name]) (filter #(= "Snapshot" (:kind %)) tdocs)))))
(check "default BackupTarget is not in this app" (nil? (doc-of tdocs "BackupTarget" "default")))


;; --- §5-6f 段階3c: 検査用の PV/PVC・Job・NetworkPolicy・ConfigMap は外す（スクリプト本体は Git に残す） ---
(doseq [[kind n] [["PersistentVolume" "codex-drive-verify-1"] ["PersistentVolumeClaim" "codex-drive-verify-1"]
                  ["Job" "codex-drive-verify-1-fsck-2"] ["NetworkPolicy" "codex-drive-verify-1-fsck"]
                  ["PersistentVolume" "codex-diag-clone-1"] ["PersistentVolumeClaim" "codex-diag-clone-1"]
                  ["Job" "codex-diag-clone-1-fsck"] ["NetworkPolicy" "codex-diag-clone-1-fsck"]
                  ["PersistentVolume" "codex-drive-verify-2"] ["PersistentVolumeClaim" "codex-drive-verify-2"]
                  ["Job" "codex-drive-verify-2-fsck"] ["NetworkPolicy" "codex-drive-verify-2-fsck"]]]
  (check (str "stage3c: removed " kind "/" n) (nil? (doc-of docs kind n))))
;; §7-7c: 中身の検査の PV/PVC（Filesystem）。
(def home-checks #{"codex-drive-verify-1539-home"})
;; §6-4g・§6-4h: PV/PVC は検査中の隔離復元のものだけ。
(check "s6-4g/s6-4h: the only PV/PVC in codex-drive-backup are those of the current isolated restores"
       (= (set (for [k ["PersistentVolume" "PersistentVolumeClaim"] n (concat checked-restores home-checks)] [k n]))
          (set (map (juxt :kind #(get-in % [:metadata :name]))
                    (filter #(and (#{"PersistentVolume" "PersistentVolumeClaim"} (:kind %)) (not (str/ends-with? (get-in % [:metadata :name]) "-drive-verify-1528"))) docs)))))
(check "stage3c: verify-fsck.sh stays in Git for the next isolated restore"
       (fs/exists? "argoproj/codex-drive-backup/scripts/verify-fsck.sh"))
;; 保全対象（CD-19）: 中継・アダプタ・準備 Job・同意ページは残る。
(doseq [[kind n] [["Deployment" "codex-pack"] ["Job" "codex-workspace-repo-setup-1"]]]
  (check (str "stage3c: kept " kind "/" n) (some? (doc-of docs kind n))))
;; renovate: 無くなった 3 ファイルは除外から外し、残る 1 回限りの Job は除外のまま。
(let [rv (json/parse-string (slurp "renovate.json") true)
      off (set (mapcat :matchFileNames (filter #(false? (:enabled %)) (:packageRules rv))))]
  (doseq [fname ["argoproj/codex-drive-backup/job-repo-setup-1.yaml" "argoproj/codex-workspace/drive-backup/job-run-1.yaml"
                 "argoproj/codex-workspace/drive-backup/job-verify-1.yaml"]]
    (check (str "renovate does not update one-shot job " fname) (contains? off fname)))
  (doseq [fname ["argoproj/codex-drive-backup/verify-1-fsck.yaml" "argoproj/codex-drive-backup/diag-clone-1-fsck.yaml"
                 "argoproj/codex-drive-backup/verify-2-fsck.yaml"]]
    (check (str "stage3c: renovate rule no longer lists removed " fname) (not (contains? off fname)))
    (check (str "stage3c: file removed " fname) (not (fs/exists? fname)))))

;; §6-4c: ark の検査の資源（PV/PVC・Job・NetworkPolicy・ConfigMap）を外す。スクリプト本体は Git に残す（上の stage3c の確認）。
(doseq [[kind n] [["PersistentVolume" "ark-drive-verify-2"] ["PersistentVolumeClaim" "ark-drive-verify-2"]
                  ["Job" "ark-drive-verify-2-fsck"] ["NetworkPolicy" "ark-drive-verify-2-fsck"]]]
  (check (str "s6-4c: removed " kind "/" n) (nil? (doc-of docs kind n))))
;; §6-4e-3: hermes の検査の資源も外す。
(doseq [[kind n] [["PersistentVolume" "hermes-drive-verify-1"] ["PersistentVolumeClaim" "hermes-drive-verify-1"]
                  ["Job" "hermes-drive-verify-1-fsck"] ["NetworkPolicy" "hermes-drive-verify-1-fsck"]]]
  (check (str "s6-4e-3: removed " kind "/" n) (nil? (doc-of docs kind n))))
(check "s6-4e-3/s6-4h: the verify-fsck ConfigMap is generated only while an isolated restore is checked"
       (= (count checked-restores) (count (filter #(and (= "ConfigMap" (:kind %)) (str/starts-with? (get-in % [:metadata :name]) "codex-drive-verify-fsck-script")) docs))))
(check "s6-4e-3: file removed hermes-verify-1-fsck.yaml" (not (fs/exists? "argoproj/codex-drive-backup/hermes-verify-1-fsck.yaml")))
(let [rv (json/parse-string (slurp "renovate.json") true)
      off (set (mapcat :matchFileNames (filter #(false? (:enabled %)) (:packageRules rv))))]
  (check "s6-4e-3: renovate rule no longer lists removed hermes-verify-1-fsck.yaml"
         (not (contains? off "argoproj/codex-drive-backup/hermes-verify-1-fsck.yaml"))))
(check "s6-4c: file removed ark-verify-2-fsck.yaml" (not (fs/exists? "argoproj/codex-drive-backup/ark-verify-2-fsck.yaml")))
(let [rv (json/parse-string (slurp "renovate.json") true)
      off (set (mapcat :matchFileNames (filter #(false? (:enabled %)) (:packageRules rv))))]
  (check "s6-4c: renovate rule no longer lists removed ark-verify-2-fsck.yaml"
         (not (contains? off "argoproj/codex-drive-backup/ark-verify-2-fsck.yaml"))))

;; §6-4h（BOXP-1361）: 案B反映前の ark 世代の隔離復元は合格を記録して片付けた（§6-8 12/23）。足したものが残っていないこと。
(check "s6-4h: isolated restore volume removed ark-drive-verify-1361" (nil? (doc-of tdocs "Volume" "ark-drive-verify-1361")))
(doseq [[kind n] [["PersistentVolume" "ark-drive-verify-1361"] ["PersistentVolumeClaim" "ark-drive-verify-1361"]
                  ["Job" "ark-drive-verify-1361-fsck"] ["NetworkPolicy" "ark-drive-verify-1361-fsck"]]]
  (check (str "s6-4h: removed " kind "/" n) (nil? (doc-of docs kind n))))
(doseq [p ["argoproj/codex-drive-backup/ark-verify-1361-fsck.yaml" "argoproj/codex-drive-backup/target/ark-verify-1361-volume.yaml"]]
  (check (str "s6-4h: file removed " p) (not (fs/exists? p))))
(check "s6-4h: renovate rule no longer lists the removed file" (not (str/includes? (slurp "renovate.json") "ark-verify-1361-fsck.yaml")))

(println "--- codex-drive: §6-4i etcd の検証用資源の片付け（BOXP-1438 段 1・2） ---")
(check "s6-4i: removed Volume/etcd-drive-verify-1438" (nil? (doc-of tdocs "Volume" "etcd-drive-verify-1438")))
(check "s6-4i: the production etcd patch is unchanged"
       (= {:backupTargetName "codex-drive"} (:spec (doc-of tdocs "Volume" "pvc-948d20d3-2c85-4fb2-92c1-a058fe44912c"))))
(doseq [[kind n] [["PersistentVolume" "etcd-drive-verify-1438"] ["PersistentVolumeClaim" "etcd-drive-verify-1438"]
                  ["Job" "etcd-drive-verify-1438-check"] ["NetworkPolicy" "etcd-drive-verify-1438-check"]]]
  (check (str "s6-4i: removed " kind "/" n) (nil? (doc-of docs kind n))))
(doseq [p ["argoproj/codex-drive-backup/target/etcd-verify-1438-volume.yaml" "argoproj/codex-drive-backup/etcd-verify-1438-check.yaml"
           "argoproj/codex-drive-backup/etcd-list-1438/job.yaml" "argoproj/codex-drive-backup/etcd-list-1438/etcd-files.sh"]]
  (check (str "s6-4i: file removed " p) (not (fs/exists? p))))
;; 段 2: 空になった Application とディレクトリも外した。
(check "s6-4i: the list app is removed"
       (and (not (fs/exists? "argoproj/codex-drive-backup/etcd-list-1438"))
            (not (fs/exists? "argoproj/codex-drive-backup/etcd-list-1438-application.yaml"))
            (not (str/includes? (slurp "argoproj/kustomization.yaml") "etcd-list-1438"))))
(check "s6-4i: renovate rule no longer lists the removed files"
       (not (re-find #"etcd-verify-1438|etcd-list-1438" (slurp "renovate.json"))))

;; §7-7（BOXP-1522）: 4 巻の隔離復元と検査は、合格を記録して片付けた（§7-9 12/31）。Volume・PV・PVC・ConfigMap は、上の「今の隔離復元だけ」の確認が見る。
;; 検査のスクリプト・アプリの設定（verify-1522/）・テスト（verify-apps-test.bb）は、次の検査のために残す。
(check "s7-7: the check Jobs and their NetworkPolicy are removed"
       (not-any? #(str/starts-with? (str (get-in % [:metadata :name])) "drive-verify-1522") docs))
(doseq [p (cons "argoproj/codex-drive-backup/verify-1522-check.yaml"
                (map #(str "argoproj/codex-drive-backup/target/" % "-verify-1-volume.yaml") ["alertmanager" "grok-videos" "loki" "prometheus"]))]
  (check (str "s7-7: file removed " p) (not (fs/exists? p))))
(check "s7-7: renovate rule no longer lists the removed file" (not (str/includes? (slurp "renovate.json") "verify-1522-check.yaml")))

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
;; --- §7-7c（BOXP-1539）: codex-workspace-home の最新の Drive 世代の隔離復元。期待値は仕様の「順番」 ---
(let [v (doc-of tdocs "Volume" "codex-drive-verify-1539")]
  (check "s7-7c: the restore volume has exactly the settings of the spec"
         (= {:backupTargetName "codex-drive" :size "274877906944" :numberOfReplicas 1 :diskSelector ["usb-ssd"] :frontend "blockdev" :accessMode "rwo" :dataEngine "v1"}
            (dissoc (:spec v) :fromBackup)) (:spec v))
  (check "s7-7c: it restores a generation of codex-workspace-home"
         (some? (re-matches #"s3://codex@us-east-1/\?backup=backup-[0-9a-f]{16}&volume=pvc-f81b80fe-11e7-4539-b36a-dbe28416f524" (str (get-in v [:spec :fromBackup])))))
  (check "s7-7c: no labels (no backup job) and no Prune=false (the cleanup prunes it)" (= #{:name :namespace} (set (keys (:metadata v)))) (:metadata v)))
;; §7-7c 順番 3・4 の Job: 秘密・通信・API の権限なし。書けるのは捨てる巻と emptyDir だけ。やり直さない。
(defn isolated-job [n]
  (let [job (doc-of docs "Job" n) pod (get-in job [:spec :template :spec]) [c & more] (:containers pod) sc (:securityContext c)]
    {:one-try (= 0 (get-in job [:spec :backoffLimit])) :no-token (false? (:automountServiceAccountToken pod))
     :one-container (and (some? c) (nil? more) (empty? (:initContainers pod)))
     :no-secret (and (nil? (:envFrom c)) (every? :value (:env c)) (every? #(some % [:persistentVolumeClaim :configMap :emptyDir]) (:volumes pod)))
     :no-host (not-any? #(get pod %) [:hostNetwork :hostPID :hostIPC])
     :no-privilege (and (false? (:privileged sc)) (false? (:allowPrivilegeEscalation sc)) (true? (:readOnlyRootFilesystem sc)) (= {:drop ["ALL"]} (:capabilities sc)))
     :pinned (some? (re-find #"@sha256:[0-9a-f]{64}$" (str (:image c))))
     :no-network (= {:selector (str "app == '" (get-in job [:spec :template :metadata :labels :app]) "'") :types ["Ingress" "Egress"]} (:spec (doc-of docs "NetworkPolicy" n)))}))
(defn bound-to-restore? [n mode]
  (let [pv (:spec (doc-of docs "PersistentVolume" n)) pvc (:spec (doc-of docs "PersistentVolumeClaim" n))]
    (and (= ["codex-drive-verify-1539" mode "Retain" {:namespace "codex-drive-backup" :name n}]
            [(get-in pv [:csi :volumeHandle]) (:volumeMode pv) (:persistentVolumeReclaimPolicy pv) (:claimRef pv)])
         (= [n mode] [(:volumeName pvc) (:volumeMode pvc)]))))
(let [n "codex-drive-verify-1539-fsck" r (isolated-job n)]
  (check "s7-7c: the fsck job is isolated and runs once" (every? true? (vals r)) r)
  (check "s7-7c: fsck reads the restored volume as a block device" (bound-to-restore? "codex-drive-verify-1539" "Block"))
  (check "s7-7c: renovate does not update the finished fsck job" (str/includes? (slurp "renovate.json") "\"argoproj/codex-drive-backup/home-verify-1539-fsck.yaml\"")))

;; §7-7c 順番 4: 中身の検査。戻した home（認証情報入り）を /home/boxp に付けるので、閉じ込めは上と同じ条件で見る。
(let [n "codex-drive-verify-1539-home" r (isolated-job n) pod (get-in (doc-of docs "Job" n) [:spec :template :spec]) c (first (:containers pod))
      env (into {} (map (juxt :name :value) (:env c)))
      cm (first (filter #(and (= "ConfigMap" (:kind %)) (str/starts-with? (get-in % [:metadata :name]) "codex-drive-verify-home-script")) docs))]
  (check "s7-7c: the content job is isolated and runs once" (every? true? (vals r)) r)
  (check "s7-7c: it reads the restored volume as a file system" (bound-to-restore? n "Filesystem"))
  (check "s7-7c: it runs as uid 1000 without fsGroup (fsGroup would rewrite ctime)"
         (= {:runAsNonRoot true :runAsUser 1000 :runAsGroup 1000 :seccompProfile {:type "RuntimeDefault"}} (:securityContext pod)) (:securityContext pod))
  (check "s7-7c: the restored home is at the same path as in production" (= ["/home/boxp"] (map :mountPath (filter #(= "home" (:name %)) (:volumeMounts c)))))
  (check "s7-7c: it uses the workspace image" (str/starts-with? (:image c) "ghcr.io/boxp/arch/codex-workspace:sha-") (:image c))
  (check "s7-7c: the ledger is the one inside the restored home, with its sha256 kept outside"
         (and (= "/home/boxp/verification-artifacts/BOXP-1539/manifest/home.man" (env "LEDGER")) (some? (re-matches #"[0-9a-f]{64}" (str (env "LEDGER_SHA256"))))) env)
  (check "s7-7c: failures known in production are given as sha256 of the place, not as names" (some? (re-matches #"([0-9a-f]{64}(,[0-9a-f]{64})*)?" (str (env "KNOWN_NG")))) env)
  (check "s7-7c: the scripts are the tested files"
         (= (into {} (for [f ["home-check.sh" "home-compare.clj" "home-manifest.c" "home-sqlite.py" "home-use.clj"]] [(keyword f) (slurp (str "argoproj/codex-drive-backup/scripts/" f))]))
            (:data cm)) (keys (:data cm)))
  (check "s7-7c: renovate does not update the finished content job" (str/includes? (slurp "renovate.json") "\"argoproj/codex-drive-backup/home-verify-1539-home.yaml\"")))

(println (if (zero? @failures) "ALL OK" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
