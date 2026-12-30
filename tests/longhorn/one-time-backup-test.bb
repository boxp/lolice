#!/usr/bin/env bb
;; BOXP-1522: 止めているアプリの巻を 1 回だけ backup するマニフェスト（target/once-*.yaml）の静的テスト。
;; 期待値は Obsidian Projects/codex-drive-backup/spec.md §7-6 から取る。
;; 使い方: bb tests/longhorn/one-time-backup-test.bb
(require '[clj-yaml.core :as yaml]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def root (-> *file* io/file .getCanonicalFile .getParentFile .getParentFile .getParentFile))
(def target-dir "argoproj/codex-drive-backup/target/")
(defn docs [file]
  (->> (yaml/parse-stream (io/reader (io/file root (str target-dir file))) :load-all true)
       (remove nil?)))

(def failures (atom 0))
(defn check [label ok]
  (println (if ok "ok  " "FAIL") label)
  (when-not ok (swap! failures inc)))

;; いま Git に置く 1 回だけの backup。合格を記録したら Git から外し、ここも空にする（§7-6 の手順 5）。
(def once {"once-ark-stopped.yaml" "volume-ark-server-data-claim.yaml"})

(def files (filter #(str/starts-with? % "once-") (map #(.getName %) (.listFiles (io/file root target-dir)))))
(def listed (set (:resources (first (docs "kustomization.yaml")))))
(defn annotation [d k] (get-in d [:metadata :annotations k] ""))

(check "1 回だけの backup は決めた物だけ" (= (set (keys once)) (set files)))
(doseq [[f volume-file] once
        :when (some #{f} files)
        :let [ds (docs f)
              [snap] (filter #(= "Snapshot" (:kind %)) ds)
              [backup] (filter #(= "Backup" (:kind %)) ds)
              volume (first (docs volume-file))
              volume-name (get-in volume [:metadata :name])]]
  (check (str f " は kustomization に載っている") (contains? listed f))
  (check (str f " は Snapshot 1 つと Backup 1 つだけ") (= ["Backup" "Snapshot"] (sort (map :kind ds))))
  (check (str f " は Snapshot が先、Backup が後")
         (= ["0" "1"] (map #(annotation % :argocd.argoproj.io/sync-wave) [snap backup])))
  (check (str f " の Snapshot は止めている巻の控えを新しく取る")
         (and (= volume-name (get-in snap [:spec :volume])) (true? (get-in snap [:spec :createSnapshot]))))
  (check (str f " の Backup はその控えを使う") (= (get-in snap [:metadata :name]) (get-in backup [:spec :snapshotName])))
  (check (str f " の Backup は巻の宛先と同じ codex-drive へ送る")
         (and (= "codex-drive" (get-in volume [:spec :backupTargetName]))
              (= {:backup-volume volume-name :backup-target "codex-drive"} (into {} (get-in backup [:metadata :labels])))))
  (check (str f " の Backup は差分だけを送る") (= "incremental" (get-in backup [:spec :backupMode])))
  (check (str f " の Backup の名前は Longhorn が付ける形と同じ")
         (some? (re-matches #"backup-[0-9a-f]{16}" (get-in backup [:metadata :name]))))
  (check (str f " の Backup は定期 job の物ではない（保持 3 の整理で消えない）")
         (not (contains? (into {} (get-in backup [:spec :labels])) :RecurringJob)))
  (check (str f " は Git から外しても消えず、差分にもならない")
         (every? (fn [d] (let [o (set (str/split (annotation d :argocd.argoproj.io/sync-options) #","))]
                           (and (o "Prune=false") (o "Delete=false")
                                (= "IgnoreExtraneous" (annotation d :argocd.argoproj.io/compare-options)))))
                 [snap backup])))

(println (if (zero? @failures) "all passed" (str @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
