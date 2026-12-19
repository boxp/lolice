#!/usr/bin/env bb
;; 合成例(cases.edn)だけを Gemini Decision 2 / Clef 2 (Workers AI) で採点する (BOXP-1305)。
;; 使い方: bb run_remote.bb gemini [--limit N] --free-tier-confirmed
;;         bb run_remote.bb clef2  [--limit N] --paid-approved-cd02
;;         bb run_remote.bb <gemini|clef2> --endpoint http://127.0.0.1:PORT/...   (模擬サーバーでの動作確認)
;; 安全策:
;;  - 送るのは cases.edn だけ。sha256 が下の値と違えば止まる（実データの取り違え防止）。
;;  - 鍵はファイルから読み、表示・保存・引数渡しをしない。ファイルの権限が 600 でなければ止まる。
;;  - 1 回の起動で最大 40 要求。再試行なし。429/402/403 など 200 以外が出たらその場で止まる。
;;  - gemini: --free-tier-confirmed は「本人が請求先なし（無料枠）を画面で確かめ、票に記録した」あとにだけ付ける。
;;  - clef2: Workers Paid のアカウントで測る（票の CD-02。追加請求ゼロは確認できない。最大 約0.0024ドル【推定】）。
;;    --paid-approved-cd02 は「本人が鍵を置き、当日の Workers AI 使用量を画面で確かめ、票に記録した」あとにだけ付ける。
;;    無料枠の確認ではないので --free-tier-confirmed では動かない。
;;  - 実 API に送る合成例は、送る前に sent-<provider>.log に記録する。記録のある例は二度と送らない
;;    （失敗しても再送しない）。合成例は 40 件なので、何度起動しても実 API への要求は候補ごとに通算 40 回まで。
;;  - 1 回限りの Job で動かすとき（BOXP-1305 CD-03、lolice argoproj/codex-workspace/decision-eval/）:
;;    DECISION_EVAL_CRED_DIR=Secret のマウント先、DECISION_EVAL_OUT_DIR=書ける場所（結果は標準出力にも出す）、
;;    DECISION_EVAL_CF_ACCOUNT_ID=アカウント ID（秘密ではない）。Job は backoffLimit 0 で 1 Pod だけ。
;;  - --endpoint は手元の模擬サーバーでの動作確認用（127.0.0.1 のみ可、鍵は読まない）。
(require '[cheshire.core :as json] '[clojure.string :as str] '[clojure.java.io :as io]
         '[babashka.http-client :as http] '[babashka.fs :as fs] '[clojure.edn :as edn])
(def cases-sha "f2974094782555ecb7f17e66ab2b746a38317074e1e321d323b1833f438172b5")
(def max-requests 40)
(def Q {"A" "この指摘だけを狭く直した場合、次のレビューは P0/P1 の指摘なしで通るか。"
        "B" "この CI 不合格は PR の変更が原因で、コードや設定の修正が要るか。再実行や外部の状態待ちで解決するなら偽。"
        "C" "この PR は最初のレビューで P0/P1 の指摘が付くか。"})
(defn die [& m] (binding [*out* *err*] (println (apply str "中止: " m))) (System/exit 2))
(defn sha256 [f] (let [md (java.security.MessageDigest/getInstance "SHA-256")]
                   (apply str (map #(format "%02x" %) (.digest md (fs/read-all-bytes f))))))
(defn cred-dir [] (or (System/getenv "DECISION_EVAL_CRED_DIR") (str (fs/path (System/getProperty "user.home") ".config" "decision-eval"))))
(defn read-cred [nm]
  (let [f (fs/path (cred-dir) nm)]
    (when-not (fs/exists? f) (die "鍵ファイルがありません: " (str f)))
    ;; 600（手置き）か、Job の Secret マウント（400/440）。書き込みは所有者だけ、その他には何も許さない。
    (when-not (re-matches #"r[w-]-[r-]-----" (fs/posix->str (fs/posix-file-permissions f))) (die "鍵ファイルの権限が広すぎます（600/400/440 のみ）: " (str f)))
    (let [v (str/trim (slurp (str f)))] (when (str/blank? v) (die "鍵ファイルが空です: " (str f))) v)))
(defn noul [j] (let [a (get-in j [:answers :q])] (cond (number? a) a (map? a) (:noul a))))
(defn in-tokens [j] (let [u (:usage j)] (or (:total_input_tokens u) (:input_tokens u) (:prompt_tokens u))))
(let [[provider & more] *command-line-args*
      opts (loop [m more o {}] (if (empty? m) o (case (first m)
                                                   "--endpoint" (recur (drop 2 m) (assoc o :endpoint (second m)))
                                                   "--limit" (recur (drop 2 m) (assoc o :limit (parse-long (second m))))
                                                   "--free-tier-confirmed" (recur (rest m) (assoc o :free true))
                                                   "--paid-approved-cd02" (recur (rest m) (assoc o :paid true))
                                                   (die "不明な引数: " (first m)))))
      here (fs/parent (fs/absolutize *file*))
      cases-file (fs/path here "cases.edn")
      mock? (some? (:endpoint opts))]
  (when-not (#{"gemini" "clef2"} provider) (die "provider は gemini か clef2"))
  (when-not (= cases-sha (sha256 cases-file)) (die "cases.edn の内容が登録済みの合成例と違います"))
  (when (and mock? (not (re-find #"^http://127\.0\.0\.1:\d+/" (:endpoint opts)))) (die "--endpoint は http://127.0.0.1:PORT/... だけ"))
  (when (and (:free opts) (:paid opts)) (die "--free-tier-confirmed と --paid-approved-cd02 は同時に付けられません"))
  (when (and (= provider "gemini") (:paid opts)) (die "gemini は請求先なしのプロジェクト限定です。--paid-approved-cd02 では送りません"))
  (when (and (= provider "clef2") (:free opts)) (die "clef2 は Workers Paid で測ります（無料枠の確認ではありません）。--free-tier-confirmed では送りません"))
  (when (and (not mock?) (= provider "gemini") (not (:free opts))) (die "本人の請求先なしの確認が票に記録されるまで実 API には送りません (--free-tier-confirmed)"))
  (when (and (not mock?) (= provider "clef2") (not (:paid opts))) (die "本人の鍵配置と当日使用量の確認が票に記録されるまで実 API には送りません (--paid-approved-cd02)"))
  (let [cases (cond->> (edn/read-string (slurp (str cases-file))) (:limit opts) (take (:limit opts)))
        _ (when (> (count cases) max-requests) (die "要求数が上限 " max-requests " を超えます"))
        out-dir (or (System/getenv "DECISION_EVAL_OUT_DIR") (str here))
        out (str (fs/path out-dir (str "out-" (if (= provider "gemini") "gemini-decision-2" "clef-2") (when mock? "-mock") ".jsonl")))
        ledger (str (fs/path out-dir (str "sent-" provider (when mock? "-mock") ".log")))
        sent (if (fs/exists? ledger) (set (remove str/blank? (str/split-lines (slurp ledger)))) #{})
        done (if (fs/exists? out) (set (keep #(let [j (json/parse-string % true)] (when (number? (:p j)) (:id j))) (remove str/blank? (str/split-lines (slurp out))))) #{})
        [url headers mk] (case provider
                           "gemini" [(or (:endpoint opts) "https://generativelanguage.googleapis.com/v1beta/decisions")
                                     {"x-goog-api-key" (if mock? "mock" (read-cred "gemini-api-key"))}
                                     (fn [c] {:model "gemini-decision-2" :input (:state c) :questions {:q {:type "noul" :instructions (Q (:set c))}}})]
                           "clef2" [(or (:endpoint opts) (str "https://api.cloudflare.com/client/v4/accounts/" (or (System/getenv "DECISION_EVAL_CF_ACCOUNT_ID") (read-cred "cloudflare-account-id")) "/ai/run/@cf/cloudflare/clef-2"))
                                    {"Authorization" (str "Bearer " (if mock? "mock" (read-cred "cloudflare-api-token")))}
                                    (fn [c] {:model "clef-2" :state (:state c) :questions {:q {:type "noul" :instructions (Q (:set c))}}})])]
    (doseq [c cases :when (not (or (done (:id c)) (sent (str (:id c)))))]
      (spit ledger (str (:id c) "\n") :append true)   ; 送る前に記録する。記録のある例は再送しない
      (let [t0 (System/nanoTime)
            res (try (http/post url {:headers (assoc headers "Content-Type" "application/json") :body (json/generate-string (mk c)) :timeout 60000 :throw false})
                     (catch Exception e {:status -1 :body (.getName (class e))}))
            ms (quot (- (System/nanoTime) t0) 1000000)
            j (try (json/parse-string (:body res) true) (catch Exception _ nil))
            j (if (and (map? j) (map? (:result j))) (:result j) j)   ; Cloudflare REST は result で包む場合がある
            p (noul j)]
        (when-not (and (= 200 (:status res)) (number? p))
          ;; 応答本文は鍵を含まないが、念のため先頭だけ。上限・課金のエラーなら再試行せず止める。
          (die "id=" (:id c) " status=" (:status res) " 本文先頭=" (subs (str (:body res)) 0 (min 300 (count (str (:body res)))))))
        (let [line (json/generate-string {:id (:id c) :p p :ms ms :tok (in-tokens j) :status (:status res)})]
          (spit out (str line "\n") :append true)
          ;; Job で動かすときはログ（Loki）から結果を読む。鍵・要求本文は出さない。
          (when (System/getenv "DECISION_EVAL_OUT_DIR") (println "DECISION_EVAL_RESULT" provider line)))))
    (println "完了:" out "/ 送信記録:" ledger "/ 記録済み" (if (fs/exists? ledger) (count (remove str/blank? (str/split-lines (slurp ledger)))) 0) "件")))
