#!/usr/bin/env bb
;; BOXP-1060 R-0: Drive の上り・下り帯域を合成 1 GiB で測る一回限りの Job
;; （argoproj/longhorn-gdrive-test/r0/r0-bandwidth.sh）。
;; 期待値は Obsidian Projects/longhorn-gdrive-test/spec.md §6 の例から取る（実装からは取らない）。
;; 実 Drive は呼ばない: Drive を手元ディレクトリで模した偽 rclone（fake-rclone.sh）を使う。
(require '[clojure.test :refer [deftest is testing run-tests]]
         '[babashka.process :as p]
         '[babashka.fs :as fs]
         '[cheshire.core :as json]
         '[clj-yaml.core :as yaml]
         '[clojure.string :as str])
(load-file (str (fs/normalize (fs/path *file* "../../lib/temp.bb"))))

(def script (str (fs/absolutize "argoproj/longhorn-gdrive-test/r0/r0-bandwidth.sh")))
(def fake (str (fs/absolutize "tests/longhorn-gdrive-test/fake-rclone.sh")))

(defn run-r0
  "偽 Drive（root/boxp891-longhorn-test に b1 相当の boxp891/sentinel）で script を走らせる。"
  [{:keys [env pre]}]
  (let [tmp (str (test-temp/dir))
        root (str tmp "/drive")
        work (str tmp "/work")
        term (str tmp "/term")]
    (fs/create-dirs (str root "/boxp891-longhorn-test/boxp891"))
    (spit (str root "/boxp891-longhorn-test/boxp891/sentinel") "b1")
    (fs/create-dirs work)
    (when pre (pre root))
    (let [r (p/shell {:out :string :err :string :continue true
                      :extra-env (merge {"RCLONE" fake "FAKE_ROOT" root "WORK" work
                                         "TERM_LOG" term "FILE_BYTES" "4096"
                                         "NOW_HHMM" "0400"}
                                        env)}
                     "sh" script)
          line (some #(when (str/starts-with? % "R0-RESULT ") %) (str/split-lines (:out r)))]
      {:exit (:exit r)
       :out (:out r) :err (:err r)
       :res (when line (json/parse-string (subs line 10) true))
       :term (when (fs/exists? term) (json/parse-string (slurp term) true))
       :root root :work work
       :folder (str root "/boxp891-longhorn-test/boxp1060-r0-1")})))

(defn lib [& args]
  (-> (p/shell {:out :string :err :string :extra-env {"R0_LIB_ONLY" "1"}}
               "sh" "-c" (str ". " script "; " (str/join " " args)))
      :out str/trim))

(deftest verdict-examples
  (testing "§6.1-13 / §6.2 判定"
    (is (= "r1_go" (lib "verdict" "10.24" "0")))
    (is (= "r1_go" (lib "verdict" "5.00" "0")))
    (is (= "r1_verify" (lib "verdict" "3.41" "0")))
    (is (= "r1_verify" (lib "verdict" "10.24" "2")))
    (is (= "r1_verify" (lib "verdict" "2.50" "0")))
    (is (= "stop_drive" (lib "verdict" "2.05" "0")))))

(deftest window-examples
  (testing "§6.1-4 日次帯 23:45〜02:45 UTC"
    (is (= "in" (lib "in_window" "0100")))
    (is (= "in" (lib "in_window" "2345")))
    (is (= "in" (lib "in_window" "0244")))
    (is (= "out" (lib "in_window" "0245")))
    (is (= "out" (lib "in_window" "2344")))
    (is (= "out" (lib "in_window" "0400")))))

(deftest normal-run
  (let [{:keys [exit res term folder root work]}
        (run-r0 {:env {"FAKE_LOG" "x\\n"}})]
    (testing "§6.2 全部成功"
      (is (= 0 exit))
      (is (= "ok" (:result res)))
      (is (= res term) "終了メッセージと標準出力は同じ")
      (is (= 8 (:files res)))
      (is (= 32768 (:bytes res)))
      (is (= 8 (:hash_match res)))
      (is (= "ok" (:cleanup res)))
      (is (= "ok" (:local_cleanup res)))
      (is (number? (:up_s res)))
      (is (number? (:down_s res)))
      (is (number? (:delete_s res)))
      (is (contains? #{"r1_go" "r1_verify" "stop_drive"} (:verdict res)))
      (is (= 0 (:http403 res) (:http429 res) (:http5xx res) (:low_level_retries res) (:retries res))))
    (testing "§6.1-11/12 試験フォルダは消え、b1 側は残り、ローカルは空"
      (is (not (fs/exists? folder)))
      (is (= "b1" (slurp (str root "/boxp891-longhorn-test/boxp891/sentinel"))))
      (is (empty? (fs/list-dir work))))))

(deftest window-run
  (let [{:keys [exit res folder work]} (run-r0 {:env {"NOW_HHMM" "0100"}})]
    (testing "§6.2 01:00 UTC は何もしない"
      (is (= 1 exit))
      (is (= "skipped/window" (:result res)))
      (is (not (fs/exists? folder)))
      (is (empty? (fs/list-dir work))))))

(deftest folder-exists
  (let [{:keys [exit res folder]}
        (run-r0 {:pre (fn [root]
                        (fs/create-dirs (str root "/boxp891-longhorn-test/boxp1060-r0-1"))
                        (spit (str root "/boxp891-longhorn-test/boxp1060-r0-1/keep") "k"))})]
    (testing "§6.2 既にあるフォルダには触らない"
      (is (= 1 exit))
      (is (= "failed/folder_exists" (:result res)))
      (is (= "none" (:cleanup res)))
      (is (= "k" (slurp (str folder "/keep")))))))

(deftest upload-fails
  (let [{:keys [exit res folder work]} (run-r0 {:env {"FAKE_FAIL_UPLOAD" "1"}})]
    (testing "§6.2 上りの失敗: 下りはせず、照合して消す"
      (is (= 1 exit))
      (is (= "failed/upload" (:result res)))
      (is (nil? (:down_s res)))
      (is (= "ok" (:cleanup res)))
      (is (= "ok" (:local_cleanup res)))
      (is (not (fs/exists? folder)))
      (is (empty? (fs/list-dir work))))))

(deftest hash-mismatch
  (let [{:keys [exit res folder]} (run-r0 {:env {"FAKE_CORRUPT_DOWNLOAD" "1"}})]
    (testing "§6.2 下ろした 1 ファイルが壊れていた"
      (is (= 1 exit))
      (is (= "failed/hash_mismatch" (:result res)))
      (is (= 7 (:hash_match res)))
      (is (= "ok" (:cleanup res)))
      (is (not (fs/exists? folder))))))

(deftest fake-corrupts-any-first-byte
  (testing "偽 rclone の破損注入は、先頭バイトが何であっても中身を変える（先頭が偶然 X でも素通りしない）"
    (doseq [head ["X" "Y" "a"]]
      (let [tmp (str (test-temp/dir))
            src (str tmp "/drive/f")
            dst (str tmp "/down")
            body (str head "0123456789")]
        (fs/create-dirs src)
        (spit (str src "/r0-1.bin") body)
        (p/shell {:extra-env {"FAKE_ROOT" (str tmp "/drive") "FAKE_CORRUPT_DOWNLOAD" "1"}}
                 "sh" fake "copy" "gd:f" dst)
        (let [got (slurp (str dst "/r0-1.bin"))]
          (is (not= body got) (str "先頭 " head))
          (is (= (subs body 1) (subs got 1)) "変えるのは先頭 1 バイトだけ"))))))

(deftest foreign-file
  (let [{:keys [exit res folder]} (run-r0 {:env {"FAKE_INJECT_FOREIGN" "1"}})]
    (testing "§6.2 見知らぬファイルがあれば消さない"
      (is (= 1 exit))
      (is (= "ng:foreign" (:cleanup res)))
      (is (fs/exists? (str folder "/x.txt"))))))

(deftest purge-noop
  (let [{:keys [exit res]} (run-r0 {:env {"FAKE_PURGE_NOOP" "1"}})]
    (testing "§6.1-11 消したはずのフォルダが残る"
      (is (= 1 exit))
      (is (= "ng:still_exists" (:cleanup res))))))

(deftest log-counts
  (let [{:keys [res]}
        (run-r0 {:env {"FAKE_LOG" (str "pacer: low level retry 1/10 (error googleapi: Error 429: Too many requests)\\n"
                                       "pacer: low level retry 2/10 (error googleapi: Error 403: rateLimitExceeded)\\n"
                                       "pacer: low level retry 3/10 (error googleapi: Error 503: backend)\\n"
                                       "Attempt 2/3 failed with 1 errors\\n")}})]
    (testing "§6.1-10 回数（上り・下りの 2 回分）"
      (is (= "ok" (:result res)))
      (is (= 2 (:http429 res)))
      (is (= 2 (:http403 res)))
      (is (= 2 (:http5xx res)))
      (is (= 6 (:low_level_retries res)))
      (is (= 2 (:retries res)))
      (is (not= "r1_go" (:verdict res))))))

(deftest manifests
  (let [docs (yaml/parse-string (slurp "argoproj/longhorn-gdrive-test/r0/job.yaml") :load-all true)
        job (first (filter #(= "Job" (:kind %)) docs))
        np (first (filter #(= "NetworkPolicy" (:kind %)) docs))
        pod (get-in job [:spec :template :spec])
        c (first (:containers pod))
        env (into {} (map (juxt :name identity) (:env c)))]
    (testing "§6.1-1 一回限り・SA token なし・新 RBAC なし"
      (is (= "boxp1060-r0-1" (get-in job [:metadata :name])))
      (is (= 0 (get-in job [:spec :backoffLimit])))
      (is (false? (:automountServiceAccountToken pod)))
      (is (nil? (:serviceAccountName pod)))
      (is (not-any? #(contains? #{"Role" "RoleBinding" "ClusterRole" "ClusterRoleBinding" "ServiceAccount"} (:kind %)) docs)))
    (testing "§6.1-1 中継と同じ drive.file・ゴミ箱なし・同じ Secret"
      (is (= "drive.file" (get-in env ["RCLONE_CONFIG_GD_SCOPE" :value])))
      (is (= "false" (get-in env ["RCLONE_CONFIG_GD_USE_TRASH" :value])))
      (is (= "rclone-drive-token" (get-in env ["RCLONE_CONFIG_GD_TOKEN" :valueFrom :secretKeyRef :name])))
      (is (= "gd:boxp891-longhorn-test" (get-in env ["REMOTE" :value])))
      (is (= "boxp1060-r0-1" (get-in env ["FOLDER" :value])))
      (is (= "134217728" (get-in env ["FILE_BYTES" :value]))))
    (testing "§6.1-1 NetworkPolicy: 受信なし、送信は DNS と公開 443 だけ"
      (is (= "app == 'boxp1060-r0'" (get-in np [:spec :selector])))
      (is (= "boxp1060-r0" (get-in job [:spec :template :metadata :labels :app])))
      (is (= ["Ingress" "Egress"] (get-in np [:spec :types])))
      (is (nil? (get-in np [:spec :ingress])))
      (is (= #{53 443} (set (mapcat #(get-in % [:destination :ports]) (get-in np [:spec :egress]))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
