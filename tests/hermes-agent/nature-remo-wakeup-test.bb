#!/usr/bin/env bb
;; BOXP-797: nature_remo_wakeup.clj（起床前の空調予約）の判定順テスト。
;; 期待値は vault Projects/kohako-nature-remo/wakeup-spec.md（現行仕様）3 の例から書いている。
;; 相手は模擬 HTTP サーバで、実 API・実家電の結果ではない。受けた POST の回数・順番・中身を数える。
(require '[clojure.string :as str] '[clojure.java.io :as io] '[clojure.edn :as edn] '[cheshire.core :as json]
         '[babashka.process :as p] '[org.httpkit.server :as srv])
(load-file (str (babashka.fs/normalize (babashka.fs/path *file* "../../lib/temp.bb"))))

(def script "argoproj/hermes-agent/scripts/nature-remo/nature_remo_wakeup.clj")
(def cli "argoproj/hermes-agent/scripts/nature-remo/nature_remo.clj")
(def token "test-token-SECRET-wakeup")
(def tmp (.toFile (test-temp/dir {:prefix "nature-remo-wakeup-test"})))
(defn path [& xs] (str (apply io/file tmp xs)))

;; ---- 模擬サーバ ----
(def reqs (atom []))
(def responses (atom {}))
(def room (atom {"val" 16.0 "created_at" "2026-11-30T23:20:00Z"}))
(defn handler [req]
  (let [body (some-> (:body req) slurp)
        k [(:request-method req) (:uri req)]]
    (swap! reqs conj {:method (:request-method req) :uri (:uri req) :body body})
    (or (get @responses k)
        (case k
          [:get "/1/devices"] {:status 200 :body (json/generate-string [{"id" "d1" "name" "ベッドルーム" "newest_events" {"te" @room}}])}
          [:post "/1/appliances/ac1/aircon_settings"] {:status 200 :body "{\"temp\":\"22\",\"mode\":\"warm\"}"}
          [:post "/1/signals/off1/send"] {:status 200 :body "{}"}
          [:post "/1/signals/heat1/send"] {:status 200 :body "{}"}
          [:post "/1/signals/cool1/send"] {:status 200 :body "{}"}
          {:status 404 :body "{}"}))))
(def server (srv/run-server handler {:port 0 :legacy-return-value? false}))
(def port (srv/server-port server))
(def closed-port (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s)))

;; ---- 許可リスト・設定（仕様 2 の案と同じ値。id だけ模擬） ----
(def allow
  {:cooldown-seconds 1
   :appliances {"fan1" {:label "シーリングファン(Fan)"
                        :signals {"heat1" {:label "暖房用on"} "cool1" {:label "冷房用on"} "off1" {:label "off"}
                                  "tog1" {:label "トグル" :toggle true}}}
                "ac1" {:label "エアコン"
                       :aircon {:power ["on" "off"]
                                :ranges {"warm" {:temp ["14" "22" "30"] :vol ["1" "auto"] :dir ["1"]}
                                         "cool" {:temp ["18" "26" "32"] :vol ["1" "auto"] :dir ["1"]}}}}}})
(def base-config
  {:enabled true
   :wake-time "09:00" :lead-minutes 30
   :days ["mon" "tue" "wed" "thu" "fri" "sat" "sun"]
   :season {:by "month" :heat [11 12 1 2 3] :cool [6 7 8 9]}
   :aircon {:appliance "ac1"
            :heat {:power "on" :mode "warm" :temp "22" :vol "auto"}
            :cool {:power "on" :mode "cool" :temp "26" :vol "auto"}}
   :fan {:appliance "fan1" :off "off1" :heat-on "heat1" :cool-on "cool1"}
   :fan-on-delay-seconds 2})
(defn write-edn! [f m] (spit (path f) (pr-str m)))

(def state-n (atom 0))
(defn fresh-state! [] (str "state" (swap! state-n inc)))
(def cur-state (atom (fresh-state!)))

