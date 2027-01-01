#!/usr/bin/env bb
;; BOXP-1205: Loki ruler の KohakoHermesCompressionReplyAnchor と Alertmanager の経路のテスト。
;; 期待値は仕様（Obsidian BOXP vault Projects/kohako-home/compression-anchor-alert-spec.md の「具体例」）から書く。
;;
;; 1. argoproj/loki/resources/rules-configmap.yaml のルールを、本番と同じ版の Loki（docker）に置く。
;; 2. 仕様の具体例のログ行を Loki に push し、ruler の発火（種類ごとのラベル・注記）と、
;;    15 分の窓・対象外の行を LogQL の即時クエリで確かめる。
;; 3. argoproj/prometheus-operator/external-secret-alertmanager.yaml の設定（秘密は仮の値）を
;;    同じ版の amtool で検査し、経路を確かめる（BOXP-1540 の AWS の費用の警告の経路も、同じ設定なのでここで見る）。
;;
;; 必要: docker（ホストの path を mount しない。docker cp で渡すので、docker が別ホストでも動く）。
;; ポートは 127.0.0.1 で受ける（docker のポート公開が localhost に届く環境）。
(require '[babashka.process :as p]
         '[babashka.fs :as fs]
         '[cheshire.core :as json]
         '[clj-yaml.core :as yaml]
         '[clojure.string :as str]
         '[babashka.http-client :as http])

(def root (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def loki-image "docker.io/grafana/loki:3.4.2")
(def am-image "quay.io/prometheus/alertmanager:v0.34.1")
(def port (or (System/getenv "LOKI_TEST_PORT") "31205"))
(def base (str "http://127.0.0.1:" port))
(def container (str "loki-rules-test-" (System/currentTimeMillis)))
(def failures (atom []))

(defn check [ok? msg]
  (println (if ok? "ok  " "FAIL") msg)
  (when-not ok? (swap! failures conj msg)))

(defn sh! [& args]
  (let [r (apply p/shell {:out :string :err :string :continue true} args)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "command failed: " (str/join " " args) "\n" (:out r) (:err r)) {})))
    (:out r)))

;; ---- 入力の準備 ----
(def tmp (str (fs/create-temp-dir {:prefix "loki-rules-test"})))
(def rules-cm (yaml/parse-string (slurp (str root "/argoproj/loki/resources/rules-configmap.yaml"))))
(fs/create-dirs (str tmp "/rules/fake"))
(doseq [[k v] (:data rules-cm)]
  (spit (str tmp "/rules/fake/" (name k)) v))

(spit (str tmp "/loki.yaml")
      (str/join "\n"
                ["auth_enabled: false"
                 "server: {http_listen_port: 3100, grpc_listen_port: 9096, log_level: warn}"
                 "common:"
                 "  path_prefix: /tmp/loki"
                 "  replication_factor: 1"
                 "  ring: {kvstore: {store: inmemory}}"
                 "  storage: {filesystem: {chunks_directory: /tmp/loki/chunks, rules_directory: /tmp/loki/rules-unused}}"
                 "schema_config:"
                 "  configs: [{from: 2024-01-01, store: tsdb, object_store: filesystem, schema: v13, index: {prefix: index_, period: 24h}}]"
                 "limits_config: {reject_old_samples: false, allow_structured_metadata: true}"
                 "ruler:"
                 "  enable_api: true"
                 "  rule_path: /tmp/loki/ruler-scratch"
                 "  evaluation_interval: 1m"
                 "  poll_interval: 10s"
                 "  storage: {type: local, local: {directory: /etc/loki/rules}}"
                 "  ring: {kvstore: {store: inmemory}}"
                 ""]))

;; ---- Loki の起動 ----
(defn cleanup []
  (p/shell {:continue true :out :string :err :string} "docker" "rm" "-f" container)
  (fs/delete-tree tmp))

(defn ready? []
  (try (= 200 (:status (http/get (str base "/ready") {:throw false}))) (catch Exception _ false)))

(defn start-loki []
  (sh! "docker" "create" "--name" container "-p" (str "127.0.0.1:" port ":3100") loki-image
       "-config.file=/etc/loki/local.yaml" "-target=all")
  (sh! "docker" "cp" (str tmp "/loki.yaml") (str container ":/etc/loki/local.yaml"))
  (sh! "docker" "cp" (str tmp "/rules") (str container ":/etc/loki/"))
  (sh! "docker" "start" container)
  (loop [i 0]
    (cond (ready?) true
          (> i 90) (do (println (:out (p/shell {:out :string :err :out :continue true} "docker" "logs" "--tail" "50" container)))
                       (throw (ex-info "Loki did not become ready" {})))
          :else (do (Thread/sleep 1000) (recur (inc i))))))

;; ---- ログ行 ----
(def now-ns (* (System/currentTimeMillis) 1000000))
(def minute-ns (* 60 1000000000))

