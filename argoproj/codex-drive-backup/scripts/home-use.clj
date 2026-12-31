#!/usr/bin/env bb
;; BOXP-1539（Obsidian Projects/codex-drive-backup/spec.md §7-7c 合格 6・7）: 戻した home の Git と票が、道具から読めるかを見る。
;; 使い方: bb home-use.clj repos <home> ／ bb home-use.clj tickets <home>
;; 読むだけ。ログに出すのは数・場所の sha256・決まった語だけ。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(defn sha256 [s] (apply str (map #(format "%02x" %) (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(defn finish [label code counts]
  (println (apply str label " code=" code (map (fn [[k v]] (str " " (name k) "=" v)) counts)))
  (System/exit (if (= code "done") 0 1)))

;; --- Git: ghq の下（<host>/<owner>/<repo>）と vault の写し。中へは降りない ---
(defn repo-dirs [home]
  (let [children (fn [d] (when (fs/directory? d) (filter #(fs/directory? % {:nofollow-links true}) (fs/list-dir d))))
        ghq (->> (children (fs/path home "ghq")) (mapcat children) (mapcat children))
        mirror (fs/path home ".obsidian-git-mirror")]
    (sort (map str (filter #(fs/exists? (fs/path % ".git")) (concat ghq [mirror] (children mirror)))))))

(defn git [out dir & args]
  (apply p/shell {:continue true :out out :err :discard
                  ;; 利用者の設定・鍵の確認・索引の書き直しをさせない
                  :extra-env {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_OPTIONAL_LOCKS" "0" "GIT_TERMINAL_PROMPT" "0" "GIT_NO_LAZY_FETCH" "1"}}
         "git" "-C" dir args))
(defn git-ok? [dir & args] (zero? (:exit (apply git :discard dir args))))

(defn outside?
  "本体（オブジェクトの置き場）が home の外にあるか。worktree の .git は絶対パスなので、戻した側でなく元の home を調べてしまうのを防ぐ。"
  [home dir]
  (let [{:keys [exit out]} (git :string dir "rev-parse" "--path-format=absolute" "--git-common-dir")]
    (and (zero? exit) (not (fs/starts-with? (fs/canonicalize (str/trim-newline out)) (fs/canonicalize home))))))

(defn repo-problem [home dir]
  (cond
    (outside? home dir) "outside"
    (not (git-ok? dir "rev-parse" "--verify" "-q" "HEAD^{commit}")) "head"
    ;; 作業用の写し（worktree）は .git がファイル。中身の置き場は本体と同じなので、索引と作業ツリーが読めるかを見る。
    (fs/regular-file? (fs/path dir ".git")) (when-not (git-ok? dir "status" "--porcelain" "--untracked-files=no") "status")
    ;; blob の中身は、台帳との照合（home-compare.clj）が .git の下の全ファイルをハッシュで比べている。ここは履歴がつながるかだけ。
    (not (git-ok? dir "fsck" "--connectivity-only" "--no-dangling" "--no-progress")) "fsck"))

(defn repos [home]
  (let [kind #(if (fs/regular-file? (fs/path % ".git")) "worktree" "repo")
        dirs (repo-dirs home)
        problems (doall (for [d dirs :let [why (repo-problem home d)] :when why]
                          (do (println (str "HOME-REPO p=" (sha256 d) " kind=" (kind d) " why=" why)) d)))
        n (frequencies (map kind dirs))]
    (finish "HOME-REPOS" (cond (empty? dirs) "no_repo" (seq problems) "ng" :else "done")
            [[:repos (get n "repo" 0)] [:worktrees (get n "worktree" 0)] [:ok (- (count dirs) (count problems))] [:ng (count problems)]])))

;; --- 票: 先頭の id がファイル名と同じか ---
(defn tickets [home]
  (let [dir (fs/path home "Documents/obsidian-headless/BOXP/Tickets")
        files (when (fs/directory? dir) (filter #(re-matches #"BOXP-\d+\.md" (fs/file-name %)) (fs/list-dir dir)))
        ok? (fn [f] (= (fs/strip-ext (fs/file-name f)) (second (re-find #"(?s)\A---\n(?:.*?\n)?id: *(\S+)\n" (slurp (str f))))))
        ng (count (remove ok? files))]
    (finish "HOME-TICKETS" (cond (empty? files) "no_ticket" (pos? ng) "ng" :else "done") [[:tickets (count files)] [:ng ng]])))

(let [[what home] *command-line-args*]
  (case what "repos" (repos home) "tickets" (tickets home)))
