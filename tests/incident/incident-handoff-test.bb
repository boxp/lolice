#!/usr/bin/env bb
;; BOXP-800: 対応票への引継ぎ（incident.bb handoff）。
;; 期待値は (1) Lean モデル tests/incident/lean/Handoff.lean が出した 1 手の表 handoff-steps.txt と
;; (2) 仕様 Obsidian Projects/lolice-incident-recovery/spec.md 11.3 の例の表 から書いたもの。
;; 一時 vault だけを使い、本物の vault・Task Board・クラスタには触れない。
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[clojure.string :as str]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json])
(load-file (str (fs/normalize (fs/path *file* "../../lib/temp.bb"))))

(def root (-> *file* fs/parent fs/parent fs/parent))
(def cli (str (fs/path root "scripts/incident/incident.bb")))
(def watch (str (fs/path root "scripts/incident/incident_watch.bb")))
(def fake-tb (str (fs/path root "tests/incident/fake-task-board.bb")))
(def stuck-cli (str (fs/path root "tests/incident/fake-stuck-cli.bb")))
(def steps (str (fs/path root "tests/incident/handoff-steps.txt")))

;; CLI を library として読む（main は走らない）。
(load-file cli)

(def inc-board
  "---\n\nkanban-plugin: board\n\n---\n\n## Incident Board\n\n## Reported\n\n\n\n## Triage\n\n\n\n## Mitigating\n\n\n\n## Monitoring\n\n\n\n## Follow-up\n\n\n\n## Resolved\n\n\n\n")
(def task-board "---\n\nkanban-plugin: board\n\n---\n\n## Draft\n\n## Backlog\n\n## Ready\n\n## In Progress\n\n## Blocked\n\n## Done\n\n")

(defn vault []
  (let [v (str (test-temp/dir))]
    (fs/create-dirs (fs/path v "Incidents/Tickets"))
    (fs/create-dirs (fs/path v "Tickets"))
    (fs/create-dirs (fs/path v "Boards"))
    (spit (str (fs/path v "Incidents/Incident Board.md")) inc-board)
    (spit (str (fs/path v "Boards/Task Board.md")) task-board)
    v))

(defn tpath [v id] (str (fs/path v "Tickets" (str id ".md"))))
(defn ipath [v id] (str (fs/path v (if (str/starts-with? id "SYN-") "Incidents/Synthetic" "Incidents/Tickets") (str id ".md"))))
(defn tb [v] (slurp (str (fs/path v "Boards/Task Board.md"))))

(defn put-ticket!
  "票を直接置く（テストの前提づくり）。lane は Task Board のレーン名。"
  [v id lane body & {:keys [assignee] :or {assignee "claude-opus"}}]
  (spit (tpath v id) (str "---\nid: " id "\ntype: task\nstatus: " (str/lower-case (str/replace lane " " "-")) "\nassignee: " assignee
                          "\n---\n\n# " id ": 票\n\n## Summary\n\n" body "\n\n## Notes\n\n"))
  (let [b (str (fs/path v "Boards/Task Board.md"))]
    (spit b (str/replace-first (slurp b) (str "## " lane "\n") (str "## " lane "\n\n- [ ] [[Tickets/" id "|" id ": 票]] #ticket assignee::" assignee "\n")))))