(defn anchor-line [session]
  (str "2026-12-12 10:54:15,835 WARNING agent.conversation_compression_reply_anchor: Compression: engine folded away "
       "the just-delivered assistant reply and left a non-matching assistant row at its slot; not reinserting it to "
       "keep strict role alternation (session=" session ")."))

(defn push! [labels t-ns line]
  (let [r (http/post (str base "/loki/api/v1/push")
                     {:headers {"Content-Type" "application/json"}
                      :body (json/generate-string {:streams [{:stream labels :values [[(str t-ns) line]]}]})
                      :throw false})]
    (when-not (<= 200 (:status r) 299)
      (throw (ex-info (str "push failed " (:status r) " " (:body r)) {})))))

(def hermes {:namespace "hermes-agent" :container "hermes-agent" :app "hermes-agent"})

;; 窓 A（50 分前）: 対象外だけ（仕様の具体例の「出さない」行）
;; 窓 B（30 分前）: 家の会話 1 行（15 分で窓から外れる）
;; 窓 C（いま）: 種類ごとの行。家は 2 つの session（1 本にまとまる）
(def t-a (- now-ns (* 50 minute-ns)))
(def t-b (- now-ns (* 30 minute-ns)))
(def t-c (- now-ns (* 10 1000000000)))

(defn push-all! []
(push!(assoc hermes :case "telegram") t-a (anchor-line "telegram-12345"))
(push! (assoc hermes :case "skipped") (+ t-a 1000) (str "2026-12-12 10:54:15,835 WARNING agent.conversation_compression: compression skipped: "
                                                     "another path is compressing session=kohako-web-mxjqv7yq (holder=pid=1)"))
(push! {:namespace "kohako-studio" :container "bff" :case "ns"} (+ t-a 2000) (anchor-line "kohako-web-mxjqv7yq"))
(push! {:namespace "hermes-agent" :container "cloudflared" :case "container"} (+ t-a 3000) (anchor-line "kohako-web-mxjqv7yq"))

;; 窓 B（30 分前）: 家の会話 1 行（15 分で窓から外れる）
(push! (assoc hermes :case "expire") t-b (anchor-line "kohako-web-oldhome1"))

;; 窓 C（いま）: 種類ごとの行。家は 2 つの session（1 本にまとまる）
(doseq [[i s] (map-indexed vector ["kohako-web-mxjqv7yq" "kohako-web-mxk0zzzz" "kohako-web-evenai-mxk1a2b3"
                                   "kohako-web-telop-tpxo40" "kohako-web-reply-r123" "kohako-web-drill-1205"])]
  (push! (assoc hermes :case (str "now" i)) (+ t-c (* i 1000)) (anchor-line s))))

