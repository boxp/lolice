#!/usr/bin/env bb
;; BOXP-1149: 監視 cron の登録票照合 script の検査。期待値は (1) 仕様 Projects/task-board-monitor-reconcile/spec.md 3 章の例 E1-E18 と
;; (2) Lean モデル tests/hermes-agent/lean/Reconcile.lean が出した深さ 4 の全事象列の表 reconcile-steps.txt から取る（実装からは取らない）。
;; 一時ディレクトリの vault・runbook・状態置き場だけを使う。
(require '[babashka.fs :as fs] '[cheshire.core :as json] '[clojure.string :as str])
(load-file (str (fs/normalize (fs/path *file* "../../lib/temp.bb"))))

(def root (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(load-file (str (fs/path root "argoproj/hermes-agent/scripts/supervision-reconcile/supervision_reconcile.bb")))
(alias 'r 'supervision-reconcile)

(def failures (atom 0))
(defn check [ok msg & [detail]]
  (if ok (println "PASS" msg) (do (swap! failures inc) (println "FAIL" msg (pr-str detail)))))

(defn sandbox [runbook-text]
  (let [dir (str (test-temp/dir {:prefix "supervision-reconcile-test"}))
        vault (str (fs/path dir "vault"))]
    (fs/create-dirs (fs/path vault "Tickets"))
    (fs/create-dirs (fs/path vault "Boards"))
    (fs/create-dirs (fs/path vault "Projects/cron-deliveries/delivered-copies"))
    (spit (str (fs/path dir "runbook.md")) runbook-text)
    {"SUPERVISION_RECONCILE_VAULT" vault
     "SUPERVISION_RECONCILE_RUNBOOK" (str (fs/path dir "runbook.md"))
     "SUPERVISION_RECONCILE_STATE" (str (fs/path dir "state"))
     "SUPERVISION_RECONCILE_JOB" "410f33d091fc"}))

(defn board! [env cards]
  (spit (str (fs/path (env "SUPERVISION_RECONCILE_VAULT") "Boards/Task Board.md"))
        (str "# Task Board\n\n## Ready\n\n"
             (str/join (for [[id lane] cards :when (= lane "Ready")] (str "- [ ] [[Tickets/" id "|" id ": t]] #ticket\n")))
             "\n## Blocked\n\n"
             (str/join (for [[id lane] cards :when (= lane "Blocked")] (str "- [ ] [[Tickets/" id "|" id ": t]] #ticket\n"))))))

(defn ticket-path [env id] (str (fs/path (env "SUPERVISION_RECONCILE_VAULT") "Tickets" (str id ".md"))))
(defn ticket! [env id text] (spit (ticket-path env id) text))
(defn note! [env id line] (spit (ticket-path env id) (str line "\n") :append true))

(defn cmd [env & args] (binding [r/*env* env] (r/run-cmd (vec args))))
(defn collect [env] (cmd env "collect"))
(defn changed-ids [res] (mapv #(get % "id") (get-in res [:out "changed"])))
(defn ack-last [env & keep]
  (let [p (binding [r/*env* env] (r/read-json "pending.json"))]
    (apply cmd env "ack" "--run" (or (get p "run") "no-run") (when (seq keep) ["--keep" (str/join "," keep)]))))

;; ---- 仕様 3 章の例 ----------------------------------------------------------

(def runbook-text
  (str "# runbook\n\n## Waiting レーンの監視方針\n\n- 999 ここは登録ではない\n\n## 明示登録\n\n"
       "- 10 家経由の依頼・テスト\n- 11/12 二枚まとめて\n- BOXP-13 接頭辞つき\n- 2026-11-07 11:40 JST 単発の記録（日付）\n"
       "- 11:40 時刻だけの行\n- 14：全角の区切り\n\n## 次の節\n\n- 15 ここは別の節\n"))

(let [env (sandbox runbook-text)]
  (board! env [["BOXP-10" "Ready"] ["BOXP-11" "Blocked"]])
  (doseq [id ["BOXP-10" "BOXP-11" "BOXP-12" "BOXP-13" "BOXP-14"]] (ticket! env id (str "# " id "\n\n## Notes\n")))
  ;; E10: 登録行の読み方
  (check (= ["BOXP-10" "BOXP-11" "BOXP-12" "BOXP-13" "BOXP-14"] (r/registry-ids runbook-text))
         "E10 registry: only 明示登録 lines, dates/times are not ticket numbers" (r/registry-ids runbook-text))
  ;; E1
  (let [res (collect env)]
    (check (and (= 0 (:exit res)) (true? (get-in res [:out "baseline"])) (= [] (changed-ids res))
                (= 5 (get-in res [:out "registry_count"])) (= 0 (get-in res [:out "unverified" "count"])))
           "E1 first collect is a baseline without changes" (:out res))
    (check (= 0 (:exit (ack-last env))) "E1 baseline ack succeeds"))
  ;; E9
  (check (= [] (changed-ids (collect env))) "E9 unchanged tickets are not reported")
  (ack-last env)
  ;; E2
  (note! env "BOXP-10" "- 2026-12-08: 担当報告")
  (let [res (collect env) c (first (get-in res [:out "changed"]))]
    (check (and (= ["BOXP-10"] (changed-ids res)) (false? (get c "retry")) (= 1 (get c "attempts"))
                (some #(str/includes? % "担当報告") (get c "tail")))
           "E2 a changed ticket is reported once with its tail" c)
    ;; E3（ack しない＝cron が途中で止まった）
    (let [res3 (collect env) c3 (first (get-in res3 [:out "changed"]))]
      (check (and (= ["BOXP-10"] (changed-ids res3)) (true? (get c3 "retry")) (= 2 (get c3 "attempts"))
                  (= (get c "since") (get c3 "since")) (= 1 (get-in res3 [:out "streak"]))
                  (true? (get-in res3 [:out "previous_run_unacked"])))
             "E3 an unacked change is carried to the next collect as retry" (:out res3))
      ;; E5
      (let [stale (cmd env "ack" "--run" (get-in res [:out "run"]))]
        (check (and (= 2 (:exit stale)) (= ["BOXP-10"] (changed-ids (collect env))))
               "E5 an ack of an older run is refused and confirms nothing" (:out stale)))))
  ;; E4
  (check (= 0 (:exit (ack-last env))) "E4 ack of the latest run succeeds")
  (let [res (collect env)]
    (check (and (= [] (changed-ids res)) (= 0 (get-in res [:out "streak"]))) "E4 after ack nothing is reported, streak 0" (:out res)))
  (ack-last env)
  ;; E6
  (note! env "BOXP-11" "- 新しい報告")
  (fs/move (ticket-path env "BOXP-11") (str (ticket-path env "BOXP-11") ".away"))
  (let [res (collect env)]
    (check (and (= "partial" (get-in res [:out "status"])) (= ["BOXP-11"] (get-in res [:out "unverified" "ids"]))
                (= [] (changed-ids res)))
           "E6 an unreadable ticket stays unverified" (:out res))
    (let [a (ack-last env)]
      (check (= 1 (get-in a [:out "streak"])) "E6 ack with an unreadable ticket increases streak" (:out a))))
  (fs/move (str (ticket-path env "BOXP-11") ".away") (ticket-path env "BOXP-11"))
  (let [res (collect env)]
    (check (= ["BOXP-11"] (changed-ids res)) "E6 once readable again the change is reported" (:out res)))
  (ack-last env)
  ;; E8
  (note! env "BOXP-12" "- 処理しきれない")
  (collect env)
  (let [a (ack-last env "BOXP-12") res (collect env)]
    (check (and (= ["BOXP-12"] (get-in a [:out "kept"])) (= 0 (get-in a [:out "streak"]))
                (= ["BOXP-12"] (changed-ids res)) (true? (get (first (get-in res [:out "changed"])) "retry")))
           "E8 a kept ticket is carried and does not raise streak" [(:out a) (:out res)]))
  (ack-last env)
  ;; lane change only is a change too
  (board! env [["BOXP-10" "Blocked"] ["BOXP-11" "Blocked"]])
  (let [res (collect env)]
    (check (and (= ["BOXP-10"] (changed-ids res)) (= ["Blocked"] (get (first (get-in res [:out "changed"])) "lanes")))
           "a lane move alone is reported" (:out res)))
  (ack-last env)
  ;; E7
  (note! env "BOXP-13" "- x")
  (let [s1 (collect env) s2 (collect env) s3 (collect env) s4 (collect env)]
    (check (= [[0 false] [1 false] [2 true] [3 false]]
              (mapv #(vector (get-in % [:out "streak"]) (get-in % [:out "unverified_notice"])) [s1 s2 s3 s4]))
           "E7 unverified_notice only when streak reaches 2"
           (mapv #(select-keys (:out %) ["streak" "unverified_notice"]) [s1 s2 s3 s4]))
    (check (= ["BOXP-13"] (get-in s4 [:out "unverified" "ids"])) "E7 the unverified range names the ticket"))
  (check (and (r/notice-at? 10) (r/notice-at? 18) (not (r/notice-at? 9)) (not (r/notice-at? 11)))
         "E7 then every 8 runs (10, 18, …)")
  ;; previous_delivery（重複通知を避ける材料）
  (let [p (binding [r/*env* env] (r/read-json "pending.json"))]
    (spit (str (fs/path (env "SUPERVISION_RECONCILE_VAULT") "Projects/cron-deliveries/delivered-copies/cron-410f33d091fc-x.md"))
          (json/generate-string {"job_id" "410f33d091fc" "failure" false "text" "BOXP-13 を伝えました"
                                 "sent_at" (str/replace (str (.plusSeconds (java.time.Instant/parse (get p "collected_at")) 5)) #"Z$" "+00:00")}))
    (spit (str (fs/path (env "SUPERVISION_RECONCILE_VAULT") "Projects/cron-deliveries/delivered-copies/cron-aaaaaaaaaaaa-x.md"))
          (json/generate-string {"job_id" "aaaaaaaaaaaa" "text" "other job" "sent_at" "2099-01-01T00:00:00+00:00"})))
  (let [res (collect env)]
    (check (= ["BOXP-13 を伝えました"] (mapv #(get % "text") (get-in res [:out "previous_delivery"])))
           "a delivery of this job after the unacked collect is shown (other jobs are not)" (get-in res [:out "previous_delivery"])))
  ;; runbook が読めない
  (let [env2 (assoc env "SUPERVISION_RECONCILE_RUNBOOK" "/nonexistent/runbook.md")
        res (collect env2)]
    (check (and (= 1 (:exit res)) (= "failed" (get-in res [:out "status"]))) "a missing runbook fails the collect" (:out res))
    (check (= 2 (:exit (ack-last env2))) "a failed collect cannot be acked")
    (check (= ["BOXP-13"] (changed-ids (collect env))) "after a failed collect the change is still reported"))
  ;; lock
  (let [lock (str (fs/path (env "SUPERVISION_RECONCILE_STATE") "lock"))]
    (spit lock "")
    (check (= 3 (:exit (collect env))) "a second concurrent collect is refused")
    (fs/set-last-modified-time lock (java.nio.file.attribute.FileTime/fromMillis (- (System/currentTimeMillis) (* 31 60 1000))))
    (check (= 0 (:exit (collect env))) "a lock older than 30 minutes is taken over")
    (check (not (fs/exists? lock)) "the lock is released"))
  ;; usage
  (check (= 64 (:exit (cmd env "ack"))) "ack without --run is a usage error")
  (check (= 64 (:exit (cmd env "ack" "--run" "x" "--keep" "10"))) "--keep takes BOXP-N ids"))

;; ---- Lean モデルの表（深さ 4 の全事象列）-------------------------------------

(defn obs-collect [env res]
  (let [o (:out res)
        st (binding [r/*env* env] (r/read-json "state.json"))
        c (first (get o "changed"))
        b #(if % "1" "0")]
    (str "changed=" (b c) ",retry=" (b (get c "retry")) ",attempts=" (get-in st ["attempts" "BOXP-1"] 0)
         ",unreadable=" (b (seq (get o "unreadable"))) ",baseline=" (b (get o "baseline"))
         ",unverified=" (b (pos? (get-in o ["unverified" "count"]))) ",notice=" (b (get o "unverified_notice"))
         ",streak=" (get o "streak"))))

(defn obs-ack [env res]
  (str "ack=" (if (zero? (:exit res)) "ok" "refused") ",streak="
       (get (binding [r/*env* env] (r/read-json "state.json")) "streak" 0)))

(defn replay [events]
  (let [env (sandbox "## 明示登録\n- 1 モデルの票\n")
        version (atom 0)]
    (board! env [["BOXP-1" "Ready"]])
    (ticket! env "BOXP-1" "v0\n")
    (str/join ";"
              (for [e events]
                (case e
                  "edit" (do (ticket! env "BOXP-1" (str "v" (swap! version inc) "\n")) "edit")
                  "collect" (obs-collect env (collect env))
                  "collect-unreadable" (let [p (ticket-path env "BOXP-1")]
                                         (fs/move p (str p ".away"))
                                         (let [res (collect env)] (fs/move (str p ".away") p) (obs-collect env res)))
                  "ack" (obs-ack env (ack-last env))
                  "ack-stale" (obs-ack env (cmd env "ack" "--run" "stale-run"))
                  "ack-keep" (obs-ack env (ack-last env "BOXP-1")))))))

(let [lines (str/split-lines (slurp (str (fs/path root "tests/hermes-agent/reconcile-steps.txt"))))
      bad (atom [])]
  (doseq [line lines]
    (let [[events expected] (str/split line #"\|" 2)
          actual (replay (str/split events #" "))]
      (when (not= expected actual) (swap! bad conj [events expected actual]))))
  (check (and (= 1296 (count lines)) (empty? @bad))
         (str "implementation agrees with the Lean model on all " (count lines) " event sequences of depth 4")
         (take 3 @bad)))

;; ---- 規則 11（BOXP-1317）: runbook を全文でなく必要な部分だけ返す。例 E11-E18 ------------------

(def long-line (fn [head n] (let [p (str "- " head " ")] (str p (str/join (repeat (- n (count p)) "あ"))))))
(def rb-text
  (str "# 題\n\n前文\n\n## 明示登録\n- 10 家経由の依頼 A\n  - 最新：10 の続き\n  - BOXP-18 を参照\n    - その条件\n- 11/12 二枚まとめて\n- 最新常設Owner方針：再起動の再許可は不要\n  - 例外：BOXP-19 は止める\n"
       "- 縦の線は「1でよい」。447は継続\n`delegated` は検収から除外する。\n- 16本人UI失敗：黒い画面\n- 13 別の票\n- BOXP-17: delegated。最新Owner方針どおり\n登録されていないticketは自動検収しない。\n\n## 毎回の確認\n1. 時刻を見る\n\n## ロールバック\n戻し方\n"))

(defn runbook [env & ids] (apply cmd env "runbook" (when (seq ids) ["--ids" (str/join "," ids)])))
(defn lines-of [res id] (get-in res [:out "tickets" id "lines"]))
(defn registered? [res id] (get-in res [:out "tickets" id "registered"]))

(let [env (sandbox rb-text)
      none (runbook env)
      rules (get-in none [:out "rules"])]
  (check (and (= 0 (:exit none)) (= {} (get-in none [:out "tickets"]))
              (every? #(str/includes? rules %) ["# 題" "前文" "## 毎回の確認" "1. 時刻を見る" "## ロールバック" "戻し方"])
              (not-any? #(str/includes? rules %) ["家経由の依頼 A" "二枚まとめて" "別の票"])
              (not (fs/exists? (env "SUPERVISION_RECONCILE_STATE"))))
         "E11 rules are complete, registry lines stay out, nothing is written" (:out none))
  (let [res (runbook env "BOXP-10")]
    (check (and (= ["- 10 家経由の依頼 A" "  - 最新：10 の続き" "  - BOXP-18 を参照" "    - その条件"] (lines-of res "BOXP-10")) (true? (registered? res "BOXP-10")))
           "E12 a ticket's own line and its indented follow-up, verbatim" (:out res)))
  (let [res (runbook env "BOXP-12")]
    (check (and (= ["- 11/12 二枚まとめて"] (lines-of res "BOXP-12")) (true? (registered? res "BOXP-12"))) "E13 a shared line counts for each number" (:out res)))
  (let [res (runbook env "BOXP-16" "BOXP-99")]
    (check (and (= ["- 16本人UI失敗：黒い画面"] (lines-of res "BOXP-16")) (false? (registered? res "BOXP-16"))
                (= [] (lines-of res "BOXP-99")) (false? (registered? res "BOXP-99")))
           "E14 a loose line is shown but is not a registration; an absent ticket is explicit" (:out res)))
  (let [res (runbook env "BOXP-17")]
    (check (and (= ["- BOXP-17: delegated。最新Owner方針どおり"] (lines-of res "BOXP-17")) (true? (registered? res "BOXP-17")))
           "E14b the older `- BOXP-N:` form is a registration" (:out res)))
  (check (= ["- 最新常設Owner方針：再起動の再許可は不要" "  - 例外：BOXP-19 は止める" "`delegated` は検収から除外する。" "登録されていないticketは自動検収しない。"]
            (get-in none [:out "standing"]) (get-in (runbook env "BOXP-13") [:out "standing"]))
         "E15/E15b standing policy lines, plain sentences and their exceptions always come out" (get-in none [:out "standing"]))
  (let [line "- 縦の線は「1でよい」。447は継続" res (runbook env "BOXP-447" "BOXP-44")
        n (inc (.indexOf (str/split-lines rb-text) line))]
    (check (and (= [{"line" n "head" line}] (get-in none [:out "unlinked"]))
                (= [line] (lines-of res "BOXP-447")) (false? (registered? res "BOXP-447")) (= [] (lines-of res "BOXP-44")))
           "E15c a bullet tied to no ticket is listed with its line number" (:out none)))
  (check (= ["  - BOXP-18 を参照" "    - その条件"] (lines-of (runbook env "BOXP-18") "BOXP-18")) "E15d a nested condition follows the ticket named above it")
  (let [section (->> (str/split-lines rb-text) (drop-while #(not= "## 明示登録" %)) rest (take-while #(not (str/starts-with? % "## "))) (remove str/blank?))
        seen (into (set (concat (get-in none [:out "standing"]) (map #(get % "head") (get-in none [:out "unlinked"]))))
                   (mapcat #(lines-of (runbook env (str "BOXP-" %)) (str "BOXP-" %)) (range 10 20)))]
    (check (empty? (remove seen section)) "E15e no registry line disappears silently" (remove seen section)))
  (check (= 64 (:exit (cmd env "runbook" "--ids" "10")) (:exit (cmd env "runbook" "x"))) "E18 bad arguments are a usage error"))

(let [env (sandbox (str "## 明示登録\n" (str/join "\n" (repeat 3 (long-line "20 長い" 3000))) "\n- 21 短い\n"))
      two (runbook env "BOXP-20" "BOXP-21") one (runbook env "BOXP-20")]
  (check (and (= 1 (count (lines-of two "BOXP-20"))) (= 2 (get-in two [:out "tickets" "BOXP-20" "omitted_lines"]))
              (= ["- 21 短い"] (lines-of two "BOXP-21")) (= 3 (count (lines-of one "BOXP-20"))) (= 0 (get-in one [:out "tickets" "BOXP-20" "omitted_lines"])))
         "E16 a long history is cut at line ends with a count; asking for that ticket alone gives all"))

(let [ids (map #(str "BOXP-" %) (range 30 40))
      env (sandbox (str "## 明示登録\n" (str/join "\n" (map #(long-line (str % " 長い") 3900) (range 30 40))) "\n"))
      res (apply runbook env ids)
      shown (keys (get-in res [:out "tickets"])) left (get-in res [:out "not_shown"])]
  (check (and (seq left) (seq shown) (= (sort ids) (sort (concat shown left)))
              (<= (reduce + (map count (mapcat #(lines-of res %) shown))) 30000))
         "E17 tickets over the total budget are named, not dropped" left))

(check (let [res (runbook (sandbox "# no registry\n") "BOXP-1")] (and (= 1 (:exit res)) (= "failed" (get-in res [:out "status"]))))
       "E18 a runbook without the registry section fails")

(when (pos? @failures) (println @failures "failure(s)") (System/exit 1))
(println "all passed")
