#!/usr/bin/env bb
;; 許可を作る道具（scripts/vrchat-unity/hanei/kyoka.bb）と、許可の形（argoproj/vrchat-unity/hanei/kyoka.jq）の試験（BOXP-1548）。
;; 期待値は vault の Projects/hitohako-3d/vrchat-standing-reflection-spec.md 2節（作る時の6つ・受け口）と5節（1回で聞く）から決めた。通信はしない。承認の文も票も台帳も、ここで作った物だけを使う。
;; 使い方: bb tests/vrchat-unity/hanei-kyoka-test.bb（どこでも流せる。約3秒）
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json] '[clojure.string :as str])
(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../.."))))
(def tool (str root "/scripts/vrchat-unity/hanei/kyoka.bb"))
(def hanei "argoproj/vrchat-unity/hanei")
(def bad (atom 0))
(def good (atom 0))
(defn ok [what pass & more] (if pass (do (swap! good inc) (println "ok  " what)) (do (swap! bad inc) (println "FAIL" what) (doseq [m more] (println "      " m)))))
(when-not (fs/exists? tool) (println "FAIL kyoka.bb が無い") (System/exit 1))
(load-file tool)
(defn sh [& args] (let [r (apply p/sh args)] (when-not (zero? (:exit r)) (throw (ex-info (str "試験の用意に失敗: " (:cmd r) (:err r)) {}))) (:out r)))
(defn run "道具をそのまま流す → [通ったか 出した文]" [& args]
  (let [out (java.io.StringWriter.)] (try (binding [*out* out] (apply (resolve 'kyoka/run) args)) [true (str out)]
                                          (catch clojure.lang.ExceptionInfo e (if (:stop (ex-data e)) [false (ex-message e)] (throw e))))))

;; ---- 許可の形。1つの jq で全部を見る
(def sha (apply str (repeat 64 "a")))
(def base {:permit "boxp-9-1" :until "2027-01-03T00:00:00Z" :try 1 :basis {:ticket "BOXP-9" :cd "CD-02" :approval "0123456789ab" :mark "ba9876543210"} :kit {:sha256 sha :bytes 70000000} :plans {:sha256 sha :bytes 3000}
           :outfits [{:id "henshin" :folder "HitohakoHenshin7" :name "ひとはこ 変身後 v7" :rank "VeryPoor" :memo "薙刀を足した" :tracking 8 :braid 0 :extras 2}
                     {:id "kani" :folder "HitohakoKani10" :name "ひとはこ 簡易フォーム v10" :rank "Medium" :memo "薙刀を足した" :tracking 8 :braid 9.7 :extras 2}]})
(def nth-outfit (fn [n] {:id (str "chaku" n) :folder (str "HitohakoChaku" n) :name (str "ひとはこ 着 v" n) :rank "Medium" :memo "x" :tracking 0 :braid 0 :extras 0}))
(def text-of (fn [n] (apply str (repeat n "あ"))))
(def shapes
  (concat
   (for [[what d] {"見本" base "まとめて開くかを書いた" (assoc base :together false) "指摘が200字" (assoc-in base [:outfits 0 :memo] (text-of 200)) "try が99" (assoc base :try 99) "12着" (assoc base :outfits (mapv nth-outfit (range 1 13))) "none だけ" {:permit "none"}}] [what true [d]])
   (for [k [:permit :until :try :basis :kit :plans :outfits]] [(str (name k) " が無い") false [(dissoc base k)]])
   (for [[path ks] {[:basis] [:ticket :cd :approval :mark] [:kit] [:sha256 :bytes] [:plans] [:sha256 :bytes] [:outfits 0] [:id :folder :name :rank :memo :tracking :braid :extras]} k ks] [(str (str/join "." (map #(if (keyword? %) (name %) %) path)) "." (name k) " が無い") false [(update-in base path dissoc k)]])
   (for [path [[:x] [:basis :x] [:kit :x] [:plans :x] [:outfits 0 :x]]] [(str "決めていない項目がある: " path) false [(assoc-in base path 1)]])
   (for [[path vs] {[:permit] ["BOXP-9-1" "-a" "a_b" (apply str (repeat 49 "a")) "boxp-9-1\n" "" 1 "none"] [:until] ["2027-01-03T00:00:00" "2027-01-03T00:00:00+09:00" "2027-02-30T00:00:00Z" "2027-01-03T00:00:00.5Z" "2027-01-03T00:00:00Z\n" 1800000000 nil] [:try] [0 100 1.5 "1" nil] [:together] ["true" 1 nil]
                    [:basis :ticket] ["BOXP-" "X-1" "BOXP-9\n"] [:basis :cd] ["CD-1" "TD-01" "CD-02\n"] [:basis :approval] ["0123456789a" "0123456789abc" "0123456789AB"] [:basis :mark] ["" nil]
                    [:kit :sha256] [(subs sha 1) (str sha "a") (str/upper-case sha)] [:kit :bytes] [0 1.5 1073741825 "1"] [:plans :bytes] [0 1048577]
                    [:outfits] [[] (mapv nth-outfit (range 1 14)) {} nil] [:outfits 0 :id] ["Henshin" "1a" "a-b" (apply str (repeat 17 "a")) "kani"] [:outfits 0 :folder] ["Hitohako7" "hitohakoHenshin7" "HitohakoHenshin07" "HitohakoHenshin" "HitohakoHenshin/7" "HitohakoHenshin8" "HitohakoHenshin7\n"]
                    [:outfits 0 :name] ["ひとはこ 変身後" "変身後 v7" "ひとはこ 変身後 v8" "ひとはこ 変身後 v7\n" "ひとはこ 変\t身後 v7" (str "ひとはこ " (text-of 60) " v7")] [:outfits 0 :rank] ["Good" "medium" ""] [:outfits 0 :memo] ["" (text-of 201) "a\tb" "a\nb" 1]
                    [:outfits 0 :tracking] [-1 100 1.5 "8"] [:outfits 0 :braid] [-1 91 "0"] [:outfits 0 :extras] [-1 "2"]} v vs] [(str "形が違う " (str/join "." (map #(if (keyword? %) (name %) %) path)) " = " (pr-str (if (and (string? v) (> (count v) 30)) (str (subs v 0 20) "…") (if (coll? v) (count v) v)))) false [(assoc-in base path v)]])
   (for [w ["avtr_01234567-0123-0123-0123-0123456789ab" "avtr_" "usr_x" "https://example.com/" "http://x"]] [(str "公開の置き場に書けない物: " w) false [(assoc-in base [:outfits 0 :memo] (str "前の物は " w))]])
   [["同じ場所の着が2つ" false [(assoc-in base [:outfits 1 :folder] "HitohakoHenshin7")]] ["同じ名前の着が2つ" false [(assoc-in base [:outfits 1 :name] "ひとはこ 変身後 v7")]] ["JSON が2つ" false [base base]] ["何も無い" false []] ["none に、ほかの項目がある" false [{:permit "none" :x 1}]] ["並び" false [[base]]] ["数" false [1]]]))
(let [r (json/parse-string (:out (p/sh {:in (json/generate-string (map last shapes))} "jq" "-c" "-L" (str root "/" hanei) "import \"kyoka\" as k; map(k::chigai)")))]
  (doseq [[[what want] got] (map vector shapes r)] (ok (str "許可の形: " what (if want "（よい）" "（だめ）")) (= want (empty? got)) got))
  (ok "形の例の数だけ答えが返る" (= (count shapes) (count r))))

;; ---- 承認の文の読み方
(def outfits (:outfits base))
(def run-id "20270101T000000Z-aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
(def asked {:ticket "BOXP-9" :mark "ba9876543210" :answer "1" :run run-id})
(defn why [text & {:keys [event questions targets known] :or {event (str "BOXP-9-" run-id "-blocked") questions [asked] targets outfits known ["夏制服" "私服"]}}]
  ((resolve 'kyoka/unapproved) {:text text :event event :ticket "BOXP-9" :outfits targets :mark "ba9876543210" :questions questions :known known}))
(doseq [t ["変身後 v7 と簡易フォーム v10 を採用し、VRChat へも1回入れる" "変身後v7・簡易フォームv10のみ、既存の2体を同一IDのまま各1回更新。新規登録・公開・無断再送なし。Build & Publishと権利確認は本人のみ" "変身後第7版と簡易フォーム第10版をVRChatへ反映" "変身後ｖ７、簡易フォームｖ１０をＶＲＣｈａｔへ入れてよい" "VRChat の変身後は v5 → v7、簡易フォームは v9→v10 に更新してよい" "変身後v7・簡易フォームv10のみ、既存の本人非公開2体を同一IDのまま各1回更新。通常マージと反映・組み立て・検査、本人操作後の照合と後片付けまで。権利確認は本人のみ。新規登録・無断再送なし" "変身後 v7 と簡易フォーム v10 を採用。今回限り、非公開の2体を同じIDのまま更新することを承認"
           "変身後 v7・簡易フォーム v10 で決めた。VRChat へ入れて" "変身後 v7・簡易フォーム v10 を VRChat へ入れてもいいよ" "変身後 v7・簡易フォーム v10 の VRChat への反映をお願いします" "変身後 v7・簡易フォーム v10 を、非公開のまま更新可" "変身後 v7・簡易フォーム v10 を VRChat へ入れる。公開は不可" "変身後（薙刀つき）v7と簡易フォーム（薙刀つき）v10をVRChatへ1回。検査が不合格なら送らない"
           "変身後 v7 を採用し、VRChat へも1回入れる。簡易フォーム v10 を採用し、VRChat へも1回入れる" "変身後 v7 と簡易フォーム v10 を採用。どちらも VRChat へ1回ずつ入れてよい" "変身後 v7 と簡易フォーム v10 を採用。今回だけ VRChat へ入れてよい。ただし、検査が不合格なら送らない" "夏制服 v12・変身後 v7・簡易フォーム v10 を、同じIDの3体へ各1回更新"]]
  (ok (str "承認の文に、着と版が全部ある: " t) (nil? (why t :questions [])) (why t :questions [])))
(doseq [[t w] {"変身後と簡易フォームを採用し、VRChat へも入れる" "版が無い" "変身後 v7 と簡易フォームを VRChat へ入れる" "1着だけ版が無い" "変身後と簡易フォーム v10 を VRChat へ入れる" "変身後の版が無い" "変身後 v6 と簡易フォーム v10 を VRChat へ入れる" "版が違う" "変身後 v70 と簡易フォーム v10 を VRChat へ入れる" "版が違う（70）"
               "変身後 v7 を VRChat へ入れる" "書いていない着がある" "変身後 v7 と簡易フォーム v10 の見た目を採用" "反映の言葉が無い" "" "空" "変身後 v7 と簡易フォーム v10 を採用。VRChat への反映は別承認" "別承認" "変身後 v7 と簡易フォーム v10 を採用。VRChat へ入れるのは別途本人承認" "別途" "変身後 v7 と簡易フォーム v10 は見た目だけ採用。VRChat は後で" "見た目だけ"
               "変身後 v7 と簡易フォーム v10 を採用。VRChat へはまだ入れない" "まだ" "変身後 v7 と簡易フォーム v10 の VRChat への反映は保留" "保留" "変身後 v7 と簡易フォーム v10 の VRChat 更新は見送り" "見送り" "変身後 v7 と簡易フォーム v10 を採用。今回の選択は VRChat 送信の承認ではない" "承認ではない" "変身後 v7 と簡易フォーム v10 を採用。VRChat へは入れない" "入れない"
               ;; 名前・版・「反映」の言葉はそろっているが、言い切っていない（本物の承認の文で、作れてしまった形）
               "反映について確認：変身後 v7 と簡易フォーム v10" "確認だけ" "変身後 v7 と簡易フォーム v10 を採用。反映を待たず完了。次の一括更新の元に使う" "使い道だけ" "変身後 v7 と簡易フォーム v10 を採用。一括更新の元に使う。VRChat 送信の承認は含まない" "承認は含まない" "変身後 v7 と簡易フォーム v10 を採用し、VRChat へ入れる。送信の承認は含まず" "承認は含まず" "変身後 v7 と簡易フォーム v10 を採用。ページへ採用を反映。VRChat 送信は別判断" "別判断" "変身後 v7 と簡易フォーム v10 を VRChat へ入れる。送信は別判断" "別判断"
               "変身後 v7 と簡易フォーム v10 を VRChat へ入れるか検討" "検討" "変身後 v7 と簡易フォーム v10 を VRChat へ入れてよいか聞く" "聞く" "変身後 v7 と簡易フォーム v10 を VRChat へ入れてよい？" "問い" "変身後 v7 と簡易フォーム v10 を VRChat へ入れる準備をしてよい" "準備だけ" "変身後 v7 と簡易フォーム v10 の VRChat への反映方法を調べてよい" "調べるだけ" "変身後 v7 と簡易フォーム v10 の VRChat 更新は、次の票の後に聞く" "後に聞く" "変身後 v7 と簡易フォーム v10 の VRChat への反映を承認するかは明日決める" "明日決める"
               "変身後 v7 と簡易フォーム v10 を VRChat の一括更新の対象にする" "対象にするだけ" "変身後 v7 と簡易フォーム v10。VRChat への上書き・送信・公開は不可" "不可" "変身後 v7 と簡易フォーム v10 を採用。VRChat への送信、公開は禁止" "禁止" "変身後 v7 と簡易フォーム v10 の VRChat 更新なし" "なし" "変身後 v7 と簡易フォーム v10 を VRChat へ入れる、という話ではない" "打ち消し" "変身後 v7 と簡易フォーム v10 を採用。VRChat への反映は未承認" "未承認" "変身後 v7 と簡易フォーム v10 を採用。VRChat へ入れるのはまだ" "まだ" "腕も直ったら、変身後 v7 と簡易フォーム v10 を VRChat へ入れる" "条件が付いている"
               "変身後は v5 → v7、簡易フォームは v9→v10 に更新してよい" "どこを更新するかが無い" "変身後 v7 と簡易フォーム v10 の採用を、制作のページへ反映" "行き先が違う" "変身後7D v1 と簡易フォーム v10 を VRChat へ1回入れる" "版の読み違い（7D）" "変身後7 と簡易フォーム10 を VRChat へ1回入れる" "版の形が違う"
               ;; 着と版は全部あるが、言い切った文が、一部の着の話
               "変身後 v7 を採用し、VRChat へも1回入れる。簡易フォーム v10 も採用する" "片方だけ言い切った" "変身後 v7 と簡易フォーム v10 を採用。変身後だけ VRChat へ1回入れる" "片方だけ" "変身後 v7 と簡易フォーム v10 を採用。片方だけ VRChat へ1回入れる" "片方だけ（名前なし）" "変身後 v7 と簡易フォーム v10 を採用。1体のみ VRChat へ1回入れる" "1体のみ（名前なし）"
               "簡易フォーム v10 を除き、変身後 v7 を VRChat へ入れる" "除く" "変身後 v7・簡易フォーム v10 のうち、簡易以外を VRChat へ入れる" "以外" "変身後 v7 と簡易フォーム v10 を VRChat へ入れる。ただし簡易は明日" "ただし" "変身後 v7 と簡易フォーム v10 を VRChat へ入れる。簡易は次回" "次回"
               ;; 知らない言葉が混じる・縮めた呼び方・ほかの着の話
               "変身後 v7 と簡易フォーム v10 を VRChat へ入れる。簡易は来月" "縮めた呼び方で、片方の話" "変身後 v7 と簡易フォーム v10 を採用。簡易を VRChat へ1回入れる" "縮めた呼び方" "変身後 v7 と簡易フォーム v10 を採用。夏制服 v12 を VRChat へ1回入れる" "ほかの着の話" "簡易フォーム v10 は見た目を採用し、変身後 v7 は VRChat へ1回入れる" "1つの文の中で、片方だけ言い切った" "変身後 v7・簡易フォーム v10 のうち、変身後 v7 を VRChat へ1回入れる" "のうち"
               "変身後 v7 と簡易フォーム v10 を試しに VRChat へ入れる" "知らない言葉" "変身後 v7 と簡易フォーム v10 を VRChat へ2回入れる" "2回" "変身後 v7 と簡易フォーム v10 を同じIDの3体へ各1回更新" "体の数が合わない" "変身後 v7 と簡易フォーム v10 を VRChat へ入れる承認をお願いします" "承認のお願い" "変身後 v7 と簡易フォーム v10 を VRChat へ入れた" "済んだ話" "変身後 v7 と簡易フォーム v10 を VRChat へ1回入れる。変身後 v8 も作る" "別の版も出てくる" "変身後 v7 と簡易フォーム v10 を VRChat へ1回入れる。腕の直しが終わったら" "条件が付いている（別の文）"}]
  (ok (str "承認の文からは作らない（" w "）: " t) (some? (why t :questions []))))
(doseq [t ["1" "1：この見た目で決めて、VRChatへも1回入れる。" "１。両方採用し反映" "本人「1」：この見た目で決めて VRChat へも1回入れる" "本人1：採用と反映" "本人選択1。変身後v7・簡易フォームv10を各1回更新" "この見た目で決めて、VRChat へも1回入れる" "1。今回だけ" "1でお願いします" "1番で" "1がいい" "1！" "1（この見た目で決めて、VRChat へも1回入れる）" "1です。2体とも1回ずつ更新" "本人選択1。変身後v7・簡易フォームv10を各1回更新。新規登録・公開なし。権利確認は本人のみ"]]
  (ok (str "問いへの返事で作れる: " t) (nil? (why t)) (why t)))
(doseq [[t w] {"2：見た目だけ決める" "見た目だけ" "2" "番号が違う" "3：簡易フォームの柄を直して" "直し" "10：この案" "番号が違う（10）" "1：ただし簡易フォームは直してほしい" "片方の着だけが出てくる" "1：変身後v7だけ入れる" "片方の着だけ" "1。変身後v7を VRChat へ1回入れる" "片方の着だけを言い切った" "1：変身後v6・簡易フォームv10を入れる" "版が違う" "1。変身後7・簡易フォーム10を各1回更新" "版の形が違う" "1。変身後v7を入れる。簡易フォームv10を入れる。夏制服v12も入れる" "一覧に無い着も入れる" "1：見た目を採用。VRChat への反映は別承認" "別承認" "進めて" "番号も文も無い" "1：見た目を採用。VRChat 送信の承認は含まない" "承認は含まない" "1：採用。VRChat 送信は別判断" "別判断" "1：見た目を採用。VRChat はまだ" "まだ"
               "2を選択。VRChat へも1回入れるのはまだ先" "番号が違う（2を）" "2を選ぶ。VRChat へも1回入れる、は後日" "番号が違う（2を）" "「VRChat へも1回入れる」は選ばない" "選ばない" "この見た目で決める。VRChat へも1回入れるなら明日" "条件が付いている" "VRChat へも1回入れるかを相談したい" "相談" "1。腕も直ったら入れる" "条件が付いている" "1、簡易は次回" "次回" "1。簡易は後日" "後日" "1。ただし簡易は明日" "ただし" "1。簡易以外" "以外" "1。簡易は除く" "除く" "1。片方だけ" "片方だけ" "片方だけ VRChat へも1回入れる" "片方だけ（番号なし）" "1：1体のみ" "1体のみ" "1、簡易は来月" "縮めた呼び方" "1。簡易は来月" "縮めた呼び方（別の文）" "1と3" "2つ選んだ" "1、3" "2つ選んだ" "1かな" "迷い" "1？" "問い" "1（簡易は来月）" "縮めた呼び方（かっこ）" "1、変身後v7・簡易フォームv10を各1回更新。簡易は来月" "縮めた呼び方（全部言った後）" "1。1体のみ" "体の数が合わない（別の文）"}]
  (ok (str "問いへの返事からは作らない（" w "）: " t) (some? (why t))))
;; 全部の文が読めた時だけ使う（仕様2節の3）。作れる文に、読めない文・断りの文を1つ足すと、前に足しても後に足しても、どれも作らない。添えてよい決まった形なら、足しても作れる
(def direct-yes ["変身後 v7 と簡易フォーム v10 を採用し、VRChat へも1回入れる" "変身後第7版と簡易フォーム第10版をVRChatへ反映" "変身後 v7 と簡易フォーム v10 を採用。どちらも VRChat へ1回ずつ入れてよい" "変身後v7・簡易フォームv10のみ、既存の本人非公開2体を同一IDのまま各1回更新" "変身後 v7 と簡易フォーム v10 を VRChat へ入れましょう"])
(def reply-yes ["1" "1でお願いします" "1で進めましょう" "はい、1で" "1でOK" "1でいいです" "1にします" "1に決めます" "1を選びます" "1でよろしくお願いします" "1（この見た目で決めて、VRChat へも1回入れる）" "この見た目で決めて、VRChat へも1回入れる" "本人選択1。変身後v7・簡易フォームv10を各1回更新"])
(def no-more ["送信は禁止" "許可しません" "来月にお願いします" "採用まで" "見た目まで" "検査まで" "組み立てと検査まで" "組み立てと検査と後片付けまで" "反映なし" "新規登録・更新なし" "送信不可" "入れるのは中止" "反映は延期" "反映は待って" "様子を見る" "やめておく" "まだ" "保留" "髪の色は迷っている" "腕も直す" "週末に" "年明けから" "公開して" "3体とも" "2回ずつ" "v99" "確認だけ" "準備だけ" "この案だけ" "採用だけ" "考えておく" "承認を取り消す" "いらない" "反映は不要" "要相談" "反映は本人のみ" "VRChat はこのままで" "VRChat はいいです" "入れてよいか" "入れたら" "検査が不合格なら送らないし合格でも送らない" "検査が不合格なら送らないことを承認" "検査が不合格でも送る" "（検査が不合格なら送らない、合格でも保留）" "VRChat は本人が決めます" "本人が選ぶ" "変身後 v8 と簡易フォーム v11 を採用" "簡易フォーム v10 だけ採用"])
(def may-add ["新規登録・公開・無断再送なし" "素材改善案の追加・新規登録・他ID変更・無断再送なし" "公開は不可" "権利確認は本人のみ" "Build & Publishと権利確認は本人のみ" "通常マージと反映・組み立て・検査、本人操作後の照合と後片付けまで" "Unity未使用を確認しCD-01の台帳記入・lolice#2294の通常マージと反映・組み立て・検査、本人操作後の照合と後片付けまで" "検査が不合格なら送らない" "ただし、検査が不合格なら送らない" "今回だけ" "よろしくお願いします" "変身後 v7 と簡易フォーム v10 を採用"])
(doseq [[what texts qs] [["言い切った文" direct-yes []] ["問いへの返事" reply-yes [asked]]]
        :let [f #(why % :questions qs) bad (for [y texts n no-more s (cons (str y "。" n) (when (empty? qs) [(str n "。" y)])) :when (nil? (f s))] s) shut-out (for [y texts a may-add s [(str y "。" a)] :when (f s)] [s (f s)])]]
  (ok (str what ": そのままなら作れる（" (count texts) "通り）") (every? nil? (map f texts)) (pr-str (remove (comp nil? second) (map (juxt identity f) texts))))
  (ok (str what ": 読めない文・断りの文を1つ足すと作らない（" (* (if (empty? qs) 2 1) (count texts) (count no-more)) "通り）") (empty? bad) (str/join " / " (take 12 bad)))
  (ok (str what ": 添えてよい形の文を足しても作れる（" (* (count texts) (count may-add)) "通り）") (empty? shut-out) (pr-str (take 6 shut-out))))
(ok "着の名前の後のかっこは、付いている物の説明だけ" (and (nil? (why "変身後（薙刀つき）v7と簡易フォームv10をVRChatへ1回入れる" :questions [])) (every? #(some? (why (str "変身後（" % "）v7と簡易フォームv10をVRChatへ1回入れる") :questions [])) ["来月" "中止" "未定" "まだ"])))
(ok "かっこまで含めて台帳にある別の着の名前なら、その着として読む" (some? (why "変身後（薙刀つき）v7と簡易フォームv10をVRChatへ1回入れる" :questions [] :known ["変身後（薙刀つき）"])))
(ok "「不合格なら送らない」は、かっこや読点でつないであっても読む" (every? #(nil? (why (str (first direct-yes) %) :questions [])) ["（検査が不合格なら送らない）" "、検査が不合格なら送らない" "。不合格の場合は送らずに報告"]))
(ok "番号が違う返事からは、文に着と版と行き先が全部書いてあっても作らない" (every? #(some? (why (str % "。変身後v7・簡易フォームv10を VRChat へ1回入れる"))) ["2" "本人選択2" "3" "A"]))
(ok "問いの無い票の「本人選択A」は、続きの文で決まる" (nil? (why "本人選択A。変身後v7・簡易フォームv10を VRChat へ1回入れる" :questions [])))
(ok "問いを書いた回と、承認の event が違えば作らない" (some? (why "1" :event "BOXP-9-20270102T000000Z-aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee-blocked")))
(ok "event の無い承認からは、返事の道では作らない" (some? (why "1" :event nil)))
(ok "ほかの票の問いへの返事では作らない" (some? (why "1" :event (str "BOXP-8-" run-id "-blocked"))))
(ok "照合の印が違えば作らない（問いの後に一式を作り直した）" (some? (why "1" :questions [(assoc asked :mark "000000000000")])))
(ok "問いが無ければ作らない" (some? (why "1" :questions [])))
(ok "同じ回の問いが2つあって、片方だけが合う時は作らない（どちらへの返事か分からない）" (some? (why "1" :questions [asked (assoc asked :mark "000000000000")])))
(ok "前の回の問いが残っていても、返事の回の問いだけを見る" (nil? (why "1" :questions [(assoc asked :mark "000000000000" :run "20261231T000000Z-aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee") asked])))

;; ---- 道具を、仮の置き場・票・台帳・一式で流す
(def T (str (fs/create-temp-dir)))
(def id-of (fn [s] (str "avtr_" (format "%08x" (Math/abs (hash s))) "-0000-4000-8000-000000000000")))
(defn setup "仮の置き場を作る。着: 変身後 v5→v7、簡易フォーム v9→v10" [where]
  (let [d (str T "/" where) repo (str d "/repo") vault (str d "/vault") k (str d "/k/hitohako")]
    (doseq [x [(str repo "/" hanei) (str repo "/scripts/vrchat-unity") (str vault "/Tickets") (str d "/old") k]] (fs/create-dirs x))
    (fs/copy-tree (str root "/" hanei) (str repo "/" hanei) {:replace-existing true})
    (doseq [x ["hanei" "hitohako-update"]] (fs/copy-tree (str root "/scripts/vrchat-unity/" x) (str repo "/scripts/vrchat-unity/" x)))
    ((resolve 'kyoka/put!) {:repo repo} "{\"permit\": \"none\"}\n") ; main に、使い終わった許可や、いま動いている許可が入っていても、許可なしから始める
    (spit (str repo "/argoproj/vrchat-unity/kustomization.yaml") "resources:\n  - deployment.yaml\n  - hanei\n")
    (spit (str d "/sets.tsv") (str/join (for [o outfits] (str (str/join "\t" (map o [:id :folder :name :rank :memo :tracking :braid :extras])) "\n"))))
    (doseq [[o s r] [[(outfits 0) "s-henshin" 7] [(outfits 1) "s-kani" 10]]] (let [f (str k "/" (:folder o))] (fs/create-dirs (str f "/Editor")) (spit (str f ".meta") "guid") (spit (str f "/Hitohako.fbx") "fbx") (spit (str f "/series.json") (json/generate-string {:series s :set (:id o) :revision r}))))
    (spit (str k "/follow.tsv") "x\n") (sh {:dir (str d "/k")} "tar" "czf" (str d "/kit.tgz") "hitohako")
    (doseq [x ["h5" "k9"]] (spit (str d "/old/" x) x))
    (spit (str d "/ledger.json") (json/generate-string {:series {:s-henshin {:set "henshin" :current {:id (id-of "h") :name "ひとはこ 変身後 v5" :revision 5 :kit {:file (str d "/old/h5") :sha256 (series/sha256 (str d "/old/h5"))}} :plans 2}
                                                               :s-kani {:set "kani" :current {:id (id-of "k") :name "ひとはこ 簡易フォーム v9" :revision 9 :kit {:file (str d "/old/k9") :sha256 (series/sha256 (str d "/old/k9"))}} :plans 3}}}))
    (spit (str vault "/Tickets/BOXP-9.md") "# BOXP-9\n\n## Notes\n\n")
    ;; task_board_todos.bb の代わり。本物の `conditions list BOXP-N --vault V --json` と同じ形（項目の並び）を返す
    (spit (str d "/todos.bb") (str "(let [[_ _ t & more] (cons nil *command-line-args*)] (when-not (= [\"list\" \"BOXP-9\" \"--vault\" " (pr-str vault) " \"--json\"] (vec (rest *command-line-args*))) (System/exit 3)) (print (slurp " (pr-str (str d "/conditions.json")) ")))"))
    (sh {:dir repo} "git" "init" "-q" "-b" "main") (sh {:dir repo} "git" "config" "user.name" "t") (sh {:dir repo} "git" "config" "user.email" "t@example.invalid")
    {:d d :repo repo :vault vault :ledger (str d "/ledger.json")}))
(defn main! "いまの置き場を main に入れる（マージされた）" [{:keys [repo]}] (sh {:dir repo} "git" "add" "-A") (sh {:dir repo} "git" "commit" "-q" "--allow-empty" "-m" "x") (sh {:dir repo} "git" "update-ref" "refs/remotes/origin/main" "HEAD"))
(defn text-sha [s] (first (str/split (:out (p/sh {:in s} "sha256sum")) #" ")))
(defn approve! [{:keys [d]} & items] (spit (str d "/conditions.json") (json/generate-string (for [[id text more] items] (merge {:id id :kind "approval" :text text :in-force? true :hash (text-sha text) :children [(str "  - 由来: hermes-agent reply_id=x event=BOXP-9-" run-id "-blocked")]} more)))))
(def direct "変身後 v7 と簡易フォーム v10 を採用し、VRChat へも1回入れる")
(defn call [{:keys [d repo vault ledger]} cmd & args] (apply run cmd "--repo" repo "--vault" vault "--ledger" ledger "--todos" (str d "/todos.bb") args))
(defn make [{:keys [d] :as w} & args] (apply call w "tsukuru" "--ticket" "BOXP-9" "--cd" "CD-02" "--sets" (str d "/sets.tsv") "--kit" (str d "/kit.tgz") "--out" (str d "/out") args))
(defn files [{:keys [repo ledger d]}] (into {} (for [f (concat (map #(str repo "/" hanei "/" %) ["kyoka.json" "kustomization.yaml" "uke/relay.yaml"]) [ledger (str d "/out/plans.json")])] [f (when (fs/exists? f) (slurp f))])))
(defn permit-of [{:keys [repo]}] (json/parse-string (slurp (str repo "/" hanei "/kyoka.json")) true))
(defn refuses [w what part f] (let [b (files w) [pass out] (f)] (ok what (and (not pass) (str/includes? out part) (= b (files w))) (str (if pass "通ってしまった: " "訳: ") out) (when (not= b (files w)) "書いた物が変わった"))))
(defn ledger-of [{:keys [ledger]}] (:series (json/parse-string (slurp ledger) true)))
(def now-s (fn [] (quot (System/currentTimeMillis) 1000)))
(def until-s (fn [k] (.getEpochSecond (java.time.Instant/parse (:until k)))))

(let [w (setup "make") relay #(slurp (str (:repo w) "/" hanei "/uke/relay.yaml")) kust #(slurp (str (:repo w) "/" hanei "/kustomization.yaml")) before (files w)]
  (main! w)
  (ok "はじめは、許可なしで正しい" (first (call w "miru")) (second (call w "miru")))
  (ok "許可なしの時は、口も、口の名前の番号も無い" (and (= {:permit "none"} (permit-of w)) (str/includes? (kust) "\nresources: [] #") (str/includes? (relay) "  name: hanei-uke-none-0 # 許可ごと\n") (str/includes? (relay) "        hanei-kyoka: none # 許可ごと\n")))
  (approve! w ["CD-01" "制約" {:kind "constraint" :in-force? nil}] ["CD-02" direct {:in-force? false}])
  (refuses w "承認が有効でない（取り消し・直接書き足し）" "いま有効な【承認】ではない" #(make w))
  (approve! w ["CD-02" direct {:kind "constraint" :in-force? nil}]) (refuses w "【制約】からは作らない" "いま有効な【承認】ではない" #(make w))
  (approve! w ["CD-02" direct {:kind "constraint" :in-force? true}]) (refuses w "いま効いている【制約】からも作らない（道具の返す形が変わっても）" "いま有効な【承認】ではない" #(make w))
  (approve! w ["CD-03" direct]) (refuses w "その番号の項目が無い" "いま有効な【承認】ではない" #(make w))
  (approve! w ["CD-02" direct])
  (doseq [h ["0" "73" "-1" "x" "1.5"]] (refuses w (str "期限は72時間まで: " h) "--hours" #(make w "--hours" h)))
  (let [kf (str (:repo w) "/argoproj/vrchat-unity/kustomization.yaml") b (slurp kf)]
    (spit kf (str b "  - hitohako\n")) (refuses w "一回限りの仕組みが置いてある間は作らない" "一回限りの仕組み" #(make w))
    (spit kf (str/replace b "  - hanei\n" "")) (refuses w "まだ本番につないでいない間は作らない" "つないで" #(make w)) (spit kf b))
  (let [[pass out] (make w) k (permit-of w)]
    (ok "例: 承認から許可を作る" pass out)
    (ok "番号は 票-1、やり直しは1、元の承認が入る" (= ["boxp-9-1" 1 "BOXP-9" "CD-02" (subs (text-sha direct) 0 12)] [(:permit k) (:try k) (get-in k [:basis :ticket]) (get-in k [:basis :cd]) (get-in k [:basis :approval])]) k)
    (ok "期限は、断らなければ48時間" (< (- (* 48 3600) 60) (- (until-s k) (now-s)) (inc (* 48 3600))))
    (ok "着は、渡した一覧の順のまま" (= outfits (:outfits k)) (:outfits k))
    (ok "一式と計画の sha256 と大きさが入る" (= [(series/sha256 (str (:d w) "/kit.tgz")) (fs/size (str (:d w) "/kit.tgz")) (series/sha256 (str (:d w) "/out/plans.json")) (fs/size (str (:d w) "/out/plans.json"))] [(get-in k [:kit :sha256]) (get-in k [:kit :bytes]) (get-in k [:plans :sha256]) (get-in k [:plans :bytes])]))
    (ok "台帳に、その計画の「結果待ち」が入る" (= [["s-henshin-7-3" 7] ["s-kani-10-4" 10]] (map (juxt (comp :planId :pending) (comp :revision :pending)) ((juxt :s-henshin :s-kani) (ledger-of w)))) (ledger-of w))
    (ok "流す側（kai.sh）が受け取る計画になる" (zero? (:exit (p/sh "bash" "-c" "eval \"$(sed -n '/^good_plans() {/,/^}/p' \"$1/kai.sh\")\"; SETS=$2; N=/work/.ops/hanei/send; good_plans \"$3\"" "_" (str root "/" hanei) (str (:d w) "/sets.tsv") (str (:d w) "/out/plans.json")))))
    (ok "口の名前に、番号とやり直しの番号が入る" (and (str/includes? (relay) "  name: hanei-uke-boxp-9-1-1 # 許可ごと\n") (str/includes? (relay) "        hanei-kyoka: boxp-9-1 # 許可ごと\n")))
    (ok "口が入る" (str/includes? (kust) "\nresources: [uke] #"))
    (ok "見直しても正しい" (first (call w "miru")) (second (call w "miru")))
    (ok "git に置く物に、アバターの ID も、本人の言葉も、返信の番号も入らない" (not-any? #(re-find #"avtr_|採用し|reply_id|event=" (slurp (str %))) (filter fs/regular-file? (map #(str (:repo w) "/" hanei "/" %) ["kyoka.json" "kustomization.yaml" "uke/relay.yaml"]))))
    (let [b (dissoc (permit-of w) :until) l (slurp (:ledger w))] (make w) (ok "マージの前に作り直しても、番号も計画も台帳も同じ" (and (= b (dissoc (permit-of w) :until)) (= l (slurp (:ledger w))))))
    (make w "--together" "false") (ok "1着ずつ開く許可も作れる" (false? (:together (permit-of w)))) (make w)
    (refuses w "まとめて開く許可は作らない（次の着の絵と表紙から、質感が抜ける。仕様の4節の7）" "まとめて開く方式は、いまは使えない" #(make w "--together" "true")))
  (let [f (str (:repo w) "/" hanei "/kyoka.json") b (slurp f)]
    (spit f (str/replace b "boxp-9-1" "boxp-9-7")) (ok "手で番号を変えると、口と合わないのが分かる" (not (first (call w "miru"))))
    (spit f (str/replace b "VeryPoor" "Good")) (ok "手で形を壊すと分かる" (not (first (call w "miru")))) (spit f b)
    (let [kf (str (:repo w) "/" hanei "/kustomization.yaml") kb (slurp kf)] (spit kf (str/replace kb "[uke]" "[]")) (ok "許可があるのに口が無いと分かる" (not (first (call w "miru")))) (spit kf kb)))
  (ok "期限を延ばす" (first (call w "nobasu" "--hours" "72")))
  (let [k (permit-of w)] (ok "延ばすと、やり直しの番号と口の名前も上がる。ほかは同じ" (and (= [2 "boxp-9-1"] [(:try k) (:permit k)]) (< (- (* 72 3600) 60) (- (until-s k) (now-s)) (inc (* 72 3600))) (str/includes? (relay) "  name: hanei-uke-boxp-9-1-2 # 許可ごと\n") (= outfits (:outfits k)) (first (call w "miru")))))
  (refuses w "72時間より先へは延ばさない" "--hours" #(call w "nobasu" "--hours" "80"))
  (approve! w ["CD-02" direct {:kind "cancelled" :in-force? nil}]) (refuses w "承認が取り消されていたら、延ばさない" "いま有効な【承認】ではない" #(call w "nobasu"))
  (approve! w ["CD-02" (str direct "。") {}]) (refuses w "承認の行が書き替わっていたら、延ばさない" "書き替わ" #(call w "nobasu"))
  (approve! w ["CD-02" direct {:kind "cancelled" :in-force? nil}])
  (let [b (files w) k (permit-of w) l (slurp (:ledger w)) [pass out] (call w "tomeru")]
    (ok "止める: 期限だけが今になる。承認が取り消された後でも止められる" (and pass (= (dissoc k :until) (dissoc (permit-of w) :until)) (<= -5 (- (until-s (permit-of w)) (now-s)) 0)) out)
    (ok "止めても、口と台帳は変わらない（結果を受け取って、締めるため）" (and (= l (slurp (:ledger w))) (= (dissoc b (str (:repo w) "/" hanei "/kyoka.json")) (dissoc (files w) (str (:repo w) "/" hanei "/kyoka.json")))))
    (ok "止めた後の3つのファイルも、合っている" (let [[pass out] (call w "miru")] (and pass (str/includes? out "期限切れ")))))
  (approve! w ["CD-02" direct])
  (ok "none に戻す" (first (call w "nashi"))) (ok "戻すと、初めの3つのファイルと1字も違わない" (= (select-keys before (map #(str (:repo w) "/" hanei "/" %) ["kyoka.json" "kustomization.yaml" "uke/relay.yaml"])) (select-keys (files w) (map #(str (:repo w) "/" hanei "/" %) ["kyoka.json" "kustomization.yaml" "uke/relay.yaml"]))))
  (refuses w "許可が無ければ、延ばせない" "許可が無い" #(call w "nobasu")) (refuses w "許可が無ければ、止める物も無い" "許可が無い" #(call w "tomeru")))

;; 作った許可を使わずにやめる・始まらないまま期限が来た
(let [w (setup "stop") {:keys [d]} w waiting #(map (comp :planId :pending) ((juxt :s-henshin :s-kani) (ledger-of w))) re-kit (fn [s] (spit (str d "/k/hitohako/HitohakoKani10/Hitohako.fbx") s) (sh {:dir (str d "/k")} "tar" "czf" (str d "/kit.tgz") "hitohako"))
      state (fn [m] (spit (str d "/state.json") (json/generate-string (merge {:permit "boxp-9-1" :until "2027-01-01T00:00:00Z" :open false :in [] :out [] :status nil} m)))) close #(call w "tojiru" "--plans" (str d "/out/plans.json") "--state" (str d "/state.json"))]
  (main! w) (approve! w ["CD-02" direct]) (make w)
  (let [[pass out] (call w "nashi")] (ok "main に入れていない許可をやめると、台帳の「結果待ち」も消える" (and pass (= [nil nil] (waiting)) (str/includes? out "s-kani-10-4")) out))
  (re-kit "直した物") (let [[pass out] (make w)] (ok "直した一式で、改めて作れる。計画は新しい番号" (and pass (= ["s-henshin-7-4" "s-kani-10-5"] (waiting))) out))
  (spit (:ledger w) (json/generate-string (assoc-in (json/parse-string (slurp (:ledger w)) true) [:series :s-kani :pending :kit :sha256] "other"))) (call w "nashi")
  (ok "ほかの一式の「結果待ち」は消さない" (= [nil "s-kani-10-5"] (waiting)))
  (spit (:ledger w) (json/generate-string (update-in (json/parse-string (slurp (:ledger w)) true) [:series :s-kani] dissoc :pending))) (make w) (main! w)
  (let [b (waiting) [pass out] (call w "nashi")] (ok "main に入った許可をやめても、台帳は変えない（回が終わってから締める）" (and pass (= b (waiting)) (str/includes? out "tomeru")) out)) (sh {:dir (:repo w)} "git" "checkout" "-q" ".")
  (let [soon (:until (permit-of w)) l (slurp (:ledger w)) mi {:status {:id "boxp-9-1" :state "expired" :detail "始まらないまま、期限が過ぎました"} :out [{:name "status.json" :bytes 99}]}] ; mi＝流す側が、始まらなかったと書いた様子
    (doseq [[what m part] [["始まる前" {:open true} "空"] ["許可の設定が、まだ口に届いていない（例28）" {:until nil} "空"] ["延ばした期限が口に届いて、様子はまだ前のまま" (assoc mi :open true) "とは言えない"]]] (state (merge {:until soon} m)) (refuses w (str "期限が来るまで、始まらなかった回として締めない: " what) part close) (spit (:ledger w) l))
    (call w "tomeru")
    (let [over (:until (permit-of w))]
      (doseq [[what m part] [["流す側が、まだそう書いていない（例30。使い終わって3日たった許可の口も、同じに見える）" {} "空"] ["別の回の様子" (assoc-in mi [:status :id] "boxp-9-2") "別の回"] ["許可の設定が、まだ口に届いていない" (assoc mi :until nil) "とは言えない"] ["口が、延ばす前か止める前の期限を見ている" (assoc mi :until soon) "とは言えない"]]]
        (state (merge {:until over} m)) (refuses w (str "期限が来ても、始まらなかった回として締めない: " what) part close) (spit (:ledger w) l))
      (state (assoc mi :until over)) (let [[pass out] (close)] (ok "例31: 始まらないまま期限が来たと、流す側が書いた回は、結果が無くても「結果待ち」を消せる" (and pass (= [nil nil] (waiting))) out))
      (refuses w "例29: 締めた計画の許可は、もう延ばせない" "結果待ち" #(call w "nobasu")))))

;; 例18: 前の回で成否が分からないまま終わった計画を使い回した許可を、main に入れずにやめる
(let [w (setup "keep") waiting #(map (comp :planId :pending) ((juxt :s-henshin :s-kani) (ledger-of w))) led #(spit (:ledger w) (json/generate-string (update (json/parse-string (slurp (:ledger w)) true) :series %))) b ["s-henshin-7-3" "s-kani-10-4"]]
  (main! w) (approve! w ["CD-02" direct]) (make w) (make w)
  (let [[pass out] (call w "nashi")] (ok "main に入れないまま2回作ってからやめても、「結果待ち」は残らない" (and pass (= [nil nil] (waiting))) out))
  (led #(-> % (assoc-in [:s-henshin :plans] 2) (assoc-in [:s-kani :plans] 3))) (make w) (main! w)
  (let [[pass out] (make w "--mae" "boxp-9-1") k (permit-of w)] (ok "前の回が、成否が分からないまま終わっていたら、同じ計画で作り直す" (and pass (= "boxp-9-2" (:permit k)) (= b (waiting))) out))
  (let [[pass out] (call w "nashi")] (ok "例18: それを main に入れずにやめても、前の回の「結果待ち」は残る" (and pass (= b (waiting)) (= {:permit "none"} (permit-of w))) out))
  (let [[pass out] (make w "--mae" "boxp-9-1")] (ok "…次に作り直すと、また同じ計画を使う" (and pass (= b (waiting) (map :planId (:plans (json/parse-string (slurp (str (:d w) "/out/plans.json")) true))))) out))
  (call w "nashi") (led #(update % :s-henshin dissoc :pending)) (make w "--mae" "boxp-9-1")
  (let [[pass out] (call w "nashi")] (ok "この許可のために作った分だけが消える" (and pass (= [nil "s-kani-10-4"] (waiting))) out))
  (make w "--mae" "boxp-9-1") (led #(update-in % [:s-henshin :pending] dissoc :permit)) (let [b (waiting)] (call w "nashi") (ok "どの許可のために作ったかが書いていない「結果待ち」は、残す" (= b (waiting)))))

(let [w (setup "some") led #(spit (:ledger w) (json/generate-string (update (json/parse-string (slurp (:ledger w)) true) :series %)))] ; 承認には3着、入れるのはその中の2着（1着は、もう入ったか、不合格だった）
  (main! w) (approve! w ["CD-02" "夏制服 v12・変身後 v7・簡易フォーム v10 を VRChat へ各1回更新"])
  (refuses w "承認に、台帳にも一覧にも無い着が並んでいたら、読めないので作らない" "読めない文" #(make w))
  (led #(assoc % :s-seifuku {:set "seifuku" :current {:id (id-of "s") :name "ひとはこ 夏制服 v11" :revision 11} :plans 1}))
  (let [[pass out] (make w)] (ok "承認に並んだ着の一部だけでも作れる（ほかの着の名前は、台帳で分かる）" (and pass (= outfits (:outfits (permit-of w)))) out)))

(let [w (setup "again") led #(spit (:ledger w) (json/generate-string (update (json/parse-string (slurp (:ledger w)) true) :series %)))]
  (main! w) (approve! w ["CD-02" direct] ["CD-03" "変身後 v7・簡易フォーム v10 を VRChat へ1回入れる"]) (make w) (main! w)
  (refuses w "前の許可がまだ期限の中なら、終わったと確かめるまで次を作らない" "--mae boxp-9-1" #(make w)) (refuses w "確かめた番号が違えば作らない" "--mae boxp-9-1" #(make w "--mae" "boxp-9-0"))
  (refuses w "ほかの承認からでも同じ" "--mae boxp-9-1" #(call w "tsukuru" "--ticket" "BOXP-9" "--cd" "CD-03" "--sets" (str (:d w) "/sets.tsv") "--kit" (str (:d w) "/kit.tgz") "--out" (str (:d w) "/out")))
  (led #(-> % (update-in [:s-henshin :current] merge {:revision 7 :name "ひとはこ 変身後 v7" :kit (get-in % [:s-henshin :pending :kit])}) (update :s-henshin dissoc :pending)))
  (let [[pass out] (make w "--mae" "boxp-9-1") k (permit-of w)]
    (ok "同じ承認からの2枚目: まだ入っていない着だけ。番号の末尾が上がる" (and pass (= ["boxp-9-2" ["kani"]] [(:permit k) (map :id (:outfits k))])) out)
    (ok "2枚目の計画も、残りの着だけ" (= ["s-kani-10-4"] (map :planId (:plans (json/parse-string (slurp (str (:d w) "/out/plans.json")) true))))))
  (led #(-> % (update-in [:s-kani :current] merge {:revision 10 :name "ひとはこ 簡易フォーム v10" :kit (get-in % [:s-kani :pending :kit])}) (update :s-kani dissoc :pending)))
  (refuses w "もう全部入っていれば作らない" "もう全部" #(make w "--mae" "boxp-9-1")))

(let [w (setup "late")] (main! w) (approve! w ["CD-02" direct]) (make w)
     (let [f (str (:repo w) "/" hanei "/kyoka.json")] (spit f (str/replace (slurp f) #"\"until\"( ?: ?)\"[^\"]+\"" "\"until\"$1\"2027-01-01T00:00:00Z\"")) (spit f (str/replace (slurp f) "BOXP-9" "BOXP-8")) (spit f (str/replace (slurp f) "boxp-9-1" "boxp-8-1")) (main! w)
          (spit f (str/replace (slurp f) "2027-01-01T00:00:00Z" "2020-01-01T00:00:00Z")) (main! w))
     (let [[pass out] (make w)] (ok "ほかの票の、期限の過ぎた許可が残っていても作れる。番号は票ごと" (and pass (= "boxp-9-1" (:permit (permit-of w)))) out)))

(let [w (setup "kit") {:keys [d]} w sets (str d "/sets.tsv") b (slurp sets) re-kit #(sh {:dir (str d "/k")} "tar" "czf" (str d "/kit.tgz") "hitohako") sj (str d "/k/hitohako/HitohakoKani10/series.json") j (slurp sj)]
  (main! w) (approve! w ["CD-02" direct])
  (spit sj (str/replace j "10" "11")) (re-kit) (refuses w "一式の中の版が、着の一覧と違う" "版" #(make w)) (spit sj j)
  (fs/move (str d "/k/hitohako/HitohakoKani10.meta") (str d "/m")) (re-kit) (refuses w "一式に足りない物がある" "一式に無い" #(make w)) (fs/move (str d "/m") (str d "/k/hitohako/HitohakoKani10.meta"))
  (fs/move (str d "/k/hitohako/follow.tsv") (str d "/m")) (re-kit) (refuses w "一式に追従の表が無い" "一式に無い" #(make w)) (fs/move (str d "/m") (str d "/k/hitohako/follow.tsv")) (re-kit)
  (spit sets (str/replace b "Medium" "Good")) (refuses w "着の一覧が、許可の形に合わない" "着の一覧" #(make w)) (spit sets (str/replace b "\t2\n" "\n")) (refuses w "着の一覧の列が足りない" "8列" #(make w)) (spit sets b)
  (let [l (slurp (:ledger w)) edit #(spit (:ledger w) (json/generate-string (update (json/parse-string l true) :series %)))]
    (edit #(assoc-in % [:s-kani :pending] {:planId "s-kani-10-4" :revision 10 :kit {:file "/x" :sha256 "other"} :plan {}})) (refuses w "台帳に、別の一式の「結果待ち」がある" "結果" #(make w))
    (edit #(dissoc % :s-kani)) (refuses w "台帳に無い体（新しい1体）は扱わない" "台帳に無い" #(make w))
    (edit #(assoc-in % [:s-kani :current :revision] 12)) (refuses w "いま入っている版の方が新しい" "新しくない" #(make w)) (spit (:ledger w) l))
  (ok "直せば作れる" (first (make w)) (second (make w))))

(let [w (setup "ask") {:keys [d vault]} w ask #(call w "kiku" "--ticket" "BOXP-9" "--sets" (str d "/sets.tsv") "--kit" (str d "/kit.tgz") "--run" run-id "--page" "https://example.invalid/x")
      [pass text] (do (main! w) (approve! w) (ask)) t (str vault "/Tickets/BOXP-9.md")]
  (ok "聞く文ができる" pass text)
  (doseq [part ["変身後: いま VRChat にある v5 → **v7**" "簡易フォーム: いま VRChat にある v9 → **v10**" "1. この見た目で決めて、VRChat へも1回入れる" "2. 見た目だけ決める" "3. 直してほしい" "OK を1回ずつ押してください（4回、5分ほど）" "同じ ID のまま" "公開にもなりません" "https://example.invalid/x" "言葉を足さず・削らず、それだけを1つの【承認】に入れてください（例: 本人「1」）" (str "許可の照合: BOXP-9 `") (str "答え=1 回=" run-id) (str "由来の行には、reply_id= と一緒に、この問いの event=BOXP-9-" run-id "-blocked も入れてください。無いと、許可を作れません。")]] (ok (str "聞く文に入る: " part) (str/includes? text part) text))
  (ok "聞くだけでは、許可も台帳も変わらない" (= {:permit "none"} (permit-of w)))
  (let [l (slurp (:ledger w)) edit #(spit (:ledger w) (json/generate-string (update (json/parse-string l true) :series %)))]
    (edit #(assoc-in % [:s-kani :pending] {:planId "s-kani-11-1" :revision 11 :kit {:file "/x" :sha256 "other"} :plan {}})) (refuses w "別の版の「結果待ち」がある間は、聞かない" "別の版" ask)
    (edit #(dissoc % :s-kani)) (refuses w "更新先が無い体（新しい1体）は、聞かない" "台帳に無い" ask)
    (doseq [n [10 11]] (edit #(assoc-in % [:s-kani :current :revision] n)) (refuses w (str "いま入っている版より新しくない着は、聞かない（いま v" n "）") "新しくない" ask)) (spit (:ledger w) l))
  (spit t (str (slurp t) "- 2027-01-01 00:00:00 UTC [claude-opus]: " text "\n")) (approve! w ["CD-02" "1：この見た目で決めて、VRChatへも1回入れる"])
  (approve! w ["CD-02" "本人「1」"]) (let [[pass out] (make w)] (ok "聞く文に書いた例のとおりの登録（本人「1」）から、許可を作れる" pass out)) (call w "nashi") (approve! w ["CD-02" "1：この見た目で決めて、VRChatへも1回入れる"])
  (let [[pass out] (make w)] (ok "例: その問いへの「1」から、許可を作れる" pass out) (ok "照合の印が、許可に入る" (str/includes? text (str "`" (get-in (permit-of w) [:basis :mark]) "`"))))
  (call w "nashi") (spit (:ledger w) (json/generate-string (update (json/parse-string (slurp (:ledger w)) true) :series #(update-vals % (fn [e] (dissoc e :pending))))))
  (spit (str d "/k/hitohako/HitohakoKani10/Hitohako.fbx") "fbx2") (sh {:dir (str d "/k")} "tar" "czf" (str d "/kit.tgz") "hitohako") (refuses w "例11: 問いを書いた後に一式を作り直したら、作らない" "照合" #(make w)))

(let [w (setup "close") {:keys [d]} w _ (do (main! w) (approve! w ["CD-02" direct]) (make w)) l0 (slurp (:ledger w)) plans (:plans (json/parse-string (slurp (str d "/out/plans.json")) true)) [ph pk] (map :planId plans)
      results (fn [m] (fs/delete-tree (str d "/r")) (fs/create-dirs (str d "/r/2/send")) (doseq [[pid v] m :when (string? pid)] (let [pl (first (filter #(= pid (:planId %)) plans))] (fs/create-dirs (str d "/r/2/send/" pid)) (spit (str d "/r/2/send/" pid "/result") (str v "\t" pid "\t" (:id pl) "\t" (if (= v "unchanged") (:name m (last (:names pl))) (last (:names pl))) "\t文\n")))) (when-not (:no-plans m) (spit (str d "/r/2/plans.json") (str (slurp (str d "/out/plans.json")) (:other-plans m)))) (sh {:dir (str d "/r")} "tar" "cf" (str d "/2.tar") "2"))
      state (fn [m] (spit (str d "/state.json") (json/generate-string {:permit "boxp-9-1" :status (merge {:id "boxp-9-1" :state "owari" :detail "片付けました（送った着と場面は残します）" :updated "henshin=ok kani=ok" :unsure ""} m)})))
      close #(call w "tojiru" "--plans" (str d "/out/plans.json") "--state" (str d "/state.json") "--kekka" (str d "/2.tar"))]
  (results {ph "ok" pk "ok"}) (state {:state "idle" :detail "待っています"}) (refuses w "回が終わるまで、台帳を閉じない" "終わっていない" close)
  (state {:unsure "kani" :updated "henshin=ok"}) (refuses w "成否が分からない体がある間は、閉じない" "分からない" close)
  (state {:id "boxp-9-2"}) (refuses w "別の回の様子では、閉じない" "別の回" close)
  (state {:updated "henshin=ok"}) (refuses w "様子に無い結果があれば、閉じない" "合わない" close)
  (results {ph "ok"}) (state {}) (refuses w "様子にある結果が届いていなければ、閉じない" "合わない" close)
  (results {ph "ok" pk "check"}) (state {}) (refuses w "要確認のままの結果では、閉じない" "" close)
  (results {ph "ok" pk "ok" :other-plans " "}) (state {}) (refuses w "その回が受け取った計画が、許可の計画と違えば、閉じない" "別の計画" close)
  (results {ph "ok" :no-plans true}) (state {:updated "henshin=ok"}) (refuses w "計画の入っていない結果では、送った体があっても閉じない" "合わない" close)
  (spit (str d "/2.tar") "途中で切れた結果") (state {:updated ""}) (refuses w "結果のファイルを読めなければ、閉じない（送った物が無いように見えても）" "結果を読めない" close)
  (results {ph "ok" pk "ok"}) (state {}) (let [[pass out] (close)] (ok "2体とも入ったら、版が進んで「結果待ち」が消える" (and pass (= [[7 "ひとはこ 変身後 v7" nil] [10 "ひとはこ 簡易フォーム v10" nil]] (map (juxt (comp :revision :current) (comp :name :current) :pending) ((juxt :s-henshin :s-kani) (ledger-of w))))) out))
  (spit (:ledger w) l0) (results {ph "ok"}) (state {:updated "henshin=ok"}) (let [[pass out] (close)] (ok "送らなかった体は、前の版のままで「結果待ち」だけが消える" (and pass (= [[7 nil] [9 nil]] (map (juxt (comp :revision :current) :pending) ((juxt :s-henshin :s-kani) (ledger-of w))))) out))
  (spit (:ledger w) l0) (results {ph "unchanged" :name "ひとはこ 変身後 v5"}) (state {:updated "henshin=unchanged"}) (ok "前のままだった体も同じ" (and (first (close)) (= [[5 "ひとはこ 変身後 v5" nil] [9 "ひとはこ 簡易フォーム v9" nil]] (map (juxt (comp :revision :current) (comp :name :current) :pending) ((juxt :s-henshin :s-kani) (ledger-of w))))))
  ;; 名前か表紙だけが変わって止まった体（例36）: 版は前のまま、台帳の名前だけが、いまの名前になる。次の許可では、その名前から始める
  (spit (:ledger w) l0) (results {ph "unchanged" pk "ok" :name "知らない名前"}) (state {:updated "henshin=unchanged kani=ok"}) (refuses w "前のままでも、許していない名前になっていたら、閉じない" "名前" close)
  (results {ph "unchanged" pk "ok"}) (let [[pass out] (close)] (ok "名前だけが先に変わった体は、前の版のままで、台帳の名前だけが新しくなる。入った体は、版が進む" (and pass (= [[5 "ひとはこ 変身後 v7" nil] [10 "ひとはこ 簡易フォーム v10" nil]] (map (juxt (comp :revision :current) (comp :name :current) :pending) ((juxt :s-henshin :s-kani) (ledger-of w))))) out))
  (spit (:ledger w) l0) (results {:no-plans true}) (state {:updated ""}) (let [[pass out] (close)] (ok "計画を受け取る前に終わった回: この許可のために作った計画なら、送っていないので「結果待ち」が消える" (and pass (= [[5 nil] [9 nil]] (map (juxt (comp :revision :current) :pending) ((juxt :s-henshin :s-kani) (ledger-of w))))) out))
  (spit (:ledger w) l0) (results {ph "unchanged" pk "ok"}) (state {:updated "henshin=unchanged kani=ok"}) (close) (main! w)
  (let [[pass out] (make w "--mae" "boxp-9-1") ps (:plans (json/parse-string (slurp (str d "/out/plans.json")) true))] (ok "名前だけが先に変わった体の、次の許可: 残りはその体だけで、計画は、いま VRChat にある名前から始まる" (and pass (= [[7 "ひとはこ 変身後 v7" ["ひとはこ 変身後 v7"]]] (map (juxt :revision :name :names) ps)) (not= ph (:planId (first ps)))) (str out ps))))

;; 例23: 前の回で送った物の結果がまだ分からない計画を、使い回した許可
(let [w (setup "again-close") {:keys [d]} w st (fn [m] (spit (str d "/state.json") (json/generate-string (merge {:permit "boxp-9-2" :until "2027-01-01T00:00:00Z" :open false :in [] :out [] :status nil} m))))
      close (fn [& more] (apply call w "tojiru" "--plans" (str d "/out/plans.json") "--state" (str d "/state.json") more)) tar (fn [plans?] (fs/delete-tree (str d "/r")) (fs/create-dirs (str d "/r/owari/send")) (when plans? (fs/copy (str d "/out/plans.json") (str d "/r/owari/plans.json"))) (sh {:dir (str d "/r")} "tar" "cf" (str d "/owari.tar") "owari"))
      done {:status {:id "boxp-9-2" :state "owari" :detail "片付けました（送った着と場面は残します）" :updated "" :unsure ""} :out [{:name "owari.tar" :bytes 1}]} mi (fn [id] {:permit id :until (:until (permit-of w)) :status {:id id :state "expired" :detail "始まらないまま、期限が過ぎました"}})]
  (main! w) (approve! w ["CD-02" direct]) (make w) (main! w) (make w "--mae" "boxp-9-1") (main! w)
  (ok "使い回した計画の許可も、「結果待ち」が残っている間は延ばせる" (first (call w "nobasu"))) (call w "tomeru") (st (mi "boxp-9-2")) (refuses w "例23: 使い回した計画の回が、始まらないまま期限が来ても、「送っていない」と締めない" "前の許可" close)
  (st done) (tar false) (refuses w "…計画を受け取る前に終わっても、締めない" "前の許可" #(close "--kekka" (str d "/owari.tar")))
  (tar true) (let [[pass out] (close "--kekka" (str d "/owari.tar"))] (ok "…計画を受け取った回の結果なら、締められる（前の回で送った印も、その中に入っている）" (and pass (= [nil nil] (map :pending ((juxt :s-henshin :s-kani) (ledger-of w))))) out))
  (spit (:ledger w) (json/generate-string (update (json/parse-string (slurp (:ledger w)) true) :series #(-> % (assoc-in [:s-henshin :plans] 2) (assoc-in [:s-kani :plans] 3))))) (make w "--mae" "boxp-9-2") (spit (:ledger w) (json/generate-string (update-in (json/parse-string (slurp (:ledger w)) true) [:series :s-kani :pending] dissoc :permit)))
  (call w "tomeru") (st (mi "boxp-9-3")) (refuses w "どの許可のために作ったかが書いていない計画も、始まらなかった回では締めない" "前の許可" close))

;; 1つの命令として流す。言葉が無い・知らない・組になっていない時は、使い方（か訳）を1行で出して、失敗で終わる
(doseq [[what args part] [["言葉が無い" [] "使い方"] ["知らない言葉" ["nani"] "使い方"] ["知らない言葉と、余り" ["nani" "--x" "1"] "使い方"] ["値が無い名前" ["kiku" "--sets"] "組にする"]]]
  (let [{:keys [exit out err]} (apply p/sh "bb" tool args)] (ok (str "命令として流す: " what) (and (= 1 exit) (= "" out) (str/includes? err part) (= 1 (count (str/split-lines err)))) (subs (str exit " " out err) 0 (min 160 (count (str exit " " out err)))))))

;; 本物の task_board_todos.bb があれば、返す形が代役と同じか・票に手で書き足した【承認】を「有効」と言わないかを見る
(let [real "/opt/codex-workspace/task-board/task_board_todos.bb" w (setup "real")]
  (when (fs/exists? real)
    (spit (str (:vault w) "/Tickets/BOXP-9.md") (str "---\nid: BOXP-9\n---\n\n# BOXP-9\n\n## Conditions\n\n- CD-02【承認】" direct "\n  - 由来: hermes-agent reply_id=x event=BOXP-9-" run-id "-blocked\n\n## Notes\n\n")) (main! w)
    (let [[i & more :as items] (json/parse-string (:out (p/sh "bb" real "conditions" "list" "BOXP-9" "--vault" (:vault w) "--json")) true)]
      (ok "本物の道具も、項目の並びを返す" (and (sequential? items) (empty? more) (= ["CD-02" "approval" direct] [(:id i) (:kind i) (:text i)]) (re-matches #"[0-9a-f]{64}" (str (:hash i))) (re-find #"event=" (first (:children i)))) items))
    (refuses w "票に手で書き足した【承認】からは作らない" "いま有効な【承認】ではない" #(call w "tsukuru" "--ticket" "BOXP-9" "--cd" "CD-02" "--sets" (str (:d w) "/sets.tsv") "--kit" (str (:d w) "/kit.tgz") "--out" (str (:d w) "/out") "--todos" real))))

(fs/delete-tree T)
(println (if (zero? @bad) (str "all ok（" @good " 件）") (str "FAILED（ok " @good " 件、だめ " @bad " 件）"))) (System/exit (if (zero? @bad) 0 1))
