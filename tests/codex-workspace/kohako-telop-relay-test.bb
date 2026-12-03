#!/usr/bin/env bb
;; BOXP-944: kohako-telop の中継（docker/codex-workspace/kohako-telop/relay.bb）を偽の ssh・偽の runner で確かめる。
;; 期待値は vault crystal701-clock-spec §7.1（plan が :write の時だけ Hydrogen を起動し、結果を accept / fail で返す）。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str] '[clojure.test :refer [deftest is testing run-tests]])

(def script (str (fs/absolutize "docker/codex-workspace/kohako-telop/relay.bb")))

(defn sandbox
  "plan = 偽 golyat-4 が telop-plan に返す EDN、runner-exit = 偽 runner の終了コード"
  [plan runner-exit & [ssh-exit]]
  (let [d (str (fs/create-temp-dir))]
    (spit (str d "/ssh.sh")
          (str "#!/usr/bin/env bash\n"
               "echo \"$*\" >> " d "/ssh-calls\n"
               "if [[ \"$*\" == *telop-accept* ]]; then cat > " d "/accepted; echo '{:status :ok}'; exit 0; fi\n"
               "if [[ \"$*\" == *telop-fail* ]]; then echo '{:status :failed}'; exit 0; fi\n"
               "if [[ \"$*\" == *telop-plan* ]]; then cat > " d "/plan-stdin; fi\n"
               "echo 'noise on stdout'\n"
               "echo '" plan "'\n"
               "exit " (or ssh-exit 0) "\n"))
    (spit (str d "/runner.sh")
          (str "#!/usr/bin/env bash\n"
               "echo \"$1 $CODEX_CRON_RUN_ID $CODEX_CRON_AGY_PRINT_TIMEOUT\" >> " d "/runner-calls\n"
               "cp " d "/root/prompt.md " d "/prompt-seen\n"
               "mkdir -p \"" d "/runs/$1/$CODEX_CRON_RUN_ID\"\n"
               "printf '見出し: 近況\\n1: Opusは作業中です。\\n' > \"" d "/runs/$1/$CODEX_CRON_RUN_ID/last-message.md\"\n"
               "exit " runner-exit "\n"))
    (spit (str d "/curl.sh")
          (str "#!/usr/bin/env bash\n"
               "echo \"$*\" >> " d "/curl-calls\n"
               "echo '{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{\"window\":\"7d\"},\"value\":[1,\"0.995\"]},{\"metric\":{\"window\":\"28d\"},\"value\":[1,\"0.9726\"]}]}}'\n"))
    (doseq [f ["ssh.sh" "runner.sh" "curl.sh"]] (fs/set-posix-file-permissions (str d "/" f) "rwx------"))
    {:d d :env {"KOHAKO_TELOP_SSH" (str d "/ssh.sh host") "KOHAKO_TELOP_REMOTE" "REMOTE"
                "KOHAKO_TELOP_RUNNER" (str d "/runner.sh") "KOHAKO_TELOP_ROOT" (str d "/root")
                "KOHAKO_TELOP_RUNS" (str d "/runs")
                ;; Langfuse は繋がらない先（読めない部分は渡さない）、Grafana は偽の curl
                "KOHAKO_TELOP_LANGFUSE_MCP" "http://127.0.0.1:9/mcp"
                "KOHAKO_TELOP_CURL" (str d "/curl.sh") "GRAFANA_URL" "http://grafana.invalid/"
                "GRAFANA_SERVICE_ACCOUNT_TOKEN" "dummy" "CODEX_TASK_BOARD_AI_OPS_ALERTS_DATASOURCE_UID" "UID1"}}))

(defn tick [s] @(p/process ["bb" script "tick"] {:extra-env (:env s) :out :string :err :string}))
(defn lines [s f] (let [x (str (:d s) "/" f)] (if (fs/exists? x) (str/split-lines (slurp x)) [])))

