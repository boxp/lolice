#!/usr/bin/env bb
;; BOXP-769: lolice の障害記録 CLI（仕様: Obsidian Projects/lolice-incident-recovery/spec.md 3 章、
;; 手順: Incidents/Runbooks/incident-response-dora.md）。
;; 障害中の手入力を減らすため、時刻は既定で今、原因の配備は Argo CD の同期記録から引く。
;; 書くのは vault の Incidents/ だけ。Argo CD は kubectl get で読むだけ。
;;
;;   bb incident.bb open --service S --title T [--key K] [--severity sev3] [--started-at T] [--detected-at T]
;;                       --evidence E [--synthetic] [--force]
;;   bb incident.bb cause ID --kind deployment --app A [--revision R --at T] --evidence E
;;   bb incident.bb cause ID --kind non_deployment|unknown --evidence E
;;   bb incident.bb recover ID --action A [--at T] --evidence E
;;   bb incident.bb confirm ID [--at T] --evidence E
;;   bb incident.bb correct ID FIELD VALUE --reason R
;;   bb incident.bb duplicate ID --of INC-M --reason R
;; BOXP-785（仕様 7・8 章）:
;;   bb incident.bb auto-open --source runner|hermes|daily --detector D --key K --service S --title T --evidence E
;;                            [--detected-at T] [--writer workspace|hermes] [--synthetic]
;;       → `created ID` / `merged ID` / `known ID`（同じ key の未解消の記録は 1 件にまとめる）
;;   bb incident.bb ack ID --owner O --note N
;;   bb incident.bb postmortem ID --note "[[ノート]]" | --waive --reason R
;;   bb incident.bb action add ID --text T --owner O --due YYYY-MM-DD [--ticket BOXP-N]
;;   bb incident.bb action done|verify ID AI-n --evidence E
;;   bb incident.bb action drop ID AI-n --reason R
;;   bb incident.bb close ID
;; BOXP-800（仕様 11 章）:
;;   bb incident.bb handoff [--synthetic --only SYN-N] [--assignee A] [--lane L] [--state-dir DIR]
;;       → 未完了の記録を Task Board の対応票に結び付ける（票を探す・拾う・起票する、記録に response_ticket と初動）。
;;         復旧操作・解消の確認・完了はしない。env: INCIDENT_TASK_BOARD_CLI、INCIDENT_HANDOFF_ASSIGNEE、INCIDENT_HANDOFF_MAX_TICKETS
;; 共通: --vault DIR（既定 $CODEX_TASK_BOARD_VAULT、無ければ ~/Documents/obsidian-headless/BOXP）
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(defn die [& xs] (binding [*out* *err*] (println (str/join " " xs))) (System/exit 1))

