;; Separate, synthetic-only process. No broker server or real credentials.
(System/setProperty "jdk.httpclient.redirects.retrylimit" "1")
(System/setProperty "jdk.httpclient.disableRetryConnect" "true")
(System/setProperty "jdk.httpclient.enableAllMethodRetry" "false")
(load-file "argoproj/drive-broker/scripts/broker.clj")
(load-file "scripts/incident/langfuse-drive.clj")
(require '[drive-broker :as b] '[langfuse-drive :as d])
(let [[base n] *command-line-args*
      size (parse-long n)
      call b/gapi
      strict (fn [{:keys [path query url] :as req}]
               ;; Absolute URLs select the broker's no-redirect client.
               (let [target (or url (str base path (when (seq query) (str "?" (b/form-encode query)))))]
                 (assert (.startsWith target (str base "/")))
                 (call (assoc req :url target :timeout 10000))))]
  (assert (re-matches #"http://127\.0\.0\.1:[0-9]{1,5}" base))
  (assert (<= 69 size (* 64 1024 1024)))
  (with-redefs [b/config (assoc b/config :google-api base)
                b/access-token! (constantly "synthetic")
                b/gapi strict]
    (let [data (.readNBytes System/in size)]
      (assert (= size (alength data)))
      (let [fetch (d/store! data)]
        (.write System/out (byte-array [1]))
        (.flush System/out)
        (assert (= 1 (.read System/in)))
        (.write System/out (fetch))
        (.flush System/out)))))