(deftest writes-only-when-planned
  (testing ":unchanged → Hydrogen を起動しない"
    (let [s (sandbox "{:action :unchanged}" 0) r (tick s)]
      (is (zero? (:exit r)) (:err r))
      (is (= ["host REMOTE telop-plan --obs"] (lines s "ssh-calls")))
      (is (empty? (lines s "runner-calls")))))
  (doseq [a [":night" ":no-facts" ":gemini-guard"]]
    (let [s (sandbox (str "{:action " a "}") 0)]
      (tick s)
      (is (empty? (lines s "runner-calls")) a)))
  (testing ":write → 既存 runner で kohako-telop-write を起動し、出力を accept に渡す"
    (let [s (sandbox "{:action :write :prompt \"事実の紙\"}" 0) r (tick s)]
      (is (zero? (:exit r)) (:err r))
      (is (= "事実の紙" (slurp (str (:d s) "/prompt-seen"))))
      (is (re-matches #"kohako-telop-write \d{8}T\d{6}Z 4m" (first (lines s "runner-calls"))))
      (is (= ["host REMOTE telop-plan --obs" "host REMOTE telop-accept"] (lines s "ssh-calls")))
      (is (= "見出し: 近況\n1: Opusは作業中です。\n" (slurp (str (:d s) "/accepted"))))))
  (testing "既定では vault の runs も探す（job に :output-root が無い時の run-codex-cron.sh の既定）"
    (let [s (sandbox "{:action :write :prompt \"p\"}" 0)
          s (-> s (update :env dissoc "KOHAKO_TELOP_RUNS")
                (assoc-in [:env "CODEX_TASK_BOARD_VAULT"] (str (:d s) "/vault")))]
      (spit (str (:d s) "/runner.sh")
            (str/replace (slurp (str (:d s) "/runner.sh")) (str (:d s) "/runs/") (str (:d s) "/vault/Infrastructure/Codex Cron/runs/")))
      (let [r (tick s)]
        (is (zero? (:exit r)) (:err r))
        (is (= ["host REMOTE telop-plan --obs" "host REMOTE telop-accept"] (lines s "ssh-calls"))))))
  (testing "Hydrogen が失敗 → telop-fail"
    (let [s (sandbox "{:action :write :prompt \"p\"}" 3) r (tick s)]
      (is (zero? (:exit r)) (:err r))
      (is (= ["host REMOTE telop-plan --obs" "host REMOTE telop-fail hydrogen-exit-3"] (lines s "ssh-calls")))))
  (testing "golyat-4 に届かない → 失敗で終わり、Hydrogen は起動しない"
    (let [s (sandbox "{:action :write :prompt \"p\"}" 0 255) r (tick s)]
      (is (= 1 (:exit r)))
      (is (empty? (lines s "runner-calls"))))))

(deftest passes-only-aggregates
  (testing "Grafana の到達率だけ渡り、読めない Langfuse は渡さない。token はコマンド行に載らない"
    (let [s (sandbox "{:action :no-news}" 0) r (tick s)]
      (is (zero? (:exit r)) (:err r))
      (is (= {:grafana {:reach-7d 99 :reach-28d 97}} (clojure.edn/read-string (slurp (str (:d s) "/plan-stdin")))))
      (is (not (str/includes? (slurp (str (:d s) "/curl-calls")) "dummy")))
      (is (str/includes? (slurp (str (:d s) "/curl-calls")) "/api/datasources/proxy/uid/UID1/api/v1/query"))))
  (testing "KOHAKO_TELOP_OBS=off → 空の観測"
    (let [s (sandbox "{:action :no-news}" 0) s (assoc-in s [:env "KOHAKO_TELOP_OBS"] "off")]
      (tick s)
      (is (= {} (clojure.edn/read-string (slurp (str (:d s) "/plan-stdin"))))))))

(defn relay-cmd [cmd in] (-> @(p/process ["bb" script cmd] {:in in :out :string :err :string}) :out clojure.edn/read-string))

(deftest summarizing-runs
  ;; 期待値は spec §7.2a（終わった時刻で直近 1 時間・その前の 1 時間に分け、status ごとに数える。最長は直近 1 時間の分の切り捨て）
  (let [now 1796280000
        iso (fn [s] (str (java.time.Instant/ofEpochSecond s)))
        run (fn [status start end] {"name" "task-board-run BOXP-1" "startTime" (iso start) "endTime" (when end (iso end)) "metadata" {"status" status}})
        obs [(run "succeeded" (- now 3000) (- now 100))
             (run "blocked" (- now 2700) (- now 60))
             (run "waiting" (- now 600) (- now 30))
             (run "interrupted" (- now 900) (- now 20))
             (run "succeeded" (- now 5000) (- now 4000))
             (run "succeeded" (- now 100) nil)
             (run "succeeded" (- now 9000) (- now 7300))
             {"name" "hermes-turn" "startTime" (iso (- now 50)) "endTime" (iso (- now 10)) "metadata" {"status" "succeeded"}}]]
    (is (= {:ended-1h {:succeeded 1 :blocked 1 :waiting 1 :other 1}
            :ended-prev-1h {:succeeded 1 :blocked 0 :waiting 0 :other 0}
            :longest-min 48}
           (relay-cmd "summarize" (cheshire.core/generate-string {:now now :observations obs}))))
    (is (= {:ended-1h {:succeeded 0 :blocked 0 :waiting 0 :other 0} :ended-prev-1h {:succeeded 0 :blocked 0 :waiting 0 :other 0} :longest-min 0}
           (relay-cmd "summarize" (cheshire.core/generate-string {:now now :observations []}))))))

(deftest reach-ratio
  (is (= {:reach-7d 99 :reach-28d 97}
         (relay-cmd "reach" "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{\"window\":\"7d\"},\"value\":[1,\"0.995\"]},{\"metric\":{\"window\":\"28d\"},\"value\":[1,\"0.9726\"]}]}}")))
  (is (nil? (relay-cmd "reach" "{\"status\":\"error\"}")))
  (is (nil? (relay-cmd "reach" "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{\"window\":\"1h\"},\"value\":[1,\"0.5\"]}]}}")) "知らない窓は捨てる"))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (zero? (+ fail error)) 0 1)))