;; ---- ルールの式を取り出して即時クエリ ----
(def rule
  (->> (vals (:data rules-cm))
       (mapcat #(-> % yaml/parse-string :groups))
       (mapcat :rules)
       (filter #(= "KohakoHermesCompressionReplyAnchor" (:alert %)))
       first))

(defn instant [t-ns]
  (let [r (http/get (str base "/loki/api/v1/query")
                    {:query-params {"query" (:expr rule) "time" (str t-ns)} :throw false})
        body (json/parse-string (:body r) true)]
    (when-not (= 200 (:status r)) (throw (ex-info (str "query failed " (:body r)) {})))
    (into {} (map (fn [s] [(get-in s [:metric :conversation]) (parse-long (second (:value s)))]) (get-in body [:data :result])))))

(defn run-loki-tests []
  (start-loki)
  (push-all!)
  (check (some? rule) "ルール KohakoHermesCompressionReplyAnchor が rules-configmap.yaml にある")
  (when rule
    (check (= {:severity "warning" :component "kohako-reply-anchor"} (select-keys (:labels rule) [:severity :component]))
           "ラベル severity=warning, component=kohako-reply-anchor")
    ;; push 直後はまだ索引に載らないことがあるので少し待つ
    (Thread/sleep 3000)
    (check (= {} (instant (+ t-a minute-ns))) "窓 A: 家の外の session・別の警告・別の名前空間・別コンテナは数えない")
    (check (= {"home" 1} (instant (+ t-b (* 14 minute-ns)))) "窓 B: 家の会話 1 行は 14 分後も home=1")
    (check (= {} (instant (+ t-b (* 16 minute-ns)))) "窓 B: 16 分後は消える（15 分の窓）")
    (check (= {"home" 2 "evenai" 1 "telop" 1 "reply" 1 "drill" 1} (instant now-ns))
           "窓 C: 種類ごとに 1 本、家の 2 session は home の 1 本にまとまる")
    ;; ruler の発火（評価は 1 分ごと）
    (let [alerts (loop [i 0]
                   (let [as (try (-> (http/get (str base "/prometheus/api/v1/alerts") {:throw false}) :body
                                     (json/parse-string true) (get-in [:data :alerts]))
                                 (catch Exception _ nil))
                         as (filter #(= "KohakoHermesCompressionReplyAnchor" (get-in % [:labels :alertname])) as)]
                     (if (or (>= (count as) 5) (> i 150)) as (do (Thread/sleep 1000) (recur (inc i))))))
          by-conv (into {} (map (fn [a] [(get-in a [:labels :conversation]) a]) alerts))]
      (check (= #{"home" "evenai" "telop" "reply" "drill"} (set (keys by-conv)))
             (str "ruler: 種類ごとのアラートが出る " (sort (keys by-conv))))
      (check (every? #(= #{:alertname :conversation :severity :component} (set (keys (:labels %)))) alerts)
             "ruler: ラベルに session 名などを入れない（alertname/conversation/severity/component だけ）")
      (check (every? #(not (re-find #"kohako-web|session=|STILL IN PROGRESS" (json/generate-string (:annotations %)))) alerts)
             "ruler: 注記に session 名・本文を載せない")
      (check (every? #(not (re-find #"[_|~`*<>\[\]]" (str (get-in % [:annotations :summary]) (get-in % [:annotations :description])))) alerts)
             "ruler: 注記に Hermes の整形で落ちる記号を使わない")
      (check (and (str/includes? (get-in by-conv ["drill" :annotations :summary] "") "【訓練】")
                  (not-any? #(str/includes? (get-in by-conv [% :annotations :summary] "") "【訓練】") ["home" "evenai" "telop" "reply"]))
             "ruler: 訓練（drill）だけ件名に【訓練】")
      (check (every? #(str/includes? (get-in by-conv [(first %) :annotations :summary] "") (second %))
                     [["home" "家の会話"] ["evenai" "Even の会話"] ["telop" "時計のひとこと"] ["reply" "通知への返信"] ["drill" "訓練"]])
             "ruler: 件名に種類の呼び名が入る")
      (check (every? #(str/includes? (get-in % [:annotations :description] "") "確かめ") alerts)
             "ruler: 説明で返答を確かめるよう促す"))))

;; ---- Alertmanager の経路 ----
(defn run-am-tests []
  (let [es (yaml/parse-string (slurp (str root "/argoproj/prometheus-operator/external-secret-alertmanager.yaml")))
        tpl (get-in es [:spec :target :template :data :alertmanager.yaml])
        cfg (-> tpl
                (str/replace "{{ .alert_email_from }}" "alert@example.invalid")
                (str/replace "{{ .alert_email_to }}" "owner@example.invalid")
                (str/replace "{{ .resend_api_key }}" "dummy"))
        am (str "am-rules-test-" (System/currentTimeMillis))]
    (spit (str tmp "/am.yml") cfg)
    (try
      (sh! "docker" "create" "--name" am "--entrypoint" "sleep" am-image "300")
      (sh! "docker" "cp" (str tmp "/am.yml") (str am ":/tmp/am.yml"))
      (sh! "docker" "start" am)
      (let [route (fn [& labels]
                    (let [r (apply p/shell {:out :string :err :string :continue true}
                                   "docker" "exec" am "amtool" "config" "routes" "test" "--config.file=/tmp/am.yml" labels)]
                      (str/trim (:out r))))]
        (doseq [conv ["home" "evenai" "telop" "reply" "drill"]]
          (check (= "HermesNoResolved,Warning"
                    (route "alertname=KohakoHermesCompressionReplyAnchor" "severity=warning" "component=kohako-reply-anchor" (str "conversation=" conv)))
                 (str "経路: conversation=" conv " は Hermes（解除なし）とメール Warning へ")))
        ;; BOXP-1540: AWS の費用の警告（期待値は Obsidian vault Projects/aws-ai-agent-cost-readonly-role/README.md の決まり 7〜9）
        (doseq [[alertname reason] [["AwsCostIncreased" "service"] ["AwsCostIncreased" "month_forecast"] ["AwsCostSnapshotStale" "stale"]]]
          (check (= "HermesNoResolved,Warning"
                    (route (str "alertname=" alertname) "severity=warning" "component=aws-cost" (str "reason=" reason)))
                 (str "経路: " alertname " reason=" reason " は Hermes（解除なし）とメール Warning へ")))
        (check (= "Default" (route "alertname=AwsCostSnapshotStale" "severity=info" "reason=unavailable"))
               "経路: AWS の費用の短い欠測（info）はどこにも送らない")
        ;; 既存の経路を変えていないこと
        (check (= "Hermes,Warning" (route "alertname=KohakoHermesToolsetsWarning" "severity=warning" "component=kohako-toolsets" "surface=home"))
               "経路: 既存の kohako-toolsets は変わらない")
        (check (= "Warning" (route "alertname=Other" "severity=warning")) "経路: 一般の warning はメールだけのまま"))
      (finally (p/shell {:continue true :out :string :err :string} "docker" "rm" "-f" am)))))

(try
  (run-loki-tests)
  (run-am-tests)
  (catch Exception e
    (swap! failures conj (ex-message e))
    (println "ERROR" (ex-message e)))
  (finally (cleanup)))

(if (seq @failures)
  (do (println (count @failures) "failure(s)") (System/exit 1))
  (println "all passed"))
