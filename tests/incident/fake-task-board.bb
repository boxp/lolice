#!/usr/bin/env bb
;; BOXP-800 のテスト用: Task Board CLI（create / update / append-note）の最小の代役。一時 vault にだけ書く。
;; 本物（~/.claude/skills/obsidian-task-board/bin/task-board.bb）と同じ引数・同じ JSON の形（:id）を返す。
(require '[babashka.fs :as fs] '[clojure.string :as str] '[cheshire.core :as json])
(let [[cmd & args] *command-line-args*
      pos (atom []) opts (atom {})]
  (loop [[a & more] args]
    (when a
      (cond (= a "--json") (recur more)
            (str/starts-with? a "--") (do (swap! opts assoc (keyword (subs a 2)) (first more)) (recur (rest more)))
            :else (do (swap! pos conj a) (recur more)))))
  (let [{:keys [vault lane title assignee priority repo note source]} @opts
        dir (fs/path vault "Tickets") board (str (fs/path vault "Boards/Task Board.md"))]
    (when (System/getenv "FAKE_TASK_BOARD_FAIL") (binding [*out* *err*] (println "fake failure")) (System/exit 1))
    (case cmd
      "create" (let [n (inc (reduce max 0 (keep #(some->> (re-matches #"BOXP-(\d+)\.md" (fs/file-name %)) second parse-long) (fs/list-dir dir))))
                     id (str "BOXP-" n) status (str/lower-case (str/replace lane " " "-"))
                     summary (slurp (:summary-file @opts)) acceptance (some-> (:acceptance-file @opts) slurp)]
                 (spit (str (fs/path dir (str id ".md")))
                       (str "---\nid: " id "\ntype: task\nstatus: " status "\npriority: " priority "\nassignee: " assignee "\nrepo: " repo
                            "\n---\n\n# " id ": " title "\n\n## Summary\n\n" summary "\n\n## Acceptance Criteria\n\n" acceptance "\n\n## Notes\n\n"))
                 ;; 本物と同じ順（票 → カード）。その間で止められた場合の代役
                 (when (System/getenv "FAKE_TASK_BOARD_STOP_AFTER_TICKET") (System/exit 137))
                 (spit board (str/replace-first (slurp board) (str "## " lane "\n")
                                                (str "## " lane "\n\n- [ ] [[Tickets/" id "|" id ": " title "]] #ticket status::" status
                                                     " priority::" priority " assignee::" assignee "\n")))
                 (println (json/generate-string {:action "create" :id id :lane lane})))
      ;; 引数なしの update: カードが無ければ票の status のレーンに戻す（本物の cmd-update と同じ）
      "update" (let [id (first @pos) text (slurp (str (fs/path dir (str id ".md")))) b (slurp board)]
                 (when-not (str/includes? b (str "[[Tickets/" id "|"))
                   (let [lane ({"ready" "Ready" "blocked" "Blocked" "done" "Done" "in-progress" "In Progress" "backlog" "Backlog"}
                               (second (re-find #"(?m)^status: ?(.*)$" text)))]
                     (spit board (str/replace-first b (str "## " lane "\n")
                                                    (str "## " lane "\n\n- [ ] [[Tickets/" id "|" id ": "
                                                         (second (re-find (re-pattern (str "(?m)^# " id ": (.*)$")) text)) "]] #ticket status::"
                                                         (str/lower-case (str/replace lane " " "-")) "\n")))))
                 (println (json/generate-string {:action "update" :id id})))
      "append-note" (let [f (str (fs/path dir (str (first @pos) ".md")))]
                      (spit f (str (str/trimr (slurp f)) "\n- 2026-11-29 [" source "]: " (str/trim note) "\n"))
                      (println (json/generate-string {:action "append-note" :id (first @pos)})))
      (System/exit 2))))
