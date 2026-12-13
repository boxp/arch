;; review1235-integration.mjs が用意した一時 Vault だけに書く。
(System/setProperty "babashka.file" "test")
(load-file (str (System/getenv "RUNNER") "/task_board_runner.bb"))
(load-file (str (System/getenv "RUNNER") "/home_apply.bb"))
(with-redefs [vault (constantly (System/getenv "FIXTURE"))]
  (let [h (home-apply/handler (home-apply-env "0123456789abcdef" (str (vault) "/ledger/ops.jsonl")))]
    (doseq [line (line-seq (java.io.BufferedReader. *in*))]
      (println (:body (h {:request-method :post :uri "/apply"
                          :headers {"authorization" "Bearer 0123456789abcdef" "x-kohako-review" "record"}
                          :body (java.io.ByteArrayInputStream. (.getBytes line "UTF-8"))})))
      (flush))))
