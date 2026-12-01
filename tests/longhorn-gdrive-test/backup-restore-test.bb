#!/usr/bin/env bb
;; BOXP-869 spec §4-4 / §4-6: pure parts of the backup/restore test Job.
;; Expected values come from the spec examples, not from the implementation.
;; Real Longhorn / Drive behaviour is only observable from the Job result.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[clj-yaml.core] '[clojure.data.csv] '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json])
(load-file "argoproj/longhorn-gdrive-test/scripts/backup-restore.clj")
(alias 'br 'backup-restore)

(def ha (apply str (repeat 64 "a")))
(def hb (apply str (repeat 64 "b")))

(deftest name-guard
  (testing "boxp869-* only (spec §4-4, example: other volume -> failed/name_guard)"
    (is (= "boxp869-src" (br/guard-name! "boxp869-src")))
    (doseq [bad ["pvc-1234" "boxp869" "boxp869-" "langfuse-data" "boxp869-x/../y" "BOXP869-src" nil ""]]
      (is (= "name_guard" (try (br/guard-name! bad) nil (catch clojure.lang.ExceptionInfo e (:step (ex-data e)))))
          (pr-str bad)))))

(deftest parse-hashes
  (testing "sorted list between markers; nil until END-SHA"
    (is (= [(str ha "  a.bin") (str hb "  b.bin")]
           (br/parse-hashes (str "noise\nBEGIN-SHA\n" hb "  b.bin\n" ha "  a.bin\nEND-SHA\n"))))
    (is (nil? (br/parse-hashes (str "BEGIN-SHA\n" ha "  a.bin\n"))))
    (is (nil? (br/parse-hashes "")))
    (is (= [] (br/parse-hashes "BEGIN-SHA\nsha256sum: *.bin: No such file\nEND-SHA")))))

(deftest backup-selection
  (let [bs [{:snapshotName "boxp869-s1" :backupTargetName "default" :state "Completed"}
            {:snapshotName "boxp869-s1" :backupTargetName "gdrive-test" :state "InProgress"}]]
    (testing "only our target"
      (is (= "InProgress" (:state (br/backup-for bs "boxp869-s1" "gdrive-test"))))
      (is (nil? (br/backup-for bs "boxp869-s2" "gdrive-test")))))
  (is (= :pending (br/backup-state nil)))
  (is (= :pending (br/backup-state {:state "InProgress"})))
  (is (= :completed (br/backup-state {:state "Completed"})))
  (is (= :error (br/backup-state {:state "Error"}))))

(deftest incremental
  (testing "2nd newly < 1st newly (spec example: newly >= 1st -> not_incremental)"
    (is (true? (br/incremental? {:newlyUploadDataSize "35651584"} {:newlyUploadDataSize "10485760"})))
    (is (false? (br/incremental? {:newlyUploadDataSize "10485760"} {:newlyUploadDataSize "10485760"})))
    (is (false? (br/incremental? {:newlyUploadDataSize "0"} {:newlyUploadDataSize "0"})))
    (is (false? (br/incremental? {} {:newlyUploadDataSize "1"})))))

(deftest restore-done
  (is (true? (br/restore-done? {:restoreRequired false :state "detached"})))
  (is (false? (br/restore-done? {:restoreRequired true :state "detached"})))
  (is (false? (br/restore-done? {:restoreRequired false :state "attached"})))
  (is (not (br/restore-done? nil))))

(deftest verdict
  (let [w [(str ha "  a.bin") (str hb "  b.bin")]
        b1 {:newlyUploadDataSize "35651584"} b2 {:newlyUploadDataSize "10485760"}]
    (testing "all good -> ok"
      (is (= {:result "ok" :step "done"} (br/verdict {:written w :restored w :b1 b1 :b2 b2}))))
    (testing "different list -> hash_mismatch"
      (is (= "hash_mismatch" (:step (br/verdict {:written w :restored (pop w) :b1 b1 :b2 b2}))))
      (is (= "hash_mismatch" (:step (br/verdict {:written [] :restored [] :b1 b1 :b2 b2})))))
    (testing "not incremental"
      (is (= "not_incremental" (:step (br/verdict {:written w :restored w :b1 b2 :b2 b1})))))))

