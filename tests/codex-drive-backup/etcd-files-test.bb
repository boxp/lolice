#!/usr/bin/env bb
;; BOXP-1173 etcd-snapshots の復元確認（Obsidian Projects/codex-drive-backup/spec.md §6-4d・§6-4d-2）のテスト。
;; 期待値は仕様 §6-4d-2 の表・例から。sha256 はこのテストの中で java.security.MessageDigest で求める（実装からは写さない）。
;; debugfs はスタブ（ディレクトリを ls -p / cat の形で返す）。実 ext4 での挙動は、mke2fs と debugfs が PATH に在るときだけ
;; 追加で確かめる（無い環境では飛ばしたと出す。検査 image の中での実行は PR に記録）。
(require '[clojure.string :as str] '[babashka.process :as p] '[babashka.fs :as fs] '[clj-yaml.core :as yaml] '[cheshire.core :as json])

(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok? (println "ok  " label)
      (do (swap! failures inc) (println "FAIL" label (or detail "")))))

(def script "argoproj/codex-drive-backup/scripts/etcd-files.sh")

(defn sha256 [^bytes b]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")]
    (apply str (map #(format "%02x" %) (.digest md b)))))
(defn sha-str [s] (sha256 (.getBytes ^String s "UTF-8")))

;; debugfs のスタブ: -R "ls -p <path>" <dev> と -R "cat <path>" <dev> だけ。STUB_ROOT の木を返す。
;; 出力の形は e2fsprogs 1.47 の ls -p（/ino/mode/uid/gid/name/size/、ディレクトリは size が空）。
(def stub
  "#!/bin/bash
[ \"$1\" = \"-R\" ] || exit 9
req=$2
echo \"$req\" >> \"$STUB_LOG\"
echo 'debugfs 1.47.0 (5-Feb-2023)' >&2
set -- $req
cmd=$1; shift
case \"$cmd\" in
  ls)
    [ \"$1\" = \"-p\" ] || exit 9
    d=\"$STUB_ROOT$2\"
    [ -d \"$d\" ] || { echo \"$2: File not found by ext2_lookup\" >&2; exit 0; }
    [ -n \"${STUB_LS_EMPTY:-}\" ] && exit 0
    echo '/2/040755/0/0/.//'
    echo '/2/040755/0/0/..//'
    i=11
    for e in \"$d\"/* \"$d\"/.[!.]*; do
      [ -e \"$e\" ] || [ -L \"$e\" ] || continue
      i=$((i+1)); n=$(basename \"$e\")
      if [ -L \"$e\" ]; then echo \"/$i/120777/0/0/$n/7/\"
      elif [ -d \"$e\" ]; then echo \"/$i/040755/0/0/$n//\"
      else echo \"/$i/100600/0/0/$n/$(wc -c < \"$e\" | tr -d ' ')/\"; fi
    done ;;
  cat)
    f=\"$STUB_ROOT$1\"
    if [ -n \"${STUB_SHORT:-}\" ] && [ \"$1\" = \"$STUB_SHORT\" ]; then head -c 2 \"$f\"; exit 0; fi
    cat \"$f\" ;;
  *) exit 9 ;;
esac
")

(defn mk-tree [files]
  (let [root (str (fs/create-temp-dir))]
    (doseq [[rel content] files]
      (let [f (fs/path root rel)]
        (fs/create-dirs (fs/parent f))
        (if (= :dir content) (fs/create-dirs f) (fs/write-bytes f content))))
    root))

(defn run [mode root & [env]]
  (let [bin (str (fs/create-temp-dir))
        tmp (str (fs/create-temp-dir))
        log (str bin "/log")
        dev (str bin "/dev")]
    (spit (str bin "/debugfs") stub) (spit log "") (spit dev "")
    (fs/set-posix-file-permissions (str bin "/debugfs") "rwxr-xr-x")
    (if-not (fs/exists? script)
      {:exit -1 :out "" :err "script missing" :lines []}
      (let [r (p/shell {:out :string :err :string :continue true
                        :extra-env (merge {"PATH" (str bin ":" (System/getenv "PATH"))
                                           "LIST_MODE" mode "LIST_TMP" tmp "STUB_ROOT" root "STUB_LOG" log
                                           "LIST_DEV" dev "LIST_ROOT" root
                                           "LIST_SIDE" ({"debugfs" "restore" "dir" "prod"} mode "x")}
                                          env)}
                       "sh" script)]
        {:exit (:exit r) :out (:out r) :err (:err r) :log (slurp log) :tmp tmp
         :lines (remove str/blank? (str/split-lines (:out r)))}))))

(defn summary [r]
  (when-let [l (first (filter #(str/starts-with? % "ETCD-FILES ") (:lines r)))]
    (into {} (map #(let [[k v] (str/split % #"=" 2)] [(keyword k) v]) (rest (str/split l #" "))))))

;; --- 例 1（§6-4d-2）: a.db=hello、snap/b.db=1 MiB の 0、空の empty --------------------
(def zeros (byte-array 1048576))
(def files1 {"a.db" (.getBytes "hello") "snap/b.db" zeros "empty" (byte-array 0)})
(def expected-lines
  (sort (for [[rel c] files1]
          (str "ETCD-FILE p=" (sha-str rel) " size=" (alength ^bytes c) " sha256=" (sha256 c)))))
(def expected-digest (sha-str (apply str (map #(str % "\n") expected-lines))))

(check "spec example hashes (hello / 1 MiB zeros / empty)"
       (and (str/starts-with? (sha256 (.getBytes "hello")) "2cf24dba")
            (str/starts-with? (sha256 zeros) "30e14955")
            (str/starts-with? (sha256 (byte-array 0)) "e3b0c442")))

(doseq [[mode side] [["debugfs" "restore"] ["dir" "prod"]]]
  (let [root (mk-tree files1)
        r (run mode root)
        s (summary r)]
    (check (str mode ": exit 0") (zero? (:exit r)) (str (:exit r) " " (:out r) (:err r)))
    (check (str mode ": one ETCD-FILE line per regular file, sorted by p, as in the spec")
           (= expected-lines (filter #(str/starts-with? % "ETCD-FILE ") (:lines r)))
           (:out r))
    (check (str mode ": summary is the last line") (some-> (last (:lines r)) (str/starts-with? "ETCD-FILES ")))
    (check (str mode ": summary code/side/files/dirs/others/bytes")
           (= ["done" side "3" "1" "0" "1048581"] (mapv s [:code :side :files :dirs :others :bytes]))
           (str s))
    (check (str mode ": digest is sha256 of the sorted lines") (= expected-digest (:digest s)) (str s))
    (check (str mode ": no file names in the output")
           (not (re-find #"a\.db|b\.db|snap|empty" (str (:out r) (:err r)))) (str (:out r) (:err r)))
    (check (str mode ": only ETCD-FILE / ETCD-FILES lines")
           (every? #(re-find #"^ETCD-FILES? " %) (remove str/blank? (str/split-lines (str (:out r) (:err r))))))
    (check (str mode ": nothing left in the temp dir") (empty? (fs/list-dir (:tmp r))) (str (seq (fs/list-dir (:tmp r)))))
    (check (str mode ": the source tree is unchanged (read only)")
           (= (set (map str (keys files1)))
              (set (map #(str (fs/relativize root %)) (filter fs/regular-file? (fs/glob root "**"))))))))

;; 両側の digest が同じ
(let [root (mk-tree files1)]
  (check "both sides give the same digest for the same tree"
         (= (:digest (summary (run "debugfs" root))) (:digest (summary (run "dir" root))))))

;; debugfs は ls -p と cat しか呼ばない（書く操作をしない）
(let [r (run "debugfs" (mk-tree files1))]
  (check "debugfs is only asked to ls -p and cat"
         (every? #(re-find #"^(ls -p|cat) /" %) (remove str/blank? (str/split-lines (:log r)))) (:log r)))

;; --- lost+found は数えない --------------------------------------------------------------
(doseq [mode ["debugfs" "dir"]]
  (let [r (run mode (mk-tree (assoc files1 "lost+found" :dir "lost+found/x" (.getBytes "orphan"))))
        s (summary r)]
    (check (str mode ": top-level lost+found is not counted, digest unchanged")
           (= ["done" "3" "1" expected-digest] (mapv s [:code :files :dirs :digest])) (str s))))

;; --- 1 バイト違うと行と digest が変わる ---------------------------------------------------
(doseq [mode ["debugfs" "dir"]]
  (let [s (summary (run mode (mk-tree (assoc files1 "a.db" (.getBytes "hellp")))))]
    (check (str mode ": one differing byte changes the digest")
           (and (= "done" (:code s)) (= "3" (:files s)) (not= expected-digest (:digest s))) (str s))))

;; --- 0 個 -------------------------------------------------------------------------------
(doseq [mode ["debugfs" "dir"]]
  (let [r (run mode (mk-tree {}))
        s (summary r)]
    (check (str mode ": empty tree -> done files=0 exit 0")
           (and (zero? (:exit r)) (= ["done" "0" "0" "0"] (mapv s [:code :files :dirs :bytes]))) (:out r))))

;; --- symlink は others ------------------------------------------------------------------
(doseq [mode ["debugfs" "dir"]]
  (let [root (mk-tree files1)
        _ (fs/create-sym-link (fs/path root "link") "a.db")
        s (summary (run mode root))]
    (check (str mode ": symlink counted as others, not read")
           (= ["done" "3" "1" expected-digest] (mapv s [:code :files :others :digest])) (str s))))

;; --- 使えない文字の名前 -----------------------------------------------------------------
(doseq [mode ["debugfs" "dir"]]
  (let [r (run mode (mk-tree (assoc files1 "my file.db" (.getBytes "x"))))]
    (check (str mode ": unsafe name -> unsafe_name exit 52, name not printed")
           (and (= 52 (:exit r)) (str/includes? (:out r) "ETCD-FILES code=unsafe_name")
                (str/includes? (:out r) "count=1") (not (str/includes? (str (:out r) (:err r)) "my file")))
           (str (:exit r) " " (:out r)))
    (check (str mode ": unsafe name -> no ETCD-FILE lines")
           (empty? (filter #(str/starts-with? % "ETCD-FILE ") (:lines r))))))

;; --- 読めない ---------------------------------------------------------------------------
(let [r (run "debugfs" (mk-tree files1) {"STUB_SHORT" "/a.db"})]
  (check "debugfs: short read -> read_failed exit 53 with p only"
         (and (= 53 (:exit r)) (str/includes? (:out r) "ETCD-FILES code=read_failed") (str/includes? (:out r) (str " p=" (sha-str "a.db")))
              (not (str/includes? (:out r) "code=done")))
         (str (:exit r) " " (:out r))))
(let [r (run "debugfs" (mk-tree files1) {"STUB_LS_EMPTY" "1"})]
  (check "debugfs: root listing empty -> list_failed exit 51"
         (and (= 51 (:exit r)) (str/includes? (:out r) "ETCD-FILES code=list_failed")) (str (:exit r) " " (:out r))))
(let [r (run "debugfs" (mk-tree files1) {"LIST_DEV" "/nonexistent-dev"})]
  (check "debugfs: no device -> no_source exit 50"
         (and (= 50 (:exit r)) (str/includes? (:out r) "ETCD-FILES code=no_source")) (str (:exit r) " " (:out r))))
(let [r (run "dir" "/nonexistent-root")]
  (check "dir: no directory -> no_source exit 50"
         (and (= 50 (:exit r)) (str/includes? (:out r) "ETCD-FILES code=no_source")) (str (:exit r) " " (:out r))))
;; 列挙のあとで開けなくなったファイル（消えた・権限なし）: シェルの「cannot open <パス>」を出さず read_failed だけ（§6-4d-2 ファイル名はログに出さない）。
(let [root (mk-tree files1)
      _ (fs/set-posix-file-permissions (str root "/a.db") "---------")
      r (run "dir" root)]
  (if (zero? (:exit (p/shell {:continue true :out :string :err :string} "cat" (str root "/a.db"))))
    (println "skip dir: unreadable file (running as a user that can read it)")
    (do (check "dir: unreadable file -> read_failed exit 53 with p only"
               (and (= 53 (:exit r)) (str/includes? (:out r) (str "ETCD-FILES code=read_failed side=prod p=" (sha-str "a.db")))
                    (not (str/includes? (:out r) "code=done")))
               (str (:exit r) " " (:out r)))
        (check "dir: unreadable file -> no file name or path on stdout/stderr"
               (not (re-find #"a\.db|cannot open|Permission" (str (:out r) (:err r)))) (str (:out r) (:err r)))))
  (fs/set-posix-file-permissions (str root "/a.db") "rw-------"))
(let [r (run "bogus" (mk-tree files1))]
  (check "bad LIST_MODE -> no_source exit 50" (= 50 (:exit r)) (str (:exit r) " " (:out r))))

;; --- 実 ext4（mke2fs・debugfs が在るときだけ） -------------------------------------------
(if (and (fs/which "mke2fs") (fs/which "debugfs") (fs/exists? script))
  (let [root (mk-tree files1)
        img (str (fs/create-temp-dir) "/fs.img")
        _ (p/shell {:out :string :err :string} "mke2fs" "-q" "-t" "ext4" "-d" root img "64M")
        tmp (str (fs/create-temp-dir))
        r (p/shell {:out :string :err :string :continue true
                    :extra-env {"LIST_MODE" "debugfs" "LIST_DEV" img "LIST_TMP" tmp}} "sh" script)
        s (summary {:lines (str/split-lines (:out r))})]
    (check "real ext4: debugfs side matches the spec digest (lost+found from mkfs not counted)"
           (= ["done" "3" "1" expected-digest] (mapv s [:code :files :dirs :digest])) (str (:out r) (:err r))))
  (println "skip real ext4 (mke2fs/debugfs not on PATH)"))

;; --- 片付け（§6-4e 段 1）: etcd は Drive確定。検査の資源は Git から外し prune で消す。スクリプトは残す ---
(defn build [dir]
  (if (fs/exists? (str dir "/kustomization.yaml"))
    (->> (p/shell {:out :string} "kustomize" "build" dir) :out
         (#(str/split % #"\n---\n")) (map yaml/parse-string) (remove nil?))
    []))
(defn doc-of [ds kind name] (first (filter #(and (= kind (:kind %)) (= name (get-in % [:metadata :name]))) ds)))
(def docs (build "argoproj/codex-drive-backup"))
(def ldocs (build "argoproj/codex-drive-backup/etcd-list"))
(doseq [[kind n] [["PersistentVolume" "etcd-drive-verify-1"] ["PersistentVolumeClaim" "etcd-drive-verify-1"]
                  ["Job" "etcd-drive-verify-1-check"] ["NetworkPolicy" "etcd-drive-verify-1-check"]]]
  (check (str "cleanup: removed " kind "/" n) (nil? (doc-of docs kind n))))
(check "cleanup: the check script ConfigMap is no longer generated"
       (empty? (filter #(and (= "ConfigMap" (:kind %)) (str/starts-with? (get-in % [:metadata :name]) "codex-drive-verify-fsck-script")) docs)))
(check "cleanup: codex-pack Deployment and its script ConfigMap are still there"
       (and (some? (doc-of docs "Deployment" "codex-pack"))
            (some #(and (= "ConfigMap" (:kind %)) (str/starts-with? (get-in % [:metadata :name]) "codex-pack-script")) docs)))
(check "cleanup: etcd-list/ still builds and is empty (stage 1: the Application prunes its Job, NetworkPolicy and ConfigMap)"
       (and (fs/exists? "argoproj/codex-drive-backup/etcd-list/kustomization.yaml") (empty? ldocs)) (map :kind ldocs))
(doseq [f ["argoproj/codex-drive-backup/etcd-verify-1-check.yaml" "argoproj/codex-drive-backup/etcd-list/job.yaml"
           "argoproj/codex-drive-backup/etcd-list/etcd-files.sh" "argoproj/codex-drive-backup/target/etcd-verify-1-volume.yaml"]]
  (check (str "cleanup: file removed " f) (not (fs/exists? f))))
(check "cleanup: both scripts stay in Git for the next check"
       (and (fs/exists? script) (fs/exists? "argoproj/codex-drive-backup/scripts/verify-fsck.sh")))
;; 段 1 では Application は残す（中身が空になってから段 2 で外す。argocd-prune-guard の決まり）。
(let [f "argoproj/codex-drive-backup/etcd-list-application.yaml"
      app (when (fs/exists? f) (yaml/parse-string (slurp f)))
      root (yaml/parse-string (slurp "argoproj/kustomization.yaml"))]
  (check "cleanup stage 1: Application codex-drive-backup-etcd-list is kept with prune and allowEmpty, no finalizer"
         (and (= "codex-drive-backup-etcd-list" (get-in app [:metadata :name]))
              (= "argoproj/codex-drive-backup/etcd-list" (get-in app [:spec :source :path]))
              (true? (get-in app [:spec :syncPolicy :automated :prune]))
              (true? (get-in app [:spec :syncPolicy :automated :allowEmpty]))
              (empty? (get-in app [:metadata :finalizers]))))
  (check "cleanup stage 1: still registered in the app-of-apps"
         (some #{"codex-drive-backup/etcd-list-application.yaml"} (:resources root)))
  (check "etcd-snapshot-store app is unchanged (3 resources, no Job)"
         (= ["namespace.yaml" "pvc.yaml" "deployment.yaml"]
            (:resources (yaml/parse-string (slurp "argoproj/etcd-snapshot-store/kustomization.yaml"))))))
(let [rv (json/parse-string (slurp "renovate.json") true)
      off (set (mapcat :matchFileNames (filter #(false? (:enabled %)) (:packageRules rv))))]
  (doseq [f ["argoproj/codex-drive-backup/etcd-verify-1-check.yaml" "argoproj/codex-drive-backup/etcd-list/job.yaml"]]
    (check (str "cleanup: renovate rule no longer lists removed " f) (not (contains? off f)))))

(println (if (zero? @failures) "ALL OK" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
