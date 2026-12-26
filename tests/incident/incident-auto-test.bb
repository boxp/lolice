#!/usr/bin/env bb
;; BOXP-785: 自動起票（auto-open）・起票後の流れ・runner 側サイドカー。
;; 期待値は仕様 Obsidian Projects/lolice-incident-recovery/spec.md 7・8 章の表と例から書いたもの。
;; 一時 vault だけを使い、本物の vault・クラスタには触れない。
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[clojure.string :as str]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json])

(def root (-> *file* fs/parent fs/parent fs/parent))
(def cli (str (fs/path root "scripts/incident/incident.bb")))
(def watch (str (fs/path root "scripts/incident/incident_watch.bb")))

(def board-text
  "---\n\nkanban-plugin: board\n\n---\n\n## Incident Board\n\n- [ ] ルール\n\n\n## Reported\n\n\n\n## Triage\n\n\n\n## Mitigating\n\n\n\n## Monitoring\n\n\n\n## Follow-up\n\n\n\n## Resolved\n\n\n\n%% kanban:settings\n```\n{}\n```\n%%\n")

(defn legacy [n] (str "---\nid: INC-" n "\ntype: incident\nstatus: resolved\n---\n\n# INC-" n ": 既存\n"))

(defn vault
  "max-id までの legacy 記録を持つ一時 vault。"
  ([] (vault 5))
  ([max-id]
   (let [v (fs/create-temp-dir)]
     (fs/create-dirs (fs/path v "Incidents/Tickets"))
     (spit (str (fs/path v "Incidents/Incident Board.md")) board-text)
     (doseq [n (range 1 (inc max-id))] (spit (str (fs/path v "Incidents/Tickets" (str "INC-" n ".md"))) (legacy n)))
     (str v))))

(defn run [v now & args]
  (apply p/shell {:out :string :err :string :continue true :extra-env {"INCIDENT_NOW" now}}
         "bb" cli (concat args ["--vault" v])))

(defn path-of [v id]
  (str (fs/path v (if (str/starts-with? id "SYN-") "Incidents/Synthetic" "Incidents/Tickets") (str id ".md"))))