(defn run [args & {:keys [base config] :or {base (str "http://127.0.0.1:" port) config base-config}}]
  (write-edn! "allow.edn" allow)
  (write-edn! "wakeup.edn" config)
  (let [env (merge (into {} (System/getenv))
                   {"NATURE_REMO_API_BASE" base
                    "NATURE_REMO_ALLOWLIST" (path "allow.edn")
                    "NATURE_REMO_WAKEUP_CONFIG" (path "wakeup.edn")
                    "NATURE_REMO_STATE_DIR" (path @cur-state)
                    "NATURE_REMO_CLI" cli
                    "NATURE_REMO_TOKEN" token})
        r (apply p/shell {:out :string :err :string :continue true :env env} "bb" script args)]
    {:exit (:exit r) :out (:out r) :err (:err r) :all (str (:out r) (:err r))}))
(defn last-run [] (try (edn/read-string (slurp (path @cur-state "wakeup" "last_run.edn"))) (catch Exception _ nil)))
(defn marker? [date] (.exists (io/file (path @cur-state "wakeup" "runs" (str date ".edn")))))

(def failures (atom 0))
(defn check [x msg] (if x (println "PASS" msg) (do (swap! failures inc) (println "FAIL" msg))))
(defn posts [] (mapv :uri (filter #(= :post (:method %)) @reqs)))
(defn reset-all! [] (reset! reqs []) (reset! responses {}) (reset! cur-state (fresh-state!)))

(def heat-order ["/1/appliances/ac1/aircon_settings" "/1/signals/off1/send" "/1/signals/heat1/send"])
(def cool-order ["/1/appliances/ac1/aircon_settings" "/1/signals/off1/send" "/1/signals/cool1/send"])
(def dec1 "2026-12-01T08:30:00+09:00")   ; 火曜

;; ---- 例: 12/1(火) 08:30 有効 → 暖房、POST 3 回この順 ----
(reset-all!)
(let [t0 (System/currentTimeMillis)
      r (run ["run" "--now" dec1])
      el (- (System/currentTimeMillis) t0)
      lr (last-run)]
  (check (= 0 (:exit r)) "暖房: 終了0")
  (check (= "" (:out r)) "run の標準出力は空（cron は配送しない・通知音なし）")
  (check (= heat-order (posts)) "暖房: エアコン → Fan off → Fan 暖房用on の順に 1 回ずつ")
  (let [ac (first (filter #(= "/1/appliances/ac1/aircon_settings" (:uri %)) @reqs))]
    (check (= "operation_mode=warm&temperature=22&air_volume=auto&button=" (:body ac)) "暖房: エアコンは 電源on 暖房 22℃ 風量auto"))
  (check (>= el 2000) "Fan off と on のあいだは :fan-on-delay-seconds 待つ")
  (check (= "done" (:result lr)) "暖房: last_run は done")
  (check (= "2026-12-01" (:date lr)) "last_run に日付")
  (check (marker? "2026-12-01") "今日の印ができる")
  (check (not (str/includes? (:all r) token)) "トークンを出力しない")
  ;; 同じ日 08:35 にもう一度
  (reset! reqs [])
  (let [r2 (run ["run" "--now" "2026-12-01T08:35:00+09:00"])]
    (check (= 0 (:exit r2)) "2 回目: 終了0")
    (check (empty? (posts)) "2 回目: POST 0 回（重複防止）")
    (check (= ["skip" "今日は実行済み"] ((juxt :result :reason) (last-run))) "2 回目: skip:今日は実行済み")))

;; ---- 例: 7/15 08:30 → 冷房 ----
(reset-all!)
(let [r (run ["run" "--now" "2026-07-15T08:30:00+09:00"])]
  (check (= 0 (:exit r)) "冷房: 終了0")
  (check (= cool-order (posts)) "冷房: エアコン → Fan off → Fan 冷房用on")
  (check (= "operation_mode=cool&temperature=26&air_volume=auto&button="
            (:body (first (filter #(str/includes? (:uri %) "aircon") @reqs)))) "冷房: エアコンは 電源on 冷房 26℃ 風量auto"))

;; ---- 例: 4/20（month 方式）→ 季節対象外 ----
(reset-all!)
(run ["run" "--now" "2026-04-20T08:30:00+09:00"])
(check (and (empty? (posts)) (= ["skip" "季節対象外"] ((juxt :result :reason) (last-run)))) "4月: skip:季節対象外・POST 0")
(check (not (marker? "2026-04-20")) "skip では印を作らない")

;; ---- 例: 12/1 10:10（取り戻し実行）→ 時間外 ----
(reset-all!)
(run ["run" "--now" "2026-12-01T10:10:00+09:00"])
(check (and (empty? (posts)) (= ["skip" "時間外"] ((juxt :result :reason) (last-run)))) "10:10: skip:時間外・POST 0")
(run ["run" "--now" "2026-12-01T09:00:00+09:00"])
(check (and (empty? (posts)) (= "時間外" (:reason (last-run)))) "09:00 ちょうどは時間外（起床前だけ）")
(run ["run" "--now" "2026-12-01T08:29:00+09:00"])
(check (and (empty? (posts)) (= "時間外" (:reason (last-run)))) "08:29 は開始前で時間外")

;; ---- 例: :enabled false → dry-run（未送信・印なし） ----
(reset-all!)
(let [r (run ["run" "--now" dec1] :config (assoc base-config :enabled false))
      lr (last-run)]
  (check (= 0 (:exit r)) "無効: 終了0")
  (check (empty? (posts)) "無効: POST 0 回")
  (check (= "dry-run" (:result lr)) "無効: last_run は dry-run")
  (check (= 3 (count (filter #(= 0 (:exit %)) (:steps lr)))) "無効: 3 手順とも許可リスト照合を通る（未送信・確認用）")
  (check (every? #(str/includes? (str (:out %)) "未送信") (:steps lr)) "無効: 各手順は未送信（確認用）")
  (check (not (marker? "2026-12-01")) "無効: 印を作らない"))
;; --dry-run でも同じ（有効設定でも送らない）
(let [r (run ["run" "--dry-run" "--now" dec1])]
  (check (and (= 0 (:exit r)) (empty? (posts)) (= "dry-run" (:result (last-run))) (not (marker? "2026-12-01")))
         "--dry-run: 有効設定でも送らず印もなし"))
;; dry-run の後に本番へ切り替えた同じ日は送れる
(run ["run" "--now" dec1])
(check (= heat-order (posts)) "dry-run の後でも同じ日の本番は送れる")

;; ---- 例: 停止中ファイル ----
(reset-all!)
(io/make-parents (path @cur-state "wakeup" "停止中"))
(spit (path @cur-state "wakeup" "停止中") "")
(run ["run" "--now" dec1])
(check (and (empty? (posts)) (= ["skip" "停止中"] ((juxt :result :reason) (last-run)))) "停止中ファイル: skip:停止中・POST 0")

;; ---- 例: pause --until 2026-12-03 → 12/3 休止、12/4 実行 → resume ----
(reset-all!)
(let [r (run ["pause" "--until" "2026-12-03"])]
  (check (= 0 (:exit r)) "pause: 終了0")
  (check (str/includes? (:out r) "2026-12-03") "pause: 休止の期限を表示"))
(run ["run" "--now" "2026-12-03T08:30:00+09:00"])
(check (and (empty? (posts)) (= ["skip" "休止中"] ((juxt :result :reason) (last-run)))) "12/3: skip:休止中")
(run ["run" "--now" "2026-12-04T08:30:00+09:00"])
(check (= heat-order (posts)) "12/4: 休止明けは実行")
(reset! reqs [])
(run ["pause"])
(run ["run" "--now" "2026-12-05T08:30:00+09:00"])
(check (and (empty? (posts)) (= "休止中" (:reason (last-run)))) "期限なし pause: 解除まで休止")
(let [r (run ["resume"])] (check (= 0 (:exit r)) "resume: 終了0"))
(Thread/sleep 1100) ; 12/4 の送信から許可リストの待ち時間(1秒)をあける
(run ["run" "--now" "2026-12-05T08:30:00+09:00"])
(check (= heat-order (posts)) "resume 後は実行")
(check (= 2 (:exit (run ["pause" "--until" "12/3"]))) "pause: 日付の形が違えば終了2")

;; ---- 曜日 ----
(reset-all!)
(run ["run" "--now" dec1] :config (assoc base-config :days ["sat" "sun"]))
(check (and (empty? (posts)) (= ["skip" "対象外の曜日"] ((juxt :result :reason) (last-run)))) "火曜で土日だけの設定: skip:対象外の曜日")

;; ---- 例: エアコンの POST が通信失敗（結果不明）→ 止まる・再 run も送らない ----
(reset-all!)
(let [r (run ["run" "--now" dec1] :base (str "http://127.0.0.1:" closed-port))
      lr (last-run)]
  (check (= 1 (:exit r)) "結果不明: 終了1（cron には失敗として残る、配送は local）")
  (check (= "" (:out r)) "結果不明: 標準出力は空")
  (check (= "stopped" (:result lr)) "結果不明: last_run は stopped")
  (check (= [7] (mapv :exit (:steps lr))) "結果不明: 手順1（エアコン・終了7）で止まり Fan は呼ばない")
  (check (marker? "2026-12-01") "結果不明: 印は残る"))
(let [r (run ["run" "--now" "2026-12-01T08:31:00+09:00"])]
  (check (and (empty? (posts)) (= "今日は実行済み" (:reason (last-run)))) "結果不明の後の再 run: 送らない（自動再送なし）"))

;; ---- Remo API が 500 → 止まる ----
(reset-all!)
(reset! responses {[:post "/1/signals/off1/send"] {:status 500 :body "{}"}})
(let [r (run ["run" "--now" dec1]) lr (last-run)]
  (check (= 1 (:exit r)) "Fan off が 500: 終了1")
  (check (= ["/1/appliances/ac1/aircon_settings" "/1/signals/off1/send"] (posts)) "Fan off が 500: Fan on は送らない・再送しない")
  (check (= [0 6] (mapv :exit (:steps lr))) "Fan off が 500: 手順2 終了6 で止まる"))

;; ---- 例: Fan off が待ち時間で拒否（直前に手動操作）→ 止まる ----
;; run は allow.edn を書き直すので、待ち時間 60 秒の許可リストで直接呼ぶ
(defn run-with-allow [allow-m args config]
  (write-edn! "allow.edn" allow-m)
  (write-edn! "wakeup.edn" config)
  (let [env (merge (into {} (System/getenv))
                   {"NATURE_REMO_API_BASE" (str "http://127.0.0.1:" port) "NATURE_REMO_ALLOWLIST" (path "allow.edn")
                    "NATURE_REMO_WAKEUP_CONFIG" (path "wakeup.edn") "NATURE_REMO_STATE_DIR" (path @cur-state)
                    "NATURE_REMO_CLI" cli "NATURE_REMO_TOKEN" token})]
    (apply p/shell {:out :string :err :string :continue true :env env} "bb" script args)))
(reset-all!)
(let [env (merge (into {} (System/getenv))
                 {"NATURE_REMO_API_BASE" (str "http://127.0.0.1:" port) "NATURE_REMO_ALLOWLIST" (path "allow.edn")
                  "NATURE_REMO_STATE_DIR" (path @cur-state) "NATURE_REMO_TOKEN" token})]
  (write-edn! "allow.edn" (assoc allow :cooldown-seconds 60))
  (p/shell {:out :string :err :string :env env} "bb" cli "send" "--appliance" "fan1" "--signal" "off1" "--execute")
  (reset! reqs [])
  (let [r (run-with-allow (assoc allow :cooldown-seconds 60) ["run" "--now" dec1] (assoc base-config :fan-on-delay-seconds 61))
        lr (last-run)]
    (check (= 1 (:exit r)) "手動直後: 終了1")
    (check (= ["/1/appliances/ac1/aircon_settings"] (posts)) "手動直後: Fan off は待ち時間で拒否され POST されず、Fan on も送らない")
    (check (= [0 5] (mapv :exit (:steps lr))) "手動直後: 手順2 終了5 で止まる")))

;; ---- 例: room-temp 方式 ----
(def rt-config (assoc base-config :season {:by "room-temp" :heat-below 18 :cool-above 26 :max-age-minutes 120}))
(reset-all!)
(reset! room {"val" 16.0 "created_at" "2026-11-30T23:20:00Z"})   ; 08:20 JST 測定
(run ["run" "--now" dec1] :config rt-config)
(check (= heat-order (posts)) "室温 16.0℃: 暖房の手順")
(reset-all!)
(reset! room {"val" 27.5 "created_at" "2026-11-30T23:20:00Z"})
(run ["run" "--now" dec1] :config rt-config)
(check (= cool-order (posts)) "室温 27.5℃: 冷房の手順（月に関係なく室温で決める）")
(reset-all!)
(reset! room {"val" 22.0 "created_at" "2026-11-30T23:20:00Z"})
(run ["run" "--now" dec1] :config rt-config)
(check (and (empty? (posts)) (= "季節対象外" (:reason (last-run)))) "室温 22℃: skip:季節対象外")
(reset-all!)
(reset! room {"val" 16.0 "created_at" "2026-11-30T20:30:00Z"})   ; 3 時間前
(run ["run" "--now" dec1] :config rt-config)
(check (and (empty? (posts)) (= "室温不明" (:reason (last-run)))) "測定が 3 時間前: skip:室温不明")
(reset-all!)
(run ["run" "--now" dec1] :config rt-config :base (str "http://127.0.0.1:" closed-port))
(check (and (= "室温不明" (:reason (last-run))) (not (marker? "2026-12-01"))) "室温が読めない: skip:室温不明・印なし")
(reset! room {"val" 16.0 "created_at" "2026-11-30T23:20:00Z"})

;; ---- 設定エラー ----
(doseq [[label cfg] [["待ち時間以下の fan-on-delay" (assoc base-config :fan-on-delay-seconds 1)]
                     ["トグル信号を Fan に使う" (assoc-in base-config [:fan :off] "tog1")]
                     ["知らない曜日" (assoc base-config :days ["mon" "xyz"])]
                     ["時刻の形が違う" (assoc base-config :wake-time "9時")]
                     ["season の方式が違う" (assoc base-config :season {:by "weather"})]
                     ["Fan 設定がない" (dissoc base-config :fan)]
                     ["日付をまたぐ開始時刻（01:00 の 90 分前）" (assoc base-config :wake-time "01:00" :lead-minutes 90)]
                     ["Fan 暖房用on の id が許可リストにない" (assoc-in base-config [:fan :heat-on] "nope")]
                     ["エアコンの温度が許可範囲外" (assoc-in base-config [:aircon :heat :temp] "35")]]]
  (reset-all!)
  (let [r (run ["run" "--now" dec1] :config cfg)]
    (check (and (= 1 (:exit r)) (empty? (posts)) (= "config-error" (:result (last-run))) (not (marker? "2026-12-01")))
           (str "設定エラー（" label "）: 何も送らず終了1"))))
(reset-all!)
(write-edn! "allow.edn" allow)
(spit (path "wakeup.edn") "{:enabled")
(let [env (merge (into {} (System/getenv))
                 {"NATURE_REMO_API_BASE" (str "http://127.0.0.1:" port) "NATURE_REMO_ALLOWLIST" (path "allow.edn")
                  "NATURE_REMO_WAKEUP_CONFIG" (path "wakeup.edn") "NATURE_REMO_STATE_DIR" (path @cur-state)
                  "NATURE_REMO_CLI" cli "NATURE_REMO_TOKEN" token})
      r (p/shell {:out :string :err :string :continue true :env env} "bb" script "run" "--dry-run" "--now" dec1)]
  (check (and (= 1 (:exit r)) (empty? (posts)) (= "config-error" (:result (last-run)))) "設定が読めない: 何も送らず終了1"))

;; ---- plan / status ----
(reset-all!)
(let [r (run ["plan" "--date" "2026-12-01"])]
  (check (= 0 (:exit r)) "plan: 終了0")
  (check (empty? @reqs) "plan: 通信しない（month 方式）")
  (doseq [s ["08:30" "09:00" "暖房" "22℃" "Fan off" "暖房用on"]]
    (check (str/includes? (:out r) s) (str "plan: 「" s "」を含む"))))
(let [r (run ["plan" "--date" "2026-04-20"])]
  (check (str/includes? (:out r) "何もしない") "plan: 4月は何もしない"))
(let [r (run ["status"] :config (assoc base-config :enabled false))]
  (check (and (= 0 (:exit r)) (str/includes? (:out r) "無効")) "status: 無効を表示"))

;; ---- 配備する設定そのもの: BOXP-835 で本人承認済みの値で有効・検査を通る・許可リストの id と一致 ----
;; 暖房温度は BOXP-873（2026-12-01 本人依頼「朝の暖房は28度にしてほしい」）で 22℃ → 28℃。ほかは BOXP-835 のまま。
(let [cfg (edn/read-string (slurp "argoproj/hermes-agent/scripts/nature-remo/wakeup.edn"))
      real-allow (edn/read-string (slurp "argoproj/hermes-agent/scripts/nature-remo/allowlist.edn"))
      fan (get-in real-allow [:appliances (get-in cfg [:fan :appliance]) :signals])]
  (check (true? (:enabled cfg)) "配備する wakeup.edn は :enabled true（BOXP-835 で本人承認）")
  (check (= {:wake-time "09:00" :lead-minutes 30 :days ["mon" "tue" "wed" "thu" "fri" "sat" "sun"]
             :season {:by "month" :heat [11 12 1 2 3] :cool [6 7 8 9]}
             :heat {:power "on" :mode "warm" :temp "28" :vol "auto"}
             :cool {:power "on" :mode "cool" :temp "26" :vol "auto"} :fan-on-delay-seconds 65}
            (assoc (select-keys cfg [:wake-time :lead-minutes :days :season :fan-on-delay-seconds])
                   :heat (get-in cfg [:aircon :heat]) :cool (get-in cfg [:aircon :cool])))
         "配備設定の値は本人承認どおり（毎日 08:30/09:00・月方式・暖房28℃/冷房26℃ 風量auto・風向なし・65秒）")
  (check (some? (get-in real-allow [:appliances (get-in cfg [:aircon :appliance]) :aircon])) "配備設定のエアコン id は許可リストのエアコン")
  (check (= ["off" "暖房用on" "冷房用on"] (mapv #(get-in fan [(get-in cfg [:fan %]) :label]) [:off :heat-on :cool-on]))
         "配備設定の Fan 信号は許可リストの off / 暖房用on / 冷房用on"))
(reset-all!)
(let [env (merge (into {} (System/getenv))
                 {"NATURE_REMO_API_BASE" (str "http://127.0.0.1:" closed-port)
                  "NATURE_REMO_ALLOWLIST" "argoproj/hermes-agent/scripts/nature-remo/allowlist.edn"
                  "NATURE_REMO_WAKEUP_CONFIG" "argoproj/hermes-agent/scripts/nature-remo/wakeup.edn"
                  "NATURE_REMO_STATE_DIR" (path @cur-state) "NATURE_REMO_CLI" cli "NATURE_REMO_TOKEN" token})
      r (p/shell {:out :string :err :string :continue true :env env} "bb" script "run" "--dry-run" "--now" dec1)
      lr (last-run)]
  (check (and (= 0 (:exit r)) (= "dry-run" (:result lr)) (= [0 0 0] (mapv :exit (:steps lr))))
         "配備設定+実許可リスト: 12/1 は --dry-run で 3 手順とも許可リストを通る（送信なし）"))

;; BOXP-873: 配備設定の plan（送信なし）。冬は暖房 28℃、夏は冷房 26℃ のまま、開始は 08:30 のまま。
(reset-all!)
(doseq [[date expect deny] [["2026-12-02" ["08:30" "09:00" "暖房 28℃" "風量auto" "Fan off" "暖房用on"] "22℃"]
                            ["2026-07-15" ["08:30" "冷房 26℃" "風量auto" "Fan off" "冷房用on"] "28℃"]]]
  (let [r (p/shell {:out :string :err :string :continue true
                    :env (merge (into {} (System/getenv))
                                {"NATURE_REMO_API_BASE" (str "http://127.0.0.1:" closed-port)
                                 "NATURE_REMO_ALLOWLIST" "argoproj/hermes-agent/scripts/nature-remo/allowlist.edn"
                                 "NATURE_REMO_WAKEUP_CONFIG" "argoproj/hermes-agent/scripts/nature-remo/wakeup.edn"
                                 "NATURE_REMO_STATE_DIR" (path @cur-state) "NATURE_REMO_CLI" cli})}
                   "bb" script "plan" "--date" date)]
    (check (= 0 (:exit r)) (str "配備設定 plan " date ": 終了0"))
    (doseq [x expect] (check (str/includes? (:out r) x) (str "配備設定 plan " date ": 「" x "」を含む")))
    (check (not (str/includes? (:out r) deny)) (str "配備設定 plan " date ": 「" deny "」を含まない"))))
(check (empty? @reqs) "配備設定 plan: 通信しない")

;; ---- schedule（register-job.sh が使う）----
(let [r (run ["schedule"] :config (assoc base-config :enabled false))]
  (check (= "disabled 30 8 * * *" (str/trim (:out r))) "schedule: 無効と 08:30 の cron 式"))
(let [r (run ["schedule"] :config (assoc base-config :wake-time "07:15" :lead-minutes 45))]
  (check (= "enabled 30 6 * * *" (str/trim (:out r))) "schedule: 07:15 の 45 分前は 06:30"))

(srv/server-stop! server)
(println (if (zero? @failures) "ALL PASS" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