(deftest summary-has-no-secrets
  (let [w [(str ha "  a.bin")]
        s (br/summary {:result "ok" :step "done" :written w :restored w :relay-restarted? true :at "t"
                       :b1 {:backupMode "incremental" :newlyUploadDataSize "35651584" :size "35651584"
                            :url "s3://boxp869@us-east-1/?backup=backup-x&volume=boxp869-src"}
                       :b2 {:backupMode "incremental" :newlyUploadDataSize "10485760" :size "46137344"}})
        out (cheshire.core/generate-string s)]
    (is (= {:result "ok" :step "done" :files 1 :hash_match true :restore_after_relay_restart true :at "t"
            :backups [{:mode "incremental" :newly 35651584 :size 35651584}
                      {:mode "incremental" :newly 10485760 :size 46137344}]}
           s))
    (is (not (clojure.string/includes? out ha)) "no hash values")
    (is (not (clojure.string/includes? out "backup=")) "no URL query")
    (is (< (count out) 4096) "fits a termination message")))

(defn- es-template [file k]
  (-> (clj-yaml.core/parse-string (slurp file)) :spec :target :template :data (get k)))

(deftest relay-auth-key-is-one-csv-field
  (testing "spec §4-2: rclone reads RCLONE_AUTH_KEY as CSV, so the pair must stay one field"
    (let [tmpl (es-template "argoproj/longhorn-gdrive-test/external-secret-relay.yaml" :RCLONE_AUTH_KEY)
          secret-expr "{{ printf \"boxp869-relay:%s\" .writer | sha256sum }}"
          rendered (str/replace tmpl secret-expr ha)
          fields (first (clojure.data.csv/read-csv rendered))]
      (is (str/includes? tmpl secret-expr) "same secret derivation as the BackupTarget side")
      (is (= secret-expr (es-template "argoproj/longhorn-gdrive-test/target/external-secret.yaml"
                                      :AWS_SECRET_ACCESS_KEY)))
      (is (= [(str "boxp869," ha)] fields) "exactly one auth pair after CSV parsing")
      (is (= "boxp869" (es-template "argoproj/longhorn-gdrive-test/target/external-secret.yaml"
                                    :AWS_ACCESS_KEY_ID))))))


;; ---- 2026-12-01 backup-restore-2 failed/backup_1_start (spec §4-4-3, §4-6)

