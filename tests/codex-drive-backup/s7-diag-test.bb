#!/usr/bin/env bb
;; BOXP-1173 仕様 §6-4f-2・§6-4f-3（Obsidian Projects/codex-drive-backup/spec.md）の追加診断。期待値は仕様の表から。
;; スクリプトは一時ディレクトリの本物の SQLite で動かす（python3 が要る。無ければ失敗にする）。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str] '[cheshire.core :as json] '[clj-yaml.core :as yaml])
(def fails (atom 0))
(defn check [n ok & info] (println (if ok "ok  " "FAIL") n (if ok "" (pr-str info))) (when-not ok (swap! fails inc)))
(def base "argoproj/codex-drive-backup/")
(defn run [cmd env] (let [r @(p/process cmd {:extra-env env :out :string :err :string})] (assoc r :all (str (:out r) (:err r)))))
(defn tmp [] (str (fs/create-temp-dir)))
(defn sha [x] (let [b (if (string? x) (.getBytes x) x)] (apply str (map #(format "%02x" %) (.digest (java.security.MessageDigest/getInstance "SHA-256") b)))))
(defn py [code & args] (let [r (run (into ["python3" "-c" code] args) {})] (assert (= 0 (:exit r)) (:all r))))
(defn mkdb [f] (py "import sqlite3,sys\nc=sqlite3.connect(sys.argv[1]);c.execute('create table SECRET_t(a)');c.executemany('insert into SECRET_t values(?)',[('SECRET'+str(i)*50,) for i in range(2000)]);c.execute('create index SECRET_i on SECRET_t(a)');c.commit()" f))
(defn diag [f] (run ["python3" (str base "scripts/s7-hermes-diag.py")] {"DB_FILE" f "HOLD_SECONDS" "0"}))

;; --- 復元側: 種類分け ---
(let [f (str (tmp) "/SECRET.db")]
  (mkdb f)
  (let [before (sha (fs/read-all-bytes f)) r (diag f)]
    (check "diag: a healthy DB -> code=ok with the file's sha256"
           (and (= 0 (:exit r)) (re-find (re-pattern (str "(?m)^HERMES-DIAG code=ok size=" (fs/size f) " sha256=" before " sqlite=[0-9.]+ rows=0 page=0 index=0 fts=0 value=0 other=0$")) (:out r))) r)
    (check "diag: the file is not changed and nothing is created next to it" (and (= before (sha (fs/read-all-bytes f))) (= 1 (count (fs/list-dir (fs/parent f))))))))
(let [f (str (tmp) "/SECRET.db")]
  (mkdb f)
  ;; 索引だけが表と食い違う DB（索引の中身を消す）: 本体は読める
  (py "import sqlite3,sys\nc=sqlite3.connect(sys.argv[1]);r=c.execute(\"select rootpage from sqlite_master where name='SECRET_i'\").fetchone()[0];c.execute(\"create table SECRET_e(a)\");e=c.execute(\"select rootpage from sqlite_master where name='SECRET_e'\").fetchone()[0];c.commit();c.execute('create index SECRET_j on SECRET_e(a)');c.commit();j=c.execute(\"select rootpage from sqlite_master where name='SECRET_j'\").fetchone()[0];c.execute('pragma writable_schema=1');c.execute(\"update sqlite_master set rootpage=? where name='SECRET_i'\",(j,));c.execute(\"delete from sqlite_master where name='SECRET_j'\");c.commit()" f)
  (let [r (diag f) m (re-find #"code=ng .* rows=(\d+) page=(\d+) index=(\d+) fts=(\d+) value=(\d+) other=(\d+)" (:out r))]
    (check "diag: an index that disagrees with its table -> class index" (and (= 0 (:exit r)) m (pos? (parse-long (nth m 3))) (= ["0" "0" "0"] (subvec (vec m) 4 7))) r)
    (check "diag: the object is given as a hash only" (and (str/includes? (:out r) (str "HERMES-DIAG-OBJ class=index obj=" (sha "SECRET_i") " rows=")) (not (str/includes? (:all r) "SECRET"))) r)))
(let [f (str (tmp) "/SECRET.db")]
  (mkdb f)
  (py "import sys\nf=open(sys.argv[1],'r+b');f.seek(4096*20);f.write(b'\\xff'*4096*10)" f)
  (let [r (diag f)] (check "diag: broken pages -> page>0 or a fixed error name, no message text"
                           (and (= 0 (:exit r)) (re-find #"code=(ng .* page=[1-9]|SQLITE_[A-Z_]+ )" (:out r)) (not (str/includes? (:all r) "SECRET"))) r)))
(check "diag: no file -> code=no_file and fails" (let [r (diag (str (tmp) "/SECRET.db"))] (and (pos? (:exit r)) (= "HERMES-DIAG code=no_file\n" (:all r)))))
;; SQLite の指摘の文の分類（文は SQLite の btree.c / pragma.c / fts5 のもの）
(let [r (run ["python3" "-c" (str "import importlib.util as u\ns=u.spec_from_file_location('d','" base "scripts/s7-hermes-diag.py');m=u.module_from_spec(s);s.loader.exec_module(m)\n"
                                  "for t in ['row 5 missing from index ix','wrong # of entries in index ix','non-unique entry in index ix','malformed inverted index for FTS5 table main.mf','unable to validate the inverted index for FTS5 table main.mf: x','Tree 3 page 9: btreeInitPage() returns error code 11','Page 7: never used','Freelist: size is 1 but should be 2','NULL value in t.c','CHECK constraint failed in t','zzz']: print(*m.classify(t))")] {})]
  (check "diag: classification table"
         (= ["index ix" "index ix" "index ix" "fts main.mf" "fts main.mf" "page -" "page -" "page -" "value t.c" "value t" "other -"] (str/split-lines (str/trim (:out r)))) r))

;; --- マニフェスト ---
(defn build [d] (->> (str/split (:out (run ["kustomize" "build" d] {})) #"(?m)^---\s*$") (remove str/blank?) (map yaml/parse-string)))
(def docs (build base))
(def hdocs (build "argoproj/hermes-agent"))
(defn doc-of [ds k n] (first (filter #(and (= k (:kind %)) (= n (get-in % [:metadata :name]))) ds)))
(def db-path "backups/pre-v0.22.5-20261026T080624Z/state.db")
(def off (set (mapcat :matchFileNames (filter #(false? (:enabled %)) (:packageRules (json/parse-string (slurp "renovate.json") true))))))
(check "renovate does not update the one-shot jobs"
       (and (contains? off (str base "s7-verify-diag.yaml")) (contains? off (str base "s7-verify-diag-state.yaml")) (contains? off "argoproj/hermes-agent/job-backup-db-hash-2.yaml")))
(doseq [[ds n claim label] [[docs "hermes-drive-verify-2-diag" "hermes-drive-verify-2" "s7-verify"]
                            [docs "hermes-drive-verify-2-diag-state" "hermes-drive-verify-2" "s7-verify"]
                            [docs "etcd-drive-verify-2-status-2" "etcd-drive-verify-2" "s7-verify"]
                            [hdocs "hermes-backup-db-hash-2" "hermes-agent-data" "hermes-backup-db-hash-2"]]]
  (let [job (doc-of ds "Job" n) ps (get-in job [:spec :template :spec]) cs (concat (:initContainers ps) (:containers ps))]
    (check (str n ": one shot, no token, own label, one PVC, no secrets")
           (and job (= [0 "Never" false label] [(get-in job [:spec :backoffLimit]) (:restartPolicy ps) (:automountServiceAccountToken ps) (get-in job [:spec :template :metadata :labels :app])])
                (= [claim] (keep #(get-in % [:persistentVolumeClaim :claimName]) (:volumes ps)))
                (not-any? :secret (:volumes ps)) (not-any? :envFrom cs) (not-any? #(some :valueFrom (:env %)) cs)))
    (check (str n ": unprivileged, drop ALL, read-only root, pinned images")
           (and (seq cs) (every? #(let [sc (:securityContext %)]
                                    (and (false? (:privileged sc)) (false? (:allowPrivilegeEscalation sc)) (true? (:readOnlyRootFilesystem sc))
                                         (= ["ALL"] (get-in sc [:capabilities :drop])) (re-find #"@sha256:[0-9a-f]{64}$" (:image %)))) cs)))
    (check (str n ": data is mounted read-only")
           (let [ms (filter #(= "data" (:name %)) (mapcat :volumeMounts cs))] (and (seq ms) (every? :readOnly ms))))))
(check "diag looks at that one file" (= (str "/data/" db-path) (some #(when (= "DB_FILE" (:name %)) (:value %)) (:env (first (get-in (doc-of docs "Job" "hermes-drive-verify-2-diag") [:spec :template :spec :containers]))))))
;; §6-4f-3: 稼働中の DB（最上位の state.db）の診断。空でない -wal が残っていたら読まない。
(let [c (first (get-in (doc-of docs "Job" "hermes-drive-verify-2-diag-state") [:spec :template :spec :containers]))
      envs (into {} (map (juxt :name :value) (:env c)))
      go (fn [f] (run (mapv #(str/replace % "/scripts/" (str base "scripts/")) (:command c)) {"DB_FILE" f "HOLD_SECONDS" "0"}))]
  (check "diag-state looks at the top-level state.db" (= "/data/state.db" (envs "DB_FILE")))
  (let [f (str (tmp) "/SECRET.db")]
    (mkdb f)
    (check "diag-state: no -wal -> the same diagnosis" (let [r (go f)] (and (= 0 (:exit r)) (re-find #"(?m)^HERMES-DIAG code=ok " (:out r)))))
    (spit (str f "-wal") "")
    (check "diag-state: an empty -wal is fine" (= 0 (:exit (go f))))
    (spit (str f "-wal") "x")
    (check "diag-state: a -wal with content -> wal_left, not read" (let [r (go f)] (and (pos? (:exit r)) (= "HERMES-DIAG code=wal_left\n" (:all r)))))))
(check "round-2 Jobs and their script ConfigMap are unchanged (a finished Job cannot change)"
       (= "codex-drive-s7-diag-script-md88dkd9m2" (some #(when (= "scripts" (:name %)) (get-in % [:configMap :name])) (get-in (doc-of docs "Job" "hermes-drive-verify-2-diag") [:spec :template :spec :volumes]))))
(check "the rejected first prod Job is gone" (nil? (doc-of hdocs "Job" "hermes-backup-db-hash-1")))
(let [job (doc-of hdocs "Job" "hermes-backup-db-hash-2") ps (get-in job [:spec :template :spec]) c (first (:containers ps))]
  (check "prod: same node as hermes-agent, time-limited, whole PVC read-only at the volume too, no fsGroup change"
         (and (= "hermes-agent" (get-in job [:metadata :namespace])) (pos-int? (get-in job [:spec :activeDeadlineSeconds]))
              (= [{:topologyKey "kubernetes.io/hostname" :labelSelector {:matchLabels {:app "hermes-agent"}}}]
                 (get-in ps [:affinity :podAffinity :requiredDuringSchedulingIgnoredDuringExecution]))
              (true? (get-in (first (:volumes ps)) [:persistentVolumeClaim :readOnly])) (nil? (get-in ps [:securityContext :fsGroup]))))
  ;; ns hermes-agent は PodSecurity baseline。足せる権限に頼らず、ファイルの持ち主として読む。
  (check "prod: reads as the file owner with no added capability"
         (= [1000 10000 true nil] ((juxt :runAsUser :runAsGroup :runAsNonRoot #(get-in % [:capabilities :add])) (:securityContext c))))
  (let [np (doc-of hdocs "NetworkPolicy" "hermes-backup-db-hash-2")]
    (check "prod: NetworkPolicy denies everything for that Pod only"
           (and (= "app == 'hermes-backup-db-hash-2'" (get-in np [:spec :selector])) (= ["Ingress" "Egress"] (get-in np [:spec :types]))
                (empty? (get-in np [:spec :ingress])) (empty? (get-in np [:spec :egress])))))
  (let [svc-sel (keep #(get-in % [:spec :selector :app]) (filter #(= "Service" (:kind %)) hdocs))]
    (check "prod: no Service selects the Job's Pod" (not-any? #{"hermes-backup-db-hash-2"} svc-sel)))
  ;; 同じコマンドを手元のディレクトリで動かす
  (let [d (tmp) f (str d "/" db-path) env (into {"HOLD_SECONDS" "0" "DATA_ROOT" d} (for [e (:env c) :when (= "DB_REL" (:name e))] [(:name e) (:value e)]))]
    (check "prod: the directory cannot be entered or is absent -> no_access" (let [r (run (:command c) env)] (and (pos? (:exit r)) (= "HERMES-FILE side=prod code=no_access\n" (:all r)))))
    (fs/create-dirs (fs/parent f))
    (check "prod: file absent -> no_file" (let [r (run (:command c) env)] (and (pos? (:exit r)) (= "HERMES-FILE side=prod code=no_file\n" (:all r)))))
    (spit f "abc") (fs/set-last-modified-time f 5000000)
    (let [r (run (:command c) env)]
      (check "prod: one line with the sha256" (and (= 0 (:exit r)) (= (str "HERMES-FILE side=prod code=done size=3 mtime=5000 sha256=" (sha "abc") "\n") (:all r))) r))))
(check "first-round Jobs' script ConfigMap is unchanged (a finished Job cannot change)"
       (= "codex-drive-s7-verify-script" (some #(when (= "scripts" (:name %)) (str/replace (get-in % [:configMap :name] "") #"-[a-z0-9]{10}$" "")) (get-in (doc-of docs "Job" "ark-drive-verify-3-saves") [:spec :template :spec :volumes]))))
(println (if (zero? @fails) "ALL OK" (str @fails " FAILED")))
(System/exit (if (zero? @fails) 0 1))
