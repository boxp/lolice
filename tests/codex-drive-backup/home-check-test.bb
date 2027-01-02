#!/usr/bin/env bb
;; BOXP-1539 仕様 §7-7c（Obsidian Projects/codex-drive-backup/spec.md）の中身の検査。
;; 期待値は仕様の「台帳との照合」の表と、2 つの例の表から取る。台帳の道具は、python の os.lstat と hashlib で検算する。
;; 一時ディレクトリの本物のファイル・SQLite・Git で動かす（gcc・python3・git が要る。無ければ失敗にする）。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(def fails (atom 0))
(defn check [n ok & info] (println (if ok "ok  " "FAIL") n (if ok "" (pr-str info))) (when-not ok (swap! fails inc)))
(def scripts "argoproj/codex-drive-backup/scripts/")
(defn tmp [] (str (fs/create-temp-dir)))
(defn run [env & cmd] (try (let [r (apply p/shell {:out :string :err :string :continue true :extra-env env} cmd)] (assoc r :all (str (:out r) (:err r))))
                           (catch Exception e {:exit -1 :out "" :err "" :all (str e)})))
(defn sh [& cmd] (let [r (apply run {} cmd)] (assert (zero? (:exit r)) (:all r)) (:out r)))
(defn line? [r s] (boolean (some #{s} (str/split-lines (:out r)))))
(defn hex [bs] (apply str (map #(format "%02x" %) bs)))
(defn sha256 [bs] (hex (.digest (java.security.MessageDigest/getInstance "SHA-256") bs)))

;; --- 台帳の道具 home-manifest.c ---
(def bin (str (tmp) "/home-manifest"))
(def built (run {} "gcc" "-O2" "-Wall" "-Werror" "-pthread" "-o" bin (str scripts "home-manifest.c") "/usr/lib/x86_64-linux-gnu/libcrypto.so.3"))
(check "manifest: compiles without warnings" (zero? (:exit built)) (:all built))
(defn manifest [root out prev & {:as env}] (run (merge {"HOT_SEC" "0"} env) bin root out prev "4" "500" "50000"))
(defn read-man [f]
  (let [b (java.nio.ByteBuffer/wrap (fs/read-all-bytes f))]
    (assert (= "HOMEMAN1" (String. (java.util.Arrays/copyOfRange (.array b) 0 8))))
    (vec (for [i (range (.getLong b 8)) :let [o (int (+ 64 (* 64 i)))]]
           {:ino (.getLong b o) :size (.getLong b (+ o 8)) :mt (.getLong b (+ o 16)) :ct (.getLong b (+ o 24))
            :mode (.getInt b (+ o 32)) :uid (.getInt b (+ o 36)) :gid (.getInt b (+ o 40)) :fl (.getInt b (+ o 44))
            :h (hex (java.util.Arrays/copyOfRange (.array b) (+ o 48) (+ o 64)))}))))
(defn man-dbs [f] ; 記録の後ろにある SQLite の一覧
  (let [bs (fs/read-all-bytes f) n (.getLong (java.nio.ByteBuffer/wrap bs) 8)]
    (sort (remove str/blank? (str/split (String. (java.util.Arrays/copyOfRange bs (int (* 64 (inc n))) (alength bs)) "UTF-8") #"\u0000")))))
(def oracle "
import hashlib, os, stat, struct, sys
seen = {}
def add(p):
    s = os.lstat(p)
    if s.st_ino in seen: return
    if stat.S_ISREG(s.st_mode): c = open(p, 'rb').read()
    elif stat.S_ISLNK(s.st_mode): c = os.readlink(p)
    elif stat.S_ISDIR(s.st_mode): c = b''.join(n + b'\\0' + struct.pack('>Q', i) for n, i in sorted((e.name, e.inode()) for e in os.scandir(p)))
    else: c = None
    h = '0' * 32 if c is None else hashlib.sha256(c).hexdigest()[:32]
    seen[s.st_ino] = (s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns, s.st_mode, s.st_uid, s.st_gid, 0, h)
root = os.fsencode(sys.argv[1]); add(root)
for b, ds, fs in os.walk(root):
    for n in ds + fs: add(os.path.join(b, n))
for k in sorted(seen): print(*seen[k])
")
(defn tree []
  (let [d (tmp)]
    (sh "bash" "-c" (str "cd \"$0\" && mkdir -p a b/deep/deeper c && printf hello > a/x && : > a/empty && head -c 3000001 /dev/urandom > a/big"
                         " && truncate -s 2097152 a/hole && head -c 4096 /dev/urandom > a/page && ln a/x b/hard && ln -s ../a/x b/deep/link && ln -s /nowhere b/dangling"
                         " && printf 1 > 'b/日本語 の名前' && printf 2 > $'b/line\\nbreak' && printf 3 > $'b/bad\\xffname' && mkfifo c/fifo") d)
    d))
(let [d (tree) m (str (tmp) "/m") r (manifest d m "-")
      got (when (fs/exists? m) (mapv (fn [{:keys [ino size mt ct mode uid gid fl h]}] (str/join " " [ino size mt ct mode uid gid fl h])) (read-man m)))
      want (str/split-lines (sh "python3" "-c" oracle d))]
  (check "manifest: every inode, attribute and hash equals the python oracle" (and (zero? (:exit r)) (= want got)) (:all r) (remove (set got) want) (remove (set want) got))
  (check "manifest: hard links are read once, sorted by inode, no .part left"
         (and (= 17 (count got)) (not (fs/exists? (str m ".part")))) (count got))
  (check "manifest: no names in the file (there is no database here) or the log" (not (re-find #"deeper|dangling" (str (:all r) (some-> (when (fs/exists? m) (fs/read-all-bytes m)) (String. "ISO-8859-1"))))))
  ;; 前の台帳を渡すと、属性が同じ物は読み直さない。変えた物だけ読む。
  (sh "python3" "-c" "import os,sys;p=sys.argv[1];s=os.stat(p);open(p,'w').write('HELLO');os.utime(p,ns=(s.st_atime_ns,s.st_mtime_ns))" (str d "/a/x"))
  (let [m2 (str (tmp) "/m2") r2 (manifest d m2 m)]
    (check "manifest: with a previous ledger only the changed file is read again (same size and mtime, another ctime)"
           (and (re-find #" hashed=1 " (:out r2)) (re-find #" reused=7 " (:out r2))) (:all r2))
    (check "manifest: and the result is the same as reading everything"
           (= (str/split-lines (sh "python3" "-c" oracle d)) (mapv (fn [{:keys [ino size mt ct mode uid gid fl h]}] (str/join " " [ino size mt ct mode uid gid fl h])) (read-man m2)))))
  ;; 直前まで書かれていた物（既定 300 秒）は印 1 を付け、中身を比べない。
  (let [m3 (str (tmp) "/m3") r3 (manifest d m3 "-" "HOT_SEC" "300")]
    (check "manifest: files and directories changed in the last 300 s are marked, not hashed"
           (and (zero? (:exit r3)) (every? #(= [1 (apply str (repeat 32 "0"))] [(:fl %) (:h %)])
                                           (filter #(#{0x8000 0x4000} (bit-and 0xf000 (:mode %))) (read-man m3)))) (:all r3)))
  (if (= "root" (System/getProperty "user.name"))
    (println "skip unreadable (root)")
    (do (doseq [[what f] {"an unreadable file" "/a/page" "an unreadable empty file" "/a/empty"}]
          (fs/set-posix-file-permissions (str d f) "---------")
          (let [m4 (str (tmp) "/m4") r4 (manifest d m4 "-") ino (parse-long (str/trim (sh "python3" "-c" "import os,sys;print(os.lstat(sys.argv[1]).st_ino)" (str d f))))]
            (check (str "manifest: " what " is marked 2 and the tool fails")
                   (and (= 3 (:exit r4)) (= [2] (mapv :fl (filter #(= ino (:ino %)) (read-man m4)))) (re-find #" err=1 " (:out r4))) (:all r4)))
          (fs/set-posix-file-permissions (str d f) "rw-r--r--"))
        ;; 名前は見えるのに中へ届かない物。inode が壊れた時も同じ形になる。「消えた」に数えると見逃すので、印 2 を付けて残す。
        (let [inos (set (map parse-long (str/split-lines (sh "python3" "-c" "import os,sys;[print(e.inode()) for e in os.scandir(sys.argv[1])]" (str d "/b")))))
              _ (fs/set-posix-file-permissions (str d "/b") "r--r--r--")
              m5 (str (tmp) "/m5") r5 (manifest d m5 "-")
              got (filter #(inos (:ino %)) (read-man m5))]
          (fs/set-posix-file-permissions (str d "/b") "rwxr-xr-x")
          (check "manifest: entries that are listed but cannot be reached are marked 2, not dropped"
                 (and (= 3 (:exit r5)) (= inos (set (map :ino got)))
                      ;; a/x と同じ inode のハードリンクは、a の側から読めているので 0 のまま
                      (= (dec (count inos)) (count (filter #(= 2 (:fl %)) got)))) (:all r5) got)))))
;; 開けないフォルダは印 2 で残す。片方の名前からしか届かないハードリンクは、どちらの名前を先に見ても「読めた」方を残す
;; （1 スレッドなら後の名前のフォルダから見るので、z → m → a の順になる）。
(when (not= "root" (System/getProperty "user.name"))
  (let [d (tmp) m (str (tmp) "/m")
        _ (sh "bash" "-c" "cd \"$0\" && mkdir a m z closed && printf 1 > m/one && printf 2 > m/two && ln m/one a/one && ln m/two z/two && touch closed/in && chmod 600 a z && chmod 0 closed" d)
        r (run {"HOT_SEC" "0"} bin d m "-" "1" "500" "50000")
        ino (fn [f] (parse-long (str/trim (sh "python3" "-c" "import os,sys;print(os.lstat(sys.argv[1]).st_ino)" (str d "/" f)))))
        of (fn [f] (map (juxt :fl :h) (filter #(= (ino f) (:ino %)) (read-man m))))
        h (fn [text] (subs (sha256 (.getBytes text)) 0 32))
        got {:one (of "m/one") :two (of "m/two") :closed (map first (of "closed"))}]
    (sh "bash" "-c" "cd \"$0\" && chmod 700 a z closed" d)
    (check "manifest: a directory that cannot be opened is marked 2; a file reachable by another name keeps its hash"
           (and (= 3 (:exit r)) (= {:one [[0 (h "1")]] :two [[0 (h "2")]] :closed [2]} got)) (:all r) got)))

;; 途中で切れた続き: OUT.part を PREV に渡す。5 分ごと（ここでは 0.1 秒ごと）の保存で OUT.part が入れ替わっても、読んでいる前の台帳は壊れない。
(let [d (tmp) m (str (tmp) "/m") names (map #(format "%02d" %) (range 60))]
  (doseq [n names] (spit (str d "/" n) n))
  (manifest d (str m ".part") "-")
  (doseq [n (take-nth 2 names)] (spit (str d "/" n) (str n "x"))) ; 1 個おきに読み直しになる。毎秒 100 回に絞って 0.3 秒かける
  (let [r (run {"HOT_SEC" "0" "SAVE_SEC" "0"} bin d m (str m ".part") "1" "500" "100")]
    (check "manifest: continuing from OUT.part survives the periodic save of OUT.part" (and (zero? (:exit r)) (re-find #" hashed=30 .* reused=30 " (:out r)) (= 61 (count (read-man m))) (= ["m"] (map fs/file-name (fs/list-dir (fs/parent m))))) (:all r))))

;; 名前は見えるのに「無い」と返る物（壊れたフォルダの索引など）。動かない木（HOT_SEC=0）では読めない物、稼働中の木では歩く間に消えた物。
(let [d (tmp) lib (str (tmp) "/lib.so") c (str lib ".c") m (str (tmp) "/m")]
  (doseq [f ["stat" "open" "dir/x" "keep"]] (fs/create-dirs (fs/parent (str d "/" f))) (spit (str d "/" f) "1"))
  (spit c "#define _GNU_SOURCE\n#include <dlfcn.h>\n#include <errno.h>\n#include <string.h>\n#include <sys/stat.h>
int fstatat(int d, const char *p, struct stat *s, int f) { if (!strcmp(p, \"stat\")) return errno = ENOENT, -1; return ((int (*)(int, const char *, struct stat *, int))dlsym(RTLD_NEXT, \"fstatat\"))(d, p, s, f); }
int openat(int d, const char *p, int f, ...) { if (!strcmp(p, \"open\") || strstr(p, \"/dir\")) return errno = ENOENT, -1; if (!strcmp(p, \"eio.db\")) return errno = EIO, -1; return ((int (*)(int, const char *, int, ...))dlsym(RTLD_NEXT, \"openat\"))(d, p, f); }\n")
  (sh "gcc" "-shared" "-fPIC" "-o" lib c)
  (let [r (manifest d m "-" "LD_PRELOAD" lib) flags (when (fs/exists? m) (frequencies (map :fl (read-man m)))) r2 (manifest d (str m "2") "-" "LD_PRELOAD" lib "HOT_SEC" "1")]
    (check "manifest: listed but \"no such file\" in a tree that does not change -> marked 2" (and (= 3 (:exit r)) (= {0 2 2 3} flags) (re-find #" gone=0 err=3 " (:out r))) (:all r) flags)
    (check "manifest: the same in a live tree -> only counted" (and (zero? (:exit r2)) (re-find #" err=0 " (:out r2)) (re-find #" gone=[23] " (:out r2))) (:all r2)))
  ;; 前の台帳のハッシュを使い回すはずの物の先頭が読めない（装置の読み取り誤りの役）
  (let [d (tmp) m (str (tmp) "/m") _ (spit (str d "/eio.db") (apply str (repeat 512 "x"))) r (manifest d m "-") r2 (manifest d (str m "2") m "LD_PRELOAD" lib) of (fn [f] (map :fl (filter #(= 512 (:size %)) (read-man f))))]
    (check "manifest: a file whose hash would be reused but whose head cannot be read is marked 2" (and (zero? (:exit r)) (= [0] (of m)) (= 3 (:exit r2)) (= [2] (of (str m "2"))) (re-find #" reused=0 .* err=1 " (:out r2))) (:all r2))))

;; 台帳の末尾には、先頭が SQLite の印のファイルを、ROOT からの相対で並べる。全部は読まない物（前の台帳のハッシュを使い回す物・書かれている途中の物）も入れる。
(defn py [code & args] (apply sh "python3" "-c" code args))
(defn mkdb [f & [rows]] (fs/create-dirs (fs/parent f))
  (py "import sqlite3,sys\nc=sqlite3.connect(sys.argv[1]);c.execute('create table SECRET_t(a)');c.executemany('insert into SECRET_t values(?)',[('SECRET'+str(i)*50,) for i in range(int(sys.argv[2]))]);c.execute('create index SECRET_i on SECRET_t(a)');c.commit()" (str f) (str (or rows 2000))))
(let [d (tmp) m (str (tmp) "/m") m2 (str m "2") m3 (str m "3") want ["b/deep/日本語 の.sqlite" "b/hard" "top"]]
  (doseq [f ["b/deep/日本語 の.sqlite" "top"]] (mkdb (str d "/" f) 1))
  (sh "ln" (str d "/top") (str d "/b/hard")) ; 記録は 1 件、一覧には両方の名前
  (spit (str d "/b/not.db") (apply str (repeat 64 "not a database. "))) ; 名前だけ DB。大きさは 512 の倍数
  (spit (str d "/b/text") (str "SQLite format 3" (apply str (repeat 497 " ")))) (spit (str d "/b/short") "SQLite")
  (let [r (manifest d m "-") r2 (manifest d m2 m) r3 (manifest (str d "/") m3 "-" "HOT_SEC" "300")]
    (check "manifest: the ledger ends with the SQLite files, relative to ROOT" (and (zero? (:exit r)) (= want (man-dbs m)) (re-find #" files=5 .* db=3" (:out r))) (:all r) (man-dbs m))
    (check "manifest: databases whose hash is taken from the previous ledger are listed too" (and (re-find #" hashed=0 .* reused=5 " (:out r2)) (= want (man-dbs m2))) (:all r2) (man-dbs m2))
    (check "manifest: databases that are being written are listed too" (and (re-find #" hashed=0 .* hot=8 " (:out r3)) (= want (man-dbs m3))) (:all r3) (man-dbs m3))
    (check "manifest: no names in the log" (not (re-find #"sqlite|top" (str (:all r) (:all r2) (:all r3)))))))

;; --- 照合 home-compare.clj（仕様の表と例。台帳は作り物） ---
(def REG 0100644) (def DIR 040755) (def LNK 0120777)
(defn rec [ino & {:as m}] (merge {:ino ino :size 10 :mt 1 :ct 1 :mode REG :uid 1000 :gid 1000 :fl 0 :h ino} m))
(defn man [recs & [tail]]
  (let [f (str (tmp) "/x.man") tail (.getBytes (or tail "")) b (java.nio.ByteBuffer/allocate (+ (* 64 (inc (count recs))) (alength tail)))]
    (.put b (.getBytes "HOMEMAN1")) (.putLong b (count recs)) (.putLong b 1798765200000000000) (.position b 64)
    (doseq [{:keys [ino size mt ct mode uid gid fl h]} (sort-by :ino recs)]
      (.putLong b ino) (.putLong b size) (.putLong b mt) (.putLong b ct) (.putInt b mode) (.putInt b uid) (.putInt b gid) (.putInt b fl)
      (.putLong b 0) (.putLong b (if (pos? fl) 0 h)))
    (.put b tail)
    (fs/write-bytes f (.array b)) f))
(defn cmp [ledger restored & [sha]]
  (let [l (if (string? ledger) ledger (man ledger))]
    (run {} "bb" (str scripts "home-compare.clj") l (man restored) (or sha (sha256 (fs/read-all-bytes l))))))
(defn n [k & {:as m}] (map #(apply rec % (mapcat identity m)) k))
(defn code? [r exit code] (and (= exit (:exit r)) (some #(str/starts-with? % (str "HOME-MAN code=" code " ")) (str/split-lines (:out r)))))
(defn count? [r kind & kvs] (let [l (first (filter #(str/starts-with? % (str "HOME-MAN kind=" kind " ")) (str/split-lines (:out r))))
                                  got (into {} (map #(str/split % #"=") (rest (str/split (or l "") #" "))))]
                              (every? (fn [[k v]] (= (str v) (get got (name k)))) (partition 2 kvs))))

(let [r (cmp (n (range 1 101)) (concat (n (range 1 96)) (n (range 96 99) :ct 2 :h 9)))]
  (check "compare: same 95, changed 3, gone 2 -> done" (and (code? r 0 "done") (count? r "file" :ledger 100 :same 95 :changed 3 :gone 2 :broken 0 :unreadable 0 :added 0 :marked 0
                                                                                      :ledger_bytes 1000 :same_bytes 950)) (:all r)))
(let [r (cmp (man (n (range 1 101)) "a.db\u0000b/c.db\u0000") (n (range 1 101)))]
  (check "compare: the list of databases after the records is not compared" (and (code? r 0 "done") (count? r "file" :ledger 100 :same 100)) (:all r)))
(let [r (cmp (n (range 1 101)) (concat (n (range 1 90)) (n (range 90 101) :ct 2)))]
  (check "compare: same 89 of 100 -> few" (and (code? r 1 "few") (count? r "file" :same 89 :changed 11)) (:all r)))
(let [r (cmp (n (range 1 101)) (concat (n (range 1 91)) (n (range 91 101) :ct 2)))]
  (check "compare: exactly 90 of 100 is enough -> done" (and (code? r 0 "done") (count? r "file" :same 90 :changed 10)) (:all r)))
(let [big {:size 240} led (concat (n (range 1 96)) (n (range 96 97) :size 240) (n (range 97 101)))
      r (cmp led (map #(if (= 96 (:ino %)) (assoc % :mt 2 :ct 2) %) led))]
  (check "compare: 99% by count but 80% by size -> few" (and (some? big) (code? r 1 "few") (count? r "file" :same 99 :ledger_bytes 1230 :same_bytes 990)) (:all r)))
(let [led (cons (rec 1 :size 100000) (n (range 2 11))) r (cmp led (map #(if (< 8 (:ino %)) (assoc % :ct 2) %) led))]
  (check "compare: 80% by count but 99% by size -> few" (and (code? r 1 "few") (count? r "file" :same 8 :changed 2 :ledger_bytes 100090 :same_bytes 100070)) (:all r)))
(let [r (cmp (n (range 1 101)) (map #(case (long (:ino %)) 7 (assoc % :h 999) 8 (assoc % :fl 2) %) (n (range 1 101))))]
  (check "compare: broken 1 and unreadable 1 -> broken, both listed"
         (and (code? r 1 "broken") (count? r "file" :same 98 :broken 1 :unreadable 1)
              (line? r "HOME-BAD why=broken kind=file ino=7 size=10") (line? r "HOME-BAD why=unreadable kind=file ino=8 size=10")) (:all r)))
(let [r (cmp (concat (n (range 1 100)) [(rec 100 :fl 1)]) (concat (n (range 1 100)) [(rec 100 :fl 2)]))]
  (check "compare: marked in the ledger but unreadable now -> unreadable" (and (code? r 1 "unreadable") (count? r "file" :unreadable 1 :marked 0)) (:all r)))
(let [r (cmp (concat (n (range 1 100)) [(rec 100 :fl 1)]) (n (range 1 101)))]
  (check "compare: marked files are only counted" (and (code? r 0 "done") (count? r "file" :same 99 :marked 1)) (:all r)))
(let [led (concat (n (range 1 99)) [(rec 99 :mode DIR) (rec 100 :mode LNK)])
      r (cmp led (map #(if (= 99 (:ino %)) (assoc % :h 5) %) led))]
  (check "compare: a directory with the same attributes but another listing -> broken"
         (and (code? r 1 "broken") (count? r "dir" :broken 1 :same 0) (count? r "link" :same 1) (line? r "HOME-BAD why=broken kind=dir ino=99 size=10")) (:all r)))
(let [r (cmp (n (range 1 101)) [])]
  (check "compare: empty restored home -> few, nothing broken" (and (code? r 1 "few") (count? r "file" :same 0 :gone 100 :broken 0)) (:all r)))
(let [r (cmp (n (range 1 101)) (concat (n (range 1 101)) (n (range 200 205)) [(rec 300 :fl 2)]))]
  (check "compare: added files are counted; an unreadable added file fails" (and (code? r 1 "unreadable") (count? r "file" :same 100 :added 5 :unreadable 1)) (:all r)))
(doseq [[what f] {"size" #(assoc % :size 11) "mtime" #(assoc % :mt 2) "ctime" #(assoc % :ct 2) "mode" #(assoc % :mode 0100600) "uid" #(assoc % :uid 0) "gid" #(assoc % :gid 0)}]
  (let [r (cmp (n (range 1 101)) (map #(if (= 5 (:ino %)) (assoc (f %) :h 77) %) (n (range 1 101))))]
    (check (str "compare: another " what " -> changed, not compared") (and (code? r 0 "done") (count? r "file" :same 99 :changed 1 :broken 0)) (:all r))))
(let [r (cmp (n (range 1 301)) (map #(assoc % :h 0) (n (range 1 301))))]
  (check "compare: at most 100 bad lines" (and (code? r 1 "broken") (count? r "file" :broken 300) (= 100 (count (re-seq #"(?m)^HOME-BAD " (:out r))))) (:all r)))
(let [l (man (n (range 1 101))) r (cmp l (n (range 1 101)) (sha256 (.getBytes "x")))]
  (check "compare: ledger hash differs from the one kept outside -> manifest, nothing compared"
         (and (code? r 1 "manifest") (not (str/includes? (:out r) "kind="))) (:all r)))
(let [l (man (n (range 1 101)))]
  (fs/write-bytes l (java.util.Arrays/copyOf (fs/read-all-bytes l) 1000))
  (check "compare: truncated ledger -> manifest" (code? (cmp l (n (range 1 101))) 1 "manifest"))
  (check "compare: missing ledger -> manifest" (code? (run {} "bb" (str scripts "home-compare.clj") (str l "-none") (man []) "0") 1 "manifest")))

;; --- SQLite home-sqlite.py ---
(defn mkwal [f] (fs/create-dirs (fs/parent f)) ; 稼働中の写し: -wal に未取り込みの commit が残ったまま終わる
  (py "import sqlite3,sys,os\nc=sqlite3.connect(sys.argv[1]);c.execute('pragma journal_mode=wal');c.execute('create table t(a)');c.commit();c.execute('insert into t values(1)');c.commit();os._exit(0)" (str f)))
(defn crush [f] (py "import sys\nf=open(sys.argv[1],'r+b');f.seek(4096*20);f.write(b'\\0'*4096*10)" (str f)))
(defn behead [f] (py "import sys\nf=open(sys.argv[1],'r+b');f.write(b'\\0'*4096)" (str f)))
(defn sqlite [env home restored ledger] ; 2 つの一覧は、台帳の形のファイルの末尾で渡す
  (let [f #(man (n (range 1 4)) (apply str (map (fn [p] (str p "\u0000")) %)))] (run env "python3" "-I" (str scripts "home-sqlite.py") home (f restored) (f ledger))))
(let [d (tmp) a "SECRET a.db" b "w/SECRET.sqlite" c "w/late.db" at #(str d "/" %) id #(sha256 (.getBytes %))]
  (mkdb (at a)) (mkwal (at b))
  (let [r (sqlite {} d [a b] [a b])] (check "sqlite: all ok (a live -wal too), one line only" (and (zero? (:exit r)) (= "HOME-DBS code=done dbs=2 ledger=2 gone=0 ok=2 ng=0 known=0\n" (:out r))) (:all r)))
  (let [r (sqlite {} d [a b] [a "SECRET gone.db"])]
    (check "sqlite: a database that is gone since the ledger is only counted" (and (zero? (:exit r)) (= "HOME-DBS code=done dbs=2 ledger=2 gone=1 ok=2 ng=0 known=0\n" (:out r))) (:all r)))
  (let [r (sqlite {} d [a b] ["SECRET gone.db"])]
    (check "sqlite: none of the databases in the ledger is left -> no_db" (and (= 1 (:exit r)) (= "HOME-DBS code=no_db dbs=2 ledger=1 gone=1 ok=2 ng=0 known=0\n" (:out r))) (:all r)))
  (let [r (sqlite {} d [a "lost.db"] [a b])]
    (check "sqlite: found by the scan but not there any more -> ng" (and (= 1 (:exit r)) (line? r (str "HOME-DB p=" (id "lost.db") " size=-1 result=missing known=0")) (line? r "HOME-DBS code=ng dbs=3 ledger=2 gone=0 ok=2 ng=1 known=0")) (:all r)))
  (let [r (sqlite {} d [a b] [])] (check "sqlite: no list in the ledger -> no_db" (and (= 1 (:exit r)) (= "HOME-DBS code=no_db dbs=2 ledger=0 gone=0 ok=2 ng=0 known=0\n" (:out r))) (:all r)))
  (let [r (sqlite {} d [] [a b])] (check "sqlite: no database found on the restored side -> no_db" (and (= 1 (:exit r)) (= "HOME-DBS code=no_db dbs=2 ledger=2 gone=0 ok=2 ng=0 known=0\n" (:out r))) (:all r)))
  (mkdb (at c)) (crush (at c))
  (let [r (sqlite {} d [a b c] [a b])]
    (check "sqlite: zeroed pages in a database newer than the ledger -> not ok, listed by the sha256 of the path from the home"
           (and (= 1 (:exit r)) (line? r "HOME-DBS code=ng dbs=3 ledger=2 gone=0 ok=2 ng=1 known=0") (re-find (re-pattern (str "(?m)^HOME-DB p=" (id c) " size=" (fs/size (at c)) " result=(ng|SQLITE_[A-Z_]+) known=0$")) (:out r))) (:all r))
    (check "sqlite: no names or contents in the log" (not (str/includes? (:all r) "SECRET")) (:all r)))
  (fs/delete (at c)) (mkdb (at c)) (py "import sys\nf=open(sys.argv[1],'r+b');f.seek(4096*21-100);f.write(b'Z')" (at c))
  (let [r (sqlite {} d [a b c] [a b])] (check "sqlite: an index that disagrees with its table -> ng" (and (= 1 (:exit r)) (line? r (str "HOME-DB p=" (id c) " size=" (fs/size (at c)) " result=ng known=0"))) (:all r)))
  ;; 先頭が壊れて SQLite に見えない物は、戻した側の一覧に無い。台帳の一覧から見つける。
  (behead (at a))
  (let [bad (str "HOME-DB p=" (id a) " size=" (fs/size (at a)) " result=SQLITE_NOTADB known=") r (sqlite {} d [b] [a b]) k (sqlite {"KNOWN_NG" (str (id "x") "," (id a))} d [b] [a b])]
    (check "sqlite: a database that lost its header is found by the list in the ledger" (and (= 1 (:exit r)) (= (str bad "0\nHOME-DBS code=ng dbs=2 ledger=2 gone=0 ok=1 ng=1 known=0\n") (:out r))) (:all r))
    (check "sqlite: a database that already fails in production is listed, not counted" (and (zero? (:exit k)) (= (str bad "1\nHOME-DBS code=done dbs=2 ledger=2 gone=0 ok=1 ng=0 known=1\n") (:out k))) (:all k))))
(check "sqlite: no database at all -> no_db" (let [r (sqlite {} (tmp) [] [])] (and (= 1 (:exit r)) (= "HOME-DBS code=no_db dbs=0 ledger=0 gone=0 ok=0 ng=0 known=0\n" (:out r)))))

;; --- Git と票 home-use.clj ---
(def git-env {"GIT_AUTHOR_NAME" "t" "GIT_AUTHOR_EMAIL" "t@example.com" "GIT_COMMITTER_NAME" "t" "GIT_COMMITTER_EMAIL" "t@example.com" "GIT_CONFIG_GLOBAL" "/dev/null"})
(defn git [d & a] (let [r (apply run git-env "git" "-C" d a)] (assert (zero? (:exit r)) (:all r)) (str/trim (:out r))))
(defn repo [d] (fs/create-dirs d) (git d "init" "-q") (spit (str d "/SECRET.txt") "one\n") (git d "add" ".") (git d "commit" "-qm" "SECRET one")
  (spit (str d "/SECRET.txt") "two\n") (git d "commit" "-qam" "two") d)
(defn id [h d] (sha256 (.getBytes (subs (str d) (inc (count h)))))) ; 場所の sha256（home からの相対）
(defn use-check [what root] (run {} "bb" (str scripts "home-use.clj") what root))
(defn home [] (let [h (tmp)] {:h h :a (repo (str h "/ghq/github.com/boxp/SECRETrepo")) :m (let [m (str h "/.obsidian-git-mirror/repo.git")] (git (repo (str (tmp) "/SECRETvault")) "clone" "-q" "--bare" "." m) m)})) ; 写しは bare
(let [{:keys [h a]} (home)]
  (git a "worktree" "add" "-q" "-b" "x" (str a "=wt"))
  (let [r (use-check "repos" h)]
    (check "repos: 2 repositories and 1 worktree are readable" (and (zero? (:exit r)) (= "HOME-REPOS code=done repos=2 worktrees=1 ok=3 ng=0 known=0\n" (:out r))) (:all r)))
  (let [blob (git a "rev-parse" "HEAD~1:SECRET.txt")]
    (fs/delete (str a "/.git/objects/" (subs blob 0 2) "/" (subs blob 2)))
    (let [r (use-check "repos" h)]
      (check "repos: a missing old object -> ng why=fsck for the repository only"
             (and (= 1 (:exit r)) (line? r "HOME-REPOS code=ng repos=2 worktrees=1 ok=2 ng=1 known=0") (line? r (str "HOME-REPO p=" (id h a) " kind=repo why=fsck known=0"))) (:all r))
      (check "repos: no names in the log" (not (str/includes? (:all r) "SECRET")) (:all r)))))
(let [{:keys [h m]} (home)]
  (spit (str m "/HEAD") (str (apply str (repeat 40 "a")) "\n"))
  (let [r (use-check "repos" h)] (check "repos: HEAD cannot be resolved -> why=head" (and (= 1 (:exit r)) (line? r (str "HOME-REPO p=" (id h m) " kind=repo why=head known=0"))) (:all r))))
(let [{:keys [h a]} (home)]
  (git a "worktree" "add" "-q" "-b" "x" (str a "=wt"))
  (spit (str a "/.git/worktrees/" (fs/file-name (str a "=wt")) "/index") "broken")
  (let [r (use-check "repos" h)] (check "repos: a worktree with a broken index -> why=status" (and (= 1 (:exit r)) (line? r (str "HOME-REPO p=" (id h (str a "=wt")) " kind=worktree why=status known=0"))) (:all r))))
;; .git が無いフォルダも、vault の写しが無い時も、黙って飛ばさない。
(let [{:keys [h a m]} (home) none (str h "/ghq/github.com/nowhere/SECRETdir") bad (fn [d] (str "HOME-REPO p=" (id h d) " kind=none why=nogit known=0"))]
  (fs/create-dirs none) (spit (str none "/x.js") "1") (git a "worktree" "add" "-q" "-b" "x" (str a "=wt")) (fs/delete (str a "=wt/.git")) (fs/create-sym-link (str a "=wt/.git") "/nonexistent-1539")
  (let [r (use-check "repos" h)]
    (check "repos: folders without .git (or with a dangling link) are why=nogit" (and (= 1 (:exit r)) (line? r (bad none)) (line? r (bad (str a "=wt"))) (line? r "HOME-REPOS code=ng repos=2 worktrees=0 ok=2 ng=2 known=0")) (:all r)))
  (fs/delete-tree none) (fs/delete-tree (str a "=wt")) (fs/delete-tree m)
  (let [r (use-check "repos" h)] (check "repos: no mirror of the vault -> why=nogit" (and (= 1 (:exit r)) (= (str (bad m) "\nHOME-REPOS code=ng repos=1 worktrees=0 ok=1 ng=1 known=0\n") (:out r))) (:all r))))
;; 稼働中の home でも通らない物は、場所の sha256 を KNOWN_NG で渡す。それだけなら合格、ほかに 1 つでもあれば不合格。
(let [{:keys [h a m]} (home) wt (str a "=wt") p #(id h %) known (str (sha256 (.getBytes "elsewhere")) "," (p wt))
      chk (fn [] (run {"KNOWN_NG" known} "bb" (str scripts "home-use.clj") "repos" h))]
  (git a "worktree" "add" "-q" "-b" "x" wt)
  (spit (str wt "/.git") "gitdir: /nonexistent-1539/.git/worktrees/x\n")
  (let [r (chk)] (check "repos: a worktree whose repository no longer exists is why=outside; when listed in KNOWN_NG it does not fail"
                        (and (zero? (:exit r)) (= (str "HOME-REPO p=" (p wt) " kind=worktree why=outside known=1\nHOME-REPOS code=done repos=2 worktrees=1 ok=2 ng=0 known=1\n") (:out r))) (:all r)))
  (spit (str m "/HEAD") "broken")
  (let [r (chk)] (check "repos: one more problem outside KNOWN_NG -> ng" (and (= 1 (:exit r)) (line? r "HOME-REPOS code=ng repos=2 worktrees=1 ok=1 ng=1 known=1")) (:all r))))
;; 浅い clone に古い commit-graph が残ると、git fsck は索引の食い違いで失敗する。物はそろっているので通す。
(let [{:keys [h a]} (home)]
  (git a "commit-graph" "write" "--reachable")
  (let [old (git a "rev-parse" "HEAD~1") f (str a "/.git/objects/" (subs old 0 2) "/" (subs old 2))]
    (spit (str a "/.git/shallow") (str (git a "rev-parse" "HEAD") "\n")) (git a "reflog" "expire" "--expire=now" "--all") (fs/delete f))
  (check "repos: (the example is real: plain git fsck fails on the stale commit-graph)" (not (zero? (:exit (run git-env "git" "-C" a "fsck" "--connectivity-only")))))
  (let [r (use-check "repos" h)] (check "repos: only the commit-graph is stale -> ok" (and (zero? (:exit r)) (line? r "HOME-REPOS code=done repos=2 worktrees=0 ok=2 ng=0 known=0")) (:all r))))
;; 作業用の写しの本体が、調べる home の外にある（別の場所へ戻した時など）。健全でも、外を調べて合格にはしない。
(let [{:keys [h a]} (home) outside (str (tmp) "/moved") wt (str a "=wt")]
  (git a "worktree" "add" "-q" "-b" "x" wt)
  (fs/copy-tree a outside)
  (spit (str wt "/.git") (str "gitdir: " outside "/.git/worktrees/" (fs/file-name wt) "\n"))
  (let [r (use-check "repos" h)]
    (check "repos: a worktree whose repository is outside the home -> why=outside"
           (and (= 1 (:exit r)) (line? r (str "HOME-REPO p=" (id h wt) " kind=worktree why=outside known=0")) (line? r "HOME-REPOS code=ng repos=2 worktrees=1 ok=2 ng=1 known=0")) (:all r))))
;; .git そのものが、home の外の健全なリポジトリへのリンク
(let [{:keys [h a]} (home) outside (str (tmp) "/moved.git")]
  (fs/copy-tree (str a "/.git") outside) (fs/delete-tree (str a "/.git")) (fs/create-sym-link (str a "/.git") outside)
  (let [r (use-check "repos" h)]
    (check "repos: .git is a link to a repository outside the home -> why=outside"
           (and (= 1 (:exit r)) (= (str "HOME-REPO p=" (id h a) " kind=repo why=outside known=0\nHOME-REPOS code=ng repos=2 worktrees=0 ok=1 ng=1 known=0\n") (:out r))) (:all r))))
(let [{:keys [h]} (home) _ (fs/delete-tree (str h "/ghq")) r (use-check "repos" h)] (check "repos: nothing under ghq -> no_repo" (and (= 1 (:exit r)) (= "HOME-REPOS code=no_repo repos=1 worktrees=0 ok=1 ng=0 known=0\n" (:out r))) (:all r)))
(def tdir "/Documents/obsidian-headless/BOXP/Tickets/")
(defn ticket [h n id] (fs/create-dirs (str h tdir)) (spit (str h tdir "BOXP-" n ".md") (str "---\nid: " id "\ntype: task\n---\n\n# SECRET\n")))
(let [h (tmp)]
  (ticket h 1 "BOXP-1") (ticket h 22 "BOXP-22") (spit (str h tdir "SECRET.md") "x")
  (check "tickets: ids equal the file names" (let [r (use-check "tickets" h)] (and (zero? (:exit r)) (= "HOME-TICKETS code=done tickets=2 ng=0 known=0\n" (:out r)))))
  (ticket h 3 "BOXP-4") (spit (str h tdir "BOXP-5.md") "")
  (let [r (use-check "tickets" h)] (check "tickets: another id, or an empty file -> ng" (and (= 1 (:exit r)) (line? r "HOME-TICKETS code=ng tickets=4 ng=2 known=0") (not (str/includes? (:all r) "SECRET"))) (:all r))))
;; 稼働中の home でも読めない票は、場所の sha256 を KNOWN_NG で渡す（Git・SQLite と同じ決まり）。
(let [h (tmp) f #(str h tdir "BOXP-" % ".md") bad (fn [n known] (str "HOME-TICKET p=" (id h (f n)) " known=" known))
      chk #(run {"KNOWN_NG" (str (sha256 (.getBytes "elsewhere")) "," (id h (f 2)))} "bb" (str scripts "home-use.clj") "tickets" h)]
  (ticket h 1 "BOXP-1") (spit (f 2) "---た\nid: BOXP-2\n---\n\n# SECRET\n")
  (let [r (chk)] (check "tickets: a ticket that is already broken in production is listed, not counted"
                        (and (zero? (:exit r)) (= (str (bad 2 1) "\nHOME-TICKETS code=done tickets=2 ng=0 known=1\n") (:out r))) (:all r)))
  (ticket h 3 "BOXP-4")
  (let [r (chk)] (check "tickets: one more problem outside KNOWN_NG -> ng"
                        (and (= 1 (:exit r)) (line? r (bad 2 1)) (line? r (bad 3 0)) (line? r "HOME-TICKETS code=ng tickets=3 ng=1 known=1") (not (str/includes? (:all r) "SECRET"))) (:all r))))
(check "tickets: none -> no_ticket" (let [r (use-check "tickets" (tmp))] (and (= 1 (:exit r)) (= "HOME-TICKETS code=no_ticket tickets=0 ng=0 known=0\n" (:out r)))))

;; --- まとめ home-check.sh ---
(defn full-home []
  (let [{:keys [h]} (home)] (ticket h 1 "BOXP-1") (mkdb (str h "/.codex/SECRET.db")) (mkdb (str h "/.codex/live.db") 1) (sh "cp" "-r" "/usr/share/common-licenses" (str h "/files"))
    (let [l (str (tmp) "/home.man") r (manifest h l "-")] (assert (zero? (:exit r)) (:all r)) {:h h :l l})))
(defn whole [{:keys [h l]} & {:as env}]
  (run (merge {"HOME_ROOT" h "WORK" (tmp) "SCRIPTS" scripts "LEDGER" l "LEDGER_SHA256" (sha256 (fs/read-all-bytes l)) "THREADS" "4" "RATE_MB" "500" "RATE_IOPS" "50000"} env)
       "sh" (str scripts "home-check.sh")))
(when (zero? (:exit built))
  (let [x (full-home) r (whole x)]
    (check "whole: everything passes" (and (zero? (:exit r)) (line? r "HOME-CHECK code=done ng=") (code? r 0 "done")
                                           (line? r "HOME-DBS code=done dbs=2 ledger=2 gone=0 ok=2 ng=0 known=0") (line? r "HOME-REPOS code=done repos=2 worktrees=0 ok=2 ng=0 known=0") (line? r "HOME-TICKETS code=done tickets=1 ng=0 known=0")) (:all r))
    (check "whole: only HOME- lines, no names" (and (every? #(str/starts-with? % "HOME-") (str/split-lines (:all r))) (not (re-find #"SECRET|common-licenses|/tmp" (:all r)))) (:all r)))
  (let [{:keys [h l] :as x} (full-home)]
    (crush (str h "/.codex/SECRET.db"))
    (manifest h l "-")
    (let [r (whole x)] (check "whole: ledger done, one database ng -> ng=sqlite, the rest still runs"
                              (and (= 1 (:exit r)) (line? r "HOME-CHECK code=ng ng=sqlite") (code? r 1 "done") (line? r "HOME-TICKETS code=done tickets=1 ng=0 known=0")) (:all r))))
  (let [{:keys [h] :as x} (full-home)]
    (behead (str h "/.codex/live.db"))
    (let [r (whole x)] (check "whole: a database written after the ledger lost its header -> the ledger passes, ng=sqlite"
                              (and (code? r 1 "done") (count? r "file" :changed 1 :broken 0) (line? r "HOME-CHECK code=ng ng=sqlite")
                                   (line? r "HOME-DBS code=ng dbs=2 ledger=2 gone=0 ok=1 ng=1 known=0")) (:all r))))
  (when-not (= "root" (System/getProperty "user.name"))
    (let [{:keys [h] :as x} (full-home)]
      (fs/set-posix-file-permissions (str h "/files/BSD") "---------")
      (let [r (whole x)] (check "whole: an unreadable file -> ng=scan,ledger" (and (= 1 (:exit r)) (code? r 1 "unreadable") (line? r "HOME-CHECK code=ng ng=scan,ledger")) (:all r)))))
  (let [x (full-home) r (whole x "LEDGER_SHA256" "0")]
    (check "whole: wrong ledger hash -> ng=ledger, the use checks still run"
           (and (= 1 (:exit r)) (line? r "HOME-CHECK code=ng ng=ledger") (code? r 1 "manifest") (line? r "HOME-DBS code=done dbs=2 ledger=2 gone=0 ok=2 ng=0 known=0")) (:all r)))
  (let [x (full-home) b (java.nio.ByteBuffer/wrap (fs/read-all-bytes (:l x)))]
    (doseq [i (range (.getLong b 8)) :let [o (int (+ 64 (* 64 i)))] :when (= 0x8000 (bit-and 0xf000 (.getInt b (+ o 32))))] (.putLong b (+ o 48) 0))
    (fs/write-bytes (:l x) (.array b))
    (let [r (whole x)] (check "whole: other contents under the same attributes -> broken" (and (= 1 (:exit r)) (code? r 1 "broken") (line? r "HOME-CHECK code=ng ng=ledger")) (:all r)))))

(println (if (zero? @fails) "ALL OK" (str @fails " FAILED")))
(System/exit (if (zero? @fails) 0 1))