(deftest run-names
  (testing "spec §4-4: every object of a run is boxp869-<run>-..., example r3 -> boxp869-r3-src"
    (let [n (br/run-names "r3")]
      (is (= "boxp869-r3-src" (:src n)))
      (is (= "boxp869-r3-s1" (:s1 n)))
      (is (= "boxp869-r3-s2" (:s2 n)))
      (is (= "boxp869-r3-restore" (:restore n)))
      (is (= #{"boxp869-r3-write-1" "boxp869-r3-write-2" "boxp869-r3-verify"}
             (set [(:write-1 n) (:write-2 n) (:verify n)])))
      (is (every? #(= % (br/guard-name! %)) (vals n)))
      (is (not= "boxp869-src" (:src n)) "does not collide with backup-restore-2 leftovers")))
  (testing "RUN_ID is 1-8 lowercase letters/digits"
    (is (= "boxp869-a-src" (:src (br/run-names "a"))))
    (is (= "boxp869-abcd1234-src" (:src (br/run-names "abcd1234"))))
    (doseq [bad [nil "" "R3" "r-3" "abcd12345" "r3/../x" " r3"]]
      (is (= "name_guard" (try (br/run-names bad) nil (catch clojure.lang.ExceptionInfo e (:step (ex-data e)))))
          (pr-str bad)))))

(deftest snapshot-ready
  (is (true? (br/snapshot-ready? {:name "boxp869-r3-s1" :readyToUse true})))
  (is (false? (br/snapshot-ready? {:name "boxp869-r3-s1" :readyToUse false})))
  (is (false? (br/snapshot-ready? nil)))
  (is (false? (br/snapshot-ready? {:type "error" :message "not found"}))))

(deftest safe-detail
  (testing "spec §4-4: drop after ?, keep only [A-Za-z0-9 _.:,/-<>\"], at most 200 chars"
    (let [msg "failed to backup snapshot: admission webhook \"validator.longhorn.io\" denied the request: snapshot <nil> is invalid"]
      (is (= msg (br/safe-detail msg))))
    (is (= "url s3://boxp869us-east-1/" (br/safe-detail "url s3://boxp869@us-east-1/?backup=x&volume=y"))
        "query dropped")
    (is (not (str/includes? (br/safe-detail "a?token=SECRET") "SECRET")))
    (is (= "ab c" (br/safe-detail "a{b}\n c日本")))
    (is (= 200 (count (br/safe-detail (apply str (repeat 300 "x"))))))
    (is (nil? (br/safe-detail nil)))
    (is (nil? (br/safe-detail "")))))

(defn- run-start [responses existing-after]
  ;; responses: seq of {:status :body}; existing-after: call count after which the backup exists
  (let [calls (atom 0) sleeps (atom 0) rs (atom responses)]
    {:out (try (br/start-backup! {:call! (fn [] (swap! calls inc) (let [r (first @rs)] (swap! rs rest) r))
                                  :exists? (fn [] (and existing-after (>= @calls existing-after)))
                                  :sleep! (fn [] (swap! sleeps inc))
                                  :step "backup_1"})
               :started
               (catch clojure.lang.ExceptionInfo e (ex-data e)))
     :calls @calls :sleeps @sleeps}))

(def rejected {:status 500 :body {:type "error" :message "failed to backup snapshot: snapshot <nil> is invalid?x=1"}})
(def accepted {:status 200 :body {:name "boxp869-r3-src"}})

(deftest backup-start-retry
  (testing "accepted first time -> one call, no wait"
    (is (= {:out :started :calls 1 :sleeps 0} (run-start [accepted] nil))))
  (testing "rejected then accepted -> called again after a wait"
    (is (= {:out :started :calls 2 :sleeps 1} (run-start [rejected accepted] nil))))
  (testing "rejected but the backup of that snapshot exists -> do not call again"
    (is (= {:out :started :calls 1 :sleeps 1} (run-start [rejected accepted] 1))))
  (testing "5 rejections -> failed/backup_1_start with http and detail"
    (let [{:keys [out calls]} (run-start (repeat 10 rejected) nil)]
      (is (= 5 calls))
      (is (= "backup_1_start" (:step out)))
      (is (= 500 (:http out)))
      (is (= "failed to backup snapshot: snapshot <nil> is invalid" (:detail out))))))

(deftest summary-carries-http-detail
  (let [s (br/summary {:result "failed" :step "backup_1_start" :http 500 :detail "denied" :at "t"})]
    (is (= 500 (:http s)))
    (is (= "denied" (:detail s))))
  (is (not (contains? (br/summary {:result "ok" :step "done" :at "t"}) :http))))

;; ---- spec §4-5-1: cleanup Job (2026-12-01, after backup-restore-3 ok)

(def bvs [{:name "boxp869-r3-src-8513ee01" :backupTargetName "gdrive-test"}
          {:name "pvc-1234-abcd" :backupTargetName "default"}
          {:name "boxp869-src-x" :backupTargetName "default"}])

(deftest cleanup-backup-volume-selection
  (testing "only gdrive-test and boxp869-* (default is never a target)"
    (is (= ["boxp869-r3-src-8513ee01"] (br/cleanup-backup-volumes bvs "gdrive-test"))))
  (testing "gdrive-test but not boxp869-* -> failed/name_guard, nothing deleted"
    (is (= "name_guard"
           (try (br/cleanup-backup-volumes (conj bvs {:name "other-vol" :backupTargetName "gdrive-test"}) "gdrive-test") nil
                (catch clojure.lang.ExceptionInfo e (:step (ex-data e)))))))
  (testing "nothing left -> empty"
    (is (= [] (br/cleanup-backup-volumes (rest bvs) "gdrive-test")))))

(deftest cleanup-volume-selection
  (testing "boxp869-* volumes only; production volumes are not selected"
    (is (= ["boxp869-r3-restore" "boxp869-r3-src" "boxp869-src"]
           (br/cleanup-volumes [{:name "pvc-1"} {:name "boxp869-src"} {:name "boxp869-r3-src"}
                                {:name "langfuse-data"} {:name "boxp869-r3-restore"} {:name "boxp869"}])))
    (is (= [] (br/cleanup-volumes [{:name "pvc-1"}])))))

(deftest cleanup-pod-selection
  (testing "label app=boxp869-data and boxp869-* names only"
    (is (= ["boxp869-r3-verify" "boxp869-write-1"]
           (br/cleanup-pods [{:metadata {:name "boxp869-write-1" :labels {:app "boxp869-data"}}}
                             {:metadata {:name "boxp869-r3-verify" :labels {:app "boxp869-data"}}}
                             {:metadata {:name "consent-abc" :labels {:app "longhorn-gdrive-consent"}}}
                             {:metadata {:name "rclone-s3-x" :labels {:app "boxp869-rclone-s3"}}}])))))

(deftest cleanup-pod-list-response
  (testing "spec §4-5-1 step 1: only a 200 with an items array is a pod list"
    (let [pods [{:metadata {:name "boxp869-write-1" :labels {:app "boxp869-data"}}}]]
      (is (= pods (br/pod-list-items {:status 200 :body {:items pods}})))
      (is (= [] (br/pod-list-items {:status 200 :body {:items []}}))))
    (doseq [[resp http] [[{:status 403 :body {:message "forbidden"}} 403]
                         [{:status 500 :body nil} 500]
                         [{:status 200 :body nil} 200]
                         [{:status 200 :body {:items nil}} 200]
                         [{:status 200 :body {:items "x"}} 200]]]
      (is (= {:step "pod_list" :http http}
             (try (br/pod-list-items resp) nil
                  (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:step :http]))))
          (pr-str resp)))))