(defn move-ticket! [v id lane]
  (let [b (str (fs/path v "Boards/Task Board.md"))
        line (some #(when (str/includes? % (str "[[Tickets/" id "|")) %) (str/split-lines (slurp b)))
        text (str/replace (slurp b) (str "\n" line "\n") "\n")]
    (spit b (str/replace-first text (str "## " lane "\n") (str "## " lane "\n\n" line "\n")))))

(defn lane-of [v id]
  (loop [[l & more] (str/split-lines (tb v)) lane nil]
    (cond (nil? l) nil
          (str/starts-with? l "## ") (recur more (subs l 3))
          (str/includes? l (str "[[Tickets/" id "|")) lane
          :else (recur more lane))))

(defn fmv [v id k] (second (re-find (re-pattern (str "(?m)^" k ": ?(.*)$")) (slurp (ipath v id)))))
(defn set-fm! [v id k val]
  (spit (ipath v id) (str/replace-first (slurp (ipath v id)) (re-pattern (str "(?m)^" k ":.*$")) (str k ": " val))))

(defn marked? [v tid iid] (boolean (re-find (re-pattern (str "(?m)^\\s*incident-response-of:: " iid "\\s*$")) (slurp (tpath v tid)))))

(defn open-inc!
  "記録を 1 件作る（CLI の open）。evidence にリンクを入れられる。"
  [v evidence & {:as more}]
  (open! v (merge {:service "kohako-home" :title "家の返答が止まった" :evidence evidence :quiet true :force true} more)))

;; ---- Task Board CLI の代役（in-process）。本物と同じ引数を受け、一時 vault に書く ----

(def created (atom []))
(defn fake-create! [v {:keys [title lane assignee summary] :as m}]
  (let [n (inc (reduce max 0 (keep #(some->> (re-matches #"BOXP-(\d+)\.md" (fs/file-name %)) second parse-long) (fs/list-dir (fs/path v "Tickets")))))
        id (str "BOXP-" n)]
    (put-ticket! v id lane summary :assignee assignee)
    (swap! created conj (assoc m :id id))
    id))
(defn fake-note! [v id note]
  (spit (tpath v id) (str (str/trimr (slurp (tpath v id))) "\n- 2026-11-29 [incident-handoff]: " (str/trim note) "\n")))

(defn drop-card! [v id]
  (let [b (str (fs/path v "Boards/Task Board.md"))]
    (spit b (str/join "\n" (concat (remove #(str/includes? % (str "[[Tickets/" id "|")) (str/split-lines (slurp b))) [""])))))
(defn file-status [v id] (second (re-find #"(?m)^status: ?(.*)$" (slurp (tpath v id)))))
(def restored (atom []))
(defn fake-card!
  "本物の update（引数なし）と同じ: カードが無ければ票の status のレーンに戻す。"
  [v id]
  (swap! restored conj id)
  (when-not (lane-of v id)
    (let [b (str (fs/path v "Boards/Task Board.md")) lane ({"ready" "Ready" "blocked" "Blocked" "done" "Done" "in-progress" "In Progress"} (file-status v id))]
      (spit b (str/replace-first (slurp b) (str "## " lane "\n") (str "## " lane "\n\n- [ ] [[Tickets/" id "|" id ": 票]] #ticket\n"))))))

(defn pass!
  "巡回 1 回（in-process）。crash? なら票を書いた直後に止まる（記録に書く関数が例外）。
  card-crash? なら起票の途中（票のファイルの後、カードの前）で止まる。"
  [v & {:keys [crash? card-crash? opts]}]
  (reset! created []) (reset! restored [])
  (with-redefs [ticket-create! (if card-crash?
                                 (fn [v m] (let [id (fake-create! v m)] (drop-card! v id) (throw (ex-info "起票の途中で停止" {}))))
                                 fake-create!)
                ticket-note! fake-note! ticket-card! fake-card!]
    (if crash?
      (with-redefs [handoff-record! (fn [& _] (throw (ex-info "票の直後に停止" {})))]
        (handoff-pass! v (merge {:state-dir (str (fs/path v "state"))} opts)))
      (handoff-pass! v (merge {:state-dir (str (fs/path v "state"))} opts)))))

;; ---- (1) Lean モデルとの照合: 到達できる状態 × 巡回（通常・票の直後に停止）の全件 ----

(def lane-name {\L "Ready" \B "Blocked" \D "Done"})
(def lane-char {"Ready" \L "Blocked" \B "Done" \D})

(defn decode [s] (into {} (map #(let [[k v] (str/split % #"=" 2)] [k (or v "")]) (str/split s #";"))))

(defn build!
  "モデルの状態を一時 vault に組み立てる。BOXP-1 = 既存の票（pre。無いときは無関係の票）、BOXP-2.. = 巡回が起票した票。"
  [enc]
  (let [{:strs [c pre made link ack nocard]} (decode enc) v (vault)
        pre? (not= pre "-")
        id (open-inc! v (if pre? "検知。[[Tickets/BOXP-1|BOXP-1]] で調査中" "検知。相互リンクなし"))]
    (if pre?
      (put-ticket! v "BOXP-1" (lane-name (first pre))
                   (str "調査 [[Incidents/Tickets/" id "|" id "]]" (when (= \1 (second pre)) (str "\n\nincident-response-of:: " id))))
      (put-ticket! v "BOXP-1" "Ready" "無関係の票"))
    (doseq [[i ch] (map-indexed vector made)]
      (put-ticket! v (str "BOXP-" (+ 2 i)) (lane-name ch) (str "incident-response-of:: " id "\n\n対応")))
    (when (= nocard "1") (drop-card! v (str "BOXP-" (inc (count made)))))
    (when (not= link "-") (set-fm! v id "response_ticket" (str "BOXP-" (inc (parse-long link)))))
    (when (= ack "1") (set-fm! v id "acknowledged" "2026-11-29T01:00:00Z"))
    (when (= c "1") (set-fm! v id "closed" "2026-11-29T02:00:00Z"))
    [v id]))

(defn observe [v id pre?]
  (let [made-ids (->> (fs/list-dir (fs/path v "Tickets"))
                      (keep #(some->> (re-matches #"BOXP-(\d+)\.md" (fs/file-name %)) second parse-long))
                      (filter #(> % 1)) sort)
        link (fmv v id "response_ticket")]
    (when-not pre? (assert (not (marked? v "BOXP-1" id)) "無関係の票に印が付いた"))
    (doseq [n made-ids] (assert (marked? v (str "BOXP-" n) id) "起票した票に印が無い"))
    (str "c=" (if (str/blank? (fmv v id "closed")) 0 1)
         ";pre=" (if pre? (str (lane-char (lane-of v "BOXP-1")) (if (marked? v "BOXP-1" id) 1 0)) "-")
         ;; カードの無い票のレーンは票の status（モデルでは起票したときの L のまま）
         ";made=" (apply str (map #(lane-char (or (lane-of v (str "BOXP-" %)) ({"ready" "Ready"} (file-status v (str "BOXP-" %))))) made-ids))
         ";link=" (if (str/blank? link) "-" (dec (parse-long (subs link 5))))
         ";ack=" (if (str/blank? (fmv v id "acknowledged")) 0 1)
         ";nocard=" (let [missing (remove #(lane-of v (str "BOXP-" %)) made-ids)]
                      (assert (or (empty? missing) (= missing [(last made-ids)])) "最後の票以外のカードが無い")
                      (if (seq missing) 1 0)))))

(deftest model-conformance
  (let [lines (remove str/blank? (str/split-lines (slurp steps)))]
    (is (>= (count lines) 600) "照合の表が短すぎる（Lean から作り直す）")
    (doseq [line lines :let [[before ev after] (str/split line #"\|")]]
      (let [[v id] (build! before) pre? (not= "-" ((decode before) "pre"))]
        (is (= before (observe v id pre?)) (str "組み立てが状態と合わない: " before))
        ;; cardcrash: 起票する回は起票の途中で止まり、起票しない回は crash と同じ（モデルの passCardCrash）
        (pass! v :crash? (#{"crash" "cardcrash"} ev) :card-crash? (= ev "cardcrash"))
        (is (= after (observe v id pre?)) (str before " --" ev "-->"))
        (fs/delete-tree v)))))

;; ---- (2) 仕様 11.3 の例 ----

(deftest restore-missing-card
  (testing "仕様 11.2 の 9: 起票の途中で止められ、票だけあってカードが無い → 次の巡回がカードを戻す。票は増えない"
    (let [v (vault) id (open-inc! v "検知")
          r1 (pass! v :card-crash? true)]
      (is (= "error" (:state (first (:incidents r1)))))
      (is (marked? v "BOXP-1" id)) (is (nil? (lane-of v "BOXP-1")) "前提: 票だけあってカードが無い")
      (let [r (pass! v)]
        (is (empty? @created) "票は増えない")
        (is (= ["BOXP-1"] @restored))
        (is (= "Ready" (lane-of v "BOXP-1")) "カードが票の status のレーンに戻る（runner が拾える）")
        (is (= "BOXP-1" (fmv v id "response_ticket")))
        (is (= {:state "active" :action "card_restored"} (select-keys (first (:incidents r)) [:state :action]))))
      (testing "そろっていれば Task Board には何も書かない"
        (let [before (tb v)] (pass! v) (is (empty? @restored)) (is (= before (tb v)))))
      (testing "戻せなければその記録は error（警告の対象）。active とは報告しない"
        (drop-card! v "BOXP-1")
        (reset! created [])
        (let [r (with-redefs [ticket-create! fake-create! ticket-note! fake-note!
                              ticket-card! (fn [& _] (throw (ex-info "Task Board CLI が失敗" {})))]
                  (handoff-pass! v {:state-dir (str (fs/path v "state"))}))]
          (is (false? (:ok r))) (is (= "error" (:state (first (:incidents r))))) (is (empty? @created)))))))

(deftest adopt-existing-blocked-ticket
  (testing "INC-6 の形: 相互リンクの Blocked の票を拾う。票は増えず、レーンも担当も変えない"
    (let [v (vault)
          _ (put-ticket! v "BOXP-786" "Done" "導入")
          _ (put-ticket! v "BOXP-800" "In Progress" "仕組みの票。文中に incident-response-of:: INC-2 と書いてあるだけ。[[Incidents/Tickets/INC-2|INC-2]]")
          id (open-inc! v "[[Tickets/BOXP-799|BOXP-799]] の調査。関連 [[Tickets/BOXP-786|BOXP-786]]")
          _ (is (= "INC-2" id))
          _ (put-ticket! v "BOXP-799" "Blocked" "調査 [[Incidents/Tickets/INC-2|INC-2]] に起票" :assignee "boxp")
          r (pass! v)]
      (is (empty? @created))
      (is (marked? v "BOXP-799" id))
      (is (not (marked? v "BOXP-800" id)) "行全体でない文中の記述は印ではない")
      (is (not (marked? v "BOXP-786" id)))
      (is (= "Blocked" (lane-of v "BOXP-799")))
      (is (= "BOXP-799" (fmv v id "response_ticket")))
      (is (= "boxp" (fmv v id "assignee")))
      (is (= "triage" (fmv v id "status")))
      (is (not (str/blank? (fmv v id "acknowledged"))))
      (is (str/blank? (fmv v id "impact_resolved")) "巡回は解消の確認を書かない")
      (is (= [{:incident id :ticket "BOXP-799" :state "waiting_human"}]
             (map #(select-keys % [:incident :ticket :state]) (:incidents r))))
      (testing "Owner が戻すと active。票は増えない"
        (move-ticket! v "BOXP-799" "Ready")
        (is (= "active" (:state (first (:incidents (pass! v))))))
        (is (empty? @created))))))

(deftest create-then-successor-then-stalled
  (let [v (vault) id (open-inc! v "検知")
        r (pass! v)]
    (testing "相互リンクの票が無い → Ready に起票"
      (is (= 1 (count @created)))
      (let [{:keys [title lane assignee priority summary repo]} (first @created)]
        (is (= "Ready" lane)) (is (= "claude-opus" assignee) "既定の担当は claude-opus（仕様 11.2 の 3）") (is (= "high" priority)) (is (= "boxp/lolice" repo))
        (is (= (str id " 対応: 家の返答が止まった") title))
        (is (= (str "incident-response-of:: " id) (first (str/split-lines summary))) "印は本文の 1 行目")
        (is (str/includes? summary "needs_ack"))
        (is (str/includes? summary "新しい承認が要る操作は実行しない")))
      (is (= "active" (:state (first (:incidents r)))))
      (is (= "claude-opus" (fmv v id "assignee")) "記録の担当（コマンダー）も既定は claude-opus"))
    (testing "もう 1 回巡回しても増えない"
      (pass! v) (is (empty? @created)))
    (testing "対応票が Done、記録は confirm 済み・ポストモーテム未記録 → 続きの票（段階 needs_postmortem）"
      (set-fm! v id "impact_resolved" "2026-11-29T03:00:00Z")
      (set-fm! v id "impact_resolved_evidence" "\"家で返答を確認\"")
      (move-ticket! v "BOXP-1" "Done")
      (pass! v)
      (is (= 1 (count @created)))
      (is (= (str id " 対応（続き 2）: 家の返答が止まった") (:title (first @created))))
      (is (str/includes? (:summary (first @created)) "needs_postmortem"))
      (is (= "claude-opus" (:assignee (first @created))) "後続票の担当も既定は claude-opus")
      (is (= "BOXP-2" (fmv v id "response_ticket")))
      (is (str/blank? (fmv v id "closed")) "票の完了で記録を閉じない"))
    (testing "3 枚とも Done → 起票せず stalled"
      (move-ticket! v "BOXP-2" "Done") (pass! v) (is (= 1 (count @created)))
      (move-ticket! v "BOXP-3" "Done")
      (let [r (pass! v)]
        (is (empty? @created))
        (is (= "stalled" (:state (first (:incidents r)))))
        (is (= 1 (:stalled r)))
        (is (= "BOXP-3" (fmv v id "response_ticket")))))
    (testing "close 済みは対象外"
      (set-fm! v id "closed" "2026-11-29T04:00:00Z")
      (is (empty? (:incidents (pass! v)))))))

(deftest default-assignee-keeps-explicit-and-existing
  (testing "明示指定（--assignee / INCIDENT_HANDOFF_ASSIGNEE）は初回も後続もそのまま使う"
    (let [v (vault) id (open-inc! v "検知")]
      (pass! v :opts {:assignee "claude-fable"})
      (is (= "claude-fable" (:assignee (first @created))))
      (is (= "claude-fable" (fmv v id "assignee")))
      (move-ticket! v "BOXP-1" "Done")
      (pass! v :opts {:assignee "claude-fable"})
      (is (= ["claude-fable"] (map :assignee @created)))))
  (testing "既存の対応票（進行中・担当 claude-fable）は拾うだけで、担当を claude-opus に書き換えない。記録の担当も票の担当のまま"
    (let [v (vault)
          id (open-inc! v "[[Tickets/BOXP-7|BOXP-7]] で調査中")
          _ (put-ticket! v "BOXP-7" "In Progress" (str "調査 [[Incidents/Tickets/" id "|" id "]]") :assignee "claude-fable")
          before (re-find #"(?m)^assignee:.*$" (slurp (tpath v "BOXP-7")))]
      (pass! v)
      (is (empty? @created))
      (is (= "assignee: claude-fable" before (re-find #"(?m)^assignee:.*$" (slurp (tpath v "BOXP-7")))))
      (is (= "claude-fable" (fmv v id "assignee")))
      (testing "その票が完了して後続票を起票するときは既定の claude-opus"
        (move-ticket! v "BOXP-7" "Done")
        (pass! v)
        (is (= ["claude-opus"] (map :assignee @created)))))))

(deftest out-of-scope-records
  (let [v (vault)]
    (spit (ipath v "INC-1") "---\nid: INC-1\ntype: incident\nstatus: follow-up\n---\n\n# INC-1: legacy\n")
    (let [a (open-inc! v "検知 A") b (open-inc! v "検知 B" :key "other")]
      (set-fm! v b "duplicate_of" a)
      (fs/create-dirs (fs/path v "Incidents/Synthetic"))
      (open-inc! v "訓練" :synthetic true :key "drill")
      (let [r (pass! v)]
        (is (= [a] (map :incident (:incidents r))) "legacy・重複・合成事例は対象外")
        (is (= 1 (count @created)))
        (is (= "---\nid: INC-1\ntype: incident\nstatus: follow-up\n---\n\n# INC-1: legacy\n" (slurp (ipath v "INC-1"))))))))

(declare run-cli)

(deftest synthetic-drill
  (let [v (vault) _ (fs/create-dirs (fs/path v "Incidents/Synthetic"))
        real (open-inc! v "本番")
        old (open-inc! v "閉じていない古い訓練" :synthetic true :key "old")
        syn (open-inc! v "訓練" :synthetic true)
        r (pass! v :opts {:synthetic true :only syn :assignee "boxp" :lane "Backlog"})]
    (is (= [syn] (map :incident (:incidents r))))
    (is (= 1 (count @created)))
    (is (str/starts-with? (:title (first @created)) (str "【訓練】" syn " 対応: ")))
    (is (= ["Backlog" "boxp"] ((juxt :lane :assignee) (first @created))))
    (is (str/blank? (fmv v real "response_ticket")) "本番の記録には触れない")
    (is (str/blank? (fmv v old "response_ticket")) "指定していない合成事例には触れない")
    (testing "--only の無い訓練は拒否（何も作らない）"
      (let [r (run-cli v {} "handoff" "--synthetic")]
        (is (= 1 (:exit r)))
        (is (not (fs/exists? (tpath v "BOXP-2"))))))
    (is (fs/exists? (fs/path v "state/handoff-synthetic.json")))
    (is (not (fs/exists? (fs/path v "state/handoff.json"))))))

(deftest unknown-lane-is-not-duplicated
  (testing "印のある票のカードが Board に無く status も読めない → 進行中と見なし、起票しない"
    (let [v (vault) id (open-inc! v "検知")]
      (spit (tpath v "BOXP-5") (str "# BOXP-5\n\nincident-response-of:: " id "\n"))
      (pass! v)
      (is (empty? @created))
      (is (= "BOXP-5" (fmv v id "response_ticket"))))))

(deftest card-move-is-retried-after-stop
  (testing "仕様 11.2 の 4: 記録を書いた直後（Incident Board のカードを動かす前）に止まっても、次の巡回でカードが Triage に移る"
    (let [v (vault) id (open-inc! v "検知")
          ib #(slurp (str (fs/path v "Incidents/Incident Board.md")))
          card-lane (fn [] (loop [[l & more] (str/split-lines (ib)) lane nil]
                             (cond (nil? l) nil
                                   (str/starts-with? l "## ") (recur more (subs l 3))
                                   (str/includes? l (str "[[Incidents/Tickets/" id "|")) lane
                                   :else (recur more lane))))]
      (is (= "Reported" (card-lane)))
      (is (thrown? Exception
                   (with-redefs [ticket-create! fake-create! ticket-note! fake-note!
                                 move-card! (fn [& _] (throw (ex-info "カードの移動の前に停止" {})))]
                     (handoff-one! v (first (handoff-targets v false)) (task-tickets v)
                                   {:synthetic false :assignee "claude-fable" :lane "Ready"}))))
      (is (= "triage" (fmv v id "status")) "記録は書き終えている")
      (is (not (str/blank? (fmv v id "acknowledged"))))
      (is (= "Reported" (card-lane)) "カードは取り残されている")
      (pass! v)
      (is (empty? @created) "票は増えない")
      (is (= "Triage" (card-lane)))
      (is (str/includes? (ib) "status::triage"))
      (let [before [(ib) (slurp (ipath v id))]]
        (pass! v)
        (is (= before [(ib) (slurp (ipath v id))]) "そろった後は何も書かない")))))

;; ---- (3) 実 process: CLI → Task Board CLI（代役）、状態ファイル、サイドカーからの呼び出し ----

(defn run-cli [v env & args]
  (apply p/shell {:out :string :err :string :continue true
                  :extra-env (merge {"INCIDENT_TASK_BOARD_CLI" fake-tb "INCIDENT_NOW" "2026-11-29T05:00:00Z"} env)}
         "bb" cli (concat args ["--vault" v "--state-dir" (str (fs/path v "state"))])))

(deftest restore-missing-card-through-cli
  (testing "CLI 経由: Task Board CLI が票を書いた直後に止められる → 次の巡回が update でカードを戻す"
    (let [v (vault) id (open-inc! v "検知")
          r1 (run-cli v {"FAKE_TASK_BOARD_STOP_AFTER_TICKET" "1"} "handoff")]
      (is (not (zero? (:exit r1))))
      (is (fs/exists? (tpath v "BOXP-1"))) (is (nil? (lane-of v "BOXP-1")))
      (is (zero? (:exit (run-cli v {} "handoff"))))
      (is (= "Ready" (lane-of v "BOXP-1")))
      (is (not (fs/exists? (tpath v "BOXP-2"))) "票は増えない")
      (is (= "BOXP-1" (fmv v id "response_ticket"))))))

(deftest subprocess-end-to-end
  (let [v (vault) id (open-inc! v "検知")
        r (run-cli v {} "handoff")
        st (json/parse-string (slurp (str (fs/path v "state/handoff.json"))) true)]
    (is (zero? (:exit r)) (:err r))
    (is (marked? v "BOXP-1" id))
    (is (= "Ready" (lane-of v "BOXP-1")))
    (is (= "BOXP-1" (fmv v id "response_ticket")))
    (is (= {:ok true :targets 1 :active 1 :waiting_human 0 :stalled 0 :errors 0 :heartbeat "2026-11-29T05:00:00Z"}
           (select-keys st [:ok :targets :active :waiting_human :stalled :errors :heartbeat])))
    (testing "Task Board CLI が失敗 → 票も記録も変えず、状態に失敗を残し、exit 1"
      (let [id2 (open-inc! v "検知 2" :key "k2")
            r (run-cli v {"FAKE_TASK_BOARD_FAIL" "1"} "handoff")
            st (json/parse-string (slurp (str (fs/path v "state/handoff.json"))) true)]
        (is (= 1 (:exit r)))
        (is (false? (:ok st)))
        (is (= 1 (:errors st)))
        (is (str/blank? (fmv v id2 "response_ticket")))
        (is (not (fs/exists? (tpath v "BOXP-2"))))
        (testing "次の巡回でやり直す"
          (is (zero? (:exit (run-cli v {} "handoff"))))
          (is (= "BOXP-2" (fmv v id2 "response_ticket"))))))))

(deftest sidecar-calls-handoff
  (let [v (vault) id (open-inc! v "検知") dir (str (fs/path v "state"))
        run (fn [env] (p/shell {:out :string :err :string :continue true
                                :extra-env (merge {"INCIDENT_TASK_BOARD_CLI" fake-tb "INCIDENT_CLI" cli} env)}
                               "bb" watch "once" "--free-bytes" "50000000000" "--free-inode-percent" "50" "--vault" v "--state-dir" dir))]
    (testing "既定（INCIDENT_HANDOFF_ENABLED なし）では巡回しない"
      (is (zero? (:exit (run {}))))
      (is (str/blank? (fmv v id "response_ticket"))))
    (testing "有効にすると、空きが正常でも巡回する"
      (is (zero? (:exit (run {"INCIDENT_HANDOFF_ENABLED" "true"}))))
      (is (= "BOXP-1" (fmv v id "response_ticket")))
      (is (fs/exists? (fs/path dir "handoff.json"))))))

;; ---- 13.3 容量の停止の対応票は、常設承認の範囲の回収を実行してよい ----

(deftest capacity-incident-ticket-is-told-to-relieve
  (let [v (vault)
        summary (fn [k] (let [id (open-inc! v "検知" :key k :title (str "停止 " k))]
                          (run-cli v {} "handoff")
                          (slurp (tpath v (fmv v id "response_ticket")))))
        capacity (summary "codex-task-board-runner/new-work-blocked") other (summary "codex-task-board-runner/down")]
    (is (str/includes? capacity "[[Incidents/Runbooks/codex-workspace-capacity-relief]]"))
    (is (str/includes? capacity "3 回まで"))
    (is (str/includes? capacity "この範囲を超える") "範囲の外は従来どおり blocked")
    (is (str/includes? other "新しい承認が要る操作は実行しない"))
    (is (not (str/includes? other "capacity-relief")))))

;; ---- 巡回は測定を止めない（仕様 11.2 の 8。レビュー指摘: 巡回を測定と同じ流れで待つと、巡回が詰まるたびに測定が遅れた） ----

(defn run-loop!
  "監視ループを ms だけ動かして止め、[状態 呼ばれた命令の列] を返す。空きは毎回ガード未満（1 バイト）。"
  [v dir env ms]
  (let [log (str (fs/path dir "fake-cli.log"))
        proc (p/process {:out :string :err :string
                         :extra-env (merge {"INCIDENT_CLI" stuck-cli "FAKE_CLI_LOG" log "FAKE_REAL_CLI" cli "INCIDENT_HANDOFF_ENABLED" "true"
                                            "INCIDENT_WATCH_INTERVAL_SECONDS" "1" "INCIDENT_WATCH_SUSTAIN" "3"
                                            "INCIDENT_LOCK_TIMEOUT_SECONDS" "1"} env)}
                        "bb" watch "loop" "--free-bytes" "1" "--free-inode-percent" "50" "--vault" v "--state-dir" dir)]
    (Thread/sleep ms)
    (p/destroy-tree proc)
    [(json/parse-string (slurp (str (fs/path dir "status.json"))) true)
     (if (fs/exists? log) (str/split-lines (slurp log)) [])]))

(deftest stuck-handoff-does-not-delay-measurement
  (testing "巡回が詰まっていても 1 秒ごとの測定は進み、巡回は重ねて起動しない"
    (let [v (vault) dir (str (fs/path v "state"))
          [st calls] (run-loop! v dir {"INCIDENT_HANDOFF_YIELD_MS" "60000" "INCIDENT_WATCH_SUSTAIN" "1000"} 7000)]
      (is (>= (:consecutive st) 4) "7 秒で 4 回以上測れている（巡回を待つと 1 回のまま）")
      (is (= ["handoff"] calls) "詰まった巡回が動いている間は次の巡回を起動しない")))
  (testing "時間切れになった巡回は止めて、次の巡回を起動する"
    (let [v (vault) dir (str (fs/path v "state"))
          [st calls] (run-loop! v dir {"INCIDENT_HANDOFF_TIMEOUT_MS" "1500" "INCIDENT_WATCH_SUSTAIN" "1000"} 7000)]
      (is (>= (:consecutive st) 4))
      (is (<= 2 (count (filter #{"handoff"} calls)) 4))))
  (testing "起票が要るときは、詰まった巡回を少し待ってから止めて先に起票する（ロックを握られたまま起票に失敗し続けない）"
    (let [v (vault) dir (str (fs/path v "state"))
          [st calls] (run-loop! v dir {"INCIDENT_HANDOFF_YIELD_MS" "300"} 9000)]
      (is (true? (:blocked st)))
      (is (true? (:last_file_ok st)) (str (:last_error st)))
      (is (re-matches #"created INC-\d+" (str (:last_result st))))
      (is (= 1 (count (filter #{"auto-open"} calls)))))))

(deftest unreadable-ticket-stops-the-pass
  (testing "仕様 11.2 の 10: 保持票が読めない → error、2 枚目を作らない、記録を変えない。読めれば active"
    (let [v (vault) id (open-inc! v "検知")
          _ (put-ticket! v "BOXP-9" "Ready" (str "対応\n\nincident-response-of:: " id))
          before (slurp (ipath v id))
          _ (fs/set-posix-file-permissions (tpath v "BOXP-9") "---------")
          r (pass! v)]
      (is (empty? @created) "読めない票を保持票なしと見なして起票しない")
      (is (empty? @restored))
      (is (false? (:ok r)))
      (is (= 1 (:errors r)))
      (is (= "error" (:state (first (:incidents r)))))
      (is (= before (slurp (ipath v id))) "記録は変えない")
      (is (= ["BOXP-9.md"] (map fs/file-name (fs/list-dir (fs/path v "Tickets")))))
      (fs/set-posix-file-permissions (tpath v "BOXP-9") "rw-r--r--")
      (let [r2 (pass! v)]
        (is (true? (:ok r2)))
        (is (= [{:incident id :ticket "BOXP-9" :state "active"}] (map #(select-keys % [:incident :ticket :state]) (:incidents r2))))
        (is (empty? @created)))))
  (testing "関係のない票が読めない → 同じく error で何も書かない"
    (let [v (vault) id (open-inc! v "検知")
          _ (put-ticket! v "BOXP-3" "Ready" "別件")
          before (slurp (ipath v id))
          _ (fs/set-posix-file-permissions (tpath v "BOXP-3") "---------")
          r (pass! v)]
      (is (empty? @created))
      (is (false? (:ok r)))
      (is (= "error" (:state (first (:incidents r)))))
      (is (= before (slurp (ipath v id))))
      (fs/set-posix-file-permissions (tpath v "BOXP-3") "rw-r--r--"))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
