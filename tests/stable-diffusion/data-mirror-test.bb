#!/usr/bin/env bb
;; BOXP-1522（Obsidian Projects/codex-drive-backup/spec.md §7-6b）: sd-webui-data の写しのテスト。
;; 期待値は仕様の表と例から。sha256・大きさ・時刻・権限は coreutils で別に求める（実装からは写さない）。
;; 使い方: bb tests/stable-diffusion/data-mirror-test.bb
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json]
         '[clj-yaml.core :as yaml] '[clojure.java.io :as io] '[clojure.string :as str])
(import '[java.time Instant LocalTime])

(def root (str (-> *file* io/file .getCanonicalFile .getParentFile .getParentFile .getParentFile)))
(def app (str root "/argoproj/stable-diffusion"))
(def script (str app "/data-mirror.clj"))
(def failures (atom 0))
(defn check [label ok? & [detail]]
  (if ok? (println "ok  " label)
      (do (swap! failures inc) (println "FAIL" label (or detail "")))))

;; 節どうしは一時フォルダも数え方も別なので、同時に動かす。出力は書いた順にまとめて出す。
(def sections (atom []))
(defmacro section [title & body]
  `(swap! sections conj
          [~title (future (let [t# (System/currentTimeMillis)
                                out# (with-out-str (try ~@body (catch Throwable e# (check (str ~title " が最後まで動く") false (str e#)))))]
                            [out# (- (System/currentTimeMillis) t#)]))]))

(load-file script)
(def mirror! (resolve 'data-mirror/mirror!))
(def verify (resolve 'data-mirror/verify))
(def list-only? (resolve 'data-mirror/list-only?))
(def stat (resolve 'data-mirror/stat))

(def MiB (* 1024 1024))
(def GiB (* 1024 MiB))
(defn sh [& args] (str/trim (:out (apply p/shell {:out :string :err :string} args))))
(defn sha [f] (first (str/split (sh "sha256sum" "--" (str f)) #"\s" 2)))
(defn put! [dir rel content] (let [f (fs/path dir rel)] (fs/create-dirs (fs/parent f)) (spit (str f) content) f))
(defn sparse! [dir rel size] (let [f (fs/path dir rel)] (fs/create-dirs (fs/parent f)) (sh "truncate" "-s" (str size) (str f)) f))
;; 一時フォルダは全部この下に作り、最後にまとめて消す。
(def scratch (fs/create-temp-dir {:prefix "sd-mirror-"}))
(defn tmp [] (str (fs/create-temp-dir {:dir scratch})))
(defn tree
  "dir の下の相対パス → [種類 中身]。ファイルは sha256、リンクは向き先。"
  [dir]
  (let [all (fs/glob dir "**" {:hidden true})
        plain (filter #(fs/regular-file? % {:nofollow-links true}) all)
        shas (when (seq plain)
               (zipmap plain (map #(subs % 0 64) (str/split (:out (apply p/shell {:out :string} "sha256sum" "-z" "--" (map str plain))) #"\u0000"))))]
    (into (sorted-map)
          (for [f all] [(str (fs/relativize dir f)) (cond (fs/sym-link? f) [:link (str (fs/read-link f))]
                                                          (fs/directory? f) [:dir]
                                                          :else [:file (shas f)])]))))
(defn stats [dir] (sh "find" dir "-printf" "%p %i %C@ %s\n"))
(defn run!* [src dst & [opts]]
  (mirror! (merge {:src src :dst dst :usable (constantly (* 100 GiB))} opts)))
(defn run-bb [env & args] (apply p/shell {:out :string :err :out :continue true :extra-env env} "bb" script args))
(defn failure [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (or (:reason (ex-data e)) :no-reason))))
(defn tsv [dst name] (->> (slurp (str dst "/" name)) str/split-lines (remove str/blank?) (mapv #(str/split % #"\t" -1))))

;; --- 写す物の決まり（§7-6b の「写す物の決まり」と例の表） ---
(section "写す物の決まり"
(doseq [[path size listed? why]
        [["comfyui/models/diffusion_models/m.safetensors" (* 20 GiB) true "20 GiB のモデル"]
         ["models/VAE/just.safetensors" (* 100 MiB) true "ちょうど 100 MiB のモデル"]
         ["models/VAE/under.safetensors" (dec (* 100 MiB)) false "100 MiB に 1 バイト足りないモデル"]
         ["models/Lora/big.safetensors" (* 1866 MiB) false "1.8 GiB の LoRA（SD.Next）"]
         ["comfyui/models/loras/big.safetensors" (* 1866 MiB) false "1.8 GiB の LoRA（ComfyUI）"]
         ["models/styles/a.json" 2048 false "モデル置き場の 2 KB の設定"]
         ["outputs/movie.mp4" (* 300 MiB) false "モデル置き場の外の 300 MiB の動画"]
         ["comfyui/workflows/new.json" 10 false "新しいフォルダ"]
         ["models/Lora-old/x.safetensors" (* 200 MiB) true "LoRA の置き場と名前が似ただけのフォルダ"]
         ["comfyui/output/models/x.mp4" (* 200 MiB) false "モデル置き場ではない models フォルダ"]]]
  (check (str why "は" (if listed? "一覧だけ" "写す")) (= listed? (boolean (list-only? {:path path :type "f" :size size}))))))

;; --- 1 回目・何も変わらない回・変わった回 ---
(section "1 回目・何も変わらない回・変わった回"
(let [src (tmp) dst (tmp)]
  (put! src "comfyui/output/a.png" "image-a")
  (put! src "comfyui/user/default/workflows/w.json" "{}")
  (put! src "outputs/日本語 の 名前.png" "image-j")
  (put! src "outputs/tab\tand\\back.txt" "odd name")
  (put! src "models/Lora/l.safetensors" "lora")
  (put! src "models/styles/s.json" "style")
  (put! src "secrets.json" "secret")
  (sh "chmod" "600" (str src "/secrets.json"))
  (sh "touch" "-d" "2026-11-02T03:04:05.678Z" (str src "/comfyui/output/a.png"))
  (fs/create-dirs (fs/path src "embeddings"))
  (put! src "models/huggingface/blobs/small" "blob")
  (sparse! src "models/huggingface/blobs/large" (* 100 MiB))
  (fs/create-dirs (fs/path src "models/huggingface/snap"))
  (fs/create-sym-link (fs/path src "models/huggingface/snap/small") "../blobs/small")
  (fs/create-sym-link (fs/path src "models/huggingface/snap/large") "../blobs/large")
  (put! dst "lost+found/x" "ext4 の物")
  (let [before (stats src)
        want (dissoc (tree src) "models/huggingface/blobs/large")
        r (run!* src dst)
        rows (tsv dst "manifest.tsv") by-path (into {} (map (juxt #(nth % 7) identity)) rows)]
    (check "写した木は、大きいモデルを除いて元と同じ（リンクと空のフォルダも）" (= want (tree (str dst "/data"))))
    (check "元は変わらない" (= before (stats src)))
    (check "数えた結果: 写したファイル 8、一覧だけ 1" (= [8 1] [(:copied r) (:listed r)]) r)
    (check "写しの更新時刻は元と同じ" (= "1793588645.678" (subs (sh "stat" "-c" "%.3Y" (str dst "/data/comfyui/output/a.png")) 0 14)))
    (check "写しの権限は元と同じ（600 は 600 のまま）" (= "600" (sh "stat" "-c" "%a" (str dst "/data/secrets.json"))))
    (check "一覧の行に、元の sha256・大きさ・権限・持ち主がある"
           (= ["f" (sha (str src "/secrets.json")) "6" "600" (sh "id" "-u") (sh "id" "-g")]
              (let [x (by-path "secrets.json")] [(x 0) (x 1) (x 2) (x 4) (x 5) (x 6)])))
    (check "名前のタブと \\ は逃がして書く" (contains? by-path "outputs/tab\\tand\\\\back.txt"))
    (check "大きいモデルは一覧に sha256 と大きさが残る"
           (= [[(sha (str src "/models/huggingface/blobs/large")) (str (* 100 MiB)) "models/huggingface/blobs/large"]]
              (map (fn [x] [(x 1) (x 2) (x 7)]) (tsv dst "not-copied.tsv"))))
    (check "作業用の物は残らない" (and (not (fs/exists? (str dst "/manifest.prev.tsv"))) (empty? (fs/list-dir (str dst "/tmp")))))
    (check "ext4 の lost+found には触らない" (= "ext4 の物" (slurp (str dst "/lost+found/x")))))
  ;; 何も変わっていない
  (let [before (stats (str dst "/data"))
        large (str src "/models/huggingface/blobs/large") old-sha (sha large) mtime (sh "stat" "-c" "%y" large)]
    (p/shell {:in "X" :out :string :err :string} "dd" (str "of=" large) "bs=1" "conv=notrunc")
    (sh "touch" "-d" mtime large)
    (let [r (run!* src dst)]
      (check "変わっていない回は、1 つも写さない" (= [0 8] [(:copied r) (:kept r)]) r)
      (check "変わっていない回は、写しを書き直さない（inode と変更時刻が同じ）" (= before (stats (str dst "/data"))))
      (check "大きさと時刻が同じ大きいモデルは読み直さない" (and (not= old-sha (sha large)) (= old-sha (second (first (tsv dst "not-copied.tsv"))))))
      (check "変わっていない回の後も、照合は合格" (= [0 0 0] ((juxt :bad :missing :extra) (verify dst))))))
  ;; 権限だけ変わった（大きさと更新時刻は同じ）
  (sh "chmod" "640" (str src "/comfyui/user/default/workflows/w.json"))
  (let [r (run!* src dst)]
    (check "権限だけ変わった → 写し直さず、一覧の権限だけ新しくなる"
           (= [0 "640"] [(:copied r) (some (fn [x] (when (= "comfyui/user/default/workflows/w.json" (x 7)) (x 4))) (tsv dst "manifest.tsv"))]) r))
  ;; 変わった
  (put! src "comfyui/output/a.png" "image-a2")
  (put! src "comfyui/workflows/new.json" "new dir")
  (fs/delete (str src "/models/styles/s.json"))
  (fs/delete-tree (str src "/outputs"))
  (put! src "outputs" "フォルダがファイルになった")
  (fs/delete (str src "/secrets.json"))
  (put! src "secrets.json/x" "ファイルがフォルダになった")
  (fs/delete (str src "/models/huggingface/snap/small"))
  (fs/create-sym-link (fs/path src "models/huggingface/snap/small") "../blobs/large")
  (run!* src dst)
  (check "変えた・足した・消した・種類が変わった物も、元と同じになる"
         (= (dissoc (tree src) "models/huggingface/blobs/large") (tree (str dst "/data"))))
  (let [v (verify dst)] (check "照合: 全部合い、余りも不足も無い" (= [0 0 0] ((juxt :bad :missing :extra) v)) v))
  ;; 照合は壊れに気付く
  (let [f (str dst "/data/comfyui/output/a.png") t (sh "stat" "-c" "%y" f)]
    (spit f "image-aX") (sh "touch" "-d" t f)
    (check "照合: 同じ大きさ・同じ時刻でも、中身が違えば気付く" (= 1 (:bad (verify dst))))
    (fs/delete f)
    (check "照合: 足りないファイルに気付く" (= 1 (:missing (verify dst))))
    (put! dst "data/outside.txt" "?")
    (check "照合: 一覧に無いファイルに気付く" (= 1 (:extra (verify dst))))
    (run!* src dst)
    (check "写しが壊れて大きさや有無が違う時は、次の回で直る" (= [0 0 0] ((juxt :bad :missing :extra) (verify dst)))))))

;; --- 写す前に止まる（写しには触らない） ---
(section "写す前に止まる"
(let [src (tmp) dst (tmp) nm #(format "outputs/%03d.png" %)]
  (doseq [i (range 20)] (put! src (nm i) (str "image " i)))
  (run!* src dst)
  (let [before (stats dst)
        untouched (fn [label want f] (check (str label " → 失敗し、写しには触らない") (and (= want (failure f)) (= before (stats dst))) (failure f)))]
    (untouched "元が空" :source-empty #(run!* (tmp) dst))
    (put! src "outputs/new.png" (apply str (repeat 1000 "x")))
    (untouched "空きが、写す量 + 1 GiB に 1 バイト足りない" :no-space #(run!* src dst {:usable (constantly (+ GiB 999))}))
    (fs/delete (str src "/outputs/new.png"))
    (doseq [i (range 11)] (fs/delete (str src "/" (nm i))))
    (untouched "前回 20 個、今回 9 個（半分未満）" :source-shrunk #(run!* src dst))
    (put! src (nm 0) "back")
    (run!* src dst)
    (check "前回 20 個、今回 10 個（ちょうど半分）は写す" (= 10 (count (filter #(= :file (first (val %))) (tree (str dst "/data"))))))
    (put! src "outputs/new.png" (apply str (repeat 1000 "x")))
    (check "空きが、写す量 + 1 GiB ちょうどなら写す" (= 1 (:copied (run!* src dst {:usable (constantly (+ GiB 1000))})))))
  ;; まとめて消したのが意図どおりの時（ALLOW_FILES_DOWN_TO）。前回 11 個、今回 4 個。
  (doseq [i (range 11 18)] (fs/delete (str src "/" (nm i))))
  (let [before (stats dst) shrunk #(failure (fn [] (run!* src dst {:min-files %})))]
    (check "減ってよい数が 5、今回 4 個 → 失敗し、写しには触らない" (= [:source-shrunk before] [(shrunk 5) (stats dst)]))
    (check "元が空なら、減ってよい数が 0 でも失敗し、写しには触らない" (= [:source-empty before] [(failure #(run!* (tmp) dst {:min-files 0})) (stats dst)]))
    (check "減ってよい数が 4、今回 4 個 → 写す" (and (= 4 (:files (run!* src dst {:min-files 4}))) (= (tree src) (tree (str dst "/data")))))
    (check "1 回成功した後は、減ってよい数が無くても写す" (= 4 (:kept (run!* src dst))))))
(check "元のフォルダそのものが無い → 失敗" (= :source-empty (failure #(run!* (str (tmp) "/none") (tmp))))))

;; --- 途中で切れた次の回は、続きから ---
(section "途中で切れた次の回は、続きから"
(let [src (tmp) dst (tmp) n (atom 0) cut (fn [step] (when (and (= :move step) (= 4 (swap! n inc))) (throw (ex-info "切れた" {:reason :cut}))))
      inodes #(into {} (map (juxt str (fn [f] (sh "stat" "-c" "%i" (str f))))) (fs/glob (str dst "/data") "**.png"))]
  (doseq [i (range 6)] (put! src (str "outputs/" i ".png") (str "image " i)))
  (check "3 個写したところで切れた" (= [:cut 3] [(failure #(run!* src dst {:before-step cut})) (count (inodes))]))
  (check "切れた写しには一覧が無く、照合で不合格" (and (not (fs/exists? (str dst "/manifest.tsv"))) (= :no-manifest (failure #(verify dst)))))
  (let [before (inodes) r (run!* src dst)]
    (check "次の回は、写し終えた 3 個に触らず、残りの 3 個を写す" (and (= [3 3] ((juxt :copied :kept) r)) (= before (select-keys (inodes) (keys before)))) r)
    (check "続きから終わった写しも、照合に合格" (= [0 0 0] ((juxt :bad :missing :extra) (verify dst)))))))

;; --- 締切（08:25）: 過ぎていたら始めない。途中で来たら、何の途中でもその場で終わる ---
(section "締切"
(let [src (tmp) dst (tmp)]
  (put! src "outputs/a.png" "a")
  (run!* src dst)
  (put! src "outputs/b.png" "b")
  (let [before (stats dst) r (run-bb {"COPY_UNTIL" "00:00" "HOLD_UNTIL" "00:00"} "mirror" src dst)]
    (check "締切を過ぎてから始まった → 失敗し、写しには触らない" (and (= 1 (:exit r)) (re-find #"MIRROR state=failed reason=too-late" (:out r)) (= before (stats dst))) (:out r)))
  ;; 中身の無い 16 GiB。読み終わるまで待つと、毎秒 2 GiB の機械でも 8 秒かかる。
  (sparse! src "models/VAE/huge" (* 16 GiB))
  (let [until (.plusSeconds (Instant/now) 2)
        r (run-bb {"COPY_UNTIL" (str (LocalTime/ofInstant until java.time.ZoneOffset/UTC)) "HOLD_UNTIL" "00:00"} "mirror" src dst)
        late (- (System/currentTimeMillis) (.toEpochMilli until))]
    (check "大きいファイルを読んでいる途中で締切が来た → 読み終わるのを待たず、3 秒以内に失敗" (and (= 1 (:exit r)) (re-find #"MIRROR state=failed reason=too-late" (:out r)) (< -100 late 3000)) [late (:out r)])
    (check "締切で終わった写しには一覧が無い" (= :no-manifest (failure #(verify dst)))))
  (fs/delete (str src "/models/VAE/huge"))
  (run!* src dst)
  (check "次の回で元と同じになる" (and (= (tree src) (tree (str dst "/data"))) (= [0 0 0] ((juxt :bad :missing :extra) (verify dst)))))))

;; --- 写し終えた後は、締切を過ぎても HOLD_UNTIL まで待つ（先に終わると巻が外れ、backup が動かない） ---
(section "写し終えた後の待ち"
(let [src (tmp) dst (tmp) start (Instant/now) at (fn [s] (str (LocalTime/ofInstant (.plusSeconds start s) java.time.ZoneOffset/UTC)))]
  (put! src "outputs/a.png" "a")
  (let [r (run-bb {"COPY_UNTIL" (at 2) "HOLD_UNTIL" (at 3)} "mirror" src dst) ms (- (System/currentTimeMillis) (.toEpochMilli start))]
    (check "締切（2 秒後）を過ぎても止まらず、3 秒後まで待って 0 で終わる"
           (and (= 0 (:exit r)) (re-find #"(?s)state=done.*state=released" (:out r)) (>= ms 3000)) [ms (:out r)]))))

;; --- 写している間に変わった・消えたファイル ---
(section "写している間に変わった・消えたファイル"
(let [src (tmp) dst (tmp) f (put! src "outputs/live.png" "version-1") hits (atom 0)
      during (fn [change] (fn [path] (when (= path "outputs/live.png") (change (swap! hits inc)))))
      good? #(= [0 0 0] ((juxt :bad :missing :extra) (verify dst)))]
  (put! src "outputs/still.png" "still")
  (let [r (run!* src dst {:before-read (during (fn [n] (when (= 1 n) (spit (str f) "version-2 longer"))))})]
    (check "1 回だけ変わった → やり直して新しい方が写る" (and (= "version-2 longer" (slurp (str dst "/data/outputs/live.png"))) (= 0 (:unstable r)) (good?)) r))
  (reset! hits 0)
  (spit (str f) "v3")
  (let [r (run!* src dst {:before-read (during (fn [n] (spit (str f) (apply str "appending" (repeat n " more")))))})]
    (check "変わり続ける → 2 回で打ち切り、失敗にはしない" (and (= 2 @hits) (= 1 (:unstable r))) [@hits r])
    (check "その写しも照合に合格（写した中身の大きさと sha256 を書く）" (good?) (verify dst)))
  (run!* src dst)
  (check "翌日また写って、元と同じになる" (= (slurp (str f)) (slurp (str dst "/data/outputs/live.png"))))
  (reset! hits 0)
  (spit (str f) "v4")
  (let [r (run!* src dst {:before-read (during (fn [_] (fs/delete-if-exists f)))})]
    (check "写している間に消えた → 無かった物として扱い、前の写しも消す" (and (= ["outputs" "outputs/still.png"] (keys (tree (str dst "/data")))) (good?)) r))
  (put! src "models/VAE/big" (apply str (repeat 2000 "b")))
  (put! src "models/VAE/big2" (apply str (repeat 2000 "c")))
  (let [n (atom 0)
        r (run!* src dst {:big-bytes 1000 :before-read (fn [path] (when (= path "models/VAE/big") (swap! n inc) (fs/delete (str src "/" path))))})]
    (check "大きいモデルが読む直前に消えた → 一覧から抜けるだけ" (= [1 1 ["models/VAE/big2"]] [@n (:listed r) (map #(nth % 7) (tsv dst "not-copied.tsv"))]) [@n r]))))

;; --- 読めないファイル（root では作れないので飛ばす） ---
(section "読めないファイル"
(let [f (put! (tmp) "a/f.txt" "x")]
  (check "無い物の状態は nil（途中がフォルダでなくなった時も）" (= [nil nil] [(stat (str f ".none")) (stat (str f "/x"))])))
(if (= "0" (sh "id" "-u"))
  (println "skip 読めないファイル（root で動いている）")
  (let [src (tmp) dst (tmp)]
    (put! src "outputs/ok.png" "ok") (put! src "outputs/bad.png" "bad")
    (sh "chmod" "000" (str src "/outputs/bad.png"))
    (check "読めないファイルがある → 失敗し、一覧は置かない" (and (= :io (failure #(run!* src dst))) (not (fs/exists? (str dst "/manifest.tsv")))))
    (sh "chmod" "644" (str src "/outputs/bad.png"))
    ;; 名前の一覧は読めるが、中のファイルは見られないフォルダ。無い物と間違えて飛ばさない。
    (put! src "outputs/locked/x.png" "x") (sh "chmod" "444" (str src "/outputs/locked"))
    (check "中を見られないフォルダがある → 失敗し、一覧は置かない" (and (= :io (failure #(run!* src dst))) (not (fs/exists? (str dst "/manifest.tsv")))))
    (sh "chmod" "755" (str src "/outputs/locked")))))

;; --- 途中で切れる: 写しを変える全部の地点で 1 回ずつ止め、毎回やり直す ---
(section "途中で切れる: 写しを変える全部の地点で 1 回ずつ止め、毎回やり直す"
(let [build (fn []
              (let [src (tmp) dst (tmp)]
                (doseq [[f c] {"outputs/keep.png" "keep" "outputs/edit.png" "old" "outputs/gone.png" "gone" "models/Lora/l" "lora" "a/b/c.txt" "deep"}] (put! src f c))
                (put! src "models/VAE/big" (apply str (repeat 2000 "b")))
                (run!* src dst {:big-bytes 1000})
                (put! src "outputs/edit.png" "new!") (put! src "outputs/add.png" "add") (put! src "models/VAE/big2" (apply str (repeat 3000 "c")))
                (fs/delete (str src "/outputs/gone.png")) (fs/delete-tree (str src "/a"))
                [src dst]))
      old {"keep.png" #{"keep"} "edit.png" #{"old" "new!"} "gone.png" #{"gone"} "add.png" #{"add"} "l" #{"lora"} "c.txt" #{"deep"}}
      steps (let [[src dst] (build) n (atom 0)] (run!* src dst {:big-bytes 1000 :before-step (fn [_] (swap! n inc))}) @n)
      results (for [k (range 1 (inc steps))]
                (let [[src dst] (build) n (atom 0) before (stats dst)
                      crashed (try (run!* src dst {:big-bytes 1000 :before-step (fn [_] (when (= k (swap! n inc)) (throw (Error. "切れた"))))}) false (catch Error _ true))
                      files (filter fs/regular-file? (fs/glob (str dst "/data") "**"))
                      whole? (every? #(contains? (old (str (fs/file-name %))) (slurp (str %))) files)
                      marked? (or (= before (stats dst)) (not (fs/exists? (str dst "/manifest.tsv")))
                                  (= [0 0 0] ((juxt :bad :missing :extra) (verify dst))))]
                  (run!* src dst {:big-bytes 1000})
                  {:k k :crashed crashed :whole whole? :marked marked?
                   :healed (and (= (dissoc (tree src) "models/VAE/big" "models/VAE/big2") (tree (str dst "/data")))
                                (= [0 0 0] ((juxt :bad :missing :extra) (verify dst)))
                                (= #{(sha (str src "/models/VAE/big")) (sha (str src "/models/VAE/big2"))} (set (map second (tsv dst "not-copied.tsv")))))}))]
  (check (str "写しを変える地点が " steps " か所あり、全部で止めた") (and (>= steps 8) (= steps (count results)) (every? :crashed results)))
  (check "どこで切れても、ファイルは古い版か新しい版のどちらか（書きかけが無い）" (every? :whole results) (remove :whole results))
  (check "どこで切れても、合わない一覧は残らない" (every? :marked results) (remove :marked results))
  ;; 書いている最中に切れても壊れないのは、書き終えるまで前の版に触らないから。名前を付け替える直前ごとに中身を見る。
  ;; 付け替えは 一覧を外す → edit.png → 大きいモデルの一覧 → 一覧 の 4 回。
  (let [src (tmp) dst (tmp) seen (atom [])]
    (put! src "outputs/edit.png" "old") (run!* src dst) (put! src "outputs/edit.png" "new!")
    (run!* src dst {:before-step (fn [step] (when (= :move step) (swap! seen conj (slurp (str dst "/data/outputs/edit.png")))))})
    (check "新しい版を書き終えるまで、前の版がそのまま残る" (= ["old" "old" "new!" "new!"] @seen) @seen))
  (check "どこで切れても、次の回で元と同じになる" (every? :healed results) (remove :healed results))))

;; --- でたらめな順番の変更を続けても、毎回元と同じになる（種は固定） ---
(section "でたらめな順番の変更を続けても、毎回元と同じになる"
(let [src (tmp) dst (tmp) rnd (java.util.Random. 1522) pick #(nth % (.nextInt rnd (count %)))
      dirs ["outputs" "outputs/x" "comfyui/output" "models/Lora" "models/VAE" "comfyui/models/loras" "comfyui/models/vae" "新しい フォルダ"]
      model? #(boolean (re-find #"^(models/VAE|comfyui/models/vae)/" %))
      rand-file #(str (pick dirs) "/" (.nextInt rnd 12) ".bin")
      bad (atom [])]
  (doseq [i (range 12)] (put! src (rand-file) (str "seed " i)))
  (dotimes [step 60]
    (dotimes [_ (inc (.nextInt rnd 3))]
      (let [f (rand-file) full (str src "/" f)]
        (case (.nextInt rnd 5)
          0 (when (> (count (filter fs/regular-file? (fs/glob src "**"))) 10) (fs/delete-if-exists full))
          1 (put! src f (apply str (repeat (+ 1000 (.nextInt rnd 50)) "L")))
          (put! src f (str step "-" (.nextInt rnd 1000))))))
    (let [want (into {} (remove (fn [[f [t]]] (and (= t :file) (model? f) (>= (fs/size (str src "/" f)) 1000)))) (tree src))]
      (run!* src dst {:big-bytes 1000})
      (when-not (and (= want (into {} (tree (str dst "/data")))) (= [0 0 0] ((juxt :bad :missing :extra) (verify dst)))) (swap! bad conj step))))
  (check "でたらめな変更 60 回の後、毎回、写しが元と同じで照合に合格" (empty? @bad) @bad)))

;; --- コマンドとして動かす ---
(section "コマンドとして動かす"
(let [src (tmp) dst (tmp)
      run run-bb
      ok {"COPY_UNTIL" "23:59:59" "HOLD_UNTIL" "00:00"}]
  (put! src "outputs/himitsu-no-namae.png" "x")
  (let [r (run ok "mirror" src dst)]
    (check "mirror: 成功は 0" (= 0 (:exit r)) (:out r))
    (check "mirror: 数を 1 行で出す" (re-find #"MIRROR state=done .*copied=1 .*listed=0" (:out r)) (:out r))
    (check "mirror: ファイルの名前は出さない" (not (str/includes? (:out r) "himitsu"))))
  (let [r (run {} "verify" dst)] (check "verify: 合格は 0" (and (= 0 (:exit r)) (re-find #"VERIFY state=ok " (:out r))) (:out r)))
  (spit (str dst "/data/outputs/himitsu-no-namae.png") "y")
  (let [r (run {} "verify" dst)] (check "verify: 不合格は 1 で、名前は出さない" (and (= 1 (:exit r)) (re-find #"VERIFY state=ng .*bad=1" (:out r)) (not (str/includes? (:out r) "himitsu"))) (:out r)))
  (let [src (tmp) dst (tmp) files #(str "outputs/" % ".png")]
    (doseq [i (range 3)] (put! src (files i) "x"))
    (run ok "mirror" src dst)
    (doseq [i (range 1 3)] (fs/delete (str src "/" (files i))))
    (let [none (run ok "mirror" src dst) broken (run (assoc ok "ALLOW_FILES_DOWN_TO" "ichi") "mirror" src dst) one (run (assoc ok "ALLOW_FILES_DOWN_TO" "1") "mirror" src dst)]
      (check "mirror: 3 個が 1 個に減ったら 1 で、前回と今回の数を出す" (and (= 1 (:exit none)) (re-find #"reason=source-shrunk files=1 previous=3" (:out none))) (:out none))
      (check "mirror: ALLOW_FILES_DOWN_TO が数でなければ、許可しない" (= 1 (:exit broken)) (:out broken))
      (check "mirror: ALLOW_FILES_DOWN_TO=1 なら写す" (and (= 0 (:exit one)) (re-find #"state=done files=1 " (:out one))) (:out one))))
  (let [r (run ok "mirror" (tmp) dst)] (check "mirror: 元が空なら 1" (and (= 1 (:exit r)) (re-find #"reason=source-empty" (:out r))) (:out r)))
  (when-not (= "0" (sh "id" "-u"))
    (put! src "outputs/himitsu-2.png" "x") (sh "chmod" "000" (str src "/outputs/himitsu-2.png"))
    (let [r (run ok "mirror" src dst)]
      (check "mirror: 読めない時は 1 で、置き場までは出し、名前は出さない"
             (and (= 1 (:exit r)) (re-find #"reason=io dir=outputs" (:out r)) (not (str/includes? (:out r) "himitsu"))) (:out r))))))

;; --- マニフェスト（§7-6b の時刻・守る仕掛け・副本の置き場） ---
(defn docs [f] (remove nil? (yaml/parse-stream (io/reader (io/file f)) :load-all true)))
(section "マニフェスト"
(let [ds (docs (str app "/data-mirror.yaml"))
      one (fn [kind] (let [m (filter #(= kind (:kind %)) ds)] (check (str kind " は 1 つ") (= 1 (count m))) (first m)))
      sc (one "StorageClass") pvc (one "PersistentVolumeClaim") cj (one "CronJob") np (one "NetworkPolicy")
      job (get-in cj [:spec :jobTemplate :spec]) pod (get-in job [:template :spec]) c (first (:containers pod))
      env (into {} (map (juxt :name :value)) (:env c))
      vols (into {} (map (juxt :name identity)) (:volumes pod)) mounts (into {} (map (juxt :mountPath identity)) (:volumeMounts c))
      vol-at #(get vols (:name (get mounts %)))
      rj (first (filter #(= "drive-sd-data" (get-in % [:metadata :name])) (docs (str root "/argoproj/longhorn/recurring-jobs.yaml"))))
      hm (fn [cron] (let [[m h & more] (str/split cron #" ")] (assert (= ["*" "*" "*"] more)) (LocalTime/of (parse-long h) (parse-long m))))
      start (hm (get-in cj [:spec :schedule])) copy-until (LocalTime/parse (get env "COPY_UNTIL")) hold (LocalTime/parse (get env "HOLD_UNTIL"))
      kust (first (docs (str app "/kustomization.yaml")))]
  (check "写しは 07:30 UTC" (and (= "07:30" (str start)) (= "Etc/UTC" (get-in cj [:spec :timeZone]))))
  (check "写しの締切は 08:25、巻を付けて待つのは 08:50 まで" (= ["08:25" "08:50"] [(str copy-until) (str hold)]))
  (check "Longhorn の日次 drive-sd-data は 08:30 UTC・backup・保持 3・同時 1"
         (= ["backup" "30 8 * * *" 3 1 []] ((juxt :task :cron :retain :concurrency (comp vec :groups)) (:spec rj))))
  (check "順番: 写しの締切 < backup < 待つ終わり <= Job の打ち切り"
         (and (.isBefore copy-until (hm (get-in rj [:spec :cron]))) (.isBefore (hm (get-in rj [:spec :cron])) hold)
              (<= (- (.toSecondOfDay hold) (.toSecondOfDay start)) (:activeDeadlineSeconds job))))
  (check "遅れて始まっても、締切より前だけ" (<= (get-in cj [:spec :startingDeadlineSeconds]) (- (.toSecondOfDay copy-until) (.toSecondOfDay start))))
  (check "同時に 2 つ動かない" (= "Forbid" (get-in cj [:spec :concurrencyPolicy])))
  (check "失敗した Job は 1 日で消える（KubeJobFailed が鳴り続けない）" (= 86400 (:ttlSecondsAfterFinished job)))
  (let [[mode src dst] (take-last 3 (:command c))]
    (check "コマンドは mirror" (= "mirror" mode))
    (check "元は sd-webui-data を、PVC もマウントも読み取り専用で付ける"
           (and (= {:claimName "sd-webui-data" :readOnly true} (into {} (:persistentVolumeClaim (vol-at src)))) (true? (:readOnly (get mounts src))) (nil? (:subPath (get mounts src)))))
    (check "写し先は sd-data-mirror" (and (= "sd-data-mirror" (get-in (vol-at dst) [:persistentVolumeClaim :claimName]) (get-in pvc [:metadata :name])) (not (:readOnly (get mounts dst))))))
  (check "fsGroup を付けない（付けると kubelet が持ち主を書き換えに行く）" (nil? (get-in pod [:securityContext :fsGroup])))
  (check "コードは configMapGenerator の data-mirror.clj"
         (let [g (first (filter #(= "sd-data-mirror-code" (:name %)) (:configMapGenerator kust)))]
           (and (= ["data-mirror.clj"] (vec (:files g))) (= "sd-data-mirror-code" (get-in (vol-at "/app") [:configMap :name])) (some #{"/app/data-mirror.clj"} (:command c)))))
  (check "kustomization に載っている" (some #{"data-mirror.yaml"} (:resources kust)))
  (check "日本語の名前を読めるように LANG を決めている" (= "C.UTF-8" (get env "LANG")))
  (check "権限: root だが、足すのは DAC_OVERRIDE だけ"
         (let [s (:securityContext c)] (and (= {:drop ["ALL"] :add ["DAC_OVERRIDE"]} (update-vals (into {} (:capabilities s)) vec)) (false? (:allowPrivilegeEscalation s)) (true? (:readOnlyRootFilesystem s))
                                            (= "RuntimeDefault" (get-in pod [:securityContext :seccompProfile :type])))))
  (check "API の権限も Secret も持たない" (and (false? (:automountServiceAccountToken pod)) (nil? (:serviceAccountName pod)) (not (str/includes? (pr-str pod) "secret"))))
  (check "通信はできない" (and (= #{"Ingress" "Egress"} (set (get-in np [:spec :types]))) (nil? (get-in np [:spec :ingress])) (nil? (get-in np [:spec :egress]))
                                (= (str "app == '" (get-in job [:template :metadata :labels :app]) "'") (get-in np [:spec :selector]))))
  (check "image は digest で固定" (re-find #"@sha256:[0-9a-f]{64}$" (:image c)))
  (let [ps (:parameters sc)]
    (check "PVC はこの StorageClass を使う" (= (get-in sc [:metadata :name]) (get-in pvc [:spec :storageClassName])))
    (check "副本は 2 つで、別々のノードの USB SSD（元の golyat-4 には無い）" (= ["2" "disabled" "usb-ssd"] ((juxt :numberOfReplicas :replicaSoftAntiAffinity :diskSelector) ps)))
    (check "宛先は codex-drive" (= "codex-drive" (:backupTargetName ps)))
    (check "日次は drive-sd-data だけ" (= [{"name" "drive-sd-data" "isGroup" false}] (json/parse-string (:recurringJobSelector ps)))))
  (check "PVC は 30 GiB で、Argo では消えない"
         (and (= "30Gi" (get-in pvc [:spec :resources :requests :storage]))
              (= "Prune=false,Delete=false" (get-in pvc [:metadata :annotations :argocd.argoproj.io/sync-options]))))))

;; --- 隔離復元の検査（§7-7 の sd-data-mirror。検査の間だけ在る） ---
(when (fs/exists? (str app "/data-mirror-verify.yaml"))
  (section "隔離復元の検査"
  (let [n "sd-data-mirror-drive-verify-1" size (str (* 30 GiB))
        ds (docs (str app "/data-mirror-verify.yaml"))
        one (fn [kind] (first (filter #(= kind (:kind %)) ds)))
        pv (one "PersistentVolume") pvc (one "PersistentVolumeClaim") job (one "Job")
        vol (first (docs (str root "/argoproj/codex-drive-backup/target/sd-data-mirror-verify-1-volume.yaml")))
        mirror-tpl (get-in (first (filter #(= "CronJob" (:kind %)) (docs (str app "/data-mirror.yaml")))) [:spec :jobTemplate :spec :template])
        tpl (get-in job [:spec :template]) pod (:spec tpl) c (first (:containers pod)) mc (first (get-in mirror-tpl [:spec :containers]))
        off (set (mapcat :matchFileNames (filter #(false? (:enabled %)) (:packageRules (json/parse-string (slurp (str root "/renovate.json")) true)))))]
    (check "足すのは PV・PVC・Job が 1 つずつ" (= {"PersistentVolume" 1 "PersistentVolumeClaim" 1 "Job" 1} (frequencies (map :kind ds))))
    (check "戻す volume は別名で、30 GiB・副本 1・usb-ssd・宛先 codex-drive・定期 job なし"
           (and (= [n "longhorn-system" size 1 ["usb-ssd"] "codex-drive"] ((juxt #(get-in % [:metadata :name]) #(get-in % [:metadata :namespace]) #(str (get-in % [:spec :size])) #(get-in % [:spec :numberOfReplicas])
                                                                                 #(vec (get-in % [:spec :diskSelector])) #(get-in % [:spec :backupTargetName])) vol))
                (nil? (get-in vol [:metadata :labels])) (nil? (get-in vol [:spec :recurringJobSelector]))))
    (check "戻す元は codex-drive の世代 1 つ" (re-matches #"s3://codex@us-east-1/\?backup=backup-[0-9a-f]{16}&volume=pvc-[0-9a-f-]{36}" (str (get-in vol [:spec :fromBackup]))))
    (check "PV は戻した volume だけを指し、消しても volume の始末は Argo に任せる" (= [n "driver.longhorn.io" "ext4" "Retain" size ["ReadWriteOnce"] "stable-diffusion" n]
                                                                      [(get-in pv [:spec :csi :volumeHandle]) (get-in pv [:spec :csi :driver]) (get-in pv [:spec :csi :fsType]) (get-in pv [:spec :persistentVolumeReclaimPolicy])
                                                                       (str (get-in pv [:spec :capacity :storage])) (vec (get-in pv [:spec :accessModes])) (get-in pv [:spec :claimRef :namespace]) (get-in pv [:spec :claimRef :name])]))
    (check "PVC はその PV だけに付く" (= [n (get-in pv [:metadata :name]) (get-in pv [:spec :storageClassName]) size]
                                [(get-in pvc [:metadata :name]) (get-in pvc [:spec :volumeName]) (get-in pvc [:spec :storageClassName]) (str (get-in pvc [:spec :resources :requests :storage]))]))
    (check "使う PVC は戻した物だけで、PVC もマウントも読み取り専用"
           (and (= [{:claimName n :readOnly true}] (mapv #(into {} %) (keep :persistentVolumeClaim (:volumes pod))))
                (true? (:readOnly (first (filter #(= (last (:command c)) (:mountPath %)) (:volumeMounts c)))))))
    (check "写しと同じ image・権限・コードで、verify を動かす"
           (and (= (:image mc) (:image c)) (= (:securityContext mc) (:securityContext c)) (= (:securityContext (:spec mirror-tpl)) (:securityContext pod))
                (= ["bb" "/app/data-mirror.clj" "verify"] (vec (butlast (:command c))))
                (= "sd-data-mirror-code" (some #(get-in % [:configMap :name]) (:volumes pod)))
                (some #{{:name "LANG" :value "C.UTF-8"}} (map #(into {} %) (:env c)))))
    (check "1 回だけで、やり直さない" (= [0 "Never"] [(get-in job [:spec :backoffLimit]) (:restartPolicy pod)]))
    (check "API の権限も Secret も持たない" (and (false? (:automountServiceAccountToken pod)) (nil? (:serviceAccountName pod)) (not (str/includes? (pr-str pod) "secret"))))
    (check "通信はできない（写しと同じ NetworkPolicy が当たる）" (and (seq (get-in tpl [:metadata :labels])) (= (get-in mirror-tpl [:metadata :labels]) (get-in tpl [:metadata :labels]))))
    (check "kustomization に載っている" (some #{"data-mirror-verify.yaml"} (:resources (first (docs (str app "/kustomization.yaml"))))))
    (check "renovate は 1 回だけの Job に触らない" (contains? off "argoproj/stable-diffusion/data-mirror-verify.yaml")))))

(doseq [[title f] @sections :let [[out ms] @f]] (println (str "## " title " (" ms " ms)")) (print out) (flush))
(fs/delete-tree scratch {:force true})
(shutdown-agents)
(if (pos? @failures) (do (println @failures "FAIL") (System/exit 1)) (println "ALL OK"))