(deftest cleanup-summary
  (testing "counts and booleans only"
    (is (= {:result "ok" :step "done" :pods 2 :backup_volumes 1 :volumes 3 :remote_empty true}
           (br/cleanup-summary {:result "ok" :step "done" :pods ["a" "b"] :backup-volumes ["boxp869-r3-src-8513ee01"]
                                :volumes ["x" "y" "z"] :remote-empty? true})))
    (is (not (str/includes? (cheshire.core/generate-string
                             (br/cleanup-summary {:result "ok" :step "done" :backup-volumes ["boxp869-r3-src-8513ee01"]}))
                            "boxp869"))))
  (testing "remote not empty -> failed/remote_not_empty"
    (is (= {:result "failed" :step "remote_not_empty" :pods 0 :backup_volumes 0 :volumes 0 :remote_empty false}
           (br/cleanup-summary {:result "failed" :step "remote_not_empty" :remote-empty? false})))))

(deftest remote-empty
  (is (true? (br/remote-empty? (rest bvs) "gdrive-test")))
  (is (false? (br/remote-empty? bvs "gdrive-test"))))

(deftest cleanup-job-manifest
  (let [docs (clj-yaml.core/parse-string (slurp "argoproj/longhorn-gdrive-test/backup-restore-job.yaml") :load-all true)
        jobs (filter #(= "Job" (:kind %)) docs)
        job (first jobs)
        spec (get-in job [:spec :template :spec])
        init (second (:initContainers spec)) main (first (:containers spec))
        envmap (fn [c] (into {} (map (juxt :name :value) (:env c))))]
    (is (= ["cleanup-2"] (map #(get-in % [:metadata :name]) jobs)) "cleanup-1 is replaced by cleanup-2, one cleanup Job")
    (is (= 0 (get-in job [:spec :backoffLimit])))
    (is (= "cleanup" (get (envmap init) "MODE")) "Longhorn/Drive cleanup runs first as initContainer")
    (is (= ["bb" "/app/backup-restore.clj"] (:command init)))
    (is (= "cleanup" (get (envmap main) "MODE")) "SSM deletion only after the init succeeded")
    (is (= ["bb" "/app/consent.clj"] (:command main)))
    (is (= "token-writer" (-> main :envFrom first :secretRef :name)))
    (is (nil? (:envFrom init)) "the Longhorn step never sees AWS keys")))

;; ---- spec §4-5-1 step 4 (codex review P1): judge empty only after a confirmed sync
(defn bt [req synced avail] {:spec {:syncRequestedAt req} :status {:lastSyncedAt synced :available avail}})

(deftest sync-done
  (testing "new request (after P) and lastSyncedAt caught up and available -> done"
    (is (true? (br/sync-done? (bt "2026-12-01T11:40:00Z" "2026-12-01T11:40:00Z" true) "2026-12-01T11:31:38Z")))
    (is (true? (br/sync-done? (bt "2026-12-01T11:40:00Z" "2026-12-01T11:40:05Z" true) "2026-12-01T11:31:38Z")))
    (is (true? (br/sync-done? (bt "2026-12-01T11:40:00Z" "2026-12-01T11:40:00Z" true) nil)) "no previous request"))
  (testing "sync not finished yet (lastSyncedAt older than the request) -> not done"
    (is (false? (br/sync-done? (bt "2026-12-01T11:40:00Z" "2026-12-01T11:31:38Z" true) "2026-12-01T11:31:38Z")))
    (is (false? (br/sync-done? (bt "2026-12-01T11:40:00Z" nil true) "2026-12-01T11:31:38Z"))))
  (testing "our request not recorded yet (syncRequestedAt still P) -> not done"
    (is (false? (br/sync-done? (bt "2026-12-01T11:31:38Z" "2026-12-01T11:31:38Z" true) "2026-12-01T11:31:38Z")))
    (is (false? (br/sync-done? (bt nil nil true) nil))))
  (testing "unavailable -> not done"
    (is (false? (br/sync-done? (bt "2026-12-01T11:40:00Z" "2026-12-01T11:40:00Z" false) "2026-12-01T11:31:38Z"))))
  (testing "unreadable CR (nil body) or bad time -> not done"
    (is (false? (br/sync-done? nil "2026-12-01T11:31:38Z")))
    (is (false? (br/sync-done? (bt "garbage" "garbage" true) nil)))))

(deftest target-reader-role
  (let [docs (clj-yaml.core/parse-string (slurp "argoproj/longhorn-gdrive-test/target/rbac-reader.yaml") :load-all true)
        role (first (filter #(= "Role" (:kind %)) docs))
        rb (first (filter #(= "RoleBinding" (:kind %)) docs))]
    (is (= [{:apiGroups ["longhorn.io"] :resources ["backuptargets"] :resourceNames ["gdrive-test"] :verbs ["get"]}]
           (:rules role)) "get on gdrive-test only")
    (is (= [{:kind "ServiceAccount" :name "backup-restore" :namespace "longhorn-gdrive-test"}] (:subjects rb)))))

;; ---- spec §4-5-1 cleanup-2 (2026-12-01): drive-trash initContainer + relay without trash.
;; drive-trash.sh runs against a fake rclone that records its argv; expected results
;; come from the spec examples.
(defn run-drive-trash
  "opts: :before/:after = trashed file names listed by the 1st/2nd lsf, :fail = set of
  subcommands that exit 1. Returns {:exit :json :calls}."
  [{:keys [before after fail]}]
  (let [d (str (fs/create-temp-dir)) bin (str d "/bin")]
    (fs/create-dirs bin)
    (spit (str d "/lsf1") (str/join "\n" before)) (spit (str d "/lsf2") (str/join "\n" after))
    (spit (str d "/fail") (str/join "\n" (map name fail)))
    (spit (str bin "/rclone")
          (str "#!/bin/sh\nD=" d "\necho \"$*\" >> $D/calls\n"
               "grep -qx \"$1\" $D/fail && exit 1\n"
               "if [ \"$1\" = lsf ]; then n=$(grep -c '^lsf' $D/calls); cat $D/lsf$n; echo; fi\nexit 0\n"))
    (fs/set-posix-file-permissions (str bin "/rclone") "rwxr-xr-x")
    (let [r (p/sh {:env (assoc (into {} (System/getenv)) "PATH" (str bin ":" (System/getenv "PATH"))
                               "RESULT_FILE" (str d "/result"))}
                  "sh" "argoproj/longhorn-gdrive-test/scripts/drive-trash.sh")]
      {:exit (:exit r)
       :json (json/parse-string (str/trim (slurp (str d "/result"))) true)
       :calls (str/split-lines (slurp (str d "/calls")))})))

(deftest drive-trash-ok
  (let [{:keys [exit json calls]} (run-drive-trash {:before ["a" "b" "c"] :after []})]
    (is (= 0 exit))
    (is (= {:result "ok" :trashed_before 3 :trashed_after 0 :rmdirs_ok true} json))
    (is (= ["lsf" "delete" "rmdirs" "lsf"] (map #(first (str/split % #" ")) calls)) "count, delete trashed, rmdirs, count")
    (testing "every call stays under the test bucket and only touches trashed items permanently"
      (is (every? #(str/includes? % "gd:boxp869-longhorn-test/boxp869") calls))
      (is (every? #(str/includes? % "--drive-trashed-only") calls))
      (is (str/includes? (nth calls 1) "--drive-use-trash=false"))
      (is (str/includes? (nth calls 2) "--drive-use-trash=false"))
      (is (str/includes? (nth calls 2) "--leave-root"))
      (is (str/includes? (nth calls 2) "gd:boxp869-longhorn-test/boxp869/backupstore/volumes")))))

(deftest drive-trash-empty
  (let [{:keys [exit json]} (run-drive-trash {:before [] :after []})]
    (is (= 0 exit))
    (is (= {:result "ok" :trashed_before 0 :trashed_after 0 :rmdirs_ok true} json))))

(deftest drive-trash-rmdirs-failure-is-recorded-only
  (let [{:keys [exit json]} (run-drive-trash {:before ["a"] :after [] :fail #{:rmdirs}})]
    (is (= 0 exit))
    (is (= {:result "ok" :trashed_before 1 :trashed_after 0 :rmdirs_ok false} json))))

(deftest drive-trash-failures-stop
  (let [{:keys [exit json calls]} (run-drive-trash {:before ["a"] :after [] :fail #{:delete}})]
    (is (= 1 exit))
    (is (= "failed" (:result json)))
    (is (= "delete" (:step json)))
    (is (not-any? #(str/starts-with? % "rmdirs") calls) "stops at the failed delete"))
  (let [{:keys [exit json]} (run-drive-trash {:before ["a"] :after [] :fail #{:lsf}})]
    (is (= 1 exit))
    (is (= {:result "failed" :step "count_before"} (select-keys json [:result :step]))))
  (let [{:keys [exit json]} (run-drive-trash {:before ["a" "b"] :after ["b"]})]
    (is (= 1 exit))
    (is (= {:result "failed" :step "trash_remaining" :trashed_before 2 :trashed_after 1}
           (select-keys json [:result :step :trashed_before :trashed_after])))))

(deftest drive-trash-never-empties-the-whole-trash
  (let [s (slurp "argoproj/longhorn-gdrive-test/scripts/drive-trash.sh")]
    (is (not (re-find #"rclone\s+(purge|cleanup|backend)" s)) "no purge / emptyTrash / backend commands")))

(deftest cleanup-2-manifest
  (let [docs (clj-yaml.core/parse-string (slurp "argoproj/longhorn-gdrive-test/backup-restore-job.yaml") :load-all true)
        job (first (filter #(= "Job" (:kind %)) docs))
        inits (get-in job [:spec :template :spec :initContainers])
        envmap (fn [c] (into {} (map (juxt :name :value) (:env c))))
        relay (first (filter #(= "Deployment" (:kind %))
                             (clj-yaml.core/parse-string (slurp "argoproj/longhorn-gdrive-test/relay.yaml") :load-all true)))
        rc (first (get-in relay [:spec :template :spec :containers]))]
    (is (= ["drive-trash" "longhorn"] (map :name inits)) "Drive trash first, then Longhorn")
    (is (= ["sh" "/app/drive-trash.sh"] (:command (first inits))))
    (is (= "rclone-relay" (-> inits first :envFrom first :secretRef :name)) "same drive.file token as the relay")
    (is (= (:image rc) (:image (first inits))) "same rclone image as the relay")
    (is (= {"RCLONE_CONFIG_GD_TYPE" "drive" "RCLONE_CONFIG_GD_SCOPE" "drive.file"}
           (select-keys (envmap (first inits)) ["RCLONE_CONFIG_GD_TYPE" "RCLONE_CONFIG_GD_SCOPE"])))
    (is (= "false" (get (envmap rc) "RCLONE_DRIVE_USE_TRASH")) "relay deletes without the trash")))
;; ---- spec §4-5 段 2a (2026-12-01): empty both child apps so their prune removes the test set.
(deftest teardown-stage-2a
  (doseq [dir ["argoproj/longhorn-gdrive-test" "argoproj/longhorn-gdrive-test/target"]]
    (let [k (clj-yaml.core/parse-string (slurp (str dir "/kustomization.yaml")))]
      (is (= [] (:resources k)) (str dir ": no resources"))
      (is (nil? (:configMapGenerator k)) (str dir ": no generators"))))
  (doseq [f ["application.yaml" "target-application.yaml"]]
    (let [app (clj-yaml.core/parse-string (slurp (str "argoproj/longhorn-gdrive-test/" f)))
          sp (get-in app [:spec :syncPolicy])]
      (is (= {:prune true :selfHeal true :allowEmpty true} (into {} (:automated sp))) (str f ": prune with allowEmpty"))
      (is (not (some #{"CreateNamespace=true"} (:syncOptions sp))) (str f ": namespace is not recreated"))
      (is (nil? (get-in app [:metadata :finalizers])) (str f ": no finalizer (prune guard shape 2 for stage 2b)")))))

(let [{:keys [fail error]} (run-tests)]
  (if (zero? (+ fail error)) (println "ALL OK") (System/exit 1)))
