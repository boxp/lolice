#!/usr/bin/env bb
;; BOXP-1475: 本物の renovate.json を壊し、固定版の Renovate 本体の計算と guard.bb で落ちることを確かめる。
;; 期待値は vault の spec (Projects/renovate-stop-approval/spec.md) の C の表から。
;; 要: RENOVATE_DIR (node_modules/renovate)、node。registry には問い合わせない。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json]
         '[clj-yaml.core :as yaml] '[clojure.string :as str])

(def repo (str (fs/parent (fs/parent (fs/parent (fs/canonicalize *file*))))))
(def scripts (str repo "/scripts/renovate-automerge-guard/"))
(def renovate-dir (or (System/getenv "RENOVATE_DIR") (do (println "RENOVATE_DIR が必要") (System/exit 2))))
(def haas "argoproj/even-g2-lab/deployment-kohako-stt-haas.yaml")
(def calico "argoproj/calico/values.yaml")
(def gateway "argoproj/stable-diffusion/sd-gateway-deployment.yaml")
(def config (json/parse-string (slurp (str repo "/renovate.json")) true))
(def tmp (str (fs/create-temp-dir {:prefix "effective-test"})))

(defn docker [n v] {:depName n :packageName n :currentValue v :datasource "docker" :versioning "docker" :currentDigest (str "sha256:" (apply str (repeat 64 "c")))})
(def python (docker "docker.io/library/python" "3.12-slim"))
(def report
  {:repositories
   {:local
    {:packageFiles
     {:kubernetes [{:packageFile haas :deps [python {:depName "Deployment" :packageName "Deployment" :currentValue "apps/v1" :datasource "kubernetes-api" :versioning "kubernetes-api"}]}
                   {:packageFile gateway :deps [python]}]
      :helm-values [{:packageFile calico :deps [(docker "tigera/operator" "v1.44.1")]}]}}}})
(def policy
  {:approval [{:service "h" :paths [haas calico] :reason "r" :basis "b"}]
   :auto [{:service "g" :paths [gateway] :reason "r" :basis "b"}]})
(spit (str tmp "/report.json") (json/generate-string report))
(spit (str tmp "/policy.yaml") (yaml/generate-string policy))

