#!/usr/bin/env bb
;; BOXP-1548: 常設の反映の「許可」（argoproj/vrchat-unity/hanei/kyoka.json）を作る・延ばす・止める・無くす道具。本人に聞く文と、終わった後の台帳の締めも、ここで作る。
;; 仕様: Obsidian vault Projects/hitohako-3d/vrchat-standing-reflection-spec.md 2節と5節。使い方は README.md。
;; - 許可は、票の Conditions にある、いま有効な本人の承認からだけ作る。有効かどうかは task_board_todos.bb の答えをそのまま使い、ここでは決めない。
;; - 承認の文を読む所は、迷ったら作らない側に倒してある。作れなかった時は、手で許可を書かずに、`kiku` の文で本人に聞き直す。
;; - 通信はしない。読むのは票・台帳・一式、書くのは許可の3つのファイル・計画・台帳だけ。送る操作も、承認の登録もしない。
(ns kyoka
  (:require [babashka.fs :as fs] [babashka.process :as p] [cheshire.core :as json] [clojure.string :as str]))
(def here (str (fs/parent (fs/canonicalize *file*))))
(load-file (str here "/../hitohako-update/series.bb"))
(def place "argoproj/vrchat-unity/hanei")
(def send-marks "/work/.ops/hanei/send") ; 送った印の置き場（kai.sh の $N）。回が替わっても同じ
(def main-ref "refs/remotes/origin/main")
(def none "{\"permit\": \"none\"}\n")
(def stop series/stop)
(defn digest [s] (apply str (map #(format "%02x" %) (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8")))))
(defn short-digest [s] (subs s 0 12))
(defn read-json [f] (json/parse-string (slurp f) true))
(defn now-s [] (quot (System/currentTimeMillis) 1000))
(defn left-s [{:keys [until]}] (- (.getEpochSecond (java.time.Instant/parse until)) (now-s)))
(defn hours [{:keys [hours]}] (let [h (or hours "48")] (if (and (re-matches #"[0-9]{1,2}" h) (<= 1 (parse-long h) 72)) (parse-long h) (stop "--hours は 1〜72 の数にする"))))
(defn until-in [h] (str (java.time.Instant/ofEpochSecond (+ (now-s) (* 3600 h)))))

;; ---- 着の一覧と一式
(def columns [:id :folder :name :rank :memo :tracking :braid :extras])
(defn read-sets [f]
  (when-not (fs/regular-file? f) (stop "着の一覧が無い: " f))
  (vec (for [l (remove str/blank? (str/split-lines (slurp f))) :let [v (str/split l #"\t" -1)]]
         (if (= 8 (count v)) (into (array-map) (map (fn [k x] [k (if (#{:tracking :braid :extras} k) (or (parse-long x) (parse-double x) x) x)]) columns v)) (stop "着の一覧は、タブで区切った8列にする: " l)))))
(defn label "着の呼び名" [{:keys [name]}] (or (second (re-matches #"ひとはこ (.+) v[0-9]+" name)) (stop "着の一覧の名前は「ひとはこ … vN」にする: " name)))
(defn version [{:keys [name]}] (parse-long (re-find #"[0-9]+$" name)))
(defn mark "照合の印。聞いた時と作る時で、票・着・版・一式が1つでも違えば変わる" [ticket outfits kit-sha]
  (short-digest (digest (str/join "\n" (concat [ticket] (sort (map #(str (:name %) "|" (:folder %)) outfits)) [kit-sha])))))
(defn read-kit "一式の中の series.json を、着の順に" [kit outfits]
  (when-not (fs/regular-file? kit) (stop "一式が無い: " kit))
  (let [names (set (map #(str/replace % #"/$" "") (str/split-lines (:out (p/sh "tar" "tzf" kit))))) in #(str "hitohako/" (:folder %1) %2)]
    (doseq [n (cons "hitohako/follow.tsv" (for [o outfits x [".meta" "/Editor" "/series.json"]] (in o x))) :when (not (names n))] (stop "一式に無い: " n))
    (fs/with-temp-dir [t {}]
      (apply p/shell {:out nil} "tar" "xzf" kit "-C" (str t) (map #(in % "/series.json") outfits))
      (vec (for [o outfits :let [s (read-json (str t "/" (in o "/series.json")))]] (if (= (version o) (:revision s)) s (stop "一式の中の版（" (:revision s) "）が、着の一覧と違う: " (:name o))))))))

;; ---- 承認
(defn approval "いま有効な【承認】の行。有効かどうかは task_board_todos.bb が決める" [{:keys [todos vault]} ticket cd]
  (let [r (p/sh "bb" todos "conditions" "list" ticket "--vault" vault "--json") _ (when-not (zero? (:exit r)) (stop "票の Conditions を読めない: " (:err r)))
        items (json/parse-string (:out r) true) _ (when-not (sequential? items) (stop "票の Conditions の形が、知っている物と違う")) [i & more] (filter #(= cd (:id %)) items)]
    (when-not (and i (empty? more) (= "approval" (:kind i)) (true? (:in-force? i))) (stop ticket " の " cd " は、いま有効な【承認】ではない"))
    (assoc i :event (some #(second (re-find #"由来:.*\sevent=(\S+)" %)) (:children i)))))
(defn plain "全角と半角・空白・大文字と小文字の違いをなくす" [s] (-> (java.text.Normalizer/normalize (str s) java.text.Normalizer$Form/NFKC) (str/replace #"\s+" "") str/lower-case))
;; 承認の文は、全部の文が、決めた形だけで読めた時に使う。読めない文が1つでもあれば、作らない側に倒す（形や言葉を足す時は、仕様の2節から。断り方の一覧を足して塞がない）
(def if-failed "「検査が不合格なら送らない」。反映を断る言葉ではない。続きのある文は当たらない" #"(?<=^|[。、(])(?:(?:ただし|但し)、?)?(?:検査)?(?:が|に)?不合格(?:なら|の時は?|の場合は?|だったら)(?:(?:送ら|入れ|(?:反映|更新|送信)し)ない|送らずに?報告(?:する)?)(?=$|[。)])")
(def aside "言い切った文に添えてよい形: ほかにしない事・本人だけがする事・送った後の始末まで。反映そのものを「なし」とする文や、送る前で終わる「…まで」は当たらない"
  (let [of (fn [w] (str "(?:" w ")(?:(?:[・、/]|と|や|及び|および)(?:" w "))*"))]
    (re-pattern (str/join "|" [(str (of "新規登録|新規|登録|(?:素材改善案|新しい(?:体|アバター))の追加|追加|[他別]idの?変更|公開|無断再送|再送|削除|課金") "[はも]?(?:なし|無し|不可|しない|対象外)")
                               (str (of "build&publish|権利の?確認(?:の?ok)?|ログイン") "は本人(?:のみ|だけ)")
                               (str "(?:unity未使用を確認し、?)?(?:" (of "(?:cd-[0-9]+の)?台帳の?(?:記入|更新)|(?:lolice#[0-9]+の)?(?:通常)?マージ|反映|組み立て|検査") "[・、と])?本人操作後の照合(?:[・、と]後?片付け)?まで")]))))
(def whither "行き先" #"vrc|同一id|同じid|非公開")
(def agree "結び。「更新の元に」「入れるか」のように、言葉があるだけの物は当たらない"
  (let [act "(?:反映|更新|送信)" end "(?=$|[、()」』!])" once "[1一]回(?:だけ|のみ|ずつ)?"]
    (re-pattern (str/join "|" [(str "(?:入れる|" act "する)" end) (str "(?:入れ|" act "し)ま(?:す|しょう)" end) (str once act end) (str "vrc(?:hat)?へも?" once end) (str act "(?:まで)?$") (str "(?:入れ|" act "し)て(?:(?:も?(?:よい|良い|いい|ok)|ください|下さい)(?:です)?よ?" end "|(?=$|[)」』!]))")
                               (str act "可" end) (str act "[をも]?お願い(?:します|する)?" end) (str "(?:入れる|" act "(?:する)?)(?:こと)?(?:を|まで)承認(?:する)?" end)]))))
(def listed "\uE000") ; 読めた並びと、合っていた体の数の代わりに置く印
(def filler "あってよい言葉。「だけ」「まで」「まま」「いい」「決めます」は、付く言葉で意味が裏返る（採用まで・このまま・VRChat はいい・本人が決めます）ので、付いてよい言葉と一緒に決める"
  (let [ok "(?:よい|良い|いい|ok)"]
    (re-pattern (str/join "|" [(str listed "(?:だけ|のみ)?") "(?:今回|[1一]回)(?:限り|だけ|のみ|ずつ)?" "(?:反映|更新|送信|入れ(?:る(?:こと)?)?)まで" "(?:同一id|同じid|非公開)(?:のまま)?" "(?:反映|更新|送信)可" (str "(?:して|て)も?" ok) (str "[でが]" ok)
                               "vrchat|vrc|既存|本人|この|見た目|採用|[でに]決め(?:た|て|ます)|決定|選択|を選(?:ぶ|びます)|案|番|ずつ|各|どちら|両方|全部|すべて|全て|それぞれ|とも|入れ|反映|更新|送信|進め|する|して|(?:し)?(?:ます|ましょう)|こと|承認|よろしく|お願い|ください|下さい|です|[るてしだよはのをへもにでがと、・:.!()「」『』]"]))))
(defn reads "文を読む → 並んでいる {着 版}（並びが無ければ {}）。知らない言葉がある・体の数が合わない時は nil。並びが2か所に分かれていれば、2つ目は知らない言葉になる" [known n s]
  (let [one (str "(" (str/join "|" (map #(java.util.regex.Pattern/quote %) (sort-by (comp - count) known))) ")(?:\\([^()]*(?:つき|付き|入り)\\))?[はのをが:=「」『』*_-]{0,3}(?:v|第)([0-9]+)版?」?") ; 長い名前から当てる（「私服手ぶら」を「私服」と読まない）
        [run] (map first (re-seq (re-pattern (str one "(?:(?:[、・,/&+とや]|及び|および)+" one ")*")) s)) items (into {} (for [[_ o v] (re-seq (re-pattern one) (str run))] [o (parse-long v)]))
        left (-> (if run (str/replace-first s run listed) s) (str/replace #"([0-9]+)[体着]" (fn [[x k]] (if (= (parse-long k) (if run (count items) n)) listed x))) (str/replace filler ""))]
    (when (= "" left) items)))
(defn versions "文の全体で、その着に付いている版" [t o] (set (map (comp parse-long second) (re-seq (re-pattern (str (java.util.regex.Pattern/quote (plain (label o))) "(?:\\([^()]*\\))?[はのをが:=「」『』*_-]{0,3}(?:v|第)([0-9]+)")) t))))
(defn partly "入れる着の、一部だけの話か。縮めた呼び方（「簡易」「水着」）も、名前の2文字が続いていれば、その着とみなす" [outfits s] (< 0 (count (filter (fn [o] (some #(str/includes? s (str/join %)) (partition 2 1 (plain (label o))))) outfits)) (count outfits)))
(defn unapproved "この承認から、この着の許可を作ってはいけない訳。作ってよければ nil。known は、台帳にある着の呼び名" [{:keys [text event ticket outfits mark questions known]}]
  (let [t (-> (plain text) (str/replace if-failed "") (str/replace #"(?:v|第)?[0-9]+版?(?:→|->|⇒|から)(?=(?:v|第)?[0-9])" "")) ; 「v5 → v7」は、後の方だけを読む
        [head chose] (re-find #"^(?:はい、?)?(?:本人)?(?:の)?(?:選択|回答|返事|返信)?:?[「『\"]?([0-9a-z])[」』\"]?(?=[:。、.()をがで案番にだお!]|$)" t)
        known (map plain (distinct (concat (map label outfits) known))) n (count outfits) ss (remove str/blank? (str/split (subs t (count head)) #"。")) ; 返事の番号の後から
        yes (into {} (for [[a b] (map vector (cons nil ss) ss) :when (and (re-find whither b) (re-find agree b)) :let [m (reads known n b) m (if (and (= {} m) a) (or (reads known n (str a "、" b)) m) m)] :when m] [b m])) ; 言い切った文。並びの無い文は、すぐ前の文につなぐ
        strange (first (remove #(or (reads known n %) (re-matches aside %)) ss))
        q (distinct (filter #(and (= ticket (:ticket %)) event (str/starts-with? event (str ticket "-" (:run %) "-"))) questions)) {:keys [answer] :as asked} (first q)]
    (cond (= "" t) "承認の文が空"
          strange (str "承認の文に、読めない文がある: 「" strange "」（どの文も、決めた形で読めた時だけ使う）")
          (some #(partly outfits %) (remove yes ss)) (str "承認の文に、入れる着の一部だけの話がある: 「" (first (filter #(partly outfits %) (remove yes ss))) "」")
          (and chose asked (not= chose (plain answer))) (str "問いへの答えが「" answer "」ではない")
          (every? #(and (= (version %) (get (apply merge {} (vals yes)) (plain (label %)))) (= #{(version %)} (versions t %))) outfits) nil ; 着と版の全部が、言い切った文に並んでいる
          (empty? q) "入れる着の全部を、版まで並べて、VRChat へ入れてよいと言い切った文が無い。この承認の元になった問い（kiku の「許可の照合」の行）も、票に見つからない"
          (or (next q) (not= mark (:mark asked))) "問いの「許可の照合」の印が、いま入れようとしている物（着・版・一式）と違う。聞き直す"
          (not (or chose (seq yes))) (str "答えが「" answer "」だけだと読めない")
          (or (partly outfits t) (not-every? #(contains? #{#{} #{(version %)}} (versions t %)) outfits)) "承認の文の着・版が、入れる物と違う")))
(defn known-labels "台帳にある着の呼び名" [ledger] (distinct (keep #(second (re-matches #"ひとはこ (.+) v[0-9]+" (str %))) (mapcat (fn [{:keys [current pending]}] (cons (:name current) (get-in pending [:plan :names]))) (vals (:series ledger))))))
(defn questions "票に書いてある問いの「許可の照合」の行" [{:keys [vault]} ticket]
  (for [[_ t m a r] (re-seq #"許可の照合: (BOXP-[0-9]+) `([0-9a-f]{12})` 答え=(\S+) 回=([0-9A-Za-z-]+)" (slurp (str vault "/Tickets/" ticket ".md")))] {:ticket t :mark m :answer a :run r}))

;; ---- 許可の3つのファイル（kyoka.json・口の名前・口を入れるか）
(defn file-of [{:keys [repo]} n] (str repo "/" place "/" n))
(defn check-shape "許可の形。決まりは kyoka.jq だけに書く" [o doc]
  (let [r (p/sh {:in doc} "jq" "-rs" "-L" (file-of o "") "import \"kyoka\" as k; k::chigai | join(\"、\")")] (when-not (and (zero? (:exit r)) (= "\n" (:out r))) (stop "許可の形が決まりに合わない: " (str/trim (str (:out r) (:err r)))))))
(defn swap-line [text re to what] (if (= 1 (count (re-seq re text))) (str/replace text re (java.util.regex.Matcher/quoteReplacement to)) (stop what " の、道具が書き換える行が1つではない")))
(defn wanted-files "許可の文に合う、3つのファイルの中身" [o doc]
  (let [{:keys [permit try]} (json/parse-string doc true) no (= "none" permit)]
    {"kyoka.json" doc
     "kustomization.yaml" (swap-line (slurp (file-of o "kustomization.yaml")) #"(?m)^resources: \[[a-z]*\]" (str "resources: [" (when-not no "uke") "]") "kustomization.yaml")
     "uke/relay.yaml" (-> (slurp (file-of o "uke/relay.yaml")) (swap-line #"name: hanei-uke-\S+ # 許可ごと" (str "name: hanei-uke-" permit "-" (if no 0 try) " # 許可ごと") "relay.yaml")
                          (swap-line #"hanei-kyoka: \S+ # 許可ごと" (str "hanei-kyoka: " permit " # 許可ごと") "relay.yaml"))}))
(defn put! [o doc] (check-shape o doc) (doseq [[n s] (wanted-files o doc)] (spit (file-of o n) s)))
(defn pretty [doc] (str (json/generate-string doc {:pretty true}) "\n"))
(defn show [{:keys [permit until outfits] :as k}] (if (= "none" permit) (println "許可なし") (println (str "許可 " permit "（try " (:try k) "、期限 " until "、" (if (pos? (left-s k)) (format "あと %.1f 時間" (/ (left-s k) 3600.0)) "期限切れ") "）: " (str/join "・" (map :name outfits))))))

;; ---- main に入った許可
(defn git [repo & args] (let [r (apply p/sh {:dir repo} "git" args)] (when (zero? (:exit r)) (:out r))))
(defn past "main に入った事のある許可。新しい順" [{:keys [repo]}]
  (when-not (git repo "rev-parse" "-q" "--verify" main-ref) (stop "main を読めない（先に git fetch origin）"))
  (for [c (str/split-lines (str (git repo "log" "--format=%H" main-ref "--" (str place "/kyoka.json")))) :when (seq c)] (json/parse-string (git repo "show" (str c ":" place "/kyoka.json")) true)))
(defn next-id [ticket ks] (let [t (str/lower-case ticket)] (str t "-" (inc (reduce max 0 (keep #(some-> (re-matches (re-pattern (str t "-([0-9]+)")) (str (:permit %))) second parse-long) ks))))))
(defn check-place [{:keys [repo]}]
  (let [k (slurp (str repo "/argoproj/vrchat-unity/kustomization.yaml"))]
    (when (re-find #"(?m)^\s*- hitohako\s*$" k) (stop "一回限りの仕組み（hitohako/）が置いてある。外れてから作る（同じ Unity を使うので、外れるまで常設の方は始まらない）"))
    (when-not (re-find #"(?m)^\s*- hanei\s*$" k) (stop "常設の仕組み（hanei/）を、まだ本番につないでいない"))))

;; ---- 計画と台帳
(defn plan-one "その着の計画 → [台帳 計画（もう入っていれば nil）]。同じ版・同じ一式の「結果待ち」があれば、その計画を使う。新しく作った物には、どの許可のために作ったかを書いておく（nashi が見る）" [ledger permit kit o {:keys [series set revision]}]
  (let [{:keys [current pending]} (series/entry ledger series) folder (str "Assets/" (:folder o)) {:keys [plan]} pending]
    (cond (= [revision (:name o)] [(:revision current) (:name current)]) [ledger nil]
          (and pending (= [revision (:sha256 kit) folder send-marks (:name o)] [(:revision pending) (get-in pending [:kit :sha256]) (:folder plan) (:state plan) (last (:names plan))])) [ledger plan]
          :else (let [[l p] (series/plan ledger {:series series :set set :revision (str revision) :kit (:file kit) :folder folder :scene (str "Assets/Scenes/" (:folder o) ".unity") :checker (str (:folder o) ".HitohakoChecker") :state send-marks :new-name (:name o)})] [(assoc-in l [:series (keyword series) :pending :permit] permit) p]))))

;; ---- する事
(defn kiku "本人に聞く文（見た目の採用と、VRChat へ入れてよいかを1回で）" [{:keys [ticket sets kit ledger page run] :as o}]
  (series/need o :ticket :sets :kit :run)
  (let [outfits (read-sets sets) facts (read-kit kit outfits) l (series/load-ledger ledger) n (count outfits) sha (series/sha256 kit)
        from (vec (for [f facts :let [{:keys [current pending]} (series/entry l (:series f))]] (do (when (and pending (not= (:revision f) (:revision pending))) (stop "台帳に、別の版の「結果待ち」がある: " (:planId pending))) (if-let [now (:revision current)] (if (> (:revision f) now) now (stop "いま入っている版（v" now "）より新しくない: " (:series f) " v" (:revision f))) (stop "まだ更新先が無い: " (:series f))))))]
    (println (str "【本人に決めてほしい事】ひとはこの" n "着ができました。見た目と、VRChat へ入れてよいかを、まとめて決めてください。\n"
                  (str/join (map #(str "・" (label %1) ": いま VRChat にある v" %2 " → **v" (version %1) "**\n") outfits from))
                  "比べるページ: " (or page "（場所）") "\n"
                  "1. この見た目で決めて、VRChat へも1回入れる\n2. 見た目だけ決める（VRChat へ入れるかは、後で別に聞く）\n3. 直してほしい（どの着の、どこを）\n"
                  "1 を選ぶと: いまの非公開の" n "体の中身を、同じ ID のまま1回ずつ入れ替えます。用意ができたら知らせるので、体ごとに Build & Publish と、権利の確認の OK を1回ずつ押してください（" (* 2 n) "回、" (inc (* 2 n)) "分ほど）。新しいアバターは増えず、公開にもなりません。本物の Unity の検査に通らなければ、送らずに報告します。\n"
                  "（承認を登録する人へ）本人の返事は、言葉を足さず・削らず、それだけを1つの【承認】に入れてください（例: 本人「1」）。説明は別の項目に分けてください。混ざると、許可を作れません。由来の行には、reply_id= と一緒に、この問いの event=" ticket "-" run "-blocked も入れてください。無いと、許可を作れません。\n"
                  "（担当向け）許可の照合: " ticket " `" (mark ticket outfits sha) "` 答え=1 回=" run))))
(defn tsukuru "承認から、許可・計画・台帳の「結果待ち」を作る" [{:keys [ticket cd sets kit ledger out mae together] :as o}]
  (series/need o :ticket :cd :sets :kit :out)
  (when (= "true" together) (stop "まとめて開く方式は、いまは使えない（次の着の絵と表紙から、前の着が使っていない質感が抜ける。仕様の4節の7）。--together を付けずに作る"))
  (let [h (hours o) _ (check-place o) outfits (read-sets sets) facts (read-kit kit outfits) kit {:file (str (fs/absolutize kit)) :sha256 (series/sha256 kit) :bytes (fs/size kit)} m (mark ticket outfits (:sha256 kit))
        a (approval o ticket cd) no (unapproved {:text (:text a) :event (:event a) :ticket ticket :outfits outfits :mark m :questions (questions o ticket) :known (known-labels (series/load-ledger ledger))}) _ (when no (stop no))
        ks (past o) live (first ks) before (or (when (and live (not= "none" (:permit live)) (pos? (left-s live))) live) (first (filter #(= [ticket cd] [(get-in % [:basis :ticket]) (get-in % [:basis :cd])]) ks)))
        _ (when (and before (not= mae (:permit before))) (stop "前の許可 " (:permit before) " が終わった事（hanei.sh log の「回 " (:permit before) " を終えました」）を確かめてから、--mae " (:permit before) " を付ける"))
        id (next-id ticket ks) raw (slurp ledger) [l plans] (reduce (fn [[l ps] [o f]] (let [[l p] (plan-one l id kit o f)] [l (conj ps p)])) [(series/load-ledger ledger) []] (map vector outfits facts))
        chosen (vec (keep (fn [[o p]] (when p o)) (map vector outfits plans))) _ (when (empty? chosen) (stop "もう全部入っている"))
        doc-plans (pretty {:plans (mapv #(into (sorted-map) %) (remove nil? plans))})
        doc (pretty (cond-> (array-map :permit id :until (until-in h) :try 1) together (assoc :together (parse-boolean together))
                      true (assoc :basis (array-map :ticket ticket :cd cd :approval (short-digest (:hash a)) :mark m) :kit (dissoc kit :file) :plans (array-map :sha256 (digest doc-plans) :bytes (count (.getBytes doc-plans "UTF-8"))) :outfits chosen)))]
    (check-shape o doc) (wanted-files o doc) ; 書けない物が無い事を、先に見る
    (when-not (= raw (slurp ledger)) (stop "台帳が、いま変わった。もう一度流す"))
    (fs/create-dirs out) (when-not (= l (series/load-ledger ledger)) (series/save! ledger l)) (spit (str out "/plans.json") doc-plans) (put! o doc)
    (show (json/parse-string doc true)) (println "計画:" (str out "/plans.json"))))
(defn miru "いまの許可と、3つのファイルが合っているか" [o]
  (let [doc (slurp (file-of o "kyoka.json"))] (check-shape o doc) (doseq [[n s] (wanted-files o doc)] (when-not (= s (slurp (file-of o n))) (stop n " が、許可と合っていない（手で直さず、道具で作り直す）"))) (show (json/parse-string doc true))))
(defn waits "この許可の着の「結果待ち」→ [台帳の名前 計画の番号 どの許可のために作ったか]" [l {:keys [kit outfits]}]
  (for [[s {{plan :plan k :kit id :planId made :permit} :pending}] (:series l) :when (and id (= [(:sha256 kit) send-marks] [(:sha256 k) (:state plan)]) (some #(= (last (:names plan)) (:name %)) outfits))] [s id made]))
(defn nobasu "期限を延ばす。やり直しの番号が上がるので、直した台本にも替わる" [{:keys [ledger] :as o}]
  (let [h (hours o) {:keys [permit basis outfits] :as k} (read-json (file-of o "kyoka.json")) _ (when (= "none" permit) (stop "許可が無い")) a (approval o (:ticket basis) (:cd basis))]
    (when-not (= (:approval basis) (short-digest (:hash a))) (stop "元の承認の行が、作った時から書き替わっている"))
    (when-not (= (count outfits) (count (waits (series/load-ledger ledger) k))) (stop "この許可の計画の「結果待ち」が、もう台帳に無い着がある（締めた計画を、もう一度流せるようにはしない）。同じ承認から、--mae " permit " を付けて作り直す"))
    (let [doc (pretty (-> k (assoc :until (until-in h)) (update :try inc)))] (put! o doc) (show (json/parse-string doc true)))))
(defn tomeru "すぐ止める: 期限を今にする。始まっていた回は、送っている体が終わるのを待ってから、片付けて終わる。口は残るので（1日）、結果を受け取って台帳を締められる" [o]
  (let [k (read-json (file-of o "kyoka.json")) _ (when (= "none" (:permit k)) (stop "許可が無い")) doc (pretty (assoc k :until (until-in 0)))] (put! o doc) (show (json/parse-string doc true))))
(defn nashi "許可を無くす。まだ main に入れていない許可なら、そのために作った台帳の「結果待ち」も消す（1度も送れないので）。main に入った許可のために作った計画を使い回していた時は、もう送ったかもしれないので残す" [{:keys [ledger] :as o}]
  (let [{:keys [permit] :as k} (read-json (file-of o "kyoka.json")) main? (set (map :permit (past o))) in-main (main? permit) l (series/load-ledger ledger)
        mine (for [[s id made] (waits l k)] [s id (or (nil? made) (main? made))])
        {ours false kept true} (group-by (comp boolean last) mine)]
    (put! o none) (println "許可なし")
    (cond (= "none" permit) nil
          in-main (println "この許可は main に入っているので、台帳は変えない。口も外れるので、結果をまだ受け取っていなければ、nashi ではなく tomeru を使う")
          :else (do (when (seq ours) (series/save! ledger (reduce (fn [l [s]] (update-in l [:series s] dissoc :pending)) l ours)) (println "台帳の「結果待ち」を消した:" (str/join " " (map second ours))))
                    (when (seq kept) (println "前の許可のために作った計画なので、「結果待ち」を残した:" (str/join " " (map second kept))))))))
(defn tojiru "終わった回の様子（hanei.sh state）と結果（回の終わりに置かれる owari.tar）で、台帳の「結果待ち」を締める。始まらないまま期限が来た回（流す側が、様子に expired と書いた時だけ）は、様子だけで締める。計画を受け取っていない回では、この許可のために作った計画だけを「送っていない」で締める（使い回した計画は、前の回で送っているかもしれない）" [{:keys [ledger plans state kekka] :as o}]
  (series/need o :plans :state)
  (let [{:keys [permit until outfits] :as k} (read-json (file-of o "kyoka.json")) s (read-json state) {:keys [id detail unsure updated] :as st} (:status s) never (= "expired" (:state st)) ps (:plans (read-json plans)) seen (into {} (map #(str/split % #"=" 2)) (remove str/blank? (str/split (str updated) #" ")))]
    ;; 様子が空なだけでは、始まらなかったとは言えない。許可の設定が届いていない間も、使い終わって3日たった後も、同じに見える
    (when-not st (stop "口の様子が空なので、始まらなかったとは、まだ言えない（始まらないまま期限が過ぎたら、流す側が様子にそう書く）。少し待って、取り直す"))
    (when-not (and (= id permit) (= (series/sha256 plans) (get-in k [:plans :sha256]))) (stop "別の回の様子か、別の計画"))
    (if never
      (when-not (and (= until (:until s)) (not (pos? (left-s k)))) (stop "いまの許可が、始まらないまま期限が来たとは言えない（手元の期限は " until "、口が読んだのは " (or (:until s) "読めない") "）"))
      (do (series/need o :kekka) (when-not (and (= "owari" (:state st)) (str/starts-with? (str detail) "片付けました")) (stop "回が、まだ終わっていない: " detail))))
    (when-not (str/blank? unsure) (stop "送信の成否が分からない体がある: " unsure))
    (let [names (when-not never (let [r (p/sh "tar" "tf" kekka)] (if (zero? (:exit r)) (str/split-lines (:out r)) (stop "結果を読めない: " kekka)))) n (first (filter #(str/ends-with? % "/plans.json") names)) l (series/load-ledger ledger)]
     (when (and n (not= (get-in k [:plans :sha256]) (digest (:out (p/sh "tar" "xOf" kekka n))))) (stop "その回が受け取ったのは、別の計画"))
     (when-not n (doseq [{:keys [series planId]} ps :when (not= permit (get-in l [:series (keyword series) :pending :permit]))] (stop "この回は計画を受け取っていない。" planId " は、前の許可のために作った計画なので、前の回で送ったかどうかが、ここでは分からない。もう一度許可を作り直して、その回の結果で締める")))
     (fs/with-temp-dir [t {}]
      (series/save! ledger
        (reduce (fn [l [{:keys [id] :as outfit} {:keys [planId series name] :as p}]]
                  (let [r (when n (p/sh "tar" "xOf" kekka "--wildcards" (str "*/send/" planId "/result"))) line (when (and r (zero? (:exit r))) (not-empty (:out r))) f (str t "/r")]
                    (when-not (= (get seen id) (some-> line (str/split #"\t") first)) (stop "様子と結果が合わない: " (:name outfit) "（様子 " (get seen id) "、結果 " (some-> line (str/split #"\t") first) "）"))
                    (spit f (or line (str/join "\t" ["unchanged" planId (:id p) name "送っていない"]))) ; 送信中の印も結果も無い
                    (println (str (:name outfit) ": " (or (get seen id) "送っていない"))) (series/close l {:series series :result f})))
                l (map vector outfits ps)))))
    (println "台帳を閉じた")))
(defn run [& [cmd & args]]
  (when (odd? (count args)) (stop "引数は --名前 値 の組にする"))
  (let [vault (System/getenv "CODEX_TASK_BOARD_VAULT") given (into {} (map (fn [[k v]] [(keyword (str/replace k #"^--" "")) v]) (partition 2 args))) v (:vault given vault)
        o (merge {:vault v :ledger (str v "/Projects/hitohako-3d/vrchat-series.json") :repo (str (fs/normalize (fs/path here "../../.."))) :todos "/opt/codex-workspace/task-board/task_board_todos.bb" :run (System/getenv "CODEX_TASK_BOARD_RUN_ID")} given)]
    (case cmd "kiku" (kiku o) "tsukuru" (tsukuru o) "miru" (miru o) "nobasu" (nobasu o) "tomeru" (tomeru o) "nashi" (nashi o) "tojiru" (tojiru o)
      (stop "使い方: kyoka.bb kiku|tsukuru|miru|nobasu|tomeru|nashi|tojiru --名前 値 …（README.md）"))))
(when (= *file* (System/getProperty "babashka.file"))
  (try (apply run *command-line-args*) (catch clojure.lang.ExceptionInfo e (if (:stop (ex-data e)) (do (binding [*out* *err*] (println "止めました:" (ex-message e))) (System/exit 1)) (throw e)))))
