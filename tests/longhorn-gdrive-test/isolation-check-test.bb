#!/usr/bin/env bb
;; BOXP-926 TD-07: 隔離方式の配備後の確認 Job（argoproj/longhorn-gdrive-test/compare/scripts/isolation-check.clj）
;; の判定部分。期待値は Obsidian Projects/longhorn-gdrive-test/block-compare-isolation-BOXP-926.md
;; §3.3・§5・§10.1 の表から取る（実装からは取らない）。実クラスタには接続しない。
(require '[clojure.test :refer [deftest is testing run-tests]])
(load-file "argoproj/longhorn-gdrive-test/compare/scripts/isolation-check.clj")
(alias 'ic 'isolation-check)

(deftest ssar-verdict
  (is (= :allowed (ic/ssar-verdict {:status 201 :body {:status {:allowed true}}})))
  (is (= :denied (ic/ssar-verdict {:status 201 :body {:status {:allowed false}}})))
  (testing "読めない・形が違う応答は許可とも拒否とも言わない"
    (is (= :error (ic/ssar-verdict {:status 403 :body nil})))
    (is (= :error (ic/ssar-verdict {:status nil :error "ConnectException"})))
    (is (= :error (ic/ssar-verdict {:status 201 :body {:status {}}})))))

(deftest dry-run-verdict
  (is (= :allowed (ic/dry-run-verdict 201)))
  (is (= :allowed (ic/dry-run-verdict 200)))
  (doseq [s [400 403 422]] (is (= :denied (ic/dry-run-verdict s)) s))
  (testing "対象が無い（404）・競合・サーバー側の失敗・通信断は確認にならない"
    (doseq [s [404 409 500 503 nil]] (is (= :error (ic/dry-run-verdict s)) (pr-str s)))))

(deftest summary
  (is (= "ok" (:result (ic/summary [{:name "a" :expect :denied :got :denied}
                                    {:name "b" :expect :unreachable :got :unreachable}]))))
  (let [s (ic/summary [{:name "relay-secret-get" :expect :denied :got :allowed :status 201}
                       {:name "x" :expect :allowed :got :allowed}])]
    (is (= "ng" (:result s)))
    (is (= ["relay-secret-get expect=denied got=allowed http=201"] (:failed s))))
  (testing "1 件も確かめていなければ ok にしない"
    (is (= "ng" (:result (ic/summary []))))))

(defn expect-of [cases nm] (some (fn [[n e]] (when (= n nm) e)) cases))

(deftest cases-follow-the-spec
  (testing "§3.3: 中継の読取だけ許可、Secret・scale・Pod の作成/削除・他人の volume は拒否"
    (doseq [nm ["relay-pods-get" "relay-pods-list" "relay-log-get" "bv-list" "lh-volume-create" "lh-volume-delete-own"]]
      (is (= :allowed (expect-of ic/access-cases nm)) nm))
    (doseq [nm ["relay-secret-get" "relay-secret-list" "own-secret-get" "lh-secret-get" "any-secret-list"
                "relay-scale" "relay-pod-create" "relay-pod-delete" "consent-token" "impersonate"
                "lh-891-volume-delete" "lh-prod-volume-delete" "lh-volume-update" "lh-volume-patch"
                "lh-settings-update" "lh-backuptarget-update"]]
      (is (= :denied (expect-of ic/access-cases nm)) nm)))
  (testing "§5 #4〜#12: 試験の volume だけ作れる。本番 S3・他の名前・本番データ・ノード・他 SA・動的確保・保全対象は拒否"
    (doseq [nm ["volume-test-2mib" "volume-test-16mib"]]
      (is (= :allowed (expect-of ic/dry-run-cases nm)) nm))
    (doseq [nm ["volume-default-target" "volume-other-name" "volume-from-backup" "pod-hostpath" "pod-other-sa"
                "pvc-dynamic" "pv-hostpath" "backup-prod-volume" "bv-891-delete" "volume-891-delete" "volume-prod-delete"]]
      (is (= :denied (expect-of ic/dry-run-cases nm)) nm)))
  (testing "作成・削除は全て dryRun=All（何も残さない）"
    (is (= "/x?dryRun=All" (with-redefs [ic/k8s (fn [_ p _] p)] (ic/dry-run :post "/x" nil)))))
  (testing "§5 #13: 管理 API・中継・インターネットに届かない"
    (is (= #{"net-longhorn-backend" "net-relay" "net-internet"} (set (map first ic/unreachable))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
