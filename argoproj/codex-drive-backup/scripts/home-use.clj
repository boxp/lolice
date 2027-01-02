#!/usr/bin/env bb
;; BOXP-1539（Obsidian Projects/codex-drive-backup/spec.md §7-7c 合格 6・7）: 戻した home の Git と票が、道具から読めるかを見る。
;; 使い方: bb home-use.clj repos <home> ／ bb home-use.clj tickets <home>
;; 読むだけ。ログに出すのは数・場所（home からの相対）の sha256・決まった語だけ。
;; 環境変数 KNOWN_NG: 稼働中の home でも通らない物の、場所の sha256（, 区切り）。known=1 で出し、ng に数えない。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(defn sha256 [s] (apply str (map #(format "%02x" %) (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

;; 稼働中の home でも通らない物か
(def known? (set (str/split (or (System/getenv "KNOWN_NG") "") #",")))

(defn finish [label code counts]
  (println (apply str label " code=" code (map (fn [[k v]] (str " " (name k) "=" v)) counts)))
  (System/exit (if (= code "done") 0 1)))

;; --- Git: ghq の下（<host>/<owner>/<repo>）の全部と、vault の写し（bare）。中へは降りない ---
(defn checkouts [home]
  (let [children (fn [d] (when (fs/directory? d) (filter #(fs/directory? % {:nofollow-links true}) (fs/list-dir d))))]
    (sort (map str (->> (children (fs/path home "ghq")) (mapcat children) (mapcat children))))))

(defn kind [dir]
  (let [git (fs/path dir ".git")]
    (cond (fs/regular-file? git) "worktree" (or (fs/exists? git) (fs/exists? (fs/path dir "HEAD"))) "repo" :else "none")))

(defn git-ok? [dir & args]
  (zero? (:exit (apply p/shell {:continue true :out :discard :err :discard
                                ;; 利用者の設定・鍵の確認・索引の書き直しをさせない
                                :extra-env {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_OPTIONAL_LOCKS" "0" "GIT_TERMINAL_PROMPT" "0" "GIT_NO_LAZY_FETCH" "1"}}
                       "git" "-C" dir args))))

(defn outside?
  "worktree の本体や .git のリンク先が home の外にあるか（もう無い時も）。どちらも絶対パスなので、戻した側でなく元の home を調べてしまうのを防ぐ。"
  [home dir]
  (let [git (fs/path dir ".git")]
    (when-let [to (if (fs/regular-file? git) (second (re-find #"\Agitdir: ([^\n]+)" (slurp (str git)))) git)]
      (not (fs/starts-with? (fs/canonicalize (.resolve (fs/path dir) to)) (fs/canonicalize home))))))

(defn repo-problem [home dir]
  (cond
    (= "none" (kind dir)) "nogit"
    (outside? home dir) "outside"
    (not (git-ok? dir "rev-parse" "--verify" "-q" "HEAD^{commit}")) "head"
    ;; 作業用の写し（worktree）は .git がファイル。中身の置き場は本体と同じなので、索引と作業ツリーが読めるかを見る。
    (= "worktree" (kind dir)) (when-not (git-ok? dir "status" "--porcelain" "--untracked-files=no") "status")
    ;; blob の中身は、台帳との照合（home-compare.clj）が .git の下の全ファイルをハッシュで比べている。ここは履歴がつながるかだけ。
    ;; commit-graph は作り直せる索引なので見ない（浅い clone に古い物が残ると、物がそろっていても失敗する）。
    (not (git-ok? dir "-c" "core.commitGraph=false" "fsck" "--connectivity-only" "--no-dangling" "--no-progress")) "fsck"))

(defn repos [home]
  (let [ghq (checkouts home)
        dirs (concat ghq [(str (fs/path home ".obsidian-git-mirror/repo.git"))])
        problems (doall (for [d dirs :let [why (repo-problem home d) id (sha256 (str (fs/relativize home d))) known (contains? known? id)] :when why]
                          (do (println (str "HOME-REPO p=" id " kind=" (kind d) " why=" why " known=" (if known 1 0))) known)))
        n (frequencies (map kind dirs)) known (count (filter true? problems)) ng (- (count problems) known)]
    (finish "HOME-REPOS" (cond (empty? ghq) "no_repo" (pos? ng) "ng" :else "done")
            [[:repos (get n "repo" 0)] [:worktrees (get n "worktree" 0)] [:ok (- (count dirs) (count problems))] [:ng ng] [:known known]])))

;; --- 票: 先頭の id がファイル名と同じか ---
(defn tickets [home]
  (let [dir (fs/path home "Documents/obsidian-headless/BOXP/Tickets")
        files (when (fs/directory? dir) (filter #(re-matches #"BOXP-\d+\.md" (fs/file-name %)) (fs/list-dir dir)))
        ok? (fn [f] (= (fs/strip-ext (fs/file-name f)) (second (re-find #"(?s)\A---\n(?:.*?\n)?id: *(\S+)\n" (slurp (str f))))))
        problems (sort (map #(sha256 (str (fs/relativize home %))) (remove ok? files)))
        known (count (filter known? problems)) ng (- (count problems) known)]
    (doseq [id problems] (println (str "HOME-TICKET p=" id " known=" (if (known? id) 1 0))))
    (finish "HOME-TICKETS" (cond (empty? files) "no_ticket" (pos? ng) "ng" :else "done") [[:tickets (count files)] [:ng ng] [:known known]])))

(let [[what home] *command-line-args*]
  (case what "repos" (repos home) "tickets" (tickets home)))
