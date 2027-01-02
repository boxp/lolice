#!/usr/bin/env bb
;; BOXP-1489: VRChat の「シリーズごとの更新先」の台帳。通信はしない。台帳と一式のファイルだけを読み書きする。
;; 仕様: Obsidian vault Projects/hitohako-3d/vrchat-update-spec.md。使い方は README.md。
(ns series
  (:require [babashka.fs :as fs] [cheshire.core :as json] [clojure.string :as str]))

(def id-re #"avtr_[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
(defn stop [& why] (throw (ex-info (apply str why) {:stop true})))
(defn sha256 [f]
  (let [d (java.security.MessageDigest/getInstance "SHA-256")]
    (with-open [in (java.security.DigestInputStream. (java.io.FileInputStream. (str f)) d)] (.transferTo in (java.io.OutputStream/nullOutputStream)))
    (apply str (map #(format "%02x" %) (.digest d)))))
(defn number [s what] (or (some-> s parse-long (#(when (pos? %) %))) (stop what "は1以上の数にする")))
(defn need [o & ks] (doseq [k ks] (when (str/blank? (get o k)) (stop "--" (name k) " が要る"))))
(defn load-ledger [f] (when-not (fs/regular-file? f) (stop "台帳が無い: " f)) (json/parse-string (slurp f) true))
(defn save! [f ledger] ; 途中で落ちても、前の台帳か新しい台帳のどちらかが残る
  (let [tmp (str f ".tmp")] (spit tmp (str (json/generate-string ledger {:pretty true}) "\n")) (fs/move tmp f {:replace-existing true :atomic-move true})))
(defn write-plan!
  "計画を書き出す。save は、書ける事が分かった後・名前を付ける前に流す。その間に落ちたら reissue で出し直せる"
  [out p save]
  (when (fs/exists? out) (stop "計画のファイルがもうある: " out))
  (let [tmp (str out ".tmp")]
    (try (spit tmp (str (json/generate-string p {:pretty true}) "\n")) (catch java.io.IOException _ (stop "計画を書き出せない: " out)))
    (save) (fs/move tmp out {:atomic-move true})))
(defn check-plan [{:keys [planId folder scene state] :as p}] ; HitohakoUpdate.cs の BadPlan と同じ形だけを通す（受け取られない計画で台帳をふさがない）
  (when-not (re-matches #"[a-z0-9][a-z0-9-]{0,63}" planId) (stop "計画の番号の形が違う: " planId))
  (when-not (and (re-matches #"Assets/[A-Za-z0-9_-]+" folder) (re-matches #"Assets/[A-Za-z0-9_/-]+\.unity" scene) (str/starts-with? state "/")) (stop "計画の置き場所が違う（folder は Assets/名前、scene は Assets/….unity、state は / から始める）"))
  p)
(defn entry [ledger s] (or (get-in ledger [:series (keyword s)]) (stop "台帳に無いシリーズ: " s)))
(defn check-kit [{:keys [file sha256]} what]
  (when-not (fs/regular-file? file) (stop what "の一式が無い: " file))
  (when-not (= sha256 (series/sha256 file)) (stop what "の一式の中身が、控えと違う: " file)))
(defn all-ids [ledger] ; ID → 使っているシリーズ（今の更新先と、昔の別 ID）
  (into {} (mapcat (fn [[s e]] (concat (when-let [i (get-in e [:current :id])] [[i (name s)]]) (map #(vector (:id %) (str (name s) " の旧版")) (:retired e)))) (:series ledger))))

(defn register
  "新規の送信と本人の OK が済んだアバターを、シリーズの最初の更新先にする。result は送る道具の end の1行目。"
  [ledger {:keys [series result revision kit name owner-ok] :as o}]
  (need o :series :result :revision :kit :name :owner-ok)
  (let [e (entry ledger series) line (first (str/split-lines (slurp result))) id (re-find id-re line)]
    (when (:current e) (stop "もう更新先がある。替える時は本人に確かめる: " (get-in e [:current :id])))
    (when-not (and id (str/starts-with? line (str "ok " id " ")) (str/includes? line " 作者=本人 ") (str/includes? line " 公開設定=private ") (str/includes? line " 名前=同じ ")) (stop "送信の結果が ok・本人・非公開・同じ名前 でない"))
    (when-let [who (get (all-ids ledger) id)] (stop "この ID はもう台帳にある: " who))
    (when-not (fs/regular-file? kit) (stop "一式が無い: " kit))
    (update-in ledger [:series (keyword series)] #(assoc (dissoc % :waiting) :current
              {:id id :name name :revision (number revision "版") :owner_ok owner-ok :kit {:file (str (fs/absolutize kit)) :sha256 (sha256 kit)}}))))

(defn plan
  "次の更新の計画を1つだけ作る。[台帳 計画]"
  [ledger {:keys [series set revision kit folder scene checker state new-name restore] :as o}]
  (need o :series :set :revision :kit :folder :scene :checker :state)
  (let [e (entry ledger series) c (or (:current e) (stop "まだ更新先が無い（新規の送信と本人の OK が先）")) n (number revision "版")]
    (when-let [p (:pending e)] (stop "前の計画の結果がまだ決まっていない: " (:planId p)))
    (when-not (= set (:set e)) (stop "衣装のまとまりが違う: 台帳は " (:set e)))
    (check-kit (:kit c) "いまの版")
    (when-not (fs/regular-file? kit) (stop "新しい一式が無い: " kit))
    (let [new-kit {:file (str (fs/absolutize kit)) :sha256 (sha256 kit)} old (some #(when (= n (:revision %)) %) (:history e))]
      (if restore
        (when-not (= (:sha256 new-kit) (get-in old [:kit :sha256])) (stop "戻す先の版が、台帳の控えと同じでない"))
        (when-not (> n (apply max (:revision c) (map :revision (:history e)))) (stop "版が今までより新しくない（戻す時は --restore true）")))
      (let [pid (format "%s-%d-%d" series n (inc (or (:plans e) 0)))
            p (check-plan {:planId pid :series series :set set :revision n :id (:id c) :name (:name c) :names (vec (distinct (remove str/blank? [(:name c) new-name]))) :folder folder :scene scene :checker checker :state state})]
        [(update-in ledger [:series (keyword series)] assoc :plans (inc (or (:plans e) 0)) :pending {:planId pid :revision n :kit new-kit :plan p}) p]))))

(defn close
  "「2. 結果を確かめる」の result.txt を台帳へ写す。要確認（check）の間は、次の計画を作れないまま。"
  [ledger {:keys [series result] :as o}]
  (need o :series :result)
  (let [e (entry ledger series) p (or (:pending e) (stop "待っている計画が無い")) [verdict pid id seen] (str/split (str/trim (slurp result)) #"\t") k [:series (keyword series)]]
    (when-not (and (= pid (:planId p)) (= id (get-in e [:current :id]))) (stop "別の計画か、別の ID の結果"))
    (when (and (#{"ok" "unchanged"} verdict) (not-any? #{seen} (get-in p [:plan :names]))) (stop "送った後の名前が、計画で許した物でない: " seen))
    (case verdict
      "ok" (-> ledger
               (update-in (conj k :history) (fnil conj []) (select-keys (:current e) [:revision :kit :name]))
               (update-in (conj k :current) merge (select-keys p [:revision :kit]) {:name seen}) (update-in k dissoc :pending))
      "unchanged" (-> ledger (assoc-in (conj k :current :name) seen) (update-in k dissoc :pending)) ; 版は前のまま。名前だけが先に変わっている事がある（SDK は、名前・表紙・中身の順に送る）
      "check" (stop "要確認のまま。台帳は変えない（送り直さない）")
      (stop "読めない結果: " verdict))))

(defn -main [& [cmd & args]]
  (try
    (when (odd? (count args)) (stop "引数は --名前 値 の組にする"))
    (let [o (into {} (map (fn [[k v]] [(keyword (str/replace k #"^--" "")) v]) (partition 2 args))) _ (need o :ledger) f (:ledger o) ledger (load-ledger f)]
      (case cmd
        "show" (doseq [[s e] (:series ledger)] (println (name s) "|" (:set e) "|" (or (get-in e [:current :id]) "更新先なし") "|" (if (:current e) (str "第" (get-in e [:current :revision]) "版") (:waiting e)) "|" (if-let [p (:pending e)] (str "結果待ち " (:planId p)) "-")))
        "register" (do (save! f (register ledger o)) (println "登録した"))
        "plan" (do (need o :out) (let [[l p] (plan ledger o)] (write-plan! (:out o) p #(save! f l)) (println "計画" (:planId p))))
        "reissue" (do (need o :series :out) (let [p (or (get-in (entry ledger (:series o)) [:pending :plan]) (stop "待っている計画が無い"))] (write-plan! (:out o) p (fn [])) (println "同じ計画を出し直した" (:planId p))))
        "close" (do (save! f (close ledger o)) (println "台帳を更新した"))
        (stop "使い方: series.bb show|register|plan|reissue|close --ledger FILE …")))
    (catch clojure.lang.ExceptionInfo e (if (:stop (ex-data e)) (do (binding [*out* *err*] (println "止めました:" (ex-message e))) (System/exit 1)) (throw e)))))
(when (= *file* (System/getProperty "babashka.file")) (apply -main *command-line-args*))
