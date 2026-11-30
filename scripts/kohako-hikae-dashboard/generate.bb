#!/usr/bin/env bb
;; BOXP-853: kohako-hikae の使用状況と異常を掘り下げるダッシュボード (uid kohako-hikae) を生成する。
;; 決まりは vault Projects/kohako-hikae/observability-spec.md。系列は boxp-ai-ops-observer が
;; Hermes の中で数えた件数・大きさ・時刻だけ (会話 ID・本文・秘密の語は無い)。JSON を直接編集しないこと。
(require '[cheshire.core :as json]
         '[clojure.string :as str])

(def out "argoproj/prometheus-operator/dashboards/kohako-hikae.json")
(def prom {:type "prometheus" :uid "${datasource}"})
(def loki {:type "loki" :uid "${loki}"})
(def job "job=\"hermes-agent-ai-ops-metrics\"")
(def missing "欠測（値が来ていない）")

(def ids (atom 0))
(defn nid [] (swap! ids inc))

(def gen (str "ai_ops_hermes_metrics_generated_timestamp_seconds{" job "}"))
(def fresh-guard (str "time() - max(" gen ") <= 180"))

(defn fresh
  "observer が止まっても古い metrics.prom は scrape され続け、最後の値（導入・数えた・0 件など）が正常に見える。
  observer が出す系列（hikae の系列と Hermes のターン・所要時間・API の誤り）は、集計が 3 分以内に書かれた時だけ出し、
  それ以外は欠測にする (O3)。集計の経過秒そのもの（generated_timestamp・file_age）は止まったことを見せるので絞らない。"
  [expr]
  (if (and (re-find #"kohako_hikae_|ai_ops_hermes_(?!metrics_generated_timestamp)" expr)
           (not (str/includes? expr fresh-guard)))
    (str expr " and on() (" fresh-guard ")")
    expr))

(defn target [expr & {:keys [legend instant ref interval] :or {ref "A"}}]
  (cond-> {:refId ref :datasource prom :expr (fresh expr)}
    legend (assoc :legendFormat legend)
    instant (assoc :instant true :range false)
    interval (assoc :interval interval)))

(defn steps [& xs] {:mode "absolute" :steps (mapv (fn [[c v]] {:color c :value v}) (partition 2 xs))})

(defn stat [title desc targets thresholds & {:keys [mappings unit decimals]}]
  {:id (nid) :type "stat" :title title :description desc :datasource prom
   :targets (vec (map-indexed (fn [i [expr legend]] (target expr :instant true :legend legend :ref (str (char (+ 65 i))))) targets))
   :options {:reduceOptions {:calcs ["lastNotNull"] :fields "" :values false}
             :colorMode "background" :graphMode "none" :textMode "value_and_name" :justifyMode "center"}
   :fieldConfig {:defaults (cond-> {:thresholds thresholds :noValue missing :mappings (or mappings [])}
                             unit (assoc :unit unit)
                             decimals (assoc :decimals decimals))
                 :overrides []}})

(defn series [title desc targets & {:keys [unit bars stack min-interval]}]
  {:id (nid) :type "timeseries" :title title :description desc :datasource prom
   :interval (or min-interval "1m")
   :targets (vec (map-indexed (fn [i [expr legend]] (target expr :legend legend :ref (str (char (+ 65 i))))) targets))
   :options {:legend {:displayMode "list" :placement "bottom" :showLegend true}
             :tooltip {:mode "multi" :sort "none"}}
   :fieldConfig {:defaults (cond-> {:noValue missing
                                    :custom (cond-> {:drawStyle (if bars "bars" "line") :lineWidth 1
                                                     :fillOpacity (if bars 70 10) :showPoints "never"
                                                     ;; 欠測は線をつながない (0 と見分ける)
                                                     :spanNulls false :insertNulls false}
                                              stack (assoc :stacking {:mode "normal" :group "A"}))}
                             unit (assoc :unit unit))
                 :overrides []}})

(def ok-map [{:type "value" :options {"0" {:text "できない" :color "red"} "1" {:text "できた" :color "green"}}}])

(defn timeline [title desc targets]
  {:id (nid) :type "state-timeline" :title title :description desc :datasource prom :interval "1m"
   :targets (vec (map-indexed (fn [i [expr legend]] (target expr :legend legend :ref (str (char (+ 65 i))))) targets))
   :options {:showValue "never" :mergeValues true :rowHeight 0.8 :alignValue "left"
             :legend {:displayMode "list" :placement "bottom" :showLegend true}}
   :fieldConfig {:defaults {:noValue missing :mappings ok-map :thresholds (steps "red" nil "green" 1)
                            :custom {:fillOpacity 80 :lineWidth 0 :spanNulls false :insertNulls 180000}}
                 :overrides []}})

(defn row [title] {:id (nid) :type "row" :title title :collapsed false :panels []})
(defn text [title md] {:id (nid) :type "text" :title title :options {:mode "markdown" :content md}})

(def guide
  "**kohako-hikae（控えと戻り道）の使用状況と異常を見る画面です。** 上の概要で「いま」を、下の時系列で同じ時間帯のターンの成否・所要時間・再起動・memory と並べて見ます。範囲を drag で狭めると全部の panel が同じ時間帯に揃います。縦の線は Hermes の Pod が起動した時刻です。

- **欠測とゼロは別です。** 値が来ない・数えられなかった時は「欠測」と出て、線が切れます。0 は「数えた結果が 0」です。どちらかは「数えられたか」の帯で確かめます（できない = 赤、欠測 = 空白）。
- **出しているのは件数・大きさ・時刻だけ**です（会話 ID・本文・控えの値・秘密の語は集めていません）。数え方は Obsidian `Projects/kohako-hikae/observability-spec.md`。
- 止める目安（BOXP-786）: plugin の ERROR が続く・ターンの失敗が出る・所要時間の中央が導入前（39 秒）より 2 割以上長い・控えの保存が 100MB を超える。止め方は `Projects/kohako-hikae/production-rollout.md`。")

(def links-md
  "画面上部のリンクは、いま見ている時間帯を引き継いで開きます。

| 見たいもの | 入口 |
|---|---|
| Hermes 全体の成果・利用枠・token | 上部リンク「AI Ops 運用品質」 |
| アラートと監視の健全性 | 上部リンク「監視の入口」 |
| Pod の CPU・memory・再起動 | 上部リンク「Pod の資源（hermes-agent）」 |
| 保存容量（PVC） | 上部リンク「保存容量（PVC）」 |
| 切替（KOHAKO_HIKAE_ENABLED）の反映の記録 | すぐ上の「bootstrap の記録」（起動時の設定の記録だけ。会話のログは出さない） |

Hermes 本体のログ・Langfuse の trace・会話へのリンクは、本文を含みうるので置いていません。")

(def sum-inc (fn [m sel w] (str "sum(increase(" m "{" job sel "}[" w "]))")))

(def window-seconds {"$__range" "$__range_s" "$__interval" "($__interval_ms / 1000)" "1h" "3600"})

(defn covered
  "期間内の件数 (increase) は、counter が途絶えても窓内に残った sample から 0 などを返し、min_over_time は
  sample の無い区間を見ない。だから observer が窓の始めから終わりまで動き (書いた時刻で見る。古いファイルが
  scrape され続けても分かる)、その counter が窓の終わりに来ている時だけ値を出す。窓の途中で止まって再開すると、
  止まっていた間の分が再開の時刻にまとめて出て異常の時刻を誤らせるので、窓の中の毎分で集計が 3 分以内に
  書かれていて (古いファイル)、毎分 sample がある (scrape の空白) 時だけにする (O3 (e))。"
  [expr counter w]
  (str expr
       " and on() (" fresh-guard ")"
       " and on() (min(min_over_time(" gen "[" w "])) <= time() - " (window-seconds w) " + 180)"
       " and on() (time() - max(timestamp(" counter "{" job "})) <= 180)"
       " and on() (max_over_time((time() - max(" gen "))[" w ":1m]) <= 180)"
       " and on() (count_over_time((max(" gen "))[" w ":1m]) >= " (window-seconds w) " / 60 - 1)"))

(defn counted
  "圧縮・添付は会話ごとの差で数えるが、observer が止まっていた間の差は会話の削除と相殺されうるので推測しない。
  数え直しを始めた時刻 (counted_since) が窓の始めより後なら欠測にする (O4)。"
  [expr counter w]
  (str (covered expr counter w)
       " and on() (max(kohako_hikae_counted_since_timestamp_seconds{" job "}) <= time() - " (window-seconds w) ")"))

(defn log-ok
  "ログ由来の件数は、さらに窓の中で agent.log を読めなかった回があれば欠測にする (O3)。"
  [expr counter w]
  (str (covered expr counter w)
       " and on() (min(min_over_time(kohako_hikae_log_read_ok{" job "}[" w "])) == 1)"))

(def pod-start
  "kube_pod_start_time{namespace=\"hermes-agent\", pod=~\"hermes-agent-[0-9a-f]+-[a-z0-9]+\"}")

(def panels-spec
  [[(text "この画面の読み方" guide) 24 6]
   [(row "1. 概要（いま・選んだ期間）") 24 1]
   [(stat "導入（本体 3 ファイル）" "Hermes の plugin 置き場に kohako-hikae の 3 ファイルがあるか（切替 KOHAKO_HIKAE_ENABLED が true の時だけある）"
          [[(str "max(kohako_hikae_installed{" job "})") "導入"]] (steps "orange" nil "green" 1)
          :mappings [{:type "value" :options {"0" {:text "外れている"} "1" {:text "入っている"}}}]) 4 4]
   [(stat "集計の鮮度" "observer が最後に集計を書いてからの時間。60 秒ごとに書く。3 分を超えたら集計が止まっている（数字を信じない）"
          [[(str "time() - max(ai_ops_hermes_metrics_generated_timestamp_seconds{" job "})") "経過"]]
          (steps "green" nil "orange" 180 "red" 600) :unit "s") 4 4]
   [(stat "控えの保存を数えられたか" "1 = 今回数えられた。0 の時の理由: busy = 書き込み中で待ち切れない（次の回に数える）、wal / layout = 形が違うので開かない、absent = ファイルが無い、error = そのほかの失敗"
          [[(str "max by (reason) (kohako_hikae_store_read_ok{" job "})") "{{reason}}"]] (steps "red" nil "green" 1)
          :mappings [{:type "value" :options {"0" {:text "数えられない"} "1" {:text "数えた"}}}]) 4 4]
   [(stat "控えの保存の大きさ" "hikae.db の大きさ。止める目安は 100MB（BOXP-786）。見た発言と秘密の印は捨てない決まりなので増え続ける（BOXP-838）"
          [[(str "max(kohako_hikae_store_bytes{" job "})") "hikae.db"]]
          (steps "green" nil "orange" 50000000 "red" 100000000) :unit "bytes" :decimals 2) 4 4]
   [(stat "未処理の添付" "圧縮の後、まだ控えを添えていない会話の数。次の AI の呼び出しで添える。残り続けたら調べる"
          [[(str "max(kohako_hikae_injections_pending{" job "})") "会話"]] (steps "green" nil "orange" 1)) 4 4]
   [(stat "控えが最後に書かれてから" "hikae.db が最後に書き換わってからの時間（使われているかの目安。会話が無い時間は伸びる）"
          [[(str "time() - max(kohako_hikae_store_modified_timestamp_seconds{" job "})") "経過"]]
          (steps "blue" nil) :unit "s") 4 4]
   [(stat "圧縮 / 添付（期間内）" "選んだ期間に起きた圧縮と、その後に控えを添えた回数。添付が圧縮より少なく、未処理も 0 なら、添える控えが無かった会話。期間のどこかで集計が 3 分以上止まっていたら欠測（再開時にまとめて出た分を発生時刻と誤らせない）"
          [[(counted (sum-inc "kohako_hikae_compactions_total" "" "$__range") "kohako_hikae_compactions_total" "$__range") "圧縮"]
           [(counted (sum-inc "kohako_hikae_injections_total" "" "$__range") "kohako_hikae_injections_total" "$__range") "添付"]] (steps "blue" nil) :decimals 0) 4 4]
   [(stat "plugin の WARNING 以上（期間内）" "agent.log の kohako_hikae の行のうち WARNING・ERROR・CRITICAL の数（本文は集めない）。期間のどこかでログを読めなかった・期間のどこかで集計が 3 分以上止まっていたら欠測（再開時にまとめて出た分を発生時刻と誤らせない）"
          [[(log-ok (sum-inc "kohako_hikae_log_lines_total" ",level=~\"WARNING|ERROR|CRITICAL\"" "$__range") "kohako_hikae_log_lines_total" "$__range") "行"]]
          (steps "green" nil "orange" 1) :decimals 0) 4 4]
   [(stat "起動の自己点検（期間内）" "plugin の起動の記録 ready (...) の数。ok = 点検が全部 ok、degraded = どれかが ok でない（1 回の起動で 2 行出る）。期間のどこかでログを読めなかった・期間のどこかで集計が 3 分以上止まっていたら欠測（再開時にまとめて出た分を発生時刻と誤らせない）"
          [[(log-ok (str "sum by (state) (increase(kohako_hikae_ready_total{" job "}[$__range]))") "kohako_hikae_ready_total" "$__range") "{{state}}"]]
          (steps "blue" nil) :decimals 0) 4 4]
   [(stat "ターンの失敗 / 中断（期間内）" "Hermes の全ターン（hikae に限らない）。失敗が出たら止める目安。期間のどこかで集計が 3 分以上止まっていたら欠測（再開時にまとめて出た分を発生時刻と誤らせない）"
          [[(covered (sum-inc "ai_ops_hermes_turns_finished_total" ",status=\"failed\"" "$__range") "ai_ops_hermes_turns_finished_total" "$__range") "失敗"]
           [(covered (sum-inc "ai_ops_hermes_turns_finished_total" ",status=\"interrupted\"" "$__range") "ai_ops_hermes_turns_finished_total" "$__range") "中断"]]
          (steps "green" nil "orange" 1) :decimals 0) 4 4]
   [(stat "1 ターンの所要時間 中央（期間内・成功）" "開始と終了の記録の組から。導入前の 7 日は中央 39 秒。2 割以上長い（47 秒超）が続けば止める目安。期間のどこかで集計が 3 分以上止まっていたら欠測（再開時にまとめて出た分を発生時刻と誤らせない）"
          [[(covered (str "histogram_quantile(0.5, sum by (le) (increase(ai_ops_hermes_turn_duration_seconds_bucket{" job ",status=\"succeeded\"}[$__range])))") "ai_ops_hermes_turn_duration_seconds_bucket" "$__range") "中央"]]
          (steps "green" nil "orange" 47) :unit "s" :decimals 1) 4 4]
   [(stat "Hermes の作り直し / 再起動（期間内）" "作り直し = 期間内に見えた Hermes の Pod の数 − 1（設定の変更などで起きる）。再起動 = 同じ Pod の中で hermes-agent が落ちて立ち上がった回数"
          [[(str "count(max_over_time(" pod-start "[$__range])) - 1") "作り直し"]
           [(str "sum(increase(kube_pod_container_status_restarts_total{namespace=\"hermes-agent\", container=\"hermes-agent\"}[$__range]))") "再起動"]]
          (steps "green" nil "orange" 1) :decimals 0) 4 4]
   [(row "2. 時系列（同じ時間帯で切り分ける）") 24 1]
   [(timeline "数えられたか（赤 = できない、空白 = 欠測）"
              "集計そのものが動いているか。集計が 3 分以上書かれていない時間帯は「集計の更新」が赤になり、ほかの帯は空白（欠測）になる。空白の時間帯の数字は 0 ではなく「分からない」"
              [[(str "(time() - max(" gen ")) <= bool 180") "集計の更新（3 分以内）"]
               [(str "max(kohako_hikae_installed{" job "})") "導入"]
               [(str "max(kohako_hikae_store_read_ok{" job "})") "控えの保存"]
               [(str "max(kohako_hikae_log_read_ok{" job "})") "plugin のログ"]]) 24 5]
   [(series "圧縮と添付（bin ごと）・未処理" "棒 = その bin で増えた回数、線 = 未処理の添付（会話の数）"
            [[(counted (sum-inc "kohako_hikae_compactions_total" "" "$__interval") "kohako_hikae_compactions_total" "$__interval") "圧縮"]
             [(counted (sum-inc "kohako_hikae_injections_total" "" "$__interval") "kohako_hikae_injections_total" "$__interval") "添付"]
             [(str "max(kohako_hikae_injections_pending{" job "})") "未処理"]] :min-interval "5m") 12 8]
   [(series "plugin のログ（水準別、bin ごと）" "agent.log の kohako_hikae の行の数。ready は起動の自己点検。ログを読めなかった bin は欠測（棒が出ない）"
            [[(log-ok (str "sum by (level) (increase(kohako_hikae_log_lines_total{" job ",level=~\"WARNING|ERROR|CRITICAL\"}[$__interval]))") "kohako_hikae_log_lines_total" "$__interval") "{{level}}"]
             [(log-ok (str "sum by (state) (increase(kohako_hikae_ready_total{" job "}[$__interval]))") "kohako_hikae_ready_total" "$__interval") "ready {{state}}"]]
            :bars true :min-interval "5m") 12 8]
   [(series "Hermes のターン（結果別、bin ごと）・API の誤り" "全ターン。失敗・中断が hikae のログや再起動と同じ時間帯かを見る。集計が止まっていた bin は欠測（棒が出ない）"
            [[(covered (str "sum by (status) (increase(ai_ops_hermes_turns_finished_total{" job "}[$__interval]))") "ai_ops_hermes_turns_finished_total" "$__interval") "{{status}}"]
             [(covered (sum-inc "ai_ops_hermes_api_request_errors_total" "" "$__interval") "ai_ops_hermes_api_request_errors_total" "$__interval") "API の誤り"]]
            :bars true :stack true :min-interval "5m") 12 8]
   [(series "1 ターンの所要時間（成功、直前 1 時間の中央・90%）" "開始と終了の記録の組から。導入前の 7 日は中央 39 秒・90% 93 秒。直前 1 時間のどこかで集計が止まっていた時刻は欠測"
            [[(covered (str "histogram_quantile(0.5, sum by (le) (increase(ai_ops_hermes_turn_duration_seconds_bucket{" job ",status=\"succeeded\"}[1h])))") "ai_ops_hermes_turn_duration_seconds_bucket" "1h") "中央"]
             [(covered (str "histogram_quantile(0.9, sum by (le) (increase(ai_ops_hermes_turn_duration_seconds_bucket{" job ",status=\"succeeded\"}[1h])))") "ai_ops_hermes_turn_duration_seconds_bucket" "1h") "90%"]]
            :unit "s" :min-interval "5m") 12 8]
   [(series "控えの保存（表ごとの行数）・会話の数" "obs = 控えの記録（全体の上限あり）、seen = 見た発言・taint = 秘密の印（捨てない）、mark = 圧縮のあった会話"
            [[(str "max by (table) (kohako_hikae_store_rows{" job "})") "{{table}}"]
             [(str "max(kohako_hikae_conversations{" job "})") "会話"]]) 12 8]
   [(series "保存の大きさ（hikae.db・PVC）" "hikae.db と、Hermes のデータの PVC 全体の使用量"
            [[(str "max(kohako_hikae_store_bytes{" job "})") "hikae.db"]
             ["max(kubelet_volume_stats_used_bytes{namespace=\"hermes-agent\", persistentvolumeclaim=\"hermes-agent-data\"})" "PVC 使用量"]]
            :unit "bytes") 12 8]
   [(series "Hermes の memory と再起動" "hermes-agent コンテナの memory（上限 4GB）と、コンテナの再起動回数"
            [["max(container_memory_working_set_bytes{namespace=\"hermes-agent\", container=\"hermes-agent\"})" "memory"]
             ["sum(increase(kube_pod_container_status_restarts_total{namespace=\"hermes-agent\", container=\"hermes-agent\"}[$__interval]))" "再起動"]]
            :unit "bytes") 12 8]
   [(series "集計の負荷と鮮度" "hikae.db を数えるのにかかった秒（O7）と、集計ファイルの経過秒"
            [[(str "max(kohako_hikae_store_read_seconds{" job "})") "数えた秒"]
             [(str "max(ai_ops_metrics_file_age_seconds{" job "})") "集計ファイルの経過秒"]]
            :unit "s") 12 8]
   [(row "3. 詳細へ") 24 1]
   [{:id (nid) :type "logs" :title "bootstrap の記録（kohako-hikae の切替・導入。起動時の設定の記録だけ）"
     :description "bootstrap-config コンテナの kohako-hikae の行（files installed / disabled / already enabled）。会話の記録は含まない"
     :datasource loki
     :targets [{:refId "A" :datasource loki
                :expr "{namespace=\"hermes-agent\", container=\"bootstrap-config\"} |= \"kohako-hikae\""}]
     :options {:showTime true :wrapLogMessage true :sortOrder "Descending" :enableLogDetails false
               :dedupStrategy "none" :prettifyLogMessage false}} 12 8]
   [(text "関連する画面（時間を引き継ぐ）" links-md) 12 8]])

(defn layout [specs]
  (loop [[[p w h] & more] specs x 0 y 0 rowh 0 acc []]
    (if-not p
      acc
      (let [[x y rowh] (if (> (+ x w) 24) [0 (+ y rowh) 0] [x y rowh])]
        (recur more (+ x w) y (max rowh h) (conj acc (assoc p :gridPos {:x x :y y :w w :h h})))))))

(defn dash-link [title url]
  {:type "link" :title title :url url :keepTime true :includeVars false :targetBlank false :asDropdown false :icon "dashboard"})

(def dashboard
  {:uid "kohako-hikae"
   :title "kohako-hikae 使用状況と異常（BOXP-853）"
   :description "BOXP-853。kohako-hikae（控えと戻り道）の稼働・使用量・異常を、Hermes の成否・所要時間・再起動と同じ時間軸で見る。件数・大きさ・時刻だけ（本文・会話 ID なし）。"
   :tags ["ai-ops" "kohako-hikae" "boxp-853"]
   :timezone "Asia/Tokyo"
   :editable false
   :graphTooltip 1
   :refresh "1m"
   :schemaVersion 39
   :time {:from "now-24h" :to "now"}
   :links [(dash-link "AI Ops 運用品質" "/d/ai-ops-quality/")
           (dash-link "監視の入口" "/d/alert-entry/")
           (dash-link "Pod の資源（hermes-agent）" "/d/85a562078cdf77779eaa1add43ccec1e/?var-namespace=hermes-agent")
           (dash-link "保存容量（PVC）" "/d/919b92a8e8041bd567af9edab12c840c/?var-namespace=hermes-agent&var-volume=hermes-agent-data")]
   :annotations {:list [{:name "Hermes の Pod 起動" :enable true :iconColor "purple" :datasource prom
                         :expr (str pod-start " * 1000")
                         :step "60s" :titleFormat "Hermes の Pod 起動" :textFormat ""
                         :useValueForTime true}]}
   :templating
   {:list [{:name "datasource" :label "Prometheus" :type "datasource" :query "prometheus"
            :current {:text "prometheus" :value "prometheus"} :hide 2}
           {:name "loki" :label "Loki" :type "datasource" :query "loki" :current {:text "Loki" :value "Loki"} :hide 2}]}
   :panels (layout panels-spec)})

(spit out (str (json/generate-string dashboard {:pretty true}) "\n"))
(println "wrote" out)
