#!/usr/bin/env bb
;; BOXP-1173 仕様 §6-4f（Obsidian Projects/codex-drive-backup/spec.md）手順 2 の検査。期待値は仕様の 2 つの表から。
;; スクリプトは一時ディレクトリの本物のファイル・本物の SQLite で動かす（python3 が要る。無ければ失敗にする）。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str] '[cheshire.core :as json] '[clj-yaml.core :as yaml])
(def fails (atom 0))
(defn check [n ok & info] (println (if ok "ok  " "FAIL") n (if ok "" (pr-str info))) (when-not ok (swap! fails inc)))
(def base "argoproj/codex-drive-backup/")
(def snap 1797386409) ; 2026-12-16T02:00:09Z

(defn run [cmd env] (let [r @(p/process cmd {:extra-env env :out :string :err :string})] (assoc r :all (str (:out r) (:err r)))))
(defn put [f s mtime] (fs/create-dirs (fs/parent f)) (spit (str f) s) (fs/set-last-modified-time f (* 1000 mtime)))
(defn tmp [] (str (fs/create-temp-dir)))

;; --- ark ---
(defn ark [d] (run ["sh" (str base "scripts/s7-ark-saves.sh")] {"SAVES_ROOT" d "SNAPSHOT_EPOCH" (str snap)}))
(let [d (tmp)]
  (put (str d "/SavedArks/My SECRET map/a b.ark") "12345" (- snap 609))
  (put (str d "/SavedArks/old.ark") "123" (- snap 9999))
  (put (str d "/Logs/SECRET.log") "zz" (+ snap 50))
  (let [r (ark d)]
    (check "ark: newest save before the snapshot passes, only SavedArks is counted"
           (and (= 0 (:exit r)) (= (str "ARK-SAVES code=done files=2 bytes=8 newest=" (- snap 609) " snapshot=" snap " age=609\n") (:out r))) r)
    (check "ark: no names in the log" (not (re-find #"SECRET|\.ark" (:all r)))))
  (put (str d "/SavedArks/late.ark") "1" (+ snap 1))
  (let [r (ark d)] (check "ark: a save newer than the snapshot fails" (and (pos? (:exit r)) (str/includes? (:out r) "code=newer_than_snapshot")) r)))
(let [d (tmp)]
  (check "ark: SavedArks absent -> no_saves" (let [r (ark d)] (and (pos? (:exit r)) (str/includes? (:out r) "code=no_saves"))))
  (fs/create-dirs (str d "/SavedArks"))
  (check "ark: SavedArks empty -> no_saves" (let [r (ark d)] (and (pos? (:exit r)) (str/includes? (:out r) "code=no_saves")))))

;; --- etcd: 最新 1 個を写す ---
(defn pick [d w] (run ["sh" (str base "scripts/s7-etcd-pick.sh")] {"SNAPSHOTS_ROOT" d "WORK" w}))
(defn snapshot [body mtime f] ; etcdctl snapshot save と同じ形: 本体（512 の倍数）＋ 本体の sha256 32 バイト
  (fs/create-dirs (fs/parent f))
  (let [b (.getBytes body) h (.digest (java.security.MessageDigest/getInstance "SHA-256") b)]
    (fs/write-bytes f (byte-array (concat b h)))) (fs/set-last-modified-time f (* 1000 mtime)))
(def body (apply str (repeat 1024 "n")))
(let [d (tmp) w (tmp)]
  (put (str d "/x/SECRET-old.db") "old" 1000) (snapshot body 3000 (str d "/SECRET-new.db"))
  (put (str d "/mid.db") "mid" 2000) (put (str d "/later.json") "json" 9000)
  (let [r (pick d w)]
    (check "etcd: copies the newest *.db" (and (= 0 (:exit r)) (fs/exists? (str w "/latest.db")) (= 1056 (fs/size (str w "/latest.db")))) r)
    (check "etcd: one line without names" (= "ETCD-PICK code=done candidates=3 bytes=1056 mtime=3000 hash=ok\n" (:all r)) r)))
(let [d (tmp) f (str d "/SECRET.db")]
  (snapshot body 3000 f)
  (let [b (fs/read-all-bytes f)] (aset-byte b 5 0) (fs/write-bytes f b))
  (check "etcd: changed content -> hash_mismatch" (let [r (pick d (tmp))] (and (pos? (:exit r)) (str/includes? (:out r) "code=hash_mismatch") (not (str/includes? (:all r) "SECRET"))))))
(let [d (tmp)] (put (str d "/a.db") (subs body 0 700) 1)
  (check "etcd: truncated (no trailing hash) -> no_hash" (let [r (pick d (tmp))] (and (pos? (:exit r)) (str/includes? (:out r) "code=no_hash")))))
(check "etcd: no *.db -> fails" (let [r (pick (tmp) (tmp))] (and (pos? (:exit r)) (str/includes? (:out r) "code=no_snapshot"))))

;; --- hermes ---
(defn py [code & args] (let [r (run (into ["python3" "-c" code] args) {})] (assert (= 0 (:exit r)) (:all r))))
(defn mkdb [f] (fs/create-dirs (fs/parent f))
  (py "import sqlite3,sys\nc=sqlite3.connect(sys.argv[1]);c.execute('create table SECRET_t(a)');c.executemany('insert into SECRET_t values(?)',[('SECRET'+str(i)*50,) for i in range(2000)]);c.execute('create index SECRET_i on SECRET_t(a)');c.commit()" (str f)))
(defn mkwal [f] ; 稼働中の複製: -wal に未取り込みの commit が残ったまま終わる
  (py "import sqlite3,sys,os\nc=sqlite3.connect(sys.argv[1]);c.execute('pragma journal_mode=wal');c.execute('create table t(a)');c.commit();c.execute('insert into t values(1)');c.commit();os._exit(0)" (str f)))
(defn hermes [d] (run ["python3" (str base "scripts/s7-hermes-sqlite.py")] {"DATA_ROOT" d}))
(let [d (tmp)]
  (mkwal (str d "/state.db")) (mkdb (str d "/sub/SECRET x.bin")) (spit (str d "/SECRET.txt") "plain") (spit (str d "/empty.db") "")
  (fs/create-sym-link (str d "/SECRET-link.db") (str d "/state.db"))
  (check "hermes: fixture has a live -wal" (pos? (fs/size (str d "/state.db-wal"))))
  (let [r (hermes d)]
    (check "hermes: all DBs ok (found by header, symlinks not followed)"
           (and (= 0 (:exit r)) (re-find #"(?m)^HERMES-DBS code=done files=\d+ dbs=2 ok=2 ng=0 state=ok$" (:out r))) r)
    (check "hermes: one line per DB" (= 2 (count (re-seq #"(?m)^HERMES-DB p=[0-9a-f]{64} size=\d+ result=ok$" (:out r)))) r)
    (check "hermes: no names or contents in the log" (not (str/includes? (:all r) "SECRET")) r)))
(let [d (tmp) f (str d "/sub/SECRET.db")]
  (mkwal (str d "/state.db")) (mkdb f)
  (py "import sys\nf=open(sys.argv[1],'r+b');f.seek(4096*20);f.write(b'\\xff'*4096*10)" f)
  (let [r (hermes d)]
    (check "hermes: a corrupted DB -> code=ng, state still ok"
           (and (pos? (:exit r)) (re-find #"HERMES-DBS code=ng files=\d+ dbs=2 ok=1 ng=1 state=ok" (:out r))) r)
    (check "hermes: corruption message is not logged" (not (str/includes? (:all r) "SECRET")) r)))
(let [d (tmp)] (mkdb (str d "/other.db"))
  (check "hermes: no state.db -> state=absent and fails" (let [r (hermes d)] (and (pos? (:exit r)) (str/includes? (:out r) "state=absent")))))
(check "hermes: no DB at all fails" (let [r (hermes (tmp))] (and (pos? (:exit r)) (str/includes? (:out r) "code=no_db"))))
(let [d (tmp) f (str d "/SECRET-locked")]
  (mkdb (str d "/state.db")) (spit f "x") (fs/set-posix-file-permissions f "---------")
  (if (= "root" (System/getProperty "user.name")) (println "skip unreadable (root)")
      (let [r (hermes d)] (check "hermes: an unreadable file -> code=unreadable" (and (pos? (:exit r)) (str/includes? (:out r) "code=unreadable") (not (str/includes? (:all r) "SECRET"))) r))))

;; --- マニフェスト ---
(def docs (->> (str/split (:out (run ["kustomize" "build" base] {})) #"(?m)^---\s*$") (remove str/blank?) (map yaml/parse-string)))
(defn doc-of [k n] (first (filter #(and (= k (:kind %)) (= n (get-in % [:metadata :name]))) docs)))
(def off (set (mapcat :matchFileNames (filter #(false? (:enabled %)) (:packageRules (json/parse-string (slurp "renovate.json") true))))))
(check "renovate does not update the one-shot jobs" (contains? off (str base "s7-verify-checks.yaml")))
(doseq [[vol size jobname] [["ark-drive-verify-3" "53687091200" "ark-drive-verify-3-saves"]
                            ["etcd-drive-verify-2" "10737418240" "etcd-drive-verify-2-status"]
                            ["hermes-drive-verify-2" "32212254720" "hermes-drive-verify-2-sqlite"]]]
  (let [pv (doc-of "PersistentVolume" vol) pvc (doc-of "PersistentVolumeClaim" vol) job (doc-of "Job" jobname)
        ps (get-in job [:spec :template :spec]) cs (concat (:initContainers ps) (:containers ps))]
    (check (str vol ": PV points at the restored copy only, Retain")
           (= ["driver.longhorn.io" vol "ext4" "Filesystem" "Retain" "longhorn-static" size {:namespace "codex-drive-backup" :name vol}]
              [(get-in pv [:spec :csi :driver]) (get-in pv [:spec :csi :volumeHandle]) (get-in pv [:spec :csi :fsType]) (get-in pv [:spec :volumeMode])
               (get-in pv [:spec :persistentVolumeReclaimPolicy]) (get-in pv [:spec :storageClassName]) (str (get-in pv [:spec :capacity :storage]))
               (into {} (get-in pv [:spec :claimRef]))]) pv)
    (check (str vol ": PVC names that PV") (= [vol "longhorn-static" size] [(get-in pvc [:spec :volumeName]) (get-in pvc [:spec :storageClassName]) (str (get-in pvc [:spec :resources :requests :storage]))]))
    (check (str jobname ": one shot, no token, low priority, denied network label")
           (= [0 "Never" false "drive-backup-low" "s7-verify"]
              [(get-in job [:spec :backoffLimit]) (:restartPolicy ps) (:automountServiceAccountToken ps) (:priorityClassName ps) (get-in job [:spec :template :metadata :labels :app])]))
    (check (str jobname ": only the restored copy as PVC, no secrets")
           (and job (= #{vol} (set (keep #(get-in % [:persistentVolumeClaim :claimName]) (:volumes ps)))) (not-any? :secret (:volumes ps))
                (not-any? :envFrom cs) (not-any? #(some :valueFrom (:env %)) cs)))
    (check (str jobname ": unprivileged, drop ALL, read-only root, pinned images")
           (and (seq cs) (every? #(let [sc (:securityContext %)]
                                    (and (false? (:privileged sc)) (false? (:allowPrivilegeEscalation sc)) (true? (:readOnlyRootFilesystem sc))
                                         (= ["ALL"] (get-in sc [:capabilities :drop])) (re-find #"@sha256:[0-9a-f]{64}$" (:image %)))) cs)))
    (check (str jobname ": copy is mounted read-only except for hermes (WAL recovery)")
           (let [ms (filter #(= "data" (:name %)) (mapcat :volumeMounts cs))]
             (and (seq ms) (every? #(= (not= vol "hermes-drive-verify-2") (boolean (:readOnly %))) ms))))))
(check "ark: the snapshot time is that of the 12/16 generation"
       (= [{:name "SNAPSHOT_EPOCH" :value (str snap)}] (filter #(= "SNAPSHOT_EPOCH" (:name %)) (:env (first (get-in (doc-of "Job" "ark-drive-verify-3-saves") [:spec :template :spec :containers]))))))
(let [np (doc-of "NetworkPolicy" "s7-verify")]
  (check "NetworkPolicy denies everything" (and (= "app == 's7-verify'" (get-in np [:spec :selector])) (= ["Ingress" "Egress"] (get-in np [:spec :types]))
                                                (empty? (get-in np [:spec :ingress])) (empty? (get-in np [:spec :egress])))))
(println (if (zero? @fails) "ALL OK" (str @fails " FAILED")))
(System/exit (if (zero? @fails) 0 1))
