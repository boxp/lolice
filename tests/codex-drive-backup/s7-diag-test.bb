#!/usr/bin/env bb
;; BOXP-1173 仕様 §6-4f-2・§6-4f-3（Obsidian Projects/codex-drive-backup/spec.md）の追加診断。期待値は仕様の表から。
;; スクリプトは一時ディレクトリの本物の SQLite で動かす（python3 が要る。無ければ失敗にする）。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(load-file (str (fs/normalize (fs/path *file* "../../lib/temp.bb"))))
(def fails (atom 0))
(defn check [n ok & info] (println (if ok "ok  " "FAIL") n (if ok "" (pr-str info))) (when-not ok (swap! fails inc)))
(def base "argoproj/codex-drive-backup/")
(defn run [cmd env] (let [r @(p/process cmd {:extra-env env :out :string :err :string})] (assoc r :all (str (:out r) (:err r)))))
(defn tmp [] (str (test-temp/dir)))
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

;; マニフェストは §6-4g で外した（確認は s7-checks-test.bb）。
(println (if (zero? @fails) "ALL OK" (str @fails " FAILED")))
(System/exit (if (zero? @fails) 0 1))