(defn text [v id] (slurp (path-of v id)))
(defn fm [v id]
  (let [[_ head] (str/split (text v id) #"(?m)^---\s*$" 3)]
    (into {} (for [l (str/split-lines head) :let [[_ k val] (re-matches #"([a-z_]+):\s?(.*)" l)] :when k]
               [k (if (str/starts-with? val "\"") (json/parse-string val) val)]))))
(defn board [v] (slurp (str (fs/path v "Incidents/Incident Board.md"))))
(defn lane-of [v id]
  (some (fn [l] (when (str/includes? l (str "[[Incidents/Tickets/" id "|")) (first (str/split-lines l))))
        (str/split (board v) #"(?m)^## ")))

(def key "codex-task-board-runner/new-work-blocked")
(defn auto [v now source & more]
  (apply run v now "auto-open" "--source" source "--detector" (if (= source "hermes") "CodexTaskBoardNewWorkBlocked" "incident-watch")
         "--key" key "--service" "codex-task-board-runner" "--title" "runner が新規依頼を開始しない（容量）"
         "--evidence" (str source " の根拠") (concat (when (= source "hermes") ["--writer" "hermes"]) more)))
(defn out [r] (str/trim (:out r)))

;; ---- 7.2 番号の偶奇 ----

(deftest id-parity
  (testing "最大が INC-5 → workspace は INC-6、Hermes は INC-7"
    (is (= "created INC-6" (out (auto (vault 5) "2026-11-28T10:00:00Z" "runner"))))
    (is (= "created INC-7" (out (auto (vault 5) "2026-11-28T10:00:00Z" "hermes")))))
  (testing "最大が INC-6 → workspace は INC-8、Hermes は INC-7"
    (is (= "created INC-8" (out (auto (vault 6) "2026-11-28T10:00:00Z" "runner"))))
    (is (= "created INC-7" (out (auto (vault 6) "2026-11-28T10:00:00Z" "hermes")))))
  (testing "手動の open も workspace 側は偶数"
    (let [v (vault 5) r (run v "2026-11-28T10:00:00Z" "open" "--service" "svc" "--title" "t" "--evidence" "e")]
      (is (= "INC-6" (out r)) (:err r))
      (is (= "INC-8" (out (run v "2026-11-28T10:01:00Z" "open" "--service" "svc2" "--title" "t" "--evidence" "e")))))))

;; ---- 7.2 起票・合流・既知 ----

(deftest create-merge-known
  (let [v (vault 5)]
    (is (= "created INC-6" (out (auto v "2026-11-28T10:00:00Z" "runner"))))
    (let [f (fm v "INC-6")]
      (is (= "incident/v1" (f "schema")))
      (is (= key (f "dedupe_key")))
      (is (= "runner" (f "detected_by")))
      (is (= "true" (f "auto")))
      (is (= "incident-watch" (f "detector")))
      (is (= "reported" (f "status")))
      (is (= "unknown" (f "cause")) "DORA の分類は自動で決めない")
      (is (= "" (f "impact_resolved"))))
    (is (= "Reported" (lane-of v "INC-6")))
    (testing "Hermes 側が後から検知 → 合流（記録は増えない）"
      (is (= "merged INC-6" (out (auto v "2026-11-28T10:10:00Z" "hermes"))))
      (is (= "hermes,runner" ((fm v "INC-6") "detected_by")))
      (is (str/includes? (text v "INC-6") "2026-11-28T10:10:00Z: hermes も検知"))
      (is (not (fs/exists? (path-of v "INC-7")))))
    (testing "同じ入口がもう一度 → 何も書かない"
      (let [before (text v "INC-6")]
        (is (= "known INC-6" (out (auto v "2026-11-28T10:20:00Z" "runner"))))
        (is (= "known INC-6" (out (auto v "2026-11-28T10:20:00Z" "hermes"))))
        (is (= before (text v "INC-6")))))
    (testing "解消を確認した後にまた検知 → 新しい記録"
      (is (zero? (:exit (run v "2026-11-28T11:00:00Z" "confirm" "INC-6" "--evidence" "空き 30GiB、新規票が開始した"))))
      (is (= "created INC-8" (out (auto v "2026-11-28T12:00:00Z" "runner")))))))

(deftest runner-down-hermes-alone
  (testing "runner 停止中は Hermes 側だけで起票でき、戻った runner は合流する"
    (let [v (vault 5)]
      (is (= "created INC-7" (out (auto v "2026-11-28T10:00:00Z" "hermes"))))
      (is (= "hermes" ((fm v "INC-7") "detected_by")))
      (is (= "merged INC-7" (out (auto v "2026-11-28T10:30:00Z" "runner"))))
      (is (= "hermes,runner" ((fm v "INC-7") "detected_by"))))))

(deftest other-key-is-separate
  (let [v (vault 5)]
    (auto v "2026-11-28T10:00:00Z" "runner")
    (is (= "created INC-7" (out (run v "2026-11-28T10:01:00Z" "auto-open" "--source" "hermes" "--writer" "hermes"
                                     "--detector" "CodexTaskBoardRunnerDown" "--key" "codex-task-board-runner/down"
                                     "--service" "codex-task-board-runner" "--title" "runner 停止" "--evidence" "e"))))))

(deftest synthetic-population-is-separate
  (let [v (vault 5)]
    (is (= "created SYN-2" (out (auto v "2026-11-28T10:00:00Z" "runner" "--synthetic"))))
    (is (= "true" ((fm v "SYN-2") "synthetic")))
    (is (not (str/includes? (board v) "SYN-2")) "合成事例は Board に載せない")
    (is (= "created INC-6" (out (auto v "2026-11-28T10:01:00Z" "runner"))) "合成事例は本番の起票を妨げない")
    (is (= "merged SYN-2" (out (auto v "2026-11-28T10:02:00Z" "hermes" "--synthetic"))))))

(deftest auto-open-needs-fields
  (let [v (vault 5)]
    (is (not (zero? (:exit (run v "2026-11-28T10:00:00Z" "auto-open" "--source" "runner" "--key" key
                                 "--service" "s" "--title" "t" "--evidence" "e")))) "detector が要る")
    (is (not (zero? (:exit (run v "2026-11-28T10:00:00Z" "auto-open" "--source" "someone" "--detector" "d" "--key" key
                                 "--service" "s" "--title" "t" "--evidence" "e")))) "入口は runner / hermes だけ")
    (is (not (fs/exists? (path-of v "INC-6"))))))

;; ---- 7.2 同期前の二重起票をまとめる（二つの vault と模擬同期） ----

(defn sync!
  "模擬同期: ファイル単位で、相手に無いものを写し、両方にあって違えば更新時刻の新しい方を写す。"
  [a b]
  (doseq [rel ["Incidents/Tickets" "Incidents/Synthetic"]]
    (fs/create-dirs (fs/path a rel)) (fs/create-dirs (fs/path b rel))
    (doseq [name (distinct (concat (map fs/file-name (fs/list-dir (fs/path a rel))) (map fs/file-name (fs/list-dir (fs/path b rel)))))]
      (let [fa (fs/path a rel name) fb (fs/path b rel name)]
        (cond (not (fs/exists? fb)) (fs/copy fa fb)
              (not (fs/exists? fa)) (fs/copy fb fa)
              (not= (slurp (str fa)) (slurp (str fb)))
              (if (pos? (compare (fs/last-modified-time fa) (fs/last-modified-time fb)))
                (fs/copy fa fb {:replace-existing true})
                (fs/copy fb fa {:replace-existing true})))))))

(defn counted-open
  "未解消で重複でない v1 記録の ID。"
  [v]
  (sort (for [f (fs/list-dir (fs/path v "Incidents/Tickets"))
              :let [id (str/replace (fs/file-name f) #"\.md$" "") m (fm v id)]
              :when (and (= "incident/v1" (m "schema")) (= key (m "dedupe_key")) (str/blank? (m "duplicate_of"))
                         (str/blank? (m "impact_resolved")))]
          id)))

(deftest concurrent-create-then-reconcile
  (let [w (vault 5) h (vault 5)]
    (is (= "created INC-6" (out (auto w "2026-11-28T10:00:00Z" "runner"))))
    (is (= "created INC-7" (out (auto h "2026-11-28T10:00:30Z" "hermes" "--detected-at" "2026-11-28T10:00:20Z"))))
    (sync! w h)
    (is (= ["INC-6" "INC-7"] (counted-open w)) "同期直後は 2 件見える")
    (testing "次の検知でまとめる: detected が早い INC-6 が残り INC-7 は重複として閉じる"
      (is (= "known INC-6" (out (auto h "2026-11-28T10:10:00Z" "hermes"))))
      (is (= ["INC-6"] (counted-open h)))
      (let [f7 (fm h "INC-7") f6 (fm h "INC-6")]
        (is (= "INC-6" (f7 "duplicate_of")))
        (is (= "resolved" (f7 "status")))
        (is (= "hermes,runner" (f6 "detected_by")) "残す記録に検知元を集める")
        (is (= "Resolved" (lane-of h "INC-7")))
        (is (= "Reported" (lane-of h "INC-6")))))
    (testing "もう一方の vault が同期前に同じまとめをしても、書く内容は同じ（時刻を使わない）"
      (is (= "known INC-6" (out (auto w "2026-11-28T10:25:00Z" "runner"))))
      (is (= (text h "INC-6") (text w "INC-6")))
      (is (= (text h "INC-7") (text w "INC-7"))))
    (testing "detected が早い方が残る（番号ではない）"
      (let [w (vault 5) h (vault 5)]
        (auto w "2026-11-28T10:05:00Z" "runner")
        (auto h "2026-11-28T10:01:00Z" "hermes")
        (sync! w h)
        (is (= "known INC-7" (out (auto w "2026-11-28T10:10:00Z" "runner"))))
        (is (= ["INC-7"] (counted-open w)))
        (is (= "INC-7" ((fm w "INC-6") "duplicate_of")))))))

(defn sequences [n] (if (zero? n) [[]] (for [s (sequences (dec n)) op [:r :h :s]] (conj s op))))

(deftest every-order-converges-to-one
  ;; 仕様 10 章: 操作（runner 検知・Hermes 検知・同期）の並びを長さ 3 まで列挙し、
  ;; 最後に「同期 → 両方が検知 → 同期」をすると、どちらの vault でも数える未解消の記録は 1 件。
  (doseq [n (range 1 4) ops (sequences n) :when (some #{:r :h} ops)]
    (let [w (vault 5) h (vault 5) clock (atom 0)
          now #(format "2026-11-28T10:%02d:00Z" (swap! clock inc))
          step (fn [op] (case op
                          :r (is (zero? (:exit (auto w (now) "runner"))) (str ops))
                          :h (is (zero? (:exit (auto h (now) "hermes"))) (str ops))
                          :s (sync! w h)))]
      (run! step ops)
      (run! step [:s :r :h :s])
      (is (= 1 (count (counted-open w))) (str "workspace 側 " ops " → " (counted-open w)))
      (is (= (counted-open w) (counted-open h)) (str "両方で同じ " ops)))))

;; ---- 7.2 まとめるときの引き継ぎ（BOXP-785 レビュー指摘: 閉じる記録の対応を追跡から落とさない） ----

(deftest reconcile-carries-over-ack-and-actions
  ;; 仕様 7.2 の例: INC-6（runner 10:00）と INC-7（Hermes 10:00:20）。同期前に INC-7 へ ack と action add。
  (let [w (vault 5) h (vault 5)]
    (auto w "2026-11-28T10:00:00Z" "runner")
    (auto h "2026-11-28T10:00:20Z" "hermes")
    (is (zero? (:exit (run h "2026-11-28T10:03:00Z" "ack" "INC-7" "--owner" "boxp-h" "--note" "空きを調べる"))))
    (is (= "AI-1" (out (run h "2026-11-28T10:04:00Z" "action" "add" "INC-7" "--text" "回収の自動化" "--owner" "boxp" "--due" "2026-12-05" "--ticket" "BOXP-900"))))
    (is (= "AI-2" (out (run h "2026-11-28T10:05:00Z" "action" "add" "INC-7" "--text" "予測アラート" "--owner" "claude-fable" "--due" "2026-12-01"))))
    (is (zero? (:exit (run h "2026-11-28T10:06:00Z" "action" "done" "INC-7" "AI-2" "--evidence" "PR"))))
    (sync! w h)
    (is (= "known INC-6" (out (auto h "2026-11-28T10:10:00Z" "hermes"))))
    (let [f6 (fm h "INC-6") f7 (fm h "INC-7") t6 (text h "INC-6")]
      (is (= "INC-6" (f7 "duplicate_of")))
      (is (= "2026-11-28T10:03:00Z" (f6 "acknowledged")))
      (is (= "boxp-h" (f6 "assignee")))
      (is (= "triage" (f6 "status")))
      (is (= "Triage" (lane-of h "INC-6")))
      (is (= ["1" "1" "2026-12-01"] [(f6 "actions_open") (f6 "actions_unverified") (f6 "actions_next_due")]))
      (is (str/includes? t6 "- [ ] AI-1 回収の自動化 owner::boxp due::2026-12-05 state::open ticket::[[Tickets/BOXP-900|BOXP-900]] from::INC-7/AI-1"))
      (is (str/includes? t6 "- [ ] AI-2 予測アラート owner::claude-fable due::2026-12-01 state::done from::INC-7/AI-2"))
      (is (str/includes? t6 "INC-7 から担当・初動を引き継いだ"))
      (is (str/includes? t6 "INC-7 から再発防止策")))
    (testing "引き継いだ策は残す記録で進められ、未検証のうちは close できない"
      (is (not (zero? (:exit (run h "2026-11-28T10:11:00Z" "action" "done" "INC-7" "AI-1" "--evidence" "e")))) "閉じた記録には書けない")
      (is (zero? (:exit (run h "2026-11-28T10:12:00Z" "action" "verify" "INC-6" "AI-2" "--evidence" "動いた"))))
      (is (= ["1" "0"] (let [f (fm h "INC-6")] [(f "actions_open") (f "actions_unverified")]))))
    (testing "もう一度検知しても二重に写さない"
      (is (= "known INC-6" (out (auto h "2026-11-28T10:20:00Z" "hermes"))))
      (is (= 1 (count (re-seq #"from::INC-7/AI-1" (text h "INC-6"))))))))

(deftest reconcile-carry-over-is-same-in-both-vaults
  (let [w (vault 5) h (vault 5)]
    (auto w "2026-11-28T10:00:00Z" "runner")
    (auto h "2026-11-28T10:00:20Z" "hermes")
    (run h "2026-11-28T10:03:00Z" "ack" "INC-7" "--owner" "boxp" "--note" "n")
    (run h "2026-11-28T10:04:00Z" "action" "add" "INC-7" "--text" "x" "--owner" "boxp" "--due" "2026-12-05")
    (sync! w h)
    (is (= "known INC-6" (out (auto h "2026-11-28T10:10:00Z" "hermes"))))
    (is (= "known INC-6" (out (auto w "2026-11-28T10:25:00Z" "runner"))))
    (is (= (text h "INC-6") (text w "INC-6")) "時刻を使わないので両方が同じ内容を書く")
    (is (= (text h "INC-7") (text w "INC-7")))))

(deftest reconcile-keeps-canon-own-and-renumbers
  ;; 残す記録に既に担当と AI-1 がある → 担当は残す側のまま、閉じる側の策は AI-2 になる。復旧操作と原因は空なら写す。
  (let [w (vault 5) h (vault 5)]
    (auto w "2026-11-28T10:00:00Z" "runner")
    (auto h "2026-11-28T10:00:20Z" "hermes")
    (run w "2026-11-28T10:01:00Z" "ack" "INC-6" "--owner" "boxp-w" "--note" "n")
    (run w "2026-11-28T10:02:00Z" "action" "add" "INC-6" "--text" "w の策" "--owner" "boxp" "--due" "2026-12-09")
    (run h "2026-11-28T10:03:00Z" "ack" "INC-7" "--owner" "boxp-h" "--note" "n")
    (run h "2026-11-28T10:04:00Z" "action" "add" "INC-7" "--text" "h の策" "--owner" "boxp" "--due" "2026-12-05")
    (run h "2026-11-28T10:05:00Z" "cause" "INC-7" "--kind" "non_deployment" "--evidence" "キャッシュの増加")
    (run h "2026-11-28T10:06:00Z" "recover" "INC-7" "--action" "manual_op" "--evidence" "承認済みの票で回収")
    (sync! w h)
    (is (= "known INC-6" (out (auto w "2026-11-28T10:10:00Z" "runner"))))
    (let [f (fm w "INC-6") t (text w "INC-6")]
      (is (= ["2026-11-28T10:01:00Z" "boxp-w"] [(f "acknowledged") (f "assignee")]))
      (is (str/includes? t "AI-1 w の策"))
      (is (str/includes? t "- [ ] AI-2 h の策 owner::boxp due::2026-12-05 state::open from::INC-7/AI-1"))
      (is (= ["2" "2026-12-05"] [(f "actions_open") (f "actions_next_due")]))
      (is (= ["manual_op" "2026-11-28T10:06:00Z" "承認済みの票で回収"] [(f "recovery") (f "recovery_at") (f "recovery_evidence")]))
      (is (= ["non_deployment" "キャッシュの増加"] [(f "cause") (f "cause_evidence")]))
      (is (= "mitigating" (f "status")))
      (is (= "Mitigating" (lane-of w "INC-6"))))))

(deftest reconcile-repoints-records-pointing-at-the-closed-one
  ;; 仕様 7.2 の例（BOXP-785 レビュー指摘）: INC-8 を手で INC-6（10:05）の重複にしてある。同期で INC-7（10:01、同じ key）が届く。
  ;; INC-6 が指されているからといって残すと、未解消が 2 件残り続ける → INC-8 を INC-7 へ付け替えてから INC-6 を閉じる。
  (let [w (vault 5) h (vault 5)]
    (is (= "created INC-6" (out (auto w "2026-11-28T10:05:00Z" "runner"))))
    (is (= "INC-8" (out (run w "2026-11-28T10:06:00Z" "open" "--service" "svc2" "--title" "t" "--evidence" "e"))))
    (is (zero? (:exit (run w "2026-11-28T10:07:00Z" "duplicate" "INC-8" "--of" "INC-6" "--reason" "同じ障害"))))
    (is (= "created INC-7" (out (auto h "2026-11-28T10:01:00Z" "hermes"))))
    (sync! w h)
    (is (= ["INC-6" "INC-7"] (counted-open w)))
    (is (= "known INC-7" (out (auto w "2026-11-28T10:10:00Z" "runner"))))
    (is (= ["INC-7"] (counted-open w)) "未解消は 1 件")
    (is (= "INC-7" ((fm w "INC-6") "duplicate_of")))
    (is (= "resolved" ((fm w "INC-6") "status")))
    (is (= "INC-7" ((fm w "INC-8") "duplicate_of")) "重複は 1 段のまま")
    (is (= "resolved" ((fm w "INC-8") "status")))
    (is (str/includes? (text w "INC-8") "2026-11-28T10:05:00Z: 重複先を INC-6 から INC-7 に付け替えた"))
    (is (= "hermes,runner" ((fm w "INC-7") "detected_by")))
    (testing "もう一方の vault も同じ内容を書く・やり直しても増えない"
      (is (= "known INC-7" (out (auto h "2026-11-28T10:20:00Z" "hermes"))))
      (doseq [id ["INC-6" "INC-7" "INC-8"]] (is (= (text w id) (text h id)) id))
      (is (= "known INC-7" (out (auto w "2026-11-28T10:30:00Z" "runner"))))
      (is (= 1 (count (re-seq #"付け替えた" (text w "INC-8"))))))))

;; ---- 8 起票後の流れ ----

(deftest lifecycle-through-close
  (let [v (vault 5)]
    (auto v "2026-11-28T10:00:00Z" "runner")
    (testing "起票直後の close は拒否"
      (let [r (run v "2026-11-28T10:01:00Z" "close" "INC-6")]
        (is (not (zero? (:exit r))))
        (is (= "reported" ((fm v "INC-6") "status")))))
    (testing "ack: 担当・初動 → triage"
      (is (not (zero? (:exit (run v "2026-11-28T10:02:00Z" "ack" "INC-6" "--note" "方針")))) "担当が要る")
      (let [r (run v "2026-11-28T10:02:00Z" "ack" "INC-6" "--owner" "boxp" "--note" "空きの内訳を調べ、回収候補を Owner に出す")]
        (is (zero? (:exit r)) (:err r)))
      (let [f (fm v "INC-6")]
        (is (= "2026-11-28T10:02:00Z" (f "acknowledged")))
        (is (= "boxp" (f "assignee")))
        (is (= "triage" (f "status"))))
      (is (= "Triage" (lane-of v "INC-6"))))
    (testing "confirm 前の postmortem は拒否"
      (is (not (zero? (:exit (run v "2026-11-28T10:03:00Z" "postmortem" "INC-6" "--note" "[[Projects/x/pm]]")))))
      (is (= "" ((fm v "INC-6") "postmortem"))))
    (is (zero? (:exit (run v "2026-11-28T10:20:00Z" "recover" "INC-6" "--action" "manual_op" "--evidence" "承認済みの票で回収"))))
    (is (zero? (:exit (run v "2026-11-28T10:30:00Z" "confirm" "INC-6" "--evidence" "空き 30GiB、待っていた票が開始"))))
    (testing "postmortem → follow-up"
      (is (not (zero? (:exit (run v "2026-11-28T11:00:00Z" "postmortem" "INC-6" "--waive")))) "見送りは理由が要る")
      (is (zero? (:exit (run v "2026-11-28T11:00:00Z" "postmortem" "INC-6" "--note" "[[Projects/x/pm]]"))))
      (let [f (fm v "INC-6")]
        (is (= "[[Projects/x/pm]]" (f "postmortem")))
        (is (= "2026-11-28T11:00:00Z" (f "postmortem_at")))
        (is (= "follow-up" (f "status"))))
      (is (= "Follow-up" (lane-of v "INC-6"))))
    (testing "再発防止策: 担当と期限が要る"
      (is (not (zero? (:exit (run v "2026-11-28T11:01:00Z" "action" "add" "INC-6" "--text" "回収の自動化" "--owner" "boxp")))))
      (is (not (zero? (:exit (run v "2026-11-28T11:01:00Z" "action" "add" "INC-6" "--text" "回収の自動化" "--due" "2026-12-05")))))
      (is (not (zero? (:exit (run v "2026-11-28T11:01:00Z" "action" "add" "INC-6" "--text" "x" "--owner" "boxp" "--due" "来週")))))
      (is (= "AI-1" (out (run v "2026-11-28T11:01:00Z" "action" "add" "INC-6" "--text" "回収の自動化" "--owner" "boxp" "--due" "2026-12-05" "--ticket" "BOXP-900"))))
      (is (= "AI-2" (out (run v "2026-11-28T11:02:00Z" "action" "add" "INC-6" "--text" "容量の予測アラート" "--owner" "claude-fable" "--due" "2026-12-01"))))
      (let [f (fm v "INC-6")]
        (is (= "2" (f "actions_open")))
        (is (= "0" (f "actions_unverified")))
        (is (= "2026-12-01" (f "actions_next_due")) "最も早い期限")))
    (testing "verify は done の後だけ、未検証があると close は拒否"
      (is (not (zero? (:exit (run v "2026-11-28T11:03:00Z" "action" "verify" "INC-6" "AI-1" "--evidence" "e")))))
      (is (zero? (:exit (run v "2026-11-29T09:00:00Z" "action" "done" "INC-6" "AI-1" "--evidence" "PR merge"))))
      (let [f (fm v "INC-6")] (is (= ["1" "1"] [(f "actions_open") (f "actions_unverified")])))
      (let [r (run v "2026-11-29T09:01:00Z" "close" "INC-6")]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "AI-1")) (is (str/includes? (:err r) "AI-2"))))
    (testing "全部 verified か dropped → close できる"
      (is (zero? (:exit (run v "2026-11-30T09:00:00Z" "action" "verify" "INC-6" "AI-1" "--evidence" "合成事例で回収が動いた"))))
      (is (not (zero? (:exit (run v "2026-11-30T09:01:00Z" "action" "drop" "INC-6" "AI-2")))) "やめる理由が要る")
      (is (zero? (:exit (run v "2026-11-30T09:01:00Z" "action" "drop" "INC-6" "AI-2" "--reason" "既存アラートで足りる"))))
      (let [f (fm v "INC-6")] (is (= ["0" "0" ""] [(f "actions_open") (f "actions_unverified") (f "actions_next_due")])))
      (let [r (run v "2026-11-30T09:02:00Z" "close" "INC-6")] (is (zero? (:exit r)) (:err r)))
      (let [f (fm v "INC-6")]
        (is (= "resolved" (f "status")))
        (is (= "2026-11-30T09:02:00Z" (f "closed"))))
      (is (= "Resolved" (lane-of v "INC-6"))))))

(deftest postmortem-waive-and-duplicate-close
  (let [v (vault 5)]
    (auto v "2026-11-28T10:00:00Z" "runner")
    (run v "2026-11-28T10:30:00Z" "confirm" "INC-6" "--evidence" "確認")
    (is (zero? (:exit (run v "2026-11-28T11:00:00Z" "postmortem" "INC-6" "--waive" "--reason" "影響が軽微"))))
    (is (= "waived" ((fm v "INC-6") "postmortem")))
    (is (str/includes? (text v "INC-6") "影響が軽微"))
    (is (zero? (:exit (run v "2026-11-28T11:05:00Z" "close" "INC-6"))) "再発防止策なし・見送りでも閉じられる"))
  (testing "ack 済みでも mitigating 以降の status は戻さない"
    (let [v (vault 5)]
      (auto v "2026-11-28T10:00:00Z" "runner")
      (run v "2026-11-28T10:10:00Z" "recover" "INC-6" "--action" "restart" "--evidence" "e")
      (is (zero? (:exit (run v "2026-11-28T10:11:00Z" "ack" "INC-6" "--owner" "boxp" "--note" "n"))))
      (is (= "mitigating" ((fm v "INC-6") "status"))))))

;; ---- 7.1 / 7.4 runner 側サイドカー ----

(def gib (* 1024 1024 1024))
(def ^:dynamic *guard*
  "runner が書く start-guard.json（仕様 13.1）。:auto = 今の時刻で待つ票なし。nil = ファイル無し。文字列 = その中身。"
  :auto)
(defn guard-file! [state-dir now]
  (let [f (str (fs/path state-dir "start-guard.json")) g (if (= :auto *guard*) {} *guard*)]
    (if (nil? g) (fs/delete-if-exists f)
        (spit f (if (string? g) g (json/generate-string (merge {:decided true :stage "none" :waiting [] :heartbeat now} g)))))
    f))
(defn watch-once [v state-dir now free & more]
  (apply p/shell {:out :string :err :string :continue true
                  :extra-env {"INCIDENT_NOW" now "INCIDENT_CLI" cli}}
         "bb" watch "once" "--vault" v "--state-dir" state-dir "--free-bytes" (str free)
         "--free-inode-percent" "50" "--start-guard" (guard-file! state-dir now) more))
(defn status [state-dir] (json/parse-string (slurp (str (fs/path state-dir "status.json"))) true))
(defn t [m] (format "2026-11-28T10:%02d:00Z" m))

(deftest watch-warning-does-not-file
  (let [v (vault 5) s (str (fs/create-temp-dir))]
    (testing "空き 12GiB（soft 段階）が続いても起票しない"
      (doseq [m (range 10)] (watch-once v s (t m) (* 12 gib)))
      (is (not (fs/exists? (path-of v "INC-6"))))
      (is (= 0 (:consecutive (status s))))
      (is (false? (:blocked (status s)))))
    (testing "7GiB が 3 回で 9GiB に戻る → 起票しない"
      (doseq [m (range 10 13)] (watch-once v s (t m) (* 7 gib)))
      (is (= 3 (:consecutive (status s))))
      (watch-once v s (t 13) (* 9 gib))
      (is (= 0 (:consecutive (status s))))
      (doseq [m (range 14 18)] (watch-once v s (t m) (* 7 gib)))
      (is (not (fs/exists? (path-of v "INC-6"))) "連続 4 回ではまだ起票しない"))
    (testing "5 回連続で起票"
      (watch-once v s (t 18) (* 7 gib))
      (is (fs/exists? (path-of v "INC-6")))
      (let [f (fm v "INC-6") st (status s)]
        (is (= key (f "dedupe_key")))
        (is (= "runner" (f "detected_by")))
        (is (true? (:blocked st)))
        (is (true? (:last_file_ok st)))
        (is (= "created INC-6" (:last_result st)))))
    (testing "続いていても記録は増えない。10 分ごとにやり直す"
      (watch-once v s (t 19) (* 7 gib))
      (is (= "created INC-6" (:last_result (status s))) "10 分たつ前は呼ばない")
      (watch-once v s (t 28) (* 7 gib))
      (is (= "known INC-6" (:last_result (status s))))
      (is (not (fs/exists? (path-of v "INC-8")))))
    (testing "戻っても記録は閉じない（確認は人）"
      (watch-once v s (t 29) (* 20 gib))
      (is (false? (:blocked (status s))))
      (is (= "" ((fm v "INC-6") "impact_resolved"))))))

(deftest watch-inode-and-unknown
  (let [v (vault 5) s (str (fs/create-temp-dir))]
    (testing "空き inode 3% 未満も同じ扱い"
      (doseq [m (range 5)] (watch-once v s (t m) (* 50 gib) "--free-inode-percent" "2"))
      (is (fs/exists? (path-of v "INC-6")))))
  (let [v (vault 5) s (str (fs/create-temp-dir))]
    (testing "測れないときは連続回数に数えない"
      (doseq [m (range 3)] (watch-once v s (t m) (* 7 gib)))
      (watch-once v s (t 3) "unknown" "--free-inode-percent" "unknown")
      (is (= 3 (:consecutive (status s))))
      (is (false? (:measurement_ok (status s))))
      (is (not (fs/exists? (path-of v "INC-6"))))))
  (let [v (vault 5) s (str (fs/create-temp-dir))]
    (testing "片方しか測れず、測れた方がガード以上 → 止まっていないとは判定しない（仕様 7.4）"
      (doseq [m (range 3)] (watch-once v s (t m) (* 50 gib) "--free-inode-percent" "2"))
      (watch-once v s (t 3) (* 50 gib) "--free-inode-percent" "unknown")
      (is (= 3 (:consecutive (status s))) "0 に戻さない")
      (is (false? (:measurement_ok (status s))))
      (watch-once v s (t 4) "unknown" "--free-inode-percent" "50")
      (is (= 3 (:consecutive (status s))))
      (is (false? (:measurement_ok (status s))))
      (is (not (fs/exists? (path-of v "INC-6")))))
    (testing "片方しか測れず、測れた方がガード未満 → 機能停止として数える"
      (watch-once v s (t 5) "unknown" "--free-inode-percent" "2")
      (watch-once v s (t 6) (* 7 gib) "--free-inode-percent" "unknown")
      (is (= 5 (:consecutive (status s))))
      (is (true? (:measurement_ok (status s))))
      (is (fs/exists? (path-of v "INC-6"))))
    (testing "両方測れてどちらもガード以上 → 0 に戻す"
      (watch-once v s (t 7) (* 50 gib) "--free-inode-percent" "50")
      (is (= 0 (:consecutive (status s))))
      (is (true? (:measurement_ok (status s)))))))

(deftest watch-filing-failure-is-visible-and-retried
  (let [v (vault 5) s (str (fs/create-temp-dir)) tickets (fs/path v "Incidents/Tickets") away (fs/path v "Incidents/Tickets.away")]
    ;; 記録の置き場を「ディレクトリではないもの」に差し替えて起票を失敗させる
    (fs/move tickets away) (spit (str tickets) "not a dir")
    (doseq [m (range 5)] (watch-once v s (t m) (* 7 gib)))
    (let [st (status s)]
      (is (false? (:last_file_ok st)) "失敗が状態に出る")
      (is (true? (:blocked st)))
      (is (not (str/blank? (:last_error st)))))
    (fs/delete tickets) (fs/move away tickets)
    (testing "失敗の後は 10 分待たずに次の回でやり直す"
      (watch-once v s (t 5) (* 7 gib))
      (is (true? (:last_file_ok (status s))))
      (is (fs/exists? (path-of v "INC-6"))))))

(deftest watch-failure-then-recovery-does-not-stay-failing
  ;; 仕様 7.3: 起票に失敗したまま空きが戻ったら last_file_ok を空にし、last_unfiled_at を書く
  (let [v (vault 5) s (str (fs/create-temp-dir)) tickets (fs/path v "Incidents/Tickets") away (fs/path v "Incidents/Tickets.away")]
    (fs/move tickets away) (spit (str tickets) "not a dir")
    (doseq [m (range 5)] (watch-once v s (t m) (* 7 gib)))
    (is (false? (:last_file_ok (status s))))
    (is (nil? (:last_unfiled_at (status s))) "続いている間は書かない")
    (watch-once v s (t 6) (* 20 gib))
    (let [st (status s)]
      (is (false? (:blocked st)))
      (is (nil? (:last_file_ok st)) "失敗のまま残さない")
      (is (= (t 6) (:last_unfiled_at st)))
      (is (not (str/blank? (:last_error st))) "理由は残す"))
    (watch-once v s (t 7) (* 20 gib))
    (is (= (t 6) (:last_unfiled_at (status s))) "戻った時刻は動かさない")
    (is (nil? (:last_file_ok (status s))))
    (fs/delete tickets) (fs/move away tickets)
    (testing "次の機能停止で起票が成功すれば true。前の未起票の時刻は履歴として残る"
      (doseq [m (range 10 15)] (watch-once v s (t m) (* 7 gib)))
      (is (true? (:last_file_ok (status s))))
      (is (fs/exists? (path-of v "INC-6")))
      (is (= (t 6) (:last_unfiled_at (status s))))))
  (testing "起票が成功していれば、戻っても last_unfiled_at は書かない"
    (let [v (vault 5) s (str (fs/create-temp-dir))]
      (doseq [m (range 5)] (watch-once v s (t m) (* 7 gib)))
      (watch-once v s (t 6) (* 20 gib))
      (is (true? (:last_file_ok (status s))))
      (is (nil? (:last_unfiled_at (status s)))))))

;; ---- 13.2 開始を待たされる票がある（soft 段階でも機能停止） ----

(def waiting {:stage "soft" :waiting ["BOXP-1"]})

(deftest watch-start-guard-files-once
  (let [v (vault 5) s (str (fs/create-temp-dir))]
    (testing "空き 15GiB で BOXP-1 が 4 回待つ → まだ起票しない。5 回目で 1 件"
      (binding [*guard* waiting]
        (doseq [m (range 4)] (watch-once v s (t m) (* 15 gib)))
        (is (= 4 (:consecutive (status s))))
        (is (not (fs/exists? (path-of v "INC-6"))))
        (watch-once v s (t 4) (* 15 gib)))
      (is (= key ((fm v "INC-6") "dedupe_key")))
      (is (str/includes? (text v "INC-6") "BOXP-1"))
      (is (true? (:start_guard_ok (status s)))))
    (testing "Hermes も検知 → 同じ記録に合流"
      (is (= "merged INC-6" (out (auto v (t 10) "hermes")))))
    (testing "7GiB へ下がっても同じ記録"
      (binding [*guard* (assoc waiting :stage "hard")] (doseq [m (range 11 17)] (watch-once v s (t m) (* 7 gib))))
      (is (= ["INC-6.md"] (filter #(re-matches #"INC-([6-9]|\d\d)\.md" %) (map (comp str fs/file-name) (fs/list-dir (fs/path v "Incidents/Tickets")))))))
    (testing "待つ票が無くなる → 0。記録は閉じない"
      (watch-once v s (t 17) (* 20 gib))
      (is (= [0 false] ((juxt :consecutive :blocked) (status s))))
      (is (= "" ((fm v "INC-6") "closed"))))))

(deftest watch-start-guard-short-wait-does-not-file
  (let [v (vault 5) s (str (fs/create-temp-dir))]
    (binding [*guard* waiting] (doseq [m (range 3)] (watch-once v s (t m) (* 15 gib))))
    (watch-once v s (t 3) (* 15 gib))
    (is (= 0 (:consecutive (status s))) "空き 15GiB のままでも、待つ票が無ければ止まっていない")
    (is (not (fs/exists? (path-of v "INC-6"))))))

(deftest watch-start-guard-unknown
  (doseq [[label g] {"無い" nil "読めない" "{" "配列" "[]" "判定できない回" (assoc waiting :decided false)
                     "5 分より古い" (assoc waiting :heartbeat "2026-11-28T09:50:00Z") "時刻が無い" (assoc waiting :heartbeat nil)
                     "未来の時刻" (assoc waiting :heartbeat "2026-11-28T12:00:00Z") "待つ票が読めない" {:waiting "BOXP-1"}}]
    (testing label
      (let [v (vault 5) s (str (fs/create-temp-dir))]
        (binding [*guard* waiting] (doseq [m (range 4)] (watch-once v s (t m) (* 15 gib))))
        (binding [*guard* g] (doseq [m (range 4 7)] (watch-once v s (t m) (* 15 gib))))
        (is (= [4 false true] ((juxt :consecutive :start_guard_ok :measurement_ok) (status s))) "停止とも正常とも見なさない")
        (is (not (fs/exists? (path-of v "INC-6"))))
        (testing "実測がガード未満なら、それだけで停止"
          (binding [*guard* g] (watch-once v s (t 7) (* 7 gib)))
          (is (fs/exists? (path-of v "INC-6")))))))
  (testing "起票の後に不明になっても、やり直しの起票はしない"
    (let [v (vault 5) s (str (fs/create-temp-dir))]
      (binding [*guard* waiting] (doseq [m (range 5)] (watch-once v s (t m) (* 15 gib))))
      (binding [*guard* nil] (watch-once v s (t 20) (* 15 gib)))
      (is (= ["created INC-6" true] ((juxt :last_result :blocked) (status s)))))))

(deftest watch-synthetic-ignores-the-real-guard
  (let [go (fn [& more]
             (let [v (vault 5) s (str (fs/create-temp-dir)) root (str (fs/create-temp-dir))]
               (spit (str (fs/path root "start-guard.json")) (json/generate-string (merge {:decided true :heartbeat (t 0)} waiting)))
               (json/parse-string
                (:out (apply p/shell {:out :string :extra-env {"INCIDENT_NOW" (t 0) "INCIDENT_CLI" cli "INCIDENT_WATCH_ROOT" root}}
                             "bb" watch "once" "--vault" v "--state-dir" s "--free-bytes" (str (* 50 gib)) "--free-inode-percent" "50" more)) true)))]
    (is (= 0 (:consecutive (go "--synthetic"))) "訓練は本番の待ち票を数えない")
    (is (= 1 (:consecutive (go))) "既定の場所は INCIDENT_WATCH_ROOT/start-guard.json")))

(deftest watch-synthetic
  (let [v (vault 5) s (str (fs/create-temp-dir))]
    (doseq [m (range 5)] (watch-once v s (t m) (* 7 gib) "--synthetic"))
    (is (fs/exists? (path-of v "SYN-2")))
    (is (not (fs/exists? (path-of v "INC-6"))))))

;; ---- 8.1 完了後の再発防止策は記録を開き直す ----

(deftest action-add-after-close-reopens
  (let [v (vault 5)]
    (auto v "2026-11-28T10:00:00Z" "runner")
    (run v "2026-11-28T10:30:00Z" "confirm" "INC-6" "--evidence" "確認")
    (run v "2026-11-28T11:00:00Z" "postmortem" "INC-6" "--waive" "--reason" "軽微")
    (is (zero? (:exit (run v "2026-11-28T11:10:00Z" "close" "INC-6"))))
    (is (= "Resolved" (lane-of v "INC-6")))
    (is (= "AI-1" (out (run v "2026-11-29T09:00:00Z" "action" "add" "INC-6" "--text" "後から分かった策" "--owner" "boxp" "--due" "2026-12-05"))))
    (let [f (fm v "INC-6")]
      (is (= "follow-up" (f "status")))
      (is (= "" (f "closed")))
      (is (= "" (f "resolved")))
      (is (= "1" (f "actions_open")))
      (is (= "2026-12-05" (f "actions_next_due"))))
    (is (= "Follow-up" (lane-of v "INC-6")))
    (is (str/includes? (text v "INC-6") "対応完了を取り消した"))
    (let [r (run v "2026-11-29T09:01:00Z" "close" "INC-6")]
      (is (not (zero? (:exit r))))
      (is (str/includes? (:err r) "AI-1")))
    (run v "2026-11-30T09:00:00Z" "action" "done" "INC-6" "AI-1" "--evidence" "e")
    (run v "2026-11-30T09:01:00Z" "action" "verify" "INC-6" "AI-1" "--evidence" "e")
    (is (zero? (:exit (run v "2026-11-30T09:02:00Z" "close" "INC-6"))))
    (is (= "2026-11-30T09:02:00Z" ((fm v "INC-6") "closed")))))

;; ---- 9 同じ vault の中の排他 ----

(deftest concurrent-auto-open-keeps-every-record
  (dotimes [_ 3]
    (let [v (vault 5) n 24
          procs (doall (for [i (range n)]
                         (p/process {:out :string :err :string :extra-env {"INCIDENT_NOW" "2026-11-28T10:00:00Z"}}
                                    "bb" cli "auto-open" "--source" "runner" "--detector" "d" "--key" (str "svc-" i "/down")
                                    "--service" (str "svc-" i) "--title" (str "停止 " i) "--evidence" "e" "--vault" v)))
          rs (mapv deref procs)
          ids (map #(second (re-matches #"created (INC-\d+)" (str/trim (:out %)))) rs)]
      (is (every? #(zero? (:exit %)) rs) (str (map :err rs)))
      (is (= n (count (set ids))) "番号は全部違う")
      (is (every? some? ids))
      (is (= (set (map #(str "svc-" % "/down") (range n))) (set (map #((fm v %) "dedupe_key") (remove nil? ids)))) "どの key の記録も残る")
      (is (= n (count (re-seq #"\[\[Incidents/Tickets/INC-" (board v)))) "カードも全部ある"))))

(deftest lock-timeout-writes-nothing
  (let [v (vault 5) lock (fs/path v "Incidents/.incident.lock")
        ch (java.nio.channels.FileChannel/open lock (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE]))
        _ (.lock ch)
        r (p/shell {:out :string :err :string :continue true :extra-env {"INCIDENT_NOW" "2026-11-28T10:00:00Z" "INCIDENT_LOCK_TIMEOUT_SECONDS" "1"}}
                   "bb" cli "auto-open" "--source" "runner" "--detector" "d" "--key" key "--service" "s" "--title" "t" "--evidence" "e" "--vault" v)]
    (.close ch)
    (is (not (zero? (:exit r))))
    (is (str/includes? (:err r) "ロック"))
    (is (not (fs/exists? (path-of v "INC-6"))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
