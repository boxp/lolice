#!/usr/bin/env bb
;; BOXP-988 E1d: 2 MiB で中継の一覧キャッシュ（--dir-cache-time）だけを ABA 比較する Job
;; （argoproj/longhorn-gdrive-test/compare/scripts/e1d.clj）。
;; 期待値は Obsidian Projects/longhorn-gdrive-test/codex-workspace-drive-fit-BOXP-988.md §5 の例から取る（実装からは取らない）。
;; 実クラスタ・Drive は呼ばない。待ち・停止・片付けは E1（e1-test.bb）と compare.clj のテストが担う。
(require '[clojure.test :refer [deftest is testing run-tests]] '[clj-yaml.core :as yaml])
(load-file "argoproj/longhorn-gdrive-test/compare/scripts/e1d.clj")
(alias 'c 'compare)
(alias 'e 'e1)
(alias 'd 'e1d)

(defn ms [iso] (.toEpochMilli (java.time.Instant/parse iso)))

(deftest profiles
  (testing "§5.1 プロファイルの表"
    (is (= "dircache" (e/relay-profile "rclone serve s3 gd:x --dir-cache-time 24h --log-level DEBUG")))
    (is (= "other" (e/relay-profile "rclone serve s3 gd:x --dir-cache-time 24h --drive-chunk-size 32M")))
    (is (= "current" (e/relay-profile "rclone serve s3 gd:x --dir-cache-time 30s")))
    (is (= "other" (e/relay-profile "rclone serve s3 gd:x --dir-cache-time 30s --drive-chunk-size 32M")))
    (is (= "other" (e/relay-profile "")))))

(deftest verdict
  (testing "§5.2 判定の例"
    (is (= "fits_initial" (c/verdict {:a 0.60 :b 1.20 :c 0.60})))
    (is (= "fits_daily" (c/verdict {:a 0.60 :b 0.90 :c 0.60})))
    (is (= "partial" (c/verdict {:a 0.60 :b 0.70 :c 0.60})))
    (is (= "no_effect" (c/verdict {:a 0.60 :b 0.62 :c 0.58})))
    (is (= "unstable" (c/verdict {:a 0.60 :b 0.9 :c 0.40})))
    (is (= "incomplete" (c/verdict {:a 0.60 :c 0.60}))))
  (testing "§5.2 境界: 1.95 は fits_initial、1.41 は fits_daily、1.1 は partial"
    (is (= "fits_initial" (c/verdict {:a 1.0 :b 1.95 :c 1.0})))
    (is (= "fits_daily" (c/verdict {:a 1.0 :b 1.41 :c 1.0})))
    (is (= "partial" (c/verdict {:a 1.0 :b 1.1 :c 1.0}))))
  (testing "§5.2 速度表の鍵が文字列でも同じに読む（run! は試行の :k＝文字列で渡す）"
    (is (= "fits_daily" (c/verdict {"a" 0.60 "b" 0.90 "c" 0.60})))
    (is (= "incomplete" (c/verdict {"a" 0.60 "c" 0.60})))))

(deftest trials-and-window
  (testing "§5.1: 3 本とも 2 MiB、a/c は current、b は dircache、名前は boxp926-{a,b,c}"
    (is (= [["a" "boxp926-a" "2097152" "current"] ["b" "boxp926-b" "2097152" "dircache"] ["c" "boxp926-c" "2097152" "current"]]
           (map (juxt :k :vol :block :profile) c/trials))))
  (testing "§5.3: 計測 4 時間・Pod 上限 5 時間、Pod 作成 02:45〜19:45 UTC だけ開始"
    (is (= (* 4 3600) c/work-secs))
    (is (= (* 5 3600) c/pod-deadline-secs))
    (is (c/schedule-clear? (ms "2026-12-04T02:45:00Z")))
    (is (c/schedule-clear? (ms "2026-12-04T19:45:00Z")))
    (is (not (c/schedule-clear? (ms "2026-12-04T19:46:00Z"))))
    (is (not (c/schedule-clear? (ms "2026-12-04T02:30:00Z")))))
  (testing "結果の job 名"
    (is (= "boxp988-e1d-1" d/job-name))))

(deftest manifests
  (let [rd (fn [p] (yaml/parse-string (slurp p)))
        dir "argoproj/longhorn-gdrive-test/compare/"
        kz (rd (str dir "kustomization.yaml"))
        job (rd (str dir "e1d-job.yaml"))
        ctr (first (get-in job [:spec :template :spec :containers]))
        env (into {} (map (juxt :name :value) (:env ctr)))
        gen (fn [n] (set (:files (first (filter #(= n (:name %)) (:configMapGenerator kz))))))]
    (testing "§5.3: Job boxp988-e1d-1 は e1d.clj を新しい ConfigMap で動かし、既存 Job の ConfigMap は変えない"
      (is (some #{"e1d-job.yaml"} (:resources kz)))
      (is (= "boxp988-e1d-1" (get-in job [:metadata :name])))
      (is (= ["bb" "/app/e1d.clj"] (:command ctr)))
      (is (= "boxp988-e1d-script" (get-in (first (get-in job [:spec :template :spec :volumes])) [:configMap :name])))
      (is (= #{"scripts/compare.clj" "scripts/e1.clj" "scripts/e1d.clj"} (gen "boxp988-e1d-script")))
      (is (= #{"scripts/compare.clj" "scripts/e1.clj"} (gen "boxp983-e1-script")))
      (is (= #{"scripts/compare.clj"} (gen "boxp926-compare-script"))))
    (testing "§5.3: Pod の上限 5 時間（スクリプトの値と同じ）、TTL なし、再試行なし、RUN_NOT_AFTER は読める時刻、wave 3"
      (is (= 18000 (get-in job [:spec :template :spec :activeDeadlineSeconds]) c/pod-deadline-secs))
      (is (nil? (get-in job [:spec :ttlSecondsAfterFinished])))
      (is (= 0 (get-in job [:spec :backoffLimit])))
      (is (some? (try (java.time.Instant/parse (get env "RUN_NOT_AFTER")) (catch Exception _ nil))))
      (is (= "3" (get-in job [:metadata :annotations :argocd.argoproj.io/sync-wave]))))
    (testing "隔離: SA block-compare・名前空間 boxp926-compare"
      (is (= "boxp926-compare" (get-in job [:metadata :namespace])))
      (is (= "block-compare" (get-in job [:spec :template :spec :serviceAccountName])))
      (is (= "boxp926-compare" (get-in job [:spec :template :metadata :labels :app]))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