(defn parse-args [args]
  (loop [[a & more :as xs] args pos [] opts {}]
    (cond (empty? xs) [pos opts]
          (#{"--synthetic" "--force" "--waive"} a) (recur more pos (assoc opts (keyword (subs a 2)) true))
          (str/starts-with? a "--") (if (seq more)
                                      (recur (rest more) pos (assoc opts (keyword (subs a 2)) (first more)))
                                      (die "値がない:" a))
          :else (recur more (conj pos a) opts))))

(def recovery-kinds #{"rollback" "revert" "hotfix" "forward_fix" "restart" "manual_op" "self_healed" "external" "unknown"})
(def cause-kinds #{"deployment" "non_deployment" "unknown"})
(def time-fields #{"started" "detected" "cause_deployed_at" "recovery_at" "impact_resolved"})
(def correctable
  (into time-fields #{"detected_evidence" "dedupe_key" "service" "severity" "cause" "cause_app" "cause_revision"
                      "cause_evidence" "recovery" "recovery_evidence" "impact_resolved_evidence" "duplicate_of"}))

(defn fmt-instant [^java.time.Instant i] (str (.truncatedTo i java.time.temporal.ChronoUnit/SECONDS)))

(defn parse-time
  "UTC。ISO-8601 か従来の 'YYYY-MM-DD HH:mm'（UTC）。読めなければ nil。"
  [s]
  (let [s (str/trim (or s ""))]
    (or (try (java.time.Instant/parse s) (catch Exception _ nil))
        (try (.toInstant (java.time.OffsetDateTime/parse s)) (catch Exception _ nil))
        (try (-> (java.time.LocalDateTime/parse s (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm"))
                 (.toInstant java.time.ZoneOffset/UTC))
             (catch Exception _ nil)))))

(defn now-str [] (or (System/getenv "INCIDENT_NOW") (fmt-instant (java.time.Instant/now))))

(defn time-arg [v what]
  (if (or (nil? v) (= v "now"))
    (now-str)
    (or (some-> (parse-time v) fmt-instant) (die "読めない時刻:" what v))))

(defn need [opts k what] (let [v (some-> (get opts k) str/trim)] (if (str/blank? v) (die what "が要る（--" (name k) "）") v)))

(defn one-line [s] (str/trim (str/replace (str s) #"[\r\n]+" " ")))
(defn q [s] (json/generate-string (one-line s)))

;; ---- files ----

(defn paths [vault]
  {:tickets (fs/path vault "Incidents/Tickets")
   :synthetic (fs/path vault "Incidents/Synthetic")
   :board (fs/path vault "Incidents/Incident Board.md")})

(defn file-of [vault id]
  (let [{:keys [tickets synthetic]} (paths vault)]
    (cond (re-matches #"INC-\d+" id) (fs/path tickets (str id ".md"))
          (re-matches #"SYN-\d+" id) (fs/path synthetic (str id ".md"))
          :else (die "ID の形が違う:" id))))

(defn split-doc [text]
  (if-let [[_ head rest] (re-matches #"(?s)---\n(.*?)\n---\n?(.*)" text)]
    [(str/split-lines head) rest]
    (die "frontmatter が読めない")))

(defn yaml-scalar
  "frontmatter の値 1 つを読む（仕様 2 章 0、収集側 server.py yaml_scalar と同じ決まり）。
  YAML の空値（'' \"\" null ~ コメントだけ）は空欄。それ以外の解釈しない書き方は元の文字列のまま（空とは見なさない）。"
  [raw]
  (let [v (str/trim raw)]
    (cond
      (str/starts-with? v "\"") (or (try (let [x (json/parse-string (str/replace v #"\s+#.*$" ""))]
                                           (when (string? x) (str/trim x)))
                                         (catch Exception _ nil))
                                       v)
      (str/starts-with? v "'") (if-let [[_ x] (re-matches #"'((?:[^']|'')*)'\s*(?:#.*)?" v)]
                                 (str/trim (str/replace x "''" "'"))
                                 v)
      (str/starts-with? v "#") ""
      :else (let [v (str/trim (first (str/split v #"\s#" 2)))]
              (if (#{"" "~" "null" "Null" "NULL"} v) "" v)))))

(defn fm-map [lines]
  (into {} (for [l lines :let [[_ k v] (re-matches #"([A-Za-z_]+):\s?(.*)" l)] :when k]
             [k (yaml-scalar v)])))

(defn read-incident
  "書き換える記録を読む。incident/v1 以外（INC-1〜5 などの legacy）は書き換えない。"
  [vault id]
  (let [f (file-of vault id)]
    (when-not (fs/exists? f) (die "記録が無い:" id))
    (let [[lines body] (split-doc (slurp (str f))) m (fm-map lines)]
      (when-not (= "incident/v1" (m "schema"))
        (die "incident/v1 ではない記録は書き換えない（legacy）:" id))
      {:file f :lines lines :body body :fm m})))

(defn set-fields [lines kvs]
  (reduce (fn [lines [k v]]
            (let [line (str k ": " v)
                  i (first (keep-indexed (fn [i l] (when (re-matches (re-pattern (str k ":.*")) l) i)) lines))]
              (if i (assoc lines i line) (conj lines line))))
          (vec lines) kvs))

(defn append-under [body heading line]
  (let [h (str "## " heading)]
    (if-let [i (str/index-of body h)]
      (let [after (+ i (count h))
            nxt (or (str/index-of body "\n## " after) (count body))
            section (str/trimr (subs body after nxt))]
        (str (subs body 0 after) (if (str/blank? section) "\n" section) "\n" line "\n" (subs body nxt)))
      (str (str/trimr body) "\n\n" h "\n\n" line "\n"))))

(defn write-incident! [{:keys [file lines body]} kvs & {:keys [timeline notes]}]
  (let [body (cond-> body timeline (append-under "Timeline" (str "- " timeline))
                     notes (append-under "Notes" (str "- " notes)))]
    (spit (str file) (str "---\n" (str/join "\n" (set-fields lines kvs)) "\n---\n" body))))

;; ---- board ----

(def lane-of-status {"reported" "Reported" "triage" "Triage" "mitigating" "Mitigating" "monitoring" "Monitoring"
                     "follow-up" "Follow-up" "resolved" "Resolved"})

(defn move-card! [vault id status card]
  (let [b (str (:board (paths vault)))]
    (when (and (str/starts-with? id "INC-") (fs/exists? b))
      (let [text (slurp b)
            pat (re-pattern (str "(?m)^- \\[ \\] \\[\\[Incidents/Tickets/" id "\\|.*\\n?"))
            old (re-find pat text)
            card (or card (some-> old str/trim (str/replace #"status::\S+" (str "status::" status))))
            text (str/replace text pat "")
            h (str "## " (lane-of-status status) "\n")
            i (str/index-of text h)]
        (when (and card i)
          (let [at (+ i (count h))]
            (spit b (str (subs text 0 at) "\n" card "\n" (subs text at)))))))))

(defn card-status
  "Board のカードに書いてある status（カードや Board が無ければ nil）。"
  [vault id]
  (let [b (str (:board (paths vault)))]
    (when (and (str/starts-with? id "INC-") (fs/exists? b))
      (some->> (re-find (re-pattern (str "(?m)^- \\[ \\] \\[\\[Incidents/Tickets/" id "\\|.*$")) (slurp b))
               (re-find #"status::(\S+)") second))))

(defn ensure-card!
  "Board にカードが無ければ、記録の欄から作って今の status のレーンに置く（別の vault で起票され、Board の同期が遅れた・欠けた場合）。"
  [vault id]
  (let [b (str (:board (paths vault)))]
    (when (and (str/starts-with? id "INC-") (fs/exists? b)
               (not (str/includes? (slurp b) (str "[[Incidents/Tickets/" id "|"))))
      (let [{:keys [fm body]} (read-incident vault id)
            title (or (some->> (re-find (re-pattern (str "(?m)^# " id ": (.*)$")) body) second one-line) id)
            status (fm "status")]
        (move-card! vault id status
                    (str "- [ ] [[Incidents/Tickets/" id "|" id ": " title "]] #incident status::" status " severity::"
                         (fm "severity") " service::" (fm "service")))))))

;; ---- argocd ----

(defn argocd-app [app]
  (if-let [f (System/getenv "INCIDENT_ARGOCD_JSON")]
    (json/parse-string (slurp f) true)
    (let [r (p/shell {:out :string :err :string :continue true} "kubectl" "get" "applications.argoproj.io" app "-n" "argocd" "-o" "json")]
      (when-not (zero? (:exit r)) (die "Argo CD の Application を読めない:" app (:err r)))
      (json/parse-string (:out r) true))))

(defn cause-deployment
  "影響開始（無ければ検知）以前で最も新しい同期記録。"
  [app before]
  (let [b (parse-time before)
        hs (->> (get-in (argocd-app app) [:status :history])
                (keep (fn [h] (when-let [t (parse-time (:deployedAt h))] (assoc h :inst t))))
                (filter #(not (.isAfter ^java.time.Instant (:inst %) b)))
                (sort-by :inst))]
    (or (last hs) (die "影響開始より前の同期記録が Argo CD に残っていない（--revision と --at で指定する）:" app))))

;; ---- commands ----

(defn resolved?
  "解消済み（仕様 3 章、収集側の recovered と同じ）: impact_resolved が時刻として読め、根拠が空でない。"
  [m]
  (and (some? (parse-time (m "impact_resolved"))) (not (str/blank? (m "impact_resolved_evidence")))))

(defn refuse-if-duplicate!
  "重複として閉じた記録には recover・confirm を書かない（仕様 3 章）。"
  [inc id]
  (let [of ((:fm inc) "duplicate_of")]
    (when-not (str/blank? of)
      (die id "は" of "の重複として閉じている（duplicate_of）。先に correct" id "duplicate_of \"\" --reason R で外す"))))

(defn ids-in [dir prefix]
  (if (fs/exists? dir)
    (keep #(some->> (re-matches (re-pattern (str prefix "-(\\d+)\\.md")) (fs/file-name %)) second parse-long) (fs/list-dir dir))
    []))

(def writers #{"workspace" "hermes"})

(defn writer-of [opts]
  (let [w (or (:writer opts) (System/getenv "INCIDENT_WRITER") "workspace")]
    (if (writers w) w (die "書く側が違う（workspace / hermes）:" w))))

(defn next-id
  "次の番号（仕様 7.2）: 二つの vault が同じ番号を作らないよう、workspace は次の偶数、hermes は次の奇数。"
  [dir prefix writer]
  (let [n (inc (reduce max 0 (ids-in dir prefix)))
        want-even? (= writer "workspace")]
    (if (= want-even? (even? n)) n (inc n))))

(defn open! [vault opts]
  (let [service (need opts :service "service") title (one-line (need opts :title "題"))
        evidence (need opts :evidence "検知の根拠") key (or (:key opts) service)
        {:keys [tickets synthetic]} (paths vault)
        syn? (:synthetic opts)
        dir (if syn? synthetic tickets) prefix (if syn? "SYN" "INC")
        detected (time-arg (:detected-at opts) "--detected-at")
        started (when (:started-at opts) (time-arg (:started-at opts) "--started-at"))
        severity (or (:severity opts) "sev3")]
    (when-not (:force opts)
      ;; 本番と合成事例は別々に重複を確かめる（合成事例が本番の記録を妨げない）
      (doseq [f (if (fs/exists? dir) (fs/list-dir dir) [])
              :when (re-matches (re-pattern (str prefix "-\\d+\\.md")) (fs/file-name f))
              :let [m (fm-map (first (split-doc (slurp (str f)))))]
              :when (and (= "incident/v1" (m "schema")) (= key (m "dedupe_key"))
                         (str/blank? (m "duplicate_of"))
                         (not (resolved? m)))]
        (die "同じ dedupe_key の未解消の記録がある:" (str/replace (fs/file-name f) #"\.md$" "")
             "（同じ障害ならそちらに追記する。別の障害なら --force）")))
    (let [n (next-id dir prefix (writer-of opts)) id (str prefix "-" n)
          fields [["id" id] ["type" "incident"] ["schema" "incident/v1"] ["status" "reported"] ["severity" severity]
                  ["service" service] ["dedupe_key" key] ["commander" "boxp"] ["assignee" "boxp"] ["reporter" "boxp"]
                  ["started" (or started "")] ["detected" detected] ["detected_evidence" (q evidence)]
                  ["cause" "unknown"] ["cause_app" ""] ["cause_revision" ""] ["cause_deployed_at" ""] ["cause_evidence" ""]
                  ["recovery" ""] ["recovery_at" ""] ["recovery_evidence" ""]
                  ["impact_resolved" ""] ["impact_resolved_evidence" ""] ["duplicate_of" ""]
                  ["synthetic" (if syn? "true" "false")] ["resolved" ""] ["repo" "boxp/lolice"]
                  ;; BOXP-785: 検知元と起票後の流れ（仕様 7・8 章）
                  ["detected_by" (or (:source opts) "")] ["auto" (if (:auto opts) "true" "false")]
                  ["detector" (or (some-> (:detector opts) one-line) "")]
                  ["acknowledged" ""] ["postmortem" ""] ["postmortem_at" ""]
                  ["actions_open" "0"] ["actions_unverified" "0"] ["actions_next_due" ""] ["closed" ""]
                  ;; BOXP-800: 対応票（仕様 11 章）
                  ["response_ticket" ""]]
          body (str "\n# " id ": " title "\n\n## Summary\n\n" title "\n\n## Impact\n\n- Affected service: " service
                    "\n- User-visible symptom:\n\n## Timeline\n\n- " detected ": 検知（" (one-line evidence) "）\n"
                    (when started (str "- " started ": 影響開始\n"))
                    "\n## Verification\n\n- 利用者影響の解消は `confirm` で根拠とともに記録する（アラートの resolved だけでは確定しない）\n"
                    "\n## Root Cause\n\nTBD\n\n## Follow-up Tasks\n\n## Links\n\n- Board: [[Incidents/Incident Board]]\n"
                    "- Runbook: [[Incidents/Runbooks/incident-response-dora]]\n\n## Notes\n\n")]
      (fs/create-dirs dir)
      ;; 無いときだけ作る（既にある番号には上書きしない。仕様 9 章の排他の二重の守り）
      (when (fs/exists? (fs/path dir (str id ".md"))) (die "同じ番号の記録が既にある（上書きしない）:" id))
      (spit (str (fs/path dir (str id ".md")))
            (str "---\n" (str/join "\n" (for [[k v] fields] (str k ": " v))) "\ntags:\n  - incident\n---\n" body))
      (when-not syn?
        (move-card! vault id "reported"
                    (str "- [ ] [[Incidents/Tickets/" id "|" id ": " title "]] #incident status::reported severity::"
                         severity " service::" service)))
      (when-not (:quiet opts) (println id))
      id)))

(defn cause! [vault id opts]
  (let [inc (read-incident vault id) kind (need opts :kind "原因の種類")
        evidence (need opts :evidence "原因の根拠")]
    (when-not (cause-kinds kind) (die "原因の種類が違う:" kind (sort cause-kinds)))
    (if (= kind "deployment")
      (let [app (need opts :app "原因の Argo CD app")
            [rev at extra] (if (:at opts)
                             [(need opts :revision "revision") (time-arg (:at opts) "--at") nil]
                             (let [before (let [s ((:fm inc) "started")] (if (str/blank? s) ((:fm inc) "detected") s))
                                   h (cause-deployment app before)]
                               [(:revision h) (fmt-instant (:inst h)) (str "argocd history id=" (:id h))]))
            ev (str evidence (when extra (str "; " extra)))]
        (write-incident! inc [["cause" "deployment"] ["cause_app" app] ["cause_revision" rev]
                              ["cause_deployed_at" at] ["cause_evidence" (q ev)]]
                         :timeline (str (now-str) ": 原因 = 配備 " app "@" rev "（deployedAt " at "、" (one-line ev) "）")))
      (write-incident! inc [["cause" kind] ["cause_evidence" (q evidence)]]
                       :timeline (str (now-str) ": 原因 = " kind "（" (one-line evidence) "）")))))

(defn set-status [inc id vault status kvs & more]
  (apply write-incident! inc (conj (vec kvs) ["status" status]) more)
  (move-card! vault id status nil))

(defn recover! [vault id opts]
  (let [inc (doto (read-incident vault id) (refuse-if-duplicate! id)) action (need opts :action "復旧操作") evidence (need opts :evidence "復旧操作の根拠")
        at (time-arg (:at opts) "--at")]
    (when-not (recovery-kinds action) (die "復旧操作の種類が違う:" action (sort recovery-kinds)))
    (set-status inc id vault "mitigating" [["recovery" action] ["recovery_at" at] ["recovery_evidence" (q evidence)]]
                :timeline (str at ": 復旧操作 " action "（" (one-line evidence) "）。利用者影響の解消は未確認"))))

(defn confirm! [vault id opts]
  (let [inc (doto (read-incident vault id) (refuse-if-duplicate! id)) evidence (need opts :evidence "利用者影響の解消を確かめた根拠")
        at (time-arg (:at opts) "--at")]
    (set-status inc id vault "monitoring" [["impact_resolved" at] ["impact_resolved_evidence" (q evidence)]]
                :timeline (str at ": 利用者影響の解消を確認（" (one-line evidence) "）"))))

(defn fm-of-file
  "重複の確認用に frontmatter だけ読む。読めなければ nil（書き換えには使わない）。"
  [f]
  (when (fs/exists? f)
    (when-let [[_ head] (re-matches #"(?s)﻿?---\n(.*?)\n---\n?.*" (slurp (str f)))]
      (fm-map (str/split-lines head)))))

(defn check-duplicate-target!
  "重複は 1 段だけ（仕様 3 章）: 重複先は存在し、自分ではなく、それ自体が重複ではない。
  さらに、この記録を重複先にしている記録があれば、この記録は重複にできない（連鎖・循環を作らない）。"
  [vault id of]
  (when (= of id) (die "自分自身は重複先にできない"))
  (let [target (file-of vault of)]
    (when-not (fs/exists? target) (die "重複先の記録が無い:" of))
    ;; 外してよい重複先だけを許す（仕様 3 章、収集側と同じ許可リスト）: 同じ母集団（本番↔本番・合成↔合成）、
    ;; incident/v1（legacy は数えない記録なので指すと障害が 1 件も数えられなくなる）、それ自体が重複でない
    (when-not (= (subs id 0 3) (subs of 0 3)) (die "本番と合成事例をまたいで重複にはできない:" id "→" of))
    (let [m (fm-of-file target)]
      (when (nil? m) (die "重複先の記録が読めない:" of))
      (when-not (= "incident/v1" (m "schema")) (die "重複先が incident/v1 の記録ではない（legacy は数えないため指せない）:" of))
      (when-not (= (= "true" (m "synthetic")) (str/starts-with? id "SYN-"))
        (die "重複先の synthetic が この記録と違う:" of))
      (when-not (str/blank? (m "duplicate_of"))
        (die "重複先がそれ自体重複:" of "→" (m "duplicate_of") "（大もとの記録を重複先にする）"))))
  (let [{:keys [tickets synthetic]} (paths vault)
        pointing (for [dir [tickets synthetic] :when (fs/exists? dir)
                       f (fs/list-dir dir)
                       :when (re-matches #"(INC|SYN)-\d+\.md" (fs/file-name f))
                       :let [m (fm-of-file f)]
                       :when (and m (= id (str/trim (str (m "duplicate_of"))))) ]
                   (str/replace (fs/file-name f) #"\.md$" ""))]
    (when (seq pointing)
      (die "この記録を重複先にしている記録がある:" (str/join "," pointing) "（先にそちらの duplicate_of を直す）"))))

(defn status-from-fields
  "重複を外したときの status（仕様 3 章）: 確認と根拠あり → monitoring、復旧操作あり → mitigating、他 → reported。"
  [m]
  (cond (resolved? m) "monitoring"
        (not (str/blank? (m "recovery_at"))) "mitigating"
        :else "reported"))

(defn correct! [vault id [field value] opts]
  (let [inc (read-incident vault id) reason (need opts :reason "訂正の理由")]
    (when-not (correctable field) (die "直せない欄:" field (sort correctable)))
    (when (nil? value) (die "新しい値が要る"))
    (let [value (cond (time-fields field) (if (str/blank? value) "" (time-arg value field))
                      (= field "cause") (if (cause-kinds value) value (die "原因の種類が違う:" value))
                      (= field "recovery") (if (recovery-kinds value) value (die "復旧操作の種類が違う:" value))
                      (= field "duplicate_of") (let [v (str/trim value)]
                                                 (when-not (str/blank? v) (check-duplicate-target! vault id v))
                                                 v)
                      :else (one-line value))
          old (str ((:fm inc) field))
          stored (if (str/ends-with? field "_evidence") (q value) value)
          note (str (now-str) ": 訂正: " field " " (if (str/blank? old) "（空）" old) " → "
                    (if (str/blank? value) "（空）" value) "（" (one-line reason) "）")
          ;; 重複と status・カードを揃える（仕様 3 章）: 付ける → resolved、外す → 欄から決め直す
          status (when (= field "duplicate_of")
                   (cond (and (str/blank? old) (not (str/blank? value))) "resolved"
                         (and (not (str/blank? old)) (str/blank? value)) (status-from-fields (:fm inc))))]
      (if status
        (set-status inc id vault status [[field stored]] :notes note
                    :timeline (str (now-str) ": " (if (str/blank? value)
                                                     (str "重複を解除（" old " の重複ではない）、status を " status " に戻す")
                                                     (str value " の重複として閉じる"))
                                   "（" (one-line reason) "）"))
        (write-incident! inc [[field stored]] :notes note)))))

(defn duplicate! [vault id opts]
  (let [of (need opts :of "重複先") reason (need opts :reason "重複の理由")]
    (let [inc (read-incident vault id)]
      (check-duplicate-target! vault id of)
      (set-status inc id vault "resolved" [["duplicate_of" of]]
                  :timeline (str (now-str) ": " of " の重複として閉じる（" (one-line reason) "）")))))

;; ---- BOXP-785: 自動起票（仕様 7.2） ----

;; daily = 日次のアラート確認（BOXP-1161、仕様 12 章）。
(def sources #{"runner" "hermes" "daily"})

(defn open-records
  "母集団（本番／合成事例）の中で、同じ dedupe_key の未解消の v1 記録（重複として閉じたものは除く）。"
  [vault syn? key]
  (let [{:keys [tickets synthetic]} (paths vault)
        dir (if syn? synthetic tickets) prefix (if syn? "SYN" "INC")]
    (when (and (fs/exists? dir) (not (fs/directory? dir))) (die "記録の置き場がディレクトリではない:" (str dir)))
    (->> (if (fs/exists? dir) (fs/list-dir dir) [])
         (keep (fn [f]
                 (when-let [[_ n] (re-matches (re-pattern (str prefix "-(\\d+)\\.md")) (fs/file-name f))]
                   (let [m (fm-of-file f)]
                     (when (and m (= "incident/v1" (m "schema")) (= key (m "dedupe_key"))
                                (str/blank? (m "duplicate_of")) (not (resolved? m)))
                       {:id (str prefix "-" n) :n (parse-long n) :fm m})))))
         (sort-by (juxt #(or (some-> (parse-time ((:fm %) "detected")) .getEpochSecond) Long/MAX_VALUE) :n))
         vec)))

(defn by-set [s] (into (sorted-set) (remove str/blank? (map str/trim (str/split (str s) #",")))))

(defn pointers-to
  "同じ母集団の incident/v1 の記録のうち、duplicate_of で指している先 → 指している記録の ID（番号順）。
  付け替えの対象（仕様 7.2）。legacy・母集団違いが指しているものはもともと不正な重複なので含めない。"
  [vault syn?]
  (let [{:keys [tickets synthetic]} (paths vault)
        dir (if syn? synthetic tickets) prefix (if syn? "SYN" "INC")]
    (reduce (fn [acc [of id]] (update acc of (fnil conj []) id))
            {}
            (sort-by (fn [[_ id]] (parse-long (subs id 4)))
                     (for [f (if (fs/directory? dir) (fs/list-dir dir) [])
                           :let [[_ n] (re-matches (re-pattern (str prefix "-(\\d+)\\.md")) (fs/file-name f))
                                 m (when n (fm-of-file f))
                                 of (some-> m (get "duplicate_of") str str/trim)]
                           :when (and n (= "incident/v1" (m "schema")) (not (str/blank? of)))]
                       [of (str prefix "-" n)])))))

(def action-line-rx #"- \[([ x])\] (AI-\d+) (.*) owner::(\S+) due::(\d{4}-\d{2}-\d{2}) state::(open|done|verified|dropped)(.*)")

(defn carry-over
  "まとめるときの引き継ぎ（仕様 7.2）: 閉じる記録の担当・初動、復旧操作、原因、再発防止策を、残す記録へ写す内容を決める。
  今の時刻は使わない。返すのは {:body :kvs :status}（status は変えるときだけ）。"
  [canon-inc dups]
  (let [cm (:fm canon-inc)
        has (fn [k] (fn [d] (not (str/blank? ((:fm d) k)))))
        earliest (fn [k] (first (sort-by #(str ((:fm %) k)) (filter (has k) dups))))
        ack (when (str/blank? (cm "acknowledged")) (earliest "acknowledged"))
        rec (when (str/blank? (cm "recovery_at")) (earliest "recovery_at"))
        cause (when (#{"" "unknown"} (str (cm "cause")))
                (first (remove #(#{"" "unknown"} (str ((:fm %) "cause"))) dups)))
        add-line (fn [body line] (if (str/includes? body line) body (append-under body "Timeline" line)))
        body (cond-> (:body canon-inc)
               ack (add-line (str "- " ((:fm ack) "acknowledged") ": " (:id ack) " から担当・初動を引き継いだ（担当 " ((:fm ack) "assignee") "）"))
               cause (add-line (str "- " ((:fm cause) "detected") ": " (:id cause) " から原因を引き継いだ（" ((:fm cause) "cause") "）"))
               rec (add-line (str "- " ((:fm rec) "recovery_at") ": " (:id rec) " から復旧操作を引き継いだ（" ((:fm rec) "recovery") "）。利用者影響の解消は未確認")))
        body (reduce
              (fn [body d]
                (let [mine (keep #(re-matches action-line-rx %) (str/split-lines (:body d)))
                      fresh (remove (fn [[_ _ aid]]
                                      (let [mark (str " from::" (:id d) "/" aid)]
                                        (some #(str/ends-with? % mark) (str/split-lines body))))
                                    mine)]
                  (if (empty? fresh)
                    body
                    (let [base (reduce max 0 (keep #(some-> (re-matches action-line-rx %) (nth 2) (subs 3) parse-long)
                                                   (str/split-lines body)))
                          body (reduce (fn [body [i [_ box aid text owner due state more]]]
                                         (append-under body "Follow-up Tasks"
                                                       (str "- [" box "] AI-" (+ base i 1) " " text " owner::" owner " due::" due
                                                            " state::" state (str/trimr more) " from::" (:id d) "/" aid)))
                                       body (map-indexed vector fresh))]
                      (add-line body (str "- " ((:fm d) "detected") ": " (:id d) " から再発防止策 " (count fresh) " 件を引き継いだ"))))))
              body dups)
        copy (fn [d ks] (for [k ks :let [v (str ((:fm d) k))]] [k (if (str/ends-with? k "_evidence") (if (str/blank? v) "" (q v)) v)]))]
    {:body body
     :kvs (concat (when ack (copy ack ["acknowledged" "assignee"]))
                  (when rec (copy rec ["recovery" "recovery_at" "recovery_evidence"]))
                  (when cause (copy cause ["cause" "cause_app" "cause_revision" "cause_deployed_at" "cause_evidence"])))
     :status (cond rec "mitigating"
                   (and ack (= "reported" (cm "status"))) "triage")}))

(declare action-summary)

(defn reconcile!
  "同期前に二つの vault が別々に起票した記録を 1 件にまとめる。detected が最も早い記録（同じなら番号が小さい方）を残す。
  閉じる記録に書かれた対応は残す記録へ引き継ぐ。書く内容は記録の中の値だけから決め、今の時刻を使わない（両方の vault が同じ内容を書く）。
  閉じる記録を重複先にしている記録は、残す記録へ付け替えてから閉じる（指されているからといって残すと未解消が 2 件残り続ける）。
  書く順は 残す記録 → 付け替え → 閉じる記録（途中で止まっても、引き継ぎ前に閉じた記録や連鎖を作らない。やり直しても二重に写さない）。"
  [vault syn? key]
  (let [[canon & others] (open-records vault syn? key)]
    (when (seq others)
      (let [pointers (pointers-to vault syn?)
            dups (vec (for [d others] (merge d (read-incident vault (:id d)))))
            cid (:id canon)]
        (when (seq dups)
          (let [inc (read-incident vault cid)
                union (str/join "," (reduce into (by-set ((:fm canon) "detected_by")) (map #(by-set ((:fm %) "detected_by")) dups)))
                body (reduce (fn [body d]
                               (let [line (str "- " ((:fm d) "detected") ": " (:id d) "（" (str/join "," (by-set ((:fm d) "detected_by"))) "）の検知を合流")]
                                 (if (str/includes? body line) body (append-under body "Timeline" line))))
                             (:body inc) dups)
                {:keys [body kvs status]} (carry-over (assoc inc :body body) dups)]
            (write-incident! (assoc inc :body body)
                             (concat [["detected_by" union]] kvs (action-summary body) (when status [["status" status]])))
            (when status (ensure-card! vault cid) (move-card! vault cid status nil))))
        (doseq [d dups, pid (pointers (:id d)) :when (not= pid cid)]
          (let [p (read-incident vault pid)
                line (str "- " ((:fm d) "detected") ": 重複先を " (:id d) " から " cid " に付け替えた（" (:id d) " を " cid " にまとめたため）")]
            (write-incident! (assoc p :body (append-under (:body p) "Timeline" line)) [["duplicate_of" cid]])))
        (doseq [d dups]
          (let [line (str "- " ((:fm d) "detected") ": " cid " と同じ障害としてまとめた（同じ dedupe_key の起票が同期前に重なった）")]
            (write-incident! (assoc d :body (append-under (:body d) "Timeline" line))
                             [["duplicate_of" cid] ["status" "resolved"]])
            (move-card! vault (:id d) "resolved" nil)))))))

(defn auto-open! [vault opts]
  (let [source (need opts :source "入口") detector (need opts :detector "検知器") key (need opts :key "dedupe_key")
        evidence (need opts :evidence "検知の根拠") syn? (boolean (:synthetic opts))]
    (need opts :service "service") (need opts :title "題") (writer-of opts)
    (when-not (sources source) (die "入口が違う（runner / hermes / daily）:" source))
    (reconcile! vault syn? key)
    (if-let [c (first (open-records vault syn? key))]
      (let [have (by-set ((:fm c) "detected_by"))]
        (ensure-card! vault (:id c))
        (if (have source)
          (println "known" (:id c))
          (do (write-incident! (read-incident vault (:id c)) [["detected_by" (str/join "," (conj have source))]]
                               :timeline (str (now-str) ": " source " も検知（" (one-line detector) ": " (one-line evidence) "）"))
              (println "merged" (:id c)))))
      (println "created" (open! vault (assoc opts :force true :quiet true :auto true
                                            :evidence (str (one-line detector) ": " evidence)))))))

;; ---- BOXP-785: 起票後の流れ（仕様 8 章） ----

(defn ack! [vault id opts]
  (let [inc (read-incident vault id) owner (one-line (need opts :owner "担当")) note (need opts :note "初動の方針")
        at (now-str) status ((:fm inc) "status")
        kvs [["acknowledged" at] ["assignee" owner]]
        timeline (str at ": 初動 担当 " owner "（" (one-line note) "）")]
    (if (= status "reported")
      (set-status inc id vault "triage" kvs :timeline timeline)
      (write-incident! inc kvs :timeline timeline))))

(defn postmortem! [vault id opts]
  (let [inc (doto (read-incident vault id) (refuse-if-duplicate! id)) at (now-str)]
    (when-not (resolved? (:fm inc)) (die "利用者影響の解消の確認（confirm）が先:" id))
    (if (:waive opts)
      (let [reason (need opts :reason "見送りの理由")]
        (set-status inc id vault "follow-up" [["postmortem" "waived"] ["postmortem_at" at]]
                    :timeline (str at ": ポストモーテムは見送り（" (one-line reason) "）")))
      (let [note (one-line (need opts :note "ポストモーテムのノート"))]
        (set-status inc id vault "follow-up" [["postmortem" (q note)] ["postmortem_at" at]]
                    :timeline (str at ": ポストモーテム " note))))))

(def action-line #"- \[([ x])\] (AI-\d+) (.*) owner::(\S+) due::(\d{4}-\d{2}-\d{2}) state::(open|done|verified|dropped)(.*)")

(defn actions [body]
  (keep (fn [l] (when-let [[_ _ aid text owner due state] (re-matches action-line l)]
                  {:id aid :text text :owner owner :due due :state state}))
        (str/split-lines body)))

(defn action-summary [body]
  (let [as (actions body) pending (filter #(#{"open" "done"} (:state %)) as)]
    [["actions_open" (str (count (filter #(= "open" (:state %)) as)))]
     ["actions_unverified" (str (count (filter #(= "done" (:state %)) as)))]
     ["actions_next_due" (or (first (sort (map :due pending))) "")]]))

(defn write-actions! [inc body timeline]
  (write-incident! (assoc inc :body body) (action-summary body) :timeline timeline))

(defn action! [vault [sub id aid] opts]
  (let [inc (doto (read-incident vault (or id (die "ID が要る"))) (refuse-if-duplicate! id)) body (:body inc) at (now-str)]
    (case sub
      "add" (let [text (str/replace (one-line (need opts :text "再発防止策の内容")) "::" ":")
                  owner (need opts :owner "担当") due (need opts :due "期限")
                  n (+ 1 (reduce max 0 (map #(parse-long (subs (:id %) 3)) (actions body)))) new-id (str "AI-" n)]
              (when-not (re-matches #"\S+" owner) (die "担当に空白は使えない:" owner))
              (when-not (and (re-matches #"\d{4}-\d{2}-\d{2}" due) (try (java.time.LocalDate/parse due) (catch Exception _ nil)))
                (die "期限は YYYY-MM-DD:" due))
              (when-let [t (:ticket opts)] (when-not (re-matches #"[A-Z]+-\d+" t) (die "票の形が違う:" t)))
              (let [body (append-under body "Follow-up Tasks"
                                       (str "- [ ] " new-id " " text " owner::" owner " due::" due " state::open"
                                            (when-let [t (:ticket opts)] (str " ticket::[[Tickets/" t "|" t "]]"))))
                    timeline (str at ": 再発防止策 " new-id " を追加（担当 " owner "、期限 " due "）")]
                (if (str/blank? ((:fm inc) "closed"))
                  (write-actions! inc body timeline)
                  ;; 完了した記録に足したら開き直す（仕様 8.1）: closed のままだと未実施の策が催促されない
                  (set-status (assoc inc :body body) id vault "follow-up"
                              (into [["closed" ""] ["resolved" ""]] (action-summary body))
                              :timeline (str timeline "。対応完了を取り消した（完了後に再発防止策が足されたため Follow-up に戻す）"))))
              (println new-id))
      ("done" "verify" "drop")
      (let [a (or (first (filter #(= aid (:id %)) (actions body))) (die "再発防止策が無い:" aid))
            [from to why word] (case sub
                                 "done" [#{"open"} "done" (need opts :evidence "実施の根拠") "実施"]
                                 "verify" [#{"done"} "verified" (need opts :evidence "実施検証の根拠") "実施検証"]
                                 "drop" [#{"open" "done"} "dropped" (need opts :reason "やめる理由") "取りやめ"])]
        (when-not (from (:state a))
          (die aid "は" (:state a) "なので" sub "できない" (when (= sub "verify") "（先に action done）")))
        (let [lines (map (fn [l] (if-let [[_ _ lid] (re-matches action-line l)]
                                   (if (= lid aid)
                                     (-> l (str/replace-first #"state::\w+" (str "state::" to))
                                         (str/replace-first #"^- \[[ x]\]" (if (#{"verified" "dropped"} to) "- [x]" "- [ ]")))
                                     l)
                                   l))
                         (str/split body #"\n" -1))]
          (write-actions! inc (str/join "\n" lines) (str at ": 再発防止策 " aid " " word "（" (one-line why) "）"))))
      (die "使い方: action (add|done|verify|drop) ID ..."))))

(defn close! [vault id _opts]
  (let [inc (doto (read-incident vault id) (refuse-if-duplicate! id)) m (:fm inc) at (now-str)
        pending (filter #(#{"open" "done"} (:state %)) (actions (:body inc)))
        missing (remove nil? [(when-not (resolved? m) "利用者影響の解消の確認（confirm）")
                              (when (str/blank? (m "postmortem")) "ポストモーテム（postmortem、見送りは --waive --reason）")
                              (when (seq pending)
                                (str "再発防止策の実施検証（" (str/join "," (map #(str (:id %) "=" (:state %)) pending)) "）"))])]
    (when (seq missing) (die id "はまだ閉じられない。足りないもの:" (str/join " / " missing)))
    (set-status inc id vault "resolved" [["closed" at] ["resolved" at]]
                :timeline (str at ": 対応完了（解消確認・ポストモーテム・再発防止策の実施検証が済んだ）"))))

(defn lock-vault!
  "同じ vault の中の排他（仕様 9 章）: Incidents/.incident.lock の OS ファイルロックを取る。プロセスが終われば外れる。
  待っても取れなければ何も書かずに失敗する。"
  [vault]
  (let [dir (fs/path vault "Incidents")
        limit (or (some-> (System/getenv "INCIDENT_LOCK_TIMEOUT_SECONDS") parse-long) 30)
        ch (try (fs/create-dirs dir)
                (java.nio.channels.FileChannel/open
                 (fs/path dir ".incident.lock")
                 (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE]))
                (catch Exception e (die "ロックのファイルを開けない:" (str dir) (str e))))
        deadline (+ (System/currentTimeMillis) (* 1000 limit))]
    (loop []
      (or (.tryLock ch)
          (if (< (System/currentTimeMillis) deadline)
            (do (Thread/sleep 50) (recur))
            (die "vault のロックを" limit "秒待っても取れなかった（何も書いていない）:" (str dir)))))))

;; ---- BOXP-800: 対応票への引継ぎ（仕様 11 章。モデル: tests/incident/lean/Handoff.lean） ----
;; 巡回がするのは「票を探す・拾う・起票する（起票が途中で止まってカードが欠けた票はカードを戻す）」と
;; 「記録に response_ticket と初動を書く」だけ。
;; cause・recover・confirm・postmortem・action・close、票のレーン移動・担当変更はしない。

(defn env-or [k default] (let [v (some-> (System/getenv k) str/trim)] (if (str/blank? v) default v)))

(defn handoff-max [] (or (parse-long (env-or "INCIDENT_HANDOFF_MAX_TICKETS" "3")) 3))

(defn marker-rx [id] (re-pattern (str "(?m)^\\s*incident-response-of:: " id "\\s*$")))

(defn task-lanes
  "Task Board のカード → レーン名。Board が読めなければ空。"
  [vault]
  (let [b (fs/path vault "Boards/Task Board.md")]
    (if-not (fs/exists? b)
      {}
      (loop [[l & more] (str/split-lines (slurp (str b))) lane nil acc {}]
        (cond (nil? l) acc
              (re-matches #"##\s+.+" l) (recur more (str/trim (subs l 2)) acc)
              :else (recur more lane (if-let [[_ id] (and lane (re-find #"- \[[ xX]\] \[\[Tickets/([A-Z]+-\d+)\|" l))]
                                       (assoc acc id lane)
                                       acc)))))))

(defn task-tickets
  "Task Board の票を全部読む。{:id :n :text :assignee :state}。state（仕様 11.1）: レーン Done → :done、Blocked → :blocked、
  それ以外 → :live。カードが無ければ票の status、それも無ければ :live（重複起票しない側に倒す）。:card? = Board にカードがある。
  票を 1 枚でも読めなければ例外（仕様 11.2 の 10）。"
  [vault]
  (let [dir (fs/path vault "Tickets") lanes (task-lanes vault)]
    (->> (if (fs/directory? dir) (fs/list-dir dir) [])
         (keep (fn [f]
                 (when-let [[_ id n] (re-matches #"([A-Z]+-(\d+))\.md" (fs/file-name f))]
                   ;; 読めない票を黙って飛ばさない（仕様 11.2 の 10）: 保持票かどうか分からないので、その回は例外
                   ;; （記録は error になり、起票も記録の書き換えもしない）。
                   (let [text (try (slurp (str f))
                                   (catch Exception _ (throw (ex-info (str "Task Board の票を読めない: " id) {}))))]
                     (let [m (or (some-> (re-matches #"(?s)﻿?---\n(.*?)\n---\n?.*" text) second str/split-lines fm-map) {})
                           where (or (lanes id) (str (m "status")))]
                       {:id id :n (parse-long n) :text text :assignee (str (m "assignee")) :card? (contains? lanes id)
                        :state (case (str/lower-case where) "done" :done "blocked" :blocked :live)})))))
         (sort-by :n)
         vec)))

(defn followup-stage
  "記録の今の段階（仕様 8.2）と、次にすること。"
  [m]
  (let [n (fn [k] (or (parse-long (str (m k))) 0))]
    (cond (not (resolved? m)) (if (str/blank? (m "acknowledged"))
                                ["needs_ack" "初動（ack）→ 切り分け（cause）→ 復旧操作の記録（recover）→ 利用者影響の解消を証拠で確認（confirm）"]
                                ["responding" "切り分け（cause）→ 復旧操作の記録（recover）→ 利用者影響の解消を証拠で確認（confirm）"])
          (str/blank? (m "postmortem")) ["needs_postmortem" "ポストモーテム（postmortem。見送りは理由つき）→ 再発防止策（action add --ticket）"]
          (pos? (+ (n "actions_open") (n "actions_unverified"))) ["actions_pending" "再発防止策の実施（action done）と実施検証（action verify）→ close"]
          :else ["ready_to_close" "再発防止策に漏れが無いか確かめて close"])))

(def capacity-key "codex-task-board-runner/new-work-blocked")

(defn handoff-instructions [id key]
  (str "- 通常の承認範囲（調査・切り分け・レビューを通る修正・検証・記録）は止まらず、記録が close できるまで進める。"
       "再発防止策は `action add --ticket` で票にし、実施（done）と実施検証（verify）まで追う。\n"
       ;; BOXP-1439（仕様 13.3）: 容量の停止だけは、本人の常設承認の範囲の回収を都度の承認なしで行ってよい。
       (when (= capacity-key key)
         (str "- 救済票: 本人の常設承認（BOXP-1439）により、手順 [[Incidents/Runbooks/codex-workspace-capacity-relief]] の範囲の回収"
              "（PVC codex-workspace-home の、期限を過ぎた完了票の不要な作業コピーと再生成できる一時物だけ）は都度の承認なしで行う。"
              "直前に排他・参照・復元性を 1 件ずつ確かめ、試みは 3 回まで。届かない・開始しないときはすぐ blocked（owner-decision）で返す。"
              "待っていた票の実際の開始まで確かめる。\n"))
       (if (= capacity-key key) "- この範囲を超える" "- ")
       "本番の復旧操作（再起動・rollback・手作業）、削除、権限の変更など新しい承認が要る操作は実行しない。"
       "理由と次の一手を Notes に書いて blocked で返す（承認後に票が Ready に戻れば再開する）。\n"
       "- 復旧・完了は証拠で確かめる。起票時刻・アラートの解除・票の状態だけで confirm / close しない。確かめられないことは「未確認」と書く。\n"
       "- 時間の経過や外部を待つだけなら、再確認の時刻つきの blocked で返す。\n"
       "- 記録（" id "）が close できる前にこの票を完了にすると、後続の対応票が自動で起票される（1 件の記録につき " (handoff-max) " 枚まで）。\n"
       "- 手順: [[Incidents/Runbooks/incident-auto-filing-and-followup]]。記録は boxp/lolice の `bb scripts/incident/incident.bb`"
       "（ack → cause → recover → confirm → postmortem → action add/done/verify → close）で書く。"))

(defn task-board-cli []
  (env-or "INCIDENT_TASK_BOARD_CLI" (str (fs/path (System/getProperty "user.home") ".claude/skills/obsidian-task-board/bin/task-board.bb"))))

(defn task-board!
  "Task Board CLI を呼ぶ。失敗・時間切れは例外（票も記録も書かずに、その記録の引継ぎを失敗にする）。"
  [& args]
  (let [proc (p/process (concat ["bb" (task-board-cli)] args) {:out :string :err :string})
        r (deref proc 60000 ::timeout)]
    (when (= r ::timeout) (p/destroy-tree proc) (throw (ex-info "Task Board CLI が時間切れ" {})))
    (when-not (zero? (:exit r))
      (throw (ex-info (str "Task Board CLI が失敗: " (one-line (let [e (str (:err r))] (subs e 0 (min 200 (count e)))))) {})))
    (:out r)))

(defn ticket-create!
  "Task Board に票を作り、ID を返す。"
  [vault {:keys [title lane assignee priority repo summary acceptance]}]
  (let [tmp (fs/create-temp-dir) s (str (fs/path tmp "summary.md")) a (str (fs/path tmp "acceptance.md"))]
    (try (spit s summary) (spit a acceptance)
         (let [out (task-board! "create" "--vault" (str vault) "--lane" lane "--assignee" assignee "--priority" priority
                                "--repo" (str repo) "--title" title "--summary-file" s "--acceptance-file" a "--json")
               id (:id (json/parse-string out true))]
           (if (and (string? id) (re-matches #"[A-Z]+-\d+" id)) id (throw (ex-info "Task Board CLI が票の ID を返さなかった" {}))))
         (finally (fs/delete-tree tmp)))))

(defn ticket-note! [vault id note]
  (task-board! "append-note" id "--vault" (str vault) "--source" "incident-handoff" "--note" note "--json"))

(defn ticket-card!
  "カードの無い票のカードを Task Board に戻す（仕様 11.2 の 9）。引数なしの update は、カードが無ければ票の status のレーンに
  カードを書き、あればレーンを変えない。レーン・担当・本文は指定しない。"
  [vault id]
  (task-board! "update" id "--vault" (str vault) "--json"))

(defn handoff-record!
  "記録に書く部分（仕様 11.2 の 4）: response_ticket が違えば書き換え、初動が無ければ記録する。"
  [vault id ticket owner]
  (let [inc (read-incident vault id) m (:fm inc) at (now-str)
        old (str (m "response_ticket"))
        link? (not= old ticket) ack? (str/blank? (m "acknowledged"))
        owner (let [o (one-line owner)] (if (re-matches #"[A-Za-z0-9_.-]+" o) o "boxp"))
        body (cond-> (:body inc)
               link? (append-under "Timeline" (str "- " at ": 対応票 " ticket " へ引継ぎ（自動"
                                                   (when-not (str/blank? old) (str "。以前の対応票 " old)) "）"))
               ack? (append-under "Timeline" (str "- " at ": 初動 担当 " owner "（対応票 " ticket " へ自動引継ぎ。初動の中身は対応票の Notes）")))
        triage? (and ack? (= "reported" (m "status")))]
    (when (or link? ack?)
      (write-incident! (assoc inc :body body)
                       (concat (when link? [["response_ticket" ticket]])
                               (when ack? [["acknowledged" at] ["assignee" owner]])
                               (when triage? [["status" "triage"]]))))
    ;; カードは記録の後に動かす。記録を書いた直後に止まると次回は初動が済んでいて上の書き込みを通らないので、
    ;; 記録が triage なのにカードが Reported に残っていれば毎回動かし直す（そろっていれば何も書かない）。
    (when (and (or triage? (= "triage" (m "status"))) (= "reported" (card-status vault id)))
      (move-card! vault id "triage" nil))))

(defn handoff-one!
  "記録 1 件の引継ぎ（仕様 11.2）。書く順は 票 → 記録。返すのは {:incident :ticket :state :action}。"
  [vault {:keys [id fm text title]} tickets {:keys [synthetic assignee lane]}]
  (let [marked (filter #(re-find (marker-rx id) (:text %)) tickets)
        holder (first (remove #(= :done (:state %)) marked))
        dir (if synthetic "Incidents/Synthetic/" "Incidents/Tickets/")
        back-link (re-pattern (str "\\[\\[" dir id "[|\\]]"))
        linked (set (map second (re-seq #"\[\[Tickets/([A-Z]+-\d+)[|\]]" text)))
        [stage next-step] (followup-stage fm)
        [holder action]
        (cond ;; 保持票にカードが無い（起票の途中で止められた。仕様 11.2 の 9）: runner はカードの無い票を拾わないので、
              ;; 票を増やさずカードだけ戻す。戻せなければ例外（この記録は error になり、active とは報告しない）。
              (and holder (false? (:card? holder))) (do (ticket-card! vault (:id holder)) [holder "card_restored"])
              holder [holder "none"]
              (>= (count marked) (handoff-max)) [nil "stalled"]
              :else
              (if-let [t (first (filter #(and (linked (:id %)) (not= :done (:state %)) (re-find back-link (:text %))) tickets))]
                (do (ticket-note! vault (:id t)
                                  (str "障害記録 [[" dir id "|" id "]] の対応票として自動で引き継いだ（今の段階: " stage "。次: " next-step "）。\n"
                                       "  incident-response-of:: " id "\n" (str/replace (handoff-instructions id (fm "dedupe_key")) #"(?m)^" "  ")))
                    [t "adopted"])
                (let [k (inc (count marked))
                      title (str (when synthetic "【訓練】") id " 対応" (when (> k 1) (str "（続き " k "）")) ": " title)
                      new-id (ticket-create!
                              vault
                              {:title title :lane lane :assignee assignee :priority "high" :repo (str (fm "repo"))
                               :summary (str "incident-response-of:: " id "\n\n"
                                             "障害記録 [[" dir id "|" id "]]（service " (fm "service") "、" (fm "severity") "）の対応票（自動引継ぎ"
                                             (when (> k 1) (str "、" k " 枚目")) "）。記録を今の段階から対応完了（close）まで進める。\n\n"
                                             "- 今の段階: " stage "\n- 次にすること: " next-step "\n" (handoff-instructions id (fm "dedupe_key")))
                               :acceptance (str "- [ ] " id " が close 済み（利用者影響の解消の根拠・ポストモーテム・再発防止策の実施検証）。未確認事項は記録に明示する")})]
                  [{:id new-id :assignee assignee :card? true :state (if (= lane "Blocked") :blocked :live)} "created"])))]
    (when holder (handoff-record! vault id (:id holder) (:assignee holder)))
    {:incident id :ticket (or (:id holder) (str (fm "response_ticket")))
     :state (cond (nil? holder) "stalled" (= :blocked (:state holder)) "waiting_human" :else "active")
     :action action}))

(defn handoff-targets
  "対象（仕様 11.2 の 1）: incident/v1・duplicate_of が空・closed が空。"
  [vault syn?]
  (let [{:keys [tickets synthetic]} (paths vault)
        dir (if syn? synthetic tickets) prefix (if syn? "SYN" "INC")]
    (->> (if (fs/directory? dir) (fs/list-dir dir) [])
         (keep (fn [f]
                 (when-let [[_ n] (re-matches (re-pattern (str prefix "-(\\d+)\\.md")) (fs/file-name f))]
                   (let [m (fm-of-file f) id (str prefix "-" n)]
                     (when (and m (= "incident/v1" (m "schema")) (str/blank? (m "duplicate_of")) (str/blank? (m "closed")))
                       (let [text (slurp (str f))]
                         {:id id :n (parse-long n) :fm m :text text
                          :title (or (some->> (re-find (re-pattern (str "(?m)^# " id ": (.*)$")) text) second one-line) id)}))))))
         (sort-by :n)
         vec)))

(defn handoff-pass!
  "巡回 1 回。状態ファイルを書き、結果を返す。記録 1 件の失敗は他の記録を止めない。"
  [vault opts]
  (let [syn? (boolean (:synthetic opts))
        opts (assoc opts :synthetic syn?
                    :assignee (or (:assignee opts) (env-or "INCIDENT_HANDOFF_ASSIGNEE" "claude-opus"))
                    :lane (or (:lane opts) "Ready"))
        ;; 訓練（仕様 11.5）は記録を 1 件に絞る（閉じていない古い合成事例に票を作らない）
        targets (cond->> (handoff-targets vault syn?) (:only opts) (filter #(= (:only opts) (:id %))))
        results (loop [[t & more] targets acc []]
                  (if (nil? t)
                    acc
                    ;; 票は毎回読み直す（前の記録のために起票・拾った票を見落とさない）
                    (recur more (conj acc (try (handoff-one! vault t (task-tickets vault) opts)
                                               (catch Exception e
                                                 {:incident (:id t) :ticket (str ((:fm t) "response_ticket")) :state "error" :action "none"
                                                  :error (let [s (one-line (str (.getMessage e)))] (subs s 0 (min 200 (count s))))}))))))
        n (fn [s] (count (filter #(= s (:state %)) results)))
        state {:heartbeat (now-str) :ok (zero? (n "error")) :targets (count targets)
               :active (n "active") :waiting_human (n "waiting_human") :stalled (n "stalled") :errors (n "error")
               :incidents results}
        dir (or (:state-dir opts) (str (fs/path (env-or "INCIDENT_WATCH_ROOT" "/home/boxp/.codex-task-board") "incident-watch")))
        file (fs/path dir (if syn? "handoff-synthetic.json" "handoff.json"))
        tmp (fs/path dir (str "." (fs/file-name file) ".tmp"))]
    (fs/create-dirs dir)
    (spit (str tmp) (json/generate-string state))
    (fs/move tmp file {:replace-existing true :atomic-move true})
    state))

(defn -main [& cli-args]
  (let [[cmd & args] cli-args
        [pos opts] (parse-args args)
        vault (or (:vault opts) (System/getenv "CODEX_TASK_BOARD_VAULT")
                  (str (fs/path (System/getProperty "user.home") "Documents/obsidian-headless/BOXP")))]
    (when (#{"open" "auto-open" "ack" "postmortem" "action" "close" "cause" "recover" "confirm" "correct" "duplicate" "handoff"} cmd)
      (lock-vault! vault))
    (case cmd
      "open" (open! vault opts)
      "auto-open" (auto-open! vault opts)
      "ack" (ack! vault (first pos) opts)
      "postmortem" (postmortem! vault (first pos) opts)
      "action" (action! vault pos opts)
      "close" (close! vault (first pos) opts)
      "cause" (cause! vault (first pos) opts)
      "recover" (recover! vault (first pos) opts)
      "confirm" (confirm! vault (first pos) opts)
      "correct" (correct! vault (first pos) (rest pos) opts)
      "duplicate" (duplicate! vault (first pos) opts)
      "handoff" (let [_ (when (and (:synthetic opts) (not (re-matches #"SYN-\d+" (str (:only opts)))))
                          (die "訓練（--synthetic）は対象の合成事例を 1 件指定する（--only SYN-N）"))
                      s (handoff-pass! vault opts)]
                  (println (json/generate-string (dissoc s :incidents)))
                  (when-not (:ok s) (System/exit 1)))
      (die "使い方: bb incident.bb (open|auto-open|ack|cause|recover|confirm|postmortem|action|close|correct|duplicate|handoff) ..."))))

;; 直接実行されたときだけ動く（テストは load-file で関数を読む）。
(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