(defn haas-rule? [r] (= [haas] (:matchFileNames r)))
(defn on-haas [f] (update config :packageRules (partial mapv #(if (haas-rule? %) (f %) %))))
(defn add-rule [r] (update config :packageRules #(conj (vec %) r)))
(defn drop-rules [pred] (update config :packageRules (partial filterv (complement pred))))

(def cases
  [["C1 今の設定" config 0 []]
   ["C2 事故当時の設定（Haas の規則が無い）" (drop-rules haas-rule?) 1 [haas "digest" "minor"]]
   ["C3 minor だけ手動" (on-haas #(assoc % :matchUpdateTypes ["minor"])) 1 [haas "digest"]]
   ["C4 後の規則が python を自動に戻す" (add-rule {:matchPackageNames ["docker.io/library/python"] :automerge true}) 1 [haas "digest" "minor"]]
   ["C5 専用の PR に分けない" (on-haas #(dissoc % :groupName)) 1 [gateway "巻き添え"]]
   ["C5 後の規則が全 docker をまとめる" (add-rule {:matchDatasources ["docker"] :groupName "all images"}) 1 [gateway "巻き添え"]]
   ["C6 規則のファイル名が違う" (on-haas #(assoc % :matchFileNames ["argoproj/even-g2-lab/old.yaml"])) 1 [haas]]
   ["C8 全部を手動にする" (add-rule {:matchFileNames ["**"] :automerge false}) 1 [gateway "止まっている"]]
   ["C11 種類の違う更新が同じ PR にまとまる" (-> (on-haas #(assoc % :minor {:groupName "haas other"} :patch {:groupName "haas other"}))
                                              (update :packageRules conj {:matchFileNames [gateway] :matchUpdateTypes ["minor"] :groupName "kohako-stt-haas image"}))
    1 [gateway "巻き添え"]]
   ["C11 承認が要る major と通常の更新が同じ PR にまとまる" (-> (add-rule {:matchFileNames [haas] :matchUpdateTypes ["major"] :groupName "shared"})
                                                                  (update :packageRules conj {:matchFileNames [gateway] :matchUpdateTypes ["minor"] :groupName "major-shared"}))
    1 [gateway "巻き添え"]]
   ["C12 gateway の digest だけ手動" (add-rule {:matchFileNames [gateway] :matchUpdateTypes ["digest"] :automerge false}) 1 [gateway "digest" "止まっている"]]
   ["C13 新しい版で決まる自動 merge" (add-rule {:matchFileNames [haas] :matchNewValue "/^3\\.13/" :automerge true}) 2 []]
   ["C13 配布元の URL で決まる自動 merge" (add-rule {:matchSourceUrls ["https://github.com/**"] :digest {:automerge true}}) 2 []]
   ["C13 新しい版で決まるまとまり" (add-rule {:matchNewValue "/^3\\.13/" :groupName "all images"}) 2 []]
   ["C13 新しい版で決まる手動化は、auto の自動 merge を止め得る" (add-rule {:matchNewValue "/^3\\.13/" :automerge false}) 2 []]
   ["C13 種類ごとの設定で手動にしても同じ" (add-rule {:matchFileNames [haas gateway] :matchNewValue "/^3\\.13/" :minor {:automerge false}}) 2 []]
   ["C13 承認が要るファイルだけの手動化は成功" (add-rule {:matchFileNames [haas] :matchNewValue "/^3\\.13/" :automerge false}) 0 []]
   ["C9 脆弱性の更新だけ自動" (assoc config :vulnerabilityAlerts {:automerge true}) 1 [haas "vulnerability"]]
   ["C9 digest の設定で自動に戻す" (on-haas #(assoc % :digest {:automerge true})) 1 [haas "digest"]]
   ["force で自動に戻す" (assoc config :force {:automerge true}) 1 [haas "digest"]]
   ["Calico の規則が無い" (drop-rules #(= [calico] (:matchFileNames %))) 1 [calico "minor"]]
   ["C10 知らない preset" (update config :extends conj "local>/nonexistent") 2 []]])

(defn run-case [i [label cfg exit texts]]
  (let [conf (str tmp "/" i ".json") eff (str tmp "/" i ".effective.json")
        _ (spit conf (json/generate-string cfg))
        node (p/sh {:extra-env {"NODE_COMPILE_CACHE" (str tmp "/node-cache")}} "node" (str scripts "effective.mjs") "--renovate" renovate-dir "--config" conf
                   "--report" (str tmp "/report.json") "--strict" (str haas "," calico))
        _ (spit eff (:out node))
        r (if (zero? (:exit node))
            (p/sh "bb" (str scripts "guard.bb") "config" "--root" repo "--policy" (str tmp "/policy.yaml")
                  "--report" (str tmp "/report.json") "--effective" eff)
            node)
        ok (and (= exit (:exit r)) (every? #(str/includes? (:out r) %) texts))]
    (locking *out*
      (println (if ok "ok  " "FAIL") label (str "(exit " (:exit r) ")"))
      (when-not ok (println (:out r) (:err r))))
    ok))

;; JOBS 個ずつ並べて動かす (既定 2。1 個で 1 CPU と数百 MB を使う)。
(def jobs (or (some-> (System/getenv "JOBS") parse-long) 2))
(let [results (->> (map-indexed vector cases) (partition-all jobs)
                   (mapcat (fn [pair] (mapv deref (mapv (fn [[i c]] (future (run-case i c))) pair)))) doall)]
  (fs/delete-tree tmp)
  (println (count (filter true? results)) "/" (count cases) "ok")
  (System/exit (if (every? true? results) 0 1)))
